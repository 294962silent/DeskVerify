#requires -Version 7.0
[CmdletBinding()]
param([switch]$SkipFixtures)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

Import-Module (Join-Path $PSScriptRoot 'support-eval/runtime.psm1') -Force
Import-Module (Join-Path $PSScriptRoot 'support-eval/evidence.psm1') -Force

$script:assertions = 0
function Assert-Equal($Expected, $Actual, [string]$Label) {
    if ($Expected -cne $Actual) {
        throw "$Label (expected '$Expected', observed '$Actual')."
    }
    $script:assertions++
}

function Assert-Rejected([scriptblock]$Action, [string]$MessagePattern, [string]$Description) {
    try {
        $null = & $Action
    } catch {
        if ($_.Exception.Message -notmatch $MessagePattern) {
            throw "$Description failed for the wrong reason."
        }
        $script:assertions++
        return
    }
    throw "$Description unexpectedly succeeded."
}

Assert-Equal 'http://127.0.0.1:55173' (Assert-EvalLoopbackOrigin 'http://127.0.0.1:55173') 'literal IPv4 loopback'
Assert-Rejected { Assert-EvalLoopbackOrigin 'http://192.168.1.10:55173' } 'loopback' 'LAN origin'
Assert-Rejected { Assert-EvalLoopbackOrigin 'http://127.0.0.1:55173@192.168.1.10:80' } 'loopback' 'origin userinfo'
Assert-Rejected { Assert-EvalLoopbackOrigin 'http://localhost:55173' } 'loopback' 'origin alias'

$project = 'deskverify-eval-abcdef0123456789'
$label = 'abcdef0123456789'
Assert-EvalNewResources -Project $project -RunId $label -ContainerNames @() -VolumeNames @() -NetworkNames @()
Assert-Rejected { Assert-EvalNewResources -Project 'deskverify' -RunId $label } 'project' 'normal demo project'
Assert-Rejected {
    Assert-EvalNewResources -Project $project -RunId $label -ContainerNames @("${project}-backend-1")
} 'collision' 'existing project container'
Assert-Rejected {
    Assert-EvalNewResources -Project $project -RunId $label -VolumeNames @("${project}_backend-data")
} 'collision' 'existing durable volume'
Assert-Rejected {
    Assert-EvalNewResources -Project $project -RunId $label -NetworkNames @("${project}_deskverify")
} 'collision' 'existing network'
Assert-EvalNewResources -Project $project -RunId $label -ContainerNames @('deskverify-backend') `
    -VolumeNames @('deskverify_backend-data') -NetworkNames @('deskverify-network')

$base = Join-Path ([IO.Path]::GetTempPath()) "deskverify-contract-$([guid]::NewGuid().ToString('N'))"
$owned = Join-Path $base 'private'
$userEnv = Join-Path $base '.env'
Assert-Equal (Join-Path $owned 'compose.env') `
    (Assert-EvalPrivateEnvPath -PrivatePath $owned -EnvFile (Join-Path $owned 'compose.env')) 'private env path'
Assert-Rejected { Assert-EvalPrivateEnvPath -PrivatePath $owned -EnvFile $userEnv } 'private' 'checkout env'

$allPass = @('DV-01a', 'DV-01b' | ForEach-Object { @{ caseId = $_; status = 'PASS' } })
$oneFail = @($allPass[0], @{ caseId = 'DV-01b'; status = 'FAIL' })
$oneNotRun = @($allPass[0], @{ caseId = 'DV-01b'; status = 'NOT RUN' })
$testIds = [string[]]@('DV-01a', 'DV-01b')
Assert-Equal 'PASS'       (Get-EvalVerdict -Cases $allPass -Golden 'PASS' -CleanupVerified $true -ExpectedCaseIds $testIds).status 'all passed'
Assert-Equal 'FAIL'       (Get-EvalVerdict -Cases $oneFail -Golden 'PASS' -CleanupVerified $true -ExpectedCaseIds $testIds).status 'case fail'
Assert-Equal 'INCOMPLETE' (Get-EvalVerdict -Cases $oneNotRun -Golden 'PASS' -CleanupVerified $true -ExpectedCaseIds $testIds).status 'not run'
Assert-Equal 1            (Get-EvalVerdict -Cases $allPass -Golden 'FAIL' -CleanupVerified $false -ExpectedCaseIds $testIds).exitCode 'fail priority'
Assert-Equal 2            (Get-EvalVerdict -Cases $allPass -Golden 'MISSING' -CleanupVerified $true -ExpectedCaseIds $testIds).exitCode 'no Golden'
Assert-Equal 2            (Get-EvalVerdict -Cases $allPass -Golden 'PASS' -CleanupVerified $false -ExpectedCaseIds $testIds).exitCode 'cleanup unverified'
Assert-Equal 12           (Get-EvalVerdict -Cases $allPass -Golden 'PASS' -CleanupVerified $true).notRun 'default full run requires all rows'
Assert-Rejected { Get-EvalVerdict -Cases @($allPass[0], $allPass[0]) } 'duplicate' 'duplicate row'

