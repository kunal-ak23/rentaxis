package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ParkingSpotCreateRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitType;
import com.datagami.rentaxis.domain.repository.BookingRequestRepository;
import com.datagami.rentaxis.domain.repository.BuildingRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The unit CSV upload of a project's Units tab ({@code POST /units/bulk}).
 *
 * <p><b>Columns.</b> When the header row names a unit-number column, columns are read
 * by name (any order, case and spaces ignored): Building, UnitNumber, UnitType,
 * SizeSqft, ExpectedRent, Status, ParkingSpots, DewaPremiseNo. Otherwise the file is
 * read by position as it always was — unitNumber, type, sizeSqft, expectedRent,
 * status — so older files keep working.</p>
 *
 * <p><b>Building</b> (client demo 2026-12-01) names one of the project's buildings
 * (English or Arabic name); blank uses the building picked on the form, if any.</p>
 *
 * <p><b>ParkingSpots</b> lists the unit's attached parking bays, separated by
 * {@code ;}. A bay the project does not have yet is created, scoped to the unit's
 * building, and attached to the unit; an existing bay is attached to it under the
 * usual rules ({@link FacilityService#setParkingSpotAttachment}). A bay already
 * attached to another unit, inactive, listed twice, or held by a booking is a row
 * error. Any row error refuses the whole file and nothing is saved.</p>
 */
@Service
public class UnitCsvImportService {

    /** The sample a user downloads next to the upload: every column, one of each case. */
    public static final String TEMPLATE = String.join("\n",
            "Building,UnitNumber,UnitType,SizeSqft,ExpectedRent,Status,ParkingSpots,DewaPremiseNo",
            "Tower A,101,BHK1,850,60000,VACANT,P-101,123456789",
            "Tower A,102,BHK2,1200,85000,VACANT,P-102;P-103,",
            "Tower B,201,STUDIO,450,35000,MAINTENANCE,,",
            ",G01,RETAIL,2000,150000,VACANT,,") + "\n";

    static final int MAX_SPOT_LEN = 32;

    private final UnitService unitService;
    private final FacilityService facilityService;
    private final BuildingRepository buildingRepository;
    private final ParkingSpotRepository spotRepository;
    private final BookingRequestRepository bookingRepository;
    private final TenantReferences refs;
    private Clock clock = Clock.system(ZoneId.of("Asia/Dubai"));

    public UnitCsvImportService(UnitService unitService, FacilityService facilityService,
                                BuildingRepository buildingRepository, ParkingSpotRepository spotRepository,
                                BookingRequestRepository bookingRepository, TenantReferences refs) {
        this.refs = refs;
        this.unitService = unitService;
        this.facilityService = facilityService;
        this.buildingRepository = buildingRepository;
        this.spotRepository = spotRepository;
        this.bookingRepository = bookingRepository;
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    /** One parsed row. {@code building} is null when the file has no Building column or the cell is blank. */
    public record Row(int rowNum, Unit unit, String building, List<String> parkingSpots) {
    }

    /** The parsed file: its rows, and every row error found without the database. */
    public record Parsed(List<Row> rows, List<String> errors) {
    }

    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("building", "building"), Map.entry("buildingname", "building"), Map.entry("tower", "building"),
            Map.entry("unitnumber", "unit"), Map.entry("unitno", "unit"), Map.entry("unit", "unit"),
            Map.entry("unittype", "type"), Map.entry("type", "type"),
            Map.entry("sizesqft", "size"), Map.entry("size", "size"),
            Map.entry("expectedrent", "rent"), Map.entry("rent", "rent"),
            Map.entry("status", "status"),
            Map.entry("parkingspots", "parking"), Map.entry("parking", "parking"),
            Map.entry("parkingbays", "parking"),
            Map.entry("dewapremiseno", "dewa"), Map.entry("dewapremisenumber", "dewa"), Map.entry("dewa", "dewa"));

    /** The legacy positional layout, then the optional columns appended after it. */
    private static final List<String> POSITIONAL = List.of("unit", "type", "size", "rent", "status",
            "building", "parking", "dewa");

    public static Parsed parse(InputStream in) throws IOException {
        List<Row> rows = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            if (header == null) return new Parsed(rows, errors);
            Map<String, Integer> cols = columns(header);
            String line;
            int rowNum = 1;
            while ((line = reader.readLine()) != null) {
                rowNum++;
                if (line.isBlank()) continue;
                Row row = parseRow(line.split(",", -1), cols, rowNum, errors);
                if (row != null) rows.add(row);
            }
        }
        return new Parsed(rows, errors);
    }

    /** Column positions by name when the header names a unit-number column, else the positional layout. */
    static Map<String, Integer> columns(String header) {
        String[] names = header.replace("﻿", "").split(",", -1);
        Map<String, Integer> byName = new HashMap<>();
        for (int i = 0; i < names.length; i++) {
            String key = unquote(names[i]).toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-]", "");
            String field = ALIASES.get(key);
            if (field != null) byName.putIfAbsent(field, i);
        }
        if (byName.containsKey("unit")) return byName;
        Map<String, Integer> positional = new HashMap<>();
        for (int i = 0; i < POSITIONAL.size(); i++) positional.put(POSITIONAL.get(i), i);
        return positional;
    }

    private static Row parseRow(String[] parts, Map<String, Integer> cols, int rowNum, List<String> errors) {
        String number = cell(parts, cols, "unit");
        if (number.isEmpty()) {
            errors.add("Row " + rowNum + ": UnitNumber is required");
            return null;
        }
        Unit u = new Unit();
        u.setUnitNumber(number);
        boolean valid = true;
        String type = cell(parts, cols, "type");
        if (!type.isEmpty()) {
            try {
                u.setType(UnitType.valueOf(type.toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                errors.add("Row " + rowNum + ": Invalid unit type '" + type + "'");
                valid = false;
            }
        }
        String size = cell(parts, cols, "size");
        if (!size.isEmpty()) {
            try {
                u.setSizeSqft(new BigDecimal(size));
            } catch (NumberFormatException e) {
                errors.add("Row " + rowNum + ": Invalid SizeSqft '" + size + "'");
                valid = false;
            }
        }
        String rent = cell(parts, cols, "rent");
        if (!rent.isEmpty()) {
            try {
                u.setExpectedRent(new BigDecimal(rent));
            } catch (NumberFormatException e) {
                errors.add("Row " + rowNum + ": Invalid ExpectedRent '" + rent + "'");
                valid = false;
            }
        }
        String status = cell(parts, cols, "status");
        if (!status.isEmpty()) {
            try {
                u.setStatus(UnitStatus.valueOf(status.toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                errors.add("Row " + rowNum + ": Invalid status '" + status + "'");
                valid = false;
            }
        }
        String dewa = cell(parts, cols, "dewa");
        if (!dewa.isEmpty()) u.setDewaPremiseNumber(dewa);

        List<String> spots = new ArrayList<>();
        LinkedHashSet<String> inRow = new LinkedHashSet<>();
        for (String raw : cell(parts, cols, "parking").split(";")) {
            String spot = raw.trim();
            if (spot.isEmpty()) continue;
            if (spot.length() > MAX_SPOT_LEN) {
                errors.add("Row " + rowNum + ": Parking bay '" + spot + "' is longer than " + MAX_SPOT_LEN + " characters");
                valid = false;
            } else if (!inRow.add(spot)) {
                errors.add("Row " + rowNum + ": Parking bay '" + spot + "' is listed twice on this row");
                valid = false;
            } else {
                spots.add(spot);
            }
        }
        if (!valid) return null;
        // Break-it R3 ops3 F2: the field rules Add Unit applies (UnitRules), per row.
        List<String> problems = UnitRules.fieldProblems(u.getUnitNumber(), u.getSizeSqft(), u.getExpectedRent(),
                u.getActualRent());
        for (String problem : problems) errors.add("Row " + rowNum + ": " + problem);
        if (!problems.isEmpty()) return null;
        String building = cell(parts, cols, "building");
        return new Row(rowNum, u, building.isEmpty() ? null : building, spots);
    }

    private static String cell(String[] parts, Map<String, Integer> cols, String field) {
        Integer i = cols.get(field);
        if (i == null || i >= parts.length) return "";
        return unquote(parts[i]);
    }

    private static String unquote(String raw) {
        String s = raw.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length() - 1).trim();
        return s;
    }

    /**
     * Saves the parsed rows into the project, all or nothing: the units (through
     * {@link UnitService#bulkCreateUnitsInBuildings}, which applies Add Unit's rules),
     * then each row's parking bays. Every refused row is reported in one
     * {@link UnitRowsRejectedException}.
     *
     * @param defaultBuildingId the building picked on the form, for rows without one (null = none)
     */
    @Transactional
    public List<Unit> importRows(UUID propertyId, UUID defaultBuildingId, List<Row> rows) {
        UUID tenantId = TenantContextHolder.getTenantId();
        // Another organisation's (or a missing) project or building is a 404 before anything else.
        com.datagami.rentaxis.domain.entity.Property property = refs.property(propertyId);
        if (defaultBuildingId != null) refs.building(defaultBuildingId, property);
        List<String> errors = new ArrayList<>();

        // Building names of this project, English or Arabic, case ignored.
        Map<String, UUID> buildingByName = new HashMap<>();
        for (Building b : buildingRepository.findByPropertyId(propertyId)) {
            if (!Objects.equals(b.getTenantId(), tenantId)) continue;
            if (b.getNameEn() != null) buildingByName.putIfAbsent(lower(b.getNameEn()), b.getId());
            if (b.getNameAr() != null) buildingByName.putIfAbsent(lower(b.getNameAr()), b.getId());
        }
        List<UUID> buildingIds = new ArrayList<>();
        for (Row row : rows) {
            if (row.building() == null) {
                buildingIds.add(defaultBuildingId);
                continue;
            }
            UUID id = buildingByName.get(lower(row.building()));
            if (id == null) {
                errors.add("Row " + row.rowNum() + ": Building '" + row.building() + "' is not in this project");
            }
            buildingIds.add(id);
        }

        // Parking bays: once in the file, and an existing bay must be free to attach.
        Map<String, Integer> seenSpots = new LinkedHashMap<>();
        Map<String, ParkingSpot> existing = new HashMap<>();
        LocalDate today = LocalDate.now(clock);
        for (Row row : rows) {
            for (String spot : row.parkingSpots()) {
                Integer first = seenSpots.putIfAbsent(spot, row.rowNum());
                if (first != null) {
                    errors.add("Row " + row.rowNum() + ": Parking bay '" + spot + "' is listed twice in this file (also row "
                            + first + ")");
                    continue;
                }
                Optional<ParkingSpot> found = spotRepository.findByTenantIdAndPropertyIdAndSpotNumber(tenantId,
                        propertyId, spot);
                if (found.isEmpty()) continue;
                ParkingSpot bay = found.get();
                if (bay.getAttachedUnitId() != null) {
                    errors.add("Row " + row.rowNum() + ": Parking bay '" + spot
                            + "' is already attached to another unit; detach it on the Parking tab first");
                } else if (!bay.isActive()) {
                    errors.add("Row " + row.rowNum() + ": Parking bay '" + spot
                            + "' is inactive; reactivate it on the Parking tab first");
                } else if (bookingRepository.existsOpenSpotBookingReaching(tenantId, bay.getId(), today)) {
                    errors.add("Row " + row.rowNum() + ": Parking bay '" + spot
                            + "' has an approved or pending booking for today or later");
                } else {
                    existing.put(spot, bay);
                }
            }
        }
        if (!errors.isEmpty()) {
            // The unit checks too, so one upload reports every problem.
            try {
                unitService.bulkCreateUnitsInBuildings(propertyId, nonNull(buildingIds, defaultBuildingId),
                        rows.stream().map(Row::unit).toList(), rows.stream().map(Row::rowNum).toList());
            } catch (UnitRowsRejectedException e) {
                errors.addAll(e.getErrors());
            }
            throw new UnitRowsRejectedException(sortByRow(errors));
        }

        List<Unit> saved = unitService.bulkCreateUnitsInBuildings(propertyId, buildingIds,
                rows.stream().map(Row::unit).toList(), rows.stream().map(Row::rowNum).toList());
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            Unit unit = saved.get(i);
            for (String spot : row.parkingSpots()) {
                try {
                    ParkingSpot bay = existing.get(spot);
                    if (bay != null) {
                        facilityService.setParkingSpotAttachment(tenantId, bay.getId(), unit.getId());
                    } else {
                        List<UUID> scope = unit.getBuilding() == null ? List.of() : List.of(unit.getBuilding().getId());
                        facilityService.createParkingSpot(tenantId, new ParkingSpotCreateRequest(propertyId, spot,
                                null, true, scope, unit.getId()));
                    }
                } catch (BusinessRuleViolationException e) {
                    throw new UnitRowsRejectedException(List.of("Row " + row.rowNum() + ": " + e.getMessage()));
                }
            }
        }
        return saved;
    }

    /** For the validation-only pass: an unknown building is already reported, so check the row without one. */
    private static List<UUID> nonNull(List<UUID> ids, UUID fallback) {
        return ids.stream().map(id -> id == null ? fallback : id).toList();
    }

    /** Row errors in file order ("Row 2: …" before "Row 10: …"), keeping each row's own order. */
    private static List<String> sortByRow(List<String> errors) {
        List<String> out = new ArrayList<>(errors);
        out.sort(java.util.Comparator.comparingInt(UnitCsvImportService::rowOf));
        return out;
    }

    private static int rowOf(String error) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^Row (\\d+):").matcher(error);
        return m.find() ? Integer.parseInt(m.group(1)) : Integer.MAX_VALUE;
    }

    private static String lower(String s) {
        return s.trim().toLowerCase(Locale.ROOT);
    }
}
