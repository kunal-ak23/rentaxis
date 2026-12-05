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
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.Year;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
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
                List.of(line("RENT", "51000"), line("ADMIN_FEE", "2000"), line("SECURITY_DEPOSIT", "3000")));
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
        UUID leaseId = postedContract();
        fixtures.asTenantAdmin();
        recognition.runTo(RECOGNISED_TO, false);
        termination.terminate(leaseId, new TerminateLeaseRequest(T, List.of(
                chequeOn(leaseId, RENT_2).getId(), chequeOn(leaseId, RENT_3).getId(), chequeOn(leaseId, RENT_4).getId()),
                null, "Tenant relocating"), null);
        recognition.runForEndedLease(leaseId, SETTLED_ON);
        return leaseId;
    }

    /** A contract that is clear: terminated, the January cheque cleared, the landlord owing a credit and the deposit. */
    private UUID clearContract() {
        UUID leaseId = terminatedKeepingJanuary(postedContract());
        clear(chequeOn(leaseId, RENT_2));
        return leaseId;
    }

    private static ChequeRowInput row(String number, LocalDate postingDate, LocalDate chequeDate, String amount) {
        return new ChequeRowInput(null, null, postingDate, number, chequeDate, "Emirates NBD",
                null, null, new BigDecimal(amount), null, null);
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
        assertThat(codes(e)).containsExactly("BALANCE_OUTSTANDING");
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
        assertThat(codes(live)).containsExactly("PENDING_CHEQUES");
        assertThat(live.blockers().get(0).message()).isEqualTo("3 cheques pending: #100042 (02/01/2027) AED 12,750.00, "
                + "#100043 (02/04/2027) AED 12,750.00, #100044 (02/07/2027) AED 12,750.00");
        assertThat(live.blockers().get(0).items()).hasSize(3);
        assertThat(live.suggestedReason()).isEqualTo(NocReason.NORMAL_VACATING);

        // Termination: April and July handed back, January kept on the register.
        terminatedKeepingJanuary(leaseId);
        assertThat(receivable(leaseId)).as("the landlord owes: −5,239.73").isNegative();
        NocEligibilityDTO kept = eligibility(leaseId);
        assertThat(codes(kept)).as("a credit balance does not block; the pending PDC does").containsExactly("PENDING_CHEQUES");
        assertThat(kept.blockers().get(0).message()).isEqualTo("1 cheque pending: #100042 (02/01/2027) AED 12,750.00");
        as(maker, UserRole.PROPERTY_MANAGER);
        assertThatThrownBy(() -> noc.request(leaseId, null)).isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("1 cheque pending: #100042");

        clear(chequeOn(leaseId, RENT_2));
        NocEligibilityDTO clear = eligibility(leaseId);
        assertThat(clear.eligible()).as("termination case: future PDCs returned, nothing owed").isTrue();
        assertThat(clear.receivableBalance()).as("a credit, the landlord's to refund").isNegative();
    }

    @Test
    void aBouncedChequeBlocksAndTheBalanceItLeavesIsNamed() {
        UUID leaseId = terminatedKeepingJanuary(postedContract());
        Cheque january = chequeOn(leaseId, RENT_2);
        fixtures.asTenantAdmin();
        chequeService.deposit(january.getId(), ChequeActionRequest.on(RENT_2));
        chequeService.bounce(january.getId(), ChequeActionRequest.on(RENT_2.plusDays(3)));

        NocEligibilityDTO e = eligibility(leaseId);
        assertThat(codes(e)).containsExactly("BALANCE_OUTSTANDING", "BOUNCED_CHEQUES");
        assertThat(e.blockers().get(1).message()).isEqualTo("1 bounced cheque not replaced: #100042 (02/01/2027) AED 12,750.00");
    }

    @Test
    void aDraftSettlementWithDeductionsBlocksUntilFinalisedAndCollected() {
        UUID leaseId = clearContract();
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
        assertThat(codes(e)).as("every cheque cleared, but the tenant is still in").containsExactly("HOLDING_OVER");
        assertThat(e.suggestedReason()).isEqualTo(NocReason.OVERSTAY);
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
        NocRequestDTO r = checked(leaseId);

        // Between check and approval the accountant records damage on the settlement.
        fixtures.asTenantAdmin();
        SaveSettlementDTO draft = new SaveSettlementDTO();
        SaveSettlementDTO.DeductionItemDTO damage = new SaveSettlementDTO.DeductionItemDTO();
        damage.setType(LineItemType.DEDUCTION);
        damage.setCategory(DeductionCategory.PROPERTY_DAMAGE);
        damage.setDescription("damage");
        damage.setAmount(new BigDecimal("2500"));
        draft.setDeductions(List.of(damage));
        settlement.saveDraft(leaseId, draft, null);

        as(approver, UserRole.TENANT_ADMIN);
        assertThatThrownBy(() -> noc.approve(r.id())).isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("The NOC cannot be approved: Settlement not finalised: deductions AED 2,500.00")
                .satisfies(ex -> assertThat(blockedCode(ex)).isEqualTo("noc.blocked"));
        NocRequestDTO still = noc.get(r.id());
        assertThat(still.status()).as("nothing issued").isEqualTo(NocStatus.CHECKED);
        assertThat(still.nocNumber()).isNull();
        assertThat(tx.execute(s -> documentRepo.findByLeaseId(leaseId)).stream()
                .noneMatch(d -> d.getType() == DocumentType.NOC)).isTrue();
    }

    @Test
    void theCheckAsksTheGateToo() {
        UUID leaseId = terminatedKeepingJanuary(postedContract());
        clear(chequeOn(leaseId, RENT_2));
        NocRequestDTO r = requested(leaseId);
        fixtures.asTenantAdmin();
        SaveSettlementDTO draft = new SaveSettlementDTO();
        SaveSettlementDTO.DeductionItemDTO damage = new SaveSettlementDTO.DeductionItemDTO();
        damage.setType(LineItemType.DEDUCTION);
        damage.setCategory(DeductionCategory.CLEANING);
        damage.setDescription("cleaning");
        damage.setAmount(new BigDecimal("300"));
        draft.setDeductions(List.of(damage));
        settlement.saveDraft(leaseId, draft, null);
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
}
