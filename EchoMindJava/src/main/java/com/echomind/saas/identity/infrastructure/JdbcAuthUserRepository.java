package com.echomind.saas.identity.infrastructure;

import com.echomind.saas.identity.application.AuthUserRepository;
import com.echomind.saas.identity.domain.AuthUser;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.TenantOption;
import com.echomind.saas.identity.domain.UserId;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcAuthUserRepository implements AuthUserRepository {

    private final JdbcTemplate jdbc;

    public JdbcAuthUserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<AuthUser> findByEmail(String email) {
        return jdbc.query("""
                select id, email, display_name, coalesce(password_hash, '') as password_hash, status
                from app_user
                where email = ?
                """, (result, row) -> new AuthUser(
                        result.getString("id"),
                        result.getString("email"),
                        result.getString("display_name"),
                        result.getString("password_hash"),
                        result.getString("status")), email)
                .stream()
                .findFirst();
    }

    @Override
    public Optional<AuthUser> findById(UserId userId) {
        return jdbc.query("""
                select id, email, display_name, coalesce(password_hash, '') as password_hash, status
                from app_user
                where id = ?
                """, (result, row) -> new AuthUser(
                        result.getString("id"),
                        result.getString("email"),
                        result.getString("display_name"),
                        result.getString("password_hash"),
                        result.getString("status")), userId.value())
                .stream()
                .findFirst();
    }

    @Override
    public List<TenantOption> findActiveTenants(UserId userId) {
        return jdbc.query("""
                select t.id, t.display_name
                from tenant_membership tm
                join tenant t on t.id = tm.tenant_id
                join app_user u on u.id = tm.user_id
                where tm.user_id = ?
                  and tm.status = 'ACTIVE'
                  and t.status = 'ACTIVE'
                  and u.status = 'ACTIVE'
                order by t.id
                """, (result, row) -> new TenantOption(
                        result.getString("id"),
                        result.getString("display_name")), userId.value());
    }

    @Override
    public Optional<TenantOption> findTenant(TenantId tenantId) {
        return jdbc.query("""
                select id, display_name
                from tenant
                where id = ? and status = 'ACTIVE'
                """, (result, row) -> new TenantOption(
                        result.getString("id"),
                        result.getString("display_name")), tenantId.value())
                .stream()
                .findFirst();
    }
}
