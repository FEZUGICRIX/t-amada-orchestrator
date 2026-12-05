param(
    [ValidateRange(1000, 1000000)] [int]$OrderCount = 50000,
    [string]$OutputDirectory = (Join-Path $PSScriptRoot '..\target\performance-audit')
)

$ErrorActionPreference = 'Stop'
$auditContainerId = $null
$workspaceRoot = Split-Path $PSScriptRoot -Parent
$outputPath = [System.IO.Path]::GetFullPath($OutputDirectory)
New-Item -ItemType Directory -Force -Path $outputPath | Out-Null

function Invoke-AuditSql {
    param([string]$Sql, [switch]$AllowFailure)
    $result = $Sql | & docker exec -i $auditContainerId psql -h 127.0.0.1 -X -q -t -A -U postgres -d postgres -v ON_ERROR_STOP=1 2>&1
    $sqlExitCode = $LASTEXITCODE
    $resultText = ($result | Out-String).Trim()
    if ($sqlExitCode -ne 0 -and !$AllowFailure) {
        throw "Audit SQL failed: $resultText"
    }
    return $resultText
}

function Get-PlanNodes {
    param($Node)
    $Node
    foreach ($child in $Node.Plans) {
        Get-PlanNodes $child
    }
}

function Measure-AuditPlan {
    param([string]$Name, [string]$Sql)
    $planningSamples = [System.Collections.Generic.List[double]]::new()
    $executionSamples = [System.Collections.Generic.List[double]]::new()
    for ($sample = 0; $sample -lt 7; $sample++) {
        $json = Invoke-AuditSql ("begin; explain (analyze, buffers, format json) " + $Sql + '; rollback;')
        $plan = @($json | ConvertFrom-Json)[0]
        if ($sample -ge 2) {
            $planningSamples.Add($plan.'Planning Time')
            $executionSamples.Add($plan.'Execution Time')
        }
    }
    $json | Set-Content -LiteralPath (Join-Path $outputPath ($Name + '.json')) -Encoding utf8
    $nodes = @(Get-PlanNodes $plan.Plan)
    $planningSamples.Sort()
    $executionSamples.Sort()
    [pscustomobject]@{
        Query = $Name
        PlanningMs = $planningSamples[2]
        ExecutionMs = $executionSamples[2]
        ExecutionRangeMs = @($executionSamples[0], $executionSamples[4])
        Nodes = @($nodes.'Node Type' | Sort-Object -Unique)
        Relations = @($nodes.'Relation Name' | Where-Object { $_ } | Sort-Object -Unique).Count
        RowsRemovedByFilter = ($nodes.'Rows Removed by Filter' | Measure-Object -Sum).Sum
        SharedBlocks = $plan.Plan.'Shared Hit Blocks' + $plan.Plan.'Shared Read Blocks'
    }
}

