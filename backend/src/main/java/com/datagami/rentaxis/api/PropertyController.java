package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.BulkPropertyImportResultDTO;
import com.datagami.rentaxis.api.dto.CreatePropertyDTO;
import com.datagami.rentaxis.api.dto.PropertyStatsDTO;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.portfolio.PortfolioDeletionService;
import com.datagami.rentaxis.api.dto.PortfolioDeleteCheckDTO;
import com.datagami.rentaxis.api.dto.PortfolioDeleteResultDTO;
import com.datagami.rentaxis.domain.entity.Property;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/properties")
public class PropertyController {

    private final PropertyService service;
    private final PortfolioDeletionService deletion;

    public PropertyController(PropertyService service, PortfolioDeletionService deletion) {
        this.service = service;
        this.deletion = deletion;
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<Property> createProperty(@Valid @RequestBody CreatePropertyDTO dto) {
        Property property = new Property();
        property.setNameEn(dto.getNameEn());
        property.setNameAr(dto.getNameAr());
        property.setCode(blankToNull(dto.getCode()));
        property.setType(dto.getType());
        property.setEmirate(dto.getEmirate());
        property.setAddress(dto.getAddress());
        property.setMakaniNumber(dto.getMakaniNumber());
        if (dto.getFixedExpenses() != null) {
            property.setFixedExpenses(dto.getFixedExpenses());
        }
        return ResponseEntity.ok(service.createProperty(property));
    }

    /**
     * The uniqueness index on {@code (tenant_id, code)} is partial — {@code WHERE
     * code IS NOT NULL} — so an empty string is not "no code": two properties
     * submitted with a blank code would collide on {@code ''}. Normalising it to
     * null here is what keeps the form's "leave it empty" behaving as intended.
     */
    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'ACCOUNTANT')")
    public ResponseEntity<List<PropertyStatsDTO>> getAllProperties(
            @RequestParam(name = "includeArchived", defaultValue = "false") boolean includeArchived) {
        // Archived properties are hidden from the list and every picker built on it;
        // the properties page's "Show archived" and the report name lookups ask for them.
        return ResponseEntity.ok(service.getAllPropertiesWithStats(includeArchived));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'ACCOUNTANT')")
    public ResponseEntity<Property> getPropertyById(@PathVariable UUID id) {
        return ResponseEntity.ok(service.getVisibleProperty(id));
    }

    @GetMapping("/{id}/managers")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.ManagerSummaryDTO>> getPropertyManagers(@PathVariable UUID id) {
        return ResponseEntity.ok(service.getPropertyManagers(id));
    }

    /**
     * Safe delete, step 1: what a delete would remove and what blocks it (contracts
     * past DRAFT, the ledger, cheques, invoices, vouchers, history). Admin only.
     */
    @GetMapping("/{id}/delete-check")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<PortfolioDeleteCheckDTO> deleteCheck(@PathVariable UUID id) {
        return ResponseEntity.ok(deletion.check(PortfolioDeletionService.Kind.PROPERTY, id));
    }

    /** Hard delete when nothing blocks it; otherwise 409 {@code property.deleteBlocked} with the blockers. */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<PortfolioDeleteResultDTO> deleteProperty(@PathVariable UUID id) {
        return ResponseEntity.ok(deletion.delete(PortfolioDeletionService.Kind.PROPERTY, id));
    }

    /** Hide it from lists, pickers and the dashboard; reports and ledgers keep it. */
    @PostMapping("/{id}/archive")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<PortfolioDeleteCheckDTO> archiveProperty(@PathVariable UUID id) {
        return ResponseEntity.ok(deletion.archive(PortfolioDeletionService.Kind.PROPERTY, id));
    }

    @PostMapping("/{id}/unarchive")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<PortfolioDeleteCheckDTO> unarchiveProperty(@PathVariable UUID id) {
        return ResponseEntity.ok(deletion.unarchive(PortfolioDeletionService.Kind.PROPERTY, id));
    }

    @PostMapping("/import")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<BulkPropertyImportResultDTO> importProperty(
            @RequestParam("file") MultipartFile file,
            @RequestParam String nameEn,
            @RequestParam(required = false) String nameAr,
            @RequestParam String emirate,
            @RequestParam(required = false) String address,
            @RequestParam(required = false, defaultValue = "RESIDENTIAL") String type,
            @RequestParam(required = false) String makaniNumber) {

        BulkPropertyImportResultDTO result = service.importPropertyWithUnits(
                file, nameEn, nameAr, emirate, address, type, makaniNumber);

        if (!result.getErrors().isEmpty()) {
            return ResponseEntity.badRequest().body(result);
        }
        return ResponseEntity.ok(result);
    }

    @GetMapping("/import/template")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<byte[]> downloadImportTemplate() {
        // Client demo 2026-12-01: ParkingSpots (the unit's attached bays, ";"-separated,
        // created with the project) and DewaPremiseNo are optional; older files without
        // them still import. PR #524 review: an optional AreaUnit (SQFT / SQM, blank SQFT)
        // says what the size column is in.
        String csv = "BuildingName,UnitNumber,UnitType,Size,ExpectedRent,Status,ParkingSpots,DewaPremiseNo,AreaUnit\n"
                + "Tower A,101,BHK1,850,60000,VACANT,P-101,123456789,SQFT\n"
                + "Tower A,102,BHK2,1200,85000,VACANT,P-102;P-103,,SQFT\n"
                + "Tower B,201,STUDIO,42,35000,MAINTENANCE,,,SQM\n"
                + ",V01,BHK3,4000,300000,VACANT,,,\n";

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"property-import-template.csv\"")
                .contentType(MediaType.parseMediaType("text/csv"))
                .body(csv.getBytes());
    }
}
