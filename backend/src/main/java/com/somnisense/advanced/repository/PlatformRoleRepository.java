package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PlatformRoleEntity;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PlatformRoleRepository extends JpaRepository<PlatformRoleEntity, UUID> {
    List<PlatformRoleEntity> findAllByUser_UserId(UUID userId);
    Optional<PlatformRoleEntity> findByUser_UserIdAndRoleName(UUID userId, DomainEnums.PlatformRoleName roleName);
    boolean existsByUser_UserIdAndRoleName(UUID userId, DomainEnums.PlatformRoleName roleName);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT pr FROM PlatformRoleEntity pr JOIN FETCH pr.user WHERE pr.roleName = :roleName")
    List<PlatformRoleEntity> findAllByRoleNameForUpdate(@Param("roleName") DomainEnums.PlatformRoleName roleName);

    @Query("""
            SELECT COUNT(pr) FROM PlatformRoleEntity pr
            JOIN pr.user u
            WHERE pr.roleName = :roleName
              AND u.accountStatus = com.somnisense.advanced.domain.DomainEnums.AccountStatus.ACTIVE
            """)
    long countActiveUsersWithRole(@Param("roleName") DomainEnums.PlatformRoleName roleName);

    @Query("""
            SELECT COUNT(pr) > 0 FROM PlatformRoleEntity pr
            JOIN pr.user u
            WHERE u.userId = :userId
              AND pr.roleName = :roleName
              AND u.accountStatus = com.somnisense.advanced.domain.DomainEnums.AccountStatus.ACTIVE
            """)
    boolean isUserActiveWithRole(@Param("userId") UUID userId, @Param("roleName") DomainEnums.PlatformRoleName roleName);
}
