package com.datagami.rentaxis.domain.entity.enums;

import java.util.List;

/**
 * Where the chase of a returned cheque stands (changeset 231, client meeting 16 Dec 2026). Set by staff on the
 * Returned view; null until someone sets one, which Home reads as "Pending".
 */
public enum ChequeFollowUpStatus {
    PENDING_FOLLOW_UP,
    IN_PROGRESS,
    PROMISE_TO_PAY,
    LEGAL_NOTICE,
    LEGAL_CASE,
    RESOLVED;

    /**
     * Most urgent first: a building's cheque-return status on Home is the first of these among its open returns,
     * where {@code null} (nobody has set a status yet) ranks after the legal ones and a follow-up still to make.
     */
    public static final List<ChequeFollowUpStatus> URGENCY =
            java.util.Arrays.asList(LEGAL_CASE, LEGAL_NOTICE, PENDING_FOLLOW_UP, null, PROMISE_TO_PAY, IN_PROGRESS, RESOLVED);

    /** A legal case on Home's Brief: a legal notice served or a case filed. */
    public boolean legal() {
        return this == LEGAL_NOTICE || this == LEGAL_CASE;
    }
}
