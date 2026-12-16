<#
.SYNOPSIS
    Bootstraps isolated M3-B OIDC testing infrastructure (Keycloak 26.8.2 + PostgreSQL 18)
    with transient, non-persisted secrets on loopback ports only.
.NOTES
    Never writes passwords or client secrets to Git, .env, or terminal output.
#>
[CmdletBinding()]
param(
    [switch]$SkipGpuCheck,
    [int]$BackChannelPort = 8081,
    [string]$RealmName = "somnisense-research",
    [string]$BffClientId = "somnisense-bff-client",
    [string]$ExpectedAudience = "somnisense-advanced-api"
)

$ErrorActionPreference = "Stop"

function New-HexSecret {
    param([int]$ByteCount = 24)
    $bytes = New-Object byte[] $ByteCount
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
        return ([BitConverter]::ToString($bytes) -replace '-', '').ToLowerInvariant()
    }
    finally {
        $rng.Dispose()
    }
}

if (-not $SkipGpuCheck) {
    $infListen = Get-NetTCPConnection -LocalPort 8090 -State Listen -ErrorAction SilentlyContinue
    if ($infListen) {
        throw "FastAPI Inference (:8090) appears active. Stop GPU inference before launching Keycloak + PG18 on the 16 GB RAM workstation, or pass -SkipGpuCheck after verifying memory headroom."
    }
}

if ([string]::IsNullOrWhiteSpace($env:KEYCLOAK_DB_PASSWORD)) {
    $env:KEYCLOAK_DB_PASSWORD = New-HexSecret -ByteCount 24
}
if ([string]::IsNullOrWhiteSpace($env:KEYCLOAK_BOOTSTRAP_ADMIN_PASSWORD)) {
    $env:KEYCLOAK_BOOTSTRAP_ADMIN_PASSWORD = New-HexSecret -ByteCount 24
}
if ([string]::IsNullOrWhiteSpace($env:SOMNISENSE_OIDC_CLIENT_SECRET)) {
    $env:SOMNISENSE_OIDC_CLIENT_SECRET = New-HexSecret -ByteCount 32
}

$kcDbUser = if ($env:KEYCLOAK_DB_USER) { $env:KEYCLOAK_DB_USER } else { "keycloak_db_user" }
$kcDbName = if ($env:KEYCLOAK_DB_NAME) { $env:KEYCLOAK_DB_NAME } else { "keycloak_db" }
$kcAdmUser = if ($env:KEYCLOAK_BOOTSTRAP_ADMIN_USER) { $env:KEYCLOAK_BOOTSTRAP_ADMIN_USER } else { "kc_admin" }
$kcPort = if ($env:SOMNISENSE_KEYCLOAK_PORT) { $env:SOMNISENSE_KEYCLOAK_PORT } else { "8180" }
$env:KEYCLOAK_DB_USER = $kcDbUser
$env:KEYCLOAK_DB_NAME = $kcDbName
$env:KEYCLOAK_BOOTSTRAP_ADMIN_USER = $kcAdmUser
$env:KEYCLOAK_BOOTSTRAP_ADMIN_PASSWORD = $env:KEYCLOAK_BOOTSTRAP_ADMIN_PASSWORD

