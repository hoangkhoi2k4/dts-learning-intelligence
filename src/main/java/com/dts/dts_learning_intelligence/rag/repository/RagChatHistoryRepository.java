package com.dts.dts_learning_intelligence.rag.repository;

import com.dts.dts_learning_intelligence.rag.entity.RagChatHistory;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface RagChatHistoryRepository extends JpaRepository<RagChatHistory, UUID> {

    List<RagChatHistory> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

    long deleteByIdAndUserId(UUID id, UUID userId);

    long deleteByUserId(UUID userId);
}
