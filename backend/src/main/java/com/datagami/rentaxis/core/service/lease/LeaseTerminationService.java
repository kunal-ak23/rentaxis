package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminationPreviewDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.service.vat.VatTaxPointService;
import com.datagami.rentaxis.domain.entity.enums.VatTiming;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.TenantFiscalSettings;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.TenantFiscalSettingsRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Ending a tenancy on a date (spec §9.1).
 *
 * <p>Three things happen and they are one act:</p>
 * <ol>
 *   <li><b>The paper goes back.</b> Every uncleared instrument dated after
 *       {@code T} has its {@code PDR} reversed and goes RETURNED; ones dated on or
 *       before it are kept, because that money was already due. Finance can flip
 *       any row before confirming.</li>
 *   <li><b>The schedule is cut.</b> Recognition is truncated at {@code T}
 *       ({@code RecognitionService.truncateForTermination}) and the advance rent
 *       that will never be earned is handed back as one {@code TCR}:
 *       {@code Dr Advance Rent / Cr Rent Receivable}, plus
 *       {@code Dr Output VAT / Cr Rent Receivable} for the tax that rent was
 *       charged at, where the line was VAT-bearing.</li>
 *   <li><b>The contract closes.</b> TERMINATED, dated {@code T}, and the unit is
 *       released unless another lease still holds it.</li>
 * </ol>
 *
 * <p>After (1) and (2) the renter's rent receivable reads exactly
 * <em>earned − received</em>, which is the number the settlement statement is
 * built on (spec §9.2) and the reason the three steps cannot be split across
 * transactions. They are not: this whole method is one transaction, and the
 * replacement {@code CIL} the truncation may repost is deliberately posted through
 * {@code RecognitionPoster.postJoining} rather than the month-end run's
 * {@code REQUIRES_NEW} entry point — otherwise a refused {@code TCR} would roll
 * everything back except that one journal, and leave a lease with its rent
 * recognised to {@code T} and its cheques still on the register.</p>
 *
 * <p><b>Order inside the transaction is deliberate</b> and is the same order
 * posting and amendment take: the lease row is locked first, then everything is
 * validated, then the cheques, then the recognition, then the {@code TCR}, then
 * the status. Locking first means two clerks terminating the same lease queue up
 * rather than both reading an ACTIVE row.</p>
 */
@Service
public class LeaseTerminationService {

    /** A contract that can still be ended. EXPIRED and RENEWED ones are settled, not terminated. */
    private static final Set<LeaseStatus> TERMINABLE = EnumSet.of(LeaseStatus.ACTIVE, LeaseStatus.NOTICE_GIVEN);

    private final LeaseRepository leaseRepository;
    private final ChequeRepository chequeRepository;
    private final TenantFiscalSettingsRepository fiscalSettings;
    private final LeasePostingService leasePostingService;
    private final LeaseService leaseService;
    private final ChequeService chequeService;
    private final RecognitionService recognitionService;
    private final PostingService postingService;
    private final LedgerQueryService ledgerQueryService;
    private final AccountResolver accountResolver;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final Clock clock;
    private final VatTaxPointService vatTaxPoints;

    /** Break-it R3 money3: the shared posting-date policy ({@link com.datagami.rentaxis.core.service.ledger.PostingDatePath}), on the app clock. */
    private com.datagami.rentaxis.core.service.ledger.ManualPostingDates manualDates =
            com.datagami.rentaxis.core.service.ledger.ManualPostingDates.system();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setManualPostingDates(com.datagami.rentaxis.core.service.ledger.ManualPostingDates manualDates) {
        this.manualDates = manualDates;
    }

    /** Review #550: a closed-period termination's VAT may not land in a filed VAT return. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.core.service.vat.VatPeriodLock vatLock;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.LeaseLineRepository leaseLines;

    /** Review #550: dates in a coded refusal's arguments, as every other serverText argument. */
    private static final java.time.format.DateTimeFormatter DMY =
            java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy", java.util.Locale.ENGLISH);

    /** PR #397 R1-P2-2: cheque responses carry the ledger's facts (due, ledgerSettled, openAmount). */
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.datagami.rentaxis.core.service.cheque.ChequeQueryService> chequeQueries;

    public LeaseTerminationService(LeaseRepository leaseRepository,
                                   ChequeRepository chequeRepository,
                                   TenantFiscalSettingsRepository fiscalSettings,
                                   LeasePostingService leasePostingService,
                                   LeaseService leaseService,
                                   ChequeService chequeService,
                                   RecognitionService recognitionService,
                                   PostingService postingService,
                                   LedgerQueryService ledgerQueryService,
                                   AccountResolver accountResolver,
                                   LeaseAccessPolicy leaseAccessPolicy,
                                   Clock clock,
                                   VatTaxPointService vatTaxPoints) {
        this.leaseRepository = leaseRepository;
        this.chequeRepository = chequeRepository;
        this.fiscalSettings = fiscalSettings;
        this.leasePostingService = leasePostingService;
        this.leaseService = leaseService;
        this.chequeService = chequeService;
        this.recognitionService = recognitionService;
        this.postingService = postingService;
        this.ledgerQueryService = ledgerQueryService;
        this.accountResolver = accountResolver;
        this.leaseAccessPolicy = leaseAccessPolicy;
        this.clock = clock;
        this.vatTaxPoints = vatTaxPoints;
    }

