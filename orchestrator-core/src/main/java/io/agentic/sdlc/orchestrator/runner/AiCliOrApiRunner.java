package io.agentic.sdlc.orchestrator.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.agentic.sdlc.orchestrator.graph.ActionContext;
import io.agentic.sdlc.orchestrator.graph.NodeActionResult;
import io.agentic.sdlc.orchestrator.graph.SchemaSpec;
import io.agentic.sdlc.orchestrator.graph.StageContracts;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import io.agentic.sdlc.orchestrator.model.Stage;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Live runner for authoring. Calls an AI coding CLI or API with a strict JSON
 * output contract and validates the answer against the stage schema. When a
 * ReplayStageRunner fallback is configured, any AI failure (call error, bad
 * JSON, schema mismatch) uses the recorded fixture instead.
 */
public final class AiCliOrApiRunner implements StageRunner {

  private final AiClient client;
  private final StageContracts contracts;
  private final ReplayStageRunner fallback;
  private final ObjectMapper mapper = JsonMapper.builder().build();

  public AiCliOrApiRunner(AiClient client) {
    this(client, new StageContracts(), null);
  }

  public AiCliOrApiRunner(AiClient client, ReplayStageRunner fallback) {
    this(client, new StageContracts(), fallback);
  }

  public AiCliOrApiRunner(AiClient client, StageContracts contracts, ReplayStageRunner fallback) {
    this.client = Objects.requireNonNull(client, "client must not be null");
    this.contracts = Objects.requireNonNull(contracts, "contracts must not be null");
    this.fallback = fallback;
  }

  @Override
  public String name() {
    return "ai";
  }

  public boolean hasFallback() {
    return fallback != null;
  }

  @Override
  public NodeActionResult run(ActionContext context) throws Exception {
    NodeActionResult aiResult;
    try {
      aiResult = callAi(context);
    } catch (Exception e) {
      aiResult = NodeActionResult.fail(FailureKind.TRANSIENT, "AI_CALL_FAILED: " + e.getMessage());
    }
    if (aiResult.success()) {
      List<String> schemaErrors = validateContract(context.stage(), aiResult.artifacts());
      if (schemaErrors.isEmpty()) {
        return aiResult;
      }
      NodeActionResult schemaFailure = NodeActionResult.fail(FailureKind.SCHEMA, schemaErrors);
      return fallback != null ? fallback.run(context) : schemaFailure;
    }
    return fallback != null ? fallback.run(context) : aiResult;
  }

  private NodeActionResult callAi(ActionContext context) throws Exception {
    String raw = client.complete(systemPrompt(context), userPrompt(context));
    String text = stripFences(raw);
    JsonNode root;
    try {
      root = mapper.readTree(text);
    } catch (Exception e) {
      return NodeActionResult.fail(FailureKind.SCHEMA,
          "AI_INVALID_JSON: response is not valid JSON");
    }
    if (root == null || !root.isObject() || !root.path("artifacts").isObject()) {
      return NodeActionResult.fail(FailureKind.SCHEMA,
          "AI_SCHEMA_ERROR: response must be {\"artifacts\": {...}}");
    }
    Map<String, JsonNode> artifacts = new LinkedHashMap<>();
    List<String> errors = new ArrayList<>();
    Iterator<Map.Entry<String, JsonNode>> fields = root.get("artifacts").fields();
    while (fields.hasNext()) {
      Map.Entry<String, JsonNode> e = fields.next();
      if (!isSafeArtifactPath(e.getKey())) {
        errors.add("AI_UNSAFE_ARTIFACT_PATH: " + e.getKey());
      } else if (!e.getValue().isObject()) {
        errors.add("AI_ARTIFACT_NOT_OBJECT: " + e.getKey());
      } else {
        artifacts.put(e.getKey(), e.getValue());
      }
    }
    if (!errors.isEmpty()) {
      return NodeActionResult.fail(FailureKind.SCHEMA, errors);
    }
    return NodeActionResult.ok(artifacts);
  }

  /** Checks required outputs and the strict JSON schema of every produced artifact. */
  private List<String> validateContract(Stage stage, Map<String, JsonNode> artifacts) {
    List<String> errors = new ArrayList<>();
    for (String required : contracts.requiredOutputs(stage)) {
      if (!artifacts.containsKey(required)) {
        errors.add("MISSING_OUTPUT: " + required);
      }
    }
    for (Map.Entry<String, JsonNode> e : artifacts.entrySet()) {
      SchemaSpec spec = contracts.schemaFor(e.getKey());
      if (spec != null) {
        errors.addAll(spec.validate(e.getKey(), e.getValue()));
      }
    }
    return errors;
  }

  private String systemPrompt(ActionContext context) {
    Stage stage = context.stage();
    StringBuilder sb = new StringBuilder();
    if (context.strictMode()) {
      sb.append("STRICT MODE: the previous attempt failed. Follow the schema exactly, "
          + "use only the required fields and types, and output no extra text.\n");
    }
    sb.append("You are the ").append(stage.name())
        .append(" stage worker of an automated SDLC pipeline.\n")
        .append("Return exactly one JSON object with this shape: ")
        .append("{\"artifacts\": {\"<artifact path>\": { ... }}}.\n")
        .append("No markdown, no code fences, no comments, no prose.\n");
    List<String> outputs = contracts.requiredOutputs(stage);
    if (!outputs.isEmpty()) {
      sb.append("Required artifacts for this stage:\n");
      for (String path : outputs) {
        sb.append("- ").append(path);
        SchemaSpec spec = contracts.schemaFor(path);
        if (spec != null) {
          sb.append(" fields: ").append(spec.fields().entrySet().stream()
              .map(f -> f.getKey() + ":" + f.getValue())
              .collect(Collectors.joining(", ")));
        }
        sb.append('\n');
      }
    }
    sb.append("Every artifact value must be a JSON object that follows the field types above.\n")
        .append("Never put secrets, API keys or private-IP redirect targets in an artifact.\n");
    return sb.toString();
  }

  private String userPrompt(ActionContext context) {
    StringBuilder sb = new StringBuilder();
    sb.append("Run: ").append(context.state().runId())
        .append("\nScenario: ").append(context.state().scenarioId())
        .append("\nMode: ").append(context.state().mode())
        .append("\nStage: ").append(context.stage())
        .append("\nPlan version: ").append(context.state().planVersion())
        .append("\nAttempt: ").append(context.attempt())
        .append("\nStrict mode: ").append(context.strictMode())
        .append("\nInput artifacts (JSON):\n");
    try {
      sb.append(mapper.writerWithDefaultPrettyPrinter()
          .writeValueAsString(context.inputs()));
    } catch (Exception e) {
      sb.append("{}");
    }
    return sb.toString();
  }

  private static String stripFences(String raw) {
    String text = raw == null ? "" : raw.trim();
    if (text.startsWith("```")) {
      int firstNewline = text.indexOf('\n');
      if (firstNewline >= 0) {
        text = text.substring(firstNewline + 1).trim();
      }
      if (text.endsWith("```")) {
        text = text.substring(0, text.length() - 3).trim();
      }
    } else if (!text.startsWith("{")) {
      int start = text.indexOf('{');
      int end = text.lastIndexOf('}');
      if (start >= 0 && end > start) {
        text = text.substring(start, end + 1);
      }
    }
    return text;
  }

  private static boolean isSafeArtifactPath(String path) {
    return path != null && !path.isBlank() && !path.startsWith("/") && !path.startsWith("\\")
        && !path.contains("\\") && !path.contains(":") && !path.equals("..")
        && !path.startsWith("../") && !path.contains("/../") && !path.endsWith("/..");
  }
}
