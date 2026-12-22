package io.agentic.sdlc.orchestrator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.agentic.sdlc.orchestrator.graph.GraphEngine;
import io.agentic.sdlc.orchestrator.graph.StaleApprovalException;
import io.agentic.sdlc.orchestrator.model.PendingApproval;
import io.agentic.sdlc.orchestrator.model.RunMode;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.RunStatus;
import io.agentic.sdlc.orchestrator.runner.FaultInjectingStageRunner;
import io.agentic.sdlc.orchestrator.runner.FaultInjectingStageRunner.Fault;
import io.agentic.sdlc.orchestrator.runner.ReplayStageRunner;
import io.agentic.sdlc.orchestrator.runner.StageRunner;
import io.agentic.sdlc.orchestrator.runner.StageRunners;
import io.agentic.sdlc.orchestrator.store.RunStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Executes a scenario file into runs/. A scenario names one or more runs and an
 * approval plan (approve/reject per gate stage). Each run may set its own
 * scenarioId (for fixtures) and an optional faultInjection list:
 *
 * <pre>
 * "faultInjection": [
 *   {"type": "SCHEMA_FAIL_ONCE", "stage": "CODEBASE_REASON"},
 *   {"type": "SSRF_URL_IN_SPEC", "stage": "ARCHITECT"},
 *   {"type": "STALE_HITL_APPROVAL", "stage": "HITL_RELEASE_GATE"}
 * ]
 * </pre>
 *
 * Each run keeps its raw state, audit, artifacts and snapshots, plus a
 * scenario-run.json summary. One scenario-&lt;id&gt;-summary.json is written at the
 * runs root.
 *
 * <p>Usage: {@code ScenarioRunner <scenario.json> [--runs-dir D] [--scenarios-dir D]
 * [--services-dir D] [--policy-file F]}
 */
public final class ScenarioRunner {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  private ScenarioRunner() {
  }

  public static void main(String[] args) throws Exception {
    if (args.length < 1) {
      usage();
      System.exit(2);
      return;
    }
    Path scenarioFile = Path.of(args[0]);
    Path runsDir = Path.of("runs");
    Path scenariosDir = Path.of("scenarios");
    Path servicesDir = Path.of("services/url-shortener");
    Path policyFile = Path.of("policy-pack/guardrails.yaml");
    for (int i = 1; i + 1 < args.length; i += 2) {
      switch (args[i]) {
        case "--runs-dir" -> runsDir = Path.of(args[i + 1]);
        case "--scenarios-dir" -> scenariosDir = Path.of(args[i + 1]);
        case "--services-dir" -> servicesDir = Path.of(args[i + 1]);
        case "--policy-file" -> policyFile = Path.of(args[i + 1]);
        default -> throw new IllegalArgumentException("Unknown option: " + args[i]);
      }
    }

    JsonNode root = MAPPER.readTree(scenarioFile.toFile());
    String rootScenarioId = root.path("scenarioId").asText();
    if (rootScenarioId.isBlank()) {
      throw new IllegalArgumentException("Scenario file needs a scenarioId: " + scenarioFile);
    }

    List<Map<String, Object>> runSummaries = new ArrayList<>();
    for (JsonNode runNode : root.path("runs")) {
      String runId = runNode.path("runId").asText();
      if (runId.isBlank()) {
        throw new IllegalArgumentException("Every scenario run needs a runId");
      }
      String scenarioId = runNode.path("scenarioId").asText(rootScenarioId);
      RunMode mode = RunMode.valueOf(runNode.path("mode").asText("GREENFIELD"));
      List<Fault> faults = parseFaults(runNode);
      deleteExisting(runsDir.resolve(runId));

      StageRunner replay = new ReplayStageRunner(scenariosDir, servicesDir);
      List<Fault> runnerFaults = faults.stream()
          .filter(f -> !f.type().equalsIgnoreCase("STALE_HITL_APPROVAL")
              && !f.type().equalsIgnoreCase("CACHE_DOWN"))
          .toList();
      StageRunner runner = runnerFaults.isEmpty()
          ? replay : new FaultInjectingStageRunner(replay, runnerFaults);
      GraphEngine engine = new GraphEngine(runsDir, servicesDir, policyFile,
          StageRunners.toActions(runner), 2, "HEAD");

      RunState state = engine.start(runId, scenarioId, mode);
      List<Map<String, Object>> decisions = new ArrayList<>();
      List<JsonNode> plan = new ArrayList<>();
      runNode.path("approvalPlan").forEach(plan::add);
      boolean[] used = new boolean[plan.size()];
      int maxDecisions = plan.size() + 2;
      boolean staleAttempted = false;
      while (state.status() == RunStatus.WAITING_HITL && state.pendingApproval() != null
          && decisions.size() < maxDecisions) {
        PendingApproval pending = state.pendingApproval();
        Fault staleFault = !staleAttempted ? matchingStaleFault(faults, pending.stage()) : null;
        if (staleFault != null) {
          staleAttempted = true;
          decisions.add(attemptStaleApproval(engine, runsDir, runId, pending, plan));
          state = engine.getState(runId);
          continue;
        }
        int pick = -1;
        for (int i = 0; i < plan.size(); i++) {
          if (used[i]) {
            continue;
          }
          String stage = plan.get(i).path("stage").asText();
          if (stage.equals("any") || stage.equals(pending.stage())) {
            pick = i;
            break;
          }
        }
        if (pick < 0) {
          break;
        }
        used[pick] = true;
        JsonNode step = plan.get(pick);
        String action = step.path("action").asText("approve");
        String approver = step.path("approver").asText("operator");
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put("gateId", pending.approvalId());
        decision.put("stage", pending.stage());
        decision.put("ruleId", pending.ruleId());
        decision.put("planVersion", pending.planVersion());
        decision.put("artifactHash", pending.artifactHash());
        decision.put("action", action);
        decision.put("approver", approver);
        if (action.startsWith("reject")) {
          String reason = step.path("reason").asText("rejected by scenario approval plan");
          decision.put("reason", reason);
          state = engine.reject(runId, pending.approvalId(), approver, reason);
        } else {
          String note = step.path("note").asText("");
          if (!note.isBlank()) {
            decision.put("note", note);
          }
          state = engine.approve(runId, pending.approvalId(), approver);
        }
        decisions.add(decision);
      }

      Map<String, Object> summary = new LinkedHashMap<>();
      summary.put("runId", runId);
      summary.put("scenarioId", scenarioId);
      summary.put("title", root.path("title").asText(""));
      summary.put("mode", mode.name());
      summary.put("goal", runNode.path("goal").asText(""));
      summary.put("faults", faults.stream().map(f -> f.type() + "@" + f.stage()).toList());
      summary.put("status", state.status().name());
      summary.put("currentStage", state.currentStage());
      summary.put("planVersion", state.planVersion());
      summary.put("artifactCount", state.artifacts().size());
      summary.put("pendingApproval",
          state.pendingApproval() == null ? null : state.pendingApproval().approvalId());
      summary.put("approvalDecisions", decisions);
      Path runDir = runsDir.resolve(runId);
      Files.createDirectories(runDir);
      MAPPER.writerWithDefaultPrettyPrinter()
          .writeValue(runDir.resolve("scenario-run.json").toFile(), summary);
      runSummaries.add(summary);

      System.out.println("SCENARIO " + scenarioId + " run=" + runId + " status=" + state.status()
          + " stage=" + state.currentStage() + " planVersion=" + state.planVersion()
          + " artifacts=" + state.artifacts().size());
      for (Map<String, Object> d : decisions) {
        System.out.println("  " + d.get("action") + " stage=" + d.get("stage")
            + " approver=" + d.get("approver") + " gate=" + d.get("gateId"));
      }
      if (state.status() == RunStatus.WAITING_HITL && state.pendingApproval() != null) {
        System.out.println("  still waiting at " + state.pendingApproval().approvalId()
            + " (no approval plan entry matched)");
      }
    }

    Map<String, Object> output = new LinkedHashMap<>();
    output.put("scenarioId", rootScenarioId);
    output.put("title", root.path("title").asText(""));
    output.put("description", root.path("description").asText(""));
    output.put("faultInjectionCatalog", root.path("faultInjection"));
    output.put("executedAt", java.time.Instant.now().toString());
    output.put("runs", runSummaries);
    Files.createDirectories(runsDir);
    MAPPER.writerWithDefaultPrettyPrinter()
        .writeValue(runsDir.resolve("scenario-" + rootScenarioId + "-summary.json").toFile(),
            output);
  }

