package com.somnisense.advanced;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
