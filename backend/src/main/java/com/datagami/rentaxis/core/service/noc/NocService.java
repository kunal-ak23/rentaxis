package com.datagami.rentaxis.core.service.noc;

import com.datagami.rentaxis.api.dto.noc.CreateNocRequest;
import com.datagami.rentaxis.api.dto.noc.NocEligibilityDTO;
import com.datagami.rentaxis.api.dto.noc.NocRequestDTO;
import com.datagami.rentaxis.api.exception.AccessDeniedException;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.ContractGenerationService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.NocCertificatePdfService;
import com.datagami.rentaxis.core.service.NocSecurityLetterPdfService;
import com.datagami.rentaxis.core.service.ledger.EntryNumberService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseDocument;
import com.datagami.rentaxis.domain.entity.NocRequest;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.DocumentType;
import com.datagami.rentaxis.domain.entity.enums.NocReason;
import com.datagami.rentaxis.domain.entity.enums.NocStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.NocRequestRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * No Objection Certificates (final settlement brief, 4 Dec 2026): "On the NOC request
 * date, if the tenant balance is zero the system should allow generating the NOC,
 * otherwise it should alert (even pending PDCs should not release the NOC). Request ->
 * checker -> approval."
 *
 * <ul>
 *   <li><b>Three people.</b> Whoever requested cannot check; whoever checked cannot
 *       approve, and neither can the requester. A SUPER_ADMIN is held to the same rule.
 *       Requesting is open to the lease roles (a property manager only on the buildings
 *       they are assigned), checking to the finance roles, approving to the
 *       organisation's admins.</li>
 *   <li><b>The gate at every step.</b> {@link NocEligibilityService} is asked at request,
 *       at check and again at approval, under the contract's row lock: a cheque that
 *       bounces or a charge approved between check and approval stops the certificate.</li>
 *   <li><b>One live request per contract</b> (open or approved); a rejected one leaves the
 *       contract free to ask again. Changeset 201's partial unique index backs it up.</li>
 *   <li><b>Approval issues the certificate</b>: the next {@code NOC-yy/n} number of the
 *       organisation, the PDF from the template, stored as a lease document of type
 *       {@code NOC}. All in one transaction, so a failure leaves nothing issued.</li>
 *   <li><b>Revocation</b> withdraws an issued NOC (an admin, with a reason). The number stays
 *       used; the stored certificate becomes a {@code NOC_REVOKED} document, which the
 *       renter no longer sees; the contract may ask again.</li>
 *   <li><b>Locks</b>: every step on an existing request locks and re-reads the request row,
 *       then the contract's row, and only then reads the status it acts on.</li>
 * </ul>
 *
 * <p>Every read is {@code @Transactional(readOnly = true)}: the tenant filter is only on
 * inside a transaction, and every query names the caller's organisation as well.</p>
 */
@Service
@Slf4j
public class NocService {

    /** May ask for a NOC: the roles that manage a contract. */
    static final Set<String> REQUEST_ROLES = Set.of("SUPER_ADMIN", "TENANT_ADMIN", "ACCOUNTANT", "PROPERTY_MANAGER");
    /** May check a request: finance. */
    static final Set<String> CHECK_ROLES = Set.of("SUPER_ADMIN", "TENANT_ADMIN", "ACCOUNTANT");
    /** May approve (and so issue) a NOC: the organisation's admins. */
    static final Set<String> APPROVE_ROLES = Set.of("SUPER_ADMIN", "TENANT_ADMIN");

    private static final Set<NocStatus> LIVE = EnumSet.of(NocStatus.REQUESTED, NocStatus.CHECKED, NocStatus.APPROVED);
    static final String SERIES = "NOC";
    /** The security letter's counter: one row per organisation per month (period yyyymm). */
    public static final String LETTER_SERIES = "NOCLETTER";

    private final NocRequestRepository requests;
    private final LeaseRepository leases;
    private final LeaseAccessPolicy access;
    private final PropertyScope propertyScope;
    private final NocEligibilityService gate;
    private final EntryNumberService numbers;
    private final NocCertificatePdfService certificates;
    private final NocSecurityLetterPdfService securityLetters;
    private final ContractGenerationService documents;
    private final LandlordOrgRepository orgs;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    @PersistenceContext
    private EntityManager em;

