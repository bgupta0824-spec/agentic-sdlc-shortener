package io.agentic.sdlc.orchestrator.graph;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small JSON schema: required fields with simple types. */
public record SchemaSpec(Map<String, String> fields) {

  public SchemaSpec {
    fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
  }

  public static SchemaSpec of(String... nameTypePairs) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i + 1 < nameTypePairs.length; i += 2) {
      map.put(nameTypePairs[i], nameTypePairs[i + 1]);
    }
    return new SchemaSpec(map);
  }

  /** Returns schema violations; empty list means valid. */
  public List<String> validate(String path, JsonNode node) {
    List<String> out = new ArrayList<>();
    if (node == null || !node.isObject()) {
      out.add("SCHEMA_VIOLATION: " + path + " must be a JSON object");
      return out;
    }
    for (Map.Entry<String, String> e : fields.entrySet()) {
      String name = e.getKey();
      String type = e.getValue();
      JsonNode value = node.get(name);
      if (value == null || value.isNull()) {
        out.add("SCHEMA_VIOLATION: " + path + " missing field '" + name + "'");
        continue;
      }
      boolean ok = switch (type) {
        case "string" -> value.isTextual();
        case "boolean" -> value.isBoolean();
        case "array" -> value.isArray();
        case "object" -> value.isObject();
        case "number" -> value.isNumber();
        default -> true;
      };
      if (!ok) {
        out.add("SCHEMA_VIOLATION: " + path + " field '" + name + "' must be " + type);
      }
    }
    return out;
  }
}
