package com.datagami.rentaxis.core.service.cheque;

import com.datagami.rentaxis.api.dto.cheque.ChequeFollowUpDTO;
import com.datagami.rentaxis.api.dto.cheque.ChequeReceivedBackDTO;
import com.datagami.rentaxis.api.dto.cheque.SetChequeReceivedBackRequest;
import com.datagami.rentaxis.api.dto.cheque.SetChequeFollowUpRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.ChequeFollowUp;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.repository.ChequeFollowUpRepository;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A returned cheque's follow-up status (changeset 231, client meeting 16 Dec 2026): staff record where the chase
 * stands (pending follow-up, in progress, promise to pay, legal notice, legal case, resolved). The cheque keeps the
 * current status with who set it and when; every change is also appended to {@code cheque_follow_ups}.
 *
 * <p>Only a cheque that has bounced (a bounce day, or an imported return) takes a status, whatever became of it
 * since. The caller must be able to manage the cheque's contract ({@link LeaseAccessPolicy#requireManageable}): a
 * property manager only in their own buildings; another organisation's cheque is not found.</p>
 */
@Service
@RequiredArgsConstructor
public class ChequeFollowUpService {

    private final ChequeRepository cheques;
    private final ChequeFollowUpRepository followUps;
    private final UserRepository users;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final Clock clock;

    @Transactional
    public ChequeFollowUpDTO set(UUID chequeId, SetChequeFollowUpRequest request) {
        Cheque cheque = cheques.findByIdForUpdate(chequeId).orElseThrow(() -> new NotFoundException("Cheque not found"));
        requireReachable(cheque);
        if (cheque.getBouncedAt() == null && cheque.getImportedBouncedOn() == null) {
            throw new BusinessRuleViolationException("Only a returned cheque has a follow-up status.");
        }
        String note = request == null || request.note() == null || request.note().isBlank() ? null : request.note().strip();
        var status = request == null ? null : request.status();
        UUID by = callerIdOrNull();
        String byName = by == null ? null : users.findDisplayNameById(by).orElse(null);
        Instant now = Instant.now();
        cheque.setFollowUpStatus(status);
        cheque.setFollowUpAt(now);
        cheque.setFollowUpBy(by);
        cheque.setFollowUpByName(byName);
        ChequeFollowUp row = new ChequeFollowUp();
        row.setTenantId(cheque.getTenantId());
        row.setChequeId(cheque.getId());
        row.setStatus(status);
        row.setNote(note);
        row.setSetBy(by);
        row.setSetByName(byName);
        row.setSetAt(now);
        return dto(followUps.save(row));
    }

    /**
     * Changeset 235: the day the returned cheque physically came back from the bank, or null to clear it; who set it
     * and when are kept on the row. Only a returned instrument takes one: BOUNCED, or REPLACED after it bounced (a
     * cheque swapped before it was banked never came back from a bank). Never after today (Asia/Dubai) and never
     * before the bounce day.
     */
    @Transactional
    public ChequeReceivedBackDTO setReceivedBack(UUID chequeId, SetChequeReceivedBackRequest request) {
        Cheque cheque = cheques.findByIdForUpdate(chequeId).orElseThrow(() -> new NotFoundException("Cheque not found"));
        requireReachable(cheque);
        LocalDate bounced = cheque.getBouncedAt() != null ? cheque.getBouncedAt() : cheque.getImportedBouncedOn();
        boolean returned = cheque.getStatus() == ChequeStatus.BOUNCED || cheque.getStatus() == ChequeStatus.REPLACED;
        if (!returned || bounced == null) {
            throw new BusinessRuleViolationException("Only a returned cheque is received back from the bank.",
                    "cheque.receivedBackNotReturned", Map.of());
        }
        LocalDate date = request == null ? null : request.date();
        if (date != null) {
            LocalDate today = LocalDate.now(clock);
            if (date.isAfter(today)) {
                throw new BusinessRuleViolationException("The cheque cannot have come back on " + date
                        + ", after today.", "cheque.receivedBackInFuture", Map.of("date", date.toString()));
            }
            if (date.isBefore(bounced)) {
                throw new BusinessRuleViolationException("The cheque bounced on " + bounced
                        + "; it cannot have come back from the bank on " + date + ", before that.",
                        "cheque.receivedBackBeforeBounce", Map.of("date", date.toString(), "bounced", bounced.toString()));
            }
        }
        UUID by = callerIdOrNull();
        cheque.setReceivedBackOn(date);
        cheque.setReceivedBackAt(Instant.now(clock));
        cheque.setReceivedBackBy(by);
        cheque.setReceivedBackByName(by == null ? null : users.findDisplayNameById(by).orElse(null));
        cheques.save(cheque);
        return new ChequeReceivedBackDTO(cheque.getId(), cheque.getReceivedBackOn(), cheque.getReceivedBackAt(),
                cheque.getReceivedBackByName());
    }

    /** The cheque's follow-up history, latest first. */
    @Transactional(readOnly = true)
    public List<ChequeFollowUpDTO> history(UUID chequeId) {
        Cheque cheque = cheques.findById(chequeId).orElseThrow(() -> new NotFoundException("Cheque not found"));
        requireReachable(cheque);
        return followUps.findByChequeIdOrderBySetAtDescIdDesc(chequeId).stream()
                .filter(f -> Objects.equals(f.getTenantId(), cheque.getTenantId()))
                .map(ChequeFollowUpService::dto).toList();
    }

    private void requireReachable(Cheque cheque) {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId != null && !tenantId.equals(cheque.getTenantId())) {
            throw new NotFoundException("Cheque not found");
        }
        if (cheque.getLease() == null) {
            throw new NotFoundException("Cheque not found");
        }
        leaseAccessPolicy.requireManageable(cheque.getLease());
    }

    private static ChequeFollowUpDTO dto(ChequeFollowUp f) {
        return new ChequeFollowUpDTO(f.getId(), f.getChequeId(), f.getStatus(), f.getNote(), f.getSetBy(),
                f.getSetByName(), f.getSetAt());
    }

    private static UUID callerIdOrNull() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        try {
            return auth == null ? null : UUID.fromString(auth.getName());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
