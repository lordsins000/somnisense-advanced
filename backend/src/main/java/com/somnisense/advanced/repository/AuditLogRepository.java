package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.AuditLogEntity;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

public interface AuditLogRepository extends JpaRepository<AuditLogEntity, Long>, JpaSpecificationExecutor<AuditLogEntity> {
    List<AuditLogEntity> findAllByOrderByOccurredAtDesc(Pageable pageable);
}
