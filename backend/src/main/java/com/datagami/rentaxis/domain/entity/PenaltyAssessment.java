package com.datagami.rentaxis.domain.entity;

import com.datagami.rentaxis.domain.entity.enums.PenaltyAssessmentStatus;
import com.datagami.rentaxis.domain.entity.enums.PenaltyReason;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * One penalty the system or a finance user thinks should be charged, and the
 * record of what finance decided about it (spec §7.3).
 *
 * <p>This row exists because a fine must not post itself. The rule engine
 * proposes; the accountant approves or waives. Only an approval writes the
 * {@code PEN} journal and puts a collection row on the register, which is why
 * {@code journalId} and {@code collectionCheque} are null for every status other
 * than {@code APPROVED} and {@code REVERSED}.</p>
 *
 * <p>{@code proposedBy} null means SYSTEM — a rule fired with no user behind it.
 * It is a plain nullable column rather than a sentinel user, because there is no
 * such user and inventing one would show up in every audit list as a person.</p>
 *
 * <p>{@code journalId} is an unmapped UUID for the same reason the cheque's three
 * journal ids are: a list of assessments must not drag a journal and its lines
 * into memory per row. The collection cheque <em>is</em> mapped, because the list
 * screen shows whether the penalty has actually been collected and that is one
 * join, not a ledger walk.</p>
 */
@Entity
@Table(name = "penalty_assessments")
@Getter
@Setter
public class PenaltyAssessment extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "lease_id", nullable = false)
    private Lease lease;

    /** The returned instrument this was raised over, where there was one. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "cheque_id")
    private Cheque cheque;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "renter_id", nullable = false)
    private Renter renter;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "property_id", nullable = false)
    private Property property;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PenaltyReason reason;

    @Column(nullable = false, precision = 14, scale = 2)
    private BigDecimal amount;

    @Column(columnDefinition = "text")
    private String description;

    /** F14-31: the description as a message code, rendered in the reader's language; null on typed descriptions. */
    @Column(name = "description_code", length = 64)
    private String descriptionCode;

    /** F14-31: the code's arguments (cheque number, failure reason, dates…). */
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "description_args", columnDefinition = "jsonb")
    private java.util.Map<String, String> descriptionArgs;

    /** F14-28: the amount first proposed, when a reduction changed {@code amount}. */
    @Column(name = "proposed_amount", precision = 14, scale = 2)
    private BigDecimal proposedAmount;

    /** When the charged-for thing happened (#12); null on rows older than changeset 93. */
    @Column(name = "incident_date")
    private java.time.LocalDate incidentDate;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 12)
    private PenaltyAssessmentStatus status = PenaltyAssessmentStatus.PROPOSED;

    /** Null means the rule engine raised it with no user behind the decision. */
    @Column(name = "proposed_by")
    private UUID proposedBy;

    @Column(name = "proposed_at", nullable = false)
    private Instant proposedAt = Instant.now();

    @Column(name = "approved_by")
    private UUID approvedBy;

    @Column(name = "approved_at")
    private Instant approvedAt;

    /** The {@code PEN} entry, or after a reversal still the entry that was reversed. */
    @Column(name = "journal_id")
    private UUID journalId;

    /** The register row approval created so the money follows the normal receipt path. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "collection_cheque_id")
    private Cheque collectionCheque;

    /** Why it was waived, or why an approval was reversed. */
    @Column(name = "resolution_note", columnDefinition = "text")
    private String resolutionNote;

    /** F14-30: the charge carries 5 % VAT on top of {@code amount} (net) and a tax invoice. Fixed at proposal. */
    @Column(name = "vatable", nullable = false)
    private boolean vatable;

    /** F14-30: the VAT charged at approval (0 when not vatable); the renter owes amount + vatAmount. */
    @Column(name = "vat_amount", nullable = false, precision = 14, scale = 2)
    private BigDecimal vatAmount = BigDecimal.ZERO;

    /** F14-49 / F14-50: what raised the charge — TICKET (a maintenance recharge) or BOOKING (a booking fee). */
    @Column(name = "source_type", length = 20)
    private String sourceType;

    @Column(name = "source_id")
    private UUID sourceId;

    /**
     * A contract-level journal voucher ({@code JOURNAL_VOUCHER}): the income leaf the
     * user picked to credit. Null on every other charge, which credits its reason's role.
     */
    @Column(name = "income_account_id")
    private UUID incomeAccountId;

    /**
     * Spec 2026-11-19 §6: the net amount credited back by an early parking release (its VAT
     * goes back on a credit note too). Null when nothing was credited.
     */
    @Column(name = "credited_amount", precision = 14, scale = 2)
    private BigDecimal creditedAmount;

    /**
     * Client answer #14 (11 Dec 2026): what an overstay (USE_AND_OCCUPATION from a holdover
     * move-out) was priced from — the rent of the RENT line(s) covering the old end date and
     * their window, the day rate (rent ÷ the window's days), and the days held over. Null on
     * every other charge and on overstays raised before changeset 217.
     */
    @Column(name = "basis_rent", precision = 14, scale = 2)
    private BigDecimal basisRent;

    @Column(name = "basis_rent_from")
    private java.time.LocalDate basisRentFrom;

    @Column(name = "basis_rent_to")
    private java.time.LocalDate basisRentTo;

    @Column(name = "basis_day_rate", precision = 18, scale = 6)
    private BigDecimal basisDayRate;

    @Column(name = "basis_days")
    private Integer basisDays;

    /** #14: days × day rate, as the system computed it; {@code amount} differs when the user changed it. */
    @Column(name = "computed_amount", precision = 14, scale = 2)
    private BigDecimal computedAmount;

    /** #14: why the user charged an amount other than {@code computedAmount}; null when it was not changed. */
    @Column(name = "amount_override_reason", columnDefinition = "text")
    private String amountOverrideReason;
}
