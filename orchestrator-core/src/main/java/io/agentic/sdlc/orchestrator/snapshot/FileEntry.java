package io.agentic.sdlc.orchestrator.snapshot;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One file in a snapshot.
 *
 * @param path path relative to the snapshot source folder, with '/' separators
 * @param sha256 lowercase hex SHA-256 of the file content
 * @param size file size in bytes
 */
public record FileEntry(String path, String sha256, long size) {

  private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");

  public FileEntry {
    if (path == null || path.isBlank()) {
      throw new IllegalArgumentException("path must not be blank");
    }
    if (path.startsWith("/") || path.startsWith("\\") || path.contains("\\")
        || path.equals("..") || path.startsWith("../") || path.contains("/../")
        || path.endsWith("/..") || path.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Unsafe snapshot path: " + path);
    }
    Objects.requireNonNull(sha256, "sha256 must not be null");
    if (!SHA256_HEX.matcher(sha256).matches()) {
      throw new IllegalArgumentException("sha256 is not lowercase hex: " + sha256);
    }
    if (size < 0) {
      throw new IllegalArgumentException("size must be >= 0, got " + size);
    }
  }
}
