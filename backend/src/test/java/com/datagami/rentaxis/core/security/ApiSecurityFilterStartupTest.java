package com.datagami.rentaxis.core.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Startup behaviour of {@code app.auth.legacy-headers}, through Spring's own
 * property binding: the real {@link ApiSecurityFilter} and
 * {@link AuthTokenService} beans in a context, configured by property values
 * exactly as production configures them from the environment.
 *
 * <p>The decision pinned here: {@code internal} without the internal-proxy
 * secret does NOT start. A blank secret makes the proxy check pass every
 * request, so "internal" would quietly mean "allow" and reopen the
 * header-trust hole. Failing the deploy is the safe failure.
 */
class ApiSecurityFilterStartupTest {

    private static final String TOKEN_SECRET = "startup-test-token-secret-at-least-32-bytes";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AuthTokenService.class, ApiSecurityFilter.class)
            .withBean(BearerTokenStateCheck.class, () -> (identity, tenant) -> null)
            .withBean(LegacyHeaderIdentityCheck.class, () -> new LegacyHeaderIdentityCheck() {
                @Override
                public Optional<CurrentUser> currentUser(UUID userId) {
                    return Optional.empty();
                }

                @Override
                public boolean orgActive(UUID tenantId) {
                    return true;
                }
            });

    @Test
    void internalWithBothSecretsStarts() {
        runner.withPropertyValues("app.auth.legacy-headers=internal",
                        "app.auth.internal-proxy-secret=startup-test-proxy-secret",
                        "app.auth.token-secret=" + TOKEN_SECRET)
                .run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(ApiSecurityFilter.class));
    }

    @Test
    void internalWithAnEmptyProxySecretFailsToStart() {
        runner.withPropertyValues("app.auth.legacy-headers=internal",
                        "app.auth.internal-proxy-secret=",
                        "app.auth.token-secret=" + TOKEN_SECRET)
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).rootCause()
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("legacy-headers=internal requires")
                            .hasMessageContaining("INTERNAL_PROXY_SECRET");
                });
    }

    @Test
    void internalWithTheProxySecretUnsetFailsToStart() {
        runner.withPropertyValues("app.auth.legacy-headers=internal", "app.auth.token-secret=" + TOKEN_SECRET)
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void internalWithoutATokenSecretFailsToStart() {
        runner.withPropertyValues("app.auth.legacy-headers=internal",
                        "app.auth.internal-proxy-secret=startup-test-proxy-secret")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).rootCause()
                            .hasMessageContaining("APP_AUTH_TOKEN_SECRET");
                });
    }

    @Test
    void aMisspeltModeFailsToStartRatherThanMeaningAllow() {
        runner.withPropertyValues("app.auth.legacy-headers=intrenal",
                        "app.auth.internal-proxy-secret=startup-test-proxy-secret",
                        "app.auth.token-secret=" + TOKEN_SECRET)
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("intrenal");
                });
    }

    @Test
    void theLocalDevDefaultStillStartsWithNoSecretsAtAll() {
        runner.run(ctx -> assertThat(ctx).hasNotFailed());
        runner.withPropertyValues("app.auth.legacy-headers=deny").run(ctx -> assertThat(ctx).hasNotFailed());
    }
}
