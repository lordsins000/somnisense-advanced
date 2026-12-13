# SOMNISENSE ADVANCED — P1 Configuration Safety Remediation Report

**Implementation report date:** 2026-12-12  
**Latest verification:** 2026-12-13  
**Scope:** Backend datasource/Flyway startup protection and its tests/documentation  
**Current closure status:** **BLOCKED PENDING VERIFICATION** — implementation is present and the 16-case startup-safety suite passes, but two required filesystem security regressions errored and the M4 Testcontainers class was not rerun under the no-container restriction. Historical addenda below retain their as-of verdicts.

## 1. Executive summary

The unsafe configuration path recorded as P0-05 has been changed. The base configuration no longer defaults to a local database host, Flyway is no longer implicitly enabled in the base profile, and an early Spring bean-factory post-processor validates effective datasource/Flyway settings before regular singleton initialization. The local profile still targets isolated `127.0.0.1:5435`; it requires Flyway disabled. Local canonical `:5434` is rejected whether Flyway is enabled or disabled. Docker Compose retains its canonical host-port default `5434` through a variable separate from the backend database target.

The new 16-case configuration test class did not run. The Maven wrapper failed before Maven launch; invoking the already-cached Maven 3.9.16 distribution offline reached compilation but failed accessing `jul-to-slf4j-2.0.20.jar`. No database, migration, or service was accessed. P0-05 should therefore be treated as **mitigated in code/configuration, pending executable verification**.

## 2. Original problem and root cause

The previous `application.yml` supplied a local `:5434` datasource fallback and `spring.flyway.enabled: true`. Since `:5434` is the canonical PostgreSQL database frozen at V12, an ordinary launch with usable migrator credentials could invoke Flyway against that database. `.env.example` also coupled the backend database port to Compose's published host port. The runbook depended on operators overriding both unsafe defaults correctly.

The root cause was a fail-open configuration contract: database target and migration intent were implicit and could be inherited from profile/environment precedence without a central check.

## 3. Implementation plan and design

1. Resolve Spring's effective datasource URL, Hikari JDBC URL override, Flyway URL/enabled flag, JNDI setting, and active profiles.
2. Reject missing/malformed settings, unknown JNDI targets, conflicting `local`/`prod`, and protected canonical local `:5434` targets before ordinary singleton initialization.
3. Keep local runtime on `:5435` with Flyway disabled; require production to provide an explicit database host and Flyway value while retaining explicit production Flyway capability.
4. Separate Compose's host binding variable from the backend's connection port.
5. Test configuration binding and fail-before-infrastructure behavior without opening a database connection.

The validator uses Spring `Binder` against the effective `Environment`. A static `BeanFactoryPostProcessor` validates during bean-factory post-processing; its test probe asserts a regular `DataSource` bean was not initialized for rejected configuration. Unrecognized explicit `spring.datasource.type` implementations are rejected because the guard cannot prove they honor the validated JDBC URL; Spring Boot's default Hikari implementation remains supported.

## 4. Files inspected

- `backend/src/main/resources/application.yml`, `application-local.yml`
- `backend/src/main/java/com/somnisense/advanced/SomnisenseAdvancedApplication.java`
- `backend/src/main/java/com/somnisense/advanced/config/DatabaseStartupSafetyConfiguration.java`
- `backend/src/main/java/com/somnisense/advanced/config/DatabaseStartupSafetyValidator.java`
- `backend/pom.xml`
- `backend/src/test/java/com/somnisense/advanced/config/DatabaseStartupSafetyTest.java`
- All 14 existing backend Testcontainers integration classes listed in §5
- `.env.example`, `docker-compose.yml`
- `README.md`
- `docs/engineering/LOCAL_OPERATIONS_RUNBOOK.md`
- `docs/engineering/ENVIRONMENT_AND_SECURITY_CONFIGURATION.md`
- `docs/engineering/WINDOWS_11_DEVELOPER_SETUP.md`
- `docs/engineering/SOMNISENSE_ADVANCED_FINAL_PROJECT_HANDOFF.md`
- `docs/milestones/integration/P0_MASTER_RISK_REGISTER.md`
- `docs/milestones/integration/A0_RECONCILIATION_REPORT.md`
- `docs/milestones/integration/M6_FINAL_ACCEPTANCE_REPORT.md`
- Relevant documented M5 database baseline and V13 migration references; migration contents were not changed or executed.

