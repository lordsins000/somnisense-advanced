package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientUserLinkEntity;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PatientUserLinkRepository extends JpaRepository<PatientUserLinkEntity, UUID> {

    interface ActiveLinkView {
        UUID getLinkId();
        UUID getPatientId();
        UUID getUserId();
        DomainEnums.LinkStatus getLinkStatus();
        Instant getCreatedAt();
        Instant getUpdatedAt();
    }

    Optional<PatientUserLinkEntity> findByPatient_PatientIdAndUser_UserId(UUID patientId, UUID userId);

    Optional<PatientUserLinkEntity> findByPatient_PatientIdAndLinkStatus(UUID patientId, DomainEnums.LinkStatus linkStatus);

    Optional<PatientUserLinkEntity> findByUser_UserIdAndLinkStatus(UUID userId, DomainEnums.LinkStatus linkStatus);

    @EntityGraph(attributePaths = {"patient", "user"})
    List<PatientUserLinkEntity> findAllByPatient_PatientIdOrderByCreatedAtDesc(UUID patientId);

    @EntityGraph(attributePaths = {"patient", "user"})
    List<PatientUserLinkEntity> findAllByOrderByCreatedAtDesc();

    /**
     * Reads patient_user_links scalar foreign-key IDs without joining or hydrating PatientEntity,
     * keeping ROLE_patient lookups strictly compliant with V12 RLS (which denies ROLE_patient SELECT on patients).
     */
    @Query("""
        SELECT l.linkId AS linkId,
               l.patient.patientId AS patientId,
               l.user.userId AS userId,
               l.linkStatus AS linkStatus,
               l.createdAt AS createdAt,
               l.updatedAt AS updatedAt
        FROM PatientUserLinkEntity l
        WHERE l.user.userId = :userId
          AND l.linkStatus = com.somnisense.advanced.domain.DomainEnums$LinkStatus.ACTIVE
        ORDER BY l.createdAt DESC
        """)
    List<ActiveLinkView> findActiveLinkViewsForUser(@Param("userId") UUID userId);
}
