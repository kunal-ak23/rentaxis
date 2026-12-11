package com.datagami.rentaxis.core.service.report.revenue;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest;
import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TransferLeaseRequest;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.lease.LeaseTransferService;
import com.datagami.rentaxis.core.service.lease.HoldoverService;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.ReportSheet;
import com.datagami.rentaxis.core.service.report.revenue.RevenueRecognitionReportService.Filter;
import com.datagami.rentaxis.core.service.report.revenue.RevenueRecognitionReportService.TieOut;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Revenue recognition reconciliation on real postings (synthetic data only).
 *
 * <p>Two buildings: GLA (the fixture's) and TWR. Every rent is chosen so the day rate is a round figure, so each
 * month's recognition is checkable by hand (spec §8: rent ÷ term days, × the month's days):</p>
 * <ul>
 *   <li>GLA 101, Tenant Steady: 36,500 for 2026 (100 a day), plus a parking fee (a fee, not rent: never counted);</li>
 *   <li>GLA 102, Tenant Renew: 36,500 for 2025 (100 a day), fully recognised, then renewed under a new contract
 *       number at 43,800 for 2026 (120 a day);</li>
 *   <li>GLA 103, Tenant Extend: 18,100 for Jan–Jun 2026 (181 days, 100 a day), extended to 30 Sep by 9,200 (92 days,
 *       100 a day);</li>
 *   <li>GLA 104 → TWR 203, Tenant Move: 36,500 for 2026 (100 a day), moved on 31 Mar (unit transfer) to a new
 *       contract of 27,500 for 1 Apr – 31 Dec (275 days, 100 a day);</li>
 *   <li>TWR 201, Tenant Early: 73,000 for 2026 (200 a day), terminated on 15 Apr;</li>
 *   <li>TWR 202, Tenant Later: 36,500 for 1 Jul 2026 – 30 Jun 2027 (100 a day), posted in March: not started.</li>
 * </ul>
 * Recognition is run to 31 Mar, the termination and transfer done, then run to 30 Apr.
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest
class RevenueRecognitionReportIT extends AbstractPostgresIT {

    static final LocalDate APR_1 = D("2026-04-01");
    static final LocalDate APR_30 = D("2026-04-30");
    /** "Today" for the expected column: long after every period here, so it never caps one. */
    static final LocalDate LATER = D("2031-01-01");

    @Autowired RevenueRecognitionReportService service;
    @Autowired ReportLabels labels;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService grid;
    @Autowired LeasePostingService leasePosting;
    @Autowired LeaseRenewalService renewal;
    @Autowired LeaseTerminationService termination;
    @Autowired LeaseTransferService transfers;
    @Autowired RecognitionService recognition;
    @Autowired ChequeService cheques;
    @Autowired PostingService postingService;
    @Autowired AccountResolver resolver;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;
    @Autowired TransactionTemplate tx;
    @Autowired com.datagami.rentaxis.core.service.LeaseExpirationJob expiry;
    @Autowired com.datagami.rentaxis.core.service.lease.HoldoverService holdover;
    @Autowired JdbcTemplate jdbc;

    LeaseTestFixtures fx;
    Property gla;
    Property twr;
    UUID steady;
    UUID oldRenew;
    UUID renewed;
    UUID extended;
    UUID moveA;
    UUID moveB;
    UUID early;
    UUID later;

