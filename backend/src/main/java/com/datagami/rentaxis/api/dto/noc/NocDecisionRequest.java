package com.datagami.rentaxis.api.dto.noc;

import jakarta.validation.constraints.Size;

/** A check note, or the reason for a rejection (required there). */
public record NocDecisionRequest(@Size(max = 2000) String note) {
}
