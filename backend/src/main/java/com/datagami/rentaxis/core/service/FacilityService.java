package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.AmenityCreateRequest;
import com.datagami.rentaxis.api.dto.AmenityUpdateRequest;
import com.datagami.rentaxis.api.dto.ParkingSpotBulkCreateRequest;
import com.datagami.rentaxis.api.dto.ParkingSpotCreateRequest;
import com.datagami.rentaxis.api.dto.ParkingSpotUpdateRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.domain.entity.AmenityBuildingScope;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.ParkingSpotBuildingScope;
import com.datagami.rentaxis.domain.entity.PropertyAmenity;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.repository.AmenityBuildingScopeRepository;
import com.datagami.rentaxis.domain.repository.BuildingRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotBuildingScopeRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotRepository;
import com.datagami.rentaxis.domain.repository.PropertyAmenityRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Inventory CRUD and renter visibility for bookable facilities. No role logic
 * here — RBAC and property-manager assignment checks live in the controllers,
 * same split as the gate-pass module. Cross-tenant lookups throw
 * {@link NotFoundException} (404, never 403) so ids cannot be probed.
 */
@Service
@Transactional
public class FacilityService {

    /** Migration 69's unique index names — kept in sync with the constraint translation below. */
    static final String UQ_PARKING_SPOT_NUMBER = "uq_parking_spot_number";
    static final String UQ_AMENITY_BUILDING = "uq_amenity_building";
    static final String UQ_PARKING_SPOT_BUILDING = "uq_parking_spot_building";

    /** Bulk-import guardrail: keeps a single request from generating an unbounded insert batch. */
    static final int MAX_BULK_SPOT_NUMBERS = 500;

    private final PropertyAmenityRepository amenityRepository;
    private final AmenityBuildingScopeRepository amenityScopeRepository;
    private final ParkingSpotRepository spotRepository;
    private final ParkingSpotBuildingScopeRepository spotScopeRepository;
    private final PropertyRepository propertyRepository;
    private final BuildingRepository buildingRepository;

    private java.time.Clock clock = java.time.Clock.system(java.time.ZoneId.of("Asia/Dubai"));

    private com.datagami.rentaxis.domain.repository.BookingRequestRepository bookingRepository;
    private com.datagami.rentaxis.domain.repository.UnitRepository unitRepository;
    private jakarta.persistence.EntityManager entityManager;

    /** Setter-injected, like BookingService's extras: hand-built unit-test instances need no new argument. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setAttachmentRepositories(com.datagami.rentaxis.domain.repository.BookingRequestRepository bookingRepository,
                                          com.datagami.rentaxis.domain.repository.UnitRepository unitRepository) {
        this.bookingRepository = bookingRepository;
        this.unitRepository = unitRepository;
    }

    @jakarta.persistence.PersistenceContext
    public void setEntityManager(jakarta.persistence.EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    private com.datagami.rentaxis.domain.repository.AccountRepository accounts;

    @org.springframework.beans.factory.annotation.Autowired
    public void setAccounts(com.datagami.rentaxis.domain.repository.AccountRepository accounts) {
        this.accounts = accounts;
    }

    /** The income leaf a bay or amenity names for its booking fee: the shared rule, tenant-scoped. */
    private void requireIncomeAccount(UUID propertyId, UUID accountId) {
        com.datagami.rentaxis.domain.entity.Account account = accounts.findByIdScopedToTenant(accountId)
                .orElseThrow(() -> new BusinessRuleViolationException("Income account not found",
                        com.datagami.rentaxis.core.service.ledger.IncomeLeafRule.CODE, Map.of()));
        com.datagami.rentaxis.core.service.ledger.IncomeLeafRule.require(account, propertyId);
    }

    /** Tests pin "today" (Asia/Dubai). */
    void setClock(java.time.Clock clock) {
        this.clock = clock;
    }

    public FacilityService(PropertyAmenityRepository amenityRepository,
                           AmenityBuildingScopeRepository amenityScopeRepository,
                           ParkingSpotRepository spotRepository,
                           ParkingSpotBuildingScopeRepository spotScopeRepository,
                           PropertyRepository propertyRepository,
                           BuildingRepository buildingRepository) {
        this.amenityRepository = amenityRepository;
        this.amenityScopeRepository = amenityScopeRepository;
        this.spotRepository = spotRepository;
        this.spotScopeRepository = spotScopeRepository;
        this.propertyRepository = propertyRepository;
        this.buildingRepository = buildingRepository;
    }

    // ------------------------------------------------------------ amenities

    @Transactional(readOnly = true)
    public Page<PropertyAmenity> listAmenities(UUID tenantId, UUID propertyId, Pageable pageable) {
        if (propertyId != null) {
            return amenityRepository.findByTenantIdAndPropertyId(tenantId, propertyId, pageable);
        }
        return amenityRepository.findByTenantId(tenantId, pageable);
    }

    @Transactional(readOnly = true)
    public PropertyAmenity getAmenity(UUID tenantId, UUID id) {
        return findAmenity(tenantId, id).orElseThrow(() -> new NotFoundException("Amenity not found"));
    }

    /**
     * {@link #getAmenity} without the refusal, for callers to whom a missing row is an
     * ordinary outcome: catching getAmenity's NotFoundException inside a transaction does
     * not help, the throw has already marked that transaction rollback-only.
     */
    @Transactional(readOnly = true)
    public java.util.Optional<PropertyAmenity> findAmenity(UUID tenantId, UUID id) {
        return amenityRepository.findById(id).filter(a -> Objects.equals(a.getTenantId(), tenantId));
    }