    @BeforeEach
    void setUp() {
        fx = fixtures().bootstrap().withLeaseServices(leaseService, grid, leasePosting);
        gla = fx.property();
        twr = fx.createProperty("TWR");
        // The report sorts by building name; the fixture's names end in a random suffix, so pin the order here.
        jdbc.update("update properties set name_en = 'A ' || name_en where id = ?", gla.getId());
        gla.setNameEn("A " + gla.getNameEn());
        jdbc.update("update properties set name_en = 'B ' || name_en where id = ?", twr.getId());
        twr.setNameEn("B " + twr.getNameEn());

        steady = posted(fx.unit(), "Tenant Steady", "2025-12-20", "2026-01-01", "2026-12-31",
                List.of(line("RENT", "36500"), line("PARKING_FEE", "1200")), 4);

        Unit u102 = fx.createUnit(gla, "102");
        Renter renewer = fx.createRenter("Tenant Renew");
        oldRenew = postedOn(u102, renewer, "2024-12-20", "2025-01-01", "2025-12-31", List.of(line("RENT", "36500")), 4);
        recognition.runTo(D("2025-12-31"), false);
        LeaseDTO successor = renewal.renew(oldRenew, new RenewLeaseRequest(D("2025-12-15"), D("2026-01-01"),
                D("2026-12-31"), List.of(line("RENT", "43800")), false));
        renewed = successor.getId();
        fx.generateGrid(renewed, 4, D("2026-01-01"));
        leasePosting.post(renewed);

        extended = posted(fx.createUnit(gla, "103"), "Tenant Extend", "2025-12-20", "2026-01-01", "2026-06-30",
                List.of(line("RENT", "18100")), 2);
        renewal.extend(extended, new ExtendLeaseRequest(D("2026-09-30"), D("2026-03-15"),
                List.of(new LeaseLineInput(null, "RENT", new BigDecimal("9200"), BigDecimal.ZERO, null, null, null,
                        null, null)),
                List.of(LeaseTestFixtures.chequeRow("9200", D("2026-07-01")))));

        moveA = posted(fx.createUnit(gla, "104"), "Tenant Move", "2025-12-20", "2026-01-01", "2026-12-31",
                List.of(line("RENT", "36500")), 4);
        ChequeDTO jan = grid.list(moveA).get(0);
        cheques.deposit(jan.id(), ChequeActionRequest.on(jan.chequeDate()));
        cheques.clear(jan.id(), ChequeActionRequest.on(jan.chequeDate()));

        early = posted(fx.createUnit(twr, "201"), "Tenant Early", "2025-12-20", "2026-01-01", "2026-12-31",
                List.of(line("RENT", "73000")), 4);
        later = posted(fx.createUnit(twr, "202"), "Tenant Later", "2026-03-01", "2026-07-01", "2027-06-30",
                List.of(line("RENT", "36500")), 4);

        recognition.runTo(D("2026-03-31"), false);
        termination.terminate(early, new TerminateLeaseRequest(D("2026-04-15"), null, null, null), null);
        Unit u203 = fx.createUnit(twr, "203");
        moveB = transfers.draft(moveA, new TransferLeaseRequest(D("2026-03-31"), u203.getId(), null, null,
                List.of(line("RENT", "27500")), null), leasePosting).getId();
        leasePosting.post(moveB);
        recognition.runTo(APR_30, false);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ the month

    @Test
    void eachContractShowsWhatTheLedgerRecognisedAndDeferredForApril() {
        ReportGridDTO g = json(sheet(APR_1, APR_30, null, null));
        Map<UUID, Map<String, String>> byLease = byLease(g);

        assertThat(byLease.get(steady)).containsEntry("tenant", "Tenant Steady").containsEntry("unit", "101")
                .containsEntry("termStart", "2026-01-01").containsEntry("termEnd", "2026-12-31")
                .containsEntry("contractRent", "36500.00")
                .containsEntry("recognisedBefore", "9000.00").containsEntry("recognisedInPeriod", "3000.00")
                .containsEntry("recognisedToDate", "12000.00").containsEntry("deferred", "24500.00")
                .containsEntry("expected", "12000.00").containsEntry("difference", "0.00")
                .containsEntry("check", "OK").containsEntry("status", "Active");
        assertThat(byLease.get(steady).get("building")).startsWith(gla.getNameEn());

        // Renewed: the new contract runs at 120 a day; the old one was recognised in full in 2025 and is not listed.
        assertThat(byLease.get(renewed)).containsEntry("recognisedBefore", "10800.00")
                .containsEntry("recognisedInPeriod", "3600.00").containsEntry("deferred", "29400.00")
                .containsEntry("expected", "14400.00").containsEntry("check", "OK");
        assertThat(byLease).doesNotContainKey(oldRenew);
        assertThat(byLease.get(renewed).get("contract")).isNotEqualTo(contractOf(oldRenew));

        // Extension: the second segment does not start until July; the deferral holds both.
        assertThat(byLease.get(extended)).containsEntry("recognisedBefore", "9000.00")
                .containsEntry("recognisedInPeriod", "3000.00").containsEntry("deferred", "15300.00")
                .containsEntry("expected", "12000.00").containsEntry("check", "OK");

        // Terminated on 15 Apr: earned to that day (105 days × 200), the unearned rest reversed, nothing deferred.
        assertThat(byLease.get(early)).containsEntry("recognisedBefore", "18000.00")
                .containsEntry("recognisedInPeriod", "3000.00").containsEntry("recognisedToDate", "21000.00")
                .containsEntry("deferred", "0.00").containsEntry("expected", "21000.00")
                .containsEntry("check", "OK").containsEntry("status", "Terminated 15/04/2026");

        // Unit transfer: A ended on 31 Mar with nothing left (not listed in April); B earns from 1 Apr.
        assertThat(byLease).doesNotContainKey(moveA);
        assertThat(byLease.get(moveB)).containsEntry("unit", "203").containsEntry("recognisedBefore", "0.00")
                .containsEntry("recognisedInPeriod", "3000.00").containsEntry("deferred", "24500.00")
                .containsEntry("expected", "3000.00").containsEntry("check", "OK");

        // Not started: all of it still deferred, nothing expected.
        assertThat(byLease.get(later)).containsEntry("recognisedToDate", "0.00").containsEntry("deferred", "36500.00")
                .containsEntry("expected", "0.00").containsEntry("check", "OK").containsEntry("status", "Not started");

        assertThat(byLease).hasSize(6);
        assertThat(total(g)).containsEntry("recognisedInPeriod", "15600.00").containsEntry("deferred", "130200.00")
                .containsEntry("difference", "0.00");
    }

    /** The acceptance: the totals are the general ledger's own figures, for the whole book and for one building. */
    @Test
    void totalsTieToTheGeneralLedger() {
        TieOut all = service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER);
        assertThat(all.recognisedInPeriod()).isEqualByComparingTo("15600.00");
        assertThat(all.glIncomeInPeriod()).isEqualByComparingTo(rentalIncomeMovement(APR_1, APR_30, null));
        assertThat(all.incomeTies()).isTrue();
        assertThat(all.deferredAtEnd()).isEqualByComparingTo("130200.00");
        assertThat(all.glDeferredAtEnd()).isEqualByComparingTo(advanceRentBalance(APR_30, null));
        assertThat(all.deferredTies()).isTrue();
        assertThat(all.flagged()).isZero();
        assertThat(all.contracts()).isEqualTo(6);

        TieOut towers = service.tieOut(new Filter(APR_1, APR_30, twr.getId(), null, "en"), LATER);
        assertThat(towers.recognisedInPeriod()).isEqualByComparingTo("6000.00");
        assertThat(towers.glIncomeInPeriod()).isEqualByComparingTo(rentalIncomeMovement(APR_1, APR_30, twr.getId()));
        assertThat(towers.deferredAtEnd()).isEqualByComparingTo("61000.00");
        assertThat(towers.glDeferredAtEnd()).isEqualByComparingTo(advanceRentBalance(APR_30, twr.getId()));
        assertThat(towers.incomeTies()).isTrue();
        assertThat(towers.deferredTies()).isTrue();
        assertThat(byLease(json(sheet(APR_1, APR_30, twr.getId(), null)))).containsOnlyKeys(early, moveB, later);

        // The tie holds on every month-end of the year so far, and over a quarter.
        for (String[] p : List.of(new String[]{"2026-01-01", "2026-01-31"}, new String[]{"2026-03-01", "2026-03-31"},
                new String[]{"2026-01-01", "2026-04-30"}, new String[]{"2025-12-01", "2025-12-31"})) {
            TieOut t = service.tieOut(new Filter(D(p[0]), D(p[1]), null, null, "en"), LATER);
            assertThat(t.incomeTies()).as("income %s..%s", p[0], p[1]).isTrue();
            assertThat(t.deferredTies()).as("deferred %s..%s", p[0], p[1]).isTrue();
            assertThat(t.glIncomeInPeriod()).isEqualByComparingTo(rentalIncomeMovement(D(p[0]), D(p[1]), null));
        }
        // Not a vacuous tie: the ledger carries rent in the month.
        assertThat(rentalIncomeMovement(APR_1, APR_30, null)).isEqualByComparingTo("15600.00");
    }

