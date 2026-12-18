[CmdletBinding()]
param(
    [string]$RuntimeRoot = "",
    [string]$BundlesRoot = "",
    [string]$BundleId = "P6B_Hardened6B_DualPath_PlattCal_v1",
    [switch]$RebuildBackend,
    [switch]$StrictRamCheck,
    [switch]$SkipBundleHashes
)

$ErrorActionPreference = "Stop"
Import-Module -Force (Join-Path $PSScriptRoot "RuntimeCommon.psm1")

$repoRoot = Resolve-RepoRoot
$effectiveRuntimeRoot = Get-DefaultRuntimeRoot -Override $RuntimeRoot
$effectiveBundlesRoot = Get-DefaultBundlesRoot -Override $BundlesRoot
$requiredPorts = @(8090, 8091, 8081, 5173)

# Helper to run an action cleanly and clear sensitive env vars immediately
function Clear-SensitiveRuntimeEnv {
    Remove-Item `
        Env:PGPASSWORD, `
        Env:POSTGRES_PASSWORD, `
        Env:SOMNISENSE_MIGRATOR_PASSWORD, `
        Env:SOMNISENSE_APP_PASSWORD, `
        Env:SOMNISENSE_LOCAL_JWT_SECRET, `
        Env:SOMNISENSE_INTERNAL_SERVICE_TOKEN, `
        Env:SOMNISENSE_SIMULATOR_SERVICE_TOKEN, `
        Env:SOMNISENSE_INFERENCE_ENABLED, `
        Env:SOMNISENSE_SIMULATOR_ENABLED `
        -ErrorAction SilentlyContinue
}

function Add-TrackedProcess {
    param(
        [System.Collections.Generic.List[object]]$List,
        [string]$Role,
        [System.Diagnostics.Process]$ProcessObj,
        [string]$CommandLineFragment,
        [string]$StdoutLog,
        [string]$StderrLog
    )
    # Capture actual worker child process first (e.g. uv venv python trampoline -> cpython child)
    $children = @(Get-CimInstance Win32_Process -Filter "ParentProcessId=$($ProcessObj.Id)" -ErrorAction SilentlyContinue)
    $hasMatchingChild = $false
    foreach ($ch in $children) {
        if ($ch.CommandLine -like "*$CommandLineFragment*") {
            $hasMatchingChild = $true
            $chStart = ([DateTime]$ch.CreationDate).ToUniversalTime().ToString("o")
            $List.Add([pscustomobject]@{
                role                = $Role
                pid                 = [int]$ch.ProcessId
                processName         = [string]$ch.Name
                processStartTimeUtc = $chStart
                commandLineFragment = $CommandLineFragment
                stdoutLog           = $StdoutLog
                stderrLog           = $StderrLog
            })
        }
    }
    if (-not $ProcessObj.HasExited) {
        $pWmi = Get-CimInstance Win32_Process -Filter "ProcessId=$($ProcessObj.Id)" -ErrorAction SilentlyContinue
        $pStart = if ($pWmi) { ([DateTime]$pWmi.CreationDate).ToUniversalTime().ToString("o") } else { $ProcessObj.StartTime.ToUniversalTime().ToString("o") }
        $List.Add([pscustomobject]@{
            role                = if ($hasMatchingChild) { "$Role-launcher" } else { $Role }
            pid                 = [int]$ProcessObj.Id
            processName         = [string]$ProcessObj.ProcessName
            processStartTimeUtc = $pStart
            commandLineFragment = $CommandLineFragment
            stdoutLog           = $StdoutLog
            stderrLog           = $StderrLog
        })
    }
}