    public NocService(NocRequestRepository requests, LeaseRepository leases, LeaseAccessPolicy access,
                      NocEligibilityService gate, EntryNumberService numbers, NocCertificatePdfService certificates,
                      ContractGenerationService documents, LandlordOrgRepository orgs, JdbcTemplate jdbc,
                      Clock clock, PropertyScope propertyScope, NocSecurityLetterPdfService securityLetters) {
        this.requests = requests;
        this.leases = leases;
        this.access = access;
        this.gate = gate;
        this.numbers = numbers;
        this.certificates = certificates;
        this.securityLetters = securityLetters;
        this.documents = documents;
        this.orgs = orgs;
        this.jdbc = jdbc;
        this.clock = clock;
        this.propertyScope = propertyScope;
    }

    // ---------------------------------------------------------------- reads

    /** What the contract page shows before anyone asks: the alert, or the way to request. */
    @Transactional(readOnly = true)
    public NocEligibilityDTO eligibility(UUID leaseId) {
        Lease lease = readableLease(leaseId);
        NocEligibilityService.Result result = gate.evaluate(lease);
        NocReason reason = gate.suggestedReason(lease);
        NocRequest current = live(lease).stream().findFirst().orElse(null);
        return new NocEligibilityDTO(leaseId, result.eligible(), result.blockers(), result.receivableBalance(),
                reason, gate.suggestedMoveOutDate(lease, reason), current == null ? null : dto(current));
    }

    /** Every request on the contract, newest first. */
    @Transactional(readOnly = true)
    public List<NocRequestDTO> forLease(UUID leaseId) {
        Lease lease = readableLease(leaseId);
        return requests.findByLease(lease.getId(), tenantId()).stream().map(this::dto).toList();
    }

    @Transactional(readOnly = true)
    public NocRequestDTO get(UUID id) {
        NocRequest request = requests.findScoped(id, tenantId()).orElseThrow(NocService::notFound);
        requireReadable(request.getLease());
        return dto(request);
    }

    /** The finance list: by state and property, newest first; a property manager sees their buildings only. */
    @Transactional(readOnly = true)
    public Page<NocRequestDTO> search(NocStatus status, UUID propertyId, int page, int size) {
        // A manager filtering by a building that is not theirs reads "not found", like every property id.
        if (propertyId != null) propertyScope.requireCanAccessProperty(propertyId);
        List<UUID> visible = access.visiblePropertyIds();
        boolean restricted = visible != null;
        List<UUID> scope = restricted && !visible.isEmpty() ? visible : List.of(new UUID(0L, 0L));
        boolean anyStatus = status == null;
        List<NocStatus> statuses = anyStatus ? List.of(NocStatus.values()) : List.of(status);
        return requests.search(tenantId(), anyStatus, statuses, propertyId, restricted, scope,
                        PageRequest.of(Math.max(0, page), Math.max(1, Math.min(size, 200))))
                .map(this::dto);
    }

    /** The issued certificate's bytes, read through the lease documents (and their access rule). */
    @Transactional(readOnly = true)
    public Certificate certificate(UUID id) {
        NocRequest request = requests.findScoped(id, tenantId()).orElseThrow(NocService::notFound);
        requireReadable(request.getLease());
        if (request.getStatus() != NocStatus.APPROVED || request.getDocumentId() == null) {
            throw new NotFoundException("This NOC has not been issued");
        }
        return new Certificate(documents.getDocumentContent(request.getDocumentId()),
                NocCertificatePdfService.fileName(request, request.getLease().getId()));
    }

    public record Certificate(byte[] pdf, String fileName) { }

    /**
     * The move-out letter to the security team, from an APPROVED request only (a rejected,
     * revoked or still-open one is a 409). Its {@code yyyy/mm/nnn} reference is assigned the
     * first time it is generated and kept on the request (with the day it was numbered). Numbering
     * locks the request row, so two downloads of one request cannot number it twice, and the counter row is locked, so
     * two requests cannot share a number (the unique index in changeset 213 is the backstop).
     * nnn restarts each month, per organisation.
     */
    @Transactional
    public Certificate securityLetter(UUID id) {
        UUID tenant = tenantId();
        NocRequest request = requests.findScoped(id, tenant).orElseThrow(NocService::notFound);
        requireReadable(request.getLease());
        requireLetterAllowed(request);
        if (request.getSecurityLetterRef() == null) {
            // First numbering: lock the row, then look again (someone may have numbered or revoked it meanwhile).
            em.refresh(request, LockModeType.PESSIMISTIC_WRITE);
            requireLetterAllowed(request);
            if (request.getSecurityLetterRef() == null) {
                LocalDate today = LocalDate.now(clock);
                long n = numbers.nextValueForPeriod(tenant, LETTER_SERIES, today.getYear() * 100 + today.getMonthValue());
                request.setSecurityLetterRef(String.format(Locale.ROOT, "%04d/%02d/%03d", today.getYear(), today.getMonthValue(), n));
                request.setSecurityLetterIssuedOn(today);
                request = requests.saveAndFlush(request);
                log.info("NOC {} security letter numbered {}", request.getNocNumber(), request.getSecurityLetterRef());
            }
        }
        Lease lease = request.getLease();
        LandlordOrg org = orgs.findById(lease.getTenantId()).orElse(null);
        return new Certificate(securityLetters.render(request, lease, org),
                NocSecurityLetterPdfService.fileName(request, lease.getId()));
    }

