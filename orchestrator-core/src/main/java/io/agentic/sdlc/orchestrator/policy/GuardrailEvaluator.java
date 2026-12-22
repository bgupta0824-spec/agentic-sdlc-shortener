package io.agentic.sdlc.orchestrator.policy;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentic.sdlc.orchestrator.model.Stage;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Evaluates guardrails.yaml rules against stage artifacts (JSON documents). */
public final class GuardrailEvaluator {

  /** A human approval that the policy requires for this stage. */
  public record ApprovalRequirement(String ruleId, String message) {
  }

  private record SecretPattern(String ruleId, String name, Pattern pattern) {
  }

  private record Cidr(byte[] network, int prefix, String text) {
    boolean contains(byte[] address) {
      if (address == null || address.length != network.length) {
        return false;
      }
      for (int i = 0; i < prefix; i++) {
        int bit = 1 << (7 - (i % 8));
        if ((address[i / 8] & bit) != (network[i / 8] & bit)) {
          return false;
        }
      }
      return true;
    }
  }

  private record Change(String path, String content) {
  }

  private static final Pattern IPV4 = Pattern.compile("^(\\d{1,3}\\.){3}\\d{1,3}$");

  private final GuardrailPack pack;
  private final List<SecretPattern> secretPatterns = new ArrayList<>();
  private final List<Cidr> cidrs = new ArrayList<>();

  public GuardrailEvaluator(GuardrailPack pack) {
    this.pack = Objects.requireNonNull(pack, "pack must not be null");
    for (GuardrailPack.Rule rule : pack.rules()) {
      Object type = rule.check().get("type");
      if ("secret-scan".equals(type) && rule.check().get("denyPatterns") instanceof List<?> list) {
        for (Object o : list) {
          if (o instanceof Map<?, ?> m) {
            String name = String.valueOf(m.get("name"));
            Object regex = m.get("regex");
            if (regex == null) {
              continue;
            }
            try {
              secretPatterns.add(new SecretPattern(rule.id(), name,
                  Pattern.compile(String.valueOf(regex))));
            } catch (RuntimeException e) {
              throw new IllegalStateException("Bad regex in rule " + rule.id() + ": " + name, e);
            }
          }
        }
      }
      if ("url-allowlist".equals(type)) {
        for (String range : stringList(rule.check(), "blockedIpRanges")) {
          cidrs.add(parseCidr(range));
        }
      }
    }
  }

  /** Blocking policy violations for a set of artifacts. Messages are ready for the audit log. */
  public List<String> findViolations(Map<String, JsonNode> artifacts) {
    List<String> out = new ArrayList<>();
    for (GuardrailPack.Rule rule : pack.rules()) {
      if (!"block".equals(rule.action())) {
        continue;
      }
      List<String> details = switch (String.valueOf(rule.check().get("type"))) {
        case "url-allowlist" -> checkUrlAllowlist(rule.check(), artifacts);
        case "secret-scan" -> checkSecrets(rule.id(), artifacts);
        case "endpoint-requirement" -> checkEndpoints(rule.check(), artifacts);
        case "numeric-limit" -> checkNumericLimit(rule.check(), artifacts);
        default -> List.of();
      };
      for (String detail : details) {
        out.add(rule.id() + ": " + rule.message() + " [" + detail + "]");
      }
    }
    return out;
  }

  /** Human approvals the policy requires for this stage and these artifacts. */
  public List<ApprovalRequirement> requiredApprovals(Stage stage, Map<String, JsonNode> artifacts) {
    List<ApprovalRequirement> out = new ArrayList<>();
    for (GuardrailPack.Rule rule : pack.rules()) {
      if (!"require_approval".equals(rule.action())) {
        continue;
      }
      Object type = rule.check().get("type");
      boolean triggered = false;
      if ("gate".equals(type)) {
        triggered = stage == Stage.HITL_RELEASE_GATE;
      } else if ("change-match".equals(type)) {
        triggered = changesMatch(rule.check().get("any"), collectChanges(artifacts));
      }
      if (triggered) {
        out.add(new ApprovalRequirement(rule.id(), rule.message()));
      }
    }
    return out;
  }

