package com.datagami.rentaxis.core.service.cutover;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.VatTiming;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * One imported contract, put on the books: its {@code TCO} at its own contract
 * date, its cheques replayed to the statuses and days PACT recorded, and its rent
 * recognised up to the day before the client's books open.
 *
 * <p><b>Why this is a bean of its own and not a method on
 * {@code ContractImportPostService}.</b> A cut-over is six hundred contracts, and
 * contract 87 having an unmapped income account must cost contract 87 and nothing
 * else — an all-or-nothing failure tells the accountant that something, somewhere,
 * is wrong. {@code REQUIRES_NEW} is what gives each lease its own commit boundary,
 * and Spring's transaction advice lives on the proxy: a {@code REQUIRES_NEW}
 * method called from a sibling method of the same class runs in the caller's
 * transaction, so the first failure would roll the whole run back. Separating the
 * bean is the cheapest way to go through the proxy —
 * {@code RecognitionPoster} exists for exactly the same reason.</p>
 *
 * <p><b>And why the whole lease is one transaction.</b> Within a contract the
 * opposite guarantee is wanted: a lease whose fourth cheque cannot be replayed
 * must leave no journals at all, not a {@code TCO} and three {@code PDR}s with a
 * grid that disagrees with them. That is also why the cheque loop does not collect
 * per-row failures and carry on — every transition joins this transaction, so an
 * exception out of one has already marked it rollback-only and continuing would
 * only turn a clear failure into an {@code UnexpectedRollbackException} at commit.</p>
 */
@Component
public class ContractImportLeasePoster {

    private static final Logger log = LoggerFactory.getLogger(ContractImportLeasePoster.class);

    /** What a lease looks like before it has been posted — the two states a post accepts. */
    private static final Set<LeaseStatus> UNPOSTED =
            EnumSet.of(LeaseStatus.DRAFT, LeaseStatus.PENDING_SIGNATURE);

    private final LeaseRepository leases;
    private final ChequeRepository cheques;
    private final LeasePostingService leasePosting;
    private final ChequeService chequeService;
    private final RecognitionService recognition;
    private final Clock clock;
    private final com.datagami.rentaxis.domain.repository.JournalEntryRepository journals;
    private final com.datagami.rentaxis.core.service.ledger.PostingService posting;
    private final com.datagami.rentaxis.core.service.ledger.AccountResolver accountResolver;
    private final com.datagami.rentaxis.domain.repository.LeaseInteractionRepository notes;

    public ContractImportLeasePoster(LeaseRepository leases, ChequeRepository cheques,
                                     LeasePostingService leasePosting, ChequeService chequeService,
                                     RecognitionService recognition, Clock clock,
                                     com.datagami.rentaxis.domain.repository.JournalEntryRepository journals,
                                     com.datagami.rentaxis.core.service.ledger.PostingService posting,
                                     com.datagami.rentaxis.core.service.ledger.AccountResolver accountResolver,
                                     com.datagami.rentaxis.domain.repository.LeaseInteractionRepository notes) {
        this.leases = leases;
        this.cheques = cheques;
        this.leasePosting = leasePosting;
        this.chequeService = chequeService;
        this.recognition = recognition;
        this.clock = clock;
        this.journals = journals;
        this.posting = posting;
        this.accountResolver = accountResolver;
        this.notes = notes;
    }

    /**
     * What one lease's post did, for the caller's result row. {@code takenByDate}: the
     * portfolio import's past-dated rows it took by their date without the sheet saying
     * what the bank did — deposited (owner, 18 Dec 2026; cleared before), cash and
     * transfers received; zero for a cut-over.
     */
    public record Posted(int chequesDeposited, int chequesCleared, int chequesBounced,
                         int recognitionEntriesPosted, int takenByDate) {
        public Posted(int chequesDeposited, int chequesCleared, int chequesBounced, int recognitionEntriesPosted) {
            this(chequesDeposited, chequesCleared, chequesBounced, recognitionEntriesPosted, 0);
        }
    }

    /**
     * What a portfolio import says of its rows' statuses (Kunal's ruling, 15 Dec 2026).
     *
     * @param stated   the Cheques sheet's own Status, where a row gave one
     *                 (REGISTERED for IN_HAND).
     * @param byDate   the rows the landlord stated without a Status — the Cheques
     *                 sheet's and the booking cheque: dated before today, each is
     *                 taken as deposited on its date (owner, 18 Dec 2026), counted and
     *                 noted on the contract.
     */
    public record PortfolioStatuses(java.util.Map<UUID, ChequeStatus> stated, Set<UUID> byDate) {
        public static final PortfolioStatuses NONE = new PortfolioStatuses(java.util.Map.of(), Set.of());

