package com.datagami.rentaxis.core.service.aiformat;

import java.util.List;
import java.util.Map;

/**
 * What the applier produced, before it is written into the template: rows per template
 * sheet (values in template column order, plus the cells to highlight and why) and the
 * notes for the Notes sheet.
 */
public record FormattedOutput(Map<String, List<Row>> rowsBySheet, List<Note> notes) {

    /**
     * One output row. {@code values[i]} is template column {@code i} of the sheet;
     * {@code flags[i]} is null for a clean cell, else why it is highlighted.
     * {@code sourceRow} is the 1-based row of the source it came from.
     */
    public record Row(String[] values, String[] flags, String sourceSheet, int sourceRow) {
    }

    public enum NoteType {
        INFO, ASSUMPTION, PLAN_REPAIR, UNMAPPED_SOURCE_COLUMN, SKIPPED_ROW, UNPLACED_ROW, MERGED_ROWS, CHECK_CELL
    }

    /** {@code row} is the 1-based row on {@code sheet} (a template sheet for CHECK_CELL, the source otherwise), or null. */
    public record Note(NoteType type, String sheet, Integer row, String column, String detail) {
    }

    public int rowCount(String sheet) {
        List<Row> rows = rowsBySheet.get(sheet);
        return rows == null ? 0 : rows.size();
    }

    public int flaggedCells() {
        int n = 0;
        for (List<Row> rows : rowsBySheet.values()) {
            for (Row r : rows) for (String f : r.flags()) if (f != null) n++;
        }
        return n;
    }
}
