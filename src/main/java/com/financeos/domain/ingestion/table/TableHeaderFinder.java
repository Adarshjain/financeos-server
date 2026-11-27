package com.financeos.domain.ingestion.table;

import java.util.List;

/** Finds the header row of a file that may carry titles or account details above its table. */
final class TableHeaderFinder {

    static final int SEARCH_ROWS = 30;

    private TableHeaderFinder() {
    }

    /**
     * Index (in {@code lines}) of the first row within the first {@value #SEARCH_ROWS} that has at least two text cells and is
     * followed by a row with a date in some column that the row after it (when there is one) also has a date in. The second
     * date keeps a "Period | 01 Jan 2024" line of details above the table from passing as its data. -1 when none.
     */
    static int find(List<TableLine> lines) {
        int limit = Math.min(lines.size() - 1, SEARCH_ROWS);
        for (int i = 0; i < limit; i++) {
            if (textCells(lines.get(i)) < 2) {
                continue;
            }
            TableLine next = lines.get(i + 1);
            TableLine third = i + 2 < lines.size() ? lines.get(i + 2) : null;
            for (int c = 0; c < next.cells().size(); c++) {
                if (!TableValues.looksLikeDate(next.get(c)) && TableValues.excelSerial(next.get(c)) == null) {
                    continue;
                }
                if (third == null || TableValues.looksLikeDate(third.get(c)) || TableValues.excelSerial(third.get(c)) != null) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int textCells(TableLine line) {
        int n = 0;
        for (String cell : line.cells()) {
            String t = cell == null ? "" : cell.trim();
            if (!t.isEmpty() && TableValues.parseAmount(t) == null && !TableValues.looksLikeDate(t)) {
                n++;
            }
        }
        return n;
    }
}
