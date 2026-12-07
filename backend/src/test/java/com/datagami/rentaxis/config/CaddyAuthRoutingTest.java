package com.datagami.rentaxis.config;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of PR #408, P1-1: Caddy sends every /api/auth/* path it does not list to
 * NextAuth (web:3000), so a backend auth endpoint the mobile apps call directly is
 * unreachable in production unless the template routes it to the backend. There
 * is no Caddy binary in CI; this reads the template the deploy copies verbatim.
 */
class CaddyAuthRoutingTest {

    private static String template() throws Exception {
        Path p = Path.of("..", "infra", "caddy", "Caddyfile.template");
        assertThat(p).exists();
        return Files.readString(p);
    }

    /** The body of {@code handle <path> { ... }}, or null. */
    private static String handleBlock(String caddy, String path) {
        Matcher m = Pattern.compile("handle " + Pattern.quote(path) + " \\{([^}]*)}").matcher(caddy);
        return m.find() ? m.group(1) : null;
    }

    @Test
    void theMobileAuthEndpointsReachTheBackendNotNextAuth() throws Exception {
        String caddy = template();
        for (String path : new String[] {
                "/api/auth/login", "/api/auth/register", "/api/auth/apple",
                "/api/auth/set-password", "/api/auth/forgot-password"}) {
            String block = handleBlock(caddy, path);
            assertThat(block).as(path + " has its own handle block").isNotNull();
            assertThat(block).as(path + " goes to the backend").contains("reverse_proxy backend:8080");
            assertThat(block).as(path + " drops client-supplied identity headers")
                    .contains("import " + STRIP_SNIPPET);
        }
        assertThat(handleBlock(caddy, "/api/auth/*")).as("everything else stays with NextAuth")
                .contains("reverse_proxy web:3000");
    }

    private static final String STRIP_SNIPPET = "strip_identity_headers";

    /**
     * The header-trust P0: the backend's legacy path names the caller from
     * X-User-* headers, and only the Next.js server (which never transits Caddy)
     * may send them. Every route Caddy sends to the backend must strip them (but
     * not X-Tenant-Id, the bearer path's organisation selector), the
     * internal-proxy secret and the web's expected-tenant stamp, so the backend's
     * {@code app.auth.legacy-headers=internal} is the second lock, not the only one.
     */
    @Test
    void everyBackendRouteStripsTheIdentityHeaders() throws Exception {
        String caddy = template();

        Matcher snippet = Pattern.compile("\\(" + STRIP_SNIPPET + "\\) \\{([^}]*)}").matcher(caddy);
        assertThat(snippet.find()).as("the strip snippet is defined").isTrue();
        for (String header : new String[] {"X-Internal-Auth", "X-User-Id", "X-User-Role",
                "X-User-Tenant-Id", "X-Expected-Tenant-Id"}) {
            assertThat(snippet.group(1)).as(header).contains("request_header -" + header + "\n");
        }
        // X-Tenant-Id is the bearer path's active-organisation selector, judged
        // against the token's claims: stripping it breaks SUPER_ADMIN tokens.
        assertThat(snippet.group(1)).as("X-Tenant-Id must pass through")
                .doesNotContain("request_header -X-Tenant-Id\n");

        Matcher blocks = Pattern.compile("handle ([^ {]*) ?\\{([^}]*)}").matcher(caddy);
        int backendRoutes = 0;
        while (blocks.find()) {
            String body = blocks.group(2);
            if (body.contains("reverse_proxy backend:8080")) {
                backendRoutes++;
                assertThat(body).as("handle " + blocks.group(1) + " strips identity headers")
                        .contains("import " + STRIP_SNIPPET);
                assertThat(body.indexOf("import " + STRIP_SNIPPET))
                        .as("handle " + blocks.group(1) + " strips before proxying")
                        .isLessThan(body.indexOf("reverse_proxy"));
            }
        }
        assertThat(backendRoutes).as("backend routes found").isGreaterThanOrEqualTo(13);
        assertThat(handleBlock(caddy, "/api/v1/*")).contains("import " + STRIP_SNIPPET);
        assertThat(handleBlock(caddy, "/api/auth/me*")).contains("import " + STRIP_SNIPPET);
    }
}
