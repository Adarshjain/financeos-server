package com.financeos.domain.ingestion.table;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportBalanceBreak;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportCommitResponse;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportMappingSource;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportPreviewResponse;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportReadResponse;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportRow;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportRowStatus;
import com.financeos.core.exception.ApiStatusException;
import com.financeos.core.exception.ResourceNotFoundException;
import com.financeos.core.exception.ValidationException;
import com.financeos.core.security.UserContext;
import com.financeos.core.time.AppTime;
import com.financeos.domain.account.Account;
import com.financeos.domain.account.AccountRepository;
import com.financeos.domain.account.AccountType;
import com.financeos.domain.ingestion.ReconciledRefresh;
import com.financeos.domain.ingestion.table.TableRowParser.BalanceCheck;
import com.financeos.domain.ingestion.table.TableRowParser.ParsedRow;
import com.financeos.domain.statement.Statement;
import com.financeos.domain.statement.StatementPersistenceService;
import com.financeos.domain.statement.StatementRepository;
import com.financeos.domain.statement.StatementSource;
import com.financeos.domain.statement.file.StatementFileAttacher;
import com.financeos.domain.transaction.match.StatementBatchMatcher;
import com.financeos.domain.user.User;
import com.financeos.domain.user.UserRepository;
import com.financeos.gmail.reconcile.ParsedStatementLine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Column-mapped import of a wallet or cash account's Excel or CSV export: read (header, sample, mapping), preview (a dry
 * run against the account's own rows) and commit (a statement of type {@value #STATEMENT_TYPE} whose lines are matched
 * like any statement's, so deleting that statement undoes the import). Stateless: every call carries the file.
 */
@Service
public class TableImportService {

    private static final Logger log = LoggerFactory.getLogger(TableImportService.class);

    public static final String STATEMENT_TYPE = "TABLE_IMPORT";
    public static final String NOT_GENERIC_MESSAGE = "Column-mapped import is for wallet and cash accounts.";
    public static final long MAX_BYTES = 5L * 1024 * 1024;
    public static final int MAX_ROWS = 20_000;
    static final int SAMPLE_ROWS = 20;
    static final String METER = "financeos.table_import";

    private final AccountRepository accountRepository;
    private final StatementRepository statementRepository;
    private final StatementBatchMatcher batchMatcher;
    private final ReconciledRefresh reconciledRefresh;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate transactionTemplate;

    /** Keeps the original file of the statement; optional so hand-built test instances need none. Never called inside a transaction. */
    private StatementFileAttacher fileAttacher;

    @Autowired(required = false)
    public void setFileAttacher(StatementFileAttacher fileAttacher) {
        this.fileAttacher = fileAttacher;
    }

