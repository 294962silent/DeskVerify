# Redis 高并发设计实验报告

Date: 2026-11-30

Branch: `release/v0.1.5-windows`

Design document: [`docs/redis-high-concurrency-design.md`](../redis-high-concurrency-design.md)

Harness: [`scripts/redis-design-lab/redis_lab.py`](../../scripts/redis-design-lab/redis_lab.py)

## 1. 目的与结论摘要

第 1–10 节是设计验证，不修改生产代码；Module A 的落地实现与验证见第 11 节，Module B/C 见第 12 节。

| 机制 | 结论 | 关键证据 |
| --- | --- | --- |
| Lua 滑动窗口原子性 | **成立，但依赖唯一 member** | 200 并发、limit=50 → 恰好 50 次准入，ZCARD=50 |
| 多租户 / 端点隔离 | **成立** | tenant-a、tenant-b 各自 3/5 准入 |
| 固定窗口 vs 滑动窗口 | **滑动窗口正确** | 边界前后固定窗口 10/10 准入，滑动窗口 5/10 |
| 版本化 Key 逻辑失效 | **成立** | epoch 1→2 后 100 次请求 0 次陈旧命中 |
| ACL 隔离 | **取决于 fingerprint 实现** | scope-based 3 个 scope → 3 次回源；role-only 会把 c2 的请求串到 c1 缓存 |
| 降级 | **文档方案不足** | 只捕获 `RedisConnectionFailureException` 会漏掉超时；Redis 挂起时每请求 2s；本地降级会把配额放大 N 倍 |
| 性能 | **不是瓶颈** | EVALSHA p50 0.65ms；50 并发 13.6k ops/s；20k 个窗口约 20.6 MiB |

本次共记录 **19 个问题/缺口**（含对照场景与实现细节，不全是设计错误）。其中 6 个会直接导致限流失效、陈旧数据或降级失效，建议在落地前先修订：

1. ZSET member 不唯一（`ActorScope.requestId` 是 JWT `jti`，同一 token 的所有请求都相同）。
2. 客户端传入 `now`，多实例时钟偏差会破坏滑动窗口。
3. epoch key 被 evict 后 `INCR` 重新得到 1，旧缓存重新命中。
4. publish 成功但 epoch INCR 失败，陈旧数据持续整个 TTL。
5. 只捕获 `RedisConnectionFailureException` 漏掉超时（Spring 映射为 `QueryTimeoutException`）。
6. 角色级 ACL fingerprint 会跨客户串缓存。

## 2. 环境与方法

- Redis 7.4.12，Docker `redis:7-alpine`，Windows 11 + WSL2 后端，端口 `127.0.0.1:6390`。
- Python 3.13，实验脚本自带最小 RESP2 客户端，无第三方依赖。
- 应用侧版本：Spring Boot 3.5.0、Spring Data Redis 3.5.0、Lettuce 6.5.5。
- Origin 用可配置延迟（5–50ms）的模拟检索器代替 MySQL + BGE ONNX；不启动 Spring 应用。
- Redis 配置：`--save "" --appendonly no`，仅用于实验；每个 suite 开始前 `FLUSHDB`。
- Redis 客户端超时：实验默认 5s；降级场景显式使用 0.5s，以缩短实验时间；生产配置为 `application.yml` 中的 `2s`。
- 计时为 Windows 宿主机经 Docker 端口映射的本机回环，绝对值会高于 Linux 生产环境，趋势和相对差异有效。

复现：

```bash
docker run -d --name deskverify-redis-lab \
  -p 127.0.0.1:6390:6379 redis:7-alpine \
  redis-server --requirepass lab-pass --save "" --appendonly no

python scripts/redis-design-lab/redis_lab.py all
```

输出标记：`[OK]` 设计预期成立；`[GAP]` 复现出的设计缺口；`[NOTE]` 环境观察；`[FAIL]` 实验脚本失败。

## 3. 模块 A：多租户分布式限流

### 3.1 实验结果

| 场景 | 结果 | 判定 |
| --- | --- | --- |
| 200 并发、limit=50、唯一随机 member | 50 准入，ZCARD=50，耗时 146ms | 原子性成立 |
| 200 并发、member 固定为 `same-member` | **200 全部准入**，ZCARD=1 | 限流失效 |
| 200 并发、member 用毫秒时间戳 | **200 全部准入**，ZCARD=23 | 限流失效 |
| 同一 request id 在 t=5s 重试 | 返回 `[1,2]`，但 ZCARD=1；t=10.001s 的第三个请求仍被拒 | 配额被续期 |
| 幂等 member 变体 | `[1,1]`、`[1,1]`、`[1,2]`、`[1,2]` | 不续期、不虚报 |
| 慢 5s 的实例 + 正常实例 | 6 秒内准入 10 次（配额 5/10s） | 超发 |
| 快 5s 的实例 + 正常实例 | 逻辑 t=11s 仍 0 准入，t=15s 才准入 | 过度拦截 |
| Lua 内使用服务端 `TIME` | 10 次请求恰好 5 次准入 | 时钟偏差失效 |
| 429 Retry-After | 立即拒绝 59999ms；1.1s 后 58897ms | 可精确计算 |
| 文档原脚本的拒绝返回 | `[0, 1]`，没有 oldest score | 无法直接生成 Retry-After |
| 固定窗口边界 | t=9.999s 和 t=10.001s 各 5 次，10/10 准入 | 边界突发 |
| 滑动窗口边界 | 同样两批请求，仅 5/10 准入 | 正确 |
| TTL | 准入后 2000ms；拒绝后 998ms；2.2s 后 key 不存在 | 正确 |
| 租户隔离 | tenant-a 3/5，tenant-b 3/5 | 正确 |
| 非法配置 | window=0 → 5/5 准入；limit=0/-1 → 0/5 | 配置 footgun |
| 内存 | 60 条 ZSET 1080 bytes；10k 租户 × 2 端点 ≈ 20.6 MiB | 可接受 |

### 3.2 关键发现

#### A1. member 必须唯一，不能直接用 `ActorScope.requestId`（严重）

文档的 `ARGV[4]` 只写了 `member`，没有规定生成方式。实验表明：

- member 固定时，`ZADD` 反复覆盖同一个成员，`ZCARD` 永远是 1，`count >= limit` 永远不成立，**200 次请求全部放行**。
- 用毫秒时间戳作为 member，200 个并发请求只产生 23 个成员，同样全部放行。

当前代码里 `ActorScope.requestId` 来自 JWT 的 `jti`：

```java
// JwtActorScopeConverter.java:28-31
String requestId = jwt.getId() == null || jwt.getId().isBlank()
        ? java.util.UUID.randomUUID().toString()
        : jwt.getId();
```

`jti` 标识的是**令牌**，不是单次 HTTP 请求；同一 token 的多个请求会共享同一个 `jti`。如果限流器在 JWT 解析后、进入 RAG/LLM 前用 `actor.requestId()` 作为 member，同一 token 的所有请求会折叠成一个 ZSET 成员，限流形同虚设。

