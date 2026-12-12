package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.api.exception.SlotConflictException;
import com.datagami.rentaxis.core.service.FacilityService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.BookingRequest;
import com.datagami.rentaxis.domain.entity.ChargeType;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.BookingRequestStatus;
import com.datagami.rentaxis.domain.entity.enums.BookingResourceType;
import com.datagami.rentaxis.domain.repository.BookingRequestRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Additional parking on a contract (client answers #4, #6, #8, 11 Dec 2026).
 *
 * <p>A bay attached to the unit ({@code ParkingSpot.attachedUnitId}, #423) comes free
 * with the unit and prints on the DLD contract. A bay rented on top of that is an
 * {@code ADDITIONAL_PARKING_FEE} line naming the bay ({@code lease_lines.parking_spot_id}):
 * the line's period is the bay's period, its amount the fee for it, and it posts,
 * recognises and is collected like any other periodic fee.</p>
 *
 * <p>The bay is reserved for the period by an APPROVED booking that belongs to the
 * contract ({@code booking_requests.lease_id}), the #423 date-range booking. Reusing it
 * means one exclusion constraint ({@code ex_booking_spot_no_overlap}) refuses a second
 * contract or a renter booking over the same dates, and every place that already asks
 * "is this bay held?" (the bay list, the renter portal, attaching a bay to a unit) sees
 * the contract's reservation without change. The lines are the source of truth: every
 * write of a contract's lines rewrites its reservations from them ({@link #sync}).</p>
 *
 * <p>Locking: each bay's row lock ({@link FacilityService#lockParkingSpot}) is taken,
 * in id order, before its overlap check and insert — the same lock booking approval
 * and attachment take — so two contracts, or a contract and an approval, cannot both
 * see the bay free.</p>
 */
@Service
public class ContractParkingService {

    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    /** Stands for "no contract" in the overlap query, which compares lease ids with {@code <>}. */
    private static final UUID NO_LEASE = new UUID(0L, 0L);

    private final BookingRequestRepository bookings;
    private final LeaseLineRepository lines;
    private final ParkingSpotRepository spots;
    private final FacilityService facilities;
    private final LeaseEffectiveTerms effectiveTerms;

    public ContractParkingService(BookingRequestRepository bookings, LeaseLineRepository lines,
                                  ParkingSpotRepository spots, FacilityService facilities,
                                  LeaseEffectiveTerms effectiveTerms) {
        this.bookings = bookings;
        this.lines = lines;
        this.spots = spots;
        this.facilities = facilities;
        this.effectiveTerms = effectiveTerms;
    }

    /** True when the charge type is the one a bay may be named on. */
    public static boolean isAdditionalParking(ChargeType type) {
        return type != null && type.getRole() == AccountRole.ADDITIONAL_PARKING_INCOME;
    }

    /**
     * The bay a line input names: the line must be an additional-parking line, and the
     * bay this organisation's (an unknown or other organisation's bay is "not found").
     * Whether the contract may rent it — its property, active, not a visitor bay, not
     * attached to a unit, dates within the term — is {@link #sync}'s, under the bay's
     * lock, which waives it for a bay the contract already holds (PR #533 review M3).
     */
    @Transactional
    public ParkingSpot bayFor(Lease lease, ChargeType type, UUID spotId, int seqNo) {
        if (!isAdditionalParking(type)) {
            throw new BusinessRuleViolationException("Line " + seqNo + " (" + (type == null ? "?" : type.getCode())
                    + "): only an additional parking line can name a parking bay.",
                    "parking.contractLineType", Map.of("line", seqNo));
        }
        UUID tenantId = lease.getTenantId();
        return spots.findById(spotId)
                .filter(s -> Objects.equals(s.getTenantId(), tenantId))
                .orElseThrow(() -> new NotFoundException("Parking spot not found"));
    }

    /**
     * Whether a contract may rent the bay: in the contract's property, active, not a
     * visitor bay, and not attached to a unit (an attached bay is free with its unit).
     */
    private static void requireRentable(Lease lease, ParkingSpot spot) {
        Unit unit = lease.getUnit();
        if (unit == null || unit.getProperty() == null
                || !Objects.equals(spot.getPropertyId(), unit.getProperty().getId())) {
            throw new BusinessRuleViolationException("Bay " + spot.getSpotNumber()
                    + " is in another property; pick a bay in the contract's property.",
                    "parking.contractOtherProperty", Map.of("bay", spot.getSpotNumber()));
        }
        if (!spot.isActive() || spot.isVisitor()) {
            throw new BusinessRuleViolationException("Bay " + spot.getSpotNumber()
                    + " is inactive or kept for visitors and cannot be rented.",
                    "parking.contractBayUnavailable", Map.of("bay", spot.getSpotNumber()));
        }
        if (spot.getAttachedUnitId() != null) {
            throw new BusinessRuleViolationException("Bay " + spot.getSpotNumber()
                    + " is attached to a unit, so it is free with that unit; pick a bay that is not attached.",
                    "parking.contractBayAttached", Map.of("bay", spot.getSpotNumber()));
        }
    }

    /**
     * Rewrites the contract's bay reservations from its lines: the old ones are
     * removed, and each additional-parking line with a bay reserves it for the line's
     * period. A line a credit addendum took to zero holds its bay only up to the day
     * before that addendum's effective date (PR #533 review M2). Refused when a bay
     * may not be rented ({@link #requireRentable}), when a period falls outside the
     * contract's term, when one bay is named twice over overlapping dates, or when
     * another booking (another contract's or a renter's) holds the bay for any of
     * those dates. PR #533 review M3: a bay the contract already holds for the same
     * start and the same or fewer days is not checked for rentable or term again, so
     * a bay deactivated since, or a term changed since, does not block every later
     * amendment.
     */
    @Transactional
    public void sync(Lease lease) {
        UUID tenantId = lease.getTenantId();
        List<BookingRequest> held = bookings.findContractParking(tenantId, lease.getId());
        bookings.deleteContractParking(tenantId, lease.getId());
        List<LeaseLine> bayLines = new ArrayList<>();
        for (LeaseLine l : lines.findByLease_IdOrderBySeqNoAsc(lease.getId())) {
            if (l.getParkingSpot() != null) bayLines.add(l);
        }
        if (bayLines.isEmpty()) return;
        // Lock order: by bay id, so two contracts naming the same bays cannot deadlock.
        bayLines.sort(Comparator.comparing((LeaseLine l) -> l.getParkingSpot().getId())
                .thenComparing(LeaseLine::getPeriodStart, Comparator.nullsFirst(Comparator.naturalOrder())));
        Map<UUID, LocalDate> removed = effectiveTerms.removedFrom(lease);
        UUID previousBay = null;
        LocalDate previousTo = null;
        for (LeaseLine l : bayLines) {
            ParkingSpot spot = facilities.lockParkingSpot(tenantId, l.getParkingSpot().getId());
            LocalDate from = l.getPeriodStart();
            LocalDate to = l.getPeriodEnd();
            LocalDate stop = removed.get(l.getId());
            if (stop != null && to != null && stop.isBefore(to.plusDays(1))) {
                to = stop.minusDays(1);
                if (from != null && to.isBefore(from)) continue;   // removed before the bay's period began
            }
            if (!holds(held, spot.getId(), from, to)) {
                requireRentable(lease, spot);
                requireWithinTerm(lease, spot, from, to);
            }
            if (previousBay != null && previousBay.equals(spot.getId()) && !previousTo.isBefore(from)) {
                throw new BusinessRuleViolationException("Bay " + spot.getSpotNumber()
                        + " is named twice on this contract for overlapping dates.",
                        "parking.contractBayTwice", Map.of("bay", spot.getSpotNumber()));
            }
            List<BookingRequest> clash = bookings.findApprovedSpotOverlaps(tenantId, List.of(spot.getId()), from, to,
                    lease.getId());
            if (!clash.isEmpty()) throw booked(spot, clash.get(0));
            previousBay = spot.getId();
            previousTo = to;
            BookingRequest b = new BookingRequest();
            b.setTenantId(tenantId);
            b.setPropertyId(spot.getPropertyId());
            b.setResourceType(BookingResourceType.PARKING_SPOT);
            b.setParkingSpotId(spot.getId());
            b.setUnitId(lease.getUnit().getId());
            b.setLeaseId(lease.getId());
            b.setPreferredDate(from);
            b.setPreferredEndDate(to);
            b.setStatus(BookingRequestStatus.APPROVED);
            b.setDecidedAt(Instant.now());
            b.setAdminNote("Additional parking on a contract");
            try {
                bookings.saveAndFlush(b);
            } catch (DataIntegrityViolationException e) {
                // The bay lock makes this a backstop: a writer that skipped the lock.
                throw new SlotConflictException("Bay " + spot.getSpotNumber() + " is already booked for those dates",
                        null, "parking.contractBayBooked");
            }
        }
    }

    /** Whether one of {@code held} reserved the bay from {@code from} through at least {@code to}. */
    private static boolean holds(List<BookingRequest> held, UUID spotId, LocalDate from, LocalDate to) {
        if (from == null || to == null) return false;
        return held.stream().anyMatch(b -> spotId.equals(b.getParkingSpotId()) && from.equals(b.getPreferredDate())
                && b.getPreferredEndDate() != null && !to.isAfter(b.getPreferredEndDate()));
    }

    /**
     * The contract ended on {@code lastDay} (termination, transfer): its reservations
     * stop then, so the bay is free for the next tenant. One starting after it goes.
     */
    @Transactional
    public void endOn(Lease lease, LocalDate lastDay) {
        if (lastDay == null) return;
        for (BookingRequest b : bookings.findContractParking(lease.getTenantId(), lease.getId())) {
            if (b.getPreferredDate() != null && b.getPreferredDate().isAfter(lastDay)) {
                bookings.delete(b);
            } else if (b.getPreferredEndDate() == null || b.getPreferredEndDate().isAfter(lastDay)) {
                b.setPreferredEndDate(lastDay);
                bookings.save(b);
            }
        }
        bookings.flush();
    }

    /**
     * The bays of a property a contract may rent for {@code [from, to]}: active, not
     * for visitors, not attached to a unit, and with no APPROVED booking over any of
     * those dates other than {@code leaseId}'s own. Ordered as the bay list is (oldest
     * first). The caller has checked the property is the caller's to see.
     */
    @Transactional(readOnly = true)
    public List<ParkingSpot> availableBays(UUID propertyId, LocalDate from, LocalDate to, UUID leaseId) {
        if (from == null || to == null || to.isBefore(from)) {
            throw new BusinessRuleViolationException("Give the bay's start and end dates, the end on or after the start.",
                    "parking.contractDates", Map.of());
        }
        UUID tenantId = TenantContextHolder.getTenantId();
        List<ParkingSpot> candidates = spots
                .findByTenantIdAndPropertyIdAndActiveTrueAndAttachedUnitIdIsNullOrderByCreatedAtAsc(tenantId, propertyId)
                .stream().filter(s -> !s.isVisitor()).toList();
        if (candidates.isEmpty()) return List.of();
        java.util.Set<UUID> taken = new java.util.HashSet<>();
        for (BookingRequest b : bookings.findApprovedSpotOverlaps(tenantId,
                candidates.stream().map(ParkingSpot::getId).toList(), from, to,
                leaseId == null ? NO_LEASE : leaseId)) {
            taken.add(b.getParkingSpotId());
        }
        return candidates.stream().filter(s -> !taken.contains(s.getId())).toList();
    }

    private static void requireWithinTerm(Lease lease, ParkingSpot spot, LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from)
                || (lease.getStartDate() != null && from.isBefore(lease.getStartDate()))
                || (lease.getEndDate() != null && to.isAfter(lease.getEndDate()))) {
            throw new BusinessRuleViolationException("Bay " + spot.getSpotNumber()
                    + ": its dates must fall within the contract's term"
                    + (lease.getStartDate() == null || lease.getEndDate() == null ? "."
                    : " (" + DMY.format(lease.getStartDate()) + " – " + DMY.format(lease.getEndDate()) + ")."),
                    "parking.contractOutsideTerm", Map.of("bay", spot.getSpotNumber()));
        }
    }

    private static BusinessRuleViolationException booked(ParkingSpot spot, BookingRequest clash) {
        String from = clash.getPreferredDate() == null ? "—" : DMY.format(clash.getPreferredDate());
        String to = clash.getPreferredEndDate() == null ? "open-ended" : DMY.format(clash.getPreferredEndDate());
        return new BusinessRuleViolationException("Bay " + spot.getSpotNumber() + " is already booked from " + from
                + " to " + to + "; pick another bay or other dates.",
                "parking.contractBayBooked", Map.of("bay", spot.getSpotNumber(), "from", from, "to", to));
    }
}