# 1. Prevent duplicate concurrent R7 launch if an existing R7 state still has live owned resources
$existingState = Read-RuntimeState -RuntimeRoot $effectiveRuntimeRoot
if ($existingState) {
    $anyLive = $false
    foreach ($ep in @($existingState.processes)) {
        $w = Get-CimInstance Win32_Process -Filter "ProcessId=$($ep.pid)" -ErrorAction SilentlyContinue
        if ((Test-OwnedProcessMatch -RecordedProcess $ep -LiveWmiProcess $w).Owned) { $anyLive = $true; break }
    }
    if (-not $anyLive -and $existingState.container -and $existingState.container.id) {
        $cs = & docker inspect --format "{{.State.Status}}" $existingState.container.id 2>$null
        if ($LASTEXITCODE -eq 0 -and $cs -and $cs.Trim() -eq "running") { $anyLive = $true }
    }
    if ($anyLive) {
        throw (New-RuntimeFailure -Category "PORT_CONFLICT" -Message "Existing R7 session $($existingState.runId) is still active. Run status-local.ps1 or stop-local.ps1 first.")
    }
    Remove-Item -LiteralPath (Get-RuntimeStatePath -RuntimeRoot $effectiveRuntimeRoot) -Force -ErrorAction SilentlyContinue
}

# 2. Dependency verification
$requiredRepoFiles = @(
    "docker-compose.yml",
    "infra\postgres\init\01_init_roles.sh",
    "backend\pom.xml",
    "frontend\package.json",
    "inference_service\pyproject.toml",
    "simulator_service\pyproject.toml"
)
foreach ($rel in $requiredRepoFiles) {
    $full = Join-Path $repoRoot $rel
    if (-not (Test-Path -LiteralPath $full)) {
        throw (New-RuntimeFailure -Category "MISSING_DEPENDENCY" -Message "Missing repository asset: $full")
    }
}

foreach ($cmdName in @("java", "javac", "docker", "node")) {
    if (-not (Get-Command $cmdName -ErrorAction SilentlyContinue)) {
        throw (New-RuntimeFailure -Category "MISSING_DEPENDENCY" -Message "Required executable '$cmdName' was not found on PATH.")
    }
}

& docker info --format "{{.ServerVersion}}" 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw (New-RuntimeFailure -Category "MISSING_DEPENDENCY" -Message "Docker Desktop daemon is not running or inaccessible.")
}

$infPython = Join-Path $repoRoot "inference_service\.venv\Scripts\python.exe"
$simPython = Join-Path $repoRoot "simulator_service\.venv\Scripts\python.exe"
$viteJs = Join-Path $repoRoot "frontend\node_modules\vite\bin\vite.js"
if (-not (Test-Path -LiteralPath $infPython)) {
    throw (New-RuntimeFailure -Category "MISSING_DEPENDENCY" -Message "Missing inference_service virtualenv ($infPython). Run 'uv sync --frozen' in inference_service/.")
}
if (-not (Test-Path -LiteralPath $simPython)) {
    throw (New-RuntimeFailure -Category "MISSING_DEPENDENCY" -Message "Missing simulator_service virtualenv ($simPython). Run 'uv sync --frozen' in simulator_service/.")
}
if (-not (Test-Path -LiteralPath $viteJs)) {
    throw (New-RuntimeFailure -Category "MISSING_DEPENDENCY" -Message "Missing frontend dependencies ($viteJs). Run 'npm ci' in frontend/.")
}

# 3. Resource preflight (RAM headroom, C: and I: free disk space)
$preflight = Test-ResourcePreflight -RepoRoot $repoRoot -RuntimeRoot $effectiveRuntimeRoot -StrictRamCheck:$StrictRamCheck
$warnings = New-Object System.Collections.Generic.List[string]
foreach ($w in $preflight.Warnings) {
    Write-Warning $w
    $warnings.Add($w)
}

# 4. Port preflight (refuse to kill unknown listeners; never touch :5434, :5435, :8088)
Assert-PortsAvailable -Ports $requiredPorts

# 5. Frozen model bundle verification
$bundleInfo = Test-ModelBundleIntegrity -BundlesRoot $effectiveBundlesRoot -BundleId $BundleId -SkipArtifactHashes:$SkipBundleHashes

