package io.agentic.sdlc.orchestrator.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.agentic.sdlc.orchestrator.graph.ActionContext;
import io.agentic.sdlc.orchestrator.graph.NodeActionResult;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import io.agentic.sdlc.orchestrator.model.Stage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic runner for grading and CI. Reads pre-recorded stage outputs
 * from scenarios/&lt;scenarioId&gt;/fixtures/. Lookup order: &lt;STAGE&gt;.&lt;runId&gt;.json
 * (per-run variant), then &lt;STAGE&gt;.v&lt;planVersion&gt;.json (re-plan version),
 * then &lt;STAGE&gt;.json.
 *
 * <p>Fixture format:
 * <pre>
 * {
 *   "artifacts": { "path/in/run.json": { ... } },
 *   "patches":   [ { "path": "src/App.java", "content": "..." } ],  // optional
 *   "failure":   { "kind": "CONTRACT_INVALIDATED", "violations": ["..."] } // optional
 * }
 * </pre>
 * A fixture with a "failure" object replays a recorded failure instead of artifacts.
 */
public final class ReplayStageRunner implements StageRunner {

  public static final String FIXTURES_DIR = "fixtures";

  private final Path scenariosDir;
  private final Path workspaceDir;
  private final ObjectMapper mapper;

  public ReplayStageRunner(Path scenariosDir) {
    this(scenariosDir, null);
  }

  /** workspaceDir is the folder that optional fixture "patches" write into. */
  public ReplayStageRunner(Path scenariosDir, Path workspaceDir) {
    this.scenariosDir = Objects.requireNonNull(scenariosDir, "scenariosDir must not be null");
    this.workspaceDir = workspaceDir;
    this.mapper = JsonMapper.builder().build();
  }

  @Override
  public String name() {
    return "replay";
  }

  public Path fixturesDir(String scenarioId) {
    return scenariosDir.resolve(scenarioId).resolve(FIXTURES_DIR);
  }

