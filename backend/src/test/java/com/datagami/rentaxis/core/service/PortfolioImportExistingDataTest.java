package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.apache.poi.ss.usermodel.Workbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.addChequeRow;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.addChequesSheet;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.buildLegacyWorkbook;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.setCell;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.writeRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.lenient;

/**
 * 7 Dec 2026 meeting: a live cut-off import into an organisation that already holds
 * some of what the workbook names. An existing property, unit or renter is used rather
 * than refused or duplicated; a contract that clashes with a lease already on the unit
 * is refused with its dates; the same contract uploaded again is not imported twice.
 * Also the area unit (changeset 209) and the Cheques-sheet messages.
 */
@ExtendWith(MockitoExtension.class)
class PortfolioImportExistingDataTest {

    @Mock ImportJobRepository importJobRepository;
    @Mock PropertyRepository propertyRepository;
    @Mock RenterRepository renterRepository;
    @Mock UnitRepository unitRepository;
    @Mock LeaseRepository leaseRepository;
    @Mock PortfolioImportPersistService persistService;
    @Mock com.datagami.rentaxis.core.service.cutover.ContractImportValidator contractValidator;
    @Mock com.datagami.rentaxis.core.service.cutover.ContractImportPersistService contractPersistService;

    PortfolioImportService service;
    UUID tenantId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new PortfolioImportService(importJobRepository, propertyRepository, renterRepository,
                unitRepository, leaseRepository, persistService, contractValidator, contractPersistService);
        TenantContextHolder.setTenantId(tenantId);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // ---- fixtures ----

    private Property existingProperty(String name) {
        Property p = new Property();
        p.setId(UUID.randomUUID());
        p.setNameEn(name);
        p.setTenantId(tenantId);
        lenient().when(propertyRepository.findByTenantIdAndNameEnLowerIn(any(), anyCollection()))
                .thenReturn(List.of(p));
        return p;
    }

    private Unit existingUnit(Property p, String building, String number) {
        Unit u = new Unit();
        u.setId(UUID.randomUUID());
        u.setProperty(p);
        if (building != null) {
            Building b = new Building();
            b.setId(UUID.randomUUID());
            b.setNameEn(building);
            u.setBuilding(b);
        }
        u.setUnitNumber(number);
        u.setTenantId(tenantId);
        lenient().when(unitRepository.findWithPlaceByTenantIdAndPropertyIdIn(any(), anyCollection()))
                .thenReturn(List.of(u));
        return u;
    }

    private Renter renter(String name, String email) {
        Renter r = new Renter();
        r.setId(UUID.randomUUID());
        r.setNameEn(name);
        r.setEmail(email);
        r.setTenantId(tenantId);
        return r;
    }

    private Lease existingLease(Unit u, Renter r, String start, String end, LeaseStatus status) {
        Lease l = new Lease();
        l.setId(UUID.randomUUID());
        l.setUnit(u);
        l.setRenter(r);
        l.setStartDate(LocalDate.parse(start));
        l.setEndDate(LocalDate.parse(end));
        l.setStatus(status);
        lenient().when(leaseRepository.findWithRenterByTenantIdAndUnitIdInAndStatusIn(any(), anyCollection(), anyCollection()))
                .thenReturn(List.of(l));
        return l;
    }

    // ---- 15 Dec 2026: what is reused is a WARNING, never an ERROR ----

