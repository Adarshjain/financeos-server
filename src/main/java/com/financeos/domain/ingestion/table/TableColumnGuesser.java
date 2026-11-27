package com.financeos.domain.ingestion.table;

import com.financeos.domain.ingestion.table.TableImportMapping.AmountMode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Guesses a column mapping from header words and cell content; a column it is unsure of stays null. */
final class TableColumnGuesser {

    private TableColumnGuesser() {
    }

    private static final Pattern WORDS = Pattern.compile("[^a-z0-9]+");
    private static final List<String> DESCRIPTION = List.of("description", "narration", "details", "particulars", "remarks",
            "paid to", "received from", "merchant", "comment");
    private static final Set<String> TYPE_WORDS = Set.of("debit", "dr", "credit", "cr", "paid", "sent", "withdrawal", "withdrawn",
            "received", "added", "refund", "cashback", "deposit", "income", "expense", "payment");

    /** First 16 hex chars of the SHA-256 of the headers, trimmed, lower-cased, spaces collapsed, joined by "|". */
    static String signature(List<String> headers) {
        String joined = String.join("|", headers.stream().map(TableColumnGuesser::normalize).toList());
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String normalize(String header) {
        return header == null ? "" : header.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    static TableImportMapping guess(List<String> headers, List<TableLine> data) {
        int n = headers.size();
        List<String> h = headers.stream().map(TableColumnGuesser::normalize).toList();
        Integer date = null, balance = null, status = null, debit = null, credit = null, type = null, amount = null;
        List<Integer> description = new ArrayList<>();
        boolean[] taken = new boolean[n];

        for (int c = 0; c < n; c++) {
            String x = h.get(c);
            if (x.isEmpty()) {
                continue;
            }
            List<String> words = List.of(WORDS.split(x));
            if (date == null && x.contains("date") && dateShare(data, c, true) >= 0.5) {
                date = c;
            } else if (DESCRIPTION.stream().anyMatch(x::contains)) {
                description.add(c);
            } else if (status == null && x.contains("status")) {
                status = c;
            } else if (balance == null && x.contains("balance")) {
                balance = c;
            } else if (debit == null && (x.contains("debit") && !x.contains("credit") || x.contains("withdraw")
                    || words.contains("dr") && !words.contains("cr") || x.equals("paid") || x.equals("paid out"))) {
                debit = c;
            } else if (credit == null && (x.contains("credit") && !x.contains("debit") || x.contains("deposit")
                    || words.contains("cr") && !words.contains("dr") || x.equals("received") || x.equals("added"))) {
                credit = c;
            } else if (type == null && (x.equals("type") || x.endsWith(" type") || x.equals("dr/cr") || x.equals("cr/dr"))) {
                type = c;
            } else if (amount == null && x.contains("amount")) {
                amount = c;
            }
        }
        if (date == null) {
            double best = 0.8;
            for (int c = 0; c < n; c++) {
                double share = dateShare(data, c, false);
                if (share >= best) {
                    best = share;
                    date = c;
                }
            }
        }
        if (date == null) {
            // Last resort: a column of Excel serial numbers, never one already read as an amount or balance by its header.
            double best = 0.8;
            for (int c = 0; c < n; c++) {
                String x = h.get(c);
                if (x.contains("amount") || x.contains("balance") || x.contains("debit") || x.contains("credit")
                        || x.contains("withdraw") || x.contains("deposit")) {
                    continue;
                }
                double share = dateShare(data, c, true);
                if (share >= best) {
                    best = share;
                    date = c;
                }
            }
        }
        if (type == null) {
            for (int c = 0; c < n; c++) {
                if (!h.get(c).isEmpty() && typeShare(data, c) >= 0.8) {
                    type = c;
                    break;
                }
            }
        }
        // Amount columns must read as amounts; a header match alone is not enough.
        debit = ifAmounts(data, debit);
        credit = ifAmounts(data, credit);
        amount = ifAmounts(data, amount);
        balance = ifAmounts(data, balance);

        AmountMode mode = null;
        if (debit != null && credit != null) {
            mode = AmountMode.DEBIT_CREDIT;
        } else if (amount != null) {
            if (type != null) {
                mode = AmountMode.AMOUNT_AND_TYPE;
            } else if (hasSignal(data, amount)) {
                mode = AmountMode.SIGNED;
            }
        }
        String format = null;
        if (date != null) {
            final int dc = date;
            List<String> cells = data.stream().map(l -> l.get(dc)).filter(TableValues::looksLikeDate).toList();
            List<String> formats = TableValues.formatsParsingAll(cells);
            format = formats.isEmpty() ? null : formats.get(0);
        }
        return new TableImportMapping(date, format, description, mode, amount, debit, credit, type, balance, status);
    }

    private static Integer ifAmounts(List<TableLine> data, Integer column) {
        return column != null && amountShare(data, column) >= 0.7 ? column : null;
    }

    private static double dateShare(List<TableLine> data, int c, boolean serials) {
        int filled = 0, dates = 0;
        for (TableLine l : data) {
            String v = l.get(c);
            if (TableValues.isEmptyCell(v)) {
                continue;
            }
            filled++;
            if (TableValues.looksLikeDate(v) || serials && TableValues.excelSerial(v) != null) {
                dates++;
            }
        }
        return filled == 0 ? 0 : (double) dates / filled;
    }

    private static double amountShare(List<TableLine> data, int c) {
        int filled = 0, ok = 0;
        for (TableLine l : data) {
            String v = l.get(c);
            if (TableValues.isEmptyCell(v)) {
                continue;
            }
            filled++;
            if (TableValues.parseAmount(v) != null) {
                ok++;
            }
        }
        return filled == 0 ? 0 : (double) ok / filled;
    }

    private static double typeShare(List<TableLine> data, int c) {
        int filled = 0, ok = 0;
        for (TableLine l : data) {
            String v = l.get(c).toLowerCase(Locale.ROOT);
            if (v.isEmpty()) {
                continue;
            }
            filled++;
            for (String w : WORDS.split(v)) {
                if (TYPE_WORDS.contains(w)) {
                    ok++;
                    break;
                }
            }
        }
        return filled == 0 ? 0 : (double) ok / filled;
    }

    /** True when some amount in the column is written negative or carries Dr/Cr, so its sign carries the direction. */
    private static boolean hasSignal(List<TableLine> data, int c) {
        for (TableLine l : data) {
            TableValues.Amount a = TableValues.parseAmount(l.get(c));
            if (a != null && (a.negative() || a.marker() != null)) {
                return true;
            }
        }
        return false;
    }
}
