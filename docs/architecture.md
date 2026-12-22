# Architecture

The project is an "agentic SDLC" demo for a URL shortener. A policy file sets
guardrails. An orchestrator runs a fixed stage graph with parallel branches,
barriers, re-plans and human approval gates. Every decision is written to an
append-only audit log. A React console shows the runs, approvals and metrics.

## Components

```mermaid
flowchart LR
  UI["operator-ui<br/>React + Vite + TypeScript"] -->|"/api/* via proxy"| API
  UI -->|"/smoke/* via proxy"| SVC

  subgraph ORCH["orchestrator-core (Spring Boot, Java 21)"]
    API["RunController<br/>REST: runs, audit, approve, reject"]
    CLI["OrchestratorCli<br/>approve / reject / status"]
    SR["ScenarioRunner<br/>executes scenarios/*.json"]
    GE["GraphEngine<br/>state machine, fork/join, re-plan"]
    GE --> RS["RunStore<br/>runs/&lt;id&gt;/state.json"]
    GE --> DL["DecisionLog<br/>runs/&lt;id&gt;/audit.jsonl"]
    GE --> SM["SnapshotManager<br/>runs/&lt;id&gt;/snapshots/"]
    GE --> AS["ApprovalStore<br/>runs/&lt;id&gt;/approvals/"]
    GE --> GR["GuardrailEvaluator + StageContracts<br/>schema checks, policy checks, gates"]
    API --> GE
    CLI --> GE
    SR --> GE
  end

  POLICY["policy-pack/guardrails.yaml"] --> GR
  GR --> GE
  GE -->|"StageRunner (replay or AI)"| RUN["ReplayStageRunner<br/>scenarios/&lt;id&gt;/fixtures/"]
  GE -->|"optional"| AI["AiCliOrApiRunner<br/>CLI or OpenAI-compatible API"]
  GE -->|"snapshot, patch, rollback"| SVC["services/url-shortener<br/>Spring Boot, JPA, Redis, Resilience4j"]
  SVC --> PG[("PostgreSQL 16")]
  SVC --> RD[("Redis 7")]
  SVC --> ACT["GET /api/links, /{code}, /api/links/{code}/stats"]
```

| Part | Role |
| --- | --- |
| `orchestrator-core` | Owns run state, the stage graph, gate evaluation, audit lineage, snapshots and HITL actions. |
| `policy-pack/guardrails.yaml` | Machine-checked rules: SSRF and secret blocks, write-endpoint requirements, HITL triggers, retry cap, snapshot precondition. |
| `services/url-shortener` | The generated service: idempotent create, cache-aside 302 redirect, stats, SSRF URL validation, retry and circuit breakers. |
| `operator-ui` | One-page demo console: pick a scenario, run it, watch the pipeline, approve or reject at a gate, read the decision trail, and shorten a URL. |
| `scenarios/` | Scenario files and recorded stage fixtures used by `ReplayStageRunner`. |
| `runs/` | Raw run output: `state.json`, `audit.jsonl`, `artifacts/`, `snapshots/`, `approvals/`, `scenario-run.json`. |

Runtime layout of the generated service depends on the profile. Production
uses PostgreSQL and Redis (`shortener.cache=redis`, cache-aside). Tests use H2
in memory and an in-memory cache. Circuit breakers and retries wrap storage and
cache calls. The Testcontainers test `PostgresRedisIT` is a separate `*IT` class;
the default `mvn test` run does not execute it. Run it explicitly where Docker
exists.

The redirect path has extra controls:
- URL validation caps targets at 2048 chars, blocks non-http(s) schemes, user
  info, local names, private/loopback/link-local ranges (including IPv4-mapped
  IPv6, decimal and hex forms), with optional DNS resolution at create time.
  Redirect-time DNS can change (DNS rebinding), so production should also
  restrict egress and re-check where policy demands it.
- Cache misses for the same code use single-flight locks; unknown codes get a
  short negative-cache entry (default 5 s) so a viral bad code does not hit
  PostgreSQL on every request. Redis failures fall back to storage via the
  `cache` circuit breaker.
- Click recording goes through `AnalyticsRecorder`: a bounded queue plus one
  worker keeps DB writes off the 302 response. Bot user agents and duplicate
  `X-Event-Id` values are dropped; a full queue drops new events (backpressure).
- `GET /api/links?limit=&cursor=` lists links newest-first with keyset paging on
  `(createdAt, id)`, so inserts or deletes between pages do not skip or repeat
  rows. Short codes are case-sensitive Base62; reserved aliases (`api`,
  `actuator`, `health`, ...) are rejected regardless of case.

