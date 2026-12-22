package io.agentic.sdlc.shortener.repository;

import io.agentic.sdlc.shortener.domain.IdempotencyEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IdempotencyRepository extends JpaRepository<IdempotencyEntity, String> {
}
