package com.datagami.rentaxis.domain.entity.enums;

/** Journal number prefixes. Match PACT's vocabulary so the client's accountant recognises them (spec §3). */
public enum JournalDocType {
    PCN,  // F14-40: supplier credit note (our debit note)
    TCO,  // tenancy contract posting
    TCR,  // contract reversal / unearned rent on termination
    PDR,  // PDC registered
    CRT,  // cheque cleared / receipt realised
    CBR,  // cheque bounced / returned
    CIL,  // monthly income recognition
    RCP,  // cash/online receipt
    STL,  // settlement
    PEN,  // penalty
    PISR, // purchase / service invoice
    BPV,  // bank / cash payment voucher
    OB,   // opening balance
    JV,   // manual journal
    VTP,  // VAT tax point: deferred output VAT becomes due (spec 2026-09-24 §1)
    BPC,  // issued (supplier) cheque presented: Dr PDC_PAYABLE / Cr bank (finance-ops spec §2)
    BNK,  // a bank-only item booked from a statement line: charges, interest, unidentified receipt (§3)
    YEC,  // year-end close: income and expense into Retained Earnings (spec 2026-09-24 §3)
    TCC,  // tenancy contract credit: a mid-term reduction's credit addendum (F14-32)
    BDW,  // bad-debt write-off: Dr bad debts / Cr rent receivable (F14-38)
    BDR,  // bad debt recovered: Dr bank / Cr bad debts recovered (F14-38)
    SCN,  // sales (tenant) credit note, the first series: kept for any entry already numbered SCN-yy/n; new ones are CRN
    DRN,  // tenant debit note: Dr the contract's receivable / Cr income (+ Output VAT). Its own series, not JV's (client, 20 Dec 2026)
    CRN;  // tenant credit note: Dr income (+ Output VAT) / Cr the contract's receivable

    /** A tenant credit note, whichever series numbered it. */
    public boolean isTenantCreditNote() {
        return this == CRN || this == SCN;
    }
}
