package com.datagami.rentaxis.core.service.ledger;

import com.datagami.rentaxis.api.dto.ledger.AccountLedgerDTO;
import com.datagami.rentaxis.api.dto.ledger.LedgerRowDTO;
import com.datagami.rentaxis.api.dto.ledger.TrialBalanceRowDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.core.util.Search;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.Vendor;
import com.datagami.rentaxis.domain.repository.AccountRepository;
import com.datagami.rentaxis.domain.repository.JournalLineRepository;
import com.datagami.rentaxis.domain.repository.JournalLineRepository.BalanceRow;
import com.datagami.rentaxis.domain.repository.JournalLineRepository.CounterRow;
import com.datagami.rentaxis.domain.repository.JournalLineRepository.LineRow;
import com.datagami.rentaxis.domain.repository.JournalLineRepository.OpeningRow;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.repository.VendorRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Read side of the ledger (spec §6): one account's ledger with a running balance,
 * the general ledger, a renter's or vendor's ledger, and the trial balance.
 *
 * <p>Every balance is signed debit-positive, so a credit-balance account (advance
 * rent, a deposit) reads negative and the trial balance's debit and credit columns
 * still add up to the same number.</p>
 */
@Service
@Transactional(readOnly = true)
public class LedgerQueryService {

    /** A ledger page is printed, not streamed; beyond this the caller has to narrow the range. */
    public static final int MAX_ROWS = 5000;

    /**
     * Ceiling across a whole multi-account response. One account is capped at MAX_ROWS,
     * but a general ledger over every active leaf would otherwise multiply that by the
     * size of the chart of accounts and build the lot in memory.
     */
    public static final int MAX_TOTAL_ROWS = 20_000;

    /** The most accounts one General Ledger request may name (the screen's picker cap). */
    public static final int MAX_ACCOUNTS = 100;

    /**
     * {@code effectiveProperty}: filter on coalesce(line property, account property)
     * instead of the line dimension alone — the P&L's rule (finance-ops spec §1), so
     * a drill-down from a P&L cell lists every line that cell sums.
     *
     * <p>{@code propertyIds}: several properties at once (the General Ledger's
     * multi-select, client feedback of 27 Nov); {@code propertyId} is the one-property
     * form older callers pass, and the two are merged ({@link #properties()}).
     * {@code hideReversed}: leave out both legs of every reversal whose counterpart is
     * also dated on or before {@code to} (see {@code JournalLineRepository}).</p>
     */
    public record LedgerFilter(LocalDate from, LocalDate to, UUID propertyId, UUID unitId, UUID leaseId, UUID renterId,
                               boolean effectiveProperty, List<UUID> propertyIds, boolean hideReversed) {
        public LedgerFilter {
            propertyIds = propertyIds == null ? List.of()
                    : propertyIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        }

        public LedgerFilter(LocalDate from, LocalDate to, UUID propertyId, UUID unitId, UUID leaseId, UUID renterId,
                            boolean effectiveProperty) {
            this(from, to, propertyId, unitId, leaseId, renterId, effectiveProperty, List.of(), false);
        }

        public LedgerFilter(LocalDate from, LocalDate to, UUID propertyId, UUID unitId, UUID leaseId, UUID renterId) {
            this(from, to, propertyId, unitId, leaseId, renterId, false);
        }

        /** Every property the filter names ({@code propertyId} first), de-duplicated; empty = all properties. */
        public List<UUID> properties() {
            LinkedHashSet<UUID> all = new LinkedHashSet<>();
            if (propertyId != null) all.add(propertyId);
            all.addAll(propertyIds);
            return List.copyOf(all);
        }

        LedgerFilter normalised() {
            LocalDate f = from == null ? LocalDate.of(2000, 1, 1) : from;
            LocalDate t = to == null ? LocalDate.of(2099, 12, 31) : to;
            if (t.isBefore(f)) throw new BusinessRuleViolationException("'to' must not be before 'from'");
            return withRange(f, t);
        }

        LedgerFilter withRange(LocalDate f, LocalDate t) {
            return new LedgerFilter(f, t, propertyId, unitId, leaseId, renterId, effectiveProperty, propertyIds, hideReversed);
        }
    }

    private final JournalLineRepository lines;
    private final AccountRepository accounts;
    private final VendorRepository vendors;
    private final UnitRepository units;

    /** {@link #MAX_TOTAL_ROWS}; package-private so a test can reach the ceiling without 20,000 postings. */
    int totalRowCeiling = MAX_TOTAL_ROWS;