    private static void requireLetterAllowed(NocRequest request) {
        if (request.getStatus() != NocStatus.APPROVED) {
            throw new BusinessRuleViolationException("The security letter is only available for an approved NOC; this one is "
                    + request.getStatus() + ".", "noc.letterNotAvailable", Map.of("status", request.getStatus().name()));
        }
    }

    // ---------------------------------------------------------------- steps

    /** Step 1: ask for the contract's NOC. Refused, with the reasons, unless the gate is clear. */
    @Transactional
    public NocRequestDTO request(UUID leaseId, CreateNocRequest body) {
        UUID user = requireUser();
        requireRole(REQUEST_ROLES, "request");
        Lease lease = lockedLease(leaseId);
        access.requireManageable(lease);

        List<NocRequest> live = live(lease);
        if (!live.isEmpty()) {
            NocRequest existing = live.get(0);
            if (existing.getStatus() == NocStatus.APPROVED) {
                throw new BusinessRuleViolationException("A NOC has already been issued for this contract ("
                        + existing.getNocNumber() + ").", "noc.alreadyIssued",
                        Map.of("number", String.valueOf(existing.getNocNumber())));
            }
            throw new BusinessRuleViolationException("This contract already has a NOC request waiting for "
                    + (existing.getStatus() == NocStatus.REQUESTED ? "a check" : "approval") + ".",
                    "noc.alreadyOpen", Map.of("status", existing.getStatus().name()));
        }
        requireClear(lease, "requested");

        NocReason reason = body != null && body.reason() != null ? body.reason() : gate.suggestedReason(lease);
        LocalDate moveOut = body != null && body.moveOutDate() != null
                ? body.moveOutDate() : gate.suggestedMoveOutDate(lease, reason);
        NocRequest request = new NocRequest();
        request.setTenantId(lease.getTenantId());
        request.setLease(lease);
        request.setStatus(NocStatus.REQUESTED);
        request.setReason(reason);
        request.setMoveOutDate(moveOut);
        request.setNotes(trimToNull(body == null ? null : body.notes()));
        request.setRequestedBy(user);
        request.setRequestedByName(nameOf(user));
        request.setRequestedAt(Instant.now(clock));
        try {
            request = requests.saveAndFlush(request);
        } catch (DataIntegrityViolationException e) {
            throw new BusinessRuleViolationException("Another NOC request was made for this contract at the same "
                    + "moment. Refresh to see it.", "noc.alreadyOpen", Map.of());
        }
        log.info("NOC requested for lease {} ({}) by {}", leaseId, reason, user);
        return dto(request);
    }

    /** Step 2: a second person confirms the balance is clear. */
    @Transactional
    public NocRequestDTO check(UUID id, String note) {
        UUID user = requireUser();
        requireRole(CHECK_ROLES, "check");
        NocRequest request = lockedRequest(id);
        requireStatus(request, NocStatus.REQUESTED, "checked");
        if (user.equals(request.getRequestedBy())) {
            throw new BusinessRuleViolationException("You requested this NOC, so someone else must check it.",
                    "noc.checkerIsRequester", Map.of());
        }
        requireClear(request.getLease(), "checked");
        request.setStatus(NocStatus.CHECKED);
        request.setCheckedBy(user);
        request.setCheckedByName(nameOf(user));
        request.setCheckedAt(Instant.now(clock));
        request.setCheckNote(trimToNull(note));
        return dto(requests.saveAndFlush(request));
    }

