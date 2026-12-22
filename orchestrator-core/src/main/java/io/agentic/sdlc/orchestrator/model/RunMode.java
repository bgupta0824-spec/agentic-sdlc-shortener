package io.agentic.sdlc.orchestrator.model;

/** How a run treats the existing code base. */
public enum RunMode {
  /** New service, no existing code to preserve. */
  GREENFIELD,
  /** Existing code base gets a change. */
  BROWNFIELD,
  /** The request is unclear; a human must resolve it. */
  AMBIGUOUS
}
