package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.SessionReviewerAssignmentEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface SessionReviewerAssignmentRepository extends JpaRepository<SessionReviewerAssignmentEntity, UUID> {
    boolean existsBySession_SessionIdAndReviewerSubject(UUID sessionId, String reviewerSubject);
    Optional<SessionReviewerAssignmentEntity> findBySession_SessionIdAndReviewerSubject(UUID sessionId, String reviewerSubject);

    @Query("SELECT a FROM SessionReviewerAssignmentEntity a JOIN FETCH a.session s JOIN FETCH s.patient p ORDER BY a.assignedAt DESC")
    List<SessionReviewerAssignmentEntity> findAllWithSessionOrderByAssignedAtDesc();
}
