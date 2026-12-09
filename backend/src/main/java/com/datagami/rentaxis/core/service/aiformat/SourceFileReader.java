package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.WorkbookGuard;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Reads whatever the user uploaded into plain {@link SourceTable}s, deterministically
 * and without the model: .xlsx, .xls and .csv properly; .docx (its tables, else its
 * lines) and text-based .pdf on a best-effort basis (lines split on tabs, runs of two
 * or more spaces, or pipes). A scanned PDF has no text and is refused with a sentence.
 *
 * <p>Every limit throws {@link AiFormatException.Reason#BAD_FILE} with a sentence the
 * user can act on. Nothing here logs cell contents.</p>
 */
public final class SourceFileReader {

    public static final long MAX_FILE_BYTES = 5L * 1024 * 1024;
    /** Data rows per sheet/table. Hundreds is the expected case; a few thousand is a whole portfolio. */
    public static final int MAX_ROWS_PER_TABLE = 3000;
    public static final int MAX_COLUMNS = 120;
    public static final int MAX_TABLES = 20;
    public static final int MAX_PDF_PAGES = 40;
    public static final int MAX_CELL_CHARS = 2000;

    public static final String SUPPORTED = ".xlsx, .xls, .csv, .docx or .pdf";

    private static final byte[] ZIP = {0x50, 0x4B, 0x03, 0x04};
    private static final byte[] OLE = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0};
    private static final byte[] PDF = {0x25, 0x50, 0x44, 0x46};
    private static final Pattern TEXT_SPLIT = Pattern.compile("\\t|\\s{2,}|\\s*\\|\\s*");

    private SourceFileReader() {
    }

    public static List<SourceTable> read(byte[] bytes, String filename) {
        if (bytes == null || bytes.length == 0) throw AiFormatException.badFile("The file is empty");
        if (bytes.length > MAX_FILE_BYTES) {
            throw AiFormatException.badFile("The file is larger than the 5 MB limit");
        }
        String ext = extension(filename);
        List<SourceTable> tables = switch (ext) {
            case "xlsx", "xlsm" -> {
                if (!starts(bytes, ZIP)) throw AiFormatException.badFile("This file is not a valid .xlsx workbook");
                yield readXlsx(bytes);
            }
            case "xls" -> {
                if (starts(bytes, ZIP)) yield readXlsx(bytes); // an .xlsx saved with the old extension
                if (!starts(bytes, OLE)) throw AiFormatException.badFile("This file is not a valid .xls workbook");
                yield readXls(bytes);
            }
            case "csv", "txt", "tsv" -> {
                if (starts(bytes, ZIP) || starts(bytes, OLE) || starts(bytes, PDF)) {
                    throw AiFormatException.badFile("This file is not a text CSV; save it as .xlsx or .csv and try again");
                }
                yield List.of(readCsv(bytes, baseName(filename)));
            }
            case "docx" -> {
                if (!starts(bytes, ZIP)) throw AiFormatException.badFile("This file is not a valid .docx document");
                yield readDocx(bytes, baseName(filename));
            }
            case "pdf" -> {
                if (!starts(bytes, PDF)) throw AiFormatException.badFile("This file is not a valid PDF");
                yield readPdf(bytes, baseName(filename));
            }
            default -> throw AiFormatException.badFile("Unsupported file type. Upload a " + SUPPORTED + " file");
        };
        List<SourceTable> nonEmpty = tables.stream().filter(t -> !t.rows().isEmpty()).toList();
        if (nonEmpty.isEmpty()) throw AiFormatException.badFile("No rows were found in this file");
        if (nonEmpty.size() > MAX_TABLES) {
            throw AiFormatException.badFile("The file has more than " + MAX_TABLES + " sheets or tables with data");
        }
        return nonEmpty;
    }

    // ------------------------------------------------------------------ spreadsheets

    private static List<SourceTable> readXlsx(byte[] bytes) {
        Workbook wb;
        try {
            wb = WorkbookGuard.open(bytes);
        } catch (BusinessRuleViolationException e) {
            throw AiFormatException.badFile(e.getMessage());
        }
        try (wb) {
            return readWorkbook(wb);
        } catch (IOException e) {
            throw AiFormatException.badFile("This workbook could not be read");
        }
    }

    private static List<SourceTable> readXls(byte[] bytes) {
        try (Workbook wb = new HSSFWorkbook(new ByteArrayInputStream(bytes))) {
            return readWorkbook(wb);
        } catch (org.apache.poi.EncryptedDocumentException e) {
            throw AiFormatException.badFile("This workbook is password protected; remove the password and try again");
        } catch (IOException | RuntimeException e) {
            if (e instanceof AiFormatException afe) throw afe;
            throw AiFormatException.badFile("This .xls workbook could not be read");
        }
    }

    private static List<SourceTable> readWorkbook(Workbook wb) {
        List<SourceTable> out = new ArrayList<>();
        for (int s = 0; s < wb.getNumberOfSheets(); s++) {
            Sheet sheet = wb.getSheetAt(s);
            List<List<String>> rows = new ArrayList<>();
            int last = sheet.getLastRowNum();
            for (int r = 0; r <= last; r++) {
                Row row = sheet.getRow(r);
                List<String> cells = new ArrayList<>();
                if (row != null) {
                    int lastCell = Math.min(row.getLastCellNum(), MAX_COLUMNS);
                    for (int c = 0; c < lastCell; c++) cells.add(clip(render(row.getCell(c))));
                }
                rows.add(cells);
            }
            fillMergedRegions(sheet, rows);
            trimTrailingBlankRows(rows);
            checkRows(sheet.getSheetName(), rows);
            out.add(new SourceTable(sheet.getSheetName(), rows));
        }
        return out;
    }

    /**
     * A merged block (a property name spanning ten rows, say) holds its value in its
     * top-left cell only; every row it covers means that value, so each gets it.
     */
    private static void fillMergedRegions(Sheet sheet, List<List<String>> rows) {
        for (CellRangeAddress region : sheet.getMergedRegions()) {
            int r0 = region.getFirstRow(), c0 = region.getFirstColumn();
            if (r0 >= rows.size() || c0 >= MAX_COLUMNS) continue;
            String v = c0 < rows.get(r0).size() ? rows.get(r0).get(c0) : "";
            if (v.isEmpty()) continue;
            if ((long) (region.getLastRow() - r0 + 1) * (region.getLastColumn() - c0 + 1) > 50_000) continue;
            for (int r = r0; r <= Math.min(region.getLastRow(), rows.size() - 1); r++) {
                List<String> row = rows.get(r);
                for (int c = c0; c <= Math.min(region.getLastColumn(), MAX_COLUMNS - 1); c++) {
                    while (row.size() <= c) row.add("");
                    if (row.get(c).isEmpty()) row.set(c, v);
                }
            }
        }
    }

    /**
     * A cell as text: dates ISO (yyyy-MM-dd), numbers plain (no exponent, no trailing
     * .0), formulas by their cached result — no formula is ever evaluated.
     */
    public static String render(Cell cell) {
        if (cell == null) return "";
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) type = cell.getCachedFormulaResultType();
        try {
            return switch (type) {
                case STRING -> cell.getStringCellValue().trim();
                case NUMERIC -> {
                    if (DateUtil.isCellDateFormatted(cell)) {
                        yield cell.getLocalDateTimeCellValue().toLocalDate().toString();
                    }
                    double d = cell.getNumericCellValue();
                    if (Double.isNaN(d) || Double.isInfinite(d)) yield "";
                    yield BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
                }
                case BOOLEAN -> cell.getBooleanCellValue() ? "TRUE" : "FALSE";
                default -> "";
            };
        } catch (RuntimeException e) {
            return "";
        }
    }

    // ------------------------------------------------------------------ CSV

    static SourceTable readCsv(byte[] bytes, String name) {
        String text = decode(bytes);
        char delimiter = detectDelimiter(text);
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(ch);
                }
            } else if (ch == '"' && cell.isEmpty()) {
                quoted = true;
            } else if (ch == delimiter) {
                row.add(clip(cell.toString().trim()));
                cell.setLength(0);
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(clip(cell.toString().trim()));
                cell.setLength(0);
                rows.add(capColumns(row));
                row = new ArrayList<>();
                if (rows.size() > MAX_ROWS_PER_TABLE + 1) break;
            } else {
                cell.append(ch);
            }
        }
        if (!cell.isEmpty() || !row.isEmpty()) {
            row.add(clip(cell.toString().trim()));
            rows.add(capColumns(row));
        }
        trimTrailingBlankRows(rows);
        checkRows(name, rows);
        return new SourceTable(name, rows);
    }

    /** UTF-8 (BOM or not) when it decodes cleanly; Windows Arabic (1256) otherwise — what Excel writes in the Gulf. */
    private static String decode(byte[] bytes) {
        int offset = 0;
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            offset = 3;
        } else if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        } else if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, offset, bytes.length - offset, Charset.forName("windows-1256"));
        }
    }

    private static char detectDelimiter(String text) {
        int end = text.indexOf('\n');
        String first = end < 0 ? text : text.substring(0, end);
        char best = ',';
        long bestCount = -1;
        for (char c : new char[]{',', ';', '\t', '|'}) {
            long n = first.chars().filter(ch -> ch == c).count();
            if (n > bestCount) {
                best = c;
                bestCount = n;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ Word / PDF

    private static List<SourceTable> readDocx(byte[] bytes, String name) {
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            List<SourceTable> out = new ArrayList<>();
            int n = 0;
            for (XWPFTable table : doc.getTables()) {
                n++;
                List<List<String>> rows = new ArrayList<>();
                for (XWPFTableRow tr : table.getRows()) {
                    List<String> cells = new ArrayList<>();
                    for (XWPFTableCell tc : tr.getTableCells()) cells.add(clip(tc.getText().trim()));
                    rows.add(capColumns(cells));
                }
                trimTrailingBlankRows(rows);
                checkRows(name + " table " + n, rows);
                out.add(new SourceTable(doc.getTables().size() == 1 ? name : name + " table " + n, rows));
            }
            if (!out.isEmpty()) return out;
            List<String> lines = new ArrayList<>();
            for (XWPFParagraph p : doc.getParagraphs()) lines.add(p.getText());
            return List.of(linesToTable(name, lines));
        } catch (IOException | RuntimeException e) {
            if (e instanceof AiFormatException afe) throw afe;
            throw AiFormatException.badFile("This Word document could not be read");
        }
    }

    private static List<SourceTable> readPdf(byte[] bytes, String name) {
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            if (doc.getNumberOfPages() > MAX_PDF_PAGES) {
                throw AiFormatException.badFile("The PDF has more than " + MAX_PDF_PAGES + " pages");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            String text = stripper.getText(doc);
            if (text == null || text.isBlank()) {
                throw AiFormatException.badFile(
                        "No text was found in this PDF (a scanned PDF has none); upload the spreadsheet it came from");
            }
            return List.of(linesToTable(name, Arrays.asList(text.split("\\R"))));
        } catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException e) {
            throw AiFormatException.badFile("This PDF is password protected");
        } catch (IOException e) {
            throw AiFormatException.badFile("This PDF could not be read");
        }
    }

    static SourceTable linesToTable(String name, List<String> lines) {
        List<List<String>> rows = new ArrayList<>();
        for (String line : lines) {
            if (line == null || line.isBlank()) continue;
            List<String> cells = new ArrayList<>();
            for (String part : TEXT_SPLIT.split(line.strip())) cells.add(clip(part.trim()));
            rows.add(capColumns(cells));
        }
        checkRows(name, rows);
        return new SourceTable(name, rows);
    }

    // ------------------------------------------------------------------ helpers

    private static void checkRows(String name, List<List<String>> rows) {
        // +1: the header row is not a data row.
        if (rows.size() > MAX_ROWS_PER_TABLE + 1) {
            throw AiFormatException.badFile("'" + name + "' has more than " + MAX_ROWS_PER_TABLE
                    + " rows; split the file and format it in parts");
        }
    }

    private static void trimTrailingBlankRows(List<List<String>> rows) {
        while (!rows.isEmpty() && rows.get(rows.size() - 1).stream().allMatch(v -> v == null || v.isBlank())) {
            rows.remove(rows.size() - 1);
        }
    }

    private static List<String> capColumns(List<String> cells) {
        return cells.size() > MAX_COLUMNS ? new ArrayList<>(cells.subList(0, MAX_COLUMNS)) : cells;
    }

    private static String clip(String v) {
        if (v == null) return "";
        return v.length() > MAX_CELL_CHARS ? v.substring(0, MAX_CELL_CHARS) : v;
    }

    private static boolean starts(byte[] bytes, byte[] magic) {
        if (bytes.length < magic.length) return false;
        for (int i = 0; i < magic.length; i++) if (bytes[i] != magic[i]) return false;
        return true;
    }

    static String extension(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
    }

    private static String baseName(String filename) {
        if (filename == null || filename.isBlank()) return "Sheet1";
        String f = filename.replace('\\', '/');
        f = f.substring(f.lastIndexOf('/') + 1);
        int dot = f.lastIndexOf('.');
        String base = dot > 0 ? f.substring(0, dot) : f;
        base = base.length() > 60 ? base.substring(0, 60) : base;
        return base.isBlank() ? "Sheet1" : base;
    }
}
