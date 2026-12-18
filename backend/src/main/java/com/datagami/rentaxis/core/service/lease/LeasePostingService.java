package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.lease.AmendLeaseLinesRequest;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.lease.PostLeaseDryRunResponse;
import com.datagami.rentaxis.api.dto.lease.PostLeaseResponse;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.ledger.PostingDatePath;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.api.exception.RowLockedException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingRequest.Pair;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.ledger.UnmappedAccountRoleException;
import com.datagami.rentaxis.core.service.renewal.RenewalOpportunityService;
import com.datagami.rentaxis.core.service.vat.VatTaxPointService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.ChargeType;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.ImportBatch;
import com.datagami.rentaxis.domain.entity.ImportBatchLease;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.TenantFiscalSettings;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.AccountType;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;
import com.datagami.rentaxis.domain.entity.enums.ChargeRecognition;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.FeeTiming;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.ImportBatchStatus;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.JournalStatus;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.VatTiming;
import com.datagami.rentaxis.domain.repository.AccountRepository;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.JournalEntryRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.ImportBatchLeaseRepository;
import com.datagami.rentaxis.domain.repository.ImportBatchRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.TenantFiscalSettingsRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Turning a lease into journals (spec §6.4–§6.5).
 *
 * <p>This is the moment a contract stops being a proposal. Before it, a lease is
 * paper: lines the accountant can rewrite, a cheque grid that changes with every
 * edit, cheques the register cannot even see. After it, the renter owes money, the
 * landlord holds instruments against that debt, and both facts are in the ledger
 * where an auditor can find them. There is no other way in: {@code activateLease}
 * and {@code PUT /{id}/activate} are gone, because a lease that was ACTIVE without
 * a journal behind it meant "active" and "on the books" were two different truths
 * about the same contract and nothing kept them together.</p>
 *
 * <p><b>Two journals' worth of work, one transaction.</b> A post writes one
 * {@code TCO} dated the contract date, one {@code PDR} per cheque dated that
 * cheque's posting date, flips the lease to ACTIVE and claims the unit. Any
 * failure anywhere — a locked period on the third cheque, a unit another lease
 * already holds — rolls the lot back and leaves a DRAFT lease with no entries and
 * no entry numbers that point at nothing.</p>
 *
 * <p><b>Everything is checked before anything is written.</b> {@link #validate}
 * collects <em>every</em> problem rather than throwing on the first, because the
 * accountant reviewing a contract wants the list, not a conversation. The same
 * method serves the dry run behind the review screen and the real post, so the
 * two cannot drift: what the review promised is exactly what the post enforces.</p>
 *
 * <p><b>The lease row is locked first.</b> Two accountants posting the same
 * contract at the same moment would both read DRAFT, both write a full set of
 * journals and bill the renter twice; the lease's {@code @Version} would fail the
 * second commit, but only after it had burnt an entry number and written entries
 * it then rolls back. See {@code LeaseRepository.findByIdForUpdate}.</p>
 */
@Service
public class LeasePostingService {

    /**
     * "53,000.00" — the shape an accountant reads amounts in, in the refusal
     * messages. Formatted per call rather than through a shared
     * {@code DecimalFormat}: that class is mutable and not thread-safe, and a
     * static one shared by every concurrent post is a data race that shows up as a
     * garbled figure in an error message nobody can reproduce.
     */
    static String money(BigDecimal amount) {
        return String.format(Locale.ROOT, "%,.2f", amount);
    }

    private final LeaseRepository leaseRepository;
    private final LeaseLineRepository leaseLineRepository;
    private final ChequeRepository chequeRepository;
    private final AccountRepository accountRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final TenantFiscalSettingsRepository fiscalSettingsRepository;
    private final AccountResolver accountResolver;
    private final PostingService postingService;
    private final LeaseChequeRegistrar chequeRegistrar;
    private final LeaseService leaseService;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final DepositCarryForward depositCarryForward;
    private final RenewalOpportunityService renewalOpportunities;
    private final ApplicationEventPublisher events;

    /**
     * Only for {@link #refuseIfItBelongsToADraftImportBatch}. Repositories rather
     * than {@code ImportBatchService}: that service depends on {@code PostingService}
     * and on the fiscal calendar, and the lease module has no business pulling the
     * cut-over module in to answer one boolean.
     */
    private final ImportBatchLeaseRepository importBatchLeases;
    private final ImportBatchRepository importBatches;

    /** Where the organisation's TRN lives — a VAT-bearing contract needs one (spec 2026-09-24 §1). */
    private final LandlordOrgRepository landlordOrgs;

    /** The instalment VAT schedule, for the amendment rules (spec 2026-09-24 §1). */
    private final VatTaxPointService vatTaxPoints;
    private final com.datagami.rentaxis.core.service.cheque.ChequeNumberClash numberClash;

    /** Break-it R4 money4 F2: the contract-date rule. A default so a hand-built service still works. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.core.service.ledger.ManualPostingDates manualDates =
            com.datagami.rentaxis.core.service.ledger.ManualPostingDates.system();

    /** The amendment date ("today") from the bean, so a test can fix it. */
    @org.springframework.beans.factory.annotation.Autowired
    private java.time.Clock clock = java.time.Clock.systemDefaultZone();

    /** #372 review P3-1: what an amendment's catch-up will fold in. Lazy: recognition sits below posting. */
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.datagami.rentaxis.core.service.recognition.RecognitionService recognitionService;

    /** Back-dated contracts: the month income starts from (client call, Nov 2026). */
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private BackdatedIncome backdatedIncome;

    /**
     * The contract number (owner, 1 Dec): a contract posted straight from draft never
     * went through "Generate contract", the only place that numbered it. Lazy and
     * field-injected like the collaborators above, so the constructor stays as it was.
     */
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.datagami.rentaxis.core.service.ContractGenerationService contractNumbers;

    /** PR #397 R1-P2-2: cheque responses carry the ledger's facts (due, ledgerSettled, openAmount). */
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.datagami.rentaxis.core.service.cheque.ChequeQueryService> chequeQueries;

    public LeasePostingService(LeaseRepository leaseRepository,
                               LeaseLineRepository leaseLineRepository,
                               ChequeRepository chequeRepository,
                               AccountRepository accountRepository,
                               JournalEntryRepository journalEntryRepository,
                               TenantFiscalSettingsRepository fiscalSettingsRepository,
                               AccountResolver accountResolver,
                               PostingService postingService,
                               LeaseChequeRegistrar chequeRegistrar,
                               LeaseService leaseService,
                               LeaseAccessPolicy leaseAccessPolicy,
                               DepositCarryForward depositCarryForward,
                               RenewalOpportunityService renewalOpportunities,
                               ApplicationEventPublisher events,
                               ImportBatchLeaseRepository importBatchLeases,
                               ImportBatchRepository importBatches,
                               LandlordOrgRepository landlordOrgs,
                               VatTaxPointService vatTaxPoints,
                               com.datagami.rentaxis.core.service.cheque.ChequeNumberClash numberClash) {
        this.numberClash = numberClash;
        this.leaseRepository = leaseRepository;
        this.leaseLineRepository = leaseLineRepository;
        this.chequeRepository = chequeRepository;
        this.accountRepository = accountRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.fiscalSettingsRepository = fiscalSettingsRepository;
        this.accountResolver = accountResolver;
        this.postingService = postingService;
        this.chequeRegistrar = chequeRegistrar;
        this.leaseService = leaseService;
        this.leaseAccessPolicy = leaseAccessPolicy;
        this.depositCarryForward = depositCarryForward;
        this.renewalOpportunities = renewalOpportunities;
        this.events = events;
        this.importBatchLeases = importBatchLeases;
        this.importBatches = importBatches;
        this.landlordOrgs = landlordOrgs;
        this.vatTaxPoints = vatTaxPoints;
    }

    // ------------------------------------------------------------------
    // post
    // ------------------------------------------------------------------

    /**
     * Post the lease: TCO, one PDR per cheque, ACTIVE, unit claimed.
     *
     * <p><b>Refused for a contract that belongs to a DRAFT cut-over batch</b>
     * (review M4). This door is reachable from the lease screen by anyone who may
     * post, and an imported contract pushed through it comes out subtly wrong in
     * three ways at once: its journals carry no {@code importBatchId}, so they are
     * outside the period-lock exemption a pre-books contract needs and outside
     * "Reverse batch" forever; the cheque replay is skipped, so the statuses and
     * dates PACT exported are silently ignored and no {@code CRT}/{@code CBR} is
     * written; and afterwards the batch can be neither reversed (its TCO carries no
     * batch id) nor discarded (journals name the lease). The remedy is one sentence
     * and one button, so it is said rather than guessed at.</p>
     *
     * @throws UnmappedAccountRoleException when the only thing wrong is a role the
     *         property has no account for — a distinct type so the UI can offer to
     *         map it rather than just printing a sentence
     * @throws BusinessRuleViolationException with every other problem joined into
     *         one message
     */
    @Transactional
    public PostLeaseResponse post(UUID leaseId) {
        return post(leaseId, (Long) null);
    }

    /**
     * Break-it round 2 F2: the post the Post dialog confirms, with the lease version
     * the dialog loaded. A lease edited since (another tab moved the rent) is refused
     * with 409 before anything is written: the dialog approved figures that are no
     * longer the contract's. Null (an older client) is not checked.
     */
    @Transactional
    public PostLeaseResponse post(UUID leaseId, Long expectedVersion) {
        return post(leaseId, expectedVersion, null);
    }

    /**
     * The same, for a back-dated contract whose income starts from {@code incomeFrom}
     * ({@link BackdatedIncome}): checked before anything is written, then — once the
     * post has built the recognition schedule — the months before it are folded
     * into one catch-up on the posting date, inside this transaction, so the
     * month-end run never posts them into their own closed months. Null = no fold.
     */
    @Transactional
    public PostLeaseResponse post(UUID leaseId, Long expectedVersion, LocalDate incomeFrom) {
        return post(leaseId, expectedVersion, incomeFrom, false);
    }

    /**
     * The same, with the user's answer to "Do you still want to post?" (client ask,
     * 16 Dec 2026). A cheque grid that does not total the amount to collect is refused
     * with {@link #CHEQUE_MISMATCH_CODE} and its figures; with
     * {@code acceptChequeMismatch} the difference (cheques minus the amount to collect)
     * is kept on {@link Lease#getAcceptedChequeDifference()}, as the portfolio import
     * keeps one (changeset 228), and the contract posts. The TCO debits the receivable
     * with the lines and the PDRs credit it with the cheques, so a shortfall stays owed
     * and an excess is the tenant's credit. Only the difference is waived: any other
     * problem still refuses the post, and nothing is kept.
     */
    @Transactional
    public PostLeaseResponse post(UUID leaseId, Long expectedVersion, LocalDate incomeFrom,
                                  boolean acceptChequeMismatch) {
        LocalDate from = incomeFrom == null ? null : backdatedIncome.resolve(lockLease(leaseId), incomeFrom);
        PostLeaseResponse posted = postChecked(leaseId, expectedVersion, acceptChequeMismatch);
        if (from != null) {
            Lease lease = lockLease(leaseId);
            lease.setIncomeFromDate(from);
            leaseRepository.save(lease);
            recognitionService.foldBeforeIncomeFrom(leaseId, from, BackdatedIncome.catchUpOn(lease, from));
        }
        return posted;
    }

    private PostLeaseResponse postChecked(UUID leaseId, Long expectedVersion, boolean acceptChequeMismatch) {
        if (expectedVersion != null) {
            LeaseService.requireVersion(lockLease(leaseId), expectedVersion);
        }
        draftImportBatchProblem(leaseId).ifPresent(m -> { throw new BusinessRuleViolationException(m); });
        return post(leaseId, null, Preconditions.FOR_POST, true, Set.of(), null, acceptChequeMismatch);
    }

    /**
     * "This contract belongs to import batch X; post the batch instead." — or empty
     * when this door is the right one.
     *
     * <p><b>A sentence rather than a throw</b>, because two callers need it in two
     * shapes (ruling R28): {@link #post(UUID)} refuses with it, and {@link #dryRun}
     * has to <em>report</em> it. A dry run that answered {@code ok: true} for a
     * contract the very next click would refuse is the one answer that endpoint must
     * never give — its whole purpose is that the review step gets every problem at
     * once instead of one refusal per attempt.</p>
     *
     * <p>The link table carries no tenant column of its own — every reader has to
     * resolve the batch and compare, which is what {@code ContractImportValidator}'s
     * lookups do — so the batch is loaded through the filtered repository and
     * compared again explicitly. Only a <b>DRAFT</b> batch blocks: once the batch has
     * posted, its contracts are ACTIVE and the post's own status check refuses
     * them anyway, and a REVERSED batch's contracts are back in DRAFT deliberately so
     * that "Post again" can put them back — through the batch, which is the door this
     * one points at.</p>
     */
    private Optional<String> draftImportBatchProblem(UUID leaseId) {
        UUID tenantId = TenantContextHolder.getTenantId();
        for (ImportBatchLease link : importBatchLeases.findByLeaseId(leaseId)) {
            ImportBatch batch = importBatches.findById(link.getBatchId()).orElse(null);
            if (batch == null || batch.getStatus() != ImportBatchStatus.DRAFT) continue;
            if (tenantId != null && !tenantId.equals(batch.getTenantId())) continue;
            return Optional.of(
                    "This contract belongs to import batch " + batch.getId() + "; post the batch instead.");
        }
        return Optional.empty();
    }

    /**
     * The same post, as part of a cut-over import batch (spec §10.3, controller
     * ruling R4).
     *
     * <p><b>Three things change, and all three follow from one fact:</b> a cut-over
     * contract is dated before the day the client's books open, which is a period
     * that is closed by definition.</p>
     * <ul>
     *   <li>The {@code TCO} and every {@code PDR} carry {@code importBatchId}, which
     *       is what exempts them from the period lock in {@code PostingService} and
     *       what lets "Reverse batch" find them again.</li>
     *   <li>The period-lock <em>pre-check</em> is skipped. It is a courtesy that
     *       turns a refusal buried in the fourth PDR into one the dry run can print;
     *       applied to an import it would refuse every contract before the exemption
     *       it is anticipating ever ran.</li>
     *   <li>No activation e-mail. A cut-over is hundreds of tenancies that have been
     *       running for months, and telling every renter their lease has just been
     *       activated is the first visible effect the landlord's move would have.
     *       {@code ContractImportPersistService} makes the same choice about
     *       LEASE_CREATED, for the same reason.</li>
     * </ul>
     *
     * <p>The recognition schedule is still built — {@code LeasePostedEvent} is
     * published either way — because the catch-up that follows has nothing to post
     * without it.</p>
     *
     * @param importBatchId non-null only for a cut-over bulk post.
     */
    @Transactional
    public PostLeaseResponse post(UUID leaseId, UUID importBatchId) {
        return post(leaseId, importBatchId,
                importBatchId == null ? Preconditions.FOR_POST : Preconditions.FOR_IMPORT_POST,
                importBatchId == null);
    }

    /**
     * The post a <b>portfolio import</b> (Properties → Import Portfolio) makes for a
     * row the sheet marked ACTIVE (gap #83).
     *
     * <p>It is the interactive post in every respect that touches the ledger — no
     * batch id, so the period lock applies to its journals exactly as it would to
     * the accountant clicking Post — with the one difference the cut-over also
     * makes: nobody is e-mailed. An import is the landlord moving tenancies that
     * already exist onto the system, and "your lease has been activated" landing in
     * every renter's inbox would be the first thing they noticed about it.</p>
     *
     * <p><b>Cheque numbers (#80).</b> A post-dated cheque is registered with its
     * number here as everywhere else, except the rows named in
     * {@code importGeneratedRows}: the ones the import itself <em>generated</em>
     * (deposit and fee rows, and the rent rows when the workbook had no Cheques
     * sheet), for which no number exists yet. A row the landlord's sheet stated is
     * not exempt — the sheet carries its number (UniqueId).</p>
     *
     * @param importGeneratedRows ids of the cheque rows the import generated.
     */
    @Transactional
    public PostLeaseResponse postForPortfolioImport(UUID leaseId, Set<UUID> importGeneratedRows) {
        draftImportBatchProblem(leaseId).ifPresent(m -> { throw new BusinessRuleViolationException(m); });
        return post(leaseId, null, Preconditions.FOR_PORTFOLIO_IMPORT, false,
                importGeneratedRows == null ? Set.of() : Set.copyOf(importGeneratedRows));
    }

    /**
     * S16-14: a running tenancy of a building acquired after go-live, posted by an
     * acquisition cut-over batch. The cut-over post in every respect except the dates:
     * the {@code TCO} and every {@code PDR} are dated no earlier than
     * {@code acquiredOn} — nothing of the acquired property's is dated before its own
     * books start — and its fees keep the lease's own timing (a rent-like fee is
     * earned over the term, the previous owner's part of it taken out at the
     * acquisition like the rent's).
     */
    @Transactional
    public PostLeaseResponse postAcquired(UUID leaseId, UUID importBatchId, LocalDate acquiredOn) {
        if (importBatchId == null || acquiredOn == null) {
            throw new IllegalArgumentException("An acquisition post needs its batch and its acquisition date");
        }
        return post(leaseId, importBatchId, Preconditions.FOR_IMPORT_POST, false, Set.of(), acquiredOn);
    }

    private PostLeaseResponse post(UUID leaseId, UUID importBatchId, Preconditions checks, boolean announce) {
        return post(leaseId, importBatchId, checks, announce, Set.of());
    }

    private PostLeaseResponse post(UUID leaseId, UUID importBatchId, Preconditions checks, boolean announce,
                                   Set<UUID> numberExempt) {
        return post(leaseId, importBatchId, checks, announce, numberExempt, null);
    }

    private PostLeaseResponse post(UUID leaseId, UUID importBatchId, Preconditions checks, boolean announce,
                                   Set<UUID> numberExempt, LocalDate notBefore) {
        return post(leaseId, importBatchId, checks, announce, numberExempt, notBefore, false);
    }

    private PostLeaseResponse post(UUID leaseId, UUID importBatchId, Preconditions checks, boolean announce,
                                   Set<UUID> numberExempt, LocalDate notBefore, boolean acceptChequeMismatch) {
        Lease lease = lockLease(leaseId);
        if (checks == Preconditions.FOR_IMPORT_POST && notBefore == null && lease.getFeeTiming() != FeeTiming.AT_POSTING) {
            // F14-18: a cut-over replays PACT, which booked every fee as income on the
            // contract date. ContractImportLeasePoster sets this too; it is repeated
            // here so no cut-over path can defer a fee.
            lease.setFeeTiming(FeeTiming.AT_POSTING);
        }
        if (checks != Preconditions.FOR_IMPORT_POST) {
            // Break-it round 2 F1: before anything is written, and before the deposit
            // carry-forward below could move a terminated lease's deposit onto this one.
            renewalPredecessorProblem(lease).ifPresent(m -> { throw new BusinessRuleViolationException(m); });
        }
        if (lease.predecessorId() != null && checks != Preconditions.FOR_IMPORT_POST) {
            // PR #359 R1 P2-3: refused before anything is written (coded for the web).
            leaseRepository.findByIdScopedToTenant(lease.predecessorId())
                    .ifPresent(p -> LeaseService.requireSameRenter(p, lease.getRenter().getId()));
        }
        // PR #358 R1 P2-2: the rent-free concession the renter signed for is fixed now.
        leaseService.freezeRentFree(lease);
        // Spec §2: a transfer successor ends its predecessor first (CARRY rows, the
        // recognition cut, the TCR, the balance carried as C) and brings the carried
        // instruments onto its own grid — all in this transaction, so a refusal below
        // rolls the whole transfer back.
        if (checks != Preconditions.FOR_IMPORT_POST) {
            // QA-13. Before the transfer step, so everything after reads the filled
            // lines. Not for a cut-over import: its sheet's accounts are reported,
            // never guessed (spec §10.3).
            resolveUnmappedDraftLines(lease, leaseLineRepository.findByLease_IdOrderBySeqNoAsc(leaseId));
        }
        BigDecimal carried = BigDecimal.ZERO;
        if (lease.getTransferredFromLeaseId() != null && checks != Preconditions.FOR_IMPORT_POST) {
            carried = transfers.completeForPosting(lease, this).carriedBalance();
        }
        List<LeaseLine> lines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(leaseId);
        List<Cheque> cheques = chequeRepository.findByLease_IdOrderBySeqNoAsc(leaseId);
        if (lease.getTransferredFromLeaseId() != null && checks != Preconditions.FOR_IMPORT_POST
                && cheques.isEmpty() && carried.signum() < 0
                && lease.getVatTiming() == VatTiming.INSTALMENT && InstalmentVat.contractVat(lines).signum() > 0) {
            // S16-11: a successor the carried (prepaid) balance pays in full has no
            // instalment to carry its tax point — the consideration was received up
            // front, so the VAT is due now: declared on the contract with its tax
            // invoice, as a CONTRACT lease is. If validate refuses below, the
            // transaction rolls this back with everything else.
            lease.setVatTiming(VatTiming.CONTRACT);
        }
        allocateVatIfNeverAllocated(lease, lines, cheques);

        PostingPlan plan = validate(lease, lines, cheques, checks, numberExempt, carried);
        plan.throwIfRefused(propertyIdOf(lease), acceptChequeMismatch);
        // Client ask (16 Dec 2026): the user saw the difference and chose to post anyway.
        GridMismatch acceptedMismatch = acceptChequeMismatch ? plan.chequeMismatch() : null;
        if (acceptedMismatch != null) {
            lease.setAcceptedChequeDifference(acceptedMismatch.difference());
        }

        LocalDate contractOn = notBefore != null && lease.getContractDate().isBefore(notBefore)
                ? notBefore : lease.getContractDate();
        JournalEntry tco = postTco(lease, plan.pairs(), contractOn, contractNarration(lease), importBatchId);
        registerCheques(lease, cheques, importBatchId, numberExempt, notBefore);
        // F14-11: the TCO put CONTRACT-timing VAT on the books, so it is the tax point
        // and its tax invoice is issued now. Never for a cut-over contract.
        if (importBatchId == null && checks != Preconditions.FOR_IMPORT_POST) {
            vatTaxPoints.recordContractVat(lease, lease.getContractDate(), tco.getId(), true);
        }

        // The renter's deposit follows them into the new contract (spec §6.6). It
        // has to happen inside this transaction and before the predecessor is
        // retired: the JV is subject to the same period lock as the TCO, and a
        // renewal that went on the books without the deposit that paid for it
        // would leave the money on a lease nothing will ever settle.
        depositCarryForward.carry(lease, importBatchId);
        if (lease.getTransferredFromLeaseId() != null && checks != Preconditions.FOR_IMPORT_POST) {
            // Spec §2: the lease left behind needs no settlement when nothing is on it.
            transfers.closeIfSettledByTransfer(lease);
        }

        // The predecessor is retired *before* the successor goes ACTIVE, and while
        // the successor's own row is still untouched — see markPredecessorRenewed.
        markPredecessorRenewed(lease, tco.getEntryNumber());

        lease.setPostingJournalId(tco.getId());
        // #99 / F15-06: each line remembers what this post did with it (overwritten,
        // so a cut-over lease reverted to draft and re-posted takes today's rule).
        lines.forEach(LeaseLine::snapshotRecognition);
        // Every posted contract has a number (owner, 1 Dec): renewals, transfers,
        // cut-over imports and contracts posted without "Generate contract" included,
        // so the signed copy saved after this commit, its receipts and statements
        // print it. Late in the post: the per-organisation numbering lock it takes is
        // held until commit, so another post in the organisation waits only for the
        // last steps of this one, not for its journals.
        if (contractNumbers != null) {
            contractNumbers.assignContractNumberIfNull(lease);
        }
        lease.setPostedAt(Instant.now());
        if (InstalmentVat.contractVat(lines).signum() > 0) {
            // What the tax invoices fall back to if the TRN is cleared later — on a CONTRACT
            // lease too (R1 P3-3): its termination, reduction or addendum issues documents.
            lease.setVatTrn(supplierTrn(lease));
        }
        lease.setPostedBy(currentUserId());

        leaseService.markActiveOnPosting(lease, "Lease posted " + tco.getEntryNumber(), announce);
        if (acceptedMismatch != null) {
            noteAcceptedMismatch(lease, acceptedMismatch, tco.getEntryNumber());
        }
        events.publishEvent(new LeasePostedEvent(lease.getTenantId(), lease.getId(), lease.getContractDate()));

        return response(lease, tco, cheques);
    }

    /**
     * Every validation, no writes, HTTP 200 whatever the answer.
     *
     * <p>{@code readOnly} is the guarantee, not a hint: Hibernate flushes nothing
     * from a read-only transaction, so a mistake in here cannot reach the database.
     * It also rules out {@code TenantFiscalSettingsService.get()}, which creates
     * the settings row on first access — the period lock is read straight from the
     * repository instead, and an absent row simply means nothing is locked.</p>
     *
     * <p><b>It answers for the door it is standing in front of</b> (ruling R28). The
     * batch rule {@link #post(UUID)} enforces is reported here too, first in the
     * list: a dry run that said {@code ok: true} for an imported DRAFT contract and
     * then watched the post refuse would be worse than no dry run, because the whole
     * contract of this endpoint is that the review step sees every problem before the
     * button rather than one refusal per attempt.</p>
     */
    static final String NO_CHEQUE_GRID = "The lease has no cheque grid; generate the instalments before posting.";

    /**
     * QA-23: a post-dated cheque with no payee bank posts (cut-over and imported
     * grids carry none), but the review says so: the bank is half of what tells one
     * renter's cheque 100201 from another's, and the deposit slip needs it.
     */
    static List<String> missingBankNotices(List<Cheque> cheques) {
        List<String> rows = cheques.stream()
                .filter(c -> c.getStatus() == ChequeStatus.DRAFT && c.getMode() == ChequeMode.PDC)
                .filter(c -> c.getPayeeBank() == null || c.getPayeeBank().isBlank())
                .map(c -> "#" + c.getSeqNo())
                .toList();
        if (rows.isEmpty()) return List.of();
        return List.of("Post-dated cheque" + (rows.size() == 1 ? " " : "s ") + String.join(", ", rows)
                + (rows.size() == 1 ? " has" : " have") + " no payee bank. Add the bank the cheque is drawn on"
                + " so it can be told apart from the same number on another bank.");
    }

    @Transactional(readOnly = true)
    public PostLeaseDryRunResponse dryRun(UUID leaseId) {
        Lease lease = leaseRepository.findByIdScopedToTenant(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        leaseAccessPolicy.requireReadable(lease);
        List<LeaseLine> lines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(leaseId);
        // The review answers what the post will do, so it fills the same lines — but
        // only inside its own read-only transaction, where nothing is flushed. Joined
        // to a read-write one, the fill would be written on its commit: skipped, and
        // the review reports the unmapped line as before.
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            resolveUnmappedDraftLines(lease, lines);
        }
        List<Cheque> cheques = new ArrayList<>(chequeRepository.findByLease_IdOrderBySeqNoAsc(leaseId));

        // Spec §2: a transfer successor is judged with the rows it will carry and the
        // balance the move will leave (estimated from the ledger as it stands).
        PostingPlan plan;
        List<String> transferProblems = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        List<PostLeaseDryRunResponse.CarriedCheque> carried = List.of();
        LeaseTransferService.Estimate transferEstimate = null;
        if (lease.getTransferredFromLeaseId() != null && lease.getStatus() == LeaseStatus.DRAFT) {
            LeaseTransferService.Estimate est = transfers.estimateForDryRun(lease);
            transferEstimate = est;
            transferProblems.addAll(est.problems());
            // F15-13: the review lists the instruments the post re-registers on this grid.
            carried = est.carried().stream().map(c -> new PostLeaseDryRunResponse.CarriedCheque(c.getSeqNo(),
                    c.getChequeNumber(), c.getChequeDate(), c.getAmount())).toList();
            // S16-06: judged exactly as the post judges it. The carried instruments are
            // not on B's grid yet, so they are passed as instruments the grid will hold
            // (the post appends them before it validates): the grid total, the balance
            // check and its message are the post's, and an empty own grid with a
            // balance still to collect is refused here as it is there.
            plan = validate(lease, lines, cheques, Preconditions.FOR_POST, Set.of(),
                    est.carriedBalance(), est.carriedTotal());
            // R1 P3-8: the S16-11 switch the post makes, said before the button.
            if (cheques.isEmpty() && est.carriedTotal().signum() == 0 && est.carriedBalance().signum() < 0
                    && lease.getVatTiming() == VatTiming.INSTALMENT && InstalmentVat.contractVat(lines).signum() > 0) {
                notices.add("The carried balance pays this contract in full, so there is no instalment to carry its VAT:"
                        + " the VAT is declared on the contract date with a tax invoice when it posts.");
            }
        } else {
            plan = validate(lease, lines, cheques);
        }
        notices.addAll(missingBankNotices(cheques));
        List<String> errors = new ArrayList<>(transferProblems);
        // First, because it is the only one of these that is not about the contract's
        // own contents: no amount of fixing the grid makes this door the right one.
        draftImportBatchProblem(leaseId).ifPresent(errors::add);
        // Client ask (16 Dec 2026): a grid that differs from the amount to collect is not
        // an error here; the post asks the user to confirm it. Said as a warning instead.
        errors.addAll(plan.errorsExceptMismatch(propertyIdOf(lease)));
        GridMismatch mismatch = plan.chequeMismatch();
        if (mismatch != null) {
            notices.add(mismatch.message().substring(0, mismatch.message().length() - 1) + " ("
                    + money(mismatch.difference().abs()) + (mismatch.difference().signum() < 0 ? " short" : " over")
                    + "). Posting asks you to confirm the difference; it stays on the tenant's account"
                    + (mismatch.difference().signum() < 0 ? " as owed." : " as a credit."));
        }
        // F14-13: the unit-occupancy refusal markActiveOnPosting gives at the end of
        // the post, asked the same way, so "Ready to post" cannot precede it.
        if (lease.getStatus() == LeaseStatus.DRAFT || lease.getStatus() == LeaseStatus.PENDING_SIGNATURE) {
            leaseService.postingConflict(lease).ifPresent(errors::add);
            renewalPredecessorProblem(lease).ifPresent(errors::add);
        }
        // What "carry the deposit forward" is actually worth today. Shown because
        // it is not the figure on last year's contract — a partly refunded deposit
        // carries only what is left — and an accountant approving the renewal
        // should see the number before the JV exists. The lock problem it could hit
        // is the contract date's, which is already in `errors`: the JV is dated the
        // same day as the TCO.
        BigDecimal depositCarried = depositCarryForward.total(lease);
        // #100-f: a transfer successor's review lists the transfer's own groups too.
        PostLeaseDryRunResponse.TransferJournals transferJournals = null;
        if (transferEstimate != null && transferEstimate.groups() != null) {
            LeaseTransferService.Groups g = transferEstimate.groups();
            transferJournals = new PostLeaseDryRunResponse.TransferJournals(g.moveDate(), g.pdrReversals(),
                    g.pdrReversalTotal(), g.unearned(), g.unearnedVat(), transferEstimate.carriedBalance(),
                    g.moveDate().plusDays(1), depositCarried);
        }
        // QA-16: a deposit is held, not earned, and never carries VAT: shown on its own.
        BigDecimal deposit = lines.stream()
                .filter(l -> l.getChargeType() != null && l.getChargeType().getBehaviour() == ChargeBehaviour.DEPOSIT)
                .map(LeaseLine::getNetAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new PostLeaseDryRunResponse(
                errors.isEmpty(),
                errors,
                plan.contractValue().subtract(deposit),
                plan.contractValueInclVat().subtract(deposit),
                plan.chequeTotal(),
                depositCarried,
                new PostLeaseDryRunResponse.JournalPlan(1, plan.pairs().size() * 2, cheques.size() + carried.size(),
                        transferJournals),
                carried, notices, deposit,
                mismatch == null ? null : new PostLeaseDryRunResponse.ChequeMismatch(
                        mismatch.amountToCollect(), mismatch.chequeTotal(), mismatch.difference()));
    }

    /**
     * The roles this posting actually needs resolved against the property
     * (spec §5.4), and nothing more.
     *
     * <p>Only what is genuinely reached for:</p>
     * <ul>
     *   <li>{@code RENT_RECEIVABLE} — both journals pivot on it, <em>unless</em> the
     *       lease names its own receivable, in which case the role is never
     *       consulted;</li>
     *   <li>{@code PDC_RECEIVABLE} — every PDR debits it;</li>
     *   <li>{@code OUTPUT_VAT} — only when some line actually carries VAT. It is a
     *       tenant-level mapping most residential landlords will never make, and
     *       demanding it from a VAT-free contract refuses a lease over an account it
     *       would never post to;</li>
     *   <li>a line's own role — only when the line has <em>no</em> credit account, so
     *       the role is the thing that was supposed to supply one. A line that names
     *       its account outright does not need its role mapped: the TCO credits the
     *       account by id and the role is not read. Requiring it anyway refused
     *       perfectly good contracts over a mapping the posting never touches;</li>
     *   <li>{@code BANK} — only when some cheque row names no debit account of its
     *       own. The PDR does not touch the bank; BANK matters at clear time, and a
     *       row with nowhere for its cleared funds to land would strand. A row that
     *       already carries an account is not the property mapping's business.</li>
     * </ul>
     */
    private static Set<AccountRole> requiredRoles(Lease lease, List<LeaseLine> lines, List<Cheque> cheques) {
        Set<AccountRole> roles = EnumSet.of(AccountRole.PDC_RECEIVABLE);
        if (lease.getReceivableAccountId() == null) {
            roles.add(AccountRole.RENT_RECEIVABLE);
        }
        for (LeaseLine line : lines) {
            if (line.getCreditAccount() == null
                    && line.getChargeType() != null && line.getChargeType().getRole() != null
                    // A pass-through's role is nominal: its account is the property's
                    // Utilities leaf, and planLines says so when there is none.
                    && !passThrough(line.getChargeType())) {
                roles.add(line.getChargeType().getRole());
            }
            if (earnedOverTerm(lease, line) && line.getNetAmount() != null && line.getNetAmount().signum() > 0) {
                roles.add(deferralRole(line));
            }
            if (LeaseVat.vatOf(line).signum() > 0) {
                roles.add(AccountRole.OUTPUT_VAT);
                // The TCO parks an INSTALMENT lease's VAT here until each
                // instalment's tax point moves it to OUTPUT_VAT (spec 2026-09-24 §1).
                if (lease.getVatTiming() == VatTiming.INSTALMENT) {
                    roles.add(AccountRole.OUTPUT_VAT_DEFERRED);
                }
            }
        }
        for (Cheque c : cheques) {
            if (c.getDebitAccount() == null) {
                roles.add(AccountRole.BANK);
                break;
            }
        }
        return roles;
    }

    // ------------------------------------------------------------------
    // amend
    // ------------------------------------------------------------------

    /**
     * Replace a posted lease's lines: reverse the TCO, apply the new lines, post a
     * fresh TCO dated the same contract date (spec §6.5).
     *
     * <p>The cheques are not touched. That is the whole reason amendment is
     * restricted to a grid where every row is still REGISTERED: a REGISTERED cheque
     * is paper in a drawer with one journal against it, and leaving it alone is
     * harmless. A DEPOSITED or CLEARED one has money behind it, and the receivable
     * the new TCO raises would no longer be the receivable that money settled. Those
     * rows change through the cheque lifecycle (§7), never through here.</p>
     *
     * <p>Order matters and is deliberate: the new lines are validated and required
     * to still match the cheque grid <em>before</em> the reversal is written. The
     * transaction would roll an early reversal back anyway, but it would also have
     * consumed a TCR number for a correction that never happened, and gaps in a
     * numbered journal series are the kind of thing an auditor asks about.</p>
     *
     * <p><b>Every POSTED {@code TCO} on the lease is reversed, not just the one
     * {@code postingJournalId} names.</b> An extension (spec §6.7) posts a second
     * TCO and deliberately leaves the first on the lease, so a lease that has been
     * extended carries two. This method reposts <em>all</em> the lease's lines —
     * {@code applyLines} replaces the whole set, and the Σ check below is against Σ
     * of the whole register — so reversing one of the two would have left the
     * extension's charges on the books twice: rent receivable and income overstated
     * by exactly the extension's value, while the Σ guard reported everything was
     * fine because it was comparing the new total against the same total. Reverse
     * exactly the journals whose lines are being reposted, and the ledger after an
     * amendment is what a from-scratch posting of the amended lease would be.</p>
     */
    @Transactional
    public PostLeaseResponse amendLines(UUID leaseId, List<LeaseLineInput> newLines, String reason) {
        Lease lease = lockLease(leaseId);
        if (lease.getStatus() != LeaseStatus.ACTIVE) {
            throw new BusinessRuleViolationException(
                    "Only an ACTIVE lease can have its lines amended; this one is " + lease.getStatus());
        }
        if (lease.getPostingJournalId() == null) {
            throw new BusinessRuleViolationException("This lease has no posting journal to amend");
        }
        List<JournalEntry> contractEntries = postedContractEntries(leaseId);
        if (contractEntries.isEmpty()) {
            throw new BusinessRuleViolationException("This lease has no posting journal to amend");
        }
        // F14-32: a credit addendum's TCC and its re-cut schedule are not reposted by
        // an amendment, which rebuilds recognition from the lines alone.
        if (addendumRepository != null && addendumRepository.existsByLease_IdAndKind(leaseId,
                com.datagami.rentaxis.domain.entity.LeaseAddendum.KIND_CREDIT)) {
            throw new BusinessRuleViolationException("This lease has a credit addendum (a mid-term reduction), so its"
                    + " lines can no longer be amended; post a further addendum instead.",
                    "lease.amendAfterCredit", java.util.Map.of());
        }

        List<Cheque> cheques = chequeRepository.findByLease_IdOrderBySeqNoAsc(leaseId);
        for (Cheque c : cheques) {
            if (c.getStatus() != ChequeStatus.REGISTERED) {
                throw new BusinessRuleViolationException("Cheque " + label(c) + " is " + c.getStatus()
                        + "; amend is only possible while all cheques are REGISTERED");
            }
        }
        // Anything whose VAT has been declared is settled, and settled things are
        // corrected by an addendum's delta, never rewritten (spec 2026-09-24 §1).
        vatTaxPoints.requireNothingDeclared(leaseId);

        // #369 R1-P3-3: the contract's VAT before the amendment — on a cut-over CONTRACT
        // lease the difference is documented on its own tax invoice / credit note.
        List<LeaseLine> linesBefore = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(leaseId);
        BigDecimal vatBefore = InstalmentVat.contractVat(linesBefore);
        BigDecimal vendorShareBefore = acquiredVat == null ? BigDecimal.ZERO : acquiredVat.vendorShare(lease);
        BigDecimal contractVatBefore = contractLinesVat(lease, linesBefore);
        BigDecimal taxableBefore = InstalmentVat.contractTaxable(linesBefore);
        List<String> signatureBefore = linesBefore.stream().map(LeasePostingService::amendSignature).toList();

        leaseService.applyAmendedLines(lease, newLines);
        leaseService.syncDerivedTotals(lease);
        List<LeaseLine> lines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(leaseId);
        // Break-it round 1 (money) F5: an amendment that changes nothing used to
        // reverse the contract and post it again — a TCR and a fresh TCO per click,
        // identical totals, a ledger filling with pairs that do nothing. Compared
        // after the lines are resolved (charge type, default account, VAT flag), so
        // "the same line sent a different way" is the same line. Refused before any
        // journal; the transaction rolls the re-inserted lines back.
        if (signatureBefore.equals(lines.stream().map(LeasePostingService::amendSignature).toList())) {
            throw new BusinessRuleViolationException("No changes to amend: the lines are the same as the posted ones.",
                    "lease.amendNoChanges", java.util.Map.of());
        }
        if (lease.getVatTiming() == VatTiming.INSTALMENT) {
            // The new lines may charge different VAT; the register rows are the same
            // paper, so their VAT is re-spread before the Σ check below — kept as it
            // is when the total did not move, and otherwise in proportion to the VAT
            // each row already carries, so a deposit row stays at zero (review P2-3).
            InstalmentVat.respread(cheques, lines);
            chequeRepository.saveAll(cheques);
        }

        // ACTIVE is the right status for an amendment and the wrong one for a first
        // post, so the status rule is checked above and skipped here.
        PostingPlan plan = validate(lease, lines, cheques, Preconditions.FOR_AMEND);
        plan.throwIfRefused(propertyIdOf(lease), false);
        // S16-14 (#376 P1-1): VAT the amendment takes off an acquired lease is the previous
        // owner's to refund, as far as it is theirs — no document of ours for that part.
        // #376 R1-P2-1: the drop on the contract's own lines, times the vendor's share of
        // those lines' VAT before the amendment; an addendum line's VAT is ours.
        BigDecimal vatDrop = contractVatBefore.subtract(contractLinesVat(lease, lines));
        BigDecimal vendorVat = lease.getVatTiming() == VatTiming.CONTRACT && acquiredVat != null
                ? acquiredVat.vendorPart(lease, vatDrop, vendorShareBefore) : BigDecimal.ZERO;
        if (lease.getVatTiming() == VatTiming.CONTRACT
                && InstalmentVat.contractVat(lines).compareTo(vatBefore.subtract(vendorVat)) != 0 && !hasSupplierTrn(lease)) {
            throw new BusinessRuleViolationException("This amendment changes the contract's VAT, so it issues a tax"
                    + " invoice or credit note, and the organisation has no TRN. Add the TRN to the organisation's"
                    + " details first.");
        }

        // Nothing declared, so every point is PLANNED: cancelled here, and the
        // amended event rebuilds the schedule from the re-spread rows. The TCO
        // reversal below carries the deferred credit away with it.
        vatTaxPoints.cancelPlanned(leaseId);

        LocalDate reversedOn = LocalDate.now(clock);
        // #372 review P3-1: months the lock closed before anybody recognised them are
        // folded into the recognition catch-up; the amendment says so.
        com.datagami.rentaxis.core.service.recognition.RecognitionService.LockedUnrecognised folded =
                recognitionService.lockedUnrecognised(leaseId);
        List<String> notices = new ArrayList<>();
        if (folded.months() > 0) {
            notices.add(folded.months() + " month(s) of recognition inside the locked period (" + money(folded.amount())
                    + ") were never posted; the amendment's catch-up dated " + reversedOn
                    + " recognises them instead.");
        }
        // Collected as they are reversed, so the event names exactly the entries this
        // amendment unwound — the contract's own TCO and one per extension.
        List<UUID> reversedJournalIds = new ArrayList<>(contractEntries.size());
        for (JournalEntry contract : contractEntries) {
            postingService.reverse(contract.getId(), reversedOn, reason);
            reversedJournalIds.add(contract.getId());
        }
        // #371 review (amendment-date design): every contract — ours and cut-over — is
        // re-posted on the amendment date, the same day as the reversal. The two net on one
        // date, so no earlier period changes (a balance or P&L as at any past month-end is
        // what it was), and the Output VAT moves by exactly the difference the document below
        // carries. Recognition follows the same rule (RecognitionService.rebuildAfterAmend:
        // posted months kept, one catch-up dated today, the rest planned from today).
        JournalEntry tco = postTco(lease, plan.pairs(), reversedOn, contractNarration(lease));
        // F14-11: a CONTRACT lease that already carries its contract tax invoice gets
        // a TI (or TCN) for the VAT the amendment moved, dated today; one without an
        // invoice of ours (a cut-over, or a lease posted before the rule) gets the
        // difference as an AMENDMENT document dated today.
        vatTaxPoints.recordContractVat(lease, reversedOn, tco.getId(), false);
        if (vendorVat.signum() > 0) {
            acquiredVat.takeByAmendment(lease, vendorVat);
            String n = "VAT the previous owner declared, taken off by the amendment and refunded through them";
            postingService.post(PostingRequest.ofPairs(JournalDocType.JV, reversedOn, n,
                    LeaseChequeRegistrar.dimensions(lease, null), JournalSourceType.LEASE, lease.getId(), null,
                    List.of(PostingRequest.pair(
                            PostingRequest.dr(AccountRole.ACQUISITION_CLEARING, vendorVat).withNarration(n),
                            PostingRequest.cr(AccountRole.OUTPUT_VAT, vendorVat).withNarration(n)))));
            taxableBefore = vatBefore.signum() == 0 ? taxableBefore
                    : taxableBefore.subtract(taxableBefore.multiply(vendorVat).divide(vatBefore, 2, java.math.RoundingMode.HALF_UP));
            vatBefore = vatBefore.subtract(vendorVat);
        }
        vatTaxPoints.recordAmendmentVat(lease, reversedOn, tco.getId(), vatBefore, taxableBefore);

        lease.setPostingJournalId(tco.getId());
        leaseRepository.save(lease);
        leaseService.recordLeaseEvent(lease, LeaseStatus.ACTIVE, LeaseStatus.ACTIVE,
                "Lines amended, reposted as " + tco.getEntryNumber()
                        + (reason == null || reason.isBlank() ? "" : ": " + reason)
                        + (notices.isEmpty() ? "" : ". " + String.join(" ", notices)));
        events.publishEvent(new LeaseAmendedEvent(lease.getTenantId(), lease.getId(), reversedJournalIds, tco.getId()));

        PostLeaseResponse done = response(lease, tco, cheques);
        return new PostLeaseResponse(done.lease(), done.tcoJournalId(), done.tcoEntryNumber(), done.cheques(), notices);
    }

    /** A line as an amendment compares it: what it charges, to whom, for when — not its id or position number. */
    private static String amendSignature(LeaseLine l) {
        return String.join("|",
                l.getChargeType() == null ? "" : String.valueOf(l.getChargeType().getId()),
                l.getCreditAccount() == null ? "" : String.valueOf(l.getCreditAccount().getId()),
                plain(l.getGrossAmount()),
                plain(l.getDiscountAmount()),
                l.getNarration() == null ? "" : l.getNarration().trim(),
                String.valueOf(l.isVatApplicable()),
                String.valueOf(l.getPeriodStart()),
                String.valueOf(l.getPeriodEnd()),
                String.valueOf(l.getAddendumId()));
    }

    private static String plain(BigDecimal amount) {
        return amount == null ? "0" : amount.stripTrailingZeros().toPlainString();
    }

    /** Convenience overload for the controller's request body. */
    @Transactional
    public PostLeaseResponse amendLines(UUID leaseId, AmendLeaseLinesRequest request) {
        return amendLines(leaseId, request.lines(), request.reason());
    }

    /**
     * Every still-POSTED {@code TCO} raised against this lease, oldest first — the
     * contract's own and one per extension.
     *
     * <p>There is no column listing them and there deliberately is not one: a lease
     * extended three times would need three, and {@code postingJournalId} already
     * names the first. They are found the way every other journal on a lease is
     * found, by {@code sourceType LEASE / sourceId leaseId}, narrowed to TCO (a
     * deposit carry-forward JV shares the source) and to POSTED (a TCO an earlier
     * amendment already reversed is history, and {@code PostingService.reverse}
     * refuses to reverse it twice anyway).</p>
     */
    private List<JournalEntry> postedContractEntries(UUID leaseId) {
        return journalEntryRepository
                .findBySourceTypeAndSourceIdOrderByEntryDateAscCreatedAtAsc(JournalSourceType.LEASE, leaseId)
                .stream()
                .filter(e -> e.getDocType() == JournalDocType.TCO && e.getStatus() == JournalStatus.POSTED)
                .toList();
    }

    // ------------------------------------------------------------------
    // validation
    // ------------------------------------------------------------------

    /**
     * Everything that could stop this lease posting, collected.
     *
     * <p>Roles are resolved with {@code resolveOrNull}, never with {@code resolve}
     * in a try/catch: {@code AccountResolver} is a {@code @Transactional} proxy, so
     * an exception thrown out of {@code resolve} marks this transaction
     * rollback-only on its way through the interceptor and the catch block cannot
     * undo it. The dry run would then "succeed" and its commit would fail with
     * "Transaction silently rolled back".</p>
     */
    private PostingPlan validate(Lease lease, List<LeaseLine> lines, List<Cheque> cheques) {
        return validate(lease, lines, cheques, Preconditions.FOR_POST);
    }

    /**
     * Which "is this lease untouched?" checks apply.
     *
     * <p>They are two separate questions and an amendment answers them differently:
     * an ACTIVE lease with REGISTERED cheques is exactly what amendment operates on,
     * while for a first post either one would mean the contract is already on the
     * books. One shared flag hid that, and reading {@code validate(…, false)} at the
     * call site told you nothing about which rule was being waived.</p>
     */
    /*
     * pdcNumbersRequired (#80): a post-dated cheque with no number cannot be
     * matched at the bank, bounced by number or searched for, so a post refuses
     * one. The cut-over keeps the rule too — ContractImportValidator already
     * refuses a PDC row without its number, so a batch never reaches here with one.
     *
     * The PORTFOLIO import keeps the rule too, with one narrow exemption: the
     * rows the import itself GENERATED (deposit and fee rows; a contract with no
     * Cheques-sheet rows is left a draft by the import since changeset 210, so its
     * generated grid never reaches here) — passed by id, never "every row of this door" — have
     * no number to give, and refusing would leave a running tenancy off the books
     * (gap #83), the worse error. The import result counts them so the numbers
     * are typed in afterwards (ChequeDetailsService, bulk attach). A row the
     * sheet stated carries its UniqueId and is not exempt.
     */
    private record Preconditions(boolean leaseMustBeUnposted, boolean chequesMustBeDraft,
                                 boolean periodLockApplies, boolean pdcNumbersRequired) {
        static final Preconditions FOR_POST = new Preconditions(true, true, true, true);
        /** An amendment does not touch the cheques, so it has nothing to say about their numbers. */
        static final Preconditions FOR_AMEND = new Preconditions(false, false, true, false);
        /**
         * A cut-over import: the same untouched-lease rules, and no period-lock
         * pre-check. Its journals carry the batch id and {@code PostingService}
         * exempts them, so checking the lock here would refuse a contract the
         * ledger is about to accept — see {@link #post(UUID, UUID)}.
         */
        static final Preconditions FOR_IMPORT_POST = new Preconditions(true, true, false, true);
        /**
         * A portfolio import's post: the interactive rules, lock included — its
         * journals carry no batch id, so {@code PostingService} enforces the lock on
         * them and the pre-check has to say so first.
         */
        static final Preconditions FOR_PORTFOLIO_IMPORT = new Preconditions(true, true, true, true);
    }

    private PostingPlan validate(Lease lease, List<LeaseLine> lines, List<Cheque> cheques, Preconditions checks) {
        return validate(lease, lines, cheques, checks, Set.of());
    }

    private PostingPlan validate(Lease lease, List<LeaseLine> lines, List<Cheque> cheques, Preconditions checks,
                                 Set<UUID> numberExempt) {
        return validate(lease, lines, cheques, checks, numberExempt, BigDecimal.ZERO);
    }

    /**
     * @param carried spec §2: C, the balance a transfer carries from the lease left
     *                behind (negative when prepaid): the rows must total the contract
     *                incl. VAT plus C
     */
    private PostingPlan validate(Lease lease, List<LeaseLine> lines, List<Cheque> cheques, Preconditions checks,
                                 Set<UUID> numberExempt, BigDecimal carried) {
        return validate(lease, lines, cheques, checks, numberExempt, carried, BigDecimal.ZERO);
    }

    /**
     * @param carriedInstruments S16-06: the total of the instruments a transfer will
     *                           carry onto this grid but that are not on it yet — the
     *                           dry run's view; the post appends them before it
     *                           validates and passes zero. Counted in the grid total
     *                           exactly as the appended rows are.
     */
    private PostingPlan validate(Lease lease, List<LeaseLine> lines, List<Cheque> cheques, Preconditions checks,
                                 Set<UUID> numberExempt, BigDecimal carried, BigDecimal carriedInstruments) {
        // Errors about the accounts this posting would use — a line's credit account
        // or the lease's receivable override. They rank above the role-level
        // complaint, which is usually the same gap seen from further away.
        List<String> accountErrors = new ArrayList<>();
        List<String> otherErrors = new ArrayList<>();
        Set<AccountRole> missingRoles = EnumSet.noneOf(AccountRole.class);

        if (checks.leaseMustBeUnposted()
                && lease.getStatus() != LeaseStatus.DRAFT && lease.getStatus() != LeaseStatus.PENDING_SIGNATURE) {
            if (lease.getStatus() == LeaseStatus.ACTIVE && lease.getPostingJournalId() == null) {
                // What the pre-v2 portfolio import left behind (gap #83): ACTIVE, with
                // no contract journal. Posting from ACTIVE would skip the DRAFT-only
                // grid rules the whole post relies on, so it is refused — but by name,
                // so nobody reads "this one is ACTIVE" as "it is already on the books".
                otherErrors.add("This lease is ACTIVE but was never posted (no contract journal), so it is"
                        + " not on the books. An ACTIVE lease cannot be posted; recreate it as a draft"
                        + " and post that.");
            } else {
                otherErrors.add("Only a DRAFT or PENDING_SIGNATURE lease can be posted; this one is "
                        + lease.getStatus() + ".");
            }
        }
        if (lease.getContractDate() == null) {
            otherErrors.add("The lease has no contract date.");
        } else if (checks != Preconditions.FOR_IMPORT_POST
                && !manualDates.allows(PostingDatePath.LEASE_POST, lease.getContractDate())) {
            // Break-it R4 money4 F2: a draft saved with 2099 (before the rule, or around
            // it) must not post its TCO, PDRs and deposit carry in 2099.
            try {
                manualDates.require(PostingDatePath.LEASE_POST, lease.getContractDate());
            } catch (BusinessRuleViolationException e) {
                otherErrors.add(e.getMessage());
            }
        }
        // PR #359 R1 P2-3: a renewal or transfer drafted before the lease was assigned
        // is in the outgoing renter's name.
        if (lease.predecessorId() != null && checks != Preconditions.FOR_IMPORT_POST) {
            leaseRepository.findByIdScopedToTenant(lease.predecessorId()).ifPresent(p -> {
                try {
                    LeaseService.requireSameRenter(p, lease.getRenter().getId());
                } catch (BusinessRuleViolationException e) {
                    otherErrors.add(e.getMessage());
                }
            });
        }
        if (lines.isEmpty()) {
            accountErrors.add("The lease has no charged lines.");
        }
        accountErrors.addAll(receivableOverrideErrors(lease));

        LinePlan linePlan = planLines(lease, lines);
        BigDecimal net = linePlan.net();
        BigDecimal gross = linePlan.gross();
        List<Pair> pairs = linePlan.pairs();
        accountErrors.addAll(linePlan.errors());
        if (!lines.isEmpty() && gross.signum() <= 0) {
            accountErrors.add("The lease charges nothing to post.");
        }

        missingRoles.addAll(unmappedRoles(lease, lines, cheques));

        BigDecimal balanceCarried = carried == null ? BigDecimal.ZERO : carried;
        BigDecimal instruments = carriedInstruments == null ? BigDecimal.ZERO : carriedInstruments;
        BigDecimal chequeTotal = instruments;
        boolean noRows = cheques.isEmpty() && instruments.signum() == 0;
        BigDecimal expected = gross.add(balanceCarried);
        // Client ask 14 Dec 2026 (PR #548 review r1 I4): an addendum may have been accepted
        // with cheques that differ from its charge. The register keeps that difference, so
        // an amendment's grid is expected to total the lines plus every confirmed one.
        BigDecimal acceptedDifference = checks == Preconditions.FOR_AMEND && addendumRepository != null
                && lease.getId() != null
                ? addendumRepository.sumAcceptedChequeDifference(lease.getTenantId(), lease.getId())
                : BigDecimal.ZERO;
        // Changeset 228 (client report, 15 Dec 2026): a portfolio-import contract whose cheques
        // differed from what it collects was imported as given; the difference is on the lease
        // and on the tenant's receivable, and every check of this grid expects it.
        BigDecimal leaseDifference = lease.getAcceptedChequeDifference() == null
                ? BigDecimal.ZERO : lease.getAcceptedChequeDifference();
        acceptedDifference = acceptedDifference.add(leaseDifference);
        expected = expected.add(acceptedDifference);
        // S16-11: a transfer successor the carried balance already pays in full (the
        // renter prepaid the old term) has nothing to collect, so it needs no grid of
        // its own. A surplus (the new term is worth less than the prepaid balance)
        // stays on the new lease's receivable as a credit for its settlement.
        boolean transfer = lease.getTransferredFromLeaseId() != null && checks != Preconditions.FOR_IMPORT_POST;
        GridMismatch mismatch = null;
        boolean paidByCarriedBalance = transfer && noRows && balanceCarried.signum() < 0
                && gross.signum() > 0 && expected.signum() <= 0;
        if (noRows && !paidByCarriedBalance && !(transfer && balanceCarried.signum() != 0)) {
            otherErrors.add(NO_CHEQUE_GRID);
        }
        for (Cheque c : cheques) {
            chequeTotal = chequeTotal.add(c.getAmount() == null ? BigDecimal.ZERO : c.getAmount());
            if (checks.chequesMustBeDraft() && c.getStatus() != ChequeStatus.DRAFT) {
                // A registered row already has a PDR against it; posting the lease
                // would raise a second one for the same instrument.
                otherErrors.add("Cheque " + label(c) + " is " + c.getStatus()
                        + "; a lease can only be posted while every cheque is still DRAFT.");
            }
            // Reported here rather than left to PostingService's "Line amounts must be
            // positive": that one fires halfway through writing the grid's journals,
            // so the dry run would have promised a clean post and the real one would
            // die on the fourth PDR.
            if (c.getAmount() == null || c.getAmount().signum() <= 0) {
                otherErrors.add("Cheque " + label(c) + " must be for an amount greater than zero.");
            }
            if (c.getChequeDate() == null) {
                otherErrors.add("Cheque " + label(c) + " has no cheque date.");
            }
            if (checks.pdcNumbersRequired() && c.getMode() == ChequeMode.PDC
                    && (c.getChequeNumber() == null || c.getChequeNumber().isBlank())
                    && !numberExempt.contains(c.getId())) {
                // Cash and transfer rows have no cheque number by nature.
                otherErrors.add("Cheque #" + c.getSeqNo() + " has no number; a post-dated cheque needs"
                        + " its number before the lease is posted.");
            }
            // Changeset 210 (7 Dec 2026 meeting): a cheque carries its MICR line's routing
            // and account numbers, for reconciliation, and staff cannot skip them. The draft
            // grid saves without them (as it saves a PDC without its number); the post is
            // where they are required, under the same flag and exemption as the number. An
            // amendment (FOR_AMEND) does not ask, so a contract posted before is untouched.
            // A transferred-in copy (S16) is the same paper the old contract registered, so it
            // is not asked again: a contract posted before this rule transfers as it is.
            // Unlike the number rule above, the import's own generated rows (numberExempt) are
            // asked too (9 Dec ruling: MICR is mandatory on every PDC). Such a lease fails the
            // post and the portfolio import keeps it as a DRAFT with the reason.
            // Owner ruling 14 Dec 2026: a cheque the cut-over import brought in without them
            // (micrMissingAtImport, changeset 220) posts as it is — it is gated at deposit
            // instead (ChequeService) — but a number it does carry must still be well formed.
            // PR #541 review: the mark is only set on a cheque imported REGISTERED. One the
            // cut-over imported as already deposited, cleared or bounced is past its deposit
            // (and can no longer be edited), so it is not asked for them either.
            boolean importedPastDeposit = c.getImportedStatus() != null
                    && c.getImportedStatus() != com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REGISTERED;
            if (checks.pdcNumbersRequired() && c.getMode() == ChequeMode.PDC
                    && c.getTransferredFromId() == null && (c.isMicrMissingAtImport() || importedPastDeposit)) {
                String which = "Cheque #" + c.getSeqNo()
                        + (c.getChequeNumber() == null || c.getChequeNumber().isBlank() ? "" : " (" + c.getChequeNumber() + ")");
                for (String p : com.datagami.rentaxis.core.service.cheque.ChequeMicr.problems(
                        c.getRoutingNumber(), c.getDraweeAccountNo(), false)) {
                    otherErrors.add(which + ": " + p + ".");
                }
            } else if (checks.pdcNumbersRequired() && c.getMode() == ChequeMode.PDC
                    && c.getTransferredFromId() == null) {
                String which = "Cheque #" + c.getSeqNo()
                        + (c.getChequeNumber() == null || c.getChequeNumber().isBlank() ? "" : " (" + c.getChequeNumber() + ")");
                if (com.datagami.rentaxis.core.service.cheque.ChequeMicr.normalize(c.getRoutingNumber()) == null) {
                    otherErrors.add(which + " has no routing number; a cheque needs the routing and account"
                            + " numbers from its MICR line before the contract is posted.");
                }
                if (com.datagami.rentaxis.core.service.cheque.ChequeMicr.normalize(c.getDraweeAccountNo()) == null) {
                    otherErrors.add(which + " has no account number; a cheque needs the routing and account"
                            + " numbers from its MICR line before the contract is posted.");
                }
                for (String p : com.datagami.rentaxis.core.service.cheque.ChequeMicr.problems(
                        c.getRoutingNumber(), c.getDraweeAccountNo(), false)) {
                    otherErrors.add(which + ": " + p + ".");
                }
            }
            if (c.getPostingDate() == null) {
                otherErrors.add("Cheque " + label(c) + " has no posting date.");
            }
        }
        if (paidByCarriedBalance) {
            // Nothing to collect and no rows: nothing to compare.
        } else if (transfer && balanceCarried.signum() != 0 && chequeTotal.compareTo(expected) != 0) {
            BigDecimal gap = expected.subtract(chequeTotal);
            otherErrors.add("Cheque grid totals " + money(chequeTotal) + " but the new contract incl. VAT is "
                    + money(gross) + " and the balance carried from the old lease is " + money(balanceCarried)
                    + ", so the rows must total " + money(expected) + " (" + money(gap.abs())
                    + (gap.signum() > 0 ? " still to collect)." : " too much)."));
        } else if (!noRows && chequeTotal.compareTo(expected) != 0 && acceptedDifference.signum() == 0) {
            String message = "Cheque grid totals " + money(chequeTotal)
                    // QA-16: gross includes the refundable deposit, which the screens no
                    // longer call "contract value"; it is the amount the cheques collect.
                    + " but the amount to collect" + (gross.compareTo(net) == 0 ? " is " : " incl. VAT is ")
                    + money(gross) + ".";
            otherErrors.add(message);
            mismatch = confirmableMismatch(checks, transfer, gross.add(balanceCarried), chequeTotal, message);
        } else if (!noRows && chequeTotal.compareTo(expected) != 0) {
            // #556 review I1: never "totals X but the amount is X" — the rows are measured
            // against the amount plus the difference accepted with them.
            String message = "Cheque grid totals " + money(chequeTotal) + " but must total " + money(expected)
                    + ": the amount to collect" + (gross.compareTo(net) == 0 ? " is " : " incl. VAT is ")
                    + money(gross) + " and the accepted cheque difference is " + money(acceptedDifference)
                    + (checks == Preconditions.FOR_AMEND ? "." : ". A grid saved again on the draft"
                            + " drops the imported difference.");
            otherErrors.add(message);
            mismatch = confirmableMismatch(checks, transfer, gross.add(balanceCarried), chequeTotal, message);
        }
        otherErrors.addAll(instalmentVatErrors(lease, lines, cheques, checks.periodLockApplies()));
        // F14-19: the same paper (drawer bank, number, renter) registered on another
        // lease. Not for a cut-over post: that replays what the old system held.
        if (checks != Preconditions.FOR_IMPORT_POST) {
            otherErrors.addAll(numberClash.clashes(lease, cheques));
        }
        // F14-11: a CONTRACT lease's post issues its tax invoice, which needs the
        // supplier's TRN. A cut-over contract issues none (PACT invoiced it).
        if (checks != Preconditions.FOR_IMPORT_POST && lease.getVatTiming() == VatTiming.CONTRACT
                && InstalmentVat.contractVat(lines).signum() > 0 && supplierTrn(lease) == null) {
            otherErrors.add("This contract charges VAT on the contract date, so posting it issues a tax invoice,"
                    + " and the organisation has no TRN. Add the TRN to the organisation's details first.");
        }

        if (checks.periodLockApplies()) {
            // #371 review (amendment-date design): an amendment writes only on its own
            // date — the reversal, the re-posted contract and the recognition catch-up —
            // and touches no cheque, so that date is the one the lock is asked about. A
            // contract date inside a locked month does not block it, and nothing posts there.
            otherErrors.addAll(checks == Preconditions.FOR_AMEND
                    ? periodLockErrors(LocalDate.now(clock), List.of())
                    : periodLockErrors(lease, cheques));
        }

        return new PostingPlan(pairs, net, gross, chequeTotal, missingRoles, accountErrors, otherErrors, mismatch);
    }

    /** The refusal code of a cheque grid that differs from the amount to collect (Common.errors.lease.chequeMismatch). */
    public static final String CHEQUE_MISMATCH_CODE = "lease.chequeMismatch";

    /**
     * A grid that differs from the amount to collect, which the user may confirm and post
     * anyway (client ask, 16 Dec 2026).
     *
     * @param difference {@code chequeTotal - amountToCollect}: what the lease keeps as its
     *                   accepted cheque difference once confirmed
     * @param message    the refusal's English text, as it stands in the plan's errors
     */
    record GridMismatch(BigDecimal amountToCollect, BigDecimal chequeTotal, BigDecimal difference, String message) {

        BusinessRuleViolationException refusal() {
            return new BusinessRuleViolationException(message, CHEQUE_MISMATCH_CODE, java.util.Map.of(
                    "amountToCollect", money(amountToCollect),
                    "chequeTotal", money(chequeTotal),
                    "difference", money(difference.abs()),
                    "direction", difference.signum() < 0 ? "short" : "over"));
        }
    }

    /**
     * Only the interactive post of a contract made by hand may be confirmed: an amendment,
     * a cut-over or portfolio import and a transfer successor keep their refusals.
     */
    private static GridMismatch confirmableMismatch(Preconditions checks, boolean transfer, BigDecimal amountToCollect,
                                                    BigDecimal chequeTotal, String message) {
        if (checks != Preconditions.FOR_POST || transfer) return null;
        return new GridMismatch(amountToCollect, chequeTotal, chequeTotal.subtract(amountToCollect), message);
    }

    /**
     * The contract's Activity tab says who posted it with a cheque difference, and what
     * it was. created_by is a user (fk_interaction_user): set only when the caller is one.
     */
    private void noteAcceptedMismatch(Lease lease, GridMismatch m, String tcoNumber) {
        if (leaseNotes == null) return;
        UUID by = currentUserId();
        String who = by == null || users == null ? null : users.findDisplayNameById(by).orElse(null);
        com.datagami.rentaxis.domain.entity.LeaseInteraction note = new com.datagami.rentaxis.domain.entity.LeaseInteraction();
        note.setTenantId(lease.getTenantId());
        note.setLease(lease);
        note.setType(com.datagami.rentaxis.domain.entity.enums.InteractionType.NOTE);
        note.setDirection(com.datagami.rentaxis.domain.entity.enums.InteractionDirection.INTERNAL);
        note.setOccurredAt(Instant.now(clock));
        note.setCreatedBy(who == null ? null : by);
        boolean short_ = m.difference().signum() < 0;
        note.setSummary("Posted (" + tcoNumber + ") with a cheque difference accepted"
                + (who == null ? "" : " by " + who) + ": the cheques total " + money(m.chequeTotal())
                + " and the amount to collect is " + money(m.amountToCollect()) + ", a difference of "
                + money(m.difference().abs()) + (short_
                        ? " short, which stays owed on the tenant's account."
                        : " over, which stays on the tenant's account as a credit (an advance)."));
        leaseNotes.save(note);
    }

    /** The note above. Field-injected like the other late collaborators, so the constructor stays as it was. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.LeaseInteractionRepository leaseNotes;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.UserRepository users;

    /**
     * The {@code TCO} pairs a set of lines would raise, and everything wrong with
     * the accounts they name.
     *
     * <p>Split out of {@link #validate} because an extension posts a further TCO
     * for its <em>new lines only</em> (spec §6.7) and has to build it by the very
     * same rules: one pair per line against the lease's receivable, a second pair
     * against {@code OUTPUT_VAT} where the line carries VAT, the same narration
     * rule, the same re-check of a credit account that may have been retired since
     * the line was entered. Copying thirty lines of that into the extension is how
     * two doors onto one ledger come to disagree about which account a fee credits.
     * Package-visible, not public: {@code LeaseRenewalService} is the only caller
     * and this is not an API.</p>
     */
    LinePlan planLines(Lease lease, List<LeaseLine> lines) {
        List<String> errors = new ArrayList<>();
        BigDecimal net = BigDecimal.ZERO;
        BigDecimal gross = BigDecimal.ZERO;
        List<Pair> pairs = new ArrayList<>();
        for (LeaseLine line : lines) {
            ChargeType type = line.getChargeType();
            String code = type != null ? type.getCode() : "?";
            String where = "Line " + line.getSeqNo() + " (" + code + ")";
            BigDecimal lineNet = line.getNetAmount() == null ? BigDecimal.ZERO : line.getNetAmount();
            BigDecimal lineVat = LeaseVat.vatOf(line);
            net = net.add(lineNet);
            gross = gross.add(lineNet).add(lineVat);

            Account credit = line.getCreditAccount();
            if (credit == null) {
                // The draft was allowed to be saved unmapped (see LeaseLine); this is
                // where that debt comes due.
                errors.add(passThrough(type)
                        ? where + " is a utility recovered at cost and the property has no Utilities expense"
                            + " account. Generate the property's accounts, or pick an account on the line."
                        : where + " has no credit account.");
                continue;
            }
            // Re-checked rather than trusted: the account was an active leaf of the
            // right type when the line was entered, and a chart of accounts is edited
            // between drafting a lease and posting it.
            if (credit.isGroup()) {
                errors.add(where + ": credit account " + credit.getCode() + " is a group account.");
                continue;
            }
            if (!credit.isActive()) {
                errors.add(where + ": credit account " + credit.getCode() + " is inactive.");
                continue;
            }

            if (passThrough(type) && credit.getAccountType() == AccountType.INCOME) {
                // F14-18: a draft saved before its type became a pass-through still
                // names an income leaf; recovered-at-cost utilities are never income.
                errors.add(where + " is a utility recovered at cost, but its credit account " + credit.getCode()
                        + " is income. Pick the property's Utilities expense account.");
                continue;
            }

            String narration = narrationOf(line, type);
            if (lineNet.signum() > 0) {
                // F14-18: a periodic fee on a lease posted under the new rule is
                // billed for the term and earned month by month — parked in
                // UNEARNED_CHARGES here, released to the line's own income account by
                // the recognition run. Every other line credits its account as before.
                PostingRequest.Line credited = earnedOverTerm(lease, line)
                        ? PostingRequest.cr(deferralRole(line), lineNet)
                        : PostingRequest.cr(credit.getId(), lineNet);
                pairs.add(PostingRequest.pair(
                        LeaseChequeRegistrar.drReceivable(lease, lineNet).withNarration(narration),
                        credited.withNarration(narration)));
            }
            if (lineVat.signum() > 0) {
                String vatNarration = "VAT on " + (type != null ? type.getNameEn() : code);
                // INSTALMENT: the contract is not a tax invoice, so it creates no tax
                // point — the VAT waits in OUTPUT_VAT_DEFERRED for each instalment's
                // (spec 2026-09-24 §1). CONTRACT: a lease posted before that model,
                // whose VAT has always been declared on the contract date.
                AccountRole vatRole = lease.getVatTiming() == VatTiming.CONTRACT
                        ? AccountRole.OUTPUT_VAT : AccountRole.OUTPUT_VAT_DEFERRED;
                pairs.add(PostingRequest.pair(
                        LeaseChequeRegistrar.drReceivable(lease, lineVat).withNarration(vatNarration),
                        PostingRequest.cr(vatRole, lineVat).withNarration(vatNarration)));
            }
        }
        return new LinePlan(pairs, net, gross, errors);
    }

    /**
     * F14-18: whether this line is a periodic fee the lease earns over its term —
     * a FEE of a RENT_LIKE charge type on a lease posted under the new rule. The
     * TCO defers it and {@code RecognitionService} schedules it; both ask here.
     */
    public static boolean earnedOverTerm(Lease lease, LeaseLine line) {
        ChargeType type = line.getChargeType();
        // PR #358 R1: a utility recovered at cost follows the same schedule — held in
        // UNEARNED_CHARGES at posting and released month by month to the property's
        // Utilities expense leaf (the line's account) as it is recovered, so a year's
        // expense is offset only by that year's recovery and an early exit refunds the
        // rest. It is still never income.
        ChargeRecognition r = type == null ? null : type.getRecognition();
        if (type == null || type.getBehaviour() != ChargeBehaviour.FEE) return false;
        if (lease.getFeeTiming() == FeeTiming.OVER_TERM) {
            return r == ChargeRecognition.RENT_LIKE || r == ChargeRecognition.PASS_THROUGH;
        }
        // PR #369 R1 P3-6: on a lease posted at-posting (a cut-over), an addendum signed
        // after go-live follows the new-lease rule — its RENT_LIKE fee is stamped RENT_LIKE
        // when it is written (LeaseVariationService) and earned over the remaining term.
        // Replayed contract lines were stamped ONE_OFF at the cut-over post and keep the
        // legacy rule; a PASS_THROUGH line is recovered at cost either way, never income.
        return r == ChargeRecognition.RENT_LIKE && line.getPostedRecognition() == ChargeRecognition.RENT_LIKE;
    }

    /**
     * Where the TCO parks a line {@link #earnedOverTerm} earns over the term. Follow-up
     * ruling R5: a utility recovered at cost is held in {@code UTILITIES_RECOVERABLE}
     * (B-01-09), apart from the periodic fees in {@code UNEARNED_CHARGES} (B-01-08).
     * Asked only at posting: a segment records the leaf it was deferred into, so a
     * lease posted before the role existed keeps releasing from B-01-08.
     */
    public static AccountRole deferralRole(LeaseLine line) {
        return passThrough(line.getChargeType()) ? AccountRole.UTILITIES_RECOVERABLE : AccountRole.UNEARNED_CHARGES;
    }

    private static boolean passThrough(ChargeType type) {
        return type != null && type.getBehaviour() == ChargeBehaviour.FEE
                && type.getRecognition() == ChargeRecognition.PASS_THROUGH;
    }

    /** What {@link #planLines} found: the entry to write, its totals, and its complaints. */
    record LinePlan(List<Pair> pairs, BigDecimal net, BigDecimal gross, List<String> errors) {
    }

    /**
     * QA-13 (26 Nov prod pass): a draft saved while its property had no accounts
     * keeps lines with no credit account. Once the accountant generates the
     * property's accounts, the post (and its dry run) gives those lines the account
     * a fresh save would — instead of refusing until someone re-saves the draft.
     * Only lines with no account are touched; one the user picked is never replaced.
     * Only a contract not yet posted: a posted line's account is history.
     */
    void resolveUnmappedDraftLines(Lease lease, List<LeaseLine> lines) {
        if (lease.getStatus() != LeaseStatus.DRAFT && lease.getStatus() != LeaseStatus.PENDING_SIGNATURE) {
            return;
        }
        UUID propertyId = propertyIdOf(lease);
        for (LeaseLine line : lines) {
            if (line.getCreditAccount() == null) {
                Account account = leaseService.defaultCreditAccountFor(line.getChargeType(), propertyId);
                if (account != null) {
                    line.setCreditAccount(account);
                }
            }
        }
    }

    /**
     * The roles {@link #requiredRoles} asks for that the property has no account
     * for. Package-visible for the same reason as {@link #planLines}: an extension
     * needs exactly this question answered about its own lines and rows.
     */
    Set<AccountRole> unmappedRoles(Lease lease, List<LeaseLine> lines, List<Cheque> cheques) {
        Set<AccountRole> missing = EnumSet.noneOf(AccountRole.class);
        UUID propertyId = propertyIdOf(lease);
        for (AccountRole role : requiredRoles(lease, lines, cheques)) {
            if (accountResolver.resolveOrNull(role, propertyId) == null) {
                missing.add(role);
            }
        }
        return missing;
    }

    /**
     * The lease's own receivable account, when it overrides the property's
     * (spec §6.3). Both the TCO's debits and every PDR's credit go to it, so a bad
     * one poisons the whole posting.
     *
     * <p>Loaded through {@code findByIdScopedToTenant} — JPQL, so the Hibernate
     * tenant filter applies. Spring Data's {@code findById} bypasses filters in
     * Hibernate 7, and this id reached the row from a request body: handing it
     * straight to {@code PostingService}, which looks accounts up by id, would let a
     * lease in one tenant raise its receivable against another tenant's leaf.</p>
     */
    private List<String> receivableOverrideErrors(Lease lease) {
        UUID id = lease.getReceivableAccountId();
        if (id == null) return List.of();
        String where = "The lease's receivable account ";
        Account account = accountRepository.findByIdScopedToTenant(id).orElse(null);
        if (account == null) {
            return List.of(where + id + " does not exist.");
        }
        if (account.isGroup()) {
            return List.of(where + account.getCode() + " is a group account.");
        }
        if (!account.isActive()) {
            return List.of(where + account.getCode() + " is inactive.");
        }
        if (account.getAccountType() != AccountType.ASSET) {
            return List.of(where + account.getCode() + " must be an ASSET account.");
        }
        return List.of();
    }

    /**
     * The period lock, read rather than asserted.
     *
     * <p>{@code PostingService} enforces this itself on every entry, so a post that
     * skipped this check would still be refused — but only after the TCO had been
     * written and, for a cheque dated in a closed month, only on the fourth PDR.
     * Checking here means the dry run can say so and the refusal names the date the
     * accountant has to move.</p>
     */
    private List<String> periodLockErrors(Lease lease, List<Cheque> cheques) {
        return periodLockErrors(lease.getContractDate(), cheques);
    }

    /** The tenant's period lock, or null. */
    LocalDate booksLockedThrough() {
        UUID tenantId = TenantContextHolder.getTenantId();
        return tenantId == null ? null : fiscalSettingsRepository.findById(tenantId)
                .map(TenantFiscalSettings::getBooksLockedThrough).orElse(null);
    }

    /**
     * The same check against an explicit entry date. An extension's TCO carries the
     * <em>extension's</em> contract date, not the lease's original one, and its
     * rows carry their own posting dates; asking the lease would check a period
     * nothing is being written into.
     */
    List<String> periodLockErrors(LocalDate entryDate, List<Cheque> cheques) {
        LocalDate locked = booksLockedThrough();
        if (locked == null) return List.of();

        List<String> errors = new ArrayList<>();
        if (entryDate != null && !entryDate.isAfter(locked)) {
            errors.add("Cannot post on " + entryDate + ": books are locked through " + locked + ".");
        }
        for (Cheque c : cheques) {
            if (c.getPostingDate() != null && !c.getPostingDate().isAfter(locked)) {
                errors.add("Cheque " + label(c) + " cannot post on " + c.getPostingDate()
                        + ": books are locked through " + locked + ".");
            }
        }
        return errors;
    }

    /**
     * What stops an INSTALMENT lease's VAT from being declared instalment by
     * instalment (spec 2026-09-24 §1):
     * <ul>
     *   <li>{@code Σ row.vat_amount} must equal the contract's VAT exactly — the
     *       rows are what the tax points will move, so a fils short strands it in
     *       the deferred account for ever. A grid that was never allocated (every
     *       row zero) is not refused: {@link #allocateVatIfNeverAllocated} spreads
     *       it at post, and the dry run reports what that post would see;</li>
     *   <li>the organisation needs a TRN — every tax point issues a tax invoice
     *       (product decision 2026-09-24) and one without the supplier's TRN is not
     *       a tax invoice;</li>
     *   <li>no row's tax point may fall inside the period lock: the nightly job skips
     *       a locked date, so the VAT would never be declared.</li>
     * </ul>
     * A legacy CONTRACT lease is exempt from all three; a lease that charges no VAT
     * must carry none on its rows (review P2-4).
     */
    private List<String> instalmentVatErrors(Lease lease, List<LeaseLine> lines, List<Cheque> cheques,
                                             boolean periodLockApplies) {
        if (lease.getVatTiming() != VatTiming.INSTALMENT) return List.of();
        BigDecimal contractVat = InstalmentVat.contractVat(lines);
        BigDecimal rowVat = InstalmentVat.rowVat(cheques);
        if (contractVat.signum() == 0) {
            // A grid that still carries VAT from before the lines stopped charging it
            // would declare VAT the contract never charged (review P2-4).
            return rowVat.signum() == 0 ? List.of() : List.of("The cheque grid carries VAT of " + money(rowVat)
                    + " but the contract charges none; set every instalment's VAT to zero, or re-spread the VAT.");
        }
        List<String> errors = new ArrayList<>();
        if (rowVat.signum() != 0 && rowVat.compareTo(contractVat) != 0) {
            errors.add("The cheque grid carries VAT of " + money(rowVat) + " but the contract charges "
                    + money(contractVat) + "; the instalments' VAT must add up to the contract's.");
        }
        if (supplierTrn(lease) == null) {
            errors.add("This contract charges VAT, so each instalment issues a tax invoice, and the"
                    + " organisation has no TRN. Add the TRN to the organisation's details first.");
        }
        if (periodLockApplies) {
            for (Cheque c : cheques) {
                boolean carriesVat = rowVat.signum() == 0 || (c.getVatAmount() != null && c.getVatAmount().signum() > 0);
                if (carriesVat) errors.addAll(taxPointLockErrors(List.of(c)));
            }
        }
        return errors;
    }

    /**
     * What stops an addendum's or extension's new rows from being declared (review
     * P2-2, P3-2, P3-4) — the same three rules the first post applies, on the new
     * lines and rows only: their VAT adds up to the new lines', the organisation (or
     * the lease's snapshot) has a TRN, and no new row's tax point falls in the
     * locked period, where the job would skip it for ever and a termination could
     * not post it. A CONTRACT lease is exempt, as at first post.
     */
    List<String> newRowsVatErrors(Lease lease, List<LeaseLine> newLines, List<Cheque> newRows) {
        if (lease.getVatTiming() != VatTiming.INSTALMENT) return List.of();
        BigDecimal charged = InstalmentVat.contractVat(newLines);
        BigDecimal rowVat = InstalmentVat.rowVat(newRows);
        List<String> errors = new ArrayList<>();
        if (rowVat.compareTo(charged) != 0) {
            errors.add("The new rows carry VAT of " + money(rowVat) + " but the new lines charge "
                    + money(charged) + "; the rows' VAT must add up to the lines'.");
        }
        if (charged.signum() > 0 && supplierTrn(lease) == null) {
            errors.add("These lines charge VAT, so each instalment issues a tax invoice, and the"
                    + " organisation has no TRN. Add the TRN to the organisation's details first.");
        }
        errors.addAll(taxPointLockErrors(newRows.stream()
                .filter(c -> c.getVatAmount() != null && c.getVatAmount().signum() > 0).toList()));
        return errors;
    }

    /** "Cheque X's VAT tax point (D) falls in a locked period" for each row dated on or before the lock. */
    private List<String> taxPointLockErrors(List<Cheque> rows) {
        UUID tenantId = TenantContextHolder.getTenantId();
        LocalDate locked = tenantId == null ? null : fiscalSettingsRepository.findById(tenantId)
                .map(TenantFiscalSettings::getBooksLockedThrough).orElse(null);
        if (locked == null) return List.of();
        List<String> errors = new ArrayList<>();
        for (Cheque c : rows) {
            LocalDate taxPoint = VatTaxPointService.taxPointDate(c);
            if (taxPoint != null && !taxPoint.isAfter(locked)) {
                errors.add("Cheque " + label(c) + "'s VAT tax point (" + taxPoint
                        + ") falls in a locked period: books are locked through " + locked + ".");
            }
        }
        return errors;
    }

    /**
     * #372 review P2-1: the date of this lease's latest amendment — the day its
     * contract was last reversed and re-posted (the reversal's date) — or null when it
     * was never amended. An amendment's recognition keeps what was earned through the
     * day before and restates the elapsed period in one catch-up dated that day, so a
     * termination or a reduction may not take effect before it.
     */
    public LocalDate latestAmendmentDate(UUID leaseId) {
        LocalDate latest = null;
        for (JournalEntry e : journalEntryRepository.findBySourceTypeAndSourceIdOrderByEntryDateAscCreatedAtAsc(
                JournalSourceType.LEASE, leaseId)) {
            if (e.getDocType() != JournalDocType.TCO || e.getReversedById() == null) continue;
            LocalDate reversedOn = journalEntryRepository.findById(e.getReversedById())
                    .map(JournalEntry::getEntryDate).orElse(null);
            if (reversedOn != null && (latest == null || reversedOn.isAfter(latest))) latest = reversedOn;
        }
        return latest;
    }

    /** #372 review P2-1: the refusal for an act effective before the lease's latest amendment, or null. */
    public String beforeAmendmentProblem(UUID leaseId, LocalDate effective, String act) {
        LocalDate amended = effective == null ? null : latestAmendmentDate(leaseId);
        if (amended == null || !effective.isBefore(amended)) return null;
        String day = amended.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"));
        return "This lease's lines were amended on " + day + ", and its recognition was restated from that day; "
                + act + " cannot take effect before it. Date it on or after " + day + ".";
    }

    /** S16-04: whether a tax invoice for this lease can name its supplier's TRN. */
    boolean hasSupplierTrn(Lease lease) {
        return supplierTrn(lease) != null;
    }

    /**
     * PR #369 R1 P3-3: the refusal every door that hands contract VAT back gives before
     * it writes anything — termination, its preview, a transfer and its dry run, a credit
     * addendum — because the credit note needs the supplier's TRN.
     */
    static final String NO_TRN_FOR_CREDIT_NOTE = "Ending or reducing this contract hands VAT back on a tax credit note,"
            + " and the organisation has no TRN. Add the TRN to the organisation's details first.";

    /** S16-14 (#376 P1-1): the previous owner's VAT on an acquired lease. Setter-injected. */
    private com.datagami.rentaxis.core.service.vat.AcquiredLeaseVat acquiredVat;

    @org.springframework.beans.factory.annotation.Autowired
    void setAcquiredVat(com.datagami.rentaxis.core.service.vat.AcquiredLeaseVat acquiredVat) {
        this.acquiredVat = acquiredVat;
    }

    /** The VAT the lease's contract lines (not an addendum's) charge. */
    private static BigDecimal contractLinesVat(Lease lease, List<LeaseLine> lines) {
        BigDecimal v = BigDecimal.ZERO;
        for (LeaseLine l : lines) {
            if (com.datagami.rentaxis.core.service.vat.AcquiredLeaseVat.contractLine(lease, l)) v = v.add(LeaseVat.vatOf(l));
        }
        return v;
    }

    /**
     * Null when a credit note for {@code vat} can be issued on this lease; else {@link #NO_TRN_FOR_CREDIT_NOTE}.
     * S16-14: callers pass our part only — the vendor's part of an acquired lease's VAT
     * carries no credit note of ours ({@code AcquiredLeaseVat}).
     */
    String creditNoteTrnProblem(Lease lease, BigDecimal vat) {
        return vat != null && vat.signum() > 0 && !hasSupplierTrn(lease) ? NO_TRN_FOR_CREDIT_NOTE : null;
    }

    /**
     * The TRN this lease's tax invoices will carry: the organisation's, or failing
     * that the one snapshotted on the lease when it first posted. Null when neither.
     */
    private String supplierTrn(Lease lease) {
        UUID tenantId = lease.getTenantId();
        String trn = tenantId == null ? null : landlordOrgs.findById(tenantId).map(o -> o.getTrn()).orElse(null);
        if (trn != null && !trn.isBlank()) return trn.trim();
        return lease.getVatTrn() == null || lease.getVatTrn().isBlank() ? null : lease.getVatTrn();
    }

    /**
     * A grid saved before its lease's VAT was spread over it — every row still at
     * zero while the contract charges VAT — is allocated pro rata here, at post,
     * rather than refused: nothing about it is wrong except that nobody asked.
     * Only an INSTALMENT lease's DRAFT rows are touched.
     */
    private void allocateVatIfNeverAllocated(Lease lease, List<LeaseLine> lines, List<Cheque> cheques) {
        if (lease.getVatTiming() != VatTiming.INSTALMENT || cheques.isEmpty()) return;
        BigDecimal contractVat = InstalmentVat.contractVat(lines);
        if (contractVat.signum() == 0 || InstalmentVat.rowVat(cheques).signum() != 0) return;
        if (cheques.stream().anyMatch(c -> c.getStatus() != ChequeStatus.DRAFT)) return;
        InstalmentVat.fill(cheques, java.util.Set.of(), lines);
        chequeRepository.saveAll(cheques);
    }

    /**
     * The outcome of {@link #validate}: what would be written, and what is stopping
     * it.
     *
     * <p>The three buckets are kept apart for one reason: an unmapped role is worth
     * a distinct exception type so the UI can offer "map it now", but only when it
     * is the <em>only</em> problem. A line with no credit account is the more
     * specific complaint about the very same gap, and reporting the role instead
     * would send the accountant to the property's Accounts tab when the answer is
     * on the line in front of them.</p>
     */
    private record PostingPlan(List<Pair> pairs,
                               BigDecimal contractValue,
                               BigDecimal contractValueInclVat,
                               BigDecimal chequeTotal,
                               Set<AccountRole> missingRoles,
                               List<String> accountErrors,
                               List<String> otherErrors,
                               /* Client ask (16 Dec 2026): set when the grid's difference may be confirmed; its message is in otherErrors too. */
                               GridMismatch chequeMismatch) {

        List<String> errors(UUID propertyId) {
            return errors(propertyId, otherErrors);
        }

        /** Every error but a confirmable grid difference (the dry run reports that as a warning). */
        List<String> errorsExceptMismatch(UUID propertyId) {
            return errors(propertyId, othersExceptMismatch());
        }

        private List<String> othersExceptMismatch() {
            if (chequeMismatch == null) return otherErrors;
            List<String> others = new ArrayList<>(otherErrors);
            others.remove(chequeMismatch.message());
            return others;
        }

        private List<String> errors(UUID propertyId, List<String> others) {
            List<String> all = new ArrayList<>(accountErrors);
            if (!missingRoles.isEmpty()) {
                all.add(new UnmappedAccountRoleException(missingRoles, propertyId).getMessage());
            }
            all.addAll(others);
            return all;
        }

        /**
         * @param acceptMismatch the user confirmed a grid that differs from the amount to
         *                       collect; only that difference is waived
         */
        void throwIfRefused(UUID propertyId, boolean acceptMismatch) {
            List<String> others = acceptMismatch ? othersExceptMismatch() : otherErrors;
            if (accountErrors.isEmpty() && others.isEmpty() && !missingRoles.isEmpty()) {
                throw new UnmappedAccountRoleException(missingRoles, propertyId);
            }
            List<String> all = errors(propertyId, others);
            if (all.isEmpty()) return;
            if (!acceptMismatch && chequeMismatch != null && all.size() == 1) {
                // The grid's difference is the only problem: coded, with its figures, so the
                // screen can ask "Do you still want to post?".
                throw chequeMismatch.refusal();
            }
            throw new BusinessRuleViolationException(String.join(" ", all));
        }
    }

    // ------------------------------------------------------------------
    // writing
    // ------------------------------------------------------------------

    private JournalEntry postTco(Lease lease, List<Pair> pairs) {
        return postTco(lease, pairs, lease.getContractDate(), contractNarration(lease));
    }

    JournalEntry postTco(Lease lease, List<Pair> pairs, LocalDate entryDate, String narration) {
        return postTco(lease, pairs, entryDate, narration, null);
    }

    /**
     * A {@code TCO} on this lease with a date and a narration of the caller's
     * choosing — what an extension posts (spec §6.7).
     *
     * <p>Same doc type, same source, same dimensions as the contract's own
     * posting, because in the ledger an extension <em>is</em> more of the same
     * contract: the renter owes more against the same receivable under the same
     * lease. It is found by {@code sourceType LEASE / sourceId leaseId} alongside
     * the original, which is why nothing new is written onto the lease to point at
     * it — {@code lease.postingJournalId} keeps naming the first TCO, the one an
     * amendment would reverse.</p>
     */
    JournalEntry postTco(Lease lease, List<Pair> pairs, LocalDate entryDate, String narration,
                         UUID importBatchId) {
        return postingService.post(PostingRequest.ofPairs(
                JournalDocType.TCO,
                entryDate,
                narration,
                LeaseChequeRegistrar.dimensions(lease, null),
                JournalSourceType.LEASE,
                lease.getId(),
                importBatchId,
                pairs));
    }

    /**
     * One PDR per row, whatever the mode: a bank transfer promised for March is a
     * receivable in exactly the way a cheque dated March is, and giving cash rows
     * their own treatment is how the register and the ledger came to disagree about
     * what was outstanding.
     *
     * <p>Delegated row by row to {@link LeaseChequeRegistrar} rather than posted
     * here. A lease posts its whole grid at once; {@code ChequeService} registers a
     * replacement, a penalty row or a late receipt one at a time on a lease already
     * on the books. Both have to raise the identical entry — same pair, same
     * dimensions, same date rule, same receivable override — and two copies of that
     * would eventually differ on exactly the detail nobody re-reads.</p>
     */
    private void registerCheques(Lease lease, List<Cheque> cheques, UUID importBatchId, Set<UUID> numberExempt,
                                 LocalDate notBefore) {
        for (Cheque c : cheques) {
            if (numberExempt.contains(c.getId())) {
                chequeRegistrar.registerGeneratedByImport(lease, c);
            } else {
                chequeRegistrar.register(lease, c, importBatchId, notBefore);
            }
        }
    }

    /**
     * A renewal retires the lease it replaces (spec §6.6). The unit stays occupied
     * throughout — the renter has not moved out, and a moment of VACANT is a moment
     * the unit is lettable to somebody else.
     *
     * <p><b>Flushed on its own, before the successor's row is touched.</b>
     * {@code ux_leases_one_active_per_unit} (changeset 80) is a partial unique index
     * on the unit of every ACTIVE lease, and Hibernate orders the updates within a
     * flush by entity id — a random UUID. Queue both rows and roughly half the time
     * the successor's "status = ACTIVE" is written before the predecessor's
     * "status = RENEWED", the index sees two ACTIVE leases on one unit and the whole
     * post dies on a constraint violation. Flushing here means the predecessor has
     * left ACTIVE before anything else can join it.</p>
     */
    private void markPredecessorRenewed(Lease lease, String entryNumber) {
        if (lease.getRenewedFromLeaseId() == null) return;
        Lease predecessor = leaseRepository.findByIdScopedToTenant(lease.getRenewedFromLeaseId()).orElse(null);
        if (predecessor == null) return;

        // The three statuses LeaseRenewalService will renew from. An EXPIRED or
        // NOTICE_GIVEN predecessor is retired here too: RENEWED is not merely "was
        // active and stopped", it is "handed its unit, and possibly its deposit, to
        // the next contract", and that is exactly what has just happened to it.
        if (RENEWABLE_PREDECESSOR.contains(predecessor.getStatus())) {
            LeaseStatus previous = predecessor.getStatus();
            predecessor.setStatus(LeaseStatus.RENEWED);
            leaseRepository.saveAndFlush(predecessor);
            leaseService.recordLeaseEvent(predecessor, previous, LeaseStatus.RENEWED,
                    "Renewed by " + entryNumber);
        }

        // The renewal funnel closes when the successor is on the books, not when
        // somebody remembers to tick it. markRenewedIfOpen, not markRenewed: this
        // is a @Transactional proxy, and the NotFoundException the throwing variant
        // raises for a lease with no open opportunity — an early renewal, or one
        // already closed by hand — would mark this whole post rollback-only.
        renewalOpportunities.markRenewedIfOpen(predecessor.getId());
    }

    /**
     * Break-it round 2 F1: why this renewal can no longer post, if it cannot. The
     * renew endpoint only lets an ACTIVE, EXPIRED or NOTICE_GIVEN lease be renewed,
     * but the draft it cuts can sit for weeks; if the predecessor is terminated (or
     * renewed by a sibling) meanwhile, posting the draft carried the leaving renter's
     * deposit onto a contract for a tenancy that had ended, and the terminated lease's
     * settlement had nothing left to refund. The post refuses with this; the dry run
     * lists it, so the Post dialog says it before the button.
     */
    public Optional<String> renewalPredecessorProblem(Lease lease) {
        if (lease.getRenewedFromLeaseId() == null) return Optional.empty();
        if (lease.getStatus() != LeaseStatus.DRAFT && lease.getStatus() != LeaseStatus.PENDING_SIGNATURE) {
            return Optional.empty();
        }
        Lease predecessor = leaseRepository.findByIdScopedToTenant(lease.getRenewedFromLeaseId()).orElse(null);
        if (predecessor == null || RENEWABLE_PREDECESSOR.contains(predecessor.getStatus())) return Optional.empty();
        return Optional.of("This renewal can no longer be posted: the lease it renews is " + predecessor.getStatus()
                + ", and only an ACTIVE, ON_HOLD, EXPIRED or NOTICE_GIVEN lease can be renewed."
                + " Delete this draft and draft a new contract instead.");
    }

    /** What a lease must be for a successor's post to retire it (spec §6.6). */
    static final Set<LeaseStatus> RENEWABLE_PREDECESSOR =
            EnumSet.of(LeaseStatus.ACTIVE, LeaseStatus.EXPIRED, LeaseStatus.ON_HOLD, LeaseStatus.NOTICE_GIVEN);

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /**
     * The lease row, locked, tenant-checked and access-checked.
     *
     * <p>A NOWAIT conflict is a 400 that says "try again", not a 500: the other
     * caller is almost certainly the same accountant double-clicking Post.</p>
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.LeaseAddendumRepository addendumRepository;

    /** Spec §2: lazy, because the transfer reuses the termination core, which posts through this class. */
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private LeaseTransferService transfers;

    Lease lockLease(UUID leaseId) {
        Lease lease;
        try {
            lease = leaseRepository.findByIdForUpdate(leaseId)
                    .orElseThrow(() -> new NotFoundException("Lease not found"));
        } catch (PessimisticLockingFailureException e) {
            throw new RowLockedException(
                    "This lease is being posted by another request. Please try again.");
        }
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }
        leaseAccessPolicy.requireReadable(lease);
        return lease;
    }

    /**
     * What the ledger row is called. The line's own narration when the user wrote
     * one — "Rent 01-Oct-26 to 30-Sep-27" is more use in a ledger than "Rent" —
     * and the charge type's name otherwise.
     */
    private static String narrationOf(LeaseLine line, ChargeType type) {
        if (line.getNarration() != null && !line.getNarration().isBlank()) return line.getNarration();
        return type != null ? type.getNameEn() : null;
    }

    private static String contractNarration(Lease lease) {
        Unit unit = lease.getUnit();
        Property property = unit != null ? unit.getProperty() : null;
        StringBuilder sb = new StringBuilder("Tenancy contract");
        if (property != null) sb.append(' ').append(property.getNameEn());
        if (unit != null) sb.append(' ').append(unit.getUnitNumber());
        if (lease.getContractNumber() != null) sb.append(" - ").append(lease.getContractNumber());
        return sb.toString();
    }

    static UUID propertyIdOf(Lease lease) {
        Unit unit = lease.getUnit();
        return unit != null && unit.getProperty() != null ? unit.getProperty().getId() : null;
    }

    /** How a refusal names a cheque: by its number when it has one, else by its row. */
    private static String label(Cheque c) {
        return c.getChequeNumber() != null && !c.getChequeNumber().isBlank()
                ? c.getChequeNumber() : "row " + c.getSeqNo();
    }

    PostLeaseResponse response(Lease lease, JournalEntry tco, List<Cheque> cheques) {
        List<ChequeDTO> rows = chequeQueries.getObject().dtos(cheques);
        return new PostLeaseResponse(leaseService.getLeaseById(lease.getId()), tco.getId(), tco.getEntryNumber(), rows);
    }

    private static UUID currentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof String s)) return null;
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
