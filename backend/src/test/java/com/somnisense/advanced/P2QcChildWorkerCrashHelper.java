package com.somnisense.advanced;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;

/**
 * Isolated helper JVM invoked via ProcessBuilder in {@link P2QcStage2QualificationTest}
 * to exercise real OS process termination ({@code Process.destroyForcibly()} / SIGKILL)
 * after committing durable queue claim and optional mid-inference / GPU-lease state.
 */
public final class P2QcChildWorkerCrashHelper {

    private P2QcChildWorkerCrashHelper() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 6) {
            System.err.println("Usage: P2QcChildWorkerCrashHelper <jdbcUrl> <user> <pass> <storageRoot> <tenantId> <mode>");
            System.exit(2);
        }
        String jdbcUrl = args[0];
        String user = args[1];
        String pass = args[2];
        Path storageRoot = Path.of(args[3]);
        UUID tenantId = UUID.fromString(args[4]);
        String mode = args[5];

        String workerId = "child-crash-worker-" + ProcessHandle.current().pid();
        UUID runId;
        UUID sessionId;
        int attemptCount;
        long fencingGen;
        UUID workerToken = UUID.randomUUID();
        UUID gpuToken = null;

        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, pass)) {
            conn.setAutoCommit(false);
            bindWorkerContext(conn, tenantId);

            try (PreparedStatement sel = conn.prepareStatement(
                    "SELECT pr.run_id, pr.session_id, pr.attempt_count, pr.fencing_generation "
                            + "FROM public.prediction_runs pr "
                            + "WHERE pr.job_status = 'QUEUED' "
                            + "  AND pr.attempt_count < pr.max_attempts "
                            + "  AND (pr.worker_lease_token IS NULL "
                            + "       OR (pr.lease_expires_at IS NOT NULL AND pr.lease_expires_at < pg_catalog.clock_timestamp())) "
                            + "ORDER BY pr.created_at ASC, pr.run_id ASC "
                            + "FOR UPDATE OF pr SKIP LOCKED LIMIT 1");
                 ResultSet rs = sel.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("No claimable run available for child process");
                }
                runId = rs.getObject(1, UUID.class);
                sessionId = rs.getObject(2, UUID.class);
                attemptCount = rs.getInt(3) + 1;
                long currentGen = rs.getObject(4) != null ? rs.getLong(4) : 0L;
                fencingGen = currentGen + 1L;
            }

            try (PreparedStatement upd = conn.prepareStatement(
                    "UPDATE public.prediction_runs "
                            + "SET worker_id = ?, worker_lease_token = ?, "
                            + "    claimed_at = pg_catalog.clock_timestamp(), "
                            + "    lease_expires_at = pg_catalog.clock_timestamp() + interval '60 seconds', "
                            + "    heartbeat_at = pg_catalog.clock_timestamp(), "
                            + "    attempt_count = ?, fencing_generation = ? "
                            + "WHERE run_id = ? AND job_status = 'QUEUED'")) {
                upd.setString(1, workerId);
                upd.setObject(2, workerToken);
                upd.setInt(3, attemptCount);
                upd.setLong(4, fencingGen);
                upd.setObject(5, runId);
                if (upd.executeUpdate() != 1) {
                    throw new IllegalStateException("Failed to claim run in child process");
                }
            }

            if ("CRASH_MID_INFERENCE".equals(mode)) {
                gpuToken = acquireGpuLease(conn, workerId + ":run:" + runId);
                try (PreparedStatement gucs = conn.prepareStatement(
                        "SELECT pg_catalog.set_config('somnisense.worker_lease_token', ?, true), "
                                + "pg_catalog.set_config('somnisense.fencing_generation', ?, true)")) {
                    gucs.setString(1, workerToken.toString());
                    gucs.setString(2, Long.toString(fencingGen));
                    gucs.executeQuery();
                }
                try (PreparedStatement stage = conn.prepareStatement(
                        "UPDATE public.prediction_runs SET job_status = 'INFERRING' "
                                + "WHERE run_id = ? AND worker_lease_token = ? AND fencing_generation = ?")) {
                    stage.setObject(1, runId);
                    stage.setObject(2, workerToken);
                    stage.setLong(3, fencingGen);
                    if (stage.executeUpdate() != 1) {
                        throw new IllegalStateException("Failed to transition child run to INFERRING");
                    }
                }
                String stagingKey = "sessions/" + sessionId + "/runs/" + runId
                        + "/attempts/" + attemptCount + "_" + fencingGen + "_" + workerToken + ".npz";
                Path stagingFile = storageRoot.resolve(stagingKey);
                Files.createDirectories(stagingFile.getParent());
                Files.write(stagingFile, "child-mid-inference-partial-staging".getBytes(StandardCharsets.UTF_8));
            }

            conn.commit();
        }

        System.out.println("CHILD_READY:" + runId + ":" + sessionId + ":" + attemptCount + ":" + fencingGen
                + ":" + workerToken + (gpuToken != null ? ":" + gpuToken : ""));
        System.out.flush();

        // Hold alive until parent sends forcible termination (SIGKILL on Unix / TerminateProcess on Windows)
        Thread.sleep(120_000L);
    }

    private static void bindWorkerContext(Connection conn, UUID tenantId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT "
                        + "pg_catalog.set_config('somnisense.tenant_id', ?, true), "
                        + "pg_catalog.set_config('somnisense.actor_user_id', '', true), "
                        + "pg_catalog.set_config('somnisense.actor_subject', 'child-crash-worker', true), "
                        + "pg_catalog.set_config('somnisense.actor_roles', 'ROLE_system_worker', true), "
                        + "pg_catalog.set_config('somnisense.actor_issuer', 'somnisense-internal', true), "
                        + "pg_catalog.set_config('somnisense.actor_external_sub', 'child-crash-worker', true)")) {
            ps.setString(1, tenantId.toString());
            ps.executeQuery();
        }
    }

    private static UUID acquireGpuLease(Connection conn, String ownerId) throws Exception {
        long currentGen;
        try (PreparedStatement sel = conn.prepareStatement(
                "SELECT fencing_generation FROM public.inference_resource_leases "
                        + "WHERE resource_key = 'primary_cuda_gpu' "
                        + "  AND (lease_token IS NULL OR (expires_at IS NOT NULL AND expires_at < pg_catalog.clock_timestamp())) "
                        + "FOR UPDATE SKIP LOCKED");
             ResultSet rs = sel.executeQuery()) {
            if (!rs.next()) {
                throw new IllegalStateException("GPU lease unavailable in child process");
            }
            currentGen = rs.getLong(1);
        }
        UUID token = UUID.randomUUID();
        try (PreparedStatement upd = conn.prepareStatement(
                "UPDATE public.inference_resource_leases "
                        + "SET owner_id = ?, lease_token = ?, fencing_generation = ?, "
                        + "    acquired_at = pg_catalog.clock_timestamp(), "
                        + "    heartbeat_at = pg_catalog.clock_timestamp(), "
                        + "    expires_at = pg_catalog.clock_timestamp() + interval '60 seconds' "
                        + "WHERE resource_key = 'primary_cuda_gpu' AND fencing_generation = ?")) {
            upd.setString(1, ownerId);
            upd.setObject(2, token);
            upd.setLong(3, currentGen + 1L);
            upd.setLong(4, currentGen);
            if (upd.executeUpdate() != 1) {
                throw new IllegalStateException("Failed to acquire GPU lease in child process");
            }
        }
        return token;
    }
}
