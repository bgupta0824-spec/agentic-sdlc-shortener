package io.agentic.sdlc.orchestrator.graph;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentic.sdlc.orchestrator.audit.DecisionLog;
import io.agentic.sdlc.orchestrator.model.DecisionRecord;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import io.agentic.sdlc.orchestrator.model.GateResult;
import io.agentic.sdlc.orchestrator.model.PendingApproval;
import io.agentic.sdlc.orchestrator.model.RunMode;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.RunStatus;
import io.agentic.sdlc.orchestrator.model.Stage;
import io.agentic.sdlc.orchestrator.policy.GuardrailEvaluator;
import io.agentic.sdlc.orchestrator.policy.GuardrailPack;
import io.agentic.sdlc.orchestrator.snapshot.SnapshotManager;
import io.agentic.sdlc.orchestrator.store.ApprovalStore;
import io.agentic.sdlc.orchestrator.store.RunStore;
import io.agentic.sdlc.orchestrator.util.Hashing;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Explicit orchestration state machine.
 *
 * <pre>
 * INTAKE_NORMALIZE -> DECOMPOSE -> (CODEBASE_REASON || POLICY_PREFLIGHT -> SYNC_BARRIER)
 *   -> ARCHITECT -> (IMPL_API || IMPL_STORAGE || IMPL_ANALYTICS -> IMPL_BARRIER)
 *   -> TEST_VERIFY -> DOC_SYNC -> HITL_RELEASE_GATE -> FINALIZE
 * </pre>
 */
public final class GraphEngine {

  private static final Set<Stage> WRITE_STAGES =
      EnumSet.of(Stage.IMPL_API, Stage.IMPL_STORAGE, Stage.IMPL_ANALYTICS);

  private enum NodeStatus { SUCCESS, FAILURE, PAUSED }

  private record NodeRun(NodeStatus status, Stage stage, FailureKind failureKind,
                         List<String> violations, Map<String, JsonNode> artifacts,
                         RunState state) {
    static NodeRun success(Stage stage, Map<String, JsonNode> artifacts) {
      return new NodeRun(NodeStatus.SUCCESS, stage, null, List.of(),
          Map.copyOf(artifacts), null);
    }

    static NodeRun failure(Stage stage, FailureKind kind, List<String> violations) {
      return new NodeRun(NodeStatus.FAILURE, stage, kind, List.copyOf(violations),
          Map.of(), null);
    }

    static NodeRun paused(Stage stage, RunState state) {
      return new NodeRun(NodeStatus.PAUSED, stage, null, List.of(), Map.of(), state);
    }
  }

  /** Largest allowed set of artifacts produced by one stage (context overflow guard). */
  public static final int MAX_ARTIFACTS_PER_STAGE = 32;
  /** Largest allowed serialized bytes for all artifacts of one stage. */
  public static final int MAX_ARTIFACTS_BYTES = 1_048_576;
  /** Default per-branch timeout; can be lowered with -Dorchestrator.branch-timeout-ms=N. */
  public static final long DEFAULT_BRANCH_TIMEOUT_MS =
      Long.getLong("orchestrator.branch-timeout-ms", 30_000L);

  private final Path servicesDir;
  private final String baseCommit;
  private final int maxPlanVersion;
  private final long branchTimeoutMillis;
  private final RunStore store;
  private final DecisionLog decisionLog;
  private final SnapshotManager snapshotManager;
  private final ApprovalStore approvalStore;
  private final GuardrailPack guardrails;
  private final GuardrailEvaluator guardrailEvaluator;
  private final StageContracts contracts;
  private final GateEvaluator gateEvaluator;
  private final Map<Stage, NodeAction> actions;

  public GraphEngine(Path runsDir, Path servicesDir, Path policyFile) {
    this(runsDir, servicesDir, GuardrailPack.load(policyFile), Map.of(), 2, "HEAD");
  }

  /** Engine with stage action overrides and a policy file path. */
  public GraphEngine(Path runsDir, Path servicesDir, Path policyFile,
      Map<Stage, NodeAction> overrides, int maxPlanVersion, String baseCommit) {
    this(runsDir, servicesDir, GuardrailPack.load(policyFile), overrides, maxPlanVersion, baseCommit);
  }

