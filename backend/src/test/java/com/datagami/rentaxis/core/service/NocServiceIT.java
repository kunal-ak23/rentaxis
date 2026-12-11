package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.SaveSettlementDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.noc.CreateNocRequest;
import com.datagami.rentaxis.api.dto.noc.NocBlockerDTO;
import com.datagami.rentaxis.api.dto.noc.NocEligibilityDTO;
import com.datagami.rentaxis.api.dto.noc.NocRequestDTO;
import com.datagami.rentaxis.api.dto.settlement.FinalizeSettlementRequest;
import com.datagami.rentaxis.api.dto.settlement.SettlementPaymentRequest;
import com.datagami.rentaxis.api.exception.AccessDeniedException;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeaseClosureService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.lease.LeaseTransferService;
import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.lease.TransferLeaseRequest;
import com.datagami.rentaxis.api.dto.noc.NocPendingItemDTO;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.noc.NocService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.LeaseDocument;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.DeductionCategory;
import com.datagami.rentaxis.domain.entity.enums.DocumentType;
import com.datagami.rentaxis.domain.entity.enums.LineItemType;
import com.datagami.rentaxis.domain.entity.enums.NocReason;
import com.datagami.rentaxis.domain.entity.enums.NocStatus;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseDocumentRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LaterBusinessDayConfig;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import com.datagami.rentaxis.testsupport.TestIdentities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.Year;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.noVatLine;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * No Objection Certificates (final settlement brief, 4 Dec 2026): the gate (zero balance and
 * no pending cheque, asked at request, check and approval), the three-person rule, the
 * organisation boundary, the NOC-yy/n series and the certificate itself.
 *
 * <p>The fixture is {@code TerminationSettlementIT}'s contract: 51,000 of rent over 24 Sep 2026
 * to 23 Sep 2027, a 2,000 admin fee and a 3,000 deposit, four rent cheques of 12,750 (2 Oct,
 * 2 Jan, 2 Apr, 2 Jul). Admin, deposit and the October cheque clear. The January cheque is
 * left on the register so each test decides its fate; recognition runs to 31 Jan and the
 * lease is terminated on 15 Feb, which earns 20,260.27.</p>
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest
class NocServiceIT extends AbstractPostgresIT {

    @Autowired NocService noc;
    @Autowired SettlementService settlement;
    @Autowired LeaseTerminationService termination;
    @Autowired LeaseTransferService transfers;
    @Autowired RecognitionService recognition;
    @Autowired ChequeService chequeService;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired LeasePostingService posting;
    @Autowired LeaseService leaseService;
    @Autowired LeaseClosureService closure;
    @Autowired AccountResolver resolver;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired ChequeRepository chequeRepo;
    @Autowired LeaseRepository leaseRepo;
    @Autowired LeaseDocumentRepository documentRepo;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ContractGenerationService contractDocuments;
    @Autowired com.datagami.rentaxis.domain.repository.NocRequestRepository nocRepo;
    @Autowired com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository assignments;

