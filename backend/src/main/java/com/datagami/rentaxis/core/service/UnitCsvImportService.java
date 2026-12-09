package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ParkingSpotCreateRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AreaUnit;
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
 * <p><b>Columns.</b> Read by header name (any order; case, spaces and a bracketed unit
 * such as "(sqft)" ignored): Building, UnitNumber, UnitType, Size (or SizeSqft), AreaUnit,
 * ExpectedRent, Status, ParkingSpots, DewaPremiseNo, or an alias of one ({@link #ALIASES}). A header
 * naming a column the upload does not know refuses the file, naming it — unless the
 * file is an older one: no Building, ParkingSpots or DewaPremiseNo column and every
 * known header in its old place, which is read by position as it always was
 * (unitNumber, type, sizeSqft, expectedRent, status), extra columns ignored.</p>
 *
 * <p><b>AreaUnit</b> (changeset 209, PR #524 review) is SQFT or SQM, blank SQFT: the
 * size is converted to square feet the way the portfolio workbook converts it
 * ({@link AreaUnit#toSqft}), and the unit remembers which one was typed. A file with no
 * AreaUnit column means square feet, as every older file did.</p>
 *
 * <p><b>Building</b> (client demo 2026-12-01) names one of the project's buildings
 * (English or Arabic name); blank uses the building picked on the form, if any.</p>
 *
 * <p><b>ParkingSpots</b> lists the unit's attached parking bays, separated by
 * {@code ;}. A bay the project does not have yet is created, scoped to the unit's
 * building, and attached to the unit; an existing bay is attached to it under the
 * usual rules ({@link FacilityService#setParkingSpotAttachment}). A bay already
 * attached to another unit, a visitor bay, inactive, listed twice, or held by a booking is a row
 * error. Any row error refuses the whole file and nothing is saved.</p>
 */
@Service
public class UnitCsvImportService {

    /** The sample a user downloads next to the upload: every column, one of each case. */
    public static final String TEMPLATE = String.join("\n",
            "Building,UnitNumber,UnitType,Size,AreaUnit,ExpectedRent,Status,ParkingSpots,DewaPremiseNo",
            "Tower A,101,BHK1,850,SQFT,60000,VACANT,P-101,123456789",
            "Tower A,102,BHK2,1200,SQFT,85000,VACANT,P-102;P-103,",
            "Tower B,201,STUDIO,42,SQM,35000,MAINTENANCE,,",
            ",G01,RETAIL,2000,,150000,VACANT,,") + "\n";

    static final int MAX_SPOT_LEN = 32;

    /** The stable key the web translates {@link #NOT_CSV_MESSAGE} by. */
    public static final String NOT_CSV_CODE = "import.notCsv";

    public static final String NOT_CSV_MESSAGE = "This file is not a CSV. Save the sheet as CSV (comma-separated),"
            + " or use Properties \u2192 More \u2192 Import Portfolio for an Excel workbook.";

    /** How much of the upload {@link #notCsv} looks at. */
    public static final int SNIFF_BYTES = 1024;

    /**
     * True when the start of an upload is a workbook or other binary file, not CSV text
     * (end-to-end run on main, 2026-12-06: an .xlsx dropped on the Units tab answered one
     * "Unit number can be at most 50 characters" per row, because the parser read the
     * zip's bytes as lines).
     *
     * <p>By signature, never by name: a ZIP (.xlsx, .ods) starts {@code PK\x03\x04}, an
     * old .xls is an OLE file starting {@code D0 CF 11 E0}, and anything else with a NUL
     * byte in its first KB is not text a person typed.</p>
     */
    public static boolean notCsv(byte[] head) {
        if (head == null) return false;
        if (startsWith(head, 0x50, 0x4B, 0x03, 0x04)) return true;
        if (startsWith(head, 0xD0, 0xCF, 0x11, 0xE0)) return true;
        int n = Math.min(head.length, SNIFF_BYTES);
        for (int i = 0; i < n; i++) {
            if (head[i] == 0) return true;
        }
        return false;
    }

    private static boolean startsWith(byte[] bytes, int... magic) {
        if (bytes.length < magic.length) return false;
        for (int i = 0; i < magic.length; i++) {
            if ((bytes[i] & 0xFF) != magic[i]) return false;
        }
        return true;
    }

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
            Map.entry("unitnum", "unit"),
            Map.entry("unittype", "type"), Map.entry("type", "type"),
            Map.entry("sizesqft", "size"), Map.entry("size", "size"), Map.entry("sqft", "size"),
            Map.entry("area", "size"), Map.entry("areasqft", "size"),
            Map.entry("expectedrent", "rent"), Map.entry("rent", "rent"), Map.entry("rentaed", "rent"),
            Map.entry("expectedrentaed", "rent"), Map.entry("annualrent", "rent"),
            Map.entry("status", "status"), Map.entry("unitstatus", "status"),
            Map.entry("parkingspots", "parking"), Map.entry("parking", "parking"),
            Map.entry("parkingbays", "parking"),
            Map.entry("areaunit", "areaUnit"), Map.entry("sizeunit", "areaUnit"), Map.entry("unitofarea", "areaUnit"),
            Map.entry("dewapremiseno", "dewa"), Map.entry("dewapremisenumber", "dewa"), Map.entry("dewa", "dewa"));

    /** The legacy positional layout. The optional columns are read only when the header names them. */
    private static final List<String> POSITIONAL = List.of("unit", "type", "size", "rent", "status");

    /** Columns an older file never had: naming one means the header is read strictly. */
    private static final java.util.Set<String> NEW_COLUMNS = java.util.Set.of("building", "parking", "dewa", "areaUnit");

    /** The accepted header names, for the refusal message. */
    static final String ACCEPTED = "Building, UnitNumber, UnitType, Size, AreaUnit, ExpectedRent, Status, ParkingSpots,"
            + " DewaPremiseNo (also accepted: SizeSqft, Unit, Type, Size, Size (sqft), Rent, Rent (AED), Expected Rent (AED),"
            + " Building Name, Tower, Parking, DEWA)";

    /** The field a header cell names ("unit", "parking", "dewa", ...), or null for an unknown one. */
    public static String fieldOf(String headerCell) {
        return ALIASES.get(headerKey(unquote(headerCell)));
    }

    /** How the header was read: column positions, or the reason the file is refused. */
    record Columns(Map<String, Integer> positions, String error) {
    }

    /** Bracketed units a header may carry and still mean the column ("Size (sqft)", "Rent (AED)"). */
    private static final java.util.Set<String> KNOWN_UNITS = java.util.Set.of("sqft", "sqfeet", "aed", "dhs");

    /**
     * A header cell as the matching sees it: lower case, letters and digits only, with a
     * bracketed unit dropped when it is one the column is kept in — "Size (sqft)" is Size,
     * "Size (m2)" is not.
     */
    static String headerKey(String raw) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\(([^)]*)\\)").matcher(raw.replace("\uFEFF", ""));
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String unit = m.group(1).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
            m.appendReplacement(out, KNOWN_UNITS.contains(unit) ? "" : java.util.regex.Matcher.quoteReplacement(m.group()));
        }
        m.appendTail(out);
        return out.toString().toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    public static Parsed parse(InputStream in) throws IOException {
        List<Row> rows = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            if (header == null) return new Parsed(rows, errors);
            Columns columns = columns(header);
            if (columns.error() != null) {
                errors.add(columns.error());
                return new Parsed(rows, errors);
            }
            Map<String, Integer> cols = columns.positions();
            String line;
            int rowNum = 1;
            while ((line = reader.readLine()) != null) {
                rowNum++;
                if (line.isBlank()) continue;
                Row row = parseRow(CsvLine.split(line), cols, rowNum, errors);
                if (row != null) rows.add(row);
            }
        }
        return new Parsed(rows, errors);
    }

    /** Column positions by name, the legacy positional layout for an older file, or a refusal. */
    static Columns columns(String header) {
        String[] names = CsvLine.split(header.replace("\uFEFF", ""));
        Map<String, Integer> byName = new HashMap<>();
        List<String> unknown = new ArrayList<>();
        List<String> twice = new ArrayList<>();
        boolean inOldPlaces = true;
        for (int i = 0; i < names.length; i++) {
            String label = unquote(names[i]);
            if (label.isEmpty()) continue;
            String field = ALIASES.get(headerKey(label));
            if (field == null) {
                unknown.add(label);
                continue;
            }
            if (byName.putIfAbsent(field, i) != null) twice.add(label);
            if (i >= POSITIONAL.size() || !POSITIONAL.get(i).equals(field)) inOldPlaces = false;
        }
        boolean namesNew = byName.keySet().stream().anyMatch(NEW_COLUMNS::contains);
        if (!twice.isEmpty()) {
            return new Columns(null, "The header names a column twice: " + String.join(", ", twice));
        }
        if (unknown.isEmpty() && byName.containsKey("unit")) {
            return new Columns(byName, null);
        }
        if (!namesNew && inOldPlaces) {
            // An older file: read by position as before, extra columns ignored.
            Map<String, Integer> positional = new HashMap<>();
            for (int i = 0; i < POSITIONAL.size(); i++) positional.put(POSITIONAL.get(i), i);
            return new Columns(positional, null);
        }
        if (!unknown.isEmpty()) {
            return new Columns(null, "Unknown column" + (unknown.size() > 1 ? "s" : "") + " in the header: "
                    + String.join(", ", unknown) + ". Accepted columns: " + ACCEPTED);
        }
        return new Columns(null, "The header has no UnitNumber column. Accepted columns: " + ACCEPTED);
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
        String areaCell = cell(parts, cols, "areaUnit");
        AreaUnit areaUnit = AreaUnit.parseOrNull(areaCell);
        if (areaUnit == null) {
            errors.add("Row " + rowNum + ": AreaUnit '" + areaCell + "' is not SQFT or SQM (blank is SQFT)");
            valid = false;
        } else {
            u.setAreaUnit(areaUnit);
        }
        String size = cell(parts, cols, "size");
        if (!size.isEmpty()) {
            try {
                BigDecimal typed = new BigDecimal(size);
                // A size that breaks a field rule as typed (not positive, three decimals) is
                // left as typed, so the field rules below report it with the row's other
                // problems; otherwise it is converted, and the square feet are checked.
                boolean convertible = areaUnit != null && UnitRules.sizeProblem(typed) == null;
                u.setSizeSqft(convertible ? areaUnit.toSqft(typed) : typed);
            } catch (NumberFormatException e) {
                errors.add("Row " + rowNum + ": Invalid Size '" + size + "'");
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
        java.util.Set<Integer> unknownBuilding = new java.util.HashSet<>();
        for (Row row : rows) {
            if (row.building() == null) {
                buildingIds.add(defaultBuildingId);
                continue;
            }
            UUID id = buildingByName.get(lower(row.building()));
            if (id == null) {
                errors.add("Row " + row.rowNum() + ": Building '" + row.building() + "' is not in this project");
                unknownBuilding.add(row.rowNum());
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
                if (bay.isVisitor()) {
                    errors.add("Row " + row.rowNum() + ": Parking bay '" + spot
                            + "' is a visitor bay and cannot be attached to a unit");
                } else if (bay.getAttachedUnitId() != null) {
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
            // The unit checks too, so one upload reports every problem — but not for a row
            // whose building is unknown: its unit number cannot be judged against any building.
            List<UUID> checkBuildings = new ArrayList<>();
            List<Unit> checkUnits = new ArrayList<>();
            List<Integer> checkRows = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
                if (unknownBuilding.contains(rows.get(i).rowNum())) continue;
                checkBuildings.add(buildingIds.get(i));
                checkUnits.add(rows.get(i).unit());
                checkRows.add(rows.get(i).rowNum());
            }
            try {
                unitService.bulkCreateUnitsInBuildings(propertyId, checkBuildings, checkUnits, checkRows);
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
