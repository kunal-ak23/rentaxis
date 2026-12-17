package com.datagami.rentaxis.api.dto.bank;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Request and response shapes of Finance → Bank reconciliation (finance-ops spec §3). */
public final class BankRecDTOs {

    private BankRecDTOs() { }

    public record Leaf(UUID id, String code, String name, UUID propertyId) { }

    /** A bank account as the reconciliation list shows it. {@code needsLeaf}: no leaf yet, so nothing can be matched. */
    public record BankAccountRow(UUID id, String bankName, String accountNumber, String iban, String currency,
                                 String bankTrn, boolean active, List<Leaf> leaves, boolean needsLeaf,
                                 Instant lastImportAt, String lastImportFile, LocalDate lastLineDate,
                                 long unmatchedLines, boolean hasProfile, LocalDate reconciledThrough,
                                 LocalDate recStartDate, UUID draftReconciliationId,
                                 UUID latestFinalizedReconciliationId) { }

    public record LedgerSetInput(@NotNull List<UUID> accountIds) { }

    public record BankTrnInput(@Size(max = 20) String bankTrn) { }

    /**
     * {@code draweeAccountPattern} (changeset 208): an expression that finds the drawee
     * account number in a line's narration when no column carries it; null reads none.
     */
    public record Profile(String fileKind, String sheetName, Integer headerRow, Integer firstDataRow,
                          String csvDelimiter, List<String> dateFormats, Map<String, String> columns,
                          String amountMode, String chequeNoPattern, Integer matchWindowDays, String decimalSeparator,
                          String draweeAccountPattern) {
        public Profile(String fileKind, String sheetName, Integer headerRow, Integer firstDataRow, String csvDelimiter,
                       List<String> dateFormats, Map<String, String> columns, String amountMode, String chequeNoPattern,
                       Integer matchWindowDays, String decimalSeparator) {
            this(fileKind, sheetName, headerRow, firstDataRow, csvDelimiter, dateFormats, columns, amountMode,
                    chequeNoPattern, matchWindowDays, decimalSeparator, null);
        }

        public Profile(String fileKind, String sheetName, Integer headerRow, Integer firstDataRow, String csvDelimiter,
                       List<String> dateFormats, Map<String, String> columns, String amountMode, String chequeNoPattern,
                       Integer matchWindowDays) {
            this(fileKind, sheetName, headerRow, firstDataRow, csvDelimiter, dateFormats, columns, amountMode,
                    chequeNoPattern, matchWindowDays, null, null);
        }
    }

    public record PreviewRow(int fileRow, LocalDate txnDate, LocalDate valueDate, String description,
                             String reference, String chequeNo, BigDecimal amount, BigDecimal balance,
                             boolean duplicate, String draweeAccountNo) {
        public PreviewRow(int fileRow, LocalDate txnDate, LocalDate valueDate, String description, String reference,
                          String chequeNo, BigDecimal amount, BigDecimal balance, boolean duplicate) {
            this(fileRow, txnDate, valueDate, description, reference, chequeNo, amount, balance, duplicate, null);
        }
    }

    /**
     * What an import (or its dry run) came to. {@code status}: PROFILE_REQUIRED (with
     * the first rows as a grid), INVALID (row errors or a balance break; nothing was
     * written), PREVIEW (a dry run) or IMPORTED.
     */
    public record ImportResult(String status, String reason, List<List<String>> grid, List<String> sheetNames,
                               String sheetName, String fileKind, List<String> missingColumns, List<String> errors,
                               List<String> warnings, int linesRead, int linesNew, int linesDuplicate,
                               LocalDate firstDate, LocalDate lastDate, BigDecimal openingBalance,
                               BigDecimal closingBalance, String order, List<PreviewRow> rows, UUID importId,
                               /* F14-04: a CSV's delimiter as detected from the file (null for .xlsx). */
                               String csvDelimiter,
                               /* F14-09: {@code reason} as a translatable key and its values (null when no reason). */
                               String reasonCode, Map<String, Object> reasonArgs) { }

