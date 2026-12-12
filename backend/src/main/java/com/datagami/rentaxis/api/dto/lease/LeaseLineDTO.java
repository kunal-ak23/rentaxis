package com.datagami.rentaxis.api.dto.lease;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A persisted lease line on the wire.
 *
 * <p>The charge type and credit account are flattened to code/name as well as id
 * so the lease screen and the contract PDF can render a line without a second
 * round trip per row. {@code creditAccountId} is null when the property has no
 * mapping for the charge type's role yet — the UI shows that as "unmapped", and
 * posting refuses until it is resolved.</p>
 *
 * <p>{@code addendumId} names the addendum that charged the line (null for the
 * contract's own lines and an extension's); an amend re-sends it so the tie
 * survives the re-insert.</p>
 */
public record LeaseLineDTO(UUID id,
                           int seqNo,
                           UUID chargeTypeId,
                           String chargeTypeCode,
                           String chargeTypeName,
                           String behaviour,
                           UUID creditAccountId,
                           String creditAccountCode,
                           String creditAccountName,
                           BigDecimal grossAmount,
                           BigDecimal discountAmount,
                           BigDecimal netAmount,
                           String narration,
                           boolean vatApplicable,
                           LocalDate periodStart,
                           LocalDate periodEnd,
                           UUID addendumId,
                           /* F14-15: the Arabic names, for the /ar lease view; null when the chart has none. */
                           String chargeTypeNameAr,
                           String creditAccountNameAr,
                           /* F14-18 / §4c: the charge type's recognition (RENT_LIKE | ONE_OFF | PASS_THROUGH). */
                           String recognition,
                           /* Spec §4b: the rent-free concession on this line (0 unless it is the contract's rent). */
                           BigDecimal rentFreeAmount,
                           /* #99 / F15-06: what posting did with the line (RENT_LIKE | ONE_OFF | PASS_THROUGH | NONE); null on a draft. */
                           String postedRecognition,
                           /* PR #359 R1: what the line charges now after credit addenda; null when never credited. */
                           BigDecimal currentAmount,
                           /* Ruling R7: the headline (gross) after credit addenda; null when never credited. */
                           BigDecimal currentGrossAmount,
                           /* Changeset 219: the bay an additional-parking line rents, and its number. */
                           UUID parkingSpotId,
                           String parkingSpotNumber) {

    /** The DTO without a bay. */
    public LeaseLineDTO(UUID id, int seqNo, UUID chargeTypeId, String chargeTypeCode, String chargeTypeName,
                        String behaviour, UUID creditAccountId, String creditAccountCode, String creditAccountName,
                        BigDecimal grossAmount, BigDecimal discountAmount, BigDecimal netAmount, String narration,
                        boolean vatApplicable, LocalDate periodStart, LocalDate periodEnd, UUID addendumId,
                        String chargeTypeNameAr, String creditAccountNameAr, String recognition,
                        BigDecimal rentFreeAmount, String postedRecognition, BigDecimal currentAmount,
                        BigDecimal currentGrossAmount) {
        this(id, seqNo, chargeTypeId, chargeTypeCode, chargeTypeName, behaviour, creditAccountId, creditAccountCode,
                creditAccountName, grossAmount, discountAmount, netAmount, narration, vatApplicable, periodStart,
                periodEnd, addendumId, chargeTypeNameAr, creditAccountNameAr, recognition, rentFreeAmount,
                postedRecognition, currentAmount, currentGrossAmount, null, null);
    }

    /** The DTO without the credit-addendum figures. */
    public LeaseLineDTO(UUID id, int seqNo, UUID chargeTypeId, String chargeTypeCode, String chargeTypeName,
                        String behaviour, UUID creditAccountId, String creditAccountCode, String creditAccountName,
                        BigDecimal grossAmount, BigDecimal discountAmount, BigDecimal netAmount, String narration,
                        boolean vatApplicable, LocalDate periodStart, LocalDate periodEnd, UUID addendumId,
                        String chargeTypeNameAr, String creditAccountNameAr, String recognition,
                        BigDecimal rentFreeAmount, String postedRecognition, BigDecimal currentAmount) {
        this(id, seqNo, chargeTypeId, chargeTypeCode, chargeTypeName, behaviour, creditAccountId, creditAccountCode,
                creditAccountName, grossAmount, discountAmount, netAmount, narration, vatApplicable, periodStart,
                periodEnd, addendumId, chargeTypeNameAr, creditAccountNameAr, recognition, rentFreeAmount,
                postedRecognition, currentAmount, null);
    }

    public LeaseLineDTO withCurrentAmount(BigDecimal amount) {
        return withCurrentAmounts(amount, currentGrossAmount);
    }

    public LeaseLineDTO withCurrentAmounts(BigDecimal amount, BigDecimal gross) {
        return new LeaseLineDTO(id, seqNo, chargeTypeId, chargeTypeCode, chargeTypeName, behaviour, creditAccountId,
                creditAccountCode, creditAccountName, grossAmount, discountAmount, netAmount, narration, vatApplicable,
                periodStart, periodEnd, addendumId, chargeTypeNameAr, creditAccountNameAr, recognition, rentFreeAmount,
                postedRecognition, amount, gross, parkingSpotId, parkingSpotNumber);
    }
}
