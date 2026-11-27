package com.financeos.domain.ingestion.table;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads dates and amounts out of cell text. */
final class TableValues {

    private TableValues() {
    }

    private static final Pattern TRAILING_TIME =
            Pattern.compile("[ T]\\d{1,2}:\\d{2}(:\\d{2})?(\\.\\d+)?\\s*([aApP][mM])?$");

    private static final DateTimeFormatter ISO = formatter("yyyy-MM-dd");

    private static final java.util.Map<String, DateTimeFormatter> FORMATTERS = new java.util.LinkedHashMap<>();

    static {
        for (String f : TableImportMapping.DATE_FORMATS) {
            FORMATTERS.put(f, formatter(f));
        }
    }

    private static DateTimeFormatter formatter(String pattern) {
        // Strict resolution (31/02 is no date); one-digit day and month are accepted whatever the pattern's width.
        String p = pattern.replace("yyyy", "uuuu").replace("yy", "uu").replace("dd", "d");
        if (!p.contains("MMM")) {
            p = p.replace("MM", "M");
        }
        return new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(p)
                .toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT);
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("(?i)-+|—|–|n/?a|nil|null");
    private static final Pattern SERIAL = Pattern.compile("\\d{5}(\\.\\d+)?");

    /** True for a cell with nothing in it, or only a placeholder such as "-", "--", "NA", "N/A", "nil" or "null". */
    static boolean isEmptyCell(String text) {
        if (text == null) {
            return true;
        }
        String t = text.trim();
        return t.isEmpty() || PLACEHOLDER.matcher(t).matches();
    }

    /** The date of an Excel serial (1900 date system) written as plain text between 20000 and 80000; null otherwise. */
    static LocalDate excelSerial(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        if (!SERIAL.matcher(t).matches()) {
            return null;
        }
        double v = Double.parseDouble(t);
        if (v < 20000 || v >= 80000) {
            return null;
        }
        return org.apache.poi.ss.usermodel.DateUtil.getLocalDateTime(v).toLocalDate();
    }

    /** The date in {@code text} under {@code format} (or ISO yyyy-MM-dd, which is never ambiguous); null when it is none. */
    static LocalDate parseDate(String text, String format) {
        LocalDate serial = excelSerial(text);
        if (serial != null) {
            return serial;
        }
        String t = cleanDate(text);
        if (t == null) {
            return null;
        }
        DateTimeFormatter f = format == null ? null : FORMATTERS.get(format);
        if (f != null) {
            LocalDate d = tryParse(t, f);
            if (d != null) {
                return d;
            }
        }
        return tryParse(t, ISO);
    }

    /** True when the cell parses as a date under any supported format. */
    static boolean looksLikeDate(String text) {
        String t = cleanDate(text);
        if (t == null) {
            return false;
        }
        for (DateTimeFormatter f : FORMATTERS.values()) {
            if (tryParse(t, f) != null) {
                return true;
            }
        }
        return false;
    }

    /** The supported formats under which every non-blank cell parses; day-first ones come before month-first. */
    static List<String> formatsParsingAll(List<String> cells) {
        List<String> texts = cells.stream().filter(c -> c != null && !c.isBlank()).toList();
        if (texts.isEmpty()) {
            return List.of();
        }
        return TableImportMapping.DATE_FORMATS.stream().filter(f -> {
            DateTimeFormatter df = FORMATTERS.get(f);
            for (String c : texts) {
                String t = cleanDate(c);
                if (t == null || tryParse(t, df) == null) {
                    return false;
                }
            }
            return true;
        }).toList();
    }

    private static String cleanDate(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        if (t.isEmpty()) {
            return null;
        }
        Matcher m = TRAILING_TIME.matcher(t);
        if (m.find()) {
            t = t.substring(0, m.start()).trim();
        }
        return t.isEmpty() ? null : t;
    }

    private static LocalDate tryParse(String t, DateTimeFormatter f) {
        try {
            return LocalDate.parse(t, f);
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }

    // ---- amounts ----

    /** An amount read from a cell: magnitude, whether it was written negative, and a Dr/Cr marker (DEBIT, CREDIT or null). */
    record Amount(BigDecimal value, boolean negative, String marker) {
    }

    private static final Pattern CURRENCY = Pattern.compile("(?i)₹|rs\\.?|inr");
    private static final Pattern NUMBER = Pattern.compile("\\d+(\\.\\d+)?|\\.\\d+");
    private static final Pattern SUFFIX = Pattern.compile("(?i)(dr|cr)\\.?$");
    private static final Pattern PREFIX = Pattern.compile("(?i)^(dr|cr)\\.?");

    /** Null when the text is not an amount. Blank text is not an amount either; callers check blank first. */
    static Amount parseAmount(String text) {
        if (text == null) {
            return null;
        }
        String t = CURRENCY.matcher(text.trim()).replaceAll("").replace(",", "").replaceAll("\\s+", "");
        if (t.isEmpty()) {
            return null;
        }
        String marker = null;
        Matcher sm = SUFFIX.matcher(t);
        if (sm.find()) {
            marker = sm.group(1).equalsIgnoreCase("dr") ? "DEBIT" : "CREDIT";
            t = t.substring(0, sm.start());
        } else {
            Matcher pm = PREFIX.matcher(t);
            if (pm.find()) {
                marker = pm.group(1).equalsIgnoreCase("dr") ? "DEBIT" : "CREDIT";
                t = t.substring(pm.end());
            }
        }
        boolean negative = false;
        if (t.startsWith("(") && t.endsWith(")") && t.length() > 2) {
            negative = true;
            t = t.substring(1, t.length() - 1);
        }
        if (t.startsWith("-")) {
            negative = true;
            t = t.substring(1);
        } else if (t.startsWith("+")) {
            t = t.substring(1);
        }
        if (t.endsWith("-")) {
            negative = true;
            t = t.substring(0, t.length() - 1);
        }
        if (!NUMBER.matcher(t).matches()) {
            return null;
        }
        return new Amount(new BigDecimal(t), negative, marker);
    }
}
