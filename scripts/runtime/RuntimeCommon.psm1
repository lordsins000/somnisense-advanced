Set-StrictMode -Version Latest

function New-RuntimeFailure {
    param(
        [Parameter(Mandatory = $true)][string]$Category,
        [Parameter(Mandatory = $true)][string]$Message
    )
    $ex = New-Object System.Exception("[$Category] $Message")
    $ex.Data["RuntimeCategory"] = $Category
    return $ex
}

function Resolve-RepoRoot {
    param([string]$CandidateRoot)
    if ($CandidateRoot) {
        return (Resolve-Path -LiteralPath $CandidateRoot).Path
    }
    return (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot "..\..")).Path
}

function Get-DefaultRuntimeRoot {
    param([string]$Override)
    if ($Override -and -not [string]::IsNullOrWhiteSpace($Override)) {
        if ($Override -match '^[Ff]:[\\/]') {
            throw (New-RuntimeFailure -Category "INVALID_PATH" -Message "Runtime root must never target F: drive.")
        }
        return $Override
    }
    if (Test-Path -LiteralPath "I:\") {
        return "I:\SOMNISENSE_ADVANCED_DATA\runtime_r7"
    }
    throw (New-RuntimeFailure -Category "MISSING_DEPENDENCY" -Message "Expected I:\ drive for runtime state/logs is unavailable. Pass -RuntimeRoot explicitly on C:\.")
}

function Get-DefaultBundlesRoot {
    param([string]$Override)
    if ($Override -and -not [string]::IsNullOrWhiteSpace($Override)) {
        if ($Override -match '^[Ff]:[\\/]') {
            throw (New-RuntimeFailure -Category "INVALID_PATH" -Message "Bundles root must never target F: drive.")
        }
        return $Override
    }
    return "I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles"
}

function Get-RuntimeStatePath {
    param([Parameter(Mandatory = $true)][string]$RuntimeRoot)
    return (Join-Path $RuntimeRoot "state\runtime-state.json")
}

function Read-RuntimeState {
    param([Parameter(Mandatory = $true)][string]$RuntimeRoot)
    $path = Get-RuntimeStatePath -RuntimeRoot $RuntimeRoot
    if (-not (Test-Path -LiteralPath $path)) {
        return $null
    }
    $raw = Get-Content -LiteralPath $path -Raw -Encoding UTF8
    if ([string]::IsNullOrWhiteSpace($raw)) {
        return $null
    }
    return ($raw | ConvertFrom-Json)
}

function Save-RuntimeState {
    param(
        [Parameter(Mandatory = $true)][string]$RuntimeRoot,
        [Parameter(Mandatory = $true)]$State
    )
    $stateDir = Join-Path $RuntimeRoot "state"
    New-Item -ItemType Directory -Force -Path $stateDir | Out-Null
    $path = Get-RuntimeStatePath -RuntimeRoot $RuntimeRoot
    $json = $State | ConvertTo-Json -Depth 10
    [System.IO.File]::WriteAllText($path, $json, (New-Object System.Text.UTF8Encoding($false)))
}

function New-HexSecret {
    param([int]$Bytes = 24)
    $buf = New-Object byte[] $Bytes
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($buf)
        return ([BitConverter]::ToString($buf).Replace("-", ""))
    } finally {
        $rng.Dispose()
    }
}

function Test-ProtectedPort {
    param([int]$Port)
    return ($Port -in @(5434, 5435, 8088))
}

function Get-ListeningPortOwners {
    param([int[]]$Ports)
    $results = @()
    $conns = Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | Where-Object { $_.LocalPort -in $Ports }
    foreach ($c in $conns) {
        $proc = Get-Process -Id $c.OwningProcess -ErrorAction SilentlyContinue
        $name = if ($proc) { $proc.ProcessName } else { "unknown" }
        $results += [pscustomobject]@{
            Port        = [int]$c.LocalPort
            LocalAddress = [string]$c.LocalAddress
            Pid         = [int]$c.OwningProcess
            ProcessName = $name
        }
    }
    return $results
}

function Assert-PortsAvailable {
    param(
        [Parameter(Mandatory = $true)][int[]]$Ports,
        [int[]]$KnownOwnedPids = @()
    )
    foreach ($p in $Ports) {
        if (Test-ProtectedPort -Port $p) {
            throw (New-RuntimeFailure -Category "PORT_CONFLICT" -Message "Refusing to use protected port $p.")
        }
    }
    $listeners = @(Get-ListeningPortOwners -Ports $Ports)
    foreach ($l in $listeners) {
        if ($l.Pid -notin $KnownOwnedPids) {
            throw (New-RuntimeFailure -Category "PORT_CONFLICT" -Message "Port $($l.Port) on $($l.LocalAddress) is already occupied by PID $($l.Pid) ($($l.ProcessName)). Refusing to terminate an unknown listener.")
        }
    }
}

