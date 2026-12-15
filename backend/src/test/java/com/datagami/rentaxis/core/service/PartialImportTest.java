package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.service.PartialImport.Ref;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.addChequeRow;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.addChequesSheet;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.writeRow;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Ruling 15 Dec 2026 (partial import): a row left out takes the rows that need it with
 * it, at every level, and says which row it needed.
 */
class PartialImportTest {

    /**
     * Two properties; three units, tenants and contracts; four cheques; one parking bay
     * attached to unit 101; and a vacant unit's contract row.
     */
    static Workbook portfolio() {
        Workbook wb = new XSSFWorkbook();
        Sheet props = wb.createSheet("Properties");
        writeRow(props, 0, "PropertyName", "PropertyNameAr", "Emirate", "Address", "Type", "MakaniNumber");
        writeRow(props, 1, "Tower A", "", "DUBAI", "Street 1", "RESIDENTIAL", "");
        writeRow(props, 2, "Tower B", "", "DUBAI", "Street 2", "RESIDENTIAL", "");

        Sheet units = wb.createSheet("Units");
        writeRow(units, 0, "PropertyName", "BuildingName", "UnitNumber", "UnitType", "SizeSqft", "ExpectedRent");
        writeRow(units, 1, "Tower A", "", "101", "1BHK", "850", "60000");
        writeRow(units, 2, "Tower A", "", "102", "1BHK", "850", "60000");
        writeRow(units, 3, "Tower B", "", "201", "STUDIO", "450", "40000");
        writeRow(units, 4, "Tower B", "", "202", "STUDIO", "450", "40000");

        Sheet tenants = wb.createSheet("Tenants");
        writeRow(tenants, 0, "Name", "NameAr", "Email", "Phone");
        writeRow(tenants, 1, "Test Tenant A", "", "a@example.com", "+971500000001");
        writeRow(tenants, 2, "Test Tenant B", "", "b@example.com", "+971500000002");
        writeRow(tenants, 3, "Test Tenant C", "", "c@example.com", "+971500000003");

        Sheet contracts = wb.createSheet("Tenancy Contracts");
        writeRow(contracts, 0, "PropertyName", "BuildingName", "UnitNumber", "RenterEmail", "StartDate", "EndDate",
                "RentAmount", "DepositAmount", "PaymentTerms", "PaymentMethod");
        writeRow(contracts, 1, "Tower A", "", "101", "a@example.com", "01/01/2026", "31/12/2026", "60000", "", "2", "CHEQUE");
        writeRow(contracts, 2, "Tower A", "", "102", "b@example.com", "01/01/2026", "31/12/2026", "60000", "", "1", "CHEQUE");
        writeRow(contracts, 3, "Tower B", "", "201", "c@example.com", "01/01/2026", "31/12/2026", "40000", "", "1", "CHEQUE");
        writeRow(contracts, 4, "Tower B", "", "202", "", "", "", "", "", "", "");   // vacant

        addChequesSheet(wb);
        addChequeRow(wb, 1, "Tower A", "101", "a@example.com", "1", "01/01/2026", "01/01/2026", "C-1", "Bank", "30000", "CHEQUE");
        addChequeRow(wb, 2, "Tower A", "101", "a@example.com", "2", "01/07/2026", "01/07/2026", "C-2", "Bank", "30000", "CHEQUE");
        addChequeRow(wb, 3, "Tower A", "102", "b@example.com", "1", "01/01/2026", "01/01/2026", "C-3", "Bank", "60000", "CHEQUE");
        addChequeRow(wb, 4, "Tower B", "201", "c@example.com", "1", "01/01/2026", "01/01/2026", "C-4", "Bank", "40000", "CHEQUE");

        Sheet parking = wb.createSheet("Parking");
        writeRow(parking, 0, PortfolioSheets.PARKING_HEADERS.toArray(String[]::new));
        writeRow(parking, 1, "Tower A", "", "B-1", "B1", "yes", "101");
        return wb;
    }

    private static Set<Ref> leaveOut(Workbook wb, Ref... roots) {
        Set<Ref> dropped = new LinkedHashSet<>(List.of(roots));
        PartialImport.spread(PartialImport.graph(wb), dropped, List.of(roots));
        return dropped;
    }

    private static Ref r(String sheet, int row) {
        return new Ref(sheet, row);
    }

