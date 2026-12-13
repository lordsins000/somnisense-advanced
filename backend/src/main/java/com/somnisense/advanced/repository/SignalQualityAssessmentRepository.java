package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.SignalQualityAssessmentEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SignalQualityAssessmentRepository extends JpaRepository<SignalQualityAssessmentEntity, UUID> {
    List<SignalQualityAssessmentEntity> findAllBySession_SessionIdOrderByAssessedAtDescQcIdDesc(UUID sessionId);
    Optional<SignalQualityAssessmentEntity> findFirstBySession_SessionIdOrderByAssessedAtDescQcIdDesc(UUID sessionId);
}