$observation = @{
    caseId = 'DV-01a'; source = 'browser'; assertion = 'policy minutes'; expected = 19; observed = 19
    matches = $true; evidencePath = 'evidence/policy.json'; untrusted = @{ authorization = 'synthetic-private-value' }
}
$selected = ConvertTo-EvalObservation $observation
Assert-Equal $false $selected.Contains('untrusted') 'ignore raw fields'
Assert-Equal 19 $selected.observed 'keep selected factual value'
Assert-Rejected {
    ConvertTo-EvalObservation $observation -PrivateValues @('policy minutes')
} 'private' 'explicit private value rejected'
Assert-Rejected {
    ConvertTo-EvalObservation ($observation.Clone() | ForEach-Object {
        $_.observed = 'Bearer synthetic-test-token'
        $_
    })
} 'private' 'authorization rejected'
Assert-Rejected {
    ConvertTo-EvalObservation ($observation.Clone() | ForEach-Object {
        $_.evidencePath = '../private/compose.env'
        $_
    })
} 'relative' 'evidence path cannot escape'

if (!$SkipFixtures) {
    $fixtureDir = Join-Path $PSScriptRoot 'support-eval'
    Import-Module (Join-Path $fixtureDir 'fixtures.psm1') -Force
    $fixture = Import-EvalFixture -Path (Join-Path $fixtureDir 'fixtures.json')
    Assert-Equal 14 $fixture.data.cases.Count 'fixture case count'
    Assert-Equal 14 @($fixture.data.cases.id | Sort-Object -Unique).Count 'fixture ID uniqueness'
    Assert-Equal 19 $fixture.data.policy.v1Minutes 'fixture v1 minutes'
    Assert-Equal 53 $fixture.data.policy.v2Minutes 'fixture v2 minutes'
    Assert-Equal 'rag-support-golden-v1' $fixture.data.goldenDatasetVersion 'existing Golden version'
    Assert-Equal 'CUSTOMER' $fixture.data.roles.acmeCustomer.role 'Acme customer'
    Assert-Equal 'SUPPORT_AGENT' $fixture.data.roles.acmeOperator.role 'Acme operator'
    Assert-Equal 'TENANT_ADMIN' $fixture.data.roles.acmeAdmin.role 'Acme administrator'
    Assert-Equal 'CUSTOMER' $fixture.data.roles.globexCustomer.role 'Globex customer'
    Assert-Equal 'TENANT_ADMIN' $fixture.data.roles.globexAdmin.role 'Globex administrator'
    Assert-Equal 'customer-001' $fixture.data.commerce.acme.customerId 'Acme authorized customer'
    Assert-Equal 'acme-order-001,acme-order-002' ($fixture.data.commerce.acme.orders.id -join ',') 'exact Acme orders'
    Assert-Equal 'PAID,PAID' ($fixture.data.commerce.acme.orders.status -join ',') 'exact Acme order statuses'
    Assert-Equal 'acme-sub-001' $fixture.data.commerce.acme.subscription.id 'exact Acme subscription'
    Assert-Equal 'ACTIVE' $fixture.data.commerce.acme.subscription.status 'exact Acme subscription status'
    Assert-Equal 'GLOBEX-001' $fixture.data.commerce.globex.marker 'Globex foreign marker'
    $expected502 = [regex]::Unescape('\u6211\u7684\u5ba2\u6237\u7aef\u51fa\u73b0 HTTP 502 \u62a5\u9519\uff0c\u8981\u600e\u4e48\u6392\u67e5\uff1f')
    $expectedBlackScreen = [regex]::Unescape('\u5ba2\u6237\u7aef\u542f\u52a8\u540e\u9ed1\u5c4f\u5e76\u5d29\u6e83\uff0c\u600e\u4e48\u6392\u67e5\uff1f')
    Assert-Equal $expected502 $fixture.data.prompts.http502 'pinned 502 wording'
    Assert-Equal $expectedBlackScreen $fixture.data.prompts.blackScreen 'pinned black-screen wording'
    Assert-Rejected {
        Import-EvalFixture -Path (Join-Path $fixtureDir 'fixtures.json') -ExpectedDigest ('0' * 64)
    } 'digest' 'fixture digest mismatch'
    $fixture.data.cases[1].id = $fixture.data.cases[0].id
    Assert-Rejected { Assert-EvalFixtureData -Data $fixture.data } 'duplicate' 'duplicate fixture row'
}

