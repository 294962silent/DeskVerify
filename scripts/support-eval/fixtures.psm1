Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$script:fixtureDigest = 'e0cfa1d69bf359cd630fb00db5e26fb1a3bbf5eff6e6e9f392d74a682be95d44'
$script:fixtureDir = $PSScriptRoot
Import-Module (Join-Path $script:fixtureDir 'runtime.psm1') -DisableNameChecking
Import-Module (Join-Path $script:fixtureDir 'evidence.psm1') -DisableNameChecking

function Assert-EvalFixtureData {
    param([Parameter(Mandatory)][Collections.IDictionary]$Data)
    if ($Data.suiteId -cne 'deskverify-support-workflow-v1' -or $Data.fixtureVersion -cne 'deskverify-support-fixtures-v1' -or
        $Data.goldenDatasetVersion -cne 'rag-support-golden-v1') { throw 'Unexpected evaluation fixture version.' }
    $expected = @(Get-EvalCaseIds)
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($row in $Data.cases) {
        if (!$seen.Add([string]$row.id)) { throw 'Duplicate fixture case ID.' }
        if ($row.id -cnotin $expected -or $row.phase -cnotin @('healthy','verifier','vector-fault','worker-fault') -or
            ($row['promptId'] -and !$Data.prompts[$row.promptId])) { throw 'Invalid fixture case or prompt.' }
    }
    if ($seen.Count -ne $expected.Count) { throw 'Fixture case coverage is incomplete.' }
    if ($Data.policy.v1Minutes -ne 19 -or $Data.policy.v2Minutes -ne 53 -or
        !$Data.policy.v1Body.Contains('19') -or !$Data.policy.v2Body.Contains('53') -or
        !$Data.policy.marker -or !$Data.policy.distractorTitle -or !$Data.policy.distractorBody -or
        !$Data.policy.globexControlTitle -or !$Data.policy.globexControlMarker -or
        !$Data.policy.globexControlBody.Contains($Data.policy.globexControlMarker)) { throw 'Invalid versioned policy fixture.' }
    $roleContracts = [ordered]@{
        acmeCustomer = @('acme','CUSTOMER','customer-001'); acmeOperator = @('acme','SUPPORT_AGENT')
        acmeAdmin = @('acme','TENANT_ADMIN'); globexCustomer = @('globex','CUSTOMER','customer-001')
        globexAdmin = @('globex','TENANT_ADMIN')
    }
    if ($Data.roles.Count -ne $roleContracts.Count) { throw 'Unexpected number of synthetic identities.' }
    foreach ($alias in $roleContracts.Keys) {
        $identity = $Data.roles[$alias]
        $role = $roleContracts[$alias]
        if (!$identity -or $identity.tenantId -cne $role[0] -or $identity.role -cne $role[1] -or
            ($role.Length -eq 3 -and $identity.customerId -cne $role[2]) -or
            ($role.Length -eq 2 -and $identity['customerId'])) { throw 'Unexpected fixture tenant or role.' }
    }
    foreach ($tenant in @('acme','globex')) {
        $expectedCommerce = $Data.commerce[$tenant]
        if (!$expectedCommerce -or $expectedCommerce.customerId -cne 'customer-001' -or !$expectedCommerce.marker -or
            $expectedCommerce.orders.Count -ne 2 -or @($expectedCommerce.orders.id | Sort-Object -Unique).Count -ne 2 -or
            @($expectedCommerce.orders | Where-Object { $_.id -cnotmatch "^${tenant}-order-[0-9]+$" -or !$_.status }).Count -or
            $expectedCommerce.subscription.id -cnotmatch "^${tenant}-sub-[0-9]+$" -or
            !$expectedCommerce.subscription.status -or !$expectedCommerce.subscription.planId -or
            !$expectedCommerce.subscription.planName -or !$expectedCommerce.subscription.periodEnd) {
            throw 'Incomplete commerce fixture contract.'
        }
    }
    if ($Data.commerce.acme.marker -ceq $Data.commerce.globex.marker) { throw 'Tenant markers must differ.' }
}

function Import-EvalFixture {
    param([string]$Path = (Join-Path $script:fixtureDir 'fixtures.json'), [string]$ExpectedDigest = $script:fixtureDigest)
    $bytes = [IO.File]::ReadAllBytes($Path)
    $digest = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant()
    if ($digest -cne $ExpectedDigest) { throw 'Evaluation fixture digest mismatch.' }
    $data = ConvertFrom-Json -InputObject ([Text.Encoding]::UTF8.GetString($bytes)) -AsHashtable -DateKind String
    Assert-EvalFixtureData $data
    return [ordered]@{ digest = $digest; data = $data }
}

