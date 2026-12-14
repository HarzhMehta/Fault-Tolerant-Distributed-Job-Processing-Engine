param(
    [string]$ApiBaseUrl = 'http://127.0.0.1:8080',
    [string]$CoordinatorBaseUrl = 'http://127.0.0.1:8081'
)

$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'AgletTestHelpers.psm1') -Force
$prefix = 'aglet-contract-' + [guid]::NewGuid().ToString('N')
$bankPath = Join-Path $env:TEMP ($prefix + '-bank.csv')
$ledgerPath = Join-Path $env:TEMP ($prefix + '-ledger.csv')

try {
    $health = Invoke-AgletHttp -Method GET -Uri ($ApiBaseUrl.TrimEnd('/') + '/health')
    if ($health.StatusCode -ne 200 -or $health.Json.status -ne 'ok') {
        throw 'API health check failed.'
    }

    $invalid = Invoke-AgletHttp -Method POST `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/jobs') `
        -JsonBody '{"workloadType":"csv-transactions","parameters":{},"artifactRefs":{}}'
    if ($invalid.StatusCode -ne 400) {
        throw "Empty artifact references returned HTTP $($invalid.StatusCode), expected 400."
    }

    $unauthorized = Invoke-AgletHttp -Method POST `
        -Uri ($CoordinatorBaseUrl.TrimEnd('/') + '/internal/workers/register') `
        -JsonBody '{"workerId":"33333333-3333-4333-8333-333333333333","workerName":"unauthorized-test","capabilities":{}}' `
        -Headers @{ Authorization = 'Bearer deliberately-invalid-test-token' }
    if ($unauthorized.StatusCode -ne 401) {
        throw "Invalid coordinator token returned HTTP $($unauthorized.StatusCode), expected 401."
    }

    New-AgletCsvFile -Path $bankPath -Rows @(
        'match,cust-1,10.00,USD',
        'difference,cust-2,12.00,USD',
        'bank-only,cust-3,5.00,USD'
    )
    New-AgletCsvFile -Path $ledgerPath -Rows @(
        'match,cust-1,10.00,USD',
        'difference,cust-2,11.00,USD',
        'ledger-only,cust-4,2.00,USD'
    )
    $bank = Invoke-AgletHttp -Method POST `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/artifacts') `
        -FilePath $bankPath -FileName ($prefix + '-bank.csv')
    $ledger = Invoke-AgletHttp -Method POST `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/artifacts') `
        -FilePath $ledgerPath -FileName ($prefix + '-ledger.csv')
    if ($bank.StatusCode -ne 201 -or $ledger.StatusCode -ne 201) {
        throw 'GridFS upload failed.'
    }

    $submission = Submit-AgletJob -ApiBaseUrl $ApiBaseUrl `
        -WorkloadType 'csv-transactions' `
        -ArtifactRefs @{
            bankStatement = $bank.Json.artifactId
            ledger = $ledger.Json.artifactId
        }
    $readBack = Invoke-AgletHttp -Method GET `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/jobs/' + $submission.jobId)
    if ($readBack.StatusCode -ne 200 -or $readBack.Json.jobId -ne $submission.jobId) {
        throw 'Persisted job could not be read back through the API.'
    }

    $completed = Wait-AgletJob -ApiBaseUrl $ApiBaseUrl `
        -JobId $submission.jobId -TimeoutSeconds 120
    if ($completed.Status.status -ne 'SUCCEEDED') {
        throw "Contract test job ended as $($completed.Status.status)."
    }
    $result = Invoke-AgletHttp -Method GET `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/jobs/' + $submission.jobId + '/result')
    if ($result.StatusCode -ne 200) {
        throw "Successful job result returned HTTP $($result.StatusCode)."
    }
    $counts = @{}
    $artifactCount = 0
    foreach ($task in $result.Json.tasks) {
        foreach ($property in $task.resultPayload.PSObject.Properties) {
            $counts[$property.Name] =
                [int]$counts[$property.Name] + [int]$property.Value
        }
        $artifactCount += @($task.outputArtifactRefs).Count
    }
    if ($counts.MATCHED -ne 1 -or $counts.AMOUNT_MISMATCH -ne 1 -or
            $counts.MISSING_SIDE -ne 2 -or $artifactCount -lt 1) {
        throw 'Contract test result did not match expected reconciliation counts.'
    }

    [ordered]@{
        outcome = 'PASS'
        invalidRequestStatus = $invalid.StatusCode
        invalidTokenStatus = $unauthorized.StatusCode
        persistedJobStatus = $readBack.Json.status
        finalJobStatus = $completed.Status.status
        taskCount = @($completed.Status.tasks).Count
        outputArtifactCount = $artifactCount
        reconciliationCounts = $counts
        jobId = $submission.jobId
    } | ConvertTo-Json -Depth 8
} finally {
    Remove-Item -LiteralPath $bankPath, $ledgerPath -ErrorAction SilentlyContinue
    Close-AgletHttpClient
}