建议：

- 每次准入生成新的 `UUID.randomUUID()` 作为 member；
- 若需要“同一业务请求重试不重复计费”，用独立的幂等键（request-scoped idempotency key），并用下面的幂等脚本，而不是 JWT `jti`；
- 不要用时间戳、用户 ID、租户 ID 或 token 作为 member。

#### A2. 客户端传入 `now` 会被时钟偏差破坏（严重）

文档脚本用 `ARGV[1]` 作为当前时间。多实例部署时，即使 NTP 正常也可能有几十毫秒偏差；实验用 ±5s 放大：

- **慢时钟超发**：慢 5s 的实例写入的 score 偏小，6 秒后正常实例的 `now - window` 已经越过这些 score，提前删除，造成 5/10s 配额在 6 秒内准入 10 次。
- **快时钟过度拦截**：快 5s 的实例写入未来 score，正常实例在逻辑 t=11s 仍看到这些条目，直到 t=15s 才释放，用户被多拦截 5 秒。

Redis 7 的 Lua 可以调用 `TIME`，实验已验证：

```lua
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
```

用服务端时间后，10 次请求在 limit=5 下恰好 5 次准入，客户端时钟不再参与。代价是脚本变成非确定性，但 Redis 7 默认 effects replication 可以正确处理；如果目标版本低于 Redis 7，需要单独验证。

#### A3. 文档脚本无法生成 Retry-After

文档要求超限返回 `429 + Retry-After`，但脚本拒绝时只返回 `{0, count}`，没有最老条目的 score。实现者要么猜一个 `window`，要么再发一次 `ZRANGE key 0 0 WITHSCORES`，多一次 RTT 且仍有竞态。

建议在拒绝分支返回 `retry_ms`：

```lua
local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
local retry_ms = window_ms
if oldest[2] then
  retry_ms = math.max(1, tonumber(oldest[2]) + window_ms - now)
end
return {0, count, retry_ms}
```

HTTP 层用 `Retry-After: ceil(retry_ms / 1000)`，最小 1 秒。实验值：立即拒绝 59999ms，1.1s 后 58897ms。

#### A4. 重试续期与计数虚报

文档脚本在准入时无条件 `ZADD`。如果同一个 request id 被重试，且当时 `count < limit`，`ZADD` 会把 score 刷新到当前时间：

- t=0 的请求在 t=5s 重试，score 从 0 变成 5000；
- 它本应在 t=10s 过期，实际保留到 t=15s；
- 重试返回 `[1,2]`，但 ZCARD 仍是 1，计数被虚报。

如果 member 是“每次尝试唯一”的 UUID，这个问题不存在；如果要用稳定 request id 支持幂等重试，应使用 `ZADD NX` 语义并且不要虚报计数。实验中的幂等脚本返回 `[1,1]`、`[1,1]`、`[1,2]`、`[1,2]`，符合预期。

#### A5. 配置校验

- `window=0`：`PEXPIRE key 0` 立即删除 key，每次请求都看到空窗口，**5/5 全部放行**。
- `limit=0` 或负数：`count >= limit` 恒真，全部拒绝。

建议在配置加载时校验 `window_ms > 0 && limit > 0`，并把租户配额限制在合理上限，避免运营配置误操作。

## 4. 模块 B：版本化 RAG 缓存

### 4.1 实验结果

| 场景 | 结果 | 判定 |
| --- | --- | --- |
| 无 epoch 的朴素 key，发布后不删缓存 | 100/100 陈旧，回源 1 次 | 依赖删除成功 |
| 朴素 key，发布后成功 DEL | 100/100 新数据，回源 2 次 | 删除成功才正确 |
| 版本化 key，epoch 1→2 | 旧 key 仍存在，但 100/100 新数据，0 陈旧 | 逻辑失效成立 |
| epoch key 被 evict 后 INCR | 重新得到 epoch=1，重建 key 与旧 key 相同，命中 v1 | **陈旧数据** |
| epoch 缺失时从持久化值初始化 | miss，返回 v2 | 修复方式成立 |
| publish 成功但 INCR 失败 | 100/100 陈旧，持续 TTL（304s） | **陈旧窗口** |
| 100 个查询预热后发布 1 篇文档 | 第二轮 0 次回源；发布后 +100 次回源 | 全租户缓存抖动 |
| scope-based ACL（tenant-wide / c1 / c2） | 3 个 scope → 3 次回源，互不串 | 正确 |
| role-only ACL（两个 OPERATOR） | c2 命中 c1 的结果，回源 1 次 | **越权泄漏** |
| 多客户集合 | scope-based key 不同；role-only 相同 | 必须用完整集合 |
| 缓存 degraded 结果 | 恢复后 100/100 仍返回 degraded，持续 304s | 质量冻结 |
| 负缓存 sentinel | 1000 次空结果 → 1 次回源 | 正确 |
| 负缓存空字符串 | 空串在 truthiness 判断中等于 miss | 需用 sentinel |
| 无锁击穿 | 100 并发冷 key → 100 次回源，119ms | 击穿 |
| 有锁击穿 | 100 并发 → 1 次回源，128ms，99 次等待命中 | 正确 |
| lock TTL 50ms + origin 200ms | 3 次回源 | TTL 过短 |
| lock TTL 500ms + origin 200ms | 1 次回源 | 需大于 p99 |
| 朴素 DEL 释放锁 | 锁过期后 B 获得，A DEL 删除 B 的锁，C 又能获得 | 需 token 校验 |
| token 校验释放 | compare-and-delete 返回 0，C 无法获得 | 正确 |
| TTL 抖动 | 20k 样本 300–360s，std 17.2s，60 个不同秒，单秒最多 389 个 | 防雪崩有效 |

### 4.2 关键发现

#### B1. 版本化 Key 的逻辑失效成立

epoch 1→2 后，旧 key 仍然在 Redis 里（`EXISTS=1`），但新请求拼出新的 key，100 次请求 0 次陈旧命中、100 次新数据。这个机制本身是正确的，确实绕开了“先删缓存还是先改库”的双写难题。

但“逻辑失效”依赖两个前提：epoch 必须单调递增，且新请求确实能读到新 epoch。下面的 B2/B3 是两个反例。

#### B2. epoch key 被 evict 会重新命中旧缓存（严重）

实验模拟 `maxmemory` 把 `dv:rag:epoch:{tenant}` 淘汰，而缓存 key 仍在：

1. epoch=1，缓存 v1；
2. 发布 v2，但 epoch key 已被 evict；
3. 应用 `GET epoch` 返回 nil，执行 `INCR`，得到 **1**；
4. 新请求拼出的 key 与旧 key 完全相同，命中 v1。

