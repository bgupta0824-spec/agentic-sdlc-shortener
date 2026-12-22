package io.agentic.sdlc.orchestrator;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.agentic.sdlc.orchestrator.graph.GraphEngine;
import io.agentic.sdlc.orchestrator.model.RunMode;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.RunStatus;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RunControllerTest {

  @TempDir
  Path tempDir;

  private GraphEngine engine;
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    engine = new GraphEngine(tempDir.resolve("runs"), tempDir.resolve("services/url-shortener"),
        Path.of("..", "policy-pack", "guardrails.yaml"));
    mvc = MockMvcBuilders.standaloneSetup(new RunController(engine)).build();
  }

  @Test
  void approveEndpointResumesRunToCompleted() throws Exception {
    RunState waiting = engine.start("run-web-1", "scenario-1", RunMode.GREENFIELD);
    String gateId = waiting.pendingApproval().approvalId();

    mvc.perform(post("/api/runs/{id}/approvals/{gateId}/approve", "run-web-1", gateId)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"approver\":\"alice\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"))
        .andExpect(jsonPath("$.runId").value("run-web-1"))
        .andExpect(jsonPath("$.pendingApproval").doesNotExist());

    mvc.perform(get("/api/runs/{id}", "run-web-1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"));
  }

  @Test
  void approveEndpointWorksWithoutBody() throws Exception {
    RunState waiting = engine.start("run-web-2", "scenario-1", RunMode.BROWNFIELD);
    String gateId = waiting.pendingApproval().approvalId();
    mvc.perform(post("/api/runs/{id}/approvals/{gateId}/approve", "run-web-2", gateId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"));
  }

  @Test
  void rejectEndpointRollsBackRun() throws Exception {
    RunState waiting = engine.start("run-web-3", "scenario-1", RunMode.GREENFIELD);
    String gateId = waiting.pendingApproval().approvalId();

    mvc.perform(post("/api/runs/{id}/approvals/{gateId}/reject", "run-web-3", gateId)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"approver\":\"bob\",\"reason\":\"release not allowed\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ROLLED_BACK"));
  }

  @Test
  void unknownGateIs404AndFinishedRunIs409() throws Exception {
    RunState waiting = engine.start("run-web-4", "scenario-1", RunMode.GREENFIELD);
    String gateId = waiting.pendingApproval().approvalId();

    mvc.perform(post("/api/runs/{id}/approvals/{gateId}/approve", "run-web-4", "wrong-gate"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error").exists());

    engine.approve("run-web-4", gateId, "alice");

    mvc.perform(post("/api/runs/{id}/approvals/{gateId}/approve", "run-web-4", gateId))
        .andExpect(status().isConflict());

    mvc.perform(post("/api/runs/{id}/approvals/{gateId}/reject", "run-web-4", gateId))
        .andExpect(status().isConflict());

    mvc.perform(post("/api/runs/{id}/approvals/{gateId}/approve", "no-such-run", gateId))
        .andExpect(status().isNotFound());
    mvc.perform(get("/api/runs/{id}", "no-such-run"))
        .andExpect(status().isNotFound());
    org.junit.jupiter.api.Assertions.assertEquals(RunStatus.WAITING_HITL, waiting.status());
  }
}
