package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.StreamAssetEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface StreamAssetRepository extends JpaRepository<StreamAssetEntity, UUID> {
    List<StreamAssetEntity> findAllBySession_SessionIdOrderByCreatedAtAsc(UUID sessionId);
    Optional<StreamAssetEntity> findBySession_SessionIdAndStreamKind(UUID sessionId, DomainEnums.StreamKind streamKind);
}
