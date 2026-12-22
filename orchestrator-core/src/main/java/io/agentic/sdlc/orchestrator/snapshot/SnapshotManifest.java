package io.agentic.sdlc.orchestrator.snapshot;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Content of runs/&lt;runId&gt;/snapshots/manifest.json.
 * Field names match policy-pack/guardrails.yaml rule OPS-002.
 *
 * @param runId run id
 * @param createdAt time the snapshot was taken
 * @param baseCommit git commit of the source at snapshot time
 * @param sourceExisted false when the source folder did not exist; rollback then removes it
 * @param files files in the snapshot, sorted by path
 * @param checksum SHA-256 over the canonical list of files
 */
@JsonPropertyOrder({"run_id", "created_at", "base_commit", "source_existed", "files", "checksum"})
public record SnapshotManifest(
    @JsonProperty("run_id") String runId,
    @JsonProperty("created_at") Instant createdAt,
    @JsonProperty("base_commit") String baseCommit,
    @JsonProperty("source_existed") boolean sourceExisted,
    @JsonProperty("files") List<FileEntry> files,
    @JsonProperty("checksum") String checksum) {

  public SnapshotManifest {
    if (runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("run_id must not be blank");
    }
    Objects.requireNonNull(createdAt, "created_at must not be null");
    Objects.requireNonNull(baseCommit, "base_commit must not be null");
    files = files == null ? List.of() : List.copyOf(files);
    if (checksum == null || checksum.isBlank()) {
      throw new IllegalArgumentException("checksum must not be blank");
    }
  }
}
