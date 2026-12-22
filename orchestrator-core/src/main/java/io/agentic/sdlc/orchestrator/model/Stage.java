package io.agentic.sdlc.orchestrator.model;

/** Explicit pipeline stages. Enum order is the logical stage order. */
public enum Stage {
  INTAKE_NORMALIZE,
  DECOMPOSE,
  CODEBASE_REASON,
  POLICY_PREFLIGHT,
  SYNC_BARRIER,
  ARCHITECT,
  IMPL_API,
  IMPL_STORAGE,
  IMPL_ANALYTICS,
  IMPL_BARRIER,
  TEST_VERIFY,
  DOC_SYNC,
  HITL_RELEASE_GATE,
  FINALIZE
}
