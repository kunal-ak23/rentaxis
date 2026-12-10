package com.datagami.rentaxis.api.dto;

import java.math.BigDecimal;
import java.time.LocalDate;

public record ExtractedChequeDTO(
        String chequeNumber,
        String bankName,
        String payerName,
        /* The name on the "Pay" / "ادفعوا لأمر" line (owner ruling 2026-09-29); null if unreadable. */
        String payeeName,
        LocalDate chequeDate,
        BigDecimal amount,
        Confidence confidence,
        /* Changeset 208: the account the cheque is drawn on (the drawer's account number, often
           in the MICR line at the foot of the cheque); null if unreadable. */
        String draweeAccountNo,
        /* Changeset 210: the bank routing number on the MICR line (UAE: 9 digits, bank +
           branch); null if unreadable or not 9 digits. */
        String routingNumber
) {
    public enum Confidence { HIGH, MEDIUM, LOW }

    /** Without the routing number: the shape before it was read. */
    public ExtractedChequeDTO(String chequeNumber, String bankName, String payerName, String payeeName,
                              LocalDate chequeDate, BigDecimal amount, Confidence confidence, String draweeAccountNo) {
        this(chequeNumber, bankName, payerName, payeeName, chequeDate, amount, confidence, draweeAccountNo, null);
    }

    /** Without the drawee account: the shape before it was read. */
    public ExtractedChequeDTO(String chequeNumber, String bankName, String payerName, String payeeName,
                              LocalDate chequeDate, BigDecimal amount, Confidence confidence) {
        this(chequeNumber, bankName, payerName, payeeName, chequeDate, amount, confidence, null, null);
    }

    /** Without a payee: the shape before the payee was read. */
    public ExtractedChequeDTO(String chequeNumber, String bankName, String payerName,
                              LocalDate chequeDate, BigDecimal amount, Confidence confidence) {
        this(chequeNumber, bankName, payerName, null, chequeDate, amount, confidence, null, null);
    }
}
