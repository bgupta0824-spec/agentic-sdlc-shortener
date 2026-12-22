package io.agentic.sdlc.shortener.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** Stored result for one Idempotency-Key, so a repeated POST returns the same link. */
@Entity
@Table(name = "idempotency_keys")
public class IdempotencyEntity {

  @Id
  @Column(name = "idem_key", length = 255, nullable = false)
  private String idempotencyKey;

  @Column(name = "request_hash", nullable = false, length = 64)
  private String requestHash;

  @Column(name = "link_code", nullable = false, length = 64)
  private String linkCode;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  public IdempotencyEntity() {
  }

  public IdempotencyEntity(String idempotencyKey, String requestHash, String linkCode,
      Instant createdAt) {
    this.idempotencyKey = idempotencyKey;
    this.requestHash = requestHash;
    this.linkCode = linkCode;
    this.createdAt = createdAt;
  }

  public String getIdempotencyKey() {
    return idempotencyKey;
  }

  public String getRequestHash() {
    return requestHash;
  }

  public String getLinkCode() {
    return linkCode;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }
}
