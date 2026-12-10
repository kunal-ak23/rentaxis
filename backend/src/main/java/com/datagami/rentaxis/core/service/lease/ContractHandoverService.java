package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.CallerIdentity;
import com.datagami.rentaxis.api.dto.lease.handover.ContractHandoverView;
import com.datagami.rentaxis.api.dto.lease.handover.HandoverEventView;
import com.datagami.rentaxis.api.dto.lease.handover.HandoverMoveRequest;
import com.datagami.rentaxis.api.dto.lease.handover.HandoverRow;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.FiguresChangedException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.util.Search;
import com.datagami.rentaxis.domain.entity.ContractHandover;
import com.datagami.rentaxis.domain.entity.ContractHandoverEvent;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.HandoverStage;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.ContractHandoverEventRepository;
import com.datagami.rentaxis.domain.repository.ContractHandoverRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Leasing-to-accounts handover of a posted contract's paper file (client meeting 2026-11-27,
 * item B1; changeset 202).
 *
 * <p>The file moves through {@link HandoverStage} in order, one stage at a time; each forward
 * move needs every checklist item of the stage it leaves ticked. Accounts can send it back one
 * stage, with a note saying why. Every move is kept with who made it and when.</p>
 *
 * <p>Who may make which move is the controller's {@code @PreAuthorize} (leasing submits,
 * accounts verify, send, file and return); this service checks that the contract is the
 * caller's organisation's (404 otherwise), that a property manager's contract is in one of
 * their buildings ({@link PropertyScope}, 404 otherwise), that it is posted, and the order.</p>
 *
 * <p>Bookkeeping only: nothing here writes to the journal, and the renter APIs never read it.</p>
 */
@Service
public class ContractHandoverService {

    /** Contracts with no file yet: a draft, or one waiting for the renter's signature. */
    private static final Set<LeaseStatus> NOT_POSTED = EnumSet.of(LeaseStatus.DRAFT, LeaseStatus.PENDING_SIGNATURE);

    /** 409 code: the file moved since the caller saw it. The web reloads; it never retries. */
    static final String MOVED = "handover.moved";
    private static final String MOVED_MESSAGE = "Someone else moved this contract's file meanwhile. Reload to see where it is.";

    private final ContractHandoverRepository handovers;
    private final ContractHandoverEventRepository events;
    private final LeaseRepository leases;
    private final UserRepository users;
    private final PropertyScope propertyScope;

    public ContractHandoverService(ContractHandoverRepository handovers, ContractHandoverEventRepository events,
                                   LeaseRepository leases, UserRepository users, PropertyScope propertyScope) {
        this.handovers = handovers;
        this.events = events;
        this.leases = leases;
        this.users = users;
        this.propertyScope = propertyScope;
    }

    /** One contract's handover: stage, the next move's checklist, the expected cheque count and the history. */
    @Transactional(readOnly = true)
    public ContractHandoverView view(UUID leaseId) {
        UUID tenantId = Search.requireTenant();
        Lease lease = requireFile(tenantId, leaseId);
        return view(tenantId, lease, handovers.findByLease(tenantId, leaseId).orElse(null));
    }

    /**
     * The contract-files list: posted contracts by handover stage ({@code null} = every stage),
     * narrowed to {@code propertyId} and, for a property manager, to their buildings; oldest
     * posting first.
     */
    @Transactional(readOnly = true)
    public Page<HandoverRow> list(HandoverStage stage, UUID propertyId, String q, int page, int size) {
        UUID tenantId = Search.requireTenant();
        Pageable pageable = Search.page(page, size, Sort.unsorted());
        PropertyScope.Selection selection = propertyScope.requireSelection(
                propertyId == null ? List.of() : List.of(propertyId));
        if (selection.empty()) {
            return Page.empty(pageable);
        }
        return handovers.search(tenantId, NOT_POSTED, stage, stage == HandoverStage.WITH_LEASING,
                        !selection.unrestricted(), selection.sqlIds(), Search.like(q), pageable)
                .map(row -> toRow((Lease) row[0], (ContractHandover) row[1]));
    }

