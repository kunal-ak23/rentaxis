package com.datagami.rentaxis.domain.entity.enums;

/**
 * Where a move-out case stands. The requester drafts and submits it; accounts approve it
 * (someone other than the submitter) or send it back. An approved case has placed its
 * charges on the contract's settlement; they post when the settlement is finalised.
 */
public enum MoveOutCaseStatus {
    DRAFT,
    SUBMITTED,
    /** Sent back by accounts with a reason; editable and submittable again. */
    REJECTED,
    APPROVED,
    CANCELLED;

    /** The requester may still change it. */
    public boolean isEditable() {
        return this == DRAFT || this == REJECTED;
    }

    /** Not yet decided by accounts: its penalty is not on the settlement. */
    public boolean isOpen() {
        return this == DRAFT || this == SUBMITTED || this == REJECTED;
    }
}
