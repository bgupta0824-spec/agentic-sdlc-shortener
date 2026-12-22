package io.agentic.sdlc.shortener.service;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Local cache used by tests and local runs with shortener.cache=memory. */
@Component
@ConditionalOnProperty(name = "shortener.cache", havingValue = "memory")
public class InMemoryLinkCache implements LinkCache {

  private record Entry(String targetUrl, long expiresAtNanos) {
    boolean expired() {
      return System.nanoTime() - expiresAtNanos >= 0;
    }
  }

  private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

  @Override
  public Optional<String> get(String code) {
    Entry entry = entries.get(code);
    if (entry == null) {
      return Optional.empty();
    }
    if (entry.expired()) {
      entries.remove(code, entry);
      return Optional.empty();
    }
    return Optional.of(entry.targetUrl());
  }

  @Override
  public void put(String code, String targetUrl, Duration ttl) {
    if (ttl == null || ttl.isZero() || ttl.isNegative()) {
      return;
    }
    entries.put(code, new Entry(targetUrl, System.nanoTime() + ttl.toNanos()));
  }

  @Override
  public void evict(String code) {
    entries.remove(code);
  }

  public void clear() {
    entries.clear();
  }
}
