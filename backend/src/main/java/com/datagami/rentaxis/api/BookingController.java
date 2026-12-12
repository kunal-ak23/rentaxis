package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.api.dto.BookingCreateRequest;
import com.datagami.rentaxis.api.dto.BookingDetailDTO;
import com.datagami.rentaxis.api.dto.BookingOnBehalfRequest;
import com.datagami.rentaxis.api.dto.BookingQuoteDTO;
import com.datagami.rentaxis.api.dto.BookingRequestDTO;
import com.datagami.rentaxis.api.dto.DecisionRequest;
import com.datagami.rentaxis.api.dto.MyFacilitiesDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.BookingFeeService;
import com.datagami.rentaxis.core.service.BookingService;
import com.datagami.rentaxis.core.service.lease.LeaseVat;
import com.datagami.rentaxis.core.service.penalty.PenaltyAssessmentService;
import com.datagami.rentaxis.core.service.FacilityService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.BookingRequest;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.PropertyAmenity;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.BookingRequestStatus;
import com.datagami.rentaxis.domain.entity.enums.BookingResourceType;
import com.datagami.rentaxis.domain.repository.BookingRequestRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotRepository;
import com.datagami.rentaxis.domain.repository.PropertyAmenityRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Booking lifecycle HTTP surface, admin and renter sides. RBAC lives here —
 * {@code BookingService} implements none of it (gate-pass split). Two checks
 * exist nowhere else: {@link #requireUnitOnActiveLease} (a renter may only
 * book against a unit on their own current contract — the service trusts the unit
 * completely), and the {@link #release} role branch (renter path passes
 * actorIsAdmin=false so the service enforces the owner rule). Renters never
 * see other applicants — otherRequests appears only in the admin detail, and
 * {@code /facilities/my} carries pendingCount/held only (no identities).
 */
@RestController
@RequestMapping("/api/v1")
public class BookingController {

    private static final String RENTER_AUTHORITY = "ROLE_RENTER";

    private final BookingService bookingService;
    private final FacilityService facilityService;
    private final RenterRepository renterRepository;
    private final LeaseRepository leaseRepository;
    private final UnitRepository unitRepository;
    private final UserRepository userRepository;
    private final PropertyScope propertyScope;
    private final PropertyAmenityRepository amenityRepository;
    private final PropertyRepository propertyRepository;
    private final ParkingSpotRepository parkingSpotRepository;
    private final BookingRequestRepository bookingRequestRepository;

    public BookingController(BookingService bookingService,
                             FacilityService facilityService,
                             RenterRepository renterRepository,
                             LeaseRepository leaseRepository,
                             UnitRepository unitRepository,
                             UserRepository userRepository,
                             PropertyScope propertyScope,
                             PropertyAmenityRepository amenityRepository,
                             PropertyRepository propertyRepository,
                             ParkingSpotRepository parkingSpotRepository,
                             BookingRequestRepository bookingRequestRepository) {
        this.bookingService = bookingService;
        this.facilityService = facilityService;
        this.renterRepository = renterRepository;
        this.leaseRepository = leaseRepository;
        this.unitRepository = unitRepository;
        this.userRepository = userRepository;
        this.propertyScope = propertyScope;
        this.amenityRepository = amenityRepository;
        this.propertyRepository = propertyRepository;
        this.parkingSpotRepository = parkingSpotRepository;
        this.bookingRequestRepository = bookingRequestRepository;
    }

    private com.datagami.rentaxis.domain.repository.PenaltyAssessmentRepository charges;

