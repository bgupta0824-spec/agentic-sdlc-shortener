package io.agentic.sdlc.orchestrator;

import io.agentic.sdlc.orchestrator.graph.GraphEngine;
import io.agentic.sdlc.orchestrator.graph.StageContracts;
import io.agentic.sdlc.orchestrator.runner.AiCliOrApiRunner;
import io.agentic.sdlc.orchestrator.runner.AiClient;
import io.agentic.sdlc.orchestrator.runner.CliAiClient;
import io.agentic.sdlc.orchestrator.runner.OpenAiCompatibleClient;
import io.agentic.sdlc.orchestrator.runner.ReplayStageRunner;
import io.agentic.sdlc.orchestrator.runner.StageRunner;
import io.agentic.sdlc.orchestrator.runner.StageRunners;
import java.net.URI;
import java.nio.file.Path;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the GraphEngine from application properties (orchestrator.*).
 *
 * <pre>
 * orchestrator.runner=replay            replay (default) or ai
 * orchestrator.scenarios-dir=scenarios
 * orchestrator.ai-command=claude -p     CLI command that reads the prompt on stdin
 * orchestrator.ai-endpoint=             OpenAI-compatible chat completions URL
 * orchestrator.ai-model=gpt-4o-mini
 * orchestrator.ai-api-key-env=OPENAI_API_KEY
 * orchestrator.ai-fallback=true         use replay fixtures when the AI call fails
 * </pre>
 */
@Configuration
public class OrchestratorConfiguration {

  @Bean
  public GraphEngine graphEngine(
      @Value("${orchestrator.runs-dir:runs}") String runsDir,
      @Value("${orchestrator.services-dir:services/url-shortener}") String servicesDir,
      @Value("${orchestrator.policy-file:policy-pack/guardrails.yaml}") String policyFile,
      @Value("${orchestrator.scenarios-dir:scenarios}") String scenariosDir,
      @Value("${orchestrator.runner:replay}") String runnerName,
      @Value("${orchestrator.ai-command:}") String aiCommand,
      @Value("${orchestrator.ai-endpoint:}") String aiEndpoint,
      @Value("${orchestrator.ai-model:gpt-4o-mini}") String aiModel,
      @Value("${orchestrator.ai-api-key-env:OPENAI_API_KEY}") String apiKeyEnv,
      @Value("${orchestrator.ai-fallback:true}") boolean aiFallback) {
    Path services = Path.of(servicesDir);
    ReplayStageRunner replay = new ReplayStageRunner(Path.of(scenariosDir), services);
    StageRunner runner = switch (runnerName.toLowerCase(Locale.ROOT)) {
      case "replay" -> replay;
      case "ai" -> {
        AiClient client = buildAiClient(aiCommand, aiEndpoint, aiModel, apiKeyEnv);
        yield new AiCliOrApiRunner(client, new StageContracts(), aiFallback ? replay : null);
      }
      default -> throw new IllegalArgumentException(
          "Unknown orchestrator.runner '" + runnerName + "' (use replay or ai)");
    };
    return new GraphEngine(Path.of(runsDir), services, Path.of(policyFile),
        StageRunners.toActions(runner), 2, "HEAD");
  }

  private static AiClient buildAiClient(String aiCommand, String aiEndpoint, String aiModel,
      String apiKeyEnv) {
    if (aiCommand != null && !aiCommand.isBlank()) {
      return CliAiClient.fromCommandLine(aiCommand);
    }
    if (aiEndpoint != null && !aiEndpoint.isBlank()) {
      String apiKey = System.getenv(apiKeyEnv);
      if (apiKey == null || apiKey.isBlank()) {
        throw new IllegalStateException(
            "Environment variable " + apiKeyEnv + " is not set for the AI API key");
      }
      return new OpenAiCompatibleClient(URI.create(aiEndpoint.trim()), aiModel, apiKey);
    }
    throw new IllegalArgumentException(
        "orchestrator.runner=ai needs orchestrator.ai-command or orchestrator.ai-endpoint");
  }
}