    // ------------------------------------------------------------------
    // preview
    // ------------------------------------------------------------------

    /**
     * What terminating on {@code t} would do, with nothing written.
     *
     * <p>Readable rather than manageable: a property manager may look at the
     * consequences of ending a tenancy in a building they run. Only the finance
     * roles may press the button (see the controller's role gate), which is why
     * {@link #terminate} asks a different question.</p>
     */
    @Transactional(readOnly = true)
    public TerminationPreviewDTO preview(UUID leaseId, LocalDate t) {
        return preview(leaseId, t, true);
    }

    /**
     * @param closedPeriodForAdmins false for the bulk screen: a contract ending inside the
     *                              period lock is refused there for everyone, and back-dated one
     *                              at a time on the single termination page (14 Dec 2026).
     */
    @Transactional(readOnly = true)
    public TerminationPreviewDTO preview(UUID leaseId, LocalDate t, boolean closedPeriodForAdmins) {
        Lease lease = lease(leaseId);
        leaseAccessPolicy.requireReadable(lease);
        validate(lease, t, false, closedPeriodForAdmins);

        Split split = defaultSplit(chequeRepository.findByLease_IdOrderBySeqNoAsc(leaseId), t);
        RecognitionService.TerminationRecognition plan = recognitionService.previewTermination(leaseId, t);
        // #369 R1 nit: listed for the review screen; terminate refuses it with the same words.
        List<String> problems = new java.util.ArrayList<>();
        // #372 review P2-1: listed here, refused by terminate with the same words.
        String amended = leasePostingService.beforeAmendmentProblem(leaseId, t, "a termination");
        if (amended != null) problems.add(amended);
        // 14 Dec 2026: a date before the last recognised day takes income back; the screen
        // says what, and who may confirm it.
        TerminationPreviewDTO.Backdating backdating = backdating(lease, t);
        if (backdating != null && !backdating.callerMayBackdate()) problems.add(backdatingRefusal(t, backdating));
        try {
            requireTrnForCreditNote(lease, plan.unearnedVat(), plan.unearnedVatContract());
        } catch (BusinessRuleViolationException e) {
            problems.add(e.getMessage());
        }
        VatTaxPointService.TerminationVat vat = vatTaxPoints.previewTermination(leaseId, t, plan.unearnedVat());
        return new TerminationPreviewDTO(
                t,
                plan.earnedThrough(),
                plan.recognisedSoFar(),
                plan.unearned(),
                plan.unearnedVat(),
                dtos(split.toReturn(), lease),
                dtos(split.toKeep(), lease),
                dtos(split.bounced(), lease),
                receivableAfter(lease, split.toReturn(), plan.unearned().add(plan.unearnedVat())),
                new TerminationPreviewDTO.VatSettlement(vat.dueByT(), vat.pending(), vat.reversedFromDeferred(),
                        vat.declaredAtT(), vat.creditedBack()),
                problems,
                renewalNotices(leaseId),
                backdating);
    }

    // ------------------------------------------------------------------
    // back-dated termination (client feedback, 14 Dec 2026)
    // ------------------------------------------------------------------

    /**
     * The note a termination writes on each cheque it hands back. Review #550: the
     * settlement's "PDCs returned" counts only the cheques carrying it, not one a credit
     * addendum handed back earlier.
     */
    public static String chequeReturnReason(LocalDate t) {
        return "Contract terminated " + t;
    }

    /** The 422 code of a back-dated termination by a role that may not back-date. */
    public static final String BACKDATED_NEEDS_ADMIN = "termination.backdatedNeedsAdmin";

    /**
     * What ending the lease on {@code t} does to income already recognised, or null when
     * nothing: {@code t} is on or after the last recognised day and outside the period lock.
     */
    private TerminationPreviewDTO.Backdating backdating(Lease lease, LocalDate t) {
        LocalDate lastRecognised = recognitionService.lastRecognisedDay(lease.getId());
        LocalDate locked = booksLockedThrough();
        boolean closed = locked != null && !t.isAfter(locked);
        boolean backdated = lastRecognised != null && t.isBefore(lastRecognised);
        if (!backdated && !closed) return null;
        BigDecimal reversed = backdated ? recognitionService.overRecognisedAfter(lease.getId(), t)
                : BigDecimal.ZERO.setScale(2);
        return new TerminationPreviewDTO.Backdating(lastRecognised, backdated, reversed,
                backdated ? t.plusDays(1) : null, backdated ? lastRecognised : null,
                postingDate(lease, t), closed, locked, callerIsOrgAdmin());
    }