  private static List<Fault> parseFaults(JsonNode runNode) {
    List<Fault> faults = new ArrayList<>();
    JsonNode list = runNode.path("faultInjection");
    if (list.isArray()) {
      for (JsonNode item : list) {
        if (item.isTextual()) {
          faults.add(new Fault(item.asText(), "any"));
        } else if (item.isObject()) {
          faults.add(new Fault(item.path("type").asText(""), item.path("stage").asText("any")));
        }
      }
    }
    return faults;
  }

  private static Fault matchingStaleFault(List<Fault> faults, String stage) {
    for (Fault f : faults) {
      if (f.type().equalsIgnoreCase("STALE_HITL_APPROVAL") && f.matches(stage)) {
        return f;
      }
    }
    return null;
  }

  /**
   * Simulates a human approving a checkpoint after a re-plan changed the diff:
   * the saved state gets a newer planVersion with the old pending gate, so the
   * engine must invalidate the stale gate and stop instead of approving.
   */
  private static Map<String, Object> attemptStaleApproval(GraphEngine engine, Path runsDir,
      String runId, PendingApproval pending, List<JsonNode> plan) {
    Map<String, Object> decision = new LinkedHashMap<>();
    String approver = "stale-approver";
    for (JsonNode step : plan) {
      String stage = step.path("stage").asText();
      if (stage.equals("any") || stage.equals(pending.stage())) {
        approver = step.path("approver").asText(approver);
        break;
      }
    }
    decision.put("gateId", pending.approvalId());
    decision.put("stage", pending.stage());
    decision.put("action", "stale-approval");
    decision.put("approver", approver);
    decision.put("checkpointPlanVersion", pending.planVersion());
    RunState current = engine.getState(runId);
    RunState shifted = new RunState(current.runId(), current.scenarioId(), current.mode(),
        current.currentStage(), current.planVersion() + 1, current.artifacts(),
        current.pendingApproval(), current.status());
    new RunStore(runsDir).save(shifted);
    decision.put("currentPlanVersion", shifted.planVersion());
    try {
      RunState unexpected = engine.approve(runId, pending.approvalId(), approver);
      decision.put("error", "UNEXPECTED_ACCEPTANCE status=" + unexpected.status());
    } catch (StaleApprovalException e) {
      decision.put("rejected", true);
      decision.put("reason", "STALE_HITL_APPROVAL");
      decision.put("error", e.getMessage());
    }
    return decision;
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

  private static void usage() {
    System.err.println("Usage: ScenarioRunner <scenario.json> [--runs-dir D] "
        + "[--scenarios-dir D] [--services-dir D] [--policy-file F]");
  }
}
