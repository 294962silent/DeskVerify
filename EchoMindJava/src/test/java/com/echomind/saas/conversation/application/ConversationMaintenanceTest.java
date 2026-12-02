package com.echomind.saas.conversation.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ConversationMaintenanceTest {

    private final ConversationRepository repository = mock(ConversationRepository.class);

    @Test
    void marksPendingMessagesOlderThanThreshold() {
        when(repository.markStalePending(org.mockito.ArgumentMatchers.any())).thenReturn(2);
        Instant before = Instant.now();

        new ConversationMaintenance(repository, 10).failStalePending();

        ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
        verify(repository).markStalePending(cutoff.capture());
        assertThat(cutoff.getValue())
                .isBetween(before.minus(Duration.ofMinutes(11)), before.minus(Duration.ofMinutes(9)));
    }

    @Test
    void rejectsNonPositiveThreshold() {
        assertThatThrownBy(() -> new ConversationMaintenance(repository, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
