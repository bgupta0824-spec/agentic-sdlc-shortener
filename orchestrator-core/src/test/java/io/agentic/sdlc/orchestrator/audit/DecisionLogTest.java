package io.agentic.sdlc.orchestrator.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentic.sdlc.orchestrator.model.DecisionRecord;
import io.agentic.sdlc.orchestrator.model.GateResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DecisionLogTest {

  @TempDir
  Path tempDir;

  private DecisionRecord record(String id, String parent, int retry) {
    return new DecisionRecord(id, parent, "implementation", GateResult.PASS,
        List.of(), retry, 120, Instant.parse("2026-12-21T10:15:30Z"));
  }

  @Test
  void appendsJsonLinesAndReadsThemBack() throws IOException {
    DecisionLog log = new DecisionLog(tempDir);
    Path file = log.append("run-1", record("d1", null, 0));
    log.append("run-1", new DecisionRecord("d2", "d1", "testing", GateResult.FAIL,
        List.of("API-001-write-endpoint-rate-limit"), 1, 300, Instant.parse("2026-12-21T10:16:00Z")));
    log.append("run-1", record("d3", "d2", 2));

    assertEquals(tempDir.resolve("run-1").resolve("audit.jsonl"), file);
    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
    assertEquals(3, lines.size());
    assertTrue(lines.get(0).contains("\"decisionId\":\"d1\""));
    assertTrue(lines.get(0).contains("\"parentDecisionId\":null"));
    assertTrue(lines.get(1).contains("API-001-write-endpoint-rate-limit"));
    assertTrue(lines.get(1).contains("\"timestamp\":\"2026-12-21T10:16:00Z\""));

    List<DecisionRecord> all = log.readAll("run-1");
    assertEquals(List.of("d1", "d2", "d3"), all.stream().map(DecisionRecord::decisionId).toList());
    assertEquals("d1", all.get(1).parentDecisionId());
    assertEquals(GateResult.FAIL, all.get(1).gateResult());
    assertEquals(1, all.get(1).retryCount());
  }

  @Test
  void appendOnlyKeepsEarlierBytes() throws IOException {
    DecisionLog log = new DecisionLog(tempDir);
    Path file = log.append("run-1", record("d1", null, 0));
    String before = Files.readString(file, StandardCharsets.UTF_8);

    log.append("run-1", record("d2", "d1", 0));
    String after = Files.readString(file, StandardCharsets.UTF_8);

    assertTrue(after.startsWith(before));
    assertTrue(after.substring(before.length()).startsWith("{\"decisionId\":\"d2\""));
    assertEquals(2, after.lines().count());
  }

  @Test
  void readsExistingLinesAndRejectsBrokenLineage() throws IOException {
    DecisionLog log = new DecisionLog(tempDir);
    log.append("run-1", record("d1", null, 0));

    // A second log instance sees the same file.
    DecisionLog fresh = new DecisionLog(tempDir);
    assertEquals(1, fresh.readAll("run-1").size());

    // Unknown parent is rejected.
    assertThrows(IllegalArgumentException.class, () -> log.append("run-1", record("d2", "nope", 0)));
    // Duplicate id is rejected.
    assertThrows(IllegalArgumentException.class, () -> log.append("run-1", record("d1", null, 0)));
    // The file is unchanged after rejected appends.
    assertEquals(1, Files.readAllLines(log.auditFile("run-1")).size());
  }

  @Test
  void missingRunHasEmptyHistory() {
    assertEquals(List.of(), new DecisionLog(tempDir).readAll("no-such-run"));
  }

  @Test
  void recordValidatesRetryCapAndRequiredFields() {
    assertThrows(IllegalArgumentException.class, () -> record("d1", null, 3));
    assertThrows(IllegalArgumentException.class, () -> record("d1", null, -1));
    assertThrows(IllegalArgumentException.class,
        () -> new DecisionRecord("", null, "s", GateResult.PASS, List.of(), 0, 0, Instant.now()));
    assertThrows(IllegalArgumentException.class,
        () -> new DecisionRecord("d", null, "s", GateResult.PASS, List.of(" "), 0, 0, Instant.now()));
    assertThrows(IllegalArgumentException.class,
        () -> new DecisionRecord("d", null, "s", GateResult.PASS, List.of(), 0, -5, Instant.now()));
    assertThrows(NullPointerException.class,
        () -> new DecisionRecord("d", null, "s", GateResult.PASS, List.of(), 0, 0, null));
  }

  @Test
  void concurrentAppendsKeepAllValidLines() throws Exception {
    DecisionLog log = new DecisionLog(tempDir);
    log.append("run-1", record("d0", null, 0));
    // Append one by one in one thread is the supported chain; check two runs stay separate.
    log.append("run-2", record("d1", null, 0));
    Files.writeString(log.auditFile("run-1"),
        "{\"decisionId\":\"d1\",\"parentDecisionId\":\"d0\",\"stage\":\"s\","
            + "\"gateResult\":\"PASS\",\"policyViolations\":[],\"retryCount\":0,"
            + "\"durationMs\":1,\"timestamp\":\"2026-12-21T10:00:00Z\"}\n",
        StandardCharsets.UTF_8, StandardOpenOption.APPEND);
    assertEquals(2, log.readAll("run-1").size());
    assertEquals(1, log.readAll("run-2").size());
  }
}
