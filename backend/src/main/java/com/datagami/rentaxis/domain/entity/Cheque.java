package com.datagami.rentaxis.domain.entity;

import com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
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
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * One receipt instrument on a lease — a post-dated cheque, or the cash/transfer/
 * online receipt that stands in its place (spec §7). The cheque register is the
 * landlord's collection worklist: what to bank today, what cleared, what bounced.
 *
 * <p>The row carries its own {@code property}, {@code unit} and {@code renter}
 * rather than walking the lease for them, because the register is filtered and
 * grouped by all three and a bounce still has to be attributable after a lease is
 * renewed onto a different unit.</p>
 *
 * <p>The three journal ids are plain UUIDs, not relations: they point at the
 * ledger entries this cheque produced — {@code pdrJournalId} when it was
 * registered (Dr PDC receivable / Cr rent receivable), {@code crtJournalId} when
 * it cleared, {@code cbrJournalId} when it bounced. Keeping them unmapped stops a
 * lazy-loading register query from dragging three journals and their lines per
 * row into memory; a caller that wants the entry asks the ledger for it by id.
 * {@code penaltyAssessmentId} is the same shape for the same reason.</p>
 *
 * <p>{@code replaces}/{@code replacedBy} form the replacement chain: a bounced
 * cheque is never edited in place, it is superseded, so the history of what the
 * renter actually handed over survives.</p>
 *
 * <p>Uniqueness of {@code (lease_id, cheque_number)} for PDCs lives in the
 * database ({@code ux_cheques_lease_number}, changeset 83) rather than in a
 * read-then-write check, so two concurrent registrations cannot both win.</p>
 */
