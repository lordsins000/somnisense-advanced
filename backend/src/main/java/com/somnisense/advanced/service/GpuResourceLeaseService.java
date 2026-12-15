package com.somnisense.advanced.service;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.security.DbContextHolder;
import com.somnisense.advanced.security.DbExecutionContext;
import com.somnisense.advanced.web.TelemetryLog;
import jakarta.persistence.EntityManager;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * M5 Stage 3C singleton GPU resource lease coordinator backed by V13 {@code public.inference_resource_leases}.
 * Ensures only one backend worker holds {@code primary_cuda_gpu} at a time via monotonic fencing generations
 * and transaction-local {@code somnisense.gpu_lease_token} verification.
 */
@Service
public class GpuResourceLeaseService {

    private static final Logger log = LoggerFactory.getLogger(GpuResourceLeaseService.class);

    public static final String PRIMARY_CUDA_GPU_KEY = "primary_cuda_gpu";
    public static final Duration DEFAULT_LEASE_DURATION = Duration.ofSeconds(60);
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(20);

    public record GpuLeaseHandle(
            UUID tenantId,
            String ownerId,
            UUID leaseToken,
            long fencingGeneration,
            Instant acquiredAt,
            Instant expiresAt
    ) {
    }

    public record GpuLeaseSnapshot(
            String resourceKey,
            String ownerId,
            UUID leaseToken,
            long fencingGeneration,
            Instant acquiredAt,
            Instant heartbeatAt,
            Instant expiresAt
    ) {
    }

    public static final class StaleGpuLeaseException extends RuntimeException {
        public StaleGpuLeaseException(String message) {
            super(message);
        }
    }

    private final EntityManager entityManager;
    private final AuditService auditService;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;
    private volatile OperationalMetrics operationalMetrics;

    @Autowired
    public GpuResourceLeaseService(
            EntityManager entityManager,
            AuditService auditService,
            PlatformTransactionManager txManager
    ) {
        this.entityManager = entityManager;
        this.auditService = auditService;
        this.writeTx = new TransactionTemplate(txManager);
        this.writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx.setReadOnly(true);
    }

    @Autowired(required = false)
    public void setOperationalMetrics(OperationalMetrics operationalMetrics) {
        this.operationalMetrics = operationalMetrics;
    }

    public Optional<GpuLeaseHandle> tryAcquire(UUID tenantId, String ownerId, Duration leaseDuration) {
        if (tenantId == null || ownerId == null || ownerId.isBlank()) {
            throw new IllegalArgumentException("tenantId and non-blank ownerId are required to acquire GPU lease.");
        }
        String normalizedOwner = ownerId.trim();
        long leaseSeconds = Math.max(1L, leaseDuration != null ? leaseDuration.toSeconds() : DEFAULT_LEASE_DURATION.toSeconds());

        Optional<GpuLeaseHandle> result;
        try {
            result = DbContextHolder.runWithContext(DbExecutionContext.systemWorker(tenantId), () ->
                writeTx.execute(status -> {
                    @SuppressWarnings("unchecked")
                    List<Object[]> candidates = entityManager.createNativeQuery(
                                    "SELECT lease_token, fencing_generation "
                                            + "FROM public.inference_resource_leases "
                                            + "WHERE resource_key = :resourceKey "
                                            + "  AND (lease_token IS NULL "
                                            + "       OR (expires_at IS NOT NULL AND expires_at < pg_catalog.clock_timestamp())) "
                                            + "FOR UPDATE SKIP LOCKED")
                            .setParameter("resourceKey", PRIMARY_CUDA_GPU_KEY)
                            .getResultList();

                    if (candidates == null || candidates.isEmpty()) {
                        return Optional.empty();
                    }

                    Object[] row = candidates.get(0);
                    long currentGen = row[1] != null ? ((Number) row[1]).longValue() : 0L;
                    long nextGen = currentGen + 1L;
                    UUID newLeaseToken = UUID.randomUUID();

                    Object[] updated = (Object[]) entityManager.createNativeQuery(
                                    "UPDATE public.inference_resource_leases "
                                            + "SET owner_id = :ownerId, "
                                            + "    lease_token = :leaseToken, "
                                            + "    fencing_generation = :nextGen, "
                                            + "    acquired_at = pg_catalog.clock_timestamp(), "
                                            + "    heartbeat_at = pg_catalog.clock_timestamp(), "
                                            + "    expires_at = pg_catalog.clock_timestamp() + pg_catalog.make_interval(secs => :leaseSeconds) "
                                            + "WHERE resource_key = :resourceKey "
                                            + "  AND fencing_generation = :currentGen "
                                            + "RETURNING acquired_at, expires_at")
                            .setParameter("ownerId", normalizedOwner)
                            .setParameter("leaseToken", newLeaseToken)
                            .setParameter("nextGen", nextGen)
                            .setParameter("leaseSeconds", (int) Math.min(Integer.MAX_VALUE, leaseSeconds))
                            .setParameter("resourceKey", PRIMARY_CUDA_GPU_KEY)
                            .setParameter("currentGen", currentGen)
                            .getSingleResult();

                    auditService.record(
                            null,
                            "GPU_LEASE_ACQUIRED",
                            "gpu:" + PRIMARY_CUDA_GPU_KEY + ":owner:" + normalizedOwner + ":gen:" + nextGen,
                            DomainEnums.AuditOutcome.ALLOW
                    );

                    return Optional.of(new GpuLeaseHandle(
                            tenantId,
                            normalizedOwner,
                            newLeaseToken,
                            nextGen,
                            toInstant(updated[0]),
                            toInstant(updated[1])
                    ));
                }));
        } catch (RuntimeException ex) {
            if (operationalMetrics != null) operationalMetrics.gpuLeaseOutcome("failed");
            throw ex;
        }
        if (operationalMetrics != null) operationalMetrics.gpuLeaseOutcome(result.isPresent() ? "acquired" : "busy");
        return result;
    }

