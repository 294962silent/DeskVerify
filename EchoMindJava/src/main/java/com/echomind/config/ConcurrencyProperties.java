package com.echomind.config;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "echomind.concurrency")
public class ConcurrencyProperties {

    private Pool rag = new Pool(8, 16, 500, Duration.ofSeconds(60));
    private Pool agent = new Pool(8, 16, 200, Duration.ofSeconds(60));
    private Pool async = new Pool(4, 8, 500, Duration.ofSeconds(60));

    @PostConstruct
    void validate() {
        validatePool(rag, "rag");
        validatePool(agent, "agent");
        validatePool(async, "async");
    }

    private static void validatePool(Pool pool, String name) {
        if (pool == null) {
            throw new IllegalStateException("echomind.concurrency." + name + " must be configured");
        }
        if (pool.getCoreSize() < 1) {
            throw new IllegalStateException(
                    "echomind.concurrency." + name + ".core-size must be >= 1");
        }
        if (pool.getMaxSize() < pool.getCoreSize()) {
            throw new IllegalStateException(
                    "echomind.concurrency." + name + ".max-size must be >= core-size");
        }
        if (pool.getQueueCapacity() < 0) {
            throw new IllegalStateException(
                    "echomind.concurrency." + name + ".queue-capacity must not be negative");
        }
        if (pool.getKeepAlive() == null
                || pool.getKeepAlive().isZero()
                || pool.getKeepAlive().isNegative()) {
            throw new IllegalStateException(
                    "echomind.concurrency." + name + ".keep-alive must be positive");
        }
    }

    public Pool getRag() {
        return rag;
    }

    public void setRag(Pool rag) {
        this.rag = rag;
    }

    public Pool getAgent() {
        return agent;
    }

    public void setAgent(Pool agent) {
        this.agent = agent;
    }

    public Pool getAsync() {
        return async;
    }

    public void setAsync(Pool async) {
        this.async = async;
    }

    public static class Pool {
        private int coreSize;
        private int maxSize;
        private int queueCapacity;
        private Duration keepAlive = Duration.ofSeconds(60);

        public Pool() {
        }

        public Pool(int coreSize, int maxSize, int queueCapacity, Duration keepAlive) {
            this.coreSize = coreSize;
            this.maxSize = maxSize;
            this.queueCapacity = queueCapacity;
            this.keepAlive = keepAlive;
        }

        public int getCoreSize() {
            return coreSize;
        }

        public void setCoreSize(int coreSize) {
            this.coreSize = coreSize;
        }

        public int getMaxSize() {
            return maxSize;
        }

        public void setMaxSize(int maxSize) {
            this.maxSize = maxSize;
        }

        public int getQueueCapacity() {
            return queueCapacity;
        }

        public void setQueueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
        }

        public Duration getKeepAlive() {
            return keepAlive;
        }

        public void setKeepAlive(Duration keepAlive) {
            this.keepAlive = keepAlive;
        }
    }
}
