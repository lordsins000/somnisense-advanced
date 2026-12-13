# P1-V CI Workflow Readiness Report

**Date:** 2026-12-13 (Asia/Calcutta)  
**Scope:** Read-only audit of the manual P1 GitHub Actions workflow and M4 Testcontainers wiring.  
**Verdict:** **READY WITH CONDITIONS FOR MANUAL EXECUTION; NOT READY TO CLAIM P1 CLOSURE.** Workflow execution, publication compatibility and test results remain unverified.

## 1. Workflow inventory

| File | Purpose | Status at audit |
|---|---|---|
| `.github/workflows/p1-independent-verification.yml` | Manual-only Windows filesystem/P1 regression job and separate Ubuntu M4 Testcontainers job | Present as untracked local workflow. Not executed. |
| `backend/src/test/java/com/somnisense/advanced/SecurityConfigFailClosedTest.java` | Two formerly failing filesystem methods plus security tests | Selector names match workflow and prior P1 report. |
| `backend/src/test/java/com/somnisense/advanced/M4AdminGovernanceIntegrationTest.java` | PostgreSQL 19 governance/RLS test | Uses its own Testcontainers instance and dynamic datasource property. Not executed in this audit. |
| `backend/pom.xml` | Java 25 project/dependency and Maven build definition | Project property is Java 25. No workflow-specific changes. |

No separate workflow helper scripts are referenced. Preflight and report processing scripts are inline PowerShell, Bash and Python blocks in the YAML. The workflow has two jobs: `windows-filesystem-and-regressions` on `windows-latest` and `ubuntu-m4-testcontainers` on `ubuntu-latest`.

## 2. Windows job

### Runner and preflight

The Windows job requests Temurin Java 25, installs Apache Maven 3.9.16 into runner temp, and verifies the downloaded ZIP against its hard-coded SHA-512 before extraction. It does not invoke the repository Maven wrapper. Maven is not run until `windows_preflight` succeeds.

The standalone Java preflight checks absolute/normalized workspace paths, normal and newly created workspace directories, `java.io.tmpdir`, a newly created JUnit-like temp directory, `toRealPath()`, non-symlink directory attributes, and write/read round trips. On failure it records diagnostic output, causes the preflight step to fail, and all Maven test steps are skipped. The job still attempts summary/artifact collection. This is an appropriate gate for the previously observed Windows path-resolution blocker.

### Commands and selectors

The workflow invokes Maven independently for:

1. `SecurityConfigFailClosedTest#storageAdapterRejectsPathTraversalAndDrivePrefixedKeys`
2. `SecurityConfigFailClosedTest#storageAdapterRejectsBlankRootAndResolvesPortableForwardSlashTempDir`
3. `SecurityConfigFailClosedTest`
4. `DatabaseStartupSafetyTest,ActuatorHealthConfigurationTest,SecurityConfigFailClosedTest,RequestCorrelationTest,OperationalMetricsTest`

Each call has a unique Surefire report-name suffix. The selectors match source method/class names. Each test step continues after failure so later evidence can be collected; a final gate fails the job if preflight or any Maven step is failed or skipped. This is not evidence the tests pass: there are no GitHub Actions results in the inspected repository.

The five-class targeted suite agrees with the latest P1 report's class list. The separate complete security-class run and individual tests provide diagnostic evidence in addition to that aggregate suite. Maven is run online on hosted runners, not against the local `.m2` cache.

## 3. Ubuntu M4/Testcontainers job

The Ubuntu job installs Temurin Java 25 and checksum-verifies Apache Maven 3.9.16. It checks Docker daemon availability, statically checks M4 test source for the PostgreSQL 19 Testcontainer, dynamic JDBC URL, explicit stop hook, absence of fixed-port/host-mount APIs and absence of local project database addresses, and then runs only `M4AdminGovernanceIntegrationTest`.

Source inspection confirms:

- `M4AdminGovernanceIntegrationTest` constructs `PostgreSQLContainer("postgres:19.0-alpine3.23")` without a fixed exposed port.
- It supplies `postgres::getJdbcUrl` through `@DynamicPropertySource`, so the application uses the container's assigned address/port.
- No persistent host-volume binding is present in the inspected test setup.
- `@AfterAll` calls `postgres.stop()`.
- The workflow's static guard checks the relevant test source and prevents M4 Maven execution if Docker or the guard fails.