Import-Module (Join-Path $PSScriptRoot 'support-eval/faults.psm1') -Force
Assert-Equal 'NOT RUN' (Get-EvalWorkerVerdict @{}).status 'missing worker observations do not pass'
$workerProof = @{
    originalId = 'worker-original'; replacementId = 'worker-replacement'; originalExitCode = 137
    claimed = $true; beforeExpiry = $true; initialAttempts = 1; finalAttempts = 2; beforeReceiptCount = 0
    originalLeaseEpoch = 100.250; publishedEpoch = 100.375; receiptCount = 1; stableReceiptCount = 1
    backendUnchanged = $true; backendHealthy = $true; replacementDeliveryLogged = $true
}
Assert-Equal 'PASS' (Get-EvalWorkerVerdict $workerProof).status 'a fenced worker recovery is scorable'
$early = $workerProof.Clone()
$early.publishedEpoch = 100.100
Assert-Equal 'FAIL' (Get-EvalWorkerVerdict $early).status 'publication before old lease deadline fails'
$duplicate = $workerProof.Clone()
$duplicate.stableReceiptCount = 2
Assert-Equal 'FAIL' (Get-EvalWorkerVerdict $duplicate).status 'duplicate receipt fails'
$phaseActions = [Collections.Generic.List[string]]::new()
Assert-Rejected {
    Invoke-EvalRestoreGuard -Start { $phaseActions.Add('provider') } `
        -Probe { throw 'synthetic probe failure' } -Restore { $phaseActions.Add('healthy') }
} 'synthetic' 'fault probe exception is surfaced'
Assert-Equal 'provider,healthy' ($phaseActions -join ',') 'provider restoration runs in finally'

$null = [IO.Directory]::CreateDirectory($base)
$null = [IO.Directory]::CreateDirectory((Join-Path $base 'evidence'))
$testRun = @{ runId = 'abcdef0123456789'; project = $project; artifactPath = $base; imageIds = @{}
    startedUtc = '2026-11-24T00:00:00Z'; profile = 'no-external-key'; sourceCommit = 'a' * 40
    backendSource = 'snapshot-build'; sourceFingerprint = 'a' * 64; trackedDiffSha256 = 'b' * 64
    fixtureVersion = 'self-test'; fixtureDigest = 'c' * 64 }
$measures = @(Get-EvalCaseIds | ForEach-Object { $id = $_; @{
    caseId = $id; status = 'PASS'; links = @{ requestId = 'test-request'; privateToken = 'not-saved' }
    observations = @(@{ caseId = $id; source = 'browser'; assertion = 'synthetic observation'; expected = 1; observed = 1; matches = $true })
} })
try {
    $missing = Write-EvalReport -Run $testRun -Cases $measures -Golden @{ status = 'PASS' } -Cleanup @{ verified = $true; retainedVolumes = @() }
    Assert-Equal 2 $missing.exitCode 'missing Golden export cannot pass full report'
    [IO.File]::WriteAllText((Join-Path $base 'golden.md'), '# Synthetic Golden export')
    $filled = Write-EvalReport -Run $testRun -Cases $measures -Golden @{ status = 'PASS' } -Cleanup @{
        verified = $true; retainedVolumes = @("${project}_backend-data")
    }
    Assert-Equal 0 $filled.exitCode 'full passing report'
    $reported = ConvertFrom-Json -AsHashtable ([IO.File]::ReadAllText((Join-Path $base 'results.json')))
    Assert-Equal 14 $reported.cases.Count 'reports every row'
    Assert-Equal 'test-request' $reported.cases[0].links.requestId 'linked safe request ID'
    Assert-Equal $false $reported.cases[0].links.Contains('privateToken') 'arbitrary link fields excluded'
    Assert-Equal "${project}_backend-data" $reported.cleanup.retainedVolumes[0] 'retained volume evidence'
    $caseArtifact = $reported.cases[0].observations[0]['evidencePath']
    Assert-Equal 'evidence/DV-01a.json' $caseArtifact 'portable physical case artifact'
    Assert-Equal $true (Test-Path -LiteralPath (Join-Path $base $caseArtifact) -PathType Leaf) 'case evidence exists'
} finally {
    $verifiedBase = [IO.Path]::GetFullPath($base)
    $verifiedTemp = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())
    if ($verifiedBase.StartsWith($verifiedTemp, [StringComparison]::OrdinalIgnoreCase) -and
        [IO.Path]::GetFileName($verifiedBase) -cmatch '^deskverify-contract-[a-f0-9]{32}$') {
        Remove-Item -LiteralPath $verifiedBase -Recurse -Force
    }
}

Write-Output "Support workflow offline contracts passed: $script:assertions assertions."
