package com.datagami.rentaxis.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Home's "Daily Activities" (client request, 15 Dec 2026): new contracts and renewals as they went
 * on the books, newest first, one page at a time ({@code PortfolioDashboardService#activities}).
 */
public record DashboardActivityPageDTO(List<Item> content, int page, int size, long totalElements, int totalPages) {

    /** {@code NEW_CONTRACT} or {@code RENEWAL}. */
    public static final String NEW_CONTRACT = "NEW_CONTRACT";
    public static final String RENEWAL = "RENEWAL";

    /**
     * One posting: when ({@code at}, the contract's {@code posted_at}) and by whom ({@code posted_by};
     * {@code userName} is the user's name, else e-mail, {@code null} when the user is unknown), what
     * ({@code type}) and on which unit of which building.
     */
    public record Item(
            UUID leaseId,
            Instant at,
            UUID userId,
            String userName,
            String type,
            String contractNo,
            String unitNumber,
            UUID propertyId,
            String propertyNameEn,
            String propertyNameAr,
            String tenantNameEn,
            String tenantNameAr) {
    }
}
