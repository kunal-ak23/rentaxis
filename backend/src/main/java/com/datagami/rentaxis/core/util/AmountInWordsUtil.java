package com.datagami.rentaxis.core.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

public final class AmountInWordsUtil {

    private static final String[] BELOW_TWENTY = {
            "Zero", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine",
            "Ten", "Eleven", "Twelve", "Thirteen", "Fourteen", "Fifteen",
            "Sixteen", "Seventeen", "Eighteen", "Nineteen"
    };

    private static final String[] TENS = {
            "", "", "Twenty", "Thirty", "Forty", "Fifty",
            "Sixty", "Seventy", "Eighty", "Ninety"
    };

    private AmountInWordsUtil() {}

    public static String toEnglishWords(BigDecimal amount, String currencyCode) {
        if (amount == null) {
            throw new IllegalArgumentException("amount must not be null");
        }
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("amount must not be negative");
        }
        long whole = amount.setScale(0, RoundingMode.HALF_UP).longValueExact();
        String words = numberToWords(whole);
        return currencyCode + " " + words + " Only";
    }

    /**
     * The same words with the fils spelled out: {@code 30500.50} reads "AED Thirty
     * Thousand Five Hundred and Fifty Fils Only"; a whole amount reads as
     * {@link #toEnglishWords} does. Rounded to the fils first. For a document that
     * prints the figure with its fils next to the words (the contract receipt), so the
     * two never disagree; {@link #toEnglishWords} keeps rounding to the dirham for
     * its existing callers.
     */
    public static String toEnglishWordsWithFils(BigDecimal amount, String currencyCode) {
        if (amount == null) {
            throw new IllegalArgumentException("amount must not be null");
        }
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("amount must not be negative");
        }
        BigDecimal exact = amount.setScale(2, RoundingMode.HALF_UP);
        long whole = exact.setScale(0, RoundingMode.DOWN).longValueExact();
        int fils = exact.subtract(BigDecimal.valueOf(whole)).movePointRight(2).intValueExact();
        String words = numberToWords(whole);
        if (fils == 0) return currencyCode + " " + words + " Only";
        if (whole == 0) return currencyCode + " " + numberToWords(fils) + " Fils Only";
        return currencyCode + " " + words + " and " + numberToWords(fils) + " Fils Only";
    }

    // ------------------------------------------------------------------ Arabic

    private static final String[] AR_UNITS = {
            "", "واحد", "اثنان", "ثلاثة", "أربعة", "خمسة", "ستة", "سبعة", "ثمانية", "تسعة", "عشرة"
    };
    private static final String[] AR_TEENS = {
            "", "أحد عشر", "اثنا عشر", "ثلاثة عشر", "أربعة عشر", "خمسة عشر", "ستة عشر", "سبعة عشر",
            "ثمانية عشر", "تسعة عشر"
    };
    private static final String[] AR_TENS = {
            "", "", "عشرون", "ثلاثون", "أربعون", "خمسون", "ستون", "سبعون", "ثمانون", "تسعون"
    };
    private static final String[] AR_HUNDREDS = {
            "", "مائة", "مئتان", "ثلاثمائة", "أربعمائة", "خمسمائة", "ستمائة", "سبعمائة", "ثمانمائة", "تسعمائة"
    };

    /**
     * A counted masculine noun in its four forms: one (and the genitive after a round hundred, thousand or
     * million), two, three to ten, eleven to ninety-nine (accusative).
     */
    private record ArNoun(String one, String two, String few, String many) {
        /** The noun as it follows a count of {@code n} (n ≥ 3). */
        String after(long n) {
            int last = (int) (n % 100);
            if (last >= 3 && last <= 10) return few;
            if (last >= 11) return many;
            return one;
        }
    }

    private static final ArNoun AR_THOUSAND = new ArNoun("ألف", "ألفان", "آلاف", "ألفاً");
    private static final ArNoun AR_MILLION = new ArNoun("مليون", "مليونان", "ملايين", "مليوناً");
    private static final ArNoun AR_BILLION = new ArNoun("مليار", "ملياران", "مليارات", "ملياراً");
    private static final ArNoun AR_DIRHAM = new ArNoun("درهم إماراتي", "درهمان إماراتيان", "دراهم إماراتية",
            "درهماً إماراتياً");
    private static final ArNoun AR_FILS = new ArNoun("فلس", "فلسان", "فلوس", "فلساً");

    /**
     * The amount in Arabic words, dirhams and fils, as UAE financial documents write it: {@code 1234567.89} reads
     * "فقط مليون ومئتان وأربعة وثلاثون ألفاً وخمسمائة وسبعة وستون درهماً إماراتياً وتسعة وثمانون فلساً لا غير".
     * Rounded to the fils first; zero fils are left out. The counted noun follows Arabic number grammar: one and two
     * name the noun alone (درهم إماراتي واحد، درهمان إماراتيان), three to ten take the plural, eleven to
     * ninety-nine the accusative singular, and a round hundred, thousand or million the genitive singular (the dual
     * in construct: مئتا درهم، ألفا درهم).
     */
    public static String toArabicWordsWithFils(BigDecimal amount) {
        if (amount == null) {
            throw new IllegalArgumentException("amount must not be null");
        }
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("amount must not be negative");
        }
        BigDecimal exact = amount.setScale(2, RoundingMode.HALF_UP);
        long whole = exact.setScale(0, RoundingMode.DOWN).longValueExact();
        int fils = exact.subtract(BigDecimal.valueOf(whole)).movePointRight(2).intValueExact();
        String body;
        if (whole == 0 && fils == 0) body = "صفر " + AR_DIRHAM.one();
        else if (whole == 0) body = arCounted(fils, AR_FILS);
        else if (fils == 0) body = arCounted(whole, AR_DIRHAM);
        else body = arCounted(whole, AR_DIRHAM) + " و" + arCounted(fils, AR_FILS);
        return "فقط " + body + " لا غير";
    }

    /** {@code n} (≥ 1) with its counted noun: "درهم إماراتي واحد", "ثلاثة دراهم إماراتية", "ألفا درهم إماراتي". */
    private static String arCounted(long n, ArNoun noun) {
        if (n == 1) return noun.one() + " " + AR_UNITS[1];
        if (n == 2) return noun.two();
        return construct(arNumber(n)) + " " + noun.after(n);
    }

    /**
     * A number directly followed by its noun takes the construct form: a dual drops its nūn (مئتان → مئتا, ألفان →
     * ألفا) and an accusative scale word its tanwīn (ألفاً → ألف), as in "أحد عشر ألف درهم".
     */
    private static String construct(String words) {
        for (ArNoun scale : List.of(AR_THOUSAND, AR_MILLION, AR_BILLION)) {
            if (words.endsWith(scale.two())) return words.substring(0, words.length() - 1);
            if (words.endsWith(scale.many())) return words.substring(0, words.length() - 2);   // drop "اً"
        }
        if (words.endsWith(AR_HUNDREDS[2])) return words.substring(0, words.length() - 1);
        return words;
    }

    /** The number in Arabic words for a masculine counted noun, groups joined by "و". */
    private static String arNumber(long n) {
        List<String> groups = new ArrayList<>();
        arScale(groups, n / 1_000_000_000L, AR_BILLION);
        n %= 1_000_000_000L;
        arScale(groups, n / 1_000_000L, AR_MILLION);
        n %= 1_000_000L;
        arScale(groups, n / 1_000L, AR_THOUSAND);
        n %= 1_000L;
        if (n > 0) groups.add(arBelowThousand((int) n));
        return String.join(" و", groups);
    }

    private static void arScale(List<String> groups, long count, ArNoun scale) {
        if (count == 0) return;
        if (count == 1) groups.add(scale.one());
        else if (count == 2) groups.add(scale.two());
        else groups.add(construct(arBelowThousand((int) count)) + " " + scale.after(count));
    }

    private static String arBelowThousand(int n) {
        List<String> parts = new ArrayList<>();
        if (n >= 100) parts.add(AR_HUNDREDS[n / 100]);
        int rest = n % 100;
        if (rest >= 1 && rest <= 10) parts.add(AR_UNITS[rest]);
        else if (rest >= 11 && rest <= 19) parts.add(AR_TEENS[rest - 10]);
        else if (rest >= 20) {
            int unit = rest % 10;
            parts.add(unit == 0 ? AR_TENS[rest / 10] : AR_UNITS[unit] + " و" + AR_TENS[rest / 10]);
        }
        return String.join(" و", parts);
    }

    // ------------------------------------------------------------------ English

    private static String numberToWords(long n) {
        if (n == 0) return "Zero";
        StringBuilder sb = new StringBuilder();
        appendChunk(sb, n / 1_000_000_000L, "Billion");
        n %= 1_000_000_000L;
        appendChunk(sb, n / 1_000_000L, "Million");
        n %= 1_000_000L;
        appendChunk(sb, n / 1_000L, "Thousand");
        n %= 1_000L;
        appendBelowThousand(sb, (int) n);
        return sb.toString().trim();
    }

    private static void appendChunk(StringBuilder sb, long count, String unit) {
        if (count == 0) return;
        appendBelowThousand(sb, (int) count);
        sb.append(unit).append(' ');
    }

    private static void appendBelowThousand(StringBuilder sb, int n) {
        if (n == 0) return;
        if (n >= 100) {
            sb.append(BELOW_TWENTY[n / 100]).append(" Hundred ");
            n %= 100;
        }
        if (n >= 20) {
            sb.append(TENS[n / 10]).append(' ');
            n %= 10;
        }
        if (n > 0 && n < 20) {
            sb.append(BELOW_TWENTY[n]).append(' ');
        }
    }
}
