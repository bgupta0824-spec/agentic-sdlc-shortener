package io.agentic.sdlc.shortener.error;

/** The requested custom alias is already in use. */
public class AliasConflictException extends RuntimeException {
  public AliasConflictException(String message) {
    super(message);
  }
}
