# AWS Database Migration Service (DMS)

**Protocol:** AWS JSON 1.1  
**Signing name:** `dms`

Floci emulates the replication subnet group, endpoint, replication instance and
replication task lifecycles, certificates and DMS Serverless replication configs, which is what
`aws_dms_replication_subnet_group`, `aws_dms_endpoint`, `aws_dms_s3_endpoint`,
`aws_dms_replication_instance`, `aws_dms_replication_task`, `aws_dms_certificate` and `aws_dms_replication_config` need to plan, apply and destroy. Subnets are resolved against
the emulated EC2 service, so the VPC and Availability Zones a group reports are the ones
those subnets actually have. Full-load migrations from RDS or Aurora PostgreSQL to
Amazon Redshift run through S3 CSV staging and `COPY`; other engine pairs remain
control-plane state.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateReplicationSubnetGroup` | Creates a replication subnet group from existing EC2 subnets. |
| `DescribeReplicationSubnetGroups` | Lists replication subnet groups, optionally filtered by identifier. |
| `DeleteReplicationSubnetGroup` | Deletes the specified replication subnet group. |
| `ListTagsForResource` | Lists the tags on one or more DMS resource ARNs. |
| `AddTagsToResource` | Merges tags into the resource, overwriting by key. |
| `RemoveTagsFromResource` | Removes the named tag keys from the resource. |
| `CreateEndpoint` | Creates a source or target endpoint; secret members are accepted and never returned. |
| `DescribeEndpoints` | Lists endpoints, filtered by `endpoint-arn`, `endpoint-type`, `endpoint-id` or `engine-name`. |
| `ModifyEndpoint` | Updates an endpoint; settings structures merge unless `ExactSettings` is true. |
| `DeleteEndpoint` | Deletes an endpoint that no replication task uses. |
| `CreateReplicationInstance` | Creates a replication instance, `available` immediately. |
| `DescribeReplicationInstances` | Lists replication instances, filtered by `replication-instance-arn`, `replication-instance-id`, `replication-instance-class` or `engine-version`. |
| `ModifyReplicationInstance` | Updates a replication instance, applied immediately. |
| `DeleteReplicationInstance` | Deletes a replication instance that no replication task uses. |
| `CreateReplicationTask` | Creates a replication task between two existing endpoints on an existing instance, `ready` immediately. |
| `DescribeReplicationTasks` | Lists replication tasks, filtered by `replication-task-arn`, `replication-task-id`, `migration-type`, `endpoint-arn` or `replication-instance-arn`. |
| `ModifyReplicationTask` | Updates a replication task that is not running. |
| `DeleteReplicationTask` | Deletes a replication task that is not running. |
| `StartReplicationTask` | Starts a task: `running`, or `starting` while a migration worker loads its tables. |
| `StopReplicationTask` | Stops a running task: `stopped`, through `stopping` while a migration worker is loading. |
| `CreateReplicationConfig` | Creates a DMS Serverless replication config between two existing endpoints; its replication is `created`. |
| `DescribeReplicationConfigs` | Lists replication configs, filtered by `replication-config-arn` or `replication-config-id`. |
| `ModifyReplicationConfig` | Updates a replication config whose replication is not running. |
| `DeleteReplicationConfig` | Deletes a replication config whose replication is not running. |
| `DescribeReplications` | Lists the replication of each config, filtered by `replication-config-arn` or `replication-config-id`. |
| `StartReplication` | Moves a config's replication to `running`. |
| `StopReplication` | Moves a running replication to `stopped`. |
| `ReloadTables` | Loads named tables of a `running` task again. |
| `DescribeTableStatistics` | Lists the statistics of each table a task's latest run selected, filtered by `schema-name`, `table-name` or `table-state`. |
| `ImportCertificate` | Imports a PEM certificate or an Oracle wallet. |
| `DescribeCertificates` | Lists certificates, filtered by `certificate-arn` or `certificate-id`. |
| `DeleteCertificate` | Deletes a certificate that no endpoint uses. |
<!-- floci:actions:end -->

## Behaviour

- The identifier is stored as a lowercase string, as AWS does, so a group created as
  `MyGroup` is described and deleted as `mygroup`.
- `ReplicationSubnetGroupIdentifier` must not be `default` and is limited to 255
  alphanumeric characters, periods, underscores, or hyphens.
- A group must cover at least two Availability Zones. Fewer returns
  `ReplicationSubnetGroupDoesNotCoverEnoughAZs`, as AWS does.
- Subnets must exist and must all belong to one VPC. Otherwise `InvalidSubnet`.
- `SubnetGroupStatus` is immediately `Complete`, every subnet reports `Active`,
  `SupportedNetworkTypes` is `["IPV4"]`, and `IsReadOnly` is always `false`: a read-only
  group is one DMS manages for a zero-ETL integration, which Floci does not emulate.
- The `default` group is synthesised from the region's default-VPC subnets, and only
  exists once `CreateReplicationInstance` has put an instance in it (an instance created
  without `ReplicationSubnetGroupIdentifier`, or naming `default` explicitly, which is
  accepted whenever the region has default subnets), as AWS creates it the first time it
  is needed.
  Until then it is neither listed nor found by the filter. Unlike AWS, it disappears again
  once no instance in the region uses it.
- `DescribeReplicationSubnetGroups` supports the `replication-subnet-group-id` filter.
  A filter naming a group that does not exist returns `ResourceNotFoundFault`, which is
  how Terraform detects a group deleted outside its state.
- `DescribeReplicationSubnetGroups` paginates on `MaxRecords` and `Marker`. `MaxRecords`
  defaults to 100 and must be between 20 and 100; a value outside that range is rejected
  with `InvalidParameterValueException` rather than clamped, as AWS does. Results are
  ordered by identifier and `Marker` is an opaque cursor that resumes after the last item
  of the page, so a page stays resumable across groups created or deleted between
  requests. `Marker` is returned
  only when a further page exists, never on the last one.
- `ReplicationSubnetGroupDescription` is required, must not be blank, and must contain only
  printable characters. A control character such as `0x01` returns
  `InvalidParameterValueException`.
- A member of the wrong JSON type returns `SerializationException`, as AWS does, rather than
  being coerced. That covers a `Tags` entry whose `Value` is an object, a filter whose
  `Values` is not a list, a non-string element in `ResourceArnList`, `SubnetIds` or
  `TagKeys`, and a non-string identifier. An absent member is still a parameter error,
  not a serialization one.
- Groups are scoped per account and Region and persist through `StorageFactory`.

### Endpoints, replication instances, replication tasks, replication configs and certificates

- Each resource gets an ARN of the form `arn:aws:dms:<region>:<account>:<type>:<id>`, where
  `<type>` is `endpoint`, `rep`, `task`, `replication-config` or `cert` and `<id>` is 26 characters of the base32
  alphabet, or the request's `ResourceIdentifier` when one is given. Update and delete
  calls address the resource by that ARN.
- Identifiers must begin with a letter, contain only ASCII letters, digits and hyphens,
  and not end with a hyphen or contain two consecutive hyphens (63 characters for an
  instance, 255 otherwise). A replication instance identifier is stored lowercase, as AWS
  documents; endpoint and task identifiers keep their case. A duplicate identifier returns
  `ResourceAlreadyExistsFault`.
- A describe whose `Filters` match nothing returns `ResourceNotFoundFault`, which the
  Terraform provider reads as "gone". Without filters, no resources is an empty list.
  Filter values compare case-insensitively. Describes paginate on `MaxRecords` and
  `Marker` as subnet groups do.
- **Endpoints** are `active` from creation. `EndpointType` is accepted lowercase and returned
  uppercase (`SOURCE`, `TARGET`), as AWS does. `SslMode` defaults to `none`. Engine settings
  structures (`MySQLSettings`, `S3Settings` and the rest) are stored as sent and returned
  as stored, except that every member the DMS model types as a secret (`Password`,
  `SaslPassword`, `AuthPassword` and so on) is dropped, because DMS never returns them.
  The top-level `Password` is never returned either, but it is kept with the endpoint, so that
  a migration worker can sign in with it.
  `ModifyEndpoint` merges a settings structure into the stored one member by member, or
  replaces it when `ExactSettings` is true.
- **Replication instances** are `available` from creation and stay so through a modify. A
  named `ReplicationSubnetGroupIdentifier` must exist (otherwise `ResourceNotFoundFault`)
  and is returned as the full `ReplicationSubnetGroup` structure; without one the instance
  reports the `default` group. Defaults: `AllocatedStorage` 50, `EngineVersion` `3.5.4`,
  `PubliclyAccessible` true, `MultiAZ` false, `AutoMinorVersionUpgrade` true,
  `NetworkType` `IPV4`, `AvailabilityZone` `<region>a`. `ModifyReplicationInstance` applies
  every change at once whatever `ApplyImmediately` says.
- **Replication tasks** need existing source and target endpoints and an existing instance
  (otherwise `ResourceNotFoundFault`). `TableMappings` and `ReplicationTaskSettings` must be
  JSON objects and are returned exactly as sent. Create and modify check both as described in
  [Running replication tasks](#running-replication-tasks), so mappings with no selection rule
  or a setting out of range return `InvalidParameterValueException`. A task is `ready` from creation;
  `StartReplicationTask` makes it `running` and `StopReplicationTask` makes it `stopped`
  with `StopReason` `Stop Reason NORMAL`. See [Running replication tasks](#running-replication-tasks).
  Stopping a task that is not running returns `InvalidResourceStateFault` with "is
  currently not running", the message the Terraform provider treats as already stopped.
  Starting, modifying or deleting a task that is `starting`, `running` or `stopping` returns
  `InvalidResourceStateFault`. `StartReplicationTask` given both `CdcStartPosition` and
  `CdcStartTime` returns `InvalidParameterValueException`, as the API reference says.
- **Replication configs** need existing source and target endpoints (otherwise
  `ResourceNotFoundFault`) and a `ComputeConfig` (a structure) with `MaxCapacityUnits`, the one DCU member AWS requires; `ModifyReplicationConfig` needs it whenever it gives a `ComputeConfig`. The config's `ReplicationSubnetGroupId` must name an
  existing group or `default`; `AvailabilityZone` is refused when `MultiAZ` is true. `TableMappings`, `ReplicationSettings` and `SupplementalSettings`
  must be JSON objects and are returned exactly as sent. A modify merges the `ComputeConfig` it gives into the saved one, so members it leaves out keep their values; `ReplicationSubnetGroupId` is stored and
  returned in lowercase. Its members must have their modelled types (integer capacity units,
  boolean `MultiAZ`, list of strings `VpcSecurityGroupIds`, string for the rest), else
  `SerializationException`. `StartReplication` given both `CdcStartPosition` and `CdcStartTime`
  returns `InvalidParameterValueException`.
  Each config has one replication, read through `DescribeReplications`: `created` from
  creation, `running` after `StartReplication` (`start-replication`, `resume-processing` or
  `reload-target`), `stopped` after `StopReplication`. `ProvisionData.ProvisionState` is `provisioned` while running and
  `deprovisioned` otherwise. Stopping a replication that is not running, or modifying or
  deleting a config whose replication is running, returns `InvalidResourceStateFault`.
- **Certificates** are imported from `CertificatePem` or `CertificateWallet`; a request with
  neither returns `InvalidParameterValueException`. A PEM is parsed as an X.509 certificate,
  so `ValidFromDate`, `ValidToDate` and `SigningAlgorithm` are the certificate's own, and
  `KeyLength` is reported for an RSA key only, as AWS does. A PEM that holds no certificate,
  a blank one included, returns `InvalidCertificateFault`. For a bundle, the first
  certificate is the one described. A wallet is stored and returned as sent; given both a
  PEM and a wallet, AWS keeps only the PEM, and so does Floci. `CertificateOwner` is the
  caller's account. Deleting a certificate that an endpoint's `CertificateArn` names returns
  `InvalidResourceStateFault`, and `DeleteCertificate` given anything other than a
  certificate ARN returns `InvalidParameterValueException`. These behaviours were checked
  against a live AWS account.
- Deleting an endpoint or instance that a task or replication config references, or a subnet group that an
  instance or replication config uses, returns `InvalidResourceStateFault`. A delete returns the resource with
  status `deleting`, and it is gone from the next describe.

### Tagging

`Tags` on every create are stored with the resource, and the tagging trio works against
the resource's ARN. For a subnet group that is
`arn:aws:dms:<region>:<account>:subgrp:<identifier>`; DMS does not return that ARN from
`DescribeReplicationSubnetGroups`, so Terraform builds it client side and Floci parses it
back the same way. Endpoints, instances, tasks, replication configs and certificates are tagged through the ARN their create
returned.

- `AddTagsToResource` merges by key, so re-tagging an existing key overwrites its value.
- `RemoveTagsFromResource` removes the named keys and ignores keys that are not present.
- `ListTagsForResource` accepts either `ResourceArn` or `ResourceArnList`. Each returned
  tag carries its `ResourceArn` only for the `ResourceArnList` form, which is the form
  AWS documents it on.
- Tag keys are 1 to 128 characters, values at most 256, and neither may start with `aws:`
  or `dms:`.
- With [IAM enforcement](iam.md#iam-enforcement-mode) on, a resource's stored tags fill
  `aws:ResourceTag/<key>` and the key the DMS User Guide names after its resource type,
  `dms:{resource type}-tag/{tag key}`: `dms:endpoint-tag/<key>`, `dms:rep-tag/<key>` for a
  replication instance, `dms:task-tag/<key>`, `dms:cert-tag/<key>` and `dms:subgrp-tag/<key>`,
  for the five types Floci serves. The Service Reference names such a key for the other DMS types
  too (`dms:data-provider-tag/<key>` and the rest), which Floci does not serve, so those keys hold
  nothing. `dms:req-tag/<key>`, the tags a request applies, is not read yet.
- An ARN that is unparseable, names a different DMS resource type, names another account
  or Region, or names a group that does not exist returns `ResourceNotFoundFault`. Tagging
  is not a cross-account or cross-Region operation on AWS and is not one here either.
- Deleting a resource deletes its tags with it.

### IAM enforcement

With IAM enforcement on, each action is checked on the resources the AWS Service Authorization
Reference lists for it, read from the request. The reference ends each DMS type's ARN format in a
wildcard where the resource goes (`arn:aws:dms:<region>:<account>:endpoint:*`); the DMS User Guide
gives what goes there (`arn:aws:dms:region:account number:resourcetype:resourcename`), and Floci
reads each format that way. So a request naming an endpoint, a replication instance or a task by its
ARN, and the tagging calls, are checked on that ARN. A request naming a resource by its identifier
is checked on the resource Floci finds under it: an endpoint's, an instance's or a task's ARN ends
in an id DMS mints, not in the identifier, and a subnet group's ends in its identifier. A create of
an endpoint, a replication instance or a certificate is checked with that id open (`rep:*`), as AWS
answers it with an ARN its request does not give; a subnet group or event subscription create is
checked on the name its request gives, which its ARN ends in. An identifier that names nothing Floci
holds, such as the new name a modify gives, is checked on the ARN it would give. A request leaving
out an optional ARN, such as a `CreateEndpoint` with no `CertificateArn`, names the certificate DMS
uses for one naming none, and DMS has none; a replication instance whose create names no subnet
group is checked on the account's `default` subnet group, which DMS puts it in. A condition on
`aws:ResourceTag` reads the tags of an endpoint, an instance, a task, a certificate or a subnet group.

### Running replication tasks

Floci moves data for a task through a migration worker for its pair of source and target
engines. Two pairs have one: a PostgreSQL source and a MySQL or MariaDB source, each with a
Redshift target (see the sections below). Every other pair takes the first path below.

- **A task no worker supports** goes straight to `running` and stays there until
  `StopReplicationTask` makes it `stopped`. It reports no `ReplicationTaskStats` and no table
  statistics.
- **A task a worker supports** is `starting` and then `running` while its tables load in the
  background.
  - A `full-load` task that has loaded every table it selects is `stopped` with
    `Stop Reason FULL_LOAD_ONLY_FINISHED`, even when some tables failed to load. A
    `full-load-and-cdc` task stays `running` after its full load, and a `cdc` task loads
    nothing. A worker that replicates changes (see
    [PostgreSQL changes to Redshift](#postgresql-changes-to-redshift) and
    [MySQL and MariaDB changes to Redshift](#mysql-and-mariadb-changes-to-redshift)) keeps
    applying them until the task is stopped; any other worker leaves such a task `running`
    without moving a change.
  - A failure the task cannot get past, such as an unreachable source, makes it `failed` with
    `Stop Reason FATAL_ERROR` and the cause in `LastFailureMessage`.
  - `StopReplicationTask` makes it `stopping` until the table being loaded is abandoned, and
    then `stopped` with `Stop Reason NORMAL`. That table reports `Table cancelled`. A stop
    that is accepted ends the task this way even when its load finishes or fails meanwhile.
  - `ReplicationTaskStats` reports `FullLoadProgressPercent`, `TablesQueued`, `TablesLoading`,
    `TablesLoaded`, `TablesErrored`, `ElapsedTimeMillis`, `FreshStartDate`, `StartDate`,
    `StopDate`, `FullLoadStartDate` and `FullLoadFinishDate`.
  - `start-replication` and `reload-target` load every table again. `resume-processing` keeps
    the tables an earlier run completed and loads the rest, and starts a task that never ran
    afresh. Tables the mappings no longer select are dropped from the statistics. A task whose
    `TargetMetadata.TargetSchema` or transformation rules changed since its last run cannot
    resume, as its tables are in the old schema or under old names: it returns
    `InvalidResourceStateFault` and needs `reload-target`.
  - `ReloadTables` loads the named tables again, with the task's `TargetTablePrepMode`, and
    only a `running` task takes it: any other returns `InvalidResourceStateFault`. Each named
    table the task has statistics for reports `Table is being reloaded` and
    `FullLoadReloaded` `true` at once. Tables named while the full load runs are loaded after
    it; once it is over, the reload runs on its own and the task stays `running`. A stop
    before a table is reloaded leaves it `Table cancelled`. Tables the mappings do not select
    are not loaded. A table with statistics that its reload pass does not load, such as one the
    source no longer has, reports `Table error`. `TablesToReload` must name at least one table.
    `ReloadOption` `validate-only` changes nothing, as data validation is not run, and a task no
    worker supports accepts `ReloadTables` without loading anything.
  - A task that a restart of Floci leaves `starting` or `running` runs again as
    `resume-processing` would run it, and one left `stopping` is `stopped`, with the table it
    was loading reported as `Table cancelled`. A reload the restart interrupted runs again.

Table mappings are checked when the task is created or modified, and read when it starts.
- A table is selected when an `include` or `explicit` selection rule names it and no `exclude`
  rule does.
- Names compare case-sensitively, and `table-type` (`table`, `view` or `all`) decides whether
  views are selected.
- In `include` and `exclude` rules, `%` matches any run of characters and `_` matches any
  single character. An `explicit` rule names one table, so `%` is refused in it and `_` stands
  for itself.

From `ReplicationTaskSettings` the run reads these members:
- `FullLoadSettings.TargetTablePrepMode`. The DMS User Guide gives no default; Floci uses
  `DROP_AND_CREATE`, which is what the `CreateReplicationTask` example in the API reference
  reports for a task created without settings.
- `FullLoadSettings.MaxFullLoadSubTasks`, default 8, at most 49.
- `FullLoadSettings.CommitRate`, default 10000, at most 50000.
- `TargetMetadata.TargetSchema`, where an empty value keeps the source schema.
- `TargetMetadata.LobMaxSize`, in kilobytes, default 32, at most 102400. It sizes the columns LOBs become on a
  target without LOB types; 0 leaves only the target's own limit.
- `ErrorBehavior.RecoverableErrorCount` (default -1), `RecoverableErrorInterval` (default 5 seconds),
  `RecoverableErrorThrottling` (default `true`), `RecoverableErrorThrottlingMax` (default 1800 seconds)
  and `RecoverableErrorStopRetryAfterThrottlingMax` (default `true`), for a lost binary log connection
  of a MySQL or MariaDB source.

`DescribeTableStatistics` returns the statistics of each table the latest run selected, ordered
by schema and table name. It takes the `schema-name`, `table-name` and `table-state` filters and
paginates on `Marker` and `MaxRecords`, which defaults to 100 and must be between 20 and 500.
`TableState` uses the values AWS documents: `Before load`, `Full load`, `Table completed`,
`Table cancelled`, `Table error` and `Table is being reloaded`, which counts in
`TablesLoading`. A task that never ran through a worker has none, and an ARN
naming no task returns `ResourceNotFoundFault`. The change counters (`Inserts`, `Updates`,
`AppliedInserts` and the rest) stay 0 until changes are replicated, and `ValidationState` is
`Not enabled`.

### PostgreSQL to Redshift full load

For `postgres` and `aurora-postgresql` sources paired with a `redshift` target:

- Source `ServerName` and `Port` resolve to a local RDS instance or Aurora cluster; target
  `ServerName` resolves to a Redshift cluster or Serverless workgroup in the task's account
  and Region. Both endpoints accept `Username` and `Password` or
  `SecretsManagerSecretId` with `SecretsManagerAccessRoleArn`.
- Each selected table is prepared in `TargetMetadata.TargetSchema` (or its source schema)
  using `TargetTablePrepMode`, streamed from PostgreSQL via `COPY ... TO STDOUT`, staged
  to S3 under `RedshiftSettings.BucketName` and `BucketFolder` split at `MaxFileSize`
  (gzipped when the `compressCsvFiles` extra connection attribute is enabled, the default),
  loaded into Redshift via `COPY` with `EmptyAsNull`, `TruncateColumns`, `TrimBlanks`,
  `AcceptAnyDate`, `DateFormat`, and `TimeFormat`, and deleted from S3 once `COPY` finishes.
- When IAM enforcement is enabled, `ServiceAccessRoleArn` must trust `dms.amazonaws.com`
  and allow `s3:ListBucket`, `s3:PutObject`, `s3:GetObject`, and `s3:DeleteObject` on the
  staging bucket and objects.

### PostgreSQL changes to Redshift

A `cdc` or `full-load-and-cdc` task from a `postgres` or `aurora-postgresql` source to a `redshift`
target replicates the changes made to the source, after the full load for `full-load-and-cdc`:

- The source needs `wal_level = logical`, which `rds.logical_replication` turns on in RDS. A task on
  a source without it fails with `Stop Reason FATAL_ERROR` and says so in `LastFailureMessage`.
- Floci reads changes through a `pgoutput` logical replication slot and a publication of the
  selected tables, both named after the task and created in the source database before the full
  load, so no change made during the load is lost. A source endpoint's `PostgreSQLSettings.SlotName`
  names a slot to read instead; Floci creates it when the task has no `CdcStartPosition`, and
  never drops it. Any other slot and the publication are dropped by `DeleteReplicationTask`.
  `PluginName` is not read: Floci always decodes with `pgoutput`.
- Whole source transactions are applied together. The net change of each row in a batch is staged
  as CSV in S3, loaded into a work table with `COPY`, and applied in one Redshift transaction:
  rows with a changed key are deleted and inserted again, and deleted keys are deleted. Only then
  does the slot move past the batch, so a restart resumes at the first batch the target did not
  confirm, and a batch applied twice leaves the same rows.
- `DescribeTableStatistics` counts `Inserts`, `Updates` and `Deletes` as the source made them,
  with the matching `Applied` counters; a table that had no row yet is `Table completed`.
  `RecoveryCheckpoint` on the task is the log position the slot has confirmed.
- `CdcStartPosition` is a log sequence number such as `0/16B3748`. As AWS requires for PostgreSQL,
  the slot must already exist and be named in `SlotName`; the task starts at the position when it
  is not behind the slot's own, and fails otherwise. `CdcStartTime` fails the task, as AWS does not
  support it for a PostgreSQL source.
- `CdcStopPosition` is `server_time:2018-02-09T12:12:12` or `commit_time:2018-02-09T12:12:12`, in UTC.
  The task is `stopped` with `Stop Reason STOPPED_AT_SERVER_TIME` once Floci's clock reaches the
  time, or `Stop Reason STOPPED_AT_COMMIT_TIME` before the first transaction committed after it.
- `ReloadTables` on a running task loads the tables again and then goes on with the changes.
- After a restart of Floci, a `running` task resumes from the slot's confirmed position. When the
  slot is gone from the source the task fails; start it again with `reload-target`.
- A table without a primary key on the source is loaded but its changes are not replicated, which
  is logged: PostgreSQL refuses updates and deletes of a published table that has no key. A table
  whose key column a transformation rule removes is treated the same way.
- `TRUNCATE` empties the target table. DDL changes are not replicated, so `Ddls` stays 0.
- A table that failed its full load is skipped by the changes. A partitioned table is published through its root.
  Each task owns a publication named after the task, so tasks sharing a `SlotName` do not drop each other's tables.
- A TOASTed value an update leaves unchanged is taken from the target row the update replaces, never from the
  source, so a stopped task holds no change committed after its stop position.
- A NULL value is replicated as NULL whatever `EmptyAsNull` is set to.
- The task records `RecoveryCheckpoint` as soon as it creates its slot. A restarted task without one creates the
  slot; with one, a missing slot fails the task.
- Each batch records, in the same Redshift transaction as its changes, the position its changes end at in an
  `awsdms_txn_state` control table. It lives in `ControlTablesSettings.ControlSchema`, which is created when missing,
  or in `public` when none is set. Its columns are Floci's own (`task_arn`, `checkpoint`), not those AWS DMS writes
  when `TaskRecoveryTableEnabled` is set, and it is kept whatever that setting is. After a restart, a transaction the
  target already holds is not applied again. A resumed task finds its position in the control table of any schema,
  so changing `ControlSchema` keeps it, and moves it into the current one. A table's change counters are saved with the position they count
  through, so no change is counted twice or left uncounted.
- Each batch's changed rows are loaded into an `awsdms_changes...` work table in the table's target schema, which is
  dropped when the batch ends.

### MySQL and MariaDB to Redshift full load

For `mysql`, `mariadb` and `aurora` (Aurora MySQL) sources paired with a `redshift` target,
the load runs as it does for PostgreSQL, with these differences:

- Source `ServerName` and `Port` resolve to a local RDS MySQL or MariaDB instance or an Aurora
  MySQL cluster. Credentials come from `Username` and `Password`, or from
  `MySQLSettings.SecretsManagerSecretId` with `SecretsManagerAccessRoleArn`. `DatabaseName` is
  not needed: a MySQL database is a schema in the table mappings, so DMS reads any database
  the mappings select. The user needs only `SELECT` on the selected tables.
- Floci signs in to MySQL over TLS, so the password is never sent through the unauthenticated
  RSA key exchange `caching_sha2_password` uses without it. MariaDB signs in with
  `mysql_native_password`, which never sends the password, so its connection is not encrypted.
- Types follow "Source data types for MySQL" in the DMS User Guide: `BIGINT UNSIGNED` becomes
  `UINT8` and then `NUMERIC(20,0)`, `TIME` a string, `ENUM` a `WSTRING` sized to its longest
  value, `SET` one sized to all its values and their commas, `JSON` a `CLOB`, `BIT(1)` a
  `BOOLEAN` and a wider `BIT` bytes. A `DECIMAL` wider than 38 digits becomes a string.
- `SMALLINT UNSIGNED` and `INT UNSIGNED` are created as `INT4` and `INT8` on Redshift. The
  guide gives `INT2` and `INT4`, which cannot hold their upper half, so a valid value would
  fail its table.
- Rows are read one at a time from the server. Binary strings and spatial values are written
  in hex, so a `BYTES` column is created twice as wide on Redshift, as the guide sizes a
  `BLOB`. A `BYTES` value over 32767 bytes, such as a large `BLOB`, does not fit Redshift's
  widest `VARCHAR` as hex and fails its table. `TIMESTAMP` values are converted to UTC and
  `DATETIME` values are copied as stored.
- A zero date such as `0000-00-00`, or a date in year 0, which Redshift cannot hold, becomes
  `NULL`, as the guide says DMS records it. Date and time columns therefore accept `NULL` on
  Redshift even when the source declares them `NOT NULL`.
- A `JSON`, `MEDIUMTEXT`, `LONGTEXT`, `MEDIUMBLOB` or `LONGBLOB` value longer than the column
  `TargetMetadata.LobMaxSize` sizes is truncated to fit, as DMS does in limited LOB mode.
- Invisible columns are not migrated, as in DMS. Neither are the `AUTO_INCREMENT` attribute
  and indexes other than the primary key.

### MySQL and MariaDB changes to Redshift

A `cdc` or `full-load-and-cdc` task from a `mysql`, `mariadb` or `aurora` (Aurora MySQL) source
to a `redshift` target replicates changes from the source's row-based binary log, after the full
load for `full-load-and-cdc`:

- The source needs `log_bin = ON`, `binlog_format = ROW`, `binlog_row_image = FULL` and
  `server_id >= 1`, with `REPLICATION CLIENT` and `REPLICATION SLAVE` privileges on the user.
  A task on a source missing any of these fails with `Stop Reason FATAL_ERROR` and reports the
  cause in `LastFailureMessage`. Both `binlog_checksum = NONE` and `CRC32` are accepted. As in
  AWS DMS, compressed binary logs (`binlog_transaction_compression = ON` on MySQL,
  `log_bin_compress = ON` on MariaDB) are not read, and the task fails on a source using them.
  The binary log of a MySQL source is read over TLS, like its full load.
- A dropped binary log connection is opened again from the end of the last whole transaction
  read, as the task's `ErrorBehavior` settings say: after `RecoverableErrorInterval` seconds, then
  twice as long each time up to `RecoverableErrorThrottlingMax` while `RecoverableErrorThrottling` is
  on. The task fails after `RecoverableErrorCount` attempts, 9 for the default of -1 as in AWS DMS, or
  after the attempt that waited the maximum unless `RecoverableErrorStopRetryAfterThrottlingMax` is
  `false`. The count starts again only once a whole transaction was read or the source had nothing
  more to send. An error the source reports fails the task at once.
- For `full-load-and-cdc`, Floci records the current binary log position before the full load
  begins (using `SHOW BINARY LOG STATUS` on MySQL 8.4+ or `SHOW MASTER STATUS` on MySQL 8.0 and
  MariaDB), so no change committed during the full load is lost.
- Whole transactions are applied together through the same S3 CSV staging, work table, and
  `awsdms_txn_state` control table path used for PostgreSQL CDC. A resumed task skips any
  transaction the target already committed.
- `CdcStartPosition` accepts `<file>:<position>` (such as `mysql-bin-changelog.000024:373`), a
  DMS checkpoint string (`checkpoint:V1#...#<file>:<position>:...`), or an ISO-8601 UTC timestamp
  (such as `2018-03-08T12:12:12`). `CdcStartTime` scans from the first retained binary log file
  and skips transactions committed before that time (at second precision).
