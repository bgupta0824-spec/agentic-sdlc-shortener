package io.agentic.sdlc.orchestrator.snapshot;

/** Thrown when a snapshot is missing, damaged or cannot be restored. */
public class SnapshotException extends RuntimeException {

  public SnapshotException(String message) {
    super(message);
  }

  public SnapshotException(String message, Throwable cause) {
    super(message, cause);
  }
}
