package com.datagami.rentaxis.core.service.creditnote;

import com.datagami.rentaxis.api.dto.creditnote.TenantCreditNoteDTO;
import com.datagami.rentaxis.api.dto.creditnote.TenantCreditNoteRequest;
import com.datagami.rentaxis.api.dto.ledger.ReverseRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.JournalService;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService.LedgerFilter;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerFilter;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantStatementReportService;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantStatementResult;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.JournalLine;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.TaxInvoice;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.JournalStatus;
import com.datagami.rentaxis.domain.entity.enums.TaxInvoiceKind;
import com.datagami.rentaxis.domain.repository.JournalEntryRepository;
import com.datagami.rentaxis.domain.repository.JournalLineRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.TaxInvoiceRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.vatLine;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A tenant credit note ({@code CRN}) against a real database: the lines it posts with
 * and without VAT, the tax credit note, the tenant ledger, the standard reverse (which
 * re-declares the VAT), and the refusals — an income account of another property, a
 * contract or account of another organisation, VAT on a contract without it.
 */
@SpringBootTest
class TenantCreditNoteServiceIT extends AbstractPostgresIT {

    @Autowired TenantCreditNoteService service;
    @Autowired JournalService journals;
    @Autowired TenantStatementReportService statement;
    @Autowired LedgerQueryService ledger;
    @Autowired AccountResolver resolver;
    @Autowired LeasePostingService posting;
    @Autowired ChequeGenerationService generation;
    @Autowired LeaseService leaseService;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired JournalEntryRepository entries;
    @Autowired JournalLineRepository lines;
    @Autowired TaxInvoiceRepository taxInvoices;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.datagami.rentaxis.domain.repository.LeaseRepository leaseRepo;
    @Autowired com.datagami.rentaxis.core.service.vat.VatTaxPointService vatTaxPoints;
    @Autowired com.datagami.rentaxis.core.service.penalty.PenaltyAssessmentService charges;

