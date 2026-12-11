package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.dto.CreateLeaseDTO;
import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.lease.PostLeaseResponse;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.ledger.UnmappedAccountRoleException;
import com.datagami.rentaxis.core.service.rentalindex.RentalIndexMath;
import com.datagami.rentaxis.core.service.rentalindex.RentalIndexRateService;
import com.datagami.rentaxis.core.service.rentalindex.RentalIndexRateService.IndexStatus;
import com.datagami.rentaxis.domain.entity.ChargeType;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.RenewalIndexCheck;
import com.datagami.rentaxis.domain.entity.RentalIndexRate;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.RenewalIndexCheckRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The two ways a tenancy continues past the end of its contract (spec §6.6, §6.7).
 *
 * <p>They are genuinely different things and the temptation to unify them should
 * be resisted. A <b>renewal</b> is a <em>new contract</em>: new dates, possibly a
 * new rent, its own contract number, its own cheques, its own {@code TCO}. It
 * arrives as a DRAFT the accountant can still edit, and posting it retires the
 * lease it replaces. An <b>extension</b> is the <em>same contract, longer</em>:
 * nothing is reversed, {@code end_date} moves, new RENT lines cover the extra
 * window and a further {@code TCO} charges for them. The renter's receivable
 * simply carries more on it.</p>
 *
 * <p>The distinction matters in the ledger and not merely on screen. An extension
 * that had been modelled as a renewal would have split one tenancy across two
 * contracts, doubled the deposit handling and produced a second contract number
 * for a piece of paper nobody signed; a renewal modelled as an extension would
 * have re-dated a posted contract and left last year's rent recognised against
 * this year's term.</p>
 *
 * <p>Both methods are {@code @Transactional}, and not decoratively:
 * {@code TenantAspect} only enables the Hibernate tenant filter inside a
 * transaction, so a read taken outside one would cross tenants.</p>
 */
@Service
public class LeaseRenewalService {

    private static final java.time.format.DateTimeFormatter DMY_EXT = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");


    /** The largest rent change {@code leases.renewal_change_percent} (numeric(7,3)) holds. */
    static final BigDecimal MAX_CHANGE_PERCENT = new BigDecimal("9999.999");

    /**
     * What a lease must be to be renewed.
     *
     * <p>ACTIVE is the ordinary case. EXPIRED is the common late one — the renter
     * stayed on and the paperwork followed a month later — and refusing it would
     * mean the only way to regularise a holdover tenancy is a fresh lease with no
     * chain, which is exactly the history a renewal chain exists to keep.
     * NOTICE_GIVEN is a renter who said they were leaving and changed their mind.
     * A DRAFT has nothing to renew, and a TERMINATED or CLOSED lease ended rather
     * than continued.</p>
     */
    private static final Set<LeaseStatus> RENEWABLE =
            EnumSet.of(LeaseStatus.ACTIVE, LeaseStatus.EXPIRED, LeaseStatus.ON_HOLD, LeaseStatus.NOTICE_GIVEN);

    private final LeaseRepository leaseRepository;
    private final LeaseLineRepository leaseLineRepository;
    private final ChequeRepository chequeRepository;
    private final LeaseService leaseService;
    private final LeasePostingService postingService;
    private final ChequeGenerationService chequeGeneration;
    private final LeaseChequeRegistrar chequeRegistrar;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final ApplicationEventPublisher events;
    private final AdditionalCharges charges;
    /** Required (final review F3): the index reads RENT lines through it, so without it the cap would fail open. */
    private final com.datagami.rentaxis.domain.repository.ChargeTypeRepository chargeTypes;

    /** Break-it R3 money3: the shared posting-date policy ({@link com.datagami.rentaxis.core.service.ledger.PostingDatePath}), on the app clock. */
    private com.datagami.rentaxis.core.service.ledger.ManualPostingDates manualDates =
            com.datagami.rentaxis.core.service.ledger.ManualPostingDates.system();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setManualPostingDates(com.datagami.rentaxis.core.service.ledger.ManualPostingDates manualDates) {
        this.manualDates = manualDates;
    }

    public LeaseRenewalService(LeaseRepository leaseRepository,
                               LeaseLineRepository leaseLineRepository,
                               ChequeRepository chequeRepository,
                               LeaseService leaseService,
                               LeasePostingService postingService,
                               ChequeGenerationService chequeGeneration,
                               LeaseChequeRegistrar chequeRegistrar,
                               LeaseAccessPolicy leaseAccessPolicy,
                               ApplicationEventPublisher events,
                               AdditionalCharges charges,
                               com.datagami.rentaxis.domain.repository.ChargeTypeRepository chargeTypes) {
        this.leaseRepository = leaseRepository;
        this.leaseLineRepository = leaseLineRepository;
        this.chequeRepository = chequeRepository;
        this.leaseService = leaseService;
        this.postingService = postingService;
        this.chequeGeneration = chequeGeneration;
        this.chequeRegistrar = chequeRegistrar;
        this.leaseAccessPolicy = leaseAccessPolicy;
        this.events = events;
        this.charges = charges;
        this.chargeTypes = java.util.Objects.requireNonNull(chargeTypes, "chargeTypes");
    }

    // ------------------------------------------------------------------
    // renew
    // ------------------------------------------------------------------

    /**
     * Draft the successor to this lease (spec §6.6).
     *
     * <p>It writes a DRAFT and nothing else — no journals, no status change on the
     * predecessor, no claim on the unit. All of that happens when the successor is
     * <em>posted</em>, and until then the renewal is a proposal the accountant can
     * edit, re-cut the grid for, or delete. That is the whole reason renewal is a
     * separate act from posting: the terms of next year's contract are usually
     * negotiated after the draft exists.</p>
     *
     * @return the DRAFT successor, exactly as {@code GET /leases/{id}} would return it.
     */
    @Transactional
    public LeaseDTO renew(UUID leaseId, RenewLeaseRequest r) {
        return renewWithIndex(leaseId, r).draft();
    }

    /** A renewal's draft with the index assessment {@code renew} enforced and recorded (null: flag off). */
    record Renewed(LeaseDTO draft, IndexAssessment index) {
    }

