# P1 Windows Filesystem Root-Cause Report

**Date:** 2026-12-13 (Asia/Calcutta)  
**Scope:** Read-only diagnosis of two P1 regression-test errors in Windows Java NIO path canonicalization.  
**Verdict:** The observed failure is environmental to this Windows execution context; an application defect is not demonstrated. P1 remains open pending a successful run in a Windows environment where the preflight succeeds.

## 1. Root-cause evidence

The two errors in the prior targeted Maven run were in:

- `SecurityConfigFailClosedTest.storageAdapterRejectsPathTraversalAndDrivePrefixedKeys`
- `SecurityConfigFailClosedTest.storageAdapterRejectsBlankRootAndResolvesPortableForwardSlashTempDir`

Both enter `LocalFilesystemBlobStorageAdapter` construction. At [LocalFilesystemBlobStorageAdapter.java](../../backend/src/main/java/com/somnisense/advanced/storage/LocalFilesystemBlobStorageAdapter.java), lines 48–53, the adapter resolves the configured path, calls `Files.createDirectories(rawRoot)`, then canonicalizes it with `rawRoot.toRealPath()`. The exception is wrapped as `IllegalStateException("Unable to initialize storage root", ex)`. The two test methods pass JUnit `@TempDir` paths (the second converts a path to forward slashes before construction); neither reaches the path-traversal assertions that follow construction.

The independent probe was compiled and run as a standalone Java program from `backend/target/p1-windows-fs-rootcause-20261213`, without application classes or Maven. Java reported Temurin OpenJDK `25.0.5.1` (2026-11-17). Its results:

| Path/operation | Result |
|---|---|
| `Files.createDirectories` beneath the dedicated workspace probe directory | Success |
| Marker file write and read beneath that directory | Success; exact marker read back |
| `Path.toAbsolutePath()` and `normalize()` | Success for tested paths |
| `Path.toRealPath()` on the project root, `backend/target`, and created descendants | `AccessDeniedException` |
| `Path.toRealPath()` on both ordinary JUnit temp directories and the redirected `backend/target/p1-verification-tmp` JUnit directory | `AccessDeniedException` |
| `Path.toRealPath()` on `C:\Users\LORD` and `C:\Windows` | Success |
| `Path.toRealPath()` and `toRealPath(NOFOLLOW_LINKS)` on `C:\Users\LORD\Downloads` and descendants | `AccessDeniedException` |
| `Files.readAttributes(..., NOFOLLOW_LINKS)` on failing directories | Success; each reported directory, not a symbolic link |
| `File.getCanonicalPath()` on failing directories | Returned the lexical absolute path; this does not establish that NIO real-path resolution works |

The earliest failing path in the ancestor probe was `C:\Users\LORD\Downloads`; its descendants also failed. This establishes that the failure is not caused by forward-slash conversion, an individual JUnit-generated directory, or the adapter's logical-key validation. Redirecting `TEMP`/`TMP` did not help because the new temp directory remained beneath the same project path boundary.

Both tests use JUnit Jupiter `@TempDir`; `SecurityConfigFailClosedTest` has no custom temp-directory factory. `backend/pom.xml` does not declare or configure Maven Surefire, and the inspected test tree contains no `junit-platform.properties` or JUnit temp-directory setting. Surefire/JUnit therefore use their standard defaults, with temp placement derived from the Java test process environment. The second test's forward-slash replacement is applied after JUnit has created its temp directory.

`Files.createDirectories` succeeding does not contradict this result. For the JUnit-provided root it is a successful no-op on an existing directory; for the portable-path case it can create the child under a writable project directory. `toRealPath()` then requires the Windows provider to resolve/open the path to obtain its real path. That separate operation is denied at the Downloads subtree in this execution context.

## 2. Environment versus application assessment

**Confirmed:** Java NIO real-path resolution is denied for the relevant user/workspace subtree under the current execution identity. The same JDK resolves control paths outside that subtree. This is reproducible without the application. The failing test stack points to constructor canonicalization, before its assertions.

