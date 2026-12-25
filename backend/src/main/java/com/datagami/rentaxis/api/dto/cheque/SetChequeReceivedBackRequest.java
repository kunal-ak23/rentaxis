package com.datagami.rentaxis.api.dto.cheque;

import java.time.LocalDate;

/** Changeset 235: set (or, with a null date, clear) the day a returned cheque came back from the bank. */
public record SetChequeReceivedBackRequest(LocalDate date) {
}
