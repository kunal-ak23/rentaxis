package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.testsupport.ContractStep;

import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.lease.LeaseLineDTO;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminationPreviewDTO;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService.LedgerFilter;
import com.datagami.rentaxis.api.dto.recognition.RecognitionEntryDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.JournalLine;
import com.datagami.rentaxis.domain.entity.RentSegment;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.FeeTiming;
import com.datagami.rentaxis.domain.entity.enums.RecognitionStatus;
import com.datagami.rentaxis.domain.repository.AccountRepository;
import com.datagami.rentaxis.domain.repository.JournalLineRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.RentSegmentRepository;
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
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * F14-18 (round-15 ruling): a charge type decides how a fee is earned.
 *
 * <p>The fixture is a 365-day term, 24/09/2026 → 23/09/2027, with 51,000 of rent,
 * a 3,650 annual parking fee (10.00 a day, so every month is days × 10 exactly),
 * a 1,000 admin fee and 650 of DEWA recovered at cost.</p>
 */
@SpringBootTest
class ChargeRecognitionIT extends AbstractPostgresIT {

    @Autowired LeasePostingService posting;
    @Autowired LeaseTerminationService termination;
    @Autowired com.datagami.rentaxis.core.service.SettlementService settlements;
    @Autowired LeaseRenewalService renewal;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired RecognitionService recognition;
    @Autowired LeaseService leaseService;
    @Autowired LedgerQueryService ledger;
    @Autowired AccountResolver resolver;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LeaseRepository leaseRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired AccountRepository accounts;
    @Autowired RentSegmentRepository segments;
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
    private static final LocalDate T = LocalDate.of(2027, 2, 15);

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

    private static final List<com.datagami.rentaxis.api.dto.lease.LeaseLineInput> LINES = List.of(
            line("RENT", "51000"), line("PARKING_FEE", "3650"), line("ADMIN_FEE", "1000"), line("UTILITIES", "650"));

    private UUID posted() {
        return fixtures.postedLease(CONTRACT_DATE, START, END, LINES, 4, null).lease().getId();
    }