    public LedgerQueryService(JournalLineRepository lines, AccountRepository accounts, VendorRepository vendors,
                              UnitRepository units) {
        this.lines = lines; this.accounts = accounts; this.vendors = vendors; this.units = units;
    }

    /**
     * Whether {@link #accountLedger} can read this account — the same lookup it makes,
     * answered instead of thrown, for callers that must not mark their transaction
     * rollback-only on a dangling account id.
     */
    public boolean accountExists(UUID accountId) {
        return accountId != null && accounts.findById(accountId).isPresent();
    }

    /**
     * One account's balance on a lease's dimension through the end of {@code at}, debit-positive —
     * a single aggregate, never truncated (an as-of report asks it once per lease).
     */
    public BigDecimal leaseBalanceThrough(UUID accountId, UUID leaseId, LocalDate at) {
        return lines.balancesBefore(TenantContextHolder.getTenantId(), List.of(accountId), at.plusDays(1),
                true, Search.scopeIds(List.of()), null, leaseId, null, false, false).stream()
                .findFirst().map(OpeningRow::getBalance).map(LedgerQueryService::orZero).orElse(BigDecimal.ZERO);
    }

    public AccountLedgerDTO accountLedger(UUID accountId, LedgerFilter filter) {
        LedgerFilter f = filter.normalised();
        Account account = accounts.findById(accountId).orElseThrow(() -> new NotFoundException("Account not found"));
        return build(account, openings(List.of(accountId), f).getOrDefault(accountId, BigDecimal.ZERO), f, MAX_ROWS);
    }

    /**
     * One account's ledger from its opening: at most {@code cap} rows, {@code truncated}
     * only when the account really has more (one extra row is read to tell).
     */
    private AccountLedgerDTO build(Account account, BigDecimal opening, LedgerFilter f, int cap) {
        UUID tenantId = TenantContextHolder.getTenantId();
        UUID accountId = account.getId();
        List<UUID> props = f.properties();
        List<LineRow> raw = lines.ledgerRows(tenantId, accountId, f.from(), f.to(), props.isEmpty(), Search.scopeIds(props),
                f.unitId(), f.leaseId(), f.renterId(), f.effectiveProperty(), f.hideReversed(), cap + 1);
        boolean truncated = raw.size() > cap;
        if (truncated) raw = raw.subList(0, cap);

        Map<UUID, String> fallbackParticulars = fallbackParticulars(tenantId, raw, accountId);
        BigDecimal running = opening, totalDr = BigDecimal.ZERO, totalCr = BigDecimal.ZERO;
        List<LedgerRowDTO> rows = new ArrayList<>(raw.size());
        for (LineRow r : raw) {
            running = running.add(r.getDebit()).subtract(r.getCredit());
            totalDr = totalDr.add(r.getDebit()); totalCr = totalCr.add(r.getCredit());
            rows.add(new LedgerRowDTO(r.getEntryId(), r.getEntryNumber(), r.getEntryDate(), r.getDocType(),
                    particular(r, fallbackParticulars),
                    r.getLineNarration() != null ? r.getLineNarration() : r.getEntryNarration(),
                    r.getDebit(), r.getCredit(), running,
                    r.getPropertyId(), r.getUnitId(), r.getLeaseId(), r.getRenterId(), r.getChequeId()));
        }
        return new AccountLedgerDTO(account.getId(), account.getCode(), account.getName(), account.getAccountType().name(),
                opening, rows, totalDr, totalCr, running, truncated, account.getNameAr());
    }