  public GraphEngine(Path runsDir, Path servicesDir, GuardrailPack guardrails,
      Map<Stage, NodeAction> overrides, int maxPlanVersion, String baseCommit) {
    this(runsDir, servicesDir, guardrails, overrides, maxPlanVersion, baseCommit,
        DEFAULT_BRANCH_TIMEOUT_MS);
  }

  /** Engine with an explicit per-branch timeout for join/fallback tests. */
  public GraphEngine(Path runsDir, Path servicesDir, GuardrailPack guardrails,
      Map<Stage, NodeAction> overrides, int maxPlanVersion, String baseCommit,
      long branchTimeoutMillis) {
    if (branchTimeoutMillis <= 0) {
      throw new IllegalArgumentException("branchTimeoutMillis must be > 0");
    }
    this.servicesDir = Objects.requireNonNull(servicesDir, "servicesDir must not be null");
    this.baseCommit = Objects.requireNonNull(baseCommit, "baseCommit must not be null");
    this.maxPlanVersion = maxPlanVersion;
    this.branchTimeoutMillis = branchTimeoutMillis;
    this.guardrails = Objects.requireNonNull(guardrails, "guardrails must not be null");
    this.store = new RunStore(runsDir);
    this.decisionLog = new DecisionLog(runsDir);
    this.snapshotManager = new SnapshotManager(runsDir);
    this.approvalStore = new ApprovalStore(runsDir);
    this.guardrailEvaluator = new GuardrailEvaluator(guardrails);
    this.contracts = new StageContracts();
    this.gateEvaluator = new GateEvaluator(store, contracts, guardrailEvaluator);
    Map<Stage, NodeAction> merged = new EnumMap<>(Stage.class);
    merged.putAll(DefaultStageActions.all());
    merged.putAll(overrides);
    this.actions = Collections.unmodifiableMap(merged);
  }

  /** Starts a new run and drives it until it completes, pauses for HITL, or stops. */
  public RunState start(String runId, String scenarioId, RunMode mode) {
    Objects.requireNonNull(mode, "mode must not be null");
    if (store.exists(runId)) {
      throw new IllegalArgumentException("Run already exists: " + runId);
    }
    RunState state = RunState.start(runId, scenarioId, mode, Stage.INTAKE_NORMALIZE.name());
    store.save(state);
    return drive(state);
  }

  public RunState getState(String runId) {
    return store.load(runId);
  }

  /**
   * Resumes a run from its last committed checkpoint after a crash. A running
   * run continues from its saved currentStage; waiting and terminal runs return
   * their saved state unchanged. Audit lineage stays linked via parentDecisionId.
   */
  public RunState resume(String runId) {
    RunState state = store.load(runId);
    if (state.status() == RunStatus.RUNNING) {
      return drive(state);
    }
    return state;
  }

  /** All saved runs, sorted by run id. */
  public java.util.List<RunState> listRuns() {
    return store.listRunIds().stream().map(store::load).toList();
  }

  /** Append-only decision log for a run. Throws RunNotFoundException for unknown runs. */
  public java.util.List<DecisionRecord> audit(String runId) {
    store.load(runId);
    return decisionLog.readAll(runId);
  }

  /** Approves the pending HITL gate and resumes the run. */
  public RunState approve(String runId, String gateId, String approver) {
    RunState state = store.load(runId);
    PendingApproval pending = requirePending(state, gateId);
    String who = approver == null || approver.isBlank() ? "operator" : approver;
    approvalStore.recordDecision(runId, pending, ApprovalStore.APPROVED, who, null);
    RunState resumed = state.resolveApproval();
    store.save(resumed);
    return drive(resumed);
  }

