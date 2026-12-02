package com.echomind.saas.conversation.api;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;

public final class ConversationResponses {

    private ConversationResponses() {
    }

    public record Summary(
            String conversationId,
            String title,
            String status,
            int messageCount,
            Instant lastMessageAt,
            Instant createdAt
    ) {
    }

    public record Page(List<Summary> items, String nextCursor) {
    }

    public record MessageView(
            String messageId,
            String role,
            String status,
            String content,
            String requestId,
            String intent,
            String agentType,
            JsonNode citations,
            Instant createdAt
    ) {
    }

    public record History(
            String conversationId,
            String title,
            List<MessageView> items,
            String nextCursor
    ) {
    }
}