    /**
     * The general ledger spans accounts, so an open-ended range is a different
     * proposition here than on one account: {@code GET /ledger} with no parameters
     * would otherwise mean "every account, this century". An omitted range therefore
     * means the current month to date, and the caller asks for more explicitly.
     */
    public List<AccountLedgerDTO> generalLedger(List<UUID> accountIds, LedgerFilter filter) {
        LocalDate from = filter.from() == null ? LocalDate.now().withDayOfMonth(1) : filter.from();
        LocalDate to = filter.to() == null ? LocalDate.now() : filter.to();
        LedgerFilter f = filter.withRange(from, to).normalised();
        List<UUID> props = f.properties();
        if (accountIds != null && accountIds.stream().distinct().count() > MAX_ACCOUNTS) {
            throw new BusinessRuleViolationException("Pick up to " + MAX_ACCOUNTS + " accounts at a time",
                    "ledger.tooManyAccounts", Map.of("max", MAX_ACCOUNTS));
        }
        if (f.unitId() != null) {
            // A unit outside the chosen properties would read as an empty ledger; refuse it instead.
            Unit unit = units.findById(f.unitId()).orElseThrow(() -> new NotFoundException("Unit not found"));
            UUID unitProperty = unit.getProperty() == null ? null : unit.getProperty().getId();
            if (!props.isEmpty() && !props.contains(unitProperty)) {
                throw new BusinessRuleViolationException("The unit is not in the chosen properties",
                        "ledger.unitOutsideProperties", Map.of());
            }
        }
        List<UUID> ids = (accountIds == null || accountIds.isEmpty())
                ? lines.activeAccountIds(TenantContextHolder.getTenantId(), f.from(), f.to(), props.isEmpty(), Search.scopeIds(props),
                        f.unitId(), f.leaseId(), f.renterId(), f.effectiveProperty(), f.hideReversed())
                : accountIds.stream().distinct().toList();
        return ledgers(ids, f);
    }

    public List<AccountLedgerDTO> renterLedger(UUID renterId, LocalDate from, LocalDate to) {
        LedgerFilter f = new LedgerFilter(from, to, null, null, null, renterId).normalised();
        // F14-07: every account the renter carries at the end of the window, not only
        // those that moved inside it. An account with an opening balance and no
        // movement (advance rent, deposit held) is still on the statement, or the
        // report total is meaningless. Accounts settled to nil before the window and
        // quiet in it are left out.
        List<UUID> ids = lines.activeAccountIds(TenantContextHolder.getTenantId(), LocalDate.of(2000, 1, 1), f.to(),
                true, Search.scopeIds(List.of()), null, null, renterId, false, false);
        return ledgers(ids, f).stream()
                .filter(l -> !l.rows().isEmpty() || l.openingBalance().signum() != 0 || l.notLoaded())
                .toList();
    }

    /**
     * One ledger per account, at most {@link #MAX_TOTAL_ROWS} rows in total, with every
     * opening read in one grouped query. An account cut short by the ceiling is flagged
     * {@code truncated}; one reached after the ceiling is spent is returned as
     * {@code notLoaded} (no rows) when it has rows in the period, so a response that ran
     * into the ceiling names what it left out. Exactly {@code MAX_TOTAL_ROWS} complete
     * rows is not a truncation.
     */
    private List<AccountLedgerDTO> ledgers(List<UUID> accountIds, LedgerFilter f) {
        if (accountIds.isEmpty()) return List.of();
        Map<UUID, Account> byId = accounts.findAllById(accountIds).stream()
                .collect(Collectors.toMap(Account::getId, a -> a, (a, b) -> a));
        if (!byId.keySet().containsAll(accountIds)) throw new NotFoundException("Account not found");
        Map<UUID, BigDecimal> openings = openings(accountIds, f);
        List<AccountLedgerDTO> out = new ArrayList<>(accountIds.size());
        int remaining = totalRowCeiling;
        for (UUID id : accountIds) {
            Account a = byId.get(id);
            BigDecimal opening = openings.getOrDefault(id, BigDecimal.ZERO);
            int cap = Math.min(MAX_ROWS, remaining);
            AccountLedgerDTO ledger = build(a, opening, f, cap);
            if (cap == 0 && ledger.truncated()) {
                out.add(new AccountLedgerDTO(a.getId(), a.getCode(), a.getName(), a.getAccountType().name(), opening,
                        List.of(), BigDecimal.ZERO, BigDecimal.ZERO, opening, true, a.getNameAr(), true));
                continue;
            }
            out.add(ledger);
            remaining -= ledger.rows().size();
        }
        return out.stream().sorted(Comparator.comparing(AccountLedgerDTO::accountCode)).toList();
    }

    /** Each account's balance before the period (zero when it has none), in one grouped query. */
    private Map<UUID, BigDecimal> openings(List<UUID> accountIds, LedgerFilter f) {
        List<UUID> props = f.properties();
        Map<UUID, BigDecimal> out = new HashMap<>();
        lines.balancesBefore(TenantContextHolder.getTenantId(), accountIds, f.from(), props.isEmpty(), Search.scopeIds(props),
                        f.unitId(), f.leaseId(), f.renterId(), f.effectiveProperty(), f.hideReversed())
                .forEach(r -> out.put(r.getAccountId(), orZero(r.getBalance())));
        return out;
    }

