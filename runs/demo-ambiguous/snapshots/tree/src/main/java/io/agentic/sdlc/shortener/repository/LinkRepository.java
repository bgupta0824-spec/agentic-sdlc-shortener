package io.agentic.sdlc.shortener.repository;

import io.agentic.sdlc.shortener.domain.LinkEntity;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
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

  List<LinkEntity> findAllByOrderByCreatedAtDescIdDesc(Pageable pageable);

  @Query("select l from LinkEntity l where "
      + "(l.createdAt < :createdAt or (l.createdAt = :createdAt and l.id < :id)) "
      + "order by l.createdAt desc, l.id desc")
  List<LinkEntity> findPageAfter(@Param("createdAt") Instant createdAt,
      @Param("id") Long id, Pageable pageable);
}
