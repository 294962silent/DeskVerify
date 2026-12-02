package com.echomind.saas.conversation.application;

import com.echomind.saas.conversation.domain.ConversationMessageView;
import com.echomind.saas.conversation.domain.ConversationSummary;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface ConversationRepository {

    Optional<ConversationSummary> findOwned(
            TenantId tenantId, UserId userId, String conversationId);

    void create(
            TenantId tenantId,
            UserId userId,
            String conversationId,
            String title,
            Instant now);

    void touch(TenantId tenantId, String conversationId, Instant now);

    void insertMessage(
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
            Instant createdAt);

    void updateUserMessageStatus(
            TenantId tenantId,
            String conversationId,
            String requestId,
            String status);

    int markStalePending(Instant before);

    List<ConversationSummary> list(
            TenantId tenantId,
            UserId userId,
            Instant beforeAt,
            String beforeId,
            int limit);

    List<ConversationMessageView> messages(
            TenantId tenantId,
            String conversationId,
            Instant beforeAt,
            String beforeId,
            int limit);

    void softDelete(
            TenantId tenantId,
            UserId userId,
            String conversationId,
            Instant deletedAt);
}