  /** Rejects the pending HITL gate, rolls back to the snapshot when one exists, and stops. */
  public RunState reject(String runId, String gateId, String approver, String reason) {
    RunState state = store.load(runId);
    PendingApproval pending = requirePending(state, gateId);
    String who = approver == null || approver.isBlank() ? "operator" : approver;
    approvalStore.recordDecision(runId, pending, ApprovalStore.REJECTED, who, reason);
    RunState cleared = state.resolveApproval();
    String rejectionReason = reason == null || reason.isBlank() ? "none" : reason.strip();
    recordDecision(runId, pending.stage(), GateResult.FAIL,
        List.of("HITL_REJECTED: " + pending.ruleId() + " | reason=" + rejectionReason), 0, 0);
    boolean rolledBack = false;
    boolean rollbackFailed = false;
    if (snapshotManager.hasSnapshot(runId)) {
      try {
        snapshotManager.rollback(runId, servicesDir);
        rolledBack = true;
        recordDecision(runId, "ROLLBACK", GateResult.PASS,
            List.of("SNAPSHOT_RESTORED: " + snapshotManager.snapshotDir(runId)), 0, 0);
      } catch (RuntimeException e) {
        rollbackFailed = true;
        recordDecision(runId, "ROLLBACK", GateResult.FAIL,
            List.of("SAFE_STOP_MANUAL_INTERVENTION snapshot=" + snapshotManager.snapshotDir(runId)
                + " error=" + e.getMessage()), 0, 0);
      }
    }
    RunStatus finalStatus;
    if (rollbackFailed) {
      finalStatus = RunStatus.SAFE_STOP_MANUAL_INTERVENTION;
    } else if (rolledBack) {
      finalStatus = RunStatus.ROLLED_BACK;
    } else {
      finalStatus = RunStatus.FAILED;
    }
    RunState result = cleared.withStatus(finalStatus);
    store.save(result);
    return result;
  }

  // --- driver -------------------------------------------------------------

  private RunState drive(RunState state) {
    while (state.status() == RunStatus.RUNNING) {
      Stage stage = Stage.valueOf(state.currentStage());
      state = switch (stage) {
        case INTAKE_NORMALIZE -> runLinear(state, stage, Stage.DECOMPOSE, null);
        case DECOMPOSE -> runForkStart(state, stage,
            List.of(Stage.CODEBASE_REASON, Stage.POLICY_PREFLIGHT),
            Stage.SYNC_BARRIER, Stage.DECOMPOSE);
        case SYNC_BARRIER -> runLinear(state, stage, Stage.ARCHITECT, null);
        case ARCHITECT -> runForkStart(state, stage,
            List.of(Stage.IMPL_API, Stage.IMPL_STORAGE, Stage.IMPL_ANALYTICS),
            Stage.IMPL_BARRIER, Stage.ARCHITECT);
        case IMPL_BARRIER -> runLinear(state, stage, Stage.TEST_VERIFY, null);
        case TEST_VERIFY -> runLinear(state, stage, Stage.DOC_SYNC, Stage.ARCHITECT);
        case DOC_SYNC -> runLinear(state, stage, Stage.HITL_RELEASE_GATE, null);
        case HITL_RELEASE_GATE -> runLinear(state, stage, Stage.FINALIZE, null);
        case FINALIZE -> runLinear(state, stage, null, null);
        case CODEBASE_REASON, POLICY_PREFLIGHT, IMPL_API, IMPL_STORAGE, IMPL_ANALYTICS ->
            throw new IllegalStateException("Branch stage cannot be driven directly: " + stage);
      };
    }
    return state;
  }

  private RunState runLinear(RunState state, Stage stage, Stage next, Stage replanTarget) {
    NodeRun run = runNode(state, stage);
    if (run.status() == NodeStatus.PAUSED) {
      return run.state();
    }
    if (run.status() == NodeStatus.SUCCESS) {
      RunState committed = commitArtifacts(state, run.artifacts());
      RunState nextState = next == null
          ? committed.withStatus(RunStatus.COMPLETED)
          : committed.withStage(next.name());
      store.save(nextState);
      return nextState;
    }
    if (run.failureKind() == FailureKind.CONTRACT_INVALIDATED && replanTarget != null
        && state.planVersion() < maxPlanVersion) {
      return replan(state, stage, replanTarget, run.violations());
    }
    RunState failed = state.withStatus(RunStatus.FAILED);
    store.save(failed);
    return failed;
  }

  private RunState runForkStart(RunState state, Stage stage, List<Stage> branches,
      Stage barrier, Stage replanTarget) {
    NodeRun own = runNode(state, stage);
    if (own.status() == NodeStatus.PAUSED) {
      return own.state();
    }
    if (own.status() == NodeStatus.FAILURE) {
      if (own.failureKind() == FailureKind.CONTRACT_INVALIDATED
          && state.planVersion() < maxPlanVersion) {
        return replan(state, stage, replanTarget, own.violations());
      }
      RunState failed = state.withStatus(RunStatus.FAILED);
      store.save(failed);
      return failed;
    }
    RunState committed = commitArtifacts(state, own.artifacts());
    store.save(committed);
    return runBranches(committed, branches, barrier, replanTarget);
  }

