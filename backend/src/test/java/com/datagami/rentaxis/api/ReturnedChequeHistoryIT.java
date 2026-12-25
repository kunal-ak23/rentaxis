package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.cheque.ReplaceChequeRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.exception.RowLockedException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Returned / replace screen keeps its history (client voice note, 23 Dec 2026): a returned cheque stays listed
 * after it is settled, showing how; and staff record the day the paper came back from the bank (changeset 235).
 *
 * <p>The fixture, in Tower A: Test Tenant's contract of 51,000 in four cheques. Cheque 1 bounced and was replaced by
 * cheque {@code R1} (settled by replacement); cheque 2 bounced and is still owed (open): one tenant with one settled
 * and one open return. Test Tenant Two's contract of 12,000 in four cheques: cheque 1 bounced and was paid by a cash
 * receipt over the counter (settled by receipt, the row itself still BOUNCED). Another organisation has a returned
 * cheque of its own that none of this may show.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReturnedChequeHistoryIT extends AbstractPostgresIT {

    @LocalServerPort int port;

    @Autowired LeaseService leaseService;
    @Autowired LeasePostingService posting;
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
    @Autowired com.datagami.rentaxis.core.service.ledger.PostingService postingService;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2026, 1, 5);
    private static final LocalDate START = LocalDate.of(2026, 2, 1);
    private static final LocalDate END = LocalDate.of(2027, 1, 31);

    private LeaseTestFixtures fx;
    private User accountant;
    private UUID theirReturned;
    private UUID replaced;
    private String replacementNumber;
    private LocalDate replacedOn;
    private UUID stillOwed;
    private UUID paidByReceipt;
    private LocalDate paidByReceiptBounced;
    private UUID neverReturned;
    private String tiedReceipt;
    private Property towerC;
    private UUID reversedReceipt;
    private UUID pendingCash;
    private UUID replacementBounced;
    private UUID landedTransfer;

    @BeforeEach
    void setUp() {
        // Another organisation first: bootstrap leaves the last one current.
        LeaseTestFixtures them = fixtures();
        UUID theirLease = them.postedLease(CONTRACT_DATE, START, END, List.of(line("RENT", "12000")), 4, null)
                .lease().getId();
        theirReturned = bounce(grid(theirLease).get(0));
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();

        fx = fixtures();
        Property towerA = fx.property();
        accountant = user(UserRole.ACCOUNTANT);

        UUID lease = fx.postedLease(CONTRACT_DATE, START, END, List.of(line("RENT", "51000")), 4, null)
                .lease().getId();
        List<ChequeDTO> rows = grid(lease);
        replaced = bounce(rows.get(0));
        replacedOn = rows.get(0).chequeDate().plusDays(4);
        replacementNumber = LeaseTestFixtures.nextChequeNumber();
        replace(replaced, new ReplaceChequeRequest(List.of(new ChequeRowInput(null, null, replacedOn,
                replacementNumber, replacedOn.plusDays(10), "Emirates NBD", null, null, new BigDecimal("12750"),
                "Rent (replacement)", ChequeMode.PDC).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT)),
                replacedOn, "replaced"));
        stillOwed = bounce(rows.get(1));
        neverReturned = rows.get(2).id();

        Unit u2 = fx.createUnit(towerA, "102");
        Renter r2 = fx.createRenter("Test Tenant Two");
        UUID lease2 = fx.postedLease(u2, r2, CONTRACT_DATE, START, END, List.of(line("RENT", "12000")), 4, null)
                .lease().getId();
        List<ChequeDTO> rows2 = grid(lease2);
        ChequeDTO first2 = rows2.get(0);
        paidByReceipt = bounce(first2);
        paidByReceiptBounced = first2.chequeDate();
        // Review r1 P3: a receipt for something else on the contract (a transfer for a later instalment, taken after
        // the bounce) never explains this return; only the RCP posted against the cheque does.
        chequeService.cashReceipt(lease2, new ChequeRowInput(null, null, null, null, paidByReceiptBounced.plusDays(1),
                null, null, null, new BigDecimal("500"), "Advance on a later instalment", ChequeMode.TRANSFER));
        tiedReceipt = receipt(towerA, u2, lease2, r2, paidByReceipt, paidByReceiptBounced.plusDays(3), "3000");

        // Tower C: the replacement and reversal cases, kept out of Tower A's exact lists.
        towerC = fx.createProperty("TWC");
        Unit u3 = fx.createUnit(towerC, "301");
        Renter r3 = fx.createRenter("Test Tenant Three");
        UUID lease3 = fx.postedLease(u3, r3, CONTRACT_DATE, START, END, List.of(line("RENT", "12000")), 4, null)
                .lease().getId();
        List<ChequeDTO> rows3 = grid(lease3);
        // Review r1 P2: a receipt posted against the cheque and then reversed names nothing, nor does its mirror;
        // the debt is then closed by a receipt not posted against it, so the row reads "closed in the ledger".
        reversedReceipt = bounce(rows3.get(0));
        LocalDate b3 = rows3.get(0).chequeDate();
        String rcp = receipt(towerC, u3, lease3, r3, reversedReceipt, b3.plusDays(2), "3000");
        UUID rcpId = jdbc.queryForObject("select id from journal_entries where entry_number = ? and tenant_id = ?",
                UUID.class, rcp, fx.tenantId());
        postingService.reverse(rcpId, b3.plusDays(3), "posted in error");
        receipt(towerC, u3, lease3, r3, null, b3.plusDays(4), "3000");

        // Review r1 P3: a cash replacement not received yet; a cheque replacement that bounced in turn; a transfer
        // replacement that landed.
        pendingCash = bounce(rows3.get(1));
        replace(pendingCash, replacement(rows3.get(1).chequeDate().plusDays(2), null, ChequeMode.CASH, "3000"));
        replacementBounced = bounce(rows3.get(2));
        LocalDate b5 = rows3.get(2).chequeDate();
        String secondNumber = LeaseTestFixtures.nextChequeNumber();
        replace(replacementBounced, replacement(b5.plusDays(2), secondNumber, ChequeMode.PDC, "3000"));
        Cheque second = tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(lease3).stream()
                .filter(c -> secondNumber.equals(c.getChequeNumber())).findFirst().orElseThrow());
        chequeService.deposit(second.getId(), ChequeActionRequest.on(b5.plusDays(12)));
        chequeService.bounce(second.getId(), new ChequeActionRequest(b5.plusDays(13), null, ChequeFailureReason.BOUNCE, null));
        landedTransfer = bounce(rows3.get(3));
        LocalDate b6 = rows3.get(3).chequeDate();
        replace(landedTransfer, replacement(b6.plusDays(1), null, ChequeMode.TRANSFER, "3000"));
        UUID transferRow = tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(lease3).stream()
                .filter(c -> c.getReplaces() != null && c.getReplaces().getId().equals(landedTransfer))
                .findFirst().orElseThrow().getId());
        chequeService.receive(transferRow, ChequeActionRequest.on(b6.plusDays(2)));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ the three views

    @Test
    void openIsTheWorkingQueueAsBefore() {
        List<Map<String, Object>> open = content(get(accountant, "/api/v1/cheques/returned?status=OPEN&propertyId=" + fx.property().getId()));
        assertThat(ids(open)).containsExactly(stillOwed.toString());
        Map<String, Object> outcome = outcome(open.get(0));
        assertThat(outcome.get("settled")).isEqualTo(false);
        assertThat(outcome.get("how")).isNull();
        assertThat(new BigDecimal(String.valueOf(outcome.get("outstanding")))).isEqualByComparingTo("12750");

        // No status is the queue it always was.
        assertThat(ids(content(get(accountant, "/api/v1/cheques/returned?propertyId=" + fx.property().getId()))))
                .containsExactly(stillOwed.toString());
    }

    @Test
    void settledKeepsAReplacedAndAPaidReturnWithHowAndWhen() {
        List<Map<String, Object>> settled = content(get(accountant, "/api/v1/cheques/returned?status=SETTLED&propertyId=" + fx.property().getId()));
        assertThat(ids(settled)).containsExactlyInAnyOrder(replaced.toString(), paidByReceipt.toString());

        Map<String, Object> byReplacement = outcome(row(settled, replaced));
        assertThat(byReplacement.get("settled")).isEqualTo(true);
        assertThat(byReplacement.get("how")).isEqualTo("REPLACED");
        assertThat(byReplacement.get("settledOn")).isEqualTo(replacedOn.toString());
        assertThat(new BigDecimal(String.valueOf(byReplacement.get("outstanding")))).isEqualByComparingTo("0");
        List<Map<String, Object>> reps = list(byReplacement.get("replacements"));
        assertThat(reps).extracting(r -> r.get("chequeNumber")).containsExactly(replacementNumber);

        Map<String, Object> byReceipt = outcome(row(settled, paidByReceipt));
        assertThat(row(settled, paidByReceipt).get("status")).isEqualTo("BOUNCED");
        assertThat(byReceipt.get("how")).isEqualTo("RECEIPT");
        assertThat(byReceipt.get("settledOn")).isEqualTo(paidByReceiptBounced.plusDays(3).toString());
        // Only the RCP posted against this cheque: not the unrelated transfer taken after the bounce.
        assertThat((List<Object>) byReceipt.get("receiptNumbers")).containsExactly(tiedReceipt);
    }

    @Test
    void aReversedReceiptAndItsMirrorAreNeverNamed() {
        Map<String, Object> o = outcome(row(content(get(accountant,
                "/api/v1/cheques/returned?status=SETTLED&propertyId=" + towerC.getId())), reversedReceipt));
        assertThat(o.get("settled")).isEqualTo(true);
        assertThat(o.get("how")).isEqualTo("LEDGER");
        assertThat((List<?>) o.get("receiptNumbers")).isEmpty();
        assertThat(o.get("settledOn")).isNull();
    }

    @Test
    void aReplacementThatIsPendingOrBouncedOrLandedSaysSo() {
        List<Map<String, Object>> c = content(get(accountant,
                "/api/v1/cheques/returned?status=ALL&propertyId=" + towerC.getId()));
        Map<String, Object> pending = outcome(row(c, pendingCash));
        assertThat(pending.get("how")).isEqualTo("REPLACED_PENDING");
        assertThat(list(pending.get("replacements"))).extracting(r -> r.get("mode")).containsExactly("CASH");

        Map<String, Object> bounced = outcome(row(c, replacementBounced));
        assertThat(bounced.get("settled")).as("the split stays the queue's").isEqualTo(true);
        assertThat(bounced.get("how")).isEqualTo("REPLACEMENT_BOUNCED");
        assertThat(bounced.get("settledOn")).as("not dated from the replacement that bounced").isNull();
        assertThat(list(bounced.get("replacements"))).extracting(r -> r.get("bounced")).containsExactly(true);

        Map<String, Object> landed = outcome(row(c, landedTransfer));
        assertThat(landed.get("how")).isEqualTo("RECEIPT");
        assertThat((List<?>) landed.get("receiptNumbers")).singleElement().asString().startsWith("RR-");
    }

    @Test
    void allShowsOneTenantsSettledReturnBesideTheirOpenOne() {
        List<Map<String, Object>> all = content(get(accountant,
                "/api/v1/cheques/returned?status=ALL&propertyId=" + fx.property().getId()));
        assertThat(ids(all)).containsExactlyInAnyOrder(replaced.toString(), stillOwed.toString(),
                paidByReceipt.toString());
        List<Map<String, Object>> testTenant = all.stream()
                .filter(r -> "Test Renter".equals(r.get("renterName"))).toList();
        assertThat(testTenant).extracting(r -> outcome(r).get("settled")).containsExactlyInAnyOrder(true, false);
        assertThat(((Number) get(accountant, "/api/v1/cheques/returned?status=ALL&size=1&propertyId="
                + fx.property().getId()).getBody().get("totalElements")).intValue()).isEqualTo(3);
        // A cheque that never came back is on none of the views.
        assertThat(ids(all)).doesNotContain(neverReturned.toString());
    }

    @Test
    void anotherOrganisationsReturnsAreNeverListedOrEditable() {
        for (String view : List.of("OPEN", "SETTLED", "ALL")) {
            assertThat(ids(content(get(accountant, "/api/v1/cheques/returned?status=" + view))))
                    .doesNotContain(theirReturned.toString());
        }
        assertThat(put(accountant, theirReturned, Map.of("date", LocalDate.now().toString())).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        // Read without the tenant filter: this test runs as our organisation.
        assertThat(jdbc.queryForObject("select received_back_on from cheques where id = ?", LocalDate.class,
                theirReturned)).isNull();
    }

    @Test
    void aPropertyManagerSeesOnlyTheirBuildings() {
        User elsewhere = user(UserRole.PROPERTY_MANAGER);
        assign(elsewhere, fx.createProperty("TWB").getId());
        assertThat(content(get(elsewhere, "/api/v1/cheques/returned?status=ALL"))).isEmpty();
        assertThat(put(elsewhere, stillOwed, Map.of("date", LocalDate.now().toString())).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        User here = user(UserRole.PROPERTY_MANAGER);
        assign(here, fx.property().getId());
        assertThat(content(get(here, "/api/v1/cheques/returned?status=ALL"))).hasSize(3);
        assertThat(put(here, stillOwed, Map.of("date", LocalDate.now().toString())).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    // ------------------------------------------------------------------ received back from the bank

    @Test
    void theReceivedBackDateIsSavedWithWhoAndShownOnOpenAndSettledRows() {
        LocalDate bounced = reread(replaced).getBouncedAt();
        ResponseEntity<Map> saved = put(accountant, replaced, Map.of("date", bounced.plusDays(2).toString()));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(saved.getBody().get("receivedBackOn")).isEqualTo(bounced.plusDays(2).toString());
        assertThat(saved.getBody().get("setByName")).isEqualTo("Test Accountant");
        assertThat(put(accountant, stillOwed, Map.of("date", LocalDate.now().toString())).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        List<Map<String, Object>> all = content(get(accountant, "/api/v1/cheques/returned?status=ALL"));
        assertThat(row(all, replaced).get("receivedBackOn")).isEqualTo(bounced.plusDays(2).toString());
        assertThat(row(all, replaced).get("receivedBackByName")).isEqualTo("Test Accountant");
        assertThat(row(all, stillOwed).get("receivedBackOn")).isEqualTo(LocalDate.now().toString());

        // A null date clears it, and who cleared it is kept.
        Map<String, Object> clear = new HashMap<>();
        clear.put("date", null);
        assertThat(put(accountant, replaced, clear).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reread(replaced).getReceivedBackOn()).isNull();
        assertThat(reread(replaced).getReceivedBackAt()).isNotNull();
    }

    @Test
    void theReceivedBackDateRefusesTheFutureADayBeforeTheBounceAndAChequeThatNeverCameBack() {
        LocalDate bounced = reread(stillOwed).getBouncedAt();
        assertThat(put(accountant, stillOwed, Map.of("date", LocalDate.now().plusDays(2).toString())).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map> early = put(accountant, stillOwed, Map.of("date", bounced.minusDays(1).toString()));
        assertThat(early.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(early.getBody().get("code")).isEqualTo("cheque.receivedBackBeforeBounce");
        assertThat(put(accountant, neverReturned, Map.of("date", LocalDate.now().toString())).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reread(stillOwed).getReceivedBackOn()).isNull();
        assertThat(reread(neverReturned).getReceivedBackOn()).isNull();
        // The bounce day itself is allowed.
        assertThat(put(accountant, stillOwed, Map.of("date", bounced.toString())).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    void aRenterIsRefusedTheViewsAndTheDate() {
        User renter = user(UserRole.RENTER);
        assertThat(get(renter, "/api/v1/cheques/returned?status=ALL").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(put(renter, stillOwed, Map.of("date", LocalDate.now().toString())).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        User tenantUser = user(UserRole.TENANT_USER);
        assertThat(put(tenantUser, stillOwed, Map.of("date", LocalDate.now().toString())).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(reread(stillOwed).getReceivedBackOn()).isNull();
    }

    // ------------------------------------------------------------------ helpers

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
    }

    private List<ChequeDTO> grid(UUID leaseId) {
        return generation.list(leaseId).stream().sorted(Comparator.comparing(ChequeDTO::chequeDate)).toList();
    }

    private UUID bounce(ChequeDTO c) {
        chequeService.deposit(c.id(), ChequeActionRequest.on(c.chequeDate()));
        chequeService.bounce(c.id(), new ChequeActionRequest(c.chequeDate(), null, ChequeFailureReason.BOUNCE, null));
        return c.id();
    }

    /** Posting starts the signed-contract job, which holds the contract's row for a moment; replace locks it NOWAIT. */
    private void replace(UUID id, ReplaceChequeRequest request) {
        for (int attempt = 1; ; attempt++) {
            try {
                chequeService.replace(id, request);
                return;
            } catch (RowLockedException e) {
                if (attempt == 20) throw e;
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ie);
                }
            }
        }
    }

    private static ReplaceChequeRequest replacement(LocalDate on, String number, ChequeMode mode, String amount) {
        ChequeRowInput row = new ChequeRowInput(null, null, on, number, on, mode == ChequeMode.PDC ? "Emirates NBD" : null,
                null, null, new BigDecimal(amount), "Rent (replacement)", mode);
        return new ReplaceChequeRequest(List.of(mode == ChequeMode.PDC
                ? row.withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT) : row), on, "replaced");
    }

    /** An RCP receipt on the contract (Dr bank / Cr rent receivable), against {@code chequeId} when given; its number. */
    private String receipt(Property p, Unit u, UUID leaseId, Renter r, UUID chequeId, LocalDate on, String amount) {
        var entry = postingService.post(new com.datagami.rentaxis.core.service.ledger.PostingRequest(
                com.datagami.rentaxis.domain.entity.enums.JournalDocType.RCP, on, "Receipt",
                new com.datagami.rentaxis.core.service.ledger.PostingRequest.Dimensions(p.getId(), u.getId(), leaseId,
                        r.getId(), chequeId),
                com.datagami.rentaxis.domain.entity.enums.JournalSourceType.MANUAL, null, null,
                List.of(com.datagami.rentaxis.core.service.ledger.PostingRequest.dr(
                                com.datagami.rentaxis.domain.entity.enums.AccountRole.BANK, new BigDecimal(amount)),
                        com.datagami.rentaxis.core.service.ledger.PostingRequest.cr(
                                com.datagami.rentaxis.domain.entity.enums.AccountRole.RENT_RECEIVABLE,
                                new BigDecimal(amount)))));
        return entry.getEntryNumber();
    }

    private Cheque reread(UUID id) {
        return tx.execute(s -> chequeRepo.findById(id).orElseThrow());
    }

    private User user(UserRole role) {
        User u = new User();
        u.setEmail(role.name().toLowerCase() + "-" + UUID.randomUUID() + "@example.com");
        u.setName(role == UserRole.ACCOUNTANT ? "Test Accountant" : "Test " + role.name());
        u.setRole(role);
        u.setStatus(UserStatus.ACTIVE);
        u.setPasswordHash("x");
        u.setTenantId(fx.tenantId());
        return userRepo.save(u);
    }

    private void assign(User user, UUID propertyId) {
        UserPropertyAssignment a = new UserPropertyAssignment();
        a.setUserId(user.getId());
        a.setPropertyId(propertyId);
        assignmentRepo.save(a);
    }

    private RestClient.RequestBodySpec request(User caller, HttpMethod method, String path) {
        return RestClient.builder().baseUrl("http://localhost:" + port).build()
                .method(method).uri(path)
                .header("X-User-Id", caller.getId().toString())
                .header("X-User-Role", caller.getRole().name())
                .header("X-Tenant-Id", caller.getTenantId().toString())
                .header("X-User-Tenant-Id", caller.getTenantId().toString());
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> get(User caller, String path) {
        return request(caller, HttpMethod.GET, path).retrieve().onStatus(s -> true, (req, res) -> { })
                .toEntity(Map.class);
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> put(User caller, UUID chequeId, Map<String, Object> body) {
        return request(caller, HttpMethod.PUT, "/api/v1/cheques/" + chequeId + "/received-back")
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(Map.class);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<Map<String, Object>> content(ResponseEntity<Map> page) {
        assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) page.getBody().get("content");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object o) {
        return (List<Map<String, Object>>) o;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> outcome(Map<String, Object> row) {
        return (Map<String, Object>) row.get("returnOutcome");
    }

    private static List<String> ids(List<Map<String, Object>> rows) {
        return rows.stream().map(r -> String.valueOf(r.get("id"))).toList();
    }

    private static Map<String, Object> row(List<Map<String, Object>> rows, UUID id) {
        return rows.stream().filter(r -> id.toString().equals(r.get("id"))).findFirst()
                .orElseThrow(() -> new AssertionError("No row " + id));
    }
}
