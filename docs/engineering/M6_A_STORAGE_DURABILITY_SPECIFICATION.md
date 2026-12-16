# M6-A Storage Durability Specification

**Status:** Proposed M6-A specification, based on read-only inspection of the current implementation. This document does not approve an object-store implementation, cleanup job, database change, or production deployment.

**Scope:** Backend blob staging, validation, filesystem commit, verified artifact promotion, integrity checks, failure handling, and their interaction with PostgreSQL metadata. The filesystem adapter remains the default and `BlobStoragePort` remains unchanged.

## 1. Current storage contract and lifecycle

`BlobStoragePort` defines `stageValidatedStream`, `commitStagedBlob`, `discardStagedBlob`, `deleteCommittedBlob`, `promoteVerifiedBlob`, `verifySha256`, `openReadStream`, `exists`, and `inspectVerifiedAsset`. The active adapter is `LocalFilesystemBlobStorageAdapter`, rooted at configured `SOMNISENSE_STORAGE_ROOT`. It creates a private `.staging` directory under that root. Application metadata stores logical keys, not host paths.

1. **Stage:** `stageValidatedStream` creates a unique temporary file under `.staging`, copies the input in 64 KiB chunks, enforces `maxBytes`, computes SHA-256 over the copied bytes, rejects empty payloads, closes the output stream, and calls the supplied validator against the staged path. On validation, size, or I/O failure it attempts to delete the temporary file. That cleanup is best effort; deletion errors are ignored.
2. **Validate:** The caller-supplied validator runs before a `StagedBlob` is returned. The record carries the staging path, computed SHA-256, byte count, and extracted sample rate. The adapter does not itself retain or later recheck a validator result.
3. **Commit:** `commitStagedBlob` validates the logical target key, creates parent directories, rejects symlinked parent segments, and requests `Files.move` with `ATOMIC_MOVE` and `REPLACE_EXISTING`. There is no ordinary-move fallback. An I/O failure is surfaced as `StorageFailureException`; the adapter does not delete the source staging file on failure.
4. **Canonical promotion:** `promoteVerifiedBlob` first streams and verifies the source key against the expected SHA-256, resolves both logical paths under the root, creates/validates the target parent, then requests the same atomic move. A checksum mismatch fails before the move. An I/O failure becomes `StorageFailureException`; no ordinary move is attempted, and the adapter itself does not remove the staging source.
5. **Read/inspect:** `openReadStream` and `inspectVerifiedAsset` verify SHA-256 before opening or passing the path onward. `exists` checks for a regular non-symlink file. These checks do not lock or snapshot a file against concurrent external modification.

Logical keys reject blank, absolute, drive-prefixed, traversal-like, empty, dot, reserved `.staging`, and invalid-character segments. The resolved path must remain beneath the canonical root, and symlink targets/parent segments are rejected. These controls are path-containment checks, not an operating-system sandbox for processes that can directly modify the storage directory.

## 2. Guarantee classification

| Property | Current status | Precise guarantee / limit |
|---|---|---|
| **Bounded streaming stage and digest calculation** | Guaranteed by code while the call completes normally | Bytes read are bounded by `maxBytes`; the digest and byte count describe the bytes written by that call. This is not a post-write re-read or a defense against another process changing the staged file afterward. |
| **Input validation before staged handle return** | Guaranteed by call sequence | A `StagedBlob` is returned only after non-empty input has been copied and the supplied validator returns. The validator's semantic coverage depends on the caller. |
| **Logical-key containment and symlink rejection** | Guaranteed by code-level path checks | Keys are normalized and constrained below the resolved storage root; symlink path segments and symlink leaf targets are rejected at the time of checks. External mutation can create time-of-check/time-of-use races. |
| **SHA-256 tamper detection** | Guaranteed at verification time if the expected digest is trustworthy | Reads/promotion are rejected when the current file digest differs from the supplied digest. Integrity is not authenticity: a party able to change both file and trusted metadata/digest can replace content. |
| **Atomic visibility of successful move** | Conditional on filesystem/provider support | Both commit and promotion request `ATOMIC_MOVE`; if the move succeeds atomically, readers see the namespace transition as a whole. If unsupported or another I/O error occurs, the operation fails closed. No fallback weakens the move. |
| **Replacement of an existing target with `ATOMIC_MOVE`** | Provider-specific | Java specifies that when `ATOMIC_MOVE` is used, handling of an existing target is implementation-specific; `REPLACE_EXISTING` may not force replacement on every provider. Existing-target replacement must be qualified on each supported filesystem. |
| **Crash/power-loss durability** | Unsupported / unproven | The adapter does not call `FileChannel.force`, fsync the file or parent directory, or otherwise establish persistence across kernel crash, power loss, controller cache loss, or storage failure. Stream close and successful rename are not fsync guarantees. |
| **Deletion and cleanup completion** | Best effort only | `discardStagedBlob` and `deleteCommittedBlob` suppress I/O failures. Callers cannot infer successful deletion from return. The adapter performs no reference, lease, lifecycle, audit, or retention checks. |

