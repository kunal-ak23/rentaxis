package com.datagami.rentaxis.core.service.aiformat;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataValidation;
import org.apache.poi.ss.usermodel.DataValidationConstraint;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What the portfolio import template looks like, read <em>from the template itself</em>.
 *
 * <p>The sheets, the header row of each, the dropdown values and an example value per
 * column are all taken from the workbook {@code PortfolioTemplateService.generateTemplate()}
 * builds, so a column added to, renamed in or given a dropdown by the template reaches
 * the AI formatter with no change here. The only thing the workbook does not say is which
 * columns the importer insists on; {@link #REQUIRED_HINTS} carries that, as hints keyed by
 * header name and applied only to headers the live template still has — a renamed column
 * simply stops being flagged, it never breaks the formatter.</p>
 */
public record TemplateSchema(List<SheetSpec> sheets) {

    public enum Kind { TEXT, DATE, ENUM }

    public record ColumnSpec(String name, int index, List<String> allowedValues, boolean required,
                             Kind kind, String example) {
    }

    public record SheetSpec(String name, List<ColumnSpec> columns) {

        public Optional<ColumnSpec> column(String header) {
            if (header == null) return Optional.empty();
            String key = header.trim().toLowerCase(Locale.ROOT);
            return columns.stream().filter(c -> c.name().toLowerCase(Locale.ROOT).equals(key)).findFirst();
        }

        public List<String> headers() {
            return columns.stream().map(ColumnSpec::name).toList();
        }
    }

    /**
     * Columns the importer refuses blank, by sheet. Hints only: they decide which blank
     * cells the formatter highlights, and they are dropped for any header the template
     * no longer has. Both the current and the older sheet names are listed.
     */
    static final Map<String, Set<String>> REQUIRED_HINTS = Map.of(
            "properties", Set.of("propertyname", "emirate", "type"),
            "units", Set.of("propertyname", "unitnumber"),
            "tenants", Set.of("name", "email", "phone"),
            "renters", Set.of("name", "email", "phone"),
            "tenancy contracts", Set.of("propertyname", "unitnumber", "renteremail", "startdate", "enddate"),
            "leases", Set.of("propertyname", "unitnumber", "renteremail", "startdate", "enddate"),
            "cheques", Set.of("propertyname", "unitnumber", "renteremail", "duedate", "amount", "routingno", "accountno"),
            "parking", Set.of("propertyname", "baynumber"));

    /** Older sheet names a model (or a person) may still use, mapped to the template's names when those exist. */
    private static final Map<String, String> ALIASES = Map.of(
            "renters", "tenants",
            "leases", "tenancy contracts",
            "contracts", "tenancy contracts");

    public Optional<SheetSpec> sheet(String name) {
        if (name == null) return Optional.empty();
        String key = name.trim().toLowerCase(Locale.ROOT);
        Optional<SheetSpec> direct = sheets.stream()
                .filter(s -> s.name().toLowerCase(Locale.ROOT).equals(key)).findFirst();
        if (direct.isPresent()) return direct;
        String alias = ALIASES.get(key);
        return alias == null ? Optional.empty() : sheet(alias);
    }

    /** Reads the schema out of template bytes. */
    public static TemplateSchema fromTemplate(byte[] templateBytes) {
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(templateBytes))) {
            List<SheetSpec> sheets = new ArrayList<>();
            for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                Sheet sheet = wb.getSheetAt(s);
                Row header = sheet.getRow(0);
                if (header == null) continue;
                Map<Integer, List<String>> dropdowns = dropdowns(sheet);
                Row example = sheet.getRow(1);
                Set<String> required = REQUIRED_HINTS.getOrDefault(
                        sheet.getSheetName().toLowerCase(Locale.ROOT), Set.of());
                List<ColumnSpec> columns = new ArrayList<>();
                for (int c = 0; c < header.getLastCellNum(); c++) {
                    Cell cell = header.getCell(c);
                    if (cell == null) continue;
                    String name = cell.getStringCellValue().trim();
                    if (name.isEmpty()) continue;
                    List<String> allowed = dropdowns.getOrDefault(c, List.of());
                    Kind kind = !allowed.isEmpty() ? Kind.ENUM
                            : name.toLowerCase(Locale.ROOT).endsWith("date") ? Kind.DATE : Kind.TEXT;
                    String ex = example == null ? "" : SourceFileReader.render(example.getCell(c));
                    columns.add(new ColumnSpec(name, c, allowed,
                            required.contains(name.toLowerCase(Locale.ROOT)), kind, ex));
                }
                sheets.add(new SheetSpec(sheet.getSheetName(), List.copyOf(columns)));
            }
            return new TemplateSchema(List.copyOf(sheets));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Column index → the explicit list of a dropdown covering it. */
    private static Map<Integer, List<String>> dropdowns(Sheet sheet) {
        Map<Integer, List<String>> out = new LinkedHashMap<>();
        if (!(sheet instanceof XSSFSheet xs)) return out;
        for (DataValidation dv : xs.getDataValidations()) {
            DataValidationConstraint constraint = dv.getValidationConstraint();
            String[] values = constraint == null ? null : constraint.getExplicitListValues();
            if (values == null || values.length == 0) continue;
            for (CellRangeAddress range : dv.getRegions().getCellRangeAddresses()) {
                for (int c = range.getFirstColumn(); c <= range.getLastColumn(); c++) {
                    out.putIfAbsent(c, List.of(values));
                }
            }
        }
        return out;
    }
}
