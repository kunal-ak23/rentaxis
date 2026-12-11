package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.service.lease.LeaseVat;
import com.datagami.rentaxis.core.util.AmountInWordsUtil;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import org.springframework.web.util.HtmlUtils;

import java.math.BigDecimal;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The separate parking contract (client answers #4, #6, #8, 11 Dec 2026): one per
 * additional bay a contract rents ({@code ADDITIONAL_PARKING_FEE} lines naming a bay),
 * in line order, numbered from the tenancy contract: "12-P1", "12-P2". The free bays
 * attached to the unit print on the tenancy (DLD) contract instead.
 *
 * <p>Templating only; {@link ContractGenerationService} supplies the letterhead, the
 * formatters and the PDF renderer, and stores the result.</p>
 */
final class ParkingContracts {

    private ParkingContracts() { }

    /** One rendered parking contract: its number ("12-P1"), its bay, and its HTML. */
    record Rendered(String number, String bay, String html) {
        /** The lease document's reference: "12-P1 · B-07". */
        String reference() {
            return number + " · " + bay;
        }
    }

    /** The lines that rent an additional bay, in the order they were entered. */
    static List<LeaseLine> bayLines(List<LeaseLine> lines) {
        List<LeaseLine> out = new ArrayList<>();
        for (LeaseLine l : lines) if (l.getParkingSpot() != null) out.add(l);
        return out;
    }

    /** "12-P1": the tenancy contract's number, then P and the bay's position (format assumed, see the PR). */
    static String number(String contractNumber, int position) {
        return contractNumber + "-P" + position;
    }

    /**
     * @param letterhead the values every page shares: LANDLORD_* (already escaped or
     *                   pre-built HTML), AGREEMENT_DATE, PRINT_DATETIME
     */
    static List<Rendered> render(ContractGenerationService cgs, String template, Lease lease, List<LeaseLine> lines,
                                 String contractNumber, Map<String, String> letterhead) {
        List<Rendered> out = new ArrayList<>();
        Unit unit = lease.getUnit();
        Property property = unit.getProperty();
        Renter renter = lease.getRenter();
        int position = 0;
        for (LeaseLine line : bayLines(lines)) {
            position++;
            ParkingSpot bay = line.getParkingSpot();
            String number = number(contractNumber, position);
            BigDecimal fee = nz(line.getNetAmount());
            BigDecimal vat = LeaseVat.vatOf(line);
            BigDecimal total = fee.add(vat);
            long days = line.getPeriodStart() == null || line.getPeriodEnd() == null ? 0
                    : ChronoUnit.DAYS.between(line.getPeriodStart(), line.getPeriodEnd()) + 1;

            Map<String, String> v = new HashMap<>(letterhead);
            v.put("PARKING_CONTRACT_NUMBER", esc(number));
            v.put("CONTRACT_NUMBER", esc(contractNumber));
            v.put("TENANCY_START", cgs.formatDate(lease.getStartDate()));
            v.put("TENANCY_END", cgs.formatDate(lease.getEndDate()));
            v.put("TENANT_NAME", esc(renter.getNameEn()));
            v.put("TENANT_NAME_AR", esc(blank(renter.getNameAr()) ? renter.getNameEn() : renter.getNameAr()));
            v.put("TENANT_PHONE", esc(renter.getPhone()));
            v.put("TENANT_EMAIL", esc(renter.getEmail()));
            String building = unit.getBuilding() != null && !blank(unit.getBuilding().getNameEn())
                    ? unit.getBuilding().getNameEn() : property.getNameEn();
            v.put("BUILDING_NAME", esc(building));
            v.put("BUILDING_NAME_AR", esc(blank(property.getNameAr()) ? building : property.getNameAr()));
            v.put("FLAT_NUMBER", esc(unit.getUnitNumber()));
            v.put("BAY_NUMBER", esc(bay.getSpotNumber()));
            v.put("BAY_LEVEL", blank(bay.getLevel()) ? "&#160;" : esc(bay.getLevel()));
            v.put("VEHICLE_PLATE", blank(bay.getVehiclePlate()) ? "&#160;" : esc(bay.getVehiclePlate()));
            v.put("START_DATE", cgs.formatDate(line.getPeriodStart()));
            v.put("END_DATE", cgs.formatDate(line.getPeriodEnd()));
            v.put("DAYS", String.valueOf(days));
            v.put("DAYS_AR", esc(ContractGenerationService.daysAr(days)));
            v.put("FEE", cgs.formatAmount(fee));
            v.put("VAT_PCT", vat.signum() > 0 ? "5%" : "0%");
            v.put("VAT_AMOUNT", cgs.formatAmount(vat));
            v.put("TOTAL", cgs.formatAmount(total));
            v.put("AMOUNT_IN_WORDS", esc(AmountInWordsUtil.toEnglishWordsWithFils(total, "AED")));
            out.add(new Rendered(number, bay.getSpotNumber(), ContractGenerationService.substituteAll(template, v)));
        }
        return out;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String esc(String s) {
        return s == null ? "" : HtmlUtils.htmlEscape(s, "UTF-8");
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