这不是缓存 miss，而是**正确性回退**。Redis 的 eviction 是全局策略，不能保证小 key 不被淘汰；`maxmemory-policy allkeys-lru` 下尤其危险。

建议：

- epoch 的权威来源放在 MySQL（例如 `knowledge_document_version` 的自增 ID，或租户级 `knowledge_epoch` 表），Redis 只做缓存；
- Redis 中 epoch key 缺失时，从 MySQL 读取，而不是从 0/1 开始 `INCR`；
- 或者把控制面 key（epoch、dirty 标记）放到独立 Redis 实例/逻辑库，并配置 `noeviction`；
- 不要用应用时间戳作为 epoch（时钟偏差同样会破坏单调性）。

#### B3. publish 成功但 epoch INCR 失败，会陈旧整个 TTL（严重）

实验模拟 MySQL 事务提交成功、Redis `INCR` 失败/跳过：100/100 请求继续命中 v1，直到 300–360s TTL 过期。`KnowledgeIngestionService.publish` 是 `@Transactional`，Redis 不在事务里；如果直接在方法内 `INCR`，还存在“先 INCR 后回滚”或“提交后 INCR 失败”的窗口。

建议：

- 在事务提交后（`TransactionSynchronization.afterCommit`）执行 epoch 递增；
- 用 outbox 表在同一事务写入“epoch bump”事件，由 worker 重试到 Redis；或者
- 如果 bump 失败，写一个 `dv:rag:dirty:{tenant}` 短 TTL 标记，读路径看到 dirty 就绕过缓存，直到 epoch 修复；
- 读路径可以周期性对 MySQL 的 epoch/水位做校验，发现落后就刷新 Redis。

#### B4. 租户级 epoch 会放大发布抖动

100 个查询预热后，第二轮 0 次回源；发布 1 篇文档后，100 个**无关**查询全部 miss，回源 +100。这是租户级 epoch 的固有代价，不是 bug，但需要在容量规划里体现。

可选改进：

- 发布频率低时接受这种抖动，把 TTL 设得比发布间隔长；
- 两级缓存：按文档版本缓存 chunk，查询级缓存记录“使用了哪些文档版本”，读取时校验版本；实现复杂度更高；
- 按文档/知识库分区 epoch，而不是整个租户一个 epoch；
- 至少监控 `rag_cache_hit` 和发布后的回源峰值，避免发布引发 MySQL/ONNX 雪崩。

#### B5. ACL fingerprint 不能只用角色名（严重）

文档写的是 `ADMIN / OPERATOR / CUSTOMER:{customer_id}`，但当前代码的角色是：

```java
// ActorRole.java
CUSTOMER, SUPPORT_AGENT, TENANT_ADMIN
```

检索范围由 `KnowledgeSearchScope.from(actor)` 决定：

```java
// KnowledgeSearchScope.java:21-30
boolean tenantWide = actor.hasRole(ActorRole.SUPPORT_AGENT)
        || actor.hasRole(ActorRole.TENANT_ADMIN);
return new KnowledgeSearchScope(actor.tenantId(), tenantWide, actor.customerIds());
```

因此正确的 fingerprint 应基于 `(tenantWide, sorted(customerIds))`，而不是角色名：

```text
scope_fingerprint = tenantWide
    ? "tenant"
    : "customers:" + join(sorted(customerIds), ",")
```

实验用 `"OPERATOR"` 作为两个 customer-scoped 操作的指纹，c2 命中 c1 的结果，回源仅 1 次——这是真实的越权缓存泄漏。另外：

- `Set.toString()` 的顺序不保证稳定，必须排序后拼接；
- 多客户集合必须完整参与指纹，不能只取第一个；
- `tenant_id` 已在 key 前缀里，保留；
- 如果未来 `SUPPORT_AGENT` 也按客户范围授权，`tenantWide` 会变为 false，fingerprint 自动切换，不需要改 key 结构。

#### B6. degraded 结果不能按正常结果缓存

`KnowledgeRetrievalResult` 带有 `degradedModes`（`lexical_unavailable`、`embedding_unavailable`、`vector_unavailable`、`embedding_model_mismatch`）。实验模拟 ONNX 故障时回源返回 degraded，缓存后恢复 ONNX，100/100 请求仍在 304s 内返回 degraded。

建议：

- `degradedModes` 非空时**不写缓存**，让下一次请求重试完整链路；
- 或者用 10–30s 的短 TTL，并把 degradation 状态纳入 key；
- 负缓存同理：只有“确认无结果”才写 30s，故障导致的空结果不要写；
- 缓存 payload 里不要保留 `latencyMs`，否则监控会看到冻结的延迟；读取时重新计算或置空。

#### B7. 负缓存要用 sentinel，不要用空字符串

实验：1000 次空结果请求，用 `{"empty":true}` 作为值只回源 1 次；用空字符串 `""` 时，很多实现会判断 `StringUtils.hasText(value)` 为 false，把它当 miss，负缓存完全失效。

建议值：

```json
{"empty": true, "query": "...", "scope": "..."}
```

TTL 30s + 小抖动；key 仍包含 tenant/ACL/epoch/model/topK。

#### B8. 防击穿：锁要“能用”，不是“写了”

实验对比：

- 无锁：100 并发冷 key → 100 次回源，119ms；
- 有锁：100 并发 → 1 次回源，128ms，99 次等待后命中。

但锁的实现细节决定它是否真的有效：

1. **锁 TTL 必须大于回源 p99**。实验 PX=50ms、回源 200ms 时，锁在回源完成前过期，3 个线程各自回源；PX=500ms 时只有 1 次。文档固定 `PX 3000`，而 BGE ONNX + MySQL 检索在负载下可能超过 3s；建议 TTL 10s 或 watchdog 续期。
2. **释放必须校验 token**。实验：A 的锁过期后 B 获得，A 朴素 `DEL` 删除 B 的锁，C 又能获得。用 compare-and-delete Lua 后，C 无法获得。
3. **获取锁失败/等待超时要回源，不要报错**。锁只是优化，正确性不能依赖它。
4. 本地 SingleFlight 可以先合并同实例请求，减少 Redis 锁的 QPS；跨实例再用 Redis 锁。

## 5. 模块 B2：意图缓存

| 场景 | 结果 | 判定 |
| --- | --- | --- |
| `sha256("ab"+"c")` vs `sha256("a"+"bc")` | 哈希相同 | 边界歧义 |
| 加分隔符/长度前缀 | 哈希不同 | 修复方式 |
| 不同租户同一消息 | key 不同，互不命中 | 正确 |
| 部署新 recognizer 但 key 不变 | 旧意图继续命中，最长 360s | 版本缺失 |
| 历史顺序变化 | key 不同 | 需要规范序列化 |
| 跨实例读取 | 第二实例命中 | 共享成立 |

文档的 key 是 `dv:intent:{tenant_id}:{sha256(normalized_msg + recent_history)}`，两个问题：

