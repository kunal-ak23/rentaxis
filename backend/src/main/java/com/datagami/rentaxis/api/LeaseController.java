package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.*;
import com.datagami.rentaxis.api.dto.BulkAttachChequesRequest;
import com.datagami.rentaxis.api.dto.BulkAttachChequesResponse;
import com.datagami.rentaxis.api.dto.SaveSettlementDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.lease.AddChargeRequest;
import com.datagami.rentaxis.api.dto.lease.AddendumResponse;
import com.datagami.rentaxis.api.dto.lease.AmendLeaseLinesRequest;
import com.datagami.rentaxis.api.dto.lease.ExtendLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.GenerateChequeNumbersRequest;
import com.datagami.rentaxis.api.dto.lease.GiveNoticeRequest;
import com.datagami.rentaxis.api.dto.lease.GenerateChequesRequest;
import com.datagami.rentaxis.api.dto.lease.LeaseAddendumDTO;
import com.datagami.rentaxis.api.dto.lease.LeaseLineDTO;
import com.datagami.rentaxis.api.dto.lease.PostLeaseResponse;
import com.datagami.rentaxis.api.dto.lease.RecordEjariRequest;
import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminationPreviewDTO;
import com.datagami.rentaxis.api.dto.settlement.FinalizeSettlementRequest;
import com.datagami.rentaxis.api.dto.settlement.SettlementStatementDTO;
import com.datagami.rentaxis.core.service.ContractGenerationService;
import com.datagami.rentaxis.core.service.cheque.ChequeDetailsService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.lease.LeaseVariationService;
import com.datagami.rentaxis.core.service.LeaseInteractionService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.SettlementService;
import com.datagami.rentaxis.core.service.renewal.RenewalOpportunityService;
import com.datagami.rentaxis.domain.entity.enums.InteractionDirection;
import com.datagami.rentaxis.domain.entity.enums.InteractionType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.api.CallerIdentity.callerId;

@RestController
@RequestMapping("/api/v1/leases")
@RequiredArgsConstructor
public class LeaseController {

    private final LeaseService leaseService;
    private final ContractGenerationService contractGenerationService;
    private final com.datagami.rentaxis.core.service.ContractPackService contractPackService;
    private final com.datagami.rentaxis.core.service.lease.ExecutedContractCopyService executedCopies;
    private final SettlementService settlementService;
    private final com.datagami.rentaxis.core.service.SettlementStatementPdfService settlementStatementPdf;
    private final RenewalOpportunityService renewalOpportunityService;
    private final LeaseInteractionService leaseInteractionService;
    private final ChequeGenerationService chequeGenerationService;
    private final ChequeDetailsService chequeDetailsService;
    private final LeasePostingService leasePostingService;
    private final com.datagami.rentaxis.core.service.lease.ContractAccountsReviewService accountsReview;
    private final LeaseRenewalService leaseRenewalService;
    private final LeaseTerminationService leaseTerminationService;
    private final LeaseVariationService leaseVariationService;
    private final com.datagami.rentaxis.core.service.lease.RentFreeService rentFreeService;
    private final com.datagami.rentaxis.core.service.lease.LeaseReductionService leaseReductionService;
    private final com.datagami.rentaxis.core.service.lease.LeaseAssignmentService leaseAssignmentService;
    private final com.datagami.rentaxis.core.service.lease.LeaseTransferService leaseTransferService;
    private final com.datagami.rentaxis.core.service.lease.LeaseBatchService leaseBatchService;
    private final com.datagami.rentaxis.core.service.renewal.RenewalMarkService renewalMarkService;
    private final com.datagami.rentaxis.core.service.lease.LeaseChainService leaseChainService;
    private final com.datagami.rentaxis.core.service.ledger.PropertyAccountService propertyAccountService;
    private final com.datagami.rentaxis.core.security.PropertyScope propertyScope;
    private final com.datagami.rentaxis.core.service.lease.BackdatedIncome backdatedIncome;
    private final com.datagami.rentaxis.core.service.lease.HoldoverService holdoverService;

    /**
     * ACCOUNTANT on every read below.
     *
     * <p>The role could already <em>post</em> a lease and could read its cheques
     * and its journals, but not load the lease itself — so the one person whose job
     * is to put a contract on the books could not open the contract. The write
     * endpoints are untouched: drafting, amending and terminating stay with the
     * admins and the manager. {@code LeaseAccessPolicy} already treats an accountant
     * as tenant-wide, so these are role gates catching up with the policy, not a new
     * scope.</p>
     */
    @GetMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<LeaseDTO>> getAllLeases() {
        return ResponseEntity.ok(leaseService.getAllLeases());
    }

