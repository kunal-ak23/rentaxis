package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.bank.BankRecDTOs;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.report.statement.ReportCsv;
import com.datagami.rentaxis.core.service.bank.*;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.BankAccount;
import com.datagami.rentaxis.domain.repository.BankAccountRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDate;
import java.util.*;

/**
 * Finance → Bank reconciliation (finance-ops spec §3): leaf sets, the column
 * mapping, statement imports, the matching workspace and the create-from-line
 * actions. SUPER_ADMIN (acting in an organisation), TENANT_ADMIN and
 * ACCOUNTANT; a property manager has none of it and keeps the cheque actions on
 * the cheque register.
 */
@RestController
@RequestMapping("/api/v1/finance/bank-reconciliation")
@PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','ACCOUNTANT')")
public class BankReconciliationController {

    private final BankAccountLedgerService ledgers;
    private final BankStatementImportService imports;
    private final BankMatchService matches;
    private final BankLineActionService actions;
    private final BankAccountRepository bankAccounts;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final com.datagami.rentaxis.core.service.bank.BankReconciliationService recs;
    private final com.datagami.rentaxis.core.service.bank.BankReconciliationPdfRenderer recPdf;
    private final com.datagami.rentaxis.core.service.bank.BankGlSummaryService glSummary;
    private final BankClearReviewService clearReview;

    public BankReconciliationController(BankAccountLedgerService ledgers, BankStatementImportService imports,
                                        BankMatchService matches, BankLineActionService actions,
                                        BankAccountRepository bankAccounts, NamedParameterJdbcTemplate jdbc,
                                        ObjectMapper json,
                                        com.datagami.rentaxis.core.service.bank.BankReconciliationService recs,
                                        com.datagami.rentaxis.core.service.bank.BankReconciliationPdfRenderer recPdf,
                                        com.datagami.rentaxis.core.service.bank.BankGlSummaryService glSummary,
                                        BankClearReviewService clearReview) {
        this.clearReview = clearReview;
        this.glSummary = glSummary;
        this.recs = recs;
        this.recPdf = recPdf;
        this.ledgers = ledgers;
        this.imports = imports;
        this.matches = matches;
        this.actions = actions;
        this.bankAccounts = bankAccounts;
        this.jdbc = jdbc;
        this.json = json;
    }

    /** The list page: every bank account with its leaves, last import and unmatched count. */
    @GetMapping("/bank-accounts")
    @Transactional(readOnly = true)
    public ResponseEntity<List<BankRecDTOs.BankAccountRow>> list() {
        UUID t = requireTenantSelected();
        List<BankRecDTOs.BankAccountRow> out = new ArrayList<>();
        for (BankAccount b : bankAccounts.findAllByOrderByBankNameAsc()) {
            if (!t.equals(b.getTenantId())) continue;
            List<BankRecDTOs.Leaf> leaves = ledgers.leaves(b.getId());
            List<Map<String, Object>> last = jdbc.queryForList("""
                    select i.imported_at, i.file_name,
                           (select max(l.txn_date) from bank_statement_lines l where l.tenant_id = :t and l.bank_account_id = :b) as last_line
                    from bank_statement_imports i where i.tenant_id = :t and i.bank_account_id = :b
                    order by i.imported_at desc limit 1""",
                    new MapSqlParameterSource("t", t).addValue("b", b.getId()));
            Integer profile = jdbc.queryForObject("select count(*) from bank_statement_profiles where tenant_id = :t and bank_account_id = :b",
                    new MapSqlParameterSource("t", t).addValue("b", b.getId()), Integer.class);
            Map<String, Object> l = last.isEmpty() ? Map.of() : last.get(0);
            Map<String, Object> lock = jdbc.queryForMap("""
                    select b.reconciled_through, b.rec_start_date,
                           (select r.id from bank_reconciliations r where r.tenant_id = :t and r.bank_account_id = b.id
                              and r.status = 'DRAFT') as draft_id,
                           (select r.id from bank_reconciliations r where r.tenant_id = :t and r.bank_account_id = b.id
                              and r.status = 'FINALIZED' order by r.period_to desc limit 1) as finalized_id
                    from bank_accounts b where b.id = :b and b.tenant_id = :t""",
                    new MapSqlParameterSource("t", t).addValue("b", b.getId()));
            out.add(new BankRecDTOs.BankAccountRow(b.getId(), b.getBankName(), b.getAccountNumber(), b.getIban(),
                    b.getCurrency(), b.getBankTrn(), b.isActive(), leaves, leaves.isEmpty(),
                    l.get("imported_at") == null ? null : ((java.sql.Timestamp) l.get("imported_at")).toInstant(),
                    (String) l.get("file_name"),
                    l.get("last_line") == null ? null : ((java.sql.Date) l.get("last_line")).toLocalDate(),
                    matches.unmatchedCount(b.getId()), profile != null && profile > 0,
                    lock.get("reconciled_through") == null ? null : ((java.sql.Date) lock.get("reconciled_through")).toLocalDate(),
                    lock.get("rec_start_date") == null ? null : ((java.sql.Date) lock.get("rec_start_date")).toLocalDate(),
                    (UUID) lock.get("draft_id"), (UUID) lock.get("finalized_id")));
        }
        return ResponseEntity.ok(out);
    }

