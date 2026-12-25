package com.datagami.rentaxis.api.dto.cheque;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** Changeset 235: the day a returned cheque came back from the bank (null when cleared), who set it and when. */
public record ChequeReceivedBackDTO(UUID chequeId, LocalDate receivedBackOn, Instant setAt, String setByName) {
}
