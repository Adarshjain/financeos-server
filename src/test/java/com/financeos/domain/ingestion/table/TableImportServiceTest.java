package com.financeos.domain.ingestion.table;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportCommitResponse;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportMappingSource;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportPreviewResponse;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportReadResponse;
import com.financeos.api.ingestion.dto.TableImportDtos.TableImportRowStatus;
import com.financeos.core.exception.ApiStatusException;
import com.financeos.core.exception.ResourceNotFoundException;
import com.financeos.core.exception.ValidationException;
import com.financeos.core.observability.AuditLogger;
import com.financeos.core.security.UserContext;
import com.financeos.domain.account.Account;
import com.financeos.domain.account.AccountRepository;
import com.financeos.domain.account.AccountType;
import com.financeos.domain.ingestion.FileIngestionDbHandler;
import com.financeos.domain.ingestion.ReconciledRefresh;
import com.financeos.domain.ingestion.table.TableImportMapping.AmountMode;
import com.financeos.domain.inbox.InboxItemStateRepository;
import com.financeos.domain.obligation.ObligationRefService;
import com.financeos.domain.statement.Statement;
import com.financeos.domain.statement.StatementDeletionService;
import com.financeos.domain.statement.StatementRepository;
import com.financeos.domain.statement.StatementSource;
import com.financeos.domain.statement.StatementTransactionRepository;
import com.financeos.domain.statement.file.StatementFileAttacher;
import com.financeos.domain.transaction.ReviewStatusManager;
import com.financeos.domain.transaction.ReviewType;
import com.financeos.domain.transaction.Transaction;
import com.financeos.domain.transaction.TransactionMatcher;
import com.financeos.domain.transaction.TransactionRepository;
import com.financeos.domain.transaction.TransactionService;
import com.financeos.domain.transaction.TransactionSource;
import com.financeos.domain.transaction.TransactionType;
import com.financeos.domain.transaction.link.TransactionLinkRepository;
import com.financeos.domain.transaction.match.MatchFixture;
import com.financeos.domain.user.User;
import com.financeos.domain.user.UserRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TableImportServiceTest {

    private static final String CSV = """
            Wallet history
            Account,Test User
            Date,Details,Debit,Credit,Balance
            01/03/2024,Coffee Shop,120.00,,880.00
            02/03/2024,Top up,,500.00,1380.00
            03/03/2024,Tea Stall,30.00,,1350.00
            """;
    private static final TableImportMapping MAPPING = new TableImportMapping(0, "dd/MM/yyyy", List.of(1),
            AmountMode.DEBIT_CREDIT, null, 2, 3, null, 4, null);

    private MatchFixture fixture;
    private AccountRepository accountRepository;
    private StatementRepository statementRepository;
    private StatementFileAttacher attacher;
    private SimpleMeterRegistry meters;
    private TableImportService service;
    private UUID userId;
    private User user;
    private Account wallet;
    private final List<Statement> savedStatements = new ArrayList<>();

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        UserContext.setCurrentUserId(userId);
        user = new User();
        user.setId(userId);
        wallet = account(AccountType.generic);

        fixture = new MatchFixture();
        accountRepository = fixture.accountRepository;
        statementRepository = mock(StatementRepository.class);
        attacher = mock(StatementFileAttacher.class);
        meters = new SimpleMeterRegistry();
        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.getReferenceById(userId)).thenReturn(user);
        when(statementRepository.save(any(Statement.class))).thenAnswer(inv -> {
            Statement s = inv.getArgument(0);
            if (s.getId() == null) {
                s.setId(UUID.randomUUID());
            }
            savedStatements.add(s);
            return s;
        });
        when(statementRepository.findByAccountIdAndFileSha256(any(), any())).thenReturn(List.of());

        FileIngestionDbHandler dbHandler = new FileIngestionDbHandler(fixture.transactionRepository);
        ReconciledRefresh refresh = new ReconciledRefresh(null, fixture.matcher, new ReviewStatusManager(), dbHandler,
                (com.financeos.domain.categorization.CategoryAssigner) null);
        service = new TableImportService(accountRepository, statementRepository, fixture.matcher, refresh, userRepository,
                new ObjectMapper().findAndRegisterModules(), meters, mock(PlatformTransactionManager.class));
        service.setFileAttacher(attacher);
        when(accountRepository.findByIdAndUser_Id(wallet.getId(), userId)).thenReturn(Optional.of(wallet));
        when(accountRepository.lockById(wallet.getId())).thenReturn(Optional.of(wallet));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private Account account(AccountType type) {
        Account a = new Account();
        a.setId(UUID.randomUUID());
        a.setType(type);
        a.setUser(user);
        return a;
    }

    private static byte[] csv(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private double count(String outcome) {
        var c = meters.find("financeos.table_import").tag("outcome", outcome).counter();
        return c == null ? 0 : c.count();
    }

    private Transaction manual(LocalDate date, String amount, TransactionType type, String text) {
        Transaction t = new Transaction();
        t.setUser(user);
        t.setAccount(wallet);
        t.setDate(date);
        t.setAmount(new BigDecimal(amount));
        t.setType(type);
        t.setSource(TransactionSource.manual);
        t.setDescription(text);
        new ReviewStatusManager().transitionTo(t, ReviewType.MANUALLY_REVIEWED);
        return fixture.store(t);
    }

    // ---- gates ----

    @Test
    void bankCardAndBrokerAccountsAreRefused() {
        for (AccountType type : List.of(AccountType.bank_account, AccountType.credit_card, AccountType.broker)) {
            Account a = account(type);
            when(accountRepository.findByIdAndUser_Id(a.getId(), userId)).thenReturn(Optional.of(a));

            assertThatThrownBy(() -> service.read(a.getId(), "w.csv", csv(CSV), null))
                    .isInstanceOf(ValidationException.class).hasMessage(TableImportService.NOT_GENERIC_MESSAGE);
            assertThatThrownBy(() -> service.commit(a.getId(), "w.csv", csv(CSV), null, MAPPING))
                    .isInstanceOf(ValidationException.class).hasMessage(TableImportService.NOT_GENERIC_MESSAGE);
        }
        assertThat(savedStatements).isEmpty();
    }

    @Test
    void anotherUsersAccountAnswersLikeAMissingOne() {
        UUID foreign = UUID.randomUUID();
        when(accountRepository.findByIdAndUser_Id(foreign, userId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.read(foreign, "w.csv", csv(CSV), null)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> service.preview(foreign, "w.csv", csv(CSV), null, MAPPING)).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void pdfIsRefusedWithTheExportHint() {
        byte[] pdf = "%PDF-1.4\n1 0 obj\n".getBytes(StandardCharsets.US_ASCII);

        assertThatThrownBy(() -> service.read(wallet.getId(), "history.pdf", pdf, null))
                .isInstanceOf(ValidationException.class).hasMessage(TableFileReader.PDF_MESSAGE);
        assertThat(count("read_failed")).isEqualTo(1);
    }

    @Test
    void oversizeFileAndTooManyRowsAreRefused() {
        byte[] big = new byte[(int) TableImportService.MAX_BYTES + 1];
        assertThatThrownBy(() -> service.read(wallet.getId(), "w.csv", big, null))
                .isInstanceOf(ValidationException.class).hasMessageContaining("5 MB");

        StringBuilder sb = new StringBuilder("Date,Details,Amount\n");
        for (int i = 0; i <= TableImportService.MAX_ROWS; i++) {
            sb.append("01/03/2024,Item,-1\n");
        }
        assertThatThrownBy(() -> service.read(wallet.getId(), "w.csv", csv(sb.toString()), null))
                .isInstanceOf(ValidationException.class).hasMessageContaining("20000");
    }

    // ---- read ----

    @Test
    void readFindsTheHeaderPastJunkRowsGuessesAndSamples() {
        TableImportReadResponse r = service.read(wallet.getId(), "w.csv", csv(CSV), null);

        assertThat(r.headerRowIndex()).isEqualTo(3);
        assertThat(r.headers()).containsExactly("Date", "Details", "Debit", "Credit", "Balance");
        assertThat(r.rowCount()).isEqualTo(3);
        assertThat(r.sampleRows()).hasSize(3);
        assertThat(r.mappingSource()).isEqualTo(TableImportMappingSource.GUESSED);
        assertThat(r.mapping().amountMode()).isEqualTo(AmountMode.DEBIT_CREDIT);
        assertThat(r.mapping().dateFormat()).isEqualTo("dd/MM/yyyy");
        assertThat(r.dateFormats()).isEqualTo(TableImportMapping.DATE_FORMATS);
        assertThat(r.fileSha256()).hasSize(64);
        assertThat(r.alreadyImportedStatementId()).isNull();
        assertThat(count("read_ok")).isEqualTo(1);
    }

    @Test
    void readReturnsTheSavedMappingWhenTheHeadersMatchAndGuessesWhenNot() throws Exception {
        TableImportMapping saved = new TableImportMapping(0, "dd-MM-yyyy", List.of(1), AmountMode.DEBIT_CREDIT, null, 2, 3, null, null, null);
        String signature = TableColumnGuesser.signature(List.of("Date", "Details", "Debit", "Credit", "Balance"));
        wallet.setTableImportMapping(new ObjectMapper().writeValueAsString(Map.of("headerSignature", signature, "mapping", saved)));

        TableImportReadResponse same = service.read(wallet.getId(), "w.csv", csv(CSV), null);
        assertThat(same.mappingSource()).isEqualTo(TableImportMappingSource.SAVED);
        assertThat(same.mapping().dateFormat()).isEqualTo("dd-MM-yyyy");

        wallet.setTableImportMapping(new ObjectMapper().writeValueAsString(Map.of("headerSignature", "0000000000000000", "mapping", saved)));
        assertThat(service.read(wallet.getId(), "w.csv", csv(CSV), null).mappingSource()).isEqualTo(TableImportMappingSource.GUESSED);
    }

    @Test
    void readReportsAnAlreadyImportedFile() {
        Statement s = new Statement();
        s.setId(UUID.randomUUID());
        when(statementRepository.findByAccountIdAndFileSha256(eq(wallet.getId()), any())).thenReturn(List.of(s));

        assertThat(service.read(wallet.getId(), "w.csv", csv(CSV), null).alreadyImportedStatementId()).isEqualTo(s.getId());
    }

    // ---- preview ----

    @Test
    void previewMarksMatchedRowsAlreadyInAndWritesNothing() {
        Transaction coffee = manual(LocalDate.of(2024, 3, 1), "120.00", TransactionType.DEBIT, "coffee");

        TableImportPreviewResponse p = service.preview(wallet.getId(), "w.csv", csv(CSV), null, MAPPING);

        assertThat(p.newCount()).isEqualTo(2);
        assertThat(p.alreadyInCount()).isEqualTo(1);
        assertThat(p.doubtfulCount()).isZero();
        assertThat(p.rows().get(0).status()).isEqualTo(TableImportRowStatus.ALREADY_IN);
        assertThat(p.rows().get(0).matchedTransactionId()).isEqualTo(coffee.getId());
        assertThat(p.rows().get(1).status()).isEqualTo(TableImportRowStatus.NEW);
        assertThat(p.rows().get(0).rowNumber()).isEqualTo(4);
        assertThat(p.rows().get(0).amount()).isEqualByComparingTo("120");
        assertThat(p.rows().get(0).direction()).isEqualTo(TransactionType.DEBIT);
        assertThat(p.periodStart()).isEqualTo(LocalDate.of(2024, 3, 1));
        assertThat(p.periodEnd()).isEqualTo(LocalDate.of(2024, 3, 3));
        assertThat(p.balanceChecked()).isTrue();
        assertThat(p.balanceBreaks()).isEmpty();
        assertThat(fixture.txns).containsExactly(coffee);
        assertThat(fixture.links).isEmpty();
        verify(statementRepository, never()).save(any());
        verify(accountRepository, never()).save(any());
    }

    @Test
    void previewReportsDoubtfulRowsAndBalanceBreaks() {
        String text = """
                Date,Details,Debit,Credit,Balance
                01/03/2024,Coffee Shop,120.00,,880.00
                02/03/2024,Top up,,500.00,9999.00
                not a date,Mystery,5.00,,
                """;

        TableImportPreviewResponse p = service.preview(wallet.getId(), "w.csv", csv(text), null, MAPPING);

        assertThat(p.doubtfulCount()).isEqualTo(1);
        assertThat(p.rows().get(2).status()).isEqualTo(TableImportRowStatus.DOUBTFUL);
        assertThat(p.rows().get(2).doubtReason()).isEqualTo("Date not recognised");
        assertThat(p.balanceBreaks()).hasSize(1);
        assertThat(p.balanceBreaks().get(0).rowNumber()).isEqualTo(3);
    }

    @Test
    void aBadMappingIsA400() {
        TableImportMapping outOfRange = new TableImportMapping(0, "dd/MM/yyyy", List.of(1), AmountMode.SIGNED, 12, null, null, null, null, null);

        assertThatThrownBy(() -> service.preview(wallet.getId(), "w.csv", csv(CSV), null, outOfRange))
                .isInstanceOf(ValidationException.class);
        assertThatThrownBy(() -> service.preview(wallet.getId(), "w.csv", csv(CSV), null, null))
                .isInstanceOf(ValidationException.class);
    }

    // ---- commit ----

    @Test
    void commitCreatesTheStatementAndItsRowsAndKeepsTheFile() {
        Transaction coffee = manual(LocalDate.of(2024, 3, 1), "120.00", TransactionType.DEBIT, "coffee");

        TableImportCommitResponse r = service.commit(wallet.getId(), "w.csv", csv(CSV), null, MAPPING);

        assertThat(r.rowsRead()).isEqualTo(3);
        assertThat(r.matched()).isEqualTo(1);
        assertThat(r.created()).isEqualTo(2);
        assertThat(r.skippedDoubtful()).isZero();
        assertThat(r.rowsRead()).isEqualTo(r.created() + r.matched() + r.skippedDoubtful());

        Statement s = savedStatements.get(0);
        assertThat(s.getId()).isEqualTo(r.statementId());
        assertThat(s.getSource()).isEqualTo(StatementSource.file_upload);
        assertThat(s.getStatementType()).isEqualTo("TABLE_IMPORT");
        assertThat(s.getParserVersion()).isNull();
        assertThat(s.getSourceRef()).isEqualTo("w.csv");
        assertThat(s.getFileSha256()).hasSize(64);
        assertThat(s.getPeriodStart()).isEqualTo(LocalDate.of(2024, 3, 1));
        assertThat(s.getPeriodEnd()).isEqualTo(LocalDate.of(2024, 3, 3));
        assertThat(s.getTransactionCount()).isEqualTo(3);
        assertThat(s.getTotalDebits()).isEqualByComparingTo("150.00");
        assertThat(s.getTotalCredits()).isEqualByComparingTo("500.00");
        assertThat(s.getOpeningBalance()).isEqualByComparingTo("1000.00");
        assertThat(s.getClosingBalance()).isEqualByComparingTo("1350.00");
        assertThat(s.getReviewNotifiedOn()).isNotNull();

        assertThat(fixture.links).hasSize(3);
        assertThat(fixture.txns).hasSize(3).contains(coffee);
        assertThat(coffee.getSourcedDescription()).isEqualTo("Coffee Shop");
        assertThat(fixture.txns.stream().filter(t -> t.getSource() == TransactionSource.file_upload)).hasSize(2);
        assertThat(wallet.getLastStatementDate()).isEqualTo(LocalDate.of(2024, 3, 3));
        assertThat(wallet.getTableImportMapping()).contains("headerSignature").contains("DEBIT_CREDIT");
        verify(attacher).attachDetailed(eq(userId), eq(r.statementId()), any(), eq("w.csv"), eq(true));
        assertThat(count("committed")).isEqualTo(1);
        assertThat(count("invariant_broken")).isZero();
    }

    @Test
    void doubtfulRowsAreNeverPostedAndAreCounted() {
        String text = """
                Date,Details,Debit,Credit,Balance
                01/03/2024,Coffee Shop,120.00,,
                02/03/2024,Weird,,,
                03/03/2024,Both,5.00,5.00,
                """;

        TableImportCommitResponse r = service.commit(wallet.getId(), "w.csv", csv(text), null, MAPPING);

        assertThat(r.rowsRead()).isEqualTo(3);
        assertThat(r.created()).isEqualTo(1);
        assertThat(r.skippedDoubtful()).isEqualTo(2);
        assertThat(fixture.txns).hasSize(1);
        assertThat(savedStatements.get(0).getLinesSkipped()).isEqualTo(2);
        assertThat(savedStatements.get(0).getOpeningBalance()).isNull();
    }

    @Test
    void nothingPostableIsA400AndSavesNothing() {
        String text = "Date,Details,Debit,Credit\n01/03/2024,A,,\n02/03/2024,B,,\n";

        assertThatThrownBy(() -> service.commit(wallet.getId(), "w.csv", csv(text), null, MAPPING))
                .isInstanceOf(ValidationException.class);
        assertThat(savedStatements).isEmpty();
        assertThat(count("commit_failed")).isEqualTo(1);
    }

    @Test
    void theSameFileTwiceIs409() {
        when(statementRepository.existsByAccountIdAndFileSha256(eq(wallet.getId()), any())).thenReturn(true);

        assertThatThrownBy(() -> service.commit(wallet.getId(), "w.csv", csv(CSV), null, MAPPING))
                .isInstanceOfSatisfying(ApiStatusException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getCode()).isEqualTo("STATEMENT_EXISTS");
                });
        assertThat(savedStatements).isEmpty();
        assertThat(fixture.txns).isEmpty();
    }

    @Test
    void aSameFileImportedWhileThisOneWaitsForTheAccountLockIs409() {
        // Not there at the first look, there once the account lock is held.
        when(statementRepository.existsByAccountIdAndFileSha256(eq(wallet.getId()), any())).thenReturn(false, true);

        assertThatThrownBy(() -> service.commit(wallet.getId(), "w.csv", csv(CSV), null, MAPPING))
                .isInstanceOfSatisfying(ApiStatusException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        org.mockito.Mockito.verify(accountRepository).lockById(wallet.getId());
        assertThat(savedStatements).isEmpty();
    }

    @Test
    void aStatementAlreadyCoveringExactlyThesePeriodDatesIs409() {
        when(statementRepository.existsByAccountIdAndPeriodStartAndPeriodEnd(wallet.getId(),
                LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 3))).thenReturn(true);

        assertThatThrownBy(() -> service.commit(wallet.getId(), "w.csv", csv(CSV), null, MAPPING))
                .isInstanceOfSatisfying(ApiStatusException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(savedStatements).isEmpty();
    }

    @Test
    void aBrokenInvariantIsCountedAndLogged() {
        // A creator that drops a row: the matcher links only what it is handed back.
        com.financeos.domain.transaction.match.StatementBatchMatcher matcher = mock(com.financeos.domain.transaction.match.StatementBatchMatcher.class);
        when(matcher.match(any(), any(), anyList(), any())).thenReturn(
                new com.financeos.domain.transaction.match.StatementBatchMatcher.Result(0, 0, 2, 0, 0, List.of()));
        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.getReferenceById(userId)).thenReturn(user);
        TableImportService broken = new TableImportService(accountRepository, statementRepository, matcher,
                mock(ReconciledRefresh.class), userRepository, new ObjectMapper(), meters, mock(PlatformTransactionManager.class));

        TableImportCommitResponse r = broken.commit(wallet.getId(), "w.csv", csv(CSV), null, MAPPING);

        assertThat(r.rowsRead()).isEqualTo(3);
        assertThat(r.created()).isEqualTo(2);
        assertThat(count("invariant_broken")).isEqualTo(1);
        assertThat(count("committed")).isEqualTo(1);
    }

    // ---- delete = undo ----

    @Test
    void deletingTheStatementRemovesWhatTheImportCreatedAndKeepsWhatItMatched() {
        Transaction coffee = manual(LocalDate.of(2024, 3, 1), "120.00", TransactionType.DEBIT, "coffee");
        TableImportCommitResponse r = service.commit(wallet.getId(), "w.csv", csv(CSV), null, MAPPING);
        Statement statement = savedStatements.get(0);

        StatementTransactionRepository links = fixture.statementTransactionRepository;
        when(links.findTransactionIdsByStatementId(statement.getId())).thenReturn(
                fixture.links.stream().map(l -> l.getId().getTransactionId()).toList());
        TransactionRepository txnRepo = fixture.transactionRepository;
        when(txnRepo.findAllByIdInAndUserId(anyList(), eq(userId))).thenAnswer(inv -> {
            Collection<UUID> wanted = inv.getArgument(0);
            return fixture.txns.stream().filter(t -> wanted.contains(t.getId())).toList();
        });
        TransactionService transactionService = mock(TransactionService.class);
        InboxItemStateRepository inbox = mock(InboxItemStateRepository.class);
        when(inbox.findByUserIdAndItemKey(any(), any())).thenReturn(Optional.empty());
        ObligationRefService refs = mock(ObligationRefService.class);
        when(refs.refsFor(anyCollection())).thenReturn(Map.of());
        TransactionLinkRepository linkRepo = mock(TransactionLinkRepository.class);
        when(linkRepo.findDistinctByMembers_Transaction_IdIn(anyCollection())).thenReturn(List.of());
        org.mockito.Mockito.doReturn(List.of()).when(txnRepo).findByAccountIdAndDateRange(any(), any(), any());
        StatementRepository stmtRepo = mock(StatementRepository.class);
        when(stmtRepo.findByIdAndAccount_Id(statement.getId(), wallet.getId())).thenReturn(Optional.of(statement));
        StatementDeletionService deletion = new StatementDeletionService(accountRepository, stmtRepo, links, txnRepo,
                transactionService, linkRepo, refs, new TransactionMatcher(), new ReviewStatusManager(), inbox, mock(AuditLogger.class));

        var response = deletion.delete(wallet.getId(), r.statementId());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<UUID>> captor = ArgumentCaptor.forClass(List.class);
        verify(transactionService, org.mockito.Mockito.atLeastOnce()).batchDelete(captor.capture());
        List<UUID> deleted = captor.getAllValues().stream().flatMap(List::stream).toList();
        Set<UUID> createdIds = new java.util.HashSet<>();
        fixture.txns.stream().filter(t -> t.getSource() == TransactionSource.file_upload).forEach(t -> createdIds.add(t.getId()));
        assertThat(deleted).containsExactlyInAnyOrderElementsOf(createdIds);
        assertThat(deleted).doesNotContain(coffee.getId());
        assertThat(response.transactionsDeleted()).isEqualTo(2);
        assertThat(response.transactionsKept()).isEqualTo(1);
    }
}
