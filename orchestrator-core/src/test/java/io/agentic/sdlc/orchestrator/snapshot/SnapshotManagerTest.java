package io.agentic.sdlc.orchestrator.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnapshotManagerTest {

  @TempDir
  Path tempDir;

  private Path runsDir() {
    return tempDir.resolve("runs");
  }

  private Path createServiceTree() throws IOException {
    Path svc = tempDir.resolve("services/url-shortener");
    Files.createDirectories(svc.resolve("src/main/java"));
    Files.createDirectories(svc.resolve("empty-dir"));
    Files.writeString(svc.resolve("pom.xml"), "<project>old</project>", StandardCharsets.UTF_8);
    Files.writeString(svc.resolve("src/main/java/App.java"), "class App {}", StandardCharsets.UTF_8);
    return svc;
  }

  @Test
  void takesSnapshotWithManifestFieldsAndChecksum() throws IOException {
    Path svc = createServiceTree();
    SnapshotManager manager = new SnapshotManager(runsDir());

    SnapshotManifest manifest = manager.takeSnapshot("run-1", svc, "abc123");

    assertEquals("run-1", manifest.runId());
    assertEquals("abc123", manifest.baseCommit());
    assertTrue(manifest.sourceExisted());
    assertTrue(manifest.createdAt() != null);
    assertEquals(List.of("pom.xml", "src/main/java/App.java"),
        manifest.files().stream().map(FileEntry::path).sorted().toList());
    assertEquals(SnapshotManager.checksumOf(manifest.files()), manifest.checksum());
    assertEquals(manifest, manager.verify("run-1"));

    Path manifestFile = runsDir().resolve("run-1/snapshots/manifest.json");
    assertTrue(Files.isRegularFile(manifestFile));
    JsonNode json = new ObjectMapper().readTree(manifestFile.toFile());
    for (String field : List.of("run_id", "created_at", "base_commit", "files", "checksum")) {
      assertTrue(json.has(field), "manifest needs field " + field);
    }
    assertEquals("run-1", json.get("run_id").asText());
    assertTrue(json.get("files").isArray());
  }

  @Test
  void rollbackRestoresExactPriorState() throws IOException {
    Path svc = createServiceTree();
    Path app = svc.resolve("src/main/java/App.java");
    SnapshotManager manager = new SnapshotManager(runsDir());
    manager.takeSnapshot("run-1", svc, "abc123");

    // Simulate a file-write stage: change a file, add a file, add a folder, delete a file.
    Files.writeString(app, "class App { broken }", StandardCharsets.UTF_8);
    Files.writeString(svc.resolve("new-file.txt"), "added later", StandardCharsets.UTF_8);
    Files.createDirectories(svc.resolve("generated"));
    Files.writeString(svc.resolve("generated/x.txt"), "x", StandardCharsets.UTF_8);
    Files.delete(svc.resolve("pom.xml"));

    SnapshotManifest restored = manager.rollback("run-1", svc);

    assertEquals("abc123", restored.baseCommit());
    assertEquals("<project>old</project>", Files.readString(svc.resolve("pom.xml")));
    assertEquals("class App {}", Files.readString(app));
    assertFalse(Files.exists(svc.resolve("new-file.txt")));
    assertFalse(Files.exists(svc.resolve("generated")));
    assertTrue(Files.isDirectory(svc.resolve("empty-dir")));
  }

  @Test
  void rollbackWorksWhenSourceFolderDidNotExist() throws IOException {
    Path svc = tempDir.resolve("services/url-shortener");
    SnapshotManager manager = new SnapshotManager(runsDir());

    SnapshotManifest manifest = manager.takeSnapshot("run-1", svc, "abc123");
    assertFalse(manifest.sourceExisted());
    assertTrue(manifest.files().isEmpty());

    Files.createDirectories(svc);
    Files.writeString(svc.resolve("a.txt"), "generated", StandardCharsets.UTF_8);

    manager.rollback("run-1", svc);
    assertFalse(Files.exists(svc));
  }

  @Test
  void tamperedTreeFailsVerificationAndRollback() throws IOException {
    Path svc = createServiceTree();
    SnapshotManager manager = new SnapshotManager(runsDir());
    manager.takeSnapshot("run-1", svc, "abc123");

    Files.writeString(runsDir().resolve("run-1/snapshots/tree/pom.xml"), "<project>evil</project>",
        StandardCharsets.UTF_8);

    assertThrows(SnapshotException.class, () -> manager.verify("run-1"));
    assertThrows(SnapshotException.class, () -> manager.rollback("run-1", svc));
    // The rollback must not touch the target when verification fails.
    assertTrue(Files.isRegularFile(svc.resolve("pom.xml")));
  }

  @Test
  void tamperedManifestChecksumIsRejected() throws IOException {
    Path svc = createServiceTree();
    SnapshotManager manager = new SnapshotManager(runsDir());
    manager.takeSnapshot("run-1", svc, "abc123");

    Path manifest = manager.manifestPath("run-1");
    String text = Files.readString(manifest, StandardCharsets.UTF_8);
    String tampered = text.replaceFirst("\"checksum\" : \"[0-9a-f]{64}\"",
        "\"checksum\" : \"" + "0".repeat(64) + "\"");
    Files.writeString(manifest, tampered, StandardCharsets.UTF_8);

    assertThrows(SnapshotException.class, () -> manager.verify("run-1"));
  }

  @Test
  void rollbackWithoutSnapshotIsRejected() {
    SnapshotManager manager = new SnapshotManager(runsDir());
    assertFalse(manager.hasSnapshot("run-404"));
    assertThrows(SnapshotException.class,
        () -> manager.rollback("run-404", tempDir.resolve("services/url-shortener")));
  }

  @Test
  void retakeReplacesPreviousSnapshot() throws IOException {
    Path svc = createServiceTree();
    SnapshotManager manager = new SnapshotManager(runsDir());
    manager.takeSnapshot("run-1", svc, "v1");
    Files.writeString(svc.resolve("pom.xml"), "<project>v2</project>", StandardCharsets.UTF_8);
    manager.takeSnapshot("run-1", svc, "v2");
    Files.writeString(svc.resolve("pom.xml"), "<project>v3</project>", StandardCharsets.UTF_8);

    manager.rollback("run-1", svc);
    assertEquals("<project>v2</project>", Files.readString(svc.resolve("pom.xml")));
    assertEquals(2, manager.readManifest("run-1").files().size());
  }
}
