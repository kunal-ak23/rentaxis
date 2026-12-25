package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.cheque.AgingReportDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeSummaryDTO;
import com.datagami.rentaxis.api.dto.cheque.ClearBatchRequest;
import com.datagami.rentaxis.api.dto.cheque.DepositBatchRequest;
import com.datagami.rentaxis.api.dto.cheque.LastBankDetailsDTO;
import com.datagami.rentaxis.api.dto.cheque.LeaseChequeStatsDTO;
import com.datagami.rentaxis.api.dto.cheque.ReplaceChequeRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.BlobStorageService;
import com.datagami.rentaxis.core.service.OnlinePaymentService;
import com.datagami.rentaxis.core.service.RentReceiptService;
import com.datagami.rentaxis.core.service.cheque.ChequeDetailsService;
import com.datagami.rentaxis.core.service.cheque.ChequeQueryService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.cheque.RenterBankDetailsService;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * The cheque register (spec §7.4): the collection worklist and every way a row
 * on it moves.
 *
 * <p><b>Roles here answer "may this kind of user work the register at all".</b>
 * Whether this particular caller may touch <em>this</em> row is
 * {@code LeaseAccessPolicy}'s, applied inside the services: reads push the
 * caller's properties into the query rather than filtering a page afterwards, and
 * every mutation goes through {@code requireManageable} on the row's lease. A
 * property manager therefore sees and works their own buildings and gets an empty
 * page — not somebody else's data — when they name a property they were not
 * assigned.</p>
 *
 * <p><b>Cancelling is narrower than the rest.</b> It reverses the registering
 * journal, which is a finance correction rather than a collection step, so a
 * property manager may deposit, withdraw, clear, bounce and replace but may not cancel.
 * {@code returnToTenant} is not exposed at all: handing the paper back belongs to
 * the termination flow, which owns deciding what to do with every uncleared
 * instrument at once.</p>
 *
 * <p>{@code GET /{id}/receipt} is the one endpoint a RENTER reaches, for their
 * own cleared rows; the policy inside {@code RentReceiptService} is what makes
 * "their own" true.</p>
 */
@RestController
@RequestMapping("/api/v1/cheques")
@RequiredArgsConstructor
public class ChequeController {

    private static final String STAFF =
            "hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')";
    private static final String FINANCE =
            "hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')";

    private final ChequeQueryService queryService;
    private final ChequeService chequeService;
    private final ChequeDetailsService detailsService;
    private final RenterBankDetailsService renterBankDetails;
    private final RentReceiptService rentReceiptService;
    /** Plan A6: the contract's set of instruments on one receipt. */
    private final com.datagami.rentaxis.core.service.ContractReceiptService contractReceiptService;
    /** Only for {@link #releaseOnline}: the gateway session is that service's to end. */
    private final OnlinePaymentService onlinePaymentService;
    /** The register's Bank column (finance-ops spec §3). */
    private final com.datagami.rentaxis.core.service.bank.BankMatchService bankMatches;
    /** Only for {@link #image}: the scan sits in the organisation's private container. */
    private final BlobStorageService blobStorage;
    /** Changeset 231: a returned cheque's follow-up status. */
    private final com.datagami.rentaxis.core.service.cheque.ChequeFollowUpService followUps;

    // ------------------------------------------------------------------
    // reads
    // ------------------------------------------------------------------

    @GetMapping
    @PreAuthorize(STAFF)
    public Page<ChequeDTO> search(@RequestParam(required = false) UUID propertyId,
                                  @RequestParam(required = false) ChequeStatus status,
                                  @RequestParam(required = false) ChequeMode mode,
                                  @RequestParam(required = false) LocalDate from,
                                  @RequestParam(required = false) LocalDate to,
                                  @RequestParam(required = false) String search,
                                  @RequestParam(required = false) LocalDate depositedFrom,
                                  @RequestParam(required = false) LocalDate depositedTo,
                                  @RequestParam(required = false) UUID leaseId,
                                  Pageable pageable) {
        // from/to filter by the cheque's own date; depositedFrom/depositedTo by the day it
        // was banked (plan A4: "everything I deposited yesterday"); leaseId to one contract.
        return queryService.search(new ChequeQueryService.RegisterFilter(propertyId, status, mode, from, to,
                depositedFrom, depositedTo, leaseId, search), pageable);
    }

