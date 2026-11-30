package com.datagami.rentaxis.api.dto.ledger;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * One account's ledger over a date range. Balances are signed debit-positive:
 * {@code openingBalance} carries everything before the range, {@code closingBalance}
 * is the running balance after the last row. {@code truncated} says the account had
 * more rows in the range than the query returns. {@code accountNameAr} is the
 * account's Arabic name, null when it has none. {@code notLoaded}: a multi-account
 * ledger reached its row ceiling before this account, so it carries no rows (and
 * {@code truncated} is set too); the screen names such accounts instead of
 * silently leaving them out.
 */
public record AccountLedgerDTO(
        UUID accountId,
        String accountCode,
        String accountName,
        String accountType,
        BigDecimal openingBalance,
        List<LedgerRowDTO> rows,
        BigDecimal totalDebit,
        BigDecimal totalCredit,
        BigDecimal closingBalance,
        boolean truncated,
        String accountNameAr,
        boolean notLoaded) {

    public AccountLedgerDTO(UUID accountId, String accountCode, String accountName, String accountType,
                            BigDecimal openingBalance, List<LedgerRowDTO> rows, BigDecimal totalDebit,
                            BigDecimal totalCredit, BigDecimal closingBalance, boolean truncated, String accountNameAr) {
        this(accountId, accountCode, accountName, accountType, openingBalance, rows, totalDebit, totalCredit,
                closingBalance, truncated, accountNameAr, false);
    }

    /** Without an Arabic name: for callers (and golden-ledger fixtures) that have none to give. */
    public AccountLedgerDTO(UUID accountId, String accountCode, String accountName, String accountType,
                            BigDecimal openingBalance, List<LedgerRowDTO> rows, BigDecimal totalDebit,
                            BigDecimal totalCredit, BigDecimal closingBalance, boolean truncated) {
        this(accountId, accountCode, accountName, accountType, openingBalance, rows, totalDebit, totalCredit,
                closingBalance, truncated, null);
    }
}
