package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Plan A6: which rows a contract's receipt lists, in what order, and their total. */
class ContractReceiptRowsTest {

    private static final java.time.ZoneId DUBAI = java.time.ZoneId.of("Asia/Dubai");
    /** 14:00 in Dubai on 5 January: the signing day is 5 January. */
    private static final Instant POSTED = Instant.parse("2026-01-05T10:00:00Z");
    private static final LocalDate SIGNING_DAY = LocalDate.of(2026, 1, 5);
    private static final Instant BEFORE = POSTED.minusSeconds(3600);

    private static Cheque row(int seq, ChequeMode mode, ChequeStatus status, String amount, LocalDate date) {
        Cheque c = new Cheque();
        c.setId(UUID.randomUUID());
        c.setSeqNo(seq);
        c.setMode(mode);
        c.setStatus(status);
        c.setAmount(new BigDecimal(amount));
        c.setChequeDate(date);
        c.setCreatedAt(BEFORE);
        c.setNarration("Rent - " + seq);
        if (status == ChequeStatus.CLEARED) c.setClearedAt(mode == ChequeMode.PDC ? date : SIGNING_DAY);
        if (mode == ChequeMode.PDC) {
            c.setChequeNumber("10000" + seq);
            c.setPayeeBank("Emirates NBD");
        }
        return c;
    }

    @Test
    void listsHandedOverChequesAndReceivedCashInDateOrderWithTheirTotal() {
        Cheque cash = row(1, ChequeMode.CASH, ChequeStatus.CLEARED, "5000.00", LocalDate.of(2026, 1, 5));
        cash.setNarration("Security deposit");
        Cheque pdc2 = row(3, ChequeMode.PDC, ChequeStatus.REGISTERED, "12750.50", LocalDate.of(2026, 5, 1));
        Cheque pdc1 = row(2, ChequeMode.PDC, ChequeStatus.CLEARED, "12750.00", LocalDate.of(2026, 2, 1));

        ContractReceiptRows.Table t = ContractReceiptRows.build(List.of(pdc2, cash, pdc1), POSTED, DUBAI);

        assertThat(t.rows()).extracting(ContractReceiptRows.Row::description)
                .containsExactly("Security deposit", "Rent - 2", "Rent - 3");
        assertThat(t.rows()).extracting(ContractReceiptRows.Row::no).containsExactly(1, 2, 3);
        assertThat(t.rows().get(0).chequeNumber()).isNull();
        assertThat(t.rows().get(1).chequeNumber()).isEqualTo("100002");
        assertThat(t.rows().get(1).bank()).isEqualTo("Emirates NBD");
        assertThat(t.total()).isEqualByComparingTo("30500.50");
    }

    @Test
    void aBouncedOrReturnedChequeWasStillHandedOverButACancelledOneWasNot() {
        Cheque bounced = row(1, ChequeMode.PDC, ChequeStatus.BOUNCED, "100", LocalDate.of(2026, 2, 1));
        Cheque returned = row(2, ChequeMode.PDC, ChequeStatus.RETURNED, "100", LocalDate.of(2026, 3, 1));
        Cheque cancelled = row(3, ChequeMode.PDC, ChequeStatus.CANCELLED, "100", LocalDate.of(2026, 4, 1));
        Cheque draft = row(4, ChequeMode.PDC, ChequeStatus.DRAFT, "100", LocalDate.of(2026, 5, 1));

        assertThat(ContractReceiptRows.build(List.of(bounced, returned, cancelled, draft), POSTED, DUBAI).rows())
                .extracting(ContractReceiptRows.Row::no).hasSize(2);
    }

    @Test
    void cashTransferAndOnlineCountOnlyOnceTheMoneyLanded() {
        Cheque promisedTransfer = row(1, ChequeMode.TRANSFER, ChequeStatus.REGISTERED, "100", LocalDate.of(2026, 2, 1));
        Cheque pendingOnline = row(2, ChequeMode.ONLINE, ChequeStatus.ONLINE_PENDING, "100", LocalDate.of(2026, 2, 1));
        Cheque receivedTransfer = row(3, ChequeMode.TRANSFER, ChequeStatus.CLEARED, "100", LocalDate.of(2026, 2, 1));

        assertThat(ContractReceiptRows.build(List.of(promisedTransfer, pendingOnline, receivedTransfer), POSTED, DUBAI).rows())
                .extracting(ContractReceiptRows.Row::mode).containsExactly(ChequeMode.TRANSFER);
    }

