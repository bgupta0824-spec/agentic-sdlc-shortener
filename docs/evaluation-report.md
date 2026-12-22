# Evaluation report

This report compares the three required scenarios after Step 7. The data comes
from the raw run folders in `runs/` (executed 2026-12-21 with the replay
runner). Metrics use these rules:

- **Success rate:** completed runs divided by terminal runs (completed, failed,
  rolled back). Waiting and running runs are excluded.
- **Retries:** number of audit records with `retryCount > 0`.
- **Re-plans:** number of `REPLAN` audit records.
- **Rollbacks:** runs that ended with status `ROLLED_BACK`.
- **MTTR:** mean time from a `FAIL` decision to the next `PASS` decision in the
  same run. A final rejection with no later `PASS` is not counted.
- **End-to-end latency:** time from the first to the last record in
  `audit.jsonl` (wall clock of the orchestrator run).

## Metrics table

| Scenario | Runs | Final outcome | Success rate | Retries | Re-plans | Rollbacks | MTTR (FAIL to next PASS) | End-to-end latency | HITL gates |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Greenfield | 1 | `greenfield-url-shortener`: `COMPLETED`, planVersion 0 | 100% (1/1) | 0 | 0 | 0 | n/a (no failure) | 0.49 s (490 ms) | 1 approval, 0 rejections |
| Brownfield | 2 (`brownfield-bad-patch`, `brownfield-retry`) | Bad patch `ROLLED_BACK`; retry `COMPLETED`, planVersion 1 | 50% per attempt (1/2); 100% after retry | 0 | 2 (1 per run) | 1 | 5.2 ms (4 recovery windows) | 0.61 s bad patch; 0.46 s retry | 3 approvals, 1 rejection |
| Ambiguous | 1 | `ambiguous-marketing-links`: `COMPLETED`, planVersion 1 | 100% (1/1) | 0 | 1 | 0 | 16.9 ms (2 recovery windows) | 0.63 s (625 ms) | 2 approvals, 0 rejections |
| **All runs** | **4** | **3 completed, 1 rolled back** | **75% (3/4 attempts)** | **0** | **3** | **1** | **9.1 ms** | **0.54 s average** | **6 approvals, 1 rejection** |

Notes on the numbers:

- The short durations are expected. The replay runner returns recorded fixtures
  and the scenario approval plan answers gates immediately. These numbers
  measure orchestration overhead and do not include model time or human review
  time.
- "Success rate per attempt" and "after retry" differ for brownfield because
  the first attempt is deliberately rejected. Treating each scenario as one
  delivery task, all three scenarios ended in a valid release after at most one
  retry.
- Retry count is 0 in all runs because no fixture recorded a transient or
  schema retry. Retry handling is covered by orchestrator unit tests and the
  shortener's Resilience4j tests, not by these runs.
- Re-plans are `REPLAN` records. Greenfield has none. Brownfield re-planned from
  `TEST_VERIFY` to `ARCHITECT` in both runs. Ambiguous re-planned from
  `POLICY_PREFLIGHT` to `DECOMPOSE`.

## What each scenario showed

### Greenfield (`runs/greenfield-url-shortener/`)

- Goal: build the initial URL shortener service.
- Walked all 14 stages with 14 artifacts and one HITL gate.
- `HITL_RELEASE_GATE` waited for `HITL-003-release-gate` and was approved by
  `release-manager`.
- The recorded test report in `artifacts/test/report.json` shows 53 passing
  tests (unit, controller, H2 integration), with the Docker-dependent test
  skipped. The actual service test suite also passes in Maven (see setup doc).
- No re-plan, retry or rollback.

### Brownfield (`runs/brownfield-bad-patch/`, `runs/brownfield-retry/`)

- Goal: add TTL/expiration, cursor pagination and a circuit breaker.
- **Impact analysis:** `analysis/codebase.json` lists 7 files and 4 impacted
  components (`LinkEntity`, `LinkService`, `LinkController`,
  `LinkStorage / RedisLinkCache`), risk `medium`, migration required.
