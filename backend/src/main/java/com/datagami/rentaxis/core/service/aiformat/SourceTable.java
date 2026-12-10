package com.datagami.rentaxis.core.service.aiformat;

import java.util.List;

/**
 * One table read out of the uploaded file: a worksheet, a CSV, a Word table or the
 * text of a PDF. {@code rows.get(i)} is spreadsheet row {@code i + 1}; every cell is
 * already text. Columns are addressed by letter (A, B, … AA) everywhere in the plan.
 */
public record SourceTable(String name, List<List<String>> rows) {

    public String cell(int rowIndex, int col) {
        if (rowIndex < 0 || rowIndex >= rows.size()) return "";
        List<String> row = rows.get(rowIndex);
        if (col < 0 || col >= row.size()) return "";
        String v = row.get(col);
        return v == null ? "" : v;
    }

    public int columnCount() {
        int max = 0;
        for (List<String> r : rows) max = Math.max(max, r.size());
        return max;
    }

    public boolean isRowBlank(int rowIndex) {
        if (rowIndex < 0 || rowIndex >= rows.size()) return true;
        for (String v : rows.get(rowIndex)) {
            if (v != null && !v.isBlank()) return false;
        }
        return true;
    }

    /** "A" for 0, "Z" for 25, "AA" for 26. */
    public static String letter(int col) {
        StringBuilder sb = new StringBuilder();
        int n = col + 1;
        while (n > 0) {
            int rem = (n - 1) % 26;
            sb.insert(0, (char) ('A' + rem));
            n = (n - 1) / 26;
        }
        return sb.toString();
    }

    /** The column index of a letter reference, or -1 when it is not one. */
    public static int column(String letter) {
        if (letter == null) return -1;
        String s = letter.trim().toUpperCase(java.util.Locale.ROOT);
        if (s.isEmpty() || s.length() > 3) return -1;
        int n = 0;
        for (char ch : s.toCharArray()) {
            if (ch < 'A' || ch > 'Z') return -1;
            n = n * 26 + (ch - 'A' + 1);
        }
        return n - 1;
    }
}
