package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.CellReference;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reading a spreadsheet the way the importers read it.
 *
 * <p>These four things — a cell as a string, "is this row blank", a cell by header
 * name, and the header index itself — were private to
 * {@code PortfolioImportService}, which is fine while there is one importer. The
 * cut-over validator lives in another package and has to read the <em>same</em>
 * cells the same way: a date-formatted numeric cell has to come back as
 * {@code YYYY-MM-DD} in both, or a workbook validates against one interpretation
 * and persists under another. Copying them was the alternative, and a copied
 * {@code getCellString} is exactly the kind of thing that drifts on the
 * {@code FORMULA} branch and is never noticed.</p>
 *
 * <p>{@code PortfolioImportService} keeps its own one-line private wrappers so
 * none of its ~30 call sites changed. {@code PortfolioImportPersistService} kept its
 * own copy until 15 Dec 2026, when that copy's {@code FORMULA} branch threw on a
 * {@code #REF!} cell; it now delegates here too.</p>
 */
public final class SheetCells {

    private SheetCells() {
    }

    /**
     * A cell as text: trimmed, with a date-formatted number rendered ISO and a
     * whole number rendered without Excel's trailing {@code .0}.
     */
    public static String getCellString(Row row, int col) {
        Cell cell = row.getCell(col);
        if (cell == null) return "";
        return switch (cell.getCellType()) {
            case STRING -> clean(cell.getStringCellValue());
            case NUMERIC -> {
                if (DateUtil.isCellDateFormatted(cell)) {
                    yield cell.getLocalDateTimeCellValue().toLocalDate().toString();
                }
                double val = cell.getNumericCellValue();
                if (val == Math.floor(val) && !Double.isInfinite(val)) {
                    yield String.valueOf((long) val);
                }
                yield String.valueOf(val);
            }
            case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
            case FORMULA -> formulaString(cell);
            case ERROR -> {
                recordErrorCell(cell);
                yield "";
            }
            default -> "";
        };
    }

    /**
     * A formula cell as text, by the type of its cached result. Never throws: a
     * formula whose result is an Excel error ({@code #REF!}, {@code #VALUE!}, …) reads
     * as blank and is recorded as an error cell (see {@link #recordErrorCells}).
     *
     * <p>Prod, 15 Dec 2026: the old branch tried the string value and fell back to the
     * number, so a {@code #REF!} formula threw "Cannot get a NUMERIC value from a ERROR
     * cell" out of the validator and the whole preview failed with no message. A
     * numeric result still reads as {@code String.valueOf(double)}, exactly as before.</p>
     */
    private static String formulaString(Cell cell) {
        CellType result;
        try {
            result = cell.getCachedFormulaResultType();
        } catch (RuntimeException e) {
            recordErrorCell(cell);
            return "";
        }
        try {
            return switch (result) {
                case STRING -> clean(cell.getStringCellValue());
                case NUMERIC -> String.valueOf(cell.getNumericCellValue());
                case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
                case ERROR -> {
                    recordErrorCell(cell);
                    yield "";
                }
                default -> "";
            };
        } catch (RuntimeException e) {
            recordErrorCell(cell);
            return "";
        }
    }

    /**
     * The Excel error a cell shows ({@code #REF!}, {@code #VALUE!}, {@code #N/A},
     * {@code #DIV/0!}, …), for an ERROR cell and for a formula whose cached result is
     * an error; null for any other cell.
     */
    public static String excelError(Cell cell) {
        if (cell == null) return null;
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) {
            try {
                type = cell.getCachedFormulaResultType();
            } catch (RuntimeException e) {
                return "#ERROR";
            }
        }
        if (type != CellType.ERROR) return null;
        try {
            return FormulaError.forInt(cell.getErrorCellValue()).getString();
        } catch (RuntimeException e) {
            return "#ERROR";
        }
    }

    /**
     * "Cheques row 12, Amount: the cell shows an Excel error (#REF!). Fix the formula
     * or type the value." The column is named by its header, or by its letter when the
     * header cell is not text.
     */
    public static ImportErrorDTO errorCellError(Cell cell) {
        Sheet sheet = cell.getSheet();
        String sheetName = sheet.getSheetName();
        int rowNum = cell.getRowIndex() + 1;
        String field = CellReference.convertNumToColString(cell.getColumnIndex());
        Row header = sheet.getRow(sheet.getFirstRowNum());
        if (header != null && header.getRowNum() != cell.getRowIndex()) {
            Cell h = header.getCell(cell.getColumnIndex());
            if (h != null && h.getCellType() == CellType.STRING && !h.getStringCellValue().isBlank()) {
                field = h.getStringCellValue().trim();
            }
        }
        String shown = excelError(cell);
        return new ImportErrorDTO(sheetName, rowNum, field, sheetName + " row " + rowNum + ", " + field
                + ": the cell shows an Excel error (" + (shown == null ? "#ERROR" : shown)
                + "). Fix the formula or type the value.");
    }

    // ------------------------------------------------------------------
    // Excel error cells: recorded where they are read
    // ------------------------------------------------------------------

    /** The error cells read on this thread while a recorder is open, keyed by sheet!row!column. */
    private static final ThreadLocal<Map<String, ImportErrorDTO>> ERROR_CELLS = new ThreadLocal<>();

    private static void recordErrorCell(Cell cell) {
        Map<String, ImportErrorDTO> seen = ERROR_CELLS.get();
        if (seen == null) return;
        String key = cell.getSheet().getSheetName() + "!" + cell.getRowIndex() + "!" + cell.getColumnIndex();
        seen.computeIfAbsent(key, k -> errorCellError(cell));
    }

    /**
     * Start recording the Excel error cells this thread reads through
     * {@link #getCellString} (and so {@link #cell}; never {@link #isRowEmpty}). Every
     * reader of every sheet goes through it, so a validator need not know about error
     * cells: it sees a blank, and the recorder turns the cell into a row error naming
     * the sheet, the row and the column. Re-entrant: an inner recorder shares the
     * outer one's cells and leaves the clearing to it.
     */
    public static ErrorCellRecorder recordErrorCells() {
        if (ERROR_CELLS.get() != null) return new ErrorCellRecorder(false);
        ERROR_CELLS.set(new LinkedHashMap<>());
        return new ErrorCellRecorder(true);
    }

    /** See {@link #recordErrorCells}. Close it (try-with-resources): the executor's threads are reused. */
    public static final class ErrorCellRecorder implements AutoCloseable {
        private final boolean owner;

        private ErrorCellRecorder(boolean owner) {
            this.owner = owner;
        }

        /**
         * The error cells read so far, then {@code errors}. A complaint {@code errors}
         * already makes about the same cell ("Amount is required": the validator saw a
         * blank) is dropped, as is a repeat of an error cell already in the list.
         */
        public List<ImportErrorDTO> errorsWith(List<ImportErrorDTO> errors) {
            Map<String, ImportErrorDTO> seen = ERROR_CELLS.get();
            List<ImportErrorDTO> rest = errors == null ? List.of() : errors;
            if (seen == null || seen.isEmpty()) return rest;
            Set<String> cells = new HashSet<>();
            for (ImportErrorDTO e : seen.values()) cells.add(cellKey(e));
            List<ImportErrorDTO> out = new ArrayList<>(seen.values());
            for (ImportErrorDTO e : rest) {
                if (!cells.contains(cellKey(e))) out.add(e);
            }
            return out;
        }

        private static String cellKey(ImportErrorDTO e) {
            return e.getSheet() + "!" + e.getRow() + "!" + (e.getField() == null ? "" : e.getField().toLowerCase(Locale.ROOT));
        }

        @Override
        public void close() {
            if (owner) ERROR_CELLS.remove();
        }
    }

    /**
     * Text with every kind of blank at either end removed (15 Dec 2026): what
     * {@code trim()} leaves — a non-breaking space (U+00A0) pasted from a web page or a
     * PDF, the other Unicode spaces, a zero-width space, a byte-order mark — goes too.
     * A Properties row holding only a non-breaking space was read as a row with no
     * name instead of a blank row. Inner spaces are kept.
     */
    public static String clean(String s) {
        if (s == null) return "";
        int start = 0;
        int end = s.length();
        while (start < end && blank(s.charAt(start))) start++;
        while (end > start && blank(s.charAt(end - 1))) end--;
        return s.substring(start, end);
    }

    private static boolean blank(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u200B' || c == '\uFEFF';
    }

    /** {@link #clean}, lower-cased: how a property or building name is compared. */
    public static String nameKey(String s) {
        return clean(s).toLowerCase(Locale.ROOT);
    }

    /**
     * True when every cell of the row reads as empty — the "blank line in the middle" case.
     *
     * <p>Records nothing (review of #553): this looks at every column, the ones no
     * importer reads included, and a pasted {@code #N/A} in a helper column must not
     * block an import. An Excel error cell makes the row non-empty; whether it is an
     * error is decided only where an importer reads its column.</p>
     */
    public static boolean isRowEmpty(Row row) {
        for (int i = 0; i < row.getLastCellNum(); i++) {
            Cell cell = row.getCell(i);
            if (cell == null) continue;
            if (excelError(cell) != null) return false;
            if (!getCellString(row, i).isEmpty()) return false;
        }
        return true;
    }

    /** Reads a cell by header name. Returns "" when the header is absent. */
    public static String cell(Row row, HeaderIndex hi, String header) {
        int c = hi.col(header);
        return c < 0 ? "" : getCellString(row, c);
    }

    /**
     * The formats a date cell may be typed in.
     *
     * <p>ISO is one form every error message names. The day-first forms are there because the client's own PACT exports print
     * {@code 28-08-2025} (see the General Ledger exports), and an accountant
     * assembling a cut-over workbook pastes from those. A pasted column that is a
     * hard error on every row is a workbook nobody can import, and the alternative —
     * guessing between {@code 03-04-2026} as March and as April — is not one this
     * takes: day-first is unambiguous in both listed patterns because the month
     * position is fixed.</p>
     *
     * <p>Month-first ({@code MM/dd/yyyy}) is deliberately <b>not</b> accepted. It
     * cannot be told apart from day-first for the first twelve days of a month, and
     * silently reading 04/03/2026 as 3 April in one workbook and 4 March in another
     * is the kind of error that surfaces a year later as a rent period nobody can
     * explain.</p>
     */
    // Break-it R3 data3 F3: STRICT resolution for every form (ISO_LOCAL_DATE already is).
    // A SMART day-first pattern turned 31/11/2026 into 2026-11-30 and posted a lease on
    // a date nobody typed.
    //
    // 7 Dec 2026 meeting: the day and month may be typed without a leading zero (1/2/2026)
    // and the year with two digits (01/02/26 is 2026; a two-digit year is always 20yy).
    // Still day-first and still STRICT, so 12/31/2026 (month-first) and 31/2/26 are refused.
    // PR #524 review: the two-digit year only as dd/MM/yy — 1/2/26 is refused, so the
    // shortest form that can be read either way is at least written out in full.
    //
    // 15 Dec 2026, a client's AI-formatted workbooks: year-first dates (2026/01/15,
    // 2026.01.15), DD.MM.YYYY, English month names (15-Jan-2026, Jan 15, 2026) and Excel
    // date serials typed as plain numbers. Every one of them names the month or puts the
    // year first, so none can be read two ways; month-first numbers are still refused.
    private static final List<DateTimeFormatter> DATE_FORMATS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE,
            dayFirst('/', false), dayFirst('-', false),
            dayFirst('/', true), dayFirst('-', true),
            dayFirst('.', false),
            yearFirst('-'), yearFirst('/'), yearFirst('.'));

    /** What {@link #parseDateOrNull} accepts, for the error a refused cell gets. */
    public static final String DATE_FORMATS_HELP =
            "DD/MM/YYYY, D/M/YYYY, DD/MM/YY (a two-digit year is always 20YY, and needs a two-digit day and month),"
                    + " the same with '-' or (four-digit year only) '.', YYYY-MM-DD, YYYY/MM/DD, YYYY.MM.DD,"
                    + " a month in English (15-Jan-2026, 15 January 2026, Jan 15, 2026),"
                    + " or an Excel date cell or date number";

    /**
     * Year, month, day, separated by {@code sep}: a four-digit year, then a month and a
     * day of one or two digits. Nobody writes year/day/month, so year-first is never
     * ambiguous.
     */
    private static DateTimeFormatter yearFirst(char sep) {
        return new java.time.format.DateTimeFormatterBuilder()
                .appendValue(java.time.temporal.ChronoField.YEAR, 4, 4, java.time.format.SignStyle.NOT_NEGATIVE)
                .appendLiteral(sep)
                .appendValue(java.time.temporal.ChronoField.MONTH_OF_YEAR, 1, 2, java.time.format.SignStyle.NOT_NEGATIVE)
                .appendLiteral(sep)
                .appendValue(java.time.temporal.ChronoField.DAY_OF_MONTH, 1, 2, java.time.format.SignStyle.NOT_NEGATIVE)
                .toFormatter(Locale.ENGLISH).withResolverStyle(java.time.format.ResolverStyle.STRICT);
    }

    /** 15-Jan-2026, 15 Jan 2026, 15 January 2026 (a dot after an abbreviation allowed). */
    private static final java.util.regex.Pattern DAY_MONTH_NAME_YEAR = java.util.regex.Pattern.compile(
            "(\\d{1,2})(?:\\s+|-)(\\p{Alpha}+)\\.?(?:\\s+|-)(\\d{4})");
    /** Jan 15, 2026, January 15 2026. */
    private static final java.util.regex.Pattern MONTH_NAME_DAY_YEAR = java.util.regex.Pattern.compile(
            "(\\p{Alpha}+)\\.?\\s+(\\d{1,2}),?\\s+(\\d{4})");
    /** An ISO date with a time of day after it, as a date-time pasted as text prints: 2026-01-15 00:00:00. */
    private static final java.util.regex.Pattern ISO_WITH_TIME = java.util.regex.Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2})[T ]\\d{1,2}:\\d{2}(?::\\d{2}(?:\\.\\d{1,9})?)?");
    /**
     * An Excel date serial as {@link #getCellString} renders a number: a date column whose
     * cells lost their date format reads "46037", a formula's date result "46037.0".
     * Five digits only, so a year (2026) or a day count is never taken for a date.
     */
    private static final java.util.regex.Pattern EXCEL_SERIAL = java.util.regex.Pattern.compile("\\d{5}(?:\\.\\d+)?");
    /**
     * The serials read as dates lie strictly between these: 4 Oct 1954 to 10 Jan 2119. The AI formatter's
     * {@code ValueTransforms.date} uses the same window, so the two agree on a number.
     */
    static final int EXCEL_SERIAL_MIN = 20000;
    static final int EXCEL_SERIAL_MAX = 80000;

    /** English month names, full and three-letter (and "sept"), lower case. */
    private static final Map<String, Integer> MONTH_NAMES = monthNames();

    private static Map<String, Integer> monthNames() {
        Map<String, Integer> m = new HashMap<>();
        for (java.time.Month month : java.time.Month.values()) {
            m.put(month.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH).toLowerCase(Locale.ROOT),
                    month.getValue());
            m.put(month.name().substring(0, 3).toLowerCase(Locale.ROOT), month.getValue());
        }
        m.put("sept", 9);
        return Map.copyOf(m);
    }

    /**
     * Day, month, year, separated by {@code sep}: a day and a month of one or two digits
     * (never three: 001/02/2026 is not a date), then a four-digit year or, with
     * {@code twoDigitYear}, a two-digit day and month and exactly two year digits read
     * as 2000-2099 ({@code dd/MM/yy}).
     */
    private static DateTimeFormatter dayFirst(char sep, boolean twoDigitYear) {
        int minDigits = twoDigitYear ? 2 : 1;
        java.time.format.DateTimeFormatterBuilder b = new java.time.format.DateTimeFormatterBuilder()
                .appendValue(java.time.temporal.ChronoField.DAY_OF_MONTH, minDigits, 2, java.time.format.SignStyle.NOT_NEGATIVE)
                .appendLiteral(sep)
                .appendValue(java.time.temporal.ChronoField.MONTH_OF_YEAR, minDigits, 2, java.time.format.SignStyle.NOT_NEGATIVE)
                .appendLiteral(sep);
        if (twoDigitYear) {
            b.appendValueReduced(java.time.temporal.ChronoField.YEAR, 2, 2, 2000);
        } else {
            b.appendValue(java.time.temporal.ChronoField.YEAR, 4, 4, java.time.format.SignStyle.NOT_NEGATIVE);
        }
        return b.toFormatter(Locale.ENGLISH).withResolverStyle(java.time.format.ResolverStyle.STRICT);
    }

    /**
     * The date this cell holds, or null when it is blank or none of: {@link #DATE_FORMATS},
     * a day and an English month name and a year in either order, an ISO date with a time
     * after it, or a five-digit Excel date serial.
     */
    public static LocalDate parseDateOrNull(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim();
        for (DateTimeFormatter f : DATE_FORMATS) {
            try {
                return LocalDate.parse(value, f);
            } catch (DateTimeParseException ignored) {
                // try the next shape; an unparseable value is the caller's error to report
            }
        }
        java.util.regex.Matcher m = DAY_MONTH_NAME_YEAR.matcher(value);
        if (m.matches()) return dateOrNull(m.group(3), m.group(2), m.group(1));
        m = MONTH_NAME_DAY_YEAR.matcher(value);
        if (m.matches()) return dateOrNull(m.group(3), m.group(1), m.group(2));
        m = ISO_WITH_TIME.matcher(value);
        if (m.matches()) return parseDateOrNull(m.group(1));
        if (EXCEL_SERIAL.matcher(value).matches()) {
            double serial = Double.parseDouble(value);
            if (serial > EXCEL_SERIAL_MIN && serial < EXCEL_SERIAL_MAX) {
                // Excel's day 0 is 30 Dec 1899 once its phantom 29 Feb 1900 is behind it.
                return LocalDate.of(1899, 12, 30).plusDays((long) serial);
            }
        }
        return null;
    }

    /** The date of a year, an English month name and a day; null when the name is no month or the day does not exist. */
    private static LocalDate dateOrNull(String year, String monthName, String day) {
        Integer month = MONTH_NAMES.get(monthName.toLowerCase(Locale.ROOT));
        if (month == null) return null;
        try {
            return LocalDate.of(Integer.parseInt(year), month, Integer.parseInt(day));
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }

    /**
     * A text date with a one-digit day or month and a four-digit year: 3/4/2026,
     * 3-04-2026, and (#555 review, minor 5) the dotted 3.4.2026 the parser also reads.
     */
    private static final java.util.regex.Pattern UNPADDED_DAY_FIRST =
            java.util.regex.Pattern.compile("(\\d{1,2})([/.-])(\\d{1,2})\\2(\\d{4})");

    /**
     * PR #524 review: the warning a text date gets when it could have been meant
     * month-first, or null. Only the unpadded forms (3/4/2026) are flagged, and only
     * when both the day and the month are 12 or under and differ: 13/4/2026 and
     * 4/4/2026 read the same either way, and the padded 03/04/2026 is the form the
     * client's PACT exports print, day-first. The date is still read day-first.
     */
    public static String ambiguousDateWarningOrNull(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.trim();
        java.util.regex.Matcher m = UNPADDED_DAY_FIRST.matcher(value);
        if (!m.matches()) return null;
        if (m.group(1).length() == 2 && m.group(3).length() == 2) return null;
        int day = Integer.parseInt(m.group(1));
        int month = Integer.parseInt(m.group(3));
        if (day > 12 || month > 12 || day == month) return null;
        LocalDate d = parseDateOrNull(value);
        if (d == null) return null;
        return value + " read as " + d.getDayOfMonth() + " "
                + d.getMonth().getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH) + " " + d.getYear()
                + " (day/month). Check it is not a US-style month/day date.";
    }

    /** Adds {@link #ambiguousDateWarningOrNull}'s warning for this cell to {@code warnings}, if it has one. */
    public static void warnIfAmbiguousDate(String raw, String sheet, int rowNum, String field,
                                           List<com.datagami.rentaxis.api.dto.ImportErrorDTO> warnings) {
        String w = ambiguousDateWarningOrNull(raw);
        if (w != null && warnings != null) {
            warnings.add(new com.datagami.rentaxis.api.dto.ImportErrorDTO(sheet, rowNum, field, field + ": " + w));
        }
    }

    /**
     * Maps header names (case-insensitive, trimmed) to column indexes for a sheet.
     * Reading columns by name is what lets a new column be appended to the template
     * without breaking a workbook downloaded last month.
     */
    public static final class HeaderIndex {
        private final Map<String, Integer> byName;

        public HeaderIndex(Sheet sheet) {
            Map<String, Integer> m = new HashMap<>();
            Row header = sheet.getRow(sheet.getFirstRowNum());
            if (header == null) header = sheet.getRow(0);
            if (header != null) {
                for (int c = 0; c < header.getLastCellNum(); c++) {
                    Cell cell = header.getCell(c);
                    if (cell == null) continue;
                    String v = cell.getCellType() == CellType.STRING
                            ? clean(cell.getStringCellValue())
                            : "";
                    if (!v.isEmpty()) m.put(v.toLowerCase(Locale.ROOT), c);
                }
            }
            this.byName = m;
        }

        /** -1 when the header isn't present (old template). */
        public int col(String name) {
            Integer v = byName.get(name.toLowerCase(Locale.ROOT));
            return v == null ? -1 : v;
        }

        public boolean has(String name) {
            return byName.containsKey(name.toLowerCase(Locale.ROOT));
        }
    }
}
