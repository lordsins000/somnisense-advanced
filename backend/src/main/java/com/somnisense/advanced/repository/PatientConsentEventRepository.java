package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientConsentEventEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PatientConsentEventRepository extends JpaRepository<PatientConsentEventEntity, UUID> {

    List<PatientConsentEventEntity> findAllByTenantIdAndPatientIdOrderByOccurredAtDescConsentEventIdDesc(
            UUID tenantId,
            UUID patientId
    );

    List<PatientConsentEventEntity> findAllByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
            UUID tenantId,
            UUID patientId,
            UUID userId,
            DomainEnums.ConsentScope consentScope
    );

    Optional<PatientConsentEventEntity> findFirstByTenantIdAndPatientIdAndUserIdAndConsentScopeOrderByOccurredAtDescConsentEventIdDesc(
            UUID tenantId,
            UUID patientId,
            UUID userId,
            DomainEnums.ConsentScope consentScope
    );
}
