package io.agentic.sdlc.orchestrator.policy;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** Loads policy-pack/guardrails.yaml into typed rules. */
public final class GuardrailPack {

  /** One guardrail rule from the YAML file. */
  public record Rule(String id, String action, Set<String> appliesTo, Map<String, Object> check,
                     String message) {
    public Rule {
      Objects.requireNonNull(id);
      Objects.requireNonNull(action);
      appliesTo = Set.copyOf(appliesTo);
      check = Map.copyOf(check);
      message = message == null ? id : message;
    }
  }

  private final int maxRetries;
  private final List<Rule> rules;

  private GuardrailPack(int maxRetries, List<Rule> rules) {
    this.maxRetries = maxRetries;
    this.rules = List.copyOf(rules);
  }

  public static GuardrailPack load(Path yamlFile) {
    Objects.requireNonNull(yamlFile, "yamlFile must not be null");
    try (Reader reader = Files.newBufferedReader(yamlFile, StandardCharsets.UTF_8)) {
      Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
      Object loaded = yaml.load(reader);
      if (!(loaded instanceof Map<?, ?> map)) {
        throw new IllegalArgumentException("Policy file is not a YAML map: " + yamlFile);
      }
      return fromMap(castMap(map));
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot read policy file " + yamlFile, e);
    }
  }

  public static GuardrailPack fromMap(Map<String, Object> root) {
    int maxRetries = 2;
    Object defaults = root.get("defaults");
    if (defaults instanceof Map<?, ?> dm && dm.get("maxRetries") instanceof Number n) {
      maxRetries = Math.max(0, Math.min(n.intValue(), 2));
    }
    List<Rule> rules = new ArrayList<>();
    Object rawRules = root.get("rules");
    if (rawRules instanceof List<?> list) {
      for (Object item : list) {
        if (!(item instanceof Map<?, ?> rm)) {
          continue;
        }
        Map<String, Object> map = castMap(rm);
        String id = String.valueOf(map.get("id"));
        String action = String.valueOf(map.get("action"));
        Set<String> appliesTo = new LinkedHashSet<>();
        if (map.get("appliesTo") instanceof List<?> applies) {
          for (Object a : applies) {
            appliesTo.add(String.valueOf(a));
          }
        }
        Map<String, Object> check = map.get("check") instanceof Map<?, ?> cm
            ? castMap(cm) : new LinkedHashMap<>();
        Object message = map.get("message");
        rules.add(new Rule(id, action, appliesTo, check,
            message == null ? null : String.valueOf(message)));
      }
    }
    return new GuardrailPack(maxRetries, rules);
  }

  public int maxRetries() {
    return maxRetries;
  }

  public List<Rule> rules() {
    return rules;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> castMap(Map<?, ?> map) {
    return (Map<String, Object>) map;
  }
}
