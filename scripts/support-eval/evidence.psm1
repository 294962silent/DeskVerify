Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$script:caseIds = @('DV-01a','DV-01b','DV-01c','DV-02','DV-03a','DV-03b','DV-04',
    'DV-05','DV-06','DV-07a','DV-07b','DV-07c','DV-08a','DV-08b')

function Get-EvalCaseIds { $script:caseIds }

function Get-EvalVerdict {
    param([object[]]$Cases = @(), [ValidateSet('PASS','FAIL','MISSING')][string]$Golden = 'MISSING',
        [bool]$CleanupVerified = $false, [string[]]$ExpectedCaseIds = $script:caseIds)

    $known = [Collections.Generic.HashSet[string]]::new($ExpectedCaseIds, [StringComparer]::Ordinal)
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    if (!$known.Count -or $known.Count -ne $ExpectedCaseIds.Count) { throw 'Invalid expected case IDs.' }
    $pass = 0
    $fail = 0
    foreach ($row in $Cases) {
        if (!$known.Contains($row.caseId) -or !$seen.Add($row.caseId)) { throw 'Unexpected or duplicate case ID.' }
        switch -CaseSensitive ($row.status) {
            'PASS' { $pass++ }
            'FAIL' { $fail++ }
            'NOT RUN' {}
            default { throw 'Unknown case status.' }
        }
    }
    $notRun = $known.Count - $pass - $fail
    $status = 'PASS'
    $exit = 0
    if ($fail -or $Golden -ceq 'FAIL') {
        $status = 'FAIL'
        $exit = 1
    } elseif ($notRun -or $Golden -cne 'PASS' -or !$CleanupVerified) {
        $status = 'INCOMPLETE'
        $exit = 2
    }
    return [ordered]@{ status = $status; exitCode = $exit; passed = $pass; failed = $fail; notRun = $notRun }
}

function Assert-EvalEvidencePath([string]$Path) {
    if ($Path -cnotmatch '^evidence/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*(?:/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*)*$' -or
        $Path -match '(?:^|/)(?:private|[^/]*\.env)(?:$|/)') {
        throw 'Evidence paths must be relative to the run evidence directory.'
    }
    return $Path
}

function Protect-EvalText([string]$Text, [string[]]$PrivateValues) {
    if ($Text.Length -gt 20000) { throw 'Evidence text exceeds its size limit.' }
    if ($Text -match '(?i)(?:\bBearer\s+\S|eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+|(?:sk|oc_sk)_[A-Za-z0-9_-]{12,}|(?:sk|oc_sk)-[A-Za-z0-9_-]{12,}|(?:hmac.secret|api.key|password|authorization|cookie)\s*["'']?\s*[:=]\s*["'']?\S)') {
        throw 'Evidence contains private credential-shaped text.'
    }
    foreach ($value in $PrivateValues) {
        if ($value -and $Text.Contains($value, [StringComparison]::Ordinal)) {
            throw 'Evidence contains a configured private value.'
        }
    }
    return $Text
}

function ConvertTo-EvalEvidenceValue($Value, [string[]]$PrivateValues) {
    if ($null -eq $Value) { return $null }
    if ($Value -is [string]) { return (Protect-EvalText $Value $PrivateValues) }
    if ($Value -is [ValueType] -and $Value -isnot [enum] -and
        $Value -isnot [datetime] -and $Value -isnot [datetimeoffset]) { return $Value }
    if ($Value -is [array] -or $Value -is [Collections.IList]) {
        if ($Value.Count -gt 100) { throw 'Evidence list exceeds its size limit.' }
        $items = foreach ($item in $Value) {
            if ($item -is [Collections.IEnumerable] -and $item -isnot [string]) {
                throw 'Evidence lists may contain only selected scalar fields.'
            }
            ConvertTo-EvalEvidenceValue $item $PrivateValues
        }
        return ,@($items)
    }
    throw 'Evidence must use selected scalar fields rather than raw API objects.'
}

function ConvertTo-EvalObservation {
    param([Parameter(Mandatory)][Collections.IDictionary]$Observation, [string[]]$PrivateValues = @())
    if ($Observation.caseId -cnotin $script:caseIds -or
        $Observation.source -cnotin @('browser','api','database','runtime','fixture','golden')) {
        throw 'Invalid case or evidence source.'
    }
    if (!$Observation.assertion -or $Observation.matches -isnot [bool]) { throw 'Invalid case observation.' }
    $selected = [ordered]@{
        caseId = $Observation.caseId
        source = $Observation.source
        assertion = Protect-EvalText ([string]$Observation.assertion) $PrivateValues
        expected = ConvertTo-EvalEvidenceValue $Observation.expected $PrivateValues
        observed = ConvertTo-EvalEvidenceValue $Observation.observed $PrivateValues
        matches = $Observation.matches
    }
    if ($Observation['evidencePath']) {
        $selected.evidencePath = Assert-EvalEvidencePath (Protect-EvalText "$($Observation.evidencePath)" $PrivateValues)
    }
    return $selected
}