    /** Moves the file forward to {@code target}, which must be the stage after the current one. */
    @Transactional
    public ContractHandoverView advance(UUID leaseId, HandoverStage target, HandoverMoveRequest request) {
        UUID tenantId = Search.requireTenant();
        Lease lease = requireFile(tenantId, leaseId);
        ContractHandover handover = handovers.lockByLease(tenantId, leaseId).orElseGet(() -> fresh(lease));
        HandoverStage current = handover.getStage();
        requireStillAt(current, request.fromStage());
        if (current.next() != target) {
            throw new BusinessRuleViolationException(
                    "The file is " + current + "; it can only move on to " + current.next() + ".",
                    "HANDOVER_OUT_OF_ORDER", Map.of("stage", current.name(), "target", target.name()));
        }
        Set<String> ticked = request.checkedItems() == null ? Set.of() : new HashSet<>(request.checkedItems());
        Set<String> notApplicable = request.notApplicableItems() == null ? Set.of()
                : new HashSet<>(request.notApplicableItems());
        requireKnownItems(current, ticked);
        requireKnownItems(current, notApplicable);
        requireMayBeNotApplicable(current, ticked, notApplicable);
        List<String> missing = current.checklist().stream()
                .filter(item -> !ticked.contains(item) && !notApplicable.contains(item)).toList();
        if (!missing.isEmpty()) {
            throw new BusinessRuleViolationException(
                    "Tick every checklist item before moving the file on. Not ticked: " + String.join(", ", missing),
                    "HANDOVER_CHECKLIST_INCOMPLETE", Map.of("missing", missing));
        }
        record(handover, current, target, ContractHandoverEvent.Action.ADVANCE,
                current.checklist().stream().filter(item -> !notApplicable.contains(item)).toList(),
                current.checklist().stream().filter(notApplicable::contains).toList(),
                blankToNull(request.note()));
        return view(tenantId, lease, handover);
    }

    /** Sends the file back one stage. The note, saying why, is required. */
    @Transactional
    public ContractHandoverView returnFile(UUID leaseId, HandoverMoveRequest request) {
        UUID tenantId = Search.requireTenant();
        Lease lease = requireFile(tenantId, leaseId);
        ContractHandover handover = handovers.lockByLease(tenantId, leaseId).orElseGet(() -> fresh(lease));
        HandoverStage current = handover.getStage();
        requireStillAt(current, request.fromStage());
        // A return ticks nothing: any item sent with it is one this move does not have.
        requireKnownItems(null, request.checkedItems() == null ? Set.of() : new HashSet<>(request.checkedItems()));
        requireKnownItems(null, request.notApplicableItems() == null ? Set.of()
                : new HashSet<>(request.notApplicableItems()));
        HandoverStage back = current.previous();
        if (back == null) {
            throw new BusinessRuleViolationException("The file is already with leasing; there is no stage to return it to.",
                    "HANDOVER_NOTHING_TO_RETURN", Map.of("stage", current.name()));
        }
        String note = blankToNull(request.note());
        if (note == null) {
            throw new BusinessRuleViolationException("Say why the file is going back (a note is required).",
                    "HANDOVER_RETURN_NOTE_REQUIRED", Map.of());
        }
        record(handover, current, back, ContractHandoverEvent.Action.RETURN, List.of(), List.of(), note);
        return view(tenantId, lease, handover);
    }

    /**
     * The contract named by the path, if it is the caller's organisation's, a property manager
     * may act on it, and it has been posted. 404 for the first two, so an id outside either
     * reads as "not there".
     */
    private Lease requireFile(UUID tenantId, UUID leaseId) {
        Lease lease = leases.findById(leaseId)
                .filter(l -> tenantId.equals(l.getTenantId()))
                .orElseThrow(() -> new NotFoundException("Contract not found"));
        propertyScope.requireCanAccessLease(lease);
        if (NOT_POSTED.contains(lease.getStatus())) {
            throw new BusinessRuleViolationException("A contract has a file to hand over once it is posted.",
                    "HANDOVER_NOT_POSTED", Map.of("status", lease.getStatus().name()));
        }
        return lease;
    }

    private static void requireStillAt(HandoverStage current, HandoverStage seen) {
        if (current != seen) {
            throw new FiguresChangedException(MOVED,
                    "This contract's file is " + current + " now, not " + seen + ". Reload to see who moved it.");
        }
    }

    /**
     * Every ticked item must be one of the checklist of the stage being left ({@code stage}
     * null: a return, which has none). An unknown key is refused, not dropped: it is a client
     * out of step with this server, and the event must never record a tick nobody could see.
     */
    private static void requireKnownItems(HandoverStage stage, Set<String> ticked) {
        List<String> known = stage == null ? List.of() : stage.checklist();
        List<String> unknown = ticked.stream().filter(item -> !known.contains(item)).sorted().toList();
        if (!unknown.isEmpty()) {
            throw new BusinessRuleViolationException(
                    "Not on this step's checklist: " + String.join(", ", unknown),
                    "HANDOVER_CHECKLIST_UNKNOWN_ITEM", Map.of("unknown", unknown));
        }
    }