1. **拼接歧义**：`("ab","c")` 和 `("a","bc")` 拼成同一个字符串，产生同一个 key。虽然意图识别对这类输入可能给出相似结果，但这是不必要的碰撞面。建议用长度前缀或规范 JSON：
   ```text
   sha256(canonical_json({"message": normalized_msg, "history": history}))
   ```
2. **缺少 recognizer 版本**：prompt、模型、规则变化后，旧缓存还会命中 300–360s。建议 key 加上 `recognizer_version`（或 prompt hash / model name），部署即自然失效。

另外，当前 `IntentRecognizer` 用进程内 `ConcurrentHashMap`，超过 1000 条直接 `clear()`：

```java
// IntentRecognizer.java:91, 121-124
private final Map<String, IntentResult> cache = new ConcurrentHashMap<>();
...
if (cache.size() > 1000) {
    cache.clear();
}
```

这会造成多实例不一致、单实例清空瞬间击穿。改成 Redis 后保留一个小的本地 L1 也可以，但要有 TTL 和容量上限，避免 `clear()` 式抖动。

## 6. 模块 C：降级

### 6.1 实验结果

| 场景 | 结果 | 判定 |
| --- | --- | --- |
| 关闭端口（本机） | 20/20 失败，p50 507ms | 不是快速 ECONNREFUSED，而是超时 |
| Redis 挂起（accept 但不回复） | 10 次命令 p50 520ms（timeout=0.5s） | 每请求付满超时 |
| 熔断器（阈值 3，open 1s） | 3 次超时 + 17 次快速降级，总 1533ms | 有界 |
| 半开恢复 | 探针 3.8ms，状态 closed | 正确 |
| 本地降级配额 | 3 实例 × 60/min = 180 准入 | 配额放大 |

### 6.2 关键发现

#### C1. 只捕获 `RedisConnectionFailureException` 不够（严重）

文档写：

```java
catch (RedisConnectionFailureException)
```

但 Spring Data Redis 3.5.0 的 `LettuceExceptionConverter` 把不同异常映射到不同 `DataAccessException`：

- `io.lettuce.core.RedisConnectionException` / `io.netty.channel.ChannelException` → `RedisConnectionFailureException`
- `java.util.concurrent.TimeoutException` / `io.lettuce.core.RedisCommandTimeoutException` → `org.springframework.dao.QueryTimeoutException`

也就是说，Redis “挂起但 TCP 可连”时，命令超时抛的是 `QueryTimeoutException`，不会被 `RedisConnectionFailureException` 捕获，降级逻辑不会触发，请求会一直等到 `application.yml` 配置的 2s 超时。

建议：

- 捕获 `DataAccessException`（或同时捕获 `RedisConnectionFailureException`、`QueryTimeoutException`、`RedisSystemException`）；
- 为限流器使用独立的、较短的命令超时（例如 200–500ms），不要复用全局 2s；
- 加熔断器，避免每次请求都付满超时。

#### C2. 没有熔断器时，2s 超时会耗尽线程池

实验用 0.5s 超时模拟：10 次串行命令耗时约 5.2s。生产 2s 超时下，20 次尝试约 40s；如果 Tomcat 线程池 200，持续 100 req/s 的故障流量在约 2s 内就能占满线程。

建议：

- 熔断器阈值 3–5 次失败，open 5–10s，half-open 放一个探针；
- 探针成功即关闭，失败重新 open；
- 熔断期间直接走本地降级，不再访问 Redis；
- 暴露 `breaker_state`、`redis_timeout_total`、`redis_ratelimit_degraded_total` 指标。

#### C3. 本地降级会把配额放大 N 倍

3 个实例各自允许 60/min，聚合就是 180/min。文档说“自动回退到进程内有界计数器（保守阈值）”，但没有定义“保守”：

- 如果已知最大实例数 N，每个实例用 `limit / N`；
- 实例数动态时，用配置的 `expected_instances` 上限；
- 对 `/chat` 这类消耗 LLM 的入口，考虑 fail-closed（宁可 503/429，也不放大 LLM 成本）；对只读检索可以 fail-open；
- 或者本地降级只做“粗粒度保护”（例如每实例 10/min），把精确配额留给 Redis 恢复后。

#### C4. Windows 关闭端口表现为超时（环境说明）

本机 `127.0.0.1:6399` 无监听，但 `socket.create_connection` 在 0.5s 后超时，而不是立即 `ECONNREFUSED`；`netstat` 也没有监听。说明 Windows 防火墙/协议栈静默丢包。Linux 容器里通常是快速拒绝，但不能假设生产环境一定快速失败——这正是需要熔断器的原因。

## 7. 性能

| 指标 | 结果 |
| --- | --- |
| EVAL 顺序 3000 次 | p50 0.691ms，p95 0.918ms，p99 1.059ms，1392 ops/s |
| EVALSHA 顺序 3000 次 | p50 0.653ms，p95 0.870ms，p99 0.998ms，1466 ops/s |
| 50 客户端 × 200 次 EVALSHA | 0.73s，13606 ops/s；p50 3.041ms，p95 6.500ms，p99 8.718ms |
| GET 顺序 5000 次 | p50 0.648ms，p95 0.883ms，p99 1.038ms |
| SET 顺序 5000 次 | p50 0.640ms，p95 0.873ms，p99 1.027ms |
| 60 条 ZSET 内存 | 1080 bytes/key；10k 租户 × 2 端点 ≈ 20.6 MiB |
| Redis `used_memory_human` | 1.46M（实验数据集） |

解读：

- 按文档默认 60 次/分钟/租户，1000 个租户也只有约 1000 ops/s，远低于实测 13.6k ops/s；限流不是瓶颈。
- EVALSHA 比 EVAL 略快（省去脚本传输），在高 QPS 下更明显；生产建议 `SCRIPT LOAD` + `EVALSHA`，并处理 `NOSCRIPT` 回退。
- 60 条窗口的内存可以忽略；如果配额提高到 10k/min，ZSET 会线性增长，届时需要重新评估，或改用固定窗口/令牌桶。
- 这些数字包含 Windows + Docker 端口映射开销，Linux 生产环境通常更低。

## 8. 建议的修订版设计

### 8.1 限流 Lua：服务端时间 + Retry-After

```lua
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
```

`member` 每次准入用新的 UUID；如果需要幂等重试，使用下面的变体（沿用上方的服务端 `now`，不刷新 score、不虚报 count）：

```lua
redis.call('ZREMRANGEBYSCORE', key, 0, now - window_ms)
local count = redis.call('ZCARD', key)
local existing = redis.call('ZSCORE', key, member)
if count >= limit and not existing then
  return {0, count}
end
if not existing then
  redis.call('ZADD', key, now, member)
  count = count + 1
end
redis.call('PEXPIRE', key, window_ms)
return {1, count}
```

### 8.2 Key 规范

