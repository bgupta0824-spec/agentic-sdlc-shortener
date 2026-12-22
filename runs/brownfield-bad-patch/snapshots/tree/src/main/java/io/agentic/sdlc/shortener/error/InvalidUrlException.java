package io.agentic.sdlc.shortener.error;

/** The target URL is not an allowed public http/https URL. */
public class InvalidUrlException extends RuntimeException {
  public InvalidUrlException(String message) {
    super(message);
  }
}