        public PortfolioStatuses {
            stated = stated == null ? java.util.Map.of() : java.util.Map.copyOf(stated);
            byDate = byDate == null ? Set.of() : Set.copyOf(byDate);
        }
    }

    /**
     * Post one lease of the batch, or say why it is being skipped.
     *
     * @return what was written, or {@code null} when the lease is already posted —
     *         which is not a failure but the answer a retry needs. A lease that
     *         cannot post throws, and the caller records it against this contract
     *         and moves on to the next.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Posted postOne(UUID batchId, UUID leaseId, LocalDate recogniseThrough) {
        return postAndReplay(leaseId, batchId, recogniseThrough, () -> {
            onContractVatTiming(leaseId);
            leasePosting.post(leaseId, batchId);
        });
    }

    /**
     * S16-14: one running tenancy of a building acquired on {@code acquiredOn}, after
     * go-live — the acquisition cut-over. Nothing is dated before {@code acquiredOn};
     * what happened before it is the previous owner's and lands on the acquisition's
     * vendor account (ACQUISITION_CLEARING):
     * <ul>
     *   <li>the contract ({@code TCO}) and its cheques ({@code PDR}s) are posted as a
     *       cut-over's are, dated {@code acquiredOn} at the earliest;</li>
     *   <li>an instrument the previous owner banked before {@code acquiredOn} is marked
     *       cleared on its own dates with no bank entry, its receivable settled against
     *       the vendor account (ACQUISITION_CLEARING); one banked on or after it is replayed like a cut-over's;
     *       one the previous owner deposited that had not cleared, or that bounced, before
     *       the acquisition is refused — the sheet has to say how it ended;</li>
     *   <li>rent (and a fee earned over the term) earned through the day before is
     *       released to the vendor account (ACQUISITION_CLEARING), the rest planned per day from
     *       {@code acquiredOn} ({@link RecognitionService#acquireFrom});</li>
     *   <li>the contract's Output VAT (declared by the previous owner on the CONTRACT
     *       model, as a cut-over's) and whatever it put through income or expense at
     *       signing go back to the vendor account (ACQUISITION_CLEARING) in one journal dated
     *       {@code acquiredOn}.</li>
     * </ul>
     *
     * @return what was written, or {@code null} when the lease is already posted.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Posted postAcquired(UUID batchId, UUID leaseId, LocalDate acquiredOn) {
        Lease lease = leases.findByIdScopedToTenant(leaseId).orElse(null);
        if (lease == null) throw new BusinessRuleViolationException("This lease no longer exists");
        if (!UNPOSTED.contains(lease.getStatus())) return null;
        if (lease.getEndDate() != null && lease.getEndDate().isBefore(acquiredOn)) {
            throw new BusinessRuleViolationException("The tenancy ended on " + lease.getEndDate()
                    + ", before the acquisition on " + acquiredOn + " — it is not a running tenancy of the building.");
        }
        List<Cheque> rows = cheques.findByLease_IdOrderBySeqNoAsc(leaseId);
        for (Cheque c : rows) {
            String problem = acquisitionProblem(c, acquiredOn);
            if (problem != null) throw new BusinessRuleViolationException(problem);
        }
        lease.setVatTiming(VatTiming.CONTRACT);
        // A rent-like fee is earned over the term like the rent, so the previous
        // owner's part of it is taken out at the acquisition with the rent's.
        lease.setFeeTiming(com.datagami.rentaxis.domain.entity.enums.FeeTiming.OVER_TERM);
        leases.saveAndFlush(lease);

        leasePosting.postAcquired(leaseId, batchId, acquiredOn);

        ChequeService.Replay replay = new ChequeService.Replay(batchId);
        int[] n = new int[3];
        List<Cheque> settled = new java.util.ArrayList<>();
        for (Cheque c : cheques.findByLease_IdOrderBySeqNoAsc(leaseId)) {
            if (bankedBefore(c, acquiredOn)) {
                chequeService.markSettledBeforeAcquisition(c, c.getImportedDepositedOn(), c.getImportedClearedOn());
                settled.add(c);
                n[1]++;
            } else {
                replay(c, replay, n);
            }
        }
        Lease posted = leases.findByIdScopedToTenant(leaseId).orElseThrow();
        UUID vendor = accountResolver.resolve(com.datagami.rentaxis.domain.entity.enums.AccountRole.ACQUISITION_CLEARING,
                com.datagami.rentaxis.core.service.lease.LeaseChequeRegistrar.dimensions(posted, null).propertyId()).getId();
        int recognised = recognition.acquireFrom(leaseId, acquiredOn, vendor, batchId);
        java.math.BigDecimal sellerVat = postOpeningPosition(posted, settled, acquiredOn, vendor, batchId);
        posted = leases.findByIdScopedToTenant(leaseId).orElseThrow();
        posted.setAcquiredOn(acquiredOn);
        posted.setAcquiredVatOpen(sellerVat.setScale(2, java.math.RoundingMode.HALF_UP));
        posted.setAcquiredVatBase(sellerVat.setScale(2, java.math.RoundingMode.HALF_UP));
        leases.saveAndFlush(posted);
        log.debug("Acquired lease {} posted in batch {} as at {}: {} settled with the previous owner",
                leaseId, batchId, acquiredOn, settled.size());
        return new Posted(n[0], n[1], n[2], recognised);
    }

    /** Why this instrument cannot come in with the acquisition, or null. */
    private static String acquisitionProblem(Cheque c, LocalDate a) {
        ChequeStatus target = replayTarget(c);
        if (target == ChequeStatus.DEPOSITED && before(c.getImportedDepositedOn(), a)) {
            return "Cheque " + label(c) + " was deposited by the previous owner on " + c.getImportedDepositedOn()
                    + " and had not cleared by the acquisition on " + a
                    + " — record whether it cleared or bounced before importing the contract.";
        }
        if (target == ChequeStatus.BOUNCED && (before(c.getImportedDepositedOn(), a) || before(c.getImportedBouncedOn(), a))) {
            return "Cheque " + label(c) + " bounced before the acquisition on " + a
                    + " — settle it with the previous owner and import the contract without it.";
        }
        return null;
    }

