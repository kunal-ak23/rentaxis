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
 * @param amount       at most what the receivable still carries on the contract
 * @param date         the day the money (or the cheque) was received; not after today
 * @param accountId    cash or transfer: the bank or cash leaf it went into; null for the
 *                     register's default. Ignored for a cheque, which is banked later.
 * @param chequeNumber a cheque's number (required for PDC)
 * @param chequeDate   the date on the cheque; defaults to {@code date}
 * @param bankName     the drawer's bank, for a cheque or a transfer
 * @param notes        free text, kept on the receipt
 */
public record SettlementPaymentRequest(ChequeMode mode,
                                       @Money(positive = true) BigDecimal amount,
                                       LocalDate date,
                                       UUID accountId,
                                       String chequeNumber,
                                       LocalDate chequeDate,
                                       String bankName,
                                       String notes) {
}
