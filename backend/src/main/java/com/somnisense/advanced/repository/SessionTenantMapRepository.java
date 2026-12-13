package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.SessionTenantMapEntity;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SessionTenantMapRepository extends JpaRepository<SessionTenantMapEntity, UUID> {
}