    public record ImportRow(UUID id, String fileName, int linesRead, int linesNew, int linesDuplicate,
                            LocalDate firstDate, LocalDate lastDate, BigDecimal openingBalance,
                            BigDecimal closingBalance, List<String> warnings, Instant importedAt,
                            boolean deletable) { }

    /** {@code draweeAccountNo} (changeset 208): the drawee account the bank printed on the line, or null. */
    public record StatementLine(UUID id, long seq, LocalDate txnDate, LocalDate valueDate, String description,
                                String reference, String chequeNo, BigDecimal amount, BigDecimal runningBalance,
                                UUID matchId, String matchStatus, String draweeAccountNo) { }

    /** {@code draweeAccountNo}: for a cheque's entry, the account the cheque is drawn on; else null. */
    public record BookItem(UUID journalLineId, UUID entryId, String entryNumber, String docType, LocalDate entryDate,
                           String narration, UUID accountId, String accountName, String counterAccount,
                           BigDecimal amount, String chequeNo, UUID matchId, String matchStatus,
                           UUID reversalOfId, UUID reversedById, String draweeAccountNo) { }

    /**
     * A deposited cheque (or one deposit day's cheques) a credit line looks like the
     * clearing of (the client's flow: deposit, next-day statement, match, post the
     * clearing). Worked out live from the register, never stored; posting it is the
     * existing clear-cheques action. {@code method}: CHEQUE_DRAWEE (number, amount and
     * drawee account), CHEQUE (number and amount; the line shows no drawee account),
     * CHEQUE_NO_DRAWEE (number and amount; the line shows one the cheque does not
     * have), DRAWEE (amount and drawee account, no number on the line), AMOUNT (the one
     * cheque of that amount deposited inside the match window) or GROUP (one deposit
     * day's cheques adding up to the line). {@code confidence}: HIGH or MEDIUM.
     */
    public record ClearSuggestion(UUID statementLineId, List<UUID> chequeIds, List<String> chequeLabels,
                                  BigDecimal amount, String method, String confidence) { }

    /**
     * {@code createdDocTypes}: for a CREATED match, the documents it booked.
     * {@code reverseOnDefault}: the date "undo and reverse" would use — the entry's
     * own date while its period is open, else today — or null when the match's
     * entries cannot be reversed from here (a cheque's CRT or CBR).
     */
    public record Match(UUID id, String method, String status, String confidence, List<UUID> statementLineIds,
                        List<UUID> journalLineIds, BigDecimal statementTotal, BigDecimal bookTotal,
                        Instant createdAt, Instant confirmedAt, List<String> createdDocTypes,
                        LocalDate reverseOnDefault, List<UUID> openingItemIds) { }

    /**
     * {@code openingItems}: the first reconciliation's outstanding items (spec §4),
     * matchable like book items. {@code reconciledThrough}: the lock; matches on
     * lines up to it are frozen.
     */
    public record Workspace(UUID bankAccountId, List<Leaf> leaves, boolean needsLeaf, List<StatementLine> statementLines,
                            List<BookItem> bookItems, List<Match> matches, List<OpeningItem> openingItems,
                            LocalDate reconciledThrough, List<ClearSuggestion> clearSuggestions) { }

    /**
     * The client's "Bank GL balance vs statement balance" (gap note 5 Dec 2026), live
     * as of a day, without starting a reconciliation. {@code statementBalance}: the
     * running balance of the last statement line on or before {@code asOf} (null when
     * the lines carry none). {@code glBalance}: the bank account's ledger accounts at
     * {@code asOf}, opening balance included. {@code difference} = statement − GL.
     * The unmatched lists hold what no confirmed match pairs inside the day:
     * statement lines dated up to {@code asOf}, and book items (journal lines and
     * opening items) dated from {@code from} up to {@code asOf}. {@code unexplained} =
     * difference − (Σ unmatched lines − Σ unmatched book items): zero when the
     * unmatched items account for the whole difference.
     */
    public record GlSummary(UUID bankAccountId, LocalDate asOf, LocalDate from, BigDecimal statementBalance,
                            BigDecimal glBalance, BigDecimal difference, List<RecItem> unmatchedLines,
                            BigDecimal unmatchedLinesTotal, List<RecItem> unmatchedBookItems,
                            BigDecimal unmatchedBookTotal, BigDecimal unexplained) { }

