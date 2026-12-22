# Setup and replay guide

All commands below start in the project root, the folder that contains
`orchestrator-core/`, `services/`, `operator-ui/`, `scenarios/` and `runs/`.
Use Bash (Linux, macOS, WSL or Git Bash on Windows).

## 1. Prerequisites

| Tool | Version used here | Check |
| --- | --- | --- |
| JDK | 21 (`21.0.13.1`) | `java -version` |
| Maven | 3.9.x (`3.9.16`) | `mvn -version` |
| Node.js + npm | Node 20+ (not installed on this machine) | `node -v && npm -v` |
| Bun (alternative to Node) | 1.4.2 | `bun --version` |
| Docker + Compose v2 | Optional (not installed on this machine) | `docker --version && docker compose version` |

Set Java for the current shell if it is not on `PATH`. Example for Windows
in Git Bash (change the paths to match your machine):

```bash
export JAVA_HOME='/c/Program Files/Microsoft/jdk-21'
export PATH="$JAVA_HOME/bin:/c/Program Files/apache-maven-3.9.16/bin:$PATH"
```

Docker is not needed for unit tests or replay. The Testcontainers test
`PostgresRedisIT` is a separate `*IT` class and is not part of the default
`mvn test` run. With Docker, run it explicitly (for example
`mvn -B -f services/url-shortener/pom.xml test -Dtest=PostgresRedisIT`); it
starts its own PostgreSQL and Redis containers.

## 2. Run the tests

From the project root:

```bash
# Orchestrator: 65 tests
mvn -B -f orchestrator-core/pom.xml test

# URL shortener: 69 tests (PostgresRedisIT is a separate *IT class)
mvn -B -f services/url-shortener/pom.xml test

# Operator console: type check and production build
cd operator-ui && npm install && npm run build && cd ..
# If Node/npm is not installed, use Bun instead:
# cd operator-ui && bun install && bun run build && cd ..
```

Expected results: orchestrator `BUILD SUCCESS` with 65 tests and 0 failures;
shortener `BUILD SUCCESS` with 69 tests and 0 failures; operator UI
`tsc --noEmit` and `vite build` succeed and write `dist/`.

## 3. Replay all 3 scenario runs

`ScenarioRunner` uses the recorded fixtures, drives `GraphEngine`, follows each
scenario's approve/reject plan, and overwrites the matching folders under
`runs/`. It does not need Docker, Node or a running backend.

Run from `orchestrator-core/`:

```bash
cd orchestrator-core
mvn -q -DskipTests compile exec:java \
  -Dexec.mainClass=io.agentic.sdlc.orchestrator.ScenarioRunner \
  -Dexec.args="../scenarios/greenfield.json --runs-dir ../runs --scenarios-dir ../scenarios --services-dir ../services/url-shortener --policy-file ../policy-pack/guardrails.yaml"

mvn -q -DskipTests exec:java \
  -Dexec.mainClass=io.agentic.sdlc.orchestrator.ScenarioRunner \
  -Dexec.args="../scenarios/brownfield.json --runs-dir ../runs --scenarios-dir ../scenarios --services-dir ../services/url-shortener --policy-file ../policy-pack/guardrails.yaml"

mvn -q -DskipTests exec:java \
  -Dexec.mainClass=io.agentic.sdlc.orchestrator.ScenarioRunner \
  -Dexec.args="../scenarios/ambiguous.json --runs-dir ../runs --scenarios-dir ../scenarios --services-dir ../services/url-shortener --policy-file ../policy-pack/guardrails.yaml"
```

Expected console output:

```text
SCENARIO greenfield run=greenfield-url-shortener status=COMPLETED ... planVersion=0 ...
SCENARIO brownfield run=brownfield-bad-patch status=ROLLED_BACK ... planVersion=1 ...
SCENARIO brownfield run=brownfield-retry status=COMPLETED ... planVersion=1 ...
SCENARIO ambiguous run=ambiguous-marketing-links status=COMPLETED ... planVersion=1 ...
```

Check the rollback: the simulated bad patch file must not exist after the runs.

