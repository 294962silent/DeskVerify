package com.echomind.saas.identity.application;

import java.time.Instant;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RefreshTokenCleanup {

    private final RefreshTokenRepository repository;
    private final AuthProperties properties;

    public RefreshTokenCleanup(RefreshTokenRepository repository, AuthProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    @Scheduled(cron = "${echomind.auth.refresh-cleanup-cron:0 17 3 * * *}")
    public void deleteExpired() {
        Instant now = Instant.now();
        repository.deleteExpired(now, now.minus(properties.getRefreshRetention()));
    }
}
