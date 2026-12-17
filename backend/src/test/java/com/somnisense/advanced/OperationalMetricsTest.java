package com.somnisense.advanced;

import static org.assertj.core.api.Assertions.assertThat;

import com.somnisense.advanced.service.OperationalMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class OperationalMetricsTest {
    @Test
    void registersBoundedOperationalMetricsWithoutDomainLabels() {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new OperationalMetrics(registry);
            metrics.queueSnapshot(4, 12_500);
            metrics.gpuLeaseOutcome("acquired");
            metrics.gpuLeaseOutcome("busy");
            metrics.gpuActive(true);
            metrics.inference(Duration.ofMillis(900), true);
            metrics.storage("stage", Duration.ofMillis(20), 128, true);
            metrics.storage("not-an-operation", Duration.ofMillis(1), 1, false);

            assertThat(registry.get("somnisense.queue.depth").gauge().value()).isEqualTo(4.0);
            assertThat(registry.get("somnisense.queue.oldest.age").gauge().value()).isEqualTo(12.5);
            assertThat(registry.get("somnisense.gpu.execution.active").gauge().value()).isEqualTo(1.0);
            assertThat(registry.get("somnisense.gpu.execution.max").gauge().value()).isEqualTo(1.0);
            assertThat(registry.get("somnisense.gpu.lease.outcomes").tag("outcome", "acquired").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("somnisense.inference.duration").tag("outcome", "success").timer().count()).isEqualTo(1L);
            assertThat(registry.get("somnisense.storage.bytes").tag("operation", "stage").counter().count()).isEqualTo(128.0);
            assertThat(registry.getMeters().stream().flatMap(meter -> meter.getId().getTags().stream())
                    .map(tag -> tag.getKey()).toList())
                    .doesNotContain("patient", "tenant", "session", "run", "request", "playback");
        } finally {
            registry.close();
        }
    }

    @Test
    void concurrentQueueSnapshotsKeepFixedMetricCardinality() throws Exception {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new OperationalMetrics(registry);
            int workers = 8;
            var start = new CountDownLatch(1);
            var done = new CountDownLatch(workers);
            var executor = Executors.newFixedThreadPool(workers);
            try {
                for (int worker = 0; worker < workers; worker++) {
                    final int value = worker;
                    executor.execute(() -> {
                        try {
                            start.await();
                            for (int i = 0; i < 2_000; i++) {
                                metrics.queueSnapshot(value, value * 1_000L);
                            }
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        } finally {
                            done.countDown();
                        }
                    });
                }
                start.countDown();
                assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                executor.shutdownNow();
            }
            assertThat(registry.getMeters()).hasSize(4);
            assertThat(registry.getMeters().stream().flatMap(m -> m.getId().getTags().stream())
                    .map(tag -> tag.getKey()).toList()).doesNotContain("tenant", "session", "patient");
        } finally {
            registry.close();
        }
    }
}