    /**
     * The date this termination's journals post on: {@code t}, or — when {@code t} is
     * inside the period lock — the first open day. The lock (moved by a user or by the
     * year-end close) is never written into; the reversal of a closed month's income
     * lands in the first month that is still open.
     *
     * <p>Review #550: on a lease that carries VAT, the first open day is also outside
     * any filed VAT return — the TCR credits VAT back, and a filed return cannot
     * change ({@code vat.periodFiled}). The VAT then shows on the next return, which
     * is where that refusal tells the user to date a correction.</p>
     */
    private LocalDate postingDate(Lease lease, LocalDate t) {
        LocalDate locked = booksLockedThrough();
        if (locked == null || t.isAfter(locked)) return t;
        LocalDate first = locked.plusDays(1);
        return vatLock != null && carriesVat(lease) ? vatLock.firstOpenDate(lease.getTenantId(), first) : first;
    }

    private boolean carriesVat(Lease lease) {
        if (lease.isRentVatApplicable()) return true;
        return leaseLines != null && leaseLines.findByLease_IdOrderBySeqNoAsc(lease.getId()).stream()
                .anyMatch(l -> LeaseVat.vatOf(l).signum() > 0);
    }

    private static String backdatingRefusal(LocalDate t, TerminationPreviewDTO.Backdating b) {
        if (b.periodClosed()) {
            return "Cannot terminate on " + t + ": books are locked through " + b.booksLockedThrough()
                    + ". Only an organisation admin can end a contract on a date inside a closed period.";
        }
        return "Only an organisation admin can terminate on " + t + ": income is already recognised through "
                + b.lastRecognisedDay() + ", and ending the contract earlier reverses "
                + b.revenueReversed().toPlainString() + " of it.";
    }

    /** TENANT_ADMIN or SUPER_ADMIN: the roles that may end a contract before its last recognised day. */
    static boolean callerIsOrgAdmin() {
        org.springframework.security.core.Authentication auth =
                org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return false;
        return auth.getAuthorities().stream().map(org.springframework.security.core.GrantedAuthority::getAuthority)
                .anyMatch(a -> a.equals("ROLE_TENANT_ADMIN") || a.equals("ROLE_SUPER_ADMIN"));
    }

    private void requireMayBackdate(Lease lease, LocalDate t) {
        TerminationPreviewDTO.Backdating b = backdating(lease, t);
        if (b != null && !b.callerMayBackdate()) {
            throw new BusinessRuleViolationException(backdatingRefusal(t, b), BACKDATED_NEEDS_ADMIN,
                    Map.of("date", DMY.format(t),
                            "lastRecognised", b.lastRecognisedDay() == null ? "" : DMY.format(b.lastRecognisedDay())));
        }
    }

    // ------------------------------------------------------------------
    // terminate
    // ------------------------------------------------------------------

    /** End the contract on {@code r.terminationDate()}. One transaction; see the class note. */
    @Transactional
    public LeaseDTO terminate(UUID leaseId, TerminateLeaseRequest r, UUID byUser) {
        return terminate(leaseId, r, byUser, true);
    }

    /** @param closedPeriodForAdmins see {@link #preview(UUID, LocalDate, boolean)}. */
    @Transactional
    public LeaseDTO terminate(UUID leaseId, TerminateLeaseRequest r, UUID byUser, boolean closedPeriodForAdmins) {
        if (r == null || r.terminationDate() == null) {
            throw new BusinessRuleViolationException("A termination needs a date");
        }
        LocalDate t = r.terminationDate();

        Lease lease = leasePostingService.lockLease(leaseId);
        leaseAccessPolicy.requireManageable(lease);
        validate(lease, t, true, closedPeriodForAdmins);
        // 14 Dec 2026: ending the contract before its last recognised day takes income
        // back — an organisation admin's call, not every finance role's.
        requireMayBackdate(lease, t);
        // T itself, unless T is inside the period lock: then the first open day.
        LocalDate on = postingDate(lease, t);

        List<Cheque> register = chequeRepository.findByLease_IdOrderBySeqNoAsc(leaseId);
        List<Cheque> toReturn = chosenReturns(register, r, t);
        // Everything this is about to write, priced before the first write. A
        // recognition reversal carries the later of T and the entry's own date
        // (see RecognitionService.reversalDate), so a month closed after T files
        // on its own month-end, and that date has to be open too.
        RecognitionService.TerminationRecognition priced = recognitionService.previewTermination(leaseId, t);
        LocalDate latest = priced.latestPostingDate();
        requireOpenPeriod(latest == null || latest.isBefore(on) ? on : latest, t);
        requireTrnForCreditNote(lease, priced.unearnedVat(), priced.unearnedVatContract());

        for (Cheque cheque : toReturn) {
            // An abandoned checkout is not money and the contract it belonged to is
            // ending: the row goes back to REGISTERED first, which is the only status
            // returnToTenant accepts and the one it came from.
            if (cheque.getStatus() == ChequeStatus.ONLINE_PENDING) {
                chequeService.revertOnlinePending(cheque.getId());
            }
            chequeService.returnToTenant(cheque.getId(), on, chequeReturnReason(t));
        }

        RecognitionService.TerminationRecognition plan = recognitionService.truncateForTermination(leaseId, t, on);
        // Steps 1–2 of spec 2026-09-24 §1: the tax points due by T post now, the rest
        // are cancelled and their total P is settled on the TCR below.
        VatTaxPointService.TerminationVat vat = vatTaxPoints.settleForTermination(lease, t, plan.unearnedVat());
        UUID tcrId = postUnearnedReversal(lease, plan, vat, on, t);

        String withdrawn = discardRenewalDrafts(lease);
        return leaseService.markTerminated(leaseId, t, r.notes(), tcrId, byUser, withdrawn);
    }