    // ------------------------------------------------------------------ §4 reconciliation

    /** An item outstanding at the first reconciliation's start. {@code amount}: + in transit, − unpresented. */
    public record OpeningItem(UUID id, UUID bankAccountId, LocalDate itemDate, String description, String reference,
                              String chequeNo, BigDecimal amount, UUID matchId, String matchStatus) { }

    public record OpeningItemInput(@NotNull LocalDate itemDate, @NotBlank @Size(max = 500) String description,
                                   @Size(max = 200) String reference, @Size(max = 50) String chequeNo,
                                   @NotNull @com.datagami.rentaxis.api.validation.Money(allowNegative = true) BigDecimal amount) { }

    /**
     * {@code periodFrom} and {@code statementOpening}: the first reconciliation
     * only; later ones start where the previous finalized one ended.
     * {@code statementClosing}: typed from the paper statement when the lines
     * carry no running balance.
     */
    public record ReconciliationInput(LocalDate periodFrom, @NotNull LocalDate periodTo, @com.datagami.rentaxis.api.validation.Money(allowNegative = true) BigDecimal statementOpening,
                                      @com.datagami.rentaxis.api.validation.Money(allowNegative = true) BigDecimal statementClosing) { }

    public record ReopenInput(@NotBlank @Size(max = 1000) String reason) { }

    /** A row of the history list: stored figures (null while DRAFT). */
    public record ReconciliationRow(UUID id, LocalDate periodFrom, LocalDate periodTo, String status,
                                    BigDecimal statementClosing, BigDecimal bookBalance, BigDecimal difference,
                                    Instant createdAt, Instant finalizedAt, String finalizedByName,
                                    Instant reopenedAt, String reopenedByName, String reopenReason) { }

    /**
     * One outstanding or unrecorded item. {@code kind}: JOURNAL (a journal line),
     * OPENING (an opening item) or STATEMENT (a statement line).
     * {@code withoutEvidence}: a cheque cleared by hand that no statement line
     * shows yet (the product owner's default lets property managers clear; the
     * reconciliation exposes it).
     */
    public record RecItem(String kind, UUID id, LocalDate date, String document, String narration, String chequeNo,
                          BigDecimal amount, boolean withoutEvidence) { }

    /** A finalize precondition. {@code code}: CONTINUITY, UNRECORDED, DIFFERENCE, SUGGESTED, NOT_FUTURE, OPENING_ITEMS, CHAIN. */
    public record Check(String code, boolean ok, String message) { }

