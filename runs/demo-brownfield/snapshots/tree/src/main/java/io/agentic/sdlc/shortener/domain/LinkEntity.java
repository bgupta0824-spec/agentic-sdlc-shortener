package io.agentic.sdlc.shortener.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;

/** One short link. The unique constraint on code makes code assignment atomic. */
@Entity
@Table(name = "links",
    uniqueConstraints = @UniqueConstraint(name = "uk_links_code", columnNames = "code"),
    indexes = @Index(name = "idx_links_code", columnList = "code"))
public class LinkEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, length = 64)
  private String code;

  @Column(name = "target_url", nullable = false, length = 2048)
  private String targetUrl;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "expires_at")
  private Instant expiresAt;

  @Column(name = "visit_count", nullable = false)
  private long visitCount;

  @Column(name = "custom_alias", nullable = false)
  private boolean customAlias;

  public LinkEntity() {
  }

  public LinkEntity(String code, String targetUrl, Instant createdAt, Instant expiresAt,
      boolean customAlias) {
    this.code = code;
    this.targetUrl = targetUrl;
    this.createdAt = createdAt;
    this.expiresAt = expiresAt;
    this.customAlias = customAlias;
    this.visitCount = 0L;
  }

  public Long getId() {
    return id;
  }

  public String getCode() {
    return code;
  }

  public String getTargetUrl() {
    return targetUrl;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getExpiresAt() {
    return expiresAt;
  }

  public void setExpiresAt(Instant expiresAt) {
    this.expiresAt = expiresAt;
  }

  public long getVisitCount() {
    return visitCount;
  }

  public void setVisitCount(long visitCount) {
    this.visitCount = visitCount;
  }

  public boolean isCustomAlias() {
    return customAlias;
  }
}
