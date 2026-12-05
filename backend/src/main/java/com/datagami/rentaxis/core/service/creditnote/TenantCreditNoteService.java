package com.datagami.rentaxis.core.service.creditnote;

import com.datagami.rentaxis.api.dto.creditnote.TenantCreditNoteDTO;
import com.datagami.rentaxis.api.dto.creditnote.TenantCreditNoteRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.lease.LeaseChequeRegistrar;
import com.datagami.rentaxis.core.service.lease.LeaseVat;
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
import com.datagami.rentaxis.domain.entity.enums.VatTaxPointKind;
import com.datagami.rentaxis.domain.entity.enums.VatTaxPointStatus;
import com.datagami.rentaxis.domain.repository.AccountRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.TaxInvoiceRepository;
import com.datagami.rentaxis.domain.repository.VatTaxPointRepository;
import org.springframework.beans.factory.annotation.Autowired;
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
 * <p><b>Receivable.</b> Nothing in the cheque register moves: the tenant's receivable
 * goes down by the total, so what they still owe is lower, or, when every instalment
 * is paid, the credit stays on their account for a later charge or the settlement to
 * use (the credit addendum's CREDIT excess does the same).</p>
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

    private final LeaseRepository leases;
    private final LeaseLineRepository leaseLines;
    private final AccountRepository accounts;
    private final VatTaxPointRepository points;
    private final TaxInvoiceRepository taxInvoices;
    private final PostingService posting;
    private final VatTaxPointService vatTaxPoints;
    private final LeaseAccessPolicy leaseAccessPolicy;

    private ManualPostingDates manualDates = ManualPostingDates.system();

    public TenantCreditNoteService(LeaseRepository leases, LeaseLineRepository leaseLines, AccountRepository accounts,
                                   VatTaxPointRepository points, TaxInvoiceRepository taxInvoices,
                                   PostingService posting, VatTaxPointService vatTaxPoints,
                                   LeaseAccessPolicy leaseAccessPolicy) {
        this.leases = leases;
        this.leaseLines = leaseLines;
        this.accounts = accounts;
        this.points = points;
        this.taxInvoices = taxInvoices;
        this.posting = posting;
        this.vatTaxPoints = vatTaxPoints;
        this.leaseAccessPolicy = leaseAccessPolicy;
    }

    @Autowired(required = false)
    public void setManualPostingDates(ManualPostingDates manualDates) {
        this.manualDates = manualDates;
    }

    /** Posts the credit note and, when it carries VAT, its tax credit note. */
    @Transactional
    public TenantCreditNoteDTO post(UUID leaseId, TenantCreditNoteRequest r) {
        Lease lease = leases.findById(leaseId).orElseThrow(() -> new NotFoundException("Lease not found"));
        requireOwnTenant(lease.getTenantId(), "Lease not found");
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
        JournalEntry entry = posting.post(PostingRequest.ofPairs(JournalDocType.SCN, on, narration,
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
        if (original.getDocType() != JournalDocType.SCN || original.getLeaseId() == null) return;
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
