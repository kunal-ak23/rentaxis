package com.datagami.rentaxis.core.service.vat;

import com.datagami.rentaxis.api.dto.creditnote.TenantCreditNoteRequest;
import com.datagami.rentaxis.api.dto.vat.VatReturnDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.VendorService;
import com.datagami.rentaxis.core.service.creditnote.TenantCreditNoteService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.voucher.VoucherService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Vendor;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.VoucherType;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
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
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.vatLine;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The VAT return over a free date range: every box over exactly the days asked for, both
 * ends included. Checked against the journal itself: the Output VAT due (box 12) is the
 * Output VAT accounts' net credit in the range and the recoverable VAT (box 13) the Input
 * VAT accounts' net debit, read straight from {@code journal_lines}.
 */
@SpringBootTest
class VatReturnRangeIT extends AbstractPostgresIT {

    @Autowired VatReturnService service;
    @Autowired VatTaxPointService vatTaxPoints;
    @Autowired TenantCreditNoteService creditNotes;
    @Autowired AccountResolver resolver;
    @Autowired LeasePostingService posting;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired LeaseService leaseService;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired VoucherService vouchers;
    @Autowired VendorService vendorService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    private LeaseTestFixtures fixtures;
    private Vendor vendor;
    private UUID leaseId;

