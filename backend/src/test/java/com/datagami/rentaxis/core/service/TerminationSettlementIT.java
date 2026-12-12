package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.SaveSettlementDTO;
import com.datagami.rentaxis.api.dto.SettlementResponseDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.AgingReportDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.ledger.TrialBalanceRowDTO;
import com.datagami.rentaxis.api.dto.recognition.RecognitionEntryDTO;
import com.datagami.rentaxis.api.dto.settlement.FinalizeSettlementRequest;
import com.datagami.rentaxis.api.dto.settlement.SettlementPaymentRequest;
import com.datagami.rentaxis.api.dto.settlement.SettlementStatementDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.baddebt.BadDebtService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.JournalLine;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.DeductionCategory;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.LineItemType;
import com.datagami.rentaxis.domain.entity.enums.RecognitionStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.JournalEntryRepository;
import com.datagami.rentaxis.domain.repository.JournalLineRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Plan A7: termination and settlement, as the client's accountant asked for them.
 *
 * <ul>
 *   <li>recognition for a terminated contract can be run straight away, stops at the
 *       termination date, and is never posted twice by the month-end run;</li>
 *   <li>the deposit held is shown on its own and not netted unless the user chooses
 *       to; finalise then makes it refundable and leaves the tenant's balance on the
 *       rent receivable;</li>
 *   <li>finalise posts the charges only, and the balance is collected afterwards by a
 *       settlement payment — cash, transfer or cheque;</li>
 *   <li>a cheque pull-back charge posts to the building's rent-penalty income;</li>
 *   <li>the statement prints as a PDF at the draft stage.</li>
 * </ul>
 *
 * <p>The fixture is {@code SettlementServiceIT}'s: 51,000 of rent over 24 Sep 2026 →
 * 23 Sep 2027, a 2,000 admin fee and a 3,000 deposit; the admin, the deposit and the
 * first two rent cheques clear; recognition runs to 31 Jan 2027 and the lease is
 * terminated on 15 Feb 2027, handing the April and July cheques back. The
 * receivable it leaves is −5,239.73 (the landlord owes), and 1–15 February
 * (2,095.88) is still to be recognised.</p>
 */
@org.springframework.context.annotation.Import(com.datagami.rentaxis.testsupport.LaterBusinessDayConfig.class)
@SpringBootTest
class TerminationSettlementIT extends AbstractPostgresIT {

    @Autowired SettlementService settlement;
    @Autowired SettlementStatementPdfService statementPdf;
    @Autowired LeaseTerminationService termination;
    @Autowired RecognitionService recognition;
    @Autowired ChequeService chequeService;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired LeasePostingService posting;
    @Autowired LeaseService leaseService;
    @Autowired LedgerQueryService ledger;
    @Autowired AccountResolver resolver;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired ChequeRepository chequeRepo;
    @Autowired LeaseRepository leaseRepo;
    @Autowired JournalEntryRepository journals;
    @Autowired JournalLineRepository journalLines;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired TransactionTemplate tx;
    @Autowired com.datagami.rentaxis.core.service.cheque.ChequeQueryService chequeQuery;
    @Autowired BadDebtService badDebts;
    @Autowired com.datagami.rentaxis.core.service.voucher.VoucherService vouchers;
    @Autowired com.datagami.rentaxis.core.service.rating.RenterHistoryLoader ratingLoader;

