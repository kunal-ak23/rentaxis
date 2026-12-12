package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.CallerIdentity;
import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.lease.PostLeaseDryRunResponse;
import com.datagami.rentaxis.api.dto.lease.PostLeaseResponse;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.OrgSettingsService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Accounts approval of a contract before it posts (client answer #2, 11 Dec 2026): "Leasing
 * enters the contract, prints all the documents with the cheques and submits them to accounts.
 * Accounts approve in the system and verify. Only then is the contract active and do the
 * accounts entries hit the GL."
 *
 * <p><b>The moves.</b> On an unposted contract (DRAFT or PENDING_SIGNATURE, the two statuses a
 * post accepts), leasing <em>submits</em> it to accounts; it is then "Waiting for accounts" and
 * its money is frozen ({@link LeaseService#requireNotWithAccounts}). Accounts either
 * <em>return</em> it to leasing with a reason — the status never moved, so it is back where it
 * was, editable — or <em>approve</em> it, which is the post itself: {@link #post} runs
 * {@link LeasePostingService#post(UUID, Long, LocalDate)} unchanged, so the contract goes ACTIVE
 * and its TCO and PDRs are written by the one path that ever wrote them.</p>
 *
 * <p><b>The gate.</b> With the organisation's "Contracts need accounts approval before posting"
 * ON (the default), {@link #post} refuses a contract that is not waiting for accounts, and
 * {@link #dryRun} reports the same refusal first. Only the interactive post goes through here
 * ({@code POST /leases/{id}/post}). The other doors that post a contract are not gated, on
 * purpose: the cut-over and acquisition batch posts and the portfolio import replay contracts
 * that are already running (historical), and an extension, an amendment, an addendum or an
 * assignment changes a contract that is already posted. A renewal or a unit transfer drafts a
 * new contract that posts through the same Post button, so it is submitted like any other.</p>
 *
 * <p><b>Who.</b> The controller's roles: leasing (a property manager in their own buildings, a
 * tenant admin, a super admin) submits; accounts (an accountant, a tenant admin, a super admin)
 * return and approve. The submitter and the approver may be the same person (small offices);
 * both are recorded and shown.</p>
 */
@Service
public class ContractAccountsReviewService {

    public static final String NOT_SUBMITTED = "CONTRACT_NOT_SUBMITTED";
    public static final String NOT_UNPOSTED = "CONTRACT_REVIEW_NOT_UNPOSTED";
    public static final String ALREADY_SUBMITTED = "CONTRACT_ALREADY_SUBMITTED";
    public static final String NOT_READY = "CONTRACT_NOT_READY_FOR_ACCOUNTS";
    public static final String NOT_WAITING = "CONTRACT_NOT_WAITING_FOR_ACCOUNTS";
    public static final String REASON_REQUIRED = "CONTRACT_RETURN_REASON_REQUIRED";

    static final String NOT_SUBMITTED_MESSAGE = "This contract has not been submitted to accounts."
            + " Leasing submits it with the contract pack and the cheques; accounts then approve it, which posts it.";

    private static final int REASON_MAX = 1000;

    private final LeaseRepository leases;
    private final LeasePostingService posting;
    private final LeaseService leaseService;
    private final LeaseAccessPolicy access;
    private final OrgSettingsService orgSettings;
    private final UserRepository users;
    private final TransactionTemplate tx;

    public ContractAccountsReviewService(LeaseRepository leases, LeasePostingService posting, LeaseService leaseService,
                                         LeaseAccessPolicy access, OrgSettingsService orgSettings, UserRepository users,
                                         PlatformTransactionManager transactionManager) {
        this.leases = leases;
        this.posting = posting;
        this.leaseService = leaseService;
        this.access = access;
        this.orgSettings = orgSettings;
        this.users = users;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /** The contract page's panel: whether approval is required, where the contract is, and who did what. */
    public record AccountsReviewView(UUID leaseId, LeaseStatus status, boolean approvalRequired,
                                     boolean waitingForAccounts,
                                     Instant submittedAt, String submittedByName,
                                     Instant returnedAt, String returnedByName, String returnReason,
                                     /* Review r1 M3: returned because the tenant rejected the contract. */
                                     boolean returnedByTenant,
                                     Instant approvedAt, String approvedByName,
                                     Long version) {
    }

    @Transactional(readOnly = true)
    public AccountsReviewView view(UUID leaseId) {
        return view(readable(leaseId));
    }

    /**
     * The queue accounts work from: oldest submission first, a property manager's buildings only,
     * narrowed to one building (tower) when the list is (review r1: the pill counts what the list shows).
     */
    @Transactional(readOnly = true)
    public Page<LeaseDTO> queue(UUID propertyId, UUID buildingId, int page, int size) {
        return leaseService.accountsQueue(propertyId, buildingId,
                PageRequest.of(Math.max(0, page), Math.min(Math.max(1, size), 100)));
    }

    /**
     * What submitting would find wrong, without submitting: the Post dialog's own validation
     * ({@link LeasePostingService#dryRun}), so leasing sees before the button exactly what
     * accounts would be refused on.
     */
    public PostLeaseDryRunResponse submitDryRun(UUID leaseId) {
        return posting.dryRun(leaseId);
    }

    /**
     * Leasing submits the contract to accounts. Refused unless it is unposted, not already
     * waiting, and passes the post's dry run (cheques entered, figures balanced, accounts
     * mapped): accounts must be able to approve what they are handed.
     *
     * <p>The dry run runs in its own read-only transaction first (where it may fill unmapped
     * lines without writing them, exactly as the Post dialog's does); then, under the lease's
     * row lock, the state is checked, the contract must still be the version the dry run judged
     * (409 otherwise), and only then does the dry run's verdict refuse or the submission write.</p>
     *
     * @param expectedVersion the version the caller's screen loaded; null = the version the
     *                        dry run saw.
     */
    public AccountsReviewView submit(UUID leaseId, Long expectedVersion) {
        Long seen = tx.execute(s -> readable(leaseId).getVersion());
        PostLeaseDryRunResponse dry = posting.dryRun(leaseId);
        return tx.execute(s -> {
            Lease lease = lock(leaseId);
            requireUnposted(lease);
            if (lease.isWaitingForAccounts()) {
                throw new BusinessRuleViolationException("This contract is already waiting for accounts.",
                        ALREADY_SUBMITTED, Map.of());
            }
            // The screen's version (409 if the contract moved since it loaded), and the one the
            // dry run judged (409 if it moved while the dry run ran).
            LeaseService.requireVersion(lease, expectedVersion);
            LeaseService.requireVersion(lease, seen);
            if (!dry.ok()) {
                List<String> errors = dry.errors() == null ? List.of() : List.copyOf(dry.errors());
                throw new BusinessRuleViolationException(
                        "The contract is not ready for accounts: " + String.join(" ", errors),
                        NOT_READY, Map.of("errors", errors));
            }
            UUID by = CallerIdentity.callerId();
            lease.setAccountsSubmittedAt(Instant.now());
            lease.setAccountsSubmittedBy(by);
            lease.setAccountsReturnedAt(null);
            lease.setAccountsReturnedBy(null);
            lease.setAccountsReturnReason(null);
            leases.saveAndFlush(lease);
            leaseService.recordReviewEvent(lease, "Submitted to accounts", by);
            return view(lease);
        });
    }

    /**
     * Accounts send the contract back to leasing with a reason. It stays in the status it had
     * (the submission never moved it), and leasing may edit it again.
     */
    @Transactional
    public AccountsReviewView returnToLeasing(UUID leaseId, String reason, Long expectedVersion) {
        String why = reason == null ? "" : reason.trim();
        Lease lease = lock(leaseId);
        requireUnposted(lease);
        if (!lease.isWaitingForAccounts()) {
            throw new BusinessRuleViolationException("This contract is not waiting for accounts.",
                    NOT_WAITING, Map.of());
        }
        if (why.isEmpty()) {
            throw new BusinessRuleViolationException("Say why the contract is going back to leasing (a reason is required).",
                    REASON_REQUIRED, Map.of());
        }
        if (why.length() > REASON_MAX) {
            throw new BusinessRuleViolationException("The reason is longer than " + REASON_MAX + " characters.");
        }
        LeaseService.requireVersion(lease, expectedVersion);
        UUID by = CallerIdentity.callerId();
        // Review r1: who submitted stays, so the returned card can say whose submission came back.
        lease.setAccountsSubmittedAt(null);
        lease.setAccountsReturnedAt(Instant.now());
        lease.setAccountsReturnedBy(by);
        lease.setAccountsReturnReason(why);
        leases.saveAndFlush(lease);
        leaseService.recordReviewEvent(lease, "Returned to leasing: " + why, by);
        return view(lease);
    }

    /**
     * The interactive post ({@code POST /leases/{id}/post}), which is the approval: refused for
     * a contract that was not submitted while the organisation requires approval, else the
     * unchanged post, with the approver recorded when the contract was waiting for accounts.
     */
    @Transactional
    public PostLeaseResponse post(UUID leaseId, Long expectedVersion, LocalDate incomeFrom) {
        Lease lease = lock(leaseId);
        notSubmittedProblem(lease).ifPresent(m -> {
            throw new BusinessRuleViolationException(m, NOT_SUBMITTED, Map.of());
        });
        boolean approving = lease.isWaitingForAccounts();
        // The post first and untouched: a dirty lease row here would be flushed by the post's
        // first query, moving the version the post then checks the dialog's against (409).
        PostLeaseResponse posted = posting.post(leaseId, expectedVersion, incomeFrom);
        if (!approving) {
            return posted;
        }
        Lease after = lock(leaseId);
        UUID by = CallerIdentity.callerId();
        after.setAccountsApprovedAt(Instant.now());
        after.setAccountsApprovedBy(by);
        leases.saveAndFlush(after);
        leaseService.recordReviewEvent(after, "Approved by accounts", by);
        // The answer carries the lease as it is now (approval and version included).
        return new PostLeaseResponse(leaseService.getLeaseById(leaseId), posted.tcoJournalId(),
                posted.tcoEntryNumber(), posted.cheques(), posted.notices());
    }

    /**
     * The Post dialog's dry run, answering for the door it stands in front of (ruling R28): the
     * approval refusal {@link #post} would give comes first, then the post's own problems.
     */
    @Transactional(readOnly = true)
    public PostLeaseDryRunResponse dryRun(UUID leaseId) {
        PostLeaseDryRunResponse dry = posting.dryRun(leaseId);
        Lease lease = readable(leaseId);
        var problem = notSubmittedProblem(lease);
        if (problem.isEmpty()) return dry;
        List<String> errors = new ArrayList<>();
        errors.add(problem.get());
        if (dry.errors() != null) errors.addAll(dry.errors());
        return new PostLeaseDryRunResponse(false, errors, dry.contractValue(), dry.contractValueInclVat(),
                dry.chequeTotal(), dry.depositCarriedForward(), dry.journals(), dry.carriedCheques(), dry.notices(),
                dry.depositTotal());
    }

    /** The refusal for posting {@code lease} now, or empty when the approval does not stand in the way. */
    java.util.Optional<String> notSubmittedProblem(Lease lease) {
        if (lease.getStatus() != LeaseStatus.DRAFT && lease.getStatus() != LeaseStatus.PENDING_SIGNATURE) {
            return java.util.Optional.empty(); // the post's own status refusal says it
        }
        if (lease.isWaitingForAccounts() || !orgSettings.contractsNeedAccountsApproval()) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(NOT_SUBMITTED_MESSAGE);
    }

    private static void requireUnposted(Lease lease) {
        if (lease.getStatus() != LeaseStatus.DRAFT && lease.getStatus() != LeaseStatus.PENDING_SIGNATURE) {
            throw new BusinessRuleViolationException(
                    "Only a contract that is not posted yet goes to accounts for approval; this one is "
                            + lease.getStatus() + ".",
                    NOT_UNPOSTED, Map.of("status", lease.getStatus().name()));
        }
    }

    /** The lease in the caller's organisation that the caller may read; "not found" otherwise. */
    private Lease readable(UUID leaseId) {
        UUID tenantId = TenantContextHolder.getTenantId();
        Lease lease = leases.findByIdScopedToTenant(leaseId)
                .filter(l -> tenantId == null || tenantId.equals(l.getTenantId()))
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        access.requireReadable(lease);
        return lease;
    }

    /** The same, row-locked for a move (NOWAIT: a post or another move holding it is a retry). */
    private Lease lock(UUID leaseId) {
        Lease lease;
        try {
            lease = leases.findByIdForUpdate(leaseId).orElseThrow(() -> new NotFoundException("Lease not found"));
        } catch (PessimisticLockingFailureException e) {
            throw new com.datagami.rentaxis.api.exception.RowLockedException(
                    "This contract is being changed by another request. Please try again.");
        }
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }
        access.requireReadable(lease);
        return lease;
    }

    private AccountsReviewView view(Lease lease) {
        return new AccountsReviewView(lease.getId(), lease.getStatus(), orgSettings.contractsNeedAccountsApproval(),
                lease.isWaitingForAccounts(),
                lease.getAccountsSubmittedAt(), name(lease.getAccountsSubmittedBy()),
                lease.getAccountsReturnedAt(), name(lease.getAccountsReturnedBy()), lease.getAccountsReturnReason(),
                returnedByTenant(lease),
                lease.getAccountsApprovedAt(), name(lease.getAccountsApprovedBy()),
                lease.getVersion());
    }

    /** The last return was the tenant rejecting the contract ({@link LeaseService#rejectLease}), not accounts. */
    private static boolean returnedByTenant(Lease lease) {
        return lease.getAccountsReturnedAt() != null && lease.getAccountsReturnedBy() != null
                && lease.getRenter() != null
                && lease.getAccountsReturnedBy().equals(lease.getRenter().getUserId());
    }

    private String name(UUID userId) {
        return userId == null ? null : users.findDisplayNameById(userId).orElse(null);
    }
}
