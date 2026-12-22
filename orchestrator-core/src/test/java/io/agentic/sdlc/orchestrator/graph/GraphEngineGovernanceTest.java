package io.agentic.sdlc.orchestrator.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.agentic.sdlc.orchestrator.audit.DecisionLog;
import io.agentic.sdlc.orchestrator.model.DecisionRecord;
import io.agentic.sdlc.orchestrator.model.GateResult;
import io.agentic.sdlc.orchestrator.model.RunMode;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.RunStatus;
import io.agentic.sdlc.orchestrator.model.Stage;
import io.agentic.sdlc.orchestrator.policy.GuardrailPack;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GraphEngineGovernanceTest {

  private static final Path POLICY = Path.of("..", "policy-pack", "guardrails.yaml");
  private static final Map<Stage, NodeAction> DEFAULTS = DefaultStageActions.all();
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @TempDir
  Path tempDir;
  private Path runsDir;
  private Path servicesDir;

  @BeforeEach
  void setUp() {
    runsDir = tempDir.resolve("runs");
    servicesDir = tempDir.resolve("services/url-shortener");
  }

  private GraphEngine engine(Map<Stage, NodeAction> overrides) {
    return new GraphEngine(runsDir, servicesDir, GuardrailPack.load(POLICY), overrides, 2, "test-base");
  }

  private List<DecisionRecord> audit(String runId) {
    return new DecisionLog(runsDir).readAll(runId);
  }

  private static JsonNode json(String text) {
    try {
      return MAPPER.readTree(text);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** Wraps the default action and adds extra artifacts. */
  private static NodeAction withExtras(Stage stage, Map<String, JsonNode> extras) {
    NodeAction delegate = DEFAULTS.get(stage);
    return ctx -> {
      NodeActionResult base = delegate.execute(ctx);
      Map<String, JsonNode> artifacts = new LinkedHashMap<>(base.artifacts());
      artifacts.putAll(extras);
      return NodeActionResult.ok(artifacts);
    };
  }

  @Test
  void guardrailBreachHaltsRunWithoutRetry() {
    NodeAction leaking = withExtras(Stage.IMPL_API, Map.of("impl/diff.json",
        json("{\"diff\": \"+ String key = \\\"AKIAIOSFODNN7EXAMPLE\\\";\"}")));
    RunState state = engine(Map.of(Stage.IMPL_API, leaking))
        .start("run-policy", "scenario-1", RunMode.GREENFIELD);

    assertEquals(RunStatus.FAILED, state.status());
    assertEquals(Stage.ARCHITECT.name(), state.currentStage());
    List<DecisionRecord> implDecisions = audit("run-policy").stream()
        .filter(r -> r.stage().equals(Stage.IMPL_API.name())).toList();
    assertEquals(1, implDecisions.size(), "policy breach must not retry");
    DecisionRecord failure = implDecisions.get(0);
    assertEquals(GateResult.FAIL, failure.gateResult());
    assertEquals(0, failure.retryCount());
    assertTrue(failure.policyViolations().stream()
        .anyMatch(v -> v.contains("SEC-003-no-hardcoded-secrets")), failure.policyViolations().toString());
  }

  @Test
  void barrierDetectsArtifactConflictBetweenBranches() {
    NodeAction api = withExtras(Stage.IMPL_API, Map.of(
        "impl/shared.json", JsonNodeFactory.instance.objectNode().put("v", 1)));
    NodeAction storage = withExtras(Stage.IMPL_STORAGE, Map.of(
        "impl/shared.json", JsonNodeFactory.instance.objectNode().put("v", 2)));
    RunState state = engine(Map.of(Stage.IMPL_API, api, Stage.IMPL_STORAGE, storage))
        .start("run-conflict", "scenario-1", RunMode.GREENFIELD);

    assertEquals(RunStatus.FAILED, state.status());
    assertTrue(audit("run-conflict").stream().anyMatch(r ->
        r.stage().equals(Stage.IMPL_BARRIER.name())
            && r.gateResult() == GateResult.FAIL
            && r.policyViolations().contains("ARTIFACT_CONFLICT: impl/shared.json")),
        audit("run-conflict").toString());
  }

  @Test
  void parallelBranchesRunConcurrentlyOnVirtualThreads() {
    CyclicBarrier bothRunning = new CyclicBarrier(2);
    NodeAction codebase = ctx -> {
      bothRunning.await(5, TimeUnit.SECONDS);
      return DEFAULTS.get(Stage.CODEBASE_REASON).execute(ctx);
    };
    NodeAction policy = ctx -> {
      bothRunning.await(5, TimeUnit.SECONDS);
      return DEFAULTS.get(Stage.POLICY_PREFLIGHT).execute(ctx);
    };
    RunState state = engine(Map.of(Stage.CODEBASE_REASON, codebase, Stage.POLICY_PREFLIGHT, policy))
        .start("run-parallel", "scenario-1", RunMode.GREENFIELD);

    assertEquals(RunStatus.WAITING_HITL, state.status());
    assertTrue(audit("run-parallel").stream().anyMatch(r ->
        r.stage().equals(Stage.CODEBASE_REASON.name()) && r.gateResult() == GateResult.PASS));
    assertTrue(audit("run-parallel").stream().anyMatch(r ->
        r.stage().equals(Stage.POLICY_PREFLIGHT.name()) && r.gateResult() == GateResult.PASS));
  }

  @Test
  void migrationChangeAddsHitlRulesToReleaseGateApproval() {
    NodeAction storage = withExtras(Stage.IMPL_STORAGE, Map.of("impl/changes.json", json("""
        {"changes": [{"path": "db/migrations/V1__init.sql",
                      "content": "CREATE TABLE links (id bigint primary key);"}]}
        """)));
    GraphEngine engine = engine(Map.of(Stage.IMPL_STORAGE, storage));
    RunState first = engine.start("run-migration", "scenario-1", RunMode.BROWNFIELD);

    // The migration change pauses the run at the barrier right after the branch.
    assertEquals(RunStatus.WAITING_HITL, first.status());
    assertEquals(Stage.IMPL_BARRIER.name(), first.currentStage());
    assertTrue(first.pendingApproval().ruleId().contains("HITL-001-db-schema-migration"),
        first.pendingApproval().ruleId());

    RunState second = engine.approve("run-migration", first.pendingApproval().approvalId(), "db-owner");
    // The release gate still needs its own approval.
    assertEquals(RunStatus.WAITING_HITL, second.status());
    assertEquals(Stage.HITL_RELEASE_GATE.name(), second.currentStage());
    assertTrue(second.pendingApproval().ruleId().contains("HITL-003-release-gate"),
        second.pendingApproval().ruleId());

    RunState done = engine.approve("run-migration", second.pendingApproval().approvalId(),
        "release-manager");
    assertEquals(RunStatus.COMPLETED, done.status());
  }
}
