package io.agentic.sdlc.orchestrator.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable state of one orchestrator run. Every change returns a new record,
 * so the old state stays valid for audit and rollback.
 *
 * @param runId unique run id; also the folder name under runs/
 * @param scenarioId id of the scenario that started the run
 * @param mode how the run treats existing code
 * @param currentStage current pipeline stage
 * @param planVersion version of the plan, starts at 0 and grows on replan
 * @param artifacts map of artifact path to lowercase hex SHA-256 digest
 * @param pendingApproval open human-in-the-loop gate, only when WAITING_HITL
 * @param status lifecycle status
 */
public record RunState(
    String runId,
    String scenarioId,
    RunMode mode,
    String currentStage,
    int planVersion,
    Map<String, String> artifacts,
    PendingApproval pendingApproval,
    RunStatus status) {

  private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");

  public RunState {
    requireText(runId, "runId");
    requireText(scenarioId, "scenarioId");
    requireText(currentStage, "currentStage");
    Objects.requireNonNull(mode, "mode must not be null");
    Objects.requireNonNull(status, "status must not be null");
    if (planVersion < 0) {
      throw new IllegalArgumentException("planVersion must be >= 0, got " + planVersion);
    }

    Map<String, String> copy = new LinkedHashMap<>();
    if (artifacts != null) {
      for (Map.Entry<String, String> entry : artifacts.entrySet()) {
        requireText(entry.getKey(), "artifact path");
        String digest = entry.getValue();
        if (digest == null || !SHA256_HEX.matcher(digest).matches()) {
          throw new IllegalArgumentException(
              "artifact '" + entry.getKey() + "' needs a lowercase hex SHA-256 digest");
        }
        copy.put(entry.getKey(), digest);
      }
    }
    artifacts = Collections.unmodifiableMap(copy);

    if (status == RunStatus.WAITING_HITL && pendingApproval == null) {
      throw new IllegalArgumentException("WAITING_HITL state needs a pendingApproval");
    }
    if (status != RunStatus.WAITING_HITL && pendingApproval != null) {
      throw new IllegalArgumentException(
          "pendingApproval is only valid in WAITING_HITL, not in " + status);
    }
  }

  /** Creates the first state of a run. */
  public static RunState start(String runId, String scenarioId, RunMode mode, String firstStage) {
    return new RunState(runId, scenarioId, mode, firstStage, 0, Map.of(), null, RunStatus.RUNNING);
  }

  /** Returns a copy on a new stage. */
  public RunState withStage(String newStage) {
    return new RunState(runId, scenarioId, mode, newStage, planVersion, artifacts,
        pendingApproval, status);
  }

  /** Returns a copy with one more artifact digest. */
  public RunState withArtifact(String path, String sha256) {
    Map<String, String> next = new LinkedHashMap<>(artifacts);
    next.put(Objects.requireNonNull(path, "path must not be null"),
        Objects.requireNonNull(sha256, "sha256 must not be null"));
    return new RunState(runId, scenarioId, mode, currentStage, planVersion, next,
        pendingApproval, status);
  }

  /** Returns a copy with the full artifact map replaced. */
  public RunState withArtifacts(Map<String, String> newArtifacts) {
    return new RunState(runId, scenarioId, mode, currentStage, planVersion, newArtifacts,
        pendingApproval, status);
  }

  /** Returns a copy with the given plan version. */
  public RunState withPlanVersion(int newPlanVersion) {
    return new RunState(runId, scenarioId, mode, currentStage, newPlanVersion, artifacts,
        pendingApproval, status);
  }

  /** Returns a copy with planVersion + 1. */
  public RunState nextPlanVersion() {
    return withPlanVersion(planVersion + 1);
  }

  /** Returns a copy that waits for a human approval. */
  public RunState waitForApproval(PendingApproval approval) {
    Objects.requireNonNull(approval, "approval must not be null");
    return new RunState(runId, scenarioId, mode, currentStage, planVersion, artifacts,
        approval, RunStatus.WAITING_HITL);
  }

  /** Returns a copy with the approval resolved and the run running again. */
  public RunState resolveApproval() {
    return new RunState(runId, scenarioId, mode, currentStage, planVersion, artifacts,
        null, RunStatus.RUNNING);
  }

  /** Returns a copy with a new non-HITL status. */
  public RunState withStatus(RunStatus newStatus) {
    if (newStatus == RunStatus.WAITING_HITL) {
      throw new IllegalArgumentException("Use waitForApproval(...) to enter WAITING_HITL");
    }
    if (status == RunStatus.WAITING_HITL) {
      throw new IllegalArgumentException("Resolve the pending approval before changing status");
    }
    return new RunState(runId, scenarioId, mode, currentStage, planVersion, artifacts,
        null, newStatus);
  }

  static void requireText(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }
}