    public AccountLedgerDTO vendorLedger(UUID vendorId, LocalDate from, LocalDate to) {
        return vendorLedger(vendorId, from, to, MAX_ROWS);
    }

    /**
     * A vendor's payable ledger with at most {@code cap} rows ({@code truncated} when it has more): the Supplier
     * Ledger report reads up to its export format's row cap rather than the screen ledger's {@link #MAX_ROWS}.
     */
    public AccountLedgerDTO vendorLedger(UUID vendorId, LocalDate from, LocalDate to, int cap) {
        Vendor v = vendors.findById(vendorId).orElseThrow(() -> new NotFoundException("Vendor not found"));
        if (v.getPayableAccount() == null) throw new BusinessRuleViolationException("Vendor has no ledger account yet");
        LedgerFilter f = new LedgerFilter(from, to, null, null, null, null).normalised();
        Account account = v.getPayableAccount();
        return build(account, openings(List.of(account.getId()), f).getOrDefault(account.getId(), BigDecimal.ZERO), f, cap);
    }

    /**
     * Trial balance as of a date, optionally filtered to one property.
     *
     * <p>Only the unfiltered (tenant-wide) trial balance is guaranteed to balance.
     * A property-filtered one need not: tenant-level accounts — cash, VAT, rounding,
     * discount, forfeited income, opening-balance difference — carry no property
     * dimension, so their half of an entry is excluded while the property-tagged half
     * is kept. The difference the UI reports in that mode is expected, not a
     * corruption of the books.
     */
    public List<TrialBalanceRowDTO> trialBalance(LocalDate asOf, UUID propertyId) {
        return trialBalance(asOf, propertyId, false);
    }

    /**
     * {@code excludeClosing}: leave out the year-end closing entry ({@code YEC}, and
     * its mirror) dated on the as-of date — the pre-closing trial balance (spec
     * 2026-09-24 §3). Post-closing is the default.
     */
    @Transactional(readOnly = true)
    public List<TrialBalanceRowDTO> trialBalance(LocalDate asOf, UUID propertyId, boolean excludeClosing) {
        LocalDate d = asOf == null ? LocalDate.now() : asOf;
        List<BalanceRow> balances = excludeClosing
                ? lines.balancesAsOfBeforeClosing(TenantContextHolder.getTenantId(), d, propertyId)
                : lines.balancesAsOf(TenantContextHolder.getTenantId(), d, propertyId);
        if (balances.isEmpty()) return List.of();
        Map<UUID, Account> byId = accounts.findAllById(balances.stream().map(BalanceRow::getAccountId).toList())
                .stream().collect(Collectors.toMap(Account::getId, a -> a));
        return balances.stream()
                .filter(b -> byId.containsKey(b.getAccountId()))
                .map(b -> {
                    Account a = byId.get(b.getAccountId());
                    return new TrialBalanceRowDTO(a.getId(), a.getCode(), a.getName(), a.getAccountType().name(),
                            a.getParentId(), a.getPropertyId(), b.getDebit(), b.getCredit(), b.getDebit().subtract(b.getCredit()),
                            a.getNameAr());
                })
                .sorted(Comparator.comparing(TrialBalanceRowDTO::code)).toList();
    }

    /**
     * The "Particular" a row prints. A paired posting already recorded the one account
     * the line faces (Addendum A) — a TCO whose receivable is split across advance rent,
     * deposit and admin fee must name a different account on each of its three rows.
     * Older or n-to-1 entries have no pairing, so those rows fall back to naming every
     * other account on the entry.
     */
    private Map<UUID, String> fallbackParticulars(UUID tenantId, List<LineRow> raw, UUID accountId) {
        Set<UUID> unpaired = raw.stream().filter(r -> r.getContraAccountName() == null)
                .map(LineRow::getEntryId).collect(Collectors.toCollection(LinkedHashSet::new));
        if (unpaired.isEmpty()) return Map.of();
        return lines.counterAccounts(tenantId, unpaired, accountId).stream()
                .collect(Collectors.toMap(CounterRow::getEntryId, CounterRow::getNames));
    }

    private static String particular(LineRow r, Map<UUID, String> fallback) {
        return r.getContraAccountName() != null ? r.getContraAccountName() : fallback.getOrDefault(r.getEntryId(), "");
    }

    private static BigDecimal orZero(BigDecimal b) { return b == null ? BigDecimal.ZERO : b; }
}
