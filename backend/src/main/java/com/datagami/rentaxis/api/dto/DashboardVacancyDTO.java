package com.datagami.rentaxis.api.dto;

import java.util.List;
import java.util.UUID;

/**
 * Home's "Building-wise Vacancy" card (client request, 15 Dec 2026): the portfolio's units by
 * occupancy, with each building's (property's) vacancy, on the Unit Status card's definitions
 * ({@code PortfolioDashboardService#vacancy}). The four counts add up to {@code totalUnits};
 * {@code vacancyRate} is vacant ÷ total × 100 (0 when there are no units).
 */
public record DashboardVacancyDTO(
        int totalUnits,
        int occupiedUnits,
        int vacantUnits,
        int reservedUnits,
        int maintenanceUnits,
        double vacancyRate,
        List<Building> buildings) {

    /** One building's counts, the same four as the portfolio's. */
    public record Building(
            UUID propertyId,
            String nameEn,
            String nameAr,
            int totalUnits,
            int occupiedUnits,
            int vacantUnits,
            int reservedUnits,
            int maintenanceUnits,
            double vacancyRate) {
    }
}
