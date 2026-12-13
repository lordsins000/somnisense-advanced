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
import com.somnisense.advanced.domain.ModelVersionEntity;
import com.somnisense.advanced.domain.PredictedEventIntervalEntity;
import com.somnisense.advanced.domain.PredictionRunEntity;
import com.somnisense.advanced.domain.RecordingSessionEntity;
import com.somnisense.advanced.repository.ModelVersionRepository;
import com.somnisense.advanced.repository.PredictedEventIntervalRepository;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.security.LocalJwtService;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * M5 Stage 3A Patient Backend Integration & Security Suite verified against PostgreSQL 19 (V1-V13 FORCE RLS).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class M5PatientPortalBackendIntegrationTest {

    private static final UUID TENANT_A = UUID.fromString("00000000-0000-4000-8000-000000000001");

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("m5_3a_admin_pwd");

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm5_3a_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm5_3a_app_pwd'");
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
        reg.add("spring.datasource.password", () -> "m5_3a_app_pwd");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "m5_3a_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "m5-3a-patient-backend-local-jwt-secret-0123456789abcd");
        reg.add("somnisense.inference.enabled", () -> "false");
        reg.add("somnisense.simulator.enabled", () -> "false");
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired RecordingSessionRepository sessionRepository;
    @Autowired ModelVersionRepository modelVersionRepository;
    @Autowired PredictionRunRepository predictionRunRepository;
    @Autowired PredictedEventIntervalRepository intervalRepository;
    @Autowired PlatformTransactionManager txManager;
    @Autowired LocalJwtService localJwtService;
    @Autowired JdbcTemplate jdbcTemplate;

    @Test
    void fullPatientRegistryLinkingConsentWithdrawalAndSanitizedSummaryUnderForceRls() throws Exception {
        String adminJwt = mintLocalToken("m5_admin", "system_admin");
        String researcherJwt = mintLocalToken("m5_researcher", "researcher_analyst");
        String reviewerJwt = mintLocalToken("m5_reviewer", "clinician_reviewer");
        String patientA1Jwt = mintLocalToken("m5_pat_a1", "patient");
        String patientA2Jwt = mintLocalToken("m5_pat_a2", "patient");
        UUID patientA1UserId = fetchMeUserId(patientA1Jwt);
        UUID patientA2UserId = fetchMeUserId(patientA2Jwt);

        UUID tenantB = createTenant(adminJwt, "m5_clinic_b", "M5 Clinic B");
        UUID patientB1UserId = provisionAndActivateUser(adminJwt, "somnisense-local-dev", "m5_pat_b1", "Tenant B Patient");
        grantMembership(adminJwt, tenantB, patientB1UserId, "patient");
        String patientB1Jwt = localJwtService.mintToken("m5_pat_b1", List.of("patient"), 900L);

        // 1. Patient registry: researcher creates real & synthetic patients in Tenant A; admin creates real patient in Tenant B
        UUID patA1 = createPatient(researcherJwt, TENANT_A, "ADV_APSAA_3101", "APSAA_V2");
        UUID patA2 = createPatient(researcherJwt, TENANT_A, "ADV_APSAA_3102", "APSAA_V2");
        UUID patASynth = createPatient(researcherJwt, TENANT_A, "ADV_SIM_3101", "SYNTHETIC_SIM");
        UUID patB1 = createPatient(adminJwt, tenantB, "ADV_APSAA_3201", "APSAA_V2");

        // Global pseudonym uniqueness returns 409 even across tenants without leaking cross-tenant entity
        mockMvc.perform(post("/api/v1/patients")
                        .header("Authorization", "Bearer " + adminJwt)
                        .header("X-Tenant-ID", tenantB.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientPseudonym\":\"ADV_APSAA_3101\",\"cohortOrigin\":\"APSAA_V2\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_PSEUDONYM_UNAVAILABLE"));

        // Cross-tenant patient lookup returns 404 via PostgreSQL FORCE RLS
        mockMvc.perform(get("/api/v1/patients/" + patA1)
                        .header("Authorization", "Bearer " + adminJwt)
                        .header("X-Tenant-ID", tenantB.toString()))
                .andExpect(status().isNotFound());

        // ROLE_patient strictly denied on base registry & clinical session endpoints
        mockMvc.perform(get("/api/v1/patients").header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/patients")
                        .header("Authorization", "Bearer " + patientA1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientPseudonym\":\"ADV_APSAA_3999\",\"cohortOrigin\":\"APSAA_V2\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/sessions").header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isForbidden());

        // 2. Admin link guards: non-admin denied, synthetic forbidden, wrong tenant denied, 1:1 enforced, revoke & relink works
        mockMvc.perform(put("/api/v1/admin/patients/" + patA1 + "/user-links/" + patientA1UserId)
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/patient-links")
                        .header("Authorization", "Bearer " + reviewerJwt))
                .andExpect(status().isForbidden());

        // Synthetic patient linking forbidden
        mockMvc.perform(put("/api/v1/admin/patients/" + patASynth + "/user-links/" + patientA1UserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("SYNTHETIC_PATIENT_PORTAL_FORBIDDEN"));

        // Linking Tenant A patient to Tenant B user rejected (missing ACTIVE patient membership in Tenant A)
        mockMvc.perform(put("/api/v1/admin/patients/" + patA1 + "/user-links/" + patientB1UserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_ROLE_MEMBERSHIP_REQUIRED"));

        // Valid 1:1 links in Tenant A & Tenant B
        mockMvc.perform(put("/api/v1/admin/patients/" + patA1 + "/user-links/" + patientA1UserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.linkStatus").value("ACTIVE"));

        mockMvc.perform(put("/api/v1/admin/patients/" + patB1 + "/user-links/" + patientB1UserId)
                        .header("Authorization", "Bearer " + adminJwt)
                        .header("X-Tenant-ID", tenantB.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.linkStatus").value("ACTIVE"));

        // Second user for same patient -> 409 PATIENT_ALREADY_LINKED; same user for second patient -> 409 USER_ALREADY_LINKED_TO_PATIENT
        mockMvc.perform(put("/api/v1/admin/patients/" + patA1 + "/user-links/" + patientA2UserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_ALREADY_LINKED"));

        mockMvc.perform(put("/api/v1/admin/patients/" + patA2 + "/user-links/" + patientA1UserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("USER_ALREADY_LINKED_TO_PATIENT"));

        // Retrieval endpoints show Tenant A links only under Tenant A
        mockMvc.perform(get("/api/v1/admin/patients/" + patA1 + "/user-links")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].oidcSubject").value("m5_pat_a1"));

        mockMvc.perform(get("/api/v1/admin/patient-links")
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].patientId").value(patA1.toString()));

        // 3. Create sessions & runs for patA1, patA2, patB1 (including completed + failed runs and interval events)
        UUID sessA1 = createSession(researcherJwt, TENANT_A, "ADV_APSAA_3101");
        UUID sessA2 = createSession(researcherJwt, TENANT_A, "ADV_APSAA_3102");
        grantMembership(adminJwt, tenantB, fetchMeUserId(researcherJwt), "researcher_analyst");
        UUID sessB1 = createSession(researcherJwt, tenantB, "ADV_APSAA_3201");

        seedRunsForSession(TENANT_A, sessA1, true);
        seedRunsForSession(tenantB, sessB1, false);

        // 4. Consent gating: linked patient without consent gets NONE and 403 PORTAL_CONSENT_REQUIRED on summary
        mockMvc.perform(get("/api/v1/patient/consent")
                        .header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.linked").value(true))
                .andExpect(jsonPath("$.effectiveStatus").value("NONE"));

        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PORTAL_CONSENT_REQUIRED"));

        // Patient cannot self-grant consent via governance endpoint
        mockMvc.perform(post("/api/v1/patients/" + patA1 + "/consent")
                        .header("Authorization", "Bearer " + patientA1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"GRANTED\",\"policyVersion\":\"m5-v1\"}"))
                .andExpect(status().isForbidden());

        // Non-patient roles cannot hit /api/v1/patient/* endpoints
        mockMvc.perform(get("/api/v1/patient/summary").header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/patient/summary").header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isForbidden());

        // Researcher grants PORTAL_SUMMARY_READ consent for patA1 -> patient reads sanitized summary
        mockMvc.perform(post("/api/v1/patients/" + patA1 + "/consent")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"GRANTED\",\"policyVersion\":\"m5-portal-v1\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.effectiveStatus").value("GRANTED"));

        MvcResult summaryRes = mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.patientId").value(patA1.toString()))
                .andExpect(jsonPath("$.patientPseudonym").value("ADV_APSAA_3101"))
                .andExpect(jsonPath("$.nonClinicalDisclaimer").value("NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"))
                .andExpect(jsonPath("$.sessionCount").value(1))
                .andExpect(jsonPath("$.sessions[0].sessionId").value(sessA1.toString()))
                .andExpect(jsonPath("$.sessions[0].runs.length()").value(2))
                .andReturn();

        String rawSummaryJson = summaryRes.getResponse().getContentAsString();
        assertThat(rawSummaryJson).doesNotContain(
                "ownerSubject",
                "m5_researcher",
                "outputNpzUri",
                "outputNpzKey",
                "outputNpzSha256",
                "calibratorSha256",
                "hysteresisConfig",
                "hardQualityMaskedReasons",
                "storageKey",
                "validAudioPct",
                "SYNTHETIC_INTERNAL_CODE",
                "onsetRelS",
                "offsetRelS",
                "peakProb",
                "meanProb",
                "R6_Composite_Hardened6B",
                "intervalId",
                sessA2.toString(),
                sessB1.toString()
        );
        JsonNode runsNode = objectMapper.readTree(rawSummaryJson).get("sessions").get(0).get("runs");
        JsonNode failedRun = runsNode.get(0).get("jobStatus").asText().equals("FAILED") ? runsNode.get(0) : runsNode.get(1);
        JsonNode completedRun = runsNode.get(0).get("jobStatus").asText().equals("COMPLETED") ? runsNode.get(0) : runsNode.get(1);
        assertThat(completedRun.get("abstainPct").asDouble()).isEqualTo(8.5);
        assertThat(failedRun.get("abstainPct").isNull()).isTrue();
        assertThat(failedRun.get("eventRatePerValidHour").isNull()).isTrue();

        // Patient own session summary works; other-patient and cross-tenant sessions fail with 404
        mockMvc.perform(get("/api/v1/patient/summary/sessions/" + sessA1)
                        .header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value(sessA1.toString()));
        mockMvc.perform(get("/api/v1/patient/summary/sessions/" + sessA2)
                        .header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/patient/summary/sessions/" + sessB1)
                        .header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isNotFound());

        // Cross-tenant header spoofing by patientA1 rejected
        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patientA1Jwt)
                        .header("X-Tenant-ID", tenantB.toString()))
                .andExpect(status().isForbidden());

        // Governance consent read + error paths (clinician_reviewer 403, unlinked/synthetic 409/400, mismatched userId 409)
        mockMvc.perform(get("/api/v1/patients/" + patA1 + "/consent")
                        .header("Authorization", "Bearer " + researcherJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("GRANTED"));

        mockMvc.perform(get("/api/v1/patients/" + patA1 + "/consent")
                        .header("Authorization", "Bearer " + reviewerJwt))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/patients/" + patASynth + "/consent")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"GRANTED\",\"policyVersion\":\"m5-portal-v1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("SYNTHETIC_PATIENT_PORTAL_FORBIDDEN"));

        mockMvc.perform(post("/api/v1/patients/" + patA2 + "/consent")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"GRANTED\",\"policyVersion\":\"m5-portal-v1\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_PORTAL_LINK_REQUIRED"));

        mockMvc.perform(post("/api/v1/patients/" + patA1 + "/consent")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"GRANTED\",\"policyVersion\":\"m5-portal-v1\",\"userId\":\"" + patientA2UserId + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_USER_LINK_MISMATCH"));

        // Patient withdraws own consent (empty body + explicit body) -> immediately blocks summary read
        mockMvc.perform(post("/api/v1/patient/consent/withdraw")
                        .header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("WITHDRAWN"))
                .andExpect(jsonPath("$.latestPolicyVersion").value("m5-portal-v1"));

        mockMvc.perform(post("/api/v1/patient/consent/withdraw")
                        .header("Authorization", "Bearer " + patientA1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"policyVersion\":\"m5-portal-v1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("WITHDRAWN"));

        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PORTAL_CONSENT_REQUIRED"));

        // Re-grant -> revoke link -> unlinked withdrawal 403 -> relink patA1 to patientA2 does NOT inherit prior consent
        mockMvc.perform(post("/api/v1/patients/" + patA1 + "/consent")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"GRANTED\",\"policyVersion\":\"m5-portal-v1\"}"))
                .andExpect(status().isCreated());

        mockMvc.perform(delete("/api/v1/admin/patients/" + patA1 + "/user-links/" + patientA1UserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_PORTAL_LINK_REQUIRED"));

        mockMvc.perform(post("/api/v1/patient/consent/withdraw")
                        .header("Authorization", "Bearer " + patientA1Jwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_PORTAL_LINK_REQUIRED"));

        mockMvc.perform(put("/api/v1/admin/patients/" + patA1 + "/user-links/" + patientA2UserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.linkStatus").value("ACTIVE"));

        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patientA2Jwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PORTAL_CONSENT_REQUIRED"));

        // PENDING_ACTIVATION user immediately denied on /api/v1/patient/summary
        mockMvc.perform(post("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oidcIssuer\":\"somnisense-local-dev\",\"oidcSubject\":\"m5_pending_pat\",\"displayName\":\"Pending\"}"))
                .andExpect(status().isCreated());
        String pendingPatJwt = localJwtService.mintToken("m5_pending_pat", List.of("patient"), 900L);
        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + pendingPatJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_PENDING_ACTIVATION"));

        // Admin suspends patientA2 -> immediately blocked with 403 ACCOUNT_SUSPENDED
        mockMvc.perform(patch("/api/v1/admin/users/" + patientA2UserId + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"SUSPENDED\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patientA2Jwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_SUSPENDED"));

        // Audit trail verifies ALLOW and DENY entries with actorSubject & targetResource
        MvcResult auditAllowRes = mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + adminJwt)
                        .queryParam("outcome", "ALLOW")
                        .queryParam("limit", "100"))
                .andExpect(status().isOk())
                .andReturn();
        List<String> allowActions = new java.util.ArrayList<>();
        for (JsonNode entry : objectMapper.readTree(auditAllowRes.getResponse().getContentAsString())) {
            assertThat(entry.get("outcome").asText()).isEqualTo("ALLOW");
            allowActions.add(entry.get("actionType").asText());
        }
        assertThat(allowActions).contains(
                "PATIENT_CREATE",
                "ADMIN_PATIENT_USER_LINK",
                "ADMIN_PATIENT_USER_REVOKE",
                "PATIENT_CONSENT_GRANTED",
                "PATIENT_CONSENT_WITHDRAWN",
                "PATIENT_SUMMARY_READ"
        );

        MvcResult auditDenyRes = mockMvc.perform(get("/api/v1/audit-logs")
                        .header("Authorization", "Bearer " + adminJwt)
                        .queryParam("outcome", "DENY")
                        .queryParam("limit", "100"))
                .andExpect(status().isOk())
                .andReturn();
        List<String> denySummary = new java.util.ArrayList<>();
        for (JsonNode entry : objectMapper.readTree(auditDenyRes.getResponse().getContentAsString())) {
            assertThat(entry.get("outcome").asText()).isEqualTo("DENY");
            denySummary.add(entry.get("actionType").asText() + "|" + entry.get("actorSubject").asText() + "|" + entry.get("targetResource").asText());
        }
        assertThat(denySummary).anyMatch(s -> s.startsWith("ADMIN_PATIENT_USER_LINK|m5_admin|patient:" + patASynth));
        assertThat(denySummary).anyMatch(s -> s.startsWith("PATIENT_CONSENT_WRITE|m5_admin|patient:" + patASynth));
        assertThat(denySummary).anyMatch(s -> s.startsWith("PATIENT_SUMMARY_READ|m5_pat_a1|patient:" + patA1));
        assertThat(denySummary).anyMatch(s -> s.startsWith("PATIENT_CONSENT_WITHDRAWN|m5_pat_a1|"));
    }

    private void seedRunsForSession(UUID tenantId, UUID sessionId, boolean includeCompletedWithIntervals) {
        UUID mainRunId = DbContextHolder.runWithContext(
                DbExecutionContext.authenticatedUser(tenantId, null, "seed-admin", List.of("ROLE_system_admin"), null, null),
                () -> new TransactionTemplate(txManager).execute(status -> {
                    RecordingSessionEntity session = sessionRepository.findById(sessionId).orElseThrow();
                    ModelVersionEntity model = modelVersionRepository.findAllByOrderByCreatedAtDesc().get(0);
                    PredictionRunEntity mainRun = new PredictionRunEntity(
                            session,
                            model,
                            DomainEnums.JobStatus.QUEUED,
                            DomainEnums.CalibrationStatus.CALIBRATED_TRAIN_ONLY,
                            DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE,
                            DomainEnums.OperatingRegime.FA_LE_5,
                            "R6_Composite_Hardened6B",
                            true,
                            null,
                            "{}"
                    );
                    if (!includeCompletedWithIntervals) {
                        mainRun.markFailed("INTERNAL_STAGE_FAILURE");
                    }
                    UUID id = predictionRunRepository.saveAndFlush(mainRun).getRunId();
                    if (includeCompletedWithIntervals) {
                        PredictionRunEntity failed = new PredictionRunEntity(
                                session,
                                model,
                                DomainEnums.JobStatus.QUEUED,
                                DomainEnums.CalibrationStatus.CALIBRATED_TRAIN_ONLY,
                                DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE,
                                DomainEnums.OperatingRegime.FA_LE_5,
                                "R6_Composite_Hardened6B",
                                true,
                                null,
                                "{}"
                        );
                        failed.markFailed("SYNTHETIC_INTERNAL_CODE");
                        predictionRunRepository.saveAndFlush(failed);
                    }
                    return id;
                })
        );

        if (includeCompletedWithIntervals) {
            DbContextHolder.runWithContextVoid(DbExecutionContext.systemWorker(tenantId), () ->
                    new TransactionTemplate(txManager).executeWithoutResult(status -> {
                        UUID leaseToken = UUID.randomUUID();
                        jdbcTemplate.update("""
                                UPDATE public.prediction_runs
                                SET worker_id = 'seed-worker',
                                    worker_lease_token = ?,
                                    claimed_at = clock_timestamp(),
                                    lease_expires_at = clock_timestamp() + interval '5 minutes',
                                    heartbeat_at = clock_timestamp(),
                                    attempt_count = 1,
                                    fencing_generation = 1
                                WHERE run_id = ?
                                """, leaseToken, mainRunId);
                        jdbcTemplate.queryForObject("SELECT set_config('somnisense.worker_lease_token', ?, true)", String.class, leaseToken.toString());
                        jdbcTemplate.queryForObject("SELECT set_config('somnisense.fencing_generation', '1', true)", String.class);

                        PredictionRunEntity run = predictionRunRepository.findById(mainRunId).orElseThrow();
                        run.setJobStatus(DomainEnums.JobStatus.INFERRING);
                        predictionRunRepository.saveAndFlush(run);

                        intervalRepository.saveAndFlush(new PredictedEventIntervalEntity(
                                run, 10.0, 22.0, 0.91f, 0.85f, true
                        ));
                        run.markSucceeded(
                                DomainEnums.JobStatus.COMPLETED,
                                "a".repeat(64),
                                "{\"min_dur\":10}",
                                "[]",
                                "secret/internal/path/out.npz",
                                "b".repeat(64),
                                8.5f,
                                92.0f,
                                95.0f,
                                0.8f,
                                0.7f,
                                0.9f,
                                3.5f
                        );
                        predictionRunRepository.saveAndFlush(run);
                    })
            );
        }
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

    private UUID provisionAndActivateUser(String adminJwt, String issuer, String subject, String displayName) throws Exception {
        MvcResult createRes = mockMvc.perform(post("/api/v1/admin/users")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "oidcIssuer": "%s",
                                  "oidcSubject": "%s",
                                  "displayName": "%s"
                                }
                                """.formatted(issuer, subject, displayName)))
                .andExpect(status().isCreated())
                .andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(createRes.getResponse().getContentAsString()).get("userId").asText());
        mockMvc.perform(patch("/api/v1/admin/users/" + userId + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"ACTIVE\"}"))
                .andExpect(status().isOk());
        return userId;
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

    private UUID createPatient(String jwt, UUID tenantId, String pseudonym, String cohort) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/patients")
                        .header("Authorization", "Bearer " + jwt)
                        .header("X-Tenant-ID", tenantId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"patientPseudonym\":\"" + pseudonym + "\",\"cohortOrigin\":\"" + cohort + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("patientId").asText());
    }

    private UUID createSession(String researcherJwt, UUID tenantId, String pseudonym) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + researcherJwt)
                        .header("X-Tenant-ID", tenantId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientPseudonym": "%s",
                                  "cohortOrigin": "APSAA_V2",
                                  "syncContract": "CONTRACT_A_RETROSPECTIVE",
                                  "syncSlope": 1.0,
                                  "syncInterceptS": 0.0,
                                  "durationSeconds": 120.0
                                }
                                """.formatted(pseudonym)))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("sessionId").asText());
    }
}