    // ------------------------------------------------------------------
    // the renewal drafted before the termination (break-it round 2 F1)
    // ------------------------------------------------------------------

    /**
     * A terminated lease cannot be renewed, so a renewal drawn up from it and never
     * posted goes with it — posting it later would carry the leaving renter's deposit
     * onto a tenancy that has ended (the post refuses that too). A DRAFT is discarded;
     * one sent to the renter (PENDING_SIGNATURE, accepted or not) is withdrawn (review
     * A I2): left behind it could be neither posted nor deleted while the renter could
     * still accept it. Nothing of either is on the books.
     */
    private List<Lease> renewalSuccessors(UUID leaseId) {
        return leaseRepository.findByRenewedFromLeaseId(leaseId).stream()
                .filter(l -> l.getStatus() == LeaseStatus.DRAFT || l.getStatus() == LeaseStatus.PENDING_SIGNATURE)
                .toList();
    }

    private List<String> renewalNotices(UUID leaseId) {
        List<String> notices = new ArrayList<>();
        for (Lease s : renewalSuccessors(leaseId)) {
            String term = termOf(s);
            notices.add(s.getStatus() == LeaseStatus.DRAFT
                    ? "The renewal draft for " + term + " will be discarded: a terminated lease cannot be renewed."
                    : "The renewal for " + term + " awaiting the renter's signature will be withdrawn:"
                            + " a terminated lease cannot be renewed, and the renter will no longer see it.");
        }
        return notices;
    }

    /**
     * Discards/withdraws the unposted renewals; answers the terms of those the renter
     * had been sent to sign (joined, or null when none) — the LEASE_TERMINATED email
     * tells them it was withdrawn (review A N2). A DRAFT the renter never saw is not named.
     */
    private String discardRenewalDrafts(Lease lease) {
        List<String> sentToRenter = new ArrayList<>();
        for (Lease s : renewalSuccessors(lease.getId())) {
            String term = termOf(s);
            boolean draft = s.getStatus() == LeaseStatus.DRAFT;
            leaseService.withdrawUnpostedLease(s.getId());
            leaseService.recordLeaseEvent(lease, lease.getStatus(), lease.getStatus(), draft
                    ? "Renewal draft for " + term + " discarded on termination"
                    : "Renewal for " + term + " awaiting the renter's signature withdrawn on termination");
            if (!draft) sentToRenter.add(term);
        }
        return sentToRenter.isEmpty() ? null : String.join(", ", sentToRenter);
    }

    private static String termOf(Lease l) {
        java.time.format.DateTimeFormatter dmy = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
        return (l.getStartDate() == null ? "?" : l.getStartDate().format(dmy)) + " – "
                + (l.getEndDate() == null ? "?" : l.getEndDate().format(dmy));
    }

    // ------------------------------------------------------------------
    // unit transfer (spec 2026-09-24 §2)
    // ------------------------------------------------------------------

    /** What ending A on {@code t} for a transfer does, with nothing written. */
    record TransferEnd(BigDecimal earnedThrough, BigDecimal unearned, BigDecimal unearnedVat,
                       BigDecimal receivableAfter, BigDecimal unearnedVatContract) {
    }

    /**
     * @param leaving the rows that leave A's PDCs (CARRY and RETURN): their PDRs are
     *                reversed, so their amounts come back onto A's receivable
     */
    TransferEnd previewForTransfer(Lease lease, LocalDate t, List<Cheque> leaving) {
        validate(lease, t);
        RecognitionService.TerminationRecognition plan = recognitionService.previewTermination(lease.getId(), t);
        return new TransferEnd(plan.earnedThrough(), plan.unearned(), plan.unearnedVat(),
                receivableAfter(lease, leaving, plan.unearned().add(plan.unearnedVat())), plan.unearnedVatContract());
    }

    /**
     * Spec §2: the termination core, for a transfer. The same cheque split (with
     * the CARRY bucket: PDR reversed, row TRANSFERRED), the same recognition cut and
     * the same TCR with its VAT pairs — and <b>no exit fee, no settlement
     * deduction</b>. The status change is the caller's ({@code markTransferredOut}).
     *
     * @return the TCR's id, or null when nothing was unearned
     */
    UUID endForTransfer(Lease lease, LocalDate t, List<Cheque> toReturn, List<Cheque> toCarry, String note) {
        validate(lease, t);
        RecognitionService.TerminationRecognition priced = recognitionService.previewTermination(lease.getId(), t);
        requireOpenPeriod(priced.latestPostingDate(), t);
        requireTrnForCreditNote(lease, priced.unearnedVat(), priced.unearnedVatContract());
        for (Cheque cheque : toCarry) {
            chequeService.transferOut(cheque.getId(), t, note);
        }
        for (Cheque cheque : toReturn) {
            if (cheque.getStatus() == ChequeStatus.ONLINE_PENDING) {
                chequeService.revertOnlinePending(cheque.getId());
            }
            chequeService.returnToTenant(cheque.getId(), t, note);
        }
        RecognitionService.TerminationRecognition plan = recognitionService.truncateForTermination(lease.getId(), t);
        VatTaxPointService.TerminationVat vat = vatTaxPoints.settleForTermination(lease, t, plan.unearnedVat());
        return postUnearnedReversal(lease, plan, vat, t, t);
    }

