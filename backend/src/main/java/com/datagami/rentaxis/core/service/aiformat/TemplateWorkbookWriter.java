package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.aiformat.FormattedOutput.Note;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * Writes the applier's rows into a fresh copy of the import template: the template's
 * own workbook (sheets, header row, header styles and comments, dropdown validations)
 * with its sample rows removed and the formatted rows in their place, plus one extra
 * "Notes" sheet the importer ignores. Every value is written as text — never as a
 * formula, so a cell that begins with "=" stays the characters the source had.
 */
public final class TemplateWorkbookWriter {

    public static final String NOTES_SHEET = "Notes";

    private TemplateWorkbookWriter() {
    }

    public static byte[] write(byte[] templateBytes, TemplateSchema schema, FormattedOutput output, String intro) {
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(templateBytes))) {
            CellStyle text = wb.createCellStyle();
            text.setDataFormat(wb.createDataFormat().getFormat("@"));
            CellStyle yellow = wb.createCellStyle();
            yellow.cloneStyleFrom(text);
            yellow.setFillForegroundColor(IndexedColors.YELLOW.getIndex());
            yellow.setFillPattern(FillPatternType.SOLID_FOREGROUND);

            for (TemplateSchema.SheetSpec spec : schema.sheets()) {
                XSSFSheet sheet = wb.getSheet(spec.name());
                if (sheet == null) continue;
                for (int r = sheet.getLastRowNum(); r >= 1; r--) {
                    XSSFRow row = sheet.getRow(r);
                    if (row != null) sheet.removeRow(row);
                }
                List<FormattedOutput.Row> rows = output.rowsBySheet().getOrDefault(spec.name(), List.of());
                for (int i = 0; i < rows.size(); i++) {
                    FormattedOutput.Row src = rows.get(i);
                    XSSFRow row = sheet.createRow(i + 1);
                    for (int c = 0; c < src.values().length; c++) {
                        String v = src.values()[c];
                        boolean flagged = src.flags()[c] != null;
                        if ((v == null || v.isEmpty()) && !flagged) continue;
                        XSSFCell cell = row.createCell(c);
                        cell.setCellValue(v == null ? "" : v);
                        cell.setCellStyle(flagged ? yellow : text);
                    }
                }
            }

            writeNotes(wb, output.notes(), intro);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeNotes(XSSFWorkbook wb, List<Note> notes, String intro) {
        XSSFSheet sheet = wb.createSheet(NOTES_SHEET);
        CellStyle bold = wb.createCellStyle();
        Font font = wb.createFont();
        font.setBold(true);
        bold.setFont(font);

        int r = 0;
        XSSFRow first = sheet.createRow(r++);
        first.createCell(0).setCellValue(intro);
        first.getCell(0).setCellStyle(bold);
        r++;
        XSSFRow header = sheet.createRow(r++);
        String[] headers = {"Type", "Sheet", "Row", "Column", "Detail"};
        for (int i = 0; i < headers.length; i++) {
            header.createCell(i).setCellValue(headers[i]);
            header.getCell(i).setCellStyle(bold);
        }
        for (Note n : notes) {
            XSSFRow row = sheet.createRow(r++);
            row.createCell(0).setCellValue(n.type().name());
            row.createCell(1).setCellValue(n.sheet() == null ? "" : n.sheet());
            if (n.row() != null) row.createCell(2).setCellValue(n.row());
            row.createCell(3).setCellValue(n.column() == null ? "" : n.column());
            row.createCell(4).setCellValue(n.detail() == null ? "" : n.detail());
        }
        sheet.setColumnWidth(0, 26 * 256);
        sheet.setColumnWidth(1, 22 * 256);
        sheet.setColumnWidth(2, 8 * 256);
        sheet.setColumnWidth(3, 24 * 256);
        sheet.setColumnWidth(4, 100 * 256);
    }
}
