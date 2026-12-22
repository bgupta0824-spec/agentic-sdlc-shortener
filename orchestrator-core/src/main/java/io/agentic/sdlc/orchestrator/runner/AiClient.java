package io.agentic.sdlc.orchestrator.runner;

/** Small abstraction over an AI coding CLI or chat API. */
@FunctionalInterface
public interface AiClient {

  /** Sends the prompts and returns the raw model text (expected to be JSON). */
  String complete(String systemPrompt, String userPrompt) throws Exception;
}
