package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.DashboardActivityPageDTO;
import com.datagami.rentaxis.api.dto.DashboardSummaryDTO;
import com.datagami.rentaxis.api.dto.DashboardVacancyDTO;
import com.datagami.rentaxis.api.dto.NonRenewalBuildingsDTO;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.renewal.NonRenewalRule;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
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
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Home's lower cards (client request, 15 Dec 2026): Building-wise Vacancy, Non Renewal Buildings and Daily
 * Activities, on synthetic data relative to today.
 *
 * <p>Tower A (the fixture's property): 101 occupied (put on the books by a cut-over batch, then amended), 102 vacant,
 * 103 reserved (starts next month), 104 under maintenance, 105 held over (ON_HOLD, end date passed) and marked "not
 * renewing", 106 terminated three days ago, 107 expired ten days ago and marked (put on the books by the portfolio
 * workbook); 108 marked "not renewing" (ends in 2 months), 109 under notice (1 month), 110 the renter answered "Move
 * out" (2 months), 111 marked but with a renewal drafted (2 months), 112 marked but ending in 4 months, 113 renewed
 * and the renewal posted by a named user. Tower B: 201 under notice, the contract running 2 months but the renter
 * leaving in 20 days (posted by the named user), 202 vacant.
 * A second organisation has a marked contract ending in 2 months and must never show.</p>
 */
@SpringBootTest
class PortfolioDashboardHomeCardsIT extends AbstractPostgresIT {

    @Autowired PortfolioDashboardService portfolio;
    @Autowired DashboardService dashboard;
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
    private UUID theirProperty;
    private UUID theirLease;
    private UUID importedLease;
    private List<UUID> amendedJournalBatch;
    private UUID workbookLease;
    private UUID draftRenewal;
    private UUID renewal113;
    private UUID lease201;
    private UUID posterId;
    private Instant postedFrom;
    private Instant postedTo;

