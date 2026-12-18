package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * What the organisation already holds that a v1 portfolio workbook names (7 Dec 2026
 * meeting: a live cut-off import into an organisation that already had some of it).
 *
 * <ul>
 *   <li>a <b>property</b> of the same name (case ignored) is used, not refused: the
 *       sheet's units are added to it and its own fields are left as they are;</li>
 *   <li>a <b>unit</b> of that property with the same number in the same building (or in
 *       no building) is used, not duplicated, and its fields are left as they are;</li>
 *   <li>a <b>renter</b> with the same email (trimmed, case ignored) is used, when exactly
 *       one renter holds it — {@code renters.email} is not unique, and a contract is
 *       never attached to a guess (the cut-over's {@code CutoverRenterMatcher} rule);</li>
 *   <li>a <b>contract</b>: an open lease on the unit whose term overlaps the row's is
 *       either the same contract (same renter, same dates — a re-upload, skipped) or a
 *       clash (refused).</li>
 * </ul>
 *
 * <p>The validator and the persist phase both build one, so the row the validator
 * approved is the row the persist phase writes. Every query names the tenant: the
 * validator runs on the import executor's thread, outside a transaction, where the
 * Hibernate tenant filter is not on.</p>
 */
public final class PortfolioExisting {

    /**
     * The statuses of a lease that still holds its unit for its term. DRAFT and
     * PENDING_SIGNATURE count: an import's ACTIVE row that could not post stays DRAFT,
     * and uploading the same file again must not write it a second time.
     */
    public static final Set<LeaseStatus> OPEN = EnumSet.of(LeaseStatus.DRAFT, LeaseStatus.PENDING_SIGNATURE,
            LeaseStatus.ACTIVE, LeaseStatus.NOTICE_GIVEN, LeaseStatus.ON_HOLD);

    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private final UUID tenantId;
    /** Lower-cased name to the organisation's properties of that name. */
    private final Map<String, List<Property>> propertiesByName = new HashMap<>();
    /** {@link #placeKey} to the existing unit. */
    private final Map<String, Unit> unitsByPlace = new HashMap<>();
    /** Property id and lower-cased building name to the existing building; filled by {@link #withBuildings}. */
    private final Map<String, com.datagami.rentaxis.domain.entity.Building> buildingsByPlace = new HashMap<>();

    private PortfolioExisting(UUID tenantId) {
        this.tenantId = tenantId;
    }

    /** The properties named on the sheet that the organisation has, and their units. */
    public static PortfolioExisting load(UUID tenantId, PropertyRepository properties, UnitRepository units,
                                  Collection<String> sheetPropertyNames) {
        if (tenantId == null) {
            throw new IllegalStateException("Portfolio import ran without a tenant context; refusing to run unscoped queries");
        }
        PortfolioExisting out = new PortfolioExisting(tenantId);
        Set<String> lower = new HashSet<>();
        for (String n : sheetPropertyNames) {
            String key = SheetCells.nameKey(n);
            if (!key.isEmpty()) lower.add(key);
        }
        if (lower.isEmpty()) return out;
        for (Property p : properties.findByTenantIdAndNameEnLowerIn(tenantId, lower)) {
            if (p.getNameEn() == null) continue;
            out.propertiesByName.computeIfAbsent(SheetCells.nameKey(p.getNameEn()), k -> new ArrayList<>()).add(p);
        }
        List<UUID> usable = out.propertiesByName.values().stream()
                .filter(l -> l.size() == 1).map(l -> l.get(0).getId()).filter(Objects::nonNull).toList();
        if (!usable.isEmpty()) {
            for (Unit u : units.findWithPlaceByTenantIdAndPropertyIdIn(tenantId, usable)) {
                String building = u.getBuilding() == null ? "" : u.getBuilding().getNameEn();
                out.unitsByPlace.putIfAbsent(placeKey(u.getProperty().getId(), building, u.getUnitNumber()), u);
            }
        }
        return out;
    }

    /** The organisation's one property of this name, or null (none, or more than one). */
    public Property property(String name) {
        List<Property> held = propertiesByName.get(lower(name));
        return held == null || held.size() != 1 ? null : held.get(0);
    }

    /** How many of the organisation's properties carry this name (case ignored). */
    public int propertiesNamed(String name) {
        List<Property> held = propertiesByName.get(lower(name));
        return held == null ? 0 : held.size();
    }

    /** The existing unit at this place of an existing property, or null. */
    public Unit unit(String propertyName, String buildingName, String unitNumber) {
        Property p = property(propertyName);
        if (p == null) return null;
        return unitsByPlace.get(placeKey(p.getId(), buildingName, unitNumber));
    }

    /**
     * The existing property's units with this number in any building: a Parking row
     * with no BuildingName names its unit this way. Compared as {@link #placeKey} does.
     */
    public List<Unit> unitsNumbered(String propertyName, String unitNumber) {
        Property p = property(propertyName);
        if (p == null || unitNumber == null) return List.of();
        String wanted = UnitRules.normalise(unitNumber).toLowerCase(Locale.ROOT);
        List<Unit> out = new ArrayList<>();
        for (Unit u : unitsByPlace.values()) {
            if (u.getProperty() != null && p.getId().equals(u.getProperty().getId()) && u.getUnitNumber() != null
                    && UnitRules.normalise(u.getUnitNumber()).toLowerCase(Locale.ROOT).equals(wanted)) {
                out.add(u);
            }
        }
        return out;
    }

    /**
     * Ruling 10 Dec 2026 (the cut-over reuses, too): the existing properties' own
     * buildings, by name (case ignored), so a building the organisation already has is
     * used and a building with no units yet is not made twice. Each building is read
     * through a property {@link #load} proved to be this tenant's, and compared again.
     */
    public PortfolioExisting withBuildings(com.datagami.rentaxis.domain.repository.BuildingRepository buildings) {
        // Null: only the buildings the loaded units name (a unit test's hand-built service).
        for (List<Property> held : buildings == null ? List.<List<Property>>of() : propertiesByName.values()) {
            if (held.size() != 1 || held.get(0).getId() == null) continue;
            for (com.datagami.rentaxis.domain.entity.Building b : buildings.findByPropertyId(held.get(0).getId())) {
                if (b.getNameEn() == null || !tenantId.equals(b.getTenantId())) continue;
                buildingsByPlace.putIfAbsent(held.get(0).getId() + "|" + lower(b.getNameEn()), b);
            }
        }
        for (Unit u : unitsByPlace.values()) {
            if (u.getBuilding() != null && u.getBuilding().getNameEn() != null) {
                buildingsByPlace.putIfAbsent(u.getProperty().getId() + "|" + lower(u.getBuilding().getNameEn()), u.getBuilding());
            }
        }
        return this;
    }

    /** The existing property's building of this name, or null (needs {@link #withBuildings}). */
    public com.datagami.rentaxis.domain.entity.Building building(String propertyName, String buildingName) {
        Property p = property(propertyName);
        if (p == null || buildingName == null || buildingName.isBlank()) return null;
        return buildingsByPlace.get(p.getId() + "|" + lower(buildingName));
    }

    /**
     * Safe delete (changeset 227): an archived property or building is neither reused
     * nor shadowed by a new one of the same name. The row naming it is refused with
     * this sentence, so a partial import drops it; nothing is created twice.
     * Null when neither the property nor the building (blank: none) is archived.
     */
    public String archivedProblem(String propertyName, String buildingName) {
        Property p = property(propertyName);
        if (p != null && p.getArchivedAt() != null) return archivedPropertySentence(p.getNameEn());
        com.datagami.rentaxis.domain.entity.Building b = building(propertyName, buildingName);
        if (b != null && b.getArchivedAt() != null) return archivedBuildingSentence(b.getNameEn(), propertyName);
        return null;
    }

    public static String archivedPropertySentence(String name) {
        return "Property '" + name + "' is archived. Unarchive it first, or use another name.";
    }

    public static String archivedBuildingSentence(String building, String property) {
        return "Building '" + building + "' of '" + property + "' is archived. Unarchive it first, or use another name.";
    }

    /** The same refusal for a unit the persist phase is about to write a contract on. */
    public static String archivedProblem(Unit unit) {
        if (unit == null) return null;
        if (unit.getProperty() != null && unit.getProperty().getArchivedAt() != null) {
            return archivedPropertySentence(unit.getProperty().getNameEn());
        }
        if (unit.getBuilding() != null && unit.getBuilding().getArchivedAt() != null) {
            return archivedBuildingSentence(unit.getBuilding().getNameEn(),
                    unit.getProperty() == null ? "" : unit.getProperty().getNameEn());
        }
        return null;
    }

    /** One unit number in one building of one property — compared the way Add Unit compares it. */
    public static String placeKey(UUID propertyId, String buildingName, String unitNumber) {
        return propertyId + "|" + lower(buildingName) + "|" + UnitRules.normalise(unitNumber == null ? "" : unitNumber);
    }

    /** The organisation's renters for each of these emails, keyed by the trimmed, lower-cased email. */
    public Map<String, List<Renter>> renters(RenterRepository renters, Collection<String> emails) {
        Set<String> lower = new HashSet<>();
        for (String e : emails) {
            if (e != null && !e.isBlank()) lower.add(lower(e));
        }
        Map<String, List<Renter>> out = new HashMap<>();
        if (lower.isEmpty()) return out;
        for (Renter r : renters.findByTenantIdAndEmailNormalisedIn(tenantId, lower)) {
            if (r.getEmail() == null) continue;
            out.computeIfAbsent(lower(r.getEmail()), k -> new ArrayList<>()).add(r);
        }
        return out;
    }

    /** The open leases ({@link #OPEN}) on each of these units, renter loaded. */
    public Map<UUID, List<Lease>> openLeases(LeaseRepository leases, Collection<UUID> unitIds) {
        Map<UUID, List<Lease>> out = new HashMap<>();
        if (unitIds.isEmpty()) return out;
        for (Lease l : leases.findWithRenterByTenantIdAndUnitIdInAndStatusIn(tenantId, unitIds, OPEN)) {
            out.computeIfAbsent(l.getUnit().getId(), k -> new ArrayList<>()).add(l);
        }
        return out;
    }

    /** The first of these leases whose term overlaps start..end (both inclusive), or null. */
    public static Lease overlapping(List<Lease> leases, LocalDate start, LocalDate end) {
        if (leases == null || start == null || end == null) return null;
        for (Lease l : leases) {
            if (l.getStartDate() == null || l.getEndDate() == null) continue;
            if (!l.getStartDate().isAfter(end) && !l.getEndDate().isBefore(start)) return l;
        }
        return null;
    }

    /**
     * What a row that is a contract already in the system says (the file uploaded again),
     * after {@link #contractSentence}. Owner, 18 Dec 2026: its Cheques rows are not
     * imported again, but a Status that moves a cheque not yet cleared forward is applied
     * ({@code ChequeStatusReupload}).
     */
    public static final String SAME_CONTRACT = ". It is this row's contract, so it is not imported again; of its"
            + " Cheques rows, only a changed Status is applied, to cheques not yet cleared";

    /** Whether the lease is this row's contract again: same renter email, same start, same end. */
    public static boolean sameContract(Lease l, String renterEmail, LocalDate start, LocalDate end) {
        String held = l.getRenter() == null ? null : l.getRenter().getEmail();
        return held != null && lower(held).equals(lower(renterEmail))
                && start.equals(l.getStartDate()) && end.equals(l.getEndDate());
    }

    /** "Unit G01 in Marina Heights already has a contract from 01/01/2026 to 31/12/2026 (Ahmed Ali, ACTIVE)". */
    public static String contractSentence(String unitNumber, String propertyName, Lease l) {
        String who = l.getRenter() == null ? null : l.getRenter().getNameEn();
        return "Unit " + unitNumber + " in " + propertyName + " already has a contract from "
                + DMY.format(l.getStartDate()) + " to " + DMY.format(l.getEndDate())
                + " (" + (who == null || who.isBlank() ? "" : who + ", ") + l.getStatus() + ")";
    }

    public static String dmy(LocalDate d) {
        return d == null ? "" : DMY.format(d);
    }

    private static String lower(String s) {
        return SheetCells.nameKey(s);
    }
}
