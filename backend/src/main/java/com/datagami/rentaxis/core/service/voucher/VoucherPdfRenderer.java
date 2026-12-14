package com.datagami.rentaxis.core.service.voucher;

import com.datagami.rentaxis.core.util.PdfResourcePolicy;
import com.datagami.rentaxis.core.util.PdfRow;
import com.datagami.rentaxis.core.util.PdfText;
import com.datagami.rentaxis.core.util.PdfBidi;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A printed voucher, English or Arabic: the organisation's letterhead, the voucher's header (number, date, payee,
 * the bank or cash account, how it was paid), its lines and total with the amount in words, an optional table of the
 * invoices it settles reconciled to the amount paid, and signature blocks.
 *
 * <p>Built for the Bank/Cash Payment Voucher, but nothing here is BPV-only: the caller fills a {@link Print} and
 * leaves {@code allocations} null for a document that settles nothing. A voucher that is not posted carries a
 * watermark and a banner (DRAFT, VOID or REVERSED), so it is never mistaken for a paid one.</p>
 *
 * <p>The same stack and resource policy as the supplier statement and the tax invoice: openhtmltopdf, the Noto
 * fonts as classpath streams, {@link PdfResourcePolicy} (nothing but inline {@code data:} URIs loads; ICU bidi, so
 * Arabic is shaped and runs right to left). Every user-typed value is escaped. Amounts use Latin digits in LTR
 * spans; an Arabic table's cells are written last column first ({@link PdfRow}).</p>
 */
@Component
public class VoucherPdfRenderer {

    /** The letterhead: the organisation as the other printed documents show it. {@code logoHtml} is an inline img or "". */
    public record Letterhead(String name, String address, String trn, String phone, String logoHtml) { }

    /** One voucher line. {@code accountAr} is the account with its Arabic name, or null when it has none. */
    public record Line(String account, String accountAr, String description, BigDecimal amount, BigDecimal vat,
                       BigDecimal gross) { }

    /**
     * One invoice the voucher settles. {@code documentNumber} is the invoice voucher's number (or the opening item's
     * number), {@code supplierInvoice} the supplier's own invoice number; {@code balanceAfter} is what was left open
     * on the invoice once this payment was allocated (a later payment or credit note does not change it).
     */
    public record Allocation(String documentNumber, String supplierInvoice, LocalDate invoiceDate, BigDecimal gross,
                             BigDecimal allocated, BigDecimal balanceAfter) { }

    /**
     * The allocations table and how it reconciles to the voucher: {@code payable} is what the voucher paid on the
     * supplier's account; {@code payable − Σ allocated} is left on account as an advance.
     */
    public record Allocations(List<Allocation> rows, BigDecimal allocated, BigDecimal payable, BigDecimal onAccount) { }

