# R7 — Repeatable Runtime Operation and Demonstration Readiness Report

**Final Verdict:** **PASS WITH CONDITIONS** — Windows shell-script portability (`R7-A`), single-command repeatable startup/status/shutdown controls (`R7-B/C`), operator documentation (`R7-D`), two consecutive end-to-end startup/demonstration/teardown cycles (`R7-E`), and the curated sanitized demonstration package (`R7-F`) are complete and verified.  
**Disclaimer:** Non-clinical research prototype only (`P6B_Hardened6B_DualPath_PlattCal_v1`, SQE `v1.0.1`). Not intended for clinical diagnosis or screening. Real-data / MESA / ScienceDB 19070 qualification remains `NOT ASSESSED / BLOCKED`.

---

## 1. Baseline, Worktree, and Commits

- **Repository:** `lordsins000/somnisense-advanced`
- **Integration Baseline:** `integration/phase1-core-remediation` @ `72b8f5322c6c65f83deab872d6634b0125b23494`
- **R0–R6 Base Branch & SHA:** `runtime/r0-r6-validation` @ `330e3ce1eb99a6028f7a3bdc4d3fba12ba0f9d35`
- **R7 Worktree & Branch:** `C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED_R7_WT` on `runtime/r7-repeatable-demo` (local-only; zero pushes, zero merges)
- **R7 Commits:**
  1. `c51d8fbe6c5b4c5d0238cd98c96a6ab97e4f6939` — `fix(runtime): enforce LF endings for shell initialization`
  2. `0373419ebeccd34f70d6a8afd823191dcfbbf0c5` — `feat(runtime): add repeatable local startup and shutdown controls`
  3. `232c588dabf5ebe31d0cd102ec13b747bac06f03` — `fix(runtime): track pre-health handles and reject F: bundles root`
  4. Final documentation commit (`docs(runtime): add quickstart and R7 validation report`) recorded on `runtime/r7-repeatable-demo` (post-hardening re-verification `r7-20261218-081922-6d0a75` passed cleanly in `30 s`).

### Files Added / Changed in R7
- [`.gitattributes`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED_R7_WT/.gitattributes)
- [`scripts/runtime/RuntimeCommon.psm1`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED_R7_WT/scripts/runtime/RuntimeCommon.psm1)
- [`scripts/runtime/start-local.ps1`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED_R7_WT/scripts/runtime/start-local.ps1)
- [`scripts/runtime/status-local.ps1`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED_R7_WT/scripts/runtime/status-local.ps1)
- [`scripts/runtime/stop-local.ps1`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED_R7_WT/scripts/runtime/stop-local.ps1)
- [`tests/runtime/RuntimeScripts.Tests.ps1`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED_R7_WT/tests/runtime/RuntimeScripts.Tests.ps1)
- [`docs/deployment/LOCAL_RUNTIME_QUICKSTART.md`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED_R7_WT/docs/deployment/LOCAL_RUNTIME_QUICKSTART.md)
- [`docs/quality_assurance/R7_REPEATABLE_RUNTIME_AND_DEMONSTRATION_REPORT.md`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED_R7_WT/docs/quality_assurance/R7_REPEATABLE_RUNTIME_AND_DEMONSTRATION_REPORT.md)

---

## 2. R7-A — Windows Shell Script Portability Verification

- Added `.gitattributes` enforcing `*.sh text eol=lf`, `mvnw text eol=lf`, and `*.cmd` / `*.bat` `text eol=crlf` without altering any V1–V14 SQL migrations.
- Performed targeted renormalization (`git checkout` + `git add --renormalize`) on `infra/postgres/init/01_init_roles.sh` and `backend/mvnw`.
- Verified `git check-attr` & `git ls-files --eol`:
  - `infra/postgres/init/01_init_roles.sh`: `i/lf w/lf attr/text eol=lf` (`1,344` bytes, `0` CR bytes)
  - `backend/mvnw`: `i/lf w/lf attr/text eol=lf` (`11,790` bytes, `0` CR bytes)
