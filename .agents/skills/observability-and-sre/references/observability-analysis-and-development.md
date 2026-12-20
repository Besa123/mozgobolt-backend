# Observability Analysis & Development — Core Loop, ODD, Agent Context, Ontologies

Imperative discipline for turning collected telemetry into diagnosis and for making observability a continuous development practice. Applies to a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend.

## The core analysis loop (first-principles debugging)

- **Collecting telemetry is only half of observability; the measure is what you can learn from it.** Senior intuition is memorized failure modes ("scar tissue"), not a repeatable method. Runbooks/dashboards are useful at the edges (ownership, on-call contact, escalation, dependency direction, entry-point queries), not as an exhaustive theory of failure.
- **Treat understanding as provisional until evidence confirms it.** Form hypotheses, test against telemetry, iterate until the explanation fits. Keep correlation distinct from causation: a dimension that merely ranks high is a lead, not a verdict.
- **The loop, exact sequence:** (1) Start from the prompting signal (customer report, anomaly, alert) — what happened? (2) Verify a notable change exists in a curve. (3) Inside the changed region, search for dimensions present there but absent from baseline: sample rows for outliers; slice/group across candidate dimensions; filter to expose outliers. (4) If enough, done; else isolate the region and return to step 3.
- **Automate the brute-force comparison, keep humans for interpretation.** Diff every dimension's value distribution inside the anomaly vs baseline and rank by percentage difference; automation removes repetitive comparison, not investigation.
- **A wide structured event is the prerequisite** for both manual and automated analysis — metrics lack the dimensionality.

## Observability-driven development (ODD)

- **TDD verifies behavior against a spec in a controlled environment; ODD verifies behavior against reality.** TDD resets data, mocks dependencies, removes production variability. Passing tests do not prove good production performance, easy error localization, or absence of regressions. Pair them; never let tests replace production validation.
- **Ship instrumentation with the feature while the author's intent is fresh.** Debugging is cheapest immediately after release; delayed detection loses intent and inflates investigation by orders of magnitude.
- **Run continuous runtime fitness functions and dynamic call-graph reconstruction.** Monitor DB connection wait states and dynamic service-to-service coupling continuously, and enforce consistent structured logs across services so actual runtime call graphs can be reconstructed rather than trusting stale static diagrams.
- **Observability is the telescope that aims the microscope.** It localizes the component/dependency/user segment/build/infrastructure slice/request path; a debugger/profiler or local reproduction with copied context investigates code logic. Line-level production logging would swamp storage and still not tell you where to look.
- **Every pull request answers: "How will I know if this change is working as intended?"** A new cache should emit `cache.put`/`cache.get`/`cache.key`/`cache.hit`; instrumentation is part of the change, not an afterthought.
- **Close the loop with real ownership.** Route pages to the merging engineer for a short window (e.g. 30–60 min); after deploy every engineer answers four questions: is the code doing what I expected, how does it compare to the previous version, are users using it, are abnormal conditions emerging?
- **Reduce batching; invest in the deployment pipeline.** Ship one coherent change per merge more frequently; lead time to production is the North Star.

## Observability AI agents (context is the product)

- **An observability agent is an LLM + tools** (query DBs, call APIs, write/execute code) pursuing a goal over multiple steps. The valuable capability is multistep cross-system investigation (trends → traces → logs → code → root cause), not a single query.
- **Agents need six maintained context layers:** (1) service topology (what calls what, critical paths); (2) naming conventions/canonical aliases and owners; (3) deployment context and elevated-risk changes; (4) known issues (long-running bugs, degraded dependencies, degraded modes); (5) recent incidents (last 30 days); (6) business context (what error/latency means, revenue-critical endpoints, acceptable impact).
- **Context must be explicit, current, and supplied at need.** A cold agent finds whatever the query returns (accurate but beside the point); naming chaos (`user-service`/`users-svc`/`svc-user`/`legacy-user-api`) makes it misattribute; an enormous data surface produces spurious correlations; correlation ≠ causation without an explicit topology model.
- **Human accountability is non-negotiable.** Match oversight and tool permissions to persona risk (copilot < commander < caretaker); guardrails/checks against destructive actions; the human owns goals and outcomes. A field that restates a symptom (`slow_request`, `is_slow`) must never be treated as a cause — document field semantics.
- **Use agents for the toil, not the judgment:** first-15-minutes incident groundwork, plain-language explanation of traces/stacks, instrumentation-quality improvement, alert/SLO audit. Structure triage views around explicit diagnostic context axes (deployment/config change, correlated dimension, historical baseline, and user/business impact) with human-in-the-loop review rather than automating incident resolution end-to-end from uncalibrated anomaly scores.

