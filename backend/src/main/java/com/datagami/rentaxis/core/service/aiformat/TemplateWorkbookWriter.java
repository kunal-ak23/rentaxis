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
 *
 * <p><b>No comments on the highlighted cells</b> (18 Dec 2026). A comment per
 * highlighted cell made the upload refuse the workbook as a zip bomb once there were
 * a few hundred of them on one sheet (their VML parts pack far tighter than sheet
 * XML; see {@code WorkbookGuard}). A highlighted cell is yellow (orange: check it
 * first), and the Notes sheet lists each one with its cell reference ("Cheques!E12",
 * a link to the cell), its column and why.</p>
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
                        cell.setCellStyle(!flagged ? text
                                : src.flags()[c].startsWith(CHECK_FIRST) ? orange : yellow);
                    }
                }
            }

            writeNotes(wb, schema, output.notes(), intro);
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

    /** The Notes sheet's columns; a highlighted cell's note fills Cell with its reference, linked. */
    static final String[] NOTE_HEADERS = {"Type", "Sheet", "Row", "Column", "Cell", "Detail"};

    private static void writeNotes(XSSFWorkbook wb, TemplateSchema schema, List<Note> notes, String intro) {
        XSSFSheet sheet = wb.createSheet(NOTES_SHEET);
        CellStyle bold = wb.createCellStyle();
        Font font = wb.createFont();
        font.setBold(true);
        bold.setFont(font);
        CellStyle link = wb.createCellStyle();
        Font linkFont = wb.createFont();
        linkFont.setUnderline(Font.U_SINGLE);
        linkFont.setColor(IndexedColors.BLUE.getIndex());
        link.setFont(linkFont);
        org.apache.poi.ss.usermodel.CreationHelper factory = wb.getCreationHelper();

        int r = 0;
        XSSFRow first = sheet.createRow(r++);
        first.createCell(0).setCellValue(intro);
        first.getCell(0).setCellStyle(bold);
        r++;
        XSSFRow header = sheet.createRow(r++);
        for (int i = 0; i < NOTE_HEADERS.length; i++) {
            header.createCell(i).setCellValue(NOTE_HEADERS[i]);
            header.getCell(i).setCellStyle(bold);
        }
        for (Note n : notes) {
            XSSFRow row = sheet.createRow(r++);
            row.createCell(0).setCellValue(n.type().name());
            row.createCell(1).setCellValue(n.sheet() == null ? "" : n.sheet());
            if (n.row() != null) row.createCell(2).setCellValue(n.row());
            row.createCell(3).setCellValue(n.column() == null ? "" : n.column());
            String ref = cellRef(schema, n);
            if (ref != null) {
                XSSFCell cell = row.createCell(4);
                cell.setCellValue(ref);
                org.apache.poi.ss.usermodel.Hyperlink to =
                        factory.createHyperlink(org.apache.poi.common.usermodel.HyperlinkType.DOCUMENT);
                to.setAddress(ref);
                cell.setHyperlink(to);
                cell.setCellStyle(link);
            }
            row.createCell(5).setCellValue(n.detail() == null ? "" : n.detail());
        }
        sheet.setColumnWidth(0, 26 * 256);
        sheet.setColumnWidth(1, 22 * 256);
        sheet.setColumnWidth(2, 8 * 256);
        sheet.setColumnWidth(3, 24 * 256);
        sheet.setColumnWidth(4, 16 * 256);
        sheet.setColumnWidth(5, 100 * 256);
    }

    /**
     * "Cheques!E12" for a note on a cell of this workbook (a highlighted cell: its template
     * sheet, 1-based row and column); null for a note about the source file or no one cell.
     */
    static String cellRef(TemplateSchema schema, Note n) {
        if (n.type() != FormattedOutput.NoteType.CHECK_CELL || n.sheet() == null || n.row() == null
                || n.column() == null || n.row() < 2) {
            return null;
        }
        return schema.sheet(n.sheet())
                .flatMap(s -> s.column(n.column()))
                .map(c -> new org.apache.poi.ss.util.CellReference(n.sheet(), n.row() - 1, c.index(), false, false)
                        .formatAsString())
                .orElse(null);
    }
}
