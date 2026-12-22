package io.agentic.sdlc.shortener.service;

import java.security.SecureRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Random Base62 short code generator backed by SecureRandom. */
@Component
public class RandomShortCodeGenerator implements ShortCodeGenerator {

  private static final String ALPHABET =
      "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

  private final SecureRandom random = new SecureRandom();
  private final int length;

  public RandomShortCodeGenerator(@Value("${shortener.code-length:7}") int length) {
    if (length < 3 || length > 32) {
      throw new IllegalArgumentException("shortener.code-length must be between 3 and 32");
    }
    this.length = length;
  }

  @Override
  public String nextCode() {
    StringBuilder sb = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
    }
    return sb.toString();
  }
}
