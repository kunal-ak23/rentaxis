package com.datagami.rentaxis.domain.entity.enums;

/**
 * Why the tenant is leaving, as the three cases of the final settlement brief name it.
 * Derived from the contract when the request is made and editable by the requester.
 */
public enum NocReason {
    /** The contract ran to its end and the tenant moved out. */
    NORMAL_VACATING,
    /** The contract was terminated early. */
    TERMINATION,
    /** The tenant stayed after the end (held over) and was charged for the extra days. */
    OVERSTAY
}
