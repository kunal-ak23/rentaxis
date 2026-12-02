package com.datagami.rentaxis.api.dto;

import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.domain.entity.enums.InstallmentDistribution;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Create / update body for a draft lease (spec §6.2).
 *
 * <p>What the lease charges for arrives as {@link #lines}. The old
 * {@code rentAmount} / {@code monthlyRent} / {@code depositAmount} /
 * {@code charges} / {@code bookingDeposit} fields are gone: the first three are
 * now derived from the lines, and the last two were separate representations of
 * money the lines already describe.</p>
 *
 * <p>{@code @JsonIgnoreProperties(ignoreUnknown = true)} is deliberate and not
 * merely Jackson's default being restated. The web wizard still posts the legacy
 * shape until it is rewritten, and an unknown-property failure there would be a
 * 500 from deserialization rather than a message anyone can act on. A body with
 * no {@code lines} gets a plain 400 from {@code LeaseService.applyLines}
 * instead.</p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class CreateLeaseDTO {
    /**
     * Break-it round 2 F3: on an update, the lease version the editor loaded
     * ({@code LeaseDTO.version}). A draft that moved on since is refused with 409
     * rather than overwritten; absent (an older client) is accepted. Ignored on create.
     */
    private Long version;

    /**
     * Final review I1: on an update of a renewal's successor draft, why its rent goes above the rental index cap
     * (spec 2026-11-25 §14.1); required only then, 1–500 characters. Ignored on create.
     */
    private String indexOverrideReason;

    @NotNull
    private UUID unitId;

    @NotNull
    private UUID renterId;

    @NotNull
    private LocalDate startDate;

    @NotNull
    private LocalDate endDate;

    /** The date the contract is dated. Defaults to {@code agreementDate}, else today. */
    private LocalDate contractDate;

    /**
     * Days after a due date before a late-payment penalty may be assessed. Null
     * inherits the property's default. 0..90, the same range as the screens'
     * spinner: typing past it used to be stored as sent.
     */
    @Min(value = 0, message = "grace period must be between 0 and 90 days")
    @Max(value = 90, message = "grace period must be between 0 and 90 days")
    private Integer gracePeriodDays;

    /**
     * The contract's free grace period (printed on the contract only; no rent,
     * cheque or recognition change). Both or neither, start not after end, both
     * inside the term. Null clears them, so a renewal that leaves them out does
     * not carry last year's grace.
     */
    private LocalDate graceStartDate;
    private LocalDate graceEndDate;

    /** Print the organisation's grace clause in the contract's addendum. Ignored without grace dates. */
    private Boolean graceClauseInAddendum;

    /** First instalment due date. Defaults to {@code startDate}. */
    private LocalDate firstDueDate;

    private String ejariNumber;

    @Min(1)
    private Integer paymentTerms;

    private InstallmentDistribution installmentDistribution;

    private String paymentMethod; // CHEQUE or ONLINE

    private String depositPaymentMethod; // CHEQUE or ONLINE

    private String paymentReferenceNumber;

    private LocalDate agreementDate;

    private Boolean rentVatApplicable;

    /** At least one line is required; {@code LeaseService} rejects an empty list. */
    private List<@jakarta.validation.Valid LeaseLineInput> lines;
}
