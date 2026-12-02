package com.echomind.config;

import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConcurrencyProperties.class)
public class TaskExecutorConfiguration {

    @Bean(name = "ragTaskExecutor")
    ThreadPoolTaskExecutor ragTaskExecutor(ConcurrencyProperties properties) {
        return executor("rag-", properties.getRag());
    }

    @Bean(name = "agentTaskExecutor")
    ThreadPoolTaskExecutor agentTaskExecutor(ConcurrencyProperties properties) {
        return executor("agent-", properties.getAgent());
    }

    @Bean(name = "taskExecutor")
    @Primary
    ThreadPoolTaskExecutor taskExecutor(ConcurrencyProperties properties) {
        return executor("async-", properties.getAsync());
    }

    private static ThreadPoolTaskExecutor executor(
            String threadNamePrefix, ConcurrencyProperties.Pool pool) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(pool.getCoreSize());
        executor.setMaxPoolSize(pool.getMaxSize());
        executor.setQueueCapacity(pool.getQueueCapacity());
        executor.setKeepAliveSeconds((int) Math.max(1, pool.getKeepAlive().toSeconds()));
        executor.setThreadNamePrefix(threadNamePrefix);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        return executor;
    }
}
