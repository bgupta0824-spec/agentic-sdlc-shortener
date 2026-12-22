package io.agentic.sdlc.shortener.service;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class CacheFailoverTest {

  @Test
  void redisCacheFallbacksDegradeToEmptyReadAndIgnoredWrites() {
    RedisLinkCache cache = new RedisLinkCache(mock(StringRedisTemplate.class));
    RuntimeException redisDown = new IllegalStateException("redis down");

    assertTrue(cache.getFallback("abc", redisDown).isEmpty(),
        "cache miss must fall through to storage when Redis is down");
    cache.putFallback("abc", "https://example.com", Duration.ofSeconds(30), redisDown);
    cache.evictFallback("abc", redisDown);
  }
}
