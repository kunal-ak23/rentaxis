package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.NocRequest;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.NocReason;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

/**
 * The No Objection Certificate as a PDF, issued when a NOC request is approved.
 *
 * <p><b>The wording lives in one file</b>, {@code templates/noc-certificate-template.html},
 * English and Arabic side by side as the other documents print them: the client will send
 * its own format, and changing the text is then an edit to that file alone. This class only
 * fills its {@code {{PLACEHOLDERS}}}.</p>
 *
 * <p>The letterhead is the organisation's own (name, address, TRN, logo from settings), never
 * a hard-coded name, and the rendering is the receipts' and the settlement statement's: the
 * same fonts, the same resource policy (inline {@code data:} images only).</p>
 */
@Service
@Slf4j
public class NocCertificatePdfService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH);
    static final String TEMPLATE = "templates/noc-certificate-template.html";

    private final RentReceiptService receipts;
    private final Clock clock;

    public NocCertificatePdfService(RentReceiptService receipts, Clock clock) {
        this.receipts = receipts;
        this.clock = clock;
    }

    /** The certificate's bytes. The logo is left off, not the certificate, when it cannot be read. */
    public byte[] render(NocRequest request, Lease lease, LandlordOrg org) {
        String logo = "";
        try {
            logo = receipts.logoImg(org, lease.getTenantId());
        } catch (RuntimeException e) {
            log.warn("NOC {}: logo left off ({})", request.getNocNumber(), e.getMessage());
        }
        return receipts.renderPdf(html(request, lease, org, logo));
    }

    /** The filled template; package-visible so a test can read what goes into the PDF. */
    String html(NocRequest request, Lease lease, LandlordOrg org, String logo) {
        Unit unit = lease.getUnit();
        Property property = unit != null ? unit.getProperty() : null;
        Building building = unit != null ? unit.getBuilding() : null;
        Renter renter = lease.getRenter();
        String orgName = org != null && org.getName() != null && !org.getName().isBlank() ? org.getName() : "";
        String renterEn = renter != null && renter.getNameEn() != null ? renter.getNameEn() : "";
        String renterAr = renter != null && renter.getNameAr() != null && !renter.getNameAr().isBlank()
                ? renter.getNameAr() : renterEn;

        String buildingEn = building != null && building.getNameEn() != null ? building.getNameEn()
                : property != null && property.getNameEn() != null ? property.getNameEn() : "";
        String buildingAr = building != null && building.getNameAr() != null && !building.getNameAr().isBlank()
                ? building.getNameAr()
                : property != null && property.getNameAr() != null && !property.getNameAr().isBlank()
                ? property.getNameAr() : buildingEn;
        String propertyEn = property != null && property.getNameEn() != null ? property.getNameEn() : "";

        LocalDate end = lease.getOriginalEndDate() != null ? lease.getOriginalEndDate() : lease.getEndDate();
        NocReason reason = request.getReason() == null ? NocReason.NORMAL_VACATING : request.getReason();
        LocalDate issued = request.getIssuedOn() != null ? request.getIssuedOn() : LocalDate.now(clock);

        return template()
                .replace("{{ORG_LOGO}}", logo == null ? "" : logo)
                .replace("{{ORG_NAME}}", esc(orgName))
                .replace("{{ORG_ADDRESS}}", org != null && org.getAddress() != null ? esc(org.getAddress()) : "")
                .replace("{{ORG_TRN}}", org != null && org.getTrn() != null && !org.getTrn().isBlank()
                        ? "TRN: " + esc(org.getTrn()) : "")
                .replace("{{ORG_PHONE}}", org != null && org.getPhone() != null ? esc(org.getPhone()) : "")
                .replace("{{NOC_NUMBER}}", esc(request.getNocNumber()))
                .replace("{{ISSUE_DATE}}", DAY.format(issued))
                .replace("{{RENTER_NAME}}", esc(renterEn))
                .replace("{{RENTER_NAME_AR}}", esc(renterAr))
                .replace("{{PROPERTY}}", esc(propertyEn))
                .replace("{{BUILDING}}", esc(buildingEn))
                .replace("{{BUILDING_AR}}", esc(buildingAr))
                .replace("{{UNIT}}", unit != null ? esc(unit.getUnitNumber()) : "")
                .replace("{{CONTRACT_NUMBER}}", esc(ContractReceiptService.contractRef(lease)))
                .replace("{{PERIOD_FROM}}", lease.getStartDate() == null ? "—" : DAY.format(lease.getStartDate()))
                .replace("{{PERIOD_TO}}", end == null ? "—" : DAY.format(end))
                .replace("{{MOVE_OUT_LABEL}}", reason == NocReason.TERMINATION ? "Termination date" : "Move-out date")
                .replace("{{MOVE_OUT_LABEL_AR}}", reason == NocReason.TERMINATION ? "تاريخ الإنهاء" : "تاريخ الإخلاء")
                .replace("{{MOVE_OUT_DATE}}", request.getMoveOutDate() == null ? "—" : DAY.format(request.getMoveOutDate()))
                .replace("{{REASON}}", reasonEn(reason))
                .replace("{{REASON_AR}}", reasonAr(reason))
                .replace("{{CHECKED_BY}}", esc(request.getCheckedByName()))
                .replace("{{APPROVED_BY}}", esc(request.getApprovedByName()))
                .replace("{{GENERATED_AT}}", LocalDateTime.now(clock)
                        .format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm", Locale.ENGLISH)));
    }

    static String reasonEn(NocReason reason) {
        return switch (reason) {
            case NORMAL_VACATING -> "Vacating at the end of the contract";
            case TERMINATION -> "Termination of the contract";
            case OVERSTAY -> "Vacating after staying beyond the contract end";
        };
    }

    static String reasonAr(NocReason reason) {
        return switch (reason) {
            case NORMAL_VACATING -> "الإخلاء عند انتهاء العقد";
            case TERMINATION -> "إنهاء العقد";
            case OVERSTAY -> "الإخلاء بعد البقاء بعد انتهاء العقد";
        };
    }

    private static String template() {
        try {
            return new String(new ClassPathResource(TEMPLATE).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load the NOC template", e);
        }
    }

    private static String esc(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** A file name for the certificate: {@code NOC-26-7.pdf}. */
    public static String fileName(NocRequest request, UUID leaseId) {
        String n = request.getNocNumber() == null ? "NOC-" + leaseId.toString().substring(0, 8) : request.getNocNumber();
        return n.replaceAll("[^A-Za-z0-9-]", "-") + ".pdf";
    }
}
