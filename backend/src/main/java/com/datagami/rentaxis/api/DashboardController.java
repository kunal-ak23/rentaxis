package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.DashboardActivityPageDTO;
import com.datagami.rentaxis.api.dto.DashboardBriefDTO;
import com.datagami.rentaxis.api.dto.DashboardChequeReturnsDTO;
import com.datagami.rentaxis.api.dto.DashboardRenewalActivityDTO;
import com.datagami.rentaxis.api.dto.DashboardRenewalsDTO;
import com.datagami.rentaxis.api.dto.DashboardSummaryDTO;
import com.datagami.rentaxis.api.dto.DashboardVacancyDTO;
import com.datagami.rentaxis.api.dto.MonthlyCollectionDTO;
import com.datagami.rentaxis.api.dto.NonRenewalBuildingsDTO;
import com.datagami.rentaxis.api.dto.PortfolioPropertyDTO;
import com.datagami.rentaxis.api.dto.PortfolioUnitsPageDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.DashboardService;
import com.datagami.rentaxis.core.service.HomeTabsService;
import com.datagami.rentaxis.core.service.PortfolioDashboardService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/dashboard")
public class DashboardController {

    static final String HOME_ROLES =
            "hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')";

    private final DashboardService dashboardService;
    private final PortfolioDashboardService portfolioDashboardService;
    private final HomeTabsService homeTabsService;

    /**
     * Home's tiles. ACCOUNTANT is admitted (sandbox role test M4): the role already
     * reads every lease and the whole cheque register tenant-wide
     * ({@code LeaseAccessPolicy} treats it as tenant-wide), so these totals are the
     * same figures in one place, and the Hibernate tenant filter still bounds them
     * to the caller's organisation. TENANT_USER, RENTER and SECURITY_GUARD stay
     * refused. Mirrored on the web by {@code canViewDashboardSummary}.
     */
    @GetMapping("/summary")
    @PreAuthorize(HOME_ROLES)
    public DashboardSummaryDTO getSummary(@RequestParam(required = false) String month) {
        YearMonth m = parseMonth(month);
        return m == null ? dashboardService.getSummary() : dashboardService.getSummary(m);
    }

    /** Twelve months of expected vs collected for the dashboard chart, ending with {@code month} (default: this month). */
    @GetMapping("/monthly-collections")
    @PreAuthorize(HOME_ROLES)
    public List<MonthlyCollectionDTO> getMonthlyCollections(@RequestParam(required = false) String month) {
        YearMonth m = parseMonth(month);
        return m == null ? dashboardService.getMonthlyCollections() : dashboardService.getMonthlyCollections(m);
    }

    /**
     * The portfolio dashboard's building tiles: each property the caller may see with
     * its occupancy and {@code month}'s money, on the summary's definitions. Same roles
     * and the same property scope as the summary, so the tiles add up to its cards.
     */
    @GetMapping("/properties")
    @PreAuthorize(HOME_ROLES)
    public List<PortfolioPropertyDTO> getProperties(@RequestParam(required = false) String month) {
        return portfolioDashboardService.properties(parseMonth(month));
    }

    /** One property's units for the dashboard's unit table, filtered and paged. A property the caller cannot see is a 404. */
    @GetMapping("/properties/{propertyId}/units")
    @PreAuthorize(HOME_ROLES)
    public PortfolioUnitsPageDTO getPropertyUnits(@PathVariable UUID propertyId,
                                                  @RequestParam(required = false) String floor,
                                                  @RequestParam(required = false) String status,
                                                  @RequestParam(required = false) UUID buildingId,
                                                  @RequestParam(defaultValue = "0") int page,
                                                  @RequestParam(defaultValue = "10") int size) {
        return portfolioDashboardService.units(propertyId, floor, status, buildingId, page, size);
    }

    /**
     * Home's "Building-wise Vacancy" card: units by occupancy today, overall and per building, on the Unit Status
     * card's definitions. Same roles and property scope as the summary.
     */
    @GetMapping("/vacancy")
    @PreAuthorize(HOME_ROLES)
    public DashboardVacancyDTO getVacancy() {
        return portfolioDashboardService.vacancy();
    }

    /**
     * Home's "Non Renewal Buildings" card: the buildings with non-renewal units whose contracts end within
     * {@code months} (default 3, at most 12), by {@code NonRenewalRule}. Same roles and property scope as the summary.
     */
    @GetMapping("/non-renewals")
    @PreAuthorize(HOME_ROLES)
    public NonRenewalBuildingsDTO getNonRenewals(@RequestParam(required = false) Integer months) {
        return portfolioDashboardService.nonRenewals(months);
    }

    /**
     * Home's "Daily Activities": new contracts and renewals as they were posted, newest first, paged; optionally
     * between two days (inclusive, Dubai) and of one type ({@code NEW_CONTRACT} or {@code RENEWAL}). Same roles and
     * property scope as the summary.
     */
    @GetMapping("/activities")
    @PreAuthorize(HOME_ROLES)
    public DashboardActivityPageDTO getActivities(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String type,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        return portfolioDashboardService.activities(from, to, type, page, size);
    }

    /**
     * Home's Brief tab (client meeting, 16 Dec 2026): headline figures against the first of the month and one row
     * per building (units, renewals pending by month, expired contracts, legal cases, returned cheques, today's
     * contracts, renewal notices). Same roles and property scope as the summary.
     */
    @GetMapping("/brief")
    @PreAuthorize(HOME_ROLES)
    public DashboardBriefDTO getBrief() {
        return homeTabsService.brief();
    }

    /**
     * Home's Leasing &amp; renewals tab: contracts ending in the next {@code days} (default 100) by where their renewal
     * stands, overall, per property manager and per building, with the renewal notices pending. Same roles and
     * property scope as the summary.
     */
    @GetMapping("/renewals")
    @PreAuthorize(HOME_ROLES)
    public DashboardRenewalsDTO getRenewals(@RequestParam(required = false) Integer days) {
        return homeTabsService.renewals(days);
    }

    /** Who drafted and who posted the renewals of a period (default this month), and who marked contracts not renewing. */
    @GetMapping("/renewal-activity")
    @PreAuthorize(HOME_ROLES)
    public DashboardRenewalActivityDTO getRenewalActivity(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return homeTabsService.renewalActivity(from, to);
    }

    /**
     * Home's Cheque returns tab: returned cheques of {@code [from, to]} (default this calendar year): opening,
     * returned, collected, outstanding with its ageing from the bounce day, per building. Same roles and property
     * scope as the summary.
     */
    @GetMapping("/cheque-returns")
    @PreAuthorize(HOME_ROLES)
    public DashboardChequeReturnsDTO getChequeReturns(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return homeTabsService.chequeReturns(from, to);
    }

    /** {@code YYYY-MM}, or null (this month) when the caller says nothing. */
    private static YearMonth parseMonth(String month) {
        if (month == null || month.isBlank()) {
            return null;
        }
        try {
            return YearMonth.parse(month.trim());
        } catch (DateTimeParseException e) {
            throw new BusinessRuleViolationException("month must be in YYYY-MM form, not '" + month + "'");
        }
    }
}
