package com.financeos.domain.ingestion.table;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TableHeaderFinderTest {

    static List<TableLine> lines(String[]... rows) {
        List<TableLine> out = new ArrayList<>();
        for (int i = 0; i < rows.length; i++) {
            out.add(new TableLine(i + 1, List.of(rows[i])));
        }
        return out;
    }

    @Test
    void headerAtTopIsFound() {
        assertThat(TableHeaderFinder.find(lines(
                new String[] {"Date", "Details", "Amount"},
                new String[] {"01/03/2024", "Coffee Shop", "120.00"},
                new String[] {"02/03/2024", "Tea Stall", "30.00"}))).isZero();
    }

    @Test
    void excelSerialDatesCountAsADatedRow() {
        assertThat(TableHeaderFinder.find(lines(
                new String[] {"Date", "Details", "Amount"},
                new String[] {"45352", "Coffee Shop", "120.00"},
                new String[] {"45353", "Tea Stall", "30.00"}))).isZero();
    }

    @Test
    void titleAndDetailRowsAboveAreSkipped() {
        List<TableLine> l = lines(
                new String[] {"Wallet statement"},
                new String[] {"Name", "Test User"},
                new String[] {"Period", "01 Jan 2024"},
                new String[] {"Date", "Details", "Amount"},
                new String[] {"01/03/2024", "Coffee Shop", "120.00"},
                new String[] {"02/03/2024", "Tea Stall", "30.00"});

        assertThat(TableHeaderFinder.find(l)).isEqualTo(3);
    }

    @Test
    void noDatedRowsMeansNoHeader() {
        assertThat(TableHeaderFinder.find(lines(
                new String[] {"Name", "Note"}, new String[] {"a", "b"}, new String[] {"c", "d"}))).isEqualTo(-1);
    }

    @Test
    void aHeaderBeyondThirtyRowsIsNotSearched() {
        List<TableLine> l = new ArrayList<>();
        for (int i = 0; i < 31; i++) {
            l.add(new TableLine(i + 1, List.of("junk " + i)));
        }
        l.add(new TableLine(32, List.of("Date", "Details")));
        l.add(new TableLine(33, List.of("01/03/2024", "x")));
        l.add(new TableLine(34, List.of("02/03/2024", "y")));

        assertThat(TableHeaderFinder.find(l)).isEqualTo(-1);
    }
}
