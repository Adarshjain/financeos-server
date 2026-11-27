package com.financeos.domain.ingestion.table;

import com.financeos.core.exception.ValidationException;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.poifs.crypt.EncryptionInfo;
import org.apache.poi.poifs.crypt.EncryptionMode;
import org.apache.poi.poifs.crypt.Encryptor;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TableFileReaderTest {

    private static List<TableLine> csv(String text, Charset cs) {
        return TableFileReader.read(text.getBytes(cs), "wallet.csv", null);
    }

    @Test
    void csvQuotedFieldsKeepCommasQuotesAndLineBreaks() {
        List<TableLine> rows = csv("Date,Details,Amount\n01/03/2024,\"Coffee, Shop\",120.00\n02/03/2024,\"He said \"\"hi\"\"\nthen left\",5\n",
                StandardCharsets.UTF_8);

        assertThat(rows).hasSize(3);
        assertThat(rows.get(1).cells()).containsExactly("01/03/2024", "Coffee, Shop", "120.00");
        assertThat(rows.get(2).cells().get(1)).isEqualTo("He said \"hi\"\nthen left");
        assertThat(rows.get(1).rowNumber()).isEqualTo(2);
    }

    @Test
    void csvSemicolonAndTabDelimitersAreSniffed() {
        assertThat(csv("Date;Details;Amount\n01/03/2024;Tea;10,50\n", StandardCharsets.UTF_8).get(1).cells())
                .containsExactly("01/03/2024", "Tea", "10,50");
        assertThat(csv("Date\tDetails\tAmount\n01/03/2024\tTea\t10\n", StandardCharsets.UTF_8).get(1).cells())
                .containsExactly("01/03/2024", "Tea", "10");
    }

    @Test
    void csvUtf8BomIsStripped() {
        byte[] body = "Date,Details\n01/03/2024,Tea\n".getBytes(StandardCharsets.UTF_8);
        byte[] bytes = new byte[body.length + 3];
        bytes[0] = (byte) 0xEF;
        bytes[1] = (byte) 0xBB;
        bytes[2] = (byte) 0xBF;
        System.arraycopy(body, 0, bytes, 3, body.length);

        assertThat(TableFileReader.read(bytes, "w.csv", null).get(0).cells().get(0)).isEqualTo("Date");
    }

    @Test
    void csvWindows1252FallbackDecodesRupeeAndAccents() {
        Charset cp = Charset.forName("windows-1252");
        List<TableLine> rows = csv("Date,Details\n01/03/2024,Café €5\n", cp);

        assertThat(rows.get(1).cells().get(1)).isEqualTo("Café €5");
    }

    @Test
    void csvBlankRowsAreDropped() {
        assertThat(csv("Date,Details\n\n ,\n01/03/2024,Tea\n", StandardCharsets.UTF_8)).hasSize(2);
    }

    @Test
    void xlsxCellsAreFormattedAndDateCellsComeOutAsIsoDates() throws Exception {
        try (Workbook wb = new XSSFWorkbook()) {
            fill(wb);
            assertSheetRead(toBytes(wb), "w.xlsx");
        }
    }

    @Test
    void xlsCellsAreFormattedAndDateCellsComeOutAsIsoDates() throws Exception {
        try (Workbook wb = new HSSFWorkbook()) {
            fill(wb);
            assertSheetRead(toBytes(wb), "w.xls");
        }
    }

    private static void fill(Workbook wb) {
        Sheet sheet = wb.createSheet("History");
        Row h = sheet.createRow(0);
        h.createCell(0).setCellValue("Date");
        h.createCell(1).setCellValue("Details");
        h.createCell(2).setCellValue("Amount");
        Row r = sheet.createRow(2); // row 2 (0-based) = a blank row 1 above is skipped
        CellStyle dateStyle = wb.createCellStyle();
        dateStyle.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("dd-mmm-yy"));
        r.createCell(0).setCellValue(java.sql.Date.valueOf(LocalDate.of(2024, 3, 1)));
        r.getCell(0).setCellStyle(dateStyle);
        r.createCell(1).setCellValue("Coffee Shop");
        r.createCell(2).setCellValue(120.5);
        Row f = sheet.createRow(3);
        f.createCell(0).setCellValue(java.sql.Date.valueOf(LocalDate.of(2024, 3, 2)));
        f.getCell(0).setCellStyle(dateStyle);
        f.createCell(1).setCellFormula("\"Tea\"&\" Stall\"");
        f.createCell(2).setCellValue(30);
    }

    private static void assertSheetRead(byte[] bytes, String name) {
        List<TableLine> rows = TableFileReader.read(bytes, name, null);

        assertThat(rows).hasSize(3);
        assertThat(rows.get(0).cells()).containsExactly("Date", "Details", "Amount");
        assertThat(rows.get(1).cells()).containsExactly("2024-03-01", "Coffee Shop", "120.5");
        assertThat(rows.get(1).rowNumber()).isEqualTo(3);
        assertThat(rows.get(2).cells()).containsExactly("2024-03-02", "Tea Stall", "30");
    }

    private static byte[] toBytes(Workbook wb) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        wb.write(out);
        return out.toByteArray();
    }

    @Test
    void pdfIsRefusedWithTheExportHint() {
        byte[] pdf = "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.US_ASCII);

        assertThatThrownBy(() -> TableFileReader.read(pdf, "history.pdf", null))
                .isInstanceOf(ValidationException.class)
                .hasMessage(TableFileReader.PDF_MESSAGE);
    }

    @Test
    void otherFileTypesAreRefused() {
        assertThatThrownBy(() -> TableFileReader.read("a,b\n".getBytes(StandardCharsets.UTF_8), "notes.docx", null))
                .isInstanceOf(ValidationException.class);
        assertThatThrownBy(() -> TableFileReader.read(new byte[0], "a.csv", null)).isInstanceOf(ValidationException.class);
    }

    @Test
    void encryptedExcelAsksForAPasswordThenRejectsAWrongOne() throws Exception {
        byte[] encrypted = encrypted("secret-pass");

        assertThatThrownBy(() -> TableFileReader.read(encrypted, "w.xlsx", null))
                .isInstanceOfSatisfying(ValidationException.class,
                        e -> assertThat(e.getDetails()).containsEntry("code", TableFileReader.PASSWORD_REQUIRED));
        assertThatThrownBy(() -> TableFileReader.read(encrypted, "w.xlsx", "wrong"))
                .isInstanceOfSatisfying(ValidationException.class,
                        e -> assertThat(e.getDetails()).containsEntry("code", TableFileReader.WRONG_PASSWORD));
        assertThat(TableFileReader.read(encrypted, "w.xlsx", "secret-pass")).hasSize(1);
    }

    private static byte[] encrypted(String password) throws Exception {
        try (Workbook wb = new XSSFWorkbook()) {
            wb.createSheet("S").createRow(0).createCell(0).setCellValue("Date");
            POIFSFileSystem fs = new POIFSFileSystem();
            EncryptionInfo info = new EncryptionInfo(EncryptionMode.agile);
            Encryptor enc = info.getEncryptor();
            enc.confirmPassword(password);
            try (java.io.OutputStream os = enc.getDataStream(fs)) {
                wb.write(os);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            fs.writeFilesystem(out);
            return out.toByteArray();
        }
    }
}
