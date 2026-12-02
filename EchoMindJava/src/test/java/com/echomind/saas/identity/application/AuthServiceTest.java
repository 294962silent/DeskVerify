package com.echomind.saas.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.AuthUser;
import com.echomind.saas.identity.domain.RefreshToken;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.TenantOption;
import com.echomind.saas.identity.domain.UserId;
import com.echomind.saas.identity.security.JwtTokenService;
import com.echomind.saas.identity.security.JwtTokenService.IssuedAccessToken;
import com.echomind.saas.ratelimit.RateLimitDecision;
import com.echomind.saas.ratelimit.RateLimitEndpoint;
import com.echomind.saas.ratelimit.RateLimitExceededException;
import com.echomind.saas.ratelimit.TenantRateLimiter;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

class AuthServiceTest {

    private static final String PASSWORD = "Demo123!";
    private static final String PASSWORD_HASH =
            "$2a$10$wcgt0.0ST2ZtlNE4Dtbnm.bvk/caiaQ56xwZ.BorZ6EZpKqIvQFKu";

    private final FakeAuthUserRepository users = new FakeAuthUserRepository();
    private final FakeRefreshTokenRepository refreshTokens = new FakeRefreshTokenRepository();
    private final ActorScopeResolver resolver = mock(ActorScopeResolver.class);
    private final JwtTokenService tokenService = mock(JwtTokenService.class);
    private final TenantRateLimiter rateLimiter = mock(TenantRateLimiter.class);
    private final AtomicInteger tokenSequence = new AtomicInteger();

    private AuthService service;

    @BeforeEach
    void setUp() {
        PasswordEncoder passwordEncoder = new BCryptPasswordEncoder(4);
        when(resolver.resolve(any(), any(), anyString())).thenAnswer(invocation -> new ActorScope(
                invocation.getArgument(0),
                invocation.getArgument(1),
                Set.of(ActorRole.CUSTOMER),
                Set.of("customer-001"),
                invocation.getArgument(2)));
        when(tokenService.issue(any(), anyString())).thenAnswer(invocation ->
                new IssuedAccessToken(
                        "access-" + tokenSequence.incrementAndGet(),
                        Instant.now().plusSeconds(900),
                        900));
        when(rateLimiter.acquire(eq(RateLimitEndpoint.AUTH_LOGIN), anyString()))
                .thenReturn(RateLimitDecision.allowed(10, 9, false));

        AuthProperties properties = new AuthProperties();
        properties.setAccessTokenTtl(Duration.ofMinutes(15));
        properties.setRefreshTokenTtl(Duration.ofDays(7));
        properties.validate();
        service = new AuthService(
                users,
                refreshTokens,
                resolver,
                tokenService,
                passwordEncoder,
                rateLimiter,
                properties);
        users.add(new AuthUser(
                "user-1",
                "customer@acme.test",
                "Acme Customer",
                PASSWORD_HASH,
                "ACTIVE"), new TenantOption("acme", "Acme Corporation"));
    }

    @Test
    void loginIssuesAccessAndRefreshTokens() {
        AuthSession session = service.login(
                " Customer@Acme.test ", PASSWORD, null, "127.0.0.1");

        assertThat(session.accessToken().token()).isEqualTo("access-1");
        assertThat(session.refreshToken()).isNotBlank();
        assertThat(session.user().id()).isEqualTo("user-1");
        assertThat(session.tenant().id()).isEqualTo("acme");
        assertThat(session.actor().roles()).containsExactly(ActorRole.CUSTOMER);
        assertThat(refreshTokens.saved()).hasSize(1);
        assertThat(refreshTokens.saved().getFirst().tokenHash())
                .isNotEqualTo(session.refreshToken());
    }

    @Test
    void loginRejectsWrongPassword() {
        assertThatThrownBy(() -> service.login(
                "customer@acme.test", "wrong-password", null, "127.0.0.1"))
                .isInstanceOf(InvalidCredentialsException.class);
        assertThat(refreshTokens.saved()).isEmpty();
    }

    @Test
    void loginRejectsUnknownEmail() {
        assertThatThrownBy(() -> service.login(
                "missing@acme.test", PASSWORD, null, "127.0.0.1"))
                .isInstanceOf(InvalidCredentialsException.class);
        assertThat(refreshTokens.saved()).isEmpty();
    }

