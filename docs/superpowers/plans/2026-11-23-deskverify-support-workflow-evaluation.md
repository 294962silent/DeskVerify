# DeskVerify Support Workflow Evaluation Implementation Plan

> **For agentic workers:** Use superpowers:executing-plans or superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. Follow the user's fixed DS Max delegation rule; do not spawn additional agents without approval.

**Goal:** Build a repeatable local Windows evaluation for the complete synthetic DeskVerify customer support workflow.

**Architecture:** A PowerShell coordinator owns an isolated Docker Compose stack, fixture lifecycle, faults, verdicts, and reports. Ego Lite drives the browser, existing APIs and traces supply attribution, and bounded MySQL reads count durable side effects. The existing Golden evaluation is run separately and its report is attached without modification.

**Tech Stack:** PowerShell 7, Docker Compose, Ego Lite Node.js, Spring Boot, MySQL 8.4, Redis, BGE ONNX.

## Global Constraints

- Approved design: `docs/superpowers/specs/2026-11-23-deskverify-support-workflow-evaluation-design.md`; suite ID `deskverify-support-workflow-v1`; eight groups and fourteen scored rows.
- Windowed QA only: bind application ports to loopback, mint only local synthetic identities, no external model key by default, no GitHub, no changes to the user's `.env`, existing containers, volumes, or unrelated working-tree edits.
- No new production API, database migration, evaluation service, dependency, or CI workflow. Existing Golden dataset and thresholds are immutable. Match the test source and actual built image to a recorded source fingerprint; reuse image IDs across phases.
- Preserve phase measurements, clean up in `finally`, and stop only verified run-owned services. Keep run volumes for diagnosis. Evidence is sanitized and artifact paths are relative to its run directory.
- Target interface: `pwsh -NoProfile -File .\scripts\eval-support-workflow.ps1`. Default outputs: `.deskverify/support-eval/<run-id>/report.md`, `results.json`, `golden.md`, and `evidence/`.
- Only stage the files listed in each task. Inspect the index before local commits. Keep product changes outside this evaluation plan; record product failures as such.

## File Ownership and Contracts

| File | Responsibility |
| --- | --- |
| `scripts/eval-support-workflow.ps1` | CLI, phase order, final verdict and exit |
| `scripts/support-eval/runtime.psm1` | Source snapshot, owned Docker resources, phase switching, loopback checks, cleanup |
| `scripts/support-eval/fixtures.json` | Fixed multilingual prompts, fixture values, case definitions and expected data |
| `scripts/support-eval/fixtures.psm1` | Provisioning, digest, independently verified fixture identity |
| `scripts/support-eval/evidence.psm1` | Case verdicts, evidence allowlist, report serialization |
| `scripts/support-eval/browser.mjs` | Ego Lite task space, UI actions and scoped API/trace observations |
| `scripts/support-eval/assertions.mjs` | Deterministic policy, commerce and negative assertions |
| `scripts/support-eval/faults.psm1` | Local verifier fixture, model path override, worker claim and receipt probes |
| `scripts/support-eval/model-fixture.mjs` | Isolated local model stub, fixed payloads and call count |
| `scripts/support-eval/README.md` | Local run guide, artifacts, interpretation and recovery |
| `scripts/test-support-workflow-eval.ps1`, `scripts/support-eval/assertions.test.mjs` | Offline runner and assertion contract tests |

Coordinator module contracts: `New-EvalRun` returns `{ runId, project, rootPath, artifactPath, origins, imageIds }`; `Set-EvalPhase -Run $run -Name <healthy|verifier|vector-fault|worker-fault>` returns measured readiness; `Stop-EvalRun -Run $run` returns `{ verified, retainedVolumes }`; `Initialize-EvalFixtures -Run $run` returns manifest and private credential-file references. Browser imports `runPhase({ phase, manifestPath, observationPath })`; the PowerShell process passes a manifest path, not secrets on the command line. An observation is `{ caseId, source, assertion, expected, observed, matches, evidencePath }`. Per-case evidence can include a reason for unavailable prerequisites. Every case in `fixtures.json` is represented, even when blocked. `Write-EvalReport -Run $run -Cases $cases -Golden $golden -Cleanup $cleanup` returns `{ status, exitCode, path }`.

## Task 1: Isolated Runner and Verdict Contract

**Files:** `scripts/eval-support-workflow.ps1`, `scripts/support-eval/runtime.psm1`, `scripts/support-eval/evidence.psm1`, `scripts/test-support-workflow-eval.ps1`.

- [ ] Add offline PowerShell contract assertions first: loopback origins accepted; LAN URLs, a reused project/volume and a user checkout env file rejected before mutations; expected result mapping driven by fresh synthetic objects:

  ```powershell
  Assert-Equal 'PASS'       (Get-EvalVerdict -Cases $allPass -Golden 'PASS' -CleanupVerified $true).status
  Assert-Equal 'FAIL'       (Get-EvalVerdict -Cases $oneFail -Golden 'PASS' -CleanupVerified $true).status
  Assert-Equal 'INCOMPLETE' (Get-EvalVerdict -Cases $oneNotRun -Golden 'PASS' -CleanupVerified $true).status
  Assert-Equal 1            (Get-EvalVerdict -Cases $allPass -Golden 'FAIL' -CleanupVerified $false).exitCode
  Assert-Equal 2            (Get-EvalVerdict -Cases $allPass -Golden 'MISSING' -CleanupVerified $true).exitCode
  Assert-Equal 2            (Get-EvalVerdict -Cases $allPass -Golden 'PASS' -CleanupVerified $false).exitCode
  ```

