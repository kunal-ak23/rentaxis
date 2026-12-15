package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.aiformat.MappingPlan.DateOrder;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The deterministic half of the formatter: every value conversion a plan can ask for.
 * Pure functions, no model, no I/O.
 */
public final class ValueTransforms {

    private ValueTransforms() {
    }

    /** A converted value, or the reason it could not be converted (value then holds the original). */
    public record Result(String value, String problem) {
        static Result ok(String v) {
            return new Result(v, null);
        }

        static Result fail(String original, String problem) {
            return new Result(original, problem);
        }

        public boolean ok() {
            return problem == null;
        }
    }

    // ---------------------------------------------------------------- digits

    /** Arabic-Indic (٠-٩) and Eastern Arabic-Indic (۰-۹) digits and separators to ASCII. */
    public static String asciiDigits(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (char ch : s.toCharArray()) {
            if (ch >= '٠' && ch <= '٩') sb.append((char) ('0' + (ch - '٠')));
            else if (ch >= '۰' && ch <= '۹') sb.append((char) ('0' + (ch - '۰')));
            else if (ch == '٫') sb.append('.');   // Arabic decimal separator
            else if (ch == '٬') sb.append(',');   // Arabic thousands separator
            else sb.append(ch);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- split

    /**
     * Part {@code part} (1-based; negative counts from the end) of {@code value} split on
     * the literal {@code on}, each part trimmed. Empty {@code on} or part 0 returns the
     * value unchanged. A part that does not exist is a problem.
     */
    public static Result split(String value, String on, int part) {
        if (on == null || on.isEmpty() || part == 0) return Result.ok(value);
        if (value.isEmpty()) return Result.ok("");
        String[] parts = value.split(Pattern.quote(on), -1);
        List<String> kept = new ArrayList<>();
        for (String p : parts) if (!p.isBlank()) kept.add(p.trim());
        int idx = part > 0 ? part - 1 : kept.size() + part;
        if (kept.size() < 2 || idx < 0 || idx >= kept.size()) {
            return Result.fail(value, "could not split \"" + value + "\" on \"" + on + "\"");
        }
        return Result.ok(kept.get(idx));
    }

    // ---------------------------------------------------------------- dates

    private static final Pattern ISO = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[T ].*)?");
    private static final Pattern TOKENS = Pattern.compile("[A-Za-z\\u0600-\\u06FF]+|\\d+");
    private static final Map<String, Integer> MONTHS = Map.ofEntries(
            Map.entry("jan", 1), Map.entry("feb", 2), Map.entry("mar", 3), Map.entry("apr", 4),
            Map.entry("may", 5), Map.entry("jun", 6), Map.entry("jul", 7), Map.entry("aug", 8),
            Map.entry("sep", 9), Map.entry("oct", 10), Map.entry("nov", 11), Map.entry("dec", 12));

    /**
     * A date in ISO form. Accepts ISO already, Excel serial numbers, numeric dates in the
     * given order with 2- or 4-digit years, and month names (12-Jan-2026, Jan 12 2026).
     * With {@link DateOrder#AUTO} an unambiguous value decides itself (31/12 can only be
     * day-first); an ambiguous one is read day-first (the UAE convention) and reported.
     */
    public static Result date(String raw, DateOrder order) {
        String v = asciiDigits(raw == null ? "" : raw).trim();
        if (v.isEmpty()) return Result.ok("");
        Matcher iso = ISO.matcher(v);
        if (iso.matches()) {
            return build(v, Integer.parseInt(iso.group(1)), Integer.parseInt(iso.group(2)),
                    Integer.parseInt(iso.group(3)), null);
        }
        if (v.matches("\\d{5}(\\.\\d+)?")) {
            double serial = Double.parseDouble(v);
            if (serial > 20000 && serial < 80000) {
                LocalDate d = LocalDate.of(1899, 12, 30).plusDays((long) serial);
                return Result.ok(d.toString());
            }
        }
        List<String> tokens = new ArrayList<>();
        Matcher m = TOKENS.matcher(v);
        while (m.find()) tokens.add(m.group());
        // Keep numbers and month names; weekday names and the like fall away.
        Integer monthByName = null;
        List<String> numToks = new ArrayList<>();
        for (String t : tokens) {
            if (Character.isDigit(t.charAt(0))) {
                if (t.length() > 4) return Result.fail(raw, "unreadable date \"" + raw + "\"");
                numToks.add(t);
            } else if (t.length() >= 3 && monthByName == null) {
                monthByName = MONTHS.get(t.substring(0, 3).toLowerCase(Locale.ROOT));
            }
        }
        if (monthByName != null) {
            if (numToks.size() < 2) return Result.fail(raw, "unreadable date \"" + raw + "\"");
            // "12 Jan 2026", "Jan 12, 2026" or "2026 Jan 12": the 4-digit (or > 31) number is the year.
            String t0 = numToks.get(0), t1 = numToks.get(1);
            boolean firstIsYear = t0.length() == 4 || Integer.parseInt(t0) > 31;
            String yTok = firstIsYear ? t0 : t1;
            int day = Integer.parseInt(firstIsYear ? t1 : t0);
            return build(raw, fullYear(Integer.parseInt(yTok), yTok), monthByName, day, null);
        }
        if (numToks.size() < 3) return Result.fail(raw, "unreadable date \"" + raw + "\"");
        String yTok0 = numToks.get(0), yTok2 = numToks.get(2);
        int a = Integer.parseInt(yTok0), b = Integer.parseInt(numToks.get(1)), c = Integer.parseInt(yTok2);
        DateOrder o = order == null ? DateOrder.AUTO : order;
        String ambiguity = null;
        if (yTok0.length() == 4) o = DateOrder.YMD;
        if (o == DateOrder.AUTO) {
            if (a > 12 && b <= 12) o = DateOrder.DMY;
            else if (b > 12 && a <= 12) o = DateOrder.MDY;
            else {
                o = DateOrder.DMY;
                if (a != b) ambiguity = "read \"" + raw + "\" as day/month/year";
            }
        }
        return switch (o) {
            case YMD -> build(raw, fullYear(a, yTok0), b, c, ambiguity);
            case MDY -> build(raw, fullYear(c, yTok2), a, b, ambiguity);
            default -> build(raw, fullYear(c, yTok2), b, a, ambiguity);
        };
    }

    /** How the formatter writes a date it read: the importer's first-named, day-first form. */
    private static final java.time.format.DateTimeFormatter DAY_MONTH_YEAR =
            java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.ROOT);

