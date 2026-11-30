package com.echomind.llm;

import java.util.function.Supplier;

public interface LlmGateway {

    String chat(String systemPrompt, String userPrompt, double temperature, int maxTokens);

    default String chatWithFallback(
            String systemPrompt, String userPrompt, double temperature, int maxTokens,
            Supplier<String> localFallback) {
        return chat(systemPrompt, userPrompt, temperature, maxTokens);
    }
}
