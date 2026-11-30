package com.echomind.saas.rag.cache;

import com.echomind.redis.CacheMetrics;
import com.echomind.redis.RedisAvailability;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.rag.application.KnowledgeDocumentRepository;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

public final class RagEpochStore implements RagEpochProvider {

    private final StringRedisTemplate redis;
    private final KnowledgeDocumentRepository repository;
    private final RagCacheProperties properties;
    private final CacheMetrics metrics;
    private final RedisAvailability availability;

    public RagEpochStore(
            StringRedisTemplate redis,
            KnowledgeDocumentRepository repository,
            RagCacheProperties properties,
            CacheMetrics metrics) {
        this.redis = redis;
        this.repository = Objects.requireNonNull(repository, "repository");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.availability = new RedisAvailability(
                properties.getBreakerFailureThreshold(),
                properties.getBreakerOpenDuration());
    }

    @Override
    public long current(TenantId tenantId) {
        Objects.requireNonNull(tenantId, "tenantId");
        if (redis != null && properties.isEnabled()) {
            if (!availability.allowRequest()) {
                degraded("circuit_open");
            } else {
                try {
                    String value = redis.opsForValue().get(key(tenantId));
                    availability.recordSuccess();
                    if (value != null) {
                        try {
                            metrics.increment("rag_epoch_cache_hit_total");
                            return Long.parseLong(value);
                        } catch (NumberFormatException exception) {
                            deleteQuietly(key(tenantId));
                        }
                    }
                } catch (DataAccessException exception) {
                    availability.recordFailure();
                    degraded("redis_error");
                }
            }
        }

        long epoch = repository.currentEpoch(tenantId);
        metrics.increment("rag_epoch_refresh_total");
        if (redis != null && properties.isEnabled() && availability.allowRequest()) {
            try {
                redis.opsForValue().set(
                        key(tenantId), Long.toString(epoch), properties.getEpochTtl());
                availability.recordSuccess();
            } catch (DataAccessException exception) {
                availability.recordFailure();
                degraded("redis_error");
            }
        }
        return epoch;
    }

    @Override
    public void publishCommitted(TenantId tenantId, long epoch) {
        if (redis == null || !properties.isEnabled()) {
            return;
        }
        if (!availability.allowRequest()) {
            degraded("circuit_open");
            return;
        }
        try {
            redis.opsForValue().set(
                    key(tenantId), Long.toString(epoch), properties.getEpochTtl());
            availability.recordSuccess();
            metrics.increment("rag_epoch_publish_total");
        } catch (DataAccessException exception) {
            availability.recordFailure();
            degraded("redis_error");
        }
    }

    private static String key(TenantId tenantId) {
        return "dv:rag:epoch:" + tenantId.value();
    }

    private void degraded(String reason) {
        metrics.increment("redis_cache_degraded_total", "cache", "epoch", "reason", reason);
    }

    private void deleteQuietly(String key) {
        try {
            redis.delete(key);
        } catch (DataAccessException ignored) {
            // the entry will expire
        }
    }
}