```text
限流:   dv:rl:{endpoint}:{tenant_id}
意图:   dv:intent:{tenant_id}:{recognizer_version}:{sha256(canonical_json({message, history}))}
RAG:    dv:rag:{tenant_id}:{scope_fingerprint}:{epoch}:{embedding_model}:{topK}:{sha256(normalized_query)}
epoch:  dv:rag:epoch:{tenant_id}          # 仅作缓存，权威值在 MySQL
dirty:  dv:rag:dirty:{tenant_id}          # bump 失败时的短 TTL 标记
lock:   dv:lock:{rag_key}
```

`scope_fingerprint = tenantWide ? "tenant" : "customers:" + sorted(customerIds)`，不要用角色名。

### 8.3 epoch 的持久化与发布

- MySQL 维护单调递增的租户级 epoch（或直接使用发布版本的自增 ID）；
- Redis 的 `dv:rag:epoch:{tenant}` 只是读缓存，缺失时从 MySQL 初始化，禁止从 0/1 盲 `INCR`；
- `publish` 提交后通过 `afterCommit` + outbox/重试递增 epoch；失败时写 `dirty` 标记，读路径绕过缓存；
- 不要用应用时间戳作为 epoch；权威值用 DB 序列，Redis 的 `INCR` 只在能从 DB 初始化且 key 不会丢失时使用；
- 如果 Redis 可能被 evict/flush，考虑把控制面 key 放到独立实例或 `noeviction` 逻辑库。

### 8.4 缓存写入规则

- `degradedModes` 非空：不写缓存（或 10–30s 短 TTL + degradation 纳入 key）；
- 空结果：写 `{"empty":true}` sentinel，30s + 抖动；故障导致的空结果不写；
- 命中率优化：query 做 trim/lowercase/全半角归一化后再哈希；
- 不缓存 `latencyMs` 这类请求级指标；
- 发布频率高的租户，评估租户级 epoch 的抖动，必要时改按文档版本或分区 epoch。

### 8.5 防击穿与锁

- 本地 SingleFlight 优先，Redis 锁兜底；
- `SET lock token NX PX lock_ttl_ms`，`lock_ttl_ms` 大于回源 p99（建议 10s 或 watchdog）；
- 释放用 compare-and-delete Lua，不能裸 `DEL`；
- 获取失败/等待超时直接回源，不报错；
- 锁等待上限（例如 2s）要小于上游请求超时，避免雪崩时排队。

### 8.6 降级与熔断

- 限流器使用独立 Redis 连接/超时（200–500ms），不要复用全局 2s；
- 捕获 `DataAccessException`，至少覆盖 `RedisConnectionFailureException` + `QueryTimeoutException`；
- 熔断器：失败阈值 3–5，open 5–10s，half-open 单探针；
- 本地降级阈值按实例数折算，或对 `/chat` fail-closed、对检索 fail-open；
- 指标：`redis_ratelimit_degraded_total`、`redis_cache_degraded_total`、`redis_timeout_total`、`rate_limit_rejected_total`、`rag_cache_hit_total`、`rag_cache_stale_epoch_total`、`cache_lock_timeout_total`、`breaker_state`。

### 8.7 需要补的测试

- 200 并发、limit=50：恰好 50 准入（唯一 member）；
- 同一 token 的 100 个请求：仍然按 100 次计数（验证没有用 `jti` 当 member）；
- 两个实例时钟 ±5s：配额仍然正确（服务端 TIME）；
- 429 的 `Retry-After` 单调递减；
- epoch key 被 DEL 后从 MySQL 恢复，旧缓存不命中；
- publish 后 Redis INCR 失败：dirty 标记生效，读路径不吃旧缓存；
- ACL：tenant-wide / c1 / c2 / 多客户集合互不串；
- degraded 结果不缓存，恢复后 1 次回源即返回正常结果；
- 100 并发冷 key：1 次回源；锁 TTL 小于回源时间时，行为可接受（重复回源但不报错）；
- Redis 挂起 2s：熔断后请求在毫秒级降级，线程池不耗尽。

## 9. 复现与清理

```bash
# 启动隔离实验 Redis
docker run -d --name deskverify-redis-lab \
  -p 127.0.0.1:6390:6379 redis:7-alpine \
  redis-server --requirepass lab-pass --save "" --appendonly no

# 全量
python scripts/redis-design-lab/redis_lab.py all

# 单模块
python scripts/redis-design-lab/redis_lab.py rate
python scripts/redis-design-lab/redis_lab.py cache
python scripts/redis-design-lab/redis_lab.py intent
python scripts/redis-design-lab/redis_lab.py degrade
python scripts/redis-design-lab/redis_lab.py perf

# 清理
docker rm -f deskverify-redis-lab
```

## 10. 局限

以下局限针对第 1–10 节的设计实验；Module A 的实现验证见第 11 节。

- 单实例 Redis，没有测试 Cluster/Sentinel、网络分区、主从切换。
- Origin 是 5–50ms 的模拟器，不是真实 MySQL + BGE ONNX；锁 TTL 的 p99 结论是趋势性的，生产需用真实 p99 重算。
- 第 1–10 节的实验没有启动 Spring 应用；`RedisConnectionFailureException` vs `QueryTimeoutException` 的结论来自 Spring Data Redis 3.5.0 `LettuceExceptionConverter` 的字节码检查，不是实时挂起测试。
- Windows + Docker 的回环延迟高于 Linux 生产；绝对吞吐/延迟数值仅作量级参考。
- 第 1–10 节的实验没有 MySQL，因此 epoch 的“publish 提交但 bump 失败”是模拟；真实事务/outbox 行为需在集成测试里验证。
- 第 1–10 节是设计验证；第 8 节的脚本和规则中，Module A/B 已按第 11/12 节落地，Module C 的缓存/意图观测也已覆盖。

## 11. Module A 落地实现（2026-11-30）

在实验结论基础上，Module A 已落地到生产代码；Module B/C 的落地实现见第 12 节。

### 11.1 代码结构

| 类 | 职责 |
| --- | --- |
| `TenantRateLimiter` | 限流接口，`acquire(endpoint, tenantId)` |
| `RedisTenantRateLimiter` | Redis 限流、熔断、本地降级、指标 |
| `LettuceRateLimitRedisStore` | 专用 Lettuce 客户端；250ms 超时；Lua 使用服务端 `TIME`，返回 `retry_ms` |
| `LocalTenantRateLimiter` | 有界本地滑动窗口；配额按 `fallback-instance-count` 折算 |
| `RedisCircuitBreaker` | 连续 3 次失败打开 5s；半开单探针 |
| `RateLimitInterceptor` | 在 `/chat`、`/api/v1/knowledge/search` 入口拦截 |
| `RateLimitConfiguration` / `RateLimitWebConfig` | Bean 装配与 MVC 注册 |
| `RateLimitProperties` | 默认配额、租户覆盖、降级/熔断配置 |
| `RateLimitExceededException` + `GlobalApiExceptionHandler` | 429 + `Retry-After` + `ApiErrorResponse` |

