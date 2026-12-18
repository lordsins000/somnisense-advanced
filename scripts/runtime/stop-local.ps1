[CmdletBinding()]
param(
    [string]$RuntimeRoot = ""
)

$ErrorActionPreference = "Stop"
Import-Module -Force (Join-Path $PSScriptRoot "RuntimeCommon.psm1")

$effectiveRuntimeRoot = Get-DefaultRuntimeRoot -Override $RuntimeRoot
$statePath = Get-RuntimeStatePath -RuntimeRoot $effectiveRuntimeRoot
$state = Read-RuntimeState -RuntimeRoot $effectiveRuntimeRoot

if (-not $state) {
    Write-Output "stop-local: No active R7 runtime state at $statePath; nothing to stop."
    exit 0
}

Write-Output ("Stopping R7 runtime session {0}..." -f $state.runId)

$stopErrors = New-Object System.Collections.Generic.List[string]
# Shutdown order: stateless UI -> gateway -> simulator -> inference -> disposable database
$order = @("frontend", "backend", "simulator", "inference")
$orderedProcs = @()
foreach ($role in $order) {
    $orderedProcs += @($state.processes | Where-Object { $_.role -eq $role })
}
$orderedProcs += @($state.processes | Where-Object { $_.role -notin $order })

foreach ($p in $orderedProcs) {
    if (-not $p) { continue }
    $wmi = Get-CimInstance Win32_Process -Filter "ProcessId=$($p.pid)" -ErrorAction SilentlyContinue
    $match = Test-OwnedProcessMatch -RecordedProcess $p -LiveWmiProcess $wmi
    if (-not $match.Alive) {
        Write-Output ("  [{0}] PID {1}: already stopped." -f $p.role, $p.pid)
        continue
    }
    if (-not $match.Owned) {
        $msg = "[OWNERSHIP_MISMATCH] Refusing to terminate PID $($p.pid) for $($p.role): $($match.Reason)"
        Write-Warning $msg
        $stopErrors.Add($msg)
        continue
    }
    try {
        Stop-Process -Id ([int]$p.pid) -Force -ErrorAction Stop
        Write-Output ("  [{0}] Stopped owned PID {1}." -f $p.role, $p.pid)
    } catch {
        $msg = "Failed to stop PID $($p.pid) ($($p.role)): $($_.Exception.Message)"
        Write-Warning $msg
        $stopErrors.Add($msg)
    }
}

if ($state.container -and $state.container.id) {
    $cid = [string]$state.container.id
    $cPort = [int]$state.container.hostPort
    if (Test-ProtectedPort -Port $cPort) {
        $stopErrors.Add("Refusing container action on protected port $cPort.")
    } else {
        $liveId = (& docker inspect --format "{{.Id}}" $cid 2>$null | Out-String).Trim()
        if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($liveId)) {
            Write-Output ("  [postgres] Container {0}: already removed." -f $state.container.name)
        } else {
            $labelsJson = (& docker inspect --format "{{json .Config.Labels}}" $cid 2>$null | Out-String).Trim()
            $labelsObj = if ($labelsJson) { $labelsJson | ConvertFrom-Json } else { $null }
            $liveLabelRunId = if ($labelsObj -and ($labelsObj.PSObject.Properties.Name -contains "somnisense.runtime.run_id")) { [string]$labelsObj."somnisense.runtime.run_id" } else { "" }
            if ($liveId -eq $cid -and $liveLabelRunId -eq [string]$state.runId) {
                & docker rm -f -v $cid | Out-Null
                Write-Output ("  [postgres] Removed disposable container {0} (port {1})." -f $state.container.name, $cPort)
            } else {
                $msg = "[OWNERSHIP_MISMATCH] Refusing to remove container ${cid}: run_id label mismatch ($liveLabelRunId vs $($state.runId))."
                Write-Warning $msg
                $stopErrors.Add($msg)
            }
        }
    }
}

if ($state.secretsFile -and (Test-Path -LiteralPath $state.secretsFile)) {
    Remove-Item -LiteralPath $state.secretsFile -Force -ErrorAction SilentlyContinue
    Write-Output "  [secrets] Cleaned transient R7 secrets file."
}

$archivePath = Join-Path $effectiveRuntimeRoot "state\last-stopped-state.json"
if ($stopErrors.Count -eq 0) {
    Move-Item -LiteralPath $statePath -Destination $archivePath -Force
    Write-Output ("R7 runtime session {0} stopped cleanly. Logs and artifacts preserved under {1}." -f $state.runId, $effectiveRuntimeRoot)
    exit 0
} else {
    throw (New-RuntimeFailure -Category "STOP_PARTIAL_FAILURE" -Message ($stopErrors -join "; "))
}
