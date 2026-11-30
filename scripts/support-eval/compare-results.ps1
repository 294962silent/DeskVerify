#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory, Position = 0)][string]$First,
    [Parameter(Mandatory, Position = 1)][string]$Second
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
Import-Module (Join-Path $PSScriptRoot 'evidence.psm1') -Force

function Read-FullResult([string]$Path) {
    $file = (Resolve-Path -LiteralPath $Path).Path
    $directory = Split-Path -Parent $file
    if ([IO.Path]::GetFileName($file) -cne 'results.json') { throw 'Only evaluation results.json inputs are supported.' }
    try {
        $result = Get-Content -LiteralPath $file -Raw | ConvertFrom-Json -AsHashtable -Depth 32
    } catch {
        throw 'Could not read the evaluation results JSON.'
    }
    if ($result.suiteId -cne 'deskverify-support-workflow-v1' -or
        $result.runId -cnotmatch '^[0-9a-f]{16}$' -or
        $result.project -cne "deskverify-eval-$($result.runId)" -or
        $result.profile -cne 'no-external-key' -or $result.status -cne 'PASS' -or $result.exitCode -ne 0 -or
        $result.counts.passed -ne 14 -or $result.counts.failed -ne 0 -or $result.counts.notRun -ne 0 -or
        $result.golden.status -cne 'PASS' -or $result.golden.checks -ne 18 -or
        $result.golden.jobId -cnotmatch '^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$' -or
        $result.golden.externalTokens -ne 0 -or $result.cleanup.verified -ne $true -or
        $result.cleanup.retainedVolumes.Count -ne 3) {
        throw 'Both inputs must be complete 14-case PASS results with Golden and cleanup evidence.'
    }
    if ($result.golden.path -cne 'golden.md' -or
        !(Test-Path -LiteralPath (Join-Path $directory 'golden.md') -PathType Leaf)) {
        throw 'A Golden report is missing next to one of the results.'
    }
    foreach ($caseId in (Get-EvalCaseIds)) {
        if (!(Test-Path -LiteralPath (Join-Path $directory "evidence/$caseId.json") -PathType Leaf)) {
            throw "Evidence file for $caseId is missing next to one of the results."
        }
    }
    return $result
}

function Get-AssertionInventory($Result) {
    $cases = @($Result.cases | Sort-Object caseId)
    $expected = @(Get-EvalCaseIds | Sort-Object)
    if (($cases.caseId -join ',') -cne ($expected -join ',')) { throw 'Missing or duplicate case IDs.' }
    foreach ($case in $cases) {
        if ($case.status -cne 'PASS' -or !$case.observations.Count) { throw "Case $($case.caseId) lacks scored observations." }
        "$($case.caseId)|$($case.status)"
        $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
        foreach ($observation in ($case.observations | Sort-Object source, assertion)) {
            $key = "$($observation.source)|$($observation.assertion)"
            if ($observation.caseId -cne $case.caseId -or
                $observation.matches -isnot [bool] -or !$observation.matches -or !$seen.Add($key)) {
                throw "Case $($case.caseId) has invalid, unsuccessful, or duplicate assertions."
            }
            "$($case.caseId)|$key|$($observation.matches)"
        }
    }
}

function Get-ImagePayload($Id) {
    $docker = (Get-Command docker.exe -CommandType Application | Select-Object -First 1).Source
    $raw = & $docker --host 'npipe:////./pipe/dockerDesktopLinuxEngine' image inspect --format '{{json .}}' $Id 2>$null
    if ($LASTEXITCODE -ne 0 -or !$raw) { throw 'Both application images must still be available to compare rebuilt payloads.' }
    try { $image = $raw | ConvertFrom-Json -AsHashtable }
    catch { throw 'Invalid application image metadata.' }
    if ($image.Id -cne $Id -or !$image.RootFS.Layers.Count) { throw 'Invalid application image metadata.' }
    $labels = $image.Config['Labels']
    if ($labels -and $labels['com.docker.compose.project'] -cmatch '^deskverify-eval-[0-9a-f]{16}$') {
        $null = $labels.Remove('com.docker.compose.project')
    }
    return (ConvertTo-Json -InputObject ([ordered]@{
        os = $image.Os; architecture = $image.Architecture; variant = $image['Variant']
        layers = $image.RootFS.Layers; config = $image.Config
    }) -Depth 20 -Compress)
}

$left = Read-FullResult $First
$right = Read-FullResult $Second
if ($left.runId -ceq $right.runId -or $left.golden.jobId -ceq $right.golden.jobId) {
    throw 'Use results from two independent runs and Golden jobs.'
}
foreach ($field in @('sourceCommit','sourceFingerprint','trackedDiffSha256','fixtureVersion','fixtureDigest')) {
    if (!$left[$field] -or $left[$field] -cne $right[$field]) { throw "Run inputs differ: $field." }
}
foreach ($service in @('mysql','redis','backend','worker','frontend')) {
    $leftImage = $left.imageIds[$service]
    $rightImage = $right.imageIds[$service]
    if ($leftImage -cnotmatch '^sha256:[0-9a-f]{64}$' -or $rightImage -cnotmatch '^sha256:[0-9a-f]{64}$') {
        throw "Missing or invalid image identity: $service."
    }
    if ($leftImage -cne $rightImage -and
        ($service -cin @('mysql','redis') -or (Get-ImagePayload $leftImage) -cne (Get-ImagePayload $rightImage))) {
        throw "Image content differs: $service."
    }
}
if ($left.golden.datasetDigest -cnotmatch '^[0-9a-f]{64}$' -or
    $left.golden.datasetDigest -cne $right.golden.datasetDigest) {
    throw 'Golden dataset identities differ.'
}
$leftInventory = @(Get-AssertionInventory $left)
$rightInventory = @(Get-AssertionInventory $right)
if (($leftInventory -join "`n") -cne ($rightInventory -join "`n")) { throw 'Case assertion inventories differ.' }

[pscustomobject]@{
    firstRun = $left.runId
    secondRun = $right.runId
    matchingCases = 14
    matchingAssertions = $leftInventory.Count - 14
    goldenChecks = $left.golden.checks
    firstGoldenAdvisoryWarnings = $left.golden.advisoryWarnings
    secondGoldenAdvisoryWarnings = $right.golden.advisoryWarnings
}
