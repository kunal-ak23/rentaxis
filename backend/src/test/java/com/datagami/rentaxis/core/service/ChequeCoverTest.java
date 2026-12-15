package com.datagami.rentaxis.core.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Client report, 15 Dec 2026: what a contract's Cheques rows pay besides the rent, and
 * which rows pay it. Pure rules; the import end to end is {@code PortfolioImportPostingIT}.
 */
class ChequeCoverTest {

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    /** Rent 60,000 (no VAT), deposit 5,000 by cheque or blank, admin fee 1,000 (no VAT). */
    private static ChequeCover.Terms residential() {
        return new ChequeCover.Terms(d("60000"), null, 12, false, d("5000"), true, d("1000"), false, null, false);
    }

    @Test
    void rentAloneIsReadAsBefore() {
        ChequeCover.Match m = ChequeCover.match(d("60000"), residential());
        assertThat(m.exact()).isTrue();
        assertThat(m.covered()).isEmpty();
        assertThat(m.rent()).isEqualByComparingTo("60000");
    }

    @Test
    void rentPlusAdminFee_andRentPlusAdminPlusDeposit() {
        ChequeCover.Match fee = ChequeCover.match(d("61000"), residential());
        assertThat(fee.exact()).isTrue();
        assertThat(fee.covered()).containsExactly(ChequeCover.Part.ADMIN);
        ChequeCover.Match all = ChequeCover.match(d("66000"), residential());
        assertThat(all.exact()).isTrue();
        assertThat(all.covered()).containsExactlyInAnyOrder(ChequeCover.Part.ADMIN, ChequeCover.Part.DEPOSIT);
        assertThat(all.rent()).as("the typed rent wins").isEqualByComparingTo("60000");
        assertThat(all.basis(false)).isEqualTo("rent + security deposit + admin fee");
    }

    @Test
    void aDepositPaidAnotherWayIsNeverInTheSheet() {
        ChequeCover.Terms cash = new ChequeCover.Terms(d("60000"), null, 12, false, d("5000"), false, d("1000"),
                false, null, false);
        ChequeCover.Match m = ChequeCover.match(d("66000"), cash);
        assertThat(m.exact()).isFalse();
        // The closest it may be: rent + admin, 5,000 over.
        assertThat(m.covered()).containsExactly(ChequeCover.Part.ADMIN);
        assertThat(m.difference()).isEqualByComparingTo("5000");
    }

    @Test
    void vatOnRentAndOnTheFeeAreInTheirGross() {
        ChequeCover.Terms commercial = new ChequeCover.Terms(d("100000"), null, 12, true, d("10000"), true,
                d("1000"), true, d("500"), true);
        // 105,000 + 1,050 + 525 + 10,000.
        ChequeCover.Match m = ChequeCover.match(d("116575"), commercial);
        assertThat(m.exact()).isTrue();
        assertThat(m.covered()).containsExactlyInAnyOrder(ChequeCover.Part.ADMIN, ChequeCover.Part.PARKING,
                ChequeCover.Part.DEPOSIT);
        assertThat(ChequeCover.match(d("106575"), commercial).covered())
                .containsExactlyInAnyOrder(ChequeCover.Part.ADMIN, ChequeCover.Part.PARKING);
        // The fee without its VAT is not the fee.
        assertThat(ChequeCover.match(d("106000"), commercial).exact()).isFalse();
    }

    @Test
    void monthlyRentKeepsItsRoundingRule_besideTheFees() {
        ChequeCover.Terms monthly = new ChequeCover.Terms(null, d("8166.67"), 12, false, d("5000"), true,
                d("1000"), false, null, false);
        ChequeCover.Match m = ChequeCover.match(d("99000.04"), monthly);
        assertThat(m.exact()).isTrue();
        assertThat(m.rent()).isEqualByComparingTo("98000.04");
        assertThat(m.covered()).containsExactly(ChequeCover.Part.ADMIN);
        ChequeCover.Match off = ChequeCover.match(d("99000.50"), monthly);
        assertThat(off.exact()).isFalse();
        assertThat(off.rent()).as("the typed rule, when nothing adds up").isEqualByComparingTo("98000.00");
    }

