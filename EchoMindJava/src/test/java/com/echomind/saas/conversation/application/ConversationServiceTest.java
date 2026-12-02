package com.echomind.saas.conversation.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.echomind.saas.conversation.domain.ConversationMessageView;
import com.echomind.saas.conversation.domain.ConversationSummary;
import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

class ConversationServiceTest {

    private final ConversationRepository repository = mock(ConversationRepository.class);
    private final ConversationService service = new ConversationService(repository, new ObjectMapper());
    private final ActorScope actor = new ActorScope(
            new UserId("user-1"),
            new TenantId("tenant-a"),
            Set.of(ActorRole.CUSTOMER),
            Set.of("customer-1"),
            "request-1");

    @Test
    void beginCreatesConversationAndPendingUserMessage() {
        when(repository.findOwned(any(), any(), anyString())).thenReturn(Optional.empty());

        service.begin(actor, "conv-1", "  请帮我  查询退款进度  ", "req-1");

        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        verify(repository).create(
                eq(actor.tenantId()), eq(actor.userId()), eq("conv-1"), title.capture(), any());
        assertThat(title.getValue()).isEqualTo("请帮我 查询退款进度");
        verify(repository).touch(eq(actor.tenantId()), eq("conv-1"), any());

        ArgumentCaptor<String> role = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> status = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(repository).insertMessage(
                eq(actor.tenantId()),
                eq("conv-1"),
                eq(actor.userId()),
                anyString(),
                role.capture(),
                status.capture(),
                content.capture(),
                eq("req-1"),
                eq(null),
                eq(null),
                eq(null),
                any());
        assertThat(role.getValue()).isEqualTo("USER");
        assertThat(status.getValue()).isEqualTo("PENDING");
        assertThat(content.getValue()).isEqualTo("  请帮我  查询退款进度  ");
    }

    @Test
    void beginRejectsConversationOwnedByAnotherUser() {
        when(repository.findOwned(any(), any(), anyString())).thenReturn(Optional.empty());
        doThrow(new DuplicateKeyException("duplicate"))
                .when(repository)
                .create(any(), any(), anyString(), anyString(), any());

        assertThatThrownBy(() -> service.begin(actor, "conv-foreign", "hello", "req-1"))
                .isInstanceOf(ConversationNotFoundException.class);
    }

    @Test
    void completeTurnMarksUserMessageAndPersistsAssistant() {
        service.completeTurn(
                actor,
                "conv-1",
                "req-1",
                "answer",
                "refund",
                "billing",
                List.of(Map.of("citation_id", "c1", "document_title", "Policy")));

        verify(repository).updateUserMessageStatus(
                eq(actor.tenantId()), eq("conv-1"), eq("req-1"), eq("COMPLETED"));
        ArgumentCaptor<String> citations = ArgumentCaptor.forClass(String.class);
        verify(repository).insertMessage(
                eq(actor.tenantId()),
                eq("conv-1"),
                eq(actor.userId()),
                anyString(),
                eq("ASSISTANT"),
                eq("COMPLETED"),
                eq("answer"),
                eq("req-1"),
                eq("refund"),
                eq("billing"),
                citations.capture(),
                any());
        assertThat(citations.getValue()).contains("citation_id");
        verify(repository).touch(eq(actor.tenantId()), eq("conv-1"), any());
    }

    @Test
    void historyReturnsChronologicalPageAndCursor() {
        Instant t1 = Instant.parse("2026-12-02T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-02T10:01:00Z");
        Instant t3 = Instant.parse("2026-12-02T10:02:00Z");
        when(repository.findOwned(any(), any(), anyString())).thenReturn(Optional.of(
                new ConversationSummary("conv-1", "Title", "OPEN", 3, t3, t1)));
        when(repository.messages(any(), anyString(), any(), any(), anyInt())).thenReturn(List.of(
                message("m3", t3),
                message("m2", t2),
                message("m1", t1)));

        ConversationHistory history = service.history(actor, "conv-1", 2, null);

        assertThat(history.items()).extracting(ConversationMessageView::messageId)
                .containsExactly("m2", "m3");
        ConversationCursor.Cursor cursor = ConversationCursor.decode(history.nextCursor());
        assertThat(cursor.at()).isEqualTo(t2);
        assertThat(cursor.id()).isEqualTo("m2");
    }

    @Test
    void historyRejectsForeignConversation() {
        when(repository.findOwned(any(), any(), anyString())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.history(actor, "conv-foreign", 20, null))
                .isInstanceOf(ConversationNotFoundException.class);
    }

    @Test
    void invalidLimitAndCursorAreRejected() {
        assertThatThrownBy(() -> service.list(actor, 0, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.list(actor, 20, "not-base64"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ConversationMessageView message(String id, Instant createdAt) {
        return new ConversationMessageView(
                id, "USER", "COMPLETED", id, "req", null, null, null, createdAt);
    }
}
