package io.agentic.sdlc.orchestrator.graph;

/** Work done by one pipeline stage. Throwing any exception becomes a TRANSIENT failure. */
@FunctionalInterface
public interface NodeAction {
  NodeActionResult execute(ActionContext context) throws Exception;
}
