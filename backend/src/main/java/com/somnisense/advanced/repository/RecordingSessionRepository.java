package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RecordingSessionRepository extends JpaRepository<RecordingSessionEntity, UUID> {

    interface PatientSessionSummaryProjection {
        UUID getSessionId();
        UUID getPatientId();
        String getPatientPseudonym();
        DomainEnums.CohortOrigin getCohortOrigin();
        DomainEnums.SessionLifecycleStatus getLifecycleStatus();
        DomainEnums.SyncContract getSyncContract();
        Double getDurationSeconds();
        Instant getIngestedAt();
        Instant getFinalizedAt();
    }

    @EntityGraph(attributePaths = "patient")
    Optional<RecordingSessionEntity> findWithPatientBySessionId(UUID sessionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM RecordingSessionEntity s WHERE s.sessionId = :sessionId")
    Optional<RecordingSessionEntity> findLockedBySessionId(@Param("sessionId") UUID sessionId);

    boolean existsBySessionIdAndOwnerSubject(UUID sessionId, String ownerSubject);

    @EntityGraph(attributePaths = "patient")
    List<RecordingSessionEntity> findAllByOwnerSubjectOrderByIngestedAtDesc(String ownerSubject);

    @EntityGraph(attributePaths = "patient")
    @Query("""
        SELECT s FROM RecordingSessionEntity s
        WHERE s.sessionId IN (
            SELECT a.session.sessionId FROM SessionReviewerAssignmentEntity a WHERE a.reviewerSubject = :reviewer
        )
        ORDER BY s.ingestedAt DESC
        """)
    List<RecordingSessionEntity> findAssignedSessions(@Param("reviewer") String reviewerSubject);

    @EntityGraph(attributePaths = "patient")
    List<RecordingSessionEntity> findAllByOrderByIngestedAtDesc();

    @Query("""
        SELECT s.sessionId AS sessionId,
               p.patientId AS patientId,
               p.patientPseudonym AS patientPseudonym,
               p.cohortOrigin AS cohortOrigin,
               s.lifecycleStatus AS lifecycleStatus,
               s.syncContract AS syncContract,
               s.durationSeconds AS durationSeconds,
               s.ingestedAt AS ingestedAt,
               s.finalizedAt AS finalizedAt
        FROM RecordingSessionEntity s
        JOIN s.patient p
        WHERE p.patientId = :patientId
          AND p.cohortOrigin <> com.somnisense.advanced.domain.DomainEnums$CohortOrigin.SYNTHETIC_SIM
          AND SUBSTRING(p.patientPseudonym, 1, 8) <> 'ADV_SIM_'
        ORDER BY s.ingestedAt DESC
        """)
    List<PatientSessionSummaryProjection> findSanitizedSummariesByPatientId(@Param("patientId") UUID patientId);

    @Query("""
        SELECT s.sessionId AS sessionId,
               p.patientId AS patientId,
               p.patientPseudonym AS patientPseudonym,
               p.cohortOrigin AS cohortOrigin,
               s.lifecycleStatus AS lifecycleStatus,
               s.syncContract AS syncContract,
               s.durationSeconds AS durationSeconds,
               s.ingestedAt AS ingestedAt,
               s.finalizedAt AS finalizedAt
        FROM RecordingSessionEntity s
        JOIN s.patient p
        WHERE p.patientId = :patientId
          AND s.sessionId = :sessionId
          AND p.cohortOrigin <> com.somnisense.advanced.domain.DomainEnums$CohortOrigin.SYNTHETIC_SIM
          AND SUBSTRING(p.patientPseudonym, 1, 8) <> 'ADV_SIM_'
        """)
    Optional<PatientSessionSummaryProjection> findSanitizedSummaryByPatientIdAndSessionId(
            @Param("patientId") UUID patientId,
            @Param("sessionId") UUID sessionId
    );
}
