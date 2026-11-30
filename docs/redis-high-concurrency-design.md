# DeskVerify Redis 高并发架构设计方案

> **目标**：面向多实例横向扩展与高并发场景，在**不破坏多租户 ACL 隔离与 MySQL 强一致事务边界**的前提下，将已部署的 Redis 7 正式接入核心读/控流链路。

> **实现状态（2026-11-30）**：Module A/B 已落地；Module C 的缓存/意图观测已覆盖。实现与验证见[实验报告](experiments/REDIS_HIGH_CONCURRENCY_VALIDATION.md)第 11–12 节；可选的“跨实例短期会话上下文”未实现。

---

## 1. 职责边界：什么放 Redis，什么必须留 MySQL

| 能力 | 存储引擎 | 原因 |
|---|---|---|
| **多租户分布式限流** | **Redis 7（Lua 脚本）** | 跨实例共享配额，防止单个大租户打爆 LLM 额度与 BGE ONNX 线程池 |
| **热点检索与意图缓存** | **Redis 7（版本化 Key）** | 扛高频重复 FAQ 读并发，降低 MySQL 全文检索与 ONNX 推理压力 |
| **跨实例短期会话上下文** | **Redis 7（可选演进）** | 多实例无状态部署时共享最近 N 轮对话历史 |
| **工单状态机 / 幂等键 / Outbox / 租约围栏** | **继续留 MySQL 8.4** | 强依赖本地 ACID 同事务原子提交，避免数据库与 Redis 双写不一致 |

---

## 2. 模块 A：多租户分布式限流（Redis + Lua 滑动窗口）

### 2.1 接入点与 Key 规范
- **接入点**：在 `/chat` 和 `/api/v1/knowledge/search` 入口（JWT 解析出 `ActorScope` 之后、进入 RAG/LLM 之前）执行限流拦截。
- **Key 格式**：`dv:rl:{endpoint}:{tenant_id}`（例如 `dv:rl:chat:acme`）。
- **默认配额**（可按租户配置）：如每分钟 60 次对话、120 次检索。

### 2.2 原子 Lua 脚本（滑动窗口 ZSET）
用单次 Lua 脚本保证“清理过期记录 + 统计窗口请求数 + 写入当前请求 + 续期 TTL”原子执行，避免多实例并发竞态：

```lua
local key = KEYS[1]
local now = tonumber(ARGV[1])
local window_ms = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])
local member = ARGV[4]

redis.call('ZREMRANGEBYSCORE', key, 0, now - window_ms)
local count = redis.call('ZCARD', key)
if count >= limit then
  return {0, count}
end
redis.call('ZADD', key, now, member)
redis.call('PEXPIRE', key, window_ms)
return {1, count + 1}
```

### 2.3 触发行为与降级
- **超限**：直接返回 `HTTP 429 Too Many Requests` + `Retry-After` 响应头，不消耗任何 LLM Token 或 ONNX 计算资源。
- **Redis 不可用降级**：`catch (RedisConnectionFailureException)` 时**不阻断正常业务**，自动回退到进程内有界计数器（保守阈值），并在日志/监控打点 `redis_ratelimit_degraded`。

---

## 3. 模块 B：版本化热点检索与意图分布式缓存

### 3.1 意图识别缓存（替代单机 `ConcurrentHashMap`）
- **改造点**：将 `IntentRecognizer` 里的进程内 `cache` 抽为 `IntentCache` 接口，提供 `RedisIntentCache`（默认启用）与 `LocalIntentCache`（Redis 不可用时降级）。
- **Key 格式**：`dv:intent:{tenant_id}:{sha256(normalized_msg + recent_history)}`
- **TTL**：`300s + random(0, 60s)`（加随机抖动防缓存雪崩）。

### 3.2 版本化 RAG 热点检索缓存（天然零缓存一致性问题）
- **核心痛点**：如果缓存 Key 只按 `query` 存，文档从 v1 升级到 v2 或修改客户权限时，删缓存失败就会读到旧政策或越权数据。
- **版本化 Key 设计**：
  `dv:rag:{tenant_id}:{acl_fingerprint}:{active_version_epoch}:{embedding_model}:{topK}:{sha256(query)}`
  - `acl_fingerprint`：区分 `ADMIN / OPERATOR / CUSTOMER:{customer_id}`，**绝不跨租户、跨客户共享缓存**。
  - `active_version_epoch`：该租户最近一次文档发布/退役的时间戳或自增版本号（每次 `publish` 事务提交后递增 `dv:rag:epoch:{tenant_id}`）。
  - **效果**：文档一旦发布新版本，新请求自动拼出新的 `epoch`，**旧缓存瞬间自然失效**，彻底绕开“先删缓存还是先改库”的双写一致性难题。
- **三大经典缓存防护**：
  - **防雪崩**：基础 TTL 300 秒 + 随机抖动 0~60 秒。
  - **防穿透**：空结果也写短 TTL 占位缓存（30 秒），防恶意无意义查询反复击穿 MySQL。
  - **防击穿**：同一热点 Key 未命中时，使用轻量分布式互斥锁 `SET dv:lock:{key} 1 NX PX 3000` 或本地 SingleFlight 合并回源。

---

## 4. 异常降级与可观测性矩阵

| 异常场景 | 降级行为 | 观测信号 |
|---|---|---|
| Redis 连接超时 / 宕机（限流） | 回退进程内本地限流 | `degraded_modes` / 监控指标 `redis_ratelimit_degraded` |
| Redis 连接超时 / 宕机（缓存） | 直接穿透走 MySQL + ONNX 正常链路 | 监控指标 `redis_cache_degraded`，不影响正确性 |
| Redis 缓存命中 | 跳过 MySQL 全文 + ONNX 向量计算 | Trace 记录 `rag_cache_hit = true`，P95 延迟显著下降 |

---

## 5. 最小可落地代码改动清单（若需立即实现）

1. **新增限流组件**：
   - `com.echomind.saas.ratelimit.TenantRateLimiter`（接口）
   - `com.echomind.saas.ratelimit.RedisTenantRateLimiter`（Lua 脚本 + 本地降级）
   - 在 `ChatController` / `KnowledgeRagController` 接入拦截。
2. **改造意图缓存**：
   - `com.echomind.intent.IntentRecognizer` 注入 `StringRedisTemplate`（带超时保护与本地 fallback）。
3. **新增版本化检索缓存**：
   - `KnowledgeRetrievalService` 外层包一层 `CachedKnowledgeRetrieval` 装饰器，在 `KnowledgeIngestionService.publish` 后递增租户 `epoch`。
4. **单元测试与验证**：
   - 限流超限返回 429、跨租户配额互不影响、Redis 断连自动降级放行；
   - 文档发布 v1→v2 后 `epoch` 递增、旧缓存绝不命中、跨客户 ACL 绝不串缓存。
