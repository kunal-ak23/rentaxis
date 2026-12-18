package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.WorkbookGuard;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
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
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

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
    public static final String TOO_LARGE = "The file is larger than the 5 MB limit";
    /** Data rows per sheet/table. Hundreds is the expected case; a few thousand is a whole portfolio. */
    public static final int MAX_ROWS_PER_TABLE = 3000;
    public static final int MAX_COLUMNS = 120;
    public static final int MAX_TABLES = 20;
    public static final int MAX_PDF_PAGES = 40;
    public static final int MAX_CELL_CHARS = 2000;
    /** Merged regions per sheet; a real rent roll has a handful. */
    public static final int MAX_MERGED_REGIONS = 10_000;
    /** Cells a sheet's merged regions may cover, all regions together (overlaps counted again). */
    public static final int MAX_MERGED_FILL_CELLS = 500_000;
    /** Tables in a Word document, empty ones included; a real one has a few. */
    public static final int MAX_DOCX_TABLES = 500;
    /** Table cells in a Word document, all tables together: the workbook reader's own cap. */
    public static final int MAX_DOCX_CELLS = WorkbookGuard.MAX_TOTAL_CELLS;

    /** Parts in a .docx/.xlsx archive; real ones have tens. */
    public static final int MAX_ZIP_ENTRIES = 1000;
    /** What a .docx/.xlsx may unpack to, all parts together. */
    public static final long MAX_ZIP_UNPACKED_BYTES = 100L * 1024 * 1024;
    /**
     * One part of a .docx, unpacked. POI builds the whole object graph of the main document
     * (and of each header, footer and note part) before any row or cell limit can run, at
     * many times the XML's size; a document of a few thousand table rows is a few MB of XML.
     * Every part is held to this, whatever its name, since the main part can be named anything.
     */
    public static final long MAX_DOCX_PART_BYTES = 20L * 1024 * 1024;
    /** Every part of a .docx together, unpacked: the parts POI parses besides the main one, and the images. */
    public static final long MAX_DOCX_UNPACKED_BYTES = 40L * 1024 * 1024;
    /** Unpacked-to-packed ratio past which a part is a bomb rather than repetitive XML. */
    public static final int MAX_ZIP_RATIO = 100;
    /** Below this a part is not judged by ratio: tiny parts compress absurdly well. */
    static final long ZIP_RATIO_GRACE_BYTES = 10L * 1024 * 1024;

    /** Text a PDF may yield, all pages together. */
    public static final int MAX_PDF_TEXT_CHARS = 5_000_000;
    /** Glyphs a PDF may hold; each costs a few hundred bytes while its page is read. */
    public static final int MAX_PDF_GLYPHS = 300_000;
    /** Main memory PDFBox's stream cache may use. */
    static final long PDF_STREAM_CACHE_BYTES = 50L * 1024 * 1024;

    static final String TOO_MUCH_DATA = "This file unpacks to far more data than a portfolio needs; save it again normally and retry";

    public static final String SUPPORTED = ".xlsx, .xls, .csv, .docx or .pdf";

    private static final byte[] ZIP = {0x50, 0x4B, 0x03, 0x04};
    private static final byte[] OLE = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0};
    private static final byte[] PDF = {0x25, 0x50, 0x44, 0x46};
    private static final Pattern TEXT_SPLIT = Pattern.compile("\\t|\\s{2,}|\\s*\\|\\s*");

    static {
        // The process-wide POI zip limits, for every reader here — not only the .xlsx one
        // that goes through WorkbookGuard (whose own static initialiser would otherwise be
        // the only thing setting them, and only once some .xlsx had been read).
        WorkbookGuard.applyLimits();
    }

    private SourceFileReader() {
    }

    public static List<SourceTable> read(byte[] bytes, String filename) {
        WorkbookGuard.applyLimits();
        if (bytes == null || bytes.length == 0) throw AiFormatException.badFile("The file is empty");
        if (bytes.length > MAX_FILE_BYTES) {
            throw AiFormatException.badFile(TOO_LARGE);
        }
        String ext = extension(filename);
        List<SourceTable> tables = switch (ext) {
            case "xlsx", "xlsm" -> {
                if (!starts(bytes, ZIP)) throw AiFormatException.badFile("This file is not a valid .xlsx workbook");
                preScanZip(bytes);
                yield readXlsx(bytes);
            }
            case "xls" -> {
                if (starts(bytes, ZIP)) { // an .xlsx saved with the old extension
                    preScanZip(bytes);
                    yield readXlsx(bytes);
                }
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
                preScanZip(bytes, MAX_DOCX_PART_BYTES, MAX_DOCX_UNPACKED_BYTES);
                yield readDocx(bytes, baseName(filename));
            }
            case "pdf" -> {
                if (!starts(bytes, PDF)) throw AiFormatException.badFile("This file is not a valid PDF");
                PdfGuard.preScan(bytes);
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
            throw AiFormatException.badFile(e.getMessage(), e.getCode());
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
        int withData = 0;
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
                    // Formatting run out to the sheet's last column (XFD) leaves empty cells
                    // that would make every row look 120 columns wide; they are not data.
                    trimTrailingBlankCells(cells);
                }
                boolean blank = cells.stream().allMatch(String::isBlank);
                // A data row past the cap refuses now, before the rest of the sheet is read;
                // blank rows past it (formatting run to the bottom of the sheet) are not kept.
                if (rows.size() > MAX_ROWS_PER_TABLE) {
                    if (blank) continue;
                    throw tooManyRows(sheet.getSheetName());
                }
                rows.add(cells);
            }
            // Limits first, then the merged-region fill — which is bounded on its own as well.
            trimTrailingBlankRows(rows);
            checkRows(sheet.getSheetName(), rows);
            fillMergedRegions(sheet, rows);
            trimTrailingBlankRows(rows);
            if (!rows.isEmpty() && ++withData > MAX_TABLES) {
                throw AiFormatException.badFile("The file has more than " + MAX_TABLES + " sheets or tables with data");
            }
            out.add(new SourceTable(sheet.getSheetName(), rows));
        }
        return out;
    }

    /**
     * A merged block (a property name spanning ten rows, say) holds its value in its
     * top-left cell only; every row it covers means that value, so each gets it.
     */
    private static void fillMergedRegions(Sheet sheet, List<List<String>> rows) {
        if (sheet.getNumMergedRegions() > MAX_MERGED_REGIONS) {
            throw AiFormatException.badFile("'" + sheet.getSheetName() + "' has more than " + MAX_MERGED_REGIONS
                    + " merged cell blocks; unmerge them and try again");
        }
        long filled = 0;
        for (CellRangeAddress region : sheet.getMergedRegions()) {
            int r0 = region.getFirstRow(), c0 = region.getFirstColumn();
            if (r0 >= rows.size() || c0 >= MAX_COLUMNS) continue;
            String v = c0 < rows.get(r0).size() ? rows.get(r0).get(c0) : "";
            if (v.isEmpty()) continue;
            if ((long) (region.getLastRow() - r0 + 1) * (region.getLastColumn() - c0 + 1) > 50_000) continue;
            for (int r = r0; r <= Math.min(region.getLastRow(), rows.size() - 1); r++) {
                List<String> row = rows.get(r);
                for (int c = c0; c <= Math.min(region.getLastColumn(), MAX_COLUMNS - 1); c++) {
                    // Every cell a region covers counts, filled or not: overlapping regions
                    // would otherwise walk the same cells again and again for free.
                    if (++filled > MAX_MERGED_FILL_CELLS) {
                        throw AiFormatException.badFile("'" + sheet.getSheetName()
                                + "' has too many merged cells; unmerge them and try again");
                    }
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
            List<SourceTable> out = docxTables(doc, name, MAX_ROWS_PER_TABLE, MAX_DOCX_CELLS, MAX_DOCX_TABLES);
            if (!out.isEmpty()) return out;
            List<String> lines = new ArrayList<>();
            for (XWPFParagraph p : doc.getParagraphs()) lines.add(p.getText());
            return List.of(linesToTable(name, lines));
        } catch (IOException | RuntimeException e) {
            if (e instanceof AiFormatException afe) throw afe;
            throw AiFormatException.badFile("This Word document could not be read");
        }
    }

    /**
     * A Word document's tables, refused as soon as a cap is passed while they are read
     * rather than after: rows per table, table cells all tables together, and tables.
     */
    static List<SourceTable> docxTables(XWPFDocument doc, String name, int maxRows, int maxCells, int maxTables) {
        List<XWPFTable> tables = doc.getTables();
        if (tables.size() > maxTables) {
            throw AiFormatException.badFile("This Word document has more than " + maxTables + " tables");
        }
        List<SourceTable> out = new ArrayList<>();
        long cells = 0;
        int n = 0;
        int withData = 0;
        for (XWPFTable table : tables) {
            String tableName = name + " table " + ++n;
            List<List<String>> rows = new ArrayList<>();
            for (XWPFTableRow tr : table.getRows()) {
                List<XWPFTableCell> tcs = tr.getTableCells();
                cells += Math.max(1, tcs.size()); // an empty row still costs a row
                if (cells > maxCells) {
                    throw AiFormatException.badFile("This Word document has more than " + maxCells
                            + " table cells; split it and format it in parts");
                }
                List<String> row = new ArrayList<>();
                for (int c = 0; c < Math.min(tcs.size(), MAX_COLUMNS); c++) row.add(clip(tcs.get(c).getText().trim()));
                rows.add(row);
                // +1: the header row is not a data row. Trailing blank rows are trimmed below, so only a
                // row with text can take a table past the cap.
                if (rows.size() > maxRows + 1 && !isBlank(row)) throw tooManyRows(tableName, maxRows);
            }
            trimTrailingBlankRows(rows);
            if (!rows.isEmpty() && ++withData > MAX_TABLES) {
                throw AiFormatException.badFile("The file has more than " + MAX_TABLES + " sheets or tables with data");
            }
            out.add(new SourceTable(tables.size() == 1 ? name : tableName, rows));
        }
        return out;
    }

    private static boolean isBlank(List<String> row) {
        return row.stream().allMatch(v -> v == null || v.isBlank());
    }

    private static List<SourceTable> readPdf(byte[] bytes, String name) {
        // A bounded stream cache rather than PDFBox's unlimited default; the decode bombs
        // that cache does not see are refused by PdfGuard.preScan before this runs.
        try (PDDocument doc = Loader.loadPDF(new RandomAccessReadBuffer(bytes), "", null, null,
                MemoryUsageSetting.setupMainMemoryOnly(PDF_STREAM_CACHE_BYTES).streamCache)) {
            int pages = doc.getNumberOfPages();
            if (pages > MAX_PDF_PAGES) {
                throw AiFormatException.badFile("The PDF has more than " + MAX_PDF_PAGES + " pages");
            }
            PdfGuard.BoundedTextStripper stripper = new PdfGuard.BoundedTextStripper(MAX_PDF_GLYPHS);
            stripper.setSortByPosition(true);
            // Page by page, so the running total stops a runaway before the next page is read.
            StringBuilder text = new StringBuilder();
            for (int p = 1; p <= pages; p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                text.append(stripper.getText(doc));
                if (text.length() > MAX_PDF_TEXT_CHARS) {
                    throw AiFormatException.badFile(PdfGuard.TOO_MUCH_TEXT);
                }
            }
            if (text.isEmpty() || text.toString().isBlank()) {
                throw AiFormatException.badFile(
                        "No text was found in this PDF (a scanned PDF has none); upload the spreadsheet it came from");
            }
            return List.of(linesToTable(name, Arrays.asList(text.toString().split("\\R"))));
        } catch (org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException e) {
            throw AiFormatException.badFile("This PDF is password protected");
        } catch (IOException e) {
            throw AiFormatException.badFile("This PDF could not be read");
        } catch (PdfGuard.LimitExceeded e) {
            throw AiFormatException.badFile(e.getMessage());
        }
    }

    static SourceTable linesToTable(String name, List<String> lines) {
        List<List<String>> rows = new ArrayList<>();
        for (String line : lines) {
            if (line == null || line.isBlank()) continue;
            List<String> cells = new ArrayList<>();
            for (String part : TEXT_SPLIT.split(line.strip())) cells.add(clip(part.trim()));
            rows.add(capColumns(cells));
            checkRows(name, rows); // while reading, not after: a document's lines are not counted first
        }
        return new SourceTable(name, rows);
    }

    // ------------------------------------------------------------------ helpers

    private static void checkRows(String name, List<List<String>> rows) {
        // +1: the header row is not a data row.
        if (rows.size() > MAX_ROWS_PER_TABLE + 1) throw tooManyRows(name);
    }

    private static AiFormatException tooManyRows(String name) {
        return tooManyRows(name, MAX_ROWS_PER_TABLE);
    }

    private static AiFormatException tooManyRows(String name, int maxRows) {
        return AiFormatException.badFile("'" + name + "' has more than " + maxRows
                + " rows; split the file and format it in parts");
    }

    /**
     * A .docx or .xlsx is a zip, and POI inflates it in memory. Before POI sees it, every
     * part is inflated here into nothing — counted, not kept — and the archive refused if it
     * has too many parts, unpacks to too much in total, or a large part is packed far
     * tighter than real XML ever is. POI's own ratio and size limits (applied above for
     * every reader) are the second fence.
     */
    static void preScanZip(byte[] bytes) {
        preScanZip(bytes, Long.MAX_VALUE, MAX_ZIP_UNPACKED_BYTES);
    }

    /** {@link #preScanZip(byte[])} with a limit on each part and on all of them, unpacked. */
    static void preScanZip(byte[] bytes, long maxPartBytes, long maxTotalBytes) {
        CountingInputStream counted = new CountingInputStream(new ByteArrayInputStream(bytes));
        try (ZipInputStream zip = new ZipInputStream(counted)) {
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int entries = 0;
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > MAX_ZIP_ENTRIES) {
                    throw AiFormatException.badFile("This file has more than " + MAX_ZIP_ENTRIES + " internal parts");
                }
                long packedAtStart = counted.count;
                long unpacked = 0;
                int n;
                while ((n = zip.read(buf)) > 0) {
                    unpacked += n;
                    total += n;
                    if (total > maxTotalBytes || unpacked > maxPartBytes) throw AiFormatException.badFile(TOO_MUCH_DATA);
                    if (unpacked > ZIP_RATIO_GRACE_BYTES
                            && unpacked / Math.max(1, counted.count - packedAtStart) > MAX_ZIP_RATIO) {
                        throw AiFormatException.badFile(TOO_MUCH_DATA);
                    }
                }
            }
            if (entries == 0) throw AiFormatException.badFile("This file is not a readable Office document");
        } catch (IOException | IllegalArgumentException e) {
            throw AiFormatException.badFile("This file is not a readable Office document");
        }
    }

    /** Bytes the zip reader has pulled from the upload so far: the packed side of the ratio. */
    private static final class CountingInputStream extends FilterInputStream {
        long count;

        CountingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long k = super.skip(n);
            count += k;
            return k;
        }
    }

    private static void trimTrailingBlankRows(List<List<String>> rows) {
        while (!rows.isEmpty() && rows.get(rows.size() - 1).stream().allMatch(v -> v == null || v.isBlank())) {
            rows.remove(rows.size() - 1);
        }
    }

    private static void trimTrailingBlankCells(List<String> cells) {
        while (!cells.isEmpty() && cells.get(cells.size() - 1).isBlank()) cells.remove(cells.size() - 1);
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