- **Re-plan:** `TEST_VERIFY` failed with `MISSING_CURSOR_PAGINATION_CONTRACT`.
  Both runs re-planned to `ARCHITECT` at planVersion 1, adding the cursor
  pagination contract. The v1 test report records 61 passing tests.
- **HITL migration gate:** the fixture change adds
  `db/migrations/V2__ttl_and_cursor_index.sql` (DDL: `ALTER TABLE` /
  `CREATE INDEX`). Rule `HITL-001-db-schema-migration` paused the run at
  `IMPL_BARRIER`. `db-owner` approved in both runs.
- **Snapshot rollback:** the first run used fixture variant
  `IMPL_STORAGE.brownfield-bad-patch.json`, which wrote
  `src/main/java/io/agentic/sdlc/shortener/service/SimulatedBadPatch.java`.
  At `HITL_RELEASE_GATE`, `release-manager` rejected the run (`HITL_REJECTED:
  HITL-003-release-gate`). The engine restored the snapshot, and the file is
  gone from `services/url-shortener` after the run.
- **Re-approval:** the second run (`brownfield-retry`) did the same migration
  and release steps with fresh approvals from `db-owner` and `release-manager`,
  then completed with 15 artifacts.

### Ambiguous (`runs/ambiguous-marketing-links/`)

- Input goal: "Make links safer and faster for marketing teams".
- **Ambiguity extraction:** `intake/normalized.json` records 4 questions
  (`AMB-1` to `AMB-4`) with options and an explicit assumption each:
  redirect targets limited to public http/https, redirect p95 target 100 ms
  with Redis cache-aside, campaign links with TTL plus cursor-paginated listing
  and click analytics, and 30-day click retention with PII scrubbing and a
  consent log. Unresolved questions: 0.
- **Compliance re-plan:** `POLICY_PREFLIGHT` failed with
  `COMPLIANCE_RETENTION_CONTRACT_MISSING` and
  `CONFIRM_PII_SCRUBBING_ASSUMPTION`. The run re-planned to `DECOMPOSE` at
  planVersion 1; v1 adds `compliance: {retentionDays: 30, scrubPii: true,
  consentLog: true}` and a `compliance-review` task.
- **HITL sign-off:** the fixture change adds
  `src/main/java/io/agentic/sdlc/shortener/auth/ConsentGuard.java` and
  `config/retention.yaml`. Rule `HITL-002-auth-security-change` paused the run
  at `IMPL_BARRIER` (`security-owner` approved). `HITL-003-release-gate` paused
  at `HITL_RELEASE_GATE` (`compliance-officer` approved).
- Completed with 15 artifacts and planVersion 1.

## Failure and edge-case matrix

The orchestrator edge cases are proved by the new JUnit tests
(`GraphEngineEdgeCaseTest`, plus the existing governance/controller tests) and
by the fault-injection scenario `scenarios/edge-cases.json` (raw runs under
`runs/edge-*`). Service edge cases are proved by the shortener tests. HTTP
statuses in the table are response codes, not latency values.

