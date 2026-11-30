package com.echomind.saas.ratelimit;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
public class RateLimitWebConfig implements WebMvcConfigurer {

    private final ObjectProvider<RateLimitInterceptor> interceptor;

    public RateLimitWebConfig(ObjectProvider<RateLimitInterceptor> interceptor) {
        this.interceptor = interceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        RateLimitInterceptor value = interceptor.getIfAvailable();
        if (value != null) {
            registry.addInterceptor(value)
                    .addPathPatterns("/chat", "/api/v1/knowledge/search");
        }
    }
}
