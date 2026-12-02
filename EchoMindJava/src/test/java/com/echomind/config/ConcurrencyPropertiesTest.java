package com.echomind.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class ConcurrencyPropertiesTest {

    @Test
    void defaultsAreIsolatedAndValid() {
        ConcurrencyProperties properties = new ConcurrencyProperties();
        properties.validate();

        assertThat(properties.getRag().getCoreSize()).isEqualTo(8);
        assertThat(properties.getRag().getMaxSize()).isEqualTo(16);
        assertThat(properties.getRag().getQueueCapacity()).isEqualTo(500);
        assertThat(properties.getAgent().getCoreSize()).isEqualTo(8);
        assertThat(properties.getAgent().getMaxSize()).isEqualTo(16);
        assertThat(properties.getAsync().getCoreSize()).isEqualTo(4);
    }

    @Test
    void rejectsMaxSizeBelowCoreSize() {
        ConcurrencyProperties properties = new ConcurrencyProperties();
        properties.getRag().setCoreSize(16);
        properties.getRag().setMaxSize(8);

        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rag.max-size");
    }

    @Test
    void rejectsNegativeQueueAndZeroKeepAlive() {
        ConcurrencyProperties properties = new ConcurrencyProperties();
        properties.getAgent().setQueueCapacity(-1);
        assertThatThrownBy(properties::validate)
                .hasMessageContaining("agent.queue-capacity");

        ConcurrencyProperties keepAlive = new ConcurrencyProperties();
        keepAlive.getAsync().setKeepAlive(Duration.ZERO);
        assertThatThrownBy(keepAlive::validate)
                .hasMessageContaining("async.keep-alive");
    }
}