## 5. Files changed

**Application/configuration:**

- `backend/src/main/resources/application.yml`
- `backend/src/main/resources/application-local.yml`
- `backend/src/main/java/com/somnisense/advanced/config/DatabaseStartupSafetyConfiguration.java` (added)
- `backend/src/main/java/com/somnisense/advanced/config/DatabaseStartupSafetyValidator.java` (added)
- `.env.example`
- `docker-compose.yml`

**Tests:**

- `backend/src/test/java/com/somnisense/advanced/config/DatabaseStartupSafetyTest.java` (added; 16 test cases)
- Fourteen application Testcontainers contexts explicitly enable Flyway for dynamically assigned disposable database targets: `M1AApplicationIntegrationTest.java`, `M1B2InferenceIntegrationTest.java`, `M1C3SimulatorIntegrationTest.java`, `M1C4EndToEndWorkflowIntegrationTest.java`, `M1C5HardeningIntegrationTest.java`, `M3AIdentityTenantLifecycleIntegrationTest.java`, `M3BOidcBffSecurityIntegrationTest.java`, `M3CPoolSizeOneRlsIntegrationTest.java`, `M3CRlsSpringIntegrationTest.java`, `M4AdminGovernanceIntegrationTest.java`, `M5PatientPortalBackendIntegrationTest.java`, `M5PatientPortalPoolSizeOneIntegrationTest.java`, `M5Stage3BDurableQueueIntegrationTest.java`, and `M5Stage3CGpuLeaseIntegrationTest.java`. The two migration-specific Testcontainers harnesses, `M3CV12RlsDatabaseMigrationTest.java` and `M5V13DatabaseMigrationTest.java`, invoke Flyway directly and do not set the Spring property.

**Documentation:**

- `README.md`
- `docs/engineering/LOCAL_OPERATIONS_RUNBOOK.md`
- `docs/engineering/ENVIRONMENT_AND_SECURITY_CONFIGURATION.md`
- `docs/engineering/WINDOWS_11_DEVELOPER_SETUP.md`
- `docs/milestones/integration/P0_MASTER_RISK_REGISTER.md` (dated follow-up; historical P0-05 text and verdict retained)
- `docs/milestones/integration/P1_CONFIGURATION_SAFETY_REMEDIATION_REPORT.md` (this report)

No handoff change was needed: its documented isolated local target and canonical V12 boundary remain consistent.

## 6. Configuration behavior after the change

| Context | Effective policy |
|---|---|
| Base/production | No implicit local host; database host and `SPRING_FLYWAY_ENABLED` must be supplied explicitly. Explicit production Flyway `true` or `false` remains supported. |
| `local` profile | YAML selects loopback `:5435`; ordinary runtime requires `SPRING_FLYWAY_ENABLED=false`. Missing/true Flyway at `:5435` fails closed. |
| Canonical local `:5434` | Rejected in ordinary application startup, independent of Flyway state. The guard also validates a separately configured Flyway URL when Flyway is enabled. |
| Docker Compose PostgreSQL | Published host port remains `5434` by default via `SOMNISENSE_POSTGRES_HOST_PORT`, decoupled from the backend `SOMNISENSE_DB_PORT`. |
| Testcontainers | Existing integration contexts explicitly enable Flyway for random, disposable test database ports. |

Validation errors use generic or bounded messages and do not include datasource URLs, embedded credentials, or configuration values. The guard rejects an unverifiable JNDI datasource or custom datasource implementation rather than claiming to know its destination.

## 7. Verification and evidence

**Focused test command attempted from `backend/`:**

```powershell
.\mvnw.cmd -o "-Dtest=DatabaseStartupSafetyTest" test
& 'C:\Users\LORD\.m2\wrapper\dists\apache-maven-3.9.16\0daed3be3ebd1c706f0e69e8b07c6b73f5cc4ea3dfce72a8d0ec2e849ca2ddb0\bin\mvn.cmd' -o '-Dmaven.repo.local=C:\Users\LORD\.m2\repository' '-Dtest=DatabaseStartupSafetyTest' test
```

