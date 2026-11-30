package com.echomind.saas.rag.cache;

import com.echomind.redis.CacheMetrics;
import com.echomind.redis.RedisAvailability;
import com.echomind.saas.rag.domain.KnowledgeRetrievalResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

public final class RedisRagCache implements RagCache {

    private static final Logger LOGGER = LoggerFactory.getLogger(RedisRagCache.class);

    private static final DefaultRedisScript<Long> SAFE_RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            else
              return 0
            end
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final RagCacheProperties properties;
    private final CacheMetrics metrics;
    private final RedisAvailability availability;

    public RedisRagCache(
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            RagCacheProperties properties,
            CacheMetrics metrics) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.metrics = metrics;
        this.availability = new RedisAvailability(
                properties.getBreakerFailureThreshold(),
                properties.getBreakerOpenDuration());
    }

    @Override
    public Optional<KnowledgeRetrievalResult> get(String key) {
        if (!properties.isEnabled() || redis == null) {
            return Optional.empty();
        }
        if (!availability.allowRequest()) {
            degraded("circuit_open");
            return Optional.empty();
        }
        try {
            String json = redis.opsForValue().get(key);
            availability.recordSuccess();
            if (json == null) {
                metrics.increment("rag_cache_miss_total");
                return Optional.empty();
            }
            CachedRetrieval cached = objectMapper.readValue(json, CachedRetrieval.class);
            metrics.increment("rag_cache_hit_total");
            return Optional.of(cached.toResult(cached.query(), 0));
        } catch (DataAccessException exception) {
            availability.recordFailure();
            degraded("redis_error");
            return Optional.empty();
        } catch (JsonProcessingException exception) {
            metrics.increment("rag_cache_corrupt_total");
            deleteQuietly(key);
            return Optional.empty();
        }
    }

    @Override
    public void put(String key, KnowledgeRetrievalResult result, Duration ttl) {
        if (!properties.isEnabled() || redis == null) {
            return;
        }
        if (!availability.allowRequest()) {
            degraded("circuit_open");
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(CachedRetrieval.from(result));
            redis.opsForValue().set(key, json, ttl);
            availability.recordSuccess();
        } catch (JsonProcessingException exception) {
            metrics.increment("rag_cache_serialization_failure_total");
            LOGGER.warn("rag_cache_serialization_failed key={}", key);
        } catch (DataAccessException exception) {
            availability.recordFailure();
            degraded("redis_error");
        }
    }

    @Override
    public boolean tryLock(String key, String token, Duration ttl) {
        if (!properties.isEnabled() || redis == null) {
            throw new CacheUnavailableException("rag cache disabled", null);
        }
        if (!availability.allowRequest()) {
            degraded("circuit_open");
            throw new CacheUnavailableException("rag cache circuit open", null);
        }
        try {
            Boolean acquired = redis.opsForValue()
                    .setIfAbsent(RagCacheKey.lockKey(key), token, ttl);
            availability.recordSuccess();
            return Boolean.TRUE.equals(acquired);
        } catch (DataAccessException exception) {
            availability.recordFailure();
            degraded("redis_error");
            throw new CacheUnavailableException("rag cache lock failed", exception);
        }
    }

    @Override
    public void unlock(String key, String token) {
        if (!properties.isEnabled() || redis == null) {
            return;
        }
        try {
            redis.execute(SAFE_RELEASE, List.of(RagCacheKey.lockKey(key)), token);
        } catch (DataAccessException exception) {
            availability.recordFailure();
            degraded("redis_error");
        }
    }

    private void degraded(String reason) {
        metrics.increment("redis_cache_degraded_total", "cache", "rag", "reason", reason);
    }

    private void deleteQuietly(String key) {
        try {
            redis.delete(key);
        } catch (DataAccessException ignored) {
            // the entry will expire
        }
    }
}