    @Test
    void loginRejectsInactiveUser() {
        users.add(new AuthUser(
                "user-2",
                "disabled@acme.test",
                "Disabled",
                PASSWORD_HASH,
                "DISABLED"), new TenantOption("acme", "Acme Corporation"));

        assertThatThrownBy(() -> service.login(
                "disabled@acme.test", PASSWORD, null, "127.0.0.1"))
                .isInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    void loginRequiresTenantWhenUserBelongsToMultiple() {
        users.addTenant("user-1", new TenantOption("globex", "Globex Corporation"));

        assertThatThrownBy(() -> service.login(
                "customer@acme.test", PASSWORD, null, "127.0.0.1"))
                .isInstanceOf(TenantSelectionRequiredException.class);
    }

    @Test
    void loginSelectsRequestedTenant() {
        users.addTenant("user-1", new TenantOption("globex", "Globex Corporation"));

        AuthSession session = service.login(
                "customer@acme.test", PASSWORD, "globex", "127.0.0.1");

        assertThat(session.tenant().id()).isEqualTo("globex");
    }

    @Test
    void loginRejectsRateLimitedAttempts() {
        when(rateLimiter.acquire(eq(RateLimitEndpoint.AUTH_LOGIN), anyString()))
                .thenReturn(RateLimitDecision.rejected(10, 500, false));

        assertThatThrownBy(() -> service.login(
                "customer@acme.test", PASSWORD, null, "127.0.0.1"))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    void refreshRotatesTokenAndDetectsReplay() {
        AuthSession first = service.login(
                "customer@acme.test", PASSWORD, null, "127.0.0.1");

        AuthSession second = service.refresh(first.refreshToken());

        assertThat(second.refreshToken()).isNotEqualTo(first.refreshToken());
        assertThat(second.accessToken().token()).isNotEqualTo(first.accessToken().token());
        assertThatThrownBy(() -> service.refresh(first.refreshToken()))
                .isInstanceOf(InvalidRefreshTokenException.class);
        assertThatThrownBy(() -> service.refresh(second.refreshToken()))
                .isInstanceOf(InvalidRefreshTokenException.class);
    }

    @Test
    void logoutRevokesRefreshToken() {
        AuthSession session = service.login(
                "customer@acme.test", PASSWORD, null, "127.0.0.1");

        service.logout(session.refreshToken());

        assertThatThrownBy(() -> service.refresh(session.refreshToken()))
                .isInstanceOf(InvalidRefreshTokenException.class);
    }

    @Test
    void logoutIsIdempotent() {
        service.logout("unknown-token");
        service.logout(" ");
    }

    private static final class FakeAuthUserRepository implements AuthUserRepository {

        private final Map<String, AuthUser> byId = new LinkedHashMap<>();
        private final Map<String, List<TenantOption>> tenants = new LinkedHashMap<>();

        void add(AuthUser user, TenantOption tenant) {
            byId.put(user.id(), user);
            tenants.computeIfAbsent(user.id(), key -> new ArrayList<>()).add(tenant);
        }

        void addTenant(String userId, TenantOption tenant) {
            tenants.computeIfAbsent(userId, key -> new ArrayList<>()).add(tenant);
        }

        @Override
        public Optional<AuthUser> findByEmail(String email) {
            return byId.values().stream()
                    .filter(user -> user.email().equalsIgnoreCase(email))
                    .findFirst();
        }

        @Override
        public Optional<AuthUser> findById(UserId userId) {
            return Optional.ofNullable(byId.get(userId.value()));
        }

        @Override
        public List<TenantOption> findActiveTenants(UserId userId) {
            return List.copyOf(tenants.getOrDefault(userId.value(), List.of()));
        }

        @Override
        public Optional<TenantOption> findTenant(TenantId tenantId) {
            return tenants.values().stream()
                    .flatMap(List::stream)
                    .filter(tenant -> tenant.id().equals(tenantId.value()))
                    .findFirst();
        }
    }

    private static final class FakeRefreshTokenRepository implements RefreshTokenRepository {

        private final Map<String, RefreshToken> byHash = new LinkedHashMap<>();

        List<RefreshToken> saved() {
            return List.copyOf(byHash.values());
        }

        @Override
        public Optional<RefreshToken> findByHashForUpdate(String tokenHash) {
            return Optional.ofNullable(byHash.get(tokenHash));
        }

        @Override
        public void save(RefreshToken token) {
            byHash.put(token.tokenHash(), token);
        }

        @Override
        public void revoke(String id, Instant revokedAt, String replacedBy) {
            byHash.replaceAll((hash, token) -> token.id().equals(id)
                    ? new RefreshToken(
                            token.id(),
                            token.tenantId(),
                            token.userId(),
                            token.tokenHash(),
                            token.issuedAt(),
                            token.expiresAt(),
                            revokedAt,
                            replacedBy)
                    : token);
        }

        @Override
        public void revokeAllForUser(TenantId tenantId, UserId userId, Instant revokedAt) {
            byHash.replaceAll((hash, token) ->
                    token.tenantId().equals(tenantId)
                            && token.userId().equals(userId)
                            && token.revokedAt() == null
                            ? new RefreshToken(
                                    token.id(),
                                    token.tenantId(),
                                    token.userId(),
                                    token.tokenHash(),
                                    token.issuedAt(),
                                    token.expiresAt(),
                                    revokedAt,
                                    token.replacedBy())
                            : token);
        }

        @Override
        public int deleteExpired(Instant now, Instant revokedBefore) {
            int before = byHash.size();
            byHash.entrySet().removeIf(entry -> {
                RefreshToken token = entry.getValue();
                return token.expiresAt().isBefore(now)
                        || (token.revokedAt() != null && token.revokedAt().isBefore(revokedBefore));
            });
            return before - byHash.size();
        }
    }
}