**ACL evidence:** PowerShell identified the process as `LAPTOP-IG5EAR97\CodexSandboxOffline`. `C:\Users\LORD\Downloads` is owned by `LAPTOP-IG5EAR97\LORD`; its inspected ACL has read/execute entries for `CodexSandboxUsers` and a sandbox SID, plus inherited SYSTEM, Administrators and LORD entries. The project root and `backend/target` have explicit/inherited Modify entries for sandbox groups. No explicit deny ACE was observed in the displayed ACLs. The ACL inspection itself was denied for `C:\Users\LORD`, so the complete ancestor ACL chain could not be verified.

**Not established:** The evidence does not identify whether the final denial is caused by effective ACL evaluation, the restricted/sandbox token or another Windows path-open policy. No evidence implicates antivirus or IDE file locking. Reparse-point behavior does not explain the result: the failing directories report `symbolicLink=false`, and `NOFOLLOW_LINKS` also fails. The problem is specific to this path context, not a demonstrated Java 25 provider-wide defect.

**Application assessment:** No application defect is demonstrated. The adapter deliberately fails closed when it cannot canonicalize its storage root, which preserves its containment boundary. Replacing `toRealPath()` with lexical normalization, `File.getCanonicalPath()`, or a weaker check would weaken safety and is not recommended. The adapter's intended behavior still requires qualification on a supported Windows filesystem context.

## 3. Diagnostic commands and results

Diagnostic source and class files were kept under the already existing build-output area:

- `backend/target/p1-windows-fs-rootcause-20261213/P1FilesystemProbe.java`
- `backend/target/p1-windows-fs-rootcause-20261213/P1FilesystemVariants.java`
- compiled classes under the sibling `classes` and `variants-classes` directories.

The probe was compiled with `javac` and executed with `java` from the installed Temurin JDK 25. These commands reproduce the diagnostic using the retained source files (the class files already exist in their output directories):

```powershell
$root = 'C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED\backend\target\p1-windows-fs-rootcause-20261213'
javac -d "$root\classes" "$root\P1FilesystemProbe.java"
java -cp "$root\classes" P1FilesystemProbe `
  "$root" `
  "$env:TEMP\junit-13480091464698789221" `
  "$env:TEMP\junit-7033277839047363433" `
  'C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED\backend\target\p1-verification-tmp\junit-12941592667086894550'

javac -d "$root\variants-classes" "$root\P1FilesystemVariants.java"
```

The path-variant invocation was:

```powershell
$probeDir = 'C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED\backend\target\p1-windows-fs-rootcause-20261213\variants-classes'
java -cp $probeDir P1FilesystemVariants `
  'C:\' `
  'C:\Users' `
  'C:\Users\LORD' `
  'C:\Users\LORD\Downloads' `
  'C:\Users\LORD\Downloads\Advanced_Minor' `
  'C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED' `
  'C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED\backend' `
  'C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED\backend\target' `
  'C:\Windows' `
  $env:TEMP
```

Selected exact output:

```text
PATH=C:\Users\LORD
  realPath=C:\Users\LORD
  realPathNoFollow=C:\Users\LORD
PATH=C:\Users\LORD\Downloads
  realPath=FAIL java.nio.file.AccessDeniedException: C:\Users\LORD\Downloads
  realPathNoFollow=FAIL java.nio.file.AccessDeniedException: C:\Users\LORD\Downloads
  attrs=directory:true, other:false, symbolicLink:false
PATH=C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED\backend\target
  realPath=FAIL java.nio.file.AccessDeniedException: C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED\backend\target
  realPathNoFollow=FAIL java.nio.file.AccessDeniedException: C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED\backend\target
  attrs=directory:true, other:false, symbolicLink:false
PATH=C:\Windows
  realPath=C:\Windows
  realPathNoFollow=C:\Windows
