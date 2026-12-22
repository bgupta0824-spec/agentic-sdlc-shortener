package io.agentic.sdlc.shortener.service;

import io.agentic.sdlc.shortener.api.CreateLinkRequest;
import io.agentic.sdlc.shortener.api.LinkResponse;
import io.agentic.sdlc.shortener.api.LinkStatsResponse;
import io.agentic.sdlc.shortener.domain.IdempotencyEntity;
import io.agentic.sdlc.shortener.domain.LinkEntity;
import io.agentic.sdlc.shortener.error.AliasConflictException;
import io.agentic.sdlc.shortener.error.IdempotencyConflictException;
import io.agentic.sdlc.shortener.error.LinkExpiredException;
import io.agentic.sdlc.shortener.error.LinkNotFoundException;
import io.agentic.sdlc.shortener.error.ServiceUnavailableException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/** URL shortener business logic: creation, redirect resolution and stats. */
@Service
public class LinkService {

  private static final Logger log = LoggerFactory.getLogger(LinkService.class);
  private static final int MAX_CODE_ATTEMPTS = 5;
  private static final Set<String> RESERVED_ALIASES =
      Set.of("api", "actuator", "health", "metrics", "stats", "links", "error");

  private final LinkStorage storage;
  private final LinkCache cache;
  private final ShortCodeGenerator codeGenerator;
  private final UrlValidator urlValidator;
  private final Clock clock;
  private final Duration cacheTtl;

  public LinkService(LinkStorage storage, LinkCache cache, ShortCodeGenerator codeGenerator,
      UrlValidator urlValidator, Clock clock,
      @Value("${shortener.cache-ttl-seconds:600}") long cacheTtlSeconds) {
    this.storage = storage;
    this.cache = cache;
    this.codeGenerator = codeGenerator;
    this.urlValidator = urlValidator;
    this.clock = clock;
    this.cacheTtl = Duration.ofSeconds(Math.max(1, cacheTtlSeconds));
  }

  /** Creates a link, or replays the stored result for the same Idempotency-Key. */
  public LinkResponse create(String idempotencyKey, CreateLinkRequest request) {
    if (idempotencyKey == null || idempotencyKey.isBlank()) {
      throw new IllegalArgumentException("Idempotency-Key must not be blank");
    }
    if (idempotencyKey.length() > 255) {
      throw new IllegalArgumentException("Idempotency-Key is too long (max 255 chars)");
    }
    String targetUrl = urlValidator.validate(request.targetUrl());
    String alias = request.alias() == null || request.alias().isBlank()
        ? null : request.alias().trim();
    if (alias != null) {
      if (!alias.matches("^[A-Za-z0-9_-]{3,32}$")) {
        throw new IllegalArgumentException(
            "alias must be 3-32 chars of letters, digits, '_' or '-'");
      }
      if (RESERVED_ALIASES.contains(alias.toLowerCase(Locale.ROOT))) {
        throw new IllegalArgumentException("alias is reserved: " + alias);
      }
    }
    String fingerprint = fingerprint(targetUrl, alias, request.ttlSeconds());

    Optional<IdempotencyEntity> existing = storage.findIdempotency(idempotencyKey);
    if (existing.isPresent()) {
      return replay(existing.get(), fingerprint);
    }

    Instant now = clock.instant();
    Instant expiresAt = request.ttlSeconds() == null
        ? null : now.plusSeconds(request.ttlSeconds());
    boolean customAlias = alias != null;

    LinkEntity saved = null;
    int attempts = customAlias ? 1 : MAX_CODE_ATTEMPTS;
    for (int attempt = 0; attempt < attempts; attempt++) {
      String code = customAlias ? alias : codeGenerator.nextCode();
      try {
        saved = storage.saveLink(new LinkEntity(code, targetUrl, now, expiresAt, customAlias));
        break;
      } catch (DataIntegrityViolationException collision) {
        if (customAlias) {
          throw new AliasConflictException("Alias already in use: " + alias);
        }
        log.warn("event=code_collision code={} attempt={}", code, attempt + 1);
      }
    }
    if (saved == null) {
      throw new ServiceUnavailableException("Could not allocate a unique short code");
    }

    try {
      storage.saveIdempotency(
          new IdempotencyEntity(idempotencyKey, fingerprint, saved.getCode(), now));
    } catch (DataIntegrityViolationException race) {
      IdempotencyEntity winner = storage.findIdempotency(idempotencyKey)
          .orElseThrow(() -> new ServiceUnavailableException(
              "Idempotency key race could not be resolved", race));
      return replay(winner, fingerprint);
    }

    log.info("event=link_created code={} customAlias={} ttlSeconds={} targetHost={}",
        saved.getCode(), customAlias, request.ttlSeconds(), safeHost(saved.getTargetUrl()));
    return toResponse(saved);
  }

