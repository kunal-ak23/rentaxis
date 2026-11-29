package com.datagami.rentaxis.core.service.report.tenantledger;

import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantStatementQueries.LineRow;

import java.time.LocalDate;
import java.util.Objects;

/** The per-row rules of the Tenant Ledger's "by tenant" layout; each answers one printed cell, or {@code null}. */
public final class TenantStatementRules {

    private TenantStatementRules() {
    }

    /**
     * Particular: what the row is. A reversal reads as its entry ("Reversal of PDR-26/3: …"); any other row as the
     * line's own narration (the charge's name, "Parking Fee", "Cooling Charges", or the cheque's narration), else the
     * entry's, else the counter-account's name. A cheque row adds what happened to the cheque: bounced (on its
     * return entry), replaced by another cheque, cancelled, returned, moved to another contract, or the cheque it
     * replaces.
     */
    public static String particular(LineRow r, ReportLabels.Bound labels, boolean ar) {
        String base;
        if (r.reversalOfId() != null && !blank(r.entryNarration())) {
            base = r.entryNarration().strip();
        } else if (!blank(r.lineNarration())) {
            base = r.lineNarration().strip();
        } else if (!blank(r.entryNarration())) {
            base = r.entryNarration().strip();
        } else if (!blank(r.contraName()) || !blank(r.contraNameAr())) {
            base = TenantLedgerRules.pick(ar, r.contraName(), r.contraNameAr());
        } else {
            base = null;
        }
        String note = chequeNote(r, labels);
        if (note == null) {
            return base;
        }
        return base == null ? note : base + " - " + note;
    }

    /** What happened to the row's cheque, or {@code null}. */
    static String chequeNote(LineRow r, ReportLabels.Bound labels) {
        if (r.chequeId() == null) {
            return null;
        }
        String number = chequeName(r.chequeNumber(), r.chequeSeq());
        if (r.entryId() != null && r.entryId().equals(r.cbrJournalId())) {
            return labels.get("tenantStatement.chequeBounced", number);
        }
        String status = Objects.toString(r.chequeStatus(), "");
        return switch (status) {
            case "REPLACED" -> blank(r.replacedByNumber())
                    ? labels.get("tenantStatement.chequeReplaced", number)
                    : labels.get("tenantStatement.chequeReplacedBy", number, r.replacedByNumber().strip());
            case "CANCELLED" -> labels.get("tenantStatement.chequeCancelled", number);
            case "RETURNED" -> labels.get("tenantStatement.chequeReturned", number);
            case "TRANSFERRED" -> labels.get("tenantStatement.chequeTransferred", number);
            default -> !blank(r.replacesNumber()) && r.entryId() != null && r.entryId().equals(r.pdrJournalId())
                    ? labels.get("tenantStatement.chequeReplaces", r.replacesNumber().strip())
                    : null;
        };
    }

    /** The cheque's number, else its row ({@code #3}). */
    static String chequeName(String number, Integer seq) {
        if (!blank(number)) {
            return number.strip();
        }
        return seq == null ? "" : "#" + seq;
    }

    /** Unit: the unit number, with its building's code when it has one ("101 (TWR)"). */
    public static String unit(String unitNumber, String propertyCode) {
        if (blank(unitNumber)) {
            return null;
        }
        return blank(propertyCode) ? unitNumber.strip() : unitNumber.strip() + " (" + propertyCode.strip() + ")";
    }

    /**
     * Cleared Date: the day the cheque cleared, when that was on or before {@code to}, printed only on the
     * registration the clearing settled: not on a reversal, a bounce or another line of the cheque, and not on a
     * registration reversed on or before that day (a lowered amount's first registration).
     */
    public static LocalDate clearedDate(LineRow r, LocalDate to) {
        LocalDate cleared = r.clearedAt();
        if (r.chequeId() == null || !r.registration() || cleared == null || cleared.isAfter(to)) {
            return null;
        }
        return r.reversedOn() != null && !r.reversedOn().isAfter(cleared) ? null : cleared;
    }

    /** Posted by: the user who posted the entry, else "System" (a scheduled run or an import). */
    public static String postedBy(String name, ReportLabels.Bound labels) {
        return blank(name) ? labels.get("tenantStatement.system") : name.strip();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