    /**
     * The register's Bank column (finance-ops spec §3), for the cleared rows on a
     * page: CONFIRMED with the statement date, NOT_ON_STATEMENT, CASH or SUSPENSE.
     * Evidence only: clearing by hand stays open to every role that clears.
     */
    @GetMapping("/bank-evidence")
    @PreAuthorize(STAFF)
    public List<com.datagami.rentaxis.api.dto.bank.BankRecDTOs.ChequeEvidence> bankEvidence(
            @RequestParam(name = "ids") List<UUID> ids) {
        if (ids.size() > 500) throw new BusinessRuleViolationException("At most 500 rows at a time");
        return bankMatches.evidence(ids);
    }

    @GetMapping("/due")
    @PreAuthorize(STAFF)
    public Page<ChequeDTO> due(@RequestParam(required = false) UUID propertyId,
                               @RequestParam(required = false) LocalDate asOf,
                               Pageable pageable) {
        return queryService.due(propertyId, asOf, pageable);
    }

    /**
     * The Returned / replace queue (tutorial 40): returned cheques whose debt the ledger
     * still carries, oldest instalment first.
     */
    @GetMapping("/returned")
    @PreAuthorize(STAFF)
    public Page<ChequeDTO> returned(@RequestParam(required = false) UUID propertyId,
                                    @RequestParam(required = false) LocalDate asOf,
                                    @RequestParam(required = false) ChequeQueryService.ReturnedView status,
                                    Pageable pageable) {
        // Client, 23 Dec 2026: status=SETTLED or ALL keeps a closed return listed with how it was settled; no
        // status is the working queue it always was.
        return queryService.returned(propertyId, asOf, status, pageable);
    }

    @GetMapping("/to-deposit")
    @PreAuthorize(STAFF)
    public Page<ChequeDTO> toDeposit(@RequestParam(required = false) UUID propertyId,
                                     @RequestParam(required = false) LocalDate asOf,
                                     Pageable pageable) {
        return queryService.toDeposit(propertyId, asOf, pageable);
    }

    @GetMapping("/post-dated")
    @PreAuthorize(STAFF)
    public List<ChequeDTO> postDated(@RequestParam(required = false) UUID propertyId,
                                     @RequestParam(required = false) String month,
                                     @RequestParam(required = false) LocalDate from,
                                     @RequestParam(required = false) LocalDate to) {
        // Demo feedback 2026-09-29: the screen asks for a maturity window (next
        // 1/2 weeks, next month, or a custom From–To); a bare month still works.
        if (from != null || to != null) {
            return queryService.postDated(propertyId, from, to);
        }
        return queryService.postDated(propertyId, parseMonth(month));
    }

    /** The post-dated book, paged (scale P1-3); {@code from}/{@code to} override {@code month}. */
    @GetMapping("/post-dated/paged")
    @PreAuthorize(STAFF)
    public Page<ChequeDTO> postDatedPaged(@RequestParam(required = false) UUID propertyId,
                                          @RequestParam(required = false) String month,
                                          @RequestParam(required = false) LocalDate from,
                                          @RequestParam(required = false) LocalDate to,
                                          @RequestParam(defaultValue = "0") int page,
                                          @RequestParam(defaultValue = "50") int size) {
        return queryService.postDatedPaged(propertyId, parseMonth(month), from, to, page, size);
    }

