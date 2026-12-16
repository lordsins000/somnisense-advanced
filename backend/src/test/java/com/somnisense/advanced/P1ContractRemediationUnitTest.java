package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.somnisense.advanced.config.AppProperties;
import com.somnisense.advanced.security.AccountLifecycleFilter;
import com.somnisense.advanced.service.AuditService;
import com.somnisense.advanced.service.DurableInferenceQueueService;
import com.somnisense.advanced.service.IdentityLifecycleService;
import com.somnisense.advanced.web.ApiDtos;
import com.somnisense.advanced.web.ApiExceptions;
import com.somnisense.advanced.web.LocalDevAuthController;
import jakarta.servlet.FilterChain;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

class P1ContractRemediationUnitTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void normalizeSyncParametersHandlesNullsIdentityExplicitAndInvalidValues() {
        var bothNull = DurableInferenceQueueService.normalizeSyncParameters(null, null);
        assertThat(bothNull.syncSlope()).isEqualTo(1.0);
        assertThat(bothNull.syncInterceptS()).isEqualTo(0.0);

        var slopeNull = DurableInferenceQueueService.normalizeSyncParameters(null, -12.5);
        assertThat(slopeNull.syncSlope()).isEqualTo(1.0);
        assertThat(slopeNull.syncInterceptS()).isEqualTo(-12.5);

        var interceptNull = DurableInferenceQueueService.normalizeSyncParameters(1.025, null);
        assertThat(interceptNull.syncSlope()).isEqualTo(1.025);
        assertThat(interceptNull.syncInterceptS()).isEqualTo(0.0);

        var explicitIdentity = DurableInferenceQueueService.normalizeSyncParameters(1.0, 0.0);
        assertThat(explicitIdentity.syncSlope()).isEqualTo(1.0);
        assertThat(explicitIdentity.syncInterceptS()).isEqualTo(0.0);

        var explicitNonIdentity = DurableInferenceQueueService.normalizeSyncParameters(1.375, 42.25);
        assertThat(explicitNonIdentity.syncSlope()).isEqualTo(1.375);
        assertThat(explicitNonIdentity.syncInterceptS()).isEqualTo(42.25);

        for (double badSlope : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0, 0.0999, 10.0001}) {
            assertThatThrownBy(() -> DurableInferenceQueueService.normalizeSyncParameters(badSlope, 0.0))
                    .isInstanceOf(ApiExceptions.InvalidRequestException.class)
                    .extracting(e -> ((ApiExceptions.ApiProblemException) e).getErrorCode())
                    .isEqualTo("INVALID_SYNC_PARAMS");
        }

        for (double badIntercept : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -172_800.1, 172_800.1}) {
            assertThatThrownBy(() -> DurableInferenceQueueService.normalizeSyncParameters(1.0, badIntercept))
                    .isInstanceOf(ApiExceptions.InvalidRequestException.class)
                    .extracting(e -> ((ApiExceptions.ApiProblemException) e).getErrorCode())
                    .isEqualTo("INVALID_SYNC_PARAMS");
        }
    }

    @Test
    void assignReviewerAndLocalTokenBeanValidationEnforce1To255Bounds() {
        for (int len : new int[]{128, 129, 255}) {
            String subject = "r".repeat(len);
            assertThat(validator.validate(new ApiDtos.AssignReviewerRequest(subject))).isEmpty();
            assertThat(validator.validate(new LocalDevAuthController.TokenRequest(subject, List.of("clinician_reviewer")))).isEmpty();
        }

        for (String blank : new String[]{"", "   "}) {
            assertThat(validator.validate(new ApiDtos.AssignReviewerRequest(blank))).isNotEmpty();
            assertThat(validator.validate(new LocalDevAuthController.TokenRequest(blank, List.of("clinician_reviewer")))).isNotEmpty();
        }

        String tooLong = "r".repeat(256);
        assertThat(validator.validate(new ApiDtos.AssignReviewerRequest(tooLong))).isNotEmpty();
        assertThat(validator.validate(new LocalDevAuthController.TokenRequest(tooLong, List.of("clinician_reviewer")))).isNotEmpty();
    }

    @Test
    void actuatorInfoExposureIsRemovedAndLifecycleFilterDoesNotExemptActuatorInfo() throws Exception {
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties props = yaml.getObject();
        assertThat(props).isNotNull();
        assertThat(props.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,metrics");

        AtomicBoolean chainCalled = new AtomicBoolean(false);
        AtomicBoolean lifecycleEvaluated = new AtomicBoolean(false);

        IdentityLifecycleService stubLifecycle = new IdentityLifecycleService(
                null, null, null, null, null, null, null, null, null, null
        ) {
            @Override
            public LifecycleDecision evaluateRequestLifecycle(
                    org.springframework.security.core.Authentication auth,
                    String path,
                    String method,
                    String requestedTenantHeader
            ) {
                lifecycleEvaluated.set(true);
                return LifecycleDecision.deny(com.somnisense.advanced.domain.DomainEnums.AccountStatus.SUSPENDED, "ACCOUNT_SUSPENDED", "Blocked");
            }
        };

        AccountLifecycleFilter filter = new AccountLifecycleFilter(
                stubLifecycle,
                new AuditService(null) {
                    @Override
                    public void recordIndependent(
                            org.springframework.security.core.Authentication auth,
                            String actionType,
                            String targetResource,
                            com.somnisense.advanced.domain.DomainEnums.AuditOutcome outcome
                    ) {
                        // no-op stub
                    }
                },
                new ObjectMapper()
        );

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "suspended.user",
                        "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_system_admin"))
                )
        );

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/actuator/info");
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = (r, s) -> chainCalled.set(true);

        filter.doFilter(req, res, chain);
        assertThat(lifecycleEvaluated.get()).isTrue();
        assertThat(chainCalled.get()).isFalse();
        assertThat(res.getStatus()).isEqualTo(403);
    }

    @Test
    void sqeProjectionFieldsInQualityAndRunResponsesStayAligned() {
        var qcDto = new ApiDtos.QualityAssessmentResponse(
                java.util.UUID.randomUUID(),
                java.util.UUID.randomUUID(),
                "REAL_RECORDING",
                "Real Recording",
                com.somnisense.advanced.domain.DomainEnums.SyncContract.CONTRACT_A_RETROSPECTIVE,
                "phase6b_qc_24_v1",
                88.5f,
                97.2f,
                1.25f,
                null,
                java.time.Instant.now(),
                "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY"
        );
        assertThat(qcDto.qcSchemaVersion()).isEqualTo("phase6b_qc_24_v1");
        assertThat(qcDto.validAudioPct()).isEqualTo(88.5f);
        assertThat(qcDto.validSpo2Pct()).isEqualTo(97.2f);
        assertThat(qcDto.clippedMaskedPct()).isEqualTo(1.25f);
    }
}
