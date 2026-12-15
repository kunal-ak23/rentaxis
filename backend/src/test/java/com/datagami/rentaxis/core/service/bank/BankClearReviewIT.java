package com.datagami.rentaxis.core.service.bank;

import com.datagami.rentaxis.api.dto.bank.BankRecDTOs;
import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.cheque.DepositBatchRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.BankAccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.*;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.repository.*;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.*;

/**
 * Bank reconciliation, statement first (client meeting 14 Dec 2026): import the
 * statement, the system pairs each credit with the DEPOSITED cheque it clears, the
 * user approves on a review screen and each cheque is cleared on the line's date
 * through the existing clear path. Statements here are synthetic.
 */
@SpringBootTest
@Import(BankClearReviewIT.FixedClockConfig.class)
class BankClearReviewIT extends AbstractPostgresIT {

    static final LocalDate TODAY = LocalDate.of(2026, 10, 31);

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        @Primary
        Clock fixedClock() {
            ZoneId dubai = ZoneId.of("Asia/Dubai");
            return Clock.fixed(TODAY.atTime(10, 0).atZone(dubai).toInstant(), dubai);
        }
    }

    @Autowired BankClearReviewService review;
    @Autowired BankStatementImportService imports;
    @Autowired BankMatchService matches;
    @Autowired BankLineActionService actions;
    @Autowired BankAccountLedgerService ledgers;
    @Autowired BankAccountService bankAccountService;
    @Autowired ChequeService chequeService;
    @Autowired LeasePostingService leasePosting;
    @Autowired ChequeGenerationService generation;
    @Autowired LeaseService leaseService;
    @Autowired AccountService accountService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired AccountResolver resolver;
    @Autowired JdbcTemplate jdbc;

    static final LocalDate AUG_1 = LocalDate.of(2026, 8, 1);
    static final LocalDate SEP_1 = LocalDate.of(2026, 9, 1);
    static final java.time.format.DateTimeFormatter DMY = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");
    static final LocalDate SEP_16 = LocalDate.of(2026, 9, 16);

    LeaseTestFixtures fx;
    UUID tenantId;
    Property marina;
    Account marinaBank;
    BankAccount bank;

    @BeforeEach
    void setUp() {
        fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService, accountService,
                propertyAccountService, chargeTypeService).bootstrap().withLeaseServices(leaseService, generation, leasePosting);
        tenantId = fx.tenantId();
        marina = fx.property();
        marinaBank = resolver.resolve(AccountRole.BANK, marina.getId());
        BankAccount b = new BankAccount();
        b.setBankName("Test Bank");
        b.setAccountNumber("0000000000999");
        b.setCoaAccount(marinaBank);
        bank = bankAccountService.createBankAccount(b);
        ledgers.setLeaves(bank.getId(), List.of(marinaBank.getId()));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ fixtures

    static BankRecDTOs.Profile withChequeColumn() {
        return new BankRecDTOs.Profile("CSV", null, 1, 2, ",", List.of("dd/MM/yyyy"), Map.of(
                "txnDate", "Date", "description", "Narration", "chequeNo", "Cheque No",
                "debit", "Debit", "credit", "Credit"), "SPLIT", null, 3);
    }

    static BankRecDTOs.Profile withoutChequeColumn() {
        return new BankRecDTOs.Profile("CSV", null, 1, 2, ",", List.of("dd/MM/yyyy"), Map.of(
                "txnDate", "Date", "description", "Narration", "debit", "Debit", "credit", "Credit"), "SPLIT", null, 3);
    }

    /** One cheque on its own unit, renter and lease, dated 1 Aug, deposited 1 Sep. */
    private ChequeDTO deposited(String amount, String number, String unit) {
        ChequeDTO c = registered(amount, number, unit);
        chequeService.depositBatch(new DepositBatchRequest(List.of(c.id()), SEP_1, null, null));
        return c;
    }

    private ChequeDTO registered(String amount, String number, String unit) {
        Unit u = fx.createUnit(marina, "U-" + unit);
        Renter r = fx.createRenter("Renter " + unit);
        return fx.postedLease(u, r, AUG_1, AUG_1, LocalDate.of(2027, 7, 31), List.of(line("RENT", amount)), 1, number)
                .cheques().get(0);
    }

    private void importText(String csv) {
        BankRecDTOs.ImportResult r = imports.importFile(bank.getId(), "stmt-" + UUID.randomUUID() + ".csv",
                csv.getBytes(StandardCharsets.UTF_8), null, false);
        assertThat(r.status()).as(String.valueOf(r.errors())).isEqualTo("IMPORTED");
    }

    private BankRecDTOs.ClearReview rev() {
        return review.review(bank.getId(), null, null);
    }

    private BankRecDTOs.ClearReviewRow row(String description) {
        return rev().rows().stream().filter(r -> r.line().description().equals(description)).findFirst().orElseThrow();
    }

    private UUID lineId(String description) {
        return matches.workspace(bank.getId(), null, null, "ALL").statementLines().stream()
                .filter(l -> l.description().equals(description)).findFirst().orElseThrow().id();
    }

    private String status(ChequeDTO c) {
        return jdbc.queryForObject("select status from cheques where id = ?", String.class, c.id());
    }

    private static BankRecDTOs.ApproveClearingsInput approve(UUID line, UUID... cheques) {
        return new BankRecDTOs.ApproveClearingsInput(List.of(new BankRecDTOs.ApproveClearing(line, List.of(cheques))));
    }

    private static void refused(Throwable e, String code) {
        assertThat(e).isInstanceOfSatisfying(BusinessRuleViolationException.class,
                x -> assertThat(x.getCode()).isEqualTo("bankrec." + code));
    }

    // ------------------------------------------------------------------ the flow

    @Test
    void statementFirstProposesApprovesAndClearsEachChequeOnTheLinesDate() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO a = deposited("20000", "000010", "A");
        ChequeDTO b = deposited("12500", "000011", "B");
        ChequeDTO c = deposited("8000", "000012", "C");
        // The bank shows them two weeks after the deposit, on two days.
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                15/09/2026,CLG CHQ 10,10,,"20,000.00"
                16/09/2026,CLG CHQ 11,11,,"12,500.00"
                16/09/2026,CLG CHQ 12,12,,"8,000.00"
                16/09/2026,TRANSFER IN,,,"3,333.00"
                """);

        BankRecDTOs.ClearReview r = rev();
        assertThat(r.chequeNoColumnMapped()).isTrue();
        assertThat(r.windowDays()).isEqualTo(BankMatchService.CLEARING_WINDOW_DAYS);
        assertThat(r.rows()).hasSize(3).allSatisfy(x -> {
            assertThat(x.confidence()).isEqualTo("HIGH");
            assertThat(x.method()).isEqualTo("CHEQUE");
            assertThat(x.proposedChequeIds()).hasSize(1);
            assertThat(x.candidates()).singleElement().satisfies(k -> {
                assertThat(k.inWindow()).isTrue();
                assertThat(k.depositedAt()).isEqualTo(SEP_1);
                assertThat(k.windowEnds()).isEqualTo(SEP_1.plusDays(BankMatchService.CLEARING_WINDOW_DAYS));
            });
        });
        assertThat(row("CLG CHQ 10").proposedChequeIds()).containsExactly(a.id());
        assertThat(row("CLG CHQ 10").candidates().get(0).payer()).isEqualTo("Renter A");

        // Approve all three together.
        BankRecDTOs.ClearSuggestedResult done = review.approve(bank.getId(), new BankRecDTOs.ApproveClearingsInput(
                rev().rows().stream().map(x -> new BankRecDTOs.ApproveClearing(x.line().id(), x.proposedChequeIds())).toList()));
        assertThat(done.posted()).isEqualTo(3);
        assertThat(done.entryNumbers()).hasSize(3);
        for (ChequeDTO x : List.of(a, b, c)) assertThat(status(x)).isEqualTo("CLEARED");
        // Through the existing clear path: a CRT on the statement line's date, the line tied to it.
        assertThat(jdbc.queryForObject("select je.doc_type || ' ' || je.entry_date from cheques c join journal_entries je on je.id = c.crt_journal_id where c.id = ?",
                String.class, a.id())).isEqualTo("CRT 2026-09-15");
        assertThat(jdbc.queryForObject("select cleared_at from cheques where id = ?", LocalDate.class, c.id())).isEqualTo(SEP_16);
        BankRecDTOs.Workspace w = matches.workspace(bank.getId(), null, null, "ALL");
        assertThat(w.statementLines()).filteredOn(l -> l.description().startsWith("CLG"))
                .allSatisfy(l -> assertThat(l.matchStatus()).isEqualTo("CONFIRMED"));
        assertThat(w.matches()).extracting(BankRecDTOs.Match::method).containsOnly("CREATED");
        // Nothing left to review; the transfer stays unmatched for manual matching.
        assertThat(rev().rows()).isEmpty();
        assertThat(w.statementLines()).filteredOn(l -> l.description().equals("TRANSFER IN"))
                .singleElement().extracting(BankRecDTOs.StatementLine::matchId).isNull();
        // A cleared cheque is in no "to clear" list: not a clear candidate, not DEPOSITED.
        assertThat(actions.candidates(lineId("TRANSFER IN")).clear()).extracting(BankRecDTOs.Candidate::id)
                .doesNotContain(a.id(), b.id(), c.id());
        assertThat(jdbc.queryForObject("select count(*) from cheques where tenant_id = ? and status = 'DEPOSITED'", Integer.class, tenantId))
                .isZero();
        // A CLEARED cheque never bounces.
        assertThatThrownBy(() -> chequeService.bounce(a.id(), ChequeActionRequest.on(TODAY)))
                .isInstanceOf(BusinessRuleViolationException.class);
        assertThat(status(a)).isEqualTo("CLEARED");
    }

    @Test
    void approvingIsAllOrNoneAndOnlyWhatTheReviewProposes() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO a = deposited("20000", "000010", "A");
        ChequeDTO other = deposited("7000", "000099", "Z");
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                15/09/2026,CLG CHQ 10,10,,"20,000.00"
                """);
        UUID l = row("CLG CHQ 10").line().id();
        refused(catchThrowable(() -> review.approve(bank.getId(), new BankRecDTOs.ApproveClearingsInput(List.of()))), "selectProposals");
        refused(catchThrowable(() -> review.approve(bank.getId(), approve(l))), "chooseCheque");
        refused(catchThrowable(() -> review.approve(bank.getId(), approve(l, other.id()))), "chequeNotProposed");
        refused(catchThrowable(() -> review.approve(bank.getId(), new BankRecDTOs.ApproveClearingsInput(List.of(
                new BankRecDTOs.ApproveClearing(l, List.of(a.id())), new BankRecDTOs.ApproveClearing(l, List.of(a.id())))))), "lineTwice");
        refused(catchThrowable(() -> review.approve(bank.getId(), approve(UUID.randomUUID(), a.id()))), "proposalGone");
        assertThat(status(a)).isEqualTo("DEPOSITED");
        assertThat(status(other)).isEqualTo("DEPOSITED");
        review.approve(bank.getId(), approve(l, a.id()));
        assertThat(status(a)).isEqualTo("CLEARED");
        // Approved once: the line is matched, so it is no longer proposed.
        refused(catchThrowable(() -> review.approve(bank.getId(), approve(l, a.id()))), "proposalGone");
    }

    // ------------------------------------------------------------------ matching rules

    @Test
    void sameNumberWithADifferentAmountIsNeverProposed() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO a = deposited("20000", "000010", "A");
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                15/09/2026,CLG CHQ 10,10,,"20,000.01"
                """);
        assertThat(rev().rows()).isEmpty();
        assertThat(matches.clearSuggestions(bank.getId(), null, null)).isEmpty();
        assertThat(status(a)).isEqualTo("DEPOSITED");
    }

    @Test
    void sameNumberAndAmountForTwoTenantsIsAmbiguousAndNeverAutoApproved() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO a = deposited("5000", "000010", "A");
        ChequeDTO b = deposited("5000", "000010", "B");
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                15/09/2026,CLG CHQ 10,10,,"5,000.00"
                """);
        BankRecDTOs.ClearReviewRow x = row("CLG CHQ 10");
        assertThat(x.confidence()).isEqualTo("AMBIGUOUS");
        assertThat(x.proposedChequeIds()).isEmpty();
        assertThat(x.candidates()).extracting(BankRecDTOs.ClearReviewCheque::id).containsExactlyInAnyOrder(a.id(), b.id());
        assertThat(x.reasons()).contains("severalSameNumber");
        // Not in the workspace's list and not cleared by "post HIGH clearings".
        assertThat(matches.clearSuggestions(bank.getId(), null, null)).isEmpty();
        assertThat(actions.clearSuggested(bank.getId(), "HIGH", null, null).posted()).isZero();
        assertThat(status(a)).isEqualTo("DEPOSITED");
        assertThat(status(b)).isEqualTo("DEPOSITED");
        // The user chooses one.
        review.approve(bank.getId(), approve(x.line().id(), b.id()));
        assertThat(status(b)).isEqualTo("CLEARED");
        assertThat(status(a)).isEqualTo("DEPOSITED");
    }

    /** PR #546 review I-1: a window holding one of the two lines still sees the other. */
    @Test
    void aWindowHoldingOneOfTwoLinesStillSeesTheChequeFitsBoth() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO a = deposited("5000", "000010", "A");
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                15/09/2026,CLG CHQ 10 FIRST,10,,"5,000.00"
                20/09/2026,CLG CHQ 10 SECOND,10,,"5,000.00"
                """);
        LocalDate sep15 = LocalDate.of(2026, 9, 15);
        BankRecDTOs.ClearReview windowed = review.review(bank.getId(), sep15, sep15);
        assertThat(windowed.rows()).singleElement().satisfies(x -> {
            assertThat(x.line().description()).isEqualTo("CLG CHQ 10 FIRST");
            assertThat(x.confidence()).isEqualTo("AMBIGUOUS");
            assertThat(x.proposedChequeIds()).isEmpty();
            assertThat(x.reasons()).contains("chequeOnTwoLines");
        });
        assertThat(matches.clearSuggestions(bank.getId(), sep15, sep15)).isEmpty();
        assertThat(matches.workspace(bank.getId(), sep15, sep15, "ALL").clearSuggestions()).isEmpty();
        assertThat(actions.clearSuggested(bank.getId(), "HIGH", sep15, sep15).posted()).isZero();
        assertThat(status(a)).isEqualTo("DEPOSITED");
    }

    /**
     * PR #548 review: a cheque deposited (on the row) before it was put on the books is not
     * proposed for a line between the two dates, which ChequeService refuses to clear on;
     * one such HIGH suggestion would roll back every clearing of "post HIGH".
     */
    @Test
    void aLineBeforeTheChequeWasBookedIsNotProposedAndTheOthersStillClear() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO early = deposited("5000", "000010", "A");
        ChequeDTO good = deposited("7000", "000020", "B");
        LocalDate booked = jdbc.queryForObject("""
                select je.entry_date from cheques c join journal_entries je on je.id = c.pdr_journal_id and je.tenant_id = c.tenant_id
                where c.id = ?""", LocalDate.class, early.id());
        LocalDate before = booked.minusDays(10);
        jdbc.update("update cheques set deposited_at = ?, cheque_date = ? where id = ?", before, before, early.id());
        LocalDate between = booked.minusDays(5);
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                %s,CLG CHQ 10,10,,"5,000.00"
                15/09/2026,CLG CHQ 20,20,,"7,000.00"
                """.formatted(DMY.format(between)));
        assertThat(rev().rows()).extracting(x -> x.line().description()).containsExactly("CLG CHQ 20");
        assertThat(matches.clearSuggestions(bank.getId(), between, SEP_1.plusDays(30)))
                .noneMatch(x -> x.chequeIds().contains(early.id()));
        assertThat(actions.clearSuggested(bank.getId(), "HIGH", between, SEP_1.plusDays(30)).posted()).isEqualTo(1);
        assertThat(status(good)).isEqualTo("CLEARED");
        assertThat(status(early)).isEqualTo("DEPOSITED");
    }

    /** PR #546 review M-3: a deposited cheque of the line's amount but another number; only the approve guard refuses it. */
    @Test
    void aChequeTheRowDoesNotNameIsRefusedEvenWhenItsAmountFits() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO ten = deposited("5000", "000010", "A");
        ChequeDTO other = deposited("5000", "000077", "B");
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                15/09/2026,CLG CHQ 10,10,,"5,000.00"
                """);
        BankRecDTOs.ClearReviewRow x = row("CLG CHQ 10");
        assertThat(x.proposedChequeIds()).containsExactly(ten.id());
        refused(catchThrowable(() -> review.approve(bank.getId(), approve(x.line().id(), other.id()))), "chequeNotProposed");
        refused(catchThrowable(() -> review.approve(bank.getId(), approve(x.line().id(), ten.id(), other.id()))), "chequeNotProposed");
        assertThat(status(other)).isEqualTo("DEPOSITED");
        assertThat(status(ten)).isEqualTo("DEPOSITED");
        review.approve(bank.getId(), approve(x.line().id(), ten.id()));
        assertThat(status(ten)).isEqualTo("CLEARED");
        assertThat(status(other)).isEqualTo("DEPOSITED");
    }

    /** PR #546 review M-1: a deposit day's total that another line also fits is matched by hand, never by one radio choice. */
    @Test
    void anAmbiguousDepositDayGroupIsNotApprovedFromTheReview() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO a = deposited("5000", "000010", "A");
        ChequeDTO b = deposited("10000", "000020", "B");
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                02/09/2026,INWARD CLEARING,,,"15,000.00"
                15/09/2026,CLG CHQ 10,10,,"5,000.00"
                """);
        BankRecDTOs.ClearReviewRow group = row("INWARD CLEARING");
        assertThat(group.method()).isEqualTo("GROUP");
        assertThat(group.confidence()).isEqualTo("AMBIGUOUS");
        assertThat(group.candidates()).extracting(BankRecDTOs.ClearReviewCheque::id).containsExactlyInAnyOrder(a.id(), b.id());
        BankRecDTOs.ClearReviewRow ten = row("CLG CHQ 10");
        assertThat(ten.confidence()).isEqualTo("AMBIGUOUS");
        // All or none: the group row's refusal clears nothing, not even the other row.
        refused(catchThrowable(() -> review.approve(bank.getId(), new BankRecDTOs.ApproveClearingsInput(List.of(
                new BankRecDTOs.ApproveClearing(ten.line().id(), List.of(a.id())),
                new BankRecDTOs.ApproveClearing(group.line().id(), List.of(a.id(), b.id())))))), "groupNeedsManual");
        assertThat(status(a)).isEqualTo("DEPOSITED");
        assertThat(status(b)).isEqualTo("DEPOSITED");
        review.approve(bank.getId(), approve(ten.line().id(), a.id()));
        assertThat(status(a)).isEqualTo("CLEARED");
        assertThat(status(b)).isEqualTo("DEPOSITED");
    }

    @Test
    void oneChequeThatTwoLinesFitIsProposedForNeither() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO a = deposited("5000", "000010", "A");
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                15/09/2026,CLG CHQ 10 FIRST,10,,"5,000.00"
                16/09/2026,CLG CHQ 10 SECOND,10,,"5,000.00"
                """);
        assertThat(rev().rows()).hasSize(2).allSatisfy(x -> {
            assertThat(x.confidence()).isEqualTo("AMBIGUOUS");
            assertThat(x.proposedChequeIds()).isEmpty();
            assertThat(x.reasons()).contains("chequeOnTwoLines");
            assertThat(x.candidates()).extracting(BankRecDTOs.ClearReviewCheque::id).containsExactly(a.id());
        });
        refused(catchThrowable(() -> review.approve(bank.getId(), new BankRecDTOs.ApproveClearingsInput(List.of(
                new BankRecDTOs.ApproveClearing(row("CLG CHQ 10 FIRST").line().id(), List.of(a.id())),
                new BankRecDTOs.ApproveClearing(row("CLG CHQ 10 SECOND").line().id(), List.of(a.id())))))), "chequeApprovedTwice");
        assertThat(status(a)).isEqualTo("DEPOSITED");
        review.approve(bank.getId(), approve(row("CLG CHQ 10 SECOND").line().id(), a.id()));
        assertThat(status(a)).isEqualTo("CLEARED");
        assertThat(rev().rows()).isEmpty();
    }

    @Test
    void theRoutingNumberThenTheBankNameBreakATie() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO a = deposited("5000", "000010", "A");
        ChequeDTO b = deposited("5000", "000010", "B");
        jdbc.update("update cheques set routing_number = '302620122', payee_bank = 'Gulf Coast Bank' where id = ?", a.id());
        jdbc.update("update cheques set routing_number = '803320111', payee_bank = 'Desert Bank' where id = ?", b.id());
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                15/09/2026,CLG CHQ 10 RTG 803320111,10,,"5,000.00"
                15/09/2026,CLG CHQ 10 GULF COAST BANK,10,,"5,000.00"
                """);
        BankRecDTOs.ClearReviewRow byRouting = row("CLG CHQ 10 RTG 803320111");
        assertThat(byRouting.method()).isEqualTo("CHEQUE_ROUTING");
        assertThat(byRouting.confidence()).isEqualTo("MEDIUM");
        assertThat(byRouting.proposedChequeIds()).containsExactly(b.id());
        assertThat(byRouting.candidates()).filteredOn(BankRecDTOs.ClearReviewCheque::routingInText)
                .extracting(BankRecDTOs.ClearReviewCheque::id).containsExactly(b.id());
        BankRecDTOs.ClearReviewRow byBank = row("CLG CHQ 10 GULF COAST BANK");
        assertThat(byBank.method()).isEqualTo("CHEQUE_BANK");
        assertThat(byBank.confidence()).isEqualTo("MEDIUM");
        assertThat(byBank.proposedChequeIds()).containsExactly(a.id());
        // MEDIUM: shown in the workspace list too, but never cleared by "post HIGH clearings".
        assertThat(actions.clearSuggested(bank.getId(), "HIGH", null, null).posted()).isZero();
        review.approve(bank.getId(), new BankRecDTOs.ApproveClearingsInput(List.of(
                new BankRecDTOs.ApproveClearing(byRouting.line().id(), byRouting.proposedChequeIds()),
                new BankRecDTOs.ApproveClearing(byBank.line().id(), byBank.proposedChequeIds()))));
        assertThat(status(a)).isEqualTo("CLEARED");
        assertThat(status(b)).isEqualTo("CLEARED");
    }

    @Test
    void aLineLongAfterTheDepositIsMediumAndOneBeforeTheChequeDateIsNotProposed() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO late = deposited("5000", "000010", "A");
        ChequeDTO early = deposited("6000", "000020", "B");
        // Written for the 20th: the bank cannot have paid it on the 16th.
        jdbc.update("update cheques set cheque_date = ? where id = ?", LocalDate.of(2026, 9, 20), early.id());
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                20/10/2026,CLG CHQ 10,10,,"5,000.00"
                16/09/2026,CLG CHQ 20,20,,"6,000.00"
                """);
        assertThat(row("CLG CHQ 10")).satisfies(x -> {
            assertThat(x.confidence()).isEqualTo("MEDIUM");
            assertThat(x.reasons()).contains("outsideWindow");
            assertThat(x.proposedChequeIds()).containsExactly(late.id());
            assertThat(x.candidates().get(0).inWindow()).isFalse();
        });
        assertThat(rev().rows()).extracting(x -> x.line().description()).containsExactly("CLG CHQ 10");
    }

    @Test
    void withoutAChequeNumberColumnTheReviewSaysSo() {
        imports.saveProfile(bank.getId(), withoutChequeColumn());
        ChequeDTO a = deposited("20000", "123456", "A");
        importText("""
                Date,Narration,Debit,Credit
                15/09/2026,INWARD CLG CHQ 123456,,"20,000.00"
                """);
        BankRecDTOs.ClearReview r = rev();
        assertThat(r.profileSaved()).isTrue();
        assertThat(r.chequeNoColumnMapped()).isFalse();
        // The number is still read from the narration, being a cheque the books know.
        assertThat(r.rows()).singleElement().satisfies(x -> {
            assertThat(x.line().chequeNo()).isEqualTo("123456");
            assertThat(x.proposedChequeIds()).containsExactly(a.id());
        });
    }

    // ------------------------------------------------------------------ reject and restore

    @Test
    void aRejectedLineLeavesTheReviewAndIsMatchedByHandOrRestored() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO a = deposited("20000", "000010", "A");
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                15/09/2026,CLG CHQ 10,10,,"20,000.00"
                16/09/2026,TRANSFER IN,,,"3,333.00"
                16/09/2026,BANK CHARGE,,52.50,
                """);
        UUID l = row("CLG CHQ 10").line().id();
        // PR #546 review M-5: only a credit line with a proposal is rejected.
        refused(catchThrowable(() -> review.reject(bank.getId(), List.of(lineId("BANK CHARGE")))), "rejectCreditOnly");
        refused(catchThrowable(() -> review.reject(bank.getId(), List.of(lineId("TRANSFER IN")))), "lineNotProposed");
        assertThat(review.reject(bank.getId(), List.of(l))).isEqualTo(1);
        assertThat(review.reject(bank.getId(), List.of(l))).isZero();
        BankRecDTOs.ClearReview r = rev();
        assertThat(r.rows()).isEmpty();
        assertThat(r.rejected()).extracting(BankRecDTOs.StatementLine::id).containsExactly(l);
        assertThat(matches.clearSuggestions(bank.getId(), null, null)).isEmpty();
        refused(catchThrowable(() -> review.approve(bank.getId(), approve(l, a.id()))), "proposalGone");
        assertThat(status(a)).isEqualTo("DEPOSITED");
        // The manual dialog still offers the cheque.
        assertThat(actions.candidates(l).clear()).extracting(BankRecDTOs.Candidate::id).containsExactly(a.id());

        assertThat(review.restore(bank.getId(), List.of(l))).isEqualTo(1);
        assertThat(rev().rows()).singleElement().extracting(BankRecDTOs.ClearReviewRow::proposedChequeIds)
                .isEqualTo(List.of(a.id()));
        assertThat(rev().rejected()).isEmpty();

        // Matched by hand after a rejection: it leaves the rejected list too.
        review.reject(bank.getId(), List.of(l));
        actions.clearCheques(new BankRecDTOs.ClearChequesInput(List.of(l), List.of(a.id())));
        assertThat(rev().rejected()).isEmpty();
        refused(catchThrowable(() -> review.reject(bank.getId(), List.of(l))), "lineAlreadyMatched");
    }

    // ------------------------------------------------------------------ tenants

    @Test
    void anotherOrganisationCanNeitherReadNorActOnTheReview() {
        imports.saveProfile(bank.getId(), withChequeColumn());
        ChequeDTO a = deposited("20000", "000010", "A");
        importText("""
                Date,Narration,Cheque No,Debit,Credit
                15/09/2026,CLG CHQ 10,10,,"20,000.00"
                """);
        UUID l = row("CLG CHQ 10").line().id();
        UUID bankId = bank.getId();

        LeaseTestFixtures other = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService,
                accountService, propertyAccountService, chargeTypeService).bootstrap().withLeaseServices(leaseService, generation, leasePosting);
        // The other organisation has a deposited cheque of the same number and amount.
        ChequeDTO theirs = other.postedLease(other.unit(), other.renter(), AUG_1, AUG_1, LocalDate.of(2027, 7, 31),
                List.of(line("RENT", "20000")), 1, "000010").cheques().get(0);
        chequeService.depositBatch(new DepositBatchRequest(List.of(theirs.id()), SEP_1, null, null));
        assertThatThrownBy(() -> review.review(bankId, null, null)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> review.approve(bankId, approve(l, a.id()))).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> review.reject(bankId, List.of(l))).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> review.restore(bankId, List.of(l))).isInstanceOf(NotFoundException.class);

        TenantContextHolder.setTenantId(tenantId);
        fx.asTenantAdmin();
        // Their cheque is never a candidate here.
        assertThat(row("CLG CHQ 10").candidates()).extracting(BankRecDTOs.ClearReviewCheque::id).containsExactly(a.id());
        refused(catchThrowable(() -> review.approve(bankId, approve(l, theirs.id()))), "chequeNotProposed");
        assertThat(jdbc.queryForObject("select status from cheques where id = ?", String.class, theirs.id())).isEqualTo("DEPOSITED");
        assertThat(status(a)).isEqualTo("DEPOSITED");
    }
}
