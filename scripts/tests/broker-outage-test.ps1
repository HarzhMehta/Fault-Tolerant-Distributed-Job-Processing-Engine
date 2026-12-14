param(
    [string]$ApiBaseUrl = 'http://127.0.0.1:8080',
    [string]$BrokerContainerName = 'rabbitmq_broker',
    [int]$RecoveryTimeoutSeconds = 180
)

$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'AgletTestHelpers.psm1') -Force
$prefix = 'aglet-broker-recovery-' + [guid]::NewGuid().ToString('N')
$bankPath = Join-Path $env:TEMP ($prefix + '-bank.csv')
$ledgerPath = Join-Path $env:TEMP ($prefix + '-ledger.csv')
$brokerStopped = $false

try {
    docker info *> $null
    if ($LASTEXITCODE -ne 0) {
        throw 'Docker is not available; broker outage test cannot run.'
    }

    New-AgletCsvFile -Path $bankPath -Rows @('recovery-key,cust-1,10.00,USD')
    New-AgletCsvFile -Path $ledgerPath -Rows @('recovery-key,cust-1,10.00,USD')
    $bank = Invoke-AgletHttp -Method POST `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/artifacts') `
        -FilePath $bankPath -FileName ($prefix + '-bank.csv')
    $ledger = Invoke-AgletHttp -Method POST `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/artifacts') `
        -FilePath $ledgerPath -FileName ($prefix + '-ledger.csv')
    if ($bank.StatusCode -ne 201 -or $ledger.StatusCode -ne 201) {
        throw 'Could not upload broker-recovery fixtures before failure injection.'
    }

    $outageTimer = [System.Diagnostics.Stopwatch]::StartNew()
    docker stop --time 2 $BrokerContainerName
    if ($LASTEXITCODE -ne 0) {
        throw "Could not stop the named broker container '$BrokerContainerName'."
    }
    $brokerStopped = $true

    $submission = Submit-AgletJob -ApiBaseUrl $ApiBaseUrl `
        -WorkloadType 'csv-transactions' `
        -ArtifactRefs @{
            bankStatement = $bank.Json.artifactId
            ledger = $ledger.Json.artifactId
        }
    $persisted = Invoke-AgletHttp -Method GET `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/jobs/' + $submission.jobId)
    if ($persisted.StatusCode -ne 200) {
        throw 'Job was not readable from PostgreSQL while RabbitMQ was down.'
    }

    docker start $BrokerContainerName
    if ($LASTEXITCODE -ne 0) {
        throw "Could not restart the named broker container '$BrokerContainerName'."
    }
    $brokerStopped = $false
    $deadline = (Get-Date).AddSeconds(90)
    do {
        $health = docker inspect --format '{{.State.Health.Status}}' $BrokerContainerName
        if ($LASTEXITCODE -eq 0 -and $health -eq 'healthy') {
            break
        }
        Start-Sleep -Seconds 1
    } while ((Get-Date) -lt $deadline)
    if ($health -ne 'healthy') {
        throw 'RabbitMQ did not become healthy within 90 seconds.'
    }
    $outageTimer.Stop()

    $completed = Wait-AgletJob -ApiBaseUrl $ApiBaseUrl `
        -JobId $submission.jobId -TimeoutSeconds $RecoveryTimeoutSeconds
    if ($completed.Status.status -ne 'SUCCEEDED') {
        throw "Job did not recover after RabbitMQ restart: $($completed.Status.status)."
    }
    [ordered]@{
        outcome = 'PASS'
        jobId = $submission.jobId
        persistedWhileBrokerDown = $persisted.StatusCode -eq 200
        brokerOutageAndRestartSeconds = [math]::Round($outageTimer.Elapsed.TotalSeconds, 2)
        jobCompletionAfterRecoverySeconds = [math]::Round($completed.ElapsedMs / 1000, 2)
        status = $completed.Status.status
        taskCount = @($completed.Status.tasks).Count
    } | ConvertTo-Json -Depth 6
} finally {
    if ($brokerStopped) {
        docker start $BrokerContainerName
    }
    Remove-Item -LiteralPath $bankPath, $ledgerPath -ErrorAction SilentlyContinue
    Close-AgletHttpClient
}
