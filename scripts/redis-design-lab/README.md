# Redis design lab

Reproducible experiments for [`docs/redis-high-concurrency-design.md`](../../docs/redis-high-concurrency-design.md).
The harness uses a small built-in RESP2 client, so it needs only Python 3 and a
disposable Redis 7 instance. It does not touch MySQL, the Spring application, or
any production Redis.

## Requirements

- Python 3.10+
- Docker with the `redis:7-alpine` image
- Port `127.0.0.1:6390` free (the lab instance)
- Port `127.0.0.1:6391` free (a local blackhole listener used by the degradation suite)

## Start the lab Redis

```bash
docker run -d --name deskverify-redis-lab \
  -p 127.0.0.1:6390:6379 redis:7-alpine \
  redis-server --requirepass lab-pass --save "" --appendonly no
```

The lab instance has persistence disabled and is flushed between suites. Never
point the harness at a shared or production Redis.

## Run

```bash
python scripts/redis-design-lab/redis_lab.py all

# or one suite at a time
python scripts/redis-design-lab/redis_lab.py rate
python scripts/redis-design-lab/redis_lab.py cache
python scripts/redis-design-lab/redis_lab.py intent
python scripts/redis-design-lab/redis_lab.py degrade
python scripts/redis-design-lab/redis_lab.py perf
```

Optional connection overrides:

```bash
python scripts/redis-design-lab/redis_lab.py all \
  --host 127.0.0.1 --port 6390 --password lab-pass
```

## Suites

| Suite | Covers |
| --- | --- |
| `rate` | Lua sliding-window atomicity, member semantics, clock skew, Retry-After, fixed-vs-sliding, TTL, tenant isolation, input validation, memory |
| `cache` | versioned RAG key, epoch invalidation, epoch eviction/durability, ACL fingerprint, degraded results, negative cache, stampede lock, lock safety, TTL jitter |
| `intent` | intent-key ambiguity, tenant isolation, recognizer versioning, history serialization, cross-instance hit |
| `degrade` | closed/hung Redis, circuit breaker, half-open recovery, local fallback quota multiplication |
| `perf` | EVAL vs EVALSHA, concurrent throughput, GET/SET round trip, per-key memory |

## Output

- `[OK]` expected design behavior confirmed
- `[GAP]` reproduced design or implementation gap
- `[NOTE]` environment observation (not a design verdict)
- `[FAIL]` harness assertion failed

The run ends with a numbered gap list. The measured results and recommendations
are written up in
[`docs/experiments/REDIS_HIGH_CONCURRENCY_VALIDATION.md`](../../docs/experiments/REDIS_HIGH_CONCURRENCY_VALIDATION.md).

## Cleanup

```bash
docker rm -f deskverify-redis-lab
```

## Notes

- The harness sends `FLUSHDB` to the target Redis between suites.
- Timings include Windows/Docker loopback overhead; use them for relative
  comparisons, not as production SLOs.
- The Spring-specific exception-mapping finding (`QueryTimeoutException` vs
  `RedisConnectionFailureException`) was verified statically against Spring Data
  Redis 3.5.0, not by running the application.