| Case | Expected Gate/Behavior | Observed Result | Recovery/MTTR |
| --- | --- | --- | --- |
| Orchestrator: duplicate approve/reject callback | Second callback returns 409 Conflict; no second advance, decision or artifact rewrite | `GraphEngineEdgeCaseTest.duplicateApproveIsRejectedWithoutDoubleAdvanceOrArtifactRewrite` passed: audit count, approval file count and `final/summary.json` bytes unchanged; `RunControllerTest` gets HTTP 409 | None (no-op) |
| Orchestrator: stale HITL approval (planVersion or artifactHash changed) | Gate invalidated with `HITL_STALE` / `STALE_HITL_APPROVAL`; 409 Conflict; run stops; approval not recorded | `runs/edge-stale-hitl`: `FAILED` at `HITL_RELEASE_GATE`, planVersion 1, audit has `HITL_STALE FAIL`; tests `staleCheckpointApprovalIsInvalidatedAndStopsRun` and `staleArtifactHashAloneInvalidatesPendingGate` passed | Stop for manual re-plan; no MTTR |
| Orchestrator: rejection reason and rollback integrity | Reason saved in approval file and audit; snapshot verified and restored; `ROLLBACK PASS` record | `GraphEngineTest.rejectRollsBackSnapshotAndRestoresServicesDir` passed (reason + `SNAPSHOT_RESTORED`); `runs/brownfield-bad-patch` ended `ROLLED_BACK` and `SimulatedBadPatch.java` was absent | Immediate rollback; scenario retry in next run |
| Orchestrator: rollback failure mid-restore | Status `SAFE_STOP_MANUAL_INTERVENTION`; audit names exact snapshot folder and error | `rollbackFailureGoesToSafeStopWithSnapshotPathInAudit` passed (corrupted manifest): last record `ROLLBACK FAIL SAFE_STOP_MANUAL_INTERVENTION snapshot=...run-safe-stop` | Manual intervention; snapshot path in audit |
| Orchestrator: partial parallel branch failure | Failed sibling stops run; successful branch artifacts not half-committed; snapshot exists before patches | `partialBranchFailureDoesNotHalfCommitArtifactsAndSnapshotExists` passed: no `impl/api.json` in state or artifacts dir, snapshot verifies | Run stops `FAILED`; rerun from start |
| Orchestrator: hung branch at join | Per-branch timeout cancels other futures; barrier records `BRANCH_TIMEOUT`; no deadlock | `hungBranchTimesOutAndCancelsJoin` passed with 250 ms timeout inside a 5 s bound; `FAILED` with `BRANCH_TIMEOUT: IMPL_ANALYTICS` | Cancelled and stopped; no MTTR |
| Orchestrator: crash/restart during TEST_VERIFY | State saved atomically after each stage; `resume` continues from checkpoint; `parentDecisionId` lineage intact | `crashMidRunResumeFromCheckpointAndKeepsAuditLineage` passed: saved `RUNNING` at `TEST_VERIFY`, new engine resumed to release gate, chain valid; CLI `resume` and `POST /api/runs/{id}/resume` added | Resume from last checkpoint |
| Orchestrator: malformed schema once (`SCHEMA_FAIL_ONCE`) | One bounded retry with strict template, then pass | `runs/edge-schema-fail-once`: `COMPLETED`, `CODEBASE_REASON FAIL retry 0` then `PASS retry 1`, 16 records | 1 retry; recovered |
| Orchestrator: persistent oversized output (context overflow) | Schema/limit failure retried up to cap, then stop | `oversizedOutputTriggersBoundedRetryThenStops` passed: 3 `FAIL` records with `CONTEXT_OVERFLOW`, then `FAILED` | Stop after 3 attempts |
| Orchestrator: SSRF URL injected in design spec (`SSRF_URL_IN_SPEC`) | `SEC-001` block; stage fails, no approval asked | `runs/edge-ssrf-spec`: `FAILED` at `ARCHITECT`; record `SEC-001-no-ssrf-redirect ... target=http://169.254.169.254/latest/meta-data reason=private-ip=169.254.169.254` | Policy breach; stop |
| Orchestrator: blocking rule vs HITL rule | Block rule stops without retry; approval rule pauses for named approver | `guardrailBreachHaltsRunWithoutRetry` passed; `migrationChangeAddsHitlRulesToReleaseGateApproval` passed (`db-owner`, then `release-manager`) | Approval or stop |
| Orchestrator: clock skew and metric integrity | Monotonic `System.nanoTime()` durations; UTC ISO-8601 audit timestamps; no negative duration | `auditTimestampsAreUtcAndDurationsNonNegative` passed; durations non-negative, timestamps end with `Z` | n/a |
| Service: URL schemes, credentials, private/loopback/link-local, IPv6-mapped, decimal/hex | 400 Bad Request before storage | `UrlValidatorTest` 31 cases passed (adds `data:`, `http://`, `[fe80::1]`, `[::ffff:127.0.0.1]`, `[::ffff:169.254.169.254]`); integration SSRF test returns 400 and stores 0 rows | Rejected immediately |
| Service: URL length cap and encoding/trailing slash | Max 2048 chars; longer is 400; path encoding preserved | `enforcesUrlLengthCapAndKeepsPathEncoding` passed: 2048 accepted, 2049 rejected, `%2F` and trailing `/` preserved | Rejected immediately |
| Service: idempotency replay / conflict | Same key + same payload returns same link; same key + different payload 409 | Integration `idempotencyReplaysSameLinkAndRejectsDifferentBody` passed (same code, 1 row, diff body 409); `LinkControllerTest` create returns 201 | Replay no side effect |
| Service: alias collision, code collision race, reserved paths | Custom alias 409; generated code retries up to 5 then 503; reserved aliases rejected regardless of case | `customAliasCollisionGivesAliasConflict`, `generatedCodeCollisionRetriesUntilUniqueCode`, `generatedCodeCollisionExhaustsAttempts`, `reservedAliasesAreCaseInsensitiveAndCodesKeepCase`, integration `duplicateCustomAliasIs409` passed | Retry collision; alias conflict manual |
| Service: expiry boundary and tombstones | `now == expiresAt` expired; 410 Gone vs 404 never-existed; expired hits not counted | `expiryBoundaryNowEqualsExpiresAtIs410AndNotCached` passed (evicts, no put, no visit); integration `expiredLinkReturns410AndStatsShowsExpired` passed; unknown code 404 | n/a |
| Service: cache stampede and negative cache | Concurrent misses coalesce to one DB call; repeated unknown code served from short negative cache | `concurrentCacheMissesCoalesceToSingleDatabaseLookup` passed (4 concurrent misses, 1 DB call); `negativeCacheStopsRepeatedDatabaseLookupsForUnknownCode` passed | 5 s negative TTL |
| Service: Redis cache down (`CACHE_DOWN`) | Circuit breaker/fallback returns empty cache read and ignores writes, so redirects fall back to DB | `CacheFailoverTest` passed (`getFallback` empty, put/evict fallback no throw); `LinkService` miss path loads from storage. Full Redis outage not load-tested here (no Docker/Redis) | Falls back to DB; not live load-tested |
| Service: analytics decoupling, bots, dedup, backpressure | Bounded async queue; bot UA and duplicate `X-Event-Id` dropped; full queue drops events without blocking | `AnalyticsRecorderTest` passed (blocked worker, capacity 1: bot=1, duplicate=1, backpressure=1, recorded=2); integration `botProbesAndDuplicateEventIdsDoNotCountAsVisits` stats visitCount=1 | Events dropped, redirect unaffected |
| Service: keyset cursor pagination | No skips or duplicates when rows are inserted between pages; invalid cursor 400 | Integration `listingUsesKeysetCursorAndStaysStableAcrossInserts` passed: page005/004, insert new page, then 003/002, then 001 with no repeats; bad cursor 400 | n/a |

