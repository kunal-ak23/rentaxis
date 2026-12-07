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

    @Test
    void anAdjustmentOnTheContractIsFlaggedAheadAndOneOffTheContractBreaksTheTies() {
        UUID income = tx.execute(s -> resolver.resolve(AccountRole.RENTAL_INCOME, gla.getId()).getId());
        UUID receivable = tx.execute(s -> resolver.resolve(AccountRole.RENT_RECEIVABLE, gla.getId()).getId());
        // A journal crediting rental income on Tenant Steady's contract: the books now say more than the per-day rule.
        postingService.post(new PostingRequest(JournalDocType.JV, D("2026-04-20"), "TEST extra rent",
                new PostingRequest.Dimensions(gla.getId(), fx.unit().getId(), steady, null, null),
                JournalSourceType.MANUAL, null, null,
                List.of(PostingRequest.dr(receivable, new BigDecimal("250")),
                        PostingRequest.cr(income, new BigDecimal("250")))));
        Map<String, String> row = byLease(json(sheet(APR_1, APR_30, null, null))).get(steady);
        assertThat(row).containsEntry("recognisedInPeriod", "3250.00").containsEntry("difference", "250.00")
                .containsEntry("check", "Ahead");
        assertThat(service.tieOut(new Filter(APR_1, APR_30, null, null, "en"), LATER).incomeTies()).isTrue();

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
        assertThat(csv).contains("Recognised in period", "Deferred at period end", "Expected recognised to date",
                "Tenant Steady").doesNotContain("Building");
        assertThat(xlsxTitle(s)).contains("Revenue recognition reconciliation", "01/04/2026",
                "Recognised in period vs rental income in the GL: Ties to GL: yes (GL 15,600.00)",
                "Deferred at period end vs advance rent in the GL: Ties to GL: yes (GL 130,200.00)");
        assertThat(s.filename(ExportFormat.XLSX)).isEqualTo("revenue-recognition-2026-04-01-2026-04-30.xlsx");
        ReportGridDTO ar = json(service.sheet(new Filter(APR_1, APR_30, null, null, "ar"), "it", LATER));
        assertThat(ar.columns()).extracting(ReportGridDTO.Column::label).contains("المؤجل في نهاية الفترة");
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
