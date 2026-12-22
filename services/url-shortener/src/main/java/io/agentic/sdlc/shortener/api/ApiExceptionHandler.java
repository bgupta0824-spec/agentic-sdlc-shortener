package io.agentic.sdlc.shortener.api;

import io.agentic.sdlc.shortener.error.AliasConflictException;
import io.agentic.sdlc.shortener.error.IdempotencyConflictException;
import io.agentic.sdlc.shortener.error.InvalidUrlException;
import io.agentic.sdlc.shortener.error.LinkExpiredException;
import io.agentic.sdlc.shortener.error.LinkNotFoundException;
import io.agentic.sdlc.shortener.error.ServiceUnavailableException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps service exceptions to JSON error responses. */
@RestControllerAdvice
public class ApiExceptionHandler {

  private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String message) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("timestamp", Instant.now().toString());
    body.put("status", status.value());
    body.put("error", message);
    return ResponseEntity.status(status).body(body);
  }

  @ExceptionHandler(InvalidUrlException.class)
  public ResponseEntity<Map<String, Object>> invalidUrl(InvalidUrlException e) {
    return error(HttpStatus.BAD_REQUEST, e.getMessage());
  }

  @ExceptionHandler(LinkNotFoundException.class)
  public ResponseEntity<Map<String, Object>> notFound(LinkNotFoundException e) {
    return error(HttpStatus.NOT_FOUND, e.getMessage());
  }

  @ExceptionHandler(LinkExpiredException.class)
  public ResponseEntity<Map<String, Object>> expired(LinkExpiredException e) {
    return error(HttpStatus.GONE, e.getMessage());
  }

  @ExceptionHandler({AliasConflictException.class, IdempotencyConflictException.class})
  public ResponseEntity<Map<String, Object>> conflict(RuntimeException e) {
    return error(HttpStatus.CONFLICT, e.getMessage());
  }

  @ExceptionHandler(ServiceUnavailableException.class)
  public ResponseEntity<Map<String, Object>> unavailable(ServiceUnavailableException e) {
    return error(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<Map<String, Object>> validation(MethodArgumentNotValidException e) {
    String message = e.getBindingResult().getFieldErrors().stream()
        .map(f -> f.getField() + ": " + f.getDefaultMessage())
        .collect(Collectors.joining("; "));
    return error(HttpStatus.BAD_REQUEST, message.isBlank() ? "validation failed" : message);
  }

  @ExceptionHandler(MissingRequestHeaderException.class)
  public ResponseEntity<Map<String, Object>> missingHeader(MissingRequestHeaderException e) {
    return error(HttpStatus.BAD_REQUEST, "Missing required header: " + e.getHeaderName());
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException e) {
    return error(HttpStatus.BAD_REQUEST, "Request body is not valid JSON");
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<Map<String, Object>> illegalArgument(IllegalArgumentException e) {
    return error(HttpStatus.BAD_REQUEST, e.getMessage());
  }
}
