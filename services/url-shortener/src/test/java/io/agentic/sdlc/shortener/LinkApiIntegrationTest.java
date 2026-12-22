package io.agentic.sdlc.shortener;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentic.sdlc.shortener.domain.LinkEntity;
import io.agentic.sdlc.shortener.repository.LinkRepository;
import io.agentic.sdlc.shortener.service.AnalyticsRecorder;
import io.agentic.sdlc.shortener.service.InMemoryLinkCache;
import io.agentic.sdlc.shortener.service.ShortCodeGenerator;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(LinkApiIntegrationTest.TestGeneratorConfig.class)
class LinkApiIntegrationTest {

  @TestConfiguration
  static class TestGeneratorConfig {
    @Bean
    @Primary
    ScriptedCodeGenerator scriptedCodeGenerator() {
      return new ScriptedCodeGenerator();
    }
  }

  /** Test generator: returns queued codes, then falls back to a counter. */
  static class ScriptedCodeGenerator implements ShortCodeGenerator {
    private final Deque<String> queue = new ArrayDeque<>();
    private int counter = 0;

    void enqueue(String... codes) {
      for (String code : codes) {
        queue.add(code);
      }
    }

    @Override
    public synchronized String nextCode() {
      String next = queue.poll();
      if (next != null) {
        return next;
      }
      return String.format("gen%05d", ++counter);
    }
  }

  @Autowired
  private MockMvc mvc;
  @Autowired
  private LinkRepository linkRepository;
  @Autowired
  private ScriptedCodeGenerator generator;
  @Autowired
  private InMemoryLinkCache cache;
  @Autowired
  private AnalyticsRecorder analytics;
  private final ObjectMapper mapper = new ObjectMapper();

  @BeforeEach
  void reset() {
    linkRepository.deleteAll();
    cache.clear();
    generator.queue.clear();
  }

  private String createLink(String idemKey, String body) throws Exception {
    MvcResult result = mvc.perform(post("/api/links")
            .header("Idempotency-Key", idemKey)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isCreated())
        .andReturn();
    JsonNode json = mapper.readTree(result.getResponse().getContentAsString());
    return json.get("code").asText();
  }

  @Test
  void createRedirectStatsFlowWithCacheAside() throws Exception {
    String code = createLink("idem-flow-1",
        "{\"targetUrl\":\"https://example.com/a\",\"ttlSeconds\":300}");
    assertNotNull(code);

    for (int i = 0; i < 2; i++) {
      mvc.perform(get("/" + code))
          .andExpect(status().isFound())
          .andExpect(header().string("Location", "https://example.com/a"));
    }
    assertTrue(cache.get(code).isPresent(), "second redirect must be served through cache");
    assertTrue(analytics.flush(3000), "queued click events must be applied");

    mvc.perform(get("/api/links/" + code + "/stats"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(code))
        .andExpect(jsonPath("$.visitCount").value(2))
        .andExpect(jsonPath("$.expired").value(false));
  }

  @Test
  void idempotencyReplaysSameLinkAndRejectsDifferentBody() throws Exception {
    String body = "{\"targetUrl\":\"https://example.com/idem\",\"alias\":\"idem-alias\"}";
    String first = createLink("same-key", body);
    String second = createLink("same-key", body);
    assertEquals(first, second);
    assertEquals("idem-alias", first);
    assertEquals(1, linkRepository.count());

    mvc.perform(post("/api/links")
            .header("Idempotency-Key", "same-key")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"targetUrl\":\"https://example.com/other\"}"))
        .andExpect(status().isConflict());
  }