    /** The booking fee's collection row (paid status, receipt). Absent in unit tests: no receipt fields. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCharges(com.datagami.rentaxis.domain.repository.PenaltyAssessmentRepository charges) {
        this.charges = charges;
    }

    private BookingFeeService bookingFees;

    /** The renter's live lease, for a staff quote's VAT; absent in unit tests (standard VAT then). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBookingFees(BookingFeeService bookingFees) {
        this.bookingFees = bookingFees;
    }

    private PenaltyAssessmentService penalties;

    /** VAT on a quote follows the charge rules; absent in unit tests, where a renter's quote carries no VAT. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPenalties(PenaltyAssessmentService penalties) {
        this.penalties = penalties;
    }

    // ----------------------------------------------------------------- admin

    @GetMapping("/bookings")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)   // maps lazy associations (OSIV is off)
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER')")
    public ResponseEntity<Page<BookingRequestDTO>> list(
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) BookingRequestStatus status,
            @RequestParam(required = false) BookingResourceType resourceType,
            @PageableDefault(sort = "createdAt", direction = Sort.Direction.ASC) Pageable pageable) {
        Page<BookingRequest> page;
        if (propertyScope.isScoped() && propertyId == null) {
            List<UUID> assignedPropertyIds = propertyScope.scopedPropertyIds();
            page = bookingService.searchAssignedProperties(
                    tenantId(), assignedPropertyIds, status, resourceType, pageable);
        } else {
            checkPropertyManagerAccess(propertyId);
            page = bookingService.search(tenantId(), propertyId, status, resourceType, pageable);
        }
        Map<UUID, String> unitNumbers = unitNumbers(page.getContent());
        Map<UUID, User> renters = renterUsers(page.getContent());
        Map<UUID, String> resourceNames = resourceNames(page.getContent());
        Map<UUID, Property> properties = properties(page.getContent());
        Map<UUID, Object[]> feeRows = feeRows(page.getContent());
        Map<UUID, Long> contracts = contractNumbers(page.getContent());
        return ResponseEntity.ok(page.map(b -> toDTO(
                b, unitNumbers, renters, resourceNames, properties, feeRows.get(b.getChargeId()), contracts)));
    }

    @GetMapping("/bookings/{id}")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)   // maps lazy associations (OSIV is off)
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER')")
    public ResponseEntity<BookingDetailDTO> get(@PathVariable UUID id) {
        BookingRequest booking = bookingService.get(tenantId(), id);
        checkPropertyManagerAccess(booking.getPropertyId());
        return ResponseEntity.ok(new BookingDetailDTO(
                toDTO(booking), toDTOs(bookingService.otherRequests(booking))));
    }

    @PostMapping("/bookings/{id}/approve")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER')")
    public ResponseEntity<BookingRequestDTO> approve(@PathVariable UUID id,
                                                     @Valid @RequestBody(required = false) DecisionRequest body) {
        UUID tenantId = tenantId();
        checkPropertyManagerAccess(bookingService.get(tenantId, id).getPropertyId());
        return ResponseEntity.ok(toDTO(bookingService.approve(
                tenantId, id, currentUserId(), body == null ? null : body.adminNote())));
    }

    /**
     * Spec 2026-11-19 section 4: the office books a bay or amenity for a renter on one of the renter's
     * units. Created and approved in one transaction, so the fee posts at once; the renter must hold
     * a live lease on the unit ({@code booking.noLease} otherwise, nothing created). A manager is
     * checked against the unit's property, like the other staff endpoints.
     */
    @PostMapping("/bookings/on-behalf")
    // One transaction for the create, the approval and the mapping (lazy unit and property reads, OSIV off).
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER')")
    public ResponseEntity<BookingRequestDTO> createOnBehalf(@Valid @RequestBody BookingOnBehalfRequest req) {
        UUID tenantId = tenantId();
        UUID unitId = req.booking().unitId();
        if (unitId == null) {
            throw new BusinessRuleViolationException("unitId is required");
        }
        Unit unit = unitRepository.findWithPlaceByTenantIdAndId(tenantId, unitId)
                .orElseThrow(() -> new NotFoundException("Unit not found"));
        checkPropertyManagerAccess(unit.getProperty().getId());
        BookingRequest booking = bookingService.createOnBehalf(
                tenantId, currentUserId(), req.renterUserId(), unit, req.booking());
        return ResponseEntity.status(HttpStatus.CREATED).body(toDTO(booking));
    }

    @PostMapping("/bookings/{id}/reject")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER')")
    public ResponseEntity<BookingRequestDTO> reject(@PathVariable UUID id,
                                                    @Valid @RequestBody(required = false) DecisionRequest body) {
        UUID tenantId = tenantId();
        checkPropertyManagerAccess(bookingService.get(tenantId, id).getPropertyId());
        return ResponseEntity.ok(toDTO(bookingService.reject(
                tenantId, id, currentUserId(), body == null ? null : body.adminNote())));
    }