    @Test
    void theRenewedAndTransferredContractsShowInTheirOwnMonths() {
        Map<UUID, Map<String, String>> dec = byLease(json(sheet(D("2025-12-01"), D("2025-12-31"), null, null)));
        assertThat(dec.get(oldRenew)).containsEntry("recognisedInPeriod", "3100.00")
                .containsEntry("recognisedToDate", "36500.00").containsEntry("deferred", "0.00")
                .containsEntry("expected", "36500.00").containsEntry("status", "Renewed");

        Map<UUID, Map<String, String>> march = byLease(json(sheet(D("2026-03-01"), D("2026-03-31"), null, null)));
        assertThat(march.get(moveA)).containsEntry("recognisedInPeriod", "3100.00")
                .containsEntry("recognisedToDate", "9000.00").containsEntry("deferred", "0.00")
                .containsEntry("expected", "9000.00").containsEntry("check", "OK");
    }

    // ------------------------------------------------------------------ the check column

    @Test
    void aMonthTheRunHasNotPostedIsFlaggedBehindUntilItIs() {
        LocalDate may1 = D("2026-05-01");
        LocalDate may31 = D("2026-05-31");
        Map<UUID, Map<String, String>> before = byLease(json(sheet(may1, may31, null, null)));
        assertThat(before.get(steady)).containsEntry("recognisedInPeriod", "0.00").containsEntry("expected", "15100.00")
                .containsEntry("difference", "-3100.00").containsEntry("check", "Behind");
        TieOut t = service.tieOut(new Filter(may1, may31, null, null, "en"), LATER);
        assertThat(t.flagged()).isEqualTo(4);        // steady, renewed, extended, B; not the terminated one, not started
        assertThat(t.incomeTies()).isTrue();          // the books and the report agree: nothing was posted

        // While May is still running nobody owes its recognition: today caps the expectation.
        Map<UUID, Map<String, String>> midMay = byLease(json(service.sheet(new Filter(may1, may31, null, null, "en"),
                "it", D("2026-05-20"))));
        assertThat(midMay.get(steady)).containsEntry("expected", "12000.00").containsEntry("check", "OK");

        recognition.runTo(may31, false);
        Map<UUID, Map<String, String>> after = byLease(json(sheet(may1, may31, null, null)));
        assertThat(after.get(steady)).containsEntry("recognisedInPeriod", "3100.00").containsEntry("check", "OK");
        assertThat(service.tieOut(new Filter(may1, may31, null, null, "en"), LATER).flagged()).isZero();
    }

    /**
     * A journal on the contract to a rental-income leaf is not the recognition engine's: it shows as other income,
     * outside the per-day check (the row stays OK), and inside the GL tie-out (still tied). One on no contract breaks
     * the tie.
     */
    @Test
    void anAdjustmentOnTheContractIsOtherIncomeAndOneOffTheContractBreaksTheTies() {
        UUID income = tx.execute(s -> resolver.resolve(AccountRole.RENTAL_INCOME, gla.getId()).getId());
        UUID receivable = tx.execute(s -> resolver.resolve(AccountRole.RENT_RECEIVABLE, gla.getId()).getId());
        // A journal crediting rental income on Tenant Steady's contract: the books now say more than the per-day rule.
        postingService.post(new PostingRequest(JournalDocType.JV, D("2026-04-20"), "TEST extra rent",
                new PostingRequest.Dimensions(gla.getId(), fx.unit().getId(), steady, null, null),
                JournalSourceType.MANUAL, null, null,
                List.of(PostingRequest.dr(receivable, new BigDecimal("250")),
                        PostingRequest.cr(income, new BigDecimal("250")))));
        Map<String, String> row = byLease(json(sheet(APR_1, APR_30, null, null))).get(steady);
        assertThat(row).containsEntry("recognisedInPeriod", "3000.00").containsEntry("otherIncome", "250.00")
                .containsEntry("recognisedToDate", "12000.00").containsEntry("difference", "0.00")
                .containsEntry("check", "OK");
        TieOut withJv = service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER);
        assertThat(withJv.incomeTies()).isTrue();
        assertThat(withJv.flagged()).isZero();
        assertThat(withJv.recognisedInPeriod()).isEqualByComparingTo("15600.00");
        assertThat(withJv.otherIncomeInPeriod()).isEqualByComparingTo("250.00");
        assertThat(withJv.incomeInPeriod()).isEqualByComparingTo("15850.00")
                .isEqualByComparingTo(withJv.glIncomeInPeriod());