    /** Banked by the previous owner: cleared, and presented (or received) before the acquisition. */
    private static boolean bankedBefore(Cheque c, LocalDate a) {
        if (replayTarget(c) != ChequeStatus.CLEARED) return false;
        LocalDate banked = c.getImportedDepositedOn() != null ? c.getImportedDepositedOn() : c.getImportedClearedOn();
        return before(banked, a);
    }

    private static boolean before(LocalDate d, LocalDate a) {
        return d != null && d.isBefore(a);
    }

    /**
     * The contract's vendor account (ACQUISITION_CLEARING) at the acquisition, one journal dated {@code a}:
     * its Output VAT and every income or expense line the contract posted at signing
     * back to the vendor account (ACQUISITION_CLEARING), and the receivable of each instrument the previous
     * owner banked settled against it. Nothing when there is nothing to move.
     *
     * @return the Output VAT moved — what the previous owner declared on the contract
     */
    private java.math.BigDecimal postOpeningPosition(Lease lease, List<Cheque> settled, LocalDate a, UUID opening, UUID batchId) {
        List<com.datagami.rentaxis.core.service.ledger.PostingRequest.Pair> pairs = new java.util.ArrayList<>();
        com.datagami.rentaxis.core.service.ledger.PostingRequest.Dimensions dims =
                com.datagami.rentaxis.core.service.lease.LeaseChequeRegistrar.dimensions(lease, null);
        UUID propertyId = dims.propertyId();
        com.datagami.rentaxis.domain.entity.Account outputVat = accountResolver.resolveOrNull(
                com.datagami.rentaxis.domain.entity.enums.AccountRole.OUTPUT_VAT, propertyId);
        com.datagami.rentaxis.domain.entity.JournalEntry tco = journals.findById(lease.getPostingJournalId()).orElseThrow();
        java.math.BigDecimal sellerVat = java.math.BigDecimal.ZERO;
        for (com.datagami.rentaxis.domain.entity.JournalLine l : tco.getLines()) {
            com.datagami.rentaxis.domain.entity.Account account = l.getAccount();
            com.datagami.rentaxis.domain.entity.enums.AccountType type = account.getAccountType();
            boolean vat = outputVat != null && outputVat.getId().equals(account.getId());
            if (!vat && type != com.datagami.rentaxis.domain.entity.enums.AccountType.INCOME
                    && type != com.datagami.rentaxis.domain.entity.enums.AccountType.EXPENSE) continue;
            boolean credit = l.getCredit() != null && l.getCredit().signum() > 0;
            java.math.BigDecimal amount = credit ? l.getCredit() : l.getDebit();
            if (amount == null || amount.signum() == 0) continue;
            if (vat) sellerVat = sellerVat.add(credit ? amount : amount.negate());
            String why = vat ? "Output VAT declared by the previous owner" : "Charged at signing, before the acquisition";
            var line = new com.datagami.rentaxis.core.service.ledger.PostingRequest.Line(
                    new com.datagami.rentaxis.core.service.ledger.PostingRequest.ById(account.getId()),
                    credit ? com.datagami.rentaxis.core.service.ledger.PostingRequest.Side.DR
                            : com.datagami.rentaxis.core.service.ledger.PostingRequest.Side.CR,
                    amount, null, why);
            var other = new com.datagami.rentaxis.core.service.ledger.PostingRequest.Line(
                    new com.datagami.rentaxis.core.service.ledger.PostingRequest.ById(opening),
                    credit ? com.datagami.rentaxis.core.service.ledger.PostingRequest.Side.CR
                            : com.datagami.rentaxis.core.service.ledger.PostingRequest.Side.DR,
                    amount, null, why);
            pairs.add(credit ? com.datagami.rentaxis.core.service.ledger.PostingRequest.pair(line, other)
                    : com.datagami.rentaxis.core.service.ledger.PostingRequest.pair(other, line));
        }
        for (Cheque c : settled) {
            String why = "Banked by the previous owner before the acquisition";
            pairs.add(com.datagami.rentaxis.core.service.ledger.PostingRequest.pair(
                    new com.datagami.rentaxis.core.service.ledger.PostingRequest.Line(
                            new com.datagami.rentaxis.core.service.ledger.PostingRequest.ById(opening),
                            com.datagami.rentaxis.core.service.ledger.PostingRequest.Side.DR, c.getAmount(), null, why),
                    com.datagami.rentaxis.core.service.ledger.PostingRequest.cr(
                            com.datagami.rentaxis.domain.entity.enums.AccountRole.PDC_RECEIVABLE, c.getAmount())
                            .withDims(com.datagami.rentaxis.core.service.lease.LeaseChequeRegistrar.dimensions(lease, c.getId()))
                            .withNarration(why + " (" + label(c) + ")")));
        }
        if (pairs.isEmpty()) return sellerVat;
        posting.post(com.datagami.rentaxis.core.service.ledger.PostingRequest.ofPairs(
                com.datagami.rentaxis.domain.entity.enums.JournalDocType.JV, a,
                "Acquisition vendor account (ACQUISITION_CLEARING) " + a + " – "
                        + (lease.getExternalContractRef() == null ? lease.getId().toString() : lease.getExternalContractRef()),
                dims, com.datagami.rentaxis.domain.entity.enums.JournalSourceType.IMPORT, lease.getId(), batchId, pairs));
        return sellerVat;
    }

