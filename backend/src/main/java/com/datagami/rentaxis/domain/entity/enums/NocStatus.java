package com.datagami.rentaxis.domain.entity.enums;

/**
 * Where a No Objection Certificate request stands (final settlement brief, 4 Dec 2026):
 * request, then check, then approval, each by a different person. {@code APPROVED} is
 * the NOC issued; {@code REJECTED} can happen at either open step and ends the request.
 */
public enum NocStatus {
    REQUESTED,
    CHECKED,
    APPROVED,
    REJECTED;

    /** Still waiting for a check or an approval. */
    public boolean isOpen() {
        return this == REQUESTED || this == CHECKED;
    }
}
