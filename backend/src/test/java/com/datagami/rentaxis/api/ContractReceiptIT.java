package com.datagami.rentaxis.api;

import com.datagami.rentaxis.testsupport.ContractStep;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.CrossTenantHttp;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Plan A6: {@code GET /api/v1/cheques/lease/{id}/contract-receipt} — every instrument
 * handed over when the contract was posted, on one receipt as a table, with the
 * total; the renewal's own set for a renewal; staff only, within their scope.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ContractReceiptIT extends AbstractPostgresIT {

    @LocalServerPort int port;

    @Autowired LeaseService leaseService;
    @Autowired LeasePostingService posting;
    @Autowired LeaseRenewalService renewal;
    @Autowired ChequeGenerationService generation;
    @Autowired ChequeService chequeService;
    @Autowired ChequeRepository chequeRepo;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;
    @Autowired TransactionTemplate tx;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2026, 1, 5);
    private static final LocalDate START = LocalDate.of(2026, 2, 1);
    private static final LocalDate END = LocalDate.of(2027, 1, 31);

    private LeaseTestFixtures fixtures;
    private UUID leaseId;
    private List<Cheque> register;
    private User accountant;

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
        leaseId = fixtures.postedLease(CONTRACT_DATE, START, END,
                List.of(line("RENT", "51000")), 4, "300040").lease().getId();
        register = rows(leaseId);
        accountant = user(UserRole.ACCOUNTANT);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @Test
    void listsEveryHandedOverChequeOnOnePageWithTheTotalAndTheAmountInWords() throws Exception {
        ResponseEntity<byte[]> pdf = get(accountant, leaseId);

        assertThat(pdf.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pdf.getHeaders().getContentType().toString()).contains("application/pdf");
        assertThat(pdf.getHeaders().getFirst("Content-Disposition")).contains("contract-receipt-");
        assertThat(pages(pdf.getBody())).isEqualTo(1);
        String text = pdfText(pdf.getBody());
        assertThat(register).hasSize(4);
        for (Cheque c : register) assertThat(text).contains(c.getChequeNumber());
        assertThat(text).contains("RECEIPT").contains("Emirates NBD").contains("Cheque")
                .contains("51,000.00").contains("Total (4)")
                .contains("AED Fifty One Thousand Only")
                .contains(fixtures.renter().getNameEn())
                .contains("01/02/2026 – 31/01/2027");
    }

    /**
     * Review #494 items 2 and 8: a cleared cheque was handed over at signing and stays
     * listed; a transfer taken at the counter (CLEARED) on a later day than the signing
     * is a receipt of its own, not part of the set.
     */
    @Test
    void aCounterReceiptOnALaterDayIsNotPartOfTheSet() throws Exception {
        // The contract and its grid were posted yesterday: today is a later day.
        jdbc.update("update leases set posted_at = posted_at - interval '1 day' where id = ?", leaseId);
        jdbc.update("update cheques set created_at = created_at - interval '1 day' where lease_id = ?", leaseId);
        Cheque first = register.get(0);
        chequeService.deposit(first.getId(), ChequeActionRequest.on(first.getChequeDate()));
        chequeService.clear(first.getId(), ChequeActionRequest.on(first.getChequeDate().plusDays(2)));
        LocalDate today = LocalDate.now();
        var counter = chequeService.cashReceipt(leaseId, new ChequeRowInput(null, null, today, null, today, null, null, null,
                new BigDecimal("777.00"), "part payment", ChequeMode.TRANSFER));
        assertThat(counter.status()).isEqualTo(ChequeStatus.CLEARED);

        String text = pdfText(get(accountant, leaseId).getBody());

        assertThat(text).contains(first.getChequeNumber()).contains("Total (4)").contains("51,000.00")
                .doesNotContain("777.00").doesNotContain("part payment");
    }

    /**
     * Review #494 items 1 and 2: a deposit taken at the counter on the signing day,
     * after Post, is part of the set; the words carry the fils of the total.
     */
    @Test
    void aCounterDepositOnTheSigningDayIsPartOfTheSetAndTheWordsCarryTheFils() throws Exception {
        LocalDate today = LocalDate.now();
        chequeService.cashReceipt(leaseId, new ChequeRowInput(null, null, today, null, today, null, null, null,
                new BigDecimal("500.25"), "Security deposit at counter", ChequeMode.CASH));

        String text = pdfText(get(accountant, leaseId).getBody());

        assertThat(text).contains("Security deposit at counter").contains("Cash").contains("Total (5)")
                .contains("51,500.25")
                .contains("AED Fifty One Thousand Five Hundred and Twenty Five Fils Only");
    }

    /** A renewal is its own contract: its receipt lists its own cheques, not the first term's. */
    @Test
    void aRenewalsReceiptListsTheRenewalsOwnSet() throws Exception {
        UUID successor = renewal.renew(leaseId, new RenewLeaseRequest(
                END.minusDays(14), END.plusDays(1), END.plusYears(1), null, false)).getId();
        fixtures.generateGrid(successor, 2, END.plusDays(1));
        posting.post(ContractStep.generated(successor));
        List<Cheque> renewed = rows(successor);

        String text = pdfText(get(accountant, successor).getBody());

        for (Cheque c : renewed) assertThat(text).contains(c.getChequeNumber());
        for (Cheque c : register) assertThat(text).doesNotContain(c.getChequeNumber());
        assertThat(text).contains("Total (" + renewed.size() + ")");
    }

    @Test
    void aDraftHasNoReceiptYet() {
        UUID draft = fixtures.draftLease(fixtures.createUnit(fixtures.property(), "D-" + UUID.randomUUID().toString().substring(0, 6)),
                fixtures.createRenter("Draft Tenant"), CONTRACT_DATE, START, END, List.of(line("RENT", "51000")));

        assertThat(get(accountant, draft).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    /** Staff only, within scope: the renter gets 403, a manager of another building 404. */
    @Test
    void theRenterIsRefusedAndAPropertyManagerOnlyGetsTheirBuildings() {
        User tenant = userRepo.findById(fixtures.renter().getUserId()).orElseThrow();
        assertThat(get(tenant, leaseId).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        User manager = user(UserRole.PROPERTY_MANAGER);
        assertThat(get(manager, leaseId).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        UserPropertyAssignment assignment = new UserPropertyAssignment();
        assignment.setUserId(manager.getId());
        assignment.setPropertyId(fixtures.property().getId());
        assignmentRepo.save(assignment);
        assertThat(get(manager, leaseId).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** Another organisation's accountant cannot reach our contract's receipt. */
    @Test
    void anotherOrganisationsAccountantCannotReachIt() {
        var http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        UUID tenantB = http.tenant("CRcpt-XT-");
        User outsider = http.user(tenantB, UserRole.ACCOUNTANT);
        TenantContextHolder.clear();

        assertThat(http.call(outsider, HttpMethod.GET, "/api/v1/cheques/lease/" + leaseId + "/contract-receipt", null)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ------------------------------------------------------------------

    private List<Cheque> rows(UUID lease) {
        return tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(lease));
    }

    private User user(UserRole role) {
        User u = new User();
        u.setEmail(role.name().toLowerCase() + "-" + UUID.randomUUID() + "@t.io");
        u.setName(role.name());
        u.setRole(role);
        u.setStatus(UserStatus.ACTIVE);
        u.setPasswordHash("x");
        u.setTenantId(fixtures.tenantId());
        return userRepo.save(u);
    }

    private ResponseEntity<byte[]> get(User caller, UUID lease) {
        return RestClient.builder().baseUrl("http://localhost:" + port).build()
                .get().uri("/api/v1/cheques/lease/" + lease + "/contract-receipt")
                .header("X-User-Id", caller.getId().toString())
                .header("X-User-Role", caller.getRole().name())
                .header("X-Tenant-Id", caller.getTenantId().toString())
                .header("X-User-Tenant-Id", caller.getTenantId().toString())
                .retrieve().onStatus(status -> true, (req, res) -> { })
                .toEntity(byte[].class);
    }

    private static String pdfText(byte[] pdf) throws java.io.IOException {
        try (org.apache.pdfbox.pdmodel.PDDocument d = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            return new org.apache.pdfbox.text.PDFTextStripper().getText(d);
        }
    }

    private static int pages(byte[] pdf) throws java.io.IOException {
        try (org.apache.pdfbox.pdmodel.PDDocument d = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            return d.getNumberOfPages();
        }
    }
}
