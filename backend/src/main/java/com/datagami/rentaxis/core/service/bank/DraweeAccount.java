package com.datagami.rentaxis.core.service.bank;

import java.util.Locale;

/**
 * The drawee account number: the account a cheque is drawn on (the payer's account at
 * the drawee bank). The cheque carries it as the paper prints it; a statement line as
 * the bank prints it. Two of them are compared on their letters and digits only, so
 * {@code 0123-456789-001} and {@code 0123456789001} are one account; a masked statement
 * number ({@code XXXXXX6789}) is compared on the digits it shows, at least four of them.
 * A UAE IBAN ({@code AE}, two check digits, the three-digit bank code, then the account
 * number zero-padded to sixteen digits) on one side and a plain account number on the
 * other are compared on that sixteen-digit account part, so {@code AE41 0330 0000 0011
 * 1222 333} and {@code 0111222333} are one account: exactly what two plain numbers would
 * say, no looser (and only when the IBAN's check digits hold). Anything else that does not read the same (an IBAN of another country,
 * a number masked in the middle with X) is DIFFERENT: a pair missed, never a wrong one.
 */
public final class DraweeAccount {

    private DraweeAccount() { }

    private static final java.util.regex.Pattern MASK = java.util.regex.Pattern.compile("^X+(?=\\d)");
    /** A UAE IBAN as {@link #key} leaves it: AE, 2 check digits, 3-digit bank code, 16-digit account number. */
    private static final java.util.regex.Pattern UAE_IBAN = java.util.regex.Pattern.compile("^AE\\d{5}(\\d{16})$");
    private static final java.util.regex.Pattern DIGITS = java.util.regex.Pattern.compile("^\\d+$");

    /** What a comparison can say: the same account, two different ones, or nothing (one side unknown). */
    public enum Verdict { SAME, DIFFERENT, UNKNOWN }

    /** As stored: trimmed, inner runs of spaces made one, at most 50 characters; blank is null. */
    public static String clean(String raw) {
        if (raw == null) return null;
        String s = raw.trim().replaceAll("\\s+", " ");
        if (s.isEmpty()) return null;
        return s.length() > 50 ? s.substring(0, 50) : s;
    }

    /** Letters and digits only, upper case, leading zeros dropped; mask characters (X, *) kept as {@code *}. */
    static String key(String raw) {
        if (raw == null) return null;
        String s = raw.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9*]", "");
        // A run of X before the digits is a mask, not part of the number.
        java.util.regex.Matcher m = MASK.matcher(s);
        if (m.find()) s = "*".repeat(m.end()) + s.substring(m.end());
        s = s.replaceFirst("^0+(?=.)", "");
        return s.isEmpty() ? null : s;
    }

    public static Verdict compare(String a, String b) {
        String x = key(a), y = key(b);
        if (x == null || y == null) return Verdict.UNKNOWN;
        boolean maskedX = x.contains("*"), maskedY = y.contains("*");
        if (maskedX || maskedY) {
            String vx = visibleTail(x), vy = visibleTail(y);
            String shorter = vx.length() <= vy.length() ? vx : vy;
            String longer = shorter == vx ? vy : vx;
            if (shorter.length() < 4) return Verdict.UNKNOWN;
            return longer.endsWith(shorter) ? Verdict.SAME : Verdict.DIFFERENT;
        }
        if (x.equals(y)) return Verdict.SAME;
        // A UAE IBAN against a plain number: its account part, leading zeros dropped as key() does.
        String ix = ibanAccount(x), iy = ibanAccount(y);
        if (ix != null && iy == null && DIGITS.matcher(y).matches()) return ix.equals(y) ? Verdict.SAME : Verdict.DIFFERENT;
        if (iy != null && ix == null && DIGITS.matcher(x).matches()) return iy.equals(x) ? Verdict.SAME : Verdict.DIFFERENT;
        return Verdict.DIFFERENT;
    }

    /**
     * The account number inside a UAE IBAN key, leading zeros dropped; null if it is not
     * one, including one whose check digits fail (ISO 13616 mod 97), so a misread is never
     * taken for an account.
     */
    static String ibanAccount(String k) {
        java.util.regex.Matcher m = UAE_IBAN.matcher(k);
        if (!m.matches()) return null;
        // Moved to the end, A = 10, E = 14; the remainder of a valid IBAN is 1.
        String n = k.substring(4) + "1014" + k.substring(2, 4);
        int r = 0;
        for (int i = 0; i < n.length(); i++) r = (r * 10 + (n.charAt(i) - '0')) % 97;
        if (r != 1) return null;
        return m.group(1).replaceFirst("^0+(?=.)", "");
    }

    /** The characters after the last mask character. */
    private static String visibleTail(String k) {
        int i = k.lastIndexOf('*');
        return i < 0 ? k : k.substring(i + 1);
    }
}