Thus, the test is designed for a disposable isolated database and not the shared project endpoints. Actual dynamic port allocation, container startup/teardown, migration execution inside that disposable container, and test pass/fail remain **unverified until the job runs**. The workflow itself uses no fixed database port and no external DB configuration. Do not run this job locally under current task restrictions.

## 4. Artifact upload and privacy review

Positive controls:

- Only `actions/checkout`, `actions/setup-java` and `actions/upload-artifact` are used; all six references use full commit SHAs.
- Checkout sets `persist-credentials: false`; permissions are limited to `contents: read`.
- Artifacts are uploaded with `if: always()` and 14-day retention.
- Surefire XML processing removes properties and captured `system-out`/`system-err`, and sanitizes selected credential patterns, bearer/basic values, JDBC strings and workspace/temp paths before upload. M4 lifecycle lines are filtered and scrubbed rather than uploading the complete Maven log.
- No secrets are configured or passed to the jobs; no deployment step, production environment or automatic deployment path exists.

Condition/risk:

- Windows preflight output deliberately records absolute `workspace`, `java.io.tmpdir` and JUnit temp paths, then uploads `windows-preflight.txt` without replacing those paths. GitHub-hosted paths are ephemeral runner paths, not personal workstation paths, and this is not a credential leak; however it is inconsistent with the report's broad sensitive-path scrubbing and reveals runner layout. Prefer path redaction before upload if path minimization is required.
- Both sanitizers use pattern-based redaction. They do not prove removal of an arbitrary secret embedded in an unlabelled exception/test message. Failure text is truncated in summaries, while XML failure/error content is pattern-scrubbed. Before relying on public artifact visibility, review artifact access/retention settings and consider stricter allowlisted failure evidence. Current workflows have no secrets by design, and M4 test credentials are synthetic literals, but no sanitizer is a formal secret scanner.
- GitHub Actions job logs are separate from uploaded artifacts. Review access/retention controls for logs too; no test has been run to inspect actual output for leakage.

## 5. Trigger, permissions and repository compatibility

The YAML declares only `workflow_dispatch`; no `push`, `pull_request`, `schedule`, deployment job or production environment was found. Concurrency prevents duplicate runs for the same ref without cancelling an active run. The workflow is manual-only by definition, but GitHub may require the workflow file to be present on the repository's default branch before it appears as dispatchable; that condition was not checked remotely.

At audit time, local Git inspection showed branch `main`, **no configured remotes**, and the workflow untracked. `gh auth status` failed: the configured `lordsins000` account token was invalid. Therefore the intended repository `lordsins000/SOMNISENSE_ADVANCED`, its existence/visibility, default branch, file inventory, and permission to dispatch cannot be confirmed. The workflow contains no hard-coded owner/repository and appears structurally repository-independent, but this does not establish compatibility with a specific remote. If the remote repository is empty or lacks the backend source, POM, and tests, this workflow cannot execute successfully from a workflow-only publication. Ensure the target repo contains the required project files through an independently authorized and safe publication plan; do not publish the project as part of this readiness task.

## 6. Missing prerequisites and readiness conditions

1. Restore valid GitHub CLI authentication as `lordsins000` and verify the exact personal repository and its branch/source contents using read-only remote queries. Do not configure or publish from this audit.
2. Confirm the intended repo contains the exact workflow and the required backend POM, production/test sources, migrations/resources and lock/configuration files needed for Maven tests. A one-file workflow publication alone is insufficient if the remote is otherwise empty.
3. Review workflow YAML with a GitHub Actions-aware validator or GitHub workflow parser. This audit inspected the complete YAML and its inline scripts, but no `actionlint`/YAML validator or GitHub Actions run was available here.
4. Review the Windows preflight path output and pattern-based sanitization choice before sharing artifacts beyond repository collaborators.
5. Publish only through an explicitly authorized Git operation; then manually dispatch the workflow. No automatic trigger was found and none was run.
6. Require successful preflight, both independent Windows method results, complete class and targeted regression counts, plus isolated M4 test and lifecycle evidence before considering the P1-CI evidence complete.

## 7. Exact files required for eventual authorized publication