    @GetMapping("/bank-accounts/{id}/ledgers")
    public ResponseEntity<List<BankRecDTOs.Leaf>> ledgers(@PathVariable UUID id) {
        requireTenantSelected();
        return ResponseEntity.ok(ledgers.leaves(id));
    }

    @PutMapping("/bank-accounts/{id}/ledgers")
    public ResponseEntity<List<BankRecDTOs.Leaf>> setLedgers(@PathVariable UUID id, @Valid @RequestBody BankRecDTOs.LedgerSetInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(ledgers.setLeaves(id, in.accountIds()));
    }

    @PutMapping("/bank-accounts/{id}/bank-trn")
    public ResponseEntity<Map<String, Object>> setBankTrn(@PathVariable UUID id, @Valid @RequestBody BankRecDTOs.BankTrnInput in) {
        requireTenantSelected();
        BankAccount b = ledgers.setBankTrn(id, in.bankTrn());
        Map<String, Object> body = new HashMap<>();
        body.put("id", b.getId());
        body.put("bankTrn", b.getBankTrn());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/bank-accounts/{id}/profile")
    public ResponseEntity<BankRecDTOs.Profile> profile(@PathVariable UUID id) {
        requireTenantSelected();
        return imports.profile(id).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PutMapping("/bank-accounts/{id}/profile")
    public ResponseEntity<BankRecDTOs.Profile> saveProfile(@PathVariable UUID id, @RequestBody BankRecDTOs.Profile in) {
        requireTenantSelected();
        return ResponseEntity.ok(imports.saveProfile(id, in));
    }

    /**
     * Multipart: {@code file}, optional {@code profile} (JSON, the wizard's unsaved
     * mapping) and {@code dryRun}. Returns PROFILE_REQUIRED, INVALID, PREVIEW or IMPORTED.
     */
    @PostMapping(value = "/bank-accounts/{id}/imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<BankRecDTOs.ImportResult> importFile(@PathVariable UUID id,
                                                               @RequestParam("file") MultipartFile file,
                                                               @RequestParam(value = "profile", required = false) String profile,
                                                               @RequestParam(value = "dryRun", defaultValue = "false") boolean dryRun)
            throws IOException {
        requireTenantSelected();
        if (file.getSize() > BankStatementImportService.MAX_FILE_BYTES) {
            throw BankRecRefusal.refuse("fileTooLarge", "A statement file is at most 5 MB");
        }
        BankRecDTOs.Profile override = null;
        if (profile != null && !profile.isBlank()) {
            try {
                override = json.readValue(profile, BankRecDTOs.Profile.class);
            } catch (IOException e) {
                throw BankRecRefusal.refuse("mappingUnreadable", "The column mapping could not be read");
            }
        }
        return ResponseEntity.ok(imports.importFile(id, file.getOriginalFilename(), file.getBytes(), override, dryRun));
    }

    @GetMapping("/bank-accounts/{id}/imports")
    public ResponseEntity<List<BankRecDTOs.ImportRow>> history(@PathVariable UUID id) {
        requireTenantSelected();
        return ResponseEntity.ok(imports.history(id));
    }

    @DeleteMapping("/imports/{id}")
    public ResponseEntity<Void> deleteImport(@PathVariable UUID id,
                                             @RequestParam(name = "proofImportId", required = false) UUID proofImportId) {
        requireTenantSelected();
        // #441 r6: proofImportId only from the check's own delete step; the service re-runs the check.
        imports.delete(id, proofImportId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/bank-accounts/{id}/workspace")
    public ResponseEntity<BankRecDTOs.Workspace> workspace(
            @PathVariable UUID id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "ALL") String state) {
        requireTenantSelected();
        return ResponseEntity.ok(matches.workspace(id, from, to, state));
    }

    /**
     * The statement lines as CSV, with their match state. Every cell goes through
     * {@link ReportCsv#encode}'s formula-injection escaping: descriptions and
     * references come from the bank's file. Break-it R3 data3 F2: labels in the
     * viewer's language ({@code ?lang=ar}) and a UTF-8 BOM so Excel shows the
     * bank's Arabic descriptions instead of mojibake.
     */
    @GetMapping(value = "/bank-accounts/{id}/lines.csv", produces = "text/csv")
    public ResponseEntity<byte[]> linesCsv(
            @PathVariable UUID id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false, defaultValue = "en") String lang) {
        requireTenantSelected();
        BankRecDTOs.Workspace w = matches.workspace(id, from, to, "ALL");
        boolean ar = "ar".equalsIgnoreCase(lang);
        java.util.function.Function<String, String> l = k -> com.datagami.rentaxis.core.service.bank.BankReconciliationPdfRenderer.label(k, ar);
        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of(l.apply("date"), l.apply("linesValueDate"), l.apply("linesDescription"), l.apply("linesReference"),
                l.apply("linesChequeNo"), l.apply("amount"), l.apply("linesBalance"), l.apply("linesMatch")));
        for (BankRecDTOs.StatementLine s : w.statementLines()) {
            rows.add(List.of(dmy(s.txnDate()), dmy(s.valueDate()), s.description(), Objects.toString(s.reference(), ""),
                    Objects.toString(s.chequeNo(), ""), s.amount().toPlainString(),
                    s.runningBalance() == null ? "" : s.runningBalance().toPlainString(),
                    l.apply("match" + (s.matchStatus() == null ? "UNMATCHED" : s.matchStatus()))));
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"statement-lines.csv\"")
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(ReportCsv.encode(rows, true));
    }

    private static String dmy(LocalDate d) {
        return d == null ? "" : d.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"));
    }

    @PostMapping("/bank-accounts/{id}/auto-match")
    public ResponseEntity<BankRecDTOs.AutoMatchResult> autoMatch(
            @PathVariable UUID id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        requireTenantSelected();
        return ResponseEntity.ok(matches.autoMatch(id, from, to));
    }

    /** Changeset 208: post the window's suggested clearings of one confidence (HIGH by default), all or none. */
    @PostMapping("/bank-accounts/{id}/clear-suggested")
    public ResponseEntity<BankRecDTOs.ClearSuggestedResult> clearSuggested(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "HIGH") String confidence,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        requireTenantSelected();
        return ResponseEntity.ok(actions.clearSuggested(id, confidence, from, to));
    }