try {
    # Disposable database: no published ports, host volumes or production connection settings.
    $auditContainerName = 'codex-perf-audit-' + [guid]::NewGuid().ToString('N').Substring(0, 10)
    $auditContainerId = (& docker run --detach --rm --name $auditContainerName --label codex.performance.audit=true `
            --env POSTGRES_HOST_AUTH_METHOD=trust postgres:17-alpine).Trim()
    if ($LASTEXITCODE -ne 0 -or !$auditContainerId) { throw 'Could not create audit PostgreSQL container' }
    $ready = $false
    for ($attempt = 0; $attempt -lt 30; $attempt++) {
        try {
            if ((Invoke-AuditSql 'select 1') -eq '1') { $ready = $true; break }
        } catch { }
        Start-Sleep -Milliseconds 500
    }
    if (!$ready) { throw 'Audit PostgreSQL did not become ready' }

    $migrationLog = [System.Collections.Generic.List[string]]::new()
    Get-ChildItem (Join-Path $workspaceRoot 'src\main\resources\db\migration') -Filter 'V*.sql' |
        # Preserve the measured audit baseline; V19 already contains the candidate indexes.
        Where-Object { [int]($_.BaseName -replace '^V(\d+)__.*', '$1') -le 18 } |
        Sort-Object { [int]($_.BaseName -replace '^V(\d+)__.*', '$1') } |
        ForEach-Object {
            $migrationLog.Add($_.Name + ': ' + (Invoke-AuditSql (Get-Content -LiteralPath $_.FullName -Raw)))
        }
    $migrationLog | Set-Content -LiteralPath (Join-Path $outputPath 'migrations.log') -Encoding utf8

    Invoke-AuditSql @"
INSERT INTO composite_orders (id,status,created_at,updated_at,version,base_price,service_fee,total_price)
SELECT md5(i::text)::uuid,
       CASE WHEN i % 10 = 0 THEN 'PROCESSING' WHEN i % 10 = 1 THEN 'NEW' ELSE 'COMPLETED' END,
       now() - i * interval '1 second', now() - i * interval '1 second', 0, 0, 0, 0
FROM generate_series(1, $OrderCount) i;
DO `$`$
DECLARE day date; part text;
BEGIN
  FOR day IN SELECT current_date - i FROM generate_series(0,29) i LOOP
    part := 'outbox_messages_' || to_char(day, 'YYYY_MM_DD');
    EXECUTE format('CREATE TABLE IF NOT EXISTS %I PARTITION OF outbox_messages FOR VALUES FROM (%L) TO (%L)',
                   part, day, day + 1);
  END LOOP;
END `$`$;
INSERT INTO outbox_messages (id,aggregate_type,aggregate_id,event_type,payload,status,created_at,next_retry_at)
SELECT md5(i::text)::uuid, 'COMPOSITE_ORDER', md5((i % 1000)::text)::uuid::text,
       'ORDER_CREATED', repeat('x',4096), CASE WHEN i % 10 = 0 THEN 'PENDING' ELSE 'SENT' END,
       current_date - (i % 30) * interval '1 day' + (i % 86400) * interval '1 second',
       CASE WHEN i % 20 = 0 THEN now() + interval '1 day' ELSE null END
FROM generate_series(1, $OrderCount) i;
INSERT INTO idempotency_records (idempotency_key,request_path,request_hash,status,response_body,created_at,locked_until,version)
SELECT i::text,'/api/v1/orders',repeat('a',64),CASE WHEN i % 100 = 0 THEN 'IN_PROGRESS' ELSE 'COMPLETED' END,
       repeat('x',4096),now() - interval '1 day',now() - interval '1 hour',0
FROM generate_series(1, $OrderCount) i;
ANALYZE composite_orders;
ANALYZE outbox_messages;
ANALYZE idempotency_records;
"@ | Out-Null

    $queries = [ordered]@{
        orders_unfiltered = 'select * from composite_orders order by created_at desc limit 20'
        orders_filtered = "select * from composite_orders where status='NEW' order by created_at desc limit 20"
        orders_deep_offset = 'select * from composite_orders order by created_at desc offset 10000 limit 20'
        watchdog = "select id from composite_orders where status='PROCESSING' and updated_at < now() - interval '2 minutes' order by updated_at limit 100"
        outbox_ready = "select * from outbox_messages where status='PENDING' and (next_retry_at is null or next_retry_at<=now()) order by created_at limit 101"
        outbox_fifo = @'
select m.* from outbox_messages m
where m.status='PENDING' and (m.next_retry_at is null or m.next_retry_at<=now())
and not exists (select 1 from outbox_messages e where e.status='PENDING' and e.aggregate_id=m.aggregate_id
  and (e.created_at<m.created_at or (e.created_at=m.created_at and e.id<m.id)))
order by m.created_at,m.id limit 101
'@
        outbox_fifo_distinct = @'
select h.* from (
 select distinct on (aggregate_id) * from outbox_messages
 where status='PENDING' order by aggregate_id,created_at,id
) h where h.next_retry_at is null or h.next_retry_at<=now()
order by h.created_at,h.id limit 101
'@
        outbox_count = "select count(*) from outbox_messages where status='PENDING'"
        outbox_update_by_id = "update outbox_messages set processed_at=processed_at where id=md5('10')::uuid"
        idempotency_cleanup = "delete from idempotency_records where locked_until<now() and status<>'COMPLETED'"
    }
    $summary = [System.Collections.Generic.List[object]]::new()
    foreach ($entry in $queries.GetEnumerator()) {
        $summary.Add((Measure-AuditPlan $entry.Key $entry.Value))
    }

    # Candidate indexes exist only in this disposable database; no migration is changed.
    Invoke-AuditSql 'create index audit_orders_created_at on composite_orders(created_at desc, id desc)' | Out-Null
    $summary.Add((Measure-AuditPlan 'orders_unfiltered_with_index' $queries.orders_unfiltered))
    $summary.Add((Measure-AuditPlan 'orders_deep_offset_with_index' $queries.orders_deep_offset))
    Invoke-AuditSql 'drop index audit_orders_created_at' | Out-Null
    Invoke-AuditSql "create index audit_idempotency_expired on idempotency_records(locked_until) where status<>'COMPLETED'" | Out-Null
    $summary.Add((Measure-AuditPlan 'idempotency_cleanup_with_index' $queries.idempotency_cleanup))
    Invoke-AuditSql 'drop index audit_idempotency_expired' | Out-Null
    Invoke-AuditSql "create index audit_outbox_fifo on outbox_messages(aggregate_id,created_at,id) where status='PENDING'" | Out-Null
    $summary.Add((Measure-AuditPlan 'outbox_fifo_with_index' $queries.outbox_fifo))
    Invoke-AuditSql 'drop index audit_outbox_fifo' | Out-Null
    $boundedUpdate = $queries.outbox_update_by_id + " and created_at=current_date-interval '10 days'+interval '10 seconds'"
    $summary.Add((Measure-AuditPlan 'outbox_update_with_created_at' $boundedUpdate))
    $summary | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $outputPath 'summary.json') -Encoding utf8
    $summary | Format-Table Query, PlanningMs, ExecutionMs, Relations, RowsRemovedByFilter, SharedBlocks -AutoSize

    $healthBytes = Invoke-AuditSql "select count(*),sum(octet_length(payload)) from (select payload from outbox_messages where status='PENDING' order by created_at limit 1002) h"
    "Health Slice rows|payload bytes: $healthBytes" | Tee-Object -FilePath (Join-Path $outputPath 'health-payload.txt')
    $detachResult = Invoke-AuditSql @'
CREATE TABLE audit_detach_parent (day date) PARTITION BY RANGE(day);
CREATE TABLE audit_detach_day PARTITION OF audit_detach_parent FOR VALUES FROM ('2000-01-01') TO ('2000-01-02');
CREATE TABLE audit_detach_default PARTITION OF audit_detach_parent DEFAULT;
'@
    # Keep DDL on its own psql invocation: CONCURRENTLY cannot run in an explicit transaction block.
    $detachResult = Invoke-AuditSql 'ALTER TABLE audit_detach_parent DETACH PARTITION audit_detach_day CONCURRENTLY' -AllowFailure
    $detachResult | Tee-Object -FilePath (Join-Path $outputPath 'detach-default-result.txt')
    "Saved plans: $outputPath"
} finally {
    if ($auditContainerId) {
        & docker stop $auditContainerId | Out-Null
        if ($LASTEXITCODE -ne 0) { Write-Warning "Could not stop audit container $auditContainerId" }
    }
}