    /**
     * A cut-over contract is posted on the CONTRACT VAT model, whatever its draft
     * says: PACT declared its VAT on the contract date, so the {@code TCO} credits
     * Output VAT in full and there are no tax points, catch-up or later, and no tax
     * invoices of ours (spec 2026-09-24 §1, cut-over ruling). The import writes its
     * drafts that way; this also covers a draft persisted before the column existed,
     * which changeset 108 defaulted to INSTALMENT.
     */
    private void onContractVatTiming(UUID leaseId) {
        Lease lease = leases.findByIdScopedToTenant(leaseId)
                .orElseThrow(() -> new BusinessRuleViolationException("This lease no longer exists"));
        boolean changed = false;
        if (lease.getVatTiming() != VatTiming.CONTRACT) {
            lease.setVatTiming(VatTiming.CONTRACT);
            changed = true;
        }
        // F14-18: fees stay income at posting for a cut-over contract, including a
        // draft persisted before changeset 128 defaulted it to OVER_TERM.
        if (lease.getFeeTiming() != com.datagami.rentaxis.domain.entity.enums.FeeTiming.AT_POSTING) {
            lease.setFeeTiming(com.datagami.rentaxis.domain.entity.enums.FeeTiming.AT_POSTING);
            changed = true;
        }
        if (changed) {
            leases.saveAndFlush(lease);
        }
    }

