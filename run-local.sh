#!/usr/bin/env bash
# Starts the whole app locally without Docker:
#   - URL shortener on http://127.0.0.1:8081 (H2 in memory, in-memory cache)
#   - Orchestrator API on http://127.0.0.1:8080
#   - Operator UI on http://127.0.0.1:5173
# Logs go to .local-logs/. Stop with Ctrl+C.
set -e

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LOGS="$ROOT/.local-logs"
mkdir -p "$LOGS"

if ! command -v java >/dev/null 2>&1; then
  export JAVA_HOME="${JAVA_HOME:-C:/Users/nites/tools/jdk/jdk-21.0.13.1+2}"
  export PATH="$JAVA_HOME/bin:$PATH"
fi
if ! command -v mvn >/dev/null 2>&1; then
  export PATH="/c/Users/nites/tools/maven/apache-maven-3.9.16/bin:$PATH"
fi

cleanup() {
  echo "Stopping services..."
  kill "$SVC_PID" "$ORCH_PID" "$UI_PID" 2>/dev/null || true
}
trap cleanup EXIT INT TERM

echo "Starting URL shortener on 8081..."
mvn -q -f "$ROOT/services/url-shortener/pom.xml" spring-boot:run \
  -Dspring-boot.run.arguments="--server.port=8081 --spring.datasource.url=jdbc:h2:mem:shortener;DB_CLOSE_DELAY=-1;MODE=PostgreSQL --spring.datasource.driver-class-name=org.h2.Driver --spring.datasource.username=sa --spring.datasource.password= --spring.jpa.hibernate.ddl-auto=create-drop --shortener.cache=memory --shortener.url.resolve-dns=false --management.health.redis.enabled=false --spring.data.redis.repositories.enabled=false" \
  > "$LOGS/shortener.log" 2>&1 &
SVC_PID=$!

echo "Starting orchestrator API on 8080..."
mvn -q -f "$ROOT/orchestrator-core/pom.xml" spring-boot:run \
  -Dspring-boot.run.arguments="--server.port=8080 --orchestrator.runs-dir=../runs --orchestrator.scenarios-dir=../scenarios --orchestrator.services-dir=../services/url-shortener --orchestrator.policy-file=../policy-pack/guardrails.yaml" \
  > "$LOGS/orchestrator.log" 2>&1 &
ORCH_PID=$!

echo "Starting operator UI on 5173..."
( cd "$ROOT/operator-ui" && [ -d node_modules ] || npm install --no-audit --no-fund )
( cd "$ROOT/operator-ui" && npm run dev -- --host 127.0.0.1 > "$LOGS/ui.log" 2>&1 ) &
UI_PID=$!

echo "Logs: $LOGS"
echo "UI:        http://127.0.0.1:5173/"
echo "Orch API:  http://127.0.0.1:8080/api/runs"
echo "Shortener: http://127.0.0.1:8081/actuator/health"
wait "$SVC_PID" "$ORCH_PID" "$UI_PID"
