package com.echomind.saas.conversation.application;

import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ConversationMaintenance {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConversationMaintenance.class);

    private final ConversationRepository repository;
    private final Duration staleAfter;

    public ConversationMaintenance(
            ConversationRepository repository,
            @Value("${echomind.conversation.stale-pending-minutes:10}") long stalePendingMinutes) {
        if (stalePendingMinutes < 1) {
            throw new IllegalArgumentException(
                    "echomind.conversation.stale-pending-minutes must be >= 1");
        }
        this.repository = repository;
        this.staleAfter = Duration.ofMinutes(stalePendingMinutes);
    }

    @Scheduled(fixedDelayString = "${echomind.conversation.cleanup-interval-ms:300000}")
    public void failStalePending() {
        int updated = repository.markStalePending(Instant.now().minus(staleAfter));
        if (updated > 0) {
            LOGGER.warn("conversation_stale_pending_failed count={}", updated);
        }
    }
}
