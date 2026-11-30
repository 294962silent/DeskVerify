# DeskVerify Local Support Workflow Evaluation

Run this suite from the Windows DeskVerify checkout that you want to evaluate.
It uses synthetic Acme and Globex data, Docker Desktop's Linux engine, the
locally installed BGE ONNX assets, and Ego Lite. Keep the original installation
and its `.env` separate: the evaluator does not need those credentials.

## Preflight

Have the `mysql:8.4`, `redis:7-alpine` and `node:22-alpine` images on the
local Docker engine. The Node image is only used for the local verifier fixture.
The evaluation runtime uses the explicit Docker Desktop Linux named pipe,
with fresh loopback bindings for frontend and backend. MySQL, Redis and the
worker are not published to the host. The default profile uses no external
model key. Run the separate Java test suite with JDK 21, even if the default
Windows `java` command points to an older JDK.

From PowerShell 7 in the repository root:

```powershell
pwsh -NoProfile -File .\scripts\test-support-workflow-eval.ps1
node --test .\scripts\support-eval\assertions.test.mjs
pwsh -NoProfile -File .\scripts\eval-support-workflow.ps1 -RenderOnly
```

`-RenderOnly` checks the inputs and rendered Compose configuration without
starting containers. Its expected verdict is `INCOMPLETE` (exit 2): it does not
exercise the app. The `Setup` line in `report.md` distinguishes a successful
render-only preflight from a blocked setup.

## Full Run

```powershell
pwsh -NoProfile -File .\scripts\eval-support-workflow.ps1
```

Do not use the same Ego Lite task space for another workflow during a run.
The healthy phase uses the customer and admin pages and downloads the existing
Golden report. Then the runner switches the test-owned backend to a local
verifier fixture, forces vector retrieval to fail and restores it, and
interrupts only the test-owned worker while its Inbox receipt is blocked.
The recovery check uses MySQL time for the original lease and final publish
timestamps. The local verifier fixture is not a live model provider.

Allow several minutes for image builds and serial browser checks. The Golden
job gets 180 seconds and worker recovery gets 90 seconds after replacement.
The overall runtime includes container readiness and evidence cleanup, which
are separate from those deadlines.

To reuse a local backend image, add `-BackendImageId 'sha256:<64 hex digits>'`.
The evaluator requires a previous snapshot-build report for the same image
and source inputs before using it as a candidate.

## Focused Runs

```powershell
pwsh -NoProfile -File .\scripts\eval-support-workflow.ps1 -HealthyOnly
pwsh -NoProfile -File .\scripts\eval-support-workflow.ps1 `
    -CitationControl -BackendImageId 'sha256:<exact-64-digit-local-image-id>'
```

`-HealthyOnly` exercises the healthy browser and Golden paths and leaves the
three fault cases unscored. `-CitationControl` runs only the two technical
questions against the given local image, using the same fixture and a separate
project. A useful control fails for actual irrelevant policy citations. A
missing response, failed setup, or non-citation assertion failure is not a
useful control. Neither mode constitutes a passing full suite.

## Read A Report

Each invocation uses a fresh project named `deskverify-eval-<run-id>` and
writes under `.deskverify/support-eval/<run-id>/`:

| Path | Contents |
| --- | --- |
| `report.md` | Case verdicts, separate Golden gate and cleanup result |
| `results.json` | Source and fixture identities, pinned image IDs and per-case observations |
| `golden.md` | Unmodified browser export, when the Golden job completes and is downloaded |
| `evidence/` | Selected browser, API, database or runtime observations |

`private/` contains short-lived local test credentials and is not evidence.
Do not share the whole run directory. Share only reviewed reports and selected
evidence files. A health check, model file, or successful build alone does not
demonstrate a workflow outcome.

| Verdict | Exit | Meaning for the full suite |
| --- | ---: | --- |
| `PASS` | 0 | All 14 cases passed, Golden passed, and cleanup was verified |
| `FAIL` | 1 | A scored case or the Golden blocking gate failed |
| `INCOMPLETE` | 2 | A prerequisite, case, Golden export, or verified cleanup was missing |

The existing Golden suite is not part of the 14-case score. A complete local
acceptance also needs a separate broken-citation control and two independent
full runs with matching normalized results:

```powershell
pwsh -NoProfile -File .\scripts\support-eval\compare-results.ps1 `
    '.\.deskverify\support-eval\<first-run-id>\results.json' `
    '.\.deskverify\support-eval\<second-run-id>\results.json'
```

The comparison requires independent runs and Golden jobs, the same source
and fixture, and matching passing assertion inventories. MySQL and Redis
image IDs must match exactly. Rebuilt application images may differ only in
the run-specific Compose project label; keep them available locally so the
comparison can check their file layers and configuration. Generated IDs and
case timings may differ. These synthetic observations do not measure
production quality or live-model reliability.

Routine cleanup stops only containers whose ownership and configuration match
the current evaluation run. It intentionally retains the run's named volumes
for inspection. Never use broad Docker cleanup to remove an evaluation.