  private RunState runBranches(RunState state, List<Stage> branches, Stage barrierStage,
      Stage replanTarget) {
    List<NodeRun> runs = new ArrayList<>();
    ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    Map<Stage, Future<NodeRun>> futures = new LinkedHashMap<>();
    try {
      for (Stage branch : branches) {
        futures.put(branch, executor.submit(() -> runNode(state, branch)));
      }
      long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(branchTimeoutMillis);
      long deadline = System.nanoTime() + timeoutNanos;
      for (Map.Entry<Stage, Future<NodeRun>> entry : futures.entrySet()) {
        long remaining = deadline - System.nanoTime();
        try {
          runs.add(entry.getValue().get(Math.max(1L, remaining), TimeUnit.NANOSECONDS));
        } catch (TimeoutException e) {
          futures.values().forEach(f -> f.cancel(true));
          recordDecision(state.runId(), barrierStage.name(), GateResult.FAIL,
              List.of("BRANCH_TIMEOUT: " + entry.getKey() + " after " + branchTimeoutMillis
                  + "ms; other branches cancelled"), 0, 0);
          RunState failed = state.withStatus(RunStatus.FAILED);
          store.save(failed);
          return failed;
        } catch (InterruptedException e) {
          futures.values().forEach(f -> f.cancel(true));
          Thread.currentThread().interrupt();
          throw new IllegalStateException("Interrupted while waiting for a branch", e);
        } catch (ExecutionException e) {
          futures.values().forEach(f -> f.cancel(true));
          throw new IllegalStateException("Branch failed unexpectedly", e.getCause());
        }
      }
    } finally {
      executor.shutdownNow();
    }
    for (NodeRun run : runs) {
      if (run.status() == NodeStatus.PAUSED) {
        return run.state();
      }
    }
    NodeRun contractFailure = null;
    boolean policyFailure = false;
    for (NodeRun run : runs) {
      if (run.status() == NodeStatus.FAILURE) {
        if (run.failureKind() == FailureKind.CONTRACT_INVALIDATED && contractFailure == null) {
          contractFailure = run;
        }
        if (run.failureKind() == FailureKind.POLICY_BREACH) {
          policyFailure = true;
        }
      }
    }
    if (contractFailure != null && state.planVersion() < maxPlanVersion) {
      return replan(state, contractFailure.stage(), replanTarget, contractFailure.violations());
    }
    if (contractFailure != null || policyFailure) {
      RunState failed = state.withStatus(RunStatus.FAILED);
      store.save(failed);
      return failed;
    }
    Map<String, JsonNode> merged = new LinkedHashMap<>();
    Map<String, String> digests = new LinkedHashMap<>();
    List<String> conflicts = new ArrayList<>();
    for (NodeRun run : runs) {
      for (Map.Entry<String, JsonNode> e : run.artifacts().entrySet()) {
        String path = e.getKey();
        JsonNode node = e.getValue();
        String digest = store.digestOf(node);
        if (merged.containsKey(path)) {
          if (!digests.get(path).equals(digest)) {
            conflicts.add("ARTIFACT_CONFLICT: " + path);
          }
        } else {
          merged.put(path, node);
          digests.put(path, digest);
        }
      }
    }
    if (!conflicts.isEmpty()) {
      recordDecision(state.runId(), barrierStage.name(), GateResult.FAIL, conflicts, 0, 0);
      RunState failed = state.withStatus(RunStatus.FAILED);
      store.save(failed);
      return failed;
    }
    RunState committed = state;
    for (Map.Entry<String, JsonNode> e : merged.entrySet()) {
      String digest = store.saveArtifact(state.runId(), e.getKey(), e.getValue());
      committed = committed.withArtifact(e.getKey(), digest);
    }
    RunState next = committed.withStage(barrierStage.name());
    store.save(next);
    return next;
  }

  // --- node execution -----------------------------------------------------

