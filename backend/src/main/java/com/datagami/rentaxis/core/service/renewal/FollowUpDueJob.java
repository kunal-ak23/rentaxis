package com.datagami.rentaxis.core.service.renewal;

import com.datagami.rentaxis.core.email.EmailEventType;
import com.datagami.rentaxis.core.email.event.EmailEvent;
import com.datagami.rentaxis.core.email.event.payload.FollowUpDuePayload;
import com.datagami.rentaxis.core.notification.NotificationMessage;
import com.datagami.rentaxis.core.service.NotificationService;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.LeaseInteraction;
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
import java.util.Set;
import java.util.UUID;

/**
 * The bell and e-mail for a renewal follow-up that has fallen due (7 Dec 2026 meeting).
 *
 * <p><b>When.</b> 08:15 Asia/Dubai daily, ShedLock-guarded so only one API replica runs it.</p>
 *
 * <p><b>Who.</b> The staff user who logged the interaction, if still an active tenant admin or
 * property manager of the organisation (home tenant or membership); otherwise the property's
 * assigned property managers; otherwise the organisation's tenant admins.</p>
 *
 * <p><b>Once.</b> A follow-up is announced when it is due (or overdue by at most
 * {@link #LOOKBACK_DAYS}) and {@code due_notified_at} is null; the marker is stamped (a bulk
 * update of that column alone) in the same transaction as the notification and the e-mail
 * event, so a re-run finds nothing new.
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
    /**
     * Who may be told as the follow-up's creator: the staff roles that can open a lease's
     * interactions ({@code LeaseInteractionController}'s {@code @PreAuthorize}), less
     * SUPER_ADMIN, which belongs to no organisation.
     */
    private static final Set<UserRole> RECIPIENT_ROLES = Set.of(UserRole.TENANT_ADMIN, UserRole.PROPERTY_MANAGER);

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
        Instant now = Instant.now(clock);
        for (LeaseInteraction i : fresh) {
            String unit = i.getLease().getUnit().getUnitNumber();
            String note = note(i);
            for (UUID userId : recipientsFor(tenantId, i)) {
                digests.computeIfAbsent(userId, k -> new ArrayList<>()).add(item(i, false));
                notificationService.notifyInApp(tenantId, userId, "FOLLOW_UP_DUE", "Follow-up due",
                        "Follow-up due for unit " + unit + (note.isEmpty() ? "" : ": " + note),
                        "LEASE", i.getLease().getId(),
                        NotificationMessage.of("FOLLOW_UP_DUE",
                                "unit", unit,
                                "property", i.getLease().getUnit().getProperty().getNameEn(),
                                "date", i.getFollowUpDate().toString(),
                                // Left out when blank: the web then shows the sentence without it.
                                "note", note.isEmpty() ? null : note));
            }
        }
        // The marker is a bulk update of that one column, not a save of the entities read
        // above: a save would write back every column as read, overwriting a summary,
        // outcome or reschedule committed since. Each date group is matched on the date it
        // was read with, so a follow-up rescheduled meanwhile stays unannounced for its new
        // date. Same transaction as the bells and the e-mail event: a failure rolls back all.
        Map<LocalDate, List<UUID>> byDate = new LinkedHashMap<>();
        for (LeaseInteraction i : fresh) {
            byDate.computeIfAbsent(i.getFollowUpDate(), k -> new ArrayList<>()).add(i.getId());
        }
        byDate.forEach((date, ids) -> interactions.markDueNotified(tenantId, ids, date, now));

        for (LeaseInteraction i : overdue) {
            for (UUID userId : recipientsFor(tenantId, i)) {
                if (digests.containsKey(userId)) digests.get(userId).add(item(i, true));
            }
        }
        digests.forEach((userId, items) -> events.publishEvent(new EmailEvent(this,
                EmailEventType.FOLLOW_UP_DUE, tenantId,
                new FollowUpDuePayload(userId, tenantId, tenantName, today.toString(), items.size(),
                        singleLease(items), items),
                "FOLLOW_UP_DUE:" + tenantId + ":" + userId + ":" + today)));
        return fresh.size();
    }

    /**
     * Creator if still an active tenant admin or property manager of this organisation; else
     * its property's managers; else tenant admins.
     */
    private List<UUID> recipientsFor(UUID tenantId, LeaseInteraction i) {
        if (i.getCreatedBy() != null && isActiveStaff(i.getCreatedBy(), tenantId, RECIPIENT_ROLES)) {
            return List.of(i.getCreatedBy());
        }
        UUID propertyId = i.getLease().getUnit().getProperty().getId();
        List<UUID> managers = assignments.findByPropertyId(propertyId).stream()
                .map(UserPropertyAssignment::getUserId)
                .distinct()
                .filter(id -> isActiveStaff(id, tenantId, Set.of(UserRole.PROPERTY_MANAGER)))
                .toList();
        if (!managers.isEmpty()) return managers;
        return userRepository.findActiveIdsInTenantByRoleOldestFirst(tenantId, UserRole.TENANT_ADMIN.name());
    }

    /**
     * ACTIVE, of one of {@code roles}, and a member of {@code tenantId}: home tenant or a
     * {@code user_tenant_memberships} row ({@link UserRepository#findStaffCandidateInTenant},
     * native, tenant named explicitly). That query also admits a SUPER_ADMIN, which no
     * {@code roles} set here contains, so the platform team is never a recipient.
     */
    private boolean isActiveStaff(UUID userId, UUID tenantId, Set<UserRole> roles) {
        return userRepository.findStaffCandidateInTenant(userId, tenantId)
                .filter(c -> UserStatus.ACTIVE.name().equals(c.getStatus()))
                .filter(c -> roles.stream().anyMatch(r -> r.name().equals(c.getRole())))
                .isPresent();
    }

    /** The lease the digest is about when every line is on one lease (the e-mail then opens it). */
    private static UUID singleLease(List<FollowUpDuePayload.Item> items) {
        List<UUID> leases = items.stream().map(FollowUpDuePayload.Item::leaseId).distinct().toList();
        return leases.size() == 1 ? leases.get(0) : null;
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