    /**
     * One lease of a <b>portfolio import</b> (the v1 Properties → Import Portfolio
     * workbook) that the sheet marked ACTIVE (gap #83).
     *
     * <p>The same door and the same commit boundary as {@link #postOne}, for the
     * same reason: the fourth lease of the workbook failing to post must cost that
     * lease and nothing else, and it must leave no journals behind at all. What
     * differs is what the post is: no batch id (a portfolio import is not a
     * reversible cut-over batch, so its journals obey the period lock like any
     * interactive post), and no recognition catch-up — the nightly recognition run
     * treats this lease exactly as it treats one posted by hand.</p>
     *
     * <p><b>A running tenancy</b> (Kunal's ruling, 15 Dec 2026). PR #344 review C1
     * left a lease with any cheque dated before today as a draft: posting registers
     * every row as an outstanding PDC, and the renter would be chased for rent paid
     * months ago. Now each row ends where the sheet says, through the cut-over's own
     * replay ({@link #replay}), quietly ({@link ChequeService.Replay#forPortfolioImport}):</p>
     * <ul>
     *   <li>a row with a Status on the Cheques sheet ends in it (IN_HAND stays a PDC);</li>
     *   <li>a row the landlord stated without one — a Cheques row, the booking cheque —
     *       dated before today is taken as deposited on its date into the property's
     *       bank leaf, and left for bank reconciliation to clear against the statement
     *       (owner, 18 Dec 2026; it was taken as cleared before), or received when it is
     *       cash or a transfer. They are counted, and the contract carries a note to
     *       confirm them;</li>
     *   <li>a cash or transfer row the import generated (a deposit paid in cash)
     *       dated before today is received on its date;</li>
     *   <li>anything dated today or later stays a PDC, as before.</li>
     * </ul>
     * <p>A deposit is dated the cheque's own date ({@link #depositDate}); a clearing,
     * receipt or return the row's own date, or its booking date when that is later (a
     * receipt cannot settle a row before its PDR), never after today. A deposit is held
     * to the deposit floor and the period lock as one typed by hand. With no bank leaf
     * to bank into, nothing is written and the lease stays DRAFT with the reason
     * ({@link #NO_BANK}). Today is the app clock's (Asia/Dubai).</p>
     *
     * <p>Its VAT stays on the lease's own model (INSTALMENT for a new draft): unlike
     * a cut-over contract, no other system has declared its VAT.</p>
     *
     * @param importGeneratedRows the rows the import generated rather than read off
     *        the sheet — the only ones that may be registered without a number.
     * @return what was written, or {@code null} when the lease is not DRAFT any more.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Posted postPortfolioLease(UUID leaseId, Set<UUID> importGeneratedRows) {
        return postPortfolioLease(leaseId, importGeneratedRows, PortfolioStatuses.NONE);
    }

    /** As {@link #postPortfolioLease(UUID, Set)}, with what the sheet said of each row's status. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Posted postPortfolioLease(UUID leaseId, Set<UUID> importGeneratedRows, PortfolioStatuses statuses) {
        Lease lease = leases.findByIdScopedToTenant(leaseId).orElse(null);
        if (lease == null) throw new BusinessRuleViolationException("This lease no longer exists");
        if (!UNPOSTED.contains(lease.getStatus())) return null;
        PortfolioStatuses said = statuses == null ? PortfolioStatuses.NONE : statuses;
        LocalDate today = LocalDate.now(clock);

        // Decided on the draft grid, before anything is written.
        java.util.Map<UUID, ChequeStatus> targets = new java.util.LinkedHashMap<>();
        int taken = 0;
        int toBank = 0;
        UUID firstToBank = null;
        for (Cheque c : cheques.findByLease_IdOrderBySeqNoAsc(leaseId)) {
            ChequeStatus target = portfolioTarget(c, said, today);
            targets.put(c.getId(), target);
            boolean byDate = (target == ChequeStatus.DEPOSITED || target == ChequeStatus.CLEARED)
                    && !said.stated().containsKey(c.getId()) && said.byDate().contains(c.getId());
            if (byDate) {
                taken++;
            }
            // Review r1 (#559): a row the sheet says is DEPOSITED needs a bank as much as
            // one taken by date, and as much as one it says is CLEARED.
            if ((target == ChequeStatus.CLEARED && c.getMode() != ChequeMode.CASH)
                    || target == ChequeStatus.DEPOSITED) {
                toBank++;
                if (firstToBank == null) firstToBank = c.getId();
            }
        }

        // Where the money lands: the receipt's own resolution, read before anything is
        // written, so a property with no bank leaf leaves the lease a draft that says so.
        if (firstToBank != null && chequeService.settlementTarget(firstToBank).target() == null) {
            throw new BusinessRuleViolationException(NO_BANK.formatted(toBank, toBank == 1 ? "" : "s"));
        }

        leasePosting.postForPortfolioImport(leaseId, importGeneratedRows);

        ChequeService.Replay replay = ChequeService.Replay.forPortfolioImport();
        int[] n = new int[3];
        for (Cheque c : cheques.findByLease_IdOrderBySeqNoAsc(leaseId)) {
            ChequeStatus target = targets.getOrDefault(c.getId(), ChequeStatus.REGISTERED);
            if (target == ChequeStatus.DEPOSITED) {
                // Owner, 18 Dec 2026: into the bank a clearing would land in, so bank
                // reconciliation offers it against the statement's credit line.
                depositIntoBank(c, depositDate(c, today), replay);
                n[0]++;
                continue;
            }
            LocalDate on = portfolioDate(c, today);
            replay(c, target, on, on, on, replay, n);
        }
        if (taken > 0) {
            note(lease, takenAsDepositedNote(taken));
        }
        log.debug("Portfolio lease {} posted: {} deposited ({} taken by date), {} cleared, {} bounced",
                leaseId, n[0], taken, n[1], n[2]);
        return new Posted(n[0], n[1], n[2], 0, taken);
    }

    /**
     * Owner, 18 Dec 2026: a portfolio workbook uploaded again moves on a cheque of a
     * contract already in the system ({@code ChequeStatusReupload} decided it and the dry
     * run listed it). One cheque, one transaction: a refusal costs this cheque only. The
     * transitions are {@link ChequeService}'s own, quiet as the import's replay, so the
     * renter is not told and no late fee is proposed; the deposit is held to the floor
     * and the period lock, a clearing or return posts its journal through the ledger with
     * no batch id (the period lock applies).
     *
     * <p>Only forward, and only from REGISTERED or DEPOSITED: a cheque that moved since
     * the preview, or is in any other state, is refused here too.</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void moveImportedCheque(UUID chequeId, ChequeStatus from, ChequeStatus to, LocalDate depositOn,
                                   LocalDate settleOn) {
        // findById is not filtered by tenant: the row must be this organisation's.
        Cheque c = cheques.findById(chequeId)
                .filter(x -> x.getTenantId() != null
                        && x.getTenantId().equals(com.datagami.rentaxis.core.tenant.TenantContextHolder.getTenantId()))
                .orElseThrow(() -> new BusinessRuleViolationException("This cheque no longer exists"));
        if (c.getStatus() != from || (from != ChequeStatus.REGISTERED && from != ChequeStatus.DEPOSITED)) {
            throw new BusinessRuleViolationException("Cheque " + label(c) + " is " + c.getStatus()
                    + " now, not " + from + " as when the file was checked; not changed");
        }
        ChequeService.Replay replay = ChequeService.Replay.forPortfolioImport();
        boolean banked = c.getMode() == ChequeMode.PDC;
        switch (to) {
            case DEPOSITED -> {
                if (from != ChequeStatus.REGISTERED) throw backwards(c, from, to);
                depositIntoBank(c, depositOn, replay);
            }
            case CLEARED -> {
                if (from == ChequeStatus.REGISTERED && !banked) {
                    chequeService.receive(chequeId, on(settleOn), replay);
                } else {
                    if (from == ChequeStatus.REGISTERED) depositIntoBank(c, depositOn, replay);
                    chequeService.clear(chequeId, on(settleOn), replay);
                }
            }
            case BOUNCED -> {
                // A cheque that came back needs no bank, as on a first import's BOUNCED row:
                // the deposit is stamped with the property's bank when it has one.
                if (from == ChequeStatus.REGISTERED) depositOnTheWayBack(c, depositOn, replay);
                chequeService.bounce(chequeId, on(settleOn), replay);
            }
            default -> throw backwards(c, from, to);
        }
    }

    private static BusinessRuleViolationException backwards(Cheque c, ChequeStatus from, ChequeStatus to) {
        return new BusinessRuleViolationException("Cheque " + label(c) + " cannot go from " + from + " to " + to
                + " by an import; not changed");
    }

    /**
     * A portfolio row's deposit, stamped with the bank leaf its clearing will debit (the
     * settlement target), so bank reconciliation finds it among that bank's deposits.
     * Review r1 (#559): an import never deposits into no bank. The post refuses up front
     * ({@link #NO_BANK}); a re-upload's move is refused here, and becomes a row warning.
     */
    private void depositIntoBank(Cheque c, LocalDate on, ChequeService.Replay replay) {
        var target = chequeService.settlementTarget(c.getId()).target();
        if (target == null) throw new BusinessRuleViolationException(NO_BANK_TO_DEPOSIT);
        chequeService.deposit(c.getId(), new ChequeActionRequest(on, null, null, target.id()), replay);
    }