    /**
     * The reconciliation statement (spec §4 "Goal"): live while DRAFT, the
     * snapshot taken at finalize afterwards.
     *
     * <pre>
     * adjustedBank = statementClosing + depositsInTransit − unpresentedPayments − bookedAfterPeriod
     * adjustedBook = bookBalance + unrecordedCredits − unrecordedDebits
     * difference   = adjustedBank − adjustedBook
     * </pre>
     */
    public record Reconciliation(UUID id, UUID bankAccountId, String bankLabel, String bankName, String ibanMasked,
                                 List<Leaf> leaves, LocalDate periodFrom, LocalDate periodTo, String status,
                                 boolean first, BigDecimal statementOpening, BigDecimal statementClosing,
                                 boolean closingTyped, BigDecimal statementMovement, BigDecimal bookBalance,
                                 BigDecimal bookBalanceAtStart, BigDecimal openingItemsTotal,
                                 BigDecimal depositsInTransit, BigDecimal unpresentedPayments,
                                 BigDecimal bookedAfterPeriod, BigDecimal unrecordedCredits,
                                 BigDecimal unrecordedDebits, BigDecimal adjustedBank, BigDecimal adjustedBook,
                                 BigDecimal difference, List<RecItem> depositsInTransitItems,
                                 List<RecItem> unpresentedItems, List<RecItem> bookedAfterItems,
                                 List<RecItem> unrecordedItems, int withoutEvidenceCount,
                                 Map<String, Integer> matchedByMethod, List<Check> checks, boolean canFinalize,
                                 Instant preparedAt, String preparedByName, Instant finalizedAt,
                                 String finalizedByName, Instant reopenedAt, String reopenedByName,
                                 String reopenReason, List<UnprovenDay> unprovenDays,
                                 String dayTotalsVerdict, LocalDate remedyReopenThrough,
                                 List<DeleteOffer> deleteOffers) {
        public Reconciliation(UUID id, UUID bankAccountId, String bankLabel, String bankName, String ibanMasked,
                              List<Leaf> leaves, LocalDate periodFrom, LocalDate periodTo, String status,
                              boolean first, BigDecimal statementOpening, BigDecimal statementClosing,
                              boolean closingTyped, BigDecimal statementMovement, BigDecimal bookBalance,
                              BigDecimal bookBalanceAtStart, BigDecimal openingItemsTotal,
                              BigDecimal depositsInTransit, BigDecimal unpresentedPayments,
                              BigDecimal bookedAfterPeriod, BigDecimal unrecordedCredits,
                              BigDecimal unrecordedDebits, BigDecimal adjustedBank, BigDecimal adjustedBook,
                              BigDecimal difference, List<RecItem> depositsInTransitItems,
                              List<RecItem> unpresentedItems, List<RecItem> bookedAfterItems,
                              List<RecItem> unrecordedItems, int withoutEvidenceCount,
                              Map<String, Integer> matchedByMethod, List<Check> checks, boolean canFinalize,
                              Instant preparedAt, String preparedByName, Instant finalizedAt,
                              String finalizedByName, Instant reopenedAt, String reopenedByName,
                              String reopenReason, List<UnprovenDay> unprovenDays,
                              String dayTotalsVerdict, LocalDate remedyReopenThrough) {
            this(id, bankAccountId, bankLabel, bankName, ibanMasked, leaves, periodFrom, periodTo, status, first, statementOpening,
                    statementClosing, closingTyped, statementMovement, bookBalance, bookBalanceAtStart, openingItemsTotal,
                    depositsInTransit, unpresentedPayments, bookedAfterPeriod, unrecordedCredits, unrecordedDebits, adjustedBank,
                    adjustedBook, difference, depositsInTransitItems, unpresentedItems, bookedAfterItems, unrecordedItems,
                    withoutEvidenceCount, matchedByMethod, checks, canFinalize, preparedAt, preparedByName, finalizedAt,
                    finalizedByName, reopenedAt, reopenedByName, reopenReason, unprovenDays, dayTotalsVerdict,
                    remedyReopenThrough, List.of());
        }
    }

    /**
     * #441 r6: a delete the LINE_ORDER check offers on {@code day}: deleting each of {@code imports},
     * on the word of the statement {@code proofImportId}. The page's own button sends that id with
     * the delete; the server re-runs the check before removing anything with match history.
     * {@code copies} (sim r26 S26-02/03): the step removes only the lines that statement shows as
     * copies, from every import holding them; the import named and its other lines stay. Otherwise
     * (delete the other imports holding the day) each import named is deleted.
     */
    public record DeleteOffer(LocalDate day, UUID proofImportId, String proofFileName, List<ImportRef> imports,
                              boolean copies) { }

    public record ImportRef(UUID id, String fileName) { }

    /**
     * Review P2-3: a day of the period where a file's line was taken for an identical
     * stored one without the file holding the whole day. {@code status}: NEEDED (type
     * the day's total debits and credits from the paper statement) or ENTERED. Whether
     * they agree with the stored lines is said only overall, once every day's totals are
     * entered (LINE_ORDER; review P3-20), and the lines' own totals are never shown, so
     * neither can be probed or copied.
     */
    public record UnprovenDay(LocalDate date, BigDecimal typedDebits, BigDecimal typedCredits, String status) { }

