package com.echomind.saas.conversation.application;

import com.echomind.saas.conversation.domain.ConversationMessageView;
import com.echomind.saas.conversation.domain.ConversationSummary;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ConversationService {

    private static final int MAX_TITLE_LENGTH = 80;
    private static final int MAX_LIMIT = 50;

    private final ConversationRepository repository;
    private final ObjectMapper objectMapper;

    public ConversationService(ConversationRepository repository, ObjectMapper objectMapper) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    @Transactional
    public void begin(
            ActorScope actor,
            String conversationId,
            String firstMessage,
            String requestId) {
        Objects.requireNonNull(actor, "actor");
        String id = requireConversationId(conversationId);
        Instant now = Instant.now();
        TenantId tenantId = actor.tenantId();
        UserId userId = actor.userId();

        if (repository.findOwned(tenantId, userId, id).isEmpty()) {
            try {
                repository.create(tenantId, userId, id, title(firstMessage), now);
            } catch (DuplicateKeyException exception) {
                if (repository.findOwned(tenantId, userId, id).isEmpty()) {
                    throw new ConversationNotFoundException();
                }
            }
        }
        repository.touch(tenantId, id, now);
        repository.insertMessage(
                tenantId,
                id,
                userId,
                UUID.randomUUID().toString(),
                "USER",
                "PENDING",
                firstMessage,
                requestId,
                null,
                null,
                null,
                now);
    }

    @Transactional
    public void completeTurn(
            ActorScope actor,
            String conversationId,
            String requestId,
            String answer,
            String intent,
            String agentType,
            Object citations) {
        Objects.requireNonNull(actor, "actor");
        String id = requireConversationId(conversationId);
        Instant now = Instant.now();
        repository.updateUserMessageStatus(actor.tenantId(), id, requestId, "COMPLETED");
        repository.insertMessage(
                actor.tenantId(),
                id,
                actor.userId(),
                UUID.randomUUID().toString(),
                "ASSISTANT",
                "COMPLETED",
                answer,
                requestId,
                intent,
                agentType,
                citationsJson(citations),
                now);
        repository.touch(actor.tenantId(), id, now);
    }

    @Transactional
    public void failTurn(ActorScope actor, String conversationId, String requestId) {
        if (actor == null || conversationId == null || conversationId.isBlank()
                || requestId == null || requestId.isBlank()) {
            return;
        }
        repository.updateUserMessageStatus(actor.tenantId(), conversationId, requestId, "FAILED");
    }

    @Transactional(readOnly = true)
    public ConversationPage list(ActorScope actor, int limit, String cursor) {
        int pageSize = limit(limit);
        ConversationCursor.Cursor before = ConversationCursor.decode(cursor);
        List<ConversationSummary> rows = repository.list(
                actor.tenantId(),
                actor.userId(),
                before == null ? null : before.at(),
                before == null ? null : before.id(),
                pageSize + 1);
        boolean hasMore = rows.size() > pageSize;
        List<ConversationSummary> items = hasMore
                ? List.copyOf(rows.subList(0, pageSize))
                : List.copyOf(rows);
        String nextCursor = hasMore && !items.isEmpty()
                ? ConversationCursor.encode(
                        items.getLast().lastMessageAt(), items.getLast().conversationId())
                : null;
        return new ConversationPage(items, nextCursor);
    }

    @Transactional(readOnly = true)
    public ConversationHistory history(
            ActorScope actor, String conversationId, int limit, String cursor) {
        String id = requireConversationId(conversationId);
        ConversationSummary summary = repository.findOwned(actor.tenantId(), actor.userId(), id)
                .orElseThrow(ConversationNotFoundException::new);
        int pageSize = limit(limit);
        ConversationCursor.Cursor before = ConversationCursor.decode(cursor);
        List<ConversationMessageView> rows = repository.messages(
                actor.tenantId(),
                id,
                before == null ? null : before.at(),
                before == null ? null : before.id(),
                pageSize + 1);
        boolean hasMore = rows.size() > pageSize;
        List<ConversationMessageView> page = hasMore
                ? List.copyOf(rows.subList(0, pageSize))
                : List.copyOf(rows);
        String nextCursor = hasMore && !page.isEmpty()
                ? ConversationCursor.encode(
                        page.getLast().createdAt(), page.getLast().messageId())
                : null;
        List<ConversationMessageView> chronological = new ArrayList<>(page);
        chronological.sort((left, right) -> left.createdAt().compareTo(right.createdAt()));
        return new ConversationHistory(id, summary.title(), chronological, nextCursor);
    }

    @Transactional
    public void delete(ActorScope actor, String conversationId) {
        String id = requireConversationId(conversationId);
        repository.findOwned(actor.tenantId(), actor.userId(), id)
                .orElseThrow(ConversationNotFoundException::new);
        repository.softDelete(actor.tenantId(), actor.userId(), id, Instant.now());
    }

    private String citationsJson(Object citations) {
        if (citations == null) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(citations);
        } catch (JsonProcessingException exception) {
            return "[]";
        }
    }

    private static int limit(int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and 50");
        }
        return limit;
    }

    private static String requireConversationId(String conversationId) {
        if (conversationId == null || conversationId.isBlank()
                || conversationId.length() > 128) {
            throw new IllegalArgumentException("conversation id is invalid");
        }
        return conversationId;
    }

    private static String title(String message) {
        String normalized = message == null
                ? ""
                : message.replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        if (normalized.isEmpty()) {
            return "新会话";
        }
        if (normalized.length() <= MAX_TITLE_LENGTH) {
            return normalized;
        }
        return normalized.substring(0, MAX_TITLE_LENGTH) + "…";
    }
}
