package io.agentic.sdlc.orchestrator.graph;

import io.agentic.sdlc.orchestrator.model.Stage;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Per-stage input/output artifact contracts and JSON schemas. */
public final class StageContracts {

  private static final Map<String, SchemaSpec> ARTIFACT_SCHEMAS = buildSchemas();
  private static final Map<Stage, List<String>> INPUTS = buildInputs();
  private static final Map<Stage, List<String>> OUTPUTS = buildOutputs();

  public SchemaSpec schemaFor(String artifactPath) {
    return ARTIFACT_SCHEMAS.get(artifactPath);
  }

  public List<String> requiredInputs(Stage stage) {
    return INPUTS.getOrDefault(stage, List.of());
  }

  public List<String> requiredOutputs(Stage stage) {
    return OUTPUTS.getOrDefault(stage, List.of());
  }

  /** Artifacts produced by stages that run before the target stage. */
  public List<String> artifactsBefore(Stage target) {
    List<String> out = new ArrayList<>();
    for (Stage stage : Stage.values()) {
      if (stage == target) {
        break;
      }
      out.addAll(requiredOutputs(stage));
    }
    return out;
  }

  private static Map<String, SchemaSpec> buildSchemas() {
    Map<String, SchemaSpec> m = new LinkedHashMap<>();
    m.put("intake/normalized.json", SchemaSpec.of(
        "runId", "string", "scenarioId", "string", "mode", "string", "goal", "string"));
    m.put("plan/decomposition.json", SchemaSpec.of("tasks", "array", "contracts", "object"));
    m.put("analysis/codebase.json", SchemaSpec.of("files", "array"));
    m.put("analysis/policy.json", SchemaSpec.of("violations", "array", "checked", "boolean"));
    m.put("analysis/merged.json", SchemaSpec.of(
        "codebase", "boolean", "policy", "boolean", "conflicts", "array"));
    m.put("design/architecture.json", SchemaSpec.of("components", "array", "contracts", "object"));
    m.put("impl/api.json", SchemaSpec.of("endpoints", "array"));
    m.put("impl/storage.json", SchemaSpec.of("tables", "array", "indexes", "array"));
    m.put("impl/analytics.json", SchemaSpec.of("events", "array"));
    m.put("impl/merged.json", SchemaSpec.of("branches", "array", "conflicts", "array"));
    m.put("test/report.json", SchemaSpec.of("passed", "boolean", "invalidatedContracts", "array"));
    m.put("docs/sync.json", SchemaSpec.of("updated", "array"));
    m.put("release/gate.json", SchemaSpec.of("released", "boolean"));
    m.put("final/summary.json", SchemaSpec.of("completed", "boolean"));
    return Map.copyOf(m);
  }

  private static Map<Stage, List<String>> buildInputs() {
    Map<Stage, List<String>> m = new EnumMap<>(Stage.class);
    m.put(Stage.INTAKE_NORMALIZE, List.of());
    m.put(Stage.DECOMPOSE, List.of("intake/normalized.json"));
    m.put(Stage.CODEBASE_REASON, List.of("plan/decomposition.json"));
    m.put(Stage.POLICY_PREFLIGHT, List.of("plan/decomposition.json"));
    m.put(Stage.SYNC_BARRIER, List.of(
        "analysis/codebase.json", "analysis/policy.json", "plan/decomposition.json"));
    m.put(Stage.ARCHITECT, List.of("analysis/merged.json", "plan/decomposition.json"));
    m.put(Stage.IMPL_API, List.of("design/architecture.json"));
    m.put(Stage.IMPL_STORAGE, List.of("design/architecture.json"));
    m.put(Stage.IMPL_ANALYTICS, List.of("design/architecture.json"));
    m.put(Stage.IMPL_BARRIER, List.of(
        "impl/api.json", "impl/storage.json", "impl/analytics.json", "design/architecture.json"));
    m.put(Stage.TEST_VERIFY, List.of("impl/merged.json", "design/architecture.json"));
    m.put(Stage.DOC_SYNC, List.of("test/report.json"));
    m.put(Stage.HITL_RELEASE_GATE, List.of("docs/sync.json"));
    m.put(Stage.FINALIZE, List.of("release/gate.json"));
    return m;
  }

  private static Map<Stage, List<String>> buildOutputs() {
    Map<Stage, List<String>> m = new EnumMap<>(Stage.class);
    m.put(Stage.INTAKE_NORMALIZE, List.of("intake/normalized.json"));
    m.put(Stage.DECOMPOSE, List.of("plan/decomposition.json"));
    m.put(Stage.CODEBASE_REASON, List.of("analysis/codebase.json"));
    m.put(Stage.POLICY_PREFLIGHT, List.of("analysis/policy.json"));
    m.put(Stage.SYNC_BARRIER, List.of("analysis/merged.json"));
    m.put(Stage.ARCHITECT, List.of("design/architecture.json"));
    m.put(Stage.IMPL_API, List.of("impl/api.json"));
    m.put(Stage.IMPL_STORAGE, List.of("impl/storage.json"));
    m.put(Stage.IMPL_ANALYTICS, List.of("impl/analytics.json"));
    m.put(Stage.IMPL_BARRIER, List.of("impl/merged.json"));
    m.put(Stage.TEST_VERIFY, List.of("test/report.json"));
    m.put(Stage.DOC_SYNC, List.of("docs/sync.json"));
    m.put(Stage.HITL_RELEASE_GATE, List.of("release/gate.json"));
    m.put(Stage.FINALIZE, List.of("final/summary.json"));
    return m;
  }
}