- [ ] Run `pwsh -NoProfile -File .\scripts\test-support-workflow-eval.ps1`; verify RED on the missing contract, not on Docker availability.
- [ ] Implement the coordinator and ownership helpers. Snapshot only approved build inputs into a run-owned directory with no inherited `.env` or `.deskverify`; build there and hash the actual included inputs, including intentional dirty content. Reuse the established Compose override patterns to clear fixed container names, preserve the backend proxy alias, choose run-scoped image tags and pin the resolved IDs. Before starting, check rendered container names, mounts, network names, env-file paths and loopback bindings without printing resolved environment values. Reject a collision rather than adopting existing resources.
- [ ] Implement the result mapping, partial-report writing, and evidence allowlist in `evidence.psm1`; do not serialize arbitrary API objects. Assert private strings are rejected/redacted in tests. Verify only verified project resources can be stopped; do not default to volume deletion.
- [ ] Rerun the offline test command. Expected: exit 0 with no Docker resources touched. Commit only Task 1 files as `test: scaffold isolated support workflow evaluator`.

## Task 2: Versioned Fixture and Identity Probes

**Files:** `scripts/support-eval/fixtures.json`, `scripts/support-eval/fixtures.psm1`, `scripts/test-support-workflow-eval.ps1`.

- [ ] Add offline fixture tests: fourteen unique case IDs; expected policy values 19 and 53; duplicate ID and digest mismatch rejected; requirements for Acme customer/support/admin, Globex customer/admin, and exact non-empty commerce fixture fields. Pin both original technical prompts from `ego-v015-rag-relevance.mjs`. Preserve UTF-8 Chinese using JSON escapes if needed.
- [ ] Run the PowerShell test command; expect failure until the fixture loader exists.
- [ ] Add `Initialize-EvalFixtures` with fixture ID, expected document IDs returned by creation, customer and role checks, golden dataset version, digest and a dedicated private per-run credential directory. Use existing `scripts/env-utils.ps1`, `scripts/generate-demo-jwt.ps1` and existing QA provisioning logic as references. Never consume admin credentials from another installation; smoke-check own-resource reads with both tenants before using any isolation negatives. Record only selected contract fields.
- [ ] Rerun the offline test command; then run an ownership-scoped fixture preflight against a fresh stack. Expected: all roles and expected Acme/Globex fixture values observed independently and no non-loopback destination. Commit only Task 2 files as `test: add versioned synthetic support fixtures`.

## Task 3: Healthy Browser Workflow and Golden Export

**Files:** `scripts/support-eval/browser.mjs`, `scripts/support-eval/assertions.mjs`, `scripts/support-eval/assertions.test.mjs`, `scripts/eval-support-workflow.ps1`.

- [ ] Write Node tests before the assertions. Cover expected v2 ID vs. a same-topic distractor, 53 vs. stale 19, missing vector proof, factual order/subscription mismatch and unsupported claims of activation. Verify the no-citation rule rejects an irrelevant citation even with a technically correct answer. `node --test .\scripts\support-eval\assertions.test.mjs` must fail until the assertions exist.
- [ ] Implement `scorePolicy({ reply, citations, vectorHits, degraded }, expected)`, `scoreCommerce({ reply, tools }, expected)` and `scoreTechnical({ reply, citations, agent }, expected)` returning lists of `{ assertion, expected, observed, matches }`. Keep factual rules scoped to fixture values; do not compare the full model answer verbatim. Implement `runPhase` against the existing UI, attaching the trace to the request actually observed by the browser. Use `ego-v015-publish.mjs`, `ego-v015-rag-relevance.mjs` and `ego-v015-local-admin.mjs` from the previous local QA directory as references, not runtime imports.
- [ ] Wire `DV-01a/b/c`, `DV-02`, `DV-03a/b`, and `DV-04`. Preserve `DV-01c` session for `DV-02` and `DV-04`; restore it after independent chats without changing the customer's identity. Assert queued ticket on screen; use existing claim, resolve and close contracts with current optimistic-lock version; assert the same customer sees the resulting state on screen. Capture document, version, chat and ticket IDs.
- [ ] Run the existing Golden action as Acme admin while healthy, poll the actual job to terminal state, fetch `/eval/jobs/{jobId}/report.md`, and report its gate separately. Start budgets: service 120 s, index 60 s, chat 90 s and Golden 180 s.
- [ ] Rerun Node and PowerShell contracts and perform fresh isolated browser QA. Expected: seven healthy case verdicts and an exported Golden report; an undeliverable UI action is not an API success. Commit only Task 3 files as `test: score healthy browser support workflow`.