    /** The deposit before a re-upload's return: into the property's bank if it has one, else none. */
    private void depositOnTheWayBack(Cheque c, LocalDate on, ChequeService.Replay replay) {
        var target = chequeService.settlementTarget(c.getId()).target();
        chequeService.deposit(c.getId(), new ChequeActionRequest(on, null, null, target == null ? null : target.id()),
                replay);
    }

    /** Why a re-upload does not deposit a cheque of a property with no bank (a row warning). */
    public static final String NO_BANK_TO_DEPOSIT = "this property has no bank account to bank it into. Set up a bank"
            + " account for it (Bank reconciliation), then upload the file again";

    /** Why a lease whose past-dated rows would be banked into no bank stays a draft. */
    public static final String NO_BANK = "%d cheque%s would be deposited or cleared at import, but this property has"
            + " no bank account to bank them into. Set up a bank account for it (Bank reconciliation), or mark those"
            + " rows IN_HAND in the Cheques sheet's Status column, then post the contract.";

    /** The contract's note for the rows taken by date (deposited); staff clear it once checked. */
    public static String takenAsDepositedNote(int n) {
        return n + " past-dated cheque" + (n == 1 ? " was" : "s were") + " taken as deposited at import, each on its"
                + " date (cash and transfers as received) — bank reconciliation clears them against the statement;"
                + " confirm none bounced or is still held";
    }

