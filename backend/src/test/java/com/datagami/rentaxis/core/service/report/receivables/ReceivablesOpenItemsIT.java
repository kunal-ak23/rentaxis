package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.cheque.ReplaceChequeRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TransferLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TransferPreviewDTO;
import com.datagami.rentaxis.api.dto.penalty.PenaltyAssessmentDTO;
import com.datagami.rentaxis.api.dto.penalty.ProposePenaltyRequest;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.RowLockedException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.lease.LeaseTransferService;
import com.datagami.rentaxis.core.service.penalty.PenaltyAssessmentService;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingRequest.Dimensions;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService.ArFilter;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.PenaltyReason;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LaterBusinessDayConfig;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.D;
import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.rows;
import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.total;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which debts the receivables reports treat as open, and from when, on synthetic contracts of 12,000 in four
 * instalments of 3,000 (contract 16 Sep 2026, term from 2 Oct 2026):
 * <ul>
 *   <li>a reversal posted later (a cheque replaced before deposit, a charge taken back) never pulls an older debt
 *       into a recent bucket;</li>
 *   <li>a cheque the user cancels ahead of its date is owed again, but not overdue before that date;</li>
 *   <li>a cheque reversed by a flow that credits the debt some other way (a termination's hand-back, a transfer's
 *       carry, a reversed charge's collection row) is not owed again, so an old bounce keeps its age;</li>
 *   <li>an instalment past its date (and the contract's grace) and not received counts as overdue, as on the Due
 *       list, beside the net due without changing it.</li>
 * </ul>
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest
class ReceivablesOpenItemsIT extends AbstractPostgresIT {

    static final LocalDate CONTRACT = D("2026-09-16");
    static final LocalDate START = D("2026-10-02");
    static final LocalDate END = D("2027-10-01");

    @Autowired ReceivablesReportService service;
    @Autowired ReportLabels labels;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService grid;
    @Autowired LeasePostingService leasePosting;
    @Autowired ChequeService cheques;
    @Autowired PostingService posting;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired JdbcTemplate jdbc;
    @Autowired LeaseTerminationService termination;
    @Autowired LeaseTransferService transfers;
    @Autowired PenaltyAssessmentService penalties;

    LeaseTestFixtures fx;

    @BeforeEach
    void setUp() {
        fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService, accountService,
                propertyAccountService, chargeTypeService).bootstrap().withLeaseServices(leaseService, grid, leasePosting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    /**
     * Review finding 1: 000101 bounced on 2 Oct and is still unpaid; on 10 Jan 000103 (dated 2 Apr) is swapped for new
     * paper before deposit. The swap's reversal re-debits the receivable on 10 Jan and the new paper credits it again;
     * the 3,000 still owed is the October bounce: 90+ days late on 15 Jan, oldest overdue 2 Oct.
     */
    @Test
    void aChequeReplacedBeforeDepositDoesNotMakeAnOldBounceRecent() {
        Contract c = contract("Tenant Replace", "R1", 0, List.of(
                pdc(1, "000101", "2026-10-02"), pdc(2, "000102", "2027-02-02"),
                pdc(3, "000103", "2027-04-02"), pdc(4, "000104", "2027-06-02")));
        ChequeDTO first = c.rows().get(0);
        cheques.deposit(first.id(), ChequeActionRequest.on(first.chequeDate()));
        cheques.bounce(first.id(), new ChequeActionRequest(first.chequeDate(), null, ChequeFailureReason.BOUNCE, null));
        replace(c.rows().get(2).id(), new ReplaceChequeRequest(List.of(new ChequeRowInput(null, null, D("2027-01-10"),
                "000199", D("2027-04-02"), "Emirates NBD", null, null, new BigDecimal("3000"), "Rent 3 (new paper)",
                ChequeMode.PDC).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT)), D("2027-01-10"), "new paper"));

        LocalDate asOf = D("2027-01-15");
        Map<String, String> outstanding = only(service.tenantOutstanding(filter(asOf), "it"));
        assertThat(outstanding).containsEntry("netDue", "3000.00").containsEntry("overdue", "3000.00")
                .containsEntry("oldestOverdue", "2026-10-02");
        Map<String, String> aged = only(service.ageing(filter(asOf), "it"));
        assertThat(aged).containsEntry("d90plus", "3000.00").containsEntry("d1to30", "0.00")
                .containsEntry("current", "0.00").containsEntry("total", "3000.00");

        // A charge posted by mistake on 12 Jan and taken back on 14 Jan changes nothing either.
        UUID jv = posting.post(new PostingRequest(JournalDocType.JV, D("2027-01-12"), "Mistaken charge",
                new Dimensions(c.propertyId(), c.unitId(), c.leaseId(), c.renterId(), null), JournalSourceType.MANUAL,
                null, null, List.of(PostingRequest.dr(AccountRole.RENT_RECEIVABLE, new BigDecimal("500")),
                PostingRequest.cr(AccountRole.OTHER_INCOME, new BigDecimal("500"))))).getId();
        // Before it is taken back it is a real, recent debt.
        assertThat(only(service.ageing(filter(D("2027-01-13")), "it")))
                .containsEntry("d1to30", "500.00").containsEntry("d90plus", "3000.00");
        posting.reverse(jv, D("2027-01-14"), "posted in error");
        assertThat(only(service.ageing(filter(asOf), "it")))
                .containsEntry("d90plus", "3000.00").containsEntry("d1to30", "0.00").containsEntry("total", "3000.00");
        assertThat(only(service.tenantOutstanding(filter(asOf), "it"))).containsEntry("oldestOverdue", "2026-10-02");
    }

    /**
     * Review finding 3: 000203 (dated 2 Apr) and 000204 (dated 2 Jun) are cancelled on 10 Jan; nothing replaces them.
     * Both are owed again, but neither is late before its own date.
     */
    @Test
    void aChequeCancelledAheadOfItsDateIsOwedButNotOverdue() {
        Contract c = contract("Tenant Cancel", "C1", 0, List.of(
                pdc(1, "000201", "2026-10-02"), pdc(2, "000202", "2027-02-02"),
                pdc(3, "000203", "2027-04-02"), pdc(4, "000204", "2027-06-02")));
        ChequeDTO first = c.rows().get(0);
        cheques.deposit(first.id(), ChequeActionRequest.on(first.chequeDate()));
        cheques.clear(first.id(), ChequeActionRequest.on(first.chequeDate()));
        cheques.cancel(c.rows().get(2).id(), ChequeActionRequest.on(D("2027-01-10")));
        cheques.cancel(c.rows().get(3).id(), ChequeActionRequest.on(D("2027-01-10")));

        LocalDate asOf = D("2027-01-15");
        Map<String, String> outstanding = only(service.tenantOutstanding(filter(asOf), "it"));
        assertThat(outstanding).containsEntry("netDue", "6000.00").containsEntry("overdue", "0.00");
        assertThat(outstanding.get("oldestOverdue")).isNull();
        assertThat(only(service.ageing(filter(asOf), "it"))).containsEntry("current", "6000.00")
                .containsEntry("d1to30", "0.00").containsEntry("total", "6000.00");

        // Each falls due on its own date: on 15 Apr 000203 is 13 days late and 000204 still current; 000202 (2 Feb),
        // never deposited, is an instalment past due (72 days).
        Map<String, String> april = only(service.ageing(filter(D("2027-04-15")), "it"));
        assertThat(april).containsEntry("current", "3000.00").containsEntry("d1to30", "3000.00")
                .containsEntry("d61to90", "3000.00").containsEntry("netDue", "6000.00")
                .containsEntry("pastDue", "3000.00").containsEntry("total", "9000.00");
        assertThat(only(service.tenantOutstanding(filter(D("2027-04-15")), "it")))
                .containsEntry("overdue", "6000.00").containsEntry("oldestOverdue", "2027-02-02");
    }

    /**
     * Review finding 2: 000301 (dated 20 Dec) was never deposited and the cash instalment of 5 Jan was never received;
     * the contract has 5 days' grace. Both still sit in the PDC receivable, so the net due stays nil, and each is
     * overdue once its grace has run out (the Due list's rule): the cash one from 11 Jan, not on 10 Jan.
     */
    @Test
    void anInstalmentPastItsDateAndGraceCountsAsOverdueBesideTheNetDue() {
        Contract c = contract("Tenant Late", "L1", 5, List.of(
                pdc(1, "000301", "2026-12-20"),
                new ChequeRowInput(null, 2, CONTRACT, null, D("2027-01-05"), null, null, null, new BigDecimal("3000"),
                        "Rent 2 (cash)", ChequeMode.CASH),
                pdc(3, "000303", "2027-03-02"), pdc(4, "000304", "2027-05-02")));

        // 10 Jan: the cash instalment's grace ends today, so only the cheque is past due (21 days).
        Map<String, String> tenth = only(service.tenantOutstanding(filter(D("2027-01-10")), "it"));
        assertThat(tenth).containsEntry("netDue", "0.00").containsEntry("pdcs", "12000.00")
                .containsEntry("pastDue", "3000.00").containsEntry("overdue", "3000.00")
                .containsEntry("oldestOverdue", "2026-12-20");

        // 11 Jan: the cash instalment is past its grace too (6 days late).
        LocalDate asOf = D("2027-01-11");
        Map<String, String> eleventh = only(service.tenantOutstanding(filter(asOf), "it"));
        assertThat(eleventh).containsEntry("netDue", "0.00").containsEntry("pastDue", "6000.00")
                .containsEntry("overdue", "6000.00").containsEntry("ledgerBalance", "12000.00");
        Map<String, String> aged = only(service.ageing(filter(asOf), "it"));
        assertThat(aged).containsEntry("d1to30", "6000.00").containsEntry("netDue", "0.00")
                .containsEntry("pastDue", "6000.00").containsEntry("total", "6000.00");
        Map<String, String> unit = only(service.unitReceivables(filter(asOf), "it"));
        assertThat(unit).containsEntry("balance", "0.00").containsEntry("pastDue", "6000.00")
                .containsEntry("overdue", "6000.00").containsEntry("pdcs", "12000.00");

        // 8 Feb: 000301 is 50 days late, the cash 34.
        assertThat(only(service.ageing(filter(D("2027-02-08")), "it")))
                .containsEntry("d31to60", "6000.00").containsEntry("total", "6000.00");

        // Received, it is no longer past due; the totals still tie.
        ChequeDTO cash = c.rows().get(1);
        cheques.receive(cash.id(), ChequeActionRequest.on(D("2027-01-12")));
        Map<String, String> after = total(json(service.tenantOutstanding(filter(D("2027-01-12")), "it")));
        assertThat(after).containsEntry("pastDue", "3000.00").containsEntry("pdcs", "9000.00");
        Map<String, String> ageingTotal = total(json(service.ageing(filter(D("2027-01-12")), "it")));
        assertThat(ageingTotal).containsEntry("netDue", after.get("netDue")).containsEntry("pastDue", "3000.00")
                .containsEntry("total", "3000.00");
    }

    /**
     * Round 2, finding 1: 000401 (2 Oct) bounced and is still unpaid; the contract is terminated on 10 Jan and
     * 000402-000404 are handed back. The hand-backs reverse their registrations, but the termination credits the
     * unearned rent instead, so they are not owed again: on 15 Jan the debt is the October bounce (90+, oldest
     * overdue 2 Oct) plus the rent earned to the termination day beyond it, raised by the contract on 16 Sep.
     */
    @Test
    void aTerminationsHandBacksDoNotMakeAnOldBounceCurrent() {
        Contract c = contract("Tenant Ended", "E1", 0, List.of(
                pdc(1, "000401", "2026-10-02"), pdc(2, "000402", "2027-02-02"),
                pdc(3, "000403", "2027-04-02"), pdc(4, "000404", "2027-06-02")));
        bounce(c.rows().get(0));
        // Before the termination the hand-backs are not there yet, and the bounce is already 90+.
        assertThat(only(service.ageing(filter(D("2027-01-09")), "it"))).containsEntry("d90plus", "3000.00")
                .containsEntry("current", "0.00").containsEntry("total", "3000.00");
        termination.terminate(c.leaseId(), new TerminateLeaseRequest(D("2027-01-10"), null, null, "relocating"), null);

        LocalDate asOf = D("2027-01-15");
        Map<String, String> outstanding = only(service.tenantOutstanding(filter(asOf), "it"));
        String netDue = outstanding.get("netDue");
        assertThat(new BigDecimal(netDue)).isGreaterThan(new BigDecimal("3000"));
        assertThat(outstanding).containsEntry("overdue", netDue).containsEntry("oldestOverdue", "2026-09-16");
        assertThat(only(service.ageing(filter(asOf), "it"))).containsEntry("d90plus", netDue)
                .containsEntry("current", "0.00").containsEntry("d1to30", "0.00").containsEntry("total", netDue);
    }

    /**
     * Round 2, finding 1: 000501 (2 Oct) bounced and is still unpaid; on 10 Jan the renter moves to another unit and
     * the rest of the paper goes with them (TRANSFERRED). The receivable carried to the new contract leaves the bounce
     * behind: the old contract still owes 3,000, 90+ days late, and the carry's reversals open nothing on it.
     */
    @Test
    void aTransfersCarriedChequesDoNotMakeAnOldBounceCurrent() {
        Contract a = contract("Tenant Moving", "T1", 0, List.of(
                pdc(1, "000501", "2026-10-02"), pdc(2, "000502", "2027-02-02"),
                pdc(3, "000503", "2027-04-02"), pdc(4, "000504", "2027-06-02")));
        bounce(a.rows().get(0));
        Unit target = fx.createUnit(fx.property(), "T2");
        LocalDate t = D("2027-01-10");
        TransferPreviewDTO preview = transfers.preview(a.leaseId(), t, target.getId(), null);
        UUID b = transfers.draft(a.leaseId(), new TransferLeaseRequest(t, target.getId(), null, null,
                List.of(line("RENT", preview.suggestedRent().toPlainString())), null), leasePosting).getId();
        leasePosting.post(b);

        LocalDate asOf = D("2027-01-15");
        Map<String, String> old = rows(json(service.ageing(filter(asOf), "it"))).stream()
                .filter(r -> r.get("unit") != null && r.get("unit").contains("T1")).findFirst().orElseThrow();
        assertThat(old).containsEntry("d90plus", "3000.00").containsEntry("current", "0.00")
                .containsEntry("d1to30", "0.00").containsEntry("netDue", "3000.00");
        assertThat(only(service.tenantOutstanding(filter(asOf), "it"))).containsEntry("oldestOverdue", "2026-10-02");
    }

    /**
     * Round 2, finding 1: 000601 (2 Oct) bounced and is still unpaid; a returned-cheque fee of 500 is approved on
     * 5 Jan and reversed on 10 Jan, which cancels its collection row. The fee is gone and its collection row is not
     * owed again: on 15 Jan the debt is the October bounce alone, 90+.
     */
    @Test
    void aReversedChargesCancelledCollectionRowIsNotOwedAgain() {
        Contract c = contract("Tenant Fee", "F1", 0, List.of(
                pdc(1, "000601", "2026-10-02"), pdc(2, "000602", "2027-02-02"),
                pdc(3, "000603", "2027-04-02"), pdc(4, "000604", "2027-06-02")));
        ChequeDTO bounced = bounce(c.rows().get(0));
        PenaltyAssessmentDTO fee = penalties.propose(new ProposePenaltyRequest(c.leaseId(), bounced.id(),
                PenaltyReason.CHEQUE_RETURN, new BigDecimal("500"), "Returned cheque fee"), UUID.randomUUID());
        penalties.approve(fee.id(), D("2027-01-05"));
        // While it stands the fee is a recent debt.
        assertThat(only(service.ageing(filter(D("2027-01-08")), "it"))).containsEntry("d1to30", "500.00")
                .containsEntry("d90plus", "3000.00");
        penalties.reverse(fee.id(), D("2027-01-10"), "charged in error");

        LocalDate asOf = D("2027-01-15");
        assertThat(only(service.ageing(filter(asOf), "it"))).containsEntry("d90plus", "3000.00")
                .containsEntry("d1to30", "0.00").containsEntry("current", "0.00").containsEntry("total", "3000.00");
        assertThat(only(service.tenantOutstanding(filter(asOf), "it"))).containsEntry("netDue", "3000.00")
                .containsEntry("pastDue", "0.00").containsEntry("oldestOverdue", "2026-10-02");
    }

    /**
     * Round 2, finding 1: reversals either side of the report day. A charge raised on 12 Jan and taken back on
     * 20 Jan is open on 15 Jan and gone on 20 Jan; 000703, cancelled on 20 Jan, is still uncleared paper on 15 Jan
     * and owed again (not overdue, dated 2 Apr) from 20 Jan.
     */
    @Test
    void aReversalPairStraddlingTheReportDayCountsOnlyFromItsOwnDay() {
        Contract c = contract("Tenant Straddle", "S1", 0, List.of(
                pdc(1, "000701", "2026-10-02"), pdc(2, "000702", "2027-02-02"),
                pdc(3, "000703", "2027-04-02"), pdc(4, "000704", "2027-06-02")));
        bounce(c.rows().get(0));
        UUID jv = posting.post(new PostingRequest(JournalDocType.JV, D("2027-01-12"), "Charge",
                new Dimensions(c.propertyId(), c.unitId(), c.leaseId(), c.renterId(), null), JournalSourceType.MANUAL,
                null, null, List.of(PostingRequest.dr(AccountRole.RENT_RECEIVABLE, new BigDecimal("500")),
                PostingRequest.cr(AccountRole.OTHER_INCOME, new BigDecimal("500"))))).getId();
        posting.reverse(jv, D("2027-01-20"), "taken back");
        cheques.cancel(c.rows().get(2).id(), ChequeActionRequest.on(D("2027-01-20")));

        Map<String, String> before = only(service.ageing(filter(D("2027-01-15")), "it"));
        assertThat(before).containsEntry("d1to30", "500.00").containsEntry("d90plus", "3000.00")
                .containsEntry("current", "0.00").containsEntry("total", "3500.00");
        assertThat(only(service.tenantOutstanding(filter(D("2027-01-15")), "it"))).containsEntry("pdcs", "9000.00");

        Map<String, String> after = only(service.ageing(filter(D("2027-01-20")), "it"));
        assertThat(after).containsEntry("d1to30", "0.00").containsEntry("d90plus", "3000.00")
                .containsEntry("current", "3000.00").containsEntry("total", "6000.00");
        assertThat(only(service.tenantOutstanding(filter(D("2027-01-20")), "it"))).containsEntry("pdcs", "6000.00")
                .containsEntry("oldestOverdue", "2026-10-02");
    }

    /**
     * Round 2, finding 2: the row's own renter is not the contract's. {@code cheques.renter_id} is NOT NULL (changeset
     * 83), so the case is a row stamped with someone else (an assignment moves only the rows stamped with the old
     * renter). Its instalment past due still lands on the contract's renter, in one row, not on a row of its own.
     */
    @Test
    void anInstalmentPastDueCountsForTheContractsRenterNotTheRowsStamp() {
        Contract c = contract("Tenant Old Row", "N1", 0, List.of(
                pdc(1, "000801", "2026-12-20"), pdc(2, "000802", "2027-02-02"),
                pdc(3, "000803", "2027-04-02"), pdc(4, "000804", "2027-06-02")));
        Renter other = fx.createRenter("Someone Else");
        jdbc.update("update cheques set renter_id = ? where id = ?", other.getId(), c.rows().get(0).id());

        Map<String, String> outstanding = only(service.tenantOutstanding(filter(D("2027-01-15")), "it"));
        assertThat(outstanding).containsEntry("pastDue", "3000.00").containsEntry("overdue", "3000.00")
                .containsEntry("oldestOverdue", "2026-12-20");
        assertThat(only(service.ageing(filter(D("2027-01-15")), "it"))).containsEntry("pastDue", "3000.00")
                .containsEntry("d1to30", "3000.00");
    }

    // ------------------------------------------------------------------ helpers

    private ChequeDTO bounce(ChequeDTO row) {
        cheques.deposit(row.id(), ChequeActionRequest.on(row.chequeDate()));
        cheques.bounce(row.id(), new ChequeActionRequest(row.chequeDate(), null, ChequeFailureReason.BOUNCE, null));
        return row;
    }

    record Contract(UUID leaseId, UUID renterId, UUID unitId, UUID propertyId, List<ChequeDTO> rows) {}

    private Contract contract(String tenant, String unitNumber, int graceDays, List<ChequeRowInput> rows) {
        Renter renter = fx.createRenter(tenant);
        Unit unit = fx.createUnit(fx.property(), unitNumber);
        UUID lease = fx.draftLease(unit, renter, CONTRACT, START, END, List.of(line("RENT", "12000")));
        jdbc.update("update leases set grace_period_days = ? where id = ?", graceDays, lease);
        grid.saveRows(lease, rows);
        leasePosting.post(lease);
        return new Contract(lease, renter.getId(), unit.getId(), fx.property().getId(), grid.list(lease));
    }

    private void replace(UUID chequeId, ReplaceChequeRequest request) {
        // Posting starts the signed-contract job, which holds the contract's row for a moment; replace locks it NOWAIT.
        for (int attempt = 1; ; attempt++) {
            try {
                cheques.replace(chequeId, request);
                return;
            } catch (RowLockedException e) {
                if (attempt == 20) throw e;
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ie);
                }
            }
        }
    }

    private Map<String, String> only(ReportSheet sheet) {
        List<Map<String, String>> rows = rows(json(sheet));
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    private ReportGridDTO json(ReportSheet s) {
        return s.json(labels, 0, 10_000);
    }

    private static ArFilter filter(LocalDate asOf) {
        return new ArFilter(asOf, null, false, "en");
    }

    private static ChequeRowInput pdc(int seq, String number, String chequeDate) {
        return new ChequeRowInput(null, seq, CONTRACT, number, D(chequeDate), "Emirates NBD", null, null,
                new BigDecimal("3000"), "Rent " + seq, ChequeMode.PDC).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT);
    }
}