    @Test
    void reuseWarningsAreWarnings_andNeverBlockApprove() {
        Property p = existingProperty("Marina Heights");
        existingUnit(p, "Tower A", "101");
        lenient().when(renterRepository.findByTenantIdAndEmailNormalisedIn(any(), anyCollection()))
                .thenReturn(List.of(renter("Test Tenant", "ahmed@email.com")));

        PortfolioImportService.ValidationOutcome out = service.validateAll(buildLegacyWorkbook());

        assertThat(out.errors()).isEmpty();
        assertThat(out.warnings()).extracting(ImportErrorDTO::getMessage).contains(
                "Property 'Marina Heights' already exists, so it is used, not created again."
                        + " Its details are not changed; the sheet's units are added to it.",
                "Unit 101 already exists, so it is used, not created again."
                        + " Its details (type, size, rent, DEWA number) are not changed.");
        assertThat(out.warnings()).anySatisfy(w -> assertThat(w.getMessage())
                .contains("belongs to the existing tenant 'Test Tenant', so that tenant is used, not created again"));
        assertThat(out.warnings()).hasSizeGreaterThanOrEqualTo(3)
                .allSatisfy(w -> assertThat(w.getSeverity()).isEqualTo(ImportErrorDTO.Severity.WARNING));

        com.datagami.rentaxis.core.service.importpreview.ImportPlan.Preview plan =
                new com.datagami.rentaxis.core.service.importpreview.ImportPlan().finish(out.errors(), out.warnings());
        assertThat(plan.canApprove()).isTrue();
        assertThat(plan.warnings()).allSatisfy(w -> assertThat(w.getSeverity()).isEqualTo(ImportErrorDTO.Severity.WARNING));
    }

    @Test
    void aWarningBuiltAsAnErrorIsStampedWhereverAWarningListIsKept() {
        ImportErrorDTO w = new ImportErrorDTO("Properties", 2, "PropertyName", "four-argument, so ERROR");
        assertThat(w.getSeverity()).isEqualTo(ImportErrorDTO.Severity.ERROR);
        com.datagami.rentaxis.api.dto.PortfolioImportJobDetailsDTO details =
                new com.datagami.rentaxis.api.dto.PortfolioImportJobDetailsDTO();
        details.setWarnings(new java.util.ArrayList<>(List.of(w)));
        assertThat(details.getWarnings().get(0).getSeverity()).isEqualTo(ImportErrorDTO.Severity.WARNING);

        ImportErrorDTO w2 = new ImportErrorDTO("Units", 3, "UnitNumber", "also ERROR");
        com.datagami.rentaxis.core.service.importpreview.ImportPlan.Preview plan =
                new com.datagami.rentaxis.core.service.importpreview.ImportPlan().finish(List.of(), List.of(w2));
        assertThat(plan.canApprove()).isTrue();
        assertThat(plan.warnings().get(0).getSeverity()).isEqualTo(ImportErrorDTO.Severity.WARNING);
    }

    // ---- 15 Dec 2026: an existing property left off the Properties sheet ----

    private static Workbook withoutPropertiesRow() {
        Workbook wb = buildLegacyWorkbook();
        wb.getSheet("Properties").removeRow(wb.getSheet("Properties").getRow(1));
        return wb;
    }

    @Test
    void anExistingPropertyOnlyTheUnitsAndContractsRowsName_isUsedWithOneWarning() {
        existingProperty("Marina Heights");

        PortfolioImportService.ValidationOutcome out = service.validateAll(withoutPropertiesRow());

        assertThat(out.errors()).isEmpty();
        assertThat(out.warnings()).filteredOn(w -> "PropertyName".equals(w.getField()))
                .singleElement().satisfies(w -> {
                    assertThat(w.getSheet()).isEqualTo("Units");
                    assertThat(w.getRow()).isEqualTo(2);
                    assertThat(w.getSeverity()).isEqualTo(ImportErrorDTO.Severity.WARNING);
                    assertThat(w.getMessage()).isEqualTo(
                            com.datagami.rentaxis.core.service.importpreview.ImportPlan.reusedProperty("Marina Heights"));
                });
        // Looked up in this organisation only.
        org.mockito.Mockito.verify(propertyRepository, org.mockito.Mockito.atLeastOnce())
                .findByTenantIdAndNameEnLowerIn(org.mockito.ArgumentMatchers.eq(tenantId),
                        org.mockito.ArgumentMatchers.argThat(c -> c.contains("marina heights")));
    }

