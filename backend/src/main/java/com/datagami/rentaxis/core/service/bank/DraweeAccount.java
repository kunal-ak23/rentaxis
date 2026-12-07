package com.datagami.rentaxis.core.service.bank;

import java.util.Locale;

/**
 * The drawee account number: the account a cheque is drawn on (the payer's account at
 * the drawee bank). The cheque carries it as the paper prints it; a statement line as
 * the bank prints it. Two of them are compared on their letters and digits only, so
 * {@code 0123-456789-001} and {@code 0123456789001} are one account; a masked statement
 * number ({@code XXXXXX6789}) is compared on the digits it shows, at least four of them.
 */
public final class DraweeAccount {

    private DraweeAccount() { }

    private static final java.util.regex.Pattern MASK = java.util.regex.Pattern.compile("^X+(?=\\d)");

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
        return x.equals(y) ? Verdict.SAME : Verdict.DIFFERENT;
    }

    /** The characters after the last mask character. */
    private static String visibleTail(String k) {
        int i = k.lastIndexOf('*');
        return i < 0 ? k : k.substring(i + 1);
    }
}
