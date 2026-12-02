package com.echomind.saas.conversation.domain;

import java.time.Instant;

public record ConversationSummary(
        String conversationId,
        String title,
        String status,
        int messageCount,
        Instant lastMessageAt,
        Instant createdAt
) {
}