    /**
     * Everything one printed voucher shows. {@code status} is the voucher's (DRAFT, POSTED, REVERSED or VOID).
     * {@code allocations} is null when there is nothing to reconcile: a draft, a void or reversed voucher (its
     * allocations were released), or a voucher with no supplier. With a supplier, a note then says why.
     */
    public record Print(String docType, String voucherNumber, LocalDate docDate, String status, Letterhead org,
                        String payee, String payeeAr, String payeeTrn, String account, String accountAr,
                        String paymentMethod, String chequeNumber, LocalDate chequeDate, String reference,
                        String narration, List<Line> lines, BigDecimal total, String amountInWords,
                        String amountInWordsAr, Allocations allocations, Instant generatedAt, String generatedBy) { }

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.ENGLISH)
            .withZone(ZoneId.of("Asia/Dubai"));

    private static final Map<String, String[]> L = new HashMap<>();

    private static void put(String key, String en, String ar) {
        L.put(key, new String[]{en, ar});
    }

    static {
        put("title.BPV", "Payment Voucher", "سند صرف");
        put("title.PISR", "Purchase Invoice", "فاتورة شراء");
        put("title.PCN", "Supplier Credit Note", "إشعار دائن من المورد");
        put("number", "Voucher No", "رقم السند");
        put("numberPending", "Not numbered until posted", "يُرقّم عند الترحيل");
        put("date", "Date", "التاريخ");
        put("status", "Status", "الحالة");
        put("status.DRAFT", "DRAFT", "مسودة");
        put("status.POSTED", "Posted", "مُرحّل");
        put("status.REVERSED", "REVERSED", "معكوس");
        put("status.VOID", "VOID", "ملغى");
        put("draftBanner", "DRAFT — not posted. This is not a record of payment.",
                "مسودة — غير مُرحّلة. هذا ليس إثباتاً للدفع.");
        put("voidBanner", "VOID — this voucher was cancelled and its entry reversed.",
                "ملغى — أُلغي هذا السند وعُكس قيده.");
        put("reversedBanner", "REVERSED — this voucher was amended; its entry was reversed.",
                "معكوس — عُدّل هذا السند وعُكس قيده.");
        put("payee", "Paid to", "المستفيد");
        put("trn", "TRN", "الرقم الضريبي");
        put("account", "Paid from", "الحساب المدفوع منه");
        put("method", "Payment method", "طريقة الدفع");
        put("method.TRANSFER", "Bank transfer", "تحويل بنكي");
        put("method.CHEQUE", "Cheque", "شيك");
        put("method.CASH", "Cash", "نقداً");
        put("chequeNo", "Cheque No", "رقم الشيك");
        put("chequeDate", "Cheque date", "تاريخ الشيك");
        put("reference", "Reference", "المرجع");
        put("narration", "Narration", "البيان");
        put("lines", "Details", "التفاصيل");
        put("lineAccount", "Account", "الحساب");
        put("lineDescription", "Description", "الوصف");
        put("lineAmount", "Amount", "المبلغ");
        put("lineVat", "VAT", "الضريبة");
        put("lineGross", "Total", "الإجمالي");
        put("total", "Total", "الإجمالي");
        put("inWords", "Amount in words", "المبلغ كتابةً");
        put("allocations", "Allocated invoices", "الفواتير المخصصة");
        put("allocDoc", "Invoice voucher", "سند الفاتورة");
        put("allocSupplierInv", "Supplier invoice", "فاتورة المورد");
        put("allocDate", "Invoice date", "تاريخ الفاتورة");
        put("allocGross", "Invoice amount", "مبلغ الفاتورة");
        put("allocAmount", "Allocated by this voucher", "المخصص بهذا السند");
        put("allocBalance", "Balance after this payment", "الرصيد بعد هذه الدفعة");
        put("allocTotal", "Total allocated", "إجمالي المخصص");
        put("onAccount", "On account / advance (not allocated)", "على الحساب / دفعة مقدمة (غير مخصصة)");
        put("payable", "Paid on the supplier's account", "المدفوع على حساب المورد");
        put("direct", "Paid directly to other accounts", "مدفوع مباشرة لحسابات أخرى");
        put("voucherTotal", "Voucher total", "إجمالي السند");
        put("noAllocations", "No invoices allocated: the whole payment is on account.",
                "لا توجد فواتير مخصصة: كامل الدفعة على الحساب.");
        put("draftAllocations", "Invoices are allocated when the voucher is posted.",
                "تُخصص الفواتير عند ترحيل السند.");
        put("releasedAllocations.VOID", "Not shown: this voucher's invoice allocations were released when it was voided.",
                "غير معروضة: أُلغي تخصيص الفواتير لهذا السند عند إلغائه.");
        put("releasedAllocations.REVERSED",
                "Not shown: this voucher's invoice allocations were released when it was reversed.",
                "غير معروضة: أُلغي تخصيص الفواتير لهذا السند عند عكسه.");
        put("preparedBy", "Prepared by", "أعدّه");
        put("checkedBy", "Checked by", "راجعه");
        put("approvedBy", "Approved by", "اعتمده");
        put("receivedBy", "Received by", "استلمه");
        put("generated", "Printed", "تاريخ الطباعة");
        put("by", "by", "بواسطة");
    }

    static String label(String key, boolean ar) {
        String[] l = L.get(key);
        return l == null ? key : ar ? l[1] : l[0];
    }

    public byte[] render(Print p, String lang) {
        return renderPdf(html(p, lang));
    }

    /** The markup — package-visible so a test can read what went into the PDF. */
    String html(Print p, String lang) {
        boolean ar = "ar".equals(lang);
        String start = ar ? "right" : "left", end = ar ? "left" : "right";
        boolean posted = "POSTED".equals(p.status());
        StringBuilder b = new StringBuilder();
        b.append("<!DOCTYPE html><html lang=\"").append(ar ? "ar" : "en").append("\" dir=\"").append(ar ? "rtl" : "ltr")
                .append("\"><head><meta charset=\"UTF-8\"/><style>")
                .append("@page { size: A4; margin: 14mm 12mm; }")
                .append("body { font-family: 'Noto Sans', 'Noto Sans Arabic', sans-serif; font-size: 9pt; color: #1B1B1B; }")
                .append(".letterhead { border-bottom: 2px solid #EEC046; padding-bottom: 2mm; margin-bottom: 4mm; }")
                .append(".org { font-size: 13pt; font-weight: bold; } .org-meta { color: #555; font-size: 8pt; }")
                .append("h1 { font-size: 15pt; margin: 0 0 3mm 0; text-align: center; letter-spacing: 0.5px; }")
                .append("h2 { font-size: 10.5pt; margin: 5mm 0 1.5mm 0; border-bottom: 1px solid #EEC046; padding-bottom: 1mm; }")
                .append(".banner { border: 2px solid #B42318; color: #B42318; font-weight: bold; text-align: center; padding: 2mm; margin-bottom: 3mm; font-size: 11pt; }")
                .append(".watermark { position: fixed; top: 105mm; left: 0; right: 0; text-align: center; font-size: 80pt; color: #F6D5D2; font-weight: bold; }")
                .append("table { width: 100%; border-collapse: collapse; margin-top: 1.5mm; }")
                .append("th, td { padding: 1.3mm 1.5mm; border-bottom: 0.5px solid #ddd; text-align: " + start + "; vertical-align: top; }")
                .append("th { background: #f4f4f4; font-size: 8pt; } td.num, th.num { text-align: " + end + "; }")
                .append(".num span, .ltr { direction: ltr; unicode-bidi: embed; }")
                .append("table.head td { border: none; padding: 0.8mm 1.5mm; } td.k { color: #555; width: 16%; }")
                // Fixed value widths: the payee no longer squeezes the date column until "05/03/2026" wraps.
                .append("table.head td.v1 { width: 40%; } table.head td.v2 { width: 28%; } .trn { color: #555; font-size: 8pt; }")
                .append(PdfBidi.CSS)
                .append("tr.total td { font-weight: bold; border-top: 1px solid #999; }")
                .append(".words { margin-top: 2mm; padding: 2mm; background: #faf7ec; border: 0.5px solid #EEC046; }")
                .append(".note { color: #666; font-size: 8pt; margin-top: 1mm; }")
                .append("table.sign { margin-top: 14mm; } table.sign td { border: none; width: 25%; text-align: center; padding: 0 3mm; }")
                .append(".line { border-top: 1px solid #1B1B1B; padding-top: 1mm; font-size: 8pt; }")
                .append(".footer { margin-top: 6mm; font-size: 7.5pt; color: #777; }")
                .append("</style></head><body>");

        if (!posted) {
            b.append("<div class=\"watermark\">").append(esc(label("status." + p.status(), ar))).append("</div>");
        }

        // Letterhead.
        Letterhead o = p.org();
        b.append("<div class=\"letterhead\">");
        if (o != null) {
            if (o.logoHtml() != null) b.append(o.logoHtml());
            b.append("<div class=\"org\">").append(esc(o.name())).append("</div>");
            if (notBlank(o.address())) b.append("<div class=\"org-meta\">").append(esc(o.address())).append("</div>");
            StringBuilder meta = new StringBuilder();
            if (notBlank(o.trn())) meta.append(esc(label("trn", ar))).append(": <span class=\"ltr\">").append(esc(o.trn())).append("</span>");
            if (notBlank(o.phone())) {
                if (!meta.isEmpty()) meta.append(" · ");
                meta.append("<span class=\"ltr\">").append(esc(o.phone())).append("</span>");
            }
            if (!meta.isEmpty()) b.append("<div class=\"org-meta\">").append(meta).append("</div>");
        }
        b.append("</div>");

        b.append("<h1>").append(esc(label("title." + p.docType(), ar))).append("</h1>");
        if (!posted) {
            String banner = switch (p.status()) {
                case "VOID" -> "voidBanner";
                case "REVERSED" -> "reversedBanner";
                default -> "draftBanner";
            };
            b.append("<div class=\"banner\">").append(esc(label(banner, ar))).append("</div>");
        }

        // Header: two columns of key/value pairs.
        String payee = ar && notBlank(p.payeeAr()) ? p.payeeAr() : p.payee();
        String account = ar && notBlank(p.accountAr()) ? p.accountAr() : p.account();
        b.append("<table class=\"head\">");
        headRow(b, ar, label("number", ar), notBlank(p.voucherNumber())
                        ? value("<b>" + esc(p.voucherNumber()) + "</b>", p.voucherNumber(), ar) : esc(label("numberPending", ar)),
                label("date", ar), date(p.docDate()));
        // The TRN on its own line, in the page's direction: inside a left-to-right span an Arabic page printed its
        // brackets mirrored, ")الرقم الضريبي 100300400500003(", and beside a long name it broke over two lines.
        String trn = notBlank(p.payeeTrn()) ? "(" + label("trn", ar) + " " + p.payeeTrn() + ")" : null;
        headRow(b, ar, label("payee", ar), value("<b>" + esc(payee) + "</b>", payee, ar)
                        + (trn == null ? "" : "<div class=\"trn\">" + esc(trn) + "</div>"),
                label("status", ar), esc(label("status." + p.status(), ar)));
        headRow(b, ar, label("account", ar), value(esc(account), account, ar),
                label("method", ar), p.paymentMethod() == null ? "" : esc(label("method." + p.paymentMethod(), ar)));
        if (notBlank(p.chequeNumber()) || p.chequeDate() != null) {
            headRow(b, ar, label("chequeNo", ar), value(esc(p.chequeNumber()), p.chequeNumber(), ar),
                    label("chequeDate", ar), date(p.chequeDate()));
        }
        if (notBlank(p.reference())) {
            headRow(b, ar, label("reference", ar), value(esc(p.reference()), p.reference(), ar), "", "");
        }
        if (notBlank(p.narration())) {
            b.append("<tr>").append(PdfRow.cells(ar, "<td class=\"k\">" + esc(label("narration", ar)) + "</td>",
                    "<td colspan=\"3\">" + value(esc(p.narration()), p.narration(), ar) + "</td>")).append("</tr>");
        }
        b.append("</table>");

        // Lines.
        b.append("<h2>").append(esc(label("lines", ar))).append("</h2><table><tr>")
                .append(PdfRow.cells(ar, th(label("lineAccount", ar), false), th(label("lineDescription", ar), false),
                        th(label("lineAmount", ar), true), th(label("lineVat", ar), true), th(label("lineGross", ar), true)))
                .append("</tr>");
        for (Line l : p.lines()) {
            String lineAccount = ar && notBlank(l.accountAr()) ? l.accountAr() : l.account();
            b.append("<tr>").append(PdfRow.cells(ar, "<td>" + value(esc(lineAccount), lineAccount, ar) + "</td>",
                    "<td>" + value(esc(l.description()), l.description(), ar) + "</td>",
                    num(money(l.amount())), num(blankZero(l.vat())), num(money(l.gross())))).append("</tr>");
        }
        b.append("<tr class=\"total\">").append(PdfRow.cells(ar, "<td colspan=\"4\">" + esc(label("total", ar)) + "</td>",
                num("AED " + money(p.total())))).append("</tr></table>");
        if (ar && notBlank(p.amountInWordsAr())) {
            b.append("<div class=\"words\">").append(esc(label("inWords", ar))).append(": <b>")
                    .append(esc(p.amountInWordsAr())).append("</b></div>");
        } else if (notBlank(p.amountInWords())) {
            b.append("<div class=\"words\">").append(esc(label("inWords", ar))).append(": <span class=\"ltr\"><b>")
                    .append(esc(p.amountInWords())).append("</b></span></div>");
        }

        // Allocated invoices, reconciled to the payment.
        // Only a posted voucher with a supplier reconciles; a draft or a released one with a supplier says why not.
        Allocations a = p.allocations();
        if (a == null && notBlank(p.payee()) && !posted) {
            String why = "DRAFT".equals(p.status()) ? "draftAllocations" : "releasedAllocations." + p.status();
            b.append("<h2>").append(esc(label("allocations", ar))).append("</h2>")
                    .append("<div class=\"note\">").append(esc(label(why, ar))).append("</div>");
        }
        if (a != null) {
            b.append("<h2>").append(esc(label("allocations", ar))).append("</h2>");
            if (a.rows().isEmpty()) {
                b.append("<div class=\"note\">").append(esc(label("noAllocations", ar))).append("</div>");
            } else {
                b.append("<table><tr>").append(PdfRow.cells(ar, th(label("allocDoc", ar), false),
                        th(label("allocSupplierInv", ar), false), th(label("allocDate", ar), false),
                        th(label("allocGross", ar), true), th(label("allocAmount", ar), true),
                        th(label("allocBalance", ar), true))).append("</tr>");
                for (Allocation r : a.rows()) {
                    b.append("<tr>").append(PdfRow.cells(ar, "<td>" + value(esc(r.documentNumber()), r.documentNumber(), ar) + "</td>",
                            "<td>" + value(esc(r.supplierInvoice()), r.supplierInvoice(), ar) + "</td>",
                            "<td>" + date(r.invoiceDate()) + "</td>",
                            num(money(r.gross())), num(money(r.allocated())), num(money(r.balanceAfter())))).append("</tr>");
                }
                b.append("<tr class=\"total\">").append(PdfRow.cells(ar, "<td colspan=\"4\">" + esc(label("allocTotal", ar)) + "</td>",
                        num(money(a.allocated())), "<td></td>")).append("</tr></table>");
            }
            // The reconciliation: voucher total = allocated + on account (+ any line not on the supplier's account).
            BigDecimal direct = nz(p.total()).subtract(nz(a.payable()));
            b.append("<table>");
            recon(b, ar, label("allocTotal", ar), a.allocated(), false);
            recon(b, ar, label("onAccount", ar), a.onAccount(), false);
            if (direct.signum() != 0) recon(b, ar, label("direct", ar), direct, false);
            recon(b, ar, label("voucherTotal", ar), p.total(), true);
            b.append("</table>");
        }

        // Signatures.
        b.append("<table class=\"sign\"><tr>").append(PdfRow.cells(ar,
                sign(label("preparedBy", ar)), sign(label("checkedBy", ar)), sign(label("approvedBy", ar)),
                sign(label("receivedBy", ar)))).append("</tr></table>");

        b.append("<div class=\"footer\">").append(esc(label("generated", ar))).append(": <span class=\"ltr\">")
                .append(STAMP.format(p.generatedAt())).append("</span>");
        if (notBlank(p.generatedBy())) {
            b.append(" ").append(esc(label("by", ar))).append(" ").append(esc(p.generatedBy()));
        }
        b.append("</div></body></html>");
        return b.toString();
    }

    private static void headRow(StringBuilder b, boolean ar, String k1, String v1, String k2, String v2) {
        b.append("<tr>").append(PdfRow.cells(ar, "<td class=\"k\">" + esc(k1) + "</td>", "<td class=\"v1\">" + v1 + "</td>",
                "<td class=\"k\">" + esc(k2) + "</td>", "<td class=\"v2\">" + v2 + "</td>")).append("</tr>");
    }

    /** A value filling its cell: on the Arabic page, Latin-only text is its own left-to-right block ({@link PdfBidi}). */
    private static String value(String html, String text, boolean ar) {
        return PdfBidi.cell(html, text, ar);
    }

    /** A date on one line. */
    private static String date(LocalDate d) {
        return d == null ? "" : PdfBidi.nowrap(DAY.format(d));
    }

    private static void recon(StringBuilder b, boolean ar, String text, BigDecimal amount, boolean total) {
        b.append("<tr").append(total ? " class=\"total\"" : "").append(">")
                .append(PdfRow.cells(ar, "<td>" + esc(text) + "</td>", num(money(amount)))).append("</tr>");
    }

    private static String sign(String text) {
        return "<td><div class=\"line\">" + esc(text) + "</div></td>";
    }

    private static String th(String text, boolean numeric) {
        return "<th" + (numeric ? " class=\"num\"" : "") + ">" + esc(text) + "</th>";
    }

    private static String num(String text) {
        return "<td class=\"num\"><span>" + esc(text) + "</span></td>";
    }

    static String money(BigDecimal v) {
        return new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.US)).format(nz(v));
    }

    private static String blankZero(BigDecimal v) {
        return v == null || v.signum() == 0 ? "" : money(v);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    static String esc(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static byte[] renderPdf(String html) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PdfRendererBuilder builder = new PdfRendererBuilder();
            builder.useFastMode();
            ClassPathResource arabicFont = new ClassPathResource("fonts/NotoSansArabic.ttf");
            ClassPathResource latinFont = new ClassPathResource("fonts/NotoSans.ttf");
            builder.useFont(() -> {
                try { return arabicFont.getInputStream(); } catch (IOException ex) { throw new UncheckedIOException(ex); }
            }, "Noto Sans Arabic");
            builder.useFont(() -> {
                try { return latinFont.getInputStream(); } catch (IOException ex) { throw new UncheckedIOException(ex); }
            }, "Noto Sans");
            // Only inline data: URIs load; no http(s), no file:, no jar:. ICU bidi for Arabic.
            PdfResourcePolicy.apply(builder);
            // Shared sanitiser: no bidi controls or glyph-less characters.
            builder.withHtmlContent(PdfText.clean(html), null);
            builder.toStream(baos);
            builder.run();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to render the voucher PDF", e);
        }
    }
}
