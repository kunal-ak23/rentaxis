package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.testsupport.ContractStep;

import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.lease.PostLeaseDryRunResponse;
import com.datagami.rentaxis.api.dto.lease.TransferLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TransferPreviewDTO;
import com.datagami.rentaxis.api.dto.ledger.TrialBalanceRowDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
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
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.JournalLine;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.JournalEntryRepository;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Spec 2026-09-24 §2, the worked example: A-102, 60,000 for 01/01–31/12/2026 (365
 * days, 164.383562 a day), deposit 3,000, four rent cheques of 15,000 on 1 Jan, 1 Apr,
 * 1 Jul and 1 Oct; January and April cleared. The renter moves on T = 15/05/2026
 * (135 days earned, 22,191.78) to a unit for 16/05–31/12 (230 days) at 41,589.04.
 * Unearned 37,808.22; C = 30,000 − 37,808.22 = −7,808.22 (prepaid); July and October
 * carried; a new row of 3,780.82 closes the gap.
 */
@SpringBootTest
class LeaseTransferIT extends AbstractPostgresIT {

    @Autowired LeaseTransferService transfers;
    @Autowired LeaseTerminationService termination;
    @Autowired com.datagami.rentaxis.core.service.SettlementService settlements;
    @Autowired LeaseDepositLedger depositLedger;
    @Autowired LeasePostingService posting;
    @Autowired LeaseRenewalService renewal;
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
    @Autowired JournalEntryRepository journals;
    @Autowired JournalLineRepository journalLines;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.datagami.rentaxis.core.service.vat.VatTaxPointService vatTaxPoints;
    @Autowired com.datagami.rentaxis.core.service.penalty.PenaltyAssessmentService penalties;

    private LeaseTestFixtures fixtures;