For the workflow change itself, the exact file is:

- `.github/workflows/p1-independent-verification.yml`

For successful execution, the target repository must also already contain the source inputs consumed by the workflow, including:

- `backend/pom.xml`
- `backend/src/main/java/**` and `backend/src/main/resources/**` (including application resources and migrations required by tests)
- `backend/src/test/java/com/somnisense/advanced/SecurityConfigFailClosedTest.java`
- `backend/src/test/java/com/somnisense/advanced/config/DatabaseStartupSafetyTest.java`
- `backend/src/test/java/com/somnisense/advanced/ActuatorHealthConfigurationTest.java`
- `backend/src/test/java/com/somnisense/advanced/RequestCorrelationTest.java`
- `backend/src/test/java/com/somnisense/advanced/OperationalMetricsTest.java`
- `backend/src/test/java/com/somnisense/advanced/M4AdminGovernanceIntegrationTest.java`

This list describes workflow inputs, **not permission to publish those files now**. Existing repository contents and remote equivalence could not be verified. Keep Maven dependencies resolved through public project repositories on fresh GitHub-hosted runners; the workflow intentionally does not depend on local `.m2` content.

## 8. Recommended execution procedure

1. Restore/verify account authentication and target repository identity; inspect remote branch and contents read-only.
2. Confirm repository has workflow dependencies listed above without exposing or publishing unrelated local changes.
3. Obtain review of the exact workflow diff, action SHAs, official Maven checksum, Java version and artifact redaction policy.
4. Publish only through a separately authorized narrow Git operation; confirm resulting commit/file list before execution.
5. Manually dispatch **P1 Independent Verification** on the intended branch. Do not launch local Maven, PostgreSQL or Docker as a substitute.
6. Verify Windows preflight outcome first. If it fails, classify as preflight/environment blocker and do not count any skipped Maven test as a pass.
7. Review four distinct Windows Surefire suffixes, exact totals, failures/errors/skips and sanitized artifacts. Review Ubuntu Docker/config guards, M4 Surefire XML, container lifecycle evidence and test outcome.
8. Record workflow URL, commit SHA, runner images/tool versions, exact result counts and artifact identifiers in the P1 verification record. P1 remains blocked for any failed, missing, skipped or ambiguous requirement.

## 9. Final readiness verdict

**READY WITH CONDITIONS FOR MANUAL CI EXECUTION; NOT VERIFIED; P1 NOT CLOSED.** The workflow design covers the requested Windows preflight, separate filesystem tests, complete targeted P1 suite and isolated M4 Testcontainers run with manual trigger and least-privilege controls. Static source review supports the M4 dynamic-container design. No CI execution was observed, no remote is configured, and GitHub CLI authentication is invalid. The workflow's destination repository/source availability therefore remains a concrete prerequisite. Artifact sanitization is reasonable but pattern-based, and the Windows preflight artifact retains runner paths. Resolve the repository/authentication and artifact-review conditions, then execute manually; do not claim P1 closure until actual reports satisfy all acceptance conditions.

## 10. Evidence reviewed and boundaries

- `.github/workflows/p1-independent-verification.yml`
- `backend/pom.xml`
- `backend/src/test/java/com/somnisense/advanced/SecurityConfigFailClosedTest.java`
- `backend/src/test/java/com/somnisense/advanced/config/DatabaseStartupSafetyTest.java`
- `backend/src/test/java/com/somnisense/advanced/ActuatorHealthConfigurationTest.java`
- `backend/src/test/java/com/somnisense/advanced/RequestCorrelationTest.java`
- `backend/src/test/java/com/somnisense/advanced/OperationalMetricsTest.java`
- `backend/src/test/java/com/somnisense/advanced/M4AdminGovernanceIntegrationTest.java`
- `docs/quality_assurance/P1_FINAL_VERIFICATION_REPORT.md`
- `docs/quality_assurance/P1_WINDOWS_FILESYSTEM_ROOT_CAUSE_REPORT.md`
- `docs/milestones/integration/P1_CONFIGURATION_SAFETY_REMEDIATION_REPORT.md`

No tests, workflow, services, containers, databases or migrations were executed or modified. No Git mutation was performed. Git status was inspected before the audit and after report creation only to record preservation state.