    /**
     * Step 3: a third person approves; the certificate is numbered, rendered and stored as
     * a lease document. The gate is asked once more first.
     */
    @Transactional
    public NocRequestDTO approve(UUID id) {
        UUID user = requireUser();
        requireRole(APPROVE_ROLES, "approve");
        NocRequest request = lockedRequest(id);
        requireStatus(request, NocStatus.CHECKED, "approved");
        if (user.equals(request.getCheckedBy())) {
            throw new BusinessRuleViolationException("You checked this NOC, so someone else must approve it.",
                    "noc.approverIsChecker", Map.of());
        }
        if (user.equals(request.getRequestedBy())) {
            throw new BusinessRuleViolationException("You requested this NOC, so someone else must approve it.",
                    "noc.approverIsRequester", Map.of());
        }
        Lease lease = request.getLease();
        requireClear(lease, "approved");

        LocalDate today = LocalDate.now(clock);
        request.setStatus(NocStatus.APPROVED);
        request.setApprovedBy(user);
        request.setApprovedByName(nameOf(user));
        request.setApprovedAt(Instant.now(clock));
        request.setIssuedOn(today);
        request.setNocNumber(numbers.nextNumberForYear(lease.getTenantId(), SERIES, today.getYear()));

        LandlordOrg org = orgs.findById(lease.getTenantId()).orElse(null);
        byte[] pdf = certificates.render(request, lease, org);
        LeaseDocument doc = documents.storeLeaseDocument(lease, DocumentType.NOC,
                NocCertificatePdfService.fileName(request, lease.getId()), pdf);
        request.setDocumentId(doc.getId());
        NocRequest saved = requests.saveAndFlush(request);
        log.info("NOC {} issued for lease {} by {}", saved.getNocNumber(), lease.getId(), user);
        return dto(saved);
    }

    /**
     * Refuse the request at the step it is waiting on: a checker refuses a REQUESTED one,
     * an approver a CHECKED one. The reason is required and kept.
     */
    @Transactional
    public NocRequestDTO reject(UUID id, String reason) {
        UUID user = requireUser();
        String why = trimToNull(reason);
        if (why == null) {
            throw new BusinessRuleViolationException("Give a reason for rejecting the NOC request.",
                    "noc.reasonRequired", Map.of());
        }
        NocRequest request = lockedRequest(id);
        if (!request.getStatus().isOpen()) {
            throw wrongState(request, "rejected");
        }
        requireRole(request.getStatus() == NocStatus.REQUESTED ? CHECK_ROLES : APPROVE_ROLES, "reject");
        request.setRejectedStage(request.getStatus());
        request.setStatus(NocStatus.REJECTED);
        request.setRejectedBy(user);
        request.setRejectedByName(nameOf(user));
        request.setRejectedAt(Instant.now(clock));
        request.setRejectionReason(why);
        return dto(requests.saveAndFlush(request));
    }

    /**
     * Withdraw an issued NOC: the organisation's admins, with a reason. The number is
     * never reissued; the certificate stays on file as {@code NOC_REVOKED} (out of the
     * renter's documents); the contract may ask for a NOC again.
     */
    @Transactional
    public NocRequestDTO revoke(UUID id, String reason) {
        UUID user = requireUser();
        requireRole(APPROVE_ROLES, "revoke");
        String why = trimToNull(reason);
        if (why == null) {
            throw new BusinessRuleViolationException("Give a reason for revoking the NOC.",
                    "noc.reasonRequired", Map.of());
        }
        NocRequest request = lockedRequest(id);
        requireStatus(request, NocStatus.APPROVED, "revoked");
        request.setStatus(NocStatus.REVOKED);
        request.setRevokedBy(user);
        request.setRevokedByName(nameOf(user));
        request.setRevokedAt(Instant.now(clock));
        request.setRevocationReason(why);
        if (request.getDocumentId() != null) {
            documents.markNocRevoked(request.getDocumentId(), request.getLease().getId());
        }
        NocRequest saved = requests.saveAndFlush(request);
        log.info("NOC {} revoked for lease {} by {}", saved.getNocNumber(), saved.getLease().getId(), user);
        return dto(saved);
    }

    // ---------------------------------------------------------------- helpers

    private void requireClear(Lease lease, String step) {
        NocEligibilityService.Result result = gate.evaluate(lease);
        if (!result.eligible()) {
            throw new BusinessRuleViolationException("The NOC cannot be " + step + ": " + result.summary() + ".",
                    "noc.blocked", Map.of("step", step, "blockers", result.blockers()));
        }
    }

    private Lease readableLease(UUID leaseId) {
        Lease lease = leases.findByIdScopedToTenant(leaseId).orElseThrow(() -> new NotFoundException("Lease not found"));
        if (!tenantId().equals(lease.getTenantId())) throw new NotFoundException("Lease not found");
        access.requireReadable(lease);
        return lease;
    }

