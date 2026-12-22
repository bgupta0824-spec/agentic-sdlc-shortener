package io.agentic.sdlc.shortener.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.agentic.sdlc.shortener.error.InvalidUrlException;
import io.agentic.sdlc.shortener.error.LinkExpiredException;
import io.agentic.sdlc.shortener.error.LinkNotFoundException;
import io.agentic.sdlc.shortener.service.LinkService;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(LinkController.class)
@Import(ApiExceptionHandler.class)
class LinkControllerTest {

  @Autowired
  private MockMvc mvc;

  @MockBean
  private LinkService service;

  @Test
  void postCreatesLinkWith201AndBody() throws Exception {
    when(service.create(eq("idem-1"), any(CreateLinkRequest.class))).thenReturn(
        new LinkResponse("abc1234", "https://example.com/x",
            Instant.parse("2026-12-21T10:00:00Z"), null, false));

    mvc.perform(post("/api/links")
            .header("Idempotency-Key", "idem-1")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"targetUrl\":\"https://example.com/x\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.code").value("abc1234"))
        .andExpect(jsonPath("$.targetUrl").value("https://example.com/x"));
  }

  @Test
  void postWithoutIdempotencyKeyIs400() throws Exception {
    mvc.perform(post("/api/links")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"targetUrl\":\"https://example.com/x\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("Missing required header: Idempotency-Key"));
  }

  @Test
  void postWithBlankTargetIs400FromValidation() throws Exception {
    mvc.perform(post("/api/links")
            .header("Idempotency-Key", "idem-2")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"targetUrl\":\"\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("targetUrl")));
  }

  @Test
  void postWithInvalidUrlIs400() throws Exception {
    when(service.create(eq("idem-3"), any(CreateLinkRequest.class)))
        .thenThrow(new InvalidUrlException("targetUrl must not point to a private or local IP address"));

    mvc.perform(post("/api/links")
            .header("Idempotency-Key", "idem-3")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"targetUrl\":\"http://10.0.0.1/x\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("private")));
  }

  @Test
  void getCodeRedirectsWith302AndLocation() throws Exception {
    when(service.resolveForRedirect("abc1234", null, null)).thenReturn("https://example.com/x");

    mvc.perform(get("/abc1234"))
        .andExpect(status().isFound())
        .andExpect(header().string("Location", "https://example.com/x"))
        .andExpect(header().string("Cache-Control", "no-store"));
  }

  @Test
  void getUnknownCodeIs404AndExpiredIs410() throws Exception {
    when(service.resolveForRedirect("missing", null, null))
        .thenThrow(new LinkNotFoundException("Link not found"));
    when(service.resolveForRedirect("oldcode", null, null))
        .thenThrow(new LinkExpiredException("Link expired"));

    mvc.perform(get("/missing")).andExpect(status().isNotFound());
    mvc.perform(get("/oldcode")).andExpect(status().isGone());
  }

  @Test
  void getLinksReturnsEmptyPage() throws Exception {
    when(service.listLinks(null, 20))
        .thenReturn(new io.agentic.sdlc.shortener.api.LinkPageResponse(java.util.List.of(), null));

    mvc.perform(get("/api/links"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isArray())
        .andExpect(jsonPath("$.nextCursor").doesNotExist());
  }

  @Test
  void statsReturnsCounters() throws Exception {
    when(service.stats("abc1234")).thenReturn(new LinkStatsResponse("abc1234",
        "https://example.com/x", Instant.parse("2026-12-21T10:00:00Z"),
        Instant.parse("2027-01-01T00:00:00Z"), false, 7));

    mvc.perform(get("/api/links/abc1234/stats"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value("abc1234"))
        .andExpect(jsonPath("$.visitCount").value(7))
        .andExpect(jsonPath("$.expired").value(false));
  }
}
