package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.util.DateMath;
import com.datagami.rentaxis.api.dto.CreateLeaseDTO;
import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.LeaseEventDTO;
import com.datagami.rentaxis.api.dto.lease.LeaseLineDTO;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.lease.LineAccountSuggestionDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.api.exception.RowLockedException;
import com.datagami.rentaxis.core.email.EmailEventType;
import com.datagami.rentaxis.core.email.event.EmailEvent;
import com.datagami.rentaxis.core.email.event.payload.LeasePayload;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import com.datagami.rentaxis.domain.entity.enums.AccountType;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;
import com.datagami.rentaxis.domain.entity.enums.DocumentType;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.InstallmentDistribution;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.PaymentMethod;
import com.datagami.rentaxis.domain.entity.enums.PropertyType;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.repository.*;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class LeaseService {

    /** Break-it R4 money4 F2: the contract-date rule. A default so a hand-built service still works. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.core.service.ledger.ManualPostingDates manualDates =
            com.datagami.rentaxis.core.service.ledger.ManualPostingDates.system();

    /**
     * A tenancy that is <em>living on</em> a unit, for every occupancy rule in this
     * class (review I3).
     *
     * <p>ACTIVE and NOTICE_GIVEN, defined once. A lease on notice is a lease: the
     * renter is still in the unit, still owes the remaining months, and its
     * instruments are still banked — {@code ChequeService.COLLECTABLE},
     * {@code LeaseTerminationService.TERMINABLE} and {@code NotificationScheduler}
     * all treat it as running. Occupancy was the outlier, asking only about ACTIVE,
     * and the two consequences were symmetrical and both bad: a second lease could
     * be posted on a unit whose renter had given notice, and ending any overlapping
     * lease vacated a unit somebody was still living in.</p>
     *
     * <p>Deliberately <em>not</em> a set of "statuses that mean the contract has not
     * finished": RENEWED and EXPIRED leases are over as tenancies even though their
     * money may still be moving. This set answers one question — who is in the flat.</p>
     *
     * <p>Public since the cut-over import (plan 4) asks the same question from
     * another package: a workbook must not create a second tenancy on a unit that is
     * already let, and it has to find that out at <em>validation</em> time, before
     * anything is written. A copy of the set there would be the fourth definition
     * this Javadoc exists to prevent.</p>
     */
    public static final Set<LeaseStatus> LIVE = EnumSet.of(LeaseStatus.ACTIVE, LeaseStatus.NOTICE_GIVEN);

    private final LeaseRepository leaseRepository;
    private final UnitRepository unitRepository;
    private final RenterRepository renterRepository;
    private final LeaseEventRepository leaseEventRepository;
    private final LeaseDocumentRepository leaseDocumentRepository;
    private final LeaseAttachmentRepository leaseAttachmentRepository;
    private final LeaseInteractionRepository leaseInteractionRepository;
    private final LeaseLineRepository leaseLineRepository;
    private final LeaseAddendumRepository leaseAddendumRepository;
    private final ChargeTypeRepository chargeTypeRepository;
    private final AccountRepository accountRepository;
    private final ChequeRepository chequeRepository;
    private final RentCollectionSettingsRepository rentCollectionSettingsRepository;
    private final AccountResolver accountResolver;
    private final UnitListingService unitListingService;
    private final ApplicationEventPublisher events;
    private final LeaseAccessPolicy leaseAccessPolicy;

    public LeaseService(LeaseRepository leaseRepository,
                        UnitRepository unitRepository,
                        RenterRepository renterRepository,
                        LeaseEventRepository leaseEventRepository,
                        LeaseDocumentRepository leaseDocumentRepository,
                        LeaseAttachmentRepository leaseAttachmentRepository,
                        LeaseInteractionRepository leaseInteractionRepository,
                        LeaseLineRepository leaseLineRepository,
                        LeaseAddendumRepository leaseAddendumRepository,
                        ChargeTypeRepository chargeTypeRepository,
                        AccountRepository accountRepository,
                        ChequeRepository chequeRepository,
                        RentCollectionSettingsRepository rentCollectionSettingsRepository,
                        AccountResolver accountResolver,
                        @Lazy UnitListingService unitListingService,
                        ApplicationEventPublisher events,
                        LeaseAccessPolicy leaseAccessPolicy) {
        this.leaseRepository = leaseRepository;
        this.unitRepository = unitRepository;
        this.renterRepository = renterRepository;
        this.leaseEventRepository = leaseEventRepository;
        this.leaseDocumentRepository = leaseDocumentRepository;
        this.leaseAttachmentRepository = leaseAttachmentRepository;
        this.leaseInteractionRepository = leaseInteractionRepository;
        this.leaseLineRepository = leaseLineRepository;
        this.leaseAddendumRepository = leaseAddendumRepository;
        this.chargeTypeRepository = chargeTypeRepository;
        this.accountRepository = accountRepository;
        this.chequeRepository = chequeRepository;
        this.rentCollectionSettingsRepository = rentCollectionSettingsRepository;
        this.accountResolver = accountResolver;
        this.unitListingService = unitListingService;
        this.events = events;
        this.leaseAccessPolicy = leaseAccessPolicy;
    }

    @Transactional(readOnly = true)
    public List<LeaseDTO> getAllLeases() {
        UUID tenantId = TenantContextHolder.getTenantId();
        // Tenant scoping alone let a PROPERTY_MANAGER assigned to one building
        // read every lease in the organisation. PropertyService already enforces
        // the assignment model on properties; this applies the same model here.
        return mapAll(leaseAccessPolicy.filterReadable(leaseRepository.findByTenantId(tenantId)));
    }

    @Transactional(readOnly = true)
    public Page<LeaseDTO> getAllLeasesPaged(String search, Pageable pageable) {
        return getAllLeasesPaged(search, null, null, pageable);
    }

    /**
     * The contracts list.
     *
     * <p>{@code status} and {@code propertyId} go into the query, never over the
     * page. The list screen used to filter status client-side on whatever page it
     * had been handed, so the paginator announced a total for one set of rows while
     * the table showed another; page 2 then repeated rows page 1 had hidden.</p>
     *
     * <p>Three paths, and the split is about where the <em>rest</em> of the work has
     * to happen, not about the filters:</p>
     * <ul>
     *   <li>unrestricted caller, no text term — the database filters, counts and
     *       pages, which is the common case and the only one that scales;</li>
     *   <li>a property manager, or a free-text term (matching the unit, renter,
     *       property and Ejari a lease joins to) — also in the database since the
     *       scale follow-up: {@link LeaseAccessPolicy#visiblePropertyIds()} and the
     *       term go into {@code LeaseRepository.searchText};</li>
     *   <li>a renter-scoped caller — in memory over {@code filterReadable}, paged
     *       after, so the total is the total.</li>
     * </ul>
     */
    @Transactional(readOnly = true)
    public Page<LeaseDTO> getAllLeasesPaged(String search, LeaseStatus status, UUID propertyId,
                                            Pageable pageable) {
        return getAllLeasesPaged(search, status, propertyId, null, pageable);
    }

    /** S16-02: {@code buildingId} narrows to the leases of one tower (Building). */
    @Transactional(readOnly = true)
    public Page<LeaseDTO> getAllLeasesPaged(String search, LeaseStatus status, UUID propertyId, UUID buildingId,
                                            Pageable pageable) {
        return getAllLeasesPaged(search, status, propertyId, buildingId, null, pageable);
    }

    /**
     * {@code excludeStatuses} drops contracts in those states before the page is
     * cut, so a picker that wants only live contracts (the Collection hub's "Scan
     * cheques") is never handed a page of closed ones (PR #396 review P3-2). The
     * exclusion is part of the query on every path, so an unrestricted caller with
     * no text term is still paged and counted by the database.
     */
    @Transactional(readOnly = true)
    public Page<LeaseDTO> getAllLeasesPaged(String search, LeaseStatus status, UUID propertyId, UUID buildingId,
                                            java.util.Collection<LeaseStatus> excludeStatuses, Pageable pageable) {
        return getAllLeasesPaged(search, status, propertyId, buildingId, excludeStatuses, ExpiryFilter.NONE, pageable);
    }

    /**
     * Whether a contract already has a successor drafted from it — a renewal, or a unit
     * transfer, either of which {@code LeaseRenewalService.renew} refuses to renew past.
     */
    public enum SuccessorState { ANY, NONE, DRAFTED }

    /**
     * Scale PR C: the season's "not renewing" reading. {@code UNMARKED}: no soft mark;
     * {@code NOT_RENEWING}: marked, or the renter (or landlord) gave notice.
     */
    public enum RenewalMark { ANY, UNMARKED, NOT_RENEWING }

    /**
     * The renewal season's filters on the contracts list (scale #16): the expiry window
     * (inclusive), the floor (a unit-number prefix, as {@code GET /units/paged?floor=}) and
     * whether a successor exists. {@link #NONE} is the plain list.
     */
    public record ExpiryFilter(LocalDate endFrom, LocalDate endTo, String floor, SuccessorState successor,
                               RenewalMark mark) {
        public static final ExpiryFilter NONE = new ExpiryFilter(null, null, null, SuccessorState.ANY, RenewalMark.ANY);

        public ExpiryFilter(LocalDate endFrom, LocalDate endTo, String floor, SuccessorState successor) {
            this(endFrom, endTo, floor, successor, RenewalMark.ANY);
        }

        boolean isEmpty() {
            return endFrom == null && endTo == null && (floor == null || floor.isBlank())
                    && (successor == null || successor == SuccessorState.ANY)
                    && (mark == null || mark == RenewalMark.ANY);
        }

        int markCode() {
            return mark == RenewalMark.UNMARKED ? 1 : mark == RenewalMark.NOT_RENEWING ? 2 : 0;
        }

        int successorCode() {
            return successor == SuccessorState.NONE ? 1 : successor == SuccessorState.DRAFTED ? 2 : 0;
        }
    }

    /**
     * {@link #getAllLeasesPaged} with the renewal season's filters. Any of them sends the read
     * through {@link #searchInDatabase}, which binds the tenant, the caller's property scope and
     * every filter in one SQL statement; with none set the paths above are unchanged.
     */
    @Transactional(readOnly = true)
    public Page<LeaseDTO> getAllLeasesPaged(String search, LeaseStatus status, UUID propertyId, UUID buildingId,
                                            java.util.Collection<LeaseStatus> excludeStatuses, ExpiryFilter expiry,
                                            Pageable pageable) {
        ExpiryFilter queue = expiry == null ? ExpiryFilter.NONE : expiry;
        UUID tenantId = TenantContextHolder.getTenantId();
        String normalizedSearch = search == null ? null : search.trim();
        java.util.Set<LeaseStatus> excluded = excludeStatuses == null || excludeStatuses.isEmpty()
                ? java.util.Set.of() : java.util.EnumSet.copyOf(excludeStatuses);

        boolean hasTerm = normalizedSearch != null && !normalizedSearch.isEmpty();
        pageable = withIdTiebreak(pageable);

        if (!queue.isEmpty()) {
            // A renter-scoped caller never reaches this (the controller admits staff only);
            // refused rather than answered from a path that does not know their scope.
            if (leaseAccessPolicy.callerIsRenter()) return new PageImpl<>(List.of(), pageable, 0);
            return searchInDatabase(tenantId, hasTerm ? normalizedSearch : null, status, propertyId, buildingId,
                    excluded, queue, pageable);
        }

        if (!hasTerm && !leaseAccessPolicy.isRestricted()) {
            return mapPage(excluded.isEmpty()
                    ? leaseRepository.search(tenantId, status, propertyId, buildingId, pageable)
                    : leaseRepository.searchExcluding(tenantId, status, propertyId, buildingId, excluded, pageable));
        }

        // Scale follow-up: the term and a property manager's scope go into the query, so the
        // database filters, sorts, counts and pages. A renter-scoped caller (not reachable through
        // the controller, which admits staff only) keeps the in-memory path below: its scope is
        // per lease and per assignment, not a property list.
        if (!leaseAccessPolicy.callerIsRenter()) {
            return searchInDatabase(tenantId, hasTerm ? normalizedSearch : null, status, propertyId, buildingId,
                    excluded, ExpiryFilter.NONE, pageable);
        }

        List<LeaseDTO> readable = mapAll(leaseAccessPolicy.filterReadable(excluded.isEmpty()
                ? leaseRepository.searchList(tenantId, status, propertyId, buildingId)
                : leaseRepository.searchListExcluding(tenantId, status, propertyId, buildingId, excluded)));

        if (normalizedSearch == null || normalizedSearch.isEmpty()) {
            return pageOf(readable, pageable);
        }

        String token = normalizedSearch.toLowerCase(Locale.ROOT);
        List<LeaseDTO> filtered = readable.stream()
                .filter(l -> containsIgnoreCase(l.getUnitIdentifier(), token)
                        || containsIgnoreCase(l.getRenterName(), token)
                        || containsIgnoreCase(l.getPropertyName(), token)
                        || containsIgnoreCase(l.getEjariNumber(), token)
                        || (l.getStatus() != null && l.getStatus().name().toLowerCase(Locale.ROOT).contains(token)))
                .collect(Collectors.toList());

        return pageOf(filtered, pageable);
    }

    /**
     * {@link #getAllLeasesPaged} for a free-text term and/or a property manager, in SQL
     * ({@link LeaseRepository#searchText}). Same matches as the in-memory filter it replaced:
     * {@code lower(field)} contains the term lower-cased with {@link Locale#ROOT}, over the unit
     * number, renter name, property name and Ejari number, or a status name containing it.
     * Arabic has no case, so an Arabic term matches byte for byte, as {@code String.contains} did.
     */
    private Page<LeaseDTO> searchInDatabase(UUID tenantId, String term, LeaseStatus status, UUID propertyId,
                                            UUID buildingId, java.util.Set<LeaseStatus> excluded, ExpiryFilter expiry,
                                            Pageable pageable) {
        java.util.EnumSet<LeaseStatus> allowed = java.util.EnumSet.allOf(LeaseStatus.class);
        allowed.removeAll(excluded);
        List<UUID> visible = leaseAccessPolicy.visiblePropertyIds();
        boolean scoped = visible != null;
        if (allowed.isEmpty() || (scoped && visible.isEmpty())) {
            return new PageImpl<>(List.of(), pageable, 0);
        }
        String pattern = null;
        java.util.EnumSet<LeaseStatus> statusHits = java.util.EnumSet.noneOf(LeaseStatus.class);
        if (term != null) {
            String token = term.toLowerCase(Locale.ROOT);
            pattern = com.datagami.rentaxis.core.util.Search.like(term);
            for (LeaseStatus s : LeaseStatus.values()) {
                if (s.name().toLowerCase(Locale.ROOT).contains(token)) statusHits.add(s);
            }
        }
        // Placeholders keep the guarded `in` lists non-empty; the flags make them inert.
        List<UUID> visibleParam = scoped ? visible : List.of(new UUID(0L, 0L));
        java.util.Collection<LeaseStatus> hitsParam = statusHits.isEmpty() ? allowed : statusHits;
        return mapPage(leaseRepository.searchText(tenantId, allowed, status, propertyId, buildingId,
                scoped, visibleParam, pattern, !statusHits.isEmpty(), hitsParam, expiry.endFrom(), expiry.endTo(),
                com.datagami.rentaxis.core.util.Search.prefix(expiry.floor()), expiry.successorCode(), expiry.markCode(),
                pageable));
    }

    /**
     * Rows with the same sort key (many contracts share a start date) come back in no fixed
     * order, so consecutive pages could repeat or skip one. The id breaks the tie; it changes
     * nothing else about the requested order.
     */
    static Pageable withIdTiebreak(Pageable pageable) {
        if (pageable == null || pageable.isUnpaged()) return pageable;
        org.springframework.data.domain.Sort sort = pageable.getSort();
        if (sort.getOrderFor("id") != null) return pageable;
        return org.springframework.data.domain.PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
                sort.and(org.springframework.data.domain.Sort.by("id")));
    }

    private Page<LeaseDTO> pageOf(List<LeaseDTO> rows, Pageable pageable) {
        int start = (int) pageable.getOffset();
        int end = Math.min(start + pageable.getPageSize(), rows.size());
        List<LeaseDTO> pageContent = start >= rows.size() ? List.of() : rows.subList(start, end);
        return new PageImpl<>(pageContent, pageable, rows.size());
    }

    @Transactional(readOnly = true)
    public List<LeaseDTO> getLeasesByPropertyId(UUID propertyId) {
        return mapAll(leaseAccessPolicy.filterReadable(leaseRepository.findByUnitPropertyId(propertyId)));
    }

    @Transactional(readOnly = true)
    public LeaseDTO getLeaseById(UUID id) {
        Lease lease = findLeaseWithTenantCheck(id);
        // Guarding the list without guarding the detail would be pointless: the
        // detail takes a lease id directly.
        leaseAccessPolicy.requireReadable(lease);
        return mapToDTO(lease);
    }

    /**
     * Marks the lease's unit occupied, refusing if another lease already holds
     * it.
     *
     * <p>Activation used to set the unit OCCUPIED unconditionally. Nothing
     * re-read the unit after {@code createDraftLease}'s vacancy check, and that
     * check does not reserve anything — the unit stays VACANT while a draft
     * exists — so two drafts on one unit could both activate. Both leases then
     * generated schedules and invoiced their renters, and the unit's
     * {@code currentTenantName} and {@code actualRent} reflected whichever
     * activated last. Changesets 68 and 70 exist to repair exactly this drift in
     * production, and 68's {@code SELECT DISTINCT ON (unit_id)} already had to
     * pick one of several ACTIVE leases per unit in live data.
     *
     * <p>The unit row is locked FOR UPDATE first so the check and the flip
     * cannot interleave with a concurrent activation. A service-layer check
     * without the lock still races; see also changeset 80, which adds the
     * database constraint that closes the window for good.
     */
    private void claimUnitForLease(Lease lease) {
        Unit unit = unitRepository.findByIdForUpdate(lease.getUnit().getId())
                .orElseThrow(() -> new NotFoundException("Unit not found"));

        // F14-14: judged by dates, not by "is anything live here". The next renter's
        // lease starting the day after the current one ends is a back-to-back
        // letting, not a double-let; any overlap is still refused.
        postingConflict(lease).ifPresent(m -> { throw new BusinessRuleViolationException(m); });

        unit.setStatus(UnitStatus.OCCUPIED);
        // The unit's holder and rent are those of the lease covering today (P2-5): a
        // lease that starts later — a renewal, a back-to-back letting — takes over on
        // its start date, through syncUnitHolders in the daily lease job. On a unit
        // nobody holds today the new lease names it at once, as before.
        List<Lease> candidates = new java.util.ArrayList<>(holdingLeases(unit.getId()));
        candidates.removeIf(other -> other.getId().equals(lease.getId()));
        candidates.add(lease);
        Lease holder = holderOn(candidates, LocalDate.now()).orElse(lease);
        applyHolder(unit, holder);
        unitRepository.save(unit);
    }

    /** The lease that holds the unit on {@code day}: of those covering it, the latest to start. */
    private static java.util.Optional<Lease> holderOn(List<Lease> leases, LocalDate day) {
        return leases.stream().filter(l -> covers(l, day))
                .max(java.util.Comparator.comparing(Lease::getStartDate,
                        java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
    }

    /**
     * F14-57: {@code unit.actualRent} is an annual figure — the property stats add
     * it up beside {@code expectedRent} as revenue at capacity vs actual. A lease's
     * {@code rentAmount} is the rent for its whole term, so it is annualised:
     * rent ÷ term days × 365, rounded to whole dirhams. A term with no usable dates
     * keeps the contract figure.
     */
    public static BigDecimal annualRent(Lease lease) {
        BigDecimal rent = lease.getCurrentRentAmount() != null ? lease.getCurrentRentAmount()
                : lease.getRentAmount() != null ? lease.getRentAmount() : BigDecimal.ZERO;
        if (lease.getStartDate() == null || lease.getEndDate() == null || lease.getEndDate().isBefore(lease.getStartDate())) {
            return rent;
        }
        long days = java.time.temporal.ChronoUnit.DAYS.between(lease.getStartDate(), lease.getEndDate()) + 1;
        return rent.multiply(BigDecimal.valueOf(365))
                .divide(BigDecimal.valueOf(days), 0, java.math.RoundingMode.HALF_UP);
    }

    /** Whether the unit's holder fields changed. */
    private static boolean applyHolder(Unit unit, Lease holder) {
        String name = holder.getRenter() != null ? holder.getRenter().getNameEn() : null;
        BigDecimal rent = annualRent(holder);
        boolean changed = !java.util.Objects.equals(name, unit.getCurrentTenantName())
                || unit.getActualRent() == null || unit.getActualRent().compareTo(rent) != 0
                || (unit.getStatus() != UnitStatus.OCCUPIED && unit.getStatus() != UnitStatus.MAINTENANCE);
        unit.setCurrentTenantName(name);
        unit.setActualRent(rent);
        if (unit.getStatus() != UnitStatus.MAINTENANCE) unit.setStatus(UnitStatus.OCCUPIED);
        return changed;
    }

    /**
     * The one rule for a leased unit's stored fields on {@code day} (R2 N-1), used
     * by the nightly sync, by a post and by a release:
     * <ul>
     *   <li>a lease covers the day (ACTIVE / NOTICE_GIVEN / RENEWED, or TERMINATED
     *       through its termination date): the latest-starting one is the holder —
     *       OCCUPIED, its renter and rent;</li>
     *   <li>none covers it but a posted lease starts later: the unit is reserved.
     *       There is no RESERVED unit status, so it keeps the lease flow's OCCUPIED
     *       marker with the incoming renter (the unit lists show RESERVED by date);</li>
     *   <li>neither: released — VACANT, no holder, no rent.</li>
     * </ul>
     * MAINTENANCE is never overwritten; the holder fields are still kept current.
     *
     * @return whether a stored field changed
     */
    private static boolean settleUnit(Unit unit, List<Lease> leases, LocalDate day) {
        java.util.Optional<Lease> holder = holderOn(leases, day);
        if (holder.isPresent()) {
            return applyHolder(unit, holder.get());
        }
        java.util.Optional<Lease> upcoming = leases.stream()
                .filter(l -> LIVE.contains(l.getStatus()) && l.getStartDate() != null && l.getStartDate().isAfter(day))
                .min(java.util.Comparator.comparing(Lease::getStartDate));
        if (upcoming.isPresent()) {
            return applyHolder(unit, upcoming.get());
        }
        boolean changed = unit.getCurrentTenantName() != null
                || (unit.getActualRent() != null && unit.getActualRent().signum() != 0)
                || unit.getStatus() == UnitStatus.OCCUPIED;
        unit.setCurrentTenantName(null);
        unit.setActualRent(BigDecimal.ZERO);
        if (unit.getStatus() != UnitStatus.MAINTENANCE) unit.setStatus(UnitStatus.VACANT);
        return changed;
    }

    /**
     * P2-5 / R2 N-1: the single source of truth for leased units' stored status,
     * holder and rent. Every unit a posted lease covers or reserves, and every unit
     * still stored as held (OCCUPIED or naming a renter), is settled by
     * {@link #settleUnit} for {@code day}: a renewal or back-to-back lease takes
     * over on its start date, and a unit whose lease ended — a termination dated
     * ahead, reached — is released the day after. Run nightly by
     * {@link LeaseExpirationJob}; idempotent; only changed units are saved.
     *
     * @return how many units changed
     */
    @Transactional
    public int syncUnitHolders(LocalDate day) {
        java.util.Map<UUID, Unit> units = new java.util.LinkedHashMap<>();
        java.util.Map<UUID, List<Lease>> byUnit = new java.util.HashMap<>();
        List<Lease> relevant = new java.util.ArrayList<>(leaseRepository.coveringOn(day));
        relevant.addAll(leaseRepository.upcomingAfter(day));
        for (Lease l : relevant) {
            // PR #359 R2: a credit addendum dated ahead takes effect in the stored
            // current rent (unit rent, dashboard) on its date.
            if (effectiveTerms != null && addendumRepository != null && addendumRepository.existsByLease_IdAndKind(
                    l.getId(), com.datagami.rentaxis.domain.entity.LeaseAddendum.KIND_CREDIT)) {
                BigDecimal now = effectiveTerms.currentRent(l);
                if (l.getCurrentRentAmount() == null || now.compareTo(l.getCurrentRentAmount()) != 0) {
                    l.setCurrentRentAmount(now);
                    leaseRepository.save(l);
                }
            }
            units.putIfAbsent(l.getUnit().getId(), l.getUnit());
            byUnit.computeIfAbsent(l.getUnit().getId(), k -> new java.util.ArrayList<>()).add(l);
        }
        for (Unit u : unitRepository.findStoredAsHeld()) {
            units.putIfAbsent(u.getId(), u);
        }
        int changed = 0;
        for (Unit unit : units.values()) {
            if (settleUnit(unit, byUnit.getOrDefault(unit.getId(), List.of()), day)) {
                unitRepository.save(unit);
                changed++;
            }
        }
        return changed;
    }

    /** Posted statuses that hold a unit for their term (F14-14); RENEWED keeps its term until its end. */
    private List<Lease> holdingLeases(UUID unitId) {
        List<Lease> out = new java.util.ArrayList<>(leaseRepository.findByUnitIdAndStatusIn(unitId, LIVE));
        out.addAll(leaseRepository.findByUnitIdAndStatusIn(unitId, EnumSet.of(LeaseStatus.RENEWED, LeaseStatus.ON_HOLD)));
        // P2-4: a lease terminated with a date still to come holds the unit through
        // that date (the renter is serving notice). One with no termination date on
        // record (legacy) is treated as ended.
        leaseRepository.findByUnitIdAndStatusIn(unitId, EnumSet.of(LeaseStatus.TERMINATED)).stream()
                .filter(l -> l.getTerminatedOn() != null)
                .forEach(out::add);
        return out;
    }

    /** The last day a lease holds its unit: the termination date when it was cut short. */
    private static LocalDate holdsUntil(Lease l) {
        // A holdover holds the unit until someone resolves it, whatever its end date said.
        if (l.getStatus() == LeaseStatus.ON_HOLD) return null;
        return l.getTerminatedOn() != null ? l.getTerminatedOn() : l.getEndDate();
    }

    private static boolean covers(Lease l, LocalDate day) {
        return (l.getStartDate() == null || !l.getStartDate().isAfter(day))
                && (holdsUntil(l) == null || !holdsUntil(l).isBefore(day));
    }

    /** Inclusive ranges; an open end overlaps everything on that side. */
    static boolean overlaps(LocalDate aStart, LocalDate aEnd, LocalDate bStart, LocalDate bEnd) {
        boolean aStartsAfterB = aStart != null && bEnd != null && aStart.isAfter(bEnd);
        boolean bStartsAfterA = bStart != null && aEnd != null && bStart.isAfter(aEnd);
        return !aStartsAfterB && !bStartsAfterA;
    }

    /**
     * The posted lease on this unit whose term overlaps {@code [start, end]}, other
     * than {@code selfId} and {@code predecessorId} (a renewal's own predecessor).
     */
    private java.util.Optional<Lease> overlappingLease(UUID unitId, LocalDate start, LocalDate end,
                                                       UUID selfId, UUID predecessorId) {
        return holdingLeases(unitId).stream()
                .filter(other -> !other.getId().equals(selfId) && !other.getId().equals(predecessorId))
                .filter(other -> overlaps(start, end, other.getStartDate(), holdsUntil(other)))
                .findFirst();
    }

    private static String describe(Lease other) {
        java.time.format.DateTimeFormatter dmy = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
        String who = other.getRenter() != null ? other.getRenter().getNameEn() : "another renter";
        return who + ", " + (other.getStartDate() == null ? "?" : other.getStartDate().format(dmy)) + " – "
                + (holdsUntil(other) == null ? "?" : holdsUntil(other).format(dmy));
    }

    /**
     * Why posting this lease would double-let its unit, if it would (F14-13/F14-14).
     * The post refuses with it; the dry run reports it, so the two cannot disagree.
     */
    @Transactional(readOnly = true)
    public java.util.Optional<String> postingConflict(Lease lease) {
        if (lease.getRenewedFromLeaseId() != null) {
            Lease predecessor = leaseRepository.findById(lease.getRenewedFromLeaseId()).orElse(null);
            java.util.Optional<String> early = renewalStartsTooEarly(predecessor, lease.getStartDate());
            if (early.isPresent()) return early;
        }
        if (lease.getUnit() == null) return java.util.Optional.empty();
        return overlapRefusal(lease, lease.getStartDate(), lease.getEndDate());
    }

    private java.util.Optional<String> overlapRefusal(Lease lease, LocalDate start, LocalDate end) {
        return overlappingLease(lease.getUnit().getId(), start, end, lease.getId(), lease.getRenewedFromLeaseId())
                .map(other -> "This unit already has an active lease for these dates (" + describe(other)
                        + "). Terminate it before activating another, or start this lease after it ends.");
    }

    /**
     * P2-1: an extension moves the end date forward, so it must not run into the
     * next lease on the unit (a back-to-back letting). Same refusal as draft and
     * post.
     */
    @Transactional(readOnly = true)
    public void requireExtensionFree(Lease lease, LocalDate newEnd) {
        if (lease.getUnit() == null) return;
        overlapRefusal(lease, lease.getStartDate(), newEnd)
                .ifPresent(m -> { throw new BusinessRuleViolationException(m); });
    }

    /**
     * Vacates the unit only when no other ACTIVE lease still holds it.
     *
     * <p>Termination used to vacate unconditionally, so ending the older of two
     * overlapping leases wiped the occupancy of the one still running — the unit
     * showed VACANT and became lettable a third time while a renter was living
     * in it. Overlaps should no longer be creatable, but production already
     * contains some, and this must not make those worse.
     */
    /**
     * Public door onto the same rule, for the one caller outside this class that
     * has to give a unit back: {@code ImportedLeaseReverter}, undoing a cut-over
     * import batch (spec §10.3). A re-import has to be able to create a lease on
     * that flat again without tripping {@code ux_leases_one_active_per_unit}, and a
     * second copy of "is anybody else living here" is how a unit comes to read
     * VACANT with a renter in it.
     */
    /**
     * F14-39: re-settle the lease's unit today — after an assignment the holder's
     * name on the unit is the incoming renter's. Same rule as the nightly sync.
     */
    @Transactional
    public void resettleUnitOf(Lease lease) {
        Unit unit = unitRepository.findByIdForUpdate(lease.getUnit().getId()).orElse(lease.getUnit());
        if (settleUnit(unit, holdingLeases(unit.getId()), LocalDate.now())) {
            unitRepository.save(unit);
        }
    }

    @Transactional
    public void releaseUnitIfNoOtherLiveLease(Lease lease) {
        releaseUnitIfNoOtherActiveLease(lease);
    }

    private void releaseUnitIfNoOtherActiveLease(Lease lease) {
        Unit unit = unitRepository.findByIdForUpdate(lease.getUnit().getId())
                .orElse(lease.getUnit());
        // R2 N-1: the same rule as the nightly sync. The lease being ended is judged
        // as it now stands (a termination dated ahead still holds the unit through
        // that date); the others as the database has them.
        List<Lease> candidates = new java.util.ArrayList<>(holdingLeases(unit.getId()));
        candidates.removeIf(other -> other.getId().equals(lease.getId()));
        if (lease.getStatus() == LeaseStatus.TERMINATED && lease.getTerminatedOn() != null) {
            candidates.add(lease);
        }
        if (settleUnit(unit, candidates, LocalDate.now())) {
            unitRepository.save(unit);
        }
    }

    /**
     * F14-35: a renewal starts no earlier than the day after the lease it renews
     * ends (its termination date when it was cut short). The overlap check leaves
     * the predecessor out on purpose — the sitting renter stays in the unit — so
     * without this an early renewal ran both leases over the same days and
     * recognised the rent twice. Back-to-back (predecessor end + 1) is allowed.
     * One message for draft, dry run and post.
     */
    static java.util.Optional<String> renewalStartsTooEarly(Lease predecessor, LocalDate renewalStart) {
        if (predecessor == null || renewalStart == null) return java.util.Optional.empty();
        if (predecessor.getStatus() == LeaseStatus.ON_HOLD && predecessor.getEndDate() != null) {
            // A holdover is one continuous tenancy: a renewal that started later would
            // leave the held-over days uncharged, an earlier one would charge them twice.
            LocalDate day = predecessor.getEndDate().plusDays(1);
            if (renewalStart.equals(day)) return java.util.Optional.empty();
            java.time.format.DateTimeFormatter dmy = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
            return java.util.Optional.of("This lease is on hold since " + day.format(dmy)
                    + ". Its renewal must start on " + day.format(dmy) + ", the day after the old term ended, so the"
                    + " held-over months are charged; this one starts on " + renewalStart.format(dmy) + ".");
        }
        LocalDate until = holdsUntil(predecessor);
        if (until == null || renewalStart.isAfter(until)) return java.util.Optional.empty();
        java.time.format.DateTimeFormatter dmy = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
        return java.util.Optional.of("A renewal must start after the lease it renews ends on " + until.format(dmy)
                + "; this one starts on " + renewalStart.format(dmy) + ". Start it on " + until.plusDays(1).format(dmy)
                + " or later, or terminate the current lease first.");
    }

    /**
     * A draft may be cut on a unit unless it is under maintenance or a posted lease
     * holds it for dates that overlap the draft's (F14-14): the next renter's
     * contract from the day after the current one ends is allowed. A renewal's own
     * predecessor never counts against it.
     */
    private void requireUnitFreeFor(Unit unit, LocalDate start, LocalDate end, UUID selfId, UUID predecessorId,
                                    String refusal) {
        if (unit.getStatus() == UnitStatus.MAINTENANCE) {
            throw new BusinessRuleViolationException(refusal + " It is under maintenance.");
        }
        java.util.Optional<Lease> other = overlappingLease(unit.getId(), start, end, selfId, predecessorId);
        if (other.isPresent()) {
            throw new BusinessRuleViolationException(refusal + " It is let for overlapping dates ("
                    + describe(other.get()) + ").");
        }
    }


    /**
     * The lease row, locked FOR UPDATE and tenant-checked — what a status
     * transition reads.
     *
     * <p>{@code findByIdForUpdate} is NOWAIT, so a contended row fails immediately
     * with "try again" rather than parking a connection behind another clerk's open
     * tab; the tenant check repeats {@link #findLeaseWithTenantCheck}'s because a
     * locking query is JPQL and must not be trusted to have been scoped for us.</p>
     *
     * <p><b>"Try again" has to be a 400, not a 500</b> (review M-6). NOWAIT raises a
     * {@code PessimisticLockingFailureException}, nothing handles that type, and
     * {@code giveNotice} therefore promised a clean refusal in its own comment while
     * delivering a server error — the very failure the lock was added to replace.
     * {@code RowLockedException} is the register's convention for exactly this and
     * is a {@code BusinessRuleViolationException}, so the HTTP answer is the 400 the
     * clerk can act on; its distinct type is what lets a webhook tell a transient
     * refusal from a deterministic one.</p>
     */
    private Lease lockLeaseForTransition(UUID leaseId) {
        Lease lease;
        try {
            lease = leaseRepository.findByIdForUpdate(leaseId)
                    .orElseThrow(() -> new NotFoundException("Lease not found"));
        } catch (PessimisticLockingFailureException e) {
            throw new RowLockedException(
                    "This lease is being updated by another request. Please try again.");
        }
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }
        return lease;
    }

    private Lease findLeaseWithTenantCheck(UUID id) {
        Lease lease = leaseRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }
        return lease;
    }

    /**
     * A monthly figure for display, derived rather than stored.
     *
     * <p>{@code Lease.monthlyRent} is gone; anywhere a monthly number is printed
     * (the contract PDF, the lease e-mails) it is the contract total spread over
     * the inclusive month count of the term. Callers must not re-derive it for
     * themselves: two call sites doing their own division is exactly how the
     * contract PDF and the cheque schedule came to disagree.</p>
     *
     * <p>Returns null when there is nothing to divide, so callers can fall back
     * to the total rather than print a zero.</p>
     */
    public static BigDecimal monthlyRentOf(Lease lease) {
        if (lease == null || lease.getRentAmount() == null
                || lease.getStartDate() == null || lease.getEndDate() == null) {
            return null;
        }
        long months = DateMath.monthsInclusive(lease.getStartDate(), lease.getEndDate());
        return lease.getRentAmount().divide(BigDecimal.valueOf(months), 2, RoundingMode.HALF_UP);
    }

    @Transactional
    public LeaseDTO createDraftLease(CreateLeaseDTO dto) {
        return createDraft(dto, null, false);
    }

    /**
     * The successor in a renewal chain: the same draft, told which contract it
     * replaces (spec §6.6).
     *
     * <p>It goes through {@link #createDraft} rather than building a lease of its
     * own, because a renewal is a lease in every respect that matters — the same
     * line validation, the same credit-account resolution, the same derived totals,
     * the same "Lease drafted" trail. A second creation path would be a second set
     * of defaults to keep in step, and the one that drifts is always the one used
     * once a year.</p>
     *
     * <p>Called by {@code LeaseRenewalService}, which owns the rules about
     * <em>whether</em> a lease may be renewed; this owns what the successor looks
     * like.</p>
     */
    @Transactional
    public LeaseDTO createRenewalDraft(CreateLeaseDTO dto, Lease predecessor, boolean carryDepositForward) {
        if (predecessor == null) {
            throw new IllegalArgumentException("A renewal needs the lease it renews");
        }
        return createDraft(dto, predecessor, carryDepositForward);
    }

    /**
     * PR #359 R1 P2-3: a successor (renewal or transfer) must be in the name of the
     * predecessor's current renter; after an assignment that is the new renter.
     */
    public static void requireSameRenter(Lease predecessor, UUID successorRenterId) {
        UUID current = predecessor.getRenter() == null ? null : predecessor.getRenter().getId();
        if (current != null && !current.equals(successorRenterId)) {
            throw new BusinessRuleViolationException("This contract continues a lease that now belongs to "
                    + predecessor.getRenter().getNameEn() + "; the new contract must be in that renter's name.",
                    "lease.successorRenterMismatch", java.util.Map.of("renter", predecessor.getRenter().getNameEn()));
        }
    }

    private LeaseDTO createDraft(CreateLeaseDTO dto, Lease predecessor, boolean carryDepositForward) {
        Unit unit = unitRepository.findById(dto.getUnitId())
                .orElseThrow(() -> new NotFoundException("Unit not found"));

        // A renewal of the unit's own sitting tenant is the one case where an
        // occupied unit is not an obstacle: the renter has not moved out, and
        // requiring the predecessor to be terminated first would mean vacating the
        // unit — which is a moment it is lettable to somebody else — in order to
        // keep letting it to the person living in it. Any other occupancy is still
        // refused, so a renewal cannot be used to slip a second lease onto a unit
        // a third contract holds.
        renewalStartsTooEarly(predecessor, dto.getStartDate())
                .ifPresent(m -> { throw new BusinessRuleViolationException(m); });
        requireUnitFreeFor(unit, dto.getStartDate(), dto.getEndDate(), null,
                predecessor != null ? predecessor.getId() : null, "Cannot create lease. Unit is not vacant.");

        Renter renter = renterRepository.findById(dto.getRenterId())
                .orElseThrow(() -> new NotFoundException("Renter not found"));
        if (predecessor != null) requireSameRenter(predecessor, renter.getId());

        Lease lease = new Lease();
        lease.setUnit(unit);
        lease.setRenter(renter);
        applyHeader(lease, dto, unit);
        lease.setStatus(LeaseStatus.DRAFT);
        if (predecessor != null) {
            lease.setRenewedFromLeaseId(predecessor.getId());
            // The chain's head is the first lease in it; a predecessor drafted
            // before chain_id existed has none, and is its own head.
            lease.setChainId(predecessor.getChainId() != null ? predecessor.getChainId() : predecessor.getId());
            lease.setCarryDepositForward(carryDepositForward);
        }

        Lease savedLease = leaseRepository.save(lease);

        // chain_id cannot be set in @PrePersist: the id it mirrors does not exist
        // until the insert has happened. A lease that is not a renewal is the head
        // of its own chain, so the first save is followed by this one.
        if (savedLease.getChainId() == null) {
            savedLease.setChainId(savedLease.getId());
            savedLease = leaseRepository.save(savedLease);
        }

        applyLines(savedLease, dto.getLines());
        syncDerivedTotals(savedLease);
        savedLease = leaseRepository.save(savedLease);

        // No cheques and no schedule here. What the renter will pay and when is a
        // separate decision from what the contract charges for, and is made
        // explicitly through POST /{id}/cheques (Task 5). Generating a plan as a
        // side effect of drafting is what produced schedules nobody had agreed to
        // and that an edit then silently replaced.

        recordEvent(savedLease, null, LeaseStatus.DRAFT,
                predecessor == null ? "Lease drafted" : "Lease drafted as a renewal of " + predecessor.getId());

        events.publishEvent(new EmailEvent(this,
                EmailEventType.LEASE_CREATED,
                savedLease.getTenantId(),
                buildLeasePayload(savedLease),
                "LEASE_CREATED:" + savedLease.getId()));

        // Break-it R2 F2: the DTO's version is what the wizard posts with, so it must
        // be the row's as committed — flushed, not the in-memory one a pending update
        // is about to bump.
        leaseRepository.flush();
        return mapToDTO(savedLease);
    }

    /**
     * Spec §2 (#52): the successor B of a unit transfer — the same renter on another
     * unit from the day after the move date, in A's chain, with the deposit carried
     * forward. Drafted like any lease (line validation, account resolution, derived
     * totals); {@code LeaseTransferService} owns whether A may be transferred.
     */
    @Transactional
    public LeaseDTO createTransferDraft(CreateLeaseDTO dto, Lease from, LocalDate moveDate) {
        if (from == null || moveDate == null) throw new IllegalArgumentException("A transfer needs its lease and move date");
        Unit unit = unitRepository.findById(dto.getUnitId())
                .filter(u -> from.getTenantId().equals(u.getTenantId()))
                .orElseThrow(() -> new NotFoundException("Unit not found"));
        requireUnitFreeFor(unit, dto.getStartDate(), dto.getEndDate(), null, null,
                "Cannot create lease. Unit is not vacant.");
        Lease lease = new Lease();
        lease.setUnit(unit);
        lease.setRenter(from.getRenter());
        applyHeader(lease, dto, unit);
        lease.setStatus(LeaseStatus.DRAFT);
        lease.setTransferredFromLeaseId(from.getId());
        lease.setTransferMoveDate(moveDate);
        lease.setChainId(from.getChainId() != null ? from.getChainId() : from.getId());
        lease.setCarryDepositForward(true);
        Lease saved = leaseRepository.save(lease);
        applyLines(saved, dto.getLines());
        syncDerivedTotals(saved);
        saved = leaseRepository.save(saved);
        recordEvent(saved, null, LeaseStatus.DRAFT, "Lease drafted as a transfer from " + unitLabel(from)
                + ", move date " + moveDate);
        return mapToDTO(saved);
    }

    /**
     * Spec §2: A ends on the move date because the renter moved to B — TERMINATED
     * through {@code t} (the unit is released after it), with no exit fee and no
     * termination notice to the renter, who has not left the landlord.
     */
    @Transactional
    public void markTransferredOut(Lease lease, LocalDate t, Lease successor, UUID tcrId) {
        leaseAccessPolicy.requireManageable(lease);
        LeaseStatus previous = lease.getStatus();
        lease.setStatus(LeaseStatus.TERMINATED);
        lease.setTerminatedOn(t);
        lease.clearNotRenewing();
        lease.setTerminationNotes("Transferred to " + unitLabel(successor));
        lease.setTerminationJournalId(tcrId);
        releaseUnitIfNoOtherActiveLease(lease);
        Lease saved = leaseRepository.save(lease);
        recordEvent(saved, previous, LeaseStatus.TERMINATED, "Transferred to " + unitLabel(successor) + " on " + t);
        try {
            unitListingService.syncAvailableFrom(saved.getUnit().getId(), null);
        } catch (Exception e) {
            // Non-critical, as on termination.
        }
    }

    /**
     * Break-it round 2 F2/F3: contract money carries the lease version the user saw.
     * {@code expected} null is an older client (mobile) and is accepted; any other
     * value must be the row's current version, else {@link
     * com.datagami.rentaxis.api.exception.ContractChangedException} (409).
     */
    public static void requireVersion(Lease lease, Long expected) {
        if (expected == null) return;
        if (!expected.equals(lease.getVersion())) {
            throw new com.datagami.rentaxis.api.exception.ContractChangedException();
        }
    }

    /**
     * Review A C1/M3 (break-it round 2): every write to a draft's money moves the
     * lease's version — including those that touch only its child rows (lease lines,
     * rent-free periods, the cheque grid) and so leave the leases row's own columns,
     * and with them {@code @Version}, where they were. A Post dialog or another tab
     * holding the old version is then refused (409 lease.changed) instead of posting
     * or overwriting figures its user never saw.
     *
     * <p>PESSIMISTIC_FORCE_INCREMENT issues the versioned UPDATE now (so it also takes
     * the row lock, and a writer that committed since the read fails with the usual
     * optimistic-lock 409) and sets the new version on the entity, so the response
     * mapped after the final flush carries the version the next write must name. A
     * dirty entity is updated again on flush, which moves the version once more — any
     * change is enough, the number itself means nothing.</p>
     */
    public void bumpVersion(Lease lease) {
        requireNotWithAccounts(lease);
        em.lock(lease, jakarta.persistence.LockModeType.PESSIMISTIC_FORCE_INCREMENT);
    }

    /** 409-style refusal code: the contract is with accounts, so its money cannot change. */
    public static final String CONTRACT_WITH_ACCOUNTS = "CONTRACT_WITH_ACCOUNTS";

    /**
     * Client answer #2: a contract waiting for accounts is the one accounts are checking
     * against the printed pack, so its money stays as submitted until accounts return it.
     * Every write to a draft's money passes {@link #bumpVersion}, which is why the guard is
     * there; the cheque grid's own writes ask it too.
     */
    public static void requireNotWithAccounts(Lease lease) {
        if (lease != null && lease.isWaitingForAccounts()) {
            throw new BusinessRuleViolationException(
                    "This contract is waiting for accounts. Ask accounts to return it to leasing before changing it.",
                    CONTRACT_WITH_ACCOUNTS, java.util.Map.of());
        }
    }

    /**
     * Client answer #2: the "Waiting for accounts" queue, oldest submission first, narrowed to
     * {@code propertyId} and, for a property manager, to their buildings.
     */
    @Transactional(readOnly = true)
    public Page<LeaseDTO> accountsQueue(UUID propertyId, UUID buildingId, Pageable pageable) {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null || leaseAccessPolicy.callerIsRenter()) {
            return new PageImpl<>(List.of(), pageable, 0);
        }
        List<UUID> visible = leaseAccessPolicy.visiblePropertyIds();
        boolean scoped = visible != null;
        if (scoped && visible.isEmpty()) {
            return new PageImpl<>(List.of(), pageable, 0);
        }
        return mapPage(leaseRepository.accountsQueue(tenantId, propertyId, buildingId, scoped,
                scoped ? visible : List.of(new UUID(0L, 0L)), pageable));
    }

    /** A note on the lease's history for an accounts-review move; the status does not change. */
    public void recordReviewEvent(Lease lease, String notes, UUID by) {
        recordEvent(lease, lease.getStatus(), lease.getStatus(), notes, by);
    }

    /**
     * An {@code If-Match} value as a lease version: {@code "7"}, {@code 7} or
     * {@code W/"7"}; null or {@code *} means "not checked".
     */
    public static Long versionFromIfMatch(String ifMatch) {
        if (ifMatch == null) return null;
        String v = ifMatch.trim();
        if (v.isEmpty() || v.equals("*")) return null;
        if (v.startsWith("W/")) v = v.substring(2);
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
        try {
            return Long.valueOf(v.trim());
        } catch (NumberFormatException e) {
            throw new BusinessRuleViolationException("If-Match must be the lease version the screen loaded.");
        }
    }

    private static String unitLabel(Lease lease) {
        return lease.getUnit() != null && lease.getUnit().getUnitNumber() != null
                ? lease.getUnit().getUnitNumber() : String.valueOf(lease.getId());
    }

    @Transactional
    public LeaseDTO updateDraftLease(UUID leaseId, CreateLeaseDTO dto) {
        Lease lease = findLeaseWithTenantCheck(leaseId);

        if (lease.getStatus() != LeaseStatus.DRAFT) {
            throw new BusinessRuleViolationException("Only DRAFT leases can be edited");
        }
        // Break-it R2 F3: the form is applied whole, so a stale one would silently
        // revert another tab's rent. A change that commits after this check is caught
        // by the row's @Version when this edit flushes.
        requireVersion(lease, dto.getVersion());
        // Review A C1: a fee/VAT/discount-only edit rewrites lease_lines and leaves the
        // leases row's own columns alone, so @Version would not move on its own.
        bumpVersion(lease);
        // QA-14: what the draft cheque grid was cut from, before this edit touches it.
        String chequeBasisBefore = chequeBasis(lease);

        // F14-58: an edit is judged like the draft it replaces — the renewal must
        // start after its predecessor, and the unit must be free for the (possibly
        // new) dates, whether or not the unit changed. Same messages as create/post.
        LocalDate newStart = dto.getStartDate() != null ? dto.getStartDate() : lease.getStartDate();
        LocalDate newEnd = dto.getEndDate() != null ? dto.getEndDate() : lease.getEndDate();
        if (lease.getRenewedFromLeaseId() != null) {
            leaseRepository.findById(lease.getRenewedFromLeaseId())
                    .flatMap(p -> renewalStartsTooEarly(p, newStart))
                    .ifPresent(m -> { throw new BusinessRuleViolationException(m); });
        }
        boolean unitChanged = !lease.getUnit().getId().equals(dto.getUnitId());
        Unit targetUnit = unitChanged
                ? unitRepository.findById(dto.getUnitId()).orElseThrow(() -> new NotFoundException("Unit not found"))
                : lease.getUnit();
        requireUnitFreeFor(targetUnit, newStart, newEnd, lease.getId(), lease.getRenewedFromLeaseId(),
                unitChanged ? "Cannot assign lease. Unit is not vacant." : "Cannot update lease. Unit is not vacant.");
        if (unitChanged) lease.setUnit(targetUnit);

        // PR #359 R1 P2-3: a renewal or transfer continues its predecessor's renter.
        UUID predecessorId = lease.predecessorId();
        if (predecessorId != null && dto.getRenterId() != null) {
            leaseRepository.findByIdScopedToTenant(predecessorId).ifPresent(p -> requireSameRenter(p, dto.getRenterId()));
        }
        // If renter changed
        if (!lease.getRenter().getId().equals(dto.getRenterId())) {
            Renter renter = renterRepository.findById(dto.getRenterId())
                    .orElseThrow(() -> new NotFoundException("Renter not found"));
            lease.setRenter(renter);
        }

        // Final review I1: a renewal's successor is held to the rental index cap it was renewed under.
        if (renewalIndex != null && lease.getRenewedFromLeaseId() != null) {
            renewalIndex.checkDraftEdit(lease, dto.getLines(), newStart, newEnd, dto.getIndexOverrideReason());
        }

        applyHeader(lease, dto, lease.getUnit());
        Lease savedLease = leaseRepository.save(lease);

        applyLines(savedLease, dto.getLines());
        syncDerivedTotals(savedLease);
        savedLease = leaseRepository.save(savedLease);

        // The lines are what the cheques were cut from, so a DRAFT cheque
        // schedule built against the previous amounts is now wrong in a way
        // nothing downstream would notice — the register would happily bank
        // instalments that no longer sum to the contract. Drop them and let the
        // user regenerate. Only DRAFT ones: a cheque that has been registered
        // belongs to a lease that is no longer editable anyway.
        // QA-14: only when something the grid was cut from changed. A save that
        // leaves the money alone (ledger, narration, Ejari, grace) keeps the
        // cheque numbers and banks the user typed.
        if (!chequeBasisBefore.equals(chequeBasis(savedLease))) {
            deleteDraftCheques(savedLease.getId());
        }

        recordEvent(savedLease, LeaseStatus.DRAFT, LeaseStatus.DRAFT, "Lease updated");

        // The version the editor saves with next time: the row's once flushed.
        leaseRepository.flush();
        return mapToDTO(savedLease);
    }

    /**
     * QA-14: everything a draft cheque grid is generated from: the parties, the
     * term and schedule, the payment methods, and each line's charge, amounts,
     * VAT and period. Ledgers, narrations, Ejari and grace are not in it: changing
     * them leaves every cheque's date and amount as they were.
     */
    private String chequeBasis(Lease lease) {
        StringBuilder sb = new StringBuilder()
                .append(lease.getUnit() == null ? null : lease.getUnit().getId()).append('|')
                .append(lease.getRenter() == null ? null : lease.getRenter().getId()).append('|')
                .append(lease.getStartDate()).append('|').append(lease.getEndDate()).append('|')
                .append(lease.getContractDate()).append('|').append(lease.getPaymentTerms()).append('|')
                .append(lease.getFirstDueDate()).append('|').append(lease.getInstallmentDistribution()).append('|')
                .append(lease.getPaymentMethod()).append('|').append(lease.getDepositPaymentMethod()).append('|')
                .append(lease.isRentVatApplicable());
        for (LeaseLine line : leaseLineRepository.findByLease_IdOrderBySeqNoAsc(lease.getId())) {
            sb.append('#').append(line.getChargeType() == null ? null : line.getChargeType().getId())
                    .append('|').append(plain(line.getGrossAmount()))
                    .append('|').append(plain(line.getDiscountAmount()))
                    .append('|').append(plain(line.getRentFreeAmount()))
                    .append('|').append(line.isVatApplicable())
                    .append('|').append(line.getPeriodStart()).append('|').append(line.getPeriodEnd());
        }
        return sb.toString();
    }

    private static String plain(java.math.BigDecimal v) {
        return v == null ? "null" : v.stripTrailingZeros().toPlainString();
    }

    /** Lazy: the renewal service depends on this one. Null in the unit tests' hand-built service. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @Lazy
    private com.datagami.rentaxis.core.service.lease.LeaseRenewalService renewalIndex;

    // ---- lines ---------------------------------------------------------------

    /**
     * Replace the lease's lines with {@code inputs} (delete-then-insert).
     *
     * <p>Public because the portfolio import builds a lease outside the draft
     * wizard and still has to go through the same validation and the same default
     * credit-account resolution — a second implementation of this is how two
     * import paths end up charging to different accounts.</p>
     *
     * <p>A line whose charge type has no account mapped for its role is left with
     * a null {@code creditAccount} rather than refused. The gap is real but it is
     * the accountant's to close, and reporting it when someone drafts a lease
     * blocks work on a problem they usually cannot fix; the posting guard (Task 6)
     * names every unmapped role at the point it actually matters.</p>
     */
    @Transactional
    public void applyLines(Lease lease, List<LeaseLineInput> inputs) {
        replaceLines(lease, inputs, false);
    }

    /**
     * {@link #applyLines} for an amendment of a posted lease: the one path that
     * re-sends lines an addendum charged, and so the one path that may carry an
     * {@code addendumId} back in. Without it the re-inserted line loses its tie
     * and a later renewal copies the addendum's part-term charge onto a new year.
     *
     * <p>The id arrives from the client, so each one must name an addendum of
     * <em>this</em> lease — checked before anything is deleted.</p>
     */
    @Transactional
    public void applyAmendedLines(Lease lease, List<LeaseLineInput> inputs) {
        replaceLines(lease, inputs, true);
    }

    private void replaceLines(Lease lease, List<LeaseLineInput> inputs, boolean mayNameAddendum) {
        if (inputs == null || inputs.isEmpty()) {
            throw new BusinessRuleViolationException("At least one line is required");
        }
        requireAddendaAllowed(lease, inputs, mayNameAddendum, 0);

        // #369 R1-P3-1: an addendum's line keeps the recognition rule it was written
        // under across the delete and re-insert (a post-go-live addendum on a cut-over
        // lease is new-rule; an older one stays as it was stamped). Keyed by addendum and
        // charge type; a re-sent addendum line with no earlier stamp takes the new-lease rule.
        java.util.Map<String, com.datagami.rentaxis.domain.entity.enums.ChargeRecognition> addendumStamps =
                new java.util.HashMap<>();
        for (LeaseLine old : leaseLineRepository.findByLease_IdOrderBySeqNoAsc(lease.getId())) {
            if (old.getAddendumId() != null && old.getChargeType() != null && old.getPostedRecognition() != null) {
                addendumStamps.putIfAbsent(old.getAddendumId() + "|" + old.getChargeType().getId(), old.getPostedRecognition());
            }
        }

        leaseLineRepository.deleteByLease_Id(lease.getId());
        leaseLineRepository.flush();

        insertLines(lease, inputs, 0, addendumStamps);
        // Spec §4b: the lease's rent-free periods outlive a re-sent set of lines.
        applyRentFree(lease);
    }

    // ---- rent-free periods (spec 2026-09-24 §4b) -------------------------------

    private com.datagami.rentaxis.domain.repository.LeaseRentFreePeriodRepository rentFreePeriods;

    /** Setter-injected so the unit tests' hand-built service needs no new argument. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setRentFreePeriods(com.datagami.rentaxis.domain.repository.LeaseRentFreePeriodRepository repo) {
        this.rentFreePeriods = repo;
    }

    /** The lease's rent-free periods, oldest first; empty when there are none. */
    @Transactional(readOnly = true)
    public List<com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod> rentFreePeriodsOf(UUID leaseId) {
        return rentFreePeriods == null ? List.of() : rentFreePeriods.findByLease_IdOrderByFromDateAsc(leaseId);
    }

    // ---- meeting / ticket detach on withdrawal (break-it round 2 M9) -----------

    private MeetingRepository meetingRepository;
    private MaintenanceTicketRepository maintenanceTicketRepository;

    /** Setter-injected so the unit tests' hand-built service needs no new argument. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setMeetingRepository(MeetingRepository repo) {
        this.meetingRepository = repo;
    }

    /** Setter-injected so the unit tests' hand-built service needs no new argument. */
    @org.springframework.beans.factory.annotation.Autowired
    public void setMaintenanceTicketRepository(MaintenanceTicketRepository repo) {
        this.maintenanceTicketRepository = repo;
    }

    /**
     * {@code meetings.lease_id} ({@code fk_meeting_lease}) and
     * {@code maintenance_tickets.lease_id} ({@code fk_ticket_lease}) have no ON DELETE,
     * and a renter (or a manager) may point either at a PENDING_SIGNATURE renewal —
     * both clients only offer ACTIVE leases, but the API does not enforce that
     * (break-it round 2 M9). Left alone, that FK makes the *predecessor* lease
     * untermin­able once the renewal is withdrawn, and the renewal itself cannot be
     * deleted either.
     *
     * <p>When the lease being removed is a renewal ({@code renewedFromLeaseId} set),
     * its meetings/tickets are repointed to the predecessor: that lease is still
     * there (a termination only changes its status) and is exactly what the
     * meeting/ticket is now about — the renter's one ongoing tenancy. A plain
     * DRAFT with no predecessor has nothing sensible to repoint to, so its
     * meetings/tickets are simply detached (lease set to null); the row stays
     * visible under its property/unit and reporter.</p>
     */
    private void detachLeaseReferences(UUID leaseId, UUID predecessorLeaseId) {
        Lease predecessor = predecessorLeaseId == null ? null
                : leaseRepository.findById(predecessorLeaseId).orElse(null);
        if (meetingRepository != null) {
            for (Meeting m : meetingRepository.findByLease_Id(leaseId)) {
                m.setLease(predecessor);
                meetingRepository.save(m);
            }
        }
        if (maintenanceTicketRepository != null) {
            for (MaintenanceTicket t : maintenanceTicketRepository.findByLease_Id(leaseId)) {
                t.setLease(predecessor);
                maintenanceTicketRepository.save(t);
            }
        }
    }

    /**
     * Sim r22 S22-02 / r23 S23-01: the end of the term the contract's own undated lines were
     * charged for. {@code extend} records the end date it moved away from in
     * {@code leases.original_end_date} (changeset 182) the first time a lease is extended;
     * nothing is inferred from line dates, because a contract's own lines may be dated in
     * steps (stepped rent, a fee from month 3). Never extended, it is the lease's end date.
     */
    public static LocalDate originalTermEnd(Lease lease) {
        return lease.getOriginalEndDate() != null ? lease.getOriginalEndDate() : lease.getEndDate();
    }

    /**
     * The contract's own RENT line: a RENT line no addendum charged, dated from the
     * lease's start (or undated). Extension and addendum rent lines are not it.
     */
    public static LeaseLine contractRentLine(Lease lease, List<LeaseLine> lines) {
        return lines.stream()
                .filter(l -> l.getChargeType() != null && l.getChargeType().getBehaviour() == ChargeBehaviour.RENT)
                .filter(l -> l.getAddendumId() == null)
                .filter(l -> l.getPeriodStart() == null || lease.getStartDate() == null
                        || !l.getPeriodStart().isAfter(lease.getStartDate()))
                .findFirst().orElse(null);
    }

    /**
     * One window's concession: its override, else headline × free days ÷ term days,
     * to the fil (spec §4b pricing).
     */
    public static BigDecimal concessionOf(com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod p,
                                          BigDecimal headline, long termDays) {
        if (p.getConcessionOverride() != null) return p.getConcessionOverride().setScale(2, java.math.RoundingMode.HALF_UP);
        long days = ChronoUnit.DAYS.between(p.getFromDate(), p.getToDate()) + 1;
        return headline.multiply(BigDecimal.valueOf(days))
                .divide(BigDecimal.valueOf(termDays), 2, java.math.RoundingMode.HALF_UP);
    }

    /**
     * Put the rent-free concession on the contract's RENT line: {@code net =
     * gross − discount − concession}, every other line carrying none. Called after
     * every re-write of the lines and after the periods change. Refuses a period
     * outside the term, overlapping periods, a free window covering the whole term,
     * or a concession larger than the rent.
     */
    @Transactional
    public void applyRentFree(Lease lease) {
        if (rentFreePeriods == null) return;
        List<com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod> periods =
                rentFreePeriods.findByLease_IdOrderByFromDateAsc(lease.getId());
        List<LeaseLine> lines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(lease.getId());
        LeaseLine rent = contractRentLine(lease, lines);
        BigDecimal concession = BigDecimal.ZERO;
        if (!periods.isEmpty()) {
            requireRentFreePeriodsValid(lease, periods);
            if (rent == null) {
                throw new BusinessRuleViolationException(
                        "A rent-free period needs the contract's rent line; add the rent first.");
            }
            long termDays = rentWindowDays(lease, rent);
            for (var p : periods) concession = concession.add(concessionOf(p, rent.getGrossAmount(), termDays));
        }
        for (LeaseLine line : lines) {
            BigDecimal want = line == rent ? concession : BigDecimal.ZERO;
            BigDecimal have = line.getRentFreeAmount() == null ? BigDecimal.ZERO : line.getRentFreeAmount();
            if (have.compareTo(want) == 0) continue;
            BigDecimal net = line.getGrossAmount().subtract(nonNull(line.getDiscountAmount())).subtract(want);
            if (net.signum() < 0) {
                throw new BusinessRuleViolationException("The rent-free concession " + want
                        + " is more than the rent after discount (" + line.getGrossAmount().subtract(nonNull(line.getDiscountAmount())) + ").");
            }
            line.setRentFreeAmount(want);
            line.setNetAmount(net);
            leaseLineRepository.save(line);
        }
        leaseLineRepository.flush();
    }

    /**
     * PR #358 R1 P2-2: the days the contract's RENT line covers — its own window,
     * else the lease term. An extension moves the lease's end but never this line's
     * window, so a computed concession is not diluted by the extension's days.
     */
    public static long rentWindowDays(Lease lease, LeaseLine rent) {
        LocalDate from = rent != null && rent.getPeriodStart() != null ? rent.getPeriodStart() : lease.getStartDate();
        LocalDate to = rent != null && rent.getPeriodEnd() != null ? rent.getPeriodEnd() : lease.getEndDate();
        return ChronoUnit.DAYS.between(from, to) + 1;
    }

    /**
     * PR #358 R1 P2-2: at posting, each computed concession is frozen as the
     * period's own figure. After that an amend or an extension re-applies exactly
     * what the contract said; nothing re-derives it from a changed rent or term.
     */
    @Transactional
    public void freezeRentFree(Lease lease) {
        if (rentFreePeriods == null) return;
        List<com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod> periods =
                rentFreePeriods.findByLease_IdOrderByFromDateAsc(lease.getId());
        if (periods.isEmpty()) return;
        List<LeaseLine> lines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(lease.getId());
        LeaseLine rent = contractRentLine(lease, lines);
        if (rent == null) return;
        long termDays = rentWindowDays(lease, rent);
        for (var p : periods) {
            if (p.getConcessionOverride() == null) {
                p.setConcessionOverride(concessionOf(p, rent.getGrossAmount(), termDays));
                rentFreePeriods.save(p);
            }
        }
    }

    /** Inside the term, not overlapping, and not the whole term (spec §4b rules). */
    public static void requireRentFreePeriodsValid(Lease lease,
                                                   List<com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod> periods) {
        LocalDate start = lease.getStartDate();
        LocalDate end = lease.getEndDate();
        long free = 0;
        LocalDate previousEnd = null;
        List<com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod> sorted = periods.stream()
                .sorted(java.util.Comparator.comparing(com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod::getFromDate))
                .toList();
        for (var p : sorted) {
            if (p.getFromDate() == null || p.getToDate() == null || p.getToDate().isBefore(p.getFromDate())) {
                throw new BusinessRuleViolationException("A rent-free period needs a start and an end on or after it.");
            }
            if (start == null || end == null || p.getFromDate().isBefore(start) || p.getToDate().isAfter(end)) {
                throw new BusinessRuleViolationException("The rent-free period " + p.getFromDate() + " to " + p.getToDate()
                        + " is outside the lease term (" + start + " to " + end + ").");
            }
            if (previousEnd != null && !p.getFromDate().isAfter(previousEnd)) {
                throw new BusinessRuleViolationException("Rent-free periods cannot overlap (" + p.getFromDate() + ").");
            }
            previousEnd = p.getToDate();
            free += ChronoUnit.DAYS.between(p.getFromDate(), p.getToDate()) + 1;
        }
        if (start != null && end != null && free >= ChronoUnit.DAYS.between(start, end) + 1) {
            throw new BusinessRuleViolationException("A rent-free period cannot cover the whole term; at least one day must be charged.");
        }
    }

    /**
     * Refuses an {@code addendumId} on a path that may not set one, and on the
     * amend path one that does not belong to this lease. Only an addendum ties a
     * new line to itself (it sets the id after writing); an amend merely keeps an
     * existing tie.
     */
    private void requireAddendaAllowed(Lease lease, List<LeaseLineInput> inputs, boolean mayNameAddendum,
                                       int startingSeq) {
        int seqNo = startingSeq;
        for (LeaseLineInput in : inputs) {
            seqNo++;
            if (in == null || in.addendumId() == null) {
                continue;
            }
            if (!mayNameAddendum) {
                throw new BusinessRuleViolationException("Line " + seqNo
                        + " names an addendum; only an amend may name an addendum on a line");
            }
            if (leaseAddendumRepository.findByIdAndLease_Id(in.addendumId(), lease.getId()).isEmpty()) {
                throw new BusinessRuleViolationException("Line " + seqNo
                        + " names an addendum that is not on this lease");
            }
        }
    }

    /**
     * Add lines to a lease <em>without</em> disturbing the ones already on it,
     * numbering them on from the last existing position (spec §6.7).
     *
     * <p>{@link #applyLines} cannot serve here and the difference is not stylistic.
     * A lease that is being extended is already posted: its existing lines are what
     * the original {@code TCO} was raised from, and the whole point of an additive
     * extension is that the original entry is never reversed. Deleting and
     * re-inserting the lines would orphan that journal from the rows it describes
     * — same amounts, new ids, and nothing to tie a segment or a recognition row
     * back to.</p>
     *
     * <p>Everything else is identical: the same charge-type lookup, the same
     * amount rules, the same credit-account resolution and the same RENT-period
     * defaults. Callers that need a particular period (an extension does — its
     * rent covers the new window, not the whole term) say so on the input.</p>
     *
     * @return the rows just written, in position order, so the caller can post
     *         against exactly these and name them in its event.
     */
    @Transactional
    public List<LeaseLine> appendLines(Lease lease, List<LeaseLineInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            throw new BusinessRuleViolationException("At least one line is required");
        }
        int lastSeq = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(lease.getId()).stream()
                .mapToInt(LeaseLine::getSeqNo).max().orElse(0);
        requireAddendaAllowed(lease, inputs, false, lastSeq);
        return insertLines(lease, inputs, lastSeq);
    }

    /**
     * The shared body of {@link #applyLines} and {@link #appendLines}: validate
     * each input, resolve its charge type and credit account, write the row.
     *
     * @param startingSeq the position the first new line follows — 0 for a
     *                    replacement, the last existing position for an append.
     */
    private List<LeaseLine> insertLines(Lease lease, List<LeaseLineInput> inputs, int startingSeq) {
        return insertLines(lease, inputs, startingSeq, java.util.Map.of());
    }

    private List<LeaseLine> insertLines(Lease lease, List<LeaseLineInput> inputs, int startingSeq,
            java.util.Map<String, com.datagami.rentaxis.domain.entity.enums.ChargeRecognition> addendumStamps) {
        UUID propertyId = lease.getUnit() != null && lease.getUnit().getProperty() != null
                ? lease.getUnit().getProperty().getId() : null;

        List<LeaseLine> written = new java.util.ArrayList<>(inputs.size());
        int seqNo = startingSeq;
        for (LeaseLineInput in : inputs) {
            seqNo++;
            ChargeType type = resolveChargeType(in, seqNo);
            if (!type.isActive()) {
                throw new BusinessRuleViolationException(
                        "Charge type " + type.getCode() + " is no longer active and cannot be charged");
            }

            BigDecimal gross = nonNull(in.grossAmount());
            BigDecimal discount = nonNull(in.discountAmount());
            if (gross.signum() < 0) {
                throw new BusinessRuleViolationException("Line " + seqNo + " (" + type.getCode()
                        + "): amount cannot be negative");
            }
            if (discount.signum() < 0) {
                throw new BusinessRuleViolationException("Line " + seqNo + " (" + type.getCode()
                        + "): discount cannot be negative");
            }
            // A discount larger than the gross would make net negative — a line
            // that pays the renter. ck_lease_lines_net refuses it at the database
            // too; this is the version with a sentence attached.
            if (discount.compareTo(gross) > 0) {
                throw new BusinessRuleViolationException("Line " + seqNo + " (" + type.getCode()
                        + "): discount cannot exceed the gross amount");
            }

            LeaseLine line = new LeaseLine();
            line.setLease(lease);
            line.setTenantId(lease.getTenantId());
            line.setSeqNo(seqNo);
            line.setChargeType(type);
            line.setGrossAmount(gross);
            line.setDiscountAmount(discount);
            line.setNetAmount(gross.subtract(discount));
            line.setNarration(in.narration());
            // Validated by requireAddendaAllowed before this point: null except on
            // an amend, where it names an addendum of this very lease.
            line.setAddendumId(in.addendumId());
            if (in.addendumId() != null && lease.getPostedAt() != null) {
                // #369 R1-P3-1: set before the save, so @PrePersist does not stamp the
                // lease's (legacy, on a cut-over) rule over it.
                line.setPostedRecognition(addendumStamps.getOrDefault(in.addendumId() + "|" + type.getId(),
                        LeaseLine.postingRecognition(null, type)));
            }
            line.setVatApplicable(vatApplicableFor(in, type, lease.isRentVatApplicable()));
            line.setCreditAccount(resolveCreditAccount(in, type, propertyId, seqNo));

            // Rent covers the term unless the caller says otherwise — a stub
            // period on a rent line is what breaks per-day recognition later.
            if (type.getBehaviour() == ChargeBehaviour.RENT) {
                line.setPeriodStart(in.periodStart() != null ? in.periodStart() : lease.getStartDate());
                line.setPeriodEnd(in.periodEnd() != null ? in.periodEnd() : lease.getEndDate());
            } else {
                line.setPeriodStart(in.periodStart());
                line.setPeriodEnd(in.periodEnd());
            }

            written.add(leaseLineRepository.save(line));
        }
        leaseLineRepository.flush();
        return List.copyOf(written);
    }

    /**
     * A line's VAT flag when the caller does not say (#54). An explicit
     * {@code vatApplicable} on the input always wins. Otherwise a RENT line
     * follows the lease header's {@code rentVatApplicable} — "Rent carries VAT"
     * is a property of this contract (a commercial tenancy), which the charge
     * type's catalogue default cannot know — and any other line takes the charge
     * type's default. A DEPOSIT line may come out flagged here, but
     * {@code LeaseVat} never taxes one whatever its flag says.
     *
     * <p>Shared with {@code AdditionalCharges.valueOf} so the figure the cheques
     * must cover is computed with the same flag the written line will carry.</p>
     */
    public static boolean vatApplicableFor(LeaseLineInput in, ChargeType type, boolean rentVatApplicable) {
        if (in.vatApplicable() != null) {
            return in.vatApplicable();
        }
        return type.getBehaviour() == ChargeBehaviour.RENT ? rentVatApplicable : type.isVatApplicableDefault();
    }

    /**
     * The charge type a line input names, resolved exactly as {@link #applyLines}
     * resolves it — same lookup, same refusal wording.
     *
     * <p>Exposed for callers that have to know what a line <em>is</em> before they
     * are willing to write it. An extension refuses a DEPOSIT line and needs the
     * behaviour to say so, and it has to say so before it appends anything, so that
     * a rejected request leaves no half-built extension behind. Resolving it a
     * second time inside {@code insertLines} costs a cached lookup; a second copy
     * of the lookup would cost a divergent error message.</p>
     */
    @Transactional(readOnly = true)
    public ChargeType chargeTypeOf(LeaseLineInput in, int seqNo) {
        return resolveChargeType(in, seqNo);
    }

    private ChargeType resolveChargeType(LeaseLineInput in, int seqNo) {
        if (in.chargeTypeId() != null) {
            return chargeTypeRepository.findById(in.chargeTypeId())
                    .orElseThrow(() -> new BusinessRuleViolationException(
                            "Line " + seqNo + ": unknown charge type " + in.chargeTypeId()));
        }
        String code = in.chargeTypeCode();
        if (code == null || code.isBlank()) {
            throw new BusinessRuleViolationException(
                    "Line " + seqNo + ": a charge type id or code is required");
        }
        return chargeTypeRepository.findByCode(code.trim())
                .orElseThrow(() -> new BusinessRuleViolationException(
                        "Line " + seqNo + ": unknown charge type " + code));
    }

    /**
     * The leaf this line credits: the caller's override if given, else the
     * charge type's role resolved against the property.
     *
     * <p>An override is validated against the same rule the charge type itself
     * had to satisfy. Without that, "credit account" is a free-text pointer into
     * the chart: an ADMIN_FEE line aimed at the property's bank leaf produces an
     * entry that still balances — it credits the asset the line was supposed to
     * debit, nets the receivable to nothing, and looks paid the moment it posts.
     * A group account has no balance of its own to post to, and an inactive one
     * is a leaf the accountant has retired. All three are refused here rather
     * than discovered at posting time, because here the request body is still in
     * hand and the message can name the line.</p>
     */
    private Account resolveCreditAccount(LeaseLineInput in, ChargeType type, UUID propertyId, int seqNo) {
        boolean passThrough = type.getBehaviour() == ChargeBehaviour.FEE
                && type.getRecognition() == com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.PASS_THROUGH;
        if (in.creditAccountId() != null) {
            String where = "Line " + seqNo + " (" + type.getCode() + "): credit account ";
            // A 400, not a 404: the id came from the request body, and the
            // resource being created is the lease, not the account.
            Account account = accountRepository.findById(in.creditAccountId())
                    .orElseThrow(() -> new BusinessRuleViolationException(
                            where + in.creditAccountId() + " does not exist"));
            if (account.isGroup()) {
                throw new BusinessRuleViolationException(
                        where + account.getCode() + " is a group account");
            }
            if (!account.isActive()) {
                throw new BusinessRuleViolationException(
                        where + account.getCode() + " is inactive");
            }
            if (passThrough) {
                // F14-18: a utility recovered at cost is never income — an expense
                // leaf it offsets, or a liability it is held in until paid over.
                if (account.getAccountType() != AccountType.EXPENSE && account.getAccountType() != AccountType.LIABILITY) {
                    throw new BusinessRuleViolationException(where + account.getCode()
                            + " must be an EXPENSE or LIABILITY account: " + type.getCode()
                            + " is recovered at cost, not income");
                }
                return account;
            }
            AccountType expected = ChargeTypeService.expectedTypeFor(type.getRole());
            if (expected == null) {
                // The role is outside ChargeTypeService's allow-list, so there is
                // no account type it could legitimately credit. Treating that as
                // "no constraint" let an explicit creditAccountId post a line to a
                // receivable, a bank or output VAT — the very roles the allow-list
                // exists to keep off the credit side.
                throw new BusinessRuleViolationException(
                        "Role " + type.getRole() + " cannot be credited by a charge type");
            }
            if (account.getAccountType() != expected) {
                throw new BusinessRuleViolationException(
                        where + account.getCode() + " must be an " + expected + " account");
            }
            return account;
        }
        return defaultCreditAccount(type, propertyId);
    }

    /**
     * QA-13: the account {@link #defaultCreditAccount} would give a line of
     * {@code type} on {@code propertyId} now — for the post, which re-resolves a
     * draft line saved before the property had its accounts. Null when nothing is
     * mapped yet, and null when the mapped account is not of the type an explicit
     * pick would have to be (the post then refuses as before). Never throws.
     */
    public Account defaultCreditAccountFor(ChargeType type, UUID propertyId) {
        if (type == null) {
            return null;
        }
        Account account = defaultCreditAccount(type, propertyId);
        if (account == null || account.isGroup() || !account.isActive()) {
            return null;
        }
        boolean passThrough = type.getBehaviour() == ChargeBehaviour.FEE
                && type.getRecognition() == com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.PASS_THROUGH;
        if (passThrough) {
            return account.getAccountType() == AccountType.EXPENSE || account.getAccountType() == AccountType.LIABILITY
                    ? account : null;
        }
        AccountType expected = ChargeTypeService.expectedTypeFor(type.getRole());
        return expected != null && account.getAccountType() == expected ? account : null;
    }

    /**
     * The account a line of {@code type} is credited to on {@code propertyId} when the
     * user picks none. A null account is deliberate: see applyLines' note. The line
     * stays unmapped and the posting guard reports it.
     */
    private Account defaultCreditAccount(ChargeType type, UUID propertyId) {
        // resolveOrNull, not resolve-in-a-try/catch: AccountResolver is proxied, so
        // an UnmappedAccountRoleException thrown out of resolve() marks this
        // transaction rollback-only on its way through the interceptor, and the
        // catch block here would not undo that. The draft would then "succeed" and
        // the commit would fail with "Transaction silently rolled back".
        if (type.getBehaviour() == ChargeBehaviour.FEE
                && type.getRecognition() == com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.PASS_THROUGH) {
            // F14-18: the property's Utilities expense leaf — the same account a
            // settlement's utility arrears pass through (F14-37).
            return accountRepository.findUtilitiesLeaves(propertyId).stream().findFirst().orElse(null);
        }
        return accountResolver.resolveOrNull(type.getRole(), propertyId);
    }

    /**
     * Client request (2026-10-28): per active charge type, the account
     * {@link #defaultCreditAccount} gives a line on this property — so the New
     * Contract grid fills its Ledger column as soon as the Particulars is chosen,
     * rather than after the draft is saved. A type nothing is mapped for is left out.
     * The caller checks the property is the tenant's and within the caller's scope.
     */
    @Transactional(readOnly = true)
    public List<LineAccountSuggestionDTO> lineAccountSuggestions(UUID propertyId) {
        List<LineAccountSuggestionDTO> out = new java.util.ArrayList<>();
        for (ChargeType type : chargeTypeRepository.findByActiveTrueOrderByDisplayOrderAscCodeAsc()) {
            Account account = defaultCreditAccount(type, propertyId);
            if (account != null) out.add(new LineAccountSuggestionDTO(type.getId(), account.getId()));
        }
        return out;
    }

    /**
     * Recompute the figures that mirror the lines. Called after every
     * {@link #applyLines}; the caller saves the lease.
     *
     * <p>{@code depositAmount} sums by <em>behaviour</em>, not by charge type
     * code, so a tenant's own "Key Deposit" counts towards the refundable total
     * exactly like the seeded security deposit does.</p>
     */
    @Transactional
    public void syncDerivedTotals(Lease lease) {
        List<LeaseLine> lines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(lease.getId());
        lease.setRentAmount(sumNet(lines, ChargeBehaviour.RENT));
        // PR #359 R1 P2-1: what the lease charges after its credit addenda.
        lease.setCurrentRentAmount(effectiveTerms != null && lease.getId() != null
                ? effectiveTerms.currentRent(lease) : lease.getRentAmount());
        lease.setDepositAmount(sumNet(lines, ChargeBehaviour.DEPOSIT));
        if (lease.getStartDate() != null && lease.getEndDate() != null) {
            lease.setTotalDays((int) ChronoUnit.DAYS.between(lease.getStartDate(), lease.getEndDate()) + 1);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.core.service.lease.LeaseEffectiveTerms effectiveTerms;

    private static BigDecimal sumNet(List<LeaseLine> lines, ChargeBehaviour behaviour) {
        return lines.stream()
                .filter(l -> l.getChargeType() != null && l.getChargeType().getBehaviour() == behaviour)
                .map(LeaseLine::getNetAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** Σ of every line's net — rent, deposits and fees together. */
    @Transactional(readOnly = true)
    public BigDecimal contractValue(UUID leaseId) {
        return contractValueOf(leaseLineRepository.findByLease_IdOrderBySeqNoAsc(leaseId));
    }

    /**
     * QA-16: the contract value is what the renter pays for the tenancy. A refundable
     * deposit is held, never earned, so it is left out; the cheque grid still
     * collects it ({@link LeaseDTO#getDepositAmount()} carries it on its own).
     */
    private static BigDecimal contractValueOf(List<LeaseLine> lines) {
        return lines.stream()
                .filter(l -> l.getChargeType() == null || l.getChargeType().getBehaviour() != ChargeBehaviour.DEPOSIT)
                .map(LeaseLine::getNetAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * The lease's lines. {@code @Transactional} is not decoration: {@code TenantAspect}
     * only enables the Hibernate tenant filter inside a transaction, so a read
     * outside one would cross tenants.
     */
    @Transactional(readOnly = true)
    public List<LeaseLineDTO> getLines(UUID leaseId) {
        Lease lease = findLeaseWithTenantCheck(leaseId);
        leaseAccessPolicy.requireReadable(lease);
        return withCurrentAmounts(lease, leaseLineRepository.findByLease_IdOrderBySeqNoAsc(leaseId).stream()
                .map(LeaseService::toLineDTO)
                .toList());
    }

    /** PR #359 R1 P2-1: each credited line's current amount, for the renew and extend dialogs. */
    private List<LeaseLineDTO> withCurrentAmounts(Lease lease, List<LeaseLineDTO> dtos) {
        return withCurrentAmounts(lease, dtos, addendumRepository != null
                && addendumRepository.existsByLease_IdAndKind(lease.getId(),
                        com.datagami.rentaxis.domain.entity.LeaseAddendum.KIND_CREDIT));
    }

    /** {@code credited}: the lease carries a credit addendum (looked up by the caller, once per page). */
    private List<LeaseLineDTO> withCurrentAmounts(Lease lease, List<LeaseLineDTO> dtos, boolean credited) {
        if (effectiveTerms == null || lease.getPostedAt() == null || !credited) {
            return dtos;
        }
        java.util.Map<UUID, com.datagami.rentaxis.core.service.lease.LeaseEffectiveTerms.EffectiveLine> current =
                new java.util.HashMap<>();
        for (var e : effectiveTerms.effectiveLines(lease, null)) {
            if (e.credited()) current.put(e.line().getId(), e);
        }
        return dtos.stream().map(d -> {
            var e = current.get(d.id());
            return e == null ? d : d.withCurrentAmounts(e.amount(), e.headline());
        }).toList();
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.LeaseAddendumRepository addendumRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.LeaseAssignmentRepository assignmentRepository;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager em;

    /** The assignment JV's lines for the incoming renter on accounts of one sub-type (debit − credit). */
    private BigDecimal openingOf(com.datagami.rentaxis.domain.entity.LeaseAssignment a, UUID renterId, String subType) {
        if (a.getJournalId() == null) return BigDecimal.ZERO;
        Object v = em.createQuery("select coalesce(sum(l.debit), 0) - coalesce(sum(l.credit), 0) from JournalLine l"
                        + " where l.entry.id = :j and l.renterId = :r and cast(l.account.accountSubType as string) = :t")
                .setParameter("j", a.getJournalId()).setParameter("r", renterId).setParameter("t", subType)
                .getSingleResult();
        return v == null ? BigDecimal.ZERO : new BigDecimal(v.toString()).setScale(2, java.math.RoundingMode.HALF_UP);
    }

    /**
     * The object-level guard on its own, for a lease sub-resource served by a
     * different service.
     *
     * <p>The recognition schedule hangs off a lease exactly as the lines do, and
     * has to be scoped exactly as they are: a property manager assigned to one
     * building may read their own leases' schedules and no others. The check
     * cannot live in {@code RecognitionService} — its {@code scheduleFor} is also
     * how one tenant proves it sees nothing of another's, and it is called from
     * contexts with no authenticated caller at all, where the policy correctly
     * fails closed. So the caller asks for the guard, here, where every other
     * lease read already asks for it.</p>
     *
     * <p>{@code @Transactional} for the same reason {@link #getLines} is: the
     * tenant filter only exists inside a transaction, and a check made outside one
     * would happily find another organisation's lease.</p>
     *
     * @throws com.datagami.rentaxis.api.exception.NotFoundException if the lease is
     *         another tenant's, or this caller's role does not reach it. Not
     *         access-denied — a 403 on a lease id confirms the lease exists.
     */
    @Transactional(readOnly = true)
    public void requireReadableLease(UUID leaseId) {
        leaseAccessPolicy.requireReadable(findLeaseWithTenantCheck(leaseId));
    }

    /** The longest term a contract may run (break round 1: a wizard accepted one to 2999). */
    public static final int MAX_TERM_YEARS = 50;

    /**
     * Refuses a term longer than {@link #MAX_TERM_YEARS} years — a typo'd year
     * (2999 for 2029) that would otherwise put centuries of rent into recognition,
     * expiry and revenue-at-capacity figures. The end date is inclusive, so a
     * start of 01/06/2026 may run to 31/05/2076 and not a day longer. Dates that
     * are missing or out of order are left to the checks that own them.
     */
    public static void requireSaneTerm(LocalDate start, LocalDate end) {
        String problem = termTooLongMessage(start, end);
        if (problem == null) return;
        java.time.format.DateTimeFormatter dmy = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
        throw new BusinessRuleViolationException(problem,
                "lease.termTooLong", java.util.Map.of("maxYears", MAX_TERM_YEARS,
                        "start", start.format(dmy), "end", end.format(dmy)));
    }

    /**
     * The refusal {@link #requireSaneTerm} raises, or null for a term within the
     * cap — the importers report it as a row error with the same words.
     */
    public static String termTooLongMessage(LocalDate start, LocalDate end) {
        if (start == null || end == null || end.isBefore(start)) return null;
        if (end.isBefore(start.plusYears(MAX_TERM_YEARS))) return null;
        java.time.format.DateTimeFormatter dmy = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
        return "A contract can run for at most " + MAX_TERM_YEARS + " years; this one runs from "
                + start.format(dmy) + " to " + end.format(dmy) + ". Check the end date.";
    }

    /** Amounts may legitimately be omitted (a zero-value line); null is not an error. */
    private static BigDecimal nonNull(BigDecimal v) {
        return v != null ? v : BigDecimal.ZERO;
    }

    /**
     * Header fields shared by create and update. VAT and the agreement date keep
     * their "null means leave it alone" behaviour on update by being defaulted
     * from the existing value.
     */
    private void applyHeader(Lease lease, CreateLeaseDTO dto, Unit unit) {
        // Every draft door (create, renewal, transfer, edit) writes its term here.
        requireSaneTerm(dto.getStartDate(), dto.getEndDate());
        lease.setStartDate(dto.getStartDate());
        lease.setEndDate(dto.getEndDate());
        lease.setEjariNumber(dto.getEjariNumber());
        lease.setPaymentTerms(dto.getPaymentTerms());
        lease.setInstallmentDistribution(dto.getInstallmentDistribution() != null
                ? dto.getInstallmentDistribution() : InstallmentDistribution.LAST_LARGER);
        if (dto.getPaymentMethod() != null) {
            lease.setPaymentMethod(PaymentMethod.valueOf(dto.getPaymentMethod()));
        }
        if (dto.getDepositPaymentMethod() != null) {
            lease.setDepositPaymentMethod(PaymentMethod.valueOf(dto.getDepositPaymentMethod()));
        }
        lease.setPaymentReferenceNumber(dto.getPaymentReferenceNumber());
        LocalDate previousContractDate = lease.getContractDate();
        LocalDate previousAgreementDate = lease.getAgreementDate();
        if (dto.getAgreementDate() != null) {
            lease.setAgreementDate(dto.getAgreementDate());
        }
        if (dto.getRentVatApplicable() != null) {
            lease.setRentVatApplicable(dto.getRentVatApplicable());
        } else if (lease.getId() == null) {
            lease.setRentVatApplicable(isCommercialProperty(unit));
        }

        // The contract's own date, which the posting journal will carry. Falls
        // back to the signing date, then today — never left null, because a
        // journal without a date cannot be filed in a period.
        LocalDate contractDate = dto.getContractDate() != null ? dto.getContractDate()
                : (lease.getAgreementDate() != null ? lease.getAgreementDate() : LocalDate.now());
        // Break-it R4 money4 F2: the contract date is the TCO's journal date, so the
        // posting-date policy's PLANNED rule applies (not more than a year ahead).
        // Asked only when it changes, so an old draft can still be edited otherwise;
        // LeasePostingService asks again before anything is posted.
        if (!contractDate.equals(lease.getContractDate())) {
            manualDates.require(com.datagami.rentaxis.core.service.ledger.PostingDatePath.LEASE_POST, contractDate);
        }
        lease.setContractDate(contractDate);
        // Owner ruling 2026-09-29: the wizard asks for the contract date only. The
        // agreement date (printed on the contract, carried on the DTO and imports)
        // defaults to it when omitted, and keeps following it while it still holds
        // the value it defaulted to; one set explicitly (an import, an older draft)
        // is left alone.
        // Note: "still holds the defaulted value" is read as "equals the previous
        // contract date" — the column carries no flag saying it was defaulted. So an
        // agreement date someone set explicitly to the same day as the contract date
        // is treated as defaulted too and moves with a later contract-date edit.
        // Harmless: the two were the same day, and the wizard no longer asks for it.
        if (dto.getAgreementDate() == null
                && (previousAgreementDate == null || previousAgreementDate.equals(previousContractDate))) {
            lease.setAgreementDate(contractDate);
        }
        lease.setFirstDueDate(dto.getFirstDueDate() != null ? dto.getFirstDueDate() : dto.getStartDate());
        applyGracePeriod(lease, dto.getGracePeriodDays(), unit);
        applyContractGrace(lease, dto.getGraceStartDate(), dto.getGraceEndDate(), dto.getGraceClauseInAddendum());
    }

    /**
     * The contract's free grace period (client meeting 1 Dec 2026), written on
     * every draft door. Contract text only: the rent spread, cheques and
     * recognition do not read it, and it is not the "grace before overdue"
     * ({@link #applyGracePeriod}). Both dates or neither, start not after end,
     * both inside the term. The addendum clause needs the dates.
     */
    public static void applyContractGrace(Lease lease, LocalDate graceStart, LocalDate graceEnd, Boolean clauseInAddendum) {
        requireValidContractGrace(lease.getStartDate(), lease.getEndDate(), graceStart, graceEnd);
        lease.setGraceStartDate(graceStart);
        lease.setGraceEndDate(graceEnd);
        lease.setGraceClauseInAddendum(graceStart != null && Boolean.TRUE.equals(clauseInAddendum));
    }

    /** Refuses a grace period with one date only, out of order, or outside the term. */
    public static void requireValidContractGrace(LocalDate start, LocalDate end, LocalDate graceStart, LocalDate graceEnd) {
        if (graceStart == null && graceEnd == null) return;
        java.time.format.DateTimeFormatter dmy = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
        if (graceStart == null || graceEnd == null) {
            throw new BusinessRuleViolationException(
                    "Give both the grace period's start and end dates, or neither.",
                    "lease.graceBothDates", java.util.Map.of());
        }
        if (graceEnd.isBefore(graceStart)) {
            throw new BusinessRuleViolationException(
                    "The grace period ends (" + graceEnd.format(dmy) + ") before it starts ("
                            + graceStart.format(dmy) + ").",
                    "lease.graceOrder", java.util.Map.of("start", graceStart.format(dmy), "end", graceEnd.format(dmy)));
        }
        if (start == null || end == null || graceStart.isBefore(start) || graceEnd.isAfter(end)) {
            String term = start == null || end == null ? "the contract term"
                    : start.format(dmy) + " to " + end.format(dmy);
            throw new BusinessRuleViolationException(
                    "The grace period " + graceStart.format(dmy) + " to " + graceEnd.format(dmy)
                            + " must lie inside the contract term (" + term + ").",
                    "lease.graceOutsideTerm", java.util.Map.of("start", graceStart.format(dmy),
                            "end", graceEnd.format(dmy)));
        }
    }

    /**
     * Writes a lease's grace and whether it was named or inherited — the one
     * place that decides both, used by the draft screens and by both importers
     * (gap #65). {@code requested} null means "the property's default".
     */
    public void applyGracePeriod(Lease lease, Integer requested, Unit unit) {
        lease.setGracePeriodDays(gracePeriodFor(requested, unit));
        lease.setGracePeriodOverridden(requested != null);
    }

    /**
     * How many days late the renter may be before the register calls this lease
     * overdue.
     *
     * <p>The lease's own field when the request names one; otherwise the property's
     * {@code rent_collection_settings.grace_period_days}, which is where a landlord
     * sets their collection policy once for a building.</p>
     *
     * <p>It used to default to zero, and that setting had lost its last consumer —
     * so a screen went on saving a number that did nothing while every lease created
     * without an explicit grace was overdue on day one, dunned by the reminder job
     * and eligible for a late-payment fine the moment a cheque cleared a day late.
     * Read at draft time and written onto the lease, not resolved on every read:
     * the window a renter agreed to must not move because somebody edited the
     * property's policy in month nine.</p>
     *
     * <p>Zero is still the floor — a setting of null, or a negative number somebody
     * typed, means no grace rather than a nonsense one.</p>
     *
     * <p>An explicit value — zero included — is the lease's own and is marked
     * overridden by {@link #applyGracePeriod}. The screens used to send 0 by
     * default, so the property's policy never reached a lease drafted on them
     * (gap #65); they now send null unless the operator types a number.</p>
     */
    private int gracePeriodFor(Integer requested, Unit unit) {
        if (requested != null) {
            return Math.max(0, requested);
        }
        UUID propertyId = unit != null && unit.getProperty() != null ? unit.getProperty().getId() : null;
        if (propertyId == null) {
            return 0;
        }
        Integer configured = rentCollectionSettingsRepository.findByPropertyId(propertyId)
                .map(RentCollectionSettings::getGracePeriodDays)
                .orElse(null);
        return configured == null ? 0 : Math.max(0, configured);
    }

    /**
     * Drop the lease's DRAFT cheques. {@code deleteByLease_IdAndStatus} is a
     * derived delete, so the rows are loaded first and the tenant filter applies
     * to them exactly as it would to a read.
     */
    private void deleteDraftCheques(UUID leaseId) {
        chequeRepository.deleteByLease_IdAndStatus(leaseId, ChequeStatus.DRAFT);
        chequeRepository.flush();
    }

    /**
     * Hard-delete a DRAFT lease and all rows that hang off it (payment
     * schedule, lease events, attachments). Only DRAFT is supported — once a
     * lease has gone to PENDING_SIGNATURE / ACTIVE / TERMINATED there are
     * downstream financial entries that should not be silently removed.
     */
    @Transactional
    public void deleteDraftLease(UUID leaseId) {
        Lease lease = findLeaseWithTenantCheck(leaseId);
        if (lease.getStatus() != LeaseStatus.DRAFT) {
            throw new BusinessRuleViolationException("Only DRAFT leases can be deleted");
        }
        // Review #536 r1 M1: not while accounts hold it; they return it first.
        requireNotWithAccounts(lease);
        removeUnposted(lease);
    }

    /**
     * Review A I2 (break-it round 2): withdraw a renewal that was never posted — a
     * DRAFT, or one sent to the renter and awaiting (or even given) their signature —
     * when the lease it renews is terminated. Nothing of it is on the books (a
     * PENDING_SIGNATURE lease has no journal and only DRAFT cheque rows), and left
     * behind it could be neither posted nor deleted while the renter could still
     * accept it. Not a user-facing delete: {@code LeaseTerminationService} calls it
     * in the termination's transaction and records it on the terminated lease.
     */
    @Transactional
    public void withdrawUnpostedLease(UUID leaseId) {
        Lease lease = findLeaseWithTenantCheck(leaseId);
        if ((lease.getStatus() != LeaseStatus.DRAFT && lease.getStatus() != LeaseStatus.PENDING_SIGNATURE)
                || lease.getPostingJournalId() != null) {
            throw new BusinessRuleViolationException("Only a lease that was never posted can be withdrawn; this one is "
                    + lease.getStatus() + ".");
        }
        // Break-it round 2 M9: move any meeting/ticket pointed at this renewal onto the
        // lease it renews, or the FK (no ON DELETE) blocks the withdrawal and with it
        // the predecessor's termination. Only here: a plain draft delete and an import
        // discard keep a lease something still refers to (ImportBatchDiscardIT).
        detachLeaseReferences(lease.getId(), lease.getRenewedFromLeaseId());
        removeUnposted(lease);
    }

    /** The lease row and everything that hangs off it; the caller has checked it was never posted. */
    private void removeUnposted(Lease lease) {
        UUID leaseId = lease.getId();
        // A DRAFT lease shouldn't have any contract documents (defensive); a
        // PENDING_SIGNATURE one being withdrawn has the contract it was sent. Drop the rows.
        leaseDocumentRepository.deleteAll(leaseDocumentRepository.findByLeaseId(leaseId));
        leaseAttachmentRepository.deleteAll(leaseAttachmentRepository.findByLeaseId(leaseId));
        // lease_lines cascades on delete, but cheques.lease_id does not — a draft
        // with generated cheques would be undeletable behind an opaque 500, which
        // is exactly the failure lease_interactions produced below.
        //
        // Only DRAFT cheques are removed, and anything beyond DRAFT is refused
        // outright rather than deleted: a REGISTERED cheque is paper the landlord
        // is physically holding and a DEPOSITED or CLEARED one has money behind
        // it. Without this check the FK simply fails and the user gets a 500 that
        // says nothing about which cheque is in the way.
        long liveCheques = chequeRepository.countByLease_IdAndStatusNot(leaseId, ChequeStatus.DRAFT);
        if (liveCheques > 0) {
            throw new BusinessRuleViolationException(
                    "This lease has " + liveCheques + " cheque(s) that are no longer drafts. "
                            + "Cancel or remove them in the cheque register before deleting the lease.");
        }
        leaseLineRepository.deleteByLease_Id(leaseId);
        deleteDraftCheques(leaseId);
        // F15-09: lease_rent_free_periods.lease_id has no ON DELETE clause, so a draft
        // with a rent-free period was undeletable (409 fk_lrfp_lease).
        if (rentFreePeriods != null) {
            rentFreePeriods.deleteAll(rentFreePeriods.findByLease_IdOrderByFromDateAsc(leaseId));
            rentFreePeriods.flush();
        }
        leaseEventRepository.deleteAll(leaseEventRepository.findByLeaseIdOrderByCreatedAtDesc(leaseId));
        // lease_interactions.lease_id is NOT NULL with no ON DELETE clause, and
        // LeaseInteractionService.softDelete only stamps deletedAt — the row
        // stays and keeps holding the FK. Nothing stops a note being attached to
        // a DRAFT lease, so a single note made the draft permanently
        // undeletable behind an opaque 500.
        leaseInteractionRepository.deleteByLeaseId(leaseId);
        leaseRepository.delete(lease);
    }

    /**
     * Everything that happens to the <em>lease</em> when it posts: the status
     * flip, the unit claim, the event row and the activation e-mail.
     *
     * <p>{@code activateLease} is gone and so is {@code PUT /{id}/activate}. A
     * lease became ACTIVE by a status change alone, with no journal behind it, so
     * "active" and "on the books" were two different facts about the same
     * contract and nothing kept them together. Post is the only path to ACTIVE
     * now (spec §6.3), and {@code LeasePostingService} calls this once the TCO and
     * the PDRs are written — in the same transaction, so a lease is never ACTIVE
     * without its journals or vice versa.</p>
     *
     * <p>The occupancy rules, the trail and the renter e-mail stay here rather
     * than moving into the posting service: they are the lease's business and
     * {@link #claimUnitForLease} is the only correct way to take a unit.</p>
     *
     * <p>The precondition is {@code activateLease}'s, kept rather than inherited
     * from the caller: DRAFT or PENDING_SIGNATURE only. {@code LeasePostingService}
     * checks the same thing under the lease's row lock, but this method is public
     * and it claims a unit, publishes an activation e-mail and writes a transition
     * row — handing it an already-ACTIVE lease, or a TERMINATED one, would do all
     * three for a contract that is not becoming active at all.</p>
     *
     * @param notes what the event row records, e.g. {@code "Lease posted TCO-26/0042"}
     */
    @Transactional
    public Lease markActiveOnPosting(Lease lease, String notes) {
        return markActiveOnPosting(lease, notes, true);
    }

    /**
     * The same, with a say in whether anybody is told.
     *
     * <p>{@code announce = false} is the cut-over's (spec §10.3): a batch of six
     * hundred contracts that have been running for months is not six hundred
     * tenancies starting today, and the landlord's first visible act on this system
     * must not be an activation e-mail to every renter they have.
     * {@code ContractImportPersistService} makes the same choice about
     * LEASE_CREATED, and this is the other half of it — the import creates the
     * lease, the bulk post activates it, and both are the same migration.</p>
     *
     * <p><b>Only the e-mail is suppressed.</b> The unit is still claimed and the
     * event row is still written: the trail is how an accountant later explains why
     * a contract went on the books in a closed month, and the occupancy is simply
     * true.</p>
     */
    @Transactional
    public Lease markActiveOnPosting(Lease lease, String notes, boolean announce) {
        LeaseStatus previousStatus = lease.getStatus();
        if (previousStatus != LeaseStatus.DRAFT && previousStatus != LeaseStatus.PENDING_SIGNATURE) {
            throw new BusinessRuleViolationException(
                    "Only a DRAFT or PENDING_SIGNATURE lease can become ACTIVE; this one is " + previousStatus);
        }
        // The unit is claimed BEFORE the status flip, not after. Setting ACTIVE first
        // leaves the lease dirty, and the very next query — the unit's own
        // `findByIdForUpdate` inside claimUnitForLease — auto-flushes it: the UPDATE
        // reaches `ux_leases_one_active_per_unit` (changeset 80, widened in 86) and
        // the double-let is refused by the database as a DataIntegrityViolation
        // before this method's own check can refuse it as a clean 400. Same outcome,
        // far worse message, and only visible once a unit could be held by a lease
        // that is not ACTIVE — see LIVE.
        claimUnitForLease(lease);
        lease.setStatus(LeaseStatus.ACTIVE);

        Lease savedLease = leaseRepository.save(lease);
        recordEvent(savedLease, previousStatus, LeaseStatus.ACTIVE, notes);

        if (announce) {
            events.publishEvent(new EmailEvent(this,
                    EmailEventType.LEASE_ACTIVATED,
                    savedLease.getTenantId(),
                    buildLeasePayload(savedLease),
                    "LEASE_ACTIVATED:" + savedLease.getId()));
        }
        // F14-51: the unit is let — a live listing of it comes off the marketplace.
        if (unitListingService != null && savedLease.getUnit() != null) {
            unitListingService.onLeasePosted(savedLease.getUnit().getId(), savedLease.getId(), savedLease.getEndDate());
        }

        return savedLease;
    }

    /**
     * Append a row to the lease's trail from outside this service.
     *
     * <p>{@code recordEvent} stays private — the transitions it records are this
     * service's to make — but posting and amendment are transitions made by
     * {@code LeasePostingService}, and a ledger amendment that reverses a journal
     * with no trace on the lease is worse than a slightly wider API.</p>
     */
    @Transactional
    public void recordLeaseEvent(Lease lease, LeaseStatus previous, LeaseStatus next, String notes) {
        recordEvent(lease, previous, next, notes);
    }

    /**
     * The renter has said they are leaving: ACTIVE → NOTICE_GIVEN.
     *
     * <p>A flag on the contract and nothing more — no journal, no cheque, no unit
     * change. It is what the renewal worklist and the expiry sweep read to tell a
     * tenancy that is winding down from one that is simply running, and the register
     * treats a NOTICE_GIVEN lease exactly as it treats an ACTIVE one: the rent for
     * the remaining months is still owed and its instruments are still banked.</p>
     *
     * <p><b>ACTIVE only.</b> Notice on a contract that has already ended is not a
     * notice, it is a correction to history; and a lease that is still DRAFT has
     * nothing to give notice on. A renter who changes their mind is handled by
     * {@code LeaseRenewalService}, which admits NOTICE_GIVEN as renewable — there is
     * deliberately no "withdraw notice" here, because the event trail should keep
     * saying that notice was once given.</p>
     */
    @Transactional
    public LeaseDTO giveNotice(UUID leaseId, String notes, UUID byUser) {
        return giveNotice(leaseId, new com.datagami.rentaxis.api.dto.lease.GiveNoticeRequest(notes), byUser);
    }

    /**
     * {@link #giveNotice(UUID, String, UUID)} with the notice's particulars (#27):
     * the day it was given (default today on the app clock, never in the future),
     * who gave it (default RENTER, which is all this used to mean) and the move-out
     * date it names, if any (not before the notice date). They are stored on the
     * lease and written into the lease event, so the trail says what was served,
     * by whom and when.
     */
    @Transactional
    public LeaseDTO giveNotice(UUID leaseId, com.datagami.rentaxis.api.dto.lease.GiveNoticeRequest request,
                               UUID byUser) {
        // Locked, like every sibling transition (markExpired, markTerminated,
        // finalizeSettlement, terminate). Without it a notice racing a termination
        // is caught only by @Version, which surfaces as a 500-shaped optimistic-lock
        // failure rather than the clean refusal below.
        Lease lease = lockLeaseForTransition(leaseId);
        leaseAccessPolicy.requireManageable(lease);
        if (lease.getStatus() != LeaseStatus.ACTIVE) {
            throw new BusinessRuleViolationException(
                    "Only an ACTIVE lease can be given notice; this one is " + lease.getStatus() + ".");
        }

        LocalDate today = LocalDate.now();
        LocalDate noticeDate = request.noticeDate() != null ? request.noticeDate() : today;
        if (noticeDate.isAfter(today)) {
            throw new BusinessRuleViolationException("The notice date cannot be in the future.");
        }
        LocalDate floor = lease.earliestEventDate();
        if (floor != null && noticeDate.isBefore(floor)) {
            throw new BusinessRuleViolationException(
                    "The notice date cannot be before the contract (" + floor + ").");
        }
        com.datagami.rentaxis.domain.entity.enums.NoticeParty party = request.givenBy() != null
                ? request.givenBy() : com.datagami.rentaxis.domain.entity.enums.NoticeParty.RENTER;
        LocalDate moveOut = request.intendedMoveOutDate();
        if (moveOut != null && moveOut.isBefore(noticeDate)) {
            throw new BusinessRuleViolationException("The intended move-out date cannot be before the notice date.");
        }
        // QA-28: notice ends the contract early or at its end; staying on past the end
        // is a renewal or a holdover, not a move-out date on this contract.
        if (moveOut != null && lease.getEndDate() != null && moveOut.isAfter(lease.getEndDate())) {
            throw new BusinessRuleViolationException("The intended move-out date cannot be after the contract ends ("
                    + lease.getEndDate() + "). Renew the contract for a later move-out.");
        }

        lease.setStatus(LeaseStatus.NOTICE_GIVEN);
        lease.setNoticeDate(noticeDate);
        lease.setNoticeGivenBy(party);
        lease.setIntendedMoveOutDate(moveOut);
        Lease saved = leaseRepository.save(lease);

        StringBuilder description = new StringBuilder("Notice given by ")
                .append(party == com.datagami.rentaxis.domain.entity.enums.NoticeParty.LANDLORD ? "landlord" : "renter")
                .append(" on ").append(noticeDate);
        if (moveOut != null) description.append("; intended move-out ").append(moveOut);
        String notes = request.notes();
        if (notes != null && !notes.isBlank()) description.append(": ").append(notes.trim());
        recordEvent(saved, LeaseStatus.ACTIVE, LeaseStatus.NOTICE_GIVEN, description.toString(), byUser);
        return mapToDTO(saved);
    }

    /**
     * The nightly sweep's candidates: this tenant's running tenancies whose last
     * day has passed (spec §9).
     *
     * <p>Ids rather than entities, and a transaction of its own rather than the
     * flip's, so the sweep holds nothing open while it works through them and one
     * lease's refusal cannot roll the rest back. {@code @Transactional} is what
     * gives {@code TenantAspect} a session to enable the tenant filter on — without
     * it the JPQL below has no tenant column and would answer with every
     * landlord's contracts.</p>
     */
    @Transactional(readOnly = true)
    public List<UUID> findLeasesToExpire(LocalDate today) {
        return leaseRepository.findIdsToExpire(
                List.of(LeaseStatus.ACTIVE, LeaseStatus.NOTICE_GIVEN), today);
    }

    /**
     * Flip the contract to EXPIRED — {@link #markTerminated}'s sibling for the end
     * the calendar decides.
     *
     * <p><b>It posts nothing and touches no cheque.</b> Expiry is a calendar fact:
     * the term ran out. An instrument dated inside the term that nobody banked is
     * still money the renter owes, and this job used to cancel exactly those on the
     * way past — writing the debt off in the one direction that costs the landlord.
     * Deciding what happens to uncleared paper belongs to the termination and
     * settlement flow, where a human is looking at the contract. The recognition
     * schedule is left alone for the mirror-image reason: its rows are earned rent
     * and the month-end close posts them on their own.</p>
     *
     * <p><b>No {@code requireManageable}</b>, unlike its sibling, and that is the
     * one thing to be careful about here: the caller is a scheduler with no
     * principal at all, so the policy — which fails closed — would refuse every
     * lease every night. {@link LeaseExpirationJob} is its only caller and the
     * method is not reachable from any controller. The precondition below is what
     * stands in for authorisation: it does nothing to a contract the calendar has
     * not already ended.</p>
     *
     * @return whether this call expired it.
     */
    @Transactional
    public boolean markExpired(UUID leaseId, LocalDate today) {
        // Locked, because the sweep read its candidates in an earlier transaction
        // and a clerk may have terminated or renewed this contract since.
        Lease lease = lockLeaseForTransition(leaseId);
        if (lease.getStatus() != LeaseStatus.ACTIVE && lease.getStatus() != LeaseStatus.NOTICE_GIVEN) {
            // Not an error: the row was a candidate a moment ago and is not one now.
            // A RENEWED predecessor in particular must never become EXPIRED — both
            // mean "over", and only one of them says where the unit and the deposit
            // went.
            return false;
        }
        if (lease.getEndDate() == null || !lease.getEndDate().isBefore(today)) {
            return false;
        }

        LeaseStatus previousStatus = lease.getStatus();
        if (goesOnHold(lease)) {
            // Holdover (client call, Nov 2026): nobody said the tenancy is ending, so
            // the renter is presumed still in the unit while the landlord chases the
            // renewal. The unit is kept — releasing it is what let a second renter
            // be let into an occupied flat — and nothing is recognised until a
            // renewal starting the day after this end date is posted.
            lease.setStatus(LeaseStatus.ON_HOLD);
            Lease saved = leaseRepository.save(lease);
            recordEvent(saved, previousStatus, LeaseStatus.ON_HOLD,
                    "Term ended " + lease.getEndDate() + " with no renewal or notice; put on hold until the tenancy is confirmed");
            return true;
        }
        lease.setStatus(LeaseStatus.EXPIRED);

        // Expiry and termination are the two ways out of a running lease and must
        // leave the unit in the same state. This job used to set only the status, so
        // the unit went VACANT while still advertising the departed renter's name
        // and their rent as its actual_rent — skewing occupancy and revenue
        // reporting until someone noticed. Changeset 68's second UPDATE is exactly
        // this cleanup, run as a production backfill, and 70 describes the same
        // drift. The rule that a unit held by another ACTIVE lease is not released
        // lives in one place; this is that place.
        releaseUnitIfNoOtherActiveLease(lease);

        Lease saved = leaseRepository.save(lease);
        recordEvent(saved, previousStatus, LeaseStatus.EXPIRED,
                "Automatically transitioned to EXPIRED by system job (term ended " + lease.getEndDate() + ")");
        return true;
    }

    /**
     * Whether a contract whose term just ran out is a holdover rather than an end:
     * it was running (not serving notice) and nobody marked it as not renewing.
     */
    static boolean goesOnHold(Lease lease) {
        return lease.getStatus() == LeaseStatus.ACTIVE && lease.getNotRenewingAt() == null;
    }

    /**
     * A held-over tenancy turned out to have ended: the renter moved out on
     * {@code movedOutOn}. EXPIRED, unit released — the state expiry would have left
     * it in. Called by {@code HoldoverService.vacate} after the use-and-occupation
     * charge, never on its own.
     */
    @Transactional
    public void markHoldoverVacated(UUID leaseId, LocalDate movedOutOn) {
        Lease lease = lockLeaseForTransition(leaseId);
        leaseAccessPolicy.requireManageable(lease);
        if (lease.getStatus() != LeaseStatus.ON_HOLD) {
            throw new BusinessRuleViolationException("Only a lease on hold can be closed as moved out; this one is "
                    + lease.getStatus() + ".");
        }
        lease.setStatus(LeaseStatus.EXPIRED);
        lease.clearNotRenewing();
        releaseUnitIfNoOtherActiveLease(lease);
        Lease saved = leaseRepository.save(lease);
        recordEvent(saved, LeaseStatus.ON_HOLD, LeaseStatus.EXPIRED,
                "Held over after " + lease.getEndDate() + "; renter moved out on " + movedOutOn);
    }

    /**
     * Flip the contract to TERMINATED — the <em>last</em> step of a termination,
     * never the whole of one.
     *
     * <p><b>Call this through {@code LeaseTerminationService.terminate} and nowhere
     * else.</b> A termination is returning the uncleared paper, truncating the
     * recognition schedule and reversing the unearned rent (spec §9.1); this method
     * is only the status, the unit and the notifications, and on its own it
     * produces exactly the state the old {@code terminateLease} left behind — a
     * contract marked ended with its cheques still on the register and next
     * September's rent still scheduled to be earned. It stays a separate method
     * because the unit-occupancy rule below is subtle and worth one home, and
     * because the termination service lives in another package.</p>
     *
     * <p>The cheque register is deliberately untouched here: what happens to a
     * terminated lease's instruments is decided by the caller, one row at a time,
     * through {@code ChequeService} — cancelling them behind its back would reverse
     * registrations it had chosen to keep.</p>
     *
     * @param terminatedOn           {@code T}: what every termination journal is
     *                               dated and what the rent was earned through.
     * @param terminationJournalId   the {@code TCR}, or null when nothing was unearned.
     * @param byUser                 stamped on the lease event, so the trail says who.
     */
    @Transactional
    public LeaseDTO markTerminated(UUID leaseId, LocalDate terminatedOn, String notes,
                                   UUID terminationJournalId, UUID byUser) {
        return markTerminated(leaseId, terminatedOn, notes, terminationJournalId, byUser, null);
    }

    /**
     * The same; {@code withdrawnRenewalTerm} names a renewal awaiting the renter's
     * signature that the termination withdrew (review A N2), so the LEASE_TERMINATED
     * email tells the renter; null when there was none.
     */
    @Transactional
    public LeaseDTO markTerminated(UUID leaseId, LocalDate terminatedOn, String notes,
                                   UUID terminationJournalId, UUID byUser, String withdrawnRenewalTerm) {
        Lease lease = findLeaseWithTenantCheck(leaseId);
        // Object-level authorisation of its own, even though the one production
        // caller has already asked the same question. A public method that ends a
        // contract should not depend on every future caller remembering to; the
        // policy answers "Lease not found" rather than a 403, for the usual reason.
        leaseAccessPolicy.requireManageable(lease);

        if (lease.getStatus() == LeaseStatus.TERMINATED || lease.getStatus() == LeaseStatus.CLOSED) {
            throw new BusinessRuleViolationException("Lease is already terminated or closed");
        }

        LeaseStatus previousStatus = lease.getStatus();
        lease.setStatus(LeaseStatus.TERMINATED);
        lease.setTerminatedOn(terminatedOn);
        // Scale PR C (re-review P3-4): the season's "not renewing" mark says nothing once it has ended.
        lease.clearNotRenewing();
        lease.setTerminationNotes(notes);
        lease.setTerminationJournalId(terminationJournalId);

        releaseUnitIfNoOtherActiveLease(lease);

        Lease savedLease = leaseRepository.save(lease);
        recordEvent(savedLease, previousStatus, LeaseStatus.TERMINATED,
                notes != null && !notes.isBlank()
                        ? "Terminated on " + terminatedOn + ": " + notes.trim()
                        : "Terminated on " + terminatedOn,
                byUser);

        events.publishEvent(new EmailEvent(this,
                EmailEventType.LEASE_TERMINATED,
                savedLease.getTenantId(),
                buildLeasePayload(savedLease, withdrawnRenewalTerm),
                "LEASE_TERMINATED:" + savedLease.getId() + ":" + Instant.now().toEpochMilli()));

        // Clear listing availability and notify interested renters
        try {
            unitListingService.syncAvailableFrom(savedLease.getUnit().getId(), null);
        } catch (Exception e) {
            // Non-critical: listing sync failure should not block termination
        }

        return mapToDTO(savedLease);
    }

    // extendLease is gone. It moved end_date and generated payment-schedule
    // installments — a billing mechanism that no longer exists — while leaving the
    // lease's lines, its cheque grid and its journals describing the original term.
    // An extension is a posting now: LeaseRenewalService.extend appends RENT lines
    // for the new window, posts a further TCO and registers the cheques that pay
    // for it (spec §6.7).

    // terminateWithSettlement is gone. It created a settlement out of a free-text
    // deduction list and then flipped the status, which is neither of the two
    // things spec §9.1 and §9.2 describe: a termination is dated, returns the
    // uncleared paper and reverses the unearned rent
    // (LeaseTerminationService.terminate), and a settlement is a statement drawn
    // from the ledger afterwards. They are two acts on two screens now.

    /**
     * One renter's contracts, for the staff renter-detail page (#8).
     *
     * <p>The renter must be in the caller's tenant, and a foreign id is the same
     * 404 as a missing one. Inside this transaction the tenant filter already
     * hides a foreign row ({@code applyToLoadByKey}); the explicit comparisons
     * are the belt and braces that still hold if the method is ever reached
     * without one. The leases are then compared
     * against the tenant explicitly and passed through {@link LeaseAccessPolicy},
     * so a property manager sees only the contracts on their own buildings, the
     * same rule the contracts list applies.</p>
     */
    @Transactional(readOnly = true)
    public List<LeaseDTO> getLeasesForRenter(UUID renterId) {
        return mapAll(readableLeasesForRenter(renterId));
    }

    /**
     * The contracts {@link #getLeasesForRenter} lists, as entities and in the same
     * order (newest start first) — one rule for which of a renter's contracts the
     * caller may see, shared with the renter page's all-cheques read
     * ({@code ChequeGenerationService.listForRenter}) so the two cannot drift.
     * Entities, so the caller must be inside a transaction of its own to use them.
     */
    @Transactional(readOnly = true)
    public List<Lease> readableLeasesForRenter(UUID renterId) {
        UUID tenantId = TenantContextHolder.getTenantId();
        Renter renter = renterRepository.findById(renterId)
                .filter(r -> tenantId != null && tenantId.equals(r.getTenantId()))
                .orElseThrow(() -> new NotFoundException("Renter not found"));
        List<Lease> own = leaseRepository.findByRenterId(renter.getId()).stream()
                .filter(l -> tenantId.equals(l.getTenantId()))
                .toList();
        return leaseAccessPolicy.filterReadable(own).stream()
                .sorted(java.util.Comparator.comparing(Lease::getStartDate,
                        java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<LeaseDTO> getLeasesForRenterUser(UUID userId) {
        Renter renter = renterRepository.findByUserId(userId)
                .orElseThrow(() -> new NotFoundException("No renter profile linked to this user"));
        List<LeaseDTO> out = mapAll(leaseRepository.findByRenterId(renter.getId()));
        if (assignmentRepository == null) return out;
        // PR #359 R1: the lease that came by assignment opens with what came with it.
        for (LeaseDTO dto : out) {
            assignmentRepository.findByLeaseIdAndStatusOrderByEffectiveDateAsc(dto.getId(),
                    com.datagami.rentaxis.domain.entity.LeaseAssignment.POSTED).stream()
                    .filter(a -> renter.getId().equals(a.getToRenterId())).reduce((x, y) -> y)
                    .ifPresent(a -> {
                        dto.setAssignedToYouOn(a.getEffectiveDate());
                        dto.setOpeningReceivable(openingOf(a, renter.getId(), "RECEIVABLE"));
                        dto.setOpeningDeposit(openingOf(a, renter.getId(), "DEPOSIT_HELD").negate());
                    });
        }
        // …and a lease handed over stays visible to the renter who left it, up to that date.
        java.util.Set<UUID> seen = out.stream().map(LeaseDTO::getId).collect(Collectors.toSet());
        for (var a : assignmentRepository.findByFromRenterIdAndStatus(renter.getId(),
                com.datagami.rentaxis.domain.entity.LeaseAssignment.POSTED)) {
            if (!seen.add(a.getLeaseId())) continue;
            leaseRepository.findByIdScopedToTenant(a.getLeaseId()).ifPresent(l -> {
                LeaseDTO dto = mapToDTO(l);
                dto.setRenterId(renter.getId());
                dto.setRenterName(renter.getNameEn());
                dto.setYourAccessEndedOn(a.getEffectiveDate());
                dto.setCurrentRentAmount(null);
                out.add(dto);
            });
        }
        return out;
    }

    /**
     * The renter agrees to the contract in the portal.
     *
     * <p>It records the acceptance and stops there: status stays
     * {@code PENDING_SIGNATURE} and the unit is <em>not</em> claimed. Acceptance
     * used to activate the lease outright, which meant a renter tapping a button
     * moved a contract onto the landlord's books — with no journals behind it,
     * because nothing here can post. The accountant now closes the loop with
     * <em>Post</em> (spec §6.3), which is the only path to ACTIVE.</p>
     */
    @Transactional
    public LeaseDTO acceptLease(UUID leaseId, UUID userId) {
        return acceptLease(leaseId, userId, null);
    }

    /**
     * Accept, bound to the contract document the renter was shown (PR #344 review
     * M5). Regenerating the contract replaces its document, so a page opened
     * before that sends the old id and is refused rather than accepting a version
     * the renter never saw. {@code null} is the pre-binding client (the mobile
     * apps), which accepts whatever is current.
     */
    @Transactional
    public LeaseDTO acceptLease(UUID leaseId, UUID userId, UUID contractDocumentId) {
        Lease lease = findLeaseWithTenantCheck(leaseId);

        if (lease.getStatus() != LeaseStatus.PENDING_SIGNATURE) {
            throw new BusinessRuleViolationException("Can only accept leases in PENDING_SIGNATURE status");
        }

        // Verify the renter owns this lease
        Renter renter = renterRepository.findByUserId(userId)
                .orElseThrow(() -> new NotFoundException("No renter profile linked to this user"));
        if (!lease.getRenter().getId().equals(renter.getId())) {
            throw new com.datagami.rentaxis.api.exception.AccessDeniedException("You are not authorized to accept this lease");
        }
        if (lease.getRenterAcceptedAt() != null) {
            // Accepting twice would move the date the landlord relies on (#79).
            throw new BusinessRuleViolationException("You accepted this contract on "
                    + acceptedOn(lease) + "; it is waiting for your landlord.");
        }
        if (contractDocumentId != null && !contractDocumentId.equals(
                currentContractDocumentId(leaseDocumentRepository.findByLeaseId(leaseId)))) {
            throw new BusinessRuleViolationException("Your landlord has issued a new version of this contract"
                    + " since you opened it. Review the current contract, then accept it.");
        }

        lease.setRenterAcceptedAt(Instant.now());
        Lease savedLease = leaseRepository.save(lease);
        recordEvent(savedLease, LeaseStatus.PENDING_SIGNATURE, LeaseStatus.PENDING_SIGNATURE,
                "Lease accepted by renter");

        events.publishEvent(new EmailEvent(this,
                EmailEventType.LEASE_SIGNED,
                savedLease.getTenantId(),
                buildLeasePayload(savedLease),
                "LEASE_SIGNED:" + savedLease.getId()));

        return mapToDTO(savedLease);
    }

    @Transactional
    public LeaseDTO rejectLease(UUID leaseId, UUID userId) {
        Lease lease = findLeaseWithTenantCheck(leaseId);

        if (lease.getStatus() != LeaseStatus.PENDING_SIGNATURE) {
            throw new BusinessRuleViolationException("Can only reject leases in PENDING_SIGNATURE status");
        }

        Renter renter = renterRepository.findByUserId(userId)
                .orElseThrow(() -> new NotFoundException("No renter profile linked to this user"));
        if (!lease.getRenter().getId().equals(renter.getId())) {
            throw new com.datagami.rentaxis.api.exception.AccessDeniedException("You are not authorized to reject this lease");
        }
        if (lease.getRenterAcceptedAt() != null) {
            // #79: accepting and then rejecting sent the lease back to DRAFT behind
            // the landlord's back, after they had been told it was signed. Once
            // accepted, only the landlord can take it further or back.
            throw new BusinessRuleViolationException("You accepted this contract on "
                    + acceptedOn(lease) + ", so it can no longer be rejected. Contact your landlord"
                    + " if something needs to change.");
        }

        LeaseStatus previousStatus = lease.getStatus();
        lease.setStatus(LeaseStatus.DRAFT);
        // Review #536 r1 M3: a contract waiting for accounts that the tenant rejects goes back to
        // leasing, as if accounts had returned it: it is to be changed, so it is no longer theirs to
        // approve. Who submitted stays; the return is the tenant's (the card says so).
        boolean wasWithAccounts = lease.isWaitingForAccounts();
        if (wasWithAccounts) {
            lease.setAccountsSubmittedAt(null);
            lease.setAccountsReturnedAt(java.time.Instant.now());
            lease.setAccountsReturnedBy(userId);
            lease.setAccountsReturnReason(null);
        }
        Lease savedLease = leaseRepository.save(lease);
        recordEvent(savedLease, previousStatus, LeaseStatus.DRAFT, "Lease rejected by renter");
        if (wasWithAccounts) {
            recordReviewEvent(savedLease, "Returned: rejected by tenant", userId);
        }

        return mapToDTO(savedLease);
    }

    /** The current CONTRACT document's id, or null when none has been issued. */
    private static UUID currentContractDocumentId(List<LeaseDocument> documents) {
        return documents.stream()
                .filter(d -> d.getType() == DocumentType.CONTRACT)
                .map(LeaseDocument::getId)
                .findFirst().orElse(null);
    }

    /** The acceptance day as the landlord's calendar reads it (UAE). */
    private static String acceptedOn(Lease lease) {
        return lease.getRenterAcceptedAt().atZone(java.time.ZoneId.of("Asia/Dubai")).toLocalDate()
                .format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"));
    }

    @Transactional(readOnly = true)
    public List<LeaseEventDTO> getLeaseEvents(UUID leaseId) {
        // Same guard as the lease itself: a manager reads events only on their
        // buildings (audit P1-3 / B-F2).
        leaseAccessPolicy.requireReadable(leaseRepository.findById(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found")));
        return leaseEventRepository.findByLeaseIdOrderByCreatedAtDesc(leaseId).stream()
                .map(this::mapEventToDTO)
                .collect(Collectors.toList());
    }

    private void recordEvent(Lease lease, LeaseStatus prev, LeaseStatus next, String notes) {
        recordEvent(lease, prev, next, notes, null);
    }

    private void recordEvent(Lease lease, LeaseStatus prev, LeaseStatus next, String notes, UUID createdBy) {
        LeaseEvent event = new LeaseEvent();
        event.setLease(lease);
        event.setPreviousState(prev);
        event.setNewState(next);
        event.setNotes(notes);
        event.setCreatedAt(Instant.now());
        event.setCreatedBy(createdBy);
        leaseEventRepository.save(event);
    }

    /**
     * What {@link #mapToDTO} reads besides the lease row itself, loaded once for a whole
     * page of leases (scale P1-2). Mapping a row used to cost five or six queries of its
     * own — addendum Ejari, documents, the credit-addendum check, the transfer successor,
     * the lines and the rent-free periods — so the unbounded list ran ~160k statements.
     */
    private record MapContext(java.util.Map<UUID, List<String>> addendumEjari,
                              java.util.Map<UUID, List<LeaseDocument>> documents,
                              java.util.Set<UUID> credited,
                              java.util.Map<UUID, Lease> successors,
                              java.util.Map<UUID, List<LeaseLine>> lines,
                              java.util.Map<UUID, List<com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod>> rentFree,
                              /* Scale #16: the renewal drafted (or posted) from each lease. */
                              java.util.Map<UUID, Lease> renewals,
                              /* Scale PR C: the soft "not renewing" mark: at, by name, note. */
                              java.util.Map<UUID, Object[]> marks,
                              /* PR #509: each renewal's predecessor and its lines, for the annual rent-revised note. */
                              java.util.Map<UUID, Lease> renewedFrom,
                              java.util.Map<UUID, List<LeaseLine>> renewedFromLines,
                              /* Client answer #2: the caller is staff, so the accounts review is mapped. */
                              boolean staff) {
    }

    /** Scale PR C: the authors of the "not renewing" marks on a page of rows, by name. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.UserRepository markUsers;

    /** The roles that may see the renewal season's staff-only notes on a contract. */
    private static final java.util.Set<String> STAFF_ROLES = java.util.Set.of(
            "ROLE_SUPER_ADMIN", "ROLE_TENANT_ADMIN", "ROLE_ACCOUNTANT", "ROLE_PROPERTY_MANAGER");

    /** Whether the authenticated caller holds a staff role (and no authentication is not staff). */
    static boolean callerIsStaff() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) return false;
        for (var a : auth.getAuthorities()) {
            if (STAFF_ROLES.contains(a.getAuthority())) return true;
        }
        return false;
    }

    /** IN lists are cut at this size so an unbounded list stays within Postgres' bind limit. */
    private static final int MAP_CHUNK = 1000;

    private MapContext contextFor(java.util.Collection<Lease> leases) {
        List<UUID> ids = leases.stream().map(Lease::getId).filter(java.util.Objects::nonNull).distinct().toList();
        java.util.Map<UUID, List<String>> ejari = new java.util.HashMap<>();
        java.util.Map<UUID, List<LeaseDocument>> docs = new java.util.HashMap<>();
        java.util.Set<UUID> credited = new java.util.HashSet<>();
        java.util.Map<UUID, Lease> successors = new java.util.HashMap<>();
        java.util.Map<UUID, Lease> renewals = new java.util.HashMap<>();
        java.util.Map<UUID, Object[]> marks = new java.util.HashMap<>();
        java.util.Map<UUID, List<LeaseLine>> lines = new java.util.HashMap<>();
        java.util.Map<UUID, List<com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod>> rentFree = new java.util.HashMap<>();
        for (int i = 0; i < ids.size(); i += MAP_CHUNK) {
            List<UUID> chunk = ids.subList(i, Math.min(ids.size(), i + MAP_CHUNK));
            for (Object[] row : leaseAddendumRepository.findRegisteredEjariLatestFirst(chunk)) {
                ejari.computeIfAbsent((UUID) row[0], k -> new java.util.ArrayList<>()).add((String) row[1]);
            }
            for (LeaseDocument d : leaseDocumentRepository.findByLeaseIdIn(chunk)) {
                docs.computeIfAbsent(d.getLease().getId(), k -> new java.util.ArrayList<>()).add(d);
            }
            if (effectiveTerms != null && addendumRepository != null) {
                credited.addAll(addendumRepository.leaseIdsWithKind(chunk,
                        com.datagami.rentaxis.domain.entity.LeaseAddendum.KIND_CREDIT));
            }
            for (Lease b : leaseRepository.findByTransferredFromLeaseIdIn(chunk)) {
                successors.putIfAbsent(b.getTransferredFromLeaseId(), b);
            }
            for (Lease r : leaseRepository.findByRenewedFromLeaseIdIn(chunk)) {
                renewals.putIfAbsent(r.getRenewedFromLeaseId(), r);
            }
            for (LeaseLine l : leaseLineRepository.findByLeaseIdsOrderBySeqNo(chunk)) {
                lines.computeIfAbsent(l.getLease().getId(), k -> new java.util.ArrayList<>()).add(l);
            }
            if (rentFreePeriods != null) {
                for (var p : rentFreePeriods.findByLease_IdInOrderByFromDateAsc(chunk)) {
                    rentFree.computeIfAbsent(p.getLease().getId(), k -> new java.util.ArrayList<>()).add(p);
                }
            }
        }
        // The "not renewing" marks are on the leases themselves; who set each, by name, in one lookup.
        // Round-2 review P2: the mark is staff-only. Every LeaseDTO is mapped here, so a caller who
        // is not staff (a renter on /my-leases or any other door, a system job) never gets it.
        boolean staff = callerIsStaff();
        for (Lease l : staff ? leases : List.<Lease>of()) {
            if (l.getId() != null && l.getNotRenewingAt() != null) {
                marks.put(l.getId(), new Object[] {l.getId(), l.getNotRenewingAt(), l.getNotRenewingBy(), l.getNotRenewingNote()});
            }
        }
        if (!marks.isEmpty() && markUsers != null) {
            java.util.Set<UUID> byIds = new java.util.HashSet<>();
            for (Object[] m : marks.values()) if (m[2] != null) byIds.add((UUID) m[2]);
            java.util.Map<UUID, String> names = new java.util.HashMap<>();
            for (var u : markUsers.findAllById(byIds)) names.put(u.getId(), u.getName());
            for (var e : marks.entrySet()) {
                Object[] m = e.getValue();
                e.setValue(new Object[] {m[0], m[1], m[2] == null ? null : names.get((UUID) m[2]), m[3]});
            }
        }
        // PR #509: the contracts these renewals replaced, read in this organisation only, with their lines.
        java.util.Map<UUID, Lease> renewedFrom = new java.util.HashMap<>();
        java.util.Map<UUID, List<LeaseLine>> renewedFromLines = new java.util.HashMap<>();
        java.util.Map<UUID, UUID> tenantOf = new java.util.HashMap<>();
        for (Lease l : leases) {
            if (l.getRenewalPreviousRent() != null && l.getRenewedFromLeaseId() != null) {
                tenantOf.put(l.getRenewedFromLeaseId(), l.getTenantId());
            }
        }
        List<UUID> previousIds = new java.util.ArrayList<>(tenantOf.keySet());
        for (int i = 0; i < previousIds.size(); i += MAP_CHUNK) {
            List<UUID> chunk = previousIds.subList(i, Math.min(previousIds.size(), i + MAP_CHUNK));
            for (Lease p : leaseRepository.findAllById(chunk)) {
                if (java.util.Objects.equals(p.getTenantId(), tenantOf.get(p.getId()))) renewedFrom.put(p.getId(), p);
            }
        }
        List<UUID> readIds = new java.util.ArrayList<>(renewedFrom.keySet());
        for (int i = 0; i < readIds.size(); i += MAP_CHUNK) {
            for (LeaseLine l : leaseLineRepository.findByLeaseIdsOrderBySeqNo(
                    readIds.subList(i, Math.min(readIds.size(), i + MAP_CHUNK)))) {
                renewedFromLines.computeIfAbsent(l.getLease().getId(), k -> new java.util.ArrayList<>()).add(l);
            }
        }
        return new MapContext(ejari, docs, credited, successors, lines, rentFree, renewals, marks,
                renewedFrom, renewedFromLines, staff);
    }

    /** A page (or list) of leases mapped with one batch of side queries, in the order given. */
    private List<LeaseDTO> mapAll(List<Lease> leases) {
        if (leases.isEmpty()) return new java.util.ArrayList<>();
        MapContext ctx = contextFor(leases);
        return leases.stream().map(l -> mapToDTO(l, ctx)).collect(Collectors.toList());
    }

    private Page<LeaseDTO> mapPage(Page<Lease> page) {
        return new PageImpl<>(mapAll(page.getContent()), page.getPageable(), page.getTotalElements());
    }

    private LeaseDTO mapToDTO(Lease lease) {
        return mapToDTO(lease, contextFor(List.of(lease)));
    }

    private LeaseDTO mapToDTO(Lease lease, MapContext ctx) {
        LeaseDTO dto = new LeaseDTO();
        dto.setId(lease.getId());
        dto.setVersion(lease.getVersion());
        dto.setUnitId(lease.getUnit().getId());
        dto.setRenterId(lease.getRenter().getId());
        dto.setUnitIdentifier(lease.getUnit().getUnitNumber());
        dto.setRenterName(lease.getRenter().getNameEn());
        dto.setStartDate(lease.getStartDate());
        dto.setEndDate(lease.getEndDate());
        dto.setStatus(lease.getStatus());
        dto.setRentAmount(lease.getRentAmount());
        dto.setDepositAmount(lease.getDepositAmount());
        dto.setEjariNumber(lease.getEjariNumber());
        // F14-33: the latest registered addendum's Ejari, else the contract's own.
        List<String> addendumEjari = ctx.addendumEjari().getOrDefault(lease.getId(), List.of());
        dto.setCurrentEjari(addendumEjari.isEmpty() ? lease.getEjariNumber() : addendumEjari.get(0));
        dto.setPaymentTerms(lease.getPaymentTerms());
        dto.setInstallmentDistribution(lease.getInstallmentDistribution());
        dto.setPaymentMethod(lease.getPaymentMethod());
        dto.setDepositPaymentMethod(lease.getDepositPaymentMethod());
        dto.setPaymentReferenceNumber(lease.getPaymentReferenceNumber());
        Property property = lease.getUnit().getProperty();
        dto.setPropertyId(property.getId());
        dto.setPropertyName(property.getNameEn());
        dto.setPropertyCode(property.getCode());
        List<LeaseDocument> documents = ctx.documents().getOrDefault(lease.getId(), List.of());
        dto.setHasContract(!documents.isEmpty());
        dto.setContractDocumentId(currentContractDocumentId(documents));
        dto.setContractNumber(lease.getContractNumber());
        dto.setDisplayContractNumber(displayContractNumber(property.getCode(), lease.getContractNumber()));
        dto.setExternalContractRef(lease.getExternalContractRef());
        dto.setAgreementDate(lease.getAgreementDate());
        dto.setRentVatApplicable(lease.isRentVatApplicable());

        dto.setContractDate(lease.getContractDate());
        dto.setTotalDays(lease.getTotalDays());
        dto.setGracePeriodDays(lease.getGracePeriodDays());
        dto.setGracePeriodOverridden(lease.isGracePeriodOverridden());
        dto.setGraceStartDate(lease.getGraceStartDate());
        dto.setGraceEndDate(lease.getGraceEndDate());
        dto.setGraceClauseInAddendum(lease.isGraceClauseInAddendum());
        dto.setVatTiming(lease.getVatTiming());
        dto.setFirstDueDate(lease.getFirstDueDate());
        dto.setRenterAcceptedAt(lease.getRenterAcceptedAt());
        dto.setRenewedFromLeaseId(lease.getRenewedFromLeaseId());
        dto.setCurrentRentAmount(lease.getCurrentRentAmount() != null ? lease.getCurrentRentAmount() : lease.getRentAmount());
        // PR #359 R2: live on read, so a reduction from a later date shows on that date.
        boolean credited = ctx.credited().contains(lease.getId());
        if (effectiveTerms != null && lease.getPostedAt() != null && credited) {
            dto.setCurrentRentAmount(effectiveTerms.currentRent(lease));
        }
        dto.setTransferredFromLeaseId(lease.getTransferredFromLeaseId());
        dto.setTransferMoveDate(lease.getTransferMoveDate());
        if (lease.getId() != null && lease.getPostedAt() != null) {
            Lease b = ctx.successors().get(lease.getId());
            if (b != null) {
                dto.setTransferredToLeaseId(b.getId());
                dto.setTransferredToUnit(b.getUnit() != null ? b.getUnit().getUnitNumber() : null);
                dto.setTransferredToStatus(b.getStatus() != null ? b.getStatus().name() : null);
            }
        }
        Object[] mark = lease.getId() == null ? null : ctx.marks().get(lease.getId());
        if (mark != null) {
            dto.setNotRenewingAt((Instant) mark[1]);
            dto.setNotRenewingByName((String) mark[2]);
            dto.setNotRenewingNote((String) mark[3]);
        }
        if (ctx.staff()) {
            dto.setWaitingForAccounts(lease.isWaitingForAccounts());
            dto.setAccountsSubmittedAt(lease.getAccountsSubmittedAt());
            dto.setAccountsReturnedAt(lease.getAccountsReturnedAt());
            dto.setAccountsApprovedAt(lease.getAccountsApprovedAt());
        }
        Lease renewal = lease.getId() == null ? null : ctx.renewals().get(lease.getId());
        if (renewal != null) {
            dto.setRenewedToLeaseId(renewal.getId());
            dto.setRenewedToStatus(renewal.getStatus() != null ? renewal.getStatus().name() : null);
        }
        dto.setChainId(lease.getChainId());
        dto.setReceivableAccountId(lease.getReceivableAccountId());
        dto.setIncomeAccountId(lease.getIncomeAccountId());
        dto.setPostingJournalId(lease.getPostingJournalId());
        dto.setPostedAt(lease.getPostedAt());
        dto.setTerminatedOn(lease.getTerminatedOn());
        dto.setTerminationJournalId(lease.getTerminationJournalId());
        dto.setTerminationNotes(lease.getTerminationNotes());
        dto.setNoticeDate(lease.getNoticeDate());
        dto.setNoticeGivenBy(lease.getNoticeGivenBy());
        dto.setIntendedMoveOutDate(lease.getIntendedMoveOutDate());

        List<LeaseLine> lines = ctx.lines().getOrDefault(lease.getId(), List.of());
        dto.setLines(new java.util.ArrayList<>(withCurrentAmounts(lease,
                lines.stream().map(LeaseService::toLineDTO).collect(Collectors.toList()), credited)));
        dto.setRentFreePeriods(rentFreePeriodDTOs(lease, lines,
                ctx.rentFree().getOrDefault(lease.getId(), List.of())));
        dto.setRenewalPreviousRent(lease.getRenewalPreviousRent());
        dto.setRenewalChangePercent(lease.getRenewalChangePercent());
        Lease renewedFrom = lease.getRenewedFromLeaseId() == null ? null : ctx.renewedFrom().get(lease.getRenewedFromLeaseId());
        ContractGenerationService.RenewalRevision revision = renewedFrom == null ? null
                : ContractGenerationService.renewalRevision(lease, lines, renewedFrom,
                        ctx.renewedFromLines().getOrDefault(renewedFrom.getId(), List.of()));
        if (revision != null && revision.annual()) {
            dto.setRenewalAnnual(true);
            dto.setRenewalAnnualFrom(revision.from());
            dto.setRenewalAnnualTo(revision.to());
            dto.setRenewalAnnualPercent(revision.percent());
        }
        dto.setContractValue(contractValueOf(lines));
        return dto;
    }

    /**
     * "SMP_B1/001" when the property carries a code, else the bare number. The
     * code is nullable and the number is null until a contract is generated, so
     * both absences have to survive this.
     */
    public static String displayContractNumber(String propertyCode, Long contractNumber) {
        if (contractNumber == null) {
            return null;
        }
        return propertyCode == null || propertyCode.isBlank()
                ? String.valueOf(contractNumber)
                : propertyCode + "/" + contractNumber;
    }

    /** Spec §4b: the periods with the concession each one carries, for the lease page and the contract. */
    public List<com.datagami.rentaxis.api.dto.lease.RentFreePeriodDTO> rentFreePeriodDTOs(Lease lease, List<LeaseLine> lines) {
        return rentFreePeriodDTOs(lease, lines, rentFreePeriodsOf(lease.getId()));
    }

    private List<com.datagami.rentaxis.api.dto.lease.RentFreePeriodDTO> rentFreePeriodDTOs(Lease lease, List<LeaseLine> lines,
            List<com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod> periods) {
        if (periods.isEmpty()) return List.of();
        LeaseLine rent = contractRentLine(lease, lines);
        BigDecimal headline = rent == null ? BigDecimal.ZERO : rent.getGrossAmount();
        long termDays = lease.getStartDate() == null || lease.getEndDate() == null ? 1 : rentWindowDays(lease, rent);
        return periods.stream().map(p -> new com.datagami.rentaxis.api.dto.lease.RentFreePeriodDTO(p.getId(),
                p.getFromDate(), p.getToDate(), p.getConcessionOverride(), p.getNote(),
                concessionOf(p, headline, termDays),
                (int) ChronoUnit.DAYS.between(p.getFromDate(), p.getToDate()) + 1)).toList();
    }

    public static LeaseLineDTO toLineDTO(LeaseLine l) {
        ChargeType type = l.getChargeType();
        Account credit = l.getCreditAccount();
        return new LeaseLineDTO(
                l.getId(),
                l.getSeqNo(),
                type != null ? type.getId() : null,
                type != null ? type.getCode() : null,
                type != null ? type.getNameEn() : null,
                type != null && type.getBehaviour() != null ? type.getBehaviour().name() : null,
                credit != null ? credit.getId() : null,
                credit != null ? credit.getCode() : null,
                credit != null ? credit.getName() : null,
                l.getGrossAmount(),
                l.getDiscountAmount(),
                l.getNetAmount(),
                l.getNarration(),
                l.isVatApplicable(),
                l.getPeriodStart(),
                l.getPeriodEnd(),
                l.getAddendumId(),
                type != null ? type.getNameAr() : null,
                credit != null ? credit.getNameAr() : null,
                type != null && type.getRecognition() != null ? type.getRecognition().name() : null,
                l.getRentFreeAmount(),
                l.getPostedRecognition() != null ? l.getPostedRecognition().name() : null,
                null);
    }

    private LeaseEventDTO mapEventToDTO(LeaseEvent event) {
        LeaseEventDTO dto = new LeaseEventDTO();
        dto.setId(event.getId());
        dto.setLeaseId(event.getLease().getId());
        dto.setPreviousState(event.getPreviousState());
        dto.setNewState(event.getNewState());
        dto.setNotes(event.getNotes());
        dto.setCreatedAt(event.getCreatedAt());
        dto.setCreatedBy(event.getCreatedBy());
        return dto;
    }

    private boolean containsIgnoreCase(String value, String token) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(token);
    }

    private static boolean isCommercialProperty(Unit unit) {
        PropertyType type = unit.getProperty().getType();
        return type == PropertyType.COMMERCIAL;
    }

    private LeasePayload buildLeasePayload(Lease lease) {
        return buildLeasePayload(lease, null);
    }

    private LeasePayload buildLeasePayload(Lease lease, String withdrawnRenewalTerm) {
        BigDecimal monthly = monthlyRentOf(lease);
        return new LeasePayload(
                lease.getId(),
                lease.getRenter().getUserId(),
                null,  // propertyManagerUserId — not stored on Lease; RecipientResolver falls back to tenant admins
                lease.getUnit().getUnitNumber(),
                lease.getUnit().getProperty().getNameEn(),
                lease.getStartDate() != null ? lease.getStartDate().toString() : null,
                lease.getEndDate() != null ? lease.getEndDate().toString() : null,
                monthly != null ? monthly.toPlainString() : null,
                null,  // contractSignedUrl — not available at runtime; template uses safe-nav
                withdrawnRenewalTerm
        );
    }
}