- `CdcStopPosition` supports `server_time:<timestamp>` and `commit_time:<timestamp>` in UTC,
  stopping with `Stop Reason STOPPED_AT_SERVER_TIME` or `Stop Reason STOPPED_AT_COMMIT_TIME`.
- `RecoveryCheckpoint` is stored as `<file>:<position>`. When resuming a task or starting from a
  `CdcStartPosition` whose binary log file has been purged from the source, the task fails with
  `Stop Reason FATAL_ERROR`; start it again with `reload-target`.
- Invisible columns and columns removed by transformation rules are mapped by physical
  `ORDINAL_POSITION` so row events stay aligned. `ENUM` and `SET` values are decoded from
  `COLUMN_TYPE`.
- Every table map in the binary log is checked against the column layout read from the source:
  its column count and types, and its column names when the source sets
  `binlog_row_metadata = FULL`. After a DDL statement naming a replicated table, or a table map
  that no longer matches, Floci reads the layout from the source again. A table map that still
  does not match, as when the task reads past an `ALTER TABLE` the source has since undone or
  changed again, fails the task with `Stop Reason FATAL_ERROR`, and so does a change to a table
  that no longer has a column the task replicates, or whose replicated column changed to or from a
  binary or `BIT` type; start it again with `reload-target`. After any other type change the value is
  written as its new type reads, so a `CHAR` column changed to an `ENUM` still replicates labels. A new
  source column is not added to the target. Set `binlog_row_metadata = FULL` so a column renamed
  without a type change is detected exactly.
