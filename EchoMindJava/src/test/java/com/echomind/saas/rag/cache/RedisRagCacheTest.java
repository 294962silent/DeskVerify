package com.echomind.saas.rag.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.echomind.intent.IntentCacheProperties;
import com.echomind.intent.IntentCategory;
import com.echomind.intent.IntentResult;
import com.echomind.intent.RedisIntentCache;
import com.echomind.intent.UrgencyLevel;
import com.echomind.redis.CacheMetrics;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.rag.application.KnowledgeDocumentRepository;
import com.echomind.saas.rag.domain.KnowledgeChunk;
import com.echomind.saas.rag.domain.KnowledgeCitation;
import com.echomind.saas.rag.domain.KnowledgeRetrievalResult;
import com.echomind.saas.rag.domain.KnowledgeVisibility;
import com.echomind.saas.rag.domain.RetrievalHit;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
class RedisRagCacheTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379)
            .withCommand("redis-server", "--requirepass", "test-pass");

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private ObjectMapper objectMapper;
    private CacheMetrics metrics;

    @BeforeEach
    void setUp() {
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration(
                REDIS.getHost(), REDIS.getMappedPort(6379));
        configuration.setPassword("test-pass");
        factory = new LettuceConnectionFactory(configuration);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        objectMapper = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        metrics = new CacheMetrics(new SimpleMeterRegistry());
    }

    @AfterEach
    void tearDown() {
        if (factory != null) {
            factory.destroy();
        }
    }

    @Test
    void roundTripsRetrievalResultWithoutEmbeddings() {
        RagCacheProperties properties = properties();
        RedisRagCache cache = new RedisRagCache(redis, objectMapper, properties, metrics);
        KnowledgeRetrievalResult result = result(false, List.of());

        cache.put("cache-key", result, Duration.ofSeconds(30));
        Optional<KnowledgeRetrievalResult> cached = cache.get("cache-key");

        assertThat(cached).isPresent();
        assertThat(cached.orElseThrow().cacheHit()).isTrue();
        assertThat(cached.orElseThrow().hits()).hasSize(1);
        assertThat(cached.orElseThrow().hits().getFirst().chunk().embedding()).isEmpty();
        assertThat(cached.orElseThrow().citations().getFirst().documentTitle())
                .isEqualTo("Title");
    }

    @Test
    void negativeResultIsStoredAsARealValue() {
        RagCacheProperties properties = properties();
        RedisRagCache cache = new RedisRagCache(redis, objectMapper, properties, metrics);
        cache.put("empty-key", result(true, List.of()), Duration.ofSeconds(30));

        Optional<KnowledgeRetrievalResult> cached = cache.get("empty-key");

        assertThat(cached).isPresent();
        assertThat(cached.orElseThrow().hits()).isEmpty();
        assertThat(cached.orElseThrow().cacheHit()).isTrue();
    }

    @Test
    void entryExpiresAfterTtl() throws InterruptedException {
        RagCacheProperties properties = properties();
        RedisRagCache cache = new RedisRagCache(redis, objectMapper, properties, metrics);
        cache.put("short-key", result(false, List.of()), Duration.ofMillis(50));

        Thread.sleep(120);

        assertThat(cache.get("short-key")).isEmpty();
    }

    @Test
    void lockIsExclusiveAndSafeToRelease() {
        RagCacheProperties properties = properties();
        RedisRagCache cache = new RedisRagCache(redis, objectMapper, properties, metrics);

        assertThat(cache.tryLock("lock-key", "token-a", Duration.ofSeconds(5))).isTrue();
        assertThat(cache.tryLock("lock-key", "token-b", Duration.ofSeconds(5))).isFalse();

        cache.unlock("lock-key", "token-b");
        assertThat(cache.tryLock("lock-key", "token-b", Duration.ofSeconds(5))).isFalse();

        cache.unlock("lock-key", "token-a");
        assertThat(cache.tryLock("lock-key", "token-b", Duration.ofSeconds(5))).isTrue();
    }

    @Test
    void epochStoreFallsBackToDatabaseWhenRedisKeyIsMissing() {
        KnowledgeDocumentRepository repository = mock(KnowledgeDocumentRepository.class);
        when(repository.currentEpoch(any())).thenReturn(3L, 4L);
        RagCacheProperties properties = properties();
        RagEpochStore store = new RagEpochStore(redis, repository, properties, metrics);
        TenantId tenant = new TenantId("tenant-a");

        assertThat(store.current(tenant)).isEqualTo(3);
        assertThat(store.current(tenant)).isEqualTo(3);
        verify(repository, times(1)).currentEpoch(tenant);

        redis.delete("dv:rag:epoch:tenant-a");

        assertThat(store.current(tenant)).isEqualTo(4);
        verify(repository, times(2)).currentEpoch(tenant);

        store.publishCommitted(tenant, 5);
        assertThat(store.current(tenant)).isEqualTo(5);
    }

    @Test
    void intentCacheRoundTripsAndIsolatesTenants() {
        IntentCacheProperties properties = new IntentCacheProperties();
        properties.validate();
        RedisIntentCache cache = new RedisIntentCache(
                redis, objectMapper, properties, metrics);
        IntentResult result = new IntentResult(
                IntentCategory.REFUND,
                0.9,
                UrgencyLevel.LOW,
                "billing",
                Map.of("order_id", List.of("order-1")),
                "reason",
                10,
                Map.of("llm", 0.9));

        cache.put("tenant-a", "我要退款", List.of(), result);

        assertThat(cache.get("tenant-a", "我要退款", List.of())).isEqualTo(result);
        assertThat(cache.get("tenant-b", "我要退款", List.of())).isNull();
    }

    private static RagCacheProperties properties() {
        RagCacheProperties properties = new RagCacheProperties();
        properties.validate();
        return properties;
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
}