    @BeforeEach
    void setUp() {
        // The other organisation first: bootstrap leaves the last one current.
        LeaseTestFixtures them = fixtures();
        theirLease = them.postedLease(today.minusMonths(10).minusDays(5), today.minusMonths(10), today.plusMonths(2),
                List.of(line("RENT", "90000")), 2, null).lease().getId();
        jdbc.update("update leases set not_renewing_at = now() where id = ?", theirLease);
        theirProperty = them.property().getId();
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();

        fx = fixtures();
        towerA = fx.property();
        jdbc.update("update properties set name_en = ? where id = ?", "Tower A " + UUID.randomUUID().toString().substring(0, 6), towerA.getId());
        // 101: occupied, put on the books by a cut-over batch (a history, not an activity).
        importedLease = fx.draftLease(today.minusMonths(2).minusDays(5), today.minusMonths(2),
                today.plusMonths(10).minusDays(1), List.of(line("RENT", "60000")));
        fx.generateGrid(importedLease, 2, today.minusMonths(2));
        UUID batch = UUID.randomUUID();
        jdbc.update("insert into import_batches (id, tenant_id, status) values (?, ?, 'POSTED')", batch, fx.tenantId());
        posting.post(importedLease, batch);
        // Amended after go-live: the repost carries no batch, and posting_journal_id now names it.
        posting.amendLines(importedLease, List.of(new LeaseLineInput(null, "RENT", new BigDecimal("60000"),
                BigDecimal.ZERO, "Rent (corrected)", null, null, null, null)), "Narration correction");
        amendedJournalBatch = jdbc.queryForList("""
                select je.import_batch_id from journal_entries je join leases l on l.posting_journal_id = je.id
                where l.id = ?""", UUID.class, importedLease);
        fx.createUnit(towerA, "102");
        post(towerA, "103", today, today.plusMonths(1), today.plusMonths(13).minusDays(1));
        Unit down = fx.createUnit(towerA, "104");
        down.setStatus(UnitStatus.MAINTENANCE);
        unitRepo.save(down);
        UUID held = post(towerA, "105", today.minusMonths(12), today.minusMonths(12), today.plusMonths(1));
        jdbc.update("update leases set status = 'ON_HOLD', end_date = ?, not_renewing_at = now() where id = ?",
                today.minusDays(5), held);
        UUID terminated = post(towerA, "106", today.minusMonths(6), today.minusMonths(6), today.plusMonths(6));
        jdbc.update("update leases set status = 'TERMINATED', terminated_on = ? where id = ?", today.minusDays(3), terminated);
        UUID expired = post(towerA, "107", today.minusMonths(12), today.minusMonths(12), today.plusMonths(1));
        jdbc.update("update leases set status = 'EXPIRED', end_date = ?, not_renewing_at = now() where id = ?",
                today.minusDays(10), expired);
        // As the portfolio workbook leaves a contract: posted, but never drafted in the app (no "drafted" event).
        workbookLease = expired;
        jdbc.update("delete from lease_events where lease_id = ? and previous_state is null", expired);

        UUID marked = post(towerA, "108", today.minusMonths(10), today.minusMonths(10), today.plusMonths(2));
        jdbc.update("update leases set not_renewing_at = now() where id = ?", marked);
        UUID notice = post(towerA, "109", today.minusMonths(11), today.minusMonths(11), today.plusMonths(1));
        jdbc.update("update leases set status = 'NOTICE_GIVEN', notice_date = ? where id = ?", today.minusDays(20), notice);
        UUID movingOut = post(towerA, "110", today.minusMonths(10), today.minusMonths(10), today.plusMonths(2));
        jdbc.update("""
                insert into renewal_opportunities (id, tenant_id, lease_id, stage, intent, intent_captured_at, opened_at)
                values (?, ?, ?, 'INTENT_CAPTURED', 'MOVE_OUT', now(), now())""", UUID.randomUUID(), fx.tenantId(), movingOut);
        UUID renewing = post(towerA, "111", today.minusMonths(10), today.minusMonths(10), today.plusMonths(2));
        draftRenewal = renewal.renew(renewing, new RenewLeaseRequest(today, today.plusMonths(2).plusDays(1),
                today.plusMonths(14), null, false)).getId();
        // The signal stays on: only the drafted renewal keeps it off the card.
        jdbc.update("update leases set not_renewing_at = now() where id = ?", renewing);
        UUID later = post(towerA, "112", today.minusMonths(8), today.minusMonths(8), today.plusMonths(4).plusDays(5));
        jdbc.update("update leases set not_renewing_at = now() where id = ?", later);
        UUID toRenew = post(towerA, "113", today.minusMonths(11), today.minusMonths(11), today.plusMonths(1));

        towerB = fx.createProperty("TWB");
        jdbc.update("update properties set name_en = ? where id = ?", "Tower B " + UUID.randomUUID().toString().substring(0, 6), towerB.getId());
        fx.createUnit(towerB, "202");

        // A named user posts 201 (a new contract) and 113's renewal.
        posterId = namedAdmin("Test Poster");
        postedFrom = Instant.now();
        lease201 = post(towerB, "201", today.minusMonths(11), today.minusMonths(11), today.plusMonths(2));
        // Under notice, leaving in 20 days although the contract runs two months.
        jdbc.update("update leases set status = 'NOTICE_GIVEN', intended_move_out_date = ? where id = ?",
                today.plusDays(20), lease201);
        renewal113 = renewal.renew(toRenew, new RenewLeaseRequest(today, today.plusMonths(1).plusDays(1),
                today.plusMonths(13), null, false)).getId();
        fx.generateGrid(renewal113, 2, today.plusMonths(1).plusDays(1));
        posting.post(renewal113);
        postedTo = Instant.now();
        fx.asTenantAdmin();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ vacancy

    /**
     * A holdover occupies its unit; a terminated contract past its termination day and an expired one do not; a
     * contract starting next month reserves its unit. The card's figures are the Unit Status card's.
     */
    @Test
    void vacancyCountsHoldoversTerminationsAndReservationsAsTheUnitStatusCardDoes() {
        DashboardVacancyDTO v = portfolio.vacancy();
        DashboardSummaryDTO summary = dashboard.getSummary();

        assertThat(v.totalUnits()).isEqualTo(15).isEqualTo(summary.getTotalUnits());
        assertThat(v.occupiedUnits()).isEqualTo(9).isEqualTo(summary.getOccupiedUnits());
        assertThat(v.reservedUnits()).isEqualTo(1).isEqualTo(summary.getReservedUnits());
        assertThat(v.vacantUnits()).isEqualTo(4).isEqualTo(summary.getVacantUnits());
        assertThat(v.maintenanceUnits()).isEqualTo(1);
        assertThat(v.vacancyRate()).isCloseTo(4 * 100.0 / 15, within(1e-9));

        assertThat(v.buildings()).extracting(DashboardVacancyDTO.Building::propertyId)
                .containsExactly(towerA.getId(), towerB.getId());
        DashboardVacancyDTO.Building a = v.buildings().get(0);
        // 101, 105 (on hold), 108-113 occupied; 102, 106 (terminated), 107 (expired) vacant.
        assertThat(List.of(a.totalUnits(), a.occupiedUnits(), a.reservedUnits(), a.maintenanceUnits(), a.vacantUnits()))
                .containsExactly(13, 8, 1, 1, 3);
        assertThat(a.vacancyRate()).isCloseTo(3 * 100.0 / 13, within(1e-9));
        DashboardVacancyDTO.Building b = v.buildings().get(1);
        assertThat(List.of(b.totalUnits(), b.occupiedUnits(), b.vacantUnits())).containsExactly(2, 1, 1);
        assertThat(b.vacancyRate()).isEqualTo(50.0);
    }

    // ------------------------------------------------------------------ non-renewal

    @Test
    void nonRenewalCountsTheThreeSignalsAndHoldoversAndLeavesOutARenewalDraftedAndAnEndPastTheWindow() {
        NonRenewalBuildingsDTO three = portfolio.nonRenewals(null);
        assertThat(three.months()).isEqualTo(NonRenewalRule.DASHBOARD_MONTHS);
        assertThat(three.from()).isEqualTo(today);
        assertThat(three.to()).isEqualTo(today.plusMonths(3));
        assertThat(three.buildings()).extracting(NonRenewalBuildingsDTO.Building::propertyId)
                .containsExactly(towerA.getId(), towerB.getId());

        // 108 (marked), 109 (notice), 110 (move out) and 105, a marked holdover. Not 111 (renewal drafted), 112
        // (4 months), 107 (marked, but expired ten days ago: before the window).
        NonRenewalBuildingsDTO.Building a = three.buildings().get(0);
        assertThat(a.totalUnits()).isEqualTo(13);
        assertThat(a.nonRenewalUnits()).isEqualTo(4);
        assertThat(a.holdoverUnits()).isEqualTo(1);
        assertThat(a.percent()).isCloseTo(4 * 100.0 / 13, within(1e-9));
        // The latest leaving among the non-holdovers.
        assertThat(a.lastEnd()).isEqualTo(today.plusMonths(2));
        assertThat(a.monthsAhead()).isEqualTo(2);
        // 201's contract runs two months, but its renter leaves in 20 days: "next 1 month".
        NonRenewalBuildingsDTO.Building b = three.buildings().get(1);
        assertThat(List.of(b.totalUnits(), b.nonRenewalUnits(), b.holdoverUnits(), b.monthsAhead())).containsExactly(2, 1, 0, 1);
        assertThat(b.lastEnd()).isEqualTo(today.plusDays(20));
        assertThat(b.percent()).isEqualTo(50.0);

        // Six months reach 112 (4 months and 5 days: "next 5 months").
        NonRenewalBuildingsDTO.Building a6 = portfolio.nonRenewals(6).buildings().get(0);
        assertThat(a6.nonRenewalUnits()).isEqualTo(5);
        assertThat(a6.monthsAhead()).isEqualTo(5);

        // Deleting the drafted renewal puts 111 back.
        leaseService.deleteDraftLease(draftRenewal);
        assertThat(portfolio.nonRenewals(null).buildings().get(0).nonRenewalUnits()).isEqualTo(5);
    }

    @Test
    void monthsAheadRoundsUp() {
        LocalDate d = LocalDate.parse("2026-12-15");
        assertThat(NonRenewalRule.monthsAhead(d, d)).isEqualTo(1);
        assertThat(NonRenewalRule.monthsAhead(d, LocalDate.parse("2027-01-15"))).isEqualTo(1);
        assertThat(NonRenewalRule.monthsAhead(d, LocalDate.parse("2027-01-16"))).isEqualTo(2);
        assertThat(NonRenewalRule.monthsAhead(d, LocalDate.parse("2027-03-15"))).isEqualTo(3);
        assertThat(NonRenewalRule.monthsAhead(d, LocalDate.parse("2027-03-16"))).isEqualTo(4);
    }

    // ------------------------------------------------------------------ activities

    /**
     * Only postings: new contracts and renewals, newest first, with the posting user and time. A cut-over batch's
     * contract (amended since, so the journal posting_journal_id names carries no batch), a portfolio-workbook contract
     * and a renewal still in draft are not activities.
     */
    @Test
    void activitiesAreNewContractsAndRenewalsWithThePostingUserAndTime() {
        DashboardActivityPageDTO all = portfolio.activities(null, null, null, 0, 50);
        // The amendment really did repoint the cut-over contract at a journal without the batch.
        assertThat(amendedJournalBatch).hasSize(1).containsOnlyNulls();
        // 103, 105, 106, 108-113 and 201 new; 113's renewal.
        assertThat(all.totalElements()).isEqualTo(11);
        assertThat(all.content()).extracting(DashboardActivityPageDTO.Item::leaseId)
                .doesNotContain(importedLease, workbookLease, draftRenewal);
        assertThat(all.content()).filteredOn(i -> DashboardActivityPageDTO.RENEWAL.equals(i.type()))
                .extracting(DashboardActivityPageDTO.Item::leaseId).containsExactly(renewal113);
        assertThat(all.content()).extracting(DashboardActivityPageDTO.Item::type)
                .containsOnly(DashboardActivityPageDTO.NEW_CONTRACT, DashboardActivityPageDTO.RENEWAL);

        // Newest first: the renewal, then 201, both by the named user at the time they were posted.
        DashboardActivityPageDTO.Item first = all.content().get(0);
        DashboardActivityPageDTO.Item second = all.content().get(1);
        assertThat(first.leaseId()).isEqualTo(renewal113);
        assertThat(first.unitNumber()).isEqualTo("113");
        assertThat(first.propertyId()).isEqualTo(towerA.getId());
        assertThat(second.leaseId()).isEqualTo(lease201);
        assertThat(second.type()).isEqualTo(DashboardActivityPageDTO.NEW_CONTRACT);
        for (DashboardActivityPageDTO.Item i : List.of(first, second)) {
            assertThat(i.userId()).isEqualTo(posterId);
            assertThat(i.userName()).isEqualTo("Test Poster");
            assertThat(i.at()).isBetween(postedFrom, postedTo);
            assertThat(i.contractNo()).isNotBlank();
        }
        Instant stamped = jdbc.queryForObject("select posted_at from leases where id = ?", java.sql.Timestamp.class, renewal113)
                .toInstant();
        assertThat(first.at()).isEqualTo(stamped);
        // A poster with no user row (the fixture's anonymous admin) has no name, not someone else's.
        assertThat(all.content().get(2).userName()).isNull();
        for (int i = 1; i < all.content().size(); i++) {
            assertThat(all.content().get(i).at()).isBeforeOrEqualTo(all.content().get(i - 1).at());
        }
    }

    @Test
    void activitiesFilterByTypeAndDayAndPage() {
        assertThat(portfolio.activities(null, null, "renewal", 0, 50).totalElements()).isEqualTo(1);
        assertThat(portfolio.activities(null, null, "NEW_CONTRACT", 0, 50).totalElements()).isEqualTo(10);
        assertThat(portfolio.activities(today, today, null, 0, 50).totalElements()).isEqualTo(11);
        assertThat(portfolio.activities(today.plusDays(1), null, null, 0, 50).totalElements()).isZero();
        assertThat(portfolio.activities(null, today.minusDays(1), null, 0, 50).totalElements()).isZero();

        DashboardActivityPageDTO third = portfolio.activities(null, null, null, 2, 5);
        assertThat(third.content()).hasSize(1);
        assertThat(third.totalPages()).isEqualTo(3);
        assertThatThrownBy(() -> portfolio.activities(null, null, "PAYMENT", 0, 10))
                .isInstanceOf(BusinessRuleViolationException.class);
    }

    // ------------------------------------------------------------------ scope

    @Test
    void anotherOrganisationsBuildingsAndContractsNeverShow() {
        assertThat(portfolio.vacancy().buildings()).extracting(DashboardVacancyDTO.Building::propertyId)
                .doesNotContain(theirProperty);
        assertThat(portfolio.nonRenewals(12).buildings()).extracting(NonRenewalBuildingsDTO.Building::propertyId)
                .doesNotContain(theirProperty);
        DashboardActivityPageDTO all = portfolio.activities(null, null, null, 0, 100);
        assertThat(all.content()).extracting(DashboardActivityPageDTO.Item::leaseId).doesNotContain(theirLease);
        assertThat(all.content()).extracting(DashboardActivityPageDTO.Item::propertyId).doesNotContain(theirProperty);
        assertThat(all.totalElements()).isEqualTo(11);
    }

    /** A manager assigned to Tower B sees Tower B only, on every card; one assigned to nothing sees nothing. */
    @Test
    void aPropertyManagerSeesTheirAssignedBuildingsOnly() {
        asPropertyManagerFor(towerB.getId());
        DashboardVacancyDTO v = portfolio.vacancy();
        assertThat(v.buildings()).extracting(DashboardVacancyDTO.Building::propertyId).containsExactly(towerB.getId());
        assertThat(v.totalUnits()).isEqualTo(2).isEqualTo(dashboard.getSummary().getTotalUnits());
        assertThat(portfolio.nonRenewals(null).buildings()).extracting(NonRenewalBuildingsDTO.Building::propertyId)
                .containsExactly(towerB.getId());
        DashboardActivityPageDTO acts = portfolio.activities(null, null, null, 0, 50);
        assertThat(acts.content()).extracting(DashboardActivityPageDTO.Item::leaseId).containsExactly(lease201);
        assertThat(acts.totalElements()).isEqualTo(1);

        asPropertyManagerFor(null);
        assertThat(portfolio.vacancy().totalUnits()).isZero();
        assertThat(portfolio.nonRenewals(null).buildings()).isEmpty();
        assertThat(portfolio.activities(null, null, null, 0, 50).totalElements()).isZero();
    }

    // ------------------------------------------------------------------

    private UUID post(Property p, String unitNumber, LocalDate contractDate, LocalDate start, LocalDate end) {
        Unit u = fx.createUnit(p, unitNumber);
        return fx.postedLease(u, fx.createRenter("Test Tenant " + unitNumber), contractDate.minusDays(5), start, end,
                List.of(line("RENT", "12000")), 2, null).lease().getId();
    }

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
    }

    private UUID namedAdmin(String name) {
        User u = new User();
        u.setEmail("admin-" + UUID.randomUUID() + "@t.io");
        u.setName(name);
        u.setRole(UserRole.TENANT_ADMIN);
        u.setStatus(UserStatus.ACTIVE);
        u.setPasswordHash("x");
        u.setTenantId(fx.tenantId());
        UUID id = userRepo.save(u).getId();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(id.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_TENANT_ADMIN"))));
        return id;
    }

    private void asPropertyManagerFor(UUID propertyId) {
        User pm = new User();
        pm.setEmail("pm-" + UUID.randomUUID() + "@t.io");
        pm.setName("PM");
        pm.setRole(UserRole.PROPERTY_MANAGER);
        pm.setStatus(UserStatus.ACTIVE);
        pm.setPasswordHash("x");
        pm.setTenantId(fx.tenantId());
        UUID userId = userRepo.save(pm).getId();
        if (propertyId != null) {
            UserPropertyAssignment assignment = new UserPropertyAssignment();
            assignment.setUserId(userId);
            assignment.setPropertyId(propertyId);
            assignmentRepo.save(assignment);
        }
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_PROPERTY_MANAGER"))));
    }
}
