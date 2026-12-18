package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.WorkbookGuard;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.AbstractList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * The limits an upload must clear before it can cost the shared backend its heap
 * (PR #525 review): zip bombs in .docx/.xlsx, decode bombs in PDFs, and the row, page,
 * glyph and merged-cell caps. Every refusal is a clean BAD_FILE, never an OOM.
 */
class SourceFileReaderLimitsTest {

    @AfterEach
    void restoreProcessLimits() {
        WorkbookGuard.applyLimits();
    }

    private static void refused(byte[] bytes, String name, String message) {
        assertThatThrownBy(() -> SourceFileReader.read(bytes, name))
                .isInstanceOf(AiFormatException.class)
                .satisfies(e -> assertThat(((AiFormatException) e).reason()).isEqualTo(AiFormatException.Reason.BAD_FILE))
                .hasMessageContaining(message);
    }

    /** What a fresh JVM has before anything set POI's limits: POI's own, looser defaults. */
    private static void loosenPoiLimitsAsInAFreshJvm() {
        ZipSecureFile.setMinInflateRatio(0.0);
        ZipSecureFile.setMaxEntrySize(0xFFFFFFFFL);
    }

    // ------------------------------------------------------------------ zip bombs

    /**
     * PR #561 review M1: a sheet packed to 0.03 passes this reader's own 100:1 pre-scan and
     * is refused by WorkbookGuard's 0.05 ratio; the refusal keeps the guard's code so the
     * AI-format screen can say it in Arabic too.
     */
    @Test
    void aWorkbookTheGuardRefusesKeepsTheGuardsCode() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zip.write("<x/>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
            zip.write(com.datagami.rentaxis.core.service.WorkbookGuardTest.noteLikeXml(2L * 1024 * 1024));
            zip.closeEntry();
        }
        assertThatThrownBy(() -> SourceFileReader.read(bytes.toByteArray(), "roll.xlsx"))
                .isInstanceOf(AiFormatException.class)
                .hasMessage(WorkbookGuard.UNREADABLE)
                .satisfies(e -> assertThat(((AiFormatException) e).detailCode()).isEqualTo(WorkbookGuard.UNREADABLE_CODE));
    }

    /** One part of ~200 MB of zeros (a few hundred KB packed), plus whatever else makes it look real. */
    private static byte[] zipBomb(String bombPart, String... otherParts) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String p : otherParts) {
                zip.putNextEntry(new ZipEntry(p));
                zip.write("<x/>".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry(bombPart));
            byte[] zeros = new byte[1024 * 1024];
            for (int i = 0; i < 200; i++) zip.write(zeros);
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    @Test
    void aDocxZipBombIsRefusedByThePreScanEvenAsTheFirstReadOfAFreshJvm() throws Exception {
        byte[] bomb = zipBomb("word/document.xml", "[Content_Types].xml", "_rels/.rels");
        assertThat(bomb.length).isLessThan((int) SourceFileReader.MAX_FILE_BYTES);
        loosenPoiLimitsAsInAFreshJvm();
        refused(bomb, "roll.docx", SourceFileReader.TOO_MUCH_DATA);
    }

    @Test
    void anXlsxZipBombIsRefusedByThePreScan() throws Exception {
        byte[] bomb = zipBomb("xl/worksheets/sheet1.xml", "[Content_Types].xml", "_rels/.rels", "xl/workbook.xml");
        loosenPoiLimitsAsInAFreshJvm();
        refused(bomb, "roll.xlsx", SourceFileReader.TOO_MUCH_DATA);
    }

    @Test
    void aZipWithThousandsOfPartsIsRefused() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (int i = 0; i <= SourceFileReader.MAX_ZIP_ENTRIES; i++) {
                zip.putNextEntry(new ZipEntry("p" + i));
                zip.closeEntry();
            }
        }
        refused(bytes.toByteArray(), "roll.docx", "internal parts");
    }

    /**
     * A real .docx whose part {@code partName} is replaced by (or added as) about
     * {@code xmlBytes} of paragraph XML that packs about 8:1, so no ratio check sees it.
     */
    private static byte[] docxWithLargePart(String partName, int xmlBytes) throws IOException {
        byte[] base;
        try (XWPFDocument doc = new XWPFDocument()) {
            doc.createParagraph().createRun().setText("Unit    Rent");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.write(out);
            base = out.toByteArray();
        }
        java.util.Random random = new java.util.Random(11);
        StringBuilder xml = new StringBuilder(xmlBytes + 200).append(
                "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>");
        while (xml.length() < xmlBytes) {
            xml.append("<w:p><w:r><w:t>Unit ").append(random.nextInt(1_000_000))
                    .append(" rent ").append(random.nextInt(1_000_000)).append("</w:t></w:r></w:p>");
        }
        xml.append("</w:body></w:document>");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        boolean replaced = false;
        try (java.util.zip.ZipInputStream in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(base));
             ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.setLevel(9);
            java.util.zip.ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                zip.putNextEntry(new ZipEntry(e.getName()));
                if (e.getName().equals(partName)) {
                    zip.write(xml.toString().getBytes(StandardCharsets.UTF_8));
                    replaced = true;
                } else {
                    in.transferTo(zip);
                }
                zip.closeEntry();
            }
            if (!replaced) {
                zip.putNextEntry(new ZipEntry(partName));
                zip.write(xml.toString().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    @Test
    void aDocxWhoseDocumentXmlIsTooLargeToParseIsRefusedBeforePoiSeesIt() throws Exception {
        int size = (int) SourceFileReader.MAX_DOCX_PART_BYTES + 1024 * 1024;
        byte[] docx = docxWithLargePart("word/document.xml", size);
        // Under every other limit: the upload size, the zip total and the zip ratio.
        assertThat(docx.length).isLessThan((int) SourceFileReader.MAX_FILE_BYTES);
        assertThat((long) size).isLessThan(SourceFileReader.MAX_ZIP_UNPACKED_BYTES);
        assertThat(size / docx.length).isLessThan(SourceFileReader.MAX_ZIP_RATIO);
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10),
                () -> refused(docx, "roll.docx", SourceFileReader.TOO_MUCH_DATA));
    }

    @Test
    void aDocxPartIsHeldToTheLimitWhateverItsName() throws Exception {
        // The main part is whatever _rels/.rels names, so the limit is on every part.
        byte[] docx = docxWithLargePart("word/main.xml", (int) SourceFileReader.MAX_DOCX_PART_BYTES + 1024 * 1024);
        assertThatThrownBy(() -> SourceFileReader.preScanZip(docx, SourceFileReader.MAX_DOCX_PART_BYTES,
                SourceFileReader.MAX_DOCX_UNPACKED_BYTES))
                .isInstanceOf(AiFormatException.class)
                .hasMessage(SourceFileReader.TOO_MUCH_DATA);
    }

    @Test
    void aDocxUnderThePartLimitIsRead() throws Exception {
        byte[] docx = docxWithLargePart("word/document.xml", 100_000); // ~1,800 paragraphs: under the row limit too
        assertThat(SourceFileReader.read(docx, "roll.docx")).isNotEmpty();
    }

    @Test
    void readingADocxAppliesPoisLimitsFirst() throws Exception {
        byte[] docx;
        try (XWPFDocument doc = new XWPFDocument()) {
            doc.createParagraph().createRun().setText("Unit    Rent");
            doc.createParagraph().createRun().setText("G01    60000");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.write(out);
            docx = out.toByteArray();
        }
        loosenPoiLimitsAsInAFreshJvm();
        SourceFileReader.read(docx, "roll.docx");
        assertThat(ZipSecureFile.getMinInflateRatio()).isEqualTo(WorkbookGuard.MIN_INFLATE_RATIO);
        assertThat(ZipSecureFile.getMaxEntrySize()).isEqualTo(WorkbookGuard.MAX_ENTRY_BYTES);
    }

    // ------------------------------------------------------------------ Word tables

    /**
     * A Word document with one table per entry of {@code rowsPerTable}, each row {@code cols}
     * cells wide. Every cell holds a UUID: XML that repeats itself exactly is refused by POI's
     * inflate-ratio check before any table is read.
     */
    private static XWPFDocument docxWithTables(int cols, int... rowsPerTable) {
        XWPFDocument doc = new XWPFDocument();
        for (int t = 0; t < rowsPerTable.length; t++) {
            XWPFTable table = doc.createTable(rowsPerTable[t], cols);
            for (int r = 0; r < rowsPerTable[t]; r++) {
                for (int c = 0; c < cols; c++) table.getRow(r).getCell(c).setText("T" + t + "R" + r + "C" + c + " " + java.util.UUID.randomUUID());
            }
        }
        return doc;
    }

    @Test
    void aWordTablePastTheRowCapIsRefusedWhileItIsRead() throws Exception {
        // A cap of 5 rows with a table of 10: refused inside the loop that reads the table (the
        // check after the loop only knows the real cap, 3000).
        try (XWPFDocument doc = docxWithTables(2, 10)) {
            assertThatThrownBy(() -> SourceFileReader.docxTables(doc, "roll", 5, 1_000, 10))
                    .isInstanceOf(AiFormatException.class)
                    .hasMessageContaining("'roll table 1' has more than 5 rows");
        }
        // The real caps: 3000 data rows plus a header are read, one more is refused.
        try (XWPFDocument doc = docxWithTables(1, SourceFileReader.MAX_ROWS_PER_TABLE + 1)) {
            assertThat(SourceFileReader.docxTables(doc, "roll", SourceFileReader.MAX_ROWS_PER_TABLE,
                    SourceFileReader.MAX_DOCX_CELLS, SourceFileReader.MAX_DOCX_TABLES).get(0).rows())
                    .hasSize(SourceFileReader.MAX_ROWS_PER_TABLE + 1);
        }
        try (XWPFDocument doc = docxWithTables(1, SourceFileReader.MAX_ROWS_PER_TABLE + 2)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.write(out);
            refused(out.toByteArray(), "roll.docx", "more than " + SourceFileReader.MAX_ROWS_PER_TABLE + " rows");
        }
    }

    @Test
    void wordTableCellsAreCappedAcrossAllTables() throws Exception {
        // Two tables of 3 x 4 = 12 cells each: under a cap of 20 one at a time, over it together.
        try (XWPFDocument doc = docxWithTables(4, 3, 3)) {
            assertThatThrownBy(() -> SourceFileReader.docxTables(doc, "roll", 3000, 20, 10))
                    .isInstanceOf(AiFormatException.class)
                    .hasMessageContaining("more than 20 table cells");
            assertThat(SourceFileReader.docxTables(doc, "roll", 3000, 24, 10)).hasSize(2);
        }
    }

    @Test
    void aWordDocumentWithTooManyTablesIsRefused() throws Exception {
        try (XWPFDocument doc = docxWithTables(1, 1, 1, 1)) {
            assertThatThrownBy(() -> SourceFileReader.docxTables(doc, "roll", 3000, 1_000, 2))
                    .isInstanceOf(AiFormatException.class)
                    .hasMessageContaining("more than 2 tables");
        }
        assertThat(SourceFileReader.MAX_DOCX_CELLS).isEqualTo(WorkbookGuard.MAX_TOTAL_CELLS);
    }

    @Test
    void documentLinesAreRefusedAtTheRowCapNotCountedFirst() {
        // Lines with no end: only a check inside the loop can stop reading them.
        List<String> endless = new AbstractList<>() {
            @Override
            public String get(int i) {
                return "G" + i + "    60000";
            }

            @Override
            public int size() {
                return Integer.MAX_VALUE;
            }
        };
        assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                assertThatThrownBy(() -> SourceFileReader.linesToTable("roll", endless))
                        .isInstanceOf(AiFormatException.class)
                        .hasMessageContaining("more than " + SourceFileReader.MAX_ROWS_PER_TABLE + " rows"));
    }

    // ------------------------------------------------------------------ spreadsheets

    @Test
    void anXlsxPastTheRowCapIsRefused() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            XSSFSheet s = wb.createSheet("Roll");
            s.createRow(0).createCell(0).setCellValue("Unit");
            for (int r = 1; r <= SourceFileReader.MAX_ROWS_PER_TABLE + 1; r++) s.createRow(r).createCell(0).setCellValue("U" + r);
            refused(bytes(wb), "roll.xlsx", "more than " + SourceFileReader.MAX_ROWS_PER_TABLE + " rows");
        }
    }

    @Test
    void anXlsxAtTheRowCapIsRead() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            XSSFSheet s = wb.createSheet("Roll");
            s.createRow(0).createCell(0).setCellValue("Unit");
            for (int r = 1; r <= SourceFileReader.MAX_ROWS_PER_TABLE; r++) s.createRow(r).createCell(0).setCellValue("U" + r);
            assertThat(SourceFileReader.read(bytes(wb), "roll.xlsx").get(0).rows())
                    .hasSize(SourceFileReader.MAX_ROWS_PER_TABLE + 1);
        }
    }

    @Test
    void tooManyMergedRegionsAreRefused() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            XSSFSheet s = wb.createSheet("Roll");
            s.createRow(0).createCell(0).setCellValue("Unit");
            for (int i = 0; i <= SourceFileReader.MAX_MERGED_REGIONS; i++) {
                s.addMergedRegionUnsafe(new CellRangeAddress(i + 1, i + 1, 0, 1));
            }
            refused(bytes(wb), "roll.xlsx", "merged cell blocks");
        }
    }

    @Test
    void overlappingMergedRegionsCannotWalkTheSameCellsForever() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            XSSFSheet s = wb.createSheet("Roll");
            for (int r = 0; r < 500; r++) s.createRow(r).createCell(0).setCellValue("Tower A");
            // Each region is 500 × 100 = 50,000 cells (under the per-region skip); eleven
            // copies of it cover 550,000 cells, past the cap.
            for (int i = 0; i < 11; i++) s.addMergedRegionUnsafe(new CellRangeAddress(0, 499, 0, 99));
            refused(bytes(wb), "roll.xlsx", "too many merged cells");
        }
    }

    private static byte[] bytes(XSSFWorkbook wb) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        wb.write(out);
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ PDFs

    /** A page whose content stream is {@code size} bytes of {@code fill}, Flate-compressed. */
    private static byte[] pdfWithContent(byte fill, int size) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            byte[] content = new byte[size];
            java.util.Arrays.fill(content, fill);
            PDStream stream = new PDStream(doc, new ByteArrayInputStream(content), COSName.FLATE_DECODE);
            page.setContents(stream);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void aPdfDecodeBombIsRefusedBeforePdfBoxDecodesIt() throws Exception {
        // 64 MB of spaces packs into well under 1 MB; PDFBox would decode all of it into memory.
        byte[] bomb = pdfWithContent((byte) ' ', 64 * 1024 * 1024);
        assertThat(bomb.length).isLessThan(1024 * 1024);
        refused(bomb, "roll.pdf", PdfGuard.TOO_MUCH_DATA);
    }

    @Test
    void aPdfShowingMillionsOfGlyphsIsRefusedWhileReading() throws Exception {
        // A few MB of "(AAAA…) Tj": small on the wire, but every glyph is an object while its page is read.
        StringBuilder sb = new StringBuilder("BT /F1 1 Tf 0 0 Td ");
        String run = "(" + "A".repeat(1000) + ") Tj\n";
        for (int i = 0; i < 400; i++) sb.append(run);
        sb.append("ET");
        byte[] pdf;
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            var resources = new org.apache.pdfbox.pdmodel.PDResources();
            resources.put(COSName.getPDFName("F1"), new PDType1Font(Standard14Fonts.FontName.COURIER));
            page.setResources(resources);
            page.setContents(new PDStream(doc, new ByteArrayInputStream(sb.toString().getBytes(StandardCharsets.US_ASCII)),
                    COSName.FLATE_DECODE));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            pdf = out.toByteArray();
        }
        refused(pdf, "roll.pdf", PdfGuard.TOO_MUCH_TEXT);
    }

    @Test
    void aPdfPastThePageCapIsRefused() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (int p = 0; p <= SourceFileReader.MAX_PDF_PAGES; p++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.COURIER), 10);
                    cs.newLineAtOffset(50, 700);
                    cs.showText("Unit    Rent");
                    cs.newLineAtOffset(0, -14);
                    cs.showText("G" + p + "     60000");
                    cs.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            refused(out.toByteArray(), "roll.pdf", "more than " + SourceFileReader.MAX_PDF_PAGES + " pages");
        }
    }

    @Test
    void anEncryptedPdfIsRefusedBeforeLoading() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            doc.protect(new StandardProtectionPolicy("owner", "", new AccessPermission()));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            refused(out.toByteArray(), "roll.pdf", PdfGuard.ENCRYPTED);
        }
    }
}
