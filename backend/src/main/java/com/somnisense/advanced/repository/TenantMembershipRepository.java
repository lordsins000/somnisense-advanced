package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.TenantMembershipEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TenantMembershipRepository extends JpaRepository<TenantMembershipEntity, UUID> {
    @Query("SELECT m FROM TenantMembershipEntity m JOIN FETCH m.tenant WHERE m.user.userId = :userId ORDER BY m.createdAt ASC")
    List<TenantMembershipEntity> findAllByUser_UserIdOrderByCreatedAtAsc(@Param("userId") UUID userId);
    List<TenantMembershipEntity> findAllByTenant_TenantIdOrderByCreatedAtAsc(UUID tenantId);
    Optional<TenantMembershipEntity> findByTenant_TenantIdAndUser_UserIdAndTenantRole(
            UUID tenantId,
            UUID userId,
            DomainEnums.TenantRole tenantRole
    );
    boolean existsByTenant_TenantIdAndUser_UserIdAndTenantRoleAndMembershipStatus(
            UUID tenantId,
            UUID userId,
            DomainEnums.TenantRole tenantRole,
            DomainEnums.MembershipStatus membershipStatus
    );
}
