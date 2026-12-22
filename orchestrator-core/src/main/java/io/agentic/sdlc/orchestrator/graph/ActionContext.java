package io.agentic.sdlc.orchestrator.graph;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.Stage;
import java.util.List;
import java.util.Map;

/**
 * Input for one stage attempt.
 *
 * @param state run state before the node
 * @param stage stage that runs
 * @param attempt zero-based attempt number (1 and above mean strictMode)
 * @param strictMode true on retries; the action must use the stricter template
 * @param inputs artifacts currently in the run, loaded from disk
 * @param branches branch results for a barrier node, else empty
 */
public record ActionContext(
    RunState state,
    Stage stage,
    int attempt,
    boolean strictMode,
    Map<String, JsonNode> inputs,
    List<BranchOutcome> branches) {

  public ActionContext {
    inputs = inputs == null ? Map.of() : Map.copyOf(inputs);
    branches = branches == null ? List.of() : List.copyOf(branches);
  }
}
