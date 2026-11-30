Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$script:moduleDir = $PSScriptRoot
Import-Module (Join-Path $script:moduleDir 'runtime.psm1') -DisableNameChecking

function New-FaultCheck($Assertion, $Expected, $Observed, [bool]$Matches, $Source = 'runtime') {
    return [ordered]@{ assertion = $Assertion; expected = $Expected; observed = $Observed; matches = $Matches; source = $Source }
}

function New-FaultCase([string]$Id, [object[]]$Checks, $Links = @{}, [string]$Reason = '', [long]$DurationMs = 0) {
    $status = if (!$Checks.Count) { 'NOT RUN' } elseif (@($Checks | Where-Object { !$_.matches }).Count) { 'FAIL' } else { 'PASS' }
    foreach ($check in $Checks) { $check.caseId = $Id }
    return [ordered]@{ caseId = $Id; status = $status; observations = @($Checks); reason = $Reason;
        links = $Links; durationMs = $DurationMs }
}

function Invoke-EvalRestoreGuard {
    param([scriptblock]$Start, [scriptblock]$Probe, [scriptblock]$Restore)
    try {
        $null = & $Start
        & $Probe
    } finally { $null = & $Restore }
}

function Get-EvalWorkerVerdict([Collections.IDictionary]$Proof) {
    if (!$Proof['claimed']) { return (New-FaultCase 'DV-08b' @() -Reason 'No committed worker claim was available.') }
    $checks = @(
        New-FaultCheck 'distinct_replacement_worker' $true ($Proof['originalId'] -cne $Proof['replacementId']) `
            ($Proof['originalId'] -and $Proof['replacementId'] -and $Proof['originalId'] -cne $Proof['replacementId'])
        New-FaultCheck 'original_worker_sigkill_exit' 137 $Proof['originalExitCode'] ($Proof['originalExitCode'] -eq 137)
        New-FaultCheck 'before_expiry_still_unpublished' $true $Proof['beforeExpiry'] ($Proof['beforeExpiry'] -eq $true) 'database'
        New-FaultCheck 'before_expiry_zero_receipts' 0 $Proof['beforeReceiptCount'] ($Proof['beforeReceiptCount'] -eq 0) 'database'
        New-FaultCheck 'publication_no_earlier_than_database_lease' $Proof['originalLeaseEpoch'] $Proof['publishedEpoch'] `
            ($null -ne $Proof['publishedEpoch'] -and $Proof['publishedEpoch'] -ge $Proof['originalLeaseEpoch']) 'database'
        New-FaultCheck 'one_additional_claim' 1 $(if ($null -ne $Proof['finalAttempts']) { $Proof['finalAttempts'] - $Proof['initialAttempts'] }) `
            ($null -ne $Proof['finalAttempts'] -and ($Proof['finalAttempts'] - $Proof['initialAttempts']) -eq 1) 'database'
        New-FaultCheck 'one_durable_inbox_receipt' 1 $Proof['receiptCount'] `
            ($Proof['receiptCount'] -eq 1 -and $Proof['stableReceiptCount'] -eq 1) 'database'
        New-FaultCheck 'replacement_logs_one_delivery' $true $Proof['replacementDeliveryLogged'] ($Proof['replacementDeliveryLogged'] -eq $true)
        New-FaultCheck 'backend_container_unchanged_and_healthy' $true ($Proof['backendUnchanged'] -and $Proof['backendHealthy']) `
            ($Proof['backendUnchanged'] -and $Proof['backendHealthy'])
    )
    $links = @{ workerId = $Proof['originalId']; replacementWorkerId = $Proof['replacementId']; ticketId = $Proof['ticketId']
        outboxEventId = $Proof['eventId']; requestId = $Proof['requestId']; conversationId = $Proof['conversationId'] }
    return (New-FaultCase 'DV-08b' $checks $links -DurationMs ([long]$Proof['durationMs']))
}

function Get-FaultMysqlId($Run) {
    $owned = Get-EvalOwnedResources $Run
    if (!$owned.containers['mysql'] -or !$owned.containers.mysql.running -or $owned.containers.mysql.health -cne 'healthy') {
        throw 'No verified healthy MySQL for local evaluation probe.'
    }
    return $owned.containers.mysql.id
}

function Invoke-FaultDb($Run, [string]$Mysql, [string]$Sql, [int]$TimeoutSeconds = 10) {
    if ($Mysql -cnotmatch '^[a-f0-9]{64}$') { throw 'Unverified MySQL ID.' }
    $command = 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --batch --skip-column-names --raw -uroot "$MYSQL_DATABASE"'
    $result = Invoke-EvalDocker $Run @('exec','-i',$Mysql,'sh','-c',$command) `
        -InputText ($Sql + "`n") -TimeoutSeconds $TimeoutSeconds
    @($result.output -split '\r?\n' | Where-Object { $_ })
}

function Get-ChatTicketSideEffects($Run, $Fixture, [string]$ConversationId, [string]$TicketId) {
    if ($ConversationId -cnotmatch '^[a-f0-9-]{36}$' -or $TicketId -cnotmatch '^ticket-[a-f0-9-]{36}$') {
        throw 'Invalid generated verifier ticket or conversation identifiers.'
    }
    $actor = $Fixture.manifest.identities.acmeCustomer.userId
    if ($actor -cne "eval-$($Run.runId)-acmecustomer") { throw 'Mismatched synthetic customer.' }
    $mysql = Get-FaultMysqlId $Run
    $sql = @"
SELECT COUNT(*),
       (SELECT COUNT(*) FROM outbox_event o JOIN ticket t
          ON t.tenant_id=o.tenant_id AND t.ticket_id=o.aggregate_id
         WHERE o.tenant_id='acme' AND o.event_type='ticket.created' AND t.customer_id='customer-001'
           AND t.conversation_id='$ConversationId' AND t.created_by_user_id='$actor'),
       COALESCE(SUM(ticket_id='$TicketId'),0)
  FROM ticket WHERE tenant_id='acme' AND customer_id='customer-001' AND conversation_id='$ConversationId'
   AND created_by_user_id='$actor';
"@
    $rows = @(Invoke-FaultDb $Run $mysql $sql)
    if ($rows.Count -ne 1 -or $rows[0] -cnotmatch '^([0-9]+)\t([0-9]+)\t([0-9]+)$') { throw 'Verifier scoped counts unavailable.' }
    return [ordered]@{ tickets = [int]$Matches[1]; createdEvents = [int]$Matches[2]; matchedTicket = [int]$Matches[3] }
}

function Invoke-EvalVerifierCase {
    param([Parameter(Mandatory)]$Run, [Parameter(Mandatory)]$Fixture)
    $clock = [Diagnostics.Stopwatch]::StartNew()
    $directory = Join-Path $Run.privatePath 'provider-fixture'
    $null = [IO.Directory]::CreateDirectory($directory)
    [IO.File]::Copy((Join-Path $script:moduleDir 'model-fixture.mjs'), (Join-Path $directory 'model-fixture.mjs'), $false)
    $settings = @{ rejectPrompt = $Fixture.manifest.prompts.verifier; followPrompt = $Fixture.manifest.prompts.verifierFollowUp
        marker = "DESKVERIFY_REJECT_$($Run.runId)" }
    [IO.File]::WriteAllText((Join-Path $directory 'prompts.json'), (ConvertTo-Json -InputObject $settings -Compress))
    try {
        Start-EvalFixtureContainer $Run
        $null = Set-EvalPhase -Run $Run -Name verifier
        $result = Invoke-EvalBrowser -Run $Run -Phase verifier -ManifestPath $Fixture.manifestPath -TimeoutSeconds 205
        if (!$result['fault'] -or !$result.fault['original']) {
            return (New-FaultCase 'DV-05' @() -Reason 'Verifier browser response was not captured.')
        }
        $fault = $result.fault
        $start = $fault.original
        $follow = $fault.follow
        $stubId = Assert-EvalFixtureContainer $Run
        $fixtureEvents = @((Invoke-EvalDocker $Run @('container','logs','--tail','35',$stubId)).output -split '\r?\n' |
            Where-Object { $_ -cin @('generated-marked-draft','verifier-rejected-marked-draft','follow-up-history-clean','follow-up-history-leaked') })
        $generated = @($fixtureEvents | Where-Object { $_ -ceq 'generated-marked-draft' }).Count
        $rejected = @($fixtureEvents | Where-Object { $_ -ceq 'verifier-rejected-marked-draft' }).Count
        $cleanHistory = $fixtureEvents -ccontains 'follow-up-history-clean' -and $fixtureEvents -cnotcontains 'follow-up-history-leaked'
        if (!$generated -and !$rejected) { return (New-FaultCase 'DV-05' @() -Reason 'Local model fixture invocation could not be established.') }
        $ticketId = $start['ticketId']
        $counts = if ($ticketId) { Get-ChatTicketSideEffects $Run $Fixture $start.conversationId $ticketId } else { $null }
        $checks = @(
            New-FaultCheck 'local_fixture_generated_and_rejected_draft_once' @('generated-marked-draft','verifier-rejected-marked-draft') `
                $fixtureEvents ($generated -eq 1 -and $rejected -eq 1) 'fixture'
            New-FaultCheck 'real_verifier_rejection_trace' $true $start['rejectedByVerifier'] `
                ($start.rejectedByVerifier -eq $true -and $start.sameActor -and $start.verified -eq $false -and $start.status -eq 200) 'api'
            New-FaultCheck 'rejected_draft_absent_from_ui_response_trace_follow_up' $false `
                @($fault.leaks.Keys | Where-Object { $fault.leaks[$_] -ne $false }) `
                ($fault.leaks.Count -eq 4 -and @($fault.leaks.Values | Where-Object { $_ -ne $false }).Count -eq 0) 'browser'
            New-FaultCheck 'follow_up_same_conversation_and_history_clean' $true $cleanHistory `
                ($cleanHistory -and $follow.sameActor -and $follow.conversationId -ceq $start.conversationId -and
                    $follow.response -ceq 'DESKVERIFY_FIXTURE_FOLLOW_UP_OK') 'fixture'
            New-FaultCheck 'one_scoped_ticket_and_created_event' 1 $(if ($counts) { $counts.tickets }) `
                ($counts -and $counts.tickets -eq 1 -and $counts.createdEvents -eq 1 -and $counts.matchedTicket -eq 1 -and
                    $start.reply -like "*$ticketId*" -and @($start.tools | Where-Object { $_.name -ceq 'ticket_create' -and $_.success }).Count -eq 1) 'database'
        )
        return (New-FaultCase 'DV-05' $checks @{ requestId = $start.requestId; conversationId = $start.conversationId;
            ticketId = $ticketId } -DurationMs $clock.ElapsedMilliseconds)
    } finally {
        try { if ($Run.activeOverride -ceq 'verifier') { $null = Set-EvalPhase -Run $Run -Name healthy } }
        finally { if ($Run.stubContainerId) { Stop-EvalFixtureContainer $Run } }
    }
}

function Test-VectorCasePolicy($Row, $Fixture) {
    $policy = $Fixture.manifest.documents.policy.documentId
    return $Row -and $Row.status -eq 200 -and $Row.sameActor -and $Row.questionMatched -and
        $Row.reply -ceq $Row.response -and $Row.reply -match '(?<!\d)53\s*\u5206\u949f' -and
        @($Row.citations | Where-Object { $_.documentId -ceq $policy -and $_.version -eq 2 }).Count -eq 1 -and
        @($Row.uiCitations | Where-Object { $_.title -ceq $Fixture.manifest.policy.title -and $_.version -eq 2 }).Count -eq 1
}

function Invoke-EvalVectorFault {
    param([Parameter(Mandatory)]$Run, [Parameter(Mandatory)]$Fixture)
    $clock = [Diagnostics.Stopwatch]::StartNew()
    try {
        $null = Set-EvalPhase -Run $Run -Name vector-fault
        $fault = Invoke-EvalBrowser -Run $Run -Phase vector-fault -ManifestPath $Fixture.manifestPath -TimeoutSeconds 140
    } finally {
        if ($Run.activeOverride -ceq 'vector-fault') { $null = Set-EvalPhase -Run $Run -Name healthy }
    }
    $recovered = Invoke-EvalBrowser -Run $Run -Phase vector-recovery -ManifestPath $Fixture.manifestPath -TimeoutSeconds 140
    if (!$fault['fault'] -or !$recovered['fault']) {
        return (New-FaultCase 'DV-08a' @() -Reason 'Fault or restored browser response was unavailable.')
    }
    $broken = $fault.fault.original
    $restored = $recovered.fault.original
    $owned = Get-EvalOwnedResources $Run
    $rawLog = (Invoke-EvalDocker $Run @('container','logs','--tail','250',$owned.containers.backend.id)).output
    $loaded = $rawLog -match 'Loaded BGE ONNX embedding model='
    $checks = @(
        New-FaultCheck 'fault_policy_answer_and_v2_citation_preserved' 53 $broken['reply'] (Test-VectorCasePolicy $broken $Fixture) 'browser'
        New-FaultCheck 'fault_visible_degradation_codes' @('embedding_unavailable','vector_unavailable') $broken['degraded'] `
            ($broken.degraded -ccontains 'embedding_unavailable' -and $broken.degraded -ccontains 'vector_unavailable' -and
                $broken.uiDegraded -match '\u68c0\u7d22\u964d\u7ea7' -and $broken.uiDegraded -match 'embedding_unavailable' -and
                $broken.uiDegraded -match 'vector_unavailable') 'browser'
        New-FaultCheck 'fault_zero_cited_vector_hits' 0 $broken['vectorHits'] ($null -ne $broken.vectorHits -and $broken.vectorHits -eq 0) 'api'
        New-FaultCheck 'restored_policy_and_v2_citation' 53 $restored['reply'] (Test-VectorCasePolicy $restored $Fixture) 'browser'
        New-FaultCheck 'restored_bge_real_vector_and_no_degradation' 'BGE load, positive cited vectors, no degradation' `
            $restored['vectorHits'] ($loaded -and $restored.vectorHits -gt 0 -and $restored.degraded.Count -eq 0)
    )
    return (New-FaultCase 'DV-08a' $checks @{ requestId = $broken.requestId; conversationId = $broken.conversationId
        documentId = $Fixture.manifest.documents.policy.documentId; documentVersion = 2 } -DurationMs $clock.ElapsedMilliseconds)
}

function Wait-FaultProbe([scriptblock]$Probe, [int]$Seconds) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    while ($timer.Elapsed.TotalSeconds -lt $Seconds) {
        $data = & $Probe
        if ($data) { return $data }
        Start-Sleep -Milliseconds 300
    }
    return $null
}

