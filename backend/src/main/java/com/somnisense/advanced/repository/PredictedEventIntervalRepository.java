package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.PredictedEventIntervalEntity;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PredictedEventIntervalRepository extends JpaRepository<PredictedEventIntervalEntity, UUID> {
    List<PredictedEventIntervalEntity> findAllByRun_RunIdOrderByOnsetRelSAsc(UUID runId);
}