@Entity
@Table(name = "cheques")
@Getter
@Setter
public class Cheque extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "lease_id", nullable = false)
    private Lease lease;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "property_id", nullable = false)
    private Property property;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "unit_id")
    private Unit unit;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "renter_id", nullable = false)
    private Renter renter;

    /** Position in the lease's instalment schedule, 1-based. */
    @Column(name = "seq_no", nullable = false)
    private int seqNo;

    /** The date the registering journal is posted on — not the date on the cheque. */
    @Column(name = "posting_date", nullable = false)
    private LocalDate postingDate;

    @Column(name = "cheque_number")
    private String chequeNumber;

    /** The date written on the instrument: when it matures and may be banked. */
    @Column(name = "cheque_date", nullable = false)
    private LocalDate chequeDate;

    @Column(name = "payee_bank", length = 100)
    private String payeeBank;

    @Column(name = "payer_name", length = 200)
    private String payerName;

    /**
     * The account the cheque is drawn on: the payer's account number at the drawee bank,
     * as the paper or its MICR line prints it (changeset 208). Bank reconciliation pairs a
     * statement credit with the cheque on it; null when nobody read or typed it.
     */
    @Column(name = "drawee_account_no", length = 50)
    private String draweeAccountNo;

    /**
     * The bank routing number printed on the cheque's MICR line (UAE: 9 digits, the
     * drawee bank and branch), changeset 210. Required with {@link #draweeAccountNo}
     * on every cheque row entered from then on (see {@code ChequeMicr}); null on rows
     * captured before it, which keep working through every lifecycle step.
     */
    @Column(name = "routing_number", length = 9)
    private String routingNumber;

    /**
     * Owner ruling 14 Dec 2026 (changeset 220): the cut-over contract import brought this
     * PDC in with its RoutingNo and/or AccountNo blank. Never cleared; see
     * {@link #awaitsMicr()} for the "routing/account missing" mark it drives. False on
     * every other cheque, including those stored before changeset 210 with both null.
     */
    @Column(name = "micr_missing_at_import", nullable = false)
    private boolean micrMissingAtImport;

    /**
     * "Routing/account missing": imported without them ({@link #micrMissingAtImport}),
     * still REGISTERED, and still without one or both. Such a cheque cannot be deposited until both are
     * filled in on its details; filling them in releases it.
     */
    public boolean awaitsMicr() {
        // Only a REGISTERED cheque is still to be deposited, and only it can be edited.
        return micrMissingAtImport
                && status == ChequeStatus.REGISTERED
                && (com.datagami.rentaxis.core.service.cheque.ChequeMicr.normalize(routingNumber) == null
                || com.datagami.rentaxis.core.service.cheque.ChequeMicr.normalize(draweeAccountNo) == null);
    }

    /** The account cleared funds land in — the bank or cash account for this receipt. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "debit_account_id")
    private Account debitAccount;

    @Column(nullable = false, precision = 14, scale = 2)
    private BigDecimal amount;

    /**
     * The output VAT this instalment collects — part of {@link #amount}, not on top
     * of it (spec 2026-09-24 §1). Σ over a lease's rows equals the contract's VAT
     * exactly; the row's tax point moves this much from deferred to output VAT.
     */
    @Column(name = "vat_amount", nullable = false, precision = 14, scale = 2)
    private BigDecimal vatAmount = BigDecimal.ZERO;

    /** The net value {@link #vatAmount} is charged on — VAT201 box 1 without a ÷ 0.05. */
    @Column(name = "vat_taxable_amount", nullable = false, precision = 14, scale = 2)
    private BigDecimal vatTaxableAmount = BigDecimal.ZERO;

    /** What the row collects; null on a row that never said (see {@code ChequeRowKind}). */
    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @Column(name = "row_kind", length = 12)
    private com.datagami.rentaxis.domain.entity.enums.ChequeRowKind rowKind;

    @Column(length = 255)
    private String narration;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private ChequeMode mode = ChequeMode.PDC;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ChequeStatus status = ChequeStatus.DRAFT;

    /**
     * What this row should become when its import batch is bulk-posted (spec §10.3,
     * changeset 88). The cut-over contract import writes every cheque as
     * {@code DRAFT} and parks the spreadsheet's status here; bulk post then
     * <em>replays</em> the transitions through {@code ChequeService} so each one
     * writes its own PDR/CRT/CBR, instead of stamping {@link #status} and leaving
     * the ledger with no journal to explain it.
     *
     * <p>Null on every cheque that was not imported. The database narrows it to
     * REGISTERED / DEPOSITED / CLEARED / BOUNCED ({@code ck_cheques_imported_status})
     * — the states the replay knows how to reach from DRAFT; a REPLACED or
     * CANCELLED parked here would be a row bulk post silently skipped. It is typed
     * {@link ChequeStatus} rather than given an enum of its own because it holds
     * exactly that vocabulary and is compared against {@link #status}.</p>
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "imported_status", length = 16)
    private ChequeStatus importedStatus;

    /**
     * The dates the spreadsheet says the imported status happened on, kept apart
     * from {@link #depositedAt} / {@link #clearedAt} / {@link #bouncedAt} on purpose
     * (changeset 88).
     *
     * <p>These are an <em>instruction</em> to the bulk post — "bank this on the 24th,
     * clear it on the 25th" — while the lifecycle columns are the <em>record</em> of
     * what the register did, written by {@code ChequeService} as each transition
     * posts its journal. Keeping them in one pair of columns would mean a DRAFT row
     * claiming a deposit that has no journal behind it, and would lose the
     * spreadsheet's dates the first time the batch was reversed: reverting a lease
     * to a clean DRAFT clears the lifecycle columns by design, which is why
     * {@code importedStatus} is excluded from that erasure and why its dates have to
     * be excluded with it. A reversed batch can then be re-posted, and the second
     * post files the same journals on the same days as the first.</p>
     *
     * <p>{@code importedDepositedOn} is set for a post-dated cheque whose imported
     * status is DEPOSITED, CLEARED or BOUNCED — all three pass through the bank —
     * and left null for a cash or transfer receipt, which is received straight to
     * CLEARED and never banked.</p>
     */
    @Column(name = "imported_deposited_on")
    private LocalDate importedDepositedOn;

    /** @see #importedDepositedOn */
    @Column(name = "imported_cleared_on")
    private LocalDate importedClearedOn;

    /** @see #importedDepositedOn */
    @Column(name = "imported_bounced_on")
    private LocalDate importedBouncedOn;

    /**
     * S16-14 (#376 P2-1): banked by the previous owner of an acquired building before
     * the acquisition — CLEARED on their dates with no bank entry of ours. Never ours
     * to bounce, return, replace or give a receipt for.
     */
    @Column(name = "settled_before_acquisition", nullable = false)
    private boolean settledBeforeAcquisition;

    @Enumerated(EnumType.STRING)
    @Column(name = "failure_reason", length = 30)
    private ChequeFailureReason failureReason;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "replaces_id")
    private Cheque replaces;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "replaced_by_id")
    private Cheque replacedBy;

    /** Spec §2: the same instrument's row on the lease it was carried from (a unit transfer). */
    @Column(name = "transferred_from_id")
    private UUID transferredFromId;

    /**
     * Plan A7 review (M2): the settlement that raised this row: its balance-due row
     * and every payment carved from it. Null on every ordinary instalment.
     */
    @Column(name = "settlement_id")
    private UUID settlementId;

    /** Spec §2: the row this instrument was carried to; set on the old row, which is TRANSFERRED. */
    @Column(name = "transferred_to_id")
    private UUID transferredToId;

    @Column(name = "image_url", length = 500)
    private String imageUrl;

    /** Blob path of the scanned image, cleared by the retention purge job. */
    @Column(name = "image_blob_path", length = 500)
    private String imageBlobPath;

    @Column(name = "image_uploaded_at")
    private Instant imageUploadedAt;

    /**
     * The payee (the "Pay" line) the OCR read off the attached scan, as written.
     * Not the drawer ({@link #payerName}) and not {@link #payeeBank}, which is the
     * drawer's bank despite its name.
     */
    @Column(name = "payee_name", length = 300)
    private String payeeName;

    /** The payee check at attach time (changeset 162); null when it did not run. */
    @Enumerated(EnumType.STRING)
    @Column(name = "payee_check", length = 20)
    private com.datagami.rentaxis.domain.entity.enums.PayeeCheck payeeCheck;

    /** For a {@code MISMATCH}: the user who confirmed attaching it anyway, and when. */
    @Column(name = "payee_mismatch_confirmed_by")
    private UUID payeeMismatchConfirmedBy;

    /** Their name when they confirmed, so the cheque says who even if the user is later removed. */
    @Column(name = "payee_mismatch_confirmed_by_name", length = 255)
    private String payeeMismatchConfirmedByName;

    @Column(name = "payee_mismatch_confirmed_at")
    private Instant payeeMismatchConfirmedAt;

    @Column(columnDefinition = "text")
    private String notes;

    @Column(name = "deposited_at")
    private LocalDate depositedAt;

    @Column(name = "cleared_at")
    private LocalDate clearedAt;

    @Column(name = "bounced_at")
    private LocalDate bouncedAt;

    @Column(name = "returned_at")
    private LocalDate returnedAt;

    /**
     * Plan A4: the last time a DEPOSITED cheque was pulled back from the bank before
     * it cleared (changeset 196). Withdrawing puts the row back to REGISTERED and
     * clears {@link #depositedAt}; these say when, who and why. Every withdrawal is
     * also a dated line in {@link #notes} and a lease event.
     */
    @Column(name = "withdrawn_at")
    private LocalDate withdrawnAt;

    @Column(name = "withdrawn_by")
    private UUID withdrawnBy;

    @Column(name = "withdrawn_by_name", length = 255)
    private String withdrawnByName;

    @Column(name = "withdrawal_reason", length = 500)
    private String withdrawalReason;

    @Column(name = "status_changed_at")
    private Instant statusChangedAt;

    /**
     * Changeset 231: where the chase of a returned cheque stands, and who set it when (the full history is in
     * {@code cheque_follow_ups}). Null until someone sets one; only a cheque that has bounced takes one.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "follow_up_status", length = 30)
    private com.datagami.rentaxis.domain.entity.enums.ChequeFollowUpStatus followUpStatus;

    @Column(name = "follow_up_at")
    private Instant followUpAt;

    @Column(name = "follow_up_by")
    private UUID followUpBy;

    @Column(name = "follow_up_by_name", length = 255)
    private String followUpByName;

    /**
     * Changeset 235: the day the landlord physically received this returned cheque back from the bank, and who set it
     * when. Null until someone sets it; only a returned instrument (BOUNCED, or REPLACED after it bounced) takes one.
     */
    @Column(name = "received_back_on")
    private LocalDate receivedBackOn;

    @Column(name = "received_back_at")
    private Instant receivedBackAt;

    @Column(name = "received_back_by")
    private UUID receivedBackBy;

    @Column(name = "received_back_by_name", length = 255)
    private String receivedBackByName;

    @Column(name = "pdr_journal_id")
    private UUID pdrJournalId;

    @Column(name = "crt_journal_id")
    private UUID crtJournalId;

    /** F14-24: the receipt's number (RR-yy/n), given when the money landed; null on rows cleared before it. */
    @Column(name = "receipt_number", length = 30)
    private String receiptNumber;

    @Column(name = "cbr_journal_id")
    private UUID cbrJournalId;

    @Column(name = "penalty_assessment_id")
    private UUID penaltyAssessmentId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    /**
     * The belt under the lease row lock.
     *
     * <p>Every writer of these rows takes that lock — {@code LeasePostingService.post},
     * {@code ChequeService}'s transitions, and (since the final fix wave)
     * {@code ChequeGenerationService}'s draft-grid writers. This is what stops a
     * future writer that forgets it from flushing a stale read over a registered
     * instrument: the grid save that lost the race is refused at commit instead of
     * quietly resetting {@code status} and {@code pdr_journal_id} on a row the
     * ledger already points at.</p>
     */
    @Version
    private Long version;
}
