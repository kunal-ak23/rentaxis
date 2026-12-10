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

    public WorkbookPlanner(PropertyRepository properties, UnitRepository units, BuildingRepository buildings,
                           RenterRepository renters, LeaseRepository leases, ParkingSpotRepository spots) {
        this.properties = properties;
        this.units = units;
        this.buildings = buildings;
        this.renters = renters;
        this.leases = leases;
        this.spots = spots;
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
        PortfolioExisting existing = PortfolioExisting.load(tenantId, properties, units, propertyNames(wb))
                .withBuildings(buildings);

        Set<String> seenProperties = new HashSet<>();
        for (int i = 1; i <= propertiesSheet.getLastRowNum(); i++) {
            Row row = propertiesSheet.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row)) continue;
            String name = SheetCells.getCellString(row, 0);
            if (name.isEmpty() || !seenProperties.add(name)) continue;
            Property held = existing.property(name);
            if (held != null) {
                plan.add("Properties", i + 1, ImportPlan.Kind.PROPERTY, name, ImportPlan.Action.REUSE,
                        "Uses existing property '" + held.getNameEn() + "': its details are not changed", List.of(),
                        held.getId());
            } else {
                plan.add("Properties", i + 1, ImportPlan.Kind.PROPERTY, name,
                        existing.propertiesNamed(name) > 1 ? ImportPlan.Action.ERROR : ImportPlan.Action.CREATE, null);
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
                        "Uses existing renter '" + matches.get(0).getNameEn() + "': their details are not changed",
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
            String label = "Unit " + unitNumber + " / " + email;
            LocalDate start = SheetCells.parseDateOrNull(SheetCells.cell(row, hi, "StartDate"));
            LocalDate end = SheetCells.parseDateOrNull(SheetCells.cell(row, hi, "EndDate"));
            Unit u = existing.unit(property, SheetCells.cell(row, hi, "BuildingName"), unitNumber);
            Lease same = sameContract(u == null ? null : open.get(u.getId()), email, start, end);
            if (same != null) {
                skippedLeases.add(leaseKey(property, unitNumber, email));
                plan.add(contractsSheet.getSheetName(), i + 1, ImportPlan.Kind.CONTRACT, label, ImportPlan.Action.SKIP,
                        PortfolioExisting.contractSentence(unitNumber, property, same)
                                + ". It is this row's contract, so it is not imported again (nor its Cheques rows)",
                        List.of(), same.getId());
            } else {
                plan.add(contractsSheet.getSheetName(), i + 1, ImportPlan.Kind.CONTRACT, label,
                        ImportPlan.Action.CREATE, null);
            }
        }

        Sheet cheques = wb.getSheet("Cheques");
        if (cheques != null) {
            SheetCells.HeaderIndex ch = new SheetCells.HeaderIndex(cheques);
            for (int i = 1; i <= cheques.getLastRowNum(); i++) {
                Row row = cheques.getRow(i);
                if (row == null || SheetCells.isRowEmpty(row)) continue;
                String key = leaseKey(SheetCells.cell(row, ch, "PropertyName"), SheetCells.cell(row, ch, "UnitNumber"),
                        SheetCells.cell(row, ch, "RenterEmail"));
                boolean skip = skippedLeases.contains(key);
                plan.add("Cheques", i + 1, ImportPlan.Kind.CHEQUE, "Unit " + SheetCells.cell(row, ch, "UnitNumber")
                                + " #" + SheetCells.cell(row, ch, "InstallmentNo"),
                        skip ? ImportPlan.Action.SKIP : ImportPlan.Action.CREATE,
                        skip ? "Its contract is already in the system, so its cheque rows are not imported" : null);
            }
        }

        parkingRows(plan, wb, existing, tenantId);
        return plan;
    }

    /** The cut-over workbook's Parking rows, added to the plan its validator recorded. */
    @Transactional(readOnly = true)
    public void planParking(ImportPlan plan, Workbook wb, UUID tenantId) {
        requireTenant(tenantId);
        if (PortfolioSheets.parking(wb) == null) return;
        PortfolioExisting existing = PortfolioExisting.load(tenantId, properties, units, propertyNames(wb));
        parkingRows(plan, wb, existing, tenantId);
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
                plan.add("Units", rowNum, ImportPlan.Kind.BUILDING, c.property() + " / " + c.building(),
                        b == null ? ImportPlan.Action.CREATE : ImportPlan.Action.REUSE,
                        b == null ? null : "Uses existing building '" + b.getNameEn() + "'", List.of(),
                        b == null ? null : b.getId());
            }
            if (c.unitNumber().isEmpty()) continue;
            String label = c.property() + (c.building().isEmpty() ? "" : " / " + c.building()) + " / " + c.unitNumber();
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
                    "Uses existing unit " + held.getUnitNumber() + ": its details are not changed", diffs, held.getId());
        }
    }

    /**
     * The Parking sheet: a bay the property already has is updated in place (its level,
     * covered flag and attached unit from the row), any other is created.
     */
    private void parkingRows(ImportPlan plan, Workbook wb, PortfolioExisting existing, UUID tenantId) {
        Sheet sheet = PortfolioSheets.parking(wb);
        if (sheet == null) return;
        for (ParkingSheet.Row r : ParkingSheet.read(sheet, new ArrayList<>())) {
            Property p = existing.property(r.property());
            Optional<ParkingSpot> held = p == null ? Optional.empty()
                    : spots.findByTenantIdAndPropertyIdAndSpotNumber(tenantId, p.getId(), r.bay());
            String label = r.property() + " / " + r.bay() + (r.unit() == null || r.unit().isBlank() ? "" : " (unit " + r.unit() + ")");
            if (held.isPresent()) {
                plan.add(PortfolioSheets.PARKING, r.rowNum(), ImportPlan.Kind.PARKING, label, ImportPlan.Action.REUSE,
                        "Uses existing bay " + r.bay() + ": its level, covered flag and attached unit are set from this row",
                        List.of(), held.get().getId());
            } else {
                plan.add(PortfolioSheets.PARKING, r.rowNum(), ImportPlan.Kind.PARKING, label, ImportPlan.Action.CREATE,
                        null);
            }
        }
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

    private static Set<String> propertyNames(Workbook wb) {
        Set<String> out = new LinkedHashSet<>();
        Sheet sheet = wb.getSheet("Properties");
        if (sheet == null) return out;
        for (int i = 1; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row)) continue;
            String name = SheetCells.getCellString(row, 0);
            if (!name.isEmpty()) out.add(name);
        }
        return out;
    }

    /** The portfolio validator's key for a Leases row (property, unit, renter email). */
    static String leaseKey(String propertyName, String unitNumber, String renterEmail) {
        return propertyName.trim().toLowerCase(Locale.ROOT) + "|" + unitNumber.trim().toLowerCase(Locale.ROOT)
                + "|" + renterEmail.trim().toLowerCase(Locale.ROOT);
    }

    private static String lower(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }

    private static void requireTenant(UUID tenantId) {
        if (tenantId == null) {
            throw new IllegalStateException("Import plan without a tenant; refusing to run unscoped reads");
        }
    }

}