    /**
     * The paged post-dated book's totals (scale follow-up): window count and total, per-day
     * subtotals, and the running total ahead of row {@code offset} ({@code page × size} of the
     * page on screen). Same window and scope as {@code /post-dated/paged}.
     */
    @GetMapping("/post-dated/totals")
    @PreAuthorize(STAFF)
    public com.datagami.rentaxis.api.dto.cheque.PostDatedTotalsDTO postDatedTotals(
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) String month,
            @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to,
            @RequestParam(defaultValue = "0") int offset) {
        return queryService.postDatedTotals(propertyId, parseMonth(month), from, to, offset);
    }

    @GetMapping("/summary")
    @PreAuthorize(STAFF)
    public ChequeSummaryDTO summary(@RequestParam(required = false) UUID propertyId,
                                    @RequestParam(required = false) LocalDate asOf) {
        return queryService.summary(propertyId, asOf);
    }

    @GetMapping("/aging")
    @PreAuthorize(STAFF)
    public AgingReportDTO aging(@RequestParam(required = false) UUID propertyId,
                                @RequestParam(required = false) LocalDate asOf) {
        return queryService.aging(propertyId, asOf);
    }

    /**
     * Collection position for a batch of leases. A POST because the list of ids is
     * the request body — twenty UUIDs in a query string is a 900-character URL that
     * proxies truncate.
     */
    @PostMapping("/stats-by-leases")
    @PreAuthorize(STAFF)
    public List<LeaseChequeStatsDTO> statsByLeases(@RequestBody List<UUID> leaseIds,
                                                   @RequestParam(defaultValue = "false") boolean includeDrafts) {
        return queryService.statsByLeases(leaseIds, null, includeDrafts);
    }

    @GetMapping("/{id}")
    @PreAuthorize(STAFF)
    public ChequeDTO get(@PathVariable UUID id) {
        return queryService.get(id);
    }

    /**
     * Client ask 14 Dec 2026: the bank, routing and account numbers this lease's renter
     * last paid from, for the cheque rows of their next contract or charge to offer.
     * 204 when no cheque of theirs carries them.
     */
    @GetMapping("/lease/{leaseId}/last-bank-details")
    @PreAuthorize(STAFF)
    public ResponseEntity<LastBankDetailsDTO> lastBankDetails(@PathVariable UUID leaseId) {
        return renterBankDetails.lastForLease(leaseId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    // ------------------------------------------------------------------
    // lifecycle
    // ------------------------------------------------------------------

    @PutMapping("/{id}/deposit")
    @PreAuthorize(STAFF)
    public ChequeDTO deposit(@PathVariable UUID id,
                             @RequestBody(required = false) ChequeActionRequest request) {
        return chequeService.deposit(id, request);
    }

    /**
     * Plan A4: the bank let a deposited, uncleared cheque be pulled back. The row
     * returns to REGISTERED with no journal (depositing posted none); {@code notes}
     * is the optional reason. The same roles as clear and bounce.
     */
    @PutMapping("/{id}/withdraw")
    @PreAuthorize(STAFF)
    public ChequeDTO withdraw(@PathVariable UUID id,
                              @RequestBody(required = false) ChequeActionRequest request) {
        return chequeService.withdraw(id, request);
    }

    /**
     * Changeset 231: where the chase of a returned cheque stands (null status: cleared), with an optional note.
     * The same roles as bounce and replace; a property manager only in their own buildings.
     */
    @PutMapping("/{id}/follow-up")
    @PreAuthorize(STAFF)
    public com.datagami.rentaxis.api.dto.cheque.ChequeFollowUpDTO setFollowUp(@PathVariable UUID id,
            @jakarta.validation.Valid @RequestBody com.datagami.rentaxis.api.dto.cheque.SetChequeFollowUpRequest request) {
        return followUps.set(id, request);
    }

    /**
     * Changeset 235: the day a returned cheque physically came back from the bank (a null date clears it). Not in
     * the future, not before the bounce day; only on a BOUNCED or REPLACED cheque that bounced. The same roles as the
     * follow-up status; a property manager only in their own buildings.
     */
    @PutMapping("/{id}/received-back")
    @PreAuthorize(STAFF)
    public com.datagami.rentaxis.api.dto.cheque.ChequeReceivedBackDTO setReceivedBack(@PathVariable UUID id,
            @RequestBody(required = false) com.datagami.rentaxis.api.dto.cheque.SetChequeReceivedBackRequest request) {
        return followUps.setReceivedBack(id, request);
    }

    /** Changeset 231: every change of the cheque's follow-up status, latest first: what, why, who and when. */
    @GetMapping("/{id}/follow-ups")
    @PreAuthorize(STAFF)
    public List<com.datagami.rentaxis.api.dto.cheque.ChequeFollowUpDTO> followUpHistory(@PathVariable UUID id) {
        return followUps.history(id);
    }

    /** Plan A4: several deposited cheques withdrawn in one act; all or nothing. */
    @PostMapping("/withdraw-batch")
    @PreAuthorize(STAFF)
    public List<ChequeDTO> withdrawBatch(@RequestBody com.datagami.rentaxis.api.dto.cheque.WithdrawBatchRequest request) {
        return chequeService.withdrawBatch(request);
    }

    @PostMapping("/deposit-batch")
    @PreAuthorize(STAFF)
    public List<ChequeDTO> depositBatch(@RequestBody DepositBatchRequest request) {
        return chequeService.depositBatch(request);
    }

    @PostMapping("/clear-batch")
    @PreAuthorize(STAFF)
    public List<ChequeDTO> clearBatch(@RequestBody ClearBatchRequest request) {
        return chequeService.clearBatch(request);
    }

    @PutMapping("/{id}/clear")
    @PreAuthorize(STAFF)
    public ChequeDTO clear(@PathVariable UUID id,
                           @RequestBody(required = false) ChequeActionRequest request) {
        return chequeService.clear(id, request);
    }

    /** Where receiving or clearing this row posts, and what else it may post to (R1 P2-2/P2-3). */
    @GetMapping("/{id}/settlement-target")
    @PreAuthorize(STAFF)
    public com.datagami.rentaxis.api.dto.cheque.SettlementTargetDTO settlementTarget(@PathVariable UUID id) {
        return chequeService.settlementTarget(id);
    }

    @PutMapping("/{id}/receive")
    @PreAuthorize(STAFF)
    public ChequeDTO receive(@PathVariable UUID id,
                             @RequestBody(required = false) ChequeActionRequest request) {
        return chequeService.receive(id, request);
    }

    /**
     * The bank returned it. The reason is required here rather than defaulted:
     * "insufficient funds" and "signature mismatch" lead to different conversations
     * with the renter, and a blank one makes the bounce history useless.
     */
    @PutMapping("/{id}/bounce")
    @PreAuthorize(STAFF)
    public ChequeDTO bounce(@PathVariable UUID id, @RequestBody ChequeActionRequest request) {
        if (request == null || request.failureReason() == null) {
            throw new BusinessRuleViolationException("A bounce needs a failure reason");
        }
        return chequeService.bounce(id, request);
    }

    @PostMapping("/{id}/replace")
    @PreAuthorize(STAFF)
    public List<ChequeDTO> replace(@PathVariable UUID id, @jakarta.validation.Valid @RequestBody ReplaceChequeRequest request) {
        return chequeService.replace(id, request);
    }

    @PutMapping("/{id}/cancel")
    @PreAuthorize(FINANCE)
    public ChequeDTO cancel(@PathVariable UUID id,
                            @RequestBody(required = false) ChequeActionRequest request,
                            @RequestParam(required = false) UUID moveVatTo) {
        // moveVatTo: another pending instalment of the same lease to carry this row's
        // undeclared VAT (spec 2026-09-24 §1). Required only when the row has some.
        return chequeService.cancel(id, request, moveVatTo);
    }

    /**
     * Hand an abandoned gateway session back to the register.
     *
     * <p>A renter who closes the browser tab mid-checkout leaves the row
     * {@code ONLINE_PENDING}, and nothing expires it — the gateway reports nothing
     * for an order nobody finished. Until this existed, that instalment could not be
     * banked, received, cancelled or handed back by anybody. STAFF because it is the
     * register being corrected; {@code OnlinePaymentService} refuses it outright
     * once the gateway has actually taken money, because then what is owed is a
     * refund and not a release.</p>
     */
    @PostMapping("/{id}/release-online")
    @PreAuthorize(STAFF)
    public ChequeDTO releaseOnline(@PathVariable UUID id) {
        return onlinePaymentService.releaseOnlinePending(id);
    }

    /** Number, bank, payer and the date on the paper — REGISTERED rows only, no journal. */
    @PutMapping("/{id}/details")
    @PreAuthorize(STAFF)
    public ChequeDTO details(@PathVariable UUID id, @jakarta.validation.Valid @RequestBody ChequeRowInput input) {
        return detailsService.updateDetails(id, input);
    }

    /**
     * Cash or a transfer taken at the counter against a lease that is on the books:
     * the row is created and received in one call, so the register never holds a
     * receipt that exists but has not arrived.
     */
    @PostMapping("/lease/{leaseId}/cash-receipt")
    @PreAuthorize(STAFF)
    public ChequeDTO cashReceipt(@PathVariable UUID leaseId, @jakarta.validation.Valid @RequestBody ChequeRowInput row) {
        return chequeService.cashReceipt(leaseId, row);
    }

    // ------------------------------------------------------------------
    // receipt
    // ------------------------------------------------------------------

    /**
     * The receipt for a cleared row (spec §9.3). RENTER is included because it is
     * their receipt; {@code RentReceiptService} decides whether this row is theirs.
     */
    @GetMapping("/{id}/receipt")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER', 'RENTER')")
    public ResponseEntity<byte[]> downloadReceipt(@PathVariable UUID id) {
        // F14-62: named after the RR receipt number (old rows keep receipt-<id8>.pdf).
        RentReceiptService.Receipt receipt = rentReceiptService.receipt(id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + receipt.fileName())
                .contentType(MediaType.APPLICATION_PDF)
                .body(receipt.pdf());
    }

    /** The cheques whose receipts go into one PDF. */
    public record CombinedReceiptRequest(
            @jakarta.validation.constraints.NotEmpty
            // Slack over the service's cap of 100 distinct receipts (it dedupes first); this only
            // stops a huge body being walked before that check runs.
            @jakarta.validation.constraints.Size(max = 500) java.util.List<UUID> chequeIds) { }

    /**
     * Several cleared rows of one contract as one PDF, a receipt per page. The same
     * roles and the same per-row checks as a single receipt.
     */
    @PostMapping("/receipts/combined")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER', 'RENTER')")
    public ResponseEntity<byte[]> downloadCombinedReceipt(@jakarta.validation.Valid @RequestBody CombinedReceiptRequest request) {
        RentReceiptService.Receipt receipt = rentReceiptService.combined(request.chequeIds());
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + receipt.fileName())
                .contentType(MediaType.APPLICATION_PDF)
                .body(receipt.pdf());
    }

    /**
     * Plan A6: one receipt, as a table, for the set of instruments handed over when
     * the contract was posted (its PDCs, and any cash or transfer received with
     * them). A renewal is its own contract, so a renewal's id gives the renewal's
     * set. Staff only: the renter keeps the per-row receipts in the portal.
     */
    @GetMapping("/lease/{leaseId}/contract-receipt")
    @PreAuthorize(STAFF)
    public ResponseEntity<byte[]> downloadContractReceipt(@PathVariable UUID leaseId) {
        RentReceiptService.Receipt receipt = contractReceiptService.receipt(leaseId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + receipt.fileName())
                .contentType(MediaType.APPLICATION_PDF)
                .body(receipt.pdf());
    }

    /**
     * The scan attached to a cheque, streamed from the organisation's private
     * container: staff within their scope (a property manager, their buildings), a
     * renter their own rows. The blob is stored without a content type, so the
     * type is taken from the path's extension; anything unrecognised is served as
     * an opaque download, never sniffed.
     */
    @GetMapping("/{id}/image")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER', 'RENTER')")
    public ResponseEntity<byte[]> image(@PathVariable UUID id) {
        ChequeQueryService.ChequeImageRef ref = queryService.imageOf(id);
        BlobStorageService.DownloadResult download;
        try {
            download = blobStorage.download(ref.tenantId(), ref.blobPath());
        } catch (BlobStorageService.BlobStorageException e) {
            // The row names a scan the container no longer holds (a retention purge
            // racing the row, a local stack without the blob): not found, like the rest.
            if (e.getCause() instanceof com.azure.storage.blob.models.BlobStorageException azure
                    && azure.getStatusCode() == 404) {
                throw new com.datagami.rentaxis.api.exception.NotFoundException("Cheque scan not found");
            }
            throw e;
        }
        String type = imageContentType(ref.blobPath(), download.contentType());
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, type)
                // Only an allowed image type is shown inline; anything else is a download.
                .header(HttpHeaders.CONTENT_DISPOSITION, IMAGE_TYPES.contains(type) ? "inline" : "attachment")
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=300")
                .header("X-Content-Type-Options", "nosniff")
                .body(download.bytes());
    }

    /**
     * The image types a scan is served inline as (PR #398 R1-P3-2). A stored type is
     * trusted only when it is one of these — never, say, {@code image/svg+xml}, which
     * would run script on the web origin through the proxy — else the path's
     * extension decides, else it is an opaque download.
     */
    static final java.util.Set<String> IMAGE_TYPES =
            java.util.Set.of("image/png", "image/jpeg", "image/heic", "image/heif", "image/webp");

    static String imageContentType(String blobPath, String stored) {
        String normalised = stored == null ? null : stored.split(";")[0].trim().toLowerCase(Locale.ROOT);
        if (normalised != null && IMAGE_TYPES.contains(normalised)) {
            return normalised;
        }
        String p = blobPath.toLowerCase(Locale.ROOT);
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".heic")) return "image/heic";
        if (p.endsWith(".heif")) return "image/heif";
        if (p.endsWith(".webp")) return "image/webp";
        return "application/octet-stream";
    }

    /** {@code YYYY-MM}, or the current month when the caller says nothing. */
    private static YearMonth parseMonth(String month) {
        if (month == null || month.isBlank()) {
            return YearMonth.now();
        }
        try {
            return YearMonth.parse(month.trim());
        } catch (DateTimeParseException e) {
            throw new BusinessRuleViolationException("month must be in YYYY-MM form, not '" + month + "'");
        }
    }
}
