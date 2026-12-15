package com.datagami.rentaxis.api.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Home's "Non Renewal Buildings" card (client request, 15 Dec 2026): the buildings with at least
 * one non-renewal unit whose contract ends in {@code [from, to]} (today to today + {@code months}),
 * by {@code NonRenewalRule}'s definition.
 */
public record NonRenewalBuildingsDTO(int months, LocalDate from, LocalDate to, List<Building> buildings) {

    /**
     * A building: its units, the non-renewal ones, their share (non-renewal ÷ total × 100), the latest
     * end among them and that end in whole months from today, rounded up ("Expiring in next N months").
     */
    public record Building(
            UUID propertyId,
            String nameEn,
            String nameAr,
            int totalUnits,
            int nonRenewalUnits,
            double percent,
            LocalDate lastEnd,
            int monthsAhead) {
    }
}