    @Test
    void rowsAddedAfterThePostAreNotPartOfTheSet() {
        Cheque later = row(1, ChequeMode.CASH, ChequeStatus.CLEARED, "100", LocalDate.of(2026, 6, 1));
        later.setCreatedAt(POSTED.plusSeconds(86_400));
        Cheque extensionPdc = row(5, ChequeMode.PDC, ChequeStatus.REGISTERED, "100", LocalDate.of(2027, 2, 1));
        extensionPdc.setCreatedAt(POSTED.plusSeconds(1));
        Cheque replacement = row(2, ChequeMode.PDC, ChequeStatus.REGISTERED, "100", LocalDate.of(2026, 6, 1));
        replacement.setReplaces(row(9, ChequeMode.PDC, ChequeStatus.REPLACED, "100", LocalDate.of(2026, 6, 1)));
        Cheque charge = row(3, ChequeMode.CASH, ChequeStatus.CLEARED, "100", LocalDate.of(2026, 6, 1));
        charge.setPenaltyAssessmentId(UUID.randomUUID());
        Cheque formerOwners = row(4, ChequeMode.PDC, ChequeStatus.CLEARED, "100", LocalDate.of(2026, 6, 1));
        formerOwners.setSettledBeforeAcquisition(true);

        ContractReceiptRows.Table t = ContractReceiptRows.build(List.of(later, extensionPdc, replacement, charge, formerOwners), POSTED, DUBAI);

        assertThat(t.rows()).isEmpty();
        assertThat(t.total()).isEqualByComparingTo("0");
        assertThat(ContractReceiptRows.build(List.of(later), null, DUBAI).rows()).isEmpty();
    }

    /** Review #494 item 2: the set is fixed by the signing day, so a later payment never joins it. */
    @Test
    void cashOnTheGridPaidMonthsLaterIsNotPartOfTheSigningSet() {
        Cheque july = row(1, ChequeMode.CASH, ChequeStatus.CLEARED, "100", LocalDate.of(2026, 7, 1));
        july.setClearedAt(LocalDate.of(2026, 7, 1));

        assertThat(ContractReceiptRows.build(List.of(july), POSTED, DUBAI).rows()).isEmpty();
    }

    @Test
    void aCounterDepositTakenOnTheSigningDayAfterPostIsPartOfTheSetButNotOneTakenNextDay() {
        Cheque sameDay = row(1, ChequeMode.CASH, ChequeStatus.CLEARED, "5000", SIGNING_DAY);
        // 23:30 Dubai on the signing day (19:30 UTC), after the post.
        sameDay.setCreatedAt(Instant.parse("2026-01-05T19:30:00Z"));
        Cheque nextDay = row(2, ChequeMode.TRANSFER, ChequeStatus.CLEARED, "700", SIGNING_DAY.plusDays(1));
        // 00:30 Dubai the next day (20:30 UTC on the 5th): next day in Dubai.
        nextDay.setCreatedAt(Instant.parse("2026-01-05T20:30:00Z"));
        nextDay.setClearedAt(SIGNING_DAY.plusDays(1));

        assertThat(ContractReceiptRows.build(List.of(sameDay, nextDay), POSTED, DUBAI).rows())
                .extracting(ContractReceiptRows.Row::amount).containsExactly(new BigDecimal("5000"));
    }

    /** Review #494 item 3: a carried cheque was received, and receipted, on the predecessor. */
    @Test
    void aChequeCarriedInFromATransferIsNotPartOfTheSet() {
        Cheque carried = row(1, ChequeMode.PDC, ChequeStatus.REGISTERED, "15000", LocalDate.of(2026, 7, 1));
        carried.setTransferredFromId(UUID.randomUUID());
        Cheque own = row(2, ChequeMode.PDC, ChequeStatus.REGISTERED, "3780.82", LocalDate.of(2026, 5, 16));

        assertThat(ContractReceiptRows.build(List.of(carried, own), POSTED, DUBAI).rows())
                .extracting(ContractReceiptRows.Row::amount).containsExactly(new BigDecimal("3780.82"));
    }

    @Test
    void aRowWithNoNarrationIsCalledByItsPosition() {
        Cheque c = row(5, ChequeMode.PDC, ChequeStatus.REGISTERED, "100", LocalDate.of(2026, 2, 1));
        c.setNarration(" ");
        assertThat(ContractReceiptRows.build(List.of(c), POSTED, DUBAI).rows().get(0).description()).isEqualTo("Instalment 5");
        assertThat(ContractReceiptRows.modeLabel(ChequeMode.PDC)).isEqualTo("Cheque");
        assertThat(ContractReceiptRows.modeLabel(ChequeMode.TRANSFER)).isEqualTo("Transfer");
    }
}
