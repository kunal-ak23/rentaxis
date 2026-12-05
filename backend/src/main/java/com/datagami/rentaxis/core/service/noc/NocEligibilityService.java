package com.datagami.rentaxis.core.service.noc;

import com.datagami.rentaxis.api.dto.noc.NocBlockerDTO;
import com.datagami.rentaxis.api.dto.noc.NocPendingItemDTO;
import com.datagami.rentaxis.core.service.lease.LeaseClosureService;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseSettlement;
import com.datagami.rentaxis.domain.entity.LeaseSettlementDeduction;
import com.datagami.rentaxis.domain.entity.PenaltyAssessment;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.LineItemType;
import com.datagami.rentaxis.domain.entity.enums.NocReason;
import com.datagami.rentaxis.domain.entity.enums.PenaltyAssessmentStatus;
import com.datagami.rentaxis.domain.entity.enums.PenaltyReason;
import com.datagami.rentaxis.domain.entity.enums.SettlementStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementDeductionRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementRepository;
import com.datagami.rentaxis.domain.repository.PenaltyAssessmentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The NOC gate (final settlement brief, 4 Dec 2026): "if the tenant balance is zero the
 * system should allow generating the NOC, otherwise it should alert (even pending PDCs
 * should not release the NOC)". Asked at request, at check and again at approval.
 *
 * <p><b>Money the tenant owes blocks; money the landlord owes does not.</b> The
 * questions are the ledger's, through {@link LeaseClosureService} (the one class that
 * says when a contract's books are flat), and the register's rows only to name what is
 * still outstanding:</p>
 *
 * <ol>
 *   <li>A contract <b>on hold</b> (the tenant stayed past the end) waits for its move-out:
 *       recording it is what charges the overstay (HoldoverService.vacate).</li>
 *   <li><b>Rent receivable</b> on the contract's dimension above zero. Approved charges
 *       and penalties, a bounce's {@code CBR}, a termination's reversed PDCs all land
 *       here first. A credit (rent paid ahead) is the landlord's debt and never blocks;
 *       neither does a deposit still to be refunded.</li>
 *   <li><b>Pending instruments</b>: any row on the register that has not cleared and was
 *       not returned, cancelled, replaced or transferred. Post-dated cheques are listed
 *       as cheques; cash, transfer and online rows (a penalty's or a settlement's
 *       collection row) as payments due. A <b>bounced</b> cheque blocks until it is
 *       replaced or returned, unless a finalised settlement already absorbed its debt
 *       ({@link LeaseClosureService#settlementAbsorbed}).</li>
 *   <li><b>PDC receivable</b> left on the contract with no pending row behind it: money
 *       still held on paper the register cannot name.</li>
 *   <li><b>Charges proposed</b> but not yet approved or waived: a fine or a holdover's
 *       use-and-occupation charge is decided before the landlord certifies "no dues".</li>
 *   <li>A <b>settlement still in draft</b> with deductions on it: those charges are not
 *       booked until it is finalised.</li>
 * </ol>
 *
 * <p>Every read joins the caller's transaction; the public method is read-only for a
 * caller without one. The ledger queries are native, so an uncommitted posting in the
 * same transaction is flushed and seen.</p>
 */
@Service
public class NocEligibilityService {

    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH);

    /** Rows the landlord is still waiting on. DRAFT is included: it has not cleared and was never handed back. */
    static final Set<ChequeStatus> PENDING = EnumSet.of(
            ChequeStatus.DRAFT, ChequeStatus.REGISTERED, ChequeStatus.DEPOSITED, ChequeStatus.ONLINE_PENDING);

    /** A contract never signed has no NOC to give. */
    private static final Set<LeaseStatus> UNSIGNED = EnumSet.of(LeaseStatus.DRAFT, LeaseStatus.PENDING_SIGNATURE);

    private final LeaseClosureService closure;
    private final ChequeRepository cheques;
    private final PenaltyAssessmentRepository charges;
    private final LeaseSettlementRepository settlements;
    private final LeaseSettlementDeductionRepository settlementLines;

    public NocEligibilityService(LeaseClosureService closure, ChequeRepository cheques,
                                 PenaltyAssessmentRepository charges, LeaseSettlementRepository settlements,
                                 LeaseSettlementDeductionRepository settlementLines) {
        this.closure = closure;
        this.cheques = cheques;
        this.charges = charges;
        this.settlements = settlements;
        this.settlementLines = settlementLines;
    }

    /** The gate's answer: every blocker, and the receivable it read (null when unmapped). */
    public record Result(List<NocBlockerDTO> blockers, BigDecimal receivableBalance) {
        public boolean eligible() {
            return blockers.isEmpty();
        }

        /** The blockers as one sentence, for a refusal's message. */
        public String summary() {
            return blockers.stream().map(NocBlockerDTO::message).collect(Collectors.joining("; "));
        }
    }

    /**
     * Every reason the contract cannot have its NOC today; empty when it can. The caller
     * has already checked the lease belongs to the caller's organisation and may be read.
     */
    @Transactional(readOnly = true)
    public Result evaluate(Lease lease) {
        List<NocBlockerDTO> blockers = new ArrayList<>();
        if (UNSIGNED.contains(lease.getStatus())) {
            blockers.add(blocker("NOT_SIGNED", "The contract has not been signed and posted", null,
                    Map.of("status", lease.getStatus().name()), List.of()));
            return new Result(blockers, null);
        }

        // (0) Still in the unit after the end: the overstay is charged when the move-out is recorded.
        if (lease.getStatus() == LeaseStatus.ON_HOLD) {
            blockers.add(blocker("HOLDING_OVER", "The tenant is holding over after the contract end; record the "
                    + "move-out first so the extra days are charged", null, Map.of(), List.of()));
        }

        // (1) The rent receivable.
        Optional<BigDecimal> known = closure.receivableBalanceIfKnown(lease);
        BigDecimal receivable = known.map(NocEligibilityService::money).orElse(null);
        if (receivable == null) {
            blockers.add(blocker("BALANCE_UNKNOWN",
                    "The contract's rent receivable account is not mapped, so its balance cannot be checked",
                    null, Map.of(), List.of()));
        } else if (receivable.signum() > 0) {
            blockers.add(blocker("BALANCE_OUTSTANDING", "Balance AED " + fmt(receivable) + " outstanding",
                    receivable, Map.of("amount", fmt(receivable)), List.of()));
        }

        // (2) The register.
        List<Cheque> register = cheques.findByLease_IdOrderBySeqNoAsc(lease.getId());
        List<Cheque> pendingCheques = new ArrayList<>();
        List<Cheque> pendingPayments = new ArrayList<>();
        List<Cheque> bounced = new ArrayList<>();
        for (Cheque c : register) {
            if (PENDING.contains(c.getStatus())) {
                (c.getMode() == ChequeMode.PDC ? pendingCheques : pendingPayments).add(c);
            } else if (c.getStatus() == ChequeStatus.BOUNCED && !closure.settlementAbsorbed(lease.getId(), c)) {
                bounced.add(c);
            }
        }
        if (!pendingCheques.isEmpty()) {
            blockers.add(rows("PENDING_CHEQUES", pendingCheques.size() == 1 ? "1 cheque pending"
                    : pendingCheques.size() + " cheques pending", pendingCheques));
        }
        if (!pendingPayments.isEmpty()) {
            blockers.add(rows("PENDING_PAYMENTS", pendingPayments.size() == 1 ? "1 payment due"
                    : pendingPayments.size() + " payments due", pendingPayments));
        }
        if (!bounced.isEmpty()) {
            blockers.add(rows("BOUNCED_CHEQUES", bounced.size() == 1 ? "1 bounced cheque not replaced"
                    : bounced.size() + " bounced cheques not replaced", bounced));
        }

        // (3) Paper held with nothing on the register to show for it.
        boolean anyPending = !pendingCheques.isEmpty() || !pendingPayments.isEmpty();
        if (!anyPending && receivable != null) { // unmapped books: BALANCE_UNKNOWN already blocks
            BigDecimal held = money(closure.instrumentBalance(lease));
            if (held.signum() > 0) {
                blockers.add(blocker("INSTRUMENTS_HELD", "AED " + fmt(held)
                                + " is still held as post-dated receivable on the contract",
                        held, Map.of("amount", fmt(held)), List.of()));
            }
        }

        // (4) Charges proposed and not yet decided.
        List<PenaltyAssessment> proposed = charges.findByLease_Id(lease.getId()).stream()
                .filter(p -> p.getStatus() == PenaltyAssessmentStatus.PROPOSED)
                .sorted(Comparator.comparing(PenaltyAssessment::getProposedAt,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        if (!proposed.isEmpty()) {
            BigDecimal total = money(proposed.stream().map(p -> money(p.getAmount()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add));
            List<NocPendingItemDTO> items = proposed.stream().map(p -> new NocPendingItemDTO(p.getId(),
                    p.getReason() == null ? null : p.getReason().label(), p.getIncidentDate(), money(p.getAmount()),
                    null, p.getStatus().name(), p.getDescription())).toList();
            String what = proposed.size() == 1 ? "1 charge awaiting approval" : proposed.size() + " charges awaiting approval";
            blockers.add(blocker("CHARGES_PROPOSED", what + ": " + items.stream()
                            .map(i -> (i.reference() == null ? "Charge" : i.reference()) + " AED " + fmt(i.amount()))
                            .collect(Collectors.joining(", ")),
                    total, Map.of("count", proposed.size(), "amount", fmt(total)), items));
        }

        // (5) A settlement drawn up but not finalised.
        Optional<LeaseSettlement> settlement = settlements.findByLeaseId(lease.getId());
        if (settlement.isPresent() && settlement.get().getStatus() != SettlementStatus.FINALIZED) {
            BigDecimal net = BigDecimal.ZERO;
            for (LeaseSettlementDeduction line : settlementLines.findBySettlementIdOrderByCreatedAtAsc(settlement.get().getId())) {
                BigDecimal amount = money(line.getAmount());
                net = line.getType() == LineItemType.ADDITION ? net.subtract(amount) : net.add(amount);
            }
            if (net.signum() > 0) {
                blockers.add(blocker("SETTLEMENT_DRAFT", "Settlement not finalised: deductions AED " + fmt(net)
                        + " still to be charged", net, Map.of("amount", fmt(net)), List.of()));
            }
        }
        return new Result(List.copyOf(blockers), receivable);
    }

    /**
     * The reason the contract's own state points to: a termination; a hold-over that was
     * charged for its extra days (or is still on hold); otherwise a normal move-out.
     */
    @Transactional(readOnly = true)
    public NocReason suggestedReason(Lease lease) {
        if (lease.getTerminatedOn() != null || lease.getStatus() == LeaseStatus.TERMINATED) {
            return NocReason.TERMINATION;
        }
        if (lease.getStatus() == LeaseStatus.ON_HOLD || holdoverCharge(lease).isPresent()) {
            return NocReason.OVERSTAY;
        }
        return NocReason.NORMAL_VACATING;
    }

    /** The move-out the contract records for that reason; the requester may change it. */
    @Transactional(readOnly = true)
    public LocalDate suggestedMoveOutDate(Lease lease, NocReason reason) {
        if (reason == NocReason.TERMINATION && lease.getTerminatedOn() != null) {
            return lease.getTerminatedOn();
        }
        if (reason == NocReason.OVERSTAY) {
            Optional<LocalDate> movedOut = holdoverCharge(lease).map(PenaltyAssessment::getIncidentDate);
            if (movedOut.isPresent()) return movedOut.get();
        }
        if (lease.getIntendedMoveOutDate() != null) {
            return lease.getIntendedMoveOutDate();
        }
        return lease.getTerminatedOn() != null ? lease.getTerminatedOn() : lease.getEndDate();
    }

    /** The holdover's use-and-occupation charge (HoldoverService.vacate), dated the move-out. */
    private Optional<PenaltyAssessment> holdoverCharge(Lease lease) {
        return charges.findByLease_Id(lease.getId()).stream()
                .filter(p -> p.getReason() == PenaltyReason.USE_AND_OCCUPATION)
                .filter(p -> p.getStatus() == PenaltyAssessmentStatus.APPROVED
                        || p.getStatus() == PenaltyAssessmentStatus.PROPOSED
                        || p.getStatus() == PenaltyAssessmentStatus.WRITTEN_OFF)
                .max(Comparator.comparing(PenaltyAssessment::getProposedAt, Comparator.nullsFirst(Comparator.naturalOrder())));
    }

    private static NocBlockerDTO rows(String code, String lead, List<Cheque> rows) {
        BigDecimal total = money(rows.stream().map(c -> money(c.getAmount())).reduce(BigDecimal.ZERO, BigDecimal::add));
        List<NocPendingItemDTO> items = rows.stream().map(c -> new NocPendingItemDTO(c.getId(), reference(c),
                c.getChequeDate(), money(c.getAmount()), c.getMode() == null ? null : c.getMode().name(),
                c.getStatus().name(), c.getNarration())).toList();
        String detail = items.stream().map(i -> i.reference()
                        + (i.date() == null ? "" : " (" + DMY.format(i.date()) + ")") + " AED " + fmt(i.amount()))
                .collect(Collectors.joining(", "));
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("count", rows.size());
        args.put("amount", fmt(total));
        args.put("detail", detail);
        return blocker(code, lead + ": " + detail, total, args, items);
    }

    /** "#123456" for a cheque with a number; "Cash", "Transfer", "Online" or "Row 4" otherwise. */
    private static String reference(Cheque c) {
        if (c.getChequeNumber() != null && !c.getChequeNumber().isBlank()) {
            return "#" + c.getChequeNumber().trim();
        }
        if (c.getMode() != null && c.getMode() != ChequeMode.PDC) {
            String m = c.getMode().name();
            return m.charAt(0) + m.substring(1).toLowerCase(Locale.ROOT);
        }
        return "Row " + c.getSeqNo();
    }

    private static NocBlockerDTO blocker(String code, String message, BigDecimal amount, Map<String, ?> args,
                                         List<NocPendingItemDTO> items) {
        return new NocBlockerDTO(code, message, amount, Map.copyOf(args), List.copyOf(items));
    }

    static BigDecimal money(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }

    static String fmt(BigDecimal amount) {
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.US);
        nf.setMinimumFractionDigits(2);
        nf.setMaximumFractionDigits(2);
        return nf.format(money(amount));
    }
}
