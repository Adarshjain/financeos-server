package com.financeos.domain.ingestion.table;

import com.financeos.domain.categorization.CategoryAssigner;
import com.financeos.core.time.AppTime;
import com.financeos.domain.transaction.TransactionType;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Turns the data rows of a table into dated, signed-by-direction lines under a column mapping, and checks their balances. */
public final class TableRowParser {

    private TableRowParser() {
    }

    /** One row read; {@code doubtReason} non-null means it must not be posted. Fields hold whatever could be read. */
    public record ParsedRow(int rowNumber, LocalDate date, String description, BigDecimal amount, TransactionType direction,
                            BigDecimal balance, String doubtReason, Boolean chainValid) {
        public boolean doubtful() {
            return doubtReason != null;
        }

        ParsedRow withChain(Boolean valid) {
            return new ParsedRow(rowNumber, date, description, amount, direction, balance, doubtReason, valid);
        }
    }

    public record BalanceBreak(int rowNumber, BigDecimal expected, BigDecimal found) {}

    /** The rows' balance check: {@code checked} false when no balance column is mapped or fewer than two rows carry one. */
    public record BalanceCheck(boolean checked, List<ParsedRow> rows, List<BalanceBreak> breaks, List<Integer> chronological) {

        /** Balance before the first checkable row in date order; null when no row carried a balance. */
        public BigDecimal opening() {
            if (chronological.isEmpty()) {
                return null;
            }
            ParsedRow first = rows.get(chronological.get(0));
            return first.balance().subtract(signed(first));
        }

        /** Balance after the last checkable row in date order; null when no row carried a balance. */
        public BigDecimal closing() {
            return chronological.isEmpty() ? null : rows.get(chronological.get(chronological.size() - 1)).balance();
        }
    }

    private static final Pattern BAD_STATUS = Pattern.compile("(?i)fail|declin|pending|cancel|revers");
    private static final Pattern DEBIT_WORDS = Pattern.compile("(?i)debit|\\bdr\\b|paid|sent|withdraw");
    private static final Pattern CREDIT_WORDS = Pattern.compile("(?i)credit|\\bcr\\b|received|added|refund|cashback");
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");
    private static final int MAX_DESCRIPTION = 4000;

    /** Rows with neither a readable date nor a readable amount (blank lines, totals, footers) are left out. */
    public static List<ParsedRow> parse(List<TableLine> data, TableImportMapping m) {
        LocalDate today = AppTime.today();
        List<ParsedRow> out = new ArrayList<>();
        for (TableLine line : data) {
            LocalDate date = TableValues.parseDate(line.get(m.dateColumn()), m.dateFormat());
            Read amount = readAmount(line, m);
            if (date == null && amount.value == null) {
                continue;
            }
            String doubt = null;
            if (date == null) {
                doubt = "Date not recognised";
            } else if (date.isAfter(today)) {
                doubt = "Date is in the future";
            }
            String status = m.statusColumn() == null ? "" : line.get(m.statusColumn());
            if (doubt == null && BAD_STATUS.matcher(status).find()) {
                doubt = "Status says " + status;
            }
            if (doubt == null) {
                doubt = amount.doubt;
            }
            BigDecimal balance = null;
            if (m.balanceColumn() != null) {
                String bt = line.get(m.balanceColumn());
                TableValues.Amount b = TableValues.isEmptyCell(bt) ? null : TableValues.parseAmount(bt);
                if (b != null) {
                    balance = b.negative() || "DEBIT".equals(b.marker()) ? b.value().negate() : b.value();
                }
            }
            out.add(new ParsedRow(line.rowNumber(), date, description(line, m), amount.value, amount.direction, balance, doubt, null));
        }
        return out;
    }

    private static final class Read {
        BigDecimal value;
        TransactionType direction;
        String doubt;
    }

    private static Read readAmount(TableLine line, TableImportMapping m) {
        Read r = new Read();
        switch (m.amountMode()) {
            case DEBIT_CREDIT -> {
                String d = line.get(m.debitColumn());
                String c = line.get(m.creditColumn());
                TableValues.Amount debit = TableValues.isEmptyCell(d) ? null : TableValues.parseAmount(d);
                TableValues.Amount credit = TableValues.isEmptyCell(c) ? null : TableValues.parseAmount(c);
                if (!TableValues.isEmptyCell(d) && debit == null || !TableValues.isEmptyCell(c) && credit == null) {
                    r.doubt = "Amount not recognised";
                    return r;
                }
                boolean hasDebit = debit != null && debit.value().signum() != 0;
                boolean hasCredit = credit != null && credit.value().signum() != 0;
                if (hasDebit && hasCredit) {
                    r.doubt = "Both debit and credit are filled";
                } else if (hasDebit) {
                    r.value = debit.value();
                    r.direction = TransactionType.DEBIT;
                } else if (hasCredit) {
                    r.value = credit.value();
                    r.direction = TransactionType.CREDIT;
                } else {
                    r.doubt = TableValues.isEmptyCell(d) && TableValues.isEmptyCell(c) ? "Amount not recognised" : "Amount is zero";
                }
            }
            case SIGNED, AMOUNT_AND_TYPE -> {
                String text = line.get(m.amountColumn());
                TableValues.Amount a = TableValues.isEmptyCell(text) ? null : TableValues.parseAmount(text);
                if (a == null) {
                    r.doubt = "Amount not recognised";
                    return r;
                }
                if (a.value().signum() == 0) {
                    r.doubt = "Amount is zero";
                    return r;
                }
                r.value = a.value();
                if (a.marker() != null) {
                    r.direction = TransactionType.valueOf(a.marker());
                } else if (m.amountMode() == TableImportMapping.AmountMode.SIGNED) {
                    r.direction = a.negative() ? TransactionType.DEBIT : TransactionType.CREDIT;
                } else {
                    r.direction = typeOf(line.get(m.typeColumn()));
                    if (r.direction == null) {
                        r.doubt = "Type not recognised";
                    }
                }
            }
        }
        return r;
    }

