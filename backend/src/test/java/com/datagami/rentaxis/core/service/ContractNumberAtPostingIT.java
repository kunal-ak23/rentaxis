package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.testsupport.ContractStep;

import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseDocument;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.DocumentType;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseDocumentRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.ChangesetSql;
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
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Owner, 1 Dec: a contract posted straight from draft, without "Generate contract",
 * had no contract number — its signed copy printed "—", its contract receipt
 * "RS/3B880D46" and the lease page nothing. Posting numbers it now; the per-organisation
 * numbering is serialised; changeset 199 numbers the leases already posted; signed
 * copies saved without a number are re-rendered with it only when nothing else differs.
 */
@SpringBootTest
class ContractNumberAtPostingIT extends AbstractPostgresIT {

    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired LeasePostingService posting;
    @Autowired ContractGenerationService contracts;
    @Autowired ContractReceiptService contractReceipts;
    @Autowired LeaseRepository leaseRepo;
    @Autowired LeaseDocumentRepository documents;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    private LeaseTestFixtures fx;

    private static final LocalDate CONTRACT = LocalDate.of(2026, 4, 20);
    private static final LocalDate START = LocalDate.of(2026, 5, 1);
    private static final LocalDate END = LocalDate.of(2027, 4, 30);

    @BeforeEach
    void setUp() {
        fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService, accountService,
                propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, posting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    private UUID postWithoutGenerating() {
        return fx.postedLease(CONTRACT, START, END, List.of(line("RENT", "120000")), 4, null).lease().getId();
    }

    private Long number(UUID leaseId) {
        return jdbc.queryForObject("select contract_number from leases where id = ?", Long.class, leaseId);
    }

    private List<LeaseDocument> signedCopies(UUID leaseId) {
        return documents.findByLeaseId(leaseId).stream().filter(d -> d.getType() == DocumentType.CONTRACT).toList();
    }

    private static String text(byte[] pdf) {
        return ContractGenerationService.pdfText(pdf).replaceAll("\\s+", " ");
    }

    @Test
    void postingADraftThatWasNeverGeneratedNumbersItAndEverythingPrintsTheNumber() {
        UUID first = postWithoutGenerating();
        assertThat(number(first)).isEqualTo(1L);

        // The lease page (and every list built from LeaseDTO) shows "<code>/<n>".
        String code = fx.property().getCode();
        assertThat(leaseService.getLeaseById(first).getDisplayContractNumber()).isEqualTo(code + "/1");

        // The contract receipt: "RS/<code>/1", not a short id of the lease.
        byte[] receipt = tx.execute(s -> contractReceipts.receipt(first).pdf());
        String receiptText = text(receipt);
        assertThat(receiptText).contains("RS/" + code + "/1")
                .doesNotContain(first.toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT));

        // The signed copy saved after the post carries the number, in its name and on the page.
        List<LeaseDocument> signed = signedCopies(first);
        assertThat(signed).hasSize(1);
        assertThat(signed.get(0).getDocumentUrl()).contains("RA-1-signed-");
        String contractText = text(tx.execute(s -> contracts.currentContractPdf(first)));
        assertThat(contractText).containsPattern("Contract No\\. ?: ?1 ").doesNotContain("Contract No. : —");

        // The next contract in the organisation follows on; a cut-over / import post is numbered too.
        Unit second = fx.createUnit(fx.property(), "102");
        Renter other = fx.createRenter("Second Renter");
        UUID next = fx.postedLease(second, other, CONTRACT, START, END, List.of(line("RENT", "90000")), 4, null)
                .lease().getId();
        assertThat(number(next)).isEqualTo(2L);
        Unit third = fx.createUnit(fx.property(), "103");
        UUID importDraft = fx.draftLease(third, fx.createRenter("Third Renter"), CONTRACT, START, END,
                List.of(line("RENT", "60000")));
        var grid = fx.unnumberedGrid(importDraft, 4, START);
        UUID imported = posting.postForPortfolioImport(importDraft,
                grid.stream().map(com.datagami.rentaxis.api.dto.cheque.ChequeDTO::id)
                        .collect(java.util.stream.Collectors.toSet())).lease().getId();
        assertThat(number(imported)).isEqualTo(3L);
    }