    /**
     * Break-it R3 ops3 F7: takes the amenity's row lock for the caller's transaction
     * (a booking approval), so concurrent approvals of the same amenity run their
     * overlap check one after the other. Joins the caller's transaction.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void lockAmenity(UUID tenantId, UUID id) {
        amenityRepository.findByIdForUpdate(tenantId, id);
    }

    public PropertyAmenity createAmenity(UUID tenantId, AmenityCreateRequest req) {
        if (req.propertyId() == null) {
            throw new BusinessRuleViolationException("propertyId is required");
        }
        if (req.nameEn() == null || req.nameEn().isBlank()) {
            throw new BusinessRuleViolationException("nameEn is required");
        }
        if (req.incomeAccountId() != null) requireIncomeAccount(req.propertyId(), req.incomeAccountId());
        requirePropertyInTenant(tenantId, req.propertyId());

        PropertyAmenity amenity = new PropertyAmenity();
        amenity.setTenantId(tenantId);
        amenity.setPropertyId(req.propertyId());
        amenity.setNameEn(req.nameEn().trim());
        amenity.setNameAr(req.nameAr());
        amenity.setDescription(req.description());
        // Boolean-unboxing landmine: req.bookable() is a boxed Boolean and may be
        // null (client omitted the field). Null-check before touching the
        // primitive entity field instead of relying on ternary auto-unboxing.
        amenity.setBookable(req.bookable() == null || req.bookable());
        amenity.setActive(true);
        // F14-50: free, a fee per booking or per hour.
        BookingFeeService.validate(req.feeType(), req.feeAmount(), false);
        amenity.setFeeType(req.feeType() == null ? "FREE" : req.feeType());
        amenity.setFeeAmount("FREE".equals(amenity.getFeeType()) || req.feeAmount() == null
                ? java.math.BigDecimal.ZERO : req.feeAmount());
        amenity.setIncomeAccountId(req.incomeAccountId());
        PropertyAmenity saved = amenityRepository.save(amenity);

        // Freshly created — no existing scope rows to replace, so insert directly
        // instead of routing through the delete+flush+insert replace path.
        List<UUID> requested = validateBuildings(req.propertyId(),
                req.buildingIds() == null ? List.of() : req.buildingIds());
        insertAmenityScopeRows(tenantId, saved.getId(), requested);
        return saved;
    }

    public PropertyAmenity updateAmenity(UUID tenantId, UUID id, AmenityUpdateRequest req) {
        PropertyAmenity amenity = getAmenity(tenantId, id);
        if (req.nameEn() != null) {
            if (req.nameEn().isBlank()) {
                throw new BusinessRuleViolationException("nameEn is required");
            }
            amenity.setNameEn(req.nameEn().trim());
        }
        if (req.nameAr() != null) amenity.setNameAr(req.nameAr());
        if (req.description() != null) amenity.setDescription(req.description());
        if (req.bookable() != null) amenity.setBookable(req.bookable());
        if (req.active() != null) amenity.setActive(req.active());
        if (req.feeType() != null) {
            BookingFeeService.validate(req.feeType(), req.feeAmount(), false);
            amenity.setFeeType(req.feeType());
            amenity.setFeeAmount("FREE".equals(req.feeType()) ? java.math.BigDecimal.ZERO : req.feeAmount());
        }
        if (req.incomeAccountId() != null) {
            requireIncomeAccount(amenity.getPropertyId(), req.incomeAccountId());
            amenity.setIncomeAccountId(req.incomeAccountId());
        } else if (Boolean.TRUE.equals(req.clearIncomeAccount())) {
            amenity.setIncomeAccountId(null);
        }
        PropertyAmenity saved = amenityRepository.save(amenity);
        if (req.buildingIds() != null) {
            replaceAmenityScopes(tenantId, saved, req.buildingIds());
        }
        return saved;
    }

    /** Soft-deactivate: hides from renters, leaves existing requests untouched. */
    public void deactivateAmenity(UUID tenantId, UUID id) {
        PropertyAmenity amenity = getAmenity(tenantId, id);
        amenity.setActive(false);
        amenityRepository.save(amenity);
    }

    @Transactional(readOnly = true)
    public List<UUID> amenityBuildingIds(UUID amenityId) {
        return amenityScopeRepository.findByAmenityId(amenityId).stream()
                .map(AmenityBuildingScope::getBuildingId)
                .toList();
    }

    // -------------------------------------------------------------- parking

    @Transactional(readOnly = true)
    public Page<ParkingSpot> listParkingSpots(UUID tenantId, UUID propertyId, Pageable pageable) {
        if (propertyId != null) {
            return spotRepository.findByTenantIdAndPropertyId(tenantId, propertyId, pageable);
        }
        return spotRepository.findByTenantId(tenantId, pageable);
    }

    /**
     * The property Overview's parking tiles (demo feedback 2026-09-29), scoped to the
     * caller's tenant. Assigned is the bookable bays an approved booking holds today;
     * attached bays are counted apart and are never free.
     */
    @Transactional(readOnly = true)
    public com.datagami.rentaxis.api.dto.ParkingSummaryDTO parkingSummary(UUID tenantId, UUID propertyId) {
        long total = spotRepository.countByTenantIdAndPropertyIdAndActiveTrue(tenantId, propertyId);
        long assigned = spotRepository.countHeldActive(tenantId, propertyId, LocalDate.now(clock));
        long attached = spotRepository.countByTenantIdAndPropertyIdAndActiveTrueAndAttachedUnitIdIsNotNull(
                tenantId, propertyId);
        long inactive = spotRepository.countByTenantIdAndPropertyIdAndActiveFalse(tenantId, propertyId);
        // Changeset 198: the type counts, and visitor bays that are not attached — not
        // bookable, so never free. (A bay cannot become a visitor bay while a booking
        // holds it, so it is not also in "assigned".)
        List<ParkingSpot> active = spotRepository.findByTenantIdAndPropertyIdAndActiveTrue(tenantId, propertyId);
        long handicap = active.stream().filter(ParkingSpot::isHandicap).count();
        long visitor = active.stream().filter(ParkingSpot::isVisitor).count();
        long ev = active.stream().filter(ParkingSpot::isEvCharging).count();
        long unattachedVisitor = active.stream().filter(sp -> sp.isVisitor() && sp.getAttachedUnitId() == null).count();
        return new com.datagami.rentaxis.api.dto.ParkingSummaryDTO(
                total, assigned, Math.max(0, total - assigned - attached - unattachedVisitor), inactive, attached,
                handicap, visitor, ev);
    }

