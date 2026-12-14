package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.DashboardSummaryDTO;
import com.datagami.rentaxis.api.dto.MonthlyCollectionDTO;
import com.datagami.rentaxis.api.dto.PortfolioPropertyDTO;
import com.datagami.rentaxis.api.dto.PortfolioUnitsPageDTO;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The portfolio dashboard's review findings (PR #538), on one building:
 *
 * <pre>
 *   07-01  occupied, and flagged MAINTENANCE (a leased unit keeps the flag)
 *   702    vacant              (floor "7", like 07-01)
 *   703    MAINTENANCE, no contract
 *   704    ACTIVE contract ending in 20 days         -- expiring
 *   705    NOTICE_GIVEN contract ending in 30 days   -- leaving, not "expiring" (the tiles' rule)
 *   706    RENEWED contract ending in 15 days, its renewal booked from day 16
 *   707    ACTIVE contract ending in 15 days, another renter booked from day 16
 *   708    TERMINATED contract, termination date in 10 days -- leaving
 *   709    MAINTENANCE, a contract starting next month      -- reserved, not maintenance
 * </pre>
 */
@SpringBootTest
class PortfolioDashboardEdgeCasesIT extends AbstractPostgresIT {

    @Autowired PortfolioDashboardService portfolio;
    @Autowired DashboardService dashboard;
    @Autowired LeasePostingService posting;
    @Autowired ChequeGenerationService generation;
    @Autowired LeaseService leaseService;
    @Autowired AccountService accountService;
    @Autowired LeaseRepository leaseRepo;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;
    @Autowired TransactionTemplate tx;

    private final LocalDate today = LocalDate.now();

    private LeaseTestFixtures fixtures;
    private Property building;
    private UUID leasedUnderMaintenance;

    @BeforeEach
    void setUp() {
        fixtures = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
        building = fixtures.createProperty("EDG");

        Unit u0701 = fixtures.createUnit(building, "07-01");
        lease(u0701, "Flagged Renter", today.minusMonths(2), today.minusMonths(2).plusYears(1).minusDays(1));
        u0701 = unitRepo.findById(u0701.getId()).orElseThrow();
        u0701.setStatus(UnitStatus.MAINTENANCE);
        unitRepo.save(u0701);
        leasedUnderMaintenance = u0701.getId();

        fixtures.createUnit(building, "702");
        Unit u703 = fixtures.createUnit(building, "703");
        u703.setStatus(UnitStatus.MAINTENANCE);
        unitRepo.save(u703);

        lease(fixtures.createUnit(building, "704"), "Ending Renter", endingOn(today.plusDays(20)), today.plusDays(20));

        UUID noticed = lease(fixtures.createUnit(building, "705"), "Leaving Renter", endingOn(today.plusDays(30)), today.plusDays(30));
        update(noticed, l -> l.setStatus(LeaseStatus.NOTICE_GIVEN));

        Unit u706 = fixtures.createUnit(building, "706");
        Renter staying = fixtures.createRenter("Staying Renter");
        UUID current = lease(u706, staying, endingOn(today.plusDays(15)), today.plusDays(15));
        UUID renewal = lease(u706, staying, today.plusDays(16), today.plusDays(16).plusYears(1).minusDays(1));
        update(renewal, l -> l.setRenewedFromLeaseId(current));
        update(current, l -> l.setStatus(LeaseStatus.RENEWED));

        Unit u707 = fixtures.createUnit(building, "707");
        lease(u707, "Outgoing Renter", endingOn(today.plusDays(15)), today.plusDays(15));
        lease(u707, "Incoming Renter", today.plusDays(16), today.plusDays(16).plusYears(1).minusDays(1));

        UUID terminated = lease(fixtures.createUnit(building, "708"), "Early Renter", today.minusMonths(3), today.minusMonths(3).plusYears(1).minusDays(1));
        update(terminated, l -> {
            l.setStatus(LeaseStatus.TERMINATED);
            l.setTerminatedOn(today.plusDays(10));
        });

        Unit u709 = fixtures.createUnit(building, "709");
        lease(u709, "Waiting Renter", today.plusMonths(1), today.plusMonths(1).plusYears(1).minusDays(1));
        u709 = unitRepo.findById(u709.getId()).orElseThrow();
        u709.setStatus(UnitStatus.MAINTENANCE);
        unitRepo.save(u709);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    private static LocalDate endingOn(LocalDate end) {
        return end.plusDays(1).minusYears(1);
    }

    private UUID lease(Unit unit, String renterName, LocalDate start, LocalDate end) {
        return lease(unit, fixtures.createRenter(renterName), start, end);
    }

    private UUID lease(Unit unit, Renter renter, LocalDate start, LocalDate end) {
        LocalDate contractDate = start.isAfter(today) ? today : start.minusDays(5);
        return fixtures.postedLease(unit, renter, contractDate, start, end, List.of(line("RENT", "48000")), 4, null)
                .lease().getId();
    }

    private void update(UUID leaseId, Consumer<com.datagami.rentaxis.domain.entity.Lease> change) {
        tx.executeWithoutResult(s -> {
            var l = leaseRepo.findById(leaseId).orElseThrow();
            change.accept(l);
            leaseRepo.save(l);
        });
    }

    private PortfolioPropertyDTO tile() {
        return portfolio.properties(null).stream().filter(t -> t.getId().equals(building.getId())).findFirst().orElseThrow();
    }

    private Map<String, PortfolioUnitsPageDTO.Row> rows() {
        return portfolio.units(building.getId(), null, null, null, 0, 100).content().stream()
                .collect(Collectors.toMap(PortfolioUnitsPageDTO.Row::unitNumber, r -> r));
    }

    /** Finding 1: a leased unit flagged MAINTENANCE is occupied, in the tile, the table and the summary alike. */
    @Test
    void aLeasedUnitUnderMaintenanceIsOccupiedNotCountedTwice() {
        PortfolioPropertyDTO t = tile();
        PortfolioUnitsPageDTO page = portfolio.units(building.getId(), null, null, null, 0, 100);

        assertThat(rows().get("07-01").status()).isEqualTo("OCCUPIED");
        assertThat(rows().get("709").status()).isEqualTo("RESERVED");
        assertThat(t.getTotalUnits()).isEqualTo(9);
        assertThat(t.getOccupiedUnits()).isEqualTo(6);
        assertThat(t.getReservedUnits()).isEqualTo(1);
        assertThat(t.getMaintenanceUnits()).isEqualTo(1);
        assertThat(t.getVacantUnits()).isEqualTo(1);
        assertThat(page.statusCounts()).containsEntry("OCCUPIED", t.getOccupiedUnits())
                .containsEntry("MAINTENANCE", t.getMaintenanceUnits())
                .containsEntry("VACANT", t.getVacantUnits())
                .containsEntry("RESERVED", t.getReservedUnits());

        DashboardSummaryDTO summary = dashboard.getSummary();
        List<PortfolioPropertyDTO> tiles = portfolio.properties(null);
        assertThat(tiles.stream().mapToInt(PortfolioPropertyDTO::getVacantUnits).sum()).isEqualTo(summary.getVacantUnits());
        assertThat(tiles.stream().mapToInt(PortfolioPropertyDTO::getOccupiedUnits).sum()).isEqualTo(summary.getOccupiedUnits());
        assertThat(tiles.stream().mapToInt(PortfolioPropertyDTO::getTotalUnits).sum()).isEqualTo(summary.getTotalUnits());
        assertThat(tiles.stream().mapToInt(PortfolioPropertyDTO::getReservedUnits).sum()).isEqualTo(summary.getReservedUnits());
        assertThat(leasedUnderMaintenance).isNotNull();
    }

    /** The same counts through a property manager's scope (the queries' {@code unrestricted = false} branch). */
    @Test
    void aPropertyManagersScopeCountsTheSameWay() {
        asPropertyManagerFor(building.getId());
        List<PortfolioPropertyDTO> tiles = portfolio.properties(null);
        assertThat(tiles).extracting(PortfolioPropertyDTO::getId).containsExactly(building.getId());
        PortfolioPropertyDTO t = tiles.get(0);
        assertThat(t.getTotalUnits()).isEqualTo(9);
        assertThat(t.getOccupiedUnits()).isEqualTo(6);
        assertThat(t.getReservedUnits()).isEqualTo(1);
        assertThat(t.getMaintenanceUnits()).isEqualTo(1);
        assertThat(t.getVacantUnits()).isEqualTo(1);

        DashboardSummaryDTO summary = dashboard.getSummary();
        assertThat(summary.getTotalUnits()).isEqualTo(9);
        assertThat(summary.getOccupiedUnits()).isEqualTo(6);
        assertThat(summary.getReservedUnits()).isEqualTo(1);
        assertThat(summary.getVacantUnits()).isEqualTo(1);
        List<MonthlyCollectionDTO> series = dashboard.getMonthlyCollections();
        assertThat(series.get(series.size() - 1).pending()).isEqualByComparingTo(summary.getPendingThisMonthAmount());
        assertThat(series.get(series.size() - 1).pending()).isEqualByComparingTo(t.getPendingThisMonth());

        // A manager of nothing sees nothing, in the series too.
        asPropertyManagerFor(null);
        assertThat(portfolio.properties(null)).isEmpty();
        assertThat(dashboard.getMonthlyCollections()).allSatisfy(m -> assertThat(m.pending()).isEqualByComparingTo("0"));
    }

    /** Finding 2: the row note and the tile's 90-day count use one rule (ACTIVE, ending in the window). */
    @Test
    void expiringIsOneRuleForTheNoteAndTheCount() {
        Map<String, PortfolioUnitsPageDTO.Row> rows = rows();
        assertThat(rows.get("704").note()).isEqualTo("EXPIRING");
        assertThat(rows.get("704").noteDate()).isEqualTo(today.plusDays(20));
        // Notice given and terminated early: "leaving", on the day the tenancy ends, not "expiring".
        assertThat(rows.get("705").note()).isEqualTo("LEAVING");
        assertThat(rows.get("705").noteDate()).isEqualTo(today.plusDays(30));
        assertThat(rows.get("708").note()).isEqualTo("LEAVING");
        assertThat(rows.get("708").noteDate()).isEqualTo(today.plusDays(10));
        assertThat(rows.get("708").contractEnd()).isEqualTo(today.plusDays(10));
        // 704 and 707 (707's note names the next contract instead); not 705 (notice given),
        // 706 (renewed) or 708 (terminated).
        assertThat(tile().getExpiringIn90Days()).isEqualTo(2);
        assertThat(tile().getExpiringIn30Days()).isEqualTo(2);
    }

    /** Finding 3: "Renewal" only for the current contract's own renewal; another renter's booking is the next contract. */
    @Test
    void aRenewalIsNamedOnlyWhenTheNextContractRenewsThisOne() {
        Map<String, PortfolioUnitsPageDTO.Row> rows = rows();
        assertThat(rows.get("706").note()).isEqualTo("RENEWAL_BOOKED");
        assertThat(rows.get("706").noteDate()).isEqualTo(today.plusDays(16));
        assertThat(rows.get("706").tenantNameEn()).isEqualTo("Staying Renter");
        assertThat(rows.get("707").note()).isEqualTo("NEXT_CONTRACT");
        assertThat(rows.get("707").noteDate()).isEqualTo(today.plusDays(16));
        assertThat(rows.get("707").tenantNameEn()).isEqualTo("Outgoing Renter");
    }

    /** Finding 4: "07-01" and "702" are both on floor 7 — one option, and the filter finds both. */
    @Test
    void floorsWrittenDifferentlyAreOneFloor() {
        PortfolioUnitsPageDTO all = portfolio.units(building.getId(), null, null, null, 0, 100);
        assertThat(all.floors()).containsExactly("7");
        PortfolioUnitsPageDTO seventh = portfolio.units(building.getId(), "7", null, null, 0, 100);
        assertThat(seventh.totalElements()).isEqualTo(9);
        assertThat(seventh.content()).extracting(PortfolioUnitsPageDTO.Row::unitNumber).contains("07-01", "702");
    }

    /** Finding 7: a page past the end is the last page, so the footer never reads "21–12 of 12". */
    @Test
    void aPagePastTheEndIsTheLastPage() {
        PortfolioUnitsPageDTO page = portfolio.units(building.getId(), null, "OCCUPIED", null, 7, 4);
        assertThat(page.totalElements()).isEqualTo(6);
        assertThat(page.totalPages()).isEqualTo(2);
        assertThat(page.page()).isEqualTo(1);
        assertThat(page.content()).hasSize(2);

        PortfolioUnitsPageDTO none = portfolio.units(building.getId(), "9", null, null, 4, 2);
        assertThat(none.totalElements()).isZero();
        assertThat(none.page()).isZero();
        assertThat(none.content()).isEmpty();
    }

    /** Finding 5: the pending sparkline's month is the pending card's figure. */
    @Test
    void theMonthlySeriesCarriesThePendingCardsFigure() {
        DashboardSummaryDTO summary = dashboard.getSummary();
        List<MonthlyCollectionDTO> series = dashboard.getMonthlyCollections();
        MonthlyCollectionDTO thisMonth = series.get(series.size() - 1);
        assertThat(thisMonth.ym()).isEqualTo(YearMonth.from(today).toString());
        assertThat(thisMonth.pending()).isEqualByComparingTo(summary.getPendingThisMonthAmount());

        YearMonth last = YearMonth.from(today).minusMonths(1);
        List<MonthlyCollectionDTO> lastSeries = dashboard.getMonthlyCollections(last);
        assertThat(lastSeries.get(lastSeries.size() - 1).pending())
                .isEqualByComparingTo(dashboard.getSummary(last).getPendingThisMonthAmount());
        assertThat(series.stream().map(MonthlyCollectionDTO::pending).reduce(BigDecimal.ZERO, BigDecimal::add).signum()).isPositive();
    }

    private void asPropertyManagerFor(UUID propertyId) {
        User pm = new User();
        pm.setEmail("pm-" + UUID.randomUUID() + "@t.io");
        pm.setName("PM");
        pm.setRole(UserRole.PROPERTY_MANAGER);
        pm.setStatus(UserStatus.ACTIVE);
        pm.setPasswordHash("x");
        pm.setTenantId(fixtures.tenantId());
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
