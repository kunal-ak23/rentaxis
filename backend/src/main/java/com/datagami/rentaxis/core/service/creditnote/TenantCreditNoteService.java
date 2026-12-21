package com.datagami.rentaxis.core.service.creditnote;

import com.datagami.rentaxis.api.dto.creditnote.TenantCreditNoteDTO;
import com.datagami.rentaxis.api.dto.creditnote.TenantCreditNoteRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.lease.LeaseChequeRegistrar;
import com.datagami.rentaxis.core.service.lease.LeaseVat;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.core.service.ledger.IncomeLeafRule;
import com.datagami.rentaxis.core.service.ledger.ManualPostingDates;
import com.datagami.rentaxis.core.service.ledger.PostingDatePath;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.vat.VatTaxPointService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.TaxInvoice;
import com.datagami.rentaxis.domain.entity.VatTaxPoint;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.SettlementStatus;
import com.datagami.rentaxis.domain.entity.enums.VatTaxPointKind;
import com.datagami.rentaxis.domain.entity.enums.VatTaxPointStatus;
import com.datagami.rentaxis.domain.repository.AccountRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementRepository;
import com.datagami.rentaxis.domain.repository.TaxInvoiceRepository;
import com.datagami.rentaxis.domain.repository.VatTaxPointRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * A credit note to a tenant on a contract (sales credit note, {@code SCN}): a goodwill
 * rent reduction, or a charge raised in error taken back. The mirror of the contract's
 * journal voucher ({@code PenaltyAssessmentService#raiseJournalVoucher}), posted
 * through {@link PostingService} as one journal:
 *
 * <pre>
 *   Dr the income account picked      net
 *   Dr OUTPUT_VAT                     VAT    (only when the credit carries VAT)
 *       Cr the contract's receivable  net + VAT
 * </pre>
 *
 * <p><b>VAT</b> follows the rule a charge's part-credit already uses
 * ({@code PenaltyAssessmentService#creditPart}): 5 % of the net, debited to Output VAT
 * on the credit note's date and documented by a tax credit note through
 * {@link VatTaxPointService#recordChargeVat} with negative amounts (a POSTED
 * {@code CHARGE} point). Only a contract that carries VAT (its rent does) may credit
 * VAT back.</p>
 *
 * <p><b>VAT cap.</b> The VAT credited never exceeds the VAT already declared on the
 * contract and not yet credited: the sum of its POSTED tax points (instalments,
 * contract, charges, and earlier credit notes as negative points, their reversals as
 * positive ones). Deferred or PLANNED VAT is never touched, so on an INSTALMENT
 * contract VAT can be credited once an instalment's tax invoice exists.</p>
 *
 * <p><b>Amount ceiling.</b> The credit (gross) never exceeds what the contract charged
 * on its receivable (contract postings, reductions, charges and journal vouchers, net)
 * less earlier credit notes still standing.</p>
 *
 * <p><b>Receivable.</b> The credit lowers the tenant's balance in the ledger. Registered
 * cheques keep their amounts; the credit is settled at move-out or against a later
 * payment. Allocation to instalments comes with receipt allocation.</p>
 *
 * <p><b>Locking.</b> Posting takes the lease row's pessimistic lock, the one settlement
 * finalise takes, so a credit note and a finalise serialise; a FINALIZED settlement
 * refuses the credit note. That lock is also what stops a double submit from
 * passing the ceilings twice (there is no request-id mechanism for vouchers).</p>
 *
 * <p><b>Reversal.</b> The journal's source type is {@code MANUAL}, so the journal
 * screen's ordinary Reverse undoes it ({@code JournalService#reverse}); that path calls
 * {@link #afterReversal}, which re-declares the VAT the credit note handed back with a
 * tax invoice dated on the reversal, exactly as reversing a charge credits its VAT back.</p>
 *
 * <p>Every public method is {@code @Transactional}: the tenant filter only applies inside
 * one, so a contract or account of another organisation is simply "not found".</p>
 */
@Service
public class TenantCreditNoteService {

    /** The statuses a contract takes a charge in (a journal voucher's); terminated and closed ones settle instead. */
    static final Set<LeaseStatus> CREDITABLE = EnumSet.of(
            LeaseStatus.ACTIVE, LeaseStatus.NOTICE_GIVEN, LeaseStatus.EXPIRED, LeaseStatus.ON_HOLD, LeaseStatus.RENEWED);

    /** The deposit leaves a receivable line can face; the settlement refunds them, so they are not creditable. */
    static final Set<AccountRole> DEPOSIT_ROLES = EnumSet.of(AccountRole.SECURITY_DEPOSIT, AccountRole.PARKING_DEPOSIT);

    private final LeaseRepository leases;
    private final LeaseLineRepository leaseLines;
    private final AccountRepository accounts;
    private final VatTaxPointRepository points;
    private final TaxInvoiceRepository taxInvoices;
    private final PostingService posting;
    private final VatTaxPointService vatTaxPoints;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final LeaseSettlementRepository settlements;
    private final AccountResolver resolver;
    private final NamedParameterJdbcTemplate jdbc;

    private ManualPostingDates manualDates = ManualPostingDates.system();

    public TenantCreditNoteService(LeaseRepository leases, LeaseLineRepository leaseLines, AccountRepository accounts,
                                   VatTaxPointRepository points, TaxInvoiceRepository taxInvoices,
                                   PostingService posting, VatTaxPointService vatTaxPoints,
                                   LeaseAccessPolicy leaseAccessPolicy, LeaseSettlementRepository settlements,
                                   AccountResolver resolver, NamedParameterJdbcTemplate jdbc) {
        this.leases = leases;
        this.leaseLines = leaseLines;
        this.accounts = accounts;
        this.points = points;
        this.taxInvoices = taxInvoices;
        this.posting = posting;
        this.vatTaxPoints = vatTaxPoints;
        this.leaseAccessPolicy = leaseAccessPolicy;
        this.settlements = settlements;
        this.resolver = resolver;
        this.jdbc = jdbc;
    }

    @Autowired(required = false)
    public void setManualPostingDates(ManualPostingDates manualDates) {
        this.manualDates = manualDates;
    }

    /** Posts the credit note and, when it carries VAT, its tax credit note. */
    @Transactional
    public TenantCreditNoteDTO post(UUID leaseId, TenantCreditNoteRequest r) {
        Lease lease = lockLease(leaseId);
        leaseAccessPolicy.requireManageable(lease);
        if (lease.getPostingJournalId() == null) {
            throw new BusinessRuleViolationException("This contract is not posted yet; there is nothing it owes to credit.",
                    "creditNote.notPosted", Map.of());
        }
        if (!CREDITABLE.contains(lease.getStatus())) {
            throw new BusinessRuleViolationException("This contract is " + lease.getStatus()
                    + "; credit it through its settlement.", "creditNote.notCreditable",
                    Map.of("status", lease.getStatus().name()));
        }
        if (settled(lease.getId())) {
            throw new BusinessRuleViolationException("This contract's settlement is finalised; nothing more can be credited on it.",
                    "creditNote.settled", Map.of());
        }
        String narration = r.narration() == null ? "" : r.narration().trim();
        if (narration.isEmpty()) {
            throw new BusinessRuleViolationException("Say why the credit note is given", "creditNote.reasonRequired", Map.of());
        }
        BigDecimal net = r.amount() == null ? BigDecimal.ZERO : r.amount().setScale(2, RoundingMode.HALF_UP);
        if (net.signum() <= 0) {
            throw new BusinessRuleViolationException("The credit must be more than zero", "creditNote.amount", Map.of());
        }
        if (r.accountId() == null) throw new BusinessRuleViolationException("Pick the income account to debit");
        Account account = accounts.findById(r.accountId()).orElseThrow(() -> new NotFoundException("Account not found"));
        requireOwnTenant(account.getTenantId(), "Account not found");
        UUID propertyId = lease.getUnit() != null && lease.getUnit().getProperty() != null
                ? lease.getUnit().getProperty().getId() : null;
        IncomeLeafRule.require(account, propertyId);

        LocalDate on = r.entryDate() != null ? r.entryDate() : manualDates.today();
        manualDates.require(PostingDatePath.CREDIT_NOTE, on);
        if (lease.getContractDate() != null && on.isBefore(lease.getContractDate())) {
            throw new BusinessRuleViolationException("A credit note cannot be dated before the contract ("
                    + lease.getContractDate() + ")", "creditNote.beforeContract",
                    Map.of("contractDate", lease.getContractDate().toString()));
        }

        boolean vatLease = LeaseVat.isVatLease(lease, leaseLines);
        if (Boolean.TRUE.equals(r.vatable()) && !vatLease) {
            throw new BusinessRuleViolationException("This contract carries no VAT, so its credit note cannot either.",
                    "creditNote.vatOnNonVatLease", Map.of());
        }
        boolean vatable = r.vatable() != null ? r.vatable() : vatLease;
        BigDecimal vat = vatable ? LeaseVat.vatOfNet(net) : BigDecimal.ZERO.setScale(2);
        if (vat.signum() > 0) requireDeclaredVat(lease, vat);
        requireWithinReceivable(lease, propertyId, net.add(vat));

        List<PostingRequest.Pair> pairs = new ArrayList<>();
        pairs.add(PostingRequest.pair(
                PostingRequest.dr(account.getId(), net).withNarration(narration),
                LeaseChequeRegistrar.crReceivable(lease, net).withNarration(narration)));
        if (vat.signum() > 0) {
            String vatNarration = "VAT on " + narration;
            pairs.add(PostingRequest.pair(
                    PostingRequest.dr(AccountRole.OUTPUT_VAT, vat).withNarration(vatNarration),
                    LeaseChequeRegistrar.crReceivable(lease, vat).withNarration(vatNarration)));
        }
        JournalEntry entry = posting.post(PostingRequest.ofPairs(JournalDocType.CRN, on, narration,
                LeaseChequeRegistrar.dimensions(lease, null), JournalSourceType.MANUAL, null, null, pairs));
        // The VAT handed back goes on a tax credit note, as a charge's credit does.
        if (vat.signum() > 0) {
            vatTaxPoints.recordChargeVat(lease, on, entry.getId(), net.negate(), vat.negate());
        }
        TaxInvoice document = documentOf(lease.getId(), entry.getId());
        return new TenantCreditNoteDTO(entry.getId(), entry.getEntryNumber(), entry.getEntryDate(), lease.getId(),
                account.getId(), net, vat, net.add(vat), narration,
                document == null ? null : document.getId(), document == null ? null : document.getInvoiceNumber());
    }

    /**
     * Called by the journal screen's Reverse once {@code PostingService.reverse} wrote the
     * mirror of a credit note: the VAT the credit note handed back is declared again, with
     * a tax invoice dated on the reversal (a POSTED {@code CHARGE} point with positive VAT).
     * A credit note without VAT has nothing to re-declare.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void afterReversal(JournalEntry original, JournalEntry mirror) {
        if (!original.getDocType().isTenantCreditNote() || original.getLeaseId() == null) return;
        VatTaxPoint credited = points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(original.getLeaseId(),
                        VatTaxPointStatus.POSTED).stream()
                .filter(p -> p.getKind() == VatTaxPointKind.CHARGE && original.getId().equals(p.getJournalId()))
                .findFirst().orElse(null);
        if (credited == null || credited.getVatAmount() == null || credited.getVatAmount().signum() >= 0) return;
        Lease lease = leases.findById(original.getLeaseId())
                .orElseThrow(() -> new IllegalStateException("Lease " + original.getLeaseId() + " of a credit note is gone"));
        vatTaxPoints.recordChargeVat(lease, mirror.getEntryDate(), mirror.getId(),
                credited.getTaxableAmount().negate(), credited.getVatAmount().negate());
    }

    /**
     * Before the journal screen reverses a credit note: its contract must still be open.
     * A TERMINATED or CLOSED contract, or one whose settlement is FINALIZED, has settled
     * its balance; putting the credit back would reopen it. Takes the lease row lock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireReversible(JournalEntry original) {
        if (!original.getDocType().isTenantCreditNote() || original.getLeaseId() == null) return;
        Lease lease = lockLease(original.getLeaseId());
        if (lease.getStatus() == LeaseStatus.TERMINATED || lease.getStatus() == LeaseStatus.CLOSED || settled(lease.getId())) {
            throw new BusinessRuleViolationException("This credit note's contract is " + lease.getStatus()
                    + (settled(lease.getId()) ? " and settled" : "") + "; the credit note can no longer be reversed.",
                    "creditNote.reverseClosed", Map.of("status", lease.getStatus().name()));
        }
    }

    /**
     * The VAT declared on the contract and not yet credited: every POSTED tax point's VAT
     * (credit notes are negative points, their reversals positive). Deferred and PLANNED
     * VAT are not counted: VAT not yet declared cannot be handed back.
     */
    BigDecimal declaredVat(UUID leaseId) {
        return points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(leaseId, VatTaxPointStatus.POSTED).stream()
                .map(VatTaxPoint::getVatAmount).filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
    }

    private void requireDeclaredVat(Lease lease, BigDecimal vat) {
        BigDecimal declared = declaredVat(lease.getId());
        if (declared.signum() <= 0 && vatTaxPoints.cutOverContract(lease)) {
            // A cut-over contract has no tax points of ours: the previous system declared
            // its VAT, so there is no tax invoice here for a credit to answer, now or later.
            throw new BusinessRuleViolationException("This contract was brought in at cut-over, so VAT on it can't be "
                    + "credited here; post the credit note without VAT.", "creditNote.vatCutOver", Map.of());
        }
        if (declared.signum() <= 0) {
            throw new BusinessRuleViolationException("No VAT is declared on this contract yet, so none can be credited. "
                    + "VAT can be credited once an instalment's tax invoice exists; credit without VAT, or wait.",
                    "creditNote.vatNotDeclared", Map.of());
        }
        if (vat.compareTo(declared) > 0) {
            throw new BusinessRuleViolationException("Only " + money(declared) + " of VAT is declared on this contract "
                    + "and not yet credited; this credit note's VAT is " + money(vat) + ".",
                    "creditNote.vatOverDeclared", Map.of("declared", money(declared), "vat", money(vat)));
        }
    }

    /**
     * What the contract charged on its receivable, less credit notes still standing: the
     * net of its receivable lines on contract postings (TCO), reductions (TCC), charges
     * (PEN), debit notes (DRN) and journal vouchers (JV), plus the (negative) credit note lines (CRN, SCN); reversed entries and
     * reversal mirrors left out.
     *
     * <p>The deposit is not creditable: the TCO debits the receivable for it too, but the
     * settlement refunds it, so crediting it here would pay it twice. A receivable line is
     * left out when the account it faces (its contra) is a deposit: the property's
     * {@code SECURITY_DEPOSIT} or {@code PARKING_DEPOSIT} leaf, or the account a DEPOSIT
     * line on this contract credits.</p>
     */
    BigDecimal creditable(Lease lease, UUID propertyId) {
        UUID receivable = lease.getReceivableAccountId() != null ? lease.getReceivableAccountId()
                : resolver.resolve(AccountRole.RENT_RECEIVABLE, propertyId).getId();
        List<UUID> depositLeaves = new ArrayList<>();
        for (AccountRole role : DEPOSIT_ROLES) {
            Account leaf = resolver.resolveOrNull(role, propertyId);
            if (leaf != null) depositLeaves.add(leaf.getId());
        }
        // "not in ()" is not SQL; the nil UUID names no account.
        if (depositLeaves.isEmpty()) depositLeaves.add(new UUID(0L, 0L));
        BigDecimal v = jdbc.queryForObject("""
                select coalesce(sum(l.debit - l.credit), 0)
                from journal_lines l join journal_entries e on e.id = l.journal_entry_id and e.tenant_id = :t
                where l.tenant_id = :t and l.lease_id = :lease and l.account_id = :receivable
                  and e.status = 'POSTED' and e.reversal_of_id is null
                  and e.doc_type in ('TCO', 'TCC', 'PEN', 'JV', 'DRN', 'SCN', 'CRN')
                  and (l.contra_account_id is null or l.contra_account_id not in (:depositLeaves))
                  and not exists (select 1 from lease_lines ll join charge_types ct on ct.id = ll.charge_type_id
                                  where ll.tenant_id = :t and ll.lease_id = :lease and ct.behaviour = 'DEPOSIT'
                                    and ll.credit_account_id = l.contra_account_id)
                """, new MapSqlParameterSource("t", lease.getTenantId()).addValue("lease", lease.getId())
                .addValue("receivable", receivable).addValue("depositLeaves", depositLeaves), BigDecimal.class);
        return (v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP);
    }

    private void requireWithinReceivable(Lease lease, UUID propertyId, BigDecimal gross) {
        BigDecimal ceiling = creditable(lease, propertyId);
        if (gross.compareTo(ceiling) > 0) {
            throw new BusinessRuleViolationException("This credit (" + money(gross) + " with VAT) is more than the contract "
                    + "has charged and not yet credited (" + money(ceiling.max(BigDecimal.ZERO)) + ").",
                    "creditNote.overReceivable",
                    Map.of("amount", money(gross), "ceiling", money(ceiling.max(BigDecimal.ZERO))));
        }
    }

    private boolean settled(UUID leaseId) {
        return settlements.findByLeaseId(leaseId).map(s -> s.getStatus() == SettlementStatus.FINALIZED).orElse(false);
    }

    /** "1,200.00": how the register's own refusals print money (SettlementService.formatMoney). */
    private static String money(BigDecimal value) {
        return String.format(java.util.Locale.ROOT, "%,.2f", value.setScale(2, java.math.RoundingMode.HALF_UP));
    }

    /** The lease under its row lock: the one {@code SettlementService.finalizeSettlement} takes, so the two serialise. */
    private Lease lockLease(UUID leaseId) {
        Lease lease;
        try {
            lease = leases.findByIdForUpdate(leaseId).orElseThrow(() -> new NotFoundException("Lease not found"));
        } catch (PessimisticLockingFailureException e) {
            throw new BusinessRuleViolationException("This contract is being updated by another request. Please try again.");
        }
        requireOwnTenant(lease.getTenantId(), "Lease not found");
        return lease;
    }

    private TaxInvoice documentOf(UUID leaseId, UUID journalId) {
        return points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(leaseId, VatTaxPointStatus.POSTED).stream()
                .filter(p -> journalId.equals(p.getJournalId()))
                .findFirst()
                .flatMap(p -> taxInvoices.findByTaxPointId(p.getId()))
                .orElse(null);
    }

    /** Belt and braces over the tenant filter: an id of another organisation is "not found". */
    private static void requireOwnTenant(UUID ownerTenantId, String notFound) {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null || !tenantId.equals(ownerTenantId)) throw new NotFoundException(notFound);
    }
}