    /**
     * A staff-only note on the contract's Activity tab (lease interactions), which staff
     * can clear. A system note: {@code created_by} is a user's id (fk_interaction_user),
     * and the import's caller need not be one.
     */
    private void note(Lease lease, String text) {
        com.datagami.rentaxis.domain.entity.LeaseInteraction i = new com.datagami.rentaxis.domain.entity.LeaseInteraction();
        i.setTenantId(lease.getTenantId());
        i.setLease(lease);
        i.setType(com.datagami.rentaxis.domain.entity.enums.InteractionType.NOTE);
        i.setDirection(com.datagami.rentaxis.domain.entity.enums.InteractionDirection.INTERNAL);
        i.setOccurredAt(java.time.Instant.now(clock));
        i.setSummary(text);
        notes.save(i);
    }

    /** Where one row of a portfolio import ends: see {@link #postPortfolioLease(UUID, Set, PortfolioStatuses)}. */
    static ChequeStatus portfolioTarget(Cheque c, PortfolioStatuses said, LocalDate today) {
        ChequeStatus stated = said.stated().get(c.getId());
        if (stated != null) return stated;
        boolean past = c.getChequeDate() != null && c.getChequeDate().isBefore(today);
        if (!past) return ChequeStatus.REGISTERED;
        // Cash and transfers never go to a bank: money that arrived is received.
        if (c.getMode() != ChequeMode.PDC) return ChequeStatus.CLEARED;
        // Owner, 18 Dec 2026: deposited, not cleared; bank reconciliation clears it.
        return said.byDate().contains(c.getId()) ? ChequeStatus.DEPOSITED : ChequeStatus.REGISTERED;
    }

    /**
     * The day a portfolio row's deposit is dated: the cheque's own date, never after
     * today. A deposit posts nothing, so it may predate the row's PDR; the deposit floor
     * (the earlier of the contract and the cheque's own date) is met by construction.
     */
    static LocalDate depositDate(Cheque c, LocalDate today) {
        LocalDate on = c.getChequeDate() != null ? c.getChequeDate() : today;
        return on.isAfter(today) ? today : on;
    }

    /**
     * The day a portfolio row's transition is dated: the row's date, or its booking
     * date when that is later (a receipt cannot settle a row before its PDR debited
     * the receivable), never after today.
     */
    static LocalDate portfolioDate(Cheque c, LocalDate today) {
        LocalDate on = c.getChequeDate() != null ? c.getChequeDate() : today;
        LocalDate booked = c.getPostingDate();
        if (booked != null && booked.isAfter(on) && !booked.isAfter(today)) on = booked;
        return on.isAfter(today) ? today : on;
    }

