package com.datagami.rentaxis.api.dto.settlement;

import com.datagami.rentaxis.api.validation.Money;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Plan A7: the tenant paid the balance a finalised settlement left on the rent
 * receivable.
 *
 * @param mode         CASH, TRANSFER or PDC (a cheque); ONLINE is refused
 * @param amount       at most what is still open on the settlement's balance-due row
 * @param date         the day the money (or the cheque) was received; not after today
 * @param accountId    cash or transfer: the bank or cash leaf it went into; null for the
 *                     register's default. Ignored for a cheque, which is banked later.
 * @param chequeNumber a cheque's number (required for PDC)
 * @param chequeDate   the date on the cheque; defaults to {@code date}
 * @param bankName     the drawer's bank, for a cheque or a transfer
 * @param notes        free text, kept on the receipt (and on the lease event for a cheque)
 * @param notOnStatement cash or transfer only: the user confirms the receipt is not on a
 *                     bank statement already imported (F14-20), when the bank lock asks
 * @param routingNumber a cheque's MICR routing number (9 digits; required for PDC, changeset 210)
 * @param accountNo    a cheque's MICR account number (required for PDC, changeset 210)
 */
public record SettlementPaymentRequest(ChequeMode mode,
                                       @Money(positive = true) BigDecimal amount,
                                       LocalDate date,
                                       UUID accountId,
                                       String chequeNumber,
                                       LocalDate chequeDate,
                                       String bankName,
                                       String notes,
                                       Boolean notOnStatement,
                                       String routingNumber,
                                       String accountNo) {

    public SettlementPaymentRequest(ChequeMode mode, BigDecimal amount, LocalDate date, UUID accountId,
                                    String chequeNumber, LocalDate chequeDate, String bankName, String notes,
                                    Boolean notOnStatement) {
        this(mode, amount, date, accountId, chequeNumber, chequeDate, bankName, notes, notOnStatement, null, null);
    }

    /** Without the "not on the statement" confirmation. */
    public SettlementPaymentRequest(ChequeMode mode, BigDecimal amount, LocalDate date, UUID accountId,
                                    String chequeNumber, LocalDate chequeDate, String bankName, String notes) {
        this(mode, amount, date, accountId, chequeNumber, chequeDate, bankName, notes, null);
    }

    /** The same payment with a cheque's MICR routing and account numbers. */
    public SettlementPaymentRequest withMicr(String routing, String account) {
        return new SettlementPaymentRequest(mode, amount, date, accountId, chequeNumber, chequeDate, bankName, notes,
                notOnStatement, routing, account);
    }
}
