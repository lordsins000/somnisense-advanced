package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PatientRepository extends JpaRepository<PatientEntity, UUID> {
    Optional<PatientEntity> findByPatientPseudonym(String patientPseudonym);
    List<PatientEntity> findAllByOrderByCreatedAtDesc();
    List<PatientEntity> findAllByCohortOriginOrderByCreatedAtDesc(DomainEnums.CohortOrigin cohortOrigin);
}