function ConvertTo-EvalCase($Case, [string[]]$PrivateValues, [string]$ArtifactPath) {
    $observations = @(
        foreach ($item in $Case['observations']) {
            $safe = ConvertTo-EvalObservation $item -PrivateValues $PrivateValues
            if ($safe.caseId -cne $Case.caseId) { throw 'Observation belongs to another case.' }
            if ($safe.Contains('evidencePath') -and !(Test-Path -LiteralPath (Join-Path $ArtifactPath $safe.evidencePath) -PathType Leaf)) {
                throw 'Referenced evidence artifact is missing.'
            }
            $safe
        }
    )
    $status = $Case.status
    $reason = Protect-EvalText ([string]$Case['reason']) $PrivateValues
    if ($status -ceq 'PASS' -and $observations.Count -eq 0) {
        $status = 'NOT RUN'
        $reason = 'No scorable observation was recorded.'
    }
    if ($status -ceq 'PASS' -and @($observations | Where-Object { !$_.matches }).Count) { $status = 'FAIL' }
    if ($status -ceq 'FAIL' -and !$reason) {
        $failures = @($observations | Where-Object { !$_.matches } | ForEach-Object { $_.assertion })
        $reason = if ($failures.Count) { 'Failed: ' + ($failures -join ', ') } else { 'A scoped case assertion failed.' }
    }
    if ($status -ceq 'NOT RUN' -and !$reason) { $reason = 'Prerequisite or observation missing.' }
    $selected = [ordered]@{ caseId = $Case.caseId; status = $status; reason = $reason; observations = $observations }
    if ($null -ne $Case['durationMs']) { $selected.durationMs = [long]$Case['durationMs'] }
    if ($Case['failureCategory']) { $selected.failureCategory = Protect-EvalText ([string]$Case['failureCategory']) $PrivateValues }
    $links = [ordered]@{}
    foreach ($name in @('requestId','conversationId','documentId','documentVersion','ticketId','outboxEventId','workerId','replacementWorkerId')) {
        $value = if ($Case['links']) { $Case['links'][$name] } else { $null }
        if ($null -ne $value -and "$value" -cmatch '^[A-Za-z0-9_-]{1,128}$') {
            $links[$name] = ConvertTo-EvalEvidenceValue $value $PrivateValues
        }
    }
    if ($links.Count) { $selected.links = $links }
    return $selected
}

function Format-EvalMarkdownText([string]$Value) {
    return ($Value -replace '[\r\n]+',' ' -replace '\|','\|' -replace '<','&lt;' -replace '>','&gt;')
}

