package io.agentic.sdlc.orchestrator.model;

/** Result of a gate or guardrail check. */
public enum GateResult {
  PASS,
  FAIL,
  SKIPPED,
  WAITING_HITL
}
