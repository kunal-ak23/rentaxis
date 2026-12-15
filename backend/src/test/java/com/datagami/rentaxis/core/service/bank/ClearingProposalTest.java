package com.datagami.rentaxis.core.service.bank;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The statement-first matching rules (client meeting 14 Dec 2026), one line at a
 * time, without a database: {@link BankMatchService#proposeClearing}. Synthetic data.
 */
class ClearingProposalTest {

    static final LocalDate SEP_1 = LocalDate.of(2026, 9, 1);
    static final LocalDate SEP_16 = LocalDate.of(2026, 9, 16);

    static BankMatchService.SLine line(String chequeNo, String amount, LocalDate on, String text, String drawee) {
        return new BankMatchService.SLine(UUID.randomUUID(), 1, on, null, text, null, chequeNo, new BigDecimal(amount),
                null, null, null, drawee);
    }

    static BankMatchService.Deposited cheque(String no, String amount, LocalDate deposited, LocalDate dated,
                                             String routing, String bank, String drawee) {
        return new BankMatchService.Deposited(UUID.randomUUID(), no, new BigDecimal(amount), deposited, drawee, no,
                dated, routing, bank, "Payer " + no, "U-1", "Palm Court", null);
    }

    static BankMatchService.Deposited cheque(String no, String amount) {
        return cheque(no, amount, SEP_1, SEP_1, null, null, null);
    }

    static BankMatchService.Proposal propose(BankMatchService.SLine l, BankMatchService.Deposited... cs) {
        return BankMatchService.proposeClearing(l, List.of(cs), 3);
    }

    @Test
    void numberAndAmountPickTheCheque() {
        BankMatchService.Deposited a = cheque("000010", "5000");
        BankMatchService.Proposal p = propose(line("10", "5000", SEP_16, "CLG CHQ 10", null), a, cheque("000011", "5000"));
        assertThat(p.confidence()).isEqualTo("HIGH");
        assertThat(p.method()).isEqualTo("CHEQUE");
        assertThat(p.picked()).containsExactly(a);
    }

    @Test
    void sameNumberWithADifferentAmountIsNotAMatch() {
        assertThat(propose(line("10", "5000", SEP_16, "CLG CHQ 10", null), cheque("000010", "5000.01"))).isNull();
        assertThat(propose(line("10", "5000", SEP_16, "CLG CHQ 10", null), cheque("000010", "4999.99"))).isNull();
    }

    @Test
    void theSameAmountWithAnotherNumberIsNotAMatch() {
        assertThat(propose(line("10", "5000", SEP_16, "CLG CHQ 10", null), cheque("000011", "5000"))).isNull();
    }

    @Test
    void sameNumberAndAmountForTwoTenantsIsAmbiguous() {
        BankMatchService.Deposited a = cheque("000010", "5000");
        BankMatchService.Deposited b = cheque("10", "5000");
        BankMatchService.Proposal p = propose(line("10", "5000", SEP_16, "CLG CHQ 10", null), a, b);
        assertThat(p.confidence()).isEqualTo("AMBIGUOUS");
        assertThat(p.picked()).isEmpty();
        assertThat(p.candidates()).containsExactlyInAnyOrder(a, b);
    }

    @Test
    void theDraweeAccountTellsTwoTenantsApartAndAnotherAccountIsNeverOffered() {
        BankMatchService.Deposited a = cheque("000010", "5000", SEP_1, SEP_1, null, null, "0111222333");
        BankMatchService.Deposited b = cheque("000010", "5000", SEP_1, SEP_1, null, null, "0444555666");
        BankMatchService.Proposal p = propose(line("10", "5000", SEP_16, "CLG CHQ 10", "0444-555666"), a, b);
        assertThat(p.confidence()).isEqualTo("HIGH");
        assertThat(p.method()).isEqualTo("CHEQUE_DRAWEE");
        assertThat(p.picked()).containsExactly(b);
        assertThat(p.candidates()).containsExactly(b);
        assertThat(propose(line("10", "5000", SEP_16, "CLG CHQ 10", "0999888777"), a, b)).isNull();
    }

    @Test
    void theRoutingNumberThenTheBankNameThenTheWindowBreakATie() {
        BankMatchService.Deposited a = cheque("000010", "5000", SEP_1, SEP_1, "302620122", "Gulf Coast Bank", null);
        BankMatchService.Deposited b = cheque("000010", "5000", SEP_1, SEP_1, "803320111", "Desert Bank", null);
        BankMatchService.Proposal routing = propose(line("10", "5000", SEP_16, "CLG CHQ 10 RTG 803320111", null), a, b);
        assertThat(routing.method()).isEqualTo("CHEQUE_ROUTING");
        assertThat(routing.confidence()).isEqualTo("MEDIUM");
        assertThat(routing.picked()).containsExactly(b);
        // A routing number inside a longer number is not the routing number.
        assertThat(propose(line("10", "5000", SEP_16, "REF 18033201119", null), a, b).confidence()).isEqualTo("AMBIGUOUS");
        BankMatchService.Proposal bank = propose(line("10", "5000", SEP_16, "CLG CHQ 10 GULF COAST BANK", null), a, b);
        assertThat(bank.method()).isEqualTo("CHEQUE_BANK");
        assertThat(bank.picked()).containsExactly(a);
        // Deposited three months before the line: only the other is inside its window.
        BankMatchService.Deposited old = cheque("000010", "5000", LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 1), null, null, null);
        BankMatchService.Deposited recent = cheque("000010", "5000");
        BankMatchService.Proposal window = propose(line("10", "5000", SEP_16, "CLG CHQ 10", null), old, recent);
        assertThat(window.method()).isEqualTo("CHEQUE_WINDOW");
        assertThat(window.confidence()).isEqualTo("MEDIUM");
        assertThat(window.picked()).containsExactly(recent);
    }

    @Test
    void aLineBeforeTheChequeWasBookedIsNotProposed() {
        BankMatchService.Deposited c = cheque("000010", "5000");
        BankMatchService.Deposited booked = new BankMatchService.Deposited(c.id(), c.chequeNo(), c.amount(), c.depositedAt(),
                null, c.label(), c.chequeDate(), null, null, c.payer(), c.unit(), c.property(), SEP_16.plusDays(1));
        assertThat(propose(line("10", "5000", SEP_16, "CLG", null), booked)).isNull();
        assertThat(propose(line("10", "5000", SEP_16.plusDays(1), "CLG", null), booked).confidence()).isEqualTo("HIGH");
    }

    @Test
    void aBankNameIsFoundWhateverTheSpacesInTheNarration() {
        BankMatchService.Deposited a = cheque("000010", "5000", SEP_1, SEP_1, null, "Gulf  Coast Bank", null);
        BankMatchService.Deposited b = cheque("000010", "5000", SEP_1, SEP_1, null, "Desert Bank", null);
        BankMatchService.Proposal p = propose(line("10", "5000", SEP_16, "CLG CHQ 10   GULF\tCOAST  BANK", null), a, b);
        assertThat(p.method()).isEqualTo("CHEQUE_BANK");
        assertThat(p.picked()).containsExactly(a);
    }

    @Test
    void aNumberMatchWithoutADraweeOnFileSaysWhenItIsOutsideTheWindow() {
        BankMatchService.Deposited c = cheque("000010", "5000");
        BankMatchService.Proposal in = propose(line("10", "5000", SEP_16, "CLG", "0111222333"), c);
        assertThat(in.method()).isEqualTo("CHEQUE_NO_DRAWEE");
        assertThat(in.reasons()).containsExactly("noDraweeOnFile");
        BankMatchService.Proposal late = propose(line("10", "5000", SEP_1.plusDays(BankMatchService.CLEARING_WINDOW_DAYS + 1),
                "CLG", "0111222333"), c);
        assertThat(late.confidence()).isEqualTo("MEDIUM");
        assertThat(late.reasons()).containsExactly("noDraweeOnFile", "outsideWindow");
    }

    @Test
    void theStatementDateMayTrailTheChequeDateByTheWindowButNotPrecedeIt() {
        // A cheque dated 1 Dec shows on the 16th: inside the window.
        LocalDate dec1 = LocalDate.of(2026, 12, 1);
        BankMatchService.Deposited c = cheque("000010", "5000", dec1, dec1, null, null, null);
        assertThat(propose(line("10", "5000", LocalDate.of(2026, 12, 16), "CLG", null), c).confidence()).isEqualTo("HIGH");
        assertThat(propose(line("10", "5000", dec1.plusDays(BankMatchService.CLEARING_WINDOW_DAYS), "CLG", null), c).confidence())
                .isEqualTo("HIGH");
        BankMatchService.Proposal late = propose(line("10", "5000", dec1.plusDays(BankMatchService.CLEARING_WINDOW_DAYS + 1), "CLG", null), c);
        assertThat(late.confidence()).isEqualTo("MEDIUM");
        assertThat(late.reasons()).contains("outsideWindow");
        // Deposited early, dated the 20th: the bank cannot pay it on the 16th.
        BankMatchService.Deposited pdc = cheque("000010", "5000", dec1, LocalDate.of(2026, 12, 20), null, null, null);
        assertThat(propose(line("10", "5000", LocalDate.of(2026, 12, 16), "CLG", null), pdc)).isNull();
        // Nor before its deposit.
        BankMatchService.Deposited later = cheque("000010", "5000", LocalDate.of(2026, 12, 17), dec1, null, null, null);
        assertThat(propose(line("10", "5000", LocalDate.of(2026, 12, 16), "CLG", null), later)).isNull();
    }
}
