package io.agentic.sdlc.orchestrator.graph;

/** Thrown when an approval gate id does not match the run's pending approval. */
public class ApprovalNotFoundException extends RuntimeException {
  public ApprovalNotFoundException(String message) {
    super(message);
  }
}