    // Sim r22 S22-04: remedyReopenThrough on Reconciliation — the finalized period a statement a
    // check names starts inside (the web says to reopen it if the import is refused), else null.
    // Final review P3-21: dayTotalsVerdict on Reconciliation — null when no day is unproven;
    // PENDING while a day's totals are still needed; AGREE / DISAGREE once all are entered.

    /** One day's totals from the paper statement; both null removes them. */
    public record DayTotalInput(@NotNull LocalDate date, @com.datagami.rentaxis.api.validation.Money BigDecimal debits,
                                @com.datagami.rentaxis.api.validation.Money BigDecimal credits) { }

    public record DayTotalsInput(@NotNull List<@jakarta.validation.Valid DayTotalInput> days) { }

    /** {@code clearSuggested} (changeset 208): deposited cheques the window's credit lines look like the clearing of. */
    public record AutoMatchResult(int proposed, Map<String, Integer> byMethod, int clearSuggested) {
        public AutoMatchResult(int proposed, Map<String, Integer> byMethod) {
            this(proposed, byMethod, 0);
        }
    }

    /** What "post the suggested clearings" did: the clearings posted and their entry numbers. */
    public record ClearSuggestedResult(int posted, List<String> entryNumbers) { }

    /**
     * Statement first (client meeting 14 Dec 2026): the review screen, books and statement
     * side by side, one row per credit line the system proposes a clearing for.
     * {@code chequeNoColumnMapped}: the saved column mapping has a cheque-number column
     * (without one, numbers are read from the narration only where they are cheques the
     * books know). {@code windowDays}: the clearing window after a cheque's deposit or
     * date. {@code rejected}: lines the user rejected, kept off the rows until restored.
     */
    public record ClearReview(UUID bankAccountId, boolean profileSaved, boolean chequeNoColumnMapped, int windowDays,
                              List<ClearReviewRow> rows, List<StatementLine> rejected) { }

    /**
     * {@code confidence}: HIGH, MEDIUM or AMBIGUOUS. {@code proposedChequeIds}: what
     * approving the row clears; empty when AMBIGUOUS, where the user chooses among
     * {@code candidates}. {@code reasons}: codes the screen explains.
     */
    public record ClearReviewRow(StatementLine line, String method, String confidence, List<String> reasons,
                                 List<ClearReviewCheque> candidates, List<UUID> proposedChequeIds) { }

    /**
     * The books side of a row: a DEPOSITED cheque. {@code drawee}: SAME or DIFFERENT
     * against the line's drawee account, null when either is unknown.
     * {@code routingInText} / {@code bankInText}: the cheque's routing number / bank
     * name appear in the line's text. {@code inWindow}: the line's date is inside the
     * cheque's clearing window, which ends on {@code windowEnds}.
     */
    public record ClearReviewCheque(UUID id, String chequeNo, BigDecimal amount, LocalDate chequeDate, LocalDate depositedAt,
                                    LocalDate windowEnds, String payer, String unit, String property, String bank,
                                    String routingNumber, String draweeAccountNo, String drawee, boolean routingInText,
                                    boolean bankInText, boolean inWindow) { }

    /** The rows the user approved, each with the cheque(s) it clears (the chosen one for an ambiguous row). */
    public record ApproveClearingsInput(@NotNull List<ApproveClearing> items) { }

    public record ApproveClearing(@NotNull UUID statementLineId, @NotNull List<UUID> chequeIds) { }

    public record LineIdsInput(@NotNull List<UUID> statementLineIds) { }

    public record ManualMatchInput(List<UUID> statementLineIds, List<UUID> journalLineIds, List<UUID> openingItemIds) { }

    public record ClearChequesInput(@NotNull List<UUID> statementLineIds, @NotNull List<UUID> chequeIds) { }

    public record ReceiveInput(@NotNull UUID statementLineId, @NotNull UUID chequeId, Boolean fromSuspense,
                               UUID bankLeafId) { }


    public record PresentInput(@NotNull UUID statementLineId, @NotNull UUID issuedChequeId) { }

