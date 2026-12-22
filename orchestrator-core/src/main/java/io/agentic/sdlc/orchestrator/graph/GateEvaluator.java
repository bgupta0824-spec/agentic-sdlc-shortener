package io.agentic.sdlc.orchestrator.graph;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.agentic.sdlc.orchestrator.model.FailureKind;
import io.agentic.sdlc.orchestrator.model.RunState;
import io.agentic.sdlc.orchestrator.model.Stage;
import io.agentic.sdlc.orchestrator.policy.GuardrailEvaluator;
import io.agentic.sdlc.orchestrator.store.RunStore;
import io.agentic.sdlc.orchestrator.util.Hashing;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Entry and exit gates: JSON schema checks plus guardrails evaluation. */
public final class GateEvaluator {

  /** Result of the entry gate together with the loaded input artifacts. */
  public record EntryCheck(GateVerdict verdict, Map<String, JsonNode> inputs) {
  }

  private final RunStore store;
  private final StageContracts contracts;
  private final GuardrailEvaluator guardrails;
  private final ObjectMapper mapper = JsonMapper.builder().build();

  public GateEvaluator(RunStore store, StageContracts contracts, GuardrailEvaluator guardrails) {
    this.store = Objects.requireNonNull(store);
    this.contracts = Objects.requireNonNull(contracts);
    this.guardrails = Objects.requireNonNull(guardrails);
  }

  /** Checks required inputs, artifact digests, JSON schemas and guardrails before a node. */
  public EntryCheck checkEntry(RunState state, Stage stage, boolean strictMode) {
    Map<String, JsonNode> inputs = new LinkedHashMap<>();
    List<String> schemaViolations = new ArrayList<>();
    List<String> policyViolations = new ArrayList<>();

    for (String path : contracts.requiredInputs(stage)) {
      if (!state.artifacts().containsKey(path)) {
        schemaViolations.add("MISSING_INPUT: " + path);
      }
    }
    for (Map.Entry<String, String> e : state.artifacts().entrySet()) {
      String path = e.getKey();
      try {
        byte[] bytes = store.readArtifactBytes(state.runId(), path);
        if (!Hashing.sha256Hex(bytes).equals(e.getValue())) {
          policyViolations.add("ARTIFACT_DIGEST_MISMATCH: " + path);
          continue;
        }
        JsonNode node;
        try {
          node = mapper.readTree(bytes);
        } catch (JsonProcessingException ex) {
          schemaViolations.add("INVALID_JSON: " + path);
          continue;
        }
        SchemaSpec spec = contracts.schemaFor(path);
        if (spec != null) {
          schemaViolations.addAll(spec.validate(path, node));
        }
        inputs.put(path, node);
      } catch (IOException ex) {
        schemaViolations.add("MISSING_INPUT_FILE: " + path);
      }
    }
    if (schemaViolations.isEmpty() && policyViolations.isEmpty()) {
      policyViolations.addAll(guardrails.findViolations(inputs));
    }
    List<String> all = new ArrayList<>();
    all.addAll(schemaViolations);
    all.addAll(policyViolations);
    Map<String, JsonNode> unmodifiable = Collections.unmodifiableMap(inputs);
    if (all.isEmpty()) {
      return new EntryCheck(GateVerdict.pass(), unmodifiable);
    }
    FailureKind kind = policyViolations.isEmpty() ? FailureKind.SCHEMA : FailureKind.POLICY_BREACH;
    return new EntryCheck(GateVerdict.fail(kind, all), unmodifiable);
  }

  /** Checks produced artifacts against the stage output schema and guardrails. */
  public GateVerdict checkExit(RunState state, Stage stage, Map<String, JsonNode> produced,
      boolean strictMode) {
    List<String> schemaViolations = new ArrayList<>();
    for (String required : contracts.requiredOutputs(stage)) {
      if (!produced.containsKey(required)) {
        schemaViolations.add("MISSING_OUTPUT: " + required);
      }
    }
    for (Map.Entry<String, JsonNode> e : produced.entrySet()) {
      SchemaSpec spec = contracts.schemaFor(e.getKey());
      if (spec != null) {
        schemaViolations.addAll(spec.validate(e.getKey(), e.getValue()));
      }
    }
    List<String> policyViolations = guardrails.findViolations(produced);
    List<String> all = new ArrayList<>();
    all.addAll(schemaViolations);
    all.addAll(policyViolations);
    if (all.isEmpty()) {
      return GateVerdict.pass();
    }
    FailureKind kind = policyViolations.isEmpty() ? FailureKind.SCHEMA : FailureKind.POLICY_BREACH;
    return GateVerdict.fail(kind, all);
  }

  /** Best-effort load of all artifacts in state; used before the entry gate for approvals. */
  public Map<String, JsonNode> loadInputs(RunState state) {
    Map<String, JsonNode> inputs = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : state.artifacts().entrySet()) {
      try {
        byte[] bytes = store.readArtifactBytes(state.runId(), e.getKey());
        if (!Hashing.sha256Hex(bytes).equals(e.getValue())) {
          continue;
        }
        inputs.put(e.getKey(), mapper.readTree(bytes));
      } catch (IOException ignored) {
        // Broken inputs are reported by checkEntry.
      }
    }
    return Collections.unmodifiableMap(inputs);
  }
}
