package io.agentic.sdlc.orchestrator.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentic.sdlc.orchestrator.audit.DecisionLog;
import io.agentic.sdlc.orchestrator.model.DecisionRecord;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import io.agentic.sdlc.orchestrator.model.GateResult;
import io.agentic.sdlc.orchestrator.model.PendingApproval;
import io.agentic.sdlc.orchestrator.model.RunMode;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.RunStatus;
import io.agentic.sdlc.orchestrator.model.Stage;
import io.agentic.sdlc.orchestrator.policy.GuardrailPack;
import io.agentic.sdlc.orchestrator.snapshot.SnapshotManager;
import io.agentic.sdlc.orchestrator.store.ApprovalStore;
import io.agentic.sdlc.orchestrator.store.RunStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GraphEngineTest {

  private static final Path POLICY = Path.of("..", "policy-pack", "guardrails.yaml");
  private static final Map<Stage, NodeAction> DEFAULTS = DefaultStageActions.all();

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

  private static void assertChain(List<DecisionRecord> records) {
    assertFalse(records.isEmpty());
    assertEquals(null, records.get(0).parentDecisionId());
    for (int i = 1; i < records.size(); i++) {
      assertEquals(records.get(i - 1).decisionId(), records.get(i).parentDecisionId(),
          "broken lineage at " + records.get(i));
    }
  }

  private static boolean hasDecision(List<DecisionRecord> audit, String stage, GateResult result) {
    return audit.stream().anyMatch(r -> r.stage().equals(stage) && r.gateResult() == result);
  }

  @Test
  void happyPathPausesAtReleaseGateThenCompletesAfterApprove() {
    GraphEngine engine = engine(Map.of());
    RunState state = engine.start("run-happy", "scenario-1", RunMode.GREENFIELD);

    assertEquals(RunStatus.WAITING_HITL, state.status());
    assertEquals(Stage.HITL_RELEASE_GATE.name(), state.currentStage());
    assertEquals(0, state.planVersion());
    PendingApproval pending = state.pendingApproval();
    assertNotNull(pending);
    assertEquals("run-happy-HITL_RELEASE_GATE-v0", pending.approvalId());
    assertEquals(0, pending.planVersion());
    assertEquals(GraphEngine.artifactHash(state.artifacts()), pending.artifactHash());
    assertTrue(pending.ruleId().contains("HITL-003-release-gate"), pending.ruleId());

    // WAITING_HITL checkpoint is persisted.
    assertEquals(state, new RunStore(runsDir).load("run-happy"));
    // Snapshot exists because write stages ran.
    assertTrue(new SnapshotManager(runsDir).hasSnapshot("run-happy"));

    List<DecisionRecord> before = audit("run-happy");
    assertChain(before);
    assertTrue(hasDecision(before, "HITL_RELEASE_GATE", GateResult.WAITING_HITL));
    for (Stage stage : List.of(Stage.INTAKE_NORMALIZE, Stage.DECOMPOSE, Stage.CODEBASE_REASON,
        Stage.POLICY_PREFLIGHT, Stage.SYNC_BARRIER, Stage.ARCHITECT, Stage.IMPL_API,
        Stage.IMPL_STORAGE, Stage.IMPL_ANALYTICS, Stage.IMPL_BARRIER, Stage.TEST_VERIFY,
        Stage.DOC_SYNC)) {
      assertTrue(hasDecision(before, stage.name(), GateResult.PASS), "no PASS for " + stage);
    }

    // A new engine instance resumes from the checkpoint.
    GraphEngine restarted = engine(Map.of());
    RunState done = restarted.approve("run-happy", pending.approvalId(), "alice");
    assertEquals(RunStatus.COMPLETED, done.status());
    assertEquals(Stage.FINALIZE.name(), done.currentStage());
    assertTrue(done.artifacts().containsKey("final/summary.json"));
    assertEquals(null, done.pendingApproval());
    assertTrue(new ApprovalStore(runsDir).isApproved("run-happy", pending.approvalId()));
    assertChain(audit("run-happy"));
    assertTrue(hasDecision(audit("run-happy"), "HITL_RELEASE_GATE", GateResult.PASS));
  }

  @Test
  void approveAndRejectValidateRunStatusAndGateId() {
    GraphEngine engine = engine(Map.of());
    RunState waiting = engine.start("run-errors", "scenario-1", RunMode.GREENFIELD);
    String gateId = waiting.pendingApproval().approvalId();

    assertThrows(ApprovalNotFoundException.class,
        () -> engine.approve("run-errors", "wrong-gate", "alice"));
    assertThrows(RunNotFoundException.class,
        () -> engine.approve("missing-run", gateId, "alice"));

    assertEquals(RunStatus.COMPLETED, engine.approve("run-errors", gateId, "alice").status());
    assertThrows(RunStateException.class, () -> engine.approve("run-errors", gateId, "alice"));
    assertThrows(RunStateException.class, () -> engine.reject("run-errors", gateId, "alice", "no"));
  }

  @Test
  void rejectRollsBackSnapshotAndRestoresServicesDir() throws IOException {
    Files.createDirectories(servicesDir);
    Path app = servicesDir.resolve("App.java");
    Files.writeString(app, "class App { /* original */ }", StandardCharsets.UTF_8);

    NodeAction defaultImpl = DEFAULTS.get(Stage.IMPL_API);
    NodeAction patchingImpl = ctx -> {
      Files.writeString(app, "class App { /* patched */ }", StandardCharsets.UTF_8);
      Files.writeString(servicesDir.resolve("extra.txt"), "added by patch", StandardCharsets.UTF_8);
      return defaultImpl.execute(ctx);
    };
    GraphEngine engine = engine(Map.of(Stage.IMPL_API, patchingImpl));
    RunState waiting = engine.start("run-reject", "scenario-1", RunMode.BROWNFIELD);
    assertEquals(RunStatus.WAITING_HITL, waiting.status());
    assertEquals("class App { /* patched */ }", Files.readString(app));
    assertTrue(Files.exists(servicesDir.resolve("extra.txt")));

    RunState rejected = engine.reject("run-reject", waiting.pendingApproval().approvalId(),
        "bob", "changes not allowed");
    assertEquals(RunStatus.ROLLED_BACK, rejected.status());
    assertEquals("class App { /* original */ }", Files.readString(app));
    assertFalse(Files.exists(servicesDir.resolve("extra.txt")));
    assertFalse(new ApprovalStore(runsDir).isApproved("run-reject",
        waiting.pendingApproval().approvalId()));

    List<DecisionRecord> log = audit("run-reject");
    assertChain(log);
    assertTrue(log.stream().anyMatch(r -> r.stage().equals("HITL_RELEASE_GATE")
        && r.gateResult() == GateResult.FAIL
        && r.policyViolations().stream().anyMatch(v -> v.startsWith("HITL_REJECTED")
            && v.contains("changes not allowed"))));
    assertTrue(log.stream().anyMatch(r -> r.stage().equals("ROLLBACK")
        && r.gateResult() == GateResult.PASS
        && r.policyViolations().stream().anyMatch(v -> v.startsWith("SNAPSHOT_RESTORED"))));
    ApprovalStore.ApprovalDecision decision = new ApprovalStore(runsDir)
        .find("run-reject", waiting.pendingApproval().approvalId()).orElseThrow();
    assertEquals("changes not allowed", decision.reason());
  }

  @Test
  void schemaFailureRetriesWithStrictTemplate() {
    AtomicInteger calls = new AtomicInteger();
    NodeAction delegate = DEFAULTS.get(Stage.CODEBASE_REASON);
    NodeAction flaky = ctx -> {
      int n = calls.incrementAndGet();
      if (n == 1) {
        assertFalse(ctx.strictMode());
        return NodeActionResult.fail(FailureKind.SCHEMA, "SCHEMA_VIOLATION: bad output");
      }
      assertTrue(ctx.strictMode(), "retry must use the stricter template");
      return delegate.execute(ctx);
    };
    GraphEngine engine = engine(Map.of(Stage.CODEBASE_REASON, flaky));
    RunState state = engine.start("run-retry", "scenario-1", RunMode.GREENFIELD);

    assertEquals(RunStatus.WAITING_HITL, state.status());
    assertEquals(2, calls.get());
    List<DecisionRecord> codebase = audit("run-retry").stream()
        .filter(r -> r.stage().equals(Stage.CODEBASE_REASON.name())).toList();
    assertEquals(2, codebase.size());
    assertEquals(GateResult.FAIL, codebase.get(0).gateResult());
    assertEquals(0, codebase.get(0).retryCount());
    assertEquals(GateResult.PASS, codebase.get(1).gateResult());
    assertEquals(1, codebase.get(1).retryCount());
  }

  @Test
  void transientFailuresExhaustRetriesAndStopRun() {
    AtomicInteger calls = new AtomicInteger();
    NodeAction broken = ctx -> {
      calls.incrementAndGet();
      return NodeActionResult.fail(FailureKind.TRANSIENT, "LLM timeout");
    };
    GraphEngine engine = engine(Map.of(Stage.CODEBASE_REASON, broken));
    RunState state = engine.start("run-exhausted", "scenario-1", RunMode.GREENFIELD);

    assertEquals(RunStatus.FAILED, state.status());
    assertEquals(3, calls.get(), "initial attempt plus maxRetries 2");
    List<DecisionRecord> failed = audit("run-exhausted").stream()
        .filter(r -> r.stage().equals(Stage.CODEBASE_REASON.name())).toList();
    assertEquals(3, failed.size());
    assertEquals(List.of(0, 1, 2), failed.stream().map(DecisionRecord::retryCount).toList());
    assertTrue(failed.stream().allMatch(r -> r.gateResult() == GateResult.FAIL));
    assertChain(audit("run-exhausted"));
  }
}