  // --- SEC-001: SSRF / open redirect --------------------------------------

  private List<String> checkUrlAllowlist(Map<String, Object> check,
      Map<String, JsonNode> artifacts) {
    List<String> details = new ArrayList<>();
    for (Map.Entry<String, JsonNode> e : artifacts.entrySet()) {
      List<String> targets = new ArrayList<>();
      collectRedirectTargets(e.getValue(), targets);
      for (String target : targets) {
        String reason = validateTarget(target, check);
        if (reason != null) {
          details.add("artifact=" + e.getKey() + " target=" + target + " reason=" + reason);
        }
      }
    }
    return details;
  }

  private String validateTarget(String raw, Map<String, Object> check) {
    if (raw == null || raw.isBlank()) {
      return "empty-target";
    }
    URI uri;
    try {
      uri = new URI(raw.trim());
    } catch (URISyntaxException e) {
      return "invalid-url";
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    List<String> allowed = lowerList(stringList(check, "allowedSchemes"));
    if (!allowed.contains(scheme)) {
      return "scheme=" + scheme;
    }
    if (Boolean.TRUE.equals(check.get("rejectUserInfo")) && uri.getRawUserInfo() != null) {
      return "user-info-not-allowed";
    }
    String host = uri.getHost();
    if (host == null || host.isBlank()) {
      return "missing-host";
    }
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    }
    String h = host.toLowerCase(Locale.ROOT);
    if (lowerList(stringList(check, "blockedHostnames")).contains(h)) {
      return "blocked-host=" + h;
    }
    for (String suffix : lowerList(stringList(check, "blockedHostSuffixes"))) {
      if (h.endsWith(suffix)) {
        return "blocked-host-suffix=" + h;
      }
    }
    if (Boolean.TRUE.equals(check.get("rejectDecimalOrHexIp")) && looksLikeNumericHost(h)) {
      return "numeric-or-hex-ip=" + h;
    }
    if (isIpLiteral(h)) {
      InetAddress address;
      try {
        address = InetAddress.getByName(h);
      } catch (UnknownHostException e) {
        return "invalid-ip=" + h;
      }
      if (isBlocked(address.getAddress())) {
        return "private-ip=" + address.getHostAddress();
      }
      return null;
    }
    if (Boolean.TRUE.equals(check.get("resolveDnsBeforeCheck"))) {
      try {
        InetAddress[] addresses = InetAddress.getAllByName(h);
        if (addresses.length == 0) {
          return "unresolvable-host=" + h;
        }
        for (InetAddress address : addresses) {
          if (isBlocked(address.getAddress())) {
            return "private-ip=" + address.getHostAddress();
          }
        }
      } catch (UnknownHostException e) {
        return "unresolvable-host=" + h;
      }
    }
    return null;
  }

  private void collectRedirectTargets(JsonNode node, List<String> out) {
    if (node == null) {
      return;
    }
    if (node.isObject()) {
      JsonNode targets = node.get("redirectTargets");
      if (targets != null && targets.isArray()) {
        for (JsonNode t : targets) {
          if (t.isTextual()) {
            out.add(t.asText());
          }
        }
      }
      JsonNode single = node.get("redirectTarget");
      if (single != null && single.isTextual()) {
        out.add(single.asText());
      }
      node.fields().forEachRemaining(e -> collectRedirectTargets(e.getValue(), out));
    } else if (node.isArray()) {
      for (JsonNode item : node) {
        collectRedirectTargets(item, out);
      }
    }
  }

