package com.somnisense.advanced.service;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.PatientEntity;
import com.somnisense.advanced.domain.PatientUserLinkEntity;
import com.somnisense.advanced.domain.PlatformRoleEntity;
import com.somnisense.advanced.domain.TenantEntity;
import com.somnisense.advanced.domain.TenantMembershipEntity;
import com.somnisense.advanced.domain.TenantPatientLinkEntity;
import com.somnisense.advanced.domain.UserEntity;
import com.somnisense.advanced.repository.PatientRepository;
import com.somnisense.advanced.repository.PatientUserLinkRepository;
import com.somnisense.advanced.repository.PlatformRoleRepository;
import com.somnisense.advanced.repository.TenantMembershipRepository;
import com.somnisense.advanced.repository.TenantPatientLinkRepository;
import com.somnisense.advanced.repository.TenantRepository;
import com.somnisense.advanced.repository.UserRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.security.SessionRevocationService;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.net.URI;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class IdentityLifecycleService {

    private static final int MAX_OIDC_ISSUER_LENGTH = 512;
    private static final int MAX_OIDC_SUBJECT_LENGTH = 255;
    private static final int MAX_DISPLAY_NAME_LENGTH = 255;

    public static final String LOCAL_DEV_ISSUER = "somnisense-local-dev";
    public static final String DEFAULT_RESEARCH_TENANT_SLUG = "default_research_tenant";
    public static final UUID DEFAULT_RESEARCH_TENANT_ID =
            UUID.fromString("00000000-0000-4000-8000-000000000001");

    public record ResolvedActorIdentity(String issuer, String subject, List<String> authorityRoles) {
    }

    public record LifecycleDecision(
            boolean allowed,
            HttpStatus httpStatus,
            DomainEnums.AccountStatus status,
            String errorCode,
            String detail,
            List<GrantedAuthority> authoritativeRoles,
            DbExecutionContext dbContext,
            String auditAction,
            String auditResource
    ) {
        public LifecycleDecision(
                boolean allowed,
                HttpStatus httpStatus,
                DomainEnums.AccountStatus status,
                String errorCode,
                String detail,
                List<GrantedAuthority> authoritativeRoles,
                DbExecutionContext dbContext
        ) {
            this(allowed, httpStatus, status, errorCode, detail, authoritativeRoles, dbContext, null, null);
        }

        public static LifecycleDecision permit(DomainEnums.AccountStatus status) {
            return new LifecycleDecision(true, HttpStatus.OK, status, null, null, null, null, null, null);
        }

        public static LifecycleDecision permit(DomainEnums.AccountStatus status, DbExecutionContext dbContext) {
            return new LifecycleDecision(true, HttpStatus.OK, status, null, null, null, dbContext, null, null);
        }

        public static LifecycleDecision permitWithRoles(DomainEnums.AccountStatus status, List<GrantedAuthority> roles) {
            return new LifecycleDecision(true, HttpStatus.OK, status, null, null, roles, null, null, null);
        }

        public static LifecycleDecision permitWithRolesAndContext(
                DomainEnums.AccountStatus status,
                List<GrantedAuthority> roles,
                DbExecutionContext dbContext
        ) {
            return new LifecycleDecision(true, HttpStatus.OK, status, null, null, roles, dbContext, null, null);
        }

        public static LifecycleDecision deny(DomainEnums.AccountStatus status, String code, String detail) {
            return new LifecycleDecision(false, HttpStatus.FORBIDDEN, status, code, detail, null, null, null, null);
        }

        public static LifecycleDecision deny(HttpStatus httpStatus, DomainEnums.AccountStatus status, String code, String detail) {
            return new LifecycleDecision(false, httpStatus, status, code, detail, null, null, null, null);
        }

        public static LifecycleDecision denyWithAudit(
                HttpStatus httpStatus,
                DomainEnums.AccountStatus status,
                String code,
                String detail,
                List<GrantedAuthority> roles,
                String auditAction,
                String auditResource
        ) {
            return new LifecycleDecision(false, httpStatus, status, code, detail, roles, null, auditAction, auditResource);
        }
    }

    private final TenantRepository tenantRepository;
    private final UserRepository userRepository;
    private final PlatformRoleRepository platformRoleRepository;
    private final TenantMembershipRepository membershipRepository;
    private final TenantPatientLinkRepository tenantPatientLinkRepository;
    private final PatientUserLinkRepository patientUserLinkRepository;
    private final PatientRepository patientRepository;
    private final AuditService auditService;
    private final Environment environment;
    private final AppProperties appProperties;
    private final ObjectProvider<SessionRevocationService> sessionRevocationServiceProvider;
    private volatile TransactionTemplate readTx;
    private volatile TransactionTemplate requiresNewReadTx;
    private volatile TransactionTemplate writeTx;

    public IdentityLifecycleService(
            TenantRepository tenantRepository,
            UserRepository userRepository,
            PlatformRoleRepository platformRoleRepository,
            TenantMembershipRepository membershipRepository,
            TenantPatientLinkRepository tenantPatientLinkRepository,
            PatientUserLinkRepository patientUserLinkRepository,
            PatientRepository patientRepository,
            AuditService auditService,
            Environment environment,
            AppProperties appProperties
    ) {
        this(tenantRepository, userRepository, platformRoleRepository, membershipRepository,
                tenantPatientLinkRepository, patientUserLinkRepository, patientRepository,
                auditService, environment, appProperties, null);
    }

    @Autowired
    public IdentityLifecycleService(
            TenantRepository tenantRepository,
            UserRepository userRepository,
            PlatformRoleRepository platformRoleRepository,
            TenantMembershipRepository membershipRepository,
            TenantPatientLinkRepository tenantPatientLinkRepository,
            PatientUserLinkRepository patientUserLinkRepository,
            PatientRepository patientRepository,
            AuditService auditService,
            Environment environment,
            AppProperties appProperties,
            ObjectProvider<SessionRevocationService> sessionRevocationServiceProvider
    ) {
        this.tenantRepository = tenantRepository;
        this.userRepository = userRepository;
        this.platformRoleRepository = platformRoleRepository;
        this.membershipRepository = membershipRepository;
        this.tenantPatientLinkRepository = tenantPatientLinkRepository;
        this.patientUserLinkRepository = patientUserLinkRepository;
        this.patientRepository = patientRepository;
        this.auditService = auditService;
        this.environment = environment;
        this.appProperties = appProperties;
        this.sessionRevocationServiceProvider = sessionRevocationServiceProvider;
    }

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager != null) {
            TransactionTemplate r = new TransactionTemplate(transactionManager);
            r.setReadOnly(true);
            this.readTx = r;
            TransactionTemplate rn = new TransactionTemplate(transactionManager);
            rn.setReadOnly(true);
            rn.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewReadTx = rn;
            this.writeTx = new TransactionTemplate(transactionManager);
        }
    }

    private <T> T inReadTx(Supplier<T> action) {
        TransactionTemplate tx = this.readTx;
        return tx != null ? tx.execute(status -> action.get()) : action.get();
    }

    private <T> T inIsolatedReadTx(Supplier<T> action) {
        TransactionTemplate tx = org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                ? this.requiresNewReadTx
                : this.readTx;
        return tx != null ? tx.execute(status -> action.get()) : action.get();
    }

    private <T> T inWriteTx(Supplier<T> action) {
        TransactionTemplate tx = this.writeTx;
        return tx != null ? tx.execute(status -> action.get()) : action.get();
    }

    public boolean isLocalDevAutoProvisionEnabled() {
        return environment.acceptsProfiles(Profiles.of("local"))
                && !environment.acceptsProfiles(Profiles.of("prod"))
                && appProperties.security().localDevAuthEnabled();
    }

    public ResolvedActorIdentity extractIdentity(Authentication authentication) {
        String subject = authentication.getName() != null ? authentication.getName().trim() : "";
        String issuer;
        if (authentication.getPrincipal() instanceof OidcUser oidcUser) {
            String issClaim = oidcUser.getIssuer() != null
                    ? oidcUser.getIssuer().toString()
                    : oidcUser.getClaimAsString("iss");
            issuer = (issClaim != null && !issClaim.isBlank()) ? issClaim.trim() : "unknown-issuer";
            if (oidcUser.getSubject() != null && !oidcUser.getSubject().isBlank()) {
                subject = oidcUser.getSubject().trim();
            }
        } else if (authentication.getPrincipal() instanceof Jwt jwt) {
            String issClaim = jwt.getClaimAsString("iss");
            issuer = (issClaim != null && !issClaim.isBlank()) ? issClaim.trim() : "unknown-issuer";
            if (jwt.getSubject() != null && !jwt.getSubject().isBlank()) {
                subject = jwt.getSubject().trim();
            }
        } else {
            issuer = isLocalDevAutoProvisionEnabled() ? LOCAL_DEV_ISSUER : "spring-principal";
        }
        List<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(a -> a != null && a.startsWith("ROLE_"))
                .map(a -> a.substring("ROLE_".length()))
                .toList();
        return new ResolvedActorIdentity(issuer, subject, roles);
    }

    /**
     * Resolves an existing OIDC user strictly read-only or inserts a zero-privilege
     * PENDING_ACTIVATION user on first login under {@code ROLE_auth_resolver}.
     */
    public UserEntity findOrRegisterOidcPendingUser(String issuer, String subject, String displayName, String email) {
        String cleanIssuer = issuer.trim();
        String cleanSubject = subject.trim();
        DbExecutionContext resolverCtx = DbExecutionContext.authResolver(cleanIssuer, cleanSubject);
        return DbContextHolder.runWithContext(resolverCtx, () -> {
            Optional<UserEntity> existing = inReadTx(() -> userRepository.findByOidcIssuerAndOidcSubject(cleanIssuer, cleanSubject));
            if (existing.isPresent()) {
                return existing.get();
            }
            try {
                return inWriteTx(() -> {
                    Optional<UserEntity> insideWrite = userRepository.findByOidcIssuerAndOidcSubject(cleanIssuer, cleanSubject);
                    if (insideWrite.isPresent()) {
                        return insideWrite.get();
                    }
                    UserEntity created = new UserEntity(
                            cleanIssuer,
                            cleanSubject,
                            (displayName != null && !displayName.isBlank()) ? displayName.trim() : cleanSubject,
                            DomainEnums.AccountStatus.PENDING_ACTIVATION
                    );
                    created.updateProfileFromOidc(displayName, email);
                    return userRepository.saveAndFlush(created);
                });
            } catch (DataIntegrityViolationException ex) {
                return inReadTx(() -> userRepository.findByOidcIssuerAndOidcSubject(cleanIssuer, cleanSubject))
                        .orElseThrow(() -> ex);
            }
        });
    }

    public List<GrantedAuthority> loadDbAuthoritiesForSubject(String issuer, String subject) {
        if (issuer == null || issuer.isBlank() || subject == null || subject.isBlank()) {
            return List.of();
        }
        String cleanIssuer = issuer.trim();
        String cleanSubject = subject.trim();
        return DbContextHolder.runWithContext(
                DbExecutionContext.authResolver(cleanIssuer, cleanSubject),
                () -> inReadTx(() -> userRepository.findByOidcIssuerAndOidcSubject(cleanIssuer, cleanSubject)
                        .map(this::readActiveDbAuthorities)
                        .orElseGet(List::of))
        );
    }

    public List<GrantedAuthority> loadDbAuthoritiesForUser(UserEntity user) {
        if (user == null || user.getAccountStatus() != DomainEnums.AccountStatus.ACTIVE) {
            return List.of();
        }
        return DbContextHolder.runWithContext(
                DbExecutionContext.authResolver(user.getOidcIssuer(), user.getOidcSubject()),
                () -> inReadTx(() -> readActiveDbAuthorities(user))
        );
    }

    private List<GrantedAuthority> readActiveDbAuthorities(UserEntity user) {
        if (user == null || user.getAccountStatus() != DomainEnums.AccountStatus.ACTIVE) {
            return List.of();
        }
        List<GrantedAuthority> authorities = new ArrayList<>();
        for (PlatformRoleEntity role : getPlatformRoles(user.getUserId())) {
            authorities.add(new SimpleGrantedAuthority("ROLE_" + role.getRoleName().name()));
        }
        for (TenantMembershipEntity m : getTenantMemberships(user.getUserId())) {
            if (m.getMembershipStatus() == DomainEnums.MembershipStatus.ACTIVE
                    && m.getTenant() != null
                    && m.getTenant().getTenantStatus() == DomainEnums.TenantStatus.ACTIVE) {
                authorities.add(new SimpleGrantedAuthority("ROLE_" + m.getTenantRole().name()));
            }
        }
        return authorities;
    }

    public UserEntity ensureLocalDevUserProvisioned(String rawSubject, Collection<String> roles) {
        if (!isLocalDevAutoProvisionEnabled()) {
            throw new IllegalStateException("Local dev auto-provisioning is strictly forbidden outside active local profile.");
        }
        String subject = rawSubject.trim();
        record UserAndDefaultTenant(UserEntity user, TenantEntity defaultTenant) {}
        UserAndDefaultTenant provisioned = DbContextHolder.runWithContext(
                DbExecutionContext.localDevProvisioner(DEFAULT_RESEARCH_TENANT_ID, null, subject),
                () -> inWriteTx(() -> {
                    UserEntity user = userRepository.findByOidcIssuerAndOidcSubject(LOCAL_DEV_ISSUER, subject)
                            .orElseGet(() -> userRepository.saveAndFlush(
                                    new UserEntity(LOCAL_DEV_ISSUER, subject, subject, DomainEnums.AccountStatus.ACTIVE)
                            ));
                    return new UserAndDefaultTenant(user, getDefaultResearchTenant());
                })
        );
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.localDevProvisioner(
                        provisioned.defaultTenant().getTenantId(),
                        provisioned.user().getUserId(),
                        subject
                ),
                () -> inWriteTx(() -> {
                    if (roles != null) {
                        for (String role : roles) {
                            if (role == null || role.isBlank()) {
                                continue;
                            }
                            String normalized = role.trim();
                            if (DomainEnums.PlatformRoleName.system_admin.name().equals(normalized)) {
                                if (!platformRoleRepository.existsByUser_UserIdAndRoleName(
                                        provisioned.user().getUserId(), DomainEnums.PlatformRoleName.system_admin)) {
                                    platformRoleRepository.save(new PlatformRoleEntity(
                                            provisioned.user(), DomainEnums.PlatformRoleName.system_admin));
                                }
                            } else {
                                try {
                                    DomainEnums.TenantRole tenantRole = DomainEnums.TenantRole.valueOf(normalized);
                                    membershipRepository.findByTenant_TenantIdAndUser_UserIdAndTenantRole(
                                            provisioned.defaultTenant().getTenantId(),
                                            provisioned.user().getUserId(),
                                            tenantRole
                                    ).orElseGet(() -> membershipRepository.save(
                                            new TenantMembershipEntity(
                                                    provisioned.defaultTenant(), provisioned.user(), tenantRole)
                                    ));
                                } catch (IllegalArgumentException ignored) {
                                }
                            }
                        }
                    }
                    return null;
                })
        );
        return provisioned.user();
    }

    public LifecycleDecision evaluateRequestLifecycle(Authentication authentication, String requestPath, String method) {
        return evaluateRequestLifecycle(authentication, requestPath, method, null);
    }

    public LifecycleDecision evaluateRequestLifecycle(
            Authentication authentication,
            String requestPath,
            String method,
            String requestedTenantHeader
    ) {
        ResolvedActorIdentity actor = extractIdentity(authentication);
        if (actor.subject().isEmpty()) {
            return LifecycleDecision.deny(
                    DomainEnums.AccountStatus.PENDING_ACTIVATION,
                    "INVALID_SUBJECT",
                    "Authenticated principal subject must not be blank."
            );
        }

        UUID explicitTenantId = null;
        if (requestedTenantHeader != null && !requestedTenantHeader.isBlank()) {
            try {
                explicitTenantId = UUID.fromString(requestedTenantHeader.trim());
            } catch (IllegalArgumentException ex) {
                return LifecycleDecision.deny(
                        HttpStatus.BAD_REQUEST,
                        DomainEnums.AccountStatus.ACTIVE,
                        "INVALID_TENANT_ID",
                        "X-Tenant-ID header must be a valid UUID."
                );
            }
        }

        boolean isOidcPrincipal = authentication.getPrincipal() instanceof OidcUser;
        DbExecutionContext resolverCtx = DbExecutionContext.authResolver(actor.issuer(), actor.subject());
        Optional<UserEntity> existing = DbContextHolder.runWithContext(
                resolverCtx,
                () -> inReadTx(() -> userRepository.findByOidcIssuerAndOidcSubject(actor.issuer(), actor.subject()))
        );

        UserEntity user;
        if (existing.isEmpty()) {
            if (!isOidcPrincipal && isLocalDevAutoProvisionEnabled() && LOCAL_DEV_ISSUER.equals(actor.issuer())) {
                user = ensureLocalDevUserProvisioned(actor.subject(), actor.authorityRoles());
            } else {
                if (isPendingAllowedEndpoint(requestPath, method)) {
                    return LifecycleDecision.permitWithRolesAndContext(
                            DomainEnums.AccountStatus.PENDING_ACTIVATION,
                            List.of(),
                            resolverCtx
                    );
                }
                return LifecycleDecision.deny(
                        DomainEnums.AccountStatus.PENDING_ACTIVATION,
                        "ACCOUNT_PENDING_ACTIVATION",
                        "User account is pending administrator activation."
                );
            }
        } else {
            user = existing.get();
        }

        if (user.getAccountStatus() == DomainEnums.AccountStatus.SUSPENDED) {
            if (isLogoutEndpoint(requestPath, method)) {
                DbExecutionContext logoutCtx = new DbExecutionContext(
                        null, user.getUserId().toString(), actor.subject(), "ROLE_gateway_anonymous", null, null
                );
                return LifecycleDecision.permitWithRolesAndContext(
                        DomainEnums.AccountStatus.SUSPENDED,
                        List.of(),
                        logoutCtx
                );
            }
            return LifecycleDecision.deny(
                    DomainEnums.AccountStatus.SUSPENDED,
                    "ACCOUNT_SUSPENDED",
                    "User account has been suspended."
            );
        }

        if (user.getAccountStatus() == DomainEnums.AccountStatus.PENDING_ACTIVATION) {
            if (isPendingAllowedEndpoint(requestPath, method)) {
                DbExecutionContext pendingCtx = new DbExecutionContext(
                        null,
                        user.getUserId().toString(),
                        actor.subject(),
                        "ROLE_auth_resolver",
                        user.getOidcIssuer(),
                        user.getOidcSubject()
                );
                return LifecycleDecision.permitWithRolesAndContext(
                        DomainEnums.AccountStatus.PENDING_ACTIVATION,
                        List.of(),
                        pendingCtx
                );
            }
            return LifecycleDecision.deny(
                    DomainEnums.AccountStatus.PENDING_ACTIVATION,
                    "ACCOUNT_PENDING_ACTIVATION",
                    "User account is pending administrator activation."
            );
        }

        final UUID headerTid = explicitTenantId;
        return DbContextHolder.runWithContext(
                DbExecutionContext.authResolver(user.getOidcIssuer(), user.getOidcSubject()),
                () -> inReadTx(() -> buildActiveLifecycleDecision(user, actor, requestPath, method, headerTid))
        );
    }

    private LifecycleDecision buildActiveLifecycleDecision(
            UserEntity user,
            ResolvedActorIdentity actor,
            String requestPath,
            String method,
            UUID explicitTenantId
    ) {
        List<PlatformRoleEntity> platformRoles = getPlatformRoles(user.getUserId());
        boolean hasSystemAdmin = platformRoles.stream()
                .anyMatch(r -> r.getRoleName() == DomainEnums.PlatformRoleName.system_admin);

        List<TenantMembershipEntity> activeMemberships = getTenantMemberships(user.getUserId()).stream()
                .filter(m -> m.getMembershipStatus() == DomainEnums.MembershipStatus.ACTIVE
                        && m.getTenant() != null
                        && m.getTenant().getTenantStatus() == DomainEnums.TenantStatus.ACTIVE)
                .toList();

        UUID resolvedTenantId = explicitTenantId;
        if (resolvedTenantId == null) {
            boolean hasDefaultMembership = activeMemberships.stream()
                    .anyMatch(m -> DEFAULT_RESEARCH_TENANT_ID.equals(m.getTenant().getTenantId()));
            if (hasDefaultMembership) {
                resolvedTenantId = DEFAULT_RESEARCH_TENANT_ID;
            } else {
                Set<UUID> activeTenantIds = new LinkedHashSet<>();
                for (TenantMembershipEntity m : activeMemberships) {
                    activeTenantIds.add(m.getTenant().getTenantId());
                }
                if (activeTenantIds.size() == 1) {
                    resolvedTenantId = activeTenantIds.iterator().next();
                } else if (hasSystemAdmin && isAdminPatientLinkPath(requestPath)) {
                    resolvedTenantId = DEFAULT_RESEARCH_TENANT_ID;
                }
            }
        }

        Set<String> projectedRoleTokens = new LinkedHashSet<>();
        for (PlatformRoleEntity role : platformRoles) {
            projectedRoleTokens.add("ROLE_" + role.getRoleName().name());
        }
        if (resolvedTenantId != null) {
            final UUID targetTid = resolvedTenantId;
            for (TenantMembershipEntity m : activeMemberships) {
                if (targetTid.equals(m.getTenant().getTenantId())) {
                    projectedRoleTokens.add("ROLE_" + m.getTenantRole().name());
                }
            }
        }

        DbExecutionContext dbContext = DbExecutionContext.authenticatedUser(
                resolvedTenantId,
                user.getUserId(),
                actor.subject(),
                projectedRoleTokens,
                null,
                null
        );

        List<GrantedAuthority> authorities = projectedRoleTokens.stream()
                .<GrantedAuthority>map(SimpleGrantedAuthority::new)
                .toList();

        if (!hasSystemAdmin && isAdminGovernancePath(requestPath)) {
            return LifecycleDecision.denyWithAudit(
                    HttpStatus.FORBIDDEN,
                    DomainEnums.AccountStatus.ACTIVE,
                    "ADMIN_ROLE_REQUIRED",
                    "Active platform system_admin privilege required.",
                    authorities,
                    "ADMIN_GOVERNANCE_ACCESS",
                    "system:admin"
            );
        }

        if (explicitTenantId == null && resolvedTenantId == null && "POST".equalsIgnoreCase(method)) {
            if ("/api/v1/sessions".equals(requestPath)) {
                return LifecycleDecision.denyWithAudit(
                        HttpStatus.FORBIDDEN,
                        DomainEnums.AccountStatus.ACTIVE,
                        "TENANT_MEMBERSHIP_REQUIRED",
                        "Active researcher membership in target tenant required before creating a session.",
                        authorities,
                        "SESSION_CREATE",
                        "tenant:" + DEFAULT_RESEARCH_TENANT_ID
                );
            }
            if (!hasSystemAdmin && "/api/v1/patients".equals(requestPath)) {
                return LifecycleDecision.denyWithAudit(
                        HttpStatus.FORBIDDEN,
                        DomainEnums.AccountStatus.ACTIVE,
                        "TENANT_MEMBERSHIP_REQUIRED",
                        "Active researcher or system_admin privilege in target tenant required before creating a patient.",
                        authorities,
                        "PATIENT_CREATE",
                        "tenant:" + DEFAULT_RESEARCH_TENANT_ID
                );
            }
        }

        return LifecycleDecision.permitWithRolesAndContext(DomainEnums.AccountStatus.ACTIVE, authorities, dbContext);
    }

    private static boolean isAdminGovernancePath(String path) {
        return path != null && (
                "/api/v1/admin".equals(path)
                        || path.startsWith("/api/v1/admin/")
                        || "/api/v1/audit-logs".equals(path)
                        || path.startsWith("/api/v1/audit-logs/")
        );
    }

    private static boolean isAdminPatientLinkPath(String path) {
        return path != null && (
                path.startsWith("/api/v1/admin/patients/")
                        || "/api/v1/admin/patient-links".equals(path)
                        || "/api/v1/patients".equals(path)
                        || path.startsWith("/api/v1/patients/")
        );
    }

    private static boolean isPendingAllowedEndpoint(String path, String method) {
        if ("GET".equalsIgnoreCase(method) && ("/api/v1/auth/me".equals(path) || "/api/v1/account/me".equals(path))) {
            return true;
        }
        return isLogoutEndpoint(path, method);
    }

    private static boolean isLogoutEndpoint(String path, String method) {
        return "POST".equalsIgnoreCase(method) && "/api/v1/auth/logout".equals(path);
    }

    @Transactional(readOnly = true)
    public TenantEntity getDefaultResearchTenant() {
        return tenantRepository.findByTenantSlug(DEFAULT_RESEARCH_TENANT_SLUG)
                .orElseThrow(() -> new IllegalStateException("Required default_research_tenant row is missing."));
    }

    @Transactional
    public List<UserEntity> listUsers(Authentication actorAuth) {
        requireActiveAdminActor(actorAuth);
        auditService.record(actorAuth, "ADMIN_USERS_LIST", "system:users", DomainEnums.AuditOutcome.ALLOW);
        return userRepository.findAllByOrderByCreatedAtDesc();
    }

    /**
     * Pre-provisions a PENDING_ACTIVATION user account by exact (oidcIssuer, oidcSubject) and emits
     * ADMIN_USER_PROVISION atomically inside a single transaction under the caller's ROLE_system_admin
     * context (explicitly permitted by V12 users_insert and audit_logs_insert policies).
     */
    @Transactional
    public ApiDtos.UserAccountDetailResponse provisionUserDto(
            String rawIssuer,
            String rawSubject,
            String rawDisplayName,
            Authentication actorAuth
    ) {
        requireActiveAdminActor(actorAuth);
        String cleanIssuer = rawIssuer == null ? "" : rawIssuer.trim();
        String cleanSubject = rawSubject == null ? "" : rawSubject.trim();
        if (cleanIssuer.isEmpty() || cleanSubject.isEmpty()) {
            throw new ApiExceptions.InvalidRequestException("INVALID_USER_IDENTITY", "OIDC issuer and subject are required.");
        }
        if (cleanIssuer.length() > MAX_OIDC_ISSUER_LENGTH) {
            throw new ApiExceptions.InvalidRequestException("INVALID_OIDC_ISSUER", "OIDC issuer exceeds maximum length of 512 characters.");
        }
        if (cleanSubject.length() > MAX_OIDC_SUBJECT_LENGTH) {
            throw new ApiExceptions.InvalidRequestException("INVALID_USER_IDENTITY", "OIDC subject exceeds maximum length of 255 characters.");
        }
        validateProvisionedIssuer(cleanIssuer);
        String cleanDisplay = (rawDisplayName == null || rawDisplayName.isBlank()) ? cleanSubject : rawDisplayName.trim();
        if (cleanDisplay.length() > MAX_DISPLAY_NAME_LENGTH) {
            throw new ApiExceptions.InvalidRequestException("INVALID_DISPLAY_NAME", "Display name exceeds maximum length of 255 characters.");
        }

        if (userRepository.findByOidcIssuerAndOidcSubject(cleanIssuer, cleanSubject).isPresent()) {
            throw new ApiExceptions.ConflictException("USER_ALREADY_EXISTS", "A user with this OIDC issuer and subject already exists.");
        }
        UserEntity created;
        try {
            created = userRepository.saveAndFlush(
                    new UserEntity(cleanIssuer, cleanSubject, cleanDisplay, DomainEnums.AccountStatus.PENDING_ACTIVATION)
            );
        } catch (DataIntegrityViolationException ex) {
            if (isUniqueConstraintViolation(ex)) {
                throw new ApiExceptions.ConflictException("USER_ALREADY_EXISTS", "A user with this OIDC issuer and subject already exists.");
            }
            throw new ApiExceptions.InvalidRequestException("INVALID_USER_DATA", "User provisioning failed database integrity validation.");
        }
        auditService.record(actorAuth, "ADMIN_USER_PROVISION", "user:" + created.getUserId(), DomainEnums.AuditOutcome.ALLOW);
        return toUserDetailDto(created);
    }

    private void validateProvisionedIssuer(String issuer) {
        if (LOCAL_DEV_ISSUER.equals(issuer)) {
            if (!isLocalDevAutoProvisionEnabled()) {
                throw new ApiExceptions.InvalidRequestException(
                        "INVALID_OIDC_ISSUER",
                        "Local development issuer cannot be provisioned outside local profile."
                );
            }
            return;
        }
        URI parsed;
        try {
            parsed = URI.create(issuer);
        } catch (IllegalArgumentException ex) {
            throw new ApiExceptions.InvalidRequestException("INVALID_OIDC_ISSUER", "OIDC issuer must be a valid URI.");
        }
        String scheme = parsed.getScheme();
        String host = parsed.getHost();
        if (host == null || host.isBlank() || issuer.contains("oidc-unconfigured.invalid")) {
            throw new ApiExceptions.InvalidRequestException("INVALID_OIDC_ISSUER", "OIDC issuer must specify a valid host.");
        }
        if (!isLocalDevAutoProvisionEnabled()) {
            if (!"https".equalsIgnoreCase(scheme)) {
                throw new ApiExceptions.InvalidRequestException(
                        "INVALID_OIDC_ISSUER",
                        "OIDC issuer outside local development must use HTTPS."
                );
            }
        } else if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
            throw new ApiExceptions.InvalidRequestException("INVALID_OIDC_ISSUER", "OIDC issuer must use HTTP or HTTPS.");
        }
    }

    public static boolean isUniqueConstraintViolation(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor != null) {
            if (cursor instanceof SQLException sqlEx && "23505".equals(sqlEx.getSQLState())) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    @Transactional
    public UserEntity getUser(UUID userId, Authentication actorAuth) {
        requireActiveAdminActor(actorAuth);
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("USER_NOT_FOUND", "User account not found."));
        auditService.record(actorAuth, "ADMIN_USER_READ", "user:" + userId, DomainEnums.AuditOutcome.ALLOW);
        return user;
    }

    @Transactional
    public ApiDtos.UserAccountDetailResponse getUserDetailDto(UUID userId, Authentication actorAuth) {
        UserEntity user = getUser(userId, actorAuth);
        return toUserDetailDto(user);
    }

    @Transactional
    public List<ApiDtos.TenantMembershipResponse> getUserMembershipsForAdminDto(UUID userId, Authentication actorAuth) {
        requireActiveAdminActor(actorAuth);
        userRepository.findById(userId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("USER_NOT_FOUND", "User account not found."));
        List<ApiDtos.TenantMembershipResponse> memberships = getTenantMembershipDtos(userId);
        auditService.record(actorAuth, "ADMIN_USER_MEMBERSHIPS_READ", "user:" + userId, DomainEnums.AuditOutcome.ALLOW);
        return memberships;
    }

    @Transactional(readOnly = true)
    public ApiDtos.UserAccountDetailResponse getCurrentUserDetailDto(Authentication authentication) {
        UserEntity user = findActorUser(authentication)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException(
                        "USER_NOT_FOUND",
                        "User account is pending initial provisioning."
                ));
        return toUserDetailDto(user);
    }

    @Transactional(readOnly = true)
    public List<ApiDtos.TenantMembershipResponse> getTenantMembershipDtos(UUID userId) {
        return getTenantMemberships(userId).stream()
                .map(m -> new ApiDtos.TenantMembershipResponse(
                        m.getMembershipId(),
                        m.getTenant().getTenantId(),
                        m.getTenant().getTenantSlug(),
                        m.getUser().getUserId(),
                        m.getTenantRole(),
                        m.getMembershipStatus(),
                        m.getCreatedAt()
                ))
                .toList();
    }

    private ApiDtos.UserAccountDetailResponse toUserDetailDto(UserEntity user) {
        List<DomainEnums.PlatformRoleName> platformRoles = getPlatformRoles(user.getUserId()).stream()
                .map(PlatformRoleEntity::getRoleName)
                .toList();
        return new ApiDtos.UserAccountDetailResponse(
                user.getUserId(),
                user.getOidcIssuer(),
                user.getOidcSubject(),
                user.getDisplayName(),
                user.getAccountStatus(),
                platformRoles,
                getTenantMembershipDtos(user.getUserId()),
                user.getActivatedAt(),
                user.getSuspendedAt(),
                user.getCreatedAt()
        );
    }

    @Transactional(readOnly = true)
    public Optional<UserEntity> findActorUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return Optional.empty();
        }
        ResolvedActorIdentity id = extractIdentity(authentication);
        return userRepository.findByOidcIssuerAndOidcSubject(id.issuer(), id.subject());
    }

    @Transactional(readOnly = true)
    public List<PlatformRoleEntity> getPlatformRoles(UUID userId) {
        return platformRoleRepository.findAllByUser_UserId(userId);
    }

    @Transactional(readOnly = true)
    public List<TenantMembershipEntity> getTenantMemberships(UUID userId) {
        return membershipRepository.findAllByUser_UserIdOrderByCreatedAtAsc(userId);
    }

    @Transactional
    public List<TenantEntity> listTenants(Authentication actorAuth) {
        requireActiveAdminActor(actorAuth);
        auditService.record(actorAuth, "ADMIN_TENANTS_LIST", "system:tenants", DomainEnums.AuditOutcome.ALLOW);
        return tenantRepository.findAllByOrderByCreatedAtAsc();
    }

    @Transactional
    public TenantEntity createTenant(String tenantSlug, String displayName, Authentication actorAuth) {
        requireActiveAdminActor(actorAuth);
        String slug = tenantSlug.trim();
        if (tenantRepository.findByTenantSlug(slug).isPresent()) {
            throw new ApiExceptions.ConflictException("TENANT_SLUG_CONFLICT", "Tenant slug already exists.");
        }
        TenantEntity created;
        try {
            created = tenantRepository.saveAndFlush(new TenantEntity(slug, displayName.trim()));
        } catch (DataIntegrityViolationException ex) {
            throw new ApiExceptions.ConflictException("TENANT_SLUG_CONFLICT", "Tenant slug already exists.");
        }
        auditService.record(actorAuth, "ADMIN_TENANT_CREATE", "tenant:" + created.getTenantId(), DomainEnums.AuditOutcome.ALLOW);
        return created;
    }

    public TenantEntity resolveActiveTenantForSessionWrite(Authentication actorAuth, UUID requestedTenantId) {
        return resolveActiveTenantForWrite(
                actorAuth,
                requestedTenantId,
                false,
                "SESSION_CREATE",
                false,
                "Actor must hold an ACTIVE researcher_analyst membership in the requested tenant."
        );
    }

    public UserEntity requireEligibleReviewerInTenant(
            UUID sessionId,
            UUID sessionTenantId,
            String reviewerSubject,
            Authentication actorAuth
    ) {
        String trimmed = reviewerSubject == null ? "" : reviewerSubject.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_OIDC_SUBJECT_LENGTH) {
            throw denyGovernance(
                    actorAuth,
                    "SESSION_ASSIGN_REVIEWER",
                    "session:" + sessionId,
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REVIEWER_SUBJECT",
                    trimmed.isEmpty()
                            ? "Reviewer subject must not be blank."
                            : "Reviewer subject must not exceed 255 characters."
            );
        }
        ResolvedActorIdentity actorId = extractIdentity(actorAuth);
        ReviewerEligibilityCandidate check = resolveReviewerCandidate(actorId.issuer(), trimmed, sessionTenantId);
        if (check == null && isLocalDevAutoProvisionEnabled() && !LOCAL_DEV_ISSUER.equals(actorId.issuer())) {
            check = resolveReviewerCandidate(LOCAL_DEV_ISSUER, trimmed, sessionTenantId);
        }
        if (check == null) {
            throw denyGovernance(
                    actorAuth,
                    "SESSION_ASSIGN_REVIEWER",
                    "session:" + sessionId,
                    HttpStatus.BAD_REQUEST,
                    "REVIEWER_NOT_ELIGIBLE",
                    "Reviewer target does not resolve to a registered active clinician_reviewer in the session tenant."
            );
        }
        UserEntity reviewer = check.reviewer();
        if (reviewer.getAccountStatus() != DomainEnums.AccountStatus.ACTIVE) {
            throw denyGovernance(
                    actorAuth,
                    "SESSION_ASSIGN_REVIEWER",
                    "session:" + sessionId,
                    HttpStatus.BAD_REQUEST,
                    "REVIEWER_NOT_ELIGIBLE",
                    "Reviewer target account must be ACTIVE."
            );
        }
        if (!check.activeClinicianInTenant()) {
            throw denyGovernance(
                    actorAuth,
                    "SESSION_ASSIGN_REVIEWER",
                    "session:" + sessionId,
                    HttpStatus.BAD_REQUEST,
                    "REVIEWER_NOT_ELIGIBLE",
                    "Reviewer target must hold an ACTIVE clinician_reviewer membership in the session tenant."
            );
        }
        return reviewer;
    }

    private record ReviewerEligibilityCandidate(UserEntity reviewer, boolean activeClinicianInTenant) {}

    private ReviewerEligibilityCandidate resolveReviewerCandidate(String issuer, String subject, UUID sessionTenantId) {
        return DbContextHolder.runWithContext(
                DbExecutionContext.authResolver(issuer, subject),
                () -> inIsolatedReadTx(() -> userRepository.findByOidcIssuerAndOidcSubject(issuer, subject)
                        .map(u -> new ReviewerEligibilityCandidate(
                                u,
                                membershipRepository.existsByTenant_TenantIdAndUser_UserIdAndTenantRoleAndMembershipStatus(
                                        sessionTenantId,
                                        u.getUserId(),
                                        DomainEnums.TenantRole.clinician_reviewer,
                                        DomainEnums.MembershipStatus.ACTIVE
                                )
                        ))
                        .orElse(null))
        );
    }

    @Transactional
    public UserEntity updateAccountStatus(UUID targetUserId, DomainEnums.AccountStatus nextStatus, Authentication actorAuth) {
        UserEntity actorUser = requireActiveAdminActor(actorAuth);
        if (nextStatus != DomainEnums.AccountStatus.ACTIVE) {
            lockSystemAdminsAndVerifyActor(actorUser, actorAuth, "ADMIN_USER_STATUS_" + nextStatus.name(), "user:" + targetUserId);
        }
        UserEntity target = userRepository.findById(targetUserId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("USER_NOT_FOUND", "User account not found."));

        if (nextStatus != DomainEnums.AccountStatus.ACTIVE
                && platformRoleRepository.isUserActiveWithRole(targetUserId, DomainEnums.PlatformRoleName.system_admin)
                && platformRoleRepository.countActiveUsersWithRole(DomainEnums.PlatformRoleName.system_admin) <= 1L) {
            throw denyGovernance(
                    actorAuth,
                    "ADMIN_USER_STATUS_" + nextStatus.name(),
                    "user:" + targetUserId,
                    HttpStatus.CONFLICT,
                    "LAST_ADMIN_LOCKOUT_PREVENTED",
                    "Cannot deactivate or suspend the last active system_admin."
            );
        }
        if (actorUser.getUserId().equals(targetUserId) && nextStatus != DomainEnums.AccountStatus.ACTIVE) {
            throw denyGovernance(
                    actorAuth,
                    "ADMIN_USER_STATUS_" + nextStatus.name(),
                    "user:" + targetUserId,
                    HttpStatus.CONFLICT,
                    "SELF_SUSPENSION_FORBIDDEN",
                    "Administrators cannot suspend or deactivate their own account."
            );
        }
        target.updateStatus(nextStatus);
        UserEntity saved = userRepository.save(target);
        auditService.record(actorAuth, "ADMIN_USER_STATUS_" + nextStatus.name(), "user:" + targetUserId, DomainEnums.AuditOutcome.ALLOW);
        if (nextStatus == DomainEnums.AccountStatus.SUSPENDED && sessionRevocationServiceProvider != null) {
            SessionRevocationService revocation = sessionRevocationServiceProvider.getIfAvailable();
            if (revocation != null) {
                revocation.revokeAllSessionsForUser(saved);
            }
        }
        return saved;
    }

    @Transactional
    public ApiDtos.TenantMembershipResponse grantTenantMembershipDto(
            UUID tenantId,
            UUID userId,
            DomainEnums.TenantRole tenantRole,
            Authentication actorAuth
    ) {
        TenantMembershipEntity m = grantTenantMembership(tenantId, userId, tenantRole, actorAuth);
        return new ApiDtos.TenantMembershipResponse(
                m.getMembershipId(),
                m.getTenant().getTenantId(),
                m.getTenant().getTenantSlug(),
                m.getUser().getUserId(),
                m.getTenantRole(),
                m.getMembershipStatus(),
                m.getCreatedAt()
        );
    }

    @Transactional
    public TenantMembershipEntity grantTenantMembership(
            UUID tenantId,
            UUID userId,
            DomainEnums.TenantRole tenantRole,
            Authentication actorAuth
    ) {
        UserEntity actorUser = requireActiveAdminActor(actorAuth);
        if (actorUser.getUserId().equals(userId)) {
            throw denyGovernance(
                    actorAuth,
                    "ADMIN_TENANT_ROLE_GRANT",
                    "tenant:" + tenantId + ":user:" + userId + ":" + tenantRole.name(),
                    HttpStatus.FORBIDDEN,
                    "SELF_ROLE_GRANT_FORBIDDEN",
                    "Administrators cannot grant additional roles to their own account."
            );
        }
        TenantEntity tenant = tenantRepository.findById(tenantId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("TENANT_NOT_FOUND", "Tenant not found."));
        if (tenant.getTenantStatus() != DomainEnums.TenantStatus.ACTIVE) {
            throw new ApiExceptions.ConflictException("TENANT_SUSPENDED", "Cannot modify memberships on a suspended tenant.");
        }
        UserEntity targetUser = userRepository.findById(userId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("USER_NOT_FOUND", "User account not found."));

        TenantMembershipEntity membership = membershipRepository
                .findByTenant_TenantIdAndUser_UserIdAndTenantRole(tenantId, userId, tenantRole)
                .map(existing -> {
                    existing.setMembershipStatus(DomainEnums.MembershipStatus.ACTIVE);
                    return membershipRepository.save(existing);
                })
                .orElseGet(() -> membershipRepository.save(new TenantMembershipEntity(tenant, targetUser, tenantRole)));

        auditService.record(
                actorAuth,
                "ADMIN_TENANT_ROLE_GRANT",
                "tenant:" + tenantId + ":user:" + userId + ":" + tenantRole.name(),
                DomainEnums.AuditOutcome.ALLOW
        );
        return membership;
    }

    @Transactional
    public void revokeTenantMembership(
            UUID tenantId,
            UUID userId,
            DomainEnums.TenantRole tenantRole,
            Authentication actorAuth
    ) {
        requireActiveAdminActor(actorAuth);
        TenantMembershipEntity membership = membershipRepository
                .findByTenant_TenantIdAndUser_UserIdAndTenantRole(tenantId, userId, tenantRole)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("MEMBERSHIP_NOT_FOUND", "Tenant membership not found."));
        membershipRepository.delete(membership);
        auditService.record(
                actorAuth,
                "ADMIN_TENANT_ROLE_REVOKE",
                "tenant:" + tenantId + ":user:" + userId + ":" + tenantRole.name(),
                DomainEnums.AuditOutcome.ALLOW
        );
    }

    @Transactional
    public PlatformRoleEntity grantPlatformRole(
            UUID userId,
            DomainEnums.PlatformRoleName roleName,
            Authentication actorAuth
    ) {
        UserEntity actorUser = requireActiveAdminActor(actorAuth);
        if (actorUser.getUserId().equals(userId)) {
            throw denyGovernance(
                    actorAuth,
                    "ADMIN_PLATFORM_ROLE_GRANT",
                    "user:" + userId + ":" + roleName.name(),
                    HttpStatus.FORBIDDEN,
                    "SELF_PROMOTION_FORBIDDEN",
                    "Administrators cannot grant platform roles to their own account."
            );
        }
        UserEntity targetUser = userRepository.findById(userId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("USER_NOT_FOUND", "User account not found."));
        if (targetUser.getAccountStatus() != DomainEnums.AccountStatus.ACTIVE) {
            throw denyGovernance(
                    actorAuth,
                    "ADMIN_PLATFORM_ROLE_GRANT",
                    "user:" + userId + ":" + roleName.name(),
                    HttpStatus.CONFLICT,
                    "USER_NOT_ACTIVE",
                    "Platform administrator privileges require an ACTIVE account."
            );
        }
        PlatformRoleEntity saved = platformRoleRepository.findByUser_UserIdAndRoleName(userId, roleName)
                .orElseGet(() -> platformRoleRepository.save(new PlatformRoleEntity(targetUser, roleName)));
        auditService.record(actorAuth, "ADMIN_PLATFORM_ROLE_GRANT", "user:" + userId + ":" + roleName.name(), DomainEnums.AuditOutcome.ALLOW);
        return saved;
    }

    @Transactional
    public ApiDtos.UserAccountDetailResponse grantPlatformRoleDto(
            UUID userId,
            DomainEnums.PlatformRoleName roleName,
            Authentication actorAuth
    ) {
        PlatformRoleEntity saved = grantPlatformRole(userId, roleName, actorAuth);
        return toUserDetailDto(saved.getUser());
    }

    @Transactional
    public void revokePlatformRole(
            UUID userId,
            DomainEnums.PlatformRoleName roleName,
            Authentication actorAuth
    ) {
        UserEntity actorUser = requireActiveAdminActor(actorAuth);
        if (actorUser.getUserId().equals(userId)) {
            throw denyGovernance(
                    actorAuth,
                    "ADMIN_PLATFORM_ROLE_REVOKE",
                    "user:" + userId + ":" + roleName.name(),
                    HttpStatus.FORBIDDEN,
                    "SELF_ROLE_REVOKE_FORBIDDEN",
                    "Administrators cannot revoke their own system_admin role."
            );
        }
        if (roleName == DomainEnums.PlatformRoleName.system_admin) {
            lockSystemAdminsAndVerifyActor(actorUser, actorAuth, "ADMIN_PLATFORM_ROLE_REVOKE", "user:" + userId + ":" + roleName.name());
        }
        PlatformRoleEntity existing = platformRoleRepository.findByUser_UserIdAndRoleName(userId, roleName)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("PLATFORM_ROLE_NOT_FOUND", "Platform role grant not found."));
        if (roleName == DomainEnums.PlatformRoleName.system_admin
                && platformRoleRepository.isUserActiveWithRole(userId, DomainEnums.PlatformRoleName.system_admin)
                && platformRoleRepository.countActiveUsersWithRole(DomainEnums.PlatformRoleName.system_admin) <= 1L) {
            throw denyGovernance(
                    actorAuth,
                    "ADMIN_PLATFORM_ROLE_REVOKE",
                    "user:" + userId + ":" + roleName.name(),
                    HttpStatus.CONFLICT,
                    "LAST_ADMIN_LOCKOUT_PREVENTED",
                    "Cannot remove the last active system_admin."
            );
        }
        platformRoleRepository.delete(existing);
        auditService.record(actorAuth, "ADMIN_PLATFORM_ROLE_REVOKE", "user:" + userId + ":" + roleName.name(), DomainEnums.AuditOutcome.ALLOW);
    }

    @Transactional
    public ApiDtos.UserAccountDetailResponse revokePlatformRoleDto(
            UUID userId,
            DomainEnums.PlatformRoleName roleName,
            Authentication actorAuth
    ) {
        revokePlatformRole(userId, roleName, actorAuth);
        UserEntity targetUser = userRepository.findById(userId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("USER_NOT_FOUND", "User account not found."));
        return toUserDetailDto(targetUser);
    }

    public ApiDtos.PatientUserLinkResponse linkPatientPortalUserDto(UUID patientId, UUID userId, Authentication actorAuth) {
        PatientUserLinkEntity link = linkPatientPortalUser(patientId, userId, actorAuth);
        return new ApiDtos.PatientUserLinkResponse(
                link.getLinkId(),
                link.getPatient().getPatientId(),
                link.getUser().getUserId(),
                link.getLinkStatus(),
                link.getCreatedAt()
        );
    }

    public TenantEntity resolveActiveTenantForPatientWrite(Authentication actorAuth, UUID requestedTenantId) {
        return resolveActiveTenantForWrite(
                actorAuth,
                requestedTenantId,
                true,
                "PATIENT_CREATE",
                true,
                "Actor must hold an ACTIVE researcher_analyst membership in the requested tenant or system_admin."
        );
    }

    /**
     * Resolves and authorizes the target tenant in a read-only transaction before yielding the
     * JDBC connection so any deferred DENY audit executes non-overlapping under pool size 1.
     */
    private TenantEntity resolveActiveTenantForWrite(
            Authentication actorAuth,
            UUID requestedTenantId,
            boolean fallbackToContextTenant,
            String auditAction,
            boolean allowSystemAdmin,
            String membershipDeniedMessage
    ) {
        try {
            return inReadTx(() -> {
                UUID effectiveRequested = requestedTenantId;
                if (effectiveRequested == null && fallbackToContextTenant) {
                    DbExecutionContext ctx = DbContextHolder.get();
                    if (ctx != null && ctx.tenantId() != null) {
                        try {
                            effectiveRequested = UUID.fromString(ctx.tenantId());
                        } catch (IllegalArgumentException ignored) {
                        }
                    }
                }
                TenantEntity tenant = (effectiveRequested == null)
                        ? tenantRepository.findByTenantSlug(DEFAULT_RESEARCH_TENANT_SLUG)
                                .orElseThrow(() -> new DeferredDenyAuditException(
                                        auditAction,
                                        "tenant:" + DEFAULT_RESEARCH_TENANT_ID,
                                        HttpStatus.FORBIDDEN,
                                        "TENANT_MEMBERSHIP_REQUIRED",
                                        membershipDeniedMessage
                                ))
                        : tenantRepository.findById(effectiveRequested)
                                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("TENANT_NOT_FOUND", "Requested tenant not found."));
                if (tenant.getTenantStatus() != DomainEnums.TenantStatus.ACTIVE) {
                    throw new DeferredDenyAuditException(
                            auditAction,
                            "tenant:" + tenant.getTenantId(),
                            HttpStatus.CONFLICT,
                            "TENANT_SUSPENDED",
                            "Target tenant is suspended."
                    );
                }
                ResolvedActorIdentity actorId = extractIdentity(actorAuth);
                UserEntity actor = userRepository.findByOidcIssuerAndOidcSubject(actorId.issuer(), actorId.subject())
                        .orElseThrow(() -> new ApiExceptions.InvalidRequestException("USER_NOT_FOUND", "Actor user record not found."));
                boolean isAdmin = allowSystemAdmin
                        && platformRoleRepository.existsByUser_UserIdAndRoleName(actor.getUserId(), DomainEnums.PlatformRoleName.system_admin);
                boolean isResearcher = membershipRepository.existsByTenant_TenantIdAndUser_UserIdAndTenantRoleAndMembershipStatus(
                        tenant.getTenantId(), actor.getUserId(), DomainEnums.TenantRole.researcher_analyst, DomainEnums.MembershipStatus.ACTIVE);
                if (!isAdmin && !isResearcher) {
                    throw new DeferredDenyAuditException(
                            auditAction,
                            "tenant:" + tenant.getTenantId(),
                            HttpStatus.FORBIDDEN,
                            "TENANT_MEMBERSHIP_REQUIRED",
                            membershipDeniedMessage
                    );
                }
                return tenant;
            });
        } catch (DeferredDenyAuditException ex) {
            throw denyGovernance(actorAuth, ex.action(), ex.resource(), ex.status(), ex.code(), ex.getMessage());
        }
    }

    @Transactional
    public List<ApiDtos.AdminPatientUserLinkDetailResponse> listPatientLinksForAdmin(UUID patientId, Authentication actorAuth) {
        requireActiveAdminActor(actorAuth);
        patientRepository.findById(patientId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("PATIENT_NOT_FOUND", "Patient record not found."));
        List<ApiDtos.AdminPatientUserLinkDetailResponse> result = patientUserLinkRepository
                .findAllByPatient_PatientIdOrderByCreatedAtDesc(patientId)
                .stream()
                .map(IdentityLifecycleService::toAdminLinkDetailDto)
                .toList();
        auditService.record(actorAuth, "ADMIN_PATIENT_USER_LINKS_READ", "patient:" + patientId, DomainEnums.AuditOutcome.ALLOW);
        return result;
    }

    @Transactional
    public List<ApiDtos.AdminPatientUserLinkDetailResponse> listAllPatientLinksForAdmin(Authentication actorAuth) {
        requireActiveAdminActor(actorAuth);
        List<ApiDtos.AdminPatientUserLinkDetailResponse> result = patientUserLinkRepository
                .findAllByOrderByCreatedAtDesc()
                .stream()
                .map(IdentityLifecycleService::toAdminLinkDetailDto)
                .toList();
        auditService.record(actorAuth, "ADMIN_PATIENT_USER_LINKS_READ", "system:patient_user_links", DomainEnums.AuditOutcome.ALLOW);
        return result;
    }

    @Transactional
    public void revokePatientPortalUser(UUID patientId, UUID userId, Authentication actorAuth) {
        requireActiveAdminActor(actorAuth);
        patientRepository.findById(patientId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("PATIENT_NOT_FOUND", "Patient record not found."));
        PatientUserLinkEntity link = patientUserLinkRepository.findByPatient_PatientIdAndUser_UserId(patientId, userId)
                .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("PATIENT_USER_LINK_NOT_FOUND", "Patient-user portal link not found."));
        if (link.getLinkStatus() != DomainEnums.LinkStatus.REVOKED) {
            link.setLinkStatus(DomainEnums.LinkStatus.REVOKED);
            patientUserLinkRepository.saveAndFlush(link);
        }
        auditService.record(actorAuth, "ADMIN_PATIENT_USER_REVOKE", "patient:" + patientId + ":user:" + userId, DomainEnums.AuditOutcome.ALLOW);
    }

    private static ApiDtos.AdminPatientUserLinkDetailResponse toAdminLinkDetailDto(PatientUserLinkEntity l) {
        return new ApiDtos.AdminPatientUserLinkDetailResponse(
                l.getLinkId(),
                l.getPatient().getPatientId(),
                l.getPatient().getPatientPseudonym(),
                l.getPatient().getCohortOrigin(),
                l.getUser().getUserId(),
                l.getUser().getOidcIssuer(),
                l.getUser().getOidcSubject(),
                l.getUser().getDisplayName(),
                l.getLinkStatus(),
                l.getCreatedAt(),
                l.getUpdatedAt()
        );
    }

    public PatientUserLinkEntity linkPatientPortalUser(UUID patientId, UUID userId, Authentication actorAuth) {
        try {
            return inWriteTx(() -> {
                verifyActiveAdminActorInTx(actorAuth);
                PatientEntity patient = patientRepository.findById(patientId)
                        .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("PATIENT_NOT_FOUND", "Patient record not found."));
                if (patient.getCohortOrigin() == DomainEnums.CohortOrigin.SYNTHETIC_SIM
                        || (patient.getPatientPseudonym() != null && patient.getPatientPseudonym().startsWith("ADV_SIM_"))) {
                    throw new DeferredDenyAuditException(
                            "ADMIN_PATIENT_USER_LINK",
                            "patient:" + patientId + ":user:" + userId,
                            HttpStatus.BAD_REQUEST,
                            "SYNTHETIC_PATIENT_PORTAL_FORBIDDEN",
                            "Synthetic simulator patients (ADV_SIM_*) cannot be linked to patient portal accounts."
                    );
                }
                UserEntity user = userRepository.findById(userId)
                        .orElseThrow(() -> new ApiExceptions.ResourceNotFoundException("USER_NOT_FOUND", "User account not found."));
                if (user.getAccountStatus() != DomainEnums.AccountStatus.ACTIVE) {
                    throw new DeferredDenyAuditException(
                            "ADMIN_PATIENT_USER_LINK",
                            "patient:" + patientId + ":user:" + userId,
                            HttpStatus.CONFLICT,
                            "USER_NOT_ACTIVE",
                            "Target patient portal account must be ACTIVE."
                    );
                }
                TenantEntity tenant = tenantPatientLinkRepository.findByPatient_PatientId(patientId)
                        .map(TenantPatientLinkEntity::getTenant)
                        .orElseGet(() -> patient.getTenantId() != null
                                ? tenantRepository.findById(patient.getTenantId()).orElseGet(this::getDefaultResearchTenant)
                                : getDefaultResearchTenant());
                if (tenant.getTenantStatus() != DomainEnums.TenantStatus.ACTIVE) {
                    throw new DeferredDenyAuditException(
                            "ADMIN_PATIENT_USER_LINK",
                            "patient:" + patientId + ":user:" + userId,
                            HttpStatus.CONFLICT,
                            "TENANT_SUSPENDED",
                            "Target patient's tenant is suspended."
                    );
                }
                UUID tenantId = tenant.getTenantId();
                if (!membershipRepository.existsByTenant_TenantIdAndUser_UserIdAndTenantRoleAndMembershipStatus(
                        tenantId, userId, DomainEnums.TenantRole.patient, DomainEnums.MembershipStatus.ACTIVE)) {
                    throw new DeferredDenyAuditException(
                            "ADMIN_PATIENT_USER_LINK",
                            "patient:" + patientId + ":user:" + userId,
                            HttpStatus.BAD_REQUEST,
                            "PATIENT_ROLE_MEMBERSHIP_REQUIRED",
                            "Target user must hold an ACTIVE patient role membership in the patient's tenant."
                    );
                }
                Optional<PatientUserLinkEntity> activeForPatient =
                        patientUserLinkRepository.findByPatient_PatientIdAndLinkStatus(patientId, DomainEnums.LinkStatus.ACTIVE);
                if (activeForPatient.isPresent() && !activeForPatient.get().getUser().getUserId().equals(userId)) {
                    throw new DeferredDenyAuditException(
                            "ADMIN_PATIENT_USER_LINK",
                            "patient:" + patientId + ":user:" + userId,
                            HttpStatus.CONFLICT,
                            "PATIENT_ALREADY_LINKED",
                            "Patient already has an ACTIVE portal user link; revoke the existing link first."
                    );
                }
                Optional<PatientUserLinkEntity> activeForUser =
                        patientUserLinkRepository.findByUser_UserIdAndLinkStatus(userId, DomainEnums.LinkStatus.ACTIVE);
                if (activeForUser.isPresent() && !activeForUser.get().getPatient().getPatientId().equals(patientId)) {
                    throw new DeferredDenyAuditException(
                            "ADMIN_PATIENT_USER_LINK",
                            "patient:" + patientId + ":user:" + userId,
                            HttpStatus.CONFLICT,
                            "USER_ALREADY_LINKED_TO_PATIENT",
                            "Target portal account already has an ACTIVE link to another patient record."
                    );
                }
                PatientUserLinkEntity link;
                try {
                    link = patientUserLinkRepository.findByPatient_PatientIdAndUser_UserId(patientId, userId)
                            .map(existing -> {
                                existing.setLinkStatus(DomainEnums.LinkStatus.ACTIVE);
                                return patientUserLinkRepository.saveAndFlush(existing);
                            })
                            .orElseGet(() -> patientUserLinkRepository.saveAndFlush(new PatientUserLinkEntity(patient, user)));
                } catch (DataIntegrityViolationException ex) {
                    if (isUniqueConstraintViolation(ex)) {
                        throw new DeferredDenyAuditException(
                                "ADMIN_PATIENT_USER_LINK",
                                "patient:" + patientId + ":user:" + userId,
                                HttpStatus.CONFLICT,
                                "PATIENT_PORTAL_LINK_CONFLICT",
                                "Active 1:1 patient-user link invariant prevented this link."
                        );
                    }
                    throw new DeferredDenyAuditException(
                            "ADMIN_PATIENT_USER_LINK",
                            "patient:" + patientId + ":user:" + userId,
                            HttpStatus.BAD_REQUEST,
                            "PATIENT_PORTAL_LINK_REJECTED",
                            "Patient portal link rejected by database invariant."
                    );
                }
                auditService.record(actorAuth, "ADMIN_PATIENT_USER_LINK", "patient:" + patientId + ":user:" + userId, DomainEnums.AuditOutcome.ALLOW);
                return link;
            });
        } catch (DeferredDenyAuditException ex) {
            throw denyGovernance(actorAuth, ex.action(), ex.resource(), ex.status(), ex.code(), ex.getMessage());
        }
    }

    private void verifyActiveAdminActorInTx(Authentication actorAuth) {
        if (actorAuth == null || !actorAuth.isAuthenticated()) {
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.UNAUTHORIZED,
                    "UNAUTHENTICATED",
                    "Authenticated system_admin required."
            );
        }
        ResolvedActorIdentity actorId = extractIdentity(actorAuth);
        UserEntity actor = userRepository.findByOidcIssuerAndOidcSubject(actorId.issuer(), actorId.subject())
                .orElseThrow(() -> new DeferredDenyAuditException(
                        "ADMIN_GOVERNANCE_ACCESS",
                        "system:admin",
                        HttpStatus.FORBIDDEN,
                        "ADMIN_ACCOUNT_NOT_FOUND",
                        "Administrator user record not found."
                ));
        if (actor.getAccountStatus() != DomainEnums.AccountStatus.ACTIVE) {
            throw new DeferredDenyAuditException(
                    "ADMIN_GOVERNANCE_ACCESS",
                    "system:admin",
                    HttpStatus.FORBIDDEN,
                    "ADMIN_ACCOUNT_NOT_ACTIVE",
                    "Administrator account must be ACTIVE."
            );
        }
        if (!platformRoleRepository.existsByUser_UserIdAndRoleName(actor.getUserId(), DomainEnums.PlatformRoleName.system_admin)) {
            throw new DeferredDenyAuditException(
                    "ADMIN_GOVERNANCE_ACCESS",
                    "system:admin",
                    HttpStatus.FORBIDDEN,
                    "ADMIN_ROLE_REQUIRED",
                    "Active platform system_admin privilege required."
            );
        }
    }

    @Transactional(readOnly = true)
    public UserEntity requireActiveAdminActor(Authentication actorAuth) {
        if (actorAuth == null || !actorAuth.isAuthenticated()) {
            throw new ApiExceptions.ApiProblemException(
                    HttpStatus.UNAUTHORIZED,
                    "UNAUTHENTICATED",
                    "Authenticated system_admin required."
            );
        }
        ResolvedActorIdentity actorId = extractIdentity(actorAuth);
        UserEntity actor = userRepository.findByOidcIssuerAndOidcSubject(actorId.issuer(), actorId.subject())
                .orElseThrow(() -> denyGovernance(
                        actorAuth,
                        "ADMIN_GOVERNANCE_ACCESS",
                        "system:admin",
                        HttpStatus.FORBIDDEN,
                        "ADMIN_ACCOUNT_NOT_FOUND",
                        "Administrator user record not found."
                ));
        if (actor.getAccountStatus() != DomainEnums.AccountStatus.ACTIVE) {
            throw denyGovernance(
                    actorAuth,
                    "ADMIN_GOVERNANCE_ACCESS",
                    "system:admin",
                    HttpStatus.FORBIDDEN,
                    "ADMIN_ACCOUNT_NOT_ACTIVE",
                    "Administrator account must be ACTIVE."
            );
        }
        if (!platformRoleRepository.existsByUser_UserIdAndRoleName(actor.getUserId(), DomainEnums.PlatformRoleName.system_admin)) {
            throw denyGovernance(
                    actorAuth,
                    "ADMIN_GOVERNANCE_ACCESS",
                    "system:admin",
                    HttpStatus.FORBIDDEN,
                    "ADMIN_ROLE_REQUIRED",
                    "Active platform system_admin privilege required."
            );
        }
        return actor;
    }

    private void lockSystemAdminsAndVerifyActor(
            UserEntity actorUser,
            Authentication actorAuth,
            String action,
            String resource
    ) {
        platformRoleRepository.findAllByRoleNameForUpdate(DomainEnums.PlatformRoleName.system_admin);
        if (!platformRoleRepository.isUserActiveWithRole(actorUser.getUserId(), DomainEnums.PlatformRoleName.system_admin)) {
            throw denyGovernance(
                    actorAuth,
                    action,
                    resource,
                    HttpStatus.FORBIDDEN,
                    "ADMIN_ROLE_REQUIRED",
                    "Active platform system_admin privilege required."
            );
        }
    }

    private ApiExceptions.ApiProblemException denyGovernance(
            Authentication auth,
            String action,
            String resource,
            HttpStatus status,
            String code,
            String message
    ) {
        auditService.recordIndependent(auth, action, resource, DomainEnums.AuditOutcome.DENY);
        return new ApiExceptions.ApiProblemException(status, code, message);
    }

    private static final class DeferredDenyAuditException extends RuntimeException {
        private final String action;
        private final String resource;
        private final HttpStatus status;
        private final String code;

        private DeferredDenyAuditException(String action, String resource, HttpStatus status, String code, String message) {
            super(message);
            this.action = action;
            this.resource = resource;
            this.status = status;
            this.code = code;
        }

        private String action() { return action; }
        private String resource() { return resource; }
        private HttpStatus status() { return status; }
        private String code() { return code; }
    }
}
