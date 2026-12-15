package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminationPreviewDTO;
import com.datagami.rentaxis.api.dto.recognition.RecognitionEntryDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.ledger.TenantFiscalSettingsService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.JournalLine;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.RecognitionStatus;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Client feedback, 14 Dec 2026: a termination dated before the last recognition run.
 *
 * <p>In December the landlord learns the tenant actually left on 15 Nov. November was
 * recognised for the whole month, so 16–30 Nov (15 days) is income that never was.</p>
 *
 * <p>Fixture: 1 Sep 2026 – 31 Aug 2027 (365 days), rent 73,000 — exactly 200 a day —
 * in four cheques of 18,250 (1 Sep, 1 Dec, 1 Mar, 1 Jun). The September cheque
 * clears; recognition runs to 30 Nov (6,000 + 6,200 + 6,000). Terminated on 15 Nov:
 * earned 76 days × 200 = 15,200; 16–30 Nov over-recognised = 3,000; unearned
 * 57,800; three cheques (54,750) handed back; the tenant's account 15,200 − 18,250 =
 * −3,050 (refundable).</p>
 *
 * <p>Golden-style: every journal line the termination writes is listed and compared
 * row for row.</p>
 */
@org.springframework.context.annotation.Import(com.datagami.rentaxis.testsupport.LaterBusinessDayConfig.class)
@SpringBootTest
class BackdatedTerminationIT extends AbstractPostgresIT {

    @Autowired LeaseTerminationService termination;
    @Autowired RecognitionService recognition;
    @Autowired TenantFiscalSettingsService fiscal;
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
    @Autowired JournalEntryRepository journals;
    @Autowired JournalLineRepository journalLines;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired TransactionTemplate tx;
    @Autowired com.datagami.rentaxis.core.service.vat.VatReturnService vatReturns;
    @Autowired com.datagami.rentaxis.core.service.vat.VatTaxPointService vatTaxPoints;

    private LeaseTestFixtures fixtures;

    private static final LocalDate START = LocalDate.of(2026, 9, 1);
    private static final LocalDate END = LocalDate.of(2027, 8, 31);
    private static final LocalDate NOV_END = LocalDate.of(2026, 11, 30);
    private static final LocalDate T = LocalDate.of(2026, 11, 15);
    private static final LocalDate FIRST_OPEN = LocalDate.of(2026, 12, 1);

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

    // ------------------------------------------------------------------
    // fixture
    // ------------------------------------------------------------------

    /** Posted, the September cheque cleared, recognised through 30 November. */
    private UUID recognisedThroughNovember() {
        UUID leaseId = fixtures.draftLease(LocalDate.of(2026, 8, 25), START, END, List.of(line("RENT", "73000")));
        chequeGeneration.saveRows(leaseId, List.of(
                row("400001", START),
                row("400002", LocalDate.of(2026, 12, 1)),
                row("400003", LocalDate.of(2027, 3, 1)),
                row("400004", LocalDate.of(2027, 6, 1))));
        posting.post(leaseId);
        Cheque first = register(leaseId).get(0);
        chequeService.deposit(first.getId(), ChequeActionRequest.on(START));
        chequeService.clear(first.getId(), ChequeActionRequest.on(START));
        recognition.runTo(NOV_END, false);
        return leaseId;
    }

