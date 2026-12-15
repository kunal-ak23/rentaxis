package com.datagami.rentaxis.core.service.voucher;

import com.datagami.rentaxis.api.dto.payables.OpenItemDTO;
import com.datagami.rentaxis.api.dto.report.PropertyPnlDTO;
import com.datagami.rentaxis.api.dto.report.PropertyStatementDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.VendorService;
import com.datagami.rentaxis.core.service.ledger.TenantFiscalSettingsService;
import com.datagami.rentaxis.core.service.payables.PayablesService;
import com.datagami.rentaxis.core.service.report.PnlAllocation.Basis;
import com.datagami.rentaxis.core.service.report.PnlPeriods.Compare;
import com.datagami.rentaxis.core.service.report.PropertyPnlService;
import com.datagami.rentaxis.core.service.report.statement.PropertyStatementService;
import com.datagami.rentaxis.core.service.voucher.VoucherAllocationService.AllocationInput;
import com.datagami.rentaxis.core.service.voucher.VoucherService.SplitInput;
import com.datagami.rentaxis.core.service.voucher.VoucherService.VoucherInput;
import com.datagami.rentaxis.core.service.voucher.VoucherService.VoucherLineInput;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.*;
import com.datagami.rentaxis.domain.entity.enums.*;
import com.datagami.rentaxis.domain.repository.*;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Accounts payable controls asked for at the 14 Dec 2026 meeting:
 * <ol>
 *   <li>one supplier cannot have the same invoice number booked twice, and the
 *       refusal names the invoice already booked (number, date, amount);</li>
 *   <li>a supplier invoice line coded to "Common" spreads across several
 *       properties, equally or by typed amounts, and each property's GL and P&L
 *       carry its share;</li>
 *   <li>one payment voucher part-pays a supplier's open invoices and what is left
 *       stays open (built in #539; proved here).</li>
 * </ol>
 */
@SpringBootTest
class ApInvoiceControlsIT extends AbstractPostgresIT {

    @Autowired VoucherService vouchers;
    @Autowired VoucherAllocationService allocations;
    @Autowired PayablesService payables;
    @Autowired PropertyPnlService pnl;
    @Autowired PropertyStatementService statements;
    @Autowired AccountService accounts;
    @Autowired VendorService vendorService;
    @Autowired TenantFiscalSettingsService fiscal;
    @Autowired JournalLineRepository lines;
    @Autowired TenantDefaultAccountMappingRepository defaults;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired PropertyRepository propertyRepo;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    static final LocalDate AUG_1 = LocalDate.of(2026, 8, 1);
    static final LocalDate AUG_15 = LocalDate.of(2026, 8, 15);
    static final LocalDate AUG_31 = LocalDate.of(2026, 8, 31);
    static final LocalDate SEP_10 = LocalDate.of(2026, 9, 10);

    UUID tenantId;
    Property p1, p2, p3;
    Account pestP1, amc, inputVat, bank;
    Vendor pest, lifts;

    @BeforeEach
    void setUp() {
        tenantId = newTenant();
        p1 = property("Building One");
        p2 = property("Building Two");
        p3 = property("Building Three");
        Account d01 = accounts.getAccountByCode("D-01");
        pestP1 = accounts.createLeaf("Pest Control - Building One", d01, p1.getId());
        amc = accounts.createLeaf("Annual Maintenance Contracts", d01, null);
        inputVat = accounts.createLeaf("VAT Receivable", accounts.getAccountByCode("A-02-04"), null);
        TenantDefaultAccountMapping m = new TenantDefaultAccountMapping();
        m.setRole(AccountRole.INPUT_VAT);
        m.setAccount(inputVat);
        defaults.save(m);
        bank = accounts.createLeaf("Operating Bank", accounts.getAccountByCode("A-02-02"), null);
        pest = vendor("Test Pest Services LLC", "100000000000003");
        lifts = vendor("Test Lift Maintenance LLC", "100000000000103");
        fiscal.setBooksStartDate(AUG_1);
    }

    @AfterEach void clear() { TenantContextHolder.clear(); }

    // ------------------------------------------------------------------ fixtures

    private UUID newTenant() {
        LandlordOrg org = new LandlordOrg();
        org.setName("APC-" + UUID.randomUUID());
        UUID id = orgRepo.save(org).getId();
        TenantContextHolder.setTenantId(id);
        accounts.seedDefaultAccounts();
        return id;
    }

    private Property property(String name) {
        Property p = new Property();
        p.setNameEn(name);
        p.setEmirate(Emirate.DUBAI);
        return propertyRepo.save(p);
    }

    private Vendor vendor(String name, String trn) {
        Vendor v = new Vendor();
        v.setNameEn(name);
        v.setTrn(trn);
        v.setPaymentTermsDays(30);
        return vendorService.createVendor(v);
    }

    private static VoucherLineInput line(Account a, String amount, String vat, Property p) {
        return new VoucherLineInput(a.getId(), a.getName(), new BigDecimal(amount), new BigDecimal(vat), p.getId(), null);
    }

    private static VoucherLineInput common(Account a, String amount, String vat, VoucherLineSplitMode mode,
                                           SplitInput... splits) {
        return new VoucherLineInput(a.getId(), "AMC - common", new BigDecimal(amount), new BigDecimal(vat), null, null,
                false, mode, Arrays.asList(splits));
    }

    private static SplitInput share(Property p, String amount) {
        return new SplitInput(p.getId(), amount == null ? null : new BigDecimal(amount));
    }

    private VoucherInput pisrInput(Vendor v, String invoiceNumber, LocalDate date, VoucherLineInput... ls) {
        return new VoucherInput(VoucherType.PISR, date, v.getId(), invoiceNumber, invoiceNumber,
                null, null, null, null, null, List.of(ls));
    }

    private Voucher pisr(Vendor v, String invoiceNumber, LocalDate date, VoucherLineInput... ls) {
        return vouchers.post(vouchers.createDraft(pisrInput(v, invoiceNumber, date, ls)).getId());
    }

    private Voucher bpv(Vendor v, LocalDate date, String amount, String reference, AllocationInput... allocs) {
        VoucherInput in = new VoucherInput(VoucherType.BPV, date, v.getId(), null, "Payment " + reference,
                null, null, bank.getId(), null, null,
                List.of(new VoucherLineInput(v.getPayableAccount().getId(), "Settlement",
                        new BigDecimal(amount), BigDecimal.ZERO, null, null)),
                null, null, VoucherPaymentMethod.TRANSFER, reference);
        return vouchers.post(vouchers.createDraft(in).getId(), List.of(allocs));
    }

    private static AllocationInput to(Voucher invoice, String amount) {
        return new AllocationInput(invoice.getId(), null, new BigDecimal(amount));
    }

    /** Debits less credits on one account, per property, in one journal. */
    private Map<UUID, BigDecimal> netByProperty(Voucher v, Account a) {
        return tx.execute(s -> {
            Map<UUID, BigDecimal> out = new HashMap<>();
            for (JournalLine l : lines.findByEntry_IdOrderByLineNoAsc(v.getJournalId())) {
                if (!l.getAccount().getId().equals(a.getId())) continue;
                out.merge(l.getPropertyId(), l.getDebit().subtract(l.getCredit()), BigDecimal::add);
            }
            return out;
        });
    }

    /** Every property's lines in one journal net to zero (F15-11). */
    private Map<UUID, BigDecimal> journalNetByProperty(Voucher v) {
        return tx.execute(s -> {
            Map<UUID, BigDecimal> out = new HashMap<>();
            for (JournalLine l : lines.findByEntry_IdOrderByLineNoAsc(v.getJournalId())) {
                if (l.getPropertyId() == null) continue;
                out.merge(l.getPropertyId(), l.getDebit().subtract(l.getCredit()), BigDecimal::add);
            }
            return out;
        });
    }

    private OpenItemDTO item(Vendor v, String invoiceNumber) {
        return payables.vendorItems(v.getId()).stream()
                .filter(i -> invoiceNumber.equals(i.invoiceNumber())).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------ 1. duplicate invoice number

    @Test
    void aDuplicateInvoiceNumberIsRefusedNamingTheInvoiceAlreadyBooked() {
        Voucher first = pisr(pest, "PC-2211", AUG_1, line(pestP1, "1000.00", "5", p1));

        // Trimmed and case-insensitive: " pc-2211 " is the same invoice.
        assertThatThrownBy(() -> vouchers.createDraft(pisrInput(pest, " pc-2211 ", AUG_15,
                line(pestP1, "1000.00", "5", p1))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("is already posted as " + first.getVoucherNumber())
                .hasMessageContaining("dated 01/08/2026")
                .hasMessageContaining("for 1,050.00");
        // A draft saved first is refused at post, with the same detail.
        Voucher draft = vouchers.createDraft(pisrInput(pest, "PC-2212", AUG_15, line(pestP1, "10.00", "0", p1)));
        jdbc.update("update vouchers set invoice_number = 'Pc-2211', invoice_no_norm = 'PC2211' where id = ?", draft.getId());
        assertThatThrownBy(() -> vouchers.post(draft.getId()))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining(first.getVoucherNumber() + " dated 01/08/2026 for 1,050.00");

        // The form's inline check returns the same three facts.
        VoucherService.PostedDuplicate d = vouchers.postedDuplicateOf(pest.getId(), "PC 2211", null);
        assertThat(d.voucherNumber()).isEqualTo(first.getVoucherNumber());
        assertThat(d.docDate()).isEqualTo(AUG_1);
        assertThat(d.gross()).isEqualByComparingTo("1050.00");
        assertThat(vouchers.postedDuplicateOf(pest.getId(), "PC-2211", first.getId())).isNull();

        // Per supplier: another supplier's PC-2211 is another invoice.
        assertThat(pisr(lifts, "PC-2211", AUG_1, line(pestP1, "100.00", "0", p1)).getStatus())
                .isEqualTo(VoucherStatus.POSTED);
    }

    @Test
    void aVoidedOrReversedInvoiceDoesNotHoldItsNumber() {
        Voucher voided = pisr(pest, "PC-3001", AUG_1, line(pestP1, "100.00", "0", p1));
        vouchers.voidVoucher(voided.getId(), AUG_15, "entered twice");
        assertThat(pisr(pest, "PC-3001", AUG_15, line(pestP1, "100.00", "0", p1)).getStatus())
                .isEqualTo(VoucherStatus.POSTED);

        Voucher renumbered = pisr(pest, "PC-3002", AUG_1, line(pestP1, "100.00", "0", p1));
        vouchers.amend(renumbered.getId(), AUG_15, "wrong number",
                pisrInput(pest, "PC-3002-A", AUG_1, line(pestP1, "100.00", "0", p1)));
        assertThat(pisr(pest, "PC-3002", AUG_15, line(pestP1, "100.00", "0", p1)).getStatus())
                .isEqualTo(VoucherStatus.POSTED);
    }

    @Test
    void aGrandfatheredDuplicateStillHoldsItsNumberOnceTheProtectedInvoiceIsGone() {
        Voucher first = pisr(pest, "PC-4001", AUG_1, line(pestP1, "100.00", "0", p1));
        Voucher second = pisr(pest, "PC-4001-X", AUG_1, line(pestP1, "200.00", "0", p1));
        // Changeset 110's backfill: an old duplicate, posted before the guard.
        jdbc.update("update vouchers set invoice_number = 'PC-4001', invoice_no_norm = 'PC4001',"
                + " duplicate_grandfathered = true where id = ?", second.getId());
        vouchers.voidVoucher(first.getId(), AUG_15, "duplicate");

        // The unique index no longer covers PC-4001, but a posted invoice still carries it.
        assertThatThrownBy(() -> vouchers.createDraft(pisrInput(pest, "PC-4001", AUG_15,
                line(pestP1, "100.00", "0", p1))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("is already posted as " + second.getVoucherNumber())
                .hasMessageContaining("for 200.00");
    }

    /**
     * PR #547 I1: amending the invoice the index protects, under its own number,
     * while a grandfathered twin stands, replaces a holder in place: allowed, as on
     * main. A new third invoice under the number is still refused.
     */
    @Test
    void theProtectedOriginalCanBeAmendedInPlaceWhileAGrandfatheredTwinStands() {
        Voucher original = pisr(pest, "PC-6001", AUG_1, line(pestP1, "100.00", "0", p1));
        Voucher twin = pisr(pest, "PC-6001-X", AUG_1, line(pestP1, "200.00", "0", p1));
        jdbc.update("update vouchers set invoice_number = 'PC-6001', invoice_no_norm = 'PC6001',"
                + " duplicate_grandfathered = true where id = ?", twin.getId());

        Voucher amended = vouchers.amend(original.getId(), AUG_15, "wrong amount",
                pisrInput(pest, "PC-6001", AUG_1, line(pestP1, "110.00", "0", p1)));
        assertThat(amended.getStatus()).isEqualTo(VoucherStatus.POSTED);
        assertThat(amended.getInvoiceNoNorm()).isEqualTo("PC6001");

        assertThatThrownBy(() -> vouchers.createDraft(pisrInput(pest, "PC-6001", AUG_15,
                line(pestP1, "100.00", "0", p1))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("is already posted as " + amended.getVoucherNumber())
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("voucher.duplicateInvoice");
    }

    /** A posted pest invoice grandfathered into PC-7001, whose protected original is voided: it alone holds the number. */
    private Voucher loneGrandfatheredHolder() {
        Voucher original = pisr(pest, "PC-7001", AUG_1, line(pestP1, "100.00", "0", p1));
        Voucher holder = pisr(pest, "PC-7001-X", AUG_1, line(pestP1, "300.00", "0", p1));
        jdbc.update("update vouchers set invoice_number = 'PC-7001', invoice_no_norm = 'PC7001',"
                + " duplicate_grandfathered = true where id = ?", holder.getId());
        vouchers.voidVoucher(original.getId(), AUG_15, "entered twice");
        return holder;
    }

    /**
     * PR #547 round 2: the in-place exemption is for an amendment of a holder of
     * the number. Another vendor's invoice amended into this vendor's number is a
     * new holder, refused against the grandfathered one.
     */
    @Test
    void anotherVendorsInvoiceAmendedIntoTheNumberIsRefusedAgainstTheGrandfatheredHolder() {
        Voucher holder = loneGrandfatheredHolder();
        Voucher other = pisr(lifts, "LM-7001", AUG_1, line(pestP1, "50.00", "0", p1));

        assertThatThrownBy(() -> vouchers.amend(other.getId(), AUG_15, "wrong supplier",
                pisrInput(pest, "PC-7001", AUG_1, line(pestP1, "50.00", "0", p1))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("is already posted as " + holder.getVoucherNumber())
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("voucher.duplicateInvoice");
    }

    /**
     * PR #547 round 2: one of this vendor's invoices under another number,
     * renumbered into the grandfathered holder's number, is refused too.
     */
    @Test
    void anotherInvoiceOfTheVendorRenumberedIntoTheNumberIsRefusedAgainstTheGrandfatheredHolder() {
        Voucher holder = loneGrandfatheredHolder();
        Voucher other = pisr(pest, "PC-7002", AUG_1, line(pestP1, "60.00", "0", p1));

        assertThatThrownBy(() -> vouchers.amend(other.getId(), AUG_15, "renumber",
                pisrInput(pest, "PC-7001", AUG_1, line(pestP1, "60.00", "0", p1))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("is already posted as " + holder.getVoucherNumber())
                .extracting(e -> ((BusinessRuleViolationException) e).getCode())
                .isEqualTo("voucher.duplicateInvoice");
    }

    // ------------------------------------------------------------------ 2. building / Common coding

    @Test
    void aCommonLineSplitEquallyPostsEachPropertyItsShareAndTheLastTakesTheRounding() {
        Voucher v = pisr(lifts, "LM-100", AUG_1, common(amc, "1000.00", "5", VoucherLineSplitMode.EQUAL,
                share(p1, null), share(p2, null), share(p3, null)));

        assertThat(netByProperty(v, amc)).containsOnlyKeys(p1.getId(), p2.getId(), p3.getId());
        assertThat(netByProperty(v, amc).get(p1.getId())).isEqualByComparingTo("333.33");
        assertThat(netByProperty(v, amc).get(p2.getId())).isEqualByComparingTo("333.33");
        assertThat(netByProperty(v, amc).get(p3.getId())).isEqualByComparingTo("333.34");
        // VAT is not split: one input VAT line on the whole invoice, 5% of 1,000.
        assertThat(netByProperty(v, inputVat).values().stream().reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo("50.00");
        assertThat(netByProperty(v, lifts.getPayableAccount()).values().stream().reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo("-1050.00");
        // Each property's lines balance (inter-property clearing legs).
        assertThat(journalNetByProperty(v).values()).allSatisfy(n -> assertThat(n).isEqualByComparingTo("0"));

        // The stored line keeps its mode and shares, and names no property itself.
        Voucher stored = vouchers.get(v.getId());
        assertThat(stored.getLines().get(0).getPropertyId()).isNull();
        assertThat(stored.getLines().get(0).getSplitMode()).isEqualTo(VoucherLineSplitMode.EQUAL);
        assertThat(stored.getLines().get(0).getSplits()).extracting(VoucherLineSplit::getAmount)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("333.33"), new BigDecimal("333.33"), new BigDecimal("333.34"));

        // The property P&L shows each building's share.
        PropertyPnlDTO r = pnl.pnl(AUG_1, AUG_31, null, Compare.NONE, Basis.NONE);
        assertThat(r.expenses().get(p1.getId().toString()).amount()).isEqualByComparingTo("333.33");
        assertThat(r.expenses().get(p3.getId().toString()).amount()).isEqualByComparingTo("333.34");
    }

    @Test
    void aCommonLineSplitByAmountLetsTheLastPropertyTakeTheRemainder() {
        Voucher v = pisr(lifts, "LM-200", AUG_1,
                line(pestP1, "150.00", "0", p1),
                common(amc, "1000.00", "0", VoucherLineSplitMode.AMOUNT, share(p1, "600.00"), share(p2, null)));
        assertThat(netByProperty(v, amc).get(p1.getId())).isEqualByComparingTo("600.00");
        assertThat(netByProperty(v, amc).get(p2.getId())).isEqualByComparingTo("400.00");
        // The single-property line is untouched beside it.
        assertThat(netByProperty(v, pestP1)).containsOnlyKeys(p1.getId());
        assertThat(netByProperty(v, pestP1).get(p1.getId())).isEqualByComparingTo("150.00");

        // Typed in full, the shares must add up to the line.
        assertThatThrownBy(() -> vouchers.createDraft(pisrInput(lifts, "LM-201", AUG_1,
                common(amc, "1000.00", "0", VoucherLineSplitMode.AMOUNT, share(p1, "600.00"), share(p2, "300.00")))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("add up to 900.00, not the line's 1000.00");
        // And may not leave the last property nothing.
        assertThatThrownBy(() -> vouchers.createDraft(pisrInput(lifts, "LM-202", AUG_1,
                common(amc, "1000.00", "0", VoucherLineSplitMode.AMOUNT, share(p1, "1000.00"), share(p2, null)))))
                .isInstanceOf(BusinessRuleViolationException.class)
                .hasMessageContaining("leave nothing for the last property");
    }

    @Test
    void aCommonLineIsRefusedWhenItsShapeIsWrong() {
        // One property is not Common.
        assertThatThrownBy(() -> vouchers.createDraft(pisrInput(lifts, "LM-300", AUG_1,
                common(amc, "100.00", "0", VoucherLineSplitMode.EQUAL, share(p1, null)))))
                .hasMessageContaining("at least two properties");
        // The same property twice.
        assertThatThrownBy(() -> vouchers.createDraft(pisrInput(lifts, "LM-301", AUG_1,
                common(amc, "100.00", "0", VoucherLineSplitMode.EQUAL, share(p1, null), share(p1, null)))))
                .hasMessageContaining("each property once");
        // An account bound to one building cannot carry the others' shares.
        assertThatThrownBy(() -> vouchers.createDraft(pisrInput(lifts, "LM-302", AUG_1,
                common(pestP1, "100.00", "0", VoucherLineSplitMode.EQUAL, share(p1, null), share(p2, null)))))
                .hasMessageContaining("belongs to one property");
        // A property of another organisation is not found.
        UUID mine = tenantId;
        UUID otherTenant = newTenant();
        Property foreign = property("Elsewhere Tower");
        TenantContextHolder.setTenantId(mine);
        assertThatThrownBy(() -> vouchers.createDraft(pisrInput(lifts, "LM-303", AUG_1,
                common(amc, "100.00", "0", VoucherLineSplitMode.EQUAL, share(p1, null), share(foreign, null)))))
                .isInstanceOf(NotFoundException.class);
        assertThat(otherTenant).isNotEqualTo(mine);
        // Too small to give each property a fil.
        assertThatThrownBy(() -> vouchers.createDraft(pisrInput(lifts, "LM-304", AUG_1,
                common(amc, "0.01", "0", VoucherLineSplitMode.EQUAL, share(p1, null), share(p2, null)))))
                .hasMessageContaining("too small to split equally");
        // A payment voucher line is not split.
        VoucherInput bpv = new VoucherInput(VoucherType.BPV, AUG_1, null, null, "petty", null, null, bank.getId(),
                null, null, List.of(common(amc, "100.00", "0", VoucherLineSplitMode.EQUAL, share(p1, null), share(p2, null))),
                null, null, VoucherPaymentMethod.TRANSFER, "T-1");
        assertThatThrownBy(() -> vouchers.createDraft(bpv)).hasMessageContaining("Only a purchase invoice line");
    }

    @Test
    void editingADraftReplacesItsSharesAndAmendingACommonInvoiceMovesThem() {
        Voucher draft = vouchers.createDraft(pisrInput(lifts, "LM-400", AUG_1,
                common(amc, "900.00", "0", VoucherLineSplitMode.EQUAL, share(p1, null), share(p2, null), share(p3, null))));
        assertThat(jdbc.queryForObject("select count(*) from voucher_line_splits s join voucher_lines l"
                + " on l.id = s.voucher_line_id where l.voucher_id = ?", Long.class, draft.getId())).isEqualTo(3);

        // Back to a single building: the shares go with the old line.
        vouchers.updateDraft(draft.getId(), pisrInput(lifts, "LM-400", AUG_1, line(amc, "900.00", "0", p2)));
        assertThat(jdbc.queryForObject("select count(*) from voucher_line_splits s join voucher_lines l"
                + " on l.id = s.voucher_line_id where l.voucher_id = ?", Long.class, draft.getId())).isZero();
        Voucher posted = vouchers.post(vouchers.updateDraft(draft.getId(), pisrInput(lifts, "LM-400", AUG_1,
                common(amc, "900.00", "0", VoucherLineSplitMode.EQUAL, share(p1, null), share(p2, null)))).getId());
        assertThat(netByProperty(posted, amc).get(p1.getId())).isEqualByComparingTo("450.00");

        Voucher amended = vouchers.amend(posted.getId(), AUG_15, "three buildings, not two",
                pisrInput(lifts, "LM-400", AUG_1,
                        common(amc, "900.00", "0", VoucherLineSplitMode.EQUAL, share(p1, null), share(p2, null), share(p3, null))));
        assertThat(netByProperty(amended, amc).get(p3.getId())).isEqualByComparingTo("300.00");
        PropertyPnlDTO r = pnl.pnl(AUG_1, AUG_31, null, Compare.NONE, Basis.NONE);
        assertThat(r.expenses().get(p1.getId().toString()).amount()).isEqualByComparingTo("300.00");
        assertThat(r.expenses().get(p2.getId().toString()).amount()).isEqualByComparingTo("300.00");
        assertThat(r.expenses().get(p3.getId().toString()).amount()).isEqualByComparingTo("300.00");
    }

    @Test
    void aPropertyFilteredOpenItemShowsThatPropertysShareOfACommonInvoice() {
        pisr(lifts, "LM-500", AUG_1, common(amc, "1000.00", "5", VoucherLineSplitMode.AMOUNT,
                share(p1, "800.00"), share(p2, null)));
        List<OpenItemDTO> forP2 = payables.openItemsNow(lifts.getId(), null, p2.getId(), true);
        assertThat(forP2).hasSize(1);
        assertThat(forP2.get(0).gross()).isEqualByComparingTo("210.00");   // 200 + 5% VAT
        assertThat(payables.openItemsNow(lifts.getId(), null, p3.getId(), true)).isEmpty();
    }

    /**
     * PR #547 I2: a three-way equal split with VAT. The net is 333.33 / 333.33 /
     * 333.34 and the VAT 16.66 / 16.66 / 16.68 (the last takes the remainder), so
     * the property gross shares add up to the invoice's 1,050.00 exactly, on
     * payables open items by property and in the statement pack's section 7.
     */
    @Test
    void aCommonInvoicesPropertyGrossSharesAddUpToItsGross() {
        Voucher inv = pisr(lifts, "LM-600", AUG_1, common(amc, "1000.00", "5", VoucherLineSplitMode.EQUAL,
                share(p1, null), share(p2, null), share(p3, null)));
        assertThat(vouchers.get(inv.getId()).getLines().get(0).getSplits()).extracting(VoucherLineSplit::getVatAmount)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("16.66"), new BigDecimal("16.66"), new BigDecimal("16.68"));

        BigDecimal openSum = BigDecimal.ZERO;
        for (Property p : List.of(p1, p2, p3)) {
            List<OpenItemDTO> items = payables.openItemsNow(lifts.getId(), null, p.getId(), true);
            assertThat(items).hasSize(1);
            openSum = openSum.add(items.get(0).gross());
        }
        assertThat(openSum).isEqualByComparingTo("1050.00");

        bpv(lifts, AUG_15, "1050.00", "TRF-600", to(inv, "1050.00"));
        BigDecimal paidSum = BigDecimal.ZERO;
        for (Property p : List.of(p1, p2, p3)) {
            PropertyStatementDTO st = statements.statement(p.getId(), AUG_1, AUG_31, null);
            paidSum = paidSum.add(st.sections().stream().filter(x -> x.key().equals("expensesPaid")).findFirst()
                    .orElseThrow().figures().stream().filter(f -> f.key().equals("allocatedPaid")).findFirst()
                    .orElseThrow().amount());
        }
        assertThat(paidSum).isEqualByComparingTo("1050.00");
    }

    // ------------------------------------------------------------------ 3. part payment on one voucher

    @Test
    void onePaymentVoucherPartPaysASuppliersInvoicesAndTheRemainderStaysOpen() {
        Voucher a = pisr(pest, "PC-5001", AUG_1, line(pestP1, "1000.00", "0", p1));
        Voucher b = pisr(pest, "PC-5002", AUG_1, line(pestP1, "2000.00", "0", p1));
        Voucher c = pisr(pest, "PC-5003", AUG_1, line(pestP1, "500.00", "0", p1));

        // One BPV of 1,800: PC-5001 in full, 800 of PC-5002, nothing on PC-5003.
        bpv(pest, AUG_15, "1800.00", "TRF-1", to(a, "1000.00"), to(b, "800.00"));

        assertThat(item(pest, "PC-5001").status()).isEqualTo("PAID");
        assertThat(item(pest, "PC-5002").status()).isEqualTo("PART_PAID");
        assertThat(item(pest, "PC-5002").open()).isEqualByComparingTo("1200.00");
        assertThat(item(pest, "PC-5003").status()).isEqualTo("OPEN");
        assertThat(payables.openItemsNow(pest.getId(), null, null, true))
                .extracting(OpenItemDTO::invoiceNumber).containsExactlyInAnyOrder("PC-5002", "PC-5003");
        // The supplier's ledger (debit-positive) owes exactly what the open items say: 1,200 + 500.
        assertThat(payables.ledgerBalance(pest.getId(), AUG_31)).isEqualByComparingTo("-1700.00");

        // A later payment settles the remainder.
        bpv(pest, SEP_10, "1200.00", "TRF-2", to(b, "1200.00"));
        assertThat(item(pest, "PC-5002").status()).isEqualTo("PAID");
        assertThat(item(pest, "PC-5002").open()).isEqualByComparingTo("0.00");
    }
}
