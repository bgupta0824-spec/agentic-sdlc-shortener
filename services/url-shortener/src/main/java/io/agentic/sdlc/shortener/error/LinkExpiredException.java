package io.agentic.sdlc.shortener.error;

/** The link existed but its TTL has passed. */
public class LinkExpiredException extends RuntimeException {
  public LinkExpiredException(String message) {
    super(message);
  }
}
