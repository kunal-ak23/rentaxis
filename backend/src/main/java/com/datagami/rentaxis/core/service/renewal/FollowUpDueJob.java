package com.datagami.rentaxis.core.service.renewal;

import com.datagami.rentaxis.core.email.EmailEventType;
import com.datagami.rentaxis.core.email.event.EmailEvent;
import com.datagami.rentaxis.core.email.event.payload.FollowUpDuePayload;
import com.datagami.rentaxis.core.notification.NotificationMessage;
import com.datagami.rentaxis.core.service.NotificationService;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.LeaseInteraction;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseInteractionRepository;
import com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The bell and e-mail for a renewal follow-up that has fallen due (7 Dec 2026 meeting).
 *
 * <p><b>When.</b> 08:15 Asia/Dubai daily, ShedLock-guarded so only one API replica runs it.</p>
 *
 * <p><b>Who.</b> The staff user who logged the interaction, if still an active user of the
 * organisation; otherwise the property's assigned property managers; otherwise the
 * organisation's tenant admins.</p>
 *
 * <p><b>Once.</b> A follow-up is announced when it is due (or overdue by at most
 * {@link #LOOKBACK_DAYS}) and {@code due_notified_at} is null; the marker is stamped in the
 * same transaction as the notification and the e-mail event, so a re-run finds nothing new.
 * Follow-ups already overdue and announced earlier appear in the digest as "overdue" lines
 * but never raise a second bell. A digest is sent only when something new was announced.</p>
 *
 * <p><b>Tenants.</b> The job runs outside a request, so the tenant filter is off: every query
 * names the organisation, and each organisation is handled in its own read-write transaction
 * (one failing organisation does not stop the others).</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class FollowUpDueJob {

    /** Overdue follow-ups older than this are not announced (and not listed). */
    static final int LOOKBACK_DAYS = 7;
    /** How far back an already-announced, still-open follow-up is listed as overdue. */
    static final int OVERDUE_LIST_DAYS = 30;
    private static final int NOTE_MAX = 160;

    private final LandlordOrgRepository orgRepository;
    private final LeaseInteractionRepository interactions;
    private final UserRepository userRepository;
    private final UserPropertyAssignmentRepository assignments;
    private final NotificationService notificationService;
    private final ApplicationEventPublisher events;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;

    @Value("${rentaxis.follow-up-reminders.enabled:true}")
    private boolean enabled = true;

    @Scheduled(cron = "${rentaxis.follow-up-reminders.cron:0 15 8 * * *}", zone = "${app.time-zone:Asia/Dubai}")
    @SchedulerLock(name = "follow-up-due", lockAtMostFor = "PT15M", lockAtLeastFor = "PT1M")
    public void runDaily() {
        if (!enabled) return;
        runFor(LocalDate.now(clock));
    }

    /** One pass for the given day, every organisation. Returns the number of follow-ups announced. */
    public int runFor(LocalDate today) {
        List<UUID> tenants = orgRepository.findAll().stream().map(LandlordOrg::getId).toList();
        int announced = 0;
        for (UUID tenantId : tenants) {
            try {
                Integer n = new TransactionTemplate(transactionManager).execute(s -> processTenant(tenantId, today));
                announced += n == null ? 0 : n;
            } catch (RuntimeException e) {
                log.error("Follow-up reminders failed for organisation {}; the others still run", tenantId, e);
            }
        }
        log.info("Follow-up reminders: {} follow-up(s) announced for {}", announced, today);
        return announced;
    }

    private int processTenant(UUID tenantId, LocalDate today) {
        List<LeaseInteraction> fresh = interactions.findNewlyDue(tenantId, today.minusDays(LOOKBACK_DAYS), today);
        if (fresh.isEmpty()) return 0;
        List<LeaseInteraction> overdue = interactions.findStillOverdue(tenantId,
                today.minusDays(OVERDUE_LIST_DAYS), today.minusDays(1));
        String tenantName = orgRepository.findById(tenantId).map(LandlordOrg::getName).orElse("");

        Map<UUID, List<FollowUpDuePayload.Item>> digests = new LinkedHashMap<>();
        Map<UUID, Integer> newCounts = new LinkedHashMap<>();
        Instant now = Instant.now(clock);
        for (LeaseInteraction i : fresh) {
            for (UUID userId : recipientsFor(tenantId, i)) {
                digests.computeIfAbsent(userId, k -> new ArrayList<>()).add(item(i, false));
                newCounts.merge(userId, 1, Integer::sum);
                notificationService.notifyInApp(tenantId, userId, "FOLLOW_UP_DUE", "Follow-up due",
                        "Follow-up due for unit " + i.getLease().getUnit().getUnitNumber() + ": " + note(i),
                        "LEASE", i.getLease().getId(),
                        NotificationMessage.of("FOLLOW_UP_DUE",
                                "unit", i.getLease().getUnit().getUnitNumber(),
                                "property", i.getLease().getUnit().getProperty().getNameEn(),
                                "date", i.getFollowUpDate().toString(),
                                "note", note(i)));
            }
            i.setDueNotifiedAt(now);
        }
        interactions.saveAll(fresh);

        for (LeaseInteraction i : overdue) {
            for (UUID userId : recipientsFor(tenantId, i)) {
                if (digests.containsKey(userId)) digests.get(userId).add(item(i, true));
            }
        }
        digests.forEach((userId, items) -> events.publishEvent(new EmailEvent(this,
                EmailEventType.FOLLOW_UP_DUE, tenantId,
                new FollowUpDuePayload(userId, tenantId, tenantName, today.toString(), items.size(), items),
                "FOLLOW_UP_DUE:" + tenantId + ":" + userId + ":" + today)));
        return fresh.size();
    }

    /** Creator if still an active staff user of this organisation; else its property's managers; else tenant admins. */
    private List<UUID> recipientsFor(UUID tenantId, LeaseInteraction i) {
        if (i.getCreatedBy() != null) {
            User u = userRepository.findById(i.getCreatedBy()).orElse(null);
            if (isActiveStaff(u, tenantId)) return List.of(u.getId());
        }
        UUID propertyId = i.getLease().getUnit().getProperty().getId();
        List<UUID> managers = assignments.findByPropertyId(propertyId).stream()
                .map(UserPropertyAssignment::getUserId)
                .map(id -> userRepository.findById(id).orElse(null))
                .filter(u -> isActiveStaff(u, tenantId) && u.getRole() == UserRole.PROPERTY_MANAGER)
                .map(User::getId).toList();
        if (!managers.isEmpty()) return managers;
        return userRepository.findActiveIdsInTenantByRoleOldestFirst(tenantId, UserRole.TENANT_ADMIN.name());
    }

    private static boolean isActiveStaff(User u, UUID tenantId) {
        return u != null && u.getStatus() == UserStatus.ACTIVE && tenantId.equals(u.getTenantId())
                && u.getRole() != UserRole.RENTER;
    }

    private static FollowUpDuePayload.Item item(LeaseInteraction i, boolean overdue) {
        var lease = i.getLease();
        String contract = lease.getContractNumber() == null ? "-" : "#" + lease.getContractNumber();
        return new FollowUpDuePayload.Item(lease.getId(), lease.getUnit().getUnitNumber(),
                lease.getUnit().getProperty().getNameEn(), contract, note(i), i.getFollowUpDate().toString(), overdue);
    }

    private static String note(LeaseInteraction i) {
        String s = i.getSummary() == null ? "" : i.getSummary().strip();
        return s.length() <= NOTE_MAX ? s : s.substring(0, NOTE_MAX - 1) + "…";
    }
}
