package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.TenantPatientLinkEntity;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TenantPatientLinkRepository extends JpaRepository<TenantPatientLinkEntity, UUID> {
    Optional<TenantPatientLinkEntity> findByPatient_PatientId(UUID patientId);
    boolean existsByPatient_PatientIdAndTenant_TenantId(UUID patientId, UUID tenantId);
}
