package io.agentic.sdlc.shortener.error;

/** No link exists for this code. */
public class LinkNotFoundException extends RuntimeException {
  public LinkNotFoundException(String message) {
    super(message);
  }
}