    public TableImportService(AccountRepository accountRepository, StatementRepository statementRepository,
                              StatementBatchMatcher batchMatcher, ReconciledRefresh reconciledRefresh,
                              UserRepository userRepository, ObjectMapper objectMapper, MeterRegistry meterRegistry,
                              PlatformTransactionManager transactionManager) {
        this.accountRepository = accountRepository;
        this.statementRepository = statementRepository;
        this.batchMatcher = batchMatcher;
        this.reconciledRefresh = reconciledRefresh;
        this.userRepository = userRepository;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** The file read: its header row, a sample and the mapping to start from (the account's saved one when it fits). */
    public TableImportReadResponse read(UUID accountId, String fileName, byte[] bytes, String password) {
        try {
            Account account = genericAccount(accountId);
            Table table = load(bytes, fileName, password);
            String sha = StatementPersistenceService.sha256Hex(bytes);
            String signature = TableColumnGuesser.signature(table.headers);
            TableImportMapping mapping = savedMapping(account, signature, table.headers.size());
            TableImportMappingSource source = TableImportMappingSource.SAVED;
            if (mapping == null) {
                mapping = TableColumnGuesser.guess(table.headers, table.data);
                source = TableImportMappingSource.GUESSED;
            }
            List<List<String>> sample = table.data.stream().limit(SAMPLE_ROWS)
                    .map(l -> pad(l.cells(), table.headers.size())).toList();
            count("read_ok");
            return new TableImportReadResponse(displayName(fileName), sha, importedStatementId(accountId, sha),
                    table.header.rowNumber(), table.headers, sample, table.data.size(), signature, mapping, source,
                    TableImportMapping.DATE_FORMATS);
        } catch (RuntimeException e) {
            count("read_failed");
            throw e;
        }
    }

    /** What a commit of this file under this mapping would do; writes nothing. */
    public TableImportPreviewResponse preview(UUID accountId, String fileName, byte[] bytes, String password,
                                              TableImportMapping mapping) {
        Account account = genericAccount(accountId);
        Parsed parsed = parse(bytes, fileName, password, mapping);
        String sha = StatementPersistenceService.sha256Hex(bytes);

        Map<Integer, UUID> pairs = Map.of();
        List<ParsedRow> postable = parsed.postable();
        if (!postable.isEmpty()) {
            Statement draft = new Statement();
            draft.setPeriodStart(parsed.periodStart());
            draft.setPeriodEnd(parsed.periodEnd());
            pairs = batchMatcher.previewPairs(draft, account, lines(postable));
        }
        List<TableImportRow> out = new ArrayList<>();
        int fresh = 0, already = 0, doubtful = 0;
        int next = 0;
        for (ParsedRow r : parsed.rows()) {
            if (r.doubtful()) {
                doubtful++;
                out.add(row(r, TableImportRowStatus.DOUBTFUL, null));
                continue;
            }
            UUID matched = pairs.get(next++);
            if (matched != null) {
                already++;
                out.add(row(r, TableImportRowStatus.ALREADY_IN, matched));
            } else {
                fresh++;
                out.add(row(r, TableImportRowStatus.NEW, null));
            }
        }
        List<TableImportBalanceBreak> breaks = parsed.balance().breaks().stream()
                .map(b -> new TableImportBalanceBreak(b.rowNumber(), b.expected(), b.found())).toList();
        return new TableImportPreviewResponse(sha, importedStatementId(accountId, sha), parsed.periodStart(), parsed.periodEnd(),
                out, fresh, already, doubtful, parsed.balance().checked(), breaks);
    }

    /** Creates the statement and its transactions; 409 when this file is already imported to the account. */
    public TableImportCommitResponse commit(UUID accountId, String fileName, byte[] bytes, String password,
                                            TableImportMapping mapping) {
        try {
            TableImportCommitResponse response = doCommit(accountId, fileName, bytes, password, mapping);
            count("committed");
            return response;
        } catch (RuntimeException e) {
            count("commit_failed");
            throw e;
        }
    }

    private TableImportCommitResponse doCommit(UUID accountId, String fileName, byte[] bytes, String password,
                                               TableImportMapping mapping) {
        Account account = genericAccount(accountId);
        Parsed parsed = parse(bytes, fileName, password, mapping);
        String sha = StatementPersistenceService.sha256Hex(bytes);
        if (statementRepository.existsByAccountIdAndFileSha256(accountId, sha)) {
            throw new ApiStatusException(HttpStatus.CONFLICT, "STATEMENT_EXISTS", "This file is already imported to this account.");
        }
        List<ParsedRow> postable = parsed.postable();
        if (postable.isEmpty()) {
            throw new ValidationException("No rows in this file can be imported.");
        }
        if (statementRepository.existsByAccountIdAndPeriodStartAndPeriodEnd(accountId, parsed.periodStart(), parsed.periodEnd())) {
            throw new ApiStatusException(HttpStatus.CONFLICT, "STATEMENT_EXISTS",
                    "A statement of this account already covers exactly these dates.");
        }
        User user = userRepository.getReferenceById(UserContext.getCurrentUserId());
        List<ParsedStatementLine> statementLines = postable.stream().map(TableImportService::statementLine).toList();
        String mappingJson = mappingJson(mapping, TableColumnGuesser.signature(parsed.headers()));
        String sourceName = displayName(fileName);

        StatementBatchMatcher.Result[] result = new StatementBatchMatcher.Result[1];
        Statement[] saved = new Statement[1];
        try {
            transactionTemplate.executeWithoutResult(status -> {
                Account managed = accountRepository.lockById(accountId)
                        .orElseThrow(() -> new ResourceNotFoundException("Account", accountId));
                if (statementRepository.existsByAccountIdAndFileSha256(accountId, sha)) {
                    throw new ApiStatusException(HttpStatus.CONFLICT, "STATEMENT_EXISTS", "This file is already imported to this account.");
                }
                if (statementRepository.existsByAccountIdAndPeriodStartAndPeriodEnd(accountId, parsed.periodStart(), parsed.periodEnd())) {
                    throw new ApiStatusException(HttpStatus.CONFLICT, "STATEMENT_EXISTS",
                            "A statement of this account already covers exactly these dates.");
                }
                Statement statement = newStatement(user, managed, sourceName, sha, parsed);
                saved[0] = statementRepository.save(statement);
                managed.setTableImportMapping(mappingJson);
                LocalDate last = managed.getLastStatementDate();
                if (last == null || parsed.periodEnd().isAfter(last)) {
                    managed.setLastStatementDate(parsed.periodEnd());
                }
                accountRepository.save(managed);
                result[0] = batchMatcher.match(saved[0], managed, lines(postable),
                        unpaired -> reconciledRefresh.createRows(user, managed, statementLines, unpaired));
            });
        } catch (DataIntegrityViolationException race) {
            throw new ApiStatusException(HttpStatus.CONFLICT, "STATEMENT_EXISTS", "This file is already imported to this account.");
        }
        attachFile(user.getId(), saved[0].getId(), bytes, sourceName);

        int rowsRead = parsed.rows().size();
        int skipped = rowsRead - postable.size();
        int created = result[0].created();
        int matched = result[0].matched();
        if (rowsRead != created + matched + skipped) {
            count("invariant_broken");
            log.error("Table import invariant broken: statementId={}, rowsRead={}, created={}, matched={}, skippedDoubtful={}",
                    saved[0].getId(), rowsRead, created, matched, skipped);
        }
        log.info("Table import committed: statementId={}, rowsRead={}, created={}, matched={}, skippedDoubtful={}",
                saved[0].getId(), rowsRead, created, matched, skipped);
        return new TableImportCommitResponse(saved[0].getId(), rowsRead, created, matched, skipped);
    }

    // ---- reading and parsing ----

    private record Table(TableLine header, List<String> headers, List<TableLine> data) {}

    private record Parsed(List<String> headers, List<ParsedRow> rows, BalanceCheck balance) {
        List<ParsedRow> postable() {
            return rows.stream().filter(r -> !r.doubtful()).toList();
        }

        LocalDate periodStart() {
            return postable().stream().map(ParsedRow::date).min(LocalDate::compareTo).orElse(null);
        }

        LocalDate periodEnd() {
            return postable().stream().map(ParsedRow::date).max(LocalDate::compareTo).orElse(null);
        }
    }

    private Table load(byte[] bytes, String fileName, String password) {
        if (bytes == null || bytes.length == 0) {
            throw new ValidationException("The file is empty.");
        }
        if (bytes.length > MAX_BYTES) {
            throw new ValidationException("The file is larger than 5 MB.");
        }
        List<TableLine> lines = TableFileReader.read(bytes, fileName, password);
        int headerAt = TableHeaderFinder.find(lines);
        if (headerAt < 0) {
            throw new ValidationException("Couldn't find the column headings and dated rows in this file.");
        }
        List<TableLine> data = lines.subList(headerAt + 1, lines.size());
        if (data.size() > MAX_ROWS) {
            throw new ValidationException("The file has more than " + MAX_ROWS + " rows. Split it and import the parts one by one.");
        }
        int width = lines.get(headerAt).cells().size();
        for (TableLine l : data) {
            width = Math.max(width, l.cells().size());
        }
        TableLine header = lines.get(headerAt);
        List<String> headers = pad(header.cells(), width).stream().map(String::trim).toList();
        return new Table(header, headers, List.copyOf(data));
    }

    private Parsed parse(byte[] bytes, String fileName, String password, TableImportMapping mapping) {
        if (mapping == null) {
            throw new ValidationException("Send the column mapping.");
        }
        Table table = load(bytes, fileName, password);
        mapping.validate(table.headers.size());
        List<ParsedRow> rows = TableRowParser.parse(table.data, mapping);
        BalanceCheck balance = TableRowParser.checkBalances(rows, mapping);
        return new Parsed(table.headers, balance.rows(), balance);
    }

    private static List<StatementBatchMatcher.Line> lines(List<ParsedRow> postable) {
        List<StatementBatchMatcher.Line> out = new ArrayList<>();
        for (int i = 0; i < postable.size(); i++) {
            ParsedRow r = postable.get(i);
            out.add(StatementBatchMatcher.Line.of(i, statementLine(r)));
        }
        return out;
    }

    private static ParsedStatementLine statementLine(ParsedRow r) {
        return new ParsedStatementLine(r.date(), r.amount(), r.direction().name(), r.description(), r.balance(), r.chainValid());
    }

    private static TableImportRow row(ParsedRow r, TableImportRowStatus status, UUID matched) {
        return new TableImportRow(r.rowNumber(), r.date(), r.description(), r.amount(), r.direction(), r.balance(), status,
                r.doubtReason(), matched);
    }

    private Statement newStatement(User user, Account account, String sourceName, String sha, Parsed parsed) {
        List<ParsedRow> postable = parsed.postable();
        BigDecimal debits = BigDecimal.ZERO;
        BigDecimal credits = BigDecimal.ZERO;
        for (ParsedRow r : postable) {
            if (r.direction() == com.financeos.domain.transaction.TransactionType.CREDIT) {
                credits = credits.add(r.amount());
            } else {
                debits = debits.add(r.amount());
            }
        }
        Statement statement = new Statement();
        statement.setUser(user);
        statement.setAccount(account);
        statement.setSource(StatementSource.file_upload);
        statement.setSourceRef(sourceName);
        statement.setFileSha256(sha);
        statement.setStatementType(STATEMENT_TYPE);
        statement.setPeriodStart(parsed.periodStart());
        statement.setPeriodEnd(parsed.periodEnd());
        statement.setOpeningBalance(parsed.balance().opening());
        statement.setClosingBalance(parsed.balance().closing());
        statement.setTransactionCount(postable.size());
        statement.setLinesSkipped(parsed.rows().size() - postable.size());
        statement.setTotalDebits(debits);
        statement.setTotalCredits(credits);
        statement.setParseMode("table_import");
        // Wallet imports have no review digest: the preview was the review.
        statement.setReviewNotifiedOn(AppTime.today());
        return statement;
    }

    private void attachFile(UUID userId, UUID statementId, byte[] bytes, String name) {
        if (fileAttacher == null) {
            return;
        }
        try {
            fileAttacher.attachDetailed(userId, statementId, bytes, name, true);
        } catch (RuntimeException e) {
            log.warn("Keeping the imported file failed: {}", e.toString());
        }
    }

    // ---- account and saved mapping ----

    private Account genericAccount(UUID accountId) {
        UUID userId = UserContext.getCurrentUserId();
        // Another user's account answers exactly like a missing one.
        Account account = accountRepository.findByIdAndUser_Id(accountId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Account", accountId));
        if (account.getType() != AccountType.generic) {
            throw new ValidationException(NOT_GENERIC_MESSAGE);
        }
        return account;
    }

    private TableImportMapping savedMapping(Account account, String signature, int headerSize) {
        String json = account.getTableImportMapping();
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            if (!signature.equals(node.path("headerSignature").asText(null))) {
                return null;
            }
            TableImportMapping mapping = objectMapper.treeToValue(node.get("mapping"), TableImportMapping.class);
            mapping.validate(headerSize);
            return mapping;
        } catch (Exception e) {
            return null;
        }
    }

    private String mappingJson(TableImportMapping mapping, String signature) {
        try {
            return objectMapper.writeValueAsString(Map.of("headerSignature", signature, "mapping", mapping));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private UUID importedStatementId(UUID accountId, String sha) {
        return statementRepository.findByAccountIdAndFileSha256(accountId, sha).stream()
                .map(Statement::getId).findFirst().orElse(null);
    }

    private static List<String> pad(List<String> cells, int width) {
        List<String> out = new ArrayList<>(cells);
        while (out.size() < width) {
            out.add("");
        }
        return out;
    }

    private static String displayName(String fileName) {
        return fileName == null || fileName.isBlank() ? "wallet-import" : fileName;
    }

    private void count(String outcome) {
        Counter.builder(METER).tag("outcome", outcome).register(meterRegistry).increment();
    }
}