    public GpuLeaseHandle renewLease(GpuLeaseHandle handle, Duration leaseDuration) {
        if (handle == null) {
            throw new IllegalArgumentException("GPU lease handle is required for renewal.");
        }
        long leaseSeconds = Math.max(1L, leaseDuration != null ? leaseDuration.toSeconds() : DEFAULT_LEASE_DURATION.toSeconds());

        return DbContextHolder.runWithContext(DbExecutionContext.systemWorker(handle.tenantId()), () ->
                writeTx.execute(status -> {
                    bindGpuLeaseTokenGuc(handle.leaseToken());
                    @SuppressWarnings("unchecked")
                    List<Object> updated = entityManager.createNativeQuery(
                                    "UPDATE public.inference_resource_leases "
                                            + "SET heartbeat_at = pg_catalog.clock_timestamp(), "
                                            + "    expires_at = pg_catalog.clock_timestamp() + pg_catalog.make_interval(secs => :leaseSeconds) "
                                            + "WHERE resource_key = :resourceKey "
                                            + "  AND lease_token = :leaseToken "
                                            + "  AND fencing_generation = :fencingGen "
                                            + "  AND (expires_at IS NULL OR expires_at >= pg_catalog.clock_timestamp()) "
                                            + "RETURNING expires_at")
                            .setParameter("leaseSeconds", (int) Math.min(Integer.MAX_VALUE, leaseSeconds))
                            .setParameter("resourceKey", PRIMARY_CUDA_GPU_KEY)
                            .setParameter("leaseToken", handle.leaseToken())
                            .setParameter("fencingGen", handle.fencingGeneration())
                            .getResultList();

                    if (updated == null || updated.isEmpty()) {
                        throw new StaleGpuLeaseException("GPU lease renewal rejected for owner " + handle.ownerId());
                    }

                    return new GpuLeaseHandle(
                            handle.tenantId(),
                            handle.ownerId(),
                            handle.leaseToken(),
                            handle.fencingGeneration(),
                            handle.acquiredAt(),
                            toInstant(updated.get(0))
                    );
                }));
    }

    public void releaseLease(GpuLeaseHandle handle) {
        if (handle == null) {
            return;
        }
        DbContextHolder.runWithContextVoid(DbExecutionContext.systemWorker(handle.tenantId()), () ->
                writeTx.executeWithoutResult(status -> {
                    bindGpuLeaseTokenGuc(handle.leaseToken());
                    @SuppressWarnings("unchecked")
                    List<Object> released = entityManager.createNativeQuery(
                                    "UPDATE public.inference_resource_leases "
                                            + "SET owner_id = NULL, "
                                            + "    lease_token = NULL, "
                                            + "    acquired_at = NULL, "
                                            + "    heartbeat_at = NULL, "
                                            + "    expires_at = NULL "
                                            + "WHERE resource_key = :resourceKey "
                                            + "  AND lease_token = :leaseToken "
                                            + "  AND fencing_generation = :fencingGen "
                                            + "  AND (expires_at IS NULL OR expires_at >= pg_catalog.clock_timestamp()) "
                                            + "RETURNING fencing_generation")
                            .setParameter("resourceKey", PRIMARY_CUDA_GPU_KEY)
                            .setParameter("leaseToken", handle.leaseToken())
                            .setParameter("fencingGen", handle.fencingGeneration())
                            .getResultList();

                    if (released == null || released.isEmpty()) {
                        throw new StaleGpuLeaseException("GPU lease release rejected for owner " + handle.ownerId());
                    }

                    auditService.record(
                            null,
                            "GPU_LEASE_RELEASED",
                            "gpu:" + PRIMARY_CUDA_GPU_KEY + ":owner:" + handle.ownerId() + ":gen:" + handle.fencingGeneration(),
                            DomainEnums.AuditOutcome.ALLOW
                    );
                }));
    }

