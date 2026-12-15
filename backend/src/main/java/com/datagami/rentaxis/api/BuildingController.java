package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.BuildingRequest;
import com.datagami.rentaxis.core.service.BuildingService;
import com.datagami.rentaxis.core.service.portfolio.PortfolioDeletionService;
import com.datagami.rentaxis.api.dto.PortfolioDeleteCheckDTO;
import com.datagami.rentaxis.api.dto.PortfolioDeleteResultDTO;
import com.datagami.rentaxis.domain.entity.Building;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/buildings")
public class BuildingController {

    private final BuildingService service;
    private final PortfolioDeletionService deletion;

    public BuildingController(BuildingService service, PortfolioDeletionService deletion) {
        this.service = service;
        this.deletion = deletion;
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<Building> createBuilding(@RequestBody BuildingRequest request) {
        return ResponseEntity.ok(service.createBuilding(request));
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<Building>> getAllBuildings(
            @RequestParam(name = "includeArchived", defaultValue = "false") boolean includeArchived) {
        return ResponseEntity.ok(service.getAllBuildings(includeArchived));
    }

    /** Read-only for the accountant too: the tower selector and the "By tower" P&L (S16-02) are finance screens. */
    @GetMapping("/property/{propertyId}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'ACCOUNTANT')")
    public ResponseEntity<List<Building>> getBuildingsByProperty(@PathVariable UUID propertyId,
            @RequestParam(name = "includeArchived", defaultValue = "false") boolean includeArchived) {
        return ResponseEntity.ok(service.getBuildingsByProperty(propertyId, includeArchived));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER')")
    public ResponseEntity<Building> getBuildingById(@PathVariable UUID id) {
        return ResponseEntity.ok(service.getBuildingById(id));
    }

    /** Safe delete, step 1: what a delete would remove (its units, drafts, listings) and what blocks it. */
    @GetMapping("/{id}/delete-check")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<PortfolioDeleteCheckDTO> deleteCheck(@PathVariable UUID id) {
        return ResponseEntity.ok(deletion.check(PortfolioDeletionService.Kind.BUILDING, id));
    }

    /**
     * Hard delete of the building and only its own units, when nothing blocks it;
     * otherwise 409 {@code building.deleteBlocked}. This used to delete the row with
     * no dependency checks at all.
     */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<PortfolioDeleteResultDTO> deleteBuilding(@PathVariable UUID id) {
        return ResponseEntity.ok(deletion.delete(PortfolioDeletionService.Kind.BUILDING, id));
    }

    @PostMapping("/{id}/archive")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<PortfolioDeleteCheckDTO> archiveBuilding(@PathVariable UUID id) {
        return ResponseEntity.ok(deletion.archive(PortfolioDeletionService.Kind.BUILDING, id));
    }

    @PostMapping("/{id}/unarchive")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<PortfolioDeleteCheckDTO> unarchiveBuilding(@PathVariable UUID id) {
        return ResponseEntity.ok(deletion.unarchive(PortfolioDeletionService.Kind.BUILDING, id));
    }
}
