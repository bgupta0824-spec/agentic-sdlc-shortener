package io.agentic.sdlc.shortener.service;

import io.agentic.sdlc.shortener.api.CreateLinkRequest;
import io.agentic.sdlc.shortener.api.LinkPageResponse;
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
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/** URL shortener business logic: creation, redirect resolution, listing and stats. */
@Service
public class LinkService {

  private static final Logger log = LoggerFactory.getLogger(LinkService.class);
  private static final int MAX_CODE_ATTEMPTS = 5;
  private static final int MAX_PAGE_LIMIT = 100;
  private static final Set<String> RESERVED_ALIASES =
      Set.of("api", "actuator", "health", "metrics", "stats", "links", "error");

  private final LinkStorage storage;
  private final LinkCache cache;
  private final ShortCodeGenerator codeGenerator;
  private final UrlValidator urlValidator;
  private final Clock clock;
  private final Duration cacheTtl;
  private final long negativeCacheTtlNanos;
  private final AnalyticsRecorder analytics;

  /** Per-code locks coalesce concurrent cache misses (single-flight). */
  private final ConcurrentHashMap<String, Object> singleFlight = new ConcurrentHashMap<>();
  /** Short-lived negative cache: code -> System.nanoTime() deadline. */
  private final ConcurrentHashMap<String, Long> negativeCache = new ConcurrentHashMap<>();

  @Autowired
  public LinkService(LinkStorage storage, LinkCache cache, ShortCodeGenerator codeGenerator,
      UrlValidator urlValidator, Clock clock,
      @Value("${shortener.cache-ttl-seconds:600}") long cacheTtlSeconds,
      @Value("${shortener.negative-cache-ttl-seconds:5}") long negativeCacheTtlSeconds,
      AnalyticsRecorder analytics) {
    this.storage = storage;
    this.cache = cache;
    this.codeGenerator = codeGenerator;
    this.urlValidator = urlValidator;
    this.clock = clock;
    this.cacheTtl = Duration.ofSeconds(Math.max(1, cacheTtlSeconds));
    this.negativeCacheTtlNanos = Duration.ofSeconds(Math.max(0, negativeCacheTtlSeconds)).toNanos();
    this.analytics = analytics;
  }

  /** Constructor without the async analytics worker (unit tests and simple callers). */
  public LinkService(LinkStorage storage, LinkCache cache, ShortCodeGenerator codeGenerator,
      UrlValidator urlValidator, Clock clock, long cacheTtlSeconds) {
    this(storage, cache, codeGenerator, urlValidator, clock, cacheTtlSeconds, 5L, null);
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
    return resolveForRedirect(code, null, null);
  }

  /**
   * Resolves a code with single-flight miss coalescing and a short negative
   * cache. Expired links raise LinkExpiredException (410); never-seen codes
   * raise LinkNotFoundException (404). Click recording is decoupled via
   * AnalyticsRecorder when present.
   */
  public String resolveForRedirect(String code, String userAgent, String eventId) {
    if (code == null || code.isBlank()) {
      throw new LinkNotFoundException("Link not found");
    }
    Instant now = clock.instant();
    String target;
    Optional<String> cached = cache.get(code);
    if (cached.isPresent()) {
      target = cached.get();
    } else {
      Object lock = singleFlight.computeIfAbsent(code, key -> new Object());
      try {
        synchronized (lock) {
          Optional<String> recheck = cache.get(code);
          if (recheck.isPresent()) {
            target = recheck.get();
          } else {
            if (negativeCacheTtlNanos > 0) {
              Long retryAfterNanos = negativeCache.get(code);
              if (retryAfterNanos != null) {
                if (System.nanoTime() - retryAfterNanos < 0) {
                  throw new LinkNotFoundException("Link not found: " + code);
                }
                negativeCache.remove(code, retryAfterNanos);
              }
            }
            Optional<LinkEntity> found = storage.findLink(code);
            if (found.isEmpty()) {
              if (negativeCacheTtlNanos > 0) {
                negativeCache.put(code, System.nanoTime() + negativeCacheTtlNanos);
              }
              throw new LinkNotFoundException("Link not found: " + code);
            }
            LinkEntity link = found.get();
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
        }
      } finally {
        singleFlight.remove(code, lock);
      }
    }
    try {
      if (analytics != null) {
        analytics.record(code, userAgent, eventId);
      } else {
        storage.incrementVisit(code);
      }
    } catch (ServiceUnavailableException e) {
      log.warn("event=visit_increment_failed code={} reason={}", code, e.getMessage());
    }
    log.info("event=link_redirected code={} targetHost={}", code, safeHost(target));
    return target;
  }

  /**
   * Lists links newest-first with keyset pagination on (createdAt, id). The
   * opaque cursor keeps working when rows are inserted or deleted between pages.
   */
  public LinkPageResponse listLinks(String cursor, Integer limit) {
    int pageSize = limit == null ? 20 : limit;
    if (pageSize < 1 || pageSize > MAX_PAGE_LIMIT) {
      throw new IllegalArgumentException("limit must be between 1 and " + MAX_PAGE_LIMIT);
    }
    Instant beforeCreatedAt = null;
    Long beforeId = null;
    if (cursor != null && !cursor.isBlank()) {
      try {
        String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        int sep = decoded.lastIndexOf(':');
        if (sep <= 0 || sep == decoded.length() - 1) {
          throw new IllegalArgumentException("invalid cursor");
        }
        beforeCreatedAt = Instant.parse(decoded.substring(0, sep));
        beforeId = Long.parseLong(decoded.substring(sep + 1));
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("invalid cursor");
      }
    }
    List<LinkEntity> rows = storage.listPage(beforeCreatedAt, beforeId, pageSize + 1);
    boolean hasMore = rows.size() > pageSize;
    List<LinkEntity> page = hasMore ? rows.subList(0, pageSize) : rows;
    String nextCursor = null;
    if (hasMore && !page.isEmpty()) {
      LinkEntity last = page.get(page.size() - 1);
      String raw = last.getCreatedAt().toString() + ":" + last.getId();
      nextCursor = Base64.getUrlEncoder().withoutPadding()
          .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }
    Instant now = clock.instant();
    List<LinkPageResponse.LinkItem> items = page.stream()
        .map(link -> new LinkPageResponse.LinkItem(link.getCode(), link.getTargetUrl(),
            link.getCreatedAt(), link.getExpiresAt(), isExpired(link, now),
            link.getVisitCount()))
        .toList();
    return new LinkPageResponse(items, nextCursor);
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
