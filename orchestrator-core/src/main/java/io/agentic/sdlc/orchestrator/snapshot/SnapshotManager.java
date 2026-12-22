package io.agentic.sdlc.orchestrator.snapshot;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.agentic.sdlc.orchestrator.util.Hashing;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Takes a full copy of a folder before a file-write stage and restores that exact
 * state on rollback. Layout:
 *
 * <pre>
 * runs/&lt;runId&gt;/snapshots/manifest.json   run_id, created_at, base_commit, files, checksum
 * runs/&lt;runId&gt;/snapshots/tree/...        copy of the source folder
 * </pre>
 */
public final class SnapshotManager {

  public static final String SNAPSHOTS_DIR = "snapshots";
  public static final String MANIFEST_FILE = "manifest.json";
  public static final String TREE_DIR = "tree";

  private final Path runsDir;
  private final ObjectMapper mapper;

  public SnapshotManager(Path runsDir) {
    this.runsDir = Objects.requireNonNull(runsDir, "runsDir must not be null");
    this.mapper = JsonMapper.builder()
        .addModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build();
  }

  /** Returns the snapshot folder of a run. */
  public Path snapshotDir(String runId) {
    validateRunId(runId);
    return runsDir.resolve(runId).resolve(SNAPSHOTS_DIR);
  }

  /** Returns runs/&lt;runId&gt;/snapshots/manifest.json. */
  public Path manifestPath(String runId) {
    return snapshotDir(runId).resolve(MANIFEST_FILE);
  }

  /** Returns true when a valid manifest file exists for the run. */
  public boolean hasSnapshot(String runId) {
    return Files.isRegularFile(manifestPath(runId));
  }

