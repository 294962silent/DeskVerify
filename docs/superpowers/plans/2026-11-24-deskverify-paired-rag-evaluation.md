# DeskVerify Paired RAG Evaluation Implementation Plan

> **For agentic workers:** Use subagent-driven-development with the existing DS Max implementer; the main agent reviews and verifies. Steps use checkbox syntax.

**Goal:** Produce an honest local paired comparison and independently verify it.

**Architecture:** Keep the scoring engine independent of transport. Reuse isolated
DeskVerify fixtures and scoped retrieval. Give both arms the same configured
model, preserve the normal DeskVerify chat path for B, and distinguish transport
failures from application outcomes.

**Tech Stack:** PowerShell 7, Node standard library, existing Java/MySQL and Docker Desktop.

## Global Constraints

Local only; no production endpoint, default changes, original volumes, GitHub,
secret logging, or editing the existing Golden suite. Only synthetic data leaves
the test environment, and only with explicitly configured live provider settings.
Follow the approved design at commit `7113538`.

## Task 1: Offline Smoke and Metrics

**Files:** New `scripts/paired-rag-eval/scoring.mjs`, `scoring.test.mjs`,
`smoke.json`, `cases.json`, and `scripts/eval-paired-rag.mjs`.

**Interface:** The runner receives arm observations with `status`, `reply`,
`citations`, `handoff`, and optionally a verified ticket ID. The scorer returns
paired verdicts and counts, separately tracking incomplete pairs.

- [x] Pin development and holdout labels and input digests before model runs.
- [x] Add red tests for wrong material claims, stale vs absent citations,
  missed and unnecessary handoff, refusing all, missing arms, and zero denominators.
  Run `node --test scripts/paired-rag-eval/scoring.test.mjs` and observe red.
- [x] Implement the scorer and smoke runner. Run the tests and
  `node scripts/eval-paired-rag.mjs --fixture`. Verify side-by-side counts
  and label the artifacts fixture-only.

## Task 2: Real Paired Run

**Files:** New `scripts/paired-rag-eval/live.mjs` and any new narrowly scoped
local orchestration helpers in that directory; update `scripts/eval-paired-rag.mjs`.

- [x] Implement the A adapter and run the normal authenticated chat route for B.
  Share only authorized evidence; use separate conversation/state per arm.
  Add tests proving shared provider identity, alternating order, and fail-closed
  behavior on missing credentials, model mismatch, or unknown scoring.
- [ ] Use synthetic development cases for preflight and freeze any changes before
  holdout. Use an explicitly configured, authorized model for both arms.
- [ ] Run the 30 frozen holdout pairs. Save sanitized `report.md` and
  `results.json` locally. Inspect all unknowns, independently reproduce aggregate
  counts from case rows, and verify the original Docker projects are untouched.
  If a live prerequisite is not available, report the exact blocker and do not
  present fixture scores or incomplete holdout as live results.

**Local checkpoint (2026-11-24):** 13 unit tests passed. Runtime fixture
`9288f09a97bac48a` scored one development pair with mock model responses,
zero external model calls, and no verified persisted ticket. The original
Docker inventory was unchanged; evaluator containers stopped and evaluator
volumes were retained. The separate official DeepSeek credential check returned
HTTP 401. No holdout prompts were sent. Resume after a successful
`--dev-preflight` with `--live --preflight <run-id>`.