    /** S16-14 (#376 P1-1): the previous owner's VAT on an acquired lease. Setter-injected. */
    private com.datagami.rentaxis.core.service.vat.AcquiredLeaseVat acquiredVat;

    @org.springframework.beans.factory.annotation.Autowired
    void setAcquiredVat(com.datagami.rentaxis.core.service.vat.AcquiredLeaseVat acquiredVat) {
        this.acquiredVat = acquiredVat;
    }

    /**
     * PR #369 R1 P3-3: a CONTRACT lease hands the VAT on its unearned rent back on a tax
     * credit note, which needs the TRN — refused before anything is written, and by the
     * preview the same way. (An instalment lease's VAT settles through its tax points,
     * whose own post checks the TRN.)
     */
    void requireTrnForCreditNote(Lease lease, java.math.BigDecimal unearnedVat, java.math.BigDecimal onContractLines) {
        if (lease.getVatTiming() == VatTiming.INSTALMENT) return;
        // S16-14: the vendor's part of an acquired lease's VAT carries no credit note of ours.
        java.math.BigDecimal ours = unearnedVat == null || acquiredVat == null ? unearnedVat
                : unearnedVat.subtract(acquiredVat.vendorPart(lease, onContractLines));
        String problem = leasePostingService.creditNoteTrnProblem(lease, ours);
        if (problem != null) throw new BusinessRuleViolationException(problem);
    }

    /** A's rent receivable on the lease as the ledger has it now (debit positive). */
    BigDecimal receivableBalance(Lease lease) {
        return ledgerQueryService.accountLedger(receivableAccountOf(lease),
                new LedgerQueryService.LedgerFilter(null, null, null, null, lease.getId(), null)).closingBalance();
    }

