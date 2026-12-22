package io.agentic.sdlc.orchestrator.graph;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import io.agentic.sdlc.orchestrator.model.Stage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic default stage actions. They produce contract-compliant JSON
 * artifacts so the full graph can run on its own. Real agent actions replace
 * them through the GraphEngine constructor.
 */
public final class DefaultStageActions {

  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  private DefaultStageActions() {
  }

  public static Map<Stage, NodeAction> all() {
    Map<Stage, NodeAction> m = new EnumMap<>(Stage.class);
    m.put(Stage.INTAKE_NORMALIZE, ctx -> ok("intake/normalized.json",
        obj("runId", ctx.state().runId(), "scenarioId", ctx.state().scenarioId(),
            "mode", ctx.state().mode().name(),
            "goal", "run " + ctx.state().scenarioId())));
    m.put(Stage.DECOMPOSE, ctx -> ok("plan/decomposition.json",
        obj("tasks", arr("design", "api", "storage", "analytics", "tests", "docs"),
            "contracts", obj("redirectValidation", true, "dbIndexes", arr("short_code")))));
    m.put(Stage.CODEBASE_REASON, ctx -> ok("analysis/codebase.json",
        obj("files", arr("src/main/java/App.java"), "findings", arr())));
    m.put(Stage.POLICY_PREFLIGHT, DefaultStageActions::policyPreflight);
    m.put(Stage.SYNC_BARRIER, ctx -> ok("analysis/merged.json",
        obj("codebase", true, "policy", true, "conflicts", arr(),
            "branches", arr("CODEBASE_REASON", "POLICY_PREFLIGHT"))));
    m.put(Stage.ARCHITECT, ctx -> ok("design/architecture.json",
        obj("components", arr("api", "storage", "analytics"),
            "contracts", obj("redirectValidation", true, "dbIndexes", arr("short_code")))));
    m.put(Stage.IMPL_API, ctx -> ok("impl/api.json", obj("endpoints", arr(
        obj("method", "POST", "path", "/api/links",
            "rateLimit", obj("limit", 100, "windowSeconds", 60, "keyBy", "apiKey"),
            "idempotencyKey", obj("header", "Idempotency-Key", "required", true,
                "format", "^[A-Za-z0-9_-]{16,128}$", "ttlSeconds", 86400)),
        obj("method", "GET", "path", "/api/links/{code}")))));
    m.put(Stage.IMPL_STORAGE, ctx -> ok("impl/storage.json",
        obj("tables", arr("links"), "indexes", arr("short_code"))));
    m.put(Stage.IMPL_ANALYTICS, ctx -> ok("impl/analytics.json",
        obj("events", arr("link_created", "link_visited"))));
    m.put(Stage.IMPL_BARRIER, ctx -> ok("impl/merged.json",
        obj("branches", arr("IMPL_API", "IMPL_STORAGE", "IMPL_ANALYTICS"), "conflicts", arr())));
    m.put(Stage.TEST_VERIFY, DefaultStageActions::testVerify);
    m.put(Stage.DOC_SYNC, ctx -> ok("docs/sync.json",
        obj("updated", arr("docs/README.md"))));
    m.put(Stage.HITL_RELEASE_GATE, ctx -> ok("release/gate.json",
        obj("released", true, "runId", ctx.state().runId(),
            "planVersion", ctx.state().planVersion())));
    m.put(Stage.FINALIZE, ctx -> ok("final/summary.json",
        obj("completed", true, "runId", ctx.state().runId(),
            "planVersion", ctx.state().planVersion())));
    return Collections.unmodifiableMap(m);
  }

  private static NodeActionResult policyPreflight(ActionContext ctx) {
    JsonNode plan = ctx.inputs().get("plan/decomposition.json");
    List<String> invalid = new ArrayList<>();
    JsonNode contracts = plan == null ? null : plan.path("contracts");
    if (contracts == null || !contracts.path("redirectValidation").asBoolean(false)) {
      invalid.add("MISSING_REDIRECT_VALIDATION");
    }
    if (contracts != null && hasDuplicates(contracts.path("dbIndexes"))) {
      invalid.add("CONFLICTING_DB_INDEX");
    }
    if (!invalid.isEmpty()) {
      return NodeActionResult.fail(FailureKind.CONTRACT_INVALIDATED, invalid);
    }
    return ok("analysis/policy.json", obj("violations", arr(), "checked", true));
  }

  private static NodeActionResult testVerify(ActionContext ctx) {
    JsonNode design = ctx.inputs().get("design/architecture.json");
    JsonNode storage = ctx.inputs().get("impl/storage.json");
    List<String> invalid = new ArrayList<>();
    JsonNode contracts = design == null ? null : design.path("contracts");
    if (contracts == null || !contracts.path("redirectValidation").asBoolean(false)) {
      invalid.add("MISSING_REDIRECT_VALIDATION");
    }
    if (storage == null) {
      invalid.add("MISSING_STORAGE_ARTIFACT");
    } else {
      if (hasDuplicates(storage.path("indexes"))) {
        invalid.add("CONFLICTING_DB_INDEX");
      }
      if (contracts != null && hasDuplicates(contracts.path("dbIndexes"))) {
        invalid.add("CONFLICTING_DB_INDEX");
      }
    }
    if (!invalid.isEmpty()) {
      return NodeActionResult.fail(FailureKind.CONTRACT_INVALIDATED, invalid);
    }
    return ok("test/report.json", obj("passed", true, "invalidatedContracts", arr()));
  }

  private static boolean hasDuplicates(JsonNode array) {
    if (array == null || !array.isArray()) {
      return false;
    }
    Set<String> seen = new HashSet<>();
    for (JsonNode item : array) {
      String value = item.asText();
      if (!seen.add(value)) {
        return true;
      }
    }
    return false;
  }

  private static NodeActionResult ok(String path, ObjectNode node) {
    return NodeActionResult.ok(path, node);
  }

  private static ObjectNode obj(Object... pairs) {
    ObjectNode n = F.objectNode();
    for (int i = 0; i + 1 < pairs.length; i += 2) {
      String key = String.valueOf(pairs[i]);
      Object value = pairs[i + 1];
      switch (value) {
        case String s -> n.put(key, s);
        case Boolean b -> n.put(key, b);
        case Integer n2 -> n.put(key, n2);
        case Long l -> n.put(key, l);
        case JsonNode j -> n.set(key, j);
        default -> n.put(key, String.valueOf(value));
      }
    }
    return n;
  }

  private static ArrayNode arr(Object... values) {
    ArrayNode a = F.arrayNode();
    for (Object v : values) {
      if (v instanceof JsonNode node) {
        a.add(node);
      } else {
        a.add(String.valueOf(v));
      }
    }
    return a;
  }
}