    private void requireReadable(Lease lease) {
        if (lease == null || !tenantId().equals(lease.getTenantId())) throw notFound();
        if (!access.canRead(lease)) throw notFound();
    }

    /**
     * The contract under its row lock, re-read: the gate and the step are one decision.
     * The refresh matters when the session already holds the lease: a locking query
     * hands back the cached copy, not the row it just locked.
     */
    private Lease lockedLease(UUID leaseId) {
        Lease lease = leases.findByIdForUpdate(leaseId).orElseThrow(() -> new NotFoundException("Lease not found"));
        em.refresh(lease);
        if (!tenantId().equals(lease.getTenantId())) throw new NotFoundException("Lease not found");
        return lease;
    }

    /**
     * The request row locked and re-read, then its contract's row (the order every step on
     * an existing request takes). Scoped to the organisation before anything is locked.
     * The caller checks the status only after this returns, so two people acting at once
     * cannot both see REQUESTED.
     */
    private NocRequest lockedRequest(UUID id) {
        UUID tenant = tenantId();
        NocRequest request = requests.findScoped(id, tenant).orElseThrow(NocService::notFound);
        em.refresh(request, LockModeType.PESSIMISTIC_WRITE);
        if (!tenant.equals(request.getTenantId())) throw notFound();
        Lease lease = lockedLease(request.getLease().getId());
        if (!access.canManage(lease)) throw notFound();
        return request;
    }

    private List<NocRequest> live(Lease lease) {
        return requests.findByLeaseAndStatusIn(lease.getId(), tenantId(), LIVE);
    }

    private static void requireStatus(NocRequest request, NocStatus expected, String step) {
        if (request.getStatus() != expected) throw wrongState(request, step);
    }

    private static BusinessRuleViolationException wrongState(NocRequest request, String step) {
        return new BusinessRuleViolationException("This NOC request is " + request.getStatus()
                + " and cannot be " + step + ".", "noc.wrongState",
                Map.of("status", request.getStatus().name(), "step", step));
    }

    private static NotFoundException notFound() {
        return new NotFoundException("NOC request not found");
    }

    private static UUID tenantId() {
        UUID tenant = TenantContextHolder.getTenantId();
        if (tenant == null) throw new NotFoundException("NOC request not found");
        return tenant;
    }

    /** The signed-in user's id: every step is somebody's, or the maker-checker rule means nothing. */
    private static UUID requireUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof String s) {
            try {
                return UUID.fromString(s);
            } catch (IllegalArgumentException ignored) {
                // fall through
            }
        }
        throw new AccessDeniedException("A NOC step needs a signed-in user.");
    }

    private static void requireRole(Set<String> allowed, String step) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean ok = auth != null && auth.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                .anyMatch(a -> a.startsWith("ROLE_") && allowed.contains(a.substring(5)));
        if (!ok) throw new AccessDeniedException("Your role cannot " + step + " a NOC.");
    }

    /** The acting user's own name, for the trail (a platform admin has no organisation row to filter by). */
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

    NocRequestDTO dto(NocRequest n) {
        Lease lease = n.getLease();
        Unit unit = lease.getUnit();
        Property property = unit != null ? unit.getProperty() : null;
        Renter renter = lease.getRenter();
        String contract = LeaseService.displayContractNumber(property != null ? property.getCode() : null,
                lease.getContractNumber());
        if (contract == null) contract = lease.getExternalContractRef();
        return new NocRequestDTO(n.getId(), lease.getId(), contract,
                renter != null ? renter.getNameEn() : null, renter != null ? renter.getNameAr() : null,
                property != null ? property.getId() : null, property != null ? property.getNameEn() : null,
                unit != null ? unit.getUnitNumber() : null,
                n.getStatus(), n.getReason(), n.getMoveOutDate(), n.getNotes(),
                n.getRequestedBy(), n.getRequestedByName(), n.getRequestedAt(),
                n.getCheckedBy(), n.getCheckedByName(), n.getCheckedAt(), n.getCheckNote(),
                n.getApprovedBy(), n.getApprovedByName(), n.getApprovedAt(),
                n.getRejectedBy(), n.getRejectedByName(), n.getRejectedAt(), n.getRejectedStage(),
                n.getRejectionReason(), n.getNocNumber(), n.getIssuedOn(), n.getDocumentId(),
                n.getRevokedBy(), n.getRevokedByName(), n.getRevokedAt(), n.getRevocationReason());
    }
}
