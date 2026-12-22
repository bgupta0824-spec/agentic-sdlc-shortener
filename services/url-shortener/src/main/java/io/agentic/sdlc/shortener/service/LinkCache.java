package io.agentic.sdlc.shortener.service;

import java.time.Duration;
import java.util.Optional;

/** Cache-aside store for code -> target URL. Cache errors must never fail a redirect. */
public interface LinkCache {

  Optional<String> get(String code);

  void put(String code, String targetUrl, Duration ttl);

  void evict(String code);
}