## Stage graph, parallel branches and barriers

The 14 stages are fixed in `model.Stage`. `GraphEngine.drive` maps each stage to
its next step.

```mermaid
flowchart TD
  INTAKE["INTAKE_NORMALIZE"] --> DECOMPOSE["DECOMPOSE"]
  DECOMPOSE --> CB["CODEBASE_REASON"]
  DECOMPOSE --> PP["POLICY_PREFLIGHT"]
  CB --> SYNC["SYNC_BARRIER"]
  PP --> SYNC
  SYNC --> ARCH["ARCHITECT"]
  ARCH --> API["IMPL_API"]
  ARCH --> STO["IMPL_STORAGE"]
  ARCH --> ANA["IMPL_ANALYTICS"]
  API --> IB["IMPL_BARRIER"]
  STO --> IB
  ANA --> IB
  IB --> TEST["TEST_VERIFY"]
  TEST --> DOC["DOC_SYNC"]
  DOC --> REL["HITL_RELEASE_GATE"]
  REL --> FIN["FINALIZE"]
```

- **Linear stages** run one node action and commit the returned artifacts.
- **Fork stages** (`DECOMPOSE`, `ARCHITECT`) run their own node first. Then
  branches run in parallel on Java virtual threads
  (`Executors.newVirtualThreadPerTaskExecutor`).
- **Barriers** (`SYNC_BARRIER`, `IMPL_BARRIER`) run after all branch futures
  finish. Every branch has a bounded wait (default 30 s, set with
  `-Dorchestrator.branch-timeout-ms=N`). On timeout the engine cancels the other
  branch futures, appends a `BRANCH_TIMEOUT` failure at the barrier and stops.
  Branch artifacts are committed only after all branches pass. If two branches
  produce the same artifact path with different content, the engine records
  `ARTIFACT_CONFLICT` and fails the run.
- Every stage gets a gate check before its output is accepted. The check
  combines JSON schema validation (`StageContracts`), artifact digest checks and
  YAML policy checks (`GuardrailEvaluator`). Output size is capped at 32
  artifacts and 1 MiB per stage (`CONTEXT_OVERFLOW`). A node can retry on
  `TRANSIENT` or `SCHEMA` failures up to the policy cap (2). Stage durations use
  `System.nanoTime()` and audit timestamps are UTC `Instant` values.
- A `POLICY_BREACH` (block rule failed) or an exhausted retry budget sets the
  run to `FAILED`.
- A rollback snapshot of `services/url-shortener` is taken before any fixture
  patch is applied. `SnapshotManager` writes `snapshots/tree/` and a manifest
  with `run_id`, `created_at`, `base_commit`, `files` and a SHA-256 checksum,
  as required by rule `OPS-002`.

## Re-plan flow

`CONTRACT_INVALIDATED` means the plan itself is wrong, not just one node. The
engine does not retry the node. It re-plans with a new `planVersion`.

```mermaid
sequenceDiagram
  participant B as Branch or Stage
  participant G as GraphEngine
  participant L as DecisionLog
  participant S as RunStore
  participant R as Runner (next attempt)

  B-->>G: failure kind=CONTRACT_INVALIDATED, violations
  G->>G: planVersion < max (2)?
  G->>G: keep artifacts before target stage, delete later artifacts
  G->>S: save state with new planVersion, stage = replan target
  G->>L: append REPLAN / FAIL record<br/>"CONTRACT_INVALIDATED@X -> REPLAN to T (planVersion N)"
  G->>R: run target stage again at new planVersion
  R-->>G: artifact fixtures for version N
  G->>L: append PASS record
```

Re-plan targets are fixed per stage:

| Failure point | Re-plan target |
| --- | --- |
| `DECOMPOSE` or its analysis branches (`CODEBASE_REASON`, `POLICY_PREFLIGHT`) | `DECOMPOSE` |
| `ARCHITECT` or its implementation branches (`IMPL_API`, `IMPL_STORAGE`, `IMPL_ANALYTICS`) | `ARCHITECT` |
| `TEST_VERIFY` | `ARCHITECT` |

Artifacts before the target stay valid. Artifacts from the target onward are
deleted and regenerated. The stage fixtures can provide a different output per
plan version (`<STAGE>.v<N>.json`) and per run id
(`<STAGE>.<runId>.json`). Without these files, the base `<STAGE>.json` is used.
`maxPlanVersion` is 2, so a run stops with `FAILED` when it would exceed it.

## HITL and re-approval flow

