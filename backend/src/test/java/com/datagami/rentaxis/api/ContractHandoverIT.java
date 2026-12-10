package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.HandoverStage;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.ContractHandoverEventRepository;
import com.datagami.rentaxis.domain.repository.ContractHandoverRepository;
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
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract file handover (client item B1, changeset 202) over HTTP: stage order and checklists,
 * return with a note, history with who and when, roles, property-manager scope, organisation
 * isolation, drafts, the list, and that nothing reaches the journal.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ContractHandoverIT extends AbstractPostgresIT {

    private static final List<String> LEASING_ITEMS = List.of("SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS",
            "THIRD_PARTY_DECLARATION");
    private static final List<String> VERIFY_ITEMS = List.of("LEDGER_CHECKED", "DOCUMENTS_COMPLETE", "CHEQUE_COUNT_MATCHES");
    private static final List<String> SEND_ITEMS = List.of("CHEQUES_SCANNED", "CHEQUES_SENT_TO_BANK");
    private static final List<String> FILE_ITEMS = List.of("FILE_ARCHIVED");

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService generation;
    @Autowired LeasePostingService posting;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;
    @Autowired ContractHandoverRepository handoverRepo;
    @Autowired ContractHandoverEventRepository handoverEventRepo;
    @Autowired DataSource dataSource;

    /** The first organisation's fixtures, kept to post a contract after the go-live backfill. */
    private LeaseTestFixtures fx;
    private UUID tenantId;
    private UUID otherTenantId;
    /** Posted, on the managed property. */
    private UUID lease;
    /** Posted, on a second property the manager is not assigned to. */
    private UUID otherBuildingLease;
    private UUID draftLease;
    /** Posted, in another organisation. */
    private UUID foreignLease;
    private String unitNumber;
    private String otherRenterName;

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

    @BeforeEach
    void setUp() {
        LeaseTestFixtures a = fixtures();
        fx = a;
        tenantId = a.tenantId();
        lease = a.postedLease(LocalDate.of(2026, 9, 16), LocalDate.of(2026, 10, 1), LocalDate.of(2027, 9, 30),
                List.of(line("RENT", "48000")), 4, null).lease().getId();
        unitNumber = a.unit().getUnitNumber();

        Property second = a.createProperty("HOB");
        Unit secondUnit = a.createUnit(second, "U-" + UUID.randomUUID().toString().substring(0, 6));
        otherRenterName = "Handover Other " + UUID.randomUUID().toString().substring(0, 6);
        Renter secondRenter = a.createRenter(otherRenterName);
        otherBuildingLease = a.postedLease(secondUnit, secondRenter, LocalDate.of(2026, 9, 16),
                LocalDate.of(2026, 10, 1), LocalDate.of(2027, 9, 30), List.of(line("RENT", "60000")), 2, null)
                .lease().getId();

        Unit draftUnit = a.createUnit(a.property(), "D-" + UUID.randomUUID().toString().substring(0, 6));
        draftLease = a.draftLease(draftUnit, a.renter(), LocalDate.of(2026, 9, 16), LocalDate.of(2026, 10, 1),
                LocalDate.of(2027, 9, 30), List.of(line("RENT", "30000")));

        LeaseTestFixtures b = fixtures();
        otherTenantId = b.tenantId();
        foreignLease = b.postedLease(LocalDate.of(2026, 9, 16), LocalDate.of(2026, 10, 1), LocalDate.of(2027, 9, 30),
                List.of(line("RENT", "48000")), 4, null).lease().getId();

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
                .header("X-User-Role", role.name());
        if (tenant != null) {
            spec = spec.header("X-Tenant-Id", tenant.toString()).header("X-User-Tenant-Id", tenant.toString());
        }
        if (body != null) spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        return spec.retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(Map.class);
    }

    private ResponseEntity<Map> call(UUID userId, UserRole role, HttpMethod method, String path, Object body) {
        return call(userId, role, tenantId, method, path, body);
    }

    private static Map<String, Object> move(String fromStage, List<String> items, String note) {
        Map<String, Object> body = new HashMap<>();
        body.put("fromStage", fromStage);
        body.put("checkedItems", items);
        body.put("note", note);
        return body;
    }

    private static String path(UUID leaseId, String action) {
        return "/api/v1/leases/" + leaseId + "/handover" + (action == null ? "" : "/" + action);
    }

    private ResponseEntity<Map> act(UUID userId, UserRole role, UUID leaseId, String action, Map<String, Object> body) {
        return call(userId, role, HttpMethod.POST, path(leaseId, action), body);
    }

    private Map<?, ?> view(UUID leaseId) {
        ResponseEntity<Map> r = call(admin, UserRole.TENANT_ADMIN, HttpMethod.GET, path(leaseId, null), null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return r.getBody();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rows(UUID userId, UserRole role, UUID tenant, String query) {
        ResponseEntity<Map> r = call(userId, role, tenant, HttpMethod.GET, "/api/v1/contract-handovers" + query, null);
        assertThat(r.getStatusCode()).as("list %s", query).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) r.getBody().get("content");
    }

    private static List<Object> leaseIds(List<Map<String, Object>> rows) {
        return rows.stream().map(m -> m.get("leaseId")).toList();
    }

    /** Leasing (the assigned property manager) submits the file with every item ticked. */
    private void submit(UUID leaseId) {
        assertThat(act(manager, UserRole.PROPERTY_MANAGER, leaseId, "submit", move("WITH_LEASING", LEASING_ITEMS, null))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── stage order, checklists, history ─────────────────────────────────────────

    @Test
    void aPostedContractStartsWithLeasingAndShowsTheExpectedChequeCount() {
        Map<?, ?> v = view(lease);
        assertThat(v.get("stage")).isEqualTo("WITH_LEASING");
        assertThat(v.get("team")).isEqualTo("LEASING");
        assertThat(v.get("nextStage")).isEqualTo("SUBMITTED_TO_ACCOUNTS");
        assertThat(v.get("checklist")).isEqualTo(LEASING_ITEMS);
        assertThat(v.get("previousStage")).isNull();
        assertThat(((Number) v.get("expectedChequeCount")).intValue()).isEqualTo(4);
        assertThat(v.get("history")).isEqualTo(List.of());
        assertThat(jdbc.queryForObject("select count(*) from contract_handovers where lease_id = ?", Long.class, lease))
                .as("reading the panel writes nothing").isZero();
    }

    @Test
    void theExpectedChequeCountLeavesOutChequesThatAreNoLongerInTheFile() {
        List<UUID> cheques = jdbc.queryForList(
                "select id from cheques where lease_id = ? and mode = 'PDC' order by cheque_date, id", UUID.class, lease);
        assertThat(cheques).hasSize(4);
        // Handed back to the tenant (a termination returns every uncleared cheque), and a draft:
        // neither is in the file. The rule is ChequeRepository's "live" one.
        jdbc.update("update cheques set status = 'RETURNED' where id = ?", cheques.get(3));
        jdbc.update("update cheques set status = 'DRAFT' where id = ?", cheques.get(2));
        assertThat(((Number) view(lease).get("expectedChequeCount")).intValue()).isEqualTo(2);
    }

    @Test
    void aChecklistItemThatIsNotOnTheStepIsRefusedNotIgnored() {
        List<String> withUnknown = new java.util.ArrayList<>(LEASING_ITEMS);
        withUnknown.add("BRIBED_THE_CLERK");
        ResponseEntity<Map> unknown = act(manager, UserRole.PROPERTY_MANAGER, lease, "submit", move("WITH_LEASING", withUnknown, null));
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(unknown.getBody().get("code")).isEqualTo("HANDOVER_CHECKLIST_UNKNOWN_ITEM");

        // A real item, but of another step.
        List<String> otherStep = new java.util.ArrayList<>(LEASING_ITEMS);
        otherStep.add("LEDGER_CHECKED");
        assertThat(act(manager, UserRole.PROPERTY_MANAGER, lease, "submit", move("WITH_LEASING", otherStep, null))
                .getBody().get("code")).isEqualTo("HANDOVER_CHECKLIST_UNKNOWN_ITEM");
        assertThat(view(lease).get("stage")).isEqualTo("WITH_LEASING");

        // A return has no checklist, so any item sent with it is unknown.
        submit(lease);
        ResponseEntity<Map> ret = act(accountant, UserRole.ACCOUNTANT, lease, "return",
                move("SUBMITTED_TO_ACCOUNTS", VERIFY_ITEMS, "Emirates ID copy missing"));
        assertThat(ret.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(ret.getBody().get("code")).isEqualTo("HANDOVER_CHECKLIST_UNKNOWN_ITEM");
        assertThat(view(lease).get("stage")).isEqualTo("SUBMITTED_TO_ACCOUNTS");
    }

    /**
     * Client meeting 7 Dec 2026: the third-party payment declaration applies only when someone
     * other than the tenant pays the cheques. It is ticked, or marked "Not applicable"; either
     * lets the file go. No other item may be marked not applicable, and an item is never both.
     * The history keeps the N/A apart from the ticks.
     */
    @Test
    void theThirdPartyDeclarationIsTickedOrNotApplicableAndOnlyItMayBeNotApplicable() {
        Map<?, ?> v = view(lease);
        assertThat(v.get("optionalItems")).isEqualTo(List.of("THIRD_PARTY_DECLARATION"));
        List<String> required = List.of("SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS");

        // Neither ticked nor N/A: the file stays.
        ResponseEntity<Map> missing = act(manager, UserRole.PROPERTY_MANAGER, lease, "submit",
                move("WITH_LEASING", required, null));
        assertThat(missing.getBody().get("code")).isEqualTo("HANDOVER_CHECKLIST_INCOMPLETE");

        // A required item cannot be waved through as not applicable.
        Map<String, Object> waved = move("WITH_LEASING", List.of("SIGNED_CONTRACT", "CHEQUES_COLLECTED"), null);
        waved.put("notApplicableItems", List.of("TENANT_DOCUMENTS", "THIRD_PARTY_DECLARATION"));
        ResponseEntity<Map> refused = act(manager, UserRole.PROPERTY_MANAGER, lease, "submit", waved);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().get("code")).isEqualTo("HANDOVER_ITEM_REQUIRED");

        // Ticked and not applicable at once.
        Map<String, Object> both = move("WITH_LEASING", LEASING_ITEMS, null);
        both.put("notApplicableItems", List.of("THIRD_PARTY_DECLARATION"));
        assertThat(act(manager, UserRole.PROPERTY_MANAGER, lease, "submit", both).getBody().get("code"))
                .isEqualTo("HANDOVER_TICKED_AND_NOT_APPLICABLE");
        assertThat(view(lease).get("stage")).isEqualTo("WITH_LEASING");

        Map<String, Object> notApplicable = move("WITH_LEASING", required, null);
        notApplicable.put("notApplicableItems", List.of("THIRD_PARTY_DECLARATION"));
        ResponseEntity<Map> submitted = act(manager, UserRole.PROPERTY_MANAGER, lease, "submit", notApplicable);
        assertThat(submitted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(submitted.getBody().get("stage")).isEqualTo("SUBMITTED_TO_ACCOUNTS");
        assertThat(submitted.getBody().get("optionalItems")).isEqualTo(List.of());

        // Accounts' step has no optional item: an N/A there is refused.
        Map<String, Object> accountsNa = move("SUBMITTED_TO_ACCOUNTS", List.of("LEDGER_CHECKED", "DOCUMENTS_COMPLETE"), null);
        accountsNa.put("notApplicableItems", List.of("CHEQUE_COUNT_MATCHES"));
        assertThat(act(accountant, UserRole.ACCOUNTANT, lease, "verify", accountsNa).getBody().get("code"))
                .isEqualTo("HANDOVER_ITEM_REQUIRED");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> history = (List<Map<String, Object>>) view(lease).get("history");
        assertThat(history).singleElement().satisfies(h -> {
            assertThat(h.get("checkedItems")).isEqualTo(required);
            assertThat(h.get("notApplicableItems")).isEqualTo(List.of("THIRD_PARTY_DECLARATION"));
        });

        // A return carries no N/A either.
        Map<String, Object> ret = move("SUBMITTED_TO_ACCOUNTS", null, "Declaration needed after all");
        ret.put("notApplicableItems", List.of("THIRD_PARTY_DECLARATION"));
        assertThat(act(accountant, UserRole.ACCOUNTANT, lease, "return", ret).getBody().get("code"))
                .isEqualTo("HANDOVER_CHECKLIST_UNKNOWN_ITEM");
    }

    /**
     * Two first moves of one file at once:    /**
     * Two first moves of one file at once: neither finds a row to lock, both insert. Held here
     * deterministically: another transaction has inserted the file's row and not committed, the
     * submit parks on the unique key, the other commits. The loser gets the coded 409 a stale
     * screen gets, never the constraint's name.
     */
    @Test
    void twoFirstMovesAtOnceGiveTheLoserTheMovedConflict() throws Exception {
        try (Connection winner = dataSource.getConnection()) {
            winner.setAutoCommit(false);
            try (PreparedStatement insert = winner.prepareStatement(
                    "insert into contract_handovers (id, tenant_id, lease_id, stage) values (gen_random_uuid(), ?, ?, 'SUBMITTED_TO_ACCOUNTS')")) {
                insert.setObject(1, tenantId);
                insert.setObject(2, lease);
                insert.executeUpdate();
            }
            CompletableFuture<ResponseEntity<Map>> loser = CompletableFuture.supplyAsync(() ->
                    act(manager, UserRole.PROPERTY_MANAGER, lease, "submit", move("WITH_LEASING", LEASING_ITEMS, null)));
            awaitABlockedBackend();
            winner.commit();

            ResponseEntity<Map> r = loser.get(30, TimeUnit.SECONDS);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(r.getBody().get("code")).isEqualTo("handover.moved");
            assertThat(String.valueOf(r.getBody().get("message"))).doesNotContain("uq_");
        }
        assertThat(view(lease).get("stage")).isEqualTo("SUBMITTED_TO_ACCOUNTS");
        assertThat(jdbc.queryForObject("select count(*) from contract_handover_events where lease_id = ?", Long.class, lease))
                .as("the loser recorded nothing").isZero();
    }

    /** Wait until some backend is parked on a lock, rather than sleeping and hoping. */
    private void awaitABlockedBackend() throws InterruptedException {
        for (int i = 0; i < 300; i++) {
            Long waiting = jdbc.queryForObject("select count(*) from pg_stat_activity"
                    + " where datname = current_database() and wait_event_type = 'Lock'", Long.class);
            if (waiting != null && waiting > 0) return;
            Thread.sleep(50);
        }
        throw new AssertionError("The submit never blocked on the uncommitted row");
    }

    @Test
    void theFileMovesThroughEveryStageInOrderWithItsChecklistAndHistory() {
        long journalsBefore = jdbc.queryForObject("select count(*) from journal_entries where tenant_id = ?", Long.class, tenantId);

        // Cannot skip a stage.
        ResponseEntity<Map> skip = act(accountant, UserRole.ACCOUNTANT, lease, "verify", move("WITH_LEASING", VERIFY_ITEMS, null));
        assertThat(skip.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(skip.getBody().get("code")).isEqualTo("HANDOVER_OUT_OF_ORDER");

        // Every checklist item is required.
        ResponseEntity<Map> partial = act(manager, UserRole.PROPERTY_MANAGER, lease, "submit",
                move("WITH_LEASING", List.of("SIGNED_CONTRACT"), null));
        assertThat(partial.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(partial.getBody().get("code")).isEqualTo("HANDOVER_CHECKLIST_INCOMPLETE");
        assertThat(view(lease).get("stage")).isEqualTo("WITH_LEASING");

        Instant before = Instant.now().minusSeconds(5);
        ResponseEntity<Map> submitted = act(manager, UserRole.PROPERTY_MANAGER, lease, "submit",
                move("WITH_LEASING", LEASING_ITEMS, "  All in the blue folder  "));
        assertThat(submitted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(submitted.getBody().get("stage")).isEqualTo("SUBMITTED_TO_ACCOUNTS");
        assertThat(submitted.getBody().get("team")).isEqualTo("ACCOUNTS");
        assertThat(submitted.getBody().get("checklist")).isEqualTo(VERIFY_ITEMS);

        // A second click on the same stale screen is refused, not applied twice.
        assertThat(act(manager, UserRole.PROPERTY_MANAGER, lease, "submit", move("WITH_LEASING", LEASING_ITEMS, null))
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        assertThat(act(accountant, UserRole.ACCOUNTANT, lease, "verify", move("SUBMITTED_TO_ACCOUNTS", VERIFY_ITEMS, null))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(act(accountant, UserRole.ACCOUNTANT, lease, "file", move("VERIFIED_BY_ACCOUNTS", FILE_ITEMS, null))
                .getBody().get("code")).as("filing before the cheques went to the bank").isEqualTo("HANDOVER_OUT_OF_ORDER");
        assertThat(act(accountant, UserRole.ACCOUNTANT, lease, "cheques-sent", move("VERIFIED_BY_ACCOUNTS", SEND_ITEMS, null))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> filed = act(admin, UserRole.TENANT_ADMIN, lease, "file", move("CHEQUES_SENT_TO_BANK", FILE_ITEMS, null));
        assertThat(filed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(filed.getBody().get("stage")).isEqualTo("FILED");
        assertThat(filed.getBody().get("nextStage")).isNull();
        assertThat(filed.getBody().get("checklist")).isEqualTo(List.of());
        assertThat(act(admin, UserRole.TENANT_ADMIN, lease, "file", move("FILED", FILE_ITEMS, null))
                .getBody().get("code")).isEqualTo("HANDOVER_OUT_OF_ORDER");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> history = (List<Map<String, Object>>) view(lease).get("history");
        assertThat(history).extracting(h -> h.get("toStage"))
                .containsExactly("SUBMITTED_TO_ACCOUNTS", "VERIFIED_BY_ACCOUNTS", "CHEQUES_SENT_TO_BANK", "FILED");
        assertThat(history).extracting(h -> h.get("movedBy"))
                .containsExactly(manager.toString(), accountant.toString(), accountant.toString(), admin.toString());
        assertThat(history).extracting(h -> h.get("movedByName"))
                .containsExactly("PROPERTY_MANAGER", "ACCOUNTANT", "ACCOUNTANT", "TENANT_ADMIN");
        assertThat(history).allSatisfy(h -> {
            assertThat(h.get("action")).isEqualTo("ADVANCE");
            assertThat(Instant.parse((String) h.get("movedAt"))).isAfter(before);
        });
        assertThat(history.get(0).get("note")).isEqualTo("All in the blue folder");
        assertThat(history.get(0).get("checkedItems")).isEqualTo(LEASING_ITEMS);
        assertThat(history.get(1).get("checkedItems")).isEqualTo(VERIFY_ITEMS);

        assertThat(jdbc.queryForObject("select count(*) from journal_entries where tenant_id = ?", Long.class, tenantId))
                .as("the handover posts nothing").isEqualTo(journalsBefore);
    }

    @Test
    void accountsReturnTheFileOneStageWithARequiredNote() {
        submit(lease);

        ResponseEntity<Map> noNote = act(accountant, UserRole.ACCOUNTANT, lease, "return", move("SUBMITTED_TO_ACCOUNTS", null, "   "));
        assertThat(noNote.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(noNote.getBody().get("code")).isEqualTo("HANDOVER_RETURN_NOTE_REQUIRED");

        ResponseEntity<Map> back = act(accountant, UserRole.ACCOUNTANT, lease, "return",
                move("SUBMITTED_TO_ACCOUNTS", null, "Emirates ID copy missing"));
        assertThat(back.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(back.getBody().get("stage")).isEqualTo("WITH_LEASING");

        ResponseEntity<Map> again = act(accountant, UserRole.ACCOUNTANT, lease, "return",
                move("WITH_LEASING", null, "again"));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(again.getBody().get("code")).isEqualTo("HANDOVER_NOTHING_TO_RETURN");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> history = (List<Map<String, Object>>) view(lease).get("history");
        assertThat(history).hasSize(2);
        Map<String, Object> ret = history.get(1);
        assertThat(ret.get("action")).isEqualTo("RETURN");
        assertThat(ret.get("fromStage")).isEqualTo("SUBMITTED_TO_ACCOUNTS");
        assertThat(ret.get("toStage")).isEqualTo("WITH_LEASING");
        assertThat(ret.get("note")).isEqualTo("Emirates ID copy missing");
        assertThat(ret.get("movedBy")).isEqualTo(accountant.toString());

        // Resubmitted, it is with accounts again.
        submit(lease);
        assertThat(view(lease).get("stage")).isEqualTo("SUBMITTED_TO_ACCOUNTS");
    }

    // ── roles ────────────────────────────────────────────────────────────────────

    @Test
    void leasingSubmitsAndOnlyAccountsVerifySendFileAndReturn() {
        assertThat(act(accountant, UserRole.ACCOUNTANT, lease, "submit", move("WITH_LEASING", LEASING_ITEMS, null))
                .getStatusCode()).as("accountant submits").isEqualTo(HttpStatus.FORBIDDEN);
        submit(lease);
        for (String action : List.of("verify", "cheques-sent", "file", "return")) {
            assertThat(act(manager, UserRole.PROPERTY_MANAGER, lease, action,
                    move("SUBMITTED_TO_ACCOUNTS", VERIFY_ITEMS, "note")).getStatusCode())
                    .as("property manager %s", action).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(view(lease).get("stage")).isEqualTo("SUBMITTED_TO_ACCOUNTS");
    }

    @Test
    void nonStaffRolesNeverReachIt() {
        for (UserRole role : List.of(UserRole.RENTER, UserRole.TENANT_USER, UserRole.SECURITY_GUARD, UserRole.PROMOTER)) {
            UUID u = TestIdentities.user(userRepo, role, tenantId);
            assertThat(call(u, role, HttpMethod.GET, path(lease, null), null).getStatusCode())
                    .as("%s reads the panel", role).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(call(u, role, HttpMethod.GET, "/api/v1/contract-handovers", null).getStatusCode())
                    .as("%s reads the list", role).isEqualTo(HttpStatus.FORBIDDEN);
            for (String action : List.of("submit", "verify", "cheques-sent", "file", "return")) {
                assertThat(act(u, role, lease, action, move("WITH_LEASING", LEASING_ITEMS, "n")).getStatusCode())
                        .as("%s %s", role, action).isEqualTo(HttpStatus.FORBIDDEN);
            }
        }
        assertThat(view(lease).get("history")).isEqualTo(List.of());
    }

    @Test
    void aPropertyManagerOnlyReachesContractsInTheirBuildings() {
        assertThat(call(manager, UserRole.PROPERTY_MANAGER, HttpMethod.GET, path(otherBuildingLease, null), null)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(act(manager, UserRole.PROPERTY_MANAGER, otherBuildingLease, "submit",
                move("WITH_LEASING", LEASING_ITEMS, null)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(view(otherBuildingLease).get("stage")).isEqualTo("WITH_LEASING");

        List<Object> mine = leaseIds(rows(manager, UserRole.PROPERTY_MANAGER, tenantId, "?size=200"));
        assertThat(mine).contains(lease.toString()).doesNotContain(otherBuildingLease.toString());
        UUID otherProperty = jdbc.queryForObject(
                "select u.property_id from leases l join units u on u.id = l.unit_id where l.id = ?", UUID.class, otherBuildingLease);
        assertThat(call(manager, UserRole.PROPERTY_MANAGER, HttpMethod.GET,
                "/api/v1/contract-handovers?propertyId=" + otherProperty, null).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        // The accountant is tenant-wide.
        assertThat(leaseIds(rows(accountant, UserRole.ACCOUNTANT, tenantId, "?size=200")))
                .contains(lease.toString(), otherBuildingLease.toString());
    }

    // ── organisation isolation ───────────────────────────────────────────────────

    @Test
    void anotherOrganisationsContractIsRefusedAndNeverListed() {
        assertThat(call(admin, UserRole.TENANT_ADMIN, HttpMethod.GET, path(foreignLease, null), null).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(act(admin, UserRole.TENANT_ADMIN, foreignLease, "submit", move("WITH_LEASING", LEASING_ITEMS, null))
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(act(accountant, UserRole.ACCOUNTANT, foreignLease, "return", move("SUBMITTED_TO_ACCOUNTS", null, "x"))
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(jdbc.queryForObject("select count(*) from contract_handovers where lease_id = ?", Long.class, foreignLease))
                .isZero();

        // Moved in its own organisation, it still never shows in this one.
        assertThat(act(otherAdmin, UserRole.TENANT_ADMIN, otherTenantId, foreignLease)).isEqualTo(HttpStatus.OK);
        for (String stage : List.of("", "?stage=WITH_LEASING", "?stage=SUBMITTED_TO_ACCOUNTS")) {
            assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, stage + (stage.isEmpty() ? "?" : "&") + "size=200")))
                    .as("list %s", stage).doesNotContain(foreignLease.toString());
        }
        assertThat(leaseIds(rows(otherAdmin, UserRole.TENANT_ADMIN, otherTenantId, "?stage=SUBMITTED_TO_ACCOUNTS")))
                .containsExactly(foreignLease.toString());
    }

    private HttpStatusCode act(UUID userId, UserRole role, UUID tenant, UUID leaseId) {
        return call(userId, role, tenant, HttpMethod.POST, path(leaseId, "submit"), move("WITH_LEASING", LEASING_ITEMS, null))
                .getStatusCode();
    }

    // ── drafts and the list ──────────────────────────────────────────────────────

    @Test
    void aDraftHasNoFileAndIsNotListed() {
        ResponseEntity<Map> r = call(admin, UserRole.TENANT_ADMIN, HttpMethod.GET, path(draftLease, null), null);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody().get("code")).isEqualTo("HANDOVER_NOT_POSTED");
        assertThat(act(admin, UserRole.TENANT_ADMIN, draftLease, "submit", move("WITH_LEASING", LEASING_ITEMS, null))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?size=200"))).doesNotContain(draftLease.toString());
    }

    @Test
    void theListFiltersByStageAndSearchOldestPostingFirst() {
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?stage=WITH_LEASING")))
                .as("contracts that never moved are with leasing")
                .containsExactly(lease.toString(), otherBuildingLease.toString());

        submit(lease);
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?stage=WITH_LEASING")))
                .containsExactly(otherBuildingLease.toString());
        List<Map<String, Object>> submitted = rows(accountant, UserRole.ACCOUNTANT, tenantId, "?stage=SUBMITTED_TO_ACCOUNTS");
        assertThat(leaseIds(submitted)).containsExactly(lease.toString());
        assertThat(submitted.get(0).get("stage")).isEqualTo("SUBMITTED_TO_ACCOUNTS");
        assertThat(submitted.get(0).get("stageSince")).isNotNull();
        assertThat(submitted.get(0).get("unitNumber")).isEqualTo(unitNumber);
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?stage=FILED"))).isEmpty();

        // Search: tenant name, unit number, contract number as shown.
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?q=" + otherRenterName.toUpperCase())))
                .containsExactly(otherBuildingLease.toString());
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?q=" + unitNumber)))
                .contains(lease.toString()).doesNotContain(otherBuildingLease.toString());
        String number = (String) rows(admin, UserRole.TENANT_ADMIN, tenantId, "?stage=WITH_LEASING").get(0).get("contractNumber");
        assertThat(number).isNotBlank();
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?q=" + number)))
                .containsExactly(otherBuildingLease.toString());

        // Paging, oldest posting first.
        ResponseEntity<Map> page1 = call(admin, UserRole.TENANT_ADMIN, HttpMethod.GET, "/api/v1/contract-handovers?size=1", null);
        assertThat(((Number) page1.getBody().get("totalElements")).intValue()).isEqualTo(2);
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?size=1&page=0"))).containsExactly(lease.toString());
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?size=1&page=1"))).containsExactly(otherBuildingLease.toString());
    }

    /**
     * The repository's own tenant guard, with nothing else in the way: called outside any
     * transaction (where the Hibernate tenant filter is off) and with no tenant context, the
     * list query and the history still return only the organisation they are asked for.
     */
    @Test
    void theRepositoryQueriesBindTheirOrganisationOutsideATransaction() {
        submit(lease);
        assertThat(act(otherAdmin, UserRole.TENANT_ADMIN, otherTenantId, foreignLease).is2xxSuccessful()).isTrue();
        TenantContextHolder.clear();

        List<Object> listed = handoverRepo.search(tenantId, List.of(LeaseStatus.DRAFT, LeaseStatus.PENDING_SIGNATURE),
                        null, false, false, List.of(UUID.randomUUID()), null, PageRequest.of(0, 200))
                .map(row -> (Object) ((com.datagami.rentaxis.domain.entity.Lease) row[0]).getId()).getContent();
        assertThat(listed).contains(lease, otherBuildingLease).doesNotContain(foreignLease);
        assertThat(handoverRepo.search(tenantId, List.of(LeaseStatus.DRAFT, LeaseStatus.PENDING_SIGNATURE),
                        HandoverStage.SUBMITTED_TO_ACCOUNTS, false, false, List.of(UUID.randomUUID()), null, PageRequest.of(0, 200))
                .map(row -> (Object) ((com.datagami.rentaxis.domain.entity.Lease) row[0]).getId()).getContent())
                .containsExactly(lease);

        assertThat(handoverEventRepo.history(otherTenantId, foreignLease)).hasSize(1);
        assertThat(handoverEventRepo.history(tenantId, foreignLease)).as("another organisation's history").isEmpty();
        assertThat(handoverRepo.findByLease(tenantId, foreignLease)).isEmpty();
        assertThat(handoverRepo.countFileCheques(tenantId, foreignLease)).isZero();
    }

    // ── go-live backfill (changeset 207) ─────────────────────────────────────────

    /** The backfill exactly as Liquibase runs it at deploy. */
    private void runGoLiveBackfill() throws java.io.IOException {
        try (var in = getClass().getClassLoader()
                .getResourceAsStream("db/changelog/changesets/207-contract-handover-backfill.sql")) {
            assertThat(in).as("the changeset's SQL file").isNotNull();
            jdbc.execute(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    /**
     * Contracts posted before go-live are Filed, each with one history entry no person made;
     * drafts get nothing. Covers active, expired, terminated and a PACT-migrated contract
     * (posted_at null), in two organisations, and a rerun writes nothing more.
     */
    @Test
    void contractsPostedBeforeGoLiveAreFiledWithOneSystemEntryAndDraftsAreLeftAlone() throws Exception {
        jdbc.update("update leases set posted_at = null where id = ?", lease);          // PACT-migrated, still active
        jdbc.update("update leases set status = 'EXPIRED' where id = ?", otherBuildingLease);
        jdbc.update("update leases set status = 'TERMINATED' where id = ?", foreignLease);

        runGoLiveBackfill();
        runGoLiveBackfill();

        for (UUID posted : List.of(lease, otherBuildingLease)) {
            Map<?, ?> v = view(posted);
            assertThat(v.get("stage")).as("stage of %s", posted).isEqualTo("FILED");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> history = (List<Map<String, Object>>) v.get("history");
            assertThat(history).as("one entry, even after a rerun").hasSize(1);
            Map<String, Object> entry = history.get(0);
            assertThat(entry.get("systemNote")).isEqualTo("FILED_BEFORE_TRACKING");
            assertThat(entry.get("toStage")).isEqualTo("FILED");
            assertThat(entry.get("movedBy")).isNull();
            assertThat(entry.get("movedByName")).isNull();
            assertThat(entry.get("note")).as("the line is the key's translation, not text in the database").isNull();
        }
        ResponseEntity<Map> foreign = call(otherAdmin, UserRole.TENANT_ADMIN, otherTenantId, HttpMethod.GET, path(foreignLease, null), null);
        assertThat(foreign.getBody().get("stage")).as("terminated, other organisation").isEqualTo("FILED");
        assertThat(jdbc.queryForObject("select tenant_id from contract_handovers where lease_id = ?", UUID.class, foreignLease))
                .isEqualTo(otherTenantId);
        assertThat(jdbc.queryForObject("select tenant_id from contract_handover_events where lease_id = ?", UUID.class, foreignLease))
                .isEqualTo(otherTenantId);

        assertThat(jdbc.queryForObject("select count(*) from contract_handovers where lease_id = ?", Long.class, draftLease))
                .as("a draft has no file").isZero();
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?stage=WITH_LEASING")))
                .as("the default view is empty at go-live").isEmpty();
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?stage=FILED")))
                .containsExactly(lease.toString(), otherBuildingLease.toString());

        // Accounts can still send a backfilled file back, and the history keeps the system entry.
        ResponseEntity<Map> back = act(accountant, UserRole.ACCOUNTANT, otherBuildingLease, "return",
                move("FILED", null, "Cheque copies not in the archive box"));
        assertThat(back.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(back.getBody().get("stage")).isEqualTo("CHEQUES_SENT_TO_BANK");
        assertThat((List<?>) back.getBody().get("history")).hasSize(2);
    }

    /** Only contracts posted after go-live go through leasing to accounts. */
    @Test
    void aContractPostedAfterTheBackfillStartsWithLeasing() throws Exception {
        runGoLiveBackfill();
        TenantContextHolder.setTenantId(tenantId);   // setUp cleared it; posting runs as the organisation
        fx.asTenantAdmin();
        UUID later = fx.postedLease(fx.createUnit(fx.property(), "N-" + UUID.randomUUID().toString().substring(0, 6)),
                fx.renter(), LocalDate.of(2026, 12, 7), LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31),
                List.of(line("RENT", "36000")), 2, null).lease().getId();
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();

        assertThat(view(lease).get("stage")).isEqualTo("FILED");
        Map<?, ?> v = view(later);
        assertThat(v.get("stage")).isEqualTo("WITH_LEASING");
        assertThat(v.get("history")).isEqualTo(List.of());
        assertThat(leaseIds(rows(admin, UserRole.TENANT_ADMIN, tenantId, "?stage=WITH_LEASING")))
                .containsExactly(later.toString());
        submit(later);
        assertThat(view(later).get("stage")).isEqualTo("SUBMITTED_TO_ACCOUNTS");
    }
}