    /**
     * Max + 1 under the organisation's advisory lock: the second numbering waits for the
     * first transaction to commit and then reads its number. Without the lock both read
     * the same max and the second fails on uq_lease_contract_number_per_org.
     */
    @Test
    void twoContractsNumberedAtOnceInOneOrganisationGetConsecutiveNumbers() throws Exception {
        UUID tenant = fx.tenantId();
        UUID a = fx.draftLease(CONTRACT, START, END, List.of(line("RENT", "120000")));
        Unit unitB = fx.createUnit(fx.property(), "104");
        UUID b = fx.draftLease(unitB, fx.createRenter("Other Renter"), CONTRACT, START, END, List.of(line("RENT", "90000")));

        CountDownLatch firstNumbered = new CountDownLatch(1);
        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> {
            TenantContextHolder.setTenantId(tenant);
            try {
                tx.executeWithoutResult(s -> {
                    Lease lease = leaseRepo.findById(a).orElseThrow();
                    contracts.assignContractNumberIfNull(lease);
                    leaseRepo.saveAndFlush(lease);
                    firstNumbered.countDown();
                    try {
                        Thread.sleep(1500); // hold the transaction (and the lock) open
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            } finally {
                TenantContextHolder.clear();
            }
        });
        assertThat(firstNumbered.await(20, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Void> second = CompletableFuture.runAsync(() -> {
            TenantContextHolder.setTenantId(tenant);
            try {
                tx.executeWithoutResult(s -> {
                    Lease lease = leaseRepo.findById(b).orElseThrow();
                    contracts.assignContractNumberIfNull(lease);
                    leaseRepo.saveAndFlush(lease);
                });
            } finally {
                TenantContextHolder.clear();
            }
        });
        first.get(30, TimeUnit.SECONDS);
        second.get(30, TimeUnit.SECONDS);

        assertThat(number(a)).isEqualTo(1L);
        assertThat(number(b)).isEqualTo(2L);
    }

    /** Two posts in one organisation at the same moment both succeed, with distinct numbers. */
    @Test
    void twoPostsAtOnceInOneOrganisationBothSucceed() throws Exception {
        UUID tenant = fx.tenantId();
        UUID a = fx.draftLease(CONTRACT, START, END, List.of(line("RENT", "120000")));
        fx.generateGrid(a, 4, START);
        Unit unitB = fx.createUnit(fx.property(), "105");
        UUID b = fx.draftLease(unitB, fx.createRenter("Other Renter"), CONTRACT, START, END, List.of(line("RENT", "90000")));
        fx.generateGrid(b, 4, START);

        CountDownLatch go = new CountDownLatch(1);
        List<CompletableFuture<Void>> posts = java.util.stream.Stream.of(a, b).map(id -> CompletableFuture.runAsync(() -> {
            TenantContextHolder.setTenantId(tenant);
            LeaseTestFixtures.authenticateAsTenantAdmin();
            try {
                go.await();
                posting.post(ContractStep.generated(id));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                TenantContextHolder.clear();
                LeaseTestFixtures.clearAuth();
            }
        })).toList();
        go.countDown();
        for (CompletableFuture<Void> p : posts) p.get(60, TimeUnit.SECONDS);

        assertThat(List.of(number(a), number(b))).containsExactlyInAnyOrder(1L, 2L);
    }

    /** A signed copy saved before posting numbered the contract: "—" on the page, the lease id in the name. */
    private LeaseDocument savedWithoutNumber(UUID leaseId) {
        jdbc.update("delete from lease_documents where lease_id = ?", leaseId);
        jdbc.update("update leases set contract_number = null where id = ?", leaseId);
        contracts.saveSignedContract(leaseId);
        List<LeaseDocument> signed = signedCopies(leaseId);
        assertThat(signed).hasSize(1);
        assertThat(signed.get(0).getDocumentUrl()).contains("RA-" + leaseId + "-signed-");
        return signed.get(0);
    }

    @Test
    void aSignedCopySavedWithoutANumberIsReRenderedWithItWhenOnlyTheNumberDiffers() {
        UUID lease = postWithoutGenerating();
        LeaseDocument before = savedWithoutNumber(lease);
        String oldText = text(tx.execute(s -> contracts.currentContractPdf(lease)));
        assertThat(oldText).containsPattern("Contract No\\. ?: ?— ");
        jdbc.update("update leases set contract_number = 7 where id = ?", lease); // what changeset 199 gives it

        assertThat(contracts.renumberUnnumberedSnapshot(lease))
                .isEqualTo(ContractGenerationService.SnapshotRenumber.RENUMBERED);

        LeaseDocument after = signedCopies(lease).get(0);
        assertThat(after.getId()).isEqualTo(before.getId());           // the same record, same date
        assertThat(after.getCreatedAt()).isEqualTo(before.getCreatedAt());
        assertThat(after.getDocumentUrl()).contains("RA-7-signed-");
        String newText = text(tx.execute(s -> contracts.currentContractPdf(lease)));
        // Word for word the same document, the print time included, except "—" became "7".
        String[] was = oldText.trim().split(" ");
        String[] now = newText.trim().split(" ");
        assertThat(now).hasSameSizeAs(was);
        int changed = 0;
        for (int i = 0; i < was.length; i++) {
            if (!was[i].equals(now[i])) {
                assertThat(was[i]).contains("—");
                assertThat(now[i]).isEqualTo(was[i].replace("—", "7"));
                changed++;
            }
        }
        assertThat(changed).isPositive();

        // Done once: the renumbered copy no longer matches.
        assertThat(contracts.renumberUnnumberedSnapshot(lease))
                .isEqualTo(ContractGenerationService.SnapshotRenumber.NOT_NEEDED);
    }

    @Test
    void aSignedCopyIsKeptWhenTheContractChangedSinceItWasSigned() {
        UUID lease = postWithoutGenerating();
        LeaseDocument before = savedWithoutNumber(lease);
        jdbc.update("update leases set contract_number = 8 where id = ?", lease);
        jdbc.update("update renters set name_en = 'Renamed Renter' where id = ?", fx.renter().getId());

        assertThat(contracts.renumberUnnumberedSnapshot(lease))
                .isEqualTo(ContractGenerationService.SnapshotRenumber.KEPT);
        assertThat(signedCopies(lease).get(0).getDocumentUrl()).isEqualTo(before.getDocumentUrl());
    }

    @Test
    void aSignedCopyThatCarriesANumberIsNeverTouched() {
        UUID lease = postWithoutGenerating();
        String url = signedCopies(lease).get(0).getDocumentUrl();
        assertThat(contracts.renumberUnnumberedSnapshot(lease))
                .isEqualTo(ContractGenerationService.SnapshotRenumber.NOT_NEEDED);
        assertThat(signedCopies(lease).get(0).getDocumentUrl()).isEqualTo(url);
    }

    // ------------------------------------------------------------------
    // Changeset 199: the leases already past draft without a number
    // ------------------------------------------------------------------

    private UUID rawLease(UUID tenantId, String status, String postedAt, Long number, String contractDate) {
        UUID property = UUID.randomUUID(), unit = UUID.randomUUID(), renter = UUID.randomUUID(), lease = UUID.randomUUID();
        jdbc.update("INSERT INTO properties (id, tenant_id, name_en, emirate) VALUES (?,?,?,?)",
                property, tenantId, "P-" + property, "DUBAI");
        jdbc.update("INSERT INTO units (id, tenant_id, property_id, unit_number) VALUES (?,?,?,?)",
                unit, tenantId, property, "U-" + unit);
        jdbc.update("INSERT INTO renters (id, tenant_id, name_en) VALUES (?,?,?)", renter, tenantId, "R-" + renter);
        jdbc.update("INSERT INTO leases (id, tenant_id, unit_id, renter_id, start_date, end_date, status,"
                        + " rent_amount, deposit_amount, contract_number, posted_at, contract_date)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,cast(? as timestamp),cast(? as date))",
                lease, tenantId, unit, renter, START, END, status, new BigDecimal("1200.00"), BigDecimal.ZERO,
                number, postedAt, contractDate);
        return lease;
    }

    private UUID rawOrg() {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into landlord_org (id, name, slug, status) values (?, ?, ?, 'ACTIVE')",
                id, "Backfill " + id, "backfill-" + id);
        return id;
    }

    @Test
    void theBackfillNumbersLeasesPastDraftAfterEachOrganisationsMaxInPostingOrder() {
        tx.executeWithoutResult(status -> {
            UUID x = rawOrg(), y = rawOrg();
            UUID xNumbered = rawLease(x, "ACTIVE", "2026-01-05 10:00", 4L, "2026-01-01");
            UUID xLater = rawLease(x, "ACTIVE", "2026-11-28 09:00", null, "2026-11-01");
            UUID xEarlier = rawLease(x, "TERMINATED", "2026-11-27 09:00", null, "2026-11-01");
            UUID xLegacy = rawLease(x, "EXPIRED", null, null, "2025-01-01");       // past draft, never posted
            UUID xDraft = rawLease(x, "DRAFT", null, null, "2026-11-01");
            UUID xPending = rawLease(x, "PENDING_SIGNATURE", null, null, "2026-11-01");
            UUID xGenerated = rawLease(x, "PENDING_SIGNATURE", null, 9L, "2026-11-01"); // max is 9, not 4
            UUID yOnly = rawLease(y, "ACTIVE", "2026-11-29 09:00", null, "2026-11-01");

            ChangesetSql.of("199-contract-number-backfill.yaml").forEach(jdbc::execute);

            assertThat(number(xNumbered)).isEqualTo(4L);
            assertThat(number(xGenerated)).isEqualTo(9L);
            assertThat(number(xEarlier)).isEqualTo(10L);
            assertThat(number(xLater)).isEqualTo(11L);
            assertThat(number(xLegacy)).isEqualTo(12L);   // unposted ones after the posted ones
            assertThat(number(xDraft)).isNull();
            assertThat(number(xPending)).isNull();
            assertThat(number(yOnly)).isEqualTo(1L);      // per organisation

            // A second run changes nothing.
            ChangesetSql.of("199-contract-number-backfill.yaml").forEach(jdbc::execute);
            assertThat(Arrays.asList(number(xEarlier), number(xLater), number(xLegacy), number(yOnly)))
                    .containsExactly(10L, 11L, 12L, 1L);
            status.setRollbackOnly();
        });
    }
}
