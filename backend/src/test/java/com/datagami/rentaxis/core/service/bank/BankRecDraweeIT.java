package com.datagami.rentaxis.core.service.bank;

import com.datagami.rentaxis.api.dto.bank.BankRecDTOs;
import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.cheque.DepositBatchRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.BankAccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeDetailsService;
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

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.*;

/**
 * The drawee account number in bank reconciliation (client gap note 5 Dec 2026): his
 * flow of bulk deposit, next-day statement, match, post the clearing, and "Bank GL
 * balance vs statement balance". Two cheques of one number and amount from two payers
 * are told apart by the account they are drawn on; a different drawee account is never
 * paired automatically; a statement with no drawee account is matched as before.
 */
@SpringBootTest
@Import(BankRecDraweeIT.FixedClockConfig.class)
class BankRecDraweeIT extends AbstractPostgresIT {

    static final LocalDate TODAY = LocalDate.of(2026, 9, 30);

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        @Primary
        Clock fixedClock() {
            ZoneId dubai = ZoneId.of("Asia/Dubai");
            return Clock.fixed(TODAY.atTime(10, 0).atZone(dubai).toInstant(), dubai);
        }
    }

    @Autowired BankStatementImportService imports;
    @Autowired BankMatchService matches;
    @Autowired BankLineActionService actions;
    @Autowired BankGlSummaryService glSummary;
    @Autowired BankAccountLedgerService ledgers;
    @Autowired BankAccountService bankAccountService;
    @Autowired ChequeService chequeService;
    @Autowired ChequeDetailsService chequeDetails;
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
    static final LocalDate SEP_2 = LocalDate.of(2026, 9, 2);
    static final LocalDate SEP_30 = LocalDate.of(2026, 9, 30);

    static final String PAYER_A = "0111222333";
    static final String PAYER_B = "0444555666";

    LeaseTestFixtures fx;
    UUID tenantId;
    Property marina;
    Account marinaBank;
    BankAccount ei;

    @BeforeEach
    void setUp() {
        fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService, accountService,
                propertyAccountService, chargeTypeService).bootstrap().withLeaseServices(leaseService, generation, leasePosting);
        tenantId = fx.tenantId();
        marina = fx.property();
        marinaBank = resolver.resolve(AccountRole.BANK, marina.getId());
        BankAccount b = new BankAccount();
        b.setBankName("Emirates Islamic");
        b.setAccountNumber("0260000000123");
        b.setCoaAccount(marinaBank);
        ei = bankAccountService.createBankAccount(b);
        ledgers.setLeaves(ei.getId(), List.of(marinaBank.getId()));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ fixtures

    /** With a drawee account column. */
    static BankRecDTOs.Profile draweeProfile() {
        return new BankRecDTOs.Profile("CSV", null, 1, 2, ",", List.of("dd/MM/yyyy"), Map.of(
                "txnDate", "Date", "description", "Narration", "chequeNo", "Cheque No",
                "draweeAccount", "Drawee Account", "debit", "Debit", "credit", "Credit", "balance", "Balance"),
                "SPLIT", null, 3);
    }

    /** The same statement layout read without the drawee account column: the behaviour before changeset 208. */
    static BankRecDTOs.Profile plainProfile() {
        return new BankRecDTOs.Profile("CSV", null, 1, 2, ",", List.of("dd/MM/yyyy"), Map.of(
                "txnDate", "Date", "description", "Narration", "chequeNo", "Cheque No",
                "debit", "Debit", "credit", "Credit", "balance", "Balance"),
                "SPLIT", null, 3);
    }

    /** One cheque on its own lease and renter, REGISTERED, with the account it is drawn on typed on its details. */
    private ChequeDTO cheque(String amount, String number, String unit, String drawee) {
        Unit u = fx.createUnit(marina, "U-" + unit);
        Renter r = fx.createRenter("Renter " + unit);
        ChequeDTO c = fx.postedLease(u, r, AUG_1, AUG_1, LocalDate.of(2027, 7, 31), List.of(line("RENT", amount)), 1, number)
                .cheques().get(0);
        if (drawee == null) {
            // A cheque stored before changeset 210, with no MICR details typed: the fixture's
            // posted grid carries a pair, so it is taken off to keep this one legacy.
            jdbc.update("update cheques set drawee_account_no = null, routing_number = null where id = ?", c.id());
            return c;
        }
        ChequeDTO typed = chequeDetails.updateDetails(c.id(), new ChequeRowInput(null, null, null, null, null, null, null,
                null, null, null, null, null, null, drawee));
        assertThat(typed.draweeAccountNo()).isEqualTo(drawee);
        return typed;
    }

    private void deposit(LocalDate on, ChequeDTO... cs) {
        chequeService.depositBatch(new DepositBatchRequest(Arrays.stream(cs).map(ChequeDTO::id).toList(), on, null, null));
    }

    private BankRecDTOs.ImportResult importText(String csv) {
        BankRecDTOs.ImportResult r = imports.importFile(ei.getId(), "stmt-" + UUID.randomUUID() + ".csv",
                csv.getBytes(StandardCharsets.UTF_8), null, false);
        assertThat(r.status()).as(String.valueOf(r.errors())).isEqualTo("IMPORTED");
        return r;
    }

    private BankRecDTOs.Workspace ws() {
        return matches.workspace(ei.getId(), null, null, "ALL");
    }

    private BankRecDTOs.StatementLine stmt(String description) {
        return ws().statementLines().stream().filter(l -> l.description().equals(description)).findFirst().orElseThrow();
    }

    /** The bank-side journal line of a cleared cheque's CRT. */
    private UUID crtBankLine(ChequeDTO c) {
        return jdbc.queryForObject("""
                select jl.id from journal_lines jl join cheques c on c.crt_journal_id = jl.journal_entry_id
                where c.id = ? and jl.debit > 0""", UUID.class, c.id());
    }

    private String status(ChequeDTO c) {
        return jdbc.queryForObject("select status from cheques where id = ?", String.class, c.id());
    }

    private static final String TWO_PAYERS = """
            Date,Narration,Cheque No,Drawee Account,Debit,Credit,Balance
            02/09/2026,CLG CHQ 100200 RENTER B,100200,0444-555666,,"20,000.00","20,000.00"
            02/09/2026,CLG CHQ 100200 RENTER A,100200,0111222333,,"20,000.00","40,000.00"
            """;

    // ------------------------------------------------------------------ same number and amount, two payers

    @Test
    void sameNumberAndAmountFromTwoPayersPairEachCreditWithItsOwnChequeOnceCleared() {
        imports.saveProfile(ei.getId(), draweeProfile());
        ChequeDTO a = cheque("20000", "100200", "A", PAYER_A);
        ChequeDTO b = cheque("20000", "100200", "B", PAYER_B);
        deposit(SEP_1, a, b);
        chequeService.clear(a.id(), ChequeActionRequest.on(SEP_2));
        chequeService.clear(b.id(), ChequeActionRequest.on(SEP_2));
        importText(TWO_PAYERS);
        // The column is read as the bank prints it; compared on its digits.
        assertThat(stmt("CLG CHQ 100200 RENTER B").draweeAccountNo()).isEqualTo("0444-555666");

        BankRecDTOs.AutoMatchResult r = matches.autoMatch(ei.getId(), SEP_1, SEP_30);
        assertThat(r.byMethod()).isEqualTo(Map.of("AUTO_CHEQUE", 2));
        BankRecDTOs.Workspace w = ws();
        Map<UUID, BankRecDTOs.Match> byLine = new HashMap<>();
        w.matches().forEach(m -> m.statementLineIds().forEach(l -> byLine.put(l, m)));
        BankRecDTOs.Match ma = byLine.get(stmt("CLG CHQ 100200 RENTER A").id());
        BankRecDTOs.Match mb = byLine.get(stmt("CLG CHQ 100200 RENTER B").id());
        assertThat(ma.confidence()).isEqualTo("HIGH");
        assertThat(mb.confidence()).isEqualTo("HIGH");
        assertThat(ma.journalLineIds()).containsExactly(crtBankLine(a));
        assertThat(mb.journalLineIds()).containsExactly(crtBankLine(b));
        assertThat(w.bookItems()).filteredOn(i -> i.journalLineId().equals(crtBankLine(b)))
                .singleElement().extracting(BankRecDTOs.BookItem::draweeAccountNo).isEqualTo(PAYER_B);
    }

    /**
     * PR #548 review r1 I2 (the reviewer's probe): a deposit may now predate the row's
     * PDR, so a statement line dated between the deposit and the PDR must not be
     * proposed as the row's clearing (the CRT may not predate the PDR, F14-02). Cheque D
     * was put on the books on 5 Sep by an added row, deposited on 1 Sep, and a credit for
     * it appears on 2 Sep: it is not suggested. Cheque A in the same run is suggested and
     * cleared by clearSuggested, which used to roll back the whole run on D.
     */
    @Test
    void aLineDatedBeforeTheRowWasBookedIsNotSuggestedAndTheRunStillClearsTheOthers() {
        imports.saveProfile(ei.getId(), draweeProfile());
        ChequeDTO a = cheque("20000", "100200", "A", PAYER_A);
        ChequeDTO d = chequeService.addRowToPostedLease(a.leaseId(), new ChequeRowInput(null, null,
                LocalDate.of(2026, 9, 5), "500600", SEP_1, "Mashreq", null, null, new BigDecimal("7500"),
                "Added on 5 Sep", com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC)
                .withMicr(LeaseTestFixtures.ROUTING, "0777888999"));
        assertThat(jdbc.queryForObject("""
                select je.entry_date from cheques c join journal_entries je on je.id = c.pdr_journal_id
                where c.id = ?""", LocalDate.class, d.id())).isEqualTo(LocalDate.of(2026, 9, 5));
        deposit(SEP_1, a, d);
        importText("""
                Date,Narration,Cheque No,Drawee Account,Debit,Credit,Balance
                02/09/2026,CLG CHQ 100200 RENTER A,100200,0111222333,,"20,000.00","20,000.00"
                02/09/2026,CLG CHQ 500600 RENTER D,500600,0777888999,,"7,500.00","27,500.00"
                """);

        matches.autoMatch(ei.getId(), SEP_1, SEP_30);
        List<BankRecDTOs.ClearSuggestion> suggestions = ws().clearSuggestions();
        assertThat(suggestions).flatExtracting(BankRecDTOs.ClearSuggestion::chequeIds).doesNotContain(d.id());
        assertThat(suggestions).filteredOn(x -> x.statementLineId().equals(stmt("CLG CHQ 100200 RENTER A").id()))
                .singleElement().satisfies(x -> {
                    assertThat(x.chequeIds()).containsExactly(a.id());
                    assertThat(x.confidence()).isEqualTo("HIGH");
                });

        assertThat(actions.clearSuggested(ei.getId(), "HIGH", SEP_1, SEP_30).posted()).isEqualTo(1);
        assertThat(status(a)).isEqualTo("CLEARED");
        assertThat(status(d)).isEqualTo("DEPOSITED");
    }

    @Test
    void theClientsFlowDepositStatementMatchPostTheClearingAndGlAgreesWithTheStatement() {
        imports.saveProfile(ei.getId(), draweeProfile());
        ChequeDTO a = cheque("20000", "100200", "A", PAYER_A);
        ChequeDTO b = cheque("20000", "100200", "B", PAYER_B);
        ChequeDTO c = cheque("12500", "300400", "C", null);
        // 1. Bulk deposit.
        deposit(SEP_1, a, b, c);
        BigDecimal glBefore = glOfLeaf(SEP_1);
        // 2. Next day's statement.
        importText("""
                Date,Narration,Cheque No,Drawee Account,Debit,Credit,Balance
                02/09/2026,CLG CHQ 100200 RENTER B,100200,0444-555666,,"20,000.00","%s"
                02/09/2026,CLG CHQ 100200 RENTER A,100200,0111222333,,"20,000.00","%s"
                02/09/2026,CLG CHQ 300400,300400,9988776655,,"12,500.00","%s"
                """.formatted(glBefore.add(new BigDecimal("20000")).toPlainString(),
                glBefore.add(new BigDecimal("40000")).toPlainString(), glBefore.add(new BigDecimal("52500")).toPlainString()));

        // 3. Match: each credit is suggested as the clearing of its own deposited cheque.
        BankRecDTOs.AutoMatchResult r = matches.autoMatch(ei.getId(), SEP_1, SEP_30);
        assertThat(r.clearSuggested()).isEqualTo(3);
        Map<UUID, BankRecDTOs.ClearSuggestion> s = new HashMap<>();
        ws().clearSuggestions().forEach(x -> s.put(x.statementLineId(), x));
        assertThat(s.get(stmt("CLG CHQ 100200 RENTER A").id())).satisfies(x -> {
            assertThat(x.chequeIds()).containsExactly(a.id());
            assertThat(x.method()).isEqualTo("CHEQUE_DRAWEE");
            assertThat(x.confidence()).isEqualTo("HIGH");
        });
        assertThat(s.get(stmt("CLG CHQ 100200 RENTER B").id()).chequeIds()).containsExactly(b.id());
        // 300400 has no drawee account on file: number and amount fit, so it is offered, but MEDIUM.
        assertThat(s.get(stmt("CLG CHQ 300400").id())).satisfies(x -> {
            assertThat(x.chequeIds()).containsExactly(c.id());
            assertThat(x.method()).isEqualTo("CHEQUE_NO_DRAWEE");
            assertThat(x.confidence()).isEqualTo("MEDIUM");
        });
        // The line dialog pre-selects the same cheque and says the drawee agrees.
        BankRecDTOs.LineCandidates cand = actions.candidates(stmt("CLG CHQ 100200 RENTER A").id());
        assertThat(cand.clear()).filteredOn(BankRecDTOs.Candidate::preselected).extracting(BankRecDTOs.Candidate::id)
                .containsExactly(a.id());
        assertThat(cand.clear()).filteredOn(x -> x.id().equals(b.id())).singleElement()
                .extracting(BankRecDTOs.Candidate::drawee).isEqualTo("DIFFERENT");

        // 4. Post the clearings: HIGH together (the two drawee-checked ones); the MEDIUM one is
        // never cleared in bulk (a CLEARED cheque never bounces), only line by line.
        BankRecDTOs.ClearSuggestedResult high = actions.clearSuggested(ei.getId(), "HIGH", SEP_1, SEP_30);
        assertThat(high.posted()).isEqualTo(2);
        assertThat(status(a)).isEqualTo("CLEARED");
        assertThat(status(b)).isEqualTo("CLEARED");
        assertThat(status(c)).isEqualTo("DEPOSITED");
        assertThatThrownBy(() -> actions.clearSuggested(ei.getId(), "MEDIUM", SEP_1, SEP_30))
                .isInstanceOfSatisfying(BusinessRuleViolationException.class,
                        e -> assertThat(e.getCode()).isEqualTo("bankrec.clearHighOnly"));
        assertThat(status(c)).isEqualTo("DEPOSITED");
        actions.clearCheques(new BankRecDTOs.ClearChequesInput(List.of(stmt("CLG CHQ 300400").id()), List.of(c.id())));
        assertThat(status(c)).isEqualTo("CLEARED");
        // Through the existing path: one CRT per cheque, on the statement date, tied by a CREATED match.
        assertThat(jdbc.queryForList("""
                select je.doc_type || ' ' || je.entry_date from cheques c join journal_entries je on je.id = c.crt_journal_id
                where c.id in (?, ?, ?)""", String.class, a.id(), b.id(), c.id()))
                .containsOnly("CRT 2026-09-02").hasSize(3);
        BankRecDTOs.Workspace w = ws();
        assertThat(w.clearSuggestions()).isEmpty();
        assertThat(w.statementLines()).allSatisfy(l -> assertThat(l.matchStatus()).isEqualTo("CONFIRMED"));
        assertThat(w.matches()).extracting(BankRecDTOs.Match::method).containsOnly("CREATED");
        BankRecDTOs.Match ma = w.matches().stream().filter(m -> m.statementLineIds().contains(stmt("CLG CHQ 100200 RENTER A").id()))
                .findFirst().orElseThrow();
        assertThat(ma.journalLineIds()).containsExactly(crtBankLine(a));

        // 5. Bank GL balance vs statement balance: they agree, nothing unmatched.
        BankRecDTOs.GlSummary g = glSummary.summary(ei.getId(), null);
        assertThat(g.asOf()).isEqualTo(SEP_2);
        assertThat(g.statementBalance()).isEqualByComparingTo(glBefore.add(new BigDecimal("52500")));
        assertThat(g.glBalance()).isEqualByComparingTo(glOfLeaf(SEP_2));
        assertThat(g.glBalance()).isEqualByComparingTo(g.statementBalance());
        assertThat(g.difference()).isEqualByComparingTo("0");
        assertThat(g.unmatchedLines()).isEmpty();
        assertThat(g.unmatchedBookItems()).isEmpty();
        assertThat(g.unexplained()).isEqualByComparingTo("0");

        // A bank charge the books do not have yet: the difference is the charge, and it is the unmatched line.
        importText("""
                Date,Narration,Cheque No,Drawee Account,Debit,Credit,Balance
                03/09/2026,RETURNED CHQ CHARGES,,,52.50,,"%s"
                """.formatted(glBefore.add(new BigDecimal("52447.50")).toPlainString()));
        BankRecDTOs.GlSummary g2 = glSummary.summary(ei.getId(), null);
        assertThat(g2.asOf()).isEqualTo(LocalDate.of(2026, 9, 3));
        assertThat(g2.difference()).isEqualByComparingTo("-52.50");
        assertThat(g2.unmatchedLines()).singleElement().satisfies(x -> {
            assertThat(x.narration()).isEqualTo("RETURNED CHQ CHARGES");
            assertThat(x.amount()).isEqualByComparingTo("-52.50");
        });
        assertThat(g2.unmatchedLinesTotal()).isEqualByComparingTo("-52.50");
        assertThat(g2.unexplained()).isEqualByComparingTo("0");
        // As of the day before, the charge is not on the statement yet.
        assertThat(glSummary.summary(ei.getId(), SEP_2).difference()).isEqualByComparingTo("0");
    }

    /** The GL balance of the bank leaf at a day, straight from the journal lines. */
    private BigDecimal glOfLeaf(LocalDate on) {
        return jdbc.queryForObject("""
                select coalesce(sum(l.debit - l.credit), 0) from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                where l.tenant_id = ? and l.account_id = ? and e.entry_date <= ?""", BigDecimal.class, tenantId, marinaBank.getId(), on);
    }

    @Test
    void aBookEntryNotOnTheStatementIsTheUnmatchedBookItemOfTheDifference() {
        imports.saveProfile(ei.getId(), draweeProfile());
        ChequeDTO a = cheque("20000", "100200", "A", PAYER_A);
        ChequeDTO b = cheque("8000", "100300", "B", PAYER_B);
        deposit(SEP_1, a, b);
        BigDecimal glBefore = glOfLeaf(SEP_1);
        // Cleared by hand on the 2nd, but the bank shows only one of them.
        chequeService.clear(a.id(), ChequeActionRequest.on(SEP_2));
        chequeService.clear(b.id(), ChequeActionRequest.on(SEP_2));
        importText("""
                Date,Narration,Cheque No,Drawee Account,Debit,Credit,Balance
                02/09/2026,CLG CHQ 100200,100200,0111222333,,"20,000.00","%s"
                """.formatted(glBefore.add(new BigDecimal("20000")).toPlainString()));
        matches.autoMatch(ei.getId(), SEP_1, SEP_30);
        assertThat(matches.confirmAll(ei.getId(), "HIGH", SEP_1, SEP_30)).isEqualTo(1);
        BankRecDTOs.GlSummary g = glSummary.summary(ei.getId(), SEP_2);
        assertThat(g.glBalance()).isEqualByComparingTo(glOfLeaf(SEP_2));
        assertThat(g.difference()).isEqualByComparingTo("-8000.00");
        assertThat(g.unmatchedLines()).isEmpty();
        assertThat(g.unmatchedBookItems()).singleElement().satisfies(x -> {
            assertThat(x.chequeNo()).isEqualTo("100300");
            assertThat(x.amount()).isEqualByComparingTo("8000.00");
        });
        assertThat(g.unexplained()).isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------ a different drawee account

    @Test
    void aDifferentDraweeAccountIsNeverPairedAutomatically() {
        imports.saveProfile(ei.getId(), draweeProfile());
        ChequeDTO cleared = cheque("20000", "100200", "A", PAYER_A);
        ChequeDTO deposited = cheque("15000", "500600", "B", PAYER_B);
        deposit(SEP_1, cleared, deposited);
        chequeService.clear(cleared.id(), ChequeActionRequest.on(SEP_2));
        importText("""
                Date,Narration,Cheque No,Drawee Account,Debit,Credit,Balance
                02/09/2026,CLG CHQ 100200,100200,0999888777,,"20,000.00","20,000.00"
                02/09/2026,CLG CHQ 500600,500600,0999888777,,"15,000.00","35,000.00"
                """);
        // Number, amount and date all fit; the drawee account does not: no rule pairs them,
        // not the cheque number (rule 1) and not the amount and date (rule 4).
        BankRecDTOs.AutoMatchResult r = matches.autoMatch(ei.getId(), SEP_1, SEP_30);
        assertThat(r.proposed()).isZero();
        assertThat(r.clearSuggested()).isZero();
        BankRecDTOs.Workspace w = ws();
        assertThat(w.matches()).isEmpty();
        assertThat(w.clearSuggestions()).isEmpty();
        // The dialog still lists the cheque (the accountant may know better) but never pre-selects it.
        BankRecDTOs.LineCandidates cand = actions.candidates(stmt("CLG CHQ 500600").id());
        assertThat(cand.clear()).singleElement().satisfies(x -> {
            assertThat(x.id()).isEqualTo(deposited.id());
            assertThat(x.preselected()).isFalse();
            assertThat(x.drawee()).isEqualTo("DIFFERENT");
            assertThat(x.draweeAccountNo()).isEqualTo(PAYER_B);
        });
        assertThat(actions.clearSuggested(ei.getId(), "HIGH", SEP_1, SEP_30).posted()).isZero();
        assertThat(status(deposited)).isEqualTo("DEPOSITED");
    }

    @Test
    void aMaskedStatementNumberIsComparedOnTheDigitsItShows() {
        assertThat(DraweeAccount.compare("XXXXXX2333", PAYER_A)).isEqualTo(DraweeAccount.Verdict.SAME);
        assertThat(DraweeAccount.compare("XXXXXX5666", PAYER_A)).isEqualTo(DraweeAccount.Verdict.DIFFERENT);
        assertThat(DraweeAccount.compare("0111-222-333", "111222333")).isEqualTo(DraweeAccount.Verdict.SAME);
        assertThat(DraweeAccount.compare("XX33", PAYER_A)).isEqualTo(DraweeAccount.Verdict.UNKNOWN);
        assertThat(DraweeAccount.compare(null, PAYER_A)).isEqualTo(DraweeAccount.Verdict.UNKNOWN);
    }

    @Test
    void theNarrationPatternReadsTheDraweeAccountWhenNoColumnCarriesIt() {
        BankRecDTOs.Profile p = new BankRecDTOs.Profile("CSV", null, 1, 2, ",", List.of("dd/MM/yyyy"), Map.of(
                "txnDate", "Date", "description", "Narration", "debit", "Debit", "credit", "Credit", "balance", "Balance"),
                "SPLIT", null, 3, ".", "A/C\\s*([0-9-]+)");
        imports.saveProfile(ei.getId(), p);
        assertThat(imports.profile(ei.getId()).orElseThrow().draweeAccountPattern()).isEqualTo("A/C\\s*([0-9-]+)");
        ChequeDTO a = cheque("20000", "100200", "A", PAYER_A);
        ChequeDTO b = cheque("20000", "100201", "B", PAYER_B);
        deposit(SEP_1, a, b);
        importText("""
                Date,Narration,Debit,Credit,Balance
                02/09/2026,INWARD CLG FROM A/C 0444-555666,,"20,000.00","20,000.00"
                """);
        BankRecDTOs.StatementLine l = stmt("INWARD CLG FROM A/C 0444-555666");
        assertThat(l.draweeAccountNo()).isEqualTo("0444-555666");
        assertThat(l.chequeNo()).isNull();
        // No number on the line: two cheques of that amount, one drawn on the account shown.
        assertThat(ws().clearSuggestions()).singleElement().satisfies(x -> {
            assertThat(x.chequeIds()).containsExactly(b.id());
            assertThat(x.method()).isEqualTo("DRAWEE");
            assertThat(x.confidence()).isEqualTo("MEDIUM");
        });
    }

    // ------------------------------------------------------------------ no drawee column: as before

    @Test
    void withoutADraweeColumnMatchingIsUnchanged() {
        imports.saveProfile(ei.getId(), plainProfile());
        // Drawee accounts on file make no difference when the statement shows none.
        ChequeDTO a = cheque("20000", "100200", "A", PAYER_A);
        ChequeDTO b = cheque("20000", "100200", "B", PAYER_B);
        ChequeDTO c = cheque("15000", "500600", "C", PAYER_A);
        deposit(SEP_1, a, b, c);
        chequeService.clear(a.id(), ChequeActionRequest.on(SEP_2));
        chequeService.clear(b.id(), ChequeActionRequest.on(SEP_2));
        chequeService.clear(c.id(), ChequeActionRequest.on(SEP_2));
        importText("""
                Date,Narration,Cheque No,Drawee Account,Debit,Credit,Balance
                02/09/2026,CLG CHQ 100200 RENTER B,100200,0444-555666,,"20,000.00","20,000.00"
                02/09/2026,CLG CHQ 100200 RENTER A,100200,0111222333,,"20,000.00","40,000.00"
                02/09/2026,CLG CHQ 500600,500600,0999888777,,"15,000.00","55,000.00"
                """);
        assertThat(ws().statementLines()).allSatisfy(l -> assertThat(l.draweeAccountNo()).isNull());
        BankRecDTOs.AutoMatchResult r = matches.autoMatch(ei.getId(), SEP_1, SEP_30);
        // As before changeset 208: the unique number and amount is a HIGH pair (the column's
        // 0999888777 is not read); the two 100200 cheques are ambiguous, so neither is proposed.
        assertThat(r.byMethod()).isEqualTo(Map.of("AUTO_CHEQUE", 1));
        BankRecDTOs.Workspace w = ws();
        assertThat(w.matches()).singleElement().satisfies(m -> {
            assertThat(m.confidence()).isEqualTo("HIGH");
            assertThat(m.statementLineIds()).containsExactly(stmt("CLG CHQ 500600").id());
            assertThat(m.journalLineIds()).containsExactly(crtBankLine(c));
        });
        assertThat(stmt("CLG CHQ 100200 RENTER A").matchId()).isNull();
        assertThat(stmt("CLG CHQ 100200 RENTER B").matchId()).isNull();
    }

    @Test
    void withoutADraweeColumnADepositedChequeIsSuggestedByNumberAndAmount() {
        imports.saveProfile(ei.getId(), plainProfile());
        ChequeDTO a = cheque("20000", "100200", "A", PAYER_A);
        deposit(SEP_1, a);
        importText("""
                Date,Narration,Cheque No,Debit,Credit,Balance
                02/09/2026,CLG CHQ 100200,100200,,"20,000.00","20,000.00"
                """);
        assertThat(ws().clearSuggestions()).singleElement().satisfies(x -> {
            assertThat(x.chequeIds()).containsExactly(a.id());
            assertThat(x.method()).isEqualTo("CHEQUE");
            assertThat(x.confidence()).isEqualTo("HIGH");
        });
        // The dialog's pre-selection is the one it always made: number and amount.
        assertThat(actions.candidates(stmt("CLG CHQ 100200").id()).clear()).singleElement().satisfies(x -> {
            assertThat(x.preselected()).isTrue();
            assertThat(x.drawee()).isNull();
        });
    }

    @Test
    void anAmountOnlySuggestionIsNeverClearedInBulk() {
        imports.saveProfile(ei.getId(), plainProfile());
        ChequeDTO a = cheque("20000", "100200", "A", PAYER_A);
        deposit(SEP_1, a);
        importText("""
                Date,Narration,Cheque No,Debit,Credit,Balance
                02/09/2026,INWARD CLEARING,,,"20,000.00","20,000.00"
                """);
        // No cheque number, no drawee account: the amount alone fits, so it is offered as MEDIUM.
        assertThat(ws().clearSuggestions()).singleElement().satisfies(x -> {
            assertThat(x.chequeIds()).containsExactly(a.id());
            assertThat(x.method()).isEqualTo("AMOUNT");
            assertThat(x.confidence()).isEqualTo("MEDIUM");
        });
        // "Clear all HIGH" leaves it; asking for MEDIUM or LOW in bulk is refused.
        assertThat(actions.clearSuggested(ei.getId(), "HIGH", SEP_1, SEP_30).posted()).isZero();
        for (String conf : List.of("MEDIUM", "medium", "LOW")) {
            assertThatThrownBy(() -> actions.clearSuggested(ei.getId(), conf, SEP_1, SEP_30))
                    .isInstanceOfSatisfying(BusinessRuleViolationException.class, e -> {
                        assertThat(e.getCode()).isEqualTo("bankrec.clearHighOnly");
                        assertThat(e.getArgs()).containsEntry("confidence", conf.toUpperCase(Locale.ROOT));
                    });
        }
        assertThat(status(a)).isEqualTo("DEPOSITED");
        assertThat(jdbc.queryForObject("select count(*) from bank_matches where bank_account_id = ?", Integer.class, ei.getId()))
                .isZero();
    }

    // ------------------------------------------------------------------ tenants

    @Test
    void anotherTenantSeesNoneOfItAndItsChequesAreNeverSuggested() {
        imports.saveProfile(ei.getId(), draweeProfile());
        UUID eiId = ei.getId();
        importText("""
                Date,Narration,Cheque No,Drawee Account,Debit,Credit,Balance
                02/09/2026,CLG CHQ 700800,700800,0111222333,,"9,000.00","9,000.00"
                """);
        UUID lineA = stmt("CLG CHQ 700800").id();

        // Tenant B deposits a cheque of the same number, amount and drawee account.
        LeaseTestFixtures other = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService,
                accountService, propertyAccountService, chargeTypeService).bootstrap().withLeaseServices(leaseService, generation, leasePosting);
        ChequeDTO bCheque = other.postedLease(other.unit(), other.renter(), AUG_1, AUG_1, LocalDate.of(2027, 7, 31),
                List.of(line("RENT", "9000")), 1, "700800").cheques().get(0);
        chequeDetails.updateDetails(bCheque.id(), new ChequeRowInput(null, null, null, null, null, null, null,
                null, null, null, null, null, null, PAYER_A));
        chequeService.depositBatch(new DepositBatchRequest(List.of(bCheque.id()), SEP_1, null, null));
        // B cannot read A's summary, suggestions or post A's clearings.
        assertThatThrownBy(() -> glSummary.summary(eiId, null)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> matches.clearSuggestions(eiId, null, null)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> actions.clearSuggested(eiId, "HIGH", null, null)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> actions.clearCheques(new BankRecDTOs.ClearChequesInput(List.of(lineA), List.of(bCheque.id()))))
                .isInstanceOf(NotFoundException.class);

        // Back in A: B's cheque is never offered for A's line, and A's summary holds only A's figures.
        TenantContextHolder.setTenantId(tenantId);
        fx.asTenantAdmin();
        assertThat(ws().clearSuggestions()).isEmpty();
        assertThat(actions.candidates(lineA).clear()).isEmpty();
        assertThat(actions.clearSuggested(eiId, "HIGH", null, null).posted()).isZero();
        BankRecDTOs.GlSummary g = glSummary.summary(eiId, null);
        assertThat(g.glBalance()).isEqualByComparingTo(glOfLeaf(SEP_30));
        assertThat(g.unmatchedLines()).extracting(BankRecDTOs.RecItem::id).containsExactly(lineA);
        assertThat(jdbc.queryForObject("select status from cheques where id = ?", String.class, bCheque.id())).isEqualTo("DEPOSITED");
    }
}