- Verified direct disposable PostgreSQL Alpine initialization (`postgres:19.0-alpine3.23`, `somnisense-r7-init-test`) mounting `SOMNISENSE_ADVANCED_R7_WT/infra/postgres/init:/docker-entrypoint-initdb.d:ro` with **zero scratch copy**: `PG_ALPINE_INIT_OK=True`, `somnisense_app:false:false`, `somnisense_migrator:false:false`.

---

## 3. R7-B / R7-C / R7-G — Runtime Controls & PowerShell Verification

- `scripts/runtime/start-local.ps1`: Preflights dependencies (`[MISSING_DEPENDENCY]`), C:/I: disk & RAM headroom (`[INSUFFICIENT_RESOURCES]`), protected & occupied ports (`[PORT_CONFLICT]`), 27-artifact SHA-256 frozen bundle manifest (`[MODEL_ARTIFACT_ERROR]`), CUDA availability, disposable PG19 + V1–V14 Flyway migration + `23/23` FORCE RLS + `somnisense_app` role flags (`[DATABASE_STARTUP_ERROR]`), and sequential loopback startup (`127.0.0.1:8090` `--workers 1` -> `127.0.0.1:8091` with internal `access_log=False` -> `127.0.0.1:8081` `-Xmx512m` `SPRING_FLYWAY_ENABLED=false` -> `127.0.0.1:5173` zero-secret Vite) with tracked-process rollback on partial failure.
- `scripts/runtime/status-local.ps1`: Reports PG19 state/readiness/dynamic port, Inference CUDA/bundle/busy status, Simulator active slots, Backend health/readiness, Frontend reachability/proxy health, owned PID verification, and warnings without printing secrets.
- `scripts/runtime/stop-local.ps1`: Validates exact PID + process name + creation timestamp + command-line fragment and Docker container ID + `somnisense.runtime.run_id` label before stopping in reverse order, cleans only the run's transient secrets file, preserves logs/artifacts on `I:`, refuses to touch unknown listeners or pre-existing containers, and runs idempotently.
- **Automated Pester Suite (`tests/runtime/RuntimeScripts.Tests.ps1`):** **7/7 PASSED** (`0` failed, `0` skipped) including `F:` drive rejection (`Get-DefaultRuntimeRoot` & `Get-DefaultBundlesRoot`), protected ports, ownership matching, and idempotency.
- **Pre-provision Fail-Closed Check:** Executed `start-local.ps1` prior to `.venv` sync; cleanly threw `[MISSING_DEPENDENCY]`.

---

## 4. R7-E — Consecutive Runtime Cycles, Simulator, Model & GPU Evidence

### Cycle 1 — Full End-to-End Demonstration (`r7-20261218-081055-e93e5a`)
- **Startup & Status (`53 s` cycle):** Disposable PG19 on `127.0.0.1:32772` (`14/14 V1-V14`, `23/23 FORCE RLS`); `status-local.ps1` verified all 6 tracked owned processes (`inference` PID `34140` + launcher `28712`, `simulator` PID `28880` + launcher `29540`, `backend` PID `27316`, `frontend` PID `30832`), CUDA `NVIDIA GeForce RTX 5050 Laptop GPU`, `bundleVerified=True`, `cudaBusy=False`.
- **Simulator & SQE (`v1.0.1` / `phase6b_qc_24_v1`):**
  - Normal 120s (`ADV_SIM_0701`, session `0124b416-24b4-416c-8725-74b081c79ef2`): Playback seek/window returned `20,000` PCM16 audio frames @ `4 kHz`; SQE `5a079497-ba1c-4b5c-88f9-c460986bdf8a` reported `validAudioPct=100.0`, `validSpo2Pct=100.0`, `clippedMaskedPct=0.0`.
  - Missing-SpO2 120s (`ADV_SIM_0702`, session `b26f0240-00f6-45fd-a250-873e4ed76c18`, `15/120` missing tokens): SQE `4a715aef-015f-459b-bceb-25f587594abb` reported `validAudioPct=100.0`, `validSpo2Pct=87.5`.
  - Invalid inputs: `syncSlope=999.0` -> `400`; corrupt WAV -> `400`; unfinalized run enqueue -> `409`.
