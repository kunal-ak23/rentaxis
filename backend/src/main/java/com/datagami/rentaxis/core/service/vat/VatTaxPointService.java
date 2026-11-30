package com.datagami.rentaxis.core.service.vat;

import com.datagami.rentaxis.api.dto.vat.VatTaxPointDTO;
import com.datagami.rentaxis.api.dto.vat.VatTaxPointRunResult;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.TaxInvoice;
import com.datagami.rentaxis.domain.entity.TenantFiscalSettings;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.VatTaxPoint;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.VatTaxPointKind;
import com.datagami.rentaxis.domain.entity.enums.VatTaxPointStatus;
import com.datagami.rentaxis.domain.entity.enums.VatTiming;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.JournalEntryRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.TenantFiscalSettingsRepository;
import com.datagami.rentaxis.domain.repository.VatTaxPointRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The VAT tax point schedule of every INSTALMENT lease (spec 2026-09-24 §1).
 *
 * <p><b>The rule.</b> UAE VAT Decree-Law Art. 26 (periodic supplies): an
 * instalment's date of supply is the earliest of the tax invoice, the payment due
 * date and receipt of payment. The contract is not a tax invoice, so
 * <b>tax point = min(cheque date, cleared date)</b>. A PDC handed over at signing is
 * not payment (product decision 2026-09-24), and a bounce does not move the tax point
 * — the due date passed, so the VAT is due.</p>
 *
 * <p><b>Shape.</b> The schedule is built when rows join the books (post, extension,
 * addendum, amendment) — one PLANNED point per VAT-bearing row. {@link
 * VatTaxPointJob} posts every PLANNED point whose date has come, each in its own
 * transaction through {@link VatTaxPointPoster}; an early receipt and a
 * termination post theirs in the caller's transaction. A cut-over contract has no
 * schedule at all: PACT declared its VAT on the contract date, so the import posts it
 * on the CONTRACT model. Posting is the
 * only way a point's VAT reaches {@code OUTPUT_VAT}, and {@code PostingService} is
 * the only way anything reaches the ledger.</p>
 *
 * <p><b>Tenant isolation.</b> Every read is inside a transaction, so {@code
 * TenantAspect} has the Hibernate filter on; the job's candidate query also names
 * the tenant explicitly, and the poster re-checks the point's tenant under the lock.
 * A lease id arriving from a request is resolved through
 * {@code findByIdScopedToTenant} and the lease access policy.</p>
 */
@Service
public class VatTaxPointService {

    private static final Logger log = LoggerFactory.getLogger(VatTaxPointService.class);

    /** Rows that are, or were, a real instalment of the contract — what gets a tax point. */
    private static final Set<ChequeStatus> SCHEDULABLE = EnumSet.of(ChequeStatus.REGISTERED, ChequeStatus.DEPOSITED,
            ChequeStatus.CLEARED, ChequeStatus.ONLINE_PENDING, ChequeStatus.BOUNCED);

    /** Rows a PLANNED VAT share may be moved onto: still to be collected. */
    private static final Set<ChequeStatus> PENDING = EnumSet.of(ChequeStatus.REGISTERED, ChequeStatus.DEPOSITED,
            ChequeStatus.ONLINE_PENDING);

    /** Ruling R11: refuses a contract invoice dated in a filed VAT period. Setter-injected. */
    private VatPeriodLock documentLock;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDocumentLock(VatPeriodLock documentLock) {
        this.documentLock = documentLock;
    }

    private final VatTaxPointRepository points;
    private final ChequeRepository cheques;
    private final LeaseRepository leases;
    private final JournalEntryRepository journals;
    private final TenantFiscalSettingsRepository fiscalSettings;
    private final VatTaxPointPoster poster;
    private final TaxInvoiceService taxInvoices;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final TransactionTemplate readTx;
    private final jakarta.persistence.EntityManager entityManager;
    private final com.datagami.rentaxis.domain.repository.LeaseLineRepository leaseLines;

    private final com.datagami.rentaxis.domain.repository.LeaseAddendumRepository addenda;

    public VatTaxPointService(VatTaxPointRepository points, ChequeRepository cheques, LeaseRepository leases,
                              JournalEntryRepository journals, TenantFiscalSettingsRepository fiscalSettings,
                              VatTaxPointPoster poster, TaxInvoiceService taxInvoices,
                              LeaseAccessPolicy leaseAccessPolicy, PlatformTransactionManager transactionManager,
                              jakarta.persistence.EntityManager entityManager,
                              com.datagami.rentaxis.domain.repository.LeaseLineRepository leaseLines,
                              com.datagami.rentaxis.domain.repository.LeaseAddendumRepository addenda) {
        this.addenda = addenda;
        this.entityManager = entityManager;
        this.leaseLines = leaseLines;
        this.points = points;
        this.cheques = cheques;
        this.leases = leases;
        this.journals = journals;
        this.fiscalSettings = fiscalSettings;
        this.poster = poster;
        this.taxInvoices = taxInvoices;
        this.leaseAccessPolicy = leaseAccessPolicy;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
    }

    /** min(cheque date, cleared date) — the rule in the class note. */
    public static LocalDate taxPointDate(Cheque c) {
        LocalDate due = c.getChequeDate();
        LocalDate cleared = c.getClearedAt();
        if (due == null) return cleared;
        if (cleared == null) return due;
        return cleared.isBefore(due) ? cleared : due;
    }

