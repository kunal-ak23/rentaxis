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
}