    private LeaseTestFixtures fixtures;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2026, 9, 16);
    private static final LocalDate START = LocalDate.of(2026, 10, 2);
    private static final LocalDate END = LocalDate.of(2027, 10, 1);
    private static final LocalDate CREDIT_DATE = LocalDate.of(2026, 10, 20);
    private static final LocalDate REVERSE_DATE = LocalDate.of(2026, 10, 25);

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ fixtures

    private UUID plainLease() {
        return fixtures.postedLease(CONTRACT_DATE, START, END, List.of(line("RENT", "51000")), 4, null).lease().getId();
    }

    private UUID vatLease() {
        return fixtures.postedLease(CONTRACT_DATE, START, END, List.of(vatLine("RENT", "51000")), 4, null).lease().getId();
    }

    /** 51,000 + 2,550 VAT on CONTRACT timing: the posting itself declares the whole VAT (a POSTED CONTRACT point). */
    private UUID contractVatLease() {
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, END, List.of(vatLine("RENT", "51000")));
        jdbc.update("update leases set vat_timing = 'CONTRACT' where id = ?", leaseId);
        fixtures.generateGrid(leaseId, 4, START);
        posting.post(leaseId);
        return leaseId;
    }

    /** Posts the tax points due by the credit date: the first instalment's (12,750 + 637.50 VAT). */
    private void declareFirstInstalment() {
        vatTaxPoints.runTo(CREDIT_DATE, false);
    }

    private BigDecimal declared(UUID leaseId) {
        return tx.execute(s -> service.declaredVat(leaseId));
    }

    private static String code(Throwable e) {
        return ((BusinessRuleViolationException) e).getCode();
    }

    private Account leaf(AccountRole role) {
        return tx.execute(s -> resolver.resolve(role, fixtures.property().getId()));
    }

    private static TenantCreditNoteRequest request(Account account, String amount, Boolean vatable, String narration) {
        return new TenantCreditNoteRequest(CREDIT_DATE, account.getId(), new BigDecimal(amount), vatable, narration);
    }

    private JournalEntry entry(UUID id) {
        return tx.execute(s -> entries.findById(id).orElseThrow());
    }

    private List<JournalLine> linesOf(UUID entryId) {
        return tx.execute(s -> lines.findByEntry_IdOrderByLineNoAsc(entryId));
    }

    /** The contract's slice of an account: debit minus credit, all time. */
    private BigDecimal balance(Account account, UUID leaseId) {
        return tx.execute(s -> ledger.accountLedger(account.getId(),
                new LedgerFilter(null, null, null, null, leaseId, null)).closingBalance());
    }

    private List<TaxInvoice> documents(UUID leaseId) {
        return tx.execute(s -> taxInvoices.findByLeaseIdOrderByIssueDateAscCreatedAtAsc(leaseId));
    }

    private long journalRows() {
        return jdbc.queryForObject("select count(*) from journal_entries", Long.class);
    }

    private static BigDecimal debitOn(List<JournalLine> ls, UUID accountId) {
        return ls.stream().filter(l -> accountId.equals(l.getAccountId())).map(JournalLine::getDebit)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal creditOn(List<JournalLine> ls, UUID accountId) {
        return ls.stream().filter(l -> accountId.equals(l.getAccountId())).map(JournalLine::getCredit)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    // ------------------------------------------------------------------ posting

    @Test
    void withoutVatItDebitsTheIncomeAndCreditsTheReceivable() {
        UUID leaseId = plainLease();
        Account income = leaf(AccountRole.RENTAL_INCOME);
        Account receivable = leaf(AccountRole.RENT_RECEIVABLE);
        Account outputVat = leaf(AccountRole.OUTPUT_VAT);
        BigDecimal before = balance(receivable, leaseId);

        TenantCreditNoteDTO cn = service.post(leaseId, request(income, "750", null, "Goodwill: lift out of order in October"));

        assertThat(cn.vat()).isEqualByComparingTo("0");
        assertThat(cn.total()).isEqualByComparingTo("750");
        assertThat(cn.taxCreditNoteId()).isNull();
        JournalEntry e = entry(cn.journalId());
        assertThat(e.getDocType()).isEqualTo(JournalDocType.CRN);
        assertThat(e.getEntryNumber()).isEqualTo(cn.entryNumber()).startsWith("CRN-");
        assertThat(e.getSourceType()).isEqualTo(JournalSourceType.MANUAL);
        assertThat(e.getEntryDate()).isEqualTo(CREDIT_DATE);
        assertThat(e.getLeaseId()).isEqualTo(leaseId);
        assertThat(e.getNarration()).isEqualTo("Goodwill: lift out of order in October");
        List<JournalLine> ls = linesOf(e.getId());
        assertThat(ls).hasSize(2);
        assertThat(debitOn(ls, income.getId())).isEqualByComparingTo("750");
        assertThat(creditOn(ls, receivable.getId())).isEqualByComparingTo("750");
        assertThat(debitOn(ls, outputVat.getId())).isEqualByComparingTo("0");
        assertThat(ls).allSatisfy(l -> {
            assertThat(l.getLeaseId()).isEqualTo(leaseId);
            assertThat(l.getRenterId()).isEqualTo(fixtures.renter().getId());
            assertThat(l.getPropertyId()).isEqualTo(fixtures.property().getId());
        });
        assertThat(balance(receivable, leaseId)).isEqualByComparingTo(before.subtract(new BigDecimal("750")));
        assertThat(documents(leaseId)).noneMatch(d -> cn.journalId().equals(d.getJournalId()));
    }

    @Test
    void onAnInstalmentContractVatNotYetDeclaredCannotBeCredited() {
        UUID leaseId = vatLease();
        Account income = leaf(AccountRole.RENTAL_INCOME);
        long before = journalRows();

        assertThatThrownBy(() -> service.post(leaseId, request(income, "1000", null, "Rent charged twice for October")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("once an instalment's tax invoice exists")
                .satisfies(e -> assertThat(code(e)).isEqualTo("creditNote.vatNotDeclared"));
        assertThat(journalRows()).isEqualTo(before);
        // Without VAT it goes through.
        assertThat(service.post(leaseId, request(income, "1000", false, "Goodwill")).vat()).isEqualByComparingTo("0");
    }

    @Test
    void afterAnInstalmentIsDeclaredVatIsCreditedUpToThatInstalmentsVat() {
        UUID leaseId = vatLease();
        assertThat(declared(leaseId)).isEqualByComparingTo("0");
        declareFirstInstalment();
        // The first instalment's VAT (per-day rent, so not exactly a quarter of 2,550).
        BigDecimal first = declared(leaseId);
        assertThat(first).isGreaterThan(new BigDecimal("600")).isLessThan(new BigDecimal("700"));
        Account income = leaf(AccountRole.RENTAL_INCOME);

        service.post(leaseId, request(income, "1000", null, "Goodwill"));               // 50 of VAT
        BigDecimal left = first.subtract(new BigDecimal("50"));
        assertThat(declared(leaseId)).isEqualByComparingTo(left);
        BigDecimal exact = left.multiply(new BigDecimal("20"));                          // its VAT is exactly what is left
        assertThatThrownBy(() -> service.post(leaseId, request(income, exact.add(new BigDecimal("20")).toPlainString(), null, "Goodwill")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("creditNote.vatOverDeclared"))
                .hasMessageContaining(left.toPlainString());
        assertThat(service.post(leaseId, request(income, exact.toPlainString(), null, "Goodwill")).vat()).isEqualByComparingTo(left);
        assertThat(declared(leaseId)).isEqualByComparingTo("0");
    }

    @Test
    void onAContractTimingContractTheVatIsCappedAtTheContractsVat() {
        UUID leaseId = contractVatLease();
        assertThat(declared(leaseId)).isEqualByComparingTo("2550.00");
        Account income = leaf(AccountRole.RENTAL_INCOME);
        long before = journalRows();

        assertThatThrownBy(() -> service.post(leaseId, request(income, "52000", null, "Goodwill")))   // 2,600 of VAT
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("creditNote.vatOverDeclared"))
                // Money as the register prints it, in the message and in the arguments the screen renders.
                .hasMessageContaining("Only 2,550.00 of VAT")
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getArgs())
                        .containsEntry("declared", "2,550.00").containsEntry("vat", "2,600.00"));
        assertThat(journalRows()).isEqualTo(before);
        assertThat(service.post(leaseId, request(income, "1000", null, "Goodwill")).vat()).isEqualByComparingTo("50");
    }

    @Test
    void theCreditCannotExceedWhatTheContractChargedLessEarlierCredits() {
        UUID leaseId = plainLease();                       // 51,000 charged on the receivable
        Account income = leaf(AccountRole.RENTAL_INCOME);
        BigDecimal ceiling = tx.execute(s -> service.creditable(leaseRepo.findById(leaseId).orElseThrow(), fixtures.property().getId()));
        assertThat(ceiling).isEqualByComparingTo("51000.00");

        TenantCreditNoteDTO big = service.post(leaseId, request(income, "50000", null, "Goodwill"));
        assertThatThrownBy(() -> service.post(leaseId, request(income, "1001", null, "Goodwill")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("creditNote.overReceivable"))
                .hasMessageContaining("(1,000.00)");
        // A reversed credit note no longer counts.
        journals.reverse(big.journalId(), new ReverseRequest(REVERSE_DATE, "Wrong amount"));
        assertThat(service.post(leaseId, request(income, "51000", null, "Goodwill")).total()).isEqualByComparingTo("51000");
    }

    /** A debit note is a charge like any other: it can be credited, in its own series (20 Dec 2026). */
    @Test
    void aDebitNoteRaisesWhatCanBeCredited() {
        UUID leaseId = plainLease();
        charges.raiseJournalVoucher(leaseId, new com.datagami.rentaxis.api.dto.penalty.LeaseJournalVoucherRequest(
                CREDIT_DATE, leaf(AccountRole.PARKING_INCOME).getId(), new BigDecimal("700"), null, "Extra parking"), null);
        BigDecimal ceiling = tx.execute(s -> service.creditable(leaseRepo.findById(leaseId).orElseThrow(), fixtures.property().getId()));
        assertThat(ceiling).isEqualByComparingTo("51700.00");
    }

    @Test
    void theDepositIsNotCreditableBecauseTheSettlementRefundsIt() {
        // Rent 50,000 + deposit 5,000: the TCO debits the receivable 55,000, but the
        // settlement refunds the deposit, so a credit note may hand back only the rent.
        UUID leaseId = fixtures.postedLease(CONTRACT_DATE, START, END,
                List.of(line("RENT", "50000"), line("SECURITY_DEPOSIT", "5000")), 4, null).lease().getId();
        UUID own = tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow().getReceivableAccountId());
        UUID receivable = own != null ? own : leaf(AccountRole.RENT_RECEIVABLE).getId();
        BigDecimal charged = jdbc.queryForObject("""
                select coalesce(sum(l.debit - l.credit), 0) from journal_lines l
                join journal_entries e on e.id = l.journal_entry_id
                where l.lease_id = ? and l.account_id = ? and e.doc_type = 'TCO'
                """, BigDecimal.class, leaseId, receivable);
        assertThat(charged).as("the TCO charged the deposit to the receivable").isEqualByComparingTo("55000");
        Account income = leaf(AccountRole.RENTAL_INCOME);
        BigDecimal ceiling = tx.execute(s -> service.creditable(leaseRepo.findById(leaseId).orElseThrow(), fixtures.property().getId()));
        assertThat(ceiling).isEqualByComparingTo("50000.00");

        assertThatThrownBy(() -> service.post(leaseId, request(income, "54000", null, "Goodwill")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("creditNote.overReceivable"))
                .hasMessageContaining("(50,000.00)");
        assertThat(service.post(leaseId, request(income, "50000", null, "Goodwill")).total()).isEqualByComparingTo("50000");
    }

    @Test
    void onACutOverContractVatIsRefusedAsACutOverNotAsWaiting() {
        // CONTRACT timing posted the cut-over way (an import batch): the previous system
        // declared its VAT, so no tax point of ours exists and none ever will.
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, END, List.of(vatLine("RENT", "51000")));
        jdbc.update("update leases set vat_timing = 'CONTRACT' where id = ?", leaseId);
        fixtures.generateGrid(leaseId, 4, START);
        UUID batch = UUID.randomUUID();
        jdbc.update("insert into import_batches (id, tenant_id, status) values (?, ?, 'POSTED')", batch, fixtures.tenantId());
        posting.post(leaseId, batch);
        assertThat(declared(leaseId)).isEqualByComparingTo("0");
        Account income = leaf(AccountRole.RENTAL_INCOME);

        assertThatThrownBy(() -> service.post(leaseId, request(income, "1000", true, "Goodwill")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("creditNote.vatCutOver"))
                .hasMessageContaining("brought in at cut-over");
        // Without VAT it posts.
        assertThat(service.post(leaseId, request(income, "1000", false, "Goodwill")).total()).isEqualByComparingTo("1000");
    }

    @Test
    void aFinalisedSettlementOrATerminatedContractRefusesTheCreditNote() {
        UUID settledLease = plainLease();
        jdbc.update("update leases set status = 'EXPIRED' where id = ?", settledLease);
        jdbc.update("insert into lease_settlements (id, tenant_id, lease_id, status) values (?, ?, ?, 'FINALIZED')",
                UUID.randomUUID(), fixtures.tenantId(), settledLease);
        Account income = leaf(AccountRole.RENTAL_INCOME);
        UUID terminated = fixtures.postedLease(fixtures.createUnit(fixtures.property(), "T-1"), fixtures.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "51000")), 4, null).lease().getId();
        jdbc.update("update leases set status = 'TERMINATED' where id = ?", terminated);
        long before = journalRows();
        assertThatThrownBy(() -> service.post(settledLease, request(income, "100", null, "Goodwill")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("creditNote.settled"));

        assertThatThrownBy(() -> service.post(terminated, request(income, "100", null, "Goodwill")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("creditNote.notCreditable"));
        assertThat(journalRows()).isEqualTo(before);
    }

    @Test
    void aCreditNoteCannotBeReversedOnceItsContractIsClosedOrSettled() {
        UUID leaseId = plainLease();
        TenantCreditNoteDTO cn = service.post(leaseId, request(leaf(AccountRole.RENTAL_INCOME), "300", null, "Goodwill"));
        jdbc.update("update leases set status = 'CLOSED' where id = ?", leaseId);
        long before = journalRows();
        assertThatThrownBy(() -> journals.reverse(cn.journalId(), new ReverseRequest(REVERSE_DATE, "Undo")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("creditNote.reverseClosed"));

        // Still EXPIRED, but its settlement is finalised: the same.
        jdbc.update("update leases set status = 'EXPIRED' where id = ?", leaseId);
        jdbc.update("insert into lease_settlements (id, tenant_id, lease_id, status) values (?, ?, ?, 'FINALIZED')",
                UUID.randomUUID(), fixtures.tenantId(), leaseId);
        assertThatThrownBy(() -> journals.reverse(cn.journalId(), new ReverseRequest(REVERSE_DATE, "Undo")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("creditNote.reverseClosed"));
        assertThat(journalRows()).isEqualTo(before);
        assertThat(entry(cn.journalId()).getStatus()).isEqualTo(JournalStatus.POSTED);
    }

    @Test
    void withVatItReversesOutputVatWithATaxCreditNote() {
        UUID leaseId = vatLease();
        declareFirstInstalment();
        Account income = leaf(AccountRole.RENTAL_INCOME);
        Account receivable = leaf(AccountRole.RENT_RECEIVABLE);
        Account outputVat = leaf(AccountRole.OUTPUT_VAT);
        BigDecimal before = balance(receivable, leaseId);
        BigDecimal vatBefore = balance(outputVat, leaseId);

        TenantCreditNoteDTO cn = service.post(leaseId, request(income, "1000", null, "Rent charged twice for October"));

        assertThat(cn.vat()).isEqualByComparingTo("50");
        assertThat(cn.total()).isEqualByComparingTo("1050");
        List<JournalLine> ls = linesOf(cn.journalId());
        assertThat(ls).hasSize(4);
        assertThat(debitOn(ls, income.getId())).isEqualByComparingTo("1000");
        assertThat(debitOn(ls, outputVat.getId())).isEqualByComparingTo("50");
        assertThat(creditOn(ls, receivable.getId())).isEqualByComparingTo("1050");
        BigDecimal dr = ls.stream().map(JournalLine::getDebit).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal cr = ls.stream().map(JournalLine::getCredit).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(dr).isEqualByComparingTo(cr);
        assertThat(balance(receivable, leaseId)).isEqualByComparingTo(before.subtract(new BigDecimal("1050")));
        assertThat(balance(outputVat, leaseId)).isEqualByComparingTo(vatBefore.add(new BigDecimal("50")));

        TaxInvoice tcn = documents(leaseId).stream().filter(d -> cn.journalId().equals(d.getJournalId()))
                .findFirst().orElseThrow();
        assertThat(tcn.getKind()).isEqualTo(TaxInvoiceKind.CREDIT_NOTE);
        assertThat(tcn.getVatAmount()).isEqualByComparingTo("50");
        assertThat(tcn.getTaxableAmount()).isEqualByComparingTo("1000");
        assertThat(tcn.getIssueDate()).isEqualTo(CREDIT_DATE);
        assertThat(cn.taxCreditNoteNumber()).isEqualTo(tcn.getInvoiceNumber()).startsWith("TCN");
    }

    @Test
    void itShowsOnTheTenantLedgerWithItsNarration() {
        UUID leaseId = plainLease();
        TenantCreditNoteDTO cn = service.post(leaseId,
                request(leaf(AccountRole.RENTAL_INCOME), "400", false, "Charge raised in error"));

        TenantStatementResult r = tx.execute(s -> statement.page(new TenantLedgerFilter(CONTRACT_DATE, END, null,
                List.of(), fixtures.renter().getId(), leaseId, false, false, "en"), 0, 500, "it"));
        TenantStatementResult.Line row = r.lines().stream().filter(l -> cn.entryNumber().equals(l.entryNumber()))
                .findFirst().orElseThrow(() -> new AssertionError("the credit note is not on the tenant ledger"));
        assertThat(row.particular()).isEqualTo("Charge raised in error");
        assertThat(row.credit()).isEqualByComparingTo("400");
        assertThat(row.entryDate()).isEqualTo(CREDIT_DATE);
    }

    // ------------------------------------------------------------------ reversal

    @Test
    void theStandardReverseUndoesItAndDeclaresTheVatAgain() {
        UUID leaseId = vatLease();
        declareFirstInstalment();
        Account income = leaf(AccountRole.RENTAL_INCOME);
        Account receivable = leaf(AccountRole.RENT_RECEIVABLE);
        Account outputVat = leaf(AccountRole.OUTPUT_VAT);
        BigDecimal before = balance(receivable, leaseId);
        BigDecimal vatBefore = balance(outputVat, leaseId);
        BigDecimal incomeBefore = balance(income, leaseId);
        TenantCreditNoteDTO cn = service.post(leaseId, request(income, "1000", true, "Goodwill"));

        var mirror = journals.reverse(cn.journalId(), new ReverseRequest(REVERSE_DATE, "Credit given to the wrong contract"));

        assertThat(entry(cn.journalId()).getStatus()).isEqualTo(JournalStatus.REVERSED);
        JournalEntry m = entry(mirror.id());
        assertThat(m.getDocType()).isEqualTo(JournalDocType.CRN);
        assertThat(m.getReversalOfId()).isEqualTo(cn.journalId());
        assertThat(balance(receivable, leaseId)).isEqualByComparingTo(before);
        assertThat(balance(outputVat, leaseId)).isEqualByComparingTo(vatBefore);
        assertThat(balance(income, leaseId)).isEqualByComparingTo(incomeBefore);
        // The VAT the credit note handed back is declared again, on a tax invoice dated on the reversal.
        TaxInvoice reissued = documents(leaseId).stream().filter(d -> m.getId().equals(d.getJournalId()))
                .findFirst().orElseThrow();
        assertThat(reissued.getKind()).isEqualTo(TaxInvoiceKind.TAX_INVOICE);
        assertThat(reissued.getVatAmount()).isEqualByComparingTo("50");
        assertThat(reissued.getTaxableAmount()).isEqualByComparingTo("1000");
        assertThat(reissued.getIssueDate()).isEqualTo(REVERSE_DATE);

        assertThatThrownBy(() -> journals.reverse(cn.journalId(), new ReverseRequest(REVERSE_DATE, "again")))
                .isInstanceOf(BusinessRuleViolationException.class);
    }

    @Test
    void aCreditNoteWithoutVatReversesWithoutATaxDocument() {
        UUID leaseId = vatLease();
        TenantCreditNoteDTO cn = service.post(leaseId, request(leaf(AccountRole.RENTAL_INCOME), "200", false, "Goodwill"));
        int before = documents(leaseId).size();

        journals.reverse(cn.journalId(), new ReverseRequest(REVERSE_DATE, "Wrong amount"));

        assertThat(documents(leaseId)).hasSize(before);
    }

    // ------------------------------------------------------------------ refusals

    @Test
    void anIncomeAccountOfAnotherPropertyIsRefused() {
        UUID leaseId = plainLease();
        Property other = fixtures.createProperty("OTH");
        Account foreign = tx.execute(s -> resolver.resolve(AccountRole.RENTAL_INCOME, other.getId()));
        long before = journalRows();

        assertThatThrownBy(() -> service.post(leaseId, request(foreign, "100", null, "Goodwill")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("belongs to another property");
        assertThatThrownBy(() -> service.post(leaseId, request(leaf(AccountRole.RENT_RECEIVABLE), "100", null, "Goodwill")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("is not an income account");
        assertThat(journalRows()).isEqualTo(before);
    }

    @Test
    void anotherOrganisationsContractOrAccountIsNotFound() {
        UUID leaseId = plainLease();
        UUID mine = fixtures.tenantId();
        Account myIncome = leaf(AccountRole.RENTAL_INCOME);

        LeaseTestFixtures other = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
        UUID theirLease = other.postedLease(CONTRACT_DATE, START, END, List.of(line("RENT", "36500")), 4, null)
                .lease().getId();
        Account theirIncome = tx.execute(s -> resolver.resolve(AccountRole.RENTAL_INCOME, other.property().getId()));
        long before = journalRows();

        // Signed in to the other organisation: my contract is not there.
        assertThatThrownBy(() -> service.post(leaseId, request(theirIncome, "100", null, "Probe")))
                .isInstanceOf(NotFoundException.class);

        // Back in mine: their contract and their income account are not there either.
        TenantContextHolder.setTenantId(mine);
        assertThatThrownBy(() -> service.post(theirLease, request(myIncome, "100", null, "Probe")))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.post(leaseId, request(theirIncome, "100", null, "Probe")))
                .isInstanceOf(NotFoundException.class);
        assertThat(journalRows()).isEqualTo(before);
    }

    @Test
    void vatOnAContractWithoutVatAndAMissingReasonAreRefused() {
        UUID leaseId = plainLease();
        Account income = leaf(AccountRole.RENTAL_INCOME);
        long before = journalRows();

        assertThatThrownBy(() -> service.post(leaseId, request(income, "100", true, "Goodwill")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("carries no VAT");
        assertThatThrownBy(() -> service.post(leaseId, request(income, "100", null, "   ")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Say why");
        assertThatThrownBy(() -> service.post(leaseId, new TenantCreditNoteRequest(CONTRACT_DATE.minusDays(1),
                income.getId(), new BigDecimal("100"), null, "Goodwill")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("before the contract");
        assertThat(journalRows()).isEqualTo(before);
    }
}