    @Test
    void aPropertyTakesItsUnitsContractsChequesAndBays_andNothingOfTheOtherProperty() {
        assertThat(leaveOut(portfolio(), r("Properties", 2))).containsExactlyInAnyOrder(
                r("Properties", 2), r("Units", 2), r("Units", 3), r("Tenancy Contracts", 2), r("Tenancy Contracts", 3),
                r("Cheques", 2), r("Cheques", 3), r("Cheques", 4), r("Parking", 2));
    }

    @Test
    void aUnitTakesItsContractItsChequesAndItsBay() {
        assertThat(leaveOut(portfolio(), r("Units", 2))).containsExactlyInAnyOrder(
                r("Units", 2), r("Tenancy Contracts", 2), r("Cheques", 2), r("Cheques", 3), r("Parking", 2));
    }

    @Test
    void aTenantTakesTheirContractAndItsCheques() {
        assertThat(leaveOut(portfolio(), r("Tenants", 3))).containsExactlyInAnyOrder(
                r("Tenants", 3), r("Tenancy Contracts", 3), r("Cheques", 4));
    }

    @Test
    void aContractTakesItsCheques_andNotItsUnitOrTenant() {
        assertThat(leaveOut(portfolio(), r("Tenancy Contracts", 4))).containsExactlyInAnyOrder(
                r("Tenancy Contracts", 4), r("Cheques", 5));
    }

