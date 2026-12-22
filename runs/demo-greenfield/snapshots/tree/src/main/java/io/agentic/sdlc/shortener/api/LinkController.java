package io.agentic.sdlc.shortener.api;

import io.agentic.sdlc.shortener.service.LinkService;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Core URL shortener APIs. */
@RestController
public class LinkController {

  public static final String IDEMPOTENCY_HEADER = "Idempotency-Key";

  private final LinkService linkService;

  public LinkController(LinkService linkService) {
    this.linkService = linkService;
  }

  @PostMapping("/api/links")
  public ResponseEntity<LinkResponse> createLink(
      @RequestHeader(IDEMPOTENCY_HEADER) String idempotencyKey,
      @Valid @RequestBody CreateLinkRequest request) {
    LinkResponse response = linkService.create(idempotencyKey, request);
    return ResponseEntity.status(HttpStatus.CREATED).body(response);
  }

  @GetMapping("/{code}")
  public ResponseEntity<Void> redirect(@PathVariable("code") String code,
      @RequestHeader(value = "User-Agent", required = false) String userAgent,
      @RequestHeader(value = "X-Event-Id", required = false) String eventId) {
    String target = linkService.resolveForRedirect(code, userAgent, eventId);
    return ResponseEntity.status(HttpStatus.FOUND)
        .header(HttpHeaders.LOCATION, target)
        .cacheControl(CacheControl.noStore())
        .build();
  }

  @GetMapping("/api/links")
  public LinkPageResponse list(@RequestParam(defaultValue = "20") int limit,
      @RequestParam(required = false) String cursor) {
    return linkService.listLinks(cursor, limit);
  }

  @GetMapping("/api/links/{code}/stats")
  public LinkStatsResponse stats(@PathVariable("code") String code) {
    return linkService.stats(code);
  }
}
