package io.agentic.sdlc.shortener.repository;

import io.agentic.sdlc.shortener.domain.LinkEntity;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface LinkRepository extends JpaRepository<LinkEntity, Long> {

  Optional<LinkEntity> findByCode(String code);

  boolean existsByCode(String code);

  @Modifying
  @Query("update LinkEntity l set l.visitCount = l.visitCount + 1 where l.code = :code")
  int incrementVisitCount(@Param("code") String code);
}