```

The standalone `P1FilesystemProbe` additionally reported `createDirectories=SUCCESS`, `write=SUCCESS`, and a successful read-back (`p1-filesystem-probe`) under the project probe root, while `toRealPath()` failed on it. The source files and generated diagnostic artifacts were retained; none was cleaned or removed. A first compile attempt for the probe encountered a UTF-8 BOM in the manually written diagnostic source; the source was rewritten without BOM and the diagnostic then compiled. This was a probe-authoring issue and did not involve project sources or dependencies.

The prior Maven run remains the only test execution evidence for the failing methods: `SecurityConfigFailClosedTest` ran 6 tests, 4 passed and 2 errored (0 assertion failures, 0 skipped). The two method names are listed above. Retrying the class with `TEMP`/`TMP` redirected still produced both errors. No Maven test rerun was performed for this report because the standalone probe reproduced the path-level denial independently and a rerun under the same identity would not add diagnostic value.

## 4. Safest test execution strategy

Do not alter test assertions, storage path checks, or adapter canonicalization. The safest route is a dedicated Windows CI or authorized Windows test host whose agent identity owns its checkout/temp roots and whose JDK preflight succeeds. Before Maven, run a small, disposable Java preflight under that same process identity against the intended workspace and JUnit temp base. Require all of the following before proceeding:

1. `Files.createDirectories()` succeeds for a dedicated test directory.
2. `Path.toAbsolutePath()` and `normalize()` produce the expected path.
3. `Path.toRealPath()` succeeds on the existing root and on the just-created child.
4. A file can be written and read back there.
5. `Files.isSymbolicLink()` and `NOFOLLOW_LINKS` attributes show the test paths are ordinary directories.

If the preflight fails, stop and have the Windows runner administrator correct the runner/workspace access policy; do not change project code or broaden ACLs in this checkout. Once it passes, run the two tests independently from `backend/` using the existing offline Maven distribution/repository:

```powershell
& '<cached Maven 3.9.16 path>\bin\mvn.cmd' -o `
  '-Dmaven.repo.local=<existing local repository>' `
  '-Dtest=SecurityConfigFailClosedTest#storageAdapterRejectsPathTraversalAndDrivePrefixedKeys' test

& '<cached Maven 3.9.16 path>\bin\mvn.cmd' -o `
  '-Dmaven.repo.local=<existing local repository>' `
  '-Dtest=SecurityConfigFailClosedTest#storageAdapterRejectsBlankRootAndResolvesPortableForwardSlashTempDir' test
```

Record each Surefire result separately. Then run `SecurityConfigFailClosedTest` as a class and the required P1 targeted regression set. Do not treat a passing Linux run as a substitute for this Windows path qualification. The prior P1 run had 25 passes and 2 errors across the targeted set; it is not a complete pass.

## 5. M4 isolated CI/Testcontainers proposal (not executed)

`M4AdminGovernanceIntegrationTest` declares a static `PostgreSQLContainer("postgres:19.0-alpine3.23")`, starts it in `@BeforeAll`, and stops it in `@AfterAll`. It exercises governance/audit behavior under V12 RLS and includes a bearer-admin authorization check for actuator metrics. The present task prohibits container operations, so the test was not run.

For separate authorization, use a disposable CI runner with Docker/Testcontainers explicitly enabled, no shared database, no host database port binding, no persistent volume, and dynamically assigned container networking. Run only:

```powershell
cd backend
& '<cached Maven 3.9.16 path>\bin\mvn.cmd' -o `
  '-Dmaven.repo.local=<existing local repository>' `
  '-Dtest=M4AdminGovernanceIntegrationTest' test
```

Capture the test report and container startup/teardown evidence. Confirm the test obtains its JDBC URL from the container's dynamic properties and does not point at `127.0.0.1:5434` or `:5435`. Do not run the broader migration harnesses as part of this isolated M4 check. If CI cannot provide Docker/Testcontainers, retain M4 as unverified for this P1 closure decision rather than substituting a shared database.

## 6. Remaining P1 closure conditions

1. A supported Windows runner passes the preflight and both individually selected filesystem tests without assertion changes.
2. The complete `SecurityConfigFailClosedTest` and the required targeted backend regression suite pass on that runner.
3. `M4AdminGovernanceIntegrationTest` passes in the isolated Testcontainers environment, or an explicitly authorized prior evidence record is accepted as sufficient; it was not verified in this task.
4. Any test rerun reports exact counts and preserves all existing workspace/test artifacts.

Until these conditions are met, P1 should remain **BLOCKED for formal closure**. No project source, test, build, dependency, database, service, container, or Git state was changed for this diagnosis. No database or migration was accessed or executed.
