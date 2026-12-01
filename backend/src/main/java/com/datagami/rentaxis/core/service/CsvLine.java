package com.datagami.rentaxis.core.service;

import java.util.ArrayList;
import java.util.List;

/**
 * One line of a CSV file split into cells, RFC 4180 style: a cell in double quotes may
 * hold commas ({@code "Tower A, Block 1"}), and {@code ""} inside it is one quote.
 * Cells are not trimmed. A line break inside a quoted cell is not supported (the
 * uploads read one line per row).
 */
public final class CsvLine {

    private CsvLine() {
    }

    public static String[] split(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(c);
                }
            } else if (c == '"' && cell.toString().isBlank()) {
                cell.setLength(0);
                quoted = true;
            } else if (c == ',') {
                cells.add(cell.toString());
                cell.setLength(0);
            } else {
                cell.append(c);
            }
        }
        cells.add(cell.toString());
        return cells.toArray(String[]::new);
    }
}
