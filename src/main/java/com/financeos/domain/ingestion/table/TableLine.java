package com.financeos.domain.ingestion.table;

import java.util.List;

/** One non-blank row of a file: its 1-based line (CSV) or row (Excel) number and its cell texts. */
public record TableLine(int rowNumber, List<String> cells) {

    public String get(Integer column) {
        if (column == null || column < 0 || column >= cells.size()) {
            return "";
        }
        String v = cells.get(column);
        return v == null ? "" : v.trim();
    }
}
