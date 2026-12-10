package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.domain.entity.enums.AreaUnit;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Where each column of a Units sheet is, in both workbook dialects (v1 portfolio and
 * cut-over).
 *
 * <p>The Units sheet used to be read by position: PropertyName, BuildingName,
 * UnitNumber, UnitType, SizeSqft, ExpectedRent, DewaPremiseNo. Changeset 209 (7 Dec 2026)
 * puts an {@code AreaUnit} column next to the size and renames {@code SizeSqft} to the
 * neutral {@code Size}, which moves ExpectedRent and DewaPremiseNo one to the right. So
 * each column is found by its header now, and a workbook downloaded before the change
 * still imports unchanged:</p>
 * <ul>
 *   <li>the size is the {@code Size} column, or the older {@code SizeSqft} (or
 *       {@code Area});</li>
 *   <li>no {@code AreaUnit} column means square feet, which is what every older workbook
 *       meant;</li>
 *   <li>a column whose header is not there is read at its old position, unless another
 *       known header sits there (a sheet with no header names at all reads as it always
 *       did).</li>
 * </ul>
 */
public record UnitsSheetColumns(int property, int building, int unitNumber, int unitType,
                                int size, String sizeHeader, int areaUnit, int expectedRent, int dewa) {

    public static final String SIZE = "Size";
    public static final String AREA_UNIT = "AreaUnit";
    private static final List<String> SIZE_HEADERS = List.of(SIZE, "SizeSqft", "Area");
    private static final Set<String> KNOWN = Set.of("propertyname", "buildingname", "unitnumber", "unittype",
            "size", "sizesqft", "area", "areaunit", "expectedrent", "dewapremiseno");

    /** The columns of this sheet. */
    public static UnitsSheetColumns of(Sheet sheet) {
        SheetCells.HeaderIndex hi = new SheetCells.HeaderIndex(sheet);
        Row header = sheet.getRow(sheet.getFirstRowNum());
        int size = -1;
        String sizeHeader = SIZE;
        for (String h : SIZE_HEADERS) {
            if (hi.has(h)) {
                size = hi.col(h);
                sizeHeader = header == null ? h : SheetCells.getCellString(header, size);
                break;
            }
        }
        if (size < 0) size = legacy(header, 4);
        return new UnitsSheetColumns(
                at(hi, header, "PropertyName", 0), at(hi, header, "BuildingName", 1),
                at(hi, header, "UnitNumber", 2), at(hi, header, "UnitType", 3),
                size, sizeHeader, hi.col(AREA_UNIT),
                at(hi, header, "ExpectedRent", 5), at(hi, header, "DewaPremiseNo", 6));
    }

    private static int at(SheetCells.HeaderIndex hi, Row header, String name, int position) {
        return hi.has(name) ? hi.col(name) : legacy(header, position);
    }

    /** The old position, unless that cell is headed by another column this sheet knows. */
    private static int legacy(Row header, int position) {
        if (header == null) return position;
        String h = SheetCells.getCellString(header, position).toLowerCase(Locale.ROOT);
        return KNOWN.contains(h) ? -1 : position;
    }

    /** One data row, as text. */
    public record Cells(String property, String building, String unitNumber, String unitType,
                        String size, String areaUnit, String expectedRent, String dewa) {
    }

    public Cells read(Row row) {
        return new Cells(cell(row, property), cell(row, building), cell(row, unitNumber), cell(row, unitType),
                cell(row, size), cell(row, areaUnit), cell(row, expectedRent), cell(row, dewa));
    }

    private static String cell(Row row, int col) {
        return col < 0 ? "" : SheetCells.getCellString(row, col);
    }

    /**
     * The row's size in square feet (what {@code units.size_sqft} holds), checking the
     * size and the area unit on the way: a refusal is added to {@code errors} and null
     * returned. Blank size is null with no error.
     */
    public BigDecimal sizeSqft(Cells c, String sheet, int rowNum, List<ImportErrorDTO> errors) {
        return sizeSqft(c, sheet, rowNum, errors, null);
    }

    /**
     * The same, but a size typed with more than two decimals is rounded half-up to two
     * and {@code warnings} told, instead of refused (PR #524 review, the cut-over: a size
     * pasted from a PACT export or a calculator is not worth a refused workbook). A
     * non-numeric or non-positive size is still refused. A null {@code warnings} is the
     * strict reading above.
     */
    public BigDecimal sizeSqft(Cells c, String sheet, int rowNum, List<ImportErrorDTO> errors,
                               List<ImportErrorDTO> warnings) {
        AreaUnit unit = AreaUnit.parseOrNull(c.areaUnit());
        if (unit == null) {
            errors.add(new ImportErrorDTO(sheet, rowNum, AREA_UNIT,
                    "AreaUnit '" + c.areaUnit() + "' is not SQFT or SQM (blank is SQFT)"));
        }
        if (c.size().isEmpty()) return null;
        BigDecimal typed;
        try {
            typed = new BigDecimal(c.size().trim());
        } catch (NumberFormatException e) {
            errors.add(new ImportErrorDTO(sheet, rowNum, sizeHeader, "Size must be numeric"));
            return null;
        }
        if (warnings != null && typed.signum() > 0 && typed.stripTrailingZeros().scale() > 2) {
            BigDecimal rounded = typed.setScale(2, java.math.RoundingMode.HALF_UP);
            warnings.add(new ImportErrorDTO(sheet, rowNum, sizeHeader, "Size " + c.size().trim()
                    + " has more than two decimals; it is imported as " + rounded.toPlainString()));
            typed = rounded;
        }
        String problem = UnitRules.sizeProblem(typed);
        if (problem == null && unit != null) problem = UnitRules.sizeProblem(unit.toSqft(typed));
        if (problem != null) {
            errors.add(new ImportErrorDTO(sheet, rowNum, sizeHeader, problem));
            return null;
        }
        return unit == null ? null : unit.toSqft(typed);
    }

    /** The row's area unit; blank or unreadable is SQFT (validation has refused the latter). */
    public static AreaUnit areaUnit(Cells c) {
        AreaUnit u = AreaUnit.parseOrNull(c.areaUnit());
        return u == null ? AreaUnit.SQFT : u;
    }
}
