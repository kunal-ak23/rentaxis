package com.datagami.rentaxis.core.service.renewal;

import com.datagami.rentaxis.api.dto.UpdateInteractionRequest;
import com.datagami.rentaxis.core.service.LeaseInteractionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.TenantFeature;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** A follow-up falling due raises one bell per follow-up and one e-mail digest per user per day. */
@SpringBootTest
class FollowUpDueJobIT extends AbstractPostgresIT {

    @Autowired FollowUpDueJob job;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired com.datagami.rentaxis.core.service.TenantFeatureService features;
    @Autowired JdbcTemplate jdbc;
    @Autowired LeaseInteractionService interactionService;

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        SecurityContextHolder.clearContext();
    }

    record Org(UUID tenantId, UUID admin, UUID manager, UUID property, UUID lease) {}

    private Org org(String label) {
        LandlordOrg o = new LandlordOrg();
        o.setName("FU-" + label + "-" + UUID.randomUUID());
        UUID tenantId = orgRepo.save(o).getId();
        features.setEnabled(tenantId, TenantFeature.EMAIL_NOTIFICATIONS, true);
        UUID admin = user(tenantId, UserRole.TENANT_ADMIN, UserStatus.ACTIVE);
        UUID manager = user(tenantId, UserRole.PROPERTY_MANAGER, UserStatus.ACTIVE);
        UUID property = UUID.randomUUID(), unit = UUID.randomUUID(), renter = UUID.randomUUID(), lease = UUID.randomUUID();
        jdbc.update("INSERT INTO properties (id, tenant_id, name_en, emirate) VALUES (?,?,?,?)",
                property, tenantId, "P-" + label, "DUBAI");
        jdbc.update("INSERT INTO units (id, tenant_id, property_id, unit_number, type) VALUES (?,?,?,?,?)",
                unit, tenantId, property, "U-" + label, "STUDIO");
        jdbc.update("INSERT INTO renters (id, tenant_id, name_en) VALUES (?,?,?)", renter, tenantId, "R-" + label);
        jdbc.update("INSERT INTO leases (id, tenant_id, unit_id, renter_id, start_date, end_date, status,"
                        + " rent_amount, deposit_amount) VALUES (?,?,?,?,?,?,?,?,?)",
                lease, tenantId, unit, renter, LocalDate.of(2026, 1, 1), LocalDate.of(2027, 1, 31),
                "ACTIVE", new BigDecimal("1200.00"), new BigDecimal("0.00"));
        return new Org(tenantId, admin, manager, property, lease);
    }

    private UUID user(UUID tenantId, UserRole role, UserStatus status) {
        User u = new User();
        u.setName(role + " " + UUID.randomUUID());
        u.setEmail("fu+" + UUID.randomUUID() + "@example.invalid");
        u.setPasswordHash("x");
        u.setRole(role);
        u.setStatus(status);
        u.setTenantId(tenantId);
        return userRepo.saveAndFlush(u).getId();
    }

    private UUID interaction(Org o, UUID createdBy, LocalDate followUp, String outcome) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO lease_interactions (id, tenant_id, lease_id, type, direction, occurred_at, summary,"
                        + " outcome, follow_up_date, created_by) VALUES (?,?,?,?,?,?,?,?,?,?)",
                id, o.tenantId(), o.lease(), "CALL", "OUTBOUND", java.sql.Timestamp.from(Instant.now()),
                "Call back about renewal", outcome, followUp, createdBy);
        return id;
    }

    private int bells(UUID userId) {
        return jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = 'FOLLOW_UP_DUE'",
                Integer.class, userId);
    }

    private int mails(UUID userId) {
        return jdbc.queryForObject("SELECT count(*) FROM email_outbox WHERE recipient_user_id = ? AND event_type = 'FOLLOW_UP_DUE'",
                Integer.class, userId);
    }

    @Test
    void eachCreatorHearsOnlyOfTheirOwnOrganisationsFollowUpsAndASecondRunAddsNothing() {
        Org a = org("A"), b = org("B");
        interaction(a, a.manager(), TODAY, null);
        interaction(b, b.manager(), TODAY, null);

        job.runFor(TODAY);

        assertThat(bells(a.manager())).isEqualTo(1);
        assertThat(bells(b.manager())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT reference_id FROM notifications WHERE user_id = ? AND type = 'FOLLOW_UP_DUE'",
                UUID.class, a.manager())).isEqualTo(a.lease());
        assertThat(jdbc.queryForObject("SELECT reference_id FROM notifications WHERE user_id = ? AND type = 'FOLLOW_UP_DUE'",
                UUID.class, b.manager())).isEqualTo(b.lease());
        assertThat(mails(a.manager())).isEqualTo(1);
        assertThat(mails(b.manager())).isEqualTo(1);
        assertThat(bells(a.admin())).isZero();
        assertThat(bells(b.admin())).isZero();

        job.runFor(TODAY);

        assertThat(bells(a.manager())).isEqualTo(1);
        assertThat(bells(b.manager())).isEqualTo(1);
        assertThat(mails(a.manager())).isEqualTo(1);
        assertThat(mails(b.manager())).isEqualTo(1);
    }

    @Test
    void oneDigestPerUserListsEveryFollowUpAndOverdueOnesRideAlong() {
        Org a = org("D");
        interaction(a, a.manager(), TODAY, null);
        interaction(a, a.manager(), TODAY.minusDays(2), null);
        // Announced on an earlier day and still open: listed as overdue, no second bell.
        UUID old = interaction(a, a.manager(), TODAY.minusDays(3), null);
        jdbc.update("UPDATE lease_interactions SET due_notified_at = now() WHERE id = ?", old);

        job.runFor(TODAY);

        assertThat(bells(a.manager())).isEqualTo(2);
        assertThat(mails(a.manager())).isEqualTo(1);
        String body = jdbc.queryForObject("SELECT body_html FROM email_outbox WHERE recipient_user_id = ?",
                String.class, a.manager());
        assertThat(body).contains("U-D").contains("Call back about renewal").contains("(overdue)");
        assertThat(body).contains(TODAY.toString()).contains(TODAY.minusDays(3).toString());
    }

    @Test
    void withoutAnActiveCreatorTheAssignedManagerThenTheTenantAdminIsTold() {
        Org a = org("F");
        UUID gone = user(a.tenantId(), UserRole.PROPERTY_MANAGER, UserStatus.INACTIVE);
        interaction(a, gone, TODAY, null);
        // No assignment on the property: tenant admins.
        job.runFor(TODAY);
        assertThat(bells(a.admin())).isEqualTo(1);
        assertThat(bells(a.manager())).isZero();
        assertThat(bells(gone)).isZero();

        Org b = org("G");
        jdbc.update("INSERT INTO user_property_assignments (id, user_id, property_id) VALUES (?,?,?)",
                UUID.randomUUID(), b.manager(), b.property());
        interaction(b, null, TODAY, null);
        job.runFor(TODAY);
        assertThat(bells(b.manager())).isEqualTo(1);
        assertThat(bells(b.admin())).isZero();
    }

    @Test
    void stalePositiveAndFutureFollowUpsAreNotAnnouncedAndARescheduleIsAnnouncedAgain() {
        Org a = org("S");
        interaction(a, a.manager(), TODAY.minusDays(30), null);
        interaction(a, a.manager(), TODAY, "POSITIVE");
        interaction(a, a.manager(), TODAY.plusDays(1), null);
        job.runFor(TODAY);
        assertThat(bells(a.manager())).isZero();
        assertThat(mails(a.manager())).isZero();

        // The next day the future one falls due.
        job.runFor(TODAY.plusDays(1));
        assertThat(bells(a.manager())).isEqualTo(1);
    }

    @Test
    void aCreatorFromAnotherOrganisationIsNotToldAndThisOrganisationsAdminIs() {
        Org a = org("X"), b = org("Y");
        // B's property manager, with no membership of A, somehow named on A's follow-up.
        interaction(a, b.manager(), TODAY, null);

        job.runFor(TODAY);

        assertThat(bells(b.manager())).isZero();
        assertThat(mails(b.manager())).isZero();
        assertThat(bells(a.admin())).isEqualTo(1);
        assertThat(mails(a.admin())).isEqualTo(1);
    }

    @Test
    void aCreatorWhoIsAMemberOfThisOrganisationIsToldThoughTheirHomeIsAnother() {
        Org a = org("M"), b = org("N");
        jdbc.update("INSERT INTO user_tenant_memberships (user_id, tenant_id) VALUES (?,?)", b.manager(), a.tenantId());
        interaction(a, b.manager(), TODAY, null);

        job.runFor(TODAY);

        assertThat(bells(b.manager())).isEqualTo(1);
        assertThat(bells(a.admin())).isZero();
    }

    @Test
    void aCreatorWhoseRoleCannotOpenTheInteractionsFallsBackToTheAdmin() {
        Org a = org("R");
        UUID accountant = user(a.tenantId(), UserRole.ACCOUNTANT, UserStatus.ACTIVE);
        interaction(a, accountant, TODAY, null);

        job.runFor(TODAY);

        assertThat(bells(accountant)).isZero();
        assertThat(bells(a.admin())).isEqualTo(1);
    }

    @Test
    void aFollowUpRescheduledThroughTheServiceIsAnnouncedAgainOnItsNewDate() {
        Org a = org("Q");
        UUID id = interaction(a, a.manager(), TODAY, null);
        job.runFor(TODAY);
        assertThat(bells(a.manager())).isEqualTo(1);

        // The real reschedule path, as the tenant admin.
        TenantContextHolder.setTenantId(a.tenantId());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                a.admin().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_TENANT_ADMIN"))));
        interactionService.update(a.lease(), id, new UpdateInteractionRequest(null, null, TODAY.plusDays(3)));
        TenantContextHolder.clear();
        SecurityContextHolder.clearContext();
        assertThat(jdbc.queryForObject("SELECT due_notified_at FROM lease_interactions WHERE id = ?",
                java.sql.Timestamp.class, id)).isNull();

        job.runFor(TODAY.plusDays(1));
        assertThat(bells(a.manager())).isEqualTo(1);

        job.runFor(TODAY.plusDays(3));
        assertThat(bells(a.manager())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT due_notified_at FROM lease_interactions WHERE id = ?",
                java.sql.Timestamp.class, id)).isNotNull();
    }

    @Test
    void aSingleFollowUpDigestOpensItsContractAndABlankNoteLeavesNoDanglingColon() {
        Org a = org("C");
        UUID id = interaction(a, a.manager(), TODAY, null);
        jdbc.update("UPDATE lease_interactions SET summary = '' WHERE id = ?", id);

        job.runFor(TODAY);

        assertThat(jdbc.queryForObject("SELECT message FROM notifications WHERE user_id = ? AND type = 'FOLLOW_UP_DUE'",
                String.class, a.manager())).isEqualTo("Follow-up due for unit U-C");
        String body = jdbc.queryForObject("SELECT body_html FROM email_outbox WHERE recipient_user_id = ?",
                String.class, a.manager());
        assertThat(body).contains("/dashboard/leases/" + a.lease()).contains("Open contract");
        assertThat(jdbc.queryForObject("SELECT subject FROM email_outbox WHERE recipient_user_id = ?",
                String.class, a.manager())).contains("need attention").doesNotContain("today");
    }
}
