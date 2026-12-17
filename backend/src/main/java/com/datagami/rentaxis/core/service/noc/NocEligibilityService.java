package com.datagami.rentaxis.core.service.noc;

import com.datagami.rentaxis.api.dto.noc.NocBlockerDTO;
import com.datagami.rentaxis.api.dto.noc.NocPendingItemDTO;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.ledger.ManualPostingDates;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.lease.LeaseClosureService;
import com.datagami.rentaxis.core.service.lease.LeaseDepositLedger;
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
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementDeductionRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementRepository;
import com.datagami.rentaxis.domain.repository.PenaltyAssessmentRepository;
import org.springframework.beans.factory.annotation.Value;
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
 *   <li><b>The move-out settlement</b> (owner default, 7 Dec 2026, review of PR #507): a NOC
 *       is the end of a tenancy, so the contract must have a <b>FINALIZED</b> settlement and
 *       no deposit left on its books (what {@link LeaseClosureService} calls settled), and
 *       its move-out date must be on or before the business day. A settlement still in
 *       draft with deductions names them; a <b>RENEWED</b> contract is refused with its own
 *       reason, the tenant staying on under the successor. Switch:
 *       {@code app.noc.require-final-settlement}.</li>
 *   <li><b>The renter's other contracts</b> in this organisation (same default): any with
 *       rent receivable above zero or a bounced cheque not replaced. Post-dated cheques
 *       on another live contract do not block: leaving one unit and keeping another is
 *       normal. Switch: {@code app.noc.check-other-contracts}.</li>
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
    private final LeaseDepositLedger depositLedger;
    private final LeaseRepository leases;
    private final ManualPostingDates businessDay;
    private final LeaseAccessPolicy access;
    /** Rule (6): a NOC only after a finalised move-out settlement. On unless the client relaxes it. */
    private final boolean requireFinalSettlement;
    /** Rule (7): the renter's other contracts in the organisation. On unless the client relaxes it. */
    private final boolean checkOtherContracts;

    public NocEligibilityService(LeaseClosureService closure, ChequeRepository cheques,
                                 PenaltyAssessmentRepository charges, LeaseSettlementRepository settlements,
                                 LeaseSettlementDeductionRepository settlementLines, LeaseDepositLedger depositLedger,
                                 LeaseRepository leases, ManualPostingDates businessDay, LeaseAccessPolicy access,
                                 @Value("${app.noc.require-final-settlement:true}") boolean requireFinalSettlement,
                                 @Value("${app.noc.check-other-contracts:true}") boolean checkOtherContracts) {
        this.closure = closure;
        this.cheques = cheques;
        this.charges = charges;
        this.settlements = settlements;
        this.settlementLines = settlementLines;
        this.depositLedger = depositLedger;
        this.leases = leases;
        this.businessDay = businessDay;
        this.access = access;
        this.requireFinalSettlement = requireFinalSettlement;
        this.checkOtherContracts = checkOtherContracts;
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
            } else if (isUnreplacedBounce(lease, c)) {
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
            Optional<BigDecimal> heldIfKnown = closure.instrumentBalanceIfKnown(lease);
            BigDecimal held = heldIfKnown.map(NocEligibilityService::money).orElse(null);
            if (held == null) {
                blockers.add(blocker("INSTRUMENTS_UNKNOWN",
                        "The property's post-dated cheque receivable account is not mapped, so the cheques "
                                + "still held cannot be checked", null, Map.of(), List.of()));
            } else if (held.signum() > 0) {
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

        // (4b) Vacating SOP: a move-out case whose penalty accounts have not approved yet.
        openMoveOutCaseBlocker(lease).ifPresent(blockers::add);

        // (5) and (6) The move-out settlement.
        settlementBlocker(lease).ifPresent(blockers::add);
        if (requireFinalSettlement) {
            moveOutBlocker(lease).ifPresent(blockers::add);
        }

        // (7) The renter's other contracts in this organisation.
        if (checkOtherContracts) {
            otherContractsBlocker(lease).ifPresent(blockers::add);
        }
        return new Result(List.copyOf(blockers), receivable);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.datagami.rentaxis.domain.repository.MoveOutCaseRepository moveOutCases;

    /**
     * Vacating SOP (changeset 234): an open move-out case (drafted, submitted or sent back)
     * carries a penalty and a cheque pull-out charge nobody has decided on, so the "no unpaid
     * penalties" condition cannot be vouched for. Once accounts approve it, its charges are on
     * the settlement and the settlement rules below take over.
     */
    private Optional<NocBlockerDTO> openMoveOutCaseBlocker(Lease lease) {
        if (moveOutCases == null) return Optional.empty();
        List<com.datagami.rentaxis.domain.entity.MoveOutCase> open = moveOutCases.findByLeaseAndStatusIn(lease.getId(),
                lease.getTenantId(), EnumSet.of(com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus.DRAFT,
                        com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus.SUBMITTED,
                        com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus.REJECTED));
        if (open.isEmpty()) return Optional.empty();
        var c = open.get(0);
        BigDecimal charges = money(money(c.getAppliedPenalty()).add(money(c.getAppliedPullout())));
        return Optional.of(blocker("MOVE_OUT_CASE_OPEN", "The move-out case is waiting for accounts approval"
                        + (charges.signum() > 0 ? " (penalty and charges AED " + fmt(charges) + ")" : ""),
                charges.signum() > 0 ? charges : null,
                Map.of("status", c.getStatus().name(), "amount", fmt(charges)), List.of()));
    }

    /**
     * The settlement rule. A draft with deductions names them (always: those charges are
     * not booked yet). With {@link #requireFinalSettlement}: a renewed contract is refused
     * on its own, an unfinalised one waits for its settlement, and a finalised one that
     * still holds deposit is not settled either.
     */
    private Optional<NocBlockerDTO> settlementBlocker(Lease lease) {
        if (requireFinalSettlement && lease.getStatus() == LeaseStatus.RENEWED) {
            return Optional.of(blocker("RENEWED", "The contract was renewed and the tenant stays on under the "
                    + "new contract; a NOC is issued on the contract the tenant moves out from", null, Map.of(), List.of()));
        }
        Optional<LeaseSettlement> settlement = settlements.findByLeaseId(lease.getId());
        boolean finalised = settlement.isPresent() && settlement.get().getStatus() == SettlementStatus.FINALIZED;
        // A unit transfer closes the contract with no settlement row: its balance, cheques and
        // deposit moved to the new contract, which rule (7) still checks. Treated as settled.
        if (!finalised && settlement.isEmpty() && closedByTransfer(lease)) {
            return Optional.empty();
        }
        if (!finalised) {
            BigDecimal net = BigDecimal.ZERO;
            if (settlement.isPresent()) {
                for (LeaseSettlementDeduction line : settlementLines.findBySettlementIdOrderByCreatedAtAsc(settlement.get().getId())) {
                    BigDecimal amount = money(line.getAmount());
                    net = line.getType() == LineItemType.ADDITION ? net.subtract(amount) : net.add(amount);
                }
            }
            if (net.signum() > 0) {
                return Optional.of(blocker("SETTLEMENT_DRAFT", "Settlement not finalised: deductions AED " + fmt(net)
                        + " still to be charged", net, Map.of("amount", fmt(net)), List.of()));
            }
            if (requireFinalSettlement) {
                return Optional.of(blocker("NOT_SETTLED", "The move-out settlement has not been finalised",
                        null, Map.of(), List.of()));
            }
            return Optional.empty();
        }
        if (requireFinalSettlement) {
            BigDecimal deposit = money(depositLedger.depositHeld(lease));
            if (deposit.signum() != 0) {
                return Optional.of(blocker("DEPOSIT_HELD", "AED " + fmt(deposit)
                                + " of deposit is still on the contract's books after the settlement",
                        deposit, Map.of("amount", fmt(deposit)), List.of()));
            }
        }
        return Optional.empty();
    }

    /** The day the tenant left: the termination date, a holdover's move-out, else the contract end. */
    LocalDate moveOutDate(Lease lease) {
        if (lease.getTerminatedOn() != null) return lease.getTerminatedOn();
        Optional<LocalDate> vacated = holdoverCharge(lease).map(PenaltyAssessment::getIncidentDate);
        return vacated.orElse(lease.getEndDate());
    }

    private Optional<NocBlockerDTO> moveOutBlocker(Lease lease) {
        LocalDate moveOut = moveOutDate(lease);
        if (moveOut != null && businessDay.isAfterToday(moveOut)) {
            return Optional.of(blocker("NOT_MOVED_OUT", "The move-out date " + DMY.format(moveOut)
                    + " has not been reached", null, Map.of("date", DMY.format(moveOut)), List.of()));
        }
        return Optional.empty();
    }

    /**
     * Closed by a unit transfer ({@link LeaseClosureService#closeSettledByTransfer}): CLOSED, and a
     * contract that carries {@code transferredFromLeaseId} pointing here. That close is only made
     * when nothing is left on the contract, deposit included.
     */
    private boolean closedByTransfer(Lease lease) {
        return lease.getStatus() == LeaseStatus.CLOSED
                && leases.findByTransferredFromLeaseId(lease.getId()).stream()
                        .anyMatch(s -> lease.getTenantId().equals(s.getTenantId()) && !UNSIGNED.contains(s.getStatus()));
    }

    /** Never counted: a contract not yet signed owes nothing. */
    private static final Set<LeaseStatus> NOT_LIVE_YET = EnumSet.of(LeaseStatus.DRAFT, LeaseStatus.PENDING_SIGNATURE);

    /**
     * The renter's other contracts here that owe: rent receivable above zero, or a bounced
     * cheque not replaced. Pending post-dated cheques on them do not count. A contract whose
     * receivable account is unmapped is named too: its balance cannot be vouched for.
     *
     * <p>Property scope: a caller who may not read one of those contracts (a property manager
     * off its building) still gets the blocker, but that contract is folded into one redacted
     * item, with no id, number, unit or amount, and stays out of the message and the total.</p>
     */
    private Optional<NocBlockerDTO> otherContractsBlocker(Lease lease) {
        if (lease.getRenter() == null) return Optional.empty();
        List<Lease> others = leases.findOtherLeasesOfRenter(lease.getRenter().getId(), lease.getTenantId(),
                lease.getId(), NOT_LIVE_YET);
        List<NocPendingItemDTO> items = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        int elsewhere = 0;
        for (Lease other : others) {
            if (!lease.getTenantId().equals(other.getTenantId())) continue; // belt and braces: never another organisation
            Optional<BigDecimal> known = closure.receivableBalanceIfKnown(other);
            BigDecimal owed = known.map(NocEligibilityService::money).orElse(null);
            long bounces = cheques.findByLease_IdOrderBySeqNoAsc(other.getId()).stream()
                    .filter(c -> isUnreplacedBounce(other, c)).count();
            List<String> why = new ArrayList<>();
            if (owed == null) why.add("balance cannot be checked (receivable not mapped)");
            else if (owed.signum() > 0) why.add("balance AED " + fmt(owed));
            if (bounces > 0) why.add(bounces == 1 ? "1 bounced cheque not replaced" : bounces + " bounced cheques not replaced");
            if (why.isEmpty()) continue;
            if (!access.canRead(other)) {
                elsewhere++;
                continue;
            }
            BigDecimal amount = owed != null && owed.signum() > 0 ? owed : null;
            if (amount != null) total = total.add(amount);
            items.add(new NocPendingItemDTO(other.getId(), contractLabel(other), null, amount, null,
                    other.getStatus().name(), String.join("; ", why), (int) bounces, owed == null));
        }
        if (items.isEmpty() && elsewhere == 0) return Optional.empty();
        int count = items.size() + elsewhere;
        String lead = count == 1 ? "1 other contract of this tenant owes money"
                : count + " other contracts of this tenant owe money";
        List<String> parts = new ArrayList<>(items.stream()
                .map(i -> i.reference() + " (" + i.description() + ")").toList());
        if (elsewhere > 0) {
            String hidden = elsewhere == 1 ? "1 other contract in a building you do not manage owes money"
                    : elsewhere + " other contracts in buildings you do not manage owe money";
            parts.add(hidden);
            items.add(NocPendingItemDTO.redacted(elsewhere, hidden));
        }
        String detail = String.join(", ", parts);
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("count", count);
        args.put("amount", fmt(total));
        args.put("detail", detail);
        return Optional.of(blocker("OTHER_CONTRACTS", lead + ": " + detail, money(total), args, items));
    }

    /** "GLA/12 · Unit 102": the contract number the screens show, and the unit. */
    private static String contractLabel(Lease lease) {
        var unit = lease.getUnit();
        var property = unit != null ? unit.getProperty() : null;
        String number = LeaseService.displayContractNumber(property != null ? property.getCode() : null,
                lease.getContractNumber());
        if (number == null) number = lease.getExternalContractRef();
        String unitLabel = unit != null && unit.getUnitNumber() != null ? "Unit " + unit.getUnitNumber() : null;
        if (number == null) return unitLabel != null ? unitLabel : "Contract";
        return unitLabel == null ? number : number + " · " + unitLabel;
    }

    /** A bounce still the renter's to make good: not replaced or returned, and not absorbed by a finalised settlement. */
    private boolean isUnreplacedBounce(Lease lease, Cheque c) {
        return c.getStatus() == ChequeStatus.BOUNCED && !closure.settlementAbsorbed(lease.getId(), c);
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
