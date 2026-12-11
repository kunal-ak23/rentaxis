package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.api.dto.ParkingSpotBulkCreateRequest;
import com.datagami.rentaxis.api.dto.ParkingSpotCreateRequest;
import com.datagami.rentaxis.api.dto.ParkingSpotAttachmentRequest;
import com.datagami.rentaxis.api.dto.ParkingSpotDTO;
import com.datagami.rentaxis.api.dto.ParkingSpotUpdateRequest;
import com.datagami.rentaxis.api.dto.ParkingSummaryDTO;
import com.datagami.rentaxis.core.service.BookingService;
import com.datagami.rentaxis.core.service.FacilityService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.ParkingSpotBuildingScope;
import com.datagami.rentaxis.domain.entity.enums.BookingRequestStatus;
import com.datagami.rentaxis.domain.repository.BookingRequestRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotBuildingScopeRepository;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Admin inventory surface for parking spots. Same RBAC split as AmenityController. */
@RestController
@RequestMapping("/api/v1/parking-spots")
@PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER')")
public class ParkingSpotController {

    private final FacilityService facilityService;
    private final BookingService bookingService;
    private final BookingRequestRepository bookingRequestRepository;
    private final ParkingSpotBuildingScopeRepository spotScopeRepository;
    private final PropertyScope propertyScope;

    public ParkingSpotController(FacilityService facilityService,
                                 BookingService bookingService,
                                 BookingRequestRepository bookingRequestRepository,
                                 ParkingSpotBuildingScopeRepository spotScopeRepository,
                                 PropertyScope propertyScope) {
        this.facilityService = facilityService;
        this.bookingService = bookingService;
        this.bookingRequestRepository = bookingRequestRepository;
        this.spotScopeRepository = spotScopeRepository;
        this.propertyScope = propertyScope;
    }

    @GetMapping
    public ResponseEntity<Page<ParkingSpotDTO>> list(
            @RequestParam(required = false) UUID propertyId,
            @PageableDefault(sort = "createdAt", direction = Sort.Direction.ASC) Pageable pageable) {
        checkPropertyManagerAccess(propertyId);
        UUID tenantId = TenantContextHolder.getTenantId();
        Page<ParkingSpot> page = facilityService.listParkingSpots(tenantId, propertyId, pageable);

        List<UUID> ids = page.getContent().stream().map(ParkingSpot::getId).toList();
        Map<UUID, Long> pendingCounts = batchCounts(tenantId, ids, BookingRequestStatus.PENDING);
        Set<UUID> heldToday = bookingService.spotsHeldToday(tenantId, ids);
        Map<UUID, List<UUID>> buildingIdsBySpot = batchBuildingIds(ids);
        Map<UUID, FacilityService.AttachedUnit> attached = facilityService.attachedUnits(tenantId, page.getContent());

        return ResponseEntity.ok(page.map(s -> toDTO(s,
                buildingIdsBySpot.getOrDefault(s.getId(), List.of()),
                heldToday.contains(s.getId()),
                pendingCounts.getOrDefault(s.getId(), 0L),
                attached)));
    }

    /**
     * Demo feedback 2026-09-29: the property Overview's counts — active spots,
     * assigned (held by an approved booking) and free — in one call. The list is
     * paged, so counting from it would take a request per page.
     */
    private com.datagami.rentaxis.core.service.lease.ContractParkingService contractParking;

    @org.springframework.beans.factory.annotation.Autowired
    public void setContractParking(com.datagami.rentaxis.core.service.lease.ContractParkingService contractParking) {
        this.contractParking = contractParking;
    }

    /**
     * Changeset 219: the bays a contract may rent as additional parking for
     * {@code [from, to]} — active, not for visitors, not attached to a unit, and not
     * booked over any of those dates (the contract {@code leaseId}'s own reservations
     * aside, so a draft being edited still sees the bays it holds). Oldest first.
     */
    @GetMapping("/available-for-contract")
    public ResponseEntity<List<ParkingSpotDTO>> availableForContract(
            @RequestParam UUID propertyId,
            @RequestParam @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate to,
            @RequestParam(required = false) UUID leaseId) {
        checkPropertyManagerAccess(propertyId);
        UUID tenantId = TenantContextHolder.getTenantId();
        List<ParkingSpot> bays = contractParking.availableBays(propertyId, from, to, leaseId);
        List<UUID> ids = bays.stream().map(ParkingSpot::getId).toList();
        Map<UUID, List<UUID>> buildingIdsBySpot = batchBuildingIds(ids);
        return ResponseEntity.ok(bays.stream().map(s -> toDTO(s,
                buildingIdsBySpot.getOrDefault(s.getId(), List.of()), false, 0L, Map.of())).toList());
    }