### 11.2 采纳的修订

- **member**：每次准入生成新的 UUID，不使用 `ActorScope.requestId`（JWT `jti` 是 token 级，不是请求级）。
- **时钟**：Lua 内 `redis.call('TIME')`，多实例时钟偏差不再影响窗口。
- **Retry-After**：拒绝分支返回 `retry_ms`；HTTP 层向上取整到秒。
- **短超时**：限流器使用独立 Lettuce 客户端，连接/命令超时默认 250ms，不复用全局 2s。
- **降级**：捕获所有 Redis store 失败（连接、超时、脚本错误），回退本地窗口；本地配额按实例数折算，避免 N 倍放大。
- **熔断**：3 次连续失败打开 5s，半开单探针，恢复后自动关闭。
- **配额**：默认 chat 60/min、search 120/min；支持 `tenant-chat` / `tenant-search` 覆盖。
- **可观测性**：`redis_ratelimit_allowed_total`、`redis_ratelimit_rejected_total`、`redis_ratelimit_degraded_total{reason}`、`redis_ratelimit_latency`；breaker 打开时 WARN 日志。

### 11.3 接入点与响应

- MVC 拦截器在 Spring Security 之后、Controller 之前执行，因此不会消耗 LLM/ONNX 资源。
- 允许：`X-RateLimit-Limit`、`X-RateLimit-Remaining`；降级时 `X-RateLimit-Degraded: true`。
- 拒绝：HTTP 429，`Retry-After`、`X-RateLimit-Reset`、`X-RateLimit-Limit/Remaining`，JSON `{"code":"RATE_LIMITED",...}`。

### 11.4 配置

```yaml
echomind:
  rate-limit:
    enabled: ${ECHOMIND_RATE_LIMIT_ENABLED:true}
    redis-timeout: ${ECHOMIND_RATE_LIMIT_REDIS_TIMEOUT:250ms}
    fallback-instance-count: ${ECHOMIND_RATE_LIMIT_FALLBACK_INSTANCES:1}
    fallback-max-tenants: ${ECHOMIND_RATE_LIMIT_FALLBACK_MAX_TENANTS:10000}
    chat:
      limit: ${ECHOMIND_RATE_LIMIT_CHAT:60}
      window: ${ECHOMIND_RATE_LIMIT_CHAT_WINDOW:1m}
    search:
      limit: ${ECHOMIND_RATE_LIMIT_SEARCH:120}
      window: ${ECHOMIND_RATE_LIMIT_SEARCH_WINDOW:1m}
    breaker:
      failure-threshold: ${ECHOMIND_RATE_LIMIT_BREAKER_FAILURES:3}
      open-duration: ${ECHOMIND_RATE_LIMIT_BREAKER_OPEN:5s}
```

多副本部署时，`fallback-instance-count` 必须设为最大后端副本数，否则 Redis 故障时本地降级会把总配额放大。

### 11.5 验证

| 验证 | 结果 |
| --- | --- |
| 新增限流单元/集成测试 | 25 个全部通过（属性 5、本地窗口 3、限流器/熔断 6、拦截器 6、Redis store 4、HTTP 429 1） |
| 429 handler 测试 | `GlobalApiExceptionHandlerTest` 12/12 通过 |
| 真实 Redis 并发 | 200 并发、limit=50 → 恰好 50 准入；带密码容器也通过 |
| 全上下文 | `Task6bApplicationContextSecurityTest` 7/7；拦截器正常装配 |
| RAG E2E | `KnowledgeRagEndToEndTest` 3/3；日志出现 `rate_limit_redis_degraded endpoint=search reason=breaker_opened`，随后本地降级放行 |
| 全量回归（Module A 落地时） | `mvn -o test`：351 tests, 0 failures, 0 errors, 0 skipped，BUILD SUCCESS（10:28） |

### 11.6 已知边界

- 只覆盖设计指定的 `/chat` 和 `/api/v1/knowledge/search`；旧版 `/search` 未接入。
- 限流专用 Lettuce 客户端支持 standalone 的 host/port/password/SSL/database；未实现 Sentinel/Cluster/`spring.data.redis.url`。
- 多副本部署必须配置 `fallback-instance-count`。
- Module B（意图缓存、版本化 RAG 缓存、epoch、缓存防护）和 Module C 的缓存/意图观测已按第 12 节落地。

## 12. Module B/C 落地实现（2026-11-30）

### 12.1 代码结构

| 类 | 职责 |
| --- | --- |
| `IntentCache` / `RedisIntentCache` / `LocalIntentCache` | 意图缓存接口、Redis 共享实现、Redis 故障时的本地降级 |
| `IntentCacheKey` / `IntentCacheProperties` | 长度前缀规范 key、TTL/抖动/recognizer 版本/本地容量/熔断配置 |
| `RagCache` / `RedisRagCache` / `CachedRetrieval` | 版本化检索缓存接口、Redis 读写/锁、去 embedding 的缓存 DTO |
| `RagCacheKey` | `dv:rag:{tenant}:{acl}:{epoch}:{model}:{topK}:{sha256(normalized_query)}` |
| `CachedKnowledgeRetrieval` | `KnowledgeRetrieval` 的 `@Primary` 装饰器：命中/回源/锁/降级/指标 |
| `RagEpochProvider` / `RagEpochStore` | 租户 epoch 读取与发布后写穿；Redis 缺失/淘汰时回退 MySQL |
| `JdbcKnowledgeDocumentRepository` + `V12__knowledge_tenant_epoch.sql` | 发布事务内递增权威 epoch；新增 `knowledge_tenant_epoch` 表 |
| `KnowledgeIngestionService` | publish 提交后通过 `afterCommit` 写穿 Redis epoch |
| `RedisAvailability` / `CacheMetrics` | 共享 Redis 熔断守卫与空安全 Micrometer 指标 |
| `KnowledgeRetrievalResult.cacheHit` / `KnowledgeSearchResponse.cacheHit` / `ToolCallTrace.cached` | 缓存命中进入 API 与工具轨迹 |

### 12.2 行为与防护

- **意图缓存**：key 为 `dv:intent:{tenant}:{recognizer_version}:{sha256(material)}`，material 对 message 和最近 3 轮 history 做长度前缀编码，避免 `ab|c` 与 `a|bc` 碰撞；TTL 300s + 0–60s 抖动。Redis 正常时跨实例共享；Redis 异常时回退进程内 `LocalIntentCache`（有界 + TTL）。
- **RAG key**：`dv:rag:{tenant}:{acl}:{epoch}:{model}:{topK}:{sha256(normalized_query)}`。ACL 使用 `KnowledgeSearchScope`：tenant-wide 为 `tenant`，否则为排序后 customerIds 的哈希；不再使用角色名。query 做 NFKC、strip、lowercase、空白折叠。
- **缓存防护**：
  - 正向 TTL 300s + 0–60s 抖动；
  - 空结果写 30s + 0–5s 抖动的真实 DTO（不是空字符串），避免 truthiness 误判；
  - 未命中用 `dv:lock:{key}` + `SET NX PX 10s`，等待上限 2s；释放用 token compare-and-delete Lua；
  - `degradedModes` 非空的结果不写缓存；
  - 缓存命中直接返回，不再进入 MySQL 全文/ONNX 向量链路，`cacheHit=true`。
