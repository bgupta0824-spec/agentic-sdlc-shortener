package io.agentic.sdlc.orchestrator.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentic.sdlc.orchestrator.audit.DecisionLog;
import io.agentic.sdlc.orchestrator.model.DecisionRecord;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import io.agentic.sdlc.orchestrator.model.GateResult;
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

class GraphEngineEdgeCaseTest {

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
    return new GraphEngine(runsDir, servicesDir, GuardrailPack.load(POLICY), overrides, 2,
        "test-base");
  }

  private GraphEngine engine(Map<Stage, NodeAction> overrides, long branchTimeoutMs) {
    return new GraphEngine(runsDir, servicesDir, GuardrailPack.load(POLICY), overrides, 2,
        "test-base", branchTimeoutMs);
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

  @Test
  void duplicateApproveIsRejectedWithoutDoubleAdvanceOrArtifactRewrite() throws IOException {
    GraphEngine engine = engine(Map.of());
    RunState waiting = engine.start("run-dup", "scenario-1", RunMode.GREENFIELD);
    String gateId = waiting.pendingApproval().approvalId();

    RunState done = engine.approve("run-dup", gateId, "alice");
    assertEquals(RunStatus.COMPLETED, done.status());
    List<DecisionRecord> auditAfterFirst = audit("run-dup");
    int auditCount = auditAfterFirst.size();
    byte[] summaryBytes = new RunStore(runsDir).readArtifactBytes("run-dup",
        "final/summary.json");
    long approvalFiles = Files.list(runsDir.resolve("run-dup").resolve("approvals")).count();

    assertThrows(RunStateException.class, () -> engine.approve("run-dup", gateId, "alice"));
    assertThrows(RunStateException.class, () -> engine.reject("run-dup", gateId, "alice", "late"));

    assertEquals(auditCount, audit("run-dup").size(), "no duplicate decisions");
    assertEquals(new String(summaryBytes, StandardCharsets.UTF_8),
        new String(new RunStore(runsDir).readArtifactBytes("run-dup", "final/summary.json"),
            StandardCharsets.UTF_8));
    assertEquals(approvalFiles,
        Files.list(runsDir.resolve("run-dup").resolve("approvals")).count());
    assertEquals(RunStatus.COMPLETED, engine.getState("run-dup").status());
  }

  @Test
  void staleCheckpointApprovalIsInvalidatedAndStopsRun() {
    GraphEngine engine = engine(Map.of());
    RunState waiting = engine.start("run-stale", "scenario-1", RunMode.GREENFIELD);
    String gateId = waiting.pendingApproval().approvalId();

    // Simulate a re-plan that changed the diff while the old gate stayed saved.
    RunState shifted = new RunState(waiting.runId(), waiting.scenarioId(), waiting.mode(),
        waiting.currentStage(), waiting.planVersion() + 1, waiting.artifacts(),
        waiting.pendingApproval(), waiting.status());
    new RunStore(runsDir).save(shifted);

    assertThrows(StaleApprovalException.class, () -> engine.approve("run-stale", gateId, "alice"));
    RunState after = engine.getState("run-stale");
    assertEquals(RunStatus.FAILED, after.status());
    assertEquals(null, after.pendingApproval());
    assertTrue(audit("run-stale").stream().anyMatch(r -> r.stage().equals("HITL_STALE")
        && r.gateResult() == GateResult.FAIL
        && r.policyViolations().stream().anyMatch(v -> v.startsWith("STALE_HITL_APPROVAL"))));
    assertTrue(new ApprovalStore(runsDir).find("run-stale", gateId).isEmpty(),
        "stale approval must not be recorded");
  }

  @Test
  void staleArtifactHashAloneInvalidatesPendingGate() {
    GraphEngine engine = engine(Map.of());
    RunState waiting = engine.start("run-stale-hash", "scenario-1", RunMode.GREENFIELD);
    String gateId = waiting.pendingApproval().approvalId();

    // Same planVersion, but the diff (artifact set) changed under the gate.
    Map<String, String> changedArtifacts = new java.util.LinkedHashMap<>(waiting.artifacts());
    changedArtifacts.put("impl/changed.json", "b".repeat(64));
    RunState shifted = new RunState(waiting.runId(), waiting.scenarioId(), waiting.mode(),
        waiting.currentStage(), waiting.planVersion(), changedArtifacts,
        waiting.pendingApproval(), waiting.status());
    new RunStore(runsDir).save(shifted);

    assertThrows(StaleApprovalException.class,
        () -> engine.approve("run-stale-hash", gateId, "alice"));
    assertEquals(RunStatus.FAILED, engine.getState("run-stale-hash").status());
    assertTrue(audit("run-stale-hash").stream().anyMatch(r -> r.stage().equals("HITL_STALE")
        && r.policyViolations().stream().anyMatch(v -> v.contains("currentHash="))));
  }

  @Test
  void rollbackFailureGoesToSafeStopWithSnapshotPathInAudit() throws IOException {
    Files.createDirectories(servicesDir);
    Path app = servicesDir.resolve("App.java");
    Files.writeString(app, "class App { /* original */ }", StandardCharsets.UTF_8);

    NodeAction defaultImpl = DEFAULTS.get(Stage.IMPL_API);
    NodeAction corruptSnapshot = ctx -> {
      NodeActionResult result = defaultImpl.execute(ctx);
      Files.writeString(runsDir.resolve("run-safe-stop").resolve("snapshots")
          .resolve("manifest.json"), "{ broken", StandardCharsets.UTF_8);
      return result;
    };
    GraphEngine engine = engine(Map.of(Stage.IMPL_API, corruptSnapshot));
    RunState waiting = engine.start("run-safe-stop", "scenario-1", RunMode.BROWNFIELD);
    assertEquals(RunStatus.WAITING_HITL, waiting.status());

    RunState rejected = engine.reject("run-safe-stop", waiting.pendingApproval().approvalId(),
        "bob", "do not release");
    assertEquals(RunStatus.SAFE_STOP_MANUAL_INTERVENTION, rejected.status());
    List<DecisionRecord> log = audit("run-safe-stop");
    assertChain(log);
    DecisionRecord safeStop = log.get(log.size() - 1);
    assertEquals("ROLLBACK", safeStop.stage());
    assertEquals(GateResult.FAIL, safeStop.gateResult());
    assertTrue(safeStop.policyViolations().stream().anyMatch(v ->
        v.startsWith("SAFE_STOP_MANUAL_INTERVENTION snapshot=")
            && v.contains("run-safe-stop")), safeStop.policyViolations().toString());
  }

  @Test
  void hungBranchTimesOutAndCancelsJoin() {
    NodeAction hung = ctx -> {
      while (true) {
        try {
          Thread.sleep(50);
        } catch (InterruptedException ignored) {
          // Deliberately ignore interrupt to prove the join still returns.
        }
      }
    };
    GraphEngine engine = engine(Map.of(Stage.IMPL_ANALYTICS, hung), 250);
    long started = System.nanoTime();
    RunState state = engine.start("run-hung", "scenario-1", RunMode.BROWNFIELD);
    long elapsedMs = (System.nanoTime() - started) / 1_000_000;

    assertEquals(RunStatus.FAILED, state.status());
    assertTrue(elapsedMs < 5_000, "join must not wait forever, took " + elapsedMs + "ms");
    assertTrue(audit("run-hung").stream().anyMatch(r ->
        r.stage().equals("IMPL_BARRIER") && r.gateResult() == GateResult.FAIL
            && r.policyViolations().stream().anyMatch(v -> v.startsWith("BRANCH_TIMEOUT")
                && v.contains("IMPL_ANALYTICS"))));
  }

  @Test
  void partialBranchFailureDoesNotHalfCommitArtifactsAndSnapshotExists() throws IOException {
    Files.createDirectories(servicesDir);
    Files.writeString(servicesDir.resolve("App.java"), "class App {}", StandardCharsets.UTF_8);
    GraphEngine engine = engine(Map.of(Stage.IMPL_ANALYTICS, ctx ->
        NodeActionResult.fail(FailureKind.POLICY_BREACH, "INJECTED_BRANCH_FAILURE")));

    RunState state = engine.start("run-partial", "scenario-1", RunMode.BROWNFIELD);
    assertEquals(RunStatus.FAILED, state.status());
    assertFalse(state.artifacts().containsKey("impl/api.json"),
        "successful branch artifacts must not be committed when a sibling fails");
    assertFalse(state.artifacts().containsKey("impl/storage.json"));
    assertFalse(Files.exists(runsDir.resolve("run-partial").resolve("artifacts")
        .resolve("impl/api.json")));
    SnapshotManager snapshots = new SnapshotManager(runsDir);
    assertTrue(snapshots.hasSnapshot("run-partial"), "snapshot must exist before branch patches");
    snapshots.verify("run-partial");
  }

  @Test
  void crashMidRunResumesFromCheckpointAndKeepsAuditLineage() {
    AtomicInteger calls = new AtomicInteger();
    NodeAction crashing = ctx -> {
      if (calls.incrementAndGet() == 1) {
        throw new Error("simulated process kill during TEST_VERIFY");
      }
      return DEFAULTS.get(Stage.TEST_VERIFY).execute(ctx);
    };
    GraphEngine first = engine(Map.of(Stage.TEST_VERIFY, crashing));
    assertThrows(Error.class, () -> first.start("run-crash", "scenario-1", RunMode.GREENFIELD));

    RunState checkpoint = new RunStore(runsDir).load("run-crash");
    assertEquals(RunStatus.RUNNING, checkpoint.status());
    assertEquals(Stage.TEST_VERIFY.name(), checkpoint.currentStage());
    int auditAtCrash = audit("run-crash").size();

    // A new engine instance (restart) continues from the committed checkpoint.
    GraphEngine restarted = engine(Map.of());
    RunState resumed = restarted.resume("run-crash");
    assertEquals(RunStatus.WAITING_HITL, resumed.status());
    assertEquals(Stage.HITL_RELEASE_GATE.name(), resumed.currentStage());
    List<DecisionRecord> log = audit("run-crash");
    assertTrue(log.size() > auditAtCrash, "resume must append new decisions");
    assertChain(log);
    assertTrue(log.stream().anyMatch(r -> r.stage().equals(Stage.TEST_VERIFY.name())
        && r.gateResult() == GateResult.PASS));

    RunState done = restarted.approve("run-crash", resumed.pendingApproval().approvalId(),
        "release-manager");
    assertEquals(RunStatus.COMPLETED, done.status());
    assertChain(audit("run-crash"));
  }

  @Test
  void oversizedOutputTriggersBoundedRetryThenStops() {
    ObjectNode huge = JsonNodeFactory.instance.objectNode();
    huge.putArray("files");
    huge.put("blob", "x".repeat(GraphEngine.MAX_ARTIFACTS_BYTES + 1000));
    AtomicInteger calls = new AtomicInteger();
    NodeAction oversized = ctx -> {
      calls.incrementAndGet();
      return NodeActionResult.ok("analysis/codebase.json", huge);
    };
    GraphEngine engine = engine(Map.of(Stage.CODEBASE_REASON, oversized));
    RunState state = engine.start("run-overflow", "scenario-1", RunMode.GREENFIELD);

    assertEquals(RunStatus.FAILED, state.status());
    assertEquals(3, calls.get(), "initial attempt plus maxRetries 2");
    List<DecisionRecord> failures = audit("run-overflow").stream()
        .filter(r -> r.stage().equals(Stage.CODEBASE_REASON.name())).toList();
    assertEquals(3, failures.size());
    assertTrue(failures.stream().allMatch(r -> r.gateResult() == GateResult.FAIL
        && r.policyViolations().stream().anyMatch(v -> v.startsWith("CONTEXT_OVERFLOW"))));
    assertChain(audit("run-overflow"));
  }

  @Test
  void auditTimestampsAreUtcAndDurationsNonNegative() {
    GraphEngine engine = engine(Map.of());
    engine.start("run-clock", "scenario-1", RunMode.GREENFIELD);
    for (DecisionRecord record : audit("run-clock")) {
      assertNotNull(record.timestamp());
      assertTrue(record.durationMs() >= 0);
      assertTrue(record.timestamp().toString().endsWith("Z"), record.timestamp().toString());
    }
  }
}