    private static final LocalDate CONTRACT = LocalDate.of(2025, 12, 20);
    private static final LocalDate START = LocalDate.of(2026, 1, 1);
    private static final LocalDate END = LocalDate.of(2026, 12, 31);
    private static final LocalDate JAN = LocalDate.of(2026, 1, 1);
    private static final LocalDate APR = LocalDate.of(2026, 4, 1);
    private static final LocalDate JUL = LocalDate.of(2026, 7, 1);
    private static final LocalDate OCT = LocalDate.of(2026, 10, 1);
    private static final LocalDate T = LocalDate.of(2026, 5, 15);
    private static final LocalDate B_START = LocalDate.of(2026, 5, 16);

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
    void theWorkedExampleOnTheSameProperty() {
        UUID a = leaseA(true);
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-201"));

        TransferPreviewDTO preview = transfers.preview(a, T, target.getId(), null);
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.earnedThrough()).isEqualByComparingTo("22191.78");
        assertThat(preview.unearned()).isEqualByComparingTo("37808.22");
        assertThat(preview.balanceCarried()).isEqualByComparingTo("-7808.22");
        assertThat(preview.depositCarried()).isEqualByComparingTo("3000");
        assertThat(preview.newDays()).isEqualTo(230);
        assertThat(preview.suggestedRent()).isEqualByComparingTo("37808.22");   // A's day rate × 230
        assertThat(preview.cheques()).extracting(TransferPreviewDTO.Row::chequeDate, TransferPreviewDTO.Row::disposition)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(JUL, "CARRY"), org.assertj.core.groups.Tuple.tuple(OCT, "CARRY"));

        UUID b = draftB(a, target, "41589.04");
        assertThat(lease(b).getStatus()).isEqualTo(LeaseStatus.DRAFT);
        assertThat(journalCount(JournalDocType.TCR)).as("a draft writes nothing").isZero();
        PostLeaseDryRunResponse dry = posting.dryRun(b);
        assertThat(dry.ok()).isTrue();
        // #100-f: the review lists the transfer's own journal groups, in posting order.
        PostLeaseDryRunResponse.TransferJournals groups = dry.journals().transfer();
        assertThat(groups).isNotNull();
        assertThat(groups.moveDate()).isEqualTo(T);
        assertThat(groups.pdrReversals()).as("July and October carried").isEqualTo(2);
        assertThat(groups.pdrReversalTotal()).isEqualByComparingTo("30000");
        assertThat(groups.unearned()).isEqualByComparingTo("37808.22");
        assertThat(groups.unearnedVat()).isZero();
        assertThat(groups.balanceCarried()).isEqualByComparingTo("-7808.22");
        assertThat(groups.balanceCarriedDate()).isEqualTo(B_START);
        assertThat(groups.depositCarried()).isEqualByComparingTo("3000");
        assertThat(journalCount(JournalDocType.TCR)).as("the dry run writes nothing").isZero();

        posting.post(ContractStep.generated(b));

        // A: ended at T with no fee, carried rows gone, nothing left — closed.
        Lease left = lease(a);
        assertThat(left.getStatus()).isEqualTo(LeaseStatus.CLOSED);
        assertThat(left.getTerminatedOn()).isEqualTo(T);
        JournalEntry tcr = journal(left.getTerminationJournalId());
        assertThat(tcr.getEntryDate()).isEqualTo(T);
        assertThat(debitOn(tcr, AccountRole.ADVANCE_RENT, fixtures.property())).isEqualByComparingTo("37808.22");
        assertThat(chequeOn(a, JUL).getStatus()).isEqualTo(ChequeStatus.TRANSFERRED);
        assertThat(chequeOn(a, OCT).getStatus()).isEqualTo(ChequeStatus.TRANSFERRED);

        // C carried by one JV on T + 1.
        List<JournalEntry> jvs = tx.execute(s -> journals.findAll()).stream()
                .filter(j -> j.getDocType() == JournalDocType.JV && b.equals(j.getSourceId())
                        && j.getNarration().startsWith("Balance carried")).toList();
        assertThat(jvs).singleElement().satisfies(j -> {
            assertThat(j.getEntryDate()).isEqualTo(B_START);
            assertThat(linesOf(j.getId())).extracting(JournalLine::getDebit).contains(new BigDecimal("7808.22"));
        });

        // B: the carried instruments registered on B, the gap row, and nothing owed.
        Lease moved = lease(b);
        assertThat(moved.getStatus()).isEqualTo(LeaseStatus.ACTIVE);
        List<Cheque> bRows = register(b);
        assertThat(bRows).allSatisfy(c -> assertThat(c.getStatus()).isEqualTo(ChequeStatus.REGISTERED));
        assertThat(bRows).filteredOn(c -> c.getTransferredFromId() != null).hasSize(2)
                .allSatisfy(c -> assertThat(c.getAmount()).isEqualByComparingTo("15000"));
        assertThat(chequeOn(a, JUL).getTransferredToId()).isIn(bRows.stream().map(Cheque::getId).toList());
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, a, fixtures.property())).isZero();
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, b, fixtures.property())).isZero();
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, a, fixtures.property())).isZero();
        assertThat(balanceOf(AccountRole.SECURITY_DEPOSIT, a, fixtures.property())).isZero();
        assertThat(balanceOf(AccountRole.SECURITY_DEPOSIT, b, fixtures.property())).isEqualByComparingTo("-3000");
        assertThat(moved.getChainId()).isEqualTo(left.getChainId());

        // Units flipped.
        assertThat(unit(fixtures.unit().getId()).getStatus()).isEqualTo(UnitStatus.VACANT);
        assertThat(unit(target.getId()).getStatus()).isEqualTo(UnitStatus.OCCUPIED);
        // PR #359 R1 P2-2: a carried cheque is live once, on B — the dashboard's expected
        // collection for July and the owner statement's instalments count it once.
        List<Object[]> july = tx.execute(s -> chequeRepo.aggregateMonthly(JUL, JUL.plusMonths(1), true, List.of(UUID.randomUUID())));
        assertThat(july).singleElement().satisfies(r -> assertThat((BigDecimal) r[1]).isEqualByComparingTo("15000"));
        var instalments = tx.execute(s -> new com.datagami.rentaxis.core.service.report.statement.StandardStatementSections
                .InstalmentsDue(chequeRepo).build(new com.datagami.rentaxis.core.service.report.statement.StatementContext(
                        fixtures.tenantId(), fixtures.property(), JUL, OCT)));
        assertThat(instalments.figures()).filteredOn(f -> f.key().equals("gross")).singleElement()
                .satisfies(f -> assertThat(f.amount()).isEqualByComparingTo("30000"));
        LeaseDTO aDto = tx.execute(s -> leaseService.getLeaseById(a));
        assertThat(aDto.getTransferredToLeaseId()).isEqualTo(b);
        assertTrialBalanceBalances();

        // Recognition to year end: A earned 22,191.78, B its 41,589.04.
        recognition.runTo(END, false);
        assertThat(balanceOf(AccountRole.ADVANCE_RENT, a, fixtures.property())).isZero();
        assertThat(balanceOf(AccountRole.ADVANCE_RENT, b, fixtures.property())).isZero();
    }

    /**
     * Plan A6 / review #494 item 3: the cheques carried onto B were handed over, and
     * receipted, with A. B's contract receipt lists only what B was posted with of its own.
     */
    @Test
    void aTransferSuccessorsContractReceiptLeavesOutTheCarriedCheques() throws Exception {
        UUID a = leaseA(true);
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-231"));
        // Posting A starts the signed-contract job, which holds A's row for a moment; the draft locks it NOWAIT.
        UUID b = null;
        for (int attempt = 1; b == null; attempt++) {
            try {
                b = draftB(a, target, "41589.04");
            } catch (com.datagami.rentaxis.api.exception.RowLockedException e) {
                if (attempt == 20) throw e;
                Thread.sleep(250);
            }
        }
        posting.post(ContractStep.generated(b));
        assertThat(register(b)).filteredOn(c -> c.getTransferredFromId() != null).hasSize(2);

        byte[] pdf = contractReceipts.receipt(b).pdf();

        String text;
        try (org.apache.pdfbox.pdmodel.PDDocument d = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            text = new org.apache.pdfbox.text.PDFTextStripper().getText(d);
        }
        assertThat(text).contains("620001").contains("Total (1)").contains("3,780.82")
                .doesNotContain("610043").doesNotContain("610044");
    }

    @Autowired com.datagami.rentaxis.core.service.ContractReceiptService contractReceipts;

    /** F15-07: every remaining cheque carried, nothing of B's own — the review is clean and the post goes through. */
    /** PR #389 review m6: the carried copy is the same paper, so its payee check travels with it. */
    @Test
    void theCarriedChequeKeepsItsPayeeAndTheConfirmedMismatch() {
        UUID a = leaseA(true);
        UUID confirmer = UUID.randomUUID();
        java.time.Instant at = java.time.Instant.parse("2026-03-01T09:00:00Z");
        UUID julId = chequeOn(a, JUL).getId();
        tx.executeWithoutResult(s -> {
            Cheque c = chequeRepo.findById(julId).orElseThrow();
            c.setPayeeName("Other Landlord LLC");
            c.setPayeeCheck(com.datagami.rentaxis.domain.entity.enums.PayeeCheck.MISMATCH);
            c.setPayeeMismatchConfirmedBy(confirmer);
            c.setPayeeMismatchConfirmedByName("Mona Clerk");
            c.setPayeeMismatchConfirmedAt(at);
            chequeRepo.save(c);
        });
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-202"));
        UUID b = draftB(a, target, "41589.04");

        posting.post(ContractStep.generated(b));

        UUID copyId = chequeOn(a, JUL).getTransferredToId();
        Cheque copy = register(b).stream().filter(c -> c.getId().equals(copyId)).findFirst().orElseThrow();
        assertThat(copy.getPayeeName()).isEqualTo("Other Landlord LLC");
        assertThat(copy.getPayeeCheck()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.PayeeCheck.MISMATCH);
        assertThat(copy.getPayeeMismatchConfirmedBy()).isEqualTo(confirmer);
        assertThat(copy.getPayeeMismatchConfirmedByName()).isEqualTo("Mona Clerk");
        assertThat(copy.getPayeeMismatchConfirmedAt()).isEqualTo(at);
    }

    @Test
    void aFullyCarriedTransferIsReadyToPostWithNoRowsOfItsOwn() {
        UUID a = leaseA(true);
        Property other = tx.execute(s -> fixtures.createProperty("FC"));
        Unit target = tx.execute(s -> fixtures.createUnit(other, "C-101"));
        UUID b = transfers.draft(a, request(T, target.getId(), List.of(line("RENT", "37808.22"))), posting).getId();
        assertThat(register(b)).isEmpty();
        var dry = posting.dryRun(b);
        assertThat(dry.errors()).isEmpty();
        assertThat(dry.ok()).isTrue();
        // F15-13: the review lists the carried cheques the post registers, and counts their PDRs.
        assertThat(dry.carriedCheques()).isNotEmpty();
        assertThat(dry.journals().pdr()).isEqualTo(dry.carriedCheques().size());
        // Owner, 7 Dec 2026: a transfer successor posts from DRAFT — no contract to generate first.
        assertThat(dry.contractRequired()).isFalse();
        assertThat(lease(b).getStatus()).isEqualTo(LeaseStatus.DRAFT);
        posting.post(b);
        assertThat(lease(b).getStatus()).isEqualTo(LeaseStatus.ACTIVE);
        assertTrialBalanceBalances();
    }

    /**
     * #100 (spec §2 "concurrent posts"): two Post clicks on the same transfer race.
     * The post locks B, then A; the loser finds B no longer a draft and is refused.
     * One TCO on B, one TCR on A, and the books still balance.
     */
    @Test
    void twoConcurrentPostsOfOneTransferPostItOnce() throws Exception {
        UUID a = leaseA(true);
        Property other = tx.execute(s -> fixtures.createProperty("CC"));
        Unit target = tx.execute(s -> fixtures.createUnit(other, "C-301"));
        UUID b = transfers.draft(a, request(T, target.getId(), List.of(line("RENT", "37808.22"))), posting).getId();
        UUID tenant = fixtures.tenantId();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var go = new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.concurrent.Callable<Object> post = () -> {
                TenantContextHolder.setTenantId(tenant);
                LeaseTestFixtures.authenticateAsTenantAdmin();
                try {
                    go.await(20, java.util.concurrent.TimeUnit.SECONDS);
                    return posting.post(ContractStep.generated(b));
                } finally {
                    TenantContextHolder.clear();
                    LeaseTestFixtures.clearAuth();
                }
            };
            var one = pool.submit(post);
            var two = pool.submit(post);
            go.countDown();
            int ok = 0;
            List<Throwable> refused = new java.util.ArrayList<>();
            for (var f : List.of(one, two)) {
                try {
                    f.get(60, java.util.concurrent.TimeUnit.SECONDS);
                    ok++;
                } catch (java.util.concurrent.ExecutionException e) {
                    refused.add(e.getCause());
                }
            }
            assertThat(ok).as("exactly one post wins").isEqualTo(1);
            assertThat(refused).singleElement().isInstanceOf(BusinessRuleViolationException.class);
        } finally {
            go.countDown();
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("select count(*) from journal_entries where tenant_id = ? and lease_id = ? and doc_type = 'TCO'",
                Long.class, tenant, b)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("select count(*) from journal_entries where tenant_id = ? and lease_id = ? and doc_type = 'TCR'",
                Long.class, tenant, a)).isEqualTo(1L);
        assertThat(lease(b).getStatus()).isEqualTo(LeaseStatus.ACTIVE);
        // Fully carried, A has nothing left to settle and closes.
        assertThat(lease(a).getStatus()).isIn(LeaseStatus.TERMINATED, LeaseStatus.CLOSED);
        assertTrialBalanceBalances();
    }

    /**
     * S16-06: the carried rows do not cover the new contract plus C and B has no row
     * of its own. The dry run used to drop "no cheque grid" and skip the balance
     * check, so it said ok and the post refused with the gap; it now refuses with
     * the post's own message.
     */
    @Test
    void aDryRunRefusesWhatThePostRefusesWhenTheCarriedRowsLeaveABalanceToCollect() {
        UUID a = leaseA(true);
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-211"));
        UUID b = transfers.draft(a, request(T, target.getId(), List.of(line("RENT", "41589.04"))), posting).getId();
        assertThat(register(b)).isEmpty();

        PostLeaseDryRunResponse dry = posting.dryRun(b);
        assertThat(dry.ok()).isFalse();
        assertThat(dry.chequeTotal()).as("the carried rows count in the grid, as on post").isEqualByComparingTo("30000");
        String gap = "the rows must total 33,780.82 (3,780.82 still to collect)";
        assertThat(String.join(" ", dry.errors())).contains(gap);
        assertThatThrownBy(() -> posting.post(ContractStep.generated(b))).isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining(gap);
        assertThat(lease(a).getStatus()).as("rolled back").isEqualTo(LeaseStatus.ACTIVE);
    }

    /**
     * S16-11: the renter paid the whole year up front (one cleared cheque). The
     * carried balance pays the new term in full, so B posts with no grid of its
     * own — the dry run and the post agree — and nothing is owed on either lease.
     */
    @Test
    void aFullyPrepaidTenancyTransfersWithNoGrid() {
        UUID a = prepaidLeaseA(line("RENT", "60000"), "60000");
        Property other = tx.execute(s -> fixtures.createProperty("PP"));
        Unit target = tx.execute(s -> fixtures.createUnit(other, "P-101"));
        TransferPreviewDTO preview = transfers.preview(a, T, target.getId(), null);
        assertThat(preview.balanceCarried()).isEqualByComparingTo("-37808.22");
        assertThat(preview.gapToCollect()).isEqualByComparingTo("0");

        UUID b = transfers.draft(a, request(T, target.getId(), List.of(line("RENT", "37808.22"))), posting).getId();
        PostLeaseDryRunResponse dry = posting.dryRun(b);
        assertThat(dry.errors()).isEmpty();
        assertThat(dry.ok()).isTrue();
        posting.post(ContractStep.generated(b));

        assertThat(lease(b).getStatus()).isEqualTo(LeaseStatus.ACTIVE);
        assertThat(register(b)).isEmpty();
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, a, fixtures.property())).isZero();
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, b, other)).isZero();
        assertThat(lease(a).getStatus()).isEqualTo(LeaseStatus.CLOSED);
        assertTrialBalanceBalances();
    }

    /** R1 P3-5: a fine still proposed on the lease left behind lapses with the transfer (it can no longer be charged). */
    @Test
    void aProposedPenaltyOnTheLeaseLeftBehindLapsesWithTheTransfer() {
        UUID a = prepaidLeaseA(line("RENT", "60000"), "60000");
        var proposed = penalties.propose(new com.datagami.rentaxis.api.dto.penalty.ProposePenaltyRequest(a, null,
                com.datagami.rentaxis.domain.entity.enums.PenaltyReason.LATE_PAYMENT, new BigDecimal("500"), "Late"), null);
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-214"));
        UUID b = transfers.draft(a, request(T, target.getId(), List.of(line("RENT", "37808.22"))), posting).getId();
        posting.post(ContractStep.generated(b));
        String row = jdbc.queryForObject("select status || '|' || resolution_note from penalty_assessments where id = ?",
                String.class, proposed.id());
        assertThat(row).startsWith("WAIVED|Lapsed: not decided before the tenancy moved to A-214 on 15/05/2026");
    }

    /** S16-11: a prepaid renter moving to a cheaper term keeps the surplus as a credit on the new lease. */
    @Test
    void aPrepaidTransferToACheaperTermLeavesTheSurplusAsACredit() {
        UUID a = prepaidLeaseA(line("RENT", "60000"), "60000");
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-212"));
        UUID b = transfers.draft(a, request(T, target.getId(), List.of(line("RENT", "30000"))), posting).getId();
        assertThat(posting.dryRun(b).ok()).isTrue();
        posting.post(ContractStep.generated(b));
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, b, fixtures.property())).isEqualByComparingTo("-7808.22");
        assertTrialBalanceBalances();
    }

    /**
     * S16-11 with VAT: an instalment-VAT lease paid up front. B has no instalment to
     * carry a tax point, and the consideration was received in advance, so B's VAT is
     * declared on its contract with a tax invoice (CONTRACT timing).
     */
    @Test
    void aPrepaidVatTransferDeclaresTheNewTermsVatOnItsContract() {
        UUID a = prepaidLeaseA(com.datagami.rentaxis.testsupport.LeaseTestFixtures.vatLine("RENT", "60000"), "63000");
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-213"));
        UUID b = transfers.draft(a, request(T, target.getId(),
                List.of(com.datagami.rentaxis.testsupport.LeaseTestFixtures.vatLine("RENT", "37000"))), posting).getId();
        PostLeaseDryRunResponse dry = posting.dryRun(b);
        assertThat(dry.errors()).isEmpty();
        assertThat(dry.notices()).singleElement().asString().contains("declared on the contract date");
        posting.post(ContractStep.generated(b));
        assertThat(lease(b).getVatTiming()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.VatTiming.CONTRACT);
        Boolean documented = tx.execute(s -> vatTaxPoints.contractDocumented(b));
        assertThat(documented).as("tax invoice issued").isTrue();
        assertThat(jdbc.queryForObject("select coalesce(sum(vat_amount),0) from vat_tax_points where lease_id = ? and status = 'POSTED'",
                BigDecimal.class, b)).isEqualByComparingTo("1850.00");
        assertTrialBalanceBalances();
    }

    @Test
    void acrossPropertiesTheDepositAndPdcsMoveBetweenTheLeaves() {
        UUID a = leaseA(true);
        Property other = tx.execute(s -> fixtures.createProperty("OTH"));
        Unit target = tx.execute(s -> fixtures.createUnit(other, "B-301"));
        UUID b = draftB(a, target, "41589.04");
        posting.post(ContractStep.generated(b));
        assertThat(balanceOf(AccountRole.SECURITY_DEPOSIT, b, other)).isEqualByComparingTo("-3000");
        assertThat(balanceOf(AccountRole.SECURITY_DEPOSIT, a, fixtures.property())).isZero();
        assertThat(leaf(AccountRole.SECURITY_DEPOSIT, other)).isNotEqualTo(leaf(AccountRole.SECURITY_DEPOSIT, fixtures.property()));
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, b, other)).isEqualByComparingTo("33780.82");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, b, other)).isZero();
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, a, fixtures.property())).isZero();
        assertTrialBalanceBalances();
    }

    /**
     * PR #359 R1 P1-1, the spec's missing test: the renter moves across properties,
     * then leaves the new unit. The deposit ledger follows the carried deposit to B's
     * property's leaf, the settlement refunds it once, and the liability is nil on
     * both properties. Same-property below.
     */
    @Test
    void theCarriedDepositIsRefundedOnceWhenTheNewLeaseEnds_acrossProperties() {
        UUID a = leaseA(true);
        Property other = tx.execute(s -> fixtures.createProperty("OTH"));
        Unit target = tx.execute(s -> fixtures.createUnit(other, "B-302"));
        UUID b = draftB(a, target, "41589.04");
        posting.post(ContractStep.generated(b));
        endAndSettle(b, fixtures.property(), other);
    }

    @Test
    void theCarriedDepositIsRefundedOnceWhenTheNewLeaseEnds_sameProperty() {
        UUID a = leaseA(true);
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-206"));
        UUID b = draftB(a, target, "41589.04");
        posting.post(ContractStep.generated(b));
        endAndSettle(b, fixtures.property(), fixtures.property());
    }

    private void endAndSettle(UUID b, Property from, Property to) {
        BigDecimal held = tx.execute(s -> depositLedger.depositHeld(leaseRepo.findById(b).orElseThrow()));
        assertThat(held)
                .as("the ledger sees the carried deposit on B").isEqualByComparingTo("3000");
        LocalDate end = LocalDate.of(2026, 6, 30);
        termination.terminate(b, new com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest(end, null, null, null), null);
        var settled = settlements.finalizeSettlement(b,
                new com.datagami.rentaxis.api.dto.settlement.FinalizeSettlementRequest(end, null, true), null);
        assertThat(settled.getDepositsHeld()).isEqualByComparingTo("3000");
        UUID sdFrom = leaf(AccountRole.SECURITY_DEPOSIT, from);
        UUID sdTo = leaf(AccountRole.SECURITY_DEPOSIT, to);
        assertThat(jdbc.queryForObject("select coalesce(sum(debit - credit), 0) from journal_lines where account_id = ?",
                BigDecimal.class, sdFrom)).as("deposit liability on the old property").isZero();
        assertThat(jdbc.queryForObject("select coalesce(sum(debit - credit), 0) from journal_lines where account_id = ?",
                BigDecimal.class, sdTo)).as("deposit liability on the new property").isZero();
        assertThat(jdbc.queryForObject("select coalesce(sum(l.debit), 0) from journal_lines l join journal_entries e"
                + " on e.id = l.journal_entry_id where e.doc_type = 'STL' and l.account_id = ?", BigDecimal.class, sdTo))
                .as("released once").isEqualByComparingTo("3000");
        assertTrialBalanceBalances();
    }

    @Test
    void aBouncedRowStaysOnTheLeaseLeftBehindWhichIsNotClosed() {
        UUID a = leaseA(false);   // January cleared, April bounced
        Cheque april = chequeOn(a, APR);
        chequeService.deposit(april.getId(), ChequeActionRequest.on(APR));
        chequeService.bounce(april.getId(), new ChequeActionRequest(APR, null, ChequeFailureReason.BOUNCE, null));
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-202"));
        // C excludes the bounced 15,000: the gap is the same as the worked example's.
        UUID b = draftB(a, target, "41589.04");
        posting.post(ContractStep.generated(b));
        assertThat(lease(a).getStatus()).isEqualTo(LeaseStatus.TERMINATED);
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, a, fixtures.property())).isEqualByComparingTo("15000");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, b, fixtures.property())).isZero();
        assertTrialBalanceBalances();
    }

    /** #100-f: a lease that is not a transfer successor has no transfer groups (old clients see the three counts). */
    @Test
    void aPlainDraftsDryRunHasNoTransferGroups() {
        UUID plain = fixtures.draftLease(CONTRACT, START, END, List.of(line("RENT", "60000")));
        PostLeaseDryRunResponse dry = posting.dryRun(plain);
        assertThat(dry.journals().transfer()).isNull();
        assertThat(dry.journals().tco()).isEqualTo(1);
    }

    /**
     * #100-d: the statement of the lease left behind explains its zero deposit with a
     * "carried to" line, the figure the deposit JV moved — not refundable, so it is
     * not in the net refund — and a manager who cannot read B's building sees the
     * amount without B's id or unit.
     */
    @Test
    void theLeaseLeftBehindShowsItsDepositCarriedToTheNewLease() {
        UUID a = leaseA(false);   // April bounced, so A stays TERMINATED and needs a settlement
        Cheque april = chequeOn(a, APR);
        chequeService.deposit(april.getId(), ChequeActionRequest.on(APR));
        chequeService.bounce(april.getId(), new ChequeActionRequest(APR, null, ChequeFailureReason.BOUNCE, null));
        var before = settlements.statement(a);
        assertThat(before.depositCarriedTo()).as("nothing carried before the transfer").isNull();
        assertThat(before.depositsHeld()).isEqualByComparingTo("3000");

        Property other = tx.execute(s -> fixtures.createProperty("OTD"));
        Unit target = tx.execute(s -> fixtures.createUnit(other, "B-310"));
        UUID b = draftB(a, target, "41589.04");
        assertThat(settlements.statement(a).depositCarriedTo()).as("a draft transfer carries nothing").isNull();
        posting.post(ContractStep.generated(b));
        long journalsBefore = jdbc.queryForObject("select count(*) from journal_entries where tenant_id = ?",
                Long.class, fixtures.tenantId());

        var stmt = settlements.statement(a);
        assertThat(stmt.depositsHeld()).isZero();
        assertThat(stmt.depositCarriedTo()).isNotNull();
        assertThat(stmt.depositCarriedTo().leaseId()).isEqualTo(b);
        assertThat(stmt.depositCarriedTo().unitIdentifier()).isEqualTo("B-310");
        assertThat(stmt.depositCarriedTo().amount()).isEqualByComparingTo("3000");
        // Display only: the refund is the bounced debt, the carried deposit not offered back.
        assertThat(stmt.netRefund()).isEqualByComparingTo("-15000");
        assertThat(settlements.statement(b).depositCarriedTo()).as("B has no successor").isNull();
        assertThat(jdbc.queryForObject("select count(*) from journal_entries where tenant_id = ?",
                Long.class, fixtures.tenantId())).as("reading writes nothing").isEqualTo(journalsBefore);

        // A manager of A's building only: the line still explains the zero, B stays unnamed.
        asPropertyManagerFor(fixtures.property().getId());
        var masked = settlements.statement(a).depositCarriedTo();
        assertThat(masked.amount()).isEqualByComparingTo("3000");
        assertThat(masked.leaseId()).isNull();
        assertThat(masked.unitIdentifier()).isNull();
        fixtures.asTenantAdmin();
    }

    /**
     * A grid that does not cover the contract plus C less the carried rows is refused
     * with the exact gap, and the whole transfer rolls back. A row kept on A stays
     * there for collection and its money reaches B through C.
     */
    @Test
    void aShortGridIsRefusedWithTheGapAndAKeptRowStaysOnTheOldLease() {
        UUID a = leaseA(true);
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-203"));
        LeaseDTO draft = transfers.draft(a, request(T, target.getId(), List.of(line("RENT", "41589.04"))), posting);
        UUID b = draft.getId();
        chequeGeneration.saveRows(b, List.of(row("620009", B_START, B_START, "3000")));
        PostLeaseDryRunResponse dry = posting.dryRun(b);
        assertThat(dry.ok()).isFalse();
        assertThat(String.join(" ", dry.errors())).contains("780.82 still to collect");
        assertThatThrownBy(() -> posting.post(ContractStep.generated(b))).isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("780.82 still to collect");
        assertThat(lease(a).getStatus()).as("rolled back").isEqualTo(LeaseStatus.ACTIVE);
        assertThat(chequeOn(a, OCT).getStatus()).isEqualTo(ChequeStatus.REGISTERED);

        // Re-drafted with July kept on A (in the drawer until its date): its money
        // reaches B through C, so October carried plus 3,780.82 still adds up.
        tx.executeWithoutResult(st -> leaseService.deleteDraftLease(b));
        UUID b2 = transfers.draft(a, new TransferLeaseRequest(T, target.getId(), null, null,
                List.of(line("RENT", "41589.04")), List.of(new TransferLeaseRequest.ChequeDisposition(
                        chequeOn(a, JUL).getId(), "KEEP"))), posting).getId();
        chequeGeneration.saveRows(b2, List.of(row("620010", B_START, B_START, "3780.82")));
        posting.post(ContractStep.generated(b2));
        assertThat(chequeOn(a, JUL).getStatus()).isEqualTo(ChequeStatus.REGISTERED);
        assertThat(register(b2)).filteredOn(c -> c.getTransferredFromId() != null).singleElement()
                .satisfies(c -> assertThat(c.getChequeDate()).isEqualTo(OCT));
        assertThat(lease(a).getStatus()).as("July is still to collect on A").isEqualTo(LeaseStatus.TERMINATED);
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, a, fixtures.property())).isZero();
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, b2, fixtures.property())).isZero();
        Cheque july = chequeOn(a, JUL);
        chequeService.deposit(july.getId(), ChequeActionRequest.on(JUL));
        chequeService.clear(july.getId(), ChequeActionRequest.on(JUL));
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, a, fixtures.property())).isZero();
        assertTrialBalanceBalances();
    }

    /** No lines sent: A's recurring lines at A's day rate, the typed rent in place of the suggestion, no deposit line. */
    @Test
    void theTypedRentReplacesTheSuggestionAndTheDepositIsNotChargedAgain() {
        UUID a = leaseA(true);
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-205"));
        LeaseDTO b = transfers.draft(a, new TransferLeaseRequest(T, target.getId(), null, null, null, null,
                new BigDecimal("41589.04")), posting);
        List<com.datagami.rentaxis.api.dto.lease.LeaseLineDTO> lines = tx.execute(s -> leaseService.getLines(b.getId()));
        assertThat(lines).extracting(com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::chargeTypeCode,
                        com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::grossAmount)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("RENT", new BigDecimal("41589.04")));
        assertThat(b.getTransferredFromLeaseId()).isEqualTo(a);
        assertThat(b.getTransferMoveDate()).isEqualTo(T);
    }

    /**
     * PR #359 R2: a lease posted under the at-posting rule (every lease before #358,
     * and every cut-over) charged its annual parking fee for the whole term at posting;
     * that charge reaches B through C. B's default lines leave the fee out, and a fee
     * line added to B by hand is refused at post (refused rather than warned: posting
     * it would bill the renter twice).
     */
    @Test
    void aFeeChargedAtPostingIsNotChargedAgainOnTheNewLease() {
        UUID a = fixtures.draftLease(CONTRACT, START, END,
                List.of(line("RENT", "60000"), line("SECURITY_DEPOSIT", "3000"), line("PARKING_FEE", "3650")));
        jdbc.update("update leases set fee_timing = 'AT_POSTING' where id = ?", a);
        chequeGeneration.saveRows(a, List.of(
                row("630040", CONTRACT, CONTRACT, "3000"),
                row("630041", CONTRACT, JAN, "18650"),
                row("630042", CONTRACT, APR, "15000"),
                row("630043", CONTRACT, JUL, "15000"),
                row("630044", CONTRACT, OCT, "15000")));
        posting.post(ContractStep.generated(a));
        for (LocalDate d : List.of(CONTRACT, JAN, APR)) {
            Cheque c = chequeOn(a, d);
            chequeService.deposit(c.getId(), ChequeActionRequest.on(d));
            chequeService.clear(c.getId(), ChequeActionRequest.on(d));
        }
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-207"));
        LeaseDTO byDefault = transfers.draft(a, request(T, target.getId(), null), posting);
        List<com.datagami.rentaxis.api.dto.lease.LeaseLineDTO> lines = tx.execute(s -> leaseService.getLines(byDefault.getId()));
        assertThat(lines).extracting(com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::chargeTypeCode).containsExactly("RENT");
        tx.executeWithoutResult(st -> leaseService.deleteDraftLease(byDefault.getId()));

        LeaseDTO byHand = transfers.draft(a, request(T, target.getId(),
                List.of(line("RENT", "41589.04"), line("PARKING_FEE", "2304.66"))), posting);
        chequeGeneration.saveRows(byHand.getId(), List.of(row("630050", B_START, B_START, "6085.48")));
        // F15-07: the review lists the refusal the post will raise.
        assertThat(posting.dryRun(byHand.getId()).errors()).anyMatch(e -> e.contains("was charged on the old lease"));
        assertThatThrownBy(() -> posting.post(ContractStep.generated(byHand.getId())))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.transferFeeChargedTwice");
        assertThat(lease(a).getStatus()).isEqualTo(LeaseStatus.ACTIVE);
    }

    /**
     * Sim r22 S22-02 follow-through: the "charged twice" refusal asks whether A's at-posting fee
     * still ran after T over the term it was charged for. A cut-over lease for 2025, parking
     * charged at posting for 2025, extended through 2026 (rent only): a transfer on 15/05/2026
     * may charge parking on B, because A's parking ended on 31/12/2025.
     */
    @Test
    void anExtendedLeasesFeeThatEndedBeforeTheMoveMayBeChargedOnTheNewLease() {
        LocalDate start = LocalDate.of(2025, 1, 1), end = LocalDate.of(2025, 12, 31);
        UUID a = fixtures.draftLease(LocalDate.of(2024, 12, 20), start, end,
                List.of(line("RENT", "60000"), line("PARKING_FEE", "3650")));
        jdbc.update("update leases set fee_timing = 'AT_POSTING' where id = ?", a);
        chequeGeneration.saveRows(a, List.of(row("680041", LocalDate.of(2024, 12, 20), LocalDate.of(2025, 1, 1), "63650")));
        posting.post(ContractStep.generated(a));
        renewal.extend(a, new com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest(END, null,
                List.of(new LeaseLineInput(null, "RENT", new BigDecimal("60000"), BigDecimal.ZERO, null, null, null, null, null)),
                List.of(LeaseTestFixtures.chequeRow("60000", LocalDate.of(2026, 1, 1)))));
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-209"));
        LeaseDTO b = transfers.draft(a, request(T, target.getId(),
                List.of(line("RENT", "37808.22"), line("PARKING_FEE", "2304.66"))), posting);
        assertThat(posting.dryRun(b.getId()).errors()).as("A's parking ended on 31/12/2025, before the move")
                .noneMatch(e -> e.contains("was charged on the old lease"));
    }

    /**
     * Sim r22 S22-02: after an extension, B's default fee line is A's fee pro rata over the
     * year it was charged for (3,650 × 230 ÷ 365 = 2,300), not over the extended 455 days.
     */
    @Test
    void anExtendedLeasesFeeIsCarriedPerDayOfItsOwnTerm() {
        UUID a = fixtures.draftLease(CONTRACT, START, END, List.of(line("RENT", "60000"), line("PARKING_FEE", "3650")));
        chequeGeneration.saveRows(a, List.of(
                row("670041", CONTRACT, JAN, "15912.50"),
                row("670042", CONTRACT, APR, "15912.50"),
                row("670043", CONTRACT, JUL, "15912.50"),
                row("670044", CONTRACT, OCT, "15912.50")));
        posting.post(ContractStep.generated(a));
        renewal.extend(a, new com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest(LocalDate.of(2027, 3, 31), null,
                List.of(new LeaseLineInput(null, "RENT", new BigDecimal("14794.52"), BigDecimal.ZERO, null, null, null, null, null)),
                List.of(LeaseTestFixtures.chequeRow("14794.52", LocalDate.of(2027, 1, 2)))));
        var lines = tx.execute(s -> transfers.defaultLines(lease(a), B_START, END));
        assertThat(lines).extracting(LeaseLineInput::grossAmount).contains(new BigDecimal("2300.00"));
    }

    // ------------------------------------------------------------------
    // Sim r24 S24-01: what A charges for B's days, line by line
    // ------------------------------------------------------------------

    private static LeaseLineInput dated(String code, String gross, LocalDate from, LocalDate to) {
        return new LeaseLineInput(null, code, new BigDecimal(gross), BigDecimal.ZERO, null, null, null, from, to);
    }

    private static final LocalDate MAR31 = LocalDate.of(2026, 3, 31);
    private static final LocalDate APR1 = LocalDate.of(2026, 4, 1);

    /** Stepped rent 30,000 for Jan–Mar (90 days), 45,000 for Apr–Dec (275 days). */
    private UUID steppedDraft(LeaseLineInput... more) {
        List<LeaseLineInput> lines = new java.util.ArrayList<>(List.of(
                dated("RENT", "30000", START, MAR31), dated("RENT", "45000", APR1, END)));
        lines.addAll(List.of(more));
        return fixtures.draftLease(CONTRACT, START, END, lines);
    }

    private record L(String code, BigDecimal gross, LocalDate from, LocalDate to) {
    }

    private List<L> defaults(UUID a, LocalDate bStart, LocalDate bEnd) {
        return tx.execute(s -> transfers.defaultLines(lease(a), bStart, bEnd).stream()
                .map(l -> new L(chargeTypeRepo.findById(l.chargeTypeId()).orElseThrow().getCode(),
                        l.grossAmount(), l.periodStart(), l.periodEnd())).toList());
    }

    @Autowired com.datagami.rentaxis.domain.repository.ChargeTypeRepository chargeTypeRepo;

    /** The report's repro, in this file's dates: a move inside step 2 carries step 2's day rate (45,000 × 230 ÷ 275). */
    @Test
    void aMoveInALaterStepCarriesTheStepInForce() {
        UUID a = steppedDraft();
        assertThat(defaults(a, B_START, END)).containsExactly(
                new L("RENT", new BigDecimal("37636.36"), null, null));
    }

    /** A move in step 1: the rest of step 1 at its rate, then step 2 re-dated onto B at its own figure. */
    @Test
    void aMoveInStepOneCarriesTheRestOfItAndTheLaterStepReDated() {
        UUID a = steppedDraft();
        LocalDate bStart = LocalDate.of(2026, 2, 15);
        assertThat(defaults(a, bStart, END)).containsExactly(
                new L("RENT", new BigDecimal("15000.00"), bStart, MAR31),   // 30,000 × 45 ÷ 90
                new L("RENT", new BigDecimal("45000.00"), APR1, END));
    }

    /**
     * A dated own fee ("a 2nd bay from March", 1,200 for 01/03–31/12, 306 days) running into
     * B's term is carried at its rate (1,200 × 230 ÷ 306); a dated fee that ended before B
     * starts is not; an undated fee runs over the own term as before.
     */
    @Test
    void datedFeesActiveAfterTheMoveAreCarriedAndEndedOnesAreNot() {
        UUID a = steppedDraft(dated("PARKING_FEE", "1200", LocalDate.of(2026, 3, 1), END),
                dated("PARKING_FEE", "590", START, LocalDate.of(2026, 2, 28)),
                line("PARKING_FEE", "3650"));
        assertThat(defaults(a, B_START, END)).containsExactly(
                new L("RENT", new BigDecimal("37636.36"), null, null),
                new L("PARKING_FEE", new BigDecimal("901.96"), null, null),
                new L("PARKING_FEE", new BigDecimal("2300.00"), null, null));
    }

    /**
     * An extended flat lease (2026 at 60,000, extended through 31/03/2027 at 14,794.52): the
     * own term's rest at the original rate, the extension window at the extension's rate,
     * each dated onto B — not the original rate over the extended days.
     */
    @Test
    void anExtendedLeasesExtensionWindowIsPricedAtTheExtensionsRate() {
        UUID a = fixtures.draftLease(CONTRACT, START, END, List.of(line("RENT", "60000"), line("PARKING_FEE", "3650")));
        chequeGeneration.saveRows(a, List.of(
                row("690041", CONTRACT, JAN, "15912.50"),
                row("690042", CONTRACT, APR, "15912.50"),
                row("690043", CONTRACT, JUL, "15912.50"),
                row("690044", CONTRACT, OCT, "15912.50")));
        posting.post(ContractStep.generated(a));
        LocalDate extEnd = LocalDate.of(2027, 3, 31);
        renewal.extend(a, new com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest(extEnd, null,
                List.of(new LeaseLineInput(null, "RENT", new BigDecimal("14794.52"), BigDecimal.ZERO, null, null, null, null, null)),
                List.of(LeaseTestFixtures.chequeRow("14794.52", LocalDate.of(2027, 1, 2)))));
        assertThat(defaults(a, B_START, extEnd)).containsExactly(
                new L("RENT", new BigDecimal("37808.22"), B_START, END),
                new L("PARKING_FEE", new BigDecimal("2300.00"), B_START, END),
                new L("RENT", new BigDecimal("14794.52"), LocalDate.of(2027, 1, 1), extEnd));

        // The preview's suggested rent is what A charges for B's days; the draft takes the dated lines.
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-231"));
        assertThat(transfers.preview(a, T, target.getId(), null).suggestedRent()).isEqualByComparingTo("52602.74");
        LeaseDTO b = transfers.draft(a, request(T, target.getId(), null), posting);
        List<com.datagami.rentaxis.api.dto.lease.LeaseLineDTO> bLines = tx.execute(s -> leaseService.getLines(b.getId()));
        assertThat(bLines)
                .extracting(com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::chargeTypeCode,
                        com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::grossAmount,
                        com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::periodStart)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("RENT", new BigDecimal("37808.22"), B_START),
                        org.assertj.core.groups.Tuple.tuple("PARKING_FEE", new BigDecimal("2300.00"), B_START),
                        org.assertj.core.groups.Tuple.tuple("RENT", new BigDecimal("14794.52"), LocalDate.of(2027, 1, 1)));
    }

    /**
     * Review P3-1 of #435, by window not by type: A's parking was charged at posting for 2026
     * (AT_POSTING, a cut-over), and the extension into 2027 charges parking again over time.
     * A move in May carries no parking for B's 2026 days (A charged them already) but does
     * carry the extension's 2027 parking, dated to its window, and the post accepts it. A
     * parking line by hand over B's 2026 days is still refused as a second charge.
     */
    @Test
    void anAtPostingFeeBlocksOnlyItsOwnWindowNotTheExtensionsSameFee() {
        UUID a = fixtures.draftLease(CONTRACT, START, END, List.of(line("RENT", "60000"), line("PARKING_FEE", "3650")));
        jdbc.update("update leases set fee_timing = 'AT_POSTING' where id = ?", a);
        chequeGeneration.saveRows(a, List.of(row("691041", CONTRACT, JAN, "63650")));
        posting.post(ContractStep.generated(a));
        jdbc.update("update leases set fee_timing = 'OVER_TERM' where id = ?", a);
        LocalDate extEnd = LocalDate.of(2027, 3, 31);
        LocalDate jan27 = LocalDate.of(2027, 1, 1);
        renewal.extend(a, new com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest(extEnd, null,
                List.of(new LeaseLineInput(null, "RENT", new BigDecimal("14794.52"), BigDecimal.ZERO, null, null, null, null, null),
                        new LeaseLineInput(null, "PARKING_FEE", new BigDecimal("900"), BigDecimal.ZERO, null, null, null, null, null)),
                List.of(LeaseTestFixtures.chequeRow("15694.52", LocalDate.of(2027, 1, 2)))));
        assertThat(defaults(a, B_START, extEnd)).containsExactly(
                new L("RENT", new BigDecimal("37808.22"), B_START, END),
                new L("RENT", new BigDecimal("14794.52"), jan27, extEnd),
                new L("PARKING_FEE", new BigDecimal("900.00"), jan27, extEnd));
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-234"));
        LeaseDTO b = transfers.draft(a, request(T, target.getId(), null), posting);
        assertThat(posting.dryRun(b.getId()).errors()).noneMatch(e -> e.contains("was charged on the old lease"));
        tx.executeWithoutResult(st -> leaseService.deleteDraftLease(b.getId()));

        LeaseDTO byHand = transfers.draft(a, request(T, target.getId(), List.of(line("RENT", "52602.74"),
                dated("PARKING_FEE", "500", B_START, END))), posting);
        assertThat(posting.dryRun(byHand.getId()).errors()).anyMatch(e -> e.contains("was charged on the old lease"));
    }

    /** B running past A's end: the line in force on A's last day runs on at its rate (60,000 × 261 ÷ 365). */
    @Test
    void aLongerNewTermRunsTheLastLineOnAtItsRate() {
        UUID a = fixtures.draftLease(CONTRACT, START, END, List.of(line("RENT", "60000")));
        assertThat(defaults(a, B_START, LocalDate.of(2027, 1, 31))).containsExactly(
                new L("RENT", new BigDecimal("42904.11"), null, null));
    }

    /** The same on a stepped lease: the last step runs on (45,000 × 261 ÷ 275). */
    @Test
    void aLongerNewTermRunsTheLastStepOnAtItsRate() {
        UUID a = steppedDraft();
        assertThat(defaults(a, B_START, LocalDate.of(2027, 1, 31))).containsExactly(
                new L("RENT", new BigDecimal("42709.09"), null, null));
    }

    /** A stepped lease transferred end to end: the preview suggests what A charges; a typed rent replaces the steps. */
    @Test
    void aSteppedLeaseTransfersAtTheStepsInForceAndATypedRentReplacesTheSteps() {
        UUID a = steppedDraft();
        chequeGeneration.saveRows(a, List.of(row("690051", CONTRACT, JAN, "75000")));
        posting.post(ContractStep.generated(a));
        Cheque paid = chequeOn(a, JAN);
        chequeService.deposit(paid.getId(), ChequeActionRequest.on(JAN));
        chequeService.clear(paid.getId(), ChequeActionRequest.on(JAN));
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-233"));
        LocalDate t = LocalDate.of(2026, 2, 14);
        TransferPreviewDTO pv = transfers.preview(a, t, target.getId(), null);
        assertThat(pv.problems()).isEmpty();
        assertThat(pv.suggestedRent()).isEqualByComparingTo("60000.00");   // 15,000 + 45,000

        LeaseDTO typed = transfers.draft(a, new TransferLeaseRequest(t, target.getId(), null, null, null, null,
                new BigDecimal("58000")), posting);
        List<com.datagami.rentaxis.api.dto.lease.LeaseLineDTO> typedLines = tx.execute(s -> leaseService.getLines(typed.getId()));
        assertThat(typedLines)
                .extracting(com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::chargeTypeCode,
                        com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::grossAmount)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("RENT", new BigDecimal("58000.00")));
        tx.executeWithoutResult(st -> leaseService.deleteDraftLease(typed.getId()));

        LeaseDTO b = transfers.draft(a, request(t, target.getId(), null), posting);
        List<com.datagami.rentaxis.api.dto.lease.LeaseLineDTO> stepLines = tx.execute(s -> leaseService.getLines(b.getId()));
        assertThat(stepLines)
                .extracting(com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::grossAmount,
                        com.datagami.rentaxis.api.dto.lease.LeaseLineDTO::periodStart)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(new BigDecimal("15000.00"), t.plusDays(1)),
                        org.assertj.core.groups.Tuple.tuple(new BigDecimal("45000.00"), APR1));
        // B posts: A's 75,000 paid up front carries as a credit that covers B's 60,000.
        posting.post(ContractStep.generated(b.getId()));
        assertThat(lease(b.getId()).getStatus()).isEqualTo(LeaseStatus.ACTIVE);
        assertTrialBalanceBalances();
    }

    /**
     * Review P1-1 of PR #425 (ruling R1): a cut-over lease transferred out carried its
     * at-posting parking into B's term (B may not charge it again), so A's settlement offers
     * no unearned-fee refund, and an UNEARNED_FEE_REFUND line is refused on save.
     */
    @Test
    void aTransferredOutCutOverLeaseOffersNoUnearnedFeeRefund() {
        UUID a = fixtures.draftLease(CONTRACT, START, END,
                List.of(line("RENT", "60000"), line("SECURITY_DEPOSIT", "3000"), line("PARKING_FEE", "3650")));
        jdbc.update("update leases set fee_timing = 'AT_POSTING' where id = ?", a);
        chequeGeneration.saveRows(a, List.of(
                row("660040", CONTRACT, CONTRACT, "3000"),
                row("660041", CONTRACT, JAN, "18650"),
                row("660042", CONTRACT, APR, "15000"),
                row("660043", CONTRACT, JUL, "15000"),
                row("660044", CONTRACT, OCT, "15000")));
        posting.post(ContractStep.generated(a));
        for (LocalDate d : List.of(CONTRACT, JAN, APR)) {
            Cheque c = chequeOn(a, d);
            chequeService.deposit(c.getId(), ChequeActionRequest.on(d));
            chequeService.clear(c.getId(), ChequeActionRequest.on(d));
        }
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-208"));
        UUID b = transfers.draft(a, request(T, target.getId(), null), posting).getId();
        posting.post(ContractStep.generated(b));
        // TERMINATED by the transfer; CLOSED at once when nothing is left to collect on A.
        assertThat(lease(a).getStatus()).isIn(LeaseStatus.TERMINATED, LeaseStatus.CLOSED);

        assertThat(settlements.statement(a).unearnedFeeRefunds()).as("the fee went on into B's term").isEmpty();
        UUID parkingIncome = tx.execute(s -> resolver.resolve(com.datagami.rentaxis.domain.entity.enums.AccountRole.PARKING_INCOME,
                fixtures.property().getId())).getId();
        var item = new com.datagami.rentaxis.api.dto.SaveSettlementDTO.DeductionItemDTO();
        item.setType(com.datagami.rentaxis.domain.entity.enums.LineItemType.ADDITION);
        item.setAdditionCategory("UNEARNED_FEE_REFUND");
        item.setAccountId(parkingIncome);
        item.setAmount(new BigDecimal("100.00"));
        var draft = new com.datagami.rentaxis.api.dto.SaveSettlementDTO();
        draft.setDeductions(List.of(item));
        assertThatThrownBy(() -> settlements.saveDraft(a, draft, null))
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode()).isEqualTo("settlement.unearnedFeeNotOffered"));
    }

    /**
     * PR #359 R2: a parking deposit carried across properties twice stays a parking
     * deposit, and the third lease's ledger still sees it.
     */
    @Test
    void aParkingDepositStaysAParkingDepositOverTwoCrossPropertyTransfers() {
        UUID a = fixtures.draftLease(CONTRACT, START, END, List.of(line("RENT", "60000"), line("PARKING_DEPOSIT", "500")));
        chequeGeneration.saveRows(a, List.of(
                row("640040", CONTRACT, CONTRACT, "500"),
                row("640041", CONTRACT, JAN, "15000"),
                row("640042", CONTRACT, APR, "15000"),
                row("640043", CONTRACT, JUL, "15000"),
                row("640044", CONTRACT, OCT, "15000")));
        posting.post(ContractStep.generated(a));
        for (LocalDate d : List.of(CONTRACT, JAN, APR)) {
            Cheque c = chequeOn(a, d);
            chequeService.deposit(c.getId(), ChequeActionRequest.on(d));
            chequeService.clear(c.getId(), ChequeActionRequest.on(d));
        }
        Property p2 = tx.execute(s -> fixtures.createProperty("P2"));
        UUID b = draftB(a, tx.execute(s -> fixtures.createUnit(p2, "P2-1")), "41589.04");
        posting.post(ContractStep.generated(b));
        Property p3 = tx.execute(s -> fixtures.createProperty("P3"));
        LocalDate t2 = LocalDate.of(2026, 6, 30);
        LeaseDTO c = transfers.draft(b, new TransferLeaseRequest(t2, tx.execute(s -> fixtures.createUnit(p3, "P3-1")).getId(),
                null, null, List.of(line("RENT", "60000")), null), posting);
        UUID cId = c.getId();
        var est = tx.execute(s -> transfers.estimateForDryRun(leaseRepo.findById(cId).orElseThrow()));
        BigDecimal ownRows = new BigDecimal("60000").add(est.carriedBalance()).subtract(est.carriedTotal());
        chequeGeneration.saveRows(cId, List.of(row("640050", t2.plusDays(1), t2.plusDays(1), ownRows.toPlainString())));
        posting.post(ContractStep.generated(cId));
        assertThat(balanceOf(AccountRole.PARKING_DEPOSIT, cId, p3)).isEqualByComparingTo("-500");
        assertThat(balanceOf(AccountRole.SECURITY_DEPOSIT, cId, p3)).isZero();
        BigDecimal held = tx.execute(s -> depositLedger.depositHeld(leaseRepo.findById(cId).orElseThrow()));
        assertThat(held).isEqualByComparingTo("500");
        assertTrialBalanceBalances();
    }

    @Test
    void refusals() {
        UUID a = leaseA(true);
        Unit target = tx.execute(s -> fixtures.createUnit(fixtures.property(), "A-204"));
        assertThatThrownBy(() -> transfers.draft(a, request(END, target.getId(), null), posting))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.transferOnLastDay");
        assertThatThrownBy(() -> transfers.draft(a, request(T, fixtures.unit().getId(), null), posting))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.transferSameUnit");
        UUID b = draftB(a, target, "41589.04");
        assertThatThrownBy(() -> transfers.draft(a, request(T, target.getId(), null), posting))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.transferExists");
        assertThatThrownBy(() -> renewal.renew(a, new com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest(
                null, LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31), null, true)))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.renewHasTransfer");
        // B moved off the day after the move date is refused at post.
        jdbc.update("update leases set start_date = ? where id = ?", LocalDate.of(2026, 5, 20), b);
        assertThatThrownBy(() -> posting.post(ContractStep.generated(b))).hasMessageContaining("must start the day after the move date");
        // Only paper still in the drawer can be carried (a banked row is simulated here).
        tx.executeWithoutResult(st -> leaseService.deleteDraftLease(b));
        jdbc.update("update cheques set status = 'DEPOSITED' where id = ?", chequeOn(a, JUL).getId());
        assertThatThrownBy(() -> transfers.draft(a, new TransferLeaseRequest(T, target.getId(), null, null,
                List.of(line("RENT", "41589.04")), List.of(new TransferLeaseRequest.ChequeDisposition(
                        chequeOn(a, JUL).getId(), "CARRY"))), posting))
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("lease.transferCarryNotRegistered");
    }

    // ------------------------------------------------------------------

    private UUID leaseA(boolean aprilCleared) {
        UUID leaseId = fixtures.draftLease(CONTRACT, START, END, List.of(line("RENT", "60000"), line("SECURITY_DEPOSIT", "3000")));
        chequeGeneration.saveRows(leaseId, List.of(
                row("610040", CONTRACT, CONTRACT, "3000"),
                row("610041", CONTRACT, JAN, "15000"),
                row("610042", CONTRACT, APR, "15000"),
                row("610043", CONTRACT, JUL, "15000"),
                row("610044", CONTRACT, OCT, "15000")));
        posting.post(ContractStep.generated(leaseId));
        for (LocalDate d : aprilCleared ? List.of(CONTRACT, JAN, APR) : List.of(CONTRACT, JAN)) {
            Cheque c = chequeOn(leaseId, d);
            chequeService.deposit(c.getId(), ChequeActionRequest.on(d));
            chequeService.clear(c.getId(), ChequeActionRequest.on(d));
        }
        return leaseId;
    }

    /** A year paid up front: one cheque on 1 Jan for the whole year, cleared. */
    private UUID prepaidLeaseA(LeaseLineInput rent, String cheque) {
        UUID leaseId = fixtures.draftLease(CONTRACT, START, END, List.of(rent));
        chequeGeneration.saveRows(leaseId, List.of(row("610050", CONTRACT, JAN, cheque)));
        posting.post(ContractStep.generated(leaseId));
        Cheque c = chequeOn(leaseId, JAN);
        chequeService.deposit(c.getId(), ChequeActionRequest.on(JAN));
        chequeService.clear(c.getId(), ChequeActionRequest.on(JAN));
        return leaseId;
    }

    private UUID draftB(UUID a, Unit target, String rent) {
        LeaseDTO b = transfers.draft(a, request(T, target.getId(), List.of(line("RENT", rent))), posting);
        chequeGeneration.saveRows(b.getId(), List.of(row("620001", B_START, B_START, "3780.82")));
        return b.getId();
    }

    /** A PROPERTY_MANAGER in the security context, assigned to {@code propertyId} only. */
    private void asPropertyManagerFor(UUID propertyId) {
        var pm = new com.datagami.rentaxis.domain.entity.User();
        pm.setEmail("pm-" + UUID.randomUUID() + "@t.io");
        pm.setName("PM");
        pm.setRole(com.datagami.rentaxis.domain.entity.enums.UserRole.PROPERTY_MANAGER);
        pm.setStatus(com.datagami.rentaxis.domain.entity.enums.UserStatus.ACTIVE);
        pm.setPasswordHash("x");
        pm.setTenantId(fixtures.tenantId());
        UUID userId = userRepo.save(pm).getId();
        var assignment = new com.datagami.rentaxis.domain.entity.UserPropertyAssignment();
        assignment.setUserId(userId);
        assignment.setPropertyId(propertyId);
        assignmentRepo.save(assignment);
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(userId.toString(), null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_PROPERTY_MANAGER"))));
    }

    @Autowired com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository assignmentRepo;

    private static TransferLeaseRequest request(LocalDate t, UUID unit, List<LeaseLineInput> lines) {
        return new TransferLeaseRequest(t, unit, null, null, lines, null);
    }

    private static ChequeRowInput row(String number, LocalDate postingDate, LocalDate chequeDate, String amount) {
        return new ChequeRowInput(null, null, postingDate, number, chequeDate, "Emirates NBD",
                null, null, new BigDecimal(amount), null, null);
    }

    private Lease lease(UUID id) {
        return tx.execute(s -> leaseRepo.findById(id).orElseThrow());
    }

    private Unit unit(UUID id) {
        return tx.execute(s -> unitRepo.findById(id).orElseThrow());
    }

    private List<Cheque> register(UUID leaseId) {
        return tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(leaseId));
    }

    private Cheque chequeOn(UUID leaseId, LocalDate chequeDate) {
        return register(leaseId).stream().filter(c -> chequeDate.equals(c.getChequeDate())).findFirst().orElseThrow();
    }

    private JournalEntry journal(UUID id) {
        return tx.execute(s -> journals.findById(id).orElseThrow());
    }

    private List<JournalLine> linesOf(UUID entryId) {
        return tx.execute(s -> journalLines.findByEntry_IdOrderByLineNoAsc(entryId));
    }

    private UUID leaf(AccountRole role, Property property) {
        return tx.execute(s -> resolver.resolve(role, property.getId())).getId();
    }

    private BigDecimal debitOn(JournalEntry entry, AccountRole role, Property property) {
        UUID id = leaf(role, property);
        return linesOf(entry.getId()).stream().filter(l -> id.equals(l.getAccountId()))
                .map(JournalLine::getDebit).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal balanceOf(AccountRole role, UUID leaseId, Property property) {
        UUID id = leaf(role, property);
        return tx.execute(s -> ledger.accountLedger(id,
                new LedgerQueryService.LedgerFilter(null, null, null, null, leaseId, null)).closingBalance());
    }

    private long journalCount(JournalDocType docType) {
        return jdbc.queryForObject("select count(*) from journal_entries where tenant_id = ? and doc_type = ?",
                Long.class, fixtures.tenantId(), docType.name());
    }

    private void assertTrialBalanceBalances() {
        List<TrialBalanceRowDTO> rows = tx.execute(s -> ledger.trialBalance(LocalDate.of(2030, 1, 1), null));
        BigDecimal debit = rows.stream().map(TrialBalanceRowDTO::debit).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credit = rows.stream().map(TrialBalanceRowDTO::credit).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(debit).as("trial balance").isEqualByComparingTo(credit);
        // F15-11: every property's own trial balance (lines carrying the property) nets to zero,
        // and the inter-property clearing leaves net to zero company-wide.
        List<UUID> props = jdbc.queryForList("select id from properties where tenant_id = ?", UUID.class, fixtures.tenantId());
        for (UUID p : props) {
            List<TrialBalanceRowDTO> pr = tx.execute(s -> ledger.trialBalance(LocalDate.of(2030, 1, 1), p));
            BigDecimal d = pr.stream().map(TrialBalanceRowDTO::debit).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal c = pr.stream().map(TrialBalanceRowDTO::credit).reduce(BigDecimal.ZERO, BigDecimal::add);
            assertThat(d).as("trial balance of property " + p).isEqualByComparingTo(c);
        }
        assertThat(jdbc.queryForObject("""
                select coalesce(sum(l.debit - l.credit), 0) from journal_lines l join accounts a on a.id = l.account_id
                where l.tenant_id = ? and (a.code like 'A-02-06%' or a.report_line = 'INTERPROPERTY_CLEARING')""", BigDecimal.class, fixtures.tenantId()))
                .as("inter-property clearing nets to zero").isZero();
    }
}