    /**
     * Statement first (client meeting 14 Dec 2026): the review screen. Each unmatched
     * credit line with the DEPOSITED cheque(s) it is proposed to clear, books beside it.
     */
    @GetMapping("/bank-accounts/{id}/clear-review")
    public ResponseEntity<BankRecDTOs.ClearReview> getClearReview(
            @PathVariable UUID id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        requireTenantSelected();
        return ResponseEntity.ok(clearReview.review(id, from, to));
    }

    /** Clear the approved rows on their statement dates, all or none. */
    @PostMapping("/bank-accounts/{id}/clear-review/approve")
    public ResponseEntity<BankRecDTOs.ClearSuggestedResult> approveClearings(@PathVariable UUID id,
                                                                            @Valid @RequestBody BankRecDTOs.ApproveClearingsInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(clearReview.approve(id, in));
    }

    @PostMapping("/bank-accounts/{id}/clear-review/reject")
    public ResponseEntity<Map<String, Integer>> rejectClearings(@PathVariable UUID id,
                                                                @Valid @RequestBody BankRecDTOs.LineIdsInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(Map.of("rejected", clearReview.reject(id, in.statementLineIds())));
    }

    @PostMapping("/bank-accounts/{id}/clear-review/restore")
    public ResponseEntity<Map<String, Integer>> restoreClearings(@PathVariable UUID id,
                                                                 @Valid @RequestBody BankRecDTOs.LineIdsInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(Map.of("restored", clearReview.restore(id, in.statementLineIds())));
    }

