package com.financeos.domain.ingestion.table;

import com.financeos.core.exception.ValidationException;
import com.financeos.core.time.AppTime;
import com.financeos.domain.ingestion.table.TableImportMapping.AmountMode;
import com.financeos.domain.ingestion.table.TableRowParser.BalanceCheck;
import com.financeos.domain.ingestion.table.TableRowParser.ParsedRow;
import com.financeos.domain.transaction.TransactionType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TableRowParserTest {

    private static List<TableLine> data(String[]... rows) {
        List<TableLine> out = new ArrayList<>();
        for (int i = 0; i < rows.length; i++) {
            out.add(new TableLine(i + 2, List.of(rows[i])));
        }
        return out;
    }

    private static TableImportMapping signed() {
        return new TableImportMapping(0, "dd/MM/yyyy", List.of(1), AmountMode.SIGNED, 2, null, null, null, null, null);
    }

    private static ParsedRow one(TableImportMapping m, String... cells) {
        List<ParsedRow> rows = TableRowParser.parse(data(cells), m);
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    // ---- amount modes ----

    @Test
    void signedAmountNegativeIsDebitPositiveCredit() {
        List<ParsedRow> rows = TableRowParser.parse(data(
                new String[] {"01/03/2024", "Coffee Shop", "-120.50"},
                new String[] {"02/03/2024", "Top up", "₹1,500.00"}), signed());

        assertThat(rows.get(0).direction()).isEqualTo(TransactionType.DEBIT);
        assertThat(rows.get(0).amount()).isEqualByComparingTo("120.50");
        assertThat(rows.get(0).description()).isEqualTo("Coffee Shop");
        assertThat(rows.get(1).direction()).isEqualTo(TransactionType.CREDIT);
        assertThat(rows.get(1).amount()).isEqualByComparingTo("1500");
        assertThat(rows.get(1).doubtful()).isFalse();
    }

    @Test
    void parenthesesAndRupeeWordsAreNegativeAndStripped() {
        assertThat(one(signed(), "01/03/2024", "A", "(45.00)").direction()).isEqualTo(TransactionType.DEBIT);
        assertThat(one(signed(), "01/03/2024", "A", "Rs. 45").amount()).isEqualByComparingTo("45");
        assertThat(one(signed(), "01/03/2024", "A", "INR 1,045.25").amount()).isEqualByComparingTo("1045.25");
    }

    @Test
    void drCrSuffixAndPrefixDecideDirection() {
        assertThat(one(signed(), "01/03/2024", "A", "200.00 Dr").direction()).isEqualTo(TransactionType.DEBIT);
        assertThat(one(signed(), "01/03/2024", "A", "200.00Cr").direction()).isEqualTo(TransactionType.CREDIT);
        assertThat(one(signed(), "01/03/2024", "A", "Dr 75").direction()).isEqualTo(TransactionType.DEBIT);
        assertThat(one(signed(), "01/03/2024", "A", "-30 Cr").direction()).isEqualTo(TransactionType.CREDIT);
    }

    @Test
    void debitCreditColumns() {
        TableImportMapping m = new TableImportMapping(0, "dd/MM/yyyy", List.of(1), AmountMode.DEBIT_CREDIT, null, 2, 3, null, null, null);

        assertThat(one(m, "01/03/2024", "A", "120.00", "").direction()).isEqualTo(TransactionType.DEBIT);
        assertThat(one(m, "01/03/2024", "A", "", "80").direction()).isEqualTo(TransactionType.CREDIT);
        assertThat(one(m, "01/03/2024", "A", "0.00", "80").direction()).isEqualTo(TransactionType.CREDIT);
    }

    @Test
    void placeholderCellsCountAsEmpty() {
        TableImportMapping m = new TableImportMapping(0, "dd/MM/yyyy", List.of(1), AmountMode.DEBIT_CREDIT, null, 2, 3, null, null, null);
        for (String p : new String[] {"-", "--", "—", "NA", "N/A", "nil", "NULL", " n/a "}) {
            ParsedRow credit = one(m, "01/03/2024", "A", p, "80");
            assertThat(credit.direction()).isEqualTo(TransactionType.CREDIT);
            assertThat(credit.doubtful()).isFalse();
            assertThat(one(m, "01/03/2024", "A", "120", p).direction()).isEqualTo(TransactionType.DEBIT);
        }
        assertThat(one(m, "01/03/2024", "A", "-", "-").doubtReason()).isEqualTo("Amount not recognised");
        assertThat(one(signed(), "01/03/2024", "A", "--").doubtReason()).isEqualTo("Amount not recognised");
        TableImportMapping typed = new TableImportMapping(0, "dd/MM/yyyy", List.of(1), AmountMode.AMOUNT_AND_TYPE, 2, null, null, 3, null, null);
        assertThat(one(typed, "01/03/2024", "A", "N/A", "debit").doubtReason()).isEqualTo("Amount not recognised");
    }

    @Test
    void placeholderBalanceIsNoBalanceAndSkipsTheLinkInsteadOfBreaking() {
        List<ParsedRow> rows = TableRowParser.parse(data(
                new String[] {"01/03/2024", "A", "100.00", "", "900.00"},
                new String[] {"02/03/2024", "B", "", "50.00", "950.00"},
                new String[] {"03/03/2024", "C", "25.50", "", "924.50"},
                new String[] {"04/03/2024", "D", "10.00", "", "-"}), withBalance());

        assertThat(rows.get(3).balance()).isNull();
        BalanceCheck c = TableRowParser.checkBalances(rows, withBalance());
        assertThat(c.checked()).isTrue();
        assertThat(c.breaks()).isEmpty();
    }

    @Test
    void rowsAroundAPostedRowWithNoBalanceAreNotCompared() {
        List<ParsedRow> rows = TableRowParser.parse(data(
                new String[] {"01/03/2024", "A", "100.00", "", "900.00"},
                new String[] {"02/03/2024", "B", "40.00", "", "-"},
                new String[] {"03/03/2024", "C", "10.00", "", "850.00"},
                new String[] {"04/03/2024", "D", "", "20.00", "999.00"}), withBalance());

        BalanceCheck c = TableRowParser.checkBalances(rows, withBalance());
        assertThat(c.checked()).isTrue();
        assertThat(c.breaks()).extracting(TableRowParser.BalanceBreak::rowNumber).containsExactly(rows.get(3).rowNumber());
    }

    @Test
    void excelSerialDatesParseWhateverTheFormat() {
        TableImportMapping m = signed();
        assertThat(one(m, "45352", "A", "5").date()).isEqualTo(LocalDate.of(2024, 3, 1));
        assertThat(one(m, "45352.0", "A", "5").date()).isEqualTo(LocalDate.of(2024, 3, 1));
        assertThat(one(m, "45352.75", "A", "5").date()).isEqualTo(LocalDate.of(2024, 3, 1));
        assertThat(one(m, "1234", "A", "5").doubtReason()).isEqualTo("Date not recognised");
    }

    @Test
    void amountAndTypeColumns() {
        TableImportMapping m = new TableImportMapping(0, "dd/MM/yyyy", List.of(1), AmountMode.AMOUNT_AND_TYPE, 2, null, null, 3, null, null);

        assertThat(one(m, "01/03/2024", "A", "10", "Paid").direction()).isEqualTo(TransactionType.DEBIT);
        assertThat(one(m, "01/03/2024", "A", "10", "Money sent").direction()).isEqualTo(TransactionType.DEBIT);
        assertThat(one(m, "01/03/2024", "A", "10", "Withdrawal").direction()).isEqualTo(TransactionType.DEBIT);
        assertThat(one(m, "01/03/2024", "A", "10", "Cashback").direction()).isEqualTo(TransactionType.CREDIT);
        assertThat(one(m, "01/03/2024", "A", "10", "Refund").direction()).isEqualTo(TransactionType.CREDIT);
        assertThat(one(m, "01/03/2024", "A", "10", "Money added").direction()).isEqualTo(TransactionType.CREDIT);
    }

    // ---- every doubtful reason ----

    @Test
    void typeNotRecognisedIsDoubtful() {
        TableImportMapping m = new TableImportMapping(0, "dd/MM/yyyy", List.of(1), AmountMode.AMOUNT_AND_TYPE, 2, null, null, 3, null, null);

        assertThat(one(m, "01/03/2024", "A", "10", "Hold").doubtReason()).isEqualTo("Type not recognised");
    }

    @Test
    void dateNotRecognisedIsDoubtfulWhenTheAmountReads() {
        ParsedRow r = one(signed(), "yesterday", "A", "10");

        assertThat(r.doubtReason()).isEqualTo("Date not recognised");
        assertThat(r.date()).isNull();
    }

    @Test
    void amountNotRecognisedAndZeroAreDoubtfulWhenTheDateReads() {
        assertThat(one(signed(), "01/03/2024", "A", "abc").doubtReason()).isEqualTo("Amount not recognised");
        assertThat(one(signed(), "01/03/2024", "A", "").doubtReason()).isEqualTo("Amount not recognised");
        assertThat(one(signed(), "01/03/2024", "A", "0.00").doubtReason()).isEqualTo("Amount is zero");
    }

    @Test
    void bothDebitAndCreditFilledIsDoubtful() {
        TableImportMapping m = new TableImportMapping(0, "dd/MM/yyyy", List.of(1), AmountMode.DEBIT_CREDIT, null, 2, 3, null, null, null);

        assertThat(one(m, "01/03/2024", "A", "5", "5").doubtReason()).isEqualTo("Both debit and credit are filled");
    }

    @Test
    void futureDateIsDoubtful() {
        String tomorrow = AppTime.today().plusDays(1).format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"));

        assertThat(one(signed(), tomorrow, "A", "5").doubtReason()).isEqualTo("Date is in the future");
    }

    @Test
    void failedPendingCancelledDeclinedAndReversedStatusesAreDoubtful() {
        TableImportMapping m = new TableImportMapping(0, "dd/MM/yyyy", List.of(1), AmountMode.SIGNED, 2, null, null, null, null, 3);

        for (String status : List.of("Failed", "PENDING", "Cancelled", "Declined", "Reversed")) {
            assertThat(one(m, "01/03/2024", "A", "-5", status).doubtReason()).isEqualTo("Status says " + status);
        }
        assertThat(one(m, "01/03/2024", "A", "-5", "Success").doubtful()).isFalse();
    }

    // ---- what is dropped ----

    @Test
    void rowsWithNoDateAndNoAmountAreDroppedSilently() {
        List<ParsedRow> rows = TableRowParser.parse(data(
                new String[] {"01/03/2024", "A", "-5"},
                new String[] {"", "", ""},
                new String[] {"Total", "", ""},
                new String[] {"Closing note", "see app", "n/a"},
                new String[] {"02/03/2024", "B", "7"}), signed());

        assertThat(rows).extracting(ParsedRow::rowNumber).containsExactly(2, 6);
    }

    @Test
    void descriptionColumnsAreJoinedSkippingBlanks() {
        TableImportMapping m = new TableImportMapping(0, "dd/MM/yyyy", List.of(1, 3, 4), AmountMode.SIGNED, 2, null, null, null, null, null);

        assertThat(one(m, "01/03/2024", "Shop", "-5", "", "lunch").description()).isEqualTo("Shop · lunch");
    }

    @Test
    void dateFormatsAndTimeSuffixesParse() {
        assertThat(TableValues.parseDate("1/3/2024 14:05", "dd/MM/yyyy")).isEqualTo(LocalDate.of(2024, 3, 1));
        assertThat(TableValues.parseDate("01-Mar-2024", "dd-MMM-yyyy")).isEqualTo(LocalDate.of(2024, 3, 1));
        assertThat(TableValues.parseDate("01 Mar 24", "dd MMM yy")).isEqualTo(LocalDate.of(2024, 3, 1));
        assertThat(TableValues.parseDate("03/25/2024", "MM/dd/yyyy")).isEqualTo(LocalDate.of(2024, 3, 25));
        assertThat(TableValues.parseDate("2024-03-01 10:00:00", "dd/MM/yyyy")).isEqualTo(LocalDate.of(2024, 3, 1));
        assertThat(TableValues.parseDate("31/02/2024", "dd/MM/yyyy")).isNull();
        assertThat(TableValues.parseDate("01.03.2024 9:30 PM", "dd.MM.yyyy")).isEqualTo(LocalDate.of(2024, 3, 1));
    }

    // ---- mapping validation ----

    @Test
    void mappingValidationNamesWhatIsMissingOrOutOfRange() {
        assertThatThrownBy(() -> new TableImportMapping(null, "dd/MM/yyyy", List.of(), AmountMode.SIGNED, 1, null, null, null, null, null).validate(3))
                .isInstanceOf(ValidationException.class);
        assertThatThrownBy(() -> new TableImportMapping(0, "dd/MM/yy", List.of(), AmountMode.SIGNED, 1, null, null, null, null, null).validate(3))
                .isInstanceOf(ValidationException.class);
        assertThatThrownBy(() -> new TableImportMapping(0, "dd/MM/yyyy", List.of(), AmountMode.DEBIT_CREDIT, null, 1, null, null, null, null).validate(3))
                .isInstanceOf(ValidationException.class);
        assertThatThrownBy(() -> new TableImportMapping(0, "dd/MM/yyyy", List.of(), AmountMode.AMOUNT_AND_TYPE, 1, null, null, null, null, null).validate(3))
                .isInstanceOf(ValidationException.class);
        assertThatThrownBy(() -> new TableImportMapping(0, "dd/MM/yyyy", List.of(9), AmountMode.SIGNED, 1, null, null, null, null, null).validate(3))
                .isInstanceOf(ValidationException.class);
        new TableImportMapping(0, "dd/MM/yyyy", List.of(2), AmountMode.SIGNED, 1, null, null, null, null, null).validate(3);
    }

    // ---- balance check ----

    private static TableImportMapping withBalance() {
        return new TableImportMapping(0, "dd/MM/yyyy", List.of(1), AmountMode.DEBIT_CREDIT, null, 2, 3, null, 4, null);
    }

    @Test
    void ascendingChainIsVerifiedAndOpeningAndClosingDerived() {
        List<ParsedRow> rows = TableRowParser.parse(data(
                new String[] {"01/03/2024", "A", "100.00", "", "900.00"},
                new String[] {"02/03/2024", "B", "", "50.00", "950.00"},
                new String[] {"03/03/2024", "C", "25.50", "", "924.50"}), withBalance());

        BalanceCheck c = TableRowParser.checkBalances(rows, withBalance());

        assertThat(c.checked()).isTrue();
        assertThat(c.breaks()).isEmpty();
        assertThat(c.rows()).extracting(ParsedRow::chainValid).containsExactly(null, true, true);
        assertThat(c.opening()).isEqualByComparingTo("1000.00");
        assertThat(c.closing()).isEqualByComparingTo("924.50");
    }

    @Test
    void descendingFileIsVerifiedInDateOrder() {
        List<ParsedRow> rows = TableRowParser.parse(data(
                new String[] {"03/03/2024", "C", "25.50", "", "924.50"},
                new String[] {"02/03/2024", "B", "", "50.00", "950.00"},
                new String[] {"01/03/2024", "A", "100.00", "", "900.00"}), withBalance());

        BalanceCheck c = TableRowParser.checkBalances(rows, withBalance());

        assertThat(c.breaks()).isEmpty();
        assertThat(c.rows()).extracting(ParsedRow::chainValid).containsExactly(true, true, null);
        assertThat(c.opening()).isEqualByComparingTo("1000.00");
        assertThat(c.closing()).isEqualByComparingTo("924.50");
    }

    @Test
    void aBreakIsReportedWithExpectedAndFoundAndNeverBlocks() {
        List<ParsedRow> rows = TableRowParser.parse(data(
                new String[] {"01/03/2024", "A", "100.00", "", "900.00"},
                new String[] {"02/03/2024", "B", "", "50.00", "999.00"},
                new String[] {"03/03/2024", "C", "25.50", "", "973.50"}), withBalance());

        BalanceCheck c = TableRowParser.checkBalances(rows, withBalance());

        assertThat(c.checked()).isTrue();
        assertThat(c.breaks()).hasSize(1);
        assertThat(c.breaks().get(0).rowNumber()).isEqualTo(3);
        assertThat(c.breaks().get(0).expected()).isEqualByComparingTo("950.00");
        assertThat(c.breaks().get(0).found()).isEqualByComparingTo("999.00");
        assertThat(c.rows()).extracting(ParsedRow::chainValid).containsExactly(null, false, true);
        assertThat(c.rows()).noneMatch(ParsedRow::doubtful);
    }

    @Test
    void sameDayRowsPickTheOrderWithFewerBreaks() {
        List<ParsedRow> rows = TableRowParser.parse(data(
                new String[] {"01/03/2024", "C", "25.00", "", "75.00"},
                new String[] {"01/03/2024", "B", "", "50.00", "100.00"},
                new String[] {"01/03/2024", "A", "100.00", "", "50.00"}), withBalance());

        BalanceCheck c = TableRowParser.checkBalances(rows, withBalance());

        assertThat(c.breaks()).isEmpty();
        assertThat(c.closing()).isEqualByComparingTo("75.00");
    }

    @Test
    void noBalanceColumnOrTooFewBalancesMeansNotChecked() {
        List<ParsedRow> rows = TableRowParser.parse(data(new String[] {"01/03/2024", "A", "-5"}), signed());

        assertThat(TableRowParser.checkBalances(rows, signed()).checked()).isFalse();
        List<ParsedRow> one = TableRowParser.parse(data(new String[] {"01/03/2024", "A", "100.00", "", "900.00"}), withBalance());
        BalanceCheck c = TableRowParser.checkBalances(one, withBalance());
        assertThat(c.checked()).isFalse();
        assertThat(c.opening()).isEqualByComparingTo(new BigDecimal("1000.00"));
    }
}
