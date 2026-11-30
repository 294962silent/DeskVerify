package com.echomind.saas.rag.cache;

import com.echomind.redis.CacheMetrics;
import com.echomind.saas.rag.application.EmbeddingProvider;
import com.echomind.saas.rag.application.KnowledgeDocumentRepository;
import com.echomind.saas.rag.application.KnowledgeRetrieval;
import com.echomind.saas.rag.application.KnowledgeRetrievalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RagCacheProperties.class)
public class RagCacheConfiguration {

    @Bean
    RagCache ragCache(
            ObjectProvider<StringRedisTemplate> redis,
            ObjectMapper objectMapper,
            RagCacheProperties properties,
            ObjectProvider<MeterRegistry> meterRegistry) {
        return new RedisRagCache(
                redis.getIfAvailable(),
                objectMapper,
                properties,
                new CacheMetrics(meterRegistry.getIfAvailable(SimpleMeterRegistry::new)));
    }

    @Bean
    RagEpochProvider ragEpochProvider(
            ObjectProvider<StringRedisTemplate> redis,
            KnowledgeDocumentRepository repository,
            RagCacheProperties properties,
            ObjectProvider<MeterRegistry> meterRegistry) {
        return new RagEpochStore(
                redis.getIfAvailable(),
                repository,
                properties,
                new CacheMetrics(meterRegistry.getIfAvailable(SimpleMeterRegistry::new)));
    }

    @Bean
    @Primary
    KnowledgeRetrieval cachedKnowledgeRetrieval(
            KnowledgeRetrievalService delegate,
            EmbeddingProvider embeddings,
            RagCache cache,
            RagEpochProvider epochs,
            RagCacheProperties properties,
            ObjectProvider<MeterRegistry> meterRegistry) {
        return new CachedKnowledgeRetrieval(
                delegate,
                embeddings,
                cache,
                epochs,
                properties,
                meterRegistry.getIfAvailable(SimpleMeterRegistry::new));
    }
}