    /**
     * {@code status} and {@code propertyId} are filters, not hints: they narrow the
     * query, so the page and its total describe the same set of contracts. The list
     * screen used to filter status over the page it had been given, which made the
     * paginator announce a total it was not showing.
     */
    @GetMapping("/paged")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<Page<LeaseDTO>> getLeasesPaged(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) LeaseStatus status,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) UUID buildingId,
            @RequestParam(required = false) List<LeaseStatus> excludeStatus,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDateTo,
            @RequestParam(required = false) String floor,
            @RequestParam(required = false) LeaseService.SuccessorState successor,
            @RequestParam(required = false) LeaseService.RenewalMark mark,
            @PageableDefault(size = 25, sort = "startDate", direction = Sort.Direction.DESC) Pageable pageable) {
        // Scale #16: the renewal season's filters — expiry window (inclusive), floor (unit-number
        // prefix, as /units/paged?floor=) and whether a renewal/transfer was already drafted.
        return ResponseEntity.ok(leaseService.getAllLeasesPaged(search, status, propertyId, buildingId, excludeStatus,
                new LeaseService.ExpiryFilter(endDateFrom, endDateTo, floor,
                        successor == null ? LeaseService.SuccessorState.ANY : successor,
                        mark == null ? LeaseService.RenewalMark.ANY : mark), pageable));
    }

    /**
     * Bulk cheque numbering (scale PR C ruling 2), step 1: the selected renewal drafts' grids,
     * each with the version to save against. Read-only; the roles of {@code GET /{id}/cheques}.
     */
    @PostMapping("/cheques-batch/load")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.lease.LeaseBatch.DraftGrid>> loadChequeDrafts(
            @Valid @RequestBody com.datagami.rentaxis.api.dto.lease.LeaseBatch.DraftsRequest request) {
        return ResponseEntity.ok(leaseBatchService.draftGrids(request));
    }

    /**
     * Step 2: save each draft's cheque numbers, banks and dates through the single grid save
     * ({@code PUT /{id}/cheques}), one transaction per draft, refusals per draft and per row.
     * Writes no journal: the rows are DRAFT. The roles of the single save.
     */
    @PostMapping("/cheques-batch")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.lease.LeaseBatch.DraftNumbersRow>> saveChequeNumbers(
            @Valid @RequestBody com.datagami.rentaxis.api.dto.lease.LeaseBatch.ChequeNumbersRequest request) {
        return ResponseEntity.ok(leaseBatchService.saveChequeNumbers(request));
    }

    /** The optional body of a "not renewing" mark. */
    public record NotRenewingRequest(@jakarta.validation.constraints.Size(max = 500) String note) {
    }

    /**
     * Scale PR C ruling: mark the contract "not renewing" — a soft, reversible note on its renewal
     * opportunity (who, when, why). It gives no notice and changes nothing on the lease or the
     * unit; Give notice stays its own act. The roles of the single renew.
     */
    @PostMapping("/{id}/renewal/not-renewing")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<com.datagami.rentaxis.core.service.renewal.RenewalMarkService.Mark> markNotRenewing(
            @PathVariable UUID id, @Valid @RequestBody(required = false) NotRenewingRequest request) {
        return ResponseEntity.ok(renewalMarkService.markNotRenewing(id, request == null ? null : request.note(), callerId()));
    }

    /** Undo the "not renewing" mark. */
    @DeleteMapping("/{id}/renewal/not-renewing")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<com.datagami.rentaxis.core.service.renewal.RenewalMarkService.Mark> undoNotRenewing(
            @PathVariable UUID id) {
        return ResponseEntity.ok(renewalMarkService.undo(id));
    }

    /**
     * Bulk renew (scale #16): one rule — no change, +x %, or +amount, whole AED — applied to
     * each contract, each drafted by the single renew in a transaction of its own. Drafts
     * only: nothing posts; the drafts go through review and the bulk post like any other.
     * Open to the roles the single renew admits.
     */
    @PostMapping("/renew-batch")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.lease.LeaseBatch.RenewRow>> renewBatch(
            @Valid @RequestBody com.datagami.rentaxis.api.dto.lease.LeaseBatch.RenewRequest request) {
        return ResponseEntity.ok(leaseBatchService.renew(request));
    }

    /**
     * Bulk terminate, step 1 (scale #17): each contract's termination preview — the
     * settlement figures, the cheque split, the problems and the notices — or why it cannot
     * be terminated. Writes nothing. Open to the roles the single preview admits.
     */
    @PostMapping("/terminate-batch/preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.lease.LeaseBatch.TerminatePreviewRow>> previewTerminateBatch(
            @Valid @RequestBody com.datagami.rentaxis.api.dto.lease.LeaseBatch.TerminateRequest request) {
        return ResponseEntity.ok(leaseBatchService.previewTerminations(request));
    }

    /**
     * Bulk terminate, step 2: each contract ended by the single terminate with the preview's
     * default cheque split, all or nothing per contract; a refusal is reported on its row and
     * the others go through. Finance roles only, as the single terminate.
     */
    @PostMapping("/terminate-batch")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.lease.LeaseBatch.TerminateRow>> terminateBatch(
            @Valid @RequestBody com.datagami.rentaxis.api.dto.lease.LeaseBatch.TerminateRequest request) {
        return ResponseEntity.ok(leaseBatchService.terminate(request, callerId()));
    }

    @GetMapping("/property/{propertyId}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<LeaseDTO>> getLeasesByPropertyId(@PathVariable UUID propertyId) {
        return ResponseEntity.ok(leaseService.getLeasesByPropertyId(propertyId));
    }

    @GetMapping("/my-leases")
    @PreAuthorize("hasRole('RENTER')")
    public ResponseEntity<List<LeaseDTO>> getMyLeases() {
        UUID userId = callerId();
        return ResponseEntity.ok(leaseService.getLeasesForRenterUser(userId));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<LeaseDTO> getLeaseById(@PathVariable UUID id) {
        return ResponseEntity.ok(leaseService.getLeaseById(id));
    }

    /**
     * #100-e: the lease's whole history — every renewal and unit transfer, oldest
     * first, each labelled RENEWED or TRANSFERRED. The same read gate as
     * {@code GET /{id}}; contracts of the chain on a building the caller may not
     * read are left out.
     */
    @GetMapping("/{id}/chain")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.lease.LeaseChainLinkDTO>> getLeaseChain(@PathVariable UUID id) {
        return ResponseEntity.ok(leaseChainService.chain(id));
    }

    /**
     * Client request (2026-10-28): the Ledger each charge type's line takes on this
     * property when the user picks none, so the New Contract grid shows it as soon as
     * the Particulars is chosen. The roles that edit a contract's lines somewhere
     * (draft, amend, extend, addenda, renew); another tenant's property, or one a
     * manager is not assigned to, is a 404.
     */
    @GetMapping("/line-accounts")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.lease.LineAccountSuggestionDTO>> lineAccounts(
            @RequestParam UUID propertyId) {
        propertyAccountService.requireOwnProperty(propertyId);
        propertyScope.requireCanAccessProperty(propertyId);
        return ResponseEntity.ok(leaseService.lineAccountSuggestions(propertyId));
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<LeaseDTO> createDraftLease(@Valid @RequestBody CreateLeaseDTO dto) {
        return ResponseEntity.status(HttpStatus.CREATED).body(leaseService.createDraftLease(dto));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<LeaseDTO> updateDraftLease(@PathVariable UUID id, @Valid @RequestBody CreateLeaseDTO dto,
                                                     @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        // Break-it R2 F3: the version the editor loaded, in the body or If-Match.
        if (dto.getVersion() == null) dto.setVersion(LeaseService.versionFromIfMatch(ifMatch));
        return ResponseEntity.ok(guardedLeaseWrite(dto.getVersion(), () -> leaseService.updateDraftLease(id, dto)));
    }

    /**
     * Spec §4a/§4c: what renewing on these terms would draft — the rent before and
     * after, the copied lines, the one-off lines not copied, and the notice threshold.
     * Writes nothing.
     */
    @GetMapping("/{id}/renewal-preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER')")
    public ResponseEntity<com.datagami.rentaxis.api.dto.lease.RenewalPreviewDTO> renewalPreview(
            @PathVariable UUID id,
            @RequestParam java.time.LocalDate startDate,
            @RequestParam java.time.LocalDate endDate,
            @RequestParam(required = false) com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest.RentChange.Mode mode,
            @RequestParam(required = false) java.math.BigDecimal percent,
            @RequestParam(required = false) java.math.BigDecimal amount,
            @RequestParam(defaultValue = "false") boolean carryDeposit) {
        var r = new com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest(null, startDate, endDate, null, carryDeposit,
                new com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest.RentChange(mode, percent, amount), null, null);
        return ResponseEntity.ok(leaseRenewalService.preview(id, r));
    }

    /**
     * Spec §4b (#50): replace a DRAFT lease's rent-free periods. The contract's rent
     * line carries the concession; the draft cheque grid is dropped for regeneration.
     */
    @PutMapping("/{id}/rent-free-periods")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<LeaseDTO> replaceRentFreePeriods(
            @PathVariable UUID id,
            @RequestBody List<com.datagami.rentaxis.api.dto.lease.@Valid RentFreePeriodDTO> periods,
            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        Long expected = LeaseService.versionFromIfMatch(ifMatch);
        return ResponseEntity.ok(guardedLeaseWrite(expected, () -> rentFreeService.replace(id, periods, expected)));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<Void> deleteDraftLease(@PathVariable UUID id) {
        leaseService.deleteDraftLease(id);
        return ResponseEntity.noContent().build();
    }

    // --- Posting -----------------------------------------------------------

    /** Break-it R2 F2: the optional body of a post — the lease version the dialog loaded. */
    public record PostLeaseRequest(Long version, java.time.LocalDate incomeFrom) {
        public PostLeaseRequest(Long version) {
            this(version, null);
        }
    }
    //
    // PUT /{id}/activate is gone. A lease used to become ACTIVE by a status change
    // with no journal behind it, so "active" and "on the books" were two separate
    // truths about the same contract. Post is the only path to ACTIVE now
    // (spec §6.3): it writes the TCO and the PDRs, claims the unit and flips the
    // status in one transaction.

    /**
     * Post the lease: one TCO dated the contract date, one PDR per cheque, unit
     * claimed, status ACTIVE.
     *
     * <p>{@code dryRun=true} runs every validation and returns 200 with the list of
     * problems, having written nothing — no journals, no status change, not even an
     * entry number. It is what the review step before the button calls, and it is
     * the same validation the real post runs, so the two cannot disagree.</p>
     */
    @PostMapping("/{id}/post")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<Object> postLease(@PathVariable UUID id,
                                            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
                                            @RequestBody(required = false) PostLeaseRequest body,
                                            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        // Break-it R2 F2: the version the Post dialog loaded; absent = an older client, not checked.
        Long expected = body != null && body.version() != null ? body.version() : LeaseService.versionFromIfMatch(ifMatch);
        // Client answer #2: the post is accounts' approval. With the organisation's approval
        // switch ON, a contract leasing has not submitted is refused (and the dry run says so).
        return ResponseEntity.ok(dryRun
                ? accountsReview.dryRun(id)
                : guardedLeaseWrite(expected, () -> accountsReview.post(id, expected,
                        body != null ? body.incomeFrom() : null)));
    }

    /**
     * Back-dated contracts: whether this contract started before the month of its
     * contract date, the months its income may start from, and what the catch-up on
     * the posting date would fold for {@code incomeFrom} (default: the contract
     * date's month).
     */
    @GetMapping("/{id}/income-from")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<com.datagami.rentaxis.core.service.lease.BackdatedIncome.Options> incomeFromOptions(
            @PathVariable UUID id,
            @RequestParam(name = "incomeFrom", required = false)
            @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE)
            java.time.LocalDate incomeFrom) {
        return ResponseEntity.ok(backdatedIncome.options(id, incomeFrom));
    }

    /** A lease on hold whose renter left: the use-and-occupation charge a move-out on {@code movedOutOn} would raise. */
    @GetMapping("/{id}/holdover/vacate-preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<com.datagami.rentaxis.core.service.lease.HoldoverService.VacatePreview> holdoverVacatePreview(
            @PathVariable UUID id,
            @RequestParam(name = "movedOutOn")
            @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE)
            java.time.LocalDate movedOutOn) {
        return ResponseEntity.ok(holdoverService.previewVacate(id, movedOutOn));
    }

    /** Charges the held-over days as use and occupation (dated today), then EXPIRED with the unit released. */
    @PostMapping("/{id}/holdover/vacate")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<com.datagami.rentaxis.core.service.lease.HoldoverService.VacateResult> holdoverVacate(
            @PathVariable UUID id,
            @RequestBody com.datagami.rentaxis.core.service.lease.HoldoverService.VacateRequest body) {
        return ResponseEntity.ok(holdoverService.vacate(id, body));
    }

    /**
     * Replace a posted lease's lines: the current TCO is reversed by a TCR and a
     * fresh TCO is posted in its place. Only while every cheque is still REGISTERED.
     */
    @PostMapping("/{id}/amend-lines")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<PostLeaseResponse> amendLeaseLines(@PathVariable UUID id,
                                                             @Valid @RequestBody AmendLeaseLinesRequest request) {
        return ResponseEntity.ok(leasePostingService.amendLines(id, request));
    }

    /**
     * The lease's charged particulars. Also carried inline on the lease itself;
     * this exists for the screens that render the lines on their own.
     */
    @GetMapping("/{id}/lines")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<LeaseLineDTO>> getLeaseLines(@PathVariable UUID id) {
        return ResponseEntity.ok(leaseService.getLines(id));
    }

    // --- Cheque grid -------------------------------------------------------
    //
    // PUT /{id}/payment-schedule is gone. The payment plan is no longer a side
    // effect of the lease: cheques are generated explicitly against the lease's
    // lines and edited row by row here.
    //
    // These sit on the lease rather than on the cheque register because they are
    // operations on a draft contract, not on the register's worklist — the rows
    // they write are DRAFT and the register cannot see them at all.

    /** The lease's grid, every status, in schedule order. */
    @GetMapping("/{id}/cheques")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<ChequeDTO>> getCheques(@PathVariable UUID id) {
        return ResponseEntity.ok(chequeGenerationService.list(id));
    }

    /** Cut the lease's lines into a fresh draft grid, replacing the previous draft rows. */
    @PostMapping("/{id}/cheques/generate")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<ChequeDTO>> generateCheques(
            @PathVariable UUID id,
            @RequestBody(required = false) GenerateChequesRequest request,
            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        Long expected = LeaseService.versionFromIfMatch(ifMatch);
        return withLeaseVersion(guardedLeaseWrite(expected, () -> chequeGenerationService.generate(id, request, expected)));
    }

    /** What generate would write for this request, written nowhere (the wizard's suggested schedule). */
    @PostMapping("/{id}/cheques/preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<ChequeGenerationService.PreviewRow>> previewCheques(
            @PathVariable UUID id,
            @RequestBody(required = false) GenerateChequesRequest request) {
        return ResponseEntity.ok(chequeGenerationService.preview(id, request));
    }

    /** Number the draft PDC rows sequentially from the renter's first cheque. */
    @PostMapping("/{id}/cheques/numbers")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<ChequeDTO>> generateChequeNumbers(
            @PathVariable UUID id,
            @Valid @RequestBody GenerateChequeNumbersRequest request) {
        return ResponseEntity.ok(chequeGenerationService.generateNumbers(id, request.startingNumber(),
                request.routingNumber(), request.accountNo()));
    }

    /** Replace the draft grid with the edited rows. */
    @PutMapping("/{id}/cheques")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<ChequeDTO>> saveChequeRows(
            @PathVariable UUID id,
            @RequestBody List<@Valid ChequeRowInput> rows,
            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        Long expected = LeaseService.versionFromIfMatch(ifMatch);
        return withLeaseVersion(guardedLeaseWrite(expected, () -> chequeGenerationService.saveRows(id, rows, expected)));
    }

    /**
     * Review A M3: a grid write moves the lease's version; the rows go back as before
     * and the new version rides in {@code X-Lease-Version}, so the screen that wrote
     * them names it on its next write instead of refusing itself (409 lease.changed).
     */
    private static ResponseEntity<List<ChequeDTO>> withLeaseVersion(ChequeGenerationService.VersionedCheques r) {
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (r.leaseVersion() != null) ok = ok.header(LEASE_VERSION_HEADER, String.valueOf(r.leaseVersion()));
        return ok.body(r.cheques());
    }

    /**
     * Review A N4: a write that named the lease version it saw and lost a race to
     * another writer — both passed {@code requireVersion}, the other committed first,
     * and this one's versioned UPDATE (the forced increment, or the flush) matched no
     * row — is the same answer as a stale version: 409 {@code lease.changed}, so the
     * screen reloads instead of offering "try again" on figures it never saw. Only
     * the lease's own optimistic-lock failure is mapped, and only for a request that
     * named a version; everything else keeps the generic concurrency 409.
     */
    static <T> T guardedLeaseWrite(Long expectedVersion, java.util.function.Supplier<T> write) {
        try {
            return write.get();
        } catch (RuntimeException e) {
            if (expectedVersion != null && isLeaseOptimisticLockFailure(e)) {
                throw new com.datagami.rentaxis.api.exception.ContractChangedException();
            }
            throw e;
        }
    }

    static boolean isLeaseOptimisticLockFailure(Throwable e) {
        String lease = com.datagami.rentaxis.domain.entity.Lease.class.getName();
        for (Throwable c = e; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof org.springframework.orm.ObjectOptimisticLockingFailureException o
                    && lease.equals(o.getPersistentClassName())) {
                return true;
            }
            if (c instanceof jakarta.persistence.OptimisticLockException o
                    && o.getEntity() instanceof com.datagami.rentaxis.domain.entity.Lease) {
                return true;
            }
            if (c instanceof org.hibernate.StaleObjectStateException so && lease.equals(so.getEntityName())) {
                return true;
            }
        }
        return false;
    }

    /** Review A M3: the response header that carries the lease version a grid write left behind. */
    public static final String LEASE_VERSION_HEADER = "X-Lease-Version";

    // --- Termination (spec §9.1) -------------------------------------------

    /**
     * The renter has said they are leaving: ACTIVE → NOTICE_GIVEN.
     *
     * <p>Open to PROPERTY_MANAGER as well as the finance roles, and scoped by
     * {@code LeaseAccessPolicy} to the buildings they are assigned (a lease
     * elsewhere is a 404, not a 403). Taking a renter's notice is the building
     * manager's job — it writes no journal, hands nothing back and leaves every
     * instrument on the register exactly where it was — which is why this is one
     * role wider than {@link #terminateLease}.</p>
     *
     * <p>The body is optional; anything in {@code notes} goes on the lease's event
     * trail. A lease that is not ACTIVE is refused with a 400.</p>
     */
    @PostMapping("/{id}/notice")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<LeaseDTO> giveNotice(
            @PathVariable UUID id,
            @RequestBody(required = false) GiveNoticeRequest request) {
        UUID byUser = callerId();
        return ResponseEntity.ok(leaseService.giveNotice(id,
                request == null ? new GiveNoticeRequest(null) : request, byUser));
    }

    /**
     * What ending the contract on {@code date} would do, with nothing written: the
     * rent earned through that day, what has already been recognised, the advance
     * rent to be handed back, the default return/keep split of the uncleared
     * register rows, and the receivable the renter would be left with.
     *
     * <p>Open to PROPERTY_MANAGER as well as the finance roles, scoped by
     * {@code LeaseAccessPolicy} to the buildings they are assigned. Looking at the
     * consequences of a move-out is the building manager's job; posting the
     * journals that end a contract is the accountant's, which is why
     * {@link #terminateLease} is one role narrower.</p>
     */
    @GetMapping("/{id}/terminate/preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<TerminationPreviewDTO> previewTermination(
            @PathVariable UUID id,
            @RequestParam("date") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ResponseEntity.ok(leaseTerminationService.preview(id, date));
    }

    /**
     * End the contract on {@code terminationDate}: the chosen uncleared cheques go
     * back with their {@code PDR}s reversed, recognition is truncated, the unearned
     * rent comes back as one {@code TCR}, and the lease goes TERMINATED. One
     * transaction — see {@code LeaseTerminationService}.
     */
    @PostMapping("/{id}/terminate")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<LeaseDTO> terminateLease(
            @PathVariable UUID id,
            @Valid @RequestBody TerminateLeaseRequest request) {
        UUID byUser = callerId();
        return ResponseEntity.ok(leaseTerminationService.terminate(id, request, byUser));
    }

    /**
     * The move-out statement, computed live from the ledger (spec §9.2).
     *
     * <p>The path is the one the screen has always called; what comes back is no
     * longer a deposit-minus-arrears guess but the statement itself — earned rent,
     * cleared receipts, the receivable's own balance, deposits held, outstanding
     * penalties, the draft's lines and the net refund. ACCOUNTANT is admitted
     * because this is a finance document; a PROPERTY_MANAGER is admitted for the
     * buildings they were assigned and scoped to them by {@code LeaseAccessPolicy}
     * (a lease elsewhere is a 404, not a 403).</p>
     */
    @GetMapping("/{id}/settlement/preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<SettlementStatementDTO> getSettlementStatement(@PathVariable UUID id) {
        return ResponseEntity.ok(settlementService.statement(id));
    }

    @GetMapping("/{id}/settlement")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<SettlementResponseDTO> getSettlement(@PathVariable UUID id) {
        try {
            return ResponseEntity.ok(settlementService.buildSettlementResponse(id));
        } catch (com.datagami.rentaxis.api.exception.NotFoundException e) {
            return ResponseEntity.notFound().build();
        }
    }

    /**
     * Save the settlement's lines.
     *
     * <p>PROPERTY_MANAGER is <em>not</em> here, and that asymmetry with the
     * statement above is the same one preview/terminate draws: deciding what comes
     * out of a renter's deposit is the accountant's call, looking at what a move-out
     * costs is the building manager's.</p>
     */
    @PostMapping("/{id}/settlement/draft")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<SettlementResponseDTO> saveSettlementDraft(
            @PathVariable UUID id,
            @Valid @RequestBody SaveSettlementDTO dto) {
        UUID userId = callerId();
        settlementService.saveDraft(id, dto, userId);
        return ResponseEntity.ok(settlementService.buildSettlementResponse(id));
    }

    /**
     * Finalise the settlement: one {@code STL} on {@code settlementDate}, and the
     * lease CLOSED when nothing is left to collect (spec §9.2).
     *
     * <p><b>It does not terminate the lease.</b> Termination is its own act with
     * its own date, its own cheque decisions and its own journals
     * ({@code POST /{id}/terminate}), and it happens <em>first</em>: the statement
     * this finalises is drawn from the receivable that termination leaves behind.
     * A lease that is still running is refused.</p>
     *
     * <p>Returns the settlement, not the lease: the interesting result is the
     * journal number, the refund or balance due, and the collection row — all of
     * which are on the settlement. The lease's new status is one more
     * {@code GET /leases/{id}} away and the screen already has it.</p>
     */
    @PostMapping("/{id}/settlement/finalize")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<SettlementResponseDTO> finalizeSettlement(
            @PathVariable UUID id,
            @RequestBody(required = false) FinalizeSettlementRequest body) {
        UUID settledBy = callerId();
        return ResponseEntity.ok(settlementService.finalizeSettlement(id, body, settledBy));
    }

    /**
     * Plan A7: <b>Record settlement payment</b> — cash, a bank transfer or a cheque
     * against the balance-due row a FINALIZED settlement raised. Finance roles only,
     * like finalise. Returns the payment's register row.
     */
    @PostMapping("/{id}/settlement/payment")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<com.datagami.rentaxis.api.dto.cheque.ChequeDTO> recordSettlementPayment(
            @PathVariable UUID id,
            @Valid @RequestBody com.datagami.rentaxis.api.dto.settlement.SettlementPaymentRequest body) {
        return ResponseEntity.ok(settlementService.recordPayment(id, body));
    }

    /**
     * Plan A7 review (M3): after finalise, apply the deposit left refundable against
     * the balance still open: {@code min(refund outstanding, balance)}, Dr refunds
     * payable / Cr rent receivable, and the balance row reduced by it. Finance roles
     * only. {@code date} defaults to today.
     */
    @PostMapping("/{id}/settlement/apply-deposit")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<SettlementResponseDTO> applySettlementDeposit(
            @PathVariable UUID id,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(
                    iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate date) {
        return ResponseEntity.ok(settlementService.applyDepositToBalance(id, date));
    }

    /**
     * Plan A7: the settlement statement as a PDF, at any stage — a draft prints the
     * live figures for the tenant to agree before anything is posted; a FINALIZED
     * settlement prints what was posted. Readable by the roles that may read the
     * statement, a property manager for their own buildings only.
     */
    @GetMapping("/{id}/settlement/statement.pdf")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<byte[]> settlementStatementPdf(@PathVariable UUID id) {
        com.datagami.rentaxis.core.service.RentReceiptService.Receipt pdf = settlementStatementPdf.pdf(id);
        return ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + pdf.fileName())
                .contentType(org.springframework.http.MediaType.APPLICATION_PDF)
                .body(pdf.pdf());
    }

    // --- Renewal chain and extension (spec §6.6, §6.7) ---------------------

    /**
     * Draft the successor to this lease: same unit, same renter, new term, and a
     * link back to the contract it replaces.
     *
     * <p>Open to PROPERTY_MANAGER as well as the finance roles, and that asymmetry
     * with <em>post</em> is deliberate: drafting next year's contract is the
     * building manager's job — it writes no journals and changes nothing about the
     * lease being renewed — while deciding when it goes on the books is the
     * accountant's.</p>
     */
    @PostMapping("/{id}/renew")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<LeaseDTO> renewLease(@PathVariable UUID id,
                                               @Valid @RequestBody RenewLeaseRequest request) {
        return ResponseEntity.ok(leaseRenewalService.renew(id, request));
    }

    /**
     * Extend a posted lease: new lines for the extra window, a further TCO for
     * them, the cheques that pay for it registered on the spot.
     *
     * <p>Finance roles only. Unlike a renewal this posts immediately — there is no
     * draft to review, because the lease is already on the books and its grid
     * closed when it posted.</p>
     */
    @PostMapping("/{id}/extend")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<PostLeaseResponse> extendLease(@PathVariable UUID id,
                                                         @Valid @RequestBody ExtendLeaseRequest request) {
        return ResponseEntity.ok(leaseRenewalService.extend(id, request));
    }

    /**
     * Add a charge to a posted lease mid-term, as a numbered addendum: a further
     * TCO for the new lines, the cheques that pay for it registered on the spot.
     * Finance roles only, like /extend — it posts immediately.
     */
    @PostMapping("/{id}/addenda")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<AddendumResponse> addCharge(@PathVariable UUID id,
                                                      @Valid @RequestBody AddChargeRequest request) {
        return ResponseEntity.ok(leaseVariationService.addCharge(id, request));
    }

    @GetMapping("/{id}/addenda")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<LeaseAddendumDTO>> listAddenda(@PathVariable UUID id) {
        return ResponseEntity.ok(leaseVariationService.list(id));
    }

    /**
     * F14-32: what a mid-term reduction (credit addendum) would do, with nothing
     * written. Readable, like the termination preview.
     */
    @PostMapping("/{id}/reductions/preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<com.datagami.rentaxis.api.dto.lease.ReductionPreviewDTO> previewReduction(
            @PathVariable UUID id, @Valid @RequestBody com.datagami.rentaxis.api.dto.lease.ReduceLeaseRequest request) {
        return ResponseEntity.ok(leaseReductionService.preview(id, request));
    }

    /** F14-32: post a mid-term reduction as a numbered credit addendum. Finance roles, like /addenda. */
    @PostMapping("/{id}/reductions")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<AddendumResponse> reduce(@PathVariable UUID id,
            @Valid @RequestBody com.datagami.rentaxis.api.dto.lease.ReduceLeaseRequest request) {
        return ResponseEntity.ok(leaseReductionService.reduce(id, request));
    }

    // --- Spec 2026-09-24 §2: unit transfer ----------------------------------

    /**
     * Draft the transfer: B on the target unit from the day after the move date,
     * with the cheque plan. Writes nothing to the ledger; posting B completes it
     * (POST /{B}/post, finance roles). Manageable, like a renewal draft.
     */
    @PostMapping("/{id}/transfer")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<LeaseDTO> transferLease(@PathVariable UUID id,
            @Valid @RequestBody com.datagami.rentaxis.api.dto.lease.TransferLeaseRequest request) {
        return ResponseEntity.ok(leaseTransferService.draft(id, request, leasePostingService));
    }

    @GetMapping("/{id}/transfer/preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<com.datagami.rentaxis.api.dto.lease.TransferPreviewDTO> previewTransfer(
            @PathVariable UUID id,
            @RequestParam @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate moveDate,
            @RequestParam UUID targetUnitId,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate endDate) {
        return ResponseEntity.ok(leaseTransferService.preview(id, moveDate, targetUnitId, endDate));
    }

    // --- F14-39: assignment to another renter -----------------------------

    /** Draft an assignment: writes nothing to the ledger. Manageable, like a renewal draft. */
    @PostMapping("/{id}/assignments")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<com.datagami.rentaxis.api.dto.lease.LeaseAssignmentDTO> draftAssignment(
            @PathVariable UUID id, @RequestBody com.datagami.rentaxis.api.dto.lease.AssignLeaseRequest request) {
        return ResponseEntity.ok(leaseAssignmentService.draft(id, request));
    }

    @GetMapping("/{id}/assignments")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<com.datagami.rentaxis.api.dto.lease.LeaseAssignmentDTO>> listAssignments(@PathVariable UUID id) {
        return ResponseEntity.ok(leaseAssignmentService.list(id));
    }

    /** Post it: one journal moves the outgoing renter's balances. Finance roles, like Post. */
    @PostMapping("/{id}/assignments/{assignmentId}/post")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<com.datagami.rentaxis.api.dto.lease.LeaseAssignmentDTO> postAssignment(
            @PathVariable UUID id, @PathVariable UUID assignmentId,
            @RequestBody(required = false) Map<String, Boolean> body) {
        return ResponseEntity.ok(leaseAssignmentService.post(id, assignmentId,
                body == null ? null : body.get("takeOverOverdue")));
    }

    @DeleteMapping("/{id}/assignments/{assignmentId}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<Void> cancelAssignment(@PathVariable UUID id, @PathVariable UUID assignmentId) {
        leaseAssignmentService.cancel(id, assignmentId);
        return ResponseEntity.noContent().build();
    }

    /** Fill in the Ejari a variation was re-registered under; blank until then ("Ejari pending"). */
    @PatchMapping("/{id}/addenda/{addendumId}/ejari")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<LeaseAddendumDTO> recordAddendumEjari(@PathVariable UUID id,
                                                               @PathVariable UUID addendumId,
                                                               @Valid @RequestBody RecordEjariRequest request) {
        return ResponseEntity.ok(leaseVariationService.recordEjari(id, addendumId, request.ejariNumber()));
    }

    @GetMapping("/{id}/events")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<LeaseEventDTO>> getLeaseEvents(@PathVariable UUID id) {
        return ResponseEntity.ok(leaseService.getLeaseEvents(id));
    }

    // --- Contract Generation Endpoints ---

    @PostMapping("/{id}/generate-contract")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<LeaseDocumentDTO> generateContract(@PathVariable UUID id) {
        return ResponseEntity.ok(contractGenerationService.generateContract(id));
    }

    /** 27 Nov: freeze a signed contract that has no saved PDF, so later changes never alter it. */
    @PostMapping("/{id}/contract/save-signed")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<LeaseDocumentDTO> saveSignedContract(@PathVariable UUID id) {
        return ResponseEntity.ok(contractGenerationService.saveSignedContract(id));
    }

    @PostMapping("/{id}/generate-contract/preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<byte[]> previewContract(@PathVariable UUID id) {
        byte[] pdf = contractGenerationService.previewContract(id);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"lease-preview.pdf\"")
                .body(pdf);
    }

    /**
     * Issue the executed copy (the signed contract with the organisation's stamp)
     * now — for when the automatic issue at posting failed, or the stamp was added
     * after posting. Returns the copy (the existing one if already issued); 409 when
     * none is due (no stamp, not signed, or no stored signed contract).
     */
    @PostMapping("/{id}/executed-copy")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<LeaseDocumentDTO> issueExecutedCopy(@PathVariable UUID id) {
        return executedCopies.issue(id).map(ResponseEntity::ok).orElseThrow(() ->
                new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                        "No executed copy is due: the organisation has no stamp, the contract is not signed, "
                                + "or it has no stored signed contract."));
    }

    @GetMapping("/{id}/documents")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'RENTER')")
    public ResponseEntity<List<LeaseDocumentDTO>> getDocuments(@PathVariable UUID id) {
        return ResponseEntity.ok(contractGenerationService.getDocuments(id));
    }

    /**
     * The lease's contract as a PDF (#38): the stored one, or the posted lease
     * rendered on the fly when none was generated (a renewal). Renter-scoped by
     * {@code LeaseAccessPolicy}: a renter gets only their own lease's contract.
     */
    @GetMapping("/{id}/contract")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER', 'RENTER')")
    public ResponseEntity<byte[]> downloadCurrentContract(@PathVariable UUID id) {
        byte[] content = contractGenerationService.currentContractPdf(id);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"contract-" + id + ".pdf\"")
                .body(content);
    }

    /**
     * The contract pack (client, 5 Dec 2026): one PDF with the tenancy form, the
     * addendum, the lease agreement, the approval form (new lease or renewal) and the
     * lease checklist. The approval form and checklist are internal, so this is for
     * staff only: admins, the building's property manager (leasing prints it to hand
     * to accounts, client answer #2) and accountants (who check against it); a
     * manager is held to their buildings by requireReadable. The renter's contract
     * downloads are unchanged.
     */
    @GetMapping("/{id}/contract-pack")
    // Client answer #2: leasing prints it to submit the contract to accounts, and accounts
    // check against it, so a property manager (their buildings, LeaseAccessPolicy) and an
    // accountant print it too. Staff only; the renter's contract downloads are unchanged.
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'ACCOUNTANT')")
    public ResponseEntity<byte[]> downloadContractPack(@PathVariable UUID id) {
        var pack = contractPackService.pack(id);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + pack.fileName() + "\"")
                .body(pack.pdf());
    }

    @GetMapping("/documents/{docId}/download")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'PROPERTY_MANAGER', 'RENTER')")
    public ResponseEntity<byte[]> downloadDocument(@PathVariable UUID docId) {
        byte[] content = contractGenerationService.getDocumentContent(docId);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"contract-" + docId + ".pdf\"")
                .body(content);
    }

    // --- Renter Portal Endpoints ---
    // The renter is the verified principal (CallerIdentity), never X-User-Id:
    // on the bearer path that header is the caller's to choose (PR #342).

    @PutMapping("/{id}/accept")
    @PreAuthorize("hasRole('RENTER')")
    public ResponseEntity<LeaseDTO> acceptLease(@PathVariable UUID id,
                                                @RequestParam(required = false) UUID documentId) {
        UUID userId = callerId();
        return ResponseEntity.ok(leaseService.acceptLease(id, userId, documentId));
    }

    @PutMapping("/{id}/reject")
    @PreAuthorize("hasRole('RENTER')")
    public ResponseEntity<LeaseDTO> rejectLease(@PathVariable UUID id) {
        UUID userId = callerId();
        return ResponseEntity.ok(leaseService.rejectLease(id, userId));
    }

    // --- Bulk Cheque Attach ---

    /**
     * A stack of scanned cheques assigned to the lease's register rows in one act.
     *
     * <p>Targets the rows themselves — a DRAFT row of the grid or a REGISTERED
     * instrument — and writes only number, bank, payer, date and image. Nothing
     * posts: the receivable was raised when the row registered and is exactly the
     * same size afterwards. A DEPOSITED or later row is refused with the same
     * error-row shape as any other bad item.</p>
     */
    @PostMapping("/{leaseId}/cheques/bulk-attach")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<BulkAttachChequesResponse> bulkAttachCheques(
            @PathVariable UUID leaseId,
            @Valid @RequestBody BulkAttachChequesRequest request) {
        return ResponseEntity.ok(new BulkAttachChequesResponse(
                chequeDetailsService.bulkAttach(leaseId, request.getItems())));
    }

    // --- Renewal ---

    @PostMapping("/{id}/renewal/mark-renewed")
    @PreAuthorize("hasAnyAuthority('ROLE_TENANT_ADMIN','ROLE_PROPERTY_MANAGER')")
    public ResponseEntity<Map<String, Object>> markRenewed(
            @PathVariable UUID id,
            @RequestBody(required = false) MarkRenewedRequest req,
            @AuthenticationPrincipal String userIdStr) {
        var opp = renewalOpportunityService.markRenewed(id);
        if (req != null && req.note() != null && !req.note().isBlank()) {
            leaseInteractionService.create(id,
                    new CreateInteractionRequest(
                            InteractionType.NOTE,
                            InteractionDirection.INTERNAL,
                            java.time.Instant.now(),
                            req.note(),
                            null,
                            null),
                    UUID.fromString(userIdStr));
        }
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("id", opp.getId());
        body.put("stage", opp.getStage().name());
        body.put("outcome", opp.getOutcome() != null ? opp.getOutcome().name() : null);
        body.put("closedAt", opp.getClosedAt() != null ? opp.getClosedAt().toString() : null);
        return ResponseEntity.ok(body);
    }

}