## Ontologies and semantic contracts (deterministic engine around nondeterministic AI)

- **Infrastructure health can be green while semantics are broken.** Uptime/latency/HTTP 200 do not prove a bill or recommendation is true. Codify the domain's entities, relationships, and rules as executable semantic conventions, not prose.
- **Minimal domain contract = nouns + invariants + an untrusted AI proposal.** E.g. `IntervalSeries` (input) → `Tariff` (deterministic rules) → `BillSet` (calculated result), while `ActionPlan` (parsed AI intent) is outside the deterministic flow and may only propose, never mutate.
- **Enforce exact invariants:** coverage is an exact partition (every timestamp maps to exactly one window, no gaps/overlaps); arithmetic integrity is a conservation law within ±$0.01; determinism is reproducible lineage (same input → same `determinism_hash`); provenance/version metadata (input id, applied rule id, ruleset version, engine version) is part of the data contract.
- **Constrain nondeterministic output rather than enumerating the input.** There is no finite unit-test suite for every hallucination; assert invariants at runtime and reject any proposal that breaks one before execution.
- **Three CI gates:** deterministic layer (hash/arithmetic/coverage, binary fail); simulation layer (run the proposal through the deterministic engine, compare claimed vs calculated delta within tolerance); semantic layer (golden-dialog scoring + confidence floor). CI and production must have signal parity — the assertion that blocks a PR is the same query that fires the alert.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Grep/dashboards until a known shape appears. | Only conditions already known how to ask about; novel/multicausal incidents invisible; newcomer success depends on scar tissue. | First-principles loop: verify the anomaly, diff anomaly-vs-baseline dimensions, iterate. |
| Rank correlation = cause. | `us-east-1a` in 98% of anomalies vs 17% baseline still wasn't the mechanism. | Verify the mechanism; corroborate; keep slicing. |
| Treat "all tests pass" as production assurance. | TDD removed production variability; real users still hit regressions. | Pair TDD with ODD; instrument and validate in production. |
| Prompt an agent "add observability" and accept compiling output. | Invented attributes, duplicated signals, overly detailed traces. | Explicit outcome guidance in one config section; schema validation in CI. |
| Cold agent + natural-language query + self-explanatory naming. | Misattribution across aliases; shallow conclusions. | Six context layers, current and explicit; agent states uncertainty. |
| Let an agent resolve the P1 end-to-end. | Prototype reliability ≠ production safety; removes human judgment. | Augment on-call; human interprets and decides. |
| Trust the LLM to "fix the bill" directly. | Hallucinated tariff/window corrupts financial truth. | ActionPlan as untrusted intent; deterministic simulation; reject on invariant mismatch. |
| Unit tests for a handful of expected AI inputs. | Infinite nondeterministic space; unpredicted hallucinations reach prod. | Runtime invariant assertions + simulation firewall. |
| Separate CI assertions from production queries. | Build passes while production fires; semantic drift reappears. | Same structured payload + predicate in CI and production. |

## Exact formulas and anchors

- **Agent personas:** copilot (steering human), commander (fuzzier goals, less oversight), caretaker (unsupervised, fixed goals, needs the most transferred knowledge). Autonomy amplifies and compounds errors.
- **Four post-deploy questions:** expected behavior? vs previous version? users using it? abnormal conditions?
- **Six agent context layers:** topology, naming/owners, deployment risk, known issues, recent incidents (≤30 days), business context.
- **Ontology invariants:** coverage = 100% exact partition; `total_cost = Σ components` within ±$0.01; same `series_id`+`tariff_id` → identical `determinism_hash`; `ActionPlan.status = PROPOSED` with `predicted.bill_delta_usd`, `actions`, `lineage`.
- **Three CI gates:** deterministic (hash/arithmetic/coverage) → simulation (tolerance-matched delta) → semantic (golden-dialog + confidence floor; example 0.6, calibrate).
