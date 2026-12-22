package io.agentic.sdlc.orchestrator.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RunStateTest {

  private static final String HASH_A = "a".repeat(64);
  private static final String HASH_B = "b".repeat(64);

  @Test
  void startCreatesRunningStateWithEmptyArtifacts() {
    RunState state = RunState.start("run-1", "scenario-1", RunMode.GREENFIELD, "analysis");
    assertEquals(RunStatus.RUNNING, state.status());
    assertEquals(0, state.planVersion());
    assertTrue(state.artifacts().isEmpty());
    assertNull(state.pendingApproval());
  }

  @Test
  void transitionsReturnNewRecordsAndKeepOldState() {
    RunState start = RunState.start("run-1", "scenario-1", RunMode.BROWNFIELD, "analysis");
    RunState planned = start
        .withStage("implementation")
        .withPlanVersion(1)
        .withArtifact("plan.md", HASH_A);

    assertEquals("analysis", start.currentStage());
    assertEquals(0, start.planVersion());
    assertTrue(start.artifacts().isEmpty());

    assertEquals("implementation", planned.currentStage());
    assertEquals(1, planned.planVersion());
    assertEquals(Map.of("plan.md", HASH_A), planned.artifacts());
  }

  @Test
  void artifactsAreImmutableAndCopied() {
    Map<String, String> input = new HashMap<>();
    input.put("a.txt", HASH_A);
    RunState state = new RunState("run-1", "s", RunMode.GREENFIELD, "plan", 0, input, null,
        RunStatus.RUNNING);
    input.put("b.txt", HASH_B);

    assertEquals(1, state.artifacts().size());
    assertThrows(UnsupportedOperationException.class,
        () -> state.artifacts().put("c.txt", HASH_B));

    RunState withMore = state.withArtifact("b.txt", HASH_B);
    assertEquals(2, withMore.artifacts().size());
    assertEquals(1, state.artifacts().size());
  }

  @Test
  void rejectsBadArtifactDigest() {
    assertThrows(IllegalArgumentException.class,
        () -> RunState.start("r", "s", RunMode.GREENFIELD, "plan").withArtifact("a.txt", "xyz"));
    assertThrows(IllegalArgumentException.class,
        () -> RunState.start("r", "s", RunMode.GREENFIELD, "plan")
            .withArtifact("a.txt", "A".repeat(64)));
  }

  @Test
  void hitlStatusRequiresAndClearsPendingApproval() {
    PendingApproval approval = new PendingApproval(
        "appr-1", "HITL-001-db-schema-migration", "implementation", "Schema change", Instant.now(),
        0, "a".repeat(64));
    RunState waiting = RunState.start("r", "s", RunMode.BROWNFIELD, "implementation")
        .waitForApproval(approval);
    assertEquals(RunStatus.WAITING_HITL, waiting.status());
    assertEquals(approval, waiting.pendingApproval());

    RunState resumed = waiting.resolveApproval();
    assertEquals(RunStatus.RUNNING, resumed.status());
    assertNull(resumed.pendingApproval());

    assertThrows(IllegalArgumentException.class,
        () -> new RunState("r", "s", RunMode.GREENFIELD, "plan", 0, Map.of(), null,
            RunStatus.WAITING_HITL));
    assertThrows(IllegalArgumentException.class,
        () -> new RunState("r", "s", RunMode.GREENFIELD, "plan", 0, Map.of(), approval,
            RunStatus.RUNNING));
    assertThrows(IllegalArgumentException.class, () -> waiting.withStatus(RunStatus.COMPLETED));
    assertEquals(RunStatus.COMPLETED, resumed.withStatus(RunStatus.COMPLETED).status());
  }

  @Test
  void nextPlanVersionIncrements() {
    RunState s = RunState.start("r", "s", RunMode.AMBIGUOUS, "analysis");
    assertEquals(1, s.nextPlanVersion().planVersion());
    assertEquals(2, s.nextPlanVersion().nextPlanVersion().planVersion());
  }
}
