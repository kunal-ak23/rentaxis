package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.DashboardSummaryDTO;
import com.datagami.rentaxis.api.dto.PortfolioPropertyDTO;
import com.datagami.rentaxis.api.dto.PortfolioUnitsPageDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The portfolio dashboard's tiles are the summary's cards, split by property.
 *
 * <p>Two properties in one organisation — one with an occupied, a vacant, a reserved
 * and a maintenance unit and a cheque cleared this month; one with a contract ending
 * within 30 days and three units on two floors — and a second organisation with a
 * contract of its own. The tiles must add up to {@code getSummary()} field by field,
 * the other organisation must be in neither, and its property id must be "not found".</p>
 */
@SpringBootTest
class PortfolioDashboardServiceIT extends AbstractPostgresIT {

    @Autowired PortfolioDashboardService portfolio;
    @Autowired DashboardService dashboard;
    @Autowired ChequeService chequeService;
    @Autowired LeasePostingService posting;
    @Autowired ChequeGenerationService generation;
    @Autowired LeaseService leaseService;
    @Autowired AccountService accountService;
    @Autowired ChequeRepository chequeRepo;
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
    private final LocalDate thisMonth = today.withDayOfMonth(1);

    private LeaseTestFixtures fixtures;
    private Property first;
    private Property second;
    private UUID theirProperty;
    private UUID occupiedLeaseId;

    @BeforeEach
    void setUp() {
        // The other organisation first: bootstrap leaves the last one current.
        LeaseTestFixtures them = fixtures();
        them.postedLease(thisMonth.minusMonths(2).minusDays(10), thisMonth.minusMonths(2),
                thisMonth.minusMonths(2).plusYears(1).minusDays(1), List.of(line("RENT", "90000")), 12, null);
        theirProperty = them.property().getId();
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();

        fixtures = fixtures();
        first = fixtures.property();
        // 101: occupied — twelve monthly cheques from the first of the month two months back.
        occupiedLeaseId = fixtures.postedLease(thisMonth.minusMonths(2).minusDays(10), thisMonth.minusMonths(2),
                thisMonth.minusMonths(2).plusYears(1).minusDays(1), List.of(line("RENT", "60000")), 12, null)
                .lease().getId();
        fixtures.createUnit(first, "102"); // vacant
        Unit reservedUnit = fixtures.createUnit(first, "103");
        Renter booked = fixtures.createRenter("Booked Renter");
        fixtures.postedLease(reservedUnit, booked, today, thisMonth.plusMonths(1),
                thisMonth.plusMonths(1).plusYears(1).minusDays(1), List.of(line("RENT", "48000")), 4, null);
        Unit down = fixtures.createUnit(first, "104");
        down.setStatus(UnitStatus.MAINTENANCE);
        unitRepo.save(down);

        second = fixtures.createProperty("SEC");
        Unit ending = fixtures.createUnit(second, "07-01");
        fixtures.createUnit(second, "07-02");
        fixtures.createUnit(second, "08-01");
        Renter leaving = fixtures.createRenter("Leaving Renter");
        fixtures.postedLease(ending, leaving, thisMonth.minusMonths(11).minusDays(5), thisMonth.minusMonths(11),
                today.plusDays(20), List.of(line("RENT", "36000")), 4, null);

        // One of this month's cheques banked and cleared: "collected" is not zero.
        Cheque due = tx.execute(s -> chequeRepo.findByLease_IdOrderBySeqNoAsc(occupiedLeaseId)).stream()
                .filter(c -> thisMonth.equals(c.getChequeDate()) && c.getStatus() == ChequeStatus.REGISTERED)
                .findFirst().orElseThrow();
        chequeService.deposit(due.getId(), ChequeActionRequest.on(today));
        chequeService.clear(due.getId(), ChequeActionRequest.on(today));
    }

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @Test
    void theTilesAddUpToTheSummaryCards() {
        DashboardSummaryDTO summary = dashboard.getSummary();
        List<PortfolioPropertyDTO> tiles = portfolio.properties(null);

        assertThat(tiles).extracting(PortfolioPropertyDTO::getId).containsExactly(first.getId(), second.getId());
        assertThat(sumInt(tiles, PortfolioPropertyDTO::getTotalUnits)).isEqualTo(summary.getTotalUnits()).isEqualTo(7);
        assertThat(sumInt(tiles, PortfolioPropertyDTO::getOccupiedUnits)).isEqualTo(summary.getOccupiedUnits()).isEqualTo(2);
        assertThat(sumInt(tiles, PortfolioPropertyDTO::getReservedUnits)).isEqualTo(summary.getReservedUnits()).isEqualTo(1);
        assertThat(sumInt(tiles, PortfolioPropertyDTO::getVacantUnits)).isEqualTo(summary.getVacantUnits()).isEqualTo(3);
        assertThat(sumInt(tiles, PortfolioPropertyDTO::getExpiringIn30Days)).isEqualTo(summary.getExpiringLeases()).isEqualTo(1);
        assertThat(sum(tiles, PortfolioPropertyDTO::getDueThisMonth)).isEqualByComparingTo(summary.getDueThisMonth());
        assertThat(sum(tiles, PortfolioPropertyDTO::getCollectedThisMonth)).isEqualByComparingTo(summary.getCollectedForThisMonth());
        assertThat(sum(tiles, PortfolioPropertyDTO::getPendingThisMonth)).isEqualByComparingTo(summary.getPendingThisMonthAmount());
        assertThat(sum(tiles, PortfolioPropertyDTO::getOverdueAmount)).isEqualByComparingTo(summary.getOverdueAmount());

        // Not vacuous: the money is there to be got wrong.
        assertThat(summary.getCollectedForThisMonth()).isEqualByComparingTo("5000");
        assertThat(summary.getDueThisMonth().signum()).isPositive();
        assertThat(summary.getOverdueAmount().signum()).isPositive();
    }

