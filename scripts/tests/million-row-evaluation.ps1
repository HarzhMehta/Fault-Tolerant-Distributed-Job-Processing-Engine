param(
    [string]$ApiBaseUrl = 'http://127.0.0.1:8080',
    [int]$RowsPerInput = 1000000,
    [int]$TimeoutSeconds = 900,
    [string]$OutputPath
)

$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'AgletTestHelpers.psm1') -Force
$runId = 'aglet-million-' + [guid]::NewGuid().ToString('N')
$bankPath = Join-Path $env:TEMP ($runId + '-bank.csv')
$ledgerPath = Join-Path $env:TEMP ($runId + '-ledger.csv')
$jobId = $null
$failure = $null
$resultMetrics = $null
$generationTimer = [System.Diagnostics.Stopwatch]::StartNew()

function Get-SequentialMatchCount {
    param(
        [Parameter(Mandatory = $true)]
        [string]$BankPath,
        [Parameter(Mandatory = $true)]
        [string]$LedgerPath
    )

    $bankReader = [System.IO.StreamReader]::new($BankPath)
    $ledgerReader = [System.IO.StreamReader]::new($LedgerPath)
    try {
        $bankHeader = $bankReader.ReadLine()
        $ledgerHeader = $ledgerReader.ReadLine()
        if ($bankHeader -ne $ledgerHeader) {
            throw 'Sequential oracle found different CSV headers.'
        }

        $matched = 0
        while ($true) {
            $bankRow = $bankReader.ReadLine()
            $ledgerRow = $ledgerReader.ReadLine()
            if ($null -eq $bankRow -and $null -eq $ledgerRow) {
                break
            }
            if ($null -eq $bankRow -or $null -eq $ledgerRow -or
                    $bankRow -cne $ledgerRow) {
                throw "Sequential oracle found different input rows at row $($matched + 1)."
            }
            $matched++
        }
        return $matched
    } finally {
        $bankReader.Dispose()
        $ledgerReader.Dispose()
    }
}

if ($RowsPerInput -lt 1) {
    throw 'RowsPerInput must be positive.'
}

