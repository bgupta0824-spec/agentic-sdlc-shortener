package io.agentic.sdlc.orchestrator.graph;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentic.sdlc.orchestrator.model.Stage;
import java.util.Map;

/** Artifacts produced by one parallel branch, passed to the barrier node. */
public record BranchOutcome(Stage stage, Map<String, JsonNode> artifacts) {
  public BranchOutcome {
    artifacts = artifacts == null ? Map.of() : Map.copyOf(artifacts);
  }
}
