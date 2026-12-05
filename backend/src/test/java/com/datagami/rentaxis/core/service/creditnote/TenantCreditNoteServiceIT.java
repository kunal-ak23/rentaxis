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
 * A tenant credit note ({@code SCN}) against a real database: the lines it posts with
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
        assertThat(e.getDocType()).isEqualTo(JournalDocType.SCN);
        assertThat(e.getEntryNumber()).isEqualTo(cn.entryNumber()).contains("SCN");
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
    void withVatItReversesOutputVatWithATaxCreditNote() {
        UUID leaseId = vatLease();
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
        assertThat(m.getDocType()).isEqualTo(JournalDocType.SCN);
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
