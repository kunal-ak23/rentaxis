package com.datagami.rentaxis.domain.entity.enums;

public enum DocumentType {
    CONTRACT,
    /**
     * The signed contract re-issued at posting with the organisation's digital
     * stamp (Kunal, 2026-09-28). A separate document: the CONTRACT the renter
     * signed is never changed. At most one per lease (changeset 158).
     */
    EXECUTED_COPY,
    ADDENDUM,
    SIGNATURE_DOC,
    ID_PROOF,
    CHEQUE_SCANS,
    /** A No Objection Certificate issued on approval of a NOC request (changeset 201). */
    NOC,
    /** A NOC that was revoked (changeset 206): kept on file for the landlord, hidden from the renter. */
    NOC_REVOKED,
    /** A separate parking contract for one additional bay rented on the contract (changeset 219). */
    PARKING_CONTRACT
}
