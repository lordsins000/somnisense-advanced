<#
.SYNOPSIS
    Offline M3-B procedure to bootstrap the first ACTIVE platform system_admin
    using restricted migrator DB credentials (never somnisense_app).
.NOTES
    Requires explicit confirmation of the exact Keycloak OIDC issuer and sub UUID.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$OidcIssuer,

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$OidcSubject,

    [string]$DisplayName = "Initial System Administrator",

    [Parameter(Mandatory = $true)]
    [ValidateNotNullOrEmpty()]
    [string]$OperatorActor,

    [switch]$ConfirmExactIdentity,

    [string]$DbContainer = "somnisense-advanced-postgres",
    [string]$DbName = "somnisense_advanced",
    [string]$MigratorUser = $(if ($env:SOMNISENSE_MIGRATOR_USER) { $env:SOMNISENSE_MIGRATOR_USER } else { "somnisense_migrator" })
)

$ErrorActionPreference = "Stop"

if ($MigratorUser -ne "somnisense_migrator") {
    throw "SECURITY VIOLATION: Refuse to execute first-admin bootstrap without restricted role somnisense_migrator."
}

$trimmedIssuer = $OidcIssuer.Trim()
$trimmedSubject = $OidcSubject.Trim()
if ($trimmedIssuer.ToLowerInvariant() -eq "somnisense-local-dev") {
    throw "Refusing to bootstrap somnisense-local-dev issuer as real system_admin."
}

if (-not $ConfirmExactIdentity) {
    Write-Host "Confirm exact OIDC identity before granting platform system_admin:"
    Write-Host "  Issuer  : $trimmedIssuer"
    Write-Host "  Subject : $trimmedSubject"
    Write-Host "  Database: $DbName (role: $MigratorUser)"
    $typed = Read-Host "Type YES_CONFIRMED to proceed"
    if ($typed -ne "YES_CONFIRMED") {
        throw "Bootstrap canceled by operator confirmation check."
    }
}

$migPwd = $env:SOMNISENSE_MIGRATOR_PASSWORD
if ([string]::IsNullOrWhiteSpace($migPwd)) {
    $sec = Read-Host "Enter $MigratorUser password" -AsSecureString
    $ptr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec)
    try {
        $migPwd = [System.Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr)
    }
    finally {
        [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr)
    }
}

$sqlPath = Join-Path $PSScriptRoot "bootstrap_first_system_admin.sql"
Get-Content $sqlPath -Raw | docker exec -i `
    -e "PGPASSWORD=$migPwd" `
    $DbContainer `
    psql -v ON_ERROR_STOP=1 `
    -U $MigratorUser `
    -d $DbName `
    -v "oidc_issuer=$trimmedIssuer" `
    -v "oidc_subject=$trimmedSubject" `
    -v "display_name=$DisplayName" `
    -v "operator_actor=$OperatorActor" `
    -v "confirm_exact_identity=YES_CONFIRMED"

if ($LASTEXITCODE -ne 0) {
    throw "Offline first-system_admin bootstrap failed."
}
