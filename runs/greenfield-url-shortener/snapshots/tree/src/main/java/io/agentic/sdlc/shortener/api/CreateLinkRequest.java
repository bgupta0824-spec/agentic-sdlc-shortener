package io.agentic.sdlc.shortener.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of POST /api/links.
 *
 * @param targetUrl public http/https URL to redirect to
 * @param alias optional custom short code (3-32 chars, letters, digits, '_' or '-')
 * @param ttlSeconds optional lifetime in seconds
 */
public record CreateLinkRequest(
    @NotBlank(message = "targetUrl is required")
    @Size(max = 2048, message = "targetUrl is too long")
    String targetUrl,
    @Pattern(regexp = "^[A-Za-z0-9_-]{3,32}$",
        message = "alias must be 3-32 chars of letters, digits, '_' or '-'")
    String alias,
    @Min(value = 1, message = "ttlSeconds must be >= 1")
    @Max(value = 31536000, message = "ttlSeconds must be <= 31536000")
    Long ttlSeconds) {
}
