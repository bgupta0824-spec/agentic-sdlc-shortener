package io.agentic.sdlc.orchestrator;

import io.agentic.sdlc.orchestrator.graph.GraphEngine;
import io.agentic.sdlc.orchestrator.model.RunMode;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.runner.ReplayStageRunner;
import io.agentic.sdlc.orchestrator.runner.StageRunners;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Starts a fresh demo run for one of the three base scenarios from the operator
 * console. The run uses the recorded stage outputs and pauses at the first
 * human approval gate. Approve and reject use the normal {@code /api/runs}
 * endpoints.
 */
@RestController
@RequestMapping("/api/scenarios")
public class ScenarioController {

  private record Demo(String scenarioId, String runId, RunMode mode) {
  }

  private static final Map<String, Demo> DEMOS = Map.of(
      "greenfield", new Demo("greenfield", "demo-greenfield", RunMode.GREENFIELD),
      "brownfield", new Demo("brownfield", "demo-brownfield", RunMode.BROWNFIELD),
      "ambiguous", new Demo("ambiguous", "demo-ambiguous", RunMode.AMBIGUOUS));

  private final Path runsDir;
  private final Path scenariosDir;
  private final Path servicesDir;
  private final Path policyFile;

  public ScenarioController(
      @Value("${orchestrator.runs-dir:runs}") String runsDir,
      @Value("${orchestrator.scenarios-dir:scenarios}") String scenariosDir,
      @Value("${orchestrator.services-dir:services/url-shortener}") String servicesDir,
      @Value("${orchestrator.policy-file:policy-pack/guardrails.yaml}") String policyFile) {
    this.runsDir = Path.of(runsDir);
    this.scenariosDir = Path.of(scenariosDir);
    this.servicesDir = Path.of(servicesDir);
    this.policyFile = Path.of(policyFile);
  }

  @PostMapping("/{id}/run")
  public ResponseEntity<?> run(@PathVariable("id") String id) {
    Demo demo = DEMOS.get(id);
    if (demo == null) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(Map.of("error", "Unknown scenario: " + id));
    }
    try {
      deleteExisting(runsDir.resolve(demo.runId()));
      ReplayStageRunner replay = new ReplayStageRunner(scenariosDir, servicesDir);
      GraphEngine engine = new GraphEngine(runsDir, servicesDir, policyFile,
          StageRunners.toActions(replay), 2, "HEAD");
      RunState state = engine.start(demo.runId(), demo.scenarioId(), demo.mode());
      return ResponseEntity.ok(state);
    } catch (IOException | RuntimeException e) {
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
          .body(Map.of("error", String.valueOf(e.getMessage())));
    }
  }

  private static void deleteExisting(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