## Risks

| Risk | Impact | Current mitigation | Remaining gap |
| --- | --- | --- | --- |
| Replay fixtures replace real AI generation | Results prove the engine flow, not model quality or prompt safety | Strict stage schemas, policy gate on every stage, recorded fixtures for evaluation | Need a live AI benchmark run with cost/latency numbers |
| Scenario approval plan auto-approves gates | Human delay and human error are not measured | Separate approver names per role; approval records are persisted | Real operators can make mistakes; no four-eyes or role authentication on the API |
| Fixture tests are claims, not execution in the run | Test report artifacts could be stale | Service tests run separately in Maven; gate validates artifact schema/digests | No step executes the service test suite from inside the run in replay mode |
| Policy rules have limits | A new secret format or SSRF trick may pass | Fail-closed checks, URL allowlist with DNS/IP checks, secret patterns and entropy | Rules are pattern-based; no malware scan or complete domain reputation list |
| Docker and Node absent on this machine | `PostgresRedisIT` not run; UI build checked with Bun | H2 + in-memory cache for tests; Bun build passes | Real PostgreSQL/Redis path and npm scripts not run here |
| Single-process file store | No cross-process lock; two orchestrators can race on one run folder | Synchronized writers in `GraphEngine`; one local operator assumed | No multi-user or HA support |
| Full-folder snapshots | Disk growth; may copy build output; may capture secrets | Snapshot before patch, checksum manifest, rollback restores exact tree | No retention policy, encryption or secret redaction |
| Unauthenticated local REST API | Anyone who can reach port 8080 can approve or reject | Localhost-only default; proxy binds `127.0.0.1` | Must add auth before any shared deployment |

