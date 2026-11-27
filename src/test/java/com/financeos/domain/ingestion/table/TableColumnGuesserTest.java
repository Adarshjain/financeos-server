package com.financeos.domain.ingestion.table;

import com.financeos.domain.ingestion.table.TableImportMapping.AmountMode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TableColumnGuesserTest {

    private static List<TableLine> data(String[]... rows) {
        List<TableLine> out = new ArrayList<>();
        for (int i = 0; i < rows.length; i++) {
            out.add(new TableLine(i + 2, List.of(rows[i])));
        }
        return out;
    }

    @Test
    void debitAndCreditColumnsWithBalance() {
        List<String> h = List.of("Txn Date", "Narration", "Debit", "Credit", "Closing Balance");
        TableImportMapping m = TableColumnGuesser.guess(h, data(
                new String[] {"25/12/2023", "Coffee Shop", "120.00", "", "880.00"},
                new String[] {"26/12/2023", "Top up", "", "500.00", "1,380.00"}));

        assertThat(m.dateColumn()).isZero();
        assertThat(m.dateFormat()).isEqualTo("dd/MM/yyyy");
        assertThat(m.descriptionColumns()).containsExactly(1);
        assertThat(m.amountMode()).isEqualTo(AmountMode.DEBIT_CREDIT);
        assertThat(m.debitColumn()).isEqualTo(2);
        assertThat(m.creditColumn()).isEqualTo(3);
        assertThat(m.balanceColumn()).isEqualTo(4);
        assertThat(m.typeColumn()).isNull();
    }

    @Test
    void amountWithTypeColumnAndStatus() {
        List<String> h = List.of("Date", "Paid To", "Remarks", "Amount", "Transaction Type", "Status");
        TableImportMapping m = TableColumnGuesser.guess(h, data(
                new String[] {"2024-03-01", "Shop A", "snack", "120", "Debit", "Success"},
                new String[] {"2024-03-02", "Shop B", "", "30", "Credit", "Success"}));

        assertThat(m.descriptionColumns()).containsExactly(1, 2);
        assertThat(m.amountMode()).isEqualTo(AmountMode.AMOUNT_AND_TYPE);
        assertThat(m.amountColumn()).isEqualTo(3);
        assertThat(m.typeColumn()).isEqualTo(4);
        assertThat(m.statusColumn()).isEqualTo(5);
        assertThat(m.dateFormat()).isEqualTo("yyyy-MM-dd");
    }

    @Test
    void signedAmountNeedsASignalElseModeStaysUnset() {
        List<String> h = List.of("Date", "Details", "Amount");
        TableImportMapping signed = TableColumnGuesser.guess(h, data(
                new String[] {"01/03/2024", "A", "-120.00"}, new String[] {"02/03/2024", "B", "30.00"}));
        TableImportMapping unsure = TableColumnGuesser.guess(h, data(
                new String[] {"01/03/2024", "A", "120.00"}, new String[] {"02/03/2024", "B", "30.00"}));

        assertThat(signed.amountMode()).isEqualTo(AmountMode.SIGNED);
        assertThat(unsure.amountMode()).isNull();
        assertThat(unsure.amountColumn()).isEqualTo(2);
    }

    @Test
    void ambiguousDatesPickDayFirstAndMonthFirstIsFoundWhenForcedByData() {
        List<String> h = List.of("Date", "Details", "Amount");
        assertThat(TableColumnGuesser.guess(h, data(new String[] {"03/04/2024", "A", "-1"})).dateFormat()).isEqualTo("dd/MM/yyyy");
        assertThat(TableColumnGuesser.guess(h, data(new String[] {"03/04/2024", "A", "-1"}, new String[] {"04/25/2024", "B", "-2"}))
                .dateFormat()).isEqualTo("MM/dd/yyyy");
    }

    @Test
    void unknownHeadersAreNeverInvented() {
        TableImportMapping m = TableColumnGuesser.guess(List.of("Col A", "Col B", "Col C"), data(
                new String[] {"x", "y", "z"}, new String[] {"p", "q", "r"}));

        assertThat(m.dateColumn()).isNull();
        assertThat(m.dateFormat()).isNull();
        assertThat(m.descriptionColumns()).isEmpty();
        assertThat(m.amountMode()).isNull();
        assertThat(m.amountColumn()).isNull();
    }

    @Test
    void dateColumnWithoutAKeywordIsFoundByContent() {
        TableImportMapping m = TableColumnGuesser.guess(List.of("When", "What", "How much"), data(
                new String[] {"01 Mar 2024", "A", "5"}, new String[] {"02 Mar 2024", "B", "6"}));

        assertThat(m.dateColumn()).isZero();
        assertThat(m.dateFormat()).isEqualTo("dd MMM yyyy");
    }

    @Test
    void serialNumberDateColumnIsFoundByKeywordAndByContentAsALastResort() {
        TableImportMapping byHeader = TableColumnGuesser.guess(List.of("Txn Date", "Narration", "Amount"), data(
                new String[] {"45352", "A", "-5"}, new String[] {"45353", "B", "6"}));
        assertThat(byHeader.dateColumn()).isZero();

        TableImportMapping byContent = TableColumnGuesser.guess(List.of("When", "What", "How much"), data(
                new String[] {"45352", "A", "5"}, new String[] {"45353", "B", "6"}));
        assertThat(byContent.dateColumn()).isZero();
    }

    @Test
    void anAmountColumnOfRoundThousandsIsNotTheDateColumnWhenARealDateColumnExists() {
        TableImportMapping m = TableColumnGuesser.guess(List.of("Amount", "Posted", "Narration"), data(
                new String[] {"25000", "01/03/2024", "A"}, new String[] {"30000", "02/03/2024", "B"}));
        assertThat(m.dateColumn()).isEqualTo(1);

        TableImportMapping named = TableColumnGuesser.guess(List.of("Amount", "Date", "Narration"), data(
                new String[] {"25000", "45352", "A"}, new String[] {"30000", "45353", "B"}));
        assertThat(named.dateColumn()).isEqualTo(1);

        TableImportMapping noDate = TableColumnGuesser.guess(List.of("Amount", "Narration"), data(
                new String[] {"25000", "A"}, new String[] {"30000", "B"}));
        assertThat(noDate.dateColumn()).isNull();
    }

    @Test
    void placeholderCellsDoNotSpoilTheAmountColumnGuess() {
        TableImportMapping m = TableColumnGuesser.guess(List.of("Date", "Narration", "Debit", "Credit"), data(
                new String[] {"25/12/2023", "A", "120.00", "-"}, new String[] {"26/12/2023", "B", "-", "500.00"},
                new String[] {"27/12/2023", "C", "--", "40.00"}));
        assertThat(m.amountMode()).isEqualTo(AmountMode.DEBIT_CREDIT);
    }

    @Test
    void signatureIgnoresCaseAndSpacing() {
        assertThat(TableColumnGuesser.signature(List.of(" Date ", "Txn  Details")))
                .isEqualTo(TableColumnGuesser.signature(List.of("date", "txn details")))
                .hasSize(16);
        assertThat(TableColumnGuesser.signature(List.of("date", "amount")))
                .isNotEqualTo(TableColumnGuesser.signature(List.of("date", "details")));
    }
}
