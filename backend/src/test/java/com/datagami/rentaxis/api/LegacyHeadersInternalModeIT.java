package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.security.ApiSecurityFilter;
import com.datagami.rentaxis.core.service.UserService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The header-trust P0, closed: production runs {@code app.auth.legacy-headers=internal}.
 * The legacy X-User-* headers are the web server's alone, proven by
 * {@code X-Internal-Auth}; a direct caller (old mobile build, script, attacker who
 * knows a user's id and tenant id) needs a valid bearer token or gets 401
 * {@code LEGACY_DENIED}.
 *
 * <p>Every request here goes over real HTTP into the full filter chain against
 * real rows. The forged requests name real users, exactly what the E2E probe on
 * main did (a real X-User-Id, TENANT_ADMIN and org A with no token: 200).
 */
@TestPropertySource(properties = {
        "app.auth.legacy-headers=internal",
        "app.auth.internal-proxy-secret=" + LegacyHeadersInternalModeIT.PROXY_SECRET,
})
class LegacyHeadersInternalModeIT extends AbstractCallerIdentityIT {

    static final String PROXY_SECRET = "legacy-headers-internal-mode-it-proxy-secret";
    private static final String PASSWORD = "internal-mode-it-password-1";

    @Autowired PasswordEncoder passwordEncoder;
    @Autowired UserService userService;
    @Autowired RenterRepository renterRepo;

    private UUID orgA;
    private UUID orgB;
    private User admin;
    private User renter;
    private User superAdmin;

    @BeforeEach
    void setUp() {
        orgA = newTenant("INTERNAL-A");
        orgB = newTenant("INTERNAL-B");
        admin = stored(orgA, UserRole.TENANT_ADMIN);
        renter = stored(orgA, UserRole.RENTER);
        // The renter's profile, so the renter endpoints answer 200 rather than
        // "no renter profile linked" (404).
        TenantContextHolder.setTenantId(orgA);
        try {
            Renter profile = new Renter();
            profile.setUserId(renter.getId());
            profile.setNameEn("Internal Mode Renter");
            profile.setTenantId(orgA);
            renterRepo.save(profile);
        } finally {
            TenantContextHolder.clear();
        }
        superAdmin = stored(null, UserRole.SUPER_ADMIN);
    }

    private User stored(UUID tenantId, UserRole role) {
        if (tenantId != null) TenantContextHolder.setTenantId(tenantId);
        try {
            User u = user(tenantId, role, passwordEncoder.encode(PASSWORD));
            if (tenantId != null && role != UserRole.RENTER) {
                userService.addTenantMembership(u.getId(), tenantId);
            }
            return u;
        } finally {
            TenantContextHolder.clear();
        }
    }

    /** What web/src/lib/session/backendIdentity.ts sends, minus (or plus) the proxy proof. */
    private RestClient.RequestHeadersSpec<?> legacy(String uri, User u, String role, UUID tenant,
            String internalAuth) {
        RestClient.RequestHeadersSpec<?> spec = client().get().uri(uri)
                .header("X-User-Id", u.getId().toString())
                .header("X-User-Role", role);
        if (tenant != null) {
            spec = spec.header("X-Tenant-Id", tenant.toString())
                    .header("X-User-Tenant-Id", tenant.toString());
        }
        if (internalAuth != null) {
            spec = spec.header("X-Internal-Auth", internalAuth);
        }
        return spec;
    }

    private static ResponseEntity<String> send(RestClient.RequestHeadersSpec<?> spec) {
        return spec.retrieve().onStatus(s -> true, (req, resp) -> { }).toEntity(String.class);
    }

    private static String reason(ResponseEntity<?> res) {
        return res.getHeaders().getFirst(ApiSecurityFilter.AUTH_REASON_HEADER);
    }

    private String login(User u) {
        @SuppressWarnings("rawtypes")
        Map body = client().post().uri("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("email", u.getEmail(), "password", PASSWORD))
                .retrieve().body(Map.class);
        String token = (String) body.get("token");
        assertThat(token).as("login must issue a token: internal mode requires the token secret").isNotBlank();
        return token;
    }

    // ------------------------------------------------------------------
    // The hole.
    // ------------------------------------------------------------------

    @Test
    void forgedRealUserHeadersWithoutATokenAre401() {
        for (String uri : new String[] {"/api/v1/properties", "/api/admin/users", "/api/v1/leases"}) {
            ResponseEntity<String> res = send(legacy(uri, admin, "TENANT_ADMIN", orgA, null));
            assertThat(res.getStatusCode().value()).as(uri).isEqualTo(401);
            assertThat(reason(res)).as(uri).isEqualTo("LEGACY_DENIED");
        }
        ResponseEntity<String> asRenter = send(legacy("/api/v1/leases/my-leases", renter, "RENTER", orgA, null));
        assertThat(asRenter.getStatusCode().value()).isEqualTo(401);
        assertThat(reason(asRenter)).isEqualTo("LEGACY_DENIED");
    }

    @Test
    void theSameHeadersWithTheWebServersProofAre200() {
        assertThat(send(legacy("/api/v1/properties", admin, "TENANT_ADMIN", orgA, PROXY_SECRET))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(send(legacy("/api/admin/users", admin, "TENANT_ADMIN", orgA, PROXY_SECRET))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(send(legacy("/api/v1/leases/my-leases", renter, "RENTER", orgA, PROXY_SECRET))
                .getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void aWrongOrEmptyProofIs401() {
        for (String wrong : new String[] {"not-the-secret", PROXY_SECRET + "x", PROXY_SECRET.substring(1), ""}) {
            ResponseEntity<String> res = send(legacy("/api/v1/properties", admin, "TENANT_ADMIN", orgA, wrong));
            assertThat(res.getStatusCode().value()).as("X-Internal-Auth '%s'", wrong).isEqualTo(401);
            assertThat(reason(res)).isEqualTo("LEGACY_DENIED");
        }
    }

    @Test
    void theWebServersProofStillDoesNotLetAUserIntoAnotherOrganisation() {
        // The proof admits the header path; the stored-row checks behind it are unchanged.
        assertThat(send(legacy("/api/v1/properties", admin, "TENANT_ADMIN", orgB, PROXY_SECRET))
                .getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void noHeadersAndNoTokenIs401SoAnOldAppSignsOut() {
        // Caddy strips X-User-*: an old tokenless build arrives with nothing. It must
        // get the 401 that logs it out, not an anonymous 403 it retries forever.
        ResponseEntity<String> res = send(client().get().uri("/api/v1/properties"));
        assertThat(res.getStatusCode().value()).isEqualTo(401);
        assertThat(reason(res)).isEqualTo("LEGACY_DENIED");
    }

    // ------------------------------------------------------------------
    // Bearer clients (mobile apps) are unaffected.
    // ------------------------------------------------------------------

    @Test
    void aValidBearerIs200() {
        String token = login(admin);
        assertThat(status(client().get().uri("/api/v1/properties").header("Authorization", "Bearer " + token)))
                .isEqualTo(200);
        assertThat(status(client().get().uri("/api/auth/me").header("Authorization", "Bearer " + token)))
                .isEqualTo(200);
    }

    @Test
    void aMobileStyleRequestBearerPlusTheOldHeadersIs200() {
        // What rentaxis_core's AuthInterceptor sends: the token and the legacy headers.
        String token = login(renter);
        RestClient.RequestHeadersSpec<?> spec = legacy("/api/v1/leases/my-leases", renter, "RENTER", orgA, null)
                .header("Authorization", "Bearer " + token);
        assertThat(send(spec).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void aGarbageBearerIsStill401AndNeverFallsBackToTheHeaders() {
        RestClient.RequestHeadersSpec<?> spec = legacy("/api/v1/properties", admin, "TENANT_ADMIN", orgA, PROXY_SECRET)
                .header("Authorization", "Bearer junk");
        ResponseEntity<String> res = send(spec);
        assertThat(res.getStatusCode().value()).isEqualTo(401);
        assertThat(reason(res)).isEqualTo("BAD_TOKEN");
    }

    // ------------------------------------------------------------------
    // /api/auth/me*: the web session's revalidation call.
    // ------------------------------------------------------------------

    @Test
    void profileRoutesTakeHeadersOnlyFromTheWebServer() {
        // auth.ts fetchCurrentUser: X-User-Id, role, home tenant and X-Internal-Auth.
        assertThat(send(legacy("/api/auth/me", admin, "TENANT_ADMIN", null, PROXY_SECRET))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(send(legacy("/api/auth/me/tenants", admin, "TENANT_ADMIN", null, PROXY_SECRET))
                .getStatusCode().value()).isEqualTo(200);

        // A direct caller cannot read (or, via PUT, rename) someone by naming them.
        ResponseEntity<String> forged = send(legacy("/api/auth/me", admin, "TENANT_ADMIN", null, null));
        assertThat(forged.getStatusCode().value()).isEqualTo(401);
        assertThat(reason(forged)).isEqualTo("LEGACY_DENIED");
        assertThat(forged.getBody() == null ? "" : forged.getBody()).doesNotContain(admin.getEmail());
    }

    // ------------------------------------------------------------------
    // SUPER_ADMIN rules.
    // ------------------------------------------------------------------

    @Test
    void superAdminRulesAreUnchanged() {
        // Through the web server: reaches any organisation and super-admin routes.
        assertThat(send(legacy("/api/admin/tenants", superAdmin, "SUPER_ADMIN", null, PROXY_SECRET))
                .getStatusCode().value()).isEqualTo(200);
        assertThat(send(legacy("/api/v1/properties", superAdmin, "SUPER_ADMIN", orgB, PROXY_SECRET))
                .getStatusCode().value()).isEqualTo(200);
        // With its own bearer token: same.
        String token = login(superAdmin);
        assertThat(status(client().get().uri("/api/admin/tenants").header("Authorization", "Bearer " + token)))
                .isEqualTo(200);
        // Forged without the proof: refused (now before the SUPER_ADMIN gate is even reached).
        assertThat(send(legacy("/api/admin/tenants", superAdmin, "SUPER_ADMIN", null, null))
                .getStatusCode().value()).isEqualTo(401);
        // A tenant admin asserting SUPER_ADMIN through the web server still gets only
        // their stored role: super-admin routes 403, foreign organisations 403.
        assertThat(send(legacy("/api/admin/tenants", admin, "SUPER_ADMIN", orgA, PROXY_SECRET))
                .getStatusCode().value()).isEqualTo(403);
        assertThat(send(legacy("/api/v1/properties", admin, "SUPER_ADMIN", orgB, PROXY_SECRET))
                .getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void aSuperAdminBearerSelectsItsOrganisationWithXTenantId() {
        // What reaches the backend through Caddy, which strips X-User-* but keeps
        // X-Tenant-Id: the manager app's super admin, seed_store_reviewer.py and
        // seed_demo_tenant.py act in an organisation by sending it with their token.
        String token = login(superAdmin);
        ResponseEntity<String> res = send(client().get().uri("/api/v1/properties")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant-Id", orgB.toString()));
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(reason(res)).isNull();
    }

    // ------------------------------------------------------------------
    // Exempt paths: no token and no proof needed, none refused by this filter.
    // ------------------------------------------------------------------

    @Test
    void exemptPathsAreUnaffected() {
        // Pre-login: password login issues a token with no headers at all.
        assertThat(login(admin)).isNotBlank();
        // Forged identity headers on a pre-login route are ignored, not judged.
        ResponseEntity<String> badLogin = send(client().post().uri("/api/auth/login")
                .header("X-User-Id", admin.getId().toString()).header("X-User-Role", "TENANT_ADMIN")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("email", admin.getEmail(), "password", "wrong-password-0")));
        assertThat(badLogin.getStatusCode().value()).isEqualTo(401);
        assertThat(reason(badLogin)).isNull();

        String[] open = {
                "/actuator/health",
                "/api/auth/set-password/validate?token=" + UUID.randomUUID(),
                "/api/v1/public/app-version?platform=android&app=renter",
                "/api/v1/email/unsubscribe?token=" + UUID.randomUUID(),
                "/public/l/no-such-org/no-such-unit",
                "/api/v1/public/listing-media/" + UUID.randomUUID(),
                "/api/v1/public/promo-images/" + UUID.randomUUID(),
                "/api/v1/assets/serve/assets/" + UUID.randomUUID() + "/logo.png",
        };
        for (String uri : open) {
            ResponseEntity<String> res = send(client().get().uri(uri));
            assertThat(res.getStatusCode().value()).as(uri).isNotEqualTo(401);
            assertThat(reason(res)).as(uri).isNull();
        }
        ResponseEntity<String> renewal = send(client().post().uri("/api/v1/public/renewal-intent")
                .contentType(MediaType.APPLICATION_JSON).body("{}"));
        assertThat(renewal.getStatusCode().value()).isNotEqualTo(401);
        assertThat(reason(renewal)).isNull();
        ResponseEntity<String> webhook = send(client().post().uri("/api/webhooks/razorpay")
                .contentType(MediaType.APPLICATION_JSON).body("{}"));
        assertThat(reason(webhook)).isNull();
        // The partner API keeps its own key filter: refused by it, not by this one.
        ResponseEntity<String> partner = send(client().get().uri("/api/v1/partner/units"));
        assertThat(partner.getStatusCode().value()).isEqualTo(401);
        assertThat(reason(partner)).isNull();
    }
}