    @Test
    void aShortSheetIsReadAgainstTheClosestCombination() {
        ChequeCover.Match m = ChequeCover.match(d("59000"), residential());
        assertThat(m.covered()).isEmpty();
        assertThat(m.difference()).isEqualByComparingTo("-1000");
        assertThat(m.expected()).isEqualByComparingTo("60000");
    }

    // ---- allocate ----

    private static List<ChequeCover.Kind> kinds(List<ChequeCover.RowCover> rows) {
        return rows.stream().map(ChequeCover.RowCover::kind).toList();
    }

    @Test
    void eachChargeOfItsOwnAmountIsItsOwnRow() {
        ChequeCover.Terms t = residential();
        List<ChequeCover.RowCover> rows = ChequeCover.allocate(
                List.of(d("5000"), d("1000"), d("30000"), d("30000")), ChequeCover.match(d("66000"), t), t);
        assertThat(kinds(rows)).containsExactly(ChequeCover.Kind.DEPOSIT, ChequeCover.Kind.FEE,
                ChequeCover.Kind.RENT, ChequeCover.Kind.RENT);
        assertThat(rows.get(1).parts()).containsExactly(ChequeCover.Part.ADMIN);
    }

    @Test
    void aFeeWithNoRowOfItsOwnIsFoldedIntoTheFirstInstalment() {
        ChequeCover.Terms t = residential();
        List<ChequeCover.RowCover> rows = ChequeCover.allocate(
                List.of(d("5000"), d("31000"), d("30000")), ChequeCover.match(d("66000"), t), t);
        assertThat(kinds(rows)).containsExactly(ChequeCover.Kind.DEPOSIT, ChequeCover.Kind.MIXED,
                ChequeCover.Kind.RENT);
        assertThat(rows.get(1).parts()).containsExactly(ChequeCover.Part.ADMIN);
    }

    @Test
    void foldedMoneyLargerThanTheFirstInstalmentRunsOnToTheNext() {
        // Rent 22,000; the 5,000 deposit and 1,000 fee (6,000) folded over the first two cheques.
        ChequeCover.Terms t = new ChequeCover.Terms(d("22000"), null, 12, false, d("5000"), true, d("1000"), false,
                null, false);
        List<BigDecimal> amounts = new java.util.ArrayList<>(List.of(d("4000"), d("4000")));
        for (int i = 0; i < 10; i++) amounts.add(d("2000"));
        List<ChequeCover.RowCover> rows = ChequeCover.allocate(amounts, ChequeCover.match(d("28000"), t), t);
        assertThat(kinds(rows).subList(0, 3)).containsExactly(ChequeCover.Kind.MIXED, ChequeCover.Kind.MIXED,
                ChequeCover.Kind.RENT);
    }

    @Test
    void adminAndParkingTogetherOnOneCheque() {
        ChequeCover.Terms t = new ChequeCover.Terms(d("60000"), null, 12, false, null, true, d("1000"), false,
                d("500"), false);
        List<ChequeCover.RowCover> rows = ChequeCover.allocate(
                List.of(d("1500"), d("30000"), d("30000")), ChequeCover.match(d("61500"), t), t);
        assertThat(kinds(rows)).containsExactly(ChequeCover.Kind.FEE, ChequeCover.Kind.RENT, ChequeCover.Kind.RENT);
        assertThat(rows.get(0).parts()).containsExactly(ChequeCover.Part.ADMIN, ChequeCover.Part.PARKING);
    }

    @Test
    void nothingCoveredIsAllRent() {
        ChequeCover.Terms t = residential();
        List<ChequeCover.RowCover> rows = ChequeCover.allocate(
                List.of(d("5000"), d("55000")), ChequeCover.match(d("60000"), t), t);
        assertThat(kinds(rows)).containsOnly(ChequeCover.Kind.RENT);
    }

