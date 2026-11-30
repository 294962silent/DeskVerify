package com.echomind.saas.rag.cache;

import static org.assertj.core.api.Assertions.assertThat;

import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.rag.application.KnowledgeSearchScope;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RagCacheKeyTest {

    private static final TenantId TENANT = new TenantId("tenant-a");

    @Test
    void tenantWideKeyIncludesEpochModelAndTopK() {
        KnowledgeSearchScope scope = new KnowledgeSearchScope(TENANT, true, Set.of());

        String key = RagCacheKey.build(scope, 7, "bge-model", 3, "退款政策");

        assertThat(key)
                .startsWith("dv:rag:tenant-a:tenant:7:bge-model:3:")
                .hasSizeGreaterThan(80);
    }

    @Test
    void customerScopesAreIsolatedAndOrderInsensitive() {
        KnowledgeSearchScope first = new KnowledgeSearchScope(
                TENANT, false, Set.of("customer-b", "customer-a"));
        KnowledgeSearchScope reordered = new KnowledgeSearchScope(
                TENANT, false, Set.of("customer-a", "customer-b"));
        KnowledgeSearchScope other = new KnowledgeSearchScope(
                TENANT, false, Set.of("customer-c"));

        String firstKey = RagCacheKey.build(first, 1, "model", 5, "refund");
        String reorderedKey = RagCacheKey.build(reordered, 1, "model", 5, "refund");
        String otherKey = RagCacheKey.build(other, 1, "model", 5, "refund");

        assertThat(firstKey).isEqualTo(reorderedKey);
        assertThat(firstKey).isNotEqualTo(otherKey);
        assertThat(firstKey).contains("customers-");
    }

    @Test
    void queryNormalizationSharesKeyButDifferentQueryDoesNot() {
        KnowledgeSearchScope scope = new KnowledgeSearchScope(TENANT, true, Set.of());

        String normalized = RagCacheKey.build(scope, 1, "model", 3, "  REFUND   Policy ");
        String plain = RagCacheKey.build(scope, 1, "model", 3, "refund policy");
        String different = RagCacheKey.build(scope, 1, "model", 3, "refund");

        assertThat(normalized).isEqualTo(plain);
        assertThat(normalized).isNotEqualTo(different);
    }

    @Test
    void lockKeyUsesDedicatedPrefix() {
        String key = "dv:rag:tenant-a:tenant:1:model:3:abc";

        assertThat(RagCacheKey.lockKey(key)).isEqualTo("dv:lock:" + key);
    }
}