    /** Follow-up ruling R12: the office cancels an approved booking, crediting a paid fee back. */
    @PostMapping("/bookings/{id}/staff-cancel")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER')")
    public ResponseEntity<BookingRequestDTO> staffCancel(@PathVariable UUID id,
                                                         @Valid @RequestBody(required = false) DecisionRequest body) {
        UUID tenantId = tenantId();
        checkPropertyManagerAccess(bookingService.get(tenantId, id).getPropertyId());
        return ResponseEntity.ok(toDTO(bookingService.cancelByStaff(
                tenantId, id, currentUserId(), body == null ? null : body.adminNote())));
    }

    /**
     * Shared admin/renter endpoint, branching on role like GatePassController.isGuard():
     * renters go through the owner-enforcing path, admins (after the PM assignment
     * check, propertyId derived from the loaded booking) may release any approved
     * parking booking in the tenant.
     */
    @PostMapping("/bookings/{id}/release")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER','RENTER')")
    public ResponseEntity<BookingRequestDTO> release(@PathVariable UUID id) {
        UUID tenantId = tenantId();
        if (isRenter()) {
            return ResponseEntity.ok(toDTO(bookingService.release(tenantId, id, currentUserId(), false)));
        }
        BookingRequest booking = bookingService.get(tenantId, id);
        checkPropertyManagerAccess(booking.getPropertyId());
        return ResponseEntity.ok(toDTO(bookingService.release(tenantId, id, currentUserId(), true)));
    }

    // ---------------------------------------------------------------- renter

