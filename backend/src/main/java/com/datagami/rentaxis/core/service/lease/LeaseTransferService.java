package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.dto.CreateLeaseDTO;
import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.api.dto.lease.TransferLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TransferPreviewDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.recognition.ProrationEngine;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ChargeType;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.LeaseTransferCheque;
import com.datagami.rentaxis.domain.entity.TenantFiscalSettings;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.LeaseTransferChequeRepository;
import com.datagami.rentaxis.domain.repository.TenantFiscalSettingsRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Unit transfer (spec 2026-09-24 §2, #52): the renter moves from A's unit to another
 * mid-lease. A ends pro-rata on the move date T with no exit fee; B starts on T + 1;
 * the deposit, the balance (prepaid or owed) and the unused PDCs are carried; one
 * chain, one history.
 *
 * <p><b>Draft, then post, like a renewal.</b> {@link #draft} creates B as a DRAFT
 * with {@code transferred_from_lease_id = A}, the move date and the cheque plan (every
 * uncleared row of A in exactly one of CARRY | KEEP | RETURN); nothing is written to
 * the ledger, and the operator can edit B's lines and grid. Posting B
 * ({@code LeasePostingService.post}) calls {@link #completeForPosting} first, in the
 * same transaction:</p>
 * <ol>
 *   <li>A's CARRY rows: PDR reversed on T, row TRANSFERRED; RETURN rows handed back;</li>
 *   <li>A's recognition cut at T and the TCR for the unearned rent with its VAT
 *       pairs — the termination core, with no exit fee and no settlement deduction;</li>
 *   <li>C = A's receivable after that, bounced rows excluded, carried to B's
 *       receivable by a JV on T + 1 ("Balance carried to …");</li>
 *   <li>each CARRY row copied onto B (same number, date, bank, amount, image) with
 *       {@code transferred_from_id}, to register with B's grid;</li>
 *   <li>A → TERMINATED through T ("Transferred to …"), its unit released; and when
 *       nothing is left on it, CLOSED as settled by transfer.</li>
 * </ol>
 * <p>B's own post then checks Σ B rows = B's contract value incl. VAT + C, posts its
 * TCO and every row's PDR, and the deposit JV moves A's deposit to B's leaf (resolved
 * for B's property when it differs).</p>
 */
@Service
public class LeaseTransferService {

    private static final Set<LeaseStatus> TRANSFERABLE = EnumSet.of(LeaseStatus.ACTIVE, LeaseStatus.NOTICE_GIVEN);
    private static final Set<ChequeStatus> UNCLEARED = EnumSet.of(ChequeStatus.REGISTERED, ChequeStatus.DEPOSITED,
            ChequeStatus.ONLINE_PENDING);

    private final LeaseRepository leaseRepository;
    private final LeaseLineRepository leaseLineRepository;
    private final ChequeRepository chequeRepository;
    private final UnitRepository unitRepository;
    private final LeaseTransferChequeRepository plans;
    private final TenantFiscalSettingsRepository fiscalSettings;
    private final LeaseService leaseService;
    private final LeaseTerminationService termination;
    private final ChequeGenerationService chequeGeneration;
    private final DepositCarryForward depositCarryForward;
    private final LeaseDepositLedger depositLedger;
    private final LeaseClosureService closure;
    private final PostingService postingService;
    private final LeaseAccessPolicy leaseAccessPolicy;

    /** Break-it R3 money3: the shared posting-date policy ({@link com.datagami.rentaxis.core.service.ledger.PostingDatePath}), on the app clock. */
    private com.datagami.rentaxis.core.service.ledger.ManualPostingDates manualDates =
            com.datagami.rentaxis.core.service.ledger.ManualPostingDates.system();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setManualPostingDates(com.datagami.rentaxis.core.service.ledger.ManualPostingDates manualDates) {
        this.manualDates = manualDates;
    }

    public LeaseTransferService(LeaseRepository leaseRepository, LeaseLineRepository leaseLineRepository,
                                ChequeRepository chequeRepository, UnitRepository unitRepository,
                                LeaseTransferChequeRepository plans, TenantFiscalSettingsRepository fiscalSettings,
                                LeaseService leaseService, LeaseTerminationService termination,
                                ChequeGenerationService chequeGeneration, DepositCarryForward depositCarryForward,
                                LeaseDepositLedger depositLedger, LeaseClosureService closure,
                                PostingService postingService, LeaseAccessPolicy leaseAccessPolicy) {
        this.leaseRepository = leaseRepository;
        this.leaseLineRepository = leaseLineRepository;
        this.chequeRepository = chequeRepository;
        this.unitRepository = unitRepository;
        this.plans = plans;
        this.fiscalSettings = fiscalSettings;
        this.leaseService = leaseService;
        this.termination = termination;
        this.chequeGeneration = chequeGeneration;
        this.depositCarryForward = depositCarryForward;
        this.depositLedger = depositLedger;
        this.closure = closure;
        this.postingService = postingService;
        this.leaseAccessPolicy = leaseAccessPolicy;
    }

    // ------------------------------------------------------------------
    // draft
    // ------------------------------------------------------------------

    @Transactional
    public LeaseDTO draft(UUID leaseId, TransferLeaseRequest r, LeasePostingService posting) {
        Lease a = posting.lockLease(leaseId);
        leaseAccessPolicy.requireManageable(a);
        requireTransferable(a, r == null ? null : r.moveDate());
        renewalService.requireNoAssignmentPending(leaseId);
        Unit target = targetUnit(a, r.targetUnitId());
        LocalDate t = r.moveDate();
        LocalDate start = t.plusDays(1);
        LocalDate end = r.endDate() != null ? r.endDate() : a.getEndDate();
        if (!end.isAfter(start)) {
            throw new BusinessRuleViolationException("The new term must end after it starts (" + start + ").");
        }

        CreateLeaseDTO dto = new CreateLeaseDTO();
        dto.setUnitId(target.getId());
        dto.setRenterId(a.getRenter().getId());
        dto.setStartDate(start);
        dto.setEndDate(end);
        dto.setContractDate(r.contractDate() != null ? r.contractDate() : start);
        dto.setFirstDueDate(start);
        dto.setPaymentTerms(a.getPaymentTerms());
        dto.setInstallmentDistribution(a.getInstallmentDistribution());
        dto.setPaymentMethod(a.getPaymentMethod() != null ? a.getPaymentMethod().name() : null);
        dto.setDepositPaymentMethod(a.getDepositPaymentMethod() != null ? a.getDepositPaymentMethod().name() : null);
        dto.setGracePeriodDays(a.isGracePeriodOverridden() ? a.getGracePeriodDays() : null);
        dto.setRentVatApplicable(a.isRentVatApplicable());
        List<LeaseLineInput> lines = r.lines() != null && !r.lines().isEmpty() ? r.lines() : defaultLines(a, start, end);
        if ((r.lines() == null || r.lines().isEmpty()) && r.rent() != null) {
            if (r.rent().signum() <= 0) throw new BusinessRuleViolationException("The new rent must be more than zero.");
            // Break-it round 1 (money) F2: checked after rounding — 0.001 passed "> 0"
            // and drafted a successor with RENT 0.
            BigDecimal newRent = com.datagami.rentaxis.api.validation.MoneyAmounts.requirePositive(
                    r.rent().setScale(2, RoundingMode.HALF_UP));
            // The rent the operator typed in place of the suggestion; the fees stay as carried.
            lines = withTypedRent(lines, newRent);
        }
        dto.setLines(lines);

        LeaseDTO b = leaseService.createTransferDraft(dto, a, t);
        // Scale PR C (re-review P3-4): the tenancy continues on another unit.
        a.clearNotRenewing();
        Lease successor = leaseRepository.findById(b.getId()).orElseThrow();
        leaseAccessPolicy.requireManageable(successor);
        savePlan(a, successor, t, r.chequeDispositions());

        leaseService.recordLeaseEvent(a, a.getStatus(), a.getStatus(), "Transfer to "
                + target.getUnitNumber() + " drafted (move date " + t + "); post the new lease to complete it");
        return leaseService.getLeaseById(successor.getId());
    }

    /**
     * The new term's lines when none are sent: what A charges for B's days, line by
     * line (product decision 2026-09-24: a transfer keeps the old rent unless edited).
     * Each recurring line of A — the contract's own lines, dated or not, and every
     * extension's lines; not an addendum's, not a one-off, not the deposit (that is
     * carried) — is carried for its overlap with B's term at its own day rate (net ÷
     * the days it was charged for). A rent step or a dated fee that starts later in
     * B's term is carried re-dated onto B; a line ended before B starts is not
     * carried. A line in force on A's last day runs on to B's end when B ends later.
     * Accounts resolve for the new property.
     *
     * <p>Sim r24 S24-01: the window of an undated line is the lease's own term, from
     * the start to {@code leases.original_end_date} (an extension never widens it);
     * nothing is inferred from line dates, so a stepped rent or "a 2nd bay from
     * March" is the contract's own line, priced at its own rate.</p>
     */
    List<LeaseLineInput> defaultLines(Lease a, LocalDate start, LocalDate end) {
        List<LeaseLineInput> out = new ArrayList<>();
        // PR #359 R1 P2-1: the terms after any credit addendum on the move date.
        List<LeaseEffectiveTerms.EffectiveLine> effective = effectiveTerms.effectiveLines(a, start);
        List<LeaseLine> aLines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(a.getId());
        LocalDate originalEnd = com.datagami.rentaxis.core.service.LeaseService.originalTermEnd(a);
        // Kept consistent with the post's refusal: never offer a fee the post refuses.
        List<ChargedWindow> chargedWholeTerm = feesChargedForWholeTermAfter(a, aLines, originalEnd, start.minusDays(1));
        for (LeaseLine l : aLines) {
            LeaseEffectiveTerms.EffectiveLine eff = effectiveTerms.of(effective, l);
            if (eff != null && eff.removed()) continue;
            ChargeType type = l.getChargeType();
            if (type == null || l.getAddendumId() != null) continue;
            // PR #533 review I1: the bay is not carried (the move ends A's reservation), so
            // its fee is not carried either; the office adds a bay on B if one is wanted.
            if (ContractParkingService.isAdditionalParking(type)) continue;
            ChargeBehaviour b = type.getBehaviour();
            if (b == ChargeBehaviour.DEPOSIT) continue;
            if (b == ChargeBehaviour.FEE && (type.getRecognition() == null || !type.getRecognition().recurs())) continue;
            // PR #359 R2: a fee A took to income at posting (the old at-posting rule, a
            // cut-over) was charged for the whole term and is carried to B in C.
            if (b == ChargeBehaviour.FEE && l.getPostedRecognition() == com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.ONE_OFF) continue;
            LocalDate from = l.getPeriodStart() != null ? l.getPeriodStart() : a.getStartDate();
            // Sim r22 S22-02: an undated line ran over the term it was charged for, not an extended end date.
            LocalDate to = l.getPeriodEnd() != null ? l.getPeriodEnd() : originalEnd;
            if (to.isBefore(from)) continue;
            LocalDate onB = from.isAfter(start) ? from : start;
            // A line in force on A's last day runs on to B's end when B runs longer.
            LocalDate lineEnd = !to.isBefore(a.getEndDate()) && end.isAfter(to) ? end : to;
            LocalDate offB = lineEnd.isBefore(end) ? lineEnd : end;
            if (offB.isBefore(onB)) continue;   // ended before B starts, or starts after B ends
            // Review P3-1 of #435: by window, not by type — a fee A charged at posting for its own
            // term does not block the same fee for an extension's window after it.
            if (b == ChargeBehaviour.FEE && overlapsCharged(chargedWholeTerm, type.getId(), onB, offB)) continue;
            // Follow-up ruling R7: a credited line carries its new headline less the
            // discount, like any other line; the rent-free concession is not carried (§4a).
            BigDecimal net = eff != null && eff.credited() ? eff.headlineLessDiscount()
                    : l.getGrossAmount().subtract(l.getDiscountAmount() == null ? BigDecimal.ZERO : l.getDiscountAmount());
            BigDecimal amount = net.multiply(BigDecimal.valueOf(ProrationEngine.daysInclusive(onB, offB)))
                    .divide(BigDecimal.valueOf(ProrationEngine.daysInclusive(from, to)), 2, RoundingMode.HALF_UP);
            boolean wholeTerm = onB.equals(start) && offB.equals(end);
            out.add(new LeaseLineInput(type.getId(), null, amount, BigDecimal.ZERO,
                    b == ChargeBehaviour.RENT ? null : l.getNarration(), l.isVatApplicable(), null,
                    wholeTerm ? null : onB, wholeTerm ? null : offB));
        }
        if (out.isEmpty()) {
            throw new BusinessRuleViolationException("Nothing recurring to carry into the new term; send its lines.");
        }
        return out;
    }

    /**
     * The rent the operator typed in place of the suggestion: it replaces the carried
     * rent for B's whole term — one RENT line, undated — and the fees stay as carried.
     * Typed equal to the suggestion, the carried steps are kept as they are.
     */
    List<LeaseLineInput> withTypedRent(List<LeaseLineInput> lines, BigDecimal newRent) {
        List<LeaseLineInput> rents = lines.stream().filter(l -> isRent(l.chargeTypeId())).toList();
        BigDecimal suggested = rents.stream().map(LeaseLineInput::grossAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (rents.isEmpty() || suggested.compareTo(newRent) == 0) return lines;
        LeaseLineInput first = rents.get(0);
        List<LeaseLineInput> out = new ArrayList<>();
        boolean placed = false;
        for (LeaseLineInput l : lines) {
            if (!isRent(l.chargeTypeId())) {
                out.add(l);
            } else if (!placed) {
                out.add(new LeaseLineInput(first.chargeTypeId(), first.chargeTypeCode(), newRent, BigDecimal.ZERO,
                        first.narration(), first.vatApplicable(), first.creditAccountId(), null, null));
                placed = true;
            }
        }
        return out;
    }

    private void savePlan(Lease a, Lease b, LocalDate t, List<TransferLeaseRequest.ChequeDisposition> asked) {
        Map<UUID, String> chosen = new HashMap<>();
        if (asked != null) {
            for (TransferLeaseRequest.ChequeDisposition d : asked) {
                if (d == null || d.chequeId() == null) continue;
                String disp = d.disposition() == null ? null : d.disposition().trim().toUpperCase();
                if (!LeaseTransferCheque.CARRY.equals(disp) && !LeaseTransferCheque.KEEP.equals(disp)
                        && !LeaseTransferCheque.RETURN.equals(disp)) {
                    throw new BusinessRuleViolationException("A cheque goes into CARRY, KEEP or RETURN; not " + d.disposition() + ".");
                }
                if (chosen.put(d.chequeId(), disp) != null) {
                    throw new BusinessRuleViolationException("A cheque is listed twice in the plan.");
                }
            }
        }
        List<Cheque> register = chequeRepository.findByLease_IdOrderBySeqNoAsc(a.getId());
        Set<UUID> uncleared = new java.util.HashSet<>();
        for (Cheque c : register) {
            if (!UNCLEARED.contains(c.getStatus())) continue;
            uncleared.add(c.getId());
            String disp = chosen.getOrDefault(c.getId(), defaultDisposition(c, t));
            if (LeaseTransferCheque.CARRY.equals(disp) && c.getStatus() != ChequeStatus.REGISTERED) {
                throw new BusinessRuleViolationException("Cheque " + label(c) + " is " + c.getStatus()
                        + "; only a cheque still in the drawer (REGISTERED) can be carried.",
                        "lease.transferCarryNotRegistered", Map.of("row", label(c), "status", c.getStatus().name()));
            }
            LeaseTransferCheque row = new LeaseTransferCheque();
            row.setSuccessorLeaseId(b.getId());
            row.setChequeId(c.getId());
            row.setDisposition(disp);
            plans.save(row);
        }
        for (UUID id : chosen.keySet()) {
            if (!uncleared.contains(id)) {
                throw new BusinessRuleViolationException("The plan names a cheque that is not an uncleared row of this lease.");
            }
        }
    }

    /**
     * PR #359 R2: refused (not warned) — a fee line on B whose charge type A took to
     * income at posting for A's whole term (window still running after T) would charge
     * the renter twice: A's full-term charge reaches B through C.
     */
    private void requireNoFeeChargedTwice(Lease a, Lease b, LocalDate t) {
        List<LeaseLine> aLines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(a.getId());
        List<ChargedWindow> chargedOnA = feesChargedForWholeTermAfter(a, aLines,
                com.datagami.rentaxis.core.service.LeaseService.originalTermEnd(a), t);
        for (LeaseLine l : leaseLineRepository.findByLease_IdOrderBySeqNoAsc(b.getId())) {
            if (l.getChargeType() == null) continue;
            LocalDate from = l.getPeriodStart() != null ? l.getPeriodStart() : b.getStartDate();
            LocalDate to = l.getPeriodEnd() != null ? l.getPeriodEnd() : b.getEndDate();
            if (overlapsCharged(chargedOnA, l.getChargeType().getId(), from, to)) {
                throw new BusinessRuleViolationException(l.getChargeType().getNameEn() + " was charged on the old lease"
                        + " for its whole term and is carried in the balance; remove it from the new lease.",
                        "lease.transferFeeChargedTwice", Map.of("charge", l.getChargeType().getNameEn()));
            }
        }
    }

    /** A fee A took to income at posting, and the part of its window after T. */
    record ChargedWindow(UUID chargeTypeId, LocalDate from, LocalDate to) {
    }

    /**
     * The fees A took to income at posting (ONE_OFF) whose window still runs after T, with
     * that part of the window. Shared by the post's refusal and {@link #defaultLines}, so the
     * defaults never offer a line the post refuses (sim r24 S24-01). Review P3-1 of #435:
     * compared by window — a B line of the same fee for days A did not charge (an
     * extension's window, after the original term) is not a second charge.
     */
    static List<ChargedWindow> feesChargedForWholeTermAfter(Lease a, List<LeaseLine> aLines, LocalDate originalEnd, LocalDate t) {
        List<ChargedWindow> charged = new ArrayList<>();
        for (LeaseLine l : aLines) {
            if (l.getChargeType() == null || l.getChargeType().getBehaviour() != ChargeBehaviour.FEE) continue;
            if (l.getPostedRecognition() != com.datagami.rentaxis.domain.entity.enums.ChargeRecognition.ONE_OFF) continue;
            if (l.getChargeType().getRecognition() == null || !l.getChargeType().getRecognition().recurs()) continue;
            // Sim r22 S22-02: an undated fee ran over the term it was charged for, not an extended end.
            LocalDate from = l.getPeriodStart() != null ? l.getPeriodStart() : a.getStartDate();
            LocalDate to = l.getPeriodEnd() != null ? l.getPeriodEnd() : originalEnd;
            LocalDate after = t.plusDays(1);
            if (to.isAfter(t)) charged.add(new ChargedWindow(l.getChargeType().getId(), from.isAfter(after) ? from : after, to));
        }
        return charged;
    }

    static boolean overlapsCharged(List<ChargedWindow> charged, UUID chargeTypeId, LocalDate from, LocalDate to) {
        return charged.stream().anyMatch(w -> w.chargeTypeId().equals(chargeTypeId)
                && !w.from().isAfter(to) && !from.isAfter(w.to()));
    }

    static String defaultDisposition(Cheque c, LocalDate t) {
        return c.getStatus() == ChequeStatus.REGISTERED && c.getChequeDate() != null && c.getChequeDate().isAfter(t)
                ? LeaseTransferCheque.CARRY : LeaseTransferCheque.KEEP;
    }

    // ------------------------------------------------------------------
    // preview
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public TransferPreviewDTO preview(UUID leaseId, LocalDate t, UUID targetUnitId, LocalDate endDate) {
        Lease a = leaseRepository.findByIdScopedToTenant(leaseId).orElseThrow(() -> new NotFoundException("Lease not found"));
        leaseAccessPolicy.requireReadable(a);
        List<String> problems = new ArrayList<>();
        try {
            requireTransferable(a, t);
            targetUnit(a, targetUnitId);
        } catch (BusinessRuleViolationException e) {
            problems.add(e.getMessage());
        }
        if (t == null) return new TransferPreviewDTO(null, targetUnitId, null, null, 0, null, null, null, null, null,
                null, List.of(), null, null, problems);
        LocalDate start = t.plusDays(1);
        LocalDate end = endDate != null ? endDate : a.getEndDate();
        int days = end.isAfter(start) ? ProrationEngine.daysInclusive(start, end) : 0;

        List<Cheque> register = chequeRepository.findByLease_IdOrderBySeqNoAsc(leaseId);
        List<TransferPreviewDTO.Row> rows = new ArrayList<>();
        List<Cheque> leaving = new ArrayList<>();
        BigDecimal carried = BigDecimal.ZERO;
        for (Cheque c : register) {
            if (!UNCLEARED.contains(c.getStatus())) continue;
            String d = defaultDisposition(c, t);
            if (!LeaseTransferCheque.KEEP.equals(d)) leaving.add(c);
            if (LeaseTransferCheque.CARRY.equals(d)) carried = carried.add(c.getAmount());
            rows.add(new TransferPreviewDTO.Row(c.getId(), c.getSeqNo(), c.getChequeNumber(), c.getChequeDate(),
                    c.getAmount(), c.getStatus().name(), d));
        }
        LeaseTerminationService.TransferEnd endA = null;
        BigDecimal suggested = null;
        BigDecimal c = null;
        BigDecimal gap = null;
        if (problems.isEmpty()) {
            endA = termination.previewForTransfer(a, t, leaving);
            c = endA.receivableAfter().subtract(bouncedTotal(register));
            List<LeaseLineInput> lines = days > 0 ? defaultLines(a, start, end) : List.of();
            suggested = lines.stream().filter(l -> isRent(l.chargeTypeId()))
                    .map(LeaseLineInput::grossAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal value = lines.stream().map(l -> l.grossAmount().add(Boolean.TRUE.equals(l.vatApplicable())
                            ? l.grossAmount().multiply(LeaseVat.RATE).setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            gap = value.add(c).subtract(carried).setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal deposit = depositLedger.depositHeld(a);
        return new TransferPreviewDTO(t, targetUnitId, start, end, days,
                endA == null ? null : endA.earnedThrough(), endA == null ? null : endA.unearned(),
                endA == null ? null : endA.unearnedVat(), c, deposit, suggested, rows, carried, gap, problems);
    }

    private boolean isRent(UUID chargeTypeId) {
        return chargeTypeId != null && chargeTypeRent(chargeTypeId);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.datagami.rentaxis.domain.repository.ChargeTypeRepository chargeTypes;
    @org.springframework.beans.factory.annotation.Autowired
    private LeaseRenewalService renewalService;
    @org.springframework.beans.factory.annotation.Autowired
    private LeaseEffectiveTerms effectiveTerms;
    @org.springframework.beans.factory.annotation.Autowired
    private com.datagami.rentaxis.core.service.penalty.PenaltyLapse penaltyLapse;

    private boolean chargeTypeRent(UUID id) {
        return chargeTypes.findById(id).map(ct -> ct.getBehaviour() == ChargeBehaviour.RENT).orElse(false);
    }

    // ------------------------------------------------------------------
    // post
    // ------------------------------------------------------------------

    /** What completing A left for B's post to check: C, and the carried rows now on B. */
    record Completed(BigDecimal carriedBalance, List<Cheque> carriedRows) {
    }

    /**
     * Spec §2, steps 1–4 and A's status. Called by {@code LeasePostingService.post}
     * with B locked, before B's own validation, inside B's posting transaction:
     * anything refused here or later rolls all of it back.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public Completed completeForPosting(Lease b, LeasePostingService posting) {
        Lease a = posting.lockLease(b.getTransferredFromLeaseId());
        leaseAccessPolicy.requireManageable(a);
        LocalDate t = b.getTransferMoveDate();
        requireTransferable(a, t, b.getId());
        if (!t.plusDays(1).equals(b.getStartDate())) {
            throw new BusinessRuleViolationException("The new lease must start the day after the move date ("
                    + t.plusDays(1) + "); it starts " + b.getStartDate() + ".");
        }
        if (b.getUnit().getId().equals(a.getUnit().getId())) {
            throw new BusinessRuleViolationException("The new lease is on the same unit; that is a renewal, not a transfer.");
        }
        List<String> locks = posting.periodLockErrors(t.plusDays(1), List.of());
        if (!locks.isEmpty()) throw new BusinessRuleViolationException(String.join(" ", locks));

        Map<UUID, String> plan = new LinkedHashMap<>();
        for (LeaseTransferCheque p : plans.findBySuccessorLeaseId(b.getId())) plan.put(p.getChequeId(), p.getDisposition());
        List<Cheque> register = chequeRepository.findByLease_IdOrderBySeqNoAsc(a.getId());
        List<Cheque> toCarry = new ArrayList<>();
        List<Cheque> toReturn = new ArrayList<>();
        for (Cheque c : register) {
            // Re-validated: a row that cleared since the draft drops out of CARRY and
            // its money is in C; a row added since stays on A (KEEP).
            if (!UNCLEARED.contains(c.getStatus())) continue;
            String d = plan.getOrDefault(c.getId(), LeaseTransferCheque.KEEP);
            if (LeaseTransferCheque.CARRY.equals(d) && c.getStatus() == ChequeStatus.REGISTERED) toCarry.add(c);
            else if (LeaseTransferCheque.RETURN.equals(d)) toReturn.add(c);
        }

        requireNoFeeChargedTwice(a, b, t);

        String note = "Transferred to " + unitNumber(b);
        UUID tcrId = termination.endForTransfer(a, t, toReturn, toCarry, note);

        // Step 4: what A's receivable holds now, bounced debt left behind on A.
        BigDecimal c = termination.receivableBalance(a).subtract(bouncedTotal(register)).setScale(2, RoundingMode.HALF_UP);
        if (c.signum() != 0) {
            String narration = "Balance carried to " + unitNumber(b) + " on transfer";
            PostingRequest.Dimensions dimsA = LeaseChequeRegistrar.dimensions(a, null);
            PostingRequest.Dimensions dimsB = LeaseChequeRegistrar.dimensions(b, null);
            BigDecimal amount = c.abs();
            PostingRequest.Pair pair = c.signum() < 0
                    ? PostingRequest.pair(LeaseChequeRegistrar.drReceivable(a, amount).withDims(dimsA).withNarration(narration),
                            LeaseChequeRegistrar.crReceivable(b, amount).withDims(dimsB).withNarration(narration))
                    : PostingRequest.pair(LeaseChequeRegistrar.drReceivable(b, amount).withDims(dimsB).withNarration(narration),
                            LeaseChequeRegistrar.crReceivable(a, amount).withDims(dimsA).withNarration(narration));
            // F15-11: across properties the pair spans two; a clearing leg in each keeps
            // both properties' trial balances at zero.
            postingService.post(PostingRequest.ofPairs(JournalDocType.JV, t.plusDays(1), narration, dimsB,
                    JournalSourceType.LEASE, b.getId(), null, List.of(pair)).withInterPropertyClearing());
        }

        // The carried instruments, re-registered with B's grid when B posts.
        List<Cheque> copies = new ArrayList<>();
        if (!toCarry.isEmpty()) {
            boolean sameProperty = java.util.Objects.equals(LeasePostingService.propertyIdOf(a),
                    LeasePostingService.propertyIdOf(b));
            List<ChequeRowInput> rows = toCarry.stream().map(o -> new ChequeRowInput(null, null, b.getContractDate(),
                    o.getChequeNumber(), o.getChequeDate(), o.getPayeeBank(), o.getPayerName(),
                    sameProperty && o.getDebitAccount() != null ? o.getDebitAccount().getId() : null,
                    o.getAmount(), o.getNarration(), o.getMode(), null, o.getRowKind())).toList();
            copies = chequeGeneration.appendRows(b, rows, b.getContractDate());
            for (int i = 0; i < copies.size(); i++) {
                Cheque copy = copies.get(i);
                Cheque old = toCarry.get(i);
                copy.setTransferredFromId(old.getId());
                copy.setImageUrl(old.getImageUrl());
                copy.setImageBlobPath(old.getImageBlobPath());
                copy.setImageUploadedAt(old.getImageUploadedAt());
                // Changeset 210: the same paper carries the same MICR line — copied as stored,
                // so a cheque captured before the routing number existed transfers unchanged.
                copy.setRoutingNumber(old.getRoutingNumber());
                copy.setDraweeAccountNo(old.getDraweeAccountNo());
                // The same paper: its payee and the payee check (and who confirmed a
                // mismatch) travel with it (PR #389 review m6).
                copy.setPayeeName(old.getPayeeName());
                copy.setPayeeCheck(old.getPayeeCheck());
                copy.setPayeeMismatchConfirmedBy(old.getPayeeMismatchConfirmedBy());
                copy.setPayeeMismatchConfirmedByName(old.getPayeeMismatchConfirmedByName());
                copy.setPayeeMismatchConfirmedAt(old.getPayeeMismatchConfirmedAt());
                chequeRepository.save(copy);
                Cheque fresh = chequeRepository.findById(old.getId()).orElseThrow();
                fresh.setTransferredToId(copy.getId());
                chequeRepository.save(fresh);
            }
        }

        leaseService.markTransferredOut(a, t, b, tcrId);
        // R1 P3-5: A takes no charges any more; a fine still proposed on it lapses.
        penaltyLapse.lapse(a.getId(), t, com.datagami.rentaxis.core.service.penalty.PenaltyLapse.End.TRANSFERRED, unitNumber(b));
        return new Completed(c, copies);
    }

    /** Spec §2: what the dry run of B needs, estimated with nothing written. */
    public record Estimate(BigDecimal carriedBalance, BigDecimal carriedTotal, List<String> problems,
                           List<Cheque> carried,
                           /* #100-f: the transfer's own journal groups, for the dry run; null when A could not be estimated. */
                           Groups groups) {
        public Estimate(BigDecimal carriedBalance, BigDecimal carriedTotal, List<String> problems) {
            this(carriedBalance, carriedTotal, problems, List.of(), null);
        }
    }

    /**
     * #100-f: what the transfer itself would post on B's post, beside B's TCO and PDRs —
     * the figures {@link #estimateForDryRun} already works out, with nothing written.
     *
     * @param moveDate        T: the PDR reversals and the TCR are dated T, the balance JV T + 1
     * @param pdrReversals    A's rows leaving its PDCs (CARRY and RETURN): one PDR reversal each
     * @param pdrReversalTotal Σ of those rows
     * @param unearned        the TCR on A: rent unearned after T
     * @param unearnedVat     the TCR's VAT pairs on that unearned rent (0 when A carries no VAT)
     */
    public record Groups(LocalDate moveDate, int pdrReversals, BigDecimal pdrReversalTotal,
                         BigDecimal unearned, BigDecimal unearnedVat) {
    }

    @Transactional(readOnly = true)
    public Estimate estimateForDryRun(Lease b) {
        List<String> problems = new ArrayList<>();
        Lease a = leaseRepository.findByIdScopedToTenant(b.getTransferredFromLeaseId()).orElse(null);
        if (a == null) return new Estimate(BigDecimal.ZERO, BigDecimal.ZERO, List.of("The lease being left is gone."));
        LocalDate t = b.getTransferMoveDate();
        try {
            requireTransferable(a, t, b.getId());
            if (!t.plusDays(1).equals(b.getStartDate())) {
                problems.add("The new lease must start the day after the move date (" + t.plusDays(1) + ").");
            }
        } catch (BusinessRuleViolationException e) {
            return new Estimate(BigDecimal.ZERO, BigDecimal.ZERO, List.of(e.getMessage()));
        }
        Map<UUID, String> plan = new HashMap<>();
        for (LeaseTransferCheque p : plans.findBySuccessorLeaseId(b.getId())) plan.put(p.getChequeId(), p.getDisposition());
        List<Cheque> register = chequeRepository.findByLease_IdOrderBySeqNoAsc(a.getId());
        List<Cheque> leaving = new ArrayList<>();
        List<Cheque> carriedRows = new ArrayList<>();
        BigDecimal carried = BigDecimal.ZERO;
        for (Cheque c : register) {
            if (!UNCLEARED.contains(c.getStatus())) continue;
            String d = plan.getOrDefault(c.getId(), LeaseTransferCheque.KEEP);
            if (LeaseTransferCheque.CARRY.equals(d) && c.getStatus() == ChequeStatus.REGISTERED) {
                leaving.add(c);
                carriedRows.add(c);
                carried = carried.add(c.getAmount());
            } else if (LeaseTransferCheque.RETURN.equals(d)) {
                leaving.add(c);
            }
        }
        // F15-07: the post refuses a fee charged on both leases; the review says so first.
        try {
            requireNoFeeChargedTwice(a, b, t);
        } catch (BusinessRuleViolationException e) {
            problems.add(e.getMessage());
        }
        LeaseTerminationService.TransferEnd end = termination.previewForTransfer(a, t, leaving);
        // R1 P3-3: the post ends A with a credit note for its unearned VAT; the dry run says so first.
        try {
            termination.requireTrnForCreditNote(a, end.unearnedVat(), end.unearnedVatContract());
        } catch (BusinessRuleViolationException e) {
            problems.add(e.getMessage());
        }
        BigDecimal c = end.receivableAfter().subtract(bouncedTotal(register)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal leavingTotal = leaving.stream().map(Cheque::getAmount).filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Groups groups = new Groups(t, leaving.size(), leavingTotal.setScale(2, RoundingMode.HALF_UP),
                money2(end.unearned()), money2(end.unearnedVat()));
        return new Estimate(c, carried, problems, carriedRows, groups);
    }

    /**
     * After B's post has carried the deposit: A closes as settled by transfer when
     * nothing is left on it (no bounced or kept instrument).
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void closeIfSettledByTransfer(Lease b) {
        Lease a = leaseRepository.findByIdScopedToTenant(b.getTransferredFromLeaseId()).orElse(null);
        if (a != null) closure.closeSettledByTransfer(a, unitNumber(b));
    }

    // ------------------------------------------------------------------
    // rules
    // ------------------------------------------------------------------

    private void requireTransferable(Lease a, LocalDate t) {
        requireTransferable(a, t, null);
    }

    /** @param successor B while it is being posted: not "another" transfer of A */
    private void requireTransferable(Lease a, LocalDate t, UUID successor) {
        if (!TRANSFERABLE.contains(a.getStatus()) || a.getPostingJournalId() == null) {
            throw new BusinessRuleViolationException("Only a posted ACTIVE or NOTICE_GIVEN lease can be transferred;"
                    + " this one is " + a.getStatus() + ".");
        }
        if (t == null) throw new BusinessRuleViolationException("A transfer needs the move date (the last night in the current unit).");
        // Break-it R3 money3 sweep: the carries, returns and the transfer JV post on it.
        manualDates.require(com.datagami.rentaxis.core.service.ledger.PostingDatePath.LEASE_TRANSFER, t);
        if (t.isBefore(a.getStartDate()) || t.isAfter(a.getEndDate())) {
            throw new BusinessRuleViolationException("The move date " + t + " is outside the lease term ("
                    + a.getStartDate() + " – " + a.getEndDate() + ").");
        }
        if (t.equals(a.getEndDate())) {
            throw new BusinessRuleViolationException("The move date is the lease's last day: renew onto the new unit"
                    + " instead of transferring.", "lease.transferOnLastDay", Map.of());
        }
        LocalDate locked = fiscalSettings.findById(a.getTenantId()).map(TenantFiscalSettings::getBooksLockedThrough).orElse(null);
        if (locked != null && !t.isAfter(locked)) {
            throw new BusinessRuleViolationException("Cannot transfer on " + t + ": books are locked through " + locked + ".");
        }
        for (Lease s : leaseRepository.findByRenewedFromLeaseId(a.getId())) {
            throw new BusinessRuleViolationException("This lease has a renewal (" + s.getId() + ", " + s.getStatus()
                    + "); delete the draft renewal first.", "lease.transferHasRenewal", Map.of());
        }
        for (Lease s : leaseRepository.findByTransferredFromLeaseId(a.getId())) {
            if (s.getId().equals(successor)) continue;
            throw new BusinessRuleViolationException("This lease already has a transfer (" + s.getId() + ", "
                    + s.getStatus() + ").", "lease.transferExists", Map.of());
        }
    }

    private Unit targetUnit(Lease a, UUID targetUnitId) {
        if (targetUnitId == null) throw new BusinessRuleViolationException("Choose the unit the renter moves to.");
        Unit unit = unitRepository.findById(targetUnitId)
                .filter(u -> a.getTenantId().equals(u.getTenantId()))
                .orElseThrow(() -> new NotFoundException("Unit not found"));
        UUID tenant = TenantContextHolder.getTenantId();
        if (tenant != null && !tenant.equals(unit.getTenantId())) throw new NotFoundException("Unit not found");
        if (unit.getId().equals(a.getUnit().getId())) {
            throw new BusinessRuleViolationException("The renter is already in this unit; choose another.",
                    "lease.transferSameUnit", Map.of());
        }
        return unit;
    }

    private static BigDecimal money2(BigDecimal v) {
        return (v == null ? BigDecimal.ZERO : v).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal bouncedTotal(List<Cheque> register) {
        return register.stream().filter(c -> c.getStatus() == ChequeStatus.BOUNCED)
                .map(Cheque::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static String unitNumber(Lease l) {
        return l.getUnit() != null && l.getUnit().getUnitNumber() != null ? l.getUnit().getUnitNumber() : String.valueOf(l.getId());
    }

    private static String label(Cheque c) {
        return "#" + c.getSeqNo() + (c.getChequeNumber() == null ? "" : " (" + c.getChequeNumber() + ")");
    }
}
