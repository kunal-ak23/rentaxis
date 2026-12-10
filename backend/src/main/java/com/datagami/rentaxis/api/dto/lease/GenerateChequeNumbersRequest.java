package com.datagami.rentaxis.api.dto.lease;

import jakarta.validation.constraints.NotBlank;

/**
 * The first cheque number off the renter's book; the grid counts up from it.
 *
 * <p>A record rather than a bare string parameter so the zero-padding survives:
 * "000028" in a JSON string is six characters, where a number would arrive as 28
 * and be written back to the bank as a different cheque.</p>
 */
/*
 * Changeset 210: optionally the MICR line's routing and account numbers too, written on
 * every PDC row being numbered that has neither — one cheque book is one account. Blank
 * leaves the rows' own values; given, both must be well formed ({@code ChequeMicr}).
 */
public record GenerateChequeNumbersRequest(@NotBlank String startingNumber,
                                           @jakarta.validation.constraints.Size(max = 20) String routingNumber,
                                           @jakarta.validation.constraints.Size(max = 50) String accountNo) {
    public GenerateChequeNumbersRequest(String startingNumber) {
        this(startingNumber, null, null);
    }
}
