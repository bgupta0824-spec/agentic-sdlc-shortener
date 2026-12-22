package io.agentic.sdlc.orchestrator.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentic.sdlc.orchestrator.model.Stage;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class GuardrailEvaluatorTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static GuardrailEvaluator evaluator;

  @BeforeAll
  static void load() {
    GuardrailPack pack = GuardrailPack.load(PathSupport.policyFile());
    evaluator = new GuardrailEvaluator(pack);
    assertEquals(2, pack.maxRetries());
    assertEquals(10, pack.rules().size());
  }

  private static JsonNode json(String text) {
    try {
      return MAPPER.readTree(text);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private List<String> violationsFor(String path, String jsonText) {
    return evaluator.findViolations(Map.of(path, json(jsonText)));
  }

  private List<String> byRule(List<String> all, String ruleId) {
    return all.stream().filter(v -> v.startsWith(ruleId + ":")).collect(Collectors.toList());
  }

  @Test
  void rejectsPrivateIpsNonHttpSchemesAndNumericHosts() {
    List<String> all = violationsFor("design/architecture.json", """
        {"redirectTargets": [
          "http://169.254.169.254/latest/meta-data",
          "http://10.0.0.5/a",
          "http://localhost:8080/x",
          "http://api.internal/x",
          "ftp://example.com/x",
          "file:///etc/passwd",
          "http://0177.0.0.1/x",
          "http://2130706433/x",
          "http://[::1]/x",
          "https://93.184.216.34/ok"
        ]}
        """);
    List<String> ssrf = byRule(all, "SEC-001-no-ssrf-redirect");
    assertEquals(9, ssrf.size(), ssrf.toString());
    assertTrue(ssrf.stream().anyMatch(v -> v.contains("169.254.169.254")));
    assertTrue(ssrf.stream().anyMatch(v -> v.contains("reason=scheme=ftp")));
    assertTrue(ssrf.stream().anyMatch(v -> v.contains("reason=numeric-or-hex-ip")));
    assertTrue(ssrf.stream().noneMatch(v -> v.contains("93.184.216.34")));
  }

  @Test
  void acceptsPublicHttpTarget() {
    List<String> all = violationsFor("design/architecture.json", """
        {"redirectTargets": ["https://93.184.216.34/ok", "http://8.8.8.8/path?q=1"]}
        """);
    assertTrue(byRule(all, "SEC-001-no-ssrf-redirect").isEmpty(), all.toString());
  }

  @Test
  void blocksHardcodedSecretsInDiffs() {
    List<String> all = violationsFor("impl/diff.json", """
        {"diff": "+ String key = \\"AKIAIOSFODNN7EXAMPLE\\";\\n+ String gh = \\"ghp_abcdefghijklmnopqrstuvwxyz0123456789\\";\\n+ password = \\"supersecret123\\";\\n+ const url = env.API_URL;"}
        """);
    List<String> secrets = byRule(all, "SEC-003-no-hardcoded-secrets");
    assertTrue(secrets.stream().anyMatch(v -> v.contains("pattern=aws-access-key")), secrets.toString());
    assertTrue(secrets.stream().anyMatch(v -> v.contains("pattern=github-token")), secrets.toString());
    assertTrue(secrets.stream().anyMatch(v -> v.contains("pattern=generic-secret-assignment")), secrets.toString());
  }

  @Test
  void envReferencesAreNotSecrets() {
    List<String> all = violationsFor("impl/diff.json",
        "{\"changes\":[{\"path\":\"src/Api.java\",\"content\":\"+ String key = env.API_KEY;\"}]}");
    assertTrue(byRule(all, "SEC-003-no-hardcoded-secrets").isEmpty(), all.toString());
  }

  @Test
  void writeEndpointsNeedRateLimitAndIdempotencyKey() {
    List<String> all = violationsFor("impl/api.json", """
        {"endpoints": [
          {"method": "POST", "path": "/a"},
          {"method": "POST", "path": "/b",
           "rateLimit": {"limit": 100, "windowSeconds": 60, "keyBy": "apiKey"},
           "idempotencyKey": {"header": "Idempotency-Key", "required": true}},
          {"method": "GET", "path": "/c"}
        ]}
        """);
    List<String> rate = byRule(all, "API-001-write-endpoint-rate-limit");
    List<String> idem = byRule(all, "API-002-write-endpoint-idempotency");
    assertEquals(1, rate.size(), all.toString());
    assertTrue(rate.get(0).contains("POST /a"));
    assertEquals(1, idem.size(), all.toString());
    assertTrue(idem.get(0).contains("POST /a"));
    assertTrue(all.stream().noneMatch(v -> v.contains("/b") || v.contains("/c")), all.toString());
  }

  @Test
  void rejectsUnsafeRateLimitAndIdempotencySpec() {
    List<String> all = violationsFor("impl/api.json", """
        {"endpoints": [{"method": "POST", "path": "/x",
          "rateLimit": {"limit": 100, "windowSeconds": 60, "keyBy": "email"},
          "idempotencyKey": {"header": "X-Key", "required": false}}]}
        """);
    assertEquals(1, byRule(all, "API-001-write-endpoint-rate-limit").size(), all.toString());
    assertEquals(1, byRule(all, "API-002-write-endpoint-idempotency").size(), all.toString());
  }

  @Test
  void retryCountAboveTwoIsBlocked() {
    List<String> all = violationsFor("final/config.json",
        "{\"maxRetries\": 3, \"retries\": 2, \"maxAttempts\": 1}");
    List<String> retries = byRule(all, "OPS-001-retry-cap");
    assertEquals(1, retries.size(), retries.toString());
    assertTrue(retries.get(0).contains("maxRetries"));
  }

  @Test
  void releaseGateNeedsApprovalAndMigrationOrAuthChangesAddMore() {
    Map<String, JsonNode> plain = Map.of("final/summary.json", json("{\"completed\": true}"));
    List<String> plainRules = evaluator.requiredApprovals(Stage.HITL_RELEASE_GATE, plain)
        .stream().map(GuardrailEvaluator.ApprovalRequirement::ruleId).toList();
    assertEquals(List.of("HITL-003-release-gate"), plainRules);
    assertTrue(evaluator.requiredApprovals(Stage.TEST_VERIFY, plain).isEmpty());

    Map<String, JsonNode> changed = Map.of("impl/changes.json", json("""
        {"changes": [
          {"path": "db/migrations/V1__init.sql", "content": "CREATE TABLE links(id int)"},
          {"path": "src/main/java/com/app/auth/Login.java", "content": "class Login { String token = jsonwebtoken; }"}
        ]}
        """));
    List<String> rules = evaluator.requiredApprovals(Stage.HITL_RELEASE_GATE, changed)
        .stream().map(GuardrailEvaluator.ApprovalRequirement::ruleId).toList();
    assertTrue(rules.contains("HITL-001-db-schema-migration"), rules.toString());
    assertTrue(rules.contains("HITL-002-auth-security-change"), rules.toString());
    assertTrue(rules.contains("HITL-003-release-gate"), rules.toString());
    assertFalse(rules.isEmpty());
  }

  /** Finds the policy file relative to the module directory. */
  static final class PathSupport {
    static java.nio.file.Path policyFile() {
      return java.nio.file.Path.of("..", "policy-pack", "guardrails.yaml");
    }
  }
}