  private boolean isBlocked(byte[] address) {
    for (Cidr cidr : cidrs) {
      if (cidr.contains(address)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isIpLiteral(String host) {
    return IPV4.matcher(host).matches() || host.contains(":");
  }

  private static boolean looksLikeNumericHost(String h) {
    if (h.matches("^0x[0-9a-f]+$") || h.matches("^\\d+$")) {
      return true;
    }
    String[] parts = h.split("\\.");
    if (parts.length == 0) {
      return false;
    }
    boolean suspicious = false;
    for (String p : parts) {
      if (p.matches("0x[0-9a-f]+")) {
        suspicious = true;
      } else if (!p.matches("\\d+")) {
        return false;
      } else if (p.length() > 1 && p.startsWith("0")) {
        suspicious = true;
      }
    }
    return suspicious;
  }

  private static Cidr parseCidr(String text) {
    String[] parts = text.trim().split("/");
    if (parts.length != 2) {
      throw new IllegalArgumentException("Bad CIDR in guardrails: " + text);
    }
    try {
      InetAddress network = InetAddress.getByName(parts[0]);
      int prefix = Integer.parseInt(parts[1]);
      return new Cidr(network.getAddress(), prefix, text);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException("Bad CIDR in guardrails: " + text, e);
    }
  }

  // --- SEC-003: hardcoded secrets in diffs --------------------------------

  private List<String> checkSecrets(String ruleId, Map<String, JsonNode> artifacts) {
    Set<String> details = new LinkedHashSet<>();
    for (Map.Entry<String, JsonNode> e : artifacts.entrySet()) {
      List<String> texts = new ArrayList<>();
      collectDiffTexts(e.getValue(), texts);
      for (String text : texts) {
        for (SecretPattern sp : secretPatterns) {
          if (sp.ruleId().equals(ruleId) && sp.pattern().matcher(text).find()) {
            details.add("artifact=" + e.getKey() + " pattern=" + sp.name());
          }
        }
      }
    }
    return new ArrayList<>(details);
  }

  private void collectDiffTexts(JsonNode node, List<String> out) {
    if (node == null) {
      return;
    }
    if (node.isObject()) {
      Iterator<Map.Entry<String, JsonNode>> it = node.fields();
      while (it.hasNext()) {
        Map.Entry<String, JsonNode> e = it.next();
        String name = e.getKey();
        JsonNode value = e.getValue();
        if ((name.equals("diff") || name.equals("patch")) && value.isTextual()) {
          out.add(value.asText());
        } else if (name.equals("changes") && value.isArray()) {
          for (JsonNode item : value) {
            if (item.isObject()) {
              if (item.path("content").isTextual()) {
                out.add(item.path("content").asText());
              }
              if (item.path("diff").isTextual()) {
                out.add(item.path("diff").asText());
              }
            }
          }
        } else {
          collectDiffTexts(value, out);
        }
      }
    } else if (node.isArray()) {
      for (JsonNode item : node) {
        collectDiffTexts(item, out);
      }
    }
  }

  // --- API-001 / API-002: write endpoint requirements ----------------------

  private List<String> checkEndpoints(Map<String, Object> check,
      Map<String, JsonNode> artifacts) {
    List<JsonNode> endpoints = new ArrayList<>();
    for (JsonNode artifact : artifacts.values()) {
      collectEndpoints(artifact, endpoints);
    }
    List<String> methods = stringList(check, "methods").stream()
        .map(m -> m.toUpperCase(Locale.ROOT)).toList();
    Map<String, Object> require = mapOf(check.get("require"));
    List<String> details = new ArrayList<>();
    for (JsonNode ep : endpoints) {
      if (!ep.isObject()) {
        continue;
      }
      String method = ep.path("method").asText("").toUpperCase(Locale.ROOT);
      if (!methods.contains(method)) {
        continue;
      }
      String route = method + " " + ep.path("path").asText("?");
      if (require.get("rateLimit") instanceof Map<?, ?> raw) {
        String problem = checkRateLimit(mapOf(raw), ep);
        if (problem != null) {
          details.add(route + " " + problem);
        }
      }
      if (require.get("idempotencyKey") instanceof Map<?, ?> raw) {
        String problem = checkIdempotency(mapOf(raw), ep);
        if (problem != null) {
          details.add(route + " " + problem);
        }
      }
    }
    return details;
  }

  private void collectEndpoints(JsonNode node, List<JsonNode> out) {
    if (node == null) {
      return;
    }
    if (node.isObject()) {
      JsonNode eps = node.get("endpoints");
      if (eps != null && eps.isArray()) {
        eps.forEach(out::add);
      }
      node.elements().forEachRemaining(child -> collectEndpoints(child, out));
    } else if (node.isArray()) {
      node.forEach(child -> collectEndpoints(child, out));
    }
  }

  private String checkRateLimit(Map<String, Object> spec, JsonNode ep) {
    JsonNode rl = ep.get("rateLimit");
    if (rl == null || !rl.isObject()) {
      return "missing rateLimit";
    }
    for (String field : stringList(spec, "requiredFields")) {
      if (!rl.hasNonNull(field)) {
        return "rateLimit missing " + field;
      }
    }
    List<String> allowedKeyBy = stringList(spec, "keyByAllowed");
    if (!allowedKeyBy.isEmpty() && rl.has("keyBy")
        && !allowedKeyBy.contains(rl.get("keyBy").asText())) {
      return "rateLimit keyBy not allowed: " + rl.get("keyBy").asText();
    }
    if (spec.get("minLimit") instanceof Number min && rl.path("limit").isNumber()
        && rl.get("limit").asDouble() < min.doubleValue()) {
      return "rateLimit limit below " + min;
    }
    if (spec.get("maxWindowSeconds") instanceof Number max && rl.path("windowSeconds").isNumber()
        && rl.get("windowSeconds").asDouble() > max.doubleValue()) {
      return "rateLimit windowSeconds above " + max;
    }
    return null;
  }

  private String checkIdempotency(Map<String, Object> spec, JsonNode ep) {
    JsonNode ik = ep.get("idempotencyKey");
    if (ik == null || !ik.isObject()) {
      return "missing idempotencyKey";
    }
    Object header = spec.get("header");
    if (header != null && !ik.path("header").asText("").equals(String.valueOf(header))) {
      return "idempotencyKey header must be " + header;
    }
    if (Boolean.TRUE.equals(spec.get("required")) && !ik.path("required").asBoolean(false)) {
      return "idempotencyKey must be required";
    }
    return null;
  }

  // --- OPS-001: retry cap -------------------------------------------------

  private List<String> checkNumericLimit(Map<String, Object> check,
      Map<String, JsonNode> artifacts) {
    int max = check.get("maxRetries") instanceof Number n ? n.intValue() : 2;
    Set<String> keys = new HashSet<>(stringList(check, "scanConfigKeys"));
    List<String> details = new ArrayList<>();
    for (Map.Entry<String, JsonNode> e : artifacts.entrySet()) {
      findOversizedNumbers(e.getValue(), keys, max, e.getKey(), details);
    }
    return details;
  }

  private void findOversizedNumbers(JsonNode node, Set<String> keys, int max,
      String artifact, List<String> details) {
    if (node == null) {
      return;
    }
    if (node.isObject()) {
      Iterator<Map.Entry<String, JsonNode>> it = node.fields();
      while (it.hasNext()) {
        Map.Entry<String, JsonNode> e = it.next();
        JsonNode value = e.getValue();
        if (keys.contains(e.getKey()) && value.isNumber() && value.asInt() > max) {
          details.add("artifact=" + artifact + " key=" + e.getKey() + " value=" + value.asInt());
        }
        findOversizedNumbers(value, keys, max, artifact, details);
      }
    } else if (node.isArray()) {
      for (JsonNode item : node) {
        findOversizedNumbers(item, keys, max, artifact, details);
      }
    }
  }

  // --- HITL change-match ---------------------------------------------------

  private List<Change> collectChanges(Map<String, JsonNode> artifacts) {
    List<Change> out = new ArrayList<>();
    for (JsonNode artifact : artifacts.values()) {
      collectChanges(artifact, out);
    }
    return out;
  }

  private void collectChanges(JsonNode node, List<Change> out) {
    if (node == null) {
      return;
    }
    if (node.isObject()) {
      Iterator<Map.Entry<String, JsonNode>> it = node.fields();
      while (it.hasNext()) {
        Map.Entry<String, JsonNode> e = it.next();
        if (e.getKey().equals("changes") && e.getValue().isArray()) {
          for (JsonNode item : e.getValue()) {
            if (item.isObject()) {
              String path = item.path("path").asText("");
              String content = item.path("content").asText("");
              if (!path.isBlank() || !content.isBlank()) {
                out.add(new Change(path, content));
              }
            } else if (item.isTextual()) {
              out.add(new Change(item.asText(), ""));
            }
          }
        } else {
          collectChanges(e.getValue(), out);
        }
      }
    } else if (node.isArray()) {
      for (JsonNode item : node) {
        collectChanges(item, out);
      }
    }
  }

  private boolean changesMatch(Object anyRaw, List<Change> changes) {
    if (changes.isEmpty() || !(anyRaw instanceof Map<?, ?>)) {
      return false;
    }
    Map<String, Object> any = mapOf(anyRaw);
    List<Pattern> globs = new ArrayList<>();
    for (String glob : stringList(any, "pathGlobs")) {
      globs.add(globToRegex(glob));
    }
    List<Pattern> contentPatterns = new ArrayList<>();
    for (String regex : stringList(any, "contentPatterns")) {
      contentPatterns.add(Pattern.compile(regex));
    }
    for (Change change : changes) {
      for (Pattern glob : globs) {
        if (!change.path().isBlank() && glob.matcher(change.path()).matches()) {
          return true;
        }
      }
      for (Pattern p : contentPatterns) {
        if (!change.content().isBlank() && p.matcher(change.content()).find()) {
          return true;
        }
      }
    }
    return false;
  }

  private static Pattern globToRegex(String glob) {
    StringBuilder sb = new StringBuilder("^");
    for (int i = 0; i < glob.length(); i++) {
      char c = glob.charAt(i);
      if (c == '{') {
        int end = glob.indexOf('}', i);
        if (end > i) {
          String[] options = glob.substring(i + 1, end).split(",");
          sb.append("(?:");
          for (int k = 0; k < options.length; k++) {
            if (k > 0) {
              sb.append('|');
            }
            sb.append(Pattern.quote(options[k]));
          }
          sb.append(')');
          i = end;
        } else {
          sb.append("\\{");
        }
      } else if (c == '*') {
        if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
          if (i + 2 < glob.length() && glob.charAt(i + 2) == '/') {
            sb.append("(?:.*/)?");
            i += 2;
          } else {
            sb.append(".*");
            i += 1;
          }
        } else {
          sb.append("[^/]*");
        }
      } else if (c == '?') {
        sb.append("[^/]");
      } else if (".()[]{}+^$|\\".indexOf(c) >= 0) {
        sb.append('\\').append(c);
      } else {
        sb.append(c);
      }
    }
    sb.append("$");
    return Pattern.compile(sb.toString());
  }

  // --- small helpers -------------------------------------------------------

  private static List<String> stringList(Map<String, Object> map, String key) {
    List<String> out = new ArrayList<>();
    Object value = map.get(key);
    if (value instanceof List<?> list) {
      for (Object item : list) {
        if (item != null) {
          out.add(String.valueOf(item));
        }
      }
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> mapOf(Object raw) {
    if (raw instanceof Map<?, ?> map) {
      return (Map<String, Object>) map;
    }
    return Map.of();
  }

  private static List<String> lowerList(List<String> values) {
    return values.stream().map(v -> v.toLowerCase(Locale.ROOT)).toList();
  }
}