**A1 targeted test evidence (Windows PowerShell, December 12, 2026):** `FilesystemBlobStorageContractTest` 5 passed; `AtomicFilesystemPromotionTest` 3 passed; `M5Stage3BDurableQueueUnitTest` 3 passed. Maven reported `BUILD SUCCESS` in 4.789 seconds, with 11 passed, 0 failures, 0 errors, and 0 skipped. This verifies those targeted test cases on that host. It does not prove behavior on every filesystem/provider, power-loss or crash durability, fsync persistence, cross-resource atomicity, or untested failure modes; those guarantees remain unproven as described above.

## 3. SHA-256 and tamper detection

Stage computes SHA-256 while copying the request stream. Callers persist that digest with metadata. `verifySha256` rereads the current file in chunks and compares digest bytes using `MessageDigest.isEqual`; invalid or absent expected digests, missing/nonregular files, I/O errors, and mismatches return `false`. `openReadStream`, `inspectVerifiedAsset`, and `promoteVerifiedBlob` convert failed verification into a checksum failure.

For ingest, `StreamIngestService` uses the staged digest, size, and extracted sample rate in the `stream_assets` row and checks the digest for replay/conflict decisions. Inference orchestration checks input and output digests; durable result publication checks the output digest through promotion before recording canonical output metadata.

**Gaps:** The stage digest is not recomputed by `commitStagedBlob`. Promotion verifies then moves by path, so a concurrent writer with filesystem access could mutate the file between verification and move. Read methods likewise verify and then reopen/pass the path, leaving a TOCTOU window. There is no immutable filesystem permission model enforced by the adapter after commit.

## 4. Failure, retry, and recovery semantics

- **Stage validation or input failure:** The operation throws; it attempts to remove its temporary `.staging/ingest_*.tmp` file. A crash or failed cleanup may leave a temporary file; no automatic sweeper is implemented.
- **Commit/promotion failure:** The adapter throws a storage failure and does not attempt ordinary move. For `AtomicMoveNotSupportedException`, no move is performed; the A1 test verifies preservation of staging and an existing canonical target for the injected unsupported-move case. For other I/O failures, do not infer filesystem state from the exception: inspect/reconcile before retrying, because provider-specific failure behavior is not established by the targeted tests. Callers should not assume cleanup occurred.
- **Checksum mismatch:** Promotion fails before moving, preserving the staged source and leaving the target untouched by that call. `verifySha256` returns false; read APIs fail closed.
- **Retry:** There is no storage-level idempotency token or retry protocol. A caller may retry with the same staged path only if it remains present and still verifies. Repeated promotion after a successful move will fail because the source key no longer exists. Ingestion handles duplicate stream semantics at the service/metadata layer; promotion itself uses replace semantics when supported by the filesystem.
- **Deletion:** `deleteCommittedBlob` silently ignores runtime and I/O exceptions. A successful method return is not proof of deletion. Cleanup failures may leave artifacts.
- **Recovery:** Startup queue recovery reconciles database job/lease states, not the filesystem namespace. It does not scan or reconcile arbitrary canonical objects, `.staging` files, or `attempts/` artifacts.

## 5. Database/filesystem consistency and orphans

PostgreSQL metadata and filesystem operations are not a single transaction.

