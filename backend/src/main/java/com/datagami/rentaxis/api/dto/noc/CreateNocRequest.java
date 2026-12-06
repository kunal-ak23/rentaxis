package com.datagami.rentaxis.api.dto.noc;

import com.datagami.rentaxis.domain.entity.enums.NocReason;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/** A request for a NOC; reason and move-out date default to what the contract says when left out. */
public record CreateNocRequest(NocReason reason, LocalDate moveOutDate, @Size(max = 2000) String notes) {
}
