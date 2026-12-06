package com.datagami.rentaxis.api.dto.creditnote;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A credit note to a tenant on a contract: a goodwill rent reduction, or a charge
 * raised in error taken back. It lowers what the tenant owes by {@code amount}
 * (net), plus the VAT on it when {@code vatable}, against the income account picked.
 *
 * @param entryDate the credit note's date; null = today. The manual-date window applies.
 * @param accountId the active income leaf to debit: the contract property's own, or a shared one.
 * @param amount    the net credit, before VAT.
 * @param vatable   5 % output VAT credited back on top (with a tax credit note); null = the
 *                  contract's own VAT setting. Refused on a contract without VAT.
 * @param narration the reason; printed on the journal and the tenant ledger.
 */
public record TenantCreditNoteRequest(LocalDate entryDate,
                                      @NotNull UUID accountId,
                                      @NotNull @DecimalMin(value = "0.00", inclusive = false)
                                      @com.datagami.rentaxis.api.validation.Money(positive = true)
                                      BigDecimal amount,
                                      Boolean vatable,
                                      @NotBlank String narration) {
}
