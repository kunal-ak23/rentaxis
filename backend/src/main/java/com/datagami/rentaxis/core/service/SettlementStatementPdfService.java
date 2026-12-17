package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.SettlementResponseDTO;
import com.datagami.rentaxis.api.dto.settlement.AdditionLineDTO;
import com.datagami.rentaxis.api.dto.settlement.DeductionLineDTO;
import com.datagami.rentaxis.api.dto.settlement.OutstandingInstrumentDTO;
import com.datagami.rentaxis.api.dto.settlement.SettlementStatementDTO;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseSettlement;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.SettlementStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Plan A7: the settlement statement as a PDF the accountant hands the tenant —
 * rent receivable to the termination date, each deduction and addition, what the
 * tenant owes before any deposit, the deposit held (shown on its own, and applied
 * only when the user chose to), and the net.
 *
 * <p><b>Printable at the draft stage.</b> A DRAFT prints the live statement — the
 * very figures the settlement screen shows and finalise would post — marked as a
 * draft for agreement, with nothing posted. A FINALIZED settlement prints the
 * snapshot the {@code STL} was posted against, so a reprint months later is the same
 * document. It is a rendering, not a stored file: no number is consumed and no
 * e-mail is sent.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SettlementStatementPdfService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH);

    /** Category labels, English / Arabic, as the settlement screen shows them. */
    private static final Map<String, String[]> DEDUCTION_LABELS = Map.of(
            "PROPERTY_DAMAGE", new String[]{"Property damage", "أضرار بالعقار"},
            "EARLY_TERMINATION_FEE", new String[]{"Early termination fee", "رسوم إنهاء مبكر"},
            "CLEANING", new String[]{"Cleaning", "تنظيف"},
            "UTILITY_ARREARS", new String[]{"Utility arrears", "متأخرات خدمات"},
            "KEY_REPLACEMENT", new String[]{"Key replacement", "استبدال مفاتيح"},
            "CHEQUE_PULLBACK", new String[]{"Cheque pull-back charge", "رسوم سحب شيك"},
            "NOTICE_PENALTY", new String[]{"Short-notice penalty", "غرامة الإشعار المتأخر"},
            "OTHER", new String[]{"Other", "أخرى"});
    private static final Map<String, String[]> ADDITION_LABELS = Map.of(
            "UNEARNED_FEE_REFUND", new String[]{"Unearned fee refunded", "رسوم غير مكتسبة مستردة"},
            "DEPOSIT_INTEREST", new String[]{"Deposit interest", "فائدة على التأمين"},
            "LANDLORD_COMPENSATION", new String[]{"Landlord compensation", "تعويض من المالك"},
            "OTHER", new String[]{"Other", "أخرى"});

    private final LeaseRepository leaseRepository;
    private final LeaseSettlementRepository settlements;
    private final LandlordOrgRepository landlordOrgRepository;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final SettlementService settlementService;
    private final RentReceiptService receipts;
    /** The app's clock (its zone is {@code app.time-zone}), for the "generated" stamp. */
    private final java.time.Clock clock;

    /** One line of the statement's table. */
    record Line(String label, String labelAr, String description, BigDecimal amount, BigDecimal vat) { }

    /** Everything the PDF prints, from either the live statement or the finalised snapshot. */
    record Figures(boolean finalized, LocalDate asOf, LocalDate settlementDate,
                   BigDecimal receivable, List<Line> deductions, List<Line> additions,
                   BigDecimal totalDeductionsGross, BigDecimal totalAdditions,
                   BigDecimal balanceBeforeDeposit, BigDecimal depositsHeld, boolean depositApplied,
                   BigDecimal netRefund, BigDecimal depositRefundable,
                   List<OutstandingInstrumentDTO> outstanding,
                   /* Client answer #15: the deposit kept on a termination (0 when none). */
                   BigDecimal depositForfeited) { }

    @Transactional(readOnly = true)
    public RentReceiptService.Receipt pdf(UUID leaseId) {
        Lease lease = leaseRepository.findByIdScopedToTenant(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        leaseAccessPolicy.requireReadable(lease);
        Figures figures = figures(lease);
        UUID tenantId = TenantContextHolder.getTenantId();
        LandlordOrg org = tenantId != null ? landlordOrgRepository.findById(tenantId).orElse(null) : null;
        String logo = "";
        try {
            logo = receipts.logoImg(org, tenantId);
        } catch (RuntimeException e) {
            log.warn("Settlement statement {}: logo left off ({})", leaseId, e.getMessage());
        }
        byte[] pdf = receipts.renderPdf(html(lease, org, logo, figures));
        String ref = ContractReceiptService.contractRef(lease).replaceAll("[^A-Za-z0-9-]", "-");
        return new RentReceiptService.Receipt(pdf, "settlement-statement-" + ref + ".pdf");
    }

    /** The figures: the snapshot of a FINALIZED settlement, else the live statement. */
    Figures figures(Lease lease) {
        LeaseSettlement row = settlements.findByLeaseId(lease.getId()).orElse(null);
        if (row != null && row.getStatus() == SettlementStatus.FINALIZED) {
            SettlementResponseDTO s = settlementService.buildSettlementResponse(lease.getId());
            List<Line> deductions = new ArrayList<>();
            List<Line> additions = new ArrayList<>();
            BigDecimal additionsTotal = BigDecimal.ZERO;
            for (SettlementResponseDTO.DeductionDTO d : s.getDeductions()) {
                if ("ADDITION".equals(d.getType())) {
                    String[] l = label(ADDITION_LABELS, d.getAdditionCategory());
                    additions.add(new Line(l[0], l[1], d.getDescription(), money(d.getAmount()), BigDecimal.ZERO));
                    additionsTotal = additionsTotal.add(money(d.getAmount()));
                } else {
                    String[] l = label(DEDUCTION_LABELS, d.getCategory());
                    deductions.add(new Line(l[0], l[1], d.getDescription(), money(d.getAmount()), money(d.getVatAmount())));
                }
            }
            BigDecimal gross = money(s.getTotalDeductionsGross());
            BigDecimal before = money(s.getReceivableBalance()).add(gross).subtract(additionsTotal);
            BigDecimal deposits = money(s.getDepositsHeld());
            BigDecimal net = money(s.getRefundAmount()).subtract(money(s.getBalanceDue()));
            BigDecimal refundable = s.isApplyDeposit() ? BigDecimal.ZERO : deposits;
            if (!s.isApplyDeposit()) net = net.subtract(refundable);
            return new Figures(true, s.getSettlementDate(), s.getSettlementDate(), money(s.getReceivableBalance()),
                    deductions, additions, gross, money(additionsTotal), money(before), deposits,
                    s.isApplyDeposit(), money(net), refundable, List.of(), money(s.getDepositForfeited()));
        }
        SettlementStatementDTO st = settlementService.statement(lease.getId());
        List<Line> deductions = new ArrayList<>();
        for (DeductionLineDTO d : st.deductions()) {
            String[] l = label(DEDUCTION_LABELS, d.category() == null ? null : d.category().name());
            deductions.add(new Line(l[0], l[1], d.description(), d.amount(), d.vatAmount()));
        }
        List<Line> additions = new ArrayList<>();
        for (AdditionLineDTO a : st.additions()) {
            String[] l = label(ADDITION_LABELS, a.category() == null ? null : a.category().name());
            additions.add(new Line(l[0], l[1], a.description(), a.amount(), BigDecimal.ZERO));
        }
        return new Figures(false, st.asOf(), null, st.receivableBalance(), deductions, additions,
                st.totalDeductionsGross(), st.totalAdditions(), st.balanceBeforeDeposit(), st.depositsHeld(),
                st.depositApplied(), st.netRefund(), st.depositRefundable(),
                st.outstandingInstruments() == null ? List.of() : st.outstandingInstruments(),
                money(st.depositForfeited()));
    }

    /** The filled template — package-visible so a test can read what goes into the PDF. */
    String html(Lease lease, LandlordOrg org, String logo, Figures f) {
        Unit unit = lease.getUnit();
        Property property = unit != null ? unit.getProperty() : null;
        Renter renter = lease.getRenter();
        String location = property == null ? "" : esc(property.getNameEn())
                + (unit.getUnitNumber() == null ? "" : " — " + esc(unit.getUnitNumber()));
        LocalDate end = lease.getOriginalEndDate() != null ? lease.getOriginalEndDate() : lease.getEndDate();
        String period = lease.getStartDate() == null || end == null ? "—"
                : DAY.format(lease.getStartDate()) + " – " + DAY.format(end);
        LocalDate endedOn = lease.getTerminatedOn() != null ? lease.getTerminatedOn() : lease.getEndDate();
        String endedLabel = lease.getTerminatedOn() != null ? "Termination date / تاريخ الإنهاء" : "Contract end / نهاية العقد";

        StringBuilder rows = new StringBuilder();
        // Review LOW 9: a receivable below zero is money the tenant paid ahead, not a charge.
        boolean credit = f.receivable() != null && f.receivable().signum() < 0;
        String to = endedOn == null ? "the end date" : DAY.format(endedOn);
        rows.append(credit
                ? row("Credit / paid in advance to " + to, "رصيد دائن / مدفوع مقدماً حتى تاريخ الإنهاء", null,
                        f.receivable(), "minus")
                : row("Rent receivable to " + to, "الإيجار المستحق حتى تاريخ الإنهاء", null, f.receivable(), "plus"));
        for (Line d : f.deductions()) {
            BigDecimal gross = money(d.amount()).add(money(d.vat()));
            String desc = d.description();
            if (d.vat() != null && d.vat().signum() > 0) {
                desc = (desc == null || desc.isBlank() ? "" : desc + " · ") + "incl. VAT " + money(d.vat()).toPlainString();
            }
            rows.append(row(d.label(), d.labelAr(), desc, gross, "plus"));
        }
        for (Line a : f.additions()) {
            rows.append(row(a.label(), a.labelAr(), a.description(), a.amount().negate(), "minus"));
        }
        rows.append("<tr class=\"total\"><td colspan=\"2\">")
                .append(f.balanceBeforeDeposit().signum() >= 0
                        ? "Amount payable by the tenant (before deposit) / المبلغ المستحق على المستأجر"
                        : "Amount owed to the tenant (before deposit) / المبلغ المستحق للمستأجر")
                .append("</td><td class=\"num\">").append(fmt(f.balanceBeforeDeposit().abs())).append("</td></tr>");

        StringBuilder deposit = new StringBuilder();
        deposit.append("<tr><td>Security deposit held / التأمين المحتفظ به</td><td class=\"num\">")
                .append(fmt(f.depositsHeld())).append("</td></tr>");
        String depositNote;
        boolean forfeited = f.depositForfeited() != null && f.depositForfeited().signum() > 0;
        if (forfeited) {
            deposit.append("<tr class=\"minus\" data-line=\"forfeited\"><td>Security deposit forfeited"
                            + " (kept by the landlord) / التأمين المصادَر</td><td class=\"num\">")
                    .append(fmt(f.depositForfeited())).append("</td></tr>");
        }
        if (f.depositApplied()) {
            depositNote = "The deposit is applied against the balance above. / تم خصم التأمين من الرصيد أعلاه.";
            if (forfeited) {
                // Review #534 m7: a partial forfeit refunds the rest, so say only what is kept.
                depositNote += f.netRefund().signum() > 0
                        ? " " + fmt(f.depositForfeited()) + " of the deposit is forfeited on termination; the rest, "
                                + fmt(f.netRefund()) + ", is refunded. / يُصادَر " + fmt(f.depositForfeited())
                                + " من التأمين عند إنهاء العقد، ويُسترد الباقي وقدره " + fmt(f.netRefund()) + "."
                        : " " + fmt(f.depositForfeited()) + " of the deposit is forfeited on termination and is not"
                                + " refunded. / يُصادَر " + fmt(f.depositForfeited())
                                + " من التأمين عند إنهاء العقد ولا يُسترد.";
            }
            deposit.append("<tr class=\"total\"><td>")
                    .append(f.netRefund().signum() < 0 ? "Net payable by the tenant / صافي المستحق على المستأجر"
                            : "Net refund to the tenant / صافي المبلغ المسترد للمستأجر")
                    .append("</td><td class=\"num\">").append(fmt(f.netRefund().abs())).append("</td></tr>");
        } else {
            depositNote = "The deposit is held separately and is not netted against the balance; it is refunded"
                    + " on its own. / التأمين محتفظ به بشكل منفصل ولا يُخصم من الرصيد، ويُسترد على حدة.";
            BigDecimal payable = f.netRefund().negate().max(BigDecimal.ZERO);
            BigDecimal refundable = f.depositRefundable().add(f.netRefund().max(BigDecimal.ZERO));
            deposit.append("<tr class=\"total\"><td>Payable by the tenant / المستحق على المستأجر</td><td class=\"num\">")
                    .append(fmt(payable)).append("</td></tr>");
            deposit.append("<tr class=\"total\"><td>Refundable to the tenant / المسترد للمستأجر</td><td class=\"num\">")
                    .append(fmt(refundable)).append("</td></tr>");
        }

        StringBuilder outstanding = new StringBuilder();
        if (!f.outstanding().isEmpty()) {
            outstanding.append("<div class=\"section-title\">Instruments still held (collected through the cheque register, not"
                    + " included above) / أدوات لا تزال قائمة</div><table class=\"lines\"><tr><th>#</th><th>Cheque No."
                    + "</th><th>Date</th><th class=\"num\">Amount (AED)</th></tr>");
            for (OutstandingInstrumentDTO i : f.outstanding()) {
                outstanding.append("<tr><td>").append(i.seqNo()).append("</td><td>")
                        .append(i.chequeNumber() == null ? esc(String.valueOf(i.mode())) : esc(i.chequeNumber()))
                        .append("</td><td>").append(i.chequeDate() == null ? "—" : DAY.format(i.chequeDate()))
                        .append("</td><td class=\"num\">").append(fmt(i.amount())).append("</td></tr>");
            }
            outstanding.append("</table>");
        }

        String status = f.finalized()
                ? "FINALISED" + (f.settlementDate() == null ? "" : " — " + DAY.format(f.settlementDate()))
                : "DRAFT — for agreement; nothing has been posted";
        return template()
                .replace("{{ORG_LOGO}}", logo == null ? "" : logo)
                .replace("{{ORG_NAME}}", org != null ? esc(org.getName()) : "Property Management")
                .replace("{{ORG_ADDRESS}}", org != null && org.getAddress() != null ? esc(org.getAddress()) : "")
                .replace("{{ORG_TRN}}", org != null && org.getTrn() != null ? "TRN: " + esc(org.getTrn()) : "")
                .replace("{{STATUS}}", status)
                .replace("{{STATUS_CLASS}}", f.finalized() ? "final" : "draft")
                .replace("{{AS_OF}}", f.asOf() == null ? "—" : DAY.format(f.asOf()))
                .replace("{{RENTER_NAME}}", renter != null ? esc(renter.getNameEn()) : "")
                .replace("{{CONTRACT_NUMBER}}", esc(ContractReceiptService.contractRef(lease)))
                .replace("{{PROPERTY_UNIT}}", location)
                .replace("{{PERIOD}}", period)
                .replace("{{ENDED_LABEL}}", endedLabel)
                .replace("{{ENDED_ON}}", endedOn == null ? "—" : DAY.format(endedOn))
                .replace("{{ROWS}}", rows.toString())
                .replace("{{DEPOSIT_ROWS}}", deposit.toString())
                .replace("{{DEPOSIT_NOTE}}", depositNote)
                .replace("{{OUTSTANDING}}", outstanding.toString())
                .replace("{{GENERATED_AT}}", LocalDateTime.now(clock).format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm", Locale.ENGLISH)));
    }

    private static String row(String label, String labelAr, String description, BigDecimal amount, String cls) {
        return "<tr class=\"" + cls + "\"><td>" + esc(label) + "<span class=\"ar-sub\">" + esc(labelAr) + "</span></td><td>"
                + (description == null || description.isBlank() ? "" : esc(description))
                + "</td><td class=\"num\">" + fmt(amount) + "</td></tr>";
    }

    private static String[] label(Map<String, String[]> labels, String category) {
        String[] l = category == null ? null : labels.get(category);
        return l != null ? l : new String[]{category == null ? "—" : category, ""};
    }

    private static String template() {
        try {
            return new String(new ClassPathResource("templates/settlement-statement-template.html")
                    .getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load the settlement statement template", e);
        }
    }

    private static BigDecimal money(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }

    private static String fmt(BigDecimal amount) {
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.US);
        nf.setMinimumFractionDigits(2);
        nf.setMaximumFractionDigits(2);
        return nf.format(money(amount));
    }

    private static String esc(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
