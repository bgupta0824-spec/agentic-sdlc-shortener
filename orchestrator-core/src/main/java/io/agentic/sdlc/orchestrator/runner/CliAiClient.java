package io.agentic.sdlc.orchestrator.runner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Calls an AI coding CLI as a child process. The system and user prompts go to
 * stdin, and the stdout text is the answer. A non-zero exit code or a timeout
 * throws an exception, so the caller can fall back to replay.
 */
public final class CliAiClient implements AiClient {

  private final List<String> command;
  private final Duration timeout;

  public CliAiClient(List<String> command) {
    this(command, Duration.ofSeconds(120));
  }

  public CliAiClient(List<String> command, Duration timeout) {
    if (command == null || command.isEmpty()) {
      throw new IllegalArgumentException("command must not be empty");
    }
    this.command = List.copyOf(command);
    this.timeout = Objects.requireNonNull(timeout, "timeout must not be null");
  }

  public static CliAiClient fromCommandLine(String commandLine) {
    if (commandLine == null || commandLine.isBlank()) {
      throw new IllegalArgumentException("commandLine must not be blank");
    }
    return new CliAiClient(List.of(commandLine.trim().split("\\s+")));
  }

  @Override
  public String complete(String systemPrompt, String userPrompt) throws Exception {
    Process process = new ProcessBuilder(command).start();
    CompletableFuture<byte[]> stdout = CompletableFuture.supplyAsync(() -> readAll(process));
    CompletableFuture<byte[]> stderr = CompletableFuture.supplyAsync(() -> readAllErr(process));
    try (var stdin = process.getOutputStream()) {
      stdin.write((systemPrompt + "\n\n" + userPrompt).getBytes(StandardCharsets.UTF_8));
    } catch (IOException ignored) {
      // The CLI may close stdin early; the exit code still decides the result.
    }
    if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
      process.destroyForcibly();
      throw new IOException("AI CLI timed out after " + timeout.toSeconds() + "s");
    }
    String out = new String(stdout.get(), StandardCharsets.UTF_8);
    String err = new String(stderr.get(), StandardCharsets.UTF_8);
    if (process.exitValue() != 0) {
      throw new IOException("AI CLI exited with " + process.exitValue() + ": " + err.trim());
    }
    return out;
  }

  private static byte[] readAll(Process process) {
    try {
      return process.getInputStream().readAllBytes();
    } catch (IOException e) {
      return new byte[0];
    }
  }

  private static byte[] readAllErr(Process process) {
    try {
      return process.getErrorStream().readAllBytes();
    } catch (IOException e) {
      return new byte[0];
    }
  }
}
