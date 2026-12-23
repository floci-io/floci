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
| `db.sql` | `db.sql.id`, `db.sql.db_id`, `db.sql.statement` |
| `db.user` | `db.user.name` |
| `db.wait_event` | `db.wait_event.name`, `db.wait_event.type` |
| `db.wait_event_type` | `db.wait_event_type.name` |

Wait names take the form `type:event`, or `CPU` when PostgreSQL reports no wait.
Floci uses a stable ID derived from the sampled text as `db.sql.id` and returns
the PostgreSQL query ID as `db.sql.db_id` when available. `GetDimensionKeyDetails`
returns the text captured by the collector, including normalized text when available.
OS counters, per-SQL counters, and lock snapshots are outside the current API subset.

With IAM enforcement enabled, grant the desired PI read actions on
`arn:<partition>:pi:<region>:<account>:metrics/rds/<DbiResourceId>`. Use the
`pi:Dimensions` condition to control access to `db.sql.statement` through grouping,
partitioning, filtering, or the details action. When Floci evaluates IAM policies,
explicitly specify `Dimensions` for groups without an AWS discovery example,
including `db.sql`. `ListAvailableResourceDimensions` can limit discovery to dimensions allowed for its requested `AuthorizedActions`.
See [Database Insights resource-level permissions](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_PerfInsights.access-control.dimensionAccess-policy.html).

## Supported actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `GetResourceMetrics` | Read database load time series |
| `DescribeDimensionKeys` | Rank dimensions by database load in a time range |
| `GetDimensionKeyDetails` | Return retained SQL text for a SQL ID |
| `GetResourceMetadata` | Report Performance Insights enablement and feature status |
| `ListAvailableResourceMetrics` | Discover load metrics |
| `ListAvailableResourceDimensions` | Discover supported groups and dimensions |
<!-- floci:actions:end -->
