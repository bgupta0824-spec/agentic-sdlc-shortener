# Agentic Software Engineering System – URL Shortener

An agentic software engineering prototype for a URL shortener. A requirement goes through the software lifecycle step by step. An orchestrator runs a fixed pipeline, checks policy rules at every step, re-plans when a contract breaks, and stops at human approval gates. Every decision goes into an audit trail. A person can approve or reject high impact changes. The console works on phone, tablet and desktop screens.

**Live demo (operator console):** https://operator-ui-taupe.vercel.app
**Repository:** https://github.com/bgupta0824-spec/agentic-sdlc-shortener

![Home page](docs/screenshots/01-home.png)

---

## Quick start

### Try the live demo (no setup)

1. Open https://operator-ui-taupe.vercel.app.
2. Pick a scenario and press **Run**. For example, press **Run brownfield**.
3. The pipeline pauses at **IMPL_BARRIER** and asks for your decision.
   ![Human approval gate](docs/screenshots/02-hitl-gate.png)
4. Press **Approve and continue**. The run stops again at **HITL_RELEASE_GATE**. Press **Approve and continue** once more.
5. The run ends with status **COMPLETED**. The decision trail shows every step: passes, the database approval, the re-plan and the final release.
   ![Completed run](docs/screenshots/04-completed.png)
6. Type a long URL in **Try the URL shortener** and press **Shorten**. You get a short link that opens the long URL in any browser.
   ![URL shortener](docs/screenshots/05-shortener.png)

### Short links on the live site

The static page has two short-link modes:

- **Hosted shortener** (best): a Vercel serverless function stores the link in a Redis store and returns a short link like `https://operator-ui-taupe.vercel.app/r/my-link`. This needs a free Upstash Redis / Vercel KV store connected to the project once: Vercel dashboard > project > **Storage** > create **Upstash Redis** (or KV) > **Connect**. No code change is needed. A custom domain makes the domain part shorter too (for example `https://lnk.example.com/r/my-link`).
- **Browser fallback**: with no store connected, the page puts the long URL into the link itself (`/#/go/<code>?u=...`). That link is longer than the long URL, because the static page has no server and no database to look the code up. It still works in any browser.

The live page runs in **Demo mode**. Vercel hosts only the static React page, so there is no Java backend there. The page uses the 4 recorded runs that are built into the bundle, and it simulates run start, approvals and short links in your browser. The blue banner on the page says this.

### Run the full stack locally

Prerequisites: JDK 21, Maven 3.9+, Node 20+ (or Bun). Docker is optional. See [docs/setup.md](docs/setup.md) for full commands.

```bash
# 1. Optional: start PostgreSQL 16 and Redis 7
docker compose up -d postgres redis

# 2. Start the URL shortener on port 8081
mvn -f services/url-shortener/pom.xml spring-boot:run \
  -Dspring-boot.run.arguments="--server.port=8081"

# 3. Start the orchestrator REST API on port 8080 (new terminal)
cd orchestrator-core
mvn spring-boot:run -Dspring-boot.run.arguments="--server.port=8080 \
  --orchestrator.runs-dir=../runs --orchestrator.scenarios-dir=../scenarios \
  --orchestrator.services-dir=../services/url-shortener \
  --orchestrator.policy-file=../policy-pack/guardrails.yaml"

# 4. Start the operator console on port 5173 (new terminal)
cd operator-ui
npm install
npm run dev
```

Open http://127.0.0.1:5173/. When the backend is reachable, the header pill shows **Live** and the page uses the real REST API. When it is not reachable, the page falls back to Demo mode.

Shortcut without Docker: `bash run-local.sh` from the project root starts the shortener (in-memory H2), the orchestrator and the UI. IntelliJ IDEA users can instead run the shared configurations in `.run/` (`Orchestrator API (8080)`, `URL Shortener (8081)`, `Operator UI (5173)`).

Without Docker, the shortener also runs with in-memory H2 and an in-memory cache. The exact flags are in [docs/setup.md](docs/setup.md), section 4.

---

## How the app works

### Big picture

```mermaid
flowchart LR
  UI["operator-ui<br/>React + Vite + TypeScript"] -->|"/api/*"| API
  UI -->|"/smoke/*"| SVC
  subgraph ORCH["orchestrator-core (Spring Boot, Java 21)"]
    API["RunController<br/>runs, audit, approve, reject"]
    GE["GraphEngine<br/>state machine, fork/join, re-plan"]
    GE --> RS["RunStore<br/>runs/&lt;id&gt;/state.json"]
    GE --> DL["DecisionLog<br/>runs/&lt;id&gt;/audit.jsonl"]
    GE --> SM["SnapshotManager<br/>runs/&lt;id&gt;/snapshots/"]
    GE --> AS["ApprovalStore<br/>runs/&lt;id&gt;/approvals/"]
    API --> GE
  end
  POLICY["policy-pack/guardrails.yaml"] --> GE
  GE -->|"replay fixtures"| RUN["ReplayStageRunner<br/>scenarios/&lt;id&gt;/fixtures/"]
  GE -->|"snapshot, patch, rollback"| SVC["services/url-shortener<br/>Spring Boot, JPA, Redis"]
  SVC --> PG[("PostgreSQL 16")]
  SVC --> RD[("Redis 7")]
```

