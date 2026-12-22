package io.agentic.sdlc.shortener;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Full-stack test against real PostgreSQL 16 and Redis 7 containers.
 * Skipped automatically when Docker is not available on the machine.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PostgresRedisIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
      .withDatabaseName("shortener")
      .withUsername("shortener")
      .withPassword("shortener");

  @Container
  static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
      .withExposedPorts(6379);

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
    registry.add("spring.data.redis.host", REDIS::getHost);
    registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    registry.add("shortener.cache", () -> "redis");
    registry.add("shortener.url.resolve-dns", () -> "false");
  }

  @LocalServerPort
  private int port;

  @Autowired
  private StringRedisTemplate redis;

  private final HttpClient client = HttpClient.newBuilder()
      .followRedirects(HttpClient.Redirect.NEVER).build();
  private final ObjectMapper mapper = new ObjectMapper();

  private URI uri(String path) {
    return URI.create("http://127.0.0.1:" + port + path);
  }

  @Test
  void createRedirectThroughRedisCacheAndStatsOnPostgres() throws Exception {
    HttpRequest createRequest = HttpRequest.newBuilder(uri("/api/links"))
        .header("Content-Type", "application/json")
        .header("Idempotency-Key", "tc-key-1")
        .POST(HttpRequest.BodyPublishers.ofString(
            "{\"targetUrl\":\"https://example.com/tc\",\"alias\":\"tc-alias\"}"))
        .build();
    HttpResponse<String> created = client.send(createRequest, HttpResponse.BodyHandlers.ofString());
    assertEquals(201, created.statusCode(), created.body());
    JsonNode body = mapper.readTree(created.body());
    String code = body.get("code").asText();
    assertEquals("tc-alias", code);

    // Replay with the same key returns the same link on PostgreSQL.
    HttpResponse<String> replayed = client.send(createRequest, HttpResponse.BodyHandlers.ofString());
    assertEquals(201, replayed.statusCode());
    assertEquals(code, mapper.readTree(replayed.body()).get("code").asText());

    // First redirect goes through storage and fills Redis.
    HttpResponse<String> redirect = client.send(
        HttpRequest.newBuilder(uri("/" + code)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
    assertEquals(302, redirect.statusCode());
    assertEquals("https://example.com/tc", redirect.headers().firstValue("Location").orElse(""));
    assertNotNull(redis.opsForValue().get("shortener:link:" + code));

    // Second redirect is served from Redis (cache-aside) and still counts the visit.
    HttpResponse<String> second = client.send(
        HttpRequest.newBuilder(uri("/" + code)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
    assertEquals(302, second.statusCode());
    assertEquals("https://example.com/tc", second.headers().firstValue("Location").orElse(""));

    HttpResponse<String> stats = client.send(
        HttpRequest.newBuilder(uri("/api/links/" + code + "/stats")).GET().build(),
        HttpResponse.BodyHandlers.ofString());
    assertEquals(200, stats.statusCode(), stats.body());
    JsonNode statsBody = mapper.readTree(stats.body());
    assertEquals(2, statsBody.get("visitCount").asInt());
    assertTrue(!statsBody.get("expired").asBoolean());

    // Duplicate alias is a conflict on the real database unique constraint.
    HttpRequest duplicate = HttpRequest.newBuilder(uri("/api/links"))
        .header("Content-Type", "application/json")
        .header("Idempotency-Key", "tc-key-2")
        .POST(HttpRequest.BodyPublishers.ofString(
            "{\"targetUrl\":\"https://example.com/other\",\"alias\":\"tc-alias\"}"))
        .build();
    assertEquals(409, client.send(duplicate, HttpResponse.BodyHandlers.ofString()).statusCode());
  }
}
