package com.datagami.rentaxis.core.service.moveout;

import com.datagami.rentaxis.api.dto.SaveSettlementDTO;
import com.datagami.rentaxis.api.dto.SettlementResponseDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.ledger.TrialBalanceRowDTO;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.moveout.MoveOutCaseDTO;
import com.datagami.rentaxis.api.dto.moveout.MoveOutCaseRequest;
import com.datagami.rentaxis.api.dto.moveout.MoveOutSettingsDTO;
import com.datagami.rentaxis.api.dto.noc.NocBlockerDTO;
import com.datagami.rentaxis.api.dto.settlement.FinalizeSettlementRequest;
import com.datagami.rentaxis.api.dto.settlement.SettlementStatementDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.SettlementService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.noc.NocService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.JournalLine;
import com.datagami.rentaxis.domain.entity.LeaseAttachment;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ClearanceDocumentKind;
import com.datagami.rentaxis.domain.entity.enums.DeductionCategory;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.LineItemType;
import com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus;
import com.datagami.rentaxis.domain.entity.enums.MoveOutKind;
import com.datagami.rentaxis.domain.entity.enums.MoveOutPenaltyBasis;
import com.datagami.rentaxis.domain.entity.enums.NoticeChannel;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.JournalEntryRepository;
import com.datagami.rentaxis.domain.repository.JournalLineRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseAttachmentRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LaterBusinessDayConfig;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The client's tenant vacating SOP (changeset 234): notice-period penalty, early-termination
 * penalty and cheque pull-out charge, accounts approval onto the settlement, the STL posting,
 * and the NOC gate.
 *
 * <p>A one-year contract, 1 Jan – 31 Dec 2026 (365 days), rent 36,000 (day rate 36,000 ÷ 365 =
 * 98.630137; monthly 36,000 ÷ 12 = 3,000), a 3,000 deposit. Rent in five cheques: 9,000 on 1 Jan,
 * 1 Apr and 1 Jul, then 4,500 on 1 Oct and 1 Nov. The deposit cheque and the first three rent
 * cheques clear.</p>
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest
class MoveOutCaseIT extends AbstractPostgresIT {

    @Autowired MoveOutCaseService cases;
    @Autowired MoveOutSettingsService settings;
    @Autowired SettlementService settlement;
    @Autowired LeaseTerminationService termination;
    @Autowired RecognitionService recognition;
    @Autowired NocService noc;
    @Autowired ChequeService chequeService;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired LeasePostingService posting;
    @Autowired LeaseService leaseService;
    @Autowired LedgerQueryService ledger;
    @Autowired AccountResolver resolver;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired ChequeRepository chequeRepo;
    @Autowired LeaseRepository leaseRepo;
    @Autowired LeaseAttachmentRepository attachmentRepo;
    @Autowired JournalEntryRepository journals;
    @Autowired JournalLineRepository journalLines;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;
    @Autowired com.datagami.rentaxis.core.service.LeaseAttachmentService attachmentService;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired TransactionTemplate tx;

