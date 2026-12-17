# SOMNISENSE ADVANCED — P3: Inference Timeline & Memory-Budget Integrity Report

**Status:** **`PASS`** (local verification complete across Python, Java Windows unit/storage/security, PostgreSQL 19 Testcontainers integration/real-runtime suites, and physical RTX 5050 CUDA smoke check)
**Branch:** `p3/inference-timeline-memory-integrity` (branched from `origin/phase2/functional-completeness` @ `e26753d0fabb30d53a5eab0a66a1a7c75ff5c017`)
**Worktree:** `C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED_P3_WT`
**Date:** `2026-12-17`

---

## 1. Scope & Problem Summary

P3 resolves P0 risks **`NEW-8`** (asymmetric multimodal timeline truncation and non-zero `sync_intercept_s` alignment) and **`NEW-9`** (early release of the audio/memory reservation prior to 4-fold inference and `.npz` serialization), plus **`P3-C`** (concurrent `/internal/v1/quality-audit` isolation while inference holds the protected GPU/memory reservation).

### Root Causes Resolved
1. **P3-A (`NEW-8`) Asymmetric Timeline Truncation:**
   - `audio_safety.py`, `quality_audit.py`, `inference_engine.py`, and `InferenceOrchestrationService.java` previously forced `n_target_1hz = n_spo2` whenever `n_spo2 > 0`, silently truncating WAV audio extending beyond `n_spo2` (e.g., `60s WAV + 10s SpO₂` truncated to `10s`) and hiding post-SpO₂ audio sample/memory workloads from Java pre-dispatch admission checks.
   - `quality_audit.py` previously computed `valid_spo2_pct` over `n_spo2` before resolving `n_target_1hz`.
   - `inference_engine.py` built `spo2_raw`, `spo2_mask`, and `spo2_cov30` of length `len(t_abs_spo2)` instead of extending unavailable trailing seconds on `[n_spo2, n_target_1hz)`.
2. **P3-B (`NEW-9`) Early Memory Reservation Exit:**
   - `inference_engine.run_runtime_inference` exited `with lease_ctx:` (`acquire_audio_memory_budget`) immediately after feature extraction, leaving `qc_matrix` assembly, all 4-fold CNN/fusion evaluations, probability aggregation, event reconstruction, and `_save_npz_atomic` unreserved.
3. **P3-C Concurrent Quality-Audit Isolation:**
   - `/internal/v1/quality-audit` previously executed unconstrained whenever `_CUDA_EXECUTION_LOCK` / `_ACTIVE_SLOT` was held by active inference, permitting CPU/RAM contention during 4-fold execution and `.npz` serialization.

---

## 2. Implemented Changes

| Workstream | Files Modified / Added | Behavior Implemented |
|---|---|---|
| **P3-A (`NEW-8`)** | `inference_service/somnisense_inference/audio_safety.py`<br>`inference_service/somnisense_inference/quality_audit.py`<br>`inference_service/somnisense_inference/inference_engine.py`<br>`backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java` | Added `resolve_canonical_target_1hz(...)` (`sync_slope > 0`, finite sync checks, `n_target_1hz = max(n_spo2, audio_end_1hz)` when `n_spo2 > 0`, `max(1, audio_end_1hz)` when audio-only). Required positive overlap on `[0, n_spo2)` when both streams exist (`422 AUDIO_TIMELINE_SPARSE_OR_DISJOINT` matching `RecordingFinalizationService`). Extended `spo2_raw` (`NaN`), `spo2_mask` (`0.0`), and causal 30s `spo2_cov30` across `n_target_1hz` without inventing SpO₂ rows; added `"spo2_partial_coverage"` to `hard_quality_masked_reasons` when `0 < valid_spo2 < n_1hz`; computed `quality_audit.valid_spo2_pct` over `n_target_1hz`. Synchronized Java `verifyAndEnforceAudioAdmissionBudget` to compute `nTarget1hz = Math.max(nSpo2, audioEnd1hz)` and enforce `spo2OverlapS > 0.0`. |
| **P3-B (`NEW-9`)** | `inference_service/somnisense_inference/inference_engine.py`<br>`inference_service/somnisense_inference/audio_safety.py` | Kept `with lease_ctx:` nested inside `with cuda_slot_ctx:` continuously through `qc_matrix`, 4-fold execution, probability aggregation, event reconstruction, and `_save_npz_atomic` publication/verification, with `finally:` release on normal completion, inference errors, serialization failures, and `BaseException`/cancellation. Added read-only `get_audio_memory_snapshot()`. |
| **P3-C** | `inference_service/somnisense_inference/gpu_admission.py`<br>`inference_service/somnisense_inference/quality_audit.py` | Added atomic mutual-exclusion admission (`acquire_quality_audit_slot()` coordinated under `_ACTIVE_STATE_LOCK` + `_CUDA_EXECUTION_LOCK` alongside `_ACTIVE_QC_COUNT`). Concurrent `/quality-audit` while `/infer` holds the protected reservation (including during `.npz` serialization) fails fast with `503 CUDA_INFERENCE_BUSY` (no unbounded blocking), and `/infer` rejects cleanly while QC is active (`<= 1` GPU concurrency, zero memory oversubscription). |
| **P3 Tests** | `inference_service/tests/test_p3_timeline_and_reservation_integrity.py` *(new)*<br>`inference_service/tests/test_timestamp_sync_and_safety.py`<br>`inference_service/tests/test_inference_and_stress_matrix.py`<br>`backend/src/test/java/com/somnisense/advanced/WorkstreamBTimestampSyncTest.java` | Added comprehensive P3-A/B/C unit/integration/concurrency tests and updated pre-P3 test expectations that asserted 20s->10s WAV truncation, 91s->90s warp truncation, and unblocked `/quality-audit` under `_CUDA_EXECUTION_LOCK`. |

