package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.ModelVersionEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ModelVersionRepository extends JpaRepository<ModelVersionEntity, UUID> {
    Optional<ModelVersionEntity> findByModelTag(String modelTag);
    Optional<ModelVersionEntity> findFirstByActiveForResearchTrueOrderByCreatedAtDesc();
    List<ModelVersionEntity> findAllByOrderByCreatedAtDesc();
}
