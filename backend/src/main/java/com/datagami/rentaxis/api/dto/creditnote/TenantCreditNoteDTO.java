package com.datagami.rentaxis.api.dto.creditnote;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A posted tenant credit note: its {@code SCN} journal, the net, the VAT credited back
 * and the total taken off the tenant's receivable, and the tax credit note that
 * documents the VAT (null when the credit carries none).
 */
public record TenantCreditNoteDTO(UUID journalId, String entryNumber, LocalDate entryDate, UUID leaseId,
                                  UUID accountId, BigDecimal amount, BigDecimal vat, BigDecimal total,
                                  String narration, UUID taxCreditNoteId, String taxCreditNoteNumber) {
}