    /**
     * {@link #date}, written DD/MM/YYYY for a template date column. A date that was read
     * (an ambiguous one too, still with its note) is rewritten; one that could not be read
     * keeps the text it had, so the importer's validator reports it as the user typed it.
     */
    public static Result templateDate(String raw, DateOrder order) {
        Result r = date(raw, order);
        if (r.value().isEmpty()) return r;
        if (!r.ok() && (r.value().equals(raw) || r.value().equals(asciiDigits(raw).trim()))) return r;
        try {
            return new Result(LocalDate.parse(r.value()).format(DAY_MONTH_YEAR), r.problem());
        } catch (java.time.format.DateTimeParseException e) {
            return r;
        }
    }

    private static int fullYear(int y, String token) {
        if (token != null && token.length() <= 2 && y < 100) return 2000 + y;
        return y;
    }

    private static Result build(String raw, int y, int mo, int d, String ambiguity) {
        try {
            if (y < 1950 || y > 2100) return Result.fail(raw, "date \"" + raw + "\" has an unlikely year");
            LocalDate date = LocalDate.of(y, mo, d);
            return ambiguity == null ? Result.ok(date.toString()) : new Result(date.toString(), ambiguity);
        } catch (DateTimeException e) {
            return Result.fail(raw, "\"" + raw + "\" is not a real date");
        }
    }

    // ---------------------------------------------------------------- numbers

    private static final Pattern NOISE = Pattern.compile(
            "(?i)aed|dhs?\\.?|dirhams?|درهم|د\\.إ|[\\s\\u00A0'’]");

    /** Digits before the decimal point an amount may have: a trillion dirhams is already a typo. */
    static final int MAX_INTEGER_DIGITS = 15;
    /** Decimal places an amount may have. */
    static final int MAX_SCALE = 20;

    private static final Pattern AMBIGUOUS_COMMA = Pattern.compile("\\d,\\d{1,2}");

