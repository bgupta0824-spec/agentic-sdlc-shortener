package io.agentic.sdlc.shortener.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentic.sdlc.shortener.error.InvalidUrlException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class UrlValidatorTest {

  private final UrlValidator validator = new UrlValidator(false);

  @Test
  void acceptsPublicHttpAndHttpsUrls() {
    assertEquals("https://example.com/page?x=1",
        validator.validate("  https://example.com/page?x=1  "));
    assertEquals("http://8.8.8.8/path", validator.validate("http://8.8.8.8/path"));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "",
      "not a url",
      "ftp://example.com/file",
      "file:///etc/passwd",
      "javascript:alert(1)",
      "gopher://example.com/",
      "http://user:pass@example.com/",
      "http://localhost:8080/x",
      "http://localhost.localdomain/x",
      "http://metadata.google.internal/computeMetadata/v1/",
      "http://api.internal/x",
      "http://printer.local/x",
      "http://169.254.169.254/latest/meta-data",
      "http://10.0.0.5/private",
      "http://172.16.5.4/private",
      "http://192.168.1.10/admin",
      "http://127.0.0.1:8080/",
      "http://0.0.0.0/",
      "http://[::1]/x",
      "http://[fc00::1]/x",
      "http://[fe80::1]/x",
      "http://[::ffff:127.0.0.1]/x",
      "http://[::ffff:169.254.169.254]/latest/meta-data",
      "http://2130706433/",
      "http://0x7f000001/",
      "http://0177.0.0.1/",
      "http://",
      "https:///nohost",
      "data:text/html,<script>alert(1)</script>"
  })
  void rejectsUnsafeRedirectTargets(String url) {
    assertThrows(InvalidUrlException.class, () -> validator.validate(url), url);
  }

  @Test
  void enforcesUrlLengthCapAndKeepsPathEncoding() {
    String prefix = "https://example.com/";
    String max = prefix + "a".repeat(UrlValidator.MAX_URL_LENGTH - prefix.length());
    assertEquals(UrlValidator.MAX_URL_LENGTH, max.length());
    assertEquals(max, validator.validate(max));

    String tooLong = max + "a";
    InvalidUrlException e = assertThrows(InvalidUrlException.class,
        () -> validator.validate(tooLong));
    org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains("too long"));

    assertEquals("https://example.com/a%2Fb/",
        validator.validate("https://example.com/a%2Fb/"));
  }
}