    private static TransactionType typeOf(String text) {
        boolean debit = DEBIT_WORDS.matcher(text).find();
        boolean credit = CREDIT_WORDS.matcher(text).find();
        if (debit == credit) {
            return null;
        }
        return debit ? TransactionType.DEBIT : TransactionType.CREDIT;
    }

    private static String description(TableLine line, TableImportMapping m) {
        List<String> parts = new ArrayList<>();
        for (Integer c : m.descriptionColumns()) {
            String v = line.get(c);
            if (!v.isEmpty()) {
                parts.add(v);
            }
        }
        String joined = String.join(CategoryAssigner.COLUMN_JOINER, parts);
        return joined.length() > MAX_DESCRIPTION ? joined.substring(0, MAX_DESCRIPTION) : joined;
    }

    // ---- balance check ----

    /**
     * Walks the rows that can be checked (date, amount, direction and balance read, not doubtful) in the order the file's
     * dates run and verifies each balance against the previous one and the row's amount. The file order is the dates' order
     * (ascending or descending); when the dates do not decide it (all on one day), the order with fewer breaks wins, file
     * order on a tie. Each checkable row after the first gets chainValid true or false; breaks never stop an import. Two
     * checkable rows with a posted row between them that shows no balance are not compared: that row moved the balance.
     */
    public static BalanceCheck checkBalances(List<ParsedRow> rows, TableImportMapping m) {
        if (m.balanceColumn() == null) {
            return new BalanceCheck(false, rows, List.of(), List.of());
        }
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            ParsedRow r = rows.get(i);
            if (!r.doubtful() && r.date() != null && r.amount() != null && r.direction() != null && r.balance() != null) {
                idx.add(i);
            }
        }
        if (idx.size() < 2) {
            return new BalanceCheck(false, rows, List.of(), idx);
        }
        int asc = 0, desc = 0;
        for (int k = 1; k < idx.size(); k++) {
            int cmp = rows.get(idx.get(k)).date().compareTo(rows.get(idx.get(k - 1)).date());
            if (cmp > 0) asc++;
            else if (cmp < 0) desc++;
        }
        java.util.Set<Integer> gapped = new java.util.HashSet<>();
        for (int k = 1; k < idx.size(); k++) {
            for (int j = idx.get(k - 1) + 1; j < idx.get(k); j++) {
                if (!rows.get(j).doubtful() && rows.get(j).balance() == null) {
                    gapped.add(idx.get(k - 1));
                    break;
                }
            }
        }
        List<Integer> chrono = new ArrayList<>(idx);
        boolean reversed;
        if (asc != desc) {
            reversed = desc > asc;
        } else {
            reversed = breaks(rows, reverse(idx), gapped).size() < breaks(rows, idx, gapped).size();
        }
        if (reversed) {
            chrono = reverse(idx);
        }
        List<BalanceBreak> breaks = breaks(rows, chrono, gapped);
        List<ParsedRow> result = new ArrayList<>(rows);
        java.util.Set<Integer> broken = new java.util.HashSet<>();
        breaks.forEach(b -> broken.add(b.rowNumber()));
        for (int k = 1; k < chrono.size(); k++) {
            ParsedRow r = rows.get(chrono.get(k));
            result.set(chrono.get(k), r.withChain(!broken.contains(r.rowNumber())));
        }
        return new BalanceCheck(true, result, breaks, chrono);
    }

    private static List<Integer> reverse(List<Integer> in) {
        List<Integer> r = new ArrayList<>(in);
        java.util.Collections.reverse(r);
        return r;
    }

    private static BigDecimal signed(ParsedRow r) {
        return r.direction() == TransactionType.CREDIT ? r.amount() : r.amount().negate();
    }

    /** {@code gapped} holds the lower file index of each adjacent checkable pair that must not be compared. */
    private static List<BalanceBreak> breaks(List<ParsedRow> rows, List<Integer> order, java.util.Set<Integer> gapped) {
        List<BalanceBreak> out = new ArrayList<>();
        for (int k = 1; k < order.size(); k++) {
            if (gapped.contains(Math.min(order.get(k - 1), order.get(k)))) continue;
            ParsedRow prev = rows.get(order.get(k - 1));
            ParsedRow cur = rows.get(order.get(k));
            BigDecimal expected = prev.balance().add(signed(cur));
            if (expected.subtract(cur.balance()).abs().compareTo(TOLERANCE) > 0) {
                out.add(new BalanceBreak(cur.rowNumber(), expected, cur.balance()));
            }
        }
        return out;
    }
}
