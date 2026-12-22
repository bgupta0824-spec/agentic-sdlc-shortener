package io.agentic.sdlc.orchestrator.runner;

import io.agentic.sdlc.orchestrator.graph.NodeAction;
import io.agentic.sdlc.orchestrator.model.Stage;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/** Connects a StageRunner to the GraphEngine for every stage. */
public final class StageRunners {

  private StageRunners() {
  }

  public static Map<Stage, NodeAction> toActions(StageRunner runner) {
    Objects.requireNonNull(runner, "runner must not be null");
    Map<Stage, NodeAction> actions = new EnumMap<>(Stage.class);
    for (Stage stage : Stage.values()) {
      actions.put(stage, runner::run);
    }
    return Collections.unmodifiableMap(actions);
  }
}