    /**
     * A plain decimal: currency words, spaces and thousands separators removed.
     *
     * <p>Exponent notation ({@code 1E999999999}) is refused outright: printing it plainly
     * would allocate a billion digits, and no rent roll writes amounts that way. Anything
     * with more than {@value #MAX_INTEGER_DIGITS} integer digits or {@value #MAX_SCALE}
     * decimals is refused too, before it is printed. A lone comma followed by one or two
     * digits ({@code 1,50}) could be a decimal comma or a typo for 1,500, so it is left for
     * the user rather than guessed.</p>
     */
    public static Result amount(String raw) {
        String v = NOISE.matcher(asciiDigits(raw == null ? "" : raw)).replaceAll("");
        if (v.isEmpty() || v.equals("-")) return Result.ok("");
        if (v.indexOf('e') >= 0 || v.indexOf('E') >= 0) return Result.fail(raw, "\"" + raw + "\" is not an amount");
        boolean negative = v.startsWith("(") && v.endsWith(")");
        if (negative) v = v.substring(1, v.length() - 1);
        // "1.234,56" (European) vs "1,234.56": the last separator is the decimal one when 1-2 digits follow it.
        int lastDot = v.lastIndexOf('.'), lastComma = v.lastIndexOf(',');
        int afterComma = v.length() - lastComma - 1;
        if (lastComma > lastDot && afterComma >= 1 && afterComma <= 2) {
            if (lastDot < 0 && AMBIGUOUS_COMMA.matcher(v.substring(Math.max(0, lastComma - 1))).matches()) {
                return Result.fail(raw, "\"" + raw + "\" is ambiguous: a decimal comma or a thousands separator?");
            }
            if (lastDot >= 0) {
                v = v.replace(".", "").replace(',', '.');
            } else {
                v = v.replace(",", "");
            }
        } else {
            v = v.replace(",", "");
        }
        try {
            BigDecimal n = new BigDecimal(v);
            if (negative) n = n.negate();
            n = n.stripTrailingZeros();
            // Checked before toPlainString, which is what would allocate.
            if (n.precision() - n.scale() > MAX_INTEGER_DIGITS || Math.abs(n.scale()) > MAX_SCALE) {
                return Result.fail(raw, "\"" + raw + "\" is too large or too precise to be an amount");
            }
            return Result.ok(n.toPlainString());
        } catch (NumberFormatException e) {
            return Result.fail(raw, "\"" + raw + "\" is not an amount");
        }
    }

    public static Result integer(String raw) {
        Result a = amount(raw);
        if (!a.ok() || a.value().isEmpty()) return a.ok() ? a : Result.fail(raw, "\"" + raw + "\" is not a whole number");
        try {
            return Result.ok(new BigDecimal(a.value()).toBigIntegerExact().toString());
        } catch (ArithmeticException e) {
            return Result.fail(raw, "\"" + raw + "\" is not a whole number");
        }
    }

    // ---------------------------------------------------------------- text

    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    public static Result email(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("mailto:")) v = v.substring(7);
        if (v.isEmpty()) return Result.ok("");
        return EMAIL.matcher(v).matches() ? Result.ok(v) : Result.fail(raw, "\"" + raw + "\" is not an email address");
    }

    /** Digits made ASCII, spaces/dashes/brackets dropped, a leading + or 00 kept as +. The importer judges the rest. */
    public static Result phone(String raw) {
        String v = asciiDigits(raw == null ? "" : raw).trim();
        if (v.isEmpty()) return Result.ok("");
        boolean plus = v.startsWith("+") || v.startsWith("00");
        String digits = v.replaceAll("\\D", "");
        if (v.startsWith("00")) digits = digits.substring(2);
        if (digits.length() < 6) return Result.fail(raw, "\"" + raw + "\" does not look like a phone number");
        return Result.ok(plus ? "+" + digits : digits);
    }

    public static Result bool(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) return Result.ok("");
        return switch (v) {
            case "true", "yes", "y", "1", "نعم", "x", "✓" -> Result.ok("TRUE");
            case "false", "no", "n", "0", "لا" -> Result.ok("FALSE");
            default -> Result.fail(raw, "\"" + raw + "\" is not yes or no");
        };
    }

    /**
     * The allowed value this one means: an exact match, else the same letters ignoring
     * case, spaces, dashes and underscores ("bank transfer" → BANK_TRANSFER). Empty when none.
     */
    public static Optional<String> canonical(String value, List<String> allowed) {
        if (value == null || value.isBlank()) return Optional.empty();
        for (String a : allowed) if (a.equals(value)) return Optional.of(a);
        String key = squash(value);
        for (String a : allowed) if (squash(a).equals(key)) return Optional.of(a);
        return Optional.empty();
    }

    private static String squash(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-./]", "");
    }
}