        // Rental income credited on no contract at all: the GL has it, no row does, and the page says so.
        postingService.post(new PostingRequest(JournalDocType.JV, D("2026-04-21"), "TEST unassigned rent",
                PostingRequest.Dimensions.ofProperty(gla.getId()), JournalSourceType.MANUAL, null, null,
                List.of(PostingRequest.dr(receivable, new BigDecimal("40")),
                        PostingRequest.cr(income, new BigDecimal("40")))));
        TieOut t = service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER);
        assertThat(t.incomeTies()).isFalse();
        assertThat(t.incomeDifference()).isEqualByComparingTo("-40.00");
        assertThat(t.deferredTies()).isTrue();
        assertThat(xlsxTitle(sheet(APR_1, APR_30, null, null)))
                .contains("Ties to GL: no, difference -40.00").contains("Ties to GL: yes");

        // Advance rent credited on no contract: the deferred balance no longer ties either.
        UUID advance = tx.execute(s -> resolver.resolve(AccountRole.ADVANCE_RENT, gla.getId()).getId());
        postingService.post(new PostingRequest(JournalDocType.JV, D("2026-04-22"), "TEST unassigned advance",
                PostingRequest.Dimensions.ofProperty(gla.getId()), JournalSourceType.MANUAL, null, null,
                List.of(PostingRequest.dr(receivable, new BigDecimal("60")),
                        PostingRequest.cr(advance, new BigDecimal("60")))));
        TieOut d = service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER);
        assertThat(d.deferredTies()).isFalse();
        assertThat(d.deferredDifference()).isEqualByComparingTo("-60.00");
        assertThat(d.glDeferredAtEnd().subtract(d.deferredAtEnd())).isEqualByComparingTo("60.00");
        assertThat(xlsxTitle(sheet(APR_1, APR_30, null, null))).contains("Ties to GL: no, difference -60.00");
    }

    // ------------------------------------------------------------------ filters, isolation, scope

    @Test
    void aContractSearchNarrowsTheRowsAndSetsTheTieAside() {
        Map<UUID, Map<String, String>> rows = byLease(json(sheet(APR_1, APR_30, null, "tenant early")));
        assertThat(rows).containsOnlyKeys(early);
        assertThat(byLease(json(sheet(APR_1, APR_30, null, contractOf(renewed))))).containsOnlyKeys(renewed);
        assertThat(byLease(json(sheet(APR_1, APR_30, null, "202")))).containsOnlyKeys(later);
        assertThat(service.tieOut(new Filter(APR_1, APR_30, null, "early", "en"), LATER).applicable()).isFalse();
    }

    @Test
    void anotherOrganisationsContractsAndLedgerNeverAppear() {
        UUID ours = fx.tenantId();
        TieOut before = service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER);

        LeaseTestFixtures other = fixtures().bootstrap().withLeaseServices(leaseService, grid, leasePosting);
        Renter stranger = other.createRenter("Other Org Tenant");
        UUID foreign = other.draftLease(other.unit(), stranger, D("2025-12-20"), D("2026-01-01"), D("2026-12-31"),
                List.of(line("RENT", "36500")));
        other.generateGrid(foreign, 1, D("2026-01-01"));
        leasePosting.post(foreign);
        recognition.runTo(APR_30, false);
        UUID foreignProperty = other.property().getId();

        TenantContextHolder.setTenantId(ours);
        ReportGridDTO g = json(sheet(APR_1, APR_30, null, null));
        assertThat(byLease(g)).doesNotContainKey(foreign).hasSize(6);
        assertThat(texts(g)).noneMatch(s -> s.contains("Other Org") || s.contains(other.propertyName()));
        TieOut after = service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER);
        assertThat(after.glIncomeInPeriod()).isEqualByComparingTo(before.glIncomeInPeriod());
        assertThat(after.glDeferredAtEnd()).isEqualByComparingTo(before.glDeferredAtEnd());
        assertThat(after.buildings()).isEqualTo(before.buildings());
        assertThat(after.buildings()).extracting(RevenueRecognitionReportService.BuildingTie::propertyId)
                .containsExactly(gla.getId(), twr.getId());
        assertThat(byLease(json(sheet(APR_1, APR_30, null, "Other Org")))).isEmpty();
        assertThatThrownBy(() -> sheet(APR_1, APR_30, foreignProperty, null)).isInstanceOf(NotFoundException.class);

        TenantContextHolder.setTenantId(other.tenantId());
        assertThat(byLease(json(sheet(APR_1, APR_30, null, null)))).containsOnlyKeys(foreign);
        TenantContextHolder.setTenantId(ours);
    }

    /** The page is for finance roles; a property manager who reached the service would see their buildings only. */
    @Test
    void aPropertyManagerIsNarrowedToTheirBuildings() {
        asPropertyManagerFor(twr.getId());
        assertThat(byLease(json(sheet(APR_1, APR_30, null, null)))).containsOnlyKeys(early, moveB, later);
        TieOut t = service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER);
        assertThat(t.recognisedInPeriod()).isEqualByComparingTo("6000.00");
        assertThat(t.incomeTies()).isTrue();
        assertThat(t.deferredTies()).isTrue();
        assertThatThrownBy(() -> sheet(APR_1, APR_30, gla.getId(), null)).isInstanceOf(NotFoundException.class);
    }

    // ------------------------------------------------------------------ the accountant's sheet: days, type, year

    /**
     * The accountant's day columns on April: a contract that started before the period, a terminated one and one not
     * yet started. The RRA is the day rate × the days after the period end, as the accountant's sheet computes it.
     */
    @Test
    void dayCountsForAContractStartedBeforeThePeriodATerminatedOneAndOneNotStarted() {
        jdbc.update("update units set type = 'OFFICE' where id = (select unit_id from leases where id = ?)", later);
        Map<UUID, Map<String, String>> rows = byLease(json(sheet(APR_1, APR_30, null, null)));

        // Started 1 Jan, before the period: 365 days, 30 of them in April, 245 after it (1 May – 31 Dec).
        assertThat(rows.get(steady)).containsEntry("termDays", "365").containsEntry("periodDays", "30")
                .containsEntry("rraDays", "245").containsEntry("deferred", "24500.00")
                .containsEntry("leaseType", "Residential").containsEntry("unitType", "1 BHK");
        assertThat(new BigDecimal(rows.get(steady).get("deferred")))
                .isEqualByComparingTo(new BigDecimal("100").multiply(new BigDecimal(rows.get(steady).get("rraDays"))));

        // Terminated on 15 Apr: the term stays 365 days (the day rate's divisor), the period has 15 of them and
        // nothing runs after it, so no RRA.
        assertThat(rows.get(early)).containsEntry("termDays", "365").containsEntry("periodDays", "15")
                .containsEntry("rraDays", "0").containsEntry("deferred", "0.00")
                .containsEntry("recognisedInPeriod", "3000.00");

        // Not started: no day in April, every day after it.
        assertThat(rows.get(later)).containsEntry("termDays", "365").containsEntry("periodDays", "0")
                .containsEntry("rraDays", "365").containsEntry("deferred", "36500.00")
                .containsEntry("leaseType", "Commercial").containsEntry("unitType", "Office");
    }

    /**
     * The calendar-year preset (1 Jan – 31 Dec) with the year recognised: a contract straddling the year end shows the
     * accountant's split (184 revenue days in 2026, 181 RRA days in 2027), its revenue and RRA are the day rate × those
     * days, and both totals tie to the general ledger.
     */
    @Test
    void aCalendarYearSplitsAContractStraddlingTheYearEndAndTies() {
        recognition.runTo(D("2026-12-31"), false);
        LocalDate jan1 = D("2026-01-01");
        LocalDate dec31 = D("2026-12-31");
        Map<UUID, Map<String, String>> rows = byLease(json(sheet(jan1, dec31, null, null)));

        assertThat(rows.get(later)).containsEntry("termStart", "2026-07-01").containsEntry("termEnd", "2027-06-30")
                .containsEntry("termDays", "365").containsEntry("periodDays", "184")
                .containsEntry("recognisedInPeriod", "18400.00").containsEntry("rraDays", "181")
                .containsEntry("deferred", "18100.00").containsEntry("check", "OK");
        assertThat(rows.get(steady)).containsEntry("periodDays", "365").containsEntry("recognisedInPeriod", "36500.00")
                .containsEntry("rraDays", "0").containsEntry("deferred", "0.00");
        assertThat(rows.get(early)).containsEntry("periodDays", "105").containsEntry("recognisedInPeriod", "21000.00")
                .containsEntry("rraDays", "0").containsEntry("status", "Terminated 15/04/2026");
        // The contract that ran out with 2025 is not in 2026: it started before the year and nothing of it is left.
        assertThat(rows).doesNotContainKey(oldRenew);

        TieOut year = service.tieOut(new Filter(jan1, dec31, null, null, "en"), LATER);
        assertThat(year.incomeTies()).isTrue();
        assertThat(year.deferredTies()).isTrue();
        assertThat(year.glIncomeInPeriod()).isEqualByComparingTo(rentalIncomeMovement(jan1, dec31, null));
        assertThat(year.glDeferredAtEnd()).isEqualByComparingTo(advanceRentBalance(dec31, null));
        assertThat(year.deferredAtEnd()).isEqualByComparingTo("18100.00");      // only the straddling contract
        assertThat(year.flagged()).isZero();
        assertThat(xlsxTitle(sheet(jan1, dec31, null, null))).contains("01/01/2026", "31/12/2026",
                "RRA (rent received in advance) at period end vs advance rent in the GL: Ties to GL: yes (GL 18,100.00)");
    }

    /**
     * Grouped by building (a building has no landlord company in the model; the organisation is the company): a band
     * and a Sub Total per building, each band carrying the building's own two tie-outs, which add up to the whole
     * book's. A journal on one building without a contract breaks that building's tie only.
     */
    @Test
    void groupedByBuildingEachBuildingHasItsSubTotalAndItsOwnTieOuts() {
        ReportSheet grouped = service.sheet(new Filter(APR_1, APR_30, null, null, "en", "building"), "it", LATER);
        ReportGridDTO g = json(grouped);
        List<ReportGridDTO.Item> bands = g.items().stream().filter(i -> i.type().equals("band")).toList();
        assertThat(bands).hasSize(2);
        assertThat(bands.get(0).label()).startsWith(gla.getNameEn())
                .contains("revenue: Ties to GL: yes (GL 9,600.00)", "RRA: Ties to GL: yes (GL 69,200.00)");
        assertThat(bands.get(1).label()).startsWith(twr.getNameEn())
                .contains("revenue: Ties to GL: yes (GL 6,000.00)", "RRA: Ties to GL: yes (GL 61,000.00)");
        List<ReportGridDTO.Item> subs = g.items().stream().filter(i -> i.type().equals("subtotal")).toList();
        assertThat(subs).hasSize(2);
        assertThat(subs.get(0).cells()).containsEntry("recognisedInPeriod", "9600.00").containsEntry("deferred", "69200.00");
        assertThat(subs.get(1).cells()).containsEntry("recognisedInPeriod", "6000.00").containsEntry("deferred", "61000.00");
        assertThat(total(g)).containsEntry("recognisedInPeriod", "15600.00").containsEntry("deferred", "130200.00");
        assertThat(byLease(g)).hasSize(6);

        TieOut t = service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER);
        assertThat(t.buildings()).extracting(RevenueRecognitionReportService.BuildingTie::propertyId)
                .containsExactly(gla.getId(), twr.getId());
        for (RevenueRecognitionReportService.BuildingTie b : t.buildings()) {
            assertThat(b.glIncomeInPeriod()).as(b.building())
                    .isEqualByComparingTo(rentalIncomeMovement(APR_1, APR_30, b.propertyId()));
            assertThat(b.glDeferredAtEnd()).as(b.building())
                    .isEqualByComparingTo(advanceRentBalance(APR_30, b.propertyId()));
            assertThat(b.incomeTies()).isTrue();
            assertThat(b.deferredTies()).isTrue();
        }
        assertThat(t.buildings().stream().map(RevenueRecognitionReportService.BuildingTie::glIncomeInPeriod)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(t.glIncomeInPeriod());
        assertThat(t.buildings().stream().map(RevenueRecognitionReportService.BuildingTie::glDeferredAtEnd)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(t.glDeferredAtEnd());

        // Rental income on GLA with no contract: GLA no longer ties, TWR still does.
        UUID income = tx.execute(s -> resolver.resolve(AccountRole.RENTAL_INCOME, gla.getId()).getId());
        UUID receivable = tx.execute(s -> resolver.resolve(AccountRole.RENT_RECEIVABLE, gla.getId()).getId());
        postingService.post(new PostingRequest(JournalDocType.JV, D("2026-04-21"), "TEST unassigned rent",
                PostingRequest.Dimensions.ofProperty(gla.getId()), JournalSourceType.MANUAL, null, null,
                List.of(PostingRequest.dr(receivable, new BigDecimal("40")),
                        PostingRequest.cr(income, new BigDecimal("40")))));
        TieOut after = service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER);
        assertThat(after.buildings().get(0).incomeTies()).isFalse();
        assertThat(after.buildings().get(0).incomeDifference()).isEqualByComparingTo("-40.00");
        assertThat(after.buildings().get(1).incomeTies()).isTrue();
        assertThat(json(service.sheet(new Filter(APR_1, APR_30, null, null, "en", "building"), "it", LATER)).items()
                .stream().filter(i -> i.type().equals("band")).findFirst().orElseThrow().label())
                .contains("revenue: Ties to GL: no, difference -40.00");

        // The workbook: one sheet, the "Grouped by" line in the title band, a band and a Sub Total per building.
        List<String> firstColumn = xlsxFirstColumn(service.sheet(new Filter(APR_1, APR_30, null, null, "en", "building"),
                "it", LATER));
        assertThat(firstColumn.get(0)).contains("Grouped by: Building");
        assertThat(firstColumn).filteredOn(c -> c.startsWith(gla.getNameEn()) || c.startsWith(twr.getNameEn()))
                .hasSize(2);
        assertThat(firstColumn).filteredOn("Sub Total"::equals).hasSize(2);

        assertThatThrownBy(() -> new Filter(APR_1, APR_30, null, null, "en", "company"))
                .hasMessageContaining("groups by building only");
    }

    // ------------------------------------------------------------------ review round: other income, edges

    /**
     * A holdover: a 2025 contract runs out, the renter stays to 15 Jan 2026 and is charged use and occupation (15 days
     * at the old 100 a day) as a PEN on the contract's rental-income leaf. That is not recognition: the row shows it as
     * other income, is not flagged, and the tie-out still ties because the other income is inside it.
     */
    @Test
    void aHoldoverChargedUseAndOccupationIsOtherIncomeNotFlaggedAndStillTies() {
        UUID hold = posted(fx.createUnit(gla, "105"), "Tenant Hold", "2024-12-20", "2025-01-01", "2025-12-31",
                List.of(line("RENT", "36500")), 4);
        recognition.runTo(D("2025-12-31"), false);
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
        expiry.runFor(D("2026-01-20"));
        TenantContextHolder.setTenantId(fx.tenantId());
        LeaseTestFixtures.authenticateAsTenantAdmin();
        assertThat(jdbc.queryForObject("select status from leases where id = ?", String.class, hold)).isEqualTo("ON_HOLD");

        HoldoverService.VacateResult vacated = holdover.vacate(hold,
                new HoldoverService.VacateRequest(D("2026-01-15"), new BigDecimal("1500.00")));
        assertThat(vacated.amount()).isEqualByComparingTo("1500.00");
        LocalDate chargedOn = jdbc.queryForObject(
                "select entry_date from journal_entries where lease_id = ? and doc_type = 'PEN'", LocalDate.class, hold);
        LocalDate from = chargedOn.withDayOfMonth(1);
        LocalDate to = chargedOn.withDayOfMonth(chargedOn.lengthOfMonth());

        Map<String, String> row = byLease(json(sheet(from, to, null, null))).get(hold);
        assertThat(row).containsEntry("recognisedInPeriod", "0.00").containsEntry("otherIncome", "1500.00")
                .containsEntry("recognisedToDate", "36500.00").containsEntry("expected", "36500.00")
                .containsEntry("difference", "0.00").containsEntry("check", "OK");
        TieOut t = service.tieOut(new Filter(from, to, null, null, "en"), LATER);
        assertThat(t.incomeTies()).isTrue();
        assertThat(t.otherIncomeInPeriod()).isEqualByComparingTo("1500.00");
        assertThat(t.glIncomeInPeriod()).isEqualByComparingTo(rentalIncomeMovement(from, to, null));
        RevenueRecognitionReportService.BuildingTie glaTie = t.buildings().stream()
                .filter(b -> gla.getId().equals(b.propertyId())).findFirst().orElseThrow();
        assertThat(glaTie.otherIncomeInPeriod()).isEqualByComparingTo("1500.00");
        assertThat(glaTie.incomeTies()).isTrue();
    }

    /**
     * Rental income and advance rent posted with no building on the line: the whole book lists them as their own
     * entry (no row can hold them, so they do not tie); filtered to a building they are not that building's, so the
     * filtered tie-out shows no false difference.
     */
    @Test
    void linesOnNoBuildingAreListedUnfilteredAndLeaveAFilteredTieAlone() {
        UUID income = tx.execute(s -> resolver.resolve(AccountRole.RENTAL_INCOME, gla.getId()).getId());
        UUID advance = tx.execute(s -> resolver.resolve(AccountRole.ADVANCE_RENT, gla.getId()).getId());
        UUID receivable = tx.execute(s -> resolver.resolve(AccountRole.RENT_RECEIVABLE, gla.getId()).getId());
        postingService.post(new PostingRequest(JournalDocType.JV, D("2026-04-25"), "TEST no building",
                PostingRequest.Dimensions.none(), JournalSourceType.MANUAL, null, null,
                List.of(PostingRequest.dr(receivable, new BigDecimal("100")),
                        PostingRequest.cr(income, new BigDecimal("70")),
                        PostingRequest.cr(advance, new BigDecimal("30")))));
        assertThat(jdbc.queryForObject("""
                select count(*) from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                where e.tenant_id = ? and e.narration = 'TEST no building' and l.property_id is null""",
                Integer.class, fx.tenantId())).isGreaterThanOrEqualTo(2);

        TieOut all = service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER);
        assertThat(all.incomeDifference()).isEqualByComparingTo("-70.00");
        assertThat(all.deferredDifference()).isEqualByComparingTo("-30.00");
        RevenueRecognitionReportService.BuildingTie none = all.buildings().get(all.buildings().size() - 1);
        assertThat(none.propertyId()).isNull();
        assertThat(none.contracts()).isZero();
        assertThat(none.glIncomeInPeriod()).isEqualByComparingTo("70.00");
        assertThat(none.glDeferredAtEnd()).isEqualByComparingTo("30.00");
        assertThat(none.incomeTies()).isFalse();
        assertThat(all.buildings()).extracting(RevenueRecognitionReportService.BuildingTie::propertyId)
                .containsExactly(gla.getId(), twr.getId(), null);
        assertThat(all.buildings().subList(0, 2)).allMatch(b -> b.incomeTies() && b.deferredTies());

        TieOut glaOnly = service.tieOut(new Filter(APR_1, APR_30, gla.getId(), null, "en"), LATER);
        assertThat(glaOnly.incomeTies()).isTrue();
        assertThat(glaOnly.deferredTies()).isTrue();
        assertThat(glaOnly.buildings()).extracting(RevenueRecognitionReportService.BuildingTie::propertyId)
                .containsExactly(gla.getId());
    }

    /**
     * A leap year and an odd rent: 10,000 for 2024 (366 days) does not divide into whole fils, so each month is
     * rounded and December absorbs the rest. The report's months are the engine's to the fils, and the year sums to
     * the rent exactly.
     */
    @Test
    void aLeapYearOddRentRoundsMonthByMonthAndTheLastMonthAbsorbsTheRest() {
        UUID leap = posted(fx.createUnit(gla, "106"), "Tenant Leap", "2023-12-20", "2024-01-01", "2024-12-31",
                List.of(line("RENT", "10000")), 4);
        recognition.runTo(D("2024-12-31"), false);
        List<com.datagami.rentaxis.core.service.recognition.ProrationEngine.Slice> months =
                com.datagami.rentaxis.core.service.recognition.ProrationEngine.slice(new BigDecimal("10000"),
                        D("2024-01-01"), D("2024-12-31"));

        Map<String, String> feb = byLease(json(sheet(D("2024-02-01"), D("2024-02-29"), null, null))).get(leap);
        assertThat(feb).containsEntry("termDays", "366").containsEntry("periodDays", "29").containsEntry("rraDays", "306")
                .containsEntry("recognisedInPeriod", months.get(1).amount().toPlainString())
                .containsEntry("difference", "0.00").containsEntry("check", "OK");
        assertThat(months.get(1).amount()).isEqualByComparingTo("792.35");

        Map<String, String> dec = byLease(json(sheet(D("2024-12-01"), D("2024-12-31"), null, null))).get(leap);
        assertThat(dec).containsEntry("recognisedInPeriod", months.get(11).amount().toPlainString())
                .containsEntry("recognisedToDate", "10000.00").containsEntry("deferred", "0.00")
                .containsEntry("check", "OK");
        // October and December both have 31 days: 846.99 at the day rate; December absorbs the rounding, 847.03.
        assertThat(months.get(9).amount()).isEqualByComparingTo("846.99");
        assertThat(dec).containsEntry("recognisedInPeriod", "847.03");

        Map<String, String> year = byLease(json(sheet(D("2024-01-01"), D("2024-12-31"), null, null))).get(leap);
        assertThat(year).containsEntry("periodDays", "366").containsEntry("recognisedInPeriod", "10000.00")
                .containsEntry("rraDays", "0");
        TieOut t = service.tieOut(new Filter(D("2024-01-01"), D("2024-12-31"), null, null, "en"), LATER);
        assertThat(t.incomeTies()).isTrue();
        assertThat(t.deferredTies()).isTrue();
    }

    // ------------------------------------------------------------------ files

    @Test
    void exportsInEveryFormatAndBothLanguages() {
        for (String lang : List.of("en", "ar")) {
            ReportSheet s = service.sheet(new Filter(APR_1, APR_30, null, null, lang), "it", LATER);
            for (ExportFormat f : ExportFormat.values()) {
                assertThat(s.file(f, labels, 50_000, List.of())).as("%s %s", f, lang).isNotEmpty();
            }
        }
        ReportSheet s = sheet(APR_1, APR_30, null, null);
        String csv = new String(s.file(ExportFormat.CSV, labels, 50_000, List.of("building")), StandardCharsets.UTF_8);
        assertThat(csv).contains("Recognised in period", "RRA (rent received in advance)", "Expected recognised to date",
                "Total days", "Revenue days (in period)", "RRA days (after period end)", "Tenant Steady")
                .doesNotContain("Building").doesNotContain("Deferred at period end");
        assertThat(xlsxTitle(s)).contains("Revenue recognition reconciliation", "01/04/2026",
                "Revenue in period (recognised + other income) vs rental income in the GL: Ties to GL: yes (GL 15,600.00)",
                "Contract rent and total days are for information",
                "RRA (rent received in advance) at period end vs advance rent in the GL: Ties to GL: yes (GL 130,200.00)");
        assertThat(s.filename(ExportFormat.XLSX)).isEqualTo("revenue-recognition-2026-04-01-2026-04-30.xlsx");
        ReportGridDTO ar = json(service.sheet(new Filter(APR_1, APR_30, null, null, "ar"), "it", LATER));
        assertThat(ar.columns()).extracting(ReportGridDTO.Column::label)
                .contains("الإيجار المقبوض مقدمًا (RRA)", "إجمالي الأيام", "أيام الإيراد (في الفترة)")
                .doesNotContain("المؤجل في نهاية الفترة");
        assertThat(byLease(ar).get(steady)).containsEntry("leaseType", "سكني");
        assertThat(byLease(ar).get(later)).containsEntry("status", "لم يبدأ");
    }

    @Test
    void aBackwardsOrEndlessPeriodIsRefused() {
        assertThatThrownBy(() -> sheet(APR_30, APR_1, null, null)).hasMessageContaining("ends before it starts");
        assertThatThrownBy(() -> sheet(D("2020-01-01"), APR_30, null, null)).hasMessageContaining("three years");
    }

    // ------------------------------------------------------------------ helpers

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService);
    }

    private UUID posted(Unit unit, String renter, String contract, String start, String end, List<LeaseLineInput> lines,
                        int instalments) {
        return postedOn(unit, fx.createRenter(renter), contract, start, end, lines, instalments);
    }

    private UUID postedOn(Unit unit, Renter renter, String contract, String start, String end,
                          List<LeaseLineInput> lines, int instalments) {
        return fx.postedLease(unit, renter, D(contract), D(start), D(end), lines, instalments, null).lease().getId();
    }

    private ReportSheet sheet(LocalDate from, LocalDate to, UUID propertyId, String search) {
        return service.sheet(new Filter(from, to, propertyId, search, "en"), "it", LATER);
    }

    private String contractOf(UUID leaseId) {
        return jdbc.queryForObject("""
                select p.code || '/' || l.contract_number from leases l join units u on u.id = l.unit_id
                join properties p on p.id = u.property_id where l.id = ?""", String.class, leaseId);
    }

    /** Σ (credit − debit) on the RENTAL_INCOME leaves in the period, straight off the journal (no YEC here). */
    private BigDecimal rentalIncomeMovement(LocalDate from, LocalDate to, UUID propertyId) {
        return jdbc.queryForObject("""
                select coalesce(sum(coalesce(l.credit, 0) - coalesce(l.debit, 0)), 0)
                from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                join accounts a on a.id = l.account_id
                where l.tenant_id = ? and a.report_line = 'RENTAL_INCOME' and e.entry_date between ? and ?
                  and (cast(? as uuid) is null or l.property_id = ?)""",
                BigDecimal.class, fx.tenantId(), from, to, propertyId, propertyId);
    }

    /** The advance-rent balance on {@code to}: every leaf the organisation maps to ADVANCE_RENT. */
    private BigDecimal advanceRentBalance(LocalDate to, UUID propertyId) {
        return jdbc.queryForObject("""
                select coalesce(sum(coalesce(l.credit, 0) - coalesce(l.debit, 0)), 0)
                from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                where l.tenant_id = ? and e.entry_date <= ?
                  and l.account_id in (select account_id from property_account_mappings where tenant_id = ? and role = 'ADVANCE_RENT'
                                       union select account_id from tenant_default_account_mappings where tenant_id = ? and role = 'ADVANCE_RENT')
                  and (cast(? as uuid) is null or l.property_id = ?)""",
                BigDecimal.class, fx.tenantId(), to, fx.tenantId(), fx.tenantId(), propertyId, propertyId);
    }

    private void asPropertyManagerFor(UUID propertyId) {
        User pm = new User();
        pm.setEmail("pm-" + UUID.randomUUID() + "@example.invalid");
        pm.setName("PM");
        pm.setRole(UserRole.PROPERTY_MANAGER);
        pm.setStatus(UserStatus.ACTIVE);
        pm.setPasswordHash("x");
        pm.setTenantId(fx.tenantId());
        UUID userId = userRepo.save(pm).getId();
        UserPropertyAssignment a = new UserPropertyAssignment();
        a.setUserId(userId);
        a.setPropertyId(propertyId);
        assignmentRepo.save(a);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(userId.toString(),
                null, List.of(new SimpleGrantedAuthority("ROLE_PROPERTY_MANAGER"))));
    }

    /** The workbook's title band: organisation, title, period, filter and tie-out lines. */
    private String xlsxTitle(ReportSheet s) {
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(
                new java.io.ByteArrayInputStream(s.file(ExportFormat.XLSX, labels, 50_000, List.of())))) {
            return wb.getSheetAt(0).getRow(0).getCell(0).getStringCellValue();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** The workbook's first column, top to bottom (blank for an empty cell). */
    private List<String> xlsxFirstColumn(ReportSheet s) {
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(
                new java.io.ByteArrayInputStream(s.file(ExportFormat.XLSX, labels, 50_000, List.of())))) {
            assertThat(wb.getNumberOfSheets()).isEqualTo(1);
            List<String> out = new ArrayList<>();
            for (org.apache.poi.ss.usermodel.Row r : wb.getSheetAt(0)) {
                org.apache.poi.ss.usermodel.Cell c = r.getCell(0);
                out.add(c == null ? "" : new org.apache.poi.ss.usermodel.DataFormatter().formatCellValue(c));
            }
            return out;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private ReportGridDTO json(ReportSheet s) {
        return s.json(labels, 0, 10_000);
    }

    static LocalDate D(String s) {
        return LocalDate.parse(s);
    }

    static Map<UUID, Map<String, String>> byLease(ReportGridDTO g) {
        Map<UUID, Map<String, String>> out = new java.util.LinkedHashMap<>();
        for (ReportGridDTO.Item i : g.items()) {
            if (i.type().equals("row")) {
                out.put(UUID.fromString(i.refs().get("leaseId")), i.cells());
            }
        }
        return out;
    }

    static Map<String, String> total(ReportGridDTO g) {
        ReportGridDTO.Item last = g.items().get(g.items().size() - 1);
        assertThat(last.type()).isEqualTo("total");
        return last.cells();
    }

    static List<String> texts(ReportGridDTO g) {
        List<String> out = new ArrayList<>();
        for (ReportGridDTO.Item i : g.items()) {
            if (i.label() != null) out.add(i.label());
            out.addAll(i.cells().values());
        }
        return out;
    }
}
