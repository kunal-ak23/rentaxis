package com.datagami.rentaxis.domain.entity.enums;

public enum DeductionCategory {
    UNPAID_RENT,
    PENALTIES,
    PROPERTY_DAMAGE,
    EARLY_TERMINATION_FEE,
    CLEANING,
    UTILITY_ARREARS,
    KEY_REPLACEMENT,
    /** Plan A7: the charge for pulling a cheque back from the bank (e.g. AED 500). */
    CHEQUE_PULLBACK,
    /** Vacating SOP: notice given less than the threshold before expiry costs N days' rent. */
    NOTICE_PENALTY,
    OTHER
}
