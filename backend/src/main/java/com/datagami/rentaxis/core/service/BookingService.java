package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.BookingCreateRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.api.exception.SlotConflictException;
import com.datagami.rentaxis.core.event.BookingDecidedEvent;
import com.datagami.rentaxis.core.event.BookingRequestedEvent;
import com.datagami.rentaxis.domain.entity.BookingRequest;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.PropertyAmenity;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.BookingRequestStatus;
import com.datagami.rentaxis.domain.entity.enums.BookingResourceType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.BookingRequestRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Booking request lifecycle. No role logic — RBAC and the renter's
 * active-lease ownership check live in {@code BookingController}, same split
 * as the gate-pass module. The {@code unit} passed to {@link #create} must
 * already be verified as leased by the caller. Cross-tenant and
 * not-visible-to-caller lookups throw {@link NotFoundException} (404, never
 * 403) so ids cannot be probed. The partial unique indexes
 * uq_booking_pending_renter_* (migration 69) and the exclusion constraint
 * ex_booking_spot_no_overlap (migration 175) are the DB backstops behind the
 * idempotency and parking-overlap checks here.
 *
 * <p><b>Parking is held by date (changeset 175).</b> An APPROVED parking booking
 * holds its bay for the dates it covers — {@code [preferredDate, preferredEndDate]},
 * a null end being open — not until someone releases it. A request overlapping an
 * approved booking is refused; one that does not overlap is allowed; an ended
 * booking frees the bay. A bay attached to a unit is never bookable. Every parking
 * create and approval takes the bay's row lock first
 * ({@link FacilityService#lockParkingSpot}), so the attachment and overlap checks
 * cannot interleave with a concurrent approval or attach of the same bay.</p>
 *
 * <p><b>Concurrency.</b> Every status transition (approve/reject/cancel/
 * release) loads its row under a {@code PESSIMISTIC_WRITE} lock via
 * {@link BookingRequestRepository#findByIdForUpdate}, taken by the query that
 * first loads the entity in the transaction — same reasoning as
 * {@code GatePassScanService}: an unlocked read followed by a locking re-read
 * would hand back the already-managed (stale) instance from the persistence
 * context, and the lock would do nothing. The lock is NOWAIT, so a decision
 * racing a concurrent one fails fast with {@link PessimisticLockingFailureException}
 * (Spring's translated type — not the raw JPA exception) rather than queueing;
 * that is translated here into a {@link SlotConflictException} retry hint.
 */
@Service
@Transactional
public class BookingService {

    /** Migration 69's constraint/index names — kept in sync with the translation below. */
    static final String UQ_BOOKING_PENDING_RENTER_AMENITY = "uq_booking_pending_renter_amenity";
    static final String UQ_BOOKING_PENDING_RENTER_SPOT = "uq_booking_pending_renter_spot";
    static final String EX_BOOKING_SPOT_NO_OVERLAP = "ex_booking_spot_no_overlap";

    /** Stand-ins for an open bound in the parking overlap query (Postgres dates span both). */
    static final LocalDate FAR_PAST = LocalDate.of(1, 1, 1);
    static final LocalDate FAR_FUTURE = LocalDate.of(9999, 12, 31);

    /** No booking has this id: the overlap query's "exclude nothing". */
    private static final UUID NO_BOOKING = new UUID(0L, 0L);

    private static final List<BookingRequestStatus> OPEN_STATUSES =
            List.of(BookingRequestStatus.PENDING, BookingRequestStatus.APPROVED);

    /** Break-it R3 ops3 F8: the longest parking range one request may cover. */
    static final int MAX_PARKING_YEARS = 2;

    /**
     * Break-it R3 ops3 F8: the leases a booking must fall inside — the renter's current
     * contract. RENEWED counts (review r3C I1): posting a renewal early flips the running
     * lease to RENEWED at once while its term still runs, and the successor starts later.
     */
    private static final EnumSet<LeaseStatus> CURRENT_LEASE =
            EnumSet.of(LeaseStatus.ACTIVE, LeaseStatus.NOTICE_GIVEN, LeaseStatus.RENEWED);

    static final ZoneId DUBAI = ZoneId.of("Asia/Dubai");
    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private Clock clock = Clock.system(DUBAI);

    private final BookingRequestRepository bookingRepository;
    private final FacilityService facilityService;
    private final ApplicationEventPublisher eventPublisher;

    public BookingService(BookingRequestRepository bookingRepository,
                          FacilityService facilityService,
                          ApplicationEventPublisher eventPublisher) {
        this.bookingRepository = bookingRepository;
        this.facilityService = facilityService;
        this.eventPublisher = eventPublisher;
    }

    public BookingRequest create(UUID tenantId, UUID renterUserId, Unit unit, BookingCreateRequest req) {
        if (req.resourceType() == null) {
            throw new BusinessRuleViolationException("resourceType is required");
        }
        if (req.resourceId() == null) {
            throw new BusinessRuleViolationException("resourceId is required");
        }
        validateRequestedTimeWindow(req);
        // Changeset 175: an undated parking request (older clients) runs from today,
        // open-ended — a bay is held by date now, and "since forever" would clash with
        // every booking the bay ever had.
        LocalDate preferredDate = req.preferredDate();
        LocalDate preferredEndDate = req.preferredEndDate();
        if (req.resourceType() == BookingResourceType.PARKING_SPOT && preferredDate == null) {
            preferredDate = LocalDate.now(clock.withZone(DUBAI));
        }
        // ...and ends with the renter's contract, not never: an open end would hold the
        // bay against every later booking long after the renter moved out.
        if (req.resourceType() == BookingResourceType.PARKING_SPOT && preferredEndDate == null) {
            preferredEndDate = contractEnd(tenantId, renterUserId, unit.getId(), preferredDate);
        }
        // Break-it R3 ops3 F8: not in the past, not an endless range, inside the contract.
        validateDates(req.resourceType(), preferredDate, preferredEndDate);
        requireWithinCurrentLease(tenantId, renterUserId, unit.getId(),
                preferredDate, preferredEndDate, true);

        BookingRequest booking = new BookingRequest();
        booking.setTenantId(tenantId);
        booking.setUnitId(unit.getId());
        booking.setRenterUserId(renterUserId);
        booking.setResourceType(req.resourceType());
        booking.setNote(req.note());
        booking.setPreferredDate(preferredDate);
        booking.setPreferredEndDate(preferredEndDate);
        booking.setPreferredStartTime(req.preferredStartTime());
        booking.setPreferredEndTime(req.preferredEndTime());
        booking.setStatus(BookingRequestStatus.PENDING);

        if (req.resourceType() == BookingResourceType.AMENITY) {
            PropertyAmenity amenity = facilityService.getAmenity(tenantId, req.resourceId());
            // Inactive or out-of-scope resources are indistinguishable from missing ones.
            if (!amenity.isActive() || !facilityService.amenityVisibleToUnit(amenity, unit)) {
                throw new NotFoundException("Amenity not found");
            }
            if (!amenity.isBookable()) {
                throw new BusinessRuleViolationException("This amenity is not bookable");
            }
            // Review r3C m1: an undated booking has no slot to clash with, so a paid amenity
            // needs a date — otherwise repeat undated requests would each post the fee.
            if (req.preferredDate() == null && amenity.getFeeType() != null && !"FREE".equals(amenity.getFeeType())
                    && amenity.getFeeAmount() != null && amenity.getFeeAmount().signum() > 0) {
                throw new BusinessRuleViolationException("Choose a date: this amenity has a booking fee.",
                        "booking.dateRequired", Map.of());
            }
            // Break-it R3 ops3 F7: one renter, one amenity, one slot. The same request
            // again is idempotent (a double submit); anything else the renter already
            // holds or awaits for this amenity is refused rather than silently handed back.
            for (BookingRequest open : bookingRepository.findByTenantIdAndRenterUserIdAndAmenityIdAndStatusIn(
                    tenantId, renterUserId, amenity.getId(), OPEN_STATUSES)) {
                if (open.getStatus() == BookingRequestStatus.PENDING) {
                    if (sameSlot(open, booking)) {
                        return open; // idempotent, like InterestService.addInterest
                    }
                    throw new SlotConflictException(
                            "You already have a pending request for this amenity. Wait for the decision or cancel it first.",
                            null, "booking.pendingExists");
                }
                if (slotsOverlap(open, booking)) {
                    throw new SlotConflictException(
                            "You already have an approved booking of this amenity at that time.",
                            null, "booking.alreadyBooked");
                }
            }
            booking.setAmenityId(amenity.getId());
            // propertyId always derives from the resource, never from the client.
            booking.setPropertyId(amenity.getPropertyId());
            // F14-50: the fee the renter was shown, fixed now.
            BookingFeeService.applyQuote(amenity, booking);
        } else {
            // Locked first load of the bay: an attach or approval racing this request
            // waits for it, and this one sees theirs once they commit.
            ParkingSpot spot = facilityService.lockParkingSpot(tenantId, req.resourceId());
            if (!spot.isActive() || !facilityService.parkingSpotVisibleToUnit(spot, unit)) {
                throw new NotFoundException("Parking spot not found");
            }
            requireNotAttached(spot);
            requireEndDateForPeriodicFee(spot, req);
            Optional<BookingRequest> existing =
                    bookingRepository.findFirstByTenantIdAndRenterUserIdAndParkingSpotIdAndStatus(
                            tenantId, renterUserId, spot.getId(), BookingRequestStatus.PENDING);
            // One pending request per renter per bay (uq_booking_pending_renter_spot). A
            // repeat of the same dates is idempotent, and so is an undated repeat (older
            // clients send no dates at all, and their dates were filled in above); other
            // dates are refused, never answered with the earlier request as if it were new.
            if (existing.isPresent()) {
                BookingRequest pending = existing.get();
                boolean undatedRepeat = req.preferredDate() == null && req.preferredEndDate() == null;
                if (undatedRepeat
                        || (Objects.equals(pending.getPreferredDate(), booking.getPreferredDate())
                        && Objects.equals(pending.getPreferredEndDate(), booking.getPreferredEndDate()))) {
                    return pending;
                }
                throw new SlotConflictException(
                        "You already have a pending request for this parking spot for other dates."
                                + " Wait for the decision or cancel it first.",
                        null, "booking.spotPendingExists");
            }
            if (overlapsApproved(tenantId, spot.getId(), booking)) {
                throw new SlotConflictException("Parking spot is already booked for those dates", null,
                        "booking.spotTaken");
            }
            booking.setParkingSpotId(spot.getId());
            booking.setPropertyId(spot.getPropertyId());
            BookingFeeService.applyQuote(spot, booking);
        }

        return saveNewBooking(tenantId, booking);
    }

    /**
     * Final review I1 (spec 2026-11-19 §1): a bay charged by the day or the month is quoted
     * for its dates, so the renter (or staff booking for them) must choose the end date.
     * Without one the request would be filled in to the contract end and charged for
     * months, while the quote shown was for a single day. Refused here, so no undated
     * periodic request exists for approval to re-quote. FREE and PER_BOOKING bays may
     * still be requested without an end date.
     */
    private static void requireEndDateForPeriodicFee(ParkingSpot spot, BookingCreateRequest req) {
        if (req.preferredEndDate() == null
                && ("PER_DAY".equals(spot.getFeeType()) || "PER_MONTH".equals(spot.getFeeType()))) {
            throw new BusinessRuleViolationException(
                    "Choose an end date: this parking bay is charged by the day or the month.",
                    "booking.endDateRequired", Map.of());
        }
    }

    /** Changeset 175: a bay allocated to a unit is never bookable — refused here, not only hidden. */
    private static void requireNotAttached(ParkingSpot spot) {
        if (spot.getAttachedUnitId() != null) {
            throw new BusinessRuleViolationException(
                    "Parking bay " + spot.getSpotNumber() + " is allocated to a unit and cannot be booked.",
                    "booking.spotAttached", Map.of("spot", spot.getSpotNumber()));
        }
    }

    /** Changeset 198: a visitor bay is kept for guests and is never booked for a tenant. */
    private static void requireNotVisitor(ParkingSpot spot) {
        if (spot.isVisitor()) {
            throw new BusinessRuleViolationException(
                    "Parking bay " + spot.getSpotNumber() + " is a visitor bay and cannot be booked.",
                    "booking.spotVisitor", Map.of("spot", spot.getSpotNumber()));
        }
    }

    /** Whether another APPROVED booking of the bay overlaps this one's dates (null bound = open end). */
    private boolean overlapsApproved(UUID tenantId, UUID spotId, BookingRequest booking) {
        LocalDate from = booking.getPreferredDate() == null ? FAR_PAST : booking.getPreferredDate();
        LocalDate to = booking.getPreferredEndDate() == null ? FAR_FUTURE : booking.getPreferredEndDate();
        UUID self = booking.getId() == null ? NO_BOOKING : booking.getId();
        return bookingRepository.existsApprovedSpotOverlap(tenantId, spotId, from, to, self);
    }

    private void validateRequestedTimeWindow(BookingCreateRequest req) {
        if (req.resourceType() == BookingResourceType.PARKING_SPOT) {
            if (req.preferredStartTime() != null || req.preferredEndTime() != null) {
                throw new BusinessRuleViolationException(
                        "Parking requests use a start and end date, not hourly time slots");
            }
            // Existing API clients can still create legacy date-less parking
            // requests. The renter app requires both dates; the server only
            // needs to reject a malformed half-range.
            if (req.preferredEndDate() != null && req.preferredDate() == null) {
                throw new BusinessRuleViolationException(
                        "Parking end date requires a start date");
            }
            if (req.preferredDate() != null && req.preferredEndDate() != null
                    && req.preferredEndDate().isBefore(req.preferredDate())) {
                throw new BusinessRuleViolationException(
                        "Parking end date must be on or after the start date");
            }
            return;
        }
        if (req.preferredEndDate() != null) {
            throw new BusinessRuleViolationException(
                    "Amenity requests use a time slot, not a date range");
        }
        LocalTime start = req.preferredStartTime();
        LocalTime end = req.preferredEndTime();
        if ((start == null) != (end == null)) {
            throw new BusinessRuleViolationException(
                    "Both preferredStartTime and preferredEndTime are required for a time slot");
        }
        if (start != null && req.preferredDate() == null) {
            throw new BusinessRuleViolationException("preferredDate is required for a time slot");
        }
        if (start != null && !start.isBefore(end)) {
            throw new BusinessRuleViolationException(
                    "preferredEndTime must be after preferredStartTime");
        }
    }

    /**
     * Break-it R3 ops3 F8: a booking starts today or later (Asia/Dubai) and a parking
     * range covers at most {@link #MAX_PARKING_YEARS} years. Checked on request and
     * again on approval — a request left pending past its date cannot be approved.
     */
    private void validateDates(BookingResourceType type, LocalDate from, LocalDate to) {
        LocalDate today = LocalDate.now(clock.withZone(DUBAI));
        if (from != null && from.isBefore(today)) {
            throw new BusinessRuleViolationException("The booking date cannot be before today.",
                    "booking.dateInPast", Map.of("today", today.format(DMY)));
        }
        if (type == BookingResourceType.PARKING_SPOT) requireWithinMaxRange(from, to);
    }

    private static void requireWithinMaxRange(LocalDate from, LocalDate to) {
        if (from != null && to != null && to.isAfter(from.plusYears(MAX_PARKING_YEARS))) {
            throw new BusinessRuleViolationException(
                    "A parking booking can cover at most " + MAX_PARKING_YEARS + " years.",
                    "booking.rangeTooLong", Map.of("years", MAX_PARKING_YEARS));
        }
    }

    /**
     * PR #468 review I1: the dates of a fee quote ({@code GET /bookings/quote}) are bounded as a
     * request's are, before anything is priced: an end needs a start and is not before it, and
     * the range covers at most {@link #MAX_PARKING_YEARS} years ({@code booking.rangeTooLong}),
     * whatever the resource. A date before today is not refused here: quoting it harms nothing,
     * and the request itself is still refused ({@code booking.dateInPast}).
     */
    public static void validateQuoteDates(LocalDate from, LocalDate to) {
        if (to != null && from == null) {
            throw new BusinessRuleViolationException("An end date requires a start date");
        }
        if (from != null && to != null && to.isBefore(from)) {
            throw new BusinessRuleViolationException("The end date must be on or after the start date");
        }
        requireWithinMaxRange(from, to);
    }

    /**
     * Break-it R3 ops3 F8: a dated booking falls inside the renter's current contract
     * on the booked-from unit — no fee dated before the lease starts or after it ends.
     * {@code renterSide} picks the wording (the renter's own request or an admin's approval).
     */
    private void requireWithinCurrentLease(UUID tenantId, UUID renterUserId, UUID unitId,
                                           LocalDate from, LocalDate to, boolean renterSide) {
        if (leaseRepository == null || from == null || unitId == null) return;
        LocalDate last = to != null ? to : from;
        List<Lease> leases = leaseRepository.findByUnitIdAndStatusIn(unitId, CURRENT_LEASE).stream()
                .filter(l -> Objects.equals(l.getTenantId(), tenantId))
                .filter(l -> l.getRenter() != null && Objects.equals(l.getRenter().getUserId(), renterUserId))
                .toList();
        // A RENEWED lease alone is history, not a current contract.
        if (leases.stream().noneMatch(l -> l.getStatus() != LeaseStatus.RENEWED)) {
            throw new BusinessRuleViolationException(
                    "The renter has no current contract on this unit, so the booking cannot be made.",
                    "booking.noActiveLease", Map.of());
        }
        // Review r3C I1: the renter's chain on the unit (a renewed term and its renewal)
        // is one contract period — merge back-to-back terms before checking the range.
        boolean inside = coveredByChain(leases, from, last);
        if (!inside) {
            Lease l = leases.stream().filter(x -> x.getStatus() != LeaseStatus.RENEWED).findFirst().orElse(leases.getFirst());
            String start = l.getStartDate() == null ? "" : l.getStartDate().format(DMY);
            String end = l.getEndDate() == null ? "" : l.getEndDate().format(DMY);
            throw new BusinessRuleViolationException(
                    (renterSide ? "The booking must fall within your contract period (" : "The booking must fall within the renter's contract period (")
                            + start + " to " + end + ").",
                    renterSide ? "booking.outsideLease" : "booking.outsideRenterLease",
                    Map.of("start", start, "end", end));
        }
    }

    /**
     * The last day of the renter's contract run on the unit that covers {@code from}
     * (back-to-back renewals merged), capped at {@link #MAX_PARKING_YEARS} after
     * {@code from}; null when that run has no end date or none covers {@code from} —
     * {@link #requireWithinCurrentLease} reports the latter.
     */
    private LocalDate contractEnd(UUID tenantId, UUID renterUserId, UUID unitId, LocalDate from) {
        if (leaseRepository == null || from == null || unitId == null) return null;
        List<Lease> leases = leaseRepository.findByUnitIdAndStatusIn(unitId, CURRENT_LEASE).stream()
                .filter(l -> Objects.equals(l.getTenantId(), tenantId))
                .filter(l -> l.getRenter() != null && Objects.equals(l.getRenter().getUserId(), renterUserId))
                .toList();
        LocalDate end = chainEndCovering(leases, from);
        // A filled end obeys the same cap as a typed one: a contract running past
        // MAX_PARKING_YEARS gives a booking that stops at the cap (the renter can
        // request again later), never a rangeTooLong for dates nobody typed.
        LocalDate cap = from.plusYears(MAX_PARKING_YEARS);
        return end != null && end.isAfter(cap) ? cap : end;
    }

    /** {@link #contractEnd}'s walk, the same run-merging as {@link #coveredByChain}. */
    static LocalDate chainEndCovering(List<Lease> leases, LocalDate from) {
        List<Lease> sorted = leases.stream()
                .sorted(java.util.Comparator.comparing(Lease::getStartDate,
                        java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())))
                .toList();
        LocalDate runStart = null;
        LocalDate runEnd = null;
        boolean open = false;
        boolean started = false;
        for (Lease l : sorted) {
            LocalDate s = l.getStartDate();
            LocalDate e = l.getEndDate();
            boolean joins = started && (open || s == null || !s.isAfter(runEnd.plusDays(1)));
            if (!joins) {
                if (started && runCovers(runStart, runEnd, open, from, from)) return open ? null : runEnd;
                runStart = s;
                runEnd = e;
                open = e == null;
                started = true;
            } else if (!open) {
                if (e == null) open = true;
                else if (e.isAfter(runEnd)) runEnd = e;
            }
        }
        return started && runCovers(runStart, runEnd, open, from, from) && !open ? runEnd : null;
    }

    /** Whether [from, last] lies inside one run of back-to-back (or overlapping) lease terms. */
    static boolean coveredByChain(List<Lease> leases, LocalDate from, LocalDate last) {
        List<Lease> sorted = leases.stream()
                .sorted(java.util.Comparator.comparing(Lease::getStartDate,
                        java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())))
                .toList();
        LocalDate runStart = null;
        LocalDate runEnd = null;
        boolean open = false;   // the current run has an open (null) end
        boolean started = false;
        for (Lease l : sorted) {
            LocalDate s = l.getStartDate();
            LocalDate e = l.getEndDate();
            boolean joins = started && (open || s == null || !s.isAfter(runEnd.plusDays(1)));
            if (!joins) {
                if (started && runCovers(runStart, runEnd, open, from, last)) return true;
                runStart = s;
                runEnd = e;
                open = e == null;
                started = true;
            } else if (!open) {
                if (e == null) open = true;
                else if (e.isAfter(runEnd)) runEnd = e;
            }
        }
        return started && runCovers(runStart, runEnd, open, from, last);
    }

    private static boolean runCovers(LocalDate start, LocalDate end, boolean open, LocalDate from, LocalDate last) {
        return (start == null || !from.isBefore(start)) && (open || !last.isAfter(end));
    }

    /** The same request again: same date and the same time slot. */
    static boolean sameSlot(BookingRequest a, BookingRequest b) {
        return Objects.equals(a.getPreferredDate(), b.getPreferredDate())
                && Objects.equals(a.getPreferredStartTime(), b.getPreferredStartTime())
                && Objects.equals(a.getPreferredEndTime(), b.getPreferredEndTime());
    }

    /**
     * Break-it R3 ops3 F7: two amenity bookings clash when they are on the same day and
     * their time slots overlap; a booking without times holds the whole day. An undated
     * booking has no slot to clash with.
     */
    static boolean slotsOverlap(BookingRequest a, BookingRequest b) {
        if (a.getPreferredDate() == null || b.getPreferredDate() == null) return false;
        if (!a.getPreferredDate().equals(b.getPreferredDate())) return false;
        LocalTime as = a.getPreferredStartTime(), ae = a.getPreferredEndTime();
        LocalTime bs = b.getPreferredStartTime(), be = b.getPreferredEndTime();
        if (as == null || ae == null || bs == null || be == null) return true;
        return as.isBefore(be) && bs.isBefore(ae);
    }

    /**
     * saveAndFlush (not save) so the INSERT actually executes inside this try —
     * GenerationType.UUID assigns the id in memory, so Hibernate is otherwise
     * free to defer the INSERT past this catch (same reasoning as
     * FacilityService#saveSpot). The existsBy/findFirstBy pre-checks above are
     * happy-path guards, but they're TOCTOU against the DB-level partial unique
     * indexes from migration 69 — a concurrent request can still slip in
     * between the check and this save.
     */
    private BookingRequest saveNewBooking(UUID tenantId, BookingRequest booking) {
        BookingRequest saved;
        try {
            saved = bookingRepository.saveAndFlush(booking);
        } catch (DataIntegrityViolationException e) {
            throw translateCreateConstraintViolation(e);
        }
        eventPublisher.publishEvent(new BookingRequestedEvent(saved.getId(), tenantId));
        return saved;
    }

    /**
     * A concurrent create beat this one to the insert. uq_booking_pending_renter_*
     * means the renter already has a PENDING request for this exact resource —
     * surfaced as a retryable {@link SlotConflictException} rather than an
     * idempotent re-read: Postgres aborts the whole transaction on a
     * unique-constraint violation, so no further statement on this connection
     * (including a re-read) can succeed. The pre-flight findFirstBy check
     * earlier in {@link #create} is what actually delivers idempotency — it
     * runs in a fresh, non-aborted transaction, so a client that retries after
     * hitting this narrow race lands on that pre-flight and gets the existing
     * row back. ex_booking_spot_no_overlap means an approved booking of the bay
     * overlaps — surfaced as a conflict rather than silently handed back. (A
     * create inserts PENDING rows, which the constraint does not cover; the
     * translation stays for symmetry with {@link #decide}.)
     * Anything else wasn't the violation being guarded against, so it is
     * rethrown rather than mislabeled — same shape as
     * FacilityService#translateConstraintViolation.
     */
    private static RuntimeException translateCreateConstraintViolation(DataIntegrityViolationException e) {
        Throwable cause = e.getMostSpecificCause();
        String causeMessage = cause != null ? cause.getMessage() : null;
        if (causeMessage != null && (causeMessage.contains(UQ_BOOKING_PENDING_RENTER_AMENITY)
                || causeMessage.contains(UQ_BOOKING_PENDING_RENTER_SPOT))) {
            return new SlotConflictException(
                    "A request for this resource is already in flight, please retry", null);
        }
        if (causeMessage != null && causeMessage.contains(EX_BOOKING_SPOT_NO_OVERLAP)) {
            return new SlotConflictException("Parking spot is already booked for those dates", null,
                    "booking.spotTaken");
        }
        return e;
    }

    /** Unlocked read for display purposes (GET detail, otherRequests context) — not a transition. */
    @Transactional(readOnly = true)
    public BookingRequest get(UUID tenantId, UUID id) {
        BookingRequest booking = bookingRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("Booking not found"));
        if (!Objects.equals(booking.getTenantId(), tenantId)) {
            throw new NotFoundException("Booking not found");
        }
        return booking;
    }

    /**
     * Locked read for status transitions. Must be the first load of this row in
     * the transaction — see the class javadoc. findByIdForUpdate has no
     * tenantId param, so the tenant check happens explicitly after the load.
     */
    private BookingRequest getForUpdate(UUID tenantId, UUID id) {
        Optional<BookingRequest> found;
        try {
            found = bookingRepository.findByIdForUpdate(id);
        } catch (PessimisticLockingFailureException e) {
            // NOWAIT fired: another decision holds this row's lock. Better a 409
            // retry hint than a 500 or blocking the request thread.
            throw new SlotConflictException("A decision on this booking is already in progress, please retry", null,
                    "booking.decisionInProgress");
        }
        BookingRequest booking = found.orElseThrow(() -> new NotFoundException("Booking not found"));
        if (!Objects.equals(booking.getTenantId(), tenantId)) {
            throw new NotFoundException("Booking not found");
        }
        return booking;
    }

    public BookingRequest approve(UUID tenantId, UUID id, UUID adminUserId, String adminNote) {
        BookingRequest booking = getForUpdate(tenantId, id);
        requirePending(booking);
        // Changeset 175: an undated parking request left from before runs from the day
        // it is approved, open-ended (see create).
        boolean datesFilledIn = false;
        if (booking.getResourceType() == BookingResourceType.PARKING_SPOT && booking.getPreferredDate() == null) {
            booking.setPreferredDate(LocalDate.now(clock.withZone(DUBAI)));
            datesFilledIn = true;
        }
        if (booking.getResourceType() == BookingResourceType.PARKING_SPOT && booking.getPreferredEndDate() == null) {
            booking.setPreferredEndDate(contractEnd(tenantId, booking.getRenterUserId(), booking.getUnitId(),
                    booking.getPreferredDate()));
            datesFilledIn = true;
        }
        // Break-it R3 ops3 F8: the request's dates are checked again — it may have sat
        // pending past its date, or the contract may have changed since.
        validateDates(booking.getResourceType(), booking.getPreferredDate(), booking.getPreferredEndDate());
        requireWithinCurrentLease(tenantId, booking.getRenterUserId(), booking.getUnitId(),
                booking.getPreferredDate(), booking.getPreferredEndDate(), false);
        if (booking.getResourceType() == BookingResourceType.PARKING_SPOT) {
            // Under the bay's row lock, so two approvals of overlapping requests (or an
            // approval racing an attach) run their checks one after the other.
            ParkingSpot spot = facilityService.lockParkingSpot(tenantId, booking.getParkingSpotId());
            requireNotAttached(spot);
            requireNotVisitor(spot);
            if (overlapsApproved(tenantId, spot.getId(), booking)) {
                throw new SlotConflictException("Parking spot is already booked for those dates", null,
                        "booking.spotTaken");
            }
            // Booking journal vouchers (review focus 2): the request's quote was made
            // without the dates filled in above, so it is quoted again for them. A dated
            // request keeps the fee the renter was shown, even if the bay's fee changed.
            if (datesFilledIn) BookingFeeService.applyQuote(spot, booking);
        }
        if (booking.getResourceType() == BookingResourceType.AMENITY) {
            // Break-it R3 ops3 F7: under the amenity's row lock, so two approvals for the
            // same amenity cannot both pass the check; the renter must not already hold
            // an approved booking of it that overlaps this slot.
            facilityService.lockAmenity(tenantId, booking.getAmenityId());
            boolean clash = bookingRepository.findByTenantIdAndRenterUserIdAndAmenityIdAndStatusIn(
                            tenantId, booking.getRenterUserId(), booking.getAmenityId(),
                            List.of(BookingRequestStatus.APPROVED)).stream()
                    .filter(o -> !o.getId().equals(booking.getId()))
                    .anyMatch(o -> slotsOverlap(o, booking));
            if (clash) {
                throw new SlotConflictException(
                        "The renter already has an approved booking of this amenity at that time.",
                        null, "booking.renterAlreadyBooked");
            }
        }
        // F14-50: the fee becomes a charge on the renter's lease, posted with the approval.
        if (bookingFees != null) bookingFees.chargeOnApproval(booking, resourceLabel(booking), LocalDate.now(clock.withZone(DUBAI)));
        return decide(booking, BookingRequestStatus.APPROVED, adminUserId, adminNote);
    }

    /**
     * Staff book on behalf of a renter (spec 2026-11-19 §4): the booking is created and approved
     * in one transaction, so the fee posts at once. The renter must hold a live lease on the unit
     * (checked before anything is created: {@code booking.noLease}); a taken bay or a refused
     * approval rolls the whole thing back.
     */
    public BookingRequest createOnBehalf(UUID tenantId, UUID staffUserId, UUID renterUserId, Unit unit,
                                         BookingCreateRequest req) {
        if (bookingFees != null) bookingFees.requireLiveLease(tenantId, unit.getId(), renterUserId);
        BookingRequest created = create(tenantId, renterUserId, unit, req);
        // PR #468 review m6: create hands back the renter's own pending request for the same
        // slot (a double submit), quoted when the renter asked. Staff approve at the price they
        // were just quoted, so the fee and its snapshot are taken again from the resource now;
        // for a request created just above this changes nothing.
        requote(tenantId, created);
        return approve(tenantId, created.getId(), staffUserId, null);
    }

    private void requote(UUID tenantId, BookingRequest booking) {
        if (booking.getParkingSpotId() != null) {
            facilityService.findParkingSpot(tenantId, booking.getParkingSpotId())
                    .ifPresent(spot -> BookingFeeService.applyQuote(spot, booking));
        } else if (booking.getAmenityId() != null) {
            facilityService.findAmenity(tenantId, booking.getAmenityId())
                    .ifPresent(amenity -> BookingFeeService.applyQuote(amenity, booking));
        }
        bookingRepository.saveAndFlush(booking);
    }

    public BookingRequest reject(UUID tenantId, UUID id, UUID adminUserId, String adminNote) {
        BookingRequest booking = getForUpdate(tenantId, id);
        requirePending(booking);
        return decide(booking, BookingRequestStatus.REJECTED, adminUserId, adminNote);
    }

    /**
     * Renter withdraws their own PENDING request, or (F14-50) an APPROVED amenity
     * booking whose slot has not started — its fee is reversed. 404 on someone
     * else's — no probing.
     */
    public BookingRequest cancel(UUID tenantId, UUID id, UUID renterUserId) {
        BookingRequest booking = getForUpdate(tenantId, id);
        if (!renterUserId.equals(booking.getRenterUserId())) {
            throw new NotFoundException("Booking not found");
        }
        if (booking.getStatus() == BookingRequestStatus.APPROVED
                && booking.getResourceType() == BookingResourceType.AMENITY) {
            if (!BookingFeeService.beforeSlot(booking, java.time.LocalDateTime.now(clock.withZone(DUBAI)))) {
                throw new BusinessRuleViolationException("The booking's slot has started; it can no longer be cancelled.",
                        "booking.slotStarted", java.util.Map.of());
            }
            if (bookingFees != null) {
                // Ruling R12 (101-d): a paid fee is the office's to credit back, not the renter's.
                bookingFees.requireUnpaidForRenter(booking);
                bookingFees.reverseOnCancel(booking, LocalDate.now(clock.withZone(DUBAI)));
            }
        } else {
            requirePending(booking);
        }
        booking.setStatus(BookingRequestStatus.CANCELLED);
        return bookingRepository.saveAndFlush(booking);
    }

    /**
     * Follow-up ruling R12 (101-d): staff cancel an APPROVED amenity booking whose slot
     * has not started, with a reason. Its fee is reversed; when the renter already paid
     * it, the payment stays on their account as a credit (a credit note), so every money
     * movement is the office's. A pending request is rejected, not cancelled.
     *
     * <p>Spec 2026-11-19 §6: an approved parking booking too, while its start date is after
     * today (Dubai); on or after its start date staff release it instead, which credits the
     * unused days.</p>
     */
    public BookingRequest cancelByStaff(UUID tenantId, UUID id, UUID staffUserId, String reason) {
        BookingRequest booking = getForUpdate(tenantId, id);
        requireNotContractParking(booking);
        if (booking.getStatus() != BookingRequestStatus.APPROVED) {
            throw new BusinessRuleViolationException("Only an approved booking can be cancelled by the office, and a"
                    + " parking booking only before its start date; reject a pending request.", "booking.notCancellable",
                    java.util.Map.of());
        }
        if (reason == null || reason.isBlank()) {
            throw new BusinessRuleViolationException("Give a reason for cancelling the booking.",
                    "booking.cancelReason", java.util.Map.of());
        }
        if (booking.getResourceType() == BookingResourceType.PARKING_SPOT) {
            LocalDate start = booking.getPreferredDate();
            if (start == null || !start.isAfter(LocalDate.now(clock.withZone(DUBAI)))) {
                throw new BusinessRuleViolationException("The parking booking has started; release it instead of"
                        + " cancelling it.", "booking.slotStarted", java.util.Map.of());
            }
        } else if (!BookingFeeService.beforeSlot(booking, java.time.LocalDateTime.now(clock.withZone(DUBAI)))) {
            throw new BusinessRuleViolationException("The booking's slot has started; it can no longer be cancelled.",
                    "booking.slotStarted", java.util.Map.of());
        }
        if (bookingFees != null) {
            bookingFees.creditOnStaffCancel(booking, LocalDate.now(clock.withZone(DUBAI)), reason.trim());
        }
        booking.setStatus(BookingRequestStatus.CANCELLED);
        booking.setAdminNote(reason.trim());
        booking.setDecidedByUserId(staffUserId);
        booking.setDecidedAt(Instant.now());
        return bookingRepository.saveAndFlush(booking);
    }

    /**
     * Changeset 219: a contract's additional bay is reserved by the contract's own lines
     * ({@code ContractParkingService}); cancelling or releasing it here would free the bay
     * while the contract still charges for it. It changes on the contract.
     */
    static void requireNotContractParking(BookingRequest booking) {
        if (booking.getLeaseId() != null) {
            throw new BusinessRuleViolationException("This bay is reserved by a contract's additional parking;"
                    + " change it on the contract.", "booking.contractParking", Map.of());
        }
    }

    private BookingFeeService bookingFees;

    private LeaseRepository leaseRepository;

    /** Setter-injected like {@link #setBookingFees}: hand-built unit-test instances skip the lease check. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setLeaseRepository(LeaseRepository leaseRepository) {
        this.leaseRepository = leaseRepository;
    }

    /** Tests pin "today". */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /** Setter-injected: hand-built instances in unit tests need no new argument. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setBookingFees(BookingFeeService bookingFees) {
        this.bookingFees = bookingFees;
    }

    private String resourceLabel(BookingRequest b) {
        // A label is a courtesy; the charge still posts. Looked up rather than caught:
        // a NotFoundException out of FacilityService would mark the approval's
        // transaction rollback-only, and the approval would fail at commit.
        if (b.getAmenityId() != null) {
            return facilityService.findAmenity(b.getTenantId(), b.getAmenityId())
                    .map(PropertyAmenity::getNameEn).orElse("booking");
        }
        if (b.getParkingSpotId() != null) {
            return facilityService.findParkingSpot(b.getTenantId(), b.getParkingSpotId())
                    .map(sp -> "Parking " + sp.getSpotNumber()).orElse("booking");
        }
        return "booking";
    }

    /** APPROVED parking only. actorIsAdmin=false enforces the renter-owner rule. */
    public BookingRequest release(UUID tenantId, UUID id, UUID actorUserId, boolean actorIsAdmin) {
        BookingRequest booking = getForUpdate(tenantId, id);
        if (!actorIsAdmin && !actorUserId.equals(booking.getRenterUserId())) {
            throw new NotFoundException("Booking not found");
        }
        if (booking.getResourceType() != BookingResourceType.PARKING_SPOT) {
            throw new BusinessRuleViolationException("Only parking bookings can be released");
        }
        requireNotContractParking(booking);
        if (booking.getStatus() != BookingRequestStatus.APPROVED) {
            throw new BusinessRuleViolationException("Only approved bookings can be released");
        }
        LocalDate today = LocalDate.now(clock.withZone(DUBAI));
        // Spec 2026-11-19 §5: before its start date a parking booking is cancelled, not
        // released — by the office (staff cancel), so a paid fee is never credited back by
        // the renter alone.
        if (booking.getPreferredDate() != null && today.isBefore(booking.getPreferredDate())) {
            throw new BusinessRuleViolationException("This parking booking has not started yet, so it cannot be"
                    + " released. Ask the management office to cancel it.", "booking.releaseBeforeStart", Map.of());
        }
        // Spec 2026-11-19 §6: the unused days of a PER_DAY / PER_MONTH fee are credited, the
        // release day counted as used. A payment in flight refuses the release (booking.feeInFlight).
        if (bookingFees != null) bookingFees.creditOnRelease(booking, today);
        booking.setStatus(BookingRequestStatus.RELEASED);
        booking.setDecidedByUserId(actorUserId);
        booking.setDecidedAt(Instant.now());
        BookingRequest saved = bookingRepository.saveAndFlush(booking);
        eventPublisher.publishEvent(new BookingDecidedEvent(
                saved.getId(), saved.getTenantId(), saved.getRenterUserId(), BookingRequestStatus.RELEASED));
        return saved;
    }

    @Transactional(readOnly = true)
    public Page<BookingRequest> search(UUID tenantId, UUID propertyId, BookingRequestStatus status,
                                       BookingResourceType resourceType, Pageable pageable) {
        return bookingRepository.search(tenantId, propertyId, status, resourceType, pageable);
    }

    @Transactional(readOnly = true)
    public Page<BookingRequest> searchAssignedProperties(
            UUID tenantId,
            List<UUID> propertyIds,
            BookingRequestStatus status,
            BookingResourceType resourceType,
            Pageable pageable) {
        if (propertyIds.isEmpty()) {
            return Page.empty(pageable);
        }
        return bookingRepository.searchAssignedProperties(
                tenantId, propertyIds, status, resourceType, pageable);
    }

    @Transactional(readOnly = true)
    public List<BookingRequest> listMine(UUID tenantId, UUID renterUserId) {
        return bookingRepository.findByTenantIdAndRenterUserIdOrderByCreatedAtAsc(tenantId, renterUserId);
    }

    /** All other PENDING/APPROVED requests for the same resource — the admin's context. */
    @Transactional(readOnly = true)
    public List<BookingRequest> otherRequests(BookingRequest booking) {
        List<BookingRequest> siblings = booking.getResourceType() == BookingResourceType.AMENITY
                ? bookingRepository.findByAmenityIdAndStatusInOrderByCreatedAtAsc(
                        booking.getAmenityId(), OPEN_STATUSES)
                : bookingRepository.findByParkingSpotIdAndStatusInOrderByCreatedAtAsc(
                        booking.getParkingSpotId(), OPEN_STATUSES);
        return siblings.stream().filter(b -> !b.getId().equals(booking.getId())).toList();
    }

    @Transactional(readOnly = true)
    public long countPendingForAmenity(UUID amenityId) {
        return bookingRepository.countByAmenityIdAndStatus(amenityId, BookingRequestStatus.PENDING);
    }

    @Transactional(readOnly = true)
    public long countPendingForSpot(UUID parkingSpotId) {
        return bookingRepository.countByParkingSpotIdAndStatus(parkingSpotId, BookingRequestStatus.PENDING);
    }

    /** Whether an approved booking holds the bay today (Asia/Dubai). An ended one does not. */
    @Transactional(readOnly = true)
    public boolean spotHeld(UUID tenantId, UUID parkingSpotId) {
        return !bookingRepository.findSpotIdsHeldOn(tenantId, List.of(parkingSpotId), today()).isEmpty();
    }

    /** The bays among these held today — the batch form of {@link #spotHeld}. */
    @Transactional(readOnly = true)
    public java.util.Set<UUID> spotsHeldToday(UUID tenantId, java.util.Collection<UUID> spotIds) {
        if (spotIds.isEmpty()) return java.util.Set.of();
        return new java.util.HashSet<>(bookingRepository.findSpotIdsHeldOn(tenantId, spotIds, today()));
    }

    /** Approved bookings of these bays that have not ended — for the renter's "booked" hint. */
    @Transactional(readOnly = true)
    public List<BookingRequest> approvedSpotBookingsAhead(UUID tenantId, java.util.Collection<UUID> spotIds) {
        if (spotIds.isEmpty()) return List.of();
        return bookingRepository.findApprovedSpotBookingsNotEndedBy(tenantId, spotIds, today());
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(DUBAI));
    }

    /**
     * saveAndFlush for the same reason as {@link #saveNewBooking}: the write
     * must happen inside this try so an ex_booking_spot_no_overlap violation on
     * approve is caught here rather than surfacing later as an unhandled 500.
     * The overlap check in {@link #approve}, under the bay's row lock, is the
     * guard; this is the DB backstop.
     */
    private BookingRequest decide(BookingRequest booking, BookingRequestStatus status,
                                  UUID adminUserId, String adminNote) {
        booking.setStatus(status);
        booking.setAdminNote(adminNote);
        booking.setDecidedByUserId(adminUserId);
        booking.setDecidedAt(Instant.now());
        BookingRequest saved;
        try {
            saved = bookingRepository.saveAndFlush(booking);
        } catch (DataIntegrityViolationException e) {
            throw translateDecideConstraintViolation(e);
        }
        eventPublisher.publishEvent(new BookingDecidedEvent(
                saved.getId(), saved.getTenantId(), saved.getRenterUserId(), status));
        return saved;
    }

    private static RuntimeException translateDecideConstraintViolation(DataIntegrityViolationException e) {
        Throwable cause = e.getMostSpecificCause();
        String causeMessage = cause != null ? cause.getMessage() : null;
        if (causeMessage != null && causeMessage.contains(EX_BOOKING_SPOT_NO_OVERLAP)) {
            return new SlotConflictException("Parking spot is already booked for those dates", null,
                    "booking.spotTaken");
        }
        return e;
    }

    private static void requirePending(BookingRequest booking) {
        if (booking.getStatus() != BookingRequestStatus.PENDING) {
            throw new BusinessRuleViolationException("Booking is not pending", "booking.notPending", Map.of());
        }
    }
}