    @GetMapping("/summary")
    public ResponseEntity<ParkingSummaryDTO> summary(@RequestParam UUID propertyId) {
        checkPropertyManagerAccess(propertyId);
        return ResponseEntity.ok(facilityService.parkingSummary(TenantContextHolder.getTenantId(), propertyId));
    }

    /**
     * Client demo 2026-12-01: the parking counts per building (attached, available,
     * handicap, visitor, EV) for the Parking tab's summary.
     */
    @GetMapping("/summary/buildings")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.ParkingBuildingSummaryDTO>> buildingSummary(
            @RequestParam UUID propertyId) {
        checkPropertyManagerAccess(propertyId);
        UUID tenantId = TenantContextHolder.getTenantId();
        return ResponseEntity.ok(facilityService.parkingBuildingSummary(tenantId, propertyId,
                ids -> bookingService.spotsHeldToday(tenantId, ids)));
    }

    @PostMapping
    public ResponseEntity<ParkingSpotDTO> create(@Valid @RequestBody ParkingSpotCreateRequest req) {
        checkPropertyManagerAccess(req.propertyId());
        UUID tenantId = TenantContextHolder.getTenantId();
        ParkingSpot created = facilityService.createParkingSpot(tenantId, req);
        return ResponseEntity.status(HttpStatus.CREATED).body(toDTO(created));
    }

    @PostMapping("/bulk")
    public ResponseEntity<List<ParkingSpotDTO>> bulkCreate(@Valid @RequestBody ParkingSpotBulkCreateRequest req) {
        checkPropertyManagerAccess(req.propertyId());
        UUID tenantId = TenantContextHolder.getTenantId();
        List<ParkingSpot> created = facilityService.bulkCreateParkingSpots(tenantId, req);

        // Batch mapping, same as list() — a 500-spot bulk create must not turn into
        // up to 1500 per-row lookups. Freshly created spots always come back with
        // pendingCount 0 / held false, but the batch calls stay here (they'll just
        // return empty maps) so this path can't silently regress to per-row lookups.
        List<UUID> ids = created.stream().map(ParkingSpot::getId).toList();
        Map<UUID, Long> pendingCounts = batchCounts(tenantId, ids, BookingRequestStatus.PENDING);
        Set<UUID> heldToday = bookingService.spotsHeldToday(tenantId, ids);
        Map<UUID, List<UUID>> buildingIdsBySpot = batchBuildingIds(ids);

        Map<UUID, FacilityService.AttachedUnit> attached = facilityService.attachedUnits(tenantId, created);

        List<ParkingSpotDTO> dtos = created.stream()
                .map(s -> toDTO(s,
                        buildingIdsBySpot.getOrDefault(s.getId(), List.of()),
                        heldToday.contains(s.getId()),
                        pendingCounts.getOrDefault(s.getId(), 0L),
                        attached))
                .toList();
        return ResponseEntity.status(HttpStatus.CREATED).body(dtos);
    }

    @PutMapping("/{id}")
    public ResponseEntity<ParkingSpotDTO> update(@PathVariable UUID id,
                                                 @Valid @RequestBody ParkingSpotUpdateRequest req) {
        UUID tenantId = TenantContextHolder.getTenantId();
        checkPropertyManagerAccess(facilityService.getParkingSpot(tenantId, id).getPropertyId());
        return ResponseEntity.ok(toDTO(facilityService.updateParkingSpot(tenantId, id, req)));
    }

