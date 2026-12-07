package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.UnitRequest;
import com.datagami.rentaxis.core.service.UnitService;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/units")
public class UnitController {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(UnitController.class);

    private final UnitService service;
    private final com.datagami.rentaxis.core.service.UnitCsvImportService csvImport;

    public UnitController(UnitService service) {
        this(service, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public UnitController(UnitService service, com.datagami.rentaxis.core.service.UnitCsvImportService csvImport) {
        this.service = service;
        this.csvImport = csvImport;
    }

    /**
     * Client demo 2026-12-01: the sample CSV offered next to the Units tab's upload —
     * every column the upload reads, with one row of each case.
     */
    @GetMapping("/import/template")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<byte[]> downloadImportTemplate() {
        return ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"units-import-sample.csv\"")
                .contentType(org.springframework.http.MediaType.parseMediaType("text/csv"))
                .body(com.datagami.rentaxis.core.service.UnitCsvImportService.TEMPLATE
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<Unit> createUnit(@jakarta.validation.Valid @RequestBody UnitRequest request) {
        return ResponseEntity.ok(service.createUnit(request));
    }

    /** Body of {@code PUT /units/{id}/dewa-premise-number}; null or blank clears the number. */
    public record DewaPremiseRequest(String dewaPremiseNumber) {
    }

    @PutMapping("/{id}/dewa-premise-number")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER')")
    public ResponseEntity<Unit> setDewaPremiseNumber(@PathVariable UUID id, @RequestBody DewaPremiseRequest request) {
        return ResponseEntity.ok(service.setDewaPremiseNumber(id, request == null ? null : request.dewaPremiseNumber()));
    }

    /** Body of {@code PUT /units/{id}/expected-rent}. */
    public record ExpectedRentRequest(BigDecimal expectedRent) {
    }

    @PutMapping("/{id}/expected-rent")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<Unit> setExpectedRent(@PathVariable UUID id, @RequestBody ExpectedRentRequest request) {
        return ResponseEntity.ok(service.setExpectedRent(id, request == null ? null : request.expectedRent()));
    }

    /**
     * Body of {@code PUT /units/expected-rent/bulk}: the projects, optionally one building of a
     * single project, and the rent per unit type ({"BHK2": 30000, "BHK3": 40000}).
     */
    public record BulkExpectedRentRequest(List<UUID> propertyIds, UUID buildingId, Map<UnitType, BigDecimal> rents) {
    }

    public record BulkExpectedRentResult(Map<UnitType, Integer> updated, int total) {
    }

    @PutMapping("/expected-rent/bulk")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<BulkExpectedRentResult> bulkSetExpectedRent(@RequestBody BulkExpectedRentRequest request) {
        if (request == null) throw new com.datagami.rentaxis.api.exception.BusinessRuleViolationException("Request body is required");
        Map<UnitType, Integer> updated = service.bulkSetExpectedRent(request.propertyIds(), request.buildingId(), request.rents());
        return ResponseEntity.ok(new BulkExpectedRentResult(updated, updated.values().stream().mapToInt(Integer::intValue).sum()));
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'ACCOUNTANT')")
    public ResponseEntity<List<Unit>> getAllUnits() {
        return ResponseEntity.ok(service.getAllUnits());
    }

    /**
     * Scale P1-3: {@code GET /units} filtered and paged in the database. {@code floor} is the
     * unit-number prefix a floor's units share ("07" for 07-01, 07-02 ...).
     */
    @GetMapping("/paged")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'ACCOUNTANT')")
    public ResponseEntity<org.springframework.data.domain.Page<Unit>> getUnitsPaged(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) java.util.UUID propertyId,
            @RequestParam(required = false) java.util.UUID buildingId,
            @RequestParam(required = false) UnitStatus status,
            @RequestParam(required = false) String floor,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(service.searchPaged(q, propertyId, buildingId, status, floor, page, size));
    }

    /** Scale P1-6: the async unit picker. */
    @GetMapping("/search")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'ACCOUNTANT')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.lookup.UnitOptionDTO>> searchUnits(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) java.util.UUID propertyId,
            @RequestParam(required = false) java.util.UUID buildingId,
            @RequestParam(required = false) UnitStatus status,
            @RequestParam(required = false) UnitStatus excludeStatus,
            @RequestParam(defaultValue = "20") int limit) {
        return ResponseEntity.ok(service.search(q, propertyId, buildingId, status, excludeStatus, limit));
    }

    /** Scale P1-6: labels for a handful of unit ids (at most 200). */
    @GetMapping("/names")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'ACCOUNTANT')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.lookup.UnitOptionDTO>> unitNames(
            @RequestParam List<java.util.UUID> ids) {
        return ResponseEntity.ok(service.names(ids));
    }

    @GetMapping("/property/{propertyId}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'ACCOUNTANT')")
    public ResponseEntity<List<Unit>> getUnitsByProperty(@PathVariable UUID propertyId) {
        return ResponseEntity.ok(service.getUnitsByProperty(propertyId));
    }

    @PostMapping("/bulk")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<?> bulkUploadUnits(
            @RequestParam("file") MultipartFile file,
            @RequestParam("propertyId") UUID propertyId,
            @RequestParam(value = "buildingId", required = false) UUID buildingId) {

        if (file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", true,
                    "message", "CSV file is empty",
                    "status", 400
            ));
        }

        com.datagami.rentaxis.core.service.UnitCsvImportService.Parsed parsed;
        try {
            // A workbook dropped on the CSV upload is refused as what it is, before the
            // parser reads its bytes as rows and blames every "unit number" for its length.
            byte[] head;
            try (java.io.InputStream in = file.getInputStream()) {
                head = in.readNBytes(com.datagami.rentaxis.core.service.UnitCsvImportService.SNIFF_BYTES);
            }
            if (com.datagami.rentaxis.core.service.UnitCsvImportService.notCsv(head)) {
                return ResponseEntity.badRequest().body(Map.of(
                        "error", true,
                        "message", com.datagami.rentaxis.core.service.UnitCsvImportService.NOT_CSV_MESSAGE,
                        "code", com.datagami.rentaxis.core.service.UnitCsvImportService.NOT_CSV_CODE,
                        "status", 400
                ));
            }
            parsed = com.datagami.rentaxis.core.service.UnitCsvImportService.parse(file.getInputStream());
        } catch (IOException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", true,
                    // Break-it R3 data3 F4 (review round 2): no reader exception text on screen.
                    "message", com.datagami.rentaxis.core.service.ImportFailures.unreadableFile(e, LOG, "Unit bulk CSV"),
                    "status", 400
            ));
        }

        if (!parsed.errors().isEmpty()) {
            // Malformed content is a client error: report it row-by-row
            // (mirroring POST /api/v1/properties/import) instead of a bodyless 500.
            return ResponseEntity.badRequest().body(Map.of(
                    "error", true,
                    "message", "CSV contains invalid rows",
                    "status", 400,
                    "errors", parsed.errors()
            ));
        }

        List<Unit> units = new ArrayList<>();
        List<Integer> rowNumbers = new ArrayList<>();
        boolean usesNewColumns = false;
        for (var row : parsed.rows()) {
            units.add(row.unit());
            rowNumbers.add(row.rowNum());
            usesNewColumns |= row.building() != null || !row.parkingSpots().isEmpty();
        }

        try {
            // A file with a Building or ParkingSpots value goes through the importer that
            // resolves them; any other file is saved exactly as before.
            return ResponseEntity.ok(usesNewColumns && csvImport != null
                    ? csvImport.importRows(propertyId, buildingId, parsed.rows())
                    : service.bulkCreateUnits(propertyId, buildingId, units, rowNumbers));
        } catch (com.datagami.rentaxis.core.service.UnitRowsRejectedException e) {
            // Break-it R3 ops3 F1: a unit number already in the building, or twice in the file.
            return ResponseEntity.badRequest().body(Map.of(
                    "error", true,
                    "message", "CSV contains invalid rows",
                    "status", 400,
                    "errors", e.getErrors()
            ));
        }
    }
}