    /**
     * The point claimed {@code FOR UPDATE} and re-read (review P2-1). Every writer
     * goes through this before it looks at the status, so a point the job has just
     * posted is seen as POSTED, never overwritten from a stale PLANNED read; the
     * {@code @Version} column is the backstop.
     */
    private VatTaxPoint lock(VatTaxPoint p) {
        entityManager.flush();
        entityManager.refresh(p, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        return p;
    }

    /** Claims every point in id order (see {@link #lock}) and returns them in the order given. */
    private List<VatTaxPoint> lockAllInIdOrder(List<VatTaxPoint> ps) {
        ps.stream().sorted(java.util.Comparator.comparing(VatTaxPoint::getId)).forEach(this::lock);
        return ps;
    }

    /**
     * {@code books_locked_through}, read {@code FOR SHARE}: a writer about to create
     * or move a tax point holds the settings row against {@code lockThrough}, which
     * takes it {@code FOR UPDATE} — so the lock and the point cannot pass each other
     * (review P3-3). Null when the tenant has no settings row or no lock.
     */
    private LocalDate lockedThroughShared(UUID tenantId) {
        if (tenantId == null) return null;
        // A tenant's first lockThrough creates the row in its own transaction; with
        // no row here there would be nothing to hold (re-review N6). The insert waits
        // on an uncommitted one, which is the ordering wanted.
        fiscalSettings.insertDefaultIfAbsent(tenantId);
        @SuppressWarnings("unchecked")
        List<Object> rows = entityManager.createNativeQuery(
                        "select books_locked_through from tenant_fiscal_settings where tenant_id = ?1 for share")
                .setParameter(1, tenantId)
                .getResultList();
        if (rows.isEmpty() || rows.get(0) == null) return null;
        Object v = rows.get(0);
        return v instanceof java.sql.Date d ? d.toLocalDate() : (LocalDate) v;
    }

    // ------------------------------------------------------------------
    // building
    // ------------------------------------------------------------------

    /**
     * One PLANNED point for every VAT-bearing row of the lease that has none.
     * Idempotent — a row with a live point is skipped — which is what lets every
     * event that adds rows (post, extension, addendum, amendment) call the same
     * method. A legacy CONTRACT lease has no schedule.
     */
    @Transactional
    public void buildForLease(UUID leaseId) {
        Lease lease = lease(leaseId);
        if (lease.getVatTiming() != VatTiming.INSTALMENT) return;
        // A lease whose lines charge no VAT has nothing to declare, whatever its rows
        // say (review P2-4): the post refuses such a grid, and this is the backstop.
        BigDecimal charged = BigDecimal.ZERO;
        for (var line : leaseLines.findByLease_IdOrderBySeqNoAsc(leaseId)) {
            charged = charged.add(com.datagami.rentaxis.core.service.lease.LeaseVat.vatOf(line));
        }
        if (charged.signum() == 0) return;
        // Shared lock on the settings row: lockThrough takes it exclusively, so a
        // lock cannot move over a point this is creating (review P3-3).
        LocalDate locked = lockedThroughShared(lease.getTenantId());
        boolean created = false;
        for (Cheque c : cheques.findByLease_IdOrderBySeqNoAsc(leaseId)) {
            if (c.getVatAmount() == null || c.getVatAmount().signum() <= 0) continue;
            if (!SCHEDULABLE.contains(c.getStatus())) continue;
            if (points.findLiveByChequeId(c.getId()).isPresent()) continue;
            VatTaxPoint p = plannedFor(lease, c);
            if (locked != null && !p.getTaxPointDate().isAfter(locked)) {
                throw new BusinessRuleViolationException("Instalment " + label(c) + "'s VAT tax point ("
                        + p.getTaxPointDate() + ") falls in a locked period: books are locked through " + locked + ".");
            }
            points.save(p);
            created = true;
        }
        if (created && (lease.getVatTrn() == null || lease.getVatTrn().isBlank())) {
            // The first tax point this lease gets, whichever door made it (a post, or
            // an addendum on a lease that posted without VAT): its invoices fall back
            // to this TRN if the organisation's is cleared later (re-review N4).
            String trn = taxInvoices.currentTrn(lease.getTenantId());
            if (trn != null) {
                lease.setVatTrn(trn);
                leases.save(lease);
            }
        }
    }

    private VatTaxPoint plannedFor(Lease lease, Cheque c) {
        VatTaxPoint p = new VatTaxPoint();
        p.setTenantId(lease.getTenantId());
        p.setLeaseId(lease.getId());
        p.setChequeId(c.getId());
        stampWhere(p, lease);
        p.setKind(VatTaxPointKind.INSTALMENT);
        p.setTaxPointDate(taxPointDate(c));
        p.setTaxableAmount(nz(c.getVatTaxableAmount()));
        p.setVatAmount(c.getVatAmount());
        p.setStatus(VatTaxPointStatus.PLANNED);
        return p;
    }

    private static void stampWhere(VatTaxPoint p, Lease lease) {
        Unit unit = lease.getUnit();
        Property property = unit == null ? null : unit.getProperty();
        p.setPropertyId(property == null ? null : property.getId());
        p.setUnitId(unit == null ? null : unit.getId());
        p.setRenterId(lease.getRenter() == null ? null : lease.getRenter().getId());
        p.setEmirate(property == null || property.getEmirate() == null ? null : property.getEmirate().name());
    }

    // ------------------------------------------------------------------
    // the cheque lifecycle
    // ------------------------------------------------------------------

    /**
     * The row was received on {@code clearedOn}. Received before it fell due, the
     * receipt is the tax point: the point moves to that date and posts now, inside
     * the clearing's transaction (spec 2026-09-24 §1, "Row received early").
     * Received on or after its due date, nothing changes — the due date already was
     * the tax point, and the job posts (or has posted) it there.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void onCleared(Cheque cheque, LocalDate clearedOn) {
        if (clearedOn == null) return;
        VatTaxPoint point = points.findLiveByChequeId(cheque.getId()).map(this::lock).orElse(null);
        if (point == null || point.getStatus() != VatTaxPointStatus.PLANNED) return;
        if (!clearedOn.isBefore(point.getTaxPointDate())) return;
        point.setTaxPointDate(clearedOn);
        points.saveAndFlush(point);
        poster.postJoining(point.getId());
    }

    /**
     * The date written on a REGISTERED row changed. A PLANNED point follows it; a
     * POSTED one stays where it was declared (spec: "a date change is allowed and
     * leaves the posted VTP alone"). A new date inside the period lock is refused,
     * because the job would never post it there.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void onChequeDateChanged(Cheque cheque) {
        VatTaxPoint point = points.findLiveByChequeId(cheque.getId()).map(this::lock).orElse(null);
        if (point == null || point.getStatus() != VatTaxPointStatus.PLANNED) return;
        LocalDate date = taxPointDate(cheque);
        LocalDate locked = lockedThroughShared(cheque.getTenantId());
        if (locked != null && date != null && !date.isAfter(locked)) {
            throw new BusinessRuleViolationException("Instalment " + label(cheque) + "'s VAT tax point would move to "
                    + date + ", inside the locked period (books are locked through " + locked + ").");
        }
        point.setTaxPointDate(date);
        points.save(point);
    }

    /** F14-38: a row whose VAT is still undeclared cannot be written off (declare it first; it then stays declared). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeWriteOff(Cheque row) {
        points.findLiveByChequeId(row.getId()).filter(p -> p.getStatus() == VatTaxPointStatus.PLANNED
                        && p.getVatAmount().signum() > 0)
                .ifPresent(p -> {
                    throw new BusinessRuleViolationException("Instalment " + label(row) + " carries VAT not declared yet;"
                            + " post the VAT tax points through its date first.", "badDebt.vatNotDeclared",
                            java.util.Map.of("row", label(row)));
                });
    }

    /**
     * A REGISTERED row is being cancelled. Its PLANNED VAT has to go somewhere, or
     * it is stranded in the deferred account for ever: onto another pending row of
     * the same lease named by {@code moveToChequeId}, in this same request — or the
     * cancel is refused (spec 2026-09-24 §1). A row whose VAT is already declared, or
     * that carries none, cancels freely.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeCancel(Cheque cancelled, UUID moveToChequeId) {
        VatTaxPoint point = points.findLiveByChequeId(cancelled.getId()).map(this::lock).orElse(null);
        if (point == null || point.getStatus() != VatTaxPointStatus.PLANNED || point.getVatAmount().signum() <= 0) {
            return;
        }
        if (moveToChequeId == null) {
            throw new BusinessRuleViolationException("Instalment " + label(cancelled) + " carries VAT of "
                    + point.getVatAmount().setScale(2, RoundingMode.HALF_UP)
                    + " that has not been declared yet. Choose another pending instalment of this lease to move"
                    + " it to, and cancel again.");
        }
        Cheque target;
        try {
            target = cheques.findByIdForUpdate(moveToChequeId).orElse(null);
        } catch (org.springframework.dao.PessimisticLockingFailureException e) {
            throw new com.datagami.rentaxis.api.exception.RowLockedException(
                    "The instalment to move the VAT to is being updated by another request. Please try again.");
        }
        target = java.util.Optional.ofNullable(target)
                .filter(c -> c.getLease() != null && c.getLease().getId().equals(cancelled.getLease().getId()))
                .filter(c -> !c.getId().equals(cancelled.getId()))
                .orElseThrow(() -> new BusinessRuleViolationException(
                        "The instalment to move the VAT to must be another row of the same lease."));
        if (target.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT) {
            // A deposit is not a supply; VAT moved onto it would be a tax invoice on a
            // refundable deposit (re-review N5).
            throw new BusinessRuleViolationException("Instalment " + label(target) + " is a deposit, which carries"
                    + " no VAT; move the VAT onto a rent or fee instalment.");
        }
        if (!PENDING.contains(target.getStatus())) {
            throw new BusinessRuleViolationException("Instalment " + label(target) + " is " + target.getStatus()
                    + "; VAT can only move onto an instalment that is still to be collected.");
        }
        // The VAT would be declared on the target's tax point: one inside the locked
        // period would never post (review P2-2).
        LocalDate targetDate = taxPointDate(target);
        LocalDate locked = lockedThroughShared(cancelled.getTenantId());
        if (locked != null && targetDate != null && !targetDate.isAfter(locked)) {
            throw new BusinessRuleViolationException("Instalment " + label(target) + "'s VAT tax point (" + targetDate
                    + ") falls in a locked period: books are locked through " + locked
                    + ". Move the VAT onto an instalment dated after it.");
        }
        VatTaxPoint targetPoint = points.findLiveByChequeId(target.getId()).map(this::lock).orElse(null);
        if (targetPoint != null && targetPoint.getStatus() != VatTaxPointStatus.PLANNED) {
            throw new BusinessRuleViolationException("VAT on instalment " + label(target)
                    + " is already declared; move the VAT onto an instalment whose tax point is still to come.");
        }
        target.setVatAmount(nz(target.getVatAmount()).add(point.getVatAmount()));
        target.setVatTaxableAmount(nz(target.getVatTaxableAmount()).add(point.getTaxableAmount()));
        cheques.save(target);
        cancelled.setVatAmount(BigDecimal.ZERO);
        cancelled.setVatTaxableAmount(BigDecimal.ZERO);
        point.setStatus(VatTaxPointStatus.CANCELLED);
        points.saveAndFlush(point);
        if (targetPoint == null) {
            points.save(plannedFor(lease(cancelled.getLease().getId()), target));
        } else {
            targetPoint.setVatAmount(target.getVatAmount());
            targetPoint.setTaxableAmount(target.getVatTaxableAmount());
            points.save(targetPoint);
        }
    }

    /**
     * Plan A4: a REGISTERED row is being replaced before it was banked. Its PLANNED
     * VAT goes with the instalment onto the replacement rows, split by amount
     * (the last row takes the rounding), so no row carries VAT it cannot collect:
     * a replacement's VAT is never more than its own gross. A row whose VAT is
     * already declared, or that carries none, moves nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeReplace(Cheque original, List<Cheque> replacements) {
        VatTaxPoint point = points.findLiveByChequeId(original.getId()).map(this::lock).orElse(null);
        if (point == null || point.getStatus() != VatTaxPointStatus.PLANNED || point.getVatAmount().signum() <= 0) {
            return;
        }
        BigDecimal total = BigDecimal.ZERO;
        for (Cheque r : replacements) total = total.add(nz(r.getAmount()));
        if (replacements.isEmpty() || total.signum() <= 0) {
            throw new BusinessRuleViolationException("Instalment " + label(original)
                    + " carries undeclared VAT; its replacements must collect something to carry it.");
        }
        LocalDate locked = lockedThroughShared(original.getTenantId());
        BigDecimal vat = point.getVatAmount();
        BigDecimal taxable = nz(point.getTaxableAmount());
        BigDecimal vatLeft = vat;
        BigDecimal taxableLeft = taxable;
        List<BigDecimal[]> shares = new ArrayList<>(replacements.size());
        for (int i = 0; i < replacements.size(); i++) {
            Cheque target = replacements.get(i);
            boolean last = i == replacements.size() - 1;
            BigDecimal amount = nz(target.getAmount());
            // Rounded DOWN for every row but the last, which takes what is left: each
            // share is then never negative, and the shares add up to the whole exactly.
            BigDecimal v = last ? vatLeft : vat.multiply(amount).divide(total, 2, RoundingMode.DOWN);
            BigDecimal tx = last ? taxableLeft : taxable.multiply(amount).divide(total, 2, RoundingMode.DOWN);
            if (v.signum() < 0 || tx.signum() < 0) {
                throw new IllegalStateException("VAT share of " + label(target) + " came out negative");
            }
            if (v.compareTo(amount) > 0) {
                throw new BusinessRuleViolationException("Replacement " + label(target) + " of "
                        + amount.setScale(2, RoundingMode.HALF_UP) + " cannot carry its "
                        + v.setScale(2, RoundingMode.HALF_UP) + " share of the instalment's VAT.");
            }
            if (v.signum() > 0 && target.getRowKind() == com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT) {
                throw new BusinessRuleViolationException("Replacement " + label(target)
                        + " is a deposit, which carries no VAT; replace with a rent or fee instalment.");
            }
            LocalDate targetDate = taxPointDate(target);
            if (v.signum() > 0 && locked != null && targetDate != null && !targetDate.isAfter(locked)) {
                throw new BusinessRuleViolationException("Replacement " + label(target) + "'s VAT tax point ("
                        + targetDate + ") falls in a locked period: books are locked through " + locked
                        + ". Date the replacement after it.");
            }
            shares.add(new BigDecimal[] { v, tx });
            vatLeft = vatLeft.subtract(v);
            taxableLeft = taxableLeft.subtract(tx);
            if (vatLeft.signum() < 0 || taxableLeft.signum() < 0) {
                throw new IllegalStateException("VAT shares of " + label(original) + " exceed its VAT");
            }
        }
        original.setVatAmount(BigDecimal.ZERO);
        original.setVatTaxableAmount(BigDecimal.ZERO);
        point.setStatus(VatTaxPointStatus.CANCELLED);
        points.saveAndFlush(point);
        Lease lease = lease(original.getLease().getId());
        for (int i = 0; i < replacements.size(); i++) {
            Cheque target = replacements.get(i);
            BigDecimal v = shares.get(i)[0];
            BigDecimal tx = shares.get(i)[1];
            if (v.signum() <= 0 && tx.signum() <= 0) continue;
            target.setVatAmount(nz(target.getVatAmount()).add(v));
            target.setVatTaxableAmount(nz(target.getVatTaxableAmount()).add(tx));
            cheques.save(target);
            VatTaxPoint targetPoint = points.findLiveByChequeId(target.getId()).map(this::lock).orElse(null);
            if (targetPoint == null) {
                points.save(plannedFor(lease, target));
            } else {
                targetPoint.setVatAmount(target.getVatAmount());
                targetPoint.setTaxableAmount(target.getVatTaxableAmount());
                points.save(targetPoint);
            }
        }
    }

    // ------------------------------------------------------------------
    // amendment
    // ------------------------------------------------------------------

    /**
     * Refused when any instalment's VAT has been declared: "VAT already declared on
     * instalment N; use an addendum" (spec 2026-09-24 §1). Anything settled is never
     * touched and is corrected by a delta.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireNothingDeclared(UUID leaseId) {
        for (VatTaxPoint p : points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(leaseId, VatTaxPointStatus.POSTED)) {
            // A CONTRACT lease's own tax point is the contract's; an amendment
            // re-posts the contract and records the VAT delta (recordContractVat).
            if (p.getKind() == VatTaxPointKind.CONTRACT || p.getKind() == VatTaxPointKind.AMENDMENT) continue;
            // PR #369 R1 P3-2: said by what declared it — an instalment, or a charge / addendum /
            // termination document of this lease.
            String which = p.getChequeId() != null
                    ? "instalment " + cheques.findById(p.getChequeId()).map(VatTaxPointService::label).orElse("")
                    : switch (p.getKind()) {
                        case CHARGE -> "a charge or addendum of this lease (its tax invoice is issued)";
                        case TERMINATION_ADJUSTMENT -> "this lease's termination";
                        case REDUCTION -> "a credit addendum of this lease";
                        case SETTLEMENT -> "this lease's settlement";
                        default -> "this lease";
                    };
            throw new BusinessRuleViolationException("VAT is already declared on " + which.trim()
                    + ", so the contract's lines can no longer be re-posted; change them with an addendum.");
        }
    }

    /** Every PLANNED point of the lease, CANCELLED — the amendment's re-post rebuilds the schedule. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelPlanned(UUID leaseId) {
        for (VatTaxPoint p : lockAllInIdOrder(
                points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(leaseId, VatTaxPointStatus.PLANNED))) {
            if (p.getStatus() == VatTaxPointStatus.POSTED) {
                // The job declared it between the amendment's check and now.
                throw new BusinessRuleViolationException("VAT on " + p.getTaxPointDate()
                        + " was declared while this amendment was being made; use an addendum.");
            }
            if (p.getStatus() != VatTaxPointStatus.PLANNED) continue;
            p.setStatus(VatTaxPointStatus.CANCELLED);
            points.save(p);
        }
        points.flush();
    }

    // ------------------------------------------------------------------
    // termination
    // ------------------------------------------------------------------

    /**
     * What a termination at {@code t} does to the lease's VAT (spec 2026-09-24 §1,
     * "Termination at T"):
     *
     * @param dueByT     Σ VAT of PLANNED points dated ≤ T — posted before the TCR
     * @param pending    P: Σ VAT of PLANNED points dated > T — cancelled
     * @param pendingTaxable the net P is charged on
     * @param unearnedVat U: VAT on the unearned rent
     * @param reversedFromDeferred min(P, U): {@code Dr OUTPUT_VAT_DEFERRED / Cr RENT_RECEIVABLE}
     * @param declaredAtT P − U when P > U: {@code Dr OUTPUT_VAT_DEFERRED / Cr OUTPUT_VAT}
     * @param creditedBack U − P when U > P: {@code Dr OUTPUT_VAT / Cr RENT_RECEIVABLE}
     */
    public record TerminationVat(BigDecimal dueByT, BigDecimal pending, BigDecimal pendingTaxable,
                                 BigDecimal unearnedVat, BigDecimal reversedFromDeferred,
                                 BigDecimal declaredAtT, BigDecimal creditedBack) {
        public static TerminationVat none() {
            BigDecimal z = BigDecimal.ZERO.setScale(2);
            return new TerminationVat(z, z, z, z, z, z, z);
        }
    }

    /** The same arithmetic {@link #settleForTermination} performs, with nothing written. */
    @Transactional(readOnly = true)
    public TerminationVat previewTermination(UUID leaseId, LocalDate t, BigDecimal unearnedVat) {
        Lease lease = lease(leaseId);
        if (lease.getVatTiming() != VatTiming.INSTALMENT) return TerminationVat.none();
        BigDecimal dueByT = BigDecimal.ZERO;
        BigDecimal pending = BigDecimal.ZERO;
        BigDecimal pendingTaxable = BigDecimal.ZERO;
        for (VatTaxPoint p : points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(leaseId, VatTaxPointStatus.PLANNED)) {
            if (p.getTaxPointDate().isAfter(t)) {
                pending = pending.add(p.getVatAmount());
                pendingTaxable = pendingTaxable.add(p.getTaxableAmount());
            } else {
                dueByT = dueByT.add(p.getVatAmount());
            }
        }
        return settlement(dueByT, pending, pendingTaxable, unearnedVat);
    }

    private static TerminationVat settlement(BigDecimal dueByT, BigDecimal p, BigDecimal pTaxable, BigDecimal u) {
        BigDecimal uu = nz(u);
        BigDecimal min = p.min(uu);
        BigDecimal declared = p.compareTo(uu) > 0 ? p.subtract(uu) : BigDecimal.ZERO;
        BigDecimal credited = uu.compareTo(p) > 0 ? uu.subtract(p) : BigDecimal.ZERO;
        return new TerminationVat(s2(dueByT), s2(p), s2(pTaxable), s2(uu), s2(min), s2(declared), s2(credited));
    }

    /**
     * Steps 1 and 2 of the termination: post every PLANNED point dated ≤ T (in this
     * transaction), then cancel the rest and report their total. The caller adds the
     * settling pairs to its TCR and then records the adjustment with
     * {@link #recordTerminationAdjustment}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public TerminationVat settleForTermination(Lease lease, LocalDate t, BigDecimal unearnedVat) {
        if (lease.getVatTiming() != VatTiming.INSTALMENT) return TerminationVat.none();
        BigDecimal dueByT = BigDecimal.ZERO;
        BigDecimal pending = BigDecimal.ZERO;
        BigDecimal pendingTaxable = BigDecimal.ZERO;
        LocalDate locked = lockedThroughShared(lease.getTenantId());
        // Every PLANNED point is claimed before anything is posted, in id order —
        // the order every multi-point writer uses — so a concurrent early receipt
        // (one point, then the document counter) cannot close a cycle with this
        // (re-review N3).
        List<VatTaxPoint> planned = lockAllInIdOrder(
                points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(lease.getId(), VatTaxPointStatus.PLANNED));
        for (VatTaxPoint p : planned) {
            // Posted by the job since the list was read: declared already, so it is
            // neither due at T nor pending (review P2-1).
            if (p.getStatus() != VatTaxPointStatus.PLANNED) continue;
            if (!p.getTaxPointDate().isAfter(t)) {
                if (locked != null && !p.getTaxPointDate().isAfter(locked)) {
                    // Unreachable when every door checks the lock (review P2-2); said
                    // plainly rather than as the ledger's generic refusal if not.
                    throw new BusinessRuleViolationException("VAT of " + s2(p.getVatAmount()) + " on "
                            + p.getTaxPointDate() + " has not been declared and falls in the locked period (books are"
                            + " locked through " + locked + "). It has to be declared before this lease can be"
                            + " terminated; reopen that period, run the tax points, and terminate again.");
                }
                poster.postJoining(p.getId());
                dueByT = dueByT.add(p.getVatAmount());
            } else {
                pending = pending.add(p.getVatAmount());
                pendingTaxable = pendingTaxable.add(p.getTaxableAmount());
                p.setStatus(VatTaxPointStatus.CANCELLED);
                points.save(p);
            }
        }
        points.flush();
        return settlement(dueByT, pending, pendingTaxable, unearnedVat);
    }

    /**
     * F14-11: a CONTRACT-timing lease puts its Output VAT on the books with the TCO,
     * so the TCO is the tax point and needs its tax invoice (TI series), issued in
     * the posting transaction. The point records the VAT not yet documented: the
     * contract's VAT from its lines less what this lease's CONTRACT points already
     * declared — the whole of it at the first post, the delta (a TI, or a TCN when
     * it went down) at an amendment.
     *
     * <p>{@code firstPost} false (an amendment) acts only on a lease that already has
     * a CONTRACT point: a cut-over contract (PACT invoiced it) or one posted before
     * this rule has no documents of ours, and an amendment must not invent them.
     * The caller skips cut-over posts altogether.</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordContractVat(Lease lease, LocalDate taxPointDate, UUID tcoJournalId, boolean firstPost) {
        if (lease.getVatTiming() != com.datagami.rentaxis.domain.entity.enums.VatTiming.CONTRACT) return;
        List<VatTaxPoint> declared = points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(lease.getId(),
                VatTaxPointStatus.POSTED).stream().filter(p -> p.getKind() == VatTaxPointKind.CONTRACT).toList();
        if (!firstPost && declared.isEmpty()) return;
        // PR #369 R1 P3-2: an addendum whose VAT its own CHARGE tax invoice documents is not
        // the contract's to document again (the backfill would otherwise invoice it twice).
        java.util.Set<UUID> chargeJournals = points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(lease.getId(),
                        VatTaxPointStatus.POSTED).stream().filter(p -> p.getKind() == VatTaxPointKind.CHARGE)
                .map(VatTaxPoint::getJournalId).filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        java.util.Set<UUID> documentedAddenda = chargeJournals.isEmpty() ? java.util.Set.of()
                : addenda.findByLease_IdOrderByCreatedAtAsc(lease.getId()).stream()
                        .filter(a -> a.getTcoJournalId() != null && chargeJournals.contains(a.getTcoJournalId()))
                        .map(com.datagami.rentaxis.domain.entity.LeaseAddendum::getId)
                        .collect(java.util.stream.Collectors.toSet());
        List<com.datagami.rentaxis.domain.entity.LeaseLine> lines = leaseLines.findByLease_IdOrderBySeqNoAsc(lease.getId())
                .stream().filter(l -> l.getAddendumId() == null || !documentedAddenda.contains(l.getAddendumId())).toList();
        // Review P2-R4-1 (#425): any other contract TCO whose VAT a CHARGE point already
        // documents (an extension's, S23-02: its lines carry no addendum id) is subtracted, so
        // the backfill never invoices it a second time. Charges raised outside a TCO (a PEN:
        // penalties, booking fees) are not contract lines and are not touched.
        java.util.Set<UUID> addendumTcos = addenda.findByLease_IdOrderByCreatedAtAsc(lease.getId()).stream()
                .map(com.datagami.rentaxis.domain.entity.LeaseAddendum::getTcoJournalId)
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        java.util.Set<UUID> otherTcos = journals.findBySourceTypeAndSourceIdOrderByEntryDateAscCreatedAtAsc(
                        com.datagami.rentaxis.domain.entity.enums.JournalSourceType.LEASE, lease.getId()).stream()
                .filter(e -> e.getDocType() == com.datagami.rentaxis.domain.entity.enums.JournalDocType.TCO)
                .map(JournalEntry::getId).filter(id -> !addendumTcos.contains(id))
                .collect(java.util.stream.Collectors.toSet());
        List<VatTaxPoint> chargedOnTco = points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(lease.getId(),
                        VatTaxPointStatus.POSTED).stream()
                .filter(p -> p.getKind() == VatTaxPointKind.CHARGE && p.getJournalId() != null
                        && otherTcos.contains(p.getJournalId()))
                .toList();
        BigDecimal vat = com.datagami.rentaxis.core.service.lease.InstalmentVat.contractVat(lines)
                .subtract(declared.stream().map(VatTaxPoint::getVatAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                .subtract(chargedOnTco.stream().map(VatTaxPoint::getVatAmount).reduce(BigDecimal.ZERO, BigDecimal::add));
        BigDecimal taxable = com.datagami.rentaxis.core.service.lease.InstalmentVat.contractTaxable(lines)
                .subtract(declared.stream().map(VatTaxPoint::getTaxableAmount).reduce(BigDecimal.ZERO, BigDecimal::add))
                .subtract(chargedOnTco.stream().map(VatTaxPoint::getTaxableAmount).reduce(BigDecimal.ZERO, BigDecimal::add));
        if (vat.signum() == 0) return;
        // Follow-up ruling R11 (101-a): the contract's tax invoice (or the TI/TCN an
        // amendment issues) is refused when its date falls in a filed VAT period, with
        // the journal's own message. The TCO's journal is checked by PostingService, but
        // the backfill has none and a first post can date its TCO later than the
        // contract date this invoice carries.
        if (documentLock != null) documentLock.assertDocumentDateOpen(lease.getTenantId(), taxPointDate);
        VatTaxPoint p = new VatTaxPoint();
        p.setTenantId(lease.getTenantId());
        p.setLeaseId(lease.getId());
        stampWhere(p, lease);
        p.setKind(VatTaxPointKind.CONTRACT);
        p.setTaxPointDate(taxPointDate);
        p.setVatAmount(vat);
        p.setTaxableAmount(taxable);
        p.setStatus(VatTaxPointStatus.POSTED);
        p.setJournalId(tcoJournalId);
        p.setPostedAt(Instant.now());
        p = points.saveAndFlush(p);
        taxInvoices.issueFor(p, lease, null);
    }

    /**
     * F14-37: the VAT on a settlement's taxable recharges, declared by the STL itself
     * (Cr OUTPUT_VAT on {@code date}), as a POSTED tax point of kind SETTLEMENT that
     * issues its tax invoice in the same transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordSettlementVat(Lease lease, LocalDate date, UUID stlJournalId, BigDecimal taxable, BigDecimal vat) {
        if (vat == null || vat.signum() == 0) return;
        VatTaxPoint p = new VatTaxPoint();
        p.setTenantId(lease.getTenantId());
        p.setLeaseId(lease.getId());
        stampWhere(p, lease);
        p.setKind(VatTaxPointKind.SETTLEMENT);
        p.setTaxPointDate(date);
        p.setVatAmount(vat);
        p.setTaxableAmount(taxable);
        p.setStatus(VatTaxPointStatus.POSTED);
        p.setJournalId(stlJournalId);
        p.setPostedAt(Instant.now());
        p = points.saveAndFlush(p);
        taxInvoices.issueFor(p, lease, null);
    }

    /**
     * F14-30: the VAT on a charge raised on the lease, declared by its PEN (or, with
     * negative amounts, credited back by the PEN's reversal): a POSTED CHARGE point
     * that issues its tax invoice / credit note in the same transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordChargeVat(Lease lease, LocalDate date, UUID journalId, BigDecimal taxable, BigDecimal vat) {
        if (vat == null || vat.signum() == 0) return;
        VatTaxPoint p = new VatTaxPoint();
        p.setTenantId(lease.getTenantId());
        p.setLeaseId(lease.getId());
        stampWhere(p, lease);
        p.setKind(VatTaxPointKind.CHARGE);
        p.setTaxPointDate(date);
        p.setVatAmount(vat);
        p.setTaxableAmount(taxable);
        p.setStatus(VatTaxPointStatus.POSTED);
        p.setJournalId(journalId);
        p.setPostedAt(Instant.now());
        p = points.saveAndFlush(p);
        taxInvoices.issueFor(p, lease, null);
    }

    /**
     * #369 R1-P3-3: an amendment of a cut-over CONTRACT-VAT lease reverses its contract
     * entries and re-posts them, moving Output VAT by the difference between the lines'
     * VAT before and after. The contract's own invoice was the previous system's, so there
     * is no CONTRACT point of ours to adjust ({@link #recordContractVat} does nothing): the
     * difference is its own POSTED AMENDMENT point, documented by a tax invoice (VAT up) or
     * a credit note (VAT down), dated on the amendment. A lease of ours with its contract
     * invoice is {@code recordContractVat}'s; nothing here.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordAmendmentVat(Lease lease, LocalDate date, UUID tcoJournalId,
                                   BigDecimal vatBefore, BigDecimal taxableBefore) {
        // #371 review part 3: generalised from cut-over leases to every CONTRACT lease
        // without a contract invoice of ours (a lease posted before the rule too).
        if (lease.getVatTiming() != VatTiming.CONTRACT || contractDocumented(lease.getId())) return;
        List<com.datagami.rentaxis.domain.entity.LeaseLine> lines = leaseLines.findByLease_IdOrderBySeqNoAsc(lease.getId());
        BigDecimal vat = com.datagami.rentaxis.core.service.lease.InstalmentVat.contractVat(lines).subtract(nz(vatBefore));
        BigDecimal taxable = com.datagami.rentaxis.core.service.lease.InstalmentVat.contractTaxable(lines).subtract(nz(taxableBefore));
        if (vat.signum() == 0) return;
        VatTaxPoint p = new VatTaxPoint();
        p.setTenantId(lease.getTenantId());
        p.setLeaseId(lease.getId());
        stampWhere(p, lease);
        p.setKind(VatTaxPointKind.AMENDMENT);
        p.setTaxPointDate(date);
        p.setVatAmount(vat);
        p.setTaxableAmount(taxable);
        p.setStatus(VatTaxPointStatus.POSTED);
        p.setJournalId(tcoJournalId);
        p.setPostedAt(Instant.now());
        p = points.saveAndFlush(p);
        taxInvoices.issueFor(p, lease, null);
    }

    /** Whether the lease's contract came from a cut-over import (any of its TCOs carries an import batch). */
    @Transactional(readOnly = true)
    public boolean cutOverContract(Lease lease) {
        return taxInvoices.cutOverContract(lease);
    }

    /** Whether this lease's contract VAT carries a tax invoice of ours (a POSTED CONTRACT point). */
    @Transactional(readOnly = true)
    public boolean contractDocumented(UUID leaseId) {
        return points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(leaseId, VatTaxPointStatus.POSTED).stream()
                .anyMatch(p -> p.getKind() == VatTaxPointKind.CONTRACT);
    }

    /**
     * F14-11 backfill, one lease at a time and idempotent: the contract tax invoice
     * of a CONTRACT-timing lease posted before posting issued one. Refused for a
     * lease not yet posted, not on CONTRACT timing, or brought over by a cut-over
     * import (its TCO carries an import batch: PACT invoiced it). A second call
     * issues nothing — the VAT already documented is subtracted.
     *
     * @return the lease's tax invoices after the call
     */
    @Transactional
    public List<com.datagami.rentaxis.api.dto.vat.TaxInvoiceDTO> issueContractInvoice(UUID leaseId) {
        Lease lease = lease(leaseId);
        leaseAccessPolicy.requireManageable(lease);
        // R1 P3-4b: a terminated contract handed part of its VAT back on the TCR. The
        // backfill would have to issue the invoice and a credit note rebuilt from
        // that entry, whose taxable split it cannot know for certain — so it refuses.
        // PR #369 R1 P3-1: the termination issues its own credit note now; nothing is
        // to be issued by hand.
        if (lease.getTerminationJournalId() != null) {
            throw new BusinessRuleViolationException("This lease was terminated, and the VAT its termination handed"
                    + " back already carries its credit note, and a contract invoice issued now could not be"
                    + " matched to it; the contract's VAT stays documented as it was.");
        }
        if (lease.getVatTiming() != com.datagami.rentaxis.domain.entity.enums.VatTiming.CONTRACT) {
            throw new BusinessRuleViolationException("Only a lease that declares its VAT on the contract date has a"
                    + " contract tax invoice; this one issues one per instalment.");
        }
        if (lease.getPostingJournalId() == null) {
            throw new BusinessRuleViolationException("This lease is not posted yet; posting it issues the tax invoice.");
        }
        List<JournalEntry> tcos = journals.findBySourceTypeAndSourceIdOrderByEntryDateAscCreatedAtAsc(
                com.datagami.rentaxis.domain.entity.enums.JournalSourceType.LEASE, leaseId).stream()
                .filter(e -> e.getDocType() == com.datagami.rentaxis.domain.entity.enums.JournalDocType.TCO)
                .toList();
        if (tcos.stream().anyMatch(e -> e.getImportBatchId() != null)) {
            throw new BusinessRuleViolationException("This contract was brought over from the previous system,"
                    + " which issued its tax invoice; no new one is issued.");
        }
        recordContractVat(lease, lease.getContractDate(), lease.getPostingJournalId(), true);
        return taxInvoices.forLease(leaseId);
    }

    /**
     * The POSTED {@code TERMINATION_ADJUSTMENT} point for the pair the TCR carried,
     * and its document: a tax invoice for VAT declared at T (P > U), a tax credit
     * note for VAT handed back (U > P). Nothing when P = U.
     *
     * @param vat     signed: + declared at T, − credited back
     * @param taxable signed like {@code vat}
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordTerminationAdjustment(Lease lease, LocalDate t, BigDecimal vat, BigDecimal taxable,
                                            UUID tcrJournalId) {
        if (vat == null || vat.signum() == 0) return;
        VatTaxPoint p = new VatTaxPoint();
        p.setTenantId(lease.getTenantId());
        p.setLeaseId(lease.getId());
        stampWhere(p, lease);
        p.setKind(VatTaxPointKind.TERMINATION_ADJUSTMENT);
        p.setTaxPointDate(t);
        p.setVatAmount(vat);
        p.setTaxableAmount(taxable);
        p.setStatus(VatTaxPointStatus.POSTED);
        p.setJournalId(tcrJournalId);
        p.setPostedAt(Instant.now());
        p = points.saveAndFlush(p);
        taxInvoices.issueFor(p, lease, null);
    }

    // ------------------------------------------------------------------
    // mid-term reduction (F14-32)
    // ------------------------------------------------------------------

    /**
     * What a credit addendum does to the lease's VAT.
     *
     * @param fromDeferred the part of the credit's VAT not yet declared, taken off the
     *                     planned tax points: {@code Dr OUTPUT_VAT_DEFERRED / Cr RENT_RECEIVABLE}
     * @param creditNote   the part already declared: {@code Dr OUTPUT_VAT / Cr RENT_RECEIVABLE},
     *                     documented by a tax credit note
     * @param creditNoteTaxable the net the credit note is on
     */
    public record ReductionVat(BigDecimal fromDeferred, BigDecimal creditNote, BigDecimal creditNoteTaxable) {
        public static ReductionVat none() {
            BigDecimal z = BigDecimal.ZERO.setScale(2);
            return new ReductionVat(z, z, z);
        }
    }

    /** The arithmetic {@link #applyReduction} performs, with nothing written. */
    @Transactional(readOnly = true)
    public ReductionVat previewReduction(UUID leaseId, BigDecimal vat, BigDecimal taxable) {
        Lease lease = lease(leaseId);
        if (vat == null || vat.signum() <= 0) return ReductionVat.none();
        if (lease.getVatTiming() != VatTiming.INSTALMENT) return new ReductionVat(s2(BigDecimal.ZERO), s2(vat), s2(taxable));
        BigDecimal planned = BigDecimal.ZERO;
        for (VatTaxPoint p : points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(leaseId, VatTaxPointStatus.PLANNED)) {
            planned = planned.add(p.getVatAmount());
        }
        return split(vat, taxable, planned);
    }

    private static ReductionVat split(BigDecimal vat, BigDecimal taxable, BigDecimal planned) {
        BigDecimal fromDeferred = planned.min(vat);
        BigDecimal credit = vat.subtract(fromDeferred);
        BigDecimal creditTaxable = credit.signum() == 0 ? BigDecimal.ZERO
                : nz(taxable).multiply(credit).divide(vat, 2, RoundingMode.HALF_UP);
        return new ReductionVat(s2(fromDeferred), s2(credit), s2(creditTaxable));
    }

    /**
     * Takes a credit addendum's VAT off the lease's schedule (F14-32). On a
     * CONTRACT lease every fils of it was declared at the TCO, so all of it is a
     * credit note. On an INSTALMENT lease it comes off what is still to be declared:
     * <ol>
     *   <li>instalments handed back with the addendum lose their planned points;</li>
     *   <li>if they carried more VAT than the credit removes, the rest moves onto the
     *       replacement rows (by amount), or onto the latest instalment still to be
     *       declared when there are none;</li>
     *   <li>if they carried less, the latest planned points are cut, latest first;</li>
     *   <li>whatever the planned points cannot absorb was declared already and is
     *       credited back with a tax credit note.</li>
     * </ol>
     * The rows' own VAT columns move with their points. New rows get their points
     * from {@link #buildForLease} once they are registered.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ReductionVat applyReduction(Lease lease, BigDecimal vat, BigDecimal taxable,
                                       List<Cheque> returned, List<Cheque> newRows) {
        if (vat == null || vat.signum() <= 0) {
            for (Cheque c : newRows) { c.setVatAmount(BigDecimal.ZERO); c.setVatTaxableAmount(BigDecimal.ZERO); }
            return ReductionVat.none();
        }
        if (lease.getVatTiming() != VatTiming.INSTALMENT) {
            for (Cheque c : newRows) { c.setVatAmount(BigDecimal.ZERO); c.setVatTaxableAmount(BigDecimal.ZERO); }
            return new ReductionVat(s2(BigDecimal.ZERO), s2(vat), s2(taxable));
        }
        List<VatTaxPoint> planned = lockAllInIdOrder(
                points.findByLeaseIdAndStatusOrderByTaxPointDateAsc(lease.getId(), VatTaxPointStatus.PLANNED))
                .stream().filter(p -> p.getStatus() == VatTaxPointStatus.PLANNED).toList();
        BigDecimal plannedTotal = planned.stream().map(VatTaxPoint::getVatAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        ReductionVat result = split(vat, taxable, plannedTotal);

        java.util.Set<UUID> returnedIds = returned.stream().map(Cheque::getId).collect(java.util.stream.Collectors.toSet());
        BigDecimal freed = BigDecimal.ZERO;
        List<VatTaxPoint> kept = new ArrayList<>();
        for (VatTaxPoint p : planned) {
            if (p.getChequeId() != null && returnedIds.contains(p.getChequeId())) {
                freed = freed.add(p.getVatAmount());
                p.setStatus(VatTaxPointStatus.CANCELLED);
                points.save(p);
                cheques.findById(p.getChequeId()).ifPresent(c -> {
                    c.setVatAmount(BigDecimal.ZERO);
                    c.setVatTaxableAmount(BigDecimal.ZERO);
                    cheques.save(c);
                });
            } else {
                kept.add(p);
            }
        }
        points.flush();
        BigDecimal toCut = result.fromDeferred().subtract(freed);
        for (Cheque c : newRows) { c.setVatAmount(BigDecimal.ZERO); c.setVatTaxableAmount(BigDecimal.ZERO); }
        if (toCut.signum() < 0) {
            BigDecimal surplus = toCut.negate();
            List<Cheque> vatRows = newRows.stream()
                    .filter(c -> c.getRowKind() != com.datagami.rentaxis.domain.entity.enums.ChequeRowKind.DEPOSIT).toList();
            if (!vatRows.isEmpty()) {
                List<BigDecimal> shares = com.datagami.rentaxis.core.service.lease.LeaseVat.allocate(surplus,
                        vatRows.stream().map(c -> nz(c.getAmount())).toList());
                for (int i = 0; i < vatRows.size(); i++) {
                    vatRows.get(i).setVatAmount(shares.get(i));
                    vatRows.get(i).setVatTaxableAmount(taxableOfVat(shares.get(i)));
                }
            } else if (!kept.isEmpty()) {
                VatTaxPoint last = kept.get(kept.size() - 1);
                adjust(last, surplus);
            } else {
                throw new BusinessRuleViolationException("The instalments handed back carry VAT of " + s2(freed)
                        + " but the credit removes only " + s2(result.fromDeferred()) + ", and no instalment is left"
                        + " to carry the rest. Add a replacement row.");
            }
        } else if (toCut.signum() > 0) {
            for (int i = kept.size() - 1; i >= 0 && toCut.signum() > 0; i--) {
                VatTaxPoint p = kept.get(i);
                BigDecimal cut = p.getVatAmount().min(toCut);
                adjust(p, cut.negate());
                toCut = toCut.subtract(cut);
            }
        }
        points.flush();
        return result;
    }

    /** Moves a planned point's VAT (and its row's) by {@code delta}; a point left at zero is cancelled. */
    private void adjust(VatTaxPoint p, BigDecimal delta) {
        BigDecimal vat = p.getVatAmount().add(delta);
        p.setVatAmount(vat);
        p.setTaxableAmount(taxableOfVat(vat));
        if (vat.signum() == 0) p.setStatus(VatTaxPointStatus.CANCELLED);
        points.save(p);
        if (p.getChequeId() != null) {
            cheques.findById(p.getChequeId()).ifPresent(c -> {
                c.setVatAmount(vat);
                c.setVatTaxableAmount(taxableOfVat(vat));
                cheques.save(c);
            });
        }
    }

    private static BigDecimal taxableOfVat(BigDecimal vat) {
        return nz(vat).divide(com.datagami.rentaxis.core.service.lease.LeaseVat.RATE, 2, RoundingMode.HALF_UP);
    }

    /**
     * The POSTED {@code REDUCTION} point for the VAT a credit addendum credited back,
     * with its tax credit note. S16-04: on every lease, a cut-over CONTRACT lease
     * included — the Output VAT it moves needs its document; the credit note names
     * the previous system's contract invoice when there is none of ours.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordReductionCreditNote(Lease lease, LocalDate date, ReductionVat vat, UUID journalId) {
        if (vat == null || vat.creditNote().signum() <= 0) return;
        VatTaxPoint p = new VatTaxPoint();
        p.setTenantId(lease.getTenantId());
        p.setLeaseId(lease.getId());
        stampWhere(p, lease);
        p.setKind(VatTaxPointKind.REDUCTION);
        p.setTaxPointDate(date);
        p.setVatAmount(vat.creditNote().negate());
        p.setTaxableAmount(vat.creditNoteTaxable().negate());
        p.setStatus(VatTaxPointStatus.POSTED);
        p.setJournalId(journalId);
        p.setPostedAt(Instant.now());
        p = points.saveAndFlush(p);
        taxInvoices.issueFor(p, lease, null);
    }

    // ------------------------------------------------------------------
    // running
    // ------------------------------------------------------------------

    /**
     * Post every PLANNED point dated ≤ {@code to} (spec 2026-09-24 §1). Points on a
     * locked date are skipped, not failed; each post has its own transaction; no
     * transaction is held across the loop — {@code RecognitionService.runTo}'s shape
     * and reasons exactly.
     */
    public VatTaxPointRunResult runTo(LocalDate to, boolean preview) {
        UUID tenantId = requireTenant();
        record Candidates(List<VatTaxPointDTO> rows, LocalDate locked) {
        }
        Candidates plan = readTx.execute(status -> new Candidates(
                toDtos(points.findByTenantIdAndStatusAndTaxPointDateLessThanEqualOrderByTaxPointDateAscCreatedAtAsc(
                        tenantId, VatTaxPointStatus.PLANNED, to)),
                booksLockedThrough(tenantId)));
        List<VatTaxPointDTO> done = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int skipped = 0;
        BigDecimal total = BigDecimal.ZERO;
        for (VatTaxPointDTO row : plan.rows()) {
            if (plan.locked() != null && !row.taxPointDate().isAfter(plan.locked())) {
                skipped++;
                continue;
            }
            if (preview) {
                done.add(row);
                total = total.add(row.vatAmount());
                continue;
            }
            try {
                // Re-checked under the point's lock: a clerk may have moved its date
                // or cancelled it since the list was read, or a receipt posted it.
                if (poster.post(row.id(), to) == null) continue;
                done.add(row);
                total = total.add(row.vatAmount());
            } catch (RuntimeException e) {
                log.warn("VAT tax point {} ({}) could not be posted: {}", row.id(), row.taxPointDate(), e.getMessage());
                // Break-it R3 data3 F4 (review r3-E): never raw exception text in a run result.
                errors.add("Tax point " + row.taxPointDate() + (row.chequeNumber() == null ? "" : " (" + row.chequeNumber() + ")")
                        + ": " + com.datagami.rentaxis.core.service.ImportFailures.safe(e,
                                com.datagami.rentaxis.core.service.ImportFailures.Kind.POST, log,
                                "VAT tax point " + row.id()).message());
            }
        }
        return new VatTaxPointRunResult(preview, preview ? 0 : done.size(), done.size(), s2(total), done, skipped,
                plan.locked(), errors);
    }

    // ------------------------------------------------------------------
    // reading
    // ------------------------------------------------------------------

    /** The lease's whole VAT schedule, every status, with journal and invoice numbers. */
    @Transactional(readOnly = true)
    public List<VatTaxPointDTO> scheduleFor(UUID leaseId) {
        Lease lease = lease(leaseId);
        leaseAccessPolicy.requireReadable(lease);
        return toDtos(points.findByLeaseIdOrderByTaxPointDateAscCreatedAtAsc(leaseId));
    }

    private List<VatTaxPointDTO> toDtos(List<VatTaxPoint> rows) {
        if (rows.isEmpty()) return List.of();
        List<UUID> journalIds = rows.stream().map(VatTaxPoint::getJournalId).filter(Objects::nonNull).distinct().toList();
        Map<UUID, String> numbers = new HashMap<>();
        journals.findAllById(journalIds).forEach(j -> numbers.put(j.getId(), j.getEntryNumber()));
        Map<UUID, TaxInvoice> invoiceByPoint = new HashMap<>();
        taxInvoices.forPoints(rows.stream().map(VatTaxPoint::getId).toList())
                .forEach(i -> invoiceByPoint.put(i.getTaxPointId(), i));
        List<UUID> chequeIds = rows.stream().map(VatTaxPoint::getChequeId).filter(Objects::nonNull).distinct().toList();
        Map<UUID, Cheque> byCheque = new HashMap<>();
        cheques.findAllById(chequeIds).forEach(c -> byCheque.put(c.getId(), c));
        List<UUID> leaseIds = rows.stream().map(VatTaxPoint::getLeaseId).distinct().toList();
        Map<UUID, Lease> byLease = new HashMap<>();
        leases.findAllWithUnitAndPropertyByIdIn(leaseIds).forEach(l -> byLease.put(l.getId(), l));
        return rows.stream().map(p -> {
            Cheque c = p.getChequeId() == null ? null : byCheque.get(p.getChequeId());
            Lease l = byLease.get(p.getLeaseId());
            Unit unit = l == null ? null : l.getUnit();
            Property property = unit == null ? null : unit.getProperty();
            TaxInvoice inv = invoiceByPoint.get(p.getId());
            return new VatTaxPointDTO(p.getId(), p.getLeaseId(), p.getChequeId(),
                    c == null ? null : c.getSeqNo(), c == null ? null : c.getChequeNumber(),
                    p.getPropertyId(), property == null ? null : property.getNameEn(),
                    unit == null ? null : unit.getUnitNumber(),
                    p.getKind(), p.getTaxPointDate(), p.getTaxableAmount(), p.getVatAmount(), p.getStatus(),
                    p.getJournalId(), p.getJournalId() == null ? null : numbers.get(p.getJournalId()),
                    inv == null ? null : inv.getId(), inv == null ? null : inv.getInvoiceNumber());
        }).toList();
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private Lease lease(UUID leaseId) {
        return leases.findByIdScopedToTenant(leaseId).orElseThrow(() -> new NotFoundException("Lease not found"));
    }

    private LocalDate booksLockedThrough(UUID tenantId) {
        return tenantId == null ? null
                : fiscalSettings.findById(tenantId).map(TenantFiscalSettings::getBooksLockedThrough).orElse(null);
    }

    private static UUID requireTenant() {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) throw new IllegalStateException("No tenant in context");
        return tenantId;
    }

    static String label(Cheque c) {
        return c.getChequeNumber() != null && !c.getChequeNumber().isBlank()
                ? c.getChequeNumber() : "row " + c.getSeqNo();
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal s2(BigDecimal v) {
        return nz(v).setScale(2, RoundingMode.HALF_UP);
    }
}