- `TRUNCATE TABLE` empties the target table. Other DDL statements are not replicated, so `Ddls`
  stays 0. A table without a primary key on the source (or whose key column a transformation rule
  removes) is loaded but its changes are skipped and logged.

### Transformation rules

A Redshift full load applies the `transformation` rules of `TableMappings` to the target, for
both the PostgreSQL and the MySQL and MariaDB sources:

- `rename`, `convert-lowercase`, `convert-uppercase` and the `add-`, `remove-` and
  `replace-` prefix and suffix actions rename schemas, tables and columns. `remove-column` and
  `include-column` choose the columns that reach the target, `add-column` adds one, and
  `change-data-type` sets a column's type on Redshift. Of several rules that change the same
  thing, the one with the higher `rule-id` wins.
- `DescribeTableStatistics` keeps reporting each table under its source schema and name.
- `TargetMetadata.TargetSchema`, when set, replaces the schema of every target table that a
  schema rule does not rename: as the guide says, a schema-rename transformation rule takes
  precedence over the setting.
- Two source tables that load into one target table are refused, and the task fails before
  anything is written.
- `define-primary-key` sets the primary key of the target table, in the order its `columns`
  gives, naming each column by its source name or its name on the target. Of several rules for
  one table the higher `rule-id` wins, and a column the target table does not have fails the
  task. Redshift does not enforce a key and a PostgreSQL-backed table cannot say so, so the key
  is recorded as the table's comment and no constraint is created: rows that repeat a key still
  load. The comment is written only on a table this run creates: `DO_NOTHING` and
  `TRUNCATE_BEFORE_LOAD` leave an existing table's metadata alone. A `primary-key-def` whose
  `origin` is `unique-index` defines a unique index, not the key, so it is ignored and the
  source's key stays. A key taken from the source stays a `PRIMARY KEY`. Without such a rule, a table that
  loses a primary key column to `remove-column` is created without a primary key, since the
  remaining columns need not identify a row.
