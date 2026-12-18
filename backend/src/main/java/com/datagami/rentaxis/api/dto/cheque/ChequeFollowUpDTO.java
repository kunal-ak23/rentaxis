package com.datagami.rentaxis.api.dto.cheque;

import com.datagami.rentaxis.domain.entity.enums.ChequeFollowUpStatus;

import java.time.Instant;
import java.util.UUID;

/** One change of a returned cheque's follow-up status (changeset 231): to what (null: cleared), why, who, when. */
public record ChequeFollowUpDTO(UUID id, UUID chequeId, ChequeFollowUpStatus status, String note, UUID setBy,
                                String setByName, Instant setAt) {
}