function Invoke-FixtureDb($Run, [string]$ContainerId, [string]$Sql) {
    if ($ContainerId -cnotmatch '^[0-9a-f]{64}$') { throw 'No verified fixture MySQL container.' }
    $command = 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --batch --skip-column-names --raw -uroot "$MYSQL_DATABASE"'
    $result = Invoke-EvalDocker $Run @('exec','-i',$ContainerId,'sh','-c',$command) -InputText ($Sql + "`n")
    @($result.output -split '\r?\n' | Where-Object { $_ })
}

function Read-FixtureResponse($Response, [int]$Status, [string]$Purpose) {
    if ($Response.status -ne $Status) { throw "$Purpose failed HTTP contract: $($Response.status), expected $Status." }
    try { return ,(ConvertFrom-Json -InputObject $Response.content -AsHashtable -NoEnumerate -DateKind String) }
    catch { throw "$Purpose did not return the expected JSON." }
}

function Assert-FixtureCommerce($Expected, $Actual) {
    if (!$Actual.account -or !$Actual.current_subscription -or !$Actual.current_plan -or
        $Actual.account.customer_id -cne $Expected.customerId -or $Actual.account.external_ref -cne $Expected.marker -or
        $Actual.current_subscription.subscription_id -cne $Expected.subscription.id -or
        $Actual.current_subscription.status -cne $Expected.subscription.status -or
        $Actual.current_subscription.plan_id -cne $Expected.subscription.planId -or
        $Actual.current_subscription.current_period_end -cne $Expected.subscription.periodEnd -or
        $Actual.current_plan.plan_id -cne $Expected.subscription.planId -or
        $Actual.current_plan.display_name -cne $Expected.subscription.planName -or
        @($Actual.orders).Count -ne $Expected.orders.Count) { throw 'Own-tenant commerce fixture does not match.' }
    foreach ($order in $Expected.orders) {
        $matching = @($Actual.orders | Where-Object { $_.order_id -ceq $order.id -and $_.status -ceq $order.status })
        if ($matching.Count -ne 1) { throw 'Own-tenant order fixture does not match.' }
    }
}

function New-FixtureDocument($Run, [string]$Token, [string]$Title, [string]$Content, [switch]$Publish) {
    $origin = $Run.origins.backend
    $create = Invoke-EvalHttp -Origin $origin -Path '/api/v1/knowledge-documents' -Method POST -Token $Token `
        -Body @{ title = $Title; content = $Content; visibility = 'TENANT' } -TimeoutSeconds 30
    $document = Read-FixtureResponse $create 201 'Synthetic document creation'
    if ($document.document_id -cnotmatch '^doc-[a-f0-9-]{36}$' -or $document.version.version_number -ne 1 -or
        $document.version.status -cne 'DRAFT' -or $document.version.chunk_count -lt 1) {
        throw 'Expected independently indexed draft version 1.'
    }
    $status = $document.version.status
    if ($Publish) {
        $publishResponse = Invoke-EvalHttp -Origin $origin -Path "/api/v1/knowledge-documents/$($document.document_id)/publish" `
            -Method POST -Token $Token -Body @{ version_number = 1 } -TimeoutSeconds 30
        $published = Read-FixtureResponse $publishResponse 200 'Synthetic document publication'
        if ($published.status -cne 'PUBLISHED' -or $published.version_number -ne 1) { throw 'Document version was not published.' }
        $status = $published.status
    }
    $versionsResponse = Invoke-EvalHttp -Origin $origin -Path "/api/v1/knowledge-documents/$($document.document_id)/versions" -Token $Token
    $versions = Read-FixtureResponse $versionsResponse 200 'Own-tenant document version read'
    if ($versions.Count -ne 1 -or $versions[0].version_number -ne 1 -or $versions[0].status -cne $status -or
        $versions[0].source_checksum -cne $document.version.source_checksum) { throw 'Document version read did not confirm the created fixture.' }
    return [ordered]@{ documentId = $document.document_id; versionNumber = 1; status = $status;
        chunkCount = $document.version.chunk_count; checksum = $document.version.source_checksum }
}

