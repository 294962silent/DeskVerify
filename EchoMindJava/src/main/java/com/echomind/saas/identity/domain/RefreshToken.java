package com.echomind.saas.identity.domain;

import java.time.Instant;
import java.util.Objects;

public record RefreshToken(
        String id,
        TenantId tenantId,
        UserId userId,
        String tokenHash,
        Instant issuedAt,
        Instant expiresAt,
        Instant revokedAt,
        String replacedBy
) {
    public RefreshToken {
        id = Objects.requireNonNull(id, "id");
        tenantId = Objects.requireNonNull(tenantId, "tenantId");
        userId = Objects.requireNonNull(userId, "userId");
        tokenHash = Objects.requireNonNull(tokenHash, "tokenHash");
        issuedAt = Objects.requireNonNull(issuedAt, "issuedAt");
        expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
    }

    public boolean active(Instant now) {
        return revokedAt == null && expiresAt.isAfter(now);
    }
}