| Part | Role |
| --- | --- |
| `operator-ui` | One-page console. Start a scenario, watch the pipeline, approve or reject at a gate, read the audit trail, shorten a URL. |
| `orchestrator-core` | Runs the 14-stage pipeline. Owns run state, gate checks, re-plans, audit lineage, snapshots and approvals. |
| `policy-pack/guardrails.yaml` | Machine-checked rules. Blocks SSRF and secrets, requires human approval for schema, auth and release changes, caps retries and plan versions. |
| `services/url-shortener` | The service the pipeline builds. Idempotent create, cached 302 redirect, stats, SSRF-safe URL checks, retry and circuit breakers. |
| `scenarios/` | Scenario files and recorded step outputs used by the replay runner. |
| `runs/` | Raw output of each run: state, audit log, artifacts, snapshots, approvals. |
| `docs/` | Setup guide, architecture notes and evaluation report. |

### The 14-stage pipeline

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

- **Linear stages** run one step and save the artifacts it makes.
- **Parallel branches** (2 analysis tasks, then 3 build tasks) run at the same time on virtual threads. The **barrier** stage joins them. If two branches write the same file with different content, the run fails with `ARTIFACT_CONFLICT`. A hung branch times out and fails with `BRANCH_TIMEOUT`.
- **Gate checks**: after every stage, the output is checked against a JSON schema, artifact digests and policy rules. Size limits stop runaway output.
- **Re-plan**: if a stage reports `CONTRACT_INVALIDATED` (the plan itself is wrong), the engine does not retry the node. It raises `planVersion`, deletes artifacts from the re-plan target onward and re-runs from that target. Plan versions are capped at 2.
- **Snapshot**: before any patch touches `services/url-shortener`, the engine copies the whole folder into `runs/<runId>/snapshots/` with a checksummed manifest. Rejecting a gate restores that folder.
- **Audit**: every record has an id, a parent id, a stage, a result, policy violations, retry count, duration and UTC timestamp. The log is an append-only chain (`audit.jsonl`).

### Human in the loop (HITL)

Policy rules decide when a human must decide:

| Rule | When it triggers | Stage |
| --- | --- | --- |
| `HITL-001-db-schema-migration` | A migration file or DDL change is produced | `IMPL_BARRIER` |
| `HITL-002-auth-security-change` | Auth, security or consent code is produced | `IMPL_BARRIER` |
| `HITL-003-release-gate` | Before release | `HITL_RELEASE_GATE` |

When a rule matches, the run pauses with status `WAITING_HITL` and shows the rule, the stage and the reason.

- **Approve**: the run continues from the same stage. The approved rule is not asked again in the same run.
- **Reject**: the engine records the reason, restores the snapshot of `services/url-shortener` and ends the run with status `ROLLED_BACK`.
- **Stale approval**: every gate is tied to a `planVersion` and an `artifactHash`. If either changes before the decision arrives, the gate is invalid and the run stops instead of approving old code.
- **Duplicate decision**: a second approve or reject on the same gate returns HTTP 409 and changes nothing.

### The three scenarios

| Scenario | Goal | What it shows |
| --- | --- | --- |
| **Greenfield** | Build a new URL shortener from scratch. | All 14 stages, 14 artifacts, one release gate, status `COMPLETED`. |
| **Brownfield** | Add expiry, cursor paging and a circuit breaker. | A migration gate (`HITL-001`), a re-plan from `TEST_VERIFY` to `ARCHITECT` (planVersion 1), and a bad patch that is rejected at the release gate and rolled back. The retry run gets fresh approvals and completes. |
| **Ambiguous** | "Make links safer and faster for marketing teams." | 4 vague points become explicit assumptions. A compliance gap at `POLICY_PREFLIGHT` triggers a re-plan to `DECOMPOSE`. A security gate (`HITL-002`) and a release gate (`HITL-003`) both pause for a human. |

Recorded runs in `runs/`:

| Run | Final status | Plan version |
| --- | --- | --- |
| `greenfield-url-shortener` | `COMPLETED` | 0 |
| `brownfield-bad-patch` | `ROLLED_BACK` | 1 |
| `brownfield-retry` | `COMPLETED` | 1 |
| `ambiguous-marketing-links` | `COMPLETED` | 1 |

The console kept these 4 recorded runs, plus 3 fresh demo runs (`demo-greenfield`, `demo-brownfield`, `demo-ambiguous`) that you start yourself. Edge-case proof runs (`edge-*`) are also in `runs/`.

### Step by step in the console

![Pipeline view](docs/screenshots/03-pipeline.png)

1. **Pick a scenario.** Press Run. A scenario run starts and pauses at the first approval gate. The runs list shows it with status `WAITING_HITL`.
2. **Read the pipeline.** Each stage shows `passed`, `needs your approval`, `failed` or `not started`. A `re-plan ×1` tag and a `retry ×1` tag appear when they happen.
3. **Approve or reject.** Type your name. Optionally type a reason. Approve continues the run. Reject rolls the service folder back to the snapshot.
4. **Read the result.** The result card shows the final status and the full decision trail. A gradient of `PASS`, `FAIL`, `WAITING_HITL`, `REPLAN` and `ROLLBACK` records shows what happened and in which order.
5. **Shorten a URL.** Type a long URL and an optional alias. The demo returns a short link.

