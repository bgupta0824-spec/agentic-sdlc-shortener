package io.agentic.sdlc.shortener.service;

/** Produces candidate short codes. Uniqueness is enforced by the database. */
public interface ShortCodeGenerator {

  String nextCode();
}
