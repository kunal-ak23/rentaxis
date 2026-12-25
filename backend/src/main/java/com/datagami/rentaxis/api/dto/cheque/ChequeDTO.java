package com.datagami.rentaxis.api.dto.cheque;

import com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Wire shape of one row in the cheque register.
 *
 * <p>The {@code propertyName}/{@code unitIdentifier}/{@code renterName} labels are
 * denormalised out of the relations so the register table renders without the
 * client fetching three more resources per row.</p>
 *
 * <p>{@code due}, {@code overdue} and {@code daysOverdue} are computed server-side
 * from {@code ChequeDueRules} against a caller-supplied "today" and the lease's
 * grace period. They are not stored: a client that derived them from
 * {@code chequeDate} alone would ignore grace days and show a renter as late a
 * week early.</p>
 *
 * <p>{@code leaseStatus} is on the row for the same reason: <b>which actions this
 * row still admits is a property of the contract, not of the instrument</b>. A
 * CLOSED lease refuses every transition and an ended one refuses new grid rows, so
 * a register that knows only {@code status} keeps offering Deposit and Clear on
 * rows the server will refuse — the client cannot tell a REGISTERED cheque on a
 * running tenancy from one on a contract that has been settled and shut. It is the
 * lease's own status, never re-derived.</p>
 */
public record ChequeDTO(UUID id,
                        UUID leaseId,
                        LeaseStatus leaseStatus,
                        UUID propertyId,
                        UUID unitId,
                        UUID renterId,
                        String propertyName,
                        String unitIdentifier,
                        String renterName,
                        int seqNo,
                        LocalDate postingDate,
                        String chequeNumber,
                        LocalDate chequeDate,
                        String payeeBank,
                        String payerName,
                        UUID debitAccountId,
                        String debitAccountName,
                        BigDecimal amount,
                        String narration,
                        ChequeMode mode,
                        ChequeStatus status,
                        ChequeFailureReason failureReason,
                        UUID replacesId,
                        UUID replacedById,
                        String imageUrl,
                        LocalDate depositedAt,
                        LocalDate clearedAt,
                        LocalDate bouncedAt,
                        LocalDate returnedAt,
                        UUID pdrJournalId,
                        UUID crtJournalId,
                        UUID cbrJournalId,
                        UUID penaltyAssessmentId,
                        boolean due,
                        boolean overdue,
                        int daysOverdue,
                        /* The VAT inside {@code amount}, and the net it is charged on (spec 2026-09-24 §1). */
                        BigDecimal vatAmount,
                        BigDecimal vatTaxableAmount,
                        /* What the row collects (RENT, FEE, DEPOSIT, MIXED), or null when it never said. */
                        com.datagami.rentaxis.domain.entity.enums.ChequeRowKind rowKind,
                        /* F14-52: a BOUNCED row whose debt the ledger no longer carries (a settlement or
                           payment absorbed it): not overdue, nothing to replace. */
                        boolean ledgerSettled,
                        /* F14-24/F14-62: the receipt number (RR-yy/n) given when the money landed;
                           null for a row not cleared, or cleared before the series existed. */
                        String receiptNumber,
                        /* S16-14: banked by the previous owner before an acquisition cut-over
                           (ChequeService.markSettledBeforeAcquisition) — requireOurs refuses
                           bounce, replace, receipt and return outright for it. */
                        boolean settledBeforeAcquisition,
                        /* Owner ruling 2026-09-29: the payee read off the attached scan, the
                           organisation's payee check on it (null when it did not run) and, for a
                           MISMATCH, who confirmed attaching it anyway and when. */
                        String payeeName,
                        com.datagami.rentaxis.domain.entity.enums.PayeeCheck payeeCheck,
                        UUID payeeMismatchConfirmedBy,
                        String payeeMismatchConfirmedByName,
                        java.time.Instant payeeMismatchConfirmedAt,
                        /* PR #397 R1-P3-2: on a BOUNCED row, what the ledger still carries on it (the
                           Bounced tile and aging count this); null when not bounced, or not known. */
                        BigDecimal openAmount,
                        /* PR #397 R1-P3-1: a write-off awaiting approval names this row — it is still
                           due and queued, but not offered for a replacement until it is decided. */
                        boolean writeOffPending,
                        /* PR #399 R1 P3-3: a CANCELLED row an approved bad-debt write-off took — it
                           left the contract, so the cheque grid nets it off the contract value. */
                        boolean writtenOff,
                        /* Plan A4: the last withdrawal from the bank (DEPOSITED back to
                           REGISTERED) — when, by whom and why; null when never withdrawn. */
                        LocalDate withdrawnAt,
                        String withdrawnByName,
                        String withdrawalReason,
                        /* Changeset 208: the account the cheque is drawn on (the payer's account at
                           the drawee bank); bank reconciliation matches on it. Null when not read. */
                        String draweeAccountNo,
                        /* Changeset 210: the bank routing number on the cheque's MICR line (UAE: 9
                           digits, bank + branch). Null on cheques captured before it. */
                        String routingNumber,
                        /* Owner ruling 14 Dec 2026 (changeset 220): "routing/account missing" — the
                           cut-over import brought this cheque in without its routing and/or account
                           number and one is still blank. It cannot be deposited until both are
                           filled in on its details. False on every other cheque. */
                        boolean micrMissing,
                        /* Changeset 231: a returned cheque's follow-up status (null until set), who
                           last set it and when; the history is GET /cheques/{id}/follow-ups. */
                        com.datagami.rentaxis.domain.entity.enums.ChequeFollowUpStatus followUpStatus,
                        java.time.Instant followUpAt,
                        String followUpByName,
                        /* Changeset 235: the day the returned cheque physically came back from the bank
                           (null until set), who last set it and when. */
                        LocalDate receivedBackOn,
                        java.time.Instant receivedBackAt,
                        String receivedBackByName,
                        /* Client, 23 Dec 2026: on the Returned / replace screen only, whether the return is
                           still open or settled and how; null on every other response. */
                        ReturnOutcomeDTO returnOutcome) {
}
