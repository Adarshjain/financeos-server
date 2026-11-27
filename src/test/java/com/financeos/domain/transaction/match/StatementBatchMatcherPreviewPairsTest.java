package com.financeos.domain.transaction.match;

import com.financeos.domain.account.Account;
import com.financeos.domain.account.AccountType;
import com.financeos.domain.statement.Statement;
import com.financeos.domain.transaction.ReviewStatusManager;
import com.financeos.domain.transaction.ReviewType;
import com.financeos.domain.transaction.Transaction;
import com.financeos.domain.transaction.TransactionSource;
import com.financeos.domain.transaction.TransactionType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** The dry run answers what a real match would pair, from the same code, and changes nothing. */
class StatementBatchMatcherPreviewPairsTest {

    private static final LocalDate D1 = LocalDate.of(2026, 3, 1);
    private static final LocalDate D2 = LocalDate.of(2026, 3, 2);
    private static final LocalDate D3 = LocalDate.of(2026, 3, 3);

    private final ReviewStatusManager review = new ReviewStatusManager();
    private final Account wallet = account();

    private static Account account() {
        Account a = new Account();
        a.setId(UUID.randomUUID());
        a.setType(AccountType.generic);
        return a;
    }

    private Transaction seed(MatchFixture f, LocalDate date, String amount, TransactionType type, String text) {
        Transaction t = new Transaction();
        t.setId(UUID.nameUUIDFromBytes((text + date).getBytes()));
        t.setAccount(wallet);
        t.setDate(date);
        t.setAmount(new BigDecimal(amount));
        t.setType(type);
        t.setSource(TransactionSource.manual);
        t.setDescription(text);
        review.transitionTo(t, ReviewType.MANUALLY_REVIEWED);
        return f.store(t);
    }

    private MatchFixture seeded() {
        MatchFixture f = new MatchFixture();
        seed(f, D1, "120.00", TransactionType.DEBIT, "coffee");
        seed(f, D2, "500.00", TransactionType.CREDIT, "top up");
        seed(f, D3, "75.00", TransactionType.DEBIT, "snack one");
        seed(f, D3, "75.00", TransactionType.DEBIT, "snack two");
        return f;
    }

    private static StatementBatchMatcher.Line line(int i, LocalDate d, String amount, TransactionType type, String text) {
        return new StatementBatchMatcher.Line(i, d, new BigDecimal(amount), type, text, null, null, null);
    }

    private static List<StatementBatchMatcher.Line> lines() {
        return List.of(
                line(0, D1, "120.00", TransactionType.DEBIT, "Coffee Shop"),
                line(1, D2, "500.00", TransactionType.CREDIT, "Wallet top up"),
                line(2, D3, "75.00", TransactionType.DEBIT, "Snack"),
                line(3, D3, "75.00", TransactionType.DEBIT, "Snack"),
                line(4, D3, "75.00", TransactionType.DEBIT, "Snack"),
                line(5, D3, "999.00", TransactionType.DEBIT, "Nothing like it"));
    }

    private static Statement statement(UUID id) {
        Statement s = new Statement();
        s.setId(id);
        s.setPeriodStart(D1);
        s.setPeriodEnd(D3);
        return s;
    }

    @Test
    void previewPairsEqualsWhatMatchPairsOnTheSameLedger() {
        MatchFixture dry = seeded();
        MatchFixture real = seeded();
        Statement s = statement(UUID.randomUUID());

        Map<Integer, UUID> preview = dry.matcher.previewPairs(statement(null), wallet, lines());
        StatementBatchMatcher.Result r = real.matcher.match(s, wallet, lines(), unpaired -> {
            Map<Integer, Transaction> made = new LinkedHashMap<>();
            for (StatementBatchMatcher.Line l : unpaired) {
                Transaction t = new Transaction();
                t.setAccount(wallet);
                t.setDate(l.date());
                t.setAmount(l.amount());
                t.setType(l.type());
                t.setSource(TransactionSource.file_upload);
                made.put(l.lineIndex(), real.store(t));
            }
            return made;
        });

        Map<Integer, UUID> paired = new LinkedHashMap<>();
        real.links.forEach(l -> {
            Transaction t = real.find(l.getId().getTransactionId()).orElseThrow();
            if (t.getSource() == TransactionSource.manual) {
                paired.put(l.getLineIndex(), t.getId());
            }
        });
        assertThat(preview).isEqualTo(paired);
        assertThat(preview).hasSize(4);
        assertThat(preview.keySet()).containsExactlyInAnyOrder(0, 1, 2, 3);
        assertThat(r.matched()).isEqualTo(preview.size());
        assertThat(r.created()).isEqualTo(2);
    }

    @Test
    void previewWritesNothingAndTakesNoLock() {
        MatchFixture f = seeded();
        List<Transaction> before = new ArrayList<>(f.txns);
        Transaction coffee = f.txns.get(0);

        f.matcher.previewPairs(statement(null), wallet, lines());

        assertThat(f.txns).containsExactlyElementsOf(before);
        assertThat(f.links).isEmpty();
        assertThat(coffee.getDescription()).isEqualTo("coffee");
        assertThat(coffee.getSourcedDescription()).isNull();
        verify(f.accountRepository, never()).lockById(any());
        verify(f.coverage, never()).invalidateAll();
        verify(f.transactionRepository, never()).saveAll(any());
        verify(f.statementTransactionRepository, never()).saveAll(any());
        verify(f.statementTransactionRepository, never()).findByIdStatementId(any());
    }

    @Test
    void anEmptyLedgerPairsNothing() {
        MatchFixture f = new MatchFixture();

        assertThat(f.matcher.previewPairs(statement(null), wallet, lines())).isEmpty();
        verifyNoInteractions(f.processedMessageRepository);
    }
}