  private NodeRun runNode(RunState state, Stage stage) {
    if (WRITE_STAGES.contains(stage)) {
      try {
        ensureSnapshot(state.runId());
      } catch (RuntimeException e) {
        String msg = "OPS-002-rollback-snapshot-required: " + e.getMessage();
        recordDecision(state.runId(), stage.name(), GateResult.FAIL, List.of(msg), 0, 0);
        return NodeRun.failure(stage, FailureKind.POLICY_BREACH, List.of(msg));
      }
    }

    Map<String, JsonNode> currentInputs = gateEvaluator.loadInputs(state);
    List<GuardrailEvaluator.ApprovalRequirement> approvals =
        guardrailEvaluator.requiredApprovals(stage, currentInputs).stream()
            .filter(r -> !approvalStore.isRuleApproved(state.runId(), r.ruleId()))
            .toList();
    if (!approvals.isEmpty()) {
      String gateId = approvalGateId(state.runId(), stage, state.planVersion());
      if (!approvalStore.isApproved(state.runId(), gateId)) {
        List<String> ruleIds = approvals.stream()
            .map(GuardrailEvaluator.ApprovalRequirement::ruleId).toList();
        String reason = approvals.stream()
            .map(GuardrailEvaluator.ApprovalRequirement::message)
            .distinct().collect(Collectors.joining(" | "));
        PendingApproval pending = new PendingApproval(gateId, String.join(",", ruleIds),
            stage.name(), reason, Instant.now(), state.planVersion(),
            artifactHash(state.artifacts()));
        RunState waiting = state.withStage(stage.name()).waitForApproval(pending);
        store.save(waiting);
        recordDecision(state.runId(), stage.name(), GateResult.WAITING_HITL, ruleIds, 0, 0);
        return NodeRun.paused(stage, waiting);
      }
    }

    int maxRetries = guardrails.maxRetries();
    FailureKind finalKind = FailureKind.TRANSIENT;
    List<String> finalViolations = List.of();
    for (int attempt = 0; attempt <= maxRetries; attempt++) {
      boolean strict = attempt > 0;
      long started = System.nanoTime();
      GateVerdict verdict;
      Map<String, JsonNode> produced = Map.of();
      GateEvaluator.EntryCheck entry = gateEvaluator.checkEntry(state, stage, strict);
      if (!entry.verdict().passed()) {
        verdict = entry.verdict();
      } else {
        NodeActionResult result;
        try {
          result = actions.get(stage).execute(new ActionContext(state, stage, attempt, strict,
              entry.inputs(), List.of()));
        } catch (Exception e) {
          result = NodeActionResult.fail(FailureKind.TRANSIENT, "ACTION_ERROR: " + e);
        }
        if (!result.success()) {
          verdict = GateVerdict.fail(result.failureKind(), result.violations());
        } else {
          produced = result.artifacts();
          List<String> limitViolations = outputLimitViolations(produced);
          verdict = limitViolations.isEmpty()
              ? gateEvaluator.checkExit(state, stage, produced, strict)
              : GateVerdict.fail(FailureKind.SCHEMA, limitViolations);
        }
      }
      long durationMs = Math.max(0, (System.nanoTime() - started) / 1_000_000);
      if (verdict.passed()) {
        recordDecision(state.runId(), stage.name(), GateResult.PASS, List.of(), attempt,
            durationMs);
        return NodeRun.success(stage, produced);
      }
      recordDecision(state.runId(), stage.name(), GateResult.FAIL, verdict.violations(), attempt,
          durationMs);
      finalKind = verdict.failureKind();
      finalViolations = verdict.violations();
      if (finalKind == FailureKind.CONTRACT_INVALIDATED
          || finalKind == FailureKind.POLICY_BREACH) {
        break;
      }
    }
    return NodeRun.failure(stage, finalKind, finalViolations);
  }

  private synchronized void ensureSnapshot(String runId) {
    if (snapshotManager.hasSnapshot(runId)) {
      return;
    }
    snapshotManager.takeSnapshot(runId, servicesDir, baseCommit);
  }

