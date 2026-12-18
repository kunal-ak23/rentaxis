package com.datagami.rentaxis.core.service.importpreview;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.service.ParkingSheet;
import com.datagami.rentaxis.core.service.PortfolioExisting;
import com.datagami.rentaxis.core.service.PortfolioSheets;
import com.datagami.rentaxis.core.service.SheetCells;
import com.datagami.rentaxis.core.service.UnitRules;
import com.datagami.rentaxis.core.service.UnitsSheetColumns;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AreaUnit;
import com.datagami.rentaxis.domain.repository.BuildingRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * What approving a portfolio workbook will do, row by row, and the Parking sheet's rows
 * of either workbook (ruling 10 Dec 2026: the dry run). Read-only.
 *
 * <p>The decisions are {@link PortfolioExisting}'s — the helper the portfolio validator
 * and its persist phase both ask since #524 — so the plan says what the import does. The
 * cut-over plan comes from its own validator ({@code ContractImportValidator}), which
 * records it as it validates; this adds that workbook's Parking rows.</p>
 *
 * <p>Transactional, and every query names the tenant: it runs on the import executor's
 * thread, where an untransacted read runs with the tenant filter off.</p>
 */
@Service
public class WorkbookPlanner {

    private final PropertyRepository properties;
    private final UnitRepository units;
    private final BuildingRepository buildings;
    private final RenterRepository renters;
    private final LeaseRepository leases;
    private final ParkingSpotRepository spots;
    private final com.datagami.rentaxis.domain.repository.ParkingSpotBuildingScopeRepository spotScopes;
    private final com.datagami.rentaxis.domain.repository.BookingRequestRepository bookings;
    private final java.time.Clock clock;
    private final com.datagami.rentaxis.core.service.ChequeStatusReupload statusReupload;

    public WorkbookPlanner(PropertyRepository properties, UnitRepository units, BuildingRepository buildings,
                           RenterRepository renters, LeaseRepository leases, ParkingSpotRepository spots,
                           com.datagami.rentaxis.domain.repository.ParkingSpotBuildingScopeRepository spotScopes,
                           com.datagami.rentaxis.domain.repository.BookingRequestRepository bookings,
                           java.time.Clock clock,
                           com.datagami.rentaxis.core.service.ChequeStatusReupload statusReupload) {
        this.properties = properties;
        this.units = units;
        this.buildings = buildings;
        this.renters = renters;
        this.leases = leases;
        this.spots = spots;
        this.spotScopes = spotScopes;
        this.bookings = bookings;
        this.clock = clock;
        this.statusReupload = statusReupload;
    }