    /**
     * One {@code TCR} handing the unearned advance rent — and the VAT charged on
     * it — back to the receivable.
     *
     * <p>One pair per segment that has anything left, each debiting the leaf that
     * segment's {@code TCO} actually deferred into — a line with a manual account
     * override is exactly the case where "resolve {@code ADVANCE_RENT} again"
     * strands a liability in one leaf while releasing from another.</p>
     *
     * <p><b>Plus one credit-note pair for the tax</b> when any of those lines was
     * VAT-bearing (review I-5). The {@code TCO} debited the receivable with the rent
     * <em>and</em> 5% on top of it; cutting the term short means part of that supply
     * never happened, so {@code Dr OUTPUT_VAT / Cr RENT_RECEIVABLE} for the VAT on
     * the unearned amount. Without it the receivable keeps tax on rent the renter
     * never used, spec §9.1's "receivable = earned − received" stops holding for a
     * commercial lease, and the settlement collects 5% of nothing. Residential
     * tenancies charge no VAT, so the figure is zero and no pair is added — which
     * is why every existing fixture is unchanged to the fil.</p>
     *
     * @return the journal's id, or null when nothing was unearned — a termination
     *         on the last day of the term posts no {@code TCR} at all, and an entry
     *         for zero is not a document. The VAT follows the rent: there is never
     *         VAT to credit back where there is no unearned rent to credit it on.
     */
    private UUID postUnearnedReversal(Lease lease, RecognitionService.TerminationRecognition plan,
                                      VatTaxPointService.TerminationVat vat, LocalDate t, LocalDate effective) {
        boolean instalment = lease.getVatTiming() == VatTiming.INSTALMENT;
        boolean vatToSettle = instalment && (vat.pending().signum() > 0 || vat.unearnedVat().signum() > 0);
        if (plan.unearned().signum() <= 0 && !vatToSettle) {
            return null;
        }
        // t is the posting date; a termination back-dated into a closed period posts on
        // the first open day and says which day the contract actually ended.
        String narration = t.equals(effective) ? "Unearned rent reversed on termination"
                : "Unearned rent reversed on termination effective " + effective;
        // Merged by account, not one pair per segment. An extended lease has two
        // RENT lines and both normally defer into the same leaf; a pair each would
        // put the same account on two debit lines of one journal, which is legal,
        // balanced, and a question a bookkeeper has to stop and ask. A line that
        // names its own deferral account still gets its own pair, which is the
        // distinction that actually matters.
        Map<PostingRequest.AccountRef, BigDecimal> byAccount = new LinkedHashMap<>();
        for (RecognitionService.UnearnedDeferral d : plan.deferrals()) {
            byAccount.merge(d.account(), d.amount(), BigDecimal::add);
        }
        List<PostingRequest.Pair> pairs = new ArrayList<>(byAccount.size() + 1);
        byAccount.forEach((account, amount) -> pairs.add(PostingRequest.pair(
                new PostingRequest.Line(account, PostingRequest.Side.DR, amount, null, narration),
                LeaseChequeRegistrar.crReceivable(lease, amount).withNarration(narration))));
        // The credit note, as its own pair: OUTPUT_VAT is a tenant-level role, it
        // faces the receivable and not the deferral leaf, and a bookkeeper reading
        // the entry should see the tax as a line of its own rather than folded into
        // the rent.
        BigDecimal unearnedVat = plan.unearnedVat();
        BigDecimal unearnedTaxable = plan.unearnedVatTaxable();
        if (!instalment && unearnedVat != null && unearnedVat.signum() > 0 && acquiredVat != null) {
            // S16-14 (#376 P1-1): on an acquired lease the previous owner declared this
            // VAT; they refund it — the vendor account takes it, our VAT return never sees
            // it, and no credit note of ours is issued for it.
            // #376 R1-P2-1: by source line — the vendor's share of the contract lines'
            // unearned VAT; an addendum's (and what an amendment added) stays ours.
            BigDecimal vendor = acquiredVat.vendorPart(lease, plan.unearnedVatContract());
            acquiredVat.take(lease, vendor);
            if (vendor.signum() > 0) {
                String n = "VAT the previous owner declared on unearned rent, refunded through them";
                pairs.add(PostingRequest.pair(
                        PostingRequest.dr(AccountRole.ACQUISITION_CLEARING, vendor).withNarration(n),
                        LeaseChequeRegistrar.crReceivable(lease, vendor).withNarration(n)));
                BigDecimal ours = unearnedVat.subtract(vendor);
                unearnedTaxable = unearnedTaxable == null ? null
                        : unearnedTaxable.multiply(ours).divide(unearnedVat, 2, java.math.RoundingMode.HALF_UP);
                unearnedVat = ours;
            }
        }
        if (!instalment) {
            // A legacy CONTRACT lease declared all its VAT at the TCO: the unearned
            // part is credited straight back out of OUTPUT_VAT, as it always was.
            if (unearnedVat != null && unearnedVat.signum() > 0) {
                String vatNarration = "VAT on unearned rent reversed on termination";
                pairs.add(PostingRequest.pair(
                        PostingRequest.dr(AccountRole.OUTPUT_VAT, unearnedVat).withNarration(vatNarration),
                        LeaseChequeRegistrar.crReceivable(lease, unearnedVat).withNarration(vatNarration)));
            }
        } else {
            // Spec 2026-09-24 §1 step 4. After it the lease's deferred VAT is zero,
            // the receivable has fallen by exactly U, and the lease's declared output
            // VAT is the VAT on the rent actually earned.
            if (vat.reversedFromDeferred().signum() > 0) {
                String n = "Undeclared VAT on unearned rent reversed on termination";
                pairs.add(PostingRequest.pair(
                        PostingRequest.dr(AccountRole.OUTPUT_VAT_DEFERRED, vat.reversedFromDeferred()).withNarration(n),
                        LeaseChequeRegistrar.crReceivable(lease, vat.reversedFromDeferred()).withNarration(n)));
            }
            if (vat.declaredAtT().signum() > 0) {
                String n = "VAT declared on termination for rent earned but not yet invoiced";
                pairs.add(PostingRequest.pair(
                        PostingRequest.dr(AccountRole.OUTPUT_VAT_DEFERRED, vat.declaredAtT()).withNarration(n),
                        PostingRequest.cr(AccountRole.OUTPUT_VAT, vat.declaredAtT()).withNarration(n)));
            }
            if (vat.creditedBack().signum() > 0) {
                String n = "VAT credited back on termination for rent not supplied";
                pairs.add(PostingRequest.pair(
                        PostingRequest.dr(AccountRole.OUTPUT_VAT, vat.creditedBack()).withNarration(n),
                        LeaseChequeRegistrar.crReceivable(lease, vat.creditedBack()).withNarration(n)));
            }
        }
        if (pairs.isEmpty()) {
            return null;
        }
        JournalEntry tcr = postingService.post(PostingRequest.ofPairs(
                JournalDocType.TCR,
                t,
                narration,
                LeaseChequeRegistrar.dimensions(lease, null),
                JournalSourceType.LEASE,
                lease.getId(),
                null,
                pairs));
        if (instalment) {
            // The adjustment is a tax point of its own, with its document: a tax
            // invoice for VAT declared at T, a tax credit note for VAT handed back.
            BigDecimal adjustment = vat.declaredAtT().subtract(vat.creditedBack());
            BigDecimal taxable = vat.pendingTaxable().subtract(plan.unearnedVatTaxable());
            vatTaxPoints.recordTerminationAdjustment(lease, t, adjustment, taxable, tcr.getId());
        } else if (unearnedVat != null && unearnedVat.signum() > 0) {
            // F14-11 / S16-04: the VAT handed back out of OUTPUT_VAT needs its tax credit
            // note, dated on the TCR, or the VAT return's output check cannot tie. A
            // cut-over (or pre-rule) CONTRACT lease has no invoice of ours to correct —
            // the credit note then names the contract whose tax invoice the previous
            // system issued (TaxInvoiceService.referencesFor).
            vatTaxPoints.recordTerminationAdjustment(lease, t, unearnedVat.negate(),
                    unearnedTaxable.negate(), tcr.getId());
        }
        return tcr.getId();
    }