# 6. Check CUDA device availability cleanly via inference venv
$cudaProbe = (& $infPython -c "import torch, json; print(json.dumps({'available': bool(torch.cuda.is_available()), 'version': torch.__version__, 'device': torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'cpu'}))" 2>&1 | Select-Object -Last 1)
try {
    $cudaJson = $cudaProbe | ConvertFrom-Json
    $gpuSummary = if ($cudaJson.available) { "cuda ($($cudaJson.device), torch $($cudaJson.version))" } else { "cpu (CUDA unavailable; using CPU fallback)" }
} catch {
    $gpuSummary = "unknown ($cudaProbe)"
    $warnings.Add("Could not parse PyTorch CUDA probe output.")
}

# 7. Ensure backend classes & classpath are ready (without leaving files in repo)
$stateDir = Join-Path $effectiveRuntimeRoot "state"
$cpFile = Join-Path $stateDir "backend-cp.txt"
$targetClasses = Join-Path $repoRoot "backend\target\classes"
New-Item -ItemType Directory -Force -Path $stateDir | Out-Null
if ($RebuildBackend -or (-not (Test-Path -LiteralPath $targetClasses)) -or (-not (Test-Path -LiteralPath $cpFile))) {
    $mvnBin = Get-ChildItem -Path "$env:USERPROFILE\.m2\wrapper\dists" -Recurse -Filter "mvn.cmd" -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName
    if (-not $mvnBin) {
        $mvnCmd = Get-Command mvn -ErrorAction SilentlyContinue
        if ($mvnCmd) { $mvnBin = $mvnCmd.Source }
    }
    if (-not $mvnBin) {
        $mvnw = Join-Path $repoRoot "backend\mvnw.cmd"
        if (Test-Path -LiteralPath $mvnw) { $mvnBin = $mvnw }
    }
    if (-not $mvnBin) {
        throw (New-RuntimeFailure -Category "MISSING_DEPENDENCY" -Message "Neither Maven (mvn) nor cached Maven wrapper distribution was found.")
    }
    Write-Output "Preparing backend classes and classpath..."
    & $mvnBin -f (Join-Path $repoRoot "backend\pom.xml") test-compile dependency:build-classpath "-Dmdep.outputFile=$cpFile" -q
    if ($LASTEXITCODE -ne 0) {
        throw (New-RuntimeFailure -Category "MISSING_DEPENDENCY" -Message "Maven test-compile / classpath resolution failed with exit code $LASTEXITCODE.")
    }
}

# 8. Prepare per-run identity, logs, storage, and ephemeral secrets
$runId = "r7-" + (Get-Date).ToUniversalTime().ToString("yyyyMMdd-HHmmss") + "-" + ([guid]::NewGuid().ToString("N").Substring(0, 6))
$logsDir = Join-Path $effectiveRuntimeRoot "logs\$runId"
$storageRoot = Join-Path $effectiveRuntimeRoot "app_storage"
New-Item -ItemType Directory -Force -Path $logsDir, $storageRoot | Out-Null

$pgAdminPwd = New-HexSecret -Bytes 20
$pgMigPwd = New-HexSecret -Bytes 20
$pgAppPwd = New-HexSecret -Bytes 20
$tokInf = New-HexSecret -Bytes 24
$tokSim = New-HexSecret -Bytes 24
$jwtSec = New-HexSecret -Bytes 32

$secretsFile = Join-Path $stateDir "secrets-$runId.json"
$secretsPayload = @{
    PG_ADMIN = $pgAdminPwd
    PG_MIG   = $pgMigPwd
    PG_APP   = $pgAppPwd
    TOK_INF  = $tokInf
    TOK_SIM  = $tokSim
    JWT_SEC  = $jwtSec
} | ConvertTo-Json
[System.IO.File]::WriteAllText($secretsFile, $secretsPayload, (New-Object System.Text.UTF8Encoding($false)))

