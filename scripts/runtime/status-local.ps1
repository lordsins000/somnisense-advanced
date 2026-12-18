[CmdletBinding()]
param(
    [string]$RuntimeRoot = "",
    [switch]$Json
)

$ErrorActionPreference = "Stop"
Import-Module -Force (Join-Path $PSScriptRoot "RuntimeCommon.psm1")

$effectiveRuntimeRoot = Get-DefaultRuntimeRoot -Override $RuntimeRoot
$state = Read-RuntimeState -RuntimeRoot $effectiveRuntimeRoot
if (-not $state) {
    $emptyOut = [pscustomobject]@{
        active    = $false
        runId     = $null
        message   = "No active R7 runtime state found."
        runtimeRoot = $effectiveRuntimeRoot
    }
    if ($Json) { $emptyOut | ConvertTo-Json -Depth 5 } else { Write-Output "STATUS: STOPPED (no active R7 runtime session under $effectiveRuntimeRoot)" }
    exit 0
}

$secrets = $null
if ($state.secretsFile -and (Test-Path -LiteralPath $state.secretsFile)) {
    $secrets = Get-Content -LiteralPath $state.secretsFile -Raw -Encoding UTF8 | ConvertFrom-Json
}

$pgState = "UNKNOWN"
$pgReady = $false
if ($state.container -and $state.container.id) {
    $cStateRaw = & docker inspect --format "{{.State.Status}}" $state.container.id 2>$null
    if ($LASTEXITCODE -eq 0 -and $cStateRaw) {
        $pgState = $cStateRaw.Trim()
        if ($pgState -eq "running") {
            & docker exec $state.container.id pg_isready -U somnisense_pg_admin -d $state.container.dbName 2>$null | Out-Null
            $pgReady = ($LASTEXITCODE -eq 0)
        }
    } else {
        $pgState = "REMOVED"
    }
}

$procStatuses = @()
foreach ($p in @($state.processes)) {
    $wmi = Get-CimInstance Win32_Process -Filter "ProcessId=$($p.pid)" -ErrorAction SilentlyContinue
    $match = Test-OwnedProcessMatch -RecordedProcess $p -LiveWmiProcess $wmi
    $procStatuses += [pscustomobject]@{
        role  = $p.role
        pid   = $p.pid
        alive = $match.Alive
        owned = $match.Owned
        note  = $match.Reason
    }
}

$infHealth = $null
$cudaStatus = $null
if ($secrets -and $secrets.TOK_INF) {
    try { $infHealth = Invoke-RestMethod -Uri "http://127.0.0.1:8090/internal/v1/health" -Headers @{ "X-Internal-Service-Token" = $secrets.TOK_INF } -TimeoutSec 3 -ErrorAction Stop } catch {}
    try { $cudaStatus = Invoke-RestMethod -Uri "http://127.0.0.1:8090/internal/v1/cuda-status" -Headers @{ "X-Internal-Service-Token" = $secrets.TOK_INF } -TimeoutSec 3 -ErrorAction Stop } catch {}
}

$simHealth = $null
if ($secrets -and $secrets.TOK_SIM) {
    try { $simHealth = Invoke-RestMethod -Uri "http://127.0.0.1:8091/internal/v1/health" -Headers @{ "X-Internal-Service-Token" = $secrets.TOK_SIM } -TimeoutSec 3 -ErrorAction Stop } catch {}
}

$beHealth = $null
$beReady = $null
try { $beHealth = Invoke-RestMethod -Uri "http://127.0.0.1:8081/actuator/health" -TimeoutSec 3 -ErrorAction Stop } catch {}
try { $beReady = Invoke-RestMethod -Uri "http://127.0.0.1:8081/actuator/health/readiness" -TimeoutSec 3 -ErrorAction Stop } catch {}

$feOk = $false
$feProxyStatus = $null
try {
    $feRoot = Invoke-WebRequest -Uri "http://127.0.0.1:5173/" -UseBasicParsing -TimeoutSec 3 -ErrorAction Stop
    $feOk = ($feRoot.StatusCode -eq 200)
    $feProxy = Invoke-RestMethod -Uri "http://127.0.0.1:5173/actuator/health" -TimeoutSec 3 -ErrorAction Stop
    $feProxyStatus = $feProxy.status
} catch {}

$summary = [pscustomobject]@{
    active     = $true
    runId      = $state.runId
    worktree   = $state.worktreePath
    commit     = $state.repoCommit
    postgres   = [pscustomobject]@{
        containerName = $state.container.name
        hostPort      = $state.container.hostPort
        state         = $pgState
        ready         = $pgReady
    }
    processes  = $procStatuses
    inference  = [pscustomobject]@{
        status         = if ($infHealth) { $infHealth.status } else { "DOWN" }
        torchDevice    = if ($infHealth) { $infHealth.torch_device } else { $null }
        bundleVerified = if ($infHealth -and $infHealth.runtime_bundle) { $infHealth.runtime_bundle.manifest_verified } else { $false }
        cudaBusy       = if ($cudaStatus -ne $null) { $cudaStatus.busy } else { $null }
    }
    simulator  = [pscustomobject]@{
        status      = if ($simHealth) { $simHealth.status } else { "DOWN" }
        activeSlots = if ($simHealth) { $simHealth.active_playback_slots } else { $null }
    }
    backend    = [pscustomobject]@{
        health    = if ($beHealth) { $beHealth.status } else { "DOWN" }
        readiness = if ($beReady) { $beReady.status } else { "DOWN" }
    }
    frontend   = [pscustomobject]@{
        reachable   = $feOk
        proxyHealth = $feProxyStatus
        url         = "http://127.0.0.1:5173/"
    }
    warnings   = @($state.warnings)
}

if ($Json) {
    $summary | ConvertTo-Json -Depth 6
    exit 0
}

Write-Output "=== SOMNISENSE ADVANCED R7 Runtime Status ==="
Write-Output ("Run ID        : {0}" -f $summary.runId)
Write-Output ("Worktree      : {0} ({1})" -f $summary.worktree, $summary.commit.Substring(0, [Math]::Min(12, $summary.commit.Length)))
Write-Output ("PostgreSQL 19 : {0} (127.0.0.1:{1}) | state={2} | ready={3}" -f $summary.postgres.containerName, $summary.postgres.hostPort, $summary.postgres.state, $summary.postgres.ready)
Write-Output ("Inference     : 127.0.0.1:8090 | status={0} | device={1} | bundleVerified={2} | cudaBusy={3}" -f $summary.inference.status, $summary.inference.torchDevice, $summary.inference.bundleVerified, $summary.inference.cudaBusy)
Write-Output ("Simulator     : 127.0.0.1:8091 | status={0} | activeSlots={1}" -f $summary.simulator.status, $summary.simulator.activeSlots)
Write-Output ("Backend       : 127.0.0.1:8081 | health={0} | readiness={1}" -f $summary.backend.health, $summary.backend.readiness)
Write-Output ("Frontend      : {0} | reachable={1} | proxyHealth={2}" -f $summary.frontend.url, $summary.frontend.reachable, $summary.frontend.proxyHealth)
foreach ($p in $procStatuses) {
    Write-Output ("Process [{0}] : PID={1} alive={2} owned={3} ({4})" -f $p.role, $p.pid, $p.alive, $p.owned, $p.note)
}
if ($summary.warnings.Count -gt 0) {
    foreach ($w in $summary.warnings) { Write-Warning $w }
}