- **epoch 正确性**：MySQL `knowledge_tenant_epoch` 是权威值，`publish` 在同一事务内递增；提交后 `afterCommit` 写穿 Redis（TTL 5s）。Redis epoch 缺失或被淘汰时从 MySQL 重新读取，不再用 `INCR` 从 0/1 开始；写穿失败时最坏 5s 后由 TTL 回源修正。
- **可观测性**：
  - `rag_cache_hit_total`、`rag_cache_miss_total`、`rag_cache_corrupt_total`、`rag_cache_lock_wait_total`、`rag_cache_lock_timeout_total`、`rag_cache_skipped_degraded_total`；
  - `redis_cache_degraded_total{cache=rag|intent|epoch, reason=...}`；
  - `intent_cache_hit_total`、`intent_cache_miss_total`、`intent_cache_corrupt_total`、`rag_epoch_refresh_total`、`rag_epoch_publish_total`；
  - 工具轨迹 `ToolCallTrace.cached` 与搜索响应 `cache_hit` 直接反映命中。

### 12.3 配置

```yaml
echomind:
  intent-cache:
    enabled: ${ECHOMIND_INTENT_CACHE_ENABLED:true}
    ttl: ${ECHOMIND_INTENT_CACHE_TTL:300s}
    jitter: ${ECHOMIND_INTENT_CACHE_JITTER:60s}
    recognizer-version: ${ECHOMIND_INTENT_RECOGNIZER_VERSION:v1}
    max-local-entries: ${ECHOMIND_INTENT_CACHE_MAX_LOCAL_ENTRIES:1000}
    breaker-failure-threshold: ${ECHOMIND_INTENT_CACHE_BREAKER_FAILURES:3}
    breaker-open-duration: ${ECHOMIND_INTENT_CACHE_BREAKER_OPEN:5s}
  rag-cache:
    enabled: ${ECHOMIND_RAG_CACHE_ENABLED:true}
    ttl: ${ECHOMIND_RAG_CACHE_TTL:300s}
    jitter: ${ECHOMIND_RAG_CACHE_JITTER:60s}
    negative-ttl: ${ECHOMIND_RAG_CACHE_NEGATIVE_TTL:30s}
    negative-jitter: ${ECHOMIND_RAG_CACHE_NEGATIVE_JITTER:5s}
    epoch-ttl: ${ECHOMIND_RAG_EPOCH_TTL:5s}
    lock-ttl: ${ECHOMIND_RAG_CACHE_LOCK_TTL:10s}
    lock-wait: ${ECHOMIND_RAG_CACHE_LOCK_WAIT:2s}
    breaker-failure-threshold: ${ECHOMIND_RAG_CACHE_BREAKER_FAILURES:3}
    breaker-open-duration: ${ECHOMIND_RAG_CACHE_BREAKER_OPEN:5s}
```

修改 prompt/模型/意图规则后必须提升 `echomind.intent-cache.recognizer-version`，否则旧意图会继续命中到 TTL 过期。

### 12.4 验证

| 验证 | 结果 |
| --- | --- |
| `RagCacheKeyTest` | 4/4：tenant/ACL/epoch/model/topK、query 归一化、锁前缀 |
| `CachedKnowledgeRetrievalTest` | 8/8：miss→hit、负缓存 TTL、degraded 不缓存、epoch/ACL 换 key、缓存不可用/锁竞争降级 |
| `RedisRagCacheTest` | 6/6：Testcontainers Redis + snake_case ObjectMapper，序列化/负缓存/TTL/锁/epoch DB 回退/意图缓存 round-trip |
| `IntentCacheKeyTest` / `LocalIntentCacheTest` / `IntentRecognizerCacheTest` | 3/3、1/1、1/1：边界编码、租户隔离、TTL、同租户二次识别跳过 LLM |
| `KnowledgeIngestionServiceTest` | 5/5：新增 afterCommit epoch 写穿验证 |
| `JdbcKnowledgeDocumentRepositoryTest` | 8/8：新增 publish 递增 epoch 验证 |
| `KnowledgeRagEndToEndTest` | 3/3：完整 MySQL + `/api/v1/knowledge/search`、`/chat` 链路；Redis 不可用时穿透正常 |
| ArchUnit + 全上下文/安全切片 | 44/44：`ModuleBoundaryTest`、`Task6bApplicationContextSecurityTest` 等通过 |
| 全量回归 | `mvn -o test`：376 tests, 0 failures, 0 errors, 0 skipped，BUILD SUCCESS（8:57） |

`TicketSchemaTest` 中“最新迁移版本”断言已随 V12 同步为 12。

### 12.5 已知边界

- epoch 写穿 Redis 失败时存在最多 5s 的陈旧窗口（DB 已提交、Redis TTL 尚未刷新）；没有引入 outbox worker。成功写穿时旧 key 立即不可达。
- 缓存使用应用全局 `StringRedisTemplate`（2s 超时）+ 各自熔断器；Redis 挂起时前几次失败仍可能付满 2s，之后快速穿透。限流器使用独立的 250ms Lettuce 客户端。
- RAG 锁 TTL 10s、等待 2s；若回源超过 10s，可能出现重复回源，但不会返回错误。
- Module C 的 P95 延迟下降未在生产环境测量；已提供命中/降级指标与 `cache_hit` 轨迹，供发布后观测。
- 旧版 `/search` 仍未接入限流（与 Module A 的边界一致）。

## 13. 并发执行隔离（2026-12-02）

### 13.1 目标

此前 `KnowledgeRetrievalService` 和 `AgentOrchestrator` 的 `CompletableFuture` 使用公共 `ForkJoinPool`，RAG 的 DB/ONNX CPU 任务与 Agent 的 LLM I/O 任务会互相争抢。现在拆成独立有界线程池，并在队列满时提供背压。

### 13.2 实现

| 线程池 | 默认 core/max/queue | 用途 |
| --- | --- | --- |
| `ragTaskExecutor` | 8 / 16 / 500 | MySQL 全文召回 + ONNX 向量召回 |
| `agentTaskExecutor` | 8 / 16 / 200 | 多 Agent 并行 fan-out |
| `taskExecutor`（`@Primary`） | 4 / 8 / 500 | `@Async`，如记忆画像更新 |

