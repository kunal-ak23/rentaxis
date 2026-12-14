package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.DashboardSummaryDTO;
import com.datagami.rentaxis.api.dto.MonthlyCollectionDTO;
import com.datagami.rentaxis.api.dto.PortfolioPropertyDTO;
import com.datagami.rentaxis.api.dto.PortfolioUnitsPageDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.DashboardService;
import com.datagami.rentaxis.core.service.PortfolioDashboardService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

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
