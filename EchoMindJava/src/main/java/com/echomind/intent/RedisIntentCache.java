package com.echomind.intent;

import com.echomind.redis.CacheMetrics;
import com.echomind.redis.RedisAvailability;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

public final class RedisIntentCache implements IntentCache {

    private static final Logger LOGGER = LoggerFactory.getLogger(RedisIntentCache.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final IntentCacheProperties properties;
    private final LocalIntentCache local;
    private final CacheMetrics metrics;
    private final RedisAvailability availability;

    public RedisIntentCache(
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            IntentCacheProperties properties,
            CacheMetrics metrics) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.local = new LocalIntentCache(properties);
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.availability = new RedisAvailability(
                properties.getBreakerFailureThreshold(),
                properties.getBreakerOpenDuration());
    }

    @Override
    public IntentResult get(
            String tenantId, String message, List<Map<String, String>> history) {
        if (!properties.isEnabled() || redis == null) {
            return local.get(tenantId, message, history);
        }
        if (!availability.allowRequest()) {
            degraded("circuit_open");
            return local.get(tenantId, message, history);
        }

        String key = key(tenantId, message, history);
        try {
            String json = redis.opsForValue().get(key);
            availability.recordSuccess();
            if (json == null) {
                metrics.increment("intent_cache_miss_total");
                return null;
            }
            IntentResult result = objectMapper.readValue(json, IntentResult.class);
            metrics.increment("intent_cache_hit_total");
            return result;
        } catch (DataAccessException exception) {
            availability.recordFailure();
            degraded("redis_error");
            return local.get(tenantId, message, history);
        } catch (JsonProcessingException exception) {
            metrics.increment("intent_cache_corrupt_total");
            deleteQuietly(key);
            return null;
        }
    }

    @Override
    public void put(
            String tenantId,
            String message,
            List<Map<String, String>> history,
            IntentResult result) {
        local.put(tenantId, message, history, result);
        if (!properties.isEnabled() || redis == null) {
            return;
        }
        if (!availability.allowRequest()) {
            degraded("circuit_open");
            return;
        }

        String key = key(tenantId, message, history);
        try {
            String json = objectMapper.writeValueAsString(result);
            redis.opsForValue().set(key, json, ttl());
            availability.recordSuccess();
        } catch (JsonProcessingException exception) {
            metrics.increment("intent_cache_serialization_failure_total");
            LOGGER.warn("intent_cache_serialization_failed key={}", key);
        } catch (DataAccessException exception) {
            availability.recordFailure();
            degraded("redis_error");
        }
    }

    private Duration ttl() {
        long baseMillis = Math.max(1, properties.getTtl().toMillis());
        long jitterMillis = properties.getJitter().toMillis();
        long ttlMillis = jitterMillis <= 0
                ? baseMillis
                : baseMillis + ThreadLocalRandom.current().nextLong(jitterMillis + 1);
        return Duration.ofMillis(ttlMillis);
    }

    private String key(
            String tenantId, String message, List<Map<String, String>> history) {
        return IntentCacheKey.key(
                tenantId, properties.getRecognizerVersion(), message, history);
    }

    private void degraded(String reason) {
        metrics.increment("redis_cache_degraded_total", "cache", "intent", "reason", reason);
    }

    private void deleteQuietly(String key) {
        try {
            redis.delete(key);
        } catch (DataAccessException ignored) {
            // the entry will expire
        }
    }
}
