package io.agentic.sdlc.orchestrator.model;

import java.time.Instant;
import java.util.Objects;

/**
 * A human-in-the-loop gate that blocks the run until it gets approval.
 *
 * @param approvalId unique id of the approval request (includes planVersion)
 * @param ruleId guardrail rule that triggered the gate (for example HITL-001-db-schema-migration)
 * @param stage stage that waits for approval
 * @param reason short text shown to the approver
 * @param requestedAt time the gate opened
 * @param planVersion plan version of the checkpoint the approver is looking at
 * @param artifactHash hash of all committed artifacts at the checkpoint
 */
public record PendingApproval(
    String approvalId,
    String ruleId,
    String stage,
    String reason,
    Instant requestedAt,
    int planVersion,
    String artifactHash) {

  public PendingApproval {
    RunState.requireText(approvalId, "approvalId");
    RunState.requireText(ruleId, "ruleId");
    RunState.requireText(stage, "stage");
    RunState.requireText(reason, "reason");
    Objects.requireNonNull(requestedAt, "requestedAt must not be null");
    if (planVersion < 0) {
      throw new IllegalArgumentException("planVersion must be >= 0, got " + planVersion);
    }
    RunState.requireText(artifactHash, "artifactHash");
  }
}