try {
    foreach ($path in @($bankPath, $ledgerPath)) {
        $writer = [System.IO.StreamWriter]::new(
            $path,
            $false,
            [System.Text.UTF8Encoding]::new($false)
        )
        try {
            $writer.WriteLine('utr_number,customer_id,amount,currency')
            for ($row = 1; $row -le $RowsPerInput; $row++) {
                $writer.WriteLine(
                    'million-{0:D7},customer-{0:D7},100.00,USD' -f $row
                )
            }
        } finally {
            $writer.Dispose()
        }
    }
    $generationTimer.Stop()

    $oracleTimer = [System.Diagnostics.Stopwatch]::StartNew()
    $expectedMatches = Get-SequentialMatchCount `
        -BankPath $bankPath -LedgerPath $ledgerPath
    $oracleTimer.Stop()
    if ($expectedMatches -ne $RowsPerInput) {
        throw "Sequential oracle counted $expectedMatches rows; expected $RowsPerInput."
    }

    $health = Invoke-AgletHttp -Method GET `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/health')
    if ($health.StatusCode -ne 200) {
        throw 'API health check failed before the million-row evaluation.'
    }

    $engineTimer = [System.Diagnostics.Stopwatch]::StartNew()
    $bank = Invoke-AgletHttp -Method POST `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/artifacts') `
        -FilePath $bankPath -FileName ($runId + '-bank.csv')
    $ledger = Invoke-AgletHttp -Method POST `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/artifacts') `
        -FilePath $ledgerPath -FileName ($runId + '-ledger.csv')
    if ($bank.StatusCode -ne 201 -or $ledger.StatusCode -ne 201) {
        throw 'Input artifact upload failed.'
    }

    $submission = Submit-AgletJob -ApiBaseUrl $ApiBaseUrl `
        -WorkloadType 'csv-transactions' `
        -ArtifactRefs @{
            bankStatement = $bank.Json.artifactId
            ledger = $ledger.Json.artifactId
        }
    $jobId = $submission.jobId
    $completed = Wait-AgletJob -ApiBaseUrl $ApiBaseUrl `
        -JobId $jobId -TimeoutSeconds $TimeoutSeconds
    if ($completed.Status.status -ne 'SUCCEEDED') {
        throw "Million-row job ended as $($completed.Status.status)."
    }

    $result = Invoke-AgletHttp -Method GET `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/jobs/' + $jobId + '/result')
    if ($result.StatusCode -ne 200) {
        throw "Result retrieval returned HTTP $($result.StatusCode)."
    }

    $actualCounts = @{}
    $artifactCount = 0
    foreach ($task in $result.Json.tasks) {
        foreach ($property in $task.resultPayload.PSObject.Properties) {
            $actualCounts[$property.Name] =
                [int]$actualCounts[$property.Name] + [int]$property.Value
        }
        $artifactCount += @($task.outputArtifactRefs).Count
    }
    $distributedMatches = [int]$actualCounts['MATCHED']
    if ($distributedMatches -ne $expectedMatches -or
            ($actualCounts.Keys | Where-Object {
                $_ -ne 'MATCHED' -and [int]$actualCounts[$_] -ne 0
            }).Count -gt 0) {
        throw "Distributed result counts do not match the sequential oracle: $($actualCounts | ConvertTo-Json -Compress)."
    }

    $engineTimer.Stop()
    $resultMetrics = [ordered]@{
        jobId = $jobId
        status = $completed.Status.status
        rowsPerInput = $RowsPerInput
        expectedMatches = $expectedMatches
        distributedMatches = $distributedMatches
        taskCount = @($completed.Status.tasks).Count
        outputArtifactCount = $artifactCount
        inputBytes = (Get-Item $bankPath).Length + (Get-Item $ledgerPath).Length
        generationSeconds = [math]::Round($generationTimer.Elapsed.TotalSeconds, 2)
        oracleSeconds = [math]::Round($oracleTimer.Elapsed.TotalSeconds, 2)
        engineSeconds = [math]::Round($engineTimer.Elapsed.TotalSeconds, 2)
        enginePairsPerSecond = [math]::Round(
            $RowsPerInput / [math]::Max(0.001, $engineTimer.Elapsed.TotalSeconds),
            2
        )
        jobCompletionSeconds = [math]::Round($completed.ElapsedMs / 1000, 2)
        outcome = 'PASS'
    }
    Write-Output ($resultMetrics | ConvertTo-Json -Compress -Depth 6)
} catch {
    $failure = $_.Exception.Message
    throw
} finally {
    if ([string]::IsNullOrWhiteSpace($OutputPath)) {
        $targetDirectory = Join-Path (
            Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
        ) 'target'
        $OutputPath = Join-Path $targetDirectory (
            'million-row-results-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '.json'
        )
    }
    $outputDirectory = Split-Path -Parent $OutputPath
    if (-not [string]::IsNullOrWhiteSpace($outputDirectory) -and
            -not (Test-Path $outputDirectory)) {
        New-Item -ItemType Directory -Path $outputDirectory -Force | Out-Null
    }
    [ordered]@{
        generatedAt = [DateTimeOffset]::Now.ToString('o')
        apiBaseUrl = $ApiBaseUrl
        outcome = if ($null -eq $failure) { 'PASS' } else { 'FAIL' }
        failure = $failure
        result = $resultMetrics
        note = 'The generated matching dataset is checked by a separate sequential exact-row oracle. Jobs and GridFS artifacts remain persisted.'
    } | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $OutputPath -Encoding UTF8
    Remove-Item -LiteralPath $bankPath, $ledgerPath -ErrorAction SilentlyContinue
    Close-AgletHttpClient
    Write-Output "Million-row results written to $OutputPath"
}