    private static ChequeRowInput row(String number, LocalDate chequeDate) {
        return new ChequeRowInput(null, null, LocalDate.of(2026, 8, 25), number, chequeDate, "Emirates NBD",
                null, null, new BigDecimal("18250"), null, null)
                .withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT);
    }

    private static void asAccountant() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                UUID.randomUUID().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_ACCOUNTANT"))));
    }

    private List<Cheque> register(UUID leaseId) {
        return tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(leaseId));
    }

    private UUID leaf(AccountRole role) {
        return tx.execute(s -> resolver.resolve(role, fixtures.property().getId()).getId());
    }

    private BigDecimal balanceOf(AccountRole role, UUID leaseId, LocalDate asOf) {
        UUID account = leaf(role);
        return tx.execute(s -> ledger.accountLedger(account,
                new LedgerQueryService.LedgerFilter(null, asOf, null, null, leaseId, null)).closingBalance());
    }

    private Set<UUID> journalIds() {
        Set<UUID> ids = new HashSet<>();
        tx.execute(s -> {
            journals.findAll().stream().filter(j -> fixtures.tenantId().equals(j.getTenantId()))
                    .forEach(j -> ids.add(j.getId()));
            return null;
        });
        return ids;
    }

    /**
     * Every line of the journals written since {@code before}, one string each:
     * {@code "<doc> <date> <account> Dr|Cr <amount>"}, in posting order. A reversal keeps
     * its original's line order with the sides swapped.
     */
    private List<String> linesSince(Set<UUID> before) {
        Map<UUID, String> names = Map.of(
                leaf(AccountRole.ADVANCE_RENT), "ADVANCE_RENT",
                leaf(AccountRole.RENTAL_INCOME), "RENTAL_INCOME",
                leaf(AccountRole.RENT_RECEIVABLE), "RENT_RECEIVABLE",
                leaf(AccountRole.PDC_RECEIVABLE), "PDC_RECEIVABLE");
        return tx.execute(s -> {
            List<String> out = new ArrayList<>();
            journals.findAll().stream()
                    .filter(j -> fixtures.tenantId().equals(j.getTenantId()) && !before.contains(j.getId()))
                    .sorted(java.util.Comparator.comparing(JournalEntry::getPostedAt)
                            .thenComparing(JournalEntry::getEntryNumber))
                    .forEach(j -> {
                        for (JournalLine l : journalLines.findByEntry_IdOrderByLineNoAsc(j.getId())) {
                            String acct = names.getOrDefault(l.getAccountId(), l.getAccountId().toString());
                            boolean dr = l.getDebit() != null && l.getDebit().signum() > 0;
                            out.add(j.getDocType() + " " + j.getEntryDate() + " " + acct + (dr ? " Dr " : " Cr ")
                                    + (dr ? l.getDebit() : l.getCredit()).setScale(2).toPlainString());
                        }
                    });
            return out;
        });
    }

    private BigDecimal recognisedRent(UUID leaseId) {
        return recognition.scheduleFor(leaseId).stream()
                .filter(r -> r.status() == RecognitionStatus.POSTED && r.rent())
                .map(RecognitionEntryDTO::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    // ------------------------------------------------------------------
    // what happened before: refused outright in a closed month
    // ------------------------------------------------------------------

    /**
     * November closed: the admin is shown what will be reversed and when, confirms, and
     * every journal posts on 1 December — nothing is written into the locked month.
     */
    @Test
    void closedMonth_theReversalOfSixteenToThirtyNovemberPostsOnTheFirstOpenDay() {
        UUID leaseId = recognisedThroughNovember();
        fiscal.lockThrough(NOV_END);
        assertThat(recognisedRent(leaseId)).as("Sep 6,000 + Oct 6,200 + Nov 6,000").isEqualByComparingTo("18200.00");

        TerminationPreviewDTO preview = termination.preview(leaseId, T);
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.earnedRentThroughDate()).as("76 days × 200").isEqualByComparingTo("15200.00");
        assertThat(preview.unearnedRent()).isEqualByComparingTo("57800.00");
        assertThat(preview.receivableAfter()).as("15,200 earned − 18,250 collected").isEqualByComparingTo("-3050.00");
        TerminationPreviewDTO.Backdating b = preview.backdating();
        assertThat(b).isNotNull();
        assertThat(b.backdated()).isTrue();
        assertThat(b.lastRecognisedDay()).isEqualTo(NOV_END);
        assertThat(b.revenueReversed()).as("16–30 Nov, 15 days × 200").isEqualByComparingTo("3000.00");
        assertThat(b.reversedFrom()).isEqualTo(LocalDate.of(2026, 11, 16));
        assertThat(b.reversedTo()).isEqualTo(NOV_END);
        assertThat(b.periodClosed()).isTrue();
        assertThat(b.booksLockedThrough()).isEqualTo(NOV_END);
        assertThat(b.postingDate()).isEqualTo(FIRST_OPEN);
        assertThat(b.callerMayBackdate()).isTrue();

        BigDecimal novemberIncomeBefore = balanceOf(AccountRole.RENTAL_INCOME, leaseId, NOV_END);
        Set<UUID> before = journalIds();

        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, "Left on 15 Nov"), null);

        assertThat(linesSince(before)).containsExactly(
                // the three cheques dated after 15 Nov go back, on the first open day
                "PDR 2026-12-01 PDC_RECEIVABLE Cr 18250.00",
                "PDR 2026-12-01 RENT_RECEIVABLE Dr 18250.00",
                "PDR 2026-12-01 PDC_RECEIVABLE Cr 18250.00",
                "PDR 2026-12-01 RENT_RECEIVABLE Dr 18250.00",
                "PDR 2026-12-01 PDC_RECEIVABLE Cr 18250.00",
                "PDR 2026-12-01 RENT_RECEIVABLE Dr 18250.00",
                // November's whole-month CIL reversed, and 1–15 Nov re-posted, both on 1 Dec:
                // net Dr income 3,000 / Cr advance rent for 16–30 Nov
                "CIL 2026-12-01 ADVANCE_RENT Cr 6000.00",
                "CIL 2026-12-01 RENTAL_INCOME Dr 6000.00",
                "CIL 2026-12-01 ADVANCE_RENT Dr 3000.00",
                "CIL 2026-12-01 RENTAL_INCOME Cr 3000.00",
                // the unearned rent, 16 Nov – 31 Aug, handed back to the tenant
                "TCR 2026-12-01 ADVANCE_RENT Dr 57800.00",
                "TCR 2026-12-01 RENT_RECEIVABLE Cr 57800.00");

        assertThat(balanceOf(AccountRole.RENTAL_INCOME, leaseId, NOV_END)).as("the closed month is untouched")
                .isEqualByComparingTo(novemberIncomeBefore);
        assertThat(balanceOf(AccountRole.RENTAL_INCOME, leaseId, null)).as("income = 76 days earned")
                .isEqualByComparingTo("-15200.00");
        assertThat(balanceOf(AccountRole.ADVANCE_RENT, leaseId, null)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, leaseId, null)).as("refundable to the tenant")
                .isEqualByComparingTo("-3050.00");
        assertThat(balanceOf(AccountRole.PDC_RECEIVABLE, leaseId, null)).isEqualByComparingTo("0.00");
        assertThat(recognisedRent(leaseId)).isEqualByComparingTo("15200.00");
        assertThat(register(leaseId)).extracting(Cheque::getStatus).containsExactly(ChequeStatus.CLEARED,
                ChequeStatus.RETURNED, ChequeStatus.RETURNED, ChequeStatus.RETURNED);
        var lease = tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow());
        assertThat(lease.getStatus()).isEqualTo(LeaseStatus.TERMINATED);
        assertThat(lease.getTerminatedOn()).as("the contract ended when the tenant left").isEqualTo(T);
    }

    /** November still open: the spec's dates — the reversal on November's own month end, the rest on T. */
    @Test
    void openMonth_theReversalPostsInNovember() {
        UUID leaseId = recognisedThroughNovember();

        TerminationPreviewDTO.Backdating b = termination.preview(leaseId, T).backdating();
        assertThat(b.revenueReversed()).isEqualByComparingTo("3000.00");
        assertThat(b.periodClosed()).isFalse();
        assertThat(b.postingDate()).isEqualTo(T);

        Set<UUID> before = journalIds();
        termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, null), null);

        assertThat(linesSince(before)).containsExactly(
                "PDR 2026-11-15 PDC_RECEIVABLE Cr 18250.00",
                "PDR 2026-11-15 RENT_RECEIVABLE Dr 18250.00",
                "PDR 2026-11-15 PDC_RECEIVABLE Cr 18250.00",
                "PDR 2026-11-15 RENT_RECEIVABLE Dr 18250.00",
                "PDR 2026-11-15 PDC_RECEIVABLE Cr 18250.00",
                "PDR 2026-11-15 RENT_RECEIVABLE Dr 18250.00",
                "CIL 2026-11-30 ADVANCE_RENT Cr 6000.00",
                "CIL 2026-11-30 RENTAL_INCOME Dr 6000.00",
                "CIL 2026-11-15 ADVANCE_RENT Dr 3000.00",
                "CIL 2026-11-15 RENTAL_INCOME Cr 3000.00",
                "TCR 2026-11-15 ADVANCE_RENT Dr 57800.00",
                "TCR 2026-11-15 RENT_RECEIVABLE Cr 57800.00");
        assertThat(balanceOf(AccountRole.RENTAL_INCOME, leaseId, NOV_END)).isEqualByComparingTo("-15200.00");
        assertThat(balanceOf(AccountRole.RENT_RECEIVABLE, leaseId, null)).isEqualByComparingTo("-3050.00");
    }

    // ------------------------------------------------------------------
    // the role guard
    // ------------------------------------------------------------------

    @Test
    void anAccountantMayNotTerminateBeforeTheLastRecognisedDay() {
        UUID leaseId = recognisedThroughNovember();
        asAccountant();

        TerminationPreviewDTO preview = termination.preview(leaseId, T);
        assertThat(preview.backdating().callerMayBackdate()).isFalse();
        assertThat(preview.problems()).singleElement().asString()
                .contains("Only an organisation admin can terminate on 2026-11-15")
                .contains("recognised through 2026-11-30");

        Set<UUID> before = journalIds();
        assertThatThrownBy(() -> termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, null), null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo(LeaseTerminationService.BACKDATED_NEEDS_ADMIN))
                // Review #550: dd/MM/yyyy, as every other serverText argument.
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getArgs())
                        .containsEntry("date", "15/11/2026").containsEntry("lastRecognised", "30/11/2026"));
        assertThat(linesSince(before)).as("nothing written").isEmpty();
        assertThat(tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow()).getStatus()).isEqualTo(LeaseStatus.ACTIVE);

        // On the last recognised day itself nothing is taken back: the accountant may.
        termination.terminate(leaseId, new TerminateLeaseRequest(NOV_END, null, null, null), null);
        assertThat(tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow()).getStatus())
                .isEqualTo(LeaseStatus.TERMINATED);
    }

    @Test
    void anAccountantMayNotTerminateInsideAClosedPeriod() {
        UUID leaseId = recognisedThroughNovember();
        fiscal.lockThrough(NOV_END);
        asAccountant();

        assertThatThrownBy(() -> termination.terminate(leaseId, new TerminateLeaseRequest(T, null, null, null), null))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessage("Cannot terminate on 2026-11-15: books are locked through 2026-11-30. Only an"
                        + " organisation admin can end a contract on a date inside a closed period.")
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getCode())
                        .isEqualTo(LeaseTerminationService.BACKDATED_NEEDS_ADMIN))
                .satisfies(e -> assertThat(((BusinessRuleViolationException) e).getArgs())
                        .containsEntry("date", "15/11/2026").containsEntry("lockedThrough", "30/11/2026"));
        assertThat(tx.execute(s -> leaseRepo.findById(leaseId).orElseThrow()).getStatus()).isEqualTo(LeaseStatus.ACTIVE);
    }

    /**
     * Review #550: the first open day after the lock can sit inside a filed VAT return,
     * and a VAT lease's TCR credits VAT back. It then posts on the first day after that
     * return, which the preview shows, instead of being refused with vat.periodFiled.
     *
     * <p>Its own timeline, earlier than the other tests': a VAT return can only be filed
     * once its period has ended on the real clock. 1 Jun 2026 – 31 May 2027, recognised
     * and locked through 31 Aug, the Sep–Nov return filed, terminated 15 Aug: the first
     * open day, 1 Sep, is inside the filed return, so everything posts on 1 Dec.</p>
     */
    @Test
    void onAVatLeaseTheFirstOpenDayIsAlsoOutsideAFiledVatReturn() {
        LocalDate start = LocalDate.of(2026, 6, 1);
        LocalDate augEnd = LocalDate.of(2026, 8, 31);
        LocalDate t = LocalDate.of(2026, 8, 15);
        UUID leaseId = fixtures.draftLease(LocalDate.of(2026, 5, 25), start, LocalDate.of(2027, 5, 31),
                List.of(com.datagami.rentaxis.testsupport.LeaseTestFixtures.vatLine("RENT", "73000")));
        chequeGeneration.saveRows(leaseId, List.of(
                vatRow("410001", start), vatRow("410002", LocalDate.of(2026, 9, 1)),
                vatRow("410003", LocalDate.of(2026, 12, 1)), vatRow("410004", LocalDate.of(2027, 3, 1))));
        posting.post(leaseId);
        Cheque first = register(leaseId).get(0);
        chequeService.deposit(first.getId(), ChequeActionRequest.on(start));
        chequeService.clear(first.getId(), ChequeActionRequest.on(start));
        recognition.runTo(augEnd, false);
        vatTaxPoints.runTo(LocalDate.of(2026, 11, 30), false); // through the quarter about to be filed
        fiscal.lockThrough(augEnd);
        vatReturns.file(LocalDate.of(2026, 9, 1), "FTA-TEST-SEP-NOV");
        LocalDate afterTheReturn = LocalDate.of(2026, 12, 1);

        TerminationPreviewDTO preview = termination.preview(leaseId, t);
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.backdating().periodClosed()).isTrue();
        assertThat(preview.backdating().postingDate()).isEqualTo(afterTheReturn);

        Set<UUID> before = journalIds();
        termination.terminate(leaseId, new TerminateLeaseRequest(t, null, null, null), null);
        List<String> lines = linesSince(before);
        assertThat(lines).isNotEmpty().allSatisfy(l -> assertThat(l).contains(" " + afterTheReturn + " "));
        assertThat(lines).filteredOn(l -> l.startsWith("TCR")).as("the advance and the VAT handed back")
                .hasSizeGreaterThanOrEqualTo(4);
    }

    private static ChequeRowInput vatRow(String number, LocalDate chequeDate) {
        return new ChequeRowInput(null, null, LocalDate.of(2026, 5, 25), number, chequeDate, "Emirates NBD",
                null, null, new BigDecimal("19162.50"), null, null, new BigDecimal("912.50"))
                .withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT);
    }
}