    private LeaseTestFixtures fixtures;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2026, 9, 16);
    private static final LocalDate START = LocalDate.of(2026, 9, 24);
    private static final LocalDate END = LocalDate.of(2027, 9, 23);
    private static final LocalDate ADMIN_CHEQUE = LocalDate.of(2026, 9, 11);
    private static final LocalDate DEPOSIT_CHEQUE = LocalDate.of(2026, 9, 12);
    private static final LocalDate RENT_1 = LocalDate.of(2026, 10, 2);
    private static final LocalDate RENT_2 = LocalDate.of(2027, 1, 2);
    private static final LocalDate RECOGNISED_TO = LocalDate.of(2027, 1, 31);
    private static final LocalDate T = LocalDate.of(2027, 2, 15);
    private static final LocalDate SETTLED_ON = LocalDate.of(2027, 2, 20);

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, posting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------
    // fixture
    // ------------------------------------------------------------------

    private UUID sampleResidences() {
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, END,
                List.of(line("RENT", "51000"), line("ADMIN_FEE", "2000"), line("SECURITY_DEPOSIT", "3000")));
        chequeGeneration.saveRows(leaseId, List.of(
                row("100040", ADMIN_CHEQUE, ADMIN_CHEQUE, "2000"),
                row("100045", DEPOSIT_CHEQUE, DEPOSIT_CHEQUE, "3000"),
                row("100041", CONTRACT_DATE, RENT_1, "12750"),
                row("100042", CONTRACT_DATE, RENT_2, "12750"),
                row("100043", CONTRACT_DATE, LocalDate.of(2027, 4, 2), "12750"),
                row("100044", CONTRACT_DATE, LocalDate.of(2027, 7, 2), "12750")));
        posting.post(leaseId);
        clearOnItsOwnDate(chequeOn(leaseId, ADMIN_CHEQUE));
        clearOnItsOwnDate(chequeOn(leaseId, DEPOSIT_CHEQUE));
        clearOnItsOwnDate(chequeOn(leaseId, RENT_1));
        clearOnItsOwnDate(chequeOn(leaseId, RENT_2));
        return leaseId;
    }

    /** Recognised to 31 Jan and terminated on 15 Feb; 1–15 February is still PLANNED. */
    private UUID terminatedNotYetRecognised() {
        UUID leaseId = sampleResidences();
        recognition.runTo(RECOGNISED_TO, false);
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Tenant relocating"), null);
        return leaseId;
    }

    /** …and recognised through 15 Feb by the per-contract run. */
    private UUID terminatedAndRecognised() {
        UUID leaseId = terminatedNotYetRecognised();
        recognition.runForEndedLease(leaseId, SETTLED_ON);
        return leaseId;
    }

    private static ChequeRowInput row(String number, LocalDate postingDate, LocalDate chequeDate, String amount) {
        return new ChequeRowInput(null, null, postingDate, number, chequeDate, "Emirates NBD",
                null, null, new BigDecimal(amount), null, null).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT);
    }

    private void clearOnItsOwnDate(Cheque cheque) {
        chequeService.deposit(cheque.getId(), ChequeActionRequest.on(cheque.getChequeDate()));
        chequeService.clear(cheque.getId(), ChequeActionRequest.on(cheque.getChequeDate()));
    }

    private List<Cheque> register(UUID leaseId) {
        return tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(leaseId));
    }

    private Cheque chequeOn(UUID leaseId, LocalDate chequeDate) {
        return register(leaseId).stream().filter(c -> chequeDate.equals(c.getChequeDate()))
                .findFirst().orElseThrow(() -> new AssertionError("No cheque dated " + chequeDate));
    }

    private Cheque chequeById(UUID id) {
        return tx.execute(s -> chequeRepo.findById(id).orElseThrow());
    }

    private Lease lease(UUID leaseId) {
        return tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow());
    }

    private UUID leaf(AccountRole role) {
        return tx.execute(s -> resolver.resolve(role, fixtures.property().getId()).getId());
    }

    /** An account's closing balance on this lease alone; a credit balance reads negative. */
    private BigDecimal balanceOf(AccountRole role, UUID leaseId) {
        UUID account = leaf(role);
        return tx.execute(s -> ledger.accountLedger(account,
                new LedgerQueryService.LedgerFilter(null, null, null, null, leaseId, null)).closingBalance());
    }

    private List<JournalLine> linesOf(UUID entryId) {
        return tx.execute(s -> journalLines.findByEntry_IdOrderByLineNoAsc(entryId));
    }

    private BigDecimal debitOn(UUID entryId, UUID accountId) {
        return linesOf(entryId).stream().filter(l -> accountId.equals(l.getAccountId()) && l.getDebit() != null)
                .map(JournalLine::getDebit).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal creditOn(UUID entryId, UUID accountId) {
        return linesOf(entryId).stream().filter(l -> accountId.equals(l.getAccountId()) && l.getCredit() != null)
                .map(JournalLine::getCredit).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private void assertTrialBalanceBalances() {
        List<TrialBalanceRowDTO> rows = tx.execute(s -> ledger.trialBalance(LocalDate.of(2030, 1, 1), null));
        BigDecimal debit = rows.stream().map(TrialBalanceRowDTO::debit).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credit = rows.stream().map(TrialBalanceRowDTO::credit).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(debit).as("trial balance debits").isGreaterThan(BigDecimal.ZERO);
        assertThat(debit).as("trial balance").isEqualByComparingTo(credit);
    }

    private List<RecognitionEntryDTO> schedule(UUID leaseId) {
        return recognition.scheduleFor(leaseId);
    }

    private long cilCount() {
        Long n = tx.execute(s -> journals.findAll().stream().filter(j -> j.getDocType() == JournalDocType.CIL).count());
        return n == null ? 0 : n;
    }

    private static SaveSettlementDTO.DeductionItemDTO deduction(DeductionCategory category, String amount) {
        SaveSettlementDTO.DeductionItemDTO item = new SaveSettlementDTO.DeductionItemDTO();
        item.setType(LineItemType.DEDUCTION);
        item.setCategory(category);
        item.setDescription(category.name().toLowerCase().replace('_', ' '));
        item.setAmount(new BigDecimal(amount));
        return item;
    }

    /** Damage of 10,000 and a 500 cheque pull-back charge; the deposit choice left at its default. */
    private void draftWithCharges(UUID leaseId) {
        SaveSettlementDTO dto = new SaveSettlementDTO();
        dto.setNotes("Early exit");
        dto.setDeductions(List.of(deduction(DeductionCategory.PROPERTY_DAMAGE, "10000"),
                deduction(DeductionCategory.CHEQUE_PULLBACK, "500")));
        settlement.saveDraft(leaseId, dto, null);
    }

    private SettlementResponseDTO finalizeAt(UUID leaseId, String expectedNet) {
        return settlement.finalizeSettlement(leaseId,
                new FinalizeSettlementRequest(SETTLED_ON, null, false, new BigDecimal(expectedNet)), null);
    }

    private static SettlementPaymentRequest cash(String amount, UUID account) {
        return new SettlementPaymentRequest(ChequeMode.CASH, new BigDecimal(amount), SETTLED_ON.plusDays(2),
                account, null, null, null, "Paid at the counter");
    }

    // ------------------------------------------------------------------
    // (a) recognition for a terminated contract
    // ------------------------------------------------------------------

    @Test
    void recognitionForATerminatedContractRunsNowStopsAtTheTerminationDateAndIsNeverPostedTwice() {
        UUID leaseId = terminatedNotYetRecognised();
        assertThat(schedule(leaseId)).filteredOn(r -> r.status() == RecognitionStatus.PLANNED)
                .as("1–15 February waits for the month end").hasSize(1);
        long cilsBefore = cilCount();

        RecognitionService.EndedLeaseRun run = recognition.runForEndedLease(leaseId, SETTLED_ON);

        assertThat(run.through()).as("the termination date, not today").isEqualTo(T);
        assertThat(run.posted()).isEqualTo(1);
        assertThat(run.amount()).as("15 days at 139.726027").isEqualByComparingTo("2095.88");
        assertThat(run.errors()).isEmpty();
        assertThat(cilCount()).isEqualTo(cilsBefore + 1);
        List<RecognitionEntryDTO> after = schedule(leaseId);
        assertThat(after).noneMatch(r -> r.status() == RecognitionStatus.PLANNED);
        assertThat(after).filteredOn(r -> r.status() == RecognitionStatus.POSTED)
                .allSatisfy(r -> assertThat(r.periodEnd()).as("nothing past the termination").isBeforeOrEqualTo(T));
        assertThat(after.stream().filter(r -> r.status() == RecognitionStatus.POSTED && r.rent())
                .map(RecognitionEntryDTO::amount).reduce(BigDecimal.ZERO, BigDecimal::add))
                .as("everything the tenancy earned").isEqualByComparingTo("20260.27");
        assertThat(balanceOf(AccountRole.ADVANCE_RENT, leaseId)).as("advance rent closed off")
                .isEqualByComparingTo("0.00");

        // Idempotent with itself and with the month-end close that comes later.
        assertThat(recognition.runForEndedLease(leaseId, SETTLED_ON).posted()).isZero();
        assertThat(recognition.runTo(LocalDate.of(2027, 3, 31), false).posted())
                .as("the month-end run finds nothing left").isZero();
        assertThat(cilCount()).isEqualTo(cilsBefore + 1);
        assertTrialBalanceBalances();
    }

    @Test
    void aTerminationDatedAheadOfTodayRecognisesOnlyPeriodsThatHaveEnded() {
        UUID leaseId = terminatedNotYetRecognised();

        RecognitionService.EndedLeaseRun run = recognition.runForEndedLease(leaseId, T.minusDays(3));

        assertThat(run.through()).isEqualTo(T.minusDays(3));
        assertThat(run.posted()).isZero();
        assertThat(run.notYetEnded()).isEqualTo(1);
        assertThat(schedule(leaseId)).filteredOn(r -> r.status() == RecognitionStatus.PLANNED).hasSize(1);
    }

    @Test
    void recognitionNowIsOnlyForAContractThatHasEnded() {
        UUID leaseId = sampleResidences();

        assertThatThrownBy(() -> recognition.runForEndedLease(leaseId, SETTLED_ON))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo("recognition.leaseNotEnded"));
    }

    // ------------------------------------------------------------------
    // (b) the deposit is not netted unless chosen, (d) finalise vs payment, (e) pull-back
    // ------------------------------------------------------------------

    @Test
    void theDepositIsHeldSeparatelyAndTheBalanceGetsAnOpenRegisterRow() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);

        SettlementStatementDTO statement = settlement.statement(leaseId);
        assertThat(statement.depositApplied()).isFalse();
        assertThat(statement.depositsHeld()).isEqualByComparingTo("3000.00");
        assertThat(statement.receivableBalance()).isEqualByComparingTo("-5239.73");
        assertThat(statement.balanceBeforeDeposit()).as("−5,239.73 + 10,000 + 500").isEqualByComparingTo("5260.27");
        assertThat(statement.netRefund()).as("the deposit is not taken off").isEqualByComparingTo("-5260.27");
        assertThat(statement.depositRefundable()).isEqualByComparingTo("3000.00");
        assertThat(statement.refundPayable()).isEqualByComparingTo("3000.00");
        assertThat(statement.unrecognisedEntries()).isZero();

        SettlementResponseDTO done = finalizeAt(leaseId, "-5260.27");

        assertThat(done.isApplyDeposit()).isFalse();
        assertThat(done.getRefundAmount()).as("the deposit, refundable on its own").isEqualByComparingTo("3000.00");
        assertThat(done.getBalanceDue()).isEqualByComparingTo("5260.27");
        assertThat(done.getReceivableOutstanding()).isEqualByComparingTo("5260.27");
        Cheque balanceRow = chequeById(done.getCollectionChequeId());
        assertThat(balanceRow.getStatus()).as("open, nothing assumed paid").isEqualTo(ChequeStatus.REGISTERED);
        assertThat(balanceRow.getMode()).isEqualTo(ChequeMode.CASH);
        assertThat(balanceRow.getAmount()).isEqualByComparingTo("5260.27");
        assertThat(balanceRow.getNarration()).isEqualTo("Settlement balance due");
        assertThat(balanceRow.getSettlementId()).isEqualTo(done.getId());

        UUID stl = done.getJournalId();
        assertThat(debitOn(stl, leaf(AccountRole.SECURITY_DEPOSIT))).isEqualByComparingTo("3000.00");
        assertThat(creditOn(stl, leaf(AccountRole.RENTER_REFUND_PAYABLE))).isEqualByComparingTo("3000.00");
        assertThat(creditOn(stl, leaf(AccountRole.MAINTENANCE_CHARGES))).isEqualByComparingTo("10000.00");
        assertThat(creditOn(stl, leaf(AccountRole.RENT_PENALTY))).as("the pull-back charge is rent-penalty income")
                .isEqualByComparingTo("500.00");
        assertThat(debitOn(stl, leaf(AccountRole.RENT_RECEIVABLE))).as("the charges, on the tenant's account")
                .isEqualByComparingTo("10500.00");
        BigDecimal dr = linesOf(stl).stream().map(l -> l.getDebit() == null ? BigDecimal.ZERO : l.getDebit())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal cr = linesOf(stl).stream().map(l -> l.getCredit() == null ? BigDecimal.ZERO : l.getCredit())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(dr).as("the STL balances").isEqualByComparingTo(cr);

        assertThat(balanceOf(AccountRole.SECURITY_DEPOSIT, leaseId)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.RENTER_REFUND_PAYABLE, leaseId)).isEqualByComparingTo("-3000.00");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, leaseId)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).as("the balance row's PDR")
                .isEqualByComparingTo("5260.27");
        assertThat(lease(leaseId).getStatus()).isEqualTo(LeaseStatus.TERMINATED);
        assertTrialBalanceBalances();
    }

    @Test
    void theUserMayStillChooseToApplyTheDepositAndTheChoiceIsKeptUntilChanged() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);
        SaveSettlementDTO apply = new SaveSettlementDTO();
        apply.setDeductions(List.of(deduction(DeductionCategory.PROPERTY_DAMAGE, "10000"),
                deduction(DeductionCategory.CHEQUE_PULLBACK, "500")));
        apply.setApplyDeposit(true);
        settlement.saveDraft(leaseId, apply, null);
        // A later save that does not mention the choice keeps it.
        SaveSettlementDTO notesOnly = new SaveSettlementDTO();
        notesOnly.setNotes("Agreed with the tenant");
        notesOnly.setDeductions(apply.getDeductions());
        settlement.saveDraft(leaseId, notesOnly, null);

        SettlementStatementDTO statement = settlement.statement(leaseId);
        assertThat(statement.depositApplied()).isTrue();
        assertThat(statement.netRefund()).as("3,000 − 5,260.27").isEqualByComparingTo("-2260.27");
        assertThat(statement.depositRefundable()).isEqualByComparingTo("0.00");
        assertThat(statement.refundPayable()).isEqualByComparingTo("0.00");

        SettlementResponseDTO done = finalizeAt(leaseId, "-2260.27");
        assertThat(done.getRefundAmount()).isEqualByComparingTo("0.00");
        assertThat(done.getBalanceDue()).isEqualByComparingTo("2260.27");
        assertThat(creditOn(done.getJournalId(), leaf(AccountRole.RENTER_REFUND_PAYABLE))).isEqualByComparingTo("0.00");
        assertThat(chequeById(done.getCollectionChequeId()).getAmount()).isEqualByComparingTo("2260.27");
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("2260.27");
        assertTrialBalanceBalances();
    }

    @Test
    void theBalanceIsSettledByPaymentsInPartByChequeThenInCashAndTheContractThenCloses() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);
        UUID bank = leaf(AccountRole.BANK);

        assertThatThrownBy(() -> settlement.recordPayment(leaseId, cash("100", bank)))
                .as("nothing to collect before finalise")
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo("settlement.paymentBeforeFinalise"));

        UUID balanceRowId = finalizeAt(leaseId, "-5260.27").getCollectionChequeId();

        assertThatThrownBy(() -> settlement.recordPayment(leaseId, cash("5260.28", bank)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo("settlement.paymentTooMuch"));
        assertThatThrownBy(() -> settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.PDC,
                new BigDecimal("100"), SETTLED_ON, null, null, null, null, null)))
                .as("a cheque needs its number").isInstanceOf(BusinessRuleViolationException.class);
        // Changeset 210 (9 Dec ruling): a cheque payment without its MICR pair is refused, nothing written.
        assertThatThrownBy(() -> settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.PDC,
                new BigDecimal("100"), SETTLED_ON.plusDays(1), null, "200911", SETTLED_ON.plusDays(10), "Mashreq", null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("routing number is required").hasMessageContaining("account number is required");

        // Part by cheque: carved off the balance row, it waits on the register to be banked.
        ChequeDTO cheque = settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.PDC,
                new BigDecimal("2000"), SETTLED_ON.plusDays(1), null, "200901", SETTLED_ON.plusDays(10),
                "Mashreq", "Handed in at the office").withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT));
        assertThat(cheque.status()).isEqualTo(ChequeStatus.REGISTERED);
        assertThat(chequeById(cheque.id()).getSettlementId()).isNotNull();
        assertThat(chequeById(cheque.id()).getNarration()).isEqualTo("Settlement payment: Handed in at the office");
        assertThat(chequeById(balanceRowId).getAmount()).as("the rest stays open").isEqualByComparingTo("3260.27");
        assertThat(chequeById(balanceRowId).getStatus()).isEqualTo(ChequeStatus.REGISTERED);
        assertThat(tx.execute(s -> settlement.buildSettlementResponse(leaseId)).getReceivableOutstanding())
                .isEqualByComparingTo("3260.27");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, leaseId)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("5260.27");

        // The rest by transfer, received at once into the bank: the balance row is replaced.
        ChequeDTO transfer = settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.TRANSFER,
                new BigDecimal("3260.27"), SETTLED_ON.plusDays(2), bank, null, null, null, null));
        assertThat(transfer.status()).isEqualTo(ChequeStatus.CLEARED);
        assertThat(chequeById(transfer.id()).getMode()).isEqualTo(ChequeMode.TRANSFER);
        assertThat(chequeById(balanceRowId).getStatus()).isEqualTo(ChequeStatus.REPLACED);
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).as("the cheque").isEqualByComparingTo("2000.00");
        assertThat(lease(leaseId).getStatus()).as("the cheque is still to clear").isEqualTo(LeaseStatus.TERMINATED);
        assertThatThrownBy(() -> settlement.recordPayment(leaseId, cash("1", bank)))
                .as("a second press finds nothing open")
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo("settlement.nothingOutstanding"));

        clearOnItsOwnDate(chequeById(cheque.id()));
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("0.00");
        assertThat(lease(leaseId).getStatus()).as("collected in full, deposit released").isEqualTo(LeaseStatus.CLOSED);
        assertThat(tx.execute(s -> settlement.buildSettlementResponse(leaseId)).getStillDue()).isEqualByComparingTo("0.00");
        assertTrialBalanceBalances();
    }

    @Test
    void anUnpaidBalanceShowsInAgingIsOfferedForWriteOffAndTheWriteOffClosesTheContract() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);
        UUID balanceRowId = finalizeAt(leaseId, "-5260.27").getCollectionChequeId();
        // Review 2 M2: not bad debt while the same settlement still owes the 3,000 refund.
        assertThatThrownBy(() -> badDebts.propose(new BadDebtService.ProposeRequest(leaseId, List.of(balanceRowId),
                SETTLED_ON.plusDays(60), "Tenant left the country")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Apply the deposit against the balance first")
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo("badDebt.depositRefundOwed"));
        settlement.applyDepositToBalance(leaseId, SETTLED_ON.plusDays(1));
        // Part paid next: the open remainder is what aging and the write-off see.
        settlement.recordPayment(leaseId, cash("1260.27", leaf(AccountRole.BANK)));

        AgingReportDTO aging = chequeQuery.aging(fixtures.property().getId(), SETTLED_ON.plusDays(60));
        assertThat(aging.buckets().stream().flatMap(b -> b.rows().stream()))
                .filteredOn(r -> balanceRowId.equals(r.chequeId())).singleElement()
                .satisfies(r -> assertThat(r.amount()).isEqualByComparingTo("1000.00"));

        List<BadDebtService.Item> offered = badDebts.candidates(leaseId, SETTLED_ON.plusDays(60));
        assertThat(offered).extracting(BadDebtService.Item::chequeId).contains(balanceRowId);
        var proposal = badDebts.propose(new BadDebtService.ProposeRequest(leaseId, List.of(balanceRowId),
                SETTLED_ON.plusDays(60), "Tenant left the country"));
        badDebts.approve(proposal.id(), null);

        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("0.00");
        assertThat(lease(leaseId).getStatus()).isEqualTo(LeaseStatus.CLOSED);
        assertTrialBalanceBalances();
    }

    @Test
    void theDepositMayBeAppliedAgainstTheBalanceAfterFinaliseAndIsThenNotRefunded() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);
        SettlementResponseDTO done = finalizeAt(leaseId, "-5260.27");

        SettlementResponseDTO after = settlement.applyDepositToBalance(leaseId, SETTLED_ON.plusDays(1));

        assertThat(after.getDepositAppliedAfter()).isEqualByComparingTo("3000.00");
        assertThat(after.getRefundOutstanding()).as("nothing left to pay out").isEqualByComparingTo("0.00");
        assertThat(after.getReceivableOutstanding()).isEqualByComparingTo("2260.27");
        assertThat(vouchers.refundOutstanding(done.getId(), null)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.RENTER_REFUND_PAYABLE, leaseId)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, leaseId)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("2260.27");
        assertThatThrownBy(() -> settlement.applyDepositToBalance(leaseId, SETTLED_ON.plusDays(1)))
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo("settlement.nothingToApply"));
        assertTrialBalanceBalances();
    }

    @Test
    void aDepositThatCoversTheBalanceCancelsTheRowAndClosesTheContract() {
        UUID leaseId = terminatedAndRecognised();
        SaveSettlementDTO dto = new SaveSettlementDTO();
        dto.setDeductions(List.of(deduction(DeductionCategory.PROPERTY_DAMAGE, "7000")));
        settlement.saveDraft(leaseId, dto, null);
        UUID balanceRowId = finalizeAt(leaseId, "-1760.27").getCollectionChequeId();

        SettlementResponseDTO after = settlement.applyDepositToBalance(leaseId, SETTLED_ON.plusDays(1));

        assertThat(after.getDepositAppliedAfter()).isEqualByComparingTo("1760.27");
        assertThat(after.getRefundOutstanding()).isEqualByComparingTo("1239.73");
        assertThat(chequeById(balanceRowId).getStatus()).isEqualTo(ChequeStatus.CANCELLED);
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.RENTER_REFUND_PAYABLE, leaseId)).isEqualByComparingTo("-1239.73");
        assertThat(lease(leaseId).getStatus()).isEqualTo(LeaseStatus.CLOSED);
        assertTrialBalanceBalances();
    }

    @Test
    void aBouncedSettlementChequeIsNotScoredByTheRenterRating() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);
        finalizeAt(leaseId, "-5260.27");
        ChequeDTO cheque = settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.PDC,
                new BigDecimal("5260.27"), SETTLED_ON.plusDays(1), null, "200902", SETTLED_ON.plusDays(5),
                "Mashreq", null).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT));
        chequeService.deposit(cheque.id(), ChequeActionRequest.on(SETTLED_ON.plusDays(5)));
        chequeService.bounce(cheque.id(), ChequeActionRequest.on(SETTLED_ON.plusDays(6)));

        UUID renter = fixtures.renter().getId();
        var history = ratingLoader.load(fixtures.tenantId(), List.of(renter), LocalDate.of(2026, 1, 1)).get(renter);
        List<UUID> scored = history == null ? List.of()
                : history.cheques().stream().map(com.datagami.rentaxis.core.service.rating.RenterHistory.ChequeRow::id).toList();
        assertThat(scored).as("the instalments are scored").isNotEmpty();
        assertThat(scored).as("no settlement row is").doesNotContain(cheque.id())
                .noneMatch(id -> chequeById(id).getSettlementId() != null);
    }

    /** Review 2 H1 + LOW 6: a refund paid out (knowingly, while owed) is not also applied. */
    @Test
    void aRefundPaidWhileTheBalanceIsOwedNeedsTheAcknowledgementAndIsThenNotAppliedAgain() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);
        SettlementResponseDTO done = finalizeAt(leaseId, "-5260.27");
        UUID draft = vouchers.createDraft(new com.datagami.rentaxis.core.service.voucher.VoucherService.VoucherInput(
                com.datagami.rentaxis.domain.entity.enums.VoucherType.BPV, SETTLED_ON, null, null, "Refund", null, null,
                leaf(AccountRole.BANK), null, null,
                List.of(new com.datagami.rentaxis.core.service.voucher.VoucherService.VoucherLineInput(
                        leaf(AccountRole.RENTER_REFUND_PAYABLE), "Refund", new BigDecimal("3000.00"), BigDecimal.ZERO,
                        null, null)),
                null, null, com.datagami.rentaxis.domain.entity.enums.VoucherPaymentMethod.TRANSFER, "TRF-A7",
                done.getId())).getId();

        assertThatThrownBy(() -> vouchers.post(draft, List.of(), null,
                com.datagami.rentaxis.core.service.voucher.VoucherService.PostOptions.NONE))
                .as("the tenant still owes 5,260.27")
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo("voucher.refundWhileOwed"));
        assertThat(vouchers.post(draft, List.of(), null,
                com.datagami.rentaxis.core.service.voucher.VoucherService.PostOptions.of(null, null, true)).getStatus())
                .isEqualTo(com.datagami.rentaxis.domain.entity.enums.VoucherStatus.POSTED);

        assertThatThrownBy(() -> settlement.applyDepositToBalance(leaseId, SETTLED_ON.plusDays(1)))
                .as("the deposit was paid out; there is none left to apply")
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo("settlement.nothingToApply"));
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("5260.27");
        assertTrialBalanceBalances();
    }

    /** Review 2 M4: nothing is collected against the settlement before its date. */
    @Test
    void aPaymentOrADepositAppliedIsNeverDatedBeforeTheSettlement() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);
        finalizeAt(leaseId, "-5260.27");
        assertThatThrownBy(() -> settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.CASH,
                new BigDecimal("100"), SETTLED_ON.minusDays(1), leaf(AccountRole.BANK), null, null, null, null)))
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo("settlement.dateBeforeSettlement"));
        assertThatThrownBy(() -> settlement.applyDepositToBalance(leaseId, SETTLED_ON.minusDays(1)))
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo("settlement.dateBeforeSettlement"));
        assertThat(tx.execute(s -> settlement.buildSettlementResponse(leaseId)).getReceivableOutstanding())
                .isEqualByComparingTo("5260.27");
    }

    /** Review 2 M3 (A): a part-payment cheque that bounces goes back onto the open balance row. */
    @Test
    void aBouncedPartPaymentChequeGoesBackOntoTheOpenBalance() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);
        UUID balanceRowId = finalizeAt(leaseId, "-5260.27").getCollectionChequeId();
        ChequeDTO cheque = settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.PDC,
                new BigDecimal("2000"), SETTLED_ON.plusDays(1), null, "200903", SETTLED_ON.plusDays(10),
                "Mashreq", null).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT));
        chequeService.deposit(cheque.id(), ChequeActionRequest.on(SETTLED_ON.plusDays(10)));
        chequeService.bounce(cheque.id(), ChequeActionRequest.on(SETTLED_ON.plusDays(11)));

        Cheque balance = chequeById(balanceRowId);
        assertThat(balance.getStatus()).isEqualTo(ChequeStatus.REGISTERED);
        assertThat(balance.getAmount()).as("3,260.27 + the bounced 2,000").isEqualByComparingTo("5260.27");
        Cheque bounced = chequeById(cheque.id());
        assertThat(bounced.getStatus()).isEqualTo(ChequeStatus.REPLACED);
        assertThat(bounced.getReplacedBy().getId()).isEqualTo(balanceRowId);
        SettlementResponseDTO now = tx.execute(s -> settlement.buildSettlementResponse(leaseId));
        assertThat(now.getCollectionChequeId()).isEqualTo(balanceRowId);
        assertThat(now.getReceivableOutstanding()).isEqualByComparingTo("5260.27");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, leaseId)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("5260.27");
        // and the deposit still nets against all of it
        assertThat(settlement.applyDepositToBalance(leaseId, SETTLED_ON.plusDays(12)).getReceivableOutstanding())
                .isEqualByComparingTo("2260.27");
        assertTrialBalanceBalances();
    }

    /** Review 2 M3 (B): a cheque that paid the balance in full bounces: a new balance row is raised. */
    @Test
    void aBouncedFullPaymentChequeRaisesTheBalanceAgain() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);
        UUID balanceRowId = finalizeAt(leaseId, "-5260.27").getCollectionChequeId();
        ChequeDTO cheque = settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.PDC,
                new BigDecimal("5260.27"), SETTLED_ON.plusDays(1), null, "200904", SETTLED_ON.plusDays(5),
                "Mashreq", null).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT));
        assertThat(chequeById(balanceRowId).getStatus()).isEqualTo(ChequeStatus.REPLACED);
        chequeService.deposit(cheque.id(), ChequeActionRequest.on(SETTLED_ON.plusDays(5)));
        chequeService.bounce(cheque.id(), ChequeActionRequest.on(SETTLED_ON.plusDays(6)));

        SettlementResponseDTO now = tx.execute(s -> settlement.buildSettlementResponse(leaseId));
        UUID raised = now.getCollectionChequeId();
        assertThat(raised).isNotEqualTo(balanceRowId);
        assertThat(chequeById(raised).getStatus()).isEqualTo(ChequeStatus.REGISTERED);
        assertThat(chequeById(raised).getSettlementId()).isEqualTo(now.getId());
        assertThat(chequeById(raised).getAmount()).isEqualByComparingTo("5260.27");
        assertThat(now.getReceivableOutstanding()).isEqualByComparingTo("5260.27");
        assertThat(chequeById(cheque.id()).getStatus()).isEqualTo(ChequeStatus.REPLACED);
        assertThat(chequeById(cheque.id()).getReplacedBy().getId()).isEqualTo(raised);
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("5260.27");

        settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.TRANSFER,
                new BigDecimal("5260.27"), SETTLED_ON.plusDays(7), leaf(AccountRole.BANK), null, null, null, null));
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("0.00");
        assertThat(lease(leaseId).getStatus()).isEqualTo(LeaseStatus.CLOSED);
        assertTrialBalanceBalances();
    }

    /** Review 2 LOW 5: a reversed write-off of the balance row gives the settlement its balance back. */
    @Test
    void aReversedWriteOffOfTheBalanceRowIsTheSettlementsBalanceAgain() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);
        UUID balanceRowId = finalizeAt(leaseId, "-5260.27").getCollectionChequeId();
        settlement.applyDepositToBalance(leaseId, SETTLED_ON.plusDays(1));
        // A cheque still to bank keeps the contract open through the write-off.
        settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.PDC, new BigDecimal("1000"),
                SETTLED_ON.plusDays(2), null, "200905", SETTLED_ON.plusDays(90), "Mashreq", null)
                .withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT));
        var proposal = badDebts.propose(new BadDebtService.ProposeRequest(leaseId, List.of(balanceRowId),
                SETTLED_ON.plusDays(60), "Tenant left the country"));
        var written = badDebts.approve(proposal.id(), null);
        assertThat(lease(leaseId).getStatus()).isEqualTo(LeaseStatus.TERMINATED);

        badDebts.reverse(written.id(), SETTLED_ON.plusDays(60), "Tenant came back");

        SettlementResponseDTO now = tx.execute(s -> settlement.buildSettlementResponse(leaseId));
        UUID restored = now.getCollectionChequeId();
        assertThat(restored).isNotEqualTo(balanceRowId);
        assertThat(chequeById(restored).getSettlementId()).isEqualTo(now.getId());
        assertThat(chequeById(restored).getStatus()).isEqualTo(ChequeStatus.REGISTERED);
        assertThat(now.getReceivableOutstanding()).isEqualByComparingTo("1260.27");
        assertTrialBalanceBalances();
    }

    // ------------------------------------------------------------------
    // (c) the statement PDF
    // ------------------------------------------------------------------

    @Test
    void theStatementPrintsAtTheDraftStageAndAgainOnceFinalised() {
        UUID leaseId = terminatedAndRecognised();
        draftWithCharges(leaseId);

        String draft = statementHtml(leaseId);
        assertThat(draft).contains("SETTLEMENT STATEMENT")
                .contains("DRAFT")
                .contains("Credit / paid in advance to 15/02/2027").contains("-5,239.73")
                .contains("Property damage").contains("10,000.00")
                .contains("Cheque pull-back charge").contains("500.00")
                .contains("Amount payable by the tenant (before deposit)").contains("5,260.27")
                .contains("Security deposit held").contains("3,000.00")
                .contains("held separately and is not netted")
                .contains("Termination date");
        RentReceiptService.Receipt pdf = statementPdf.pdf(leaseId);
        assertThat(new String(pdf.pdf(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(pdf.fileName()).startsWith("settlement-statement-").endsWith(".pdf");

        finalizeAt(leaseId, "-5260.27");
        String finalised = statementHtml(leaseId);
        assertThat(finalised).contains("FINALISED").doesNotContain("DRAFT")
                .contains("-5,239.73").contains("5,260.27").contains("3,000.00")
                .contains("Cheque pull-back charge");
    }

    /** The statement's HTML, read in one transaction as the PDF endpoint does. */
    private String statementHtml(UUID leaseId) {
        return tx.execute(s -> {
            Lease lease = leaseRepo.findByIdScopedToTenant(leaseId).orElseThrow();
            return statementPdf.html(lease, null, "", statementPdf.figures(lease));
        });
    }

    // ------------------------------------------------------------------
    // Client answer #15 (11 Dec 2026): forfeit the security deposit on a termination
    // ------------------------------------------------------------------

    @Autowired com.datagami.rentaxis.core.service.noc.NocEligibilityService nocEligibility;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired com.datagami.rentaxis.core.service.penalty.PenaltyAssessmentService penalties;

    /**
     * An early-termination fee of 6,000 against the 5,239.73 the landlord owes leaves the
     * tenant owing 760.27; the 3,000 deposit pays that first, and the 2,239.73 left is
     * forfeited (the default: all of it) instead of refunded.
     */
    private void draftForfeit(UUID leaseId, Boolean apply, String amount) {
        SaveSettlementDTO dto = new SaveSettlementDTO();
        dto.setDeductions(List.of(deduction(DeductionCategory.EARLY_TERMINATION_FEE, "6000")));
        dto.setApplyDeposit(apply);
        dto.setForfeitDeposit(true);
        dto.setForfeitAmount(amount == null ? null : new BigDecimal(amount));
        settlement.saveDraft(leaseId, dto, null);
    }

    @Test
    void aForfeitedDepositIsWhatTheDeductionsLeaveAndIsCreditedToForfeitedIncome() {
        UUID leaseId = terminatedAndRecognised();
        draftForfeit(leaseId, true, null);

        SettlementStatementDTO statement = settlement.statement(leaseId);
        assertThat(statement.forfeitAllowed()).isTrue();
        assertThat(statement.forfeitDeposit()).isTrue();
        assertThat(statement.balanceBeforeDeposit()).as("−5,239.73 + 6,000").isEqualByComparingTo("760.27");
        assertThat(statement.depositForfeitable()).as("3,000 − 760.27").isEqualByComparingTo("2239.73");
        assertThat(statement.depositForfeited()).isEqualByComparingTo("2239.73");
        assertThat(statement.netRefund()).isEqualByComparingTo("0.00");
        assertThat(statement.refundPayable()).isEqualByComparingTo("0.00");

        SettlementResponseDTO done = finalizeAt(leaseId, "0.00");

        assertThat(done.getDepositForfeited()).isEqualByComparingTo("2239.73");
        assertThat(done.getRefundAmount()).isEqualByComparingTo("0.00");
        assertThat(done.getBalanceDue()).isEqualByComparingTo("0.00");
        UUID stl = done.getJournalId();
        assertThat(debitOn(stl, leaf(AccountRole.SECURITY_DEPOSIT))).isEqualByComparingTo("3000.00");
        assertThat(creditOn(stl, leaf(AccountRole.FORFEITED_INCOME))).isEqualByComparingTo("2239.73");
        assertThat(creditOn(stl, leaf(AccountRole.RENT_PENALTY))).isEqualByComparingTo("6000.00");
        assertThat(creditOn(stl, leaf(AccountRole.RENTER_REFUND_PAYABLE))).isEqualByComparingTo("0.00");
        assertThat(creditOn(stl, leaf(AccountRole.OUTPUT_VAT))).as("a forfeited deposit carries no VAT")
                .isEqualByComparingTo("0.00");
        assertThat(linesOf(stl)).filteredOn(l -> SettlementService.FORFEIT_NARRATION.equals(l.getNarration()))
                .as("one forfeited-income line, on the contract's property").hasSize(1)
                .allSatisfy(l -> assertThat(l.getPropertyId()).isEqualTo(fixtures.property().getId()));
        assertThat(balanceOf(AccountRole.SECURITY_DEPOSIT, leaseId)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.RENTER_REFUND_PAYABLE, leaseId)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.FORFEITED_INCOME, leaseId)).isEqualByComparingTo("-2239.73");
        assertTrialBalanceBalances();

        String pdf = statementHtml(leaseId);
        assertThat(pdf).contains("FINALISED").contains("Security deposit forfeited").contains("2,239.73")
                .contains("2,239.73 of the deposit is forfeited on termination and is not refunded");
    }

    @Test
    void aPartialForfeitRefundsTheRest() {
        UUID leaseId = terminatedAndRecognised();
        draftForfeit(leaseId, true, "1000");
        assertThat(statementHtml(leaseId)).contains("DRAFT").contains("Security deposit forfeited").contains("1,000.00");

        SettlementResponseDTO done = finalizeAt(leaseId, "1239.73");

        assertThat(done.getDepositForfeited()).isEqualByComparingTo("1000.00");
        assertThat(done.getRefundAmount()).isEqualByComparingTo("1239.73");
        assertThat(creditOn(done.getJournalId(), leaf(AccountRole.FORFEITED_INCOME))).isEqualByComparingTo("1000.00");
        assertThat(creditOn(done.getJournalId(), leaf(AccountRole.RENTER_REFUND_PAYABLE))).isEqualByComparingTo("1239.73");
        assertTrialBalanceBalances();
        // Review #534 m7: a partial forfeit says the rest is refunded, never "not refunded".
        assertThat(statementHtml(leaseId))
                .contains("1,000.00 of the deposit is forfeited on termination; the rest, 1,239.73, is refunded")
                .doesNotContain("not refunded");
    }

    /**
     * Review #534 m2: "forfeit all" floats with the ledger, so a change after the page was drawn
     * moves the forfeit while the net refund stays 0. The forfeit the page showed is compared too.
     */
    @Test
    void aForfeitThatMovedSinceThePageIsRefused() {
        UUID leaseId = terminatedAndRecognised();
        draftForfeit(leaseId, true, null);
        assertThat(settlement.statement(leaseId).depositForfeited()).isEqualByComparingTo("2239.73");
        // Another hand lowers the fee by 500: 500 more of the deposit is left, and forfeited.
        jdbc.update("update lease_settlement_deductions set amount = 5500 where settlement_id ="
                + " (select id from lease_settlements where lease_id = ?)", leaseId);

        assertThatThrownBy(() -> settlement.finalizeSettlement(leaseId,
                new FinalizeSettlementRequest(SETTLED_ON, null, false, new BigDecimal("0.00"), new BigDecimal("2239.73")), null))
                .isInstanceOf(com.datagami.rentaxis.api.exception.FiguresChangedException.class)
                .hasMessageContaining("forfeited deposit is now 2739.73");

        SettlementResponseDTO done = settlement.finalizeSettlement(leaseId,
                new FinalizeSettlementRequest(SETTLED_ON, null, false, new BigDecimal("0.00"), new BigDecimal("2739.73")), null);
        assertThat(done.getDepositForfeited()).isEqualByComparingTo("2739.73");
    }

    /**
     * Review #534 m4: forfeiting hands the deposit over for good, as a refund does, so an
     * instrument still outstanding on the register is acknowledged first.
     */
    @Test
    void aForfeitOverAnOutstandingInstrumentIsAcknowledged() {
        // A late-payment fine approved while the contract ran: its collection row is still on the register.
        UUID leaseId = sampleResidences();
        recognition.runTo(RECOGNISED_TO, false);
        var fine = penalties.propose(new com.datagami.rentaxis.api.dto.penalty.ProposePenaltyRequest(leaseId, null,
                com.datagami.rentaxis.domain.entity.enums.PenaltyReason.LATE_PAYMENT, new BigDecimal("600"),
                "Late rent"), null);
        penalties.approve(fine.id(), T.minusDays(5));
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Tenant relocating"), null);
        recognition.runForEndedLease(leaseId, SETTLED_ON);
        draftForfeit(leaseId, true, null);
        SettlementStatementDTO st = settlement.statement(leaseId);
        assertThat(st.instrumentsOutstanding()).isPositive();
        assertThat(st.depositForfeited()).isPositive();
        assertThat(st.refundPayable()).isEqualByComparingTo("0.00");

        assertThatThrownBy(() -> settlement.finalizeSettlement(leaseId,
                new FinalizeSettlementRequest(SETTLED_ON, null, false, st.netRefund()), null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("acknowledge it to forfeit the deposit anyway");

        SettlementResponseDTO done = settlement.finalizeSettlement(leaseId,
                new FinalizeSettlementRequest(SETTLED_ON, null, true, st.netRefund()), null);
        assertThat(done.getDepositForfeited()).isEqualByComparingTo(st.depositForfeited());
    }

    /** Rent paid ahead is the tenant's money, not deposit: at most the 3,000 deposit is forfeited. */
    @Test
    void aForfeitNeverTakesMoreThanTheDeposit() {
        UUID leaseId = terminatedAndRecognised();
        SaveSettlementDTO dto = new SaveSettlementDTO();
        dto.setDeductions(List.of());
        dto.setApplyDeposit(true);
        dto.setForfeitDeposit(true);
        settlement.saveDraft(leaseId, dto, null);

        SettlementStatementDTO statement = settlement.statement(leaseId);
        assertThat(statement.depositForfeited()).isEqualByComparingTo("3000.00");
        assertThat(statement.netRefund()).as("the 5,239.73 paid ahead is still refunded").isEqualByComparingTo("5239.73");
    }

    @Test
    void aForfeitIsRefusedWithoutTheDepositAppliedBeyondTheRemainderOrWithNothingLeft() {
        UUID leaseId = terminatedAndRecognised();
        assertThatThrownBy(() -> draftForfeit(leaseId, false, null))
                .isInstanceOf(BusinessRuleViolationException.class).hasMessageContaining("apply it against the balance");
        assertThatThrownBy(() -> draftForfeit(leaseId, true, "2239.74"))
                .isInstanceOf(BusinessRuleViolationException.class).hasMessageContaining("at most 2,239.73");

        SaveSettlementDTO eaten = new SaveSettlementDTO();
        eaten.setDeductions(List.of(deduction(DeductionCategory.EARLY_TERMINATION_FEE, "9000")));
        eaten.setApplyDeposit(true);
        eaten.setForfeitDeposit(true);
        assertThatThrownBy(() -> settlement.saveDraft(leaseId, eaten, null))
                .isInstanceOf(BusinessRuleViolationException.class).hasMessageContaining("Nothing is left of the deposit");
    }

    /** A contract that simply expired refunds its deposit: forfeiting is a termination's. */
    @Test
    void aForfeitIsOnlyForATermination() {
        UUID leaseId = sampleResidences();
        jdbc.update("update leases set not_renewing_at = now() where id = ?", leaseId);
        leaseService.markExpired(leaseId, END.plusDays(1));

        assertThat(settlement.statement(leaseId).forfeitAllowed()).isFalse();
        SaveSettlementDTO dto = new SaveSettlementDTO();
        dto.setDeductions(List.of());
        dto.setApplyDeposit(true);
        dto.setForfeitDeposit(true);
        assertThatThrownBy(() -> settlement.saveDraft(leaseId, dto, null))
                .isInstanceOf(BusinessRuleViolationException.class).hasMessageContaining("terminated contract");
    }

    /**
     * A forfeit changed after saving is asked again at finalise: the ledger moved (here, a
     * draft saved before the fee was raised), and the stored amount is now beyond what is left.
     */
    @Test
    void finaliseAsksTheForfeitAgain() {
        UUID leaseId = terminatedAndRecognised();
        draftForfeit(leaseId, true, "2000");
        jdbc.update("update lease_settlement_deductions set amount = 6500 where settlement_id ="
                + " (select id from lease_settlements where lease_id = ?)", leaseId);
        assertThatThrownBy(() -> finalizeAt(leaseId, "0.00"))
                .isInstanceOf(BusinessRuleViolationException.class).hasMessageContaining("at most 1,739.73");
    }

    /** NOC: a forfeited deposit is settled — no "deposit still held" blocker once finalised. */
    @Test
    void aForfeitedDepositDoesNotHoldUpTheNoc() {
        UUID leaseId = terminatedAndRecognised();
        draftForfeit(leaseId, true, null);
        var before = tx.execute(s -> nocEligibility.evaluate(leaseRepo.findById(leaseId).orElseThrow()));
        assertThat(before.blockers()).extracting(com.datagami.rentaxis.api.dto.noc.NocBlockerDTO::code)
                .contains("SETTLEMENT_DRAFT");

        finalizeAt(leaseId, "0.00");

        var after = tx.execute(s -> nocEligibility.evaluate(leaseRepo.findById(leaseId).orElseThrow()));
        assertThat(after.blockers()).extracting(com.datagami.rentaxis.api.dto.noc.NocBlockerDTO::code)
                .doesNotContain("DEPOSIT_HELD", "NOT_SETTLED");
        assertThat(after.eligible()).as(after.summary()).isTrue();
    }

    // ------------------------------------------------------------------
    // tenant scoping
    // ------------------------------------------------------------------

    @Test
    void anotherOrganisationCannotPrintPayOrRecogniseThisContract() {
        UUID leaseId = terminatedNotYetRecognised();
        draftWithCharges(leaseId);

        LeaseTestFixtures other = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService).bootstrap();
        assertThat(other.tenantId()).isNotEqualTo(fixtures.tenantId());

        assertThatThrownBy(() -> statementPdf.pdf(leaseId)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> settlement.recordPayment(leaseId, cash("100", null)))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> recognition.runForEndedLease(leaseId, SETTLED_ON))
                .isInstanceOf(NotFoundException.class);

        TenantContextHolder.setTenantId(fixtures.tenantId());
        assertThat(schedule(leaseId)).filteredOn(r -> r.status() == RecognitionStatus.PLANNED).hasSize(1);
    }
}