    /** {@code kind}: CHARGE, INTEREST, SUSPENSE or OTHER. {@code bankLeafId} picks the leaf when the set has several. */
    /**
     * {@code bookOnFirstOpenDay} (sim r23 S23-03): the line's date is inside the locked books;
     * book it on the first open day instead, as booked after the period, its narration naming
     * the bank's date. Without it such a line is refused ({@code bankrec.lineDateLocked}).
     */
    public record PostLinesInput(@NotNull List<UUID> statementLineIds, @NotNull String kind, Boolean vatIncluded,
                                 UUID accountId, UUID propertyId, UUID bankLeafId, Boolean shared,
                                 @Size(max = 500) String narration, @com.datagami.rentaxis.api.validation.Money BigDecimal net, @com.datagami.rentaxis.api.validation.Money BigDecimal vat,
                                 Boolean bookOnFirstOpenDay) {
        /** Without the stated split (a single line, or a kind that has none). */
        public PostLinesInput(List<UUID> statementLineIds, String kind, Boolean vatIncluded, UUID accountId,
                              UUID propertyId, UUID bankLeafId, Boolean shared, String narration) {
            this(statementLineIds, kind, vatIncluded, accountId, propertyId, bankLeafId, shared, narration, null, null, null);
        }

        public PostLinesInput(List<UUID> statementLineIds, String kind, Boolean vatIncluded, UUID accountId,
                              UUID propertyId, UUID bankLeafId, Boolean shared, String narration, BigDecimal net, BigDecimal vat) {
            this(statementLineIds, kind, vatIncluded, accountId, propertyId, bankLeafId, shared, narration, net, vat, null);
        }
    }

    public record ActionResult(UUID matchId, List<UUID> journalEntryIds, List<String> entryNumbers) { }

    /**
     * {@code draweeAccountNo}: the account the cheque is drawn on (changeset 208).
     * {@code drawee}: how it compares with the line's — SAME, DIFFERENT, or null when
     * either side does not show one. A DIFFERENT cheque is never pre-selected.
     */
    public record Candidate(UUID id, String kind, String label, BigDecimal amount, LocalDate date, String chequeNo,
                            UUID propertyId, String status, boolean preselected, String draweeAccountNo, String drawee) {
        public Candidate(UUID id, String kind, String label, BigDecimal amount, LocalDate date, String chequeNo,
                         UUID propertyId, String status, boolean preselected) {
            this(id, kind, label, amount, date, chequeNo, propertyId, status, preselected, null, null);
        }
    }

    /** The documents a statement line's actions would use, and the charge split it would post. */
    /**
     * {@code firstOpenDay} (sim r23 S23-03): set when the line's date is inside the locked
     * books — the day a charge, interest, unidentified receipt or other posting from it would
     * be booked on, after the period; null when the line's own date is open.
     */
    public record LineCandidates(UUID statementLineId, List<Candidate> clear, List<Candidate> receive,
                                 List<Candidate> present, BigDecimal suspenseBalance,
                                 boolean bankTrnSet, List<Leaf> leaves, List<Refused> refused, LocalDate firstOpenDay) {
        public LineCandidates(UUID statementLineId, List<Candidate> clear, List<Candidate> receive,
                              List<Candidate> present, BigDecimal suspenseBalance,
                              boolean bankTrnSet, List<Leaf> leaves, List<Refused> refused) {
            this(statementLineId, clear, receive, present, suspenseBalance, bankTrnSet, leaves, refused, null);
        }
    }

    /**
     * A document that fits the line by amount but that the action would refuse, and
     * why (F14-06: an issued cheque presented before its date; F14-02: a receipt row
     * put on the books after the line's date). {@code kind} is the action
     * ("present", "receive"); {@code code}/{@code args} translate {@code reason}.
     */
    public record Refused(UUID id, String kind, String label, BigDecimal amount, LocalDate date, String code,
                          java.util.Map<String, Object> args, String reason) { }

    /** The register's Bank column, per cheque: CONFIRMED (with the statement date), NOT_ON_STATEMENT, or CASH. */
    public record ChequeEvidence(UUID chequeId, String state, LocalDate statementDate) { }
}