function Write-EvalReport {
    param([Parameter(Mandatory)]$Run, [object[]]$Cases = @(),
        [Collections.IDictionary]$Golden = @{ status = 'MISSING' },
        [Collections.IDictionary]$Cleanup = @{ verified = $false; retainedVolumes = @() },
        [string[]]$PrivateValues = @(), [string]$SetupReason = '')
    $null = Get-EvalVerdict -Cases $Cases
    $byId = @{}
    foreach ($case in $Cases) {
        $byId[$case.caseId] = ConvertTo-EvalCase $case $PrivateValues $Run.artifactPath
    }
    $rows = @(foreach ($id in $script:caseIds) {
        if ($byId.ContainsKey($id)) { $byId[$id] }
        else { [ordered]@{ caseId = $id; status = 'NOT RUN'; reason = 'Prerequisite or phase did not run.'; observations = @() } }
    })
    foreach ($row in $rows) {
        if (!$row.observations.Count) { continue }
        $relativeEvidence = Assert-EvalEvidencePath "evidence/$($row.caseId).json"
        $selectedEvidence = [ordered]@{ caseId = $row.caseId; status = $row.status
            links = $(if ($row['links']) { $row.links } else { [ordered]@{} })
            observations = @($row.observations) }
        $evidenceFile = Join-Path $Run.artifactPath $relativeEvidence
        if ((Get-Item -LiteralPath (Split-Path -Parent $evidenceFile) -Force).Attributes -band [IO.FileAttributes]::ReparsePoint) {
            throw 'A run-owned evidence directory must not be a reparse point.'
        }
        $existing = Get-Item -LiteralPath $evidenceFile -Force -ErrorAction SilentlyContinue
        if ($existing -and ($existing.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw 'An evidence artifact must not be a reparse point.'
        }
        $selectedEvidence | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath $evidenceFile -Encoding utf8
        foreach ($observation in $row.observations) {
            if (!$observation['evidencePath']) { $observation.evidencePath = $relativeEvidence }
        }
    }
    $gate = [string]$Golden.status
    $goldenPath = Join-Path $Run.artifactPath 'golden.md'
    $hasGolden = Test-Path -LiteralPath $goldenPath -PathType Leaf
    if ($gate -ceq 'PASS' -and !$hasGolden) { $gate = 'MISSING' }
    $result = Get-EvalVerdict -Cases $rows -Golden $gate -CleanupVerified ([bool]$Cleanup.verified)
    $images = [ordered]@{}
    foreach ($service in @('mysql','redis','backend','worker','frontend')) {
        if ($Run.imageIds[$service] -match '^sha256:[0-9a-f]{64}$') { $images[$service] = $Run.imageIds[$service] }
    }
    $goldenArtifact = [ordered]@{ status = $gate }
    if ($hasGolden) { $goldenArtifact.path = 'golden.md' }
    if ($Golden['jobId']) { $goldenArtifact.jobId = Protect-EvalText ([string]$Golden['jobId']) $PrivateValues }
    foreach ($field in @('reason','checks','datasetDigest','externalTokens','durationMs','advisoryWarnings')) {
        if ($null -ne $Golden[$field]) { $goldenArtifact[$field] = ConvertTo-EvalEvidenceValue $Golden[$field] $PrivateValues }
    }
    $report = [ordered]@{
        suiteId = 'deskverify-support-workflow-v1'
        runId = Protect-EvalText ([string]$Run.runId) $PrivateValues
        project = Protect-EvalText ([string]$Run.project) $PrivateValues
        startedUtc = $Run.startedUtc
        finishedUtc = [DateTimeOffset]::UtcNow.ToString('o')
        profile = Protect-EvalText ([string]$Run.profile) $PrivateValues
        sourceCommit = $Run.sourceCommit
        backendSource = $Run.backendSource
        sourceFingerprint = $Run.sourceFingerprint
        trackedDiffSha256 = $Run.trackedDiffSha256
        fixtureVersion = $Run.fixtureVersion
        fixtureDigest = $Run.fixtureDigest
        imageIds = $images
        status = $result.status
        exitCode = $result.exitCode
        counts = [ordered]@{ passed = $result.passed; failed = $result.failed; notRun = $result.notRun }
        golden = $goldenArtifact
        cleanup = [ordered]@{ verified = [bool]$Cleanup.verified; retainedVolumes = @($Cleanup.retainedVolumes |
            Where-Object { $_ -cmatch ('^' + [regex]::Escape($Run.project) + '_(?:mysql|redis|backend)-data$') }) }
        setupReason = Protect-EvalText $SetupReason $PrivateValues
        cases = $rows
    }
    $file = Join-Path $Run.artifactPath 'report.md'
    $json = Join-Path $Run.artifactPath 'results.json'
    $markdown = @(
        '# DeskVerify Support Workflow Evaluation'
        ''
        "Run: $($report.runId). Profile: $($report.profile). Synthetic local QA only."
        ''
        "**$($result.status)**: $($result.passed)/$($script:caseIds.Count) passed, $($result.failed) failed, $($result.notRun) not run."
        ''
        "Golden gate: $gate. Cleanup verified: $([bool]$Cleanup.verified)."
        ''
        if ($hasGolden) { '[Existing Golden report](golden.md) (separate evaluation).' }
        if ($report.setupReason) { "Setup: $(Format-EvalMarkdownText $report.setupReason)" }
        if ($report.cleanup.retainedVolumes.Count) { "Retained volumes: $($report.cleanup.retainedVolumes -join ', ')." }
        ''
        '| Case | Result | Reason |'
        '| --- | --- | --- |'
        foreach ($entry in $rows) {
            "| $($entry.caseId) | $($entry.status) | $(Format-EvalMarkdownText $entry.reason) |"
        }
        ''
        'The machine-readable results.json includes the selected browser, API and database observations.'
    )
    $report | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath $json -Encoding utf8
    $markdown | Set-Content -LiteralPath $file -Encoding utf8
    return [ordered]@{ status = $result.status; exitCode = $result.exitCode; path = $file }
}

Export-ModuleMember -Function Get-EvalCaseIds, Get-EvalVerdict, Assert-EvalEvidencePath, ConvertTo-EvalObservation, Write-EvalReport