    private LeaseTestFixtures fixtures;
    private final UUID requester = UUID.randomUUID();
    private final UUID accountant = UUID.randomUUID();

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2025, 12, 20);
    private static final LocalDate START = LocalDate.of(2026, 1, 1);
    private static final LocalDate END = LocalDate.of(2026, 12, 31);
    private static final LocalDate T = LocalDate.of(2026, 9, 30);
    private static final LocalDate SETTLED_ON = LocalDate.of(2026, 10, 5);

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, posting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ fixtures

    private UUID contract() {
        fixtures.asTenantAdmin();
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, END,
                List.of(line("RENT", "36000"), line("SECURITY_DEPOSIT", "3000")));
        chequeGeneration.saveRows(leaseId, List.of(
                row("500001", START, "3000"),
                row("500002", START, "9000"),
                row("500003", LocalDate.of(2026, 4, 1), "9000"),
                row("500004", LocalDate.of(2026, 7, 1), "9000"),
                row("500005", LocalDate.of(2026, 10, 1), "4500"),
                row("500006", LocalDate.of(2026, 11, 1), "4500")));
        posting.post(leaseId);
        for (Cheque c : register(leaseId)) {
            if (c.getChequeDate().isBefore(LocalDate.of(2026, 8, 1))) {
                chequeService.deposit(c.getId(), ChequeActionRequest.on(c.getChequeDate()));
                chequeService.clear(c.getId(), ChequeActionRequest.on(c.getChequeDate()));
            }
        }
        return leaseId;
    }

    private static ChequeRowInput row(String number, LocalDate chequeDate, String amount) {
        return new ChequeRowInput(null, null, CONTRACT_DATE, number, chequeDate, "Emirates NBD",
                null, null, new BigDecimal(amount), null, null)
                .withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT);
    }

    private List<Cheque> register(UUID leaseId) {
        return tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(leaseId));
    }

    private static void as(UUID user, String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                user.toString(), null, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    /** A property manager assigned to the fixtures' building. */
    private UUID assignedManager() {
        User pm = new User();
        pm.setEmail("pm-" + UUID.randomUUID() + "@example.com");
        pm.setName("Test Manager");
        pm.setRole(UserRole.PROPERTY_MANAGER);
        pm.setStatus(UserStatus.ACTIVE);
        pm.setPasswordHash("x");
        pm.setTenantId(fixtures.tenantId());
        UUID userId = userRepo.save(pm).getId();
        UserPropertyAssignment a = new UserPropertyAssignment();
        a.setUserId(userId);
        a.setPropertyId(fixtures.property().getId());
        assignmentRepo.save(a);
        return userId;
    }

    private static MoveOutCaseRequest normal(LocalDate notice) {
        return new MoveOutCaseRequest(MoveOutKind.NORMAL_VACATING, notice, NoticeChannel.RENEWAL_NOTICE, END,
                null, null, null, null, null, null);
    }

    private static MoveOutCaseRequest early(MoveOutPenaltyBasis option, BigDecimal penalty, String reason,
                                            BigDecimal pullout, String pulloutReason) {
        return new MoveOutCaseRequest(MoveOutKind.EARLY_TERMINATION, LocalDate.of(2026, 9, 1),
                NoticeChannel.APPLICATION, T, option, penalty, reason, pullout, pulloutReason, null);
    }

    private UUID leaf(AccountRole role) {
        return tx.execute(s -> resolver.resolve(role, fixtures.property().getId()).getId());
    }

    private List<String> nocCodes(UUID leaseId) {
        as(requester, "TENANT_ADMIN");
        return noc.eligibility(leaseId).blockers().stream().map(NocBlockerDTO::code).toList();
    }

    private void assertTrialBalanceBalances() {
        List<TrialBalanceRowDTO> rows = tx.execute(s -> ledger.trialBalance(LocalDate.of(2032, 1, 1), null));
        BigDecimal debit = rows.stream().map(TrialBalanceRowDTO::debit).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credit = rows.stream().map(TrialBalanceRowDTO::credit).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(debit).as("trial balance").isEqualByComparingTo(credit);
    }

    // ------------------------------------------------------------------ normal vacating

    @Test
    void noticeSeventyDaysBeforeExpiryHasNoPenalty() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, normal(END.minusDays(70)));

        assertThat(c.daysNotified()).isEqualTo(70);
        assertThat(c.thresholdDays()).isEqualTo(60);
        assertThat(c.penaltyBasis()).isEqualTo(MoveOutPenaltyBasis.NONE);
        assertThat(c.standardPenalty()).isEqualByComparingTo("0");
        assertThat(c.appliedPenalty()).isEqualByComparingTo("0");
        assertThat(c.status()).isEqualTo(MoveOutCaseStatus.DRAFT);
        // SOP step 1: recording the notice is the contract's notice too.
        var lease = tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow());
        assertThat(lease.getStatus()).isEqualTo(LeaseStatus.NOTICE_GIVEN);
        assertThat(lease.getNoticeDate()).isEqualTo(END.minusDays(70));
        // The SOP's capture fields: PDCs held (the 1 Oct and 1 Nov cheques), the tenant's net total.
        assertThat(c.pdcsHeldCount()).isEqualTo(2);
        assertThat(c.pdcsHeldAmount()).isEqualByComparingTo("9000");
        assertThat(c.tenantNetTotal()).isNotNull();
        assertThat(c.propertyName()).isEqualTo(fixtures.propertyName());
        assertThat(c.unitNumber()).isEqualTo("101");
    }

    @Test
    void noticeFiftyDaysBeforeExpiryCostsTenDaysRentAtTheDayRate() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, normal(END.minusDays(50)));

        assertThat(c.daysNotified()).isEqualTo(50);
        assertThat(c.penaltyBasis()).isEqualTo(MoveOutPenaltyBasis.SHORT_NOTICE);
        assertThat(c.penaltyDays()).isEqualTo(10);
        assertThat(c.dayRate()).as("36,000 ÷ 365").isEqualByComparingTo("98.630137");
        assertThat(c.standardPenalty()).as("10 × 98.630137, rounded to fils").isEqualByComparingTo("986.30");
        assertThat(c.appliedPenalty()).isEqualByComparingTo("986.30");
        assertThat(c.rentBasis()).isEqualByComparingTo("36000");
        assertThat(c.rentBasisFrom()).isEqualTo(START);
        assertThat(c.rentBasisTo()).isEqualTo(END);
    }

    @Test
    void sixtyDaysExactlyIsInTime() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.preview(leaseId, normal(END.minusDays(60)));
        assertThat(c.penaltyBasis()).isEqualTo(MoveOutPenaltyBasis.NONE);
        MoveOutCaseDTO short1 = cases.preview(leaseId, normal(END.minusDays(59)));
        assertThat(short1.standardPenalty()).isEqualByComparingTo("986.30");
    }

    @Test
    void theOrganisationsThresholdAndDaysAreUsed() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        settings.update(new MoveOutSettingsDTO(90, 15, null, null, null, null));

        MoveOutCaseDTO c = cases.create(leaseId, normal(END.minusDays(70)));
        assertThat(c.thresholdDays()).isEqualTo(90);
        assertThat(c.penaltyDays()).isEqualTo(15);
        assertThat(c.standardPenalty()).as("15 × 98.630137").isEqualByComparingTo("1479.45");
    }

    // ------------------------------------------------------------------ early termination

    @Test
    void earlyTerminationOptionsAAndBAndThePullOutChargePerReturnedCheque() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        settings.update(new MoveOutSettingsDTO(null, null, null, null, new BigDecimal("250"), null));

        MoveOutCaseDTO a = cases.preview(leaseId, early(MoveOutPenaltyBasis.OPTION_A, null, null, null, null));
        assertThat(a.monthlyRent()).as("day rate 98.630137 × 365 ÷ 12").isEqualByComparingTo("3000");
        assertThat(a.penaltyMonths()).isEqualTo(1);
        assertThat(a.standardPenalty()).isEqualByComparingTo("3000");
        assertThat(a.daysNotified()).as("days informed: 1 Sep to 30 Sep").isEqualTo(29);
        assertThat(a.pdcsReturned()).as("the 1 Oct and 1 Nov cheques go back").isEqualTo(2);
        assertThat(a.pulloutFeeEach()).isEqualByComparingTo("250");
        assertThat(a.standardPullout()).isEqualByComparingTo("500");

        MoveOutCaseDTO b = cases.preview(leaseId, early(MoveOutPenaltyBasis.OPTION_B, null, null, null, null));
        assertThat(b.penaltyMonths()).isEqualTo(2);
        assertThat(b.standardPenalty()).isEqualByComparingTo("6000");
        assertThat(b.totalCharges()).isEqualByComparingTo("6500");
    }

    @Test
    void aChangedPenaltyNeedsAReasonAndKeepsIt() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");

        assertThatThrownBy(() -> cases.create(leaseId,
                early(MoveOutPenaltyBasis.OPTION_A, new BigDecimal("2500"), "  ", null, null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.reasonRequired");
        // Higher than the standard needs one too.
        assertThatThrownBy(() -> cases.create(leaseId,
                early(MoveOutPenaltyBasis.OPTION_A, new BigDecimal("3500"), null, null, null)))
                .isInstanceOf(BusinessRuleViolationException.class);

        MoveOutCaseDTO c = cases.create(leaseId, early(MoveOutPenaltyBasis.OPTION_A, new BigDecimal("2500"),
                "Long-standing tenant", null, null));
        assertThat(c.standardPenalty()).isEqualByComparingTo("3000");
        assertThat(c.appliedPenalty()).isEqualByComparingTo("2500");
        assertThat(c.penaltyOverrideReason()).isEqualTo("Long-standing tenant");
        assertThat(cases.get(c.id()).penaltyOverrideReason()).isEqualTo("Long-standing tenant");
    }

    @Test
    void aChangedPullOutChargeNeedsAReasonToo() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        settings.update(new MoveOutSettingsDTO(null, null, null, null, new BigDecimal("250"), null));
        assertThatThrownBy(() -> cases.create(leaseId,
                early(MoveOutPenaltyBasis.OPTION_A, null, null, new BigDecimal("0"), null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.reasonRequired");
        MoveOutCaseDTO c = cases.create(leaseId,
                early(MoveOutPenaltyBasis.OPTION_A, null, null, new BigDecimal("0"), "Cheques not yet banked"));
        assertThat(c.appliedPullout()).isEqualByComparingTo("0");
        assertThat(c.pulloutOverrideReason()).isEqualTo("Cheques not yet banked");
    }

    // ------------------------------------------------------------------ approval, posting, NOC

    // ------------------------------------------------------------------ one test per guard

    /** An early-termination case on a contract terminated on T, submitted by the requester. */
    private UUID[] submittedEarlyCase() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        settings.update(new MoveOutSettingsDTO(null, null, null, null, new BigDecimal("250"), null));
        MoveOutCaseDTO c = cases.create(leaseId, early(MoveOutPenaltyBasis.OPTION_A, null, null, null, null));
        fixtures.asTenantAdmin();
        recognition.runTo(LocalDate.of(2026, 8, 31), false);
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Early move-out"), null);
        recognition.runForEndedLease(leaseId, SETTLED_ON);
        as(requester, "TENANT_ADMIN");
        cases.submit(c.id());
        return new UUID[] { leaseId, c.id() };
    }

    @Test
    void anOpenCaseBlocksTheNoc() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        cases.create(leaseId, normal(END.minusDays(50)));
        assertThat(nocCodes(leaseId)).contains("MOVE_OUT_CASE_OPEN");
    }

    @Test
    void theSettlementCannotBeFinalisedWhileACaseWaits() {
        UUID leaseId = submittedEarlyCase()[0];
        fixtures.asTenantAdmin();
        SettlementStatementDTO st = settlement.statement(leaseId);
        assertThatThrownBy(() -> settlement.finalizeSettlement(leaseId,
                new FinalizeSettlementRequest(SETTLED_ON, null, true, st.netRefund()), null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo(SettlementService.MOVE_OUT_PENDING);
    }

    @Test
    void theSubmitterCannotApproveTheirOwnCase() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, normal(END.minusDays(50)));
        cases.submit(c.id());
        assertThatThrownBy(() -> cases.approve(c.id()))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.approverIsRequester");
    }

    @Test
    void theSettlementGridCannotDropACaseLine() {
        UUID[] ids = submittedEarlyCase();
        as(accountant, "ACCOUNTANT");
        cases.approve(ids[1]);
        fixtures.asTenantAdmin();
        SaveSettlementDTO dropped = new SaveSettlementDTO();
        dropped.setDeductions(List.of());
        assertThatThrownBy(() -> settlement.saveDraft(ids[0], dropped, null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo(SettlementService.MOVE_OUT_LINE_LOCKED);
    }

    @Test
    void theSettlementGridCannotChangeACaseLine() {
        UUID[] ids = submittedEarlyCase();
        as(accountant, "ACCOUNTANT");
        cases.approve(ids[1]);
        fixtures.asTenantAdmin();
        SettlementResponseDTO draft = settlement.buildSettlementResponse(ids[0]);
        SaveSettlementDTO changed = new SaveSettlementDTO();
        changed.setDeductions(draft.getDeductions().stream().map(d -> {
            SaveSettlementDTO.DeductionItemDTO item = new SaveSettlementDTO.DeductionItemDTO();
            item.setId(d.getId());
            item.setType(LineItemType.DEDUCTION);
            item.setCategory(DeductionCategory.valueOf(d.getCategory()));
            item.setAmount(d.getAmount().add(BigDecimal.ONE));
            return item;
        }).toList());
        assertThatThrownBy(() -> settlement.saveDraft(ids[0], changed, null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo(SettlementService.MOVE_OUT_LINE_LOCKED);
    }

    @Test
    void onlyChequesDatedAfterTheMoveOutAreReturned() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.preview(leaseId, new MoveOutCaseRequest(MoveOutKind.EARLY_TERMINATION,
                LocalDate.of(2026, 9, 1), NoticeChannel.EMAIL, LocalDate.of(2026, 10, 15), MoveOutPenaltyBasis.OPTION_A,
                null, null, null, null, null));
        assertThat(c.pdcsReturned()).as("the 1 Oct cheque falls before the move-out; only 1 Nov goes back")
                .isEqualTo(1);
    }

    @Test
    void whoeverDraftedTheFiguresCannotApproveThemEvenIfSomeoneElseSubmitted() {
        UUID leaseId = contract();
        as(accountant, "ACCOUNTANT");
        MoveOutCaseDTO c = cases.create(leaseId, early(MoveOutPenaltyBasis.OPTION_A, new BigDecimal("100"),
                "Long-standing tenant", null, null));
        as(requester, "TENANT_ADMIN");
        cases.submit(c.id());
        as(accountant, "ACCOUNTANT");
        assertThatThrownBy(() -> cases.approve(c.id()))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.approverIsRequester");
        // A third person in accounts may.
        as(UUID.randomUUID(), "ACCOUNTANT");
        assertThat(cases.approve(c.id()).status()).isEqualTo(MoveOutCaseStatus.APPROVED);
    }

    @Test
    void whoeverLastChangedTheFiguresCannotApproveThem() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, early(MoveOutPenaltyBasis.OPTION_A, null, null, null, null));
        as(accountant, "ACCOUNTANT");
        MoveOutCaseDTO edited = cases.update(c.id(), early(MoveOutPenaltyBasis.OPTION_A, new BigDecimal("1"),
                "Waived", null, null));
        assertThat(edited.lastEditedBy()).isEqualTo(accountant);
        as(requester, "TENANT_ADMIN");
        cases.submit(c.id());
        as(accountant, "ACCOUNTANT");
        assertThatThrownBy(() -> cases.approve(c.id()))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.approverIsRequester");
    }

    @Test
    void anEarlierEditorCannotApproveAfterSomeoneElseReSavedTheSameFigures() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, early(MoveOutPenaltyBasis.OPTION_A, null, null, null, null));
        as(accountant, "ACCOUNTANT");
        cases.update(c.id(), early(MoveOutPenaltyBasis.OPTION_A, new BigDecimal("1"), "Waived", null, null));
        UUID manager = assignedManager();
        as(manager, "PROPERTY_MANAGER");
        MoveOutCaseDTO resaved = cases.update(c.id(), early(MoveOutPenaltyBasis.OPTION_A, new BigDecimal("1"),
                "Waived", null, null));
        assertThat(resaved.lastEditedBy()).isEqualTo(manager);
        assertThat(resaved.editorIds()).containsExactlyInAnyOrder(requester, accountant, manager);
        cases.submit(c.id());
        as(accountant, "ACCOUNTANT");
        assertThatThrownBy(() -> cases.approve(c.id()))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.approverIsRequester");
        as(UUID.randomUUID(), "ACCOUNTANT");
        assertThat(cases.approve(c.id()).status()).isEqualTo(MoveOutCaseStatus.APPROVED);
    }

    @Test
    void anEarlierEditorCannotWithdrawASubmittedCase() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, early(MoveOutPenaltyBasis.OPTION_A, null, null, null, null));
        as(accountant, "ACCOUNTANT");
        cases.update(c.id(), early(MoveOutPenaltyBasis.OPTION_A, new BigDecimal("1"), "Waived", null, null));
        UUID manager = assignedManager();
        as(manager, "PROPERTY_MANAGER");
        cases.update(c.id(), early(MoveOutPenaltyBasis.OPTION_A, new BigDecimal("1"), "Waived", null, null));
        cases.submit(c.id());
        // Neither the earlier editor nor the creator, though both hold an accounts role.
        as(accountant, "ACCOUNTANT");
        assertThatThrownBy(() -> cases.cancel(c.id(), "Tenant stays"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.deciderIsSubmitter");
        as(requester, "TENANT_ADMIN");
        assertThatThrownBy(() -> cases.cancel(c.id(), "Tenant stays"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.deciderIsSubmitter");
        as(UUID.randomUUID(), "ACCOUNTANT");
        assertThat(cases.cancel(c.id(), "Tenant stays").status()).isEqualTo(MoveOutCaseStatus.CANCELLED);
    }

    @Test
    void anEarlyTerminationOnAnEscalatingContractUsesTheRentRunningAtMoveOut() {
        // Two years: 36,000 in 2026, 40,150 in 2027 (110.00 a day). Leaving on 30 Sep 2026
        // costs months of the 2026 rent, not of the final period's.
        fixtures.asTenantAdmin();
        LocalDate end2 = LocalDate.of(2027, 12, 31);
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, end2, List.of(
                new LeaseLineInput(null, "RENT", new BigDecimal("36000"), BigDecimal.ZERO, null, null, null,
                        START, END),
                new LeaseLineInput(null, "RENT", new BigDecimal("40150"), BigDecimal.ZERO, null, null, null,
                        LocalDate.of(2027, 1, 1), end2),
                line("SECURITY_DEPOSIT", "3000")));
        chequeGeneration.saveRows(leaseId, List.of(
                row("700001", START, "3000"),
                row("700002", START, "36000"),
                row("700003", LocalDate.of(2027, 1, 1), "40150")));
        posting.post(leaseId);

        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO early = cases.preview(leaseId, early(MoveOutPenaltyBasis.OPTION_A, null, null, null, null));
        assertThat(early.dayRate()).as("36,000 ÷ 365").isEqualByComparingTo("98.630137");
        assertThat(early.rentBasisFrom()).isEqualTo(START);
        assertThat(early.rentBasisTo()).isEqualTo(END);
        assertThat(early.monthlyRent()).isEqualByComparingTo("3000");
        assertThat(early.standardPenalty()).isEqualByComparingTo("3000");

        // A normal vacating's short notice stays on the rent running at the contract's end.
        MoveOutCaseDTO normal = cases.preview(leaseId, new MoveOutCaseRequest(MoveOutKind.NORMAL_VACATING,
                LocalDate.of(2026, 9, 1), NoticeChannel.EMAIL, end2, null, null, null, null, null, null));
        assertThat(normal.dayRate()).as("40,150 ÷ 365").isEqualByComparingTo("110");
    }

    @Test
    void aSubmittedCaseIsWithdrawnOnlyByAccountsOtherThanTheSubmitterWithAReason() {
        UUID leaseId = contract();
        UUID manager = assignedManager();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, normal(END.minusDays(50)));
        cases.submit(c.id());
        // The submitter, even as an admin, cannot pull back what they sent.
        assertThatThrownBy(() -> cases.cancel(c.id(), "changed my mind"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.deciderIsSubmitter");
        // A requester-only role cannot withdraw a submitted case, even on its own building.
        as(manager, "PROPERTY_MANAGER");
        assertThatThrownBy(() -> cases.cancel(c.id(), "tenant stays"))
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        assertThat(nocCodes(leaseId)).contains("MOVE_OUT_CASE_OPEN");
        // Accounts may.
        as(accountant, "ACCOUNTANT");
        MoveOutCaseDTO gone = cases.cancel(c.id(), "Tenant renewed");
        assertThat(gone.status()).isEqualTo(MoveOutCaseStatus.CANCELLED);
        assertThat(gone.cancelReason()).isEqualTo("Tenant renewed");
        assertThat(gone.cancelledBy()).isEqualTo(accountant);
    }

    @Test
    void aCancelNeedsAReason() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, normal(END.minusDays(50)));
        assertThatThrownBy(() -> cases.cancel(c.id(), " "))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.reasonRequired");
        assertThat(cases.cancel(c.id(), "Recorded on the wrong contract").status())
                .isEqualTo(MoveOutCaseStatus.CANCELLED);
    }

    @Test
    void aClearanceDocumentOfAnApprovedCaseCannotBeDeleted() throws Exception {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, normal(END.minusDays(70)));
        cases.uploadDocument(c.id(), ClearanceDocumentKind.OTHER, "Draft scan",
                new MockMultipartFile("file", "draft.pdf", "application/pdf", "%PDF-1.4 a".getBytes()));
        MoveOutCaseDTO two = cases.uploadDocument(c.id(), ClearanceDocumentKind.DEWA_CLEARANCE, "DEWA letter",
                new MockMultipartFile("file", "dewa.pdf", "application/pdf", "%PDF-1.4 b".getBytes()));
        // While the case is open, a wrong upload can go.
        attachmentService.deleteAttachment(two.documents().get(0).id());
        cases.submit(c.id());
        as(accountant, "ACCOUNTANT");
        MoveOutCaseDTO approved = cases.approve(c.id());
        UUID kept = approved.documents().get(0).id();
        assertThatThrownBy(() -> attachmentService.deleteAttachment(kept))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.documentLocked");
    }

    @Test
    void noCaseOnAContractWhoseSettlementIsFinal() {
        UUID leaseId = contract();
        fixtures.asTenantAdmin();
        recognition.runTo(LocalDate.of(2026, 8, 31), false);
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Early move-out"), null);
        recognition.runForEndedLease(leaseId, SETTLED_ON);
        // A damage charge the deposit does not cover: the tenant still owes, the contract stays open.
        SaveSettlementDTO damage = new SaveSettlementDTO();
        SaveSettlementDTO.DeductionItemDTO item = new SaveSettlementDTO.DeductionItemDTO();
        item.setType(LineItemType.DEDUCTION);
        item.setCategory(DeductionCategory.PROPERTY_DAMAGE);
        item.setDescription("property damage");
        item.setAmount(new BigDecimal("50000"));
        damage.setDeductions(List.of(item));
        settlement.saveDraft(leaseId, damage, null);
        SettlementStatementDTO st = settlement.statement(leaseId);
        settlement.finalizeSettlement(leaseId, new FinalizeSettlementRequest(SETTLED_ON, null, true, st.netRefund()), null);
        LeaseStatus status = tx.execute(x -> leaseRepo.findById(leaseId).orElseThrow().getStatus());
        assertThat(status).isEqualTo(LeaseStatus.TERMINATED);

        as(requester, "TENANT_ADMIN");
        assertThatThrownBy(() -> cases.create(leaseId, early(MoveOutPenaltyBasis.OPTION_A, null, null, null, null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.settled");
    }

    @Test
    void theSubmitterCannotSendBackTheirOwnCase() {
        UUID leaseId = contract();
        as(accountant, "ACCOUNTANT");
        MoveOutCaseDTO c = cases.create(leaseId, normal(END.minusDays(50)));
        cases.submit(c.id());
        assertThatThrownBy(() -> cases.reject(c.id(), "own"))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.deciderIsSubmitter");
    }

    @Test
    void approvalRefusesFiguresThatChangedSinceTheCaseWasSaved() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, early(MoveOutPenaltyBasis.OPTION_A, null, null, null, null));
        assertThat(c.standardPullout()).isEqualByComparingTo("0");
        cases.submit(c.id());
        // The organisation sets a pull-out fee after the case was saved.
        settings.update(new MoveOutSettingsDTO(null, null, null, null, new BigDecimal("250"), null));
        as(accountant, "ACCOUNTANT");
        assertThatThrownBy(() -> cases.approve(c.id()))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.figuresChanged");
        // Sent back, saved again, the fresh figure is approved.
        cases.reject(c.id(), "Figures changed");
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO again = cases.update(c.id(), early(MoveOutPenaltyBasis.OPTION_A, null, null, null, null));
        assertThat(again.standardPullout()).isEqualByComparingTo("500");
        cases.submit(c.id());
        as(accountant, "ACCOUNTANT");
        assertThat(cases.approve(c.id()).status()).isEqualTo(MoveOutCaseStatus.APPROVED);
    }

    @Test
    void thePenaltyPostsOnlyAfterAccountsApproveAndTheSettlementIsFinalised() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        settings.update(new MoveOutSettingsDTO(null, null, null, null, new BigDecimal("250"), null));
        MoveOutCaseDTO c = cases.create(leaseId, early(MoveOutPenaltyBasis.OPTION_A, null, null, null, null));
        assertThat(nocCodes(leaseId)).contains("MOVE_OUT_CASE_OPEN", "PENDING_CHEQUES");

        // The termination itself, as the terminate page does it.
        fixtures.asTenantAdmin();
        recognition.runTo(LocalDate.of(2026, 8, 31), false);
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Early move-out"), null);
        recognition.runForEndedLease(leaseId, SETTLED_ON);

        as(requester, "TENANT_ADMIN");
        c = cases.submit(c.id());
        assertThat(c.status()).isEqualTo(MoveOutCaseStatus.SUBMITTED);
        // Submitted is not approved: nothing on the settlement, and finalising is refused.
        fixtures.asTenantAdmin();
        SettlementStatementDTO before = settlement.statement(leaseId);
        assertThat(before.deductions()).isEmpty();
        assertThatThrownBy(() -> settlement.finalizeSettlement(leaseId,
                new FinalizeSettlementRequest(SETTLED_ON, null, true, before.netRefund()), null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo(SettlementService.MOVE_OUT_PENDING);

        // The submitter cannot approve their own case.
        as(requester, "TENANT_ADMIN");
        UUID caseId = c.id();
        assertThatThrownBy(() -> cases.approve(caseId))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.approverIsRequester");

        as(accountant, "ACCOUNTANT");
        c = cases.approve(caseId);
        assertThat(c.status()).isEqualTo(MoveOutCaseStatus.APPROVED);
        assertThat(nocCodes(leaseId)).doesNotContain("MOVE_OUT_CASE_OPEN").contains("SETTLEMENT_DRAFT");

        // Approved: the penalty and the pull-out charge are settlement lines; still nothing posted.
        fixtures.asTenantAdmin();
        SettlementStatementDTO after = settlement.statement(leaseId);
        assertThat(after.deductions()).extracting(d -> d.category())
                .containsExactlyInAnyOrder(DeductionCategory.EARLY_TERMINATION_FEE, DeductionCategory.CHEQUE_PULLBACK);
        assertThat(after.totalDeductions()).isEqualByComparingTo("3500");
        assertThat(after.balanceBeforeDeposit()).as("the settlement's net figure includes the charges")
                .isEqualByComparingTo(after.receivableBalance().add(new BigDecimal("3500")));
        UUID penaltyIncome = leaf(AccountRole.RENT_PENALTY);
        assertThat(creditsOn(penaltyIncome, leaseId)).as("nothing posted before finalise").isEqualByComparingTo("0");

        // The settlement grid cannot change or drop the case's lines.
        SettlementResponseDTO draft = settlement.buildSettlementResponse(leaseId);
        SaveSettlementDTO dropped = new SaveSettlementDTO();
        dropped.setDeductions(List.of());
        assertThatThrownBy(() -> settlement.saveDraft(leaseId, dropped, null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo(SettlementService.MOVE_OUT_LINE_LOCKED);
        SaveSettlementDTO changed = new SaveSettlementDTO();
        changed.setDeductions(draft.getDeductions().stream().map(d -> {
            SaveSettlementDTO.DeductionItemDTO item = new SaveSettlementDTO.DeductionItemDTO();
            item.setId(d.getId());
            item.setType(LineItemType.DEDUCTION);
            item.setCategory(DeductionCategory.valueOf(d.getCategory()));
            item.setAmount(d.getAmount().add(BigDecimal.ONE));
            return item;
        }).toList());
        assertThatThrownBy(() -> settlement.saveDraft(leaseId, changed, null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo(SettlementService.MOVE_OUT_LINE_LOCKED);
        assertThat(draft.getDeductions()).allMatch(d -> caseId.equals(d.getMoveOutCaseId()));

        // Finalised: the STL credits the penalty income with both charges; the books balance.
        SettlementResponseDTO done = settlement.finalizeSettlement(leaseId,
                new FinalizeSettlementRequest(SETTLED_ON, null, true, after.netRefund()), null);
        assertThat(done.getStatus()).isEqualTo("FINALIZED");
        JournalEntry stl = tx.execute(s -> journals.findById(done.getJournalId()).orElseThrow());
        assertThat(stl.getDocType()).isEqualTo(JournalDocType.STL);
        List<JournalLine> lines = tx.execute(s -> journalLines.findByEntry_IdOrderByLineNoAsc(stl.getId()));
        BigDecimal dr = lines.stream().map(JournalLine::getDebit).filter(v -> v != null).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal cr = lines.stream().map(JournalLine::getCredit).filter(v -> v != null).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(dr).as("the STL balances").isEqualByComparingTo(cr);
        assertThat(lines.stream().filter(l -> penaltyIncome.equals(l.getAccountId()) && l.getCredit() != null)
                .map(JournalLine::getCredit).reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("3500");
        assertTrialBalanceBalances();

        // The tenant still owes the balance the deposit does not cover: no NOC.
        assertThat(nocCodes(leaseId)).isNotEmpty().doesNotContain("MOVE_OUT_CASE_OPEN");
        // An approved case's lines cannot come off a finalised settlement.
        as(accountant, "ACCOUNTANT");
        assertThatThrownBy(() -> cases.reopen(caseId))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo(SettlementService.MOVE_OUT_SETTLED);
    }

    private BigDecimal creditsOn(UUID account, UUID leaseId) {
        return tx.execute(s -> ledger.accountLedger(account,
                new LedgerQueryService.LedgerFilter(null, null, null, null, leaseId, null)).rows().stream()
                .map(r -> r.credit() == null ? BigDecimal.ZERO : r.credit()).reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    @Test
    void sentBackReopenedAndCancelledCasesMoveTheirLinesWithThem() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, normal(END.minusDays(50)));
        cases.submit(c.id());
        as(accountant, "ACCOUNTANT");
        assertThatThrownBy(() -> cases.reject(c.id(), " ")).isInstanceOf(BusinessRuleViolationException.class);
        MoveOutCaseDTO back = cases.reject(c.id(), "Check the notice date");
        assertThat(back.status()).isEqualTo(MoveOutCaseStatus.REJECTED);
        assertThat(back.rejectionReason()).isEqualTo("Check the notice date");

        as(requester, "TENANT_ADMIN");
        cases.update(c.id(), normal(END.minusDays(55)));
        cases.submit(c.id());
        as(accountant, "ACCOUNTANT");
        MoveOutCaseDTO approved = cases.approve(c.id());
        // A running contract: the settlement draft holds the short-notice line until it is settled.
        fixtures.asTenantAdmin();
        assertThat(settlement.buildSettlementResponse(leaseId).getDeductions())
                .extracting(SettlementResponseDTO.DeductionDTO::getCategory).containsExactly("NOTICE_PENALTY");
        assertThat(approved.appliedPenalty()).isEqualByComparingTo("986.30");

        as(accountant, "ACCOUNTANT");
        MoveOutCaseDTO reopened = cases.reopen(c.id());
        assertThat(reopened.status()).isEqualTo(MoveOutCaseStatus.DRAFT);
        fixtures.asTenantAdmin();
        assertThat(settlement.buildSettlementResponse(leaseId).getDeductions()).isEmpty();

        as(requester, "TENANT_ADMIN");
        assertThat(cases.cancel(c.id(), "Tenant renewed instead").status()).isEqualTo(MoveOutCaseStatus.CANCELLED);
        // A cancelled case leaves the contract free for a new one.
        assertThat(cases.create(leaseId, normal(END.minusDays(70))).status()).isEqualTo(MoveOutCaseStatus.DRAFT);
    }

    @Test
    void oneLiveCasePerContract() {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        cases.create(leaseId, normal(END.minusDays(70)));
        assertThatThrownBy(() -> cases.create(leaseId, normal(END.minusDays(70))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.alreadyOpen");
    }

    // ------------------------------------------------------------------ documents and isolation

    @Test
    void clearanceDocumentsAttachToTheirOwnCaseAndCanGateApproval() throws Exception {
        UUID leaseA = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO a = cases.create(leaseA, normal(END.minusDays(70)));
        assertThat(a.missingDocuments()).containsExactly(ClearanceDocumentKind.DEWA_CLEARANCE,
                ClearanceDocumentKind.GAS_CLEARANCE, ClearanceDocumentKind.INSPECTION_REPORT);
        assertThat(a.documentsRequired()).isFalse();

        MoveOutCaseDTO withDoc = cases.uploadDocument(a.id(), ClearanceDocumentKind.DEWA_CLEARANCE, "DEWA letter",
                new MockMultipartFile("file", "dewa.pdf", "application/pdf", "%PDF-1.4 test".getBytes()));
        assertThat(withDoc.documents()).hasSize(1);
        assertThat(withDoc.documents().get(0).kind()).isEqualTo(ClearanceDocumentKind.DEWA_CLEARANCE);
        assertThat(withDoc.missingDocuments()).containsExactly(ClearanceDocumentKind.GAS_CLEARANCE,
                ClearanceDocumentKind.INSPECTION_REPORT);
        List<LeaseAttachment> stored = tx.execute(s -> attachmentRepo.findByMoveOutCaseIdOrderByUploadedAtAsc(a.id()));
        assertThat(stored).hasSize(1);
        assertThat(stored.get(0).getLease().getId()).isEqualTo(leaseA);

        // Another contract's case has none of them.
        UUID leaseB = fixtures.draftLease(fixtures.createUnit(fixtures.property(), "102"), fixtures.renter(),
                CONTRACT_DATE, START, END, List.of(line("RENT", "36000")));
        chequeGeneration.saveRows(leaseB, List.of(row("600001", START, "36000")));
        posting.post(leaseB);
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO b = cases.create(leaseB, normal(END.minusDays(70)));
        assertThat(b.documents()).isEmpty();

        // With the organisation's switch on, approval waits for the three documents.
        settings.update(new MoveOutSettingsDTO(null, null, null, null, null, true));
        cases.submit(a.id());
        as(accountant, "ACCOUNTANT");
        assertThatThrownBy(() -> cases.approve(a.id()))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("moveOut.documentsMissing");
        cases.uploadDocument(a.id(), ClearanceDocumentKind.GAS_CLEARANCE, null,
                new MockMultipartFile("file", "gas.pdf", "application/pdf", "%PDF-1.4 gas".getBytes()));
        cases.uploadDocument(a.id(), ClearanceDocumentKind.INSPECTION_REPORT, "Inspection",
                new MockMultipartFile("file", "inspection.pdf", "application/pdf", "%PDF-1.4 insp".getBytes()));
        assertThat(cases.approve(a.id()).status()).isEqualTo(MoveOutCaseStatus.APPROVED);
    }

    @Test
    void anotherOrganisationCannotSeeOrActOnTheCaseOrTheSettings() throws Exception {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        settings.update(new MoveOutSettingsDTO(30, 5, 3, 4, new BigDecimal("100"), true));
        MoveOutCaseDTO c = cases.create(leaseId, normal(END.minusDays(50)));
        cases.submit(c.id());

        UUID otherOrg = fixtures.newTenant();
        assertThat(TenantContextHolder.getTenantId()).isEqualTo(otherOrg);
        as(accountant, "ACCOUNTANT");
        assertThatThrownBy(() -> cases.get(c.id())).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> cases.current(leaseId)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> cases.approve(c.id())).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> cases.uploadDocument(c.id(), ClearanceDocumentKind.OTHER, "x",
                new MockMultipartFile("file", "x.pdf", "application/pdf", "%PDF".getBytes())))
                .isInstanceOf(NotFoundException.class);
        assertThat(cases.list(null)).isEmpty();
        MoveOutSettingsDTO theirs = settings.get();
        assertThat(theirs.noticeThresholdDays()).isEqualTo(60);
        assertThat(theirs.shortNoticePenaltyDays()).isEqualTo(10);
        assertThat(theirs.optionAMonths()).isEqualTo(1);
        assertThat(theirs.optionBMonths()).isEqualTo(2);
        assertThat(theirs.chequePulloutFee()).isEqualByComparingTo("0");
        assertThat(theirs.requireClearanceDocuments()).isFalse();
    }

    @Test
    void theMoveOutLedgerRenders(@Autowired com.datagami.rentaxis.core.service.MoveOutLedgerPdfService pdfs)
            throws Exception {
        UUID leaseId = contract();
        as(requester, "TENANT_ADMIN");
        MoveOutCaseDTO c = cases.create(leaseId, early(MoveOutPenaltyBasis.OPTION_A, new BigDecimal("2500"),
                "Long-standing tenant", null, null));
        var receipt = pdfs.pdf(c.id());
        assertThat(receipt.pdf()).isNotEmpty();
        assertThat(new String(receipt.pdf(), 0, 5)).isEqualTo("%PDF-");
        assertThat(receipt.fileName()).startsWith("move-out-ledger-");
        String text;
        try (var doc = org.apache.pdfbox.Loader.loadPDF(receipt.pdf())) {
            text = new org.apache.pdfbox.text.PDFTextStripper().getText(doc);
        }
        assertThat(text).contains("Long-standing tenant").contains("2,500.00").contains("3,000.00");
        // The client's sheet (23 Dec 2026): 98.630137 × 273 days to 30 Sep; the 3,000 deposit cheque
        // is the deposit, so 27,000 of the 30,000 cleared goes to the rent; the penalty on top.
        assertThat(text).contains("26,926.03").contains("30,000.00").contains("-27,000.00")
                .contains("-73.97").contains("2,426.03").contains("2 — AED 9,000.00")
                .contains("Early termination").contains("Estimate:");
    }
}