    /** A lease posted before round 15: fees are income at posting. */
    private UUID postedTheOldWay() {
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, END, LINES);
        jdbc.update("update leases set fee_timing = 'AT_POSTING' where id = ?", leaseId);
        fixtures.generateGrid(leaseId, 4, START);
        posting.post(ContractStep.generated(leaseId));
        return leaseId;
    }

    @Test
    void aPeriodicFeeIsDeferredAtPostingAndEarnedMonthByMonth() {
        UUID leaseId = posted();
        FeeTiming timing = tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow().getFeeTiming());
        assertThat(timing).isEqualTo(FeeTiming.OVER_TERM);

        // The TCO: parking and the DEWA recovery are parked in Unearned charges; the
        // admin fee is income now. DEWA is released to the Utilities expense leaf as it
        // is recovered (PR #358 R1) — never to income.
        UUID tcoId = tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow().getPostingJournalId());
        List<JournalLine> tco = tx.execute(s -> journalLines.findByEntry_IdOrderByLineNoAsc(tcoId));
        // Follow-up ruling R5: parking in Unearned charges (B-01-08), the utility recovery in
        // its own held leaf, B-01-09 "Utilities recoverable (held)".
        assertThat(credit(tco, leaf(AccountRole.UNEARNED_CHARGES).getId())).isEqualByComparingTo("3650");
        Account held = leaf(AccountRole.UTILITIES_RECOVERABLE);
        assertThat(held.getCode()).isEqualTo("B-01-09");
        assertThat(held.getNameEn()).isEqualTo("Utilities recoverable (held)");
        assertThat(credit(tco, held.getId())).isEqualByComparingTo("650");
        assertThat(credit(tco, leaf(AccountRole.PARKING_INCOME).getId())).isEqualByComparingTo("0");
        assertThat(credit(tco, leaf(AccountRole.ADMIN_FEE).getId())).isEqualByComparingTo("1000");
        Account utilities = utilitiesLeaf();
        assertThat(utilities.getAccountType()).isEqualTo(com.datagami.rentaxis.domain.entity.enums.AccountType.EXPENSE);
        assertThat(credit(tco, utilities.getId())).isEqualByComparingTo("0");

        // Three segments: rent, parking and the utility recovery, each fee with its own two leaves.
        List<RentSegment> segs = tx.execute(s -> segments.findByLease_IdOrderByFromDateAsc(leaseId));
        assertThat(segs).hasSize(3);
        RentSegment dewa = segs.stream().filter(sg -> utilities.getId().equals(sg.getIncomeAccountId())).findFirst().orElseThrow();
        assertThat(dewa.getAmount()).isEqualByComparingTo("650");
        assertThat(dewa.getDeferralAccountId()).isEqualTo(held.getId());
        RentSegment parking = segs.stream().filter(sg -> leaf(AccountRole.PARKING_INCOME).getId().equals(sg.getIncomeAccountId()))
                .findFirst().orElseThrow();
        assertThat(parking.getAmount()).isEqualByComparingTo("3650");
        assertThat(parking.getFromDate()).isEqualTo(START);
        assertThat(parking.getToDate()).isEqualTo(END);
        assertThat(parking.getDeferralAccountId()).isEqualTo(leaf(AccountRole.UNEARNED_CHARGES).getId());
        assertThat(parking.getIncomeAccountId()).isEqualTo(leaf(AccountRole.PARKING_INCOME).getId());

        // The schedule labels the parking rows; per-day: 10.00 × days.
        List<RecognitionEntryDTO> parkingRows = recognition.scheduleFor(leaseId).stream()
                .filter(r -> "PARKING_FEE".equals(r.chargeCode())).toList();
        assertThat(parkingRows).hasSize(13);
        assertThat(parkingRows.get(0).amount()).isEqualByComparingTo("70.00");   // 24–30 Sep
        assertThat(parkingRows.get(1).amount()).isEqualByComparingTo("310.00");  // Oct
        assertThat(parkingRows.stream().map(RecognitionEntryDTO::amount).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo("3650");

        // The month-end run releases Sep + Oct to parking income.
        recognition.runTo(LocalDate.of(2026, 10, 31), false);
        assertThat(balanceOf(leaf(AccountRole.PARKING_INCOME).getId(), leaseId)).isEqualByComparingTo("-380");
        BigDecimal dewaRecovered = posted(leaseId, "UTILITIES");
        assertThat(dewaRecovered).isPositive().isLessThan(new BigDecimal("80"));
        assertThat(balanceOf(utilities.getId(), leaseId)).isEqualByComparingTo(dewaRecovered.negate());
        assertThat(balanceOf(leaf(AccountRole.UNEARNED_CHARGES).getId(), leaseId)).isEqualByComparingTo("-3270");
        assertThat(balanceOf(held.getId(), leaseId)).isEqualByComparingTo(new BigDecimal("-650").add(dewaRecovered));
    }

    /** F14-37's deferred piece: an early exit hands the unearned part of the fee back. */
    @Test
    void anEarlyTerminationReversesTheUnearnedPartOfThePeriodicFee() {
        UUID leaseId = posted();
        recognition.runTo(LocalDate.of(2027, 1, 31), false);

        TerminationPreviewDTO preview = termination.preview(leaseId, T);
        // Rent unearned 30,739.73 (LeaseTerminationServiceIT's figure) plus parking
        // (earned 24/09 → 15/02 = 145 days = 1,450, unearned 2,200) plus the DEWA
        // recovery not yet due: 650 − 650 × 145 ÷ 365 = 391.78.
        assertThat(preview.unearnedRent()).isEqualByComparingTo("33331.51");

        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Early exit"), null);
        recognition.runTo(LocalDate.of(2027, 2, 28), false);

        assertThat(balanceOf(leaf(AccountRole.PARKING_INCOME).getId(), leaseId)).isEqualByComparingTo("-1450");
        assertThat(balanceOf(leaf(AccountRole.UNEARNED_CHARGES).getId(), leaseId)).isEqualByComparingTo("0");
        assertThat(balanceOf(leaf(AccountRole.UTILITIES_RECOVERABLE).getId(), leaseId)).isEqualByComparingTo("0");
        assertThat(posted(leaseId, "UTILITIES")).isEqualByComparingTo("258.22");
        // The one-off admin fee stays earned.
        assertThat(balanceOf(leaf(AccountRole.ADMIN_FEE).getId(), leaseId)).isEqualByComparingTo("-1000");
        assertThat(recognition.scheduleFor(leaseId).stream()
                .filter(r -> "PARKING_FEE".equals(r.chargeCode()) && r.status() == RecognitionStatus.POSTED)
                .map(RecognitionEntryDTO::amount).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo("1450");
    }

    /**
     * Follow-up ruling R1 (F14-37): a cut-over (at-posting) lease took the whole 3,650 of
     * parking to income at posting. Terminated on 15/02/2027 (145 of 365 days earned), the
     * statement offers the unearned 220 days, 2,200, per day like rent; the admin fee (one-off)
     * and the utility recovery are not offered. Off by default: the refund is unchanged until
     * the user adds the line. Added, it raises the refund by 2,200 and the STL debits parking
     * income; more than the unearned part, or another account, is refused.
     */
    @Test
    void aCutOverLeasesUnearnedPeriodicFeeIsAnOptionalSettlementRefund() {
        UUID leaseId = postedTheOldWay();
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Early exit"), null);
        UUID parkingIncome = leaf(AccountRole.PARKING_INCOME).getId();

        var statement = settlements.statement(leaseId);
        assertThat(statement.unearnedFeeRefunds()).singleElement().satisfies(o -> {
            assertThat(o.chargeTypeCode()).isEqualTo("PARKING_FEE");
            assertThat(o.accountId()).isEqualTo(parkingIncome);
            assertThat(o.days()).isEqualTo(365);
            assertThat(o.unearnedDays()).isEqualTo(220);
            assertThat(o.amount()).isEqualByComparingTo("2200.00");
        });
        assertThat(statement.additions()).as("off by default").isEmpty();
        BigDecimal refundWithout = statement.netRefund();

        assertThatThrownBy(() -> settlements.saveDraft(leaseId, draft(refund(parkingIncome, "2200.01")), null))
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode()).isEqualTo("settlement.unearnedFeeTooMuch"));
        UUID adminFee = leaf(AccountRole.ADMIN_FEE).getId();
        assertThatThrownBy(() -> settlements.saveDraft(leaseId, draft(refund(adminFee, "100")), null))
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode()).isEqualTo("settlement.unearnedFeeNotOffered"));

        settlements.saveDraft(leaseId, draft(refund(parkingIncome, "2200.00")), null);
        var withRefund = settlements.statement(leaseId);
        assertThat(withRefund.netRefund().subtract(refundWithout)).isEqualByComparingTo("2200.00");

        // The move-out has happened by the day the settlement is finalised.
        var later = com.datagami.rentaxis.core.service.ledger.ManualPostingDates.BUSINESS_ZONE;
        settlements.setManualPostingDates(new com.datagami.rentaxis.core.service.ledger.ManualPostingDates(
                java.time.Clock.fixed(LocalDate.of(2027, 3, 1).atTime(10, 0).atZone(later).toInstant(), later)));
        try {
            settlements.finalizeSettlement(leaseId,
                    new com.datagami.rentaxis.api.dto.settlement.FinalizeSettlementRequest(T, null, true), null);
        } finally {
            settlements.setManualPostingDates(com.datagami.rentaxis.core.service.ledger.ManualPostingDates.system());
        }
        UUID stl = jdbc.queryForObject("select journal_id from lease_settlements where lease_id = ?", UUID.class, leaseId);
        assertThat(jdbc.queryForObject("select coalesce(sum(debit), 0) from journal_lines where journal_entry_id = ?"
                + " and account_id = ?", BigDecimal.class, stl, parkingIncome)).isEqualByComparingTo("2200.00");
        assertThat(balanceOf(parkingIncome, leaseId)).as("parking income is what was earned").isEqualByComparingTo("-1450.00");
    }

    /**
     * Review P2-1 of PR #425 (coordinator ruling): until the tax adviser rules on the credit
     * note, a fee line that carries VAT is not offered, and its refund is refused; the
     * VAT-free line beside it still is.
     */
    @Test
    void aFeeLineWithVatIsNotOfferedForAnUnearnedRefund() {
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, END, List.of(line("RENT", "51000"),
                LeaseTestFixtures.vatLine("PARKING_FEE", "3650"), line("COOLING", "730")));
        jdbc.update("update leases set fee_timing = 'AT_POSTING' where id = ?", leaseId);
        fixtures.generateGrid(leaseId, 4, START);
        posting.post(ContractStep.generated(leaseId));
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Early exit"), null);

        var offers = settlements.statement(leaseId).unearnedFeeRefunds();
        assertThat(offers).extracting(o -> o.chargeTypeCode()).containsExactly("COOLING");
        assertThat(offers.get(0).amount()).isEqualByComparingTo("440.00");   // 730 × 220 ÷ 365
        assertThatThrownBy(() -> settlements.saveDraft(leaseId, draft(refund(leaf(AccountRole.PARKING_INCOME).getId(), "100")), null))
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode()).isEqualTo("settlement.unearnedFeeNotOffered"));
        settlements.saveDraft(leaseId, draft(refund(leaf(AccountRole.COOLING_CHARGES).getId(), "440.00")), null);
    }

    /**
     * Sim r22 S22-02: an extension moves the lease's end date but dates its own lines, so a
     * cut-over fee charged for the original year (24/09/2026 – 23/09/2027) is still measured
     * over that year: 220 of 365 days unearned at 15/02/2027, 2,200, not 3,650 spread over
     * the extended 464 days. More than that is refused.
     */
    @Test
    void anExtensionDoesNotStretchTheWindowOfAnUnearnedFeeRefund() {
        UUID leaseId = postedTheOldWay();
        renewal.extend(leaseId, new com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest(LocalDate.of(2027, 12, 31),
                null, List.of(new com.datagami.rentaxis.api.dto.lease.LeaseLineInput(null, "RENT", new BigDecimal("13900"),
                        BigDecimal.ZERO, null, null, null, null, null)),
                List.of(LeaseTestFixtures.chequeRow("13900", LocalDate.of(2027, 10, 2)))));
        LocalDate extendedTo = tx.execute(x -> leaseRepo.findById(leaseId).orElseThrow().getEndDate());
        assertThat(extendedTo).isEqualTo(LocalDate.of(2027, 12, 31));
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Early exit"), null);

        assertThat(settlements.statement(leaseId).unearnedFeeRefunds()).singleElement().satisfies(o -> {
            assertThat(o.chargeTypeCode()).isEqualTo("PARKING_FEE");
            assertThat(o.to()).isEqualTo(END);
            assertThat(o.days()).isEqualTo(365);
            assertThat(o.unearnedDays()).isEqualTo(220);
            assertThat(o.amount()).isEqualByComparingTo("2200.00");
        });
        assertThatThrownBy(() -> settlements.saveDraft(leaseId, draft(refund(leaf(AccountRole.PARKING_INCOME).getId(), "2200.01")), null))
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode()).isEqualTo("settlement.unearnedFeeTooMuch"));
    }

    private LocalDate maxSegmentTo(UUID leaseId, String narration) {
        return jdbc.queryForObject("select max(s.to_date) from rent_segments s join lease_lines l on l.id = s.lease_line_id"
                + " where s.lease_id = ? and l.narration = ?", LocalDate.class, leaseId, narration);
    }

    private static com.datagami.rentaxis.api.dto.lease.LeaseLineInput narrated(String code, String gross, String narration,
                                                                               LocalDate from, LocalDate to) {
        return new com.datagami.rentaxis.api.dto.lease.LeaseLineInput(null, code, new BigDecimal(gross), BigDecimal.ZERO,
                narration, null, null, from, to);
    }

    /**
     * Sim r23 S23-01 (stepped.py case A): a contract whose own RENT lines are dated in steps
     * (year 1, year 2) is not an extended lease. Its undated parking fee is recognised over the
     * whole two-year term, and the lease has no original end date.
     */
    @Test
    void steppedRentDoesNotShortenAnUndatedFeesWindow() {
        LocalDate end2 = LocalDate.of(2028, 9, 23), mid = LocalDate.of(2027, 9, 24);
        UUID leaseId = fixtures.postedLease(CONTRACT_DATE, START, end2, List.of(
                narrated("RENT", "51000", "Year 1", START, mid.minusDays(1)),
                narrated("RENT", "53000", "Year 2", mid, end2),
                narrated("PARKING_FEE", "6000", "Parking (whole term)", null, null)), 4, null).lease().getId();
        assertThat(maxSegmentTo(leaseId, "Parking (whole term)")).isEqualTo(end2);
        LocalDate original = tx.execute(x -> leaseRepo.findById(leaseId).orElseThrow().getOriginalEndDate());
        assertThat(original).isNull();
    }

    /**
     * Sim r23 S23-01 (stepped.py case B): a fee line the contract itself dates from month 3 does
     * not end the term of the contract's other, undated fee.
     */
    @Test
    void aDatedFeeLineDoesNotShortenAnotherFeesWindow() {
        UUID leaseId = fixtures.postedLease(CONTRACT_DATE, START, END, List.of(
                line("RENT", "51000"),
                narrated("PARKING_FEE", "2500", "Second bay from December", LocalDate.of(2026, 12, 1), END),
                narrated("PARKING_FEE", "3650", "First bay (whole term)", null, null)), 4, null).lease().getId();
        assertThat(maxSegmentTo(leaseId, "First bay (whole term)")).isEqualTo(END);
        assertThat(maxSegmentTo(leaseId, "Second bay from December")).isEqualTo(END);
    }

    /**
     * Sim r23 S23-01: the original term is the extension's own record. Extended twice, the lease
     * remembers the end before the FIRST extension, and the R1 offer still measures the cut-over
     * fee over that year; a stepped contract that is then extended keeps its own full term.
     */
    @Test
    void aTwiceExtendedLeaseRemembersTheEndBeforeItsFirstExtension() {
        UUID leaseId = postedTheOldWay();
        for (LocalDate to : List.of(LocalDate.of(2027, 12, 31), LocalDate.of(2028, 3, 31))) {
            LocalDate end = tx.execute(x -> leaseRepo.findById(leaseId).orElseThrow().getEndDate());
            renewal.extend(leaseId, new com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest(to, null,
                    List.of(new com.datagami.rentaxis.api.dto.lease.LeaseLineInput(null, "RENT", new BigDecimal("12000"),
                            BigDecimal.ZERO, null, null, null, null, null)),
                    List.of(LeaseTestFixtures.chequeRow("12000", end.plusDays(9)))));
        }
        var lease = tx.execute(x -> leaseRepo.findById(leaseId).orElseThrow());
        assertThat(lease.getOriginalEndDate()).isEqualTo(END);
        assertThat(lease.getEndDate()).isEqualTo(LocalDate.of(2028, 3, 31));
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Early exit"), null);
        assertThat(settlements.statement(leaseId).unearnedFeeRefunds()).singleElement().satisfies(o -> {
            assertThat(o.to()).isEqualTo(END);
            assertThat(o.amount()).isEqualByComparingTo("2200.00");
        });
    }

    /**
     * Sim r23 S23-01: changeset 182's backfill reads the original end from the extension's own
     * lease_events record ("Lease extended from <end> to ..."), the earliest one, never from line
     * dates. Run here, as written in the changeset, on two extensions and a stepped contract.
     */
    @Test
    void changeset182BackfillsTheOriginalEndFromTheExtensionEvents() throws Exception {
        UUID extended = postedTheOldWay();
        for (LocalDate to : List.of(LocalDate.of(2027, 12, 31), LocalDate.of(2028, 3, 31))) {
            LocalDate end = tx.execute(x -> leaseRepo.findById(extended).orElseThrow().getEndDate());
            renewal.extend(extended, new com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest(to, null,
                    List.of(new com.datagami.rentaxis.api.dto.lease.LeaseLineInput(null, "RENT", new BigDecimal("12000"),
                            BigDecimal.ZERO, null, null, null, null, null)),
                    List.of(LeaseTestFixtures.chequeRow("12000", end.plusDays(9)))));
        }
        LocalDate end2 = LocalDate.of(2028, 9, 23);
        var other = tx.execute(x -> fixtures.createUnit(fixtures.property(), "ST-1"));
        UUID stepped = fixtures.postedLease(other, fixtures.createRenter("Stepped"), CONTRACT_DATE, START, end2, List.of(
                narrated("RENT", "51000", "Year 1", START, LocalDate.of(2027, 9, 23)),
                narrated("RENT", "53000", "Year 2", LocalDate.of(2027, 9, 24), end2)), 4, null).lease().getId();
        jdbc.update("update leases set original_end_date = null where id in (?, ?)", extended, stepped);
        // Review P3-R4-1: a v1-era event (no ", posted as") only moved end_date; it is not counted.
        jdbc.update("insert into lease_events (id, tenant_id, lease_id, previous_state, new_state, notes, created_at)"
                + " select gen_random_uuid(), tenant_id, ?, previous_state, new_state,"
                + " 'Lease extended from 2027-03-31 to 2028-09-23', now() - interval '200 days'"
                + " from lease_events where lease_id = ? limit 1", stepped, extended);

        String yaml = new String(getClass().getResourceAsStream(
                "/db/changelog/changesets/182-lease-original-end-date.yaml").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?s)sql: \\|\\n(\\s+UPDATE leases le.*?)\\n      rollback:").matcher(yaml);
        assertThat(m.find()).isTrue();
        jdbc.update(m.group(1));

        assertThat(jdbc.queryForObject("select original_end_date from leases where id = ?", LocalDate.class, extended))
                .as("the end before the first extension").isEqualTo(END);
        assertThat(jdbc.queryForObject("select original_end_date from leases where id = ?", LocalDate.class, stepped))
                .as("never extended by v2 (a v1 event only): no original end, whatever its lines' dates").isNull();
    }

    private static com.datagami.rentaxis.api.dto.SaveSettlementDTO.DeductionItemDTO refund(UUID account, String amount) {
        var i = new com.datagami.rentaxis.api.dto.SaveSettlementDTO.DeductionItemDTO();
        i.setType(com.datagami.rentaxis.domain.entity.enums.LineItemType.ADDITION);
        i.setAdditionCategory("UNEARNED_FEE_REFUND");
        i.setDescription("Unearned parking refunded");
        i.setAccountId(account);
        i.setAmount(new BigDecimal(amount));
        return i;
    }

    private static com.datagami.rentaxis.api.dto.SaveSettlementDTO draft(
            com.datagami.rentaxis.api.dto.SaveSettlementDTO.DeductionItemDTO item) {
        var d = new com.datagami.rentaxis.api.dto.SaveSettlementDTO();
        d.setDeductions(List.of(item));
        return d;
    }

    /** Follow-up ruling R3: changeset 178's CHECKs refuse a value no enum writes, in all three columns. */
    @Test
    void theRecognitionColumnsRefuseAnUnknownValue() {
        UUID leaseId = posted();
        UUID lineId = jdbc.queryForObject("select id from lease_lines where lease_id = ? order by seq_no limit 1",
                UUID.class, leaseId);
        UUID typeId = jdbc.queryForObject("select charge_type_id from lease_lines where id = ?", UUID.class, lineId);
        String was = jdbc.queryForObject("select posted_recognition from lease_lines where id = ?", String.class, lineId);
        assertThatThrownBy(() -> jdbc.update("update charge_types set recognition = 'MONTHLY' where id = ?", typeId))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("ck_charge_types_recognition");
        assertThatThrownBy(() -> jdbc.update("update lease_lines set posted_recognition = 'MONTHLY' where id = ?", lineId))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("ck_lease_lines_posted_recognition");
        assertThatThrownBy(() -> jdbc.update("update leases set fee_timing = 'LATER' where id = ?", leaseId))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("ck_leases_fee_timing");
        // Every value the enums write is accepted.
        for (String v : List.of("RENT_LIKE", "ONE_OFF", "PASS_THROUGH", "NONE")) {
            jdbc.update("update lease_lines set posted_recognition = ? where id = ?", v, lineId);
        }
        jdbc.update("update lease_lines set posted_recognition = null where id = ?", lineId);
        jdbc.update("update lease_lines set posted_recognition = ? where id = ?", was, lineId);
    }

    /** Leases already on the books are not restated: every fee is income at posting, no fee schedule. */
    @Test
    void aLeasePostedUnderTheOldRuleKeepsFeesAsIncomeAtPosting() {
        UUID leaseId = postedTheOldWay();
        assertThat(balanceOf(leaf(AccountRole.PARKING_INCOME).getId(), leaseId)).isEqualByComparingTo("-3650");
        assertThat(balanceOf(leaf(AccountRole.UNEARNED_CHARGES).getId(), leaseId)).isEqualByComparingTo("0");
        List<RentSegment> segs = tx.execute(s -> segments.findByLease_IdOrderByFromDateAsc(leaseId));
        assertThat(segs).hasSize(1);
        assertThat(recognition.scheduleFor(leaseId)).allSatisfy(r -> assertThat(r.rent()).isTrue());
    }

    /** A pass-through can never be pointed at an income account. */
    @Test
    void aPassThroughLineRefusesAnIncomeAccount() {
        UUID income = leaf(AccountRole.OTHER_INCOME).getId();
        assertThatThrownBy(() -> fixtures.draftLease(CONTRACT_DATE, START, END, List.of(line("RENT", "51000"),
                LeaseTestFixtures.lineCreditedTo("UTILITIES", "650", income))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("recovered at cost, not income");
    }

    /** The draft line tells the operator which recognition applies. */
    @Test
    void theLinesCarryTheirRecognition() {
        UUID leaseId = fixtures.draftLease(CONTRACT_DATE, START, END, LINES);
        List<LeaseLineDTO> lines = tx.execute(s -> leaseService.getLines(leaseId));
        assertThat(lines).extracting(LeaseLineDTO::chargeTypeCode, LeaseLineDTO::recognition).containsExactly(
                org.assertj.core.groups.Tuple.tuple("RENT", "RENT_LIKE"),
                org.assertj.core.groups.Tuple.tuple("PARKING_FEE", "RENT_LIKE"),
                org.assertj.core.groups.Tuple.tuple("ADMIN_FEE", "ONE_OFF"),
                org.assertj.core.groups.Tuple.tuple("UTILITIES", "PASS_THROUGH"));
        LeaseDTO lease = tx.execute(s -> leaseService.getLeaseById(leaseId));
        assertThat(lease.getSkippedOneOffLines()).isNull();
    }

    /**
     * #99: a charge type a posted lease uses keeps its behaviour and recognition,
     * and each posted line is labelled with what posting did with it (F15-06).
     */
    @Test
    void aChargeTypeInUseKeepsItsRuleAndLinesKeepTheirSnapshot() {
        UUID draftOnly = fixtures.draftLease(CONTRACT_DATE, START, END, List.of(line("RENT", "51000"), line("COOLING", "1200")));
        UUID leaseId = posted();
        assertThat(jdbc.queryForObject("select count(*) from lease_lines where lease_id = ? and posted_recognition is not null",
                Long.class, draftOnly)).as("a draft's lines are not stamped").isZero();
        assertThat(lineDtos(leaseId)).extracting(LeaseLineDTO::chargeTypeCode,
                LeaseLineDTO::recognition, LeaseLineDTO::postedRecognition).containsExactly(
                org.assertj.core.groups.Tuple.tuple("RENT", "RENT_LIKE", "RENT_LIKE"),
                org.assertj.core.groups.Tuple.tuple("PARKING_FEE", "RENT_LIKE", "RENT_LIKE"),
                org.assertj.core.groups.Tuple.tuple("ADMIN_FEE", "ONE_OFF", "ONE_OFF"),
                org.assertj.core.groups.Tuple.tuple("UTILITIES", "PASS_THROUGH", "PASS_THROUGH"));

        var parking = tx.execute(s -> chargeTypeService.list(false)).stream()
                .filter(t -> t.code().equals("PARKING_FEE")).findFirst().orElseThrow();
        var toOneOff = new com.datagami.rentaxis.api.dto.lease.ChargeTypeDTO(parking.id(), "PARKING_FEE", parking.nameEn(),
                parking.nameAr(), parking.role(), parking.behaviour(), parking.vatApplicableDefault(), true,
                parking.displayOrder(), com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.ONE_OFF);
        assertThatThrownBy(() -> tx.execute(s -> chargeTypeService.update(parking.id(), toOneOff)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("PARKING_FEE is on 1 lease(s) already past draft")
                .extracting(e -> ((BusinessRuleViolationException) e).getCode()).isEqualTo("chargeType.ruleInUse");
        var admin = tx.execute(s -> chargeTypeService.list(false)).stream()
                .filter(t -> t.code().equals("ADMIN_FEE")).findFirst().orElseThrow();
        var toDeposit = new com.datagami.rentaxis.api.dto.lease.ChargeTypeDTO(admin.id(), "ADMIN_FEE", admin.nameEn(),
                admin.nameAr(), AccountRole.SECURITY_DEPOSIT, com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour.DEPOSIT,
                false, true, admin.displayOrder(), com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.RENT_LIKE);
        assertThatThrownBy(() -> tx.execute(s -> chargeTypeService.update(admin.id(), toDeposit)))
                .hasMessageContaining("ADMIN_FEE is on 1 lease(s)");
        // The credit role alone is part of the rule: posted lines are found again by it.
        var otherRole = new com.datagami.rentaxis.api.dto.lease.ChargeTypeDTO(parking.id(), "PARKING_FEE", parking.nameEn(),
                parking.nameAr(), AccountRole.OTHER_INCOME, parking.behaviour(), parking.vatApplicableDefault(), true,
                parking.displayOrder(), parking.recognition());
        assertThatThrownBy(() -> tx.execute(s -> chargeTypeService.update(parking.id(), otherRole)))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("its kind, account and how it is earned cannot change");
        // A rename is not a rule change; a type only a draft uses may change its rule.
        var renamed = new com.datagami.rentaxis.api.dto.lease.ChargeTypeDTO(parking.id(), "PARKING_FEE", "Covered parking",
                parking.nameAr(), parking.role(), parking.behaviour(), parking.vatApplicableDefault(), true,
                parking.displayOrder(), parking.recognition());
        assertThat(tx.execute(s -> chargeTypeService.update(parking.id(), renamed)).nameEn()).isEqualTo("Covered parking");
        var cooling = tx.execute(s -> chargeTypeService.list(false)).stream()
                .filter(t -> t.code().equals("COOLING")).findFirst().orElseThrow();
        var coolingPassThrough = new com.datagami.rentaxis.api.dto.lease.ChargeTypeDTO(cooling.id(), "COOLING",
                cooling.nameEn(), cooling.nameAr(), cooling.role(), cooling.behaviour(), false, true,
                cooling.displayOrder(), com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.PASS_THROUGH);
        assertThat(tx.execute(s -> chargeTypeService.update(cooling.id(), coolingPassThrough)).recognition())
                .isEqualTo(com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.PASS_THROUGH);
        // NONE is a posted line's word for "not income", never a type's rule.
        var toNone = new com.datagami.rentaxis.api.dto.lease.ChargeTypeDTO(cooling.id(), "COOLING", cooling.nameEn(),
                cooling.nameAr(), cooling.role(), cooling.behaviour(), false, true, cooling.displayOrder(),
                com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.NONE);
        assertThatThrownBy(() -> tx.execute(s -> chargeTypeService.update(cooling.id(), toNone)))
                .hasMessageContaining("NONE describes a posted deposit line");
    }

    /**
     * F15-06: a periodic fee on a lease posted under the old at-posting rule was
     * income at posting, and a deposit is never income — at posting and in the
     * changeset's backfill of lines posted before it.
     */
    @Test
    void theSnapshotSaysWhatThePostingDidOldRuleFeesAndDeposits() {
        UUID oldWay = postedTheOldWay();
        assertThat(lineDtos(oldWay)).extracting(LeaseLineDTO::chargeTypeCode,
                LeaseLineDTO::postedRecognition).contains(
                org.assertj.core.groups.Tuple.tuple("PARKING_FEE", "ONE_OFF"),
                org.assertj.core.groups.Tuple.tuple("UTILITIES", "PASS_THROUGH"));
        var unit = tx.execute(s -> fixtures.createUnit(fixtures.property(), "DEP-1"));
        UUID withDeposit = fixtures.postedLease(unit, fixtures.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "51000"), line("SECURITY_DEPOSIT", "5000"), line("PARKING_FEE", "3650")),
                4, null).lease().getId();
        assertThat(lineDtos(withDeposit)).extracting(LeaseLineDTO::chargeTypeCode,
                LeaseLineDTO::postedRecognition).containsExactly(
                org.assertj.core.groups.Tuple.tuple("RENT", "RENT_LIKE"),
                org.assertj.core.groups.Tuple.tuple("SECURITY_DEPOSIT", "NONE"),
                org.assertj.core.groups.Tuple.tuple("PARKING_FEE", "RENT_LIKE"));

        // The backfill: wipe the stamps, run changeset 132's own UPDATE, get the same answers.
        jdbc.update("update lease_lines set posted_recognition = null where lease_id in (?, ?)", oldWay, withDeposit);
        jdbc.execute(backfillSql());
        assertThat(jdbc.queryForList("select c.code || '=' || l.posted_recognition from lease_lines l"
                + " join charge_types c on c.id = l.charge_type_id where l.lease_id = ? order by l.seq_no", String.class,
                oldWay)).containsExactly("RENT=RENT_LIKE", "PARKING_FEE=ONE_OFF", "ADMIN_FEE=ONE_OFF", "UTILITIES=PASS_THROUGH");
        assertThat(jdbc.queryForList("select c.code || '=' || l.posted_recognition from lease_lines l"
                + " join charge_types c on c.id = l.charge_type_id where l.lease_id = ? order by l.seq_no", String.class,
                withDeposit)).containsExactly("RENT=RENT_LIKE", "SECURITY_DEPOSIT=NONE", "PARKING_FEE=RENT_LIKE");

        // The label comes from the snapshot, not the catalogue.
        jdbc.update("update lease_lines l set posted_recognition = 'ONE_OFF' from charge_types c "
                + "where c.id = l.charge_type_id and c.code = 'PARKING_FEE' and l.lease_id = ?", withDeposit);
        assertThat(lineDtos(withDeposit)).filteredOn(l -> "PARKING_FEE".equals(l.chargeTypeCode()))
                .extracting(LeaseLineDTO::recognition, LeaseLineDTO::postedRecognition)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("RENT_LIKE", "ONE_OFF"));
    }

    private List<LeaseLineDTO> lineDtos(UUID leaseId) {
        return tx.execute(s -> leaseService.getLines(leaseId));
    }

    @SuppressWarnings("unchecked")
    private static String backfillSql() {
        try (var in = ChargeRecognitionIT.class.getResourceAsStream(
                "/db/changelog/changesets/132-lease-line-posted-recognition.yaml")) {
            Map<String, Object> doc = new org.yaml.snakeyaml.Yaml().load(in);
            var changeSet = (Map<String, Object>) ((List<Map<String, Object>>) doc.get("databaseChangeLog")).get(0).get("changeSet");
            for (Map<String, Object> change : (List<Map<String, Object>>) changeSet.get("changes")) {
                if (change.containsKey("sql")) return (String) ((Map<String, Object>) change.get("sql")).get("sql");
            }
            throw new IllegalStateException("no sql change in 132");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    // ------------------------------------------------------------------

    private Account leaf(AccountRole role) {
        return tx.execute(s -> resolver.resolve(role, fixtures.property().getId()));
    }

    private BigDecimal posted(UUID leaseId, String code) {
        return recognition.scheduleFor(leaseId).stream()
                .filter(r -> code.equals(r.chargeCode()) && r.status() == RecognitionStatus.POSTED)
                .map(RecognitionEntryDTO::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private Account utilitiesLeaf() {
        return tx.execute(s -> accounts.findUtilitiesLeaves(fixtures.property().getId()).get(0));
    }

    private static BigDecimal credit(List<JournalLine> lines, UUID accountId) {
        return lines.stream().filter(l -> accountId.equals(l.getAccountId()))
                .map(JournalLine::getCredit).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal balanceOf(UUID accountId, UUID leaseId) {
        return tx.execute(s -> ledger.accountLedger(accountId,
                new LedgerFilter(null, null, null, null, leaseId, null)).closingBalance());
    }
}
