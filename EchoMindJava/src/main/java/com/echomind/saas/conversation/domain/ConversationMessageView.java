package com.echomind.saas.conversation.domain;

import java.time.Instant;

public record ConversationMessageView(
        String messageId,
        String role,
        String status,
        String content,
        String requestId,
        String intent,
        String agentType,
        String citationsJson,
        Instant createdAt
) {
}
