package com.datagami.rentaxis.core.service.report.receivables;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Open-item ageing of one contract's receivable, first in, first out.
 *
 * <p>The balance to age is Σ debit − Σ credit of the contract's receivable lines on the as-of day (the General
 * Ledger balance, so the buckets always add up to it). Credits settle the oldest debits first, so what is still open
 * is the newest debits: the balance is laid over the debits from the newest back until it is used up. Each open
 * piece is aged from one of its debit's two days, the {@link Basis}:</p>
 * <ul>
 *   <li>{@link Basis#DUE}: the day it fell due (#508's report): the cheque's date for a line about a cheque;</li>
 *   <li>{@link Basis#INVOICE}: the invoice day: the bounce day for a returned cheque (the client, 14 Dec 2026: a
 *       bounce re-opens the receivable on the day it bounced), the cheque's date for another line about a cheque (an
 *       instalment is invoiced on its date, so a cancellation never makes the debt younger), else the day the debit
 *       was raised, its journal's entry (document) date.</li>
 * </ul>
 * <p>"Oldest" and "newest" follow the same day, and the age in days (as-of day − that day) falls in one of the
 * {@link Buckets}:</p>
 * <ul>
 *   <li>{@link Buckets#STANDARD}: Current (0 days or fewer: not late yet), then 1-30, 31-60, 61-90 and 90+;</li>
 *   <li>{@link Buckets#MONTHLY}: 0-30 (a debit not yet due included), 31-60, … 331-360, then over 360 days: the
 *       client's year-end ageing (one column per month back, then "1 year").</li>
 *   <li>{@link Buckets#NINETY}: 0-30 (a debit not yet due included), 31-60, 61-90, then over 90 days.</li>
 * </ul>
 * <p>A credit balance (the tenant paid ahead) is not late: it sits in the first bucket, negative, so the buckets still
 * add up to the balance. The oldest overdue day is the day of the oldest open piece older than 0 days, or
 * {@code null}.</p>
 */
public final class ReceivableAgeing {

    /** Which of a debit's two days ages it. */
    public enum Basis {
        /**
         * The invoice day, the client's "ageing by invoice open": the bounce day for a returned cheque, the cheque's
         * date for another line about a cheque, else the day the debit was raised (its journal's entry date).
         */
        INVOICE,
        /** The day it fell due (#508's report). */
        DUE
    }

    /** A bucket set: the report keys of its columns, in order, and the age (in days) each column runs up to. */
    public enum Buckets {
        /** Current / 1-30 / 31-60 / 61-90 / 90+. */
        STANDARD(List.of("current", "d1to30", "d31to60", "d61to90", "d90plus"), 0, 30, 60, 90),
        /** 0-30 / 31-60 / … / 331-360 / over 360 days. */
        MONTHLY(List.of("m0to30", "m31to60", "m61to90", "m91to120", "m121to150", "m151to180", "m181to210",
                "m211to240", "m241to270", "m271to300", "m301to330", "m331to360", "m360plus"),
                30, 60, 90, 120, 150, 180, 210, 240, 270, 300, 330, 360),
        /** 0-30 / 31-60 / 61-90 / over 90 days: the client's outstanding ageing (14 Dec 2026). */
        NINETY(List.of("m0to30", "m31to60", "m61to90", "d90plus"), 30, 60, 90);

        private final List<String> keys;
        private final int[] upTo;

        Buckets(List<String> keys, int... upTo) {
            if (keys.size() != upTo.length + 1) {
                throw new IllegalArgumentException("One key per bound, plus the last");
            }
            this.keys = keys;
            this.upTo = upTo;
        }

        /** The column keys, youngest first. */
        public List<String> keys() {
            return keys;
        }

        public int size() {
            return keys.size();
        }

        /** The column index for an age of {@code days} (negative: not yet due, the first column). */
        public int bucket(long days) {
            for (int i = 0; i < upTo.length; i++) {
                if (days <= upTo[i]) {
                    return i;
                }
            }
            return upTo.length;
        }
    }

    /** The bucket labels' report keys of the standard set, in column order. */
    public static final List<String> BUCKETS = Buckets.STANDARD.keys();

    private ReceivableAgeing() {
    }

    /** One debit: the day it fell due, the day it was raised (its invoice day) and the amount. */
    public record Debit(LocalDate due, LocalDate invoiced, BigDecimal amount) {
        public Debit {
            Objects.requireNonNull(due, "due");
            Objects.requireNonNull(invoiced, "invoiced");
            Objects.requireNonNull(amount, "amount");
        }

        /** A debit raised on the day it falls due. */
        public Debit(LocalDate due, BigDecimal amount) {
            this(due, due, amount);
        }

        /** The day {@code basis} ages it from. */
        public LocalDate on(Basis basis) {
            return basis == Basis.INVOICE ? invoiced : due;
        }
    }

    /**
     * The ageing of one balance: {@code buckets} in its set's order (they add up to {@code balance}) and the oldest
     * late day. {@link #current()} and {@link #overdue()} read the standard set on the due basis.
     */
    public record Aged(BigDecimal balance, List<BigDecimal> buckets, LocalDate oldestOverdue) {
        public Aged {
            buckets = List.copyOf(buckets);
        }

        public BigDecimal current() {
            return buckets.get(0);
        }

        /** What is past due: every bucket but the first. */
        public BigDecimal overdue() {
            BigDecimal late = BigDecimal.ZERO;
            for (int i = 1; i < buckets.size(); i++) {
                late = late.add(buckets.get(i));
            }
            return late;
        }

        /** Nothing, in the standard set. */
        public static Aged zero() {
            return zero(Buckets.STANDARD);
        }

        public static Aged zero(Buckets set) {
            return new Aged(BigDecimal.ZERO, Collections.nCopies(set.size(), BigDecimal.ZERO), null);
        }

        /** Two ageings of the same set added bucket by bucket; the oldest late day is the earlier of the two. */
        public Aged plus(Aged o) {
            if (buckets.size() != o.buckets.size()) {
                throw new IllegalArgumentException("Ageings of different bucket sets");
            }
            List<BigDecimal> sum = new ArrayList<>(buckets.size());
            for (int i = 0; i < buckets.size(); i++) {
                sum.add(buckets.get(i).add(o.buckets.get(i)));
            }
            LocalDate oldest = oldestOverdue == null ? o.oldestOverdue
                    : o.oldestOverdue == null ? oldestOverdue
                    : oldestOverdue.isBefore(o.oldestOverdue) ? oldestOverdue : o.oldestOverdue;
            return new Aged(balance.add(o.balance), sum, oldest);
        }
    }

    /** {@link #age(BigDecimal, List, LocalDate, Basis, Buckets)} by due day, in the standard buckets. */
    public static Aged age(BigDecimal balance, List<Debit> debits, LocalDate asOf) {
        return age(balance, debits, asOf, Basis.DUE, Buckets.STANDARD);
    }

    /**
     * Ages {@code balance} over {@code debits} on {@code asOf}.
     *
     * @param balance Σ debit − Σ credit of the contract's receivable on {@code asOf}
     * @param debits  every debit of that receivable up to {@code asOf}, in any order
     * @param basis   which of each debit's days orders and ages it
     * @param set     the buckets
     */
    public static Aged age(BigDecimal balance, List<Debit> debits, LocalDate asOf, Basis basis, Buckets set) {
        Objects.requireNonNull(balance, "balance");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(basis, "basis");
        Objects.requireNonNull(set, "set");
        BigDecimal[] b = zeros(set);
        if (balance.signum() <= 0) {
            b[0] = balance;
            return new Aged(balance, List.of(b), null);
        }
        List<Debit> newestFirst = new ArrayList<>(debits == null ? List.of() : debits);
        newestFirst.sort(Comparator.comparing((Debit d) -> d.on(basis)).reversed());
        BigDecimal left = balance;
        LocalDate oldest = null;
        for (Debit d : newestFirst) {
            if (left.signum() <= 0) {
                break;
            }
            if (d.amount().signum() <= 0) {
                continue;
            }
            BigDecimal piece = d.amount().min(left);
            long days = ChronoUnit.DAYS.between(d.on(basis), asOf);
            int k = set.bucket(days);
            b[k] = b[k].add(piece);
            if (days > 0) {
                oldest = d.on(basis);
            }
            left = left.subtract(piece);
        }
        if (left.signum() > 0) {
            // More open than the debits on file explain (an opening balance with no dated debit): the oldest known
            // day ages it, or the first bucket when there is none.
            LocalDate day = newestFirst.isEmpty() ? asOf : newestFirst.get(newestFirst.size() - 1).on(basis);
            long days = ChronoUnit.DAYS.between(day, asOf);
            int k = set.bucket(days);
            b[k] = b[k].add(left);
            if (days > 0) {
                oldest = day;
            }
        }
        return new Aged(balance, List.of(b), oldest);
    }

    /** {@link #ageOpenItems(List, LocalDate, Basis, Buckets)} by due day, in the standard buckets. */
    public static Aged ageOpenItems(List<Debit> items, LocalDate asOf) {
        return ageOpenItems(items, asOf, Basis.DUE, Buckets.STANDARD);
    }

    /**
     * Ages items that are each open in full (instalments past due and not received), each from its own day on
     * {@code basis}. The oldest overdue day is the earliest late one.
     */
    public static Aged ageOpenItems(List<Debit> items, LocalDate asOf, Basis basis, Buckets set) {
        Objects.requireNonNull(asOf, "asOf");
        BigDecimal[] b = zeros(set);
        BigDecimal total = BigDecimal.ZERO;
        LocalDate oldest = null;
        for (Debit d : items == null ? List.<Debit>of() : items) {
            LocalDate day = d.on(basis);
            long days = ChronoUnit.DAYS.between(day, asOf);
            int k = set.bucket(days);
            b[k] = b[k].add(d.amount());
            total = total.add(d.amount());
            if (days > 0 && (oldest == null || day.isBefore(oldest))) {
                oldest = day;
            }
        }
        return new Aged(total, List.of(b), oldest);
    }

    /** The standard bucket index for this many days past due. */
    static int bucket(long late) {
        return Buckets.STANDARD.bucket(late);
    }

    private static BigDecimal[] zeros(Buckets set) {
        BigDecimal[] b = new BigDecimal[set.size()];
        Arrays.fill(b, BigDecimal.ZERO);
        return b;
    }
}
