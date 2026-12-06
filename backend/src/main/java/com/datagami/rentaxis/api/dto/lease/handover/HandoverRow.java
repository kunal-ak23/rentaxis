package com.datagami.rentaxis.api.dto.lease.handover;

import com.datagami.rentaxis.domain.entity.enums.HandoverStage;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** A row of the contract-files list: the contract, where its file is, and since when. */
public record HandoverRow(
        UUID leaseId,
        String contractNumber,
        LeaseStatus leaseStatus,
        String renterName,
        String renterNameAr,
        String unitNumber,
        UUID propertyId,
        String propertyName,
        String propertyNameAr,
        LocalDate startDate,
        LocalDate endDate,
        Instant postedAt,
        HandoverStage stage,
        Instant stageSince) {
}
