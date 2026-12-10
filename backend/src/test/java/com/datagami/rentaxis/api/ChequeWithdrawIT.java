package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService.LedgerFilter;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Plan A4, the cheque register: withdrawing a deposited cheque from the bank, the
 * deposited-date and contract filters, and replacing a cheque before it is banked —
 * over HTTP, so the roles and the tenant filter are the real ones.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ChequeWithdrawIT extends AbstractPostgresIT {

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
    @Autowired AccountResolver resolver;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;
    @Autowired LedgerQueryService ledger;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2026, 1, 5);
    private static final LocalDate START = LocalDate.of(2026, 2, 1);
    private static final LocalDate END = LocalDate.of(2027, 1, 31);

    private LeaseTestFixtures fixtures;
    private UUID leaseId;
    private List<Cheque> register;
    private User accountant;
    private User propertyManager;
    private User renter;

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
        leaseId = fixtures.postedLease(CONTRACT_DATE, START, END,
                List.of(line("RENT", "51000")), 4, "100040").lease().getId();
        register = tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(leaseId));

        accountant = user(UserRole.ACCOUNTANT);
        propertyManager = user(UserRole.PROPERTY_MANAGER);
        renter = user(UserRole.RENTER);
        UserPropertyAssignment assignment = new UserPropertyAssignment();
        assignment.setUserId(propertyManager.getId());
        assignment.setPropertyId(fixtures.property().getId());
        assignmentRepo.save(assignment);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private User user(UserRole role) {
        User u = new User();
        u.setEmail(role.name().toLowerCase() + "-" + UUID.randomUUID() + "@t.io");
        u.setName(role.name() + " Person");
        u.setRole(role);
        u.setStatus(UserStatus.ACTIVE);
        u.setPasswordHash("x");
        u.setTenantId(fixtures.tenantId());
        return userRepo.save(u);
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> call(User caller, HttpMethod method, String path, Object body) {
        RestClient.RequestBodySpec spec = RestClient.builder()
                .baseUrl("http://localhost:" + port).build()
                .method(method).uri(path)
                .header("X-User-Id", caller.getId().toString())
                .header("X-User-Role", caller.getRole().name())
                .header("X-Tenant-Id", caller.getTenantId().toString())
                .header("X-User-Tenant-Id", caller.getTenantId().toString());
        if (body != null) spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        return spec.retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(Map.class);
    }

    /** POST /replace answers a list on success (and an error object otherwise). */
    @SuppressWarnings("rawtypes")
    private ResponseEntity<List> replace(User caller, UUID id, Object body) {
        return RestClient.builder().baseUrl("http://localhost:" + port).build()
                .post().uri("/api/v1/cheques/" + id + "/replace")
                .header("X-User-Id", caller.getId().toString())
                .header("X-User-Role", caller.getRole().name())
                .header("X-Tenant-Id", caller.getTenantId().toString())
                .header("X-User-Tenant-Id", caller.getTenantId().toString())
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().onStatus(s -> true, (q, r) -> { }).toEntity(List.class);
    }

    private Cheque reread(UUID id) {
        return tx.execute(s -> chequeRepo.findById(id).orElseThrow());
    }

    private Account leaf(AccountRole role) {
        return tx.execute(s -> resolver.resolve(role, fixtures.property().getId()));
    }

    private BigDecimal balance(AccountRole role) {
        Account a = leaf(role);
        return tx.execute(s -> ledger.accountLedger(a.getId(),
                new LedgerFilter(null, null, null, null, leaseId, null)).closingBalance());
    }

    private long journalCount() {
        return jdbc.queryForObject("select count(*) from journal_entries where tenant_id = ?",
                Long.class, fixtures.tenantId());
    }

    /** The first cheque, banked on its own date. */
    private UUID depositedFirst() {
        Cheque c = register.getFirst();
        chequeService.deposit(c.getId(), ChequeActionRequest.on(c.getChequeDate()));
        return c.getId();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> content(ResponseEntity<Map> page) {
        assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (List<Map<String, Object>>) page.getBody().get("content");
    }

    // ------------------------------------------------------------------
    // withdraw
    // ------------------------------------------------------------------

    @Test
    void withdrawPutsADepositedChequeBackToRegisteredWithAnAuditTrail() {
        UUID id = depositedFirst();
        LocalDate depositedOn = reread(id).getDepositedAt();
        LocalDate on = depositedOn.plusDays(1);

        ResponseEntity<Map> res = call(propertyManager, HttpMethod.PUT, "/api/v1/cheques/" + id + "/withdraw",
                Map.of("date", on.toString(), "notes", "Tenant will bring a new cheque"));

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody().get("status")).isEqualTo("REGISTERED");
        assertThat(res.getBody().get("depositedAt")).isNull();
        assertThat(res.getBody().get("withdrawnAt")).isEqualTo(on.toString());
        assertThat(res.getBody().get("withdrawalReason")).isEqualTo("Tenant will bring a new cheque");
        assertThat(res.getBody().get("withdrawnByName")).isEqualTo("PROPERTY_MANAGER Person");

        Cheque after = reread(id);
        assertThat(after.getStatus()).isEqualTo(ChequeStatus.REGISTERED);
        assertThat(after.getWithdrawnBy()).isEqualTo(propertyManager.getId());
        assertThat(after.getNotes()).contains("withdrawn from the bank").contains("Tenant will bring a new cheque");
        assertThat(after.getCrtJournalId()).isNull();
        assertThat(after.getCbrJournalId()).isNull();

        // Back in hand, so it can be banked again.
        assertThat(call(accountant, HttpMethod.PUT, "/api/v1/cheques/" + id + "/deposit",
                Map.of("date", on.plusDays(1).toString())).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reread(id).getStatus()).isEqualTo(ChequeStatus.DEPOSITED);
    }

    /** Deposit posts nothing, so withdraw posts nothing: every balance is what it was before the deposit. */
    @Test
    void depositThenWithdrawLeavesTheLedgerExactlyAsBeforeTheDeposit() {
        BigDecimal pdcBefore = balance(AccountRole.PDC_RECEIVABLE);
        BigDecimal bankBefore = balance(AccountRole.BANK);
        BigDecimal receivableBefore = balance(AccountRole.RENT_RECEIVABLE);
        long journalsBefore = journalCount();

        UUID id = depositedFirst();
        assertThat(call(accountant, HttpMethod.PUT, "/api/v1/cheques/" + id + "/withdraw", null)
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(balance(AccountRole.PDC_RECEIVABLE)).isEqualByComparingTo(pdcBefore);
        assertThat(balance(AccountRole.BANK)).isEqualByComparingTo(bankBefore);
        assertThat(balance(AccountRole.RENT_RECEIVABLE)).isEqualByComparingTo(receivableBefore);
        assertThat(journalCount()).isEqualTo(journalsBefore);
        // The registered cheque is still on PDC receivable at its full amount.
        assertThat(pdcBefore).isEqualByComparingTo("51000");
    }

    @Test
    void withdrawRefusesARowThatIsNotDeposited() {
        UUID registered = register.get(1).getId();
        assertThat(call(accountant, HttpMethod.PUT, "/api/v1/cheques/" + registered + "/withdraw", null)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reread(registered).getStatus()).isEqualTo(ChequeStatus.REGISTERED);

        UUID id = depositedFirst();
        LocalDate dep = reread(id).getDepositedAt();
        chequeService.clear(id, ChequeActionRequest.on(dep.plusDays(2)));
        assertThat(call(accountant, HttpMethod.PUT, "/api/v1/cheques/" + id + "/withdraw", null)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reread(id).getStatus()).isEqualTo(ChequeStatus.CLEARED);
    }

    @Test
    void withdrawRefusesADateBeforeTheDepositOrInTheFuture() {
        UUID id = depositedFirst();
        LocalDate dep = reread(id).getDepositedAt();
        assertThat(call(accountant, HttpMethod.PUT, "/api/v1/cheques/" + id + "/withdraw",
                Map.of("date", dep.minusDays(1).toString())).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(accountant, HttpMethod.PUT, "/api/v1/cheques/" + id + "/withdraw",
                Map.of("date", LocalDate.now().plusYears(1).toString())).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reread(id).getStatus()).isEqualTo(ChequeStatus.DEPOSITED);
    }

    @Test
    void aRenterMayNotWithdraw() {
        UUID id = depositedFirst();
        assertThat(call(renter, HttpMethod.PUT, "/api/v1/cheques/" + id + "/withdraw", null)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(reread(id).getStatus()).isEqualTo(ChequeStatus.DEPOSITED);
    }

    @Test
    void anotherOrganisationCannotWithdrawOurCheque() {
        UUID id = depositedFirst();
        var http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        UUID tenantB = http.tenant("Withdraw-XT-");
        User outsider = http.user(tenantB, UserRole.TENANT_ADMIN);
        TenantContextHolder.clear();

        assertThat(http.call(outsider, HttpMethod.PUT, "/api/v1/cheques/" + id + "/withdraw", null)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(reread(id).getStatus()).isEqualTo(ChequeStatus.DEPOSITED);
    }

    @Test
    void withdrawBatchIsAllOrNothing() {
        Cheque first = register.get(0);
        Cheque second = register.get(1);
        Cheque third = register.get(2);
        chequeService.deposit(first.getId(), ChequeActionRequest.on(first.getChequeDate()));
        chequeService.deposit(second.getId(), ChequeActionRequest.on(second.getChequeDate()));
        LocalDate on = second.getChequeDate().plusDays(1);

        // The third is still REGISTERED: the whole batch is refused and nothing moves.
        assertThat(call(accountant, HttpMethod.POST, "/api/v1/cheques/withdraw-batch",
                Map.of("chequeIds", List.of(first.getId(), second.getId(), third.getId()), "date", on.toString()))
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reread(first.getId()).getStatus()).isEqualTo(ChequeStatus.DEPOSITED);

        @SuppressWarnings("rawtypes")
        ResponseEntity<List> ok = RestClient.builder().baseUrl("http://localhost:" + port).build()
                .post().uri("/api/v1/cheques/withdraw-batch")
                .header("X-User-Id", propertyManager.getId().toString())
                .header("X-User-Role", propertyManager.getRole().name())
                .header("X-Tenant-Id", propertyManager.getTenantId().toString())
                .header("X-User-Tenant-Id", propertyManager.getTenantId().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("chequeIds", List.of(first.getId(), second.getId()), "date", on.toString(),
                        "reason", "Contract terminated"))
                .retrieve().onStatus(x -> true, (q, r) -> { }).toEntity(List.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).hasSize(2);
        assertThat(reread(first.getId()).getStatus()).isEqualTo(ChequeStatus.REGISTERED);
        assertThat(reread(second.getId()).getWithdrawalReason()).isEqualTo("Contract terminated");

        assertThat(call(renter, HttpMethod.POST, "/api/v1/cheques/withdraw-batch",
                Map.of("chequeIds", List.of(first.getId()))).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ------------------------------------------------------------------
    // register filters
    // ------------------------------------------------------------------

    @Test
    void depositedOnFilterFindsTheRowsBankedInTheWindowOnly() {
        Cheque first = register.get(0);
        Cheque second = register.get(1);
        LocalDate firstOn = first.getChequeDate();
        LocalDate secondOn = second.getChequeDate();
        chequeService.deposit(first.getId(), ChequeActionRequest.on(firstOn));
        chequeService.deposit(second.getId(), ChequeActionRequest.on(secondOn));

        List<Map<String, Object>> day = content(call(accountant, HttpMethod.GET,
                "/api/v1/cheques?depositedFrom=" + secondOn + "&depositedTo=" + secondOn, null));
        assertThat(day).extracting(m -> m.get("id")).containsExactly(second.getId().toString());

        List<Map<String, Object>> both = content(call(accountant, HttpMethod.GET,
                "/api/v1/cheques?depositedFrom=" + firstOn, null));
        assertThat(both).extracting(m -> m.get("id"))
                .containsExactlyInAnyOrder(first.getId().toString(), second.getId().toString());

        // The cheque-date range still filters by the date on the paper, alongside.
        List<Map<String, Object>> combined = content(call(accountant, HttpMethod.GET,
                "/api/v1/cheques?depositedFrom=" + firstOn + "&from=" + secondOn + "&to=" + secondOn, null));
        assertThat(combined).extracting(m -> m.get("id")).containsExactly(second.getId().toString());

        // A withdrawn cheque is not deposited any more.
        chequeService.withdraw(second.getId(), ChequeActionRequest.on(secondOn));
        assertThat(content(call(accountant, HttpMethod.GET,
                "/api/v1/cheques?depositedFrom=" + secondOn + "&depositedTo=" + secondOn, null))).isEmpty();
    }

    @Test
    void contractFilterNarrowsTheRegisterToOneContract() {
        UUID other = fixtures.postedLease(fixtures.createUnit(fixtures.property(), "B-" + UUID.randomUUID().toString().substring(0, 6)),
                fixtures.createRenter("Second Tenant"), CONTRACT_DATE, START, END,
                List.of(line("RENT", "12000")), 2, "300010").lease().getId();

        List<Map<String, Object>> all = content(call(accountant, HttpMethod.GET, "/api/v1/cheques?size=50", null));
        assertThat(all).extracting(m -> m.get("leaseId")).contains(leaseId.toString(), other.toString());

        List<Map<String, Object>> one = content(call(accountant, HttpMethod.GET,
                "/api/v1/cheques?size=50&leaseId=" + other, null));
        assertThat(one).hasSize(2).allSatisfy(m -> assertThat(m.get("leaseId")).isEqualTo(other.toString()));
    }

    // ------------------------------------------------------------------
    // replace before deposit
    // ------------------------------------------------------------------

    private Map<String, Object> replacementRow(String number, LocalDate chequeDate, String amount) {
        Map<String, Object> row = new HashMap<>();
        row.put("chequeNumber", number);
        row.put("chequeDate", chequeDate.toString());
        row.put("payeeBank", "Emirates NBD");
        row.put("amount", amount);
        row.put("mode", "PDC");
        // Changeset 210 (9 Dec ruling): a replacement cheque is new paper, so it carries its MICR pair.
        row.put("routingNumber", com.datagami.rentaxis.testsupport.LeaseTestFixtures.ROUTING);
        row.put("draweeAccountNo", com.datagami.rentaxis.testsupport.LeaseTestFixtures.ACCOUNT);
        return row;
    }

    @Test
    void aRegisteredChequeCanBeReplacedBeforeItIsBankedAndTheLedgerStaysWhole() {
        Cheque original = register.get(2);
        BigDecimal pdcBefore = balance(AccountRole.PDC_RECEIVABLE);
        BigDecimal receivableBefore = balance(AccountRole.RENT_RECEIVABLE);
        LocalDate today = LocalDate.now();

        @SuppressWarnings("rawtypes")
        ResponseEntity<List> res = replace(propertyManager, original.getId(),
                Map.of("date", today.toString(), "notes", "Tenant swapped the cheque",
                        "replacements", List.of(replacementRow("700001", original.getChequeDate(),
                                original.getAmount().toPlainString()))));

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).hasSize(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> replacement = (Map<String, Object>) res.getBody().getFirst();
        assertThat(replacement.get("status")).isEqualTo("REGISTERED");
        assertThat(replacement.get("replacesId")).isEqualTo(original.getId().toString());
        assertThat(replacement.get("pdrJournalId")).isNotNull();

        Cheque after = reread(original.getId());
        assertThat(after.getStatus()).isEqualTo(ChequeStatus.REPLACED);
        String pdrStatus = jdbc.queryForObject("select status from journal_entries where id = ?",
                String.class, after.getPdrJournalId());
        assertThat(pdrStatus).isEqualTo("REVERSED");

        // Same amount swapped for the same amount: nothing moves on either account.
        assertThat(balance(AccountRole.PDC_RECEIVABLE)).isEqualByComparingTo(pdcBefore);
        assertThat(balance(AccountRole.RENT_RECEIVABLE)).isEqualByComparingTo(receivableBefore);
    }

    @Test
    void aWithdrawnChequeCanThenBeReplaced() {
        UUID id = depositedFirst();
        chequeService.withdraw(id, ChequeActionRequest.on(reread(id).getDepositedAt()));
        Cheque c = reread(id);

        assertThat(replace(accountant, id, Map.of("replacements", List.of(replacementRow("700002",
                c.getChequeDate().plusDays(10), c.getAmount().toPlainString())))).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(reread(id).getStatus()).isEqualTo(ChequeStatus.REPLACED);
    }

    @Test
    void aReplacementKeepsTheOriginalsRowKind() {
        Cheque original = register.get(2);
        jdbc.update("update cheques set row_kind = 'DEPOSIT' where id = ?", original.getId());

        @SuppressWarnings("rawtypes")
        ResponseEntity<List> res = replace(accountant, original.getId(), Map.of("replacements",
                List.of(replacementRow("700004", original.getChequeDate(), original.getAmount().toPlainString()))));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> made = (Map<String, Object>) res.getBody().getFirst();
        assertThat(made.get("rowKind")).isEqualTo("DEPOSIT");
        assertThat(reread(UUID.fromString((String) made.get("id"))).getRowKind())
                .isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT);
    }

    @Test
    void aChequeReplacedBeforeDepositMustBeReplacedForExactlyItsAmount() {
        Cheque original = register.get(2);
        ResponseEntity<Map> res = call(accountant, HttpMethod.POST, "/api/v1/cheques/" + original.getId() + "/replace",
                Map.of("replacements", List.of(replacementRow("700005", original.getChequeDate(),
                        original.getAmount().subtract(BigDecimal.ONE).toPlainString()))));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(String.valueOf(res.getBody())).contains("exactly its amount");
        assertThat(reread(original.getId()).getStatus()).isEqualTo(ChequeStatus.REGISTERED);
    }

    @Test
    void onlyAChequeIsReplacedBeforeDeposit() {
        var row = new com.datagami.rentaxis.api.dto.lease.ChequeRowInput(null, null, null, null,
                LocalDate.of(2026, 9, 10), null, null, null, new BigDecimal("1500"), null,
                com.datagami.rentaxis.domain.entity.enums.ChequeMode.CASH);
        UUID cashId = chequeService.addRowToPostedLease(leaseId, row).id();
        assertThat(reread(cashId).getStatus()).isEqualTo(ChequeStatus.REGISTERED);

        Map<String, Object> repl = new HashMap<>();
        repl.put("chequeDate", "2026-09-10");
        repl.put("amount", "1500");
        repl.put("mode", "CASH");
        assertThat(call(accountant, HttpMethod.POST, "/api/v1/cheques/" + cashId + "/replace",
                Map.of("replacements", List.of(repl))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reread(cashId).getStatus()).isEqualTo(ChequeStatus.REGISTERED);
    }

    @Test
    void withdrawFallsBackToTheImportedDepositDate() {
        UUID id = depositedFirst();
        LocalDate dep = reread(id).getDepositedAt();
        jdbc.update("update cheques set deposited_at = null, imported_status = 'DEPOSITED', imported_deposited_on = ? where id = ?",
                java.sql.Date.valueOf(dep.plusDays(3)), id);

        assertThat(call(accountant, HttpMethod.PUT, "/api/v1/cheques/" + id + "/withdraw",
                Map.of("date", dep.plusDays(1).toString())).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(call(accountant, HttpMethod.POST, "/api/v1/cheques/withdraw-batch",
                Map.of("chequeIds", List.of(id), "date", dep.plusDays(1).toString())).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reread(id).getStatus()).isEqualTo(ChequeStatus.DEPOSITED);
        assertThat(call(accountant, HttpMethod.PUT, "/api/v1/cheques/" + id + "/withdraw",
                Map.of("date", dep.plusDays(3).toString())).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void withdrawBatchNamesAChequeTheFormerOwnerBanked() {
        UUID id = depositedFirst();
        jdbc.update("update cheques set settled_before_acquisition = true where id = ?", id);
        ResponseEntity<Map> res = call(accountant, HttpMethod.POST, "/api/v1/cheques/withdraw-batch",
                Map.of("chequeIds", List.of(id)));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(String.valueOf(res.getBody())).contains("previous owner");
        assertThat(reread(id).getStatus()).isEqualTo(ChequeStatus.DEPOSITED);
    }

    @Test
    void aDepositedChequeIsNotReplacedUntilItIsWithdrawnOrBounced() {
        UUID id = depositedFirst();
        Cheque c = reread(id);
        assertThat(call(accountant, HttpMethod.POST, "/api/v1/cheques/" + id + "/replace",
                Map.of("replacements", List.of(replacementRow("700003", c.getChequeDate(),
                        c.getAmount().toPlainString())))).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reread(id).getStatus()).isEqualTo(ChequeStatus.DEPOSITED);
    }
}
