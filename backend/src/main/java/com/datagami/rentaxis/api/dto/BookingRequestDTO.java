package com.datagami.rentaxis.api.dto;

import com.datagami.rentaxis.domain.entity.enums.BookingRequestStatus;
import com.datagami.rentaxis.domain.entity.enums.BookingResourceType;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

public record BookingRequestDTO(
        UUID id,
        BookingResourceType resourceType,
        UUID amenityId,
        UUID parkingSpotId,
        String resourceName,
        UUID propertyId,
        String propertyNameEn,
        String propertyNameAr,
        UUID unitId,
        String unitNumber,
        UUID renterUserId,
        String renterName,
        String renterEmail,
        String renterPhone,
        String note,
        LocalDate preferredDate,
        LocalDate preferredEndDate,
        LocalTime preferredStartTime,
        LocalTime preferredEndTime,
        BookingRequestStatus status,
        String adminNote,
        UUID decidedByUserId,
        Instant decidedAt,
        Instant createdAt,
        /* F14-50: the fee quoted, and the charge raised on approval */ java.math.BigDecimal feeAmount,
        UUID chargeId,
        /* The fee's collection row: its status (CLEARED = paid), and the row to fetch the receipt by once paid */
        com.datagami.rentaxis.domain.entity.enums.ChequeStatus feeStatus,
        UUID receiptChequeId,
        String receiptNumber,
        /* Changeset 219: a contract's additional-parking reservation names the contract (no renter user) */
        UUID leaseId,
        Long contractNumber) {
    public BookingRequestDTO(UUID id,
        BookingResourceType resourceType,
        UUID amenityId,
        UUID parkingSpotId,
        String resourceName,
        UUID propertyId,
        String propertyNameEn,
        String propertyNameAr,
        UUID unitId,
        String unitNumber,
        UUID renterUserId,
        String renterName,
        String renterEmail,
        String renterPhone,
        String note,
        LocalDate preferredDate,
        LocalDate preferredEndDate,
        LocalTime preferredStartTime,
        LocalTime preferredEndTime,
        BookingRequestStatus status,
        String adminNote,
        UUID decidedByUserId,
        Instant decidedAt,
        Instant createdAt) {
        this(id, resourceType, amenityId, parkingSpotId, resourceName, propertyId, propertyNameEn, propertyNameAr, unitId, unitNumber, renterUserId, renterName, renterEmail, renterPhone, note, preferredDate, preferredEndDate, preferredStartTime, preferredEndTime, status, adminNote, decidedByUserId, decidedAt, createdAt, java.math.BigDecimal.ZERO, null, null, null, null, null, null);
    }

}
