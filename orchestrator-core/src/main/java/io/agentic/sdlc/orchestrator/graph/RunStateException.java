package io.agentic.sdlc.orchestrator.graph;

/** Thrown when an action is not valid for the current run status. */
public class RunStateException extends RuntimeException {
  public RunStateException(String message) {
    super(message);
  }
}
