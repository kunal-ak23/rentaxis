package com.datagami.rentaxis.core.service.cheque;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The bank details a cheque's MICR line prints, beside its number: the bank
 * <b>routing number</b> (UAE: 9 digits, the drawee bank and branch) and the
 * drawer's <b>account number</b> (changesets 208 and 210).
 *
 * <p>Client ask (7 Dec 2026): every cheque carries them, for reconciliation, and
 * staff cannot skip them. Per cheque, not per renter — a renter may pay from more
 * than one account. The rule, wherever a cheque row is typed or imported:</p>
 * <ul>
 *   <li>Only a PDC row carries them. Cash and transfer rows need none, and any
 *       sent with one are dropped ({@link #forMode}).</li>
 *   <li>Whatever is given must be well formed: the routing number exactly 9
 *       digits, the account number 6 to 23 digits. Spaces and hyphens are
 *       separators and are dropped; leading zeros are kept.</li>
 *   <li>They are <em>required</em> on the cheque details dialog, on both
 *       imports, and before a contract with cheque rows is posted
 *       ({@code LeasePostingService}). The draft grid saves without them (a
 *       schedule is cut before the cheques are in hand, and the scan that reads
 *       them off the paper opens from a saved grid), exactly as it saves a PDC
 *       without its number; the post is where both are enforced.</li>
 * </ul>
 *
 * <p>Cheques already stored without them are not retro-blocked: depositing,
 * clearing, bouncing or replacing one never asks for them.</p>
 *
 * <p>Owner ruling 14 Dec 2026: the cut-over contract import alone accepts a blank
 * RoutingNo / AccountNo, with a dry-run warning per row. Such a cheque is marked
 * ({@code Cheque.micrMissingAtImport}, changeset 220), posts without them, and is
 * refused at deposit until both are filled in on its details
 * ({@code Cheque.awaitsMicr}). An all-zero number is a placeholder, not a number,
 * and both imports refuse it ({@link #allZero}); so do the details dialog, the
 * bulk attach and every other {@link #check} / {@link #problems} caller.</p>
 */
public final class ChequeMicr {

    private ChequeMicr() {
    }

    private static final Pattern SEPARATORS = Pattern.compile("[\\s-]+");
    private static final Pattern ROUTING = Pattern.compile("\\d{9}");
    private static final Pattern ACCOUNT = Pattern.compile("\\d{6,23}");

    public static final int ACCOUNT_MIN = 6;
    public static final int ACCOUNT_MAX = 23;

    /** Spaces and hyphens dropped; blank is null. Anything else is kept for the format check to see. */
    public static String normalize(String raw) {
        if (raw == null) return null;
        String s = SEPARATORS.matcher(raw.trim()).replaceAll("");
        return s.isEmpty() ? null : s;
    }

    private static final Pattern ZEROS = Pattern.compile("0+");

    /** A value of nothing but zeros ("000000000"): a placeholder typed in place of the number. */
    public static boolean allZero(String raw) {
        String s = normalize(raw);
        return s != null && ZEROS.matcher(s).matches();
    }

    public static final String ROUTING_ALL_ZERO =
            "routing number is all zeros, a placeholder: enter the 9-digit bank and branch code printed on the cheque";
    public static final String ACCOUNT_ALL_ZERO =
            "account number is all zeros, a placeholder: enter the drawer's account number printed on the cheque";

    /**
     * The routing number's problem, or null when it is well formed or not given. An
     * all-zero value is a problem everywhere (PR #541 review): typed on the details
     * dialog or the bulk attach, it would otherwise release the deposit gate of a
     * cheque imported "routing/account missing".
     */
    public static String routingProblem(String raw) {
        String s = normalize(raw);
        if (s == null) return null;
        if (allZero(s)) return ROUTING_ALL_ZERO;
        if (ROUTING.matcher(s).matches()) return null;
        return "routing number must be exactly 9 digits (the bank and branch code on the cheque's MICR line)";
    }

    /** The account number's problem, or null when it is well formed or not given. All zeros is one. */
    public static String accountProblem(String raw) {
        String s = normalize(raw);
        if (s == null) return null;
        if (allZero(s)) return ACCOUNT_ALL_ZERO;
        if (ACCOUNT.matcher(s).matches()) return null;
        return "account number must be " + ACCOUNT_MIN + " to " + ACCOUNT_MAX
                + " digits (the drawer's account number on the cheque's MICR line)";
    }

    public static final String ROUTING_REQUIRED =
            "routing number is required (the 9-digit bank and branch code on the cheque's MICR line)";
    public static final String ACCOUNT_REQUIRED =
            "account number is required (the drawer's account number on the cheque's MICR line)";

    /**
     * Everything wrong with a cheque's pair, required or not. Empty when both are
     * present and well formed (required) or every given one is well formed (not required).
     */
    public static List<String> problems(String routingRaw, String accountRaw, boolean required) {
        List<String> out = new ArrayList<>(2);
        if (normalize(routingRaw) == null) {
            if (required) out.add(ROUTING_REQUIRED);
        } else {
            String p = routingProblem(routingRaw);
            if (p != null) out.add(p);
        }
        if (normalize(accountRaw) == null) {
            if (required) out.add(ACCOUNT_REQUIRED);
        } else {
            String p = accountProblem(accountRaw);
            if (p != null) out.add(p);
        }
        return out;
    }

    /** Refuses the first problem, prefixed with {@code where} ("Row 3: "). */
    public static void check(String where, String routingRaw, String accountRaw, boolean required) {
        List<String> p = problems(routingRaw, accountRaw, required);
        if (!p.isEmpty()) {
            throw new BusinessRuleViolationException((where == null ? "" : where) + String.join("; ", p));
        }
    }

    /** What a row of this mode stores: the normalised value on a PDC row, nothing on any other. */
    public static String forMode(ChequeMode mode, String raw) {
        return (mode == null || mode == ChequeMode.PDC) ? normalize(raw) : null;
    }

    /** Whether a cheque row of this mode carries (and so needs) the MICR fields. */
    public static boolean applies(ChequeMode mode) {
        return mode == null || mode == ChequeMode.PDC;
    }
}
