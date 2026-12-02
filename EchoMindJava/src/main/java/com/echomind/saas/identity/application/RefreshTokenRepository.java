package com.echomind.saas.identity.application;

import com.echomind.saas.identity.domain.RefreshToken;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import java.time.Instant;
import java.util.Optional;

public interface RefreshTokenRepository {

    Optional<RefreshToken> findByHashForUpdate(String tokenHash);

    void save(RefreshToken token);

    void revoke(String id, Instant revokedAt, String replacedBy);

    void revokeAllForUser(TenantId tenantId, UserId userId, Instant revokedAt);

    int deleteExpired(Instant now, Instant revokedBefore);
}