    /**
     * Facilities visible to the caller's active-lease units. Renters get
     * pendingCount/held only — never other applicants' identities. Counts are
     * resolved via two batch queries total (one per resource type), never
     * per-resource, regardless of how many units/leases the renter has.
     */
    @GetMapping("/facilities/my")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)   // maps lazy associations (OSIV is off)
    @PreAuthorize("hasRole('RENTER')")
    public ResponseEntity<MyFacilitiesDTO> myFacilities() {
        UUID tenantId = tenantId();
        UUID userId = currentUserId();
        Renter renter = renterRepository.findByUserId(userId)
                .orElseThrow(() -> new NotFoundException("No renter profile linked to this user"));
        if (!tenantId.equals(renter.getTenantId())) {
            throw new NotFoundException("No renter profile linked to this user");
        }
        // R3 round 1: the shared "current contract" rule (live, today inside the term),
        // the same one gate passes and tickets use.
        List<Unit> units = leaseRepository.findCurrentForRenterUser(tenantId, userId, java.time.LocalDate.now()).stream()
                .map(Lease::getUnit)
                .distinct()
                .toList();

        Map<UUID, PropertyAmenity> amenitiesById = new LinkedHashMap<>();
        Map<UUID, ParkingSpot> spotsById = new LinkedHashMap<>();
        Map<UUID, String> propertyNameByAmenity = new HashMap<>();
        Map<UUID, String> propertyNameBySpot = new HashMap<>();
        for (Unit unit : units) {
            FacilityService.VisibleFacilities visible = facilityService.visibleFacilities(tenantId, unit);
            String propertyName = unit.getProperty().getNameEn();
            for (PropertyAmenity a : visible.amenities()) {
                amenitiesById.putIfAbsent(a.getId(), a);
                propertyNameByAmenity.putIfAbsent(a.getId(), propertyName);
            }
            for (ParkingSpot s : visible.parkingSpots()) {
                spotsById.putIfAbsent(s.getId(), s);
                propertyNameBySpot.putIfAbsent(s.getId(), propertyName);
            }
        }

        List<UUID> amenityIds = List.copyOf(amenitiesById.keySet());
        List<UUID> spotIds = List.copyOf(spotsById.keySet());
        Map<UUID, Long> amenityPending = batchCounts(
                amenityIds.isEmpty() ? List.of()
                        : bookingRequestRepository.countByAmenityIdIn(tenantId, amenityIds, BookingRequestStatus.PENDING));
        Map<UUID, Long> spotPending = batchCounts(
                spotIds.isEmpty() ? List.of()
                        : bookingRequestRepository.countByParkingSpotIdIn(tenantId, spotIds, BookingRequestStatus.PENDING));
        // Changeset 175: held = an approved booking covers today; the renter also sees
        // the dates bays are taken, so a later, non-overlapping range can be asked for.
        java.util.Set<UUID> spotHeld = bookingService.spotsHeldToday(tenantId, spotIds);
        Map<UUID, List<MyFacilitiesDTO.BookedRangeDTO>> bookedRanges = new HashMap<>();
        for (BookingRequest b : bookingService.approvedSpotBookingsAhead(tenantId, spotIds)) {
            bookedRanges.computeIfAbsent(b.getParkingSpotId(), k -> new java.util.ArrayList<>())
                    .add(new MyFacilitiesDTO.BookedRangeDTO(b.getPreferredDate(), b.getPreferredEndDate()));
        }

        List<MyFacilitiesDTO.RenterAmenityDTO> amenityDTOs = amenitiesById.values().stream()
                .map(a -> new MyFacilitiesDTO.RenterAmenityDTO(a.getId(), a.getPropertyId(),
                        propertyNameByAmenity.get(a.getId()), a.getNameEn(), a.getNameAr(),
                        a.getDescription(), photoUrls(a.getPhotoUrls()), a.isBookable(), amenityPending.getOrDefault(a.getId(), 0L),
                        a.getFeeType(), a.getFeeAmount()))
                .toList();
        List<MyFacilitiesDTO.RenterParkingSpotDTO> spotDTOs = spotsById.values().stream()
                .map(s -> new MyFacilitiesDTO.RenterParkingSpotDTO(s.getId(), s.getPropertyId(),
                        propertyNameBySpot.get(s.getId()), s.getSpotNumber(), s.getLevel(),
                        photoUrls(s.getPhotoUrls()), s.isCovered(), spotHeld.contains(s.getId()),
                        spotPending.getOrDefault(s.getId(), 0L), s.getFeeType(), s.getFeeAmount(),
                        bookedRanges.getOrDefault(s.getId(), List.of()), s.isHandicap(), s.isEvCharging()))
                .toList();

        // Attached parking: the bays allocated to the units of the renter's current
        // contracts — only theirs, since the units come from their own leases.
        Map<UUID, Unit> unitsById = new LinkedHashMap<>();
        units.forEach(u -> unitsById.putIfAbsent(u.getId(), u));
        List<MyFacilitiesDTO.AllocatedParkingDTO> allocated = facilityService
                .allocatedParking(tenantId, unitsById.keySet()).stream()
                .map(s -> {
                    Unit u = unitsById.get(s.getAttachedUnitId());
                    return new MyFacilitiesDTO.AllocatedParkingDTO(s.getId(), s.getPropertyId(),
                            u == null ? null : u.getProperty().getNameEn(), s.getAttachedUnitId(),
                            u == null ? null : u.getUnitNumber(), s.getSpotNumber(), s.getLevel(),
                            s.isCovered(), photoUrls(s.getPhotoUrls()),
                            s.isHandicap(), s.isVisitor(), s.isEvCharging());
                })
                .toList();

        return ResponseEntity.ok(new MyFacilitiesDTO(amenityDTOs, spotDTOs, allocated));
    }

    /**
     * The server's fee quote for a bay or amenity and dates (spec 2026-11-19 §1), so the month and day
     * maths and the VAT live in one place. A renter may quote only what {@code /facilities/my} shows
     * them (404 otherwise, so ids cannot be probed) and gets VAT as approval would charge it on their
     * live lease; staff quote any resource of the tenant (a manager only on assigned properties).
     * Staff booking for a renter pass {@code unitId} and {@code renterUserId}, and the VAT follows
     * that renter's live lease on the unit exactly as approval will charge it (final review m4);
     * without them, or with no live lease, the VAT is at the standard rate.
     */
    @GetMapping("/bookings/quote")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)   // lazy unit/property reads (OSIV is off)
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER','RENTER')")
    public ResponseEntity<BookingQuoteDTO> quote(
            @RequestParam BookingResourceType resourceType,
            @RequestParam UUID resourceId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate start,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate end,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.TIME) LocalTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.TIME) LocalTime to,
            @RequestParam(required = false) UUID unitId,
            @RequestParam(required = false) UUID renterUserId) {
        // PR #468 review I1: bounded before anything is looked up or priced.
        BookingService.validateQuoteDates(start, end);
        UUID tenantId = tenantId();
        boolean parking = resourceType == BookingResourceType.PARKING_SPOT;
        ParkingSpot spot = null;
        PropertyAmenity amenity = null;
        if (parking) {
            spot = facilityService.findParkingSpot(tenantId, resourceId)
                    .orElseThrow(() -> new NotFoundException("Parking spot not found"));
        } else {
            amenity = facilityService.findAmenity(tenantId, resourceId)
                    .orElseThrow(() -> new NotFoundException("Amenity not found"));
        }
        String feeType = parking ? spot.getFeeType() : amenity.getFeeType();
        BigDecimal unitAmount = parking ? spot.getFeeAmount() : amenity.getFeeAmount();
        UUID propertyId = parking ? spot.getPropertyId() : amenity.getPropertyId();
        BigDecimal net = BookingFeeService.quote(feeType, unitAmount, start, end, from, to);

        BigDecimal vat;
        if (isRenter()) {
            Lease lease = requireLeaseSeeing(tenantId, currentUserId(), resourceId, parking);
            vat = penalties == null ? BigDecimal.ZERO.setScale(2) : penalties.bookingFeeVat(lease, net);
        } else {
            checkPropertyManagerAccess(propertyId);
            vat = staffQuoteVat(tenantId, unitId, renterUserId, net);
        }
        return ResponseEntity.ok(new BookingQuoteDTO(feeType == null ? "FREE" : feeType,
                unitAmount == null ? BigDecimal.ZERO.setScale(2) : unitAmount, net, vat, net.add(vat)));
    }

    /** VAT on a staff quote: per the renter's live lease on the unit when both are given, else the standard rate. */
    private BigDecimal staffQuoteVat(UUID tenantId, UUID unitId, UUID renterUserId, BigDecimal net) {
        if (unitId == null || renterUserId == null || bookingFees == null || penalties == null) {
            return LeaseVat.vatOfNet(net);
        }
        Lease lease;
        try {
            lease = bookingFees.requireLiveLease(tenantId, unitId, renterUserId);
        } catch (BusinessRuleViolationException noLease) {
            // The booking itself will be refused (booking.noLease); the quote stays informative.
            return LeaseVat.vatOfNet(net);
        }
        return penalties.bookingFeeVat(lease, net);
    }

    /**
     * The renter's current lease on a unit that sees the resource, by the same rule as
     * {@code /facilities/my}: 404 when none does (an attached bay, another property's resource,
     * an amenity scoped to other towers).
     */
    private Lease requireLeaseSeeing(UUID tenantId, UUID userId, UUID resourceId, boolean parking) {
        Renter renter = renterRepository.findByUserId(userId)
                .orElseThrow(() -> new NotFoundException("No renter profile linked to this user"));
        if (!tenantId.equals(renter.getTenantId())) {
            throw new NotFoundException("No renter profile linked to this user");
        }
        for (Lease lease : leaseRepository.findCurrentForRenterUser(tenantId, userId, LocalDate.now())) {
            FacilityService.VisibleFacilities visible = facilityService.visibleFacilities(tenantId, lease.getUnit());
            boolean sees = parking
                    ? visible.parkingSpots().stream().anyMatch(s -> resourceId.equals(s.getId()))
                    : visible.amenities().stream().anyMatch(a -> resourceId.equals(a.getId()));
            if (sees) return lease;
        }
        throw new NotFoundException(parking ? "Parking spot not found" : "Amenity not found");
    }

    @PostMapping("/bookings")
    // One transaction for the lease check, the create and the mapping: the unit comes
    // from the lease as a lazy proxy, and BookingService reads its property and building
    // (FacilityService.amenityVisibleToUnit). With OSIV off a proxy loaded here outside a
    // transaction could not initialise there (sim4y S16-05: every renter booking 500'd).
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('RENTER')")
    public ResponseEntity<BookingRequestDTO> create(@Valid @RequestBody BookingCreateRequest req) {
        UUID tenantId = tenantId();
        UUID userId = currentUserId();
        Unit unit = requireUnitOnActiveLease(tenantId, userId, req.unitId());
        BookingRequest booking = bookingService.create(tenantId, userId, unit, req);
        return ResponseEntity.status(HttpStatus.CREATED).body(toDTO(booking));
    }

    @GetMapping("/bookings/my")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)   // maps lazy associations (OSIV is off)
    @PreAuthorize("hasRole('RENTER')")
    public List<BookingRequestDTO> mine() {
        return toDTOs(bookingService.listMine(tenantId(), currentUserId()));
    }

    @PostMapping("/bookings/{id}/cancel")
    @PreAuthorize("hasRole('RENTER')")
    public ResponseEntity<BookingRequestDTO> cancel(@PathVariable UUID id) {
        return ResponseEntity.ok(toDTO(bookingService.cancel(tenantId(), id, currentUserId())));
    }

    // -------------------------------------------------------------- helpers

    /**
     * The renter-side authorization check for POST /bookings: the caller must hold
     * an ACTIVE lease on the unit. 404 rather than 403 so a renter cannot use the
     * status code to discover unit ids (GatePassController.requireUnitOnActiveLease).
     */
    private Unit requireUnitOnActiveLease(UUID tenantId, UUID userId, UUID unitId) {
        if (unitId == null) {
            throw new BusinessRuleViolationException("unitId is required");
        }
        Renter renter = renterRepository.findByUserId(userId)
                .orElseThrow(() -> new NotFoundException("No renter profile linked to this user"));
        if (!tenantId.equals(renter.getTenantId())) {
            throw new NotFoundException("No renter profile linked to this user");
        }
        // R3 round 1: a current contract — live and today inside its term — not merely
        // ACTIVE (an ended lease no expiry job has closed yet stays ACTIVE). Same rule as
        // gate passes and tickets (LeaseRepository.findCurrentForRenterUser).
        return leaseRepository.findCurrentForRenterUser(tenantId, userId, java.time.LocalDate.now()).stream()
                .filter(l -> unitId.equals(l.getUnit().getId()))
                .map(Lease::getUnit)
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Unit is not on an active lease of yours"));
    }

    /**
     * PROPERTY_MANAGER only on their assigned properties, through the shared
     * {@link PropertyScope} (404 out of scope). A manager must name a property.
     */
    private void checkPropertyManagerAccess(UUID propertyId) {
        propertyScope.requirePropertyNamedByManager(propertyId);
        propertyScope.requireCanAccessProperty(propertyId);
    }

    private boolean isRenter() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(RENTER_AUTHORITY::equals);
    }

    private UUID currentUserId() {
        return UUID.fromString(SecurityContextHolder.getContext().getAuthentication().getName());
    }

    private UUID tenantId() {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) {
            throw new BusinessRuleViolationException("No tenant context on this request");
        }
        return tenantId;
    }

    private static Map<UUID, Long> batchCounts(List<Object[]> rows) {
        if (rows.isEmpty()) {
            return Map.of();
        }
        return rows.stream().collect(Collectors.toMap(row -> (UUID) row[0], row -> (Long) row[1]));
    }

    private static List<String> photoUrls(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return java.util.Arrays.stream(raw.split("\\R"))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    // ---- mapping: batched joins, GatePassController.toSummaries style ----

    private List<BookingRequestDTO> toDTOs(List<BookingRequest> bookings) {
        Map<UUID, String> unitNumbers = unitNumbers(bookings);
        Map<UUID, User> renters = renterUsers(bookings);
        Map<UUID, String> resourceNames = resourceNames(bookings);
        Map<UUID, Property> properties = properties(bookings);
        Map<UUID, Object[]> feeRows = feeRows(bookings);
        Map<UUID, Long> contracts = contractNumbers(bookings);
        return bookings.stream()
                .map(b -> toDTO(b, unitNumbers, renters, resourceNames, properties, feeRows.get(b.getChargeId()),
                        contracts))
                .toList();
    }

    /** Changeset 219: the contract number of each contract reservation's contract, by lease id. */
    private Map<UUID, Long> contractNumbers(List<BookingRequest> bookings) {
        List<UUID> ids = bookings.stream().map(BookingRequest::getLeaseId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        Map<UUID, Long> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        for (Lease lease : leaseRepository.findAllById(ids)) out.put(lease.getId(), lease.getContractNumber());
        return out;
    }

    private BookingRequestDTO toDTO(BookingRequest b) {
        return toDTOs(List.of(b)).getFirst();
    }

    /** Each fee charge's collection row, {@code [chargeId, chequeId, status, receiptNumber]}, by charge id. */
    private Map<UUID, Object[]> feeRows(List<BookingRequest> bookings) {
        List<UUID> chargeIds = bookings.stream().map(BookingRequest::getChargeId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        UUID tenantId = com.datagami.rentaxis.core.tenant.TenantContextHolder.getTenantId();
        // A mutable map: a booking with no charge looks itself up by a null key, which Map.of() refuses.
        if (charges == null || chargeIds.isEmpty() || tenantId == null) return new HashMap<>();
        Map<UUID, Object[]> out = new HashMap<>();
        for (Object[] r : charges.collectionRowsOf(tenantId, chargeIds)) out.put((UUID) r[0], r);
        return out;
    }

    private BookingRequestDTO toDTO(BookingRequest b, Map<UUID, String> unitNumbers,
                                    Map<UUID, User> renters, Map<UUID, String> resourceNames,
                                    Map<UUID, Property> properties, Object[] feeRow, Map<UUID, Long> contracts) {
        com.datagami.rentaxis.domain.entity.enums.ChequeStatus feeStatus = feeRow == null ? null
                : (com.datagami.rentaxis.domain.entity.enums.ChequeStatus) feeRow[2];
        boolean paid = feeStatus == com.datagami.rentaxis.domain.entity.enums.ChequeStatus.CLEARED;
        User renter = renters.get(b.getRenterUserId());
        Property property = properties.get(b.getPropertyId());
        UUID resourceId = b.getResourceType() == BookingResourceType.AMENITY
                ? b.getAmenityId() : b.getParkingSpotId();
        return new BookingRequestDTO(b.getId(), b.getResourceType(), b.getAmenityId(),
                b.getParkingSpotId(), resourceNames.get(resourceId), b.getPropertyId(),
                property == null ? null : property.getNameEn(),
                property == null ? null : property.getNameAr(),
                b.getUnitId(), unitNumbers.get(b.getUnitId()), b.getRenterUserId(),
                renter == null ? null : renter.getName(),
                renter == null ? null : renter.getEmail(),
                renter == null ? null : renter.getPhoneNumber(),
                b.getNote(), b.getPreferredDate(), b.getPreferredEndDate(), b.getPreferredStartTime(),
                b.getPreferredEndTime(), b.getStatus(), b.getAdminNote(),
                b.getDecidedByUserId(), b.getDecidedAt(), b.getCreatedAt(), b.getFeeAmount(), b.getChargeId(),
                feeStatus, paid ? (UUID) feeRow[1] : null, paid ? (String) feeRow[3] : null,
                b.getLeaseId(), b.getLeaseId() == null ? null : contracts.get(b.getLeaseId()));
    }

    private Map<UUID, String> unitNumbers(List<BookingRequest> bookings) {
        List<UUID> distinct = bookings.stream().map(BookingRequest::getUnitId).distinct().toList();
        if (distinct.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> byId = new HashMap<>();
        for (Unit unit : unitRepository.findAllById(distinct)) {
            byId.put(unit.getId(), unit.getUnitNumber());
        }
        return byId;
    }

    /** Tenant-scoped lookup so queue cards can identify their property without N+1 queries. */
    private Map<UUID, Property> properties(List<BookingRequest> bookings) {
        List<UUID> distinct = bookings.stream().map(BookingRequest::getPropertyId).distinct().toList();
        if (distinct.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Property> byId = new HashMap<>();
        for (Property property : propertyRepository.findByTenantIdAndIdIn(tenantId(), distinct)) {
            byId.put(property.getId(), property);
        }
        return byId;
    }

    /** Tenant-scoped in SQL, matching GatePassController.guardNames. */
    private Map<UUID, User> renterUsers(List<BookingRequest> bookings) {
        // A contract's reservation (changeset 219) has no renter user.
        List<UUID> distinct = bookings.stream().map(BookingRequest::getRenterUserId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            // Mutable: Map.of() throws on get(null), the key a contract's reservation looks itself up by.
            return new HashMap<>();
        }
        Map<UUID, User> byId = new HashMap<>();
        for (User user : userRepository.findByTenantIdAndIdIn(tenantId(), distinct)) {
            byId.put(user.getId(), user);
        }
        return byId;
    }

    private Map<UUID, String> resourceNames(List<BookingRequest> bookings) {
        List<UUID> amenityIds = bookings.stream()
                .filter(b -> b.getAmenityId() != null)
                .map(BookingRequest::getAmenityId).distinct().toList();
        List<UUID> spotIds = bookings.stream()
                .filter(b -> b.getParkingSpotId() != null)
                .map(BookingRequest::getParkingSpotId).distinct().toList();
        Map<UUID, String> names = new HashMap<>();
        if (!amenityIds.isEmpty()) {
            for (PropertyAmenity a : amenityRepository.findAllById(amenityIds)) {
                names.put(a.getId(), a.getNameEn());
            }
        }
        if (!spotIds.isEmpty()) {
            for (ParkingSpot s : parkingSpotRepository.findAllById(spotIds)) {
                names.put(s.getId(), s.getSpotNumber());
            }
        }
        return names;
    }
}
