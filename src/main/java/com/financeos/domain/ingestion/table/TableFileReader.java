package com.financeos.domain.ingestion.table;

import com.financeos.core.exception.ValidationException;
import com.financeos.statement.parser.FileType;
import com.financeos.statement.parser.StatementParseException;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reads an Excel (first sheet) or CSV file into rows of cell texts; blank rows are dropped. Excel date cells come out as
 * yyyy-MM-dd whatever their display format.
 */
public final class TableFileReader {

    /** The {@code code} detail of the 400 the client turns into a password prompt. */
    public static final String PASSWORD_REQUIRED = "PASSWORD_REQUIRED";
    public static final String WRONG_PASSWORD = "WRONG_PASSWORD";
    static final String PDF_MESSAGE =
            "Wallet PDFs can't be read yet. Export the history as Excel or CSV from the wallet app and upload that.";

    private TableFileReader() {
    }

    public static List<TableLine> read(byte[] bytes, String fileName, String password) {
        if (bytes == null || bytes.length == 0) {
            throw new ValidationException("The file is empty.");
        }
        FileType type = null;
        try {
            type = FileType.detect(bytes);
        } catch (StatementParseException ignored) {
            // neither PDF nor Excel: CSV is tried below
        }
        if (type == FileType.PDF) {
            throw new ValidationException(PDF_MESSAGE);
        }
        if (type == FileType.XLSX || type == FileType.XLS) {
            return readExcel(bytes, password);
        }
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (!name.endsWith(".csv") && !name.endsWith(".txt")) {
            throw new ValidationException("Upload an Excel or CSV file.");
        }
        return readCsv(bytes);
    }

    // ---- Excel ----

    private static List<TableLine> readExcel(byte[] bytes, String password) {
        boolean tried = password != null && !password.isBlank();
        try (Workbook workbook = tried
                ? WorkbookFactory.create(new ByteArrayInputStream(bytes), password)
                : WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            if (workbook.getNumberOfSheets() == 0) {
                throw new ValidationException("The file has no sheets.");
            }
            Sheet sheet = workbook.getSheetAt(0);
            DataFormatter formatter = new DataFormatter(Locale.US);
            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            List<TableLine> out = new ArrayList<>();
            for (Row row : sheet) {
                int last = row.getLastCellNum();
                if (last <= 0) {
                    continue;
                }
                List<String> cells = new ArrayList<>(last);
                boolean any = false;
                for (int c = 0; c < last; c++) {
                    Cell cell = row.getCell(c);
                    String text = cell == null ? "" : cellText(cell, formatter, evaluator);
                    any |= !text.isBlank();
                    cells.add(text);
                }
                if (any) {
                    out.add(new TableLine(row.getRowNum() + 1, cells));
                }
            }
            return out;
        } catch (EncryptedDocumentException e) {
            throw new ValidationException(tried
                    ? "That password didn't open the file."
                    : "This Excel file is password-protected.",
                    Map.of("code", tried ? WRONG_PASSWORD : PASSWORD_REQUIRED));
        } catch (ValidationException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new ValidationException("The Excel file could not be read.");
        }
    }

    private static String cellText(Cell cell, DataFormatter formatter, FormulaEvaluator evaluator) {
        CellType type = cell.getCellType() == CellType.FORMULA ? evaluator.evaluateFormulaCell(cell) : cell.getCellType();
        if (type == CellType.NUMERIC) {
            if (DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate().toString();
            }
            return BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
        }
        String text = formatter.formatCellValue(cell, evaluator);
        return text == null ? "" : text.trim();
    }

    // ---- CSV ----

    private static List<TableLine> readCsv(byte[] bytes) {
        String text = decode(bytes);
        char delimiter = sniffDelimiter(text);
        List<TableLine> out = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        int line = 1;
        int rowLine = 1;
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < n && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    if (c == '\n') {
                        line++;
                    }
                    cell.append(c);
                }
            } else if (c == '"' && cell.toString().isBlank()) {
                cell.setLength(0);
                quoted = true;
            } else if (c == delimiter) {
                row.add(cell.toString().trim());
                cell.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') {
                    i++;
                }
                row.add(cell.toString().trim());
                cell.setLength(0);
                addIfAny(out, rowLine, row);
                row = new ArrayList<>();
                line++;
                rowLine = line;
            } else {
                cell.append(c);
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString().trim());
            addIfAny(out, rowLine, row);
        }
        return out;
    }

    private static void addIfAny(List<TableLine> out, int rowNumber, List<String> row) {
        if (row.stream().anyMatch(s -> !s.isBlank())) {
            out.add(new TableLine(rowNumber, row));
        }
    }

    /** UTF-8 (BOM removed) when the bytes are valid UTF-8, else windows-1252. */
    static String decode(byte[] bytes) {
        int from = bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF ? 3 : 0;
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, from, bytes.length - from)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, from, bytes.length - from, Charset.forName("windows-1252"));
        }
    }

    /** The delimiter (comma, semicolon or tab) that appears most outside quotes in the first lines. */
    static char sniffDelimiter(String text) {
        char[] candidates = {',', ';', '\t'};
        int[] counts = new int[candidates.length];
        boolean quoted = false;
        int lines = 0;
        for (int i = 0; i < text.length() && lines < 10; i++) {
            char c = text.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted) {
                if (c == '\n') {
                    lines++;
                }
                for (int k = 0; k < candidates.length; k++) {
                    if (c == candidates[k]) {
                        counts[k]++;
                    }
                }
            }
        }
        int best = 0;
        for (int k = 1; k < counts.length; k++) {
            if (counts[k] > counts[best]) {
                best = k;
            }
        }
        return counts[best] == 0 ? ',' : candidates[best];
    }
}