```bash
test -e services/url-shortener/src/main/java/io/agentic/sdlc/shortener/service/SimulatedBadPatch.java \
  && echo "PRESENT (unexpected)" || echo "ABSENT (rollback OK)"
```

Each run writes `runs/<runId>/state.json`, `audit.jsonl`, `artifacts/`,
`snapshots/`, `approvals/` and `scenario-run.json`. Per-scenario summaries are
`runs/scenario-<id>-summary.json`.

Edge-case proofs use the same runner with the optional `faultInjection` field:

```bash
cd orchestrator-core
mvn -q -DskipTests exec:java \
  -Dexec.mainClass=io.agentic.sdlc.orchestrator.ScenarioRunner \
  -Dexec.args="../scenarios/edge-cases.json --runs-dir ../runs --scenarios-dir ../scenarios --services-dir ../services/url-shortener --policy-file ../policy-pack/guardrails.yaml"
```

Expected: `edge-schema-fail-once` `COMPLETED` after one schema retry;
`edge-ssrf-spec` `FAILED` at `ARCHITECT` with `SEC-001`; `edge-stale-hitl`
`FAILED` with `HITL_STALE` / `STALE_HITL_APPROVAL`.

If you run `ScenarioRunner` directly from the project root with Maven, pass
paths relative to the project root instead:
`--runs-dir runs --scenarios-dir scenarios --services-dir services/url-shortener --policy-file policy-pack/guardrails.yaml`.

## 4. Boot the backend stack

Docker is optional for tests and replay. Use it to run the service against real
PostgreSQL and Redis.

```bash
# 4.1 Start PostgreSQL 16 and Redis 7
docker compose up -d postgres redis
docker compose ps

# 4.2 Start the URL shortener on port 8081 (the UI proxy expects 8081)
mvn -f services/url-shortener/pom.xml spring-boot:run \
  -Dspring-boot.run.arguments="--server.port=8081"
# health check in a second terminal:
# curl http://127.0.0.1:8081/actuator/health

# 4.3 Start the orchestrator REST API on port 8080
cd orchestrator-core
mvn spring-boot:run \
  -Dspring-boot.run.arguments="--server.port=8080 --orchestrator.runs-dir=../runs --orchestrator.scenarios-dir=../scenarios --orchestrator.services-dir=../services/url-shortener --orchestrator.policy-file=../policy-pack/guardrails.yaml"
# check from another terminal:
# curl http://127.0.0.1:8080/api/runs
```

`orchestrator-core` has no default `application.yml`; the `--orchestrator.*`
arguments point it at the project-root folders. Stop the stack with `Ctrl+C`
and `docker compose down` (add `-v` to delete the data volumes).

Without Docker, you can still boot the shortener with the test profile
(in-memory H2 and in-memory cache):

```bash
mvn -f services/url-shortener/pom.xml spring-boot:run \
  -Dspring-boot.run.arguments="--server.port=8081 \
  --spring.datasource.url=jdbc:h2:mem:shortener;DB_CLOSE_DELAY=-1;MODE=PostgreSQL \
  --spring.datasource.driver-class-name=org.h2.Driver \
  --spring.datasource.username=sa --spring.datasource.password= \
  --spring.jpa.hibernate.ddl-auto=create-drop \
  --shortener.cache=memory --shortener.url.resolve-dns=false \
  --management.health.redis.enabled=false \
  --spring.data.redis.repositories.enabled=false"
```

These arguments give the same in-memory H2 and cache as the test profile.
The test profile alone does not work here, because `application-test.yml`
lives in `src/test/resources` and is not on the `spring-boot:run` classpath.
On Git Bash, keep the whole argument string in one pair of double quotes.

## 5. Boot the operator console

Ports: orchestrator API `8080`, shortener `8081`, UI `5173`. Vite proxies
`/api` to `127.0.0.1:8080` and `/smoke` to `127.0.0.1:8081`.

```bash
cd operator-ui
npm install
npm run dev
# without Node/npm:
# bun install && bun run dev
```

Open `http://127.0.0.1:5173/`. The console is one page:

1. Pick a scenario (greenfield, brownfield or ambiguous) and press Run. This
   calls `POST /api/scenarios/{id}/run`, which starts a fresh demo run and
   pauses at the first human approval gate.
