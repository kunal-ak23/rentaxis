package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.api.dto.PortfolioImportJobDetailsDTO;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.GenerateChequesRequest;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.cheque.ChequeRowRules;
import com.datagami.rentaxis.core.service.cutover.ContractImportLeasePoster;
import com.datagami.rentaxis.core.service.cutover.ImportRowRefusedException;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeaseVat;
import com.datagami.rentaxis.core.util.DateMath;
import com.datagami.rentaxis.domain.entity.*;
import com.datagami.rentaxis.domain.entity.enums.*;
import com.datagami.rentaxis.domain.repository.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class PortfolioImportPersistService {

    private final PropertyRepository propertyRepository;
    private final BuildingRepository buildingRepository;
    private final UnitRepository unitRepository;
    private final RenterRepository renterRepository;
    private final LeaseRepository leaseRepository;
    private final ImportJobRepository importJobRepository;
    private final LeaseService leaseService;
    private final ChargeTypeService chargeTypeService;
    private final ChequeGenerationService chequeGenerationService;
    private final PropertyAccountService propertyAccountService;
    private final ContractImportLeasePoster leasePoster;

    private FacilityService facilityService;
    private ParkingSheetResolver parkingSheetResolver;

    private com.datagami.rentaxis.domain.repository.LeaseInteractionRepository leaseNotes;

    /** Setter-injected, as the Parking sheet's: the contract's staff note (Activity tab). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setLeaseNotes(com.datagami.rentaxis.domain.repository.LeaseInteractionRepository leaseNotes) {
        this.leaseNotes = leaseNotes;
    }

    /** Setter-injected: the hand-built instances in the unit tests need no new argument (and skip the Parking sheet). */
    @org.springframework.beans.factory.annotation.Autowired
    public void setParkingImport(FacilityService facilityService, ParkingSheetResolver parkingSheetResolver) {
        this.facilityService = facilityService;
        this.parkingSheetResolver = parkingSheetResolver;
    }

    /**
     * What the Parking sheet wrote; {@code present} is false when the workbook has no
     * such sheet. {@code createdIds} are the bays this workbook brought into existence,
     * which a cut-over batch records so a discard can delete them again.
     */
    public record ParkingImportCounts(boolean present, int created, int updated, List<UUID> createdIds) {
        public static final ParkingImportCounts NONE = new ParkingImportCounts(false, 0, 0, List.of());

        /** Onto the job's details wrapper — only when the sheet was there, so older payloads stay byte-identical. */
        public void writeTo(PortfolioImportJobDetailsDTO details) {
            if (!present) return;
            details.setParkingBaysCreated(created);
            details.setParkingBaysUpdated(updated);
        }
    }

    /**
     * Attached parking (changeset 175): the optional Parking sheet, written after the
     * properties, buildings and units it names — by then everything the workbook
     * created is in the database, so its names resolve there alone. A bay the
     * property already has is updated in place ({@link FacilityService#importParkingSpot}).
     * Joins the caller's transaction (this class's v1 persist, or the cut-over's), so
     * a refused row rolls the whole workbook back, as every other sheet's would.
     *
     * <p>Validation has already accepted every row; a row refused here is one the
     * organisation changed under the import (a booking taken meanwhile), reported as
     * that row's error like {@link ImportRowRefusedException}'s other uses.</p>
     */
    @Transactional
    public ParkingImportCounts persistParkingSheet(Workbook workbook) {
        return persistParkingSheet(workbook, false);
    }

    /**
     * @param keepExisting review of #528 (I1), the cut-over: a bay the property already
     *                     has is kept as it is and only attached when free
     *                     ({@link FacilityService#importExistingParkingSpot}); a new bay
     *                     is created from its row. Off (the v1 workbook): a bay is
     *                     updated in place from its row, as since changeset 175.
     */
    public ParkingImportCounts persistParkingSheet(Workbook workbook, boolean keepExisting) {
        Sheet sheet = PortfolioSheets.parking(workbook);
        if (sheet == null || facilityService == null) return ParkingImportCounts.NONE;
        UUID tenantId = com.datagami.rentaxis.core.tenant.TenantContextHolder.getTenantId();
        List<ImportErrorDTO> problems = new ArrayList<>();
        List<ParkingSheet.Resolved> rows = parkingSheetResolver.resolve(
                ParkingSheet.read(sheet, problems), ParkingSheet.SheetPlaces.NONE, tenantId, problems);
        if (!problems.isEmpty()) {
            throw new ImportRowRefusedException(problems.getFirst());
        }
        List<UUID> createdIds = new ArrayList<>();
        int updated = 0;
        for (ParkingSheet.Resolved r : rows) {
            ParkingSheet.Row row = r.row();
            try {
                if (keepExisting) {
                    java.util.Optional<FacilityService.ExistingBayImport> kept = facilityService
                            .importExistingParkingSpot(tenantId, r.propertyId(), row.bay(), r.unitId());
                    if (kept.isPresent()) {
                        // Only an attach is a change to the bay; KEPT and ALREADY_ATTACHED did nothing.
                        if (kept.get() == FacilityService.ExistingBayImport.ATTACHED) updated++;
                        continue;
                    }
                }
                FacilityService.ImportedSpot spot = facilityService.importParkingSpot(tenantId, r.propertyId(),
                        row.bay(), row.level(), row.covered(), r.buildingId(), r.unitId(),
                        row.handicap(), row.visitor(), row.evCharging());
                if (spot.created()) {
                    createdIds.add(spot.id());
                } else {
                    updated++;
                }
            } catch (BusinessRuleViolationException e) {
                throw new ImportRowRefusedException(new ImportErrorDTO(
                        PortfolioSheets.PARKING, row.rowNum(), "BayNumber", e.getMessage()));
            }
        }
        return new ParkingImportCounts(true, createdIds.size(), updated, List.copyOf(createdIds));
    }

    private static final Set<String> VALID_BOOLS_TRUE = Set.of("true", "yes", "1");
    private static final Set<String> VALID_BOOLS_FALSE = Set.of("false", "no", "0");

    @Transactional
    public PersistResult persistWorkbook(Workbook workbook, ImportJob job) {
        return persistWorkbook(workbook, job, List.of());
    }

    /**
     * A row the sheet marked ACTIVE, now a DRAFT lease with its grid, waiting for
     * the post phase.
     */
    public record PendingPost(UUID leaseId, int rowNum, String label, Set<UUID> generatedUnnumbered,
                              ContractImportLeasePoster.PortfolioStatuses statuses) {
        public PendingPost(UUID leaseId, int rowNum, String label) {
            this(leaseId, rowNum, label, Set.of());
        }

        public PendingPost(UUID leaseId, int rowNum, String label, Set<UUID> generatedUnnumbered) {
            this(leaseId, rowNum, label, generatedUnnumbered, ContractImportLeasePoster.PortfolioStatuses.NONE);
        }
    }

    /**
     * What the persist phase leaves for the post phase: the leases to post, the
     * ACTIVE rows that could not even be offered for posting (and why), and the job
     * details already written, so the post phase adds to them rather than
     * re-deriving them.
     */
    public record PersistResult(List<PendingPost> toPost, PortfolioImportJobDetailsDTO details) {
        public static PersistResult none() {
            return new PersistResult(List.of(), new PortfolioImportJobDetailsDTO());
        }
    }

    /**
     * Same as {@link #persistWorkbook(Workbook, ImportJob)} but additionally folds the
     * supplied validation warnings into the {@link PortfolioImportJobDetailsDTO}
     * wrapper persisted in {@code job.errors}, so the controller can surface them.
     */
    @Transactional
    public PersistResult persistWorkbook(Workbook workbook, ImportJob job, List<ImportErrorDTO> warnings) {
        Sheet propertiesSheet = workbook.getSheet("Properties");
        Sheet unitsSheet = workbook.getSheet("Units");
        // Break-it R4 ops4 F1: either name of each sheet.
        Sheet rentersSheet = PortfolioSheets.tenants(workbook);
        Sheet leasesSheet = PortfolioSheets.contracts(workbook);

        // 7 Dec 2026 meeting: what the organisation already holds of the properties this
        // workbook names — the same answer the validator acted on (PortfolioExisting).
        UUID tenantId = com.datagami.rentaxis.core.tenant.TenantContextHolder.getTenantId();
        // 15 Dec 2026: the names the Units / Contracts / Cheques rows use too, as the
        // validator loads them, so an existing property named only there is used.
        Set<String> sheetPropertyNames = PortfolioSheets.referencedPropertyNames(workbook);
        PortfolioExisting existing = PortfolioExisting.load(tenantId, propertyRepository, unitRepository,
                sheetPropertyNames);

        // 1. Create Properties — or use the organisation's own, untouched.
        Map<String, Property> propertyMap = new LinkedHashMap<>();
        Set<UUID> heldPropertyIds = new HashSet<>();
        int propertiesCreated = 0;
        for (int i = 1; i <= propertiesSheet.getLastRowNum(); i++) {
            Row row = propertiesSheet.getRow(i);
            if (row == null || isRowEmpty(row)) continue;

            Property held = existing.property(getCellString(row, 0));
            refuseArchived("Properties", i + 1, "PropertyName", held, null);
            if (held != null) {
                // Its fields are not overwritten. Its ledger leaves are made if missing,
                // as for a new one: the leases about to be written post against them.
                propertyAccountService.generateMissing(held.getId());
                propertyMap.put(getCellString(row, 0).toLowerCase(), held);
                heldPropertyIds.add(held.getId());
                continue;
            }

            Property p = new Property();
            p.setNameEn(getCellString(row, 0));
            p.setNameAr(getCellString(row, 1).isEmpty() ? null : getCellString(row, 1));
            String emirateStr = getCellString(row, 2).trim().toUpperCase().replace(" ", "_");
            log.info("Parsing emirate from cell: '{}' -> '{}'", getCellString(row, 2), emirateStr);
            p.setEmirate(Emirate.valueOf(emirateStr));
            p.setAddress(getCellString(row, 3).isEmpty() ? null : getCellString(row, 3));
            p.setType(PropertyType.valueOf(getCellString(row, 4).trim().toUpperCase().replace(" ", "_")));
            p.setMakaniNumber(getCellString(row, 5).isEmpty() ? null : getCellString(row, 5));

            Property saved = propertyRepository.save(p);
            // The property's own ledger leaves (spec §5.3), exactly as Add Property
            // makes them — PropertyService.createProperty calls the same method. The
            // import skipped this, so an imported building had no Rent Receivable,
            // no PDC Receivable and no income accounts, and none of its leases could
            // ever post (gap #83). Before the leases, because a lease line takes its
            // credit account from the property's mapping when it is applied.
            propertyAccountService.generateMissing(saved.getId());
            propertyMap.put(p.getNameEn().toLowerCase(), saved);
            propertiesCreated++;
        }
        job.setPropertiesCreated(propertiesCreated);

        // 15 Dec 2026: a property the Properties sheet leaves out (a client blanked its
        // row so it would not be made twice) but the organisation has: the validator
        // accepted its Units / Contracts rows on that basis, so they attach to it here.
        // Never created: a name that is neither was refused before persist ran.
        for (String name : sheetPropertyNames) {
            String key = name.toLowerCase();
            if (propertyMap.containsKey(key)) continue;
            Property held = existing.property(name);
            refuseArchived("Properties", null, "PropertyName", held, null);
            if (held == null || heldPropertyIds.contains(held.getId())) {
                if (held != null) propertyMap.put(key, held);
                continue;
            }
            propertyAccountService.generateMissing(held.getId());
            propertyMap.put(key, held);
            heldPropertyIds.add(held.getId());
        }

        // 2. Create Buildings (deduplicate by property + buildingName). An existing
        // property's own buildings are used by name (case ignored).
        Map<String, Building> buildingMap = new LinkedHashMap<>(); // "propertyName|buildingName" -> Building
        for (Map.Entry<String, Property> e : propertyMap.entrySet()) {
            if (!heldPropertyIds.contains(e.getValue().getId())) continue;
            for (Building b : buildingRepository.findByPropertyId(e.getValue().getId())) {
                if (b.getNameEn() == null) continue;
                buildingMap.putIfAbsent(e.getKey() + "|" + SheetCells.nameKey(b.getNameEn()), b);
            }
        }
        int buildingsCreated = 0;
        for (int i = 1; i <= unitsSheet.getLastRowNum(); i++) {
            Row row = unitsSheet.getRow(i);
            if (row == null || isRowEmpty(row)) continue;

            String propertyName = getCellString(row, 0);
            String buildingName = getCellString(row, 1);
            if (buildingName.isEmpty()) continue;

            String key = propertyName.toLowerCase() + "|" + buildingName.toLowerCase();
            refuseArchived("Units", i + 1, "BuildingName", null, buildingMap.get(key));
            if (!buildingMap.containsKey(key)) {
                Property property = propertyMap.get(propertyName.toLowerCase());
                Building b = new Building();
                b.setProperty(property);
                b.setNameEn(buildingName);
                buildingMap.put(key, buildingRepository.save(b));
                buildingsCreated++;
            }
        }
        job.setBuildingsCreated(buildingsCreated);

        // 3. Create Units — or use the existing property's own, untouched.
        Map<String, Unit> unitMap = new LinkedHashMap<>(); // "propertyName|buildingName|unitNumber" -> Unit
        Set<UUID> heldUnitIds = new HashSet<>();
        int unitsCreated = 0;
        // Changeset 209: columns by header (Size / SizeSqft, AreaUnit), old templates unchanged.
        UnitsSheetColumns unitCols = UnitsSheetColumns.of(unitsSheet);
        for (int i = 1; i <= unitsSheet.getLastRowNum(); i++) {
            Row row = unitsSheet.getRow(i);
            if (row == null || isRowEmpty(row)) continue;

            UnitsSheetColumns.Cells cells = unitCols.read(row);
            String propertyName = cells.property();
            String buildingName = cells.building();
            String unitNumber = cells.unitNumber();
            String unitType = cells.unitType();
            String expectedRent = cells.expectedRent();
            String dewaPremiseNo = cells.dewa();
            String unitKey = propertyName.toLowerCase() + "|" + buildingName.toLowerCase() + "|" + unitNumber.toLowerCase();

            Unit held = existing.unit(propertyName, buildingName, unitNumber);
            if (held != null) {
                unitMap.put(unitKey, held);
                heldUnitIds.add(held.getId());
                continue;
            }

            Property property = propertyMap.get(propertyName.toLowerCase());
            Unit u = new Unit();
            u.setProperty(property);
            u.setUnitNumber(UnitRules.display(unitNumber));
            u.setStatus(UnitStatus.VACANT);

            if (!buildingName.isEmpty()) {
                u.setBuilding(buildingMap.get(propertyName.toLowerCase() + "|" + buildingName.toLowerCase()));
            }
            if (!unitType.isEmpty()) {
                u.setType(UnitType.parseOrNull(unitType));
            }
            // Always square feet in size_sqft; the unit it was typed in kept for display.
            u.setSizeSqft(unitCols.sizeSqft(cells, "Units", i + 1, new ArrayList<>()));
            u.setAreaUnit(UnitsSheetColumns.areaUnit(cells));
            if (!expectedRent.isEmpty()) {
                u.setExpectedRent(new BigDecimal(expectedRent));
            }
            u.setDewaPremiseNumber(UnitRules.normaliseDewa(dewaPremiseNo));

            unitMap.put(unitKey, unitRepository.save(u));
            unitsCreated++;
        }
        job.setUnitsCreated(unitsCreated);

        // 4. Create Renters — or use the organisation's one renter of that email, untouched.
        List<String> sheetEmails = new ArrayList<>();
        for (int i = 1; i <= rentersSheet.getLastRowNum(); i++) {
            Row row = rentersSheet.getRow(i);
            if (row != null && !isRowEmpty(row)) sheetEmails.add(getCellString(row, 2));
        }
        Map<String, List<Renter>> heldRenters = existing.renters(renterRepository, sheetEmails);
        Map<String, Renter> renterMap = new LinkedHashMap<>(); // email -> Renter
        int rentersCreated = 0;
        for (int i = 1; i <= rentersSheet.getLastRowNum(); i++) {
            Row row = rentersSheet.getRow(i);
            if (row == null || isRowEmpty(row)) continue;

            List<Renter> held = heldRenters.get(getCellString(row, 2).trim().toLowerCase(Locale.ROOT));
            if (held != null && held.size() == 1) {
                renterMap.put(getCellString(row, 2).toLowerCase(), held.get(0));
                continue;
            }

            Renter r = new Renter();
            r.setNameEn(getCellString(row, 0));
            r.setNameAr(getCellString(row, 1).isEmpty() ? null : getCellString(row, 1));
            r.setEmail(getCellString(row, 2));
            r.setPhone(com.datagami.rentaxis.core.util.PhoneNumbers.forTenant(getCellString(row, 3)));

            renterMap.put(r.getEmail().toLowerCase(), renterRepository.save(r));
            rentersCreated++;
        }
        job.setRentersCreated(rentersCreated);

        // The leases already on the units this workbook re-uses: a row that is one of them
        // again (the same file uploaded twice) is skipped, as the validator said it would be.
        Map<UUID, List<Lease>> openOnHeldUnits = existing.openLeases(leaseRepository, heldUnitIds);

        // 5. Pre-read the optional Cheques sheet, keyed by lease.
        Map<String, List<ChequeRow>> chequesByLeaseKey = readChequesSheet(workbook);

        // 6. Create Leases + their charge lines.
        //
        // The lines are built by code ("RENT", "SECURITY_DEPOSIT", ...), so the
        // tenant's catalogue has to exist before the loop. Seeding is idempotent
        // and leaves any row the tenant has already edited alone — importing into
        // a brand-new tenant that has not opened the accounting screens yet would
        // otherwise fail on the first lease with "unknown charge type RENT".
        chargeTypeService.seedDefaults();

        HeaderIndex leaseHi = new HeaderIndex(leasesSheet);
        int leasesCreated = 0;
        int chequesFromSheet = 0;
        int chequesCreated = 0;
        int bookingDepositsCreated = 0;
        // The caller's warnings are the validation phase's; this phase adds its
        // own. The two-argument overload passes List.of(), so copy rather than
        // mutate what was handed in.
        List<ImportErrorDTO> allWarnings = new ArrayList<>(warnings == null ? List.of() : warnings);
        // Rows the persist phase could not write. Errors rather than warnings: the
        // admin asked for these instruments and did not get them.
        List<ImportErrorDTO> allErrors = new ArrayList<>();
        List<PendingPost> toPost = new ArrayList<>();
        SheetCells.HeaderIndex vacantCols = new SheetCells.HeaderIndex(leasesSheet);
        for (int i = 1; i <= leasesSheet.getLastRowNum(); i++) {
            Row row = leasesSheet.getRow(i);
            if (row == null || isRowEmpty(row)) continue;
            // 15 Dec 2026: a vacant unit's row (no tenant, no terms); the validator said so.
            if (PortfolioSheets.vacantContract(row, vacantCols)) continue;

            String propertyName = cell(row, leaseHi, "PropertyName");
            String buildingName = cell(row, leaseHi, "BuildingName");
            String unitNumber = cell(row, leaseHi, "UnitNumber");
            String renterEmail = cell(row, leaseHi, "RenterEmail");
            LocalDate startDate = parseDate(cell(row, leaseHi, "StartDate"));
            LocalDate endDate = parseDate(cell(row, leaseHi, "EndDate"));
            String rentAmountStr = cell(row, leaseHi, "RentAmount");
            String monthlyRentStr = cell(row, leaseHi, "MonthlyRent");
            String depositStr = cell(row, leaseHi, "DepositAmount");
            String paymentTermsStr = cell(row, leaseHi, "PaymentTerms");
            String paymentMethodStr = cell(row, leaseHi, "PaymentMethod");
            String ejariNumber = cell(row, leaseHi, "EjariNumber");

            Unit unit = unitMap.get(propertyName.toLowerCase() + "|" + buildingName.toLowerCase() + "|" + unitNumber.toLowerCase());
            Renter renter = renterMap.get(renterEmail.toLowerCase());

            if (unit == null) {
                throw new IllegalStateException(
                        "Unit not found during persist for: " + propertyName + " | " + buildingName + " | " + unitNumber +
                        " — this indicates a validation bug, please report it");
            }
            if (renter == null) {
                throw new IllegalStateException(
                        "Renter not found during persist for email: " + renterEmail +
                        " — this indicates a validation bug, please report it");
            }
            if (unit.getId() != null && heldUnitIds.contains(unit.getId())) {
                List<Lease> overlapping = new ArrayList<>();
                for (Lease l : openOnHeldUnits.getOrDefault(unit.getId(), List.of())) {
                    if (PortfolioExisting.overlapping(List.of(l), startDate, endDate) != null) overlapping.add(l);
                }
                if (overlapping.stream().anyMatch(l -> PortfolioExisting.sameContract(l, renterEmail, startDate, endDate))) {
                    continue; // already imported; the validator's warning says so
                }
                if (!overlapping.isEmpty()) {
                    // Taken since validation ran (somebody let the unit meanwhile).
                    throw new ImportRowRefusedException(new ImportErrorDTO("Leases", i + 1, "UnitNumber",
                            PortfolioExisting.contractSentence(unitNumber, propertyName, overlapping.get(0))));
                }
            }

            // Compute monthlyRent + totalRent. Fixes the prior bug where monthlyRent
            // was computed as totalRent / paymentTerms — that gave per-installment
            // amount, not per-month rent, whenever paymentTerms != monthsBetween.
            //
            // End-date is inclusive in the UAE lease convention (Jan 1 → Dec 31 is a
            // 12-month lease), so we step end forward by one day before counting
            // whole months. Without this, MONTHS.between(2026-01-01, 2026-12-31)
            // returns 11 and admins entering MonthlyRent=5000 would get
            // totalRent=55,000 instead of the expected 60,000. The Cheques-sheet sum
            // check (PortfolioImportService.computeTotalRentOrNull) uses the same
            // helper so cheque totals validate against the same number.
            long monthsBetween = monthsInclusive(startDate, endDate);
            boolean commercialDefault = unit.getProperty().getType() == PropertyType.COMMERCIAL;
            boolean rentVat = parseBoolOrDefault(cell(row, leaseHi, "RentVatApplicable"), commercialDefault);
            List<ChequeRow> chequeRows = chequesByLeaseKey.getOrDefault(
                    leaseKey(propertyName, unitNumber, renterEmail), List.of());
            // Client report, 15 Dec 2026: the Cheques rows may pay the fees and the deposit
            // as well as the rent. Read here exactly as the validator read them (ChequeCover).
            String depMethod = cell(row, leaseHi, "DepositPaymentMethod").toUpperCase();
            BigDecimal adminFee = parseDecimalOrZero(cell(row, leaseHi, "AdminFee"));
            BigDecimal parkingRemoteFee = parseDecimalOrZero(cell(row, leaseHi, "ParkingRemoteFee"));
            boolean adminFeeVat = parseBoolOrDefault(cell(row, leaseHi, "AdminFeeVatApplicable"), commercialDefault);
            boolean parkingRemoteVat = parseBoolOrDefault(cell(row, leaseHi, "ParkingRemoteVatApplicable"), commercialDefault);
            BigDecimal deposit = depositStr.isEmpty() ? BigDecimal.ZERO : new BigDecimal(depositStr);
            ChequeCover.Terms terms = new ChequeCover.Terms(
                    monthlyRentStr.isEmpty() ? new BigDecimal(rentAmountStr) : null,
                    monthlyRentStr.isEmpty() ? null : new BigDecimal(monthlyRentStr), monthsBetween, rentVat,
                    deposit, depMethod.isEmpty() || "CHEQUE".equals(depMethod),
                    adminFee, adminFeeVat, parkingRemoteFee, parkingRemoteVat);
            // #556 review M2: with the rows' amounts, so a sheet that does not add up covers
            // a deposit or fee only where a row is of exactly its amount.
            ChequeCover.Match cover = chequeRows.isEmpty() ? null : ChequeCover.match(
                    chequeRows.stream().map(ChequeRow::amount).reduce(BigDecimal.ZERO, BigDecimal::add), terms,
                    chequeRows.stream().map(ChequeRow::amount).toList());
            BigDecimal totalRent = cover != null ? cover.rent() : terms.typedRent();
            // Changeset 228: Cheques rows that do not add up are imported as given; the
            // difference (cheques minus what the contract collects) is kept on the lease,
            // the post expects it, and it stays on the tenant's receivable.
            BigDecimal acceptedDifference = cover != null && !cover.exact() ? cover.difference() : null;

            String archived = PortfolioExisting.archivedProblem(unit);
            if (archived != null) {
                throw new com.datagami.rentaxis.core.service.cutover.ImportRowRefusedException(
                        new ImportErrorDTO("Leases", i + 1, "PropertyName", archived));
            }
            Lease lease = new Lease();
            lease.setUnit(unit);
            lease.setRenter(renter);
            lease.setStartDate(startDate);
            lease.setEndDate(endDate);
            // rentAmount / depositAmount are derived from the lines below; they are
            // set here only so the not-null columns have a value before the first
            // insert. syncDerivedTotals overwrites both.
            lease.setRentAmount(totalRent);
            lease.setAcceptedChequeDifference(acceptedDifference);

            lease.setDepositAmount(deposit);
            if (!paymentTermsStr.isEmpty()) {
                lease.setPaymentTerms(Integer.parseInt(paymentTermsStr));
            }
            if (!paymentMethodStr.isEmpty()) {
                lease.setPaymentMethod(PaymentMethod.valueOf(paymentMethodStr.toUpperCase()));
            }
            if (!ejariNumber.isEmpty()) {
                lease.setEjariNumber(ejariNumber);
            }

            // ---- Lease-agreement fields ----
            // AdminFee / ParkingRemoteFee columns now map to flexible LeaseCharge
            // ONE_TIME rows (created after the lease is saved). Their VAT intent
            // comes from the matching VAT columns if present, else the
            // commercial default.
            lease.setRentVatApplicable(rentVat);
            if (!depMethod.isEmpty()) {
                lease.setDepositPaymentMethod(PaymentMethod.valueOf(depMethod));
            }

            String agreementStr = cell(row, leaseHi, "AgreementDate");
            if (!agreementStr.isEmpty()) {
                lease.setAgreementDate(parseDate(agreementStr));
            }

            String statusStr = cell(row, leaseHi, "Status").toUpperCase();
            boolean wantsActive = !"DRAFT".equals(statusStr);
            // Every lease is written DRAFT. Posting is the only way a lease becomes
            // ACTIVE (accounting v2): an ACTIVE row is handed to the post phase once
            // this transaction has committed, and becomes ACTIVE there — TCO, a PDR
            // per cheque, the unit claimed — or stays DRAFT and is listed with the
            // reason. This method used to set ACTIVE directly, which put tenancies on
            // the dashboard that were not on the books (gap #83).
            lease.setStatus(LeaseStatus.DRAFT);

            // Contract header. contract_date is what the posting journal will be
            // filed under, so an imported lease needs one even though the sheet
            // has no column for it.
            lease.setContractDate(lease.getAgreementDate() != null ? lease.getAgreementDate() : startDate);
            lease.setFirstDueDate(startDate);
            // The sheet has no grace column: every imported lease takes its
            // property's default and is marked as inheriting it (gap #65).
            leaseService.applyGracePeriod(lease, null, unit);

            Lease savedLease = leaseRepository.save(lease);
            if (savedLease.getChainId() == null) {
                savedLease.setChainId(savedLease.getId());
                savedLease = leaseRepository.save(savedLease);
            }
            leasesCreated++;

            // The sheet's money columns become charge lines. This is the same
            // entry point the draft wizard uses, so an imported lease posts
            // through exactly the same rules — the previous pair of
            // LeaseCharge rows plus hand-built instalment rows was a second
            // representation of the same amounts that only the import wrote.
            List<LeaseLineInput> lines = new ArrayList<>();
            lines.add(line("RENT", totalRent, lease.isRentVatApplicable(), startDate, endDate));
            if (deposit.signum() > 0) {
                lines.add(line("SECURITY_DEPOSIT", deposit, false, null, null));
            }
            if (adminFee.signum() > 0) {
                lines.add(line("ADMIN_FEE", adminFee, adminFeeVat, null, null));
            }
            if (parkingRemoteFee.signum() > 0) {
                lines.add(line("PARKING_FEE", parkingRemoteFee, parkingRemoteVat, null, null));
            }
            leaseService.applyLines(savedLease, lines);
            leaseService.syncDerivedTotals(savedLease);
            savedLease = leaseRepository.save(savedLease);

            // The Leases-sheet validator enforces all-or-nothing across the four
            // BookingDeposit_* columns, so reaching this branch means Date /
            // Number / Bank are also non-empty and parseable. We re-assert here to
            // fail fast if a caller skipped validation.
            String bdAmt = cell(row, leaseHi, "BookingDeposit_Amount");
            ChequeRowInput bookingDeposit = null;
            if (!bdAmt.isEmpty()) {
                String bdNum = cell(row, leaseHi, "BookingDeposit_Number");
                String bdBank = cell(row, leaseHi, "BookingDeposit_Bank");
                String bdDateStr = cell(row, leaseHi, "BookingDeposit_Date");
                if (bdDateStr.isEmpty() || bdNum.isEmpty() || bdBank.isEmpty()) {
                    throw new IllegalStateException(
                            "BookingDeposit_Amount set without all of Date/Number/Bank on row " + (i + 1) +
                            " — this indicates a validation bug, please report it");
                }
                bookingDepositsCreated++;
                bookingDeposit = new ChequeRowInput(null, null, lease.getContractDate(), bdNum,
                        parseDate(bdDateStr), bdBank, null, null,
                        parseDecimalOrZero(bdAmt), "Booking Deposit", ChequeMode.PDC, null,
                        com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT)
                        // Changeset 210: required with the other BookingDeposit_* columns.
                        .withMicr(blankOrNull(ChequeMicrColumns.routing(row, leaseHi.col(BOOKING_ROUTING))),
                                blankOrNull(ChequeMicrColumns.account(row, leaseHi.col(BOOKING_ACCOUNT))));
            }

            // ---- the cheque grid ----
            //
            // One grid that covers every line of the contract, because posting
            // requires Σ cheques = contract value and an import is not finished until
            // its leases can post:
            //   - a Cheques sheet states the rent instalments the renter handed over,
            //     so its rows are written as typed (UniqueId is the cheque number);
            //     the deposit and the fees it does not mention become rows of their
            //     own, dated the contract date, as the generator writes them;
            //   - with no sheet the whole grid is generated from the lease's lines and
            //     payment terms, deposit and fees folded into cheque 1 — what the
            //     draft wizard does;
            //   - a booking cheque is money already paid toward what is due at
            //     signing, so it is taken off the generated rows (never off a row the
            //     sheet stated) and stands as an instrument of its own.
            // The sheet used to be the whole grid, so a lease with a deposit could
            // never post: 101 held 38,000 of cheques on a 42,800 contract.
            ChequeMode leaseMode = chequeMode(paymentMethodStr);
            ChequeMode signingMode = depMethod.isEmpty() ? leaseMode : chequeMode(depMethod);
            // Which sheet rows pay the deposit and fees the sheet covers (ChequeCover.allocate):
            // a row of exactly the charge is that charge's own row; the rest is folded into
            // the instalments, first first — as the generator writes a contract made on screen.
            List<ChequeCover.RowCover> rowCovers = cover == null ? List.of() : coverByRow(chequeRows, cover, terms);
            int[] rentNo = cover == null ? new int[0] : rentOrdinals(chequeRows, rowCovers, cover);
            boolean depositAssumedCash = depositAssumedCash(depMethod, deposit, chequeRows.isEmpty(), cover);
            List<ChequeRowInput> sheetRows = new ArrayList<>();
            int instalments = 0;
            for (int k = 0; k < chequeRows.size(); k++) {
                ChequeCover.RowCover rc = rowCovers.get(k);
                sheetRows.add(chequeInput(chequeRows.get(k), savedLease, paymentMethodStr, rc, rentNo[k]));
                if (rc.kind() == ChequeCover.Kind.RENT || rc.kind() == ChequeCover.Kind.MIXED) instalments++;
            }
            if (!chequeRows.isEmpty()) {
                savedLease.setPaymentTerms(Math.max(1, instalments));
            }

            String gridProblem = null;
            List<ChequeRowInput> generated = new ArrayList<>();
            boolean canGenerate = !chequeRows.isEmpty()
                    || (savedLease.getPaymentTerms() != null && savedLease.getPaymentTerms() >= 1);
            if (canGenerate) {
                // Client, 7 Dec 2026: a deposit paid another way than the rent (cash
                // beside cheques) is a row of its own. Folded into cheque 1 it took
                // the rent's mode, and the contract printed cash as a cheque.
                Boolean fold = signingMode == leaseMode ? null : Boolean.FALSE;
                ChequeGenerationService.Proposal proposal = chequeGenerationService.proposeForSystemImport(
                        savedLease,
                        new GenerateChequesRequest(savedLease.getPaymentTerms(), startDate,
                                null, null, null, fold, null),
                        chequeRows.isEmpty());
                if (proposal.problem() != null) {
                    gridProblem = proposal.problem();
                } else {
                    // Rent instalments take the lease's method; the rows due at
                    // signing (deposit, fees) take DepositPaymentMethod when given.
                    // A charge the sheet's own rows pay gets no generated row.
                    for (ChequeGenerationService.Row r : notCovered(proposal.rows(), chequeRows.isEmpty() ? null : cover,
                            terms)) {
                        boolean atSigning = !chequeRows.isEmpty()
                                || r.kind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT
                                || r.kind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.FEE;
                        // The generator's own VAT for the row (review P2-3): a deposit
                        // row it wrote carries none, and must not be handed the rent's
                        // VAT by the pro-rata default.
                        // Kunal's ruling, 15 Dec 2026: a deposit with no DepositPaymentMethod that
                        // no Cheques row pays is taken as received in cash, and flagged.
                        boolean cash = depositAssumedCash
                                && r.kind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT;
                        generated.add(new ChequeRowInput(null, null, r.postingDate(), null, r.chequeDate(),
                                null, null, null, r.amount(),
                                cash ? r.narration() + ASSUMED_CASH_NARRATION : r.narration(),
                                cash ? ChequeMode.CASH : atSigning ? signingMode : leaseMode, r.vat(), r.kind()));
                    }
                }
            } else {
                gridProblem = "the row has no PaymentTerms and no Cheques-sheet rows, so there is no grid";
            }
            if (bookingDeposit != null && gridProblem == null) {
                gridProblem = takeBookingOff(generated, bookingDeposit.amount());
            }

            List<ChequeRowInput> gridRows = new ArrayList<>(sheetRows);
            gridRows.addAll(generated);
            if (bookingDeposit != null) {
                // Last, as the contract prints it: the booking cheque is an extra
                // instrument alongside the instalment schedule, not part of it.
                gridRows.add(bookingDeposit);
            }

            int chequesOnThisLease = 0;
            Set<UUID> generatedUnnumbered = new HashSet<>();
            Map<UUID, ChequeStatus> stated = new HashMap<>();
            Set<UUID> byDate = new HashSet<>();
            if (!gridRows.isEmpty()) {
                // Validated up front with the pure rules rather than by catching what
                // saveRowsFor throws: a BusinessRuleViolationException out of a nested
                // @Transactional call marks this whole transaction rollback-only, so
                // "report the bad lease and import the rest" would instead lose the
                // entire workbook at commit time.
                String problem = rowRuleProblem(gridRows);
                if (problem != null) {
                    allErrors.add(new ImportErrorDTO("Cheques", i + 1, "UniqueID",
                            "The cheque rows for this lease were not imported: " + problem));
                    gridProblem = gridProblem != null ? gridProblem : "its cheque rows were refused: " + problem;
                } else {
                    List<com.datagami.rentaxis.api.dto.cheque.ChequeDTO> saved =
                            chequeGenerationService.saveRowsForSystemImport(savedLease, gridRows);
                    // The rows this import generated — never the sheet's own, never
                    // the booking cheque — are the only ones the post may register
                    // without a number (#80, review I5). Saved in input order, so
                    // they are the positions after the sheet rows.
                    for (int k = sheetRows.size(); k < sheetRows.size() + generated.size() && k < saved.size(); k++) {
                        var c = saved.get(k);
                        if (c.mode() == ChequeMode.PDC && (c.chequeNumber() == null || c.chequeNumber().isBlank())) {
                            generatedUnnumbered.add(c.id());
                        }
                    }
                    // Kunal's ruling, 15 Dec 2026: what the post does with each row the
                    // landlord stated — the sheet's Status, else deposited when dated before
                    // today (owner, 18 Dec 2026). The booking cheque is last, as it was written.
                    for (int k = 0; k < sheetRows.size() && k < saved.size(); k++) {
                        ChequeStatus st = chequeRows.get(k).status();
                        if (st != null) stated.put(saved.get(k).id(), st);
                        else byDate.add(saved.get(k).id());
                    }
                    if (bookingDeposit != null && saved.size() == gridRows.size()) {
                        byDate.add(saved.get(saved.size() - 1).id());
                    }
                    chequesOnThisLease = gridRows.size();
                    chequesFromSheet += chequeRows.size();
                }
            }
            chequesCreated += chequesOnThisLease;
            savedLease = leaseRepository.save(savedLease);
            if (depositAssumedCash && chequesOnThisLease > 0 && generated.stream().anyMatch(g -> g.mode() == ChequeMode.CASH
                    && g.rowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT)) {
                // Flagged where staff will see it after the import, not only in the dry run.
                note(savedLease, DEPOSIT_ASSUMED_CASH_NOTE);
            }

            // The unit stays VACANT here whatever the row asked for: the post claims
            // it, so a row that does not post never shows as occupied.
            String label = unitNumber + " / " + renterEmail;
            if (wantsActive) {
                if (gridProblem == null && chequeRows.isEmpty() && !generatedUnnumbered.isEmpty()) {
                    // Changeset 210 (client ruling 9 Dec 2026): a cheque's number, routing and
                    // account numbers are mandatory. With no Cheques-sheet rows the import
                    // generated the cheque grid and none of them is known, so the contract is
                    // not posted: it lands as a DRAFT, staff type the three on the grid, and
                    // the post's own gate asks for them.
                    allWarnings.add(new ImportErrorDTO("Leases", i + 1, "Status", SHEETLESS_DRAFT));
                } else if (gridProblem == null) {
                    toPost.add(new PendingPost(savedLease.getId(), i + 1, label, Set.copyOf(generatedUnnumbered),
                            new ContractImportLeasePoster.PortfolioStatuses(stated, byDate)));
                } else {
                    allWarnings.add(importedAsDraft(i + 1, gridProblem));
                }
            }
        }

        // After the units it may attach bays to.
        ParkingImportCounts parking = persistParkingSheet(workbook);

        job.setLeasesCreated(leasesCreated);
        // The column is still called schedules_created; what it counts is the cheque
        // rows the import wrote. Renaming it would be a migration for a number the
        // controller already reports under its new name.
        job.setSchedulesCreated(chequesCreated);

        // Persist the new counters and any warnings via the existing JSONB `errors`
        // column using the PortfolioImportJobDetailsDTO wrapper. Avoids a DB migration;
        // the controller reads either the legacy array form (validation-failed jobs)
        // or this wrapper. Wrapper is written when there's anything to surface
        // beyond the legacy fields.
        PortfolioSheets.relabel(allWarnings, rentersSheet, leasesSheet);
        PortfolioSheets.relabel(allErrors, rentersSheet, leasesSheet);
        boolean hasWarnings = !allWarnings.isEmpty();
        boolean hasErrors = !allErrors.isEmpty();
        PortfolioImportJobDetailsDTO details = new PortfolioImportJobDetailsDTO();
        if (chequesFromSheet > 0) details.setChequesFromSheet(chequesFromSheet);
        if (bookingDepositsCreated > 0) details.setBookingDepositsCreated(bookingDepositsCreated);
        if (hasWarnings) details.setWarnings(allWarnings);
        if (hasErrors) details.setErrors(allErrors);
        parking.writeTo(details);
        if (chequesFromSheet > 0 || bookingDepositsCreated > 0 || hasWarnings || hasErrors || parking.present()) {
            writeDetails(job, details);
        }

        importJobRepository.save(job);
        return new PersistResult(List.copyOf(toPost), details);
    }

    /**
     * The post phase: every row the sheet marked ACTIVE, posted through the same
     * door a cut-over contract uses ({@link ContractImportLeasePoster}), one
     * transaction per lease.
     *
     * <p><b>Not transactional, on purpose.</b> It runs after
     * {@link #persistWorkbook} has committed — the poster's {@code REQUIRES_NEW}
     * transaction could not see the leases otherwise — and each lease commits or
     * rolls back on its own: one lease with a grid that does not add up costs that
     * lease, which stays DRAFT and is listed as "Imported as draft: …" with the
     * posting's own refusal, and nothing else. The caller installs the uploader's
     * authentication first; posting is access-checked.</p>
     */
    public void postRequested(PersistResult persisted, ImportJob job) {
        PortfolioImportJobDetailsDTO details = persisted.details();
        List<ImportErrorDTO> warnings = details.getWarnings() == null
                ? new ArrayList<>() : new ArrayList<>(details.getWarnings());
        int posted = 0;
        int unnumbered = 0;
        for (PendingPost p : persisted.toPost()) {
            try {
                ContractImportLeasePoster.Posted done = leasePoster.postPortfolioLease(p.leaseId(),
                        p.generatedUnnumbered(), p.statuses());
                posted++;
                unnumbered += p.generatedUnnumbered().size();
                if (done != null && done.takenByDate() > 0) {
                    // The dry run said it; the result says what was done (the same line once,
                    // under the contracts sheet's own name).
                    String sheet = warnings.stream().filter(w -> isPastDatedNote(w, p.rowNum()))
                            .map(ImportErrorDTO::getSheet).findFirst().orElse("Leases");
                    warnings.removeIf(w -> isPastDatedNote(w, p.rowNum()));
                    warnings.add(ImportErrorDTO.warning(sheet, p.rowNum(), "Cheques",
                            pastDatedNote(done.takenByDate())));
                }
            } catch (RuntimeException e) {
                log.info("Imported lease {} (row {}) left as draft: {}", p.leaseId(), p.rowNum(), e.getMessage());
                // Nothing was taken as deposited: the lease is a draft.
                warnings.removeIf(w -> isPastDatedNote(w, p.rowNum()));
                // Break-it R3 data3 F4 (review r3-E): the job's warnings are shown to the user.
                warnings.add(importedAsDraft(p.rowNum(), ImportFailures.safe(e, ImportFailures.Kind.POST, log,
                        "Portfolio lease " + p.leaseId() + " post").message()));
            }
        }
        details.setLeasesPosted(posted);
        if (unnumbered > 0) {
            // The rows the import generated went on the books without a number
            // (review I5); say how many, so somebody goes back and types them in.
            details.setChequesWithoutNumber(unnumbered);
            warnings.add(ImportErrorDTO.file("Cheques", "UniqueId", unnumbered
                    + (unnumbered == 1 ? " cheque" : " cheques")
                    + " imported without a cheque number, routing number or account number"
                    + " — add them in Cheque details"));
        }
        details.setWarnings(warnings.isEmpty() ? null : warnings);
        writeDetails(job, details);
        importJobRepository.save(job);
    }

    /**
     * Owner, 18 Dec 2026: the file uploaded again moves on the cheques of contracts
     * already in the system whose Status it changes ({@link ChequeStatusReupload}, decided
     * before the persist wrote anything, as the dry run listed them). Each in a
     * transaction of its own, through {@link ContractImportLeasePoster#moveImportedCheque};
     * a refusal is a warning on its Cheques row and costs that cheque only.
     *
     * <p>Not transactional, like {@link #postRequested}, and run after it with the
     * uploader's authentication: moving a cheque is access-checked.</p>
     */
    public void applyStatusMoves(PersistResult persisted, List<ChequeStatusReupload.Decision> moves, ImportJob job) {
        if (moves.isEmpty()) return;
        PortfolioImportJobDetailsDTO details = persisted.details();
        List<ImportErrorDTO> warnings = details.getWarnings() == null
                ? new ArrayList<>() : new ArrayList<>(details.getWarnings());
        int moved = 0;
        for (ChequeStatusReupload.Decision d : moves) {
            if (!d.change()) continue;
            try {
                leasePoster.moveImportedCheque(d.chequeId(), d.from(), d.to(), d.depositOn(), d.settleOn());
                moved++;
            } catch (RuntimeException e) {
                log.info("Cheque {} (Cheques row {}) not moved to {}: {}", d.chequeId(), d.row(), d.to(), e.getMessage());
                warnings.add(ImportErrorDTO.warning(d.sheet(), d.row(), "Status", "Cheque " + d.label()
                        + " was not moved to " + ChequeStatusReupload.sheetName(d.to()) + ": "
                        + ImportFailures.safe(e, ImportFailures.Kind.POST, log, "Cheque " + d.chequeId() + " status")
                        .message()));
            }
        }
        if (moved > 0) details.setChequeStatusesChanged(moved);
        details.setWarnings(warnings.isEmpty() ? null : warnings);
        writeDetails(job, details);
        importJobRepository.save(job);
    }

    /**
     * The line the dry run and the result give a contract whose past-dated rows are taken
     * by their date: deposited, not cleared (owner, 18 Dec 2026; Kunal's ruling of 15 Dec
     * had them cleared).
     */
    public static String pastDatedNote(int n) {
        boolean one = n == 1;
        return n + " past-dated cheque" + (one ? "" : "s") + PAST_DATED_MARK + (one ? "its date" : "their dates")
                + " (cash and transfers as received), not cleared: bank reconciliation clears " + (one ? "it" : "them")
                + " against the statement. Add a Status column to the Cheques sheet (" + STATUS_VALUES
                + ") to mark any that cleared, bounced or are still held";
    }

    private static final String PAST_DATED_MARK = " taken as deposited on ";

    /** The contract row's line (on "Leases" or, relabelled, "Tenancy Contracts"). */
    private static boolean isPastDatedNote(ImportErrorDTO w, int rowNum) {
        return "Cheques".equals(w.getField()) && Integer.valueOf(rowNum).equals(w.getRow())
                && w.getMessage() != null && w.getMessage().contains(PAST_DATED_MARK)
                && w.getMessage().contains("past-dated cheque");
    }

    /** The Cheques sheet's Status values (Kunal's ruling, 15 Dec 2026). */
    static final String STATUS_VALUES = "CLEARED, DEPOSITED, BOUNCED or IN_HAND";

    /**
     * A Cheques row's Status: null when blank; IN_HAND (a cheque still held, or
     * REGISTERED) stays a PDC. Throws IllegalArgumentException for anything else.
     */
    static ChequeStatus sheetStatus(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT).replace(' ', '_').replace('-', '_')) {
            case "IN_HAND", "REGISTERED" -> ChequeStatus.REGISTERED;
            case "DEPOSITED" -> ChequeStatus.DEPOSITED;
            case "CLEARED" -> ChequeStatus.CLEARED;
            case "BOUNCED" -> ChequeStatus.BOUNCED;
            default -> throw new IllegalArgumentException(raw);
        };
    }

    /** The deposit row's narration suffix, and so its receipt's (Kunal's ruling, 15 Dec 2026). */
    static final String ASSUMED_CASH_NARRATION = " - assumed cash (import)";

    /** The contract's note for a deposit taken as cash; staff clear it once checked. */
    public static final String DEPOSIT_ASSUMED_CASH_NOTE =
            "Security deposit assumed received in cash at import — confirm";

    /**
     * Kunal's ruling, 15 Dec 2026: a security deposit with a blank DepositPaymentMethod
     * that no Cheques row pays is taken as paid in cash, and flagged. A contract with no
     * Cheques rows keeps its generated grid (a draft since changeset 210).
     */
    static boolean depositAssumedCash(String depMethod, BigDecimal deposit, boolean noChequeRows,
                                      ChequeCover.Match cover) {
        return (depMethod == null || depMethod.isBlank()) && deposit != null && deposit.signum() > 0
                && !noChequeRows && cover != null && !cover.covered().contains(ChequeCover.Part.DEPOSIT);
    }

    /**
     * A staff-only note on the contract's Activity tab (lease interactions). A system
     * note: {@code created_by} is a user's id (fk_interaction_user), and the job's
     * uploader need not be one.
     */
    private void note(Lease lease, String text) {
        if (leaseNotes == null) return;
        com.datagami.rentaxis.domain.entity.LeaseInteraction i = new com.datagami.rentaxis.domain.entity.LeaseInteraction();
        i.setTenantId(lease.getTenantId());
        i.setLease(lease);
        i.setType(com.datagami.rentaxis.domain.entity.enums.InteractionType.NOTE);
        i.setDirection(com.datagami.rentaxis.domain.entity.enums.InteractionDirection.INTERNAL);
        i.setOccurredAt(java.time.Instant.now());
        i.setSummary(text);
        leaseNotes.save(i);
    }

    /** Changeset 210: a contract whose cheque grid the import had to generate is left a draft. */
    static final String SHEETLESS_DRAFT = "Cheques sheet has no rows for this contract; it was created as a draft."
            + " Enter cheque number, routing number and account number on the contract, then post.";

    /** "Imported as draft: <reason>", against the Leases row — never a silent DRAFT. */
    private static ImportErrorDTO importedAsDraft(int rowNum, String reason) {
        String why = reason == null || reason.isBlank() ? "it could not be posted" : reason;
        return new ImportErrorDTO("Leases", rowNum, "Status", "Imported as draft: " + why);
    }

    private static void writeDetails(ImportJob job, PortfolioImportJobDetailsDTO details) {
        try {
            job.setErrors(JOB_DETAILS_MAPPER.writeValueAsString(details));
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize bulk-import counters into job.errors", e);
        }
    }

    /**
     * Take a booking cheque off the rows the import generated: the deposit rows
     * first, then the fee rows, then the rest in order; a row brought to zero is
     * dropped.
     *
     * <p>A booking cheque is paid toward what is due at signing. Folded (one MIXED
     * cheque 1 and the rent instalments) that is cheque 1, first in the list. Unfolded
     * — a deposit paid another way than the rent (PR #527) — the generator writes
     * the rent instalments first and the deposit and fees last, so walking the list
     * in order took the booking off rent cheque 1 and left the deposit whole: rent
     * rows short of the rent and deposit rows over the deposit (review of #527).</p>
     *
     * @return why it could not be placed, or null. It can only fail when the booking
     *         cheque is worth more than everything the import generated — with a
     *         Cheques sheet, more than the deposit and fees together.
     */
    static String takeBookingOff(List<ChequeRowInput> generated, BigDecimal booking) {
        List<Integer> order = new ArrayList<>();
        for (ChequeRowKind kind : List.of(ChequeRowKind.DEPOSIT, ChequeRowKind.FEE)) {
            for (int k = 0; k < generated.size(); k++) {
                if (generated.get(k).rowKind() == kind) order.add(k);
            }
        }
        for (int k = 0; k < generated.size(); k++) {
            if (!order.contains(k)) order.add(k);
        }
        BigDecimal left = booking;
        for (int idx = 0; idx < order.size() && left.signum() > 0; idx++) {
            int k = order.get(idx);
            ChequeRowInput r = generated.get(k);
            BigDecimal take = r.amount().min(left);
            left = left.subtract(take);
            BigDecimal rest = r.amount().subtract(take);
            // The row keeps its VAT, up to what is left of it; VAT a large booking
            // cheque displaces goes back to the default and is spread over the rows
            // that still take it (review P2-3).
            BigDecimal vat = r.vatAmount() == null ? null : r.vatAmount().min(rest);
            generated.set(k, new ChequeRowInput(r.id(), r.seqNo(), r.postingDate(), r.chequeNumber(),
                    r.chequeDate(), r.payeeBank(), r.payerName(), r.debitAccountId(), rest, r.narration(), r.mode(),
                    vat, r.rowKind(), r.draweeAccountNo(), r.routingNumber()));
        }
        generated.removeIf(r -> r.amount().signum() == 0);
        if (left.signum() > 0) {
            return "the booking deposit (" + booking.toPlainString() + ") is more than the rows it pays toward";
        }
        return null;
    }

    /**
     * The contract's rent (net of VAT) for one Leases row.
     *
     * <p><b>The rule.</b> RentAmount as typed (client report, 15 Dec 2026: a typed
     * rent wins, and the Cheques rows are matched against everything the contract
     * collects — {@link ChequeCover}). MonthlyRent keeps PR #344 review I2: with a
     * Cheques sheet the rent is what the cheques pay for it, net of VAT, when its
     * monthly share rounds to the typed figure (12 × 8,166.67 = 98,000.04 of cheques
     * is a rent of 98,000.04, because those are the cheques the renter wrote); else,
     * and without a sheet, {@link #rentFromMonthly}'s whole-dirham rounding.</p>
     *
     * <p>The import itself reads the row through {@link ChequeCover#match}, with the
     * fees and deposit; this is that rule for a row that charges rent alone.</p>
     */
    static BigDecimal contractRent(String rentAmount, String monthlyRent, long months,
                                   List<ChequeRow> sheetRows, boolean rentVat) {
        ChequeCover.Terms terms = ChequeCover.Terms.rentOnly(
                monthlyRent.isEmpty() ? new BigDecimal(rentAmount) : null,
                monthlyRent.isEmpty() ? null : new BigDecimal(monthlyRent), months, rentVat);
        if (sheetRows.isEmpty()) return terms.typedRent();
        return ChequeCover.match(
                sheetRows.stream().map(ChequeRow::amount).reduce(BigDecimal.ZERO, BigDecimal::add), terms).rent();
    }

    /** The rent a Cheques-sheet total pays for: itself, or its net of 5% VAT on rent; null when none fits. */
    static BigDecimal rentFromSheet(BigDecimal sheetTotal, boolean rentVat) {
        BigDecimal net = LeaseVat.netOfGross(sheetTotal, rentVat, ChargeBehaviour.RENT);
        return net == null ? null : net.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * Term rent from a MonthlyRent cell, without the rounding leak.
     *
     * <p>A monthly figure in a sheet is usually an annual rent divided by twelve and
     * rounded to the fils: 98,000 / 12 is typed as 8,166.67, and 8,166.67 × 12 =
     * 98,000.04 — four fils of rent nobody agreed to (gap #83). The rule: when some
     * <b>whole-dirham</b> term rent has a monthly share that rounds to exactly the
     * typed figure, the term rent is that one (the roundest, trying thousands,
     * hundreds, tens, then units); otherwise it is MonthlyRent × months exactly.
     * 8,166.67 × 12 → 98,000.00; 5,000 × 12 → 60,000.00; 1,000.01 × 12 → 12,000.12
     * (no whole dirham divides back to 1,000.01, so the fils were meant).</p>
     */
    static BigDecimal rentFromMonthly(BigDecimal monthly, long months) {
        BigDecimal n = BigDecimal.valueOf(months);
        BigDecimal product = monthly.multiply(n).setScale(2, RoundingMode.HALF_UP);
        if (monthly.stripTrailingZeros().scale() > 2) {
            // Typed with more than two decimals: the typist was not rounding to the
            // fils, so there is no rounded division to undo.
            return product;
        }
        for (int scale = -3; scale <= 0; scale++) {
            BigDecimal candidate = product.setScale(scale, RoundingMode.HALF_UP).setScale(2, RoundingMode.UNNECESSARY);
            if (candidate.divide(n, 2, RoundingMode.HALF_UP).compareTo(monthly) == 0) {
                return candidate;
            }
        }
        return product;
    }

    private static final ObjectMapper JOB_DETAILS_MAPPER = new ObjectMapper();

    private Map<String, List<ChequeRow>> readChequesSheet(Workbook workbook) {
        Sheet sheet = workbook.getSheet("Cheques");
        if (sheet == null) return Collections.emptyMap();
        HeaderIndex hi = new HeaderIndex(sheet);
        SheetCells.HeaderIndex vacantCols = new SheetCells.HeaderIndex(sheet);
        Map<String, List<ChequeRow>> byKey = new HashMap<>();
        for (int r = 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null || isRowEmpty(row)) continue;
            if (PortfolioSheets.vacantCheque(row, vacantCols)) continue;
            String pname = cell(row, hi, "PropertyName");
            String unum = cell(row, hi, "UnitNumber");
            String email = cell(row, hi, "RenterEmail");
            int installmentNo;
            try { installmentNo = Integer.parseInt(cell(row, hi, "InstallmentNo")); }
            catch (NumberFormatException e) {
                log.debug("Cheques row {} dropped: InstallmentNo not numeric (validator should have flagged)", r + 1);
                continue;
            }
            LocalDate dueDate = parseDate(cell(row, hi, "DueDate"));
            if (dueDate == null) {
                log.debug("Cheques row {} dropped: DueDate not ISO (validator should have flagged)", r + 1);
                continue;
            }
            String chequeOrPaymentDateStr = cell(row, hi, "ChequeOrPaymentDate");
            LocalDate chequeOrPaymentDate = null;
            if (!chequeOrPaymentDateStr.isEmpty()) {
                chequeOrPaymentDate = parseDate(chequeOrPaymentDateStr);
                if (chequeOrPaymentDate == null) {
                    log.debug("Cheques row {} ChequeOrPaymentDate not ISO (validator should have flagged)", r + 1);
                }
            }
            String uniqueId = cell(row, hi, "UniqueId");
            String bank = cell(row, hi, "Bank");
            BigDecimal amount;
            try { amount = new BigDecimal(cell(row, hi, "Amount")); }
            catch (NumberFormatException e) {
                log.debug("Cheques row {} dropped: Amount not numeric (validator should have flagged)", r + 1);
                continue;
            }
            String method = cell(row, hi, "Method").toUpperCase();
            ChequeRow ch = new ChequeRow(installmentNo, dueDate, chequeOrPaymentDate,
                    uniqueId.isEmpty() ? null : uniqueId,
                    bank.isEmpty() ? null : bank,
                    amount,
                    method.isEmpty() ? null : method,
                    // Changeset 210: required on a CHEQUE row by the validator.
                    ChequeMicrColumns.routing(row, hi.col(ChequeMicrColumns.ROUTING)),
                    ChequeMicrColumns.account(row, hi.col(ChequeMicrColumns.ACCOUNT)),
                    statusOrNull(cell(row, hi, "Status")));
            byKey.computeIfAbsent(leaseKey(pname, unum, email), k -> new ArrayList<>()).add(ch);
        }
        return byKey;
    }

    private static String leaseKey(String propertyName, String unitNumber, String renterEmail) {
        return propertyName.trim().toLowerCase(Locale.ROOT)
                + "|" + unitNumber.trim().toLowerCase(Locale.ROOT)
                + "|" + renterEmail.trim().toLowerCase(Locale.ROOT);
    }

    /** Cheques-sheet row, with the lease's PaymentMethod already substituted in when blank. */
    static final String BOOKING_ROUTING = "BookingDeposit_RoutingNo";
    static final String BOOKING_ACCOUNT = "BookingDeposit_AccountNo";

    record ChequeRow(int installmentNo, LocalDate dueDate, LocalDate chequeOrPaymentDate,
                             String uniqueId, String bank, BigDecimal amount, String method,
                             String routingNo, String accountNo, ChequeStatus status) {
        ChequeRow(int installmentNo, LocalDate dueDate, LocalDate chequeOrPaymentDate,
                  String uniqueId, String bank, BigDecimal amount, String method) {
            this(installmentNo, dueDate, chequeOrPaymentDate, uniqueId, bank, amount, method, null, null);
        }

        ChequeRow(int installmentNo, LocalDate dueDate, LocalDate chequeOrPaymentDate,
                  String uniqueId, String bank, BigDecimal amount, String method,
                  String routingNo, String accountNo) {
            this(installmentNo, dueDate, chequeOrPaymentDate, uniqueId, bank, amount, method, routingNo, accountNo,
                    null);
        }
    }

    /**
     * One Cheques-sheet row as a grid row.
     *
     * <p>{@code ChequeOrPaymentDate} is the date written on the instrument when the
     * sheet gives one; {@code DueDate} is the fallback, since an instalment with no
     * instrument date still matures when the schedule says. The posting date is the
     * lease's contract date, as it is for a grid the wizard generates.</p>
     *
     * <p>A cheque number only travels on a PDC row: {@code ChequeRowRules} refuses
     * one on a cash or transfer receipt, which is right — a bank transfer has a
     * reference, not a cheque number — so a sheet that put a reference in the
     * UniqueID column of a CASH row has it dropped rather than the lease refused.</p>
     */
    private ChequeRowInput chequeInput(ChequeRow ch, Lease lease, String leasePaymentMethod,
                                       ChequeCover.RowCover cover, int rentNo) {
        ChequeMode mode = chequeMode(resolvedMethod(ch.method(), leasePaymentMethod));
        LocalDate chequeDate = ch.chequeOrPaymentDate() != null ? ch.chequeOrPaymentDate() : ch.dueDate();
        String rent = "Rent - " + ChequeGenerationService.ordinal(rentNo) + " Installment";
        String narration;
        com.datagami.rentaxis.domain.entity.enums.ChequeRowKind kind;
        switch (cover.kind()) {
            case DEPOSIT -> {
                narration = coverLabels(cover.parts());
                kind = com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT;
            }
            case FEE -> {
                narration = coverLabels(cover.parts());
                kind = com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.FEE;
            }
            case MIXED -> {
                narration = rent + " | " + coverLabels(cover.parts());
                kind = com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.MIXED;
            }
            default -> {
                narration = rent;
                kind = com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.RENT;
            }
        }
        return new ChequeRowInput(
                null, null,
                lease.getContractDate(),
                mode == ChequeMode.PDC ? ch.uniqueId() : null,
                chequeDate,
                ch.bank(),
                null, null,
                ch.amount(),
                narration,
                mode, null, kind)
                .withMicr(mode == ChequeMode.PDC ? blankOrNull(ch.routingNo()) : null,
                        mode == ChequeMode.PDC ? blankOrNull(ch.accountNo()) : null);
    }

    /** The generator's labels for the charges a row pays (SD, Admin as it folds them into row 1). */
    private static String coverLabels(List<ChequeCover.Part> parts) {
        List<String> labels = new ArrayList<>();
        for (ChequeCover.Part p : parts) {
            labels.add(switch (p) {
                case DEPOSIT -> "SD";
                case ADMIN -> "Admin";
                case PARKING -> "Parking";
            });
        }
        return String.join(" | ", labels);
    }

    /**
     * {@link ChequeCover#allocate} for the sheet's rows, which are in sheet order: the
     * allocation reads them in date order (the deposit and a folded fee go on the
     * earliest), and the answer comes back in sheet order.
     */
    static List<ChequeCover.RowCover> coverByRow(List<ChequeRow> rows, ChequeCover.Match cover, ChequeCover.Terms terms) {
        List<Integer> order = byDate(rows);
        List<BigDecimal> amounts = order.stream().map(i -> rows.get(i).amount()).toList();
        List<LocalDate> dates = order.stream().map(i -> dateOf(rows.get(i))).toList();
        List<Integer> numbers = order.stream().map(i -> rows.get(i).installmentNo()).toList();
        List<ChequeCover.RowCover> sorted = ChequeCover.allocate(amounts, dates, numbers, cover, terms);
        ChequeCover.RowCover[] out = new ChequeCover.RowCover[rows.size()];
        for (int k = 0; k < order.size(); k++) out[order.get(k)] = sorted.get(k);
        return List.of(out);
    }

    /**
     * The instalment number each row's narration says. The sheet's InstallmentNo, as
     * always, when the rows pay rent alone; when some pay the deposit or a fee, the
     * rent cheques are counted among themselves in date order, so the first rent
     * cheque is the "1st Installment" even when the deposit cheque is InstallmentNo 1.
     * Zero for a deposit or fee row (its narration names the charge).
     */
    static int[] rentOrdinals(List<ChequeRow> rows, List<ChequeCover.RowCover> covers, ChequeCover.Match cover) {
        int[] out = new int[rows.size()];
        if (cover.covered().isEmpty()) {
            for (int i = 0; i < rows.size(); i++) out[i] = rows.get(i).installmentNo();
            return out;
        }
        List<Integer> order = byDate(rows);
        int n = 0;
        for (int i : order) {
            ChequeCover.Kind k = covers.get(i).kind();
            if (k == ChequeCover.Kind.RENT || k == ChequeCover.Kind.MIXED) out[i] = ++n;
        }
        return out;
    }

    /** The rows' indexes in date order (DueDate, then InstallmentNo). */
    private static List<Integer> byDate(List<ChequeRow> rows) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) order.add(i);
        order.sort(java.util.Comparator.comparing((Integer i) -> dateOf(rows.get(i)),
                java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                .thenComparingInt(i -> rows.get(i).installmentNo()));
        return order;
    }

    private static LocalDate dateOf(ChequeRow r) {
        return r.dueDate() != null ? r.dueDate() : r.chequeOrPaymentDate();
    }

    /**
     * The generated rows less the ones for charges the sheet's own rows pay. With
     * {@code includeRent = false} the generator writes one row per charged non-rent line,
     * in line order — deposit, admin fee, parking fee, as {@code lines} is built above —
     * so the rows map to the charges in that order.
     */
    static List<ChequeGenerationService.Row> notCovered(List<ChequeGenerationService.Row> generated,
                                                        ChequeCover.Match cover, ChequeCover.Terms terms) {
        if (cover == null || cover.covered().isEmpty()) return generated;
        List<ChequeCover.Part> charged = new ArrayList<>();
        for (ChequeCover.Part p : new ChequeCover.Part[]{ChequeCover.Part.DEPOSIT, ChequeCover.Part.ADMIN,
                ChequeCover.Part.PARKING}) {
            if (terms.gross(p).signum() > 0) charged.add(p);
        }
        if (charged.size() != generated.size()) {
            throw new IllegalStateException("Expected one generated row per charge " + charged + " but got "
                    + generated.size() + " — this indicates an import bug, please report it");
        }
        List<ChequeGenerationService.Row> out = new ArrayList<>();
        for (int i = 0; i < generated.size(); i++) {
            if (!cover.covered().contains(charged.get(i))) out.add(generated.get(i));
        }
        return out;
    }

    /** The validator refuses a Status it cannot read; here such a value is read as blank. */
    private static ChequeStatus statusOrNull(String raw) {
        try {
            return sheetStatus(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String blankOrNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /**
     * A Cheques-sheet row's Method: blank takes the lease's PaymentMethod, itself CHEQUE
     * when blank. The validator ({@code PortfolioImportService}) and this persist read it
     * through here alike, so a row the validator took for a transfer is never written as
     * a cheque that skipped the MICR check (review of #526).
     */
    static String resolvedMethod(String rowMethod, String leasePaymentMethod) {
        if (rowMethod != null && !rowMethod.isBlank()) return rowMethod.trim().toUpperCase(Locale.ROOT);
        return leasePaymentMethod == null || leasePaymentMethod.isBlank()
                ? "CHEQUE" : leasePaymentMethod.trim().toUpperCase(Locale.ROOT);
    }

    /** Whether a resolved Method is written as a post-dated cheque, so carries the MICR pair. */
    static boolean isPdcMethod(String resolvedMethod) {
        return chequeMode(resolvedMethod) == ChequeMode.PDC;
    }

    /** The sheet's PaymentMethod vocabulary as register modes. ONLINE is never typed in. */
    private static ChequeMode chequeMode(String method) {
        if (method == null || method.isBlank()) return ChequeMode.PDC;
        return switch (method.trim().toUpperCase(Locale.ROOT)) {
            case "CASH" -> ChequeMode.CASH;
            // ONLINE in the sheet is money that arrived electronically — a transfer
            // as far as the register is concerned (an ONLINE row is the gateway's
            // alone). As a PDC it would be paper with no number, which cannot post.
            case "BANK_TRANSFER", "TRANSFER", "ONLINE" -> ChequeMode.TRANSFER;
            default -> ChequeMode.PDC;
        };
    }

    /**
     * The row rules, run without a transaction so a violation can be reported
     * instead of thrown.
     *
     * @return the refusal, or null when every row is acceptable.
     */
    private static String rowRuleProblem(List<ChequeRowInput> rows) {
        try {
            ChequeRowRules.validateNewRows(rows, Set.of(), "cheque");
            return null;
        } catch (BusinessRuleViolationException e) {
            return e.getMessage();
        }
    }

    /** A lease line for an imported money column, named by catalogue code. */
    private static LeaseLineInput line(String code, BigDecimal gross, boolean vat,
                                       LocalDate periodStart, LocalDate periodEnd) {
        return new LeaseLineInput(null, code, gross, BigDecimal.ZERO, null, vat, null, periodStart, periodEnd);
    }

    /**
     * End-date-inclusive month count. Delegates to {@link DateMath#monthsInclusive}
     * so there is a single definition shared with the lease scheduling path.
     */
    static long monthsInclusive(LocalDate startDate, LocalDate endDate) {
        return DateMath.monthsInclusive(startDate, endDate);
    }

    private static BigDecimal parseDecimalOrZero(String s) {
        if (s == null || s.isEmpty()) return BigDecimal.ZERO;
        try { return new BigDecimal(s); }
        catch (NumberFormatException e) { return BigDecimal.ZERO; }
    }

    private static boolean parseBoolOrDefault(String s, boolean fallback) {
        if (s == null) return fallback;
        String v = s.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) return fallback;
        if (VALID_BOOLS_TRUE.contains(v)) return true;
        if (VALID_BOOLS_FALSE.contains(v)) return false;
        return fallback;
    }

    // --- Helpers ---

    /** The validator's rule (gap #82): ISO, DD/MM/YYYY, DD-MM-YYYY or an Excel date cell. */
    private static LocalDate parseDate(String value) {
        return PortfolioImportService.parseDate(value);
    }

    /**
     * 15 Dec 2026: {@link SheetCells#getCellString}, not a copy of it. The copy's
     * {@code FORMULA} branch threw on a formula whose result is an Excel error; the
     * shared reader reads such a cell as blank, and the validator has already refused
     * the workbook for it.
     */
    private String getCellString(Row row, int col) {
        return SheetCells.getCellString(row, col);
    }

    private boolean isRowEmpty(Row row) {
        for (int i = 0; i < row.getLastCellNum(); i++) {
            if (!getCellString(row, i).isEmpty()) return false;
        }
        return true;
    }

    /** Reads a cell by header name. Returns "" when the header is absent. */
    private String cell(Row row, HeaderIndex hi, String header) {
        int c = hi.col(header);
        return c < 0 ? "" : getCellString(row, c);
    }

    /**
     * Maps header names (case-insensitive, trimmed) to column indexes for a sheet.
     * Mirrors {@code PortfolioImportService.HeaderIndex} — kept duplicated rather than
     * extracted because the two services are independent and the helper is small.
     */
    static final class HeaderIndex {
        private final Map<String, Integer> byName;

        HeaderIndex(Sheet sheet) {
            Map<String, Integer> m = new HashMap<>();
            Row header = sheet.getRow(sheet.getFirstRowNum());
            if (header == null) header = sheet.getRow(0);
            if (header != null) {
                for (int c = 0; c < header.getLastCellNum(); c++) {
                    Cell cell = header.getCell(c);
                    if (cell == null) continue;
                    String v = cell.getCellType() == CellType.STRING
                            ? SheetCells.clean(cell.getStringCellValue())
                            : "";
                    if (!v.isEmpty()) m.put(v.toLowerCase(Locale.ROOT), c);
                }
            }
            this.byName = m;
        }

        /** -1 when the header isn't present (old template). */
        int col(String name) {
            Integer v = byName.get(name.toLowerCase(Locale.ROOT));
            return v == null ? -1 : v;
        }

        boolean has(String name) {
            return byName.containsKey(name.toLowerCase(Locale.ROOT));
        }
    }

    /**
     * Changeset 227 backstop: the validator refuses every row naming an archived
     * property or building; one archived between validation and persist is refused
     * here as that row's error, and the persist transaction rolls back.
     */
    private static void refuseArchived(String sheet, Integer row, String field, Property property, Building building) {
        String why = property != null && property.getArchivedAt() != null
                ? PortfolioExisting.archivedPropertySentence(property.getNameEn())
                : building != null && building.getArchivedAt() != null
                ? PortfolioExisting.archivedBuildingSentence(building.getNameEn(),
                        building.getProperty() == null ? "" : building.getProperty().getNameEn())
                : null;
        if (why != null) {
            throw new com.datagami.rentaxis.core.service.cutover.ImportRowRefusedException(
                    new ImportErrorDTO(sheet, row, field, why));
        }
    }
}