    private Posted postAndReplay(UUID leaseId, UUID batchId, LocalDate recogniseThrough, Runnable post) {
        Lease lease = leases.findByIdScopedToTenant(leaseId).orElse(null);
        if (lease == null) {
            // The link has no foreign key on lease_id by design (changeset 88), so a
            // lease deleted between the import and the post leaves one behind.
            throw new BusinessRuleViolationException("This lease no longer exists");
        }
        if (!UNPOSTED.contains(lease.getStatus())) {
            // Idempotence, and the reason a second Post retries only what failed: a
            // contract already on the books is left exactly as it is. Posting it again
            // would raise the whole contract value a second time.
            return null;
        }

        post.run();

        int deposited = 0;
        int cleared = 0;
        int bounced = 0;
        // A portfolio import (no batch) records no imported cheque statuses: the
        // post has registered every row and that is all its sheet said.
        List<Cheque> toReplay = batchId == null ? List.of() : cheques.findByLease_IdOrderBySeqNoAsc(leaseId);
        ChequeService.Replay replay = batchId == null ? null : new ChequeService.Replay(batchId);
        int[] n = new int[3];
        for (Cheque c : toReplay) {
            replay(c, replay, n);
        }
        deposited = n[0];
        cleared = n[1];
        bounced = n[2];

        int recognised = recogniseThrough == null ? 0
                : recognition.catchUpLease(leaseId, recogniseThrough, batchId).posted();

        log.debug("Imported lease {} posted in batch {}: {} deposited, {} cleared, {} bounced, {} recognised",
                leaseId, batchId, deposited, cleared, bounced, recognised);
        return new Posted(deposited, cleared, bounced, recognised);
    }

    /** One instrument replayed to the status the sheet asked for, on its own dates; counts into {@code n}. */
    private void replay(Cheque c, ChequeService.Replay replay, int[] n) {
        replay(c, replayTarget(c), c.getImportedDepositedOn(), c.getImportedClearedOn(), c.getImportedBouncedOn(),
                replay, n);
    }

    /**
     * One instrument taken to {@code target} on the dates given — the cut-over's
     * imported dates, or a portfolio row's own date.
     */
    private void replay(Cheque c, ChequeStatus target, LocalDate depositedOn, LocalDate clearedOn,
                        LocalDate bouncedOn, ChequeService.Replay replay, int[] n) {
        switch (target) {
            case REGISTERED -> {
                // The lease post already registered it and wrote its PDR; the
                // spreadsheet says nothing else happened to this instrument.
            }
            case DEPOSITED -> {
                chequeService.deposit(c.getId(), on(depositedOn), replay);
                n[0]++;
            }
            case CLEARED -> {
                if (c.getMode() == ChequeMode.PDC) {
                    // Paper goes to the bank before the bank confirms it. The date
                    // is the sheet's, or the day it cleared when PACT exported only
                    // that — ContractImportValidator.depositedOnFor owns that rule
                    // and wrote this column with it.
                    chequeService.deposit(c.getId(), on(depositedOn), replay);
                    chequeService.clear(c.getId(), on(clearedOn), replay);
                } else {
                    // Cash and transfers are received straight to CLEARED and never
                    // go near a bank; ChequeService.requireDepositable refuses to
                    // deposit one.
                    chequeService.receive(c.getId(), on(clearedOn), replay);
                }
                n[1]++;
            }
            case BOUNCED -> {
                // Never via CLEARED: a cleared cheque does not bounce (ruling
                // 2026-11-10), and the validator refuses a BOUNCED row with a
                // ClearedDate.
                chequeService.deposit(c.getId(), on(depositedOn), replay);
                chequeService.bounce(c.getId(), on(bouncedOn), replay);
                n[2]++;
            }
            default -> throw new BusinessRuleViolationException(
                    "Cheque " + label(c) + " asks to be imported as " + target
                            + ", which the replay cannot reach from a new contract");
        }
    }

    /**
     * The status the spreadsheet asked this row to end up in.
     *
     * <p>Null means the row came from somewhere other than a cut-over import — it
     * has just been registered by the lease post and that is all the sheet claimed.</p>
     */
    private static ChequeStatus replayTarget(Cheque c) {
        return c.getImportedStatus() == null ? ChequeStatus.REGISTERED : c.getImportedStatus();
    }

    /**
     * The transition, dated the day the money really moved.
     *
     * <p>No notes: a replay must leave the row's {@code notes} column as the
     * importer wrote it, because reverting a batch puts the lease back to a clean
     * DRAFT and a note the replay invented would be one more thing to erase.</p>
     *
     * <p>No debit-account override either: the row already carries the account the
     * sheet named, or the property's BANK mapping the import resolved for it.</p>
     */
    private static ChequeActionRequest on(LocalDate date) {
        return new ChequeActionRequest(date, null, null, null);
    }

    private static String label(Cheque c) {
        return c.getChequeNumber() != null && !c.getChequeNumber().isBlank()
                ? c.getChequeNumber() : "row " + c.getSeqNo();
    }
}
