package io.agentic.sdlc.shortener.api;

import java.time.Instant;

/** Response for a created or replayed link. */
public record LinkResponse(
    String code,
    String targetUrl,
    Instant createdAt,
    Instant expiresAt,
    boolean customAlias) {
}