2. Read the pipeline list. Each step shows passed, needs your approval, failed
   or not started.
3. Approve or reject at the gate. Approve continues the run; reject rolls the
   service folder back to its snapshot. Both calls use the real REST API.
4. Read the result and the decision trail. Recorded runs are listed too.
5. Type a URL in "Try the URL shortener" to get a short link. It calls the
   shortener through the `/smoke` proxy and shows the full short link.

If the orchestrator API is not reachable, the page shows an offline banner and
no demo data.

## 6. Run a fresh-copy check

This checks that a clean copy (no build output, no installed packages, no old
runs) passes tests and replay without edits:

```bash
cd ..
TMP=$(mktemp -d)
cp -r agentic-sdlc-shortener "$TMP/project"
cd "$TMP/project"
rm -rf .git runs orchestrator-core/target services/url-shortener/target \
       operator-ui/node_modules operator-ui/dist
mvn -B -f orchestrator-core/pom.xml test
mvn -B -f services/url-shortener/pom.xml test
cd operator-ui && bun install --frozen-lockfile && bun run build && cd ..
cd orchestrator-core
mvn -q -DskipTests compile exec:java \
  -Dexec.mainClass=io.agentic.sdlc.orchestrator.ScenarioRunner \
  -Dexec.args="../scenarios/greenfield.json --runs-dir ../runs --scenarios-dir ../scenarios --services-dir ../services/url-shortener --policy-file ../policy-pack/guardrails.yaml"
mvn -q -DskipTests exec:java \
  -Dexec.mainClass=io.agentic.sdlc.orchestrator.ScenarioRunner \
  -Dexec.args="../scenarios/brownfield.json --runs-dir ../runs --scenarios-dir ../scenarios --services-dir ../services/url-shortener --policy-file ../policy-pack/guardrails.yaml"
mvn -q -DskipTests exec:java \
  -Dexec.mainClass=io.agentic.sdlc.orchestrator.ScenarioRunner \
  -Dexec.args="../scenarios/ambiguous.json --runs-dir ../runs --scenarios-dir ../scenarios --services-dir ../services/url-shortener --policy-file ../policy-pack/guardrails.yaml"
```

On this machine Docker and Node are absent, so Bun replaces npm and
`PostgresRedisIT` is not run. The default Maven test command gives the same
result on any machine. Where Docker exists, run `PostgresRedisIT` explicitly.

## 7. Ports and environment summary

| Service | Default URL | Override |
| --- | --- | --- |
| Orchestrator API | `http://127.0.0.1:8080` | `--server.port=...` |
| URL shortener | `http://127.0.0.1:8080` in `application.yml`; use `8081` for the UI proxy | `--server.port=8081` |
| Operator UI (dev) | `http://127.0.0.1:5173` | `vite.config.ts` |
| PostgreSQL | `localhost:5432`, db/user `shortener` | `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` |
| Redis | `localhost:6379` | `REDIS_HOST`, `REDIS_PORT` |

Shortener environment variables: `SHORTENER_CACHE` (`redis` default, `memory`
for tests), `SHORTENER_RESOLVE_DNS` (`true` default, `false` for tests).

## 8. Run from IntelliJ IDEA

Open the project folder (the one that contains `orchestrator-core/` and
`operator-ui/`) with **File > Open**. IntelliJ imports both Maven projects.
Set the Project SDK to JDK 21. Shared run configurations are in `.run/`:

| Configuration | Port | Notes |
| --- | --- | --- |
| `Orchestrator API (8080)` | 8080 | Uses `../runs`, `../scenarios` and `../policy-pack` |
| `URL Shortener (8081)` | 8081 | H2 in memory, in-memory cache, no Docker needed |
| `Operator UI (5173)` | 5173 | Runs `npm run dev` in `operator-ui` |

If IntelliJ shows an error about the module name, right-click the
configuration and pick the matching imported module.

Without IntelliJ, `bash run-local.sh` from the project root starts the same
three processes without Docker. Logs go to `.local-logs/`. Open
`http://127.0.0.1:5173/`. The header shows **Live** when the backend is up.
