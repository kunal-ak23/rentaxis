package com.datagami.rentaxis.api.dto.cheque;

import com.datagami.rentaxis.domain.entity.enums.ChequeFollowUpStatus;
import jakarta.validation.constraints.Size;

/** Set (or, with a null status, clear) a returned cheque's follow-up status, with an optional note. */
public record SetChequeFollowUpRequest(ChequeFollowUpStatus status, @Size(max = 500) String note) {
}
