package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.cheque.ReplaceChequeRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.RowLockedException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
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
 *   <li>a cheque cancelled or returned to the tenant ahead of its date is owed again, but not overdue before that
 *       date;</li>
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
                ChequeMode.PDC)), D("2027-01-10"), "new paper"));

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
     * Review finding 3: 000203 (dated 2 Apr) is cancelled and 000204 (dated 2 Jun) handed back to the tenant on 10 Jan;
     * nothing replaces them. Both are owed again, but neither is late before its own date.
     */
    @Test
    void aChequeCancelledOrReturnedAheadOfItsDateIsOwedButNotOverdue() {
        Contract c = contract("Tenant Cancel", "C1", 0, List.of(
                pdc(1, "000201", "2026-10-02"), pdc(2, "000202", "2027-02-02"),
                pdc(3, "000203", "2027-04-02"), pdc(4, "000204", "2027-06-02")));
        ChequeDTO first = c.rows().get(0);
        cheques.deposit(first.id(), ChequeActionRequest.on(first.chequeDate()));
        cheques.clear(first.id(), ChequeActionRequest.on(first.chequeDate()));
        cheques.cancel(c.rows().get(2).id(), ChequeActionRequest.on(D("2027-01-10")));
        cheques.returnToTenant(c.rows().get(3).id(), D("2027-01-10"), "handed back");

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

    // ------------------------------------------------------------------ helpers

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
                new BigDecimal("3000"), "Rent " + seq, ChequeMode.PDC);
    }
}
