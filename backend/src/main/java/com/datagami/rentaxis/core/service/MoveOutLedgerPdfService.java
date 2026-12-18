package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.moveout.MoveOutCaseDTO;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.moveout.MoveOutCaseService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus;
import com.datagami.rentaxis.domain.entity.enums.MoveOutKind;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The vacating SOP's "print tenant move-out ledger" and, for a normal vacating, its
 * "ledger confirmation": the tenant and contract, the notice and the days notified, the
 * penalty (standard and applied, with the reason for any change), the cheque pull-out
 * charge, the tenant's net total, the post-dated cheques still held and the cheques
 * cleared. English and Arabic side by side, like the settlement statement. A rendering
 * of the case as it stands, not a stored document: nothing is numbered or posted.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MoveOutLedgerPdfService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH);

    private static final Map<String, String> CHANNELS = Map.of(
            "RENEWAL_NOTICE", "Renewal notice reply / رد على إشعار التجديد",
            "APPLICATION", "Move-out request application / طلب إخلاء",
            "PHONE", "Phone / هاتفياً",
            "EMAIL", "E-mail / البريد الإلكتروني");

    private final MoveOutCaseService cases;
    private final LeaseRepository leaseRepository;
    private final ChequeRepository chequeRepository;
    private final LandlordOrgRepository landlordOrgRepository;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final RentReceiptService receipts;
    private final java.time.Clock clock;

    @Transactional(readOnly = true)
    public RentReceiptService.Receipt pdf(UUID caseId) {
        MoveOutCaseDTO c = cases.get(caseId);
        Lease lease = leaseRepository.findByIdScopedToTenant(c.leaseId())
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        leaseAccessPolicy.requireReadable(lease);
        UUID tenantId = TenantContextHolder.getTenantId();
        LandlordOrg org = tenantId != null ? landlordOrgRepository.findById(tenantId).orElse(null) : null;
        String logo = "";
        try {
            logo = receipts.logoImg(org, tenantId);
        } catch (RuntimeException e) {
            log.warn("Move-out ledger {}: logo left off ({})", caseId, e.getMessage());
        }
        List<Cheque> register = chequeRepository.findByLease_IdOrderBySeqNoAsc(lease.getId());
        byte[] pdf = receipts.renderPdf(html(c, lease, register, org, logo));
        String ref = ContractReceiptService.contractRef(lease).replaceAll("[^A-Za-z0-9-]", "-");
        return new RentReceiptService.Receipt(pdf, "move-out-ledger-" + ref + ".pdf");
    }

    String html(MoveOutCaseDTO c, Lease lease, List<Cheque> register, LandlordOrg org, String logo) {
        boolean early = c.kind() == MoveOutKind.EARLY_TERMINATION;
        StringBuilder contract = new StringBuilder()
                .append(info("Tenant / المستأجر", c.renterName()
                        + (c.renterNameAr() == null || c.renterNameAr().isBlank() ? "" : " — " + c.renterNameAr())))
                .append(info("Building / المبنى", c.propertyName()))
                .append(info("Unit / الوحدة", c.unitNumber()))
                .append(info("Contract No. / رقم العقد", ContractReceiptService.contractRef(lease)))
                .append(info("Contract dates / تواريخ العقد", day(c.contractStart()) + " – " + day(c.expiryDate())))
                .append(info("Contract rent / إيجار العقد", "AED " + fmt(c.contractRent())
                        + (c.monthlyRent() == null ? "" : " (AED " + fmt(c.monthlyRent()) + " a month / شهرياً)")));

        StringBuilder notice = new StringBuilder()
                .append(info("Move-out type / نوع الإخلاء", early ? "Early termination / إنهاء مبكر"
                        : "Normal vacating / إخلاء عادي"))
                .append(info("Notice date / تاريخ الإشعار", day(c.noticeDate())))
                .append(info("Notice given by / طريقة الإشعار",
                        c.noticeChannel() == null ? "—" : CHANNELS.getOrDefault(c.noticeChannel().name(), c.noticeChannel().name())))
                .append(info("Requested move-out date / تاريخ الإخلاء المطلوب", day(c.requestedMoveOutDate())))
                .append(info("Expiry date / تاريخ الانتهاء", day(c.expiryDate())))
                .append(info(early ? "Days informed / أيام الإشعار" : "Days notified before expiry / أيام الإشعار قبل الانتهاء",
                        c.daysNotified() + (c.thresholdDays() == null ? ""
                                : " (threshold / الحد " + c.thresholdDays() + ")")));

        StringBuilder charges = new StringBuilder();
        String penaltyBasis;
        if (early) {
            penaltyBasis = c.penaltyMonths() + " × monthly rent AED " + fmt(c.monthlyRent())
                    + " / " + c.penaltyMonths() + " × الإيجار الشهري";
        } else if (c.penaltyDays() != null) {
            penaltyBasis = c.penaltyDays() + " days × day rate AED " + rate(c.dayRate()) + " / "
                    + c.penaltyDays() + " يوم × الإيجار اليومي";
        } else {
            penaltyBasis = "Notice given in time: no penalty / تم الإشعار في الوقت: لا غرامة";
        }
        charges.append(chargeRow(early ? "Early termination penalty / غرامة الإنهاء المبكر"
                : "Short-notice penalty / غرامة الإشعار المتأخر", penaltyBasis, c.standardPenalty(), c.appliedPenalty()));
        if (early) {
            charges.append(chargeRow("Cheque pull-out charge / رسوم سحب الشيكات",
                    c.pdcsReturned() + " × AED " + fmt(c.pulloutFeeEach()), c.standardPullout(), c.appliedPullout()));
        }
        charges.append("<tr class=\"total\"><td colspan=\"3\">Total charges / إجمالي الرسوم</td><td class=\"num\">")
                .append(fmt(c.totalCharges())).append("</td></tr>");

        StringBuilder reasons = new StringBuilder();
        if (c.penaltyOverrideReason() != null) {
            reasons.append("<div class=\"note\">Penalty changed from the standard / سبب تعديل الغرامة: ")
                    .append(esc(c.penaltyOverrideReason())).append("</div>");
        }
        if (c.pulloutOverrideReason() != null) {
            reasons.append("<div class=\"note\">Pull-out charge changed from the standard / سبب تعديل رسوم السحب: ")
                    .append(esc(c.pulloutOverrideReason())).append("</div>");
        }

        StringBuilder position = new StringBuilder();
        if (c.tenantNetTotal() == null) {
            position.append("<tr><td>Tenant net total / صافي حساب المستأجر</td><td class=\"num\">—</td></tr>");
        } else {
            boolean debit = c.tenantNetTotal().signum() > 0;
            position.append("<tr><td>Tenant net total / صافي حساب المستأجر (")
                    .append(debit ? "debit, owed by the tenant / مدين" : c.tenantNetTotal().signum() < 0
                            ? "credit, owed to the tenant / دائن" : "nil / صفر")
                    .append(")</td><td class=\"num\">").append(fmt(c.tenantNetTotal().abs())).append("</td></tr>");
        }
        position.append("<tr><td>Post-dated cheques held / الشيكات الآجلة المحتفظ بها</td><td class=\"num\">")
                .append(c.pdcsHeldCount()).append(" — AED ").append(fmt(c.pdcsHeldAmount())).append("</td></tr>");
        boolean clear = c.tenantNetTotal() != null && c.tenantNetTotal().signum() <= 0 && c.pdcsHeldCount() == 0
                && c.totalCharges().signum() == 0;
        position.append("<tr class=\"total\"><td colspan=\"2\">")
                .append(clear ? "No outstanding, no PDC and no penalty: ledger confirmed / لا مستحقات ولا شيكات ولا غرامات: تم تأكيد الحساب"
                        : "Not yet clear for the NOC / لم يكتمل الحساب بعد لشهادة عدم الممانعة")
                .append("</td></tr>");

        StringBuilder held = new StringBuilder();
        List<Cheque> pdcs = register.stream()
                .filter(ch -> ch.getMode() == ChequeMode.PDC && ch.getStatus().isUncleared()).toList();
        if (!pdcs.isEmpty()) {
            held.append("<div class=\"section-title\">Post-dated cheques held / الشيكات الآجلة</div>")
                    .append(chequeTable(pdcs));
        }
        StringBuilder cleared = new StringBuilder();
        List<Cheque> done = register.stream().filter(ch -> ch.getStatus() == ChequeStatus.CLEARED).toList();
        if (!done.isEmpty()) {
            cleared.append("<div class=\"section-title\">Cleared cheques and payments / الشيكات والمدفوعات المحصلة</div>")
                    .append(chequeTable(done));
        }

        String status = c.status() == null ? "PREVIEW" : switch (c.status()) {
            case APPROVED -> "APPROVED BY ACCOUNTS / معتمد من الحسابات";
            case SUBMITTED -> "SUBMITTED — awaiting accounts approval / بانتظار اعتماد الحسابات";
            case REJECTED -> "SENT BACK / أعيد للتعديل";
            case CANCELLED -> "CANCELLED / ملغى";
            default -> "DRAFT / مسودة";
        };
        return template()
                .replace("{{ORG_LOGO}}", logo == null ? "" : logo)
                .replace("{{ORG_NAME}}", org != null ? esc(org.getName()) : "Property Management")
                .replace("{{ORG_ADDRESS}}", org != null && org.getAddress() != null ? esc(org.getAddress()) : "")
                .replace("{{ORG_TRN}}", org != null && org.getTrn() != null ? "TRN: " + esc(org.getTrn()) : "")
                .replace("{{CONTRACT_NUMBER}}", esc(ContractReceiptService.contractRef(lease)))
                .replace("{{AS_OF}}", DAY.format(LocalDate.now(clock)))
                .replace("{{STATUS}}", status)
                .replace("{{STATUS_CLASS}}", c.status() == MoveOutCaseStatus.APPROVED ? "final" : "draft")
                .replace("{{CONTRACT_ROWS}}", contract.toString())
                .replace("{{NOTICE_ROWS}}", notice.toString())
                .replace("{{CHARGE_ROWS}}", charges.toString())
                .replace("{{REASONS}}", reasons.toString())
                .replace("{{POSITION_ROWS}}", position.toString())
                .replace("{{HELD}}", held.toString())
                .replace("{{CLEARED}}", cleared.toString())
                .replace("{{REQUESTED_BY}}", esc(c.submittedByName() != null ? c.submittedByName()
                        : c.createdByName() == null ? "" : c.createdByName()))
                .replace("{{APPROVED_BY}}", esc(c.approvedByName() == null ? "" : c.approvedByName()))
                .replace("{{GENERATED_AT}}", LocalDateTime.now(clock)
                        .format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm", Locale.ENGLISH)));
    }

    private static String chequeTable(List<Cheque> rows) {
        StringBuilder t = new StringBuilder("<table class=\"lines\"><tr><th>#</th><th>Cheque No.<span class=\"th-ar\">رقم"
                + " الشيك</span></th><th>Date<span class=\"th-ar\">التاريخ</span></th><th class=\"num\">Amount (AED)"
                + "<span class=\"th-ar\">المبلغ</span></th></tr>");
        for (Cheque ch : rows) {
            t.append("<tr><td>").append(ch.getSeqNo()).append("</td><td>")
                    .append(ch.getChequeNumber() == null || ch.getChequeNumber().isBlank()
                            ? esc(String.valueOf(ch.getMode())) : esc(ch.getChequeNumber()))
                    .append("</td><td>").append(day(ch.getChequeDate()))
                    .append("</td><td class=\"num\">").append(fmt(ch.getAmount())).append("</td></tr>");
        }
        return t.append("</table>").toString();
    }

    private static String chargeRow(String label, String basis, BigDecimal standard, BigDecimal applied) {
        return "<tr><td>" + esc(label) + "</td><td>" + esc(basis) + "</td><td class=\"num\">" + fmt(standard)
                + "</td><td class=\"num\">" + fmt(applied) + "</td></tr>";
    }

    private static String info(String label, String value) {
        return "<tr><td class=\"label\">" + esc(label) + "</td><td class=\"value\">"
                + esc(value == null ? "—" : value) + "</td></tr>";
    }

    private static String day(LocalDate d) {
        return d == null ? "—" : DAY.format(d);
    }

    private static String rate(BigDecimal r) {
        return r == null ? "—" : r.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String template() {
        try {
            return new String(new ClassPathResource("templates/move-out-ledger-template.html")
                    .getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load the move-out ledger template", e);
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
