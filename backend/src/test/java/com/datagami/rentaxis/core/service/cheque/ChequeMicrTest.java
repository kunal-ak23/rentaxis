package com.datagami.rentaxis.core.service.cheque;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Changeset 210: the MICR line's routing (9 digits) and account (6 to 23 digits) numbers. */
class ChequeMicrTest {

    @Test
    void separatorsAreDroppedAndLeadingZerosKept() {
        assertThat(ChequeMicr.normalize(" 033-020 010 ")).isEqualTo("033020010");
        assertThat(ChequeMicr.normalize("   ")).isNull();
        assertThat(ChequeMicr.normalize(null)).isNull();
    }

    @Test
    void theRoutingNumberIsExactlyNineDigits() {
        assertThat(ChequeMicr.routingProblem("033020010")).isNull();
        assertThat(ChequeMicr.routingProblem("03302001")).contains("exactly 9 digits");
        assertThat(ChequeMicr.routingProblem("0330200100")).contains("exactly 9 digits");
        assertThat(ChequeMicr.routingProblem("03302001A")).contains("exactly 9 digits");
        assertThat(ChequeMicr.routingProblem("")).isNull();
    }

    @Test
    void theAccountNumberIsSixToTwentyThreeDigits() {
        assertThat(ChequeMicr.accountProblem("012345")).isNull();
        assertThat(ChequeMicr.accountProblem("12345678901234567890123")).isNull();
        assertThat(ChequeMicr.accountProblem("12345")).contains("6 to 23 digits");
        assertThat(ChequeMicr.accountProblem("123456789012345678901234")).contains("6 to 23 digits");
        assertThat(ChequeMicr.accountProblem("XXXX1234")).contains("6 to 23 digits");
    }

    @Test
    void requiredAsksForBothAndOptionalOnlyForTheirForm() {
        assertThat(ChequeMicr.problems(null, null, false)).isEmpty();
        assertThat(ChequeMicr.problems(null, null, true))
                .containsExactly(ChequeMicr.ROUTING_REQUIRED, ChequeMicr.ACCOUNT_REQUIRED);
        assertThat(ChequeMicr.problems("033020010", "0190000000001", true)).isEmpty();
        assertThatThrownBy(() -> ChequeMicr.check("Row 2: ", "1", null, false))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageStartingWith("Row 2: routing number must be exactly 9 digits");
    }

    @Test
    void onlyAChequeCarriesARoutingNumber() {
        assertThat(ChequeMicr.forMode(ChequeMode.PDC, "033 020 010")).isEqualTo("033020010");
        assertThat(ChequeMicr.forMode(null, "033020010")).isEqualTo("033020010");
        assertThat(ChequeMicr.forMode(ChequeMode.CASH, "033020010")).isNull();
        assertThat(ChequeMicr.forMode(ChequeMode.TRANSFER, "033020010")).isNull();
    }
}