---

## 3. Observed Verification Evidence

| Check / Suite | Scope & Environment | Observed Result |
|---|---|---|
| `uv lock --check --project inference_service` | `inference_service/uv.lock` | **PASS** (`exit 0`, 91 packages resolved cleanly) |
| `inference_service` pytest suite | `33` tests (`test_p3_timeline_and_reservation_integrity.py` + full existing `inference_service/tests/`) | **`33 passed` (`0` failed, `0` skipped)** |
| `simulator_service` pytest suite | `14` tests (`simulator_service/tests/`) | **`14 passed` (`0` failed, `0` skipped)** |
| Root research & simulator pytest suite | `210` tests (`tests/`) | **`210 passed` (`0` failed, `0` skipped)** |
| Windows Java unit/storage/security suite | `20` test classes (`phase2-verification.yml` Windows list incl. expanded `WorkstreamBTimestampSyncTest`) | **`113 passed` (`0` failed, `0` errors, `0` skipped)** |
| PostgreSQL 19 Testcontainers & real-runtime integration suites | `6` classes (`M1B2`, `P1ContractRemediation`, `M5Stage3C`, `M5Stage3B`, `M1C4`, `M1C5` with `P6B` bundle) | **`20 passed` (`0` failed, `0` errors, `0` skipped)** |
| Physical RTX 5050 CUDA smoke test | Real frozen `P6B_Hardened6B_DualPath_PlattCal_v1` (`8c4b01697e95153748f55a6fc8c93f3fb1b5f14b391fb24a76343fa11eda7358`), `60s WAV + 10s SpO₂` synthetic input + concurrent `/quality-audit` during `_save_npz_atomic` | **PASS** (`folds_executed=[0,1,2,3]`, `n_seconds_total=60`, `valid_phys_pct=16.6667`, `valid_audio_pct=100.0`, `spo2_1hz[10:]` all `NaN`, `qc_concurrent_status=503`, `qc_after_status=200`) |

### Protected Invariants Verified Untouched
- Flyway `V1`–`V14` migrations: **0 changes** (exact pre-existing SHA-256 checksums preserved; no `V15`).
- `PredictionRunEntity.maxAttempts`: **1** (runtime retries remain disabled).
- Primary checkout `SOMNISENSE_ADVANCED` (`20f4fdb84e6237d49af500278bf4e27d5d7c9792`), `SOMNISENSE_ADVANCED_P2_WT` (`e26753d0fabb30d53a5eab0a66a1a7c75ff5c017`), `main`, `integration/phase1-core-remediation`, `:5434`, `:5435`, frozen `P6B` weights/SQE, `MESA` hold, and `ScienceDB_19070.zip`: **untouched**.

### Conditions & Unrun Checks
- **Frontend verification:** Not re-run (`frontend/` was not modified in P3).
- **Remaining `36` hermetic PG19 classes (`42` minus `6` run above) & GitHub Actions remote runner:** Not executed locally or remotely in this P3 pass (existing `.github/workflows/phase2-verification.yml` triggers on `phase2/**`, `main`, and `integration/**`, not `p3/**`).
- **Behavioral contract note:** Existing callers expecting synchronous CPU `/quality-audit` to execute simultaneously while `/infer` holds its GPU/memory reservation will now receive `503 CUDA_INFERENCE_BUSY` under P3-C and should retry after inference releases the reservation.
