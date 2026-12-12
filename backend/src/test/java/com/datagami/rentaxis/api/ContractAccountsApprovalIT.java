package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import com.datagami.rentaxis.testsupport.TestIdentities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Accounts approval before posting (client answer #2, changeset 218) over HTTP: submit, the
 * queue, return with a reason, resubmit, approve = post; the org switch on and off; the frozen
 * contract while it is with accounts; roles, property-manager scope, organisation isolation;
 * and the import door that is not gated.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ContractAccountsApprovalIT extends AbstractPostgresIT {

    private static final LocalDate CONTRACT = LocalDate.of(2026, 9, 16);
    private static final LocalDate START = LocalDate.of(2026, 10, 1);
    private static final LocalDate END = LocalDate.of(2027, 9, 30);

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService generation;
    @Autowired LeasePostingService posting;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired com.datagami.rentaxis.domain.repository.LeaseRepository leaseRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;

    private LeaseTestFixtures fx;
    private UUID tenantId;
    private UUID otherTenantId;
    /** Draft with a full, numbered grid, on the managed property. */
    private UUID ready;
    /** A second ready draft on the managed property (queue order). */
    private UUID ready2;
    /** Draft with no cheque grid. */
    private UUID noGrid;
    /** Ready draft on a property the manager is not assigned to. */
    private UUID otherBuilding;
    /** Ready draft in another organisation. */
    private UUID foreign;

    private UUID admin;
    private UUID manager;
    private UUID accountant;
    private UUID otherAdmin;

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
    }

    private UUID readyDraft(LeaseTestFixtures f, Unit unit, String rent) {
        UUID id = f.draftLease(unit, f.renter(), CONTRACT, START, END, List.of(line("RENT", rent)));
        f.generateGrid(id, 4, START);
        return id;
    }

    @BeforeEach
    void setUp() {
        LeaseTestFixtures a = fixtures();
        fx = a;
        tenantId = a.tenantId();
        ready = readyDraft(a, a.unit(), "48000");
        ready2 = readyDraft(a, a.createUnit(a.property(), "R2-" + UUID.randomUUID().toString().substring(0, 6)), "36000");
        noGrid = a.draftLease(a.createUnit(a.property(), "NG-" + UUID.randomUUID().toString().substring(0, 6)),
                a.renter(), CONTRACT, START, END, List.of(line("RENT", "30000")));
        Property second = a.createProperty("APB");
        otherBuilding = readyDraft(a, a.createUnit(second, "OB-" + UUID.randomUUID().toString().substring(0, 6)), "60000");

        LeaseTestFixtures b = fixtures();
        otherTenantId = b.tenantId();
        foreign = readyDraft(b, b.unit(), "48000");

        admin = TestIdentities.user(userRepo, UserRole.TENANT_ADMIN, tenantId);
        manager = TestIdentities.user(userRepo, UserRole.PROPERTY_MANAGER, tenantId);
        accountant = TestIdentities.user(userRepo, UserRole.ACCOUNTANT, tenantId);
        otherAdmin = TestIdentities.user(userRepo, UserRole.TENANT_ADMIN, otherTenantId);

        UserPropertyAssignment assignment = new UserPropertyAssignment();
        assignment.setUserId(manager);
        assignment.setPropertyId(a.property().getId());
        assignmentRepo.save(assignment);

        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ── HTTP helpers ─────────────────────────────────────────────────────────────

    private ResponseEntity<Map> call(UUID userId, UserRole role, UUID tenant, HttpMethod method, String path, Object body) {
        RestClient.RequestBodySpec spec = RestClient.builder().baseUrl("http://localhost:" + port).build()
                .method(method).uri(path)
                .header("X-User-Id", userId.toString())
                .header("X-User-Role", role.name())
                .header("X-Tenant-Id", tenant.toString())
                .header("X-User-Tenant-Id", tenant.toString());
        if (body != null) spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        return spec.retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(Map.class);
    }

    private ResponseEntity<Map> call(UUID userId, UserRole role, HttpMethod method, String path, Object body) {
        return call(userId, role, tenantId, method, path, body);
    }

    private ResponseEntity<Map> submit(UUID userId, UserRole role, UUID leaseId) {
        return call(userId, role, HttpMethod.POST, "/api/v1/leases/" + leaseId + "/accounts/submit", Map.of());
    }

    private ResponseEntity<Map> returnIt(UUID userId, UserRole role, UUID leaseId, String reason) {
        Map<String, Object> body = new HashMap<>();
        body.put("reason", reason);
        return call(userId, role, HttpMethod.POST, "/api/v1/leases/" + leaseId + "/accounts/return", body);
    }

    private ResponseEntity<Map> post(UUID userId, UserRole role, UUID leaseId) {
        return call(userId, role, HttpMethod.POST, "/api/v1/leases/" + leaseId + "/post", Map.of());
    }

    private Map<?, ?> review(UUID leaseId) {
        ResponseEntity<Map> r = call(admin, UserRole.TENANT_ADMIN, HttpMethod.GET, "/api/v1/leases/" + leaseId + "/accounts-review", null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    private void setApproval(boolean on) {
        ResponseEntity<Map> r = call(admin, UserRole.TENANT_ADMIN, HttpMethod.PUT, "/api/v1/settings/org/contract-approval",
                Map.of("enabled", on));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("enabled")).isEqualTo(on);
    }

    private String status(UUID leaseId) {
        return jdbc.queryForObject("select status from leases where id = ?", String.class, leaseId);
    }

    private long journals(UUID leaseId) {
        return jdbc.queryForObject("select count(*) from journal_entries where lease_id = ?", Long.class, leaseId);
    }

    private static Object code(ResponseEntity<Map> r) {
        return r.getBody() == null ? null : r.getBody().get("code");
    }

    // ── the switch ───────────────────────────────────────────────────────────────

    @Test
    void theSwitchIsOnByDefaultAndOnlyAdminsChangeIt() {
        ResponseEntity<Map> got = call(manager, UserRole.PROPERTY_MANAGER, HttpMethod.GET, "/api/v1/settings/org/contract-approval", null);
        assertThat(got.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(got.getBody().get("enabled")).isEqualTo(true);
        assertThat(call(accountant, UserRole.ACCOUNTANT, HttpMethod.PUT, "/api/v1/settings/org/contract-approval",
                Map.of("enabled", false)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(got.getBody().get("changedAt")).isNull();
        setApproval(false);
        // Review #536 r1: the switch's audit, who and when.
        Map<?, ?> after = call(accountant, UserRole.ACCOUNTANT, HttpMethod.GET, "/api/v1/settings/org/contract-approval", null).getBody();
        assertThat(after.get("enabled")).isEqualTo(false);
        assertThat(after.get("changedAt")).isNotNull();
        assertThat(after.get("changedByName")).isNotNull();
        assertThat(jdbc.queryForObject("select contracts_approval_changed_by from org_settings where tenant_id = ?", UUID.class, tenantId))
                .isEqualTo(admin);
        // Another organisation's switch is its own.
        assertThat(call(otherAdmin, UserRole.TENANT_ADMIN, otherTenantId, HttpMethod.GET,
                "/api/v1/settings/org/contract-approval", null).getBody().get("enabled")).isEqualTo(true);
    }

    @Test
    void withTheSwitchOnAContractNotSubmittedIsRefusedAndNothingIsWritten() {
        ResponseEntity<Map> refused = post(accountant, UserRole.ACCOUNTANT, ready);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(code(refused)).isEqualTo("CONTRACT_NOT_SUBMITTED");
        assertThat(status(ready)).isEqualTo("DRAFT");
        assertThat(journals(ready)).isZero();

        // The Post dialog's dry run says so first, rather than "ready to post".
        ResponseEntity<Map> dry = call(accountant, UserRole.ACCOUNTANT, HttpMethod.POST, "/api/v1/leases/" + ready + "/post?dryRun=true", null);
        assertThat(dry.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dry.getBody().get("ok")).isEqualTo(false);
        assertThat(((List<?>) dry.getBody().get("errors")).get(0).toString()).contains("not been submitted to accounts");

        // An admin is refused too: the gate is the contract's state, not the role.
        assertThat(code(post(admin, UserRole.TENANT_ADMIN, ready))).isEqualTo("CONTRACT_NOT_SUBMITTED");
    }

    @Test
    void withTheSwitchOffTheContractPostsAsBefore() {
        setApproval(false);
        ResponseEntity<Map> dry = call(accountant, UserRole.ACCOUNTANT, HttpMethod.POST, "/api/v1/leases/" + ready + "/post?dryRun=true", null);
        assertThat(dry.getBody().get("ok")).isEqualTo(true);
        ResponseEntity<Map> posted = post(accountant, UserRole.ACCOUNTANT, ready);
        assertThat(posted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(ready)).isEqualTo("ACTIVE");
        assertThat(journals(ready)).isPositive();
        // Not submitted, so nobody approved it as such.
        assertThat(review(ready).get("approvedAt")).isNull();
    }

    // ── the state machine ────────────────────────────────────────────────────────

    @Test
    void submitReturnResubmitApprove() {
        // Leasing (the building's manager) submits; the contract is waiting for accounts.
        ResponseEntity<Map> submitted = submit(manager, UserRole.PROPERTY_MANAGER, ready);
        assertThat(submitted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(submitted.getBody().get("waitingForAccounts")).isEqualTo(true);
        assertThat(submitted.getBody().get("submittedAt")).isNotNull();
        assertThat(submitted.getBody().get("submittedByName")).isNotNull();
        assertThat(status(ready)).isEqualTo("DRAFT");
        assertThat(journals(ready)).isZero();
        assertThat(code(submit(manager, UserRole.PROPERTY_MANAGER, ready))).isEqualTo("CONTRACT_ALREADY_SUBMITTED");

        // The list row says so (staff-only field).
        ResponseEntity<Map> row = call(accountant, UserRole.ACCOUNTANT, HttpMethod.GET, "/api/v1/leases/" + ready, null);
        assertThat(row.getBody().get("waitingForAccounts")).isEqualTo(true);

        // Frozen while with accounts: the grid, its numbers and the rent-free periods.
        ResponseEntity<Map> regen = call(manager, UserRole.PROPERTY_MANAGER, HttpMethod.POST, "/api/v1/leases/" + ready + "/cheques/generate",
                Map.of("installments", 2, "firstDueDate", START.toString()));
        assertThat(code(regen)).isEqualTo("CONTRACT_WITH_ACCOUNTS");
        ResponseEntity<Map> numbers = call(manager, UserRole.PROPERTY_MANAGER, HttpMethod.POST, "/api/v1/leases/" + ready + "/cheques/numbers",
                Map.of("startingNumber", "700001", "routingNumber", LeaseTestFixtures.ROUTING, "accountNo", LeaseTestFixtures.ACCOUNT));
        assertThat(code(numbers)).isEqualTo("CONTRACT_WITH_ACCOUNTS");
        ResponseEntity<Map> rentFree = call(admin, UserRole.TENANT_ADMIN, HttpMethod.PUT, "/api/v1/leases/" + ready + "/rent-free-periods", List.of());
        assertThat(code(rentFree)).isEqualTo("CONTRACT_WITH_ACCOUNTS");
        // Review #536 r1 I1: a scan's bulk-attach rewriting a draft row (number, date, bank) is a grid write too.
        UUID row1 = jdbc.queryForObject("select id from cheques where lease_id = ? order by seq_no limit 1", UUID.class, ready);
        jdbc.update("update cheques set image_blob_path = 'it/scan-1.jpg', image_url = 'https://x/it/scan-1.jpg' where id = ?", row1);
        Map<String, Object> item = new HashMap<>();
        item.put("chequeId", row1.toString());
        item.put("chequeNumber", "999123");
        item.put("chequeDate", "2026-12-25");
        item.put("bankName", "Other Bank");
        item.put("imageUrl", "https://x/it/scan-1.jpg");
        item.put("imageBlobPath", "it/scan-1.jpg");
        item.put("imageUploadedAt", "2026-12-12T10:00:00Z");
        String numberBefore = jdbc.queryForObject("select cheque_number from cheques where id = ?", String.class, row1);
        ResponseEntity<Map> attach = call(manager, UserRole.PROPERTY_MANAGER, HttpMethod.POST,
                "/api/v1/leases/" + ready + "/cheques/bulk-attach", Map.of("items", List.of(item)));
        assertThat(code(attach)).as(String.valueOf(attach.getBody())).isEqualTo("CONTRACT_WITH_ACCOUNTS");
        assertThat(jdbc.queryForObject("select cheque_number from cheques where id = ?", String.class, row1)).isEqualTo(numberBefore);
        // Review #536 r1 M1: nor is a waiting draft deleted; accounts return it first.
        ResponseEntity<Map> deleted = call(admin, UserRole.TENANT_ADMIN, HttpMethod.DELETE, "/api/v1/leases/" + ready, null);
        assertThat(code(deleted)).isEqualTo("CONTRACT_WITH_ACCOUNTS");
        assertThat(status(ready)).isEqualTo("DRAFT");

        // Accounts return it: a reason is required; leasing is not accounts.
        assertThat(returnIt(manager, UserRole.PROPERTY_MANAGER, ready, "no").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(code(returnIt(accountant, UserRole.ACCOUNTANT, ready, "  "))).isEqualTo("CONTRACT_RETURN_REASON_REQUIRED");
        ResponseEntity<Map> returned = returnIt(accountant, UserRole.ACCOUNTANT, ready, "Cheque 3 is dated a Sunday");
        assertThat(returned.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(returned.getBody().get("waitingForAccounts")).isEqualTo(false);
        assertThat(returned.getBody().get("returnReason")).isEqualTo("Cheque 3 is dated a Sunday");
        assertThat(returned.getBody().get("returnedByName")).isNotNull();
        assertThat(returned.getBody().get("returnedByTenant")).isEqualTo(false);
        // Review #536 r1: whose submission came back stays on the card.
        assertThat(returned.getBody().get("submittedByName")).isNotNull();
        assertThat(returned.getBody().get("submittedAt")).isNull();
        assertThat(status(ready)).isEqualTo("DRAFT");
        assertThat(code(returnIt(accountant, UserRole.ACCOUNTANT, ready, "again"))).isEqualTo("CONTRACT_NOT_WAITING_FOR_ACCOUNTS");
        // Back with leasing, so editable and not postable.
        assertThat(RestClient.builder().baseUrl("http://localhost:" + port).build()
                .post().uri("/api/v1/leases/" + ready + "/cheques/numbers")
                .header("X-User-Id", manager.toString()).header("X-User-Role", "PROPERTY_MANAGER")
                .header("X-Tenant-Id", tenantId.toString()).header("X-User-Tenant-Id", tenantId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("startingNumber", "700001", "routingNumber", LeaseTestFixtures.ROUTING, "accountNo", LeaseTestFixtures.ACCOUNT))
                .retrieve().onStatus(st -> true, (req, res) -> { }).toBodilessEntity().getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(code(post(accountant, UserRole.ACCOUNTANT, ready))).isEqualTo("CONTRACT_NOT_SUBMITTED");

        // Resubmitted (an admin may submit too): the return is cleared, the history keeps it.
        ResponseEntity<Map> again = submit(admin, UserRole.TENANT_ADMIN, ready);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getBody().get("returnReason")).isNull();
        assertThat(jdbc.queryForObject("select count(*) from lease_events where lease_id = ? and notes like 'Returned to leasing: Cheque 3%'",
                Long.class, ready)).isEqualTo(1L);

        // Accounts approve: that is the post. ACTIVE, the TCO and PDRs written, approver recorded.
        ResponseEntity<Map> approved = post(accountant, UserRole.ACCOUNTANT, ready);
        assertThat(approved.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(ready)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("select count(*) from journal_entries where lease_id = ? and doc_type = 'TCO'", Long.class, ready))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject("select count(*) from journal_entries where lease_id = ? and doc_type = 'PDR'", Long.class, ready))
                .isEqualTo(4L);
        Map<?, ?> after = review(ready);
        assertThat(after.get("waitingForAccounts")).isEqualTo(false);
        assertThat(after.get("approvedAt")).isNotNull();
        assertThat(after.get("approvedByName")).isNotNull();
        assertThat(after.get("submittedByName")).isNotNull();
        assertThat(jdbc.queryForObject("select accounts_approved_by from leases where id = ?", UUID.class, ready)).isEqualTo(accountant);
        assertThat(jdbc.queryForObject("select accounts_submitted_by from leases where id = ?", UUID.class, ready)).isEqualTo(admin);
        assertThat(((Map<?, ?>) approved.getBody().get("lease")).get("accountsApprovedAt")).isNotNull();
        // The review is staff-only: the renter's own contract carries no trace of it.
        UUID renterUser = jdbc.queryForObject(
                "select r.user_id from leases l join renters r on r.id = l.renter_id where l.id = ?", UUID.class, ready);
        String mine = RestClient.builder().baseUrl("http://localhost:" + port).build()
                .get().uri("/api/v1/leases/my-leases")
                .header("X-User-Id", renterUser.toString())
                .header("X-User-Role", UserRole.RENTER.name())
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-User-Tenant-Id", tenantId.toString())
                .retrieve().body(String.class);
        assertThat(mine).contains(ready.toString()).doesNotContain("accountsApprovedAt").doesNotContain("accountsSubmittedAt")
                .doesNotContain("waitingForAccounts");

        // Posted: nothing left to submit or return.
        assertThat(code(submit(admin, UserRole.TENANT_ADMIN, ready))).isEqualTo("CONTRACT_REVIEW_NOT_UNPOSTED");
        assertThat(code(returnIt(accountant, UserRole.ACCOUNTANT, ready, "late"))).isEqualTo("CONTRACT_REVIEW_NOT_UNPOSTED");
    }

    @Test
    void theSubmitterMayAlsoApprove() {
        assertThat(submit(admin, UserRole.TENANT_ADMIN, ready).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post(admin, UserRole.TENANT_ADMIN, ready).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status(ready)).isEqualTo("ACTIVE");
    }

    @Test
    void aContractThatWouldNotPostCannotBeSubmitted() {
        ResponseEntity<Map> dry = call(manager, UserRole.PROPERTY_MANAGER, HttpMethod.POST,
                "/api/v1/leases/" + noGrid + "/accounts/submit?dryRun=true", null);
        assertThat(dry.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dry.getBody().get("ok")).isEqualTo(false);

        ResponseEntity<Map> refused = submit(manager, UserRole.PROPERTY_MANAGER, noGrid);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(code(refused)).isEqualTo("CONTRACT_NOT_READY_FOR_ACCOUNTS");
        assertThat(review(noGrid).get("waitingForAccounts")).isEqualTo(false);
    }

    @Test
    void submittingWithAStaleVersionIsRefused() {
        Long version = jdbc.queryForObject("select version from leases where id = ?", Long.class, ready);
        ResponseEntity<Map> stale = call(manager, UserRole.PROPERTY_MANAGER, HttpMethod.POST,
                "/api/v1/leases/" + ready + "/accounts/submit", Map.of("version", version - 1));
        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(review(ready).get("waitingForAccounts")).isEqualTo(false);
    }

    // ── the queue ────────────────────────────────────────────────────────────────

    @Test
    void theQueueIsOldestSubmissionFirstAndAManagerSeesTheirBuildingsOnly() {
        assertThat(submit(admin, UserRole.TENANT_ADMIN, ready2).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(submit(admin, UserRole.TENANT_ADMIN, otherBuilding).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(submit(admin, UserRole.TENANT_ADMIN, ready).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(ids(call(accountant, UserRole.ACCOUNTANT, HttpMethod.GET, "/api/v1/leases/accounts-queue", null)))
                .containsExactly(ready2.toString(), otherBuilding.toString(), ready.toString());
        assertThat(ids(call(manager, UserRole.PROPERTY_MANAGER, HttpMethod.GET, "/api/v1/leases/accounts-queue", null)))
                .containsExactly(ready2.toString(), ready.toString());
        // Review #536 r1: a building (tower) filter narrows it, so the pill counts what the list shows.
        assertThat(ids(call(accountant, UserRole.ACCOUNTANT, HttpMethod.GET,
                "/api/v1/leases/accounts-queue?buildingId=" + UUID.randomUUID(), null))).isEmpty();
        // A posted contract leaves the queue.
        assertThat(post(accountant, UserRole.ACCOUNTANT, ready2).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ids(call(accountant, UserRole.ACCOUNTANT, HttpMethod.GET, "/api/v1/leases/accounts-queue", null)))
                .containsExactly(otherBuilding.toString(), ready.toString());
    }

    /** Review #536 r1 M3: the tenant rejecting a waiting contract sends it back to leasing. */
    @Test
    void aTenantRejectingAWaitingContractSendsItBackToLeasing() {
        jdbc.update("update leases set status = 'PENDING_SIGNATURE' where id = ?", ready);
        assertThat(submit(admin, UserRole.TENANT_ADMIN, ready).getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID renterUser = jdbc.queryForObject(
                "select r.user_id from leases l join renters r on r.id = l.renter_id where l.id = ?", UUID.class, ready);
        ResponseEntity<Map> rejected = call(renterUser, UserRole.RENTER, HttpMethod.PUT, "/api/v1/leases/" + ready + "/reject", null);
        assertThat(rejected.getStatusCode()).as(String.valueOf(rejected.getBody())).isEqualTo(HttpStatus.OK);
        assertThat(status(ready)).isEqualTo("DRAFT");

        Map<?, ?> after = review(ready);
        assertThat(after.get("waitingForAccounts")).isEqualTo(false);
        assertThat(after.get("returnedByTenant")).isEqualTo(true);
        assertThat(after.get("returnedAt")).isNotNull();
        assertThat(after.get("submittedByName")).isNotNull();
        assertThat(jdbc.queryForObject("select count(*) from lease_events where lease_id = ? and notes = 'Returned: rejected by tenant'",
                Long.class, ready)).isEqualTo(1L);
        // No longer accounts' to approve, and editable again.
        assertThat(code(post(accountant, UserRole.ACCOUNTANT, ready))).isEqualTo("CONTRACT_NOT_SUBMITTED");
        assertThat(code(returnIt(accountant, UserRole.ACCOUNTANT, ready, "late"))).isEqualTo("CONTRACT_NOT_WAITING_FOR_ACCOUNTS");
        assertThat(ids(call(accountant, UserRole.ACCOUNTANT, HttpMethod.GET, "/api/v1/leases/accounts-queue", null)))
                .doesNotContain(ready.toString());
    }

    /**
     * Review #536 r1: the queue's own tenant clause, with no tenant filter in play (no tenant in
     * context, so Hibernate's filter is not enabled): another organisation's waiting contract is
     * not in this organisation's queue.
     */
    @Test
    void theQueueQueryItselfKeepsToTheOrganisation() {
        jdbc.update("update leases set accounts_submitted_at = now() where id in (?, ?)", ready, foreign);
        TenantContextHolder.clear();
        List<UUID> got = leaseRepo.accountsQueue(tenantId, null, null, false, List.of(new UUID(0L, 0L)),
                org.springframework.data.domain.PageRequest.of(0, 50)).map(l -> l.getId()).getContent();
        assertThat(got).contains(ready).doesNotContain(foreign);
    }

    private static List<String> ids(ResponseEntity<Map> page) {
        assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
        return ((List<?>) page.getBody().get("content")).stream().map(r -> String.valueOf(((Map<?, ?>) r).get("id"))).toList();
    }

    // ── scope and isolation ──────────────────────────────────────────────────────

    @Test
    void aManagerOfAnotherBuildingCannotSubmitOrSeeTheReview() {
        assertThat(submit(manager, UserRole.PROPERTY_MANAGER, otherBuilding).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(call(manager, UserRole.PROPERTY_MANAGER, HttpMethod.GET, "/api/v1/leases/" + otherBuilding + "/accounts-review", null)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(review(otherBuilding).get("waitingForAccounts")).isEqualTo(false);
        // An accountant does not submit (leasing does).
        assertThat(submit(accountant, UserRole.ACCOUNTANT, ready).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void anotherOrganisationCannotReachTheReview() {
        assertThat(submit(otherAdmin, UserRole.TENANT_ADMIN, otherTenantId, ready).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(submit(admin, UserRole.TENANT_ADMIN, ready).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(call(otherAdmin, UserRole.TENANT_ADMIN, otherTenantId, HttpMethod.GET, "/api/v1/leases/" + ready + "/accounts-review", null)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        Map<String, Object> body = new HashMap<>();
        body.put("reason", "not yours");
        assertThat(call(otherAdmin, UserRole.TENANT_ADMIN, otherTenantId, HttpMethod.POST, "/api/v1/leases/" + ready + "/accounts/return", body)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(call(otherAdmin, UserRole.TENANT_ADMIN, otherTenantId, HttpMethod.POST, "/api/v1/leases/" + ready + "/post", Map.of())
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ids(call(otherAdmin, UserRole.TENANT_ADMIN, otherTenantId, HttpMethod.GET, "/api/v1/leases/accounts-queue", null)))
                .doesNotContain(ready.toString());
        assertThat(review(ready).get("waitingForAccounts")).isEqualTo(true);
        assertThat(status(ready)).isEqualTo("DRAFT");
        assertThat(status(foreign)).isEqualTo("DRAFT");
    }

    private ResponseEntity<Map> submit(UUID userId, UserRole role, UUID tenant, UUID leaseId) {
        return call(userId, role, tenant, HttpMethod.POST, "/api/v1/leases/" + leaseId + "/accounts/submit", Map.of());
    }

    // ── the pack, at the submit step ─────────────────────────────────────────────

    @Test
    void leasingAndAccountsPrintThePackAManagerOnlyForTheirBuildings() {
        assertThat(packStatus(manager, UserRole.PROPERTY_MANAGER, ready)).isEqualTo(HttpStatus.OK);
        assertThat(packStatus(accountant, UserRole.ACCOUNTANT, ready)).isEqualTo(HttpStatus.OK);
        assertThat(packStatus(manager, UserRole.PROPERTY_MANAGER, otherBuilding)).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private HttpStatus packStatus(UUID userId, UserRole role, UUID leaseId) {
        return HttpStatus.valueOf(RestClient.builder().baseUrl("http://localhost:" + port).build()
                .get().uri("/api/v1/leases/" + leaseId + "/contract-pack")
                .header("X-User-Id", userId.toString())
                .header("X-User-Role", role.name())
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-User-Tenant-Id", tenantId.toString())
                .retrieve().onStatus(s -> true, (req, res) -> { }).toBodilessEntity().getStatusCode().value());
    }

    // ── the doors that are not gated ─────────────────────────────────────────────

    @Test
    void thePortfolioImportPostIsNotGated() {
        // The switch is ON and the contract was never submitted: an import posts a running
        // tenancy the landlord is moving onto the system, so it is not held for approval.
        TenantContextHolder.setTenantId(tenantId);
        fx.asTenantAdmin();
        try {
            posting.postForPortfolioImport(ready, Set.of());
        } finally {
            TenantContextHolder.clear();
            LeaseTestFixtures.clearAuth();
        }
        assertThat(status(ready)).isEqualTo("ACTIVE");
        assertThat(journals(ready)).isPositive();
    }
}
