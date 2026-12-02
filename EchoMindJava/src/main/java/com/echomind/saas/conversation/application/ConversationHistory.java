package com.echomind.saas.conversation.application;

import com.echomind.saas.conversation.domain.ConversationMessageView;
import java.util.List;

public record ConversationHistory(
        String conversationId,
        String title,
        List<ConversationMessageView> items,
        String nextCursor
) {
}