  /**
   * Copies sourceDir to runs/&lt;runId&gt;/snapshots/tree and writes the manifest.
   * A previous snapshot of the same run is replaced.
   */
  public SnapshotManifest takeSnapshot(String runId, Path sourceDir, String baseCommit) {
    Objects.requireNonNull(sourceDir, "sourceDir must not be null");
    Objects.requireNonNull(baseCommit, "baseCommit must not be null");
    Path dir = snapshotDir(runId);
    Path tree = dir.resolve(TREE_DIR);
    Path manifestFile = dir.resolve(MANIFEST_FILE);

    boolean sourceExisted = Files.isDirectory(sourceDir);
    try {
      if (Files.exists(dir)) {
        deleteRecursively(dir);
      }
      Files.createDirectories(tree);

      List<FileEntry> entries = new ArrayList<>();
      if (sourceExisted) {
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(sourceDir)) {
          paths = walk.sorted(Comparator.naturalOrder()).toList();
        }
        for (Path source : paths) {
          Path relative = sourceDir.relativize(source);
          if (relative.toString().isEmpty()) {
            continue;
          }
          Path target = tree.resolve(relative);
          if (Files.isDirectory(source)) {
            Files.createDirectories(target);
          } else if (Files.isRegularFile(source)) {
            copyFile(source, target);
            String relPath = toUnixPath(relative);
            entries.add(new FileEntry(relPath, Hashing.sha256Hex(source), Files.size(source)));
          }
        }
      }
      entries.sort(Comparator.comparing(FileEntry::path));

      SnapshotManifest manifest = new SnapshotManifest(
          runId, Instant.now(), baseCommit, sourceExisted, entries, checksumOf(entries));
      mapper.writerWithDefaultPrettyPrinter().writeValue(manifestFile.toFile(), manifest);
      return manifest;
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot take snapshot for run " + runId, e);
    }
  }

  /** Reads the manifest of a run. */
  public SnapshotManifest readManifest(String runId) {
    Path file = manifestPath(runId);
    if (!Files.isRegularFile(file)) {
      throw new SnapshotException("No snapshot manifest at " + file);
    }
    try {
      return mapper.readValue(file.toFile(), SnapshotManifest.class);
    } catch (IOException e) {
      throw new SnapshotException("Cannot read snapshot manifest " + file, e);
    }
  }

  /**
   * Checks the manifest checksum and every file in the snapshot tree.
   * Returns the manifest when all checks pass.
   */
  public SnapshotManifest verify(String runId) {
    SnapshotManifest manifest = readManifest(runId);
    if (!runId.equals(manifest.runId())) {
      throw new SnapshotException(
          "Manifest run_id '" + manifest.runId() + "' does not match run '" + runId + "'");
    }
    String actualChecksum = checksumOf(manifest.files());
    if (!actualChecksum.equals(manifest.checksum())) {
      throw new SnapshotException(
          "Manifest checksum mismatch. Expected " + manifest.checksum() + ", got " + actualChecksum);
    }
    Path tree = snapshotDir(runId).resolve(TREE_DIR);
    if (!Files.isDirectory(tree)) {
      throw new SnapshotException("Snapshot tree is missing at " + tree);
    }
    for (FileEntry entry : manifest.files()) {
      Path file = tree.resolve(entry.path());
      if (!Files.isRegularFile(file)) {
        throw new SnapshotException("Snapshot file is missing: " + entry.path());
      }
      try {
        long size = Files.size(file);
        String digest = Hashing.sha256Hex(file);
        if (size != entry.size() || !digest.equals(entry.sha256())) {
          throw new SnapshotException("Snapshot file does not match manifest: " + entry.path());
        }
      } catch (IOException e) {
        throw new UncheckedIOException("Cannot verify snapshot file " + file, e);
      }
    }
    // No extra files are allowed in the tree.
    try (Stream<Path> walk = Files.walk(tree)) {
      List<Path> actualFiles = walk.filter(Files::isRegularFile).toList();
      if (actualFiles.size() != manifest.files().size()) {
        throw new SnapshotException("Snapshot tree has files that are not in the manifest");
      }
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot list snapshot tree " + tree, e);
    }
    return manifest;
  }

  /**
   * Restores targetDir to the exact state at snapshot time. The manifest and
   * tree are verified before targetDir is touched. Files are restored in place:
   * the root folder is kept, changed and missing files are copied back, and
   * files or folders added after the snapshot are removed. This also works when
   * another process runs from targetDir (for example the URL shortener on
   * Windows, which locks the working folder against deletion).
   */
  public SnapshotManifest rollback(String runId, Path targetDir) {
    Objects.requireNonNull(targetDir, "targetDir must not be null");
    SnapshotManifest manifest = verify(runId);
    Path tree = snapshotDir(runId).resolve(TREE_DIR);
    try {
      if (!manifest.sourceExisted()) {
        if (Files.exists(targetDir)) {
          deleteRecursively(targetDir);
        }
        return manifest;
      }
      Files.createDirectories(targetDir);
      Set<Path> snapshotFiles = new HashSet<>();
      Set<Path> snapshotDirs = new HashSet<>();
      List<Path> snapshotPaths;
      try (Stream<Path> walk = Files.walk(tree)) {
        snapshotPaths = walk.sorted(Comparator.naturalOrder()).toList();
      }
      for (Path source : snapshotPaths) {
        Path relative = tree.relativize(source);
        if (relative.toString().isEmpty()) {
          continue;
        }
        for (Path parent = relative.getParent(); parent != null; parent = parent.getParent()) {
          snapshotDirs.add(parent);
        }
        Path target = targetDir.resolve(relative);
        if (Files.isDirectory(source)) {
          snapshotDirs.add(relative);
          Files.createDirectories(target);
        } else if (Files.isRegularFile(source)) {
          snapshotFiles.add(relative);
          restoreFile(source, target);
        }
      }
      // Remove files and folders that did not exist at snapshot time.
      List<Path> targetPaths;
      try (Stream<Path> walk = Files.walk(targetDir)) {
        targetPaths = walk.sorted(Comparator.reverseOrder()).toList();
      }
      for (Path target : targetPaths) {
        Path relative = targetDir.relativize(target);
        if (relative.toString().isEmpty()) {
          continue;
        }
        if (Files.isDirectory(target)) {
          if (!snapshotDirs.contains(relative)) {
            deleteIfEmpty(target);
          }
        } else if (!snapshotFiles.contains(relative)) {
          Files.deleteIfExists(target);
        }
      }
      return manifest;
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot restore snapshot for run " + runId, e);
    }
  }

  private static void restoreFile(Path source, Path target) throws IOException {
    if (Files.isRegularFile(target)
        && Files.size(target) == Files.size(source)
        && Hashing.sha256Hex(target).equals(Hashing.sha256Hex(source))) {
      return;
    }
    copyFile(source, target);
  }

  private static void deleteIfEmpty(Path dir) throws IOException {
    try (Stream<Path> entries = Files.list(dir)) {
      if (entries.findAny().isEmpty()) {
        Files.deleteIfExists(dir);
      }
    }
  }

  /** SHA-256 over the canonical file list: one "path NUL sha256 NUL size LF" line per file. */
  public static String checksumOf(List<FileEntry> files) {
    List<FileEntry> sorted = new ArrayList<>(files);
    sorted.sort(Comparator.comparing(FileEntry::path));
    StringBuilder canonical = new StringBuilder();
    for (FileEntry entry : sorted) {
      canonical.append(entry.path()).append('\0')
          .append(entry.sha256()).append('\0')
          .append(entry.size()).append('\n');
    }
    return Hashing.sha256Hex(canonical.toString().getBytes(StandardCharsets.UTF_8));
  }

  private static void copyFile(Path source, Path target) throws IOException {
    Files.createDirectories(target.getParent());
    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.COPY_ATTRIBUTES);
  }

  private static void deleteRecursively(Path root) throws IOException {
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static String toUnixPath(Path relative) {
    return relative.toString().replace('\\', '/');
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