    /**
     * Client demo 2026-12-01: the parking counts per building of a property. A bay
     * attached to a unit counts in that unit's building; an unattached bay counts in
     * each tower it is scoped to, or in the "all towers" row (null building) when it
     * is not scoped. Available = active, unattached, not a visitor bay and not held
     * today by an approved booking ({@code heldToday}).
     */
    @Transactional(readOnly = true)
    public List<com.datagami.rentaxis.api.dto.ParkingBuildingSummaryDTO> parkingBuildingSummary(
            UUID tenantId, UUID propertyId, java.util.function.Function<List<UUID>, Set<UUID>> heldToday) {
        List<ParkingSpot> active = spotRepository.findByTenantIdAndPropertyIdAndActiveTrue(tenantId, propertyId);
        List<UUID> ids = active.stream().map(ParkingSpot::getId).toList();
        Set<UUID> held = ids.isEmpty() ? Set.of() : heldToday.apply(ids);
        Map<UUID, List<UUID>> scopes = ids.isEmpty() ? Map.of()
                : spotScopeRepository.findByParkingSpotIdIn(ids).stream()
                .collect(Collectors.groupingBy(ParkingSpotBuildingScope::getParkingSpotId,
                        Collectors.mapping(ParkingSpotBuildingScope::getBuildingId, Collectors.toList())));
        Map<UUID, UUID> unitBuilding = new java.util.HashMap<>();
        Set<UUID> unitIds = active.stream().map(ParkingSpot::getAttachedUnitId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (!unitIds.isEmpty()) {
            for (Unit u : unitRepository.findWithBuildingByTenantIdAndIdIn(tenantId, unitIds)) {
                unitBuilding.put(u.getId(), u.getBuilding() == null ? null : u.getBuilding().getId());
            }
        }
        // Every building of the property gets a row, in name order, then "all towers".
        Map<UUID, long[]> counts = new java.util.LinkedHashMap<>();
        Map<UUID, String> names = new java.util.LinkedHashMap<>();
        buildingRepository.findByPropertyId(propertyId).stream()
                .filter(b -> Objects.equals(b.getTenantId(), tenantId))
                .sorted(java.util.Comparator.comparing(b -> b.getNameEn() == null ? "" : b.getNameEn(),
                        String.CASE_INSENSITIVE_ORDER))
                .forEach(b -> {
                    counts.put(b.getId(), new long[6]);
                    names.put(b.getId(), b.getNameEn());
                });
        long[] shared = new long[6];
        for (ParkingSpot sp : active) {
            List<long[]> rows = new ArrayList<>();
            if (sp.getAttachedUnitId() != null) {
                UUID b = unitBuilding.get(sp.getAttachedUnitId());
                rows.add(b != null && counts.containsKey(b) ? counts.get(b) : shared);
            } else {
                List<UUID> towers = scopes.getOrDefault(sp.getId(), List.of());
                for (UUID b : towers) if (counts.containsKey(b)) rows.add(counts.get(b));
                if (rows.isEmpty()) rows.add(shared);
            }
            for (long[] c : rows) {
                c[0]++;
                if (sp.getAttachedUnitId() != null) c[1]++;
                else if (!sp.isVisitor() && !held.contains(sp.getId())) c[2]++;
                if (sp.isHandicap()) c[3]++;
                if (sp.isVisitor()) c[4]++;
                if (sp.isEvCharging()) c[5]++;
            }
        }
        List<com.datagami.rentaxis.api.dto.ParkingBuildingSummaryDTO> out = new ArrayList<>();
        counts.forEach((id, c) -> out.add(new com.datagami.rentaxis.api.dto.ParkingBuildingSummaryDTO(
                id, names.get(id), c[0], c[1], c[2], c[3], c[4], c[5])));
        if (shared[0] > 0) {
            out.add(new com.datagami.rentaxis.api.dto.ParkingBuildingSummaryDTO(
                    null, null, shared[0], shared[1], shared[2], shared[3], shared[4], shared[5]));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public ParkingSpot getParkingSpot(UUID tenantId, UUID id) {
        return findParkingSpot(tenantId, id).orElseThrow(() -> new NotFoundException("Parking spot not found"));
    }

    /** {@link #getParkingSpot} without the refusal (see {@link #findAmenity}). */
    @Transactional(readOnly = true)
    public java.util.Optional<ParkingSpot> findParkingSpot(UUID tenantId, UUID id) {
        return spotRepository.findById(id).filter(sp -> Objects.equals(sp.getTenantId(), tenantId));
    }

    public ParkingSpot createParkingSpot(UUID tenantId, ParkingSpotCreateRequest req) {
        if (req.propertyId() == null) {
            throw new BusinessRuleViolationException("propertyId is required");
        }
        requirePropertyInTenant(tenantId, req.propertyId());
        String spotNumber = requireSpotNumber(req.spotNumber());
        requireSpotNumberFree(tenantId, req.propertyId(), spotNumber);

        if (req.incomeAccountId() != null) requireIncomeAccount(req.propertyId(), req.incomeAccountId());
        ParkingSpot newSpot = newSpot(tenantId, req.propertyId(), spotNumber, req.level(), req.covered());
        applyTypes(newSpot, req.handicap(), req.visitor(), req.evCharging());
        newSpot.setIncomeAccountId(req.incomeAccountId());
        ParkingSpot saved = saveSpot(newSpot, spotNumber);

        // Freshly created — no existing scope rows to replace, so insert directly
        // instead of routing through the delete+flush+insert replace path.
        List<UUID> requested = validateBuildings(req.propertyId(),
                req.buildingIds() == null ? List.of() : req.buildingIds());
        insertSpotScopeRows(tenantId, saved.getId(), requested);
        // Attached from the start (changeset 175): same rules as the attach endpoint,
        // in this transaction, so a refused unit creates no bay.
        if (req.attachedUnitId() != null) {
            spotScopeRepository.flush();
            return setParkingSpotAttachment(tenantId, saved.getId(), req.attachedUnitId());
        }
        return saved;
    }

    public List<ParkingSpot> bulkCreateParkingSpots(UUID tenantId, ParkingSpotBulkCreateRequest req) {
        if (req.propertyId() == null) {
            throw new BusinessRuleViolationException("propertyId is required");
        }
        requirePropertyInTenant(tenantId, req.propertyId());
        if (req.spotNumbers() == null || req.spotNumbers().isEmpty()) {
            throw new BusinessRuleViolationException("spotNumbers must not be empty");
        }
        if (req.spotNumbers().size() > MAX_BULK_SPOT_NUMBERS) {
            throw new BusinessRuleViolationException(
                    "Too many spots in one request (max " + MAX_BULK_SPOT_NUMBERS + ")");
        }
        // Dedupe while preserving order; validate every number before creating any.
        Set<String> numbers = new LinkedHashSet<>();
        for (String raw : req.spotNumbers()) {
            numbers.add(requireSpotNumber(raw));
        }
        for (String number : numbers) {
            requireSpotNumberFree(tenantId, req.propertyId(), number);
        }
        // propertyId and buildingIds are identical for every spot in this batch —
        // validate the requested scope once (loop-invariant) instead of
        // re-querying buildingRepository on every iteration.
        List<UUID> requestedBuildingIds = validateBuildings(req.propertyId(),
                req.buildingIds() == null ? List.of() : req.buildingIds());
        List<ParkingSpot> created = new ArrayList<>();
        for (String number : numbers) {
            ParkingSpot fresh = newSpot(tenantId, req.propertyId(), number, req.level(), req.covered());
            applyTypes(fresh, req.handicap(), req.visitor(), req.evCharging());
            ParkingSpot saved = saveSpot(fresh, number);
            insertSpotScopeRows(tenantId, saved.getId(), requestedBuildingIds);
            if (req.attachedUnitId() != null) {
                spotScopeRepository.flush();
                saved = setParkingSpotAttachment(tenantId, saved.getId(), req.attachedUnitId());
            }
            created.add(saved);
        }
        return created;
    }

    public ParkingSpot updateParkingSpot(UUID tenantId, UUID id, ParkingSpotUpdateRequest req) {
        boolean reattach = Boolean.TRUE.equals(req.setAttachment());
        // Under the bay's row lock: the tower check below reads the attachment, and an
        // attach committing in between would otherwise leave a unit outside the towers.
        ParkingSpot spot = lockParkingSpot(tenantId, id);
        if (reattach && spot.getAttachedUnitId() != null
                && !spot.getAttachedUnitId().equals(req.attachedUnitId())) {
            // Detach first, in this transaction: the tower check below then judges the
            // new towers against the NEW unit (attached at the end), not the old one.
            spot = setParkingSpotAttachment(tenantId, id, null);
        }
        if (req.spotNumber() != null) {
            String spotNumber = requireSpotNumber(req.spotNumber());
            if (!spotNumber.equals(spot.getSpotNumber())) {
                // Number actually changed — the unchanged-number case is already
                // short-circuited by the equals check above, so a genuine self-match
                // against this row's own (not-yet-persisted) new number can't occur.
                // The AndIdNot variant here is defense-in-depth, not the mechanism
                // that avoids a false positive.
                requireSpotNumberFreeForUpdate(tenantId, spot.getPropertyId(), spotNumber, id);
                spot.setSpotNumber(spotNumber);
            }
        }
        if (req.level() != null) spot.setLevel(req.level());
        if (req.covered() != null) spot.setCovered(req.covered());
        if (Boolean.FALSE.equals(req.active()) && spot.isActive()) requireNotRentedOnAContract(tenantId, spot);
        if (req.active() != null) spot.setActive(req.active());
        if (req.handicap() != null) spot.setHandicap(req.handicap());
        if (req.evCharging() != null) spot.setEvCharging(req.evCharging());
        if (req.visitor() != null) {
            if (req.visitor() && !spot.isVisitor()) {
                requireNotAttachedForVisitor(spot);
                requireNoOpenBookingsForVisitor(tenantId, spot);
            }
            spot.setVisitor(req.visitor());
        }
        if (req.feeType() != null) {
            BookingFeeService.validate(req.feeType(), req.feeAmount(), true);
            spot.setFeeType(req.feeType());
            spot.setFeeAmount("FREE".equals(req.feeType()) ? java.math.BigDecimal.ZERO : req.feeAmount());
        }
        if (req.incomeAccountId() != null) {
            requireIncomeAccount(spot.getPropertyId(), req.incomeAccountId());
            spot.setIncomeAccountId(req.incomeAccountId());
        } else if (Boolean.TRUE.equals(req.clearIncomeAccount())) {
            spot.setIncomeAccountId(null);
        }
        if (req.buildingIds() != null && spot.getAttachedUnitId() != null && unitRepository != null) {
            // An attached bay keeps its unit inside its towers: re-scoping it away from
            // the unit is refused — detach it first.
            ParkingSpot attached = spot;
            unitRepository.findWithPlaceByTenantIdAndId(tenantId, attached.getAttachedUnitId()).ifPresent(unit -> {
                UUID unitBuildingId = unit.getBuilding() == null ? null : unit.getBuilding().getId();
                List<UUID> towers = req.buildingIds().stream().filter(Objects::nonNull).distinct().toList();
                if (!visible(towers, unitBuildingId)) {
                    throw new BusinessRuleViolationException(
                            "Parking bay " + attached.getSpotNumber() + " is attached to unit " + unit.getUnitNumber()
                                    + ", which is not in the chosen towers. Detach the bay first.",
                            "parking.attachUnitOutsideBay",
                            Map.of("unit", unit.getUnitNumber(), "spot", attached.getSpotNumber()));
                }
            });
        }
        ParkingSpot saved = spotRepository.save(spot);
        if (req.buildingIds() != null) {
            replaceSpotScopes(tenantId, saved, req.buildingIds());
        }
        if (reattach && req.attachedUnitId() != null) {
            spotScopeRepository.flush();
            saved = setParkingSpotAttachment(tenantId, id, req.attachedUnitId());
        }
        if (req.vehiclePlate() != null) {
            saved = setVehiclePlate(saved, req.vehiclePlate());
        }
        return saved;
    }

    /**
     * Changeset 211 (client meeting 2026-12-07): the vehicle using an attached bay, printed
     * on the unit's contract. Blank clears it; a bay attached to no unit carries none.
     */
    private ParkingSpot setVehiclePlate(ParkingSpot spot, String raw) {
        String plate = raw.strip();
        if (plate.isEmpty()) {
            spot.setVehiclePlate(null);
        } else {
            if (spot.getAttachedUnitId() == null) {
                throw new BusinessRuleViolationException(
                        "Parking bay " + spot.getSpotNumber() + " is not attached to a unit, so it has no vehicle"
                                + " plate. Attach it to a unit first.",
                        "parking.plateNeedsUnit", Map.of("spot", spot.getSpotNumber()));
            }
            spot.setVehiclePlate(plate);
        }
        return spotRepository.saveAndFlush(spot);
    }

    /**
     * Break-it style serialisation point for a bay: takes its row lock for the
     * caller's transaction (a booking create or approval, an attach or detach), so the
     * attachment and overlap checks that follow cannot interleave with another
     * writer of the same bay. The row is refreshed after the lock, so a copy this
     * persistence context loaded earlier cannot hand back a stale attachment.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public ParkingSpot lockParkingSpot(UUID tenantId, UUID id) {
        ParkingSpot spot = spotRepository.findByIdForUpdate(tenantId, id)
                .orElseThrow(() -> new NotFoundException("Parking spot not found"));
        if (entityManager != null) entityManager.refresh(spot);
        return spot;
    }

    /**
     * Attached parking (2026-10-17 ruling): allocates the bay to one unit of its
     * property — within the bay's towers when it is scoped to some — or, with a null
     * {@code unitId}, detaches it so it is bookable again. A bay with a PENDING or
     * APPROVED booking reaching today or later cannot be attached: that renter was
     * promised it. Attaching to the unit it already has is a no-op.
     */
    public ParkingSpot setParkingSpotAttachment(UUID tenantId, UUID spotId, UUID unitId) {
        ParkingSpot spot = lockParkingSpot(tenantId, spotId);
        if (unitId == null) {
            spot.setAttachedUnitId(null);
            // The plate was the attached unit's vehicle (changeset 211): it goes with the attachment.
            spot.setVehiclePlate(null);
            return spotRepository.saveAndFlush(spot);
        }
        if (unitId.equals(spot.getAttachedUnitId())) {
            return spot;
        }
        if (spot.isVisitor()) {
            // Changeset 198: a visitor bay is kept for guests — never a unit's parking.
            throw new BusinessRuleViolationException(
                    "Parking bay " + spot.getSpotNumber() + " is a visitor bay and cannot be attached to a unit."
                            + " Untick Visitor first.",
                    "parking.attachVisitor", Map.of("spot", spot.getSpotNumber()));
        }
        Unit unit = unitRepository.findWithPlaceByTenantIdAndId(tenantId, unitId)
                .orElseThrow(() -> new NotFoundException("Unit not found"));
        requireUnitInBayPlace(spot, unit);
        LocalDate today = LocalDate.now(clock);
        if (bookingRepository.existsOpenSpotBookingReaching(tenantId, spot.getId(), today)) {
            throw new BusinessRuleViolationException(
                    "Parking bay " + spot.getSpotNumber() + " has an approved or pending booking for today or later."
                            + " Release or reject it, or wait for it to end, before attaching the bay to a unit.",
                    "parking.attachHasBookings", Map.of("spot", spot.getSpotNumber()));
        }
        spot.setAttachedUnitId(unit.getId());
        // Another unit's bay now: the previous unit's vehicle plate does not carry over.
        spot.setVehiclePlate(null);
        return spotRepository.saveAndFlush(spot);
    }

    /**
     * The Parking sheet's write (changeset 175): creates the bay, or updates the one
     * the property already has under that number in place — level, covered flag,
     * tower scope ({@code buildingId} null = all towers) and attachment, the row being
     * the truth for each. The attachment goes through
     * {@link #setParkingSpotAttachment}, so an import obeys the same rules as the edit
     * form. Joins the import's transaction.
     *
     * @return the bay, and whether this call created it (false: an existing one was updated).
     */
    public ImportedSpot importParkingSpot(UUID tenantId, UUID propertyId, String spotNumber, String level,
                                     boolean covered, UUID buildingId, UUID unitId) {
        return importParkingSpot(tenantId, propertyId, spotNumber, level, covered, buildingId, unitId,
                null, null, null);
    }

    /**
     * {@link #importParkingSpot} with the bay types (changeset 198); a null type leaves an
     * existing bay's value as it is (an older workbook without the column) and is false
     * on a new bay. Making a bay a visitor bay is refused while a booking holds it.
     */
    public ImportedSpot importParkingSpot(UUID tenantId, UUID propertyId, String spotNumber, String level,
                                     boolean covered, UUID buildingId, UUID unitId,
                                     Boolean handicap, Boolean visitor, Boolean evCharging) {
        requirePropertyInTenant(tenantId, propertyId);
        java.util.Optional<ParkingSpot> existing =
                spotRepository.findByTenantIdAndPropertyIdAndSpotNumber(tenantId, propertyId, spotNumber)
                        .map(found -> lockParkingSpot(tenantId, found.getId()));
        List<UUID> scope = buildingId == null ? List.of() : List.of(buildingId);
        ParkingSpot spot;
        if (existing.isPresent()) {
            spot = existing.get();
            if (Boolean.TRUE.equals(visitor) && !spot.isVisitor()) {
                // A row that makes the bay a visitor bay and names no unit detaches it first
                // (before the edits below: the detach re-reads the row under its lock).
                if (unitId == null && spot.getAttachedUnitId() != null) {
                    spot = setParkingSpotAttachment(tenantId, spot.getId(), null);
                }
                requireNotAttachedForVisitor(spot);
                requireNoOpenBookingsForVisitor(tenantId, spot);
            }
            spot.setLevel(level == null || level.isBlank() ? null : level);
            spot.setCovered(covered);
            if (handicap != null) spot.setHandicap(handicap);
            if (visitor != null) spot.setVisitor(visitor);
            if (evCharging != null) spot.setEvCharging(evCharging);
            spot = spotRepository.saveAndFlush(spot);
            replaceSpotScopes(tenantId, spot, scope);
        } else {
            ParkingSpot fresh = newSpot(tenantId, propertyId, spotNumber,
                    level == null || level.isBlank() ? null : level, covered);
            applyTypes(fresh, handicap, visitor, evCharging);
            spot = saveSpot(fresh, spotNumber);
            insertSpotScopeRows(tenantId, spot.getId(), validateBuildings(propertyId, scope));
            spotScopeRepository.flush();
        }
        if (unitId != null || spot.getAttachedUnitId() != null) {
            setParkingSpotAttachment(tenantId, spot.getId(), unitId);
        }
        return new ImportedSpot(spot.getId(), existing.isEmpty());
    }

    /** What {@link #importParkingSpot} did to one bay. */
    public record ImportedSpot(UUID id, boolean created) {
    }

    /** What {@link #importExistingParkingSpot} did to a bay the property already had. */
    public enum ExistingBayImport { KEPT, ALREADY_ATTACHED, ATTACHED }

    /**
     * Review of #528 (I1): the cut-over Parking sheet's rule for a bay the property
     * already has ({@link ExistingBayRules}). Its level, covered flag, types and towers
     * are kept and it is never detached; it is only attached to the row's unit when it
     * is free. Joins the import's transaction.
     *
     * @return empty when the property has no such bay (the caller creates it), else
     *         what was done to it
     * @throws BusinessRuleViolationException when the bay is attached to another unit,
     *         a visitor bay, inactive or held by a booking
     */
    public java.util.Optional<ExistingBayImport> importExistingParkingSpot(UUID tenantId, UUID propertyId,
                                                                          String spotNumber, UUID unitId) {
        requirePropertyInTenant(tenantId, propertyId);
        java.util.Optional<ParkingSpot> found =
                spotRepository.findByTenantIdAndPropertyIdAndSpotNumber(tenantId, propertyId, spotNumber)
                        .map(s -> lockParkingSpot(tenantId, s.getId()));
        if (found.isEmpty()) return java.util.Optional.empty();
        ParkingSpot spot = found.get();
        if (unitId == null) return java.util.Optional.of(ExistingBayImport.KEPT);
        if (unitId.equals(spot.getAttachedUnitId())) return java.util.Optional.of(ExistingBayImport.ALREADY_ATTACHED);
        String problem = ExistingBayRules.attachProblem(spot, spotNumber,
                () -> bookingRepository != null
                        && bookingRepository.existsOpenSpotBookingReaching(tenantId, spot.getId(), LocalDate.now(clock)));
        if (problem != null) {
            throw new BusinessRuleViolationException(problem, "parking.importExistingBay", Map.of("spot", spotNumber));
        }
        setParkingSpotAttachment(tenantId, spot.getId(), unitId);
        return java.util.Optional.of(ExistingBayImport.ATTACHED);
    }

    /** The unit is in the bay's property and, when the bay is scoped to towers, in one of them. */
    private void requireUnitInBayPlace(ParkingSpot spot, Unit unit) {
        boolean sameProperty = unit.getProperty() != null
                && Objects.equals(unit.getProperty().getId(), spot.getPropertyId());
        List<UUID> towers = parkingSpotBuildingIds(spot.getId());
        UUID unitBuildingId = unit.getBuilding() == null ? null : unit.getBuilding().getId();
        if (!sameProperty || !visible(towers, unitBuildingId)) {
            throw new BusinessRuleViolationException(
                    "Unit " + unit.getUnitNumber() + " is not in parking bay " + spot.getSpotNumber()
                            + "'s property or towers.",
                    "parking.attachUnitOutsideBay",
                    Map.of("unit", unit.getUnitNumber(), "spot", spot.getSpotNumber()));
        }
    }

    /** What an attached bay shows as its unit: the unit number and its building's name. */
    public record AttachedUnit(UUID id, String unitNumber, String buildingName) {
    }

    /** The units these bays are attached to, by unit id, in one tenant-scoped query. */
    @Transactional(readOnly = true)
    public Map<UUID, AttachedUnit> attachedUnits(UUID tenantId, java.util.Collection<ParkingSpot> spots) {
        Set<UUID> unitIds = spots.stream().map(ParkingSpot::getAttachedUnitId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        if (unitIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, AttachedUnit> byId = new java.util.HashMap<>();
        for (Unit u : unitRepository.findWithBuildingByTenantIdAndIdIn(tenantId, unitIds)) {
            byId.put(u.getId(), new AttachedUnit(u.getId(), u.getUnitNumber(),
                    u.getBuilding() == null ? null : u.getBuilding().getNameEn()));
        }
        return byId;
    }

    /** A renter's allocated parking: the active bays attached to any of these units. */
    @Transactional(readOnly = true)
    public List<ParkingSpot> allocatedParking(UUID tenantId, java.util.Collection<UUID> unitIds) {
        if (unitIds.isEmpty()) {
            return List.of();
        }
        return spotRepository.findActiveAttachedTo(tenantId, unitIds);
    }

    /**
     * Soft-deactivate: hides from renters, leaves existing requests untouched. Refused
     * while a contract rents the bay today or later (PR #533 review M3).
     */
    public void deactivateParkingSpot(UUID tenantId, UUID id) {
        ParkingSpot spot = getParkingSpot(tenantId, id);
        if (spot.isActive()) requireNotRentedOnAContract(tenantId, spot);
        spot.setActive(false);
        spotRepository.save(spot);
    }

    @Transactional(readOnly = true)
    public List<UUID> parkingSpotBuildingIds(UUID parkingSpotId) {
        return spotScopeRepository.findByParkingSpotId(parkingSpotId).stream()
                .map(ParkingSpotBuildingScope::getBuildingId)
                .toList();
    }

    // -------------------------------------------------- renter visibility

    public record VisibleFacilities(List<PropertyAmenity> amenities, List<ParkingSpot> parkingSpots) {
    }

    /**
     * Everything the given unit may see: amenities honour their optional building
     * scope, while active parking is available property-wide. Parking is a shared
     * inventory and the booking workflow prevents a held space being requested.
     * Bays attached to a unit are not bookable and are left out — their unit's
     * renter sees them as allocated parking instead ({@link #allocatedParking}).
     * Client-visible lists use the createdAt-ordered finders.
     */
    @Transactional(readOnly = true)
    public VisibleFacilities visibleFacilities(UUID tenantId, Unit unit) {
        UUID propertyId = unit.getProperty().getId();
        UUID unitBuildingId = unit.getBuilding() == null ? null : unit.getBuilding().getId();

        List<PropertyAmenity> amenities =
                amenityRepository.findByTenantIdAndPropertyIdAndActiveTrueOrderByCreatedAtAsc(tenantId, propertyId);
        Map<UUID, List<UUID>> amenityScopes = amenities.isEmpty() ? Map.of()
                : amenityScopeRepository.findByAmenityIdIn(
                        amenities.stream().map(PropertyAmenity::getId).toList())
                .stream()
                .collect(Collectors.groupingBy(AmenityBuildingScope::getAmenityId,
                        Collectors.mapping(AmenityBuildingScope::getBuildingId, Collectors.toList())));
        List<PropertyAmenity> visibleAmenities = amenities.stream()
                .filter(a -> visible(amenityScopes.getOrDefault(a.getId(), List.of()), unitBuildingId))
                .toList();

        // Changeset 198: visitor bays are kept for guests and are never offered to tenants.
        List<ParkingSpot> spots = spotRepository
                .findByTenantIdAndPropertyIdAndActiveTrueAndAttachedUnitIdIsNullOrderByCreatedAtAsc(tenantId, propertyId)
                .stream().filter(sp -> !sp.isVisitor()).toList();
        return new VisibleFacilities(visibleAmenities, spots);
    }

    /** Single-resource visibility check for the booking path. Includes the property match. */
    @Transactional(readOnly = true)
    public boolean amenityVisibleToUnit(PropertyAmenity amenity, Unit unit) {
        if (!Objects.equals(amenity.getPropertyId(), unit.getProperty().getId())) {
            return false;
        }
        UUID unitBuildingId = unit.getBuilding() == null ? null : unit.getBuilding().getId();
        return visible(amenityBuildingIds(amenity.getId()), unitBuildingId);
    }

    /** Parking is visible and requestable to every active renter of the same property, except visitor bays. */
    @Transactional(readOnly = true)
    public boolean parkingSpotVisibleToUnit(ParkingSpot spot, Unit unit) {
        return !spot.isVisitor() && Objects.equals(spot.getPropertyId(), unit.getProperty().getId());
    }

    private static boolean visible(List<UUID> scopeBuildingIds, UUID unitBuildingId) {
        if (scopeBuildingIds.isEmpty()) {
            return true; // no scope rows = all towers
        }
        return unitBuildingId != null && scopeBuildingIds.contains(unitBuildingId);
    }

    // -------------------------------------------------------------- helpers

    private void requirePropertyInTenant(UUID tenantId, UUID propertyId) {
        // Explicit tenant-scoped existence check, not the Hibernate filter's job —
        // same reasoning as GatePassController.setGuardProperties.
        if (!propertyRepository.existsByIdAndTenantId(propertyId, tenantId)) {
            throw new NotFoundException("Property not found");
        }
    }

    private static String requireSpotNumber(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessRuleViolationException("spotNumber is required");
        }
        return raw.trim();
    }

    private void requireSpotNumberFree(UUID tenantId, UUID propertyId, String spotNumber) {
        // Friendly 400 ahead of uq_parking_spot_number; the DB constraint is the backstop.
        if (spotRepository.existsByTenantIdAndPropertyIdAndSpotNumber(tenantId, propertyId, spotNumber)) {
            throw new BusinessRuleViolationException("Spot number already exists: " + spotNumber);
        }
    }

    private void requireSpotNumberFreeForUpdate(UUID tenantId, UUID propertyId, String spotNumber, UUID excludingId) {
        // Self-excluding variant for the edit path. Callers only reach this after
        // a genuine number change (the unchanged-number case is short-circuited
        // before this is called), so a self-match can't actually happen here —
        // excluding the row's own id is defense-in-depth, not what prevents a
        // false positive.
        if (spotRepository.existsByTenantIdAndPropertyIdAndSpotNumberAndIdNot(
                tenantId, propertyId, spotNumber, excludingId)) {
            throw new BusinessRuleViolationException("Spot number already exists: " + spotNumber);
        }
    }

    /**
     * Saves a newly created spot and translates a uq_parking_spot_number race
     * into a friendly 400. The existsBy pre-check above is a happy-path
     * message-quality guard, but it's TOCTOU against the DB-level unique
     * constraint (migration 69) — a concurrent request can still slip in
     * between the check and this save. saveAndFlush (not save) so the INSERT
     * actually executes inside this try — GenerationType.UUID assigns the id
     * in memory, so Hibernate is otherwise free to defer the INSERT to a later
     * auto-flush or commit, past this catch (same reasoning as
     * UserService#createUser's saveAndFlush).
     */
    private ParkingSpot saveSpot(ParkingSpot spot, String spotNumber) {
        try {
            return spotRepository.saveAndFlush(spot);
        } catch (DataIntegrityViolationException e) {
            throw translateConstraintViolation(e, UQ_PARKING_SPOT_NUMBER,
                    "Spot number already exists: " + spotNumber);
        }
    }

    private static ParkingSpot newSpot(UUID tenantId, UUID propertyId, String spotNumber,
                                       String level, Boolean covered) {
        ParkingSpot spot = new ParkingSpot();
        spot.setTenantId(tenantId);
        spot.setPropertyId(propertyId);
        spot.setSpotNumber(spotNumber);
        spot.setLevel(level);
        // Boolean-unboxing landmine: covered is a boxed Boolean and may be null
        // (client omitted the field). Null-check before touching the primitive
        // entity field instead of relying on ternary auto-unboxing.
        spot.setCovered(covered == null || covered);
        spot.setActive(true);
        return spot;
    }

    /** Changeset 198: the bay types of a new bay; null = false. */
    private static void applyTypes(ParkingSpot spot, Boolean handicap, Boolean visitor, Boolean evCharging) {
        spot.setHandicap(Boolean.TRUE.equals(handicap));
        spot.setVisitor(Boolean.TRUE.equals(visitor));
        spot.setEvCharging(Boolean.TRUE.equals(evCharging));
    }

    /** Changeset 198: an attached bay is a unit's parking, so it cannot also be a visitor bay. */
    private static void requireNotAttachedForVisitor(ParkingSpot spot) {
        if (spot.getAttachedUnitId() != null) {
            throw new BusinessRuleViolationException(
                    "Parking bay " + spot.getSpotNumber() + " is attached to a unit, so it cannot be a visitor bay."
                            + " Detach it first.",
                    "parking.visitorAttached", Map.of("spot", spot.getSpotNumber()));
        }
    }

    /**
     * Changeset 198: a visitor bay is not bookable by tenants, so a bay a tenant was
     * promised (a PENDING or APPROVED booking reaching today or later) cannot become one
     * — the same rule as attaching it to a unit.
     */
    /** A bay a contract rents as additional parking stays active until that contract lets it go. */
    private void requireNotRentedOnAContract(UUID tenantId, ParkingSpot spot) {
        if (bookingRepository == null) return;
        List<Object[]> holds = bookingRepository.findContractHoldsReaching(tenantId, spot.getId(), LocalDate.now(clock));
        if (holds.isEmpty()) return;
        Object[] hold = holds.get(0);
        String to = hold[0] == null ? "—"
                : java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy").format((LocalDate) hold[0]);
        String contract = hold[1] == null ? "—" : String.valueOf(hold[1]);
        throw new BusinessRuleViolationException("Bay " + spot.getSpotNumber() + " is rented on contract " + contract
                + " until " + to + ", so it cannot be deactivated. End or change that contract's additional parking first.",
                "parking.contractBayHeld", Map.of("bay", spot.getSpotNumber(), "contract", contract, "to", to));
    }

    private void requireNoOpenBookingsForVisitor(UUID tenantId, ParkingSpot spot) {
        if (bookingRepository != null
                && bookingRepository.existsOpenSpotBookingReaching(tenantId, spot.getId(), LocalDate.now(clock))) {
            throw new BusinessRuleViolationException(
                    "Parking bay " + spot.getSpotNumber() + " has an approved or pending booking for today or later."
                            + " Release or reject it, or wait for it to end, before making it a visitor bay.",
                    "parking.visitorHasBookings", Map.of("spot", spot.getSpotNumber()));
        }
    }

    /** Delete+flush+insert: only for the edit path, where scope rows may already exist. */
    private void replaceAmenityScopes(UUID tenantId, PropertyAmenity amenity, List<UUID> buildingIds) {
        List<UUID> requested = validateBuildings(amenity.getPropertyId(), buildingIds);
        amenityScopeRepository.deleteByTenantIdAndAmenityId(tenantId, amenity.getId());
        // uq_amenity_building is checked per-statement: flush so a re-inserted
        // building does not collide with its own pending delete (same reasoning
        // as GatePassController.setGuardProperties).
        amenityScopeRepository.flush();
        insertAmenityScopeRows(tenantId, amenity.getId(), requested);
        try {
            amenityScopeRepository.flush();
        } catch (DataIntegrityViolationException e) {
            throw translateConstraintViolation(e, UQ_AMENITY_BUILDING,
                    "Duplicate building scope for amenity " + amenity.getId());
        }
    }

    /** Delete+flush+insert: only for the edit path, where scope rows may already exist. */
    private void replaceSpotScopes(UUID tenantId, ParkingSpot spot, List<UUID> buildingIds) {
        List<UUID> requested = validateBuildings(spot.getPropertyId(), buildingIds);
        spotScopeRepository.deleteByTenantIdAndParkingSpotId(tenantId, spot.getId());
        spotScopeRepository.flush();
        insertSpotScopeRows(tenantId, spot.getId(), requested);
        try {
            spotScopeRepository.flush();
        } catch (DataIntegrityViolationException e) {
            throw translateConstraintViolation(e, UQ_PARKING_SPOT_BUILDING,
                    "Duplicate building scope for parking spot " + spot.getId());
        }
    }

    /**
     * Insert-only: for the create paths, where the resource is brand new and has
     * no existing scope rows to replace, so there's nothing to delete and no
     * pending-delete collision to flush around.
     */
    private void insertAmenityScopeRows(UUID tenantId, UUID amenityId, List<UUID> buildingIds) {
        for (UUID buildingId : buildingIds) {
            AmenityBuildingScope scope = new AmenityBuildingScope();
            scope.setTenantId(tenantId);
            scope.setAmenityId(amenityId);
            scope.setBuildingId(buildingId);
            amenityScopeRepository.save(scope);
        }
    }

    /**
     * Insert-only: for the create paths, where the resource is brand new and has
     * no existing scope rows to replace, so there's nothing to delete and no
     * pending-delete collision to flush around.
     */
    private void insertSpotScopeRows(UUID tenantId, UUID parkingSpotId, List<UUID> buildingIds) {
        for (UUID buildingId : buildingIds) {
            ParkingSpotBuildingScope scope = new ParkingSpotBuildingScope();
            scope.setTenantId(tenantId);
            scope.setParkingSpotId(parkingSpotId);
            scope.setBuildingId(buildingId);
            spotScopeRepository.save(scope);
        }
    }

    private List<UUID> validateBuildings(UUID propertyId, List<UUID> buildingIds) {
        List<UUID> requested = buildingIds.stream().filter(Objects::nonNull).distinct().toList();
        if (requested.isEmpty()) {
            return requested;
        }
        Set<UUID> propertyBuildings = buildingRepository.findByPropertyId(propertyId).stream()
                .map(Building::getId)
                .collect(Collectors.toSet());
        for (UUID buildingId : requested) {
            if (!propertyBuildings.contains(buildingId)) {
                throw new BusinessRuleViolationException("Building is not in this property: " + buildingId);
            }
        }
        return requested;
    }

    /**
     * Translates a unique-constraint race into a friendly 400. Follows the
     * catch-and-translate pattern in PropertyService#createProperty: the
     * happy-path existsBy/validate checks above are message-quality guards, but
     * they're TOCTOU against the DB-level unique constraints from migration 69
     * — a concurrent request can still slip through between the check and the
     * save this wraps. An unrecognized constraint name means this violation
     * wasn't the one being guarded against, so the original exception is
     * rethrown rather than mislabeled.
     */
    private static RuntimeException translateConstraintViolation(
            DataIntegrityViolationException e, String constraintName, String message) {
        Throwable cause = e.getMostSpecificCause();
        String causeMessage = cause != null ? cause.getMessage() : null;
        if (causeMessage != null && causeMessage.contains(constraintName)) {
            return new BusinessRuleViolationException(message);
        }
        return e;
    }
}
