package com.datagami.rentaxis.api.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One page of a property's units for the portfolio dashboard, with what the
 * filters offer ({@code floors}, {@code buildings}) and the property's unit count
 * per status before any filter.
 */
public record PortfolioUnitsPageDTO(
        List<Row> content,
        int page,
        int size,
        long totalElements,
        int totalPages,
        List<String> floors,
        List<BuildingOption> buildings,
        Map<String, Integer> statusCounts) {

    /**
     * A unit and the contract that explains it today. {@code status} is OCCUPIED,
     * RESERVED, VACANT or MAINTENANCE by the summary's definitions; {@code note} is a
     * code the client words (READY_TO_LEASE, BOOKING, EXPIRING, RENEWAL_BOOKED,
     * UNDER_MAINTENANCE) with {@code noteDate} the date it refers to.
     * {@code monthlyRent} is the contract's rent per month as the contract states it
     * ({@code LeaseService.monthlyRentOf}), not recognised revenue.
     */
    public record Row(
            UUID unitId,
            String unitNumber,
            UUID buildingId,
            String buildingNameEn,
            String buildingNameAr,
            String floor,
            String status,
            UUID contractId,
            String tenantNameEn,
            String tenantNameAr,
            LocalDate contractStart,
            LocalDate contractEnd,
            BigDecimal monthlyRent,
            String note,
            LocalDate noteDate) {
    }

    public record BuildingOption(UUID id, String nameEn, String nameAr) {
    }
}
