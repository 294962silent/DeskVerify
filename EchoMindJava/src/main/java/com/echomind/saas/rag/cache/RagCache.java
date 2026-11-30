package com.echomind.saas.rag.cache;

import com.echomind.saas.rag.domain.KnowledgeRetrievalResult;
import java.time.Duration;
import java.util.Optional;

public interface RagCache {

    Optional<KnowledgeRetrievalResult> get(String key);

    void put(String key, KnowledgeRetrievalResult result, Duration ttl);

    boolean tryLock(String key, String token, Duration ttl);

    void unlock(String key, String token);
}
