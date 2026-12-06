package com.datagami.rentaxis.core.service.report.receivables;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Open-item ageing of one contract's receivable, first in, first out.
 *
 * <p>The balance to age is Σ debit − Σ credit of the contract's receivable lines on the as-of day (the General
 * Ledger balance, so the buckets always add up to it). Credits settle the oldest debits first, so what is still open
 * is the newest debits: the balance is laid over the debits from the newest back until it is used up. Each open
 * piece is aged from its debit's due day:</p>
 * <ul>
 *   <li>Current: due on or after the as-of day (not late yet);</li>
 *   <li>1-30, 31-60, 61-90 and 90+: days past due.</li>
 * </ul>
 * <p>A credit balance (the tenant paid ahead) is not late: it sits in Current, negative, so the buckets still add up
 * to the balance. The oldest overdue day is the due day of the oldest open piece that is late, or {@code null}.</p>
 */
public final class ReceivableAgeing {

    /** The bucket labels' report keys, in column order. */
    public static final List<String> BUCKETS = List.of("current", "d1to30", "d31to60", "d61to90", "d90plus");

    private ReceivableAgeing() {
    }

    /** One debit: the amount and the day it fell due. */
    public record Debit(LocalDate due, BigDecimal amount) {
        public Debit {
            Objects.requireNonNull(due, "due");
            Objects.requireNonNull(amount, "amount");
        }
    }

    /**
     * The ageing of one balance: {@code buckets} in {@link #BUCKETS} order (they add up to {@code balance}),
     * {@code overdue} = everything but Current when the balance is a debit, and the oldest late due day.
     */
    public record Aged(BigDecimal balance, List<BigDecimal> buckets, LocalDate oldestOverdue) {
        public Aged {
            buckets = List.copyOf(buckets);
        }

        public BigDecimal current() {
            return buckets.get(0);
        }

        /** What is past due: the four late buckets. */
        public BigDecimal overdue() {
            return buckets.get(1).add(buckets.get(2)).add(buckets.get(3)).add(buckets.get(4));
        }

        public static Aged zero() {
            return new Aged(BigDecimal.ZERO, List.of(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.ZERO), null);
        }

        /** Two ageings added bucket by bucket; the oldest late day is the earlier of the two. */
        public Aged plus(Aged o) {
            List<BigDecimal> sum = new ArrayList<>(5);
            for (int i = 0; i < 5; i++) {
                sum.add(buckets.get(i).add(o.buckets.get(i)));
            }
            LocalDate oldest = oldestOverdue == null ? o.oldestOverdue
                    : o.oldestOverdue == null ? oldestOverdue
                    : oldestOverdue.isBefore(o.oldestOverdue) ? oldestOverdue : o.oldestOverdue;
            return new Aged(balance.add(o.balance), sum, oldest);
        }
    }

    /**
     * Ages {@code balance} over {@code debits} on {@code asOf}.
     *
     * @param balance Σ debit − Σ credit of the contract's receivable on {@code asOf}
     * @param debits  every debit of that receivable up to {@code asOf}, in any order
     */
    public static Aged age(BigDecimal balance, List<Debit> debits, LocalDate asOf) {
        Objects.requireNonNull(balance, "balance");
        Objects.requireNonNull(asOf, "asOf");
        BigDecimal[] b = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        if (balance.signum() <= 0) {
            b[0] = balance;
            return new Aged(balance, List.of(b), null);
        }
        List<Debit> newestFirst = new ArrayList<>(debits == null ? List.of() : debits);
        newestFirst.sort(Comparator.comparing(Debit::due).reversed());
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
            long late = ChronoUnit.DAYS.between(d.due(), asOf);
            int k = bucket(late);
            b[k] = b[k].add(piece);
            if (k > 0) {
                oldest = d.due();
            }
            left = left.subtract(piece);
        }
        if (left.signum() > 0) {
            // More open than the debits on file explain (an opening balance with no dated debit): the oldest known
            // day ages it, or Current when there is none.
            LocalDate due = newestFirst.isEmpty() ? asOf : newestFirst.get(newestFirst.size() - 1).due();
            int k = bucket(ChronoUnit.DAYS.between(due, asOf));
            b[k] = b[k].add(left);
            if (k > 0) {
                oldest = due;
            }
        }
        return new Aged(balance, List.of(b), oldest);
    }

    /**
     * Ages items that are each open in full (instalments past due and not received), each from its own due day.
     * The oldest overdue day is the earliest late one.
     */
    public static Aged ageOpenItems(List<Debit> items, LocalDate asOf) {
        Objects.requireNonNull(asOf, "asOf");
        BigDecimal[] b = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        BigDecimal total = BigDecimal.ZERO;
        LocalDate oldest = null;
        for (Debit d : items == null ? List.<Debit>of() : items) {
            int k = bucket(ChronoUnit.DAYS.between(d.due(), asOf));
            b[k] = b[k].add(d.amount());
            total = total.add(d.amount());
            if (k > 0 && (oldest == null || d.due().isBefore(oldest))) {
                oldest = d.due();
            }
        }
        return new Aged(total, List.of(b), oldest);
    }

    /** The bucket index for this many days past due. */
    static int bucket(long late) {
        if (late <= 0) {
            return 0;
        }
        if (late <= 30) {
            return 1;
        }
        if (late <= 60) {
            return 2;
        }
        if (late <= 90) {
            return 3;
        }
        return 4;
    }
}
