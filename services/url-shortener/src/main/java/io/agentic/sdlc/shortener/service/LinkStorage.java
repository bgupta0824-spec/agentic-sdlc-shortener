package io.agentic.sdlc.shortener.service;

import io.agentic.sdlc.shortener.domain.IdempotencyEntity;
import io.agentic.sdlc.shortener.domain.LinkEntity;
import io.agentic.sdlc.shortener.error.ServiceUnavailableException;
import io.agentic.sdlc.shortener.repository.IdempotencyRepository;
import io.agentic.sdlc.shortener.repository.LinkRepository;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * All database access for links and idempotency keys. Every method has a
 * Resilience4j circuit breaker and retry around it.
 */
@Component
public class LinkStorage {

  private final LinkRepository links;
  private final IdempotencyRepository idempotency;

  public LinkStorage(LinkRepository links, IdempotencyRepository idempotency) {
    this.links = links;
    this.idempotency = idempotency;
  }

  @CircuitBreaker(name = "storage", fallbackMethod = "findLinkFallback")
  @Retry(name = "storage")
  public Optional<LinkEntity> findLink(String code) {
    return links.findByCode(code);
  }

  @CircuitBreaker(name = "storage", fallbackMethod = "saveLinkFallback")
  @Retry(name = "storage")
  public LinkEntity saveLink(LinkEntity entity) {
    return links.saveAndFlush(entity);
  }

  @CircuitBreaker(name = "storage", fallbackMethod = "incrementVisitFallback")
  @Retry(name = "storage")
  @Transactional
  public int incrementVisit(String code) {
    return links.incrementVisitCount(code);
  }

  @CircuitBreaker(name = "storage", fallbackMethod = "listPageFallback")
  @Retry(name = "storage")
  public List<LinkEntity> listPage(Instant beforeCreatedAt, Long beforeId, int limit) {
    Pageable pageable = PageRequest.of(0, limit);
    if (beforeCreatedAt == null || beforeId == null) {
      return links.findAllByOrderByCreatedAtDescIdDesc(pageable);
    }
    return links.findPageAfter(beforeCreatedAt, beforeId, pageable);
  }

  @CircuitBreaker(name = "storage", fallbackMethod = "findIdempotencyFallback")
  @Retry(name = "storage")
  public Optional<IdempotencyEntity> findIdempotency(String idempotencyKey) {
    return idempotency.findById(idempotencyKey);
  }

  @CircuitBreaker(name = "storage", fallbackMethod = "saveIdempotencyFallback")
  @Retry(name = "storage")
  public IdempotencyEntity saveIdempotency(IdempotencyEntity entity) {
    return idempotency.saveAndFlush(entity);
  }

  Optional<LinkEntity> findLinkFallback(String code, Throwable throwable) {
    throw unavailable(throwable);
  }

  LinkEntity saveLinkFallback(LinkEntity entity, Throwable throwable) {
    if (throwable instanceof DataIntegrityViolationException violation) {
      throw violation;
    }
    throw unavailable(throwable);
  }

  int incrementVisitFallback(String code, Throwable throwable) {
    throw unavailable(throwable);
  }

  List<LinkEntity> listPageFallback(Instant beforeCreatedAt, Long beforeId, int limit,
      Throwable throwable) {
    throw unavailable(throwable);
  }

  Optional<IdempotencyEntity> findIdempotencyFallback(String idempotencyKey, Throwable throwable) {
    throw unavailable(throwable);
  }

  IdempotencyEntity saveIdempotencyFallback(IdempotencyEntity entity, Throwable throwable) {
    if (throwable instanceof DataIntegrityViolationException violation) {
      throw violation;
    }
    throw unavailable(throwable);
  }

  private static ServiceUnavailableException unavailable(Throwable throwable) {
    return new ServiceUnavailableException("Storage is unavailable", throwable);
  }
}