    @Test
    void eachTileCarriesItsOwnPropertysFigures() {
        List<PortfolioPropertyDTO> tiles = portfolio.properties(null);
        PortfolioPropertyDTO a = tiles.get(0);
        assertThat(a.getTotalUnits()).isEqualTo(4);
        assertThat(a.getOccupiedUnits()).isEqualTo(1);
        assertThat(a.getReservedUnits()).isEqualTo(1);
        assertThat(a.getMaintenanceUnits()).isEqualTo(1);
        assertThat(a.getVacantUnits()).isEqualTo(1);
        assertThat(a.getOccupancyRate()).isEqualTo(25.0);
        assertThat(a.getCollectedThisMonth()).isEqualByComparingTo("5000");
        assertThat(a.getDueThisMonth()).isEqualByComparingTo("5000");
        assertThat(a.getCollectedLastMonth()).isEqualByComparingTo("0");
        assertThat(a.getDueLastMonth()).isEqualByComparingTo("5000");
        assertThat(a.getExpiringIn90Days()).isZero();

        PortfolioPropertyDTO b = tiles.get(1);
        assertThat(b.getTotalUnits()).isEqualTo(3);
        assertThat(b.getOccupiedUnits()).isEqualTo(1);
        assertThat(b.getVacantUnits()).isEqualTo(2);
        assertThat(b.getExpiringIn30Days()).isEqualTo(1);
        assertThat(b.getExpiringIn90Days()).isEqualTo(1);
    }

    /** A picked month moves the month's money and the comparison with the month before, on the summary's terms. */
    @Test
    void aPickedMonthMatchesTheSummaryForThatMonth() {
        YearMonth last = YearMonth.from(today).minusMonths(1);
        DashboardSummaryDTO summary = dashboard.getSummary(last);
        List<PortfolioPropertyDTO> tiles = portfolio.properties(last);

        assertThat(sum(tiles, PortfolioPropertyDTO::getDueThisMonth)).isEqualByComparingTo(summary.getDueThisMonth());
        assertThat(sum(tiles, PortfolioPropertyDTO::getCollectedThisMonth)).isEqualByComparingTo(summary.getCollectedForThisMonth());
        assertThat(sum(tiles, PortfolioPropertyDTO::getPendingThisMonth)).isEqualByComparingTo(summary.getPendingThisMonthAmount());
        assertThat(tiles.get(0).getDueThisMonth()).isEqualByComparingTo("5000");
        // This month's clearance is the picked month's "next" month: not in it.
        assertThat(tiles.get(0).getCollectedThisMonth()).isEqualByComparingTo("0");
    }

