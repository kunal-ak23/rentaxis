package com.datagami.rentaxis.config;

import com.datagami.rentaxis.core.security.ApiSecurityFilter;
import com.datagami.rentaxis.core.security.AuthTokenService;
import com.datagami.rentaxis.core.security.LegacyHeaderIdentityCheck;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.util.WebUtils;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Production runs {@code app.auth.legacy-headers=internal}: {@link ApiSecurityFilter}
 * 401s every request that has neither a bearer token nor the web server's proof,
 * unless the path is on its skip list. A route SecurityConfig makes public
 * ({@code permitAll}) but the filter does not skip would therefore silently stop
 * working in production — exactly what the email unsubscribe link would have done.
 *
 * <p>So every entry of {@link SecurityConfig#PERMIT_ALL} must get through a real
 * internal-mode filter anonymously, or be listed in {@link #NOT_ANONYMOUS_THROUGH_THE_FILTER}
 * with the reason it is safe. Pure routing check: no Spring context, no database.
 */
class SecurityConfigPermitAllTest {

    /**
     * permitAll entries that an anonymous REQUEST does not get through the filter,
     * each with why that is right. Keep this short; a public route belongs on the
     * filter's skip list instead.
     */
    private static final Map<String, String> NOT_ANONYMOUS_THROUGH_THE_FILTER = Map.of(
            "/error", "Spring's error page is reached as the ERROR dispatch of a request that already "
                    + "went through the filter, and OncePerRequestFilter does not filter ERROR dispatches "
                    + "(pinned below). A direct GET /error from outside is refused in internal mode, "
                    + "which costs nothing.");

    private static final String TOKEN_SECRET = "permit-all-test-token-secret-at-least-32-bytes";
    private static final String PROXY_SECRET = "permit-all-test-proxy-secret";

    private final ApiSecurityFilter internalFilter = new ApiSecurityFilter(
            new AuthTokenService(TOKEN_SECRET),
            (identity, tenant) -> null,
            new LegacyHeaderIdentityCheck() {
                @Override
                public Optional<CurrentUser> currentUser(UUID userId) {
                    return Optional.empty();
                }

                @Override
                public boolean orgActive(UUID tenantId) {
                    return true;
                }
            },
            PROXY_SECRET, ApiSecurityFilter.LEGACY_INTERNAL);

    /** A concrete path for an Ant/PathPattern-style matcher. */
    static String concrete(String pattern) {
        return pattern.replace("**", "x/y").replace("*", "x");
    }

    /** True when the filter passes the anonymous request on to the chain without refusing it. */
    private boolean passesAnonymously(MockHttpServletRequest req) throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean();
        FilterChain chain = (rq, rs) -> chained.set(true);
        internalFilter.doFilter(req, res, chain);
        return chained.get() && res.getHeader(ApiSecurityFilter.AUTH_REASON_HEADER) == null;
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.setRequestURI(path);
        return req;
    }

    @Test
    void everyPermitAllRouteGetsThroughTheInternalModeFilterAnonymously() throws Exception {
        assertThat(SecurityConfig.PERMIT_ALL).isNotEmpty();
        for (String pattern : SecurityConfig.PERMIT_ALL) {
            if (NOT_ANONYMOUS_THROUGH_THE_FILTER.containsKey(pattern)) continue;
            String path = concrete(pattern);
            assertThat(passesAnonymously(request("GET", path)))
                    .as("permitAll(\"%s\") is public, but ApiSecurityFilter refuses an anonymous %s in "
                            + "internal mode: add it to the filter's skip list, or document it in "
                            + "NOT_ANONYMOUS_THROUGH_THE_FILTER", pattern, path)
                    .isTrue();
        }
    }

    @Test
    void everyDocumentedExceptionIsStillAPermitAllRoute() {
        assertThat(Arrays.asList(SecurityConfig.PERMIT_ALL))
                .as("stale entries in NOT_ANONYMOUS_THROUGH_THE_FILTER")
                .containsAll(NOT_ANONYMOUS_THROUGH_THE_FILTER.keySet());
    }

    @Test
    void theErrorPageIsReachedAsAnUnfilteredErrorDispatch() throws Exception {
        MockHttpServletRequest req = request("GET", "/error");
        req.setAttribute(WebUtils.ERROR_REQUEST_URI_ATTRIBUTE, "/api/v1/properties");
        assertThat(passesAnonymously(req)).isTrue();
    }

    @Test
    void theConcretePublicRoutesTheAppsUseGetThrough() throws Exception {
        UUID id = UUID.randomUUID();
        List<String[]> routes = List.of(
                new String[] {"GET", "/public/l/oasis-crest/a-101"},
                new String[] {"GET", "/api/v1/public/listing-media/" + id},
                new String[] {"GET", "/api/v1/public/promo-images/" + id},
                new String[] {"GET", "/api/v1/assets/serve/assets/" + id + "/logo.png"},
                new String[] {"POST", "/api/v1/public/renewal-intent"},
                new String[] {"GET", "/api/v1/public/app-version"},
                new String[] {"GET", "/api/v1/email/unsubscribe"},
                new String[] {"POST", "/api/auth/login"},
                new String[] {"POST", "/api/v1/auth/firebase"},
                new String[] {"POST", "/api/webhooks/razorpay"},
                new String[] {"GET", "/actuator/health"},
                new String[] {"GET", "/api/v1/partner/promoter/units"});
        for (String[] r : routes) {
            assertThat(passesAnonymously(request(r[0], r[1]))).as("%s %s", r[0], r[1]).isTrue();
        }
    }

    @Test
    void aNonPublicRouteIsRefusedSoTheChecksAboveMeanSomething() throws Exception {
        assertThat(passesAnonymously(request("GET", "/api/v1/properties"))).isFalse();
        assertThat(passesAnonymously(request("GET", "/api/auth/me"))).isFalse();
        // Only the public asset folder is skipped; other storage keys need a caller.
        assertThat(passesAnonymously(request("GET", "/api/v1/assets/serve/tenant-docs/x.pdf"))).isFalse();
    }
}