    /** "Bank GL balance vs statement balance" as of a day (default: the last statement line's). */
    @GetMapping("/bank-accounts/{id}/gl-summary")
    public ResponseEntity<BankRecDTOs.GlSummary> glSummary(
            @PathVariable UUID id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf) {
        requireTenantSelected();
        return ResponseEntity.ok(glSummary.summary(id, asOf));
    }

    @PostMapping("/matches")
    public ResponseEntity<BankRecDTOs.Match> manual(@RequestBody BankRecDTOs.ManualMatchInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(matches.manual(in));
    }

    @PostMapping("/matches/{id}/confirm")
    public ResponseEntity<BankRecDTOs.Match> confirm(@PathVariable UUID id) {
        requireTenantSelected();
        return ResponseEntity.ok(matches.confirm(id));
    }

    @PostMapping("/matches/confirm")
    public ResponseEntity<Map<String, Integer>> confirmAll(
            @RequestParam UUID bankAccountId,
            @RequestParam(defaultValue = "HIGH") String confidence,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        requireTenantSelected();
        return ResponseEntity.ok(Map.of("confirmed", matches.confirmAll(bankAccountId, confidence, from, to)));
    }

    @DeleteMapping("/matches/{id}")
    public ResponseEntity<BankRecDTOs.Match> undo(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "false") boolean reverseCreated,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate reverseOn,
            @RequestParam(required = false) String reason) {
        requireTenantSelected();
        return ResponseEntity.ok(matches.undo(id, reverseCreated, reverseOn, reason));
    }

    @GetMapping("/lines/{id}/candidates")
    public ResponseEntity<BankRecDTOs.LineCandidates> candidates(@PathVariable UUID id) {
        requireTenantSelected();
        return ResponseEntity.ok(actions.candidates(id));
    }

    @PostMapping("/lines/actions/clear-cheques")
    public ResponseEntity<BankRecDTOs.ActionResult> clearCheques(@Valid @RequestBody BankRecDTOs.ClearChequesInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(actions.clearCheques(in));
    }

    @PostMapping("/lines/actions/receive")
    public ResponseEntity<BankRecDTOs.ActionResult> receive(@Valid @RequestBody BankRecDTOs.ReceiveInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(actions.receive(in));
    }

    @PostMapping("/lines/actions/present")
    public ResponseEntity<BankRecDTOs.ActionResult> present(@Valid @RequestBody BankRecDTOs.PresentInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(actions.present(in));
    }

    @PostMapping("/lines/actions/post")
    public ResponseEntity<BankRecDTOs.ActionResult> post(@Valid @RequestBody BankRecDTOs.PostLinesInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(actions.post(in));
    }

    // ------------------------------------------------------------------ §4 reconciliations

    @GetMapping("/bank-accounts/{id}/reconciliations")
    public ResponseEntity<List<BankRecDTOs.ReconciliationRow>> reconciliations(@PathVariable UUID id) {
        requireTenantSelected();
        return ResponseEntity.ok(recs.list(id));
    }

    @PostMapping("/bank-accounts/{id}/reconciliations")
    public ResponseEntity<BankRecDTOs.Reconciliation> createReconciliation(@PathVariable UUID id,
                                                                          @Valid @RequestBody BankRecDTOs.ReconciliationInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(recs.create(id, in));
    }

    @GetMapping("/reconciliations/{id}")
    public ResponseEntity<BankRecDTOs.Reconciliation> reconciliation(@PathVariable UUID id) {
        requireTenantSelected();
        return ResponseEntity.ok(recs.get(id));
    }

    @PutMapping("/reconciliations/{id}")
    public ResponseEntity<BankRecDTOs.Reconciliation> updateReconciliation(@PathVariable UUID id,
                                                                          @Valid @RequestBody BankRecDTOs.ReconciliationInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(recs.update(id, in));
    }

    /** Review P2-3: the paper statement's total debits and credits for unproven days of a draft. */
    @PutMapping("/reconciliations/{id}/day-totals")
    public ResponseEntity<BankRecDTOs.Reconciliation> dayTotals(@PathVariable UUID id,
                                                               @Valid @RequestBody BankRecDTOs.DayTotalsInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(recs.setDayTotals(id, in));
    }

    @DeleteMapping("/reconciliations/{id}")
    public ResponseEntity<Void> discardReconciliation(@PathVariable UUID id) {
        requireTenantSelected();
        recs.discard(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/reconciliations/{id}/finalize")
    public ResponseEntity<BankRecDTOs.Reconciliation> finalizeReconciliation(@PathVariable UUID id) {
        requireTenantSelected();
        return ResponseEntity.ok(recs.finalizeRec(id));
    }

    /** Spec §4: TENANT_ADMIN (and SUPER_ADMIN acting in the organisation) only, with a reason. */
    @PostMapping("/reconciliations/{id}/reopen")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN')")
    public ResponseEntity<BankRecDTOs.Reconciliation> reopenReconciliation(@PathVariable UUID id,
                                                                          @Valid @RequestBody BankRecDTOs.ReopenInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(recs.reopen(id, in.reason()));
    }

    @GetMapping(value = "/reconciliations/{id}.pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    public ResponseEntity<byte[]> reconciliationPdf(@PathVariable UUID id, @RequestParam(defaultValue = "en") String lang) {
        requireTenantSelected();
        BankRecDTOs.Reconciliation r = recs.get(id);
        String l = "ar".equals(lang) ? "ar" : "en";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"bank-reconciliation-" + r.periodTo() + "-" + l + ".pdf\"")
                .contentType(MediaType.APPLICATION_PDF)
                .body(recPdf.render(r, l));
    }

    /** The statement as CSV. Every cell goes through {@link ReportCsv#encode}'s formula-injection escaping. */
    @GetMapping(value = "/reconciliations/{id}.csv", produces = "text/csv")
    public ResponseEntity<byte[]> reconciliationCsv(@PathVariable UUID id,
                                                    @RequestParam(required = false, defaultValue = "en") String lang) {
        requireTenantSelected();
        BankRecDTOs.Reconciliation r = recs.get(id);
        // F14-48: in the viewer's language (?lang=ar), amounts always with two decimals.
        boolean ar = "ar".equalsIgnoreCase(lang);
        java.util.function.Function<String, String> l = k -> com.datagami.rentaxis.core.service.bank.BankReconciliationPdfRenderer.label(k, ar);
        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of(l.apply("title"), r.bankLabel(), dmy(r.periodFrom()) + " - " + dmy(r.periodTo()),
                l.apply(r.status())));
        rows.add(List.of(l.apply("csvFigure"), l.apply("amount")));
        rows.add(List.of(l.apply("csvStatementBalance"), plain(r.statementClosing())));
        rows.add(List.of(l.apply("ditList"), plain(r.depositsInTransit())));
        rows.add(List.of(l.apply("unpresentedList"), plain(r.unpresentedPayments())));
        rows.add(List.of(l.apply("csvBookedAfter"), plain(r.bookedAfterPeriod())));
        rows.add(List.of(l.apply("adjustedBank"), plain(r.adjustedBank())));
        rows.add(List.of(l.apply("csvBooks"), plain(r.bookBalance())));
        rows.add(List.of(l.apply("csvUnrecorded"), plain(r.unrecordedCredits().subtract(r.unrecordedDebits()))));
        rows.add(List.of(l.apply("adjustedBook"), plain(r.adjustedBook())));
        rows.add(List.of(l.apply("difference"), plain(r.difference())));
        rows.add(List.of());
        rows.add(List.of(l.apply("csvSection"), l.apply("date"), l.apply("document"), l.apply("narration"),
                l.apply("cheque"), l.apply("amount"), l.apply("csvWithoutEvidence")));
        String yes = l.apply("yes");
        csvItems(rows, l.apply("csvDit"), r.depositsInTransitItems(), yes);
        csvItems(rows, l.apply("csvUnpresented"), r.unpresentedItems(), yes);
        csvItems(rows, l.apply("csvBookedAfter"), r.bookedAfterItems(), yes);
        csvItems(rows, l.apply("csvUnrecordedItem"), r.unrecordedItems(), yes);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"bank-reconciliation-" + r.periodTo() + ".csv\"")
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                // Break-it R3 data3 F2: BOM so Excel reads the Arabic labels and narrations as UTF-8.
                .body(ReportCsv.encode(rows, true));
    }

    private static void csvItems(List<List<String>> rows, String section, List<BankRecDTOs.RecItem> items, String yes) {
        for (BankRecDTOs.RecItem i : items) {
            rows.add(List.of(section, dmy(i.date()), Objects.toString(i.document(), ""), Objects.toString(i.narration(), ""),
                    Objects.toString(i.chequeNo(), ""), plain(i.amount()), i.withoutEvidence() ? yes : ""));
        }
    }

    private static String plain(java.math.BigDecimal v) {
        return v == null ? "" : v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    @GetMapping("/bank-accounts/{id}/opening-items")
    public ResponseEntity<List<BankRecDTOs.OpeningItem>> openingItems(@PathVariable UUID id) {
        requireTenantSelected();
        return ResponseEntity.ok(recs.openingItems(id));
    }

    @PostMapping("/bank-accounts/{id}/opening-items")
    public ResponseEntity<BankRecDTOs.OpeningItem> addOpeningItem(@PathVariable UUID id,
                                                                 @Valid @RequestBody BankRecDTOs.OpeningItemInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(recs.addOpeningItem(id, in));
    }

    @PutMapping("/bank-accounts/{id}/opening-items/{itemId}")
    public ResponseEntity<BankRecDTOs.OpeningItem> updateOpeningItem(@PathVariable UUID id, @PathVariable UUID itemId,
                                                                    @Valid @RequestBody BankRecDTOs.OpeningItemInput in) {
        requireTenantSelected();
        return ResponseEntity.ok(recs.updateOpeningItem(id, itemId, in));
    }

    @DeleteMapping("/bank-accounts/{id}/opening-items/{itemId}")
    public ResponseEntity<Void> deleteOpeningItem(@PathVariable UUID id, @PathVariable UUID itemId) {
        requireTenantSelected();
        recs.deleteOpeningItem(id, itemId);
        return ResponseEntity.noContent().build();
    }

    private static UUID requireTenantSelected() {
        UUID t = TenantContextHolder.getTenantId();
        if (t == null) throw BankRecRefusal.refuse("selectOrganisation", "Select an organisation first");
        return t;
    }
}