- A table the rules leave with no column to read fails the task before anything is written.
- `add-before-image-columns`, the data-masking actions and tablespace rules are accepted and
  change nothing a full load writes.
- **An `add-column` rule with an `expression` fails the task.** Floci does not evaluate
  expressions, and loading `NULL` in their place would pass for success. Without an
  `expression`, the added column is created and holds `NULL`.

## Limitations

- **Serverless replications do not run a migration.** `StartReplication` moves a config's replication to
  `running` and it stays so until stopped; only replication tasks use migration workers.
- **Only RDS/Aurora PostgreSQL, MySQL and MariaDB to Redshift tasks move data.** Other source
  and target pairs have no migration worker yet, so a started task stays `running` until stopped
  and has no `ReplicationTaskStats` or table statistics.
- **A MySQL source endpoint's `SslMode` is not read.** Floci always uses TLS to MySQL and never
  to MariaDB, whatever the endpoint asks for, and checks no CA certificate.
- **`RedshiftSettings.BucketName` is required.** AWS DMS creates a default staging bucket
  when `BucketName` is omitted; Floci requires `RedshiftSettings.BucketName` explicitly.
- **Values AWS fills in are not invented.** An endpoint does not report
  `EngineDisplayName`, `ExternalId` or the settings structure AWS derives from top-level
  connection fields, and a task without `ReplicationTaskSettings` reports none rather than
  the AWS defaults. Instances report no private or public IP addresses.
