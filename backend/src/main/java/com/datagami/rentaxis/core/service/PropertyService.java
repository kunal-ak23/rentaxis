package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.BulkPropertyImportResultDTO;
import com.datagami.rentaxis.api.dto.ManagerSummaryDTO;
import com.datagami.rentaxis.api.dto.PropertyStatsDTO;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.Emirate;
import com.datagami.rentaxis.domain.entity.enums.PropertyType;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitType;
import com.datagami.rentaxis.domain.repository.BuildingRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class PropertyService {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(PropertyService.class);

    /**
     * Name of the partial unique index added in migration 60b. Kept as a
     * constant so the catch-block in {@link #createProperty(Property)} stays
     * in sync if the index is ever renamed in a future migration. If you
     * rename the index, update both this constant AND the migration; ideally
     * extract the constant into a shared `IndexNames` class colocated with
     * migrations so the coupling is explicit at code-search time.
     */
    static final String UX_NAME_EN_LOWER = "ux_properties_tenant_name_en_lower";

    private final PropertyRepository repository;
    private final UnitRepository unitRepository;
    private final BuildingRepository buildingRepository;
    private final com.datagami.rentaxis.core.security.PropertyScope propertyScope;
    private final UserService userService;
    private final PropertyAccountService propertyAccountService;

    public PropertyService(PropertyRepository repository, UnitRepository unitRepository,
            BuildingRepository buildingRepository,
            com.datagami.rentaxis.core.security.PropertyScope propertyScope,
            UserService userService,
            PropertyAccountService propertyAccountService) {
        this.repository = repository;
        this.unitRepository = unitRepository;
        this.buildingRepository = buildingRepository;
        this.propertyScope = propertyScope;
        this.userService = userService;
        this.propertyAccountService = propertyAccountService;
    }

    /** Creates the bays named in the import CSV's optional ParkingSpots column (client demo 2026-12-01). */
    private FacilityService facilityService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFacilityService(FacilityService facilityService) {
        this.facilityService = facilityService;
    }

    @Transactional
    public Property createProperty(Property property) {
        // Within-tenant uniqueness on name_en is enforced by the partial
        // unique index added in migration 60. Catch the DataIntegrityViolation
        // and translate it to a user-friendly IllegalArgumentException so
        // controllers can surface a 400 with a clear message instead of a
        // 500 with a Postgres error string.
        try {
            Property saved = repository.save(property);
            // Spec §5.3: a new building gets its own ledger accounts the moment it
            // exists, from the tenant's template. No-ops with a warning when the
            // tenant has no template yet, so a property can still be created
            // before the chart of accounts is seeded.
            propertyAccountService.generateMissing(saved.getId());
            return saved;
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            String msg = e.getMostSpecificCause() != null
                    ? e.getMostSpecificCause().getMessage() : "";
            if (msg.contains(UX_NAME_EN_LOWER)) {
                throw new IllegalArgumentException(
                        "A property named '" + property.getNameEn()
                                + "' already exists in this tenant. " +
                                "Property names must be unique within an organization.",
                        e);
            }
            throw e;
        }
    }

    @Transactional(readOnly = true)
    public List<Property> getAllProperties() {
        List<Property> all = repository.findAll();
        return filterByRole(all);
    }

    /**
     * {@code GET /properties/{id}}: {@link #getPropertyById} plus the caller's
     * scope. A property manager reads only the buildings assigned to them, as
     * their list already did (audit D-F7); anything else is "not found".
     */
    @Transactional(readOnly = true)
    public Property getVisibleProperty(UUID id) {
        Property property = getPropertyById(id);
        if (filterByRole(List.of(property)).isEmpty()) {
            throw new com.datagami.rentaxis.api.exception.NotFoundException("Property not found");
        }
        return property;
    }

    @Transactional(readOnly = true)
    public Property getPropertyById(UUID id) {
        Property property = repository.findById(id)
                .orElseThrow(() -> new com.datagami.rentaxis.api.exception.NotFoundException("Property not found"));
        UUID tenantId = com.datagami.rentaxis.core.tenant.TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(property.getTenantId())) {
            throw new com.datagami.rentaxis.api.exception.NotFoundException("Property not found");
        }
        return property;
    }

    @Transactional(readOnly = true)
    public List<PropertyStatsDTO> getAllPropertiesWithStats() {
        return getAllPropertiesWithStats(false);
    }

    /**
     * The properties list. Archived properties (changeset 227) are left out unless
     * asked for: the list feeds every property picker, and an archived property is
     * not somewhere new work goes.
     */
    @Transactional(readOnly = true)
    public List<PropertyStatsDTO> getAllPropertiesWithStats(boolean includeArchived) {
        List<Property> properties = repository.findAll();
        properties = filterByRole(properties);
        if (!includeArchived) {
            properties = properties.stream().filter(p -> p.getArchivedAt() == null).collect(Collectors.toList());
        }
        if (properties.isEmpty()) return new ArrayList<>();
        // One aggregate for every property's units and one batch for their managers
        // (scale: two queries per property before — 121 statements for 60 properties).
        List<UUID> ids = properties.stream().map(Property::getId).toList();
        java.util.Map<UUID, Object[]> stats = new java.util.HashMap<>();
        for (Object[] row : unitRepository.statsByProperty(ids)) {
            stats.put((UUID) row[0], row);
        }
        java.util.Map<UUID, List<com.datagami.rentaxis.domain.entity.User>> managers =
                userService.getAssignedManagersByProperty(ids);
        return properties.stream().map(p -> {
            Object[] row = stats.get(p.getId());
            PropertyStatsDTO dto = new PropertyStatsDTO();
            dto.setProperty(p);
            dto.setPropertyCount(row == null ? 0 : ((Number) row[1]).intValue());
            dto.setVacancies(row == null || row[2] == null ? 0 : ((Number) row[2]).longValue());
            dto.setRevenueAtCapacity(row == null ? BigDecimal.ZERO : money(row[3]));
            dto.setActualRevenue(row == null ? BigDecimal.ZERO : money(row[4]));
            dto.setAssignedManagers(managers.getOrDefault(p.getId(), List.of()).stream()
                    .map(ManagerSummaryDTO::from).toList());
            return dto;
        }).collect(Collectors.toList());
    }

    /** A SUM that came back as a BigDecimal, a Number or null (no rows). */
    private static BigDecimal money(Object v) {
        if (v == null) return BigDecimal.ZERO;
        return v instanceof BigDecimal b ? b : new BigDecimal(v.toString());
    }

    @Transactional
    public BulkPropertyImportResultDTO importPropertyWithUnits(
            MultipartFile file, String nameEn, String nameAr, String emirate,
            String address, String type, String makaniNumber) {

        BulkPropertyImportResultDTO result = new BulkPropertyImportResultDTO();
        result.setPropertyName(nameEn);
        List<String> errors = new ArrayList<>();

        // Parse and validate CSV first (no DB writes yet)
        List<String[]> parsedRows = new ArrayList<>();
        Set<String> buildingNames = new LinkedHashSet<>();
        java.util.Map<String, Integer> seenDewa = new java.util.LinkedHashMap<>();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(file.getInputStream()))) {
            String line;
            boolean firstLine = true;
            int rowNum = 1;
            java.util.Map<String, Integer> seenUnits = new java.util.HashMap<>();
            java.util.Map<String, Integer> seenSpots = new java.util.HashMap<>();
            // The optional ParkingSpots / DewaPremiseNo columns are read only where the
            // header names them; any other extra column is ignored, as before.
            int parkingCol = -1;
            int dewaCol = -1;
            // PR #524 review: an optional AreaUnit column (SQFT / SQM, blank SQFT) after
            // Status; the size column (SizeSqft or Size) is then in that unit.
            int areaCol = -1;

            while ((line = reader.readLine()) != null) {
                if (firstLine) {
                    firstLine = false;
                    String[] header = CsvLine.split(line.replace("\uFEFF", ""));
                    for (int i = 6; i < header.length; i++) {
                        String field = UnitCsvImportService.fieldOf(header[i]);
                        if ("parking".equals(field) && parkingCol < 0) parkingCol = i;
                        if ("dewa".equals(field) && dewaCol < 0) dewaCol = i;
                        if ("areaUnit".equals(field) && areaCol < 0) areaCol = i;
                    }
                    continue;
                }
                rowNum++;

                String[] parts = CsvLine.split(line);
                if (parts.length < 6) {
                    errors.add("Row " + rowNum + ": Expected 6 columns but found " + parts.length);
                    continue;
                }

                String buildingName = parts[0].trim();
                String unitNumber = parts[1].trim();
                String unitTypeStr = parts[2].trim();
                String sizeSqftStr = parts[3].trim();
                String expectedRentStr = parts[4].trim();
                String statusStr = parts[5].trim();

                if (unitNumber.isEmpty()) {
                    errors.add("Row " + rowNum + ": UnitNumber is required");
                    continue;
                }

                if (!unitTypeStr.isEmpty() && UnitType.parseOrNull(unitTypeStr) == null) {
                    errors.add("Row " + rowNum + ": Invalid unit type '" + unitTypeStr + "'. Accepted: "
                            + UnitType.ACCEPTED_SPELLINGS);
                    continue;
                }

                String areaStr = areaCol >= 0 && parts.length > areaCol ? parts[areaCol].trim() : "";
                com.datagami.rentaxis.domain.entity.enums.AreaUnit areaUnit =
                        com.datagami.rentaxis.domain.entity.enums.AreaUnit.parseOrNull(areaStr);
                if (areaUnit == null) {
                    errors.add("Row " + rowNum + ": AreaUnit '" + areaStr + "' is not SQFT or SQM (blank is SQFT)");
                    continue;
                }

                if (!sizeSqftStr.isEmpty()) {
                    try {
                        new BigDecimal(sizeSqftStr);
                    } catch (NumberFormatException e) {
                        errors.add("Row " + rowNum + ": Invalid SizeSqft '" + sizeSqftStr + "'");
                        continue;
                    }
                }

                if (!expectedRentStr.isEmpty()) {
                    try {
                        new BigDecimal(expectedRentStr);
                    } catch (NumberFormatException e) {
                        errors.add("Row " + rowNum + ": Invalid ExpectedRent '" + expectedRentStr + "'");
                        continue;
                    }
                }

                if (!statusStr.isEmpty()) {
                    try {
                        UnitStatus.valueOf(statusStr);
                    } catch (IllegalArgumentException e) {
                        errors.add("Row " + rowNum + ": Invalid status '" + statusStr + "'");
                        continue;
                    }
                }

                // Break-it R3 ops3 F1/F2: the rules Add Unit applies — field values, and
                // one unit number once per building (per property without one).
                String fieldProblem = UnitRules.numberProblem(unitNumber);
                if (fieldProblem == null && !sizeSqftStr.isEmpty()) fieldProblem = UnitRules.sizeProblem(new BigDecimal(sizeSqftStr));
                if (fieldProblem == null && !sizeSqftStr.isEmpty()) {
                    // Always square feet in size_sqft (changeset 209); the typed unit is kept.
                    BigDecimal sqft = areaUnit.toSqft(new BigDecimal(sizeSqftStr));
                    fieldProblem = UnitRules.sizeProblem(sqft);
                    if (fieldProblem == null) sizeSqftStr = sqft.toPlainString();
                }
                if (fieldProblem == null && !expectedRentStr.isEmpty()) {
                    fieldProblem = UnitRules.rentProblem(new BigDecimal(expectedRentStr));
                    if (fieldProblem != null) fieldProblem = "Expected rent: " + fieldProblem;
                }
                if (fieldProblem != null) {
                    errors.add("Row " + rowNum + ": " + fieldProblem);
                    continue;
                }
                String unitKey = buildingName.toLowerCase(java.util.Locale.ROOT) + "|" + UnitRules.normalise(unitNumber);
                Integer firstRow = seenUnits.putIfAbsent(unitKey, rowNum);
                if (firstRow != null) {
                    errors.add("Row " + rowNum + ": Unit " + UnitRules.display(unitNumber)
                            + " is listed twice in this file (also row " + firstRow + ")");
                    continue;
                }

                // Client demo 2026-12-01: two optional columns after Status — the unit's
                // attached parking bays (";"-separated, created with the project) and its
                // DEWA premise number. Files without them import as before.
                String parkingStr = parkingCol >= 0 && parts.length > parkingCol ? parts[parkingCol].trim() : "";
                String dewaStr = dewaCol >= 0 && parts.length > dewaCol ? UnitRules.normaliseDewa(parts[dewaCol].trim()) : null;
                boolean rowOk = true;
                java.util.List<String> spots = new java.util.ArrayList<>();
                for (String raw : parkingStr.split(";")) {
                    String spot = raw.trim();
                    if (spot.isEmpty()) continue;
                    if (spot.length() > UnitCsvImportService.MAX_SPOT_LEN) {
                        errors.add("Row " + rowNum + ": Parking bay '" + spot + "' is longer than "
                                + UnitCsvImportService.MAX_SPOT_LEN + " characters");
                        rowOk = false;
                        continue;
                    }
                    Integer spotRow = seenSpots.putIfAbsent(spot, rowNum);
                    if (spotRow != null) {
                        errors.add("Row " + rowNum + ": Parking bay '" + spot + "' is listed twice in this file (also row "
                                + spotRow + ")");
                        rowOk = false;
                        continue;
                    }
                    spots.add(spot);
                }
                if (dewaStr != null) {
                    java.util.Optional<String> dewaProblem = UnitRules.dewaProblem(dewaStr);
                    if (dewaProblem.isPresent()) {
                        errors.add("Row " + rowNum + ": " + dewaProblem.get());
                        rowOk = false;
                    } else if (seenDewa.containsKey(dewaStr)) {
                        errors.add("Row " + rowNum + ": DEWA premise number " + dewaStr
                                + " is listed twice in this file (also row " + seenDewa.get(dewaStr) + ")");
                        rowOk = false;
                    } else {
                        seenDewa.put(dewaStr, rowNum);
                    }
                }
                if (!rowOk) continue;

                if (!buildingName.isEmpty()) {
                    buildingNames.add(buildingName);
                }

                parsedRows.add(new String[]{buildingName, unitNumber, unitTypeStr, sizeSqftStr, expectedRentStr, statusStr,
                        String.join(";", spots), dewaStr == null ? "" : dewaStr, areaUnit.name()});
            }
        } catch (Exception e) {
            // Break-it R3 data3 F4 (review round 2): no reader exception text on screen.
            errors.add(ImportFailures.unreadableFile(e, LOG, "Property import CSV"));
        }

        if (errors.isEmpty() && !seenDewa.isEmpty()) {
            for (Unit held : unitRepository.findByTenantIdAndDewaPremiseNumberIn(
                    TenantContextHolder.getTenantId(), seenDewa.keySet())) {
                errors.add("Row " + seenDewa.get(held.getDewaPremiseNumber()) + ": DEWA premise number "
                        + held.getDewaPremiseNumber() + " is already on another unit");
            }
        }

        // If validation errors, return early without saving anything
        if (!errors.isEmpty()) {
            result.setErrors(errors);
            return result;
        }

        // All rows valid — now persist everything
        Property property = new Property();
        property.setNameEn(nameEn);
        property.setNameAr(nameAr);
        property.setEmirate(Emirate.valueOf(emirate.toUpperCase()));
        property.setType(PropertyType.valueOf(type.toUpperCase()));
        property.setAddress(address);
        property.setMakaniNumber(makaniNumber);
        property = repository.save(property);
        result.setPropertyId(property.getId());
        // Same as createProperty: give the imported property its ledger accounts
        // immediately, rather than leaving it invisible to the CoA until someone
        // opens it once. No-ops with a warning if the tenant has no template yet.
        propertyAccountService.generateMissing(property.getId());

        // Create buildings
        Map<String, Building> buildingMap = new HashMap<>();
        for (String bName : buildingNames) {
            Building building = new Building();
            building.setNameEn(bName);
            building.setProperty(property);
            building = buildingRepository.save(building);
            buildingMap.put(bName, building);
        }

        // Create units
        int parkingCreated = 0;
        for (String[] row : parsedRows) {
            Unit unit = new Unit();
            unit.setProperty(property);
            if (!row[0].isEmpty()) {
                unit.setBuilding(buildingMap.get(row[0]));
            }
            unit.setUnitNumber(UnitRules.display(row[1]));
            if (!row[2].isEmpty()) unit.setType(UnitType.parseOrNull(row[2]));
            if (!row[3].isEmpty()) unit.setSizeSqft(new BigDecimal(row[3]));
            if (!row[4].isEmpty()) unit.setExpectedRent(new BigDecimal(row[4]));
            if (!row[5].isEmpty()) {
                unit.setStatus(UnitStatus.valueOf(row[5]));
            }
            if (!row[7].isEmpty()) unit.setDewaPremiseNumber(row[7]);
            unit.setAreaUnit(com.datagami.rentaxis.domain.entity.enums.AreaUnit.valueOf(row[8]));
            unit = unitRepository.save(unit);
            if (!row[6].isEmpty() && facilityService != null) {
                List<UUID> scope = unit.getBuilding() == null ? List.of() : List.of(unit.getBuilding().getId());
                for (String spot : row[6].split(";")) {
                    facilityService.createParkingSpot(TenantContextHolder.getTenantId(),
                            new com.datagami.rentaxis.api.dto.ParkingSpotCreateRequest(
                                    property.getId(), spot, null, true, scope, unit.getId()));
                    parkingCreated++;
                }
            }
        }
        result.setParkingSpotsCreated(parkingCreated);

        result.setBuildingsCreated(buildingMap.size());
        result.setUnitsCreated(parsedRows.size());
        return result;
    }

    /**
     * Filters properties based on the current user's role.
     * PROPERTY_MANAGER only sees assigned properties.
     */
    private List<Property> filterByRole(List<Property> properties) {
        return propertyScope.filter(properties, Property::getId);
    }

    /**
     * The users assigned to one property, for a caller who may see that property.
     *
     * <p>The property must be in the caller's tenant ({@link #getPropertyById}), and
     * a PROPERTY_MANAGER must be assigned to it — the same rule
     * {@link #getAllPropertiesWithStats} applies to the list. Anything else is a
     * 404, so the endpoint does not confirm that another building exists.
     */
    @Transactional(readOnly = true)
    public List<ManagerSummaryDTO> getPropertyManagers(UUID propertyId) {
        Property property = getPropertyById(propertyId);
        if (filterByRole(List.of(property)).isEmpty()) {
            throw new com.datagami.rentaxis.api.exception.NotFoundException("Property not found");
        }
        return userService.getAssignedManagers(property.getId()).stream()
                .map(ManagerSummaryDTO::from).toList();
    }
}