`GuardrailEvaluator.requiredApprovals` returns the `require_approval` rules that
match produced artifacts for the current stage:

- `HITL-001-db-schema-migration` — migration paths or DDL content, checked at
  `IMPL_BARRIER`.
- `HITL-002-auth-security-change` — auth or security paths and patterns,
  checked at `IMPL_BARRIER`.
- `HITL-003-release-gate` — checked at `HITL_RELEASE_GATE`.

```mermaid
sequenceDiagram
  participant E as GraphEngine
  participant A as ApprovalStore
  participant L as DecisionLog
  participant H as Human (CLI, REST or UI)
  participant S as SnapshotManager

  E->>E: decide required rules for stage and artifacts
  E->>L: append WAITING_HITL record with missing rule ids
  E-->>H: state WAITING_HITL, pendingApproval{approvalId, ruleId, stage, planVersion, artifactHash}
  alt Approve
    H->>E: POST /api/runs/{id}/approvals/{gateId}/approve
    E->>E: check pending planVersion and artifactHash match the checkpoint
    alt Stale checkpoint
      E->>L: append HITL_STALE FAIL (STALE_HITL_APPROVAL)
      E-->>H: 409 Conflict, gate invalidated, status FAILED
    else Fresh checkpoint
      E->>A: record APPROVED decision
      E->>E: resolve approval, resume same stage
      Note over E: approved rules are skipped for this run; any other required rule still opens a new gate
    end
  else Reject
    H->>E: POST /api/runs/{id}/approvals/{gateId}/reject
    E->>A: record REJECTED decision with reviewer reason
    E->>L: append FAIL record "HITL_REJECTED: <ruleId> | reason=<reason>"
    E->>S: verify manifest + rollback snapshot into services/url-shortener
    alt Restore ok
      E->>L: append ROLLBACK PASS (SNAPSHOT_RESTORED: <snapshot dir>)
      E-->>H: status ROLLED_BACK
    else Restore failed
      E->>L: append ROLLBACK FAIL (SAFE_STOP_MANUAL_INTERVENTION snapshot=<dir> error=<msg>)
      E-->>H: status SAFE_STOP_MANUAL_INTERVENTION
    end
  end
```

Each gate id includes the plan version: `<runId>-<stage>-v<planVersion>`. The
checkpoint also stores an `artifactHash` (SHA-256 over the sorted committed
artifact paths and digests). A duplicate approve/reject for a finished gate
returns 409 Conflict and changes nothing. If the saved checkpoint's planVersion
or artifact hash no longer matches, the gate is invalidated with a
`STALE_HITL_APPROVAL` audit record and the run stops instead of approving stale
code.

Approval is tracked per run and per policy rule. A rule that got approval earlier
in the same run does not open a second gate. A new run starts with no approvals,
so after a rollback the next attempt must ask for approval again. That is the
re-approval shown by the brownfield scenario: the first run (`brownfield-bad-patch`)
is rejected at the release gate and rolled back; the second run
(`brownfield-retry`) gets fresh `db-owner` and `release-manager` approvals.

State is saved atomically (temp file + atomic rename) after every stage exit.
`POST /api/runs/{id}/resume` or `OrchestratorCli resume <runId>` continues a run
whose saved status is `RUNNING` after a crash; the audit chain stays linked.
`SAFE_STOP_MANUAL_INTERVENTION` means rollback failed part-way: the audit record
names the exact `runs/<runId>/snapshots/` folder to inspect.

The audit log is a chain. Each `DecisionRecord` has `decisionId`,
`parentDecisionId`, `stage`, `gateResult`, `policyViolations`, `retryCount`,
`durationMs` and `timestamp`. Records are appended by one synchronized writer
per process.

## Scenario execution

`ScenarioRunner` reads `scenarios/<id>.json`. A scenario lists one or more runs
and an approval plan (`stage` → `approve`/`reject`, `approver`, `note`/`reason`).
A run may set its own `scenarioId` (fixture set) and an optional
`faultInjection` array (`SCHEMA_FAIL_ONCE`, `SSRF_URL_IN_SPEC`,
`STALE_HITL_APPROVAL`; `CACHE_DOWN` is a service-side fault proved by service
tests). For each run it deletes the old run folder, starts the engine, applies
matching approval-plan entries whenever the run waits, and writes
`scenario-run.json`. It also writes `runs/scenario-<id>-summary.json`. This is
the reproducible way to replay the three main scenarios (`greenfield`,
`brownfield`, `ambiguous`) and the edge-case proofs (`edge-cases`).