- **Stream ingest:** `StreamIngestService` atomically commits the staged file to its logical key during a SQL transaction, then persists `stream_assets` metadata. If SQL work fails after file commit, the service attempts compensating deletion and also discards the original staged handle. A process crash between file commit and SQL commit can leave an unreferenced committed file. Compensation deletion is best effort.
- **Inference result:** `DurableInferenceQueueService.publishVerifiedResultAndComplete` checks the run lease, promotes the staged `.npz` to its canonical key, then writes event/run/session metadata in the database transaction. A crash or SQL failure after file promotion can leave a canonical-path object with missing/nonterminal database reference, or a DB transaction whose file side effect already happened. Database rollback cannot roll back the filesystem move.
- **Known M5 condition:** Crash-interrupted inference can leave unpromoted files under `sessions/{sessionId}/runs/{runId}/attempts/`; M5 acceptance states these are ignored by canonical reads and have no automated garbage collection.

No general filesystem inventory, database-reference reconciliation, active lease/job check, or automatic orphan deletion is implemented. M6-A reconciliation must be designed separately with dry-run inventory, age thresholds, active-reference checks, database-reference verification, audit records, and a safe recovery path before any deletion is enabled. This specification does not authorize or implement that mechanism.

## 6. Deletion, retention, and active references

`deleteCommittedBlob` accepts a logical key and attempts path-contained deletion, but it has no database-reference or active-run guard, retention policy, tombstone, authorization, or audit behavior. Authorization and lifecycle decisions belong to callers; they are not guaranteed by `BlobStoragePort`. A caller must not treat the adapter as safe for deleting arbitrary referenced blobs. The adapter has no automatic retention or garbage-collection mechanism. Existing M5 records confirm orphaned inference attempts can accumulate.

Storage metadata and backups must remain paired: the database alone does not restore blob contents, and blob files alone do not restore their relational ownership, digest, or lifecycle metadata. Existing database backup documentation already notes that app storage must be restored alongside the database dump.

## 7. Restart and crash expectations

- A normal process restart does not remove committed files; persistence depends on the configured filesystem and host/storage behavior.
- In-memory `StagedBlob` handles are not durable job records. An interrupted process may leave `.staging` temporary files that have no automatic recovery owner.
- Attempt-specific inference files may survive a crash. Queue startup recovery changes run/lease state but does not remove files.
- Atomic move protects namespace visibility only for a successful supported move. It does not guarantee the directory entry or file data survives sudden power loss.
- Full recovery requires matching database metadata and blob files, plus a separately defined orphan/reconciliation policy.

## 8. Explicitly unsupported guarantees and open gaps

Current implementation does **not** guarantee fsync/power-loss durability, cross-filesystem atomicity, universal atomic replacement of existing targets, protection from privileged/direct filesystem mutation, race-free verify-then-open/promote, atomic database-plus-filesystem commit, automatic orphan reconciliation, successful deletion, retention enforcement, encryption-at-rest/KMS, replication, or off-device disaster recovery.

Before claiming stronger durability, M6-A follow-up work must specify and qualify the supported filesystem(s), atomic replacement behavior, file/parent sync policy, concurrent-modification controls, cross-resource reconciliation, active-reference-aware deletion, retention, and backup/restore procedures. No object-store behavior is implied by `BlobStoragePort` alone.

## 9. Evidence references

- Implementation: `backend/src/main/java/com/somnisense/advanced/storage/BlobStoragePort.java`, `LocalFilesystemBlobStorageAdapter.java`, and `backend/src/main/java/com/somnisense/advanced/service/StreamIngestService.java`, `DurableInferenceQueueService.java`.
- Contract tests: `backend/src/test/java/com/somnisense/advanced/FilesystemBlobStorageContractTest.java`, `backend/src/test/java/com/somnisense/advanced/storage/AtomicFilesystemPromotionTest.java`, and `M5Stage3BDurableQueueUnitTest.java`.
- Existing operational evidence: `docs/milestones/integration/M5_STAGE5F_FINAL_ACCEPTANCE_REPORT.md`, `M5_STAGE5E_RESILIENCE_FAILURE_TEST_REPORT.md`, and `docs/engineering/DATABASE_BACKUP_AND_RESTORE_RUNBOOK.md`.