    // ------------------------------------------------------------------
    // the cheque split
    // ------------------------------------------------------------------

    /** The three buckets a terminated lease's register falls into. */
    private record Split(List<Cheque> toReturn, List<Cheque> toKeep, List<Cheque> bounced) {
    }

    /**
     * The default: uncleared and dated after {@code t} goes back, uncleared and
     * dated on or before it stays. A BOUNCED row is neither — the instrument
     * already failed, there is nothing to hand back, and the amount is owed.
     */
    private static Split defaultSplit(List<Cheque> register, LocalDate t) {
        List<Cheque> toReturn = new ArrayList<>();
        List<Cheque> toKeep = new ArrayList<>();
        List<Cheque> bounced = new ArrayList<>();
        for (Cheque c : register) {
            if (c.getStatus() == ChequeStatus.BOUNCED) {
                bounced.add(c);
            } else if (c.getStatus().isUncleared()) {
                (c.getChequeDate() != null && c.getChequeDate().isAfter(t) ? toReturn : toKeep).add(c);
            }
        }
        return new Split(List.copyOf(toReturn), List.copyOf(toKeep), List.copyOf(bounced));
    }

    /**
     * The rows this request wants returned.
     *
     * <p>Two lists arrive and <em>both</em> are checked, because the interesting
     * failure is not an unknown id: it is an uncleared row that appears in neither
     * list. "Return these" read on its own is silently "and do whatever you like
     * with the rest", and what happens to the rest is the difference between
     * handing a renter their cheques back and banking them. So every uncleared row
     * must be in exactly one list, and a request that is not a complete answer is
     * refused naming the rows it forgot.</p>
     *
     * <p>Both lists empty means "the defaults", which is what a caller that simply
     * accepted the preview sends.</p>
     */
    private static List<Cheque> chosenReturns(List<Cheque> register, TerminateLeaseRequest r, LocalDate t) {
        Split defaults = defaultSplit(register, t);
        List<UUID> returnIds = r.returnChequeIdsOrEmpty();
        List<UUID> keepIds = r.keepChequeIdsOrEmpty();
        if (returnIds.isEmpty() && keepIds.isEmpty()) {
            return defaults.toReturn();
        }

        Set<UUID> uncleared = new LinkedHashSet<>();
        for (Cheque c : register) {
            if (c.getStatus().isUncleared()) uncleared.add(c.getId());
        }
        Set<UUID> toReturn = new LinkedHashSet<>(returnIds);
        Set<UUID> toKeep = new LinkedHashSet<>(keepIds);

        Set<UUID> both = new LinkedHashSet<>(toReturn);
        both.retainAll(toKeep);
        if (!both.isEmpty()) {
            throw new BusinessRuleViolationException(
                    "These cheques are listed as both returned and kept: " + join(both) + ".");
        }
        Set<UUID> unknown = new LinkedHashSet<>(toReturn);
        unknown.addAll(toKeep);
        unknown.removeAll(uncleared);
        if (!unknown.isEmpty()) {
            throw new BusinessRuleViolationException(
                    "These cheques are not uncleared rows of this lease: " + join(unknown) + ".");
        }
        Set<UUID> unassigned = new LinkedHashSet<>(uncleared);
        unassigned.removeAll(toReturn);
        unassigned.removeAll(toKeep);
        if (!unassigned.isEmpty()) {
            throw new BusinessRuleViolationException(
                    "Every uncleared cheque must be either returned or kept; these are in neither list: "
                            + join(unassigned) + ".");
        }
        return register.stream().filter(c -> toReturn.contains(c.getId())).toList();
    }

    private static String join(Set<UUID> ids) {
        return ids.stream().map(UUID::toString).reduce((a, b) -> a + ", " + b).orElse("");
    }

    // ------------------------------------------------------------------
    // guards and arithmetic
    // ------------------------------------------------------------------

    private void validate(Lease lease, LocalDate t) {
        validate(lease, t, true, false);
    }

