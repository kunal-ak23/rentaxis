package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.core.service.report.receivables.ReceivableAgeing.Aged;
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

    private static Debit debit(String due, String amount) {
        return new Debit(LocalDate.parse(due), new BigDecimal(amount));
    }
}
