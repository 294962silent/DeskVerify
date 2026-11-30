package com.echomind.saas.ratelimit;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.util.StringUtils;

public final class LettuceRateLimitRedisStore implements RateLimitRedisStore {

    private static final String SLIDING_WINDOW_SCRIPT = """
            local key = KEYS[1]
            local window_ms = tonumber(ARGV[1])
            local limit = tonumber(ARGV[2])
            local member = ARGV[3]

            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            redis.call('ZREMRANGEBYSCORE', key, 0, now - window_ms)
            local count = redis.call('ZCARD', key)
            if count >= limit then
              local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
              local retry_ms = window_ms
              if oldest[2] then
                retry_ms = math.max(1, tonumber(oldest[2]) + window_ms - now)
              end
              return {0, count, retry_ms}
            end
            redis.call('ZADD', key, now, member)
            redis.call('PEXPIRE', key, window_ms)
            return {1, count + 1, 0}
            """;

    private final RedisClient client;
    private volatile StatefulRedisConnection<String, String> connection;

    public LettuceRateLimitRedisStore(RedisProperties properties, Duration timeout) {
        Objects.requireNonNull(properties, "properties");
        Duration commandTimeout = timeout == null || timeout.isZero() || timeout.isNegative()
                ? Duration.ofMillis(250)
                : timeout;

        RedisURI.Builder uri = RedisURI.builder()
                .withHost(StringUtils.hasText(properties.getHost()) ? properties.getHost() : "localhost")
                .withPort(properties.getPort() > 0 ? properties.getPort() : 6379)
                .withDatabase(Math.max(0, properties.getDatabase()))
                .withTimeout(commandTimeout);
        if (properties.getSsl() != null && properties.getSsl().isEnabled()) {
            uri.withSsl(true);
        }
        if (StringUtils.hasText(properties.getUsername())
                && StringUtils.hasText(properties.getPassword())) {
            uri.withAuthentication(properties.getUsername(), properties.getPassword());
        } else if (StringUtils.hasText(properties.getPassword())) {
            uri.withPassword(properties.getPassword());
        }
        if (StringUtils.hasText(properties.getClientName())) {
            uri.withClientName(properties.getClientName());
        }

        this.client = RedisClient.create(uri.build());
        this.client.setOptions(ClientOptions.builder()
                .socketOptions(SocketOptions.builder()
                        .connectTimeout(commandTimeout)
                        .build())
                .timeoutOptions(TimeoutOptions.enabled(commandTimeout))
                .build());
    }

    @Override
    public RateLimitReply evaluate(String key, long windowMillis, long limit, String member) {
        try {
            List<Object> reply = connection().sync().eval(
                    SLIDING_WINDOW_SCRIPT,
                    ScriptOutputType.MULTI,
                    new String[]{key},
                    Long.toString(windowMillis),
                    Long.toString(limit),
                    member);
            if (reply == null || reply.size() < 2) {
                throw new RateLimitStoreException("unexpected rate limit reply: " + reply, null);
            }
            return new RateLimitReply(
                    asLong(reply.get(0)) == 1L,
                    asLong(reply.get(1)),
                    reply.size() > 2 ? asLong(reply.get(2)) : 0L);
        } catch (RateLimitStoreException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new RateLimitStoreException("rate limit redis command failed", exception);
        }
    }

    @PreDestroy
    public synchronized void close() {
        if (connection != null) {
            try {
                connection.close();
            } catch (RuntimeException ignored) {
                // shutting down; nothing useful to do
            }
            connection = null;
        }
        try {
            client.shutdown();
        } catch (RuntimeException ignored) {
            // shutting down; nothing useful to do
        }
    }

    private StatefulRedisConnection<String, String> connection() {
        StatefulRedisConnection<String, String> current = connection;
        if (current != null && current.isOpen()) {
            return current;
        }
        synchronized (this) {
            if (connection != null && connection.isOpen()) {
                return connection;
            }
            connection = client.connect();
            return connection;
        }
    }

    private static long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof byte[] bytes) {
            return Long.parseLong(new String(bytes, StandardCharsets.UTF_8));
        }
        return Long.parseLong(String.valueOf(value));
    }
}
