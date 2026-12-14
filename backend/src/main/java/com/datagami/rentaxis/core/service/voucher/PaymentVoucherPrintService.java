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
import com.datagami.rentaxis.domain.entity.enums.VoucherType;
import com.datagami.rentaxis.domain.repository.ApOpeningItemRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.VoucherRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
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

    public PaymentVoucherPrintService(VoucherRepository vouchers, VoucherAllocationService allocations,
                                      ApOpeningItemRepository openingItems, PayablesService payables,
                                      LandlordOrgRepository orgs, RentReceiptService receipts,
                                      VoucherPdfRenderer renderer) {
        this.vouchers = vouchers;
        this.allocations = allocations;
        this.openingItems = openingItems;
        this.payables = payables;
        this.orgs = orgs;
        this.receipts = receipts;
        this.renderer = renderer;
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
            lines.add(new VoucherPdfRenderer.Line(accountLabel(line.getAccount()), line.getDescription(), amount, vat, gross));
        }

        Vendor vendor = v.getVendor();
        Account bank = v.getPaymentAccount();
        String accountAr = bank == null || bank.getNameAr() == null || bank.getNameAr().isBlank() ? null
                : bank.getCode() + " — " + bank.getNameAr();
        return new VoucherPdfRenderer.Print(v.getDocType().name(), v.getVoucherNumber(), v.getDocDate(),
                v.getStatus().name(), letterhead(tenantId),
                vendor == null ? null : vendor.getNameEn(), vendor == null ? null : vendor.getNameAr(),
                vendor == null ? null : vendor.getTrn(), accountLabel(bank), accountAr,
                v.getPaymentMethod() == null ? null : v.getPaymentMethod().name(), v.getChequeNumber(),
                v.getChequeDate(), v.getPaymentReference(), v.getNarration(), lines, total,
                AmountInWordsUtil.toEnglishWordsWithFils(total.abs(), "AED"), allocationsOf(v), Instant.now(), printedBy);
    }

    /** This payment's live allocations, each invoice with its gross and what is still open on it. */
    private VoucherPdfRenderer.Allocations allocationsOf(Voucher payment) {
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
                BigDecimal open = gross.subtract(allocations.liveOnInvoice(inv.getId(), null));
                rows.add(new VoucherPdfRenderer.Allocation(inv.getVoucherNumber(), inv.getInvoiceNumber(),
                        inv.getSupplierInvoiceDate() != null ? inv.getSupplierInvoiceDate() : inv.getDocDate(),
                        gross, a.getAmount(), open));
            } else {
                ApOpeningItem o = openingItems.findById(a.getOpeningItemId())
                        .orElseThrow(() -> new NotFoundException("Opening item not found"));
                BigDecimal open = o.getAmount().subtract(allocations.liveOnInvoice(null, o.getId()));
                String number = payables.openingItemNumber(o.getId());
                rows.add(new VoucherPdfRenderer.Allocation(number, number, o.getInvoiceDate(), o.getAmount(),
                        a.getAmount(), open));
            }
        }
        return new VoucherPdfRenderer.Allocations(rows, allocated, payable, payable.subtract(allocated));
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

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v.setScale(2, RoundingMode.HALF_UP);
    }
}