    private static final LocalDate CONTRACT = LocalDate.of(2026, 4, 20);
    private static final LocalDate START = LocalDate.of(2026, 5, 1);
    private static final LocalDate END = LocalDate.of(2027, 4, 30);
    private static final LocalDate FROM = LocalDate.of(2026, 5, 1);
    private static final LocalDate TO = LocalDate.of(2026, 5, 20);

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, posting);
        Vendor v = new Vendor();
        v.setNameEn("Gulf Cool LLC");
        v.setTrn("100200300400003");
        vendor = vendorService.createVendor(v);

        // Output: the first instalment's tax point (01/05) declares 1,500 on 30,000; a credit
        // note on the range's last day (20/05) hands 50 back. Input: 50 on 20/05, 100 on 21/05
        // (the day after the range), 25 on 30/04 (the day before it).
        leaseId = fixtures.postedLease(fixtures.unit(), fixtures.renter(), CONTRACT, START, END,
                List.of(vatLine("RENT", "120000")), 4, null).lease().getId();
        vatTaxPoints.runTo(LocalDate.of(2026, 6, 30), false);
        UUID income = tx.execute(s -> resolver.resolve(AccountRole.RENTAL_INCOME, fixtures.property().getId())).getId();
        creditNotes.post(leaseId, new TenantCreditNoteRequest(TO, income, new BigDecimal("1000"), true, "Goodwill"));
        invoice(LocalDate.of(2026, 4, 30), "GC-0", "500.00");
        invoice(TO, "GC-1", "1000.00");
        invoice(TO.plusDays(1), "GC-2", "2000.00");
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    private void invoice(LocalDate date, String number, String amount) {
        UUID id = vouchers.createDraft(new VoucherService.VoucherInput(VoucherType.PISR, date, vendor.getId(), number,
                "AC service", null, null, null, null, null, List.of(new VoucherService.VoucherLineInput(
                accountService.getAccountByCode("D-02-003").getId(), "service", new BigDecimal(amount),
                new BigDecimal("5"), null, null, true)))).getId();
        vouchers.post(id);
    }

    private static VatReturnDTO.Box box(VatReturnDTO r, String code) {
        return r.boxes().stream().filter(b -> b.code().equals(code)).findFirst().orElseThrow(() -> new AssertionError(code));
    }

    /** Net movement of the accounts mapped to {@code role} in [from, to], read from the journal: credit − debit. */
    private BigDecimal journalNet(String role, LocalDate from, LocalDate to) {
        return jdbc.queryForObject("""
                select coalesce(sum(l.credit - l.debit), 0)
                from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                where l.tenant_id = ? and e.entry_date between ? and ?
                  and l.account_id in (select account_id from tenant_default_account_mappings where tenant_id = ? and role = ?
                                       union
                                       select account_id from property_account_mappings where tenant_id = ? and role = ?)
                """, BigDecimal.class, fixtures.tenantId(), from, to, fixtures.tenantId(), role, fixtures.tenantId(), role);
    }

    @Test
    void anArbitraryRangeEqualsTheJournalsVatLinesInIt() {
        VatReturnDTO r = service.get(FROM, TO);

        assertThat(r.status()).isEqualTo(VatReturnService.RANGE);
        assertThat(r.periodStart()).isEqualTo(FROM);
        assertThat(r.periodEnd()).isEqualTo(TO);
        assertThat(r.canFile()).isFalse();
        assertThat(r.cannotFileReason()).isEqualTo("vat.customRange");

        BigDecimal outputInJournal = journalNet("OUTPUT_VAT", FROM, TO);
        BigDecimal inputInJournal = journalNet("INPUT_VAT", FROM, TO).negate();
        assertThat(outputInJournal).isEqualByComparingTo("1450.00");
        assertThat(inputInJournal).isEqualByComparingTo("50.00");
        assertThat(box(r, "12").vat()).isEqualByComparingTo(outputInJournal);
        assertThat(box(r, "13").vat()).isEqualByComparingTo(inputInJournal);
        assertThat(box(r, "14").vat()).isEqualByComparingTo(outputInJournal.subtract(inputInJournal));
        assertThat(r.outputCheck().ledger()).isEqualByComparingTo(outputInJournal);
        assertThat(r.outputCheck().ok()).isTrue();

        // Both ends are in: the documents dated on the first and the last day.
        assertThat(service.documents(FROM, TO, "9")).singleElement()
                .satisfies(d -> assertThat(d.number()).isEqualTo("GC-1"));
        assertThat(service.documents(FROM, TO, "1b")).hasSize(2);
        // One day more takes the next invoice in; one day less leaves the last day's out.
        assertThat(box(service.get(FROM, TO.plusDays(1)), "13").vat())
                .isEqualByComparingTo(journalNet("INPUT_VAT", FROM, TO.plusDays(1)).negate())
                .isEqualByComparingTo("150.00");
        assertThat(box(service.get(FROM, TO.minusDays(1)), "12").vat())
                .isEqualByComparingTo(journalNet("OUTPUT_VAT", FROM, TO.minusDays(1)))
                .isEqualByComparingTo("1500.00");
        // A single day.
        assertThat(box(service.get(TO, TO), "13").vat()).isEqualByComparingTo("50.00");
    }

    @Test
    void theExportsCoverTheSameRange() {
        VatReturnDTO r = service.get(FROM, TO);
        String csv = new String(VatReturnExport.csv(r, "en"), StandardCharsets.UTF_8);
        assertThat(csv).contains(FROM.toString()).contains(TO.toString()).contains("1400.00")
                .contains("Date range (not a filing period)");
        String pdfHead = new String(VatReturnExport.pdf(r, "ar"), 0, 5, StandardCharsets.ISO_8859_1);
        assertThat(pdfHead).isEqualTo("%PDF-");
    }

    @Test
    void aRangeThatIsAQuarterIsThatQuartersReturn() {
        VatReturnDTO q = service.get(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 6, 30));
        assertThat(q.status()).isEqualTo("OPEN");
        assertThat(q.cannotFileReason()).isNotEqualTo("vat.customRange");
        assertThat(box(q, "13").vat()).isEqualByComparingTo(box(service.get(LocalDate.of(2026, 4, 1)), "13").vat());
        assertThat(box(q, "13").vat()).isEqualByComparingTo("175.00");
    }

    @Test
    void fromMustNotBeAfterTo() {
        assertThatThrownBy(() -> service.get(TO, FROM))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode()).isEqualTo("vat.rangeOrder"));
        assertThatThrownBy(() -> service.get(FROM, null))
                .isInstanceOf(BusinessRuleViolationException.class);
        assertThatThrownBy(() -> service.documents(TO, FROM, "9"))
                .isInstanceOf(BusinessRuleViolationException.class);
    }
}
