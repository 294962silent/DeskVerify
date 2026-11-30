package com.echomind.saas.rag.cache;

import com.echomind.redis.CacheMetrics;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.rag.application.EmbeddingProvider;
import com.echomind.saas.rag.application.KnowledgeRetrieval;
import com.echomind.saas.rag.application.KnowledgeRetrievalService;
import com.echomind.saas.rag.application.KnowledgeSearchScope;
import com.echomind.saas.rag.domain.KnowledgeRetrievalResult;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public class CachedKnowledgeRetrieval implements KnowledgeRetrieval {

    private final KnowledgeRetrievalService delegate;
    private final EmbeddingProvider embeddings;
    private final RagCache cache;
    private final RagEpochProvider epochs;
    private final RagCacheProperties properties;
    private final CacheMetrics metrics;

    public CachedKnowledgeRetrieval(
            KnowledgeRetrievalService delegate,
            EmbeddingProvider embeddings,
            RagCache cache,
            RagEpochProvider epochs,
            RagCacheProperties properties,
            MeterRegistry meterRegistry) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.embeddings = Objects.requireNonNull(embeddings, "embeddings");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.epochs = Objects.requireNonNull(epochs, "epochs");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.metrics = new CacheMetrics(Objects.requireNonNull(meterRegistry, "meterRegistry"));
    }

    @Override
    public KnowledgeRetrievalResult search(String query, int topK, ActorScope actor) {
        if (!properties.isEnabled()
                || query == null || query.isBlank()
                || topK < 1 || topK > 20
                || actor == null) {
            return delegate.search(query, topK, actor);
        }

        Instant started = Instant.now();
        KnowledgeSearchScope scope = KnowledgeSearchScope.from(actor);
        long epoch = epochs.current(actor.tenantId());
        String key = RagCacheKey.build(
                scope, epoch, embeddings.modelName(), topK, query);

        Optional<KnowledgeRetrievalResult> cached = cache.get(key);
        if (cached.isPresent() && cached.get().degradedModes().isEmpty()) {
            return cachedResult(cached.get(), query, started);
        }
        if (cached.isPresent()) {
            metrics.increment("rag_cache_skipped_degraded_total");
        }

        String token = UUID.randomUUID().toString();
        boolean locked;
        try {
            locked = cache.tryLock(key, token, properties.getLockTtl());
        } catch (CacheUnavailableException exception) {
            metrics.increment("redis_cache_degraded_total",
                    "cache", "rag", "reason", "unavailable");
            return originAndCache(key, query, topK, actor);
        }
        if (!locked) {
            return awaitOrOrigin(key, query, topK, actor, started);
        }

        try {
            Optional<KnowledgeRetrievalResult> doubleChecked = cache.get(key);
            if (doubleChecked.isPresent() && doubleChecked.get().degradedModes().isEmpty()) {
                return cachedResult(doubleChecked.get(), query, started);
            }
            return originAndCache(key, query, topK, actor);
        } finally {
            cache.unlock(key, token);
        }
    }

    private KnowledgeRetrievalResult awaitOrOrigin(
            String key, String query, int topK, ActorScope actor, Instant started) {
        metrics.increment("rag_cache_lock_wait_total");
        long deadline = System.nanoTime() + properties.getLockWait().toNanos();
        while (System.nanoTime() < deadline) {
            Optional<KnowledgeRetrievalResult> waited = cache.get(key);
            if (waited.isPresent() && waited.get().degradedModes().isEmpty()) {
                return cachedResult(waited.get(), query, started);
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        metrics.increment("rag_cache_lock_timeout_total");
        return originAndCache(key, query, topK, actor);
    }

    private KnowledgeRetrievalResult originAndCache(
            String key, String query, int topK, ActorScope actor) {
        KnowledgeRetrievalResult fresh = delegate.search(query, topK, actor);
        if (fresh.degradedModes().isEmpty()) {
            cache.put(key, fresh, ttlFor(fresh));
        } else {
            metrics.increment("rag_cache_skipped_degraded_total");
        }
        return fresh;
    }

    private KnowledgeRetrievalResult cachedResult(
            KnowledgeRetrievalResult cached, String query, Instant started) {
        long latencyMs = Duration.between(started, Instant.now()).toMillis();
        return new KnowledgeRetrievalResult(
                query,
                cached.hits(),
                cached.citations(),
                cached.degradedModes(),
                latencyMs,
                true);
    }

    private Duration ttlFor(KnowledgeRetrievalResult result) {
        boolean empty = result.hits().isEmpty();
        Duration base = empty ? properties.getNegativeTtl() : properties.getTtl();
        Duration jitter = empty ? properties.getNegativeJitter() : properties.getJitter();
        long baseMillis = Math.max(1, base.toMillis());
        long jitterMillis = jitter.toMillis();
        if (jitterMillis <= 0) {
            return Duration.ofMillis(baseMillis);
        }
        return Duration.ofMillis(
                baseMillis + ThreadLocalRandom.current().nextLong(jitterMillis + 1));
    }
}
