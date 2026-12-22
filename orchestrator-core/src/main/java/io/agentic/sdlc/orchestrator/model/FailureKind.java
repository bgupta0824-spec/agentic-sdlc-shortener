package io.agentic.sdlc.orchestrator.model;

/** Classifies a node failure so the engine can retry, replan or stop. */
public enum FailureKind {
  /** Temporary problem; retry with the stricter template. */
  TRANSIENT,
  /** Output or input does not match the JSON schema; retry with the stricter template. */
  SCHEMA,
  /** A contract is invalid; replan and increment planVersion. */
  CONTRACT_INVALIDATED,
  /** Unrecoverable policy breach; halt the run. */
  POLICY_BREACH
}