  private RunState replan(RunState state, Stage failingStage, Stage target,
      List<String> violations) {
    int newVersion = state.planVersion() + 1;
    Set<String> keep = new LinkedHashSet<>(contracts.artifactsBefore(target));
    Map<String, String> remaining = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : state.artifacts().entrySet()) {
      if (keep.contains(e.getKey())) {
        remaining.put(e.getKey(), e.getValue());
      } else {
        store.deleteArtifact(state.runId(), e.getKey());
      }
    }
    RunState replanned = state.withArtifacts(remaining).withPlanVersion(newVersion)
        .withStage(target.name());
    store.save(replanned);
    List<String> details = new ArrayList<>();
    details.add("CONTRACT_INVALIDATED@" + failingStage + " -> REPLAN to " + target
        + " (planVersion " + newVersion + ")");
    details.addAll(violations);
    recordDecision(state.runId(), "REPLAN", GateResult.FAIL, details, 0, 0);
    return replanned;
  }

  private RunState commitArtifacts(RunState state, Map<String, JsonNode> artifacts) {
    RunState next = state;
    for (Map.Entry<String, JsonNode> e : artifacts.entrySet()) {
      String digest = store.saveArtifact(state.runId(), e.getKey(), e.getValue());
      next = next.withArtifact(e.getKey(), digest);
    }
    return next;
  }

  private synchronized String recordDecision(String runId, String stage, GateResult result,
      List<String> violations, int retryCount, long durationMs) {
    List<DecisionRecord> all = decisionLog.readAll(runId);
    String parent = all.isEmpty() ? null : all.get(all.size() - 1).decisionId();
    String id = runId + "-d" + (all.size() + 1);
    DecisionRecord record = new DecisionRecord(id, parent, stage, result, violations,
        Math.min(retryCount, DecisionRecord.MAX_RETRIES), durationMs, Instant.now());
    decisionLog.append(runId, record);
    return id;
  }

  private static List<String> outputLimitViolations(Map<String, JsonNode> produced) {
    List<String> violations = new ArrayList<>();
    if (produced.size() > MAX_ARTIFACTS_PER_STAGE) {
      violations.add("CONTEXT_OVERFLOW: " + produced.size()
          + " artifacts exceed limit " + MAX_ARTIFACTS_PER_STAGE);
    }
    long bytes = 0;
    try {
      for (Map.Entry<String, JsonNode> e : produced.entrySet()) {
        bytes += com.fasterxml.jackson.databind.json.JsonMapper.builder().build()
            .writeValueAsBytes(e.getValue()).length;
      }
    } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
      violations.add("OUTPUT_NOT_SERIALIZABLE: " + ex.getMessage());
    }
    if (bytes > MAX_ARTIFACTS_BYTES) {
      violations.add("CONTEXT_OVERFLOW: output is " + bytes + " bytes (limit "
          + MAX_ARTIFACTS_BYTES + ")");
    }
    return violations;
  }

  /** SHA-256 over the sorted (path, digest) pairs of a run state. */
  public static String artifactHash(Map<String, String> artifacts) {
    StringBuilder canonical = new StringBuilder();
    artifacts.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(e -> canonical.append(e.getKey()).append('\0')
            .append(e.getValue()).append('\n'));
    return Hashing.sha256Hex(canonical.toString().getBytes(StandardCharsets.UTF_8));
  }

  private PendingApproval requirePending(RunState state, String gateId) {
    if (state.status() != RunStatus.WAITING_HITL || state.pendingApproval() == null) {
      throw new RunStateException("Run " + state.runId()
          + " is not waiting for approval (status " + state.status() + ")");
    }
    PendingApproval pending = state.pendingApproval();
    if (gateId == null || !gateId.equals(pending.approvalId())) {
      throw new ApprovalNotFoundException("No pending approval '" + gateId + "' for run "
          + state.runId() + " (waiting for '" + pending.approvalId() + "')");
    }
    String currentHash = artifactHash(state.artifacts());
    if (pending.planVersion() != state.planVersion()
        || !pending.artifactHash().equals(currentHash)) {
      recordDecision(state.runId(), "HITL_STALE", GateResult.FAIL,
          List.of("STALE_HITL_APPROVAL: gate=" + pending.approvalId()
              + " checkpointPlanVersion=" + pending.planVersion()
              + " currentPlanVersion=" + state.planVersion()
              + " checkpointHash=" + pending.artifactHash()
              + " currentHash=" + currentHash), 0, 0);
      RunState invalidated = state.resolveApproval().withStatus(RunStatus.FAILED);
      store.save(invalidated);
      throw new StaleApprovalException("Stale HITL checkpoint for gate " + pending.approvalId()
          + ": planVersion " + pending.planVersion() + " != " + state.planVersion()
          + " or artifact hash changed; gate invalidated");
    }
    return pending;
  }

  private static String approvalGateId(String runId, Stage stage, int planVersion) {
    return runId + "-" + stage.name() + "-v" + planVersion;
  }
}