From the console, `POST /api/scenarios/{id}/run` starts a fresh demo run
(`demo-greenfield`, `demo-brownfield`, `demo-ambiguous`) from the same fixtures
and pauses at the first human gate. Approve and reject use the normal
`/api/runs` endpoints, so a person makes the decision in the page. These demo
runs use the clean fixtures only; the bad-patch rollback proof stays in the
recorded `brownfield-bad-patch` run.

## Key ADRs

### ADR-1: File-based run store and audit log
**Status:** Accepted.

**Context:** The demo must show raw, inspectable decisions, artifacts and
rollback data without extra infrastructure.

**Decision:** Store each run under `runs/<runId>/` as plain JSON/JSONL:
`state.json`, append-only `audit.jsonl`, `artifacts/`, `snapshots/`,
`approvals/`.

**Consequences:** Easy to read, diff, copy and keep as evidence. No database
setup. But there are no indexes or queries, locking is in-process only, and
large artifact trees must be cleaned up by hand.

### ADR-2: Deterministic replay runner by default
**Status:** Accepted.

**Context:** Evaluation and tests need repeatable results without API keys,
network calls or model drift.

**Decision:** Default to `ReplayStageRunner`, which loads stage outputs from
`scenarios/<scenarioId>/fixtures/`. Keep `AiCliOrApiRunner` as an optional live
runner with strict JSON contract checks and replay fallback. `ScenarioRunner`
drives replay runs.

**Consequences:** Tests and scenario runs are deterministic and fast. The
results prove the orchestration logic, policy checks and HITL flow, not the
quality of a real AI model. Latency values are not production latency.

### ADR-3: Bounded re-plan with versioned artifacts
**Status:** Accepted.

**Context:** A failed contract or missing compliance requirement must change
the plan, not just retry the same prompt.

**Decision:** Treat `CONTRACT_INVALIDATED` as a re-plan trigger. Raise
`planVersion`, keep artifacts before the re-plan target, delete artifacts from
the target onward, and re-run from the target. Cap versions at 2.

**Consequences:** Clear lineage (`REPLAN` audit records and versioned
fixtures). Avoids loops. Replanning throws away later artifacts, and the cap
means a run fails instead of re-planning forever.

### ADR-4: HITL gates from policy data, fail closed
**Status:** Accepted.

**Context:** Schema, auth and release changes need a human. Rules must be easy
to change without code edits.

**Decision:** Define approval rules in `policy-pack/guardrails.yaml` and map
them to stages in the evaluator. Missing approval pauses the run
(`WAITING_HITL`). Rejection records the decision, rolls back to the snapshot and
stops the run.

**Consequences:** Policy changes are data changes. Every gate is audited. A
paused run needs a human or a scenario approval plan to move. Rollback needs a
snapshot; without one, a rejection ends as `FAILED`.

### ADR-5: Snapshot the whole service folder before patches
**Status:** Accepted.

**Context:** A bad generated patch must be undoable. The policy requires a
snapshot before any patch (`OPS-002`).

**Decision:** Copy `services/url-shortener` into `runs/<runId>/snapshots/tree/`,
write a checksummed manifest, and restore that tree on rollback. Fixture
patches write into this folder after the snapshot exists.

**Consequences:** Simple, complete rollback. Discarded files are restored and
new bad files are removed. Rollback works in place: it keeps the service root
folder, rewrites changed or missing files and deletes files added after the
snapshot, so it also works while another process runs from that folder (for
example the URL shortener on Windows). Snapshots can be large, include build
output if it exists at snapshot time, and are not secure storage for secrets.

### ADR-6: Parallel branches on virtual threads, merge at barriers
**Status:** Accepted.

**Context:** Analysis and implementation tasks are independent and should not
run one by one.

**Decision:** Fork branch stages on virtual threads and join at explicit
barrier stages. Detect artifact conflicts at the barrier and fail on a
conflict.

**Consequences:** Smaller wall-clock time per run and a clear DAG. The barrier
waits for the slowest branch. Branch code must not share mutable state.

### ADR-7: Cache-aside shortener with profile-scoped backends
**Status:** Accepted.

**Context:** Redirects must be fast in production, while tests must run without
external services.

**Decision:** Use PostgreSQL and Redis by default (`shortener.cache=redis`).
Tests use H2 and an in-memory cache. Wrap storage and cache calls with
Resilience4j circuit breakers and bounded retries. Keep DNS resolution for
redirect validation switchable for tests.

**Consequences:** Production path matches the intended design and tests run
without Docker. H2 differs from PostgreSQL in SQL details, and the
Testcontainers integration test only runs where Docker exists.
