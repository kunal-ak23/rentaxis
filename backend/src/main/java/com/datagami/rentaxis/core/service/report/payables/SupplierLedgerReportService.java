package com.datagami.rentaxis.core.service.report.payables;

import com.datagami.rentaxis.api.dto.ledger.AccountLedgerDTO;
import com.datagami.rentaxis.api.dto.ledger.LedgerRowDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.api.exception.ReportTooLargeException;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.payables.PayablesService;
import com.datagami.rentaxis.core.service.report.grid.Band;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.grid.ReportColumn;
import com.datagami.rentaxis.core.service.report.grid.ReportFilter;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportMeta;
import com.datagami.rentaxis.core.service.report.receivables.ReportSheet;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries;
import com.datagami.rentaxis.core.util.Search;
import com.datagami.rentaxis.domain.entity.Vendor;
import com.datagami.rentaxis.domain.repository.VendorRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Accounting › Accounts Payable › Supplier Ledger (client request, Dec 2026): one supplier's payable account over a
 * period — the balance brought forward, every entry with its document type, voucher number and the supplier's
 * invoice number or payment reference, the running balance, and the closing balance — on the shared report grid, so
 * the screen, Excel, PDF and CSV print the same figures.
 *
 * <p>No ledger of its own: the rows and the opening are {@link LedgerQueryService#vendorLedger}'s (the vendor's
 * payable leaf, the same rows the supplier statement prints), and the closing is checked against
 * {@link PayablesService#ledgerBalance}, the balance the AP aging and the statement carry. Only the voucher fields a
 * journal line does not hold (the supplier's invoice number, the payment reference) are looked up here, by the
 * entry's voucher. Balances are debit-positive like the ledger's: what is owed to the supplier reads negative.</p>
 *
 * <p>Read-only, inside its own transaction, so the tenant filter is on for every repository read; every SQL names
 * the tenant. A supplier of another organisation is a 404.</p>
 */
@Service
@Transactional(readOnly = true, timeout = 60, isolation = Isolation.REPEATABLE_READ)
public class SupplierLedgerReportService {

    public static final String KEY = "supplier-ledger";

    private static final ZoneId DUBAI = ZoneId.of("Asia/Dubai");
    private static final String DAY = "dd/MM/yyyy";

    static final List<ReportColumn> COLUMNS = List.of(
            ReportColumn.date("docDate", "col.docDate", 12, DAY),
            // 16 Dec meeting: the supplier's own invoice date beside the GL date (purchase invoices only).
            ReportColumn.date("supplierDate", "col.supplierInvoiceDate", 12, DAY),
            ReportColumn.text("docType", "col.docType", 20),
            ReportColumn.idText("voucherNo", "col.voucherNo", 16, "journal"),
            ReportColumn.idText("reference", "col.supplierRef", 20),
            ReportColumn.text("description", "col.description", 40),
            ReportColumn.money("debit", "col.debit", 14),
            ReportColumn.money("credit", "col.credit", 14),
            ReportColumn.balance("balance", "col.balance", 16, "debit", "credit"));

    /** The columns a viewer may hide (left out of the file too). */
    static final Set<String> HIDEABLE = Set.of("supplierDate", "reference", "description");

    private final VendorRepository vendors;
    private final LedgerQueryService ledger;
    private final PayablesService payables;
    private final TenantLedgerQueries names;
    private final ReportLabels labels;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private final ReportCaps caps;

    public SupplierLedgerReportService(VendorRepository vendors, LedgerQueryService ledger, PayablesService payables,
                                       TenantLedgerQueries names, ReportLabels labels, NamedParameterJdbcTemplate jdbc,
                                       Clock clock, ReportCaps caps) {
        this.vendors = vendors;
        this.ledger = ledger;
        this.payables = payables;
        this.names = names;
        this.labels = labels;
        this.jdbc = jdbc;
        this.clock = clock;
        this.caps = caps;
    }

    /** The Supplier Ledger of {@code vendorId} from {@code from} to {@code to}, in {@code lang}, for the screen. */
    public ReportSheet ledger(UUID vendorId, LocalDate from, LocalDate to, String lang, String generatedBy) {
        return ledger(vendorId, from, to, lang, generatedBy, null);
    }

    /**
     * The Supplier Ledger for {@code format} ({@code null}: the paged screen). The ledger is read up to that format's
     * row cap — the screen pages, so it reads up to the largest file cap — and one longer is a 422 for that format.
     */
    public ReportSheet ledger(UUID vendorId, LocalDate from, LocalDate to, String lang, String generatedBy,
                              ExportFormat format) {
        UUID t = Search.requireTenant();
        if (vendorId == null) {
            throw new BusinessRuleViolationException("Pick a supplier");
        }
        if (to.isBefore(from)) {
            throw new BusinessRuleViolationException("'to' must not be before 'from'");
        }
        Vendor v = vendors.findById(vendorId).orElseThrow(() -> new NotFoundException("Vendor not found"));
        String lg = ReportLabels.lang(lang);
        boolean ar = "ar".equals(lg);
        ReportLabels.Bound l = labels.bind(lg);
        String name = ar && v.getNameAr() != null && !v.getNameAr().isBlank() ? v.getNameAr() : v.getNameEn();

        BigDecimal opening = BigDecimal.ZERO;
        List<ReportSheet.Row> rows = new ArrayList<>();
        if (v.getPayableAccount() != null) {
            int cap = format != null ? caps.maxRows(format)
                    : Math.max(caps.maxRows(ExportFormat.XLSX), caps.maxRows(ExportFormat.CSV));
            AccountLedgerDTO g = ledger.vendorLedger(vendorId, from, to, cap);
            if (g.truncated()) {
                throw new ReportTooLargeException(format != null ? format : ExportFormat.XLSX, cap + 1L, cap);
            }
            BigDecimal closing = payables.ledgerBalance(vendorId, to);
            if (closing.compareTo(g.closingBalance()) != 0) {
                // The two reads disagree only if the ledger's rule changed under one of them: refuse a report that
                // would not tie to the AP aging rather than print it.
                throw new IllegalStateException("Supplier ledger " + vendorId + " closes at " + g.closingBalance()
                        + " but the payable balance is " + closing);
            }
            opening = g.openingBalance();
            Map<UUID, Ref> refs = refs(t, g.rows());
            for (LedgerRowDTO r : g.rows()) {
                Ref ref = refs.get(r.entryId());
                Map<String, Object> cells = new LinkedHashMap<>();
                cells.put("docDate", r.entryDate());
                cells.put("supplierDate", ref == null ? null : ref.supplierDate());
                cells.put("docType", docType(r.docType(), l));
                cells.put("voucherNo", r.entryNumber());
                cells.put("reference", ref == null ? null : ref.reference());
                cells.put("description", r.narration() != null && !r.narration().isBlank() ? r.narration() : r.particular());
                cells.put("debit", nonZero(r.debit()));
                cells.put("credit", nonZero(r.credit()));
                Map<String, UUID> ids = new LinkedHashMap<>();
                ids.put("entryId", r.entryId());
                rows.add(new ReportSheet.Row(cells, ids));
            }
        }
        List<ReportFilter> filters = new ArrayList<>();
        filters.add(new ReportFilter("filter.supplier", name));
        if (v.getTrn() != null && !v.getTrn().isBlank()) {
            filters.add(new ReportFilter("filter.trn", v.getTrn()));
        }
        ReportMeta meta = new ReportMeta(KEY, "supplierLedger.title", names.orgName(t).orElse(null), filters, from, to,
                null, ZonedDateTime.now(clock).withZoneSameInstant(DUBAI), generatedBy, lg);
        ReportSheet.Group group = new ReportSheet.Group(l.get("supplierLedger.supplierBand", name), rows, opening);
        return new ReportSheet(KEY, meta, COLUMNS, HIDEABLE, Band.PARTY, false, List.of(group), "supplierLedger.closing");
    }

    // ------------------------------------------------------------------

    /**
     * What a ledger row's voucher adds: the supplier's invoice number, or the payment's reference or cheque number;
     * and a purchase invoice's supplier date (the posting date when none was given, as the open items read it).
     */
    record Ref(String reference, LocalDate supplierDate) { }

    /**
     * The voucher behind each entry (its own journal, or the journal a reversal reverses), for the reference column.
     * Entries no voucher posted (a journal voucher, an opening balance) have none.
     */
    private Map<UUID, Ref> refs(UUID tenantId, List<LedgerRowDTO> rows) {
        Map<UUID, Ref> out = new HashMap<>();
        List<UUID> ids = rows.stream().map(LedgerRowDTO::entryId).distinct().toList();
        if (ids.isEmpty()) {
            return out;
        }
        jdbc.query("""
                select e.id as entry_id,
                       case when v.doc_type in ('PISR', 'PCN') then v.invoice_number
                            else coalesce(nullif(v.cheque_number, ''), v.payment_reference) end as reference,
                       case when v.doc_type = 'PISR' then coalesce(v.supplier_invoice_date, v.doc_date) end as supplier_date
                from journal_entries e
                join vouchers v on v.tenant_id = e.tenant_id and v.journal_id = coalesce(e.reversal_of_id, e.id)
                where e.tenant_id = :t and e.id in (:ids)
                """, new MapSqlParameterSource("t", tenantId).addValue("ids", ids),
                rs -> {
                    java.sql.Date d = rs.getDate("supplier_date");
                    out.put(rs.getObject("entry_id", UUID.class),
                            new Ref(rs.getString("reference"), d == null ? null : d.toLocalDate()));
                });
        return out;
    }

    /**
     * The entry's document type as the accountant reads it ("Purchase invoice"). Every {@code JournalDocType} has a
     * label in both bundles (a test holds them to it); an unknown code still prints as itself rather than failing.
     */
    private static String docType(String code, ReportLabels.Bound l) {
        if (code == null) {
            return null;
        }
        try {
            return l.get("supplierLedger.docType." + code);
        } catch (org.springframework.context.NoSuchMessageException e) {
            return code;
        }
    }

    private static BigDecimal nonZero(BigDecimal v) {
        return v == null || v.signum() == 0 ? null : v;
    }
}
