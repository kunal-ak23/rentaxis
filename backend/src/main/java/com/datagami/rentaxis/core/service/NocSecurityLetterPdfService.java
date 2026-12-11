package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.NocRequest;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

/**
 * The move-out letter to the building's security team, a second PDF from an approved NOC
 * request (the certificate stays as it is). Like the certificate, <b>the wording lives in
 * one file</b>, {@code templates/noc-security-letter-template.html}, English and Arabic side
 * by side; this class only fills its {@code {{PLACEHOLDERS}}}. The letterhead and footer are
 * the organisation's own settings, never a hard-coded name.
 *
 * <p>The letter is rendered on demand from the request, not stored: only its reference
 * number is kept (on the request), so a re-download shows the same number.</p>
 */
@Service
@Slf4j
public class NocSecurityLetterPdfService {

    static final String TEMPLATE = "templates/noc-security-letter-template.html";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd-MM-yyyy", Locale.ENGLISH);

    private final RentReceiptService receipts;
    private final Clock clock;

    public NocSecurityLetterPdfService(RentReceiptService receipts, Clock clock) {
        this.receipts = receipts;
        this.clock = clock;
    }

    /** The letter's bytes. The logo is left off, not the letter, when it cannot be read. */
    public byte[] render(NocRequest request, Lease lease, LandlordOrg org) {
        String logo = "";
        try {
            logo = receipts.logoImg(org, lease.getTenantId());
        } catch (RuntimeException e) {
            log.warn("NOC security letter {}: logo left off ({})", request.getSecurityLetterRef(), e.getMessage());
        }
        return receipts.renderPdf(html(request, lease, org, logo));
    }

    /** The filled template; package-visible so a test can read what goes into the PDF. */
    String html(NocRequest request, Lease lease, LandlordOrg org, String logo) {
        Unit unit = lease.getUnit();
        Property property = unit != null ? unit.getProperty() : null;
        Building building = unit != null ? unit.getBuilding() : null;
        Renter renter = lease.getRenter();
        String renterEn = renter != null && renter.getNameEn() != null ? renter.getNameEn() : "";
        String renterAr = renter != null && renter.getNameAr() != null && !renter.getNameAr().isBlank()
                ? renter.getNameAr() : renterEn;
        String buildingEn = building != null && building.getNameEn() != null ? building.getNameEn()
                : property != null && property.getNameEn() != null ? property.getNameEn() : "";
        String buildingAr = building != null && building.getNameAr() != null && !building.getNameAr().isBlank()
                ? building.getNameAr()
                : property != null && property.getNameAr() != null && !property.getNameAr().isBlank()
                ? property.getNameAr() : buildingEn;

        String phone = org != null && org.getPhone() != null && !org.getPhone().isBlank() ? "Tel: " + esc(org.getPhone()) : "";

        return template()
                .replace("{{ORG_LOGO}}", logo == null ? "" : logo)
                .replace("{{ORG_NAME}}", esc(org != null ? org.getName() : null))
                .replace("{{ORG_ADDRESS}}", org != null ? esc(org.getAddress()) : "")
                .replace("{{ORG_CONTACT}}", phone)
                .replace("{{LETTER_REF}}", esc(request.getSecurityLetterRef()))
                .replace("{{LETTER_DATE}}", request.getSecurityLetterIssuedOn() == null ? "—" : DAY.format(request.getSecurityLetterIssuedOn()))
                .replace("{{RENTER_NAME}}", esc(renterEn))
                .replace("{{RENTER_NAME_AR}}", esc(renterAr))
                .replace("{{BUILDING}}", esc(buildingEn))
                .replace("{{BUILDING_AR}}", esc(buildingAr))
                .replace("{{UNIT}}", unit != null ? esc(unit.getUnitNumber()) : "")
                .replace("{{MOVE_OUT_DATE}}", request.getMoveOutDate() == null ? "—" : DAY.format(request.getMoveOutDate()))
                // Approval passed the zero-balance gate, so the box is always ticked (drawn filled: the PDF fonts have no tick glyph).
                .replace("{{PAYMENTS_BOX}}", "<span class=\"tick\"></span>")
                .replace("{{CHECKED_BY}}", esc(request.getCheckedByName()))
                .replace("{{CHECKED_ON}}", day(request.getCheckedAt()))
                .replace("{{APPROVED_BY}}", esc(request.getApprovedByName()))
                .replace("{{APPROVED_ON}}", day(request.getApprovedAt()));
    }

    private String day(Instant at) {
        return at == null ? "—" : DAY.format(LocalDate.ofInstant(at, clock.getZone()));
    }

    private static String template() {
        try {
            return new String(new ClassPathResource(TEMPLATE).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load the NOC security letter template", e);
        }
    }

    private static String esc(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** A file name for the letter: {@code NOC-security-letter-2026-12-009.pdf}. */
    public static String fileName(NocRequest request, UUID leaseId) {
        String ref = request.getSecurityLetterRef() == null ? leaseId.toString().substring(0, 8) : request.getSecurityLetterRef();
        return "NOC-security-letter-" + ref.replaceAll("[^A-Za-z0-9-]", "-") + ".pdf";
    }
}
