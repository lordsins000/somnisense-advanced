package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;

import com.somnisense.advanced.web.RequestCorrelation;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class RequestCorrelationTest {
    @Test
    void normalizesInvalidIdsAndPropagatesCurrentOpaqueId() {
        String valid = "123e4567-e89b-12d3-a456-426614174000";
        assertThat(RequestCorrelation.normalize(valid)).isEqualTo(valid);
        for (String invalid : new String[] {null, "req-123", "bad id", "x".repeat(65), "Bearer secret"}) {
            String generated = RequestCorrelation.normalize(invalid);
            assertThat(generated).matches("[0-9a-f-]{36}");
        }
        MDC.put(RequestCorrelation.MDC_KEY, valid);
        try {
            assertThat(RequestCorrelation.currentOrCreate()).isEqualTo(valid);
        } finally {
            MDC.remove(RequestCorrelation.MDC_KEY);
        }
    }
}