    /**
     * @param closedForAdmins 14 Dec 2026: a termination (not a transfer) may be dated inside
     *                        the period lock by an organisation admin — its journals then post
     *                        on the first open day. Everyone else is refused as before.
     */
    private void validate(Lease lease, LocalDate t, boolean amendment, boolean closedForAdmins) {
        if (amendment && t != null) {
            // #372 review P2-1: an amendment restated the elapsed period in one catch-up
            // dated its own day; ending the lease before that day would leave the catch-up
            // counting days the tenancy never ran. (A transfer ends the lease the same way.)
            String problem = leasePostingService.beforeAmendmentProblem(lease.getId(), t, "a termination or transfer");
            if (problem != null) throw new BusinessRuleViolationException(problem, "lease.beforeAmendment",
                    java.util.Map.of("date", leasePostingService.latestAmendmentDate(lease.getId()).toString()));
        }
        if (t == null) {
            throw new BusinessRuleViolationException("A termination needs a date");
        }
        if (!TERMINABLE.contains(lease.getStatus())) {
            throw new BusinessRuleViolationException(
                    "Only an ACTIVE or NOTICE_GIVEN lease can be terminated; this one is " + lease.getStatus() + ".");
        }
        if (t.isBefore(lease.getStartDate()) || t.isAfter(lease.getEndDate())) {
            throw new BusinessRuleViolationException("The termination date " + t + " is outside the lease term ("
                    + lease.getStartDate() + " – " + lease.getEndDate() + ").");
        }
        // Break-it R3 money3 sweep: a termination may be recorded ahead of the move-out,
        // but not more than a year ahead (the TCR and the returns post on it).
        manualDates.require(com.datagami.rentaxis.core.service.ledger.PostingDatePath.LEASE_TERMINATION, t);
        LocalDate locked = booksLockedThrough();
        if (locked != null && !t.isAfter(locked)) {
            // Checked here rather than left to PostingService so the refusal arrives
            // before the first cheque is handed back, and names the date finance has
            // to move rather than the fourth journal that happened to hit it.
            if (!closedForAdmins) {
                throw new BusinessRuleViolationException(
                        "Cannot terminate on " + t + ": books are locked through " + locked + ".");
            }
            if (!callerIsOrgAdmin()) {
                throw new BusinessRuleViolationException("Cannot terminate on " + t + ": books are locked through "
                        + locked + ". Only an organisation admin can end a contract on a date inside a closed period.",
                        BACKDATED_NEEDS_ADMIN, Map.of("date", DMY.format(t), "lockedThrough", DMY.format(locked)));
            }
        }
    }

    /**
     * A date this termination will post on has to be open too.
     *
     * <p>Today this can only ever pass: {@code books_locked_through} is one
     * monotone high-water mark, {@link #validate} already refuses a {@code t} at or
     * before it, and every date here is at or after {@code t}. It is written
     * anyway, and it is written <em>before</em> the first cheque is handed back,
     * because "the lock is a single date" is a property of the fiscal settings and
     * not of this method — a per-period lock, or a second lock date, would make it
     * reachable, and the failure mode without it is a termination that rolls back
     * after the accountant has watched it half-happen.</p>
     */
    private void requireOpenPeriod(LocalDate date, LocalDate t) {
        LocalDate locked = booksLockedThrough();
        if (locked != null && date != null && !date.isAfter(locked)) {
            throw new BusinessRuleViolationException("Cannot terminate on " + t
                    + ": reversing the income posted on " + date
                    + " would fall in a locked period (books are locked through " + locked + ").");
        }
    }

    private LocalDate booksLockedThrough() {
        UUID tenantId = TenantContextHolder.getTenantId();
        return tenantId == null ? null : fiscalSettings.findById(tenantId)
                .map(TenantFiscalSettings::getBooksLockedThrough).orElse(null);
    }

    /**
     * The receivable the renter will be left with: what it reads now, plus the
     * returns putting their instalments back on the renter's account, less
     * everything the {@code TCR} hands over — the unearned advance rent and, on a
     * VAT-bearing line, the tax that was charged on it.
     *
     * <p>Derived rather than read back after the fact, because a preview has
     * written nothing — and derived from the same numbers the termination will
     * actually post, so the page's figure and the ledger's cannot drift. That is
     * also why the VAT belongs here: leaving it out made the screen's
     * {@code receivableAfter} disagree with the ledger by 5% of the unearned rent
     * on every commercial lease.</p>
     */
    private BigDecimal receivableAfter(Lease lease, List<Cheque> toReturn, BigDecimal unearned) {
        BigDecimal current = ledgerQueryService.accountLedger(receivableAccountOf(lease),
                        new LedgerQueryService.LedgerFilter(null, null, null, null, lease.getId(), null))
                .closingBalance();
        BigDecimal returned = toReturn.stream()
                .map(c -> c.getAmount() == null ? BigDecimal.ZERO : c.getAmount())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return current.add(returned).subtract(unearned).setScale(2, java.math.RoundingMode.HALF_UP);
    }

    /** The lease's own receivable leaf when it overrides the property's (spec §6.3). */
    private UUID receivableAccountOf(Lease lease) {
        if (lease.getReceivableAccountId() != null) {
            return lease.getReceivableAccountId();
        }
        return accountResolver.resolve(AccountRole.RENT_RECEIVABLE, propertyIdOf(lease)).getId();
    }

    private static UUID propertyIdOf(Lease lease) {
        return lease.getUnit() != null && lease.getUnit().getProperty() != null
                ? lease.getUnit().getProperty().getId() : null;
    }

    private Lease lease(UUID leaseId) {
        return leaseRepository.findByIdScopedToTenant(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
    }

    /** Mapped inside the caller's transaction: the mapper reads the lazy relations. */
    private List<ChequeDTO> dtos(List<Cheque> cheques, Lease lease) {
        // PR #397 R1-P2-2: a bounce the settlement absorbed reads settled, not due, here too.
        return chequeQueries.getObject().dtos(cheques, LocalDate.now(clock));
    }
}
