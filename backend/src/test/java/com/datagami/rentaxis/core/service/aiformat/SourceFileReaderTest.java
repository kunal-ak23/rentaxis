package com.datagami.rentaxis.core.service.aiformat;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SourceFileReaderTest {

    private static void badFile(byte[] bytes, String name, String message) {
        assertThatThrownBy(() -> SourceFileReader.read(bytes, name))
                .isInstanceOf(AiFormatException.class)
                .satisfies(e -> assertThat(((AiFormatException) e).reason()).isEqualTo(AiFormatException.Reason.BAD_FILE))
                .hasMessageContaining(message);
    }

    @Test
    void xlsxWithAMergedTitleAndADateCell() throws Exception {
        List<SourceTable> t = SourceFileReader.read(ClientStyleFixture.workbook(), "roll.xlsx");
        assertThat(t).hasSize(1);
        SourceTable s = t.get(0);
        assertThat(s.name()).isEqualTo(ClientStyleFixture.SHEET);
        assertThat(s.cell(0, 3)).as("merged title copied across").startsWith("Palm Crest");
        assertThat(s.cell(1, 2)).isEqualTo("اسم المستأجر");
        assertThat(s.cell(6, 8)).isEqualTo("164500");
    }

    @Test
    void csvWithBomQuotesSemicolonsAndArabic() {
        String csv = "﻿Name;Unit;Rent\n\"Haddad; Omar\";\"Tower A - G01\";\"60,000\"\r\nعمر;G02;\"say \"\"hi\"\"\"\n";
        SourceTable s = SourceFileReader.read(csv.getBytes(StandardCharsets.UTF_8), "roll.csv").get(0);
        assertThat(s.rows()).hasSize(3);
        assertThat(s.cell(1, 0)).isEqualTo("Haddad; Omar");
        assertThat(s.cell(1, 2)).isEqualTo("60,000");
        assertThat(s.cell(2, 0)).isEqualTo("عمر");
        assertThat(s.cell(2, 2)).isEqualTo("say \"hi\"");
    }

    @Test
    void csvInWindowsArabicEncoding() throws Exception {
        byte[] bytes = "Name,Unit\nعمر,G01\n".getBytes("windows-1256");
        SourceTable s = SourceFileReader.read(bytes, "roll.csv").get(0);
        assertThat(s.cell(1, 0)).isEqualTo("عمر");
    }

    @Test
    void oldXls() throws Exception {
        try (HSSFWorkbook wb = new HSSFWorkbook()) {
            var sh = wb.createSheet("Old");
            sh.createRow(0).createCell(0).setCellValue("Unit");
            sh.createRow(1).createCell(0).setCellValue(101);
            var out = new ByteArrayOutputStream();
            wb.write(out);
            SourceTable s = SourceFileReader.read(out.toByteArray(), "old.xls").get(0);
            assertThat(s.cell(1, 0)).isEqualTo("101");
        }
    }

    @Test
    void wordTables() throws Exception {
        try (XWPFDocument doc = new XWPFDocument()) {
            XWPFTable table = doc.createTable(2, 2);
            table.getRow(0).getCell(0).setText("Unit");
            table.getRow(0).getCell(1).setText("Rent");
            table.getRow(1).getCell(0).setText("G01");
            table.getRow(1).getCell(1).setText("60000");
            var out = new ByteArrayOutputStream();
            doc.write(out);
            SourceTable s = SourceFileReader.read(out.toByteArray(), "roll.docx").get(0);
            assertThat(s.rows()).hasSize(2);
            assertThat(s.cell(1, 0)).isEqualTo("G01");
        }
    }

    @Test
    void textPdfLinesSplitOnWideGaps() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.COURIER), 10);
                cs.newLineAtOffset(50, 700);
                cs.showText("Unit    Tenant        Rent");
                cs.newLineAtOffset(0, -14);
                cs.showText("G01     Omar Haddad   60000");
                cs.endText();
            }
            var out = new ByteArrayOutputStream();
            doc.save(out);
            SourceTable s = SourceFileReader.read(out.toByteArray(), "roll.pdf").get(0);
            assertThat(s.rows().get(1)).containsExactly("G01", "Omar Haddad", "60000");
        }
    }

    @Test
    void refusals() {
        badFile(new byte[]{1, 2, 3}, "virus.exe", "Unsupported file type");
        badFile("hello".getBytes(StandardCharsets.UTF_8), "fake.xlsx", "not a valid .xlsx");
        badFile(new byte[0], "x.csv", "empty");
        badFile(new byte[(int) SourceFileReader.MAX_FILE_BYTES + 1], "big.csv", "5 MB");
        badFile("%PDF-1.4 garbage".getBytes(StandardCharsets.UTF_8), "x.pdf", "PDF could not be read");
        StringBuilder many = new StringBuilder("A\n");
        for (int i = 0; i < SourceFileReader.MAX_ROWS_PER_TABLE + 5; i++) many.append(i).append('\n');
        badFile(many.toString().getBytes(StandardCharsets.UTF_8), "many.csv", "more than");
        badFile("\n\n".getBytes(StandardCharsets.UTF_8), "blank.csv", "No rows");
    }
}