    public boolean releaseLeaseSafely(GpuLeaseHandle handle) {
        if (handle == null) {
            return false;
        }
        try {
            releaseLease(handle);
            return true;
        } catch (StaleGpuLeaseException | DataAccessException | TransactionException ex) {
            TelemetryLog.warn(log, "GPU_LEASE_RELEASE_SKIPPED", "fenced", "LEASE_EXPIRED_OR_FENCED");
            return false;
        }
    }

    public boolean recoverExpiredGpuLease() {
        return Boolean.TRUE.equals(DbContextHolder.runWithContext(DbExecutionContext.systemRecovery(null), () ->
                writeTx.execute(status -> {
                    @SuppressWarnings("unchecked")
                    List<Object> cleared = entityManager.createNativeQuery(
                                    "UPDATE public.inference_resource_leases "
                                            + "SET owner_id = NULL, "
                                            + "    lease_token = NULL, "
                                            + "    acquired_at = NULL, "
                                            + "    heartbeat_at = NULL, "
                                            + "    expires_at = NULL "
                                            + "WHERE resource_key = :resourceKey "
                                            + "  AND lease_token IS NOT NULL "
                                            + "  AND expires_at IS NOT NULL "
                                            + "  AND expires_at < pg_catalog.clock_timestamp() "
                                            + "RETURNING fencing_generation")
                            .setParameter("resourceKey", PRIMARY_CUDA_GPU_KEY)
                            .getResultList();

                    if (cleared == null || cleared.isEmpty()) {
                        if (operationalMetrics != null) operationalMetrics.gpuLeaseOutcome("recovery_empty");
                        return false;
                    }

                    long gen = ((Number) cleared.get(0)).longValue();
                    if (operationalMetrics != null) operationalMetrics.gpuLeaseOutcome("expired");
                    auditService.record(
                            null,
                            "STARTUP_EXPIRED_GPU_LEASE_RECOVERY",
                            "gpu:" + PRIMARY_CUDA_GPU_KEY + ":gen:" + gen,
                            DomainEnums.AuditOutcome.ALLOW
                    );
                    TelemetryLog.warn(log, "GPU_LEASE_RECOVERED", "success", "EXPIRED_LEASE");
                    if (operationalMetrics != null) operationalMetrics.gpuLeaseOutcome("recovered");
                    return true;
                })));
    }

    public GpuLeaseSnapshot inspectCurrentLease(UUID tenantId) {
        DbExecutionContext ctx = tenantId != null
                ? DbExecutionContext.systemWorker(tenantId)
                : DbExecutionContext.systemRecovery(null);
        return DbContextHolder.runWithContext(ctx, () ->
                readTx.execute(status -> {
                    Object[] row = (Object[]) entityManager.createNativeQuery(
                                    "SELECT resource_key, owner_id, lease_token, fencing_generation, acquired_at, heartbeat_at, expires_at "
                                            + "FROM public.inference_resource_leases "
                                            + "WHERE resource_key = :resourceKey")
                            .setParameter("resourceKey", PRIMARY_CUDA_GPU_KEY)
                            .getSingleResult();
                    return new GpuLeaseSnapshot(
                            String.valueOf(row[0]),
                            row[1] != null ? String.valueOf(row[1]) : null,
                            toUuidOrNull(row[2]),
                            ((Number) row[3]).longValue(),
                            row[4] != null ? toInstant(row[4]) : null,
                            row[5] != null ? toInstant(row[5]) : null,
                            row[6] != null ? toInstant(row[6]) : null
                    );
                }));
    }

    private void bindGpuLeaseTokenGuc(UUID leaseToken) {
        if (leaseToken == null) {
            throw new IllegalArgumentException("GPU leaseToken is required for fenced operation.");
        }
        entityManager.createNativeQuery(
                        "SELECT pg_catalog.set_config('somnisense.gpu_lease_token', :leaseToken, true)")
                .setParameter("leaseToken", leaseToken.toString())
                .getSingleResult();
    }

    private static UUID toUuidOrNull(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof UUID u) {
            return u;
        }
        return UUID.fromString(String.valueOf(value));
    }

    private static Instant toInstant(Object value) {
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant();
        }
        return Instant.parse(String.valueOf(value));
    }
}