    private LeaseTestFixtures fixtures;
    private UUID maker;
    private UUID checker;
    private UUID approver;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2026, 9, 16);
    private static final LocalDate START = LocalDate.of(2026, 9, 24);
    private static final LocalDate END = LocalDate.of(2027, 9, 23);
    private static final LocalDate ADMIN_CHEQUE = LocalDate.of(2026, 9, 11);
    private static final LocalDate DEPOSIT_CHEQUE = LocalDate.of(2026, 9, 12);
    private static final LocalDate RENT_1 = LocalDate.of(2026, 10, 2);
    private static final LocalDate RENT_2 = LocalDate.of(2027, 1, 2);
    private static final LocalDate RENT_3 = LocalDate.of(2027, 4, 2);
    private static final LocalDate RENT_4 = LocalDate.of(2027, 7, 2);
    private static final LocalDate RECOGNISED_TO = LocalDate.of(2027, 1, 31);
    private static final LocalDate T = LocalDate.of(2027, 2, 15);
    private static final LocalDate SETTLED_ON = LocalDate.of(2027, 2, 20);

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, posting);
        maker = TestIdentities.user(userRepo, UserRole.PROPERTY_MANAGER, fixtures.tenantId());
        checker = TestIdentities.user(userRepo, UserRole.ACCOUNTANT, fixtures.tenantId());
        approver = TestIdentities.user(userRepo, UserRole.TENANT_ADMIN, fixtures.tenantId());
        // The requester manages this building: a property manager sees only the buildings assigned to them.
        com.datagami.rentaxis.domain.entity.UserPropertyAssignment assignment =
                new com.datagami.rentaxis.domain.entity.UserPropertyAssignment();
        assignment.setUserId(maker);
        assignment.setPropertyId(fixtures.property().getId());
        assignments.save(assignment);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ fixture

    private UUID postedContract(Unit unit, Renter renter, String numbers) {
        fixtures.asTenantAdmin();
        UUID leaseId = fixtures.draftLease(unit, renter, CONTRACT_DATE, START, END,
                List.of(line("RENT", "51000"), noVatLine("ADMIN_FEE", "2000"), line("SECURITY_DEPOSIT", "3000")));
        chequeGeneration.saveRows(leaseId, List.of(
                row(numbers + "40", ADMIN_CHEQUE, ADMIN_CHEQUE, "2000"),
                row(numbers + "45", DEPOSIT_CHEQUE, DEPOSIT_CHEQUE, "3000"),
                row(numbers + "41", CONTRACT_DATE, RENT_1, "12750"),
                row(numbers + "42", CONTRACT_DATE, RENT_2, "12750"),
                row(numbers + "43", CONTRACT_DATE, RENT_3, "12750"),
                row(numbers + "44", CONTRACT_DATE, RENT_4, "12750")));
        posting.post(leaseId);
        clear(chequeOn(leaseId, ADMIN_CHEQUE));
        clear(chequeOn(leaseId, DEPOSIT_CHEQUE));
        clear(chequeOn(leaseId, RENT_1));
        return leaseId;
    }

    private UUID postedContract() {
        return postedContract(fixtures.unit(), fixtures.renter(), "1000");
    }

    /** Terminated on 15 Feb with the January cheque kept (still pending) and April/July handed back. */
    private UUID terminatedKeepingJanuary(UUID leaseId) {
        fixtures.asTenantAdmin();
        recognition.runTo(RECOGNISED_TO, false);
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Tenant relocating"), null);
        recognition.runForEndedLease(leaseId, SETTLED_ON);
        return leaseId;
    }

    /** Terminated on 15 Feb with every uncleared cheque handed back, January included: the tenant owes 7,510.27. */
    private UUID terminatedReturningJanuary() {
        return terminatedReturningJanuary(postedContract());
    }

    private UUID terminatedReturningJanuary(UUID leaseId) {
        fixtures.asTenantAdmin();
        recognition.runTo(RECOGNISED_TO, false);
        termination.terminate(leaseId, new TerminateLeaseRequest(T, List.of(
                chequeOn(leaseId, RENT_2).getId(), chequeOn(leaseId, RENT_3).getId(), chequeOn(leaseId, RENT_4).getId()),
                null, "Tenant relocating"), null);
        recognition.runForEndedLease(leaseId, SETTLED_ON);
        return leaseId;
    }

    /** Terminated, the January cheque cleared, nothing owed: the landlord owes a credit and the deposit. Not settled yet. */
    private UUID vacatedNotSettled() {
        UUID leaseId = terminatedKeepingJanuary(postedContract());
        clear(chequeOn(leaseId, RENT_2));
        return leaseId;
    }

    /**
     * A contract that is clear and settled: vacated on 15 Feb, the January cheque cleared and
     * the move-out settlement finalised, refunding the credit and the deposit.
     */
    private UUID clearContract() {
        return finalised(vacatedNotSettled());
    }

    /** The move-out settlement, with no deductions, finalised on 20 Feb (a refund paid from the bank). */
    private UUID finalised(UUID leaseId) {
        fixtures.asTenantAdmin();
        settlement.saveDraft(leaseId, new SaveSettlementDTO(), null);
        UUID bank = tx.execute(s -> resolver.resolve(AccountRole.BANK, fixtures.property().getId()).getId());
        settlement.finalizeSettlement(leaseId, new FinalizeSettlementRequest(SETTLED_ON, bank, true), null);
        return leaseId;
    }

    /** A second contract for the same renter, on unit 102, posted with its own cheque numbers. */
    private UUID secondContractOfSameRenter() {
        Unit second = fixtures.createUnit(fixtures.property(), "102");
        return postedContract(second, fixtures.renter(), "2000");
    }

    private void bounce(Cheque cheque) {
        fixtures.asTenantAdmin();
        chequeService.deposit(cheque.getId(), ChequeActionRequest.on(cheque.getChequeDate()));
        chequeService.bounce(cheque.getId(), ChequeActionRequest.on(cheque.getChequeDate().plusDays(3)));
    }

    private static ChequeRowInput row(String number, LocalDate postingDate, LocalDate chequeDate, String amount) {
        return new ChequeRowInput(null, null, postingDate, number, chequeDate, "Emirates NBD",
                null, null, new BigDecimal(amount), null, null).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT);
    }

    private void clear(Cheque cheque) {
        fixtures.asTenantAdmin();
        chequeService.deposit(cheque.getId(), ChequeActionRequest.on(cheque.getChequeDate()));
        chequeService.clear(cheque.getId(), ChequeActionRequest.on(cheque.getChequeDate()));
    }

    private Cheque chequeOn(UUID leaseId, LocalDate chequeDate) {
        return tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(leaseId)).stream()
                .filter(c -> chequeDate.equals(c.getChequeDate()))
                .findFirst().orElseThrow(() -> new AssertionError("No cheque dated " + chequeDate));
    }

    private BigDecimal receivable(UUID leaseId) {
        return tx.execute(s -> closure.receivableBalance(leaseRepo.findById(leaseId).orElseThrow()));
    }

    private static void as(UUID user, UserRole role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                user.toString(), null, List.of(new SimpleGrantedAuthority("ROLE_" + role.name()))));
    }

    private NocEligibilityDTO eligibility(UUID leaseId) {
        as(maker, UserRole.PROPERTY_MANAGER);
        return noc.eligibility(leaseId);
    }

    private static List<String> codes(NocEligibilityDTO e) {
        return e.blockers().stream().map(NocBlockerDTO::code).toList();
    }

    private NocRequestDTO requested(UUID leaseId) {
        as(maker, UserRole.PROPERTY_MANAGER);
        return noc.request(leaseId, null);
    }

    private NocRequestDTO checked(UUID leaseId) {
        NocRequestDTO r = requested(leaseId);
        as(checker, UserRole.ACCOUNTANT);
        return noc.check(r.id(), "Ledger flat");
    }

    private NocRequestDTO issued(UUID leaseId) {
        NocRequestDTO r = checked(leaseId);
        as(approver, UserRole.TENANT_ADMIN);
        return noc.approve(r.id());
    }

    private static String blockedCode(Throwable e) {
        return ((BusinessRuleViolationException) e).getCode();
    }

    // ------------------------------------------------------------------ the gate

    @Test
    void anOutstandingBalanceBlocksUntilItIsPaid() {
        UUID leaseId = terminatedReturningJanuary();
        assertThat(receivable(leaseId)).as("earned 20,260.27, only October's 12,750 kept").isEqualByComparingTo("7510.27");

        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(e.eligible()).isFalse();
        assertThat(codes(e)).containsExactly("BALANCE_OUTSTANDING", "NOT_SETTLED");
        assertThat(e.blockers().get(0).message()).isEqualTo("Balance AED 7,510.27 outstanding");
        assertThat(e.blockers().get(0).amount()).isEqualByComparingTo("7510.27");
        assertThat(e.suggestedReason()).isEqualTo(NocReason.TERMINATION);
        assertThat(e.suggestedMoveOutDate()).isEqualTo(T);
        as(maker, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.request(leaseId, null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("Balance AED 7,510.27 outstanding")
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.blocked"));

        // Settled: finalise puts the balance on a cash row (still due), paying it clears it.
        fixtures.asTenantAdmin();
        settlement.saveDraft(leaseId, new SaveSettlementDTO(), null);
        var done = settlement.finalizeSettlement(leaseId, new FinalizeSettlementRequest(SETTLED_ON, null, false), null);
        assertThat(done.getBalanceDue()).isEqualByComparingTo("7510.27");
        NocEligibilityDTO due = eligibility(leaseId);
        assertThat(codes(due)).containsExactly("PENDING_PAYMENTS");
        assertThat(due.blockers().get(0).message()).startsWith("1 payment due: Cash").contains("AED 7,510.27");

        fixtures.asTenantAdmin();
        UUID bank = tx.execute(s -> resolver.resolve(AccountRole.BANK, fixtures.property().getId()).getId());
        settlement.recordPayment(leaseId, new SettlementPaymentRequest(ChequeMode.CASH, new BigDecimal("7510.27"),
                SETTLED_ON.plusDays(2), bank, null, null, null, "Paid at the counter"));
        NocEligibilityDTO paid = eligibility(leaseId);
        assertThat(paid.blockers()).as("paid in full; the 3,000 deposit still to refund does not block").isEmpty();
        assertThat(paid.eligible()).isTrue();
        assertThat(requested(leaseId).status()).isEqualTo(NocStatus.REQUESTED);
    }

    @Test
    void aPendingChequeBlocksEvenWithNothingOwedAndClearingItReleasesTheNoc() {
        UUID leaseId = postedContract();
        NocEligibilityDTO live = eligibility(leaseId);
        assertThat(codes(live)).containsExactly("PENDING_CHEQUES", "NOT_SETTLED");
        assertThat(live.blockers().get(0).message()).isEqualTo("3 cheques pending: #100042 (02/01/2027) AED 12,750.00, "
                + "#100043 (02/04/2027) AED 12,750.00, #100044 (02/07/2027) AED 12,750.00");
        assertThat(live.blockers().get(0).items()).hasSize(3);
        assertThat(live.suggestedReason()).isEqualTo(NocReason.NORMAL_VACATING);

        // Termination: April and July handed back, January kept on the register.
        terminatedKeepingJanuary(leaseId);
        assertThat(receivable(leaseId)).as("the landlord owes: −5,239.73").isNegative();
        NocEligibilityDTO kept = eligibility(leaseId);
        assertThat(codes(kept)).as("a credit balance does not block; the pending PDC does")
                .containsExactly("PENDING_CHEQUES", "NOT_SETTLED");
        assertThat(kept.blockers().get(0).message()).isEqualTo("1 cheque pending: #100042 (02/01/2027) AED 12,750.00");
        as(maker, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.request(leaseId, null)).isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("1 cheque pending: #100042");

        clear(chequeOn(leaseId, RENT_2));
        assertThat(codes(eligibility(leaseId))).as("nothing owed, but the move-out is not settled yet")
                .containsExactly("NOT_SETTLED");
        assertThat(eligibility(leaseId).receivableBalance()).as("a credit, the landlord's to refund").isNegative();
        finalised(leaseId);
        NocEligibilityDTO clear = eligibility(leaseId);
        assertThat(clear.eligible()).as("termination case: future PDCs returned, nothing owed, settled").isTrue();
    }

    @Test
    void aBouncedChequeBlocksAndTheBalanceItLeavesIsNamed() {
        UUID leaseId = terminatedKeepingJanuary(postedContract());
        bounce(chequeOn(leaseId, RENT_2));

        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(codes(e)).containsExactly("BALANCE_OUTSTANDING", "BOUNCED_CHEQUES", "NOT_SETTLED");
        assertThat(e.blockers().get(1).message()).isEqualTo("1 bounced cheque not replaced: #100042 (02/01/2027) AED 12,750.00");
    }

    @Test
    void aDraftSettlementWithDeductionsBlocksUntilFinalisedAndCollected() {
        UUID leaseId = vacatedNotSettled();
        fixtures.asTenantAdmin();
        SaveSettlementDTO draft = new SaveSettlementDTO();
        SaveSettlementDTO.DeductionItemDTO damage = new SaveSettlementDTO.DeductionItemDTO();
        damage.setType(LineItemType.DEDUCTION);
        damage.setCategory(DeductionCategory.PROPERTY_DAMAGE);
        damage.setDescription("damage");
        damage.setAmount(new BigDecimal("10000"));
        draft.setDeductions(List.of(damage));
        settlement.saveDraft(leaseId, draft, null);

        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(codes(e)).containsExactly("SETTLEMENT_DRAFT");
        assertThat(e.blockers().get(0).message()).isEqualTo("Settlement not finalised: deductions AED 10,000.00 still to be charged");
    }

    @Test
    void aTenantHoldingOverWaitsForTheMoveOutAndTheOverstayIsSuggested() {
        UUID leaseId = postedContract();
        clear(chequeOn(leaseId, RENT_2));
        clear(chequeOn(leaseId, RENT_3));
        clear(chequeOn(leaseId, RENT_4));
        tx.executeWithoutResult(s -> {
            var lease = leaseRepo.findById(leaseId).orElseThrow();
            lease.setStatus(com.datagami.rentaxis.domain.entity.enums.LeaseStatus.ON_HOLD);
            leaseRepo.save(lease);
        });

        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(codes(e)).as("every cheque cleared, but the tenant is still in")
                .containsExactly("HOLDING_OVER", "NOT_SETTLED");
        assertThat(e.suggestedReason()).isEqualTo(NocReason.OVERSTAY);
    }

    // ------------------------------------------------------------------ the move-out settlement (review r1, fix 1)

    @Test
    void aRunningContractPaidUpEarlyHasNoNocUntilItsMoveOutIsSettled() {
        UUID leaseId = postedContract();
        clear(chequeOn(leaseId, RENT_2));
        clear(chequeOn(leaseId, RENT_3));
        clear(chequeOn(leaseId, RENT_4));
        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(codes(e)).as("every cheque cleared months early: the tenancy is still running")
                .containsExactly("NOT_SETTLED");
        assertThat(e.blockers().get(0).message()).isEqualTo("The move-out settlement has not been finalised");
        as(maker, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.request(leaseId, null)).isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("The move-out settlement has not been finalised");
    }

    @Test
    void aMoveOutDateStillAheadBlocksEvenWhenSettled() {
        UUID leaseId = clearContract();
        assertThat(eligibility(leaseId).eligible()).isTrue();
        LocalDate ahead = LaterBusinessDayConfig.TODAY.plusDays(10);
        jdbc.update("update leases set terminated_on = ? where id = ?", ahead, leaseId);
        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(codes(e)).containsExactly("NOT_MOVED_OUT");
        assertThat(e.blockers().get(0).message()).contains("has not been reached");
    }

    @Test
    void aRenewedContractIsRefusedOnItsOwn() {
        UUID leaseId = postedContract();
        clear(chequeOn(leaseId, RENT_2));
        clear(chequeOn(leaseId, RENT_3));
        clear(chequeOn(leaseId, RENT_4));
        jdbc.update("update leases set status = 'RENEWED' where id = ?", leaseId);
        assertThat(codes(eligibility(leaseId))).as("the tenant stays on under the successor").containsExactly("RENEWED");
    }

    // ------------------------------------------------------------------ the renter's other contracts (fix 2)

    @Test
    void anotherContractOfTheRenterOwingRentBlocksButItsFuturePdcsDoNot() {
        UUID leaseId = clearContract();
        UUID other = secondContractOfSameRenter();
        assertThat(eligibility(leaseId).eligible())
                .as("the other contract is live with three post-dated cheques: keeping a unit is normal").isTrue();

        // The other contract is terminated with its January cheque handed back: it owes 7,510.27.
        UUID otherTerminated = terminatedReturningJanuary(other);
        assertThat(receivable(otherTerminated)).isEqualByComparingTo("7510.27");
        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(codes(e)).containsExactly("OTHER_CONTRACTS");
        NocBlockerDTO b = e.blockers().get(0);
        assertThat(b.message()).startsWith("1 other contract of this tenant owes money: ")
                .contains("Unit 102").contains("balance AED 7,510.27");
        assertThat(b.items()).extracting(i -> i.id()).containsExactly(other);
        assertThat(b.items().get(0).bounced()).isZero();
        assertThat(b.items().get(0).balanceUnknown()).isFalse();
        assertThat(b.amount()).isEqualByComparingTo("7510.27");
    }

    @Test
    void anotherContractWithABouncedChequeBlocksAndAnotherOrganisationNeverCounts() {
        UUID leaseId = clearContract();
        UUID other = secondContractOfSameRenter();
        bounce(chequeOn(other, RENT_2));
        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(codes(e)).containsExactly("OTHER_CONTRACTS");
        assertThat(e.blockers().get(0).message()).contains("1 bounced cheque not replaced");
        // The screen says why in its own language: the item carries the count, not only the English sentence.
        assertThat(e.blockers().get(0).items()).singleElement()
                .satisfies(i -> assertThat(i.bounced()).isEqualTo(1));

        // The same renter row, but the contract now belongs to another organisation: it never counts.
        UUID otherOrg = TestIdentities.org(orgRepo);
        jdbc.update("update leases set tenant_id = ? where id = ?", otherOrg, other);
        assertThat(eligibility(leaseId).eligible()).isTrue();
    }

    // ------------------------------------------------------------------ property scope (review r2, item 1)

    @Test
    void anotherContractInABuildingTheManagerDoesNotManageBlocksButIsNotNamed() {
        UUID leaseId = clearContract();
        // The same renter rents in a second building, which the requesting manager is not assigned to.
        Unit elsewhere = tx.execute(s -> fixtures.createUnit(fixtures.createProperty("ELSE"), "E-9"));
        UUID other = postedContract(elsewhere, fixtures.renter(), "3000");
        UUID owing = terminatedReturningJanuary(other);
        assertThat(receivable(owing)).isEqualByComparingTo("7510.27");

        // The manager: still blocked, told only that a contract in another building owes.
        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(codes(e)).containsExactly("OTHER_CONTRACTS");
        NocBlockerDTO b = e.blockers().get(0);
        assertThat(b.message()).isEqualTo("1 other contract of this tenant owes money: "
                + "1 other contract in a building you do not manage owes money");
        assertThat(b.amount()).as("no figure from a building they cannot read").isZero();
        assertThat(b.args()).containsEntry("count", 1).containsEntry("amount", "0.00");
        assertThat(b.items()).singleElement().satisfies(i -> {
            assertThat(i.id()).isNull();
            assertThat(i.reference()).isNull();
            assertThat(i.amount()).isNull();
            assertThat(i.status()).isNull();
            assertThat(i.bounced()).isNull();
            assertThat(i.balanceUnknown()).isNull();
            assertThat(i.redactedCount()).isEqualTo(1);
        });
        assertThat(String.valueOf(b)).doesNotContain(other.toString()).doesNotContain("E-9")
                .doesNotContain("7,510.27").doesNotContain("7510.27");

        // The request's refusal carries the same redacted blocker, in its message and in its args.
        as(maker, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.request(leaseId, null)).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> {
                    assertThat(blockedCode(ex)).isEqualTo("noc.blocked");
                    assertThat(ex.getMessage()).contains("in a building you do not manage")
                            .doesNotContain("E-9").doesNotContain("7,510.27");
                    String args = String.valueOf(((BusinessRuleViolationException) ex).getArgs());
                    assertThat(args).doesNotContain(other.toString()).doesNotContain("E-9").doesNotContain("7510.27");
                });

        // An accountant reads every building: the same contract, named in full.
        as(checker, UserRole.ACCOUNTANT);
        NocBlockerDTO full = noc.eligibility(leaseId).blockers().get(0);
        assertThat(full.items()).singleElement().satisfies(i -> {
            assertThat(i.id()).isEqualTo(other);
            assertThat(i.reference()).contains("Unit E-9");
            assertThat(i.amount()).isEqualByComparingTo("7510.27");
            assertThat(i.redactedCount()).isNull();
        });
        assertThat(full.amount()).isEqualByComparingTo("7510.27");
    }

    @Test
    void aManagerSeesTheContractsInTheirBuildingAndOnlyACountForTheRest() {
        UUID leaseId = clearContract();
        UUID mine = secondContractOfSameRenter();
        bounce(chequeOn(mine, RENT_2));
        Unit elsewhere = tx.execute(s -> fixtures.createUnit(fixtures.createProperty("ELSE"), "E-9"));
        UUID theirs = postedContract(elsewhere, fixtures.renter(), "3000");
        bounce(chequeOn(theirs, RENT_2));

        NocBlockerDTO b = eligibility(leaseId).blockers().get(0);
        assertThat(b.message()).startsWith("2 other contracts of this tenant owe money: ")
                .contains("Unit 102").contains("1 other contract in a building you do not manage owes money")
                .doesNotContain("E-9");
        assertThat(b.items()).extracting(NocPendingItemDTO::id).containsExactly(mine, null);
        assertThat(b.items().get(1).redactedCount()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ closed by a unit transfer (review r2, item 2)

    @Test
    void aContractClosedByAUnitTransferCountsAsSettledButTheNewContractStillCounts() {
        UUID a = postedContract();
        clear(chequeOn(a, RENT_2));
        fixtures.asTenantAdmin();
        recognition.runTo(RECOGNISED_TO, false);
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "102"));
        LeaseDTO b = transfers.draft(a, new TransferLeaseRequest(T, target.getId(), null, null, null, null), posting);
        posting.post(b.getId());
        com.datagami.rentaxis.domain.entity.enums.LeaseStatus closed =
                tx.execute(s -> leaseRepo.findById(a).orElseThrow().getStatus());
        assertThat(closed).as("closed as settled by transfer").isEqualTo(com.datagami.rentaxis.domain.entity.enums.LeaseStatus.CLOSED);
        assertThat(jdbc.queryForObject("select count(*) from lease_settlements where lease_id = ?", Integer.class, a))
                .as("a transfer writes no settlement").isZero();

        assertThat(codes(eligibility(a))).as("its balance, cheques and deposit moved to the new contract").isEmpty();

        // The money now sits on the new contract, and the renter-wide rule still reads it.
        bounce(chequeOn(b.getId(), RENT_3));
        assertThat(codes(eligibility(a))).containsExactly("OTHER_CONTRACTS");
    }

    // ------------------------------------------------------------------ unmapped PDC receivable (fix 5)

    @Test
    void anUnmappedPdcReceivableIsABlockerNotAFailure() {
        UUID leaseId = clearContract();
        jdbc.update("delete from property_account_mappings where property_id = ? and role = 'PDC_RECEIVABLE'",
                fixtures.property().getId());
        jdbc.update("delete from tenant_default_account_mappings where tenant_id = ? and role = 'PDC_RECEIVABLE'",
                fixtures.tenantId());
        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(codes(e)).containsExactly("INSTRUMENTS_UNKNOWN");
        as(maker, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.request(leaseId, null)).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.blocked"));
    }

    // ------------------------------------------------------------------ maker-checker

    @Test
    void requestCheckAndApproveTakeThreeDifferentPeople() {
        UUID leaseId = clearContract();
        NocRequestDTO r = requested(leaseId);
        assertThat(r.reason()).isEqualTo(NocReason.TERMINATION);
        assertThat(r.moveOutDate()).isEqualTo(T);
        assertThat(r.requestedBy()).isEqualTo(maker);

        // The requester cannot check, even as an admin.
        as(maker, UserRole.TENANT_ADMIN);
        assertThatThrownBy(() -> noc.check(r.id(), null)).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.checkerIsRequester"));
        // A property manager may request but not check.
        UUID otherManager = TestIdentities.user(userRepo, UserRole.PROPERTY_MANAGER, fixtures.tenantId());
        as(otherManager, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.check(r.id(), null)).isInstanceOf(AccessDeniedException.class);

        as(checker, UserRole.ACCOUNTANT);
        NocRequestDTO c = noc.check(r.id(), "Ledger flat");
        assertThat(c.status()).isEqualTo(NocStatus.CHECKED);
        assertThat(c.checkedBy()).isEqualTo(checker);

        // An accountant cannot approve; the checker cannot approve their own check; nor can the requester.
        assertThatThrownBy(() -> noc.approve(r.id())).isInstanceOf(AccessDeniedException.class);
        as(checker, UserRole.TENANT_ADMIN);
        assertThatThrownBy(() -> noc.approve(r.id())).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.approverIsChecker"));
        as(maker, UserRole.TENANT_ADMIN);
        assertThatThrownBy(() -> noc.approve(r.id())).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.approverIsRequester"));

        as(approver, UserRole.TENANT_ADMIN);
        NocRequestDTO a = noc.approve(r.id());
        assertThat(a.status()).isEqualTo(NocStatus.APPROVED);
        assertThat(a.approvedBy()).isEqualTo(approver);
        assertThat(a.approvedByName()).isEqualTo("TENANT_ADMIN");
        assertThat(a.nocNumber()).matches("NOC-\\d{2}/\\d+");
        assertThat(a.documentId()).isNotNull();
        LeaseDocument doc = tx.execute(s -> documentRepo.findById(a.documentId()).orElseThrow());
        assertThat(doc.getType()).isEqualTo(DocumentType.NOC);

        // One NOC per contract.
        as(maker, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.request(leaseId, null)).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.alreadyIssued"));
    }

    @Test
    void approvalAsksTheGateAgainAndRefusesWhenSomethingIsOwedSinceTheCheck() {
        UUID leaseId = clearContract();
        UUID other = secondContractOfSameRenter();
        NocRequestDTO r = checked(leaseId);

        // Between check and approval a cheque on the renter's other contract bounces.
        bounce(chequeOn(other, RENT_2));

        as(approver, UserRole.TENANT_ADMIN);
        assertThatThrownBy(() -> noc.approve(r.id())).isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("The NOC cannot be approved: 1 other contract of this tenant owes money")
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.blocked"));
        NocRequestDTO still = noc.get(r.id());
        assertThat(still.status()).as("nothing issued").isEqualTo(NocStatus.CHECKED);
        assertThat(still.nocNumber()).isNull();
        assertThat(tx.execute(s -> documentRepo.findByLeaseId(leaseId)).stream()
                .noneMatch(d -> d.getType() == DocumentType.NOC)).isTrue();
    }

    @Test
    void theCheckAsksTheGateToo() {
        UUID leaseId = clearContract();
        UUID other = secondContractOfSameRenter();
        NocRequestDTO r = requested(leaseId);
        bounce(chequeOn(other, RENT_2));
        as(checker, UserRole.ACCOUNTANT);
        assertThatThrownBy(() -> noc.check(r.id(), null)).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.blocked"));
    }

    @Test
    void aRejectionNeedsAReasonAndFreesTheContractToAskAgain() {
        UUID leaseId = clearContract();
        NocRequestDTO r = requested(leaseId);
        as(maker, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.request(leaseId, null)).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.alreadyOpen"));

        as(checker, UserRole.ACCOUNTANT);
        assertThatThrownBy(() -> noc.reject(r.id(), "  ")).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.reasonRequired"));
        NocRequestDTO rejected = noc.reject(r.id(), "Keys not returned");
        assertThat(rejected.status()).isEqualTo(NocStatus.REJECTED);
        assertThat(rejected.rejectedStage()).isEqualTo(NocStatus.REQUESTED);
        assertThat(rejected.rejectionReason()).isEqualTo("Keys not returned");

        as(maker, UserRole.PROPERTY_MANAGER);
        NocRequestDTO again = noc.request(leaseId, new CreateNocRequest(NocReason.NORMAL_VACATING, T.plusDays(2), "Keys back"));
        assertThat(again.reason()).as("the requester's choice").isEqualTo(NocReason.NORMAL_VACATING);
        assertThat(again.moveOutDate()).isEqualTo(T.plusDays(2));

        // At the CHECKED step only an approver may reject.
        as(checker, UserRole.ACCOUNTANT);
        noc.check(again.id(), null);
        assertThatThrownBy(() -> noc.reject(again.id(), "no")).isInstanceOf(AccessDeniedException.class);
        as(approver, UserRole.TENANT_ADMIN);
        assertThat(noc.reject(again.id(), "Inspection pending").rejectedStage()).isEqualTo(NocStatus.CHECKED);
        assertThat(noc.forLease(leaseId)).hasSize(2);
    }

    // ------------------------------------------------------------------ revoke (fix 3)

    @Test
    void anAdminRevokesAnIssuedNocWithAReasonAndTheContractMayAskAgain() {
        UUID leaseId = clearContract();
        UUID renterUser = TestIdentities.user(userRepo, UserRole.RENTER, fixtures.tenantId());
        jdbc.update("update renters set user_id = ? where id = ?", renterUser, fixtures.renter().getId());
        NocRequestDTO issued = issued(leaseId);
        as(renterUser, UserRole.RENTER);
        assertThat(contractDocuments.getDocuments(leaseId)).extracting(d -> d.getType()).contains(DocumentType.NOC);

        as(checker, UserRole.ACCOUNTANT);
        assertThatThrownBy(() -> noc.revoke(issued.id(), "wrong unit")).isInstanceOf(AccessDeniedException.class);
        as(approver, UserRole.TENANT_ADMIN);
        assertThatThrownBy(() -> noc.revoke(issued.id(), " ")).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.reasonRequired"));

        NocRequestDTO revoked = noc.revoke(issued.id(), "Issued on the wrong move-out date");
        assertThat(revoked.status()).isEqualTo(NocStatus.REVOKED);
        assertThat(revoked.revokedBy()).isEqualTo(approver);
        assertThat(revoked.revokedAt()).isNotNull();
        assertThat(revoked.revocationReason()).isEqualTo("Issued on the wrong move-out date");
        assertThat(revoked.nocNumber()).as("the number stays with the revoked NOC").isEqualTo(issued.nocNumber());
        assertThat(tx.execute(s -> documentRepo.findById(issued.documentId()).orElseThrow()).getType())
                .isEqualTo(DocumentType.NOC_REVOKED);
        assertThatThrownBy(() -> noc.revoke(issued.id(), "again")).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.wrongState"));
        assertThatThrownBy(() -> noc.certificate(issued.id())).isInstanceOf(NotFoundException.class);

        // The renter no longer holds it; the landlord keeps it on file.
        as(renterUser, UserRole.RENTER);
        assertThat(contractDocuments.getDocuments(leaseId)).extracting(d -> d.getType())
                .doesNotContain(DocumentType.NOC, DocumentType.NOC_REVOKED);
        assertThatThrownBy(() -> contractDocuments.getDocumentContent(issued.documentId()))
                .isInstanceOf(NotFoundException.class);
        as(approver, UserRole.TENANT_ADMIN);
        assertThat(contractDocuments.getDocuments(leaseId)).extracting(d -> d.getType()).contains(DocumentType.NOC_REVOKED);

        // A new request is possible, and the new NOC takes the next number.
        NocRequestDTO again = issued(leaseId);
        assertThat(again.status()).isEqualTo(NocStatus.APPROVED);
        assertThat(again.nocNumber()).isNotEqualTo(issued.nocNumber());
        String yy = String.format("%02d", Year.now().getValue() % 100);
        assertThat(again.nocNumber()).isEqualTo("NOC-" + yy + "/2");
    }

    // ------------------------------------------------------------------ the row lock re-reads (fix 4)

    @Test
    void aStepReadsTheRequestAsLockedNotAsTheSessionLastSawIt() {
        UUID leaseId = clearContract();
        NocRequestDTO r = requested(leaseId);
        TransactionTemplate outer = new TransactionTemplate(txManager);
        TransactionTemplate inner = new TransactionTemplate(txManager);
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        as(checker, UserRole.ACCOUNTANT);
        Throwable thrown = outer.execute(status -> {
            // The session reads the request while it is REQUESTED ...
            assertThat(nocRepo.findScoped(r.id(), fixtures.tenantId()).orElseThrow().getStatus())
                    .isEqualTo(NocStatus.REQUESTED);
            // ... and someone else rejects it and commits.
            inner.executeWithoutResult(s -> jdbc.update(
                    "update noc_requests set status = 'REJECTED', rejection_reason = 'keys', version = version + 1 "
                            + "where id = ?", r.id()));
            try {
                noc.check(r.id(), "looks fine");
                return null;
            } catch (RuntimeException e) {
                status.setRollbackOnly();
                return e;
            }
        });
        assertThat(thrown).as("the check sees the committed REJECTED, not the session's REQUESTED")
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.wrongState"));
        NocStatus after = tx.execute(s -> nocRepo.findById(r.id()).orElseThrow().getStatus());
        assertThat(after).isEqualTo(NocStatus.REJECTED);
    }

    // ------------------------------------------------------------------ organisation boundary

    @Test
    void anotherOrganisationCannotSeeOrActOnTheRequest() {
        UUID leaseId = clearContract();
        NocRequestDTO r = requested(leaseId);
        UUID home = fixtures.tenantId();

        UUID otherOrg = TestIdentities.org(orgRepo);
        UUID stranger = TestIdentities.user(userRepo, UserRole.TENANT_ADMIN, otherOrg);
        TenantContextHolder.setTenantId(otherOrg);
        as(stranger, UserRole.TENANT_ADMIN);
        assertThatThrownBy(() -> noc.get(r.id())).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> noc.eligibility(leaseId)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> noc.forLease(leaseId)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> noc.check(r.id(), null)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> noc.approve(r.id())).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> noc.reject(r.id(), "x")).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> noc.request(leaseId, null)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> noc.certificate(r.id())).isInstanceOf(NotFoundException.class);
        assertThat(noc.search(null, null, 0, 50).getContent()).isEmpty();

        TenantContextHolder.setTenantId(home);
        as(checker, UserRole.ACCOUNTANT);
        assertThat(noc.get(r.id()).status()).as("untouched at home").isEqualTo(NocStatus.REQUESTED);
        assertThat(noc.search(NocStatus.REQUESTED, null, 0, 50).getContent()).extracting(NocRequestDTO::id).containsExactly(r.id());
        assertThat(noc.search(NocStatus.APPROVED, null, 0, 50).getContent()).isEmpty();
    }

    @Test
    void aPropertyManagerOffTheBuildingCannotSeeOrRequest() {
        UUID leaseId = clearContract();
        UUID unassigned = TestIdentities.user(userRepo, UserRole.PROPERTY_MANAGER, fixtures.tenantId());
        as(unassigned, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.eligibility(leaseId)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> noc.request(leaseId, null)).isInstanceOf(NotFoundException.class);
        assertThat(noc.search(null, null, 0, 50).getContent()).isEmpty();
        assertThatThrownBy(() -> noc.search(null, fixtures.property().getId(), 0, 50))
                .as("filtering by a building that is not theirs").isInstanceOf(NotFoundException.class);
    }

    // ------------------------------------------------------------------ number and certificate

    @Test
    void nocNumbersRunInOneSeriesPerOrganisationAndTheCertificateNamesTheTenancy() throws Exception {
        UUID first = clearContract();
        Unit second = fixtures.createUnit(fixtures.property(), "102");
        Renter other = fixtures.createRenter("Second Renter");
        UUID secondLease = terminatedKeepingJanuary(postedContract(second, other, "2000"));
        clear(chequeOn(secondLease, RENT_2));
        finalised(secondLease);

        NocRequestDTO a = issued(first);
        NocRequestDTO b = issued(secondLease);
        String yy = String.format("%02d", Year.now().getValue() % 100);
        assertThat(a.nocNumber()).isEqualTo("NOC-" + yy + "/1");
        assertThat(b.nocNumber()).isEqualTo("NOC-" + yy + "/2");

        as(checker, UserRole.ACCOUNTANT);
        NocService.Certificate cert = noc.certificate(a.id());
        assertThat(cert.fileName()).isEqualTo("NOC-" + yy + "-1.pdf");
        String text = ContractGenerationService.pdfText(cert.pdf()).replaceAll("\\s+", " ");
        assertThat(text).contains("NO OBJECTION CERTIFICATE")
                .contains("NOC-" + yy + "/1")
                .contains("Test Renter")
                .contains(fixtures.propertyName())
                .contains("101")
                .contains("24/09/2026")
                .contains("15/02/2027")
                .contains("no amount is outstanding")
                .contains("Termination date");

        String sample = System.getenv("NOC_SAMPLE_PDF");
        if (sample != null && !sample.isBlank()) {
            Files.write(Path.of(sample), cert.pdf());
        }
    }

    // ------------------------------------------------------------------ security letter

    @Autowired java.time.Clock clock;
    @Autowired com.datagami.rentaxis.core.service.ledger.EntryNumberService entryNumbers;

    private String thisMonth() {
        LocalDate today = LocalDate.now(clock);
        return String.format("%04d/%02d", today.getYear(), today.getMonthValue());
    }

    private String letterText(UUID id) {
        return ContractGenerationService.pdfText(noc.securityLetter(id).pdf()).replaceAll("\\s+", " ");
    }

    /** A second clear contract on unit 102, ready to be requested. */
    private UUID secondClearContract() {
        Unit second = fixtures.createUnit(fixtures.property(), "102");
        Renter other = fixtures.createRenter("Second Renter");
        UUID lease = terminatedKeepingJanuary(postedContract(second, other, "2000"));
        clear(chequeOn(lease, RENT_2));
        return finalised(lease);
    }

    @Test
    void theSecurityLetterNamesTheTenancyAndCarriesTheTrailAndKeepsItsNumber() throws Exception {
        NocRequestDTO a = issued(clearContract());
        as(maker, UserRole.PROPERTY_MANAGER);
        NocService.Certificate letter = noc.securityLetter(a.id());
        String text = ContractGenerationService.pdfText(letter.pdf()).replaceAll("\\s+", " ");
        assertThat(text).contains("Dear Security Team")
                .contains("will be vacating the premises")
                .contains("Test Renter")
                .contains(fixtures.propertyName())
                .contains("101")
                .contains("15-02-2027")
                .contains("All payments cleared")
                .contains("Verified: ACCOUNTANT")
                .contains("Approved: TENANT_ADMIN")
                .contains("Any damage caused during the move-out shall be the responsibility of the tenant")
                .contains("Property Management")
                .contains("Ref: " + thisMonth() + "/001")
                .contains("Date: " + java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy").format(LocalDate.now(clock)));
        assertThat(letter.fileName()).isEqualTo("NOC-security-letter-" + thisMonth().replace('/', '-') + "-001.pdf");
        assertThat(ContractGenerationService.pdfText(noc.certificate(a.id()).pdf())).contains("NO OBJECTION CERTIFICATE");

        // Downloading again, by someone else, shows the same number and does not use another.
        as(checker, UserRole.ACCOUNTANT);
        assertThat(letterText(a.id())).contains("Ref: " + thisMonth() + "/001");
        assertThat(tx.execute(s -> nocRepo.findById(a.id()).orElseThrow()).getSecurityLetterRef())
                .isEqualTo(thisMonth() + "/001");

        String sample = System.getenv("NOC_SAMPLE_LETTER_PDF");
        if (sample != null && !sample.isBlank()) {
            Files.write(Path.of(sample), letter.pdf());
        }
    }

    @Test
    void theNextRequestGetsTheNextNumberAndAnotherOrganisationStartsAgainAtOne() {
        NocRequestDTO a = issued(clearContract());
        NocRequestDTO b = issued(secondClearContract());
        assertThat(letterText(b.id())).as("numbered on first download, not on approval").contains("Ref: " + thisMonth() + "/001");
        assertThat(letterText(a.id())).contains("Ref: " + thisMonth() + "/002");
        assertThat(letterText(b.id())).contains("Ref: " + thisMonth() + "/001");

        UUID otherOrg = TestIdentities.org(orgRepo);
        assertThat(entryNumbers.nextValueForPeriod(otherOrg, NocService.LETTER_SERIES, 202612)).isEqualTo(1);
        assertThat(entryNumbers.nextValueForPeriod(otherOrg, NocService.LETTER_SERIES, 202612)).isEqualTo(2);
        assertThat(entryNumbers.nextValueForPeriod(otherOrg, NocService.LETTER_SERIES, 202701))
                .as("the count restarts with the month").isEqualTo(1);
    }

    @Test
    void twoLettersNumberedAtTheSameMomentNeverShareANumber() throws Exception {
        NocRequestDTO a = issued(clearContract());
        NocRequestDTO b = issued(secondClearContract());
        UUID tenant = fixtures.tenantId();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CyclicBarrier gate = new java.util.concurrent.CyclicBarrier(2);
        try {
            List<java.util.concurrent.Future<String>> results = new java.util.ArrayList<>();
            for (NocRequestDTO r : List.of(a, b)) {
                results.add(pool.submit(() -> {
                    TenantContextHolder.setTenantId(tenant);
                    try {
                        as(checker, UserRole.ACCOUNTANT);
                        gate.await();
                        noc.securityLetter(r.id());
                        return tx.execute(s -> nocRepo.findById(r.id()).orElseThrow()).getSecurityLetterRef();
                    } finally {
                        TenantContextHolder.clear();
                        SecurityContextHolder.clearContext();
                    }
                }));
            }
            List<String> refs = new java.util.ArrayList<>();
            for (var f : results) refs.add(f.get(60, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(refs).containsExactlyInAnyOrder(thisMonth() + "/001", thisMonth() + "/002");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theDatabaseRefusesTwoRequestsOfOneOrganisationWithTheSameReference() {
        NocRequestDTO a = issued(clearContract());
        NocRequestDTO b = issued(secondClearContract());
        noc.securityLetter(a.id());
        assertThatThrownBy(() -> jdbc.update("update noc_requests set security_letter_ref = ? where id = ?",
                thisMonth() + "/001", b.id()))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }

    @Test
    void onlyAnApprovedRequestHasALetter() {
        UUID leaseId = clearContract();
        NocRequestDTO r = requested(leaseId);
        as(checker, UserRole.ACCOUNTANT);
        assertThatThrownBy(() -> noc.securityLetter(r.id())).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.letterNotAvailable"));
        noc.check(r.id(), null);
        assertThatThrownBy(() -> noc.securityLetter(r.id())).isInstanceOf(BusinessRuleViolationException.class);
        as(approver, UserRole.TENANT_ADMIN);
        noc.reject(r.id(), "Not yet");
        assertThatThrownBy(() -> noc.securityLetter(r.id())).isInstanceOf(BusinessRuleViolationException.class);

        // Approved, numbered, then revoked: no letter any more, and the number stays used.
        NocRequestDTO again = issued(leaseId);
        assertThat(letterText(again.id())).contains("Ref: " + thisMonth() + "/001");
        as(approver, UserRole.TENANT_ADMIN);
        noc.revoke(again.id(), "Wrong date");
        assertThatThrownBy(() -> noc.securityLetter(again.id())).isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.letterNotAvailable"));
        assertThat(tx.execute(s -> nocRepo.findById(again.id()).orElseThrow()).getSecurityLetterRef())
                .isEqualTo(thisMonth() + "/001");
    }

    @Test
    void theLetterHasTheCertificatesRolesAndIsNotOnTheRenterPortal() throws Exception {
        var letter = com.datagami.rentaxis.api.NocController.class.getMethod("securityLetter", UUID.class)
                .getAnnotation(org.springframework.security.access.prepost.PreAuthorize.class);
        var cert = com.datagami.rentaxis.api.NocController.class.getMethod("certificate", UUID.class)
                .getAnnotation(org.springframework.security.access.prepost.PreAuthorize.class);
        assertThat(letter.value()).isEqualTo(cert.value())
                .contains("SUPER_ADMIN", "TENANT_ADMIN", "ACCOUNTANT", "PROPERTY_MANAGER").doesNotContain("RENTER");
        assertThat(com.datagami.rentaxis.api.NocController.class.getMethod("securityLetter", UUID.class)
                .getAnnotation(org.springframework.web.bind.annotation.GetMapping.class).value())
                .containsExactly("/noc-requests/{id}/security-letter");

        // The letter is not a lease document: a renter's document list never holds it.
        UUID leaseId = clearContract();
        UUID renterUser = TestIdentities.user(userRepo, UserRole.RENTER, fixtures.tenantId());
        jdbc.update("update renters set user_id = ? where id = ?", renterUser, fixtures.renter().getId());
        NocRequestDTO a = issued(leaseId);
        letterText(a.id());
        as(renterUser, UserRole.RENTER);
        assertThat(contractDocuments.getDocuments(leaseId)).extracting(d -> String.valueOf(d.getLabel()) + d.getDocumentUrl())
                .noneMatch(n -> n.toLowerCase().contains("security"));
    }

    @Test
    void aManagerOfAnotherBuildingInTheSameOrganisationHasNoLetter() {
        NocRequestDTO a = issued(clearContract());
        com.datagami.rentaxis.domain.entity.Property other = fixtures.createProperty("OTH");
        UUID otherManager = TestIdentities.user(userRepo, UserRole.PROPERTY_MANAGER, fixtures.tenantId());
        com.datagami.rentaxis.domain.entity.UserPropertyAssignment assignment =
                new com.datagami.rentaxis.domain.entity.UserPropertyAssignment();
        assignment.setUserId(otherManager);
        assignment.setPropertyId(other.getId());
        assignments.save(assignment);

        as(otherManager, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.securityLetter(a.id())).isInstanceOf(NotFoundException.class);
        as(maker, UserRole.PROPERTY_MANAGER);
        assertThat(letterText(a.id())).as("the building's own manager still reads it").contains("Dear Security Team");
    }

    @Test
    void anotherOrganisationsRequestHasNoLetter() {
        NocRequestDTO a = issued(clearContract());
        UUID home = fixtures.tenantId();
        UUID otherOrg = TestIdentities.org(orgRepo);
        UUID stranger = TestIdentities.user(userRepo, UserRole.TENANT_ADMIN, otherOrg);
        TenantContextHolder.setTenantId(otherOrg);
        as(stranger, UserRole.TENANT_ADMIN);
        assertThatThrownBy(() -> noc.securityLetter(a.id())).isInstanceOf(NotFoundException.class);
        TenantContextHolder.setTenantId(home);
        assertThat(tx.execute(s -> nocRepo.findById(a.id()).orElseThrow()).getSecurityLetterRef())
                .as("a refused request is not numbered").isNull();
    }
}
