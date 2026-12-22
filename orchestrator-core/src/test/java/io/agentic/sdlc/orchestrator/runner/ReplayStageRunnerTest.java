package io.agentic.sdlc.orchestrator.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentic.sdlc.orchestrator.audit.DecisionLog;
import io.agentic.sdlc.orchestrator.graph.ActionContext;
import io.agentic.sdlc.orchestrator.graph.GraphEngine;
import io.agentic.sdlc.orchestrator.graph.NodeActionResult;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import io.agentic.sdlc.orchestrator.model.RunMode;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.RunStatus;
import io.agentic.sdlc.orchestrator.model.Stage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplayStageRunnerTest {

  private static final Path SCENARIOS = Path.of("..", "scenarios");
  private static final Path POLICY = Path.of("..", "policy-pack", "guardrails.yaml");
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @TempDir
  Path tempDir;

  private static ActionContext context(String scenarioId, Stage stage, int planVersion) {
    RunState state = new RunState("run-replay", scenarioId, RunMode.GREENFIELD,
        stage.name(), planVersion, Map.of(), null, RunStatus.RUNNING);
    return new ActionContext(state, stage, 0, false, Map.of(), List.of());
  }

  private static void writeFixture(Path fixtures, String name, String json) throws IOException {
    Files.createDirectories(fixtures);
    Files.writeString(fixtures.resolve(name), json, StandardCharsets.UTF_8);
  }

  @Test
  void readsRecordedArtifactsAndPrefersPlanVersionVariant() throws IOException {
    Path fixtures = tempDir.resolve("scenarios/demo/fixtures");
    writeFixture(fixtures, "ARCHITECT.json",
        "{\"artifacts\":{\"design/architecture.json\":{\"components\":[],\"contracts\":{\"v\":0}}}}");
    writeFixture(fixtures, "ARCHITECT.v1.json",
        "{\"artifacts\":{\"design/architecture.json\":{\"components\":[],\"contracts\":{\"v\":1}}}}");
    ReplayStageRunner runner = new ReplayStageRunner(tempDir.resolve("scenarios"));
    assertEquals("replay", runner.name());

    NodeActionResult v0 = runner.run(context("demo", Stage.ARCHITECT, 0));
    assertTrue(v0.success());
    JsonNode a0 = v0.artifacts().get("design/architecture.json");
    assertEquals(0, a0.path("contracts").path("v").asInt());

    NodeActionResult v1 = runner.run(context("demo", Stage.ARCHITECT, 1));
    assertTrue(v1.success());
    JsonNode a1 = v1.artifacts().get("design/architecture.json");
    assertEquals(1, a1.path("contracts").path("v").asInt());
  }

  @Test
  void missingFixtureAndUnsafePathsAreSchemaFailures() {
    ReplayStageRunner runner = new ReplayStageRunner(tempDir.resolve("scenarios"));
    NodeActionResult missing = runner.run(context("demo", Stage.ARCHITECT, 0));
    assertFalse(missing.success());
    assertEquals(FailureKind.SCHEMA, missing.failureKind());
    assertTrue(missing.violations().get(0).startsWith("REPLAY_FIXTURE_MISSING"));

    NodeActionResult unsafe = runner.run(context("../escape", Stage.ARCHITECT, 0));
    assertFalse(unsafe.success());
    assertTrue(unsafe.violations().get(0).startsWith("REPLAY_UNSAFE_SCENARIO_ID"));
  }

  @Test
  void appliesRecordedPatchesInsideWorkspace() throws IOException {
    Path workspace = tempDir.resolve("workspace");
    Path fixtures = tempDir.resolve("scenarios/patched/fixtures");
    writeFixture(fixtures, "IMPL_API.json", """
        {"artifacts": {"impl/api.json": {"endpoints": []}},
         "patches": [{"path": "src/App.java", "content": "class App { /* replayed */ }"}]}
        """);
    ReplayStageRunner runner = new ReplayStageRunner(tempDir.resolve("scenarios"), workspace);
    NodeActionResult result = runner.run(context("patched", Stage.IMPL_API, 0));
    assertTrue(result.success(), result.violations().toString());
    assertEquals("class App { /* replayed */ }",
        Files.readString(workspace.resolve("src/App.java"), StandardCharsets.UTF_8));

    writeFixture(fixtures, "IMPL_STORAGE.json",
        "{\"artifacts\":{\"impl/storage.json\":{\"tables\":[],\"indexes\":[]}},"
            + "\"patches\":[{\"path\":\"../outside.txt\",\"content\":\"x\"}]}");
    NodeActionResult unsafe = runner.run(context("patched", Stage.IMPL_STORAGE, 0));
    assertFalse(unsafe.success());
    assertTrue(unsafe.violations().get(0).startsWith("REPLAY_PATCH_UNSAFE_PATH"));
  }

  @Test
  void demoScenarioCompletesFullGraphWithReplayRunner() {
    ReplayStageRunner replay = new ReplayStageRunner(SCENARIOS, tempDir.resolve("services/url-shortener"));
    GraphEngine engine = new GraphEngine(tempDir.resolve("runs"),
        tempDir.resolve("services/url-shortener"), POLICY,
        StageRunners.toActions(replay), 2, "test-base");

    RunState waiting = engine.start("run-demo", "url-shortener-demo", RunMode.GREENFIELD);
    assertEquals(RunStatus.WAITING_HITL, waiting.status());
    assertTrue(waiting.artifacts().containsKey("design/architecture.json"));
    assertTrue(waiting.artifacts().containsKey("impl/api.json"));

    RunState done = engine.approve("run-demo", waiting.pendingApproval().approvalId(), "alice");
    assertEquals(RunStatus.COMPLETED, done.status());
    assertTrue(done.artifacts().containsKey("final/summary.json"));
  }

  @Test
  void replayScenarioWithVersionFixturesReplansDeterministically() throws IOException {
    Path scenarios = tempDir.resolve("scenarios");
    Path srcFixtures = SCENARIOS.resolve("url-shortener-demo/fixtures");
    Path dstFixtures = scenarios.resolve("replan-demo/fixtures");
    Files.createDirectories(dstFixtures);
    try (Stream<Path> files = Files.list(srcFixtures)) {
      for (Path f : files.toList()) {
        Files.copy(f, dstFixtures.resolve(f.getFileName()));
      }
    }
    // Version 0 fixture has an invalid contract, version 1 fixture is valid.
    writeFixture(dstFixtures, "ARCHITECT.json",
        "{\"artifacts\":{\"design/architecture.json\":{\"components\":[\"api\"],"
            + "\"contracts\":{\"redirectValidation\":false}}}}");
    writeFixture(dstFixtures, "ARCHITECT.v1.json",
        "{\"artifacts\":{\"design/architecture.json\":{\"components\":[\"api\",\"storage\"],"
            + "\"contracts\":{\"redirectValidation\":true,\"dbIndexes\":[\"short_code\"]}}}}");
    // Version 0 test report records the contract failure; version 1 passes.
    writeFixture(dstFixtures, "TEST_VERIFY.json",
        "{\"failure\":{\"kind\":\"CONTRACT_INVALIDATED\","
            + "\"violations\":[\"MISSING_REDIRECT_VALIDATION\"]}}");
    writeFixture(dstFixtures, "TEST_VERIFY.v1.json",
        "{\"artifacts\":{\"test/report.json\":{\"passed\":true,\"invalidatedContracts\":[]}}}");

    ReplayStageRunner replay = new ReplayStageRunner(scenarios, tempDir.resolve("services/url-shortener"));
    GraphEngine engine = new GraphEngine(tempDir.resolve("runs"),
        tempDir.resolve("services/url-shortener"), POLICY,
        StageRunners.toActions(replay), 2, "test-base");
    RunState waiting = engine.start("run-replan", "replan-demo", RunMode.GREENFIELD);

    assertEquals(RunStatus.WAITING_HITL, waiting.status());
    assertEquals(1, waiting.planVersion());
    assertTrue(new DecisionLog(tempDir.resolve("runs")).readAll("run-replan").stream()
        .anyMatch(r -> r.stage().equals("REPLAN")));
    String design = new String(
        new io.agentic.sdlc.orchestrator.store.RunStore(tempDir.resolve("runs"))
            .readArtifactBytes("run-replan", "design/architecture.json"),
        StandardCharsets.UTF_8);
    assertTrue(design.contains("storage"), "must use the v1 fixture after replan");
    assertTrue(design.contains("true"));
  }
}
