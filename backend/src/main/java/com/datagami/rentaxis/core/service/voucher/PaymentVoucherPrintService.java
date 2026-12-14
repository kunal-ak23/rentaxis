package com.datagami.rentaxis.core.service.voucher;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.RentReceiptService;
import com.datagami.rentaxis.core.service.payables.PayablesService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.core.util.AmountInWordsUtil;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.ApOpeningItem;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Vendor;
import com.datagami.rentaxis.domain.entity.Voucher;
import com.datagami.rentaxis.domain.entity.VoucherAllocation;
import com.datagami.rentaxis.domain.entity.VoucherLine;
import com.datagami.rentaxis.domain.entity.enums.VoucherStatus;
import com.datagami.rentaxis.domain.entity.enums.VoucherType;
import com.datagami.rentaxis.domain.repository.ApOpeningItemRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.VoucherRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The printed Bank/Cash Payment Voucher (client request, Dec 2026): the voucher, and the supplier invoices it
 * settles with what each still owes, reconciled to the amount paid. A rendering, not a stored file: no number is
 * taken, nothing is written, and a draft prints marked DRAFT.
 *
 * <p>The allocations and their reconciliation print only for a POSTED voucher with a supplier: a draft has none yet,
 * and a VOID or REVERSED voucher's were released with it (the print says so instead of listing them). Each invoice's
 * "balance after this payment" is read as of the allocation (the voucher's date, or the later day it was allocated),
 * by the rule the AP aging uses ({@code allocated_on <= as-of and (released_on is null or released_on > as-of)}),
 * so a later payment or credit note on the same invoice does not change a reprint.</p>
 *
 * <p>Read inside one read-only transaction, so the tenant filter is on for every repository read: a voucher, an
 * invoice or an opening item of another organisation is a 404. Only live allocations ({@code releasedOn == null})
 * made by this payment are listed.</p>
 */
@Service
@Transactional(readOnly = true)
public class PaymentVoucherPrintService {

    private static final Logger log = LoggerFactory.getLogger(PaymentVoucherPrintService.class);

    /** The PDF and the name to save it as. */
    public record Pdf(byte[] bytes, String fileName) { }

    private final VoucherRepository vouchers;
    private final VoucherAllocationService allocations;
    private final ApOpeningItemRepository openingItems;
    private final PayablesService payables;
    private final LandlordOrgRepository orgs;
    private final RentReceiptService receipts;
    private final VoucherPdfRenderer renderer;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public PaymentVoucherPrintService(VoucherRepository vouchers, VoucherAllocationService allocations,
                                      ApOpeningItemRepository openingItems, PayablesService payables,
                                      LandlordOrgRepository orgs, RentReceiptService receipts,
                                      VoucherPdfRenderer renderer, NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.vouchers = vouchers;
        this.allocations = allocations;
        this.openingItems = openingItems;
        this.payables = payables;
        this.orgs = orgs;
        this.receipts = receipts;
        this.renderer = renderer;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** The BPV {@code voucherId} as a PDF in {@code lang} ({@code ar} or English). Any other voucher type is a 400. */
    public Pdf pdf(UUID voucherId, String lang, String printedBy) {
        String l = "ar".equals(lang) ? "ar" : "en";
        VoucherPdfRenderer.Print p = print(voucherId, printedBy);
        String name = p.voucherNumber() != null ? p.voucherNumber().replaceAll("[^A-Za-z0-9-]", "-") : "draft";
        return new Pdf(renderer.render(p, l), "payment-voucher-" + name + "-" + l + ".pdf");
    }

    /** What the PDF prints — package-visible so a test can check the figures without reading a PDF. */
    VoucherPdfRenderer.Print print(UUID voucherId, String printedBy) {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) throw new BusinessRuleViolationException("Select an organisation first");
        Voucher v = vouchers.findById(voucherId).orElseThrow(() -> new NotFoundException("Voucher not found"));
        if (v.getDocType() != VoucherType.BPV) {
            throw new BusinessRuleViolationException("Only a payment voucher can be printed here",
                    "voucher.printPaymentOnly", Map.of("docType", v.getDocType().name()));
        }

        List<VoucherPdfRenderer.Line> lines = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        List<VoucherLine> sorted = new ArrayList<>(v.getLines());
        sorted.sort(Comparator.comparingInt(VoucherLine::getLineNo));
        for (VoucherLine line : sorted) {
            BigDecimal amount = nz(line.getAmount()), vat = nz(line.getVatAmount());
            BigDecimal gross = amount.add(vat);
            total = total.add(gross);
            lines.add(new VoucherPdfRenderer.Line(accountLabel(line.getAccount()), accountLabelAr(line.getAccount()),
                    line.getDescription(), amount, vat, gross));
        }

        Vendor vendor = v.getVendor();
        Account bank = v.getPaymentAccount();
        String accountAr = accountLabelAr(bank);
        // Allocations exist only on a posted payment to a supplier; a void or reversed one's were released with it.
        boolean allocates = vendor != null && v.getStatus() == VoucherStatus.POSTED;
        return new VoucherPdfRenderer.Print(v.getDocType().name(), v.getVoucherNumber(), v.getDocDate(),
                v.getStatus().name(), letterhead(tenantId),
                vendor == null ? null : vendor.getNameEn(), vendor == null ? null : vendor.getNameAr(),
                vendor == null ? null : vendor.getTrn(), accountLabel(bank), accountAr,
                v.getPaymentMethod() == null ? null : v.getPaymentMethod().name(), v.getChequeNumber(),
                v.getChequeDate(), v.getPaymentReference(), v.getNarration(), lines, total,
                AmountInWordsUtil.toEnglishWordsWithFils(total.abs(), "AED"),
                AmountInWordsUtil.toArabicWordsWithFils(total.abs()), allocates ? allocationsOf(v, tenantId) : null,
                clock.instant(), printedBy);
    }

    /** This payment's live allocations, each invoice with its gross and what was left open on it after this payment. */
    private VoucherPdfRenderer.Allocations allocationsOf(Voucher payment, UUID tenantId) {
        BigDecimal payable = allocations.payableAmount(payment.getId());
        List<VoucherPdfRenderer.Allocation> rows = new ArrayList<>();
        BigDecimal allocated = BigDecimal.ZERO;
        List<VoucherAllocation> live = allocations.ofVoucher(payment.getId()).stream()
                .filter(a -> payment.getId().equals(a.getPaymentVoucherId()) && a.getReleasedOn() == null)
                .sorted(Comparator.comparing(VoucherAllocation::getAllocatedOn)
                        .thenComparing(VoucherAllocation::getCreatedAt))
                .toList();
        for (VoucherAllocation a : live) {
            allocated = allocated.add(a.getAmount());
            if (a.getInvoiceVoucherId() != null) {
                Voucher inv = vouchers.findById(a.getInvoiceVoucherId())
                        .orElseThrow(() -> new NotFoundException("Invoice not found"));
                BigDecimal gross = allocations.grossOf(inv.getId(), null);
                BigDecimal open = gross.subtract(settledThrough(tenantId, payment, a));
                rows.add(new VoucherPdfRenderer.Allocation(inv.getVoucherNumber(), inv.getInvoiceNumber(),
                        inv.getSupplierInvoiceDate() != null ? inv.getSupplierInvoiceDate() : inv.getDocDate(),
                        gross, a.getAmount(), open));
            } else {
                ApOpeningItem o = openingItems.findById(a.getOpeningItemId())
                        .orElseThrow(() -> new NotFoundException("Opening item not found"));
                BigDecimal open = o.getAmount().subtract(settledThrough(tenantId, payment, a));
                String number = payables.openingItemNumber(o.getId());
                rows.add(new VoucherPdfRenderer.Allocation(number, number, o.getInvoiceDate(), o.getAmount(),
                        a.getAmount(), open));
            }
        }
        return new VoucherPdfRenderer.Allocations(rows, allocated, payable, payable.subtract(allocated));
    }

    /**
     * What was allocated to {@code a}'s invoice (or opening item) once this payment's allocation was made: every
     * allocation live on that day by the AP aging's rule, made by any payment or credit note, plus this one. The day
     * is the voucher's date, or the later day the allocation was made (an advance applied afterwards); on that same
     * day, only the allocations entered before this one count, so two payments on one day each print their own step.
     */
    private BigDecimal settledThrough(UUID tenantId, Voucher payment, VoucherAllocation a) {
        LocalDate asOf = payment.getDocDate() != null && payment.getDocDate().isAfter(a.getAllocatedOn())
                ? payment.getDocDate() : a.getAllocatedOn();
        BigDecimal others = jdbc.queryForObject("""
                select coalesce(sum(x.amount), 0) from voucher_allocations x
                where x.tenant_id = :t and x.id <> :self
                  and (x.invoice_voucher_id = cast(:inv as uuid) or x.opening_item_id = cast(:item as uuid))
                  and (x.released_on is null or x.released_on > :asOf)
                  and (x.allocated_on < :asOf or (x.allocated_on = :asOf and x.created_at <= :createdAt))
                """, new MapSqlParameterSource("t", tenantId).addValue("self", a.getId())
                        .addValue("inv", a.getInvoiceVoucherId()).addValue("item", a.getOpeningItemId())
                        .addValue("asOf", asOf).addValue("createdAt", Timestamp.from(a.getCreatedAt())),
                BigDecimal.class);
        return nz(others).add(a.getAmount());
    }

    private VoucherPdfRenderer.Letterhead letterhead(UUID tenantId) {
        LandlordOrg org = orgs.findById(tenantId).orElse(null);
        if (org == null) return null;
        String logo = "";
        try {
            logo = receipts.logoImg(org, tenantId);
        } catch (RuntimeException e) {
            // A missing or unreadable logo is not a reason to refuse the voucher.
            log.warn("Payment voucher print: logo left off ({})", e.getMessage());
        }
        return new VoucherPdfRenderer.Letterhead(org.getName(), org.getAddress(), org.getTrn(), org.getPhone(), logo);
    }

    private static String accountLabel(Account a) {
        if (a == null) return null;
        return Objects.toString(a.getCode(), "") + " — " + Objects.toString(a.getName(), "");
    }

    /** "code — Arabic name", or null when the account has no Arabic name. */
    private static String accountLabelAr(Account a) {
        if (a == null || a.getNameAr() == null || a.getNameAr().isBlank()) return null;
        return Objects.toString(a.getCode(), "") + " — " + a.getNameAr();
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v.setScale(2, RoundingMode.HALF_UP);
    }
}
