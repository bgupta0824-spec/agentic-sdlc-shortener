package io.agentic.sdlc.orchestrator.model;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One line of the append-only audit log at runs/&lt;runId&gt;/audit.jsonl.
 *
 * @param decisionId unique id of this decision
 * @param parentDecisionId id of the decision before this one, null for the first one
 * @param stage stage that made the decision
 * @param gateResult result of the gate or guardrail check
 * @param policyViolations ids or messages of failed policy rules
 * @param retryCount number of retries used before this decision, capped at MAX_RETRIES
 * @param durationMs time the stage took, in milliseconds
 * @param timestamp time the decision was made
 */
@JsonPropertyOrder({"decisionId", "parentDecisionId", "stage", "gateResult",
    "policyViolations", "retryCount", "durationMs", "timestamp"})
public record DecisionRecord(
    String decisionId,
    String parentDecisionId,
    String stage,
    GateResult gateResult,
    List<String> policyViolations,
    int retryCount,
    long durationMs,
    Instant timestamp) {

  /** Retry cap from policy-pack/guardrails.yaml (defaults.maxRetries). */
  public static final int MAX_RETRIES = 2;

  public DecisionRecord {
    RunState.requireText(decisionId, "decisionId");
    if (parentDecisionId != null) {
      RunState.requireText(parentDecisionId, "parentDecisionId");
    }
    RunState.requireText(stage, "stage");
    Objects.requireNonNull(gateResult, "gateResult must not be null");
    List<String> violations = policyViolations == null ? List.of() : policyViolations;
    for (String violation : violations) {
      RunState.requireText(violation, "policyViolation");
    }
    policyViolations = List.copyOf(violations);
    if (retryCount < 0 || retryCount > MAX_RETRIES) {
      throw new IllegalArgumentException(
          "retryCount must be between 0 and " + MAX_RETRIES + ", got " + retryCount);
    }
    if (durationMs < 0) {
      throw new IllegalArgumentException("durationMs must be >= 0, got " + durationMs);
    }
    Objects.requireNonNull(timestamp, "timestamp must not be null");
  }
}