- **Frozen P6B Sequential Inference on RTX 5050 CUDA:**
  - Normal run `27f0b54b-601f-4373-96be-9d4fca28b1ae`: `QUEUED -> INFERRING -> POSTPROCESSING -> COMPLETED` (`1.828 s`), `probRange=[0.080605, 0.440399]`, `meanGatePhys=0.7244`, `meanGateAudio=0.570824`, `attempt_count=1`, `max_attempts=1`, canonical `.npz` SHA-256 `242adc989b31475c11a574f99101bb83e24d6e36449c7578540932f97ac6b834`.
  - Missing-SpO2 run `f669b58c-7e1e-4b86-abee-8c2c4b502b1f`: `QUEUED -> COMPLETED` (`0.671 s`), `probRange=[0.017713, 0.390323]`, `physValidFalseCount=15`, `spo2ActivePct=87.5`, `hardQualityMaskedReasons=["spo2_partial_coverage"]`, canonical `.npz` SHA-256 `7de8fd36dbc5210b70705a19559777bca7ef66a47e704c6c39224ae86f92a9e0`.
  - PG19 `inference_resource_leases`: `primary_cuda_gpu` fenced monotonically `0 -> 2` and cleanly released.
- **UI, Audit & Monitoring:** Playwright Chromium `chromium-1255` inspected `/recordings`, `/recordings/0124b416-...`, `/signal-quality`, `/inference-runs`, `/event-analysis`, `/simulator` (`6` screenshots, `0` console errors, `0` `/api/v1/*` errors); `GET /api/v1/audit-logs` confirmed 14 distinct action types; `/actuator/metrics` returned `112` meters (`9` `somnisense.*`).
- **Shutdown & Idempotency:** `stop-local.ps1` stopped all owned PIDs, removed disposable container `somnisense-r7-pg19-r7-20261218-081055-e93e5a`, deleted transient secrets; second `stop-local.ps1` exited `0` (`nothing to stop`); `POST_CYCLE1_LISTENERS=0`.

### Cycle 2 — Repeatability Smoke Verification (`r7-20261218-081215-159920`)
- **Duration:** `33 s` total (`start-local.ps1` -> `status-local.ps1` -> smoke API verification -> `stop-local.ps1`).
- **Observed:** Fresh disposable PG19 on `127.0.0.1:32773`, CUDA RTX 5050 `UP`, all 6 owned PIDs verified, smoke check created synthetic session `fc8b415e-dd11-4c29-9d3b-e6b4697b2dfb` and listed `2` models, clean teardown left `POST_CYCLE2_LISTENERS=0`. Pre-existing `:5434` and `:8088` containers remained healthy and untouched.

---

## 5. R7-F — Sanitized Demonstration Package & Invariant Checks

- Assembled `I:\SOMNISENSE_ADVANCED_DATA\demo_package\` (`24` manifest-verified files across `synthetic_samples/`, `evidence/`, `screenshots/`, `logs/`, and `DEMO_INSTRUCTIONS.md`, plus `SHA256SUMS.txt` = `25` files total).
- Secret/token regex scan across copied text/JSON/CSV/log files returned **`SECRET_SCAN_HITS=0`**.
- `verify-migration-checksums.py` against `72b8f5322c6c65f83deab872d6634b0125b23494..HEAD`: **`14/14 PASS`**.

---

## 6. Known Limitations & Conditions

1. **Windows Process-Lifetime Caveat in Automated Runner Subshells:** When executed in a normal interactive Windows PowerShell window, `start-local.ps1` spawns detached child processes that persist until `stop-local.ps1` is run. Inside job-object-confined runner invocations that terminate non-daemon child trees on command exit, `start-local.ps1` -> demo -> `stop-local.ps1` must share a single orchestration session (verified in Cycles 1 and 2).
2. **Host RAM & Minor Cosmetic Items:** Tight physical host RAM (`< 3.5 GiB` free when sibling desktop/Basic Docker workloads run) raises a non-blocking preflight warning; `GET /favicon.ico` returns `404` cleanly; aggregate `somnisense.queue.depth` / `oldest.age` remain `0` under V12 `systemRecovery(null)` RLS.
3. **Excluded Scope:** Keycloak OIDC (`:8180`) `NOT RUN`; real clinical datasets (`ScienceDB_19070`, `MESA`) `NOT ASSESSED / BLOCKED`.
