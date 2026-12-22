package io.agentic.sdlc.shortener.service;

import io.agentic.sdlc.shortener.error.InvalidUrlException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Validates a redirect target. Blocks non-http/https schemes, user info,
 * local hosts, private/loopback/link-local IP ranges and numeric or hex IP
 * forms (SSRF and open-redirect protection).
 */
@Component
public class UrlValidator {

  /** Hard cap for stored redirect targets (also enforced on the request DTO). */
  public static final int MAX_URL_LENGTH = 2048;

  private static final Set<String> BLOCKED_SCHEMES =
      Set.of("file", "ftp", "gopher", "data", "javascript", "dict", "ldap");
  private static final Set<String> BLOCKED_HOSTNAMES =
      Set.of("localhost", "localhost.localdomain", "metadata.google.internal");
  private static final List<String> BLOCKED_SUFFIXES =
      List.of(".local", ".internal", ".localhost", ".home.arpa");
  private static final String[] BLOCKED_CIDRS = {
      "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
      "172.16.0.0/12", "192.0.0.0/24", "192.168.0.0/16", "198.18.0.0/15",
      "::1/128", "fc00::/7", "fe80::/10"
  };

  private record Cidr(byte[] network, int prefix) {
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

  private final boolean resolveDns;
  private final List<Cidr> blockedRanges = new ArrayList<>();

  public UrlValidator(@Value("${shortener.url.resolve-dns:true}") boolean resolveDns) {
    this.resolveDns = resolveDns;
    for (String cidr : BLOCKED_CIDRS) {
      String[] parts = cidr.split("/");
      try {
        blockedRanges.add(new Cidr(InetAddress.getByName(parts[0]).getAddress(),
            Integer.parseInt(parts[1])));
      } catch (UnknownHostException e) {
        throw new IllegalStateException("Bad built-in CIDR: " + cidr, e);
      }
    }
  }

  /** Returns the normalized URL, or throws InvalidUrlException with the reason. */
  public String validate(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new InvalidUrlException("targetUrl must not be blank");
    }
    String trimmed = raw.trim();
    if (trimmed.length() > MAX_URL_LENGTH) {
      throw new InvalidUrlException(
          "targetUrl is too long (max " + MAX_URL_LENGTH + " chars)");
    }
    URI uri;
    try {
      uri = new URI(trimmed);
    } catch (URISyntaxException e) {
      throw new InvalidUrlException("targetUrl is not a valid URL");
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https")) {
      throw new InvalidUrlException("targetUrl must use http or https");
    }
    if (uri.getRawUserInfo() != null) {
      throw new InvalidUrlException("targetUrl must not contain user info");
    }
    String host = uri.getHost();
    if (host == null || host.isBlank()) {
      throw new InvalidUrlException("targetUrl must contain a host");
    }
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    }
    String h = host.toLowerCase(Locale.ROOT);
    if (BLOCKED_HOSTNAMES.contains(h)) {
      throw new InvalidUrlException("targetUrl host is not allowed: " + h);
    }
    for (String suffix : BLOCKED_SUFFIXES) {
      if (h.endsWith(suffix)) {
        throw new InvalidUrlException("targetUrl host is not allowed: " + h);
      }
    }
    if (looksLikeNumericHost(h)) {
      throw new InvalidUrlException("targetUrl host must not be a numeric or hex IP");
    }
    if (isIpLiteral(h)) {
      InetAddress address;
      try {
        address = InetAddress.getByName(h);
      } catch (UnknownHostException e) {
        throw new InvalidUrlException("targetUrl host is not a valid IP address");
      }
      if (isBlocked(address.getAddress())) {
        throw new InvalidUrlException("targetUrl must not point to a private or local IP address");
      }
      return trimmed;
    }
    if (resolveDns) {
      try {
        InetAddress[] addresses = InetAddress.getAllByName(h);
        if (addresses.length == 0) {
          throw new InvalidUrlException("targetUrl host cannot be resolved");
        }
        for (InetAddress address : addresses) {
          if (isBlocked(address.getAddress())) {
            throw new InvalidUrlException(
                "targetUrl must not resolve to a private or local IP address");
          }
        }
      } catch (UnknownHostException e) {
        throw new InvalidUrlException("targetUrl host cannot be resolved: " + h);
      }
    }
    return trimmed;
  }

  private boolean isBlocked(byte[] address) {
    for (Cidr cidr : blockedRanges) {
      if (cidr.contains(address)) {
        return true;
      }
    }
    // IPv4-mapped IPv6 (::ffff:127.0.0.1) must be checked against IPv4 ranges too.
    if (address.length == 16) {
      boolean prefixZero = true;
      for (int i = 0; i < 10; i++) {
        if (address[i] != 0) {
          prefixZero = false;
          break;
        }
      }
      if (prefixZero && (address[10] & 0xff) == 0xff && (address[11] & 0xff) == 0xff) {
        byte[] v4 = new byte[] {address[12], address[13], address[14], address[15]};
        for (Cidr cidr : blockedRanges) {
          if (cidr.network().length == 4 && cidr.contains(v4)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static boolean isIpLiteral(String host) {
    return host.matches("^(\\d{1,3}\\.){3}\\d{1,3}$") || host.contains(":");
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
}
