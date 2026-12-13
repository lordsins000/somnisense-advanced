package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * M4 Admin Governance, User Pre-Provisioning, Tenant-Scoped Reviewer Oversight & Filterable Audit Logs
 * verified against PostgreSQL 19 with Flyway V1-V12 RLS active.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class M4AdminGovernanceIntegrationTest {

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("m4_test_admin_pwd");

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm4_test_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm4_test_app_pwd'");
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
        reg.add("spring.datasource.password", () -> "m4_test_app_pwd");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "m4_test_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "m4-admin-governance-local-jwt-secret-0123456789abcd");
        reg.add("somnisense.inference.enabled", () -> "false");
        reg.add("somnisense.simulator.enabled", () -> "false");
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;

    @Test
    void provisionUsersFilterableAuditLogsTenantAssignmentsAndForeignTenant403WorkUnderV12Rls() throws Exception {
        String adminJwt = mintLocalToken("m4_admin", "system_admin");
        String researcherJwt = mintLocalToken("m4_researcher", "researcher_analyst");
        String reviewerJwt = mintLocalToken("m4_reviewer", "clinician_reviewer");

        UUID researcherId = fetchMeUserId(researcherJwt);
        UUID reviewerId = fetchMeUserId(reviewerJwt);

        // 1. Pre-provision OIDC user under V12 users_insert (PENDING_ACTIVATION, unique conflict, non-admin denied)
        mockMvc.perform(post("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"oidcIssuer":"https://idp.example/realms/somnisense","oidcSubject":"preprov-m4-user","displayName":"Dr. M4 Preprov"}
                                """))
                .andExpect(status().isForbidden());

        MvcResult provRes = mockMvc.perform(post("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"oidcIssuer":"https://idp.example/realms/somnisense","oidcSubject":"preprov-m4-user","displayName":"Dr. M4 Preprov"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.oidcIssuer").value("https://idp.example/realms/somnisense"))
                .andExpect(jsonPath("$.oidcSubject").value("preprov-m4-user"))
                .andExpect(jsonPath("$.displayName").value("Dr. M4 Preprov"))
                .andExpect(jsonPath("$.accountStatus").value("PENDING_ACTIVATION"))
                .andExpect(jsonPath("$.platformRoles").isEmpty())
                .andReturn();
        String provUserId = objectMapper.readTree(provRes.getResponse().getContentAsString()).get("userId").asText();

        mockMvc.perform(post("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"oidcIssuer":"https://idp.example/realms/somnisense","oidcSubject":"preprov-m4-user","displayName":"Duplicate"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("USER_ALREADY_EXISTS"));

        // Activate pre-provisioned user cleanly
        mockMvc.perform(patch("/api/v1/admin/users/" + provUserId + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"ACTIVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountStatus").value("ACTIVE"));

        // 2. Create two tenants and verify local-dev foreign X-Tenant-ID fails closed with 403 (not 500)
        UUID tenantA = createTenant(adminJwt, "m4-tenant-a", "M4 Tenant Alpha");
        UUID tenantB = createTenant(adminJwt, "m4-tenant-b", "M4 Tenant Beta");

        grantMembership(adminJwt, tenantA, researcherId, "researcher_analyst");
        grantMembership(adminJwt, tenantB, researcherId, "researcher_analyst");
        grantMembership(adminJwt, tenantA, reviewerId, "clinician_reviewer");
        grantMembership(adminJwt, tenantB, reviewerId, "clinician_reviewer");

        UUID tenantUnjoined = createTenant(adminJwt, "m4-tenant-unjoined", "M4 Tenant Unjoined");
        mockMvc.perform(get("/api/v1/sessions")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .header("X-Tenant-ID", tenantUnjoined.toString()))
                .andExpect(status().isForbidden());

        // 3. Create sessions in Tenant A & Tenant B and assign reviewer
        UUID sessionA = createSession(researcherJwt, tenantA, "ADV_SIM_4101");
        UUID sessionB = createSession(researcherJwt, tenantB, "ADV_SIM_4102");

        mockMvc.perform(put("/api/v1/sessions/" + sessionA + "/assignments")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .header("X-Tenant-ID", tenantA.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewerSubject\":\"m4_reviewer\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(put("/api/v1/sessions/" + sessionB + "/assignments")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .header("X-Tenant-ID", tenantB.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewerSubject\":\"m4_reviewer\"}"))
                .andExpect(status().isOk());

        // D2: admin without active X-Tenant-ID sees 0 reviewer assignments
        mockMvc.perform(get("/api/v1/admin/assignments")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        // Admin with X-Tenant-ID = tenantA sees strictly tenantA's assignment
        mockMvc.perform(get("/api/v1/admin/assignments")
                        .header("Authorization", "Bearer " + adminJwt)
                        .header("X-Tenant-ID", tenantA.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].sessionId").value(sessionA.toString()))
                .andExpect(jsonPath("$[0].patientPseudonym").value("ADV_SIM_4101"))
                .andExpect(jsonPath("$[0].reviewerSubject").value("m4_reviewer"));

        // Admin revokes tenantA delegation cleanly and verifies tenantB stays untouched
        mockMvc.perform(delete("/api/v1/sessions/" + sessionA + "/assignments/m4_reviewer")
                        .header("Authorization", "Bearer " + adminJwt)
                        .header("X-Tenant-ID", tenantA.toString()))
                .andExpect(status().isNoContent());

        // Non-admin callers must be rejected on GET /api/v1/admin/assignments
        mockMvc.perform(get("/api/v1/admin/assignments")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .header("X-Tenant-ID", tenantA.toString()))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/assignments")
                        .header("Authorization", "Bearer " + reviewerJwt)
                        .header("X-Tenant-ID", tenantB.toString()))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/v1/admin/assignments")
                        .header("Authorization", "Bearer " + adminJwt)
                        .header("X-Tenant-ID", tenantA.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        mockMvc.perform(get("/api/v1/admin/assignments")
                        .header("Authorization", "Bearer " + adminJwt)
                        .header("X-Tenant-ID", tenantB.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].sessionId").value(sessionB.toString()));

        // Non-self platform role grant & revoke + tenant membership revocation
        mockMvc.perform(put("/api/v1/admin/users/" + provUserId + "/platform-roles/system_admin")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.platformRoles[0]").value("system_admin"));

        mockMvc.perform(delete("/api/v1/admin/users/" + provUserId + "/platform-roles/system_admin")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.platformRoles").isEmpty());

        mockMvc.perform(delete("/api/v1/admin/tenants/" + tenantA + "/memberships/" + reviewerId + "/clinician_reviewer")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/admin/users/" + reviewerId + "/memberships")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[*].tenantId", hasItem(tenantB.toString())))
                .andExpect(jsonPath("$[*].tenantId", not(hasItem(tenantA.toString()))));

        // M4-Q2 length and URI scheme validation on POST /api/v1/admin/users
        String longIssuer = "https://idp.example/" + "a".repeat(500);
        mockMvc.perform(post("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oidcIssuer\":\"" + longIssuer + "\",\"oidcSubject\":\"sub-1\"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oidcIssuer\":\"https://idp.example/realm\",\"oidcSubject\":\"" + "s".repeat(256) + "\"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oidcIssuer\":\"ftp://invalid.example/realm\",\"oidcSubject\":\"sub-ftp\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("INVALID_OIDC_ISSUER"));

        // 4. Filterable audit logs: non-admin rejected; LIKE wildcard escaping + outcome=DENY / ERROR filters
        mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .queryParam("outcome", "ALLOW"))
                .andExpect(status().isForbidden());

        MvcResult filteredProvision = mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + adminJwt)
                        .queryParam("limit", "25")
                        .queryParam("outcome", "ALLOW")
                        .queryParam("actionType", "ADMIN_USER_PROVISION")
                        .queryParam("actorSubject", "m4_admin"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode provLogs = objectMapper.readTree(filteredProvision.getResponse().getContentAsString());
        assertThat(provLogs.size()).isEqualTo(1);
        assertThat(provLogs.get(0).get("actionType").asText()).isEqualTo("ADMIN_USER_PROVISION");
        assertThat(provLogs.get(0).get("actorSubject").asText()).isEqualTo("m4_admin");
        assertThat(provLogs.get(0).get("outcome").asText()).isEqualTo("ALLOW");

        // M4-Q1: % and _ must be treated as literals, never LIKE wildcards
        mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + adminJwt)
                        .queryParam("actionType", "ADMIN%USER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + adminJwt)
                        .queryParam("actionType", "ADMIN_USER_PROVISIO_"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + adminJwt)
                        .queryParam("actionType", "ADMIN_USER_PROVISION")
                        .queryParam("actorSubject", "m4_admi%"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + adminJwt)
                        .queryParam("actionType", "ADMIN_USER_PROVISION")
                        .queryParam("actorSubject", "m4_admi_"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        // Last-admin self-suspension & self-revoke remain rejected (and emit DENY audit logs)
        UUID adminId = fetchMeUserId(adminJwt);
        mockMvc.perform(patch("/api/v1/admin/users/" + adminId + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"SUSPENDED\"}"))
                .andExpect(status().is4xxClientError());

        mockMvc.perform(delete("/api/v1/admin/users/" + adminId + "/platform-roles/system_admin")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().is4xxClientError());

        MvcResult denyLogsRes = mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + adminJwt)
                        .queryParam("limit", "25")
                        .queryParam("outcome", "DENY"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode denyLogs = objectMapper.readTree(denyLogsRes.getResponse().getContentAsString());
        assertThat(denyLogs.size()).isGreaterThanOrEqualTo(1);
        for (JsonNode entry : denyLogs) {
            assertThat(entry.get("outcome").asText()).isEqualTo("DENY");
        }

        mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + adminJwt)
                        .queryParam("limit", "25")
                        .queryParam("outcome", "ERROR"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void actuatorMetricsEnforcesBearerAdminRbacAndAccountLifecycleWhileHealthRemainsPublic() throws Exception {
        String primaryAdminJwt = mintLocalToken("m6_primary_admin", "system_admin");
        String secondaryAdminJwt = mintLocalToken("m6_suspended_admin", "system_admin");
        String researcherJwt = mintLocalToken("m6_metrics_res", "researcher_analyst");
        UUID secondaryAdminId = fetchMeUserId(secondaryAdminJwt);

        // Public health endpoints remain accessible without auth
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());

        // /actuator/metrics/** fails closed for unauthenticated & non-admin Bearer callers
        mockMvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/metrics")
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/actuator/metrics/jvm.memory.used")
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isForbidden());

        // Active system_admin Bearer tokens succeed on /actuator/metrics/**
        mockMvc.perform(get("/actuator/metrics")
                        .header("Authorization", "Bearer " + primaryAdminJwt))
                .andExpect(status().isOk());
        mockMvc.perform(get("/actuator/metrics")
                        .header("Authorization", "Bearer " + secondaryAdminJwt))
                .andExpect(status().isOk());

        // Suspending secondaryAdmin immediately blocks /actuator/metrics via AccountLifecycleFilter
        mockMvc.perform(patch("/api/v1/admin/users/" + secondaryAdminId + "/status")
                        .header("Authorization", "Bearer " + primaryAdminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"SUSPENDED\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/actuator/metrics")
                        .header("Authorization", "Bearer " + secondaryAdminJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_SUSPENDED"));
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
        MvcResult res = mockMvc.perform(get("/api/v1/auth/me")
                        .header("Authorization", "Bearer " + jwt))
                .andExpect(status().isOk())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("userId").asText());
    }

    private UUID createTenant(String adminJwt, String slug, String displayName) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/admin/tenants")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantSlug\":\"" + slug + "\",\"displayName\":\"" + displayName + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("tenantId").asText());
    }

    private void grantMembership(String adminJwt, UUID tenantId, UUID userId, String role) throws Exception {
        mockMvc.perform(put("/api/v1/admin/tenants/" + tenantId + "/memberships")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"" + userId + "\",\"tenantRole\":\"" + role + "\"}"))
                .andExpect(status().isOk());
    }

    private UUID createSession(String researcherJwt, UUID tenantId, String pseudonym) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .header("X-Tenant-ID", tenantId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientPseudonym": "%s",
                                  "cohortOrigin": "SYNTHETIC_SIM",
                                  "syncContract": "CONTRACT_A_RETROSPECTIVE",
                                  "syncSlope": 1.0,
                                  "syncInterceptS": 0.0,
                                  "durationSeconds": 30.0
                                }
                                """.formatted(pseudonym)))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("sessionId").asText());
    }
}
