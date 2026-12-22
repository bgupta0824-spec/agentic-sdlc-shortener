package io.agentic.sdlc.orchestrator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.agentic.sdlc.orchestrator.graph.GraphEngine;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.RunStatus;
import io.agentic.sdlc.orchestrator.runner.ReplayStageRunner;
import io.agentic.sdlc.orchestrator.runner.StageRunners;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ScenarioControllerTest {

  @TempDir
  Path tempDir;

  private Path runsDir;
  private Path servicesDir;
  private Path scenariosDir;
  private Path policyFile;
  private MockMvc mvc;

  @BeforeEach
  void setUp() throws Exception {
    runsDir = tempDir.resolve("runs");
    servicesDir = tempDir.resolve("services/url-shortener");
    Files.createDirectories(servicesDir.resolve("src"));
    Files.writeString(servicesDir.resolve("src/App.java"), "class App {}");
    scenariosDir = Path.of("..", "scenarios");
    policyFile = Path.of("..", "policy-pack", "guardrails.yaml");
    mvc = MockMvcBuilders.standaloneSetup(new ScenarioController(
        runsDir.toString(), scenariosDir.toString(), servicesDir.toString(),
        policyFile.toString())).build();
  }

  @Test
  void greenfieldDemoWaitsAtReleaseGateAndCompletesAfterApproval() throws Exception {
    mvc.perform(post("/api/scenarios/greenfield/run"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.runId").value("demo-greenfield"))
        .andExpect(jsonPath("$.status").value("WAITING_HITL"))
        .andExpect(jsonPath("$.pendingApproval.stage").value("HITL_RELEASE_GATE"));

    RunState waiting = engine().getState("demo-greenfield");
    RunState done = engine().approve("demo-greenfield", waiting.pendingApproval().approvalId(),
        "reviewer");
    assertEquals(RunStatus.COMPLETED, done.status());
    assertEquals(0, done.planVersion());
  }

  @Test
  void brownfieldDemoNeedsTwoApprovalsAndReplansOnce() throws Exception {
    mvc.perform(post("/api/scenarios/brownfield/run"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.runId").value("demo-brownfield"))
        .andExpect(jsonPath("$.pendingApproval.stage").value("IMPL_BARRIER"));

    RunState first = engine().getState("demo-brownfield");
    RunState second = engine().approve("demo-brownfield", first.pendingApproval().approvalId(),
        "reviewer");
    assertEquals(RunStatus.WAITING_HITL, second.status());
    assertEquals("HITL_RELEASE_GATE", second.pendingApproval().stage());

    RunState done = engine().approve("demo-brownfield", second.pendingApproval().approvalId(),
        "reviewer");
    assertEquals(RunStatus.COMPLETED, done.status());
    assertEquals(1, done.planVersion());
  }

  @Test
  void unknownScenarioIs404() throws Exception {
    mvc.perform(post("/api/scenarios/unknown/run"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error").exists());
  }

  private GraphEngine engine() {
    ReplayStageRunner replay = new ReplayStageRunner(scenariosDir, servicesDir);
    return new GraphEngine(runsDir, servicesDir, policyFile,
        StageRunners.toActions(replay), 2, "HEAD");
  }
}
