package com.dts.dts_learning_intelligence.rag.repository;

import com.dts.dts_learning_intelligence.rag.entity.RagEvaluationRun;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface RagEvaluationRunRepository extends JpaRepository<RagEvaluationRun, UUID> {

    List<RagEvaluationRun> findTop20ByOrderByCreatedAtDesc();
}
