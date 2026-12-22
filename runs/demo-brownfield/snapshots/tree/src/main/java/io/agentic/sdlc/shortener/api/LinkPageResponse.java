package io.agentic.sdlc.shortener.api;

import java.time.Instant;
import java.util.List;

/** One keyset-paginated page of links, newest first. */
public record LinkPageResponse(List<LinkItem> items, String nextCursor) {

  public record LinkItem(String code, String targetUrl, Instant createdAt, Instant expiresAt,
                         boolean expired, long visitCount) {
  }
}
