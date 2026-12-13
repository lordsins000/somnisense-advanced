package com.somnisense.advanced.repository;

import com.somnisense.advanced.domain.UserEntity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserRepository extends JpaRepository<UserEntity, UUID> {
    Optional<UserEntity> findByOidcIssuerAndOidcSubject(String oidcIssuer, String oidcSubject);
    List<UserEntity> findByOidcSubject(String oidcSubject);
    List<UserEntity> findAllByOrderByCreatedAtDesc();
}