  @Test
  void duplicateCustomAliasIs409() throws Exception {
    createLink("alias-key-1", "{\"targetUrl\":\"https://example.com/1\",\"alias\":\"samecode\"}");
    mvc.perform(post("/api/links")
            .header("Idempotency-Key", "alias-key-2")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"targetUrl\":\"https://example.com/2\",\"alias\":\"samecode\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("samecode")));
  }

  @Test
  void generatedCodeCollisionRetriesAndSucceeds() throws Exception {
    linkRepository.saveAndFlush(new LinkEntity("taken01", "https://example.com/old",
        Instant.now(), null, false));
    generator.enqueue("taken01", "free002");

    String code = createLink("collision-key", "{\"targetUrl\":\"https://example.com/new\"}");
    assertEquals("free002", code);
  }

  @Test
  void expiredLinkReturns410AndStatsShowsExpired() throws Exception {
    String code = createLink("expiry-key", "{\"targetUrl\":\"https://example.com/exp\",\"ttlSeconds\":60}");
    LinkEntity entity = linkRepository.findByCode(code).orElseThrow();
    entity.setExpiresAt(Instant.now().minusSeconds(5));
    linkRepository.saveAndFlush(entity);

    mvc.perform(get("/" + code)).andExpect(status().isGone());
    mvc.perform(get("/api/links/" + code + "/stats"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.expired").value(true));
  }

  @Test
  void ssrfAndInvalidTargetUrlsAreRejectedWith400() throws Exception {
    String[] badUrls = {
        "http://169.254.169.254/latest/meta-data",
        "http://10.0.0.5/internal",
        "http://localhost:8080/admin",
        "file:///etc/passwd",
        "ftp://example.com/file",
        "http://2130706433/",
        "http://user:pass@example.com/x"
    };
    int n = 0;
    for (String url : badUrls) {
      mvc.perform(post("/api/links")
              .header("Idempotency-Key", "ssrf-key-" + (n++))
              .contentType(MediaType.APPLICATION_JSON)
              .content("{\"targetUrl\":\"" + url + "\"}"))
          .andExpect(status().isBadRequest());
    }
    assertEquals(0, linkRepository.count());
  }

  @Test
  void botProbesAndDuplicateEventIdsDoNotCountAsVisits() throws Exception {
    String code = createLink("analytics-key", "{\"targetUrl\":\"https://example.com/hot\"}");

    mvc.perform(get("/" + code).header("User-Agent", "Googlebot/2.1"))
        .andExpect(status().isFound());
    mvc.perform(get("/" + code).header("User-Agent", "Mozilla/5.0")
            .header("X-Event-Id", "evt-same-1"))
        .andExpect(status().isFound());
    mvc.perform(get("/" + code).header("User-Agent", "Mozilla/5.0")
            .header("X-Event-Id", "evt-same-1"))
        .andExpect(status().isFound());
    assertTrue(analytics.flush(3000));

    mvc.perform(get("/api/links/" + code + "/stats"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visitCount").value(1));
  }

  @Test
  void listingUsesKeysetCursorAndStaysStableAcrossInserts() throws Exception {
    Instant base = Instant.parse("2026-12-21T10:00:00Z");
    for (int i = 1; i <= 5; i++) {
      linkRepository.saveAndFlush(new LinkEntity("page00" + i,
          "https://example.com/p" + i, base.plusSeconds(i), null, false));
    }

    MvcResult first = mvc.perform(get("/api/links").param("limit", "2"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].code").value("page005"))
        .andExpect(jsonPath("$.items[1].code").value("page004"))
        .andReturn();
    String cursor1 = mapper.readTree(first.getResponse().getContentAsString())
        .get("nextCursor").asText();
    assertNotNull(cursor1);

    // A new newest row is inserted between page requests; keyset paging must
    // not repeat or skip older rows.
    linkRepository.saveAndFlush(new LinkEntity("newpage", "https://example.com/new",
        base.plusSeconds(10), null, false));

    MvcResult second = mvc.perform(get("/api/links").param("limit", "2").param("cursor", cursor1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].code").value("page003"))
        .andExpect(jsonPath("$.items[1].code").value("page002"))
        .andReturn();
    String cursor2 = mapper.readTree(second.getResponse().getContentAsString())
        .get("nextCursor").asText();
    assertNotNull(cursor2);

    mvc.perform(get("/api/links").param("limit", "2").param("cursor", cursor2))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].code").value("page001"))
        .andExpect(jsonPath("$.nextCursor").doesNotExist());

    mvc.perform(get("/api/links").param("cursor", "not-a-cursor"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void unknownCodeIs404AndActuatorHealthIsUp() throws Exception {
    mvc.perform(get("/nosuchcode")).andExpect(status().isNotFound());
    mvc.perform(get("/api/links/nosuchcode/stats")).andExpect(status().isNotFound());
    mvc.perform(get("/actuator/health"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"));
  }
}