- 三个池均使用 `CallerRunsPolicy`：队列满时由调用线程执行，形成背压而不是无限堆积。
- `setWaitForTasksToCompleteOnShutdown(true)` + 10s 等待，避免关停丢任务。
- `KnowledgeRetrievalService` 注入 `@Qualifier("ragTaskExecutor")`；`AgentOrchestrator` 注入 `@Qualifier("agentTaskExecutor")`。
- 保留原 3 参 / 5 参构造器，测试和独立调用仍可使用公共池，不破坏现有用例。
- 配置位于 `echomind.concurrency.rag/agent/async`，支持环境变量覆盖。

### 13.3 配置

```yaml
echomind:
  concurrency:
    rag:
      core-size: ${ECHOMIND_RAG_EXECUTOR_CORE:8}
      max-size: ${ECHOMIND_RAG_EXECUTOR_MAX:16}
      queue-capacity: ${ECHOMIND_RAG_EXECUTOR_QUEUE:500}
      keep-alive: ${ECHOMIND_RAG_EXECUTOR_KEEP_ALIVE:60s}
    agent:
      core-size: ${ECHOMIND_AGENT_EXECUTOR_CORE:8}
      max-size: ${ECHOMIND_AGENT_EXECUTOR_MAX:16}
      queue-capacity: ${ECHOMIND_AGENT_EXECUTOR_QUEUE:200}
      keep-alive: ${ECHOMIND_AGENT_EXECUTOR_KEEP_ALIVE:60s}
    async:
      core-size: ${ECHOMIND_ASYNC_EXECUTOR_CORE:4}
      max-size: ${ECHOMIND_ASYNC_EXECUTOR_MAX:8}
      queue-capacity: ${ECHOMIND_ASYNC_EXECUTOR_QUEUE:500}
      keep-alive: ${ECHOMIND_ASYNC_EXECUTOR_KEEP_ALIVE:60s}
```

### 13.4 验证

| 验证 | 结果 |
| --- | --- |
| `ConcurrencyPropertiesTest` | 3/3：默认值、max < core、负 queue/零 keep-alive |
| `AgentOrchestratorHandoffTest` | 7/7 |
| `KnowledgeRetrievalServiceTest` | 4/4 |
| `KnowledgeRagControllerTest` | 7/7 |
| 全上下文 | `Task6bApplicationContextSecurityTest` 7/7、`KnowledgeRagEndToEndTest` 3/3、`CommerceDemoProfileIntegrationTest` 2/2 |
| 全量回归 | `mvn -o test`：379 tests, 0 failures, 0 errors, 0 skipped，BUILD SUCCESS（8:50） |

### 13.5 边界

- `CallerRunsPolicy` 会把过载转成请求线程变慢，这是有意的背压；池大小需要结合 HTTP 压测调整。
- 线程池没有自动传播 MDC/SecurityContext；当前异步任务都显式携带 scope/request 参数，不依赖 ThreadLocal。
- 旧版 `KnowledgeToolManager` 的 `/search` 仍使用公共池，SaaS `/api/v1/knowledge/search` 已使用 `ragTaskExecutor`。

## 14. 聊天滥用防护（2026-12-02）

### 14.1 问题

`/chat` 之前只要求“已登录”，安全配置是 `anyRequest().authenticated()`；租户配额是 60/min，单个客户可以把整个租户额度打满。一次普通 chat 可能触发 IntentRecognizer、Agent、AnswerVerifier 多次 LLM 调用，多 Agent 路由还会放大；唯一消息可以绕过意图/RAG 缓存。

### 14.2 实现

- **每用户 burst 配额**：`CUSTOMER` 额外走 `dv:rl:chat-user:{tenant}:{user}`，默认 10/min；租户 60/min 保留。
- **每用户日配额**：`dv:rl:chat-daily:{tenant}:{user}`，默认 100/day；Redis Lua 滑动窗口，超限 429 + `Retry-After`。
- **意图白名单**：`ChatPolicy` 在 IntentRecognizer 之后、RAG/Agent 之前执行；`CUSTOMER` 只允许客服业务意图，`OTHER`、`GREETING`、`FEEDBACK` 默认返回固定客服引导，不进入 RAG/Agent。
- **消息长度**：`ChatRequest.message` 最大 2000 字符，`conversationId` 最大 128。
- **策略位置**：数据 ACL 已在 Agent 前完成；本次策略门在意图识别之后、`KnowledgeRetrieval`/`AgentOrchestrator` 之前，Agent 仍然不做授权。
- **支持/管理员**：不受客户意图白名单限制，仍受租户 60/min 配额约束。

### 14.3 配置

```yaml
echomind:
  rate-limit:
    chat-user:
      limit: ${ECHOMIND_RATE_LIMIT_CHAT_USER:10}
      window: 1m
    chat-daily:
      limit: ${ECHOMIND_RATE_LIMIT_CHAT_DAILY:100}
      window: 1d
  chat-policy:
    enabled: ${ECHOMIND_CHAT_POLICY_ENABLED:true}
    customer-general-enabled: ${ECHOMIND_CHAT_CUSTOMER_GENERAL_ENABLED:false}
```

`customer-allowed-intents` 可通过配置覆盖（默认包含 QUERY、订单、物流、退款、发票、支付、账户、技术和转人工等）。如果要更严格，把 `QUERY` 从集合中移除即可。

### 14.4 验证

| 验证 | 结果 |
| --- | --- |
| `ChatPolicyTest` | 5/5：客户限制、客服/管理员放行、多角色客服放行、显式开启通用聊天、关闭策略 |
| `RateLimitPropertiesTest` | 5/5：新增用户 burst/day 默认值与校验 |
| `RateLimitInterceptorTest` | 8/8：客户 chat 依次检查 tenant、user、daily；search/客服仍只检查租户 |
| `EchoMindControllerChatRagTest` | 34/34：新增“通用聊天在 Agent 前被拦截”用例 |
| 全上下文 | `Task6bApplicationContextSecurityTest` 7/7、`KnowledgeRagEndToEndTest` 3/3、`KnowledgeRagControllerTest` 7/7 |
| 全量回归 | `mvn -o test`：387 tests, 0 failures, 0 errors, 0 skipped，BUILD SUCCESS（11 min 50 s） |

### 14.5 边界

- 意图识别本身仍会调用一次 LLM；用户 burst/day 配额在它之前执行，因此成本有上界。
- 没有按 token 的日预算；当前用“每用户日消息数 + 租户分钟配额”做近似。后续可在 `LlmGateway` 外层加 token/cost 计数器。
- `QUERY` 默认保留用于知识库/FAQ；如果产品要求“只允许订单/退款/工单”，需要收紧 `customer-allowed-intents`。
- 动态 Skills 仍是服务端 `skills/` 内容，不在用户上传入口；本次拦截的是通用聊天意图，允许的客服 Agent 仍可加载业务 Skills。若要彻底关闭，可把 `skills.root-dir` 指向空目录或增加角色级开关。
