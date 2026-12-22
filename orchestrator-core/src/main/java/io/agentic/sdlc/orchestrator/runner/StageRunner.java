package io.agentic.sdlc.orchestrator.runner;

import io.agentic.sdlc.orchestrator.graph.ActionContext;
import io.agentic.sdlc.orchestrator.graph.NodeActionResult;

/** Produces the artifacts of one stage. Replay and AI runners implement this. */
public interface StageRunner {

  /** Short runner name for logs and configuration (for example "replay" or "ai"). */
  String name();

  /** Runs one stage attempt. A thrown exception becomes a TRANSIENT node failure. */
  NodeActionResult run(ActionContext context) throws Exception;
}
