package io.agentic.sdlc.orchestrator.graph;

/**
 * Thrown when a human decision reaches a checkpoint whose planVersion or
 * artifact hash no longer matches. The pending gate is invalidated and the run
 * stops so nobody can approve stale code.
 */
public class StaleApprovalException extends RunStateException {
  public StaleApprovalException(String message) {
    super(message);
  }
}
