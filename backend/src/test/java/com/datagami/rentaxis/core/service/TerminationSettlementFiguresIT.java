package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminationPreviewDTO;
import com.datagami.rentaxis.api.dto.SaveSettlementDTO;
import com.datagami.rentaxis.api.dto.SettlementResponseDTO;
import com.datagami.rentaxis.api.dto.creditnote.TenantCreditNoteRequest;
import com.datagami.rentaxis.api.dto.settlement.FinalizeSettlementRequest;
import com.datagami.rentaxis.api.dto.settlement.SettlementStatementDTO;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerFilter;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerReportService;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerResult;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.JournalLine;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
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
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Client feedback, 14 Dec 2026 meeting: the settlement screen after a termination,
 * checked against the client's own arithmetic.
 *
 * <p>A one-year contract, 1 Dec 2026 – 30 Nov 2027 (365 days), rent 60,000 in four
 * quarterly cheques of 15,000, a 3,000 security deposit and a 1,500 admin fee. The
 * deposit, the admin fee and the first rent cheque clear. December is recognised and
 * the contract is terminated on 31 Dec 2026: 31 days occupied.</p>
 *
 * <ul>
 *   <li>earned = 60,000 × 31 / 365 = 5,095.89;</li>
 *   <li>the rest of the rent billed in advance, 54,904.11, is reversed out of Rent
 *       Received in Advance (the {@code TCR});</li>
 *   <li>the three PDCs not yet deposited (45,000) go back and their {@code PDR}s are
 *       reversed;</li>
 *   <li>the tenant's account then reads 5,095.89 earned − 15,000 collected =
 *       9,904.11 refundable on rent, plus the 3,000 deposit held: 12,904.11 to refund.</li>
 * </ul>
 */
@org.springframework.context.annotation.Import(com.datagami.rentaxis.testsupport.LaterBusinessDayConfig.class)
@SpringBootTest
class TerminationSettlementFiguresIT extends AbstractPostgresIT {

    @Autowired SettlementService settlement;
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
    @Autowired TenantLedgerReportService tenantLedger;
    @Autowired ChequeRepository chequeRepo;
    @Autowired LeaseRepository leaseRepo;
    @Autowired JournalEntryRepository journals;
    @Autowired JournalLineRepository journalLines;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired TransactionTemplate tx;
    @Autowired com.datagami.rentaxis.core.service.creditnote.TenantCreditNoteService creditNotes;
    @Autowired com.datagami.rentaxis.core.service.penalty.PenaltyAssessmentService penalties;

    private LeaseTestFixtures fixtures;

    private static final LocalDate START = LocalDate.of(2026, 12, 1);
    private static final LocalDate END = LocalDate.of(2027, 11, 30);
    private static final LocalDate T = LocalDate.of(2026, 12, 31);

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

    private UUID oneYearContract() {
        UUID leaseId = fixtures.draftLease(LocalDate.of(2026, 11, 25), START, END,
                List.of(line("RENT", "60000"), line("SECURITY_DEPOSIT", "3000"), line("ADMIN_FEE", "1500")));
        chequeGeneration.saveRows(leaseId, List.of(
                row("300001", START, "1500"),
                row("300002", START, "3000"),
                row("300003", START, "15000"),
                row("300004", LocalDate.of(2027, 3, 1), "15000"),
                row("300005", LocalDate.of(2027, 6, 1), "15000"),
                row("300006", LocalDate.of(2027, 9, 1), "15000")));
        posting.post(leaseId);
        for (Cheque c : register(leaseId)) {
            if (c.getChequeDate().equals(START)) {
                chequeService.deposit(c.getId(), ChequeActionRequest.on(START));
                chequeService.clear(c.getId(), ChequeActionRequest.on(START));
            }
        }
        return leaseId;
    }

