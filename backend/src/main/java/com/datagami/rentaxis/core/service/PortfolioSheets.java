package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

import java.util.List;

/**
 * Break-it R4 ops4 F1: the portfolio workbook's tenant and contract sheets.
 *
 * <p>The product calls them Tenants and Tenancy Contracts (the Import Portfolio
 * dialog says so, and so does the template); the importer was written when they
 * were Renters and Leases, and workbooks built from the old template still use
 * those names. Both are accepted — the product's name first.</p>
 */
public final class PortfolioSheets {

    public static final String TENANTS = "Tenants";
    public static final String TENANTS_OLD = "Renters";
    public static final String CONTRACTS = "Tenancy Contracts";
    public static final String CONTRACTS_OLD = "Leases";

    /**
     * Attached parking (changeset 175): the optional bays sheet, the same in the v1
     * and the cut-over workbook. A workbook without it imports as it always did.
     */
    public static final String PARKING = "Parking";
    public static final List<String> PARKING_HEADERS = List.of(
            "PropertyName", "BuildingName", "BayNumber", "Level", "Covered", "AttachedUnitNumber");

    private PortfolioSheets() {
    }

    /** The Tenants sheet, or the older Renters one; null when neither exists. */
    public static Sheet tenants(Workbook wb) {
        Sheet s = wb.getSheet(TENANTS);
        return s != null ? s : wb.getSheet(TENANTS_OLD);
    }

    /** The Tenancy Contracts sheet, or the older Leases one; null when neither exists. */
    public static Sheet contracts(Workbook wb) {
        Sheet s = wb.getSheet(CONTRACTS);
        return s != null ? s : wb.getSheet(CONTRACTS_OLD);
    }

    /**
     * 15 Dec 2026 (client): a Tenancy Contracts row naming a unit but no tenant (no
     * RenterEmail, no RenterName) and no terms (no StartDate, EndDate, RentAmount or
     * MonthlyRent) is a vacant unit listed for completeness. It is skipped with this
     * note, not refused: the client was deleting vacant units from the workbook to get
     * past "Renter email is required". A row with a tenant but no email, or with rent or
     * dates but no tenant, is still checked (and refused) as before.
     */
    public static final String VACANT_CONTRACT = "No tenant: the unit is imported as vacant";

    /** The same for a Cheques row: no tenant, no amount, no cheque and no dates. */
    public static final String VACANT_CHEQUE = "No tenant and no cheque on this row, so there is nothing to import";

    /** See {@link #VACANT_CONTRACT}. */
    public static boolean vacantContract(org.apache.poi.ss.usermodel.Row row, SheetCells.HeaderIndex hi) {
        return allBlank(row, hi, "RenterEmail", "RenterName", "StartDate", "EndDate", "RentAmount", "MonthlyRent");
    }

    /** See {@link #VACANT_CHEQUE}. */
    public static boolean vacantCheque(org.apache.poi.ss.usermodel.Row row, SheetCells.HeaderIndex hi) {
        return allBlank(row, hi, "RenterEmail", "Amount", "UniqueId", "DueDate", "ChequeOrPaymentDate", "Bank");
    }

    private static boolean allBlank(org.apache.poi.ss.usermodel.Row row, SheetCells.HeaderIndex hi, String... headers) {
        for (String h : headers) {
            if (!SheetCells.cell(row, hi, h).isEmpty()) return false;
        }
        return true;
    }

    /** The Parking sheet, or null when the workbook has none (it is optional). */
    public static Sheet parking(Workbook wb) {
        return wb.getSheet(PARKING);
    }

    /**
     * 15 Dec 2026: every property name the workbook mentions — the Properties sheet's
     * names and the PropertyName of every Units, Tenancy Contracts, Cheques and Parking
     * row. A property the organisation already has may be named only on the Units sheet
     * (a client blanked its Properties row so it would not be made twice), and it is
     * used, not refused. Looked up through {@code PortfolioExisting}, tenant-scoped.
     */
    public static java.util.Set<String> referencedPropertyNames(Workbook wb) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        Sheet props = wb.getSheet("Properties");
        if (props != null) {
            for (int i = 1; i <= props.getLastRowNum(); i++) {
                org.apache.poi.ss.usermodel.Row row = props.getRow(i);
                if (row == null || SheetCells.isRowEmpty(row)) continue;
                add(out, SheetCells.getCellString(row, 0));
            }
        }
        Sheet units = wb.getSheet("Units");
        if (units != null) {
            UnitsSheetColumns cols = UnitsSheetColumns.of(units);
            for (int i = 1; i <= units.getLastRowNum(); i++) {
                org.apache.poi.ss.usermodel.Row row = units.getRow(i);
                if (row == null || SheetCells.isRowEmpty(row)) continue;
                add(out, cols.read(row).property());
            }
        }
        for (Sheet sheet : new Sheet[]{contracts(wb), wb.getSheet("Cheques"), parking(wb)}) {
            if (sheet == null) continue;
            SheetCells.HeaderIndex hi = new SheetCells.HeaderIndex(sheet);
            if (!hi.has("PropertyName")) continue;
            for (int i = 1; i <= sheet.getLastRowNum(); i++) {
                org.apache.poi.ss.usermodel.Row row = sheet.getRow(i);
                if (row == null || SheetCells.isRowEmpty(row)) continue;
                add(out, SheetCells.cell(row, hi, "PropertyName"));
            }
        }
        return out;
    }

    private static void add(java.util.Set<String> out, String name) {
        if (name != null && !name.isBlank()) out.add(name.trim());
    }

    static String missing(String name, String oldName) {
        return "Sheet '" + name + "' is missing (the older name '" + oldName + "' is accepted too)";
    }

    /**
     * The validators label their rows with the old sheet names; a workbook that
     * uses the new ones is told about the sheet it has.
     */
    static void relabel(List<ImportErrorDTO> rows, Sheet tenants, Sheet contracts) {
        for (ImportErrorDTO e : rows) {
            if (tenants != null && TENANTS_OLD.equals(e.getSheet())) e.setSheet(tenants.getSheetName());
            else if (contracts != null && CONTRACTS_OLD.equals(e.getSheet())) e.setSheet(contracts.getSheetName());
        }
    }
}
