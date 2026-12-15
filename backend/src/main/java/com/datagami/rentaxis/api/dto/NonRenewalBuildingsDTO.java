package com.datagami.rentaxis.api.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Home's "Non Renewal Buildings" card (client request, 15 Dec 2026): the buildings with at least
 * one non-renewal unit whose contract leaves in {@code [from, to]} (today to today + {@code months}),
 * or a holdover with a non-renewal signal, by {@code NonRenewalRule}'s definition.
 */
public record NonRenewalBuildingsDTO(int months, LocalDate from, LocalDate to, List<Building> buildings) {

    /**
     * A building: its units, the non-renewal ones (holdovers included), their share (non-renewal ÷ total
     * × 100), how many of them are holdovers ("Holdover"), and the latest day a non-holdover one leaves
     * with that day in whole months from today, rounded up ("Expiring in next N months"); both null and 0
     * when every one is a holdover.
     */
    public record Building(
            UUID propertyId,
            String nameEn,
            String nameAr,
            int totalUnits,
            int nonRenewalUnits,
            double percent,
            int holdoverUnits,
            LocalDate lastEnd,
            int monthsAhead) {
    }
}
