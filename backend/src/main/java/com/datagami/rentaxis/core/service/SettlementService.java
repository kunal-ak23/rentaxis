package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.SaveSettlementDTO;
import com.datagami.rentaxis.api.dto.SettlementResponseDTO;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.recognition.RecognitionEntryDTO;
import com.datagami.rentaxis.api.dto.settlement.AdditionLineDTO;
import com.datagami.rentaxis.api.dto.settlement.DeductionLineDTO;
import com.datagami.rentaxis.api.dto.settlement.FinalizeSettlementRequest;
import com.datagami.rentaxis.api.dto.settlement.OutstandingInstrumentDTO;
import com.datagami.rentaxis.api.dto.settlement.SettlementStatementDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.LeaseChequeRegistrar;
import com.datagami.rentaxis.core.service.lease.LeaseClosureService;
import com.datagami.rentaxis.core.service.lease.LeaseDepositLedger;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.penalty.PenaltyAssessmentService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseEvent;
import com.datagami.rentaxis.domain.entity.LeaseSettlement;
import com.datagami.rentaxis.domain.entity.LeaseSettlementDeduction;
import com.datagami.rentaxis.domain.entity.TenantFiscalSettings;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.AccountType;
import com.datagami.rentaxis.domain.entity.enums.AdditionCategory;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.DeductionCategory;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.LineItemType;
import com.datagami.rentaxis.domain.entity.enums.RecognitionStatus;
import com.datagami.rentaxis.domain.entity.enums.SettlementStatus;
import com.datagami.rentaxis.domain.repository.AccountRepository;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.JournalEntryRepository;
import com.datagami.rentaxis.domain.repository.LeaseEventRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementDeductionRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementRepository;
import com.datagami.rentaxis.domain.repository.TenantFiscalSettingsRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The move-out statement and the one journal that closes it (spec §9.2).
 *
 * <p><b>The statement is drawn, not stored.</b> Every figure comes from the ledger
 * and the register on each read: what the tenancy earned is Σ its POSTED
 * recognition rows, what the renter owes is the rent receivable's own balance on
 * this lease, what the landlord is holding is the credit balance of the deposit
 * accounts. None of it is re-derived from the contract columns — a lease that was
 * terminated mid-term has a truncated segment whose {@code amount} is now the
 * earned figure, a deposit may have been partly refunded or carried into a
 * renewal, and arrears computed from the register's dates cannot see an approved
 * penalty or the unearned rent a termination handed back.</p>
 *
 * <p><b>Finalise posts exactly one {@code STL}, with no pairs.</b> A settlement is
 * genuinely n-to-n — several deposit accounts released against several deduction
 * accounts, a receivable and a bank — and there is no clearing account to hang
 * pairs off. The lines are:</p>
 * <ul>
 *   <li>{@code Dr} each deposit account for the balance it holds on this lease;</li>
 *   <li>{@code Dr} each addition's account (the landlord giving income back);</li>
 *   <li>{@code Cr} each deduction's account;</li>
 *   <li>the rent receivable, moved to where the settlement leaves it — flat when
 *       the landlord pays out, at {@code −netRefund} when the renter still owes;</li>
 *   <li>{@code Cr} the chosen bank for the refund, when there is one.</li>
 * </ul>
 *
 * <p>It balances by construction: the receivable movement is
 * {@code −receivableBalance − min(netRefund, 0)} and the bank line is
 * {@code max(netRefund, 0)}, so debits less credits collapse to
 * {@code netRefund − netRefund}. {@code PostingService} enforces it anyway, and
 * {@code SettlementServiceIT} asserts every line by account.</p>
 *
 * <p><b>Order and atomicity.</b> Finalise locks the lease row first, then
 * validates, then posts, then writes the settlement and the lease status — one
 * transaction, so a refused {@code STL} cannot leave a FINALIZED row behind, and
 * two clerks pressing the button queue rather than both reading a DRAFT.</p>
 */
@Service
public class SettlementService {

    /**
     * A contract whose settlement may be closed: one that has ended.
     *
     * <p>EXPIRED is here as well as TERMINATED because a tenancy that simply ran
     * its course is settled by the same statement without §9.1's steps 1–2
     * (spec §9.2, last sentence) — there is no unearned rent to reverse and no
     * paper to hand back, but the deposit still has to come off the books.</p>
     *
     * <p><b>RENEWED is here too</b> (review I-1). Spec §6.6 makes the deposit the
     * accountant's choice: carry it forward "or a settlement on the old lease".
     * With {@code carryDepositForward=false} the successor charges its own deposit
     * line and the predecessor's stays on the predecessor's dimension — and that
     * lease can never be terminated (it was not cut short, and
     * {@code LeaseTerminationService} rightly refuses it), so without this the money
     * was stranded: finalise answered "terminate it first" and terminate answered
     * "settle it instead". The statement is the ordinary one; there is simply no
     * unearned rent and no paper to hand back, exactly as for an expiry.</p>
     *
     * <p><b>CLOSED is not here</b> (review M-3). Closure already requires a
     * FINALIZED settlement, so CLOSED-and-still-settleable is unreachable outside
     * legacy data; if it were reached with a balance due it would raise a
     * collection row on a contract whose register refuses every transition — money
     * nobody could ever take. The already-FINALIZED check below is what refuses a
     * second settlement, and it is unaffected.</p>
     */
    private static final Set<LeaseStatus> SETTLEABLE =
            EnumSet.of(LeaseStatus.TERMINATED, LeaseStatus.EXPIRED, LeaseStatus.RENEWED);

    /**
     * Where a deduction's money goes when the line does not say (spec §9.2).
     *
     * <p>{@code UNPAID_RENT} and {@code PENALTIES} are deliberately absent and are
     * refused rather than defaulted, because both are <em>already charged</em> —
     * though not, as an earlier version of this note claimed, both in
     * {@code receivableBalance}:</p>
     * <ul>
     *   <li>an approved <b>penalty</b> posts {@code Dr RENT_RECEIVABLE / Cr penalty
     *       income} and immediately raises a CASH collection row whose {@code PDR}
     *       credits the receivable straight back. Its net movement there is nil and
     *       the money is in {@code PDC_RECEIVABLE} — it is on the register, which is
     *       where it gets collected, and {@code instrumentsOutstanding} reports it;</li>
     *   <li><b>unpaid rent</b> splits: what a termination handed back is on the
     *       receivable (the reversed {@code PDR} re-debited it) and is netted by
     *       {@code receivableBalance}; what §9.1's keep list left for collection
     *       kept its {@code PDR} and is on the register with the penalties.</li>
     * </ul>
     *
     * <p>Either way a deduction line for one of them charges it a second time. The
     * refusals say which of the two homes the money is actually in.</p>
     */
    /**
     * F14-37: recharges that are supplies of the landlord's — repairing damage,
     * cleaning, replacing keys. On a lease that charges VAT they carry 5 % output
     * VAT and a tax invoice. Utility arrears are not among them: recovered at cost
     * they pass through to the utility account, and the early-termination fee and
     * "other" keep their own treatment.
     */
    /** F14-36: the narration of the STL's refund-payable credit — how a reader finds that line again (R2 N2). */
    public static final String REFUND_PAYABLE_NARRATION = "Deposit refund payable to the renter";

    static final String OUTPUT_VAT_NARRATION = "Output VAT on recharges deducted at settlement";

    static final java.util.Set<DeductionCategory> VATABLE_RECHARGES = java.util.EnumSet.of(
            DeductionCategory.PROPERTY_DAMAGE, DeductionCategory.CLEANING, DeductionCategory.KEY_REPLACEMENT);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.LeaseLineRepository leaseLines;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.core.service.vat.VatTaxPointService vatTaxPoints;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate jdbc;

    private static final Map<DeductionCategory, AccountRole> DEDUCTION_ROLES =
            new EnumMap<>(Map.of(
                    DeductionCategory.PROPERTY_DAMAGE, AccountRole.MAINTENANCE_CHARGES,
                    DeductionCategory.CLEANING, AccountRole.MAINTENANCE_CHARGES,
                    DeductionCategory.KEY_REPLACEMENT, AccountRole.MAINTENANCE_CHARGES,
                    DeductionCategory.UTILITY_ARREARS, AccountRole.MAINTENANCE_CHARGES,
                    DeductionCategory.EARLY_TERMINATION_FEE, AccountRole.RENT_PENALTY,
                    // Plan A7: pulling a cheque back from the bank is a penalty the
                    // tenant pays, booked to the building's rent-penalty income.
                    DeductionCategory.CHEQUE_PULLBACK, AccountRole.RENT_PENALTY,
                    // Vacating SOP: the short-notice penalty is a penalty, like the early-termination fee.
                    DeductionCategory.NOTICE_PENALTY, AccountRole.RENT_PENALTY,
                    DeductionCategory.OTHER, AccountRole.OTHER_INCOME));

    /**
     * …and for an addition, which the {@code STL} <em>debits</em>.
     *
     * <p>{@code PREPAID_RENT} and {@code UTILITY_OVERPAYMENT} are absent for the
     * mirror reason: rent paid in advance and a utility overpayment are credits on
     * the receivable already, and the statement subtracts the receivable.</p>
     */
    private static final Map<AdditionCategory, AccountRole> ADDITION_ROLES =
            new EnumMap<>(Map.of(
                    AdditionCategory.DEPOSIT_INTEREST, AccountRole.OTHER_INCOME,
                    AdditionCategory.LANDLORD_COMPENSATION, AccountRole.OTHER_INCOME,
                    AdditionCategory.OTHER, AccountRole.OTHER_INCOME));

    private final LeaseSettlementRepository leaseSettlementRepository;
    private final LeaseSettlementDeductionRepository leaseSettlementDeductionRepository;
    private final LeaseRepository leaseRepository;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final ChequeRepository chequeRepository;
    private final AccountRepository accountRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final LeaseEventRepository leaseEventRepository;
    private final UserRepository userRepository;
    private final TenantFiscalSettingsRepository fiscalSettings;
    private final LeaseDepositLedger depositLedger;
    /** S16-09 / R1 P3-5. */
    @org.springframework.beans.factory.annotation.Autowired
    private com.datagami.rentaxis.core.service.penalty.PenaltyLapse penaltyLapse;
    private final PenaltyAssessmentService penaltyAssessmentService;
    private final DeductionAttachmentService deductionAttachmentService;
    private final RecognitionService recognitionService;
    private final LedgerQueryService ledgerQueryService;
    private final AccountResolver accountResolver;
    private final PostingService postingService;
    private final ChequeService chequeService;
    private final LeaseClosureService closure;
    private final Clock clock;

    public SettlementService(LeaseSettlementRepository leaseSettlementRepository,
                             LeaseSettlementDeductionRepository leaseSettlementDeductionRepository,
                             LeaseRepository leaseRepository,
                             LeaseAccessPolicy leaseAccessPolicy,
                             ChequeRepository chequeRepository,
                             AccountRepository accountRepository,
                             JournalEntryRepository journalEntryRepository,
                             LeaseEventRepository leaseEventRepository,
                             UserRepository userRepository,
                             TenantFiscalSettingsRepository fiscalSettings,
                             LeaseDepositLedger depositLedger,
                             PenaltyAssessmentService penaltyAssessmentService,
                             DeductionAttachmentService deductionAttachmentService,
                             RecognitionService recognitionService,
                             LedgerQueryService ledgerQueryService,
                             AccountResolver accountResolver,
                             PostingService postingService,
                             ChequeService chequeService,
                             LeaseClosureService closure,
                             Clock clock) {
        this.leaseSettlementRepository = leaseSettlementRepository;
        this.leaseSettlementDeductionRepository = leaseSettlementDeductionRepository;
        this.leaseRepository = leaseRepository;
        this.leaseAccessPolicy = leaseAccessPolicy;
        this.chequeRepository = chequeRepository;
        this.accountRepository = accountRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.leaseEventRepository = leaseEventRepository;
        this.userRepository = userRepository;
        this.fiscalSettings = fiscalSettings;
        this.depositLedger = depositLedger;
        this.penaltyAssessmentService = penaltyAssessmentService;
        this.deductionAttachmentService = deductionAttachmentService;
        this.recognitionService = recognitionService;
        this.ledgerQueryService = ledgerQueryService;
        this.accountResolver = accountResolver;
        this.postingService = postingService;
        this.chequeService = chequeService;
        this.closure = closure;
        this.clock = clock;
    }

    // ------------------------------------------------------------------
    // the statement
    // ------------------------------------------------------------------

    /**
     * The statement as it stands right now: the ledger, plus whatever lines the
     * draft carries.
     *
     * <p>Readable rather than manageable — a property manager may see what ending
     * a tenancy in their building costs. Only the finance roles may save or
     * finalise (see the controller's role gate).</p>
     */
    @Transactional(readOnly = true)
    public SettlementStatementDTO statement(UUID leaseId) {
        // Object-level authorisation first, on the unscoped row: the role gate
        // admits PROPERTY_MANAGER, so without this a manager could read the
        // deposit and deduction detail of a building they were never assigned.
        leaseAccessPolicy.requireReadable(leaseRepository.findById(leaseId).orElse(null));
        Lease lease = findLeaseWithTenantCheck(leaseId);
        LeaseSettlement draft = leaseSettlementRepository.findByLeaseId(leaseId).orElse(null);
        return buildStatement(lease, storedLines(leaseId), draft != null && draft.isApplyDeposit(), Forfeit.of(draft));
    }

