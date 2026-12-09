package com.datagami.rentaxis.core.service.bank;

import org.junit.jupiter.api.Test;

import static com.datagami.rentaxis.core.service.bank.DraweeAccount.Verdict.DIFFERENT;
import static com.datagami.rentaxis.core.service.bank.DraweeAccount.Verdict.SAME;
import static com.datagami.rentaxis.core.service.bank.DraweeAccount.Verdict.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * How a statement's drawee account is compared with the one on a cheque. DIFFERENT keeps
 * a pair from ever being made automatically, so whatever cannot be read as the same
 * account is DIFFERENT (or UNKNOWN): a pair missed, never a wrong one.
 */
class DraweeAccountTest {

    static final String PAYER = "0111222333";
    /** PAYER's account at bank code 033 as a UAE IBAN (check digits 41). */
    static final String PAYER_IBAN = "AE41 0330 0000 0011 1222 333";

    @Test
    void aUaeIbanIsComparedOnItsAccountPart() {
        assertThat(DraweeAccount.compare(PAYER_IBAN, PAYER)).isEqualTo(SAME);
        assertThat(DraweeAccount.compare(PAYER, "AE410330000000111222333")).isEqualTo(SAME);
        assertThat(DraweeAccount.compare(PAYER_IBAN, "0111-222-333")).isEqualTo(SAME);
        assertThat(DraweeAccount.compare(PAYER_IBAN, PAYER_IBAN.replace(" ", ""))).isEqualTo(SAME);
        // Another account number at the same bank.
        assertThat(DraweeAccount.compare(PAYER_IBAN, "0444555666")).isEqualTo(DIFFERENT);
        // Two IBANs are compared whole: the same account number at another bank is another account.
        assertThat(DraweeAccount.compare(PAYER_IBAN, "AE350330000000444555666")).isEqualTo(DIFFERENT);
    }

    @Test
    void anIbanThatIsNotAValidUaeOneIsNeverTakenForTheAccount() {
        // Check digits that fail mod 97 (a misread): not read as an IBAN, so DIFFERENT.
        assertThat(DraweeAccount.compare("AE42 0330 0000 0011 1222 333", PAYER)).isEqualTo(DIFFERENT);
        // Another country's IBAN ending in the same digits.
        assertThat(DraweeAccount.compare("GB29NWBK60161300111222333", PAYER)).isEqualTo(DIFFERENT);
        // A number with letters in it is never matched to an IBAN's account part.
        assertThat(DraweeAccount.compare(PAYER_IBAN, "A111222333")).isEqualTo(DIFFERENT);
    }

    @Test
    void aNumberMaskedInTheMiddleIsAMissedPairNeverAWrongOne() {
        // X in the middle is not read as a mask: the key keeps the letters, so it never equals
        // the cheque's number. DIFFERENT: the pair is left to the accountant.
        assertThat(DraweeAccount.compare("0111XXX333", PAYER)).isEqualTo(DIFFERENT);
        assertThat(DraweeAccount.compare("0111XXX333", "0111999333")).isEqualTo(DIFFERENT);
        // Asterisks in the middle are a mask; three visible digits are too few to say anything.
        assertThat(DraweeAccount.compare("0111***333", PAYER)).isEqualTo(UNKNOWN);
        // A leading mask compares the digits it shows (unchanged), also against an IBAN.
        assertThat(DraweeAccount.compare("XXXXXX2333", PAYER_IBAN)).isEqualTo(SAME);
        assertThat(DraweeAccount.compare("XXXXXX5666", PAYER_IBAN)).isEqualTo(DIFFERENT);
    }
}
