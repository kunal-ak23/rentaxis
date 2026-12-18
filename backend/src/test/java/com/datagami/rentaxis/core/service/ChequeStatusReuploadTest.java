package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Owner, 18 Dec 2026: what a Cheques row of a contract already in the system does to
 * its cheque when the file is uploaded again — forward only, never a cleared or bounced
 * cheque, never inside the period lock.
 */
class ChequeStatusReuploadTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 18);

    private final Lease lease = lease();

    @Test
    void inHandToDeposited_isAChangeOnTheChequesOwnDate() {
        Cheque c = cheque("TA-1", ChequeStatus.REGISTERED, ChequeMode.PDC, "2026-06-01");
        var d = decide(row("TA-1", "2026-06-01", ChequeStatus.DEPOSITED), c, null);
        assertThat(d.outcome()).isEqualTo(ChequeStatusReupload.Outcome.CHANGE);
        assertThat(d.depositOn()).isEqualTo(LocalDate.of(2026, 6, 1));
        assertThat(d.settleOn()).isNull();
        assertThat(d.message()).isEqualTo("Cheque TA-1: status IN_HAND → DEPOSITED on 01/06/2026");
    }

    @Test
    void depositedToCleared_isAChange_clearedNotBeforeTheDeposit() {
        Cheque c = cheque("TA-2", ChequeStatus.DEPOSITED, ChequeMode.PDC, "2026-06-01");
        c.setDepositedAt(LocalDate.of(2026, 6, 3));
        var d = decide(row("TA-2", "2026-06-01", ChequeStatus.CLEARED), c, null);
        assertThat(d.outcome()).isEqualTo(ChequeStatusReupload.Outcome.CHANGE);
        assertThat(d.depositOn()).isNull();
        assertThat(d.settleOn()).isEqualTo(LocalDate.of(2026, 6, 3));
    }

    @Test
    void aClearedChequeIsNeverChanged_evenToBounced() {
        for (ChequeStatus held : List.of(ChequeStatus.CLEARED, ChequeStatus.BOUNCED, ChequeStatus.REPLACED,
                ChequeStatus.CANCELLED, ChequeStatus.RETURNED)) {
            Cheque c = cheque("TA-3", held, ChequeMode.PDC, "2026-06-01");
            ChequeStatus asked = held == ChequeStatus.BOUNCED ? ChequeStatus.CLEARED : ChequeStatus.BOUNCED;
            var d = decide(row("TA-3", "2026-06-01", asked), c, null);
            assertThat(d.outcome()).as(held.name()).isEqualTo(ChequeStatusReupload.Outcome.FINAL);
            assertThat(d.warns()).isTrue();
            assertThat(d.message()).isEqualTo("Cheque TA-3 is already " + held + ", not changed (the sheet says "
                    + asked + ")");
        }
    }

    /** Review r1 (#559): a draft contract's cheques wait for the contract, and the row says so. */
    @Test
    void aDraftContractsChequesAreNeverChanged_andTheRowSaysTheContractIsNotPosted() {
        Cheque draft = cheque("TA-8", ChequeStatus.DRAFT, ChequeMode.PDC, "2026-06-01");
        var d = decide(row("TA-8", "2026-06-01", ChequeStatus.CLEARED), draft, null);
        assertThat(d.outcome()).isEqualTo(ChequeStatusReupload.Outcome.FINAL);
        assertThat(d.message()).isEqualTo("Cheque TA-8's contract is not posted yet, so its cheques cannot change"
                + " (the sheet says CLEARED); not changed");

        Lease unposted = lease();
        unposted.setStatus(com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT);
        Cheque held = cheque("TA-9", ChequeStatus.REGISTERED, ChequeMode.PDC, "2026-06-01");
        var e = ChequeStatusReupload.decide(row("TA-9", "2026-06-01", ChequeStatus.DEPOSITED), unposted,
                List.of(held), TODAY, null, new HashMap<>());
        assertThat(e.outcome()).isEqualTo(ChequeStatusReupload.Outcome.FINAL);
        assertThat(e.change()).isFalse();
    }

    /**
     * Review r1 (#559): a row whose number is on no cheque of the contract (a
     * replacement's new number) never falls back to the date and amount, so it never
     * moves the cheque it replaced.
     */
    @Test
    void aNumberOnNoChequeOfTheContract_isNotFound_neverMatchedByDateAndAmount() {
        Cheque replaced = cheque("TA-1", ChequeStatus.REGISTERED, ChequeMode.PDC, "2026-06-01");
        var newNumber = row("NEW-REPLACEMENT-777", "2026-06-01", ChequeStatus.DEPOSITED);
        assertThat(ChequeStatusReupload.match(newNumber, List.of(replaced))).isNull();
        var d = decide(newNumber, replaced, null);
        assertThat(d.outcome()).isEqualTo(ChequeStatusReupload.Outcome.NOT_FOUND);
        assertThat(d.change()).isFalse();
        assertThat(d.chequeId()).isNull();
        assertThat(d.message()).isEqualTo("Cheque NEW-REPLACEMENT-777 is not on this contract; not changed");
    }

    /**
     * Follow-up to #559: the client's file puts a placeholder ("CASH", "TT") in the
     * UniqueId of a cash or transfer row, and the import stores that payment with no
     * number. The row then matches by date and amount, among the payments with no number
     * only: a numbered cheque of the same date and amount is never taken for it.
     */
    @Test
    void aPlaceholderNumber_matchesTheNumberlessPaymentOfItsDateAndAmount() {
        Cheque cash = cheque(null, ChequeStatus.REGISTERED, ChequeMode.CASH, "2027-01-15");
        Cheque numbered = cheque("TA-1", ChequeStatus.REGISTERED, ChequeMode.PDC, "2027-01-15");
        var received = row("CASH", "2027-01-15", ChequeStatus.CLEARED);
        assertThat(ChequeStatusReupload.match(received, List.of(numbered, cash))).isSameAs(cash);

        var d = ChequeStatusReupload.decide(received, lease, List.of(numbered, cash), TODAY, null, new HashMap<>());
        assertThat(d.outcome()).isEqualTo(ChequeStatusReupload.Outcome.CHANGE);
        assertThat(d.chequeId()).isEqualTo(cash.getId());
        assertThat(d.settleOn()).isEqualTo(TODAY);
        assertThat(d.message()).isEqualTo("Cheque on row 5: status IN_HAND → CLEARED on 18/12/2026");
    }

    @Test
    void aPlaceholderNumber_withAnotherAmount_isNotFound() {
        Cheque transfer = cheque(null, ChequeStatus.REGISTERED, ChequeMode.TRANSFER, "2027-01-15");
        var other = new ChequeStatusReupload.SheetCheque(5, "TT", LocalDate.parse("2027-01-15"),
                new BigDecimal("14999"), ChequeStatus.CLEARED);
        assertThat(ChequeStatusReupload.match(other, List.of(transfer))).isNull();
        var d = decide(other, transfer, null);
        assertThat(d.outcome()).isEqualTo(ChequeStatusReupload.Outcome.NOT_FOUND);
        assertThat(d.chequeId()).isNull();
        assertThat(d.message()).isEqualTo("Cheque TT is not on this contract; not changed");
    }

    @Test
    void aStatusIsNeverMovedBack() {
        Cheque c = cheque("TA-4", ChequeStatus.DEPOSITED, ChequeMode.PDC, "2026-06-01");
        var d = decide(row("TA-4", "2026-06-01", ChequeStatus.REGISTERED), c, null);
        assertThat(d.outcome()).isEqualTo(ChequeStatusReupload.Outcome.BACKWARDS);
        assertThat(d.warns()).isTrue();
        assertThat(d.message()).isEqualTo("Cheque TA-4 is already DEPOSITED; the sheet's IN_HAND would move it back,"
                + " so it is not changed");
    }

    @Test
    void noStatus_orTheSameStatus_isNothingToDo() {
        Cheque c = cheque("TA-5", ChequeStatus.DEPOSITED, ChequeMode.PDC, "2026-06-01");
        assertThat(decide(row("TA-5", "2026-06-01", null), c, null).outcome())
                .isEqualTo(ChequeStatusReupload.Outcome.SAME);
        var same = decide(row("TA-5", "2026-06-01", ChequeStatus.DEPOSITED), c, null);
        assertThat(same.outcome()).isEqualTo(ChequeStatusReupload.Outcome.SAME);
        assertThat(same.warns()).isFalse();
    }

    @Test
    void insideThePeriodLock_isRefusedAsAWarning() {
        Cheque c = cheque("TA-6", ChequeStatus.REGISTERED, ChequeMode.PDC, "2026-06-01");
        var d = decide(row("TA-6", "2026-06-01", ChequeStatus.DEPOSITED), c, LocalDate.of(2026, 6, 30));
        assertThat(d.outcome()).isEqualTo(ChequeStatusReupload.Outcome.REFUSED);
        assertThat(d.message()).isEqualTo("Cheque TA-6 cannot be moved to DEPOSITED on 01/06/2026: the books are"
                + " locked through 30/06/2026; not changed");
    }

    @Test
    void cashIsNeverBanked() {
        Cheque c = cheque(null, ChequeStatus.REGISTERED, ChequeMode.CASH, "2026-06-01");
        var d = decide(row("", "2026-06-01", ChequeStatus.DEPOSITED), c, null);
        assertThat(d.outcome()).isEqualTo(ChequeStatusReupload.Outcome.REFUSED);
        // Received is fine: cash that arrived is CLEARED, with no deposit.
        var received = decide(row("", "2026-06-01", ChequeStatus.CLEARED), c, null);
        assertThat(received.outcome()).isEqualTo(ChequeStatusReupload.Outcome.CHANGE);
        assertThat(received.depositOn()).isNull();
        assertThat(received.settleOn()).isEqualTo(LocalDate.of(2026, 6, 1));
    }

    @Test
    void matchedByNumber_elseByDateAndAmount() {
        Cheque a = cheque("TA-7", ChequeStatus.REGISTERED, ChequeMode.PDC, "2026-06-01");
        Cheque b = cheque(null, ChequeStatus.REGISTERED, ChequeMode.TRANSFER, "2026-09-01");
        assertThat(ChequeStatusReupload.match(row("ta-7", "2026-01-01", null), List.of(a, b))).isSameAs(a);
        assertThat(ChequeStatusReupload.match(row("", "2026-09-01", null), List.of(a, b))).isSameAs(b);
        assertThat(ChequeStatusReupload.match(row("", "2026-10-01", null), List.of(a, b))).isNull();
        var notFound = ChequeStatusReupload.decide(row("TA-99", "2026-10-01", ChequeStatus.CLEARED), lease,
                List.of(a, b), TODAY, null, new HashMap<>());
        assertThat(notFound.outcome()).isEqualTo(ChequeStatusReupload.Outcome.NOT_FOUND);
        assertThat(notFound.warns()).isTrue();
    }

    private ChequeStatusReupload.Decision decide(ChequeStatusReupload.SheetCheque row, Cheque c, LocalDate locked) {
        return ChequeStatusReupload.decide(row, lease, List.of(c), TODAY, locked, new HashMap<>());
    }

    private static ChequeStatusReupload.SheetCheque row(String number, String date, ChequeStatus status) {
        return new ChequeStatusReupload.SheetCheque(5, number, LocalDate.parse(date), new BigDecimal("15000"), status);
    }

    private Cheque cheque(String number, ChequeStatus status, ChequeMode mode, String date) {
        Cheque c = new Cheque();
        c.setId(UUID.randomUUID());
        c.setChequeNumber(number);
        c.setStatus(status);
        c.setMode(mode);
        c.setChequeDate(LocalDate.parse(date));
        c.setPostingDate(LocalDate.of(2026, 1, 1));
        c.setAmount(new BigDecimal("15000"));
        c.setLease(lease);
        return c;
    }

    private static Lease lease() {
        Lease l = new Lease();
        l.setId(UUID.randomUUID());
        l.setStartDate(LocalDate.of(2026, 1, 1));
        l.setEndDate(LocalDate.of(2026, 12, 31));
        l.setContractDate(LocalDate.of(2025, 12, 20));
        l.setStatus(com.datagami.rentaxis.domain.entity.enums.LeaseStatus.ACTIVE);
        return l;
    }
}
