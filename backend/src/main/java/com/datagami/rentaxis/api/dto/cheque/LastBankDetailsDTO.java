package com.datagami.rentaxis.api.dto.cheque;

import java.time.LocalDate;

/**
 * The bank details a renter last paid from: the bank named on the cheque and the
 * routing and account numbers on its MICR line (client ask 14 Dec 2026). Offered,
 * never applied unasked, when the renter's next contract or charge takes cheques.
 *
 * @param chequeDate the date of the cheque they were read off, so the screen can say how recent they are
 */
public record LastBankDetailsDTO(String payeeBank, String routingNumber, String draweeAccountNo,
                                 LocalDate chequeDate) {
}