$repoCommit = (& git -C $repoRoot rev-parse HEAD 2>$null).Trim()
$trackedProcesses = New-Object System.Collections.Generic.List[object]
$startedHandles = New-Object System.Collections.Generic.List[object]
$containerName = "somnisense-r7-pg19-$runId"
$containerId = $null
$pgPort = 0

function Save-CurrentRuntimeState {
    $st = [pscustomobject]@{
        runId         = $runId
        createdAtUtc  = (Get-Date).ToUniversalTime().ToString("o")
        worktreePath  = $repoRoot
        repoCommit    = $repoCommit
        runtimeRoot   = $effectiveRuntimeRoot
        storageRoot   = $storageRoot
        bundlesRoot   = $effectiveBundlesRoot
        bundleId      = $BundleId
        secretsFile   = $secretsFile
        gpuMode       = $gpuSummary
        container     = if ($containerId) {
            [pscustomobject]@{
                id       = $containerId
                name     = $containerName
                image    = "postgres:19.0-alpine3.23"
                hostPort = $pgPort
                dbName   = "somnisense_runtime_$($runId -replace '-','_')"
                labelKey = "somnisense.runtime.run_id"
                labelVal = $runId
            }
        } else { $null }
        processes     = @($trackedProcesses.ToArray())
        warnings      = @($warnings.ToArray())
    }
    Save-RuntimeState -RuntimeRoot $effectiveRuntimeRoot -State $st
}