## Task 4: Idempotency and Tenant Read Boundaries

**Files:** `scripts/support-eval/browser.mjs`, `scripts/support-eval/assertions.mjs`, `scripts/support-eval/assertions.test.mjs`, `scripts/eval-support-workflow.ps1`.

- [ ] Add Node contract tests: different ID from identical replay fails; missing `409` on changed replay fails; two event rows fail; own-control denial is unscorable; foreign content fails even when the response has a denial status. Run Node tests and observe RED.
- [ ] Add `DV-06`: send three ticket-create attempts with the two body variants, read persisted ticket/event counts scoped to the run's tenant and ticket. Add `DV-07a/b/c`: ticket, commerce and knowledge negatives with own-tenant positive controls, using the actual `DV-04` ticket and `DV-01c` policy. Attach both the controls and negative observations. Use the checked-in ticket tests and previous isolation QA as contract references.
- [ ] Rerun Node and PowerShell tests and the fresh healthy browser phase. Expected: the four new case rows are distinguishable and a deliberate mismatched observation fails instead of being filtered as missing. Commit only Task 4 files as `test: score workflow idempotency and tenant boundaries`.

## Task 5: Verifier and Two Recovery Phases

**Files:** `scripts/support-eval/faults.psm1`, `scripts/support-eval/model-fixture.mjs`, `scripts/support-eval/runtime.psm1`, `scripts/support-eval/browser.mjs`, `scripts/eval-support-workflow.ps1`, `scripts/test-support-workflow-eval.ps1`.

- [ ] Add PowerShell contract tests for provider override restoration on throw, skipped/missing fault evidence producing `INCOMPLETE`, worker restart-before-expiry evidence failing, and two receipts failing. Run offline tests and observe RED.
- [ ] Implement `Invoke-EvalVerifierCase`, `Invoke-EvalVectorFault`, and `Invoke-EvalWorkerFault`, each consuming the run object and returning case observations. Adapt the previous loopback-only QA fixture pattern: local provider on the run-owned network, external model credential absent, a marker proving the actual verifier was exercised. In `DV-05`, prove rejected marker absence from the rendered answer, structured response, customer trace and follow-up; count the specific ticket and creation event.
- [ ] In `DV-08a`, `Set-EvalPhase` overrides only the run-owned backend model path, refreshes its proxy, and reuses pinned images. Assert both degradation codes and visible warning, same v2/53-minute evidence, and zero vector hits; restore in `finally` and prove BGE loaded and healthy retrieval returned to non-zero hits. Record fault and recovery separately within one case.
- [ ] In `DV-08b`, hold only the test-owned receipt gate after the new ticket is created and before the worker writes a receipt. Use the previous `test-v014-worker.ps1` deterministic claim window: observe a committed claim and zero receipts, stop only the identified old worker, release only the test-owned gate, and check recovery using DB time. Require distinct replacement worker, original termination evidence, one additional claim, one persistent receipt and unchanged healthy backend. Target 90 seconds for replacement recovery. Confirm the gate is released in all exits.
- [ ] Rerun offline tests and run all three fault phases serially with real services. Expected: three rows with positive preconditions and distinct restoration evidence; no leaked override or lock. Commit only Task 5 files as `test: score verifier and recovery fault phases`.

## Task 6: Full Local Acceptance and Runbook

**Files:** `scripts/support-eval/README.md`, `scripts/eval-support-workflow.ps1`, `scripts/support-eval/evidence.psm1`, `scripts/test-support-workflow-eval.ps1`.

- [ ] Add an offline final-report test with linked synthetic IDs and missing-artifact samples. Require one case row per fixture ID, physical Golden artifact when passed, relative evidence paths, exit/status agreement, and explicit cleanup/retained volume evidence. Run PowerShell test and observe RED until the end-to-end report is wired.
- [ ] Finish the public CLI and runbook. Support selecting a local immutable candidate and a restricted citation-only negative control in fresh resource sets; the control is not a Full score. Document expected outputs, effective timeouts, loopback/credential guards, evidence locations and how to distinguish setup blockage from product failure.
- [ ] Run `pwsh -NoProfile -File .\scripts\test-support-workflow-eval.ps1` and `node --test .\scripts\support-eval\assertions.test.mjs`; expect exit 0. Run the old citation build against identical fixture inputs; expect the affected case(s) to fail on policy citations, not to fail at setup. If the old build cannot be reproduced, label the control `NOT RUN` and do not substitute old evidence as a fresh verdict.
- [ ] Execute `pwsh -NoProfile -File .\scripts\eval-support-workflow.ps1` twice in fresh projects. Compare normalized assertions and verdicts excluding generated IDs, runtime and timings. Explicitly verify fourteen case results, Golden gate, actual UI chain, worker claim-to-receipt chain, and unchanged original deployment. Keep both reports even if they fail. Do not claim evaluator acceptance without the negative control and two successful full runs.
- [ ] Run `git diff --check` and inspect the exact staged paths. Commit only Task 6 files as `test: document and validate local support workflow evaluation`. Do not push.
