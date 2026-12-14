package com.datagami.rentaxis.core.util;

import java.math.BigInteger;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The floor a unit sits on, read from its number the way the web's unit board
 * (which the portfolio dashboard replaced) read it: "07-01" is "7", "M-1501" is "15", "302" is "3", "B1204" is "12". A number with no floor in it
 * gives "". There is no floor column; the number is where the client keeps it.
 *
 * <p>A numeric floor carries no leading zeros, so "07-01" and "702" are both on floor
 * "7" (one option in the filter, and the filter finds both). A floor with letters in it
 * ("G", "M", "B1") is kept as written.</p>
 */
public final class UnitFloors {

    private static final Pattern SEPARATED = Pattern.compile("^([^\\s\\-/_.]+)[\\s\\-/_.]+(.+)$");
    private static final Pattern LEADING_DIGITS = Pattern.compile("^(\\d+)");
    private static final Pattern LETTERS = Pattern.compile("^[A-Za-z]+$");
    private static final Pattern LETTERS_THEN_DIGITS = Pattern.compile("^[A-Za-z]*(\\d{3,})[A-Za-z]?$");

    private UnitFloors() {
    }

    public static String floorOf(String unitNumber) {
        String n = unitNumber == null ? "" : unitNumber.trim();
        Matcher sep = SEPARATED.matcher(n);
        if (sep.matches()) {
            String head = sep.group(1);
            Matcher digits = LEADING_DIGITS.matcher(sep.group(2));
            String restDigits = digits.find() ? digits.group(1) : "";
            if (LETTERS.matcher(head).matches() && restDigits.length() >= 3) {
                return number(restDigits.substring(0, restDigits.length() - 2));
            }
            return head.chars().allMatch(Character::isDigit) ? number(head) : head;
        }
        Matcher m = LETTERS_THEN_DIGITS.matcher(n);
        if (m.matches()) {
            String d = m.group(1);
            return number(d.substring(0, d.length() - 2));
        }
        return "";
    }

    private static String number(String digits) {
        return new BigInteger(digits).toString();
    }

    /** Floors in building order: numbers numerically, then the rest naturally, no floor last. */
    public static final Comparator<String> FLOOR_ORDER = (a, b) -> {
        if (a.isEmpty() || b.isEmpty()) {
            return a.isEmpty() == b.isEmpty() ? 0 : a.isEmpty() ? 1 : -1;
        }
        boolean na = a.chars().allMatch(Character::isDigit);
        boolean nb = b.chars().allMatch(Character::isDigit);
        int c = na && nb ? new BigInteger(a).compareTo(new BigInteger(b)) : natural(a, b);
        // Equal by value but written differently ("B01", "B1"): still two floors, never one.
        return c != 0 ? c : a.compareTo(b);
    };

    /** "A-2" before "A-10": runs of digits compare as numbers, the rest case-insensitively. */
    public static int natural(String a, String b) {
        String x = a == null ? "" : a;
        String y = b == null ? "" : b;
        int i = 0;
        int j = 0;
        while (i < x.length() && j < y.length()) {
            char cx = x.charAt(i);
            char cy = y.charAt(j);
            if (Character.isDigit(cx) && Character.isDigit(cy)) {
                int si = i;
                int sj = j;
                while (i < x.length() && Character.isDigit(x.charAt(i))) i++;
                while (j < y.length() && Character.isDigit(y.charAt(j))) j++;
                int c = new BigInteger(x.substring(si, i)).compareTo(new BigInteger(y.substring(sj, j)));
                if (c != 0) return c;
            } else {
                int c = Character.compare(Character.toLowerCase(cx), Character.toLowerCase(cy));
                if (c != 0) return c;
                i++;
                j++;
            }
        }
        return Integer.compare(x.length() - i, y.length() - j);
    }
}