### Demo mode (browser only)

The deployed page works without any server:

- The 4 recorded runs and their audit logs are in `operator-ui/src/recordedRuns.json`, built into the bundle.
- Starting a scenario replays the matching recorded audit trail up to the first gate.
- Approving continues the replay to the next gate or to `COMPLETED`. Rejecting sets `ROLLED_BACK`.
- Local runs, approvals and alias records are saved in `localStorage`. Pressing Run again resets that demo run.
- With a store connected, short links look like `https://operator-ui-taupe.vercel.app/r/<code>` (serverless function `operator-ui/api/r/[code].js`). Without a store, the page falls back to `https://operator-ui-taupe.vercel.app/#/go/<code>?u=<encoded target>`. The target URL is in the link, so the link redirects on any device. Both allow only `http://` and `https://` targets.
- To use the real API from a deployed page, set the Vercel environment variable `VITE_API_BASE` to the backend URL and deploy again.

The demo mode does not change files on a server. Rollback, snapshots and real file patches happen only with the real orchestrator backend.

---

## Tests and replay

```bash
# Orchestrator tests (Java)
mvn -B -f orchestrator-core/pom.xml test

# URL shortener tests (Java)
mvn -B -f services/url-shortener/pom.xml test

# Operator console type check and build
cd operator-ui && npm install && npm run build
```

Replay all scenarios again with `ScenarioRunner` (no Docker needed). Full commands are in [docs/setup.md](docs/setup.md), section 3.

---

## Deployment

- **GitHub**: the repo is `bgupta0824-spec/agentic-sdlc-shortener`, branch `main`.
- **Vercel**: project `operator-ui` serves `operator-ui/dist`. The build command is `npm run build` (`tsc --noEmit && vite build`). Result: https://operator-ui-taupe.vercel.app.

To deploy a UI change with the Vercel CLI:

```bash
cd operator-ui
npx vercel deploy --prod
```

Vercel hosts the static page plus two serverless functions in `operator-ui/api/`:

- `POST /shorten` creates a link (`/api/shorten.js`).
- `GET /r/<code>` redirects (`/api/r/[code].js`).

Both use a Redis store through the environment variables `KV_REST_API_URL` and `KV_REST_API_TOKEN` (or `UPSTASH_REDIS_REST_URL` and `UPSTASH_REDIS_REST_TOKEN`). To enable them, open the Vercel dashboard, select the `operator-ui` project, go to **Storage**, create a Redis/KV store and press **Connect**. Vercel adds the variables and the next deploy picks them up. Without the store, `/shorten` returns 503 and the page uses the browser fallback link.

The Java services need another host (or a local machine) if you want the live REST API and the full URL shortener service. After you host them, set `VITE_API_BASE` in Vercel to the orchestrator URL. The page calls `/smoke/api/links` on that host for the shortener; put both behind the same domain or adjust `api.ts`.

---

## Project layout

```text
agentic-sdlc-shortener/
├── orchestrator-core/        Java 21 Spring Boot orchestrator (REST API, CLI, engine)
├── services/url-shortener/   Java 21 Spring Boot URL shortener (JPA, Redis, Resilience4j)
├── operator-ui/              React + Vite + TypeScript console
│   ├── api/                  Vercel serverless shortener (/shorten, /r/<code>)
│   ├── vercel.json           rewrites for the serverless shortener
│   └── src/
│       ├── App.tsx           one-page console
│       ├── api.ts            REST client with demo fallback
│       ├── demoApi.ts        browser demo: replay, approvals, short links
│       ├── redirect.ts       #/go/<code> redirect handler
│       ├── recordedRuns.json recorded runs built into the bundle
│       └── types.ts          shared UI types
├── policy-pack/guardrails.yaml   machine-checked rules
├── scenarios/                scenario files and replay fixtures
├── runs/                     recorded run output (state, audit, artifacts)
├── docs/                     setup, architecture, evaluation report, screenshots
├── docker-compose.yml        PostgreSQL 16 and Redis 7 for local runs
└── README.md
```

## Limits to know

- The recorded runs use the replay runner. They prove the orchestration logic, policy checks and human gates. They do not measure real AI model quality or latency.
- The REST API has no login. Keep it on localhost. Add auth before you share it.
- Demo mode needs no server, but it cannot patch or compile code. Use the local stack for real runs.
- Logs and artifacts are plain files. Do not use real secrets or customer URLs in the demo.

## More docs

- [docs/setup.md](docs/setup.md): prerequisites, tests, replay, ports and environment variables.
- [docs/architecture.md](docs/architecture.md): stage graph, re-plan rules, HITL flow, architecture decisions.
- [docs/evaluation-report.md](docs/evaluation-report.md): metrics, scenario results, edge cases, risks and limitations.
