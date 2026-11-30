package com.echomind.saas.rag.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import com.echomind.saas.rag.application.EmbeddingProvider;
import com.echomind.saas.rag.application.KnowledgeRetrievalService;
import com.echomind.saas.rag.application.KnowledgeSearchScope;
import com.echomind.saas.rag.domain.KnowledgeChunk;
import com.echomind.saas.rag.domain.KnowledgeCitation;
import com.echomind.saas.rag.domain.KnowledgeRetrievalResult;
import com.echomind.saas.rag.domain.KnowledgeVisibility;
import com.echomind.saas.rag.domain.RetrievalHit;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CachedKnowledgeRetrievalTest {

    private KnowledgeRetrievalService delegate;
    private FakeRagCache cache;
    private FakeEpochs epochs;
    private CachedKnowledgeRetrieval retrieval;

    @BeforeEach
    void setUp() {
        RagCacheProperties properties = new RagCacheProperties();
        properties.setLockWait(Duration.ofMillis(20));
        properties.validate();
        delegate = mock(KnowledgeRetrievalService.class);
        EmbeddingProvider embeddings = mock(EmbeddingProvider.class);
        when(embeddings.modelName()).thenReturn("model");
        cache = new FakeRagCache();
        epochs = new FakeEpochs();
        retrieval = new CachedKnowledgeRetrieval(
                delegate,
                embeddings,
                cache,
                epochs,
                properties,
                new SimpleMeterRegistry());
    }

    @Test
    void firstRequestMissesAndSecondRequestHitsWithoutCallingOrigin() {
        when(delegate.search(anyString(), anyInt(), any())).thenReturn(result(false, List.of()));

        KnowledgeRetrievalResult first = retrieval.search("refund", 3, tenantActor());
        KnowledgeRetrievalResult second = retrieval.search("refund", 3, tenantActor());

        assertThat(first.cacheHit()).isFalse();
        assertThat(second.cacheHit()).isTrue();
        assertThat(cache.values).hasSize(1);
        assertThat(cache.ttls).singleElement().satisfies(ttl ->
                assertThat(ttl.toMillis()).isBetween(300_000L, 360_000L));
        verify(delegate, times(1)).search(anyString(), anyInt(), any());
    }

    @Test
    void emptyResultUsesNegativeTtl() {
        when(delegate.search(anyString(), anyInt(), any())).thenReturn(result(true, List.of()));

        retrieval.search("missing", 3, tenantActor());

        assertThat(cache.ttls).singleElement().satisfies(ttl ->
                assertThat(ttl.toMillis()).isBetween(30_000L, 35_000L));
        KnowledgeRetrievalResult second = retrieval.search("missing", 3, tenantActor());
        assertThat(second.hits()).isEmpty();
        assertThat(second.cacheHit()).isTrue();
        verify(delegate, times(1)).search(anyString(), anyInt(), any());
    }

    @Test
    void degradedResultIsNotCached() {
        when(delegate.search(anyString(), anyInt(), any()))
                .thenReturn(result(false, List.of("embedding_unavailable")));

        retrieval.search("refund", 3, tenantActor());
        retrieval.search("refund", 3, tenantActor());

        assertThat(cache.values).isEmpty();
        verify(delegate, times(2)).search(anyString(), anyInt(), any());
    }

    @Test
    void epochChangeProducesANewKey() {
        when(delegate.search(anyString(), anyInt(), any())).thenReturn(result(false, List.of()));

        retrieval.search("refund", 3, tenantActor());
        epochs.epoch = 2;
        retrieval.search("refund", 3, tenantActor());

        assertThat(cache.keys.stream().distinct()).hasSize(2);
        verify(delegate, times(2)).search(anyString(), anyInt(), any());
    }

    @Test
    void customerScopesUseDifferentKeys() {
        when(delegate.search(anyString(), anyInt(), any())).thenReturn(result(false, List.of()));

        retrieval.search("refund", 3, customerActor("customer-a"));
        retrieval.search("refund", 3, customerActor("customer-b"));

        assertThat(cache.keys.stream().distinct()).hasSize(2);
        verify(delegate, times(2)).search(anyString(), anyInt(), any());
    }

    @Test
    void cacheUnavailableFallsThroughToOrigin() {
        cache.unavailable = true;
        when(delegate.search(anyString(), anyInt(), any())).thenReturn(result(false, List.of()));

        KnowledgeRetrievalResult result = retrieval.search("refund", 3, tenantActor());

        assertThat(result.cacheHit()).isFalse();
        assertThat(cache.values).isEmpty();
        verify(delegate, times(1)).search(anyString(), anyInt(), any());
    }

    @Test
    void lockContentionWaitsThenFallsThrough() {
        cache.contended = true;
        when(delegate.search(anyString(), anyInt(), any())).thenReturn(result(false, List.of()));

        KnowledgeRetrievalResult result = retrieval.search("refund", 3, tenantActor());

        assertThat(result.cacheHit()).isFalse();
        verify(delegate, times(1)).search(anyString(), anyInt(), any());
    }

    @Test
    void cacheHitUsesRequestedQuery() {
        KnowledgeSearchScope scope = KnowledgeSearchScope.from(tenantActor());
        String key = RagCacheKey.build(scope, 1, "model", 3, "refund");
        cache.values.put(key, result(false, List.of()));

        KnowledgeRetrievalResult result = retrieval.search("  REFUND ", 3, tenantActor());

        assertThat(result.query()).isEqualTo("  REFUND ");
        assertThat(result.cacheHit()).isTrue();
        verify(delegate, times(0)).search(anyString(), anyInt(), any());
    }

    private static KnowledgeRetrievalResult result(boolean empty, List<String> degraded) {
        if (empty) {
            return new KnowledgeRetrievalResult(
                    "query", List.of(), List.of(), degraded, 5);
        }
        KnowledgeChunk chunk = new KnowledgeChunk(
                "chunk-1",
                "doc-1",
                1,
                0,
                "Title",
                "content",
                null,
                "section",
                "heading",
                0,
                10,
                "a".repeat(64),
                KnowledgeVisibility.TENANT,
                null,
                new double[]{1.0});
        RetrievalHit hit = new RetrievalHit(chunk, 1.0, 0.5, 1, 2, 0.03, 0.9);
        KnowledgeCitation citation = new KnowledgeCitation(
                "citation-1", "chunk-1", "doc-1", "Title", 1,
                null, "section", "heading", "content", 0, 10, 0.9);
        return new KnowledgeRetrievalResult(
                "query", List.of(hit), List.of(citation), degraded, 5);
    }

    private static ActorScope tenantActor() {
        return new ActorScope(
                new UserId("user-1"),
                new TenantId("tenant-a"),
                Set.of(ActorRole.SUPPORT_AGENT),
                Set.of(),
                "request-1");
    }

    private static ActorScope customerActor(String customerId) {
        return new ActorScope(
                new UserId("customer-1"),
                new TenantId("tenant-a"),
                Set.of(ActorRole.CUSTOMER),
                Set.of(customerId),
                "request-1");
    }

    private static final class FakeEpochs implements RagEpochProvider {
        private long epoch = 1;

        @Override
        public long current(TenantId tenantId) {
            return epoch;
        }

        @Override
        public void publishCommitted(TenantId tenantId, long epoch) {
            this.epoch = epoch;
        }
    }

    private static final class FakeRagCache implements RagCache {
        private final Map<String, KnowledgeRetrievalResult> values = new LinkedHashMap<>();
        private final List<String> keys = new ArrayList<>();
        private final List<Duration> ttls = new ArrayList<>();
        private final Map<String, String> locks = new HashMap<>();
        private boolean unavailable;
        private boolean contended;

        @Override
        public Optional<KnowledgeRetrievalResult> get(String key) {
            keys.add(key);
            if (unavailable) {
                return Optional.empty();
            }
            return Optional.ofNullable(values.get(key)).map(value -> value.withCacheHit(true));
        }

        @Override
        public void put(String key, KnowledgeRetrievalResult result, Duration ttl) {
            if (unavailable) {
                return;
            }
            values.put(key, result);
            ttls.add(ttl);
        }

        @Override
        public boolean tryLock(String key, String token, Duration ttl) {
            if (unavailable) {
                throw new CacheUnavailableException("redis down", null);
            }
            if (contended) {
                return false;
            }
            locks.put(key, token);
            return true;
        }

        @Override
        public void unlock(String key, String token) {
            locks.remove(key, token);
        }
    }
}
