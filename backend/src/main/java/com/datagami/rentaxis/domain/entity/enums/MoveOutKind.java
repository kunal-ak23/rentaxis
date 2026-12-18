package com.datagami.rentaxis.domain.entity.enums;

/**
 * The two move-outs of the client's vacating SOP: the tenant leaves at the end of the
 * contract (normal vacating, the 60-day notice rule) or before it (early termination,
 * a one- or two-month penalty and a charge for the cheques pulled back).
 */
public enum MoveOutKind {
    NORMAL_VACATING,
    EARLY_TERMINATION
}