**Result:** `java -version` reported OpenJDK Temurin `25.0.5.1`; the wrapper command exited `1` before Maven launch with a PowerShell wrapper error (`Cannot index into a null array` / `Cannot start maven from wrapper`). Invoking the existing cached Maven `3.9.16` distribution with the explicit local repository `C:\Users\LORD\.m2\repository` also exited `1`; Maven reached Java compilation, then reported `Fatal error compiling: C:\Users\LORD\.m2\repository\org\slf4j\jul-to-slf4j\2.0.20\jul-to-slf4j-2.0.20.jar`. The test phase did not begin. Therefore no pass/fail/error/skip counts exist for this change. After this attempt, adversarial review added a custom-datasource-type rejection case and an explicit local `:5434` plus Flyway-enabled case, so the final 16-case source was not compiled or executed at all. No Maven or dependency download/install was attempted, and no cache file was altered.

**Static checks performed:** reviewed the actual YAML values and profile import, Spring Boot 4.2.0 / Java 25 project configuration, application component-scan root, binder paths for datasource/Hikari/Flyway/JNDI, Compose port variable separation, Testcontainers Flyway overrides, and documentation references. Confirmed only the two existing application YAML files are present; no additional profile YAML was overlooked. These checks are not a substitute for Java compilation or Spring context execution.

## 8. Security review and residual risks

- The validator checks both `spring.datasource.url` and `spring.datasource.hikari.jdbc-url`, plus `spring.flyway.url` when Flyway is enabled. It rejects missing/invalid URL binding, JNDI configuration, and explicitly selected non-Hikari datasource types it cannot verify.
- A local `:5434` destination is rejected even if Flyway is disabled, preventing ordinary M5/M6 code from selecting the frozen V12 schema. Local profile also requires a loopback/host-bridge database host.
- Canonical protection is based on recognized host literals and port, not DNS resolution. A production-profile hostname that resolves to this workstation's canonical database is outside the static guard's proof; production deployment must use an explicitly controlled remote database endpoint and verify network routing separately.
- Local `application-local.yml` deliberately resolves a missing Flyway variable to enabled, then fails startup for `:5435`; the tracked `.env.example` and runbook set it explicitly to false. This is fail-closed but means a local launch without the documented environment cannot start.
- Configuration safety has not been validated by a successful Spring context test, application boot, database connection, or Testcontainers run due the compiler blocker. Testcontainers execution later must remain isolated and must not target either shared project database.

## 9. Adversarial self-review

Reviewed for profile precedence, environment overrides, Hikari URL override, separate Flyway URL, JNDI, custom datasource type, missing and malformed configuration, canonical local aliases, initialization order, Compose port coupling, and Testcontainers behavior. The configuration test reads actual YAML and uses a mocked `DataSource` probe; it does not construct a project database connection. Existing integration assertions were not changed, only their disposable-test Flyway property was made explicit.

This was a separate adversarial pass by the implementing agent, **not an independent external review**. Since tests did not execute, compilation compatibility and actual Spring lifecycle ordering remain assumptions supported by source structure rather than runtime evidence.

## 10. Preservation and change boundaries

- No database was accessed; no migrations or database initialization were executed.
- No services or Docker containers were started, stopped, or reconfigured.
- No V1–V13 migration file was changed. No schema, credentials, roles, or RLS policy was changed.
- No model, SQE, dataset, runtime bundle, queue, GPU fencing, or M1–M5 behavior was changed.
- No Git operation was performed. Existing unrelated working-tree changes were left intact; no cleanup or overwrite was performed.
- No secret values were printed or added to tracked configuration.

## 11. Recommended next action

Repair or replace the local Maven/JDK dependency-access environment through the project's normal Windows maintenance process, without changing project dependencies or removing cached artifacts. Then run `DatabaseStartupSafetyTest` and a selected set of existing backend unit tests offline. Only after those pass should an authorized isolated Testcontainers run qualify the explicit Flyway test configuration. Do not connect to `:5434` or `:5435` as part of this next verification.

**Final verdict: PASS WITH CONDITIONS.** The unsafe default path has been removed and static review found no direct bypass in repository configuration. P1 cannot be closed `PASS` until focused test execution succeeds; canonical and isolated database runtime states were intentionally not inspected or altered.

---

## 12. Verification Recovery Addendum (2026-12-13)

### Environment diagnosis

