# Athena

**Protocol:** REST JSON and JSON 1.1
**Endpoint:** `http://localhost:4566/`

Floci answers both protocols on the same endpoint. AWS moved Athena's API model to REST JSON in December 2026, and the clients released from then send it, such as `GET /workgroups`: botocore 1.44.17, AWS CLI 2.43.1, AWS SDK for Java 2.59.15, `@aws-sdk/client-athena` 3.1183.0 and AWS SDK for Go `service/athena` v1.69.0. Earlier ones send JSON 1.1, `POST /` with `X-Amz-Target: AmazonAthena.*`. A REST JSON request has to be signed for `athena`, as every SDK signs it: its paths are also S3 path-style bucket paths, and a request not signed for Athena goes to S3.

Floci emulates Amazon Athena with **real SQL execution** powered by a [floci-duck](https://hub.docker.com/r/floci/floci-duck) sidecar container running DuckDB. When a query is submitted, Floci spins up the sidecar on first use, registers every Glue database as a DuckDB schema (`CREATE SCHEMA IF NOT EXISTS "<schema>"`) with qualified views (`"<db>"."<table>"`) pointing to S3 data, creates unqualified view aliases for the query context database in DuckDB's default `main` schema, then executes the SQL and stores results as CSV in S3.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateNamedQuery` | Saves SQL text in a workgroup and returns its ID |
| `GetNamedQuery` | Returns a saved query's name, database, SQL text, description and workgroup |
| `BatchGetNamedQuery` | Returns up to 50 saved queries and per-ID errors for missing queries |
| `CreatePreparedStatement` | Saves a parameterized statement in a workgroup under a name |
| `UpdatePreparedStatement` | Replaces a prepared statement's query and, when given, its description |
| `DeletePreparedStatement` | Deletes a prepared statement |
| `GetPreparedStatement` | Returns a prepared statement's query, workgroup, description and last change |
| `BatchGetPreparedStatement` | Returns several prepared statements and an entry for each name not found |
| `ListPreparedStatements` | Lists a workgroup's prepared statements with pagination |
| `ListNamedQueries` | Lists saved query IDs in a workgroup with pagination |
| `UpdateNamedQuery` | Updates a saved query's name, SQL text and description |
| `DeleteNamedQuery` | Deletes a saved query |
| `StartQueryExecution` | Submits a SQL query; executed asynchronously via DuckDB |
| `GetQueryExecution` | Returns query status (`QUEUED`, `RUNNING`, `SUCCEEDED`, `FAILED`) |
| `BatchGetQueryExecution` | Returns up to 50 query executions and an entry for each ID not found |
| `GetQueryResults` | Returns the result set for a completed query |
| `ListQueryExecutions` | Returns a list of past query executions |
| `StopQueryExecution` | Cancels a running query |
| `GetWorkGroup` | Returns information about a workgroup |
| `ListWorkGroups` | Lists all workgroups |
| `CreateWorkGroup` | Creates a new workgroup |
| `UpdateWorkGroup` | Updates a workgroup's description, state and configuration |
| `ListDataCatalogs` | Lists the built-in `AwsDataCatalog` plus every registered data catalog |
| `GetDataCatalog` | Returns one data catalog, or `InvalidRequestException` when it does not exist |
| `CreateDataCatalog` | Registers a `LAMBDA`, `GLUE`, `HIVE` or `FEDERATED` data catalog |
| `UpdateDataCatalog` | Replaces the type, description and parameters of a data catalog |
| `DeleteDataCatalog` | Deletes a data catalog and returns the record it removed |
| `TagResource` | Adds tags to a workgroup or data catalog ARN |
| `UntagResource` | Removes tags from a workgroup or data catalog ARN |
| `ListDatabases` | Lists the name, description and parameters of each Glue database, or its name alone with `AttributesToGet` |
| `GetDatabase` | Returns the name, description and parameters of a Glue database |
| `ListTableMetadata` | Lists the metadata of each table of a Glue database, or its name, or name and type, alone with `AttributesToGet` |
| `GetTableMetadata` | - |
| `ListTagsForResource` | Returns the tags on a workgroup or data catalog |
| `DeleteWorkGroup` | Deletes a workgroup |
<!-- floci:actions:end -->

Named queries store SQL text without executing it or requiring the database to
exist. `CreateNamedQuery` defaults to the `primary` workgroup; a named workgroup
must already exist. `ClientRequestToken` is optional; requests without a token
create a new query each time. The AWS SDK and CLI supply a token automatically.
When supplied, it must contain 32 to 128 characters. Retrying the same token returns
the original ID, while changing its creation parameters returns
`InvalidRequestException`. Saved queries and retry requests use Athena's configured
storage mode and are isolated by account and region.

Every request is checked by `RequestConstraintCheck` against the types, required
members, bounds, patterns and enums generated from botocore's Athena service model.
`tools/aws/regen_athena_shapes.py` vendors every operation's input constraints;
`make aws-data-sync` regenerates them and `make aws-data-check` checks for drift.

`UpdateNamedQuery` changes the name, SQL text, and optionally the description;
the database and workgroup stay fixed. Omitting the description preserves it,
and an empty description clears it. A missing query returns
`InvalidRequestException` from get or update; batch get reports it under
`UnprocessedNamedQueryIds`. Deleting an absent query succeeds.

`DeleteWorkGroup` rejects a workgroup containing saved queries unless
`RecursiveDeleteOption` is `true`. Recursive deletion removes the group's saved
queries and creation retry records in the caller's account and region before
removing the workgroup. Recreating the same workgroup name starts with no saved
queries. The `primary` workgroup cannot be deleted.

`ListNamedQueries` defaults to `primary` and returns IDs in deterministic order.
`MaxResults` accepts 0 to 50; Floci uses 50 when it is omitted, null, or zero,
matching its `ListQueryExecutions` convention because AWS documents neither a
default nor the behavior of zero. Pass the opaque `NextToken` to continue; final
pages omit it. Tokens are scoped to the action, account, region, and workgroup,
and remain resumable after a cursor query is deleted. Invalid sizes or tokens
return `InvalidRequestException`.

Prepared statements belong to a workgroup, which holds up to 1000 and takes them with
it when it is deleted. `StartQueryExecution` runs the SQL that manages them:
`PREPARE name FROM statement` creates one or replaces the query of the one there,
`EXECUTE name USING value, ...` runs it, and `DEALLOCATE PREPARE name` deletes it.
`EXECUTE name` without `USING` takes its values from `ExecutionParameters`. The values
bind as `ExecutionParameters` do, and a count that does not match fails the query. The
execution keeps the `EXECUTE` as it was written, with `SubstatementType` `EXECUTE`.
Naming a statement the query's workgroup does not hold returns `InvalidRequestException`
before an execution exists. AWS documents neither that answer for `DEALLOCATE PREPARE`
nor the `StatementType` of `PREPARE` and `DEALLOCATE PREPARE`: Floci answers the first
as it does for `EXECUTE` and reports the second as `UTILITY`.

`BatchGetQueryExecution` refuses a batch that repeats an ID or finds no execution at all.

`ListDataCatalogs` accepts `MaxResults` from 2 to 50. Floci uses 50 when it is
omitted, since the API reference does not document a default. The built-in
`AwsDataCatalog` stays first, followed by registered catalogs in name order.
`GetDataCatalog` requires `Name`; `ListDatabases`, `GetDatabase`,
`ListTableMetadata` and `GetTableMetadata` require `CatalogName`. Name
`AwsDataCatalog` explicitly to read the built-in catalog. Floci reads databases and tables from the account's
Glue Data Catalog alone, so these four refuse a catalog whose metadata lives
elsewhere, a `LAMBDA`, `HIVE` or `FEDERATED` one or a `GLUE` one registered for
another account's `catalog-id`, with `MetadataException`, and a catalog that is
not registered with `InvalidRequestException`.
A read Glue refuses fails with `MetadataException` and Glue's message, as on
AWS: `Database <name> not found.` when `GetDatabase` or `ListTableMetadata`
names a missing database, and `Entity Not Found` when `GetTableMetadata` names a
missing database or table. `ListTableMetadata` answers an empty list for `default`, the
database of a query that names none, while Glue has no database of that name.
`GetDatabase` refuses `default` until then and `ListDatabases` leaves it out, as
there is no database to return.
What AWS answers for `default` was not measured on any of these calls.
`GetDatabase` and `ListDatabases` return a database's `Name`, and its
`Description` and `Parameters` when Glue holds them. `ListDatabases` returns
names alone when `AttributesToGet` is `["NAME"]`.

`ListDatabases` returns at most `MaxResults` databases, 1 to 50, in name order.
Floci uses 50 when it is omitted, as for its other Athena lists; AWS's default is
not documented and was not measured. Pass the opaque `NextToken` to continue; the
final page omits it. Tokens are scoped to the action, account, region and
catalog, and remain resumable after the database that ended a page is deleted,
but not after Floci restarts. Invalid sizes or tokens return
`InvalidRequestException`.

`ListDataCatalogs` pages: pass the opaque `NextToken` to continue; final pages
omit it. Tokens are scoped to the action, caller account, and request region and remain resumable after a
cursor catalog is deleted. Malformed tokens, tokens outside the 1-to-1024
character range, and invalid page sizes return `InvalidRequestException`.

`ListTableMetadata` filters by `Expression`, a pattern for the table name of at
most 256 characters: `v_*` finds `v_recent`, `orders|customers` finds those two
tables, and an empty one lists every table. Floci reads it as Glue's `GetTables`
reads its [own](glue.md#table-name-patterns). AWS relays Glue's errors on this
call, so Floci infers from that, without a measurement on Athena, that the
pattern covers the whole name in its case, that groups are not kept together at
a `|`, and that a malformed pattern fails with `MetadataException` and Glue's
message.

It returns all of a table's metadata, or only what `AttributesToGet` asks for:
`["NAME"]` returns the `Name`, and `["NAME", "TABLE_TYPE"]` the `TableType` too, each
with an empty `Parameters`. AWS answers that empty map for `["NAME"]` and a table
without parameters; Floci infers it for a table that has some and for
`TABLE_TYPE`. A list without `NAME` fails with `MetadataException` and Glue's
message, `AttributesToGet must contain NAME.`; that this comes after the refusal of
a missing database and before that of a malformed `Expression` or a token is
inferred. An empty list or an unknown attribute fails with
`InvalidRequestException`, by the API model. A repeated `NAME` counts once, which was
not measured on AWS.

It returns at most `MaxResults` of those tables, 1 to 50, in name order. Floci
uses 50 when it is omitted, as for its other Athena lists; AWS's default is not
documented and was not measured. Pass the opaque `NextToken` to continue; the
final page omits it. Tokens are scoped to the action, account, region, catalog,
database and `Expression`, and remain resumable after the table that ended a page
is deleted, but not after Floci restarts. Invalid sizes or tokens return
`InvalidRequestException`.

`ListQueryExecutions` returns at most `MaxResults` IDs from the requested
`WorkGroup`, defaulting to `primary`. Floci uses a bounded page of 50 when the
page size is omitted, null, or zero; the API reference permits zero but does not
specify its behavior or a default. Positive page sizes must not exceed 50.
IDs are ordered deterministically, and the final page omits `NextToken`.
Continuation tokens are scoped to the action, account, region, and workgroup;
invalid sizes, malformed tokens, and tokens outside 1 to 1024 characters return
`InvalidRequestException`.

Query executions are kept per account and region, as AWS keeps them. A query
execution is listed and answered only in the region it was started in:
`GetQueryExecution`, `GetQueryResults` and `StopQueryExecution` naming one
started in another region, or one Athena holds none of, return
`InvalidRequestException` with `QueryExecution <id> was not found`. An execution
stored before Floci recorded each execution's region is answered in every region.

`GetQueryResults` on a query that has not succeeded returns
`InvalidRequestException` worded by its state, as AWS words it: `Query has not
yet finished. Current state: <state>` for one still queued or running, `Query did
not finish successfully. Final query state: FAILED` for a failed one, and `Could
not find results` for a cancelled one.

A workgroup reports what its request gave and AWS's defaults for the rest. With
no `ResultConfiguration`, it reports none (`primary` reports an empty one, as on
AWS); a query then names its own output location, and Floci writes results to
`s3://floci-athena-results/results/` when neither does. With no `EngineVersion`,
it selects `AUTO`, reported with the effective version `Athena engine version 3`.
One that selects `DuckDB` runs its queries as DuckDB SQL (see
[DuckDB workgroups](#duckdb-workgroups)).
`ManagedQueryResultsConfiguration` (`Enabled` and an optional
`EncryptionConfiguration.KmsKey`) and `EnableMinimumEncryptionConfiguration`
round-trip through `CreateWorkGroup`, `UpdateWorkGroup`
(`ManagedQueryResultsConfigurationUpdates`, with `RemoveEncryptionConfiguration`)
and `GetWorkGroup`; Floci records the setting and keeps no separate managed
results storage.

`StartQueryExecution` runs a query once per `ClientRequestToken`: a retry with the same token returns
the first `QueryExecutionId`, and the same token with other parameters is refused with
`InvalidRequestException`. The AWS SDKs and the CLI send a token of their own.

`StartQueryExecution` runs a query in the workgroup it names, `primary` when it
names none, and refuses one that does not exist (`WorkGroup is not found.`) or
is disabled (`WorkGroup <name> is disabled.`), as AWS does. The result is written
to the query's `OutputLocation`, else to the workgroup's; a workgroup with
`EnforceWorkGroupConfiguration` uses its own location even when the query names
one. A query with a location in neither place, which AWS refuses, is written to
Floci's own bucket (above). `GetQueryExecution` reports the object for every
statement: `<id>.csv` for one that returns rows, `<id>.txt` for DDL, an empty file,
and `<id>` for one that only writes a table, such as `INSERT INTO`, which leaves no
object there.

## How it works

1. **Lazy sidecar start**: On the first `StartQueryExecution` call, Floci checks for a local `floci/floci-duck:1.2.0` image and starts the container. Subsequent queries reuse the running container.
2. **Glue DDL injection**: Floci registers every Glue database as a DuckDB schema (`CREATE SCHEMA IF NOT EXISTS "<schema>"`) and, for each table the query names, creates qualified views (`CREATE OR REPLACE VIEW memory."<db>"."<table>"`) mapping each table to its S3 location via DuckDB's `read_parquet`, `read_json_auto`, or `read_csv_auto` functions, chosen based on the table's `InputFormat` or SerDe serialization library (a table with partition projection reads only its partition folders; see [Partition projection](#partition-projection)). In addition, tables in the query context database receive unqualified view aliases (`CREATE OR REPLACE VIEW memory.main."<table>"`, in DuckDB's default `main` schema), so queries can reference tables as both `FROM db.table` and `FROM table`.
    - The views are defined under the limits of the query itself, which needs floci-duck 1.2.0 or later. An older instance at `FLOCI_SERVICES_DUCK_URL`, or an older `FLOCI_SERVICES_DUCK_DEFAULT_IMAGE`, ignores them, and a query on a Glue table fails saying that the table does not exist.
3. **Query execution**: The user's SQL is wrapped in `COPY (...) TO 's3://...' (FORMAT CSV, HEADER)` and executed. Results are written directly to the output S3 path. How the query string and its `ExecutionParameters` are read is described in [Query strings and parameters](#query-strings-and-parameters).
4. **Results retrieval**: `GetQueryResults` reads the CSV back from S3 and returns it in the standard Athena `ResultSet` shape. Each column's `Type` comes from DuckDB describing the query, mapped to the Athena name (`bigint`, `integer`, `double`, `boolean`, `date`, `time`, `timestamp`, `decimal` and so on), with `Precision` and `Scale` for a decimal; a column whose type has no Athena name, such as an interval, and every column of a query DuckDB cannot describe are reported as `varchar`. DuckDB widens `sum` and `count_if` over integers to `HUGEINT`, which is reported as `bigint`, Trino's type for them; a sum past `bigint`'s range, which Athena fails with `NUMERIC_VALUE_OUT_OF_RANGE`, is returned instead. A `timestamp` value is rendered as Athena renders it, with at least three fractional digits (`2026-03-14 09:30:00.000`); a timestamp literal written with fewer, which Athena renders at its own precision, is padded too. A `timestamp with time zone` value is padded the same way and names its zone: the one a literal gave it (`2026-12-03 05:00:00.946 Asia/Tokyo`, `2026-12-03 05:00:00.946 +09:00`; see `with_timezone` below), and otherwise `UTC` (`2026-03-14 09:30:00.000 UTC`). The result CSV object in S3 keeps DuckDB's form, as does `CAST(ts AS varchar)` inside a query, unless the value carries a zone (see `with_timezone` below). A NULL is returned as a datum without a `VarCharValue` (`{}`), as Athena returns it, so a client can tell it from an empty string (`{"VarCharValue": ""}`).

## Query strings and parameters

`StartQueryExecution` reads a query string as Athena engine version 3 does:

- The whitespace and semicolons around the statement are dropped: `GetQueryExecution` returns `SELECT 1 ;` and `;SELECT 1` as `SELECT 1`. A comment at either end stays.
- A query holding more than one statement, meaning anything (a comment included) on both sides of a semicolon, is rejected with an `InvalidRequestException` whose `AthenaErrorCode` is `MALFORMED_QUERY`. A semicolon inside a literal, a quoted identifier (backtick-quoted included) or a comment separates nothing; as on Athena, Hive's backslash escapes are not read here. Where Trino and DuckDB end a nested block comment at different places, a second statement under either reading counts.
- When the query runs on DuckDB (so not in mock mode, nor for Hive DDL, `CREATE DATABASE` or `VACUUM`), its `ExecutionParameters` are bound to its `?` placeholders in order. Each value is the SQL text of an expression: a string is passed quoted (`'eu'`), a number bare (`10`), and `SELECT ? * 2` with `1 + 1` gives `4`. A value that is not one expression, because it holds a semicolon, a comma outside parentheses or brackets, or ones that don't balance or pair up (`(1]`), or leaves a quote open, is bound as a string of its text with whitespace and comments dropped, as Athena binds it; so is a lone name (`x`, `"x"`), even where a column has it, while `TRUE`, `NULL`, `CURRENT_DATE` and the like stay expressions. A `?` inside a literal, a quoted identifier or a comment is not a placeholder. A query without placeholders runs whatever parameters it is given; otherwise a count that does not match, no parameters at all included, fails the query with `INVALID_PARAMETER_USAGE: line 1:1: Incorrect number of parameters: expected 2 but found 1`. `GetQueryExecution` does not return the parameters, and named prepared statements (`PREPARE` / `EXECUTE ... USING`) are not supported.

## Trino SQL on DuckDB

Athena engine version 3 runs Trino SQL; Floci runs it on DuckDB, so a few Trino constructs are bridged before the query reaches the sidecar (a workgroup that selects the `DuckDB` engine version [skips all of this](#duckdb-workgroups)):

- **`cardinality`.** It counts the elements of an array and the entries of a map, as Trino does; DuckDB's own takes a map alone.
- **JSON functions.** `json_extract_scalar`, `json_parse`, `json_format`, `json_size` and `is_json_scalar` are defined for every query and answer as Trino does: `json_extract_scalar` returns a scalar as text and `NULL` for an object, an array, a JSON `null` or a missing path, and `json_parse` and `json_format` give compact JSON. Their paths accept Trino's bracketed member names (`$["a b"]`). `json_extract` and `json_array_length` are DuckDB's own and already match. `json_array_get` and `json_array_contains` are not bridged.
- **`regexp_like`.** Defined for every query. `regexp_like(string, pattern)` is true when the pattern matches anywhere in the string, as on Athena, and `NULL` when either argument is; the pattern may be a column. DuckDB matches with RE2, not with Trino's Java-style syntax: syntax only the latter has, such as lookaheads, lookbehinds, backreferences, possessive quantifiers and `(?<name>...)` groups, fails the query, and some patterns match differently without an error, among them a class intersection (`[a-z&&[^b]]`), `$` before a trailing line break, which only Trino matches, and `\b` beside a letter outside ASCII. Of the other `regexp_` functions, only `regexp_replace` is bridged.
- **`regexp_replace`.** Defined for every query. `regexp_replace(string, pattern, replacement)` replaces every match and `regexp_replace(string, pattern)` removes every match, as on Athena, where DuckDB's own replaces only the first; the result is `NULL` when an argument is, and the pattern and the replacement may be columns. In the replacement, `$1` is a numbered group, `$0` the whole match, and a backslash makes the next character literal (`\$` is a dollar sign). A group the pattern does not have, and a `$` or a backslash with nothing it can apply to, fail the query where the pattern matches. The pattern is matched with RE2, with the differences listed for `regexp_like`. Named groups (`${name}`), the form that takes a lambda, and a group past `$9` are not bridged and fail the query too. One difference gives another result without an error: Athena also replaces an empty match right after a match, so `regexp_replace('abc', '.*', 'x')` is `xx` there and `x` here.
- **`date_parse`.** `date_parse(string, format)` with a literal MySQL-style format is rewritten to DuckDB's `strptime` and cut to milliseconds, as Athena's result is. The format is read as Athena reads it: `%f` takes one to nine fractional digits, `%x` and `%v` are the ISO week-year and week, `%y` is a year from 1970 to 2069, a format without a date gives a time on 1970-01-01, a specifier Athena does not know matches its own letter (`%z` matches `z`), and `%w`, `%U`, `%u`, `%V`, `%X` and `%D` fail the query. A format that is computed is not bridged, a fraction of more than six digits is read only for a date from 1678 to 2261, and a date without a year is in 1900, where Athena's is in 2000.
- **`from_iso8601_timestamp`.** Defined for every query. It reads a calendar date with an optional time and offset (`2026-12-02`, `2026-12-02T08:22Z`, `2026-12-02T08:22:50.946+09:00`), and a value without an offset as UTC (every query's session is set to UTC, as Athena's is), and drops a fraction past milliseconds. A literal keeps the offset it is written with, as on Athena: `from_iso8601_timestamp('2026-12-02T17:22:50+09:00')` shows as `2026-12-02 17:22:50.000 +09:00` and carries that offset through the query (see `with_timezone` below). A string that is not a literal gives the instant Trino gives, but shown in UTC (`2026-12-02 08:22:50.000 UTC`), where Athena shows the offset it was written with; `to_iso8601` applied to it directly does write that offset (see below). A time written to the hour only, a week date and an ordinal date are not bridged.
- **`to_iso8601`.** Defined for every query. It writes a date as `2026-12-02`, a timestamp as `2026-12-02T08:22:50.946` and a `timestamp with time zone` as `2026-12-02T08:22:50.946Z`, and refuses any other argument, as Athena does. A zoned value is written in its zone, as on Athena: `to_iso8601(with_timezone(ts, 'Asia/Tokyo'))` gives `2026-12-02T17:22:50.946+09:00`. A value that carries its zone (one a literal gave it, see `with_timezone` below) is written so however it reaches `to_iso8601`: through a column, a CTE, a subquery or an aggregate. A zone that is computed is written only when the argument itself names it: `to_iso8601(with_timezone(ts, zone_column))`, `at_timezone(ts, zone)` and `ts AT TIME ZONE zone` as the argument, and `to_iso8601(from_iso8601_timestamp(s))`, which writes the `+hh:mm` or `-hh:mm` that ends `s`. An offset of zero is written `Z`, whatever the zone is called. Two differences from Athena: a value that does not carry its zone and reaches `to_iso8601` any other way, through a column, a subquery, a CTE or another function or operator (`to_iso8601(with_timezone(ts, zone_column) + INTERVAL '1' DAY)`), is written in UTC with `Z`, as is every such value in a query with a `GROUP BY`, and one in a zone off UTC by a fraction of a minute (`Asia/Tokyo` before 1888); and a timestamp always carries three fractional digits, where Athena writes as many as the value's type has (none for `TIMESTAMP '2026-12-02 08:22:50'`, six for `TIMESTAMP '2026-12-02 08:22:50.946123'`).
- **`with_timezone`.** Defined for every query. `with_timezone(ts, zone)` reads a `timestamp`, or a date as its midnight, as the wall time of `zone` and gives a `timestamp with time zone`; any other argument is refused, as on Athena. The zone is given by name (`UTC`, `Asia/Tokyo`) or as an offset of up to fourteen hours written `+hh:mm` or `-hh:mm` (`+09:00`, `+05:45`), which a literal may also write as `+0900`, `+09` or `+9`, or after a name for UTC (`UTC+9`, `GMT+09:00`, `Etc/UT+9`, and `Etc/GMT-9`, whose sign is reversed), as on Athena. An unknown zone fails with DuckDB's message, `Unknown TimeZone`; `Etc/Zulu` and `Etc/Greenwich`, which Athena refuses, are accepted, and so are the three-letter names DuckDB still knows (`JST`, `EST`, `PST`, `CST`, `MST`, `HST`, `BST`, `IST`) and `ROC`, `Factory` and `SystemV/EST5`. A wall time a clock change repeats is the earlier instant and one it skips is moved forward, as on Athena. A zone given as a literal stays with the value, as on Athena: the result shows as `2026-12-03 05:00:00.946 Asia/Tokyo` (`... +09:00` for an offset), and `to_iso8601`, `date(...)`, a cast to `date` and the functions listed next read it in that zone, also after the value has passed through a column, a CTE, a subquery, `COALESCE`, an aggregate, a window function, `GROUP BY` or `ORDER BY`. Comparison, ordering and grouping stay by instant. On such a value `year`, `quarter`, `month`, `week`, `day`, `hour`, `minute`, `timezone_hour`, `timezone_minute` and `extract` of each, of `dow` and of `doy` read the zone's wall time, `date_trunc` truncates it and gives a value that carries the zone, `date_diff` with such an argument counts whole units, days and longer ones on the clock of its first argument's zone (UTC for a plain timestamp or a date) and hours and shorter ones between the instants, and a cast to `varchar` writes it with the zone (`2026-12-03 05:00:00.946 Asia/Tokyo`), as on Athena. The zone travels as the type of the expression (a [zoned timestamp type](https://github.com/floci-io/floci-duck#zoned-timestamp-types) of floci-duck), where Athena keeps it on each value, which leaves these differences:
    - A zone that is computed (`with_timezone(ts, zone_column)`), or written in a view's own SQL, is not kept: the result is the instant Athena gives, shown in UTC. A literal zone is shown by the name Athena shows: `UTC` for `Etc/UTC`, `GMT`, `Zulu`, `Z`, `+00:00` and the like, `+09:00` for `UTC+9` and `Etc/GMT-9`, and any other name as the zone database spells it, whatever its letter case.
    - An expression that mixes zones shows every value in one of them: the first for `UNION`, `COALESCE` and an aggregate over such a column, the last for `CASE`, and the functions above read every value in that zone too. Athena shows and reads each value in its own. A `lag` or `lead` default is shown in the zone of the value it stands in for, where Athena shows it in its own; a default that carries a zone for a `date` value, which Athena widens to a `timestamp with time zone`, fails. A value without a zone that is mixed with one that carries a zone is shown in that zone as well, where Athena shows it in UTC. Inside an array or a row the values are shown as DuckDB writes them, in UTC.
    - An interval literal added to or taken from such a value (`x + INTERVAL '1' DAY`), also one times a number (`x + k * INTERVAL '1' DAY`), keeps the zone, as on Athena: one of days, hours, minutes or seconds is a length of time, and one of months or years is added on the zone's calendar. Any other interval (a column, one written before the value as in `INTERVAL '1' DAY + x`), and one added to the result of another `+` or `-` that is not itself an interval literal, gives the right instant without the zone, so the result shows and is read in UTC, where Athena keeps the zone. Any function not named above reads the value in UTC, and so does `date_trunc` when its unit is a subquery. A cast to `varchar` writes at least three fractional digits; inside an array, a row or a map it writes UTC. A cast to `timestamp` gives UTC's wall time, as on Athena. `TRY_CAST` to `date` reads the zone too, and so does a cast to an array of `date`; a cast to a `row` or a `map` that holds a `date` fails for such a value. In a zone off UTC by a fraction of a minute (`Asia/Tokyo` before 1888) `date` reads UTC, as `to_iso8601` does, while the result shows the zone's own time; the functions above and a cast to `varchar` read UTC there as well. A cast to `time`, which is UTC's time on Athena, fails for every `timestamp with time zone`.
    - A window ordered by a value that carries a zone cannot take a `RANGE` offset that is not written with `INTERVAL` (`RANGE gap PRECEDING`, where `gap` is a column): floci-duck fails the query with `Unimplemented type for cast`. `CAST(... AS timestamp with time zone)` around the value drops the zone and runs. The same error stops a query that names more than 32 zones other than UTC and compares or mixes values of two of them, other than with a subquery's rows (`IN (SELECT ...)`, `= ANY (SELECT ...)`) or as a `lag` or `lead` default, which run for any zones and for a value without one. That does not hold for a value inside a row, an array or a map, except in a row written out on the left of the comparison (`(x, k) IN (SELECT ...)`): comparing such a column with a subquery's rows of another zone or of none, or giving it a `lag` or `lead` default of one, fails with the same error. A cast to a type without the zone, of the column (`CAST(a AS array(timestamp with time zone))`, `CAST(r AS row(t timestamp with time zone, n integer))`) and of a default too, runs.
    - The zone types need floci-duck 1.1.0 or later. An older instance at `FLOCI_SERVICES_DUCK_URL`, or an older `FLOCI_SERVICES_DUCK_DEFAULT_IMAGE`, fails a query that writes a zone as a literal with an unknown type `tstz_...`.
- **`AT TIME ZONE` and `at_timezone`.** Bridged for every query. `ts AT TIME ZONE zone` and `at_timezone(ts, zone)` read a `timestamp` as a UTC instant, as Athena does (DuckDB alone would read it as the wall time of `zone`), and a `timestamp with time zone` as the instant it is, and give a `timestamp with time zone`. A date is refused, as on Athena; so are a text and, unlike Athena, a time. A zone given as a literal, by name or as an offset, stays with the result as one given to `with_timezone` does (see above, with the differences listed there): `TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo'` shows as `2026-12-03 05:00:00.000 Asia/Tokyo` (Athena writes no fraction for a timestamp that has none), `date(...)`, `hour(...)`, `to_iso8601` and the like read that zone, the value still equals `ts`, `CAST(... AS timestamp)` gives UTC's wall time, and another `AT TIME ZONE` changes the zone alone, as on Athena. An interval literal added or subtracted right after it (`ts AT TIME ZONE 'Asia/Tokyo' + INTERVAL '1' DAY`) keeps the zone, as on Athena: one of days, hours, minutes or seconds is a length of time, and one of months or years is added on the zone's calendar (noon on 2026-03-07 in `America/New_York` plus `INTERVAL '1' MONTH` is noon on 2026-04-07, across the clock change). Where that sum is a wall time the zone has twice it keeps the offset the value had, one the zone skips is moved forward, and a day the month lacks becomes the month's last. An interval written `YEAR TO MONTH` (`INTERVAL '1-2' YEAR TO MONTH`) fails with DuckDB's parser error anywhere in a query. The limits of a value that carries a zone apply (see `with_timezone` above): a `RANGE` offset that is not written with `INTERVAL` can fail with `Unimplemented type for cast` where the same query ran before the zone was kept, floci-duck 1.1.0 or later is needed, and `date(x)`, `hour(x)`, `date_trunc` and a cast to `date` or `varchar` anywhere in the statement go through a macro, so a filter written with one of them no longer skips Parquet row groups. A statement that names more than 32 zones other than UTC keeps none that `AT TIME ZONE` gives, so that an expression mixing them (a `CASE` with a branch for each zone) still runs: each is then handled as a computed zone is. So is each zone of the values a `CASE`, `IF`, `COALESCE`, `GREATEST` or `LEAST` gives when they are moved to more than one zone (`CASE z WHEN 'Europe/London' THEN ts AT TIME ZONE 'Europe/London' WHEN 'Asia/Tokyo' THEN ts AT TIME ZONE 'Asia/Tokyo' END`), so that `hour(...)` and the like read each value in the zone it was moved to, as on Athena, where keeping the zones would read every value in one of them. That holds for one of these inside another and for a value that goes through `date_trunc`, `NULLIF`, `max`, `min`, `max_by`, `min_by`, `any_value`, `arbitrary`, `first_value`, `last_value`, `nth_value`, `lag`, `lead` or a cast to `timestamp with time zone` on the way, and `GREATEST`, `LEAST`, `max`, `min` and `NULLIF` compare the instants; another `AT TIME ZONE` applied to the expression, a comparison (`CASE ... END = ts`, `IN`, `BETWEEN`), a value or a timestamp minus the expression, the expression minus a `TIMESTAMP '...'` or another value moved by an `AT TIME ZONE`, and `date_diff` take its instant, and `to_iso8601` applied to it directly writes its zone, as on Athena, though `date_diff` then counts days and longer units on UTC's calendar where Athena uses the zone's when the expression is its first value. Its instant is off by the zone's offset anywhere else, such as in a column that is compared, in a field of a row that is (`(CASE ... END, k) IN (SELECT ...)`), in a `UNION`, or where a column is taken from it (`CASE ... END - ts`, since the column could hold an interval), as a computed zone's is; an interval added to it (`CASE ... END + INTERVAL '1' DAY`) gives a sum that reads right on its own, but is read off by the zone's offset as a value of another of these expressions, next to one a literal moves to a zone; `GROUP BY` and `DISTINCT` keep two values of the same instant in different zones apart, where Athena takes them as one; and a zone that reaches the expression through a subquery or a column is not seen. A zone in a condition, and one a value is moved to before its last `AT TIME ZONE`, keeps its type. An unknown zone fails with DuckDB's message, `Unknown TimeZone`. A zone that is computed (`ts AT TIME ZONE zone_column`) has to be a name or an offset written `+hh:mm`, and is not kept: the result holds the wall time of the zone labelled UTC, so `date(...)`, `hour(...)` and the like still answer as on Athena, but it shows as `2026-12-03 05:00:00.000 UTC`, and its instant is off by the zone's offset, which shows in a comparison with another timestamp, in `CAST(... AS timestamp)` and in another `AT TIME ZONE` applied to it. Only in a statement that also writes a zone other than UTC as a literal does such a value keep its instant and its zone within its own expression, as the values of a mixed `CASE` do: it can be compared with a value of the literal's zone, or be mixed with one in a `CASE`, and gives what Athena gives. Through a column, a `UNION` or an array, or beside a subquery's rows, it is the wall time there too, so a comparison of such a column with `ts AT TIME ZONE zone_column` then does not match. `to_iso8601` applied to it directly is given the zone and writes `2026-12-03T05:00:00.000+09:00`; through a column, or in a query with a `GROUP BY` and no such literal, it writes the wall time with `Z`. The same holds for a literal zone after an operand that is not a column, a call, a typed literal (`TIMESTAMP '...'`), an expression in parentheses, a `CASE`, or an element or a field of one of them.
- **`extract(dow FROM x)`.** Numbers the days from Monday, 1, to Sunday, 7, as Trino does; DuckDB's own `dow` gives 0 for Sunday. The other spellings `extract(day_of_week FROM x)` and `day_of_week(x)` are not bridged.
- **`date_diff`.** Defined for every query. `date_diff(unit, a, b)` counts the whole units from `a` to `b`, as Athena does: `date_diff('day', TIMESTAMP '2026-12-02 23:00:00', TIMESTAMP '2026-12-03 01:00:00')` is `0`, where DuckDB's own `date_diff` counts the midnight between them and gives `1`. Which clock counts the days of a value with a zone is under `with_timezone`. Two dates with `hour`, `minute`, `second` or `millisecond` are refused, as on Athena. A unit only DuckDB knows (`decade`, `dayofyear`) is accepted, and DuckDB's other spelling `datediff` keeps counting boundaries.
- **Types in `CAST` and `TRY_CAST`.** `ARRAY<T>`, `ARRAY(T)` and `T ARRAY` become DuckDB's `T[]`, `MAP<K, V>` becomes `MAP(K, V)` and `ROW(name T, ...)` becomes `STRUCT(name T, ...)`, so `CROSS JOIN UNNEST(CAST(json_parse(col) AS ARRAY<JSON>)) AS t(item)` works. `timestamp(p) with time zone` and `time(p) with time zone` lose their precision, which DuckDB does not take, so the value keeps up to six fractional digits where Trino rounds it to `p`.
- **Multi-argument `UNNEST`.** `CROSS JOIN UNNEST(a, b) AS t (x, y)`, which zips the arrays by position and pads the shorter with `NULL` (a `NULL` array counting as empty), runs as `CROSS JOIN LATERAL (SELECT unnest(a), unnest(b)) AS t (x, y)`, which DuckDB zips and pads the same way, under `LEFT JOIN ... ON TRUE` too. The alias and a column list naming one column per array are needed; a source without them is left for DuckDB to reject. A single-argument `UNNEST` of an array, with or without `WITH ORDINALITY`, runs as written. Not yet bridged: a multi-argument `UNNEST ... WITH ORDINALITY`, and `UNNEST` of a `MAP` into key and value columns.
- **Result types.** A JSON result column is reported as `json` and an unsigned count such as `json_array_length` as `bigint`, as Athena reports them. A column without an alias is named `_col` and its position among the query's columns, from zero (`_col0`), as Athena names it. A column of a `VALUES` without column names keeps DuckDB's name (`col0`).

## DuckDB workgroups

A workgroup whose `EngineVersion.SelectedEngineVersion` is exactly `DuckDB` runs its queries as DuckDB SQL, without the bridges above, as Athena does:

- **Functions.** They are DuckDB's own: `date_diff` counts the unit boundaries between two values, `regexp_replace` replaces only the first match unless it is given the option `'g'`, `ts AT TIME ZONE zone` reads a `timestamp` as the wall time of `zone`, and a function only Trino has, such as `json_extract_scalar`, fails the query. The session is in UTC here too.
- **Results.** A column without an alias has DuckDB's name (`(1 + 1)`, `count_star()`), `Type` is DuckDB's type (`INTEGER`, `DECIMAL(10,2)`, `INTEGER[]`), and values are returned as DuckDB writes them (`2026-12-02 10:00:00`).
- **Statements.** A statement that starts with `FROM`, `SUMMARIZE`, `TABLE`, `PIVOT`, `UNPIVOT` or a parenthesis returns rows as well, and the query of a `CREATE TABLE AS` can start with `FROM`. A `PIVOT` has to list its values (`ON b IN ('x')`).
- **Partition projection.** A query that reads a table with `projection.enabled` set to `true` fails (one that needs no row of it, as with `LIMIT 0`, returns none). To read the table, set the property to `false` and register its partitions.
- **Executions.** `GetQueryExecution` reports `DuckDB` as the selected and effective engine version, and a query keeps the engine it ran on when its workgroup changes.

Where Floci differs from an Athena DuckDB workgroup:

- `CREATE TABLE` and the other DDL keep the forms described below; DuckDB's own table properties, such as `type = 'HIVE'`, which Athena asks for in a `CREATE TABLE AS`, are refused.
- `PREPARE` and `EXECUTE` work, and an execution parameter may be an expression, where Athena takes a single constant.
- `EngineVersion` on `StartQueryExecution` is ignored, so only the workgroup selects the engine, and `ListEngineVersions` is not supported.
- The sidecar's DuckDB names some columns differently (`main.list_value(1, 2)` for `list_value(1, 2)`), reports an untyped `NULL` as `INTEGER`, words its errors its own way, and has no `cardinality` for an array.

## Format inference

**Iceberg tables are checked first**, ahead of the `StorageDescriptor` heuristic below: a table whose `Parameters.table_type` is `ICEBERG` (case-insensitive), as set by `pyiceberg`'s `GlueCatalog` and AWS's own Glue-Iceberg integration, is read via `iceberg_scan('<metadata_location>')`, using `Parameters.metadata_location` from the same Glue table. Iceberg tables never populate `InputFormat`/`SerializationLibrary` (they aren't read via a Hive input format), so without this check they always fell through to `read_csv_auto` and failed on the table's binary Parquet data files. `iceberg_scan` resolves the table through its real manifest list, so multi-snapshot tables (after updates, deletes, or repeated appends) read correctly instead of a naive glob picking up every data file ever written under the table's location. The `iceberg` DuckDB extension is installed and loaded once when the generated DDL contains at least one Iceberg table. A table flagged `ICEBERG` but missing `metadata_location` falls back to the format-sniffed heuristic below instead of emitting an unusable `iceberg_scan('')`.

For every other table, the DuckDB read function is chosen from the Glue table's `StorageDescriptor`:

| Condition | Read function |
|---|---|
| `InputFormat` or `SerializationLibrary` contains `parquet` | `read_parquet` |
| `InputFormat` or `SerializationLibrary` contains `json` | `read_json_auto` |
| `InputFormat` contains `hive` | `read_json_auto` |
| Anything else | `read_csv_auto` |

A delimited-text table that declares its CSV options (`field.delim` or `separatorChar`, `skip.header.line.count`) in its table, storage descriptor or SerDe parameters, such as a `LazySimpleSerDe` table over headerless TSV, is read with `read_csv` and exactly those options instead of being sniffed, its files' columns named after the declared data columns. Each data column and Hive partition value takes its declared type, and a value that type cannot hold reads as NULL, as with Hive's `LazySimpleSerDe`. A row with fewer fields than the declared columns (a file written before `ALTER TABLE ADD COLUMNS`) gets NULL for the rest, and fields past them are dropped. For a `LazySimpleSerDe` table, `\N` reads as NULL unless `serialization.null.format` says otherwise, an empty field is an empty string, and a quote is text. Compressed files (`.gz`, `.zst`) are read as they are.

For a table in any format, files whose names start with an underscore or a dot, such as the `_SUCCESS` marker a Spark job leaves, are hidden and not read, as in Athena.

A data column declared `timestamp` in a Parquet table, or in a delimited-text table that declares its CSV options (above), reads as Athena reads it, as a `timestamp(3)`: the UTC wall-clock time, truncated to milliseconds. That holds however a Parquet file stores it: UTC-adjusted (which DuckDB would otherwise read as a `timestamp with time zone`), in micro- or nanoseconds, or as INT96. A Parquet file whose column holds something else is read by its physical type, as Athena reads it: an INT64 without a logical type as epoch milliseconds, while a string (even an ISO one) or a date fails the query with Athena's `HIVE_BAD_DATA` or `SERIALIZATION_ERROR` (without the file's path). Any other physical type fails the query with DuckDB's cast error. A query that doesn't select such a column is unaffected. In a JSON table, or a delimited-text table read by sniffing, a `timestamp` column keeps the type DuckDB infers, and a `timestamp` partition key keeps its microseconds.

Only the tables a query names get views (by database and name; a name only a string literal or a comment holds doesn't count), since DuckDB binds every view of the batch before the query runs: a table whose view cannot be built (files that do not match its declared format or schema) then fails the queries that read it and no others. A query that reads `information_schema` or is a `SHOW` statement gets a view for every table.

A partitioned table without partition projection is read through the partitions registered for it in Glue, as Athena reads it: each partition from its own location, with its values as the partition keys. The partitions come from `ALTER TABLE ADD PARTITION`, `MSCK REPAIR TABLE` or Glue's `CreatePartition` and `BatchCreatePartition`. A partition without a location of its own is read at `<table location>/key=value/...`. A folder under the table's location that no partition names isn't read, a partition's location may lie outside it, a non-Hive layout (`2026/11/16/`) is read through the partitions added for it, and a table with no partitions registered answers no rows until they are loaded. The partitions are read together with their columns matched by name, so a partition written before a column was added reads NULL for it. A partition value its key's type cannot hold fails the query with Athena's `HIVE_INVALID_PARTITION_VALUE`, and a partition that does not give one value for each key, which Glue refuses on AWS, is not read.

A table whose location holds no data, or only folder markers (keys ending in `/`), answers no rows with its declared columns as their types, as Athena does: its view selects no rows rather than reading the empty location, which DuckDB refuses to bind. Nested and binary columns take the types the engine reads them as (`array<string>` as `VARCHAR[]`, `binary` as `BLOB`). For a table with partition projection, only the objects its read path reaches count. A location holding another glob character (`?`, a bracket or a brace), which Athena does not take in a location, is read as before.

## Partition projection

A Glue table with `projection.enabled` set to `true` is read the way Athena reads it, from its partition layout rather than from its whole location (a [DuckDB workgroup](#duckdb-workgroups) refuses it, as on Athena):

- **Read path**: only the partition folders are read, `<location>/<key>=*/...` in the default `column=value` layout, or the `storage.location.template` with each `${key}` placeholder as a wildcard (one per folder, for a `date` format that holds slashes). Anything else stored under the location, such as query results, is not read as table data.
- **Partition values**: in the default layout, DuckDB's Hive partitioning supplies each key's value, read as text and cast to the key's declared type, so a `string` key holding `2026-11-14` stays a string; a folder whose value the key's type cannot hold (`dt=latest` for a `date`) is not read. A `date` or `timestamp` key whose date projection sets a `format` is parsed with it in either layout (`dt=20261116` for `yyyyMMdd`); a format using pattern letters other than `yyyy`, `yy`, `MM`, `dd`, `HH`, `mm` and `ss` is cast as an ISO value. With a template, the view takes each value from the object's S3 path by matching it against the template, and casts it to the key's declared type. A `date` projection whose `format` holds slashes (`yyyy/MM/dd/HH`, the Firehose layout) spans that many folders behind one placeholder. A repeated placeholder must hold the same value at each occurrence, and an object whose path value does not parse as its key's type is not read.
- **Validation**: as on Athena, a query fails when it leaves an `injected` key without a static equality condition in its `WHERE` clause (`CONSTRAINT_VIOLATION`), or when it reads a table whose template has no placeholder for one of its keys (`INVALID_TABLE_PROPERTY`). Such a table gets no view, so the other tables stay queryable.

Not yet supported:

- Values outside the projection (a date before the range or after `NOW`, an unlisted `enum` value) are read; Athena returns zero rows for them.
- A `date` or `timestamp` key with a `format` other than ISO is not parsed, so its objects are not read.
- The object path backs the template's values but is not exposed: Athena's `"$path"` pseudo-column cannot be selected.

## Hive DDL

Hive DDL runs against the Glue Data Catalog rather than the query engine, as it does on Athena, and its query reports `StatementType` `DDL`:

- `CREATE EXTERNAL TABLE [IF NOT EXISTS]` creates the Glue table: its columns and `PARTITIONED BY` keys, `COMMENT`, `CLUSTERED BY ... INTO n BUCKETS`, `ROW FORMAT DELIMITED` (stored as the `LazySimpleSerDe` parameters Hive uses, `field.delim` and the rest) or `ROW FORMAT SERDE ... WITH SERDEPROPERTIES`, `STORED AS` (`TEXTFILE`, the default, `PARQUET`, `ORC`, `AVRO`, `SEQUENCEFILE`, `RCFILE`, `ION`, or `INPUTFORMAT ... OUTPUTFORMAT ...`), `LOCATION` and `TBLPROPERTIES`. Names are lower-cased and string literals take Hive's backslash escapes, so `FIELDS TERMINATED BY '\t'` stores a tab. `SORTED BY` is kept as the table's sort columns. Every format is registered, but Floci's query engine reads only Parquet, JSON and delimited text (see [Format inference](#format-inference)): an `ORC`, `AVRO`, `ION`, `RCFILE` or `SEQUENCEFILE` table serves other Glue clients, such as Spark on EMR, and Athena queries on it fail. A `CREATE TABLE` without `EXTERNAL` fails unless it creates an Iceberg table (see [Iceberg tables](#iceberg-tables)) or is a `CREATE TABLE AS`, which goes to the query engine.
- `DROP TABLE [IF EXISTS]` removes a Hive table's metadata and leaves its data in S3. An Iceberg table is a managed table, so dropping it deletes the objects under its location too, as Athena does.
- `ALTER TABLE ... ADD [IF NOT EXISTS] PARTITION (...) [LOCATION '...'] [PARTITION ...]` creates the partitions; one without a `LOCATION` is placed at `<table location>/key=value/...`. `ALTER TABLE ... DROP [IF EXISTS] PARTITION (...)[, PARTITION ...]` deletes them. A partition specification has to name every partition key.
- `MSCK REPAIR TABLE` lists the table's location and adds a partition for every Hive-style `key=value/...` folder path that holds an object and has none yet, with that folder, spelled as it is in S3, as the partition's location. A folder name with an invalid escape is skipped. Like Athena it only adds partitions, never removes them.
- `SHOW PARTITIONS` returns one `partition` column, a `key=value[/key=value...]` row per partition, values escaped as Hive escapes folder names.

Without `IF [NOT] EXISTS`, a table or partition that already exists, or does not, fails the query. Other `ALTER TABLE` statements are not supported.

## CREATE TABLE AS

`CREATE TABLE [IF NOT EXISTS] [db.]table [WITH (...)] AS query [WITH [NO] DATA]` writes the query's rows to S3 and creates a Glue table over them, as on Athena:

- `format` is `PARQUET` (the default), `JSON` or `TEXTFILE`. `write_compression` (or `parquet_compression`) is `GZIP` (the default), `ZSTD`, with a `compression_level`, or `NONE`, and for Parquet also `SNAPPY` or `LZ4`. `field_delimiter` sets a text file's one-character delimiter, `\001` by default.
- `external_location` places the table. The location must hold no objects, and a workgroup that enforces its result location refuses the property. Without it the table goes to `tables/<query id>/` under the query's result location.
- `partitioned_by = ARRAY['key', ...]` names the last columns of the query, in order. Each partition is written to its `key=value` folder and registered, up to 100 in one statement.
- Every column needs a name and a type a Hive table holds, so a `timestamp with time zone` or `json` column has to be cast.

A failed statement creates no table, and what it already wrote stays in S3.

With IAM enforcement on, the caller needs `s3:PutObject` on the table's files and on the query's result, and `s3:ListBucket` on the bucket of an `external_location`. A denial fails the query.

Not supported yet, and refused: the formats `ORC`, `AVRO` and `ION`, `bucketed_by`, `table_type = 'ICEBERG'`, an array, map or row column in a `TEXTFILE` table, and a `varbinary` column outside Parquet.

### Query executions and named queries under IAM enforcement

With IAM enforcement on, a request naming a query execution by its `QueryExecutionId` (`GetQueryExecution`,
`GetQueryResults`, `GetQueryRuntimeStatistics`, `StopQueryExecution`) or a named query by its `NamedQueryId`
(`GetNamedQuery`, `UpdateNamedQuery`, `DeleteNamedQuery`) is checked on the workgroup it runs in,
`arn:aws:athena:<region>:<account>:workgroup/<name>`, `primary` for one naming none, as the Service Authorization
Reference gives these actions the workgroup. A query execution is checked on its workgroup in the Region it was
started in, whichever Region the request is sent to, so a grant on another Region's workgroup of the same name does
not reach it and a deny on its own workgroup holds. An id Athena holds none of names no workgroup, and the request is
checked as one naming none.

### Glue permissions under IAM enforcement

Athena runs a DDL statement against the Glue Data Catalog with the caller's identity, so with IAM enforcement on (`floci.services.iam.enforcement-enabled`) a statement of the default catalog also needs the Glue permissions Athena's user guide gives it in [Examples of database and table-level permissions](https://docs.aws.amazon.com/athena/latest/ug/fine-grained-access-to-glue-resources.html). Floci checks each action of the guide's example policy for the statement on each resource of it: the catalog, and the database and table the statement names. For example, `CREATE DATABASE` needs `glue:GetDatabase` and `glue:CreateDatabase`, and `CREATE TABLE` needs `glue:GetDatabase` and `glue:GetDatabases` on the catalog and database, and `glue:GetTables`, `glue:GetTable`, `glue:GetPartitions` and `glue:CreateTable` on the catalog, database and table. The guide's examples are what Floci requires in full, `glue:CreateDatabase` for `MSCK REPAIR TABLE` included, so a policy that grants less is refused even where AWS might allow it. As the guide says, `DROP TABLE` of a table without partitions needs no partition action.

A missing permission does not refuse `StartQueryExecution`. The query starts and fails, as on AWS, with a `StateChangeReason` of `Insufficient permissions to execute the query. ` followed by the denial of the first Glue request refused, for example `User: arn:aws:iam::123456789012:user/analyst is not authorized to perform: glue:GetDatabase on resource: arn:aws:glue:us-east-1:123456789012:catalog because no identity-based policy allows the glue:GetDatabase action `.

A DDL statement also needs `s3:PutObject` on its result object when the query or its workgroup names an output location. It is checked before the statement runs, with the bucket's policy, and a denial fails the query the same way.

The statements checked against Glue are `CREATE DATABASE`, `CREATE [EXTERNAL] TABLE`, `DROP TABLE` and `MSCK REPAIR TABLE`, the ones the guide lists that Floci runs. The guide gives no permissions for `ALTER TABLE ... ADD PARTITION`, `ALTER TABLE ... DROP PARTITION`, `SHOW PARTITIONS`, `VACUUM`, `CREATE TABLE AS`, `SELECT` or other DML, so those are not checked against Glue, and neither are statements in an [S3 Tables catalog](#s3-tables-catalogs). The table of permissions is vendored from the guide's page by `tools/aws/fetch_athena_glue_ddl_permissions.py` and read into the IAM request table by `tools/aws/regen_iam_request_resources.py`.

## Iceberg tables

Athena manages Iceberg tables through AWS Glue's Iceberg REST catalog, which Floci serves (see [Glue's Iceberg REST endpoint](glue.md#iceberg-rest-endpoint)):

- `CREATE TABLE [IF NOT EXISTS] [db.]table (col type [COMMENT '...'], ...) [PARTITIONED BY (col | transform, ...)] LOCATION 's3://...' TBLPROPERTIES ('table_type'='ICEBERG' [, ...])` creates an empty Iceberg v2 table: a Glue table whose `table_type` is `ICEBERG` and whose `metadata_location` names its first metadata file. The partition transforms are `year(ts)`, `month(ts)`, `day(ts)`, `hour(ts)`, `bucket(N, col)` and `truncate(L, col)`, each on the column types Athena lists for it (`year`, `month` and `day` on a date or timestamp, `hour` on a timestamp, `bucket` on an int, bigint, decimal, date, timestamp, string or binary, `truncate` on an int, bigint, decimal or string); `bucket` and `truncate` need a positive width. As on Athena, only Athena's Iceberg table properties are accepted (`format`, `write_compression`, `optimize_rewrite_data_file_threshold`, `optimize_rewrite_delete_file_threshold`, `vacuum_min_snapshots_to_keep`, `vacuum_max_snapshot_age_seconds`, `vacuum_max_metadata_files_to_keep` and `write_data_path_enabled`), and `tinyint`, `smallint` and `char` columns are refused. Floci writes data files as Parquet, so a `format` other than `parquet` is refused. The query reports `StatementType` `DDL`.
- `INSERT INTO`, `UPDATE`, `DELETE FROM` and `MERGE INTO` on an Iceberg table run in the query engine, which attaches Glue's Iceberg REST catalog for the statement, with a token for the calling account and Region that is revoked when the statement ends, and writes the table through it. DuckDB writes the data, delete and manifest files, and each commit moves the Glue table's `metadata_location`, so Spark's `GlueCatalog` and later Athena queries read it.
- `VACUUM [db.]table` expires the snapshots older than `vacuum_max_snapshot_age_seconds` (default 432000, 5 days), except the newest `vacuum_min_snapshots_to_keep` (default 1) of each branch and every tagged snapshot. It then deletes the table's metadata files beyond the newest `vacuum_max_metadata_files_to_keep` (default 100), and every file under the table's location that no remaining snapshot references and that is older than the maximum snapshot age, orphan files included. Files are deleted only from a bucket the calling account owns. While one of Floci's own writes to the table is running, `VACUUM` expires snapshots but leaves the files for its next run; another engine's write still in flight is protected only by the age, as on Athena. A table at a bucket's root has its snapshots expired but no files deleted.
- `DROP TABLE` deletes an Iceberg table's files too (see [Hive DDL](#hive-ddl)).

`CREATE TABLE AS` with `table_type = 'ICEBERG'` and `OPTIMIZE` are not supported yet.

### S3 Tables catalogs

A table bucket integrated with the Glue Data Catalog (see [Glue's catalogs and Amazon S3 Tables](glue.md#catalogs-and-amazon-s3-tables)) is the catalog `s3tablescatalog/<bucket>`, with its namespaces as databases. With that catalog in the query's `QueryExecutionContext` (`{"Catalog": "s3tablescatalog/<bucket>", "Database": "<namespace>"}`), or named in the query (`"s3tablescatalog/<bucket>".<namespace>.<table>`):

- DDL statements run in the context catalog, naming a table `[namespace.]table` as Athena's do. `CREATE DATABASE` creates a namespace, and `CREATE TABLE ... TBLPROPERTIES ('table_type'='iceberg')` an Iceberg table in the bucket; it names no `LOCATION`, since S3 Tables decides where the table lives.
- `SELECT`, `INSERT INTO`, `UPDATE`, `DELETE FROM` and `MERGE INTO` run in the query engine, which attaches each S3 Tables catalog the query names under that name, through Glue's Iceberg REST endpoint with a token for the calling account. A context catalog's namespace resolves names given without one. With no `Database`, the context database is Athena's `default`, so only the names the query qualifies resolve, unless the bucket has a `default` namespace. A write naming `awsdatacatalog.<database>.<table>` writes the default catalog's Iceberg table.
- `information_schema.columns` lists the columns of every table of those catalogs. DuckDB's Iceberg extension knows a table's columns only once a statement has bound the table, so a query that reads `information_schema.columns` first describes each table of the S3 Tables catalogs it attaches; other queries do not.
- `DROP TABLE`, in the context catalog, deletes the table, data and all.

As on Athena, `OPTIMIZE` and `VACUUM` are refused (S3 manages compaction and snapshots), and so are Hive DDL statements. `CREATE TABLE AS` into an S3 Tables catalog is not supported yet.

## Configuration

| Property | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ATHENA_MOCK` | `false` | Set to `true` to disable DuckDB execution: queries immediately succeed with empty results |
| `FLOCI_SERVICES_DUCK_DEFAULT_IMAGE` | `floci/floci-duck:1.2.0` | DuckDB sidecar image pulled on first use; 1.2.0 or later |
| `FLOCI_SERVICES_DUCK_URL` | *(unset)* | Point to an existing floci-duck instance, 1.2.0 or later, and skip container management |
| `FLOCI_SERVICES_DUCK_TOKEN` | *(unset)* | Bearer token floci-duck requires on its SQL endpoints; the managed container is started with it, and an instance at `FLOCI_SERVICES_DUCK_URL` must use the same `FLOCI_DUCK_TOKEN`. Printable ASCII with no whitespace; it travels over plain HTTP, so a remote instance should sit behind TLS or on a trusted network |

## Example: simple query

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Start a query
QUERY_ID=$(aws athena start-query-execution \
  --query-string "SELECT 42 AS answer" \
  --query 'QueryExecutionId' \
  --output text)

# Wait for completion
aws athena get-query-execution --query-execution-id $QUERY_ID

# Get results
aws athena get-query-results --query-execution-id $QUERY_ID
```

## Example: data lake query (S3 + Glue + Athena)

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# 1. Create S3 bucket and upload data
aws s3 mb s3://my-data-lake
echo '{"id":1,"amount":10.0}
{"id":2,"amount":20.0}
{"id":3,"amount":30.0}' | aws s3 cp - s3://my-data-lake/orders/data.json

# 2. Register table in Glue
aws glue create-database --database-input '{"Name":"analytics"}'

aws glue create-table \
  --database-name analytics \
  --table-input '{
    "Name": "orders",
    "StorageDescriptor": {
      "Location": "s3://my-data-lake/orders/",
      "InputFormat": "org.apache.hadoop.mapred.TextInputFormat",
      "OutputFormat": "org.apache.hadoop.hive.ql.io.HiveIgnoreKeyTextOutputFormat",
      "SerdeInfo": {
        "SerializationLibrary": "org.openx.data.jsonserde.JsonSerDe"
      },
      "Columns": [
        {"Name": "id",     "Type": "int"},
        {"Name": "amount", "Type": "double"}
      ]
    }
  }'

# 3. Run Athena query
QUERY_ID=$(aws athena start-query-execution \
  --query-string "SELECT sum(amount) AS total FROM orders" \
  --query-execution-context Database=analytics \
  --query 'QueryExecutionId' \
  --output text)

# 4. Poll until done
while true; do
  STATE=$(aws athena get-query-execution \
    --query-execution-id $QUERY_ID \
    --query 'QueryExecution.Status.State' \
    --output text)
  [ "$STATE" = "SUCCEEDED" ] && break
  [ "$STATE" = "FAILED" ] && echo "Query failed" && exit 1
  sleep 1
done

# 5. Fetch results
aws athena get-query-results --query-execution-id $QUERY_ID
```

## Shared sidecar with S3 Select

The floci-duck sidecar is shared between Athena and S3 Select. Once started, such as by the first Athena query, it also runs the `SelectObjectContent` queries over CSV and JSON that the [engine table](s3.md#execution-modes) gives it. The built-in Java evaluator runs the others, every query over a BZIP2 object among them, and all CSV and JSON queries while the sidecar is not running. Parquet always requires the sidecar, and an S3 Select query over Parquet starts it.

See [S3 Select](s3.md#s3-select) for the supported SQL.

## Mock mode

Set `FLOCI_SERVICES_ATHENA_MOCK=true` to skip DuckDB entirely for Athena. In this mode queries transition to `SUCCEEDED` immediately with an empty result set, useful for unit tests that only exercise the Athena state machine, not the query results.

`CREATE DATABASE`, the [Hive DDL](#hive-ddl) statements and an Iceberg `CREATE TABLE` still change the Glue catalog in mock mode, and `SHOW PARTITIONS` still returns its rows, since none of them needs the sidecar. Writes to an Iceberg table and `VACUUM` need it, so they succeed without effect.

In mock mode Athena queries do **not** start the sidecar. S3 Select then uses the Java evaluator for CSV and JSON until something else starts it, such as an S3 Select query over Parquet, which mock mode does not affect. When `FLOCI_SERVICES_DUCK_URL` points to a running floci-duck instance, S3 Select uses that one.