  @Override
  public NodeActionResult run(ActionContext context) {
    String scenarioId = context.state().scenarioId();
    if (!isSafeSegment(scenarioId)) {
      return NodeActionResult.fail(FailureKind.SCHEMA,
          "REPLAY_UNSAFE_SCENARIO_ID: " + scenarioId);
    }
    Stage stage = context.stage();
    int planVersion = context.state().planVersion();
    Path fixtures = fixturesDir(scenarioId);
    Path file = null;
    String runId = context.state().runId();
    if (isSafeSegment(runId)) {
      Path runVariant = fixtures.resolve(stage.name() + "." + runId + ".json");
      if (Files.isRegularFile(runVariant)) {
        file = runVariant;
      }
    }
    if (file == null) {
      Path versionVariant = fixtures.resolve(stage.name() + ".v" + planVersion + ".json");
      file = Files.isRegularFile(versionVariant)
          ? versionVariant : fixtures.resolve(stage.name() + ".json");
    }
    if (!Files.isRegularFile(file)) {
      return NodeActionResult.fail(FailureKind.SCHEMA,
          "REPLAY_FIXTURE_MISSING: " + stage.name() + " for scenario '" + scenarioId + "'");
    }
    JsonNode root;
    try {
      root = mapper.readTree(file.toFile());
    } catch (IOException e) {
      return NodeActionResult.fail(FailureKind.SCHEMA,
          "REPLAY_FIXTURE_INVALID_JSON: " + file.getFileName());
    }
    if (root == null || !root.isObject()) {
      return NodeActionResult.fail(FailureKind.SCHEMA,
          "REPLAY_FIXTURE_INVALID: " + file.getFileName() + " must be a JSON object");
    }
    JsonNode failure = root.get("failure");
    if (failure != null && !failure.isNull()) {
      if (!failure.isObject()) {
        return NodeActionResult.fail(FailureKind.SCHEMA,
            "REPLAY_FIXTURE_INVALID_FAILURE: " + file.getFileName());
      }
      FailureKind kind;
      try {
        kind = FailureKind.valueOf(failure.path("kind").asText(""));
      } catch (IllegalArgumentException e) {
        return NodeActionResult.fail(FailureKind.SCHEMA,
            "REPLAY_FIXTURE_INVALID_FAILURE_KIND: " + failure.path("kind").asText(""));
      }
      List<String> violations = new java.util.ArrayList<>();
      for (JsonNode v : failure.path("violations")) {
        violations.add(v.asText());
      }
      if (violations.isEmpty()) {
        violations.add("REPLAY_RECORDED_FAILURE");
      }
      return NodeActionResult.fail(kind, violations);
    }
    if (!root.path("artifacts").isObject()) {
      return NodeActionResult.fail(FailureKind.SCHEMA,
          "REPLAY_FIXTURE_INVALID: " + file.getFileName() + " needs an 'artifacts' object");
    }
    Map<String, JsonNode> artifacts = new LinkedHashMap<>();
    Iterator<Map.Entry<String, JsonNode>> fields = root.get("artifacts").fields();
    while (fields.hasNext()) {
      Map.Entry<String, JsonNode> e = fields.next();
      if (!isSafeArtifactPath(e.getKey())) {
        return NodeActionResult.fail(FailureKind.SCHEMA,
            "REPLAY_FIXTURE_UNSAFE_PATH: " + e.getKey());
      }
      if (!e.getValue().isObject()) {
        return NodeActionResult.fail(FailureKind.SCHEMA,
            "REPLAY_FIXTURE_ARTIFACT_NOT_OBJECT: " + e.getKey());
      }
      artifacts.put(e.getKey(), e.getValue());
    }
    JsonNode patches = root.get("patches");
    if (patches != null && !patches.isNull()) {
      if (!patches.isArray()) {
        return NodeActionResult.fail(FailureKind.SCHEMA,
            "REPLAY_FIXTURE_INVALID_PATCHES: " + file.getFileName());
      }
      String patchError = applyPatches(patches);
      if (patchError != null) {
        return NodeActionResult.fail(FailureKind.SCHEMA, patchError);
      }
    }
    return NodeActionResult.ok(artifacts);
  }

  private String applyPatches(JsonNode patches) {
    if (patches.isEmpty()) {
      return null;
    }
    if (workspaceDir == null) {
      return "REPLAY_PATCH_NO_WORKSPACE: patches need a workspaceDir";
    }
    Path base = workspaceDir.toAbsolutePath().normalize();
    for (JsonNode patch : patches) {
      String path = patch.path("path").asText("");
      if (!isSafeArtifactPath(path)) {
        return "REPLAY_PATCH_UNSAFE_PATH: " + path;
      }
      JsonNode content = patch.get("content");
      if (content == null || !content.isTextual()) {
        return "REPLAY_PATCH_MISSING_CONTENT: " + path;
      }
      Path target = base.resolve(path).normalize();
      if (!target.startsWith(base)) {
        return "REPLAY_PATCH_UNSAFE_PATH: " + path;
      }
      try {
        Files.createDirectories(target.getParent());
        Files.writeString(target, content.asText(), StandardCharsets.UTF_8);
      } catch (IOException e) {
        return "REPLAY_PATCH_WRITE_FAILED: " + path + " (" + e.getMessage() + ")";
      }
    }
    return null;
  }

  private static boolean isSafeSegment(String value) {
    return value != null && !value.isBlank() && !value.equals(".") && !value.equals("..")
        && !value.contains("/") && !value.contains("\\") && !value.contains(":");
  }

  private static boolean isSafeArtifactPath(String path) {
    return path != null && !path.isBlank() && !path.startsWith("/") && !path.startsWith("\\")
        && !path.contains("\\") && !path.contains(":") && !path.equals("..")
        && !path.startsWith("../") && !path.contains("/../") && !path.endsWith("/..");
  }
}
