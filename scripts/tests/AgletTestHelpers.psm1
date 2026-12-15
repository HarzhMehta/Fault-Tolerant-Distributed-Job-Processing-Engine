Add-Type -AssemblyName System.Net.Http

$script:AgletHttpClient = [System.Net.Http.HttpClient]::new()
$script:AgletHttpClient.Timeout = [TimeSpan]::FromSeconds(120)

function Invoke-AgletHttp {
    param(
        [Parameter(Mandatory = $true)]
        [ValidateSet('GET', 'POST')]
        [string]$Method,
        [Parameter(Mandatory = $true)]
        [string]$Uri,
        [string]$JsonBody,
        [string]$FilePath,
        [string]$FileName,
        [hashtable]$Headers
    )

    $request = [System.Net.Http.HttpRequestMessage]::new(
        [System.Net.Http.HttpMethod]::new($Method),
        $Uri
    )
    $response = $null
    $timer = [System.Diagnostics.Stopwatch]::StartNew()
    try {
        if (-not [string]::IsNullOrWhiteSpace($JsonBody)) {
            $request.Content = [System.Net.Http.StringContent]::new(
                $JsonBody,
                [System.Text.Encoding]::UTF8,
                'application/json'
            )
        } elseif (-not [string]::IsNullOrWhiteSpace($FilePath)) {
            $content = [System.Net.Http.ByteArrayContent]::new(
                [System.IO.File]::ReadAllBytes($FilePath)
            )
            $content.Headers.ContentType =
                [System.Net.Http.Headers.MediaTypeHeaderValue]::new('text/csv')
            $request.Content = $content
            $request.Headers.Add('X-Filename', $FileName)
        }

        if ($null -ne $Headers) {
            foreach ($header in $Headers.GetEnumerator()) {
                $request.Headers.TryAddWithoutValidation(
                    $header.Key,
                    [string]$header.Value
                ) | Out-Null
            }
        }

        $response = $script:AgletHttpClient.SendAsync(
            $request
        ).GetAwaiter().GetResult()
        $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        $json = $null
        if (-not [string]::IsNullOrWhiteSpace($body)) {
            $json = ConvertFrom-Json -InputObject $body
        }
        [pscustomobject]@{
            StatusCode = [int]$response.StatusCode
            Body = $body
            Json = $json
            ElapsedMs = $timer.Elapsed.TotalMilliseconds
        }
    } finally {
        if ($null -ne $response) {
            $response.Dispose()
        }
        $request.Dispose()
    }
}

function New-AgletCsvFile {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Path,
        [Parameter(Mandatory = $true)]
        [string[]]$Rows
    )

    $writer = [System.IO.StreamWriter]::new(
        $Path,
        $false,
        [System.Text.UTF8Encoding]::new($false)
    )
    try {
        $writer.WriteLine('utr_number,customer_id,amount,currency')
        foreach ($row in $Rows) {
            $writer.WriteLine($row)
        }
    } finally {
        $writer.Dispose()
    }
}

function Submit-AgletJob {
    param(
        [string]$ApiBaseUrl,
        [string]$WorkloadType,
        [hashtable]$ArtifactRefs
    )

    $body = @{
        workloadType = $WorkloadType
        parameters = @{}
        artifactRefs = $ArtifactRefs
    } | ConvertTo-Json -Compress -Depth 8
    $response = Invoke-AgletHttp -Method POST `
        -Uri ($ApiBaseUrl.TrimEnd('/') + '/jobs') `
        -JsonBody $body
    if ($response.StatusCode -ne 202) {
        throw "Job submission failed with HTTP $($response.StatusCode): $($response.Body)"
    }
    $response.Json
}

function Submit-AgletJobsConcurrently {
    param(
        [string]$ApiBaseUrl,
        [int]$Count,
        [hashtable]$ArtifactRefs
    )

    $body = @{
        workloadType = 'csv-transactions'
        parameters = @{}
        artifactRefs = $ArtifactRefs
    } | ConvertTo-Json -Compress -Depth 8
    $requests = New-Object System.Collections.ArrayList
    $tasks = New-Object System.Collections.ArrayList
    $timer = [System.Diagnostics.Stopwatch]::StartNew()

    for ($index = 0; $index -lt $Count; $index++) {
        $request = [System.Net.Http.HttpRequestMessage]::new(
            [System.Net.Http.HttpMethod]::Post,
            ($ApiBaseUrl.TrimEnd('/') + '/jobs')
        )
        $request.Content = [System.Net.Http.StringContent]::new(
            $body,
            [System.Text.Encoding]::UTF8,
            'application/json'
        )
        [void]$requests.Add($request)
        [void]$tasks.Add($script:AgletHttpClient.SendAsync($request))
    }

    try {
        [System.Threading.Tasks.Task]::WhenAll(
            [System.Threading.Tasks.Task[]]$tasks.ToArray()
        ).GetAwaiter().GetResult()
        $responses = New-Object System.Collections.ArrayList
        foreach ($task in $tasks) {
            $response = $task.GetAwaiter().GetResult()
            $responseBody = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
            $responseJson = ConvertFrom-Json -InputObject $responseBody
            [void]$responses.Add([pscustomobject]@{
                StatusCode = [int]$response.StatusCode
                Body = $responseBody
                Json = $responseJson
            })
            $response.Dispose()
        }
        [pscustomobject]@{
            BatchElapsedMs = $timer.Elapsed.TotalMilliseconds
            Responses = @($responses.ToArray())
        }
    } finally {
        foreach ($request in $requests) {
            $request.Dispose()
        }
    }
}

function Wait-AgletJob {
    param(
        [string]$ApiBaseUrl,
        [string]$JobId,
        [int]$TimeoutSeconds = 120,
        [int]$PollMilliseconds = 500
    )

    $timer = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        $response = Invoke-AgletHttp -Method GET `
            -Uri ($ApiBaseUrl.TrimEnd('/') + '/jobs/' + $JobId)
        if ($response.StatusCode -ne 200) {
            throw "Could not read job $JobId status: HTTP $($response.StatusCode) $($response.Body)"
        }
        if ($response.Json.status -in @(
                'SUCCEEDED',
                'FAILED',
                'CANCELLED',
                'PLANNING_FAILED'
            )) {
            return [pscustomobject]@{
                Status = $response.Json
                ElapsedMs = $timer.Elapsed.TotalMilliseconds
            }
        }
        Start-Sleep -Milliseconds $PollMilliseconds
    } while ($timer.Elapsed.TotalSeconds -lt $TimeoutSeconds)

    throw "Timed out waiting for job $JobId after $TimeoutSeconds seconds."
}

function Close-AgletHttpClient {
    $script:AgletHttpClient.Dispose()
}

Export-ModuleMember -Function @(
    'Close-AgletHttpClient',
    'Invoke-AgletHttp',
    'New-AgletCsvFile',
    'Submit-AgletJob',
    'Submit-AgletJobsConcurrently',
    'Wait-AgletJob'
)
