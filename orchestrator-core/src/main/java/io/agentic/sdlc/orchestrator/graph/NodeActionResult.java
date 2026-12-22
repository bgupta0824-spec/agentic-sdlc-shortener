package io.agentic.sdlc.orchestrator.graph;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Result of one stage action: either artifacts, or a classified failure. */
public record NodeActionResult(
    boolean success,
    FailureKind failureKind,
    List<String> violations,
    Map<String, JsonNode> artifacts) {

  public NodeActionResult {
    violations = violations == null ? List.of() : List.copyOf(violations);
    artifacts = artifacts == null ? Map.of() : Map.copyOf(artifacts);
  }

  public static NodeActionResult ok(Map<String, JsonNode> artifacts) {
    Objects.requireNonNull(artifacts, "artifacts must not be null");
    return new NodeActionResult(true, null, List.of(), artifacts);
  }

  public static NodeActionResult ok(String path, JsonNode node) {
    Objects.requireNonNull(path, "path must not be null");
    Objects.requireNonNull(node, "node must not be null");
    return ok(Map.of(path, node));
  }

  public static NodeActionResult fail(FailureKind kind, String... violations) {
    return fail(kind, List.of(violations));
  }

  public static NodeActionResult fail(FailureKind kind, List<String> violations) {
    Objects.requireNonNull(kind, "failureKind must not be null");
    return new NodeActionResult(false, kind, violations, Map.of());
  }
}
