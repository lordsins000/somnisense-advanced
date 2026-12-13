package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PredictionRunEntity;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PredictionRunRepository extends JpaRepository<PredictionRunEntity, UUID> {

    interface PatientRunSummaryProjection {
        UUID getRunId();
        UUID getSessionId();
        DomainEnums.JobStatus getJobStatus();
        DomainEnums.CalibrationStatus getCalibrationStatus();
        DomainEnums.OperatingRegime getOperatingRegime();
        DomainEnums.SyncContract getSyncContractUsed();
        Float getAbstainPct();
        Float getEventRatePerValidHour();
        Instant getCreatedAt();
        Instant getCompletedAt();
    }

    @EntityGraph(attributePaths = {"session", "session.patient", "modelVersion"})
    List<PredictionRunEntity> findAllBySession_SessionIdOrderByCreatedAtDesc(UUID sessionId);

    @EntityGraph(attributePaths = {"session", "session.patient", "modelVersion"})
    Optional<PredictionRunEntity> findByRunIdAndSession_SessionId(UUID runId, UUID sessionId);

    boolean existsBySession_SessionIdAndJobStatusIn(UUID sessionId, Collection<DomainEnums.JobStatus> statuses);

    List<PredictionRunEntity> findAllByJobStatusIn(Collection<DomainEnums.JobStatus> statuses);

    @Query("""
        SELECT r.runId AS runId,
               r.session.sessionId AS sessionId,
               r.jobStatus AS jobStatus,
               r.calibrationStatus AS calibrationStatus,
               r.operatingRegime AS operatingRegime,
               r.syncContractUsed AS syncContractUsed,
               r.abstainPct AS abstainPct,
               r.eventRatePerValidHour AS eventRatePerValidHour,
               r.createdAt AS createdAt,
               r.completedAt AS completedAt
        FROM PredictionRunEntity r
        WHERE r.session.patient.patientId = :patientId
          AND r.session.patient.cohortOrigin <> com.somnisense.advanced.domain.DomainEnums$CohortOrigin.SYNTHETIC_SIM
          AND SUBSTRING(r.session.patient.patientPseudonym, 1, 8) <> 'ADV_SIM_'
        ORDER BY r.createdAt DESC
        """)
    List<PatientRunSummaryProjection> findSanitizedRunSummariesByPatientId(@Param("patientId") UUID patientId);

    @Query("""
        SELECT r.runId AS runId,
               r.session.sessionId AS sessionId,
               r.jobStatus AS jobStatus,
               r.calibrationStatus AS calibrationStatus,
               r.operatingRegime AS operatingRegime,
               r.syncContractUsed AS syncContractUsed,
               r.abstainPct AS abstainPct,
               r.eventRatePerValidHour AS eventRatePerValidHour,
               r.createdAt AS createdAt,
               r.completedAt AS completedAt
        FROM PredictionRunEntity r
        WHERE r.session.patient.patientId = :patientId
          AND r.session.sessionId = :sessionId
          AND r.session.patient.cohortOrigin <> com.somnisense.advanced.domain.DomainEnums$CohortOrigin.SYNTHETIC_SIM
          AND SUBSTRING(r.session.patient.patientPseudonym, 1, 8) <> 'ADV_SIM_'
        ORDER BY r.createdAt DESC
        """)
    List<PatientRunSummaryProjection> findSanitizedRunSummariesByPatientIdAndSessionId(
            @Param("patientId") UUID patientId,
            @Param("sessionId") UUID sessionId
    );
}
