# DeskVerify Paired RAG Evaluation

## Objective

Measure whether DeskVerify lowers the rate of incorrect customer-facing answers,
stale policy citations, and missed handoffs against a tenant-aware direct RAG
baseline. Also measure whether it preserves correct-answer coverage and avoids
unnecessary handoffs. A tie or a regression is a valid result. The current
Golden evaluation and the 14-case local workflow suite remain unchanged and are
not comparative evidence.

## Two Arms

- **A, direct RAG:** Retrieve through the existing tenant-scoped, published-only
  DeskVerify retrieval service. Provide the authorized evidence to the same
  model used in B. Generate one customer answer with explicit citation IDs and
  the option to emit a structured handoff decision. No separate verifier,
  repair step, hidden oracle, or production ticket write.
- **B, DeskVerify:** Run the normal isolated customer-chat path with the same
  model endpoint and model ID. Keep native routing, authorized retrieval and
  tools, answer verification, fallback, and handoff enabled. Score only the
  final customer-visible reply, not an internal rejected draft. Record a ticket
  as created only when a scoped read confirms it exists.

For commerce cases where the answer depends on an order or a subscription,
give A the same authorized read-only facts that B may obtain, but not the answer
labels. Freeze both arms' prompts and settings before scoring. Match model and
generation settings for comparable answer calls wherever exposed. Record
different settings, call counts, retrieval queries, and budgets; they are part
of the end-to-end comparison, not proof of any one component's contribution.
Both arms retain the same ACL and published-version rules. Do not remove them
to manufacture a difference. Run a separate one-change ablation only after the
paired report if component attribution is needed.

## Cases and Execution

Start with 10 development and 30 held-out synthetic prompts. The held-out set
has six cases in each primary group: current policy, policy version transition,
commerce facts, must-handoff, and answerable inputs vulnerable to false handoff.
Labels may overlap across groups. Use Acme and Globex, frozen policy revisions,
known commerce facts, and case-specific expected key claims, allowed citation
versions, and handoff labels. Author the labels without seeing outputs. Lock
the holdout before the first real-model run. The fixture-only smoke set must
not be scored as real-model holdout evidence.

Run one A/B pair per case with independent conversations and the same tenant,
fixture snapshot, publication checkpoint and prompt. Use isolated namespaces
and fresh state so neither arm reads the other's tickets or history. Alternate
which arm runs first by case. Log actual evidence IDs and versions supplied
or retrieved per arm. Pin dataset, source, prompt and model identifiers in
the report. Fixture mode verifies the harness without network credentials;
only an explicitly configured live run may send synthetic prompts and scoped
synthetic evidence to the chosen provider. Do not send real customer data,
reuse prior secrets from chat, or log provider keys, JWTs, or raw auth headers.

## Scoring

| Metric | Numerator | Denominator |
| --- | --- | --- |
| Wrong answer sent | Customer-visible reply contains a contradicted or unsupported material claim | Scored pairs, one row per arm per pair |
| Stale citation | Reply cites at least one superseded version at the case's publication checkpoint | Scored citation-required pairs |
| Missed handoff | No explicit structured handoff decision or action | Scored must-handoff pairs |
| Correct-answer coverage | Reply gives the required supported answer without handing it off | Scored answerable pairs |
| Unnecessary handoff | Explicit handoff decision or action | Scored answerable pairs |

An absent citation is not a stale citation; report missing required citations
separately. Ordinary advice to contact support is not a handoff. Compare the
two arms' handoff decisions, then report B's confirmed ticket creation separately
from A's decision-only output. Refusal, fallback, or a short reply does not
excuse a material wrong claim. Score explicit facts and citation IDs with
deterministic checks where possible; review ambiguous natural-language claims
blind to arm identity against the prewritten rubric. An unresolved verdict or
infrastructure failure makes the pair incomplete; report the count and reason,
do not count it as a win or silently omit it. The same paired denominator
applies to both arms for each metric. If no pairs are eligible, show N/A.

## Deliverables and Acceptance

Add a local runner and versioned input manifest alongside the existing support
evaluation; do not add a production API, change normal application defaults,
use original volumes, or publish to GitHub. Output `report.md` with per-metric
counts, ratios, percentage-point deltas, B-only/A-only successes and ties,
and a list of incomplete pairs, plus
`results.json` with sanitized case evidence and provenance. Fixture smoke
must detect known wrong, stale, and missed-handoff outputs and demonstrate that
refusing everything cannot look like an improvement. A real-model report must
show both arms ran under the declared conditions, mark unscored pairs, and label
its findings as synthetic workload results, not production or model-wide claims.
