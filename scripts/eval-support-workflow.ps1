#requires -Version 7.0
[CmdletBinding()]
param(
    [switch]$RenderOnly,
    [switch]$HealthyOnly,
    [switch]$CitationControl,
    [string]$BackendImageId = '',
    [ValidateRange(1, 600)][int]$ServiceTimeoutSeconds = 120
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

Import-Module (Join-Path $PSScriptRoot 'support-eval/runtime.psm1') -DisableNameChecking -Force
Import-Module (Join-Path $PSScriptRoot 'support-eval/evidence.psm1') -DisableNameChecking -Force
Import-Module (Join-Path $PSScriptRoot 'support-eval/fixtures.psm1') -DisableNameChecking -Force
Import-Module (Join-Path $PSScriptRoot 'support-eval/faults.psm1') -DisableNameChecking -Force

$run = New-EvalRun
if ($CitationControl) { $run.profile = 'citation-control' }
$cases = @()
$golden = @{ status = 'MISSING' }
$cleanup = @{ verified = $false; retainedVolumes = @() }
$setupReason = ''
$step = 'runtime initialization'
$privateValues = @()
try {
    if (($CitationControl -and (!$BackendImageId -or $HealthyOnly -or $RenderOnly)) -or
        ($BackendImageId -and ($RenderOnly -or $BackendImageId -cnotmatch '^sha256:[0-9a-f]{64}$'))) {
        throw 'Select an immutable sha256 backend image ID; citation control requires one and cannot be combined with another mode.'
    }
    $step = 'fixture digest preflight'
    $definition = Import-EvalFixture
    $run.fixtureVersion = $definition.data.fixtureVersion
    $run.fixtureDigest = $definition.digest
    $step = 'runtime initialization'
    Write-Host "Preparing isolated local evaluation $($run.runId)."
    Initialize-EvalRuntime -Run $run -RenderOnly:$RenderOnly -BackendImageId $BackendImageId
    if ($RenderOnly) {
        $setupReason = 'Render-only preflight; no containers were started or cases scored.'
    } else {
        $step = 'service readiness'
        $null = Set-EvalPhase -Run $run -Name healthy -TimeoutSeconds $ServiceTimeoutSeconds
        $step = 'fixture provisioning and identity checks'
        $fixture = Initialize-EvalFixtures -Run $run
        $privateValues = @($fixture.credentialFiles.Values | ForEach-Object { [IO.File]::ReadAllText($_).Trim() })
        $step = 'healthy browser and Golden scoring'
        $phase = if ($CitationControl) { 'citation-control' } else { 'healthy' }
        $beforeReplay = if (!$CitationControl) { Get-EvalReplayCounts -Run $run -TenantId acme } else { $null }
        $observed = Invoke-EvalBrowser -Run $run -Phase $phase -ManifestPath $fixture.manifestPath
        $cases = @($observed.cases)
        $golden = $observed.golden
        if ($golden['markdown']) {
            [IO.File]::WriteAllText((Join-Path $run.artifactPath 'golden.md'), $golden.markdown)
        }
        $setupReason = [string]$observed['reason']
        if ($CitationControl -and !$setupReason) { $setupReason = 'Citation-only control; does not constitute a full workflow run.' }
        $replay = $observed['replayProbe']
        if ($replay) {
            $step = 'persisted idempotency probe'
            $counts = $null
            if ($replay['firstTicketId'] -cmatch '^ticket-[a-f0-9-]{36}$') {
                $counts = Get-EvalReplayCounts -Run $run -TicketId $replay.firstTicketId -TenantId acme
            }
            if (!$beforeReplay -or $beforeReplay.ticketCount -ne 0 -or $beforeReplay.createdEventCount -ne 0) {
                throw 'Unexpected ticket history before the synthetic idempotency replay.'
            }
            $checks = @(
                @{ assertion = 'initial_create'; expected = 201; observed = $replay.firstStatus; matches = $replay.firstStatus -eq 201 }
                @{ assertion = 'identical_replay_returns_original_id'; expected = $replay['firstTicketId']; observed = $replay['replayTicketId'];
                    matches = $replay.replayStatus -eq 200 -and [bool]$replay['firstTicketId'] -and $replay['firstTicketId'] -ceq $replay['replayTicketId'] }
                @{ assertion = 'changed_replay_conflicts'; expected = 409; observed = $replay.modifiedStatus; matches = $replay.modifiedStatus -eq 409 }
                @{ assertion = 'one_persisted_ticket'; expected = 1; observed = $(if ($counts) { $counts.ticketCount - $beforeReplay.ticketCount });
                    matches = $null -ne $counts -and ($counts.ticketCount - $beforeReplay.ticketCount) -eq 1 -and $counts.scopedTicketCount -eq 1; source = 'database' }
                @{ assertion = 'one_ticket_created_event'; expected = 1; observed = $(if ($counts) { $counts.createdEventCount - $beforeReplay.createdEventCount });
                    matches = $null -ne $counts -and ($counts.createdEventCount - $beforeReplay.createdEventCount) -eq 1; source = 'database' }
            )
            foreach ($check in $checks) {
                $check.caseId = 'DV-06'
                if (!$check['source']) { $check.source = 'api' }
            }
            $replayVerdict = if (@($checks | Where-Object { !$_.matches }).Count) { 'FAIL' } else { 'PASS' }
            $cases += @{ caseId = 'DV-06'; status = $replayVerdict; observations = $checks; links = @{ ticketId = $replay['firstTicketId'] } }
        }
        if (!$RenderOnly -and !$CitationControl -and !$HealthyOnly) {
            foreach ($fault in @(
                @{ id = 'DV-05'; name = 'verifier rejection'; invoke = { Invoke-EvalVerifierCase $run $fixture } }
                @{ id = 'DV-08a'; name = 'vector degradation and recovery'; invoke = { Invoke-EvalVectorFault $run $fixture } }
                @{ id = 'DV-08b'; name = 'worker interruption and Inbox recovery'; invoke = { Invoke-EvalWorkerFault $run $fixture } }
            )) {
                $step = $fault.name
                Write-Host "Running $step."
                try {
                    $cases += & $fault.invoke
                } catch {
                    $cases += @{ caseId = $fault.id; status = 'NOT RUN'; observations = @();
                        reason = 'Fault setup, observation, or restoration was unavailable.' }
                    if ($run.phase -cne 'healthy' -or $run.activeOverride -or $run.stubContainerId) {
                        throw 'The previous fault phase did not restore its healthy precondition.'
                    }
                }
            }
        }
    }
} catch {
    $setupReason = "Evaluation blocked during $step. Raw command and response output was withheld."
} finally {
    try {
        $cleanup = Stop-EvalRun -Run $run
    } catch {
        $cleanup = @{ verified = $false; retainedVolumes = @() }
        $setupReason = "$setupReason Cleanup ownership or status could not be verified."
    }
    $result = Write-EvalReport -Run $run -Cases $cases -Golden $golden -Cleanup $cleanup -SetupReason $setupReason -PrivateValues $privateValues
    Write-Host "$($result.status): $($result.path)"
}
exit $result.exitCode
