package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.testsupport.ContractStep;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.lease.AssignLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.LeaseAssignmentDTO;
import com.datagami.rentaxis.api.dto.ledger.TrialBalanceRowDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalLine;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.JournalLineRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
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
 * F14-39: a lease assigned to another renter — same unit, number, deposit and
 * cheques; the outgoing renter's sub-ledger balances move in one journal.
 *
 * <p>Fixture: 51,000 of rent 24/09/2026 → 23/09/2027 with a 3,000 deposit, a deposit
 * cheque and four quarterly rent cheques of 12,750. The deposit and the first two
 * rent cheques have cleared; July and April are still in the drawer.</p>
 */
@org.springframework.context.annotation.Import(com.datagami.rentaxis.testsupport.LaterBusinessDayConfig.class)
@SpringBootTest
class LeaseAssignmentIT extends AbstractPostgresIT {

    @Autowired LeaseAssignmentService assignments;
    @Autowired com.datagami.rentaxis.core.service.ledger.PostingService postingService;
    @Autowired com.datagami.rentaxis.core.service.cheque.ChequeQueryService chequeQueries;
    @Autowired com.datagami.rentaxis.core.service.ContractGenerationService contracts;
    @Autowired com.datagami.rentaxis.core.service.LeaseAttachmentService attachmentService;
    @Autowired com.datagami.rentaxis.core.service.RentReceiptService receipts;
    @Autowired com.datagami.rentaxis.domain.repository.LeaseDocumentRepository documentRepo;
    @Autowired com.datagami.rentaxis.domain.repository.LeaseAttachmentRepository attachmentRepo;
    @Autowired LeaseRenewalService renewal;
    @Autowired LeaseTransferService transfers;
    @Autowired LeasePostingService posting;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired ChequeService chequeService;
    @Autowired RecognitionService recognition;
    @Autowired LeaseService leaseService;
    @Autowired LedgerQueryService ledger;
    @Autowired AccountResolver resolver;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LeaseRepository leaseRepo;
    @Autowired ChequeRepository chequeRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired JournalLineRepository journalLines;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    private LeaseTestFixtures fixtures;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2026, 9, 16);
    private static final LocalDate START = LocalDate.of(2026, 9, 24);
    private static final LocalDate END = LocalDate.of(2027, 9, 23);
    private static final LocalDate RENT_1 = LocalDate.of(2026, 10, 2);
    private static final LocalDate RENT_2 = LocalDate.of(2027, 1, 2);
    private static final LocalDate RENT_3 = LocalDate.of(2027, 4, 2);
    private static final LocalDate RENT_4 = LocalDate.of(2027, 7, 2);
    /**
     * PR #359 R2: an assignment takes effect no later than today — this suite's today is
     * LaterBusinessDayConfig's, so a fixed day inside the term serves. Before RENT_1's date,
     * so the only overdue item on it is the deposit cheque of CONTRACT_DATE (it used to be
     * the real today, and the suite changed its answer once the calendar passed RENT_1).
     */
    private static final LocalDate ON = LocalDate.of(2026, 9, 30);
    /**
     * Follow-up ruling R9: on a lease whose RENT_1 and RENT_2 cleared (on their own dates) the
     * hand-over cannot be dated before the latest of those postings, so it is dated after RENT_2.
     */
    private static final LocalDate ON_CLEARED = LocalDate.of(2027, 1, 4);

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

    @Test
    void theOutgoingRentersBalancesMoveInOneJournalAndTheOpenChequesFollow() {
        UUID leaseId = lease(true);
        Renter a = fixtures.renter();
        Renter b = fixtures.createRenter("Estate of the late tenant");
        BigDecimal rrBefore = balanceOf(AccountRole.RENT_RECEIVABLE, leaseId, a.getId());

        LeaseAssignmentDTO draft = assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Death of the tenant", null));
        assertThat(draft.status()).isEqualTo("DRAFT");
        assertThat(draft.overdue()).isEmpty();
        assertThat(draft.chequesMoving()).isEqualTo(2);
        assertThat(draft.balances()).extracting(LeaseAssignmentDTO.Balance::amount).contains(
                new BigDecimal("12750.00"), new BigDecimal("-3000.00"), new BigDecimal("-51000.00"));
        assertThat(draft.balances()).hasSize(4);   // two PDCs by cheque, the deposit, unearned rent — no bank
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId, b.getId())).as("a draft moves nothing").isZero();

        LeaseAssignmentDTO posted = assignments.post(leaseId, draft.id(), null);
        assertThat(posted.status()).isEqualTo("POSTED");
        assertThat(posted.journalNumber()).startsWith("JV");
        List<JournalLine> jv = tx.execute(s -> journalLines.findByEntry_IdOrderByLineNoAsc(posted.journalId()));
        assertThat(jv).allSatisfy(l -> assertThat(l.getLeaseId()).isEqualTo(leaseId));
        assertThat(jv.stream().filter(l -> l.getDebit().signum() > 0).map(JournalLine::getRenterId).distinct())
                .containsExactlyInAnyOrder(a.getId(), b.getId());

        // A's sub-ledger on the lease is empty; B holds what A held.
        for (AccountRole role : List.of(AccountRole.RENT_RECEIVABLE, AccountRole.PDC_RECEIVABLE,
                AccountRole.SECURITY_DEPOSIT, AccountRole.ADVANCE_RENT)) {
            assertThat(balanceOf(role, leaseId, a.getId())).as(role + " for A").isZero();
        }
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, leaseId, b.getId())).isEqualByComparingTo(rrBefore);
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId, b.getId())).isEqualByComparingTo("25500");
        assertThat(balanceOf(AccountRole.SECURITY_DEPOSIT, leaseId, b.getId())).isEqualByComparingTo("-3000");

        // Same lease, same number, same cheques — B's now, the drawer as written.
        var lease = tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow());
        assertThat(renterOf(leaseId)).isEqualTo(b.getId());
        assertThat(lease.getRenterAcceptedAt()).isNull();
        Cheque april = chequeOn(leaseId, RENT_3);
        assertThat(april.getRenter().getId()).isEqualTo(b.getId());
        assertThat(april.getPayerName()).isEqualTo(a.getNameEn());
        assertThat(chequeOn(leaseId, RENT_1).getRenter().getId()).as("cleared history stays A's").isEqualTo(a.getId());
        assertThat(unitHolder())
                .isEqualTo(b.getNameEn());

        // B's cheque clears on B's sub-ledger, and the rest of the term is earned on B's.
        chequeService.deposit(april.getId(), ChequeActionRequest.on(RENT_3));
        chequeService.clear(april.getId(), ChequeActionRequest.on(RENT_3));
        recognition.runTo(END, false);
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId, a.getId())).isZero();
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId, b.getId())).isEqualByComparingTo("12750");
        // Per instrument too: each PDC moved on its own cheque's line, so the cleared
        // April instrument is nil for both renters and July's 12,750 is B's alone.
        UUID pdc = tx.execute(s -> resolver.resolve(AccountRole.PDC_RECEIVABLE, fixtures.property().getId())).getId();
        String byCheque = "select coalesce(sum(debit), 0) - coalesce(sum(credit), 0) from journal_lines"
                + " where lease_id = ? and account_id = ? and cheque_id = ? and renter_id = ?";
        assertThat(jdbc.queryForObject(byCheque, BigDecimal.class, leaseId, pdc, april.getId(), a.getId())).isZero();
        assertThat(jdbc.queryForObject(byCheque, BigDecimal.class, leaseId, pdc, april.getId(), b.getId())).isZero();
        assertThat(jdbc.queryForObject(byCheque, BigDecimal.class, leaseId, pdc, chequeOn(leaseId, RENT_4).getId(), b.getId()))
                .isEqualByComparingTo("12750");
        assertThat(balanceOf(AccountRole.ADVANCE_RENT, leaseId, b.getId())).isEqualByComparingTo("0");
        assertThat(jdbc.queryForObject("select count(*) from lease_events where lease_id = ? and notes like 'Assigned from %'",
                Long.class, leaseId)).isEqualTo(1);
        assertTrialBalanceBalances();
    }

    @Test
    void overdueItemsAreRefusedUnlessTheIncomingRenterTakesThemOn() {
        // Nothing banked: the deposit cheque of 16/09/2026 is past its date and grace
        // on the effective date (overdue is judged on that date, not on "now").
        UUID leaseId = leaseNothingCleared();
        Renter b = fixtures.createRenter("Novated Co LLC");
        assertThatThrownBy(() -> assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON, "Novation", null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentOverdue");
        LeaseAssignmentDTO draft = assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON, "Novation", true));
        assertThat(draft.overdue()).extracting(LeaseAssignmentDTO.Overdue::chequeDate).containsExactly(CONTRACT_DATE);
        assignments.post(leaseId, draft.id(), null);
        assertThat(chequeOn(leaseId, CONTRACT_DATE).getRenter().getId()).isEqualTo(b.getId());
        assertTrialBalanceBalances();
    }

    /**
     * PR #359 R2: a hand-over dated after today is refused. Break-it R3 money3: "today" is the
     * shared posting-date policy's (this suite's LaterBusinessDayConfig.TODAY), no longer the JVM's.
     */
    @Test
    void anAssignmentCannotTakeEffectAfterToday() {
        UUID leaseId = lease(true);
        Renter b = fixtures.createRenter("Heir");
        assertThatThrownBy(() -> assignments.draft(leaseId, new AssignLeaseRequest(b.getId(),
                com.datagami.rentaxis.testsupport.LaterBusinessDayConfig.TODAY.plusDays(1), "Heir", null)))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentFuture");
    }

    /**
     * Follow-up ruling R9 (100-j): the assignment JV moves the balances as they stand now, so
     * it cannot be dated before the outgoing renter's latest posting on the lease (here RENT_2,
     * cleared on 02/01/2027); dated on that day it goes through, and the trial balance holds.
     */
    @Test
    void anAssignmentCannotBeDatedBeforeTheOutgoingRentersLatestPosting() {
        UUID leaseId = lease(true);
        Renter b = fixtures.createRenter("Heir");
        assertThatThrownBy(() -> assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON, "Heir", null)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("02/01/2027")
                .satisfies(e -> {
                    assertThat(((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentBeforeLatestPosting");
                    assertThat(((BusinessRuleViolationException) e).getArgs()).containsEntry("date", "02/01/2027");
                });
        assertThatThrownBy(() -> assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), RENT_2.minusDays(1), "Heir", null)))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentBeforeLatestPosting");
        LeaseAssignmentDTO draft = assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), RENT_2, "Heir", null));
        // A posting on A's side after the draft (a late bounce charge, a receipt) makes the draft's date stale.
        Cheque april = chequeOn(leaseId, RENT_3);
        chequeService.deposit(april.getId(), ChequeActionRequest.on(RENT_3));
        chequeService.clear(april.getId(), ChequeActionRequest.on(RENT_3));
        assertThatThrownBy(() -> assignments.post(leaseId, draft.id(), null))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentBeforeLatestPosting");
        assertThat(renterOf(leaseId)).isEqualTo(fixtures.renter().getId());
        assignments.cancel(leaseId, draft.id());
        assignments.post(leaseId, assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), RENT_3, "Heir", null)).id(), null);
        assertThat(renterOf(leaseId)).isEqualTo(b.getId());
        assertTrialBalanceBalances();
    }

    /**
     * Review P3-4 of PR #425: an entry on A's side that was reversed, and its reversal, net to
     * nothing on A, so they do not move the floor. Here a cash entry of 10/02/2027 reversed on
     * 11/02/2027 leaves the floor at RENT_2 (02/01/2027).
     */
    @Test
    void aReversedPostingDoesNotMoveTheAssignmentFloor() {
        UUID leaseId = lease(true);
        Renter a = fixtures.renter();
        Renter b = fixtures.createRenter("Heir");
        UUID propertyId = fixtures.property().getId();
        BigDecimal amount = new BigDecimal("500");
        var entry = tx.execute(s -> postingService.post(new com.datagami.rentaxis.core.service.ledger.PostingRequest(
                com.datagami.rentaxis.domain.entity.enums.JournalDocType.JV, LocalDate.of(2027, 2, 10), "cash in error",
                new com.datagami.rentaxis.core.service.ledger.PostingRequest.Dimensions(propertyId, null, leaseId, a.getId(), null),
                com.datagami.rentaxis.domain.entity.enums.JournalSourceType.MANUAL, null, null,
                List.of(com.datagami.rentaxis.core.service.ledger.PostingRequest.dr(AccountRole.CASH, amount), com.datagami.rentaxis.core.service.ledger.PostingRequest.cr(AccountRole.RENT_RECEIVABLE, amount)))));
        tx.executeWithoutResult(s -> postingService.reverse(entry.getId(), LocalDate.of(2027, 2, 11), "posted in error"));
        LeaseAssignmentDTO draft = assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Heir", null));
        assertThat(draft.status()).isEqualTo("DRAFT");
    }

    @Test
    void refusals() {
        UUID leaseId = lease(true);
        Renter a = fixtures.renter();
        Renter b = fixtures.createRenter("Heir");
        assertThatThrownBy(() -> assignments.draft(leaseId, new AssignLeaseRequest(a.getId(), ON_CLEARED, "x", null)))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentSameRenter");
        assertThatThrownBy(() -> assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, " ", null)))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentReason");
        assertThatThrownBy(() -> assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), START.minusDays(1), "x", null)))
                .hasMessageContaining("within the tenancy");
        LeaseAssignmentDTO draft = assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Heir", null));
        assertThatThrownBy(() -> assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Heir", null)))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentDraftExists");
        assignments.cancel(leaseId, draft.id());
        assertThatThrownBy(() -> assignments.post(leaseId, draft.id(), null)).hasMessageContaining("CANCELLED");
        assertThat(renterOf(leaseId)).isEqualTo(a.getId());
    }

    /**
     * PR #359 R1 P2-3: a renewal or transfer drafted in the outgoing renter's name and
     * an assignment cannot both be pending; a successor posted after the renter
     * changed is refused.
     */
    @Test
    void assignmentAndSuccessorDraftsExcludeEachOther() {
        UUID leaseId = lease(true);
        Renter b = fixtures.createRenter("Heir");
        var renewalRequest = new com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest(null,
                LocalDate.of(2027, 9, 24), LocalDate.of(2028, 9, 23), null, true);
        UUID successor = renewal.renew(leaseId, renewalRequest).getId();
        assertThatThrownBy(() -> assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Heir", null)))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentSuccessorDraft");

        // The renter changed under the draft (as an assignment would): the draft cannot post.
        jdbc.update("update leases set renter_id = ? where id = ?", b.getId(), leaseId);
        assertThatThrownBy(() -> posting.post(ContractStep.generated(successor)))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.successorRenterMismatch");
        jdbc.update("update leases set renter_id = ? where id = ?", fixtures.renter().getId(), leaseId);
        tx.executeWithoutResult(st -> leaseService.deleteDraftLease(successor));

        assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Heir", null));
        assertThatThrownBy(() -> renewal.renew(leaseId, renewalRequest))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentPending");
        var unit = tx.execute(s -> fixtures.createUnit(fixtures.property(), "T-1"));
        assertThatThrownBy(() -> transfers.draft(leaseId, new com.datagami.rentaxis.api.dto.lease.TransferLeaseRequest(
                ON, unit.getId(), null, null, null, null), posting))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.assignmentPending");
    }

    /**
     * PR #359 R1 (privacy): after the assignment the incoming renter sees only what is
     * from the effective date on — documents, attachments, their own cheques — with
     * what came across as one opening line; the outgoing renter keeps their own
     * history up to that date and nothing after.
     */
    @Test
    void eachRenterSeesTheirOwnSideOfTheAssignment() {
        UUID leaseId = lease(true);
        Renter a = fixtures.renter();
        Renter b = fixtures.createRenter("Estate");
        LeaseAssignmentDTO draft = assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Death of the tenant", null));
        assignments.post(leaseId, draft.id(), null);
        // The contract stored at posting (the signed snapshot, and the executed copy when
        // the organisation has a stamp) was issued to A before the hand-over. Dated
        // explicitly, so the check does not depend on the wall clock: A still gets their
        // own signed contract, and B, whose side starts at the hand-over, never does.
        LeaseTestFixtures.authenticateAsTenantAdmin();
        List<UUID> issuedAtPosting = jdbc.queryForList(
                "select id from lease_documents where lease_id = ? and type in ('CONTRACT','EXECUTED_COPY')",
                UUID.class, leaseId);
        assertThat(issuedAtPosting).as("posting stored the signed contract").isNotEmpty();
        jdbc.update("update lease_documents set created_at = ? where lease_id = ? and type in ('CONTRACT','EXECUTED_COPY')",
                java.sql.Timestamp.from(java.time.Instant.parse("2026-09-16T08:00:00Z")), leaseId);
        asRenter(a);
        byte[] ownContract = tx.execute(s -> contracts.currentContractPdf(leaseId));
        assertThat(new String(ownContract, 0, 5, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        asRenter(b);
        assertThatThrownBy(() -> tx.execute(s -> contracts.currentContractPdf(leaseId)))
                .as("A's contract is not B's").isInstanceOf(NotFoundException.class)
                .hasMessageContaining("No contract has been issued");
        // No stored contract: a rendered one would name B over A's term — neither portal gets it.
        jdbc.update("delete from lease_documents where lease_id = ? and type in ('CONTRACT','EXECUTED_COPY')", leaseId);
        asRenter(a);
        assertThatThrownBy(() -> tx.execute(s -> contracts.currentContractPdf(leaseId)))
                .isInstanceOf(NotFoundException.class).hasMessageContaining("No contract has been issued");
        asRenter(b);
        assertThatThrownBy(() -> tx.execute(s -> contracts.currentContractPdf(leaseId)))
                .isInstanceOf(NotFoundException.class).hasMessageContaining("No contract has been issued");
        LeaseTestFixtures.authenticateAsTenantAdmin();
        UUID before = document(leaseId, java.time.Instant.parse("2026-09-20T00:00:00Z"));
        UUID after = document(leaseId, java.time.Instant.parse("2027-02-10T00:00:00Z"));
        UUID attBefore = attachment(leaseId, java.time.Instant.parse("2026-09-20T00:00:00Z"));
        UUID attAfter = attachment(leaseId, java.time.Instant.parse("2027-02-10T00:00:00Z"));
        Cheque january = chequeOn(leaseId, RENT_2);       // cleared by A
        Cheque april = chequeOn(leaseId, RENT_3);
        chequeService.deposit(april.getId(), ChequeActionRequest.on(RENT_3));
        chequeService.clear(april.getId(), ChequeActionRequest.on(RENT_3));   // cleared under B
        // PR #398 R1-P2-2: each row's attached scan follows the row's renter, like its receipt.
        for (Cheque c : List.of(january, april)) {
            tx.executeWithoutResult(s -> {
                Cheque row = chequeRepo.findById(c.getId()).orElseThrow();
                row.setImageBlobPath("cheques/" + UUID.randomUUID() + ".jpg");
                chequeRepo.save(row);
            });
        }

        asRenter(a);
        assertThat(tx.execute(s -> chequeQueries.imageOf(january.getId())).blobPath()).startsWith("cheques/");
        assertThatThrownBy(() -> tx.execute(s -> chequeQueries.imageOf(april.getId()))).isInstanceOf(NotFoundException.class);
        var aLeases = tx.execute(s -> leaseService.getLeasesForRenterUser(a.getUserId()));
        assertThat(aLeases).singleElement().satisfies(l -> {
            assertThat(l.getYourAccessEndedOn()).isEqualTo(ON_CLEARED);
            assertThat(l.getRenterName()).isEqualTo(a.getNameEn());
        });
        assertThat(documentIds(leaseId)).containsExactly(before);
        assertThat(attachmentIds(leaseId)).containsExactly(attBefore);
        assertThatThrownBy(() -> tx.execute(s -> contracts.getDocumentContent(after))).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> tx.execute(s -> attachmentService.downloadAttachment(attAfter))).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> tx.execute(s -> receipts.generateReceipt(april.getId()))).isInstanceOf(NotFoundException.class);

        asRenter(b);
        var bLeases = tx.execute(s -> leaseService.getLeasesForRenterUser(b.getUserId()));
        assertThat(bLeases).singleElement().satisfies(l -> {
            assertThat(l.getAssignedToYouOn()).isEqualTo(ON_CLEARED);
            assertThat(l.getOpeningDeposit()).isEqualByComparingTo("3000");
            assertThat(l.getOpeningReceivable()).isEqualByComparingTo("0");
            assertThat(l.getYourAccessEndedOn()).isNull();
        });
        assertThat(documentIds(leaseId)).containsExactly(after);
        assertThat(attachmentIds(leaseId)).containsExactly(attAfter);
        assertThatThrownBy(() -> tx.execute(s -> contracts.getDocumentContent(before))).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> tx.execute(s -> attachmentService.downloadAttachment(attBefore))).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> tx.execute(s -> receipts.generateReceipt(january.getId()))).isInstanceOf(NotFoundException.class);
        // The lease is B's now, so requireReadable passes: requireRentersOwnCheque is what refuses A's scan.
        assertThatThrownBy(() -> tx.execute(s -> chequeQueries.imageOf(january.getId()))).isInstanceOf(NotFoundException.class);
        assertThat(tx.execute(s -> chequeQueries.imageOf(april.getId())).blobPath()).startsWith("cheques/");
    }

    /**
     * A combined receipt is checked row by row like a single one: after the assignment
     * neither party can fold the other's cleared row into their own download — the
     * whole request is not found.
     */
    @Test
    void aCombinedReceiptCannotMixTheTwoRentersRowsAfterAnAssignment() {
        UUID leaseId = lease(true);
        Renter a = fixtures.renter();
        Renter b = fixtures.createRenter("Estate");
        LeaseAssignmentDTO draft = assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Death of the tenant", null));
        assignments.post(leaseId, draft.id(), null);
        LeaseTestFixtures.authenticateAsTenantAdmin();
        Cheque january = chequeOn(leaseId, RENT_2);       // cleared by A
        Cheque april = chequeOn(leaseId, RENT_3);
        chequeService.deposit(april.getId(), ChequeActionRequest.on(RENT_3));
        chequeService.clear(april.getId(), ChequeActionRequest.on(RENT_3));   // cleared under B

        asRenter(a);
        assertThatThrownBy(() -> tx.execute(s -> receipts.combined(List.of(january.getId(), april.getId()))))
                .isInstanceOf(NotFoundException.class);
        asRenter(b);
        assertThatThrownBy(() -> tx.execute(s -> receipts.combined(List.of(january.getId(), april.getId()))))
                .isInstanceOf(NotFoundException.class);
    }

    /**
     * The renter who cleared rows before the assignment keeps their own receipts
     * afterwards; only mixing in the new owner's rows is refused.
     */
    @Test
    void aRenterCanStillCombineTheirOwnRowsAfterAnAssignment() {
        UUID leaseId = lease(true);
        Renter a = fixtures.renter();
        Renter b = fixtures.createRenter("Estate");
        LeaseAssignmentDTO draft = assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Death of the tenant", null));
        assignments.post(leaseId, draft.id(), null);
        LeaseTestFixtures.authenticateAsTenantAdmin();
        Cheque october = chequeOn(leaseId, RENT_1);
        Cheque january = chequeOn(leaseId, RENT_2);

        asRenter(a);
        var receipt = tx.execute(s -> receipts.combined(List.of(october.getId(), january.getId())));

        assertThat(receipt.pdf()).isNotEmpty();
    }

    private void asRenter(Renter r) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                r.getUserId().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_RENTER"))));
    }

    private List<UUID> documentIds(UUID leaseId) {
        List<com.datagami.rentaxis.api.dto.LeaseDocumentDTO> docs = tx.execute(s -> contracts.getDocuments(leaseId));
        return docs.stream().map(com.datagami.rentaxis.api.dto.LeaseDocumentDTO::getId).toList();
    }

    private List<UUID> attachmentIds(UUID leaseId) {
        List<com.datagami.rentaxis.api.dto.LeaseAttachmentDTO> att = tx.execute(s -> attachmentService.getAttachments(leaseId));
        return att.stream().map(com.datagami.rentaxis.api.dto.LeaseAttachmentDTO::getId).toList();
    }

    private UUID document(UUID leaseId, java.time.Instant at) {
        return tx.execute(s -> {
            var d = new com.datagami.rentaxis.domain.entity.LeaseDocument();
            d.setLease(leaseRepo.findById(leaseId).orElseThrow());
            d.setDocumentUrl("/tmp/none.pdf");
            d.setType(com.datagami.rentaxis.domain.entity.enums.DocumentType.CONTRACT);
            d.setCreatedAt(at);
            return documentRepo.save(d).getId();
        });
    }

    private UUID attachment(UUID leaseId, java.time.Instant at) {
        return tx.execute(s -> {
            var d = new com.datagami.rentaxis.domain.entity.LeaseAttachment();
            d.setLease(leaseRepo.findById(leaseId).orElseThrow());
            d.setName("x");
            d.setFileUrl("x");
            d.setUploadedAt(at);
            return attachmentRepo.save(d).getId();
        });
    }

    @Test
    void anUnassignedPropertyManagerCannotAssign() {
        UUID leaseId = lease(true);
        Renter b = fixtures.createRenter("Heir");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(UUID.randomUUID().toString(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_PROPERTY_MANAGER"))));
        assertThatThrownBy(() -> assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Heir", null)))
                .isInstanceOf(NotFoundException.class);
    }

    // ------------------------------------------------------------------

    private UUID leaseNothingCleared() {
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, END,
                List.of(line("RENT", "51000"), line("SECURITY_DEPOSIT", "3000")));
        chequeGeneration.saveRows(leaseId, List.of(
                row("510040", CONTRACT_DATE, CONTRACT_DATE, "3000"),
                row("510041", CONTRACT_DATE, RENT_1, "12750"),
                row("510042", CONTRACT_DATE, RENT_2, "12750"),
                row("510043", CONTRACT_DATE, RENT_3, "12750"),
                row("510044", CONTRACT_DATE, RENT_4, "12750")));
        posting.post(ContractStep.generated(leaseId));
        return leaseId;
    }

    /**
     * Plan A6 / review #494 item 4: the contract receipt names who handed the set over,
     * the renter the contract was posted with, not the assignee the lease names now.
     */
    @Test
    void theContractReceiptNamesTheRenterAtPostingAfterAnAssignment() throws Exception {
        UUID leaseId = lease(true);
        Renter a = fixtures.renter();
        Renter b = fixtures.createRenter("Assignee After Signing");
        // Posting starts the signed-contract job, which holds the contract's row for a moment; draft locks it NOWAIT.
        LeaseAssignmentDTO draft = null;
        for (int attempt = 1; draft == null; attempt++) {
            try {
                draft = assignments.draft(leaseId, new AssignLeaseRequest(b.getId(), ON_CLEARED, "Novation", null));
            } catch (com.datagami.rentaxis.api.exception.RowLockedException e) {
                if (attempt == 20) throw e;
                Thread.sleep(250);
            }
        }
        assignments.post(leaseId, draft.id(), null);

        byte[] pdf = contractReceipts.receipt(leaseId).pdf();

        String text;
        try (org.apache.pdfbox.pdmodel.PDDocument d = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            text = new org.apache.pdfbox.text.PDFTextStripper().getText(d);
        }
        assertThat(text).contains(a.getNameEn()).doesNotContain("Assignee After Signing")
                .contains("500040").contains("500044").contains("Total (5)");
    }

    @Autowired com.datagami.rentaxis.core.service.ContractReceiptService contractReceipts;

    private UUID lease(boolean clearFirstTwo) {
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, END,
                List.of(line("RENT", "51000"), line("SECURITY_DEPOSIT", "3000")));
        chequeGeneration.saveRows(leaseId, List.of(
                row("500040", CONTRACT_DATE, CONTRACT_DATE, "3000"),
                row("500041", CONTRACT_DATE, RENT_1, "12750"),
                row("500042", CONTRACT_DATE, RENT_2, "12750"),
                row("500043", CONTRACT_DATE, RENT_3, "12750"),
                row("500044", CONTRACT_DATE, RENT_4, "12750")));
        posting.post(ContractStep.generated(leaseId));
        for (LocalDate d : clearFirstTwo ? List.of(CONTRACT_DATE, RENT_1, RENT_2) : List.of(CONTRACT_DATE)) {
            {
                Cheque c = chequeOn(leaseId, d);
                chequeService.deposit(c.getId(), ChequeActionRequest.on(d));
                chequeService.clear(c.getId(), ChequeActionRequest.on(d));
            }
        }
        return leaseId;
    }

    private static ChequeRowInput row(String number, LocalDate postingDate, LocalDate chequeDate, String amount) {
        return new ChequeRowInput(null, null, postingDate, number, chequeDate, "Emirates NBD",
                null, null, new BigDecimal(amount), null, null);
    }

    private Cheque chequeOn(UUID leaseId, LocalDate chequeDate) {
        return tx.execute(s -> {
            Cheque c = chequeRepo.findByLease_IdOrderBySeqNoAsc(leaseId).stream()
                    .filter(x -> chequeDate.equals(x.getChequeDate())).findFirst().orElseThrow();
            c.getRenter().getNameEn();
            return c;
        });
    }

    private BigDecimal balanceOf(AccountRole role, UUID leaseId, UUID renterId) {
        UUID id = tx.execute(s -> resolver.resolve(role, fixtures.property().getId())).getId();
        return tx.execute(s -> ledger.accountLedger(id,
                new LedgerQueryService.LedgerFilter(null, null, null, null, leaseId, renterId)).closingBalance());
    }

    private UUID renterOf(UUID leaseId) {
        return tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow().getRenter().getId());
    }

    private String unitHolder() {
        return tx.execute(s -> unitRepo.findById(fixtures.unit().getId()).orElseThrow().getCurrentTenantName());
    }

    private void assertTrialBalanceBalances() {
        List<TrialBalanceRowDTO> rows = tx.execute(s -> ledger.trialBalance(LocalDate.of(2030, 1, 1), null));
        BigDecimal debit = rows.stream().map(TrialBalanceRowDTO::debit).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credit = rows.stream().map(TrialBalanceRowDTO::credit).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(debit).as("trial balance").isEqualByComparingTo(credit);
    }
}
