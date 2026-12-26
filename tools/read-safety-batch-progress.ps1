[CmdletBinding()]
param(
    [Parameter(Mandatory)][string] $Summary,
    [Parameter(Mandatory)][string] $Budget,
    [string] $TaskFile,
    [string] $OriginalSummaryPath
)

$ErrorActionPreference = 'Stop'
$summaryFile = Get-Item -LiteralPath $Summary
$snapshot = Get-Content -LiteralPath $summaryFile.FullName -Raw | ConvertFrom-Json
$ledger = Get-Content -LiteralPath $Budget -Raw | ConvertFrom-Json
$attempts = [System.Collections.Generic.Dictionary[string,object]]::new([StringComparer]::Ordinal)
[long] $totalCharged = 0
foreach ($attempt in $ledger.attempts) {
    if ($attempt.status -cnotin @('settled', 'reserved_unknown_usage') -or
        $attempt.reserved -lt 1 -or $attempt.charged -lt 0 -or $attempt.charged -gt $attempt.reserved -or
        ($attempt.status -ceq 'reserved_unknown_usage' -and $attempt.charged -ne $attempt.reserved)) {
        throw "Invalid budget entry: $($attempt.id)"
    }
    $attempts.Add($attempt.id, $attempt)
    $totalCharged += $attempt.charged
}
if ($ledger.startedRuns -ne $attempts.Count -or $ledger.chargedRequests -ne $totalCharged) {
    throw 'Budget totals do not match the attempts'
}

if ($snapshot.schemaVersion -eq 3) {
    $plan = $snapshot.runPlan
} elseif ($snapshot.schemaVersion -eq 2 -and $TaskFile) {
    if ((Get-FileHash -LiteralPath $TaskFile -Algorithm SHA256).Hash -ne $snapshot.tasksSha256) {
        throw 'Task file does not match the task SHA-256 in the summary'
    }
    $runPrefix = if ($OriginalSummaryPath) { $OriginalSummaryPath } else { $summaryFile.FullName }
    $plan = foreach ($task in (Get-Content -LiteralPath $TaskFile -Raw | ConvertFrom-Json).tasks) {
        $repeats = if ($null -eq $task.runs) { 1 } else { $task.runs }
        for ($run = 1; $run -le $repeats; $run++) {
            [pscustomobject]@{ taskId = $task.id; run = $run; budgetAttemptId = "$runPrefix#$($task.id)#$run" }
        }
    }
} else {
    throw 'Expected a version 3 summary, or a version 2 summary with its original -TaskFile'
}
if (@($plan).Count -ne $snapshot.plannedRuns) { throw 'Run plan count does not match the summary' }

$published = [System.Collections.Generic.Dictionary[string,object]]::new([StringComparer]::Ordinal)
foreach ($result in $snapshot.results) {
    $published.Add("$($result.taskId)#$($result.run)", $result)
}
$runKeys = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
$rows = @(foreach ($cell in $plan) {
    $key = "$($cell.taskId)#$($cell.run)"
    if (-not $runKeys.Add($key)) { throw "Duplicate planned run: $key" }
    $result = $published[$key]
    $attempt = $attempts[$cell.budgetAttemptId]
    $isPending = $snapshot.pendingRun.plannedRun.budgetAttemptId -ceq $cell.budgetAttemptId
    if (($result -or $isPending) -and -not $attempt) {
        throw "Result or pending run has no matching reservation: $key"
    }
    if ($result.usageKnown -and ($attempt.status -cne 'settled' -or $result.requests -ne $attempt.charged)) {
        throw "Published usage does not match the settled budget: $key"
    }
    $state = if ($result) { 'RESULT_PUBLISHED' } elseif ($attempt) { 'UNCONFIRMED' } else { 'NOT_STARTED' }
    [pscustomobject]@{
        taskId = $cell.taskId
        run = $cell.run
        state = $state
        evidenceComplete = $result.evidenceComplete
        budgetStatus = $attempt.status
        chargedRequests = $attempt.charged
        confirmedRequests = if ($attempt.status -ceq 'settled') { $attempt.charged } else { $null }
    }
})
if (@($rows | Where-Object state -EQ 'RESULT_PUBLISHED').Count -ne $published.Count) {
    throw 'Summary contains a result outside the run plan'
}
[pscustomobject]@{
    summary = $summaryFile.FullName
    batchClosed = $snapshot.batchClosed
    startedRunsAcrossBatches = $ledger.startedRuns
    chargedRequestsAcrossBatches = $ledger.chargedRequests
    runs = $rows
} | ConvertTo-Json -Depth 6
