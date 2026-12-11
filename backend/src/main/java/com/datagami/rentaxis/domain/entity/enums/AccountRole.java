package com.datagami.rentaxis.domain.entity.enums;

/** Abstract account purposes. Posting rules speak roles; AccountResolver maps (role, property) to a leaf. Spec §5.1. */
public enum AccountRole {
    RENT_RECEIVABLE, ADVANCE_RENT, RENTAL_INCOME, PDC_RECEIVABLE, BANK,
    SECURITY_DEPOSIT, ADMIN_FEE, PARKING_INCOME, PARKING_DEPOSIT, COOLING_CHARGES,
    MAINTENANCE_CHARGES, RENT_PENALTY, CHEQUE_RETURN_PENALTY, OTHER_INCOME,
    FORFEITED_INCOME, DISCOUNT_ALLOWED, ROUNDING_OFF, CASH, OUTPUT_VAT, INPUT_VAT,
    OPENING_BALANCE_DIFFERENCE,
    /** "Output VAT – not yet due" (spec 2026-09-24 §1): VAT charged on a contract whose instalment has not reached its tax point. */
    OUTPUT_VAT_DEFERRED,
    /** Finance-ops spec §2: post-dated cheques we issued and the bank has not paid yet (B-02-001). */
    PDC_PAYABLE,
    /** Finance-ops spec §3: bank charges booked from a statement line (D-02-003). */
    BANK_CHARGES,
    /** Finance-ops spec §3: interest the bank credits (C-02-001). */
    BANK_INTEREST_INCOME,
    /** Finance-ops spec §3: receipts on a statement nobody has identified yet (B-01-06). */
    BANK_SUSPENSE,
    /** F14-36: deposit refunds a finalized settlement owes renters, until a payment voucher pays them (B-01-07). */
    RENTER_REFUND_PAYABLE,
    /** F14-18: periodic fees (parking, cooling, service charge) billed for the term and not yet earned (B-01-08). */
    UNEARNED_CHARGES,
    /** Spec 2026-09-24 §3: the year-end close's equity leaf (F-03); lines carry the property dimension. */
    RETAINED_EARNINGS,
    /**
     * F15-11: inter-property clearing (A-02-06), one leaf per property. A journal whose
     * lines span properties posts a clearing leg in each, so every property's trial
     * balance nets to zero and the clearing leaves net to zero company-wide.
     */
    INTERPROPERTY_CLEARING,
    /** F14-38: a renter's unrecoverable balance written off (D-02-004); lines carry the property. */
    BAD_DEBT,
    /** F14-38: money later recovered on a written-off debt, other income (C-02-002); lines carry the property. */
    BAD_DEBT_RECOVERED,
    /**
     * S16-14: the previous owner's position on a building bought after go-live — due
     * from (Dr) or to (Cr) the vendor, one leaf per acquired property under A-02-07,
     * settled against the purchase price by a JV.
     */
    ACQUISITION_CLEARING,
    /**
     * Follow-up ruling R5: utilities recovered at cost (PASS_THROUGH) billed for the
     * term and held until each month's recovery releases them to the Utilities
     * expense leaf (B-01-09 "Utilities recoverable (held)"). Used by leases posted
     * after changeset 179; a segment posted before it keeps the B-01-08 leaf it
     * recorded, so nothing already on the books moves.
     */
    UTILITIES_RECOVERABLE,
    /** Booking fees for amenities (C-01-02 "Amenity Income - {property}"); a bay or amenity may name another income leaf. */
    AMENITY_INCOME,
    /**
     * Client answers #4/#6/#8 (11 Dec 2026): a bay rented on a contract beyond the free
     * bays attached to the unit (C-01-01 "Additional Parking Fee - {property}"), earned
     * over the bay's period. PARKING_INCOME stays the PACT "Additional Parking" leaf the
     * older Parking Fee type and bay bookings credit.
     */
    ADDITIONAL_PARKING_INCOME;

    /** Roles that are normally per-property (template rows). The rest default to tenant-level mappings. */
    public boolean isPropertyScoped() {
        return switch (this) {
            case DISCOUNT_ALLOWED, ROUNDING_OFF, CASH, OUTPUT_VAT, INPUT_VAT, OPENING_BALANCE_DIFFERENCE,
                 OUTPUT_VAT_DEFERRED, PDC_PAYABLE,
                 BANK_CHARGES, BANK_INTEREST_INCOME, BANK_SUSPENSE, RENTER_REFUND_PAYABLE, UNEARNED_CHARGES, UTILITIES_RECOVERABLE, RETAINED_EARNINGS,
                 BAD_DEBT, BAD_DEBT_RECOVERED -> false;
            default -> true;
        };
    }
}
