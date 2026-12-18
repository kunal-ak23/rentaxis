package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.DashboardBriefDTO;
import com.datagami.rentaxis.api.dto.DashboardChequeReturnsDTO;
import com.datagami.rentaxis.api.dto.DashboardRenewalActivityDTO;
import com.datagami.rentaxis.api.dto.DashboardRenewalsDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.cheque.SetChequeFollowUpRequest;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.cheque.ChequeFollowUpService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingRequest.Dimensions;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason;
import com.datagami.rentaxis.domain.entity.enums.ChequeFollowUpStatus;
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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Home's three tabs (client meeting and mock-up, 16-17 Dec 2026), on synthetic data relative to today.
 *
 * <p>Tower A (a property manager, "Test Manager", is assigned to it): L1 pending (ends in 40 days), L2 marked "not
 * renewing" by "Test Drafter" (50), L3 with a renewal drafted (60), L4 renewed, its renewal drafted by "Test Drafter"
 * and posted by "Test Poster" (30), L5 pending (100: in the 93-110 day notice window), L6 pending (150: its notice
 * window opens within 105 days), L7 expired ten days ago and never renewed, L10 a long contract whose first cheque
 * (6,000) came back five days ago, at LEGAL_NOTICE. Tower B (no manager): L8 pending (45), L9 a long contract of four
 * cheques of 12,000: the first came back 249 days ago, the second 40 days ago (PROMISE_TO_PAY), and 5,000 was received
 * 100 days ago. Cheque period: the last 200 days.</p>
 *
 * <p>So: opening 12,000 (one cheque); returned 18,000 (two); outstanding 25,000 (L9's two share its receivable of
 * 19,000 newest first: 12,000 and 7,000; L10's 6,000); collected 5,000; ageing 6,000 at 0-30, 12,000 at 31-60, 7,000
 * over 90. A second organisation with a pending renewal and a returned cheque must never show.</p>
 */
@SpringBootTest
class HomeTabsServiceIT extends AbstractPostgresIT {

    @Autowired HomeTabsService tabs;
    @Autowired PortfolioDashboardService portfolio;
    @Autowired ChequeFollowUpService followUps;
    @Autowired ChequeService cheques;
    @Autowired PostingService postingService;
    @Autowired LeasePostingService posting;
    @Autowired ChequeGenerationService generation;
    @Autowired LeaseService leaseService;
    @Autowired LeaseRenewalService renewal;
    @Autowired AccountService accountService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;
    @Autowired JdbcTemplate jdbc;

    private final LocalDate today = LocalDate.now();

    private LeaseTestFixtures fx;
    private Property towerA;
    private Property towerB;
    private UUID theirCheque;
    private UUID c1, c2, c3;
    private UUID unbounced;
    private UUID l4Renewal, l3Renewal;
    private UUID drafterId, posterId, managerId;

    @BeforeEach
    void setUp() {
        // The other organisation first: bootstrap leaves the last one current.
        LeaseTestFixtures them = fixtures();
        UUID theirLease = them.postedLease(today.minusDays(310), today.minusDays(300), today.plusDays(40),
                List.of(line("RENT", "24000")), 2, null).lease().getId();
        ChequeDTO theirs = generation.list(theirLease).get(0);
        cheques.deposit(theirs.id(), ChequeActionRequest.on(today.minusDays(31)));
        cheques.bounce(theirs.id(), new ChequeActionRequest(today.minusDays(30), null, ChequeFailureReason.BOUNCE, null));
        theirCheque = theirs.id();
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();

        fx = fixtures();
        towerA = fx.property();
        jdbc.update("update properties set name_en = ? where id = ?", "Tower A", towerA.getId());
        towerB = fx.createProperty("TWB");
        jdbc.update("update properties set name_en = ? where id = ?", "Tower B", towerB.getId());
        managerId = user("Test Manager", UserRole.PROPERTY_MANAGER);
        assign(managerId, towerA.getId());
        drafterId = user("Test Drafter", UserRole.TENANT_ADMIN);
        posterId = user("Test Poster", UserRole.TENANT_ADMIN);

        post(towerA, "L1", today.plusDays(40));
        UUID l2 = post(towerA, "L2", today.plusDays(50));
        jdbc.update("update leases set not_renewing_at = now(), not_renewing_by = ? where id = ?", drafterId, l2);
        UUID l3 = post(towerA, "L3", today.plusDays(60));
        l3Renewal = renewal.renew(l3, new RenewLeaseRequest(today, today.plusDays(61), today.plusDays(425), null, false)).getId();
        UUID l4 = post(towerA, "L4", today.plusDays(30));
        actAs(drafterId);
        l4Renewal = renewal.renew(l4, new RenewLeaseRequest(today, today.plusDays(31), today.plusDays(395), null, false)).getId();
        actAs(posterId);
        fx.generateGrid(l4Renewal, 2, today.plusDays(31));
        posting.post(l4Renewal);
        fx.asTenantAdmin();
        post(towerA, "L5", today.plusDays(100));
        post(towerA, "L6", today.plusDays(150));
        UUID l7 = post(towerA, "L7", today.plusDays(20));
        jdbc.update("update leases set status = 'EXPIRED', end_date = ? where id = ?", today.minusDays(10), l7);
        post(towerB, "L8", today.plusDays(45));

        // L9: four cheques of 12,000 over two years, in Tower B.
        Unit u9 = fx.createUnit(towerB, "L9");
        Renter r9 = fx.createRenter("Test Tenant L9");
        UUID l9 = fx.postedLease(u9, r9, today.minusDays(310), today.minusDays(300), today.plusDays(430),
                List.of(line("RENT", "48000")), 4, null).lease().getId();
        List<ChequeDTO> grid9 = generation.list(l9).stream().sorted(Comparator.comparing(ChequeDTO::chequeDate)).toList();
        assertThat(grid9.get(0).chequeDate()).isBeforeOrEqualTo(today.minusDays(250));
        assertThat(grid9.get(1).chequeDate()).isBeforeOrEqualTo(today.minusDays(41));
        c1 = bounce(grid9.get(0).id(), today.minusDays(250), today.minusDays(249));
        c2 = bounce(grid9.get(1).id(), today.minusDays(41), today.minusDays(40));
        unbounced = grid9.get(2).id();
        postingService.post(new PostingRequest(JournalDocType.RCP, today.minusDays(100), "Part payment",
                new Dimensions(towerB.getId(), u9.getId(), l9, r9.getId(), null), JournalSourceType.MANUAL, null, null,
                List.of(PostingRequest.dr(AccountRole.BANK, new BigDecimal("5000")),
                        PostingRequest.cr(AccountRole.RENT_RECEIVABLE, new BigDecimal("5000")))));

        // L10: two cheques of 6,000 in Tower A; the first came back five days ago.
        Unit u10 = fx.createUnit(towerA, "L10");
        UUID l10 = fx.postedLease(u10, fx.createRenter("Test Tenant L10"), today.minusDays(110), today.minusDays(100),
                today.plusDays(300), List.of(line("RENT", "12000")), 2, null).lease().getId();
        ChequeDTO first10 = generation.list(l10).stream().min(Comparator.comparing(ChequeDTO::chequeDate)).orElseThrow();
        c3 = bounce(first10.id(), today.minusDays(6), today.minusDays(5));

        followUps.set(c3, new SetChequeFollowUpRequest(ChequeFollowUpStatus.LEGAL_NOTICE, "Notice served"));
        followUps.set(c2, new SetChequeFollowUpRequest(ChequeFollowUpStatus.PROMISE_TO_PAY, null));
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ cheque returns

    @Test
    void chequeReturnsRollForwardOpeningReturnedCollectedAndOutstandingWithAgeingFromTheBounceDay() {
        DashboardChequeReturnsDTO r = tabs.chequeReturns(today.minusDays(200), today, today);
        DashboardChequeReturnsDTO.Figures t = r.totals();

        assertThat(t.openingCount()).isEqualTo(1);
        assertThat(t.openingAmount()).isEqualByComparingTo("12000");
        assertThat(t.returnedCount()).isEqualTo(2);
        assertThat(t.returnedAmount()).isEqualByComparingTo("18000");
        assertThat(t.outstandingCount()).isEqualTo(3);
        assertThat(t.outstandingAmount()).isEqualByComparingTo("25000");
        assertThat(t.collectedAmount()).isEqualByComparingTo("5000");
        assertThat(t.ageing().d0to30().amount()).isEqualByComparingTo("6000");
        assertThat(t.ageing().d31to60().amount()).isEqualByComparingTo("12000");
        assertThat(t.ageing().d61to90().amount()).isEqualByComparingTo("0");
        assertThat(t.ageing().d90plus().amount()).isEqualByComparingTo("7000");
        assertThat(t.ageing().d90plus().count()).isEqualTo(1);
        assertThat(t.legalCases()).isEqualTo(1);
        assertThat(t.status()).isEqualTo("LEGAL_NOTICE");

        DashboardChequeReturnsDTO.Figures a = building(r, towerA.getId());
        assertThat(a.openingAmount()).isEqualByComparingTo("0");
        assertThat(a.returnedAmount()).isEqualByComparingTo("6000");
        assertThat(a.outstandingAmount()).isEqualByComparingTo("6000");
        assertThat(a.legalCases()).isEqualTo(1);
        assertThat(a.status()).isEqualTo("LEGAL_NOTICE");
        DashboardChequeReturnsDTO.Figures b = building(r, towerB.getId());
        assertThat(b.openingAmount()).isEqualByComparingTo("12000");
        assertThat(b.returnedAmount()).isEqualByComparingTo("12000");
        assertThat(b.outstandingAmount()).isEqualByComparingTo("19000");
        assertThat(b.collectedAmount()).isEqualByComparingTo("5000");
        // L9's first return has no status yet: "Pending" ranks before a promise to pay.
        assertThat(b.status()).isEqualTo("PENDING");
        assertThat(b.legalCases()).isZero();

        assertThat(r.byStatus()).extracting(DashboardChequeReturnsDTO.StatusCount::status)
                .containsExactly("LEGAL_NOTICE", "PENDING", "PROMISE_TO_PAY");

        // A period that has not started its returns yet: the day before the first bounce, nothing is out.
        DashboardChequeReturnsDTO early = tabs.chequeReturns(today.minusDays(300), today.minusDays(260), today);
        assertThat(early.asOf()).isEqualTo(today.minusDays(260));
        assertThat(early.totals().outstandingAmount()).isEqualByComparingTo("0");
        assertThat(early.totals().returnedCount()).isZero();
    }

    @Test
    void chequeReturnsRefuseAPeriodEndingBeforeItStarts() {
        assertThatThrownBy(() -> tabs.chequeReturns(today, today.minusDays(1), today))
                .isInstanceOf(BusinessRuleViolationException.class);
    }

    // ------------------------------------------------------------------ follow-up status

    @Test
    void theFollowUpStatusIsAuditedAndOnlyAReturnedChequeTakesOne() {
        var history = followUps.history(c3);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).status()).isEqualTo(ChequeFollowUpStatus.LEGAL_NOTICE);
        assertThat(history.get(0).note()).isEqualTo("Notice served");
        assertThat(history.get(0).setBy()).isNotNull();
        assertThat(history.get(0).setAt()).isNotNull();

        actAs(posterId);
        followUps.set(c3, new SetChequeFollowUpRequest(ChequeFollowUpStatus.LEGAL_CASE, "Case filed"));
        fx.asTenantAdmin();
        history = followUps.history(c3);
        assertThat(history).extracting(h -> h.status()).containsExactly(ChequeFollowUpStatus.LEGAL_CASE,
                ChequeFollowUpStatus.LEGAL_NOTICE);
        assertThat(history.get(0).setBy()).isEqualTo(posterId);
        assertThat(history.get(0).setByName()).isEqualTo("Test Poster");
        assertThat(jdbc.queryForObject("select follow_up_status from cheques where id = ?", String.class, c3))
                .isEqualTo("LEGAL_CASE");

        assertThatThrownBy(() -> followUps.set(unbounced,
                new SetChequeFollowUpRequest(ChequeFollowUpStatus.IN_PROGRESS, null)))
                .isInstanceOf(BusinessRuleViolationException.class);
        // Another organisation's returned cheque is not found.
        assertThatThrownBy(() -> followUps.set(theirCheque,
                new SetChequeFollowUpRequest(ChequeFollowUpStatus.IN_PROGRESS, null)))
                .isInstanceOf(NotFoundException.class);
        // A manager of Tower B cannot touch Tower A's cheque, and can set their own.
        asPropertyManagerFor(towerB.getId());
        assertThatThrownBy(() -> followUps.set(c3, new SetChequeFollowUpRequest(ChequeFollowUpStatus.RESOLVED, null)))
                .isInstanceOf(NotFoundException.class);
        assertThat(followUps.set(c1, new SetChequeFollowUpRequest(ChequeFollowUpStatus.IN_PROGRESS, null)).status())
                .isEqualTo(ChequeFollowUpStatus.IN_PROGRESS);
    }

    // ------------------------------------------------------------------ renewals

    @Test
    void renewalsDueSplitRenewedDraftedNotRenewingAndPendingPerManagerAndBuilding() {
        DashboardRenewalsDTO r = tabs.renewals(null);
        assertThat(r.days()).isEqualTo(100);
        assertThat(r.noticeFrom()).isEqualTo(today.plusDays(93));
        assertThat(r.noticeTo()).isEqualTo(today.plusDays(110));
        assertThat(r.totals()).isEqualTo(new DashboardRenewalsDTO.Counts(6, 1, 1, 1, 3, 1));

        DashboardRenewalsDTO.Building a = r.buildings().stream().filter(b -> b.propertyId().equals(towerA.getId()))
                .findFirst().orElseThrow();
        assertThat(a.counts()).isEqualTo(new DashboardRenewalsDTO.Counts(5, 1, 1, 1, 2, 1));

        assertThat(r.managers()).extracting(DashboardRenewalsDTO.Manager::userId).containsExactly(managerId, null);
        assertThat(r.managers().get(0).name()).isEqualTo("Test Manager");
        assertThat(r.managers().get(0).counts()).isEqualTo(a.counts());
        assertThat(r.managers().get(1).counts()).isEqualTo(new DashboardRenewalsDTO.Counts(1, 0, 0, 0, 1, 0));
    }

    @Test
    void renewalActivityNamesWhoDraftedAndWhoPostedAndWhoMarkedNotRenewing() {
        DashboardRenewalActivityDTO r = tabs.renewalActivity(today, today);
        assertThat(r.items()).extracting(DashboardRenewalActivityDTO.Item::leaseId)
                .containsExactlyInAnyOrder(l4Renewal, l3Renewal);
        DashboardRenewalActivityDTO.Item four = r.items().stream().filter(i -> i.leaseId().equals(l4Renewal))
                .findFirst().orElseThrow();
        assertThat(four.draftedByName()).isEqualTo("Test Drafter");
        assertThat(four.postedByName()).isEqualTo("Test Poster");
        DashboardRenewalActivityDTO.Item three = r.items().stream().filter(i -> i.leaseId().equals(l3Renewal))
                .findFirst().orElseThrow();
        assertThat(three.postedAt()).isNull();

        DashboardRenewalActivityDTO.User drafter = r.users().stream().filter(u -> drafterId.equals(u.userId()))
                .findFirst().orElseThrow();
        assertThat(drafter.drafted()).isEqualTo(1);
        assertThat(drafter.posted()).isZero();
        assertThat(drafter.markedNotRenewing()).isEqualTo(1);
        DashboardRenewalActivityDTO.User poster = r.users().stream().filter(u -> posterId.equals(u.userId()))
                .findFirst().orElseThrow();
        assertThat(poster.posted()).isEqualTo(1);
        assertThat(poster.drafted()).isZero();

        assertThat(tabs.renewalActivity(today.minusDays(10), today.minusDays(1)).items()).isEmpty();
        // The admin sees the mark the Tower B manager does not (aPropertyManagerSeesTheirAssignedBuildingsOnly).
        assertThat(tabs.renewalActivity(today.minusDays(30), today).users())
                .anySatisfy(u -> assertThat(u.markedNotRenewing()).isEqualTo(1));
        assertThatThrownBy(() -> tabs.renewalActivity(today.minusYears(1).minusDays(1), today))
                .isInstanceOf(BusinessRuleViolationException.class);
    }

    // ------------------------------------------------------------------ brief

    @Test
    void briefRowsCarryUnitsRenewalsByMonthExpiredLegalChequesTodayAndNotices() {
        DashboardBriefDTO brief = tabs.brief();
        assertThat(brief.months()).hasSize(4).first().isEqualTo(YearMonth.from(today).toString());
        assertThat(brief.noticeFromDays()).isEqualTo(93);
        assertThat(brief.noticeToDays()).isEqualTo(110);

        DashboardBriefDTO.Row a = row(brief, towerA.getId());
        // Pending in Tower A: L1 (40 days), L5 (100), L6 (150), by the month they end.
        assertThat(a.renewalsPending()).isEqualTo(expectedMonths(brief.months(), 40, 100, 150));
        assertThat(a.expiredContracts()).isEqualTo(1);
        assertThat(a.legalCases()).isEqualTo(1);
        assertThat(a.chequeReturnsOpen()).isEqualTo(1);
        assertThat(a.chequeOutstanding()).isEqualByComparingTo("6000");
        assertThat(a.chequeStatus()).isEqualTo("LEGAL_NOTICE");
        assertThat(a.noticesDue()).isEqualTo(1);
        assertThat(a.noticeNearestDays()).isEqualTo(100);
        assertThat(a.upcomingNotices()).isEqualTo(1);
        assertThat(a.upcomingFrom()).isEqualTo(today.plusDays(40));
        assertThat(a.upcomingTo()).isEqualTo(today.plusDays(57));
        // Posted today in the app: L1-L7 and L10 as new contracts, L4's renewal; L3's renewal is drafted, not posted.
        assertThat(a.newContractsToday()).isEqualTo(8);
        assertThat(a.renewalsPostedToday()).isEqualTo(1);
        assertThat(a.draftsOpenToday()).isEqualTo(1);

        DashboardBriefDTO.Row b = row(brief, towerB.getId());
        assertThat(b.renewalsPending()).isEqualTo(expectedMonths(brief.months(), 45));
        assertThat(b.expiredContracts()).isZero();
        assertThat(b.chequeReturnsOpen()).isEqualTo(2);
        assertThat(b.chequeOutstanding()).isEqualByComparingTo("19000");
        assertThat(b.chequeStatus()).isEqualTo("PENDING");
        assertThat(b.newContractsToday()).isEqualTo(2);

        DashboardBriefDTO.Row t = brief.totals();
        assertThat(t.renewalsPendingTotal()).isEqualTo(a.renewalsPendingTotal() + b.renewalsPendingTotal());
        assertThat(t.chequeOutstanding()).isEqualByComparingTo("25000");
        assertThat(t.legalCases()).isEqualTo(1);
        assertThat(t.expiredContracts()).isEqualTo(1);

        var vacancy = portfolio.vacancy();
        assertThat(brief.kpis().buildings()).isEqualTo(2);
        assertThat(brief.kpis().totalUnits()).isEqualTo(vacancy.totalUnits()).isEqualTo(t.totalUnits());
        assertThat(brief.kpis().occupiedUnits()).isEqualTo(9).isEqualTo(vacancy.occupiedUnits());
        assertThat(brief.kpis().vacantUnits()).isEqualTo(vacancy.vacantUnits());
        assertThat(brief.kpis().chequeOutstanding()).isEqualByComparingTo("25000");
        assertThat(brief.kpis().chequeOutstandingCount()).isEqualTo(3);
    }

    // ------------------------------------------------------------------ scope

    @Test
    void anotherOrganisationsContractsAndChequesNeverCount() {
        // The totals above are exact; here, the other organisation's property is nowhere.
        assertThat(tabs.brief().buildings()).extracting(DashboardBriefDTO.Row::propertyId)
                .containsExactlyInAnyOrder(towerA.getId(), towerB.getId());
        assertThat(tabs.chequeReturns(today.minusDays(200), today, today).buildings())
                .extracting(DashboardChequeReturnsDTO.Building::propertyId)
                .containsExactlyInAnyOrder(towerA.getId(), towerB.getId());
        assertThat(tabs.renewals(null).buildings()).extracting(DashboardRenewalsDTO.Building::propertyId)
                .containsExactlyInAnyOrder(towerA.getId(), towerB.getId());
    }

    @Test
    void aPropertyManagerSeesTheirAssignedBuildingsOnly() {
        asPropertyManagerFor(towerB.getId());
        DashboardChequeReturnsDTO r = tabs.chequeReturns(today.minusDays(200), today, today);
        assertThat(r.buildings()).extracting(DashboardChequeReturnsDTO.Building::propertyId).containsExactly(towerB.getId());
        assertThat(r.totals().outstandingAmount()).isEqualByComparingTo("19000");
        assertThat(r.totals().legalCases()).isZero();

        DashboardBriefDTO brief = tabs.brief();
        assertThat(brief.buildings()).extracting(DashboardBriefDTO.Row::propertyId).containsExactly(towerB.getId());
        assertThat(brief.totals().expiredContracts()).isZero();

        DashboardRenewalsDTO ren = tabs.renewals(null);
        assertThat(ren.totals()).isEqualTo(new DashboardRenewalsDTO.Counts(1, 0, 0, 0, 1, 0));
        assertThat(ren.buildings()).extracting(DashboardRenewalsDTO.Building::propertyId).containsExactly(towerB.getId());

        DashboardRenewalActivityDTO activity = tabs.renewalActivity(today.minusDays(30), today);
        assertThat(activity.items()).isEmpty();
        // L2 in Tower A was marked not renewing today; a manager of Tower B does not see who marked it.
        assertThat(activity.users()).isEmpty();

        asPropertyManagerFor(null);
        assertThat(tabs.brief().buildings()).isEmpty();
        assertThat(tabs.chequeReturns(today.minusDays(200), today, today).totals().outstandingCount()).isZero();
        assertThat(tabs.renewals(null).totals().total()).isZero();
    }

    // ------------------------------------------------------------------

    private static DashboardChequeReturnsDTO.Figures building(DashboardChequeReturnsDTO r, UUID id) {
        return r.buildings().stream().filter(b -> b.propertyId().equals(id)).findFirst().orElseThrow().figures();
    }

    private static DashboardBriefDTO.Row row(DashboardBriefDTO brief, UUID id) {
        return brief.buildings().stream().filter(b -> id.equals(b.propertyId())).findFirst().orElseThrow();
    }

    private List<Integer> expectedMonths(List<String> months, int... daysAhead) {
        Integer[] out = {0, 0, 0, 0};
        for (int d : daysAhead) {
            int i = months.indexOf(YearMonth.from(today.plusDays(d)).toString());
            if (i >= 0) out[i]++;
        }
        return List.of(out);
    }

    private UUID bounce(UUID chequeId, LocalDate deposited, LocalDate bounced) {
        cheques.deposit(chequeId, ChequeActionRequest.on(deposited));
        cheques.bounce(chequeId, new ChequeActionRequest(bounced, null, ChequeFailureReason.BOUNCE, null));
        return chequeId;
    }

    /** A contract of a year ending {@code end}, posted today. */
    private UUID post(Property p, String unitNumber, LocalDate end) {
        Unit u = fx.createUnit(p, unitNumber);
        LocalDate start = end.minusYears(1).plusDays(1);
        return fx.postedLease(u, fx.createRenter("Test Tenant " + unitNumber), start.minusDays(5), start, end,
                List.of(line("RENT", "12000")), 2, null).lease().getId();
    }

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
    }

    private UUID user(String name, UserRole role) {
        User u = new User();
        u.setEmail("user-" + UUID.randomUUID() + "@example.com");
        u.setName(name);
        u.setRole(role);
        u.setStatus(UserStatus.ACTIVE);
        u.setPasswordHash("x");
        u.setTenantId(fx.tenantId());
        return userRepo.save(u).getId();
    }

    private void assign(UUID userId, UUID propertyId) {
        UserPropertyAssignment a = new UserPropertyAssignment();
        a.setUserId(userId);
        a.setPropertyId(propertyId);
        assignmentRepo.save(a);
    }

    private static void actAs(UUID adminId) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(adminId.toString(),
                null, List.of(new SimpleGrantedAuthority("ROLE_TENANT_ADMIN"))));
    }

    private void asPropertyManagerFor(UUID propertyId) {
        UUID userId = user("PM", UserRole.PROPERTY_MANAGER);
        if (propertyId != null) {
            assign(userId, propertyId);
        }
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_PROPERTY_MANAGER"))));
    }
}
