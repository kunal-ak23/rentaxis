package com.datagami.rentaxis.core.service.moveout;

import com.datagami.rentaxis.api.dto.lease.GiveNoticeRequest;
import com.datagami.rentaxis.api.dto.moveout.ClearanceDocumentDTO;
import com.datagami.rentaxis.api.dto.moveout.MoveOutCaseDTO;
import com.datagami.rentaxis.api.dto.moveout.MoveOutCaseRequest;
import com.datagami.rentaxis.api.dto.noc.NocBlockerDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.LeaseAttachmentService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.SettlementService;
import com.datagami.rentaxis.core.service.lease.HoldoverService;
import com.datagami.rentaxis.core.service.lease.LeaseClosureService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.ledger.ManualPostingDates;
import com.datagami.rentaxis.core.service.noc.NocEligibilityService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseAttachment;
import com.datagami.rentaxis.domain.entity.MoveOutCase;
import com.datagami.rentaxis.domain.entity.MoveOutSettings;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.ClearanceDocumentKind;
import com.datagami.rentaxis.domain.entity.enums.DeductionCategory;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus;
import com.datagami.rentaxis.domain.entity.enums.MoveOutKind;
import com.datagami.rentaxis.domain.entity.enums.MoveOutPenaltyBasis;
import com.datagami.rentaxis.domain.entity.enums.NoticeParty;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementRepository;
import com.datagami.rentaxis.domain.entity.LeaseSettlement;
import com.datagami.rentaxis.domain.entity.enums.SettlementStatus;
import com.datagami.rentaxis.domain.repository.MoveOutCaseRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The tenant vacating SOP (client SOP, Dec 2026): a move-out case per contract.
 *
 * <ol>
 *   <li><b>The notice.</b> The requester records how and when the tenant said they are
 *       leaving, and the day they ask to leave. On a running contract either kind (normal
 *       vacating or early termination) is also the contract's notice
 *       ({@code LeaseService.giveNotice}: ACTIVE → NOTICE_GIVEN, intended move-out = the
 *       requested date when it falls inside the term).</li>
 *   <li><b>The standard penalty</b> ({@link MoveOutPenaltyCalculator}): short notice on a
 *       normal vacating (fewer than the threshold's days before expiry) costs N days' rent at
 *       the per-day rate; an early termination costs option A or B months' rent plus the
 *       cheque pull-out fee per post-dated cheque handed back. The figures are the
 *       organisation's settings ({@link MoveOutSettingsService}), snapshotted on the case.</li>
 *   <li><b>A changed figure needs a reason.</b> Applying a penalty or pull-out charge other
 *       than the standard one, lower or higher, is refused without one; the reason is stored
 *       beside the standard figure and shown wherever the case is.</li>
 *   <li><b>Requester, then accounts.</b> The requester submits; someone else in a finance
 *       role approves or sends it back: not whoever recorded, last changed or submitted it. Approval puts the penalty and the pull-out charge on
 *       the contract's settlement as deduction lines ({@link SettlementService#placeMoveOutCharges});
 *       nothing is posted until the settlement is finalised, when the {@code STL} posts them
 *       through {@code PostingService} with the rest. While a case is open the settlement
 *       cannot be finalised and the NOC gate names it.</li>
 *   <li><b>Clearance documents</b> (DEWA, gas, inspection report, other) are uploaded to the
 *       case as contract files. Missing ones are a warning unless the organisation's settings
 *       make them a condition of approval.</li>
 * </ol>
 *
 * <p>Every read is {@code @Transactional(readOnly = true)} so the tenant filter is on, and
 * every query names the caller's organisation as well. A property manager reaches only the
 * contracts of buildings they manage ({@link LeaseAccessPolicy}).</p>
 */
@Service
@Slf4j
public class MoveOutCaseService {

    /** May draft, change, submit and cancel a case: the roles that manage a contract. */
    static final Set<String> REQUEST_ROLES = Set.of("SUPER_ADMIN", "TENANT_ADMIN", "ACCOUNTANT", "PROPERTY_MANAGER");
    /** May approve, send back or reopen a case: accounts. */
    static final Set<String> ACCOUNTS_ROLES = Set.of("SUPER_ADMIN", "TENANT_ADMIN", "ACCOUNTANT");

    /** A contract a tenant can be moving out of. ON_HOLD (an overstay) has the holdover's own move-out. */
    private static final Set<LeaseStatus> MOVABLE = EnumSet.of(
            LeaseStatus.ACTIVE, LeaseStatus.NOTICE_GIVEN, LeaseStatus.EXPIRED, LeaseStatus.TERMINATED);
    /** One of these per contract at a time (changeset 234's partial unique index). */
    private static final Set<MoveOutCaseStatus> LIVE = EnumSet.of(
            MoveOutCaseStatus.DRAFT, MoveOutCaseStatus.SUBMITTED, MoveOutCaseStatus.REJECTED, MoveOutCaseStatus.APPROVED);
    /** The documents the SOP names; OTHER is never required. */
    static final List<ClearanceDocumentKind> REQUIRED_DOCUMENTS = List.of(
            ClearanceDocumentKind.DEWA_CLEARANCE, ClearanceDocumentKind.GAS_CLEARANCE, ClearanceDocumentKind.INSPECTION_REPORT);

    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH);

    private final MoveOutCaseRepository cases;
    private final LeaseRepository leases;
    private final ChequeRepository cheques;
    private final LeaseAccessPolicy access;
    private final MoveOutSettingsService settings;
    private final HoldoverService holdover;
    private final LeaseService leaseService;
    private final SettlementService settlementService;
    private final LeaseClosureService closure;
    private final NocEligibilityService nocGate;
    private final LeaseAttachmentService attachments;
    private final ManualPostingDates businessDay;
    private final JdbcTemplate jdbc;

    @org.springframework.beans.factory.annotation.Autowired
    private LeaseSettlementRepository settlements;

    @PersistenceContext
    private EntityManager em;

    public MoveOutCaseService(MoveOutCaseRepository cases, LeaseRepository leases, ChequeRepository cheques,
                              LeaseAccessPolicy access, MoveOutSettingsService settings, HoldoverService holdover,
                              LeaseService leaseService, SettlementService settlementService,
                              LeaseClosureService closure, NocEligibilityService nocGate,
                              LeaseAttachmentService attachments, ManualPostingDates businessDay, JdbcTemplate jdbc) {
        this.cases = cases;
        this.leases = leases;
        this.cheques = cheques;
        this.access = access;
        this.settings = settings;
        this.holdover = holdover;
        this.leaseService = leaseService;
        this.settlementService = settlementService;
        this.closure = closure;
        this.nocGate = nocGate;
        this.attachments = attachments;
        this.businessDay = businessDay;
        this.jdbc = jdbc;
    }

    // ---------------------------------------------------------------- reads

    /** The contract's case: the live one, else the latest cancelled one; null when it never had one. */
    @Transactional(readOnly = true)
    public MoveOutCaseDTO current(UUID leaseId) {
        Lease lease = readableLease(leaseId);
        List<MoveOutCase> all = cases.findByLease(lease.getId(), tenantId());
        MoveOutCase pick = all.stream().filter(c -> LIVE.contains(c.getStatus())).findFirst()
                .orElse(all.isEmpty() ? null : all.get(0));
        return pick == null ? null : dto(pick);
    }

    @Transactional(readOnly = true)
    public MoveOutCaseDTO get(UUID id) {
        MoveOutCase c = cases.findScoped(id, tenantId()).orElseThrow(MoveOutCaseService::notFound);
        if (!access.canRead(c.getLease())) throw notFound();
        return dto(c);
    }

    /** The accounts' intake list: cases in these statuses the caller may read, oldest first. */
    @Transactional(readOnly = true)
    public List<MoveOutCaseDTO> list(Set<MoveOutCaseStatus> statuses) {
        Set<MoveOutCaseStatus> wanted = statuses == null || statuses.isEmpty() ? LIVE : statuses;
        return cases.findByStatusIn(tenantId(), wanted).stream()
                .filter(c -> access.canRead(c.getLease()))
                .map(this::dto).toList();
    }

    /** What a case with these answers would compute, with nothing written. */
    @Transactional(readOnly = true)
    public MoveOutCaseDTO preview(UUID leaseId, MoveOutCaseRequest body) {
        Lease lease = readableLease(leaseId);
        requireMovable(lease);
        MoveOutCase draft = new MoveOutCase();
        draft.setLease(lease);
        draft.setTenantId(lease.getTenantId());
        apply(draft, lease, body, false);
        return dto(draft);
    }

    // ---------------------------------------------------------------- steps

    /** The requester records the notice and the move-out request; nothing is posted. */
    @Transactional
    public MoveOutCaseDTO create(UUID leaseId, MoveOutCaseRequest body) {
        UUID user = requireUser();
        requireRole(REQUEST_ROLES, "record");
        Lease lease = lockedLease(leaseId);
        access.requireManageable(lease);
        requireMovable(lease);
        requireSettlementOpen(lease);
        List<MoveOutCase> live = cases.findByLeaseAndStatusIn(lease.getId(), tenantId(), LIVE);
        if (!live.isEmpty()) {
            throw new BusinessRuleViolationException("This contract already has a move-out case ("
                    + live.get(0).getStatus() + ").", "moveOut.alreadyOpen",
                    Map.of("status", live.get(0).getStatus().name()));
        }
        MoveOutCase c = new MoveOutCase();
        c.setTenantId(lease.getTenantId());
        c.setLease(lease);
        c.setStatus(MoveOutCaseStatus.DRAFT);
        apply(c, lease, body, true);
        c.setCreatedBy(user);
        c.setCreatedByName(nameOf(user));
        c.setCreatedAt(Instant.now());
        c.setLastEditedBy(user);
        c.setLastEditedByName(c.getCreatedByName());

        // SOP step 1: the notice is the contract's notice too, on a contract still running,
        // for either kind: an early termination is notice of leaving as much as a non-renewal.
        if (lease.getStatus() == LeaseStatus.ACTIVE) {
            LocalDate moveOut = c.getRequestedMoveOutDate();
            leaseService.giveNotice(lease.getId(), new GiveNoticeRequest(
                    "Move-out case: " + c.getKind() + " by " + c.getNoticeChannel(), c.getNoticeDate(),
                    NoticeParty.RENTER,
                    lease.getEndDate() != null && moveOut.isAfter(lease.getEndDate()) ? null : moveOut), user);
        }
        try {
            c = cases.saveAndFlush(c);
        } catch (DataIntegrityViolationException e) {
            if (!violates(e, "uq_move_out_cases_live")) throw e;
            throw new BusinessRuleViolationException("Another move-out case was recorded for this contract at the same"
                    + " moment. Refresh to see it.", "moveOut.alreadyOpen", Map.of());
        }
        recordEditor(c, user);
        log.info("Move-out case {} ({}) recorded on lease {} by {}", c.getId(), c.getKind(), leaseId, user);
        return dto(c);
    }

    /** The requester changes a case that accounts have not decided on (draft, or sent back). */
    @Transactional
    public MoveOutCaseDTO update(UUID id, MoveOutCaseRequest body) {
        UUID user = requireUser();
        requireRole(REQUEST_ROLES, "change");
        MoveOutCase c = locked(id);
        if (!c.getStatus().isEditable()) throw wrongState(c, "changed");
        apply(c, c.getLease(), body, true);
        c.setLastEditedBy(user);
        c.setLastEditedByName(nameOf(user));
        c = cases.saveAndFlush(c);
        recordEditor(c, user);
        return dto(c);
    }

    /** The requester's "finalise and submit": the case goes to accounts. */
    @Transactional
    public MoveOutCaseDTO submit(UUID id) {
        UUID user = requireUser();
        requireRole(REQUEST_ROLES, "submit");
        MoveOutCase c = locked(id);
        if (!c.getStatus().isEditable()) throw wrongState(c, "submitted");
        requireReasons(c);
        c.setStatus(MoveOutCaseStatus.SUBMITTED);
        c.setSubmittedBy(user);
        c.setSubmittedByName(nameOf(user));
        c.setSubmittedAt(Instant.now());
        return dto(cases.saveAndFlush(c));
    }

    /**
     * Accounts verify and approve: someone other than the submitter. The penalty and the
     * pull-out charge go onto the settlement; they post when it is finalised.
     */
    @Transactional
    public MoveOutCaseDTO approve(UUID id) {
        UUID user = requireUser();
        requireRole(ACCOUNTS_ROLES, "approve");
        MoveOutCase c = locked(id);
        if (c.getStatus() != MoveOutCaseStatus.SUBMITTED) throw wrongState(c, "approved");
        if (involved(c, user)) {
            throw new BusinessRuleViolationException("You recorded, changed or submitted this move-out case, so"
                    + " someone else in accounts must approve it.", "moveOut.approverIsRequester", Map.of());
        }
        requireReasons(c);
        requireFiguresCurrent(c);
        MoveOutSettings rules = settings.current();
        if (rules.isRequireClearanceDocuments()) {
            List<ClearanceDocumentKind> missing = missing(c);
            if (!missing.isEmpty()) {
                throw new BusinessRuleViolationException("Upload the clearance documents first: " + missing + ".",
                        "moveOut.documentsMissing", Map.of("missing", missing.stream().map(Enum::name).toList()));
            }
        }
        settlementService.placeMoveOutCharges(c.getLease(), c.getId(), charges(c));
        c.setStatus(MoveOutCaseStatus.APPROVED);
        c.setApprovedBy(user);
        c.setApprovedByName(nameOf(user));
        c.setApprovedAt(Instant.now());
        c.setRejectedBy(null);
        c.setRejectedByName(null);
        c.setRejectedAt(null);
        c.setRejectionReason(null);
        log.info("Move-out case {} approved by {}: penalty {}, pull-out {}", id, user, c.getAppliedPenalty(),
                c.getAppliedPullout());
        return dto(cases.saveAndFlush(c));
    }

    /** Accounts send a submitted case back to the requester, with a reason. */
    @Transactional
    public MoveOutCaseDTO reject(UUID id, String reason) {
        UUID user = requireUser();
        requireRole(ACCOUNTS_ROLES, "send back");
        if (reason == null || reason.isBlank()) {
            throw new BusinessRuleViolationException("Say why the case is sent back.", "moveOut.reasonRequired",
                    Map.of("field", "rejectionReason"));
        }
        MoveOutCase c = locked(id);
        if (c.getStatus() != MoveOutCaseStatus.SUBMITTED) throw wrongState(c, "sent back");
        if (user.equals(c.getSubmittedBy())) {
            throw new BusinessRuleViolationException("You submitted this move-out case, so someone else in accounts"
                    + " must send it back.", "moveOut.deciderIsSubmitter", Map.of());
        }
        c.setStatus(MoveOutCaseStatus.REJECTED);
        c.setRejectedBy(user);
        c.setRejectedByName(nameOf(user));
        c.setRejectedAt(Instant.now());
        c.setRejectionReason(reason.trim());
        return dto(cases.saveAndFlush(c));
    }

    /**
     * Accounts take an approved case back to draft: its lines come off the settlement, which
     * must still be a draft. The way to correct a figure after approval.
     */
    @Transactional
    public MoveOutCaseDTO reopen(UUID id) {
        requireUser();
        requireRole(ACCOUNTS_ROLES, "reopen");
        MoveOutCase c = locked(id);
        if (c.getStatus() != MoveOutCaseStatus.APPROVED) throw wrongState(c, "reopened");
        settlementService.removeMoveOutCharges(c.getLease(), c.getId());
        c.setStatus(MoveOutCaseStatus.DRAFT);
        c.setApprovedBy(null);
        c.setApprovedByName(null);
        c.setApprovedAt(null);
        c.setSubmittedBy(null);
        c.setSubmittedByName(null);
        c.setSubmittedAt(null);
        return dto(cases.saveAndFlush(c));
    }

    /**
     * Withdraws a case accounts have not approved, with a reason; the contract may have a new
     * one. A draft or sent-back case: the requester roles. A submitted case is waiting for
     * accounts, so only accounts may withdraw it, and not the person who submitted it: a
     * requester cannot lift the NOC block by pulling back what they sent.
     */
    @Transactional
    public MoveOutCaseDTO cancel(UUID id, String reason) {
        UUID user = requireUser();
        requireRole(REQUEST_ROLES, "cancel");
        if (reason == null || reason.isBlank()) {
            throw new BusinessRuleViolationException("Say why the case is cancelled.", "moveOut.reasonRequired",
                    Map.of("field", "cancelReason"));
        }
        MoveOutCase c = locked(id);
        if (!c.getStatus().isOpen()) throw wrongState(c, "cancelled");
        if (c.getStatus() == MoveOutCaseStatus.SUBMITTED) {
            requireRole(ACCOUNTS_ROLES, "withdraw a submitted");
            if (involved(c, user)) {
                throw new BusinessRuleViolationException("You recorded, changed or submitted this move-out case, so"
                        + " someone else in accounts must withdraw it.", "moveOut.deciderIsSubmitter", Map.of());
            }
        }
        c.setStatus(MoveOutCaseStatus.CANCELLED);
        c.setCancelledBy(user);
        c.setCancelledByName(nameOf(user));
        c.setCancelledAt(Instant.now());
        c.setCancelReason(reason.trim());
        return dto(cases.saveAndFlush(c));
    }

    /** A clearance document (DEWA, gas, inspection report, other), stored with the contract's files. */
    @Transactional
    public MoveOutCaseDTO uploadDocument(UUID id, ClearanceDocumentKind kind, String name, MultipartFile file)
            throws IOException {
        requireUser();
        requireRole(REQUEST_ROLES, "upload to");
        if (kind == null) throw new BusinessRuleViolationException("Choose which document this is.");
        if (file == null || file.isEmpty()) throw new BusinessRuleViolationException("Choose a file to upload.");
        MoveOutCase c = locked(id);
        if (c.getStatus() == MoveOutCaseStatus.CANCELLED) throw wrongState(c, "given documents");
        String docName = name == null || name.isBlank() ? kind.name() : name.trim();
        attachments.uploadClearance(c.getLease().getId(), c.getId(), kind, docName, file);
        return dto(c);
    }

    // ---------------------------------------------------------------- the figures

    /** Reads the answers onto the case and computes the standard figures from the contract and the settings. */
    private void apply(MoveOutCase c, Lease lease, MoveOutCaseRequest body, boolean enforceReasons) {
        if (body == null || body.kind() == null || body.noticeDate() == null || body.noticeChannel() == null
                || body.requestedMoveOutDate() == null) {
            throw new BusinessRuleViolationException("Enter the kind of move-out, the notice date, how notice was"
                    + " given and the requested move-out date.", "moveOut.incomplete", Map.of());
        }
        LocalDate notice = body.noticeDate();
        LocalDate moveOut = body.requestedMoveOutDate();
        LocalDate expiry = lease.getEndDate();
        if (expiry == null) throw new BusinessRuleViolationException("The contract has no end date.");
        if (businessDay.isAfterToday(notice)) {
            throw new BusinessRuleViolationException("The notice date cannot be in the future.",
                    "moveOut.noticeInFuture", Map.of());
        }
        LocalDate floor = lease.earliestEventDate();
        if (floor != null && notice.isBefore(floor)) {
            throw new BusinessRuleViolationException("The notice date cannot be before the contract ("
                    + DMY.format(floor) + ").", "moveOut.noticeBeforeContract", Map.of("date", DMY.format(floor)));
        }
        if (moveOut.isBefore(notice)) {
            throw new BusinessRuleViolationException("The requested move-out date cannot be before the notice date.",
                    "moveOut.moveOutBeforeNotice", Map.of());
        }
        if (body.kind() == MoveOutKind.NORMAL_VACATING && moveOut.isAfter(expiry)) {
            throw new BusinessRuleViolationException("A normal vacating moves out by the contract's end ("
                    + DMY.format(expiry) + ").", "moveOut.afterExpiry", Map.of("date", DMY.format(expiry)));
        }
        if (body.kind() == MoveOutKind.EARLY_TERMINATION && !moveOut.isBefore(expiry)) {
            throw new BusinessRuleViolationException("An early termination moves out before the contract's end ("
                    + DMY.format(expiry) + "); on or after it, record a normal vacating.",
                    "moveOut.notEarly", Map.of("date", DMY.format(expiry)));
        }

        MoveOutSettings rules = settings.current();
        Figures f = figures(lease, body.kind(), notice, moveOut, expiry, body.penaltyOption(), rules);
        HoldoverService.RentBasis basis = f.basis();
        BigDecimal dayRate = basis.dayRate();
        c.setRentBasis(basis.rent());
        c.setRentBasisFrom(basis.from());
        c.setRentBasisTo(basis.to());
        BigDecimal monthly = f.monthly();
        int pdcs = f.pdcs();
        BigDecimal fee = f.fee();
        MoveOutPenaltyCalculator.Standard std = f.std();

        c.setKind(body.kind());
        c.setNoticeDate(notice);
        c.setNoticeChannel(body.noticeChannel());
        c.setRequestedMoveOutDate(moveOut);
        c.setExpiryDate(expiry);
        c.setDaysNotified(std.daysNotified());
        c.setThresholdDays(body.kind() == MoveOutKind.NORMAL_VACATING ? rules.getNoticeThresholdDays() : null);
        c.setPenaltyDays(std.penaltyDays());
        c.setPenaltyMonths(std.penaltyMonths());
        c.setDayRate(dayRate);
        c.setMonthlyRent(monthly == null ? null : money(monthly));
        c.setPenaltyBasis(std.basis());
        c.setStandardPenalty(std.penalty());
        c.setPdcsReturned(pdcs);
        c.setPulloutFeeEach(body.kind() == MoveOutKind.EARLY_TERMINATION ? fee : BigDecimal.ZERO.setScale(2));
        c.setStandardPullout(std.pullout());

        BigDecimal penalty = body.appliedPenalty() == null ? std.penalty() : money(body.appliedPenalty());
        BigDecimal pullout = body.kind() != MoveOutKind.EARLY_TERMINATION ? BigDecimal.ZERO.setScale(2)
                : body.appliedPullout() == null ? std.pullout() : money(body.appliedPullout());
        if (penalty.signum() < 0 || pullout.signum() < 0) {
            throw new BusinessRuleViolationException("A penalty or charge cannot be negative.",
                    "moveOut.negative", Map.of());
        }
        c.setAppliedPenalty(penalty);
        c.setAppliedPullout(pullout);
        c.setPenaltyOverrideReason(penalty.compareTo(std.penalty()) == 0 ? null : trimToNull(body.penaltyOverrideReason()));
        c.setPulloutOverrideReason(pullout.compareTo(std.pullout()) == 0 ? null : trimToNull(body.pulloutOverrideReason()));
        c.setNotes(trimToNull(body.notes()));
        if (enforceReasons) requireReasons(c);
    }

    /**
     * SOP: if the adjusted penalty is lesser or greater than the standard, the system asks for
     * the reason. Asked on every save, again at submit and at approval.
     */
    private static void requireReasons(MoveOutCase c) {
        if (money(c.getAppliedPenalty()).compareTo(money(c.getStandardPenalty())) != 0
                && c.getPenaltyOverrideReason() == null) {
            throw new BusinessRuleViolationException("The penalty differs from the standard "
                    + fmt(c.getStandardPenalty()) + "; give the reason for the change.", "moveOut.reasonRequired",
                    Map.of("field", "penaltyOverrideReason", "standard", fmt(c.getStandardPenalty())));
        }
        if (money(c.getAppliedPullout()).compareTo(money(c.getStandardPullout())) != 0
                && c.getPulloutOverrideReason() == null) {
            throw new BusinessRuleViolationException("The cheque pull-out charge differs from the standard "
                    + fmt(c.getStandardPullout()) + "; give the reason for the change.", "moveOut.reasonRequired",
                    Map.of("field", "pulloutOverrideReason", "standard", fmt(c.getStandardPullout())));
        }
    }

    /**
     * The post-dated cheques an early termination hands back: the ones a termination on the
     * requested date returns (uncleared, dated after it), or, on a contract already terminated,
     * the ones its termination did return.
     */
    private int pdcsReturned(Lease lease, LocalDate moveOut) {
        List<Cheque> register = cheques.findByLease_IdOrderBySeqNoAsc(lease.getId());
        if (lease.getTerminatedOn() != null) {
            String marker = LeaseTerminationService.chequeReturnReason(lease.getTerminatedOn());
            return (int) register.stream().filter(ch -> ch.getMode() == ChequeMode.PDC
                    && ch.getStatus() == ChequeStatus.RETURNED && ch.getNotes() != null
                    && ch.getNotes().contains(marker)).count();
        }
        return (int) register.stream().filter(ch -> ch.getMode() == ChequeMode.PDC && ch.getStatus().isUncleared()
                && ch.getChequeDate() != null && ch.getChequeDate().isAfter(moveOut)).count();
    }

    /**
     * The standard figures again, at approval: the cheques handed back, the rent basis and the
     * organisation's settings may have moved since the case was saved. Approving an out-of-date
     * figure is refused; the requester opens the case and saves it again.
     */
    private void requireFiguresCurrent(MoveOutCase c) {
        // The case's own dates and the expiry it was saved against: a termination between save
        // and approval moves the contract's end date but is not a change of figures.
        Figures f = figures(c.getLease(), c.getKind(), c.getNoticeDate(), c.getRequestedMoveOutDate(),
                c.getExpiryDate(), c.getPenaltyBasis() == MoveOutPenaltyBasis.OPTION_B ? MoveOutPenaltyBasis.OPTION_B : null,
                settings.current());
        BigDecimal penalty = f.std().penalty();
        BigDecimal pullout = f.std().pullout();
        if (money(penalty).compareTo(money(c.getStandardPenalty())) != 0
                || money(pullout).compareTo(money(c.getStandardPullout())) != 0
                || f.pdcs() != c.getPdcsReturned()) {
            throw new BusinessRuleViolationException("The standard figures have changed since this case was saved"
                    + " (penalty " + fmt(c.getStandardPenalty()) + " now " + fmt(penalty)
                    + ", pull-out " + fmt(c.getStandardPullout()) + " now " + fmt(pullout)
                    + ", cheques returned " + c.getPdcsReturned() + " now " + f.pdcs()
                    + "). Open the case and save it again.", "moveOut.figuresChanged",
                    Map.of("penalty", fmt(penalty), "pullout", fmt(pullout), "pdcs", f.pdcs()));
        }
    }

    /** The standard figures for these answers, from the rent basis, the cheque register and the settings. */
    private record Figures(HoldoverService.RentBasis basis, BigDecimal monthly, int pdcs, BigDecimal fee,
                           MoveOutPenaltyCalculator.Standard std) { }

    private Figures figures(Lease lease, MoveOutKind kind, LocalDate notice, LocalDate moveOut, LocalDate expiry,
                            MoveOutPenaltyBasis option, MoveOutSettings rules) {
        // The per-day rule (rent ÷ the days of its line's window), on the rent line running on
        // the day that matters: a normal vacating's short notice is days of the rent running at
        // the contract's end; an early termination's months are the rent running on the requested
        // move-out date (on an escalating contract, not the final period's rate).
        // A month is that day rate × 365 ÷ 12.
        HoldoverService.RentBasis basis;
        if (kind == MoveOutKind.EARLY_TERMINATION) {
            basis = holdover.rentOn(lease, moveOut);
            if (basis == null) {
                throw new BusinessRuleViolationException("No rent line covers the requested move-out date ("
                        + DMY.format(moveOut) + "), so there is no monthly rent to work the early-termination"
                        + " penalty from.", "moveOut.noRentOnDate", Map.of("date", DMY.format(moveOut)));
            }
        } else {
            basis = holdover.rentOn(lease, lease.getEndDate());
            if (basis == null) {
                throw new BusinessRuleViolationException("No rent line covers the contract's last day ("
                        + DMY.format(lease.getEndDate()) + "), so there is no day rate to work the short-notice"
                        + " penalty from.", "moveOut.noRentOnDate", Map.of("date", DMY.format(lease.getEndDate())));
            }
        }
        BigDecimal monthly = MoveOutPenaltyCalculator.monthlyFromDayRate(basis.dayRate());
        int pdcs = kind == MoveOutKind.EARLY_TERMINATION ? pdcsReturned(lease, moveOut) : 0;
        BigDecimal fee = money(rules.getChequePulloutFee());
        MoveOutPenaltyCalculator.Standard std = MoveOutPenaltyCalculator.standard(kind, notice, moveOut, expiry,
                basis.dayRate(), monthly, option, rules.getNoticeThresholdDays(),
                rules.getShortNoticePenaltyDays(), rules.getOptionAMonths(), rules.getOptionBMonths(), fee, pdcs);
        return new Figures(basis, monthly, pdcs, fee, std);
    }

    /**
     * Maker-checker: whoever recorded the case, ever saved its answers, or submitted it. Every
     * save is kept in {@code move_out_case_editors}, so an earlier editor stays out even after
     * someone else re-saves the same figures.
     */
    private boolean involved(MoveOutCase c, UUID user) {
        return user.equals(c.getCreatedBy()) || user.equals(c.getLastEditedBy()) || user.equals(c.getSubmittedBy())
                || editorsOf(c).contains(user);
    }

    private void recordEditor(MoveOutCase c, UUID user) {
        jdbc.update("insert into move_out_case_editors (tenant_id, move_out_case_id, user_id) values (?, ?, ?)",
                c.getTenantId(), c.getId(), user);
    }

    /** Everyone who saved the case, oldest first, each once. */
    List<UUID> editorsOf(MoveOutCase c) {
        if (c.getId() == null) return List.of();
        return jdbc.queryForList("select user_id from move_out_case_editors where tenant_id = ? and move_out_case_id = ?"
                + " group by user_id order by min(edited_at)", UUID.class, tenantId(), c.getId());
    }

    /** No new case once the contract's settlement is final: nothing could reach it. */
    private void requireSettlementOpen(Lease lease) {
        LeaseSettlement s = settlements == null ? null : settlements.findByLeaseId(lease.getId()).orElse(null);
        if (s != null && tenantId().equals(s.getTenantId()) && s.getStatus() == SettlementStatus.FINALIZED) {
            throw new BusinessRuleViolationException("The contract's settlement is already finalised; a move-out case"
                    + " can no longer change it.", "moveOut.settled", Map.of());
        }
    }

    private static boolean violates(Throwable e, String constraint) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains(constraint)) return true;
        }
        return false;
    }

    /** The settlement lines approval places: the penalty, then the pull-out charge. */
    static List<SettlementService.MoveOutCharge> charges(MoveOutCase c) {
        List<SettlementService.MoveOutCharge> out = new ArrayList<>();
        if (money(c.getAppliedPenalty()).signum() > 0) {
            boolean early = c.getKind() == MoveOutKind.EARLY_TERMINATION;
            String what = early
                    ? "Early termination penalty: " + c.getPenaltyMonths() + " month" + (c.getPenaltyMonths() == null
                            || c.getPenaltyMonths() != 1 ? "s'" : "'s") + " rent (option "
                            + (c.getPenaltyBasis() == MoveOutPenaltyBasis.OPTION_B ? "B" : "A") + ")"
                    : "Short-notice penalty: " + c.getPenaltyDays() + " days' rent (notice " + c.getDaysNotified()
                            + " days before expiry)";
            out.add(new SettlementService.MoveOutCharge(
                    early ? DeductionCategory.EARLY_TERMINATION_FEE : DeductionCategory.NOTICE_PENALTY,
                    c.getAppliedPenalty(), what + changed(c.getStandardPenalty(), c.getAppliedPenalty(),
                            c.getPenaltyOverrideReason())));
        }
        if (money(c.getAppliedPullout()).signum() > 0) {
            out.add(new SettlementService.MoveOutCharge(DeductionCategory.CHEQUE_PULLBACK, c.getAppliedPullout(),
                    "Cheque pull-out: " + c.getPdcsReturned() + " post-dated cheque" + (c.getPdcsReturned() == 1 ? "" : "s")
                            + " returned × " + fmt(c.getPulloutFeeEach())
                            + changed(c.getStandardPullout(), c.getAppliedPullout(), c.getPulloutOverrideReason())));
        }
        return out;
    }

    private static String changed(BigDecimal standard, BigDecimal applied, String reason) {
        if (money(standard).compareTo(money(applied)) == 0) return "";
        return "; changed from standard " + fmt(standard) + ": " + reason;
    }

    private List<ClearanceDocumentKind> missing(MoveOutCase c) {
        if (c.getId() == null) return REQUIRED_DOCUMENTS;
        Set<ClearanceDocumentKind> present = EnumSet.noneOf(ClearanceDocumentKind.class);
        for (LeaseAttachment a : attachments.clearanceDocuments(c.getId())) {
            if (a.getClearanceKind() != null) present.add(a.getClearanceKind());
        }
        return REQUIRED_DOCUMENTS.stream().filter(k -> !present.contains(k)).toList();
    }

    // ---------------------------------------------------------------- the view

    MoveOutCaseDTO dto(MoveOutCase c) {
        Lease lease = c.getLease();
        Unit unit = lease.getUnit();
        Property property = unit != null ? unit.getProperty() : null;
        Renter renter = lease.getRenter();
        String contract = LeaseService.displayContractNumber(property != null ? property.getCode() : null,
                lease.getContractNumber());
        if (contract == null) contract = lease.getExternalContractRef();

        BigDecimal net = closure.receivableBalanceIfKnown(lease).map(MoveOutCaseService::money).orElse(null);
        List<Cheque> held = cheques.findByLease_IdOrderBySeqNoAsc(lease.getId()).stream()
                .filter(ch -> ch.getMode() == ChequeMode.PDC && ch.getStatus().isUncleared()).toList();
        BigDecimal heldAmount = money(held.stream().map(Cheque::getAmount).filter(a -> a != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        List<ClearanceDocumentDTO> docs = c.getId() == null ? List.of() : attachments.clearanceDocuments(c.getId())
                .stream().map(a -> new ClearanceDocumentDTO(a.getId(), a.getClearanceKind(), a.getName(),
                        a.getFileType(), a.getFileSize(), a.getUploadedAt())).toList();
        List<NocBlockerDTO> blockers = c.getId() == null ? List.of() : nocGate.evaluate(lease).blockers();
        MoveOutSettings rules = settings.current();

        return new MoveOutCaseDTO(c.getId(), lease.getId(), contract,
                property != null ? property.getId() : null, property != null ? property.getNameEn() : null,
                unit != null ? unit.getUnitNumber() : null,
                renter != null ? renter.getNameEn() : null, renter != null ? renter.getNameAr() : null,
                c.getKind(), c.getStatus() == null || c.getId() == null ? null : c.getStatus(),
                c.getNoticeDate(), c.getNoticeChannel(), c.getRequestedMoveOutDate(),
                lease.getStartDate(), c.getExpiryDate(),
                lease.getRentAmount() == null ? null : money(lease.getRentAmount()), c.getMonthlyRent(), c.getDayRate(),
                c.getRentBasis(), c.getRentBasisFrom(), c.getRentBasisTo(),
                c.getDaysNotified(), c.getThresholdDays(), c.getPenaltyDays(), c.getPenaltyMonths(),
                c.getPenaltyBasis(), money(c.getStandardPenalty()), money(c.getAppliedPenalty()),
                c.getPenaltyOverrideReason(),
                c.getPdcsReturned(), money(c.getPulloutFeeEach()), money(c.getStandardPullout()),
                money(c.getAppliedPullout()), c.getPulloutOverrideReason(),
                money(money(c.getAppliedPenalty()).add(money(c.getAppliedPullout()))), c.getNotes(),
                net, held.size(), heldAmount,
                docs, missing(c), rules.isRequireClearanceDocuments(), blockers,
                c.getCreatedBy(), c.getCreatedByName(), c.getCreatedAt(),
                c.getSubmittedBy(), c.getSubmittedByName(), c.getSubmittedAt(),
                c.getApprovedBy(), c.getApprovedByName(), c.getApprovedAt(),
                c.getRejectedBy(), c.getRejectedByName(), c.getRejectedAt(), c.getRejectionReason(),
                c.getLastEditedBy(), c.getLastEditedByName(), editorsOf(c),
                c.getCancelledBy(), c.getCancelledByName(), c.getCancelledAt(), c.getCancelReason());
    }

    // ---------------------------------------------------------------- plumbing

    private static void requireMovable(Lease lease) {
        if (!MOVABLE.contains(lease.getStatus())) {
            throw new BusinessRuleViolationException("A move-out case can be recorded on a running, expired or"
                    + " terminated contract; this one is " + lease.getStatus() + ".", "moveOut.wrongLeaseStatus",
                    Map.of("status", lease.getStatus().name()));
        }
    }

    private Lease readableLease(UUID leaseId) {
        Lease lease = leases.findByIdScopedToTenant(leaseId).orElseThrow(() -> new NotFoundException("Lease not found"));
        if (!tenantId().equals(lease.getTenantId())) throw new NotFoundException("Lease not found");
        access.requireReadable(lease);
        return lease;
    }

    private Lease lockedLease(UUID leaseId) {
        Lease lease = leases.findByIdForUpdate(leaseId).orElseThrow(() -> new NotFoundException("Lease not found"));
        em.refresh(lease);
        if (!tenantId().equals(lease.getTenantId())) throw new NotFoundException("Lease not found");
        return lease;
    }

    /** The case row locked and re-read, then its contract's row; a manager only on their buildings. */
    private MoveOutCase locked(UUID id) {
        UUID tenant = tenantId();
        MoveOutCase c = cases.findScoped(id, tenant).orElseThrow(MoveOutCaseService::notFound);
        em.refresh(c, LockModeType.PESSIMISTIC_WRITE);
        if (!tenant.equals(c.getTenantId())) throw notFound();
        Lease lease = lockedLease(c.getLease().getId());
        if (!access.canManage(lease)) throw notFound();
        return c;
    }

    private static BusinessRuleViolationException wrongState(MoveOutCase c, String step) {
        return new BusinessRuleViolationException("This move-out case is " + c.getStatus() + " and cannot be "
                + step + ".", "moveOut.wrongState", Map.of("status", c.getStatus().name(), "step", step));
    }

    private static NotFoundException notFound() {
        return new NotFoundException("Move-out case not found");
    }

    private static UUID tenantId() {
        UUID tenant = TenantContextHolder.getTenantId();
        if (tenant == null) throw new NotFoundException("Move-out case not found");
        return tenant;
    }

    private static UUID requireUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof String s) {
            try {
                return UUID.fromString(s);
            } catch (IllegalArgumentException ignored) {
                // fall through
            }
        }
        throw new AccessDeniedException("A move-out step needs a signed-in user.");
    }

    private static void requireRole(Set<String> allowed, String step) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean ok = auth != null && auth.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                .anyMatch(a -> a.startsWith("ROLE_") && allowed.contains(a.substring(5)));
        if (!ok) throw new AccessDeniedException("Your role cannot " + step + " a move-out case.");
    }

    private String nameOf(UUID user) {
        try {
            List<String> names = jdbc.queryForList("select name from users where id = ?", String.class, user);
            return names.isEmpty() ? null : names.get(0);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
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
