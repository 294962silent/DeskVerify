package com.echomind.saas.conversation.infrastructure;

import com.echomind.saas.conversation.application.ConversationRepository;
import com.echomind.saas.conversation.domain.ConversationMessageView;
import com.echomind.saas.conversation.domain.ConversationSummary;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcConversationRepository implements ConversationRepository {

    private final JdbcTemplate jdbc;

    public JdbcConversationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<ConversationSummary> findOwned(
            TenantId tenantId, UserId userId, String conversationId) {
        return jdbc.query("""
                select conversation_id, title, status, message_count, last_message_at, created_at
                from conversation
                where tenant_id = ? and user_id = ? and conversation_id = ?
                  and deleted_at is null
                """, (result, row) -> summary(result), tenantId.value(), userId.value(), conversationId)
                .stream()
                .findFirst();
    }

    @Override
    public void create(
            TenantId tenantId,
            UserId userId,
            String conversationId,
            String title,
            Instant now) {
        jdbc.update("""
                insert into conversation(
                    tenant_id, conversation_id, user_id, title, status,
                    message_count, last_message_at, created_at, updated_at
                ) values (?, ?, ?, ?, 'OPEN', 0, ?, ?, ?)
                """,
                tenantId.value(),
                conversationId,
                userId.value(),
                title,
                timestamp(now),
                timestamp(now),
                timestamp(now));
    }

    @Override
    public void touch(TenantId tenantId, String conversationId, Instant now) {
        jdbc.update("""
                update conversation
                set message_count = message_count + 1,
                    last_message_at = ?,
                    updated_at = ?
                where tenant_id = ? and conversation_id = ? and deleted_at is null
                """, timestamp(now), timestamp(now), tenantId.value(), conversationId);
    }

    @Override
    public void insertMessage(
            TenantId tenantId,
            String conversationId,
            UserId userId,
            String messageId,
            String role,
            String status,
            String content,
            String requestId,
            String intent,
            String agentType,
            String citationsJson,
            Instant createdAt) {
        jdbc.update("""
                insert into conversation_message(
                    tenant_id, conversation_id, message_id, user_id, role, status,
                    content, request_id, intent, agent_type, citations_json, created_at
                ) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                tenantId.value(),
                conversationId,
                messageId,
                userId.value(),
                role,
                status,
                content,
                requestId,
                intent,
                agentType,
                citationsJson,
                timestamp(createdAt));
    }

    @Override
    public void updateUserMessageStatus(
            TenantId tenantId,
            String conversationId,
            String requestId,
            String status) {
        jdbc.update("""
                update conversation_message
                set status = ?
                where tenant_id = ? and conversation_id = ? and request_id = ?
                  and role = 'USER' and status = 'PENDING'
                """, status, tenantId.value(), conversationId, requestId);
    }

    @Override
    public int markStalePending(Instant before) {
        return jdbc.update("""
                update conversation_message
                set status = 'FAILED'
                where role = 'USER' and status = 'PENDING' and created_at < ?
                """, timestamp(before));
    }

    @Override
    public List<ConversationSummary> list(
            TenantId tenantId,
            UserId userId,
            Instant beforeAt,
            String beforeId,
            int limit) {
        StringBuilder sql = new StringBuilder("""
                select conversation_id, title, status, message_count, last_message_at, created_at
                from conversation
                where tenant_id = ? and user_id = ? and deleted_at is null
                """);
        List<Object> args = new ArrayList<>();
        args.add(tenantId.value());
        args.add(userId.value());
        if (beforeAt != null && beforeId != null) {
            sql.append("""
                     and (last_message_at < ? or (last_message_at = ? and conversation_id < ?))
                    """);
            args.add(timestamp(beforeAt));
            args.add(timestamp(beforeAt));
            args.add(beforeId);
        }
        sql.append(" order by last_message_at desc, conversation_id desc limit ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (result, row) -> summary(result), args.toArray());
    }

    @Override
    public List<ConversationMessageView> messages(
            TenantId tenantId,
            String conversationId,
            Instant beforeAt,
            String beforeId,
            int limit) {
        StringBuilder sql = new StringBuilder("""
                select message_id, role, status, content, request_id, intent, agent_type,
                       citations_json, created_at
                from conversation_message
                where tenant_id = ? and conversation_id = ?
                """);
        List<Object> args = new ArrayList<>();
        args.add(tenantId.value());
        args.add(conversationId);
        if (beforeAt != null && beforeId != null) {
            sql.append("""
                     and (created_at < ? or (created_at = ? and message_id < ?))
                    """);
            args.add(timestamp(beforeAt));
            args.add(timestamp(beforeAt));
            args.add(beforeId);
        }
        sql.append(" order by created_at desc, message_id desc limit ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (result, row) -> new ConversationMessageView(
                result.getString("message_id"),
                result.getString("role"),
                result.getString("status"),
                result.getString("content"),
                result.getString("request_id"),
                result.getString("intent"),
                result.getString("agent_type"),
                result.getString("citations_json"),
                instant(result.getTimestamp("created_at"))), args.toArray());
    }

    @Override
    public void softDelete(
            TenantId tenantId,
            UserId userId,
            String conversationId,
            Instant deletedAt) {
        jdbc.update("""
                update conversation
                set deleted_at = ?, updated_at = ?
                where tenant_id = ? and user_id = ? and conversation_id = ?
                  and deleted_at is null
                """, timestamp(deletedAt), timestamp(deletedAt),
                tenantId.value(), userId.value(), conversationId);
    }

    private static ConversationSummary summary(java.sql.ResultSet result) throws java.sql.SQLException {
        return new ConversationSummary(
                result.getString("conversation_id"),
                result.getString("title"),
                result.getString("status"),
                result.getInt("message_count"),
                instant(result.getTimestamp("last_message_at")),
                instant(result.getTimestamp("created_at")));
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
