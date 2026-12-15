package com.dts.dts_learning_intelligence.rag.repository;

import com.dts.dts_learning_intelligence.rag.entity.UserAiRestriction;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface UserAiRestrictionRepository extends JpaRepository<UserAiRestriction, UUID> {

    Optional<UserAiRestriction> findByUserId(UUID userId);

    List<UserAiRestriction> findByActiveTrue();
}
