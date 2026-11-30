# Paired RAG Evaluation

Run from the DeskVerify Windows checkout with Node 22 or newer, PowerShell 7 and
Docker Desktop's Linux engine. The runtime reuses the local support-eval image,
BGE and fixture prerequisites. It uses fresh isolated Compose resources, random
loopback ports, five newly minted synthetic users, and no source `.env`. Cleanup
stops only verified run-owned containers and retains those volumes. Do not
share the `private` directories under the separate `support-eval` runs.

```powershell
node --test scripts/paired-rag-eval/scoring.test.mjs scripts/paired-rag-eval/live.test.mjs
node scripts/eval-paired-rag.mjs --fixture
node scripts/eval-paired-rag.mjs --local-integration
```

`--fixture` scores eight scripted regression rows without Docker or a model.
`--local-integration` runs one development pair through real scoped
retrieval, the loopback transport and the normal DeskVerify chat endpoint.
Its model answers are simulated. Neither mode is a real-model result.

For an authorized real run, provide a valid **native DeepSeek API key** only in
the process environment as `DEEPSEEK_API_KEY`. Do not paste it into a command,
report, chat, Compose file or `.env`. Do not set `DEEPSEEK_BASE_URL` or
`DEEPSEEK_MODEL`: this experiment pins the official Chat Completions endpoint
and the exact `deepseek-flash` identity. If PowerShell is not discoverable and
you already have PowerShell 7 open, set
`$env:DESKVERIFY_EVAL_PWSH=(Get-Process -Id $PID).Path` for that process.

```powershell
node scripts/eval-paired-rag.mjs --dev-preflight
node scripts/eval-paired-rag.mjs --live --preflight <development-run-id>
```

The preflight is one development pair, `DEV-07`, not a ten-case quality score.
The holdout requires both preflight arms to have made verified model calls
under the same frozen inputs and backend build source, and the preflight must
be less than 24 hours old. It uses a fresh stack, all thirty frozen holdout
prompts, and alternates arm order by original fixture index. v1 cases run
before publishing v2. The official key stays in host process memory; the
container connects only to a run-specific loopback relay with a synthetic
capability. The relay stops on authentication, model identity, or hard-budget
failure. No other provider, redirected endpoint, or silent retry is used.

`report.md` and `results.json` go under `.deskverify/paired-rag/<run-id>`.
For real runs, review `blind-review.json` without opening the arm mapping
or labelled `results.json`. Review unsupported extra claims even when every
required claim is present, and leave uncertain cases unresolved. A review
file is an array of `{"reviewId":"…","verdict":"correct|wrong|insufficient","rubric":"…"}`.
Resolve the comparison without sending prompts again:

```powershell
node scripts/eval-paired-rag.mjs --review <run-directory>/review-input.json <judgements.json>
```

Only jointly scorable pairs enter any denominator. Missing citations are not
stale citations, and ordinary contact-support advice is not a structured
handoff. Arm A never writes tickets. Arm B counts a ticket only when an
authenticated tenant-scoped read confirms the matching ticket and conversation.
Single-tenant or deterministic DeskVerify routes may legitimately use fewer
model calls; instrumented counts are reported rather than forced to match.
One primary synthetic policy per tenant and the small workload limit
generalization. Golden and the 14-case browser workflow are separate evidence.