    /** Client answer #15: the draft's forfeit choice — off, all of the remainder (amount null), or part of it. */
    record Forfeit(boolean on, BigDecimal amount) {
        static final Forfeit NONE = new Forfeit(false, null);

        static Forfeit of(LeaseSettlement settlement) {
            return settlement == null || !settlement.isForfeitDeposit() ? NONE
                    : new Forfeit(true, settlement.getForfeitAmount());
        }
    }

    /** #15: the narration of the STL's forfeited-income credit. */
    public static final String FORFEIT_NARRATION = "Security deposit forfeited";

    /**
     * Every figure, from the ledger.
     *
     * <p>Lines are read from the settlement rather than passed in by the caller so
     * that the statement a screen shows and the statement finalise posts are
     * literally the same computation over the same rows.</p>
     */
    private SettlementStatementDTO buildStatement(Lease lease, List<LeaseSettlementDeduction> lines,
                                                  boolean applyDeposit, Forfeit forfeit) {
        UUID leaseId = lease.getId();
        UUID propertyId = propertyIdOf(lease);

        List<RecognitionEntryDTO> schedule = recognitionService.scheduleFor(leaseId);
        BigDecimal earnedRent = schedule.stream()
                // F14-18: rent only; a periodic fee's earned months are not rent.
                .filter(r -> r.status() == RecognitionStatus.POSTED && r.rent())
                .map(RecognitionEntryDTO::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        int unrecognised = (int) schedule.stream()
                .filter(r -> r.status() == RecognitionStatus.PLANNED).count();

        // The register once: what it has collected and what it is still holding are
        // two questions about the same rows, and a second query is a second chance
        // to disagree.
        List<Cheque> register = chequeRepository.findByLease_IdOrderBySeqNoAsc(leaseId);
        BigDecimal receivedTotal = register.stream()
                .filter(c -> c.getStatus() == ChequeStatus.CLEARED)
                .map(Cheque::getAmount)
                .filter(a -> a != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        // What the landlord is still owed on paper. This is PDC receivable, NOT the
        // rent receivable below: a PDR moves an instrument's money off the
        // receivable the moment the row is registered, so §9.1's keep list and every
        // approved penalty's collection row are invisible to `receivableBalance`.
        // Reported, never netted — an uncleared instrument is collected through the
        // register, and silently deducting it from a deposit would settle a debt the
        // renter is still expected to pay.
        BigDecimal instrumentsOutstanding = ledgerQueryService.accountLedger(
                        accountResolver.resolve(AccountRole.PDC_RECEIVABLE, propertyId).getId(),
                        new LedgerQueryService.LedgerFilter(null, null, null, null, leaseId, null))
                .closingBalance();
        List<OutstandingInstrumentDTO> outstandingInstruments = register.stream()
                .filter(c -> c.getStatus().isUncleared())
                .map(SettlementService::outstanding)
                .sorted(OUTSTANDING_ORDER)
                .toList();

        BigDecimal receivableBalance = ledgerQueryService.accountLedger(receivableAccountOf(lease),
                        new LedgerQueryService.LedgerFilter(null, null, null, null, leaseId, null))
                .closingBalance();

        BigDecimal depositsHeld = depositLedger.heldByAccount(lease).values().stream()
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal penalties = penaltyAssessmentService.outstandingForLease(leaseId);

        List<DeductionLineDTO> deductions = new ArrayList<>();
        List<AdditionLineDTO> additions = new ArrayList<>();
        BigDecimal totalDeductions = BigDecimal.ZERO;
        BigDecimal totalAdditions = BigDecimal.ZERO;
        BigDecimal totalDeductionVat = BigDecimal.ZERO;
        boolean vatLease = chargesVat(lease);
        for (LeaseSettlementDeduction line : lines) {
            BigDecimal amount = money(line.getAmount());
            Account account = accountOfLine(line, propertyId);
            if (line.getType() == LineItemType.ADDITION) {
                totalAdditions = totalAdditions.add(amount);
                additions.add(new AdditionLineDTO(line.getId(), line.getAdditionCategory(),
                        line.getDescription(), amount,
                        account == null ? null : account.getId(),
                        account == null ? null : account.getName()));
            } else {
                totalDeductions = totalDeductions.add(amount);
                BigDecimal vat = deductionVat(vatLease, line.getCategory(), amount);
                totalDeductionVat = totalDeductionVat.add(vat);
                deductions.add(new DeductionLineDTO(line.getId(), line.getCategory(),
                        line.getDescription(), amount,
                        account == null ? null : account.getId(),
                        account == null ? null : account.getName(),
                        line.isAutoCalculated(),
                        deductionAttachmentService.getAttachments(line.getId()),
                        money(vat), money(amount.add(vat))));
            }
        }

        // Plan A7: what the tenant owes before any deposit, and the deposit on its own.
        // The deposit is netted only when the user chose to apply it; otherwise it is
        // refunded separately and the balance is collected in full.
        BigDecimal balanceBeforeDeposit = money(receivableBalance)
                .add(totalDeductions)
                .add(totalDeductionVat)
                .subtract(totalAdditions);
        BigDecimal applied = applyDeposit ? money(depositsHeld) : BigDecimal.ZERO;
        BigDecimal depositRefundable = money(depositsHeld).subtract(applied);
        // Client answer #15: deductions first, then the forfeit. What can be forfeited is the
        // deposit the balance leaves over (never a credit beyond the deposit, e.g. rent paid
        // ahead); it is kept only with the deposit applied, and comes off the refund.
        boolean forfeitAllowed = lease.getStatus() == LeaseStatus.TERMINATED;
        BigDecimal forfeitable = forfeitAllowed
                ? money(money(depositsHeld).subtract(balanceBeforeDeposit).max(BigDecimal.ZERO).min(money(depositsHeld)))
                : BigDecimal.ZERO;
        BigDecimal forfeited = BigDecimal.ZERO;
        if (forfeit.on() && applyDeposit) {
            forfeited = forfeit.amount() == null ? forfeitable : money(forfeit.amount()).min(forfeitable);
        }
        BigDecimal netRefund = applied.subtract(balanceBeforeDeposit).subtract(forfeited);

        return new SettlementStatementDTO(
                LocalDate.now(clock),
                money(earnedRent), money(receivedTotal), money(receivableBalance),
                money(depositsHeld), money(penalties),
                money(instrumentsOutstanding), outstandingInstruments,
                List.copyOf(deductions), List.copyOf(additions),
                money(totalDeductions), money(totalAdditions), money(netRefund),
                unrecognised, money(totalDeductionVat),
                money(totalDeductions.add(totalDeductionVat)),
                vatLease ? com.datagami.rentaxis.core.service.lease.LeaseVat.RATE : BigDecimal.ZERO,
                List.copyOf(VATABLE_RECHARGES),
                depositCarriedTo(lease),
                unearnedFeeRefunds(lease),
                applyDeposit,
                money(balanceBeforeDeposit),
                money(depositRefundable),
                money(netRefund.max(BigDecimal.ZERO).add(depositRefundable)),
                forfeitAllowed,
                forfeit.on(),
                forfeitable,
                money(forfeited),
                money(penaltyAssessmentService.proposedOverstay(lease.getId())),
                terminationFigures(lease, schedule, register, receivedTotal, receivableBalance,
                        instrumentsOutstanding, depositsHeld));
    }

    /**
     * Client feedback, 14 Dec 2026: the figures of a terminated contract the way the
     * client checks them by hand (see {@code SettlementStatementDTO.TerminationFigures}).
     * Null for a contract that was not terminated.
     *
     * <p>Review #550: each figure is taken from the ledger on its own — the contract's
     * {@code TCO}s (rent, VAT, other charges), the termination's {@code TCR} (advance,
     * fees and VAT taken back), penalties and debit notes ({@code PEN}, {@code DRN}) — and whatever else moved the
     * tenant's account (a credit note, a write-off, a receipt off the register) is the
     * {@code adjustments} line, not folded into the charges.</p>
     */
    private SettlementStatementDTO.TerminationFigures terminationFigures(
            Lease lease, List<RecognitionEntryDTO> schedule, List<Cheque> register, BigDecimal collected,
            BigDecimal receivableBalance, BigDecimal stillHeld, BigDecimal depositsHeld) {
        LocalDate t = lease.getTerminatedOn();
        if (t == null || lease.getStartDate() == null || lease.getEndDate() == null) return null;
        UUID propertyId = propertyIdOf(lease);
        UUID receivable = receivableAccountOf(lease);
        // What the rent is worth to T: the schedule the termination cut, posted or still to post.
        BigDecimal earned = money(schedule.stream()
                .filter(r -> r.rent() && (r.status() == RecognitionStatus.POSTED || r.status() == RecognitionStatus.PLANNED))
                .map(RecognitionEntryDTO::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add));

        // The accounts the contract's own postings name: where rent is deferred, and output VAT.
        Set<UUID> rentAccounts = new HashSet<>();
        if (leaseLines != null) {
            leaseLines.findByLease_IdOrderBySeqNoAsc(lease.getId()).stream()
                    .filter(l -> l.getChargeType() != null
                            && l.getChargeType().getBehaviour() == com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour.RENT
                            && l.getCreditAccount() != null)
                    .forEach(l -> rentAccounts.add(l.getCreditAccount().getId()));
        }
        addResolved(rentAccounts, AccountRole.ADVANCE_RENT, propertyId);
        Set<UUID> vatAccounts = new HashSet<>();
        addResolved(vatAccounts, AccountRole.OUTPUT_VAT, propertyId);
        addResolved(vatAccounts, AccountRole.OUTPUT_VAT_DEFERRED, propertyId);
        Set<UUID> vendorVat = new HashSet<>();
        addResolved(vendorVat, AccountRole.ACQUISITION_CLEARING, propertyId);

        List<com.datagami.rentaxis.api.dto.ledger.LedgerRowDTO> rows = ledgerQueryService.accountLedger(receivable,
                new LedgerQueryService.LedgerFilter(null, null, null, null, lease.getId(), null)).rows();
        BigDecimal contractRent = BigDecimal.ZERO, vatCharged = BigDecimal.ZERO, charges = BigDecimal.ZERO;
        BigDecimal advanceReversed = BigDecimal.ZERO, vatReversed = BigDecimal.ZERO, feesReversed = BigDecimal.ZERO;
        Map<UUID, BigDecimal> onReceivable = new java.util.LinkedHashMap<>();
        for (var row : rows) {
            BigDecimal net = nz(row.debit()).subtract(nz(row.credit()));
            if (JournalDocType.TCO.name().equals(String.valueOf(row.docType()))
                    || JournalDocType.PEN.name().equals(String.valueOf(row.docType()))
                    || JournalDocType.DRN.name().equals(String.valueOf(row.docType()))
                    || row.entryId().equals(lease.getTerminationJournalId())) {
                onReceivable.merge(row.entryId(), net, BigDecimal::add);
            }
        }
        for (JournalEntry j : journalEntryRepository.findAllById(onReceivable.keySet())) {
            BigDecimal toReceivable = onReceivable.get(j.getId());
            BigDecimal rent = BigDecimal.ZERO, vat = BigDecimal.ZERO, vendor = BigDecimal.ZERO;
            for (com.datagami.rentaxis.domain.entity.JournalLine l : j.getLines()) {
                BigDecimal crMinusDr = nz(l.getCredit()).subtract(nz(l.getDebit()));
                if (rentAccounts.contains(l.getAccountId())) rent = rent.add(crMinusDr);
                else if (vatAccounts.contains(l.getAccountId())) vat = vat.add(crMinusDr);
                else if (vendorVat.contains(l.getAccountId())) vendor = vendor.add(crMinusDr);
            }
            if (j.getId().equals(lease.getTerminationJournalId())) {
                // The TCR debits what it takes back and credits the tenant's account.
                advanceReversed = advanceReversed.add(rent.negate());
                vatReversed = vatReversed.add(vat.negate()).add(vendor.negate());
                feesReversed = feesReversed.add(toReceivable.negate().add(rent).add(vat).add(vendor));
            } else {
                // A TCO, a penalty or a debit note (or its reversal, sides swapped): rent, VAT, and
                // everything else it billed. A charge's own VAT is VAT charged, not part of the charge.
                contractRent = contractRent.add(rent);
                vatCharged = vatCharged.add(vat);
                charges = charges.add(toReceivable.subtract(rent).subtract(vat));
            }
        }

        // Only the cheques this termination handed back: a credit addendum returns its own earlier.
        String reason = com.datagami.rentaxis.core.service.lease.LeaseTerminationService.chequeReturnReason(t);
        List<Cheque> returned = register.stream()
                .filter(c -> c.getStatus() == ChequeStatus.RETURNED && c.getNotes() != null && c.getNotes().contains(reason))
                .toList();
        BigDecimal pdcsReturned = returned.stream().map(Cheque::getAmount).filter(a -> a != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal adjustments = money(receivableBalance).subtract(earned).subtract(charges).add(feesReversed)
                .subtract(vatCharged).add(vatReversed).add(money(collected)).add(money(stillHeld));
        return new SettlementStatementDTO.TerminationFigures(t,
                (int) com.datagami.rentaxis.core.service.recognition.ProrationEngine.daysInclusive(
                        lease.getStartDate(), lease.getEndDate()),
                (int) com.datagami.rentaxis.core.service.recognition.ProrationEngine.daysInclusive(
                        lease.getStartDate(), t.isAfter(lease.getEndDate()) ? lease.getEndDate() : t),
                money(contractRent), earned, money(advanceReversed), money(feesReversed),
                money(vatCharged), money(vatReversed), money(pdcsReturned), returned.size(),
                money(charges), money(collected), money(stillHeld), money(adjustments),
                money(receivableBalance), money(depositsHeld));
    }

    /**
     * A role's leaf for the property, when the role is mapped. {@code resolveOrNull},
     * never {@code resolve} in a try/catch: the proxied throw would mark this read's
     * transaction rollback-only (see {@code AccountResolver.resolveOrNull}).
     */
    private void addResolved(Set<UUID> into, AccountRole role, UUID propertyId) {
        Account a = accountResolver.resolveOrNull(role, propertyId);
        if (a != null) into.add(a.getId());
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /** Review #534 I1: the 422 code for a finalise while an overstay charge waits for approval. */
    public static final String OVERSTAY_PENDING = "settlement.overstayPending";

    /**
     * Review #534 I1: a changed overstay stays PROPOSED until another user approves it, and
     * finalising lapses every proposal (WAIVED, never charged). Finalising first would drop
     * the overstay and refund the deposit it should have come out of, so it is refused.
     */
    static void requireNoPendingOverstay(SettlementStatementDTO statement) {
        if (statement.overstayPending() == null || statement.overstayPending().signum() <= 0) return;
        String amount = money(statement.overstayPending()).toPlainString();
        throw new BusinessRuleViolationException("An overstay charge of " + amount + " is waiting for approval."
                + " Approve or waive it in the contract's penalties before finalising the settlement.",
                OVERSTAY_PENDING, Map.of("amount", amount));
    }

    /**
     * Client answer #15: a forfeit is a termination's, needs the deposit applied (deductions
     * come off it first), and keeps at most what the deductions leave of it. Asked on save and
     * again on finalise, where the ledger may have moved since.
     */
    static void requireForfeitable(LeaseSettlement settlement, SettlementStatementDTO statement) {
        if (!settlement.isForfeitDeposit()) return;
        if (!statement.forfeitAllowed()) {
            throw new BusinessRuleViolationException("Only a terminated contract's security deposit can be forfeited.",
                    "settlement.forfeitNotTerminated", Map.of());
        }
        if (!settlement.isApplyDeposit()) {
            throw new BusinessRuleViolationException("To forfeit the deposit, apply it against the balance first:"
                    + " the deductions come off the deposit, and what is left is forfeited.",
                    "settlement.forfeitNeedsApply", Map.of());
        }
        BigDecimal max = statement.depositForfeitable();
        if (max.signum() <= 0) {
            throw new BusinessRuleViolationException("Nothing is left of the deposit to forfeit after the deductions.",
                    "settlement.nothingToForfeit", Map.of());
        }
        BigDecimal asked = settlement.getForfeitAmount();
        if (asked != null && (asked.signum() <= 0 || money(asked).compareTo(max) > 0)) {
            throw new BusinessRuleViolationException("The deposit forfeited must be more than zero and at most "
                    + formatMoney(max) + ", what is left of the deposit after the deductions.",
                    "settlement.forfeitTooMuch", Map.of("max", formatMoney(max)));
        }
    }

    /**
     * Follow-up ruling R1 (F14-37): on a lease posted under the at-posting rule (a
     * cut-over), a periodic fee (a RENT_LIKE charge type: parking, cooling, service
     * charge) was taken to income for its whole window. A termination hands back only
     * rent and fees earned over the term, so the unearned days of these are offered
     * here, per day like rent, for the user to refund or not. A one-off fee refunds
     * nothing: it is earned when charged. Nothing posted is restated; the refund is a
     * settlement line dated with the STL.
     */
    List<com.datagami.rentaxis.api.dto.settlement.UnearnedFeeRefundDTO> unearnedFeeRefunds(Lease lease) {
        LocalDate end = lease.getTerminatedOn();
        if (leaseLines == null || end == null
                || lease.getFeeTiming() != com.datagami.rentaxis.domain.entity.enums.FeeTiming.AT_POSTING
                || lease.getPostingJournalId() == null) {
            return List.of();
        }
        // Review P1-1: a lease transferred out (a posted successor) carried its at-posting
        // fees into B's term, and B may not charge them again (requireNoFeeChargedTwice):
        // the renter keeps the service, so nothing is unearned to refund.
        if (leaseRepository.findByTransferredFromLeaseId(lease.getId()).stream()
                .anyMatch(s -> s.getPostingJournalId() != null && s.getStatus() != LeaseStatus.DRAFT)) {
            return List.of();
        }
        List<com.datagami.rentaxis.api.dto.settlement.UnearnedFeeRefundDTO> out = new ArrayList<>();
        List<com.datagami.rentaxis.domain.entity.LeaseLine> all = leaseLines.findByLease_IdOrderBySeqNoAsc(lease.getId());
        LocalDate chargedThrough = LeaseService.originalTermEnd(lease);
        for (com.datagami.rentaxis.domain.entity.LeaseLine line : all) {
            var type = line.getChargeType();
            if (type == null || type.getBehaviour() != com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour.FEE
                    || type.getRecognition() != com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.RENT_LIKE
                    || com.datagami.rentaxis.core.service.lease.LeasePostingService.earnedOverTerm(lease, line)
                    || line.getCreditAccount() == null) {
                continue;
            }
            // Review P2-1 (coordinator ruling): a fee that carries VAT is not offered until the
            // tax adviser rules on the credit note its refund would need.
            if (com.datagami.rentaxis.core.service.lease.LeaseVat.vatOf(line).signum() > 0) continue;
            BigDecimal net = line.getNetAmount() == null ? BigDecimal.ZERO : line.getNetAmount();
            LocalDate from = line.getPeriodStart() != null ? line.getPeriodStart() : lease.getStartDate();
            // Sim r22 S22-02: an undated line was charged for the term as it stood at posting;
            // an extension moves lease.endDate but dates its own lines, so the term ends the
            // day before the first extension window, not at today's end date.
            LocalDate to = line.getPeriodEnd() != null ? line.getPeriodEnd() : chargedThrough;
            if (net.signum() <= 0 || from == null || to == null || to.isBefore(from) || !end.isBefore(to)) continue;
            BigDecimal unearned = net.subtract(
                    com.datagami.rentaxis.core.service.recognition.ProrationEngine.earnedThrough(net, from, to, end));
            if (unearned.signum() <= 0) continue;
            LocalDate firstUnearned = end.isBefore(from) ? from : end.plusDays(1);
            out.add(new com.datagami.rentaxis.api.dto.settlement.UnearnedFeeRefundDTO(line.getId(), type.getCode(),
                    type.getNameEn(), type.getNameAr(), line.getCreditAccount().getId(), line.getCreditAccount().getName(),
                    money(net), from, to,
                    com.datagami.rentaxis.core.service.recognition.ProrationEngine.daysInclusive(from, to),
                    com.datagami.rentaxis.core.service.recognition.ProrationEngine.daysInclusive(firstUnearned, to),
                    money(unearned)));
        }
        return List.copyOf(out);
    }

    /**
     * Ruling R1: an {@code UNEARNED_FEE_REFUND} addition names the income leaf of a fee
     * the statement offers, and the refunds on that leaf come to no more than its
     * unearned part. Asked on save and again on finalise.
     */
    private void requireUnearnedFeeRefunds(Lease lease, List<SaveSettlementDTO.DeductionItemDTO> items) {
        Map<UUID, BigDecimal> asked = new java.util.HashMap<>();
        for (SaveSettlementDTO.DeductionItemDTO item : items) {
            if (item.getType() != LineItemType.ADDITION
                    || !AdditionCategory.UNEARNED_FEE_REFUND.name().equals(item.getAdditionCategory())) continue;
            if (item.getAccountId() == null) {
                throw new BusinessRuleViolationException("A refund of an unearned fee names the fee's income account.",
                        "settlement.unearnedFeeNotOffered", Map.of());
            }
            asked.merge(item.getAccountId(), item.getAmount() == null ? BigDecimal.ZERO : item.getAmount(), BigDecimal::add);
        }
        if (asked.isEmpty()) return;
        Map<UUID, BigDecimal> offered = new java.util.HashMap<>();
        for (var o : unearnedFeeRefunds(lease)) offered.merge(o.accountId(), o.amount(), BigDecimal::add);
        for (var e : asked.entrySet()) {
            BigDecimal max = offered.get(e.getKey());
            if (max == null) {
                throw new BusinessRuleViolationException("Only a periodic fee this cut-over lease took to income at"
                        + " posting can be refunded for its unearned days, and this account carries none.",
                        "settlement.unearnedFeeNotOffered", Map.of());
            }
            if (money(e.getValue()).compareTo(max) > 0) {
                throw new BusinessRuleViolationException("The unearned part of this fee is " + formatMoney(max)
                        + "; the refund cannot be more.", "settlement.unearnedFeeTooMuch",
                        Map.of("max", formatMoney(max)));
            }
        }
    }

    private static List<SaveSettlementDTO.DeductionItemDTO> asItems(List<LeaseSettlementDeduction> lines) {
        List<SaveSettlementDTO.DeductionItemDTO> out = new ArrayList<>();
        for (LeaseSettlementDeduction l : lines) {
            SaveSettlementDTO.DeductionItemDTO i = new SaveSettlementDTO.DeductionItemDTO();
            i.setType(l.getType());
            i.setAdditionCategory(l.getAdditionCategory() == null ? null : l.getAdditionCategory().name());
            i.setAccountId(l.getAccountId());
            i.setAmount(l.getAmount());
            out.add(i);
        }
        return out;
    }

    /**
     * #100-d: on a lease transferred out, where its deposit went. The posted
     * successor (via {@code transferred_from_lease_id}) carried it with a {@code JV};
     * the figure is what that journal moved off this lease. Display only: it is not
     * in {@code depositsHeld} (the ledger already shows zero there) and never in
     * {@code netRefund}. The successor's id and unit are withheld from a caller who
     * may not read that lease (another building), so the line still explains the
     * zero without naming a lease they cannot open.
     */
    private com.datagami.rentaxis.api.dto.settlement.DepositCarriedDTO depositCarriedTo(Lease lease) {
        Lease successor = leaseRepository.findByTransferredFromLeaseId(lease.getId()).stream()
                .filter(s -> s.getPostingJournalId() != null && s.getStatus() != LeaseStatus.DRAFT)
                .findFirst().orElse(null);
        if (successor == null) {
            return null;
        }
        BigDecimal carried = depositLedger.carriedToSuccessor(lease, successor.getId());
        if (carried.signum() <= 0) {
            return null;
        }
        boolean readable = leaseAccessPolicy.canRead(successor);
        return new com.datagami.rentaxis.api.dto.settlement.DepositCarriedDTO(
                readable ? successor.getId() : null,
                readable && successor.getUnit() != null ? successor.getUnit().getUnitNumber() : null,
                money(carried));
    }

    /**
     * F14-61: the VAT a deduction line carries on top of its amount — the one rule the
     * statement, the stored row and finalize all use.
     */
    static BigDecimal deductionVat(boolean vatLease, DeductionCategory category, BigDecimal amount) {
        if (!vatLease || category == null || amount == null || !VATABLE_RECHARGES.contains(category)) {
            return BigDecimal.ZERO.setScale(2);
        }
        return amount.multiply(com.datagami.rentaxis.core.service.lease.LeaseVat.RATE)
                .setScale(2, java.math.RoundingMode.HALF_UP);
    }

    // ------------------------------------------------------------------
    // the draft
    // ------------------------------------------------------------------

    /**
     * Save the lines. The statement is recomputed from them, never sent in.
     *
     * <p>A draft stays editable until it is FINALIZED, and the snapshot columns are
     * refreshed on every save so {@code GET /settlement} and the live statement
     * cannot disagree the moment somebody presses Save.</p>
     *
     * <p><b>Under the lease's own row lock — the same one finalise takes</b>
     * (review I-4). Without it the two are not serialised at all: finalise claims
     * the lease row, save claimed nothing, and a save that had read a DRAFT before
     * finalise committed wrote the whole row back afterwards — {@code status=DRAFT},
     * {@code journal_id=NULL}, {@code settlement_date=NULL}, possibly different
     * lines — with the {@code STL} posted and the refund already paid out. The
     * settlement could then be finalised a second time, releasing the same deposit
     * and re-charging the same deductions. The lock is what makes the FINALIZED
     * check below reliable rather than advisory; {@code LeaseSettlement}'s
     * {@code @Version} is the second line of defence behind it.</p>
     */
    @Transactional
    public LeaseSettlement saveDraft(UUID leaseId, SaveSettlementDTO dto, UUID userId) {
        Lease lease = lockLease(leaseId);
        leaseAccessPolicy.requireManageable(lease);
        UUID propertyId = propertyIdOf(lease);

        Optional<LeaseSettlement> existingOpt = leaseSettlementRepository.findByLeaseId(leaseId);
        LeaseSettlement settlement;
        if (existingOpt.isPresent()) {
            settlement = existingOpt.get();
            // Read under the lease's row lock, so this is the settled fact and not a
            // value a concurrent finalise is about to overtake.
            if (settlement.getStatus() == SettlementStatus.FINALIZED) {
                throw new BusinessRuleViolationException("Settlement is already finalized");
            }
        } else {
            settlement = new LeaseSettlement();
            settlement.setLeaseId(leaseId);
            settlement.setStatus(SettlementStatus.DRAFT);
            // NOT NULL columns that the statement below overwrites; set so the
            // first insert is legal whatever the statement turns out to be.
            settlement.setDepositAmount(BigDecimal.ZERO);
            settlement.setTotalDeductions(BigDecimal.ZERO);
            settlement.setTotalAdditions(BigDecimal.ZERO);
            settlement.setRefundAmount(BigDecimal.ZERO);
        }
        // The header is saved before the lines are validated, so a refused payload
        // leaves nothing behind because this method is @Transactional and rolls
        // back — not because of the ordering. Validating first would not make the
        // write safe on its own; the transaction is what does.

        settlement.setNotes(dto.getNotes());
        if (dto.getApplyDeposit() != null) {
            settlement.setApplyDeposit(dto.getApplyDeposit());
        }
        if (dto.getForfeitDeposit() != null) {
            settlement.setForfeitDeposit(dto.getForfeitDeposit());
            settlement.setForfeitAmount(dto.getForfeitDeposit() && dto.getForfeitAmount() != null
                    ? money(dto.getForfeitAmount()) : null);
        }
        LeaseSettlement saved = leaseSettlementRepository.save(settlement);

        // Every line is validated before any is written: a payload whose third row
        // names a retired account must not leave the first two saved.
        List<SaveSettlementDTO.DeductionItemDTO> items =
                dto.getDeductions() == null ? List.of() : dto.getDeductions();
        for (SaveSettlementDTO.DeductionItemDTO item : items) {
            validateLine(item, propertyId);
        }
        requireUnearnedFeeRefunds(lease, items);
        reconcileLines(saved.getId(), items);
        leaseSettlementDeductionRepository.flush();

        SettlementStatementDTO statement = buildStatement(lease, storedLines(leaseId), saved.isApplyDeposit(),
                Forfeit.of(saved));
        requireForfeitable(saved, statement);
        snapshot(saved, statement);
        return leaseSettlementRepository.save(saved);
    }

    /**
     * The whole grid arrives on every save: a row with an id is updated in place
     * (which is what preserves its attachments), one without is inserted, and a row
     * the payload omits is deleted.
     */
    private void reconcileLines(UUID settlementId, List<SaveSettlementDTO.DeductionItemDTO> items) {
        List<LeaseSettlementDeduction> existing =
                leaseSettlementDeductionRepository.findBySettlementIdOrderByCreatedAtAsc(settlementId);
        Map<UUID, LeaseSettlementDeduction> byId = existing.stream()
                .collect(Collectors.toMap(LeaseSettlementDeduction::getId, d -> d));

        Set<UUID> kept = new HashSet<>();
        for (SaveSettlementDTO.DeductionItemDTO item : items) {
            LeaseSettlementDeduction row;
            if (item.getId() != null && byId.containsKey(item.getId())) {
                row = byId.get(item.getId());
                kept.add(item.getId());
                if (row.getMoveOutCaseId() != null) {
                    requireMoveOutLineUnchanged(row, item);
                    continue;   // the case's line stays exactly as the approved case placed it
                }
            } else {
                row = new LeaseSettlementDeduction();
                row.setSettlementId(settlementId);
            }
            apply(row, item);
            leaseSettlementDeductionRepository.save(row);
        }
        for (LeaseSettlementDeduction old : existing) {
            if (!kept.contains(old.getId()) && old.getMoveOutCaseId() != null) {
                throw moveOutLineLocked();
            }
            if (!kept.contains(old.getId())) {
                deductionAttachmentService.deleteAllByDeductionId(old.getId());
                leaseSettlementDeductionRepository.delete(old);
            }
        }
    }

    private static void apply(LeaseSettlementDeduction row, SaveSettlementDTO.DeductionItemDTO item) {
        LineItemType type = item.getType() != null ? item.getType() : LineItemType.DEDUCTION;
        row.setType(type);
        row.setDescription(item.getDescription());
        row.setAmount(item.getAmount());
        row.setAutoCalculated(item.isAutoCalculated());
        row.setAccountId(item.getAccountId());
        if (type == LineItemType.ADDITION) {
            row.setAdditionCategory(additionCategoryOf(item));
            row.setCategory(null);
        } else {
            row.setCategory(item.getCategory());
            row.setAdditionCategory(null);
        }
    }

    // ------------------------------------------------------------------
    // finalise
    // ------------------------------------------------------------------

    /** Break-it round 2 (money2) F5: the 409 code for a settlement changed since the page showed it. */
    public static final String SETTLEMENT_CHANGED = "settlement.changed";

    /**
     * Break-it round 2 (money2) F5: finalise posts the figures the user reviewed, or
     * nothing. {@code LeaseSettlement} has a {@code @Version}, but it cannot carry
     * this: a clean page on a contract with no saved draft has no version to send
     * (the other tab's save is what creates the row), and the refund also moves with
     * the ledger (a cheque clearing changes the receivable) without touching the row.
     * The net refund is the figure the STL pays out and the one the page shows, so it
     * is what is compared, under the lease row lock that serialises save and finalise.
     */
    static void requireFiguresSeen(SettlementStatementDTO statement, BigDecimal expectedNetRefund) {
        requireFiguresSeen(statement, expectedNetRefund, null);
    }

    /**
     * Review #534 m2: the forfeited deposit too. "Forfeit all" floats with the ledger, so a
     * credit posted after the page was drawn moves the forfeit and leaves the net refund (0)
     * where it was; the forfeit the page showed is compared on its own.
     */
    static void requireFiguresSeen(SettlementStatementDTO statement, BigDecimal expectedNetRefund,
                                   BigDecimal expectedDepositForfeited) {
        if (expectedNetRefund != null && money(expectedNetRefund).compareTo(money(statement.netRefund())) != 0) {
            throw new com.datagami.rentaxis.api.exception.FiguresChangedException(SETTLEMENT_CHANGED,
                    "This settlement changed since you opened it: the net refund is now "
                            + money(statement.netRefund()).toPlainString() + ", not "
                            + money(expectedNetRefund).toPlainString() + ". Review it again; nothing was posted.");
        }
        if (expectedDepositForfeited != null
                && money(expectedDepositForfeited).compareTo(money(statement.depositForfeited())) != 0) {
            throw new com.datagami.rentaxis.api.exception.FiguresChangedException(SETTLEMENT_CHANGED,
                    "This settlement changed since you opened it: the forfeited deposit is now "
                            + money(statement.depositForfeited()).toPlainString() + ", not "
                            + money(expectedDepositForfeited).toPlainString() + ". Review it again; nothing was posted.");
        }
    }

    /**
     * Post the {@code STL} and close the settlement (spec §9.2).
     *
     * <p>One transaction, under the lease's own row lock. The lease goes CLOSED
     * only if nothing is outstanding on its register once this has run — see
     * {@link LeaseClosureService}. When the renter still owes, the balance stays on
     * the rent receivable until {@link #recordPayment} collects it (plan A7); when
     * §9.1's keep list left an instrument for collection, that is outstanding too;
     * either way the contract closes later, when the last of them clears.</p>
     */
    @Transactional
    public SettlementResponseDTO finalizeSettlement(UUID leaseId, FinalizeSettlementRequest request, UUID settledBy) {
        if (request == null || request.settlementDate() == null) {
            throw new BusinessRuleViolationException("A settlement needs a settlement date");
        }
        LocalDate settlementDate = request.settlementDate();

        // The lock first, for the reason posting and termination take it first: two
        // clerks pressing Finalise would otherwise both read a DRAFT and post two
        // STLs releasing the same deposit.
        Lease lease = lockLease(leaseId);
        leaseAccessPolicy.requireManageable(lease);

        // "Already finalised" is asked first, and of the row rather than the lease's
        // status, because the two guards answer different questions and the second
        // press of the button is the commonest way to meet either. Dropping CLOSED
        // from SETTLEABLE (review M-3) put the status guard in front of this one, so
        // a second finalise on a contract the first one closed started answering
        // "terminate the lease before settling it; this one is CLOSED" — true, and
        // the wrong sentence: nothing needs terminating, the settlement is done.
        LeaseSettlement existing = leaseSettlementRepository.findByLeaseId(leaseId).orElse(null);
        if (existing != null && existing.getStatus() == SettlementStatus.FINALIZED) {
            throw new BusinessRuleViolationException("Settlement is already finalized");
        }
        requireSettleable(lease);
        requireUsableDate(lease, settlementDate);
        if (existing == null) {
            // F15-03: Finalize on a fresh settlement page, with nothing saved. The
            // statement the page showed is the one with no lines of the user's own,
            // so the draft is created from exactly that: an empty grid, no notes.
            existing = new LeaseSettlement();
            existing.setLeaseId(leaseId);
            existing.setStatus(SettlementStatus.DRAFT);
            existing.setDepositAmount(BigDecimal.ZERO);
            existing.setTotalDeductions(BigDecimal.ZERO);
            existing.setTotalAdditions(BigDecimal.ZERO);
            existing.setRefundAmount(BigDecimal.ZERO);
            existing = leaseSettlementRepository.saveAndFlush(existing);
        }
        LeaseSettlement settlement = existing;

        UUID propertyId = propertyIdOf(lease);
        List<LeaseSettlementDeduction> lines = storedLines(leaseId);
        // Re-validated here and not only on save: a draft written before these
        // rules existed, or one whose account was retired since, must be refused
        // rather than posted to a leaf nobody can use.
        for (LeaseSettlementDeduction line : lines) {
            requirePostableCategory(line);
            requireUsableLineAccount(line, propertyId);
        }
        requireUnearnedFeeRefunds(lease, asItems(lines));

        SettlementStatementDTO statement = buildStatement(lease, lines, settlement.isApplyDeposit(),
                Forfeit.of(settlement));
        requireForfeitable(settlement, statement);
        requireNoPendingOverstay(statement);
        requireNoOpenMoveOutCase(leaseId);
        requireFiguresSeen(statement, request.expectedNetRefund(), request.expectedDepositForfeited());
        // F14-36: the refund is not paid here. It is owed to the renter (Cr
        // RENTER_REFUND_PAYABLE) and paid by a payment voucher that names this
        // settlement, by cheque (possibly post-dated) or transfer, so the bank moves
        // on the day it really does and the statement line can be matched to it.
        Account refundBank = null;
        boolean acknowledged = requireOutstandingAcknowledged(statement, request);

        UUID journalId = postSettlement(lease, statement, settlementDate, refundBank);
        // F14-37: the recharges' VAT is a tax point of its own with a tax invoice (TI).
        if (journalId != null && vatTaxPoints != null && statement.totalDeductionVat().signum() > 0) {
            BigDecimal taxable = statement.deductions().stream().filter(d -> d.vatAmount().signum() > 0)
                    .map(DeductionLineDTO::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
            vatTaxPoints.recordSettlementVat(lease, settlementDate, journalId, money(taxable),
                    statement.totalDeductionVat());
        }
        // Plan A7 review (H1): a balance the tenant still owes gets an open register
        // row, "Settlement balance due", REGISTERED and not received: nothing is
        // assumed paid, but aging, the bad-debt write-off and the closure rule see it
        // as they see any open row. recordPayment settles it — cash, transfer or
        // cheque, in part or in full — when the money arrives.
        BigDecimal balanceDue = statement.netRefund().signum() < 0 ? statement.netRefund().negate() : BigDecimal.ZERO;
        if (balanceDue.signum() > 0) {
            settlement.setCollectionChequeId(collectBalanceDue(lease, settlement, balanceDue, settlementDate));
        }
        snapshot(settlement, statement);
        settlement.setStatus(SettlementStatus.FINALIZED);
        settlement.setSettlementDate(settlementDate);
        settlement.setRefundBankAccountId(refundBank == null ? null : refundBank.getId());
        settlement.setJournalId(journalId);
        settlement.setSettledBy(settledBy);
        settlement.setSettledAt(LocalDateTime.now(clock));
        leaseSettlementRepository.save(settlement);
        // S16-09: proposals nobody decided before the settlement can no longer be approved.
        penaltyLapse.lapse(leaseId, settlementDate, com.datagami.rentaxis.core.service.penalty.PenaltyLapse.End.SETTLED, null);

        // CLOSED only when nothing is left to collect, which is the register's
        // question and not this method's: a balance due stays on the rent receivable
        // until a settlement payment collects it (plan A7), and §9.1's keep list may have
        // left an instrument on the register that nobody has banked yet. Closing on
        // "netRefund >= 0" alone retired contracts of the second kind — a finalised
        // settlement with a 12,750 cheque still in the drawer — which then could not
        // be banked at all, because a CLOSED lease refuses every transition.
        // LeaseClosureService owns the rule; ChequeService asks it again each time a
        // row clears.
        if (acknowledged) {
            recordAcknowledgement(lease, statement);
        }

        closure.closeIfFullyCollected(lease, "the settlement was finalised");

        return buildSettlementResponse(leaseId);
    }

    /**
     * The one {@code STL}, as an n-line entry without pairs.
     *
     * <p>Pairs name one counter-account per line (Addendum A) and a settlement has
     * no such correspondence: the deposit is not released "against" any one
     * deduction. So the lines are flat and the ledger falls back to listing the
     * entry's other accounts as each row's Particular, which is the honest answer
     * here.</p>
     *
     * @return the journal's id, or null when the statement had nothing to post —
     *         no deposit, no deductions, a flat receivable. An entry for nothing is
     *         not a document, and {@code PostingService} would refuse it anyway.
     */
    private UUID postSettlement(Lease lease, SettlementStatementDTO statement, LocalDate date,
                                Account refundBank) {
        List<PostingRequest.Line> lines = new ArrayList<>();
        PostingRequest.Dimensions dims = LeaseChequeRegistrar.dimensions(lease, null);

        depositLedger.heldByAccount(lease).forEach((accountId, held) -> {
            if (held.signum() > 0) {
                lines.add(new PostingRequest.Line(new PostingRequest.ById(accountId),
                        PostingRequest.Side.DR, held, null, "Deposit released on settlement"));
            }
        });
        for (AdditionLineDTO addition : statement.additions()) {
            if (addition.amount().signum() > 0) {
                lines.add(new PostingRequest.Line(new PostingRequest.ById(addition.accountId()),
                        PostingRequest.Side.DR, addition.amount(), null, narration(addition)));
            }
        }
        for (DeductionLineDTO deduction : statement.deductions()) {
            if (deduction.amount().signum() > 0) {
                lines.add(new PostingRequest.Line(new PostingRequest.ById(deduction.accountId()),
                        PostingRequest.Side.CR, deduction.amount(), null, narration(deduction)));
            }
        }
        // F14-37: the output VAT on the taxable recharges, declared by this STL.
        if (statement.totalDeductionVat() != null && statement.totalDeductionVat().signum() > 0) {
            lines.add(PostingRequest.cr(AccountRole.OUTPUT_VAT, statement.totalDeductionVat())
                    .withNarration(OUTPUT_VAT_NARRATION));
        }

        // Where the settlement leaves the receivable, as a signed debit-positive
        // movement. It clears to zero when the landlord pays out; when the renter
        // still owes, the shortfall stays on the receivable and the collection row
        // is raised against it.
        BigDecimal netRefund = statement.netRefund();
        BigDecimal receivableMovement = statement.receivableBalance().negate()
                .subtract(netRefund.signum() < 0 ? netRefund : BigDecimal.ZERO);
        if (receivableMovement.signum() > 0) {
            lines.add(LeaseChequeRegistrar.drReceivable(lease, receivableMovement)
                    .withNarration("Balance settled against deposit"));
        } else if (receivableMovement.signum() < 0) {
            lines.add(LeaseChequeRegistrar.crReceivable(lease, receivableMovement.negate())
                    .withNarration("Balance settled against deposit"));
        }

        // Plan A7: a deposit that is not applied is released in full to refunds
        // payable, beside (never netted with) the balance left on the receivable.
        BigDecimal refundPayable = statement.refundPayable();
        if (refundPayable.signum() > 0) {
            lines.add(PostingRequest.cr(AccountRole.RENTER_REFUND_PAYABLE, refundPayable)
                    .withNarration(REFUND_PAYABLE_NARRATION));
        }

        // Client answer #15: the deposit kept on a termination is the building's income
        // (FORFEITED_INCOME on the property's dimension), not a refund. No VAT: a residential
        // deposit is exempt, and a forfeited one is treated the same (assumed; see the PR).
        BigDecimal forfeited = statement.depositForfeited();
        if (forfeited != null && forfeited.signum() > 0) {
            lines.add(PostingRequest.cr(AccountRole.FORFEITED_INCOME, forfeited).withNarration(FORFEIT_NARRATION));
        }

        if (lines.isEmpty()) {
            return null;
        }
        JournalEntry stl = postingService.post(new PostingRequest(
                JournalDocType.STL,
                date,
                "Settlement of lease",
                dims,
                JournalSourceType.SETTLEMENT,
                lease.getId(),
                null,
                List.copyOf(lines)));
        return stl.getId();
    }

    /**
     * Plan A7: <b>Record settlement payment</b> — the tenant paid (some of) the balance a
     * finalised settlement left on the rent receivable, by cash, bank transfer or cheque.
     *
     * <p>Through the settlement-only door on {@code ChequeService}: the user-facing
     * {@code addRowToPostedLease} refuses a TERMINATED lease on purpose — nobody
     * should be able to add instalments to a contract that has ended — and this is
     * the one case where a row legitimately arrives afterwards. The row's own
     * {@code PDR} is the ordinary one, so the money moves off the receivable and onto
     * PDC receivable exactly as any other instrument's would. Cash and transfers are
     * received in the same transaction (the {@code CRT} into the account chosen, else
     * the register's default), which is {@code cashReceipt}'s shape; a cheque stays on
     * the register to be deposited and cleared like any other. Whichever clears last
     * lets {@code LeaseClosureService} close the contract.</p>
     *
     * <p>At most the receivable's balance on this lease: more would be a credit the
     * tenant never owed, and money already on the register (a kept cheque, an earlier
     * settlement cheque) is collected through its own row.</p>
     */
    @Transactional
    public com.datagami.rentaxis.api.dto.cheque.ChequeDTO recordPayment(UUID leaseId,
            com.datagami.rentaxis.api.dto.settlement.SettlementPaymentRequest request) {
        if (request == null || request.mode() == null || request.amount() == null || request.date() == null) {
            throw new BusinessRuleViolationException("A settlement payment needs a mode, an amount and a date");
        }
        Lease lease = lockLease(leaseId);
        leaseAccessPolicy.requireManageable(lease);
        LeaseSettlement settlement = leaseSettlementRepository.findByLeaseId(leaseId).orElse(null);
        if (settlement == null || settlement.getStatus() != SettlementStatus.FINALIZED) {
            throw new BusinessRuleViolationException("Finalise the settlement before recording its payment.",
                    "settlement.paymentBeforeFinalise", Map.of());
        }
        ChequeMode mode = request.mode();
        if (mode == ChequeMode.ONLINE) {
            throw new BusinessRuleViolationException("A settlement payment is cash, a bank transfer or a cheque.");
        }
        BigDecimal amount = money(request.amount());
        if (amount.signum() <= 0) {
            throw new BusinessRuleViolationException("A settlement payment needs an amount above zero.");
        }
        manualDates.requireWithinAYear(request.date(), "A settlement payment");
        manualDates.require(com.datagami.rentaxis.core.service.ledger.PostingDatePath.CASH_RECEIPT, request.date());
        requireNotBeforeSettlement(settlement, request.date());
        Cheque balanceRow = openBalanceRow(settlement);
        if (balanceRow == null) {
            throw new BusinessRuleViolationException("Nothing is outstanding on this settlement's balance.",
                    "settlement.nothingOutstanding", Map.of());
        }
        BigDecimal outstanding = money(balanceRow.getAmount());
        if (amount.compareTo(outstanding) > 0) {
            throw new BusinessRuleViolationException("The tenant owes " + formatMoney(outstanding)
                    + " on this settlement; the payment cannot be more.",
                    "settlement.paymentTooMuch", Map.of("max", formatMoney(outstanding)));
        }
        boolean cheque = mode == ChequeMode.PDC;
        if (cheque && (request.chequeNumber() == null || request.chequeNumber().isBlank())) {
            throw new BusinessRuleViolationException("A cheque payment needs the cheque number.");
        }
        LocalDate chequeDate = cheque && request.chequeDate() != null ? request.chequeDate() : request.date();
        String notes = request.notes() == null || request.notes().isBlank() ? null : request.notes().trim();
        ChequeRowInput payment = new ChequeRowInput(
                null, null, request.date(), cheque ? request.chequeNumber().trim() : null, chequeDate,
                request.bankName(), null, cheque ? null : request.accountId(),
                amount, notes == null ? "Settlement payment" : "Settlement payment: " + notes, mode);
        // Changeset 210 (9 Dec ruling): a cheque payment carries its MICR line's routing and
        // account numbers; ChequeService refuses a PDC without them before anything is written.
        if (cheque) payment = payment.withMicr(request.routingNumber(), request.accountNo());
        com.datagami.rentaxis.api.dto.cheque.ChequeDTO row = chequeService.carveSettlementBalance(
                balanceRow.getId(), settlement.getId(), amount, payment, request.date(), notes);
        if (!cheque) {
            row = chequeService.receive(row.id(), new com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest(
                    request.date(), notes, null, request.accountId(), request.notOnStatement()));
        }
        return row;
    }

    /**
     * Plan A7 review (M3): apply the deposit a settlement left refundable against the
     * balance it left owed, after finalise — the step the statement's "apply the
     * deposit" box takes before it.
     *
     * <p>{@code min(deposit still refundable, balance still open)}: the balance row is
     * reduced by it (its PDR reversed and registered again for the rest, or cancelled)
     * and a JV moves it {@code Dr refunds payable / Cr rent receivable}, so the tenant
     * owes less and is owed less by the same amount. What was applied is recorded on
     * the settlement and no longer paid by the Pay refund voucher.</p>
     */
    @Transactional
    public SettlementResponseDTO applyDepositToBalance(UUID leaseId, LocalDate date) {
        Lease lease = lockLease(leaseId);
        leaseAccessPolicy.requireManageable(lease);
        LeaseSettlement settlement = leaseSettlementRepository.findByLeaseId(leaseId).orElse(null);
        if (settlement == null || settlement.getStatus() != SettlementStatus.FINALIZED) {
            throw new BusinessRuleViolationException("Finalise the settlement before applying the deposit.",
                    "settlement.paymentBeforeFinalise", Map.of());
        }
        // Review 2 H1: the settlement row's lock, the one a Pay refund voucher's post
        // takes, before the refund still owed is read — so a refund posted meanwhile is
        // either seen here or waits, and the deposit is never both paid and applied.
        settlement = leaseSettlementRepository.findByIdForUpdate(settlement.getId()).orElseThrow();
        LocalDate on = date == null ? LocalDate.now(clock) : date;
        manualDates.require(com.datagami.rentaxis.core.service.ledger.PostingDatePath.SETTLEMENT, on);
        requireNotBeforeSettlement(settlement, on);
        Cheque balanceRow = openBalanceRow(settlement);
        BigDecimal refundable = refundOutstanding(settlement);
        if (balanceRow == null || refundable.signum() <= 0) {
            throw new BusinessRuleViolationException(balanceRow == null
                    ? "Nothing is outstanding on this settlement's balance."
                    : "No deposit is left to apply; the refund has been paid.",
                    "settlement.nothingToApply", Map.of());
        }
        BigDecimal applied = money(refundable.min(balanceRow.getAmount()));
        chequeService.carveSettlementBalance(balanceRow.getId(), settlement.getId(), applied, null, on,
                "Deposit of " + formatMoney(applied) + " AED applied against the settlement balance");
        PostingRequest.Dimensions dims = LeaseChequeRegistrar.dimensions(lease, null);
        postingService.post(new PostingRequest(JournalDocType.JV, on, "Deposit applied against the settlement balance",
                dims, JournalSourceType.SETTLEMENT, lease.getId(), null, List.of(
                        new PostingRequest.Line(new PostingRequest.ById(refundPayableLeafOf(settlement, lease)),
                                PostingRequest.Side.DR, applied, null, "Deposit applied against the balance"),
                        LeaseChequeRegistrar.crReceivable(lease, applied)
                                .withNarration("Deposit applied against the balance"))));
        settlement.setDepositAppliedAfter(money(settlement.getDepositAppliedAfter().add(applied)));
        leaseSettlementRepository.save(settlement);
        closure.closeIfFullyCollected(lease, "the deposit was applied against the balance");
        return buildSettlementResponse(leaseId);
    }

    /**
     * Review 2 M4: a settlement payment or a deposit applied afterwards is dated on or
     * after the settlement (the balance row's own PDR date is checked by
     * {@code ChequeService.carveSettlementBalance}).
     */
    private static void requireNotBeforeSettlement(LeaseSettlement settlement, LocalDate on) {
        if (on != null && settlement.getSettlementDate() != null && on.isBefore(settlement.getSettlementDate())) {
            throw new BusinessRuleViolationException("This is dated " + DMY_FORMAT.format(on)
                    + ", before the settlement (" + DMY_FORMAT.format(settlement.getSettlementDate())
                    + "). Date it on or after the settlement.",
                    "settlement.dateBeforeSettlement", Map.of("date", DMY_FORMAT.format(on),
                            "settled", DMY_FORMAT.format(settlement.getSettlementDate())));
        }
    }

    private static final java.time.format.DateTimeFormatter DMY_FORMAT =
            java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /** The settlement's balance-due row while it is still open, else null. */
    private Cheque openBalanceRow(LeaseSettlement settlement) {
        if (settlement.getCollectionChequeId() == null) return null;
        return chequeRepository.findById(settlement.getCollectionChequeId())
                .filter(c -> c.getStatus() == ChequeStatus.REGISTERED && settlement.getId().equals(c.getSettlementId()))
                .orElse(null);
    }

    /** Booked to refunds payable by the STL, less posted Pay refund vouchers and deposit applied since. */
    private BigDecimal refundOutstanding(LeaseSettlement settlement) {
        if (jdbc == null || settlement.getJournalId() == null) return BigDecimal.ZERO;
        var p = new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("s", settlement.getId())
                .addValue("t", settlement.getTenantId()).addValue("e", settlement.getJournalId())
                .addValue("n", REFUND_PAYABLE_NARRATION);
        BigDecimal paid = jdbc.queryForObject("""
                select coalesce(sum(l.amount), 0) from vouchers v join voucher_lines l on l.voucher_id = v.id
                where v.tenant_id = :t and v.settlement_id = :s and v.status = 'POSTED'""", p, BigDecimal.class);
        BigDecimal booked = jdbc.queryForObject("""
                select coalesce(sum(l.credit), 0) from journal_lines l
                where l.tenant_id = :t and l.journal_entry_id = :e and l.narration = :n""", p, BigDecimal.class);
        return money(booked.subtract(paid).subtract(settlement.getDepositAppliedAfter()).max(BigDecimal.ZERO));
    }

    /** The refund payable leaf the STL credited (read off its refund line), else the role's leaf. */
    private UUID refundPayableLeafOf(LeaseSettlement settlement, Lease lease) {
        if (jdbc != null && settlement.getJournalId() != null) {
            List<UUID> ids = jdbc.queryForList("""
                    select l.account_id from journal_lines l
                    where l.tenant_id = :t and l.journal_entry_id = :e and l.narration = :n and l.credit > 0""",
                    new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("t", settlement.getTenantId())
                            .addValue("e", settlement.getJournalId()).addValue("n", REFUND_PAYABLE_NARRATION),
                    UUID.class);
            if (!ids.isEmpty()) return ids.get(0);
        }
        return accountResolver.resolve(AccountRole.RENTER_REFUND_PAYABLE, propertyIdOf(lease)).getId();
    }

    /**
     * The tenant owes money the deposit did not cover, so the register gets an open
     * row for it (plan A7 review H1; the shape before A7, marked with its settlement).
     *
     * <p>Through the settlement-only door on {@code ChequeService}: the user-facing
     * {@code addRowToPostedLease} refuses a TERMINATED lease on purpose, and this is
     * the one case where a row legitimately arrives afterwards. The row's own
     * {@code PDR} is the ordinary one, so the balance moves off the receivable and
     * onto PDC receivable exactly as any other instrument's would. It is REGISTERED,
     * not received: {@link #recordPayment} settles it when the money arrives.</p>
     */
    private UUID collectBalanceDue(Lease lease, LeaseSettlement settlement, BigDecimal amount, LocalDate date) {
        return chequeService.addSettlementRow(lease.getId(), settlement.getId(), new ChequeRowInput(
                null, null, date, null, date, null, null, null,
                money(amount), "Settlement balance due", ChequeMode.CASH)).id();
    }

    // ------------------------------------------------------------------
    // reading the stored row
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Optional<LeaseSettlement> getSettlement(UUID leaseId) {
        return leaseSettlementRepository.findByLeaseId(leaseId);
    }

    @Transactional(readOnly = true)
    public List<LeaseSettlementDeduction> getSettlementDeductions(UUID settlementId) {
        return leaseSettlementDeductionRepository.findBySettlementIdOrderByCreatedAtAsc(settlementId);
    }

    @Transactional(readOnly = true)
    public SettlementResponseDTO buildSettlementResponse(UUID leaseId) {
        leaseAccessPolicy.requireReadable(leaseRepository.findById(leaseId).orElse(null));
        Lease lease = findLeaseWithTenantCheck(leaseId);
        LeaseSettlement settlement = leaseSettlementRepository.findByLeaseId(leaseId)
                .orElseThrow(() -> new NotFoundException("Settlement not found"));
        UUID propertyId = propertyIdOf(lease);

        SettlementResponseDTO response = new SettlementResponseDTO();
        response.setId(settlement.getId());
        response.setLeaseId(settlement.getLeaseId());
        response.setDepositAmount(settlement.getDepositAmount());
        response.setTotalDeductions(settlement.getTotalDeductions());
        response.setTotalAdditions(settlement.getTotalAdditions());
        response.setRefundAmount(settlement.getRefundAmount());
        if (settlement.getId() != null && jdbc != null) {
            var p = new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("s", settlement.getId())
                    .addValue("t", settlement.getTenantId());
            BigDecimal paid = jdbc.queryForObject("""
                    select coalesce(sum(l.amount), 0) from vouchers v join voucher_lines l on l.voucher_id = v.id
                    where v.tenant_id = :t and v.settlement_id = :s and v.status = 'POSTED'""", p, BigDecimal.class);
            response.setRefundPaid(money(paid));
            // R1 P1: owed is what the finalize booked to the refund payable. A settlement
            // finalized before F14-36 paid its refund from the bank and owes nothing.
            // R2 N2: read off the STL's own refund line, whatever the mapping says now.
            BigDecimal booked = BigDecimal.ZERO;
            if (settlement.getJournalId() != null) {
                booked = jdbc.queryForObject("""
                        select coalesce(sum(l.credit), 0) from journal_lines l
                        where l.tenant_id = :t and l.journal_entry_id = :e and l.narration = :n""",
                        p.addValue("e", settlement.getJournalId()).addValue("n", REFUND_PAYABLE_NARRATION), BigDecimal.class);
            }
            // Plan A7 review (M3): less any deposit applied against the balance since.
            response.setRefundOutstanding(settlement.getStatus() == SettlementStatus.FINALIZED
                    ? money(booked.subtract(paid).subtract(settlement.getDepositAppliedAfter()).max(BigDecimal.ZERO))
                    : BigDecimal.ZERO);
        }
        response.setNotes(settlement.getNotes());
        response.setStatus(settlement.getStatus().name());
        response.setSettledBy(settlement.getSettledBy());
        // Filled rather than left blank: the field has existed since v1 and the
        // settlement screen renders it, so an id with no name beside it is a gap
        // the reader has to go and look up.
        //
        // findDisplayNameById, not the tenant-filtered findById: a SUPER_ADMIN
        // acting inside a pivoted tenant has tenant_id = NULL, so the filtered
        // lookup can't see them and the name degraded to the bare UUID on the
        // finalized statement — a legal move-out document that gets shown to a
        // departing tenant and may be produced in a rental dispute.
        response.setSettledByName(settlement.getSettledBy() == null ? null
                : userRepository.findDisplayNameById(settlement.getSettledBy()).orElse(null));
        response.setSettledAt(settlement.getSettledAt());
        response.setCreatedAt(settlement.getCreatedAt());

        response.setSettlementDate(settlement.getSettlementDate());
        response.setEarnedRent(settlement.getEarnedRent());
        response.setReceivedTotal(settlement.getReceivedTotal());
        response.setReceivableBalance(settlement.getReceivableBalance());
        response.setDepositsHeld(settlement.getDepositsHeld());
        response.setPenaltiesOutstanding(settlement.getPenaltiesOutstanding());
        response.setBalanceDue(settlement.getBalanceDue());
        response.setStillDue(settlement.getStatus() == SettlementStatus.FINALIZED ? liveStillDue(lease) : null);
        response.setRefundBankAccountId(settlement.getRefundBankAccountId());
        response.setJournalId(settlement.getJournalId());
        response.setJournalNumber(settlement.getJournalId() == null ? null
                : journalEntryRepository.findById(settlement.getJournalId())
                        .map(JournalEntry::getEntryNumber).orElse(null));
        response.setCollectionChequeId(settlement.getCollectionChequeId());
        response.setApplyDeposit(settlement.isApplyDeposit());
        if (settlement.getStatus() == SettlementStatus.FINALIZED) {
            Cheque open = openBalanceRow(settlement);
            response.setReceivableOutstanding(open == null ? BigDecimal.ZERO : money(open.getAmount()));
        }
        response.setDepositAppliedAfter(settlement.getDepositAppliedAfter());
        response.setForfeitDeposit(settlement.isForfeitDeposit());
        response.setForfeitAmount(settlement.getForfeitAmount());
        response.setDepositForfeited(settlement.getDepositForfeited());
        response.setTerminationFigures(readFigures(settlement.getTerminationFigures()));

        // F14-61: the VAT on the recharges, by the statement's own rule. On a FINALIZED
        // row it is what the STL booked (a settlement finalized before VAT existed
        // booked none, and must not start showing some).
        boolean vatLease = chargesVat(lease);
        if (settlement.getStatus() == SettlementStatus.FINALIZED) {
            vatLease = settlement.getJournalId() != null && jdbc != null
                    && jdbc.queryForObject("""
                        select coalesce(sum(l.credit), 0) from journal_lines l
                        where l.tenant_id = :t and l.journal_entry_id = :e and l.narration = :n""",
                        new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("t", settlement.getTenantId())
                                .addValue("e", settlement.getJournalId()).addValue("n", OUTPUT_VAT_NARRATION),
                        BigDecimal.class).signum() > 0;
        }
        final boolean chargesVat = vatLease;
        BigDecimal[] vatTotal = {BigDecimal.ZERO};
        response.setDeductions(storedLines(leaseId).stream().map(d -> {
            SettlementResponseDTO.DeductionDTO dto = new SettlementResponseDTO.DeductionDTO();
            dto.setId(d.getId());
            dto.setCategory(d.getCategory() != null ? d.getCategory().name() : null);
            dto.setDescription(d.getDescription());
            dto.setAmount(d.getAmount());
            if (d.getType() != LineItemType.ADDITION) {
                BigDecimal vat = deductionVat(chargesVat, d.getCategory(), money(d.getAmount()));
                vatTotal[0] = vatTotal[0].add(vat);
                dto.setVatAmount(vat);
                dto.setGrossAmount(money(money(d.getAmount()).add(vat)));
            }
            dto.setAutoCalculated(d.isAutoCalculated());
            dto.setMoveOutCaseId(d.getMoveOutCaseId());
            dto.setType(d.getType().name());
            dto.setAdditionCategory(d.getAdditionCategory() != null ? d.getAdditionCategory().name() : null);
            Account account = accountOfLine(d, propertyId);
            dto.setAccountId(account == null ? null : account.getId());
            dto.setAccountName(account == null ? null : account.getName());
            dto.setAttachments(deductionAttachmentService.getAttachments(d.getId()));
            return dto;
        }).collect(Collectors.toList()));
        response.setTotalDeductionVat(money(vatTotal[0]));
        response.setTotalDeductionsGross(money(money(settlement.getTotalDeductions()).add(vatTotal[0])));
        return response;
    }

    // ------------------------------------------------------------------
    // move-out case charges (vacating SOP, changeset 234)
    // ------------------------------------------------------------------

    /** One charge an approved move-out case puts on the settlement. */
    public record MoveOutCharge(DeductionCategory category, BigDecimal amount, String description) { }

    /** The 422 code for a finalise while a move-out case on the contract is still undecided. */
    public static final String MOVE_OUT_PENDING = "settlement.moveOutPending";
    /** The 422 code for a save that changes or drops a line an approved move-out case placed. */
    public static final String MOVE_OUT_LINE_LOCKED = "settlement.moveOutLineLocked";
    /** The 422 code for placing or withdrawing a case's charges on a settlement already finalised. */
    public static final String MOVE_OUT_SETTLED = "settlement.moveOutSettled";

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.MoveOutCaseRepository moveOutCases;

    /**
     * Accounts approved a move-out case: its penalty and pull-out charge become deduction
     * lines on the contract's settlement, linked to the case, and post with the {@code STL}
     * when the settlement is finalised — through this class's one posting path. Replaces
     * any lines the case placed before (a re-approval after a reopen). The settlement is
     * created as a DRAFT when the contract has none yet, as finalise does: a normal vacating
     * case is approved while the contract still runs, and the lines wait for the settlement.
     * Refused once the settlement is FINALIZED.
     *
     * <p>Joins the caller's transaction; the caller holds the lease's row lock.</p>
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void placeMoveOutCharges(Lease lease, UUID caseId, List<MoveOutCharge> charges) {
        LeaseSettlement settlement = leaseSettlementRepository.findByLeaseId(lease.getId()).orElse(null);
        if (settlement != null && settlement.getStatus() == SettlementStatus.FINALIZED) {
            throw new BusinessRuleViolationException("The contract's settlement is already finalised; the move-out"
                    + " charges can no longer be added to it.", MOVE_OUT_SETTLED, Map.of());
        }
        UUID propertyId = propertyIdOf(lease);
        for (MoveOutCharge c : charges) {
            requireAllowed(c.category());
            accountResolver.resolve(DEDUCTION_ROLES.get(c.category()), propertyId);
        }
        if (settlement == null) {
            settlement = new LeaseSettlement();
            settlement.setLeaseId(lease.getId());
            settlement.setStatus(SettlementStatus.DRAFT);
            settlement.setDepositAmount(BigDecimal.ZERO);
            settlement.setTotalDeductions(BigDecimal.ZERO);
            settlement.setTotalAdditions(BigDecimal.ZERO);
            settlement.setRefundAmount(BigDecimal.ZERO);
            settlement = leaseSettlementRepository.saveAndFlush(settlement);
        }
        dropCaseLines(settlement.getId(), caseId);
        BigDecimal added = BigDecimal.ZERO;
        for (MoveOutCharge c : charges) {
            if (c.amount() == null || c.amount().signum() <= 0) continue;
            LeaseSettlementDeduction row = new LeaseSettlementDeduction();
            row.setSettlementId(settlement.getId());
            row.setType(LineItemType.DEDUCTION);
            row.setCategory(c.category());
            row.setDescription(c.description());
            row.setAmount(money(c.amount()));
            row.setAutoCalculated(true);
            row.setMoveOutCaseId(caseId);
            leaseSettlementDeductionRepository.save(row);
            added = added.add(money(c.amount()));
        }
        leaseSettlementDeductionRepository.flush();
        // The header's totals are a snapshot the statement overwrites on every save; keep
        // the deduction total honest for readers of the draft row in the meantime.
        BigDecimal total = BigDecimal.ZERO;
        for (LeaseSettlementDeduction l : leaseSettlementDeductionRepository.findBySettlementIdOrderByCreatedAtAsc(settlement.getId())) {
            if (l.getType() != LineItemType.ADDITION) total = total.add(money(l.getAmount()));
        }
        settlement.setTotalDeductions(money(total));
        leaseSettlementRepository.save(settlement);
    }

    /** A reopened move-out case takes its lines back off a settlement that is still a draft. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void removeMoveOutCharges(Lease lease, UUID caseId) {
        LeaseSettlement settlement = leaseSettlementRepository.findByLeaseId(lease.getId()).orElse(null);
        if (settlement == null) return;
        if (settlement.getStatus() == SettlementStatus.FINALIZED) {
            throw new BusinessRuleViolationException("The contract's settlement is already finalised with this case's"
                    + " charges; they can no longer be withdrawn.", MOVE_OUT_SETTLED, Map.of());
        }
        dropCaseLines(settlement.getId(), caseId);
    }

    private void dropCaseLines(UUID settlementId, UUID caseId) {
        for (LeaseSettlementDeduction l : leaseSettlementDeductionRepository.findBySettlementIdOrderByCreatedAtAsc(settlementId)) {
            if (caseId.equals(l.getMoveOutCaseId())) {
                deductionAttachmentService.deleteAllByDeductionId(l.getId());
                leaseSettlementDeductionRepository.delete(l);
            }
        }
        leaseSettlementDeductionRepository.flush();
    }

    /**
     * A move-out case still open (drafted, submitted or sent back) has a penalty nobody has
     * decided on. Finalising first would release the deposit it should come out of, so it
     * is refused, as a pending overstay is.
     */
    private void requireNoOpenMoveOutCase(UUID leaseId) {
        if (moveOutCases == null) return;
        UUID tenantId = TenantContextHolder.getTenantId();
        boolean open = !moveOutCases.findByLeaseAndStatusIn(leaseId, tenantId, java.util.EnumSet.of(
                com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus.DRAFT,
                com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus.SUBMITTED,
                com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus.REJECTED)).isEmpty();
        if (open) {
            throw new BusinessRuleViolationException("A move-out case on this contract is waiting for accounts approval."
                    + " Approve or cancel it before finalising the settlement.", MOVE_OUT_PENDING, Map.of());
        }
    }

    private static void requireMoveOutLineUnchanged(LeaseSettlementDeduction row, SaveSettlementDTO.DeductionItemDTO item) {
        LineItemType type = item.getType() != null ? item.getType() : LineItemType.DEDUCTION;
        if (type != row.getType() || item.getCategory() != row.getCategory()
                || item.getAmount() == null || money(item.getAmount()).compareTo(money(row.getAmount())) != 0) {
            throw moveOutLineLocked();
        }
    }

    private static BusinessRuleViolationException moveOutLineLocked() {
        return new BusinessRuleViolationException("This line comes from the contract's approved move-out case;"
                + " change it on the case (reopen it), not on the settlement.", MOVE_OUT_LINE_LOCKED, Map.of());
    }

    // ------------------------------------------------------------------
    // guards
    // ------------------------------------------------------------------

    private void requireSettleable(Lease lease) {
        // Finalising used to terminate the lease as a side effect. It no longer
        // does — termination is its own act, with its own effective date, its own
        // decision about every uncleared instrument and its own journals
        // (spec §9.1) — and the statement this finalises is drawn from the
        // receivable that termination leaves behind (§9.2). So the order is a
        // precondition, not a convention: without it the reachable state is a
        // FINALIZED settlement with the deposit deemed released, on a contract
        // that is still running, whose unit is still occupied, whose uncleared
        // cheques are still on the register and whose rent is still being
        // recognised every night.
        if (!SETTLEABLE.contains(lease.getStatus())) {
            throw new BusinessRuleViolationException(
                    "Terminate the lease before settling it; this one is " + lease.getStatus() + ".");
        }
    }

    /** Break-it R3 money3 N5: "today" for the settlement date, on the app clock. */
    private com.datagami.rentaxis.core.service.ledger.ManualPostingDates manualDates =
            com.datagami.rentaxis.core.service.ledger.ManualPostingDates.system();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setManualPostingDates(com.datagami.rentaxis.core.service.ledger.ManualPostingDates manualDates) {
        this.manualDates = manualDates;
    }

    /**
     * The {@code STL}'s date has to be a date the books will accept and a date the
     * tenancy had actually ended on.
     *
     * <p>The period lock is checked here rather than left to {@code PostingService}
     * so the refusal arrives before the collection row is raised and names the date
     * finance has to move.</p>
     */
    private void requireUsableDate(Lease lease, LocalDate settlementDate) {
        // Break-it R3 money3 N5: a settlement records a move-out that has happened, and
        // cannot be undone once finalised — 2099 typed for 2026 posted STL-99/1 for good.
        manualDates.require(com.datagami.rentaxis.core.service.ledger.PostingDatePath.SETTLEMENT, settlementDate);
        LocalDate terminatedOn = lease.getTerminatedOn();
        if (terminatedOn != null) {
            if (settlementDate.isBefore(terminatedOn)) {
                throw new BusinessRuleViolationException("The settlement date " + settlementDate
                        + " is before the lease was terminated (" + terminatedOn + ").");
            }
        } else if (lease.getEndDate() != null && settlementDate.isBefore(lease.getEndDate())) {
            // An EXPIRED lease has no terminatedOn — it was never cut short — so the
            // floor is the day its term actually ran out. Without this the only guard
            // on the date is the period lock, and a natural expiry could be settled
            // months before the tenant moved out.
            throw new BusinessRuleViolationException("The settlement date " + settlementDate
                    + " is before the lease ended (" + lease.getEndDate() + ").");
        }
        LocalDate locked = booksLockedThrough();
        if (locked != null && !settlementDate.isAfter(locked)) {
            throw new BusinessRuleViolationException("Cannot settle on " + settlementDate
                    + ": books are locked through " + locked + ".");
        }
    }

    /**
     * Paying a refund out while the register is still holding paper is a decision,
     * not a default.
     *
     * <p>The two figures are independent: {@code netRefund} is drawn from the
     * receivable and the deposit, and {@code instrumentsOutstanding} sits in PDC
     * receivable, which neither of them touches. So a statement can honestly offer
     * a healthy refund on a tenancy whose kept cheque or unpaid fine is still
     * outstanding — and handing the deposit back in that state is exactly what a
     * landlord would want to have chosen on purpose. The alternative, netting it
     * off silently, would settle a debt the renter is still expected to pay and
     * leave an instrument on the register with nothing behind it.</p>
     *
     * <p>Only a refund asks: a balance-due settlement is already collecting, and a
     * zero one hands over nothing.</p>
     *
     * @return whether an acknowledgement was actually needed and given — which is
     *         what gets written to the lease's trail.
     */
    private static boolean requireOutstandingAcknowledged(SettlementStatementDTO statement,
                                                          FinalizeSettlementRequest request) {
        // Review #534 m4: forfeiting the deposit hands it over for good too, so it asks as a refund does.
        boolean forfeits = statement.depositForfeited() != null && statement.depositForfeited().signum() > 0;
        if ((statement.refundPayable().signum() <= 0 && !forfeits) || statement.instrumentsOutstanding().signum() <= 0) {
            return false;
        }
        if (!request.acknowledged()) {
            throw new BusinessRuleViolationException("AED " + formatMoney(statement.instrumentsOutstanding())
                    + " is still outstanding on the cheque register;"
                    + (statement.refundPayable().signum() > 0
                        ? " acknowledge it to refund the deposit anyway"
                        : " acknowledge it to forfeit the deposit anyway"));
        }
        return true;
    }

    /**
     * The acknowledged figure, on the lease's own trail.
     *
     * <p>Changeset 85's settlement columns are all spoken for and this task adds no
     * schema, so the record of "a refund was paid out over AED X of outstanding
     * paper, by this user, on this date" goes where the rest of a lease's history
     * already lives. {@code LeaseClosureService} writes its closure the same way.</p>
     */
    private void recordAcknowledgement(Lease lease, SettlementStatementDTO statement) {
        LeaseEvent event = new LeaseEvent();
        event.setLease(lease);
        event.setTenantId(lease.getTenantId());
        event.setPreviousState(lease.getStatus());
        event.setNewState(lease.getStatus());
        event.setNotes("Settlement finalised with AED " + formatMoney(statement.instrumentsOutstanding())
                + " still outstanding on the cheque register, acknowledged;"
                + " refund of AED " + formatMoney(statement.refundPayable()) + " made payable");
        event.setCreatedAt(Instant.now());
        leaseEventRepository.save(event);
    }

    private LocalDate booksLockedThrough() {
        UUID tenantId = TenantContextHolder.getTenantId();
        return tenantId == null ? null : fiscalSettings.findById(tenantId)
                .map(TenantFiscalSettings::getBooksLockedThrough).orElse(null);
    }

    /** Category rules and the account override, for one line being saved. */
    private void validateLine(SaveSettlementDTO.DeductionItemDTO item, UUID propertyId) {
        LineItemType type = item.getType() != null ? item.getType() : LineItemType.DEDUCTION;
        if (type == LineItemType.ADDITION) {
            AdditionCategory category = additionCategoryOf(item);
            if (category == null) {
                throw new BusinessRuleViolationException("An addition needs an additionCategory");
            }
            requireAllowed(category);
            requireUsableAccount(item.getAccountId(), type);
            if (category == AdditionCategory.UNEARNED_FEE_REFUND) {
                return;   // the fee's own income leaf; requireUnearnedFeeRefunds checks it against the offer
            }
            if (item.getAccountId() == null) {
                // Resolved now so a missing mapping is a refusal on Save, not a
                // surprise at Finalise when the accountant has already committed.
                accountResolver.resolve(ADDITION_ROLES.get(category), propertyId);
            }
            return;
        }
        if (item.getCategory() == null) {
            throw new BusinessRuleViolationException("A deduction needs a category");
        }
        requireAllowed(item.getCategory());
        requireUsableAccount(item.getAccountId(), type);
        if (item.getAccountId() == null && item.getCategory() == DeductionCategory.UTILITY_ARREARS) {
            if (utilitiesLeaf(propertyId) == null) {
                throw new BusinessRuleViolationException("Utility arrears are passed through to the property's"
                        + " Utilities expense account, and this property has none. Generate its missing accounts"
                        + " (Property → Ledger accounts) or choose the account on the line.");
            }
        } else if (item.getAccountId() == null) {
            accountResolver.resolve(DEDUCTION_ROLES.get(item.getCategory()), propertyId);
        }
    }

    /** The same two rules, asked of a row that is already stored. */
    private void requirePostableCategory(LeaseSettlementDeduction line) {
        if (line.getType() == LineItemType.ADDITION) {
            if (line.getAdditionCategory() == null) {
                throw new BusinessRuleViolationException("An addition needs an additionCategory");
            }
            requireAllowed(line.getAdditionCategory());
        } else {
            if (line.getCategory() == null) {
                throw new BusinessRuleViolationException("A deduction needs a category");
            }
            requireAllowed(line.getCategory());
        }
    }

    private void requireUsableLineAccount(LeaseSettlementDeduction line, UUID propertyId) {
        requireUsableAccount(line.getAccountId(), line.getType());
        if (line.getAccountId() == null && line.getType() != LineItemType.ADDITION
                && line.getCategory() == DeductionCategory.UTILITY_ARREARS) {
            if (utilitiesLeaf(propertyId) == null) {
                throw new BusinessRuleViolationException("Utility arrears are passed through to the property's"
                        + " Utilities expense account, and this property has none. Generate its missing accounts"
                        + " (Property → Ledger accounts) or choose the account on the line.");
            }
        } else if (line.getAccountId() == null) {
            accountResolver.resolve(roleOf(line), propertyId);
        }
    }

    private static void requireAllowed(DeductionCategory category) {
        if (category == DeductionCategory.PENALTIES) {
            throw new BusinessRuleViolationException(
                    "Approved penalties are collected through their own register row;"
                            + " add a post-termination charge as EARLY_TERMINATION_FEE or OTHER");
        }
        if (category == DeductionCategory.UNPAID_RENT) {
            throw new BusinessRuleViolationException(
                    "Unpaid rent is already accounted for: what the termination handed back is in the"
                            + " receivable balance, and what was kept for collection is on the cheque register."
                            + " It cannot also be a deduction.");
        }
        if (!DEDUCTION_ROLES.containsKey(category)) {
            throw new BusinessRuleViolationException(category + " is not a settlement deduction.");
        }
    }

    private static void requireAllowed(AdditionCategory category) {
        if (category == AdditionCategory.PREPAID_RENT || category == AdditionCategory.UTILITY_OVERPAYMENT) {
            // These two really are receivable credits — rent paid ahead and a
            // utility overpayment are money the renter has handed over against the
            // contract, and the statement already subtracts the receivable.
            throw new BusinessRuleViolationException(
                    category + " is already a credit on the receivable balance, so it cannot also be an addition.");
        }
        if (!ADDITION_ROLES.containsKey(category) && category != AdditionCategory.UNEARNED_FEE_REFUND) {
            throw new BusinessRuleViolationException(category + " is not a settlement addition.");
        }
    }

    /**
     * An account override has to be one this tenant may actually post to.
     *
     * <p>A deduction credits income; an addition debits it, and an expense leaf is
     * the other honest home for "the landlord paid the renter something", so both
     * are admitted there. Everything else — a bank, the receivable, a deposit — is
     * refused: those are the accounts the settlement's <em>own</em> lines move, and
     * a deduction pointed at one would net itself out silently.</p>
     */
    private void requireUsableAccount(UUID accountId, LineItemType type) {
        if (accountId == null) {
            return;
        }
        Account account = accountRepository.findById(accountId).orElse(null);
        UUID tenantId = TenantContextHolder.getTenantId();
        if (account == null || (tenantId != null && !tenantId.equals(account.getTenantId()))) {
            throw new NotFoundException("Account not found: " + accountId);
        }
        if (account.isGroup()) {
            throw new BusinessRuleViolationException(
                    "Account " + account.getCode() + " is a group account; name one of its leaves.");
        }
        if (!account.isActive()) {
            throw new BusinessRuleViolationException("Account " + account.getCode() + " is inactive.");
        }
        Set<AccountType> allowed = type == LineItemType.ADDITION
                ? EnumSet.of(AccountType.INCOME, AccountType.EXPENSE)
                : EnumSet.of(AccountType.INCOME);
        if (!allowed.contains(account.getAccountType())) {
            throw new BusinessRuleViolationException("Account " + account.getCode() + " is "
                    + account.getAccountType() + "; a settlement "
                    + (type == LineItemType.ADDITION ? "addition needs an INCOME or EXPENSE account."
                            : "deduction needs an INCOME account."));
        }
    }


    // ------------------------------------------------------------------
    // plumbing
    // ------------------------------------------------------------------

    private List<LeaseSettlementDeduction> storedLines(UUID leaseId) {
        return leaseSettlementRepository.findByLeaseId(leaseId)
                .map(s -> leaseSettlementDeductionRepository.findBySettlementIdOrderByCreatedAtAsc(s.getId()))
                .orElseGet(List::of);
    }

    /**
     * Oldest instrument first. By the date on the paper, then by the row's position
     * on the register — two cheques written for the same day are still the third and
     * the fourth instalment, and the register's own numbering is what the clerk
     * reads them off.
     */
    private static final Comparator<OutstandingInstrumentDTO> OUTSTANDING_ORDER =
            Comparator.comparing(OutstandingInstrumentDTO::chequeDate,
                            Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparingInt(OutstandingInstrumentDTO::seqNo);

    private static OutstandingInstrumentDTO outstanding(Cheque cheque) {
        return new OutstandingInstrumentDTO(
                cheque.getId(), cheque.getSeqNo(), cheque.getMode(), cheque.getChequeNumber(),
                cheque.getChequeDate(), money(cheque.getAmount()), cheque.getStatus(),
                cheque.getPenaltyAssessmentId() != null);
    }

    /** F14-37: whether the lease charges VAT — any line with VAT on it. */
    private boolean chargesVat(Lease lease) {
        if (leaseLines == null || lease == null) return false;
        return leaseLines.findByLease_IdOrderBySeqNoAsc(lease.getId()).stream()
                .anyMatch(l -> com.datagami.rentaxis.core.service.lease.LeaseVat.vatOf(l).signum() > 0);
    }

    /**
     * F14-37: utility arrears recovered at cost are a pass-through, not income: they
     * credit the property's Utilities expense leaf (report line EXP_UTILITIES, which
     * "Generate missing accounts" creates), else a tenant-wide one.
     */
    private Account utilitiesLeaf(UUID propertyId) {
        if (jdbc == null) return null;
        List<UUID> ids = jdbc.queryForList("""
                select a.id from accounts a
                where a.tenant_id = :t and a.is_active and not a.is_group and a.report_line = 'EXP_UTILITIES'
                  and (a.property_id = :p or a.property_id is null)
                order by (a.property_id is null), a.code limit 1""",
                new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("t",
                        com.datagami.rentaxis.core.tenant.TenantContextHolder.getTenantId()).addValue("p", propertyId),
                UUID.class);
        return ids.isEmpty() ? null : accountRepository.findById(ids.get(0)).orElse(null);
    }

    /** The leaf a line posts to: its own override, else the leaf its category resolves to. */
    private Account accountOfLine(LeaseSettlementDeduction line, UUID propertyId) {
        if (line.getAccountId() != null) {
            return accountRepository.findById(line.getAccountId()).orElse(null);
        }
        if (line.getType() != LineItemType.ADDITION && line.getCategory() == DeductionCategory.UTILITY_ARREARS) {
            return utilitiesLeaf(propertyId);
        }
        AccountRole role = roleOf(line);
        // resolveOrNull, never resolve-inside-a-try: an unmapped role thrown out of
        // the resolver marks this transaction rollback-only before any catch runs.
        // A statement is allowed to render a line whose account cannot be resolved;
        // finalise is what refuses it.
        return role == null ? null : accountResolver.resolveOrNull(role, propertyId);
    }

    private static AccountRole roleOf(LeaseSettlementDeduction line) {
        return line.getType() == LineItemType.ADDITION
                ? ADDITION_ROLES.get(line.getAdditionCategory())
                : DEDUCTION_ROLES.get(line.getCategory());
    }

    private static AdditionCategory additionCategoryOf(SaveSettlementDTO.DeductionItemDTO item) {
        if (item.getAdditionCategory() == null) {
            return null;
        }
        try {
            return AdditionCategory.valueOf(item.getAdditionCategory());
        } catch (IllegalArgumentException e) {
            throw new BusinessRuleViolationException("Invalid additionCategory: " + item.getAdditionCategory());
        }
    }

    /** Copy the computed statement onto the row's snapshot columns. */
    private static void snapshot(LeaseSettlement settlement, SettlementStatementDTO statement) {
        settlement.setEarnedRent(statement.earnedRent());
        settlement.setReceivedTotal(statement.receivedTotal());
        settlement.setReceivableBalance(statement.receivableBalance());
        settlement.setDepositsHeld(statement.depositsHeld());
        settlement.setDepositAmount(statement.depositsHeld());
        settlement.setPenaltiesOutstanding(statement.penaltiesOutstanding());
        settlement.setTotalDeductions(statement.totalDeductions());
        settlement.setTotalAdditions(statement.totalAdditions());
        BigDecimal net = statement.netRefund();
        // Plan A7: the refund owed includes a deposit refunded on its own; the balance
        // due is what the tenant owes after the deposit only if it was applied.
        settlement.setRefundAmount(statement.refundPayable());
        settlement.setBalanceDue(net.signum() < 0 ? net.negate() : BigDecimal.ZERO);
        settlement.setDepositForfeited(statement.depositForfeited());
        // Review #550: frozen with the rest, so a finalised settlement keeps them.
        settlement.setTerminationFigures(writeFigures(statement.terminationFigures()));
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper FIGURES_JSON =
            new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                    .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private static String writeFigures(SettlementStatementDTO.TerminationFigures figures) {
        if (figures == null) return null;
        try {
            return FIGURES_JSON.writeValueAsString(figures);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Could not store the termination figures", e);
        }
    }

    private static SettlementStatementDTO.TerminationFigures readFigures(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return FIGURES_JSON.readValue(json, SettlementStatementDTO.TerminationFigures.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    private static String narration(DeductionLineDTO line) {
        return line.description() != null && !line.description().isBlank()
                ? line.description() : String.valueOf(line.category());
    }

    private static String narration(AdditionLineDTO line) {
        return line.description() != null && !line.description().isBlank()
                ? line.description() : String.valueOf(line.category());
    }

    /** The lease's own receivable leaf when it overrides the property's (spec §6.3). */
    /**
     * #102 / review P2-1: what the renter owes on this lease today, from the ledger —
     * the rent receivable and the PDC receivable (where the settlement's collection
     * row and any cheque still held sit), on the lease and its renter. A write-off
     * made before the move-out is already out of these balances and a receipt after
     * it already in, so neither is counted twice. Read-only.
     */
    private BigDecimal liveStillDue(Lease lease) {
        UUID renterId = lease.getRenter() == null ? null : lease.getRenter().getId();
        LedgerQueryService.LedgerFilter f = new LedgerQueryService.LedgerFilter(null, null, null, null, lease.getId(), renterId);
        BigDecimal receivable = ledgerQueryService.accountLedger(receivableAccountOf(lease), f).closingBalance();
        BigDecimal pdc = ledgerQueryService.accountLedger(
                accountResolver.resolve(AccountRole.PDC_RECEIVABLE, propertyIdOf(lease)).getId(), f).closingBalance();
        return money(receivable.add(pdc).max(BigDecimal.ZERO));
    }

    private UUID receivableAccountOf(Lease lease) {
        return lease.getReceivableAccountId() != null
                ? lease.getReceivableAccountId()
                : accountResolver.resolve(AccountRole.RENT_RECEIVABLE, propertyIdOf(lease)).getId();
    }

    private static UUID propertyIdOf(Lease lease) {
        return lease.getUnit() != null && lease.getUnit().getProperty() != null
                ? lease.getUnit().getProperty().getId() : null;
    }

    /**
     * The same figure as {@link #money}, grouped for a sentence a human reads —
     * "AED 13,250.00". The register's own refusals format money this way.
     */
    private static String formatMoney(BigDecimal value) {
        return String.format(Locale.ROOT, "%,.2f", money(value));
    }

    private static BigDecimal money(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }

    /** The lease row, claimed {@code FOR UPDATE} and tenant-checked. */
    private Lease lockLease(UUID leaseId) {
        Lease lease;
        try {
            lease = leaseRepository.findByIdForUpdate(leaseId)
                    .orElseThrow(() -> new NotFoundException("Lease not found"));
        } catch (PessimisticLockingFailureException e) {
            throw new BusinessRuleViolationException(
                    "This lease is being updated by another request. Please try again.");
        }
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) {
            throw new IllegalStateException(
                    "No tenant in context; a settlement cannot be read or written without one");
        }
        if (!tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }
        return lease;
    }

    /**
     * The lease, scoped to the caller's tenant.
     *
     * <p><b>A missing tenant is refused, not tolerated.</b> Every figure the
     * statement is built from — the deposit, the receivable, the schedule — is
     * JPQL that relies on the Hibernate tenant filter, and {@code TenantAspect}
     * only enables that filter when a tenant is set. Without one, a statement would
     * either cross tenants or fail deep inside the arithmetic with an error about a
     * deposit balance, which tells the caller nothing about what is actually
     * wrong. Refused here, once, in the caller's own terms.</p>
     */
    private Lease findLeaseWithTenantCheck(UUID leaseId) {
        UUID currentTenantId = TenantContextHolder.getTenantId();
        if (currentTenantId == null) {
            throw new IllegalStateException(
                    "No tenant in context; a settlement cannot be read or written without one");
        }
        Lease lease = leaseRepository.findById(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        if (!currentTenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }
        return lease;
    }
}
