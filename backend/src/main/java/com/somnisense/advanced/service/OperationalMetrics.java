package com.somnisense.advanced.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/** Fixed-name, fixed-label process metrics. Never attach domain or request identifiers. */
@Component
public final class OperationalMetrics {
    private static final Set<String> STORAGE_OPERATIONS = Set.of("stage", "commit", "promote", "verify", "read", "delete", "exists", "inspect");
    private final MeterRegistry registry;
    private final AtomicReference<QueueSnapshot> queueSnapshot =
            new AtomicReference<>(new QueueSnapshot(0L, 0L));
    private final AtomicLong gpuActive = new AtomicLong();

    public OperationalMetrics(MeterRegistry registry) {
        this.registry = registry;
        registry.gauge("somnisense.queue.depth", queueSnapshot, value -> value.get().depth());
        registry.gauge("somnisense.queue.oldest.age", queueSnapshot, value -> value.get().oldestAgeMillis() / 1000.0);
        registry.gauge("somnisense.gpu.execution.active", gpuActive);
        registry.gauge("somnisense.gpu.execution.max", this, ignored -> 1.0);
    }

    public void queueSnapshot(long depth, long oldestAgeMillis) {
        queueSnapshot.set(new QueueSnapshot(Math.max(0L, depth), Math.max(0L, oldestAgeMillis)));
    }

    private record QueueSnapshot(long depth, long oldestAgeMillis) { }

    public void gpuLeaseOutcome(String outcome) {
        boundedCounter("somnisense.gpu.lease.outcomes", "outcome", outcome, Set.of("acquired", "busy", "expired", "recovered", "recovery_empty", "failed"));
    }

    public void gpuActive(boolean active) { gpuActive.set(active ? 1L : 0L); }

    public void inference(Duration duration, boolean success) {
        Timer.builder("somnisense.inference.duration").tag("outcome", success ? "success" : "error").register(registry)
                .record(duration == null ? Duration.ZERO : duration);
    }

    public void storage(String operation, Duration duration, long bytes, boolean success) {
        if (!STORAGE_OPERATIONS.contains(operation)) return;
        Timer.builder("somnisense.storage.operation.duration").tag("operation", operation)
                .tag("outcome", success ? "success" : "error").register(registry)
                .record(duration == null ? Duration.ZERO : duration);
        if (bytes > 0) Counter.builder("somnisense.storage.bytes").tag("operation", operation).register(registry).increment(bytes);
        if (!success) Counter.builder("somnisense.storage.failures").tag("operation", operation).register(registry).increment();
    }

    private void boundedCounter(String name, String key, String value, Set<String> allowed) {
        String safe = allowed.contains(value) ? value : "failed";
        Counter.builder(name).tag(key, safe).register(registry).increment();
    }
}
