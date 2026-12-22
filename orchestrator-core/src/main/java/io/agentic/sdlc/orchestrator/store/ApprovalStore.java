package io.agentic.sdlc.orchestrator.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.agentic.sdlc.orchestrator.model.PendingApproval;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Persists HITL decisions at runs/&lt;runId&gt;/approvals/&lt;gateId&gt;.json.
 * An approval survives a restart, so the resumed run sees it.
 */
public final class ApprovalStore {

  public static final String APPROVALS_DIR = "approvals";
  public static final String APPROVED = "APPROVED";
  public static final String REJECTED = "REJECTED";

  /** One recorded human decision. */
  public record ApprovalDecision(String gateId, String runId, String ruleId, String stage,
                                 String decision, String approver, String reason,
                                 Instant decidedAt) {
  }

  private final Path runsDir;
  private final ObjectMapper mapper;

  public ApprovalStore(Path runsDir) {
    this.runsDir = Objects.requireNonNull(runsDir, "runsDir must not be null");
    this.mapper = JsonMapper.builder()
        .addModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .build();
  }

  public Path decisionFile(String runId, String gateId) {
    RunStore.validateRunId(runId);
    if (gateId == null || !gateId.matches("[A-Za-z0-9._-]+")) {
      throw new IllegalArgumentException("gateId is not a safe file name: " + gateId);
    }
    return runsDir.resolve(runId).resolve(APPROVALS_DIR).resolve(gateId + ".json");
  }

  public void recordDecision(String runId, PendingApproval pending, String decision,
      String approver, String reason) {
    String gateId = pending.approvalId();
    Path file = decisionFile(runId, gateId);
    ApprovalDecision record = new ApprovalDecision(gateId, runId, pending.ruleId(),
        pending.stage(), decision, approver, reason, Instant.now());
    try {
      Files.createDirectories(file.getParent());
      mapper.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), record);
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot save approval " + file, e);
    }
  }

  public Optional<ApprovalDecision> find(String runId, String gateId) {
    Path file;
    try {
      file = decisionFile(runId, gateId);
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try {
      return Optional.of(mapper.readValue(file.toFile(), ApprovalDecision.class));
    } catch (IOException e) {
      throw new IllegalStateException("Cannot read approval " + file, e);
    }
  }

  public boolean isApproved(String runId, String gateId) {
    return find(runId, gateId)
        .map(d -> APPROVED.equals(d.decision()))
        .orElse(false);
  }

  /** True when any earlier APPROVED gate of the run covered this rule id. */
  public boolean isRuleApproved(String runId, String ruleId) {
    RunStore.validateRunId(runId);
    Path dir = runsDir.resolve(runId).resolve(APPROVALS_DIR);
    if (!Files.isDirectory(dir)) {
      return false;
    }
    try (var files = Files.list(dir)) {
      for (Path file : files.toList()) {
        try {
          ApprovalDecision decision = mapper.readValue(file.toFile(), ApprovalDecision.class);
          if (APPROVED.equals(decision.decision()) && decision.ruleId() != null
              && java.util.Arrays.asList(decision.ruleId().split(",")).contains(ruleId)) {
            return true;
          }
        } catch (IOException ignored) {
          // Ignore unreadable approval files.
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot list approvals in " + dir, e);
    }
    return false;
  }
}