- **`CdcStartTime` is not stored or returned.** `CreateReplicationTask`, `ModifyReplicationTask` and
  `StartReplicationTask` accept it; only a task of a worker that replicates changes reads it.
  A PostgreSQL source fails the task when it is given, while a MySQL or MariaDB source scans from
  its earliest retained binary log file and skips earlier commits. `CdcStartPosition` and
  `CdcStopPosition` are stored by create, modify and start, and a start overrides what the task was
  created with.
- **Not implemented:** `TestConnection`, `DescribeConnections`, `MoveReplicationTask`,
  `DescribeEndpointTypes`, `DescribeOrderableReplicationInstances`, event subscriptions and the
  `WithoutSettings` flag of `DescribeReplicationTasks`.
- **No `ModifyReplicationSubnetGroup`.** A subnet change has to be a delete and recreate.
- **Certificates are X.509 only.** AWS also accepts a PEM holding an encrypted private key
  (`-----BEGIN ENCRYPTED PRIVATE KEY-----`); Floci returns `InvalidCertificateFault` for it.
- **An endpoint's `CertificateArn` is not checked.** AWS rejects a `CreateEndpoint` naming a
  certificate that does not exist with `InvalidParameterValueException`; Floci accepts any
  value, as it did before certificates could be imported, so existing setups that name a
  placeholder ARN keep working.

See the [AWS DMS API Reference](https://docs.aws.amazon.com/dms/latest/APIReference/Welcome.html).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_DMS_ENABLED` | `true` | Enable or disable DMS |
