package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.SessionOwnerUserMapEntity;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SessionOwnerUserMapRepository extends JpaRepository<SessionOwnerUserMapEntity, UUID> {
}
