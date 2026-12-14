package com.datagami.rentaxis.api.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * One tile of the portfolio dashboard: a property (what the landlord calls a
 * building) with its occupancy and the month's money.
 *
 * <p>Every figure uses the definition {@code GET /dashboard/summary} uses, so the
 * tiles add up to the portfolio cards above them: occupied is a posted contract
 * covering today, reserved is one starting later on a unit nothing covers today,
 * vacant is the rest less maintenance; due and collected are the month's live
 * rows by cheque date (collected: of those, cleared), pending is the month's rows
 * still outstanding, overdue is the register's overdue rule.</p>
 */
@Data
public class PortfolioPropertyDTO {
    private UUID id;
    private String nameEn;
    private String nameAr;
    private String code;
    /** Buildings (towers) recorded under the property; 0 when its units name none. */
    private int buildings;

    private int totalUnits;
    private int occupiedUnits;
    private int reservedUnits;
    private int vacantUnits;
    private int maintenanceUnits;
    private double occupancyRate;
    /** ACTIVE contracts ending within 30 days, today included (the summary's tile). */
    private int expiringIn30Days;
    /** ACTIVE contracts ending within 90 days, today included. */
    private int expiringIn90Days;

    private BigDecimal dueThisMonth = BigDecimal.ZERO;
    private BigDecimal collectedThisMonth = BigDecimal.ZERO;
    private BigDecimal dueLastMonth = BigDecimal.ZERO;
    private BigDecimal collectedLastMonth = BigDecimal.ZERO;
    private BigDecimal pendingThisMonth = BigDecimal.ZERO;
    private BigDecimal overdueAmount = BigDecimal.ZERO;
}
