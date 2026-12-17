param(
    [Parameter(Mandatory = $true)][string]$InputDir,
    [Parameter(Mandatory = $true)][string]$OutputDir,
    [string]$ReportFilter = 'TEST-*-phase2-windows.xml',
    [long]$MaxFileBytes = 20971520
)

$ErrorActionPreference = 'Stop'
if ($MaxFileBytes -le 0) {
    throw "MaxFileBytes must be positive (got $MaxFileBytes)."
}

New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$reports = @(Get-ChildItem -Path $InputDir -Filter $ReportFilter -ErrorAction SilentlyContinue | Sort-Object Name)

# Redact JSON-quoted credentials, auth headers, Bearer payloads, JDBC URLs, key=value/key:value
# secrets, and CI runner paths while preserving testcase identifiers and legitimate failure text.
$jsonCredRegex = '(?i)("(?:password|passwd|pwd|token|secret|credential|authorization|api[_-]?key|client[_-]?secret|access[_-]?token|accessToken|refresh[_-]?token|refreshToken|id[_-]?token|idToken)"\s*:\s*")([^"\\]*(?:\\.[^"\\]*)*)(")'
$authSchemeRegex = '(?i)\b(Authorization\s*[=:]\s*(?:Bearer|Basic)\s+)[^\s"''<>&,;]+'
$bearerRegex = '(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{6,}'
$jdbcRegex = '(?i)jdbc:[^\s"<>]+'
$credAssignRegex = '(?i)(\b(?:password|passwd|pwd|token|secret|credential|authorization|api[_-]?key|client[_-]?secret|access[_-]?token|refresh[_-]?token|id[_-]?token)\s*[=:]\s*)[^\s"''<>&,;]+'

$pathMappings = @(
    @{ Key = 'GITHUB_WORKSPACE'; Token = '<workspace>' },
    @{ Key = 'RUNNER_TEMP'; Token = '<runner-temp>' },
    @{ Key = 'USERPROFILE'; Token = '<home>' },
    @{ Key = 'HOME'; Token = '<home>' },
    @{ Key = 'JAVA_HOME'; Token = '<java-home>' },
    @{ Key = 'MAVEN_HOME'; Token = '<maven-home>' }
)

function Sanitize-XmlString([string]$value) {
    if ([string]::IsNullOrEmpty($value)) {
        return $value
    }
    $clean = $value
    foreach ($mapping in $pathMappings) {
        $envVal = [Environment]::GetEnvironmentVariable($mapping.Key)
        if (-not [string]::IsNullOrEmpty($envVal)) {
            $clean = $clean.Replace($envVal, $mapping.Token)
        }
    }
    $clean = [regex]::Replace($clean, $jsonCredRegex, '$1[REDACTED]$3')
    $clean = [regex]::Replace($clean, $jdbcRegex, 'jdbc:[REDACTED]')
    $clean = [regex]::Replace($clean, $authSchemeRegex, '$1[REDACTED]')
    $clean = [regex]::Replace($clean, $bearerRegex, 'Bearer [REDACTED]')
    $clean = [regex]::Replace($clean, $credAssignRegex, '$1[REDACTED]')
    return $clean
}

function Load-HardenedXmlDocument([System.IO.FileInfo]$file, [long]$limitBytes) {
    if ($file.Length -gt $limitBytes) {
        throw "Surefire report '$($file.Name)' exceeds maximum allowed size ($($file.Length) > $limitBytes bytes)."
    }
    $rawContent = [System.IO.File]::ReadAllText($file.FullName, [System.Text.Encoding]::UTF8)
    $settings = New-Object System.Xml.XmlReaderSettings
    $settings.DtdProcessing = [System.Xml.DtdProcessing]::Prohibit
    $settings.XmlResolver = $null
    $settings.MaxCharactersInDocument = $limitBytes
    $sr = New-Object System.IO.StringReader($rawContent)
    try {
        $reader = [System.Xml.XmlReader]::Create($sr, $settings)
        try {
            $doc = New-Object System.Xml.XmlDocument
            $doc.XmlResolver = $null
            $doc.Load($reader)
            return $doc
        } finally {
            $reader.Dispose()
        }
    } finally {
        $sr.Dispose()
    }
}

$total = 0
$failures = 0
$errors = 0
$skipped = 0

foreach ($r in $reports) {
    $doc = Load-HardenedXmlDocument -file $r -limitBytes $MaxFileBytes
    foreach ($tag in @('properties', 'system-out', 'system-err')) {
        $nodes = @($doc.SelectNodes("//$tag"))
        foreach ($n in $nodes) {
            if ($n.ParentNode) {
                $null = $n.ParentNode.RemoveChild($n)
            }
        }
    }
    foreach ($node in $doc.SelectNodes('//*')) {
        if ($node.Attributes) {
            foreach ($attr in @($node.Attributes)) {
                # Preserve testsuite/testcase structural identifiers & numeric counts cleanly
                if ($attr.Name -in @('name', 'classname', 'tests', 'failures', 'errors', 'skipped', 'time')) {
                    continue
                }
                $attr.Value = Sanitize-XmlString $attr.Value
            }
        }
        foreach ($child in @($node.ChildNodes)) {
            if ($child.NodeType -eq [System.Xml.XmlNodeType]::Text -or $child.NodeType -eq [System.Xml.XmlNodeType]::CDATA) {
                $child.Value = Sanitize-XmlString $child.Value
            }
        }
    }
    if ($doc.testsuite) {
        $total += [int]$doc.testsuite.tests
        $failures += [int]$doc.testsuite.failures
        $errors += [int]$doc.testsuite.errors
        $skipped += [int]$doc.testsuite.skipped
    }
    $doc.Save((Join-Path $OutputDir $r.Name))
}

$problems = $failures + $errors + $skipped
@{
    reports  = $reports.Count
    tests    = $total
    failures = $failures
    errors   = $errors
    skipped  = $skipped
    problems = $problems
} | ConvertTo-Json -Compress
