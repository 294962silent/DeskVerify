package com.echomind.saas.identity.infrastructure;

import com.echomind.saas.identity.application.RefreshTokenRepository;
import com.echomind.saas.identity.domain.RefreshToken;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcRefreshTokenRepository implements RefreshTokenRepository {

    private final JdbcTemplate jdbc;

    public JdbcRefreshTokenRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<RefreshToken> findByHashForUpdate(String tokenHash) {
        return jdbc.query("""
                select id, tenant_id, user_id, token_hash, issued_at, expires_at, revoked_at, replaced_by
                from refresh_token
                where token_hash = ?
                for update
                """, (result, row) -> new RefreshToken(
                        result.getString("id"),
                        new TenantId(result.getString("tenant_id")),
                        new UserId(result.getString("user_id")),
                        result.getString("token_hash"),
                        instant(result.getTimestamp("issued_at")),
                        instant(result.getTimestamp("expires_at")),
                        instant(result.getTimestamp("revoked_at")),
                        result.getString("replaced_by")), tokenHash)
                .stream()
                .findFirst();
    }

    @Override
    public void save(RefreshToken token) {
        jdbc.update("""
                insert into refresh_token(
                    id, tenant_id, user_id, token_hash, issued_at, expires_at, revoked_at, replaced_by
                ) values (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                token.id(),
                token.tenantId().value(),
                token.userId().value(),
                token.tokenHash(),
                timestamp(token.issuedAt()),
                timestamp(token.expiresAt()),
                timestamp(token.revokedAt()),
                token.replacedBy());
    }

    @Override
    public void revoke(String id, Instant revokedAt, String replacedBy) {
        jdbc.update("""
                update refresh_token
                set revoked_at = ?, replaced_by = ?
                where id = ? and revoked_at is null
                """, timestamp(revokedAt), replacedBy, id);
    }

    @Override
    public void revokeAllForUser(TenantId tenantId, UserId userId, Instant revokedAt) {
        jdbc.update("""
                update refresh_token
                set revoked_at = ?
                where tenant_id = ? and user_id = ? and revoked_at is null
                """, timestamp(revokedAt), tenantId.value(), userId.value());
    }

    @Override
    public int deleteExpired(Instant now, Instant revokedBefore) {
        return jdbc.update("""
                delete from refresh_token
                where expires_at < ? or (revoked_at is not null and revoked_at < ?)
                """, timestamp(now), timestamp(revokedBefore));
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
