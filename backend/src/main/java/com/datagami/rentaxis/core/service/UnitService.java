package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.util.Loaded;
import com.datagami.rentaxis.api.dto.UnitRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.datagami.rentaxis.domain.entity.enums.UnitType;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class UnitService {

    private final UnitRepository repository;
    private final TenantReferences refs;
    private final com.datagami.rentaxis.core.security.PropertyScope propertyScope;
    private final com.datagami.rentaxis.domain.repository.LeaseRepository leaseRepository;

    public UnitService(UnitRepository repository, TenantReferences refs,
                       com.datagami.rentaxis.core.security.PropertyScope propertyScope,
                       com.datagami.rentaxis.domain.repository.LeaseRepository leaseRepository) {
        this.propertyScope = propertyScope;
        this.leaseRepository = leaseRepository;
        this.repository = repository;
        this.refs = refs;
    }

    /**
     * Creates a unit from a request body. The property and building arrive as ids
     * and are resolved here, inside the transaction and the caller's tenant, before
     * anything is saved: another tenant's (or a missing) property or building is a
     * 404, and a building that is not on the property is a 400.
     */
    @Transactional
    public Unit createUnit(UnitRequest r) {
        // Break-it R3 ops3 F2: the field rules the CSV upload shares (UnitRules).
        List<String> problems = UnitRules.fieldProblems(r.unitNumber(), r.sizeSqft(), r.expectedRent(), r.actualRent());
        if (!problems.isEmpty()) {
            throw new BusinessRuleViolationException(problems.get(0));
        }
        if (r.property() == null) {
            throw new BusinessRuleViolationException("property.id is required");
        }
        String dewa = UnitRules.normaliseDewa(r.dewaPremiseNumber());
        requireValidDewa(dewa);
        Property property = refs.propertyOrNull(r.property());
        Building building = r.building() == null ? null : refs.building(r.building().id(), property);
        propertyScope.requireCanAccessProperty(property.getId());
        requireDewaFree(dewa, property.getTenantId(), null);

        // Break-it R3 ops3 F1: one unit number once per building (or per property
        // for a unit in no building), compared normalised.
        String number = UnitRules.display(r.unitNumber());
        if (takenNumbers(property, building).contains(UnitRules.normalise(number))) {
            throw numberTaken(number, property, building, null);
        }

        Unit u = new Unit();
        u.setProperty(property);
        u.setBuilding(building);
        u.setUnitNumber(number);
        if (r.type() != null) u.setType(r.type());
        u.setSizeSqft(r.sizeSqft());
        if (r.areaUnit() != null) u.setAreaUnit(r.areaUnit());
        u.setDewaPremiseNumber(dewa);
        if (r.status() != null) u.setStatus(r.status());
        if (r.expectedRent() != null) u.setExpectedRent(r.expectedRent());
        if (r.actualRent() != null) u.setActualRent(r.actualRent());
        u.setCurrentTenantName(r.currentTenantName());
        Unit saved = repository.save(u);
        flushTranslatingNumberClash(number, property, building, dewa);
        return Loaded.with(saved, Unit::getProperty, Unit::getBuilding);
    }

    /**
     * Sets, changes or clears (blank or null) a unit's DEWA premise number. Digits only,
     * 6 to 12; one number belongs to one unit in the tenant.
     */
    @Transactional
    public Unit setDewaPremiseNumber(UUID unitId, String raw) {
        Unit unit = repository.findById(unitId)
                .orElseThrow(() -> new com.datagami.rentaxis.api.exception.NotFoundException("Unit not found"));
        propertyScope.requireCanAccessUnit(unit, "Unit not found");
        String dewa = UnitRules.normaliseDewa(raw);
        requireValidDewa(dewa);
        requireDewaFree(dewa, unit.getTenantId(), unit.getId());
        unit.setDewaPremiseNumber(dewa);
        Unit saved = repository.save(unit);
        try {
            repository.flush();
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            if (isDewaIndexViolation(e)) throw dewaTaken(dewa);
            throw e;
        }
        return Loaded.with(saved, Unit::getProperty, Unit::getBuilding);
    }

    /**
     * Sets a unit's expected (asking) rent. It is the price the unit is offered at, so a
     * signed contract keeps its own rent: only the vacancy and revenue-at-capacity figures
     * read it.
     */
    @Transactional
    public Unit setExpectedRent(UUID unitId, BigDecimal rent) {
        requireValidRent(rent);
        Unit unit = repository.findById(unitId)
                .orElseThrow(() -> new com.datagami.rentaxis.api.exception.NotFoundException("Unit not found"));
        propertyScope.requireCanAccessUnit(unit, "Unit not found");
        unit.setExpectedRent(rent);
        return Loaded.with(repository.save(unit), Unit::getProperty, Unit::getBuilding);
    }

    /**
     * Sets the expected rent of every unit of each given type in the given projects (and,
     * when named, one building of a single project). Units of a type not in {@code rents}
     * keep their rent. Returns how many units changed per type.
     */
    @Transactional
    public Map<UnitType, Integer> bulkSetExpectedRent(List<UUID> propertyIds, UUID buildingId,
                                                      Map<UnitType, BigDecimal> rents) {
        if (propertyIds == null || propertyIds.isEmpty()) {
            throw new BusinessRuleViolationException("Choose at least one project");
        }
        if (rents == null || rents.isEmpty()) {
            throw new BusinessRuleViolationException("Enter a rent for at least one unit type");
        }
        rents.values().forEach(UnitService::requireValidRent);
        if (buildingId != null && propertyIds.size() != 1) {
            throw new BusinessRuleViolationException("A building can only be chosen with one project");
        }
        Map<UnitType, Integer> changed = new java.util.EnumMap<>(UnitType.class);
        rents.keySet().forEach(t -> changed.put(t, 0));
        for (UUID propertyId : new java.util.LinkedHashSet<>(propertyIds)) {
            Property property = refs.property(propertyId);
            propertyScope.requireCanAccessProperty(property.getId());
            Building building = buildingId == null ? null : refs.building(buildingId, property);
            for (Unit u : repository.findByPropertyId(property.getId())) {
                if (building != null && (u.getBuilding() == null || !building.getId().equals(u.getBuilding().getId()))) continue;
                BigDecimal rent = u.getType() == null ? null : rents.get(u.getType());
                if (rent == null) continue;
                u.setExpectedRent(rent);
                changed.merge(u.getType(), 1, Integer::sum);
            }
        }
        return changed;
    }

    private static void requireValidRent(BigDecimal rent) {
        if (rent == null) throw new BusinessRuleViolationException("Expected rent is required");
        String problem = UnitRules.rentProblem(rent);
        if (problem != null) throw new BusinessRuleViolationException("Expected rent: " + problem);
    }

    public static final String DEWA_TAKEN = "unit.dewaTaken";

    private static void requireValidDewa(String normalised) {
        UnitRules.dewaProblem(normalised).ifPresent(msg -> {
            throw new BusinessRuleViolationException(msg, UnitRules.DEWA_INVALID, java.util.Map.of());
        });
    }

    private void requireDewaFree(String dewa, UUID tenantId, UUID exceptUnitId) {
        if (dewa == null) return;
        boolean taken = repository.findByTenantIdAndDewaPremiseNumber(tenantId, dewa).stream()
                .anyMatch(o -> !o.getId().equals(exceptUnitId));
        if (taken) throw dewaTaken(dewa);
    }

    private static BusinessRuleViolationException dewaTaken(String dewa) {
        return new BusinessRuleViolationException("DEWA premise number " + dewa + " is already on another unit",
                DEWA_TAKEN, java.util.Map.of("dewaPremiseNumber", dewa));
    }

    private static boolean isDewaIndexViolation(Throwable e) {
        int depth = 0;
        for (Throwable t = e; t != null && depth++ < 16; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains("ux_units_tenant_dewa")) return true;
        }
        return false;
    }

    /** The normalised unit numbers already taken in the scope a new unit in {@code building} (or none) joins. */
    private java.util.Set<String> takenNumbers(Property property, Building building) {
        UUID tenantId = property.getTenantId();
        List<String> numbers = building != null
                ? repository.unitNumbersInBuilding(tenantId, building.getId())
                : repository.unitNumbersWithoutBuilding(tenantId, property.getId());
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (String n : numbers) keys.add(UnitRules.normalise(n));
        return keys;
    }

    /** "Unit 101 already exists in Tower A" — a 400 naming the clash, with a translatable code. */
    static BusinessRuleViolationException numberTaken(String number, Property property, Building building, Integer row) {
        String place = building != null ? building.getNameEn() : property.getNameEn();
        String message = (row != null ? "Row " + row + ": " : "")
                + "Unit " + number + " already exists in " + place;
        java.util.Map<String, Object> args = new java.util.LinkedHashMap<>();
        args.put("unitNumber", number);
        args.put("place", place);
        // Review r3B M7: the Arabic name too, for a client showing the refusal in Arabic.
        String placeAr = building != null ? building.getNameAr() : property.getNameAr();
        if (placeAr != null && !placeAr.isBlank()) args.put("placeAr", placeAr);
        return new BusinessRuleViolationException(message, UNIT_NUMBER_TAKEN, args);
    }

    public static final String UNIT_NUMBER_TAKEN = "unit.numberTaken";

    /**
     * Flushes now so that a second tab which passed the check at the same moment
     * meets changeset 157's unique index here, and gets the same readable refusal
     * rather than a constraint name.
     */
    private void flushTranslatingNumberClash(String number, Property property, Building building, String dewa) {
        try {
            repository.flush();
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            if (isDewaIndexViolation(e)) {
                throw dewaTaken(dewa);
            }
            if (isNumberIndexViolation(e)) {
                throw numberTaken(number, property, building, null);
            }
            throw e;
        }
    }

    static boolean isNumberIndexViolation(Throwable e) {
        int depth = 0;
        for (Throwable t = e; t != null && depth++ < 16; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains("uq_units_number_")) return true;
        }
        return false;
    }

    /**
     * Saves a unit built in code. Internal and test use only: its property and
     * building must already be managed rows of the caller's tenant. Request bodies
     * go through {@link #createUnit(UnitRequest)}.
     */
    @Transactional
    public Unit createUnit(Unit unit) {
        return repository.save(unit);
    }

    @Transactional(readOnly = true)
    public List<Unit> getUnitsByProperty(UUID propertyId) {
        // A property manager lists units of their own buildings only (audit D-F7):
        // another building's list, with its current tenants' names, is empty.
        if (!propertyScope.canAccessProperty(propertyId)) {
            return List.of();
        }
        return withOccupancy(repository.findByPropertyId(propertyId));
    }

    @Transactional(readOnly = true)
    public List<Unit> getAllUnits() {
        return withOccupancy(propertyScope.filter(repository.findAll(),
                u -> u.getProperty() != null ? u.getProperty().getId() : null));
    }

    private static final org.springframework.data.domain.Sort UNIT_ORDER = org.springframework.data.domain.Sort.by(
            org.springframework.data.domain.Sort.Order.asc("property.nameEn"),
            org.springframework.data.domain.Sort.Order.asc("unitNumber"),
            org.springframework.data.domain.Sort.Order.asc("id"));

    /**
     * {@code GET /units/paged} (scale P1-3): the same rows as {@code GET /units} — occupancy
     * filled, property and building on each — filtered, searched and paged in the database.
     * A property manager sees their buildings only; naming another building is an empty page.
     */
    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<Unit> searchPaged(String q, UUID propertyId,
            com.datagami.rentaxis.domain.entity.enums.UnitStatus status, String floor, int page, int size) {
        return searchPaged(q, propertyId, null, status, floor, page, size);
    }

    /** S16-02: {@code buildingId} narrows to one tower (Building) of the property. */
    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<Unit> searchPaged(String q, UUID propertyId, UUID buildingId,
            com.datagami.rentaxis.domain.entity.enums.UnitStatus status, String floor, int page, int size) {
        org.springframework.data.domain.Pageable pageable = com.datagami.rentaxis.core.util.Search.page(page, size, UNIT_ORDER);
        if (propertyId != null && !propertyScope.canAccessProperty(propertyId)) {
            return org.springframework.data.domain.Page.empty(pageable);
        }
        List<UUID> scoped = propertyScope.scopedPropertyIds();
        org.springframework.data.domain.Page<Unit> rows = repository.searchPaged(
                com.datagami.rentaxis.core.util.Search.requireTenant(), propertyId, buildingId, status, null,
                floor == null || floor.isBlank() ? null : floor.trim() + "%",
                com.datagami.rentaxis.core.util.Search.like(q), scoped == null,
                com.datagami.rentaxis.core.util.Search.scopeIds(scoped), pageable);
        withOccupancy(rows.getContent());
        return rows;
    }

    /** {@code GET /units/search} (scale P1-6): the first {@code limit} matches for a picker. */
    @Transactional(readOnly = true)
    public List<com.datagami.rentaxis.api.dto.lookup.UnitOptionDTO> search(String q, UUID propertyId,
            com.datagami.rentaxis.domain.entity.enums.UnitStatus status, int limit) {
        return search(q, propertyId, null, status, limit);
    }

    /**
     * {@link #search(String, UUID, com.datagami.rentaxis.domain.entity.enums.UnitStatus, int)}
     * narrowed to one building (demo feedback 2026-09-29: the contract wizard's
     * Building filter). The query is tenant-bound, so another Organisation's
     * building id matches nothing.
     */
    @Transactional(readOnly = true)
    public List<com.datagami.rentaxis.api.dto.lookup.UnitOptionDTO> search(String q, UUID propertyId, UUID buildingId,
            com.datagami.rentaxis.domain.entity.enums.UnitStatus status, int limit) {
        return search(q, propertyId, buildingId, status, null, limit);
    }

    /** As above, never offering units in {@code excludeStatus} (QA-37). */
    @Transactional(readOnly = true)
    public List<com.datagami.rentaxis.api.dto.lookup.UnitOptionDTO> search(String q, UUID propertyId, UUID buildingId,
            com.datagami.rentaxis.domain.entity.enums.UnitStatus status,
            com.datagami.rentaxis.domain.entity.enums.UnitStatus excludeStatus, int limit) {
        if (propertyId != null && !propertyScope.canAccessProperty(propertyId)) {
            return List.of();
        }
        List<UUID> scoped = propertyScope.scopedPropertyIds();
        return repository.searchPaged(com.datagami.rentaxis.core.util.Search.requireTenant(), propertyId,
                        buildingId, status, excludeStatus, null, com.datagami.rentaxis.core.util.Search.like(q), scoped == null,
                        com.datagami.rentaxis.core.util.Search.scopeIds(scoped),
                        org.springframework.data.domain.PageRequest.of(0, com.datagami.rentaxis.core.util.Search.limit(limit), UNIT_ORDER))
                .getContent().stream().map(UnitService::option).toList();
    }

    /** {@code GET /units/names} (scale P1-6): the named units the caller may see, at most 200 ids. */
    @Transactional(readOnly = true)
    public List<com.datagami.rentaxis.api.dto.lookup.UnitOptionDTO> names(List<UUID> ids) {
        List<UUID> wanted = com.datagami.rentaxis.core.util.Search.names(ids);
        if (wanted.isEmpty()) return List.of();
        List<UUID> scoped = propertyScope.scopedPropertyIds();
        return repository.findNamed(com.datagami.rentaxis.core.util.Search.requireTenant(), wanted,
                        scoped == null, com.datagami.rentaxis.core.util.Search.scopeIds(scoped))
                .stream().map(UnitService::option).toList();
    }

    private static com.datagami.rentaxis.api.dto.lookup.UnitOptionDTO option(Unit u) {
        Property p = u.getProperty();
        Building b = u.getBuilding();
        return new com.datagami.rentaxis.api.dto.lookup.UnitOptionDTO(u.getId(), u.getUnitNumber(),
                p == null ? null : p.getId(), p == null ? null : p.getNameEn(),
                p == null || p.getType() == null ? null : p.getType().name(),
                b == null ? null : b.getId(), b == null ? null : b.getNameEn(),
                u.getStatus() == null ? null : u.getStatus().name());
    }

    /**
     * F14-01: fills each unit's date-based occupancy from its posted leases, in one
     * query. A lease posted today for next month reserves the unit; it occupies it
     * from its start date.
     */
    List<Unit> withOccupancy(List<Unit> units) {
        if (units.isEmpty()) return units;
        java.time.LocalDate today = java.time.LocalDate.now();
        java.util.Map<UUID, List<com.datagami.rentaxis.domain.entity.Lease>> byUnit = new java.util.HashMap<>();
        leaseRepository.currentOrUpcomingOnUnits(units.stream().map(Unit::getId).toList(), today)
                .forEach(l -> byUnit.computeIfAbsent(l.getUnit().getId(), k -> new java.util.ArrayList<>()).add(l));
        for (Unit u : units) {
            List<com.datagami.rentaxis.domain.entity.Lease> leases = byUnit.getOrDefault(u.getId(), List.of());
            boolean covered = leases.stream().anyMatch(l -> l.getStartDate() == null || !l.getStartDate().isAfter(today));
            com.datagami.rentaxis.domain.entity.Lease next = leases.stream()
                    .filter(l -> l.getStartDate() != null && l.getStartDate().isAfter(today)
                            && l.getStatus() != com.datagami.rentaxis.domain.entity.enums.LeaseStatus.RENEWED)
                    .min(java.util.Comparator.comparing(com.datagami.rentaxis.domain.entity.Lease::getStartDate))
                    .orElse(null);
            u.setOccupancy(occupancyOf(u.getStatus(), covered, next != null));
            u.setNextLeaseStart(next != null ? next.getStartDate() : null);
            u.setNextTenantName(next != null && next.getRenter() != null ? next.getRenter().getNameEn() : null);
        }
        // Serialised with their property and building after this transaction ends (OSIV off).
        return Loaded.all(units, Unit::getProperty, Unit::getBuilding);
    }

    static String occupancyOf(com.datagami.rentaxis.domain.entity.enums.UnitStatus status, boolean covered,
                              boolean upcoming) {
        if (covered) return "OCCUPIED";
        if (upcoming) return "RESERVED";
        return status == com.datagami.rentaxis.domain.entity.enums.UnitStatus.MAINTENANCE ? "MAINTENANCE" : "VACANT";
    }

    /**
     * The CSV import. {@code propertyId} and {@code buildingId} are request
     * parameters, so they are resolved in the caller's tenant exactly as
     * {@link #createUnit(UnitRequest)} resolves its body: they used to become
     * id-only stubs that Hibernate wrote as foreign keys unchecked. Every row
     * takes the resolved property and building; nothing a row carries overrides
     * them.
     */
    @Transactional
    public List<Unit> bulkCreateUnits(UUID propertyId, UUID buildingId, List<Unit> units) {
        return bulkCreateUnits(propertyId, buildingId, units, null);
    }

    /**
     * Break-it R3 ops3 F1/F2: every row meets the rules Add Unit applies — the field
     * rules ({@link UnitRules#fieldProblems}) and one unit number once per building
     * (or per property), against the units already there and the file's other rows.
     * Any refused row refuses the file: nothing is saved, and
     * {@link UnitRowsRejectedException} lists every row's reason.
     *
     * @param rowNumbers the file row of each unit, for the messages; null numbers them from row 2
     */
    @Transactional
    public List<Unit> bulkCreateUnits(UUID propertyId, UUID buildingId, List<Unit> units, List<Integer> rowNumbers) {
        return bulkCreateUnitsInBuildings(propertyId,
                java.util.Collections.nCopies(units.size(), buildingId), units, rowNumbers);
    }

    /**
     * {@link #bulkCreateUnits} with a building per row (client demo 2026-12-01: the CSV's
     * optional Building column); a null entry puts that unit on the property without a
     * building. Unit numbers are checked once per building. A DEWA premise number on a
     * unit (set by the caller) must be valid, once in the file and not on another unit
     * of the organisation.
     */
    @Transactional
    public List<Unit> bulkCreateUnitsInBuildings(UUID propertyId, List<UUID> buildingIds, List<Unit> units,
                                                 List<Integer> rowNumbers) {
        Property property = refs.property(propertyId);
        java.util.Map<UUID, Building> buildings = new java.util.HashMap<>();
        java.util.Map<UUID, java.util.Set<String>> takenByBuilding = new java.util.HashMap<>();
        java.util.Set<String> takenWithout = null;
        java.util.Map<String, Integer> seen = new java.util.HashMap<>();
        java.util.Map<String, Integer> seenDewa = new java.util.LinkedHashMap<>();
        List<String> errors = new java.util.ArrayList<>();
        for (int i = 0; i < units.size(); i++) {
            Unit unit = units.get(i);
            int row = rowNumbers != null ? rowNumbers.get(i) : i + 2;
            UUID buildingId = buildingIds.get(i);
            Building building = buildingId == null ? null
                    : buildings.computeIfAbsent(buildingId, id -> refs.building(id, property));
            java.util.Set<String> taken;
            if (building == null) {
                if (takenWithout == null) takenWithout = takenNumbers(property, null);
                taken = takenWithout;
            } else {
                taken = takenByBuilding.computeIfAbsent(building.getId(), id -> takenNumbers(property, building));
            }
            for (String problem : UnitRules.fieldProblems(unit.getUnitNumber(), unit.getSizeSqft(),
                    unit.getExpectedRent(), unit.getActualRent())) {
                errors.add("Row " + row + ": " + problem);
            }
            String dewa = UnitRules.normaliseDewa(unit.getDewaPremiseNumber());
            unit.setDewaPremiseNumber(dewa);
            if (dewa != null) {
                java.util.Optional<String> dewaProblem = UnitRules.dewaProblem(dewa);
                if (dewaProblem.isPresent()) {
                    errors.add("Row " + row + ": " + dewaProblem.get());
                } else if (seenDewa.containsKey(dewa)) {
                    errors.add("Row " + row + ": DEWA premise number " + dewa + " is listed twice in this file (also row "
                            + seenDewa.get(dewa) + ")");
                } else {
                    seenDewa.put(dewa, row);
                }
            }
            String number = UnitRules.display(unit.getUnitNumber());
            if (number == null || number.isEmpty()) continue;
            String key = (building == null ? "" : building.getId().toString()) + "|" + UnitRules.normalise(number);
            if (taken.contains(UnitRules.normalise(number))) {
                errors.add(numberTaken(number, property, building, row).getMessage());
            } else if (seen.containsKey(key)) {
                errors.add("Row " + row + ": Unit " + number + " is listed twice in this file (also row "
                        + seen.get(key) + ")");
            } else {
                seen.put(key, row);
            }
            unit.setUnitNumber(number);
            unit.setProperty(property);
            unit.setBuilding(building);
        }
        if (!seenDewa.isEmpty()) {
            for (Unit held : repository.findByTenantIdAndDewaPremiseNumberIn(property.getTenantId(), seenDewa.keySet())) {
                errors.add("Row " + seenDewa.get(held.getDewaPremiseNumber()) + ": DEWA premise number "
                        + held.getDewaPremiseNumber() + " is already on another unit");
            }
        }
        if (!errors.isEmpty()) {
            throw new UnitRowsRejectedException(errors);
        }
        List<Unit> saved = repository.saveAll(units);
        try {
            repository.flush();
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            if (isNumberIndexViolation(e) || isDewaIndexViolation(e)) {
                // Another upload or Add Unit took one of these numbers meanwhile.
                throw new UnitRowsRejectedException(List.of(
                        "A unit number in this file was just added elsewhere; nothing was saved. Upload again to see which."));
            }
            throw e;
        }
        return saved;
    }
}
