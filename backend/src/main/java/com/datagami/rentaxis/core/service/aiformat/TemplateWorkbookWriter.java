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
    /**
     * A flag that starts with this is a cell to check before anything else (PR #541
     * review: a balancing row worth a whole contract, or one on a contract that starts on
     * or after the acquisition). Written orange instead of yellow.
     */
    public static final String CHECK_FIRST = "CHECK FIRST: ";

    private TemplateWorkbookWriter() {
    }

    public static byte[] write(byte[] templateBytes, TemplateSchema schema, FormattedOutput output, String intro) {
        return write(templateBytes, schema, output, intro, null);
    }

    /**
     * The same, writing the cut-off date marker into row 2 of the Notes sheet when
     * {@code cutoff} is given ({@link com.datagami.rentaxis.core.service.cutover.CutoverMarker}).
     */
    public static byte[] write(byte[] templateBytes, TemplateSchema schema, FormattedOutput output, String intro,
                               java.time.LocalDate cutoff) {
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(templateBytes))) {
            CellStyle text = wb.createCellStyle();
            text.setDataFormat(wb.createDataFormat().getFormat("@"));
            CellStyle yellow = wb.createCellStyle();
            yellow.cloneStyleFrom(text);
            yellow.setFillForegroundColor(IndexedColors.YELLOW.getIndex());
            yellow.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            CellStyle orange = wb.createCellStyle();
            orange.cloneStyleFrom(text);
            orange.setFillForegroundColor(IndexedColors.LIGHT_ORANGE.getIndex());
            orange.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            org.apache.poi.ss.usermodel.CreationHelper factory = wb.getCreationHelper();

            for (TemplateSchema.SheetSpec spec : schema.sheets()) {
                XSSFSheet sheet = wb.getSheet(spec.name());
                if (sheet == null) continue;
                org.apache.poi.xssf.usermodel.XSSFDrawing drawings = sheet.createDrawingPatriarch();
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
                        cell.setCellStyle(!flagged ? text
                                : src.flags()[c].startsWith(CHECK_FIRST) ? orange : yellow);
                        // Why it is highlighted, on the cell itself: the Notes sheet says it too,
                        // but nobody reads row 900 of the notes while looking at a cell.
                        if (flagged) comment(drawings, factory, sheet, cell, src.flags()[c]);
                    }
                }
            }

            writeNotes(wb, output.notes(), intro);
            if (cutoff != null) {
                com.datagami.rentaxis.core.service.cutover.CutoverMarker.write(wb.getSheet(NOTES_SHEET), cutoff);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void comment(org.apache.poi.xssf.usermodel.XSSFDrawing drawings,
                                org.apache.poi.ss.usermodel.CreationHelper factory, XSSFSheet sheet, XSSFCell cell,
                                String text) {
        org.apache.poi.ss.usermodel.ClientAnchor anchor = factory.createClientAnchor();
        anchor.setCol1(cell.getColumnIndex() + 1);
        anchor.setCol2(cell.getColumnIndex() + 5);
        anchor.setRow1(cell.getRowIndex());
        anchor.setRow2(cell.getRowIndex() + 4);
        org.apache.poi.ss.usermodel.Comment comment = drawings.createCellComment(anchor);
        comment.setString(factory.createRichTextString(text.length() > 1000 ? text.substring(0, 1000) : text));
        comment.setAuthor("Miftah AI format");
        cell.setCellComment(comment);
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