function Read-FaultOutbox($Run, [string]$Mysql, [string]$Event) {
    if ($Event -cnotmatch '^[a-f0-9-]{36}$') { throw 'Invalid generated Outbox event.' }
    $rows = @(Invoke-FaultDb $Run $Mysql @"
SELECT state, COALESCE(lease_owner,''), COALESCE(claim_token,''),
       COALESCE(UNIX_TIMESTAMP(lease_until),0), UNIX_TIMESTAMP(UTC_TIMESTAMP(6)),
       COALESCE(UNIX_TIMESTAMP(published_at),0), attempts,
       (SELECT COUNT(*) FROM inbox_event i WHERE i.consumer_name='deskverify-ticket-audit' AND i.event_id='$Event' AND i.tenant_id='acme')
FROM outbox_event WHERE id='$Event' AND tenant_id='acme';
"@)
    if ($rows.Count -ne 1) { throw 'Expected one tenant-scoped Outbox event.' }
    $p = $rows[0] -split "`t",8
    if ($p.Count -ne 8) { throw 'Unexpected Outbox state shape.' }
    return [ordered]@{ state = $p[0]; owner = $p[1]; hasClaimToken = [bool]$p[2]; lease = [decimal]$p[3];
        now = [decimal]$p[4]; published = [decimal]$p[5]; attempts = [int]$p[6]; receipts = [int]$p[7] }
}

function Clear-FaultBlocker($Run, [string]$Mysql, [string]$Lock) {
    if ($Lock -cnotmatch '^deskverify-eval-[a-f0-9]{16}-gate$') { throw 'Unexpected evaluation advisory lock name.' }
    $rows = @(Invoke-FaultDb $Run $Mysql "SELECT IS_USED_LOCK('$Lock');")
    if ($rows.Count -eq 1 -and $rows[0] -cmatch '^[1-9][0-9]*$') {
        $null = Invoke-FaultDb $Run $Mysql "KILL CONNECTION $($rows[0]);"
    }
}

function Invoke-EvalWorkerFault {
    param([Parameter(Mandatory)]$Run, [Parameter(Mandatory)]$Fixture)
    $clock = [Diagnostics.Stopwatch]::StartNew()
    $null = Set-EvalPhase -Run $Run -Name worker-fault
    $before = Get-EvalOwnedResources $Run
    $worker = $before.containers.worker.id
    $backend = $before.containers.backend.id
    $mysql = Get-FaultMysqlId $Run
    $lock = "$($Run.project)-gate"
    $proof = [ordered]@{}
    $blocker = $null
    try {
        $null = Invoke-EvalDocker $Run @('container','stop','--time','8',$worker)
        $observed = Invoke-EvalBrowser -Run $Run -Phase worker-fault -ManifestPath $Fixture.manifestPath -TimeoutSeconds 130
        $chat = if ($observed['fault']) { $observed.fault['original'] } else { $null }
        if (!$chat -or !$chat.sameActor -or $chat['ticketId'] -cnotmatch '^ticket-[a-f0-9-]{36}$') {
            return (New-FaultCase 'DV-08b' @() -Reason 'No verified handoff ticket for the isolated worker fault.')
        }
        $ticket = $chat.ticketId
        $rows = @(Invoke-FaultDb $Run $mysql "SELECT id FROM outbox_event WHERE aggregate_id='$ticket' AND tenant_id='acme' AND event_type='ticket.created' AND state='PENDING';")
        if ($rows.Count -ne 1 -or $rows[0] -cnotmatch '^[a-f0-9-]{36}$') {
            return (New-FaultCase 'DV-08b' @() -Reason 'No single pending ticket-created event to interrupt.')
        }
        $event = $rows[0]
        $modulePath = Join-Path $script:moduleDir 'runtime.psm1'
        $blocker = Start-ThreadJob -ArgumentList $modulePath,$Run,$mysql,$event,$lock -ScriptBlock {
            param($Module, $OwnedRun, $MySql, $Event, $Lock)
            Import-Module $Module -DisableNameChecking
            $command = 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --batch --skip-column-names -uroot "$MYSQL_DATABASE"'
            $sql = @"
START TRANSACTION;
INSERT INTO inbox_event(consumer_name,event_id,tenant_id) VALUES ('deskverify-ticket-audit','$Event','acme');
DO GET_LOCK('$Lock',0);
DO SLEEP(120);
ROLLBACK;
"@
            $null = Invoke-EvalDocker $OwnedRun @('exec','-i',$MySql,'sh','-c',$command) -InputText ($sql + "`n") -TimeoutSeconds 135 -AllowFailure
        }
        $held = Wait-FaultProbe -Seconds 15 -Probe {
            $result = @(Invoke-FaultDb $Run $mysql "SELECT IS_USED_LOCK('$lock');")
            if ($result.Count -eq 1 -and $result[0] -cmatch '^[1-9][0-9]*$') { $true }
        }
        if (!$held) { return (New-FaultCase 'DV-08b' @() -Reason 'The exact synthetic Inbox receipt lock could not be established.') }
        $null = Invoke-EvalDocker $Run @('container','start',$worker)
        $claim = Wait-FaultProbe -Seconds 35 -Probe {
            $row = Read-FaultOutbox $Run $mysql $event
            if ($row.state -ceq 'IN_FLIGHT' -and $row.owner -and $row.hasClaimToken -and $row.now -lt $row.lease -and $row.receipts -eq 0) { $row }
        }
        if (!$claim) { return (New-FaultCase 'DV-08b' @() -Reason 'The worker did not commit a live fenced claim under the receipt gate.') }
        $proof.claimed = $true
        $proof.originalId = $worker
        $proof.originalLeaseEpoch = $claim.lease
        $proof.initialAttempts = $claim.attempts
        $proof.eventId = $event
        $proof.ticketId = $ticket
        $proof.requestId = $chat.requestId
        $proof.conversationId = $chat.conversationId
        $null = Invoke-EvalDocker $Run @('container','kill','--signal','KILL',$worker)
        $exit = (Invoke-EvalDocker $Run @('container','inspect','--format','{{.State.ExitCode}}|{{.State.Running}}',$worker)).output.Trim()
        if ($exit -cmatch '^([0-9]+)\|false$') { $proof.originalExitCode = [int]$Matches[1] }
        Clear-FaultBlocker $Run $mysql $lock
        $intermediate = Read-FaultOutbox $Run $mysql $event
        $proof.beforeExpiry = $intermediate.now -lt $claim.lease -and $intermediate.state -ceq 'IN_FLIGHT' -and !$intermediate.published
        $proof.beforeReceiptCount = $intermediate.receipts
        $null = Get-EvalOwnedResources $Run
        $null = Invoke-EvalCompose $Run @('up','-d','--no-build','--pull','never','--no-deps','--force-recreate','worker') -TimeoutSeconds 45
        $proof.replacementId = (Get-EvalOwnedResources $Run).containers.worker.id
        $final = Wait-FaultProbe -Seconds 90 -Probe {
            $row = Read-FaultOutbox $Run $mysql $event
            if ($row.state -ceq 'PUBLISHED') { $row }
        }
        if ($final) {
            $proof.publishedEpoch = $final.published
            $proof.finalAttempts = $final.attempts
            $proof.receiptCount = $final.receipts
            Start-Sleep -Seconds 3
            $proof.stableReceiptCount = (Read-FaultOutbox $Run $mysql $event).receipts
        }
        $delivery = (Invoke-EvalDocker $Run @('container','logs','--tail','100',$proof.replacementId)).output
        $deliveryMatches = [regex]::Matches($delivery, "Published local outbox event id=$event worker=([a-f0-9-]{36})")
        $proof.replacementDeliveryLogged = $deliveryMatches.Count -eq 1 -and $deliveryMatches[0].Groups[1].Value -cne $claim.owner
        $proof.backendUnchanged = (Get-EvalOwnedResources $Run).containers.backend.id -ceq $backend
        $health = Invoke-EvalHttp -Origin $Run.origins.backend -Path '/actuator/health'
        $proof.backendHealthy = $health.status -eq 200 -and (ConvertFrom-Json -AsHashtable $health.content).status -ceq 'UP'
        $proof.durationMs = $clock.ElapsedMilliseconds
        return (Get-EvalWorkerVerdict $proof)
    } finally {
        if ($blocker) {
            try { Clear-FaultBlocker $Run $mysql $lock }
            finally {
                $blocker | Stop-Job -ErrorAction SilentlyContinue
                $blocker | Remove-Job -Force -ErrorAction SilentlyContinue
            }
        }
        $current = Get-EvalOwnedResources $Run
        if ($current.containers['worker'] -and !$current.containers.worker.running) {
            $null = Invoke-EvalCompose $Run @('up','-d','--no-build','--pull','never','--no-deps','worker') -TimeoutSeconds 45
        }
        $null = Set-EvalPhase -Run $Run -Name healthy
    }
}

Export-ModuleMember -Function Get-EvalWorkerVerdict, Invoke-EvalRestoreGuard, Invoke-EvalVerifierCase, Invoke-EvalVectorFault, Invoke-EvalWorkerFault
