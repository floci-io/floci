# Performance Insights

Use the AWS CLI's `pi` commands or an AWS SDK against Floci's base URL to read PostgreSQL
database load. Pass the instance's `DbiResourceId` as `Identifier` and `RDS` as `ServiceType`.
For Aurora PostgreSQL's shared backend, use the writer's instance resource ID for load collected
during its tenure as writer. Collection, storage, and query text limits are described under
[RDS PostgreSQL load sampling](rds.md#postgresql-load-sampling).

Set `FLOCI_SERVICES_PI_ENABLED=false` to disable the Performance Insights read API while keeping RDS
and its collection settings available. The read API also requires RDS to be enabled.

## Find a blocked query

Run this against a disposable Floci-managed PostgreSQL DB instance. Configure the AWS CLI to use
your local Floci credentials before running these commands.

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_REGION=us-east-1
DB_INSTANCE=your-local-instance

aws rds modify-db-instance --db-instance-identifier "$DB_INSTANCE" \
  --enable-performance-insights --apply-immediately
DB_RESOURCE_ID=$(aws rds describe-db-instances --db-instance-identifier "$DB_INSTANCE" \
  --query 'DBInstances[0].DbiResourceId' --output text)
```

In one PostgreSQL session, acquire a transaction-scoped advisory lock and keep the
transaction open. For `psql` through the Floci RDS proxy, set `PGGSSENCMODE=disable`
to skip the GSS encryption handshake.

```sql
BEGIN;
SELECT pg_advisory_xact_lock(54321);
```

Record the start of the window with `START=$(date -u +%s)`, then run the same statement
in a second session. Leave it blocked for several sampling intervals before capturing
`END=$(date -u +%s)`. Query the window.

```bash
aws pi get-resource-metrics --service-type RDS --identifier "$DB_RESOURCE_ID" \
  --start-time "$START" --end-time "$END" \
  --metric-queries '[{"Metric":"db.load.avg"},{"Metric":"db.load.avg","GroupBy":{"Group":"db.wait_event"}}]'

aws pi describe-dimension-keys --service-type RDS --identifier "$DB_RESOURCE_ID" \
  --start-time "$START" --end-time "$END" --metric db.load.avg \
  --group-by '{"Group":"db.sql"}' --filter '{"db.wait_event.name":"Lock:advisory"}'
```

Look for `Lock:advisory` in the metrics and the blocked statement in
`Keys[].Dimensions`. To get the retained text without the 500-byte response cap
used by the metrics and dimension-key operations, pass its `db.sql.id` to
`aws pi get-dimension-key-details --service-type RDS --identifier "$DB_RESOURCE_ID" --group db.sql --group-identifier "$SQL_ID"`,
where `SQL_ID` is the returned ID. Run `ROLLBACK;` in the first session to release
the lock.

Disable collection by calling `modify-db-instance` with `--no-enable-performance-insights`.
The API can still read retained samples until they expire.

## Supported metrics and dimensions

`db.load` and `db.sampledload` both count active sessions. Ungrouped, unfiltered
metrics use the full count from each snapshot. Grouped and filtered metrics use
the retained session details, which are limited to 32 sessions per snapshot.
Floci weights each captured snapshot equally, includes idle snapshots as zero load, and leaves
periods with no snapshots empty. `GetResourceMetrics` accepts `.avg`, `.min`,
`.max`, and `.sum` and supports period alignment at the start or end of the
bucket. `DescribeDimensionKeys` ranks average load, optionally partitioned by
another supported dimension group.

Paginated load results keep the selection and rank from the first page. Later
pages recalculate load from retained samples and skip groups that have dropped
out of the history. Restart the query if a continuation token expires. Floci
retains up to 1,024 pagination snapshots for up to five minutes.

| Group | Dimensions |
| --- | --- |
| `db` | `db.name` |
| `db.host` | `db.host.name` |
| `db.lock_snapshot` | `db.lock_snapshot.id` |
| `db.execution_plan` | `db.execution_plan.id` |
| `db.sql` | `db.sql.id`, `db.sql.db_id`, `db.sql.statement` |
| `db.user` | `db.user.name` |
| `db.wait_event` | `db.wait_event.name`, `db.wait_event.type` |
| `db.wait_event_type` | `db.wait_event_type.name` |

Wait names take the form `type:event`, or `CPU` when PostgreSQL reports no wait.
Floci uses a stable ID derived from the sampled text as `db.sql.id` and returns
the PostgreSQL query ID as `db.sql.db_id` when available. `GetDimensionKeyDetails`
returns the text captured by the collector, including normalized text when available.
OS and per-SQL counters are unavailable.

With IAM enforcement enabled, grant the desired PI read actions on
`arn:<partition>:pi:<region>:<account>:metrics/rds/<DbiResourceId>`. Use the
`pi:Dimensions` condition to control access to `db.sql.statement` through grouping,
partitioning, filtering, or the details action. `ListAvailableResourceDimensions`
can limit discovery to dimensions allowed for its requested `AuthorizedActions`.
See [Database Insights resource-level permissions](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_PerfInsights.access-control.dimensionAccess-policy.html).

## Lock trees and execution plans

For standalone RDS PostgreSQL and Aurora PostgreSQL, Floci captures blocking PID relationships
for active sessions waiting on PostgreSQL locks. Group by `db.lock_snapshot` in
`DescribeDimensionKeys` to find snapshot IDs in the window. Filter by `db.sql.id` or
`db.wait_event.name` to narrow the results. Retrieve a snapshot by its epoch-second ID:

```bash
aws pi get-dimension-key-details --service-type RDS --identifier "$DB_RESOURCE_ID" \
  --group db.lock_snapshot --group-identifier "$SNAPSHOT_ID"
```

The JSON string in `db.lock_snapshot.lock_trees` contains an `edges` array. Each edge supplies
`blockingPid`, `blockedPid`, `waitEvent`, and the waiter's `sqlId` when sampled. PID zero
represents a prepared transaction. Floci exposes this dimension on both engines, while AWS's
PI API documents `db.lock_snapshot` for Aurora.

Execution plans are opt-in on PostgreSQL 15 and later. Configure the backing PostgreSQL server
with `logging_collector = on`, a `log_destination` including `jsonlog`,
`log_error_verbosity = verbose`, `log_timezone = 'UTC'`, and `compute_query_id = on`.
Configure these settings as the backing container's PostgreSQL superuser. To capture plans from
workload connections through the RDS endpoint, also set `session_preload_libraries = 'auto_explain'`,
`auto_explain.log_format = 'json'`, and `auto_explain.log_min_duration = 250` in the backing
server configuration, preserving any other preloaded libraries. When using `ALTER SYSTEM`,
run `LOAD 'auto_explain'` in the same superuser session before setting the module's parameters.
Reboot the DB after enabling the logging collector. Floci uses its internal operator connection
to read the log when available.

Run the workload for at least one sampling interval, then wait for a sample after the query
finishes. Floci rereads a bounded tail of the active JSON log, so it can capture a delayed log record
on a later poll while the record is still in that tail. A plan can be discovered for a sampled query
while the plan is retained. Floci matches the plan's log timestamp to the query window, including
when the collector stores it after that window ends. Group by
`db.execution_plan` with a `db.sql.id` filter to discover plan IDs. Fetch `db.execution_plan.raw_plan` with
`GetDimensionKeyDetails`. Plan node expressions can contain SQL literals, so grant access
to `db.execution_plan.raw_plan` separately through `pi:Dimensions`.

Aurora uses the same PostgreSQL capture mechanisms with its shared backend. Query the writer's
instance resource ID for snapshots and plans collected while it was the writer. Standalone
RDS uses its own instance resource ID.

## Analysis reports

`CreatePerformanceAnalysisReport` analyzes retained PostgreSQL samples within the requested
window and stores the completed report. Findings include observed load, lock contention, and
the largest load contributor where samples are available. An empty window produces a finding
that identifies the missing samples. List and read reports with `ListPerformanceAnalysisReports`
and `GetPerformanceAnalysisReport`. Recommendations are also available through
`ListPerformanceAnalysisReportRecommendations`. Delete a stored report with
`DeletePerformanceAnalysisReport`.

Pass `Tags` when creating a report, and manage them with `TagResource` and `UntagResource`.
`ListTagsForResource` reads the report's tags or the DB instance tags inherited by a metric
resource. Set `ListTags` on `ListPerformanceAnalysisReports` to include tags for reports the
caller can list tags for.

Grant report actions on
`arn:<partition>:pi:<region>:<account>:perf-reports/rds/<DbiResourceId>/*`.
Read, recommendation and delete permissions can also be scoped to a specific report ID.

## Supported actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `ListTagsForResource` | List tags on a report or a database metric resource |
| `TagResource` | Add or replace tags on a report |
| `UntagResource` | Remove tags from a report |
| `GetResourceMetrics` | Read database load time series |
| `DescribeDimensionKeys` | Rank dimensions by database load in a time range |
| `GetDimensionKeyDetails` | Return retained SQL text, lock edges, or a captured execution plan |
| `GetResourceMetadata` | Report Performance Insights enablement and feature status |
| `ListAvailableResourceMetrics` | Discover load metrics |
| `ListAvailableResourceDimensions` | Discover supported groups and dimensions |
| `CreatePerformanceAnalysisReport` | Analyze retained PostgreSQL samples |
| `GetPerformanceAnalysisReport` | Retrieve findings and recommendations |
| `ListPerformanceAnalysisReports` | List saved reports for a database |
| `ListPerformanceAnalysisReportRecommendations` | List recommendations for a report |
| `DeletePerformanceAnalysisReport` | Delete a saved report |
<!-- floci:actions:end -->
