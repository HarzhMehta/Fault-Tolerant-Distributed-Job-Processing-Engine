param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("run", "migrate")]
    [string]$Mode,

    [Parameter(Mandatory = $false)]
    [string]$MainClass
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot
$envFile = Join-Path $projectRoot ".env"

if (-not (Test-Path $envFile -PathType Leaf)) {
    throw "Missing .env. Copy .env.example to .env and replace its placeholder values."
}

Get-Content $envFile | ForEach-Object {
    $line = $_
    if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$') {
        $name = $Matches[1]
        $value = $Matches[2]
        if ($value.Length -ge 2 -and
            (($value.StartsWith('"') -and $value.EndsWith('"')) -or
             ($value.StartsWith("'") -and $value.EndsWith("'")))) {
            $value = $value.Substring(1, $value.Length - 2)
        }
        if ([string]::IsNullOrWhiteSpace(
                [Environment]::GetEnvironmentVariable($name, "Process")
            )) {
            [Environment]::SetEnvironmentVariable($name, $value, "Process")
        }
    }
}

if (-not $env:AGLET_DB_USER) {
    $env:AGLET_DB_USER = $env:POSTGRES_USER
}
if (-not $env:AGLET_DB_PASSWORD) {
    $env:AGLET_DB_PASSWORD = $env:POSTGRES_PASSWORD
}
if (-not $env:AGLET_DB_URL) {
    if (-not $env:POSTGRES_DB) {
        throw "Set AGLET_DB_URL or POSTGRES_DB in .env."
    }
    $env:AGLET_DB_URL = "jdbc:postgresql://127.0.0.1:5432/$env:POSTGRES_DB"
}

Set-Location $projectRoot
if ($Mode -eq "migrate") {
    & mvn -q flyway:migrate
    exit $LASTEXITCODE
}

if ([string]::IsNullOrWhiteSpace($MainClass)) {
    throw "Provide a Java main class when Mode is run."
}

& mvn -q -DskipTests compile exec:java "-Dexec.mainClass=$MainClass"
exit $LASTEXITCODE
