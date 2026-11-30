package com.echomind.saas.rag.domain;

import java.util.List;

public record KnowledgeRetrievalResult(
        String query,
        List<RetrievalHit> hits,
        List<KnowledgeCitation> citations,
        List<String> degradedModes,
        long latencyMs,
        boolean cacheHit
) {
    public KnowledgeRetrievalResult {
        hits = List.copyOf(hits);
        citations = List.copyOf(citations);
        degradedModes = List.copyOf(degradedModes);
    }

    public KnowledgeRetrievalResult(
            String query,
            List<RetrievalHit> hits,
            List<KnowledgeCitation> citations,
            List<String> degradedModes,
            long latencyMs) {
        this(query, hits, citations, degradedModes, latencyMs, false);
    }

    public KnowledgeRetrievalResult withLatency(long latencyMs) {
        return new KnowledgeRetrievalResult(
                query, hits, citations, degradedModes, latencyMs, cacheHit);
    }

    public KnowledgeRetrievalResult withCacheHit(boolean cacheHit) {
        return new KnowledgeRetrievalResult(
                query, hits, citations, degradedModes, latencyMs, cacheHit);
    }
}
