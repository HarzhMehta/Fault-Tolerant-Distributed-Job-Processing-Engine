param(
    [string]$ApiBaseUrl = 'http://127.0.0.1:8080',
    [int]$TimeoutSeconds = 600,
    [string]$OutputPath
)

$ErrorActionPreference = 'Stop'
Import-Module (Join-Path $PSScriptRoot 'tests\AgletTestHelpers.psm1') -Force
$stages = @(
    [pscustomobject]@{ Name = 'baseline'; Jobs = 1; RowsPerInput = 5000 },
    [pscustomobject]@{ Name = 'load'; Jobs = 4; RowsPerInput = 15000 },
    [pscustomobject]@{ Name = 'peak'; Jobs = 8; RowsPerInput = 50000 }
)
$runId = 'aglet-stress-' + [guid]::NewGuid().ToString('N')
$results = New-Object System.Collections.ArrayList
$runTimer = [System.Diagnostics.Stopwatch]::StartNew()
$failure = $null

try {
    $health = Invoke-AgletHttp -Method GET `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/health')
    if ($health.StatusCode -ne 200) {
        throw 'API health check failed before stress test.'
    }

    foreach ($stage in $stages) {
        $bankPath = Join-Path $env:TEMP (
            $runId + '-' + $stage.Name + '-bank.csv'
        )
        $ledgerPath = Join-Path $env:TEMP (
            $runId + '-' + $stage.Name + '-ledger.csv'
        )
        try {
            $bankWriter = [System.IO.StreamWriter]::new(
                $bankPath,
                $false,
                [System.Text.UTF8Encoding]::new($false)
            )
            $ledgerWriter = [System.IO.StreamWriter]::new(
                $ledgerPath,
                $false,
                [System.Text.UTF8Encoding]::new($false)
            )
            try {
                $bankWriter.WriteLine('utr_number,customer_id,amount,currency')
                $ledgerWriter.WriteLine('utr_number,customer_id,amount,currency')
                for ($row = 1; $row -le $stage.RowsPerInput; $row++) {
                    $line = '{0}-{1:D8},customer-{1:D8},100.00,USD' -f `
                        $stage.Name, $row
                    $bankWriter.WriteLine($line)
                    $ledgerWriter.WriteLine($line)
                }
            } finally {
                $bankWriter.Dispose()
                $ledgerWriter.Dispose()
            }

            $stageTimer = [System.Diagnostics.Stopwatch]::StartNew()
            $bankUpload = Invoke-AgletHttp -Method POST `
                -Uri ($ApiBaseUrl.TrimEnd('/') + '/artifacts') `
                -FilePath $bankPath -FileName ($runId + '-bank.csv')
            $ledgerUpload = Invoke-AgletHttp -Method POST `
                -Uri ($ApiBaseUrl.TrimEnd('/') + '/artifacts') `
                -FilePath $ledgerPath -FileName ($runId + '-ledger.csv')
            if ($bankUpload.StatusCode -ne 201 -or $ledgerUpload.StatusCode -ne 201) {
                throw "Artifact upload failed at stress stage '$($stage.Name)'."
            }

            $submissionBatch = Submit-AgletJobsConcurrently `
                -ApiBaseUrl $ApiBaseUrl `
                -Count $stage.Jobs `
                -ArtifactRefs @{
                    bankStatement = $bankUpload.Json.artifactId
                    ledger = $ledgerUpload.Json.artifactId
                }
            $jobIds = New-Object System.Collections.ArrayList
            foreach ($response in $submissionBatch.Responses) {
                if ($response.StatusCode -ne 202) {
                    throw "Concurrent job submission returned HTTP $($response.StatusCode)."
                }
                [void]$jobIds.Add($response.Json.jobId)
            }

            $completedJobs = New-Object System.Collections.ArrayList
            $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
            while ($completedJobs.Count -lt $stage.Jobs -and (Get-Date) -lt $deadline) {
                foreach ($jobId in $jobIds) {
                    if (@($completedJobs | Where-Object { $_.jobId -eq $jobId }).Count -gt 0) {
                        continue
                    }
                    $status = Invoke-AgletHttp -Method GET `
                        -Uri ($ApiBaseUrl.TrimEnd('/') + '/jobs/' + $jobId)
                    if ($status.StatusCode -ne 200) {
                        throw "Status request failed for job $jobId with HTTP $($status.StatusCode)."
                    }
                    if ($status.Json.status -in @(
                            'FAILED',
                            'CANCELLED',
                            'PLANNING_FAILED'
                        )) {
                        throw "Stress job $jobId ended as $($status.Json.status)."
                    }
                    if ($status.Json.status -eq 'SUCCEEDED') {
                        [void]$completedJobs.Add([pscustomobject]@{
                            jobId = $jobId
                            status = $status.Json
                            completedAfterMs = $stageTimer.Elapsed.TotalMilliseconds
                        })
                    }
                }
                if ($completedJobs.Count -lt $stage.Jobs) {
                    Start-Sleep -Milliseconds 500
                }
            }
            if ($completedJobs.Count -ne $stage.Jobs) {
                throw "Stress stage '$($stage.Name)' timed out with $($completedJobs.Count)/$($stage.Jobs) jobs complete."
            }

            $taskCount = 0
            $artifactCount = 0
            foreach ($job in $completedJobs) {
                $taskCount += @($job.status.tasks).Count
                $result = Invoke-AgletHttp -Method GET `
                    -Uri ($ApiBaseUrl.TrimEnd('/') + '/jobs/' + $job.jobId + '/result')
                if ($result.StatusCode -ne 200) {
                    throw "Result retrieval failed for stress job $($job.jobId)."
                }
                $matched = 0
                foreach ($task in $result.Json.tasks) {
                    $matched += [int]$task.resultPayload.MATCHED
                    $artifactCount += @($task.outputArtifactRefs).Count
                }
                if ($matched -ne $stage.RowsPerInput) {
                    throw "Job $($job.jobId) matched $matched rows; expected $($stage.RowsPerInput)."
                }
            }

            $stageTimer.Stop()
            $completionSeconds = $stageTimer.Elapsed.TotalSeconds
            $pairCount = $stage.Jobs * $stage.RowsPerInput
            $latencies = @($completedJobs | ForEach-Object {
                $_.completedAfterMs
            } | Sort-Object)
            $p95Index = [math]::Max(
                0,
                [math]::Ceiling(0.95 * $latencies.Count) - 1
            )
            [void]$results.Add([pscustomobject]@{
                name = $stage.Name
                jobs = $stage.Jobs
                rowsPerInput = $stage.RowsPerInput
                inputBytes = (Get-Item $bankPath).Length + (Get-Item $ledgerPath).Length
                submitBatchMs = [math]::Round($submissionBatch.BatchElapsedMs, 2)
                wallSeconds = [math]::Round($completionSeconds, 2)
                matchedPairsPerSecond = [math]::Round(
                    $pairCount / [math]::Max(0.001, $completionSeconds),
                    2
                )
                jobCompletionP95Seconds = [math]::Round(
                    $latencies[$p95Index] / 1000,
                    2
                )
                taskCount = $taskCount
                outputArtifactCount = $artifactCount
                outcome = 'PASS'
            })
            Write-Output ($results[$results.Count - 1] | ConvertTo-Json -Compress)
        } finally {
            Remove-Item -LiteralPath $bankPath, $ledgerPath -ErrorAction SilentlyContinue
        }
    }
} catch {
    $failure = $_.Exception.Message
    throw
} finally {
    $runTimer.Stop()
    if ([string]::IsNullOrWhiteSpace($OutputPath)) {
        $targetDirectory = Join-Path (Split-Path -Parent $PSScriptRoot) 'target'
        $OutputPath = Join-Path $targetDirectory (
            'stress-results-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '.json'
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
        totalWallSeconds = [math]::Round($runTimer.Elapsed.TotalSeconds, 2)
        outcome = if ($null -eq $failure) { 'PASS' } else { 'FAIL' }
        failure = $failure
        stages = @($results.ToArray())
        notes = @(
            'Bounded local run: up to 8 simultaneous submissions and 50,000 rows per input file.',
            'This is a single-node local baseline, not a production capacity claim.',
            'Input files are removed after the run; accepted jobs and GridFS artifacts remain persisted.'
        )
    } | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $OutputPath -Encoding UTF8
    Close-AgletHttpClient
    Write-Output "Stress results written to $OutputPath"
}
