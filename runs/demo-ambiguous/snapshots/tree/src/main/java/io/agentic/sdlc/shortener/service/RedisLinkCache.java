package io.agentic.sdlc.shortener.service;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import java.time.Duration;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis cache-aside store. Circuit breaker and retry protect the service from
 * a slow or broken Redis; fallbacks make cache failures invisible to callers.
 */
@Component
@ConditionalOnProperty(name = "shortener.cache", havingValue = "redis", matchIfMissing = true)
public class RedisLinkCache implements LinkCache {

  private static final String KEY_PREFIX = "shortener:link:";

  private final StringRedisTemplate redis;

  public RedisLinkCache(StringRedisTemplate redis) {
    this.redis = redis;
  }

  @Override
  @CircuitBreaker(name = "cache", fallbackMethod = "getFallback")
  @Retry(name = "cache")
  public Optional<String> get(String code) {
    return Optional.ofNullable(redis.opsForValue().get(KEY_PREFIX + code));
  }

  @Override
  @CircuitBreaker(name = "cache", fallbackMethod = "putFallback")
  @Retry(name = "cache")
  public void put(String code, String targetUrl, Duration ttl) {
    if (ttl == null || ttl.isZero() || ttl.isNegative()) {
      return;
    }
    redis.opsForValue().set(KEY_PREFIX + code, targetUrl, ttl);
  }

  @Override
  @CircuitBreaker(name = "cache", fallbackMethod = "evictFallback")
  @Retry(name = "cache")
  public void evict(String code) {
    redis.delete(KEY_PREFIX + code);
  }

  Optional<String> getFallback(String code, Throwable throwable) {
    return Optional.empty();
  }

  void putFallback(String code, String targetUrl, Duration ttl, Throwable throwable) {
    // Cache write failure is ignored; the next read goes to storage.
  }

  void evictFallback(String code, Throwable throwable) {
    // Cache eviction failure is ignored; the entry expires by TTL.
  }
}
