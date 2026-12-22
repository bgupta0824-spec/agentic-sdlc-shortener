package io.agentic.sdlc.orchestrator.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;

/** Calls an OpenAI-compatible chat completions API and returns message content. */
public final class OpenAiCompatibleClient implements AiClient {

  private final URI endpoint;
  private final String model;
  private final String apiKey;
  private final Duration timeout;
  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();

  public OpenAiCompatibleClient(URI endpoint, String model, String apiKey) {
    this(endpoint, model, apiKey, Duration.ofSeconds(120));
  }

  public OpenAiCompatibleClient(URI endpoint, String model, String apiKey, Duration timeout) {
    this.endpoint = Objects.requireNonNull(endpoint, "endpoint must not be null");
    this.model = Objects.requireNonNull(model, "model must not be null");
    this.apiKey = Objects.requireNonNull(apiKey, "apiKey must not be null");
    this.timeout = Objects.requireNonNull(timeout, "timeout must not be null");
    this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
  }

  @Override
  public String complete(String systemPrompt, String userPrompt) throws Exception {
    ObjectNode body = mapper.createObjectNode();
    body.put("model", model);
    body.put("temperature", 0);
    ArrayNode messages = body.putArray("messages");
    messages.addObject().put("role", "system").put("content", systemPrompt);
    messages.addObject().put("role", "user").put("content", userPrompt);
    body.putObject("response_format").put("type", "json_object");

    HttpRequest request = HttpRequest.newBuilder(endpoint)
        .timeout(timeout)
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer " + apiKey)
        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
        .build();
    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() / 100 != 2) {
      throw new IOException("AI API returned HTTP " + response.statusCode() + ": " + response.body());
    }
    JsonNode root = mapper.readTree(response.body());
    JsonNode content = root.path("choices").path(0).path("message").path("content");
    if (!content.isTextual()) {
      throw new IOException("AI API response has no choices[0].message.content");
    }
    return content.asText();
  }
}
