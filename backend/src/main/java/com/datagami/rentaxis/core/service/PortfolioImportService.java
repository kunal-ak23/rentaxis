package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.cutover.ContractImportPersistService;
import com.datagami.rentaxis.core.service.cutover.ContractImportValidator;
import com.datagami.rentaxis.core.service.lease.LeaseVat;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.*;
import com.datagami.rentaxis.domain.entity.enums.*;
import com.datagami.rentaxis.domain.repository.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.scheduling.annotation.Async;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class PortfolioImportService {

    private final ImportJobRepository importJobRepository;
    private final PropertyRepository propertyRepository;
    private final RenterRepository renterRepository;
    private final com.datagami.rentaxis.domain.repository.UnitRepository unitRepository;
    private final LeaseRepository leaseRepository;
    private final PortfolioImportPersistService persistService;
    private final ContractImportValidator contractValidator;
    private final ContractImportPersistService contractPersistService;

    private static final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * Safe delete (changeset 227): the existing properties' buildings, so a row naming an
     * archived building is refused. Setter-injected so the unit tests' hand-built service
     * keeps its constructor; without it only the buildings of the loaded units are checked.
     */
    private com.datagami.rentaxis.domain.repository.BuildingRepository buildingRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBuildingRepository(com.datagami.rentaxis.domain.repository.BuildingRepository buildingRepository) {
        this.buildingRepository = buildingRepository;
    }

    /**
     * Owner, 18 Dec 2026: the Status changes a file uploaded again makes to the cheques of
     * contracts already in the system. Setter-injected so the unit tests' hand-built
     * service keeps its constructor; without it a re-upload changes no status.
     */
    private ChequeStatusReupload statusReupload;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStatusReupload(ChequeStatusReupload statusReupload) {
        this.statusReupload = statusReupload;
    }

    // --- Validation Phase (no DB writes) ---

    /**
     * Full validation pass. Returns hard errors (block import) and warnings (informational only).
     *
     * <p>A workbook carrying a {@code Contracts} sheet is an accounting-v2 cut-over
     * import (spec §10.3) and goes to {@link ContractImportValidator}: same job row,
     * same async executor, same {@link ImportErrorDTO} shape and the same polling
     * endpoint — only the sheet set and the persist target differ. There is one
     * importer, with two sheet dialects, rather than two importers.</p>
     *
     * <p>15 Dec 2026: an Excel error cell ({@code #REF!}, or a formula whose result is
     * one) anywhere the validators read is a row error naming its sheet, row and
     * column ({@link SheetCells#recordErrorCells}), never an exception.</p>
     */
    public ValidationOutcome validateAll(Workbook workbook) {
        try (SheetCells.ErrorCellRecorder cells = SheetCells.recordErrorCells()) {
            ValidationOutcome outcome = validateReading(workbook);
            return new ValidationOutcome(cells.errorsWith(outcome.errors()), outcome.warnings());
        }
    }

    private ValidationOutcome validateReading(Workbook workbook) {
        if (ContractImportValidator.isV2Workbook(workbook)) {
            return withParkingSheet(workbook, contractValidator.validate(workbook));
        }
        List<ImportErrorDTO> errors = new ArrayList<>();
        List<ImportErrorDTO> warnings = new ArrayList<>();

        Sheet propertiesSheet = workbook.getSheet("Properties");
        Sheet unitsSheet = workbook.getSheet("Units");
        // Break-it R4 ops4 F1: Tenants / Tenancy Contracts (the dialog's and the
        // template's names) or the older Renters / Leases.
        Sheet rentersSheet = PortfolioSheets.tenants(workbook);
        Sheet leasesSheet = PortfolioSheets.contracts(workbook);

        if (propertiesSheet == null) errors.add(ImportErrorDTO.file("Properties", "Sheet", "Sheet 'Properties' is missing"));
        if (unitsSheet == null) errors.add(ImportErrorDTO.file("Units", "Sheet", "Sheet 'Units' is missing"));
        if (rentersSheet == null) errors.add(ImportErrorDTO.file(PortfolioSheets.TENANTS, "Sheet",
                PortfolioSheets.missing(PortfolioSheets.TENANTS, PortfolioSheets.TENANTS_OLD)));
        if (leasesSheet == null) errors.add(ImportErrorDTO.file(PortfolioSheets.CONTRACTS, "Sheet",
                PortfolioSheets.missing(PortfolioSheets.CONTRACTS, PortfolioSheets.CONTRACTS_OLD)));

        if (!errors.isEmpty()) return new ValidationOutcome(errors, warnings);

        // Collect data for cross-sheet validation
        Set<String> propertyNames = new HashSet<>();
        Map<String, Set<String>> unitsByProperty = new HashMap<>(); // propertyName -> set of "buildingName|unitNumber" composite keys
        Set<String> renterEmails = new HashSet<>();
        Map<String, String> renterNames = new HashMap<>(); // lower-cased email -> the sheet's Name
        Map<String, Integer> renterRows = new HashMap<>();
        Map<String, LeaseRowSummary> leaseIndex = new LinkedHashMap<>();

        // 7 Dec 2026 meeting: what the organisation already holds of the properties this
        // sheet names — used, not refused (PortfolioExisting).
        // 15 Dec 2026: and the properties only the Units / Contracts / Cheques rows name,
        // which the organisation may already have (knownProperty).
        PortfolioExisting existing = PortfolioExisting.load(TenantContextHolder.getTenantId(),
                propertyRepository, unitRepository, PortfolioSheets.referencedPropertyNames(workbook));
        existing.withBuildings(buildingRepository);
        Set<String> reusedOffSheet = new HashSet<>();

        // Validate Properties sheet
        validatePropertiesSheet(propertiesSheet, errors, warnings, propertyNames, existing);

        // Validate Units sheet
        validateUnitsSheet(unitsSheet, errors, warnings, propertyNames, unitsByProperty, existing, reusedOffSheet);

        // Validate Renters sheet
        validateRentersSheet(rentersSheet, errors, renterEmails, renterNames, renterRows);
        existingRenters(existing, renterNames, renterRows, errors, warnings);

        // Validate Leases sheet (cross-sheet refs)
        validateLeasesSheet(leasesSheet, errors, warnings, propertyNames, unitsByProperty, renterEmails, leaseIndex,
                commercialProperties(propertiesSheet, existing, PortfolioSheets.referencedPropertyNames(workbook)),
                existing, reusedOffSheet);

        // Validate optional Cheques sheet against the lease index
        Sheet chequesSheet = workbook.getSheet("Cheques");
        if (chequesSheet != null) {
            validateChequesSheet(chequesSheet, leaseIndex, errors, warnings);
            // Owner, 18 Dec 2026: a Status the import will not apply to a cheque already in
            // the system (cleared, bounced, backwards, locked…) is a warning on its row.
            if (statusReupload != null) {
                for (ChequeStatusReupload.Decision d
                        : statusReupload.decide(workbook, TenantContextHolder.getTenantId()).values()) {
                    if (d.warns()) warnings.add(ImportErrorDTO.warning(d.sheet(), d.row(), "Status", d.message()));
                }
            }
        }

        // Optional Parking sheet (changeset 175)
        validateParkingSheet(workbook, errors);

        PortfolioSheets.relabel(errors, rentersSheet, leasesSheet);
        PortfolioSheets.relabel(warnings, rentersSheet, leasesSheet);
        return new ValidationOutcome(errors, warnings);
    }

    /**
     * Errors block the import; warnings never do. Everything in {@code warnings} is
     * stamped {@link ImportErrorDTO.Severity#WARNING} here (15 Dec 2026): a warning
     * built with the four-argument constructor defaulted to ERROR, was stored that way
     * in the job's result, and read to the client as an error.
     */
    public record ValidationOutcome(List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings) {
        public ValidationOutcome {
            ImportErrorDTO.markWarnings(warnings);
        }
    }

    private ParkingSheetResolver parkingSheetResolver;

    /** Setter-injected: the hand-built instances in the unit tests need no new argument (and skip the Parking sheet). */
    @org.springframework.beans.factory.annotation.Autowired
    public void setParkingSheetResolver(ParkingSheetResolver parkingSheetResolver) {
        this.parkingSheetResolver = parkingSheetResolver;
    }

    /** The cut-over validator's outcome with the Parking sheet's rows checked as well. */
    ValidationOutcome withParkingSheet(Workbook workbook, ValidationOutcome outcome) {
        if (PortfolioSheets.parking(workbook) == null) return outcome;
        List<ImportErrorDTO> errors = new ArrayList<>(outcome.errors());
        validateParkingSheet(workbook, errors);
        return new ValidationOutcome(errors, outcome.warnings());
    }

    /**
     * Attached parking (changeset 175): the optional Parking sheet, in either
     * dialect. Every row's property, building and unit must be on this workbook or
     * already in the organisation; a BayNumber may appear once per property; an
     * existing bay a row would attach must have no booking reaching today or later.
     * Skipped while a mandatory sheet is missing — that error is the one to read.
     * The database half runs in {@link ParkingSheetResolver}'s read-only transaction,
     * tenant-scoped (this runs on the import executor's thread).
     */
    private void validateParkingSheet(Workbook workbook, List<ImportErrorDTO> errors) {
        Sheet sheet = PortfolioSheets.parking(workbook);
        if (sheet == null || parkingSheetResolver == null) return;
        if (workbook.getSheet("Properties") == null || workbook.getSheet("Units") == null) return;
        List<ParkingSheet.Row> rows = ParkingSheet.read(sheet, errors);
        if (rows.isEmpty()) return;
        parkingSheetResolver.resolve(rows, ParkingSheet.SheetPlaces.of(workbook),
                TenantContextHolder.getTenantId(), errors);
    }

    /** Summary of a Leases row, captured during validation, used by the Cheques-sheet checks. */
    record LeaseRowSummary(String paymentMethod, BigDecimal totalRent,
                           LocalDate startDate, LocalDate endDate,
                           BigDecimal monthlyRent, long months, boolean rentVat,
                           BigDecimal deposit, String label, int leaseRow,
                           ChequeCover.Terms terms, boolean depositMethodBlank,
                           boolean posts, LocalDate bookingDate, BigDecimal bookingAmount) {
        LeaseRowSummary(String paymentMethod, BigDecimal totalRent, LocalDate startDate, LocalDate endDate,
                        BigDecimal monthlyRent, long months, boolean rentVat, BigDecimal deposit, String label,
                        int leaseRow, ChequeCover.Terms terms, boolean depositMethodBlank) {
            this(paymentMethod, totalRent, startDate, endDate, monthlyRent, months, rentVat, deposit, label, leaseRow,
                    terms, depositMethodBlank, false, null, null);
        }

        LeaseRowSummary(String paymentMethod, BigDecimal totalRent, LocalDate startDate, LocalDate endDate) {
            this(paymentMethod, totalRent, startDate, endDate, null, 0, false);
        }

        LeaseRowSummary(String paymentMethod, BigDecimal totalRent, LocalDate startDate, LocalDate endDate,
                        BigDecimal monthlyRent, long months, boolean rentVat) {
            this(paymentMethod, totalRent, startDate, endDate, monthlyRent, months, rentVat, null, null, 0,
                    ChequeCover.Terms.rentOnly(monthlyRent == null ? totalRent : null, monthlyRent, months, rentVat),
                    true);
        }

        /** "unit 101 / ahmed@email.com (Leases row 2)", or "this lease" for a summary built without one. */
        String describe() {
            if (label == null) return "this lease";
            return leaseRow > 0 ? label + " (Leases row " + leaseRow + ")" : label;
        }
    }

    /**
     * Lower-cased names of the sheet's COMMERCIAL properties — where
     * RentVatApplicable defaults to true, as the persist phase reads it.
     */
    private Set<String> commercialProperties(Sheet sheet, PortfolioExisting existing, Set<String> referenced) {
        Set<String> out = new HashSet<>();
        // 15 Dec 2026: an existing property named only on the Units / Contracts rows.
        for (String name : referenced) {
            Property held = existing.property(name);
            if (held != null && held.getType() == PropertyType.COMMERCIAL) out.add(name.toLowerCase());
        }
        for (int i = 1; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row == null || isRowEmpty(row)) continue;
            // An existing property's own type, not the row's: the persist phase reads the
            // property it uses, and the sheet's fields for it are ignored (7 Dec 2026).
            Property held = existing.property(getCellString(row, 0));
            if (held != null) {
                if (held.getType() == PropertyType.COMMERCIAL) out.add(getCellString(row, 0).toLowerCase());
                continue;
            }
            if ("COMMERCIAL".equals(getCellString(row, 4).trim().toUpperCase().replace(" ", "_"))) {
                out.add(getCellString(row, 0).toLowerCase());
            }
        }
        return out;
    }

    /**
     * 15 Dec 2026: whether a Units or Tenancy Contracts row's property is one the import
     * knows. On the Properties sheet, it is; otherwise the organisation's one property
     * of that name (case ignored; tenant-scoped through {@link PortfolioExisting}) is
     * used, with the same reassuring warning a Properties row gets, once per property.
     * A property that is on neither is refused, and so is a name two of the
     * organisation's properties share.
     */
    private static boolean knownProperty(String sheet, int rowNum, String propertyName, Set<String> propertyNames,
                                         PortfolioExisting existing, Set<String> reusedOffSheet,
                                         List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings) {
        String archived = existing.archivedProblem(propertyName, null);
        if (archived != null) {
            // Changeset 227: every row naming an archived property is refused, so a
            // partial import drops it rather than writing into a hidden property.
            errors.add(new ImportErrorDTO(sheet, rowNum, "PropertyName", archived));
            return false;
        }
        if (propertyNames.contains(propertyName)) return true;
        int named = existing.propertiesNamed(propertyName);
        if (named > 1) {
            errors.add(new ImportErrorDTO(sheet, rowNum, "PropertyName", named
                    + " properties of this organisation are named '" + propertyName + "', so the sheet cannot say which"
                    + " one it adds to. Rename one of them first."));
            return false;
        }
        Property held = existing.property(propertyName);
        if (held == null) {
            errors.add(new ImportErrorDTO(sheet, rowNum, "PropertyName", notOnSheet(propertyName)));
            return false;
        }
        propertyNames.add(propertyName);
        if (reusedOffSheet.add(propertyName.trim().toLowerCase(Locale.ROOT))) {
            warnings.add(ImportErrorDTO.warning(sheet, rowNum, "PropertyName",
                    com.datagami.rentaxis.core.service.importpreview.ImportPlan.reusedProperty(held.getNameEn())));
        }
        return true;
    }

    /** A property neither on the Properties sheet nor in the organisation. */
    static String notOnSheet(String propertyName) {
        return "Property '" + propertyName + "' is not on the Properties sheet and does not exist yet."
                + " Add it to the Properties sheet.";
    }

    private void validatePropertiesSheet(Sheet sheet, List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings,
                                         Set<String> propertyNames, PortfolioExisting existing) {
        Set<String> validEmirates = Arrays.stream(Emirate.values()).map(Enum::name).collect(Collectors.toSet());
        Set<String> validTypes = Arrays.stream(PropertyType.values()).map(Enum::name).collect(Collectors.toSet());

        for (int i = 1; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row == null || isRowEmpty(row)) continue;
            int rowNum = i + 1; // 1-based for user display

            String nameEn = getCellString(row, 0);
            String emirate = getCellString(row, 2);
            String type = getCellString(row, 4);

            if (nameEn.isEmpty()) {
                errors.add(new ImportErrorDTO("Properties", rowNum, "PropertyName", "Property name is required"));
            } else if (!propertyNames.add(nameEn)) {
                errors.add(new ImportErrorDTO("Properties", rowNum, "PropertyName", "Duplicate property name: " + nameEn));
            } else if (existing.propertiesNamed(nameEn) > 1) {
                errors.add(new ImportErrorDTO("Properties", rowNum, "PropertyName", existing.propertiesNamed(nameEn)
                        + " properties of this organisation are named '" + nameEn + "', so the sheet cannot say which"
                        + " one it adds to. Rename one of them first."));
                continue;
            } else if (existing.archivedProblem(nameEn, null) != null) {
                // Changeset 227: an archived property is neither reused nor duplicated.
                errors.add(new ImportErrorDTO("Properties", rowNum, "PropertyName", existing.archivedProblem(nameEn, null)));
                continue;
            } else if (existing.property(nameEn) != null) {
                // 7 Dec 2026 meeting: used, not refused. Its own fields are not touched, so
                // its Emirate and Type need not be on the row at all.
                warnings.add(ImportErrorDTO.warning("Properties", rowNum, "PropertyName",
                        com.datagami.rentaxis.core.service.importpreview.ImportPlan.reusedProperty(
                                existing.property(nameEn).getNameEn())));
                continue;
            }

            if (emirate.isEmpty()) {
                errors.add(new ImportErrorDTO("Properties", rowNum, "Emirate", "Emirate is required"));
            } else if (!validEmirates.contains(emirate.toUpperCase())) {
                errors.add(new ImportErrorDTO("Properties", rowNum, "Emirate", "Invalid emirate: " + emirate + ". Valid: " + validEmirates));
            }

            if (type.isEmpty()) {
                errors.add(new ImportErrorDTO("Properties", rowNum, "Type", "Type is required"));
            } else if (!validTypes.contains(type.toUpperCase())) {
                errors.add(new ImportErrorDTO("Properties", rowNum, "Type", "Invalid type: " + type + ". Valid: " + validTypes));
            }
        }
    }

    private void validateUnitsSheet(Sheet sheet, List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings,
                                    Set<String> propertyNames, Map<String, Set<String>> unitsByProperty,
                                    PortfolioExisting existing, Set<String> reusedOffSheet) {
        Set<String> seenDewa = new HashSet<>();
        Map<String, Integer> dewaRows = new LinkedHashMap<>();
        Map<Integer, UUID> reusedUnitByRow = new HashMap<>();
        Map<Integer, com.datagami.rentaxis.domain.entity.Unit> reusedUnits = new LinkedHashMap<>();
        // Changeset 209: columns by header (Size / SizeSqft, AreaUnit), old templates unchanged.
        UnitsSheetColumns cols = UnitsSheetColumns.of(sheet);

        for (int i = 1; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row == null || isRowEmpty(row)) continue;
            int rowNum = i + 1;

            UnitsSheetColumns.Cells c = cols.read(row);
            String propertyName = c.property();
            String buildingName = c.building();
            String unitNumber = c.unitNumber();
            String unitType = c.unitType();
            String expectedRent = c.expectedRent();
            String dewaPremiseNo = c.dewa();

            if (propertyName.isEmpty()) {
                errors.add(new ImportErrorDTO("Units", rowNum, "PropertyName", "Property name is required"));
            } else {
                if (knownProperty("Units", rowNum, propertyName, propertyNames, existing, reusedOffSheet, errors, warnings)
                        && !buildingName.isEmpty() && existing.archivedProblem(propertyName, buildingName) != null) {
                    errors.add(new ImportErrorDTO("Units", rowNum, "BuildingName",
                            existing.archivedProblem(propertyName, buildingName)));
                }
            }

            if (unitNumber.isEmpty()) {
                errors.add(new ImportErrorDTO("Units", rowNum, "UnitNumber", "Unit number is required"));
            } else if (!propertyName.isEmpty()) {
                // Composite key: buildingName|unitNumber — allows same unit number in different buildings
                // Lowercase both so casing differences across sheets don't cause false mismatches
                // Break-it R3 ops3 F1: the unit number compared the way Add Unit compares it.
                String compositeKey = buildingName.toLowerCase() + "|" + UnitRules.normalise(unitNumber);
                Set<String> units = unitsByProperty.computeIfAbsent(propertyName.toLowerCase(), k -> new HashSet<>());
                if (!units.add(compositeKey)) {
                    errors.add(new ImportErrorDTO("Units", rowNum, "UnitNumber", "Duplicate unit number '" + unitNumber + "' in building '" + buildingName + "' of property '" + propertyName + "'"));
                } else {
                    com.datagami.rentaxis.domain.entity.Unit held = existing.unit(propertyName, buildingName, unitNumber);
                    if (held != null) {
                        // 7 Dec 2026 meeting: the same unit, used rather than duplicated.
                        reusedUnitByRow.put(rowNum, held.getId());
                        reusedUnits.put(rowNum, held);
                        warnings.add(ImportErrorDTO.warning("Units", rowNum, "UnitNumber",
                                com.datagami.rentaxis.core.service.importpreview.ImportPlan.reusedUnit(held.getUnitNumber())));
                    }
                }
            }

            if (!unitType.isEmpty() && UnitType.parseOrNull(unitType) == null) {
                errors.add(new ImportErrorDTO("Units", rowNum, "UnitType", UnitType.invalidMessage(unitType)));
            }

            // Size and AreaUnit (changeset 209): numeric, positive, and the square feet it
            // comes to within what size_sqft holds.
            cols.sizeSqft(c, "Units", rowNum, errors);

            java.math.BigDecimal rent = null;
            if (!expectedRent.isEmpty()) {
                try { rent = new java.math.BigDecimal(expectedRent.trim()); } catch (NumberFormatException e) {
                    errors.add(new ImportErrorDTO("Units", rowNum, "ExpectedRent", "Expected rent must be numeric"));
                }
            }

            // Break-it R3 ops3 F2: the field rules Add Unit applies (negative, 3 decimals, too large).
            if (!unitNumber.isEmpty() && UnitRules.numberProblem(unitNumber) != null) {
                errors.add(new ImportErrorDTO("Units", rowNum, "UnitNumber", UnitRules.numberProblem(unitNumber)));
            }
            if (UnitRules.rentProblem(rent) != null) {
                errors.add(new ImportErrorDTO("Units", rowNum, "ExpectedRent", UnitRules.rentProblem(rent)));
            }
            UnitRules.dewaProblem(dewaPremiseNo).ifPresent(msg ->
                    errors.add(new ImportErrorDTO("Units", rowNum, "DewaPremiseNo", msg)));
            String dewaKey = UnitRules.normaliseDewa(dewaPremiseNo);
            if (dewaKey != null && UnitRules.dewaProblem(dewaKey).isEmpty() && !seenDewa.add(dewaKey)) {
                errors.add(new ImportErrorDTO("Units", rowNum, "DewaPremiseNo",
                        "DEWA premise number " + dewaKey + " is listed twice on this sheet"));
            }
            if (dewaKey != null && UnitRules.dewaProblem(dewaKey).isEmpty()) dewaRows.putIfAbsent(dewaKey, rowNum);
        }
        flagDewaAlreadyHeld(dewaRows, reusedUnitByRow, errors);
        flagStatusWithoutContract(reusedUnits, existing, warnings);
    }

    /**
     * PR #524 review: an existing unit the sheet reuses that is marked OCCUPIED or
     * MAINTENANCE (anything but VACANT) yet has no open contract ({@link PortfolioExisting#OPEN})
     * gets a row warning naming it and its status. It is not refused: the status may be
     * stale, or the unit really under maintenance, and the person importing can tell.
     */
    private void flagStatusWithoutContract(Map<Integer, com.datagami.rentaxis.domain.entity.Unit> reusedUnits,
                                           PortfolioExisting existing, List<ImportErrorDTO> warnings) {
        Map<Integer, com.datagami.rentaxis.domain.entity.Unit> notVacant = new LinkedHashMap<>();
        reusedUnits.forEach((row, u) -> {
            if (u.getId() != null && u.getStatus() != null && u.getStatus() != UnitStatus.VACANT) notVacant.put(row, u);
        });
        if (notVacant.isEmpty()) return;
        Map<UUID, List<Lease>> open = existing.openLeases(leaseRepository,
                notVacant.values().stream().map(com.datagami.rentaxis.domain.entity.Unit::getId).collect(Collectors.toSet()));
        notVacant.forEach((row, u) -> {
            if (!open.getOrDefault(u.getId(), List.of()).isEmpty()) return;
            String property = u.getProperty() == null ? "" : " of '" + u.getProperty().getNameEn() + "'";
            warnings.add(new ImportErrorDTO("Units", row, "UnitNumber", "Existing unit " + u.getUnitNumber()
                    + property + " is marked " + u.getStatus() + " but has no open contract."
                    + " It is used as it is; check its status"));
        });
    }

    /**
     * One tenant-scoped query for every DEWA number on the Units sheet: a number already on a unit is a row error —
     * unless that unit is the very one the row uses (an existing unit re-listed; its number is not changed).
     */
    private void flagDewaAlreadyHeld(Map<String, Integer> dewaRows, Map<Integer, UUID> reusedUnitByRow,
                                     List<ImportErrorDTO> errors) {
        if (dewaRows.isEmpty()) return;
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("Units validation ran without a tenant context; refusing to run unscoped queries");
        }
        for (com.datagami.rentaxis.domain.entity.Unit held
                : unitRepository.findByTenantIdAndDewaPremiseNumberIn(tenantId, dewaRows.keySet())) {
            Integer row = dewaRows.get(held.getDewaPremiseNumber());
            if (row == null) continue;
            if (held.getId() != null && held.getId().equals(reusedUnitByRow.get(row))) continue;
            errors.add(new ImportErrorDTO("Units", row, "DewaPremiseNo",
                    "DEWA premise number " + held.getDewaPremiseNumber() + " is already on unit "
                            + held.getUnitNumber() + " of " + held.getProperty().getNameEn()));
        }
    }

    private void validateRentersSheet(Sheet sheet, List<ImportErrorDTO> errors, Set<String> renterEmails,
                                      Map<String, String> renterNames, Map<String, Integer> renterRows) {
        for (int i = 1; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row == null || isRowEmpty(row)) continue;
            int rowNum = i + 1;

            String name = getCellString(row, 0);
            String email = getCellString(row, 2);

            if (name.isEmpty()) {
                errors.add(new ImportErrorDTO("Renters", rowNum, "Name", "Renter name is required"));
            }

            if (email.isEmpty()) {
                errors.add(new ImportErrorDTO("Renters", rowNum, "Email", "Email is required"));
            } else if (!email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
                errors.add(new ImportErrorDTO("Renters", rowNum, "Email", "Invalid email format: " + email));
            } else if (!renterEmails.add(email.toLowerCase())) {
                errors.add(new ImportErrorDTO("Renters", rowNum, "Email", "Duplicate email: " + email));
            } else {
                renterNames.put(email.trim().toLowerCase(Locale.ROOT), name);
                renterRows.put(email.trim().toLowerCase(Locale.ROOT), rowNum);
            }
            // Client request 2026-10-29: a tenant needs a mobile, in the import as on the form.
            String phone = com.datagami.rentaxis.core.util.PhoneNumbers.forTenant(getCellString(row, 3));
            if (phone == null) {
                errors.add(new ImportErrorDTO("Renters", rowNum, "Phone", "Mobile is required"));
            } else if (!com.datagami.rentaxis.core.util.PhoneNumbers.isPlausible(phone)) {
                errors.add(new ImportErrorDTO("Renters", rowNum, "Phone",
                        com.datagami.rentaxis.core.util.PhoneNumbers.LENIENT_MESSAGE));
            }
        }
    }

    private void validateLeasesSheet(Sheet sheet, List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings,
                                     Set<String> propertyNames, Map<String, Set<String>> unitsByProperty,
                                     Set<String> renterEmails,
                                     Map<String, LeaseRowSummary> leaseIndex,
                                     Set<String> commercialProperties,
                                     PortfolioExisting existing, Set<String> reusedOffSheet) {
        SheetCells.HeaderIndex hi = new SheetCells.HeaderIndex(sheet);
        ContractClashes clashes = new ContractClashes(existing, sheet, hi);

        for (int i = 1; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row == null || isRowEmpty(row)) continue;
            int rowNum = i + 1;
            if (PortfolioSheets.vacantContract(row, hi)) {
                warnings.add(ImportErrorDTO.warning("Leases", rowNum, "RenterEmail", PortfolioSheets.VACANT_CONTRACT));
                continue;
            }

            String propertyName = cell(row, hi, "PropertyName");
            String buildingName = cell(row, hi, "BuildingName");
            String unitNumber = cell(row, hi, "UnitNumber");
            String renterEmail = cell(row, hi, "RenterEmail");
            String startDateStr = cell(row, hi, "StartDate");
            String endDateStr = cell(row, hi, "EndDate");
            String rentAmountStr = cell(row, hi, "RentAmount");
            String depositStr = cell(row, hi, "DepositAmount");
            String paymentTermsStr = cell(row, hi, "PaymentTerms");
            String paymentMethod = cell(row, hi, "PaymentMethod");

            // Cross-sheet: property+unit
            if (propertyName.isEmpty()) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "PropertyName", "Property name is required"));
            } else {
                if (knownProperty("Leases", rowNum, propertyName, propertyNames, existing, reusedOffSheet, errors, warnings)
                        && !buildingName.isEmpty() && existing.archivedProblem(propertyName, buildingName) != null) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "BuildingName",
                            existing.archivedProblem(propertyName, buildingName)));
                }
            }

            if (unitNumber.isEmpty()) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "UnitNumber", "Unit number is required"));
            } else if (!propertyName.isEmpty()) {
                // Use composite key buildingName|unitNumber to match units validation
                // Break-it R3 ops3 F1: the unit number compared the way Add Unit compares it.
                String compositeKey = buildingName.toLowerCase() + "|" + UnitRules.normalise(unitNumber);
                Set<String> units = unitsByProperty.getOrDefault(propertyName.toLowerCase(), Collections.emptySet());
                if (!units.contains(compositeKey)) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "UnitNumber",
                            "Unit '" + unitNumber + "' in building '" + buildingName + "' not found in property '" + propertyName +
                            "' on Units sheet. Ensure BuildingName matches the Units sheet (leave blank if unit has no building)."));
                }
            }

            // Cross-sheet: renter email
            if (renterEmail.isEmpty()) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "RenterEmail", "Renter email is required"));
            } else if (!renterEmails.contains(renterEmail.toLowerCase())) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "RenterEmail", "Renter email '" + renterEmail + "' not found in Renters sheet"));
            }

            // Dates
            LocalDate startDate = null;
            LocalDate endDate = null;
            if (startDateStr.isEmpty()) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "StartDate", "Start date is required"));
            } else {
                startDate = parseDate(startDateStr);
                if (startDate == null) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "StartDate", DATE_HELP));
                } else {
                    SheetCells.warnIfAmbiguousDate(startDateStr, "Leases", rowNum, "StartDate", warnings);
                }
                if (startDate != null && !com.datagami.rentaxis.core.service.ledger.PostingService.isNumberable(startDate)) {
                    // Break-it R2 money2 review N2: the posted contract would be refused later.
                    errors.add(new ImportErrorDTO("Leases", rowNum, "StartDate",
                            com.datagami.rentaxis.core.service.ledger.PostingService.outOfRangeSentence("StartDate", startDate)));
                }
            }
            if (endDateStr.isEmpty()) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "EndDate", "End date is required"));
            } else {
                endDate = parseDate(endDateStr);
                if (endDate == null) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "EndDate", DATE_HELP));
                } else {
                    SheetCells.warnIfAmbiguousDate(endDateStr, "Leases", rowNum, "EndDate", warnings);
                }
                if (endDate != null && !com.datagami.rentaxis.core.service.ledger.PostingService.isNumberable(endDate)) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "EndDate",
                            com.datagami.rentaxis.core.service.ledger.PostingService.outOfRangeSentence("EndDate", endDate)));
                }
            }
            if (startDate != null && endDate != null && !endDate.isAfter(startDate)) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "EndDate", "End date must be after start date"));
            }
            // 7 Dec 2026 meeting: one contract per unit at a time — against the leases the
            // unit already has, and against the sheet's own earlier rows.
            // A row that is a contract already in the system is skipped (the file uploaded
            // again): nothing of it posts, so none of its cheques is taken by date.
            boolean alreadyThere = false;
            if (startDate != null && endDate != null && endDate.isAfter(startDate) && !unitNumber.isEmpty()
                    && propertyNames.contains(propertyName)) {
                alreadyThere = clashes.check(rowNum, propertyName, buildingName, unitNumber, renterEmail, startDate,
                        endDate, errors, warnings);
            }
            // Break round 1: the same 50-year cap as the wizard and LeaseService.
            String tooLong = LeaseService.termTooLongMessage(startDate, endDate);
            if (tooLong != null) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "EndDate", tooLong));
            }

            // Rent xor: exactly one of RentAmount or MonthlyRent must be set.
            String monthlyRentStr = cell(row, hi, "MonthlyRent");
            if (!rentAmountStr.isEmpty() && !monthlyRentStr.isEmpty()) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "RentAmount",
                        "Exactly one of RentAmount or MonthlyRent must be set, not both"));
            } else if (rentAmountStr.isEmpty() && monthlyRentStr.isEmpty()) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "RentAmount",
                        "Exactly one of RentAmount or MonthlyRent must be set"));
            } else if (!rentAmountStr.isEmpty()) {
                try { Double.parseDouble(rentAmountStr); } catch (NumberFormatException e) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "RentAmount", "Rent amount must be numeric"));
                }
            } else {
                try { Double.parseDouble(monthlyRentStr); } catch (NumberFormatException e) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "MonthlyRent", "Monthly rent must be numeric"));
                }
            }

            // Deposit amount
            if (!depositStr.isEmpty()) {
                try { Double.parseDouble(depositStr); } catch (NumberFormatException e) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "DepositAmount", "Deposit amount must be numeric"));
                }
            }

            // Payment terms
            if (!paymentTermsStr.isEmpty()) {
                try { Integer.parseInt(paymentTermsStr); } catch (NumberFormatException e) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "PaymentTerms", "Payment terms must be a whole number (e.g. 12 for monthly installments)"));
                }
            }

            // Payment method
            if (!paymentMethod.isEmpty() && !VALID_PAYMENT_METHODS.contains(paymentMethod.toUpperCase())) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "PaymentMethod", "Invalid payment method: " + paymentMethod + ". Valid: " + VALID_PAYMENT_METHODS));
            }

            // ---- Lease-agreement extension columns (added 2026-05-02) ----

            String depositPaymentMethod = cell(row, hi, "DepositPaymentMethod");
            if (!depositPaymentMethod.isEmpty() && !VALID_PAYMENT_METHODS.contains(depositPaymentMethod.toUpperCase())) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "DepositPaymentMethod",
                        "Invalid deposit payment method: " + depositPaymentMethod + ". Valid: " + VALID_PAYMENT_METHODS));
            }

            // Status
            String status = cell(row, hi, "Status").toUpperCase();
            if (!status.isEmpty() && !"ACTIVE".equals(status) && !"DRAFT".equals(status)) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "Status", "Status must be ACTIVE or DRAFT"));
            }

            // VAT toggles. Client report, 15 Dec 2026: a figure typed in one (the contract
            // total landed in RentVatApplicable) refused the whole contract. The persist
            // has always read such a value as blank — the property type's default — so the
            // row now says so, as a warning, and goes through (coordinator ruling: never
            // an error, RentVatApplicable included).
            boolean commercialRow = commercialProperties.contains(propertyName.toLowerCase());
            for (String h : VAT_TOGGLE_HEADERS) {
                String v = cell(row, hi, h);
                if (ChequeCover.notABoolean(v)) {
                    warnings.add(ImportErrorDTO.warning("Leases", rowNum, h,
                            ChequeCover.ignoredSentence(h, v, commercialRow)));
                }
            }

            // Numeric ≥ 0 charges
            for (String h : new String[]{"AdminFee", "ParkingRemoteFee"}) {
                String v = cell(row, hi, h);
                if (v.isEmpty()) continue;
                try {
                    BigDecimal n = new BigDecimal(v);
                    if (n.signum() < 0) {
                        errors.add(new ImportErrorDTO("Leases", rowNum, h, h + " cannot be negative"));
                    }
                } catch (NumberFormatException e) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, h, h + " must be a number"));
                }
            }

            // AgreementDate
            String agreementDate = cell(row, hi, "AgreementDate");
            if (!agreementDate.isEmpty()) {
                if (parseDate(agreementDate) == null) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "AgreementDate", "AgreementDate: " + DATE_HELP));
                } else {
                    SheetCells.warnIfAmbiguousDate(agreementDate, "Leases", rowNum, "AgreementDate", warnings);
                }
            }

            // BookingDeposit_* — all-or-nothing; amount > 0 if any set.
            String bdAmt = cell(row, hi, "BookingDeposit_Amount");
            String bdNum = cell(row, hi, "BookingDeposit_Number");
            String bdDate = cell(row, hi, "BookingDeposit_Date");
            String bdBank = cell(row, hi, "BookingDeposit_Bank");
            boolean anyBd = !(bdAmt.isEmpty() && bdNum.isEmpty() && bdDate.isEmpty() && bdBank.isEmpty());
            boolean allBd = !bdAmt.isEmpty() && !bdNum.isEmpty() && !bdDate.isEmpty() && !bdBank.isEmpty();
            if (anyBd && !allBd) {
                errors.add(new ImportErrorDTO("Leases", rowNum, "BookingDeposit_Amount",
                        "All four BookingDeposit_* columns must be set together"));
            }
            if (!bdAmt.isEmpty()) {
                try {
                    BigDecimal n = new BigDecimal(bdAmt);
                    if (n.signum() <= 0) {
                        errors.add(new ImportErrorDTO("Leases", rowNum, "BookingDeposit_Amount",
                                "BookingDeposit_Amount must be > 0"));
                    }
                } catch (NumberFormatException e) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "BookingDeposit_Amount",
                            "BookingDeposit_Amount must be a number"));
                }
            }
            if (!bdDate.isEmpty()) {
                if (parseDate(bdDate) == null) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "BookingDeposit_Date",
                            "BookingDeposit_Date: " + DATE_HELP));
                } else {
                    SheetCells.warnIfAmbiguousDate(bdDate, "Leases", rowNum, "BookingDeposit_Date", warnings);
                }
            }
            // Changeset 210: the booking deposit is a cheque too, so it carries the MICR
            // line's routing and account numbers.
            if (allBd) {
                ChequeMicrColumns.validate(row, hi, "Leases", rowNum, PortfolioImportPersistService.BOOKING_ROUTING,
                        PortfolioImportPersistService.BOOKING_ACCOUNT, errors);
            }

            // Populate leaseIndex for downstream Cheques-sheet validation when this row
            // has parseable dates and at least one rent value. Rows that are too broken
            // to summarize will already have errors logged above.
            if (startDate != null && endDate != null && endDate.isAfter(startDate)) {
                BigDecimal totalRent = computeTotalRentOrNull(rentAmountStr, monthlyRentStr, startDate, endDate);
                if (totalRent != null) {
                    String key = leaseKey(propertyName, unitNumber, renterEmail);
                    String method = paymentMethod.isEmpty() ? "CHEQUE" : paymentMethod.toUpperCase();
                    // The persist phase's reading of RentVatApplicable: blank takes the
                    // property's default (COMMERCIAL = VAT on rent).
                    String vatCell = cell(row, hi, "RentVatApplicable");
                    boolean rentVat = ChequeCover.boolOr(vatCell, commercialRow);
                    BigDecimal monthly = null;
                    if (!monthlyRentStr.isEmpty()) {
                        try { monthly = new BigDecimal(monthlyRentStr); } catch (NumberFormatException ignored) { }
                    }
                    BigDecimal deposit = null;
                    if (!depositStr.isEmpty()) {
                        try { deposit = new BigDecimal(depositStr); } catch (NumberFormatException ignored) { }
                    }
                    long months = PortfolioImportPersistService.monthsInclusive(startDate, endDate);
                    // The persist's own reading of the row's money (PortfolioImportPersistService),
                    // so the sheet is checked against the lines the contract will carry.
                    ChequeCover.Terms terms = new ChequeCover.Terms(
                            monthly == null ? totalRent : null, monthly, months, rentVat,
                            deposit, depositPaymentMethod.isEmpty() || "CHEQUE".equalsIgnoreCase(depositPaymentMethod),
                            decimalOrNull(cell(row, hi, "AdminFee")),
                            ChequeCover.boolOr(cell(row, hi, "AdminFeeVatApplicable"), commercialRow),
                            decimalOrNull(cell(row, hi, "ParkingRemoteFee")),
                            ChequeCover.boolOr(cell(row, hi, "ParkingRemoteVatApplicable"), commercialRow));
                    leaseIndex.put(key, new LeaseRowSummary(method, totalRent, startDate, endDate, monthly,
                            months, rentVat, deposit, "unit " + unitNumber + " / " + renterEmail, rowNum,
                            terms, depositPaymentMethod.isEmpty(), !"DRAFT".equals(status) && !alreadyThere,
                            bdAmt.isEmpty() ? null : parseDate(bdDate), decimalOrNull(bdAmt)));
                }
            }
        }
    }

    /**
     * 7 Dec 2026 meeting: one contract per unit at a time, asked of the leases the unit
     * already has ({@link PortfolioExisting#OPEN}, overlapping the row's term) and of the
     * sheet's own earlier rows. A lease already there that IS this row — same renter, same
     * dates: the same file uploaded again — is not a refusal: the row is skipped, and says
     * so, so a second upload of one file creates nothing. Any other overlap is refused with
     * the existing contract's dates.
     */
    private final class ContractClashes {
        private record SheetLease(int row, LocalDate start, LocalDate end) {}

        private final PortfolioExisting existing;
        private final Map<UUID, List<Lease>> open;
        private final Map<String, List<SheetLease>> onSheet = new HashMap<>();

        ContractClashes(PortfolioExisting existing, Sheet sheet, SheetCells.HeaderIndex hi) {
            this.existing = existing;
            Set<UUID> unitIds = new HashSet<>();
            for (int i = 1; i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null || isRowEmpty(row)) continue;
                com.datagami.rentaxis.domain.entity.Unit u = existing.unit(cell(row, hi, "PropertyName"),
                        cell(row, hi, "BuildingName"), cell(row, hi, "UnitNumber"));
                if (u != null && u.getId() != null) unitIds.add(u.getId());
            }
            this.open = existing.openLeases(leaseRepository, unitIds);
        }

        /** @return true when the row is a contract already in the system (skipped, not refused). */
        boolean check(int rowNum, String propertyName, String buildingName, String unitNumber, String renterEmail,
                   LocalDate start, LocalDate end, List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings) {
            String place = propertyName.trim().toLowerCase(Locale.ROOT) + "|"
                    + buildingName.trim().toLowerCase(Locale.ROOT) + "|" + UnitRules.normalise(unitNumber);
            List<SheetLease> earlier = onSheet.computeIfAbsent(place, k -> new ArrayList<>());
            for (SheetLease o : earlier) {
                if (!o.start().isAfter(end) && !o.end().isBefore(start)) {
                    errors.add(new ImportErrorDTO("Leases", rowNum, "UnitNumber", "Unit " + unitNumber + " in "
                            + propertyName + " is let from " + PortfolioExisting.dmy(o.start()) + " to "
                            + PortfolioExisting.dmy(o.end()) + " by Leases row " + o.row() + " of this sheet, and this"
                            + " row's term (" + PortfolioExisting.dmy(start) + " to " + PortfolioExisting.dmy(end)
                            + ") overlaps it: one unit has one contract at a time"));
                    return false;
                }
            }
            earlier.add(new SheetLease(rowNum, start, end));

            com.datagami.rentaxis.domain.entity.Unit u = existing.unit(propertyName, buildingName, unitNumber);
            if (u == null) return false;
            List<Lease> overlapping = open.getOrDefault(u.getId(), List.of()).stream()
                    .filter(l -> PortfolioExisting.overlapping(List.of(l), start, end) != null).toList();
            if (overlapping.isEmpty()) return false;
            Lease same = overlapping.stream()
                    .filter(l -> PortfolioExisting.sameContract(l, renterEmail, start, end)).findFirst().orElse(null);
            if (same != null) {
                warnings.add(new ImportErrorDTO("Leases", rowNum, "UnitNumber",
                        PortfolioExisting.contractSentence(unitNumber, propertyName, same)
                                + PortfolioExisting.SAME_CONTRACT));
                return true;
            }
            errors.add(new ImportErrorDTO("Leases", rowNum, "UnitNumber",
                    PortfolioExisting.contractSentence(unitNumber, propertyName, overlapping.get(0))
                            + ". This row's term (" + PortfolioExisting.dmy(start) + " to " + PortfolioExisting.dmy(end)
                            + ") overlaps it, so the row is refused: end or terminate that contract first,"
                            + " or correct this row's dates"));
            return false;
        }
    }

    private static BigDecimal computeTotalRentOrNull(String rentAmount, String monthlyRent,
                                                     LocalDate startDate, LocalDate endDate) {
        try {
            if (!monthlyRent.isEmpty()) {
                // The persist phase's rule, so the Cheques-sheet total is checked
                // against the very figure the lease will carry.
                return PortfolioImportPersistService.rentFromMonthly(new BigDecimal(monthlyRent),
                        PortfolioImportPersistService.monthsInclusive(startDate, endDate));
            }
            if (!rentAmount.isEmpty()) {
                return new BigDecimal(rentAmount);
            }
        } catch (NumberFormatException ignored) {
            // Fall through; row already flagged as numeric-error.
        }
        return null;
    }

    static String leaseKey(String propertyName, String unitNumber, String renterEmail) {
        return propertyName.trim().toLowerCase(Locale.ROOT)
                + "|" + unitNumber.trim().toLowerCase(Locale.ROOT)
                + "|" + renterEmail.trim().toLowerCase(Locale.ROOT);
    }

    private static final Set<String> VALID_BOOLS = Set.of("true", "false", "yes", "no", "1", "0");
    private static final List<String> VAT_TOGGLE_HEADERS = List.of(
            "RentVatApplicable", "AdminFeeVatApplicable",
            "SecurityDepositVatApplicable", "ParkingRemoteVatApplicable");

    /** Derived from the {@link PaymentMethod} enum so this allow-list cannot drift if the enum changes. */
    private static final Set<String> VALID_PAYMENT_METHODS = Arrays.stream(PaymentMethod.values())
            .map(Enum::name).collect(Collectors.toUnmodifiableSet());

    private void validateChequesSheet(Sheet sheet,
                                       Map<String, LeaseRowSummary> leaseIndex,
                                       List<ImportErrorDTO> errors,
                                       List<ImportErrorDTO> warnings) {
        SheetCells.HeaderIndex hi = new SheetCells.HeaderIndex(sheet);

        // Per-lease state: installments seen (for dup detection) and running sum (for total check).
        Map<String, Map<Integer, Integer>> seenInstallments = new HashMap<>(); // lease -> InstallmentNo -> first row
        Map<String, BigDecimal> sumByLease = new HashMap<>();
        // #556 review M2: the rows' own amounts, so an inexact sheet covers a deposit or
        // fee only where some row is of exactly its amount (as the persist reads it).
        Map<String, List<BigDecimal>> amountsByLease = new HashMap<>();
        Map<String, Integer> pastByLease = new HashMap<>();
        Set<String> chequedLeases = new LinkedHashSet<>();

        for (int r = 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null || isRowEmpty(row)) continue;
            int rowNum = r + 1;
            if (PortfolioSheets.vacantCheque(row, hi)) {
                warnings.add(ImportErrorDTO.warning("Cheques", rowNum, "RenterEmail", PortfolioSheets.VACANT_CHEQUE));
                continue;
            }

            String pname = cell(row, hi, "PropertyName");
            String unum = cell(row, hi, "UnitNumber");
            String email = cell(row, hi, "RenterEmail");
            String key = leaseKey(pname, unum, email);
            LeaseRowSummary lease = leaseIndex.get(key);
            if (lease == null) {
                errors.add(new ImportErrorDTO("Cheques", rowNum, "PropertyName",
                        "No Leases row matches " + pname + " / " + unum + " / " + email));
                continue;
            }
            chequedLeases.add(key);

            // InstallmentNo: positive int, unique per lease.
            String inoStr = cell(row, hi, "InstallmentNo");
            int ino;
            try {
                ino = Integer.parseInt(inoStr);
                if (ino < 1) throw new NumberFormatException();
            } catch (NumberFormatException e) {
                errors.add(new ImportErrorDTO("Cheques", rowNum, "InstallmentNo",
                        "InstallmentNo must be a positive integer"));
                continue;
            }
            Integer firstRow = seenInstallments.computeIfAbsent(key, k -> new HashMap<>()).putIfAbsent(ino, rowNum);
            if (firstRow != null) {
                errors.add(new ImportErrorDTO("Cheques", rowNum, "InstallmentNo",
                        "Duplicate InstallmentNo " + ino + " for the lease of " + lease.describe()
                                + ": already used on Cheques row " + firstRow));
            }

            // Method (defaults to lease's PaymentMethod).
            String method = PortfolioImportPersistService.resolvedMethod(cell(row, hi, "Method"), lease.paymentMethod());
            if (!VALID_PAYMENT_METHODS.contains(method)) {
                errors.add(new ImportErrorDTO("Cheques", rowNum, "Method",
                        "Method must be one of " + VALID_PAYMENT_METHODS));
                continue;
            }

            // Method-driven required fields.
            String uniqueId = cell(row, hi, "UniqueId");
            String bank = cell(row, hi, "Bank");
            String chequeOrPaymentDate = cell(row, hi, "ChequeOrPaymentDate");
            String dueDate = cell(row, hi, "DueDate");
            if (dueDate.isEmpty()) {
                errors.add(new ImportErrorDTO("Cheques", rowNum, "DueDate", "DueDate is required"));
            }
            switch (method) {
                case "CHEQUE":
                    if (uniqueId.isEmpty() || chequeOrPaymentDate.isEmpty() || bank.isEmpty()) {
                        errors.add(new ImportErrorDTO("Cheques", rowNum, "UniqueId",
                                "CHEQUE rows require UniqueId, ChequeOrPaymentDate, and Bank"));
                    }
                    break;
                case "BANK_TRANSFER":
                case "ONLINE":
                    if (bank.isEmpty() || chequeOrPaymentDate.isEmpty()) {
                        errors.add(new ImportErrorDTO("Cheques", rowNum, "Bank",
                                method + " rows require Bank and ChequeOrPaymentDate"));
                    }
                    break;
                case "CASH":
                    // amount + due date only; nothing else required.
                    break;
            }
            // Changeset 210 (9 Dec 2026 ruling): the MICR line's routing and account numbers,
            // on every row the persist writes as a post-dated cheque — the same resolved
            // Method it reads, so a blank Method on a cheque lease is asked too.
            if (PortfolioImportPersistService.isPdcMethod(method)) {
                ChequeMicrColumns.validate(row, hi, "Cheques", rowNum,
                        ChequeMicrColumns.ROUTING, ChequeMicrColumns.ACCOUNT, errors);
            }

            // Amount.
            String amtStr = cell(row, hi, "Amount");
            BigDecimal amt = null;
            if (amtStr.isEmpty()) {
                errors.add(new ImportErrorDTO("Cheques", rowNum, "Amount", "Amount is required"));
            } else {
                try {
                    amt = new BigDecimal(amtStr);
                    if (amt.signum() < 0) {
                        errors.add(new ImportErrorDTO("Cheques", rowNum, "Amount", "Amount cannot be negative"));
                        amt = null;
                    }
                } catch (NumberFormatException e) {
                    errors.add(new ImportErrorDTO("Cheques", rowNum, "Amount", "Amount must be a number"));
                }
            }
            if (amt != null) {
                sumByLease.merge(key, amt, BigDecimal::add);
                amountsByLease.computeIfAbsent(key, k -> new ArrayList<>()).add(amt);
            }

            // DueDate parse + outside-lease window warning.
            if (!dueDate.isEmpty()) {
                LocalDate dd = parseDate(dueDate);
                if (dd == null) {
                    errors.add(new ImportErrorDTO("Cheques", rowNum, "DueDate", "DueDate: " + DATE_HELP));
                } else {
                    SheetCells.warnIfAmbiguousDate(dueDate, "Cheques", rowNum, "DueDate", warnings);
                }
                if (dd != null && (dd.isBefore(lease.startDate()) || dd.isAfter(lease.endDate()))) {
                    warnings.add(new ImportErrorDTO("Cheques", rowNum, "DueDate",
                            "DueDate " + dd + " is outside lease period "
                                    + lease.startDate() + ".." + lease.endDate()));
                }
            }
            // Kunal's ruling, 15 Dec 2026: the optional Status column. A row without one
            // dated before today is taken as deposited when the contract posts (owner,
            // 18 Dec 2026; it was cleared before), for bank reconciliation to clear.
            String statusCell = cell(row, hi, "Status");
            ChequeStatus stated = null;
            boolean statusOk = true;
            try {
                stated = PortfolioImportPersistService.sheetStatus(statusCell);
            } catch (IllegalArgumentException e) {
                statusOk = false;
                errors.add(new ImportErrorDTO("Cheques", rowNum, "Status", "Status must be "
                        + PortfolioImportPersistService.STATUS_VALUES + ", or blank; '" + statusCell + "' is not one"));
            }
            LocalDate onDate = !chequeOrPaymentDate.isEmpty() ? parseDate(chequeOrPaymentDate)
                    : dueDate.isEmpty() ? null : parseDate(dueDate);
            if (stated != null && !PortfolioImportPersistService.isPdcMethod(method)
                    && (stated == ChequeStatus.DEPOSITED || stated == ChequeStatus.BOUNCED)) {
                errors.add(new ImportErrorDTO("Cheques", rowNum, "Status", "A " + method + " payment is never"
                        + " banked, so it cannot be " + stated + "; a payment that arrived is CLEARED"));
            } else if (onDate != null && onDate.isAfter(today())
                    && (stated == ChequeStatus.CLEARED || stated == ChequeStatus.BOUNCED)) {
                errors.add(new ImportErrorDTO("Cheques", rowNum, "Status", "This row is dated " + onDate
                        + ", after today (" + today() + "): it cannot have " + (stated == ChequeStatus.CLEARED
                        ? "cleared" : "bounced") + " yet. Leave Status blank or IN_HAND."));
            } else if (statusOk && stated == null && onDate != null && onDate.isBefore(today())) {
                pastByLease.merge(key, 1, Integer::sum);
            }

            // Read by the persist phase as the date on the instrument; a value it
            // cannot read used to be dropped silently in favour of DueDate.
            if (!chequeOrPaymentDate.isEmpty() && parseDate(chequeOrPaymentDate) == null) {
                errors.add(new ImportErrorDTO("Cheques", rowNum, "ChequeOrPaymentDate",
                        "ChequeOrPaymentDate: " + DATE_HELP));
            } else {
                SheetCells.warnIfAmbiguousDate(chequeOrPaymentDate, "Cheques", rowNum, "ChequeOrPaymentDate", warnings);
            }
        }

        // Sum-vs-rent check, once per lease that had cheque rows. Exact, because the
        // post is exact (Σ cheques = contract value to the fils): a tolerance here
        // showed a clean validation for a row the post then left as a draft
        // (PR #344 review I3). The sheet states what the renter pays, so it is
        // compared with the rent INCLUDING VAT when the rent carries VAT (review
        // I1), and the rent the lease gets is then that sum (review I2 — see
        // PortfolioImportPersistService.contractRent).
        for (String key : chequedLeases) {
            BigDecimal sum = sumByLease.getOrDefault(key, BigDecimal.ZERO);
            LeaseRowSummary lease = leaseIndex.get(key);
            SheetCheck check = checkSheetTotal(sum, lease, amountsByLease.get(key));
            // 15 Dec 2026 (partial import): on the contract's own row, which is what is
            // not imported (with all its cheques) until the rows add up.
            if (check.problem() != null) {
                errors.add(lease.leaseRow() > 0
                        ? new ImportErrorDTO("Leases", lease.leaseRow(), "Cheques", check.problem())
                        : ImportErrorDTO.file("Cheques", "Amount", check.problem()));
            }
            for (String note : check.notes()) {
                warnings.add(lease.leaseRow() > 0
                        ? ImportErrorDTO.warning("Leases", lease.leaseRow(), "Cheques", note)
                        : ImportErrorDTO.warning("Cheques", null, "Amount", note));
            }
            // Kunal's ruling, 15 Dec 2026: once per contract that posts, the rows it takes
            // by their date (deposited, owner 18 Dec 2026) — the Cheques rows without a
            // Status and the booking cheque.
            int past = pastByLease.getOrDefault(key, 0);
            if (lease.bookingDate() != null && lease.bookingDate().isBefore(today())) past++;
            if (lease.posts() && past > 0 && lease.leaseRow() > 0) {
                warnings.add(ImportErrorDTO.warning("Leases", lease.leaseRow(), "Cheques",
                        PortfolioImportPersistService.pastDatedNote(past)));
            }
        }
    }

    private java.time.Clock clock = java.time.Clock.system(java.time.ZoneId.of("Asia/Dubai"));

    /** The app clock (Asia/Dubai); setter-injected so the hand-built unit-test instances keep their constructor. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setClock(java.time.Clock clock) {
        if (clock != null) this.clock = clock;
    }

    private LocalDate today() {
        return LocalDate.now(clock);
    }

    /** What the Cheques check says of one contract: a refusal (or null) and the notes beside it. */
    record SheetCheck(String problem, List<String> notes) {
    }

    /**
     * Whether a lease's Cheques-sheet rows add up to what the contract collects, and if
     * not, why (client report, 15 Dec 2026 — see {@link ChequeCover}).
     *
     * <ul>
     *   <li>The rows pay the rent (with 5% VAT when the rent carries it) and may pay
     *       the admin fee, the parking/remote fee and the security deposit besides,
     *       each at its gross — exactly, because the post is exact.</li>
     *   <li>RentAmount is the rent as typed. MonthlyRent: the rent is what the rows
     *       pay for it, net of VAT, so it has to be a rent whose monthly share rounds
     *       to the typed figure — 12 × 8,166.67 = 98,000.04 is, and so is 98,000.00
     *       (the test {@link PortfolioImportPersistService#rentFromMonthly} applies).</li>
     *   <li>A RentVatApplicable that is not a yes/no is read as the property type's
     *       default (the Leases check has warned of it).</li>
     * </ul>
     *
     * @return a refusal, or null. Since changeset 228 a sheet that does not add up is
     *         imported as given with a warning ({@link #checkSheetTotal}), so this is null.
     */
    static String sheetTotalProblem(BigDecimal sum, LeaseRowSummary lease) {
        return checkSheetTotal(sum, lease).problem();
    }

    static SheetCheck checkSheetTotal(BigDecimal sum, LeaseRowSummary lease) {
        return checkSheetTotal(sum, lease, null);
    }

    /** @param amounts the rows' amounts, or null to read the total alone */
    static SheetCheck checkSheetTotal(BigDecimal sum, LeaseRowSummary lease, List<BigDecimal> amounts) {
        ChequeCover.Terms terms = lease.terms();
        ChequeCover.Match match = ChequeCover.match(sum, terms, amounts);
        List<String> notes = new ArrayList<>();
        if (!match.exact()) {
            // Kunal's ruling (15 Dec 2026, changeset 228): imported as given, at the typed
            // rent; the difference is kept on the contract and stays on the tenant's account.
            notes.add(totalMismatch(sum, match, lease));
            String cash = depositAssumedCashNote(match, lease);
            if (cash != null) notes.add(cash);
            String unnumbered = unnumberedChequesNote(match, lease);
            if (unnumbered != null) notes.add(unnumbered);
            return new SheetCheck(null, notes);
        }
        if (!match.covered().isEmpty()) {
            String note = "The Cheques rows for " + lease.describe() + " add up to " + money(sum) + ", which is "
                    + match.basis(terms.rentVat()) + ": they are taken to pay those charges too, so no separate"
                    + " row is added for them.";
            if (match.covered().contains(ChequeCover.Part.DEPOSIT) && lease.depositMethodBlank()) {
                note += " DepositPaymentMethod was blank, so the security deposit is taken as paid by cheque.";
            }
            notes.add(note);
        }
        String cash = depositAssumedCashNote(match, lease);
        if (cash != null) notes.add(cash);
        String unnumbered = unnumberedChequesNote(match, lease);
        if (unnumbered != null) notes.add(unnumbered);
        return new SheetCheck(null, notes);
    }

    /**
     * Kunal's ruling, 15 Dec 2026: a deposit with a blank DepositPaymentMethod that no
     * Cheques row pays is taken as received in cash, and flagged — here, in the result
     * and on the contract. Not when the booking cheque pays all of it.
     */
    private static boolean depositAssumedCash(ChequeCover.Match match, LeaseRowSummary lease) {
        BigDecimal deposit = lease.terms().deposit();
        boolean booked = lease.bookingAmount() != null && deposit != null
                && lease.bookingAmount().compareTo(deposit) >= 0;
        return lease.depositMethodBlank() && !booked
                && PortfolioImportPersistService.depositAssumedCash("", deposit, false, match);
    }

    private static String depositAssumedCashNote(ChequeCover.Match match, LeaseRowSummary lease) {
        if (!depositAssumedCash(match, lease)) return null;
        return PortfolioImportPersistService.DEPOSIT_ASSUMED_CASH_NOTE + ": DepositPaymentMethod is blank and no"
                + " Cheques row pays the security deposit (" + money(lease.terms().deposit()) + "), so it is"
                + " recorded as paid in cash, and the contract carries a note to confirm it.";
    }

    /**
     * The charges the Cheques rows do not pay get a row the import generates, in
     * DepositPaymentMethod's mode (the lease's PaymentMethod when blank). As a
     * post-dated cheque that row has no number, routing or account number, so the
     * contract cannot post (changeset 210) and lands as a draft. Said in the dry run,
     * before Approve, with the way out.
     */
    private static String unnumberedChequesNote(ChequeCover.Match match, LeaseRowSummary lease) {
        boolean signingByCheque = lease.depositMethodBlank()
                ? PortfolioImportPersistService.isPdcMethod(lease.paymentMethod())
                : lease.terms().depositMayBeInSheet();
        if (!signingByCheque) return null;
        List<String> missing = new ArrayList<>();
        boolean cashDeposit = depositAssumedCash(match, lease);
        for (ChequeCover.Part p : ChequeCover.Part.values()) {
            if (p == ChequeCover.Part.DEPOSIT && cashDeposit) continue;
            BigDecimal g = lease.terms().gross(p);
            if (g.signum() > 0 && !match.covered().contains(p)) missing.add("the " + p.label + " (" + money(g) + ")");
        }
        if (missing.isEmpty()) return null;
        return "The Cheques rows for " + lease.describe() + " do not include " + String.join(" or ", missing)
                + ", so a cheque row is added for " + (missing.size() == 1 ? "it" : "each")
                + " without a cheque number, routing or account number, and the contract is imported as a draft"
                + " until they are entered on it. If it was paid in cash or by transfer, set DepositPaymentMethod.";
    }

    /**
     * 7 Dec 2026 meeting: the refusal states what the Cheques rows must add up to, what
     * they do add up to and the difference — read against the closest of the charges
     * the rows may pay ({@link ChequeCover#match}). The match stays exact: it is the
     * posting's own control.
     */
    private static String totalMismatch(BigDecimal sum, ChequeCover.Match match, LeaseRowSummary lease) {
        ChequeCover.Terms t = lease.terms();
        BigDecimal diff = match.difference();
        String basis = t.rentVat() ? " incl. 5% VAT on rent" : "";
        if (t.monthlyRent() != null) {
            basis += ": MonthlyRent " + t.monthlyRent() + " × " + t.months() + " months";
        }
        String what = match.covered().isEmpty() ? "rent" : match.basis(false);
        String msg = "The Cheques rows for " + lease.describe() + " do not match its rent: " + what + " total "
                + money(match.expected()) + basis + ", Cheques rows add up to " + money(sum) + ", difference "
                + money(diff.abs()) + (diff.signum() > 0 ? " over" : " short") + ". Imported as given; the"
                + " difference stays on the tenant's account (" + (diff.signum() > 0 ? "a credit of " : "a balance due of ")
                + money(diff.abs()) + ").";
        if (diff.signum() > 0 && !t.depositMayBeInSheet() && lease.deposit() != null && lease.deposit().signum() > 0
                && diff.compareTo(lease.deposit()) == 0) {
            msg += " The difference is the security deposit, and DepositPaymentMethod says it is paid another way:"
                    + " set DepositPaymentMethod to CHEQUE (or leave it blank), or take the deposit out of Cheques.";
        }
        return msg;
    }

    private static String money(BigDecimal v) {
        return String.format(Locale.ROOT, "%,.2f", v);
    }

    /** A money cell as a number; null when blank or not a number (the row's own check reports that). */
    private static BigDecimal decimalOrNull(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return new BigDecimal(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 7 Dec 2026 meeting: a renter the organisation already holds under the row's email is
     * used, not refused (it used to be "Renter with email … already exists in this tenant").
     * The cut-over's rules where they fit ({@code CutoverRenterMatcher}): the email compared
     * trimmed and case-insensitive, and only when exactly one renter holds it —
     * {@code renters.email} is not unique, and a contract is never attached to a guess. A
     * different name is a warning, not a refusal (the meeting's call for v1): the existing
     * renter is used and is not renamed.
     */
    private void existingRenters(PortfolioExisting existing, Map<String, String> renterNames,
                                 Map<String, Integer> renterRows, List<ImportErrorDTO> errors,
                                 List<ImportErrorDTO> warnings) {
        Map<String, List<Renter>> held = existing.renters(renterRepository, renterNames.keySet());
        for (Map.Entry<String, String> e : renterNames.entrySet()) {
            List<Renter> matches = held.get(e.getKey());
            if (matches == null || matches.isEmpty()) continue;
            Integer rowNum = renterRows.get(e.getKey());
            if (matches.size() > 1) {
                errors.add(new ImportErrorDTO("Renters", rowNum, "Email", matches.size()
                        + " tenants of this organisation share the email '" + e.getKey() + "' ("
                        + matches.stream().map(Renter::getNameEn).collect(Collectors.joining(", "))
                        + "), so this row cannot be attached to one of them; give this tenant an email of their own."));
                continue;
            }
            Renter r = matches.get(0);
            String sheetName = e.getValue();
            if (sheetName != null && !sheetName.isBlank()
                    && !com.datagami.rentaxis.core.service.cutover.CutoverRenterMatcher.sameName(r.getNameEn(), sheetName)) {
                warnings.add(ImportErrorDTO.warning("Renters", rowNum, "Name", "The email '" + e.getKey()
                        + "' belongs to the existing tenant '" + r.getNameEn() + "', so that tenant is used, not"
                        + " created again, and their details are not changed. This row names '" + sheetName.trim()
                        + "': if that is somebody else, give them an email of their own."));
            } else {
                warnings.add(ImportErrorDTO.warning("Renters", rowNum, "Email",
                        com.datagami.rentaxis.core.service.importpreview.ImportPlan.reusedTenant(r.getNameEn())));
            }
        }
    }

    // --- The dry run (ruling 10 Dec 2026) ---

    private com.datagami.rentaxis.core.service.importpreview.WorkbookPlanner planner;
    private com.datagami.rentaxis.core.service.importpreview.ImportPreviewService previews;

    /** Setter-injected, like the Parking resolver: the hand-built instances in the unit tests need no new argument. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setPreviewServices(com.datagami.rentaxis.core.service.importpreview.WorkbookPlanner planner,
                                   com.datagami.rentaxis.core.service.importpreview.ImportPreviewService previews) {
        this.planner = planner;
        this.previews = previews;
    }

    /**
     * What approving this workbook would do: the validation and the plan, row by row.
     * Writes nothing. A workbook with a Contracts sheet (or one uploaded to the cut-over
     * door) is planned as a cut-over, exactly as {@link #process} would import it.
     */
    public com.datagami.rentaxis.core.service.importpreview.ImportPlan.Preview preview(Workbook workbook, boolean cutover) {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) {
            throw new IllegalStateException("Import preview ran without a tenant context; refusing unscoped reads");
        }
        // 15 Dec 2026: Excel error cells read by the validators or the planner become
        // row errors (SheetCells.recordErrorCells), so the preview is READY and blocked.
        try (SheetCells.ErrorCellRecorder cells = SheetCells.recordErrorCells()) {
            if (cutover || ContractImportValidator.isV2Workbook(workbook)) {
                com.datagami.rentaxis.core.service.importpreview.ImportPlan plan =
                        new com.datagami.rentaxis.core.service.importpreview.ImportPlan();
                ValidationOutcome outcome = withParkingSheet(workbook, contractValidator.validate(workbook, plan));
                List<ImportErrorDTO> errors = new ArrayList<>(outcome.errors());
                planner.planParking(plan, workbook, tenantId, errors);
                return plan.finish(cells.errorsWith(errors), outcome.warnings());
            }
            ValidationOutcome outcome = validateAll(workbook);
            com.datagami.rentaxis.core.service.importpreview.ImportPlan plan = planPortfolio(workbook, tenantId);
            // 15 Dec 2026 (partial import): the rows in error, and the rows that need them,
            // are left out of the workbook; Approve imports the rest.
            List<ImportErrorDTO> errors = new ArrayList<>(cells.errorsWith(outcome.errors()));
            Set<PartialImport.Ref> leftOut = new LinkedHashSet<>();
            boolean wholeFile = leaveOut(workbook, errors, leftOut, tenantId);
            if (!wholeFile && !leftOut.isEmpty()) {
                plan = com.datagami.rentaxis.core.service.importpreview.ImportPlan.partial(plan,
                        planPortfolio(workbook, tenantId),
                        (sheet, row) -> row != null && leftOut.contains(new PartialImport.Ref(sheet, row)));
            }
            return plan.finishPartial(errors, outcome.warnings(), wholeFile);
        }
    }

    private com.datagami.rentaxis.core.service.importpreview.ImportPlan planPortfolio(Workbook workbook, UUID tenantId) {
        com.datagami.rentaxis.core.service.importpreview.ImportPlan plan = planner.planPortfolio(workbook, tenantId);
        Sheet tenants = PortfolioSheets.tenants(workbook);
        Sheet contracts = PortfolioSheets.contracts(workbook);
        if (tenants != null) plan.relabel(PortfolioSheets.TENANTS_OLD, tenants.getSheetName());
        if (contracts != null) plan.relabel(PortfolioSheets.CONTRACTS_OLD, contracts.getSheetName());
        return plan;
    }

    /**
     * 15 Dec 2026 (partial import, {@link PartialImport}): takes out of {@code workbook}
     * every row {@code errors} names and every row that needs one of them, then validates
     * what is left again, until nothing more is refused. Every row taken out is added to
     * {@code leftOut}; a "Not added: …" error for each row taken out for another row's
     * sake, and what the later rounds refuse, are added to {@code errors}.
     *
     * @return true when an error names no row that can be left out on its own (a missing
     *         sheet, a whole-file problem): then nothing is imported, and the workbook is
     *         as it was
     */
    private boolean leaveOut(Workbook workbook, List<ImportErrorDTO> errors, Set<PartialImport.Ref> leftOut,
                             UUID tenantId) {
        PartialImport.Graph graph = PartialImport.graph(workbook);
        // Review r1 (#559): the contracts already in the system, read before any row is
        // taken out. A bad Cheques row of one is left out on its own.
        Set<PartialImport.Ref> existing = new HashSet<>();
        Sheet contractSheet = PortfolioSheets.contracts(workbook);
        if (statusReupload != null && contractSheet != null) {
            for (Integer row : statusReupload.existingContractRows(workbook, tenantId)) {
                existing.add(new PartialImport.Ref(contractSheet.getSheetName(), row));
            }
        }
        List<ImportErrorDTO> pending = List.copyOf(errors);
        for (int round = 0; round < 20; round++) {
            List<PartialImport.Ref> roots = new ArrayList<>();
            for (ImportErrorDTO e : pending) {
                if (e.getRow() == null || e.getRow() < 2 || !graph.knows(e.getSheet())) {
                    return true;
                }
                PartialImport.Ref r = new PartialImport.Ref(e.getSheet(), e.getRow());
                if (leftOut.add(r)) roots.add(r);
            }
            if (roots.isEmpty()) return false;
            errors.addAll(PartialImport.spread(graph, leftOut, roots, existing));
            PartialImport.remove(workbook, leftOut);
            pending = validateAll(workbook).errors().stream()
                    .filter(e -> e.getRow() == null || !leftOut.contains(new PartialImport.Ref(e.getSheet(), e.getRow())))
                    .toList();
            errors.addAll(pending);
        }
        // Never settled: refuse the file rather than import a guess.
        return true;
    }

    /** The preview of a staged workbook, on the import executor. Writes nothing but the preview row. */
    @Async("importExecutor")
    public void previewAsync(UUID previewId, UUID tenantId) {
        TenantContextHolder.setTenantId(tenantId);
        try {
            com.datagami.rentaxis.domain.entity.ImportPreview staged = previews.load(previewId, tenantId);
            byte[] bytes = staged.getFileBytes();
            com.datagami.rentaxis.core.service.importpreview.ImportPlan.Preview plan;
            try (Workbook workbook = WorkbookGuard.open(bytes)) {
                plan = preview(workbook, staged.getKind() == com.datagami.rentaxis.domain.entity.ImportPreview.Kind.CUTOVER);
            } catch (BusinessRuleViolationException e) {
                // A file this import will not open at all: a preview whose one row says so.
                plan = new com.datagami.rentaxis.core.service.importpreview.ImportPlan()
                        .finish(List.of(ImportErrorDTO.file("General", "File", e.getMessage())), List.of());
            }
            previews.ready(previewId, tenantId, plan,
                    com.datagami.rentaxis.core.service.importpreview.ImportPlan.fingerprint(bytes, plan));
        } catch (Exception e) {
            // 15 Dec 2026: never silent. The preview and its job carry a sentence the
            // screen shows (with a reference the log holds the detail under).
            log.warn("Import preview {} failed", previewId, e);
            previews.failed(previewId, tenantId, ImportFailures.fileError(e, ImportFailures.Kind.PREVIEW, log,
                    "Import preview " + previewId, "General", "File"));
        } finally {
            TenantContextHolder.clear();
        }
    }

    /**
     * Run an approved preview: the stored bytes, validated and planned again against the
     * database as it is now, imported only when the plan is the one that was approved.
     */
    @Async("importExecutor")
    public void applyPreviewAsync(UUID previewId, UUID tenantId, Authentication auth) {
        TenantContextHolder.setTenantId(tenantId);
        com.datagami.rentaxis.domain.entity.ImportPreview staged;
        ImportJob job;
        try {
            staged = previews.load(previewId, tenantId);
            job = importJobRepository.findById(staged.getImportJobId())
                    .filter(j -> tenantId.equals(j.getTenantId()))
                    .orElseThrow(() -> new IllegalStateException("The preview's import job is gone"));
        } catch (RuntimeException e) {
            log.warn("Approved import preview {} could not start", previewId, e);
            TenantContextHolder.clear();
            return;
        }
        process(staged.getFileBytes(), job, tenantId, auth,
                staged.getKind() == com.datagami.rentaxis.domain.entity.ImportPreview.Kind.CUTOVER,
                new Approval(previewId, staged.getPlanFingerprint()));
    }

    /** The approved preview an import must match, or null for a direct upload. */
    private record Approval(UUID previewId, String fingerprint) {}

    // --- Async Orchestrator ---

    @Async("importExecutor")
    public void processImportAsync(byte[] fileBytes, ImportJob job, UUID tenantId) {
        process(fileBytes, job, tenantId, null, false, null);
    }

    /**
     * The same, carrying the uploader's {@code Authentication} for the post phase
     * (gap #83): a v1 row the sheet marks ACTIVE is posted after the persist phase
     * has committed, and posting goes through {@code LeaseAccessPolicy}, which fails
     * closed on an executor thread with no user. Without it every such row stays
     * DRAFT and says why. The cut-over's own post job carries its caller the same way.
     */
    @Async("importExecutor")
    public void processImportAsync(byte[] fileBytes, ImportJob job, UUID tenantId, Authentication auth) {
        process(fileBytes, job, tenantId, auth, false, null);
    }

    /**
     * The cut-over upload's own entry point ({@code PortfolioImportController#importCutOver},
     * {@code /import/portfolio/cutover}). Unlike the shared overloads above, this
     * never sniffs the workbook to pick a dialect — the caller already knows, from
     * the endpoint it hit, that the file is meant to be a cut-over workbook. A
     * workbook uploaded here that is missing its {@code Contracts} sheet is
     * therefore validated (and fails) as a cut-over workbook, naming the sheet
     * this dialect actually expects, rather than falling through to the v1
     * portfolio sheet set (which is what {@link ContractImportValidator#isV2Workbook}
     * would otherwise decide, seeing no {@code Contracts} sheet) and reporting a
     * missing {@code Leases} sheet the cut-over template never had (round-2 F5).
     */
    @Async("importExecutor")
    public void processCutoverImportAsync(byte[] fileBytes, ImportJob job, UUID tenantId) {
        process(fileBytes, job, tenantId, null, true, null);
    }

    private void process(byte[] fileBytes, ImportJob job, UUID tenantId, Authentication auth, boolean forceCutover,
                         Approval approval) {
        // Set tenant context for this async thread
        TenantContextHolder.setTenantId(tenantId);
        // Through WorkbookGuard, never `new XSSFWorkbook` directly: an uploaded
        // spreadsheet is an untrusted file parsed in-process, and an OOM here would
        // take the whole service down rather than fail the job. See that class for
        // each limit and why it is set where it is.
        try (Workbook workbook = WorkbookGuard.open(fileBytes)) {

            // Phase 1: Validate
            job.setStatus("VALIDATING");
            importJobRepository.save(job);

            long started = System.nanoTime();
            ValidationOutcome outcome;
            // The rows a partial import left out, and why (15 Dec 2026).
            List<ImportErrorDTO> notAdded = List.of();
            if (approval != null) {
                // Ruling 10 Dec 2026: the plan again, of the same bytes against the
                // database as it is now. Anything the import would do differently from
                // the approved preview refuses it here, before a single row is written.
                com.datagami.rentaxis.core.service.importpreview.ImportPlan.Preview again = preview(workbook, forceCutover);
                String now = com.datagami.rentaxis.core.service.importpreview.ImportPlan.fingerprint(fileBytes, again);
                if (!now.equals(approval.fingerprint())) {
                    ImportErrorDTO stale = ImportErrorDTO.file("General", "File",
                            com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.STALE_MESSAGE);
                    stale.setCode(com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.STALE_CODE);
                    job.setStatus("VALIDATION_FAILED");
                    job.setErrors(objectMapper.writeValueAsString(List.of(stale)));
                    job.setCompletedAt(Instant.now());
                    importJobRepository.save(job);
                    previews.finished(approval.previewId(), tenantId, true);
                    return;
                }
                if (again.partial()) {
                    // 15 Dec 2026: preview() has left the not-added rows out of `workbook`;
                    // the rest is imported. Refused only when nothing is left.
                    if (!again.canApprove()) {
                        outcome = new ValidationOutcome(again.errors(), again.warnings());
                    } else {
                        notAdded = again.errors();
                        Set<String> notAddedRows = new HashSet<>();
                        for (com.datagami.rentaxis.core.service.importpreview.ImportPlan.Row r : again.rows()) {
                            if (r.action() == com.datagami.rentaxis.core.service.importpreview.ImportPlan.Action.ERROR) {
                                notAddedRows.add(r.sheet() + "#" + r.row());
                            }
                        }
                        outcome = new ValidationOutcome(List.of(), new ArrayList<>(again.warnings().stream()
                                .filter(w -> !notAddedRows.contains(w.getSheet() + "#" + w.getRow())).toList()));
                    }
                } else {
                    outcome = new ValidationOutcome(again.errors(), again.warnings());
                }
            } else {
                if (forceCutover) {
                    // The cut-over door without a preview: the same checks the preview
                    // makes, the existing-bay rules included (review of #528, I1).
                    com.datagami.rentaxis.core.service.importpreview.ImportPlan.Preview checked = preview(workbook, true);
                    outcome = new ValidationOutcome(checked.errors(), checked.warnings());
                } else {
                    outcome = validateAll(workbook);
                }
            }
            if (!outcome.errors().isEmpty()) {
                job.setStatus("VALIDATION_FAILED");
                job.setErrors(objectMapper.writeValueAsString(outcome.errors()));
                job.setCompletedAt(Instant.now());
                importJobRepository.save(job);
                return;
            }

            // Phase 2: Persist. Warnings (if any) are folded into the JSONB wrapper
            // alongside the new counters by the persist service.
            long validatedMs = (System.nanoTime() - started) / 1_000_000;
            job.setStatus("PERSISTING");
            importJobRepository.save(job);
            long persistStarted = System.nanoTime();
            long persistedMs;
            // A v1 workbook posts its ACTIVE rows straight after the persist; timed on
            // its own (S19 review P3-4), so persistMs is the persist and nothing else.
            // A cut-over workbook posts later, from the batch screen: postMs is 0.
            long postedMs = 0;

            if (ContractImportValidator.isV2Workbook(workbook)) {
                contractPersistService.persist(workbook, job, outcome.warnings());
                persistedMs = (System.nanoTime() - persistStarted) / 1_000_000;
            } else {
                // Owner, 18 Dec 2026: the status changes to existing cheques, decided before
                // the persist writes anything, so a contract this run creates is never one.
                List<ChequeStatusReupload.Decision> moves = statusReupload == null ? List.of()
                        : statusReupload.decide(workbook, tenantId).values().stream()
                        .filter(ChequeStatusReupload.Decision::change).toList();
                PortfolioImportPersistService.PersistResult persisted =
                        persistService.persistWorkbook(workbook, job, outcome.warnings());
                persistedMs = (System.nanoTime() - persistStarted) / 1_000_000;
                // Only now, with the leases committed: each ACTIVE row posts in a
                // transaction of its own, and a new transaction cannot see rows the
                // persist transaction had not yet committed.
                long postStarted = System.nanoTime();
                postRequestedLeases(persisted, moves, job, auth);
                postedMs = (System.nanoTime() - postStarted) / 1_000_000;
                if (!notAdded.isEmpty()) {
                    persisted.details().setNotAdded(new ArrayList<>(notAdded));
                    job.setErrors(objectMapper.writeValueAsString(persisted.details()));
                }
            }

            job.setStatus("COMPLETED");
            job.setCompletedAt(Instant.now());
            importJobRepository.save(job);
            // The file is kept (until the preview expires) while there are rows to download.
            if (approval != null) previews.finished(approval.previewId(), tenantId, false, !notAdded.isEmpty());

            // The phase split is there so a slow import says which half was slow (S19-01).
            log.info("Portfolio import completed: jobId={}, properties={}, units={}, leases={}, schedules={},"
                            + " validateMs={}, persistMs={}, postMs={}",
                    job.getId(), job.getPropertiesCreated(), job.getUnitsCreated(),
                    job.getLeasesCreated(), job.getSchedulesCreated(), validatedMs, persistedMs, postedMs);
        } catch (BusinessRuleViolationException e) {
            // A workbook this import will not accept at all — not an .xlsx, macro
            // enabled, password protected, or past a size limit. It is a statement
            // about the FILE, so it is reported the way every other statement about
            // the file is: a validation failure the screen already knows how to
            // show, rather than a FAILED job with a stack trace behind it.
            log.warn("Portfolio import refused: jobId={}, reason={}", job.getId(), e.getMessage());
            job.setStatus("VALIDATION_FAILED");
            if (e instanceof com.datagami.rentaxis.core.service.cutover.ImportRowRefusedException) {
                // #369 R1 nit: refused by persist after validation; its transaction (and the
                // batch it had created) rolled back, so nothing points at it.
                job.setImportBatchId(null);
            }
            try {
                job.setErrors(objectMapper.writeValueAsString(List.of(
                        e instanceof com.datagami.rentaxis.core.service.cutover.ImportRowRefusedException refused
                                ? refused.row() : ImportErrorDTO.file("General", "File", e.getMessage()))));
            } catch (Exception jsonEx) {
                job.setErrors("[{\"sheet\":\"General\",\"row\":null,\"field\":\"File\","
                        + "\"message\":\"This workbook was refused\"}]");
            }
            job.setCompletedAt(Instant.now());
            importJobRepository.save(job);
        } catch (Exception e) {
            log.info("Portfolio import failed: jobId={} (detail logged by ImportFailures)", job.getId());
            job.setStatus("FAILED");
            // Reset counts — the @Transactional on persistWorkbook rolled back all DB writes,
            // so any counts mutated before the exception must not appear on the failed job record
            job.setPropertiesCreated(0);
            job.setBuildingsCreated(0);
            job.setUnitsCreated(0);
            job.setRentersCreated(0);
            job.setLeasesCreated(0);
            job.setSchedulesCreated(0);
            // The persist transaction rolled back, so the batch row it created is
            // gone too; a job still pointing at it would send the web to a 404.
            job.setImportBatchId(null);
            try {
                // Break-it R3 data3 F4: never e.getMessage() — for the two-tab race that is
                // Hibernate's batch insert with columns, values and the organisation id. A
                // unique-key race reads "already being imported"; anything else a reference
                // whose detail is only in the log.
                job.setErrors(objectMapper.writeValueAsString(List.of(ImportFailures.fileError(
                        e, ImportFailures.Kind.IMPORT, log, "Portfolio import job " + job.getId(), "General", "File"))));
            } catch (Exception jsonEx) {
                job.setErrors("[{\"sheet\":\"General\",\"row\":null,\"field\":\"File\",\"message\":\"Import failed\"}]");
            }
            job.setCompletedAt(Instant.now());
            importJobRepository.save(job);
        } finally {
            if (approval != null && !"COMPLETED".equals(job.getStatus())) {
                try {
                    previews.finished(approval.previewId(), tenantId, false);
                } catch (RuntimeException e) {
                    log.warn("Could not release the file of import preview {}", approval.previewId(), e);
                }
            }
            TenantContextHolder.clear();
        }
    }

    /**
     * Runs the post phase as the uploader, then the status changes to existing cheques
     * (owner, 18 Dec 2026), and gives the thread back clean.
     */
    private void postRequestedLeases(PortfolioImportPersistService.PersistResult persisted,
                                     List<ChequeStatusReupload.Decision> moves, ImportJob job, Authentication auth) {
        if (persisted.toPost().isEmpty() && moves.isEmpty()) return;
        Authentication previous = SecurityContextHolder.getContext().getAuthentication();
        try {
            if (auth != null) SecurityContextHolder.getContext().setAuthentication(auth);
            if (!persisted.toPost().isEmpty()) persistService.postRequested(persisted, job);
            persistService.applyStatusMoves(persisted, moves, job);
        } finally {
            SecurityContextHolder.getContext().setAuthentication(previous);
        }
    }

    // --- Helpers ---

    /**
     * Every date column of the v1 workbook (gap #82): ISO, the day-first forms a UAE
     * user types (DD/MM/YYYY, DD-MM-YYYY) and a real Excel date cell, which
     * {@link SheetCells#getCellString} has already rendered ISO. The cut-over import
     * reads dates through the same {@link SheetCells#parseDateOrNull}, so the two
     * importers accept exactly the same cells. Null when it is none of them.
     */
    static LocalDate parseDate(String value) {
        return SheetCells.parseDateOrNull(value);
    }

    static final String DATE_HELP = "Invalid date. Use " + SheetCells.DATE_FORMATS_HELP
            + ". Day first: 03/04/2026 is 3 April";

    // The three readers and the header index now live in SheetCells, so the
    // cut-over validator in core.service.cutover reads the identical cell the
    // identical way. These stay as one-line delegates purely so the ~30 call
    // sites above are untouched by that move.

    private String getCellString(Row row, int col) {
        return SheetCells.getCellString(row, col);
    }

    private boolean isRowEmpty(Row row) {
        return SheetCells.isRowEmpty(row);
    }

    /** Reads a cell by header name. Returns "" when the header is absent. */
    private String cell(Row row, SheetCells.HeaderIndex hi, String header) {
        return SheetCells.cell(row, hi, header);
    }
}
