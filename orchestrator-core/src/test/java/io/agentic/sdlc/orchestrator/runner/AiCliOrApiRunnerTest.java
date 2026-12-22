package io.agentic.sdlc.orchestrator.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentic.sdlc.orchestrator.graph.ActionContext;
import io.agentic.sdlc.orchestrator.graph.NodeActionResult;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import io.agentic.sdlc.orchestrator.model.RunMode;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.RunStatus;
import io.agentic.sdlc.orchestrator.model.Stage;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AiCliOrApiRunnerTest {

  private static final Path SCENARIOS = Path.of("..", "scenarios");
  private static final String VALID_API =
      "{\"artifacts\":{\"impl/api.json\":{\"endpoints\":[{\"method\":\"GET\",\"path\":\"/x\"}]}}}";

  @TempDir
  Path tempDir;

  private static ActionContext context(String scenarioId, Stage stage, int attempt, boolean strict) {
    RunState state = new RunState("run-ai", scenarioId, RunMode.GREENFIELD, stage.name(),
        0, Map.of(), null, RunStatus.RUNNING);
    return new ActionContext(state, stage, attempt, strict, Map.of(), List.of());
  }

  @Test
  void validJsonAnswerPassesStrictSchemaAndPromptCarriesContract() throws Exception {
    AtomicReference<String> system = new AtomicReference<>();
    AtomicReference<String> user = new AtomicReference<>();
    AiClient client = (sys, usr) -> {
      system.set(sys);
      user.set(usr);
      return VALID_API;
    };
    AiCliOrApiRunner runner = new AiCliOrApiRunner(client);
    assertEquals("ai", runner.name());
    assertFalse(runner.hasFallback());

    NodeActionResult result = runner.run(context("scenario-ai", Stage.IMPL_API, 0, false));
    assertTrue(result.success(), result.violations().toString());
    JsonNode api = result.artifacts().get("impl/api.json");
    assertNotNull(api);
    assertEquals("GET", api.path("endpoints").get(0).path("method").asText());

    assertTrue(system.get().contains("IMPL_API"));
    assertTrue(system.get().contains("impl/api.json"));
    assertTrue(system.get().contains("endpoints:array"));
    assertTrue(system.get().contains("{\"artifacts\""));
    assertTrue(user.get().contains("run-ai"));
    assertTrue(user.get().contains("Scenario: scenario-ai"));
  }

  @Test
  void strictModeAddsStricterTemplateWording() throws Exception {
    AtomicReference<String> system = new AtomicReference<>();
    AiClient client = (sys, usr) -> {
      system.set(sys);
      return VALID_API;
    };
    NodeActionResult result =
        new AiCliOrApiRunner(client).run(context("scenario-ai", Stage.IMPL_API, 1, true));
    assertTrue(result.success());
    assertTrue(system.get().startsWith("STRICT MODE"));
    assertTrue(system.get().contains("Follow the schema exactly"));
  }

  @Test
  void markdownFencesAreStripped() throws Exception {
    AiClient client = (sys, usr) -> "```json\n" + VALID_API + "\n```";
    NodeActionResult result =
        new AiCliOrApiRunner(client).run(context("scenario-ai", Stage.IMPL_API, 0, false));
    assertTrue(result.success(), result.violations().toString());
  }

  @Test
  void invalidJsonFailsSchemaWhenNoFallback() throws Exception {
    AiClient client = (sys, usr) -> "not json at all";
    NodeActionResult result =
        new AiCliOrApiRunner(client).run(context("scenario-ai", Stage.IMPL_API, 0, false));
    assertFalse(result.success());
    assertEquals(FailureKind.SCHEMA, result.failureKind());
    assertTrue(result.violations().get(0).startsWith("AI_INVALID_JSON"));
  }

  @Test
  void schemaMismatchFailsWhenNoFallback() throws Exception {
    // Valid JSON, but impl/api.json is missing the required "endpoints" array.
    AiClient client = (sys, usr) -> "{\"artifacts\":{\"impl/api.json\":{\"wrong\":1}}}";
    NodeActionResult result =
        new AiCliOrApiRunner(client).run(context("scenario-ai", Stage.IMPL_API, 0, false));
    assertFalse(result.success());
    assertEquals(FailureKind.SCHEMA, result.failureKind());
    assertTrue(result.violations().stream().anyMatch(v -> v.contains("impl/api.json")
            && (v.contains("MISSING_OUTPUT") || v.contains("missing field 'endpoints'"))),
        result.violations().toString());
  }

  @Test
  void clientExceptionIsTransientFailureWithoutFallback() throws Exception {
    AiClient client = (sys, usr) -> {
      throw new java.io.IOException("network down");
    };
    NodeActionResult result =
        new AiCliOrApiRunner(client).run(context("scenario-ai", Stage.IMPL_API, 0, false));
    assertFalse(result.success());
    assertEquals(FailureKind.TRANSIENT, result.failureKind());
    assertTrue(result.violations().get(0).startsWith("AI_CALL_FAILED"));
  }

  @Test
  void configuredFallbackUsesReplayFixtureForAllAiFailures() throws Exception {
    ReplayStageRunner fallback = new ReplayStageRunner(SCENARIOS, tempDir.resolve("workspace"));
    AiClient broken = (sys, usr) -> "not json";
    AiCliOrApiRunner runner = new AiCliOrApiRunner(broken, fallback);
    assertTrue(runner.hasFallback());

    NodeActionResult fromReplay =
        runner.run(context("url-shortener-demo", Stage.IMPL_API, 0, false));
    assertTrue(fromReplay.success(), fromReplay.violations().toString());
    assertTrue(fromReplay.artifacts().get("impl/api.json").path("endpoints").isArray());

    AiClient throwsError = (sys, usr) -> {
      throw new java.io.IOException("rate limit 429");
    };
    NodeActionResult fallbackAgain = new AiCliOrApiRunner(throwsError, fallback)
        .run(context("url-shortener-demo", Stage.IMPL_STORAGE, 0, false));
    assertTrue(fallbackAgain.success(), fallbackAgain.violations().toString());
    assertTrue(fallbackAgain.artifacts().containsKey("impl/storage.json"));
  }

  @Test
  void cliClientPipesPromptsThroughStdinAndReadsStdout() throws Exception {
    boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
    List<String> command = windows ? List.of("cmd", "/c", "more") : List.of("cat");
    CliAiClient client = new CliAiClient(command);
    String answer = client.complete("SYSTEM_MARKER", "USER_MARKER");
    assertTrue(answer.contains("SYSTEM_MARKER"));
    assertTrue(answer.contains("USER_MARKER"));
  }

  @Test
  void httpClientSendsJsonSchemaRequestAndParsesContent() throws Exception {
    AtomicReference<String> requestBody = new AtomicReference<>();
    AtomicReference<String> auth = new AtomicReference<>();
    try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
      Thread thread = new Thread(() -> {
        try (java.net.Socket conn = socket.accept()) {
          java.io.InputStream in = conn.getInputStream();
          String headers = readHeaders(in);
          int length = 0;
          for (String line : headers.split("\r\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
              length = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
            }
            if (line.toLowerCase().startsWith("authorization:")) {
              auth.set(line.substring(line.indexOf(':') + 1).trim());
            }
          }
          byte[] body = in.readNBytes(length);
          requestBody.set(new String(body, StandardCharsets.UTF_8));
          String content = VALID_API.replace("\"", "\\\"");
          String payload = "{\"choices\":[{\"message\":{\"content\":\"" + content + "\"}}]}";
          byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
          String response = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
              + bytes.length + "\r\nConnection: close\r\n\r\n";
          conn.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
          conn.getOutputStream().write(bytes);
          conn.getOutputStream().flush();
        } catch (Exception ignored) {
          // test assertion catches missing data
        }
      });
      thread.start();
      OpenAiCompatibleClient client = new OpenAiCompatibleClient(
          URI.create("http://127.0.0.1:" + socket.getLocalPort() + "/v1/chat/completions"),
          "gpt-test", "test-key");
      String answer = client.complete("sys prompt", "user prompt");
      thread.join(5000);
      assertTrue(answer.contains("impl/api.json"), answer);
      assertTrue(requestBody.get().contains("\"model\":\"gpt-test\""));
      assertTrue(requestBody.get().contains("\"response_format\""));
      assertEquals("Bearer test-key", auth.get());
    }
  }

  private static String readHeaders(java.io.InputStream in) throws java.io.IOException {
    StringBuilder sb = new StringBuilder();
    int state = 0;
    int b;
    while ((b = in.read()) != -1) {
      sb.append((char) b);
      if ((state == 0 || state == 2) && b == '\r') {
        state++;
      } else if ((state == 1 || state == 3) && b == '\n') {
        state++;
        if (state == 4) {
          break;
        }
      } else {
        state = 0;
      }
    }
    return sb.toString();
  }
}