    @Test
    void aPropertyOnNeitherTheSheetNorTheOrganisation_isRefusedSayingWhatToDo() {
        List<ImportErrorDTO> errors = service.validateAll(withoutPropertiesRow()).errors();
        String msg = "Property 'Marina Heights' is not on the Properties sheet and does not exist yet."
                + " Add it to the Properties sheet.";
        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Units");
            assertThat(e.getMessage()).isEqualTo(msg);
        });
        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getMessage()).isEqualTo(msg);
        });
    }

    @Test
    void aNameTwoExistingPropertiesShare_isRefusedOffTheSheetToo() {
        Property a = existingProperty("Marina Heights");
        Property b = new Property();
        b.setId(UUID.randomUUID());
        b.setNameEn("marina heights");
        b.setTenantId(tenantId);
        lenient().when(propertyRepository.findByTenantIdAndNameEnLowerIn(any(), anyCollection())).thenReturn(List.of(a, b));
        assertThat(service.validateAll(withoutPropertiesRow()).errors())
                .anySatisfy(e -> assertThat(e.getMessage()).contains("2 properties of this organisation are named"));
    }

    @Test
    void aPropertiesRowOfOnlyNonBreakingSpacesIsSkipped_andTheUnitsUseTheExistingProperty() {
        existingProperty("Marina Heights");
        Workbook wb = buildLegacyWorkbook();
        writeRow(wb.getSheet("Properties"), 1, "\u00A0", "\u2007", "\u00A0 \u202F", "", "\uFEFF", "\u200B");
        setCell(wb, "Units", 1, "PropertyName", "\u00A0Marina Heights\u00A0");
        setCell(wb, "Leases", 1, "PropertyName", "Marina Heights\u00A0");

        PortfolioImportService.ValidationOutcome out = service.validateAll(wb);

        assertThat(out.errors()).isEmpty();
        assertThat(out.warnings()).filteredOn(w -> "PropertyName".equals(w.getField())).singleElement()
                .satisfies(w -> assertThat(w.getMessage()).isEqualTo(
                        com.datagami.rentaxis.core.service.importpreview.ImportPlan.reusedProperty("Marina Heights")));
        assertThat(SheetCells.clean("\u00A0 Tower A\u00A0\u202F")).isEqualTo("Tower A");
        assertThat(SheetCells.clean("Tower\u00A0A")).as("inner spaces are kept").isEqualTo("Tower\u00A0A");
        assertThat(SheetCells.isRowEmpty(wb.getSheet("Properties").getRow(1))).isTrue();
    }

    @Test
    void aBlankPropertiesRowIsSkipped_butARowWithCellsAndNoNameIsStillAnError() {
        existingProperty("Marina Heights");
        Workbook blank = buildLegacyWorkbook();
        writeRow(blank.getSheet("Properties"), 1, "", "", "", "", "", "");
        assertThat(service.validateAll(blank).errors()).isEmpty();

        Workbook named = buildLegacyWorkbook();
        writeRow(named.getSheet("Properties"), 1, "", "", "DUBAI", "", "RESIDENTIAL", "");
        assertThat(service.validateAll(named).errors()).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Properties");
            assertThat(e.getMessage()).isEqualTo("Property name is required");
        });
    }

    // ---- 1. existing property ----

    @Test
    void anExistingPropertyIsUsedWithAWarning_notRefused() {
        existingProperty("Marina Heights");

        PortfolioImportService.ValidationOutcome out = service.validateAll(buildLegacyWorkbook());

        assertThat(out.errors()).isEmpty();
        assertThat(out.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Properties");
            assertThat(w.getRow()).isEqualTo(2);
            assertThat(w.getMessage()).contains("Property 'Marina Heights' already exists")
                    .contains("not changed");
        });
    }

    @Test
    void anExistingPropertyMatchesWhateverTheCase() {
        existingProperty("MARINA HEIGHTS");
        assertThat(service.validateAll(buildLegacyWorkbook()).warnings())
                .anySatisfy(w -> assertThat(w.getMessage()).contains("Property '").contains("already exists"));
    }

    @Test
    void twoExistingPropertiesOfThatNameIsARefusal() {
        Property a = new Property();
        a.setId(UUID.randomUUID());
        a.setNameEn("Marina Heights");
        Property b = new Property();
        b.setId(UUID.randomUUID());
        b.setNameEn("marina heights");
        lenient().when(propertyRepository.findByTenantIdAndNameEnLowerIn(any(), anyCollection())).thenReturn(List.of(a, b));

        assertThat(service.validateAll(buildLegacyWorkbook()).errors()).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Properties");
            assertThat(e.getMessage()).contains("2 properties");
        });
    }

    @Test
    void anExistingPropertysEmirateAndTypeAreNotRequiredOnTheSheet() {
        existingProperty("Marina Heights");
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Properties", 1, "Emirate", "");
        setCell(wb, "Properties", 1, "Type", "");

        assertThat(service.validateAll(wb).errors()).isEmpty();
    }

    // ---- 2. existing unit ----

    @Test
    void anExistingUnitIsUsedWithAWarning_notDuplicated() {
        Property p = existingProperty("Marina Heights");
        existingUnit(p, "tower a", "101");

        PortfolioImportService.ValidationOutcome out = service.validateAll(buildLegacyWorkbook());

        assertThat(out.errors()).isEmpty();
        assertThat(out.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Units");
            assertThat(w.getRow()).isEqualTo(2);
            assertThat(w.getMessage()).contains("Unit 101 already exists").contains("not changed");
        });
    }

    @Test
    void anExistingUnitsOwnDewaNumberIsNotAClashWithItself() {
        Property p = existingProperty("Marina Heights");
        Unit u = existingUnit(p, "Tower A", "101");
        u.setDewaPremiseNumber("123456789");
        lenient().when(unitRepository.findByTenantIdAndDewaPremiseNumberIn(any(), anyCollection())).thenReturn(List.of(u));
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Units", 1, "DewaPremiseNo", "123456789");

        assertThat(service.validateAll(wb).errors()).isEmpty();
    }

    @Test
    void aUnitInAnotherBuildingOfTheExistingPropertyIsNew() {
        Property p = existingProperty("Marina Heights");
        existingUnit(p, "Tower B", "101");

        assertThat(service.validateAll(buildLegacyWorkbook()).warnings())
                .noneSatisfy(w -> assertThat(w.getMessage()).startsWith("Unit ").contains("already exists"));
    }

    // PR #524 review: a reused unit marked anything but VACANT, with no open contract, is warned about.

    @Test
    void aReusedOccupiedUnitWithNoOpenContractIsWarnedAbout_notRefused() {
        for (com.datagami.rentaxis.domain.entity.enums.UnitStatus status
                : List.of(com.datagami.rentaxis.domain.entity.enums.UnitStatus.OCCUPIED,
                          com.datagami.rentaxis.domain.entity.enums.UnitStatus.MAINTENANCE)) {
            Property p = existingProperty("Marina Heights");
            Unit u = existingUnit(p, "Tower A", "101");
            u.setStatus(status);
            lenient().when(leaseRepository.findWithRenterByTenantIdAndUnitIdInAndStatusIn(any(), anyCollection(), anyCollection()))
                    .thenReturn(List.of());

            PortfolioImportService.ValidationOutcome out = service.validateAll(buildLegacyWorkbook());

            assertThat(out.errors()).as(status.name()).isEmpty();
            assertThat(out.warnings()).as(status.name()).anySatisfy(w -> {
                assertThat(w.getSheet()).isEqualTo("Units");
                assertThat(w.getRow()).isEqualTo(2);
                assertThat(w.getMessage()).isEqualTo("Existing unit 101 of 'Marina Heights' is marked " + status
                        + " but has no open contract. It is used as it is; check its status");
            });
        }
    }

    @Test
    void aReusedOccupiedUnitWithAnOpenContract_orAVacantOne_isNotWarnedAboutItsStatus() {
        Property p = existingProperty("Marina Heights");
        Unit u = existingUnit(p, "Tower A", "101");
        u.setStatus(com.datagami.rentaxis.domain.entity.enums.UnitStatus.OCCUPIED);
        existingLease(u, renter("Ahmed Ali", "ahmed@email.com"), "2025-01-01", "2025-12-31", LeaseStatus.ACTIVE);
        assertThat(service.validateAll(buildLegacyWorkbook()).warnings())
                .noneSatisfy(w -> assertThat(w.getMessage()).contains("is marked"));

        u.setStatus(com.datagami.rentaxis.domain.entity.enums.UnitStatus.VACANT);
        lenient().when(leaseRepository.findWithRenterByTenantIdAndUnitIdInAndStatusIn(any(), anyCollection(), anyCollection()))
                .thenReturn(List.of());
        assertThat(service.validateAll(buildLegacyWorkbook()).warnings())
                .noneSatisfy(w -> assertThat(w.getMessage()).contains("is marked"));
    }

    // PR #524 review: an unpadded date that could be month-first is read day-first, with a row warning.

    @Test
    void anAmbiguousUnpaddedDateIsAWarningOnItsRow_notAnError() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "StartDate", "1/2/2026");
        setCell(wb, "Leases", 1, "EndDate", "31/1/2027");

        PortfolioImportService.ValidationOutcome out = service.validateAll(wb);

        assertThat(out.errors()).isEmpty();
        assertThat(out.warnings()).filteredOn(w -> w.getMessage().contains("day/month")).singleElement().satisfies(w -> {
            assertThat(w.getSheet()).isEqualTo("Leases");
            assertThat(w.getRow()).isEqualTo(2);
            assertThat(w.getField()).isEqualTo("StartDate");
            assertThat(w.getMessage()).isEqualTo("StartDate: 1/2/2026 read as 1 February 2026 (day/month)."
                    + " Check it is not a US-style month/day date.");
        });
    }

    @Test
    void anUnpaddedTwoDigitYearIsRefused_withHelpThatSaysSo() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "StartDate", "1/1/26");
        assertThat(service.validateAll(wb).errors()).anySatisfy(e -> {
            assertThat(e.getField()).isEqualTo("StartDate");
            assertThat(e.getMessage()).contains("DD/MM/YY (a two-digit year is always 20YY");
        });
    }

    // ---- 3. existing renter ----

    @Test
    void anExistingRenterIsUsedWithAWarning_notRefused() {
        lenient().when(renterRepository.findByTenantIdAndEmailNormalisedIn(any(), anyCollection()))
                .thenReturn(List.of(renter("ahmed  ali", " Ahmed@Email.com")));

        PortfolioImportService.ValidationOutcome out = service.validateAll(buildLegacyWorkbook());

        assertThat(out.errors()).isEmpty();
        assertThat(out.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Renters");
            assertThat(w.getRow()).isEqualTo(2);
            assertThat(w.getMessage()).contains("Tenant '").contains("already exists with this email");
        });
        assertThat(out.warnings()).noneSatisfy(w -> assertThat(w.getMessage()).contains("names '"));
    }

    @Test
    void anExistingRenterUnderAnotherNameIsUsed_andTheNameIsWarnedAbout() {
        lenient().when(renterRepository.findByTenantIdAndEmailNormalisedIn(any(), anyCollection()))
                .thenReturn(List.of(renter("Sara Khan", "ahmed@email.com")));

        PortfolioImportService.ValidationOutcome out = service.validateAll(buildLegacyWorkbook());

        assertThat(out.errors()).isEmpty();
        assertThat(out.warnings()).anySatisfy(w -> assertThat(w.getMessage())
                .contains("Sara Khan").contains("Ahmed Ali").contains("not changed"));
    }

    @Test
    void anEmailTwoExistingRentersShareIsARefusal() {
        lenient().when(renterRepository.findByTenantIdAndEmailNormalisedIn(any(), anyCollection()))
                .thenReturn(List.of(renter("Ahmed Ali", "ahmed@email.com"), renter("Ahmed Ali Jr", "AHMED@email.com")));

        assertThat(service.validateAll(buildLegacyWorkbook()).errors()).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Renters");
            assertThat(e.getField()).isEqualTo("Email");
            assertThat(e.getMessage()).contains("2 tenants");
        });
    }

    // ---- 4. duplicate contract ----

    @Test
    void aContractOverlappingALeaseAlreadyOnTheUnitIsRefusedWithItsDates() {
        Property p = existingProperty("Marina Heights");
        Unit u = existingUnit(p, "Tower A", "101");
        existingLease(u, renter("Sara Khan", "sara@email.com"), "2025-06-01", "2026-05-31", LeaseStatus.ACTIVE);

        List<ImportErrorDTO> errors = service.validateAll(buildLegacyWorkbook()).errors();

        assertThat(errors).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getRow()).isEqualTo(2);
            assertThat(e.getField()).isEqualTo("UnitNumber");
            assertThat(e.getMessage()).startsWith(
                    "Unit 101 in Marina Heights already has a contract from 01/06/2025 to 31/05/2026");
        });
    }

    @Test
    void aLeaseThatEndedBeforeTheRowStartsIsNoClash() {
        Property p = existingProperty("Marina Heights");
        Unit u = existingUnit(p, "Tower A", "101");
        existingLease(u, renter("Sara Khan", "sara@email.com"), "2025-01-01", "2025-12-31", LeaseStatus.ACTIVE);

        assertThat(service.validateAll(buildLegacyWorkbook()).errors()).isEmpty();
    }

    @Test
    void theSameContractUploadedAgainIsNotImportedTwice_andSaysWhy() {
        Property p = existingProperty("Marina Heights");
        Unit u = existingUnit(p, "Tower A", "101");
        Renter ahmed = renter("Ahmed Ali", "ahmed@email.com");
        lenient().when(renterRepository.findByTenantIdAndEmailNormalisedIn(any(), anyCollection())).thenReturn(List.of(ahmed));
        existingLease(u, ahmed, "2026-01-01", "2026-12-31", LeaseStatus.DRAFT);

        PortfolioImportService.ValidationOutcome out = service.validateAll(buildLegacyWorkbook());

        assertThat(out.errors()).isEmpty();
        assertThat(out.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Leases");
            assertThat(w.getRow()).isEqualTo(2);
            assertThat(w.getMessage())
                    .startsWith("Unit 101 in Marina Heights already has a contract from 01/01/2026 to 31/12/2026")
                    .contains("not imported again");
        });
    }

    @Test
    void twoRowsLettingOneUnitForOverlappingTermsAreRefused() {
        Workbook wb = buildLegacyWorkbook();
        writeRow(wb.getSheet("Renters"), 2, "Sara Khan", "", "sara@email.com", "+971509876543");
        writeRow(wb.getSheet("Leases"), 2, "Marina Heights", "Tower A", "101", "sara@email.com",
                "2026-06-01", "2027-05-31", "60000", "5000", "12", "CHEQUE", "EJ-2026-002");

        assertThat(service.validateAll(wb).errors()).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getRow()).isEqualTo(3);
            assertThat(e.getMessage()).contains("Unit 101 in Marina Heights is let from 01/01/2026 to 31/12/2026")
                    .contains("row 2");
        });
    }

    // ---- 5. area unit ----

    @Test
    void theNewSizeAndAreaUnitColumnsAreRead() {
        Workbook wb = buildLegacyWorkbook();
        writeRow(wb.getSheet("Units"), 0, "PropertyName", "BuildingName", "UnitNumber", "UnitType", "Size",
                "AreaUnit", "ExpectedRent", "DewaPremiseNo");
        writeRow(wb.getSheet("Units"), 1, "Marina Heights", "Tower A", "101", "BHK1", "79", "SQM", "60000", "");
        assertThat(service.validateAll(wb).errors()).isEmpty();

        writeRow(wb.getSheet("Units"), 1, "Marina Heights", "Tower A", "101", "BHK1", "79", "acres", "x", "");
        assertThat(service.validateAll(wb).errors())
                .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                .contains(org.assertj.core.groups.Tuple.tuple("AreaUnit", "AreaUnit 'acres' is not SQFT or SQM (blank is SQFT)"),
                        org.assertj.core.groups.Tuple.tuple("ExpectedRent", "Expected rent must be numeric"));
    }

    @Test
    void theOldSizeSqftHeaderStillWorks() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Units", 1, "SizeSqft", "big");
        assertThat(service.validateAll(wb).errors())
                .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                .contains(org.assertj.core.groups.Tuple.tuple("SizeSqft", "Size must be numeric"));
    }

    /** Both templates: Size and AreaUnit headers, a SQFT / SQM dropdown, DD/MM/YYYY sample dates in v1. */
    @Test
    void theTemplatesCarryTheAreaUnitColumnWithADropdown() throws Exception {
        PortfolioTemplateService templates = new PortfolioTemplateService();
        for (byte[] bytes : List.of(templates.generateTemplate(), templates.generateCutOverTemplate())) {
            try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb =
                         new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes))) {
                org.apache.poi.xssf.usermodel.XSSFSheet units = wb.getSheet("Units");
                assertThat(SheetCells.getCellString(units.getRow(0), 4)).isEqualTo("Size");
                assertThat(SheetCells.getCellString(units.getRow(0), 5)).isEqualTo("AreaUnit");
                assertThat(units.getDataValidations()).anySatisfy(v -> {
                    assertThat(v.getRegions().getCellRangeAddress(0).getFirstColumn()).isEqualTo(5);
                    assertThat(v.getValidationConstraint().getExplicitListValues()).containsExactly("SQFT", "SQM");
                });
            }
        }
        try (Workbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(
                new java.io.ByteArrayInputStream(templates.generateTemplate()))) {
            assertThat(SheetCells.cell(wb.getSheet("Tenancy Contracts").getRow(1),
                    new SheetCells.HeaderIndex(wb.getSheet("Tenancy Contracts")), "StartDate")).isEqualTo("01/01/2026");
        }
    }

    // ---- 7. Cheques-sheet messages ----

    /**
     * Client report, 15 Dec 2026: Cheques rows that pay the rent and the deposit, with
     * DepositPaymentMethod blank, are taken as the deposit paid by cheque — said, not
     * refused. (Before, the 7 Dec message told them to move the deposit out of Cheques.)
     */
    @Test
    void aChequesTotalOverByTheDeposit_withNoDepositMethod_isTheDepositPaidByCheque() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        for (int i = 1; i <= 4; i++) {
            addChequeRow(wb, i, "Marina Heights", "101", "ahmed@email.com",
                    String.valueOf(i), "2026-0" + (i * 2) + "-01", "", "C-" + i, "ENBD", "15000", "CHEQUE");
        }
        addChequeRow(wb, 5, "Marina Heights", "101", "ahmed@email.com",
                "5", "2026-01-01", "", "C-5", "ENBD", "5000", "CHEQUE");

        var result = service.validateAll(wb);

        assertThat(result.errors()).noneSatisfy(e -> assertThat(e.getField()).isEqualTo("Cheques"));
        assertThat(result.warnings()).anySatisfy(w -> {
            assertThat(w.getSheet()).isEqualTo("Leases");
            assertThat(w.getRow()).isEqualTo(2);
            assertThat(w.getField()).isEqualTo("Cheques");
            assertThat(w.getMessage()).isEqualTo("The Cheques rows for unit 101 / ahmed@email.com (Leases row 2) add up"
                    + " to 65,000.00, which is rent + security deposit: they are taken to pay those charges too, so no"
                    + " separate row is added for them. DepositPaymentMethod was blank, so the security deposit is taken"
                    + " as paid by cheque.");
        });
    }

    /** The same rows when the row says the deposit is paid in cash: imported as given, and the warning says why. */
    @Test
    void aChequesTotalOverByACashDeposit_saysTheDepositMethodDisagrees() {
        Workbook wb = buildLegacyWorkbook();
        setCell(wb, "Leases", 1, "DepositPaymentMethod", "CASH");
        addChequesSheet(wb);
        for (int i = 1; i <= 4; i++) {
            addChequeRow(wb, i, "Marina Heights", "101", "ahmed@email.com",
                    String.valueOf(i), "2026-0" + (i * 2) + "-01", "", "C-" + i, "ENBD", "15000", "CHEQUE");
        }
        addChequeRow(wb, 5, "Marina Heights", "101", "ahmed@email.com",
                "5", "2026-01-01", "", "C-5", "ENBD", "5000", "CHEQUE");

        assertThat(service.validateAll(wb).warnings()).anySatisfy(e -> {
            assertThat(e.getSheet()).isEqualTo("Leases");
            assertThat(e.getRow()).isEqualTo(2);
            assertThat(e.getField()).isEqualTo("Cheques");
            assertThat(e.getMessage())
                    .contains("unit 101 / ahmed@email.com (Leases row 2)")
                    .contains("rent total 60,000.00")
                    .contains("add up to 65,000.00")
                    .contains("difference 5,000.00 over")
                    .contains("The difference is the security deposit, and DepositPaymentMethod says it is paid"
                            + " another way");
        });
    }

    @Test
    void aChequesTotalOffByAnythingElseHasNoDepositHint() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "", "C-1", "ENBD", "59000", "CHEQUE");

        assertThat(service.validateAll(wb).warnings()).anySatisfy(e -> assertThat(e.getMessage())
                .contains("difference 1,000.00 short").doesNotContain("security deposit"));
    }

    @Test
    void aDuplicateInstallmentNamesTheLeaseAndTheRows() {
        Workbook wb = buildLegacyWorkbook();
        addChequesSheet(wb);
        addChequeRow(wb, 1, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-01-01", "", "C-1", "ENBD", "30000", "CHEQUE");
        addChequeRow(wb, 2, "Marina Heights", "101", "ahmed@email.com",
                "1", "2026-07-01", "", "C-2", "ENBD", "30000", "CHEQUE");

        assertThat(service.validateAll(wb).errors()).anySatisfy(e -> {
            assertThat(e.getRow()).isEqualTo(3);
            assertThat(e.getField()).isEqualTo("InstallmentNo");
            assertThat(e.getMessage()).isEqualTo("Duplicate InstallmentNo 1 for the lease of unit 101 / ahmed@email.com"
                    + " (Leases row 2): already used on Cheques row 2");
        });
    }

    // ---- Changeset 227: an archived property or building is refused, never reused or duplicated ----

    @Test
    void anArchivedPropertyIsAnErrorOnEveryRowNamingIt_notAReuse() {
        Property p = existingProperty("Marina Heights");
        p.setArchivedAt(java.time.Instant.now());
        existingUnit(p, "Tower A", "101");

        PortfolioImportService.ValidationOutcome out = service.validateAll(buildLegacyWorkbook());

        String why = "Property 'Marina Heights' is archived. Unarchive it first, or use another name.";
        assertThat(out.errors()).filteredOn(e -> why.equals(e.getMessage()))
                .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getRow)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("Properties", 2),
                        org.assertj.core.groups.Tuple.tuple("Units", 2),
                        org.assertj.core.groups.Tuple.tuple("Leases", 2));
        assertThat(out.warnings()).extracting(ImportErrorDTO::getMessage)
                .noneMatch(m -> m.startsWith("Property 'Marina Heights' already exists"));
    }

    @Test
    void anArchivedBuildingIsAnErrorOnItsUnitAndContractRows() {
        Property p = existingProperty("Marina Heights");
        Unit u = existingUnit(p, "Tower A", "101");
        u.getBuilding().setArchivedAt(java.time.Instant.now());

        PortfolioImportService.ValidationOutcome out = service.validateAll(buildLegacyWorkbook());

        String why = "Building 'Tower A' of 'Marina Heights' is archived. Unarchive it first, or use another name.";
        assertThat(out.errors()).filteredOn(e -> why.equals(e.getMessage()))
                .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("Units", "BuildingName"),
                        org.assertj.core.groups.Tuple.tuple("Leases", "BuildingName"));
        // The live property itself is still used.
        assertThat(out.errors()).extracting(ImportErrorDTO::getSheet).doesNotContain("Properties");
    }
}
