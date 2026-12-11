package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Client, 11 Dec 2026 (#3.1): Settings › Organisation › Contract defaults — the deposit
 * % of the annual rent and the admin fee a new contract (and a renewal) start with.
 * 5 and 1,500 until a Company Admin changes them; read by whoever drafts contracts;
 * one organisation's values never reach another's.
 */
class ContractDefaultsSettingsIT extends AbstractCallerIdentityIT {

    private static final String URI = "/api/v1/settings/org/contract-defaults";

    private User admin;
    private User manager;
    private User renter;
    private User otherAdmin;

    @BeforeEach
    void setUp() {
        UUID tenantId = newTenant("CDS");
        TenantContextHolder.setTenantId(tenantId);
        admin = user(tenantId, UserRole.TENANT_ADMIN, "x");
        manager = user(tenantId, UserRole.PROPERTY_MANAGER, "x");
        renter = user(tenantId, UserRole.RENTER, "x");
        UUID other = newTenant("CDS-OTHER");
        TenantContextHolder.setTenantId(other);
        otherAdmin = user(other, UserRole.TENANT_ADMIN, "x");
        TenantContextHolder.clear();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> read(User caller) {
        return asSelf(HttpMethod.GET, URI, caller).retrieve().body(Map.class);
    }

    private int write(User caller, Object depositPercent, Object adminFee) {
        java.util.Map<String, Object> body = new java.util.HashMap<>();
        body.put("depositPercent", depositPercent);
        body.put("adminFee", adminFee);
        return status(asSelf(HttpMethod.PUT, URI, caller).contentType(MediaType.APPLICATION_JSON).body(body));
    }

    /** Status and body of a refused save: the service's own message, not a database error. */
    private String refusal(User caller, Object depositPercent, Object adminFee) {
        java.util.Map<String, Object> body = new java.util.HashMap<>();
        body.put("depositPercent", depositPercent);
        body.put("adminFee", adminFee);
        return asSelf(HttpMethod.PUT, URI, caller).contentType(MediaType.APPLICATION_JSON).body(body)
                .exchange((req, res) -> res.getStatusCode().value() + " "
                        + new String(res.getBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String num(Object v) {
        return new java.math.BigDecimal(String.valueOf(v)).stripTrailingZeros().toPlainString();
    }

    @Test
    void fiveAndFifteenHundredUntilTheCompanyAdminChangesThem() {
        Map<String, Object> d = read(manager);
        assertThat(num(d.get("depositPercent"))).isEqualTo("5");
        assertThat(num(d.get("adminFee"))).isEqualTo("1500");

        assertThat(write(admin, 7.5, 2000)).isEqualTo(200);
        Map<String, Object> after = read(manager);
        assertThat(num(after.get("depositPercent"))).isEqualTo("7.5");
        assertThat(num(after.get("adminFee"))).isEqualTo("2000");
        // Saved again (the row exists now): updated, not a second row.
        assertThat(write(admin, 5, 1500)).isEqualTo(200);
        assertThat(num(read(admin).get("adminFee"))).isEqualTo("1500");
        assertThat(jdbc.queryForObject("select count(*) from org_settings where tenant_id = ?", Integer.class,
                admin.getTenantId())).isEqualTo(1);
    }

    @Test
    void anotherOrganisationKeepsItsOwn() {
        assertThat(write(admin, 10, 999)).isEqualTo(200);
        Map<String, Object> theirs = read(otherAdmin);
        assertThat(num(theirs.get("depositPercent"))).isEqualTo("5");
        assertThat(num(theirs.get("adminFee"))).isEqualTo("1500");
    }

    @Test
    void onlyTheCompanyAdminChangesThemAndTheRenterCannotReadThem() {
        assertThat(write(manager, 10, 999)).isEqualTo(403);
        assertThat(write(renter, 10, 999)).isEqualTo(403);
        assertThat(status(asSelf(HttpMethod.GET, URI, renter))).isEqualTo(403);
        assertThat(num(read(admin).get("depositPercent"))).isEqualTo("5");
    }

    @Test
    void moreThanTwoDecimalsIsRefusedRatherThanRounded() {
        assertThat(refusal(admin, 5.001, 1500)).startsWith("400").contains("two decimals");
        assertThat(refusal(admin, 5, 1500.001)).startsWith("400").contains("two decimals");
        assertThat(num(read(admin).get("depositPercent"))).isEqualTo("5");
    }

    @Test
    void outOfRangeValuesAreRefused() {
        // Each refusal carries the service's message (the table's CHECK is only a backstop).
        assertThat(refusal(admin, 100.01, 1500)).startsWith("400").contains("from 0 to 100");
        assertThat(refusal(admin, -1, 1500)).startsWith("400").contains("from 0 to 100");
        assertThat(refusal(admin, 5, -0.01)).startsWith("400").contains("0 or more");
        assertThat(write(admin, null, 1500)).isEqualTo(400);
        // The edges are allowed: 0 means no default line, 100 the whole year's rent.
        assertThat(write(admin, 0, 0)).isEqualTo(200);
        assertThat(write(admin, 100, 0)).isEqualTo(200);
        assertThat(num(read(admin).get("depositPercent"))).isEqualTo("100");
    }
}
