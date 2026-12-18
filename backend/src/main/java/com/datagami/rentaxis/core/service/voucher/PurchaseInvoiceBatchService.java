package com.datagami.rentaxis.core.service.voucher;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.ManualPostingDates;
import com.datagami.rentaxis.core.service.ledger.UnmappedAccountRoleException;
import com.datagami.rentaxis.core.service.ledger.TenantFiscalSettingsService;
import com.datagami.rentaxis.core.service.vat.VatPeriodLock;
import com.datagami.rentaxis.core.service.voucher.VoucherService.SplitInput;
import com.datagami.rentaxis.core.service.voucher.VoucherService.VoucherInput;
import com.datagami.rentaxis.core.service.voucher.VoucherService.VoucherLineInput;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.Vendor;
import com.datagami.rentaxis.domain.entity.Voucher;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.VoucherLineSplitMode;
import com.datagami.rentaxis.domain.entity.enums.VoucherType;
import com.datagami.rentaxis.domain.repository.AccountRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.VendorRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Batch purchase invoice booking (16 Dec 2026 meeting): many supplier invoices
 * typed on one screen and posted together, each its own purchase invoice (PISR)
 * with one line.
 *
 * <p><b>All or nothing.</b> {@link #validate} checks every row and returns every
 * row's problems at once. {@link #post} runs the same checks first and writes
 * nothing when any row fails; when all pass, it books each row through the single
 * form's own path ({@link VoucherService#createDraft} then {@link VoucherService#post}),
 * so the journal is written by {@code PostingService} as for any invoice, inside
 * this one transaction. A refusal at posting (a race on the invoice number) rolls
 * every row back and names the row ({@link RowFailure}).</p>
 *
 * <p>The checks, per row: vendor, supplier invoice number, invoice date and an
 * expense account are given and are this organisation's; net is above zero; the
 * VAT rate is 0 or 5 and a typed VAT amount agrees with it; neither date is after
 * today and the invoice is not dated after its GL date; the GL date is outside the
 * locked period (and, for VAT, outside a filed VAT return) and not before the
 * property's books start; the property is this organisation's; the invoice number
 * is not already posted for the vendor nor repeated for that vendor in the batch.
 * Then every rule the single form applies at draft save ({@link VoucherService#checkDraft}:
 * the vendor's TRN for VAT, an expense or asset leaf, the Common split).</p>
 */
@Service
@RequiredArgsConstructor
public class PurchaseInvoiceBatchService {

    /** The most rows one batch takes. */
    public static final int MAX_ROWS = 200;

    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private final VoucherService vouchers;
    private final VendorRepository vendorRepo;
    private final AccountRepository accountRepo;
    private final PropertyRepository propertyRepo;
    private final TenantFiscalSettingsService fiscal;
    private final ManualPostingDates dates;
    private final VatPeriodLock vatLock;
    private final AccountResolver accountResolver;

    /**
     * One supplier invoice. {@code glDate} null: the invoice date. {@code propertyId}
     * the building the cost belongs to; or {@code commonPropertyIds} (two or more)
     * to spread it equally, the "Common" coding of PR #547. {@code vatAmount}
     * optional: when given it must be {@code vatRate}% of {@code net}.
     */
    public record Row(UUID vendorId, String invoiceNumber, LocalDate invoiceDate, LocalDate glDate,
                      UUID propertyId, List<UUID> commonPropertyIds, UUID accountId, BigDecimal net,
                      BigDecimal vatRate, BigDecimal vatAmount, String description) {
        boolean common() {
            return commonPropertyIds != null && !commonPropertyIds.isEmpty();
        }

        LocalDate effectiveGlDate() {
            return glDate != null ? glDate : invoiceDate;
        }
    }

    /** A problem with one row: {@code row} is its 0-based index; {@code code}/{@code args} translate it. */
    public record RowError(int row, String field, String code, String message, Map<String, Object> args) { }

    /** A posted row: the invoice it became. */
    public record Posted(int row, UUID voucherId, String voucherNumber, BigDecimal gross) { }

    /** Either the problems (nothing posted) or the invoices posted, one per row in order. */
    public record Result(List<RowError> errors, List<Posted> posted) {
        public boolean ok() {
            return errors.isEmpty();
        }
    }

    /** A refusal while posting row {@code row}; thrown so the whole batch rolls back. */
    public static class RowFailure extends RuntimeException {
        private final transient RowError error;

        RowFailure(RowError error, RuntimeException cause) {
            super(error.message(), cause);
            this.error = error;
        }

        public RowError error() {
            return error;
        }
    }

    /**
     * Every row's problems, nothing written. Read-write (not read-only) only because
     * the lock check reads the fiscal settings, which creates their row the first time.
     */
    @Transactional
    public List<RowError> validate(List<Row> rows) {
        return check(rows);
    }

    /** Validate, and when every row passes post them all, in this one transaction. */
    @Transactional
    public Result post(List<Row> rows) {
        List<RowError> errors = check(rows);
        if (!errors.isEmpty()) return new Result(errors, List.of());
        List<Posted> posted = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            try {
                Voucher draft = vouchers.createDraft(toInput(r, resolvedProperty(r)));
                Voucher v = vouchers.post(draft.getId());
                posted.add(new Posted(i, v.getId(), v.getVoucherNumber(), VoucherMath.grossTotal(v.getLines())));
            } catch (BusinessRuleViolationException e) {
                throw new RowFailure(new RowError(i, null, e.getCode(), e.getMessage(), args(e)), e);
            } catch (NotFoundException e) {
                throw new RowFailure(new RowError(i, null, null, e.getMessage(), Map.of()), e);
            }
        }
        return new Result(List.of(), posted);
    }

    // ------------------------------------------------------------------ checks

    private List<RowError> check(List<Row> rows) {
        if (rows == null || rows.isEmpty()) {
            throw new BusinessRuleViolationException("Add at least one invoice to the batch", "purchaseBatch.empty",
                    Map.of());
        }
        if (rows.size() > MAX_ROWS) {
            throw new BusinessRuleViolationException("A batch takes at most " + MAX_ROWS + " invoices; this one has "
                    + rows.size() + ". Split it.", "purchaseBatch.tooMany",
                    Map.of("max", MAX_ROWS, "count", rows.size()));
        }
        UUID tenantId = TenantContextHolder.getTenantId();
        LocalDate today = dates.today();
        LocalDate lockedThrough = fiscal.get().getBooksLockedThrough();
        Map<UUID, Object[]> properties = properties(rows);
        // vendor id + normalised invoice number -> the first row holding it
        Map<String, Integer> seen = new HashMap<>();
        List<RowError> errors = new ArrayList<>();

        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            List<RowError> mine = new ArrayList<>();
            if (r == null) {
                errors.add(err(i, null, "purchaseBatch.emptyRow", "The row is empty", Map.of()));
                continue;
            }

            Vendor vendor = null;
            if (r.vendorId() == null) {
                mine.add(err(i, "vendorId", "purchaseBatch.vendorRequired", "Choose the vendor", Map.of()));
            } else {
                vendor = vendorRepo.findById(r.vendorId()).orElse(null);
                if (vendor == null) {
                    mine.add(err(i, "vendorId", "purchaseBatch.vendorNotFound", "Vendor not found", Map.of()));
                } else if (!vendor.isActive()) {
                    mine.add(err(i, "vendorId", "purchaseBatch.vendorInactive", "Vendor " + vendor.getNameEn()
                            + " is inactive", Map.of("vendor", vendor.getNameEn())));
                }
            }

            String norm = VoucherService.normaliseInvoiceNumber(r.invoiceNumber());
            if (norm == null) {
                mine.add(err(i, "invoiceNumber", "purchaseBatch.invoiceNumberRequired",
                        "Enter the supplier's invoice number", Map.of()));
            }

            LocalDate gl = r.effectiveGlDate();
            if (r.invoiceDate() == null) {
                mine.add(err(i, "invoiceDate", "purchaseBatch.invoiceDateRequired", "Enter the invoice date", Map.of()));
            } else if (r.invoiceDate().isAfter(today)) {
                mine.add(err(i, "invoiceDate", "purchaseBatch.invoiceDateFuture", "The invoice date "
                        + dmy(r.invoiceDate()) + " is after today (" + dmy(today) + ")",
                        Map.of("date", dmy(r.invoiceDate()), "today", dmy(today))));
            }
            if (gl != null) {
                if (gl.isAfter(today)) {
                    mine.add(err(i, "glDate", "purchaseBatch.glDateFuture", "The GL date " + dmy(gl)
                            + " is after today (" + dmy(today) + ")", Map.of("date", dmy(gl), "today", dmy(today))));
                }
                if (r.invoiceDate() != null && r.invoiceDate().isAfter(gl)) {
                    mine.add(err(i, "glDate", "purchaseBatch.invoiceAfterGl", "The invoice date "
                            + dmy(r.invoiceDate()) + " is after the GL date " + dmy(gl),
                            Map.of("invoiceDate", dmy(r.invoiceDate()), "glDate", dmy(gl))));
                }
                if (lockedThrough != null && !gl.isAfter(lockedThrough)) {
                    mine.add(err(i, "glDate", "purchaseBatch.periodLocked", "The books are locked through "
                            + dmy(lockedThrough) + "; the GL date " + dmy(gl) + " is inside the locked period",
                            Map.of("date", dmy(gl), "locked", dmy(lockedThrough))));
                }
            }

            Account account = null;
            if (r.accountId() == null) {
                mine.add(err(i, "accountId", "purchaseBatch.accountRequired", "Choose the expense account", Map.of()));
            } else {
                account = accountRepo.findById(r.accountId()).orElse(null);
                if (account == null) {
                    mine.add(err(i, "accountId", "purchaseBatch.accountNotFound", "Account not found", Map.of()));
                }
            }

            BigDecimal rate = r.vatRate() == null ? BigDecimal.ZERO : r.vatRate();
            if (r.net() == null || r.net().signum() <= 0) {
                mine.add(err(i, "net", "purchaseBatch.netRequired", "Enter a net amount greater than zero", Map.of()));
            } else if (r.net().stripTrailingZeros().scale() > 2) {
                mine.add(err(i, "net", "purchaseBatch.netDecimals", "The net amount has more than two decimals",
                        Map.of()));
            } else if (r.net().compareTo(com.datagami.rentaxis.api.validation.MoneyAmounts.MAX) > 0) {
                mine.add(err(i, "net", "purchaseBatch.netTooLarge", "The net amount is too large", Map.of()));
            }
            if (rate.compareTo(BigDecimal.ZERO) != 0 && rate.compareTo(new BigDecimal("5")) != 0) {
                mine.add(err(i, "vatRate", "purchaseBatch.vatRate", "VAT rate must be 0 or 5, got "
                        + rate.stripTrailingZeros().toPlainString(), Map.of("rate", rate.stripTrailingZeros().toPlainString())));
            } else if (r.net() != null && r.net().signum() > 0) {
                BigDecimal expected = VoucherMath.vat(r.net().setScale(2, RoundingMode.HALF_UP), rate);
                if (r.vatAmount() != null && r.vatAmount().setScale(2, RoundingMode.HALF_UP).compareTo(expected) != 0) {
                    mine.add(err(i, "vatAmount", "purchaseBatch.vatMismatch", "VAT "
                            + r.vatAmount().setScale(2, RoundingMode.HALF_UP).toPlainString() + " is not "
                            + rate.stripTrailingZeros().toPlainString() + "% of " + r.net().setScale(2, RoundingMode.HALF_UP).toPlainString()
                            + " (" + expected.toPlainString() + ")",
                            Map.of("vat", r.vatAmount().setScale(2, RoundingMode.HALF_UP).toPlainString(),
                                    "rate", rate.stripTrailingZeros().toPlainString(),
                                    "net", r.net().setScale(2, RoundingMode.HALF_UP).toPlainString(),
                                    "expected", expected.toPlainString())));
                }
                if (expected.signum() > 0 && gl != null && vatLock.isFiled(tenantId, gl)) {
                    mine.add(err(i, "glDate", "purchaseBatch.vatPeriodFiled", "The VAT return covering "
                            + dmy(gl) + " is filed; VAT cannot be added to it", Map.of("date", dmy(gl))));
                }
                // PR #560 review: the input VAT line posts on the invoice's property (none for a
                // Common invoice), resolved as posting resolves it; unmapped, say so here rather
                // than pass Validate and fail Post. resolveOrNull: a refusal thrown out of the
                // resolver would mark this transaction rollback-only.
                if (expected.signum() > 0) {
                    UUID vatProperty = r.common() ? null : resolvedProperty(r, account);
                    if (accountResolver.resolveOrNull(AccountRole.INPUT_VAT, vatProperty) == null) {
                        mine.add(err(i, "vatRate", "purchaseBatch.inputVatUnmapped",
                                new UnmappedAccountRoleException(java.util.EnumSet.of(AccountRole.INPUT_VAT),
                                        vatProperty).getMessage(), Map.of()));
                    }
                }
            }

            // The property: one building, or Common across two or more.
            if (r.common()) {
                if (r.propertyId() != null) {
                    mine.add(err(i, "propertyId", "purchaseBatch.commonAndProperty",
                            "A Common invoice names its properties in the split, not one property", Map.of()));
                }
                for (UUID p : r.commonPropertyIds()) {
                    if (p == null || !properties.containsKey(p)) {
                        mine.add(err(i, "propertyId", "purchaseBatch.propertyNotFound", "Property not found", Map.of()));
                        break;
                    }
                }
            } else {
                UUID p = resolvedProperty(r, account);
                if (p == null) {
                    mine.add(err(i, "propertyId", "purchaseBatch.propertyRequired",
                            "Choose the property, or Common to spread the cost", Map.of()));
                } else if (!properties.containsKey(p)) {
                    mine.add(err(i, "propertyId", "purchaseBatch.propertyNotFound", "Property not found", Map.of()));
                } else if (account != null && account.getPropertyId() != null && !account.getPropertyId().equals(p)) {
                    mine.add(err(i, "accountId", "purchaseBatch.accountOtherProperty", "Account " + account.getCode()
                            + " " + account.getName() + " belongs to another property",
                            Map.of("account", account.getCode() + " " + account.getName())));
                }
            }
            if (gl != null) {
                for (UUID p : propertiesOf(r, account)) {
                    Object[] row = properties.get(p);
                    LocalDate start = row == null ? null : (LocalDate) row[2];
                    if (start != null && gl.isBefore(start)) {
                        mine.add(err(i, "glDate", "purchaseBatch.beforePropertyBooks", "The books of " + row[1]
                                + " start on " + dmy(start) + "; the GL date " + dmy(gl) + " is before that",
                                Map.of("property", String.valueOf(row[1]), "start", dmy(start), "date", dmy(gl))));
                    }
                }
            }

            // Duplicates: already posted for this vendor, or earlier in this batch.
            if (vendor != null && norm != null) {
                String key = vendor.getId() + "|" + norm;
                Integer first = seen.putIfAbsent(key, i);
                if (first != null) {
                    mine.add(err(i, "invoiceNumber", "purchaseBatch.duplicateInBatch", "Invoice "
                            + r.invoiceNumber().trim() + " from " + vendor.getNameEn() + " is already on row "
                            + (first + 1) + " of this batch", Map.of("invoice", r.invoiceNumber().trim(),
                                    "vendor", vendor.getNameEn(), "row", first + 1)));
                }
                VoucherService.PostedDuplicate d = vouchers.postedDuplicateOf(vendor.getId(), r.invoiceNumber(), null);
                if (d != null) {
                    String date = d.docDate() == null ? "" : dmy(d.docDate());
                    String gross = String.format(java.util.Locale.ROOT, "%,.2f", d.gross());
                    String invoice = r.invoiceNumber().trim();
                    // The single form's own code and sentence, so the screen words it the same.
                    mine.add(err(i, "invoiceNumber", "voucher.duplicateInvoice", invoice + " from "
                            + vendor.getNameEn() + " is already posted as " + d.voucherNumber() + " dated " + date
                            + " for " + gross, Map.of("invoice", invoice, "vendor", vendor.getNameEn(),
                                    "number", String.valueOf(d.voucherNumber()), "date", date, "amount", gross)));
                }
            }

            // The single form's own draft checks, once the row is whole.
            if (mine.isEmpty()) {
                try {
                    vouchers.checkDraft(toInput(r, resolvedProperty(r, account)));
                } catch (BusinessRuleViolationException e) {
                    mine.add(err(i, null, e.getCode(), e.getMessage(), args(e)));
                } catch (NotFoundException e) {
                    mine.add(err(i, null, null, e.getMessage(), Map.of()));
                }
            }
            errors.addAll(mine);
        }
        return errors;
    }

    /** [id, nameEn, booksStartDate] of every property the rows name that is this tenant's (JPQL: tenant filter). */
    private Map<UUID, Object[]> properties(List<Row> rows) {
        Set<UUID> ids = new LinkedHashSet<>();
        for (Row r : rows) {
            if (r == null) continue;
            if (r.propertyId() != null) ids.add(r.propertyId());
            if (r.commonPropertyIds() != null) r.commonPropertyIds().stream().filter(java.util.Objects::nonNull).forEach(ids::add);
        }
        // An account's own property is the account's, and the account is this tenant's.
        for (Row r : rows) {
            if (r == null || r.accountId() == null || r.propertyId() != null || r.common()) continue;
            accountRepo.findById(r.accountId()).map(Account::getPropertyId).ifPresent(ids::add);
        }
        Map<UUID, Object[]> out = new LinkedHashMap<>();
        if (ids.isEmpty()) return out;
        for (Object[] row : propertyRepo.booksStartOf(ids)) out.put((UUID) row[0], row);
        return out;
    }

    private List<UUID> propertiesOf(Row r, Account account) {
        if (r.common()) return r.commonPropertyIds().stream().filter(java.util.Objects::nonNull).toList();
        UUID p = resolvedProperty(r, account);
        return p == null ? List.of() : List.of(p);
    }

    /** The row's property; for a row that names none, the one its account belongs to. */
    private static UUID resolvedProperty(Row r, Account account) {
        if (r.common()) return null;
        if (r.propertyId() != null) return r.propertyId();
        return account == null ? null : account.getPropertyId();
    }

    private UUID resolvedProperty(Row r) {
        Account a = r.accountId() == null ? null : accountRepo.findById(r.accountId()).orElse(null);
        return resolvedProperty(r, a);
    }

    /** The single form's input for one row: a PISR with one line. */
    private static VoucherInput toInput(Row r, UUID propertyId) {
        String description = r.description() == null || r.description().isBlank() ? null : r.description().trim();
        VoucherLineInput line = r.common()
                ? new VoucherLineInput(r.accountId(), description, r.net(), rateOf(r), null, null, false,
                        VoucherLineSplitMode.EQUAL,
                        r.commonPropertyIds().stream().map(p -> new SplitInput(p, null)).toList())
                : new VoucherLineInput(r.accountId(), description, r.net(), rateOf(r), propertyId, null);
        return new VoucherInput(VoucherType.PISR, r.effectiveGlDate(), r.vendorId(),
                r.invoiceNumber() == null ? null : r.invoiceNumber().trim(), description, null, null, null, null, null,
                List.of(line), r.invoiceDate(), null, null, null);
    }

    private static BigDecimal rateOf(Row r) {
        return r.vatRate() == null ? BigDecimal.ZERO : r.vatRate();
    }

    private static RowError err(int row, String field, String code, String message, Map<String, ?> args) {
        return new RowError(row, field, code, message, new LinkedHashMap<>(args));
    }

    private static Map<String, Object> args(BusinessRuleViolationException e) {
        return e.getArgs() == null ? Map.of() : e.getArgs();
    }

    private static String dmy(LocalDate d) {
        return d.format(DMY);
    }
}
