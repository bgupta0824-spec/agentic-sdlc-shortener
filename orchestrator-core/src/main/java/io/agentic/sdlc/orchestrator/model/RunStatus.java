package io.agentic.sdlc.orchestrator.model;

/** Lifecycle status of a run. */
public enum RunStatus {
  RUNNING,
  WAITING_HITL,
  ROLLED_BACK,
  /** Rollback failed part-way; a human must inspect the snapshot and workspace. */
  SAFE_STOP_MANUAL_INTERVENTION,
  FAILED,
  COMPLETED
}
