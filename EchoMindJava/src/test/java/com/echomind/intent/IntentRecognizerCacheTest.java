package com.echomind.intent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.echomind.llm.LlmGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class IntentRecognizerCacheTest {

    @Test
    void secondRecognitionForTheSameTenantSkipsTheLlm() {
        LlmGateway gateway = mock(LlmGateway.class);
        when(gateway.chat(anyString(), anyString(), anyDouble(), anyInt()))
                .thenReturn("{\"intent\":\"refund\",\"confidence\":0.9,\"reasoning\":\"x\"}");
        IntentCacheProperties properties = new IntentCacheProperties();
        properties.validate();
        IntentRecognizer recognizer = new IntentRecognizer(
                gateway,
                new ObjectMapper(),
                new LocalIntentCache(properties));

        IntentResult first = recognizer.recognize("我要退款", List.of(), "tenant-a");
        IntentResult second = recognizer.recognize("我要退款", List.of(), "tenant-a");

        assertThat(first.intent()).isEqualTo(second.intent());
        assertThat(second.latencyMs()).isGreaterThanOrEqualTo(0);
        verify(gateway, times(1)).chat(anyString(), anyString(), anyDouble(), anyInt());

        recognizer.recognize("我要退款", List.of(), "tenant-b");
        verify(gateway, times(2)).chat(anyString(), anyString(), anyDouble(), anyInt());
    }
}
