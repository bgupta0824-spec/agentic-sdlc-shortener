package io.agentic.sdlc.shortener.api;

import java.time.Instant;

/** Response for GET /api/links/{code}/stats. */
public record LinkStatsResponse(
    String code,
    String targetUrl,
    Instant createdAt,
    Instant expiresAt,
    boolean expired,
    long visitCount) {
}
