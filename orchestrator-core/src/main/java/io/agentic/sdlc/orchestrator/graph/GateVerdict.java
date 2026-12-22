package io.agentic.sdlc.orchestrator.graph;

import io.agentic.sdlc.orchestrator.model.FailureKind;
import java.util.List;

/** Result of an entry or exit gate check. */
public record GateVerdict(boolean passed, FailureKind failureKind, List<String> violations) {

  public GateVerdict {
    violations = violations == null ? List.of() : List.copyOf(violations);
  }

  public static GateVerdict pass() {
    return new GateVerdict(true, null, List.of());
  }

  public static GateVerdict fail(FailureKind kind, List<String> violations) {
    return new GateVerdict(false, kind, violations);
  }

  public static GateVerdict fail(FailureKind kind, String violation) {
    return new GateVerdict(false, kind, List.of(violation));
  }
}