$kcStateNow = (docker inspect --format "{{.State.Health.Status}}" somnisense-keycloak 2>$null)
if ($LASTEXITCODE -eq 0 -and $kcStateNow -eq "healthy") {
    Write-Host "Isolated oidc-test Keycloak 26.8.2 is already healthy; reusing running container."
}
else {
    Write-Host "Starting isolated oidc-test PostgreSQL 18..."
    docker compose --profile oidc-test up -d keycloak-postgres
    if ($LASTEXITCODE -ne 0) {
        throw "docker compose up for keycloak-postgres failed."
    }

    $pgHealthy = $false
    for ($i = 0; $i -lt 30; $i++) {
        $pgState = (docker inspect --format "{{.State.Health.Status}}" somnisense-keycloak-postgres 2>$null)
        if ($LASTEXITCODE -eq 0 -and $pgState -eq "healthy") {
            $pgHealthy = $true
            break
        }
        Start-Sleep -Seconds 2
    }
    if (-not $pgHealthy) {
        throw "somnisense-keycloak-postgres did not reach healthy state within timeout."
    }

    # Synchronize the transient session password on the persistent oidc-test DB volume over local Unix socket.
    $syncDbPwdScript = @'
set -eu
printf '%s\n' "SELECT format('ALTER USER %I WITH PASSWORD %L', :'kc_user', :'kc_pwd') \gexec" | psql -v ON_ERROR_STOP=1 -U "$KC_DB_USER" -d "$KC_DB_NAME" -v kc_user="$KC_DB_USER" -v kc_pwd="$KC_DB_PWD" >/dev/null
'@
    $syncDbPwdScript -replace "`r`n", "`n" | docker exec -i `
        -e "KC_DB_USER=$kcDbUser" `
        -e "KC_DB_NAME=$kcDbName" `
        -e "KC_DB_PWD=$($env:KEYCLOAK_DB_PASSWORD)" `
        somnisense-keycloak-postgres /bin/sh -s
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to synchronize Keycloak PostgreSQL 18 session password."
    }

    Write-Host "Starting isolated oidc-test Keycloak 26.8.2..."
    docker compose --profile oidc-test up -d --force-recreate keycloak
    if ($LASTEXITCODE -ne 0) {
        throw "docker compose up for keycloak failed."
    }

    $healthy = $false
    for ($i = 0; $i -lt 90; $i++) {
        $state = (docker inspect --format "{{.State.Health.Status}}" somnisense-keycloak 2>$null)
        if ($LASTEXITCODE -eq 0 -and $state -eq "healthy") {
            $healthy = $true
            break
        }
        Start-Sleep -Seconds 2
    }
    if (-not $healthy) {
        throw "somnisense-keycloak did not reach healthy state within timeout."
    }
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$realmTemplatePath = Join-Path $PSScriptRoot "realm-somnisense-research.json"

$pyScript = @'
import json, os, sys
p = sys.argv[1]
realm = sys.argv[2]
client_id = sys.argv[3]
audience = sys.argv[4]
bc_port = int(sys.argv[5])
data = json.load(open(p, "r", encoding="utf-8"))
data["realm"] = realm
data["sslRequired"] = "none"  # Local loopback HTTP oidc-test profile only; production realms must use sslRequired=all behind TLS.
client = data["clients"][0]
client["clientId"] = client_id
client["secret"] = os.environ["SOMNISENSE_OIDC_CLIENT_SECRET"]
client["attributes"]["backchannel.logout.url"] = (
    f"http://host.docker.internal:{bc_port}/logout/connect/back-channel/keycloak"
)
client["protocolMappers"][0]["config"]["included.custom.audience"] = audience
if sys.argv[6] == "client-only":
    sys.stdout.write(json.dumps(client))
else:
    sys.stdout.write(json.dumps(data))
'@

$pythonExe = Join-Path $repoRoot ".venv\Scripts\python.exe"
if (-not (Test-Path $pythonExe)) {
    $pythonExe = "python"
}

$renderedRealmJson = ($pyScript | & $pythonExe - $realmTemplatePath $RealmName $BffClientId $ExpectedAudience $BackChannelPort "realm")
if ($LASTEXITCODE -ne 0) {
    throw "Failed to render Keycloak realm configuration JSON."
}
$renderedClientJson = ($pyScript | & $pythonExe - $realmTemplatePath $RealmName $BffClientId $ExpectedAudience $BackChannelPort "client-only")
if ($LASTEXITCODE -ne 0) {
    throw "Failed to render Keycloak client configuration JSON."
}

$renderedRealmJson | docker exec -i somnisense-keycloak /usr/bin/bash -c "cat > /tmp/realm-bootstrap.json"
if ($LASTEXITCODE -ne 0) {
    throw "Failed to stage realm template inside Keycloak container."
}
$renderedClientJson | docker exec -i somnisense-keycloak /usr/bin/bash -c "cat > /tmp/client-bootstrap.json"
if ($LASTEXITCODE -ne 0) {
    throw "Failed to stage client template inside Keycloak container."
}

