package com.echomind.saas.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
class LettuceRateLimitRedisStoreTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379)
            .withCommand("redis-server", "--requirepass", "test-pass");

    private LettuceRateLimitRedisStore store;

    @BeforeEach
    void setUp() {
        RedisProperties properties = new RedisProperties();
        properties.setHost(REDIS.getHost());
        properties.setPort(REDIS.getMappedPort(6379));
        properties.setPassword("test-pass");
        store = new LettuceRateLimitRedisStore(properties, Duration.ofSeconds(2));
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void admitsExactlyLimitUnderConcurrentLoad() throws Exception {
        int limit = 50;
        int total = 200;
        ExecutorService executor = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < total; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return store.evaluate(
                            "dv:rl:chat:concurrency",
                            60_000,
                            limit,
                            UUID.randomUUID().toString()).allowed();
                }));
            }
            start.countDown();

            long allowed = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(10, TimeUnit.SECONDS)) {
                    allowed++;
                }
            }
            assertThat(allowed).isEqualTo(limit);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void isolatesTenants() {
        for (String tenant : List.of("tenant-a", "tenant-b")) {
            int allowed = 0;
            for (int i = 0; i < 5; i++) {
                if (store.evaluate(
                        "dv:rl:chat:" + tenant,
                        60_000,
                        3,
                        UUID.randomUUID().toString()).allowed()) {
                    allowed++;
                }
            }
            assertThat(allowed).isEqualTo(3);
        }
    }

    @Test
    void returnsRetryAfterWhenLimitExceeded() {
        String key = "dv:rl:chat:retry-" + UUID.randomUUID();
        assertThat(store.evaluate(key, 60_000, 2, "one").allowed()).isTrue();
        assertThat(store.evaluate(key, 60_000, 2, "two").allowed()).isTrue();

        RateLimitRedisStore.RateLimitReply rejected = store.evaluate(key, 60_000, 2, "three");

        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterMillis()).isPositive();
    }

    @Test
    void windowExpires() throws InterruptedException {
        String key = "dv:rl:chat:window-" + UUID.randomUUID();
        assertThat(store.evaluate(key, 100, 1, "one").allowed()).isTrue();
        assertThat(store.evaluate(key, 100, 1, "two").allowed()).isFalse();

        Thread.sleep(150);

        assertThat(store.evaluate(key, 100, 1, "three").allowed()).isTrue();
    }
}