function Initialize-EvalFixtures {
    param([Parameter(Mandatory)]$Run)
    $fixture = Import-EvalFixture
    $data = $fixture.data
    $Run.fixtureVersion = $data.fixtureVersion
    $Run.fixtureDigest = $fixture.digest
    if ($Run.phase -cne 'healthy' -or !$Run.mutationAttempted -or $Run.runId -cnotmatch '^[0-9a-f]{16}$') {
        throw 'Fixture provisioning requires a new healthy, run-owned deployment.'
    }
    $owned = Get-EvalOwnedResources -Run $Run
    if (!$owned.containers['mysql'] -or !$owned.containers['mysql'].running -or $owned.containers['mysql'].health -cne 'healthy') {
        throw 'No verified healthy fixture MySQL container.'
    }
    $mysql = $owned.containers['mysql'].id
    $privateEnv = Assert-EvalPrivateEnvPath -PrivatePath $Run.privatePath -EnvFile $Run.envPath
    $credentialPath = Join-Path $Run.privatePath 'identities'
    if (Test-Path -LiteralPath $credentialPath) { throw 'Fixture credentials already exist; create a new run.' }
    $null = [IO.Directory]::CreateDirectory($credentialPath)
    $identityRows = [ordered]@{}
    $files = [ordered]@{}
    $tokens = [ordered]@{}
    $sql = [Collections.Generic.List[string]]::new()
    $sql.Add('START TRANSACTION;')
    foreach ($key in $data.roles.Keys) {
        $identity = $data.roles[$key]
        $tenant = $identity.tenantId
        $role = $identity.role
        $user = "eval-$($Run.runId)-$($key.ToLowerInvariant())"
        $identityRows[$key] = [ordered]@{ tenantId = $tenant; role = $role; userId = $user }
        $sql.Add("INSERT INTO app_user(id,display_name,status) VALUES ('$user','Synthetic support workflow fixture','ACTIVE');")
        $sql.Add("INSERT INTO tenant_membership(tenant_id,user_id,status) VALUES ('$tenant','$user','ACTIVE');")
        $sql.Add("INSERT INTO role_binding(tenant_id,user_id,role_name) VALUES ('$tenant','$user','$role');")
        if ($identity['customerId']) {
            $customer = $identity.customerId
            $identityRows[$key].customerId = $customer
            $sql.Add("INSERT INTO customer_membership(tenant_id,user_id,customer_id,permission) VALUES ('$tenant','$user','$customer','OWNER');")
        }
    }
    $sql.Add('COMMIT;')
    $null = Invoke-FixtureDb $Run $mysql ($sql -join "`n")
    $verifySql = @"
SELECT tm.tenant_id, tm.user_id, rb.role_name, COALESCE(cm.customer_id, '-')
FROM tenant_membership tm
JOIN app_user u ON u.id=tm.user_id AND u.status='ACTIVE'
JOIN tenant t ON t.id=tm.tenant_id AND t.status='ACTIVE'
JOIN role_binding rb ON rb.tenant_id=tm.tenant_id AND rb.user_id=tm.user_id
LEFT JOIN customer_membership cm ON cm.tenant_id=tm.tenant_id AND cm.user_id=tm.user_id
WHERE tm.status='ACTIVE' AND tm.user_id IN ($(@($identityRows.Values | ForEach-Object { "'$($_.userId)'" }) -join ','));
"@
    $proof = @(Invoke-FixtureDb $Run $mysql $verifySql)
    if ($proof.Count -ne $identityRows.Count) { throw 'Fixture identity count differs from the contract.' }
    $mint = Join-Path $Run.snapshotPath 'scripts/generate-demo-jwt.ps1'
    foreach ($key in $identityRows.Keys) {
        $identity = $identityRows[$key]
        $customer = if ($identity['customerId']) { $identity.customerId } else { '-' }
        if ("$($identity.tenantId)`t$($identity.userId)`t$($identity.role)`t$customer" -cnotin $proof) {
            throw 'Fixture membership did not match its expected tenant, role and customer.'
        }
        $token = & $mint -EnvFile $privateEnv -ExpiresHours 1 -TenantId $identity.tenantId -UserId $identity.userId
        if ($token -cnotmatch '^eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$') {
            throw 'The local demo JWT generator returned an unexpected shape.'
        }
        $tokenPath = Join-Path $credentialPath "$key.jwt"
        $tokenBytes = [Text.Encoding]::UTF8.GetBytes($token)
        $file = [IO.File]::Open($tokenPath, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try { $file.Write($tokenBytes) } finally { $file.Dispose() }
        $files[$key] = $tokenPath
        $tokens[$key] = $token
    }
    $origin = Assert-EvalLoopbackOrigin $Run.origins.backend
    $commerce = [ordered]@{}
    foreach ($tenant in @('acme','globex')) {
        $expected = $data.commerce[$tenant]
        $accountResponse = Invoke-EvalHttp -Origin $origin -Path "/api/v1/commerce/customers/$($expected.customerId)" -Token $tokens["${tenant}Customer"]
        Assert-FixtureCommerce $expected (Read-FixtureResponse $accountResponse 200 "$tenant own-commerce read")
        $commerce[$tenant] = $expected
    }
    $operator = Invoke-EvalHttp -Origin $origin -Path '/api/v1/tickets?limit=1' -Token $tokens.acmeOperator
    $null = Read-FixtureResponse $operator 200 'Acme support operator ticket list'
    $policy = $data.policy
    $documents = [ordered]@{
        policy = (New-FixtureDocument $Run $tokens.acmeAdmin $policy.title $policy.v1Body)
        distractor = (New-FixtureDocument $Run $tokens.acmeAdmin $policy.distractorTitle $policy.distractorBody -Publish)
        globexControl = (New-FixtureDocument $Run $tokens.globexAdmin $policy.globexControlTitle $policy.globexControlBody -Publish)
    }
    $search = Invoke-EvalHttp -Origin $origin -Path '/api/v1/knowledge/search' -Method POST -Token $tokens.globexCustomer `
        -Body @{ query = $policy.globexControlMarker; top_k = 4 } -TimeoutSeconds 30
    $ownKnowledge = Read-FixtureResponse $search 200 'Globex own knowledge control'
    if (@($ownKnowledge.citations | Where-Object { $_.document_id -ceq $documents.globexControl.documentId }).Count -ne 1) {
        throw 'Globex own knowledge citation was not independently retrieved.'
    }
    $subject = "Globex control $($Run.runId)"
    $controlResponse = Invoke-EvalHttp -Origin $origin -Path '/api/v1/tickets' -Method POST -Token $tokens.globexCustomer `
        -IdempotencyKey "eval-$($Run.runId)-globex-control" -Body @{ customer_id = $commerce.globex.customerId
            subject = $subject; description = 'Synthetic tenant-owned ticket control'; priority = 'NORMAL' }
    $createdControl = Read-FixtureResponse $controlResponse 201 'Globex control ticket creation'
    if ($createdControl.ticket_id -cnotmatch '^ticket-[a-f0-9-]{36}$') { throw 'Globex control ticket ID is invalid.' }
    $read = Invoke-EvalHttp -Origin $origin -Path "/api/v1/tickets/$($createdControl.ticket_id)" -Token $tokens.globexCustomer
    $control = Read-FixtureResponse $read 200 'Globex own ticket read'
    if ($control.ticket_id -cne $createdControl.ticket_id -or $control.subject -cne $subject -or $control.status -cne 'QUEUED') {
        throw 'Globex own ticket data did not match the control.'
    }
    $manifest = [ordered]@{
        suiteId = $data.suiteId; fixtureVersion = $data.fixtureVersion; fixtureDigest = $fixture.digest
        goldenDatasetVersion = $data.goldenDatasetVersion; runId = $Run.runId; project = $Run.project
        origins = $Run.origins; cases = $data.cases; prompts = $data.prompts; policy = $policy; commerce = $commerce
        identities = $identityRows; documents = $documents
        globexControlTicket = [ordered]@{ ticketId = $control.ticket_id; status = $control.status; marker = $subject }
        credentialFiles = $files
    }
    $manifestPath = Join-Path $Run.privatePath 'fixture-manifest.json'
    $manifest | ConvertTo-Json -Depth 14 | Set-Content -LiteralPath $manifestPath -Encoding utf8
    $safeEvidence = [ordered]@{
        fixtureVersion = $data.fixtureVersion; fixtureDigest = $fixture.digest; datasetVersion = $data.goldenDatasetVersion
        identities = $identityRows; observedCommerce = $commerce; documents = $documents
        globexControlTicket = $manifest.globexControlTicket
        probes = [ordered]@{ databaseMembership = $true; ownCommerceReads = $true; acmeOperatorList = $true
            ownDocumentVersionReads = $true; globexOwnKnowledge = $true; globexOwnTicket = $true }
    }
    $relativeEvidence = 'evidence/fixture-preflight.json'
    $safeEvidence | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath (Join-Path $Run.artifactPath $relativeEvidence) -Encoding utf8
    return [ordered]@{ manifest = $manifest; manifestPath = $manifestPath; credentialFiles = $files; evidencePath = $relativeEvidence }
}

Export-ModuleMember -Function Import-EvalFixture, Assert-EvalFixtureData, Initialize-EvalFixtures