try {
    $adminCfgScript = @'
set -euo pipefail
TMP_ADM=""
if ! /opt/keycloak/bin/kcadm.sh config credentials --server http://127.0.0.1:8080 --realm master --user "$KC_ADM_USER" --password "$KC_ADM_PWD" >/dev/null 2>&1; then
  if ! /opt/keycloak/bin/kcadm.sh config credentials --server http://127.0.0.1:8080 --realm master --user "$KC_ADM_USER" --password "${KC_BOOTSTRAP_ADMIN_PASSWORD:-$KC_ADM_PWD}" >/dev/null 2>&1; then
    TMP_ADM="kc_tmp_$(date +%s)"
    /opt/keycloak/bin/kc.sh bootstrap-admin user --no-prompt --db=postgres --username "$TMP_ADM" --password:env=KC_ADM_PWD >/dev/null
    /opt/keycloak/bin/kcadm.sh config credentials --server http://127.0.0.1:8080 --realm master --user "$TMP_ADM" --password "$KC_ADM_PWD" >/dev/null
    ADM_ID=$(/opt/keycloak/bin/kcadm.sh get users -r master -q "username=$KC_ADM_USER" --fields id --format csv --noquotes | tr -d '\r' | head -n 1)
    if [ -n "$ADM_ID" ]; then
      /opt/keycloak/bin/kcadm.sh set-password -r master --userid "$ADM_ID" --new-password "$KC_ADM_PWD" >/dev/null
    fi
    /opt/keycloak/bin/kcadm.sh config credentials --server http://127.0.0.1:8080 --realm master --user "$KC_ADM_USER" --password "$KC_ADM_PWD" >/dev/null
    TMP_ID=$(/opt/keycloak/bin/kcadm.sh get users -r master -q "username=$TMP_ADM" --fields id --format csv --noquotes | tr -d '\r' | head -n 1)
    if [ -n "$TMP_ID" ]; then
      /opt/keycloak/bin/kcadm.sh delete "users/$TMP_ID" -r master >/dev/null 2>&1 || true
    fi
  fi
fi
if /opt/keycloak/bin/kcadm.sh get "realms/$KC_REALM" >/dev/null 2>&1; then
  /opt/keycloak/bin/kcadm.sh update "realms/$KC_REALM" -s registrationAllowed=false -s enabled=true -s sslRequired=none -s bruteForceProtected=true -s eventsEnabled=true -s adminEventsEnabled=true -s otpPolicyType=totp -s otpPolicyAlgorithm=HmacSHA256 -s otpPolicyDigits=6 -s otpPolicyPeriod=30 -s "webAuthnPolicyRpEntityName=SOMNISENSE ADVANCED" >/dev/null
  CID=$(/opt/keycloak/bin/kcadm.sh get clients -r "$KC_REALM" -q "clientId=$KC_BFF_CLIENT" --fields id --format csv --noquotes | tr -d '\r')
  if [ -z "$CID" ]; then
    /opt/keycloak/bin/kcadm.sh create clients -r "$KC_REALM" -f /tmp/client-bootstrap.json >/dev/null
  else
    /opt/keycloak/bin/kcadm.sh update "clients/$CID" -r "$KC_REALM" -f /tmp/client-bootstrap.json >/dev/null
  fi
else
  /opt/keycloak/bin/kcadm.sh create realms -f /tmp/realm-bootstrap.json >/dev/null
fi
echo "REALM_BOOTSTRAPPED=$KC_REALM CLIENT=$KC_BFF_CLIENT CLOSED_ENROLLMENT=true"
'@
    $adminCfgScript -replace "`r`n", "`n" | docker exec -i `
        -e "KC_ADM_USER=$kcAdmUser" `
        -e "KC_ADM_PWD=$($env:KEYCLOAK_BOOTSTRAP_ADMIN_PASSWORD)" `
        -e "KC_REALM=$RealmName" `
        -e "KC_BFF_CLIENT=$BffClientId" `
        somnisense-keycloak /usr/bin/bash -s
    if ($LASTEXITCODE -ne 0) {
        throw "Keycloak realm/client bootstrap failed."
    }
}
finally {
    docker exec somnisense-keycloak /usr/bin/rm -f /tmp/realm-bootstrap.json /tmp/client-bootstrap.json 2>$null | Out-Null
}

$env:OIDC_ISSUER_URI = "http://127.0.0.1:${kcPort}/realms/${RealmName}"
$env:SOMNISENSE_OIDC_ENABLED = "true"
$env:SOMNISENSE_OIDC_CLIENT_ID = $BffClientId
$env:SOMNISENSE_OIDC_EXPECTED_AUDIENCE = $ExpectedAudience
$env:SOMNISENSE_KEYCLOAK_PORT = $kcPort

Write-Host "Keycloak OIDC test environment ready on $($env:OIDC_ISSUER_URI) (secrets retained strictly in current PowerShell session)."
