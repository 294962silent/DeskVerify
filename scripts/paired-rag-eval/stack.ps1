#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-f0-9]{16}$')][string]$RunId,
    [Parameter(Mandatory)][ValidateRange(1024,65535)][int]$RelayPort
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$artifact = Join-Path $root ".deskverify/paired-rag/$RunId"
Import-Module (Join-Path $root 'scripts/support-eval/runtime.psm1') -DisableNameChecking
Import-Module (Join-Path $root 'scripts/support-eval/fixtures.psm1') -DisableNameChecking

function Notify($Value) {
    [Console]::Out.WriteLine(($Value | ConvertTo-Json -Compress -Depth 12))
    [Console]::Out.Flush()
}
$run = $null
$stubReady = $false
$stage = 'private_relay_configuration'
try {
    if (!(Test-Path -LiteralPath $artifact -PathType Container) -or
        ((Get-Item -LiteralPath $artifact -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'The paired evaluation artifact directory must already exist.'
    }
    $capability = [Console]::ReadLine()
    if ($capability -cnotmatch '^[a-f0-9]{64}$') { throw 'A run-only relay capability is required.' }
    $stage = 'isolated_stack_build'
    $run = New-EvalRun -RootPath $root
    Notify @{ event = 'stage'; stage = $stage; stackId = $run.runId }
    Initialize-EvalRuntime -Run $run
    $stage = 'isolated_stack_readiness'
    Notify @{ event = 'stage'; stage = $stage; stackId = $run.runId }
    $null = Set-EvalPhase -Run $run -Name healthy
    $stage = 'synthetic_identities_and_controls'
    $fixtures = Initialize-EvalFixtures -Run $run
    $stage = 'relay_sidecar'
    $privateDirectory = Join-Path $run.privatePath 'provider-fixture'
    $null = [IO.Directory]::CreateDirectory($privateDirectory)
    $sidecar = Join-Path $PSScriptRoot 'sidecar.mjs'
    [IO.File]::Copy($sidecar, (Join-Path $privateDirectory 'model-fixture.mjs'), $false)
    $configPath = Join-Path $privateDirectory 'prompts.json'
    [IO.File]::WriteAllText($configPath, (ConvertTo-Json -Compress @{ port = $RelayPort; capability = $capability }))
    Start-EvalFixtureContainer -Run $run
    $stubReady = $true
    $stage = 'relay_no_network_probe'
    $id = Assert-EvalFixtureContainer -Run $run
    $probe = @'
const {port,capability}=JSON.parse(require("fs").readFileSync("/prompts.json"));
fetch(`http://host.docker.internal:${port}/probe`,{method:"POST",headers:{"X-Paired-Relay":capability},signal:AbortSignal.timeout(4000)})
.then(r=>process.exit(r.status===204?0:2)).catch(()=>process.exit(3));
'@
    $ready = $false
    for ($attempt = 0; $attempt -lt 4 -and !$ready; $attempt++) {
        $result = Invoke-EvalDocker -Run $run -Arguments @('exec',$id,'node','-e',$probe) -TimeoutSeconds 6 -AllowFailure
        $ready = $result.exitCode -eq 0
        if (!$ready) { Start-Sleep -Milliseconds 250 }
    }
    if (!$ready) { throw 'Docker Desktop could not reach the private Windows loopback relay.' }
    $stage = 'normal_chat_provider_wiring'
    $null = Set-EvalPhase -Run $run -Name verifier
    Notify @{ event = 'ready'; manifestPath = $fixtures.manifestPath; origins = $run.origins;
        project = $run.project; stackId = $run.runId; imageIds = $run.imageIds;
        sourceCommit = $run.sourceCommit; sourceFingerprint = $run.sourceFingerprint;
        trackedDiffSha256 = $run.trackedDiffSha256; bootstrapFixtureDigest = $run.fixtureDigest }
    $null = [Console]::ReadLine()
} catch {
    Notify @{ event = 'error'; stage = $stage; type = $_.Exception.GetType().Name; line = $_.InvocationInfo.ScriptLineNumber }
} finally {
    $clean = @{ verified = $false; retainedVolumes = @() }
    if ($run) {
        try { $clean = Stop-EvalRun -Run $run } catch {}
    }
    Notify @{ event = 'cleanup'; verified = $clean.verified; retainedVolumes = $clean.retainedVolumes;
        stubRun = $stubReady }
}
