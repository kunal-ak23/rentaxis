package com.datagami.rentaxis.core.service.vat;

import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.lease.ChargeTypeDTO;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.dto.vat.TaxInvoiceDTO;
import com.datagami.rentaxis.api.dto.vat.VatTaxPointDTO;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.enums.ChequeRowKind;
import com.datagami.rentaxis.domain.entity.enums.TaxInvoiceKind;
import com.datagami.rentaxis.domain.entity.enums.VatTaxPointStatus;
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
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.linePeriod;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Client, 11 Dec 2026 (#3.1): the admin fee charged on a renewal or an extension carries
 * 5% VAT and gets a tax invoice — also on a residential contract, whose rent is exempt.
 * The Renewal Fee charge type now defaults to VAT on (new catalogues, and existing ones
 * still as seeded via changeset 216), so the lines below name no VAT flag of their own:
 * the charge type's default is what is under test.
 */
@SpringBootTest
class RenewalFeeVatIT extends AbstractPostgresIT {

    @Autowired LeaseRenewalService renewal;
    @Autowired LeasePostingService posting;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired VatTaxPointService vatTaxPoints;
    @Autowired TaxInvoiceService taxInvoices;
    @Autowired LeaseService leaseService;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired JdbcTemplate jdbc;

    private LeaseTestFixtures fixtures;

    private static final LocalDate CONTRACT = LocalDate.of(2026, 4, 20);
    private static final LocalDate START = LocalDate.of(2026, 5, 1);
    private static final LocalDate END = LocalDate.of(2027, 4, 30);
    private static final LocalDate NEXT_START = LocalDate.of(2027, 5, 1);
    private static final LocalDate NEXT_END = LocalDate.of(2028, 4, 30);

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

    /** A residential contract: 60,000 rent, VAT exempt, four cheques. */
    private UUID residentialLease() {
        return fixtures.postedLease(CONTRACT, START, END, List.of(line("RENT", "60000")), 4, null).lease().getId();
    }

    private ChargeTypeDTO type(String code) {
        return chargeTypeService.list(false).stream().filter(t -> t.code().equals(code)).findFirst().orElseThrow();
    }

    /** The posted tax points of a lease and the invoices they issued, after the job has run to {@code to}. */
    private List<VatTaxPointDTO> postedPoints(UUID leaseId, LocalDate to) {
        vatTaxPoints.runTo(to, false);
        return vatTaxPoints.scheduleFor(leaseId).stream()
                .filter(p -> p.status() == VatTaxPointStatus.POSTED).toList();
    }

    @Test
    void aNewCatalogueChargesVatOnTheRenewalFeeAndTheAdminFee() {
        assertThat(type("RENEWAL_FEE").vatApplicableDefault()).isTrue();
        assertThat(type("ADMIN_FEE").vatApplicableDefault()).isTrue();
    }

    @Test
    void aRenewalWithTheFeeOnAResidentialContractIssuesATaxInvoiceForTheFeeOnly() {
        UUID oldLease = residentialLease();

        UUID next = renewal.renew(oldLease, new RenewLeaseRequest(LocalDate.of(2027, 4, 15), NEXT_START, NEXT_END,
                null, true, null, null, List.of(line("RENEWAL_FEE", "1500")))).getId();
        assertThat(jdbc.queryForList("""
                select ct.code, l.vat_applicable from lease_lines l join charge_types ct on ct.id = l.charge_type_id
                 where l.lease_id = ? order by l.seq_no""", next))
                .extracting(r -> r.get("code"), r -> r.get("vat_applicable"))
                .containsExactly(org.assertj.core.groups.Tuple.tuple("RENT", false),
                        org.assertj.core.groups.Tuple.tuple("RENEWAL_FEE", true));

        List<ChequeDTO> grid = fixtures.generateGrid(next, 4, NEXT_START);
        assertThat(grid.stream().map(ChequeDTO::amount).reduce(BigDecimal.ZERO, BigDecimal::add))
                .as("60,000 rent + 1,500 fee + 75 VAT").isEqualByComparingTo("61575.00");
        posting.post(next);

        List<VatTaxPointDTO> points = postedPoints(next, NEXT_END);
        assertThat(points).as("one tax point, the fee's; the exempt rent has none").singleElement().satisfies(p -> {
            assertThat(p.taxableAmount()).isEqualByComparingTo("1500.00");
            assertThat(p.vatAmount()).isEqualByComparingTo("75.00");
            assertThat(p.journalNumber()).startsWith("VTP-");
            assertThat(p.invoiceNumber()).startsWith("TI-");
        });
        TaxInvoiceDTO inv = taxInvoices.forLease(next).stream()
                .filter(i -> i.invoiceNumber().equals(points.get(0).invoiceNumber())).findFirst().orElseThrow();
        assertThat(inv.kind()).isEqualTo(TaxInvoiceKind.TAX_INVOICE);
        assertThat(inv.taxableAmount()).isEqualByComparingTo("1500.00");
        assertThat(inv.vatAmount()).isEqualByComparingTo("75.00");
        assertThat(inv.totalAmount()).isEqualByComparingTo("1575.00");
        assertThat(jdbc.queryForObject("select supplier_trn from tax_invoices where invoice_number = ? and lease_id = ?",
                String.class, inv.invoiceNumber(), next)).isEqualTo(LeaseTestFixtures.FIXTURE_TRN);
    }

    @Test
    void anExtensionWithTheFeeOnAResidentialContractIssuesATaxInvoiceForTheFeeOnly() {
        UUID leaseId = residentialLease();
        LocalDate extStart = END.plusDays(1);
        LocalDate extEnd = LocalDate.of(2027, 7, 31);

        renewal.extend(leaseId, new ExtendLeaseRequest(extEnd, LocalDate.of(2027, 4, 15),
                List.of(linePeriod("RENT", "15000", extStart, extEnd), line("RENEWAL_FEE", "1500")),
                List.of(kind(LeaseTestFixtures.chequeRow("15000", extStart), ChequeRowKind.RENT),
                        kind(LeaseTestFixtures.chequeRow("1575", extStart), ChequeRowKind.FEE))));

        List<VatTaxPointDTO> points = postedPoints(leaseId, extEnd);
        assertThat(points).as("the extension's fee is the lease's only VAT").singleElement().satisfies(p -> {
            assertThat(p.taxPointDate()).isEqualTo(extStart);
            assertThat(p.taxableAmount()).isEqualByComparingTo("1500.00");
            assertThat(p.vatAmount()).isEqualByComparingTo("75.00");
            assertThat(p.invoiceNumber()).startsWith("TI-");
        });
        assertThat(taxInvoices.forLease(leaseId)).singleElement().satisfies(inv -> {
            assertThat(inv.taxableAmount()).isEqualByComparingTo("1500.00");
            assertThat(inv.vatAmount()).isEqualByComparingTo("75.00");
        });
    }

    private static ChequeRowInput kind(ChequeRowInput r, ChequeRowKind kind) {
        return new ChequeRowInput(r.id(), r.seqNo(), r.postingDate(), r.chequeNumber(), r.chequeDate(), r.payeeBank(),
                r.payerName(), r.debitAccountId(), r.amount(), r.narration(), r.mode(), r.vatAmount(), kind,
                r.draweeAccountNo(), r.routingNumber());
    }

    // ---- changeset 216: existing catalogues ---------------------------------------------

    /** A changeSet's UPDATE, read from the file Liquibase runs. */
    @SuppressWarnings("unchecked")
    private static String changeSetSql(String id) {
        try (var in = RenewalFeeVatIT.class.getResourceAsStream(
                "/db/changelog/changesets/216-contract-defaults-and-renewal-fee-vat.yaml")) {
            Map<String, Object> doc = new org.yaml.snakeyaml.Yaml().load(in);
            for (Map<String, Object> entry : (List<Map<String, Object>>) doc.get("databaseChangeLog")) {
                var changeSet = (Map<String, Object>) entry.get("changeSet");
                if (!id.equals(changeSet.get("id"))) continue;
                for (Map<String, Object> change : (List<Map<String, Object>>) changeSet.get("changes")) {
                    if (change.containsKey("sql")) return (String) ((Map<String, Object>) change.get("sql")).get("sql");
                }
            }
            throw new IllegalStateException("no " + id + " sql");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private boolean vat(UUID tenantId, String code) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select vat_applicable_default from charge_types where tenant_id = ? and code = ?",
                Boolean.class, tenantId, code));
    }

    private void customise(UUID tenantId, String code, String set) {
        jdbc.update("update charge_types set " + set + " where tenant_id = ? and code = ?", tenantId, code);
    }

    /** A catalogue as an organisation had it before 216: the seeded fees with VAT off. */
    private UUID catalogueBefore216() {
        UUID tenantId = fixtures.newTenant();
        TenantContextHolder.setTenantId(tenantId);
        chargeTypeService.seedDefaults();
        jdbc.update("""
                update charge_types set vat_applicable_default = false
                 where tenant_id = ? and code in ('RENEWAL_FEE', 'ADMIN_FEE')""", tenantId);
        return tenantId;
    }

    /**
     * Runs one 216 changeSet on fresh catalogues: one untouched, the others each customised
     * in one column. Only the untouched one is turned on, the other fee is left alone, and a
     * re-run changes nothing. The statement runs on this test's catalogues only (the test
     * database is shared: other tests' catalogues are not this test's to change).
     */
    private void turnsOnOnlyWhereStillAsSeeded(String changeSetId, String code, String otherCode,
                                               List<String> customisations) {
        UUID untouched = catalogueBefore216();
        List<UUID> customised = new java.util.ArrayList<>();
        for (String set : customisations) {
            UUID t = catalogueBefore216();
            customise(t, code, set);
            customised.add(t);
        }
        List<UUID> all = new java.util.ArrayList<>(customised);
        all.add(0, untouched);
        String scoped = changeSetSql(changeSetId) + " AND tenant_id IN ("
                + String.join(", ", java.util.Collections.nCopies(all.size(), "?")) + ")";

        int changed = jdbc.update(scoped, all.toArray());

        assertThat(changed).isEqualTo(1);
        assertThat(vat(untouched, code)).isTrue();
        for (int i = 0; i < customised.size(); i++) {
            assertThat(vat(customised.get(i), code))
                    .as("customised (%s): left as the organisation set it", customisations.get(i)).isFalse();
        }
        assertThat(vat(untouched, otherCode)).as("the other fee is another changeSet's").isFalse();
        assertThat(jdbc.update(scoped, all.toArray())).as("a re-run").isZero();
    }

    @Test
    void changeset216TurnsTheRenewalFeeOnOnlyWhereTheCatalogueIsStillAsSeeded() {
        turnsOnOnlyWhereStillAsSeeded("216-renewal-fee-vat-default", "RENEWAL_FEE", "ADMIN_FEE", List.of(
                "name_en = 'Renewal charges'",
                "name_ar = 'رسوم'",
                "active = false",
                "display_order = 99",
                "role = 'RENTAL_INCOME'",
                "behaviour = 'RENT'",
                "recognition = 'RENT_LIKE'"));
    }

    @Test
    void changeset216TurnsTheAdminFeeOnOnlyWhereTheCatalogueIsStillAsSeeded() {
        turnsOnOnlyWhereStillAsSeeded("216-admin-fee-vat-default", "ADMIN_FEE", "RENEWAL_FEE", List.of(
                "name_en = 'Processing fee'",
                "name_ar = 'رسوم'",
                "active = false",
                "display_order = 99",
                "role = 'RENTAL_INCOME'",
                "behaviour = 'RENT'",
                "recognition = 'RENT_LIKE'"));
    }
}
