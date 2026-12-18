$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = (Resolve-Path (Join-Path $here "..\..")).Path
$commonPath = Join-Path $repoRoot "scripts\runtime\RuntimeCommon.psm1"
$stopScript = Join-Path $repoRoot "scripts\runtime\stop-local.ps1"
$statusScript = Join-Path $repoRoot "scripts\runtime\status-local.ps1"

Import-Module -Force $commonPath

Describe "R7 Runtime Controls Contract and Safety Tests" {
    It "treats protected ports 5434, 5435, and 8088 as non-overridable" {
        Test-ProtectedPort -Port 5434 | Should Be $true
        Test-ProtectedPort -Port 5435 | Should Be $true
        Test-ProtectedPort -Port 8088 | Should Be $true
        Test-ProtectedPort -Port 8081 | Should Be $false
    }

    It "rejects F: drive overrides cleanly for both runtime and bundles roots" {
        $threwRt = $false
        $threwBun = $false
        try {
            Get-DefaultRuntimeRoot -Override "F:\bad_runtime" | Out-Null
        } catch {
            $threwRt = $_.Exception.Data["RuntimeCategory"] -eq "INVALID_PATH"
        }
        try {
            Get-DefaultBundlesRoot -Override "F:\bad_bundles" | Out-Null
        } catch {
            $threwBun = $_.Exception.Data["RuntimeCategory"] -eq "INVALID_PATH"
        }
        $threwRt | Should Be $true
        $threwBun | Should Be $true
    }

    It "rejects port conflict against protected port with PORT_CONFLICT category" {
        $cat = $null
        try {
            Assert-PortsAvailable -Ports @(5434)
        } catch {
            $cat = $_.Exception.Data["RuntimeCategory"]
        }
        $cat | Should Be "PORT_CONFLICT"
    }

    It "fails cleanly with MODEL_ARTIFACT_ERROR when bundle manifest is missing" {
        $tmpBundles = Join-Path $env:TEMP ("r7-test-bundles-" + [guid]::NewGuid().ToString("N"))
        New-Item -ItemType Directory -Force -Path $tmpBundles | Out-Null
        try {
            $cat = $null
            try {
                Test-ModelBundleIntegrity -BundlesRoot $tmpBundles -BundleId "MissingBundle"
            } catch {
                $cat = $_.Exception.Data["RuntimeCategory"]
            }
            $cat | Should Be "MODEL_ARTIFACT_ERROR"
        } finally {
            Remove-Item -LiteralPath $tmpBundles -Recurse -Force -ErrorAction SilentlyContinue
        }
    }

    It "verifies real frozen bundle manifest when I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles exists" {
        $bundlesRoot = "I:\SOMNISENSE_ADVANCED_DATA\runtime_bundles"
        if (Test-Path -LiteralPath $bundlesRoot) {
            $res = Test-ModelBundleIntegrity -BundlesRoot $bundlesRoot -BundleId "P6B_Hardened6B_DualPath_PlattCal_v1" -SkipArtifactHashes
            $res.Verified | Should Be $true
            $res.ArtifactCount | Should Be 27
        }
    }

    It "validates process ownership strictly on name, start time, and command line" {
        $now = (Get-Date).ToUniversalTime()
        $rec = [pscustomobject]@{
            pid                 = 999999
            processName         = "python"
            processStartTimeUtc = $now.ToString("o")
            commandLineFragment = "somnisense_inference.main:app"
        }
        $wmiGood = [pscustomobject]@{
            Name         = "python.exe"
            CreationDate = $now.AddSeconds(1)
            CommandLine  = '"C:\py\python.exe" -m uvicorn somnisense_inference.main:app --port 8090'
        }
        $wmiWrongCmd = [pscustomobject]@{
            Name         = "python.exe"
            CreationDate = $now.AddSeconds(1)
            CommandLine  = '"C:\py\python.exe" unrelated.py'
        }
        $wmiReusedPid = [pscustomobject]@{
            Name         = "python.exe"
            CreationDate = $now.AddMinutes(5)
            CommandLine  = '"C:\py\python.exe" -m uvicorn somnisense_inference.main:app'
        }
        (Test-OwnedProcessMatch -RecordedProcess $rec -LiveWmiProcess $wmiGood).Owned | Should Be $true
        (Test-OwnedProcessMatch -RecordedProcess $rec -LiveWmiProcess $wmiWrongCmd).Owned | Should Be $false
        (Test-OwnedProcessMatch -RecordedProcess $rec -LiveWmiProcess $wmiReusedPid).Owned | Should Be $false
        (Test-OwnedProcessMatch -RecordedProcess $rec -LiveWmiProcess $null).Alive | Should Be $false
    }

    It "runs status-local and stop-local idempotently when no session state exists" {
        $tmpRt = Join-Path $env:TEMP ("r7-test-rt-" + [guid]::NewGuid().ToString("N"))
        New-Item -ItemType Directory -Force -Path $tmpRt | Out-Null
        try {
            $statusJson = & $statusScript -RuntimeRoot $tmpRt -Json | ConvertFrom-Json
            $statusJson.active | Should Be $false
            & $stopScript -RuntimeRoot $tmpRt | Out-Null
            $LASTEXITCODE | Should Be 0
            & $stopScript -RuntimeRoot $tmpRt | Out-Null
            $LASTEXITCODE | Should Be 0
        } finally {
            Remove-Item -LiteralPath $tmpRt -Recurse -Force -ErrorAction SilentlyContinue
        }
    }
}
