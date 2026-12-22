package io.agentic.sdlc.orchestrator.graph;

/** Thrown when a run has no saved checkpoint. */
public class RunNotFoundException extends RuntimeException {
  public RunNotFoundException(String message) {
    super(message);
  }
}