    /**
     * Attached parking (2026-10-17 ruling): {@code {"unitId": "<uuid>"}} allocates the
     * bay to that unit of its property (and towers); {@code {"unitId": null}} detaches
     * it so it is bookable again. Refused while the bay has an approved or pending
     * booking reaching today or later. The unit is looked up in the caller's tenant
     * only, so another organisation's unit is a 404.
     */
    @PutMapping("/{id}/attachment")
    public ResponseEntity<ParkingSpotDTO> setAttachment(@PathVariable UUID id,
                                                        @RequestBody ParkingSpotAttachmentRequest req) {
        UUID tenantId = TenantContextHolder.getTenantId();
        checkPropertyManagerAccess(facilityService.getParkingSpot(tenantId, id).getPropertyId());
        return ResponseEntity.ok(toDTO(facilityService.setParkingSpotAttachment(
                tenantId, id, req == null ? null : req.unitId())));
    }

    /** Soft-deactivate — existing booking requests are untouched. */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deactivate(@PathVariable UUID id) {
        UUID tenantId = TenantContextHolder.getTenantId();
        checkPropertyManagerAccess(facilityService.getParkingSpot(tenantId, id).getPropertyId());
        facilityService.deactivateParkingSpot(tenantId, id);
        return ResponseEntity.noContent().build();
    }

    /**
     * PROPERTY_MANAGER only on their assigned properties, through the shared
     * {@link PropertyScope} (404 out of scope). A manager must name a property.
     */
    private void checkPropertyManagerAccess(UUID propertyId) {
        propertyScope.requirePropertyNamedByManager(propertyId);
        propertyScope.requireCanAccessProperty(propertyId);
    }

    /**
     * One query per status regardless of page size, not one per row. Guarded for
     * the empty-page case so a filtered list with no results skips the round-trip.
     */
    private Map<UUID, Long> batchCounts(UUID tenantId, List<UUID> spotIds, BookingRequestStatus status) {
        if (spotIds.isEmpty()) {
            return Map.of();
        }
        return bookingRequestRepository.countByParkingSpotIdIn(tenantId, spotIds, status).stream()
                .collect(Collectors.toMap(row -> (UUID) row[0], row -> (Long) row[1]));
    }

    private Map<UUID, List<UUID>> batchBuildingIds(List<UUID> spotIds) {
        if (spotIds.isEmpty()) {
            return Map.of();
        }
        return spotScopeRepository.findByParkingSpotIdIn(spotIds).stream()
                .collect(Collectors.groupingBy(ParkingSpotBuildingScope::getParkingSpotId,
                        Collectors.mapping(ParkingSpotBuildingScope::getBuildingId, Collectors.toList())));
    }

    /** Single-resource mapping for create/update/delete responses — batch mapping is used for list() and bulkCreate(). */
    private ParkingSpotDTO toDTO(ParkingSpot s) {
        UUID tenantId = TenantContextHolder.getTenantId();
        return toDTO(s, facilityService.parkingSpotBuildingIds(s.getId()),
                bookingService.spotHeld(tenantId, s.getId()), bookingService.countPendingForSpot(s.getId()),
                facilityService.attachedUnits(tenantId, List.of(s)));
    }

    private ParkingSpotDTO toDTO(ParkingSpot s, List<UUID> buildingIds, boolean held, long pendingCount,
                                 Map<UUID, FacilityService.AttachedUnit> attachedUnits) {
        FacilityService.AttachedUnit unit = s.getAttachedUnitId() == null ? null : attachedUnits.get(s.getAttachedUnitId());
        return new ParkingSpotDTO(s.getId(), s.getPropertyId(), s.getSpotNumber(), s.getLevel(),
                photoUrls(s.getPhotoUrls()), s.isCovered(), s.isActive(), buildingIds,
                // An attached bay is not bookable, so never "held" by a booking.
                held && s.getAttachedUnitId() == null, pendingCount,
                s.getCreatedAt(), s.getUpdatedAt(), s.getFeeType(), s.getFeeAmount(),
                s.getAttachedUnitId(), unit == null ? null : unit.unitNumber(),
                unit == null ? null : unit.buildingName(), s.getIncomeAccountId(),
                s.isHandicap(), s.isVisitor(), s.isEvCharging(), s.getVehiclePlate());
    }

    private List<String> photoUrls(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return java.util.Arrays.stream(raw.split("\\R"))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