    /** The portfolio (v1) workbook's plan. Sheets it lacks are left out; the validator reports them. */
    @Transactional(readOnly = true)
    public ImportPlan planPortfolio(Workbook wb, UUID tenantId) {
        requireTenant(tenantId);
        ImportPlan plan = new ImportPlan();
        Sheet propertiesSheet = wb.getSheet("Properties");
        Sheet unitsSheet = wb.getSheet("Units");
        Sheet tenantsSheet = PortfolioSheets.tenants(wb);
        Sheet contractsSheet = PortfolioSheets.contracts(wb);
        if (propertiesSheet == null || unitsSheet == null || tenantsSheet == null || contractsSheet == null) {
            return plan;
        }
        PortfolioExisting existing = PortfolioExisting.load(tenantId, properties, units, PortfolioSheets.referencedPropertyNames(wb))
                .withBuildings(buildings);

        Set<String> seenProperties = new HashSet<>();
        for (int i = 1; i <= propertiesSheet.getLastRowNum(); i++) {
            Row row = propertiesSheet.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row)) continue;
            String name = SheetCells.getCellString(row, 0);
            if (name.isEmpty() || !seenProperties.add(name)) continue;
            Property held = existing.property(name);
            if (held != null && held.getArchivedAt() != null) {
                // Changeset 227: refused, neither reused nor made again.
                plan.add("Properties", i + 1, ImportPlan.Kind.PROPERTY, name, ImportPlan.Action.ERROR,
                        PortfolioExisting.archivedPropertySentence(held.getNameEn()));
            } else if (held != null) {
                plan.add("Properties", i + 1, ImportPlan.Kind.PROPERTY, name, ImportPlan.Action.REUSE,
                        ImportPlan.reusedProperty(held.getNameEn()), List.of(),
                        held.getId());
            } else {
                plan.add("Properties", i + 1, ImportPlan.Kind.PROPERTY, name,
                        existing.propertiesNamed(name) > 1 ? ImportPlan.Action.ERROR : ImportPlan.Action.CREATE, null);
            }
        }

        // 15 Dec 2026: an existing property only the Units sheet names (its Properties row
        // was left out) is used too: one REUSE row, on the first Units row naming it.
        Set<String> seenLower = new HashSet<>();
        for (String n : seenProperties) seenLower.add(lower(n));
        UnitsSheetColumns unitCols = UnitsSheetColumns.of(unitsSheet);
        for (int i = 1; i <= unitsSheet.getLastRowNum(); i++) {
            Row row = unitsSheet.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row)) continue;
            String name = unitCols.read(row).property();
            if (name.isEmpty() || !seenLower.add(lower(name))) continue;
            Property held = existing.property(name);
            if (held != null && held.getArchivedAt() != null) {
                plan.add("Units", i + 1, ImportPlan.Kind.PROPERTY, name, ImportPlan.Action.ERROR,
                        PortfolioExisting.archivedPropertySentence(held.getNameEn()));
            } else if (held != null) {
                plan.add("Units", i + 1, ImportPlan.Kind.PROPERTY, name, ImportPlan.Action.REUSE,
                        ImportPlan.reusedProperty(held.getNameEn()), List.of(), held.getId());
            }
        }

        unitRows(plan, unitsSheet, existing);

        // Tenants: the organisation's one renter of the email is used.
        Map<String, Integer> emailRows = new java.util.LinkedHashMap<>();
        for (int i = 1; i <= tenantsSheet.getLastRowNum(); i++) {
            Row row = tenantsSheet.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row)) continue;
            String email = SheetCells.getCellString(row, 2).trim();
            if (email.isEmpty()) continue;
            emailRows.putIfAbsent(email.toLowerCase(Locale.ROOT), i + 1);
        }
        Map<String, List<Renter>> held = existing.renters(renters, emailRows.keySet());
        emailRows.forEach((email, rowNum) -> {
            List<Renter> matches = held.getOrDefault(email, List.of());
            if (matches.size() == 1) {
                plan.add(tenantsSheet.getSheetName(), rowNum, ImportPlan.Kind.RENTER, email, ImportPlan.Action.REUSE,
                        ImportPlan.reusedTenant(matches.get(0).getNameEn()),
                        List.of(), matches.get(0).getId());
            } else {
                plan.add(tenantsSheet.getSheetName(), rowNum, ImportPlan.Kind.RENTER, email,
                        matches.isEmpty() ? ImportPlan.Action.CREATE : ImportPlan.Action.ERROR, null);
            }
        });

        // Contracts: a lease already on an existing unit with the same renter and dates is skipped.
        SheetCells.HeaderIndex hi = new SheetCells.HeaderIndex(contractsSheet);
        Set<UUID> heldUnitIds = new HashSet<>();
        for (int i = 1; i <= contractsSheet.getLastRowNum(); i++) {
            Row row = contractsSheet.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row)) continue;
            Unit u = existing.unit(SheetCells.cell(row, hi, "PropertyName"), SheetCells.cell(row, hi, "BuildingName"),
                    SheetCells.cell(row, hi, "UnitNumber"));
            if (u != null && u.getId() != null) heldUnitIds.add(u.getId());
        }
        Map<UUID, List<Lease>> open = existing.openLeases(leases, heldUnitIds);
        Set<String> skippedLeases = new HashSet<>();
        for (int i = 1; i <= contractsSheet.getLastRowNum(); i++) {
            Row row = contractsSheet.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row)) continue;
            String property = SheetCells.cell(row, hi, "PropertyName");
            String unitNumber = SheetCells.cell(row, hi, "UnitNumber");
            String email = SheetCells.cell(row, hi, "RenterEmail");
            if (PortfolioSheets.vacantContract(row, hi)) {
                plan.add(contractsSheet.getSheetName(), i + 1, ImportPlan.Kind.CONTRACT, "Unit " + unitNumber,
                        ImportPlan.Action.SKIP, PortfolioSheets.VACANT_CONTRACT);
                continue;
            }
            String label = "Unit " + unitNumber + " / " + email;
            LocalDate start = SheetCells.parseDateOrNull(SheetCells.cell(row, hi, "StartDate"));
            LocalDate end = SheetCells.parseDateOrNull(SheetCells.cell(row, hi, "EndDate"));
            Unit u = existing.unit(property, SheetCells.cell(row, hi, "BuildingName"), unitNumber);
            Lease same = sameContract(u == null ? null : open.get(u.getId()), email, start, end);
            if (same != null) {
                skippedLeases.add(leaseKey(property, unitNumber, email));
                plan.add(contractsSheet.getSheetName(), i + 1, ImportPlan.Kind.CONTRACT, label, ImportPlan.Action.SKIP,
                        PortfolioExisting.contractSentence(unitNumber, property, same)
                                + PortfolioExisting.SAME_CONTRACT,
                        List.of(), same.getId());
            } else {
                plan.add(contractsSheet.getSheetName(), i + 1, ImportPlan.Kind.CONTRACT, label,
                        ImportPlan.Action.CREATE, null);
            }
        }

        Sheet cheques = wb.getSheet("Cheques");
        if (cheques != null) {
            // Owner, 18 Dec 2026: a contract already in the system has its cheques'
            // Status moved forward where the sheet changes it — listed here as REUSE with
            // the change, so the preview counts them and Approve applies exactly these.
            Map<Integer, com.datagami.rentaxis.core.service.ChequeStatusReupload.Decision> moves =
                    skippedLeases.isEmpty() ? Map.of() : statusReupload.decide(wb, tenantId);
            SheetCells.HeaderIndex ch = new SheetCells.HeaderIndex(cheques);
            for (int i = 1; i <= cheques.getLastRowNum(); i++) {
                Row row = cheques.getRow(i);
                if (row == null || SheetCells.isRowEmpty(row)) continue;
                if (PortfolioSheets.vacantCheque(row, ch)) {
                    plan.add("Cheques", i + 1, ImportPlan.Kind.CHEQUE, "Unit " + SheetCells.cell(row, ch, "UnitNumber"),
                            ImportPlan.Action.SKIP, PortfolioSheets.VACANT_CHEQUE);
                    continue;
                }
                String key = leaseKey(SheetCells.cell(row, ch, "PropertyName"), SheetCells.cell(row, ch, "UnitNumber"),
                        SheetCells.cell(row, ch, "RenterEmail"));
                boolean skip = skippedLeases.contains(key);
                String label = "Unit " + SheetCells.cell(row, ch, "UnitNumber")
                        + " #" + SheetCells.cell(row, ch, "InstallmentNo");
                var move = skip ? moves.get(i + 1) : null;
                if (move != null && move.change()) {
                    plan.add("Cheques", i + 1, ImportPlan.Kind.CHEQUE, label, ImportPlan.Action.REUSE, move.message(),
                            List.of(new ImportPlan.Difference("Status",
                                    com.datagami.rentaxis.core.service.ChequeStatusReupload.sheetName(move.to()),
                                    com.datagami.rentaxis.core.service.ChequeStatusReupload.sheetName(move.from()), true)),
                            move.chequeId(), move.from().name());
                } else if (skip) {
                    // The cheque and its status are what Approve depends on: a cheque moved
                    // meanwhile changes the plan, and Approve refuses as stale.
                    plan.add("Cheques", i + 1, ImportPlan.Kind.CHEQUE, label, ImportPlan.Action.SKIP,
                            "Its contract is already in the system, so its cheque rows are not imported", List.of(),
                            move == null ? null : move.chequeId(),
                            move == null || move.from() == null ? null : move.from().name());
                } else {
                    plan.add("Cheques", i + 1, ImportPlan.Kind.CHEQUE, label, ImportPlan.Action.CREATE, null);
                }
            }
        }

        parkingRows(plan, wb, existing, tenantId, false, new ArrayList<>());
        return plan;
    }

    /**
     * The cut-over workbook's Parking rows, added to the plan its validator recorded.
     * An existing bay follows {@link com.datagami.rentaxis.core.service.ExistingBayRules}
     * (review of #528, I1); a bay it may not attach is added to {@code errors}, which
     * block the Approve as the validator's do.
     */
    @Transactional(readOnly = true)
    public void planParking(ImportPlan plan, Workbook wb, UUID tenantId, List<ImportErrorDTO> errors) {
        requireTenant(tenantId);
        if (PortfolioSheets.parking(wb) == null) return;
        PortfolioExisting existing = PortfolioExisting.load(tenantId, properties, units, PortfolioSheets.referencedPropertyNames(wb));
        parkingRows(plan, wb, existing, tenantId, true, errors);
    }

    /** The Units sheet's buildings and units: each existing one used, with the differences listed. */
    private static void unitRows(ImportPlan plan, Sheet unitsSheet, PortfolioExisting existing) {
        UnitsSheetColumns cols = UnitsSheetColumns.of(unitsSheet);
        Set<String> seenBuildings = new HashSet<>();
        Set<String> seenUnits = new HashSet<>();
        for (int i = 1; i <= unitsSheet.getLastRowNum(); i++) {
            Row row = unitsSheet.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row)) continue;
            int rowNum = i + 1;
            UnitsSheetColumns.Cells c = cols.read(row);
            if (c.property().isEmpty()) continue;
            if (!c.building().isEmpty() && seenBuildings.add(lower(c.property()) + "|" + lower(c.building()))) {
                Building b = existing.building(c.property(), c.building());
                if (b != null && b.getArchivedAt() != null) {
                    plan.add("Units", rowNum, ImportPlan.Kind.BUILDING, c.property() + " / " + c.building(),
                            ImportPlan.Action.ERROR, PortfolioExisting.archivedBuildingSentence(b.getNameEn(), c.property()));
                } else {
                    plan.add("Units", rowNum, ImportPlan.Kind.BUILDING, c.property() + " / " + c.building(),
                            b == null ? ImportPlan.Action.CREATE : ImportPlan.Action.REUSE,
                            b == null ? null : ImportPlan.reusedBuilding(b.getNameEn()), List.of(),
                            b == null ? null : b.getId());
                }
            }
            if (c.unitNumber().isEmpty()) continue;
            String label = c.property() + (c.building().isEmpty() ? "" : " / " + c.building()) + " / " + c.unitNumber();
            // Changeset 227: a unit of an archived property or building is refused with it.
            String archived = existing.archivedProblem(c.property(), c.building());
            if (archived != null) {
                plan.add("Units", rowNum, ImportPlan.Kind.UNIT, label, ImportPlan.Action.ERROR, archived);
                continue;
            }
            boolean twice = !seenUnits.add(lower(c.property()) + "|" + lower(c.building()) + "|"
                    + UnitRules.normalise(c.unitNumber()));
            Unit held = twice ? null : existing.unit(c.property(), c.building(), c.unitNumber());
            if (held == null) {
                plan.add("Units", rowNum, ImportPlan.Kind.UNIT, label, ImportPlan.Action.CREATE, null);
                continue;
            }
            List<ImportErrorDTO> scratch = new ArrayList<>();
            BigDecimal sqft = cols.sizeSqft(c, "Units", rowNum, scratch);
            BigDecimal rent = null;
            try {
                if (!c.expectedRent().isBlank()) rent = new BigDecimal(c.expectedRent().trim());
            } catch (NumberFormatException ignored) {
                // the validator reports it
            }
            List<ImportPlan.Difference> diffs = UnitDifferences.of(held, c.unitType(), scratch.isEmpty() ? sqft : null,
                    c.areaUnit().isBlank() ? null : AreaUnit.parseOrNull(c.areaUnit()), c.size(), rent,
                    UnitRules.normaliseDewa(c.dewa()));
            plan.add("Units", rowNum, ImportPlan.Kind.UNIT, label, ImportPlan.Action.REUSE,
                    ImportPlan.reusedUnit(held.getUnitNumber()), diffs, held.getId());
        }
    }

    /**
     * The Parking sheet: a bay the property already has is updated in place (its level,
     * covered flag and attached unit from the row), any other is created.
     */
    private void parkingRows(ImportPlan plan, Workbook wb, PortfolioExisting existing, UUID tenantId,
                             boolean keepExisting, List<ImportErrorDTO> errors) {
        Sheet sheet = PortfolioSheets.parking(wb);
        if (sheet == null) return;
        for (ParkingSheet.Row r : ParkingSheet.read(sheet, new ArrayList<>())) {
            Property p = existing.property(r.property());
            Optional<ParkingSpot> held = p == null ? Optional.empty()
                    : spots.findByTenantIdAndPropertyIdAndSpotNumber(tenantId, p.getId(), r.bay());
            String label = r.property() + " / " + r.bay() + (r.unit() == null || r.unit().isBlank() ? "" : " (unit " + r.unit() + ")");
            if (held.isPresent() && keepExisting) {
                existingBayRow(plan, r, p, held.get(), label, existing, tenantId, errors);
            } else if (held.isPresent()) {
                plan.add(PortfolioSheets.PARKING, r.rowNum(), ImportPlan.Kind.PARKING, label, ImportPlan.Action.REUSE,
                        "Uses existing bay " + r.bay() + ": its level, covered flag and attached unit are set from this row",
                        List.of(), held.get().getId());
            } else {
                plan.add(PortfolioSheets.PARKING, r.rowNum(), ImportPlan.Kind.PARKING, label, ImportPlan.Action.CREATE,
                        null);
            }
        }
    }

    /**
     * Review of #528 (I1): one cut-over Parking row naming a bay the property already has.
     * The bay's attachment, active flag and visitor flag go into the row's state, so a
     * bay attached, detached or retired between the preview and the Approve makes the
     * Approve stale.
     */
    private void existingBayRow(ImportPlan plan, ParkingSheet.Row r, Property p, ParkingSpot bay, String label,
                                PortfolioExisting existing, UUID tenantId, List<ImportErrorDTO> errors) {
        Map<UUID, String> towerNames = new java.util.HashMap<>();
        for (Building b : buildings.findByPropertyId(p.getId())) {
            if (tenantId.equals(b.getTenantId()) && b.getNameEn() != null) towerNames.put(b.getId(), b.getNameEn().trim());
        }
        List<UUID> bayTowerIds = spotScopes.findByParkingSpotId(bay.getId()).stream()
                .filter(s -> tenantId.equals(s.getTenantId()))
                .map(com.datagami.rentaxis.domain.entity.ParkingSpotBuildingScope::getBuildingId).toList();
        String bayTowers = bayTowerIds.stream().map(id -> towerNames.getOrDefault(id, "?")).sorted()
                .collect(java.util.stream.Collectors.joining(", "));
        List<ImportPlan.Difference> diffs = new ArrayList<>(com.datagami.rentaxis.core.service.ExistingBayRules
                .differences(bay, r, r.building() == null ? "" : r.building().trim(), bayTowers));
        String state = "attached=" + bay.getAttachedUnitId() + ";active=" + bay.isActive() + ";visitor=" + bay.isVisitor();

        if (r.unit() == null || r.unit().isBlank()) {
            if (bay.getAttachedUnitId() != null) {
                String number = units.findWithPlaceByTenantIdAndId(tenantId, bay.getAttachedUnitId())
                        .map(Unit::getUnitNumber).orElse("?");
                diffs.add(new ImportPlan.Difference("AttachedUnitNumber", "(none)", number));
            }
            plan.add(PortfolioSheets.PARKING, r.rowNum(), ImportPlan.Kind.PARKING, label, ImportPlan.Action.SKIP,
                    "Uses existing bay " + r.bay() + ": kept as it is; an import never detaches a bay", diffs,
                    bay.getId(), state);
            return;
        }
        List<Unit> candidates = r.building() == null || r.building().isBlank()
                ? existing.unitsNumbered(r.property(), r.unit())
                : java.util.Optional.ofNullable(existing.unit(r.property(), r.building(), r.unit())).stream().toList();
        Unit unit = candidates.size() == 1 ? candidates.get(0) : null;
        if (unit != null && unit.getId().equals(bay.getAttachedUnitId())) {
            plan.add(PortfolioSheets.PARKING, r.rowNum(), ImportPlan.Kind.PARKING, label, ImportPlan.Action.SKIP,
                    "Uses existing bay " + r.bay() + ": already attached to unit " + unit.getUnitNumber()
                            + "; its details are not changed", diffs, bay.getId(), state);
            return;
        }
        LocalDate today = LocalDate.now(clock);
        String problem = com.datagami.rentaxis.core.service.ExistingBayRules.attachProblem(bay, r.bay(),
                () -> bookings.existsOpenSpotBookingReaching(tenantId, bay.getId(), today));
        if (problem == null && unit != null && !bayTowerIds.isEmpty()
                && (unit.getBuilding() == null || !bayTowerIds.contains(unit.getBuilding().getId()))) {
            problem = "Unit " + unit.getUnitNumber() + " is not in the towers of parking bay '" + r.bay() + "'";
        }
        if (problem != null) {
            errors.add(new ImportErrorDTO(PortfolioSheets.PARKING, r.rowNum(), "AttachedUnitNumber", problem));
            plan.add(PortfolioSheets.PARKING, r.rowNum(), ImportPlan.Kind.PARKING, label, ImportPlan.Action.ERROR,
                    null, diffs, bay.getId(), state);
            return;
        }
        plan.add(PortfolioSheets.PARKING, r.rowNum(), ImportPlan.Kind.PARKING, label, ImportPlan.Action.REUSE,
                "Uses existing bay " + r.bay() + ": attached to unit " + r.unit()
                        + "; its level, covered flag, types and towers are not changed", diffs, bay.getId(), state);
    }

    private static Lease sameContract(List<Lease> open, String email, LocalDate start, LocalDate end) {
        if (open == null || start == null || end == null || !end.isAfter(start)) return null;
        for (Lease l : open) {
            if (PortfolioExisting.overlapping(List.of(l), start, end) != null
                    && PortfolioExisting.sameContract(l, email, start, end)) {
                return l;
            }
        }
        return null;
    }

    /** The portfolio validator's key for a Leases row (property, unit, renter email). */
    static String leaseKey(String propertyName, String unitNumber, String renterEmail) {
        return propertyName.trim().toLowerCase(Locale.ROOT) + "|" + unitNumber.trim().toLowerCase(Locale.ROOT)
                + "|" + renterEmail.trim().toLowerCase(Locale.ROOT);
    }

    private static String lower(String s) {
        return SheetCells.nameKey(s);
    }

    private static void requireTenant(UUID tenantId) {
        if (tenantId == null) {
            throw new IllegalStateException("Import plan without a tenant; refusing to run unscoped reads");
        }
    }

}
