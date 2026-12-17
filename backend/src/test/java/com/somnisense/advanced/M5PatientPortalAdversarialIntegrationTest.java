package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.repository.PatientRepository;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.security.LocalJwtService;
import com.somnisense.advanced.service.PatientConsentService;
import com.somnisense.advanced.service.PatientPortalSummaryService;
import com.somnisense.advanced.web.ApiExceptions;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * P0 NEW-2 Adversarial Patient Portal Security & Snapshot-Isolation Integration Suite (PG19 FORCE RLS).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class M5PatientPortalAdversarialIntegrationTest {

    private static final UUID TENANT_A = UUID.fromString("00000000-0000-4000-8000-000000000001");

    @TempDir
    static Path tempStorageRoot;

    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:19.0-alpine3.23")
            .withDatabaseName("somnisense_advanced")
            .withUsername("somnisense_pg_admin")
            .withPassword("m5_adv_admin_pwd");

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres.start();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE ROLE somnisense_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm5_adv_mig_pwd'");
            st.execute("CREATE ROLE somnisense_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD 'm5_adv_app_pwd'");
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
        reg.add("spring.datasource.password", () -> "m5_adv_app_pwd");
        reg.add("spring.flyway.user", () -> "somnisense_migrator");
        reg.add("spring.flyway.password", () -> "m5_adv_mig_pwd");
        reg.add("somnisense.storage.root", () -> tempStorageRoot.toAbsolutePath().toString());
        reg.add("somnisense.security.local-jwt-secret", () -> "m5-adv-portal-local-jwt-secret-0123456789abcdef");
        reg.add("somnisense.inference.enabled", () -> "false");
        reg.add("somnisense.simulator.enabled", () -> "false");
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired LocalJwtService localJwtService;
    @MockitoSpyBean com.somnisense.advanced.security.TenantContextJpaTransactionManager txManager;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired PatientPortalSummaryService summaryService;
    @MockitoSpyBean PatientConsentService patientConsentServiceSpy;
    @MockitoSpyBean PatientRepository patientRepositorySpy;

    @AfterEach
    void resetThreadContext() {
        DbContextHolder.clear();
        Mockito.reset(patientConsentServiceSpy, patientRepositorySpy, txManager);
    }

    @Test
    void adversarialBoundaryMatrixDeniesWithoutLeakageAndRestoresContext() throws Exception {
        String adminJwt = mintLocalToken("adv_admin", "system_admin");
        String resJwt = mintLocalToken("adv_res", "researcher_analyst");
        String patAJwt = mintLocalToken("adv_pat_a", "patient");
        String patBJwt = mintLocalToken("adv_pat_b", "patient");
        String unlinkedJwt = mintLocalToken("adv_pat_unlinked", "patient");
        String patASynthJwt = mintLocalToken("adv_pat_synth", "patient");
        UUID patAUserId = fetchMeUserId(patAJwt);
        UUID patBUserId = fetchMeUserId(patBJwt);
        UUID patSynthUserId = fetchMeUserId(patASynthJwt);

        UUID tenantB = createTenant(adminJwt, "adv_clinic_b", "Adversarial Clinic B");
        UUID patTenantBUserId = provisionAndActivateUser(adminJwt, "somnisense-local-dev", "adv_pat_tb", "Tenant B Only");
        grantMembership(adminJwt, tenantB, patTenantBUserId, "patient");
        grantMembership(adminJwt, tenantB, fetchMeUserId(resJwt), "researcher_analyst");
        String patTenantBJwt = localJwtService.mintToken("adv_pat_tb", List.of("patient"), 900L);

        UUID patAId = createPatient(resJwt, TENANT_A, "ADV_APSAA_7101", "APSAA_V2");
        UUID patBId = createPatient(resJwt, TENANT_A, "ADV_APSAA_7102", "APSAA_V2");
        UUID patSynthId = createPatient(resJwt, TENANT_A, "ADV_SIM_7103", "SYNTHETIC_SIM");
        UUID patTBId = createPatient(adminJwt, tenantB, "ADV_APSAA_7201", "APSAA_V2");

        UUID sessA = createSession(resJwt, TENANT_A, "ADV_APSAA_7101");
        UUID sessB = createSession(resJwt, TENANT_A, "ADV_APSAA_7102");
        UUID sessTB = createSession(resJwt, tenantB, "ADV_APSAA_7201");

        linkPatientUser(adminJwt, TENANT_A, patAId, patAUserId);
        linkPatientUser(adminJwt, TENANT_A, patBId, patBUserId);
        linkPatientUser(adminJwt, tenantB, patTBId, patTenantBUserId);
        grantConsent(resJwt, TENANT_A, patAId);
        grantConsent(resJwt, TENANT_A, patBId);
        grantConsent(adminJwt, tenantB, patTBId);

        // 1. Same-tenant Patient A requesting Patient B session -> 404 without leaking Patient B pseudonym or metadata
        MvcResult crossPat = mockMvc.perform(get("/api/v1/patient/summary/sessions/" + sessB)
                        .header("Authorization", "Bearer " + patAJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("SESSION_NOT_FOUND"))
                .andReturn();
        assertThat(crossPat.getResponse().getContentAsString())
                .doesNotContain("ADV_APSAA_7102", patBId.toString(), "adv_res");

        // 2. Cross-tenant Patient A requesting Tenant B session -> 404 without leaking Tenant B info
        MvcResult crossTen = mockMvc.perform(get("/api/v1/patient/summary/sessions/" + sessTB)
                        .header("Authorization", "Bearer " + patAJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("SESSION_NOT_FOUND"))
                .andReturn();
        assertThat(crossTen.getResponse().getContentAsString())
                .doesNotContain("ADV_APSAA_7201", patTBId.toString(), tenantB.toString());

        // 3. Missing patient link -> 403 PATIENT_PORTAL_LINK_REQUIRED
        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + unlinkedJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_PORTAL_LINK_REQUIRED"));

        // 4. Revoked patient link -> 403 PATIENT_PORTAL_LINK_REQUIRED (then relink + re-grant to restore)
        mockMvc.perform(delete("/api/v1/admin/patients/" + patAId + "/user-links/" + patAUserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patAJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PATIENT_PORTAL_LINK_REQUIRED"));
        linkPatientUser(adminJwt, TENANT_A, patAId, patAUserId);
        grantConsent(resJwt, TENANT_A, patAId);

        // 5. Withdrawn consent -> 403 PORTAL_CONSENT_REQUIRED (then re-grant)
        mockMvc.perform(post("/api/v1/patient/consent/withdraw")
                        .header("Authorization", "Bearer " + patAJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("WITHDRAWN"));
        mockMvc.perform(get("/api/v1/patient/summary/sessions/" + sessA)
                        .header("Authorization", "Bearer " + patAJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PORTAL_CONSENT_REQUIRED"));
        grantConsent(resJwt, TENANT_A, patAId);

        // 6. Tenant mismatch: Tenant-B user spoofing Tenant A or Tenant-A user spoofing Tenant B
        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patTenantBJwt)
                        .header("X-Tenant-ID", TENANT_A.toString()))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/patient/summary/sessions/" + sessA)
                        .header("Authorization", "Bearer " + patTenantBJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("SESSION_NOT_FOUND"));
        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patAJwt)
                        .header("X-Tenant-ID", tenantB.toString()))
                .andExpect(status().isForbidden());

        // 7. Synthetic-patient access denied at API linking AND by V13 PostgreSQL DB trigger (defense in depth)
        mockMvc.perform(put("/api/v1/admin/patients/" + patSynthId + "/user-links/" + patSynthUserId)
                        .header("Authorization", "Bearer " + adminJwt))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("SYNTHETIC_PATIENT_PORTAL_FORBIDDEN"));
        assertThatThrownBy(() -> DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(TENANT_A, null, "adv-db-seed", Set.of("ROLE_system_admin"), null, null),
                () -> new TransactionTemplate(txManager).executeWithoutResult(s -> jdbcTemplate.update(
                        "INSERT INTO patient_user_links (patient_id, user_id, link_status) VALUES (?, ?, 'ACTIVE')",
                        patSynthId, patSynthUserId))
        ))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("ineligible for patient portal linking");
        mockMvc.perform(get("/api/v1/patient/summary")
                        .header("Authorization", "Bearer " + patASynthJwt))
                .andExpect(status().isForbidden());

        // 8. Projection exception followed by another request on same thread/connection pool restores context cleanly
        java.util.concurrent.atomic.AtomicBoolean throwFault = new java.util.concurrent.atomic.AtomicBoolean(true);
        try {
            doAnswer(inv -> {
                if (throwFault.get()) {
                    throw new IllegalStateException("Injected projection fault");
                }
                return inv.callRealMethod();
            }).when(patientRepositorySpy).findById(patAId);

            mockMvc.perform(get("/api/v1/patient/summary")
                            .header("Authorization", "Bearer " + patAJwt))
                    .andExpect(status().isInternalServerError());
            assertThat(DbContextHolder.get()).isNull();
        } finally {
            throwFault.set(false);
            Mockito.reset(patientRepositorySpy);
        }
        mockMvc.perform(get("/api/v1/patient/summary/sessions/" + sessB)
                        .header("Authorization", "Bearer " + patBJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value(sessB.toString()));
        // Patient B still cannot see Patient A session after Patient A's failed projection on same pool/thread
        mockMvc.perform(get("/api/v1/patient/summary/sessions/" + sessA)
                        .header("Authorization", "Bearer " + patBJwt))
                .andExpect(status().isNotFound());
        assertThat(DbContextHolder.get()).isNull();

        // 9. Invocation inside an outer transaction fails closed with IllegalStateException
        var patAuth = new UsernamePasswordAuthenticationToken(
                "adv_pat_a", "n/a", List.of(new SimpleGrantedAuthority("ROLE_patient")));
        DbContextHolder.runWithContextVoid(
                DbExecutionContext.authenticatedUser(TENANT_A, patAUserId, "adv_pat_a", Set.of("ROLE_patient"), null, null),
                () -> new TransactionTemplate(txManager).executeWithoutResult(status -> {
                    assertThatThrownBy(() -> summaryService.getOwnPortalSummary(patAuth))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("active outer transaction");
                    assertThatThrownBy(() -> summaryService.getOwnSessionSummary(sessA, patAuth))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("active outer transaction");
                })
        );
        assertThat(DbContextHolder.get()).isNull();
    }

    @Test
    void concurrentConsentWithdrawalBeforeProjectionCheckpointDeniesAndInFlightSnapshotRemainsBounded() throws Exception {
        String adminJwt = mintLocalToken("adv_conc_admin", "system_admin");
        String resJwt = mintLocalToken("adv_conc_res", "researcher_analyst");
        String patJwt = mintLocalToken("adv_conc_pat", "patient");
        UUID patUserId = fetchMeUserId(patJwt);

        UUID patId = createPatient(resJwt, TENANT_A, "ADV_APSAA_7301", "APSAA_V2");
        UUID sessId = createSession(resJwt, TENANT_A, "ADV_APSAA_7301");
        linkPatientUser(adminJwt, TENANT_A, patId, patUserId);
        grantConsent(resJwt, TENANT_A, patId);

        // Phase A: Withdrawal committed AFTER Step 1 (ROLE_patient) and BEFORE Step 2 projection checkpoint -> MUST DENY
        // Phase B (calls 3..4): Re-grant, then withdraw AFTER projectionReadTx REPEATABLE READ snapshot's
        // first SELECT executes inside verifyLinkAndConsentInProjectionSnapshot -> in-flight TX stays isolated!
        AtomicInteger linkCalls = new AtomicInteger(0);
        CountDownLatch afterStep1 = new CountDownLatch(1);
        CountDownLatch withdrawalCommitted = new CountDownLatch(1);
        CountDownLatch snapshotStarted = new CountDownLatch(1);
        CountDownLatch postCheckpointWithdraw = new CountDownLatch(1);

        try {
            doAnswer(inv -> {
                int n = linkCalls.incrementAndGet();
                Object result = inv.callRealMethod();
                if (n == 1) {
                    afterStep1.countDown();
                    assertThat(withdrawalCommitted.await(10, TimeUnit.SECONDS)).isTrue();
                } else if (n == 4) {
                    snapshotStarted.countDown();
                    assertThat(postCheckpointWithdraw.await(10, TimeUnit.SECONDS)).isTrue();
                }
                return result;
            }).when(patientConsentServiceSpy).findSingleActiveLinkForPatient(patUserId);

            var patAuth = new UsernamePasswordAuthenticationToken(
                    "adv_conc_pat", "n/a", List.of(new SimpleGrantedAuthority("ROLE_patient")));

            try (var pool = Executors.newSingleThreadExecutor()) {
                try {
                    Future<?> projected = pool.submit(() ->
                            DbContextHolder.runWithContext(
                                    DbExecutionContext.authenticatedUser(TENANT_A, patUserId, "adv_conc_pat", Set.of("ROLE_patient"), null, null),
                                    () -> summaryService.getOwnSessionSummary(sessId, patAuth)
                            )
                    );
                    assertThat(afterStep1.await(10, TimeUnit.SECONDS)).isTrue();

                    // Commit consent withdrawal concurrently BEFORE Step 2 projectionReadTx checkpoint executes
                    mockMvc.perform(post("/api/v1/patient/consent/withdraw")
                                    .header("Authorization", "Bearer " + patJwt))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.effectiveStatus").value("WITHDRAWN"));
                    withdrawalCommitted.countDown();

                    assertThatThrownBy(() -> projected.get(15, TimeUnit.SECONDS))
                            .hasCauseInstanceOf(ApiExceptions.ApiProblemException.class)
                            .hasMessageContaining("Active PORTAL_SUMMARY_READ consent is required");
                } finally {
                    afterStep1.countDown();
                    withdrawalCommitted.countDown();
                }
            }

            // Phase B: Re-grant, then withdraw AFTER projectionReadTx REPEATABLE READ snapshot begins ->
            // in-flight TX uses its already-authorized snapshot; subsequent call denies immediately.
            grantConsent(resJwt, TENANT_A, patId);

            try (var pool = Executors.newSingleThreadExecutor()) {
                try {
                    Future<?> inFlight = pool.submit(() ->
                            DbContextHolder.runWithContext(
                                    DbExecutionContext.authenticatedUser(TENANT_A, patUserId, "adv_conc_pat", Set.of("ROLE_patient"), null, null),
                                    () -> summaryService.getOwnSessionSummary(sessId, patAuth)
                            )
                    );
                    assertThat(snapshotStarted.await(10, TimeUnit.SECONDS)).isTrue();

                    mockMvc.perform(post("/api/v1/patient/consent/withdraw")
                                    .header("Authorization", "Bearer " + patJwt))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.effectiveStatus").value("WITHDRAWN"));
                    postCheckpointWithdraw.countDown();

                    assertThat(inFlight.get(15, TimeUnit.SECONDS)).isNotNull();
                } finally {
                    snapshotStarted.countDown();
                    postCheckpointWithdraw.countDown();
                }
            }
        } finally {
            Mockito.reset(patientConsentServiceSpy);
        }

        mockMvc.perform(get("/api/v1/patient/summary/sessions/" + sessId)
                        .header("Authorization", "Bearer " + patJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("PORTAL_CONSENT_REQUIRED"));
    }

    @Test
    void concurrentLinkRevocationMembershipRemovalAccountSuspensionAndSnapshotMetadata() throws Exception {
        String adminJwt = mintLocalToken("adv_chk_admin", "system_admin");
        String resJwt = mintLocalToken("adv_chk_res", "researcher_analyst");
        String patJwt = mintLocalToken("adv_chk_pat", "patient");
        UUID patUserId = fetchMeUserId(patJwt);

        UUID patId = createPatient(resJwt, TENANT_A, "ADV_APSAA_7401", "APSAA_V2");
        createSession(resJwt, TENANT_A, "ADV_APSAA_7401");
        linkPatientUser(adminJwt, TENANT_A, patId, patUserId);
        grantConsent(resJwt, TENANT_A, patId);

        var patAuth = new UsernamePasswordAuthenticationToken(
                "adv_chk_pat", "n/a", List.of(new SimpleGrantedAuthority("ROLE_patient")));

        // Helper runner: pauses strictly AFTER Step 1 (ROLE_patient readTx) finishes and strictly BEFORE
        // Step 2 (projectionReadTx ISOLATION_REPEATABLE_READ) begins its DB snapshot.
        java.util.function.BiConsumer<Runnable, java.util.function.Consumer<com.somnisense.advanced.web.ApiDtos.PatientPortalSummaryResponse>> runWithPreCheckpointMutation =
                (concurrentMutation, onSuccess) -> {
                    java.util.concurrent.atomic.AtomicBoolean trapNextProjection = new java.util.concurrent.atomic.AtomicBoolean(true);
                    CountDownLatch beforeProjectionCheckpoint = new CountDownLatch(1);
                    CountDownLatch mutationCommitted = new CountDownLatch(1);
                    try {
                        doAnswer(inv -> {
                            TransactionDefinition def = inv.getArgument(0);
                            if (def != null
                                    && def.getIsolationLevel() == TransactionDefinition.ISOLATION_REPEATABLE_READ
                                    && trapNextProjection.compareAndSet(true, false)) {
                                beforeProjectionCheckpoint.countDown();
                                assertThat(mutationCommitted.await(10, TimeUnit.SECONDS)).isTrue();
                            }
                            return inv.callRealMethod();
                        }).when(txManager).getTransaction(any());

                        try (var pool = Executors.newSingleThreadExecutor()) {
                            try {
                                Future<com.somnisense.advanced.web.ApiDtos.PatientPortalSummaryResponse> future = pool.submit(() ->
                                        DbContextHolder.runWithContext(
                                                DbExecutionContext.authenticatedUser(TENANT_A, patUserId, "adv_chk_pat", Set.of("ROLE_patient"), null, null),
                                                () -> summaryService.getOwnPortalSummary(patAuth)
                                        )
                                );
                                assertThat(beforeProjectionCheckpoint.await(10, TimeUnit.SECONDS)).isTrue();
                                concurrentMutation.run();
                                mutationCommitted.countDown();
                                var resp = future.get(15, TimeUnit.SECONDS);
                                onSuccess.accept(resp);
                            } catch (Exception ex) {
                                if (ex instanceof java.util.concurrent.ExecutionException ee && ee.getCause() instanceof RuntimeException re) {
                                    throw re;
                                }
                                throw new RuntimeException(ex);
                            } finally {
                                beforeProjectionCheckpoint.countDown();
                                mutationCommitted.countDown();
                            }
                        }
                    } finally {
                        trapNextProjection.set(false);
                        Mockito.reset(txManager);
                    }
                };

        // 1. Concurrent link revocation committed BEFORE projection checkpoint denies with PATIENT_PORTAL_LINK_REQUIRED
        assertThatThrownBy(() -> runWithPreCheckpointMutation.accept(() -> {
            try {
                mockMvc.perform(delete("/api/v1/admin/patients/" + patId + "/user-links/" + patUserId)
                                .header("Authorization", "Bearer " + adminJwt))
                        .andExpect(status().isNoContent());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, r -> { throw new AssertionError("Expected link revocation denial"); }))
                .isInstanceOf(ApiExceptions.ApiProblemException.class)
                .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                .isEqualTo("PATIENT_PORTAL_LINK_REQUIRED");

        linkPatientUser(adminJwt, TENANT_A, patId, patUserId);

        // 2. Concurrent tenant membership removal BEFORE projection checkpoint denies with TENANT_MEMBERSHIP_REQUIRED
        assertThatThrownBy(() -> runWithPreCheckpointMutation.accept(() -> {
            try {
                mockMvc.perform(delete("/api/v1/admin/tenants/" + TENANT_A + "/memberships/" + patUserId + "/patient")
                                .header("Authorization", "Bearer " + adminJwt))
                        .andExpect(status().isNoContent());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, r -> { throw new AssertionError("Expected tenant membership denial"); }))
                .isInstanceOf(ApiExceptions.ApiProblemException.class)
                .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                .isEqualTo("TENANT_MEMBERSHIP_REQUIRED");

        grantMembership(adminJwt, TENANT_A, patUserId, "patient");

        // 3. Concurrent user account suspension BEFORE projection checkpoint denies with ACCOUNT_NOT_ACTIVE
        assertThatThrownBy(() -> runWithPreCheckpointMutation.accept(() -> {
            try {
                mockMvc.perform(patch("/api/v1/admin/users/" + patUserId + "/status")
                                .header("Authorization", "Bearer " + adminJwt)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"accountStatus\":\"SUSPENDED\"}"))
                        .andExpect(status().isOk());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, r -> { throw new AssertionError("Expected account suspension denial"); }))
                .isInstanceOf(ApiExceptions.ApiProblemException.class)
                .extracting(ex -> ((ApiExceptions.ApiProblemException) ex).getErrorCode())
                .isEqualTo("ACCOUNT_NOT_ACTIVE");

        mockMvc.perform(patch("/api/v1/admin/users/" + patUserId + "/status")
                        .header("Authorization", "Bearer " + adminJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountStatus\":\"ACTIVE\"}"))
                .andExpect(status().isOk());

        // 4. Concurrent newer consent policy granted BEFORE projection checkpoint populates snapshot metadata cleanly
        runWithPreCheckpointMutation.accept(() -> {
            try {
                mockMvc.perform(post("/api/v1/patients/" + patId + "/consent")
                                .header("Authorization", "Bearer " + resJwt)
                                .header("X-Tenant-ID", TENANT_A.toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"eventType\":\"GRANTED\",\"policyVersion\":\"adv-portal-v2\"}"))
                        .andExpect(status().isCreated());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, resp -> {
            assertThat(resp.consentPolicyVersion()).isEqualTo("adv-portal-v2");
            assertThat(resp.consentGrantedAt()).isNotNull();
            assertThat(resp.patientPseudonym()).isEqualTo("ADV_APSAA_7401");
        });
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
                                {"oidcIssuer":"%s","oidcSubject":"%s","displayName":"%s"}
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
                                  "durationSeconds": 90.0
                                }
                                """.formatted(pseudonym)))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("sessionId").asText());
    }

    private void linkPatientUser(String adminJwt, UUID tenantId, UUID patientId, UUID userId) throws Exception {
        mockMvc.perform(put("/api/v1/admin/patients/" + patientId + "/user-links/" + userId)
                        .header("Authorization", "Bearer " + adminJwt)
                        .header("X-Tenant-ID", tenantId.toString()))
                .andExpect(status().isOk());
    }

    private void grantConsent(String actorJwt, UUID tenantId, UUID patientId) throws Exception {
        mockMvc.perform(post("/api/v1/patients/" + patientId + "/consent")
                        .header("Authorization", "Bearer " + actorJwt)
                        .header("X-Tenant-ID", tenantId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"GRANTED\",\"policyVersion\":\"adv-portal-v1\"}"))
                .andExpect(status().isCreated());
    }
}