    // ---- #556 review M1/M2 ----

    @Test
    void aDepositOfTheRentInstalmentsAmountOnTheSameDayIsTheRowNumberedOutsideTheRentRun() {
        // Rent 4 x 15,000; deposit 15,000 as "DEPOSIT-CHQ" InstallmentNo 5, dated the start date.
        ChequeCover.Terms t = new ChequeCover.Terms(d("60000"), null, 12, false, d("15000"), true, null, false,
                null, false);
        java.time.LocalDate start = java.time.LocalDate.of(2026, 1, 1);
        List<BigDecimal> amounts = List.of(d("15000"), d("15000"), d("15000"), d("15000"), d("15000"));
        // Date order, ties by InstallmentNo: rent 1 and the deposit (5) share the start date.
        List<java.time.LocalDate> dates = List.of(start, start, start.plusMonths(3), start.plusMonths(6),
                start.plusMonths(9));
        List<Integer> numbers = List.of(1, 5, 2, 3, 4);
        ChequeCover.Match m = ChequeCover.match(d("75000"), t, amounts);
        assertThat(m.covered()).containsExactly(ChequeCover.Part.DEPOSIT);
        List<ChequeCover.RowCover> rows = ChequeCover.allocate(amounts, dates, numbers, m, t);
        assertThat(kinds(rows)).containsExactly(ChequeCover.Kind.RENT, ChequeCover.Kind.DEPOSIT,
                ChequeCover.Kind.RENT, ChequeCover.Kind.RENT, ChequeCover.Kind.RENT);
    }

    @Test
    void aDepositNumberedFirstOnTheStartDateKeepsItsRow() {
        // The client's own layout: the deposit is InstallmentNo 1, the rents 2-5.
        ChequeCover.Terms t = new ChequeCover.Terms(d("60000"), null, 12, false, d("15000"), true, null, false,
                null, false);
        java.time.LocalDate start = java.time.LocalDate.of(2026, 1, 1);
        List<BigDecimal> amounts = List.of(d("15000"), d("15000"), d("15000"), d("15000"), d("15000"));
        List<java.time.LocalDate> dates = List.of(start, start, start.plusMonths(3), start.plusMonths(6),
                start.plusMonths(9));
        List<ChequeCover.RowCover> rows = ChequeCover.allocate(amounts, dates, List.of(1, 2, 3, 4, 5),
                ChequeCover.match(d("75000"), t, amounts), t);
        assertThat(kinds(rows)).containsExactly(ChequeCover.Kind.DEPOSIT, ChequeCover.Kind.RENT,
                ChequeCover.Kind.RENT, ChequeCover.Kind.RENT, ChequeCover.Kind.RENT);
    }

    @Test
    void anInexactSheetCoversTheDepositOnlyWhenARowIsOfItsAmount() {
        // Rent 60,000, deposit 5,000 (blank method), rows of 62,600: no 5,000 row, so
        // rent and 2,600 over — not the deposit in the sheet and 2,400 short.
        ChequeCover.Terms t = new ChequeCover.Terms(d("60000"), null, 12, false, d("5000"), true, null, false,
                null, false);
        List<BigDecimal> rows = List.of(d("15650"), d("15650"), d("15650"), d("15650"));
        ChequeCover.Match m = ChequeCover.match(d("62600"), t, rows);
        assertThat(m.covered()).isEmpty();
        assertThat(m.difference()).isEqualByComparingTo("2600");
        // Read from the total alone it would be the other way round.
        assertThat(ChequeCover.match(d("62600"), t).covered()).containsExactly(ChequeCover.Part.DEPOSIT);
    }