try {
    $dbName = "somnisense_runtime_$($runId -replace '-','_')"
    $initHostPath = ((Join-Path $repoRoot "infra\postgres\init") -replace '\\', '/')

    # 9. Start disposable PG19 mounting the actual repository LF shell init script
    Write-Output "Starting disposable PostgreSQL 19 container ($containerName)..."
    $cidOut = & docker run -d `
        --name $containerName `
        --memory 256m `
        --label "somnisense.runtime.managed=true" `
        --label "somnisense.runtime.run_id=$runId" `
        --label "somnisense.runtime.worktree=$repoRoot" `
        -p "127.0.0.1:0:5432" `
        -e "POSTGRES_DB=$dbName" `
        -e "POSTGRES_USER=somnisense_pg_admin" `
        -e "POSTGRES_PASSWORD=$pgAdminPwd" `
        -e "SOMNISENSE_MIGRATOR_USER=somnisense_migrator" `
        -e "SOMNISENSE_MIGRATOR_PASSWORD=$pgMigPwd" `
        -e "SOMNISENSE_APP_USER=somnisense_app" `
        -e "SOMNISENSE_APP_PASSWORD=$pgAppPwd" `
        -v "${initHostPath}:/docker-entrypoint-initdb.d:ro" `
        postgres:19.0-alpine3.23
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($cidOut)) {
        throw (New-RuntimeFailure -Category "DATABASE_STARTUP_ERROR" -Message "Failed to launch disposable PostgreSQL 19 container.")
    }
    $containerId = $cidOut.Trim()

    $pgReady = $false
    for ($i = 0; $i -lt 35; $i++) {
        $st = (& docker inspect --format "{{.State.Status}}" $containerId 2>$null).Trim()
        if ($st -eq "exited" -or $st -eq "dead") {
            $errLog = (& docker logs --tail 25 $containerId 2>&1) -join "`n"
            throw (New-RuntimeFailure -Category "DATABASE_STARTUP_ERROR" -Message "Disposable PG19 exited during initialization:`n$errLog")
        }
        $pMap = & docker port $containerId 5432/tcp 2>$null
        if ($pMap) {
            & docker exec $containerId pg_isready -U somnisense_pg_admin -d $dbName 2>$null | Out-Null
            if ($LASTEXITCODE -eq 0) { $pgReady = $true; break }
        }
        Start-Sleep -Seconds 1
    }
    if (-not $pgReady) {
        throw (New-RuntimeFailure -Category "DATABASE_STARTUP_ERROR" -Message "Timed out waiting for disposable PostgreSQL readiness.")
    }
    $portLine = (& docker port $containerId 5432/tcp).Trim()
    $pgPort = [int](($portLine -split ':')[-1].Trim())
    if (Test-ProtectedPort -Port $pgPort) {
        throw (New-RuntimeFailure -Category "DATABASE_STARTUP_ERROR" -Message "Docker unexpectedly allocated protected port $pgPort.")
    }
    Save-CurrentRuntimeState

    # 10. Apply Flyway V1-V14 under somnisense_migrator ONLY
    Write-Output "Applying Flyway V1-V14 to 127.0.0.1:$pgPort/$dbName..."
    $cpDeps = (Get-Content -LiteralPath $cpFile -Raw -Encoding UTF8).Trim()
    $helperDir = Join-Path $stateDir "flyway-helper"
    New-Item -ItemType Directory -Force -Path $helperDir | Out-Null
    $helperJava = Join-Path $helperDir "MigrateDisposable.java"
    $helperClass = Join-Path $helperDir "MigrateDisposable.class"
    if (-not (Test-Path -LiteralPath $helperClass)) {
        $srcCode = @'
import org.flywaydb.core.Flyway;
public class MigrateDisposable {
  public static void main(String[] args) {
    String url = args[0];
    String user = args[1];
    String pwd = System.getenv("SOMNISENSE_MIGRATOR_PASSWORD");
    String loc = args[2];
    var res = Flyway.configure()
        .dataSource(url, user, pwd)
        .locations("filesystem:" + loc)
        .load()
        .migrate();
    System.out.println("FLYWAY_APPLIED=" + res.migrationsExecuted + " TARGET=" + res.targetSchemaVersion + " SUCCESS=" + res.success);
  }
}
'@
        [System.IO.File]::WriteAllText($helperJava, $srcCode, [System.Text.Encoding]::ASCII)
        & javac -cp "$targetClasses;$cpDeps" $helperJava
        if ($LASTEXITCODE -ne 0) {
            throw (New-RuntimeFailure -Category "DATABASE_STARTUP_ERROR" -Message "Failed to compile disposable Flyway helper.")
        }
    }
    $env:SOMNISENSE_MIGRATOR_PASSWORD = $pgMigPwd
    $migOut = & java -cp "$helperDir;$targetClasses;$cpDeps" MigrateDisposable `
        "jdbc:postgresql://127.0.0.1:$pgPort/$dbName" `
        "somnisense_migrator" `
        (Join-Path $repoRoot "backend\src\main\resources\db\migration") 2>&1
    $migExit = $LASTEXITCODE
    Remove-Item Env:SOMNISENSE_MIGRATOR_PASSWORD -ErrorAction SilentlyContinue
    [System.IO.File]::WriteAllText((Join-Path $logsDir "flyway.log"), ($migOut -join "`n"), (New-Object System.Text.UTF8Encoding($false)))
    if ($migExit -ne 0) {
        throw (New-RuntimeFailure -Category "DATABASE_STARTUP_ERROR" -Message "Flyway migration failed (see $logsDir\flyway.log).")
    }

    $rlsCheck = (& docker exec $containerId psql -U somnisense_pg_admin -d $dbName -tAc "SELECT count(*) FROM flyway_schema_history WHERE success = true;" -tAc "SELECT count(*) FILTER (WHERE c.relrowsecurity AND c.relforcerowsecurity) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='public' AND c.relkind='r' AND c.relname <> 'flyway_schema_history';" -tAc "SELECT rolsuper || ':' || rolbypassrls FROM pg_roles WHERE rolname='somnisense_app';")
    $rlsLines = @($rlsCheck | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    if ($rlsLines.Count -lt 3 -or [int]$rlsLines[0] -lt 14 -or [int]$rlsLines[1] -lt 23 -or $rlsLines[2].Trim() -ne "false:false") {
        throw (New-RuntimeFailure -Category "DATABASE_STARTUP_ERROR" -Message "PostgreSQL migration/RLS verification failed ($($rlsLines -join ', ')).")
    }

    # Prepare normalized forward-slash paths for Python & Spring Boot
    $storageRootFwd = ($storageRoot -replace '\\', '/')
    $bundlesRootFwd = ($effectiveBundlesRoot -replace '\\', '/')

    # 11. Start Tier 2: Inference FastAPI (:8090, strictly --workers 1)
    Write-Output "Starting inference_service (127.0.0.1:8090, --workers 1)..."
    Clear-SensitiveRuntimeEnv
    $env:SOMNISENSE_INTERNAL_SERVICE_TOKEN = $tokInf
    $env:SOMNISENSE_STORAGE_ROOT = $storageRootFwd
    $env:SOMNISENSE_RUNTIME_BUNDLES_ROOT = $bundlesRootFwd
    $env:SOMNISENSE_ACTIVE_BUNDLE_ID = $BundleId
    $env:PYTHONUNBUFFERED = "1"
    $infOut = Join-Path $logsDir "inference.stdout.log"
    $infErr = Join-Path $logsDir "inference.stderr.log"
    $infProc = Start-Process -FilePath $infPython `
        -ArgumentList "-m", "uvicorn", "somnisense_inference.main:app", "--host", "127.0.0.1", "--port", "8090", "--workers", "1" `
        -WorkingDirectory (Join-Path $repoRoot "inference_service") `
        -RedirectStandardOutput $infOut -RedirectStandardError $infErr `
        -WindowStyle Hidden -PassThru
    $startedHandles.Add([pscustomobject]@{ Role = "inference"; Proc = $infProc; Fragment = "somnisense_inference.main:app"; Out = $infOut; Err = $infErr })
    Clear-SensitiveRuntimeEnv
    $infHealth = Wait-HttpEndpoint -Url "http://127.0.0.1:8090/internal/v1/health" -Headers @{ "X-Internal-Service-Token" = $tokInf } -TimeoutSeconds 90 -ServiceLabel "Inference FastAPI" -ProcessObject $infProc
    if ($infHealth.status -ne "UP" -or (-not $infHealth.runtime_bundle.manifest_verified)) {
        throw (New-RuntimeFailure -Category "MODEL_ARTIFACT_ERROR" -Message "Inference reported bundle unverified or non-UP status.")
    }
    Add-TrackedProcess -List $trackedProcesses -Role "inference" -ProcessObj $infProc -CommandLineFragment "somnisense_inference.main:app" -StdoutLog $infOut -StderrLog $infErr
    Save-CurrentRuntimeState

    # 12. Start Tier 3: Simulator FastAPI (:8091)
    Write-Output "Starting simulator_service (127.0.0.1:8091)..."
    Clear-SensitiveRuntimeEnv
    $env:SOMNISENSE_SIMULATOR_SERVICE_TOKEN = $tokSim
    $env:SOMNISENSE_STORAGE_ROOT = $storageRootFwd
    $env:PYTHONUNBUFFERED = "1"
    $simOut = Join-Path $logsDir "simulator.stdout.log"
    $simErr = Join-Path $logsDir "simulator.stderr.log"
    $simProc = Start-Process -FilePath $simPython `
        -ArgumentList "-m", "somnisense_sim_service.main" `
        -WorkingDirectory (Join-Path $repoRoot "simulator_service") `
        -RedirectStandardOutput $simOut -RedirectStandardError $simErr `
        -WindowStyle Hidden -PassThru
    $startedHandles.Add([pscustomobject]@{ Role = "simulator"; Proc = $simProc; Fragment = "somnisense_sim_service.main"; Out = $simOut; Err = $simErr })
    Clear-SensitiveRuntimeEnv
    $simHealth = Wait-HttpEndpoint -Url "http://127.0.0.1:8091/internal/v1/health" -Headers @{ "X-Internal-Service-Token" = $tokSim } -TimeoutSeconds 45 -ServiceLabel "Simulator FastAPI" -ProcessObject $simProc
    if ($simHealth.status -ne "UP") {
        throw (New-RuntimeFailure -Category "SERVICE_HEALTH_ERROR" -Message "Simulator health status is $($simHealth.status).")
    }
    Add-TrackedProcess -List $trackedProcesses -Role "simulator" -ProcessObj $simProc -CommandLineFragment "somnisense_sim_service.main" -StdoutLog $simOut -StderrLog $simErr
    Save-CurrentRuntimeState

    # 13. Start Tier 4: Spring Boot Gateway (:8081, -Xmx512m, SPRING_FLYWAY_ENABLED=false, somnisense_app only)
    Write-Output "Starting Spring Boot backend (127.0.0.1:8081, -Xmx512m)..."
    Clear-SensitiveRuntimeEnv
    $env:SOMNISENSE_DB_HOST = "127.0.0.1"
    $env:SOMNISENSE_DB_PORT = "$pgPort"
    $env:SOMNISENSE_DB_NAME = $dbName
    $env:SOMNISENSE_APP_USER = "somnisense_app"
    $env:SOMNISENSE_APP_PASSWORD = $pgAppPwd
    $env:SPRING_FLYWAY_ENABLED = "false"
    $env:SERVER_PORT = "8081"
    $env:SOMNISENSE_STORAGE_ROOT = $storageRootFwd
    $env:SOMNISENSE_RUNTIME_BUNDLES_ROOT = $bundlesRootFwd
    $env:SOMNISENSE_LOCAL_JWT_SECRET = $jwtSec
    $env:SOMNISENSE_INFERENCE_ENABLED = "true"
    $env:SOMNISENSE_SIMULATOR_ENABLED = "true"
    $env:SOMNISENSE_INTERNAL_SERVICE_TOKEN = $tokInf
    $env:SOMNISENSE_SIMULATOR_SERVICE_TOKEN = $tokSim
    $beOut = Join-Path $logsDir "backend.stdout.log"
    $beErr = Join-Path $logsDir "backend.stderr.log"
    $beProc = Start-Process -FilePath "java" `
        -ArgumentList "-Xmx512m", "-cp", "target\classes;$cpDeps", "com.somnisense.advanced.SomnisenseAdvancedApplication", "--spring.profiles.active=local" `
        -WorkingDirectory (Join-Path $repoRoot "backend") `
        -RedirectStandardOutput $beOut -RedirectStandardError $beErr `
        -WindowStyle Hidden -PassThru
    $startedHandles.Add([pscustomobject]@{ Role = "backend"; Proc = $beProc; Fragment = "SomnisenseAdvancedApplication"; Out = $beOut; Err = $beErr })
    Clear-SensitiveRuntimeEnv
    $beHealth = Wait-HttpEndpoint -Url "http://127.0.0.1:8081/actuator/health" -TimeoutSeconds 90 -ServiceLabel "Spring Boot Backend" -ProcessObject $beProc
    $beReady = Wait-HttpEndpoint -Url "http://127.0.0.1:8081/actuator/health/readiness" -TimeoutSeconds 30 -ServiceLabel "Spring Boot Readiness" -ProcessObject $beProc
    if ($beHealth.status -ne "UP" -or $beReady.status -ne "UP") {
        throw (New-RuntimeFailure -Category "SERVICE_HEALTH_ERROR" -Message "Backend health/readiness non-UP.")
    }
    Add-TrackedProcess -List $trackedProcesses -Role "backend" -ProcessObj $beProc -CommandLineFragment "SomnisenseAdvancedApplication" -StdoutLog $beOut -StderrLog $beErr
    Save-CurrentRuntimeState

    # 14. Start Tier 5: React + Vite (:5173) strictly with ZERO backend secrets in environment
    Write-Output "Starting React + Vite frontend (127.0.0.1:5173)..."
    Clear-SensitiveRuntimeEnv
    $feOut = Join-Path $logsDir "frontend.stdout.log"
    $feErr = Join-Path $logsDir "frontend.stderr.log"
    $feProc = Start-Process -FilePath "node" `
        -ArgumentList "node_modules\vite\bin\vite.js", "--host", "127.0.0.1", "--port", "5173" `
        -WorkingDirectory (Join-Path $repoRoot "frontend") `
        -RedirectStandardOutput $feOut -RedirectStandardError $feErr `
        -WindowStyle Hidden -PassThru
    $startedHandles.Add([pscustomobject]@{ Role = "frontend"; Proc = $feProc; Fragment = "vite.js"; Out = $feOut; Err = $feErr })
    $feProxy = Wait-HttpEndpoint -Url "http://127.0.0.1:5173/actuator/health" -TimeoutSeconds 45 -ServiceLabel "React Vite Frontend Proxy" -ProcessObject $feProc
    if ($feProxy.status -ne "UP") {
        throw (New-RuntimeFailure -Category "SERVICE_HEALTH_ERROR" -Message "Frontend proxy health status is $($feProxy.status).")
    }
    Add-TrackedProcess -List $trackedProcesses -Role "frontend" -ProcessObj $feProc -CommandLineFragment "vite.js" -StdoutLog $feOut -StderrLog $feErr
    Save-CurrentRuntimeState

    Write-Output ""
    Write-Output "=== SOMNISENSE ADVANCED R7 Runtime Started ==="
    Write-Output ("Run ID        : {0}" -f $runId)
    Write-Output ("Application   : http://127.0.0.1:5173/")
    Write-Output ("Backend       : http://127.0.0.1:8081/actuator/health (UP)")
    Write-Output ("Inference     : http://127.0.0.1:8090/internal/v1/health (UP, {0})" -f $gpuSummary)
    Write-Output ("Simulator     : http://127.0.0.1:8091/internal/v1/health (UP)")
    Write-Output ("PostgreSQL 19 : {0} at 127.0.0.1:{1}/{2} (14/14 V1-V14, 23/23 FORCE RLS)" -f $containerName, $pgPort, $dbName)
    Write-Output ("Bundle        : {0} ({1} artifacts verified)" -f $bundleInfo.BundleId, $bundleInfo.ArtifactCount)
    Write-Output ("Logs & Data   : {0}" -f $logsDir)
    Write-Output "Next commands : .\scripts\runtime\status-local.ps1  |  .\scripts\runtime\stop-local.ps1"
    exit 0
} catch {
    Clear-SensitiveRuntimeEnv
    Write-Warning ("Startup failed: {0}" -f $_.Exception.Message)
    foreach ($sh in $startedHandles) {
        $knownPids = @($trackedProcesses | ForEach-Object { $_.pid })
        if ($sh.Proc.Id -notin $knownPids) {
            Add-TrackedProcess -List $trackedProcesses -Role $sh.Role -ProcessObj $sh.Proc -CommandLineFragment $sh.Fragment -StdoutLog $sh.Out -StderrLog $sh.Err
        }
    }
    if ($containerId -or $trackedProcesses.Count -gt 0) {
        Save-CurrentRuntimeState
        Write-Warning "Cleaning up partially started R7 resources while preserving logs..."
        try {
            & (Join-Path $PSScriptRoot "stop-local.ps1") -RuntimeRoot $effectiveRuntimeRoot
        } catch {
            Write-Warning ("Partial cleanup warning: {0}" -f $_.Exception.Message)
        }
    } elseif (Test-Path -LiteralPath $secretsFile) {
        Remove-Item -LiteralPath $secretsFile -Force -ErrorAction SilentlyContinue
    }
    throw
}
