package com.echomind.saas.conversation.api;

import com.echomind.saas.conversation.application.ConversationHistory;
import com.echomind.saas.conversation.application.ConversationPage;
import com.echomind.saas.conversation.application.ConversationService;
import com.echomind.saas.conversation.domain.ConversationMessageView;
import com.echomind.saas.conversation.domain.ConversationSummary;
import com.echomind.saas.identity.domain.ActorScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/conversations")
public class ConversationController {

    private final ConversationService conversations;
    private final ObjectMapper objectMapper;

    public ConversationController(
            ConversationService conversations,
            ObjectMapper objectMapper) {
        this.conversations = conversations;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    public ConversationResponses.Page list(
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) String cursor,
            @AuthenticationPrincipal ActorScope actor) {
        ConversationPage page = conversations.list(actor, limit, cursor);
        return new ConversationResponses.Page(
                page.items().stream().map(this::summary).toList(),
                page.nextCursor());
    }

    @GetMapping("/{conversationId}/messages")
    public ConversationResponses.History messages(
            @PathVariable String conversationId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) String cursor,
            @AuthenticationPrincipal ActorScope actor) {
        ConversationHistory history = conversations.history(actor, conversationId, limit, cursor);
        return new ConversationResponses.History(
                history.conversationId(),
                history.title(),
                history.items().stream().map(this::message).toList(),
                history.nextCursor());
    }

    @DeleteMapping("/{conversationId}")
    public ResponseEntity<Void> delete(
            @PathVariable String conversationId,
            @AuthenticationPrincipal ActorScope actor) {
        conversations.delete(actor, conversationId);
        return ResponseEntity.noContent().build();
    }

    private ConversationResponses.Summary summary(ConversationSummary summary) {
        return new ConversationResponses.Summary(
                summary.conversationId(),
                summary.title(),
                summary.status(),
                summary.messageCount(),
                summary.lastMessageAt(),
                summary.createdAt());
    }

    private ConversationResponses.MessageView message(ConversationMessageView message) {
        return new ConversationResponses.MessageView(
                message.messageId(),
                message.role(),
                message.status(),
                message.content(),
                message.requestId(),
                message.intent(),
                message.agentType(),
                citations(message.citationsJson()),
                message.createdAt());
    }

    private JsonNode citations(String json) {
        if (json == null || json.isBlank()) {
            return emptyArray();
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception exception) {
            return emptyArray();
        }
    }

    private static ArrayNode emptyArray() {
        return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
    }
}