    @Test
    void anInexactSheetCoversAFeeThatFitsInOneRowsExcessOverTheTypicalInstalment() {
        // Rent 60,000, admin 1,500, no deposit; rows 10,000 x 5 + 13,300 (63,300): the
        // 13,300 row is an instalment, the fee and 1,800 more.
        ChequeCover.Terms t = new ChequeCover.Terms(d("60000"), null, 12, false, null, true, d("1500"), false,
                null, false);
        List<BigDecimal> rows = List.of(d("13300"), d("10000"), d("10000"), d("10000"), d("10000"), d("10000"));
        ChequeCover.Match m = ChequeCover.match(d("63300"), t, rows);
        assertThat(m.covered()).containsExactly(ChequeCover.Part.ADMIN);
        assertThat(m.difference()).isEqualByComparingTo("1800");
        // The fee rides on the row that holds it, wherever that row falls in date order.
        List<BigDecimal> later = List.of(d("10000"), d("10000"), d("13300"), d("10000"), d("10000"), d("10000"));
        List<ChequeCover.RowCover> covers = ChequeCover.allocate(later, ChequeCover.match(d("63300"), t, later), t);
        assertThat(kinds(covers)).containsExactly(ChequeCover.Kind.RENT, ChequeCover.Kind.RENT,
                ChequeCover.Kind.MIXED, ChequeCover.Kind.RENT, ChequeCover.Kind.RENT, ChequeCover.Kind.RENT);
        assertThat(covers.get(2).parts()).containsExactly(ChequeCover.Part.ADMIN);
    }

    @Test
    void anExcessSmallerThanTheDepositDoesNotHoldIt() {
        // Rent 60,000, deposit 5,000 (blank method); rows 15,000 x 3 + 17,600: an excess
        // of 2,600, too small for the deposit, so rent and 2,600 over.
        ChequeCover.Terms t = new ChequeCover.Terms(d("60000"), null, 12, false, d("5000"), true, null, false,
                null, false);
        List<BigDecimal> rows = List.of(d("15000"), d("15000"), d("15000"), d("17600"));
        ChequeCover.Match m = ChequeCover.match(d("62600"), t, rows);
        assertThat(m.covered()).isEmpty();
        assertThat(m.difference()).isEqualByComparingTo("2600");
    }

    @Test
    void anInexactSheetWithAnExactFeeRowStillCoversTheFee() {
        // Rent + admin, 300 over, with a row of exactly the admin fee.
        ChequeCover.Terms t = residential();
        List<BigDecimal> rows = List.of(d("1000"), d("30150"), d("30150"));
        ChequeCover.Match m = ChequeCover.match(d("61300"), t, rows);
        assertThat(m.covered()).containsExactly(ChequeCover.Part.ADMIN);
        assertThat(m.difference()).isEqualByComparingTo("300");
        // An exact sheet needs no row of its own: the fee folded into an instalment.
        assertThat(ChequeCover.match(d("61000"), t, List.of(d("31000"), d("30000"))).covered())
                .containsExactly(ChequeCover.Part.ADMIN);
    }

    // ---- the VAT columns ----

    @Test
    void aFigureInAVatColumnIsIgnoredAndSaysSo() {
        assertThat(ChequeCover.notABoolean("56800")).isTrue();
        assertThat(ChequeCover.notABoolean(" Yes ")).isFalse();
        assertThat(ChequeCover.notABoolean("")).isFalse();
        assertThat(ChequeCover.boolOr("56800", false)).isFalse();
        assertThat(ChequeCover.boolOr("56800", true)).isTrue();
        assertThat(ChequeCover.ignoredSentence("RentVatApplicable", "56800", false)).isEqualTo(
                "RentVatApplicable should be Yes/No; '56800' was ignored, so VAT on rent follows the property type"
                        + " (residential: no VAT)");
        assertThat(ChequeCover.ignoredSentence("AdminFeeVatApplicable", "x", true)).isEqualTo(
                "AdminFeeVatApplicable should be Yes/No; 'x' was ignored, so VAT on the admin fee follows the"
                        + " property type (commercial: 5% VAT)");
        assertThat(Set.of(ChequeCover.ignoredSentence("SecurityDepositVatApplicable", "9", true)))
                .containsExactly("SecurityDepositVatApplicable should be Yes/No; '9' was ignored (a security"
                        + " deposit never carries VAT)");
    }
}
