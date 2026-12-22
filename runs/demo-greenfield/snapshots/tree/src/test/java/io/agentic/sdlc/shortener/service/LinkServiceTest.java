package io.agentic.sdlc.shortener.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentic.sdlc.shortener.api.CreateLinkRequest;
import io.agentic.sdlc.shortener.api.LinkResponse;
import io.agentic.sdlc.shortener.api.LinkStatsResponse;
import io.agentic.sdlc.shortener.domain.IdempotencyEntity;
import io.agentic.sdlc.shortener.domain.LinkEntity;
import io.agentic.sdlc.shortener.error.AliasConflictException;
import io.agentic.sdlc.shortener.error.IdempotencyConflictException;
import io.agentic.sdlc.shortener.error.InvalidUrlException;
import io.agentic.sdlc.shortener.error.LinkExpiredException;
import io.agentic.sdlc.shortener.error.LinkNotFoundException;
import io.agentic.sdlc.shortener.error.ServiceUnavailableException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;

class LinkServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");
  private static final String TARGET = "https://example.com/article";

  private LinkStorage storage;
  private LinkCache cache;
  private ShortCodeGenerator generator;
  private LinkService service;

  @BeforeEach
  void setUp() {
    storage = mock(LinkStorage.class);
    cache = mock(LinkCache.class);
    generator = mock(ShortCodeGenerator.class);
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    service = new LinkService(storage, cache, generator, new UrlValidator(false), clock, 600);
    when(storage.saveLink(any())).thenAnswer(inv -> inv.getArgument(0));
    when(storage.saveIdempotency(any())).thenAnswer(inv -> inv.getArgument(0));
    when(storage.findIdempotency(anyString())).thenReturn(Optional.empty());
  }

  private static LinkEntity link(String code, Instant expiresAt, long visits) {
    LinkEntity entity = new LinkEntity(code, TARGET, NOW.minusSeconds(60), expiresAt, false);
    entity.setVisitCount(visits);
    return entity;
  }

  @Test
  void createSavesLinkAndIdempotencyRecord() {
    when(generator.nextCode()).thenReturn("abc1234");
    LinkResponse response = service.create("idem-1",
        new CreateLinkRequest(TARGET, null, 3600L));

    assertEquals("abc1234", response.code());
    assertEquals(TARGET, response.targetUrl());
    assertFalse(response.customAlias());
    assertEquals(NOW.plusSeconds(3600), response.expiresAt());

    ArgumentCaptor<IdempotencyEntity> idem = ArgumentCaptor.forClass(IdempotencyEntity.class);
    verify(storage).saveIdempotency(idem.capture());
    assertEquals("idem-1", idem.getValue().getIdempotencyKey());
    assertEquals("abc1234", idem.getValue().getLinkCode());
    assertEquals(64, idem.getValue().getRequestHash().length());
  }

  @Test
  void createWithoutTtlHasNoExpiry() {
    when(generator.nextCode()).thenReturn("noexp01");
    LinkResponse response = service.create("idem-no-ttl", new CreateLinkRequest(TARGET, null, null));
    assertEquals(null, response.expiresAt());
  }

  @Test
  void createUsesCustomAliasWithoutGenerator() {
    LinkResponse response = service.create("idem-alias",
        new CreateLinkRequest(TARGET, "my-alias", null));
    assertEquals("my-alias", response.code());
    assertTrue(response.customAlias());
    verifyNoInteractions(generator);
  }

  @Test
  void createRejectsInvalidUrlAndReservedAliasBeforeStorage() {
    assertThrows(InvalidUrlException.class,
        () -> service.create("k1", new CreateLinkRequest("http://169.254.169.254/x", null, null)));
    assertThrows(IllegalArgumentException.class,
        () -> service.create("k2", new CreateLinkRequest(TARGET, "api", null)));
    verifyNoInteractions(storage);
  }

  @Test
  void createRejectsBlankIdempotencyKey() {
    assertThrows(IllegalArgumentException.class,
        () -> service.create("  ", new CreateLinkRequest(TARGET, null, null)));
    verifyNoInteractions(storage);
  }

  @Test
  void customAliasCollisionGivesAliasConflict() {
    when(storage.saveLink(any())).thenThrow(new DataIntegrityViolationException("duplicate code"));
    assertThrows(AliasConflictException.class,
        () -> service.create("idem-dup", new CreateLinkRequest(TARGET, "taken", null)));
    verify(storage, never()).saveIdempotency(any());
  }

  @Test
  void generatedCodeCollisionRetriesUntilUniqueCode() {
    when(generator.nextCode()).thenReturn("dup0001", "good001");
    when(storage.saveLink(any()))
        .thenThrow(new DataIntegrityViolationException("duplicate code"))
        .thenAnswer(inv -> inv.getArgument(0));

    LinkResponse response = service.create("idem-collision",
        new CreateLinkRequest(TARGET, null, null));

    assertEquals("good001", response.code());
    verify(storage, times(2)).saveLink(any());
    verify(generator, times(2)).nextCode();
  }

  @Test
  void generatedCodeCollisionExhaustsAttempts() {
    when(generator.nextCode()).thenReturn("same000");
    when(storage.saveLink(any())).thenThrow(new DataIntegrityViolationException("duplicate code"));
    assertThrows(ServiceUnavailableException.class,
        () -> service.create("idem-exhaust", new CreateLinkRequest(TARGET, null, null)));
    verify(storage, times(5)).saveLink(any());
  }

  @Test
  void sameIdempotencyKeyAndRequestReplaysStoredLink() {
    when(generator.nextCode()).thenReturn("abc1234");
    CreateLinkRequest request = new CreateLinkRequest(TARGET, null, 60L);
    LinkResponse first = service.create("idem-replay", request);
    ArgumentCaptor<IdempotencyEntity> saved = ArgumentCaptor.forClass(IdempotencyEntity.class);
    verify(storage).saveIdempotency(saved.capture());
    when(storage.findIdempotency("idem-replay")).thenReturn(Optional.of(saved.getValue()));
    when(storage.findLink("abc1234")).thenReturn(Optional.of(link("abc1234", NOW.plusSeconds(60), 0)));

    LinkResponse second = service.create("idem-replay", request);

    assertEquals(first.code(), second.code());
    verify(storage, times(1)).saveLink(any());
  }

  @Test
  void sameIdempotencyKeyWithDifferentRequestConflicts() {
    when(generator.nextCode()).thenReturn("abc1234");
    service.create("idem-diff", new CreateLinkRequest(TARGET, null, null));
    ArgumentCaptor<IdempotencyEntity> saved = ArgumentCaptor.forClass(IdempotencyEntity.class);
    verify(storage).saveIdempotency(saved.capture());
    when(storage.findIdempotency("idem-diff")).thenReturn(Optional.of(saved.getValue()));

    assertThrows(IdempotencyConflictException.class, () -> service.create("idem-diff",
        new CreateLinkRequest(TARGET, null, 999L)));
  }

  @Test
  void cacheHitRedirectsWithoutDatabaseLookup() {
    when(cache.get("abc1234")).thenReturn(Optional.of(TARGET));
    assertEquals(TARGET, service.resolveForRedirect("abc1234"));
    verify(storage, never()).findLink(anyString());
    verify(cache, never()).put(anyString(), anyString(), any());
    verify(storage).incrementVisit("abc1234");
  }

  @Test
  void cacheMissLoadsFromStorageAndCachesWithTtlCappedByExpiry() {
    when(cache.get("abc1234")).thenReturn(Optional.empty());
    when(storage.findLink("abc1234")).thenReturn(Optional.of(link("abc1234", NOW.plusSeconds(30), 0)));

    assertEquals(TARGET, service.resolveForRedirect("abc1234"));
    verify(cache).put("abc1234", TARGET, Duration.ofSeconds(30));
    verify(storage).incrementVisit("abc1234");
  }

  @Test
  void expiredLinkEvictsCacheEntryAndThrows410Signal() {
    when(cache.get("oldcode")).thenReturn(Optional.empty());
    when(storage.findLink("oldcode")).thenReturn(Optional.of(link("oldcode", NOW.minusSeconds(1), 0)));

    assertThrows(LinkExpiredException.class, () -> service.resolveForRedirect("oldcode"));
    verify(cache).evict("oldcode");
    verify(cache, never()).put(anyString(), anyString(), any());
    verify(storage, never()).incrementVisit(anyString());
  }

  @Test
  void visitIncrementFailureDoesNotBreakRedirect() {
    when(cache.get("abc1234")).thenReturn(Optional.of(TARGET));
    when(storage.incrementVisit("abc1234")).thenThrow(new ServiceUnavailableException("down"));

    assertEquals(TARGET, service.resolveForRedirect("abc1234"));
  }

  @Test
  void expiryBoundaryNowEqualsExpiresAtIs410AndNotCached() {
    when(cache.get("edge000")).thenReturn(Optional.empty());
    when(storage.findLink("edge000")).thenReturn(Optional.of(link("edge000", NOW, 0)));

    assertThrows(LinkExpiredException.class, () -> service.resolveForRedirect("edge000"));
    verify(cache).evict("edge000");
    verify(cache, never()).put(anyString(), anyString(), any());
    verify(storage, never()).incrementVisit(anyString());
  }

  @Test
  void negativeCacheStopsRepeatedDatabaseLookupsForUnknownCode() {
    when(cache.get("ghost01")).thenReturn(Optional.empty());
    when(storage.findLink("ghost01")).thenReturn(Optional.empty());

    assertThrows(LinkNotFoundException.class, () -> service.resolveForRedirect("ghost01"));
    assertThrows(LinkNotFoundException.class, () -> service.resolveForRedirect("ghost01"));
    verify(storage, times(1)).findLink("ghost01");
  }

  @Test
  void concurrentCacheMissesCoalesceToSingleDatabaseLookup() throws Exception {
    LinkCache realCache = new InMemoryLinkCache();
    LinkService coalescing = new LinkService(storage, realCache, generator,
        new UrlValidator(false), Clock.fixed(NOW, ZoneOffset.UTC), 600);
    AtomicInteger dbCalls = new AtomicInteger();
    CountDownLatch release = new CountDownLatch(1);
    when(storage.findLink("viral01")).thenAnswer(inv -> {
      dbCalls.incrementAndGet();
      release.await(2, TimeUnit.SECONDS);
      return Optional.of(link("viral01", null, 0));
    });
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      java.util.List<Future<String>> results = new java.util.ArrayList<>();
      for (int i = 0; i < 4; i++) {
        results.add(pool.submit(() -> coalescing.resolveForRedirect("viral01")));
      }
      Thread.sleep(150);
      release.countDown();
      for (Future<String> future : results) {
        assertEquals(TARGET, future.get(5, TimeUnit.SECONDS));
      }
      assertEquals(1, dbCalls.get(), "only one cache miss may reach the database");
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void reservedAliasesAreCaseInsensitiveAndCodesKeepCase() {
    assertThrows(IllegalArgumentException.class,
        () -> service.create("k-res", new CreateLinkRequest(TARGET, "API", null)));
    when(generator.nextCode()).thenReturn("AbC1234");
    LinkResponse response = service.create("k-case", new CreateLinkRequest(TARGET, null, null));
    assertEquals("AbC1234", response.code());
  }

  @Test
  void statsReportsExpiryAndVisitCount() {
    when(storage.findLink("live123")).thenReturn(Optional.of(link("live123", NOW.plusSeconds(10), 5)));
    when(storage.findLink("old1234")).thenReturn(Optional.of(link("old1234", NOW.minusSeconds(10), 2)));

    LinkStatsResponse live = service.stats("live123");
    assertFalse(live.expired());
    assertEquals(5, live.visitCount());

    LinkStatsResponse old = service.stats("old1234");
    assertTrue(old.expired());
    assertEquals(2, old.visitCount());
  }
}