  /** Resolves a code to its target URL using cache-aside and counts the visit. */
  public String resolveForRedirect(String code) {
    if (code == null || code.isBlank()) {
      throw new LinkNotFoundException("Link not found");
    }
    Instant now = clock.instant();
    Optional<String> cached = cache.get(code);
    String target;
    if (cached.isPresent()) {
      target = cached.get();
    } else {
      LinkEntity link = storage.findLink(code)
          .orElseThrow(() -> new LinkNotFoundException("Link not found: " + code));
      if (isExpired(link, now)) {
        cache.evict(code);
        throw new LinkExpiredException("Link expired: " + code);
      }
      target = link.getTargetUrl();
      Duration ttl = cacheTtlFor(link, now);
      if (ttl != null) {
        cache.put(code, target, ttl);
      }
    }
    try {
      storage.incrementVisit(code);
    } catch (ServiceUnavailableException e) {
      log.warn("event=visit_increment_failed code={} reason={}", code, e.getMessage());
    }
    log.info("event=link_redirected code={} targetHost={}", code, safeHost(target));
    return target;
  }

  public LinkStatsResponse stats(String code) {
    if (code == null || code.isBlank()) {
      throw new LinkNotFoundException("Link not found");
    }
    LinkEntity link = storage.findLink(code)
        .orElseThrow(() -> new LinkNotFoundException("Link not found: " + code));
    return new LinkStatsResponse(link.getCode(), link.getTargetUrl(), link.getCreatedAt(),
        link.getExpiresAt(), isExpired(link, clock.instant()), link.getVisitCount());
  }

  private LinkResponse replay(IdempotencyEntity record, String fingerprint) {
    if (!record.getRequestHash().equals(fingerprint)) {
      throw new IdempotencyConflictException(
          "Idempotency-Key was already used with a different request");
    }
    LinkEntity link = storage.findLink(record.getLinkCode())
        .orElseThrow(() -> new LinkNotFoundException("Stored link not found"));
    log.info("event=link_replayed code={}", link.getCode());
    return toResponse(link);
  }

  private static boolean isExpired(LinkEntity link, Instant now) {
    return link.getExpiresAt() != null && !link.getExpiresAt().isAfter(now);
  }

  private Duration cacheTtlFor(LinkEntity link, Instant now) {
    if (link.getExpiresAt() == null) {
      return cacheTtl;
    }
    Duration remaining = Duration.between(now, link.getExpiresAt());
    if (remaining.isZero() || remaining.isNegative()) {
      return null;
    }
    return remaining.compareTo(cacheTtl) < 0 ? remaining : cacheTtl;
  }

  private static LinkResponse toResponse(LinkEntity link) {
    return new LinkResponse(link.getCode(), link.getTargetUrl(), link.getCreatedAt(),
        link.getExpiresAt(), link.isCustomAlias());
  }

  private static String fingerprint(String targetUrl, String alias, Long ttlSeconds) {
    String raw = targetUrl + "\n" + (alias == null ? "" : alias) + "\n"
        + (ttlSeconds == null ? "" : ttlSeconds);
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(raw.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 not available", e);
    }
  }

  private static String safeHost(String url) {
    try {
      URI uri = URI.create(url);
      return uri.getHost() == null ? "unknown" : uri.getHost();
    } catch (RuntimeException e) {
      return "unknown";
    }
  }
}
