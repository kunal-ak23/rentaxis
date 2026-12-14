package com.datagami.rentaxis.core.service.cutover;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * The cut-off date a cut-over workbook written by "Let AI format it" carries (PR #541
 * review, changeset 221): row 2 of its Notes sheet, the label in A2 and the date
 * (yyyy-MM-dd) in B2.
 *
 * <p>That workbook's balancing rows ("Collected by the previous owner") are TRANSFERs
 * CLEARED the day before the cut-off. They are right only in an acquisition dated on or
 * after the cut-off, which settles them with the previous owner; a go-live post would
 * book every one as money received into the bank. The upload copies the date onto the
 * batch ({@code ImportBatch.cutoffDate}), and the post refuses anything else
 * ({@link ImportBatchService#requireCutoffRespected}).</p>
 *
 * <p>A hand-made cut-over workbook has no such row and posts as it always has. A Notes
 * sheet whose A2 holds the label but whose B2 is not a date is a validation error, so a
 * mistyped date can never quietly turn the batch back into a go-live one.</p>
 */
public final class CutoverMarker {

    public static final String SHEET = "Notes";
    public static final String LABEL = "Cut-off (acquisition) date";
    /** Row 2, zero-based. */
    public static final int ROW = 1;

    private CutoverMarker() {
    }

    /** Writes the marker into row 2 of {@code notes}. */
    public static void write(Sheet notes, LocalDate cutoff) {
        Row row = notes.getRow(ROW) == null ? notes.createRow(ROW) : notes.getRow(ROW);
        row.createCell(0).setCellValue(LABEL);
        row.createCell(1).setCellValue(cutoff.toString());
    }

    /** Whether the workbook carries the marker's label, readable date or not. */
    public static boolean present(Workbook wb) {
        Cell label = cell(wb, 0);
        return label != null && label.getCellType() == CellType.STRING
                && LABEL.equalsIgnoreCase(label.getStringCellValue().trim());
    }

    /**
     * The cut-off date, or empty when the workbook carries no marker.
     *
     * @throws IllegalArgumentException when the label is there and the date is not readable
     */
    public static Optional<LocalDate> read(Workbook wb) {
        if (!present(wb)) return Optional.empty();
        Cell v = cell(wb, 1);
        if (v != null && v.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(v)) {
            return Optional.of(v.getLocalDateTimeCellValue().toLocalDate());
        }
        String s = v == null || v.getCellType() != CellType.STRING ? "" : v.getStringCellValue().trim();
        try {
            return Optional.of(LocalDate.parse(s));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(problem(s));
        }
    }

    /** The validation sentence for an unreadable marker date, or null when there is no marker or it reads. */
    public static String problem(Workbook wb) {
        try {
            read(wb);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    private static String problem(String s) {
        return "Cell B2 of the Notes sheet must be the cut-off (acquisition) date as yyyy-MM-dd"
                + (s.isEmpty() ? "" : ", not '" + s + "'")
                + ". It is what makes this workbook post as an acquisition on that date; delete rows 1 to 2"
                + " of the Notes sheet only if this is not an acquisition.";
    }

    private static Cell cell(Workbook wb, int col) {
        Sheet sheet = wb.getSheet(SHEET);
        if (sheet == null) return null;
        Row row = sheet.getRow(ROW);
        return row == null ? null : row.getCell(col);
    }
}
