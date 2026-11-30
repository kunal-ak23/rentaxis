package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.core.util.AmountInWordsUtil;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.LeaseAssignment;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseAssignmentRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Locale;
import java.util.UUID;

/**
 * Plan A6: one receipt for everything a tenant handed over when the contract went on
 * the books — the post-dated cheques and any cash or transfer paid with them — as a
 * single table, the way an accountant's ERP prints a receipt voucher, instead of the
 * combined receipt's page per cleared row.
 *
 * <p>Which rows make up the set is {@link ContractReceiptRows}'s rule. A renewal is
 * its own contract, so asking for the renewal's receipt gives the renewal's set.</p>
 *
 * <p>Like the single receipt, it is a rendering of register rows, not a stored
 * document: the number is the contract's ({@code RS/<contract>}), the date the day
 * the contract was posted, so two downloads are the same receipt. No e-mail is sent.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ContractReceiptService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH);

    private final LeaseRepository leaseRepository;
    private final ChequeRepository chequeRepository;
    private final LandlordOrgRepository landlordOrgRepository;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final RentReceiptService receipts;
    private final LeaseAssignmentRepository assignments;
    private final RenterRepository renters;

    /** The PDF of {@link #html} and its download name. */
    @Transactional(readOnly = true)
    public RentReceiptService.Receipt receipt(UUID leaseId) {
        Lease lease = leaseRepository.findByIdScopedToTenant(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        leaseAccessPolicy.requireReadable(lease);
        if (lease.getPostedAt() == null) {
            throw new BusinessRuleViolationException("The contract is not on the books yet; its receipt is issued once it is posted");
        }
        ContractReceiptRows.Table table = ContractReceiptRows.build(
                chequeRepository.findByLease_IdOrderBySeqNoAsc(lease.getId()), lease.getPostedAt(), ZoneId.systemDefault());
        if (table.rows().isEmpty()) {
            throw new BusinessRuleViolationException("Nothing was handed over with this contract to put on a receipt");
        }
        UUID tenantId = TenantContextHolder.getTenantId();
        LandlordOrg org = tenantId != null ? landlordOrgRepository.findById(tenantId).orElse(null) : null;
        String logo = "";
        try {
            logo = receipts.logoImg(org, tenantId);
        } catch (RuntimeException e) {
            // A missing or unreadable logo is not a reason to refuse the receipt.
            log.warn("Contract receipt {}: logo left off ({})", leaseId, e.getMessage());
        }
        byte[] pdf = receipts.renderPdf(html(lease, renterAtPosting(lease), org, logo, table));
        return new RentReceiptService.Receipt(pdf,
                "contract-receipt-" + contractRef(lease).replaceAll("[^A-Za-z0-9-]", "-") + ".pdf");
    }

    /** The filled template — package-visible so a test can read what goes into the PDF. */
    String html(Lease lease, Renter renter, LandlordOrg org, String logo, ContractReceiptRows.Table table) {
        Unit unit = lease.getUnit();
        Property property = unit != null ? unit.getProperty() : null;
        LocalDate issued = lease.getPostedAt().atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate end = lease.getOriginalEndDate() != null ? lease.getOriginalEndDate() : lease.getEndDate();
        String period = lease.getStartDate() == null || end == null ? "—"
                : DAY.format(lease.getStartDate()) + " – " + DAY.format(end);
        String ref = contractRef(lease);
        String location = property == null ? "" : esc(property.getNameEn())
                + (unit.getUnitNumber() == null ? "" : " — " + esc(unit.getUnitNumber()));

        StringBuilder rows = new StringBuilder();
        for (ContractReceiptRows.Row r : table.rows()) {
            rows.append("<tr>")
                    .append("<td class=\"num\">").append(r.no()).append("</td>")
                    .append("<td>").append(esc(r.description())).append("</td>")
                    .append("<td>").append(ContractReceiptRows.modeLabel(r.mode())).append("</td>")
                    .append("<td>").append(r.chequeNumber() == null ? "—" : esc(r.chequeNumber())).append("</td>")
                    .append("<td>").append(r.date() == null ? "—" : DAY.format(r.date())).append("</td>")
                    .append("<td>").append(r.bank() == null ? "—" : esc(r.bank())).append("</td>")
                    .append("<td class=\"num\">").append(money(r.amount())).append("</td>")
                    .append("</tr>");
        }

        return template()
                .replace("{{ORG_LOGO}}", logo == null ? "" : logo)
                .replace("{{ORG_NAME}}", org != null ? esc(org.getName()) : "Property Management")
                .replace("{{ORG_ADDRESS}}", org != null && org.getAddress() != null ? esc(org.getAddress()) : "")
                .replace("{{ORG_TRN}}", org != null && org.getTrn() != null ? "TRN: " + esc(org.getTrn()) : "")
                .replace("{{RECEIPT_NUMBER}}", "RS/" + esc(ref))
                .replace("{{RECEIPT_DATE}}", DAY.format(issued))
                .replace("{{RENTER_NAME}}", renter != null ? esc(renter.getNameEn()) : "")
                .replace("{{RENTER_NAME_AR_ROW}}", renter != null && renter.getNameAr() != null && !renter.getNameAr().isBlank()
                        ? "<tr><td class=\"label\">Name (Arabic) / الاسم</td><td class=\"value ar\">" + esc(renter.getNameAr()) + "</td></tr>"
                        : "")
                .replace("{{CONTRACT_NUMBER}}", esc(ref))
                .replace("{{PROPERTY_UNIT}}", location)
                .replace("{{PERIOD}}", period)
                .replace("{{ROWS}}", rows.toString())
                .replace("{{COUNT}}", String.valueOf(table.rows().size()))
                .replace("{{TOTAL}}", money(table.total()))
                .replace("{{TOTAL_WORDS}}", esc(AmountInWordsUtil.toEnglishWordsWithFils(table.total(), "AED")))
                .replace("{{GENERATED_AT}}", LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm", Locale.ENGLISH)));
    }

    /**
     * Who handed the set over: the renter the contract was posted with. An assignment
     * puts its assignee on the lease, but the instruments of the signing day came from
     * the original renter, the "from" of the earliest posted assignment.
     */
    Renter renterAtPosting(Lease lease) {
        return assignments.findByLeaseIdAndStatusOrderByEffectiveDateAsc(lease.getId(), LeaseAssignment.POSTED).stream()
                .min(Comparator.comparing(LeaseAssignment::getEffectiveDate)
                        .thenComparing(LeaseAssignment::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .flatMap(a -> renters.findById(a.getFromRenterId()))
                .orElse(lease.getRenter());
    }

    /** The contract's number as staff see it, else the imported reference, else the short id. */
    static String contractRef(Lease lease) {
        Property property = lease.getUnit() != null ? lease.getUnit().getProperty() : null;
        String shown = LeaseService.displayContractNumber(property != null ? property.getCode() : null, lease.getContractNumber());
        if (shown != null) return shown;
        if (lease.getExternalContractRef() != null && !lease.getExternalContractRef().isBlank()) return lease.getExternalContractRef();
        return lease.getId().toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    private static String template() {
        try {
            return new String(new ClassPathResource("templates/contract-receipt-template.html")
                    .getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load the contract receipt template", e);
        }
    }

    private static String money(BigDecimal amount) {
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.US);
        nf.setMinimumFractionDigits(2);
        nf.setMaximumFractionDigits(2);
        return nf.format(amount);
    }

    private static String esc(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
