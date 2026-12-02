package com.echomind.saas.identity.application;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "echomind.auth")
public class AuthProperties {

    private Duration accessTokenTtl = Duration.ofMinutes(15);
    private Duration refreshTokenTtl = Duration.ofDays(7);
    private Duration refreshRetention = Duration.ofDays(30);
    private String refreshCleanupCron = "0 17 3 * * *";

    @PostConstruct
    public void validate() {
        requirePositive(accessTokenTtl, "access-token-ttl");
        requirePositive(refreshTokenTtl, "refresh-token-ttl");
        requirePositive(refreshRetention, "refresh-retention");
        if (refreshTokenTtl.compareTo(accessTokenTtl) <= 0) {
            throw new IllegalArgumentException("refresh-token-ttl must exceed access-token-ttl");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("echomind.auth." + name + " must be positive");
        }
    }

    public Duration getAccessTokenTtl() {
        return accessTokenTtl;
    }

    public void setAccessTokenTtl(Duration accessTokenTtl) {
        this.accessTokenTtl = accessTokenTtl;
    }

    public Duration getRefreshTokenTtl() {
        return refreshTokenTtl;
    }

    public void setRefreshTokenTtl(Duration refreshTokenTtl) {
        this.refreshTokenTtl = refreshTokenTtl;
    }

    public Duration getRefreshRetention() {
        return refreshRetention;
    }

    public void setRefreshRetention(Duration refreshRetention) {
        this.refreshRetention = refreshRetention;
    }

    public String getRefreshCleanupCron() {
        return refreshCleanupCron;
    }

    public void setRefreshCleanupCron(String refreshCleanupCron) {
        this.refreshCleanupCron = refreshCleanupCron;
    }
}
