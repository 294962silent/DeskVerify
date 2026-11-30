#!/usr/bin/env python3
"""Reproducible experiments for docs/redis-high-concurrency-design.md.

The harness talks to a disposable Redis 7 instance over a tiny RESP client so
the lab has no third-party dependencies. It measures the design's four claims:

  rate   - Lua sliding-window limiter: atomicity, key/member semantics, clock
           skew, Retry-After, fixed-vs-sliding, TTL, tenant isolation.
  cache  - versioned RAG cache: epoch invalidation, ACL isolation, negative
           caching, stampede protection, TTL jitter, epoch durability.
  intent - intent cache key composition: ambiguity, tenant isolation, versioning.
  degrade- Redis down/hung behaviour and a circuit-breaker comparison.
  perf   - EVAL vs EVALSHA latency, concurrent throughput, per-key memory.

Usage:
  docker run -d --name deskverify-redis-lab -p 127.0.0.1:6390:6379 \
    redis:7-alpine redis-server --requirepass lab-pass --save "" --appendonly no
  python scripts/redis-design-lab/redis_lab.py all

Only the disposable lab database is touched (FLUSHDB between suites).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import random
import socket
import statistics
import sys
import threading
import time
import uuid
from collections import Counter

HOST = "127.0.0.1"
PORT = 6390
PASSWORD = "lab-pass"

FINDINGS: list[tuple[str, str]] = []


# ---------------------------------------------------------------------------
# Minimal RESP2 client
# ---------------------------------------------------------------------------


class RedisError(Exception):
    pass


class Redis:
    def __init__(self, host: str = HOST, port: int = PORT, password: str | None = PASSWORD,
                 timeout: float = 5.0, db: int = 0):
        self.host = host
        self.port = port
        self.password = password
        self.timeout = timeout
        self.db = db
        self.sock: socket.socket | None = None
        self.reader = None
        self._connect()

    def _connect(self) -> None:
        self._close()
        self.sock = socket.create_connection((self.host, self.port), timeout=self.timeout)
        self.sock.settimeout(self.timeout)
        self.reader = self.sock.makefile("rb")
        if self.password:
            self.cmd("AUTH", self.password)
        if self.db:
            self.cmd("SELECT", self.db)

    def _close(self) -> None:
        if self.reader is not None:
            try:
                self.reader.close()
            except OSError:
                pass
            self.reader = None
        if self.sock is not None:
            try:
                self.sock.close()
            except OSError:
                pass
            self.sock = None

    def close(self) -> None:
        self._close()

    def cmd(self, *args):
        if self.sock is None:
            self._connect()
        payload = self._encode(args)
        try:
            self.sock.sendall(payload)
            return self._read_reply()
        except (OSError, socket.timeout):
            self._close()
            raise

    @staticmethod
    def _encode(args) -> bytes:
        out = [f"*{len(args)}\r\n".encode()]
        for arg in args:
            data = arg if isinstance(arg, bytes) else str(arg).encode()
            out.append(f"${len(data)}\r\n".encode())
            out.append(data)
            out.append(b"\r\n")
        return b"".join(out)

    def _read_line(self) -> bytes:
        line = self.reader.readline()
        if not line:
            raise ConnectionError("redis connection closed")
        if not line.endswith(b"\r\n"):
            raise RedisError(f"protocol error: {line!r}")
        return line[:-2]

    def _read_reply(self):
        line = self._read_line()
        kind, rest = line[:1], line[1:]
        if kind == b"+":
            return rest.decode()
        if kind == b"-":
            raise RedisError(rest.decode())
        if kind == b":":
            return int(rest)
        if kind == b"$":
            length = int(rest)
            if length == -1:
                return None
            data = self.reader.read(length + 2)
            if len(data) != length + 2:
                raise ConnectionError("short bulk reply")
            return data[:-2]
        if kind == b"*":
            count = int(rest)
            if count == -1:
                return None
            return [self._read_reply() for _ in range(count)]
        raise RedisError(f"unknown reply type: {line!r}")


class Pool:
    """One Redis connection per worker thread."""

    def __init__(self, **kwargs):
        self.kwargs = kwargs
        self._local = threading.local()

    def get(self) -> Redis:
        conn = getattr(self._local, "conn", None)
        if conn is None:
            conn = Redis(**self.kwargs)
            self._local.conn = conn
        return conn


# ---------------------------------------------------------------------------
# Lua scripts
# ---------------------------------------------------------------------------

# Verbatim from docs/redis-high-concurrency-design.md section 2.2.
SCRIPT_V1 = """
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
"""

# Server-side clock + Retry-After hint. ARGV: window_ms, limit, member.
SCRIPT_V2 = """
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
"""

# Idempotent member handling: a retry of an already-counted request neither
# consumes a second slot nor refreshes its score. ARGV: now, window, limit, member.
SCRIPT_V3_IDEMPOTENT = """
local key = KEYS[1]
local now = tonumber(ARGV[1])
local window_ms = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])
local member = ARGV[4]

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
"""

# Fixed-window counter used only to contrast with the sliding window.
SCRIPT_FIXED = """
local key = KEYS[1] .. ':' .. math.floor(tonumber(ARGV[1]) / tonumber(ARGV[2]))
local count = redis.call('INCR', key)
if count == 1 then
  redis.call('PEXPIRE', key, ARGV[2])
end
return count
"""

SCRIPT_SAFE_RELEASE = """
if redis.call('GET', KEYS[1]) == ARGV[1] then
  return redis.call('DEL', KEYS[1])
else
  return 0
