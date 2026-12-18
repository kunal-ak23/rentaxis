package com.datagami.rentaxis.api.dto.moveout;

import com.datagami.rentaxis.api.dto.noc.NocBlockerDTO;
import com.datagami.rentaxis.domain.entity.enums.ClearanceDocumentKind;
import com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus;
import com.datagami.rentaxis.domain.entity.enums.MoveOutKind;
import com.datagami.rentaxis.domain.entity.enums.MoveOutPenaltyBasis;
import com.datagami.rentaxis.domain.entity.enums.NoticeChannel;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A move-out case as the screen shows it: what was recorded and computed (the vacating
 * SOP's "system validation and ledger review" fields), and the contract's live position —
 * the tenant's net total on the rent receivable (positive = the tenant owes, negative = a
 * credit), the post-dated cheques still held, the clearance documents and the NOC gate's
 * blockers. {@code id} and {@code status} are null on a preview.
 */
public record MoveOutCaseDTO(
        UUID id, UUID leaseId, String contractNumber,
        UUID propertyId, String propertyName, String unitNumber, String renterName, String renterNameAr,
        MoveOutKind kind, MoveOutCaseStatus status,
        LocalDate noticeDate, NoticeChannel noticeChannel, LocalDate requestedMoveOutDate,
        LocalDate contractStart, LocalDate expiryDate,
        BigDecimal contractRent, BigDecimal monthlyRent, BigDecimal dayRate,
        BigDecimal rentBasis, LocalDate rentBasisFrom, LocalDate rentBasisTo,
        int daysNotified, Integer thresholdDays, Integer penaltyDays, Integer penaltyMonths,
        MoveOutPenaltyBasis penaltyBasis, BigDecimal standardPenalty, BigDecimal appliedPenalty,
        String penaltyOverrideReason,
        int pdcsReturned, BigDecimal pulloutFeeEach, BigDecimal standardPullout, BigDecimal appliedPullout,
        String pulloutOverrideReason,
        BigDecimal totalCharges, String notes,
        BigDecimal tenantNetTotal, int pdcsHeldCount, BigDecimal pdcsHeldAmount,
        List<ClearanceDocumentDTO> documents, List<ClearanceDocumentKind> missingDocuments,
        boolean documentsRequired, List<NocBlockerDTO> nocBlockers,
        UUID createdBy, String createdByName, Instant createdAt,
        UUID submittedBy, String submittedByName, Instant submittedAt,
        UUID approvedBy, String approvedByName, Instant approvedAt,
        UUID rejectedBy, String rejectedByName, Instant rejectedAt, String rejectionReason,
        UUID lastEditedBy, String lastEditedByName, List<UUID> editorIds,
        UUID cancelledBy, String cancelledByName, Instant cancelledAt, String cancelReason) { }