    @Test
    void anotherOrganisationsPropertyIsNeitherATileNorReadable() {
        assertThat(portfolio.properties(null)).extracting(PortfolioPropertyDTO::getId).doesNotContain(theirProperty);
        assertThatThrownBy(() -> portfolio.units(theirProperty, null, null, null, 0, 10))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> portfolio.units(UUID.randomUUID(), null, null, null, 0, 10))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void theUnitTableClassifiesEachUnitAndNamesItsContract() {
        PortfolioUnitsPageDTO page = portfolio.units(first.getId(), null, null, null, 0, 10);
        assertThat(page.totalElements()).isEqualTo(4);
        assertThat(page.statusCounts()).containsEntry("OCCUPIED", 1).containsEntry("RESERVED", 1)
                .containsEntry("VACANT", 1).containsEntry("MAINTENANCE", 1);
        assertThat(page.content()).extracting(PortfolioUnitsPageDTO.Row::unitNumber).containsExactly("101", "102", "103", "104");
        assertThat(page.content()).extracting(PortfolioUnitsPageDTO.Row::status)
                .containsExactly("OCCUPIED", "VACANT", "RESERVED", "MAINTENANCE");
        assertThat(page.content()).extracting(PortfolioUnitsPageDTO.Row::note)
                .containsExactly(null, "READY_TO_LEASE", "BOOKING", "UNDER_MAINTENANCE");

        PortfolioUnitsPageDTO.Row occupied = page.content().get(0);
        assertThat(occupied.contractId()).isEqualTo(occupiedLeaseId);
        assertThat(occupied.tenantNameEn()).isEqualTo("Test Renter");
        assertThat(occupied.contractEnd()).isEqualTo(thisMonth.minusMonths(2).plusYears(1).minusDays(1));
        assertThat(occupied.monthlyRent()).isEqualByComparingTo("5000.00");
        assertThat(occupied.floor()).isEqualTo("1");

        PortfolioUnitsPageDTO.Row reserved = page.content().get(2);
        assertThat(reserved.tenantNameEn()).isEqualTo("Booked Renter");
        assertThat(reserved.noteDate()).isEqualTo(thisMonth.plusMonths(1));
        assertThat(page.content().get(1).contractId()).isNull();
    }

    @Test
    void theUnitTableFiltersByFloorAndStatusAndPages() {
        PortfolioUnitsPageDTO all = portfolio.units(second.getId(), null, null, null, 0, 2);
        assertThat(all.totalElements()).isEqualTo(3);
        assertThat(all.totalPages()).isEqualTo(2);
        assertThat(all.floors()).containsExactly("07", "08");
        assertThat(all.content()).extracting(PortfolioUnitsPageDTO.Row::unitNumber).containsExactly("07-01", "07-02");
        assertThat(all.content().get(0).note()).isEqualTo("EXPIRING");
        assertThat(all.content().get(0).noteDate()).isEqualTo(today.plusDays(20));

        assertThat(portfolio.units(second.getId(), null, null, null, 1, 2).content())
                .extracting(PortfolioUnitsPageDTO.Row::unitNumber).containsExactly("08-01");
        assertThat(portfolio.units(second.getId(), "08", null, null, 0, 10).content())
                .extracting(PortfolioUnitsPageDTO.Row::unitNumber).containsExactly("08-01");
        PortfolioUnitsPageDTO vacantOn7 = portfolio.units(second.getId(), "07", "vacant", null, 0, 10);
        assertThat(vacantOn7.content()).extracting(PortfolioUnitsPageDTO.Row::unitNumber).containsExactly("07-02");
        // The counts are the property's, before any filter.
        assertThat(vacantOn7.statusCounts()).containsEntry("VACANT", 2).containsEntry("OCCUPIED", 1);
    }

    /** A manager assigned to one property sees that tile only, and the other property's units are "not found". */
    @Test
    void aPropertyManagerSeesTheirOwnPropertyOnly() {
        asPropertyManagerFor(second.getId());
        List<PortfolioPropertyDTO> tiles = portfolio.properties(null);
        assertThat(tiles).extracting(PortfolioPropertyDTO::getId).containsExactly(second.getId());
        DashboardSummaryDTO summary = dashboard.getSummary();
        assertThat(tiles.get(0).getTotalUnits()).isEqualTo(summary.getTotalUnits());
        assertThat(tiles.get(0).getOverdueAmount()).isEqualByComparingTo(summary.getOverdueAmount());
        assertThatThrownBy(() -> portfolio.units(first.getId(), null, null, null, 0, 10))
                .isInstanceOf(NotFoundException.class);
        assertThat(portfolio.units(second.getId(), null, null, null, 0, 10).totalElements()).isEqualTo(3);

        asPropertyManagerFor(null);
        assertThat(portfolio.properties(null)).isEmpty();
    }

    // ------------------------------------------------------------------

    private static int sumInt(List<PortfolioPropertyDTO> tiles, Function<PortfolioPropertyDTO, Integer> f) {
        return tiles.stream().mapToInt(f::apply).sum();
    }

    private static BigDecimal sum(List<PortfolioPropertyDTO> tiles, Function<PortfolioPropertyDTO, BigDecimal> f) {
        return tiles.stream().map(f).reduce(BigDecimal.ZERO, BigDecimal::add);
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
