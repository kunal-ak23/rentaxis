package com.datagami.rentaxis.api.dto.noc;

import com.datagami.rentaxis.domain.entity.enums.NocReason;
import com.datagami.rentaxis.domain.entity.enums.NocStatus;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** A NOC request as the contract page and the finance list show it. */
public record NocRequestDTO(UUID id, UUID leaseId, String contractNumber, String renterName, String renterNameAr,
                            UUID propertyId, String propertyName, String unitNumber,
                            NocStatus status, NocReason reason, LocalDate moveOutDate, String notes,
                            UUID requestedBy, String requestedByName, Instant requestedAt,
                            UUID checkedBy, String checkedByName, Instant checkedAt, String checkNote,
                            UUID approvedBy, String approvedByName, Instant approvedAt,
                            UUID rejectedBy, String rejectedByName, Instant rejectedAt, NocStatus rejectedStage,
                            String rejectionReason,
                            String nocNumber, LocalDate issuedOn, UUID documentId,
                            UUID revokedBy, String revokedByName, Instant revokedAt, String revocationReason) {
}
