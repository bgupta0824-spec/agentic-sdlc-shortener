package io.agentic.sdlc.orchestrator.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentic.sdlc.orchestrator.audit.DecisionLog;
import io.agentic.sdlc.orchestrator.model.DecisionRecord;
import io.agentic.sdlc.orchestrator.model.GateResult;
import io.agentic.sdlc.orchestrator.model.RunMode;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.RunStatus;
import io.agentic.sdlc.orchestrator.model.Stage;
import io.agentic.sdlc.orchestrator.policy.GuardrailPack;
import io.agentic.sdlc.orchestrator.store.RunStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GraphEngineReplanTest {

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

  private static void assertChain(List<DecisionRecord> records) {
    assertFalse(records.isEmpty());
    assertEquals(null, records.get(0).parentDecisionId());
    for (int i = 1; i < records.size(); i++) {
      assertEquals(records.get(i - 1).decisionId(), records.get(i).parentDecisionId(),
          "broken lineage at " + records.get(i));
    }
  }

  @Test
  void testVerifyContractFailureReplansToArchitect() throws Exception {
    NodeAction architect = ctx -> {
      if (ctx.state().planVersion() == 0) {
        return NodeActionResult.ok("design/architecture.json", json(
            "{\"components\":[\"api\"],\"contracts\":{\"redirectValidation\":false}}"));
      }
      return DEFAULTS.get(Stage.ARCHITECT).execute(ctx);
    };
    GraphEngine engine = engine(Map.of(Stage.ARCHITECT, architect));
    RunState state = engine.start("run-replan-test", "scenario-1", RunMode.GREENFIELD);

    assertEquals(RunStatus.WAITING_HITL, state.status());
    assertEquals(1, state.planVersion());
    assertEquals(Stage.HITL_RELEASE_GATE.name(), state.currentStage());

    List<DecisionRecord> log = audit("run-replan-test");
    assertChain(log);
    int replanIndex = -1;
    for (int i = 0; i < log.size(); i++) {
      if (log.get(i).stage().equals("REPLAN")) {
        replanIndex = i;
        break;
      }
    }
    assertTrue(replanIndex > 0, "audit must contain a REPLAN decision: " + log);
    DecisionRecord replan = log.get(replanIndex);
    assertEquals(log.get(replanIndex - 1).decisionId(), replan.parentDecisionId());
    assertTrue(replan.policyViolations().stream()
        .anyMatch(v -> v.startsWith("CONTRACT_INVALIDATED@TEST_VERIFY")), replan.policyViolations().toString());
    assertTrue(replan.policyViolations().stream()
        .anyMatch(v -> v.contains("MISSING_REDIRECT_VALIDATION")), replan.policyViolations().toString());

    List<DecisionRecord> testVerify = log.stream()
        .filter(r -> r.stage().equals(Stage.TEST_VERIFY.name())).toList();
    assertEquals(2, testVerify.size(), "one failure before replan, one pass after");
    assertEquals(GateResult.FAIL, testVerify.get(0).gateResult());
    assertEquals(0, testVerify.get(0).retryCount(), "contract failure must replan, not retry");
    assertEquals(GateResult.PASS, testVerify.get(1).gateResult());
    long architectPasses = log.stream().filter(r -> r.stage().equals(Stage.ARCHITECT.name())
        && r.gateResult() == GateResult.PASS).count();
    assertEquals(2, architectPasses, "ARCHITECT must run for planVersion 0 and 1");

    RunState done = engine.approve("run-replan-test", state.pendingApproval().approvalId(), "alice");
    assertEquals(RunStatus.COMPLETED, done.status());
    String summary = new String(
        new RunStore(runsDir).readArtifactBytes("run-replan-test", "final/summary.json"),
        StandardCharsets.UTF_8);
    assertTrue(summary.contains("\"planVersion\" : 1"), summary);
  }

  @Test
  void policyPreflightContractFailureReplansToDecompose() {
    NodeAction decompose = ctx -> {
      if (ctx.state().planVersion() == 0) {
        return NodeActionResult.ok("plan/decomposition.json", json(
            "{\"tasks\":[\"design\"],\"contracts\":{}}"));
      }
      return DEFAULTS.get(Stage.DECOMPOSE).execute(ctx);
    };
    GraphEngine engine = engine(Map.of(Stage.DECOMPOSE, decompose));
    RunState state = engine.start("run-replan-policy", "scenario-1", RunMode.GREENFIELD);

    assertEquals(RunStatus.WAITING_HITL, state.status());
    assertEquals(1, state.planVersion());
    assertEquals(Stage.HITL_RELEASE_GATE.name(), state.currentStage());

    List<DecisionRecord> log = audit("run-replan-policy");
    assertChain(log);
    DecisionRecord replan = log.stream().filter(r -> r.stage().equals("REPLAN")).findFirst().orElseThrow();
    assertTrue(replan.policyViolations().stream()
        .anyMatch(v -> v.startsWith("CONTRACT_INVALIDATED@POLICY_PREFLIGHT")), replan.policyViolations().toString());
    long decomposePasses = log.stream().filter(r -> r.stage().equals(Stage.DECOMPOSE.name())
        && r.gateResult() == GateResult.PASS).count();
    assertEquals(2, decomposePasses, "DECOMPOSE must run for planVersion 0 and 1");

    RunState done = engine.approve("run-replan-policy", state.pendingApproval().approvalId(), "alice");
    assertEquals(RunStatus.COMPLETED, done.status());
  }
}
