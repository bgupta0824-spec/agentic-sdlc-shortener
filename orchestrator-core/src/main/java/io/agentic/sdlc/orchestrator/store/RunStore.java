package io.agentic.sdlc.orchestrator.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.agentic.sdlc.orchestrator.graph.RunNotFoundException;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.util.Hashing;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;

/**
 * Persists run checkpoints at runs/&lt;runId&gt;/state.json and artifacts at
 * runs/&lt;runId&gt;/artifacts/&lt;path&gt;.
 */
public final class RunStore {

  public static final String STATE_FILE = "state.json";
  public static final String ARTIFACTS_DIR = "artifacts";

  private final Path runsDir;
  private final ObjectMapper mapper;

  public RunStore(Path runsDir) {
    this.runsDir = Objects.requireNonNull(runsDir, "runsDir must not be null");
    this.mapper = JsonMapper.builder()
        .addModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .build();
  }

  public Path runDir(String runId) {
    validateRunId(runId);
    return runsDir.resolve(runId);
  }

  public Path stateFile(String runId) {
    return runDir(runId).resolve(STATE_FILE);
  }

  public Path artifactsDir(String runId) {
    return runDir(runId).resolve(ARTIFACTS_DIR);
  }

  public boolean exists(String runId) {
    return Files.isRegularFile(stateFile(runId));
  }

  /** Sorted run ids that have a saved state.json checkpoint. */
  public java.util.List<String> listRunIds() {
    if (!Files.isDirectory(runsDir)) {
      return java.util.List.of();
    }
    try (var dirs = Files.list(runsDir)) {
      return dirs.filter(Files::isDirectory)
          .filter(p -> Files.isRegularFile(p.resolve(STATE_FILE)))
          .map(p -> p.getFileName().toString())
          .sorted()
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot list runs in " + runsDir, e);
    }
  }

  /** Writes the checkpoint atomically. */
  public void save(RunState state) {
    Objects.requireNonNull(state, "state must not be null");
    Path file = stateFile(state.runId());
    try {
      Files.createDirectories(file.getParent());
      byte[] bytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(state);
      Path tmp = file.resolveSibling(STATE_FILE + ".tmp");
      Files.write(tmp, bytes);
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot save run state " + file, e);
    }
  }

  public RunState load(String runId) {
    Path file = stateFile(runId);
    if (!Files.isRegularFile(file)) {
      throw new RunNotFoundException("Run not found: " + runId);
    }
    try {
      return mapper.readValue(file.toFile(), RunState.class);
    } catch (IOException e) {
      throw new IllegalStateException("Cannot read run state " + file, e);
    }
  }

  /** Serialized artifact bytes. The same bytes are written and hashed. */
  public byte[] artifactBytes(JsonNode node) {
    try {
      return mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(node);
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot serialize artifact", e);
    }
  }

  public String digestOf(JsonNode node) {
    return Hashing.sha256Hex(artifactBytes(node));
  }

  public String saveArtifact(String runId, String artifactPath, JsonNode node) {
    Objects.requireNonNull(node, "artifact node must not be null");
    Path file = safeArtifactPath(runId, artifactPath);
    byte[] bytes = artifactBytes(node);
    try {
      Files.createDirectories(file.getParent());
      Files.write(file, bytes);
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot save artifact " + artifactPath, e);
    }
    return Hashing.sha256Hex(bytes);
  }

  public byte[] readArtifactBytes(String runId, String artifactPath) throws IOException {
    return Files.readAllBytes(safeArtifactPath(runId, artifactPath));
  }

  public void deleteArtifact(String runId, String artifactPath) {
    try {
      Files.deleteIfExists(safeArtifactPath(runId, artifactPath));
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot delete artifact " + artifactPath, e);
    }
  }

  private Path safeArtifactPath(String runId, String artifactPath) {
    if (artifactPath == null || artifactPath.isBlank() || artifactPath.startsWith("/")
        || artifactPath.startsWith("\\") || artifactPath.contains("\\")
        || artifactPath.contains(":") || artifactPath.equals("..")
        || artifactPath.startsWith("../") || artifactPath.contains("/../")
        || artifactPath.endsWith("/..")) {
      throw new IllegalArgumentException("Unsafe artifact path: " + artifactPath);
    }
    Path base = artifactsDir(runId).toAbsolutePath().normalize();
    Path resolved = base.resolve(artifactPath).normalize();
    if (!resolved.startsWith(base)) {
      throw new IllegalArgumentException("Artifact path escapes run dir: " + artifactPath);
    }
    return resolved;
  }

  public static void validateRunId(String runId) {
    if (runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
    if (runId.contains("/") || runId.contains("\\") || runId.equals(".") || runId.equals("..")) {
      throw new IllegalArgumentException("runId is not a safe folder name: " + runId);
    }
  }
}
