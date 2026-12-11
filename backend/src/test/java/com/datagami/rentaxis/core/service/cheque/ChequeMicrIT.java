package com.datagami.rentaxis.core.service.cheque;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.noVatLine;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Changeset 210 (7 Dec 2026 meeting): every cheque carries its MICR line's routing number
 * and the drawer's account number. Well formed wherever typed; required on the details
 * dialog and before a contract is posted; never asked of a cheque stored before.
 */
@org.springframework.context.annotation.Import(com.datagami.rentaxis.testsupport.LaterBusinessDayConfig.class)
@SpringBootTest
class ChequeMicrIT extends AbstractPostgresIT {

    @Autowired LeasePostingService leasePosting;
    @Autowired ChequeGenerationService grid;
    @Autowired ChequeService chequeService;
    @Autowired ChequeDetailsService details;
    @Autowired LeaseService leaseService;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired ChequeRepository chequeRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.datagami.rentaxis.core.service.lease.LeaseVariationService variations;
    @Autowired com.datagami.rentaxis.core.service.lease.LeaseRenewalService renewal;
    @Autowired com.datagami.rentaxis.core.service.lease.LeaseReductionService reductions;

    private LeaseTestFixtures fixtures;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2026, 9, 16);
    private static final LocalDate START = LocalDate.of(2026, 9, 24);
    private static final LocalDate END = LocalDate.of(2027, 9, 23);
    private static final String ROUTING = "302620122";
    private static final String ACCOUNT = "0101234567001";

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, grid, leasePosting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    private UUID draft() {
        return fixtures.draftLease(CONTRACT_DATE, START, END, List.of(line("RENT", "24000")));
    }

    private static ChequeRowInput pdc(String number, LocalDate date, String amount) {
        return new ChequeRowInput(null, null, CONTRACT_DATE, number, date, "Emirates NBD",
                null, null, new BigDecimal(amount), null, ChequeMode.PDC);
    }

    private static ChequeRowInput withId(ChequeRowInput r, UUID id) {
        return new ChequeRowInput(id, r.seqNo(), r.postingDate(), r.chequeNumber(), r.chequeDate(), r.payeeBank(),
                r.payerName(), r.debitAccountId(), r.amount(), r.narration(), r.mode(), r.vatAmount(), r.rowKind(),
                r.draweeAccountNo(), r.routingNumber());
    }

    private static ChequeRowInput cash(LocalDate date, String amount) {
        return new ChequeRowInput(null, null, CONTRACT_DATE, null, date, null,
                null, null, new BigDecimal(amount), null, ChequeMode.CASH);
    }

    @Test
    void theGridStoresBothKeepingLeadingZerosAndRefusesAMalformedOneNamingTheRow() {
        UUID leaseId = draft();
        List<ChequeDTO> saved = grid.saveRows(leaseId, List.of(
                pdc("100001", START, "12000").withMicr("302 620 122", "0101-234567-001"),
                cash(LocalDate.of(2027, 3, 24), "12000").withMicr(ROUTING, null)));
        assertThat(saved.get(0).routingNumber()).isEqualTo(ROUTING);
        assertThat(saved.get(0).draweeAccountNo()).isEqualTo(ACCOUNT);
        // A cash receipt carries no MICR line: a routing number sent with one is not kept.
        assertThat(saved.get(1).routingNumber()).isNull();

        assertThatThrownBy(() -> grid.saveRows(leaseId, List.of(
                pdc("100001", START, "12000").withMicr(ROUTING, ACCOUNT),
                pdc("100002", LocalDate.of(2027, 3, 24), "12000").withMicr("30262012", ACCOUNT))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Row 2: routing number must be exactly 9 digits");
        assertThatThrownBy(() -> grid.saveRows(leaseId, List.of(
                pdc("100001", START, "12000").withMicr(ROUTING, "12AB5678"))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Row 1: account number must be 6 to 23 digits");
    }

    @Test
    void theDraftGridSavesWithoutThemButThePostRefusesUntilEveryChequeHasBoth() {
        UUID leaseId = draft();
        grid.saveRows(leaseId, List.of(
                pdc("100001", START, "12000").withMicr(ROUTING, null),
                pdc("100002", LocalDate.of(2027, 3, 24), "12000")));
        assertThatThrownBy(() -> leasePosting.post(leaseId))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Cheque #1 (100001) has no account number")
                .hasMessageContaining("Cheque #2 (100002) has no routing number");

        List<ChequeDTO> rows = grid.list(leaseId);
        grid.saveRows(leaseId, List.of(
                withId(pdc("100001", START, "12000").withMicr(ROUTING, ACCOUNT), rows.get(0).id()),
                withId(pdc("100002", LocalDate.of(2027, 3, 24), "12000").withMicr(ROUTING, ACCOUNT), rows.get(1).id())));
        leasePosting.post(leaseId);
        assertThat(grid.list(leaseId)).allSatisfy(c -> {
            assertThat(c.status()).isEqualTo(ChequeStatus.REGISTERED);
            assertThat(c.routingNumber()).isEqualTo(ROUTING);
        });
    }

    @Test
    void numberingTheGridFillsTheBooksPairOnRowsThatHaveNone() {
        UUID leaseId = draft();
        grid.saveRows(leaseId, List.of(
                pdc(null, START, "12000").withMicr("033020010", "0190000000001"),
                pdc(null, LocalDate.of(2027, 3, 24), "12000")));
        assertThatThrownBy(() -> grid.generateNumbers(leaseId, "100001", ROUTING, null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("account number is required");
        List<ChequeDTO> numbered = grid.generateNumbers(leaseId, "100001", ROUTING, ACCOUNT);
        // The row typed from its own paper keeps it; the blank one takes the book's.
        assertThat(numbered).extracting(ChequeDTO::routingNumber).containsExactly("033020010", ROUTING);
        assertThat(numbered).extracting(ChequeDTO::draweeAccountNo).containsExactly("0190000000001", ACCOUNT);
        leasePosting.post(leaseId);
    }

    @Test
    void aCashOnlyGridPostsWithoutThem() {
        UUID leaseId = draft();
        grid.saveRows(leaseId, List.of(cash(START, "24000")));
        leasePosting.post(leaseId);
        assertThat(grid.list(leaseId)).singleElement()
                .satisfies(c -> assertThat(c.status()).isEqualTo(ChequeStatus.REGISTERED));
    }

    /** A contract posted before changeset 210: its cheques have neither, and every lifecycle step still works. */
    private UUID legacyPostedLease() {
        UUID leaseId = draft();
        grid.saveRows(leaseId, List.of(
                pdc("100001", START, "12000").withMicr(ROUTING, ACCOUNT),
                pdc("100002", LocalDate.of(2027, 3, 24), "12000").withMicr(ROUTING, ACCOUNT)));
        leasePosting.post(leaseId);
        jdbc.update("UPDATE cheques SET routing_number = NULL, drawee_account_no = NULL WHERE lease_id = ?", leaseId);
        return leaseId;
    }

    @Test
    void aLegacyChequeWithoutThemDepositsClearsAndBounces() {
        UUID leaseId = legacyPostedLease();
        List<Cheque> cheques = tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(leaseId));
        assertThat(cheques).allSatisfy(c -> assertThat(c.getRoutingNumber()).isNull());

        chequeService.deposit(cheques.get(0).getId(), ChequeActionRequest.on(START));
        chequeService.clear(cheques.get(0).getId(), ChequeActionRequest.on(START.plusDays(1)));
        chequeService.deposit(cheques.get(1).getId(), ChequeActionRequest.on(LocalDate.of(2027, 3, 24)));
        chequeService.bounce(cheques.get(1).getId(), ChequeActionRequest.on(LocalDate.of(2027, 3, 26)));

        assertThat(grid.list(leaseId)).extracting(ChequeDTO::status)
                .containsExactly(ChequeStatus.CLEARED, ChequeStatus.BOUNCED);
    }

    @Test
    void theDetailsDialogRequiresBothOnceItTouchesThemAndLeavesALegacyChequeAloneOtherwise() {
        UUID leaseId = legacyPostedLease();
        UUID id = grid.list(leaseId).get(0).id();

        // An edit that does not touch the bank fields (an older client) is not retro-blocked.
        ChequeDTO dated = details.updateDetails(id, new ChequeRowInput(null, null, null, null,
                START.plusDays(2), null, null, null, null, null, null));
        assertThat(dated.chequeDate()).isEqualTo(START.plusDays(2));

        // Touching one of them asks for the pair.
        assertThatThrownBy(() -> details.updateDetails(id, new ChequeRowInput(null, null, null, "100001",
                null, null, null, null, null, null, null).withMicr(ROUTING, "")))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("account number is required");
        assertThatThrownBy(() -> details.updateDetails(id, new ChequeRowInput(null, null, null, "100001",
                null, null, null, null, null, null, null).withMicr("12345", ACCOUNT)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("routing number must be exactly 9 digits");

        ChequeDTO saved = details.updateDetails(id, new ChequeRowInput(null, null, null, "100001",
                null, null, null, null, null, null, null).withMicr(ROUTING, ACCOUNT));
        assertThat(saved.routingNumber()).isEqualTo(ROUTING);
        assertThat(saved.draweeAccountNo()).isEqualTo(ACCOUNT);
    }

    /** Review of #526: the web dialog sends null for a MICR field the user did not change. */
    @Test
    void aDetailsEditThatSendsNeitherFieldLeavesThePairAloneAndSucceeds() {
        UUID legacy = legacyPostedLease();
        UUID legacyId = grid.list(legacy).get(0).id();
        ChequeDTO edited = details.updateDetails(legacyId, new ChequeRowInput(null, null, null, "100009",
                START.plusDays(3), "Mashreq", null, null, null, null, null));
        assertThat(edited.chequeNumber()).isEqualTo("100009");
        assertThat(edited.chequeDate()).isEqualTo(START.plusDays(3));
        assertThat(edited.routingNumber()).as("a legacy cheque stays without them").isNull();
        assertThat(edited.draweeAccountNo()).isNull();
    }

    @Test
    void aDetailsEditThatSendsNeitherFieldKeepsAStoredPair() {
        UUID current = draft();
        grid.saveRows(current, List.of(pdc("200001", START, "24000").withMicr(ROUTING, ACCOUNT)));
        leasePosting.post(current);
        UUID currentId = grid.list(current).get(0).id();
        ChequeDTO dated = details.updateDetails(currentId, new ChequeRowInput(null, null, null, null,
                START.plusDays(1), null, null, null, null, null, null));
        assertThat(dated.chequeDate()).isEqualTo(START.plusDays(1));
        assertThat(dated.routingNumber()).as("a stored pair is kept").isEqualTo(ROUTING);
        assertThat(dated.draweeAccountNo()).isEqualTo(ACCOUNT);
    }

    // ------------------------------------------------------------------
    // Client ruling 9 Dec 2026: every door that registers a new cheque on a posted
    // contract asks for the pair, as the first post does.
    // ------------------------------------------------------------------

    private static final LocalDate ADMIN_CHEQUE = LocalDate.of(2026, 9, 11);
    private static final LocalDate RENT_1 = LocalDate.of(2026, 10, 2);
    private static final LocalDate RENT_2 = LocalDate.of(2027, 1, 2);
    private static final LocalDate RENT_3 = LocalDate.of(2027, 4, 2);
    private static final LocalDate RENT_4 = LocalDate.of(2027, 7, 2);
    private static final LocalDate SIGNED = LocalDate.of(2027, 2, 20);
    private static final LocalDate EFFECTIVE = LocalDate.of(2027, 3, 1);

    /** LeaseReductionIT's sample: rent 51,000 in four cheques and a 2,000 admin fee, posted. */
    private UUID postedSample() {
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, END,
                List.of(line("RENT", "51000"), noVatLine("ADMIN_FEE", "2000")));
        grid.saveRows(leaseId, List.of(
                pdc("300040", ADMIN_CHEQUE, "2000").withMicr(ROUTING, ACCOUNT),
                pdc("300041", RENT_1, "12750").withMicr(ROUTING, ACCOUNT),
                pdc("300042", RENT_2, "12750").withMicr(ROUTING, ACCOUNT),
                pdc("300043", RENT_3, "12750").withMicr(ROUTING, ACCOUNT),
                pdc("300044", RENT_4, "12750").withMicr(ROUTING, ACCOUNT)));
        leasePosting.post(leaseId);
        return leaseId;
    }

    private Cheque chequeOn(UUID leaseId, LocalDate chequeDate) {
        return tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(leaseId)).stream()
                .filter(c -> chequeDate.equals(c.getChequeDate()) && c.getSeqNo() <= 5).findFirst().orElseThrow();
    }

    private long registeredRows(UUID leaseId) {
        return jdbc.queryForObject("select count(*) from cheques where lease_id = ? and status <> 'DRAFT'", Long.class, leaseId);
    }

    /** A new cheque row for a posted contract, numbered, without its MICR pair. */
    private static ChequeRowInput newPdc(String number, LocalDate date, String amount) {
        return new ChequeRowInput(null, null, null, number, date, "Emirates NBD", null, null,
                new BigDecimal(amount), null, ChequeMode.PDC);
    }

    private static org.assertj.core.api.AbstractThrowableAssert<?, ? extends Throwable> refusedForMicr(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String which) {
        return assertThatThrownBy(call)
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining(which + ": routing number is required")
                .hasMessageContaining("account number is required")
                .hasMessageContaining("needs the routing and account numbers from its MICR line before it is registered");
    }

    @Test
    void anAddendumChequeNeedsBothNumbers() {
        UUID leaseId = postedSample();
        long before = registeredRows(leaseId);
        java.util.function.Function<ChequeRowInput, com.datagami.rentaxis.api.dto.lease.AddChargeRequest> addendum = row ->
                new com.datagami.rentaxis.api.dto.lease.AddChargeRequest(EFFECTIVE, SIGNED, null, "Parking bay P-12",
                        List.of(line("PARKING_FEE", "6000")), List.of(row));

        refusedForMicr(() -> variations.addCharge(leaseId, addendum.apply(newPdc("500001", EFFECTIVE, "6000"))),
                "Cheque #6 (500001)");
        assertThat(registeredRows(leaseId)).as("nothing registered").isEqualTo(before);

        variations.addCharge(leaseId, addendum.apply(newPdc("500001", EFFECTIVE, "6000").withMicr(ROUTING, ACCOUNT)));
        assertThat(registeredRows(leaseId)).isEqualTo(before + 1);
    }

    @Test
    void anExtensionChequeNeedsBothNumbers() {
        UUID leaseId = postedSample();
        long before = registeredRows(leaseId);
        java.util.function.Function<ChequeRowInput, com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest> extension = row ->
                new com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest(LocalDate.of(2027, 12, 31), null,
                        List.of(new com.datagami.rentaxis.api.dto.lease.LeaseLineInput(null, "RENT", new BigDecimal("13900"),
                                BigDecimal.ZERO, null, null, null, null, null)),
                        List.of(row));

        refusedForMicr(() -> renewal.extend(leaseId, extension.apply(newPdc("500002", LocalDate.of(2027, 10, 2), "13900"))),
                "Cheque #6 (500002)");
        assertThat(registeredRows(leaseId)).isEqualTo(before);

        renewal.extend(leaseId, extension.apply(newPdc("500002", LocalDate.of(2027, 10, 2), "13900").withMicr(ROUTING, ACCOUNT)));
        assertThat(registeredRows(leaseId)).isEqualTo(before + 1);
    }

    @Test
    void aCreditAddendumsReplacementChequeNeedsBothNumbers() {
        UUID leaseId = postedSample();
        UUID rentLine = tx.execute(s -> leaseService.getLines(leaseId)).stream()
                .filter(l -> "RENT".equals(l.chargeTypeCode())).map(com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::id)
                .findFirst().orElseThrow();
        UUID july = chequeOn(leaseId, RENT_4).getId();
        java.util.function.Function<ChequeRowInput, com.datagami.rentaxis.api.dto.lease.ReduceLeaseRequest> reduction = row ->
                new com.datagami.rentaxis.api.dto.lease.ReduceLeaseRequest(EFFECTIVE, SIGNED, "Rent renegotiated", null,
                        List.of(new com.datagami.rentaxis.api.dto.lease.ReduceLeaseRequest.LineReduction(rentLine,
                                new BigDecimal("39000"))), "CHEQUES", List.of(july), List.of(row));

        refusedForMicr(() -> reductions.reduce(leaseId, reduction.apply(newPdc("500003", RENT_4, "5944.52"))),
                "Cheque #6 (500003)");
        assertThat(chequeOn(leaseId, RENT_4).getStatus()).as("not handed back").isEqualTo(ChequeStatus.REGISTERED);

        reductions.reduce(leaseId, reduction.apply(newPdc("500003", RENT_4, "5944.52").withMicr(ROUTING, ACCOUNT)));
        assertThat(chequeOn(leaseId, RENT_4).getStatus()).isEqualTo(ChequeStatus.RETURNED);
    }

    @Test
    void aReplacementChequeIsNewPaperAndNeedsBothNumbers() {
        UUID leaseId = postedSample();
        UUID april = chequeOn(leaseId, RENT_3).getId();

        refusedForMicr(() -> chequeService.replace(april, new com.datagami.rentaxis.api.dto.cheque.ReplaceChequeRequest(
                List.of(newPdc("500004", RENT_3, "12750")), SIGNED, "Swapped before deposit")), "The replacement (500004)");
        assertThat(chequeOn(leaseId, RENT_3).getStatus()).isEqualTo(ChequeStatus.REGISTERED);
        // Two replacements: each is named.
        assertThatThrownBy(() -> chequeService.replace(april, new com.datagami.rentaxis.api.dto.cheque.ReplaceChequeRequest(
                List.of(newPdc("500005", RENT_3, "6375").withMicr(ROUTING, ACCOUNT), newPdc("500006", RENT_3, "6375")
                        .withMicr(null, ACCOUNT)), SIGNED, null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Replacement 2 (500006): routing number is required")
                .hasMessageNotContaining("Replacement 1");

        List<ChequeDTO> made = chequeService.replace(april, new com.datagami.rentaxis.api.dto.cheque.ReplaceChequeRequest(
                List.of(newPdc("500004", RENT_3, "12750").withMicr(ROUTING, ACCOUNT)), SIGNED, "Swapped before deposit"));
        assertThat(made).singleElement().satisfies(c -> {
            assertThat(c.status()).isEqualTo(ChequeStatus.REGISTERED);
            assertThat(c.routingNumber()).isEqualTo(ROUTING);
            assertThat(c.draweeAccountNo()).isEqualTo(ACCOUNT);
        });
        assertThat(chequeOn(leaseId, RENT_3).getStatus()).isEqualTo(ChequeStatus.REPLACED);
    }

    @Test
    void switchingARowFromChequeToCashDropsItsPair() {
        UUID leaseId = draft();
        List<ChequeDTO> saved = grid.saveRows(leaseId, List.of(pdc("100001", START, "24000").withMicr(ROUTING, ACCOUNT)));
        assertThat(saved.get(0).draweeAccountNo()).isEqualTo(ACCOUNT);
        // The same row, now cash, sent as the grid sends it (the pair still in the payload).
        List<ChequeDTO> cash = grid.saveRows(leaseId, List.of(withId(
                new ChequeRowInput(null, null, CONTRACT_DATE, null, START, null, null, null, new BigDecimal("24000"), null,
                        ChequeMode.CASH).withMicr(ROUTING, ACCOUNT), saved.get(0).id())));
        assertThat(cash).singleElement().satisfies(c -> {
            assertThat(c.routingNumber()).isNull();
            assertThat(c.draweeAccountNo()).isNull();
        });
        // Back to a cheque with nothing typed: the old pair does not come back.
        List<ChequeDTO> back = grid.saveRows(leaseId, List.of(withId(pdc("100001", START, "24000"), saved.get(0).id())));
        assertThat(back.get(0).routingNumber()).isNull();
        assertThat(back.get(0).draweeAccountNo()).isNull();
    }
}
