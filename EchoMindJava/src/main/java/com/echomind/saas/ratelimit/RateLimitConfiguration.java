package com.echomind.saas.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RateLimitProperties.class)
public class RateLimitConfiguration {

    @Bean
    RateLimitRedisStore rateLimitRedisStore(
            ObjectProvider<RedisProperties> redisProperties,
            RateLimitProperties properties) {
        return new LettuceRateLimitRedisStore(
                redisProperties.getIfAvailable(RedisProperties::new),
                properties.getRedisTimeout());
    }

    @Bean
    LocalTenantRateLimiter localTenantRateLimiter(RateLimitProperties properties) {
        return new LocalTenantRateLimiter(properties);
    }

    @Bean
    TenantRateLimiter tenantRateLimiter(
            RateLimitRedisStore store,
            LocalTenantRateLimiter fallback,
            RateLimitProperties properties,
            ObjectProvider<MeterRegistry> meterRegistry) {
        return new RedisTenantRateLimiter(
                properties,
                store,
                fallback,
                meterRegistry.getIfAvailable(SimpleMeterRegistry::new));
    }

    @Bean
    RateLimitInterceptor rateLimitInterceptor(TenantRateLimiter limiter) {
        return new RateLimitInterceptor(limiter);
    }
}
