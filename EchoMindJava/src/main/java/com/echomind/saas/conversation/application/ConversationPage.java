package com.echomind.saas.conversation.application;

import com.echomind.saas.conversation.domain.ConversationSummary;
import java.util.List;

public record ConversationPage(List<ConversationSummary> items, String nextCursor) {
}