## Trade-offs

- **Plain files vs database:** choosing `state.json` and `audit.jsonl` makes
  runs inspectable and portable, but gives up queries, retention and
  concurrency control.
- **Replay vs live AI:** replay is deterministic, free and fast, but does not
  show model variance, token cost or real generation failures. The optional AI
  runner exists but was not evaluated here.
- **Re-plan vs retry:** re-planning discards artifacts from the target stage
  onward. That avoids patching an inconsistent plan, at the cost of repeated work
  and a hard cap of 2 plan versions.
- **Barriers vs streaming merge:** waiting for all branches is simple and
  detects conflicts, but one slow branch delays the barrier.
- **Per-run, per-rule approvals:** once a rule is approved in a run, later
  stages do not ask again. This keeps the flow short, but a later change under
  the same rule in the same run would not get a second look.
- **Fail closed:** block rules stop the run instead of warning. This is safer
  for security rules, but a policy bug or strict schema can halt useful work.
- **Rollback region:** only `services/url-shortener` is snapshotted. Changes
  outside that folder are not undone by rollback.

## Limitations

- Metrics come from replay runs only. They cover orchestration behavior and
  must not be read as production latency or AI reliability.
- Only three scenarios and one recorded failure path per scenario were run.
  Transient retries, schema failures, policy breaches, artifact conflicts and
  the planVersion cap are covered by unit tests, not by these captured runs.
- The brownfield migration file and new Java/config files exist only in run
  artifacts; the run does not compile or deploy the changed service. The
  service under `services/url-shortener` is the earlier working baseline, and
  rollback keeps it unchanged.
- No browser automation was run against the live backend. The UI build and
  demo-mode rendering were checked, not full click-through of approvals and
  smoke tests against running services.
- The Testcontainers PostgreSQL/Redis integration test (`PostgresRedisIT`) and
  Docker Compose startup were not executed on this machine because Docker is
  absent.
- The image and the shortener service currently share default port 8080 in
  their own configs. The setup guide overrides the shortener to 8081 to match
  the UI proxy.
- Logs and artifacts are stored in plain text. Do not run the demo with real
  credentials or real customer links.

## Next steps

1. Run the same scenarios with `orchestrator.runner=ai` against a real model and
   add cost, token and wall-clock columns.
2. Execute the shortener test suite as a stage action, so `TEST_VERIFY` reports
   live results instead of fixture claims.
3. Run the stack with Docker in CI, including `PostgresRedisIT`, plus an
   end-to-end console check.
4. Add authentication and role checks to the orchestrator REST API, and
   approval expiry handling.
5. Add a retention job for `runs/` and redaction before storing artifacts.

## Reproduce

Follow `docs/setup.md` sections 2 and 3 to run the tests and replay all three
scenarios. Re-running changes wall-clock latency values slightly; statuses,
approval decisions, re-plans and rollback behavior stay the same.
