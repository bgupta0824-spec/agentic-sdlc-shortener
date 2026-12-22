package io.agentic.sdlc.orchestrator.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentic.sdlc.orchestrator.graph.ActionContext;
import io.agentic.sdlc.orchestrator.graph.NodeActionResult;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Test and demo wrapper around a StageRunner. Fault entries come from the
 * optional faultInjection field of a scenario run.
 *
 * <p>Supported faults:
 * <ul>
 *   <li>{@code SCHEMA_FAIL_ONCE}: first attempt of the chosen stage returns a
 *       SCHEMA failure; the engine must retry with the strict template.</li>
 *   <li>{@code SSRF_URL_IN_SPEC}: adds a private-IP redirect target to the
 *       design artifact; the SEC-001 guardrail must block the stage.</li>
 * </ul>
 * STALE_HITL_APPROVAL and CACHE_DOWN are handled outside the stage runner
 * (ScenarioRunner / shortener service tests).
 */
public final class FaultInjectingStageRunner implements StageRunner {

  /** One injected fault. An empty or "any" stage matches every stage. */
  public record Fault(String type, String stage) {
    public Fault {
      Objects.requireNonNull(type, "fault type must not be null");
      stage = stage == null || stage.isBlank() ? "any" : stage.trim();
    }

    public boolean matches(String stageName) {
      return "any".equalsIgnoreCase(stage) || stage.equalsIgnoreCase(stageName);
    }
  }

  private static final String SSRF_TARGET = "http://169.254.169.254/latest/meta-data";

  private final StageRunner delegate;
  private final List<Fault> faults;

  public FaultInjectingStageRunner(StageRunner delegate, List<Fault> faults) {
    this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
    this.faults = List.copyOf(faults == null ? List.of() : faults);
  }

  @Override
  public String name() {
    return "fault-injecting(" + delegate.name() + ")";
  }

  @Override
  public NodeActionResult run(ActionContext context) throws Exception {
    String stageName = context.stage().name();
    for (Fault fault : faults) {
      if (!fault.matches(stageName)) {
        continue;
      }
      String type = fault.type().toUpperCase(Locale.ROOT);
      switch (type) {
        case "SCHEMA_FAIL_ONCE":
          if (context.attempt() == 0) {
            return NodeActionResult.fail(FailureKind.SCHEMA,
                "INJECTED_SCHEMA_FAIL_ONCE: malformed output on " + stageName + " attempt 0");
          }
          break;
        case "SSRF_URL_IN_SPEC":
          NodeActionResult base = delegate.run(context);
          if (!base.success()) {
            return base;
          }
          return injectSsrf(base);
        case "STALE_HITL_APPROVAL":
        case "CACHE_DOWN":
          // Handled by ScenarioRunner / the shortener tests, not the stage runner.
          break;
        default:
          return NodeActionResult.fail(FailureKind.SCHEMA,
              "UNKNOWN_FAULT_INJECTION: " + fault.type());
      }
    }
    return delegate.run(context);
  }

  /** Adds a redirectTargets field with a metadata IP to the design artifact. */
  private static NodeActionResult injectSsrf(NodeActionResult base) {
    Map<String, JsonNode> artifacts = new LinkedHashMap<>(base.artifacts());
    List<String> paths = new ArrayList<>(artifacts.keySet());
    String designPath = artifacts.containsKey("design/architecture.json")
        ? "design/architecture.json"
        : (paths.isEmpty() ? "design/architecture.json" : paths.get(0));
    JsonNode existing = artifacts.get(designPath);
    ObjectNode updated;
    if (existing != null && existing.isObject()) {
      updated = ((ObjectNode) existing).deepCopy();
    } else {
      updated = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    }
    ArrayNode targets = updated.putArray("redirectTargets");
    targets.add(SSRF_TARGET);
    artifacts.put(designPath, updated);
    return NodeActionResult.ok(artifacts);
  }
}
