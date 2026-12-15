package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminationPreviewDTO;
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
        assertThat(f.pdcsReturned()).isEqualByComparingTo("45000.00");
        assertThat(f.pdcsReturnedCount()).isEqualTo(3);
        assertThat(f.collected()).as("rent 15,000, deposit 3,000, admin fee 1,500").isEqualByComparingTo("19500.00");
        assertThat(f.stillHeld()).isEqualByComparingTo("0.00");
        assertThat(f.otherCharges()).as("the deposit and the admin fee").isEqualByComparingTo("4500.00");
        assertThat(f.contractRent().subtract(f.earnedToTermination())).as("contract − earned = reversed")
                .isEqualByComparingTo(f.advanceReversed());
        assertThat(f.earnedToTermination().add(f.otherCharges()).subtract(f.collected()).subtract(f.stillHeld()))
                .as("the figures add up to the tenant's account").isEqualByComparingTo(s.receivableBalance());

        // --- the tenant ledger --------------------------------------------------
        TenantLedgerResult tl = tx.execute(st -> tenantLedger.page(new TenantLedgerFilter(LocalDate.of(2026, 11, 1),
                LocalDate.of(2027, 1, 31), null, List.of(), null, leaseId, false, false, "en"), 0, 500, "test"));
        BigDecimal closing = tl.reportTotals().closing();
        assertThat(closing).as("the tenant's account: 9,904.11 to the tenant").isEqualByComparingTo("-9904.11");
    }
}