    /**
     * Changeset 211: only an optional item (the third-party payment declaration) may be marked
     * "Not applicable", and an item is either ticked or not applicable, never both.
     */
    private static void requireMayBeNotApplicable(HandoverStage stage, Set<String> ticked, Set<String> notApplicable) {
        List<String> required = notApplicable.stream().filter(item -> !stage.optionalItems().contains(item))
                .sorted().toList();
        if (!required.isEmpty()) {
            throw new BusinessRuleViolationException(
                    "These checklist items cannot be marked not applicable: " + String.join(", ", required),
                    "HANDOVER_ITEM_REQUIRED", Map.of("items", required));
        }
        List<String> both = notApplicable.stream().filter(ticked::contains).sorted().toList();
        if (!both.isEmpty()) {
            throw new BusinessRuleViolationException(
                    "An item is either ticked or not applicable, not both: " + String.join(", ", both),
                    "HANDOVER_TICKED_AND_NOT_APPLICABLE", Map.of("items", both));
        }
    }

    private static ContractHandover fresh(Lease lease) {
        ContractHandover h = new ContractHandover();
        h.setTenantId(lease.getTenantId());
        h.setLease(lease);
        h.setStage(HandoverStage.WITH_LEASING);
        return h;
    }

    private void record(ContractHandover handover, HandoverStage from, HandoverStage to,
                        ContractHandoverEvent.Action action, List<String> checked, List<String> notApplicable,
                        String note) {
        UUID mover = CallerIdentity.callerId();
        Instant now = Instant.now();
        handover.setStage(to);
        handover.setUpdatedAt(now);
        boolean first = handover.getId() == null;
        try {
            handovers.saveAndFlush(handover);
        } catch (DataIntegrityViolationException e) {
            // Two first moves of the same file at once: no row to lock yet, so both insert, and
            // the loser's insert waits on the winner's and then breaks uq_contract_handovers_lease.
            // The file has moved under this caller, exactly as a stale fromStage would say.
            if (first && isTheFileRow(e)) {
                throw new FiguresChangedException(MOVED, MOVED_MESSAGE);
            }
            throw e;
        }

        ContractHandoverEvent event = new ContractHandoverEvent();
        event.setTenantId(handover.getTenantId());
        event.setLeaseId(handover.getLease().getId());
        event.setFromStage(from);
        event.setToStage(to);
        event.setAction(action);
        event.setCheckedItems(List.copyOf(checked));
        event.setNotApplicableItems(List.copyOf(notApplicable));
        event.setNote(note);
        event.setMovedBy(mover);
        event.setMovedByName(users.findDisplayNameById(mover).orElse(null));
        event.setMovedAt(now);
        events.save(event);
    }

    /** The violation is the one-row-per-lease key, and not some other constraint this flush broke. */
    private static boolean isTheFileRow(DataIntegrityViolationException e) {
        if (e.getCause() instanceof org.hibernate.exception.ConstraintViolationException c
                && c.getConstraintName() != null) {
            return "uq_contract_handovers_lease".equalsIgnoreCase(c.getConstraintName());
        }
        return String.valueOf(e.getMostSpecificCause().getMessage()).contains("uq_contract_handovers_lease");
    }

    private ContractHandoverView view(UUID tenantId, Lease lease, ContractHandover handover) {
        HandoverStage stage = handover == null ? HandoverStage.WITH_LEASING : handover.getStage();
        List<HandoverEventView> history = events.history(tenantId, lease.getId()).stream()
                .map(e -> new HandoverEventView(e.getId(), e.getFromStage(), e.getToStage(), e.getAction().name(),
                        e.getNote(), e.getCheckedItems(), e.getMovedBy(), e.getMovedByName(), e.getMovedAt(),
                        e.getSystemNote(),
                        e.getNotApplicableItems() == null ? List.of() : e.getNotApplicableItems()))
                .toList();
        return new ContractHandoverView(lease.getId(), stage, stage.team(), stage.next(), stage.checklist(),
                stage.previous(),
                handovers.countFileCheques(tenantId, lease.getId()),
                handovers.countOtherInstalments(tenantId, lease.getId()),
                handover == null || handover.getId() == null ? null : handover.getUpdatedAt(),
                history, stage.optionalItems());
    }

    private static HandoverRow toRow(Lease lease, ContractHandover handover) {
        Unit unit = lease.getUnit();
        Property property = unit.getProperty();
        Renter renter = lease.getRenter();
        return new HandoverRow(lease.getId(),
                LeaseService.displayContractNumber(property.getCode(), lease.getContractNumber()),
                lease.getStatus(),
                renter == null ? null : renter.getNameEn(),
                renter == null ? null : renter.getNameAr(),
                unit.getUnitNumber(),
                property.getId(), property.getNameEn(), property.getNameAr(),
                lease.getStartDate(), lease.getEndDate(), lease.getPostedAt(),
                handover == null ? HandoverStage.WITH_LEASING : handover.getStage(),
                handover == null ? null : handover.getUpdatedAt());
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
