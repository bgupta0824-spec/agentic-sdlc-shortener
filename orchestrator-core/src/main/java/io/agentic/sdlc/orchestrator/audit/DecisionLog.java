package io.agentic.sdlc.orchestrator.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.agentic.sdlc.orchestrator.model.DecisionRecord;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Append-only decision log. Each run gets runs/&lt;runId&gt;/audit.jsonl with one
 * JSON object per line. Lines are only added, never changed or removed.
 */
public final class DecisionLog {

  public static final String AUDIT_FILE_NAME = "audit.jsonl";

  private final Path runsDir;
  private final ObjectMapper mapper;
  private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

  public DecisionLog(Path runsDir) {
    this.runsDir = Objects.requireNonNull(runsDir, "runsDir must not be null");
    this.mapper = JsonMapper.builder()
        .addModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .build();
  }

  /** Returns runs/&lt;runId&gt;/audit.jsonl. */
  public Path auditFile(String runId) {
    validateRunId(runId);
    return runsDir.resolve(runId).resolve(AUDIT_FILE_NAME);
  }

  /**
   * Appends one decision. The parent must already exist in this run, except for
   * the first decision of the run. The decision id must be new.
   */
  public Path append(String runId, DecisionRecord record) {
    Objects.requireNonNull(record, "record must not be null");
    Path file = auditFile(runId);
    Object lock = locks.computeIfAbsent(runId, key -> new Object());
    synchronized (lock) {
      List<DecisionRecord> existing = readAllFrom(file);
      Set<String> ids = new HashSet<>();
      for (DecisionRecord old : existing) {
        ids.add(old.decisionId());
      }
      if (ids.contains(record.decisionId())) {
        throw new IllegalArgumentException("Duplicate decisionId: " + record.decisionId());
      }
      if (record.parentDecisionId() != null && !ids.contains(record.parentDecisionId())) {
        throw new IllegalArgumentException(
            "parentDecisionId '" + record.parentDecisionId() + "' is not in the audit log");
      }
      String line = toJson(record) + "\n";
      try {
        Files.createDirectories(file.getParent());
        Files.writeString(file, line, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      } catch (IOException e) {
        throw new UncheckedIOException("Cannot append to " + file, e);
      }
    }
    return file;
  }

  /** Reads all decisions of a run in append order. A missing file gives an empty list. */
  public List<DecisionRecord> readAll(String runId) {
    validateRunId(runId);
    Path file = runsDir.resolve(runId).resolve(AUDIT_FILE_NAME);
    Object lock = locks.computeIfAbsent(runId, key -> new Object());
    synchronized (lock) {
      return readAllFrom(file);
    }
  }

  private List<DecisionRecord> readAllFrom(Path file) {
    if (!Files.exists(file)) {
      return List.of();
    }
    List<DecisionRecord> result = new ArrayList<>();
    try {
      for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
        if (line.isBlank()) {
          continue;
        }
        result.add(mapper.readValue(line, DecisionRecord.class));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot read " + file, e);
    }
    return List.copyOf(result);
  }

  private String toJson(DecisionRecord record) {
    try {
      return mapper.writeValueAsString(record);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Cannot serialize decision " + record.decisionId(), e);
    }
  }

  private static void validateRunId(String runId) {
    if (runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
    if (runId.contains("/") || runId.contains("\\") || runId.equals(".") || runId.equals("..")) {
      throw new IllegalArgumentException("runId is not a safe folder name: " + runId);
    }
  }
}