function Test-ResourcePreflight {
    param(
        [Parameter(Mandatory = $true)][string]$RepoRoot,
        [Parameter(Mandatory = $true)][string]$RuntimeRoot,
        [double]$MinDiskFreeGb = 2.0,
        [double]$WarnRamFreeGiB = 3.5,
        [switch]$StrictRamCheck
    )
    $warnings = New-Object System.Collections.Generic.List[string]

    $cRoot = [System.IO.Path]::GetPathRoot([System.IO.Path]::GetFullPath($RepoRoot)).TrimEnd('\', ':')
    $rtRootDrive = [System.IO.Path]::GetPathRoot([System.IO.Path]::GetFullPath($RuntimeRoot)).TrimEnd('\', ':')
    foreach ($drv in @($cRoot, $rtRootDrive) | Select-Object -Unique) {
        $vol = Get-Volume -DriveLetter $drv -ErrorAction SilentlyContinue
        if (-not $vol) {
            throw (New-RuntimeFailure -Category "INSUFFICIENT_RESOURCES" -Message "Drive ${drv}: is not accessible.")
        }
        $freeGb = [math]::Round($vol.SizeRemaining / 1GB, 2)
        if ($freeGb -lt $MinDiskFreeGb) {
            throw (New-RuntimeFailure -Category "INSUFFICIENT_RESOURCES" -Message "Insufficient free disk space on ${drv}: ($freeGb GB free; need >= $MinDiskFreeGb GB).")
        }
        if ($freeGb -lt 5.0) {
            $warnings.Add("Low disk space on ${drv}: ($freeGb GB free).")
        }
    }

    $os = Get-CimInstance Win32_OperatingSystem
    $freeRamGiB = [math]::Round($os.FreePhysicalMemory / 1MB, 2)
    $freePageGiB = [math]::Round($os.FreeSpaceInPagingFiles / 1MB, 2)
    if ($freeRamGiB -lt $WarnRamFreeGiB) {
        $msg = "Low free physical RAM headroom ($freeRamGiB GiB physical free, $freePageGiB GiB pagefile free; >= $WarnRamFreeGiB GiB preferred). User applications will NOT be terminated."
        if ($StrictRamCheck) {
            throw (New-RuntimeFailure -Category "INSUFFICIENT_RESOURCES" -Message $msg)
        }
        if ($freeRamGiB -lt 0.45 -and $freePageGiB -lt 2.0) {
            throw (New-RuntimeFailure -Category "INSUFFICIENT_RESOURCES" -Message "Critically low RAM and pagefile ($freeRamGiB GiB / $freePageGiB GiB).")
        }
        $warnings.Add($msg)
    }

    return [pscustomobject]@{
        FreePhysicalRamGiB = $freeRamGiB
        FreePageFileGiB    = $freePageGiB
        Warnings           = @($warnings)
    }
}

function Test-ModelBundleIntegrity {
    param(
        [Parameter(Mandatory = $true)][string]$BundlesRoot,
        [Parameter(Mandatory = $true)][string]$BundleId,
        [switch]$SkipArtifactHashes
    )
    $bundleDir = Join-Path $BundlesRoot $BundleId
    $manifestPath = Join-Path $bundleDir "bundle_manifest.json"
    if (-not (Test-Path -LiteralPath $manifestPath)) {
        throw (New-RuntimeFailure -Category "MODEL_ARTIFACT_ERROR" -Message "Missing frozen model manifest: $manifestPath")
    }
    try {
        $manifest = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
    } catch {
        throw (New-RuntimeFailure -Category "MODEL_ARTIFACT_ERROR" -Message "Malformed JSON in bundle_manifest.json: $($_.Exception.Message)")
    }
    if ($manifest.bundle_id -ne $BundleId) {
        throw (New-RuntimeFailure -Category "MODEL_ARTIFACT_ERROR" -Message "Bundle ID mismatch: expected $BundleId, got $($manifest.bundle_id).")
    }
    if (-not $manifest.runtime_inference_enabled) {
        throw (New-RuntimeFailure -Category "MODEL_ARTIFACT_ERROR" -Message "Bundle $BundleId has runtime_inference_enabled=false.")
    }
    $artifacts = @($manifest.artifacts)
    if ($artifacts.Count -eq 0) {
        throw (New-RuntimeFailure -Category "MODEL_ARTIFACT_ERROR" -Message "Bundle manifest declares zero artifacts.")
    }
    foreach ($art in $artifacts) {
        $rel = [string]$art.relative_path
        if ([string]::IsNullOrWhiteSpace($rel) -or $rel.Contains("..") -or [System.IO.Path]::IsPathRooted($rel)) {
            throw (New-RuntimeFailure -Category "MODEL_ARTIFACT_ERROR" -Message "Unsafe relative_path in bundle manifest: $rel")
        }
        $target = Join-Path $bundleDir ($rel -replace '/', '\')
        if (-not (Test-Path -LiteralPath $target)) {
            throw (New-RuntimeFailure -Category "MODEL_ARTIFACT_ERROR" -Message "Missing bundle artifact file: $rel")
        }
        if (-not $SkipArtifactHashes) {
            $actual = (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash.ToLowerInvariant()
            $expected = ([string]$art.sha256).ToLowerInvariant()
            if ($actual -ne $expected) {
                throw (New-RuntimeFailure -Category "MODEL_ARTIFACT_ERROR" -Message "SHA-256 mismatch for artifact ${rel}: expected $expected, got $actual")
            }
        }
    }
    return [pscustomobject]@{
        BundleId      = [string]$manifest.bundle_id
        BundleSha256  = [string]$manifest.bundle_sha256
        ArtifactCount = $artifacts.Count
        Verified      = $true
    }
}

function Test-OwnedProcessMatch {
    param(
        [Parameter(Mandatory = $true)]$RecordedProcess,
        $LiveWmiProcess
    )
    if (-not $LiveWmiProcess) {
        return [pscustomobject]@{ Alive = $false; Owned = $false; Reason = "Process already exited" }
    }
    $liveName = [string]$LiveWmiProcess.Name
    $expectedName = [string]$RecordedProcess.processName
    if ($liveName -notlike "$expectedName*") {
        return [pscustomobject]@{ Alive = $true; Owned = $false; Reason = "Process name mismatch ($liveName vs $expectedName)" }
    }
    $recStart = [DateTimeOffset]::Parse([string]$RecordedProcess.processStartTimeUtc).UtcDateTime
    $liveStart = ([DateTime]$LiveWmiProcess.CreationDate).ToUniversalTime()
    $deltaSec = [math]::Abs(($liveStart - $recStart).TotalSeconds)
    if ($deltaSec -gt 5.0) {
        return [pscustomobject]@{ Alive = $true; Owned = $false; Reason = "PID start time mismatch (${deltaSec}s drift)" }
    }
    $cmd = [string]$LiveWmiProcess.CommandLine
    $frag = [string]$RecordedProcess.commandLineFragment
    if ($frag -and ($cmd -notlike "*$frag*")) {
        return [pscustomobject]@{ Alive = $true; Owned = $false; Reason = "CommandLine mismatch for PID $($RecordedProcess.pid)" }
    }
    return [pscustomobject]@{ Alive = $true; Owned = $true; Reason = "Verified owner" }
}

function Wait-HttpEndpoint {
    param(
        [Parameter(Mandatory = $true)][string]$Url,
        [hashtable]$Headers = @{},
        [int]$TimeoutSeconds = 90,
        [Parameter(Mandatory = $true)][string]$ServiceLabel,
        $ProcessObject = $null
    )
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    $lastErr = ""
    while ((Get-Date) -lt $deadline) {
        if ($ProcessObject -and $ProcessObject.HasExited) {
            throw (New-RuntimeFailure -Category "SERVICE_HEALTH_ERROR" -Message "$ServiceLabel exited prematurely with code $($ProcessObject.ExitCode) before passing health check ($Url).")
        }
        try {
            $resp = Invoke-RestMethod -Uri $Url -Headers $Headers -TimeoutSec 5 -ErrorAction Stop
            return $resp
        } catch {
            $lastErr = $_.Exception.Message
            Start-Sleep -Seconds 1
        }
    }
    throw (New-RuntimeFailure -Category "SERVICE_HEALTH_ERROR" -Message "$ServiceLabel failed health check at $Url within ${TimeoutSeconds}s ($lastErr).")
}

Export-ModuleMember -Function `
    New-RuntimeFailure, Resolve-RepoRoot, Get-DefaultRuntimeRoot, Get-DefaultBundlesRoot, `
    Get-RuntimeStatePath, Read-RuntimeState, Save-RuntimeState, New-HexSecret, `
    Test-ProtectedPort, Get-ListeningPortOwners, Assert-PortsAvailable, `
    Test-ResourcePreflight, Test-ModelBundleIntegrity, Test-OwnedProcessMatch, Wait-HttpEndpoint
