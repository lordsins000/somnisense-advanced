package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.service.IdentityLifecycleService;
import com.somnisense.advanced.service.PatientRegistryService;
import com.somnisense.advanced.service.SessionService;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Verifies Stage 3A patient registry, linking, consent, summary, and DENY audit paths
 * never self-deadlock under HikariCP maximum-pool-size = 1.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class M5PatientPortalPoolSizeOneIntegrationTest {

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("m5_p1_admin_pwd");

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm5_p1_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm5_p1_app_pwd'");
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
        reg.add("spring.datasource.password", () -> "m5_p1_app_pwd");
        reg.add("spring.datasource.hikari.maximum-pool-size", () -> "1");
        reg.add("spring.datasource.hikari.minimum-idle", () -> "1");
        reg.add("spring.datasource.hikari.connection-timeout", () -> "5000");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "m5_p1_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "m5-pool1-patient-local-jwt-secret-0123456789abcd");
        reg.add("somnisense.inference.enabled", () -> "false");
        reg.add("somnisense.simulator.enabled", () -> "false");
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PlatformTransactionManager txManager;
    @Autowired SessionService sessionService;
    @Autowired PatientRegistryService patientRegistryService;

    @Test
    void allowAndDenyPathsDoNotDeadlockUnderHikariPoolSizeOne() throws Exception {
        String adminJwt = mintLocalToken("m5p1_admin", "system_admin");
        String researcherJwt = mintLocalToken("m5p1_res", "researcher_analyst");
        String patJwt = mintLocalToken("m5p1_pat", "patient");
        UUID patUserId = fetchMeUserId(patJwt);

        UUID realPatientId = createPatient(researcherJwt, "ADV_APSAA_4101", "APSAA_V2");
        UUID synthPatientId = createPatient(researcherJwt, "ADV_SIM_4101", "SYNTHETIC_SIM");

        // DENY inside linkPatientPortalUser must not deadlock on pool size 1
        mockMvc.perform(put("/api/v1/admin/patients/" + synthPatientId + "/user-links/" + patUserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("SYNTHETIC_PATIENT_PORTAL_FORBIDDEN"));

        // DENY inside withdrawOwnConsent (unlinked) must not deadlock on pool size 1
        mockMvc.perform(post("/api/v1/patient/consent/withdraw")
                        .header("Authorization", "Bearer " + patJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_PORTAL_LINK_REQUIRED"));

        // DENY inside recordConsentForGovernance (unlinked) must not deadlock on pool size 1
        mockMvc.perform(post("/api/v1/patients/" + realPatientId + "/consent")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"GRANTED\",\"policyVersion\":\"m5-v1\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_PORTAL_LINK_REQUIRED"));

        // Link -> DENY summary without consent -> grant -> ALLOW summary -> withdraw -> DENY summary
        mockMvc.perform(put("/api/v1/admin/patients/" + realPatientId + "/user-links/" + patUserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PORTAL_CONSENT_REQUIRED"));

        mockMvc.perform(post("/api/v1/patients/" + realPatientId + "/consent")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"GRANTED\",\"policyVersion\":\"m5-v1\"}"))
                .andExpect(status().isCreated());

        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.patientId").value(realPatientId.toString()))
                .andExpect(jsonPath("$.sessionCount").value(0));

        mockMvc.perform(post("/api/v1/patient/consent/withdraw")
                        .header("Authorization", "Bearer " + patJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("WITHDRAWN"));
    }

    @Test
    void sessionAndPatientTenantResolutionDenyAuditsDoNotDeadlockUnderPoolSizeOne() throws Exception {
        String adminJwt = mintLocalToken("m5p1_t_admin", "system_admin");
        String revokedResJwt = mintLocalToken("m5p1_t_revoked_res", "researcher_analyst");
        String activeResJwt = mintLocalToken("m5p1_t_active_res", "researcher_analyst");
        UUID revokedResUserId = fetchMeUserId(revokedResJwt);
        UUID activeResUserId = fetchMeUserId(activeResJwt);

        // Create second tenant (suspended) + third active tenant (without membership for activeResJwt)
        MvcResult suspendedTenantRes = mockMvc.perform(post("/api/v1/admin/tenants")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantSlug\":\"pool1_susp_tenant\",\"displayName\":\"Pool1 Suspended\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String suspendedTenantId = objectMapper.readTree(suspendedTenantRes.getResponse().getContentAsString())
                .get("tenantId").asText();
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(null, UUID.randomUUID(), "m5p1_t_admin", Set.of("ROLE_system_admin"), null, null),
                () -> new TransactionTemplate(txManager).executeWithoutResult(status ->
                        jdbcTemplate.update(
                                "UPDATE tenants SET tenant_status = 'SUSPENDED' WHERE tenant_id = ?",
                                UUID.fromString(suspendedTenantId)))
        );

        MvcResult otherTenantRes = mockMvc.perform(post("/api/v1/admin/tenants")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantSlug\":\"pool1_other_tenant\",\"displayName\":\"Pool1 Other\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String otherTenantId = objectMapper.readTree(otherTenantRes.getResponse().getContentAsString())
                .get("tenantId").asText();

        // Revoke default_research_tenant membership from revokedResJwt -> omits X-Tenant-ID on both session & patient writes
        mockMvc.perform(delete("/api/v1/admin/tenants/" + IdentityLifecycleService.DEFAULT_RESEARCH_TENANT_ID
                        + "/memberships/" + revokedResUserId + "/researcher_analyst")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isNoContent());

        String sessionBody = """
                {"patientPseudonym":"ADV_APSAA_4201","cohortOrigin":"APSAA_V2",
                "syncContract":"CONTRACT_A_RETROSPECTIVE","syncSlope":1.0,"syncInterceptS":0.0,"durationSeconds":60}
                """;
        String patientBody = """
                {"patientPseudonym":"ADV_APSAA_4202","cohortOrigin":"APSAA_V2"}
                """;

        mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + revokedResJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sessionBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("TENANT_MEMBERSHIP_REQUIRED"));

        mockMvc.perform(post("/api/v1/patients")
                        .header("Authorization", "Bearer " + revokedResJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(patientBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("TENANT_MEMBERSHIP_REQUIRED"));

        // HTTP X-Tenant-ID for non-member/suspended tenant is blocked at the lifecycle/security boundary (403)
        mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + activeResJwt)
                        .header("X-Tenant-ID", otherTenantId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sessionBody))
                .andExpect(status().isForbidden());

        // Service-level explicit tenant resolution (non-member 403 & suspended 409) also runs DENY audit cleanly on pool size 1
        var activeResAuth = new UsernamePasswordAuthenticationToken(
                "m5p1_t_active_res", "n/a", List.of(new SimpleGrantedAuthority("ROLE_researcher_analyst")));
        var sessionReq = new ApiDtos.CreateSessionRequest(
                "ADV_APSAA_4203",
                DomainEnums.CohortOrigin.APSAA_V2,
                DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE,
                1.0,
                0.0,
                60.0
        );
        var patientReq = new ApiDtos.CreatePatientRequest("ADV_APSAA_4204", DomainEnums.CohortOrigin.APSAA_V2);

        UUID otherTid = UUID.fromString(otherTenantId);
        UUID suspTid = UUID.fromString(suspendedTenantId);

        assertThatThrownBy(() -> DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(otherTid, activeResUserId, "m5p1_t_active_res", Set.of("ROLE_researcher_analyst"), null, null),
                () -> sessionService.createSession(sessionReq, activeResAuth, otherTid)))
                .isInstanceOf(ApiExceptions.ApiProblemException.class)
                .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                .isEqualTo("TENANT_MEMBERSHIP_REQUIRED");

        assertThatThrownBy(() -> DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(suspTid, activeResUserId, "m5p1_t_active_res", Set.of("ROLE_researcher_analyst"), null, null),
                () -> sessionService.createSession(sessionReq, activeResAuth, suspTid)))
                .isInstanceOf(ApiExceptions.ApiProblemException.class)
                .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                .isEqualTo("TENANT_SUSPENDED");

        assertThatThrownBy(() -> DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(suspTid, activeResUserId, "m5p1_t_active_res", Set.of("ROLE_researcher_analyst"), null, null),
                () -> patientRegistryService.createPatient(patientReq, suspTid, activeResAuth)))
                .isInstanceOf(ApiExceptions.ApiProblemException.class)
                .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                .isEqualTo("TENANT_SUSPENDED");

        // Valid session creation succeeds right afterward on the same pool size 1 connection
        mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + activeResJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sessionBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.patientPseudonym").value("ADV_APSAA_4201"));

        // Verify DENY audits were durably committed across both SESSION_CREATE and PATIENT_CREATE without deadlock
        MvcResult auditRevokedRes = mockMvc.perform(get("/api/v1/audit-logs?actorSubject=m5p1_t_revoked_res")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andReturn();
        String auditRevokedJson = auditRevokedRes.getResponse().getContentAsString();
        assertThat(auditRevokedJson).contains("SESSION_CREATE").contains("PATIENT_CREATE").contains("DENY");

        MvcResult auditSuspendedRes = mockMvc.perform(get("/api/v1/audit-logs?actorSubject=m5p1_t_active_res")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andReturn();
        String auditSuspendedJson = auditSuspendedRes.getResponse().getContentAsString();
        assertThat(auditSuspendedJson).contains("SESSION_CREATE").contains("PATIENT_CREATE").contains("DENY");
    }

    private String mintLocalToken(String subject, String role) throws Exception {
        MvcResult res = mockMvc.perform(post("/dev-auth/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"" + subject + "\",\"roles\":[\"" + role + "\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asText();
    }

    private UUID fetchMeUserId(String jwt) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("userId").asText());
    }

    private UUID createPatient(String jwt, String pseudonym, String cohort) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/patients")
                        .header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientPseudonym\":\"" + pseudonym + "\",\"cohortOrigin\":\"" + cohort + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("patientId").asText());
    }
}
