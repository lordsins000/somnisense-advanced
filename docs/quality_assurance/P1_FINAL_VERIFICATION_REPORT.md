# SOMNISENSE ADVANCED — P1 Final Verification Report

**Verification date:** 2026-12-13 (Asia/Calcutta)  
**Scope:** P1 datasource/Flyway startup-safety remediation  
**Verdict:** **CLOSED — All P1 acceptance requirements satisfied (local Windows `27/27` PASS + GitHub Actions Windows `27/27` PASS + isolated Ubuntu PostgreSQL 19 M4 `2/2` PASS).**

## Executive verdict

> **2026-12-13 Final GitHub CI Closure Update:** Independent GitHub Actions verification ([Run `49122995113`](https://github.com/lordsins000/somnisense-advanced/actions/runs/49122995113), commit `c791acfd5e10d79cedbbbef7e7c385e2cb9694d4` on private repo `lordsins000/somnisense-advanced`, branch `p1/independent-verification`) completed with **both** jobs succeeding: `Windows filesystem and P1 regressions` (`preflight=PASS`, independent traversal `1/1`, independent portable-root `1/1`, complete `SecurityConfigFailClosedTest` `6/6`, 5-class targeted suite `27/27`) and `Isolated M4 PostgreSQL Testcontainers verification` (`postgres:19.0-alpine3.23` ephemeral Linux Testcontainer, Flyway `V1`–`V13` clean migration, `M4AdminGovernanceIntegrationTest` `2/2` PASS, zero failures/errors/skips). Combined with the local workstation `27/27` PASS (Section G), all formal P1 closure conditions are satisfied. See Section H below for complete CI evidence.

Historical initial verification summary (retained below as baseline record from the earlier `CodexSandboxOffline` pass):

The 16-case `DatabaseStartupSafetyTest` passed. The same offline Maven run passed the actuator health, metrics and request-correlation tests, but two filesystem-path cases in `SecurityConfigFailClosedTest` errored with Windows `AccessDeniedException` during `Path.toRealPath()`. Retrying that class with `TEMP`/`TMP` redirected into `backend/target` did not resolve the errors. `M4AdminGovernanceIntegrationTest` was not run because it explicitly starts a PostgreSQL Testcontainer and this verification forbids starting containers. These were unresolved verification items in that earlier pass.

The required documentation correction was made: the local runbook now states that `application-local.yml` defaults Flyway to `true`, and the startup guard rejects local `:5435` unless Flyway is explicitly disabled. Migration checks matched available historical baselines. No database, migration, service, or container was accessed.

## A. Targeted backend test results

Java reported OpenJDK Temurin `25.0.5.1`. The cached Maven distribution is Apache Maven `3.9.16`; Maven ran offline against `C:\Users\LORD\.m2\repository`. The command was executed from `backend/`:

```powershell
& 'C:\Users\LORD\.m2\wrapper\dists\apache-maven-3.9.16\0daed3be3ebd1c706f0e69e8b07c6b73f5cc4ea3dfce72a8d0ec2e849ca2ddb0\bin\mvn.cmd' -o '-Dmaven.repo.local=C:\Users\LORD\.m2\repository' '-Dtest=DatabaseStartupSafetyTest,ActuatorHealthConfigurationTest,SecurityConfigFailClosedTest,RequestCorrelationTest,OperationalMetricsTest' test
```

Maven reported main and test sources up to date and ran Surefire. Exact results:

| Class | Tests | Passed | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|---:|
| `DatabaseStartupSafetyTest` | 16 | 16 | 0 | 0 | 0 |
| `ActuatorHealthConfigurationTest` | 3 | 3 | 0 | 0 | 0 |
| `OperationalMetricsTest` | 1 | 1 | 0 | 0 | 0 |
| `RequestCorrelationTest` | 1 | 1 | 0 | 0 | 0 |
| `SecurityConfigFailClosedTest` | 6 | 4 | 0 | 2 | 0 |
| **Total** | **27** | **25** | **0** | **2** | **0** |

The two errors were:

- `storageAdapterRejectsPathTraversalAndDrivePrefixedKeys`
- `storageAdapterRejectsBlankRootAndResolvesPortableForwardSlashTempDir`

Both failed while constructing `LocalFilesystemBlobStorageAdapter`: `Files.createDirectories` was followed by `Path.toRealPath()` raising `AccessDeniedException` for the JUnit temporary root. The exception originated in `WindowsLinkSupport.getRealPath`. The errors reproduced with `TEMP` and `TMP` set only for a retry process to `backend/target/p1-verification-tmp`; no test or production source was changed. This run does not establish whether the cause is Windows file sharing, security software, or another environment restriction. These are test errors, not passed assertions.

`M4AdminGovernanceIntegrationTest` was **not run**. Its static `PostgreSQLContainer` is started in `@BeforeAll` and stopped in `@AfterAll`, so executing the class would violate the explicit no-container boundary. The M6 final acceptance report records a historical `2/2` pass, but that evidence is not a fresh run in this verification.

The project owner supplied prior evidence that 93 main sources and 29 test sources compiled successfully. This run’s Maven compiler phases reported “Nothing to compile - all classes are up to date”; no new 93/29 compilation occurred here.

## B. Effective configuration resolution

- `application.yml` sets `spring.profiles.default=prod`. It has no implicit local database host: the host placeholder defaults empty, while the port defaults to 5432. Flyway’s base placeholder also defaults empty. The startup validator rejects the missing/invalid effective target or Flyway binding.
- `application-prod.yml` is **absent**. Production must supply an explicit database host and `SPRING_FLYWAY_ENABLED` value. Explicit production Flyway `true` or `false` remains supported, subject to the canonical local `:5434` rejection.
- `application-local.yml` imports optional `.env` files and defaults the datasource to loopback `:5435`. Its Flyway placeholder defaults to **`true`**, not false. If neither environment nor imported `.env` overrides it, the guard rejects startup because local Stage 5 `:5435` requires Flyway disabled. Ordinary local runtime therefore needs an explicit `SPRING_FLYWAY_ENABLED=false`.
- `.env.example` supplies `SOMNISENSE_DB_HOST=127.0.0.1`, `SOMNISENSE_DB_PORT=5435`, and `SPRING_FLYWAY_ENABLED=false`. The actual `.env` contents were not inspected.
- `DatabaseStartupSafetyValidator` resolves the datasource URL and Hikari JDBC URL override, Flyway URL/enabled state, JNDI/custom datasource type, and active `local`/`prod` profiles. It rejects canonical local `:5434` regardless of Flyway state and validates a separate Flyway URL when enabled. The static bean-factory post-processor runs before regular singleton initialization.
- Fourteen application Testcontainers integration contexts explicitly supply dynamic datasource URLs and `spring.flyway.enabled=true`; the guard allows noncanonical random ports. Two migration-specific harnesses (`M3CV12RlsDatabaseMigrationTest` and `M5V13DatabaseMigrationTest`) drive Flyway directly with `Flyway.configure().migrate()` and do not set the Spring property. M4’s context is container-backed and was excluded as described above. None of these containers or migrations was executed in this verification.

## C. Documentation consistency

One concrete contradiction was found in `LOCAL_OPERATIONS_RUNBOOK.md`: it said missing overrides resulted in local YAML defaults of port `:5435` **and Flyway disabled**. The local YAML actually defaults Flyway to enabled; that combination is rejected by the validator. The runbook was corrected to describe the true fallback and require an explicit false for normal local runtime.

The Windows setup guide already instructs operators to set Flyway false explicitly. The environment/security guide says a missing local override is rejected. The P1 remediation report’s later configuration description also records the `true` YAML fallback and fail-closed guard; its header was updated to show the current closure status. No other contradiction was identified in the four requested documents.

## D. Frozen migration integrity

No SQL migration was executed. The current migration directory contains V1–V13. The current SHA-256 values are:

| Version | Current SHA-256 |
|---|---|
| V1 | `C3516804C4DA69F0A312EE730C840927A859268A0E376BBCA7D8C9B5B7AADFE4` |
| V2 | `3A4293B5B649231E0354C1E3FF1CE09FA312D22BA16A63953CC733EBB06E9171` |
| V3 | `489B5457532CA50753630EDA86B3052C8F66C2CD4F46C3E0EED813EF3D145A34` |
| V4 | `96365765AB3CCE6DAE3D43EE252F05B01AB1E6FAA73252393DDA58A943172AC2` |
| V5 | `FC60A105F71508BE080A6B22EBCAA740BE8825CF22BCDEFDA48CB8690FB6083C` |
| V6 | `669CAAFE12B45D4FE1E3CF1145B0E1A36A8DB0535BAF6D3A795D8859DC07E202` |
| V7 | `DB6445FCBF5E0BB28F28C4AC57DF8E3F7BC305D99321051A47F3EDD98357A4D3` |
| V8 | `075FF77F8ACACF154B35EDA5CFE37BFAAC9DC917D91E0DEDFB16A988727E9489` |
| V9 | `34A3CB651D5F9680D9AB9E7312F6A9D000BA548D0A8B94DBDD73B326BDC1276F` |
| V10 | `C9C18318E829FC0E2D9C11290F83BFEB6817BCAD8A326AB70B07C88166A513E8` |
| V11 | `4205C2298625AC070F3923F01947539FBDF6C218DF39BB395CA14EE810250DFC` |
| V12 | `C12D1905C14051A5AC39FB2277FD4744BD155C61259E2771C28410E71DC8D2C0` |
| V13 | `27B8939EBEB13483553EB55171C9569BF3AAA49CD01BA9E0ECC1EECEEBA28B40` |

Locally calculated CRC32 values over Flyway-normalized line content for V1–V11 match the historical M3-C-I1 checksum ledger for all eleven files. The explicit V12 and V13 SHA-256 values match the M6 baseline. M6’s acceptance report states V1–V13 SHA-256 had zero differences, but does not publish per-file baseline hashes for V1–V11. Thus V1–V11 have checksum-ledger parity; individual SHA-256-to-baseline comparison is unavailable from the inspected documentation. No migration discrepancy was found.

## E. Git status and preservation evidence

Read-only `git status --porcelain=v1 --untracked-files=all` was captured on 2026-12-13 **before this report was created**. It showed:

- Modified: **7** paths — `.gitignore`, `README.md`, `docs/planning/ANTIGRAVITY_EXECUTION_HANDOFF.md`, `docs/planning/PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md`, `docs/research/DATASET_ACCESS_AND_PROVENANCE_REGISTER.md`, `pyproject.toml`, `uv.lock`.
- Deleted: **0** paths.
- Untracked: **963** paths, grouped by top-level path: `.env.example` 1; `.kilo` 1; `.vscode` 1; `backend` 519; `docker-compose.yml` 1; `docs` 168; `frontend` 175; `inference_service` 19; `infra` 5; `node_modules` 8; `simulator` 12; `simulator_service` 11; `src` 25; `tests` 17.
- All 13 migration files are untracked in this workspace snapshot; no migration is reported as modified or deleted.

The exact 970-line status snapshot is included below. The requested report itself was created after that snapshot and is therefore not included there. Existing source, documents, untracked files and unrelated working changes were preserved; no Git mutation was performed. Maven/test execution outputs under `backend/target` were retained. The retry created `backend/target/p1-verification-tmp` with two JUnit directories and JVM `hsperfdata`; no temporary artifacts were deleted.

## F. Remaining limitations and closure recommendation (Historical baseline — superseded by Sections G and H)

P1’s startup-safety test suite passes `16/16`, and the relevant health, metrics and correlation tests passed. Formal P1 closure remains **BLOCKED** because two selected security regression tests error on Windows temporary-path resolution, and the requested M4 integration run cannot be performed under the no-container restriction. No P1 implementation defect was proven by those filesystem errors, but the verification requirement remains unmet.

Recommended closure path: rerun the two affected storage-security tests in a supported isolated Windows environment where `toRealPath()` succeeds, then run `M4AdminGovernanceIntegrationTest` in authorized isolated CI/Testcontainers. If M4’s prior `2/2` evidence is formally accepted instead, record that decision and still resolve the two current errors. Do not start P2 until P1’s verification gate is cleared.

No database access, Flyway execution, service/container operation, migration modification, or Git mutation occurred. Maven may have refreshed generated output under `backend/target`; no clean or cleanup command was run.

## G. Follow-up verification addendum — Windows workstation & M4 prerequisite check (2026-12-13)

### G1. Priority A — Windows filesystem root cause

Running a standalone Temurin Java `25.0.5.1` preflight (`PathPreflight.java` in conversation scratch) under the workstation account `LAPTOP-IG5EAR97\LORD` (even inside Antigravity's `Mandatory Label\Low Mandatory Level` sandbox) resolved `Path.toRealPath()`, `Path.toRealPath(LinkOption.NOFOLLOW_LINKS)`, normalization, non-symlink directory checks (`symbolicLink=false`, `isDirectory=true`), and file write/read round-trips cleanly across `C:\Windows`, `C:\Users\LORD`, `C:\Users\LORD\Downloads`, `C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED`, newly created `backend/target/p1-preflight-ws-*`, and newly created `%TEMP%\p1-preflight-tmp-*`. Directory inspection confirmed zero reparse points or junctions across that path chain (`LinkType=` empty; `C:\Users\LORD\Downloads` attributes `ReadOnly, Directory`). This proves the prior `AccessDeniedException` in `WindowsLinkSupport.getRealPath()` was specific to the restricted `LAPTOP-IG5EAR97\CodexSandboxOffline` sandbox token traversing `C:\Users\LORD\Downloads`, not a defect in `LocalFilesystemBlobStorageAdapter`, `AppProperties.resolvePortablePath`, Java 25, or the repository tests. No production or test code was changed, and `toRealPath()` containment and symlink checks remain intact.

### G2. Priority B — Separate targeted Maven runs (all offline, cached repository, zero skips)

During the 5-class run inside Antigravity's `Low Mandatory Level` sandbox, Mockito dynamic self-attaching (`Mockito is currently self-attaching...`) hung on `ActuatorHealthConfigurationTest` (`SpringBootTest`). Supplying the already-cached `-javaagent:C:\Users\LORD\.m2\repository\net\bytebuddy\byte-buddy-agent\1.18.17\byte-buddy-agent-1.18.17.jar` via Maven `-DargLine=...` resolved the sandbox attach hang without editing `pom.xml`, sources, or dependencies.

| Separate verification step | Report suffix | Tests | Passed | Failures | Errors | Skipped |
|---|---|---:|---:|---:|---:|---:|
| `SecurityConfigFailClosedTest#storageAdapterRejectsPathTraversalAndDrivePrefixedKeys` | `p1-traversal` | 1 | 1 | 0 | 0 | 0 |
| `SecurityConfigFailClosedTest#storageAdapterRejectsBlankRootAndResolvesPortableForwardSlashTempDir` | `p1-portable-root` | 1 | 1 | 0 | 0 | 0 |
| Complete `SecurityConfigFailClosedTest` | `p1-security-class` | 6 | 6 | 0 | 0 | 0 |
| `ActuatorHealthConfigurationTest` (`-javaagent` probe) | `p1-actuator-probe` | 3 | 3 | 0 | 0 | 0 |
| Targeted P1 5-class suite (`ActuatorHealthConfigurationTest` 3, `DatabaseStartupSafetyTest` 16, `OperationalMetricsTest` 1, `RequestCorrelationTest` 1, `SecurityConfigFailClosedTest` 6) | `p1-regressions` | 27 | 27 | 0 | 0 | 0 |

### G3. Priority C — M4 isolated Testcontainers environment assessment

Static inspection of `M4AdminGovernanceIntegrationTest.java` confirms isolation readiness: `new PostgreSQLContainer("postgres:19.0-alpine3.23")`, dynamic `@DynamicPropertySource` `postgres::getJdbcUrl` and `spring.flyway.enabled=true`, `@TempDir`, explicit `@AfterAll postgres.stop()`, and zero fixed ports, host volume mounts, or `:5434`/`:5435` references.

However, without GitHub, the workstation environment did **not** meet all Priority C execution prerequisites:

1. **No isolated Linux/Ubuntu execution host:** Host OS is Windows 11; `wsl --list --verbose` shows only `docker-desktop` (`WSL 2`) with no Ubuntu/Linux distribution installed, and reaching Docker Desktop `29.10.1` (`OSType=linux`) requires running outside the command sandbox (`npipe:////./pipe/docker_engine`).
2. **Simultaneous backend JVM active:** While `0` host `java.exe` processes were running, Docker Desktop had an active unrelated backend container `/somnisense-backend-1` (`Image=somnisense-backend`, `Entrypoint=[java -XX:MaxRAMPercentage=75.0 -jar /app/app.jar]`, `Up 4 hours`) alongside `somnisense-postgres-1`, `somnisense-ai-service-1`, `somnisense-simulator-worker-1`, `somnisense-frontend-1`, and `somnisense-advanced-postgres` (`:5434`), with `4.98 GiB` free physical RAM of `23.64 GiB`. Because unrelated containers must not be stopped, running `M4AdminGovernanceIntegrationTest` now would start a second concurrent backend JVM.

Accordingly, `M4AdminGovernanceIntegrationTest` was **not** executed locally.

### G4. Fresh baseline preservation verification (2026-12-13)

- `V1`–`V13` LF-normalized SQL SHA-256 hashes (matching Flyway normalization and preserved identically in Git blobs on `p1/independent-verification`) match Section D character-for-character (`V12=C12D1905C14051A5AC39FB2277FD4744BD155C61259E2771C28410E71DC8D2C0`, `V13=27B8939EBEB13483553EB55171C9569BF3AAA49CD01BA9E0ECC1EECEEBA28B40`; raw Windows CRLF disk checkouts with `core.autocrlf=true` differ until LF-normalized).
- Canonical `:5434` (`somnisense-advanced-postgres`) and Stage 5 `:5435` (`somnisense-stage5-live-postgres`, `Exited (255)`) were never connected to or modified.
- `git status --porcelain=v1 --untracked-files=all` remains clean of mutations (`MODIFIED=7`, `DELETED=0`, `UNTRACKED=995`, reflecting generated Surefire reports under `backend/target/surefire-reports` and P1 docs).
- **Updated P1 disposition (pre-CI Section G checkpoint):** Superseded by Section H (`CLOSED`).

## H. GitHub Actions independent verification & formal P1 closure (2026-12-13)

### H1. Repository, branch, and workflow execution

- **Repository:** `https://github.com/lordsins000/somnisense-advanced` (PRIVATE, newly created under personal account `lordsins000` after verifying `SomniSense-Minor-Project-Final` and `SomniSense` belong to earlier projects).
- **Branches & commits:**
  - `main`: preserved baseline history (`cbee2b0`), registered `.gitignore` + manual workflow (`50d62d9`), and workflow YAML fix (`78c2a12`).
  - `p1/independent-verification`: scoped 172-file P1 verification snapshot (`0de40a6`, excluding `.env`, `.venv/`, `node_modules/`, `backend/target/`, raw datasets, and unrelated modified files) + workflow YAML fix (`c791acfd5e10d79cedbbbef7e7c385e2cb9694d4`).
- **Workflow correction during Stage 4/5:** Initial dispatch (`49122810776`) rejected job-level `JAVA_TOOL_OPTIONS: -Djava.io.tmpdir=${{ runner.temp }}` (`HTTP 422: Unrecognized named-value: 'runner'`); fixed cleanly in `.github/workflows/p1-independent-verification.yml` by setting `JAVA_TOOL_OPTIONS=-Djava.io.tmpdir=$($env:RUNNER_TEMP)` inside the Maven setup step via `$env:GITHUB_ENV`, plus sanitizing `windows-preflight.txt` and `tool-versions.txt` (`<workspace>`, `<runner-temp>`, `<user-profile>`, `<java-home>`, `<maven-home>`).
- **Passing Actions Run:** `49122995113` — `https://github.com/lordsins000/somnisense-advanced/actions/runs/49122995113` (`status=completed`, `conclusion=success`, head SHA `c791acfd5e10d79cedbbbef7e7c385e2cb9694d4`).

### H2. GitHub Windows job (`151108331071` — `windows-latest`)

- **Tooling:** Eclipse Adoptium Temurin `25.0.5.1+2`, checksum-verified Apache Maven `3.9.16` (SHA-512 verified).
- **Preflight:** `preflight=PASS` (`workspace.normalization=PASS`, `toRealPath()` ordinary-directory checks, `java.io.tmpdir=<runner-temp>`, read/write round-trips `SUCCESS` in `windows-preflight.txt`).

| Windows CI Step | Report Suffix | Tests | Passed | Failures | Errors | Skipped |
|---|---|---:|---:|---:|---:|---:|
| `SecurityConfigFailClosedTest#storageAdapterRejectsPathTraversalAndDrivePrefixedKeys` | `windows-traversal` | 1 | 1 | 0 | 0 | 0 |
| `SecurityConfigFailClosedTest#storageAdapterRejectsBlankRootAndResolvesPortableForwardSlashTempDir` | `windows-portable-root` | 1 | 1 | 0 | 0 | 0 |
| Complete `SecurityConfigFailClosedTest` | `windows-security-class` | 6 | 6 | 0 | 0 | 0 |
| Targeted 5-class P1 suite (`ActuatorHealthConfigurationTest` 3, `DatabaseStartupSafetyTest` 16, `OperationalMetricsTest` 1, `RequestCorrelationTest` 1, `SecurityConfigFailClosedTest` 6) | `windows-p1-regressions` | 27 | 27 | 0 | 0 | 0 |

### H3. GitHub Ubuntu isolated M4 job (`151108330837` — `ubuntu-latest`)

- **Guards:** Docker preflight `success`; M4 static Testcontainers guard `success` (`new PostgreSQLContainer("postgres:19.0-alpine3.23")`, `postgres::getJdbcUrl`, `postgres.stop()`, zero fixed ports/host mounts/shared DB endpoints).
- **Container & Flyway lifecycle:** `testcontainers-lifecycle-sanitized.txt` captures `39` sanitized pull/start lifecycle lines (`testcontainers/ryuk:0.14.0` + `RyukResourceReaper`; `postgres:19.0-alpine3.23` `1153019782d7...` started in `PT5.058587191S`); live GitHub Actions job `151108330837` logs further show Flyway validating and applying all 13 migrations (`V1`–`V13`) to `PostgreSQL 19.0` in `0.411s`, HikariPool-1 startup, Hibernate ORM `7.4.15.Final`, static `postgres.stop()` guard verification, and JVM completion under `RyukResourceReaper`.
- **Surefire result (`ubuntu-m4-testcontainers`):** `M4AdminGovernanceIntegrationTest` — **2 tests, 2 passed, 0 failures, 0 errors, 0 skipped** (`24.64 s`).

### H4. Downloaded CI evidence & final disposition

- **Local artifact archive (ignored under `backend/target/`):** `backend/target/p1-ci-artifacts-49122995113/` containing `p1-windows-filesystem-verification/` (`windows-summary.md`, `windows-preflight.txt`, `tool-versions.txt`, 4 sanitized Surefire XML suites) and `p1-ubuntu-m4-testcontainers-verification/` (`ubuntu-summary.md`, `testcontainers-lifecycle-sanitized.txt`, sanitized M4 Surefire XML).
- **Limitations/residual notes:** On local Windows `Low Mandatory Level` sandboxes, Mockito dynamic self-attach requires explicit `-javaagent` via `-DargLine`; hosted `windows-latest` and `ubuntu-latest` runners executed cleanly without modifying production or test code. Canonical `:5434` (`V12`) and local Stage 5 `:5435` (`V13`) were never accessed during CI or local verification.
- **Final P1 Verdict:** **CLOSED** (all local and CI verification gates passed; P2 awaits separate policy decisions and explicit Project-Lead authorization).

## Appendix — Read-only Git status snapshot

```text
 M .gitignore
 M README.md
 M docs/planning/ANTIGRAVITY_EXECUTION_HANDOFF.md
 M docs/planning/PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md
 M docs/research/DATASET_ACCESS_AND_PROVENANCE_REGISTER.md
 M pyproject.toml
 M uv.lock
?? .env.example
?? .kilo/agents/data.md
?? .vscode/settings.json
?? backend/.mvn/wrapper/maven-wrapper.properties
?? backend/mvnw
?? backend/mvnw.cmd
?? backend/pom.xml
?? backend/src/main/java/com/somnisense/advanced/SomnisenseAdvancedApplication.java
?? backend/src/main/java/com/somnisense/advanced/config/AppProperties.java
?? backend/src/main/java/com/somnisense/advanced/config/DatabaseStartupSafetyConfiguration.java
?? backend/src/main/java/com/somnisense/advanced/config/DatabaseStartupSafetyValidator.java
?? backend/src/main/java/com/somnisense/advanced/config/InferenceClientConfig.java
?? backend/src/main/java/com/somnisense/advanced/config/InternalUrlValidator.java
?? backend/src/main/java/com/somnisense/advanced/config/OidcProperties.java
?? backend/src/main/java/com/somnisense/advanced/config/OpenApiConfig.java
?? backend/src/main/java/com/somnisense/advanced/config/SimulatorClientConfig.java
?? backend/src/main/java/com/somnisense/advanced/config/SimulatorProperties.java
?? backend/src/main/java/com/somnisense/advanced/domain/AuditLogEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/DomainEnums.java
?? backend/src/main/java/com/somnisense/advanced/domain/ModelVersionEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/PatientConsentEventEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/PatientEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/PatientUserLinkEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/PlatformRoleEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/PredictedEventIntervalEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/PredictionRunEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/RecordingSessionEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/SessionOwnerUserMapEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/SessionReviewerAssignmentEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/SessionTenantMapEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/SignalQualityAssessmentEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/StreamAssetEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/TenantEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/TenantMembershipEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/TenantPatientLinkEntity.java
?? backend/src/main/java/com/somnisense/advanced/domain/UserEntity.java
?? backend/src/main/java/com/somnisense/advanced/repository/AuditLogRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/ModelVersionRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/PatientConsentEventRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/PatientRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/PatientUserLinkRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/PlatformRoleRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/PredictedEventIntervalRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/PredictionRunRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/RecordingSessionRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/SessionOwnerUserMapRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/SessionReviewerAssignmentRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/SessionTenantMapRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/SignalQualityAssessmentRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/StreamAssetRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/TenantMembershipRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/TenantPatientLinkRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/TenantRepository.java
?? backend/src/main/java/com/somnisense/advanced/repository/UserRepository.java
?? backend/src/main/java/com/somnisense/advanced/security/AccountLifecycleFilter.java
?? backend/src/main/java/com/somnisense/advanced/security/DbContextHolder.java
?? backend/src/main/java/com/somnisense/advanced/security/DbExecutionContext.java
?? backend/src/main/java/com/somnisense/advanced/security/JdbcBackedOidcBackChannelLogoutHandler.java
?? backend/src/main/java/com/somnisense/advanced/security/JdbcOidcSessionRegistry.java
?? backend/src/main/java/com/somnisense/advanced/security/LocalJwtService.java
?? backend/src/main/java/com/somnisense/advanced/security/OidcBffConfiguration.java
?? backend/src/main/java/com/somnisense/advanced/security/RlsTransactionConfiguration.java
?? backend/src/main/java/com/somnisense/advanced/security/SecurityConfig.java
?? backend/src/main/java/com/somnisense/advanced/security/SessionAccessGuard.java
?? backend/src/main/java/com/somnisense/advanced/security/SessionRevocationService.java
?? backend/src/main/java/com/somnisense/advanced/security/StreamUploadAuthorizationFilter.java
?? backend/src/main/java/com/somnisense/advanced/security/TenantContextJpaTransactionManager.java
?? backend/src/main/java/com/somnisense/advanced/service/AuditService.java
?? backend/src/main/java/com/somnisense/advanced/service/DurableInferenceQueueService.java
?? backend/src/main/java/com/somnisense/advanced/service/FastApiInferenceClient.java
?? backend/src/main/java/com/somnisense/advanced/service/FastApiSimulatorClient.java
?? backend/src/main/java/com/somnisense/advanced/service/GpuResourceLeaseService.java
?? backend/src/main/java/com/somnisense/advanced/service/IdentityLifecycleService.java
?? backend/src/main/java/com/somnisense/advanced/service/InferenceOrchestrationService.java
?? backend/src/main/java/com/somnisense/advanced/service/InferenceProviderPort.java
?? backend/src/main/java/com/somnisense/advanced/service/OperationalMetrics.java
?? backend/src/main/java/com/somnisense/advanced/service/PatientConsentService.java
?? backend/src/main/java/com/somnisense/advanced/service/PatientPortalSummaryService.java
?? backend/src/main/java/com/somnisense/advanced/service/PatientRegistryService.java
?? backend/src/main/java/com/somnisense/advanced/service/RecordingFinalizationService.java
?? backend/src/main/java/com/somnisense/advanced/service/SessionService.java
?? backend/src/main/java/com/somnisense/advanced/service/SimulatorOrchestrationService.java
?? backend/src/main/java/com/somnisense/advanced/service/StreamIngestService.java
?? backend/src/main/java/com/somnisense/advanced/service/StreamValidator.java
?? backend/src/main/java/com/somnisense/advanced/storage/BlobStoragePort.java
?? backend/src/main/java/com/somnisense/advanced/storage/LocalFilesystemBlobStorageAdapter.java
?? backend/src/main/java/com/somnisense/advanced/web/ApiDtos.java
?? backend/src/main/java/com/somnisense/advanced/web/ApiExceptions.java
?? backend/src/main/java/com/somnisense/advanced/web/AuthController.java
?? backend/src/main/java/com/somnisense/advanced/web/GlobalExceptionHandler.java
?? backend/src/main/java/com/somnisense/advanced/web/GovernanceAdminController.java
?? backend/src/main/java/com/somnisense/advanced/web/LocalDevAuthController.java
?? backend/src/main/java/com/somnisense/advanced/web/PatientController.java
?? backend/src/main/java/com/somnisense/advanced/web/PatientPortalController.java
?? backend/src/main/java/com/somnisense/advanced/web/RegistryAndAuditController.java
?? backend/src/main/java/com/somnisense/advanced/web/RequestCorrelation.java
?? backend/src/main/java/com/somnisense/advanced/web/RequestCorrelationFilter.java
?? backend/src/main/java/com/somnisense/advanced/web/SessionController.java
?? backend/src/main/java/com/somnisense/advanced/web/SimulatorController.java
?? backend/src/main/java/com/somnisense/advanced/web/TelemetryLog.java
?? backend/src/main/resources/application-local.yml
?? backend/src/main/resources/application.yml
?? backend/src/main/resources/db/migration/V10__identity_tenant_lifecycle_foundation.sql
?? backend/src/main/resources/db/migration/V11__oidc_bff_session_and_authorized_client.sql
?? backend/src/main/resources/db/migration/V12__rls_context_helpers_and_policies.sql
?? backend/src/main/resources/db/migration/V13__m5_patient_consent_durable_queue_and_gpu_leases.sql
?? backend/src/main/resources/db/migration/V1__initial_core_schema.sql
?? backend/src/main/resources/db/migration/V2__roles_and_seed_models.sql
?? backend/src/main/resources/db/migration/V3__retention_and_timeline_constraints.sql
?? backend/src/main/resources/db/migration/V4__tighten_app_role_privileges.sql
?? backend/src/main/resources/db/migration/V5__active_run_unique_index.sql
?? backend/src/main/resources/db/migration/V6__register_qualified_p6b_model.sql
?? backend/src/main/resources/db/migration/V7__recording_session_finalization.sql
?? backend/src/main/resources/db/migration/V8__prediction_run_quality_reference.sql
?? backend/src/main/resources/db/migration/V9__harden_prediction_run_lineage_immutability.sql
?? backend/src/test/java/com/somnisense/advanced/ActuatorHealthConfigurationTest.java
?? backend/src/test/java/com/somnisense/advanced/FilesystemBlobStorageContractTest.java
?? backend/src/test/java/com/somnisense/advanced/M1AApplicationIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M1B2InferenceIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M1C3SimulatorIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M1C4EndToEndWorkflowIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M1C5HardeningIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M1C5UnitHardeningTest.java
?? backend/src/test/java/com/somnisense/advanced/M3AIdentityTenantLifecycleIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M3BOidcBffSecurityIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M3CPoolSizeOneRlsIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M3CRlsSpringIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M3CV12RlsDatabaseMigrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M4AdminGovernanceIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M4ProvisioningValidationUnitTest.java
?? backend/src/test/java/com/somnisense/advanced/M5PatientBackendUnitTest.java
?? backend/src/test/java/com/somnisense/advanced/M5PatientPortalBackendIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M5PatientPortalPoolSizeOneIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M5Stage3BDurableQueueIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M5Stage3BDurableQueueUnitTest.java
?? backend/src/test/java/com/somnisense/advanced/M5Stage3CGpuLeaseIntegrationTest.java
?? backend/src/test/java/com/somnisense/advanced/M5Stage3CGpuLeaseUnitTest.java
?? backend/src/test/java/com/somnisense/advanced/M5V13DatabaseMigrationTest.java
?? backend/src/test/java/com/somnisense/advanced/OperationalMetricsTest.java
?? backend/src/test/java/com/somnisense/advanced/RequestCorrelationTest.java
?? backend/src/test/java/com/somnisense/advanced/SecurityConfigFailClosedTest.java
?? backend/src/test/java/com/somnisense/advanced/config/DatabaseStartupSafetyTest.java
?? backend/src/test/java/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest.java
?? backend/src/test/java/com/somnisense/advanced/storage/AtomicFilesystemPromotionTest.java
?? backend/target/classes/application-local.yml
?? backend/target/classes/application.yml
?? backend/target/classes/com/somnisense/advanced/SomnisenseAdvancedApplication.class
?? backend/target/classes/com/somnisense/advanced/config/AppProperties$AsyncProperties.class
?? backend/target/classes/com/somnisense/advanced/config/AppProperties$InferenceProperties.class
?? backend/target/classes/com/somnisense/advanced/config/AppProperties$SecurityProperties.class
?? backend/target/classes/com/somnisense/advanced/config/AppProperties$StorageProperties.class
?? backend/target/classes/com/somnisense/advanced/config/AppProperties.class
?? backend/target/classes/com/somnisense/advanced/config/DatabaseStartupSafetyConfiguration.class
?? backend/target/classes/com/somnisense/advanced/config/DatabaseStartupSafetyValidator$DatabaseTarget.class
?? backend/target/classes/com/somnisense/advanced/config/DatabaseStartupSafetyValidator.class
?? backend/target/classes/com/somnisense/advanced/config/InferenceClientConfig.class
?? backend/target/classes/com/somnisense/advanced/config/InternalUrlValidator.class
?? backend/target/classes/com/somnisense/advanced/config/OidcProperties.class
?? backend/target/classes/com/somnisense/advanced/config/OpenApiConfig.class
?? backend/target/classes/com/somnisense/advanced/config/SimulatorClientConfig.class
?? backend/target/classes/com/somnisense/advanced/config/SimulatorProperties.class
?? backend/target/classes/com/somnisense/advanced/domain/AuditLogEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$AccountStatus.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$AuditOutcome.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$CalibrationKind.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$CalibrationStatus.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$CohortOrigin.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$ConsentEventType.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$ConsentScope.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$JobStatus.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$LinkStatus.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$MembershipStatus.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$OperatingRegime.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$PlatformRoleName.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$SessionLifecycleStatus.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$StreamKind.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$SyncContract.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$TenantRole.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums$TenantStatus.class
?? backend/target/classes/com/somnisense/advanced/domain/DomainEnums.class
?? backend/target/classes/com/somnisense/advanced/domain/ModelVersionEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/PatientConsentEventEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/PatientEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/PatientUserLinkEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/PlatformRoleEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/PredictedEventIntervalEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/PredictionRunEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/RecordingSessionEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/SessionOwnerUserMapEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/SessionReviewerAssignmentEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/SessionTenantMapEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/SignalQualityAssessmentEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/StreamAssetEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/TenantEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/TenantMembershipEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/TenantPatientLinkEntity.class
?? backend/target/classes/com/somnisense/advanced/domain/UserEntity.class
?? backend/target/classes/com/somnisense/advanced/repository/AuditLogRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/ModelVersionRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/PatientConsentEventRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/PatientRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/PatientUserLinkRepository$ActiveLinkView.class
?? backend/target/classes/com/somnisense/advanced/repository/PatientUserLinkRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/PlatformRoleRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/PredictedEventIntervalRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/PredictionRunRepository$PatientRunSummaryProjection.class
?? backend/target/classes/com/somnisense/advanced/repository/PredictionRunRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/RecordingSessionRepository$PatientSessionSummaryProjection.class
?? backend/target/classes/com/somnisense/advanced/repository/RecordingSessionRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/SessionOwnerUserMapRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/SessionReviewerAssignmentRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/SessionTenantMapRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/SignalQualityAssessmentRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/StreamAssetRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/TenantMembershipRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/TenantPatientLinkRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/TenantRepository.class
?? backend/target/classes/com/somnisense/advanced/repository/UserRepository.class
?? backend/target/classes/com/somnisense/advanced/security/AccountLifecycleFilter.class
?? backend/target/classes/com/somnisense/advanced/security/DbContextHolder.class
?? backend/target/classes/com/somnisense/advanced/security/DbExecutionContext.class
?? backend/target/classes/com/somnisense/advanced/security/JdbcBackedOidcBackChannelLogoutHandler.class
?? backend/target/classes/com/somnisense/advanced/security/JdbcOidcSessionRegistry$1.class
?? backend/target/classes/com/somnisense/advanced/security/JdbcOidcSessionRegistry$2.class
?? backend/target/classes/com/somnisense/advanced/security/JdbcOidcSessionRegistry$3.class
?? backend/target/classes/com/somnisense/advanced/security/JdbcOidcSessionRegistry.class
?? backend/target/classes/com/somnisense/advanced/security/LocalJwtService.class
?? backend/target/classes/com/somnisense/advanced/security/OidcBffConfiguration$1.class
?? backend/target/classes/com/somnisense/advanced/security/OidcBffConfiguration.class
?? backend/target/classes/com/somnisense/advanced/security/RlsTransactionConfiguration$1.class
?? backend/target/classes/com/somnisense/advanced/security/RlsTransactionConfiguration.class
?? backend/target/classes/com/somnisense/advanced/security/SecurityConfig.class
?? backend/target/classes/com/somnisense/advanced/security/SessionAccessGuard.class
?? backend/target/classes/com/somnisense/advanced/security/SessionRevocationService.class
?? backend/target/classes/com/somnisense/advanced/security/StreamUploadAuthorizationFilter.class
?? backend/target/classes/com/somnisense/advanced/security/TenantContextJpaTransactionManager.class
?? backend/target/classes/com/somnisense/advanced/service/AuditService.class
?? backend/target/classes/com/somnisense/advanced/service/DurableInferenceQueueService$ClaimedRunInputs.class
?? backend/target/classes/com/somnisense/advanced/service/DurableInferenceQueueService$ClaimedRunLease.class
?? backend/target/classes/com/somnisense/advanced/service/DurableInferenceQueueService$FailureDisposition.class
?? backend/target/classes/com/somnisense/advanced/service/DurableInferenceQueueService$IntervalResult.class
?? backend/target/classes/com/somnisense/advanced/service/DurableInferenceQueueService$RecoverySummary.class
?? backend/target/classes/com/somnisense/advanced/service/DurableInferenceQueueService$StaleWorkerLeaseException.class
?? backend/target/classes/com/somnisense/advanced/service/DurableInferenceQueueService.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$CudaStatusResponse.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$FastApiHysteresisParams.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$FastApiInferAssets.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$FastApiInferRequest.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$FastApiInferResponse.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$FastApiPredictedEvent.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$FastApiQualityAuditRequest.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$FastApiQualityAuditResponse.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$FastApiTimelineSliceRequest.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$FastApiTimelineSliceResponse.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$InferenceConnectException.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient$InferenceReadTimeoutException.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiInferenceClient.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalAssetSpec.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalAudioWindow.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalControlPlaybackRequest.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalCsvMeta.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalInitPlaybackRequest.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalInspectRequest.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalInspectResponse.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalPlaybackStateResponse.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalSpo2Row.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalSpo2Window.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalWavMeta.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalWindowReadRequest.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient$InternalWindowReadResponse.class
?? backend/target/classes/com/somnisense/advanced/service/FastApiSimulatorClient.class
?? backend/target/classes/com/somnisense/advanced/service/GpuResourceLeaseService$GpuLeaseHandle.class
?? backend/target/classes/com/somnisense/advanced/service/GpuResourceLeaseService$GpuLeaseSnapshot.class
?? backend/target/classes/com/somnisense/advanced/service/GpuResourceLeaseService$StaleGpuLeaseException.class
?? backend/target/classes/com/somnisense/advanced/service/GpuResourceLeaseService.class
?? backend/target/classes/com/somnisense/advanced/service/IdentityLifecycleService$1UserAndDefaultTenant.class
?? backend/target/classes/com/somnisense/advanced/service/IdentityLifecycleService$DeferredDenyAuditException.class
?? backend/target/classes/com/somnisense/advanced/service/IdentityLifecycleService$LifecycleDecision.class
?? backend/target/classes/com/somnisense/advanced/service/IdentityLifecycleService$ResolvedActorIdentity.class
?? backend/target/classes/com/somnisense/advanced/service/IdentityLifecycleService$ReviewerEligibilityCandidate.class
?? backend/target/classes/com/somnisense/advanced/service/IdentityLifecycleService.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceOrchestrationService$1EnqueueReadSnapshot.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceOrchestrationService$1QcListSnapshot.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceOrchestrationService$1QualityReadSnapshot.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceOrchestrationService$1QueuedContext.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceOrchestrationService$1TimelineContext.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceOrchestrationService$EligibilityReject.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceOrchestrationService$InternalDenySignal.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceOrchestrationService$SessionEligibilitySnapshot.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceOrchestrationService$StreamAssetRef.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceOrchestrationService.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceProviderPort$DeferredM1BInferenceProvider.class
?? backend/target/classes/com/somnisense/advanced/service/InferenceProviderPort.class
?? backend/target/classes/com/somnisense/advanced/service/OperationalMetrics.class
?? backend/target/classes/com/somnisense/advanced/service/PatientConsentService$DeferredDenyException.class
?? backend/target/classes/com/somnisense/advanced/service/PatientConsentService.class
?? backend/target/classes/com/somnisense/advanced/service/PatientPortalSummaryService$ProjectionOutcome.class
?? backend/target/classes/com/somnisense/advanced/service/PatientPortalSummaryService$VerifiedPortalAccess.class
?? backend/target/classes/com/somnisense/advanced/service/PatientPortalSummaryService.class
?? backend/target/classes/com/somnisense/advanced/service/PatientRegistryService.class
?? backend/target/classes/com/somnisense/advanced/service/RecordingFinalizationService$1CommitResult.class
?? backend/target/classes/com/somnisense/advanced/service/RecordingFinalizationService$1SnapshotData.class
?? backend/target/classes/com/somnisense/advanced/service/RecordingFinalizationService.class
?? backend/target/classes/com/somnisense/advanced/service/SessionService$1SessionSnapshot.class
?? backend/target/classes/com/somnisense/advanced/service/SessionService.class
?? backend/target/classes/com/somnisense/advanced/service/SimulatorOrchestrationService$1SessionBundle.class
?? backend/target/classes/com/somnisense/advanced/service/SimulatorOrchestrationService.class
?? backend/target/classes/com/somnisense/advanced/service/StreamIngestService$1DbIngestOutcome.class
?? backend/target/classes/com/somnisense/advanced/service/StreamIngestService.class
?? backend/target/classes/com/somnisense/advanced/service/StreamValidator$1.class
?? backend/target/classes/com/somnisense/advanced/service/StreamValidator$FinalizationStreamMetrics.class
?? backend/target/classes/com/somnisense/advanced/service/StreamValidator.class
?? backend/target/classes/com/somnisense/advanced/storage/BlobStoragePort$StagedBlob.class
?? backend/target/classes/com/somnisense/advanced/storage/BlobStoragePort$ValidatedMetaExtractor.class
?? backend/target/classes/com/somnisense/advanced/storage/BlobStoragePort.class
?? backend/target/classes/com/somnisense/advanced/storage/LocalFilesystemBlobStorageAdapter$AtomicMoveOperation.class
?? backend/target/classes/com/somnisense/advanced/storage/LocalFilesystemBlobStorageAdapter.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$AccountStatusUpdateRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$AdminPatientUserLinkDetailResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$AdminReviewerAssignmentResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$AssignReviewerRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$AudioWindowPublicDto.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$AuditLogResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$ControlPlaybackRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$CreatePatientRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$CreateRunRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$CreateSessionRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$CreateTenantRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$CsvMetaPublicDto.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$GrantTenantMembershipRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$InitPlaybackRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$ModelVersionResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PatientConsentEventResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PatientConsentStatusResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PatientPortalSummaryResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PatientRecordResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PatientRunSummaryResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PatientSessionSummaryResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PatientUserLinkResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PlaybackStateResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PlaybackWindowResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PredictedEventResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$PredictionRunResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$ProvisionUserRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$QualityAssessmentResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$QualityCheckRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$RecordPatientConsentRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$ReviewerAssignmentResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$SessionFinalizeResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$SessionResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$Spo2RowPublicDto.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$Spo2WindowPublicDto.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$StreamAssetResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$TenantMembershipResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$TenantResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$TimelineSliceApiResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$UserAccountDetailResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$UserAccountResponse.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$WavMetaPublicDto.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$WindowReadRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos$WithdrawPatientConsentRequest.class
?? backend/target/classes/com/somnisense/advanced/web/ApiDtos.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions$ApiProblemException.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions$ChecksumMismatchException.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions$ConflictException.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions$InferenceNotReadyException.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions$InvalidRequestException.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions$InvalidStreamException.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions$PayloadTooLargeException.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions$ResourceNotFoundException.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions$StorageFailureException.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions$UpstreamInferenceException.class
?? backend/target/classes/com/somnisense/advanced/web/ApiExceptions.class
?? backend/target/classes/com/somnisense/advanced/web/AuthController$CsrfBootstrapResponse.class
?? backend/target/classes/com/somnisense/advanced/web/AuthController$LogoutResponse.class
?? backend/target/classes/com/somnisense/advanced/web/AuthController.class
?? backend/target/classes/com/somnisense/advanced/web/GlobalExceptionHandler.class
?? backend/target/classes/com/somnisense/advanced/web/GovernanceAdminController.class
?? backend/target/classes/com/somnisense/advanced/web/LocalDevAuthController.class
?? backend/target/classes/com/somnisense/advanced/web/PatientController.class
?? backend/target/classes/com/somnisense/advanced/web/PatientPortalController.class
?? backend/target/classes/com/somnisense/advanced/web/RegistryAndAuditController.class
?? backend/target/classes/com/somnisense/advanced/web/RequestCorrelation.class
?? backend/target/classes/com/somnisense/advanced/web/RequestCorrelationFilter.class
?? backend/target/classes/com/somnisense/advanced/web/SessionController.class
?? backend/target/classes/com/somnisense/advanced/web/SimulatorController.class
?? backend/target/classes/com/somnisense/advanced/web/TelemetryLog.class
?? backend/target/classes/db/migration/V10__identity_tenant_lifecycle_foundation.sql
?? backend/target/classes/db/migration/V11__oidc_bff_session_and_authorized_client.sql
?? backend/target/classes/db/migration/V12__rls_context_helpers_and_policies.sql
?? backend/target/classes/db/migration/V13__m5_patient_consent_durable_queue_and_gpu_leases.sql
?? backend/target/classes/db/migration/V1__initial_core_schema.sql
?? backend/target/classes/db/migration/V2__roles_and_seed_models.sql
?? backend/target/classes/db/migration/V3__retention_and_timeline_constraints.sql
?? backend/target/classes/db/migration/V4__tighten_app_role_privileges.sql
?? backend/target/classes/db/migration/V5__active_run_unique_index.sql
?? backend/target/classes/db/migration/V6__register_qualified_p6b_model.sql
?? backend/target/classes/db/migration/V7__recording_session_finalization.sql
?? backend/target/classes/db/migration/V8__prediction_run_quality_reference.sql
?? backend/target/classes/db/migration/V9__harden_prediction_run_lineage_immutability.sql
?? backend/target/maven-archiver/pom.properties
?? backend/target/maven-status/maven-compiler-plugin/compile/default-compile/createdFiles.lst
?? backend/target/maven-status/maven-compiler-plugin/compile/default-compile/dependencies.lst
?? backend/target/maven-status/maven-compiler-plugin/compile/default-compile/inputFiles.lst
?? backend/target/maven-status/maven-compiler-plugin/testCompile/default-testCompile/createdFiles.lst
?? backend/target/maven-status/maven-compiler-plugin/testCompile/default-testCompile/dependencies.lst
?? backend/target/maven-status/maven-compiler-plugin/testCompile/default-testCompile/inputFiles.lst
?? backend/target/somnisense-advanced-backend-0.1.0-SNAPSHOT.jar
?? backend/target/somnisense-advanced-backend-0.1.0-SNAPSHOT.jar.original
?? backend/target/surefire-reports/2026-12-10T16-51-06_029-jvmRun1.dumpstream
?? backend/target/surefire-reports/2026-12-11T16-39-29_789-jvmRun1.dumpstream
?? backend/target/surefire-reports/2026-12-12T20-50-22_246-jvmRun1.dumpstream
?? backend/target/surefire-reports/2026-12-12T21-21-30_889-jvmRun1.dump
?? backend/target/surefire-reports/2026-12-12T21-21-30_889-jvmRun1.dumpstream
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.ActuatorHealthConfigurationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.FilesystemBlobStorageContractTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M1AApplicationIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M1B2InferenceIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M1C3SimulatorIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M1C4EndToEndWorkflowIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M1C5HardeningIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M1C5UnitHardeningTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M3AIdentityTenantLifecycleIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M3BOidcBffSecurityIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M3CPoolSizeOneRlsIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M3CRlsSpringIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M3CV12RlsDatabaseMigrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M4AdminGovernanceIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M4ProvisioningValidationUnitTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M5PatientBackendUnitTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M5PatientPortalBackendIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M5PatientPortalPoolSizeOneIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M5Stage3BDurableQueueIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M5Stage3BDurableQueueUnitTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M5Stage3CGpuLeaseIntegrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M5Stage3CGpuLeaseUnitTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.M5V13DatabaseMigrationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.OperationalMetricsTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.RequestCorrelationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.SecurityConfigFailClosedTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.config.DatabaseStartupSafetyTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.storage.ArtifactReconciliationDryRunQualificationTest.xml
?? backend/target/surefire-reports/TEST-com.somnisense.advanced.storage.AtomicFilesystemPromotionTest.xml
?? backend/target/surefire-reports/com.somnisense.advanced.ActuatorHealthConfigurationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.FilesystemBlobStorageContractTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M1AApplicationIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M1B2InferenceIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M1C3SimulatorIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M1C4EndToEndWorkflowIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M1C5HardeningIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M1C5UnitHardeningTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M3AIdentityTenantLifecycleIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M3BOidcBffSecurityIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M3CPoolSizeOneRlsIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M3CRlsSpringIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M3CV12RlsDatabaseMigrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M4AdminGovernanceIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M4ProvisioningValidationUnitTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M5PatientBackendUnitTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M5PatientPortalBackendIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M5PatientPortalPoolSizeOneIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M5Stage3BDurableQueueIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M5Stage3BDurableQueueUnitTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M5Stage3CGpuLeaseIntegrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M5Stage3CGpuLeaseUnitTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.M5V13DatabaseMigrationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.OperationalMetricsTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.RequestCorrelationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.SecurityConfigFailClosedTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.config.DatabaseStartupSafetyTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.storage.ArtifactReconciliationDryRunQualificationTest.txt
?? backend/target/surefire-reports/com.somnisense.advanced.storage.AtomicFilesystemPromotionTest.txt
?? backend/target/test-classes/com/somnisense/advanced/ActuatorHealthConfigurationTest$ControlledDatabaseHealthIndicator.class
?? backend/target/test-classes/com/somnisense/advanced/ActuatorHealthConfigurationTest$IsolatedHealthApplication.class
?? backend/target/test-classes/com/somnisense/advanced/ActuatorHealthConfigurationTest.class
?? backend/target/test-classes/com/somnisense/advanced/FilesystemBlobStorageContractTest$1.class
?? backend/target/test-classes/com/somnisense/advanced/FilesystemBlobStorageContractTest.class
?? backend/target/test-classes/com/somnisense/advanced/M1AApplicationIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M1B2InferenceIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M1C3SimulatorIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M1C4EndToEndWorkflowIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M1C5HardeningIntegrationTest$1$1.class
?? backend/target/test-classes/com/somnisense/advanced/M1C5HardeningIntegrationTest$1.class
?? backend/target/test-classes/com/somnisense/advanced/M1C5HardeningIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M1C5UnitHardeningTest.class
?? backend/target/test-classes/com/somnisense/advanced/M3AIdentityTenantLifecycleIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M3BOidcBffSecurityIntegrationTest$ProdBootCheckConfig.class
?? backend/target/test-classes/com/somnisense/advanced/M3BOidcBffSecurityIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M3CPoolSizeOneRlsIntegrationTest$FaultInjectableTxConfig$1.class
?? backend/target/test-classes/com/somnisense/advanced/M3CPoolSizeOneRlsIntegrationTest$FaultInjectableTxConfig.class
?? backend/target/test-classes/com/somnisense/advanced/M3CPoolSizeOneRlsIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M3CRlsSpringIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M3CV12RlsDatabaseMigrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M4AdminGovernanceIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M4ProvisioningValidationUnitTest.class
?? backend/target/test-classes/com/somnisense/advanced/M5PatientBackendUnitTest.class
?? backend/target/test-classes/com/somnisense/advanced/M5PatientPortalBackendIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M5PatientPortalPoolSizeOneIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M5Stage3BDurableQueueIntegrationTest$SeededSession.class
?? backend/target/test-classes/com/somnisense/advanced/M5Stage3BDurableQueueIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M5Stage3BDurableQueueUnitTest.class
?? backend/target/test-classes/com/somnisense/advanced/M5Stage3CGpuLeaseIntegrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/M5Stage3CGpuLeaseUnitTest.class
?? backend/target/test-classes/com/somnisense/advanced/M5V13DatabaseMigrationTest.class
?? backend/target/test-classes/com/somnisense/advanced/OperationalMetricsTest.class
?? backend/target/test-classes/com/somnisense/advanced/RequestCorrelationTest.class
?? backend/target/test-classes/com/somnisense/advanced/SecurityConfigFailClosedTest$SecurityBootCheckConfig.class
?? backend/target/test-classes/com/somnisense/advanced/SecurityConfigFailClosedTest.class
?? backend/target/test-classes/com/somnisense/advanced/config/DatabaseStartupSafetyTest$InfrastructureProbe.class
?? backend/target/test-classes/com/somnisense/advanced/config/DatabaseStartupSafetyTest.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest$1.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest$Classification.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest$Harness$1.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest$Harness.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest$Item.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest$Ref.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest$RefProvider.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest$RefSnapshot.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest$Report.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest$VisitHook.class
?? backend/target/test-classes/com/somnisense/advanced/storage/ArtifactReconciliationDryRunQualificationTest.class
?? backend/target/test-classes/com/somnisense/advanced/storage/AtomicFilesystemPromotionTest.class
?? docker-compose.yml
?? docs/architecture/PHASE_6B_BACKEND_ARCHITECTURE_DESIGN.md
?? docs/datasets/PHASE_3A_ACQUISITION_INVENTORY_REPORT.md
?? docs/datasets/PHASE_3A_DATASET_AUDIT_PROTOCOL.md
?? docs/datasets/PHASE_3B_COHORT_COMPLETENESS_REPORT.md
?? docs/datasets/PHASE_3B_SCIENCEDB_METADATA_AUDIT.md
?? docs/datasets/PHASE_3C_ANNOTATION_HARMONISATION.md
?? docs/datasets/PHASE_3C_READER_IMPLEMENTATION_REPORT.md
?? docs/datasets/PHASE_3C_SYNCHRONISATION_FINDINGS.md
?? docs/datasets/PHASE_3D_ANNOTATION_VALIDATION_REPORT.md
?? docs/datasets/PHASE_3D_FULL_COHORT_ALIGNMENT_REPORT.md
?? docs/datasets/PHASE_3D_PHASE_GATE_DECISION.md
?? docs/datasets/PHASE_3E_ABSOLUTE_AUDIO_PSG_ALIGNMENT_REPORT.md
?? docs/datasets/PHASE_3E_ALIGNMENT_ELIGIBILITY_MATRIX.md
?? docs/datasets/PHASE_3E_PHASE_GATE_DECISION.md
?? docs/datasets/PHASE_4A_DATA_QUALITY_AND_COHORT_REPORT.md
?? docs/datasets/PHASE_4A_FEATURE_ENGINEERING_REPORT.md
?? docs/datasets/PHASE_4A_PREPROCESSING_PROTOCOL.md
?? docs/datasets/PHASE_4A_TARGET_DEFINITION_AND_WINDOW_POLICY.md
?? docs/datasets/PHASE_4B_CAUSAL_SEQUENCE_PREPROCESSING_REPORT.md
?? docs/datasets/PHASE_5A_APSAA_AUDIT_REPORT.md
?? docs/datasets/PHASE_5A_EXTERNAL_DATASET_MASTER_AUDIT.md
?? docs/datasets/PHASE_5A_LABEL_HARMONIZATION_MATRIX.md
?? docs/datasets/PHASE_5A_OSASUD_SAFETY_AND_SCHEMA_REPORT.md
?? docs/datasets/PHASE_5A_PHASE_GATE_DECISION.md
?? docs/datasets/PHASE_5A_PSG_IPA_AUDIT_REPORT.md
?? docs/datasets/PHASE_5A_SLPDB_AUDIT_REPORT.md
?? docs/datasets/PHASE_5A_UCDDB_AUDIT_REPORT.md
?? docs/datasets/PHASE_5B01_ANNOTATION_HARMONIZATION_REPORT.md
?? docs/datasets/PHASE_5B01_APSAA_READER_REPORT.md
?? docs/datasets/PHASE_5B01_CAUSAL_RESAMPLING_REPORT.md
?? docs/datasets/PHASE_5B01_SIGNAL_COMPATIBILITY_REPORT.md
?? docs/datasets/PHASE_5B01_SYNCHRONIZATION_REPORT.md
?? docs/datasets/PHASE_5B02_ANNOTATION_ROBUSTNESS_REPORT.md
?? docs/datasets/PHASE_5B02_OSASUD_CONTROLLED_SCHEMA_REPORT.md
?? docs/datasets/PHASE_5B02_PSG_IPA_INTERSCORER_REPORT.md
?? docs/datasets/PHASE_5B02_RESAMPLING_SENSITIVITY_REPORT.md
?? docs/datasets/PHASE_5C_AUDIO_DATA_AVAILABILITY_AND_SYNC_REPORT.md
?? docs/datasets/PHASE_5C_AUDIO_FEATURE_AND_QUALITY_REPORT.md
?? docs/datasets/PHASE_5C_CAUSAL_AUDIO_PREPROCESSING_SPEC.md
?? docs/datasets/PHASE_5C_SCIENCEDB_AUDIO_EXPLORATORY_REPORT.md
?? docs/engineering/ADR_001_ARCHITECTURE_RECONCILIATION.md
?? docs/engineering/API_AND_DATA_CONTRACT_PLAN.md
?? docs/engineering/BACKEND_IMPLEMENTATION_PLAN.md
?? docs/engineering/DATABASE_BACKUP_AND_RESTORE_RUNBOOK.md
?? docs/engineering/DATABASE_DESIGN_AND_MIGRATION_PLAN.md
?? docs/engineering/DEVELOPER_HANDOFF_GUIDE.md
?? docs/engineering/ENGINEERING_BASELINE_AUDIT.md
?? docs/engineering/ENGINEERING_MILESTONE_AND_ACCEPTANCE_PLAN.md
?? docs/engineering/ENVIRONMENT_AND_SECURITY_CONFIGURATION.md
?? docs/engineering/FRONTEND_IMPLEMENTATION_PLAN.md
?? docs/engineering/KEYCLOAK_LOCAL_OIDC_RUNBOOK.md
?? docs/engineering/LOCAL_OPERATIONS_RUNBOOK.md
?? docs/engineering/M1B2_VERIFICATION_REPORT.md
?? docs/engineering/M1B_FASTAPI_SERVICE_IMPLEMENTATION_REPORT.md
?? docs/engineering/M1B_MODEL_VALIDATION_PROTOCOL.md
?? docs/engineering/M1B_RUNTIME_BUNDLE_QUALIFICATION_REPORT.md
?? docs/engineering/M1B_RUNTIME_BUNDLE_SPECIFICATION.md
?? docs/engineering/M6_A_ARTIFACT_RECONCILIATION_DESIGN.md
?? docs/engineering/M6_A_RECONCILIATION_DRY_RUN_QUALIFICATION.md
?? docs/engineering/M6_A_STORAGE_DURABILITY_SPECIFICATION.md
?? docs/engineering/PRODUCTION_READINESS_RLS_AND_OIDC_SPEC.md
?? docs/engineering/RUNTIME_BUNDLE_PROVISIONING_AND_VERIFICATION_GUIDE.md
?? docs/engineering/SOMNISENSE_ADVANCED_FINAL_PROJECT_HANDOFF.md
?? docs/engineering/VIRTUAL_SIMULATOR_IMPLEMENTATION_PLAN.md
?? docs/engineering/WINDOWS_11_DEVELOPER_SETUP.md
?? docs/milestones/frontend/M1_D2_RECORDING_MANAGEMENT_FINAL_REPORT.md
?? docs/milestones/frontend/M1_D3_SIMULATOR_UI_FINAL_REPORT.md
?? docs/milestones/frontend/M1_D4_QUALITY_AND_INFERENCE_UI_FINAL_REPORT.md
?? docs/milestones/frontend/M1_D5_EVENT_ANALYSIS_TIMELINE_FINAL_REPORT.md
?? docs/milestones/frontend/M1_E_FRONTEND_QUALIFICATION_FINAL_REPORT.md
?? docs/milestones/integration/A0_RECONCILIATION_REPORT.md
?? docs/milestones/integration/M1_F1_ENVIRONMENT_READINESS_REPORT.md
?? docs/milestones/integration/M1_F2_DATABASE_BACKEND_BRINGUP_REPORT.md
?? docs/milestones/integration/M1_F3_FRONTEND_GATEWAY_INTEGRATION_REPORT.md
?? docs/milestones/integration/M1_F4_SIMULATOR_LIVE_INTEGRATION_REPORT.md
?? docs/milestones/integration/M1_F5_QUALITY_AND_INFERENCE_LIVE_INTEGRATION_REPORT.md
?? docs/milestones/integration/M1_F6_COMPLETE_RESEARCHER_WORKFLOW_E2E_REPORT.md
?? docs/milestones/integration/M1_F7_FINAL_SYSTEM_QUALIFICATION_REPORT.md
?? docs/milestones/integration/M5_DOCUMENTATION_SYNCHRONIZATION_REPORT.md
?? docs/milestones/integration/M5_STAGE5A_INFRASTRUCTURE_BRINGUP_REPORT.md
?? docs/milestones/integration/M5_STAGE5B_AUTHENTICATION_RBAC_REPORT.md
?? docs/milestones/integration/M5_STAGE5C_PATIENT_REGISTRY_PORTAL_E2E_REPORT.md
?? docs/milestones/integration/M5_STAGE5D_FULL_INFERENCE_E2E_REPORT.md
?? docs/milestones/integration/M5_STAGE5E_RESILIENCE_FAILURE_TEST_REPORT.md
?? docs/milestones/integration/M5_STAGE5F_FINAL_ACCEPTANCE_REPORT.md
?? docs/milestones/integration/M5_STAGE5_ENVIRONMENT_PREFLIGHT.md
?? docs/milestones/integration/M5_STAGE5_ISOLATED_DATABASE_REPORT.md
?? docs/milestones/integration/M6_FINAL_ACCEPTANCE_REPORT.md
?? docs/milestones/integration/P0_MASTER_RISK_REGISTER.md
?? docs/milestones/integration/P1_CONFIGURATION_SAFETY_REMEDIATION_REPORT.md
?? docs/milestones/platform/M2_A_PYTHON_ENVIRONMENT_REPRODUCIBILITY_REPORT.md
?? docs/milestones/platform/M2_B_PORTABLE_CONFIGURATION_FINAL_REPORT.md
?? docs/milestones/platform/M2_C_DEVELOPER_DOCUMENTATION_FINAL_REPORT.md
?? docs/milestones/platform/M2_D_SECURITY_AND_GOVERNANCE_UI_FINAL_REPORT.md
?? docs/milestones/platform/M2_G1_REPRODUCIBILITY_AND_PLATFORM_READINESS_AUDIT.md
?? docs/milestones/platform/M3_A_IDENTITY_TENANT_LIFECYCLE_IMPLEMENTATION_REPORT.md
?? docs/milestones/platform/M3_B_G1_OIDC_PROVIDER_SELECTION_BFF_ARCHITECTURE_READINESS.md
?? docs/milestones/platform/M3_B_G2_IDENTITY_DEPLOYMENT_ARCHITECTURE.md
?? docs/milestones/platform/M3_B_G2_OIDC_PROVIDER_DECISION.md
?? docs/milestones/platform/M3_B_OIDC_BFF_IMPLEMENTATION_REPORT.md
?? docs/milestones/platform/M3_C_CANONICAL_CUTOVER_PREFLIGHT_REPORT.md
?? docs/milestones/platform/M3_C_CANONICAL_V12_CUTOVER_REPORT.md
?? docs/milestones/platform/M3_C_G1_IMPLEMENTATION_READINESS_REPORT.md
?? docs/milestones/platform/M3_C_G1_RLS_TENANT_CONTEXT_ARCHITECTURE.md
?? docs/milestones/platform/M3_C_G1_RLS_THREAT_MODEL_AND_SECURITY_ACCEPTANCE_MATRIX.md
?? docs/milestones/platform/M3_C_G1_SCHEMA_POLICY_COVERAGE_MATRIX.md
?? docs/milestones/platform/M3_C_I1_BACKUP_RESTORE_REPORT.md
?? docs/milestones/platform/M3_C_I2_FAILURE_DIAGNOSIS_REPORT.md
?? docs/milestones/platform/M3_C_I2_V12_RLS_IMPLEMENTATION_REPORT.md
?? docs/milestones/platform/M3_C_I3_SPRING_BOOT_RLS_INTEGRATION_REPORT.md
?? docs/milestones/platform/M3_C_PRE_CUTOVER_READINESS_REPORT.md
?? docs/milestones/platform/M3_G1_IDENTITY_AND_TENANT_ISOLATION_ARCHITECTURE.md
?? docs/milestones/platform/M3_G1_THREAT_MODEL_AND_SECURITY_ACCEPTANCE_MATRIX.md
?? docs/milestones/platform/M4_ADMIN_GOVERNANCE_IMPLEMENTATION_REPORT.md
?? docs/milestones/platform/M4_QUALITY_GATE_REVIEW_REPORT.md
?? docs/planning/DATASET_STRATEGY_REVISION.md
?? docs/planning/PHASE_6B_RESEARCH_CHARTER_AND_PLAN.md
?? docs/project-management/DOCUMENTATION_ORGANIZATION_REPORT.md
?? docs/research/PHASE_3A_EXPERIMENTAL_DESIGN.md
?? docs/research/PHASE_3D_ANNOTATION_INTERPRETATION_ERRATUM.md
?? docs/research/PHASE_4A1_BASELINE_CLOSEOUT_REPORT.md
?? docs/research/PHASE_4A1_CAUSALITY_VERIFICATION_REPORT.md
?? docs/research/PHASE_4A1_PAIRED_STATISTICAL_COMPARISON.md
?? docs/research/PHASE_4A_BASELINE_EXPERIMENT_REPORT.md
?? docs/research/PHASE_4A_PHASE_GATE_DECISION.md
?? docs/research/PHASE_4A_VALIDATION_AND_STATISTICAL_REPORT.md
?? docs/research/PHASE_4B1_INFERENCE_BENCHMARK_REPORT.md
?? docs/research/PHASE_4B1_RELEASE_AUDIT_REPORT.md
?? docs/research/PHASE_4B1_RELEASE_GATE_DECISION.md
?? docs/research/PHASE_4B1_REPRODUCIBILITY_REPORT.md
?? docs/research/PHASE_4B1_SIGNAL_AND_TIMING_AUDIT.md
?? docs/research/PHASE_4B_01_CNN_EXPERIMENT_REPORT.md
?? docs/research/PHASE_4B_EXTERNAL_COHORT_VALIDATION_PLAN.md
?? docs/research/PHASE_4B_FALSE_ALARM_AND_EVENT_LOCALIZATION_REPORT.md
?? docs/research/PHASE_4B_MODEL_COMPARISON_REPORT.md
?? docs/research/PHASE_4B_PHASE_GATE_DECISION.md
?? docs/research/PHASE_4B_TEMPORAL_MODEL_EXPERIMENTAL_DESIGN.md
?? docs/research/PHASE_4B_TEMPORAL_TARGET_CONTRACT.md
?? docs/research/PHASE_4B_VALIDATION_AND_STATISTICAL_REPORT.md
?? docs/research/PHASE_5B01_PHASE_GATE_DECISION.md
?? docs/research/PHASE_5B01_ZERO_SHOT_VALIDATION_REPORT.md
?? docs/research/PHASE_5B02_FALSE_ALARM_OPERATING_POINT_REPORT.md
?? docs/research/PHASE_5B02_PHASE_GATE_DECISION.md
?? docs/research/PHASE_5B02_TARGET_DOMAIN_ADAPTATION_REPORT.md
?? docs/research/PHASE_5B02_ZERO_SHOT_CALIBRATION_AUDIT.md
?? docs/research/PHASE_5C_APSAA_RESPIRATORY_AUDIO_BASELINE_REPORT.md
?? docs/research/PHASE_5C_APSAA_SNORE_BASELINE_REPORT.md
?? docs/research/PHASE_5C_PHASE_GATE_DECISION.md
?? docs/research/PHASE_5C_PHYSIOLOGY_COMPARISON_AND_COMPLEMENTARITY_REPORT.md
?? docs/research/PHASE_5D_ALARM_BUDGET_AND_ROBUSTNESS_REPORT.md
?? docs/research/PHASE_5D_CAUSALITY_AND_SYNCHRONIZATION_AUDIT.md
?? docs/research/PHASE_5D_FUSION_ARCHITECTURE_AND_DATAFLOW.md
?? docs/research/PHASE_5D_LATE_FUSION_BASELINE_REPORT.md
?? docs/research/PHASE_5D_MULTIMODAL_RESEARCH_PROTOCOL.md
?? docs/research/PHASE_5D_NESTED_PATIENT_SPLIT_AND_LEAKAGE_AUDIT.md
?? docs/research/PHASE_5D_PAIRED_STATISTICAL_COMPARISON.md
?? docs/research/PHASE_5D_PHASE_GATE_DECISION.md
?? docs/research/PHASE_5D_QUALITY_AWARE_FUSION_REPORT.md
?? docs/research/PHASE_6A_AUDIO_CLIPPING_AND_QUALITY_SAFETY_REPORT.md
?? docs/research/PHASE_6A_BOUNDARY_PRESERVING_FUSION_REPORT.md
?? docs/research/PHASE_6A_BOUNDED_GATE_DESIGN_AND_VERIFICATION.md
?? docs/research/PHASE_6A_CAUSALITY_AND_SYNCHRONIZATION_REPORT.md
?? docs/research/PHASE_6A_CROSS_COHORT_ACOUSTIC_ROBUSTNESS_REPORT.md
?? docs/research/PHASE_6A_MISSING_MODALITY_AND_DEGRADATION_REPORT.md
?? docs/research/PHASE_6A_PAIRED_STATISTICAL_COMPARISON.md
?? docs/research/PHASE_6A_PATIENT_OPERATING_POINT_REPORT.md
?? docs/research/PHASE_6A_PHASE_GATE_DECISION.md
?? docs/research/PHASE_6B_FINAL_RESEARCH_REPORT.md
?? frontend/.env.example
?? frontend/.gitignore
?? frontend/eslint.config.js
?? frontend/index.html
?? frontend/package-lock.json
?? frontend/package.json
?? frontend/src/App.tsx
?? frontend/src/app/AppProviders.tsx
?? frontend/src/app/routes.tsx
?? frontend/src/components/admin/AuditGovernancePanel.tsx
?? frontend/src/components/admin/ReviewerOversightPanel.tsx
?? frontend/src/components/admin/TenantGovernancePanel.tsx
?? frontend/src/components/admin/UserGovernancePanel.tsx
?? frontend/src/components/admin/index.ts
?? frontend/src/components/auth/LocalDevAuthDialog.tsx
?? frontend/src/components/auth/ProtectedRoute.tsx
?? frontend/src/components/auth/RequireRole.tsx
?? frontend/src/components/auth/SessionStatusControl.tsx
?? frontend/src/components/auth/index.ts
?? frontend/src/components/event-analysis/EventDetailPanel.tsx
?? frontend/src/components/event-analysis/EventIntervalsTable.tsx
?? frontend/src/components/event-analysis/EventTimelineViewer.tsx
?? frontend/src/components/event-analysis/index.ts
?? frontend/src/components/inference/InferenceLaunchPanel.tsx
?? frontend/src/components/inference/InitiateInferenceDialog.tsx
?? frontend/src/components/inference/PredictionRunDetailPanel.tsx
?? frontend/src/components/inference/index.ts
?? frontend/src/components/layout/AppShell.tsx
?? frontend/src/components/layout/MobileNavDrawer.tsx
?? frontend/src/components/layout/NonClinicalBanner.tsx
?? frontend/src/components/layout/SidebarNav.tsx
?? frontend/src/components/layout/TopHeader.tsx
?? frontend/src/components/layout/index.ts
?? frontend/src/components/patients/AccountLifecycleErrorState.tsx
?? frontend/src/components/patients/AdminPatientLinksOverviewCard.tsx
?? frontend/src/components/patients/PatientDirectoryPanel.tsx
?? frontend/src/components/patients/PatientProfileAndConsentPanel.tsx
?? frontend/src/components/patients/index.ts
?? frontend/src/components/portal/PatientConsentCard.tsx
?? frontend/src/components/portal/PatientSummarySection.tsx
?? frontend/src/components/portal/index.ts
?? frontend/src/components/quality/QualityAssessmentInspector.tsx
?? frontend/src/components/quality/QualityEligibilityCard.tsx
?? frontend/src/components/quality/index.ts
?? frontend/src/components/recordings/CreateSessionDialog.tsx
?? frontend/src/components/recordings/FinalizeSessionDialog.tsx
?? frontend/src/components/recordings/ProvenanceBadge.tsx
?? frontend/src/components/recordings/ReviewerAssignmentsCard.tsx
?? frontend/src/components/recordings/SessionSelectorCard.tsx
?? frontend/src/components/recordings/StreamAssetCard.tsx
?? frontend/src/components/recordings/index.ts
?? frontend/src/components/simulator/AudioEnvelopePreview.tsx
?? frontend/src/components/simulator/EligibilitySummaryCard.tsx
?? frontend/src/components/simulator/FinalizePlaybackSlotDialog.tsx
?? frontend/src/components/simulator/PlaybackControlsPanel.tsx
?? frontend/src/components/simulator/Spo2WindowPanel.tsx
?? frontend/src/components/simulator/index.ts
?? frontend/src/components/ui/Badge.tsx
?? frontend/src/components/ui/Button.tsx
?? frontend/src/components/ui/Card.tsx
?? frontend/src/components/ui/EmptyState.tsx
?? frontend/src/components/ui/ErrorBoundary.tsx
?? frontend/src/components/ui/ErrorState.tsx
?? frontend/src/components/ui/IconButton.tsx
?? frontend/src/components/ui/Input.tsx
?? frontend/src/components/ui/Label.tsx
?? frontend/src/components/ui/LoadingState.tsx
?? frontend/src/components/ui/Separator.tsx
?? frontend/src/components/ui/StatusBadge.tsx
?? frontend/src/components/ui/Tooltip.tsx
?? frontend/src/components/ui/index.ts
?? frontend/src/config/navigation.ts
?? frontend/src/hooks/index.ts
?? frontend/src/hooks/useAdminGovernance.ts
?? frontend/src/hooks/useAssignReviewerMutation.ts
?? frontend/src/hooks/useAuditLogsQuery.ts
?? frontend/src/hooks/useCreateSessionMutation.ts
?? frontend/src/hooks/useEnqueueRunMutation.ts
?? frontend/src/hooks/useFinalizeSessionMutation.ts
?? frontend/src/hooks/useGatewayHealthQuery.ts
?? frontend/src/hooks/useModelsQuery.ts
?? frontend/src/hooks/usePatientPortal.ts
?? frontend/src/hooks/usePatients.ts
?? frontend/src/hooks/useQualityAssessmentsQuery.ts
?? frontend/src/hooks/useRevokeReviewerMutation.ts
?? frontend/src/hooks/useRunEventsQuery.ts
?? frontend/src/hooks/useRunQualityCheckMutation.ts
?? frontend/src/hooks/useRunTimelineQuery.ts
?? frontend/src/hooks/useRunsQuery.ts
?? frontend/src/hooks/useSessionDetailQuery.ts
?? frontend/src/hooks/useSessionSelection.ts
?? frontend/src/hooks/useSessionsQuery.ts
?? frontend/src/hooks/useSimulatorPlayback.ts
?? frontend/src/hooks/useUploadStreamMutation.ts
?? frontend/src/lib/api/client.ts
?? frontend/src/lib/api/csrf.ts
?? frontend/src/lib/api/env.ts
?? frontend/src/lib/api/errors.ts
?? frontend/src/lib/api/index.ts
?? frontend/src/lib/api/signals.ts
?? frontend/src/lib/auth/AuthProvider.tsx
?? frontend/src/lib/auth/authAdapter.ts
?? frontend/src/lib/auth/authContext.ts
?? frontend/src/lib/auth/index.ts
?? frontend/src/lib/auth/jwtClaims.ts
?? frontend/src/lib/auth/tokenStore.ts
?? frontend/src/lib/cn.ts
?? frontend/src/lib/inference/index.ts
?? frontend/src/lib/inference/inferenceDomain.ts
?? frontend/src/lib/patients/validation.ts
?? frontend/src/lib/quality/index.ts
?? frontend/src/lib/quality/qualityDomain.ts
?? frontend/src/lib/query/QueryProvider.tsx
?? frontend/src/lib/query/index.ts
?? frontend/src/lib/query/queryClient.ts
?? frontend/src/lib/query/queryKeys.ts
?? frontend/src/lib/recordings/filePrechecks.ts
?? frontend/src/lib/recordings/index.ts
?? frontend/src/lib/recordings/validation.ts
?? frontend/src/lib/simulator/eligibility.ts
?? frontend/src/lib/simulator/index.ts
?? frontend/src/lib/simulator/pcm16.ts
?? frontend/src/lib/simulator/spo2Series.ts
?? frontend/src/lib/simulator/validation.ts
?? frontend/src/lib/timeline/index.ts
?? frontend/src/lib/timeline/timelineDomain.ts
?? frontend/src/main.tsx
?? frontend/src/pages/GatewayAccessPage.tsx
?? frontend/src/pages/NotFoundPage.tsx
?? frontend/src/pages/OverviewPage.tsx
?? frontend/src/pages/PlannedModulePage.tsx
?? frontend/src/pages/admin/AdminGovernancePage.tsx
?? frontend/src/pages/event-analysis/EventAnalysisPage.tsx
?? frontend/src/pages/inference/InferenceRunsPage.tsx
?? frontend/src/pages/inference/index.ts
?? frontend/src/pages/lazyPages.tsx
?? frontend/src/pages/patients/PatientRegistryPage.tsx
?? frontend/src/pages/portal/PatientPortalPage.tsx
?? frontend/src/pages/quality/SignalQualityPage.tsx
?? frontend/src/pages/quality/index.ts
?? frontend/src/pages/recordings/RecordingDetailPage.tsx
?? frontend/src/pages/recordings/RecordingsPage.tsx
?? frontend/src/pages/recordings/index.ts
?? frontend/src/pages/research/ResearchPage.tsx
?? frontend/src/pages/settings/SettingsPage.tsx
?? frontend/src/pages/simulator/SimulatorPage.tsx
?? frontend/src/pages/simulator/index.ts
?? frontend/src/styles/index.css
?? frontend/src/styles/tokens.css
?? frontend/src/test/accessibilityAndBoundaries.test.tsx
?? frontend/src/test/accessibilityAxe.test.tsx
?? frontend/src/test/apiClient.test.tsx
?? frontend/src/test/appShellAndRouting.test.tsx
?? frontend/src/test/authAndQueryIntegration.test.tsx
?? frontend/src/test/bffOidcAuthAndCsrf.test.tsx
?? frontend/src/test/eventAnalysisWorkflow.test.tsx
?? frontend/src/test/eventTimelineUtilsAndApi.test.ts
?? frontend/src/test/governanceWorkflow.test.tsx
?? frontend/src/test/patientRegistryAndPortalWorkflow.test.tsx
?? frontend/src/test/qualityAndInferenceUtilsAndApi.test.ts
?? frontend/src/test/qualityAndInferenceWorkflow.test.tsx
?? frontend/src/test/recordingsValidationAndUpload.test.tsx
?? frontend/src/test/recordingsWorkflow.test.tsx
?? frontend/src/test/reliabilityMatrix.test.tsx
?? frontend/src/test/setup.ts
?? frontend/src/test/simulatorUtilsAndApi.test.ts
?? frontend/src/test/simulatorWorkflow.test.tsx
?? frontend/src/test/uiPrimitives.test.tsx
?? frontend/src/types/api/index.ts
?? frontend/src/vite-env.d.ts
?? frontend/tsconfig.app.json
?? frontend/tsconfig.json
?? frontend/tsconfig.node.json
?? frontend/vite.config.ts
?? frontend/vitest.config.ts
?? inference_service/README.md
?? inference_service/pyproject.toml
?? inference_service/scripts/build_runtime_bundle.py
?? inference_service/somnisense_inference/__init__.py
?? inference_service/somnisense_inference/audio_safety.py
?? inference_service/somnisense_inference/bundle.py
?? inference_service/somnisense_inference/config.py
?? inference_service/somnisense_inference/gpu_admission.py
?? inference_service/somnisense_inference/inference_engine.py
?? inference_service/somnisense_inference/main.py
?? inference_service/somnisense_inference/quality_audit.py
?? inference_service/somnisense_inference/schemas.py
?? inference_service/somnisense_inference/security.py
?? inference_service/tests/test_api_and_quality_audit.py
?? inference_service/tests/test_audio_resource_safety.py
?? inference_service/tests/test_gpu_admission_and_fencing.py
?? inference_service/tests/test_inference_and_stress_matrix.py
?? inference_service/tests/test_security_and_bundle.py
?? inference_service/uv.lock
?? infra/keycloak/bootstrap-oidc-test.ps1
?? infra/keycloak/realm-somnisense-research.json
?? infra/postgres/admin/Invoke-FirstSystemAdminBootstrap.ps1
?? infra/postgres/admin/bootstrap_first_system_admin.sql
?? infra/postgres/init/01_init_roles.sh
?? node_modules/.vite/vitest/CACHEDIR.TAG
?? node_modules/.vite/vitest/da39a3ee5e6b4b0d3255bfef95601890afd80709/results.json
?? node_modules/.vitest-cache/444a027d852bad89a38627744056552f7b7f4fac
?? node_modules/.vitest-cache/661d05a372dfa7ca598e240f6e5196faf3370b08
?? node_modules/.vitest-cache/8bb55eca63fa139ddcb10f5968e21ef74830ad21
?? node_modules/.vitest-cache/CACHEDIR.TAG
?? node_modules/.vitest-cache/_manifest-SOMNISENSE_ADVANCED-98ca16fd.json
?? node_modules/.vitest-cache/_metadata.json
?? simulator/pyproject.toml
?? simulator/somnisense_sim/__init__.py
?? simulator/somnisense_sim/clock.py
?? simulator/somnisense_sim/config.py
?? simulator/somnisense_sim/csv_source.py
?? simulator/somnisense_sim/errors.py
?? simulator/somnisense_sim/integrity.py
?? simulator/somnisense_sim/playback.py
?? simulator/somnisense_sim/playback_adapter.py
?? simulator/somnisense_sim/provenance.py
?? simulator/somnisense_sim/states.py
?? simulator/somnisense_sim/wav_source.py
?? simulator_service/README.md
?? simulator_service/pyproject.toml
?? simulator_service/somnisense_sim_service/__init__.py
?? simulator_service/somnisense_sim_service/config.py
?? simulator_service/somnisense_sim_service/main.py
?? simulator_service/somnisense_sim_service/registry.py
?? simulator_service/somnisense_sim_service/schemas.py
?? simulator_service/somnisense_sim_service/security.py
?? simulator_service/tests/conftest.py
?? simulator_service/tests/test_simulator_api.py
?? simulator_service/uv.lock
?? src/somnisense_advanced/__init__.py
?? src/somnisense_advanced/data/__init__.py
?? src/somnisense_advanced/data/audio_sync.py
?? src/somnisense_advanced/data/readers/__init__.py
?? src/somnisense_advanced/data/readers/apsaa.py
?? src/somnisense_advanced/data/readers/sciencedb19070.py
?? src/somnisense_advanced/evaluation/__init__.py
?? src/somnisense_advanced/evaluation/calibration.py
?? src/somnisense_advanced/evaluation/metrics.py
?? src/somnisense_advanced/evaluation/postprocessing.py
?? src/somnisense_advanced/features/__init__.py
?? src/somnisense_advanced/features/audio_causal.py
?? src/somnisense_advanced/features/audio_quality_phase6b.py
?? src/somnisense_advanced/features/physiological.py
?? src/somnisense_advanced/models/__init__.py
?? src/somnisense_advanced/models/audio_baselines.py
?? src/somnisense_advanced/models/calibration_phase6b.py
?? src/somnisense_advanced/models/causal_temporal.py
?? src/somnisense_advanced/models/cross_cohort_audio.py
?? src/somnisense_advanced/models/multimodal_fusion.py
?? src/somnisense_advanced/models/multimodal_fusion_phase6a.py
?? src/somnisense_advanced/models/physiological_baselines.py
?? src/somnisense_advanced/preprocessing/__init__.py
?? src/somnisense_advanced/preprocessing/causal_sequence.py
?? src/somnisense_advanced/preprocessing/phys_pipeline.py
?? tests/data/test_apsaa_reader_and_zeroshot.py
?? tests/data/test_phase4a_physiological_pipeline.py
?? tests/data/test_phase4b_causal_temporal.py
?? tests/data/test_phase5b02_calibration_and_robustness.py
?? tests/data/test_phase5c_audio_baselines.py
?? tests/data/test_phase5c_audio_sync.py
?? tests/data/test_phase5c_causal_audio_features.py
?? tests/data/test_phase5d_multimodal_fusion.py
?? tests/data/test_phase6a_fusion_hardening.py
?? tests/data/test_phase6b_quality_and_calibration.py
?? tests/data/test_sciencedb19070_reader.py
?? tests/simulator/conftest.py
?? tests/simulator/test_config_and_provenance.py
?? tests/simulator/test_csv_source.py
?? tests/simulator/test_lifecycle_and_playback.py
?? tests/simulator/test_playback_signal_integration.py
?? tests/simulator/test_wav_source.py
```