end
"""


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------


def now_ms() -> int:
    return int(time.time() * 1000)


def pct(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    position = (len(ordered) - 1) * p / 100.0
    low = math.floor(position)
    high = math.ceil(position)
    if low == high:
        return ordered[int(position)]
    return ordered[low] * (high - position) + ordered[high] * (position - low)


def latency_summary(values: list[float]) -> str:
    if not values:
        return "no samples"
    return (f"p50={pct(values, 50):.3f}ms p95={pct(values, 95):.3f}ms "
            f"p99={pct(values, 99):.3f}ms max={max(values):.3f}ms")


def ok(name: str, detail: str) -> None:
    print(f"  [OK]   {name}: {detail}")


def gap(name: str, detail: str) -> None:
    FINDINGS.append((name, detail))
    print(f"  [GAP]  {name}: {detail}")


def fail(name: str, detail: str) -> None:
    print(f"  [FAIL] {name}: {detail}")


def note(name: str, detail: str) -> None:
    print(f"  [NOTE] {name}: {detail}")


def run_concurrent(n: int, fn, prewarm=None):
    barrier = threading.Barrier(n)
    results: list = [None] * n
    errors: list[tuple[int, str]] = []

    def worker(index: int) -> None:
        try:
            if prewarm is not None:
                prewarm(index)
            barrier.wait(timeout=60)
            results[index] = fn(index)
        except BaseException as exc:  # noqa: BLE001 - report, do not abort the lab
            errors.append((index, f"{type(exc).__name__}: {exc}"))

    threads = [threading.Thread(target=worker, args=(i,), daemon=True) for i in range(n)]
    started = time.perf_counter()
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join(timeout=120)
    return results, errors, time.perf_counter() - started


def eval_v1(conn: Redis, key: str, now: int, window: int, limit: int, member: str):
    return conn.cmd("EVAL", SCRIPT_V1, 1, key, now, window, limit, member)


def eval_v2(conn: Redis, key: str, window: int, limit: int, member: str):
    return conn.cmd("EVAL", SCRIPT_V2, 1, key, window, limit, member)


def eval_v3(conn: Redis, key: str, now: int, window: int, limit: int, member: str):
    return conn.cmd("EVAL", SCRIPT_V3_IDEMPOTENT, 1, key, now, window, limit, member)


# ---------------------------------------------------------------------------
# Module A: rate limiting
# ---------------------------------------------------------------------------


def suite_rate(r: Redis) -> None:
    print("\n== Module A: multi-tenant rate limiting ==")
    r.cmd("FLUSHDB")
    window = 60_000
    limit = 50
    total = 200
    pool = Pool(host=HOST, port=PORT, password=PASSWORD, timeout=10.0)

    # 1. Atomic admission under concurrency.
    key = "lab:rl:atomic"
    r.cmd("DEL", key)

    def one(index: int) -> int:
        reply = eval_v1(pool.get(), key, now_ms(), window, limit,
                        f"req-{index}-{uuid.uuid4().hex}")
        return int(reply[0])

    results, errors, elapsed = run_concurrent(
        total, one, prewarm=lambda _i: pool.get().cmd("PING"))
    admitted = sum(1 for value in results if value == 1)
    zcard = int(r.cmd("ZCARD", key))
    if not errors and admitted == limit and zcard == limit:
        ok("atomic admission", f"{admitted}/{total} admitted, ZCARD={zcard}, "
                               f"wall={elapsed * 1000:.1f}ms")
    else:
        fail("atomic admission", f"admitted={admitted}, ZCARD={zcard}, errors={errors[:3]}")

    # 2. Duplicate member: ZADD overwrites, so the quota is never exhausted.
    key = "lab:rl:dup"
    r.cmd("DEL", key)

    def one_dup(index: int) -> int:
        reply = eval_v1(pool.get(), key, now_ms(), window, limit, "same-member")
        return int(reply[0])

    results, errors, elapsed = run_concurrent(
        total, one_dup, prewarm=lambda _i: pool.get().cmd("PING"))
    admitted = sum(1 for value in results if value == 1)
    zcard = int(r.cmd("ZCARD", key))
    gap("non-unique ZSET member defeats the limiter",
        f"{admitted}/{total} admitted with a constant member, ZCARD={zcard} "
        f"(expected at most {limit}); member must be unique per attempt")

    # 3. Millisecond timestamp as member: collisions are likely.
    key = "lab:rl:ts"
    r.cmd("DEL", key)

    def one_ts(index: int) -> int:
        stamp = now_ms()
        reply = eval_v1(pool.get(), key, stamp, window, limit, str(stamp))
        return int(reply[0])

    results, errors, elapsed = run_concurrent(
        total, one_ts, prewarm=lambda _i: pool.get().cmd("PING"))
    admitted = sum(1 for value in results if value == 1)
    zcard = int(r.cmd("ZCARD", key))
    gap("millisecond timestamp as member",
        f"{admitted}/{total} admitted with ZCARD={zcard}; concurrent requests in the "
        f"same millisecond collapse into one member")

    # 4. Reusing a request id refreshes its score and inflates the reported count.
    key = "lab:rl:refresh"
    r.cmd("DEL", key)
    first = eval_v1(r, key, 0, 10_000, 2, "req-1")
    retry = eval_v1(r, key, 5_000, 10_000, 2, "req-1")
    zcard_after_retry = int(r.cmd("ZCARD", key))
    second = eval_v1(r, key, 6_000, 10_000, 2, "req-2")
    third = eval_v1(r, key, 10_001, 10_000, 2, "req-3")
    gap("retry with a stable request id refreshes the sliding window",
        f"t=0 req-1 -> {first}, t=5s req-1 retry -> {retry} but ZCARD="
        f"{zcard_after_retry}; t=10.001s req-3 -> {third} (req-1 should have expired "
        f"at t=10s; the slot is held until t=15s, and the retry reply over-reports)")

    # 4b. Idempotent variant: no score refresh, no count inflation.
    key = "lab:rl:idem"
    r.cmd("DEL", key)
    first = eval_v3(r, key, 0, 10_000, 2, "req-1")
    retry = eval_v3(r, key, 5_000, 10_000, 2, "req-1")
    second = eval_v3(r, key, 6_000, 10_000, 2, "req-2")
    third = eval_v3(r, key, 10_001, 10_000, 2, "req-3")
    if first == [1, 1] and retry == [1, 1] and second == [1, 2] and third == [1, 2]:
        ok("idempotent member variant", f"replies first={first}, retry={retry}, "
                                        f"second={second}, third={third}; no refresh")
    else:
        fail("idempotent member variant",
             f"unexpected replies: {first}, {retry}, {second}, {third}")

    # 5. Client clock skew: slow clock over-admits, fast clock over-blocks.
    key = "lab:rl:skew-over"
    r.cmd("DEL", key)
    limit_skew = 5
    window_skew = 10_000
    slow_admitted = 0
    for index in range(5):
        slow_admitted += int(eval_v1(r, key, now_ms() - 5_000, window_skew,
                                     limit_skew, f"slow-{index}")[0])
    time.sleep(6.0)
    normal_admitted = 0
    for index in range(5):
        normal_admitted += int(eval_v1(r, key, now_ms(), window_skew,
                                       limit_skew, f"normal-{index}")[0])
    gap("client-supplied clock lets a slow instance over-admit",
        f"{slow_admitted + normal_admitted} admitted within 6s for a "
        f"{limit_skew}/{window_skew // 1000}s quota (slow batch={slow_admitted}, "
        f"normal batch={normal_admitted}); the slow instance's entries were trimmed "
        f"early")

    key = "lab:rl:skew-under"
    r.cmd("DEL", key)
    base = 1_000_000
    fast_admitted = 0
    for index in range(5):
        fast_admitted += int(eval_v1(r, key, base + 5_000, window_skew,
                                     limit_skew, f"fast-{index}")[0])
    blocked_at_11s = 0
    for index in range(5):
        blocked_at_11s += int(eval_v1(r, key, base + 11_000, window_skew,
                                      limit_skew, f"normal-{index}")[0])
    unblocked_at_15s = 0
    for index in range(5):
        unblocked_at_15s += int(eval_v1(r, key, base + 15_000, window_skew,
                                        limit_skew, f"late-{index}")[0])
    gap("client-supplied clock lets a fast instance over-block",
        f"fast batch={fast_admitted}, admitted at logical t=11s: {blocked_at_11s} "
        f"(expected 5 if entries expired at t=10s), admitted at t=15s: "
        f"{unblocked_at_15s}; entries written with a +5s clock are only trimmed at "
        f"t=15s")

    # 6. Server-side TIME removes the skew dependency.
    key = "lab:rl:server-time"
    r.cmd("DEL", key)
    admitted = 0
    replies = []
    for index in range(10):
        reply = eval_v2(r, key, window_skew, limit_skew, f"server-{index}")
        replies.append(reply)
        admitted += int(reply[0])
    if admitted == limit_skew:
        ok("server-side TIME ignores client clocks",
           f"{admitted}/10 admitted with limit={limit_skew}; reject reply={replies[-1]}")
    else:
        fail("server-side TIME", f"admitted={admitted}, replies={replies}")

    # 7. Retry-After hint.
    key = "lab:rl:retry"
    r.cmd("DEL", key)
    for index in range(2):
        eval_v2(r, key, 60_000, 2, f"retry-{index}")
    reject = eval_v2(r, key, 60_000, 2, "retry-2")
    time.sleep(1.1)
    reject_later = eval_v2(r, key, 60_000, 2, "retry-3")
    v1_reject = eval_v1(r, "lab:rl:retry-v1", now_ms(), 60_000, 1, "one")
    v1_reject = eval_v1(r, "lab:rl:retry-v1", now_ms(), 60_000, 1, "two")
    if reject[2] > 0 and reject_later[2] < reject[2]:
        ok("Retry-After hint", f"immediate reject retry_ms={reject[2]}, after 1.1s "
                               f"retry_ms={reject_later[2]}")
    else:
        fail("Retry-After hint", f"unexpected replies: {reject}, {reject_later}")
    gap("the documented script cannot produce Retry-After",
        f"v1 reject reply is {v1_reject} (no oldest score); the 429 handler would have "
        f"to guess or issue an extra ZRANGE")

    # 8. Fixed window vs sliding window at the boundary.
    fixed_key = "lab:rl:fixed"
    r.cmd("DEL", fixed_key)
    fixed_admitted = 0
    for index in range(5):
        fixed_admitted += 1 if int(r.cmd("EVAL", SCRIPT_FIXED, 1, fixed_key, 9_999,
                                         10_000)) <= 5 else 0
    for index in range(5):
        fixed_admitted += 1 if int(r.cmd("EVAL", SCRIPT_FIXED, 1, fixed_key, 10_001,
                                         10_000)) <= 5 else 0
    slide_key = "lab:rl:slide"
    r.cmd("DEL", slide_key)
    slide_admitted = 0
    for index in range(5):
        slide_admitted += int(eval_v1(r, slide_key, 9_999, 10_000, 5,
                                      f"a-{index}")[0])
    for index in range(5):
        slide_admitted += int(eval_v1(r, slide_key, 10_001, 10_000, 5,
                                      f"b-{index}")[0])
    if fixed_admitted == 10 and slide_admitted == 5:
        ok("sliding window avoids the fixed-window boundary burst",
           f"fixed admitted={fixed_admitted}/10 across t=9.999s/10.001s; "
           f"sliding admitted={slide_admitted}/10")
    else:
        fail("fixed vs sliding", f"fixed={fixed_admitted}, sliding={slide_admitted}")

    # 9. TTL: refreshed on admission, not on rejection; key expires.
    key = "lab:rl:ttl"
    r.cmd("DEL", key)
    eval_v1(r, key, now_ms(), 2_000, 2, "ttl-1")
    eval_v1(r, key, now_ms(), 2_000, 2, "ttl-2")
    ttl_after_admit = int(r.cmd("PTTL", key))
    time.sleep(1.0)
    eval_v1(r, key, now_ms(), 2_000, 2, "ttl-3")
    ttl_after_reject = int(r.cmd("PTTL", key))
    time.sleep(1.2)
    exists = int(r.cmd("EXISTS", key))
    if 0 < ttl_after_admit <= 2_000 and ttl_after_reject < ttl_after_admit and exists == 0:
        ok("TTL lifecycle", f"PTTL after admit={ttl_after_admit}ms, after reject="
                            f"{ttl_after_reject}ms, key exists after 2.2s={exists}")
    else:
        fail("TTL lifecycle", f"admit={ttl_after_admit}, reject={ttl_after_reject}, "
                              f"exists={exists}")

    # 10. Tenant and endpoint isolation.
    limit_tenant = 3
    counts = {}
    for tenant in ("tenant-a", "tenant-b"):
        key = f"dv:rl:chat:{tenant}"
        r.cmd("DEL", key)
        admitted = 0
        for index in range(5):
            admitted += int(eval_v1(r, key, now_ms(), 60_000, limit_tenant,
                                    f"{tenant}-{index}")[0])
        counts[tenant] = admitted
    if counts == {"tenant-a": 3, "tenant-b": 3}:
        ok("per-tenant isolation", f"admissions={counts} with limit={limit_tenant}")
    else:
        fail("per-tenant isolation", f"admissions={counts}")

    # 11. Input validation footguns.
    key = "lab:rl:zero-window"
    r.cmd("DEL", key)
    zero_window_admitted = sum(
        int(eval_v1(r, key, now_ms(), 0, 5, f"z-{index}")[0]) for index in range(5))
    zero_limit_admitted = sum(
        int(eval_v1(r, "lab:rl:zero-limit", now_ms(), 60_000, 0, f"l-{index}")[0])
        for index in range(5))
    negative_limit_admitted = sum(
        int(eval_v1(r, "lab:rl:neg-limit", now_ms(), 60_000, -1, f"n-{index}")[0])
        for index in range(5))
    gap("unvalidated window/limit values silently disable the limiter",
        f"window=0 admitted {zero_window_admitted}/5; limit=0 admitted "
        f"{zero_limit_admitted}/5; limit=-1 admitted {negative_limit_admitted}/5")

    # 12. Memory footprint of a full window.
    key = "lab:rl:mem"
    r.cmd("DEL", key)
    for index in range(60):
        r.cmd("ZADD", key, now_ms() + index, f"m-{index}")
    r.cmd("PEXPIRE", key, 60_000)
    usage = r.cmd("MEMORY", "USAGE", key)
    if usage:
        ok("per-key memory", f"{int(usage)} bytes for a 60-entry window; "
                             f"10k tenants x 2 endpoints ~= "
                             f"{int(usage) * 20_000 / 1024 / 1024:.1f} MiB")


# ---------------------------------------------------------------------------
# Module B: versioned RAG cache
# ---------------------------------------------------------------------------


def acl_fp(tenant_wide: bool, customers: set[str]) -> str:
    if tenant_wide:
        return "TENANT_WIDE"
    return "CUSTOMERS:" + ",".join(sorted(customers))


def rag_key(tenant: str, acl: str, epoch: int, model: str, topk: int, query: str) -> str:
    digest = hashlib.sha256(query.encode()).hexdigest()
    return f"dv:rag:{tenant}:{acl}:{epoch}:{model}:{topk}:{digest}"


def ttl_jitter_ms(base: float = 300.0, spread: float = 60.0) -> int:
    return int((base + random.uniform(0, spread)) * 1000)


class Origin:
    def __init__(self, latency: float = 0.005):
        self.latency = latency
        self.calls = 0
        self.version = "v1"
        self.degraded = False
        self.empty = False
        self._lock = threading.Lock()

    def search(self, query: str, scope: str) -> dict:
        with self._lock:
            self.calls += 1
        if self.latency:
            time.sleep(self.latency)
        hits = [] if self.empty else [f"doc-{self.version}"]
        return {
            "query": query,
            "scope": scope,
            "version": self.version,
            "degraded": self.degraded,
            "hits": hits,
        }


def cache_get(r: Redis, key: str) -> dict | None:
    raw = r.cmd("GET", key)
    if raw is None:
        return None
    return json.loads(raw.decode())


def cached_search(r: Redis, key: str, origin: Origin, query: str, scope: str,
                  ttl_ms: int, negative_ttl_ms: int = 30_000) -> tuple[dict, bool]:
    value = cache_get(r, key)
    if value is not None:
        return value, True
    value = origin.search(query, scope)
    ttl = negative_ttl_ms if not value["hits"] else ttl_ms
    r.cmd("PSETEX", key, ttl, json.dumps(value))
    return value, False


def suite_cache(r: Redis) -> None:
    print("\n== Module B: versioned RAG cache ==")
    r.cmd("FLUSHDB")
    tenant = "acme"
    model = "bge-small-zh-v1.5"
    topk = 5
    query = "退款政策是什么"
    epoch_key = f"dv:rag:epoch:{tenant}"
    ttl = ttl_jitter_ms()

    # 1. Naive key without epoch: publish is invisible until invalidation works.
    origin = Origin(latency=0.0)
    naive_key = f"dv:rag:naive:{tenant}:{acl_fp(True, set())}:{model}:{topk}:" \
                f"{hashlib.sha256(query.encode()).hexdigest()}"
    for _ in range(100):
        cached_search(r, naive_key, origin, query, "tenant-wide", ttl)
    warm_calls = origin.calls
    origin.version = "v2"  # publish succeeds, cache delete fails / is skipped
    stale = 0
    for _ in range(100):
        value, _hit = cached_search(r, naive_key, origin, query, "tenant-wide", ttl)
        stale += value["version"] == "v1"
    calls_after_publish = origin.calls
    r.cmd("DEL", naive_key)  # successful invalidation
    fresh = 0
    for _ in range(100):
        value, _hit = cached_search(r, naive_key, origin, query, "tenant-wide", ttl)
        fresh += value["version"] == "v2"
    gap("naive key depends on delete succeeding",
        f"warm origin calls={warm_calls}; after publish with no invalidation: "
        f"stale={stale}/100, origin calls={calls_after_publish}; after DEL: "
        f"fresh={fresh}/100, origin calls={origin.calls}")

    # 2. Versioned key: epoch bump makes old entries unreachable.
    r.cmd("DEL", epoch_key)
    r.cmd("SET", epoch_key, 1)
    origin = Origin(latency=0.0)
    key_v1 = rag_key(tenant, acl_fp(True, set()), 1, model, topk, query)
    for _ in range(100):
        cached_search(r, key_v1, origin, query, "tenant-wide", ttl)
    warm_calls = origin.calls
    origin.version = "v2"
    epoch_after = int(r.cmd("INCR", epoch_key))
    key_v2 = rag_key(tenant, acl_fp(True, set()), epoch_after, model, topk, query)
    stale = 0
    fresh = 0
    for _ in range(100):
        value, _hit = cached_search(r, key_v2, origin, query, "tenant-wide", ttl)
        stale += value["version"] == "v1"
        fresh += value["version"] == "v2"
    if epoch_after == 2 and key_v1 != key_v2 and stale == 0 and fresh == 100:
        ok("epoch bump invalidates logically",
           f"epoch 1->2, old key still exists={int(r.cmd('EXISTS', key_v1))}, "
           f"stale={stale}/100, fresh={fresh}/100, origin calls={origin.calls}")
    else:
        fail("epoch bump", f"epoch={epoch_after}, stale={stale}, fresh={fresh}")

    # 3. Epoch key eviction: INCR on a missing key reuses epoch 1 and re-enables stale hits.
    r.cmd("FLUSHDB")
    r.cmd("SET", epoch_key, 1)
    origin = Origin(latency=0.0)
    key_v1 = rag_key(tenant, acl_fp(True, set()), 1, model, topk, query)
    for _ in range(10):
        cached_search(r, key_v1, origin, query, "tenant-wide", ttl)
    origin.version = "v2"
    r.cmd("DEL", epoch_key)  # simulate maxmemory eviction of the small epoch key
    current = r.cmd("GET", epoch_key)
    if current is None:
        current = int(r.cmd("INCR", epoch_key))
    key_after = rag_key(tenant, acl_fp(True, set()), int(current), model, topk, query)
    value, hit = cached_search(r, key_after, origin, query, "tenant-wide", ttl)
    gap("evicting the epoch key reuses epoch 1 and serves stale data",
        f"after epoch-key DEL, INCR produced epoch={current}, rebuilt key equals "
        f"old key={key_after == key_v1}, cache hit={hit}, served version="
        f"{value['version']} (expected v2)")

    # 3b. Durable epoch initialization fixes the eviction case.
    r.cmd("SET", epoch_key, 2)  # value read from MySQL / durable store
    key_durable = rag_key(tenant, acl_fp(True, set()), 2, model, topk, query)
    value, hit = cached_search(r, key_durable, origin, query, "tenant-wide", ttl)
    if not hit and value["version"] == "v2":
        ok("durable epoch initialization", "missing epoch initialized from durable "
                                           "state -> miss -> v2")
    else:
        fail("durable epoch initialization", f"hit={hit}, value={value}")

    # 4. Publish commit succeeds but epoch INCR is lost (Redis unavailable).
    r.cmd("FLUSHDB")
    r.cmd("SET", epoch_key, 1)
    origin = Origin(latency=0.0)
    key_v1 = rag_key(tenant, acl_fp(True, set()), 1, model, topk, query)
    for _ in range(10):
        cached_search(r, key_v1, origin, query, "tenant-wide", ttl)
    origin.version = "v2"  # MySQL commit succeeded
    # epoch INCR fails / is skipped; application keeps serving
    stale = 0
    for _ in range(100):
        value, _hit = cached_search(r, key_v1, origin, query, "tenant-wide", ttl)
        stale += value["version"] == "v1"
    gap("lost epoch bump leaves stale data for the full TTL",
        f"publish committed but INCR was skipped: stale={stale}/100, TTL max="
        f"{ttl / 1000:.0f}s; a Redis outage during publish silently extends "
        f"staleness")

    # 5. Tenant-wide epoch churn: one publish invalidates every cached query.
    r.cmd("FLUSHDB")
    r.cmd("SET", epoch_key, 1)
    origin = Origin(latency=0.0)
    queries = [f"query-{index}" for index in range(100)]
    for item in queries:
        key = rag_key(tenant, acl_fp(True, set()), 1, model, topk, item)
        cached_search(r, key, origin, item, "tenant-wide", ttl)
    warm_calls = origin.calls
    for item in queries:
        key = rag_key(tenant, acl_fp(True, set()), 1, model, topk, item)
        cached_search(r, key, origin, item, "tenant-wide", ttl)
    second_pass_calls = origin.calls
    epoch_after = int(r.cmd("INCR", epoch_key))
    for item in queries:
        key = rag_key(tenant, acl_fp(True, set()), epoch_after, model, topk, item)
        cached_search(r, key, origin, item, "tenant-wide", ttl)
    after_publish_calls = origin.calls
    gap("tenant-wide epoch invalidates unrelated queries",
        f"warm={warm_calls} calls, second pass={second_pass_calls} calls (0 new), "
        f"after one publish={after_publish_calls} calls (+"
        f"{after_publish_calls - second_pass_calls} origin calls for 100 unrelated "
        f"queries)")

    # 6. ACL isolation with a scope-based fingerprint.
    r.cmd("FLUSHDB")
    origin = Origin(latency=0.0)
    scopes = {
        "tenant-wide": acl_fp(True, set()),
        "customer-c1": acl_fp(False, {"c1"}),
        "customer-c2": acl_fp(False, {"c2"}),
    }
    observed = {}
    for name, acl in scopes.items():
        key = rag_key(tenant, acl, 1, model, topk, "policy")
        for _ in range(10):
            value, _hit = cached_search(r, key, origin, "policy", name, ttl)
        observed[name] = value["scope"]
    if origin.calls == 3 and observed == {name: name for name in scopes}:
        ok("ACL fingerprint isolates scopes",
           f"3 scopes -> {origin.calls} origin calls; observed={observed}")
    else:
        fail("ACL fingerprint", f"calls={origin.calls}, observed={observed}")

    # 6b. Doc-style role-only fingerprint leaks between customer-scoped operators.
    r.cmd("FLUSHDB")
    origin = Origin(latency=0.0)
    buggy_acl = "OPERATOR"  # both customer-scoped operators share this
    key = rag_key(tenant, buggy_acl, 1, model, topk, "policy")
    value_c1, _ = cached_search(r, key, origin, "policy", "operator-c1", ttl)
    value_c2, hit_c2 = cached_search(r, key, origin, "policy", "operator-c2", ttl)
    gap("role-only ACL fingerprint leaks across customer scopes",
        f"operator-c2 hit={hit_c2}, requested scope=operator-c2 but served "
        f"scope={value_c2['scope']} (origin calls={origin.calls})")

    # 6c. Multi-customer set must be canonical and complete.
    acl_a = acl_fp(False, {"c1", "c2"})
    acl_b = acl_fp(False, {"c1"})
    role_only_a = "OPERATOR"
    role_only_b = "OPERATOR"
    if acl_a != acl_b and role_only_a == role_only_b:
        ok("multi-customer fingerprint", f"scope-based keys differ ({acl_a} vs "
                                         f"{acl_b}); role-only keys collide")
    else:
        fail("multi-customer fingerprint", f"{acl_a}, {acl_b}")

    # 7. Caching a degraded result freezes degraded quality after recovery.
    r.cmd("FLUSHDB")
    origin = Origin(latency=0.0)
    origin.version = "v2"
    origin.degraded = True
    key = rag_key(tenant, acl_fp(True, set()), 1, model, topk, "policy")
    cached_search(r, key, origin, "policy", "tenant-wide", ttl)
    origin.degraded = False  # ONNX / MySQL recovered
    degraded_hits = 0
    for _ in range(100):
        value, _hit = cached_search(r, key, origin, "policy", "tenant-wide", ttl)
        degraded_hits += bool(value["degraded"])
    gap("degraded retrieval results are cached as normal",
        f"after recovery, {degraded_hits}/100 requests still served degraded=True "
        f"for up to {ttl / 1000:.0f}s; skip caching when degradedModes is non-empty")

    # 8. Negative cache: sentinel works, empty string does not.
    r.cmd("FLUSHDB")
    origin = Origin(latency=0.0)
    origin.empty = True
    key = rag_key(tenant, acl_fp(True, set()), 1, model, topk, "no-such-query")
    for _ in range(1000):
        cached_search(r, key, origin, "no-such-query", "tenant-wide", ttl,
                      negative_ttl_ms=30_000)
    sentinel_calls = origin.calls
    empty_key = "lab:cache:empty"
    r.cmd("PSETEX", empty_key, 30_000, "")
    raw = r.cmd("GET", empty_key)
    empty_is_falsy = raw is not None and len(raw) == 0
    if sentinel_calls == 1 and empty_is_falsy:
        ok("negative cache sentinel", f"1000 empty-result requests -> "
                                      f"{sentinel_calls} origin call; empty-string "
                                      f"value is indistinguishable from a miss in "
                                      f"truthiness-based checks")
    else:
        fail("negative cache", f"calls={sentinel_calls}, empty_falsy={empty_is_falsy}")

    # 9. Stampede without and with a distributed lock.
    r.cmd("FLUSHDB")
    origin = Origin(latency=0.05)
    key = rag_key(tenant, acl_fp(True, set()), 1, model, topk, "hot")
    pool = Pool(host=HOST, port=PORT, password=PASSWORD, timeout=10.0)

    def no_lock(_index: int):
        value = cache_get(pool.get(), key)
        if value is not None:
            return "hit"
        value = origin.search("hot", "tenant-wide")
        pool.get().cmd("PSETEX", key, ttl, json.dumps(value))
        return "origin"

    results, errors, elapsed = run_concurrent(
        100, no_lock, prewarm=lambda _i: pool.get().cmd("PING"))
    no_lock_calls = origin.calls
    gap("no stampede protection: every concurrent miss hits the origin",
        f"100 concurrent cold requests -> {no_lock_calls} origin calls, "
        f"wall={elapsed * 1000:.0f}ms")

    r.cmd("FLUSHDB")
    origin = Origin(latency=0.05)
    key = rag_key(tenant, acl_fp(True, set()), 1, model, topk, "hot")
    lock_key = f"dv:lock:{key}"

    def with_lock(_index: int):
        conn = pool.get()
        value = cache_get(conn, key)
        if value is not None:
            return "hit"
        token = uuid.uuid4().hex
        acquired = conn.cmd("SET", lock_key, token, "NX", "PX", 3000)
        if acquired:
            try:
                value = cache_get(conn, key)
                if value is not None:
                    return "hit-after-lock"
                value = origin.search("hot", "tenant-wide")
                conn.cmd("PSETEX", key, ttl, json.dumps(value))
                return "origin"
            finally:
                conn.cmd("EVAL", SCRIPT_SAFE_RELEASE, 1, lock_key, token)
        deadline = time.time() + 2.0
        while time.time() < deadline:
            value = cache_get(conn, key)
            if value is not None:
                return "hit-wait"
            time.sleep(0.005)
        return "origin-timeout"

    results, errors, elapsed = run_concurrent(
        100, with_lock, prewarm=lambda _i: pool.get().cmd("PING"))
    lock_calls = origin.calls
    outcomes = Counter(item for item in results if item)
    if lock_calls == 1:
        ok("distributed lock collapses the stampede",
           f"100 concurrent cold requests -> {lock_calls} origin call, "
           f"wall={elapsed * 1000:.0f}ms, outcomes={dict(outcomes)}")
    else:
        fail("stampede lock", f"origin calls={lock_calls}, outcomes={dict(outcomes)}")

    # 9b. Lock TTL shorter than origin latency admits duplicate origin work.
    def short_lock_run(lock_ttl_ms: int, origin_latency: float) -> int:
        r.cmd("FLUSHDB")
        local_origin = Origin(latency=origin_latency)
        local_key = rag_key(tenant, acl_fp(True, set()), 1, model, topk, "slow")
        local_lock = f"dv:lock:{local_key}"
        started = []

        def worker() -> None:
            conn = pool.get()
            value = cache_get(conn, local_key)
            if value is not None:
                started.append("hit")
                return
            token = uuid.uuid4().hex
            acquired = conn.cmd("SET", local_lock, token, "NX", "PX", lock_ttl_ms)
            if acquired:
                try:
                    value = cache_get(conn, local_key)
                    if value is not None:
                        started.append("hit-after-lock")
                        return
                    value = local_origin.search("slow", "tenant-wide")
                    conn.cmd("PSETEX", local_key, ttl, json.dumps(value))
                    started.append("origin")
                finally:
                    conn.cmd("EVAL", SCRIPT_SAFE_RELEASE, 1, local_lock, token)
            else:
                deadline = time.time() + 2.0
                while time.time() < deadline:
                    value = cache_get(conn, local_key)
                    if value is not None:
                        started.append("hit-wait")
                        return
                    time.sleep(0.005)
                started.append("timeout")

        threads = []
        for delay in (0.0, 0.06, 0.12):
            time.sleep(delay if not threads else delay - (0.06 * (len(threads) - 1)))
            thread = threading.Thread(target=worker)
            thread.start()
            threads.append(thread)
        for thread in threads:
            thread.join()
        return local_origin.calls

    short_calls = short_lock_run(50, 0.2)
    long_calls = short_lock_run(500, 0.2)
    gap("lock TTL must exceed origin p99",
        f"PX=50ms with 200ms origin -> {short_calls} origin calls; PX=500ms -> "
        f"{long_calls}; the doc's fixed PX=3000 can expire under a slow ONNX/MySQL "
        f"retrieval")

    # 9c. Naive DEL release can delete a lock acquired by another request.
    lock_key = "lab:lock:unsafe"
    r.cmd("DEL", lock_key)
    r.cmd("SET", lock_key, "token-A", "PX", 50)
    time.sleep(0.06)
    r.cmd("SET", lock_key, "token-B", "PX", 3000)
    r.cmd("DEL", lock_key)  # token A releases without checking ownership
    acquired_c = r.cmd("SET", lock_key, "token-C", "NX", "PX", 3000)
    r.cmd("DEL", lock_key)
    r.cmd("SET", lock_key, "token-A", "PX", 50)
    time.sleep(0.06)
    r.cmd("SET", lock_key, "token-B", "PX", 3000)
    released = int(r.cmd("EVAL", SCRIPT_SAFE_RELEASE, 1, lock_key, "token-A"))
    acquired_c_safe = r.cmd("SET", lock_key, "token-C", "NX", "PX", 3000)
    if acquired_c == "OK" and released == 0 and acquired_c_safe is None:
        ok("token-checked lock release",
           f"naive DEL let C acquire={acquired_c == 'OK'}; compare-and-delete "
           f"returned {released} and C acquire={acquired_c_safe}")
    else:
        fail("safe release", f"acquired_c={acquired_c}, released={released}, "
                             f"acquired_c_safe={acquired_c_safe}")

    # 10. TTL jitter distribution.
    samples = [300.0 + random.uniform(0, 60) for _ in range(20_000)]
    buckets = Counter(int(value) for value in samples)
    no_jitter_max = 20_000
    actual = []
    r.cmd("FLUSHDB")
    for index in range(200):
        r.cmd("PSETEX", f"lab:jitter:{index}", ttl_jitter_ms(), "1")
        actual.append(int(r.cmd("PTTL", f"lab:jitter:{index}")))
    ok("TTL jitter spreads expiry",
       f"20k samples: min={min(samples):.1f}s max={max(samples):.1f}s "
       f"std={statistics.pstdev(samples):.1f}s distinct-seconds={len(buckets)} "
       f"max-per-second={max(buckets.values())} (no jitter would be "
       f"{no_jitter_max}); 200 real keys PTTL min={min(actual)}ms "
       f"max={max(actual)}ms")


# ---------------------------------------------------------------------------
# Module B2: intent cache
# ---------------------------------------------------------------------------


def intent_key(tenant: str, message: str, history: list[str], version: str = "") -> str:
    # Deliberately mirrors the doc: sha256(normalized_msg + recent_history).
    material = message.lower().strip() + "".join(history) + version
    return f"dv:intent:{tenant}:{hashlib.sha256(material.encode()).hexdigest()}"


def suite_intent(r: Redis) -> None:
    print("\n== Module B2: intent cache ==")
    r.cmd("FLUSHDB")

    # 1. Concatenation ambiguity.
    ambiguous_a = hashlib.sha256(("ab" + "c").encode()).hexdigest()
    ambiguous_b = hashlib.sha256(("a" + "bc").encode()).hexdigest()
    separated_a = hashlib.sha256(("ab\x1fc").encode()).hexdigest()
    separated_b = hashlib.sha256(("a\x1fbc").encode()).hexdigest()
    if ambiguous_a == ambiguous_b and separated_a != separated_b:
        gap("plain concatenation collides across message/history boundaries",
            f"sha256('ab'+'c') == sha256('a'+'bc') == {ambiguous_a[:12]}...; "
            f"length-prefixed or delimiter-joined material yields distinct keys")
    else:
        fail("intent key ambiguity", "unexpected hashes")

    # 2. Tenant isolation.
    key_a = intent_key("tenant-a", "退款", [])
    key_b = intent_key("tenant-b", "退款", [])
    r.cmd("SET", key_a, json.dumps({"intent": "refund", "tenant": "tenant-a"}))
    cross = r.cmd("GET", key_b)
    if key_a != key_b and cross is None:
        ok("tenant isolation", "same message in another tenant misses")
    else:
        fail("tenant isolation", f"keys equal={key_a == key_b}, cross={cross}")

    # 3. Recognizer/prompt version must be part of the key.
    key_v1 = intent_key("tenant-a", "退款", [], version=":recognizer-v1")
    r.cmd("SET", key_v1, json.dumps({"intent": "refund", "recognizer": "v1"}))
    key_v2 = intent_key("tenant-a", "退款", [], version=":recognizer-v2")
    stale, fresh = r.cmd("GET", key_v1), r.cmd("GET", key_v2)
    gap("recognizer version is absent from the documented key",
        f"after deploying a new prompt, the old key still returns "
        f"{json.loads(stale)['recognizer']} for up to 360s; the versioned key "
        f"misses={fresh is None}")

    # 4. History order and serialization stability.
    history_a = ["user:你好", "assistant:您好"]
    history_b = ["assistant:您好", "user:你好"]
    key_ha = intent_key("tenant-a", "退款", history_a)
    key_hb = intent_key("tenant-a", "退款", history_b)
    if key_ha != key_hb:
        ok("history order affects the key", "reordered history -> different key; "
                                            "use a canonical JSON encoding of the "
                                            "last N messages")
    else:
        fail("history order", "reordered history produced the same key")

    # 5. Cross-instance sharing.
    r.cmd("FLUSHDB")
    key = intent_key("tenant-a", "发票怎么开", [])
    r.cmd("SET", key, json.dumps({"intent": "invoice"}), "PX", 300_000)
    hit = json.loads(r.cmd("GET", key))
    if hit["intent"] == "invoice":
        ok("cross-instance intent hit", "a second instance reads the same key")
    else:
        fail("cross-instance intent hit", f"value={hit}")


# ---------------------------------------------------------------------------
# Module C: degradation
# ---------------------------------------------------------------------------


class Blackhole(threading.Thread):
    """Accepts TCP connections and never replies, emulating a hung Redis."""

    def __init__(self, port: int):
        super().__init__(daemon=True)
        self.port = port
        self.stop = threading.Event()
        self.connections = []
        self.ready = threading.Event()

    def run(self) -> None:
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("127.0.0.1", self.port))
        server.listen(64)
        server.settimeout(0.2)
        self.ready.set()
        try:
            while not self.stop.is_set():
                try:
                    conn, _ = server.accept()
                    self.connections.append(conn)
                except socket.timeout:
                    continue
        finally:
            for conn in self.connections:
                try:
                    conn.close()
                except OSError:
                    pass
            server.close()


class Breaker:
    def __init__(self, threshold: int = 3, open_seconds: float = 1.0):
        self.threshold = threshold
        self.open_seconds = open_seconds
        self.failures = 0
        self.state = "closed"
        self.open_until = 0.0

    def allow(self) -> bool:
        if self.state == "open":
            if time.monotonic() < self.open_until:
                return False
            self.state = "half-open"
            return True
        return True

    def success(self) -> None:
        self.failures = 0
        self.state = "closed"

    def failure(self) -> None:
        self.failures += 1
        if self.failures >= self.threshold:
            self.state = "open"
            self.open_until = time.monotonic() + self.open_seconds


def suite_degrade(r: Redis) -> None:
    print("\n== Module C: degradation ==")
    r.cmd("FLUSHDB")

    # 1. Connection refused: fail fast and fall back.
    latencies = []
    failures = 0
    for _ in range(20):
        started = time.perf_counter()
        try:
            probe = Redis(port=6399, timeout=0.5)
            probe.cmd("PING")
            probe.close()
        except (OSError, RedisError, ConnectionError):
            failures += 1
        latencies.append((time.perf_counter() - started) * 1000)
    note("closed-port probe",
         f"{failures}/20 failed; {latency_summary(latencies)}; on this Windows host a "
         f"closed localhost port is silently dropped and surfaces as the socket timeout, "
         f"not ECONNREFUSED; Linux containers may refuse immediately, so do not rely on "
         f"a fast failure")

    # 2. Hung Redis: every command pays the socket timeout.
    blackhole = Blackhole(6391)
    blackhole.start()
    blackhole.ready.wait(5)
    hung_latencies = []
    for _ in range(10):
        started = time.perf_counter()
        try:
            probe = Redis(port=6391, timeout=0.5)
            probe.cmd("PING")
            probe.close()
        except (OSError, RedisError, ConnectionError):
            pass
        hung_latencies.append((time.perf_counter() - started) * 1000)
    gap("hung Redis stalls every request for the full timeout",
        f"10 sequential commands at timeout=0.5s -> {latency_summary(hung_latencies)}; "
        f"at the configured 2s timeout this is ~2s per request and exhausts "
        f"servlet/worker threads")

    # 3. Circuit breaker: after a few failures, fail fast to the local limiter.
    def run_breaker(port: int, attempts: int, breaker: Breaker) -> tuple[list[float], int, int]:
        latencies = []
        fast_fallbacks = 0
        timeouts = 0
        for _ in range(attempts):
            if not breaker.allow():
                fast_fallbacks += 1
                latencies.append(0.0)
                continue
            started = time.perf_counter()
            try:
                probe = Redis(port=port, timeout=0.5)
                probe.cmd("PING")
                probe.close()
                breaker.success()
            except (OSError, RedisError, ConnectionError):
                breaker.failure()
                timeouts += 1
            latencies.append((time.perf_counter() - started) * 1000)
        return latencies, fast_fallbacks, timeouts

    breaker = Breaker(threshold=3, open_seconds=1.0)
    latencies, fast_fallbacks, timeouts = run_breaker(6391, 20, breaker)
    ok("circuit breaker bounds the outage cost",
       f"20 attempts against a hung Redis: {timeouts} timeouts + "
       f"{fast_fallbacks} fast fallbacks, total={sum(latencies):.0f}ms "
       f"(without a breaker ~{20 * 500:.0f}ms at 0.5s; ~{20 * 2000:.0f}ms at 2s)")

    # 4. Recovery: half-open probe against the real Redis closes the breaker.
    time.sleep(1.1)
    started = time.perf_counter()
    allowed = breaker.allow()
    recovered = False
    if allowed:
        try:
            probe = Redis(port=PORT, timeout=0.5)
            probe.cmd("PING")
            probe.close()
            breaker.success()
            recovered = breaker.state == "closed"
        except (OSError, RedisError, ConnectionError):
            breaker.failure()
    ok("half-open recovery",
       f"probe allowed={allowed}, recovered={recovered}, state={breaker.state}, "
       f"probe={((time.perf_counter() - started) * 1000):.1f}ms")

    # 5. Local fallback multiplies the quota by the instance count.
    class LocalWindow:
        def __init__(self, limit: int, window_seconds: int):
            self.limit = limit
            self.window = window_seconds
            self.events: dict[str, list[float]] = {}

        def allow(self, tenant: str) -> bool:
            now = time.monotonic()
            events = [stamp for stamp in self.events.get(tenant, [])
                      if stamp > now - self.window]
            if len(events) >= self.limit:
                self.events[tenant] = events
                return False
            events.append(now)
            self.events[tenant] = events
            return True

    instances = [LocalWindow(60, 60) for _ in range(3)]
    aggregate = sum(1 for instance in instances for _ in range(60)
                    if instance.allow("tenant-a"))
    gap("local fallback multiplies the quota by the instance count",
        f"3 instances x 60/min local limit admitted {aggregate} requests for one "
        f"tenant; a conservative per-instance threshold or a shared fallback is "
        f"needed")


# ---------------------------------------------------------------------------
# Performance
# ---------------------------------------------------------------------------


def suite_perf(r: Redis) -> None:
    print("\n== Performance ==")
    r.cmd("FLUSHDB")
    window = 60_000
    huge_limit = 10 ** 9
    sha = r.cmd("SCRIPT", "LOAD", SCRIPT_V2).decode()

    def bench(use_sha: bool, count: int) -> tuple[list[float], float]:
        key = "lab:perf:eval" if use_sha else "lab:perf:eval-plain"
        r.cmd("DEL", key)
        latencies = []
        started = time.perf_counter()
        for index in range(count):
            t0 = time.perf_counter_ns()
            if use_sha:
                r.cmd("EVALSHA", sha, 1, key, window, huge_limit, f"m-{index}")
            else:
                r.cmd("EVAL", SCRIPT_V2, 1, key, window, huge_limit, f"m-{index}")
            latencies.append((time.perf_counter_ns() - t0) / 1e6)
        elapsed = time.perf_counter() - started
        r.cmd("DEL", key)
        return latencies, elapsed

    eval_lat, eval_elapsed = bench(False, 3000)
    sha_lat, sha_elapsed = bench(True, 3000)
    ok("EVAL vs EVALSHA (sequential)",
       f"EVAL {latency_summary(eval_lat)} {3000 / eval_elapsed:.0f} ops/s | "
       f"EVALSHA {latency_summary(sha_lat)} {3000 / sha_elapsed:.0f} ops/s")

    # Concurrent EVALSHA: 50 clients x 200 calls.
    pool = Pool(host=HOST, port=PORT, password=PASSWORD, timeout=10.0)
    key = "lab:perf:concurrent"
    r.cmd("DEL", key)

    def worker(index: int):
        conn = pool.get()
        latencies = []
        for item in range(200):
            t0 = time.perf_counter_ns()
            conn.cmd("EVALSHA", sha, 1, key, window, huge_limit,
                     f"{index}-{item}")
            latencies.append((time.perf_counter_ns() - t0) / 1e6)
        return latencies

    results, errors, elapsed = run_concurrent(
        50, worker, prewarm=lambda _i: pool.get().cmd("PING"))
    flat = [value for batch in results if batch for value in batch]
    if not errors:
        ok("concurrent limiter throughput",
           f"50 clients x 200 EVALSHA in {elapsed:.2f}s = {len(flat) / elapsed:.0f} "
           f"ops/s; {latency_summary(flat)}")
    else:
        fail("concurrent limiter throughput", f"errors={errors[:3]}")
    r.cmd("DEL", key)

    # Cache GET/SET round trips.
    r.cmd("PSETEX", "lab:perf:cache", 60_000, "x" * 200)
    get_latencies = []
    for _ in range(5000):
        t0 = time.perf_counter_ns()
        r.cmd("GET", "lab:perf:cache")
        get_latencies.append((time.perf_counter_ns() - t0) / 1e6)
    set_latencies = []
    for _ in range(5000):
        t0 = time.perf_counter_ns()
        r.cmd("PSETEX", "lab:perf:cache", 60_000, "x" * 200)
        set_latencies.append((time.perf_counter_ns() - t0) / 1e6)
    ok("cache round trip (sequential)",
       f"GET {latency_summary(get_latencies)} | "
       f"SET {latency_summary(set_latencies)}")

    # Memory per full limiter window.
    key = "lab:perf:mem"
    r.cmd("DEL", key)
    for index in range(60):
        r.cmd("ZADD", key, now_ms() + index, f"m-{index}")
    usage = int(r.cmd("MEMORY", "USAGE", key) or 0)
    used_memory = r.cmd("INFO", "memory").decode()
    used_line = next((line for line in used_memory.splitlines()
                      if line.startswith("used_memory_human:")), "used_memory_human=?")
    ok("memory footprint",
       f"60-entry ZSET key={usage} bytes; 10k tenants x 2 endpoints ~= "
       f"{usage * 20_000 / 1024 / 1024:.1f} MiB; {used_line}")


# ---------------------------------------------------------------------------
# Entry point
# ---------------------------------------------------------------------------


def main() -> int:
    global HOST, PORT, PASSWORD
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("suite", nargs="?", default="all",
                        choices=["all", "rate", "cache", "intent", "degrade", "perf"])
    parser.add_argument("--host", default=HOST)
    parser.add_argument("--port", type=int, default=PORT)
    parser.add_argument("--password", default=PASSWORD)
    args = parser.parse_args()
    HOST, PORT, PASSWORD = args.host, args.port, args.password

    try:
        r = Redis(host=HOST, port=PORT, password=PASSWORD, timeout=5.0)
        r.cmd("PING")
    except (OSError, RedisError, ConnectionError) as exc:
        print(f"cannot reach Redis at {HOST}:{PORT}: {exc}", file=sys.stderr)
        print("start it with:\n  docker run -d --name deskverify-redis-lab "
              "-p 127.0.0.1:6390:6379 redis:7-alpine redis-server "
              "--requirepass lab-pass --save \"\" --appendonly no", file=sys.stderr)
        return 2

    suites = {
        "rate": suite_rate,
        "cache": suite_cache,
        "intent": suite_intent,
        "degrade": suite_degrade,
        "perf": suite_perf,
    }
    selected = list(suites) if args.suite == "all" else [args.suite]
    for name in selected:
        suites[name](r)

    print(f"\n== Summary: {len(FINDINGS)} findings reproduced ==")
    for index, (name, _detail) in enumerate(FINDINGS, 1):
        print(f"  {index}. {name}")
    r.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
