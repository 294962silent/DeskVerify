package com.echomind.saas.rag.cache;

import com.echomind.saas.rag.domain.KnowledgeChunk;
import com.echomind.saas.rag.domain.KnowledgeCitation;
import com.echomind.saas.rag.domain.KnowledgeRetrievalResult;
import com.echomind.saas.rag.domain.KnowledgeVisibility;
import com.echomind.saas.rag.domain.RetrievalHit;
import java.util.List;

record CachedRetrieval(
        String query,
        List<CachedHit> hits,
        List<KnowledgeCitation> citations,
        List<String> degradedModes
) {
    CachedRetrieval {
        hits = List.copyOf(hits);
        citations = List.copyOf(citations);
        degradedModes = List.copyOf(degradedModes);
    }

    static CachedRetrieval from(KnowledgeRetrievalResult result) {
        return new CachedRetrieval(
                result.query(),
                result.hits().stream().map(CachedHit::from).toList(),
                result.citations(),
                result.degradedModes());
    }

    KnowledgeRetrievalResult toResult(String requestedQuery, long latencyMs) {
        return new KnowledgeRetrievalResult(
                requestedQuery,
                hits.stream().map(CachedHit::toHit).toList(),
                citations,
                degradedModes,
                latencyMs,
                true);
    }

    record CachedHit(
            CachedChunk chunk,
            double lexicalScore,
            double vectorScore,
            int lexicalRank,
            int vectorRank,
            double rrfScore,
            double rerankScore
    ) {
        static CachedHit from(RetrievalHit hit) {
            return new CachedHit(
                    CachedChunk.from(hit.chunk()),
                    hit.lexicalScore(),
                    hit.vectorScore(),
                    hit.lexicalRank(),
                    hit.vectorRank(),
                    hit.rrfScore(),
                    hit.rerankScore());
        }

        RetrievalHit toHit() {
            return new RetrievalHit(
                    chunk.toChunk(),
                    lexicalScore,
                    vectorScore,
                    lexicalRank,
                    vectorRank,
                    rrfScore,
                    rerankScore);
        }
    }

    record CachedChunk(
            String chunkId,
            String documentId,
            int versionNumber,
            int chunkIndex,
            String documentTitle,
            String content,
            Integer pageNumber,
            String sectionTitle,
            String headingPath,
            int charStart,
            int charEnd,
            String checksum,
            KnowledgeVisibility visibility,
            String customerId
    ) {
        static CachedChunk from(KnowledgeChunk chunk) {
            return new CachedChunk(
                    chunk.chunkId(),
                    chunk.documentId(),
                    chunk.versionNumber(),
                    chunk.chunkIndex(),
                    chunk.documentTitle(),
                    chunk.content(),
                    chunk.pageNumber(),
                    chunk.sectionTitle(),
                    chunk.headingPath(),
                    chunk.charStart(),
                    chunk.charEnd(),
                    chunk.checksum(),
                    chunk.visibility(),
                    chunk.customerId());
        }

        KnowledgeChunk toChunk() {
            return new KnowledgeChunk(
                    chunkId,
                    documentId,
                    versionNumber,
                    chunkIndex,
                    documentTitle,
                    content,
                    pageNumber,
                    sectionTitle,
                    headingPath,
                    charStart,
                    charEnd,
                    checksum,
                    visibility,
                    customerId,
                    new double[0]);
        }
    }
}
