package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.domain.UserEntity;
import com.somnisense.advanced.repository.AuditLogRepository;
import com.somnisense.advanced.repository.PatientRepository;
import com.somnisense.advanced.repository.PatientUserLinkRepository;
import com.somnisense.advanced.repository.PlatformRoleRepository;
import com.somnisense.advanced.repository.SessionOwnerUserMapRepository;
import com.somnisense.advanced.repository.SessionTenantMapRepository;
import com.somnisense.advanced.repository.TenantMembershipRepository;
import com.somnisense.advanced.repository.TenantPatientLinkRepository;
import com.somnisense.advanced.repository.TenantRepository;
import com.somnisense.advanced.repository.UserRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.security.LocalJwtService;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class M3AIdentityTenantLifecycleIntegrationTest {

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("test_admin_pwd_123");

    @BeforeAll
    static void startPostgresWithSplitRoles() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'test_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'test_app_pwd'");
            st.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            st.execute("REVOKE ALL ON DATABASE somnisense_advanced FROM PUBLIC");
            st.execute("ALTER DATABASE somnisense_advanced OWNER TO somnisense_migrator");
            st.execute("ALTER SCHEMA public OWNER TO somnisense_migrator");
            st.execute("GRANT CONNECT ON DATABASE somnisense_advanced TO somnisense_migrator, somnisense_app");
            st.execute("GRANT USAGE, CREATE ON SCHEMA public TO somnisense_migrator");
            st.execute("GRANT USAGE ON SCHEMA public TO somnisense_app");
        }
    }

    @AfterAll
    static void stopPostgres() {
        postgres.stop();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry reg) {
        reg.add("spring.datasource.url", postgres::getJdbcUrl);
        reg.add("spring.flyway.enabled", () -> true);
        reg.add("spring.datasource.username", () -> "somnisense_app");
        reg.add("spring.datasource.password", () -> "test_app_pwd");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "test_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "integration-test-only-hmac-key-0123456789abcdef");
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired LocalJwtService localJwtService;
    @Autowired UserRepository userRepository;
    @Autowired TenantRepository tenantRepository;
    @Autowired PlatformRoleRepository platformRoleRepository;
    @Autowired TenantMembershipRepository membershipRepository;
    @Autowired SessionTenantMapRepository sessionTenantMapRepository;
    @Autowired SessionOwnerUserMapRepository sessionOwnerUserMapRepository;
    @Autowired TenantPatientLinkRepository tenantPatientLinkRepository;
    @Autowired PatientUserLinkRepository patientUserLinkRepository;
    @Autowired PatientRepository patientRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired AuditService auditService;
    @Autowired AppProperties appProperties;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    private String mintToken(String subject, String... roles) throws Exception {
        StringBuilder rolesJson = new StringBuilder("[");
        for (int i = 0; i < roles.length; i++) {
            if (i > 0) rolesJson.append(',');
            rolesJson.append('"').append(roles[i]).append('"');
        }
        rolesJson.append(']');
        String body = "{\"subject\":\"" + subject + "\",\"roles\":" + rolesJson + "}";
        MvcResult res = mockMvc.perform(post("/dev-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asString();
    }

    @Test
    void v10SchemaPrivilegesAndConstraintsAreEnforced() throws Exception {
        try (Connection appConn = DriverManager.getConnection(postgres.getJdbcUrl(), "somnisense_app", "test_app_pwd");
             Statement st = appConn.createStatement()) {
            // 1. model_versions INSERT/UPDATE revoked in V10
            assertSqlDenied(st, "INSERT INTO model_versions (model_tag,architecture,calibration_kind,bundle_sha256,manifest_uri) VALUES ('x','a','none',repeat('a',64),'x')");
            assertSqlDenied(st, "UPDATE model_versions SET active_for_research = false");
            // 2. stream_assets & signal_quality_assessments UPDATE revoked in V10
            assertSqlDenied(st, "UPDATE stream_assets SET storage_uri = 'tampered'");
            assertSqlDenied(st, "UPDATE signal_quality_assessments SET qc_schema_version = 'tampered'");
            // 3. predicted_event_intervals UPDATE/DELETE revoked in V10
            assertSqlDenied(st, "UPDATE predicted_event_intervals SET mean_prob = 0.5");
            assertSqlDenied(st, "DELETE FROM predicted_event_intervals");
        }

        // Default research tenant seeded deterministically
        mockMvc.perform(get("/api/v1/admin/tenants")
                        .header("Authorization", "Bearer " + mintToken("m3a_priv_admin", "system_admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].tenantSlug").value(IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_SLUG));
    }

    private <T> T inAdminRlsContext(java.util.function.Supplier<T> action) {
        return DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        null,
                        "m3a-rls-verifier",
                        java.util.Set.of("ROLE_system_admin"),
                        null,
                        null
                ),
                () -> new org.springframework.transaction.support.TransactionTemplate(txManager)
                        .execute(s -> action.get())
        );
    }

    private UserEntity findLocalDevUser(String subject) {
        return inAdminRlsContext(() -> userRepository.findByOidcIssuerAndOidcSubject(
                IdentityLifecycleService.LOCAL_DEV_ISSUER, subject).orElseThrow());
    }

    @Test
    void lifecycleFilterLocalJitMultiRoleAndGovernanceRulesWorkEndToEnd() throws Exception {
        String adminJwt = mintToken("m3a_sole_admin", "system_admin");
        String dualJwt = mintToken("m3a_dual_user", "researcher_analyst", "clinician_reviewer");
        String resJwt = mintToken("m3a_res_1", "researcher_analyst");

        UserEntity adminUser = findLocalDevUser("m3a_sole_admin");
        UserEntity dualUser = findLocalDevUser("m3a_dual_user");

        // Dual roles within same tenant preserved via UNIQUE(tenant_id, user_id, tenant_role)
        var dualMemberships = inAdminRlsContext(
                () -> membershipRepository.findAllByUser_UserIdOrderByCreatedAtAsc(dualUser.getUserId()));
        assertThat(dualMemberships).extracting(m -> m.getTenantRole().name())
                .containsExactlyInAnyOrder("researcher_analyst", "clinician_reviewer");

        // Pre-create a PENDING_ACTIVATION user cleanly and verify fail-closed AccountLifecycleFilter
        UserEntity pendingUser = inAdminRlsContext(() -> userRepository.save(new UserEntity(
                IdentityLifecycleService.LOCAL_DEV_ISSUER, "m3a_pending_user", "Pending User", DomainEnums.AccountStatus.PENDING_ACTIVATION)));
        String pendingJwt = localJwtService.mintToken("m3a_pending_user", List.of("researcher_analyst"), 600);

        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + pendingJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountStatus").value("PENDING_ACTIVATION"));
        mockMvc.perform(get("/api/v1/models").header("Authorization", "Bearer " + pendingJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_PENDING_ACTIVATION"));
        mockMvc.perform(put("/api/v1/sessions/" + UUID.randomUUID() + "/streams/SPO2_1HZ_CSV")
                        .header("Authorization", "Bearer " + pendingJwt)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(new byte[]{1, 2, 3}))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_PENDING_ACTIVATION"));

        // Re-minting /dev-auth/token must preserve explicit PENDING_ACTIVATION status
        String pendingRemint = mintToken("m3a_pending_user", "researcher_analyst");
        mockMvc.perform(get("/api/v1/models").header("Authorization", "Bearer " + pendingRemint))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_PENDING_ACTIVATION"));

        // Unauthorized researcher cannot call admin governance endpoints
        mockMvc.perform(patch("/api/v1/admin/users/" + pendingUser.getUserId() + "/status")
                        .header("Authorization", "Bearer " + resJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"ACTIVE\"}"))
                .andExpect(status().isForbidden());

        // Authorized admin activates pending user -> succeeds
        mockMvc.perform(patch("/api/v1/admin/users/" + pendingUser.getUserId() + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"ACTIVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountStatus").value("ACTIVE"));
        mockMvc.perform(get("/api/v1/models").header("Authorization", "Bearer " + pendingJwt))
                .andExpect(status().isOk());

        // Authorized admin suspends user -> denied everywhere including /auth/me
        mockMvc.perform(patch("/api/v1/admin/users/" + pendingUser.getUserId() + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"SUSPENDED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountStatus").value("SUSPENDED"));
        mockMvc.perform(get("/api/v1/models").header("Authorization", "Bearer " + pendingJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_SUSPENDED"));
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + pendingJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_SUSPENDED"));

        // Ensure only m3a_sole_admin is active admin initially (suspend any admin from earlier tests in same context)
        for (UserEntity u : inAdminRlsContext(() -> userRepository.findAllByOrderByCreatedAtDesc())) {
            if (!u.getUserId().equals(adminUser.getUserId())
                    && u.getAccountStatus() == DomainEnums.AccountStatus.ACTIVE
                    && u.getOidcSubject().contains("admin")) {
                mockMvc.perform(patch("/api/v1/admin/users/" + u.getUserId() + "/status")
                                .header("Authorization", "Bearer " + adminJwt)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"accountStatus\":\"SUSPENDED\"}"))
                        .andExpect(status().isOk());
            }
        }

        // Now adminUser is the sole ACTIVE system_admin -> suspending or deactivating sole admin is prevented
        mockMvc.perform(patch("/api/v1/admin/users/" + adminUser.getUserId() + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"PENDING_ACTIVATION\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LAST_ADMIN_LOCKOUT_PREVENTED"));

        // Self-promotion rejected
        mockMvc.perform(put("/api/v1/admin/users/" + adminUser.getUserId() + "/platform-roles/system_admin")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("SELF_PROMOTION_FORBIDDEN"));

        // Grant second admin, verify SELF_SUSPENSION_FORBIDDEN (when 2 admins exist), then revoke second admin cleanly
        String admin2Jwt = mintToken("m3a_second_admin", "researcher_analyst");
        UserEntity admin2 = findLocalDevUser("m3a_second_admin");
        mockMvc.perform(put("/api/v1/admin/users/" + admin2.getUserId() + "/platform-roles/system_admin")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.platformRoles[0]").value("system_admin"));
        mockMvc.perform(patch("/api/v1/admin/users/" + adminUser.getUserId() + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"SUSPENDED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("SELF_SUSPENSION_FORBIDDEN"));
        mockMvc.perform(delete("/api/v1/admin/users/" + admin2.getUserId() + "/platform-roles/system_admin")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk());

        // Audit logs recorded lifecycle governance actions
        assertThat(inAdminRlsContext(() -> auditLogRepository.findAll()).stream()
                .anyMatch(a -> "ADMIN_USER_STATUS_ACTIVE".equals(a.getActionType()))).isTrue();
    }

    @Test
    void localJwtAuthorityRevocationAppliesToConcurrentSubsequentRequests() throws Exception {
        String jwt = mintToken("m3a_immediate_revoke", "system_admin");
        UserEntity user = findLocalDevUser("m3a_immediate_revoke");
        inAdminRlsContext(() -> {
            var role = platformRoleRepository.findByUser_UserIdAndRoleName(
                    user.getUserId(), DomainEnums.PlatformRoleName.system_admin).orElseThrow();
            platformRoleRepository.delete(role);
            platformRoleRepository.flush();
            return null;
        });

        int requestCount = 8;
        var executor = Executors.newFixedThreadPool(requestCount);
        var start = new CountDownLatch(1);
        try {
            List<Future<Integer>> responses = new java.util.ArrayList<>();
            for (int i = 0; i < requestCount; i++) {
                responses.add(executor.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("request wave did not start");
                    return mockMvc.perform(get("/api/v1/admin/tenants").header("Authorization", "Bearer " + jwt))
                            .andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            for (Future<Integer> response : responses) {
                assertThat(response.get(20, TimeUnit.SECONDS)).isEqualTo(403);
            }
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void tenantSessionMappingPseudonymConflictReviewerValidationAndSyntheticPatientGuardWork() throws Exception {
        String adminJwt = mintToken("m3a_sess_admin", "system_admin");
        String resAJwt = mintToken("m3a_sess_res_a", "researcher_analyst");
        String resBJwt = mintToken("m3a_sess_res_b", "researcher_analyst");
        String cliAJwt = mintToken("m3a_cli_a", "clinician_reviewer");
        String cliBJwt = mintToken("m3a_cli_b", "clinician_reviewer");
        String portalPatientJwt = mintToken("m3a_portal_patient", "patient");

        UserEntity resB = findLocalDevUser("m3a_sess_res_b");
        UserEntity cliB = findLocalDevUser("m3a_cli_b");
        UserEntity portalUser = findLocalDevUser("m3a_portal_patient");

        // Create second tenant B and grant resB & cliB memberships in tenant B
        MvcResult tenantRes = mockMvc.perform(post("/api/v1/admin/tenants")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantSlug\":\"tenant_bravo\",\"displayName\":\"Tenant Bravo\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String tenantBId = objectMapper.readTree(tenantRes.getResponse().getContentAsString()).get("tenantId").asText();

        mockMvc.perform(put("/api/v1/admin/tenants/" + tenantBId + "/memberships")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"" + resB.getUserId() + "\",\"tenantRole\":\"researcher_analyst\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/v1/admin/tenants/" + tenantBId + "/memberships")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"" + cliB.getUserId() + "\",\"tenantRole\":\"clinician_reviewer\"}"))
                .andExpect(status().isOk());

        // Create synthetic session in default tenant + real cohort session in default tenant
        MvcResult synRes = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + resAJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_SIM_9901","cohortOrigin":"SYNTHETIC_SIM",
                                "syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":60}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode synJson = objectMapper.readTree(synRes.getResponse().getContentAsString());
        UUID synSessionId = UUID.fromString(synJson.get("sessionId").asText());
        UUID synPatientId = UUID.fromString(synJson.get("patientId").asText());

        // Verify additive mapping tables populated cleanly
        assertThat(inAdminRlsContext(() -> sessionTenantMapRepository.findById(synSessionId))).isPresent();
        assertThat(inAdminRlsContext(() -> sessionOwnerUserMapRepository.findById(synSessionId))).isPresent();
        assertThat(inAdminRlsContext(() -> tenantPatientLinkRepository.findByPatient_PatientId(synPatientId))).isPresent();

        // Cross-tenant pseudonym collision returns 409 PATIENT_PSEUDONYM_UNAVAILABLE (not 500)
        mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + resBJwt)
                        .header("X-Tenant-ID", tenantBId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_SIM_9901","cohortOrigin":"SYNTHETIC_SIM",
                                "syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":60}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_PSEUDONYM_UNAVAILABLE"));

        // Create session in tenant B with distinct pseudonym, verify cross-tenant & wrong-role reviewer rejection
        MvcResult bSessRes = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + resBJwt)
                        .header("X-Tenant-ID", tenantBId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_MESA_9902","cohortOrigin":"APSAA_V2",
                                "syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":60}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode bSessJson = objectMapper.readTree(bSessRes.getResponse().getContentAsString());
        String bSessionId = bSessJson.get("sessionId").asText();

        // cliA (default tenant only) cannot be assigned to Tenant B session
        mockMvc.perform(put("/api/v1/sessions/" + bSessionId + "/assignments")
                        .header("Authorization", "Bearer " + resBJwt)
                        .header("X-Tenant-ID", tenantBId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewerSubject\":\"m3a_cli_a\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("REVIEWER_NOT_ELIGIBLE"));

        // Non-existent or researcher-only subject cannot be assigned
        mockMvc.perform(put("/api/v1/sessions/" + bSessionId + "/assignments")
                        .header("Authorization", "Bearer " + resBJwt)
                        .header("X-Tenant-ID", tenantBId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewerSubject\":\"unknown_reviewer_xyz\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("REVIEWER_NOT_ELIGIBLE"));

        // cliB (active clinician_reviewer in Tenant B) succeeds
        mockMvc.perform(put("/api/v1/sessions/" + bSessionId + "/assignments")
                        .header("Authorization", "Bearer " + resBJwt)
                        .header("X-Tenant-ID", tenantBId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewerSubject\":\"m3a_cli_b\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewerSubject").value("m3a_cli_b"));

        // Synthetic simulator patient ADV_SIM_* cannot be bound to portal patient user
        mockMvc.perform(put("/api/v1/admin/patients/" + synPatientId + "/user-links/" + portalUser.getUserId())
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("SYNTHETIC_PATIENT_PORTAL_FORBIDDEN"));

        // Real cohort MESA patient can be bound once portal user has patient role in that tenant
        MvcResult realRes = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + resAJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_MESA_9903","cohortOrigin":"APSAA_V2",
                                "syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":60}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String realPatientId = objectMapper.readTree(realRes.getResponse().getContentAsString()).get("patientId").asText();
        mockMvc.perform(put("/api/v1/admin/patients/" + realPatientId + "/user-links/" + portalUser.getUserId())
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.linkStatus").value("ACTIVE"));

        assertThat(cliAJwt).isNotBlank();
        assertThat(cliBJwt).isNotBlank();
        assertThat(portalPatientJwt).isNotBlank();
    }

    @Test
    void remediatedSecurityGuardsEnforceFailClosedTenantAdminAndAuditRules() throws Exception {
        String rootAdminJwt = mintToken("m3a_rem_root_admin", "system_admin");
        String ephemeralAdminJwt = mintToken("m3a_rem_temp_admin", "system_admin");
        UserEntity ephemeralAdmin = findLocalDevUser("m3a_rem_temp_admin");

        // 1. Revoke ephemeral admin's DB platform role while its JWT remains unexpired
        mockMvc.perform(delete("/api/v1/admin/users/" + ephemeralAdmin.getUserId() + "/platform-roles/system_admin")
                        .header("Authorization", "Bearer " + rootAdminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.platformRoles").isEmpty());

        // Demoted admin with unexpired JWT must fail closed on admin endpoints & /api/v1/audit-logs with DENY audits
        mockMvc.perform(get("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + ephemeralAdminJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ADMIN_ROLE_REQUIRED"));
        mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + ephemeralAdminJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ADMIN_ROLE_REQUIRED"));
        assertThat(inAdminRlsContext(() -> auditLogRepository.findAll()).stream()
                .anyMatch(a -> "m3a_rem_temp_admin".equals(a.getActorSubject())
                        && "ADMIN_GOVERNANCE_ACCESS".equals(a.getActionType())
                        && a.getOutcome() == DomainEnums.AuditOutcome.DENY))
                .isTrue();

        // 2. Researcher whose default_research_tenant membership was revoked cannot omit X-Tenant-ID on POST /sessions
        String resJwt = mintToken("m3a_rem_no_default_res", "researcher_analyst");
        UserEntity resUser = findLocalDevUser("m3a_rem_no_default_res");
        mockMvc.perform(delete("/api/v1/admin/tenants/" + IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID
                        + "/memberships/" + resUser.getUserId() + "/researcher_analyst")
                        .header("Authorization", "Bearer " + rootAdminJwt))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + resJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_MESA_9909","cohortOrigin":"APSAA_V2",
                                "syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":60}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("TENANT_MEMBERSHIP_REQUIRED"));
        assertThat(inAdminRlsContext(() -> auditLogRepository.findAll()).stream()
                .anyMatch(a -> "m3a_rem_no_default_res".equals(a.getActorSubject())
                        && "SESSION_CREATE".equals(a.getActionType())
                        && a.getOutcome() == DomainEnums.AuditOutcome.DENY))
                .isTrue();

        // 3. Duplicate tenant slug returns 409 TENANT_SLUG_CONFLICT; GET user memberships works
        mockMvc.perform(post("/api/v1/admin/tenants")
                        .header("Authorization", "Bearer " + rootAdminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantSlug\":\"default_research_tenant\",\"displayName\":\"Dup\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("TENANT_SLUG_CONFLICT"));
        mockMvc.perform(get("/api/v1/admin/users/" + resUser.getUserId() + "/memberships")
                        .header("Authorization", "Bearer " + rootAdminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());

        // 4. Reviewer assignment trims whitespace before persisting, and non-patient user linking fails with 400 + DENY
        String resDefaultJwt = mintToken("m3a_rem_res_ok", "researcher_analyst");
        mintToken("m3a_rem_cli_trim", "clinician_reviewer");
        MvcResult sRes = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + resDefaultJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"patientPseudonym":"ADV_MESA_9910","cohortOrigin":"APSAA_V2",
                                "syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":60}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode sJson = objectMapper.readTree(sRes.getResponse().getContentAsString());
        String sId = sJson.get("sessionId").asText();
        String pId = sJson.get("patientId").asText();

        mockMvc.perform(put("/api/v1/sessions/" + sId + "/assignments")
                        .header("Authorization", "Bearer " + resDefaultJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewerSubject\":\"  m3a_rem_cli_trim  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewerSubject").value("m3a_rem_cli_trim"));

        mockMvc.perform(put("/api/v1/admin/patients/" + pId + "/user-links/" + resUser.getUserId())
                        .header("Authorization", "Bearer " + rootAdminJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_ROLE_MEMBERSHIP_REQUIRED"));

        // 5. Non-local IdentityLifecycleService rejects blank subject & disables LOCAL_DEV_ISSUER fallback
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        IdentityLifecycleService nonLocalService = new IdentityLifecycleService(
                tenantRepository, userRepository, platformRoleRepository, membershipRepository,
                tenantPatientLinkRepository, patientUserLinkRepository, patientRepository,
                auditService, prodEnv, appProperties
        );
        var blankAuth = new UsernamePasswordAuthenticationToken(
                "   ", "n/a", List.of(new SimpleGrantedAuthority("ROLE_researcher_analyst")));
        var blankDecision = nonLocalService.evaluateRequestLifecycle(blankAuth, "/api/v1/models", "GET");
        assertThat(blankDecision.allowed()).isFalse();
        assertThat(blankDecision.errorCode()).isEqualTo("INVALID_SUBJECT");

        var externalAuth = new UsernamePasswordAuthenticationToken(
                "ext_res", "n/a", List.of(new SimpleGrantedAuthority("ROLE_researcher_analyst")));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> nonLocalService.requireEligibleReviewerInTenant(
                        UUID.fromString(sId),
                        IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID,
                        "m3a_rem_cli_trim",
                        externalAuth))
                .hasMessageContaining("Reviewer target does not resolve");
    }

    @Test
    void concurrentMutualAdminSuspensionNeverLeavesZeroActiveAdmins() throws Exception {
        String adminAJwt = mintToken("m3a_race_admin_a", "system_admin");
        String adminBJwt = mintToken("m3a_race_admin_b", "system_admin");
        UserEntity adminA = findLocalDevUser("m3a_race_admin_a");
        UserEntity adminB = findLocalDevUser("m3a_race_admin_b");

        for (UserEntity u : inAdminRlsContext(() -> userRepository.findAllByOrderByCreatedAtDesc())) {
            if (!u.getUserId().equals(adminA.getUserId())
                    && !u.getUserId().equals(adminB.getUserId())
                    && Boolean.TRUE.equals(inAdminRlsContext(() ->
                            platformRoleRepository.isUserActiveWithRole(u.getUserId(), DomainEnums.PlatformRoleName.system_admin)))) {
                mockMvc.perform(patch("/api/v1/admin/users/" + u.getUserId() + "/status")
                                .header("Authorization", "Bearer " + adminAJwt)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"accountStatus\":\"SUSPENDED\"}"))
                        .andExpect(status().isOk());
            }
        }
        assertThat(inAdminRlsContext(() ->
                platformRoleRepository.countActiveUsersWithRole(DomainEnums.PlatformRoleName.system_admin))).isEqualTo(2L);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Integer> suspendB = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(patch("/api/v1/admin/users/" + adminB.getUserId() + "/status")
                                .header("Authorization", "Bearer " + adminAJwt)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"accountStatus\":\"SUSPENDED\"}"))
                        .andReturn().getResponse().getStatus();
            };
            Callable<Integer> suspendA = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(patch("/api/v1/admin/users/" + adminA.getUserId() + "/status")
                                .header("Authorization", "Bearer " + adminBJwt)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"accountStatus\":\"SUSPENDED\"}"))
                        .andReturn().getResponse().getStatus();
            };
            Future<Integer> f1 = pool.submit(suspendB);
            Future<Integer> f2 = pool.submit(suspendA);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            List<Integer> statuses = List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
            long okCount = statuses.stream().filter(s -> s == 200).count();
            long blockedCount = statuses.stream().filter(s -> s == 403 || s == 409).count();
            assertThat(okCount).isEqualTo(1L);
            assertThat(blockedCount).isEqualTo(1L);
        }
        assertThat(inAdminRlsContext(() ->
                platformRoleRepository.countActiveUsersWithRole(DomainEnums.PlatformRoleName.system_admin))).isEqualTo(1L);
    }

    private static void assertSqlDenied(Statement st, String sql) {
        try {
            st.executeUpdate(sql);
            throw new AssertionError("Expected SQL permission denial for: " + sql);
        } catch (SQLException expected) {
            assertThat(expected.getSQLState()).isEqualTo("42501");
        }
    }
}
