package com.echomind.intent;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "echomind.intent-cache")
public class IntentCacheProperties {

    private boolean enabled = true;
    private Duration ttl = Duration.ofMinutes(5);
    private Duration jitter = Duration.ofSeconds(60);
    private String recognizerVersion = "v1";
    private int maxLocalEntries = 1000;
    private int breakerFailureThreshold = 3;
    private Duration breakerOpenDuration = Duration.ofSeconds(5);

    @PostConstruct
    public void validate() {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalStateException("echomind.intent-cache.ttl must be positive");
        }
        if (jitter == null || jitter.isNegative()) {
            throw new IllegalStateException("echomind.intent-cache.jitter must not be negative");
        }
        if (recognizerVersion == null || recognizerVersion.isBlank()) {
            throw new IllegalStateException(
                    "echomind.intent-cache.recognizer-version must be configured");
        }
        if (maxLocalEntries < 1) {
            throw new IllegalStateException(
                    "echomind.intent-cache.max-local-entries must be >= 1");
        }
        if (breakerFailureThreshold < 1) {
            throw new IllegalStateException(
                    "echomind.intent-cache.breaker-failure-threshold must be >= 1");
        }
        if (breakerOpenDuration == null
                || breakerOpenDuration.isZero()
                || breakerOpenDuration.isNegative()) {
            throw new IllegalStateException(
                    "echomind.intent-cache.breaker-open-duration must be positive");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getTtl() {
        return ttl;
    }

    public void setTtl(Duration ttl) {
        this.ttl = ttl;
    }

    public Duration getJitter() {
        return jitter;
    }

    public void setJitter(Duration jitter) {
        this.jitter = jitter;
    }

    public String getRecognizerVersion() {
        return recognizerVersion;
    }

    public void setRecognizerVersion(String recognizerVersion) {
        this.recognizerVersion = recognizerVersion;
    }

    public int getMaxLocalEntries() {
        return maxLocalEntries;
    }

    public void setMaxLocalEntries(int maxLocalEntries) {
        this.maxLocalEntries = maxLocalEntries;
    }

    public int getBreakerFailureThreshold() {
        return breakerFailureThreshold;
    }

    public void setBreakerFailureThreshold(int breakerFailureThreshold) {
        this.breakerFailureThreshold = breakerFailureThreshold;
    }

    public Duration getBreakerOpenDuration() {
        return breakerOpenDuration;
    }

    public void setBreakerOpenDuration(Duration breakerOpenDuration) {
        this.breakerOpenDuration = breakerOpenDuration;
    }
}
