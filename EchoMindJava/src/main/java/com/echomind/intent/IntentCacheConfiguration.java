package com.echomind.intent;

import com.echomind.redis.CacheMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(IntentCacheProperties.class)
public class IntentCacheConfiguration {

    @Bean
    IntentCache intentCache(
            ObjectProvider<StringRedisTemplate> redis,
            ObjectMapper objectMapper,
            IntentCacheProperties properties,
            ObjectProvider<MeterRegistry> meterRegistry) {
        return new RedisIntentCache(
                redis.getIfAvailable(),
                objectMapper,
                properties,
                new CacheMetrics(meterRegistry.getIfAvailable(SimpleMeterRegistry::new)));
    }
}
