package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.core.service.report.receivables.ReceivableAgeing.Aged;
import com.datagami.rentaxis.core.service.report.receivables.ReceivableAgeing.Basis;
import com.datagami.rentaxis.core.service.report.receivables.ReceivableAgeing.Buckets;
import com.datagami.rentaxis.core.service.report.receivables.ReceivableAgeing.Debit;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReceivableAgeingTest {

    static final LocalDate AS_OF = LocalDate.of(2027, 1, 31);

    @Test
    void creditsSettleTheOldestDebitsFirst() {
        // 1,000 due 1 Oct, 500 due 15 Dec, 300 due 20 Jan; 1,200 paid: 600 is open, the newest debits.
        Aged a = ReceivableAgeing.age(new BigDecimal("600"), List.of(
                debit("2026-10-01", "1000"), debit("2026-12-15", "500"), debit("2027-01-20", "300")), AS_OF);
        assertThat(a.buckets()).extracting(BigDecimal::toPlainString)
                .containsExactly("0", "300", "300", "0", "0");
        assertThat(a.oldestOverdue()).isEqualTo(LocalDate.of(2026, 12, 15));
        assertThat(a.overdue()).isEqualByComparingTo("600");
    }

    @Test
    void bucketBoundariesAreDaysPastDue() {
        assertThat(ReceivableAgeing.bucket(0)).isZero();
        assertThat(ReceivableAgeing.bucket(-5)).isZero();
        assertThat(ReceivableAgeing.bucket(1)).isEqualTo(1);
        assertThat(ReceivableAgeing.bucket(30)).isEqualTo(1);
        assertThat(ReceivableAgeing.bucket(31)).isEqualTo(2);
        assertThat(ReceivableAgeing.bucket(60)).isEqualTo(2);
        assertThat(ReceivableAgeing.bucket(61)).isEqualTo(3);
        assertThat(ReceivableAgeing.bucket(90)).isEqualTo(3);
        assertThat(ReceivableAgeing.bucket(91)).isEqualTo(4);
    }

    @Test
    void aDebitDueTodayOrLaterIsCurrent() {
        Aged a = ReceivableAgeing.age(new BigDecimal("750"), List.of(debit("2027-01-31", "500"), debit("2027-03-01", "250")), AS_OF);
        assertThat(a.current()).isEqualByComparingTo("750");
        assertThat(a.overdue()).isEqualByComparingTo("0");
        assertThat(a.oldestOverdue()).isNull();
    }

    @Test
    void aCreditBalanceSitsInCurrentAndIsNeverLate() {
        Aged a = ReceivableAgeing.age(new BigDecimal("-400"), List.of(debit("2026-01-01", "100")), AS_OF);
        assertThat(a.current()).isEqualByComparingTo("-400");
        assertThat(a.overdue()).isEqualByComparingTo("0");
        assertThat(a.oldestOverdue()).isNull();
    }

    @Test
    void anOpenBalanceTheDebitsDoNotExplainAgesFromTheOldestDebit() {
        Aged a = ReceivableAgeing.age(new BigDecimal("900"), List.of(debit("2026-10-01", "500")), AS_OF);
        assertThat(a.buckets().get(4)).isEqualByComparingTo("900");
        assertThat(a.oldestOverdue()).isEqualTo(LocalDate.of(2026, 10, 1));
    }

    @Test
    void ageingsAddUpBucketByBucket() {
        Aged x = ReceivableAgeing.age(new BigDecimal("100"), List.of(debit("2027-01-10", "100")), AS_OF);
        Aged y = ReceivableAgeing.age(new BigDecimal("200"), List.of(debit("2026-09-01", "200")), AS_OF);
        Aged sum = x.plus(y);
        assertThat(sum.balance()).isEqualByComparingTo("300");
        assertThat(sum.buckets().get(1)).isEqualByComparingTo("100");
        assertThat(sum.buckets().get(4)).isEqualByComparingTo("200");
        assertThat(sum.oldestOverdue()).isEqualTo(LocalDate.of(2026, 9, 1));
        assertThat(Aged.zero().plus(x)).isEqualTo(new Aged(new BigDecimal("100"), x.buckets(), x.oldestOverdue()));
    }

    @Test
    void monthlyBucketsRunThirtyDaysEachToAYearThenOverAYear() {
        Buckets m = Buckets.MONTHLY;
        assertThat(m.size()).isEqualTo(13);
        assertThat(m.bucket(-10)).isZero();
        assertThat(m.bucket(0)).isZero();
        assertThat(m.bucket(30)).isZero();
        assertThat(m.bucket(31)).isEqualTo(1);
        assertThat(m.bucket(60)).isEqualTo(1);
        assertThat(m.bucket(61)).isEqualTo(2);
        assertThat(m.bucket(330)).isEqualTo(10);
        assertThat(m.bucket(331)).isEqualTo(11);
        assertThat(m.bucket(360)).isEqualTo(11);
        assertThat(m.bucket(361)).isEqualTo(12);
        assertThat(m.bucket(5000)).isEqualTo(12);
        assertThat(m.keys().get(0)).isEqualTo("m0to30");
        assertThat(m.keys().get(12)).isEqualTo("m360plus");
    }

    @Test
    void theBasisPicksTheDayADebitAgesFrom() {
        // A cheque dated 2 Jan returned on 20 Mar (the bounce raises the debt again on 20 Mar); a charge of 15 Dec.
        List<Debit> debits = List.of(new Debit(LocalDate.parse("2026-01-02"), LocalDate.parse("2026-03-20"),
                new BigDecimal("3000")), debit("2026-12-15", "500"));
        LocalDate asOf = LocalDate.of(2026, 12, 31);
        Aged byInvoice = ReceivableAgeing.age(new BigDecimal("3500"), debits, asOf, Basis.INVOICE, Buckets.MONTHLY);
        assertThat(byInvoice.buckets().get(0)).isEqualByComparingTo("500");
        assertThat(byInvoice.buckets().get(9)).isEqualByComparingTo("3000");     // 286 days
        Aged byDue = ReceivableAgeing.age(new BigDecimal("3500"), debits, asOf, Basis.DUE, Buckets.MONTHLY);
        assertThat(byDue.buckets().get(12)).isEqualByComparingTo("3000");        // 363 days
        assertThat(byDue.buckets().stream().reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("3500");
    }

    @Test
    void theBasisAlsoDecidesWhichDebitIsOldestAndSettledFirst() {
        // Raised 1 Mar, due 1 Jun; raised 1 Apr, due 1 Apr. 1,000 open: the newest by invoice day is the 1 Apr one,
        // by due day the 1 Jun one.
        List<Debit> debits = List.of(new Debit(LocalDate.parse("2026-06-01"), LocalDate.parse("2026-03-01"),
                new BigDecimal("1000")), debit("2026-04-01", "1000"));
        LocalDate asOf = LocalDate.of(2026, 6, 15);
        Aged inv = ReceivableAgeing.age(new BigDecimal("1000"), debits, asOf, Basis.INVOICE, Buckets.MONTHLY);
        assertThat(inv.buckets().get(2)).isEqualByComparingTo("1000");           // 1 Apr: 75 days
        Aged due = ReceivableAgeing.age(new BigDecimal("1000"), debits, asOf, Basis.DUE, Buckets.MONTHLY);
        assertThat(due.buckets().get(0)).isEqualByComparingTo("1000");           // 1 Jun: 14 days
    }

    @Test
    void aCreditBalanceSitsInTheFirstMonthlyBucket() {
        Aged a = ReceivableAgeing.age(new BigDecimal("-750"), List.of(debit("2025-01-01", "100")), AS_OF,
                Basis.INVOICE, Buckets.MONTHLY);
        assertThat(a.buckets()).hasSize(13);
        assertThat(a.buckets().get(0)).isEqualByComparingTo("-750");
        assertThat(a.buckets().subList(1, 13)).allMatch(b -> b.signum() == 0);
        assertThat(Aged.zero(Buckets.MONTHLY).plus(a)).isEqualTo(a);
    }

    private static Debit debit(String due, String amount) {
        return new Debit(LocalDate.parse(due), new BigDecimal(amount));
    }
}