    private static ChequeRowInput row(String number, LocalDate chequeDate, String amount) {
        return new ChequeRowInput(null, null, LocalDate.of(2026, 11, 25), number, chequeDate, "Emirates NBD",
                null, null, new BigDecimal(amount), null, null)
                .withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT);
    }

    private List<Cheque> register(UUID leaseId) {
        return tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(leaseId));
    }

    private UUID leaf(AccountRole role) {
        return tx.execute(s -> resolver.resolve(role, fixtures.property().getId()).getId());
    }

    private BigDecimal balanceOf(AccountRole role, UUID leaseId) {
        UUID account = leaf(role);
        return tx.execute(s -> ledger.accountLedger(account,
                new LedgerQueryService.LedgerFilter(null, null, null, null, leaseId, null)).closingBalance());
    }

    private List<JournalEntry> journalsOf(JournalDocType type) {
        return tx.execute(s -> journals.findAll().stream()
                .filter(j -> j.getDocType() == type && fixtures.tenantId().equals(j.getTenantId()))
                .sorted(Comparator.comparing(JournalEntry::getEntryNumber)).toList());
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

    @Test
    void theClientsOneYearContractTerminatedAfterThirtyOneDaysSettlesToHisNumbers() {
        UUID leaseId = oneYearContract();
        recognition.runTo(T, false);

        TerminationPreviewDTO preview = termination.preview(leaseId, T);
        assertThat(preview.earnedRentThroughDate()).as("60,000 × 31 / 365").isEqualByComparingTo("5095.89");
        assertThat(preview.unearnedRent()).as("60,000 − 5,095.89").isEqualByComparingTo("54904.11");
        assertThat(preview.chequesToReturn()).hasSize(3);
        assertThat(preview.receivableAfter()).as("5,095.89 earned − 15,000 collected").isEqualByComparingTo("-9904.11");

        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Tenant left"), null);

        // --- the journals -------------------------------------------------------
        UUID advance = leaf(AccountRole.ADVANCE_RENT);
        UUID receivable = leaf(AccountRole.RENT_RECEIVABLE);
        UUID pdc = leaf(AccountRole.PDC_RECEIVABLE);
        List<JournalEntry> tcrs = journalsOf(JournalDocType.TCR);
        assertThat(tcrs).singleElement().satisfies(tcr -> {
            assertThat(tcr.getEntryDate()).isEqualTo(T);
            assertThat(linesOf(tcr.getId())).hasSize(2);
            assertThat(debitOn(tcr.getId(), advance)).as("Dr Rent Received in Advance").isEqualByComparingTo("54904.11");
            assertThat(creditOn(tcr.getId(), receivable)).as("Cr the tenant").isEqualByComparingTo("54904.11");
        });
        List<JournalEntry> pdrReversals = journalsOf(JournalDocType.PDR).stream()
                .filter(j -> j.getReversalOfId() != null).toList();
        assertThat(pdrReversals).as("one reversal per returned PDC").hasSize(3).allSatisfy(r -> {
            assertThat(r.getEntryDate()).isEqualTo(T);
            assertThat(debitOn(r.getId(), receivable)).isEqualByComparingTo("15000.00");
            assertThat(creditOn(r.getId(), pdc)).isEqualByComparingTo("15000.00");
        });
        assertThat(register(leaseId)).filteredOn(c -> c.getStatus() == ChequeStatus.RETURNED)
                .extracting(Cheque::getAmount).allSatisfy(a -> assertThat(a).isEqualByComparingTo("15000"))
                .hasSize(3);
        List<JournalEntry> cils = journalsOf(JournalDocType.CIL);
        assertThat(cils).as("December, untouched: 31 Dec is its last day").singleElement()
                .satisfies(c -> assertThat(creditOn(c.getId(), leaf(AccountRole.RENTAL_INCOME)))
                        .isEqualByComparingTo("5095.89"));

        // --- the ledger balances ------------------------------------------------
        assertThat(balanceOf(AccountRole.ADVANCE_RENT, leaseId)).as("RRA closed off").isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, leaseId)).as("the landlord owes the rent overpaid")
                .isEqualByComparingTo("-9904.11");
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).as("nothing held").isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.SECURITY_DEPOSIT, leaseId)).isEqualByComparingTo("-3000.00");

        // --- the settlement screen ----------------------------------------------
        SettlementStatementDTO s = settlement.statement(leaseId);
        assertThat(s.earnedRent()).isEqualByComparingTo("5095.89");
        assertThat(s.receivableBalance()).isEqualByComparingTo("-9904.11");
        assertThat(s.depositsHeld()).isEqualByComparingTo("3000.00");
        assertThat(s.netRefund()).isEqualByComparingTo("9904.11");
        assertThat(s.depositRefundable()).isEqualByComparingTo("3000.00");
        assertThat(s.refundPayable()).as("9,904.11 + the 3,000 deposit").isEqualByComparingTo("12904.11");
        SettlementStatementDTO.TerminationFigures f = s.terminationFigures();
        assertThat(f).isNotNull();
        assertThat(f.terminationDate()).isEqualTo(T);
        assertThat(f.daysOccupied()).isEqualTo(31);
        assertThat(f.termDays()).isEqualTo(365);
        assertThat(f.contractRent()).isEqualByComparingTo("60000.00");
        assertThat(f.earnedToTermination()).isEqualByComparingTo("5095.89");
        assertThat(f.advanceReversed()).isEqualByComparingTo("54904.11");
        assertThat(f.feesReversed()).isEqualByComparingTo("0.00");
        assertThat(f.vatCharged()).isEqualByComparingTo("0.00");
        assertThat(f.vatReversed()).isEqualByComparingTo("0.00");
        assertThat(f.pdcsReturned()).isEqualByComparingTo("45000.00");
        assertThat(f.pdcsReturnedCount()).isEqualTo(3);
        assertThat(f.collected()).as("rent 15,000, deposit 3,000, admin fee 1,500").isEqualByComparingTo("19500.00");
        assertThat(f.stillHeld()).isEqualByComparingTo("0.00");
        // Review #550: read from the TCO on their own, not worked back from the balance.
        assertThat(f.charges()).as("the deposit and the admin fee").isEqualByComparingTo("4500.00");
        assertThat(f.adjustments()).as("no credit note, write-off or off-register receipt").isEqualByComparingTo("0.00");
        assertThat(f.tenantAccount()).isEqualByComparingTo("-9904.11");
        assertThat(f.depositHeld()).isEqualByComparingTo("3000.00");
        assertThat(f.contractRent().subtract(f.earnedToTermination())).as("contract − earned = reversed")
                .isEqualByComparingTo(f.advanceReversed());
        assertAddsUp(f);

        // --- the tenant ledger --------------------------------------------------
        TenantLedgerResult tl = tx.execute(st -> tenantLedger.page(new TenantLedgerFilter(LocalDate.of(2026, 11, 1),
                LocalDate.of(2027, 1, 31), null, List.of(), null, leaseId, false, false, "en"), 0, 500, "test"));
        BigDecimal closing = tl.reportTotals().closing();
        assertThat(closing).as("the tenant's account: 9,904.11 to the tenant").isEqualByComparingTo("-9904.11");
    }

    /** The card's sum: every figure, adjustments included, adds up to the tenant's account. */
    private static void assertAddsUp(SettlementStatementDTO.TerminationFigures f) {
        assertThat(f.earnedToTermination().add(f.charges()).subtract(f.feesReversed())
                .add(f.vatCharged()).subtract(f.vatReversed())
                .subtract(f.collected()).subtract(f.stillHeld()).add(f.adjustments()))
                .as("the figures add up to the tenant's account").isEqualByComparingTo(f.tenantAccount());
    }

    private UUID terminatedOnThe31st(UUID leaseId) {
        recognition.runTo(T, false);
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Tenant left"), null);
        return leaseId;
    }

    /**
     * Review #550: the STL zeroes the tenant's account and the deposit, so the live
     * statement's figures move after finalising. The settlement keeps the ones it was
     * finalised with, and those are the ones the page shows.
     */
    @Test
    void aFinalisedSettlementKeepsTheFiguresItWasFinalisedWith() {
        UUID leaseId = terminatedOnThe31st(oneYearContract());
        SettlementStatementDTO.TerminationFigures before = settlement.statement(leaseId).terminationFigures();

        settlement.saveDraft(leaseId, new SaveSettlementDTO(), null);
        UUID bank = leaf(AccountRole.BANK);
        SettlementResponseDTO done = settlement.finalizeSettlement(leaseId,
                new FinalizeSettlementRequest(LocalDate.of(2027, 1, 5), bank, false), null);
        assertThat(done.getStatus()).isEqualTo("FINALIZED");

        SettlementStatementDTO.TerminationFigures frozen = tx.execute(st ->
                settlement.buildSettlementResponse(leaseId).getTerminationFigures());
        assertThat(frozen).usingRecursiveComparison()
                .withComparatorForType(BigDecimal::compareTo, BigDecimal.class).isEqualTo(before);
        assertThat(frozen.charges()).isEqualByComparingTo("4500.00");
        assertThat(frozen.adjustments()).isEqualByComparingTo("0.00");
        assertThat(frozen.tenantAccount()).isEqualByComparingTo("-9904.11");
        assertThat(frozen.depositHeld()).isEqualByComparingTo("3000.00");
        assertAddsUp(frozen);

        // What the live statement would have shown instead: the STL cleared the account.
        SettlementStatementDTO.TerminationFigures live = settlement.statement(leaseId).terminationFigures();
        assertThat(live.tenantAccount()).isEqualByComparingTo("0.00");
        assertThat(live.adjustments()).as("the STL, on the live statement").isNotEqualByComparingTo("0.00");
    }

    /**
     * Review #550: a credit note is not a charge. It shows on its own line, and the
     * charges stay what the contract billed.
     */
    @Test
    void aCreditNoteIsAnAdjustmentNotACharge() {
        UUID leaseId = oneYearContract();
        UUID income = leaf(AccountRole.RENTAL_INCOME);
        creditNotes.post(leaseId, new TenantCreditNoteRequest(LocalDate.of(2026, 12, 20), income,
                new BigDecimal("500"), null, "Goodwill for the broken lift"));
        terminatedOnThe31st(leaseId);

        SettlementStatementDTO.TerminationFigures f = settlement.statement(leaseId).terminationFigures();
        assertThat(f.charges()).isEqualByComparingTo("4500.00");
        assertThat(f.adjustments()).as("the 500 credit note").isEqualByComparingTo("-500.00");
        assertThat(f.tenantAccount()).isEqualByComparingTo("-10404.11");
        assertThat(f.earnedToTermination()).isEqualByComparingTo("5095.89");
        assertAddsUp(f);
    }

    private com.datagami.rentaxis.api.dto.penalty.PenaltyAssessmentDTO debitNote(UUID leaseId, String amount) {
        return penalties.raiseJournalVoucher(leaseId,
                new com.datagami.rentaxis.api.dto.penalty.LeaseJournalVoucherRequest(LocalDate.of(2026, 12, 20),
                        leaf(AccountRole.PARKING_INCOME), new BigDecimal(amount), null, "Extra parking"), null);
    }

    /**
     * 20 Dec 2026: a debit note is a charge on the tenant, so the settlement counts it with
     * the charges, not with the adjustments, and it leaves the rent's earned / unearned
     * split alone. Reversed after the termination, it comes off the tenant's account again.
     */
    @Test
    void aDebitNoteIsAChargeAndReversingItAfterTheTerminationTakesItBack() {
        UUID leaseId = oneYearContract();
        var note = debitNote(leaseId, "800");
        recognition.runTo(T, false);
        TerminationPreviewDTO preview = termination.preview(leaseId, T);
        assertThat(preview.earnedRentThroughDate()).isEqualByComparingTo("5095.89");
        assertThat(preview.unearnedRent()).isEqualByComparingTo("54904.11");
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Tenant left"), null);

        SettlementStatementDTO.TerminationFigures f = settlement.statement(leaseId).terminationFigures();
        assertThat(f.charges()).as("deposit, admin fee and the debit note").isEqualByComparingTo("5300.00");
        assertThat(f.adjustments()).isEqualByComparingTo("0.00");
        assertAddsUp(f);

        penalties.reverse(note.id(), LocalDate.of(2027, 1, 2), "Raised in error");
        SettlementStatementDTO.TerminationFigures after = settlement.statement(leaseId).terminationFigures();
        assertThat(after.charges()).isEqualByComparingTo("4500.00");
        assertThat(after.tenantAccount()).isEqualByComparingTo("-9904.11");
        assertThat(after.stillHeld()).isEqualByComparingTo("0.00");
        assertAddsUp(after);
    }

    /** Terminate and finalise with one 800 debit note, its own row handed back or kept. */
    private UUID settledWithNote(UUID leaseId, UUID noteRow, boolean handBack) {
        recognition.runTo(T, false);
        List<UUID> back = register(leaseId).stream().filter(c -> c.getStatus().isUncleared())
                .map(Cheque::getId).filter(id -> handBack || !id.equals(noteRow)).toList();
        termination.terminate(leaseId,
                new TerminateLeaseRequest(T, back, handBack ? List.of() : List.of(noteRow), "Tenant left"), null);
        settlement.saveDraft(leaseId, new SaveSettlementDTO(), null);
        settlement.finalizeSettlement(leaseId,
                new FinalizeSettlementRequest(LocalDate.of(2027, 1, 5), leaf(AccountRole.BANK), true), null);
        return leaseId;
    }

    /** A finalised settlement counted the debit note: taking it back would reopen the tenant's account. */
    @Test
    void aDebitNoteTheSettlementCountedCannotBeReversed() {
        UUID leaseId = oneYearContract();
        var note = debitNote(leaseId, "800");
        settledWithNote(leaseId, note.collectionChequeId(), true);
        BigDecimal before = balanceOf(AccountRole.RENT_RECEIVABLE, leaseId);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> penalties.reverse(note.id(), LocalDate.of(2027, 1, 6), "Raised in error"))
                .isInstanceOf(com.datagami.rentaxis.api.exception.BusinessRuleViolationException.class)
                .hasMessageContaining("settlement is finalised");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, leaseId)).isEqualByComparingTo(before);
    }

    /** Its row still held was reported and never netted, so the note behind it can still be taken back. */
    @Test
    void aDebitNoteStillHeldAfterTheSettlementReversesCleanly() {
        UUID leaseId = oneYearContract();
        var note = debitNote(leaseId, "800");
        settledWithNote(leaseId, note.collectionChequeId(), false);
        BigDecimal before = balanceOf(AccountRole.RENT_RECEIVABLE, leaseId);

        penalties.reverse(note.id(), LocalDate.of(2027, 1, 6), "Raised in error");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, leaseId)).isEqualByComparingTo(before);
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId)).isEqualByComparingTo("0.00");
    }

    /**
     * Review #550: on a VAT lease the termination hands back the advance and the VAT on
     * it; they are two figures, and "Rent Received in Advance" is the rent alone.
     */
    @Test
    void onAVatLeaseTheVatHandedBackIsAFigureOfItsOwn() {
        UUID leaseId = fixtures.draftLease(LocalDate.of(2026, 11, 25), START, END,
                List.of(LeaseTestFixtures.vatLine("RENT", "60000"), line("SECURITY_DEPOSIT", "3000"),
                        line("ADMIN_FEE", "1500")));
        chequeGeneration.saveRows(leaseId, List.of(
                vatRow("310001", START, "1500", "0"),
                vatRow("310002", START, "3000", "0"),
                vatRow("310003", START, "15750", "750"),
                vatRow("310004", LocalDate.of(2027, 3, 1), "15750", "750"),
                vatRow("310005", LocalDate.of(2027, 6, 1), "15750", "750"),
                vatRow("310006", LocalDate.of(2027, 9, 1), "15750", "750")));
        posting.post(leaseId);
        for (Cheque c : register(leaseId)) {
            if (c.getChequeDate().equals(START)) {
                chequeService.deposit(c.getId(), ChequeActionRequest.on(START));
                chequeService.clear(c.getId(), ChequeActionRequest.on(START));
            }
        }
        terminatedOnThe31st(leaseId);

        SettlementStatementDTO.TerminationFigures f = settlement.statement(leaseId).terminationFigures();
        assertThat(f.contractRent()).isEqualByComparingTo("60000.00");
        assertThat(f.earnedToTermination()).isEqualByComparingTo("5095.89");
        assertThat(f.advanceReversed()).as("the rent alone").isEqualByComparingTo("54904.11");
        assertThat(f.vatCharged()).isEqualByComparingTo("3000.00");
        assertThat(f.vatReversed()).as("5% of 54,904.11").isEqualByComparingTo("2745.21");
        assertThat(f.charges()).isEqualByComparingTo("4500.00");
        assertThat(f.collected()).isEqualByComparingTo("20250.00");
        assertThat(f.pdcsReturned()).isEqualByComparingTo("47250.00");
        assertThat(f.adjustments()).isEqualByComparingTo("0.00");
        assertThat(f.tenantAccount()).as("15,750 paid − (5,095.89 + 254.79 VAT) earned").isEqualByComparingTo("-10399.32");
        assertAddsUp(f);
    }

    /** A debit note's own VAT is VAT charged; the charges stay net of it, as the page labels them. */
    @Test
    void aDebitNotesVatIsNotPartOfTheCharges() {
        UUID leaseId = fixtures.draftLease(LocalDate.of(2026, 11, 25), START, END,
                List.of(LeaseTestFixtures.vatLine("RENT", "60000")));
        chequeGeneration.saveRows(leaseId, List.of(vatRow("320001", START, "63000", "3000")));
        posting.post(leaseId);
        terminatedOnThe31stWithNote(leaseId);

        SettlementStatementDTO.TerminationFigures f = settlement.statement(leaseId).terminationFigures();
        assertThat(f.charges()).as("the note, net").isEqualByComparingTo("800.00");
        assertThat(f.vatCharged()).as("3,000 on the rent, 40 on the note").isEqualByComparingTo("3040.00");
        assertThat(f.adjustments()).isEqualByComparingTo("0.00");
        assertAddsUp(f);
    }

    private void terminatedOnThe31stWithNote(UUID leaseId) {
        penalties.raiseJournalVoucher(leaseId,
                new com.datagami.rentaxis.api.dto.penalty.LeaseJournalVoucherRequest(LocalDate.of(2026, 12, 20),
                        leaf(AccountRole.PARKING_INCOME), new BigDecimal("800"), true, "Extra parking"), null);
        terminatedOnThe31st(leaseId);
    }

    /**
     * Review #550: "PDCs returned" is what this termination handed back. A cheque handed
     * back earlier (as a credit addendum does, through the same returnToTenant) is not
     * counted. The ledger is the same either way — the September PDC is reversed once,
     * before or at the termination — so the tenant's account and the other figures are
     * the base case's, with nothing left over.
     */
    @Test
    void aChequeHandedBackBeforeTheTerminationIsNotCountedAsReturnedByIt() {
        UUID leaseId = oneYearContract();
        Cheque september = register(leaseId).stream()
                .filter(c -> c.getChequeDate().equals(LocalDate.of(2027, 9, 1))).findFirst().orElseThrow();
        chequeService.returnToTenant(september.getId(), LocalDate.of(2026, 12, 15), "Handed back under credit addendum ADD-TEST");
        terminatedOnThe31st(leaseId);

        SettlementStatementDTO.TerminationFigures f = settlement.statement(leaseId).terminationFigures();
        assertThat(f.pdcsReturnedCount()).isEqualTo(2);
        assertThat(f.pdcsReturned()).isEqualByComparingTo("30000.00");
        assertThat(f.charges()).isEqualByComparingTo("4500.00");
        assertThat(f.adjustments()).isEqualByComparingTo("0.00");
        assertThat(f.tenantAccount()).isEqualByComparingTo("-9904.11");
        assertAddsUp(f);
    }

    private static ChequeRowInput vatRow(String number, LocalDate chequeDate, String amount, String vat) {
        return new ChequeRowInput(null, null, LocalDate.of(2026, 11, 25), number, chequeDate, "Emirates NBD",
                null, null, new BigDecimal(amount), null, null, new BigDecimal(vat))
                .withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT);
    }
}