    /** {@link #renew}, also returning the assessment from the plan the renewal was drafted from (bulk renew rows). */
    @Transactional
    Renewed renewWithIndex(UUID leaseId, RenewLeaseRequest r) {
        // Locked, not merely loaded. The "already renewed" check below reads a row
        // this call is about to create the competitor for: two accountants hitting
        // Renew at the same moment would both find no successor and both write one,
        // and nothing in the database forbids two drafts pointing at one
        // predecessor. The loser of the lock gets the 400 that names the other
        // draft, which is the answer they wanted.
        Lease predecessor = postingService.lockLease(leaseId);
        // Manageable, not merely readable: a renewal is a contract, and a renter
        // who may read their own lease may not write next year's.
        leaseAccessPolicy.requireManageable(predecessor);

        if (!RENEWABLE.contains(predecessor.getStatus())) {
            throw new BusinessRuleViolationException(
                    "Only an ACTIVE, EXPIRED or NOTICE_GIVEN lease can be renewed; this one is "
                            + predecessor.getStatus() + ".");
        }
        if (r == null || r.startDate() == null || r.endDate() == null) {
            throw new BusinessRuleViolationException("A renewal needs a start date and an end date");
        }
        if (!r.endDate().isAfter(r.startDate())) {
            throw new BusinessRuleViolationException("The renewal's end date must be after its start date");
        }
        LeaseService.requireSaneTerm(r.startDate(), r.endDate());

        // Renewing twice would put two successors on one unit, each expecting to
        // retire the same predecessor and claim the same unit. Caught here rather
        // than at posting time, where the loser would already have a cut grid and
        // collected cheques behind it.
        //
        // Any successor counts, whatever its status. A DRAFT one is somebody's work
        // in progress and is deleted if it was a mistake ({@code DELETE /leases/{id}}
        // removes the row outright, so it stops being a successor); a posted one is
        // the renewal, and the lease after it renews from that, not from here.
        Lease existing = leaseRepository.findByRenewedFromLeaseId(leaseId).stream()
                .findFirst().orElse(null);
        if (existing != null) {
            throw new BusinessRuleViolationException(
                    "This lease has already been renewed by lease " + existing.getId()
                            + " (" + existing.getStatus() + "); delete that draft or renew the successor instead.");
        }

        requireNoAssignmentPending(leaseId);

        // Spec §2: a lease with a transfer (drafted or posted) is not renewed; the
        // transfer's lease is, once it is on the books.
        Lease transfer = leaseRepository.findByTransferredFromLeaseId(leaseId).stream().findFirst().orElse(null);
        if (transfer != null) {
            throw new BusinessRuleViolationException("This lease is being transferred to lease " + transfer.getId()
                    + " (" + transfer.getStatus() + "); delete that draft, or renew the new lease instead.",
                    "lease.renewHasTransfer", java.util.Map.of());
        }

        RenewalPlan plan = plan(predecessor, r);
        // Spec 2026-11-25 §14.1: the server holds every caller to the rental index cap, not only the dialog.
        String overrideReason = requireIndexOverride(plan.index(), r.indexOverrideReason());
        CreateLeaseDTO dto = successorHeader(predecessor, r);
        dto.setLines(plan.lines());
        // Spec §4a: the new registration, when the operator already has it.
        String ejari = r.ejariNumber() == null || r.ejariNumber().isBlank() ? null : r.ejariNumber().trim();
        dto.setEjariNumber(ejari);
        LeaseDTO draft = leaseService.createRenewalDraft(dto, predecessor, r.carryDepositForward());

        Lease successor = leaseRepository.findById(draft.getId()).orElseThrow();
        if (plan.changed()) {
            // Audit (spec §4a): shown on the lease header and the contract.
            successor.setRenewalPreviousRent(plan.baseRent());
            successor.setRenewalChangePercent(plan.changePercent());
            leaseRepository.save(successor);
            draft.setRenewalPreviousRent(plan.baseRent());
            draft.setRenewalChangePercent(plan.changePercent());
        }
        if (ejari == null) {
            // The same follow-up the addendum flow leaves: the lease's history says so.
            leaseService.recordLeaseEvent(successor, LeaseStatus.DRAFT, LeaseStatus.DRAFT,
                    "Renewal drafted; Ejari registration pending");
        }
        recordIndexCheck(predecessor, successor.getId(), plan.index(), overrideReason);
        // Scale PR C ruling: renewing clears the soft "not renewing" mark.
        if (renewalMarks != null) renewalMarks.clearOnContinuation(leaseId);
        // Spec §4c: shown to the operator — "Not copied: Admin Fee 1,500 (one-off)".
        draft.setSkippedOneOffLines(plan.skippedOneOff().stream().map(LeaseService::toLineDTO).toList());
        return new Renewed(draft, plan.index());
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.LeaseAssignmentRepository assignmentRepository;
    /** Scale PR C: the soft "not renewing" mark a renewal or an extension clears. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.core.service.renewal.RenewalMarkService renewalMarks;
    @org.springframework.beans.factory.annotation.Autowired
    private LeaseEffectiveTerms effectiveTerms;

    /** PR #359 R1 P2-3: a lease whose renter is about to change is not renewed or transferred first. */
    void requireNoAssignmentPending(UUID leaseId) {
        if (assignmentRepository != null && assignmentRepository.existsByLeaseIdAndStatus(leaseId,
                com.datagami.rentaxis.domain.entity.LeaseAssignment.DRAFT)) {
            throw new BusinessRuleViolationException("This lease has a draft assignment to another renter; post or"
                    + " delete it first.", "lease.assignmentPending", java.util.Map.of());
        }
    }

    /** The lines a renewal copies, the contract rent among them, and the one-off lines left behind (spec §4c). */
    record Copied(List<LeaseLineInput> lines, List<LeaseLine> sources, List<LeaseLine> skippedOneOff) {
    }

    /**
     * What a renewal will draft (spec §4a, §4c, §4d): the lines, the rent before and
     * after, the one-off lines not copied, and the property's notice threshold.
     *
     * @param baseRent      what the predecessor's contract RENT line charges: headline less
     *                      discount (before any rent-free concession); null when it has none
     * @param newRent       the successor's headline rent
     * @param changePercent (new − base) ÷ base × 100 at 3 dp; null when unchanged by request
     * @param warnPercent   the property's notice threshold, or null
     * @param exceedsWarn   the change is above it (informational only)
     */
    public record RenewalPlan(BigDecimal baseRent, BigDecimal newRent, BigDecimal changePercent, boolean changed,
                              List<LeaseLineInput> lines, List<LeaseLine> copiedSources,
                              List<LeaseLine> skippedOneOff, BigDecimal warnPercent, boolean exceedsWarn,
                              /* PR #358 R1 P2-3: the predecessor's rent discount, which does not renew. */
                              BigDecimal droppedDiscount,
                              /* Spec 2026-11-25: the rental index check; null when RENTAL_INDEX is off. */
                              IndexAssessment index) {
    }

    /**
     * A renewal measured against the Dubai rental index (spec 2026-11-25 §6, §14.2, §14.4).
     *
     * <p>Null when the RENTAL_INDEX flag is off. When it is on but the index does not apply (NOT_DUBAI,
     * NO_EMIRATE, NOT_RESIDENTIAL) only {@code status} is set. NO_INDEX carries the notice deadline and no
     * range. OK carries the range in force and, when the lease has a contract rent, the cap.</p>
     *
     * @param annualBase   the rent being renewed, annualised over the term it was priced for
     * @param annualNew    the successor's rent, annualised over the successor's term
     * @param aboveCap     {@code annualNew > cap.capRent}
     * @param noticeDeadline the predecessor's end less 90 days (warning only)
     * @param unitResult   the range in force is this unit's own DLD result (Ruling 2: its evidence and
     *                     percentage apply)
     */
    public record IndexAssessment(IndexStatus status, RentalIndexRate rate, RentalIndexMath.Cap cap,
                                  BigDecimal annualBase, BigDecimal annualNew, boolean aboveCap,
                                  LocalDate noticeDeadline, boolean noticePassed, boolean unitResult) {
    }

    /** The longest override reason (spec §8: 1–500 characters). */
    static final int MAX_OVERRIDE_REASON = 500;
    /** Decree 43: a rent increase needs 90 days' notice before the contract ends. */
    static final int NOTICE_DAYS = 90;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RentalIndexRateService rentalIndex;
    @org.springframework.beans.factory.annotation.Autowired
    private RenewalIndexCheckRepository indexChecks;
    private Clock clock = Clock.systemDefaultZone();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * The queue's "Max increase" (spec §8): the cap on today's rent for a 12-month successor starting the day after
     * the lease ends, with the rent unchanged. Null when RENTAL_INDEX is off.
     */
    @Transactional(readOnly = true)
    public IndexAssessment indexCapFor(UUID leaseId) {
        Lease lease = leaseRepository.findByIdScopedToTenant(leaseId)
                .orElseThrow(() -> new com.datagami.rentaxis.api.exception.NotFoundException("Lease not found"));
        leaseAccessPolicy.requireReadable(lease);
        LocalDate from = lease.getEndDate() == null ? null : lease.getEndDate().plusDays(1);
        LocalDate to = from == null ? null : termEnd(from, 12);
        // The rent unchanged: the successor charges exactly what renews.
        return assess(lease, () -> renewingRent(lease), IndexBase::net, from, to);
    }

    /**
     * What one rent line charges the renter now: the headline less its discount, or, after a credit addendum, the
     * credit's headline less discount (PR #359 R1 P2-1, follow-up ruling R7). {@code removed}: credited to nothing.
     * The one place a renewal's base is worked out — the plan's base rent and the index both read it.
     */
    private record NetRent(BigDecimal net, BigDecimal discount, boolean removed) {
    }

    private NetRent netRent(LeaseLine line, List<LeaseEffectiveTerms.EffectiveLine> effective) {
        LeaseEffectiveTerms.EffectiveLine eff = effectiveTerms.of(effective, line);
        if (eff != null && eff.credited()) {
            return new NetRent(eff.headlineLessDiscount(), eff.discount(), eff.removed());
        }
        BigDecimal discount = line.getDiscountAmount() == null ? BigDecimal.ZERO : line.getDiscountAmount();
        return new NetRent(line.getGrossAmount().subtract(discount), discount, false);
    }

    /** The rent that renews, net, and the term the contract rent was priced for (spec 2026-11-25 §14.2). */
    private record IndexBase(BigDecimal net, LocalDate from, LocalDate to) {
    }

    /**
     * Every RENT line a renewal copies (the contract's own, not an addendum's or an extension's, not credited
     * away; see {@link #copiedLines}), summed net — the same set the successor's RENT lines are measured on.
     */
    private IndexBase renewingRent(Lease lease) {
        List<LeaseLine> lines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(lease.getId());
        LeaseLine contract = LeaseService.contractRentLine(lease, lines);
        if (contract == null) return null;
        LocalDate[] priced = contractRentTerm(lease, lines, contract);
        if (priced[0] == null || priced[1] == null) return null;
        List<LeaseEffectiveTerms.EffectiveLine> effective = effectiveTerms.effectiveLines(lease, null);
        BigDecimal sum = BigDecimal.ZERO;
        boolean any = false;
        for (LeaseLine l : lines) {
            ChargeType type = l.getChargeType();
            if (type == null || type.getBehaviour() != ChargeBehaviour.RENT || l.getGrossAmount() == null
                    || l.getAddendumId() != null || isExtensionLine(l, lease)) continue;
            NetRent n = netRent(l, effective);
            if (n.removed()) continue;
            sum = sum.add(n.net());
            any = true;
        }
        return any ? new IndexBase(sum, priced[0], priced[1]) : null;
    }

    /**
     * Measures a renewal against the range in force today. The rents are read only when there is a range to
     * compare them with, so a renewal the index does not touch reads nothing more than it did before.
     */
    private IndexAssessment assess(Lease predecessor, Supplier<IndexBase> renewing,
                                   java.util.function.Function<IndexBase, BigDecimal> newRent,
                                   LocalDate newStart, LocalDate newEnd) {
        if (rentalIndex == null) return null;
        Unit unit = predecessor.getUnit();
        LocalDate today = LocalDate.now(clock);
        IndexStatus status = rentalIndex.statusFor(unit, today);
        if (status == null) return null; // RENTAL_INDEX off: renewals exactly as before
        if (status != IndexStatus.OK && status != IndexStatus.NO_INDEX) {
            return new IndexAssessment(status, null, null, null, null, false, null, false, false);
        }
        LocalDate deadline = predecessor.getEndDate() == null ? null : predecessor.getEndDate().minusDays(NOTICE_DAYS);
        boolean passed = deadline != null && today.isAfter(deadline);
        RentalIndexRate rate = status == IndexStatus.OK ? rentalIndex.inForce(unit, today).orElse(null) : null;
        if (rate == null) {
            return new IndexAssessment(IndexStatus.NO_INDEX, null, null, null, null, false, deadline, passed, false);
        }
        boolean own = unit != null && unit.getId() != null && unit.getId().equals(rate.getSourceUnitId());
        IndexBase base = renewing.get();
        if (base == null) {
            return new IndexAssessment(status, rate, null, null, null, false, deadline, passed, own);
        }
        BigDecimal annualBase = RentalIndexMath.annualise(base.net(), base.from(), base.to());
        RentalIndexMath.Cap cap = RentalIndexMath.of(rate.getIndexMin(), rate.getIndexMax(), annualBase);
        if (own && rate.getDldPercent() != null) {
            // Spec §14.4: DLD's printed percentage for this unit beats the midpoint arithmetic.
            int pct = rate.getDldPercent();
            cap = new RentalIndexMath.Cap(cap.average(), cap.gap(), pct, RentalIndexMath.capRent(annualBase, pct));
        }
        BigDecimal rent = newStart == null || newEnd == null ? null : newRent.apply(base);
        BigDecimal annualNew = rent == null ? null : RentalIndexMath.annualise(rent, newStart, newEnd);
        boolean above = annualNew != null && annualNew.compareTo(cap.capRent()) > 0;
        return new IndexAssessment(status, rate, cap, annualBase, annualNew, above, deadline, passed, own);
    }

    /**
     * The successor's rent for the index: every RENT line the draft will carry (copied, edited, or added as an
     * extra charge), net of discount. Charge types are read from the repository, never through a service that
     * throws: an unknown type is skipped here and refused by the draft with its own message, and a swallowed
     * exception from a transactional proxy would have marked the renewal's transaction rollback-only.
     */
    private BigDecimal rentOf(List<LeaseLineInput> lines) {
        BigDecimal sum = BigDecimal.ZERO;
        if (lines == null) return sum;
        Map<String, java.util.Optional<ChargeType>> seen = new java.util.HashMap<>();
        for (LeaseLineInput in : lines) {
            if (in == null || in.grossAmount() == null) continue;
            java.util.Optional<ChargeType> type;
            if (in.chargeTypeId() != null) {
                type = seen.computeIfAbsent("id:" + in.chargeTypeId(), k -> chargeTypes.findById(in.chargeTypeId()));
            } else if (in.chargeTypeCode() != null && !in.chargeTypeCode().isBlank()) {
                String code = in.chargeTypeCode().trim();
                type = seen.computeIfAbsent("code:" + code, k -> chargeTypes.findByCode(code));
            } else {
                continue;
            }
            if (type.isEmpty() || type.get().getBehaviour() != ChargeBehaviour.RENT) continue;
            sum = sum.add(in.grossAmount()
                    .subtract(in.discountAmount() == null ? BigDecimal.ZERO : in.discountAmount()));
        }
        return sum;
    }

    /** The trimmed override reason to store, or null; refuses an above-cap renewal without one (spec §14.1). */
    static String requireIndexOverride(IndexAssessment index, String reason) {
        if (index == null || index.cap() == null || !index.aboveCap()) return null;
        String trimmed = reason == null ? "" : reason.trim();
        BigDecimal cap = index.cap().capRent();
        if (trimmed.isEmpty()) {
            throw new BusinessRuleViolationException("The new rent is above the rental index cap of AED "
                    + String.format(java.util.Locale.ENGLISH, "%,.0f", cap)
                    + " a year. Enter a reason to renew above it.",
                    "renewal.indexOverrideRequired", Map.of("cap", cap));
        }
        if (trimmed.length() > MAX_OVERRIDE_REASON) {
            throw new BusinessRuleViolationException("The reason for renewing above the rental index cap is longer"
                    + " than " + MAX_OVERRIDE_REASON + " characters.",
                    "renewal.indexOverrideTooLong", Map.of("cap", cap, "max", MAX_OVERRIDE_REASON));
        }
        return trimmed;
    }

    /** Spec §5, §14.7: the snapshot of what this renewal was checked against, in the renew transaction. */
    private void recordIndexCheck(Lease predecessor, UUID successorId, IndexAssessment index, String reason) {
        if (index == null || index.status() != IndexStatus.OK || index.cap() == null || index.annualNew() == null
                || indexChecks == null) {
            return;
        }
        RentalIndexRate rate = index.rate();
        boolean own = index.unitResult();
        RenewalIndexCheck c = new RenewalIndexCheck();
        c.setTenantId(predecessor.getTenantId());
        c.setLeaseId(predecessor.getId());
        c.setSuccessorLeaseId(successorId);
        c.setRateId(rate.getId());
        c.setRateSource(rate.getSource().name());
        c.setRateCheckedOn(rate.getCheckedOn());
        c.setBaseRent(index.annualBase());
        c.setAverage(index.cap().average());
        c.setGapPercent(index.cap().gap());
        c.setAllowedPercent(index.cap().percent());
        c.setCapRent(index.cap().capRent());
        c.setNewRent(index.annualNew());
        // Ruling 2: the unit's own DLD evidence, when the range in force came from it.
        c.setUnitDocumentPath(own ? rate.getDocumentPath() : null);
        c.setUnitDldPercent(own ? rate.getDldPercent() : null);
        c.setAboveCap(index.aboveCap());
        c.setOverrideReason(index.aboveCap() ? reason : null);
        c.setDecidedBy(currentUserId());
        c.setDecidedAt(Instant.now(clock));
        indexChecks.save(c);
    }

    /**
     * Final review I1: an edit of a renewal's successor draft is held to the same cap as the renewal was (spec §14.1).
     * Applies only when the draft has a stored check (the renewal was measured against a range) and RENTAL_INDEX is
     * on. The edited RENT lines are measured exactly as {@code renew} measures them — {@link #rentOf} against the
     * predecessor's {@link #renewingRent}, under the range in force today. When the measured rent or the cap differs
     * from the newest check on record a new check row is written (never an update); above the cap that needs a
     * reason ({@code renewal.indexOverrideRequired} / {@code renewal.indexOverrideTooLong}). Runs in the caller's
     * transaction, so a later refusal of the edit rolls the row back with it.
     */
    @Transactional
    public void checkDraftEdit(Lease draft, List<LeaseLineInput> lines, LocalDate newStart, LocalDate newEnd,
                               String reason) {
        if (draft == null || draft.getId() == null || draft.getRenewedFromLeaseId() == null) return;
        // No usable term to annualise: leave the date problem to the term validation that follows.
        if (newStart == null || newEnd == null || !newEnd.isAfter(newStart)) return;
        List<RenewalIndexCheck> prior = indexChecks.findBySuccessorLeaseIdOrderByDecidedAtDesc(draft.getId());
        if (prior.isEmpty()) return;
        Lease predecessor = leaseRepository.findByIdScopedToTenant(draft.getRenewedFromLeaseId()).orElse(null);
        if (predecessor == null) return;
        IndexAssessment index = assess(predecessor, () -> renewingRent(predecessor), b -> rentOf(lines),
                newStart, newEnd);
        if (index == null || index.status() != IndexStatus.OK || index.cap() == null || index.annualNew() == null) {
            return; // flag off, or no range in force today: the edit is judged as any draft edit
        }
        RenewalIndexCheck last = prior.get(0);
        if (last.getNewRent().compareTo(index.annualNew()) == 0
                && last.getCapRent().compareTo(index.cap().capRent()) == 0) {
            return; // nothing measured changed: the decision on record stands
        }
        String override = requireIndexOverride(index, reason);
        recordIndexCheck(predecessor, draft.getId(), index, override);
    }

    /** One stored check as the lease page shows it (spec §9, §14.7): staff only. */
    public record IndexCheckView(UUID id, UUID leaseId, UUID successorLeaseId, Instant decidedAt, UUID decidedBy,
                                 String decidedByName, BigDecimal baseRent, BigDecimal newRent, BigDecimal average,
                                 BigDecimal gapPercent, int allowedPercent, BigDecimal capRent, boolean aboveCap,
                                 String overrideReason, String rateSource, LocalDate rateCheckedOn,
                                 boolean hasUnitDocument) {
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.UserRepository users;

    /**
     * Final review I2: the stored checks a lease took part in, as the lease renewed or as its successor, newest
     * first. 404 for a lease the caller cannot read (another organisation's, or outside a manager's properties).
     */
    @Transactional(readOnly = true)
    public List<IndexCheckView> indexChecksOf(UUID leaseId) {
        Lease lease = leaseRepository.findByIdScopedToTenant(leaseId)
                .orElseThrow(() -> new com.datagami.rentaxis.api.exception.NotFoundException("Lease not found"));
        leaseAccessPolicy.requireReadable(lease);
        List<RenewalIndexCheck> rows = indexChecks.findByLeaseIdOrSuccessorLeaseIdOrderByDecidedAtDesc(leaseId, leaseId);
        Map<UUID, String> names = new java.util.HashMap<>();
        Set<UUID> who = new java.util.HashSet<>();
        for (RenewalIndexCheck c : rows) if (c.getDecidedBy() != null) who.add(c.getDecidedBy());
        if (users != null && !who.isEmpty()) {
            for (com.datagami.rentaxis.domain.entity.User u : users.findAllById(who)) names.put(u.getId(), u.getName());
        }
        return rows.stream().map(c -> new IndexCheckView(c.getId(), c.getLeaseId(), c.getSuccessorLeaseId(),
                c.getDecidedAt(), c.getDecidedBy(), names.get(c.getDecidedBy()), c.getBaseRent(), c.getNewRent(),
                c.getAverage(), c.getGapPercent(), c.getAllowedPercent(), c.getCapRent(), c.isAboveCap(),
                c.getOverrideReason(), c.getRateSource(), c.getRateCheckedOn(), c.getUnitDocumentPath() != null))
                .toList();
    }

    private static UUID currentUserId() {
        org.springframework.security.core.Authentication auth =
                org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof String s)) return null;
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The renewal a request would draft, with nothing written (the preview endpoint). */
    @Transactional(readOnly = true)
    public com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO preview(UUID leaseId, RenewLeaseRequest r) {
        RenewalPlan plan = planFor(leaseId, r);
        com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO dto = previewOf(plan);
        // PR #509: an extension (or a rent priced for another term) is compared on annual rents, as the
        // renewal approval form and the contract's "Annual rent revised" note state it.
        if (plan.baseRent() == null || plan.newRent() == null) return dto;
        Lease predecessor = leaseRepository.findByIdScopedToTenant(leaseId).orElse(null);
        if (predecessor == null) return dto;
        AnnualChange annual = annualChange(predecessor,
                leaseLineRepository.findByLease_IdOrderBySeqNoAsc(predecessor.getId()), plan.newRent(),
                r.startDate(), r.endDate());
        return annual == null ? dto : dto.withAnnual(annual.from(), annual.to(), annual.percent());
    }

    /** A rent change stated on annual rents: the predecessor's and the successor's, each per year. */
    record AnnualChange(BigDecimal from, BigDecimal to, BigDecimal percent) {
    }

    /**
     * PR #509: the change from the predecessor's rent to {@code newRent} on annual rents, when the
     * two terms are not both a year (an extension, or a rent priced for another term); null when they
     * are, so a full-year renewal keeps its headline-to-headline change. The figures are the ones the
     * renewal approval form and the contract's "Annual rent revised" note print.
     */
    static AnnualChange annualChange(Lease predecessor, List<LeaseLine> predecessorLines, BigDecimal newRent,
                                     LocalDate start, LocalDate end) {
        if (newRent == null || start == null || end == null
                || predecessor.getStartDate() == null || predecessor.getEndDate() == null) return null;
        long newDays = java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1;
        long oldDays = com.datagami.rentaxis.core.service.LeaseService.rentWindowDays(predecessor,
                com.datagami.rentaxis.core.service.LeaseService.contractRentLine(predecessor, predecessorLines));
        boolean differ = com.datagami.rentaxis.core.service.ContractPackService.isExtension(start, end)
                || !com.datagami.rentaxis.core.service.ContractGenerationService.isYear(newDays)
                || !com.datagami.rentaxis.core.service.ContractGenerationService.isYear(oldDays);
        if (!differ) return null;
        BigDecimal from = com.datagami.rentaxis.core.service.ContractGenerationService.annualRent(predecessor, predecessorLines);
        BigDecimal to = com.datagami.rentaxis.core.service.ContractGenerationService.annualise(newRent, newDays);
        BigDecimal pct = com.datagami.rentaxis.core.service.ContractPackService.increasePercent(from, to);
        return pct == null ? null : new AnnualChange(from, to, pct);
    }

    private com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO previewOf(RenewalPlan plan) {
        List<com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO.Line> lines = new ArrayList<>();
        for (int i = 0; i < plan.lines().size(); i++) {
            LeaseLineInput in = plan.lines().get(i);
            LeaseLine src = i < plan.copiedSources().size() ? plan.copiedSources().get(i) : null;
            ChargeType type = src == null ? null : src.getChargeType();
            lines.add(new com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO.Line(in.chargeTypeId(),
                    type == null ? in.chargeTypeCode() : type.getCode(), type == null ? null : type.getNameEn(),
                    type == null ? null : type.getNameAr(),
                    type == null || type.getBehaviour() == null ? null : type.getBehaviour().name(),
                    in.grossAmount(), in.discountAmount(), Boolean.TRUE.equals(in.vatApplicable()),
                    in.parkingSpotId() != null && src != null && src.getParkingSpot() != null
                            ? src.getParkingSpot().getSpotNumber() : null,
                    in.parkingSpotId() != null ? in.periodStart() : null,
                    in.parkingSpotId() != null ? in.periodEnd() : null));
        }
        IndexAssessment ix = plan.index();
        if (ix == null) {
            return new com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO(plan.baseRent(), plan.newRent(),
                    plan.changePercent(), lines, plan.skippedOneOff().stream().map(LeaseService::toLineDTO).toList(),
                    plan.warnPercent(), plan.exceedsWarn(), plan.droppedDiscount());
        }
        RentalIndexRate rate = ix.rate();
        RentalIndexMath.Cap cap = ix.cap();
        return new com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO(plan.baseRent(), plan.newRent(),
                plan.changePercent(), lines, plan.skippedOneOff().stream().map(LeaseService::toLineDTO).toList(),
                plan.warnPercent(), plan.exceedsWarn(), plan.droppedDiscount(),
                ix.status().name(),
                rate == null ? null : rate.getIndexMin(),
                rate == null ? null : rate.getIndexMax(),
                cap == null ? null : cap.average(),
                cap == null ? null : cap.gap(),
                cap == null ? null : cap.percent(),
                cap == null ? null : cap.capRent(),
                cap == null || ix.annualNew() == null ? null : ix.aboveCap(),
                rate == null ? null : rate.getId(),
                rate == null ? null : rate.getSource().name(),
                rate == null ? null : rate.getCheckedOn(),
                rate == null ? null : ix.unitResult(),
                ix.noticeDeadline(),
                ix.noticeDeadline() == null ? null : ix.noticePassed());
    }

    /** The plan itself, for tests and the preview. */
    @Transactional(readOnly = true)
    public RenewalPlan planFor(UUID leaseId, RenewLeaseRequest r) {
        Lease predecessor = leaseRepository.findByIdScopedToTenant(leaseId)
                .orElseThrow(() -> new com.datagami.rentaxis.api.exception.NotFoundException("Lease not found"));
        leaseAccessPolicy.requireManageable(predecessor);
        if (r == null || r.startDate() == null || r.endDate() == null || !r.endDate().isAfter(r.startDate())) {
            throw new BusinessRuleViolationException("A renewal needs a start date and a later end date");
        }
        return plan(predecessor, r);
    }

    private RenewalPlan plan(Lease predecessor, RenewLeaseRequest r) {
        RenewLeaseRequest.RentChange change = r.rentChange();
        RenewLeaseRequest.RentChange.Mode mode = change == null || change.mode() == null
                ? RenewLeaseRequest.RentChange.Mode.NONE : change.mode();
        if (r.lines() != null && mode != RenewLeaseRequest.RentChange.Mode.NONE) {
            throw new BusinessRuleViolationException(
                    "Send either the renewal's lines or a rent change, not both.");
        }
        List<LeaseLineInput> lines;
        List<LeaseLine> sources;
        List<LeaseLine> skipped;
        BigDecimal base = null;
        BigDecimal dropped = BigDecimal.ZERO;
        BigDecimal newRent = null;
        BigDecimal percent = null;
        List<LeaseLine> predecessorLines = null;
        if (r.lines() != null) {
            lines = new ArrayList<>(r.lines());
            sources = List.of();
            skipped = List.of();
        } else {
            Copied copied = copiedLines(predecessor, r);
            lines = new ArrayList<>(copied.lines());
            sources = copied.sources();
            skipped = copied.skippedOneOff();
            predecessorLines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(predecessor.getId());
            LeaseLine contractRent = LeaseService.contractRentLine(predecessor, predecessorLines);
            int rentIndex = contractRent == null ? -1 : sources.indexOf(contractRent);
            if (rentIndex >= 0) {
                // PR #358 R1 P2-3: the base is what the renter pays — headline less the
                // discount — because the discount does not renew. A NONE renewal keeps
                // that rent; a percentage and the notice are measured net to net.
                // PR #359 R1 P2-1: a credit addendum cut the rent — the renter pays the
                // reduced rate, and that is what a renewal carries on and escalates
                // (follow-up ruling R7: from the credit's headline; see netRent).
                NetRent now = netRent(contractRent, effectiveTerms.effectiveLines(predecessor, null));
                dropped = now.discount();
                base = now.net();
                newRent = switch (mode) {
                    case NONE -> base;
                    case AMOUNT -> {
                        if (change.newRentAmount() == null || change.newRentAmount().signum() <= 0) {
                            throw new BusinessRuleViolationException("Enter the new rent amount.");
                        }
                        // Break-it round 1 (money) F2: checked after rounding, not before —
                        // 0.001 passed "> 0" and drafted a successor with RENT 0.00.
                        yield com.datagami.rentaxis.api.validation.MoneyAmounts.requirePositive(
                                change.newRentAmount().setScale(2, java.math.RoundingMode.HALF_UP));
                    }
                    case PERCENT -> {
                        if (change.percent() == null) {
                            throw new BusinessRuleViolationException("Enter the rent change in percent.");
                        }
                        // #99 R1: measured against the term the contract rent was priced for.
                        // After an extension the lease runs longer than that rent covers, so
                        // a 12-month renewal of an extended 12-month contract is a like-for-like
                        // escalation, and a 15-month one would stretch a year's rent over 15.
                        LocalDate[] priced = contractRentTerm(predecessor, predecessorLines, contractRent);
                        if (!sameTermLength(priced[0], priced[1], r.startDate(), r.endDate())) {
                            throw new BusinessRuleViolationException(
                                    "The term length changed; enter the new rent amount instead of a percentage.");
                        }
                        // Whole AED, half up (PACT contracts are whole-dirham; product decision).
                        BigDecimal factor = BigDecimal.ONE.add(change.percent().movePointLeft(2));
                        BigDecimal escalated = base.multiply(factor).setScale(0, java.math.RoundingMode.HALF_UP);
                        if (escalated.signum() <= 0) {
                            throw new BusinessRuleViolationException("The rent change leaves no rent to charge.");
                        }
                        // F3: 1,000,000 % is not a rent the ledger can hold.
                        yield com.datagami.rentaxis.api.validation.MoneyAmounts.requirePositive(escalated.setScale(2));
                    }
                };
                if (base.signum() > 0) {
                    percent = newRent.subtract(base).multiply(BigDecimal.valueOf(100))
                            .divide(base, 3, java.math.RoundingMode.HALF_UP);
                    // F3: the change is stored as numeric(7,3); past that it overflowed
                    // into a 409 "conflict" rather than saying what was wrong.
                    if (percent.abs().compareTo(MAX_CHANGE_PERCENT) > 0) {
                        throw new BusinessRuleViolationException("The rent change is too large (more than "
                                + MAX_CHANGE_PERCENT.toPlainString() + " %). Check the new rent.");
                    }
                }
                // Concessions do not renew (spec §4a): the discount resets to 0, and the
                // successor starts with no rent-free period.
                LeaseLineInput in = lines.get(rentIndex);
                lines.set(rentIndex, new LeaseLineInput(in.chargeTypeId(), in.chargeTypeCode(), newRent,
                        BigDecimal.ZERO, in.narration(), in.vatApplicable(), in.creditAccountId(),
                        in.periodStart(), in.periodEnd()));
            } else if (mode != RenewLeaseRequest.RentChange.Mode.NONE) {
                throw new BusinessRuleViolationException("The lease being renewed has no contract rent line to revise.");
            }
        }
        // Spec §4d: charges added to this renewal — ordinary lines on the draft.
        if (r.additionalLines() != null) {
            for (LeaseLineInput extra : r.additionalLines()) {
                if (extra != null) lines.add(extra);
            }
        }
        BigDecimal warn = warnPercentFor(predecessor);
        boolean changed = mode != RenewLeaseRequest.RentChange.Mode.NONE;
        // PR #509 R2: the notice threshold is a yearly increase. When the terms are not both a year (an
        // extension, or a rent priced for another term) the headline change compares a term's rent with a
        // year's, so the warning is measured on the annual rents instead, as the approval form prints them.
        BigDecimal warnBasis = percent;
        if (warn != null && percent != null) {
            AnnualChange annual = annualChange(predecessor, predecessorLines, newRent, r.startDate(), r.endDate());
            if (annual != null) warnBasis = annual.percent();
        }
        boolean exceeds = warn != null && warnBasis != null && warnBasis.compareTo(warn) > 0;
        // Spec 2026-11-25 §14.2: the same base as above, with the term it was priced for; the explicit-lines and
        // extra-charge paths are measured too, so no shape of request escapes the cap.
        List<LeaseLineInput> drafted = List.copyOf(lines);
        IndexAssessment index = assess(predecessor, () -> renewingRent(predecessor),
                b -> rentOf(drafted), r.startDate(), r.endDate());
        return new RenewalPlan(base, newRent, changed ? percent : null, changed, drafted, sources,
                skipped, warn, exceeds, dropped, index);
    }

    /**
     * Same length in whole calendar months and days: 24/09→23/09 and 01/10→30/09 are both 12 months.
     * A whole-month term by {@link #termEnd}'s convention is its number of months, so
     * 29/02/2028→28/02/2029 and 01/03/2029→28/02/2030 are both 12 (review of R4-B M5; the
     * web's {@code leaseMath.sameTermEnd} proposes exactly that).
     */
    static boolean sameTermLength(LocalDate oldStart, LocalDate oldEnd, LocalDate newStart, LocalDate newEnd) {
        Integer oldMonths = wholeMonthTerm(oldStart, oldEnd);
        if (oldMonths != null && oldMonths.equals(wholeMonthTerm(newStart, newEnd))) return true;
        java.time.Period a = java.time.Period.between(oldStart, oldEnd.plusDays(1)).normalized();
        java.time.Period b = java.time.Period.between(newStart, newEnd.plusDays(1)).normalized();
        return a.toTotalMonths() == b.toTotalMonths() && a.getDays() == b.getDays();
    }

    /**
     * The end of a term of {@code months} whole months from {@code start}: the day before
     * the anniversary. The anniversary of a day the target month lacks (29 February) is the
     * day after that month's last day, so the term ends on the last day: 29/02/2028 + 12
     * months ends 28/02/2029, not 27/02 (review of R4-B M5). The web's {@code leaseMath.termEnd}.
     */
    static LocalDate termEnd(LocalDate start, int months) {
        LocalDate anniversary = start.plusMonths(months);
        return anniversary.getDayOfMonth() < start.getDayOfMonth() ? anniversary : anniversary.minusDays(1);
    }

    /** The whole months {@code start..end} runs by {@link #termEnd}'s convention, or null. Public for the contract pack. */
    public static Integer wholeMonthTerm(LocalDate start, LocalDate end) {
        if (start == null || end == null || end.isBefore(start)) return null;
        long m = java.time.temporal.ChronoUnit.MONTHS.between(start, end.plusDays(1));
        for (long c = m; c <= m + 1; c++) {
            if (c > 0 && termEnd(start, (int) c).equals(end)) return (int) c;
        }
        return null;
    }

    private com.datagami.rentaxis.domain.repository.RentCollectionSettingsRepository rentSettings;

    @org.springframework.beans.factory.annotation.Autowired
    public void setRentSettings(com.datagami.rentaxis.domain.repository.RentCollectionSettingsRepository repo) {
        this.rentSettings = repo;
    }

    private BigDecimal warnPercentFor(Lease lease) {
        if (rentSettings == null || lease.getUnit() == null || lease.getUnit().getProperty() == null) return null;
        return rentSettings.findByPropertyId(lease.getUnit().getProperty().getId())
                .map(com.datagami.rentaxis.domain.entity.RentCollectionSettings::getRenewalIncreaseWarnPercent)
                .orElse(null);
    }

    /**
     * The successor's header: the request's dates, everything else inherited.
     *
     * <p>Payment terms, instalment distribution, payment methods, a grace period
     * set on the lease (an inherited one is re-read from the property) and the VAT
     * flag carry over because they describe <em>how this landlord
     * bills this renter</em> and have not changed just because the year has. The
     * Ejari number deliberately does not: a renewal is registered afresh, and
     * copying last year's would put a stale registration on a live contract.</p>
     */
    private CreateLeaseDTO successorHeader(Lease predecessor, RenewLeaseRequest r) {
        CreateLeaseDTO dto = new CreateLeaseDTO();
        dto.setUnitId(predecessor.getUnit().getId());
        dto.setRenterId(predecessor.getRenter().getId());
        dto.setStartDate(r.startDate());
        dto.setEndDate(r.endDate());
        dto.setContractDate(r.contractDate());
        dto.setFirstDueDate(r.startDate());
        dto.setPaymentTerms(predecessor.getPaymentTerms());
        dto.setInstallmentDistribution(predecessor.getInstallmentDistribution());
        dto.setPaymentMethod(predecessor.getPaymentMethod() != null
                ? predecessor.getPaymentMethod().name() : null);
        dto.setDepositPaymentMethod(predecessor.getDepositPaymentMethod() != null
                ? predecessor.getDepositPaymentMethod().name() : null);
        // A grace the predecessor inherited is the building's policy, and the
        // successor takes the policy as it stands now; one set on the lease was
        // agreed with this renter and carries over (gap #65). Either way the new
        // lease snapshots its number when it is drafted.
        dto.setGracePeriodDays(predecessor.isGracePeriodOverridden()
                ? predecessor.getGracePeriodDays() : null);
        dto.setRentVatApplicable(predecessor.isRentVatApplicable());
        return dto;
    }

    /**
     * Last year's charges, ready to be edited.
     *
     * <p>What carries over is what the charge <em>is</em>: the type, the account it
     * credits, the amounts, a fee's narration and the VAT flag. What does not is the
     * period, because a period is about a term and this is a different term — RENT
     * lines are re-dated to the new one, and a fee's old window would be a date
     * range from a contract that has ended. A RENT line's narration goes too: it
     * names the old term ("Annual rent 01 Oct 2024 - 30 Sep 2025"), and the TCO,
     * the contract PDF and the renter's ledger would print it under the new dates.</p>
     *
     * <p>When the deposit is being carried forward, no DEPOSIT line is copied. It
     * would otherwise charge the renter a second deposit and collect it on the
     * grid, while the {@code JV} moved the first one across — the renter would have
     * paid twice for one deposit, and the liability on the books would be double
     * what the landlord holds.</p>
     *
     * <p><b>Only the contract's own lines are copied.</b> Two kinds of line on a
     * lease were not part of the contract as signed and are skipped:</p>
     * <ul>
     *   <li>an addendum's line ({@code addendumId} set) — a charge added mid-term
     *       and priced for the part of the term it covered, e.g. 4,000 of rent for
     *       February to September;</li>
     *   <li>an extension's rent line — a RENT line whose own period starts after
     *       the lease's start date. An extension always dates its rent from the day
     *       after the pre-extension end, while a contract's own rent line always
     *       starts on the lease's start date ({@code LeaseService} defaults it
     *       there, and no screen or import sets it anywhere else).</li>
     * </ul>
     * <p>Copied, either would be re-priced as a full year at its fragment amount
     * (a RENT line is re-dated to the whole new term) and charged next to the
     * contract's own rent. A charge the renter does carry on into the new term —
     * the parking bay they took by addendum — is added on the draft by the
     * operator, at the full-year price, which is a price only they know. If
     * nothing is left once these are skipped, the renewal is refused as having
     * nothing to copy.</p>
     */
    private Copied copiedLines(Lease predecessor, RenewLeaseRequest r) {
        List<LeaseLine> source = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(predecessor.getId());
        // PR #359 R1 P2-1: the terms after any credit addendum — a removed charge is not
        // copied, a reduced one is copied at its reduced amount.
        List<LeaseEffectiveTerms.EffectiveLine> effective = effectiveTerms.effectiveLines(predecessor, null);
        List<LeaseLineInput> copied = new ArrayList<>(source.size());
        List<LeaseLine> copiedFrom = new ArrayList<>(source.size());
        List<LeaseLine> skipped = new ArrayList<>();
        for (LeaseLine line : source) {
            ChargeType type = line.getChargeType();
            ChargeBehaviour behaviour = type != null ? type.getBehaviour() : null;
            if (r.carryDepositForward() && behaviour == ChargeBehaviour.DEPOSIT) {
                continue;
            }
            boolean rent = behaviour == ChargeBehaviour.RENT;
            // Changeset 219: the contract's additional bay carries over as a proposal for
            // the whole new term, priced at the day rate it was rented at. Before the
            // extension test below: a bay rented from month 3 starts after the lease and
            // is not an extension's charge.
            if (line.getParkingSpot() != null && line.getAddendumId() == null) {
                LeaseEffectiveTerms.EffectiveLine bayEff = effectiveTerms.of(effective, line);
                if (bayEff != null && bayEff.removed()) continue;
                copiedFrom.add(line);
                copied.add(bayProposal(line, bayEff != null && bayEff.credited() ? bayEff.headline()
                        : line.getGrossAmount(), r.startDate(), r.endDate()));
                continue;
            }
            // F14-18: a periodic fee an extension charged is dated to its window,
            // exactly like the extension's rent, and is left behind the same way.
            boolean periodic = behaviour == ChargeBehaviour.FEE && type.getRecognition() != null
                    && type.getRecognition().recurs();
            if (line.getAddendumId() != null || ((rent || periodic) && isExtensionLine(line, predecessor))) {
                continue;
            }
            // Spec §4c: a one-off fee (admin fee, last year's renewal fee) was charged
            // once for that contract; the renewal reports it rather than re-charging it.
            if (behaviour == ChargeBehaviour.FEE && type.getRecognition() != null && !type.getRecognition().recurs()) {
                skipped.add(line);
                continue;
            }
            LeaseEffectiveTerms.EffectiveLine eff = effectiveTerms.of(effective, line);
            if (eff != null && eff.removed()) {
                continue;
            }
            boolean credited = eff != null && eff.credited();
            copiedFrom.add(line);
            copied.add(new LeaseLineInput(
                    type != null ? type.getId() : null,
                    null,
                    credited ? eff.headline() : line.getGrossAmount(),
                    credited ? eff.discount() : line.getDiscountAmount(),
                    rent ? null : line.getNarration(),
                    line.isVatApplicable(),
                    line.getCreditAccount() != null ? line.getCreditAccount().getId() : null,
                    rent ? r.startDate() : null,
                    rent ? r.endDate() : null));
        }
        if (copied.isEmpty()) {
            throw new BusinessRuleViolationException(
                    "There is nothing to copy from the lease being renewed; send the renewal's lines explicitly.");
        }
        return new Copied(copied, copiedFrom, skipped);
    }

    /**
     * The window the contract's own rent line was priced for: its own period when it
     * carries one, else the lease's start to the day before the first extension's
     * rent window (an extension moves the lease's end, never this line's), else the
     * lease's term.
     */
    static LocalDate[] contractRentTerm(Lease lease, List<LeaseLine> lines, LeaseLine contractRent) {
        LocalDate start = contractRent.getPeriodStart() != null ? contractRent.getPeriodStart() : lease.getStartDate();
        if (contractRent.getPeriodEnd() != null) return new LocalDate[] {start, contractRent.getPeriodEnd()};
        LocalDate end = lease.getEndDate();
        for (LeaseLine l : lines) {
            if (l == contractRent || l.getAddendumId() != null || l.getChargeType() == null
                    || l.getChargeType().getBehaviour() != ChargeBehaviour.RENT || !isExtensionLine(l, lease)) continue;
            LocalDate before = l.getPeriodStart().minusDays(1);
            if (end == null || before.isBefore(end)) end = before;
        }
        return new LocalDate[] {start, end};
    }

    /**
     * The renewal's proposal for an additional bay: the same bay for the new term
     * {@code [start, end]}, at the day rate it was rented at (amount ÷ its days, the
     * per-day rule) times the new term's days. The discount does not renew. The
     * operator edits the amount, or drops the bay, in the renew dialog or on the draft.
     */
    static LeaseLineInput bayProposal(LeaseLine line, BigDecimal amount, LocalDate start, LocalDate end) {
        BigDecimal gross = amount == null ? BigDecimal.ZERO : amount;
        if (line.getPeriodStart() != null && line.getPeriodEnd() != null && start != null && end != null) {
            long oldDays = java.time.temporal.ChronoUnit.DAYS.between(line.getPeriodStart(), line.getPeriodEnd()) + 1;
            long newDays = java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1;
            if (oldDays > 0 && newDays != oldDays) {
                gross = gross.multiply(BigDecimal.valueOf(newDays))
                        .divide(BigDecimal.valueOf(oldDays), 2, java.math.RoundingMode.HALF_UP);
            }
        }
        ChargeType type = line.getChargeType();
        return new LeaseLineInput(type != null ? type.getId() : null, null, gross, BigDecimal.ZERO,
                line.getNarration(), line.isVatApplicable(),
                line.getCreditAccount() != null ? line.getCreditAccount().getId() : null,
                start, end, null, line.getParkingSpot().getId());
    }

    /** A RENT line dated from after the lease's start — only an extension writes one. */
    private static boolean isExtensionLine(LeaseLine line, Lease lease) {
        return line.getPeriodStart() != null && lease.getStartDate() != null
                && line.getPeriodStart().isAfter(lease.getStartDate());
    }

    // ------------------------------------------------------------------
    // extend
    // ------------------------------------------------------------------

    /** Sim r23 S23-02: the tax invoice for the VAT a CONTRACT lease's extension declares. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.core.service.vat.VatTaxPointService vatTaxPoints;

    /**
     * Make a posted lease run longer, and charge for the extra time (spec §6.7).
     *
     * <p><b>Additive.</b> The original {@code TCO} is not reversed and
     * {@code lease.postingJournalId} is not repointed: it still names the entry
     * that raised the original term, which is the entry an amendment would reverse.
     * The extension's own {@code TCO} is found the way every other journal on a
     * lease is found — {@code sourceType LEASE}, {@code sourceId} the lease — so a
     * second column on the lease would have been a third place for the same fact,
     * and a lease extended twice has no column to put the third entry in anyway.</p>
     *
     * <p><b>Validated before anything is written, in two stages.</b> The shape of
     * the request — the date, the behaviours, the rows, Σ cheques against Σ lines
     * including VAT, and the period lock — is checked with nothing persisted at
     * all. The lines and rows are then written, and the accounts they resolve to
     * are checked before the first journal, because "which leaf does this line
     * credit" is a question only the persisted row can answer and
     * {@code LeaseService} is the only correct place to answer it. No entry number
     * is consumed until every check has passed, and the whole thing is one
     * transaction regardless.</p>
     */
    @Transactional
    public PostLeaseResponse extend(UUID leaseId, ExtendLeaseRequest r) {
        Lease lease = postingService.lockLease(leaseId);
        leaseAccessPolicy.requireManageable(lease);

        if (lease.getStatus() != LeaseStatus.ACTIVE) {
            throw new BusinessRuleViolationException(
                    "Only an ACTIVE lease can be extended; this one is " + lease.getStatus() + ".");
        }
        if (r == null || r.newEndDate() == null) {
            throw new BusinessRuleViolationException("The extension needs a new end date");
        }
        // PR #533 review: an extension only carries the term on; a bay is rented by
        // addendum, which reserves it and makes its parking contract.
        if (r.lines() != null && r.lines().stream().anyMatch(l -> l != null && l.parkingSpotId() != null)) {
            throw new BusinessRuleViolationException("An extension cannot rent a parking bay. Add the bay with an addendum.",
                    "parking.extensionBay", java.util.Map.of());
        }
        LocalDate previousEnd = lease.getEndDate();
        if (!r.newEndDate().isAfter(previousEnd)) {
            throw new BusinessRuleViolationException(
                    "The new end date must be after the current one (" + previousEnd + ")");
        }
        // The extended term runs from the lease's own start to the new end.
        LeaseService.requireSaneTerm(lease.getStartDate(), r.newEndDate());
        // P2-1: the longer term must not run into the next lease on the unit.
        leaseService.requireExtensionFree(lease, r.newEndDate());
        LocalDate entryDate = r.contractDate() != null ? r.contractDate() : LocalDate.now();
        // Break-it R3 money3 sweep: the addendum's TCO and its new rows' PDRs post on these dates.
        manualDates.require(com.datagami.rentaxis.core.service.ledger.PostingDatePath.LEASE_ADDENDUM, entryDate);
        if (r.cheques() != null) for (ChequeRowInput row : r.cheques()) if (row != null) manualDates.require(com.datagami.rentaxis.core.service.ledger.PostingDatePath.LEASE_ADDENDUM, row.postingDate());
        LocalDate windowStart = previousEnd.plusDays(1);
        // Break-it R4 money4 F5: the new months are recognised month by month, and the
        // close skips every row inside the period lock — an extension starting inside
        // it would leave those months PLANNED for ever (income never recognised, the
        // advance rent never released). Refused like a transfer or a termination into
        // the lock: re-open the period first, or let the contract end and renew.
        LocalDate locked = postingService.booksLockedThrough();
        if (locked != null && !windowStart.isAfter(locked)) {
            String from = windowStart.format(DMY_EXT);
            String through = locked.format(DMY_EXT);
            throw new BusinessRuleViolationException("Cannot extend from " + from + ": books are locked through "
                    + through + ", and the extension's months up to then could never be recognised. Re-open the"
                    + " period first, or renew the contract instead.",
                    "lease.extendIntoLock", java.util.Map.of("from", from, "locked", through));
        }

        // ---- stage 1: the request, with nothing written -------------------
        List<LeaseLineInput> inputs = charges.dated(r.lines(), windowStart, r.newEndDate(),
                AdditionalCharges.Act.EXTENSION);
        BigDecimal charged = charges.valueOf(inputs, lease);

        List<ChequeRowInput> rows = r.cheques() == null ? List.of() : r.cheques();
        charges.requireCovered(rows, charged, AdditionalCharges.Act.EXTENSION);

        List<String> lockErrors = postingService.periodLockErrors(entryDate, List.of());
        if (!lockErrors.isEmpty()) {
            throw new BusinessRuleViolationException(String.join(" ", lockErrors));
        }

        // ---- stage 2: rows exist, journals do not --------------------------
        List<LeaseLine> newLines = leaseService.appendLines(lease, inputs);
        List<Cheque> newRows = chequeGeneration.appendRows(lease, rows, entryDate, newLines);

        LeasePostingService.LinePlan plan = postingService.planLines(lease, newLines);
        Set<AccountRole> missing = postingService.unmappedRoles(lease, newLines, newRows);
        List<String> problems = new ArrayList<>(plan.errors());
        // The rows' own posting dates may fall outside the extension's: a row dated
        // in a closed month would be refused by PostingService halfway through
        // registering the set, after the TCO had gone in.
        problems.addAll(postingService.periodLockErrors(entryDate, newRows));
        // VAT per instalment on the new rows (review P2-2): Σ, TRN, and no tax point
        // inside the locked period, where it would never post.
        problems.addAll(postingService.newRowsVatErrors(lease, newLines, newRows));
        // #80 on every door that registers paper, not only the first post: a
        // post-dated cheque needs its number. LeaseChequeRegistrar.register refuses
        // one anyway; listing it here puts it beside every other problem at once.
        problems.addAll(LeaseChequeRegistrar.missingNumbers(newRows));
        // Changeset 210 (9 Dec ruling): and its MICR line's routing and account numbers.
        problems.addAll(LeaseChequeRegistrar.missingMicrs(newRows));
        // Sim r23 S23-02: on a CONTRACT-timing lease the extension's TCO declares its VAT at
        // once, so it issues a tax invoice exactly as an addendum does (S16-04), and needs the
        // supplier's TRN. A date in a filed VAT period is refused by the TCO's own journal lock.
        java.math.BigDecimal extensionVat = InstalmentVat.contractVat(newLines);
        boolean contractVat = lease.getVatTiming() == com.datagami.rentaxis.domain.entity.enums.VatTiming.CONTRACT
                && extensionVat.signum() > 0;
        if (contractVat && !postingService.hasSupplierTrn(lease)) {
            problems.add("This extension charges VAT, so it issues a tax invoice, and the organisation has no TRN."
                    + " Add the TRN to the organisation's details first.");
        }
        if (problems.isEmpty() && !missing.isEmpty()) {
            throw new UnmappedAccountRoleException(missing, LeasePostingService.propertyIdOf(lease));
        }
        if (!missing.isEmpty()) {
            problems.add(new UnmappedAccountRoleException(missing, LeasePostingService.propertyIdOf(lease)).getMessage());
        }
        if (!problems.isEmpty()) {
            throw new BusinessRuleViolationException(String.join(" ", problems));
        }

        // ---- stage 3: the journals ----------------------------------------
        JournalEntry tco = postingService.postTco(lease, plan.pairs(), entryDate,
                "Extension to " + r.newEndDate());
        for (Cheque row : newRows) {
            chequeRegistrar.register(lease, row);
        }
        if (contractVat && vatTaxPoints != null) {
            vatTaxPoints.recordChargeVat(lease, entryDate, tco.getId(),
                    InstalmentVat.contractTaxable(newLines), extensionVat);
        }

        // Sim r23 S23-01: the provenance of the original term, recorded once (the first
        // extension); the contract's own undated lines stay charged for it.
        if (lease.getOriginalEndDate() == null) lease.setOriginalEndDate(previousEnd);
        lease.setEndDate(r.newEndDate());
        // After the end date, so totalDays counts the term the lease now has.
        leaseService.syncDerivedTotals(lease);
        leaseRepository.save(lease);

        leaseService.recordLeaseEvent(lease, LeaseStatus.ACTIVE, LeaseStatus.ACTIVE,
                "Lease extended from " + previousEnd + " to " + r.newEndDate()
                        + ", posted as " + tco.getEntryNumber());
        // Scale PR C ruling: extending clears the soft "not renewing" mark.
        if (renewalMarks != null) renewalMarks.clearOnContinuation(lease.getId());
        events.publishEvent(new LeaseExtendedEvent(lease.getTenantId(), lease.getId(),
                previousEnd, r.newEndDate(), newLines.stream().map(LeaseLine::getId).toList()));

        return postingService.response(lease, tco,
                chequeRepository.findByLease_IdOrderBySeqNoAsc(lease.getId()));
    }
}