- Java is OpenJDK Temurin `25.0.5.1+2-LTS`; `JAVA_HOME` resolves to `C:\Program Files\Eclipse Adoptium\jdk-25.0.5.10002-hotspot\`.
- `backend/pom.xml` targets Java `25`, Spring Boot `4.2.0`, and Maven Compiler Plugin `3.16.0` (inherited through the Spring Boot parent).
- `backend/.mvn/wrapper/maven-wrapper.properties` selects Maven Wrapper `3.3.4`, `distributionType=only-script`, and Apache Maven `3.9.16`. The distribution already exists at the expected wrapper cache location and reports Maven `3.9.16`.
- No user `C:\Users\LORD\.m2\settings.xml` exists. The effective repository used by the cached Maven invocation is `C:\Users\LORD\.m2\repository`, also supplied explicitly on the command line.
- `jul-to-slf4j-2.0.20.jar` exists (6,345 bytes). Its SHA-1 is `f227b76739ea6a0e014478659d72bdc455fd7fd2`, matching the adjacent cached `.sha1` file. Java `jar tf` successfully listed archive entries. The file ACL grants the current account full control and the sandbox account read/execute.
- An exclusive read-open fails with Windows `IOException: The process cannot access the file ... because it is being used by another process.` A normal shared read, hashing, and ZIP listing work. Two Java processes from the VS Code Red Hat Java extension were observable. Process enumeration via WMI was denied; `openfiles` did not identify a matching handle and the Restart Manager query was unavailable. Thus an active sharing/lock conflict is confirmed, but its owning process and whether antivirus contributes could not be established. No process was terminated.

### Wrapper failure diagnosis

The wrapper error is reproducible. Its PowerShell block evaluates `(Get-Item $MAVEN_M2_PATH).Target[0]`; for the ordinary, non-junction `C:\Users\LORD\.m2` directory, `Target` is null. Indexing it raises `Cannot index into a null array`, after which the batch script prints `Cannot start maven from wrapper`. This occurs before the wrapper checks or launches the cached distribution. `mvnw.cmd` and wrapper properties were not changed.

### Compilation trace and recovery attempts

1. From `backend/`: ` .\mvnw.cmd -o '-Dtest=DatabaseStartupSafetyTest' test` — exit `1`; wrapper failed before Maven launch as above.
2. From `backend/`, cached Maven, in-process compiler:

   ```powershell
   & 'C:\Users\LORD\.m2\wrapper\dists\apache-maven-3.9.16\0daed3be3ebd1c706f0e69e8b07c6b73f5cc4ea3dfce72a8d0ec2e849ca2ddb0\bin\mvn.cmd' -o '-Dmaven.repo.local=C:\Users\LORD\.m2\repository' '-Dtest=DatabaseStartupSafetyTest' -e test
   ```

   Exit `1` in `testCompile`; test execution never began. The decisive trace is:

   ```text
   java.nio.file.AccessDeniedException: C:\Users\LORD\.m2\repository\org\slf4j\jul-to-slf4j\2.0.20\jul-to-slf4j-2.0.20.jar
     at sun.nio.fs.WindowsLinkSupport.getRealPath
     at sun.nio.fs.WindowsPath.toRealPath
     at jdk.nio.zipfs.ZipFileSystemProvider.removeFileSystem
     at jdk.nio.zipfs.ZipFileSystem.close
     at com.sun.tools.javac.file.JavacFileManager$ArchiveContainer.close
   ```

   Main sources were reported up-to-date; Maven attempted to compile 29 test source files. The failure is in javac's ZIP filesystem/archive cleanup while resolving the locked JAR path, not a reported Java source diagnostic. No P1 test result was produced.

3. From `backend/`, cached Maven with forked javac:

   ```powershell
   & 'C:\Users\LORD\.m2\wrapper\dists\apache-maven-3.9.16\0daed3be3ebd1c706f0e69e8b07c6b73f5cc4ea3dfce72a8d0ec2e849ca2ddb0\bin\mvn.cmd' -o '-Dmaven.repo.local=C:\Users\LORD\.m2\repository' '-Dmaven.compiler.fork=true' '-Dtest=DatabaseStartupSafetyTest' test
   ```

   Exit `1`; forked javac still failed against the original dependency path, with the same access denial and a compiler exception. Its output also contained unresolved backend-package symbols while compiling tests, although the corresponding `backend/target/classes` files were present on disk after the attempt. Since this fallback did not complete compilation and ended in the dependency-path access failure, those diagnostics are not treated as a verified P1 source defect; they remain unresolved until a clean focused compile can run. Forking did not bypass the lock.
4. A narrowly scoped temporary Maven repository overlay was created under `C:\Users\LORD\AppData\Local\Temp\somnisense-p1-m2-overlay-c1928f2f490d42e09bf86fbdcd028cd2`. Existing repository directories are junctioned; only the checksum-verified `org/slf4j/jul-to-slf4j` artifact directory was copied. The original `.m2` cache was not changed. From `backend/`, the command was:

   ```powershell
   & 'C:\Users\LORD\.m2\wrapper\dists\apache-maven-3.9.16\0daed3be3ebd1c706f0e69e8b07c6b73f5cc4ea3dfce72a8d0ec2e849ca2ddb0\bin\mvn.cmd' -o '-Dmaven.repo.local=C:\Users\LORD\AppData\Local\Temp\somnisense-p1-m2-overlay-c1928f2f490d42e09bf86fbdcd028cd2' '-Dtest=DatabaseStartupSafetyTest' test
   ```

   Exit `1` during main compilation on another dependency still junctioned to the original cache: `spring-boot-starter-jackson-4.2.0.jar`. This shows the current lock/access conflict is not isolated to the first JAR; further one-by-one copying would be an unsafe, unbounded workaround. The temporary overlay was left in place for inspection.

### Test status and disposition

Static source inspection confirms these 16 `@Test` methods in `DatabaseStartupSafetyTest`: `localStageFiveTargetWithFlywayDisabledIsAcceptedFromActualYaml`, `localCanonicalTargetIsRejectedEvenWhenFlywayIsDisabled`, `localCanonicalTargetIsRejectedWhenFlywayIsEnabled`, `missingLocalFlywayOverrideFailsClosedForStageFiveTarget`, `canonicalTargetWithFlywayEnabledIsRejected`, `productionRequiresAnExplicitDatabaseHostAndPreservesConfiguredFlyway`, `missingFlywayBindingFailsClosed`, `systemEnvironmentOverridesYamlUsingSpringRelaxedBinding`, `datasourceEnvironmentOverrideIsValidatedInsteadOfYamlTarget`, `hikariJdbcUrlOverrideIsValidatedAsTheEffectiveDatasourceTarget`, `separateFlywayTargetIsValidatedWhenMigrationsAreEnabled`, `unverifiableJndiDatasourceFailsClosed`, `unverifiableCustomDatasourceTypeFailsClosed`, `conflictingProfilesAreRejected`, `malformedDatasourceAndEmbeddedCredentialsAreNeverEchoed`, and `startupGuardRejectsBeforeRegularInfrastructureBeansInitialize`. The attempted Maven builds did not reach test discovery or execution, so test counts are **0 passed, 0 failed, 0 skipped, 0 errors; 16 not run**. Compilation **failed**; the forked diagnostic also emitted unresolved backend-package symbols, not counted as test errors. Production-configuration, profile/environment override, fail-before-DataSource, and validation-message cases remain unverified at runtime. The suite uses YAML/environment sources and a mocked `DataSource`; no database connection is part of its test design.

No existing configuration/security regression tests were run because the focused suite could not compile. No PostgreSQL endpoint, Flyway migration, application service, or container was accessed or started. V1–V13, project dependencies, Maven wrapper scripts, and application source were not modified. A post-run timestamp inventory found no files in the existing `.m2/repository` modified since `2026-12-12 23:50` local time; this is evidence against, but not a content-hash proof of, cache changes. No Git operation was performed. Maven may have refreshed generated files under `backend/target`; no clean command was run and generated outputs were retained.

**Recovery conclusion:** The failure is environmental: the wrapper has a null-target bug for a normal `.m2` directory, while the cached Maven compiler encounters Windows access denial on dependency JARs that are readable and checksum-consistent but have incompatible concurrent sharing. The specific lock owner and antivirus involvement remain unknown. The least invasive next step is to close or reconfigure the IDE Java indexing process that owns the JAR handles, then rerun the wrapper after its script issue is addressed through a separately authorized wrapper fix—or use the cached Maven distribution once the handles are released. Do not delete/replace the dependency cache or disable security software.

**Updated verdict remains PASS WITH CONDITIONS.** Compilation of the final 16-case source did not complete successfully and tests did not execute; no runtime qualification is claimed. No P0 verdict change is justified by this failed verification attempt.

---

## 13. Final P1 Verification Addendum (2026-12-13)

### Configuration and documentation correction

The effective local Flyway value is not `false` when no override is supplied. `application-local.yml` resolves `SPRING_FLYWAY_ENABLED` with a YAML fallback of `true`; on the local `:5435` target the startup guard then rejects initialization. The safe ordinary local setting is an explicit `SPRING_FLYWAY_ENABLED=false`, supplied by the tracked `.env.example` or shell environment. `application-prod.yml` is absent; base `application.yml` has default profile `prod`, an intentionally empty host fallback, and an empty Flyway fallback, so production startup requires explicit target and Flyway configuration.

The runbook had contradicted this by claiming that an absent override made local Flyway disabled. This was corrected in `docs/engineering/LOCAL_OPERATIONS_RUNBOOK.md`. The Windows setup guide and environment/security guide already require an explicit false and describe fail-closed behavior; no contradiction was found there. The startup validator checks the effective datasource/Hikari URL and Flyway URL, JNDI/custom datasource route, and profile state before normal singleton initialization.

### Targeted test execution

Command executed from `backend/` using the cached Maven 3.9.16 distribution in offline mode:

```powershell
& 'C:\Users\LORD\.m2\wrapper\dists\apache-maven-3.9.16\0daed3be3ebd1c706f0e69e8b07c6b73f5cc4ea3dfce72a8d0ec2e849ca2ddb0\bin\mvn.cmd' -o '-Dmaven.repo.local=C:\Users\LORD\.m2\repository' '-Dtest=DatabaseStartupSafetyTest,ActuatorHealthConfigurationTest,SecurityConfigFailClosedTest,RequestCorrelationTest,OperationalMetricsTest' test
```

Compilation phases reported sources up to date. Surefire executed **27 tests: 25 passed, 0 assertion failures, 2 errors, 0 skipped**:

| Test class | Run | Passed | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|---:|
| `DatabaseStartupSafetyTest` | 16 | 16 | 0 | 0 | 0 |
| `ActuatorHealthConfigurationTest` | 3 | 3 | 0 | 0 | 0 |
| `OperationalMetricsTest` | 1 | 1 | 0 | 0 | 0 |
| `RequestCorrelationTest` | 1 | 1 | 0 | 0 | 0 |
| `SecurityConfigFailClosedTest` | 6 | 4 | 0 | 2 | 0 |

The two SecurityConfig errors were `storageAdapterRejectsPathTraversalAndDrivePrefixedKeys` and `storageAdapterRejectsBlankRootAndResolvesPortableForwardSlashTempDir`. Both failed in `LocalFilesystemBlobStorageAdapter` construction at `Path.toRealPath()` with Windows `AccessDeniedException` on JUnit temporary directories, including a retry with process-scoped `TEMP`/`TMP` rooted under `backend/target`. The same root-resolution error occurred on both locations; this is not counted as a passed regression. No application changes or assertion changes were made.

`M4AdminGovernanceIntegrationTest` was **not run**: the class declares a PostgreSQL `@Container` and starts it in `@BeforeAll`; the task explicitly prohibits starting containers. Existing M6-F evidence records its prior `2/2` pass, but that is historical evidence, not a fresh run in this verification.

### Migration integrity

No migration was executed. Current V1–V11 file content produced Flyway CRC32 values matching the established M3-C-I1 baseline (`-1124165246, -731442091, -1630563801, 720961346, 1247567945, -1012441674, -1046713075, 1792989447, 1122426373, 1562719537, -1873138272` respectively). Current V12 and V13 SHA-256 values match the explicit M6 baseline: `V12=C12D1905C14051A5AC39FB2277FD4744BD155C61259E2771C28410E71DC8D2C0`, `V13=27B8939EBEB13483553EB55171C9569BF3AAA49CD01BA9E0ECC1EECEEBA28B40`. The M6 acceptance report records V1–V13 aggregate SHA-256 verification with zero differences; per-file SHA-256 baseline values for V1–V11 were not published there. All 13 migration files are untracked in the current Git status, so no Git-index comparison is available.

### Final disposition

The P1-specific 16-case suite passed in this targeted run, including profile/environment precedence and fail-before-DataSource checks. However, the requested regression set has two unresolved filesystem-access errors, and the requested M4 integration class could not be rerun without violating the no-container boundary. Accordingly, P1 **cannot be formally closed PASS** on this evidence. Keep the status **BLOCKED pending verification** until the two isolated security regressions pass in a supported Windows test environment and the M4 `2/2` evidence is either freshly reproduced in an authorized isolated CI/Testcontainers environment or explicitly accepted as historical evidence. No database or service-runtime qualification is implied.
