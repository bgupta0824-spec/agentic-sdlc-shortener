package io.agentic.sdlc.shortener.error;

/** The Idempotency-Key was already used with a different request body. */
public class IdempotencyConflictException extends RuntimeException {
  public IdempotencyConflictException(String message) {
    super(message);
  }
}
