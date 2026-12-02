package com.echomind.saas.identity.application;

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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private static final String DUMMY_HASH =
            "$2a$10$wcgt0.0ST2ZtlNE4Dtbnm.bvk/caiaQ56xwZ.BorZ6EZpKqIvQFKu";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int REFRESH_TOKEN_BYTES = 32;

    private final AuthUserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final ActorScopeResolver actorScopeResolver;
    private final JwtTokenService tokenService;
    private final PasswordEncoder passwordEncoder;
    private final TenantRateLimiter rateLimiter;
    private final AuthProperties properties;

    public AuthService(
            AuthUserRepository users,
            RefreshTokenRepository refreshTokens,
            ActorScopeResolver actorScopeResolver,
            JwtTokenService tokenService,
            PasswordEncoder passwordEncoder,
            TenantRateLimiter rateLimiter,
            AuthProperties properties) {
        this.users = Objects.requireNonNull(users, "users");
        this.refreshTokens = Objects.requireNonNull(refreshTokens, "refreshTokens");
        this.actorScopeResolver = Objects.requireNonNull(actorScopeResolver, "actorScopeResolver");
        this.tokenService = Objects.requireNonNull(tokenService, "tokenService");
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder, "passwordEncoder");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    @Transactional
    public AuthSession login(String rawEmail, String password, String requestedTenantId, String clientIp) {
        String email = normalizeEmail(rawEmail);
        enforceLoginLimit(email, clientIp);
        AuthUser user = users.findByEmail(email).orElse(null);
        String hash = user == null || user.passwordHash().isBlank()
                ? DUMMY_HASH
                : user.passwordHash();
        boolean passwordMatches = passwordEncoder.matches(password, hash);
        if (user == null || !passwordMatches || !user.active()) {
            throw new InvalidCredentialsException();
        }
        List<TenantOption> tenants = users.findActiveTenants(new UserId(user.id()));
        if (tenants.isEmpty()) {
            throw new InvalidCredentialsException();
        }
        TenantOption tenant = selectTenant(tenants, requestedTenantId);
        ActorScope actor = resolveActor(user, tenant);
        return issueSession(user, tenant, actor);
    }

    @Transactional(noRollbackFor = InvalidRefreshTokenException.class)
    public AuthSession refresh(String rawToken) {
        String hash = sha256(rawToken);
        RefreshToken current = refreshTokens.findByHashForUpdate(hash)
                .orElseThrow(InvalidRefreshTokenException::new);
        Instant now = Instant.now();
        if (current.revokedAt() != null) {
            refreshTokens.revokeAllForUser(current.tenantId(), current.userId(), now);
            throw new InvalidRefreshTokenException();
        }
        if (!current.expiresAt().isAfter(now)) {
            refreshTokens.revoke(current.id(), now, null);
            throw new InvalidRefreshTokenException();
        }
        AuthUser user = users.findById(current.userId()).orElse(null);
        TenantOption tenant = users.findTenant(current.tenantId()).orElse(null);
        if (user == null || !user.active() || tenant == null) {
            refreshTokens.revoke(current.id(), now, null);
            throw new InvalidRefreshTokenException();
        }
        ActorScope actor;
        try {
            actor = resolveActor(user, tenant);
        } catch (InvalidCredentialsException exception) {
            refreshTokens.revoke(current.id(), now, null);
            throw new InvalidRefreshTokenException();
        }
        IssuedAccessToken access = tokenService.issue(actor, user.email());
        String newRawToken = newRefreshToken();
        String newId = UUID.randomUUID().toString();
        refreshTokens.revoke(current.id(), now, newId);
        refreshTokens.save(new RefreshToken(
                newId,
                current.tenantId(),
                current.userId(),
                sha256(newRawToken),
                now,
                now.plus(properties.getRefreshTokenTtl()),
                null,
                null));
        return new AuthSession(access, newRawToken, user, tenant, actor);
    }

    @Transactional
    public void logout(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        refreshTokens.findByHashForUpdate(sha256(rawToken)).ifPresent(token -> {
            if (token.revokedAt() == null) {
                refreshTokens.revoke(token.id(), Instant.now(), null);
            }
        });
    }

    @Transactional(readOnly = true)
    public AuthProfile profile(ActorScope actor) {
        AuthUser user = users.findById(actor.userId())
                .orElseThrow(InvalidCredentialsException::new);
        TenantOption tenant = users.findTenant(actor.tenantId())
                .orElseThrow(InvalidCredentialsException::new);
        return new AuthProfile(user, tenant, actor);
    }

    private AuthSession issueSession(AuthUser user, TenantOption tenant, ActorScope actor) {
        IssuedAccessToken access = tokenService.issue(actor, user.email());
        String rawToken = newRefreshToken();
        Instant now = Instant.now();
        refreshTokens.save(new RefreshToken(
                UUID.randomUUID().toString(),
                new TenantId(tenant.id()),
                new UserId(user.id()),
                sha256(rawToken),
                now,
                now.plus(properties.getRefreshTokenTtl()),
                null,
                null));
        return new AuthSession(access, rawToken, user, tenant, actor);
    }

    private ActorScope resolveActor(AuthUser user, TenantOption tenant) {
        try {
            return actorScopeResolver.resolve(
                    new UserId(user.id()),
                    new TenantId(tenant.id()),
                    UUID.randomUUID().toString());
        } catch (TenantAccessDeniedException exception) {
            throw new InvalidCredentialsException();
        }
    }

    private void enforceLoginLimit(String email, String clientIp) {
        String key = email + "|" + (clientIp == null || clientIp.isBlank() ? "unknown" : clientIp);
        RateLimitDecision decision = rateLimiter.acquire(RateLimitEndpoint.AUTH_LOGIN, key);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(RateLimitEndpoint.AUTH_LOGIN, key, decision);
        }
    }

    private static TenantOption selectTenant(List<TenantOption> tenants, String requestedTenantId) {
        if (requestedTenantId != null && !requestedTenantId.isBlank()) {
            String requested = requestedTenantId.trim();
            return tenants.stream()
                    .filter(tenant -> tenant.id().equals(requested))
                    .findFirst()
                    .orElseThrow(InvalidCredentialsException::new);
        }
        if (tenants.size() == 1) {
            return tenants.getFirst();
        }
        throw new TenantSelectionRequiredException();
    }

    private static String newRefreshToken() {
        byte[] bytes = new byte[REFRESH_TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }
}
