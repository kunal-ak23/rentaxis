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

    private static final Instant POSTED = Instant.parse("2026-01-05T10:00:00Z");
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

        ContractReceiptRows.Table t = ContractReceiptRows.build(List.of(pdc2, cash, pdc1), POSTED);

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

        assertThat(ContractReceiptRows.build(List.of(bounced, returned, cancelled, draft), POSTED).rows())
                .extracting(ContractReceiptRows.Row::no).hasSize(2);
    }

    @Test
    void cashTransferAndOnlineCountOnlyOnceTheMoneyLanded() {
        Cheque promisedTransfer = row(1, ChequeMode.TRANSFER, ChequeStatus.REGISTERED, "100", LocalDate.of(2026, 2, 1));
        Cheque pendingOnline = row(2, ChequeMode.ONLINE, ChequeStatus.ONLINE_PENDING, "100", LocalDate.of(2026, 2, 1));
        Cheque receivedTransfer = row(3, ChequeMode.TRANSFER, ChequeStatus.CLEARED, "100", LocalDate.of(2026, 2, 1));

        assertThat(ContractReceiptRows.build(List.of(promisedTransfer, pendingOnline, receivedTransfer), POSTED).rows())
                .extracting(ContractReceiptRows.Row::mode).containsExactly(ChequeMode.TRANSFER);
    }

    @Test
    void rowsAddedAfterThePostAreNotPartOfTheSet() {
        Cheque later = row(1, ChequeMode.CASH, ChequeStatus.CLEARED, "100", LocalDate.of(2026, 6, 1));
        later.setCreatedAt(POSTED.plusSeconds(86_400));
        Cheque replacement = row(2, ChequeMode.PDC, ChequeStatus.REGISTERED, "100", LocalDate.of(2026, 6, 1));
        replacement.setReplaces(row(9, ChequeMode.PDC, ChequeStatus.REPLACED, "100", LocalDate.of(2026, 6, 1)));
        Cheque charge = row(3, ChequeMode.CASH, ChequeStatus.CLEARED, "100", LocalDate.of(2026, 6, 1));
        charge.setPenaltyAssessmentId(UUID.randomUUID());
        Cheque formerOwners = row(4, ChequeMode.PDC, ChequeStatus.CLEARED, "100", LocalDate.of(2026, 6, 1));
        formerOwners.setSettledBeforeAcquisition(true);

        ContractReceiptRows.Table t = ContractReceiptRows.build(List.of(later, replacement, charge, formerOwners), POSTED);

        assertThat(t.rows()).isEmpty();
        assertThat(t.total()).isEqualByComparingTo("0");
        assertThat(ContractReceiptRows.build(List.of(later), null).rows()).isEmpty();
    }

    @Test
    void aRowWithNoNarrationIsCalledByItsPosition() {
        Cheque c = row(5, ChequeMode.PDC, ChequeStatus.REGISTERED, "100", LocalDate.of(2026, 2, 1));
        c.setNarration(" ");
        assertThat(ContractReceiptRows.build(List.of(c), POSTED).rows().get(0).description()).isEqualTo("Instalment 5");
        assertThat(ContractReceiptRows.modeLabel(ChequeMode.PDC)).isEqualTo("Cheque");
        assertThat(ContractReceiptRows.modeLabel(ChequeMode.TRANSFER)).isEqualTo("Transfer");
    }
}
