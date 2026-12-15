package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.enums.UnitType;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.addChequeRow;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.addChequesSheet;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.buildLegacyWorkbook;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.setCell;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 15 Dec 2026, prod: a Cheques cell holding a formula whose result was an Excel error
 * threw "Cannot get a NUMERIC value from a ERROR cell" out of the validator, and the
 * preview failed with nothing to show. An ERROR cell, or a formula whose cached result
 * is an error, is now a row error naming the sheet, the row and the column, on every
 * sheet. Also the unit-type spellings the import accepts.
 */
@ExtendWith(MockitoExtension.class)
class PortfolioImportErrorCellsTest {

    @Mock ImportJobRepository importJobRepository;
    @Mock PropertyRepository propertyRepository;
    @Mock RenterRepository renterRepository;
    @Mock UnitRepository unitRepository;
    @Mock LeaseRepository leaseRepository;
    @Mock PortfolioImportPersistService persistService;
    @Mock com.datagami.rentaxis.core.service.cutover.ContractImportValidator contractValidator;
    @Mock com.datagami.rentaxis.core.service.cutover.ContractImportPersistService contractPersistService;

    PortfolioImportService service;

    @BeforeEach
    void setUp() {
        service = new PortfolioImportService(importJobRepository, propertyRepository, renterRepository,
                unitRepository, leaseRepository, persistService, contractValidator, contractPersistService);
        TenantContextHolder.setTenantId(UUID.randomUUID());
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // ---- fixtures ----

    /** The column of {@code header} on the sheet's first row. */
    static int col(Sheet sheet, String header) {
        Row hdr = sheet.getRow(0);
        for (int c = 0; c < hdr.getLastCellNum(); c++) {
            Cell h = hdr.getCell(c);
            if (h != null && header.equalsIgnoreCase(h.getStringCellValue().trim())) return c;
        }
        throw new AssertionError("no header " + header + " on " + sheet.getSheetName());
    }

    /** A plain ERROR cell, as Excel saves a pasted #REF!. */
    static void errorCell(Workbook wb, String sheet, int rowIdx, String header, FormulaError error) {
        Sheet s = wb.getSheet(sheet);
        s.getRow(rowIdx).createCell(col(s, header)).setCellErrorValue(error.getCode());
    }

    /** A formula whose cached result is an Excel error, as Excel saves it. */
    static void formulaErrorCell(Workbook wb, String sheet, int rowIdx, String header, String formula) {
        Sheet s = wb.getSheet(sheet);
        Cell c = s.getRow(rowIdx).createCell(col(s, header));
        c.setCellFormula(formula);
        wb.getCreationHelper().createFormulaEvaluator().evaluateFormulaCell(c);
        assertThat(c.getCachedFormulaResultType()).isEqualTo(CellType.ERROR);
    }

    /** Through the bytes, as an upload arrives. */
    static Workbook roundTrip(Workbook wb) throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.write(out);
            return new XSSFWorkbook(new ByteArrayInputStream(out.toByteArray()));
        }
    }

    private static Workbook withCheque() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "2026-01-01", "C-1", "Emirates NBD", "60000", "CHEQUE");
        return wb;
    }

    private List<ImportErrorDTO> errors(Workbook wb) {
        return service.validateAll(wb).errors();
    }

    // ---- Excel error cells ----

    @Test
    void theProdCase_aChequeAmountFormulaShowingAnError_isARowError_notAnException() throws Exception {
        Workbook wb = withCheque();
        formulaErrorCell(wb, "Cheques", 1, "Amount", "1/0");
        Workbook uploaded = roundTrip(wb);

        assertThatCode(() -> errors(uploaded)).doesNotThrowAnyException();
        assertThat(errors(uploaded)).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Cheques");
            assertThat(e.getRow()).isEqualTo(2);
            assertThat(e.getField()).isEqualTo("Amount");
            assertThat(e.getSeverity()).isEqualTo(ImportErrorDTO.Severity.ERROR);
            assertThat(e.getMessage()).isEqualTo(
                    "Cheques row 2, Amount: the cell shows an Excel error (#DIV/0!). Fix the formula or type the value.");
        });
    }

    @Test
    void aChequeAmountErrorCell_isOneRowError_withoutASecondComplaintAboutTheSameCell() throws Exception {
        Workbook wb = withCheque();
        errorCell(wb, "Cheques", 1, "Amount", FormulaError.REF);

        List<ImportErrorDTO> errors = errors(roundTrip(wb));
        assertThat(errors).filteredOn(e -> "Cheques".equals(e.getSheet()) && Integer.valueOf(2).equals(e.getRow())
                        && "Amount".equalsIgnoreCase(e.getField()))
                .singleElement()
                .extracting(ImportErrorDTO::getMessage)
                .isEqualTo("Cheques row 2, Amount: the cell shows an Excel error (#REF!). Fix the formula or type the value.");
    }

    @Test
    void unitsErrorCells_plainAndFormula_areRowErrors() throws Exception {
        Workbook wb = buildLegacyWorkbook();
        errorCell(wb, "Units", 1, "ExpectedRent", FormulaError.VALUE);
        formulaErrorCell(wb, "Units", 1, "SizeSqft", "NA()");

        List<ImportErrorDTO> errors = errors(roundTrip(wb));
        assertThat(errors).extracting(ImportErrorDTO::getMessage).contains(
                "Units row 2, ExpectedRent: the cell shows an Excel error (#VALUE!). Fix the formula or type the value.",
                "Units row 2, SizeSqft: the cell shows an Excel error (#N/A). Fix the formula or type the value.");
    }

    @Test
    void tenancyContractsErrorCells_plainAndFormula_areRowErrors() throws Exception {
        Workbook wb = buildLegacyWorkbook();
        wb.setSheetName(wb.getSheetIndex("Leases"), "Tenancy Contracts");
        wb.setSheetName(wb.getSheetIndex("Renters"), "Tenants");
        errorCell(wb, "Tenancy Contracts", 1, "RentAmount", FormulaError.REF);
        formulaErrorCell(wb, "Tenancy Contracts", 1, "DepositAmount", "1/0");

        List<ImportErrorDTO> errors = errors(roundTrip(wb));
        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Tenancy Contracts");
            assertThat(e.getRow()).isEqualTo(2);
            assertThat(e.getField()).isEqualTo("RentAmount");
            assertThat(e.getMessage()).contains("(#REF!)");
        });
        assertThat(errors).extracting(ImportErrorDTO::getMessage).contains(
                "Tenancy Contracts row 2, DepositAmount: the cell shows an Excel error (#DIV/0!). Fix the formula or type the value.");
    }

    /** Review of #553: an error in a column no importer reads blocks nothing. */
    @Test
    void anErrorInAHelperColumnIsIgnored_butTheSameErrorInAmountIsARowError() throws Exception {
        Workbook wb = withCheque();
        Sheet cheques = wb.getSheet("Cheques");
        int helper = cheques.getRow(0).getLastCellNum();
        cheques.getRow(0).createCell(helper).setCellValue("Lookup");
        cheques.getRow(1).createCell(helper).setCellErrorValue(FormulaError.NA.getCode());
        Sheet units = wb.getSheet("Units");
        // Past column G: a headed Units sheet without a DewaPremiseNo header still reads
        // column G (index 6) as the DEWA number (UnitsSheetColumns.legacy), so a helper
        // column there is a read column, not an unused one.
        int unitsHelper = Math.max(units.getRow(0).getLastCellNum(), 7) + 1;
        units.getRow(0).createCell(unitsHelper).setCellValue("Check");
        formulaErrorCell(wb, "Units", 1, "Check", "NA()");
        // A row below the data whose only content is the helper column's #N/A (a formula
        // dragged down too far): the blank-row check looks at it, but does not record it.
        // The row has no tenant and no cheque, so it is skipped with a note (the vacant
        // row rule), not refused, and never as an Excel error.
        cheques.createRow(2).createCell(helper).setCellErrorValue(FormulaError.NA.getCode());

        PortfolioImportService.ValidationOutcome helperOnly = service.validateAll(roundTrip(wb));
        assertThat(helperOnly.errors()).isEmpty();
        assertThat(helperOnly.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Cheques");
            assertThat(w.getRow()).isEqualTo(3);
            assertThat(w.getMessage()).isEqualTo(PortfolioSheets.VACANT_CHEQUE);
        });

        errorCell(wb, "Cheques", 1, "Amount", FormulaError.NA);
        assertThat(errors(roundTrip(wb))).extracting(ImportErrorDTO::getMessage)
                .contains("Cheques row 2, Amount: the cell shows an Excel error (#N/A). Fix the formula or type the value.")
                .noneMatch(m -> m.contains(", Lookup:") || m.contains(", Check:"));
    }

    @Test
    void aWorkbookWithoutErrorCellsIsUntouched() {
        assertThat(errors(withCheque())).noneSatisfy(e -> assertThat(e.getMessage()).contains("Excel error"));
    }

    @Test
    void theReaderNeverThrows_andReadsOtherFormulaResultsAsBefore() throws Exception {
        Workbook wb = new XSSFWorkbook();
        Row r = wb.createSheet("S").createRow(0);
        r.createCell(0).setCellFormula("1/0");
        r.createCell(1).setCellFormula("TRUE()");
        r.createCell(2).setCellFormula("2*3");
        r.createCell(3).setCellFormula("\"Tower\"&\" A\"");
        r.createCell(4).setCellErrorValue(FormulaError.NA.getCode());
        wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
        Row back = roundTrip(wb).getSheet("S").getRow(0);

        assertThat(SheetCells.getCellString(back, 0)).isEmpty();
        assertThat(SheetCells.getCellString(back, 1)).isEqualTo("true");
        assertThat(SheetCells.getCellString(back, 2)).isEqualTo("6.0");
        assertThat(SheetCells.getCellString(back, 3)).isEqualTo("Tower A");
        assertThat(SheetCells.getCellString(back, 4)).isEmpty();
        assertThat(SheetCells.excelError(back.getCell(0))).isEqualTo("#DIV/0!");
        assertThat(SheetCells.excelError(back.getCell(4))).isEqualTo("#N/A");
        assertThat(SheetCells.excelError(back.getCell(2))).isNull();
    }

    // ---- a preview that throws anyway ----

    @Test
    void aPreviewThatThrowsIsFailedWithASentenceAndAReference_notSilently() throws Exception {
        com.datagami.rentaxis.core.service.importpreview.ImportPreviewService previews =
                org.mockito.Mockito.mock(com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.class);
        com.datagami.rentaxis.core.service.importpreview.WorkbookPlanner planner =
                org.mockito.Mockito.mock(com.datagami.rentaxis.core.service.importpreview.WorkbookPlanner.class);
        service.setPreviewServices(planner, previews);
        UUID previewId = UUID.randomUUID();
        UUID tenantId = UUID.randomUUID();
        com.datagami.rentaxis.domain.entity.ImportPreview staged = new com.datagami.rentaxis.domain.entity.ImportPreview();
        staged.setKind(com.datagami.rentaxis.domain.entity.ImportPreview.Kind.PORTFOLIO);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            buildLegacyWorkbook().write(out);
            staged.setFileBytes(out.toByteArray());
        }
        org.mockito.Mockito.when(previews.load(previewId, tenantId)).thenReturn(staged);
        org.mockito.Mockito.when(planner.planPortfolio(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenThrow(new IllegalStateException("internal detail nobody should see"));

        service.previewAsync(previewId, tenantId);

        org.mockito.ArgumentCaptor<ImportErrorDTO> reason = org.mockito.ArgumentCaptor.forClass(ImportErrorDTO.class);
        org.mockito.Mockito.verify(previews).failed(org.mockito.ArgumentMatchers.eq(previewId),
                org.mockito.ArgumentMatchers.eq(tenantId), reason.capture());
        assertThat(reason.getValue().getMessage()).startsWith("The preview could not be completed — reference ")
                .doesNotContain("internal detail");
        assertThat(reason.getValue().getCode()).isEqualTo("preview.failedRef");
        assertThat(reason.getValue().getArgs()).containsKey("reference");
    }

    // ---- unit types ----

    @ParameterizedTest
    @ValueSource(strings = {"1BHK", "1 BHK", "BHK1", "BHK-1", "bhk_1", "1BR", "1 BR", "1 Bedroom", "One Bedroom", "one-bedroom"})
    void oneBedroomSpellings(String typed) {
        assertThat(UnitType.parseOrNull(typed)).isEqualTo(UnitType.BHK1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2BHK", "2 bhk", "BHK2", "BHK-2", "2BR", "2 Bedroom", "Two Bedroom"})
    void twoBedroomSpellings(String typed) {
        assertThat(UnitType.parseOrNull(typed)).isEqualTo(UnitType.BHK2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"3BHK", "3 BHK", "BHK3", "BHK-3", "3br", "3 Bedroom", "THREE BEDROOM"})
    void threeBedroomSpellings(String typed) {
        assertThat(UnitType.parseOrNull(typed)).isEqualTo(UnitType.BHK3);
    }

    @Test
    void theOtherTypesAndTheirAliases() {
        assertThat(UnitType.parseOrNull("Studio")).isEqualTo(UnitType.STUDIO);
        assertThat(UnitType.parseOrNull("penthouse")).isEqualTo(UnitType.PENTHOUSE);
        assertThat(UnitType.parseOrNull("PH")).isEqualTo(UnitType.PENTHOUSE);
        assertThat(UnitType.parseOrNull("Retail")).isEqualTo(UnitType.RETAIL);
        assertThat(UnitType.parseOrNull("Shop")).isEqualTo(UnitType.RETAIL);
        assertThat(UnitType.parseOrNull("office")).isEqualTo(UnitType.OFFICE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"4BHK", "BHK4", "4 Bedroom", "Villa", "1BHKK", " "})
    void unknownTypesAreNotGuessed(String typed) {
        assertThat(UnitType.parseOrNull(typed)).isNull();
    }

    @Test
    void theValidatorTakes1BHK_andRefuses4BHKListingTheAcceptedSpellings() {
        Workbook ok = buildLegacyWorkbook();
        setCell(ok, "Units", 1, "UnitType", "1 BHK");
        assertThat(errors(ok)).noneSatisfy(e -> assertThat(e.getField()).isEqualTo("UnitType"));

        Workbook bad = buildLegacyWorkbook();
        setCell(bad, "Units", 1, "UnitType", "4BHK");
        assertThat(errors(bad)).anySatisfy(e -> {
            assertThat(e.getField()).isEqualTo("UnitType");
            assertThat(e.getMessage()).startsWith("Invalid unit type: 4BHK. Accepted: ")
                    .contains("1 Bedroom").contains("One Bedroom").contains("PH").contains("Shop");
        });
    }
}