    @Test
    void aChequeTakesItsContract_andSoTheContractsOtherCheques() {
        Workbook wb = portfolio();
        Set<Ref> dropped = new LinkedHashSet<>(List.of(r("Cheques", 2)));
        List<ImportErrorDTO> why = PartialImport.spread(PartialImport.graph(wb), dropped, List.of(r("Cheques", 2)));

        assertThat(dropped).containsExactlyInAnyOrder(r("Cheques", 2), r("Tenancy Contracts", 2), r("Cheques", 3));
        assertThat(why).extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getRow, ImportErrorDTO::getMessage)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("Tenancy Contracts", 2, "Not added: its cheque on Cheques row 2"
                                + " is not added, and a contract is imported with all its cheques or not at all."),
                        org.assertj.core.groups.Tuple.tuple("Cheques", 3,
                                "Not added: its contract (Tenancy Contracts row 2) is not added."));
        assertThat(why).extracting(ImportErrorDTO::getCode)
                .containsExactly(PartialImport.NOT_ADDED_CHEQUE_CODE, PartialImport.NOT_ADDED_CODE);
        assertThat(why).allSatisfy(e -> assertThat(e.getArgs()).containsKeys("sheet", "row", "parentSheet", "parentRow"));
    }

    @Test
    void eachRowLeftOutForAnotherSaysWhichRowItNeeded() {
        Workbook wb = portfolio();
        Set<Ref> dropped = new LinkedHashSet<>(List.of(r("Units", 4)));
        List<ImportErrorDTO> why = PartialImport.spread(PartialImport.graph(wb), dropped, List.of(r("Units", 4)));
        assertThat(why).extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getRow, ImportErrorDTO::getMessage)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("Tenancy Contracts", 4,
                                "Not added: its unit (Units row 4) is not added."),
                        org.assertj.core.groups.Tuple.tuple("Cheques", 5,
                                "Not added: its contract (Tenancy Contracts row 4) is not added."));
        assertThat(why.get(0).getArgs()).containsEntry("parentSheet", "Units").containsEntry("parentRow", "4");
    }

    @Test
    void aVacantUnitsContractRowNeedsNothingAndIsNeededByNothing() {
        // Units row 5 is unit 202, whose contract row is vacant: nothing goes with it.
        assertThat(leaveOut(portfolio(), r("Units", 5))).containsExactly(r("Units", 5));
    }

    @Test
    void removedRowsAreGoneAndTheRestStay() {
        Workbook wb = portfolio();
        PartialImport.remove(wb, List.of(r("Units", 3), r("Units", 1)));   // a header row is never removed
        assertThat(wb.getSheet("Units").getRow(2)).isNull();
        assertThat(wb.getSheet("Units").getRow(0)).isNotNull();
        assertThat(wb.getSheet("Units").getRow(1)).isNotNull();
        assertThat(wb.getSheet("Units").getRow(3)).isNotNull();
    }

    @Test
    void theDownloadHoldsTheRowsNotAdded_theRowsTheyNeed_andWhy() throws Exception {
        Map<Ref, String> notAdded = new LinkedHashMap<>();
        notAdded.put(r("Tenancy Contracts", 3), "RentAmount: must be numeric");
        notAdded.put(r("Cheques", 4), "Not added: its contract (Tenancy Contracts row 3) is not added.");

        byte[] file = PartialImport.notAddedWorkbook(portfolio(), notAdded);
        try (Workbook out = new XSSFWorkbook(new ByteArrayInputStream(file))) {
            assertThat(rows(out.getSheet("Tenancy Contracts"))).containsExactly(
                    List.of("Tower A", "102", "b@example.com", "RentAmount: must be numeric"));
            assertThat(rows(out.getSheet("Cheques"))).containsExactly(
                    List.of("Tower A", "102", "b@example.com",
                            "Not added: its contract (Tenancy Contracts row 3) is not added."));
            // What the contract needs comes along, so the file uploads on its own.
            assertThat(rows(out.getSheet("Units"))).singleElement()
                    .satisfies(row -> assertThat(row.get(1)).isEqualTo("102"));
            assertThat(rows(out.getSheet("Tenants"))).singleElement()
                    .satisfies(row -> assertThat(row.get(0)).isEqualTo("b@example.com"));
            assertThat(rows(out.getSheet("Properties"))).singleElement()
                    .satisfies(row -> assertThat(row.get(0)).isEqualTo("Tower A"));
            assertThat(rows(out.getSheet("Parking"))).isEmpty();
            // The Reason column is past column G on every sheet (the Units DEWA position).
            Row unitsHeader = out.getSheet("Units").getRow(0);
            assertThat(SheetCells.getCellString(unitsHeader, 7)).isEqualTo(PartialImport.REASON_HEADER);
            assertThat(SheetCells.getCellString(unitsHeader, 6)).isEmpty();
            assertThat(UnitsSheetColumns.of(out.getSheet("Units")).dewa()).isEqualTo(6);
        }
    }

    /** #555 review, minor 7: the download in Arabic — the header, the kept-row note and the coded reasons. */
    @Test
    void theDownloadSpeaksArabicWhereItCan() throws Exception {
        Workbook wb = portfolio();
        List<ImportErrorDTO> why = PartialImport.spread(PartialImport.graph(wb),
                new LinkedHashSet<>(List.of(r("Units", 4))), List.of(r("Units", 4)));
        assertThat(PartialImport.reasonText(why.get(0), true))
                .isEqualTo("لم يُضف: يحتاج إلى السطر 4 من Units، وهذا السطر لم يُضف.");
        assertThat(PartialImport.reasonText(why.get(0), false)).isEqualTo(why.get(0).getMessage());
        ImportErrorDTO own = new ImportErrorDTO("Units", 4, "UnitType", "UnitType is not one of the unit types");
        assertThat(PartialImport.reasonText(own, true)).as("no Arabic for the validator's own sentence")
                .isEqualTo("UnitType is not one of the unit types");

        Map<Ref, String> notAdded = new LinkedHashMap<>();
        notAdded.put(r("Tenancy Contracts", 3), "RentAmount: must be numeric");
        byte[] file = PartialImport.notAddedWorkbook(portfolio(), notAdded, true);
        try (Workbook out = new XSSFWorkbook(new ByteArrayInputStream(file))) {
            Row header = out.getSheet("Units").getRow(0);
            assertThat(SheetCells.getCellString(header, 7)).isEqualTo("السبب");
            assertThat(SheetCells.getCellString(out.getSheet("Units").getRow(1), 7)).startsWith("استُورد أو كان موجودًا");
        }
    }

    /** Each data row: PropertyName, UnitNumber, RenterEmail / Email (where the sheet has them), Reason. */
    private static List<List<String>> rows(Sheet s) {
        SheetCells.HeaderIndex hi = new SheetCells.HeaderIndex(s);
        List<List<String>> out = new ArrayList<>();
        for (int i = 1; i <= s.getLastRowNum(); i++) {
            Row row = s.getRow(i);
            if (row == null) continue;
            List<String> cells = new ArrayList<>();
            for (String h : List.of("PropertyName", "UnitNumber", "RenterEmail", "Email", PartialImport.REASON_HEADER)) {
                if (hi.has(h)) cells.add(SheetCells.cell(row, hi, h));
            }
            out.add(cells);
        }
        return out;
    }
}
