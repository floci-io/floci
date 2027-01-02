# Redshift

**Protocol:** Query (XML) for the management API
**Management Endpoint:** `POST http://localhost:4566/` with `Action=` param
**Data Endpoint:** Floci's auth proxy on the `Endpoint` and `Port` returned by `DescribeClusters` (PostgreSQL wire protocol)

Floci emulates Amazon Redshift by managing a real [PostgreSQL](https://www.postgresql.org/) Docker container per cluster behind a Redshift-shaped control plane. Each cluster sits behind a lightweight auth proxy on the Floci host, so the endpoint is reachable from outside Docker and the master password is validated at the proxy, a `ModifyCluster` password change takes effect for new connections immediately. Redshift speaks the PostgreSQL wire protocol, so the cluster endpoint returned by `DescribeClusters` works with any standard PostgreSQL driver (`psql`, JDBC, `psycopg`, …).

> **Always read the host and port from `DescribeClusters`** rather than assuming a fixed port. PostgreSQL listens on `5432` *inside* the container; the port you connect to is dynamically assigned on the host and returned as `Clusters[0].Endpoint.Port`. Redshift's conventional port is `5439`, but the emulator does not bind it: use whatever `DescribeClusters` reports.

The PostgreSQL image uses an anonymous volume, which Floci removes with the container and does not reattach to a replacement: if the physical container survives a Floci restart it is adopted and its data is kept, but if the container itself is gone (host reboot, `docker rm`, a pruned dev box) the cluster comes back empty. Use `CreateClusterSnapshot` / `RestoreFromClusterSnapshot` to preserve data explicitly. Failed recovery preserves an adopted container and its volume. Once reboot teardown begins, a failed reboot retains its pre-reboot dump for manual recovery. A failed proxy stop preserves the original database container.

Snapshot-dump and catalog-seed uploads retry transient Docker I/O failures for up to six attempts with a fresh upload each time. The SQL commands themselves are not retried. An exhausted snapshot upload fails the restore; an exhausted catalog-seed upload retains the warning-only startup behavior.

For running SQL without a PostgreSQL wire connection (the way Lambda and Step Functions do), see the [Redshift Data API](redshift-data.md).

## Pausing and resuming provisioned clusters

`PauseCluster` accepts an `available` cluster and returns it as `paused`.
It closes the auth proxy and stops PostgreSQL without removing the container or its
data volume. Existing SQL connections are disconnected. `ResumeCluster` accepts a
`paused` cluster, starts the same container, waits for PostgreSQL readiness, and
restores the auth proxy with the same endpoint and authentication settings.
Both operations complete synchronously in Floci. Repeating either operation in the
wrong state returns `InvalidClusterState`; an unknown identifier returns `ClusterNotFound`.
Clusters with automated snapshots disabled cannot be paused. Resume the cluster
before modifying it, rebooting it, or creating a snapshot.

Floci preserves the original container directly instead of creating an additional
automated snapshot for pause. It retains all user tables and views, including
no-backup tables, and does not simulate maintenance-version upgrades on resume.

The proxy port remains reserved while paused, including after a Floci restart with
persistent cluster metadata. Startup leaves paused clusters stopped. Resume requires
the original container to still exist: if it was removed externally, Floci returns
an error instead of creating an empty replacement database. A failed resume attempts
to stop the container again so it can be retried. If that rollback also fails, the
cluster is marked `unavailable` and its data-bearing container is retained.
Failure to close the proxy during pause also marks the cluster `unavailable`,
because its listener may have partially stopped. Resume rollback attempts proxy
shutdown and database shutdown independently and keeps the proxy port reserved.
Delete a paused cluster with `SkipFinalClusterSnapshot=true`, or resume it before
requesting a final snapshot.

Zero-ETL polling skips paused targets without consuming stream records or changing
their checkpoints. Polling continues after resume; a healthy poll clears an earlier
integration failure even when the stream has no new records.
Healthy idle polls do not rewrite integration state; recovery persists only changed
health fields and retains the stored stream checkpoints.

```bash
aws --endpoint-url http://localhost:4566 redshift pause-cluster --cluster-identifier warehouse
aws --endpoint-url http://localhost:4566 redshift resume-cluster --cluster-identifier warehouse
```

## Resizing provisioned clusters

`ResizeCluster` accepts an `available` cluster and updates its `NodeType` and
`NumberOfNodes` metadata synchronously without replacing the underlying PostgreSQL
container or touching its data. Omitting `Classic` or setting `Classic=false` records
an `ElasticResize`; setting `Classic=true` records a `ClassicResize`. Invalid target
options, missing target fields, or a target matching the current cluster configuration
return `UnsupportedOptionFault`.

`DescribeResize` returns the latest resize status (`Status`, `ResizeType`,
`TargetNodeType`, `TargetNumberOfNodes`, `TargetClusterType`, and progress fields), or
`ResizeNotFound` when the cluster has not been resized. `CancelResize` cancels an
in-progress resize when allowed; after a synchronous resize completes, it returns
`InvalidClusterState`. An unknown cluster identifier returns `ClusterNotFound` for all
three actions.

## Events and notifications

`DescribeEvents` returns the last hour by default, accepts `StartTime`, `EndTime`,
`Duration`, and a paired `SourceType`/`SourceIdentifier` filter, and retains the last
14 days. `MaxRecords` accepts 20 through 100; continue with the returned `Marker`.
These bounds follow the [AWS DescribeEvents API](https://docs.aws.amazon.com/redshift/latest/APIReference/API_DescribeEvents.html).
History and event subscriptions are isolated by account and region and use the
configured Redshift storage mode, including persistent, hybrid and WAL storage.

Floci records cluster creation, deletion, reboot, restore, password changes,
parameter-group association and security-group changes. Snapshot operations record
start, completion and failure, including final snapshots. Parameter-group creation,
update, reset and deletion also produce events. The IDs, categories and severities
come from the [AWS event catalog](https://docs.aws.amazon.com/redshift/latest/mgmt/working-with-event-notifications.html).
`DescribeEventCategories` lists the event IDs implemented by Floci, grouped by source
type. It does not advertise hardware failures, maintenance or other conditions Floci
does not simulate. Security-group and scheduled-action source types are accepted as
filters, but Floci does not generate events for those source types. A subscription can name
the scheduled actions of its Region in `SourceIds`; cluster security groups are not modeled.

Use `CreateEventSubscription`, `ModifyEventSubscription`, `DescribeEventSubscriptions`
and `DeleteEventSubscription` to manage SNS delivery. A subscription can filter source
type, source IDs, categories and severity. Omitted severity receives both INFO and
ERROR; explicit severity selects only that severity. All specified filters must match.
Only standard SNS topics are accepted, as required by
[AWS subscription rules](https://docs.aws.amazon.com/redshift/latest/mgmt/working-with-event-notifications-subscribe.html).
Subscriptions default to enabled; set `Enabled=false` to stop delivery without deleting
the subscription. The limit is 20 subscriptions per account and region.

Matching events are published to SNS with subject `Amazon Redshift Notification`.
The JSON message includes `Event Source`, `Event Time`, `Source ID`, `Event ID`,
`Event Categories`, `Severity` and `Event Message`. AWS does not specify a stable
notification-body schema in the API reference; this message format is Floci's
representation of the event details, not a claim of byte-for-byte AWS parity.
With IAM enforcement on, the topic's policy must allow the `redshift.amazonaws.com`
principal to `sns:Publish` (conditions on `aws:SourceArn`, the subscription's ARN, and
`aws:SourceAccount` apply); otherwise nothing is published and the subscription becomes
`no-permission`. A deleted topic changes subscription status to `topic-not-exist`;
other authorization failures also change it to `no-permission`. Notification delivery failures are logged
and do not roll back the Redshift operation.

For example, parameter-group events work without a database container:

```bash
TOPIC=$(aws --endpoint-url http://localhost:4566 sns create-topic \
  --name redshift-events --query TopicArn --output text)
aws --endpoint-url http://localhost:4566 redshift create-event-subscription \
  --subscription-name parameter-events --sns-topic-arn "$TOPIC" \
  --source-type cluster-parameter-group --event-categories configuration
aws --endpoint-url http://localhost:4566 redshift create-cluster-parameter-group \
  --parameter-group-name event-demo --parameter-group-family redshift-1.0 \
  --description 'Event example'
aws --endpoint-url http://localhost:4566 redshift describe-events \
  --source-type cluster-parameter-group --source-identifier event-demo
```

### CloudFormation

`AWS::Redshift::EventSubscription` creates a real subscription. `Ref` returns its
name; `Fn::GetAtt` supports `CustomerAwsId`, `CustSubscriptionId`, `Status`,
`SubscriptionCreationTime`, `SourceIdsList` and `EventCategoriesList`, with the last
two returned as lists. Updating filters, enabled state, topic and tags reconciles the
existing subscription; changing `SubscriptionName` replaces it. Removing optional
filters from the template clears them. Stack deletion removes the subscription.
The attributes follow the [CloudFormation resource schema](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-redshift-eventsubscription.html).

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateCluster` | Create a cluster and start a PostgreSQL container for it |
| `DescribeClusters` | List clusters and their connection details, paged with `MaxRecords` (20 to 100) and `Marker` |
| `DeleteCluster` | Create the requested final snapshot, then remove the cluster; accepts `SkipFinalClusterSnapshot` to delete without a backup |
| `CreateClusterSnapshot` | Back up a cluster to a SQL dump via `pg_dump` |
| `DescribeClusterSnapshots` | List snapshots, optionally filtered by snapshot or cluster identifier and SnapshotType (manual or automated). Every snapshot reports `OwnerAccount` and `AccountsWithRestoreAccess`. With `OwnerAccount` set to another account, only the snapshots that account has authorized the caller to restore are listed, and naming one that is not shared is `ClusterSnapshotNotFound` |
| `AuthorizeSnapshotAccess` | Let another account restore a manual, available snapshot (`AccountWithRestoreAccess`, a 12 digit account id). Authorizing an account twice is `AuthorizationAlreadyExists` |
| `RevokeSnapshotAccess` | Take the restore access of an account away; the next restore by it is refused. An account that was not authorized is `AuthorizationNotFound` |
| `DeleteClusterSnapshot` | Remove a snapshot and its stored dump |
| `ModifyClusterSnapshot` | Update the retention period of a manual cluster snapshot |
| `CopyClusterSnapshot` | Copy an automated cluster snapshot to a manual snapshot with a new identifier and retention period |
| `RestoreFromClusterSnapshot` | Create a new cluster and load a snapshot's dump into it via `psql`; accepts `SnapshotIdentifier` or a same-region `SnapshotArn`. `OwnerAccount`, or a `SnapshotArn` of another account, restores a snapshot that account has authorized the caller to restore, and is refused with `AccessToSnapshotDenied` otherwise; the dump is read from the owner's directory and the cluster is created in the caller's account |
| `RestoreTableFromClusterSnapshot` | Create one table of a cluster snapshot in the cluster it was taken from, under `NewTableName` and in `TargetSchemaName` (default: the source schema, which defaults to `public`). See [Table restore](#table-restore) |
| `DescribeTableRestoreStatus` | List the table restore requests of a cluster in the order they were made, or one by `TableRestoreRequestId`; `MaxRecords` (20 to 100) and `Marker` page the list |
| `CreateClusterParameterGroup` | Register a parameter group (metadata only) |
| `DescribeClusterParameterGroups` | List parameter groups, optionally filtered by name |
| `DescribeClusterParameters` | Return the parameters of a group, with any values set by `ModifyClusterParameterGroup` |
| `ModifyClusterParameterGroup` | Update parameter values on a group |
| `ResetClusterParameterGroup` | Reset selected parameters or all parameters to the emulated defaults |
| `DeleteClusterParameterGroup` | Remove a parameter group |
| `CreateTags` | Add or overwrite tags on a cluster, snapshot, subnet group, parameter group, snapshot copy grant, snapshot schedule or integration |
| `DeleteTags` | Remove tags by key from a resource |
| `DescribeTags` | List tagged resources and their tags |
| `CreateClusterSubnetGroup` | Register a cluster subnet group (metadata only) |
| `CreateIntegration` | Create a DynamoDB zero-ETL integration from a table (or a stream) to a Redshift Serverless namespace (or a provisioned cluster). Accepts `Description`, `KMSKeyId`, `AdditionalEncryptionContext` and `TagList` |
| `DescribeIntegrations` | List integrations with `Filters`, `MaxRecords` and `Marker` pagination, or the one an `IntegrationArn` names |
| `ModifyIntegration` | Rename an integration or change its `Description`; a member the request leaves out keeps its value |
| `DeleteIntegration` | Remove a zero-ETL integration |
| `PutResourcePolicy` | Set the resource policy of a Redshift Serverless namespace or a provisioned cluster, see [Resource policies](#resource-policies) |
| `GetResourcePolicy` | Return the resource policy of a namespace or cluster |
| `DeleteResourcePolicy` | Remove the resource policy of a namespace or cluster |
| `DescribeClusterSubnetGroups` | List subnet groups, optionally filtered by name |
| `ModifyClusterSubnetGroup` | Update a subnet group's description or subnet list |
| `DeleteClusterSubnetGroup` | Remove a subnet group |
| `CreateSnapshotCopyGrant` | Register a snapshot copy grant, defaulting `KmsKeyId` to the AWS-managed Redshift key. `SnapshotCopyGrantName` must be 1-63 characters, start with a lowercase letter, and contain only lowercase letters, digits and non-consecutive hyphens |
| `DescribeSnapshotCopyGrants` | List snapshot copy grants, optionally filtered by name, paged with `MaxRecords` and `Marker` |
| `DeleteSnapshotCopyGrant` | Remove a snapshot copy grant |
| `DescribeEvents` | Return retained events filtered by source and time, with marker pagination |
| `DescribeEventCategories` | List implemented event IDs, categories and severities by source type |
| `CreateEventSubscription` | Create an enabled or disabled subscription delivering matching events to a standard SNS topic |
| `ModifyEventSubscription` | Update the specified subscription filters, topic or enabled state |
| `DeleteEventSubscription` | Delete an event notification subscription |
| `DescribeEventSubscriptions` | List event subscriptions filtered by name or tags |
| `EnableSnapshotCopy` | Record cross-region snapshot copy on a cluster (`RetentionPeriod` defaults to 7, `ManualSnapshotRetentionPeriod` to -1); `DescribeClusters` then reports `ClusterSnapshotCopyStatus`. A `DestinationRegion` that is not an AWS region is refused with `UnknownSnapshotCopyRegionFault`. A background sweep then copies the cluster's snapshots to that Region, see [Cross-region snapshot copy](#cross-region-snapshot-copy) |
| `DisableSnapshotCopy` | Clear a cluster's snapshot copy configuration |
| `ModifySnapshotCopyRetentionPeriod` | Change the automated (or, with `Manual`, the manual) snapshot copy retention period |
| `CreateScheduledAction` | Create a scheduled action that runs `PauseCluster` or `ResumeCluster` on a cluster at an `at(...)` time or on a six-field `cron(...)` schedule, in UTC, with an optional `StartTime`/`EndTime` window, `Enable` and description. A `ResizeCluster` target is refused with `ScheduledActionTypeUnsupported` |
| `ModifyScheduledAction` | Change the role, schedule, target, window, description or `Enable` of an action; a new schedule, or enabling a disabled action, restarts the count from now |
| `DeleteScheduledAction` | Remove an action |
| `DescribeScheduledActions` | List actions filtered by `ScheduledActionName`, `TargetActionType`, `Active`, `StartTime`, `EndTime` and the `cluster-identifier` and `iam-role` filters, paged with `MaxRecords` (20 to 100) and `Marker`, with `State` and `NextInvocations`; `ScheduledActionNotFound` when no action has the given name |
| `CreateUsageLimit` | Create a usage limit on a cluster for a `FeatureType` (`spectrum`, `concurrency-scaling`, `cross-region-datasharing`, `extra-compute-for-automatic-optimization`) with its `LimitType`, a positive `Amount`, a `Period` (`daily`, `weekly`, `monthly`; default `monthly`), a `BreachAction` (`log`, `emit-metric`, `disable`; default `log`) and tags. A limit type that does not belong to the feature is `InvalidUsageLimit`, and a second identical limit is `UsageLimitAlreadyExists` |
| `ModifyUsageLimit` | Change the `Amount`, the `BreachAction` or both of a limit; the feature type, limit type and period stay as created. A change that would make it identical to another limit of the cluster is `InvalidUsageLimit` |
| `DeleteUsageLimit` | Remove a limit; `UsageLimitNotFound` when there is none |
| `DescribeUsageLimits` | List the limits of the Region filtered by `UsageLimitId`, `ClusterIdentifier`, `FeatureType`, `TagKeys` and `TagValues`, paged with `MaxRecords` (20 to 100) and `Marker` |
| `CreateEndpointAccess` | Record a Redshift-managed VPC endpoint to a cluster of the caller's account or an authorized `ResourceOwner` account, in the VPC of `SubnetGroupName`, with optional `VpcSecurityGroupIds`; `Address` and `Port` are the cluster's own. A name the Region already has is `EndpointAlreadyExists`, and an unauthorized `ResourceOwner` or VPC is `AccessToClusterDenied` |
| `ModifyEndpointAccess` | Replace the `VpcSecurityGroupIds` of an endpoint, the only member that can change; `EndpointNotFound` when there is none |
| `DeleteEndpointAccess` | Remove an endpoint and return it with `EndpointStatus` `deleting`; `EndpointNotFound` when there is none |
| `DescribeEndpointAccess` | List the endpoints of the Region visible to the caller (created by the caller or targeting the caller's clusters), filtered by `EndpointName`, `ClusterIdentifier`, `ResourceOwner` and `VpcId`, paged with `MaxRecords` (20 to 100) and `Marker`; an `EndpointName` that names nothing is `EndpointNotFound` |
| `AuthorizeEndpointAccess` | Grant another AWS account access to create Redshift-managed VPC endpoints to a cluster, for all VPCs or for listed `VpcIds` (incremental VPC additions supported); duplicates return `EndpointAuthorizationAlreadyExists` |
| `RevokeEndpointAccess` | Revoke endpoint access for an account or specific `VpcIds`; refuses with `InvalidAuthorizationState` while active endpoints exist unless `Force=true` (which deletes those endpoints first) |
| `DescribeEndpointAuthorization` | List endpoint authorizations in the Region as grantor (`Grantee=false`, `Account` filters `Grantee`) or as grantee (`Grantee=true`, `Account` filters `Grantor`), with live `ClusterStatus` and `EndpointCount`, paged with `MaxRecords` and `Marker` |
| `CreateSnapshotSchedule` | Create a UTC rate or cron schedule that takes automated snapshots on associated clusters, with optional tags; with `DryRun=true`, answers with the schedule it would create after the same checks, and creates nothing |
| `ModifySnapshotSchedule` | Replace a schedule's definitions |
| `DescribeSnapshotSchedules` | List schedules filtered by `ScheduleIdentifier`, `ClusterIdentifier`, `TagKeys` and `TagValues`, paged with `MaxRecords` and `Marker`, with their associated clusters |
| `DeleteSnapshotSchedule` | Remove a schedule; refused with `InvalidClusterSnapshotScheduleState` while a cluster uses it |
| `ModifyClusterSnapshotSchedule` | Associate a cluster with a schedule, or disassociate it with `DisassociateSchedule` |
| `ModifyCluster` | Update node type, parameter group, security groups, Multi-AZ flag, or the master password |
| `DescribeClusterVersions` | Return the single emulated engine version and its parameter group family |
| `DescribeOrderableClusterOptions` | Return the static node types and cluster types, optionally filtered by `NodeType` or `ClusterVersion` |
| `ModifyClusterIamRoles` | Add or remove associated IAM roles and set `DefaultIamRoleArn`; COPY and UNLOAD see the change on new connections |
| `DescribeLoggingStatus` | Return a cluster's stored audit-logging configuration and delivery status |
| `EnableLogging` | Store audit-logging configuration and deliver connection, user, and user-activity audit records to CloudWatch Logs or Amazon S3 for provisioned clusters |
| `DisableLogging` | Clear a cluster's audit-logging configuration |
| `ResizeCluster` | Update a cluster's node type and node count metadata synchronously (elastic by default, or classic with `Classic=true`) |
| `DescribeResize` | Return the latest resize target, type, and progress status for a cluster |
| `CancelResize` | Cancel an in-progress resize when allowed, or return `ResizeNotFound` or `InvalidClusterState` if no resize is running |
| `PauseCluster` | Stop a provisioned cluster and its auth proxy while retaining the container and data |
| `ResumeCluster` | Restart a paused cluster and restore its auth proxy on the same endpoint |
| `RebootCluster` | Restart a cluster's container |
| `GetClusterCredentials` | Issue a short-lived DbUser / DbPassword pair the auth proxy and Data API accept for a non-master user |
| `GetClusterCredentialsWithIAM` | Issue short-lived credentials with the DbUser derived from the caller's IAM identity |
<!-- floci:actions:end -->

CloudWatch audit events use the AWS log groups `/aws/redshift/cluster/<clusterIdentifier>/<logType>` and CSV log records. S3 audit events are compressed with gzip and delivered to `s3://<bucketName>/[<s3KeyPrefix>/]AWSLogs/<accountId>/redshift/<region>/<YYYY>/<MM>/<DD>/<accountId>_redshift_<region>_<clusterIdentifier>_<logType>_<timestamp>.gz` using pipe-delimited records for `connectionlog` and `userlog`, and standard formatted text for `useractivitylog`. `connectionlog` and `userlog` follow the logging export selection. `useractivitylog` additionally requires `enable_user_activity_logging=true` in the cluster parameter group, which is false by default.

With IAM enforcement on, `EnableLogging` with a bucket needs the bucket's policy to allow Amazon Redshift the actions the [management guide](https://docs.aws.amazon.com/redshift/latest/mgmt/db-auditing.html#db-auditing-enable-logging) gives, `s3:GetBucketAcl` on the bucket and `s3:PutObject` on its objects, and is refused with `InsufficientS3BucketPolicyFault` otherwise. The principal is `redshift.amazonaws.com`, or `redshift.<region>.amazonaws.com` for a cluster in an opt-in Region, wherever the bucket is.

Audit delivery covers PostgreSQL wire connections and Data API connections, including batch statements and retained sessions. Records identify the requested database user and database, even when temporary credentials use a master connection internally. User changes are published after commit and discarded on rollback, including rollback to a savepoint on the wire path. SQL password literals are redacted, including literals separated from `PASSWORD` by SQL comments.

### Final snapshots on cluster deletion

`DeleteCluster` defaults `SkipFinalClusterSnapshot` to `false`, so a
`FinalClusterSnapshotIdentifier` is required unless the request explicitly skips the final
snapshot. Supplying a final snapshot name together with `SkipFinalClusterSnapshot=true` is
rejected. Final snapshot names use the same validation and uniqueness rules as
`CreateClusterSnapshot`.

Floci completes the database dump and commits the snapshot metadata before stopping the proxy
or removing the cluster. Dump failures and reported snapshot storage errors leave the cluster
available. The final snapshot remains visible through `DescribeClusterSnapshots` after the
source cluster is deleted, and `RestoreFromClusterSnapshot` can restore its data to a new
cluster. Deletion is synchronous: Floci returns `deleting` after teardown rather than exposing
AWS's intermediate `final-snapshot` state.

Database dumps run under account-scoped cluster and snapshot locks, so a slow dump does not
hold the service-wide mutation monitor. Operations on the same cluster and snapshot identifier
remain coordinated, including snapshot deletion and restore. A dump whose metadata was not
committed is removed on failure; if the commit succeeded and a later flush reports an error,
the dump is retained for the committed snapshot.

`FinalClusterSnapshotRetentionPeriod` defaults to `-1` and accepts `-1` or 1 to 3,653 days.
It is persisted and returned as the snapshot's `ManualSnapshotRetentionPeriod`. The background
retention sweep expires finite-retention manual snapshots, including final snapshots and
`CopyClusterSnapshot` targets, and removes their stored dumps. `ModifyClusterSnapshot` can change
this period; omitting `ManualSnapshotRetentionPeriod` preserves the current setting. An elapsed
new retention period requires `Force=true` to delete the snapshot immediately.
Manual snapshots created by `CreateClusterSnapshot`, and older snapshots without stored
retention metadata, return the default `-1` and are retained indefinitely. Snapshot metadata
uses the configured storage mode. Persistent and WAL metadata commit failures are reported
before teardown; hybrid retains its existing
write-behind durability and logged flush failures.

If teardown fails after the final snapshot was created, the snapshot is retained. A retry
must use a different snapshot name, or explicitly skip the final snapshot; an existing backup
is never overwritten. Internal provisioner cleanup keeps its existing deletion behavior and
explicitly skips the final snapshot.

```bash
aws redshift delete-cluster --cluster-identifier warehouse \
  --final-cluster-snapshot-identifier warehouse-final \
  --final-cluster-snapshot-retention-period 7

aws redshift delete-cluster --cluster-identifier disposable \
  --skip-final-cluster-snapshot
```

See the AWS [DeleteCluster API reference](https://docs.aws.amazon.com/redshift/latest/APIReference/API_DeleteCluster.html).

### Resetting parameter groups

`ResetClusterParameterGroup` resets all parameters with `ResetAllParameters=true`, or the named
parameters with `ResetAllParameters=false` and a `Parameters` list. Each list entry needs only
`ParameterName`, and at most 20 entries are accepted. When the flag is omitted, Floci resets the
supplied names, or all parameters if no names were supplied. An explicit `true` cannot be combined
with a nonempty list, and an explicit `false` requires at least one name. An empty Query list,
encoded as `Parameters=`, is treated like an omitted list. The API reference describes the omitted flag as
defaulting to `true` but also describes supplying names without the flag; Floci resolves that
ambiguity by using whether names were supplied. These combinations have not been verified against
a live AWS cluster.

Parameters report `Source=engine-default` initially, `user` after modification, and
`engine-default` after reset. `DescribeClusterParameters` accepts `Source=user` or
`Source=engine-default` to filter the result. The implicit `default.redshift-1.0` group is readable
but cannot be modified or reset.

Creating a group named `default.redshift-1.0` is rejected. Earlier Floci versions allowed such a
group to be stored: for those legacy groups, both describe operations return the stored values,
and modify/reset remain available. The read-only built-in group is used only when no stored
group exists under that name.

The default catalog remains limited to Floci's existing `max_cursor_result_set_size=0` and
`wlm_json_configuration={}` values, rather than the complete AWS engine catalog. Modifications to
other names are stored as before; resetting those names removes their overrides and omits them
from subsequent descriptions because Floci has no default to report. Resetting all parameters
restores the two catalog entries. Parameter groups remain metadata only: modifying or resetting
them does not change PostgreSQL settings, and Floci does not track the clusters' pending reboot
state. The reset response returns a descriptive `ParameterGroupStatus` message.

Sources are persisted with parameter values. For older stored groups without a source, Floci
reports `engine-default` when the value matches its catalog and `user` otherwise. The old format
cannot distinguish an explicit assignment of a default value from an unchanged default.

### Default IAM role for COPY and UNLOAD

`CreateCluster` and `ModifyClusterIamRoles` accept `DefaultIamRoleArn`. It must name a role
in the cluster's associated `IamRoles` list, including roles added in the same request.
`DescribeClusters` returns the configured ARN. Removing that role clears the default.
An explicit empty or whitespace-only `DefaultIamRoleArn` means no default: it creates a cluster
without one or clears an existing default while retaining the associated roles. Omitting the field
on an update otherwise keeps the existing default. The setting uses the
cluster's configured storage backend and is reapplied when its proxy restarts.

Both `COPY ... IAM_ROLE default` and `UNLOAD ... IAM_ROLE default` use that role, in Simple
Query and zero-parameter Extended Query statements. A cluster without a default fails these
statements with SQLSTATE `42501`; it never falls back to unsigned S3 access. Role association,
trust and S3 permission checks are the same as for an explicit role ARN. Existing connections
keep the role configuration captured when they connected; open a new connection after changing it.

```bash
aws redshift modify-cluster-iam-roles \
  --cluster-identifier my-warehouse \
  --add-iam-roles "$REDSHIFT_ROLE_ARN" \
  --default-iam-role-arn "$REDSHIFT_ROLE_ARN"
```

```sql
COPY people FROM 's3://my-data/people.csv' IAM_ROLE default CSV;
UNLOAD ('SELECT * FROM people') TO 's3://my-data/export/' IAM_ROLE default CSV;
```

See AWS's [default IAM role guide](https://docs.aws.amazon.com/redshift/latest/mgmt/default-iam-role.html)
and [COPY authorization parameters](https://docs.aws.amazon.com/redshift/latest/dg/copy-parameters-authorization.html).

### Trust policies of the roles Redshift assumes

`COPY`, `UNLOAD`, Spectrum, streaming views, federated schemas, Lambda UDFs and Redshift ML models assume a role as the
database user running the statement. The role's trust policy is read with what the Management Guide says Redshift
sends:

- `sts:ExternalId` is the ARN of the database user, `arn:aws:redshift:<region>:<account>:dbuser:<cluster>/<user>`, or
  `...:dbuser:serverless-<account>-<workgroup-id>/<user>` for a serverless workgroup.
- `aws:SourceArn` is the cluster or workgroup, and `aws:SourceAccount` its account.
- The principal is `redshift.amazonaws.com`, or `redshift.<region>.amazonaws.com` for clusters of that Region alone. A
  serverless workgroup is also trusted as `redshift-serverless.amazonaws.com`.

In a role chain this is the first role; each of the others trusts the role before it. A Lambda UDF or a model is called
for the user the statement runs as, which `SET SESSION AUTHORIZATION` sets; the other statements take the user the
connection signed in as, which it does not change.

### COPY JOB

A job stores the parameters of a COPY from Amazon S3 so that they can be reused:

```sql
COPY public.target_table FROM 's3://my-bucket/staging/'
IAM_ROLE 'arn:aws:iam::000000000000:role/Load'
JOB CREATE my_copy_job AUTO ON;

COPY JOB LIST;
COPY JOB SHOW my_copy_job;
COPY JOB ALTER my_copy_job AUTO OFF;
COPY JOB RUN my_copy_job;
COPY JOB DROP my_copy_job;
```

Jobs live in the cluster database and are listed in `sys_copy_job`, with AWS's columns. `JOB CREATE` and
`COPY JOB DROP` are refused inside a transaction block. A job needs an S3 source and an explicit `IAM_ROLE`,
and cannot use `MANIFEST`, access keys, `MAXERROR` or `IGNOREALLERRORS`. Names cannot contain a hyphen and
must fit in 127 UTF-8 bytes. A database holds at most 200 jobs, including when jobs are created concurrently.
Simple Query, Extended Query and the Redshift Data API are supported. Transaction restrictions are checked when a job
command executes, including when a prepared statement is reused. Regular users can manage their own jobs
and see their own rows in `sys_copy_job`; superusers can see all rows.

COPY options are stored for execution time, including formats the ordinary COPY simulator does not yet
implement. The COPY JOB restrictions above are checked at creation time.
The `MAXERROR` and `IGNOREALLERRORS` restrictions follow the
[AWS COPY JOB parameter rules](https://docs.aws.amazon.com/redshift/latest/dg/r_COPY-JOB.html),
which explicitly exclude both options. Ordinary COPY supports them; COPY JOB intentionally does not.

`COPY JOB RUN` scans the job's S3 prefix and loads files not yet committed by that job, including with
`AUTO OFF`. An active S3 event integration runs matching `AUTO ON` jobs in provisioned clusters and
Serverless workgroups. Each object uses the stored COPY options and IAM role, with the same role association,
trust and S3 authorization checks as an ordinary COPY.

Files older than the job are skipped. Successfully ingested filenames (`status = 'I'`) are loaded once per job,
even after an overwrite or notification redelivery. A file whose load fails is rolled back to its own savepoint
and recorded with `status = 'E'` so later files in the same run continue; overwriting a failed file with a new
ETag or version ID lets a subsequent run retry it. Checkpoints record bucket, key, ETag, version ID, file size,
modification time, enqueue time and status in `floci_internal.copy_job_detail` and expose them through
`sys_copy_job_detail`, in the same PostgreSQL transaction as the target rows. They survive Floci restarts with
the target database. Dropping a job removes its checkpoints.

The background sweep scheduler reconciles on startup and when S3 uploads mark a bucket. If a target is
temporarily unavailable or a job run fails, the scheduler marks the bucket again for the next sweep. Deleting an
integration switches its bucket's jobs to `AUTO OFF`, retaining their definitions and checkpoints. Resume a
paused cluster before deleting its integration.
The SQLSTATEs and messages of job validation errors are Floci's own, not captured from AWS.

See AWS's [COPY JOB](https://docs.aws.amazon.com/redshift/latest/dg/r_COPY-JOB.html) and
[auto-copy](https://docs.aws.amazon.com/redshift/latest/dg/loading-data-copy-job.html) references.

### Snapshot copy grants

- **`KmsKeyId` defaults to an alias ARN.** Floci has no per-account AWS-managed key, so
  `CreateSnapshotCopyGrant` without `KmsKeyId` stores
  `arn:aws:kms:<region>:<account>:alias/aws/redshift` where AWS would store the key ARN it
  resolves to. The value only has to round-trip through `DescribeSnapshotCopyGrants`, which is
  what Terraform reads back.
- **Tag limits are not validated.** The 50-tag count and the AWS key/value length limits are not
  enforced on grants, as elsewhere in Floci's Redshift tagging.
- **A missing grant reports different faults on different actions**, because AWS models them
  that way. `DescribeSnapshotCopyGrants` and `DeleteSnapshotCopyGrant` return
  `SnapshotCopyGrantNotFoundFault`, which the Redshift model pins at HTTP 400.
  `CreateTags`/`DeleteTags`/`DescribeTags` do not list that fault at all and return
  `ResourceNotFoundFault` (HTTP 404) for any missing resource, grants included.

## SUPER and VARBYTE

A cluster's database has the `SUPER` and `VARBYTE` types and the functions that make and read them. `VARBYTE(n)`, `VARBINARY(n)`
and `BINARY VARYING(n)` in `CREATE TABLE` and `ALTER TABLE` are the same type.

| Function | Result |
|---|---|
| `JSON_PARSE(varchar or varbyte)` | The `SUPER` value of a JSON document; an error when it is not JSON. NULL for NULL. |
| `CAN_JSON_PARSE(varchar or varbyte)` | `true` when `JSON_PARSE` takes it, `false` otherwise and for an empty string, NULL for NULL. |
| `JSON_SERIALIZE(super)` | The JSON text of a `SUPER` value, the string `null` for NULL. |
| `JSON_TYPEOF(super)` | `object`, `array`, `string`, `number`, `boolean` or `null`. |
| `FROM_VARBYTE(varbyte, format)` | The string of a binary value in `hex`, `binary`, `utf8` (also `utf-8` and `utf_8`) or `base64`. |
| `TO_VARBYTE(string, format)` | The binary value of a string in one of those formats; an odd number of hexadecimal digits gets a leading `0`. |

```sql
CREATE TABLE events (id INT, doc SUPER, raw VARBYTE(64));
INSERT INTO events VALUES (1, JSON_PARSE('{"a":[1,2]}'), TO_VARBYTE('6162', 'hex'));
SELECT JSON_SERIALIZE(doc), FROM_VARBYTE(raw, 'utf8') FROM events;
```

Floci supports PartiQL dot and bracket navigation into `SUPER` values (`doc.a[0].b`, `doc['k']`, `doc."MixedCase"`, `JSON_PARSE(...).a`)
in `SELECT`, `WHERE`, `JOIN`, `GROUP BY`, `HAVING`, `ORDER BY`, CTEs, subqueries, and DML, for both Simple Query and Extended Query.
Navigation runs in lax mode: missing keys, out-of-bounds or negative array subscripts, and navigation through non-objects or non-arrays
return SQL `NULL`. Scalar casts on navigated or bare `SUPER` expressions (`::varchar`, `::int`, `::bigint`, `::numeric`, `::boolean`, `::date`,
`::timestamp`, `CAST(... AS ...)`) unquote strings, map JSON `null` to SQL `NULL`, and return SQL `NULL` when the value cannot be cast.

A `SUPER` array in `FROM` is unnested into one row per element. `AT` names the element's index, which starts at 0:

```sql
SELECT o.id, i.sku::varchar, idx, t::int
FROM orders o, o.items AS i AT idx, i.tags AS t;
```

The path starts at a `SUPER` column written with its table or alias (`o.items`, `o.doc.items[0].subs`), or at the element of an earlier
unnest, and needs an alias. It also works in `CROSS JOIN`, `[INNER] JOIN` and `LEFT JOIN`, where `ON` can be left out, and in a subquery
that reads an outer query's row. A value that is not an array, or is `NULL`, gives no rows.

Floci keeps both as PostgreSQL domains, `varbyte` over `bytea` and `super` over `jsonb`, so some things differ from Amazon Redshift:

- The length of `VARBYTE(n)` is not enforced.
- A `SUPER` object's keys are in `jsonb` order, shorter keys first and then by bytes, not in the order the JSON gave them.
- A `VARBYTE` column read as it is comes back in PostgreSQL's `bytea` form (`\x6162`), not as `6162`. Read it with `FROM_VARBYTE(value, 'hex')`.
- A `VARCHAR` or an integer does not cast to `VARBYTE`: use `TO_VARBYTE`.
- `UNNEST(o.items)` in `FROM`, object unpivoting (`UNPIVOT`), `JSON_SIZE`, `IS_OBJECT`, `IS_ARRAY`, untyped dynamic comparisons without casts, and the other `SUPER` functions are not supported.
- `JSON_TYPEOF` of an untyped literal is ambiguous with PostgreSQL's own `json_typeof`: give it a `JSON_PARSE` result or a `::super` cast.

See AWS's [SUPER type](https://docs.aws.amazon.com/redshift/latest/dg/r_SUPER_type.html),
[VARBYTE type](https://docs.aws.amazon.com/redshift/latest/dg/r_VARBYTE_type.html) and
[JSON_PARSE](https://docs.aws.amazon.com/redshift/latest/dg/JSON_PARSE.html).

## Date and time functions

A cluster's database has the Amazon Redshift date and time functions that PostgreSQL does not have, beside the ones the
two share, such as `DATE_TRUNC` and `EXTRACT`.

| Function | Result |
|---|---|
| `GETDATE()` | The `TIMESTAMP` the current statement started at, in the session time zone and in whole seconds. Inside a transaction it moves on from one statement to the next, which `now()` does not. |
| `SYSDATE` | The `TIMESTAMP` the current transaction started at, in the session time zone. Rewritten to `pg_catalog.sysdate()` so it can be used without parentheses. |
| `DATEADD(datepart, interval, date or time or timestamp)` | Adds `interval` units of `datepart` (name or abbreviation, bare keyword or quoted string) to a `DATE`, `TIMESTAMP`, `TIMESTAMPTZ`, `TIME`, or `TIMETZ`. Adding years (or decades, centuries, millennia) to February 29 in a non-leap year lands on March 1; adding months clamps to the last day of the month. |
| `DATEDIFF(datepart, start, end)` | Signed `BIGINT` count of `datepart` boundaries crossed from `start` to `end` (Sunday week boundaries, 1-based Gregorian century and millennium boundaries). |
| `DATE_PART(datepart, date or timestamp)` | The `datepart` (name or abbreviation, bare keyword or quoted string) of the value, a `FLOAT8`. `PGDATE_PART` is a synonym, and `pgdate_part` the name of the column without an alias. It takes the dateparts of `DATEADD` and also `dayofweek` (0 for Sunday), `dayofyear`, `epoch`, and, for a `TIMESTAMPTZ`, `timezone`, `timezone_hour` and `timezone_minute`, with their abbreviations. Weeks are ISO weeks, the decade of 2000 is `201`, seconds keep their fraction, and milliseconds and microseconds leave out the whole seconds (`789000` microseconds at `04:05:06.789`). |
| `CONVERT_TIMEZONE([source,] target, timestamp)` | The `TIMESTAMP` in the target time zone of a value in the source one, UTC when left out. A zone is a name (`US/Pacific`), which follows daylight saving time, an abbreviation (`PST`), which is a fixed offset, or a POSIX-style specification (`GMT+2`). A `TIMESTAMPTZ` converts to a `TIMESTAMP` in the session time zone first, as Amazon Redshift converts it implicitly, and that `TIMESTAMP` is the value in the source zone. |
| `LAST_DAY(date or timestamp)` | The `DATE` of the last day of the value's month. |
| `ADD_MONTHS(date or timestamp, integer)` | The `TIMESTAMP` that many months later, or earlier for a negative number. The last day of a month gives the last day of the result month (April 30 plus one month is May 31), and so does a day the result month does not have. |
| `MONTHS_BETWEEN(date1, date2)` | The `FLOAT8` number of months from `date2` to `date1`, negative when `date1` is the earlier: whole months from the years and months, plus the days and the time of day over a 31-day month. The same day of the month, or the last day of both months, gives a whole number. |
| `NEXT_DAY(date or timestamp, day)` | The `DATE` of the first such day of the week after the value. A day is `Sunday`, `Sun` or `Su`, and so on for the others as Amazon Redshift lists them, in any case. |
| `DATE_PART_YEAR(date)` | The year, an `INTEGER`. |
| `TRUNC(timestamp)` | The `DATE` of a timestamp. `TRUNC` of a number is unchanged. |

```sql
CREATE TABLE orders (id INT, created TIMESTAMP DEFAULT GETDATE());
SELECT CONVERT_TIMEZONE('UTC', 'America/New_York', created), LAST_DAY(created), TRUNC(ADD_MONTHS(created, 1)) FROM orders;
```

Each is NULL for a NULL argument. They are PostgreSQL functions with a form for a `TIMESTAMP` and one for a `DATE`,
both read as written, and one for a `TIMESTAMPTZ`, read in the session time zone, so some things differ from Amazon
Redshift:

- An untyped string literal is read as a `TIMESTAMPTZ` in the session time zone, so an offset written in it is applied
  (`LAST_DAY('2024-01-31 23:00:00-05')` is `2024-02-29` in a UTC session). `CONVERT_TIMEZONE`, `DATEADD`, `DATE_PART`, and
  `DATEDIFF` read it as a `TIMESTAMP` instead, and ignore such an offset, except when `DATEDIFF` pairs a string
  with a `TIMESTAMPTZ`, which converts the string through `TIMESTAMPTZ` first and applies the offset in the session
  time zone.
- `TRUNC` of an untyped string literal is ambiguous with the numeric `TRUNC`: write `TRUNC('2011-07-21 10:32:38'::timestamp)`.
- A `VARCHAR` column or expression converts to a timestamp by itself only in `CONVERT_TIMEZONE`, `DATEADD`, `DATEDIFF`, and `DATE_PART`: cast it in the others.
- `DATE_PART` also takes a `TIME`, a `TIMETZ`, or an `INTERVAL`, as PostgreSQL's does. For an `INTERVAL`, the values are
  PostgreSQL's: milliseconds and microseconds include the whole seconds. A datepart Amazon Redshift does not list, such
  as `isodow`, is an error with SQLSTATE `0A000`.
- A time zone PostgreSQL does not know is an error (`time zone "..." not recognized`), and a day `NEXT_DAY` does not
  know is one with SQLSTATE `22023`.

See AWS's [date and time functions](https://docs.aws.amazon.com/redshift/latest/dg/Date_functions_header.html).

## String, hash, and JSON text functions

A cluster's database defines the Amazon Redshift string, hash, and JSON text functions that PostgreSQL 15 does not have.
All hash helpers are implemented in SQL and PL/pgSQL inside `floci_internal`, so no PostgreSQL extensions are required.

| Function | Result |
|---|---|
| `LEN(value)` | The `INTEGER` number of characters in `value` (counts trailing spaces for `VARCHAR`, excludes trailing padding for `CHAR`), or the byte length for `VARBYTE`. `TEXTLEN`, `CHAR_LENGTH`, and `CHARACTER_LENGTH` are synonyms. |
| `CHARINDEX(substring, string)` | The 1-based `INTEGER` position of `substring` in `string`, or `0` when absent. |
| `STRTOL(num_string, base)` | Parses `num_string` in `base` (`2` through `36`) into a signed `BIGINT`. Supports optional leading sign and `0x`/`0X` prefix for base `16`. Returns `0` for an empty string or one starting with `\0`. |
| `SHA2(value, bits)` | Lowercase hexadecimal digest for `VARCHAR` or `VARBYTE`. Accepts `bits` of `0` (treated as `256`), `224`, `256`, `384`, or `512`; other values return an empty string (`''`). |
| `FUNC_SHA1(value)` | 40-character lowercase hexadecimal SHA-1 digest for `VARCHAR` or `VARBYTE`. `SHA1` and `SHA` are synonyms. |
| `FNV_HASH(value [, seed])` | 64-bit FNV-1a `BIGINT` hash with optional `BIGINT` seed for chaining. Supports `CHAR`, `VARCHAR`, `VARBYTE`, `SMALLINT`, `INTEGER`, `BIGINT`, and `BOOLEAN`. Trailing spaces are not ignored, including the blank padding of `CHAR`. |
| `CRC32(value)` | 8-character lowercase hexadecimal CRC-32C (Castagnoli) checksum for `VARCHAR` or `VARBYTE`. |
| `IS_VALID_JSON(json_string)` | `true` when `json_string` is a valid JSON object, `false` otherwise (including arrays, scalars, and empty strings), `NULL` for `NULL`. |
| `IS_VALID_JSON_ARRAY(json_string)` | `true` when `json_string` is a valid JSON array, `false` otherwise (including objects, scalars, and empty strings), `NULL` for `NULL`. |
| `JSON_EXTRACT_ARRAY_ELEMENT_TEXT(json_string, pos [, null_if_invalid])` | The element at zero-based index `pos` as `TEXT`. Returns `NULL` for negative or out-of-bounds indices and JSON `null`. Invalid or non-array JSON fails with SQLSTATE `22023` unless `null_if_invalid` is `true`, in which case it returns `NULL`. |

```sql
SELECT LEN('cat   '), CHARINDEX('Red', 'Amazon Redshift'), STRTOL('0xf', 16);
SELECT SHA2('Amazon Redshift', 256), FUNC_SHA1('Amazon Redshift'), FNV_HASH('Amazon Redshift'), CRC32('Amazon Redshift');
SELECT IS_VALID_JSON('{"a":1}'), IS_VALID_JSON_ARRAY('[1,2]'), JSON_EXTRACT_ARRAY_ELEMENT_TEXT('["a","b","c"]', 1);
```

See AWS's [string functions](https://docs.aws.amazon.com/redshift/latest/dg/String_functions_header.html),
[hash functions](https://docs.aws.amazon.com/redshift/latest/dg/hash-functions.html), and
[JSON functions](https://docs.aws.amazon.com/redshift/latest/dg/json-functions.html).

## Conditional expressions

The proxy rewrites Redshift's conditional expressions into PostgreSQL's `COALESCE` and `CASE` expressions, preserving native type resolution and short-circuit evaluation:

| Expression | Rewrite | Notes |
| --- | --- | --- |
| `NVL(a, b, ...)` | `COALESCE(a, b, ...)` | Requires at least 2 arguments. |
| `NVL2(expr, not_null, is_null)` | `(CASE WHEN (expr) IS NOT NULL THEN (not_null) ELSE (is_null) END)` | Requires exactly 3 arguments. When `not_null` is a string literal or an explicit cast to a character type, `is_null` is cast to `VARCHAR`, as Redshift does. A character column mixed with a numeric `is_null` needs an explicit cast. |
| `DECODE(expr, search, result, ..., [default])` | `(CASE WHEN (expr) IS NOT DISTINCT FROM (search) THEN (result) ... ELSE (default or NULL) END)` | Treats two `NULL` values as equal. Two-argument `decode(text, text)` stays PostgreSQL's built-in binary decoder. |

Calls inside `CREATE PROCEDURE`, `CREATE FUNCTION`, and `DO` dollar-quoted SQL/PL/pgSQL bodies are rewritten recursively. With more than one search value, `DECODE` becomes a `CASE` over `floci_internal.decode_index(ARRAY[expr, search, ...])`, which evaluates `expr` once and every search value. When `expr` is a column, a number or a plain value with a cast, such as `CAST(n AS int)` or `n::numeric(10,2)`, and a search value is more than a literal, the search values are compared in order instead and the ones after the match are not evaluated, except that PostgreSQL computes a constant such as `1/0` before it reads any row. Only the selected result is evaluated. Calls nested more than 100 levels deep are not rewritten.

## SELECT TOP

The proxy rewrites `SELECT TOP n` into a `LIMIT n` at the end of the same query, after its `ORDER BY`:

```sql
SELECT TOP 10 salesid, qty FROM sales ORDER BY qty DESC;
SELECT TOP 3 DISTINCT sellerid FROM sales ORDER BY sellerid;
```

Each `TOP` limits only its own query, so it works in a subquery, a common table expression, one branch of a `UNION`,
`INTERSECT` or `EXCEPT`, `CREATE TABLE AS`, `INSERT INTO ... SELECT`, a cursor, and the body of a procedure or function.
`n` is an integer literal and comes before `DISTINCT` or `ALL`. As on Redshift, a query with both `TOP` and `LIMIT`
fails: here it is a PostgreSQL syntax error (SQLSTATE `42601`).

The proxy does not read the query of an `UNLOAD` or a string that a procedure runs with `EXECUTE`, so `TOP` fails there.

## Aggregate and window functions

These Redshift functions work as an aggregate or with an `OVER` clause, except where noted:

| Function | Behavior |
| --- | --- |
| `LISTAGG([DISTINCT] expr [, 'delimiter']) [WITHIN GROUP (ORDER BY ...)]` | Skips `NULL` values and empty strings. `DISTINCT` ignores trailing blanks and keeps the first value in the sort order. A result over 65,535 bytes fails with `Result size exceeds LISTAGG limit` (SQLSTATE `54000`). |
| `MEDIAN(expr)` | Ignores `NULL` values and interpolates between the two middle values. Integers and `DECIMAL` return `DECIMAL`, `REAL` and `DOUBLE PRECISION` return `DOUBLE PRECISION`, and `DATE`, `TIMESTAMP` and `TIMESTAMPTZ` return their own type. |
| `RATIO_TO_REPORT(expr) OVER (...)` | Window function only. Returns `DOUBLE PRECISION`, and `NULL` when the total is zero. |
| `APPROXIMATE COUNT(DISTINCT expr)` | Aggregate only. Counts exactly, where Redshift allows a relative error of about 2%. |

```sql
SELECT buyerid, LISTAGG(salesid, ',') WITHIN GROUP (ORDER BY salesid) FROM sales GROUP BY buyerid;
SELECT sellerid, qty, MEDIAN(qty) OVER (PARTITION BY sellerid), RATIO_TO_REPORT(qty) OVER () FROM sales;
SELECT APPROXIMATE COUNT(DISTINCT buyerid) FROM sales;
```

Floci accepts some queries that Redshift refuses: several of these functions with different `ORDER BY` values in one
query, together with other `DISTINCT` aggregates, or with an `ORDER BY` in their `OVER` clause. Redshift documents the
`LISTAGG` delimiter as a string constant. Floci checks it by value: a delimiter that differs between the rows of a group
fails with `LISTAGG delimiter must be a constant` (SQLSTATE `22023`), while a column with one value is accepted. The
`enable_large_strings_opt_in` parameter, which raises the `LISTAGG` limit, is not supported. All of them except
`MEDIAN` are rewritten by the proxy, which does not read the query of an `UNLOAD` or a string that a procedure runs
with `EXECUTE`, so they fail there.

## Cross-region snapshot copy

`EnableSnapshotCopy` makes a background sweep (`FLOCI_SERVICES_REDSHIFT_SNAPSHOT_COPY_SWEEP_INTERVAL_SECONDS`, 60 by default) copy the cluster's snapshots to the destination Region.

- **Only newer snapshots are copied.** A snapshot taken before copy was enabled stays where it is, as does a snapshot of a cluster whose copy was later disabled.
- **A copy is a separate snapshot in the destination Region.** It keeps the source's identifier, cluster identifier and type, gets an ARN in the destination Region, reports `SourceRegion`, and carries the copy grant's `KmsKeyId` when the cluster has one. `DescribeClusterSnapshots`, `DeleteClusterSnapshot`, `RestoreFromClusterSnapshot` and the tagging actions use the copy when the request's Region has one, and the snapshot itself otherwise.
- **The dump is copied to its own file.** Copies live under `<persistent-path>/redshift-dumps/<account>/copies/<region>/`, in `memory` mode in a [directory of the run](../configuration/storage.md#files-of-a-run-in-memory-mode).
- **Copies are independent of the source.** Deleting the source snapshot leaves the copy, and deleting a copy does not bring it back: the source remembers the Regions it was carried to. A copy interrupted by a restart is finished by the next sweep without a second dump.
- **Hybrid storage can lose a copy after a crash.** The copy is written before the source is marked, but hybrid storage flushes in the background and does not report a failed write. If the copy's write fails and the source's succeeds, a crash before the next flush leaves the source marked as copied without a copy, and later sweeps skip it. Persistent and WAL storage report the failed write before the source is marked, so a crash there leaves the snapshot to be copied again.
- **Retention.** Copied automated snapshots follow the cluster's current `RetentionPeriod`, so `ModifySnapshotCopyRetentionPeriod` changes existing ones. Copied manual snapshots keep the `ManualSnapshotRetentionPeriod` they were copied with; `-1` keeps them until deleted. Retention counts from the source snapshot's creation time.
- **The cluster store has no Region.** A cluster restored from a copy is created in the same store as every other cluster, as before.

## Scheduled actions

A scheduled action pauses or resumes a provisioned cluster on a schedule. A background sweep runs the latest invocation that came due since it last looked, once, so a long downtime does not replay missed invocations and nothing before an action was created, rescheduled or enabled again runs. With IAM enforcement on, the action's role has to trust `scheduler.redshift.amazonaws.com` and allow `redshift:PauseCluster` or `redshift:ResumeCluster` on the cluster. A failing invocation, such as pausing a cluster that is already paused, is logged and the sweep goes on. Actions are removed with their cluster. Only `PauseCluster` and `ResumeCluster` targets are supported. A cron schedule whose invocations are less than one hour apart is refused with `InvalidSchedule`, as in AWS. Memory storage forgets actions on restart.

In a CloudFormation stack, `AWS::Redshift::ScheduledAction` creates a real scheduled action. `Ref` returns its name; `Fn::GetAtt` supports `State` and `NextInvocations`, a list, both read when the stack provisions the resource. Changing `ScheduledActionName` replaces the action. Every other property updates it in place through `ModifyScheduledAction`, so a property removed from the template keeps its last value, which is what the resource handler AWS publishes does. A failed stack update puts the action back as it was, and stack deletion removes it. A `ResizeCluster` target fails the resource with `ScheduledActionTypeUnsupported`. The attributes follow the [CloudFormation resource schema](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-redshift-scheduledaction.html).

## Usage limits

A usage limit caps how much of a feature a provisioned cluster may use in a period: data scanned by Redshift Spectrum or cross-Region data sharing, or time spent on concurrency scaling or on extra compute for automatic optimization. Floci stores a limit and returns it as created. It does not meter those features, so a limit is never breached: no `BreachAction` runs, no CloudWatch metric is emitted and `Period` resets nothing.

- **Feature and limit type.** `spectrum` and `cross-region-datasharing` take `data-scanned`; `concurrency-scaling` and `extra-compute-for-automatic-optimization` take `time`. Any other pair, or an `Amount` below 1, is `InvalidUsageLimit`. A value outside a parameter's list is `InvalidParameterValue`.
- **Duplicates.** A cluster can hold several limits of one feature. A limit with the same feature, period, amount and breach action as an existing one of that cluster is `UsageLimitAlreadyExists`. AWS does not publish its rule, so Floci refuses only an identical limit. `ModifyUsageLimit` refuses a change into one with `InvalidUsageLimit`, the fault that operation models.
- **Lookups.** `DescribeUsageLimits` with a `UsageLimitId` that names nothing returns an empty list, and with an unknown `ClusterIdentifier` returns `ClusterNotFound`. `ModifyUsageLimit` and `DeleteUsageLimit` return `UsageLimitNotFound`.
- **Tags.** `CreateTags`, `DeleteTags` and `DescribeTags` take a limit's ARN, `arn:aws:redshift:<region>:<account>:usagelimit:<usage-limit-id>`, and `DescribeTags` lists limits under the resource type `usagelimit`.
- **Lifetime.** Limits belong to the Region of their cluster and are removed with it.
- **Not modeled.** The quota on the number of limits of a feature (`LimitExceededFault`) and the cluster state check (`InvalidClusterState`) are not applied: a paused cluster takes a limit.

## Redshift-managed VPC endpoints

A Redshift-managed VPC endpoint gives clients in another VPC or another AWS account a private address for a provisioned cluster. Floci records endpoints and cross-account authorizations and returns them in the shape of the API model. It creates no VPC endpoint and no network interface in EC2, so nothing is routed through the endpoint: its `Address` and `Port` are the cluster's own, read again on every answer, which is where a client can actually connect.

- **Names.** An endpoint name is unique in a Region of an account: 1 to 30 letters, digits or hyphens, starting with a letter, with no consecutive or trailing hyphens. Any other name is `InvalidParameterValue`, and a name already taken is `EndpointAlreadyExists`.
- **Cluster and subnet group.** `CreateEndpointAccess` needs a `ClusterIdentifier` and a `SubnetGroupName` of the Region: an unknown cluster is `ClusterNotFound` and an unknown subnet group is `ClusterSubnetGroupNotFoundFault`.
- **VPC endpoint.** `VpcEndpoint` carries a generated `VpcEndpointId`, the `VpcId` of the subnet group, and one network interface with a generated id in the group's first subnet, with that subnet's Availability Zone. A subnet group over subnets EC2 does not know has no `VpcId` and no zone. `PrivateIpAddress` is not reported.
- **Security groups.** `VpcSecurityGroups` lists the groups given, each `active`. None is assumed when the request leaves them out, and the ids are not checked against EC2. `ModifyEndpointAccess` replaces the whole list, and a request without groups leaves it as it was.
- **Status.** An endpoint is `active` as soon as it is created or modified, and `DeleteEndpointAccess` returns it as `deleting` and removes it at once.
- **Lookups.** `DescribeEndpointAccess` lists endpoints created by the caller as well as cross-account endpoints targeting the caller's clusters. An `EndpointName` that names nothing visible returns `EndpointNotFound`, and an unknown local `ClusterIdentifier` returns `ClusterNotFound`. `VpcId` matches the VPC of the endpoint's subnet group.
- **Cross-account grants.** A cluster owner grants another account permission with `AuthorizeEndpointAccess` for all VPCs (`VpcIds` omitted) or for listed `VpcIds` (calling again with new `VpcIds` adds them to an existing VPC-restricted grant; duplicates return `EndpointAuthorizationAlreadyExists`, and self-grants return `UnsupportedOperation`). A grantee's `CreateEndpointAccess` with `ResourceOwner` succeeds only while an active grant covers its subnet group's VPC, otherwise returning `AccessToClusterDenied`. `DescribeEndpointAuthorization` lists grants from the grantor perspective by default (`Account` filters `Grantee`) or from the grantee perspective with `Grantee=true` (`Account` filters `Grantor`), reporting live `ClusterStatus` and `EndpointCount`. `RevokeEndpointAccess` revokes either the full grant or listed `VpcIds`; when active grantee endpoints exist in the revoked scope, `Force=false` returns `InvalidAuthorizationState` and `Force=true` deletes those endpoints before revoking.
- **Lifetime.** Endpoints and endpoint authorizations belong to the Region of their cluster and are removed with it across accounts. An endpoint keeps the VPC it was created with when its subnet group is changed or deleted.
- **Not modeled.** The requirement that the cluster has cluster relocation or Multi-AZ turned on, the cluster state check (`InvalidClusterState`), the quotas (`EndpointsPerClusterLimitExceeded`, `EndpointsPerAuthorizationLimitExceeded`, `EndpointAuthorizationsPerClusterLimitExceeded`) and the cluster's `Endpoint.VpcEndpoints` member are not applied: a paused single-AZ cluster takes an endpoint and an authorization.

## Automated snapshots

Clusters take automated SQL-dump snapshots using their associated snapshot schedule. Use
`CreateSnapshotSchedule` followed by `ModifyClusterSnapshotSchedule` to attach a schedule.
Without an attached schedule, a cluster uses `rate(8 hours)`. Schedules run in UTC and accept
`rate(1 hour)` through `rate(24 hours)`, `rate(1 day)`, Redshift's three-field shorthand such
as `cron(0 9,17 MON-FRI)`, and full six-field cron expressions. Field ranges and near-term
execution spacing are validated; overlapping executions less than one hour apart are rejected
within a 400-day lookahead. The worker also enforces at least one hour between actual backups.

`CreateCluster` and `ModifyCluster` accept `AutomatedSnapshotRetentionPeriod` from 0 to 35 days,
with a default of 1. Zero disables automation and removes automated snapshots; RA3 and RG node
families require 1 to 35 days. Decreasing retention cleans up expired automated snapshots.
The newest automated snapshot is kept even after its retention period, until automation is
disabled or the cluster is deleted. Manual snapshots are unaffected. `DescribeClusterSnapshots`
returns `SnapshotType` and accepts `SnapshotType=automated` or `manual`. Automated snapshots
can be restored with `RestoreFromClusterSnapshot`; `DeleteClusterSnapshot` refuses their
manual deletion with `InvalidClusterSnapshotState`.

The background sweep checks all owning accounts, takes dumps only for available clusters, and
removes automated backups left by deleted clusters. Checkpoints use the Redshift storage mode
and survive restart. A failed dump leaves its occurrence retryable and removes partial output.
A committed dump is reused if saving its checkpoint failed. Cluster operations and concurrent
sweeps share resource locks. Changing or reattaching a schedule starts a new scheduling anchor.

These backups are full PostgreSQL dumps using the existing Docker backend. Floci does not
implement AWS's data-change-based trigger or incremental snapshot storage. Missed occurrences
are coalesced to one current backup, which contains the data at dump time, rather than replayed
as historical backups. Older persisted clusters acquire their initial scheduling anchor on the
first sweep. Cleanup after deleting a cluster runs on the next sweep.

## CloudWatch metrics

Floci publishes metrics for every `available` cluster to the `AWS/Redshift` CloudWatch namespace once a minute, each stamped with the minute that ended. The only dimension is `ClusterIdentifier`.

Each minute is attempted at most once per publisher lifetime. After a pause, overdue ticks skip minutes already attempted instead of publishing duplicate samples. Failed writes are not retried within the same minute because they may already have stored some samples.

| Metric | Unit | Value |
| --- | --- | --- |
| `HealthStatus` | `Count` | `1` while the cluster is `available` |
| `MaintenanceMode` | `Count` | `0`; Floci models no maintenance windows |
| `DatabaseConnections` | `Count` | Clients currently connected through the cluster's auth proxy |

A cluster that is not `available` (for example `creating`, `deleting` or `failed`) publishes nothing, and `DatabaseConnections` is omitted for a cluster whose proxy is not running. A reboot keeps the status `available`, so `HealthStatus` stays `1` during it and `DatabaseConnections` is omitted until the proxy is back. `DatabaseConnections` counts PostgreSQL wire-protocol clients only: the [Redshift Data API](redshift-data.md) reaches the database around the proxy, so its connections are not counted. Datapoints older than 15 days are dropped hourly.

```bash
aws --endpoint-url http://localhost:4566 cloudwatch get-metric-statistics \
  --namespace AWS/Redshift --metric-name HealthStatus \
  --dimensions Name=ClusterIdentifier,Value=my-cluster \
  --start-time "$(date -u -d '-10 minutes' +%FT%TZ)" --end-time "$(date -u +%FT%TZ)" \
  --period 60 --statistics Sum
```

Set `FLOCI_SERVICES_REDSHIFT_CLOUDWATCH_METRICS_ENABLED=false` to turn publishing off. Publishing also requires the CloudWatch Metrics service to be enabled.

## DynamoDB zero-ETL

As in AWS, `SourceArn` is a DynamoDB table ARN and `TargetArn` is a Redshift Serverless namespace
ARN. Floci also accepts a DynamoDB stream ARN as the source and a provisioned cluster ARN
(`arn:aws:redshift:<region>:<account>:cluster:<identifier>`) as the target. A source table that
does not exist is refused with `IntegrationSourceNotFoundFault`, and a namespace that does not exist
with `IntegrationTargetNotFoundFault`. A source stream that does not exist is refused with DynamoDB's
`ResourceNotFoundException`, and a provisioned cluster target that does not exist with `ClusterNotFound`.

```bash
aws --endpoint-url http://localhost:4566 redshift create-integration \
  --integration-name orders-zero-etl \
  --source-arn arn:aws:dynamodb:us-east-1:000000000000:table/orders \
  --target-arn arn:aws:redshift-serverless:us-east-1:000000000000:namespace/<namespace-id>
```

A namespace target is written through the namespace's workgroup, into the namespace's database as
its admin user. Until the namespace has a workgroup, polling fails and the integration reports
`failed`; it becomes `active` on the first poll after the workgroup exists.

AWS reads the changes of a table source without DynamoDB Streams. Floci reads them from the table's
latest stream, so a table source replicates changes only while the table has one, and a table that
never had a stream gets its initial backfill only. The integration picks up a stream turned on after
it was created, and moves to the new stream when streams are turned off and on again.

Each stream record is written to a stable landing table named `floci_zetl_<integration-id>`.
The landing table stores the event id, event name, source, region, sequence number, creation time,
and DynamoDB keys and images as JSON text. Record event ids are unique, so retries are idempotent.

The integration consumer keeps its own checkpoint for each stream shard and does not share Lambda
event source mapping state. A batch is checkpointed only once it is written, so a failed write is
retried with the same records. After a Floci restart the consumer resumes from the trim horizon,
because native stream records are volatile. Deleting an integration stops its consumer while
retaining the landing table.

Items already present in the source table when `CreateIntegration` runs are backfilled into the
landing table with a paginated `Scan`, one page per poll tick, and the scan resumes after a Floci
restart. While the backfill runs, `DescribeIntegrations` reports `Status` as `syncing` (as a Floci
approximation to indicate that initial backfill is in progress); it becomes `active` once the scan is
exhausted. The landing table is an append-only log, so an item changed while its table is still being
backfilled can appear twice: once from the scan and once from the stream.

#### Current-state table

Beside the landing log, the integration projects the source table's current item state into a table
shaped as AWS shapes it: in the target database's `public` schema, under the DynamoDB table's name,
with one column per key attribute and a `value` column holding the whole item in DynamoDB JSON. AWS
types `value` as SUPER. Floci's data plane is PostgreSQL, so `value` is `jsonb` and a path is read with
the JSON operators: `value->'payload'->'L'->0->>'S'` here is `"value"."payload"."L"[0]."S"` on Redshift.

```sql
SELECT id, value->'note'->>'S' AS note FROM public."orders";
```

- Key columns take the DynamoDB key types: `S` is `TEXT`, `N` is an unbounded `NUMERIC`, which holds
  every DynamoDB number exactly where AWS's `NUMERIC(38,18)` would round or overflow, `B` is `BYTEA`. The
  partition key comes first, then the sort key, and together they are the primary key. Every other
  attribute lives only in `value`, so items of differing shape need no schema change.
- The backfill scan upserts each item it reads. A stream record names a key, and the key is projected as
  the source holds it at that moment: the item is upserted, or deleted when the source no longer has it.
  The record's own images, and its event type, are not used, so a record replayed after the scan read a
  newer version of its item, or after the item changed again, cannot put an older image over the newer
  row: every record of a key projects the same state, and a batch projects each key once. The cost is one
  `GetItem` per key per batch, and the table shows each key's latest state, not every intermediate one,
  as AWS's incremental exports do. AWS refreshes every 15 to 30 minutes; Floci applies each poll.
- Changes are applied after the batch has landed, in one transaction. The projection is idempotent, so an
  item projected twice, once from the scan and once from the stream, leaves the same state.
- The integration marks its table as its own, with a comment naming the integration
  (`floci-zetl-integration:<integration-id>`, see `obj_description`). A table that an earlier integration
  of the source marked is dropped and made afresh by the next one, so an item deleted from the source in
  between does not survive and a source made again with other keys, or the same key name under another
  type, does not meet its predecessor's columns. A table nobody marked, one the user already has under that
  name, is refused and left alone, and so is one that another integration still running marked (two
  sources sharing a table name, such as the same name in two Regions, cannot share one target table).
- The current-state table never holds back the landing log. A projection that cannot be written (a
  refused table, a table dropped under the integration, an unreachable target) is logged as a warning
  once, and the integration keeps landing and checkpointing its records. Each poll tries to make the table
  again, and once it can, the backfill starts over (`syncing`) and the scan fills it, since changes that
  landed in the meantime never reached it. A table dropped and made again while the integration runs is
  filled the same way.
- A table name or key column name longer than 63 bytes is refused. AWS accepts up to 127 characters, but
  PostgreSQL truncates identifiers past 63 bytes, so two longer names could silently share a table.
- The table lives in the same database as the user's own tables (`dev` on a cluster, the namespace's
  database on Serverless), not in a database created from the integration, and is kept when the
  integration is deleted, as AWS keeps replicated data.
- An integration persisted before this table existed scans its source again at the next start to fill
  it; the landing log keeps each event once, so the rerun adds no rows there.

### S3 event integrations

`CreateIntegration` also takes an Amazon S3 bucket as the source (`arn:aws:s3:::<bucket>`), the first step of
auto-copy. The target is a Serverless namespace ARN, or the provisioned cluster ARN described above; AWS's
`arn:aws:redshift:<region>:<account>:namespace:<id>` form of a provisioned target is not accepted yet.
`SourceType` is `s3-event-notifications`, and the `source-types` filter of `DescribeIntegrations` matches it.

```bash
aws --endpoint-url http://localhost:4566 redshift create-integration \
  --integration-name lake-auto-copy \
  --source-arn arn:aws:s3:::my-bucket \
  --target-arn arn:aws:redshift-serverless:us-east-1:000000000000:namespace/<namespace-id>
```

The bucket has to exist in the caller's account (`IntegrationSourceNotFoundFault` otherwise), to be in the
Region of the integration, and to have no period in its name. A bucket with no stored Region is treated as
Floci's default Region. Its ARN must have empty Region and account fields and the integration's partition. A provisioned
target must match the local cluster's full ARN (`IntegrationTargetNotFoundFault` otherwise).
A bucket joins a target once (`IntegrationConflictOperationFault`), and a
target takes at most 50 S3 event integrations (`IntegrationQuotaExceededFault`). Those two fault names are
Floci's reading of the AWS API's fault list; their messages are not captured from AWS.

The integration is `active` as soon as it is created, where AWS reports `creating` first. It enables
automatic ingestion for matching [COPY JOB](#copy-job) definitions. Integration creation does not check
the bucket notification policy, namespace resource policy or existing bucket notifications. Loading still
checks the job's IAM role and S3 access. Manual `COPY JOB RUN` works independently of the integration.

### Renaming and tagging

`ModifyIntegration` takes the integration's ARN and a new `IntegrationName`, a new `Description`, or
both. A name another integration of the Region already has is refused with
`IntegrationAlreadyExistsFault`, and an ARN that names no integration with `IntegrationNotFoundFault`.
The change is applied within the call: the integration is modified in whatever state it is in and
never reports `modifying`, and replication carries on under the new name.

`CreateTags`, `DeleteTags` and `DescribeTags` take an integration's ARN, and `DescribeTags` lists
integrations under the resource type `integration`.

### CloudFormation

`AWS::Redshift::Integration` creates a real integration, DynamoDB zero-ETL or S3 event. `Ref` returns
its ARN; `Fn::GetAtt` supports `IntegrationArn` and `CreateTime`. A template that gives no
`IntegrationName` gets a generated one. Changing `IntegrationName` renames the integration through
`ModifyIntegration`, and a template that drops the name keeps the one the integration has. `Tags`
update in place, keeping tags added outside the stack. Changing `SourceArn`, `TargetArn`, `KMSKeyId`
or `AdditionalEncryptionContext` replaces the integration: the new one is created first and the old
one deleted once the update commits. The old integration is still there when the new one is created,
so two replacements fail and leave the stack as it was. One that keeps a name the template gives fails
with `IntegrationAlreadyExistsFault`. One of an S3 event integration that changes only `KMSKeyId` or
`AdditionalEncryptionContext` fails with `IntegrationConflictOperationFault`, since the old
integration still joins that bucket to that target. A failed stack update puts the name and the tags
back, and stack deletion removes the integration. The resource is complete as soon as the integration is created,
where AWS waits for it to become `active`. `CreateTime` is written as the resource handler AWS
publishes writes it, `2026-12-28T22:07:37.000049Z` for a time 49 ms into the second. The properties
and attributes follow the
[CloudFormation resource schema](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-redshift-integration.html).

### Resource policies

A zero-ETL integration needs a resource policy on its target that lets the source in.
`PutResourcePolicy`, `GetResourcePolicy` and `DeleteResourcePolicy` take the ARN of a Redshift
Serverless namespace or of a provisioned cluster, so `aws_redshift_resource_policy` applies as it
does on AWS:

- The policy must be a nonempty JSON object, or the call is refused with `InvalidPolicyFault` before
  the resource is looked up.
- The policy is stored the way AWS returns it: `Version` and `Statement` first, each statement's
  `Effect`, `Principal`, `Action`, `Resource` and `Condition` first, other keys after them in the
  order sent, pretty-printed. The provider compares policies by content, so this causes no drift.
- A namespace that does not exist is `ResourceNotFoundFault` ("The requested namespace doesn't
  exist."), as is a cluster that does not exist, or a resource without a policy on
  `GetResourcePolicy` and `DeleteResourcePolicy`.
- An ARN in another Region, a namespace id that is not a UUID, and an ARN of any other resource type
  (a workgroup, a snapshot) are `InvalidParameterValue`, with AWS's messages.
- Deleting the namespace or cluster deletes its policy.
- Floci does not evaluate the policy: `CreateIntegration` does not require one.

```bash
aws --endpoint-url http://localhost:4566 redshift put-resource-policy \
  --resource-arn arn:aws:redshift-serverless:us-east-1:000000000000:namespace/<namespace-id> \
  --policy '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"redshift.amazonaws.com"},"Action":"redshift:AuthorizeInboundIntegration","Resource":"*"}]}'
```

### EventBridge events

As an integration changes state, Floci sends `aws.redshift` events to the default EventBridge bus
of the integration's account and Region, as AWS does for zero-ETL integrations. No subscription is
needed: a rule on `source = aws.redshift` receives them. The `detail-type` is
`Redshift Integration Monitoring`, and the event IDs, severities and messages follow the
[AWS event table](https://docs.aws.amazon.com/redshift/latest/mgmt/integration-event-notifications.html).
`resources` holds the integration ARN.

| Event ID | Severity | Sent when |
| --- | --- | --- |
| `REDSHIFT-INTEGRATION-EVENT-0003` | INFO | The integration starts or resumes synchronizing (`syncing`) |
| `REDSHIFT-INTEGRATION-EVENT-0000` | INFO | The initial backfill finishes and the integration becomes `active` |
| `REDSHIFT-INTEGRATION-EVENT-0013` | INFO | The integration returns to `active` after a failure |
| `REDSHIFT-INTEGRATION-EVENT-0007` | ERROR | The consumer fails to write and the integration becomes `failed` |
| `REDSHIFT-INTEGRATION-EVENT-0002` | INFO | `DeleteIntegration` starts |
| `REDSHIFT-INTEGRATION-EVENT-0001` | INFO | `DeleteIntegration` finishes |

The `detail` object carries `eventId`, `severity`, `category`, `message` and `integrationArn`.
AWS does not publish a JSON example of the `detail` of these events, so these field names are
Floci's representation of the table's columns, not a claim of byte-for-byte AWS parity.
Floci sends only the events its DynamoDB integration can raise: the Aurora, primary-key,
data-type, pause and resume, serverless restore and modification events do not occur here. Delivery
is best effort. It is skipped when the EventBridge service is disabled, a refused or failed
delivery is logged, and neither changes the outcome of the Redshift operation.

`CREATE DATABASE ... FROM INTEGRATION` is supported for RDS and Aurora PostgreSQL integrations only;
see [Zero-ETL integrations with Amazon Redshift](rds.md#zero-etl-integrations-with-amazon-redshift).
For a DynamoDB integration it fails with SQLSTATE `0A000`. History mode and `SVV_INTEGRATION*` views
are not supported, and a provisioned cluster's namespace ARN (`arn:aws:redshift:<region>:<account>:namespace:<id>`)
is not accepted as a target.

## CloudFormation

Floci provisions these resource types:

- `AWS::Redshift::Cluster`
- `AWS::Redshift::ClusterParameterGroup`
- `AWS::Redshift::ClusterSubnetGroup`
- `AWS::Redshift::ClusterSecurityGroup`

### Cluster Provisioning and References

For `AWS::Redshift::Cluster`:

- `Ref` returns the cluster identifier.
- `Fn::GetAtt` exposes `Endpoint.Address`, `Endpoint.Port`, and `ClusterNamespaceArn` (synthesised, stable).

Replacement occurs if `ClusterIdentifier`, `DBName`, `MasterUsername`, or `ClusterSubnetGroupName` changes. Other properties (such as `NodeType`, `MasterUserPassword`, `ClusterParameterGroupName`, and `VpcSecurityGroupIds`) update in place.

`SnapshotIdentifier` restores the snapshot's SQL dump into the new cluster rather than creating
an empty database. The snapshot must exist in the current account. The restored cluster inherits
the snapshot's admin username and password, so `MasterUserPassword` can be omitted. The template's
`MasterUsername` and `MasterUserPassword` do not override snapshot credentials during creation;
a later in-place update can change the password. `ManageMasterPassword` instead generates a new
password and stores it in a Redshift-owned Secrets Manager secret.

Changing, adding, or removing `SnapshotIdentifier` replaces the cluster. Updates that keep the
same snapshot modify the existing cluster without replaying the dump, preserving rows written
since restoration. A failed replacing update restores the original physical id and attributes
through the existing replacement rollback mechanism. `Ref`, `Endpoint.Address`, `Endpoint.Port`,
and `ClusterNamespaceArn` identify the restored cluster.

```yaml
Warehouse:
  Type: AWS::Redshift::Cluster
  Properties:
    ClusterIdentifier: restored-warehouse
    NodeType: ra3.large
    ClusterType: single-node
    DBName: dev
    MasterUsername: admin
    SnapshotIdentifier: warehouse-backup
```

For `AWS::Redshift::ClusterParameterGroup`, `Parameters` is applied via `ModifyClusterParameterGroup` on both create and update. `Description` and `ParameterGroupFamily` are replacement properties, matching AWS: changing either creates a new parameter group instead of reusing the prior one.

### Table restore

`RestoreTableFromClusterSnapshot` lifts the table's `CREATE TABLE` statement and its rows out of the snapshot's dump and replays them, renamed, in one transaction. The cluster must be `available` and the snapshot must be an available snapshot of it. Floci differs from AWS in these ways:

- The restore runs inside the request. The response shows `PENDING`, and `DescribeTableRestoreStatus` already reports `SUCCEEDED` or `FAILED`, with the reason in `Message`. `InProgressTableRestoreQuotaExceededFault` is never returned.
- A snapshot covers one database, `dev`. A `SourceDatabaseName` or table the snapshot does not hold is refused with `InvalidTableRestoreArgument`. A target table that already exists, or a target schema or database that does not, ends the request in `FAILED` and leaves nothing behind.
- Only the definition and the rows are restored. Constraints, defaults that read a sequence and ownership are not. A partitioned table is refused with `InvalidTableRestoreArgument`, because its rows live in its partitions.
- Names are matched ignoring case unless `EnableCaseSensitiveIdentifier` is `true`, and folded to lower case in the target otherwise.
- The status of a deleted cluster's requests is dropped when they are next listed, so a cluster recreated under its name can inherit a request made against its predecessor if nothing listed them in between.

### Gaps and Limitations

- `Port` is ignored: Floci assigns the dynamic host proxy port returned in `Endpoint.Port`.
- `DBName` other than `dev` is ignored: the emulated PostgreSQL container database is always `dev`.
- `NumberOfNodes` is stored as metadata on create, restore, modify, and resize, but every emulated cluster is still backed by a single PostgreSQL container.
- `ManageMasterPassword` creates a Redshift-owned Secrets Manager secret. The secret contains the
  managed username, password, endpoint, port, and database name. `MasterPasswordSecretKmsKeyId`
  selects the KMS key used for the secret metadata and is validated through KMS. Switching managed
  password mode or its KMS key in place is not implemented. `RotateSecret` and scheduled rotation
  update both the cluster's master password and its secret value; rotation requires an available
  cluster and does not use a Lambda function.
- Snapshot restoration has the same limitations as `RestoreFromClusterSnapshot`: snapshots are
  local SQL dumps, not a full Redshift engine image.
- Snapshot sharing is recorded on the snapshot. `AuthorizeSnapshotAccess` adds the account to
  `AccountsWithRestoreAccess` and `RevokeSnapshotAccess` removes it, so a snapshot deleted and taken again under
  the same name starts with no grant. Only a manual, available snapshot can be shared. A shared snapshot can be
  described and restored by the account it is shared with, and by no other action. The caller's own identity
  policies are the IAM filter's to check when IAM enforcement is on. A snapshot carrying a `KmsKeyId`, which in
  Floci is a copy made into another Region under a snapshot copy grant, also needs `kms:Decrypt` on that key under
  IAM enforcement, from the key policy and the caller's own policies, with `kms:ViaService` as
  `redshift.<region>.amazonaws.com`. A grant made without a key copies under the AWS managed `alias/aws/redshift`,
  whose key policy lets every principal of the account use it through Redshift, so the caller needs no
  `kms:Decrypt` of its own unless its policies explicitly deny it. KMS grants are not evaluated, and a snapshot
  copied to another Region is shared only through the Region it was taken in.
- `AWS::Redshift::ClusterSecurityGroup` is accepted as metadata: Floci does not emulate the legacy EC2-Classic security group model.

## Configuration

| Variable | Default | Description |
|----------|---------|-------------|
| `FLOCI_SERVICES_REDSHIFT_ENABLED` | `true` | Enable or disable Redshift |
| `FLOCI_SERVICES_REDSHIFT_AUTOMATED_SNAPSHOTS_ENABLED` | `true` | Run background automated snapshot and retention sweeps |
| `FLOCI_SERVICES_REDSHIFT_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish the `AWS/Redshift` metrics of available clusters to CloudWatch once a minute, see [CloudWatch metrics](#cloudwatch-metrics) |
| `FLOCI_SERVICES_REDSHIFT_SNAPSHOT_SWEEP_INTERVAL_SECONDS` | `60` | Delay between background snapshot sweeps |
| `FLOCI_SERVICES_REDSHIFT_SNAPSHOT_COPY_ENABLED` | `true` | Run the background sweep that copies snapshots of copy-enabled clusters to their destination Region |
| `FLOCI_SERVICES_REDSHIFT_SNAPSHOT_COPY_SWEEP_INTERVAL_SECONDS` | `60` | Delay between snapshot copy sweeps |
| `FLOCI_SERVICES_REDSHIFT_SCHEDULED_ACTIONS_ENABLED` | `true` | Run the background sweep that pauses and resumes clusters through scheduled actions |
| `FLOCI_SERVICES_REDSHIFT_SCHEDULED_ACTION_SWEEP_INTERVAL_SECONDS` | `60` | Delay between scheduled action sweeps |
| `FLOCI_SERVICES_REDSHIFT_IMAGE_VERSION` | `postgres:15-alpine` | PostgreSQL Docker image backing each cluster |
| `FLOCI_SERVICES_REDSHIFT_DEFAULT_PORT` | `5439` | Reported Redshift port hint (the real host port is dynamic and comes from `DescribeClusters`) |
| `FLOCI_SERVICES_REDSHIFT_DEFAULT_CREDENTIAL_DURATION_SECONDS` | `900` | Lifetime of `GetClusterCredentials` and `GetClusterCredentialsWithIAM` credentials when the request omits `DurationSeconds` (AWS allows 900 to 3600) |
| `FLOCI_SERVICES_REDSHIFT_SPECTRUM_MAX_ROWS` | `1000000` | Most rows Floci loads from one external table; a query that needs more fails |
| `FLOCI_SERVICES_REDSHIFT_POLL_INTERVAL_MS` | `1000` | How often (ms) S3 auto-copy jobs and DynamoDB zero-ETL integrations look for new data; auto-copy rounds down to whole seconds, at least one |
| `FLOCI_SERVICES_REDSHIFT_PROXY_BASE_PORT` | `7100` | Lowest host port the per-cluster auth proxies bind |
| `FLOCI_SERVICES_REDSHIFT_PROXY_MAX_PORT` | `7199` | Highest host port the per-cluster auth proxies bind |
| `FLOCI_SERVICES_REDSHIFT_ENDPOINT_HOST` | _(unset)_ | Hostname advertised in `DescribeClusters`; unset resolves from the Docker host |
| `FLOCI_SERVICES_REDSHIFT_PROXY_HANDSHAKE_TIMEOUT_MILLIS` | `10000` | Max time a client has to complete the startup/auth handshake before the proxy drops it |
| `FLOCI_SERVICES_REDSHIFT_PROXY_BACKEND_CONNECT_TIMEOUT_MILLIS` | `5000` | Max time the proxy waits for the backend TCP connect |
| `FLOCI_SERVICES_REDSHIFT_PROXY_MAX_CONNECTIONS` | `2000` | Max concurrent connections per proxy before new ones are refused |

Redshift needs the Docker socket so it can launch PostgreSQL containers. Each cluster's container is published on a dynamically assigned host port, returned by `DescribeClusters`.

### Docker Compose

```yaml
services:
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
```

For private registry authentication and other Docker settings see [Docker Configuration](../configuration/docker.md).

## Examples

### Management API (AWS CLI)

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Create a cluster (starts a PostgreSQL container)
aws redshift create-cluster \
  --cluster-identifier my-warehouse \
  --node-type dc2.large \
  --master-username admin \
  --master-user-password Secret123

# Read the cluster endpoint and port
aws redshift describe-clusters \
  --cluster-identifier my-warehouse \
  --query 'Clusters[0].Endpoint'

# Snapshot and restore
aws redshift create-cluster-snapshot \
  --snapshot-identifier snap-1 \
  --cluster-identifier my-warehouse
aws redshift restore-from-cluster-snapshot \
  --cluster-identifier my-warehouse-restored \
  --snapshot-identifier snap-1

# Delete
aws redshift delete-cluster \
  --cluster-identifier my-warehouse \
  --skip-final-cluster-snapshot
```

### Data plane (Python + psycopg)

```python
import psycopg

# Read host and port from DescribeClusters: the host port is dynamic.
host, port = "localhost", 32768  # e.g. Clusters[0].Endpoint.Address / .Port
with psycopg.connect(f"host={host} port={port} dbname=dev user=admin password=Secret123") as conn:
    conn.execute("CREATE TABLE people (name text)")
    conn.execute("INSERT INTO people VALUES ('Alice')")
    for row in conn.execute("SELECT * FROM people"):
        print(row)
```

### Management API (Python / boto3)

```python
import boto3

redshift = boto3.client(
    "redshift",
    endpoint_url="http://localhost:4566",
    region_name="us-east-1",
)

cluster = redshift.create_cluster(
    ClusterIdentifier="my-warehouse",
    NodeType="dc2.large",
    MasterUsername="admin",
    MasterUserPassword="Secret123",
)
print(cluster["Cluster"]["Endpoint"])
```

## SQL Interceptor

Floci's Redshift auth proxy inspects frontend queries on the PostgreSQL wire protocol and rewrites common Redshift-specific table DDL and query syntax so it runs on the plain PostgreSQL backend.

### DDL compatibility

- Redshift-only table DDL keywords are stripped before the statement is forwarded: `DISTSTYLE ALL|EVEN|KEY|AUTO`, `DISTKEY (<col>)` and column-level `DISTKEY`, `[COMPOUND|INTERLEAVED] SORTKEY (<cols>)` and column-level `SORTKEY`, and `ENCODE <codec>` for the real Redshift column encodings (`raw`, `az64`, `bytedict`, `delta`, `delta32k`, `lzo`, `mostly8`, `mostly16`, `mostly32`, `runlength`, `text255`, `text32k`, `zstd`) or `auto`.
- This rewrite only runs when the statement's first keyword is `CREATE TABLE` or `ALTER TABLE`. A `SELECT`, `INSERT`, function body, or string literal that merely contains one of these keywords keeps it. The [query rewrites](#catalog-and-query-compatibility) below still apply to such a statement. Single-quoted and dollar-quoted string literals are masked before the rewrite, so a keyword inside a quoted value (including in a later statement of a multi-statement query) is preserved.
- Columns legitimately named `distkey`, `sortkey`, or `encode` survive.

### Hash-prefixed temporary tables

For simple single-statement SQL, an unquoted, unqualified `#name` in `CREATE TABLE`,
`CREATE TEMP TABLE`, `CREATE LOCAL TEMP TABLE`, `CREATE TABLE AS`, or `SELECT INTO` creates a
session-local temporary relation. Simple `SELECT ... FROM` and `JOIN` references, `INSERT INTO`,
`UPDATE` targets and `FROM` table sources, `DELETE FROM` targets and `USING` table sources,
`DROP TABLE`, single-target `TRUNCATE [TABLE]`, `COPY` targets, and table targets and `USING` table
sources in `MERGE` use the same name. The PostgreSQL relation retains the hash in its quoted name;
unquoted names are folded to lowercase. Reusing a retained Data API session keeps its temporary
tables on the same connection. The `TRUNCATE` rewrite only normalizes the table name; it does not
change transaction semantics.

This rewrite does not cover hash-prefixed relations in nested queries or CTEs, comma-separated
relation lists, qualified or explicitly quoted hash names, or multiple SQL statements in one wire
query. Quoted values, comments, and ordinary `#` operators are left unchanged by this rewrite.

### Catalog and query compatibility

- [Date and time functions](#date-and-time-functions) such as `DATEADD`, [conditional expressions](#conditional-expressions) such as `NVL`, and [aggregate and window functions](#aggregate-and-window-functions) such as `LISTAGG` are rewritten as their own sections describe.
- PartiQL navigation into a `SUPER` value, such as `doc.a[0].b`, and casts of the result are rewritten as [SUPER and VARBYTE](#super-and-varbyte) describes.
- `QUALIFY` is rewritten into a derived table that PostgreSQL filters with `WHERE`, without adding columns to the result. It can use window functions and select-list aliases, and works in subqueries, common table expressions, `CREATE TABLE AS`, `INSERT ... SELECT`, views, and procedure and function bodies. Its limitations are:
    - `SELECT *` over `NATURAL JOIN` or `JOIN ... USING`, or over a relation whose columns the proxy cannot work out from the statement, is not rewritten, so PostgreSQL rejects the `QUALIFY`. An ordinary table is fine.
    - When a table has a column with the same name as a select-list alias, `QUALIFY` uses the column, as Redshift does. It uses the alias instead when the alias is a constant, a window function, or an aggregate, when the query has `GROUP BY` or `HAVING`, or when `FROM` uses `NATURAL JOIN` or `JOIN ... USING`. Even then, the column still wins if the alias's own expression references it, or (without `NATURAL JOIN` or `JOIN ... USING`) when a subquery or CTE in `FROM` has a column with that name. For example, `SELECT grp, SUM(amt) AS amt FROM t GROUP BY grp QUALIFY RANK() OVER (ORDER BY amt DESC) = 1` keeps the ungrouped `amt` column and PostgreSQL rejects it; repeat `SUM(amt)` in `QUALIFY` as a workaround.
    - Checking for such a column can make PostgreSQL read every column of the `FROM` tables, so a user with only column-level `SELECT` grants can get a permission error when `QUALIFY` references an alias.
    - The proxy does not read the query of an `UNLOAD` or a string that a procedure runs with `EXECUTE`, so `QUALIFY` fails there.
- A query that reads `pg_attrdef` has its `adsrc` column, which Redshift keeps and PostgreSQL 12 removed, read as `pg_get_expr(adbin, adrelid)`. The Spark Redshift connector looks up identity columns this way before a write.
- An `UNLOAD` query may leave a derived table unnamed, as in `SELECT * FROM (SELECT ...)`, which Redshift accepts and PostgreSQL 15 does not. Floci names such a table before running the query. Only a parenthesized `SELECT` or `WITH` after `JOIN`, or after the `FROM` of a `SELECT`, is named; `EXTRACT(year FROM (...))` and `x IS DISTINCT FROM (...)` are left as written.

### Redshift Spectrum Phase 1

This section describes external schemas whose database does not exist in Glue. A schema over a Glue
database supports much more: see [Relational queries](#relational-queries-over-glue-backed-external-csv-tables)
and [Glue-backed external table lifecycle](#glue-backed-external-table-lifecycle).

For a database that is not in Glue, the PostgreSQL wire proxy supports a bounded Spectrum subset for
CSV data in S3. The supported statements are:

```sql
CREATE EXTERNAL SCHEMA <schema>
  FROM DATA CATALOG DATABASE '<database>' IAM_ROLE '<role>';

CREATE EXTERNAL TABLE <schema>.<table> (<name> <type>, ...)
  STORED AS TEXTFILE LOCATION 's3://<bucket>/<prefix>/'
  TBLPROPERTIES ('skip.header.line.count'='<n>');
```

Supported column types are `VARCHAR`, `CHAR`, `INTEGER`, `BIGINT`, `DECIMAL`, `BOOLEAN`, `DATE`,
and `TIMESTAMP`. `CHAR` defaults to length 1 and `VARCHAR` defaults to length 256 when no length
is specified. CSV reads support `DELIMITER`, `QUOTE`, `ESCAPE`, `NULL AS`, and
`skip.header.line.count`. Objects under the location are read in lexicographic key order.

The query path supports `SELECT *`, explicit column projections, and simple `WHERE` predicates
over one external table. Queries with joins, grouping, ordering, subqueries, parameters, or
multiple statements are outside Phase 1 and are forwarded to PostgreSQL, which returns its own
error. Rows are materialized into a connection-local temporary table (`CREATE TEMP TABLE`) before
the rewritten query is sent to PostgreSQL. The temporary table is not visible to another
connection. Under the Extended Query protocol, the temporary table is dropped eagerly once
the cursor is exhausted or closed. Under the Simple Query protocol, the table remains
session-scoped and is cleaned up when the connection terminates, avoiding race conditions
with the streaming backend-to-client pump. Each query materializes its own table, so a
long-lived or pooled connection holds one copy per query until it closes.

For these schemas `IAM_ROLE` is parsed and retained in the external schema metadata, but Floci does not
assume the role or evaluate its IAM policy for reads. S3 authorization follows the current S3
emulator authorization mode. Formats other than CSV, partitions, `ALTER` and `DROP` are not supported
for them. A schema over a Glue database checks its role and adds Parquet, JSON through a JSON SerDe,
partitions, `ALTER TABLE ... ADD PARTITION` and `DROP`.

### Relational queries over Glue-backed external CSV tables

An external schema bound to an existing local Glue database supports JOINs between external and
internal tables, multiple external tables, aliases, bound predicates, GROUP BY, HAVING, ORDER BY
and LIMIT. PostgreSQL evaluates the original SQL after Floci loads the referenced external
relations. Simple Query, JDBC Extended Query and the Redshift Data API share this preparation path.
Extended Query uses native PostgreSQL descriptions and cursors, including fetch-size cursors.

Create the Glue database first, or use `CREATE EXTERNAL DATABASE IF NOT EXISTS`:

```sql
CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG
DATABASE 'analytics' IAM_ROLE '<associated-role-arn>'
CREATE EXTERNAL DATABASE IF NOT EXISTS;

CREATE EXTERNAL TABLE lake.events (customer_id INTEGER, amount INTEGER)
ROW FORMAT DELIMITED FIELDS TERMINATED BY ','
STORED AS TEXTFILE LOCATION 's3://analytics/events/';

SELECT c.country, SUM(e.amount) AS total
FROM lake.events e JOIN public.customers c ON e.customer_id = c.id
GROUP BY c.country ORDER BY total DESC;
```

`IAM_ROLE` reads the data and, unless the schema names a `CATALOG_ROLE`, the Glue Data Catalog. Both take one
role or a comma-separated chain of up to 10 roles without spaces:

```sql
CREATE EXTERNAL SCHEMA shared FROM DATA CATALOG
DATABASE 'analytics' IAM_ROLE '<associated-role-arn>'
CATALOG_ROLE '<associated-role-arn>,arn:aws:iam::111122223333:role/CatalogReader';
```

The catalog is the one of the account that the last role reading it belongs to, so the schema above reads the
`analytics` database of account `111122223333`. An `IAM_ROLE` chain that ends in another account reads that
account's catalog too. To chain into another account for the data only, name a role of the cluster's own
account as `CATALOG_ROLE`. A `CATALOG_ROLE`, or a chain that reads the catalog, that Redshift cannot assume is
refused with SQLSTATE `42501`. So is a single role of another account, which must be chained from a role of the
cluster's account. When a schema also names a `CATALOG_ROLE`, creating it checks only the format of
its `IAM_ROLE` chain, and a query fails if that chain cannot be assumed. When a schema names a `CATALOG_ROLE` or
reads another account's catalog and its database does not exist, the statement fails with `42P01` unless it
creates the database.

When the last role of `IAM_ROLE` and the bucket belong to different accounts, both the role's own policies and the
bucket's policy or ACL have to allow `s3:ListBucket` and `s3:GetObject`, once access is enforced. Finding a bucket
of another account also needs `FLOCI_SERVICES_S3_GLOBAL_BUCKET_NAMESPACE=true`.

The role is checked before cached data is used. The `svv_external_*` views are filled when a statement refreshes the
schema, and list no tables or partitions when Redshift cannot assume the role.

Once access is enforced, the last role that reads the catalog must also be allowed the Glue actions that the Amazon
Redshift Database Developer Guide gives a statement in
[Controlling access to the AWS Glue Data Catalog](https://docs.aws.amazon.com/redshift/latest/dg/c-spectrum-iam-policies.html).
The guide says: "If you use AWS Glue for your data catalog, you can apply fine-grained access control to the AWS Glue
Data Catalog with your IAM policy." Each action is checked on each resource the example's policy gives it, named for
the statement's database and table, in the catalog's account and Region, before the statement makes its first Glue
call. A refusal fails the statement with
SQLSTATE `42501`. Floci reads the guide's example statements with its own parser, and a statement of the same kind, with
each clause the example has, needs what the example's policy allows:

| Statement | Glue actions |
|---|---|
| `CREATE EXTERNAL SCHEMA ... CREATE EXTERNAL DATABASE IF NOT EXISTS` | `glue:GetDatabase`, `glue:CreateDatabase` |
| `CREATE EXTERNAL TABLE` | `glue:CreateTable` |
| `DROP TABLE` | `glue:DeleteTable` |
| `ALTER TABLE ... ADD PARTITION` | `glue:GetTable`, `glue:BatchCreatePartition` |

The guide gives no policy for a `CREATE EXTERNAL SCHEMA` that does not create its database, or for `DROP SCHEMA`, so
neither has its Glue actions checked. These are known gaps, and a source is needed for each. The guide's policies for
queries of the `svv_external_*` views, for `ALTER TABLE ... SET TABLE PROPERTIES`, and for setting a partition's
location or dropping a partition are kept with the rest. They are not checked, because Floci does not run those
statements against Glue. `IAM_ROLE 'SESSION'`, `CATALOG_ROLE 'SESSION'` and `CATALOG_ID` are not supported.
A `REGION` clause is accepted and not read. The guide gives it as "the AWS Region in which the database is located",
but Floci reads the schema's database from the Glue Data Catalog of the cluster's own Region, and checks the role's
Glue permissions on that catalog. A database in another Region is a known gap.

This path needs Docker for PostgreSQL and the existing floci-duck runtime used to read external
data. Use the `floci.duck` configuration described under [Athena](athena.md) to supply a reachable
runtime when container management is unsuitable.

Tables declared `STORED AS PARQUET` (or with a Parquet input format or SerDe in Glue) are read the same
way. Columns are matched to the Parquet files by name, ignoring case. A declared column that a partition's
files do not carry, as when the column was added to the table after those files were written, reads as
`NULL`. A value that cannot be converted to the declared type fails the query.

A partitioned table is loaded partition by partition, and a query loads only the partitions its `WHERE`
can select, as Spectrum reads only those. Only these are listed, checked against the role's S3 access and
read, so a partition that no predicate of the query selects can be unreadable without failing the query.
A predicate selects partitions when it is a top-level `AND` term of the `WHERE` of the block that names the
table, uses only partition keys, literals, comparisons, `IN`, `BETWEEN`, `IS [NOT] NULL`, `AND`, `OR` and
`NOT`, covers an integer, date or string key (a string key only for `=`, `<>` and `IN`), and is false for a
row whose keys are all NULL, so that a table on the nullable side of an outer join keeps its rows. Any
other predicate leaves every partition in. The query still runs unchanged on the rows loaded, so pruning
never changes a result. Partitions loaded by one query stay for the next: a later query adds the ones it
needs, reloads the ones whose objects or Glue entry changed and drops the ones Glue no longer lists.
When two partitions hold key values that PostgreSQL casts to the same value, such as integer `1` and `01`,
rows can no longer be told apart by partition, so a query on that table loads every partition and replaces
the whole table when any of them changes.
Pruning applies to the simple query protocol, the extended query protocol (the default of the PostgreSQL JDBC
driver, unless `preferQueryMode=simple`), statements inside a transaction block, and the Data API outside a
transaction block. A Data API statement inside a transaction block, which includes a batch, loads every
partition, because that backend cannot report where its transaction ends.
A bind parameter (`$1`, `$2`) in a predicate is read as the value the client binds, so a prepared statement
prunes like the same query written with literals. When the statement is parsed its values are not yet known, so
it loads no partition at that point, only enough for PostgreSQL to plan it, and each Bind loads the partitions
its values select. Text values and binary PostgreSQL `int2`, `int4` and `int8` values support pruning, including
pgjdbc's default `setInt` transfer. Binary integers use the type OIDs declared in Parse or returned by the
backend's ParameterDescription when it infers the types. A parameter that is NULL, has an unknown or unsupported
binary type, has an invalid binary width, or is compared in a form Floci does not read (for example `$1::int`)
leaves its predicate out, and the query loads every partition. The original Bind frame is forwarded unchanged.
The partitions loaded inside a transaction block, or by an extended query cycle, are staged for their connection
and recorded as loaded only when the transaction (or the cycle) commits. A rollback, an error or a
`ROLLBACK TO SAVEPOINT` discards them, so nothing is left behind that a later query would trust. Staged
partitions also stop being trusted when another load changes the table in the meantime, and the next query then
reloads it. While a connection holds staged partitions, other connections reload the table on their next query.
A session inside a transaction block waits at most 30 seconds for another connection that is loading the same
table, then fails with SQLSTATE `58030`; a session outside a transaction block waits for the load to finish.

Materialized relations are cached in the cluster database. Each new query checks the associated
role, trust policy and S3 access before using cached data, following the existing S3 enforcement
configuration. Changes to Glue metadata or S3 objects reload the data. A missing Glue table is an
error even if its previous contents remain cached. New prepared-statement bindings revalidate
the data; repeated fetches from one active cursor retain that cursor's result. Loads inside a
caller transaction do not publish a reusable fingerprint because the transaction may roll back.
Temporary transfer objects and staging tables are cleaned up independently of cached relations.
Extended Query loads retain a connection-local fingerprint until its transaction completes;
the fingerprint becomes shared only after confirmed commit and is discarded on rollback.
Creating an external schema or table
inside a transaction, including a Data API batch that runs as one transaction (any but an `AUTO_COMMIT` one), is rejected before changing the catalogs: AWS does not allow `CREATE EXTERNAL TABLE` inside a transaction block (SQLSTATE `25001`).
Cold loads and reloads require database privileges to maintain the materialized table and catalog;
ordinary users with schema USAGE and table SELECT can read an existing committed cache entry.
Role association and trust are checked before every read, cached or not, and S3 policy checks follow
the configured enforcement mode, so once the trust of any role in a chain is revoked, or the role no longer has access to the bucket,
the next query fails with SQLSTATE `42501`. With `FLOCI_SERVICES_S3_ENFORCE_AUTH=true` or
`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` the floci-duck transfer of
a cold load or reload is signed with the role's own short-lived session (access key, secret key and
session token), so the role's identity policy and the bucket policy are evaluated for the transfer
itself, and a deny stops it with SQLSTATE `42501`. The transfer writes its result to Floci's internal
scratch bucket; because AWS Spectrum performs no S3 write and realistic role policies, permissions
boundaries or SCPs follow AWS's read-only permissions on source data, this internal scratch write
is authorized ahead of the role's policies directly for the minted transfer session key and scratch key,
verifying Floci's internal tag on the bucket. Reads of the scratch bucket and every other bucket stay under
normal policy evaluation. The scratch bucket is always in the cluster's account: when the last role of an `IAM_ROLE`
chain belongs to another account, the role's session reads the data and an internal session of the cluster's
account writes the scratch object. In both modes the role is also checked for each listing and object before the
transfer, its identity policy together with the bucket policy. Those checks see the keys S3 offers a request on the bucket, such as `aws:ResourceAccount`, the bucket
owner's account, the bucket's tags and, for a read of an object, its tags as `s3:ExistingObjectTag/<key>`, so a policy
matching on them decides as it would at S3.

With `floci.services.redshift.spectrum-lake-formation-enforcement=true`
(`FLOCI_SERVICES_REDSHIFT_SPECTRUM_LAKE_FORMATION_ENFORCEMENT`, default `false`), a query on an external
table also needs a Lake Formation `SELECT` grant for the role that reads its external schema's Data
Catalog: the `CATALOG_ROLE`, or the `IAM_ROLE` when the schema names none. The grant can
be on the table, on every table of its database (`TableWildcard`), or on the whole table through a column
wildcard without exclusions; `ALL` also counts. A grant to `IAM_ALLOWED_PRINCIPALS` leaves the table to IAM
alone, so only the S3 checks above apply to it, as in AWS's IAM-only and hybrid modes. Floci's Glue never
stores that grant, so a catalog that keeps AWS's initial settings leaves every table to IAM: that is the case
when no data lake settings are stored, or when `CreateTableDefaultPermissions` names `IAM_ALLOWED_PRINCIPALS`.
Call `PutDataLakeSettings` with `CreateTableDefaultPermissions` empty to hand tables to Lake Formation.
Without a grant the query then fails with SQLSTATE `42501`. A schema created without a Glue database reads
through the legacy catalog, where no grant can name its tables, so the flag refuses those queries as well.
The check runs on every query, ahead of the cache, so a
`RevokePermissions` stops the next query even for a table already loaded. Column grants, LF-Tags and data
cells filters are not evaluated: a table reachable only through them is refused.
The check runs where Floci reads the external table, which is a query that names it: a local view over an
external table is not followed, so a query on such a view is not checked until the table is next named.

Writes to external relations are rejected. AWS prohibits external UPDATE/DELETE but supports
some external INSERT operations; external INSERT is an intentional Floci limitation here. Use
schema-qualified external table names. Full Glue IAM enforcement, Lake Formation column and tag permissions
and `IAM_ROLE SESSION` are outside this implementation. Role chaining is supported for Spectrum external
schemas, though AWS does not allow chaining with a Lake Formation enabled catalog. Metadata is exposed through
`svv_external_schemas`, `svv_external_tables`, `svv_external_columns` and `svv_external_partitions`.

Schemas created without a matching Glue database retain the legacy Phase 1 path described above.
Its single-table query restrictions still apply. PostgreSQL materialization approximates Spectrum
execution and does not reproduce AWS distributed planning or a cross-service transaction snapshot.

### Glue-backed external table lifecycle

Glue-backed schemas support these statements through the Simple Query protocol, JDBC Extended
Query, and the Redshift Data API:

```sql
ALTER TABLE lake.events ADD IF NOT EXISTS
PARTITION (dt='2026-10-17') LOCATION 's3://analytics/events/dt=2026-10-17/';

DROP TABLE IF EXISTS lake.events;
DROP SCHEMA IF EXISTS lake CASCADE;
```

`ADD PARTITION` registers partitions in Glue, preserves the declared partition-key order, refreshes
`svv_external_partitions`, and invalidates cached rows. Multiple partition clauses are supported.
The entire partition list is validated before registration. A duplicate partition fails unless
`IF NOT EXISTS` is specified; that clause keeps the existing partition location unchanged.
If registration or metadata refresh fails, Floci attempts to remove only the partitions created
by that statement. A failed cleanup is logged while the original error remains the response.

`DROP TABLE` removes the Glue table and its partitions, drops any materialized PostgreSQL table,
and refreshes the external catalog views. The default `RESTRICT` preserves the Glue definition
if a local view depends on its materialized table; `CASCADE` also drops those dependent objects.
No S3 objects are deleted. `IF EXISTS` also removes a stale materialization if the Glue table
has already been deleted.

`DROP SCHEMA` unregisters the local external schema and clears its materializations and catalog
view rows. It preserves the Glue database, Glue tables and partitions, and S3 objects. The default
`RESTRICT` refuses a schema containing Glue tables, including tables that have never been queried.
If the Glue database was already deleted, the remaining local schema can still be dropped.
`CASCADE` removes the local schema and its dependent objects. `DROP EXTERNAL DATABASE` and
multi-object DROP statements are outside this implementation.

Run these catalog changes outside explicit transactions and Data API batches that run as one
transaction; a batch with `ExecutionMode` set to `AUTO_COMMIT` runs them. Floci rejects the others
with SQLSTATE `25001` before changing Glue or PostgreSQL because it cannot roll back Glue changes
with a PostgreSQL transaction. The schema transaction restriction is an emulator limitation.
Glue and PostgreSQL updates do not form a distributed transaction: an infrastructure failure after
one store changes can require retrying the command. The legacy Phase 1 catalog does not gain these
lifecycle operations.

### External schemas over Kinesis Data Streams

Streaming ingestion from Kinesis Data Streams starts with an external schema that maps to the streaming
source. A streaming materialized view over a stream of that schema, and `REFRESH`, read it; see
[Streaming materialized views](#streaming-materialized-views).

```sql
CREATE EXTERNAL SCHEMA [IF NOT EXISTS] kds
FROM KINESIS
[REGION 'us-west-2']
IAM_ROLE 'arn:aws:iam::123456789012:role/StreamRole';
```

`CREATE EXTERNAL SCHEMA` creates a local PostgreSQL schema, remembers the role and the optional Region, and
lists the schema in `svv_external_schemas` with `eskind` 9 and the role in `esoptions`. Without `REGION` the
schema uses the cluster's own Region. `DROP SCHEMA [IF EXISTS] kds [CASCADE | RESTRICT]` removes the local
schema, its metadata row and its registration; `RESTRICT` is the default, so a schema that holds objects is
kept, as in Redshift.

- `IAM_ROLE DEFAULT` is not supported. Name the role ARN in a single-quoted literal.
- The role is not checked when the schema is created. It is checked when a view over the schema is refreshed.
- A statement that names a relation of the schema as a source (`SELECT * FROM kds.my_stream`,
  `INSERT INTO kds.t`, `UPDATE kds.t`) is refused with SQLSTATE `0A000`. Redshift reads a stream through a
  streaming materialized view, and keeps no user tables in such a schema.
- `CREATE EXTERNAL SCHEMA` inside an explicit transaction fails with SQLSTATE `0A000`, and `DROP SCHEMA`
  with `25001`, because the schema registration is not part of the PostgreSQL transaction.
- `DROP EXTERNAL DATABASE` and dropping several schemas in one statement are outside this implementation.
- `DROP SCHEMA ... CASCADE` also drops the streaming views that read the schema.

### External schemas over Amazon MSK

An external schema over an Amazon MSK cluster maps a local schema to the cluster for streaming ingestion.

```sql
CREATE EXTERNAL SCHEMA [IF NOT EXISTS] msk
FROM MSK
IAM_ROLE 'arn:aws:iam::123456789012:role/StreamRole'
AUTHENTICATION iam
CLUSTER_ARN 'arn:aws:kafka:us-east-1:123456789012:cluster/my-cluster/00000000-0000-0000-0000-000000000000-1';
```

`CREATE EXTERNAL SCHEMA` creates a local PostgreSQL schema, remembers the role, authentication mode and cluster ARN, and lists the schema in `svv_external_schemas` with `eskind` 10 and those options in `esoptions`. `DROP SCHEMA [IF EXISTS] msk [CASCADE | RESTRICT]` removes the local schema, its metadata row and its registration; `RESTRICT` is the default, as in Redshift.

- `AUTHENTICATION` accepts `iam` or `none`. `IAM_ROLE` is required with `iam` and may be left out with `none`. `AUTHENTICATION mtls`, `AUTHENTICATION_ARN`, `SECRET_ARN`, `URI`, `IAM_ROLE DEFAULT` and `FROM KAFKA` schemas are refused with SQLSTATE `0A000`.
- The role and cluster ARN are not checked when the schema is created.
- A statement that names a relation of the schema (`SELECT * FROM msk.my_topic`, `INSERT INTO msk.t`, `UPDATE msk.t`, `CREATE TABLE msk.t (...)`) is refused with SQLSTATE `0A000`. A topic is read through a streaming materialized view; see
  [Streaming materialized views over Amazon MSK](#streaming-materialized-views-over-amazon-msk).
- `CREATE EXTERNAL SCHEMA` inside an explicit transaction fails with SQLSTATE `0A000`, and `DROP SCHEMA` with `25001`, because the schema registration is not part of the PostgreSQL transaction.
- `DROP EXTERNAL DATABASE` and dropping several schemas in one statement are outside this implementation.

### Federated external schemas over PostgreSQL and MySQL

A federated external schema maps a local schema to a database on RDS or Aurora PostgreSQL, or on RDS or Aurora
MySQL.

```sql
CREATE EXTERNAL SCHEMA [IF NOT EXISTS] apg
FROM POSTGRES
DATABASE 'orders' [SCHEMA 'sales']
URI 'my-cluster.cluster-abc.us-east-1.rds.amazonaws.com' [PORT 5432]
IAM_ROLE 'arn:aws:iam::123456789012:role/FederatedRole'
SECRET_ARN 'arn:aws:secretsmanager:us-east-1:123456789012:secret:pg-AbCdEf';

CREATE EXTERNAL SCHEMA [IF NOT EXISTS] ams
FROM MYSQL
DATABASE 'shop'
URI 'my-cluster.cluster-abc.us-east-1.rds.amazonaws.com' [PORT 3306]
IAM_ROLE 'arn:aws:iam::123456789012:role/FederatedRole'
SECRET_ARN 'arn:aws:secretsmanager:us-east-1:123456789012:secret:my-AbCdEf';
```

`CREATE EXTERNAL SCHEMA` creates a local PostgreSQL schema, remembers the source, and lists the schema in
`svv_external_schemas` with `eskind` 3 for PostgreSQL or 8 for MySQL, the source database in `databasename`, and
`SCHEMA`, `URI`, `PORT`, `IAM_ROLE` and `SECRET_ARN` in `esoptions`. `SCHEMA` defaults to `public` and `PORT` to
5432 on PostgreSQL or 3306 on MySQL. `DROP SCHEMA [IF EXISTS] apg [CASCADE | RESTRICT]` removes the local schema,
its metadata row and its registration.

- The schema is read only. A write that targets one of its relations (`INSERT`, `UPDATE`, `DELETE`,
  `TRUNCATE`, `ALTER TABLE ... SET SCHEMA apg`), creating an object of any kind in it (`CREATE TABLE apg.t`,
  `CREATE SEQUENCE apg.s`, `CREATE EXTERNAL TABLE`, `CREATE EXTERNAL FUNCTION apg.f`, a materialized view)
  and any `ALTER SCHEMA apg ...` are refused with SQLSTATE `0A000`. With the schema on the `search_path`, an
  unqualified name is refused too when it would land there: an object created while the schema is the current
  schema, or a relation that no local schema holds.
- `ALTER DATABASE dev RENAME TO dw` moves the database's federated schemas to the new name.
- `DATABASE`, `URI`, `IAM_ROLE` and `SECRET_ARN` are required, and `SECRET_ARN` must be the ARN of a
  Secrets Manager secret. `SCHEMA` on a MySQL schema, a missing or duplicated clause, and a `PORT` outside 1 to
  65535 fail with SQLSTATE `42601`. `IAM_ROLE DEFAULT` is refused with `0A000`.
- A local schema name longer than 63 bytes is refused with SQLSTATE `42622`, for every kind of external schema:
  PostgreSQL would truncate it.
- The role, the secret and the endpoint are not checked when the schema is created.
- `CREATE EXTERNAL SCHEMA` inside an explicit transaction fails with SQLSTATE `0A000`, and `DROP SCHEMA` with
  `25001`, because the schema registration is not part of the PostgreSQL transaction.

#### Reading a federated schema

A query that reads a table of a federated schema, such as `SELECT * FROM apg.orders o JOIN local_customers c
ON ...`, runs against the RDS instance or Aurora cluster whose endpoint matches `URI` and `PORT`. The source
engine must match the schema: `postgres` or `aurora-postgresql` for `FROM POSTGRES`, `mysql` or
`aurora-mysql` for `FROM MYSQL`; any other engine fails with SQLSTATE `0A000`.

1. The `IAM_ROLE` must be one of the cluster's associated roles, or the query fails with SQLSTATE `42501`. This
   is checked before the secret is read; the role must then allow what the Amazon Redshift Database Developer
   Guide's policy for a federated query's role lists: `secretsmanager:GetResourcePolicy`, `GetSecretValue`,
   `DescribeSecret` and `ListSecretVersionIds` on `SECRET_ARN`, and `secretsmanager:GetRandomPassword` and
   `ListSecrets` on `*`. The secret's `username` and `password` are the credentials used to connect.
2. Floci opens a connection to the source database, starts a read-only transaction, and copies every table of
   the schema that the statement reads into the cluster. On PostgreSQL the transaction is `REPEATABLE READ`:
   all tables are copied from one snapshot and swapped in together, so a join of two federated tables sees
   one source snapshot. On MySQL it is `READ COMMITTED`, the level Redshift uses there, so each table is read
   from the data committed when its read starts; the copies are still swapped in together.
3. The statement then runs on the cluster against the copies, and `svv_external_tables` and
   `svv_external_columns` list the tables and columns of the source schema (on MySQL, the source database).

MySQL columns are mapped as the Redshift federated data type table lists them:

| MySQL | Redshift |
|---|---|
| `TINYINT(1)` | `BOOLEAN` (a nonzero value is true) |
| `TINYINT`, `TINYINT UNSIGNED`, `SMALLINT` | `SMALLINT` |
| `SMALLINT UNSIGNED`, `MEDIUMINT`, `MEDIUMINT UNSIGNED`, `INT` | `INTEGER` |
| `INT UNSIGNED`, `BIGINT` | `BIGINT` |
| `BIGINT UNSIGNED` | `DECIMAL(20,0)` |
| `DECIMAL(M,D)` | `DECIMAL(M,D)`, or `VARCHAR(65535)` when `M` is above 38 |
| `FLOAT`, `DOUBLE` | `REAL`, `DOUBLE PRECISION` |
| `CHAR(n)`, `VARCHAR(n)` | `CHAR(b)`, `VARCHAR(b)`, where `b` is the column's length in bytes |
| `DATE` | `DATE` |
| `DATETIME`, `TIMESTAMP` | `TIMESTAMP` |
| `TIME` | `TIME` |
| `YEAR` | `VARCHAR(4)` |
| `BIT`, `BINARY`, `VARBINARY`, `BLOB` types, `TEXT` types, `ENUM`, `SET`, spatial types, `JSON` | `VARCHAR(65535)` |

- MySQL counts a `CHAR` or `VARCHAR` length in characters and Redshift in bytes, so the width is the byte
  length MySQL reports for the column's character set: a utf8mb4 `VARCHAR(40)` becomes `VARCHAR(160)`. A
  width above 65535 bytes becomes `VARCHAR(65535)`, and a longer value fails with SQLSTATE `22001`.
- A zero `DATE`, `DATETIME` or `TIMESTAMP` value (`0000-00-00`) is read as NULL.
- A `TIME` value outside `00:00:00` to `24:00:00` fails the query with SQLSTATE `22008`.
- Floci picks the text form of the types read as `VARCHAR(65535)`, which the AWS documentation does not
  specify: binary and `BLOB` values as uppercase hexadecimal, a `BIT(n)` value as `n` binary digits with its
  leading zeros, and spatial values as WKT. A `TIMESTAMP` is read in the source session's time zone.
- Floci connects to MySQL with TLS required and without public key retrieval. The server's certificate is the
  one the MySQL image generates for itself, so the connection is encrypted but the server is not verified.

- A table that holds more rows than `floci.services.redshift.spectrum-max-rows` (default 1000000) fails the
  query with SQLSTATE `58030`.
- Loading the tables one statement reads may take at most 5 minutes; past that the query fails with SQLSTATE
  `57014`. A MySQL read that fails part way drops its source connection rather than reading the rest of the
  table.
- A source table or column name longer than 63 bytes fails with SQLSTATE `42622`: the cluster would truncate
  it, and two names that differ only past that point would collide.
- `TABLE apg.orders`, the shorthand for `SELECT * FROM apg.orders`, reads the source the same way, alone, in a
  subquery or after `UNION`.
- A table that does not exist in the source schema fails with `42P01`. A source that cannot be resolved to a
  running RDS instance or Aurora cluster, or cannot be reached, fails with `08001`.
- Each statement opens its own source transaction. AWS keeps the remote PostgreSQL `READ ONLY REPEATABLE READ`
  transaction for the duration of the Amazon Redshift transaction; here, inside an explicit transaction, a
  table already read keeps its copy until the transaction ends, but a table first read by a later statement
  comes from a newer snapshot of the source.
- Still refused with SQLSTATE `0A000`: a federated table reached through the `search_path` by an unqualified
  name rather than as `apg.table`, and a view or a streaming materialized view that reads a federated table.

### Streaming materialized views

A streaming materialized view reads one stream of a Kinesis external schema, and `REFRESH` loads what the
stream holds since the last refresh.

```sql
CREATE MATERIALIZED VIEW my_view [AUTO REFRESH NO] AS
SELECT approximate_arrival_timestamp, partition_key, shard_id, sequence_number, refresh_time,
       JSON_PARSE(FROM_VARBYTE(kinesis_data, 'utf-8')) AS doc
FROM kds.my_stream;

REFRESH MATERIALIZED VIEW my_view;
DROP MATERIALIZED VIEW [IF EXISTS] my_view [CASCADE | RESTRICT];
```

The stream's relation has the columns Redshift documents: `approximate_arrival_timestamp`, `partition_key`,
`shard_id`, `sequence_number`, `refresh_time` and `kinesis_data` (`varbyte`). The view is a PostgreSQL table
that `SELECT` fills; an unqualified name is created in `public`. Records are read through Floci's own Kinesis
service, never through Firehose or S3.

- **Refresh:** the first refresh reads each shard from its trim horizon. Every later one starts after the
  last record of the shard that a refresh loaded. A batch is loaded, run through the view's `SELECT` and
  committed as one statement, and the shard's position is saved only after that commit, so it never runs ahead
  of the data. A crash between the commit and the save re-reads that last batch. `TRUNCATE` or `DELETE` on the
  view does not move the position, as on Redshift.
- **Errors:** a failure in the view's own expressions (a cast, a calculation) fails the refresh and leaves the
  position where it was, as on Redshift.
- **IAM:** each refresh checks the schema's role against `kinesis:DescribeStreamSummary`,
  `GetShardIterator`, `GetRecords`, `ListShards` and `DescribeStream` on the stream and `kinesis:ListStreams`,
  with trust for `redshift.amazonaws.com`, when IAM enforcement is on. `CREATE MATERIALIZED VIEW` fails with
  `42P01` when the stream does not exist. A stream encrypted with a customer managed KMS key also
  needs `kms:Decrypt` on the key, asked through Kinesis with the stream's ARN as the encryption context.
- **Not supported:** `AUTO REFRESH YES` is refused with `0A000`; refresh the view yourself. Shard splits and
  merges, `ALTER MATERIALIZED VIEW`, and PartiQL navigation into `SUPER` values are not implemented.
  A `JOIN` in the view is refused with `0A000`, as on Redshift; a comma join (`FROM a, b`) is not detected.
  Grouping and aggregation (`GROUP BY`, `HAVING`, `DISTINCT`, and aggregate functions such as `COUNT` or `MAX`)
  are refused with `0A000` too, because each refresh batch is inserted on its own and would leave a partial row
  per batch. Aggregate over the view with a query instead.
- `CREATE MATERIALIZED VIEW` over a stream fails with `0A000` inside a transaction block, and `DROP MATERIALIZED VIEW`
  and `REFRESH MATERIALIZED VIEW` of a streaming view with `25001`.
- Floci keeps a staging table named after the stream in the external schema. Do not query it. It is dropped with
  the last view that reads the stream, so `DROP SCHEMA` without `CASCADE` works once every view is dropped.
- Refreshes of the views over one stream run one at a time.

### Streaming materialized views over Amazon MSK

A streaming materialized view reads one topic of an MSK external schema, and `REFRESH` loads what the topic
holds since the last refresh.

```sql
CREATE MATERIALIZED VIEW my_view [AUTO REFRESH NO] AS
SELECT kafka_partition, kafka_offset, kafka_timestamp, refresh_time,
       JSON_PARSE(FROM_VARBYTE(kafka_value, 'utf-8')) AS doc
FROM msk."my_topic";

REFRESH MATERIALIZED VIEW my_view;
DROP MATERIALIZED VIEW [IF EXISTS] my_view [CASCADE | RESTRICT];
```

The topic's relation has the eight columns Redshift documents: `kafka_partition` (`bigint`), `kafka_offset`
(`bigint`), `kafka_timestamp_type` (`char(1)`), `kafka_timestamp` (`timestamp`), `kafka_key` (`varbyte`),
`kafka_value` (`varbyte`), `kafka_headers` (`super`) and `refresh_time` (`timestamp`). The view is a PostgreSQL
table that `SELECT` fills; an unqualified name is created in `public`. Records are read from the cluster's
Redpanda container through the Kafka REST Proxy sidecar that EventBridge Pipes uses, so Docker is needed.

- **Refresh:** every partition is assigned and positioned by Floci itself, never by a group rebalance. The first
  refresh reads each partition from its earliest offset. Every later one starts at the offset after the last
  record that a refresh loaded, kept per partition. A refresh reads each partition up to the offset it ends at
  when the refresh starts; a record at or past that offset waits for the next refresh. A batch is loaded, run through the view's `SELECT` and committed as one statement,
  and the partition's offset is saved only after that commit, so it never runs ahead of the data. A crash between
  the commit and the save re-reads that last batch. `TRUNCATE` or `DELETE` on the view does not move the offsets.
  A partition that ends before its saved offset means the topic was deleted and created again, so that partition is
  read from its beginning. A recreated topic that has already grown past the old offset cannot be told apart from
  the old one, and its earlier records are skipped.
- **Stopping early:** a refresh also stops after three polls of one second that return no records, because the offsets
  left may hold none (transaction markers, compaction). It logs a warning naming the partitions that fell short, and
  the next refresh continues from the saved offsets.
- **Consumer groups:** each view reads through its own group, named `floci-redshift-msk-` and a hash of the view,
  so it never shares a group with EventBridge Pipes or Lambda. The consumer instance is closed when the refresh
  ends, and refreshes of the views over one topic run one at a time.
- **Broker failures:** `CREATE MATERIALIZED VIEW` and `REFRESH` fail with SQLSTATE `58030` when the cluster has
  no running broker, the Kafka REST bridge cannot start, or the broker cannot be reached, so an unavailable
  broker never looks like an empty topic. A refresh that fails leaves the offsets where they were.
  A cluster that does not exist, or a `CLUSTER_ARN` that is not a cluster ARN, fails with `42704`, and a topic that does
  not exist with `42P01`.
- **Columns:** `kafka_timestamp_type` is `C` when the record has a timestamp and `U` otherwise. Floci cannot tell
  `LogAppendTime` from `CreateTime`, because the Kafka REST Proxy does not report it. `kafka_headers` is a JSON
  object of header name to value as UTF-8 text, or null for a header without a value; a name that repeats keeps
  its last value. Bytes that are not UTF-8 text, and a NUL, which `jsonb` refuses, become U+FFFD, so one binary
  header cannot fail every refresh. `kafka_key` and `kafka_headers` values of a record that has none are null and `{}`.
- **IAM:** `CREATE MATERIALIZED VIEW`, before it looks at the broker, and each refresh check the schema's role
  with `AUTHENTICATION iam`, when IAM enforcement is on: trust for `redshift.amazonaws.com`, and
  `kafka-cluster:Connect` on the cluster, `kafka-cluster:DescribeTopic` and `kafka-cluster:ReadData` on the topic,
  and `kafka-cluster:AlterGroup` and `kafka-cluster:DescribeGroup` on the view's consumer group, as the Redshift
  guide's policy for the role gives them. `AUTHENTICATION none` needs no role, so nothing is checked.
- **Not supported:** `AUTO REFRESH YES` is refused with `0A000`; refresh the view yourself. `JOIN`, grouping and
  aggregation in the view are refused with `0A000` as for Kinesis, as is a view that reads more than one topic.
  `ALTER MATERIALIZED VIEW`, a view that reads both Kinesis and MSK, and PartiQL navigation into `SUPER` values are
  not implemented.
- `CREATE MATERIALIZED VIEW` over a topic fails with `0A000` inside a transaction block, and `DROP MATERIALIZED VIEW`
  and `REFRESH MATERIALIZED VIEW` of a streaming view with `25001`.
- Floci keeps a staging table named after the topic in the external schema. Do not query it. It is dropped with
  the last view that reads the topic, so `DROP SCHEMA` without `CASCADE` works once every view is dropped, and
  `DROP SCHEMA ... CASCADE` also drops the views that read the schema.

### Scalar Lambda UDFs

`CREATE EXTERNAL FUNCTION` registers a scalar Lambda UDF, and `DROP FUNCTION` removes it.

```sql
CREATE [OR REPLACE] EXTERNAL FUNCTION exfunc_sum(INT, INT)
RETURNS INT
{ VOLATILE | STABLE }
LAMBDA 'lambda_sum'
IAM_ROLE 'arn:aws:iam::123456789012:role/LambdaUdfRole'
[RETRY_TIMEOUT 20000] [MAX_BATCH_ROWS 1000] [MAX_BATCH_SIZE 5 MB];

DROP FUNCTION exfunc_sum(INT, INT) [CASCADE | RESTRICT];
```

The statement creates a stub function of the same signature in the local database and remembers the Lambda function,
role, volatility and batch options. `CREATE OR REPLACE` replaces only a function that `CREATE EXTERNAL FUNCTION` made, with the same signature and return type; an ordinary function of that signature is refused with `42723`. An overload of
the same name with other argument types is a separate function. `DROP FUNCTION` removes both the stub and the
registration; a `DROP FUNCTION` of any function Floci does not track is left to PostgreSQL.

- **Calling the function works over both the PostgreSQL wire protocol (Simple and Extended Query) and the Redshift Data API.**
  Before executing a statement that references a registered external function, Floci runs bounded collect passes (inside a
  rolled-back savepoint, or a PL/pgSQL subtransaction for Extended Query), batches the collected argument tuples
  according to `MAX_BATCH_ROWS` and `MAX_BATCH_SIZE`, invokes Lambda via the documented Redshift JSON contract (with
  `RETRY_TIMEOUT` backoff on throttling), and caches the results in a trigger-guarded session temp table for the
  statement's execution. In autocommit the collect passes and the statement share one transaction, so transaction-time
  arguments such as `now()` and `current_timestamp` keep the value Lambda was called with.
- Nested calls (such as `outer_udf(inner_udf(x))`), `WHERE` filters, `PreparedStatement` bind parameters (including
  binary-format parameters and interleaved bound portals), Data API named parameters, explicit transactions
  (`BEGIN` / `COMMIT` / `ROLLBACK`), and write statements (`INSERT ... SELECT`, `UPDATE`, `DELETE`) are supported. Write
  statements whose target table enforces a `NOT NULL` or `CHECK` constraint that rejects `NULL` during the collect pass
  will fail with PostgreSQL's constraint error.
- Multi-statement queries, transaction-control statements (`BEGIN`, `COMMIT`, `ROLLBACK`, `SAVEPOINT`), procedural blocks
  (`DO`, `CALL`), and volatile argument expressions (`nextval`, `setval`, `random`, `clock_timestamp`,
  `statement_timestamp`, `timeofday`, `gen_random_uuid`, `txid_current`) cannot be combined with external function calls and fail with SQLSTATE `0A000`.
- Results are cached per statement only, never across statements, for both `STABLE` and `VOLATILE` functions; execute
  mode and cached rows are cleared after each statement.
- Argument and return types are `SMALLINT`, `INTEGER`, `BIGINT`, `DECIMAL`, `REAL`, `DOUBLE PRECISION`, `CHAR`,
  `VARCHAR`, `BOOLEAN`, `DATE` and `TIMESTAMP`, with their aliases. Any other type is refused with `0A000`.
- `VOLATILE` or `STABLE` is required, and `IMMUTABLE` is refused with `0A000`, as Redshift does not support it for
  Lambda UDFs. `IAM_ROLE DEFAULT` is refused with `0A000`.
- `MAX_BATCH_SIZE` takes `KB` or `MB` (`KB` when omitted) between 1 KB and 5 MB, and `MAX_BATCH_ROWS` is at least 1.
  The defaults are the documented 20000 ms, 2147483647 rows and 5 MB.
- When IAM enforcement is enabled, the function's `IAM_ROLE` is checked as `COPY` checks one: it must be associated
  with the cluster and trust Redshift. It must then be allowed the permission the Database Developer Guide says the
  `CREATE EXTERNAL FUNCTION` command's role needs, `lambda:InvokeFunction`, on the function's ARN, with the function's
  condition keys ([Configuring the authorization parameter for Lambda UDFs](https://docs.aws.amazon.com/redshift/latest/dg/udf-creating-a-lambda-sql-udf.html#udf-lambda-authorization),
  vendored by `tools/aws/fetch_redshift_role_trust.py`). Refusals fail with SQLSTATE `42501`.
- `IAM_ROLE` also takes a chain of roles, `'<RoleA>,<RoleB>'` with no spaces. A bare function name resolves in the last
  role's account in the cluster's Region. Under IAM enforcement the chain is checked as `COPY` checks one: the first
  role is associated with the cluster and trusts Redshift, each role may assume the next, and the last one needs
  `lambda:InvokeFunction` on the function.
- An unqualified name is created in the session's current schema (`search_path`), failing with `3F000` if no schema is
  selected, and unqualified `DROP FUNCTION` resolves through `search_path`. The role and the Lambda function are not
  checked at creation.
- `CREATE EXTERNAL FUNCTION` and `DROP FUNCTION` of such a function inside an explicit transaction fail with SQLSTATE
  `25001`, because the registration is not part of the PostgreSQL transaction.
- Privileges on `LANGUAGE exfunc` are not modeled: any user the backend lets create a function can create one.
- `DROP SCHEMA ... CASCADE` of a schema holding such a function removes the stub. The registration is cleared by the
  next `DROP FUNCTION` of it, or replaced by a new `CREATE`.

### Redshift ML remote inference models

`CREATE MODEL` registers a BYOM remote inference model backed by a SageMaker endpoint, `SHOW MODEL` inspects
registered models, and `DROP MODEL` removes a model together with its prediction function stub and catalog row.

```sql
CREATE MODEL [schema.]churn_model
FUNCTION predict_churn (varchar, int)
RETURNS INT
SAGEMAKER 'churn-endpoint' [: 'model.tar.gz']
IAM_ROLE { default | 'arn:aws:iam::000000000000:role/MlRole' }
[SETTINGS (MAX_BATCH_ROWS 100)];

SHOW MODEL ALL;
SHOW MODEL [schema.]churn_model;
DROP MODEL [IF EXISTS] [schema.]churn_model;
```

- Multi-model endpoints accept `SAGEMAKER 'endpoint_name' : 'model_name'` (with optional whitespace around `:`), and
  `SHOW MODEL` displays the combined `endpoint_name:model_name` under `SageMaker Endpoint`.
- When any input argument is `SUPER`, the function must take exactly one argument, return `SUPER`, and specify
  `MAX_BATCH_ROWS` in `SETTINGS`. Violating these rules fails with SQLSTATE `42601`.
- `IAM_ROLE default` resolves to the cluster's default IAM role; if no default role is configured, creation fails with
  SQLSTATE `22023`.
- Registered models are listed in `svv_ml_model_info` with columns `database_name`, `schema_name`, `user_name`,
  `model_name`, `life_cycle`, `is_refreshable`, and `model_state`, which is `Model is Ready` for a registered model.
  `SHOW MODEL <name>` returns Redshift metadata rows including `Schema Name`, `Model State`, `SageMaker Endpoint`,
  `IAM Role`, and `Max Batch Rows`.
- `CREATE MODEL`, `DROP MODEL`, and `DROP SCHEMA` for a schema containing models fail with SQLSTATE `25001` inside an
  explicit transaction block.
- `DROP FUNCTION` refuses to drop a function owned by a model with SQLSTATE `0A000`; use `DROP MODEL` instead.
  `DROP SCHEMA ... CASCADE` cleans up model metadata and bindings after the schema drop succeeds.
- Calling the prediction function invokes the model's SageMaker endpoint, over the PostgreSQL wire protocol (Simple and
  Extended Query) and the Redshift Data API. It is evaluated like a [scalar Lambda UDF](#scalar-lambda-udfs), with the
  same supported statements and limits, and one statement can nest and mix prediction functions and Lambda UDFs.
- Rows are sent in batches of at most `MAX_BATCH_ROWS` rows and 6 MB, as `text/csv` for scalar types. `SUPER` is sent
  as `application/json` when `MAX_BATCH_ROWS` is 1 and as `application/jsonlines` otherwise.
- The endpoint must be `InService` in the cluster's account and Region. Endpoint errors fail the statement with
  SQLSTATE `XX000`.
- When IAM enforcement is enabled, the model's `IAM_ROLE` is checked as `COPY` checks one: it must be associated with
  the cluster and trust Redshift. It must then be allowed the permission AWS gives the role of a `CREATE MODEL` making
  remote inference, `sagemaker:InvokeEndpoint`, on the endpoint's ARN, with the endpoint's condition keys. Neither
  Redshift guide says it; AWS's Big Data Blog does, in [walking through such a model](https://aws.amazon.com/blogs/big-data/enrich-standardize-and-translate-streaming-data-in-amazon-redshift-with-generative-ai/)
  (vendored by `tools/aws/fetch_redshift_role_trust.py`). Refusals fail with SQLSTATE `42501`.
- AutoML or local inference clauses (`FROM`, `AUTO`, `MODEL_TYPE`, `PROBLEM_TYPE`,
  `OBJECTIVE`, `S3_BUCKET`, `PREPROCESSORS`, `HYPERPARAMETERS`, `KMS_KEY_ID`, `TARGET`) are refused with SQLSTATE `0A000`.

### COPY from S3

`COPY <table> [(<columns>)] FROM 's3://<bucket>/<keyOrPrefix>' [options]` sent over the Simple
Query protocol is emulated: Floci reads the object (or every object under the prefix, in key
order) through its own S3 service and streams the rows into the backing PostgreSQL container with
`COPY ... FROM STDIN`.

- Supported options: `DELIMITER`, `FORMAT CSV` (or a bare `CSV`), `FORMAT AS PARQUET` (or bare `PARQUET`), `GZIP`, `IGNOREHEADER <n>` and
  `HEADER`, `NULL AS`, `FORMAT AS JSON 'auto'`, `FORMAT AS JSON 'auto ignorecase'` (or bare `JSON 'auto'`),
  `FORMAT AS JSON 's3://<bucket>/<jsonpaths file>'`,
  `MANIFEST`, `COMPUPDATE`, `STATUPDATE`, `TRIMBLANKS`, `IGNOREBLANKLINES`, `ROUNDEC`,
  `IGNOREALLERRORS`, and an explicit column list.
- `COMPUPDATE [PRESET | ON | OFF | TRUE | FALSE]` and `STATUPDATE [ON | OFF | TRUE | FALSE]` (or bare `COMPUPDATE`
  and `STATUPDATE`) are accepted and treated as no-ops for single-node PostgreSQL compatibility.
- The default framing is pipe-delimited text, matching Redshift. `FORMAT CSV` switches to CSV with
  a comma default delimiter.
- `FORMAT AS JSON 'auto'` loads JSON objects, mapping JSON keys to table columns with exact case
  sensitivity. `FORMAT AS JSON 'auto ignorecase'` performs case-insensitive key matching. Input
  objects can be separated by any whitespace, including multiline pretty-printed JSON. Non-object root
  values abort the load. Redshift does not support `NULL AS` with JSON input. When columns are not
  specified in the COPY statement, table column names and
  order are automatically discovered from the database catalog when the statement executes, through
  Simple Query, Extended Query and the Data API. Nested objects and arrays are serialized as JSON strings.
  With `MAXERROR` greater than 1 or `IGNOREALLERRORS`, multiline objects are still read as logical
  JSON records. Malformed records can be skipped when the next boundary is unambiguous. A new
  object starting on a later physical line can be recovered after a truncated string, including
  within a nested object. If a new object could be a legal nested value, recovery may consume it
  with the malformed record.
- `FORMAT AS JSON 's3://<bucket>/<key>'` maps values to columns with a
  [JSONPaths file](https://docs.aws.amazon.com/redshift/latest/dg/copy-parameters-data-format.html#copy-json-jsonpaths),
  `{"jsonpaths": ["$.id", "$.user.tags[0]"]}`, with one expression per column in column order. Records can be objects
  or arrays. All expressions name members the same way, `$.user` or `$['user']`, and both take `[0]` for an array
  element and `$` for the whole record, which
  [loads the full document](https://docs.aws.amazon.com/redshift/latest/dg/copy_json.html#copy_json-multiple-columns)
  into a `SUPER` column next to the extracted ones. A missing object member loads as `NULL`, a missing array element is a load error, and a file without the
  `jsonpaths` key is ignored in favour of `'auto'`. The file can be in another bucket, up to 4 MiB, and is read with
  the same permissions as the data, once per `COPY` or run of a `COPY JOB`. An array element is also missing when its
  array is, and a member of a value that is no object loads as `NULL`: AWS does not document these two. `'noshred'` is
  not supported.
- `MANIFEST` resolves file keys from a JSON manifest file (`{"entries": [{"url": "s3://...", "mandatory": boolean}]}`),
  compatible with output from `UNLOAD ... MANIFEST`. Missing files marked `mandatory: true` abort the load.
  When `mandatory` is omitted, it defaults to `false`. All entries in the manifest must reside in the same S3
  bucket as the manifest file itself; cross-bucket manifest entries are rejected as an intentional deviation.
- `IGNOREHEADER <n>` and `HEADER` skip headers from the start of every resolved object, as AWS does
  for a parallel load of several files. For CSV, they count logical CSV records rather than physical
  lines: a quoted header spanning several lines counts as one record. For non-CSV input, they
  continue to skip physical lines.
- `IGNOREBLANKLINES` skips empty physical records, including CRLF records. Whitespace-only fields,
  quoted empty strings and empty lines inside quoted CSV fields remain data. Without this option,
  an empty text or CSV record is a load error.
- `ROUNDEC` rounds `DECIMAL`/`NUMERIC` values to the target column scale, with ties away from zero.
  Without it, COPY truncates the fractional digits towards zero, matching Redshift rather than
  PostgreSQL's default rounding. Column scales are discovered at execution and respect an explicit
  COPY column order. Text, CSV and JSON auto loads use the same decimal conversion.
- `GZIP` is the only input compression recognized; `BZIP2`, `LZOP` and `ZSTD` are not.
- `IAM_ROLE '<role-arn>'` is supported. The role must be associated with the cluster (at
  `CreateCluster` or through `ModifyClusterIamRoles`; connections opened before a change keep the
  roles they started with), exist in
  the local IAM service under that ARN, path included, and trust Redshift to assume it. With
  `FLOCI_SERVICES_S3_ENFORCE_AUTH` off, S3 policy checks are skipped. With it on, the role's
  identity policy must allow the required S3 actions, and any bucket policy must not deny the
  request. `IAM_ROLE default` uses the cluster's default role with the same permission checks.
- `REGION '<region>'` is accepted and ignored: Floci has one S3.
- `CREDENTIALS 'aws_iam_role=<arn>'`, optionally written `WITH CREDENTIALS` as the Spark Redshift connector
  sends it, behaves like `IAM_ROLE`. `ACCESS_KEY_ID` with `SECRET_ACCESS_KEY`
  (and an optional `SESSION_TOKEN`), or `CREDENTIALS 'aws_access_key_id=...;aws_secret_access_key=...[;token=...]'`,
  make S3 be read as that principal when S3 authorization is enforced. IAM must know the access key (a temporary
  key also needs its session token) and the secret must match, otherwise the `COPY` fails with SQLSTATE `XX000`.
  The key's identity policy must allow `s3:ListBucket` and `s3:GetObject`, and any bucket policy must not deny
  the request (`42501` otherwise). With S3 authorization off the keys are ignored, so placeholder keys keep
  working, and a statement with no authorization clause reads S3 as an unsigned request. The keys are not
  stored, and the statement text keeps them out of Floci's own messages. Combining key credentials with
  `IAM_ROLE`, or giving only one of the pair, is
  not intercepted, and neither is a blank key, secret, token or role.
- `EMPTYASNULL`, `BLANKSASNULL`, `TRIMBLANKS`, `REMOVEQUOTES` (not with `CSV` or `JSON`), `ACCEPTINVCHARS [AS 'c']`
  (default `?`, one ASCII character) and `TRUNCATECOLUMNS` rewrite field content before loading. Field
  level options need a single-byte `DELIMITER`, are not combined with `FORMAT AS JSON`, and normalise
  `CRLF` line endings to `LF`. `TRIMBLANKS` removes trailing white space (spaces and tabs) from `VARCHAR` columns;
  combined with `EMPTYASNULL`, a field containing only spaces converts to `NULL`. A nulled field is written
  as the `NULL AS` string, or `\N` in text
  mode and an empty unquoted field in CSV mode. `TRUNCATECOLUMNS` cuts a value to the declared
  `CHAR`/`VARCHAR` length in bytes (Redshift's meaning of the declared length, so `éééé` into
  `VARCHAR(3)` loads `é`), never inside a multi-byte character or a backslash escape. Its column
  lengths come from the database catalog at execution, through Simple Query, Extended Query and the Data API.
  A transformed record
  is buffered in memory, so a record over 64 MiB, or a heap budget shared
  across connections that is used up, fails the COPY instead of exhausting the emulator.
- `DATEFORMAT [AS] 'format'` reads the fields of `DATE` columns and `TIMEFORMAT [AS] 'format'` those of
  `TIMESTAMP` columns, using the dateparts and timeparts `YY`, `YYYY`, `MM`, `MON`, `DD`, `HH`/`HH24`, `HH12`,
  `MI`, `SS` (with up to six fractional digits) and `AM`/`PM`, with any other punctuation as separators.
  `TIMEFORMAT` also takes `'epochsecs'` and `'epochmillisecs'`, read as UTC. A `DATEFORMAT` may name a time
  of day, which is dropped; a `TIMEFORMAT` without one gives midnight. A format that names a time zone, or
  any other text, is not recognized and the statement is forwarded to PostgreSQL. A value that does not
  match its format is a record error counted against `MAXERROR`; the message names the column and the format,
  and the failure is recorded in `stl_load_errors`. `ACCEPTANYDATE` loads such a value as
  `NULL` instead; when no format is given it reads the ISO form of a date, with an optional time of day, and
  turns anything else into `NULL`. An empty unquoted field of a `DATE`, `TIMESTAMP` or other non-character column
  is loaded as `NULL`, as in AWS, without requiring `ACCEPTANYDATE` or `EMPTYASNULL`. Numeric parts with no
  separator between them, as in `YYYYMMDD`, need their
  full width, a part may be named once, and `HH12` needs `AM` or `PM`; any other format string is not
  recognized.
  Like `TRUNCATECOLUMNS`, these and the empty non-character rule read column types from the catalog, so
  they apply only with the options that query column types (`DATEFORMAT`, `TIMEFORMAT`, `FILLRECORD`), through
  Simple Query, Extended Query and the Data API, and are not combined with `FORMAT AS JSON`.
  A plain `COPY` also discovers catalog metadata for decimal conversion and diagnostics.
  Floci deviations: `'auto'` is accepted but converts
  nothing, leaving every value to PostgreSQL, which reads ISO 8601, Julian and `YYYYMMDD HHMISS` but not every
  form Redshift recognizes (for example `BC` dates and `YYYY.DDD`), and with it `ACCEPTANYDATE` cannot turn a
  value into `NULL`, so a value PostgreSQL rejects fails the COPY; `TIMESTAMPTZ` columns are read by
  PostgreSQL whatever the format, since AWS requires `'auto'` for a format other than its default there; a
  two-digit `YY` year below 70 means 20YY and otherwise 19YY, which AWS does not document.
- `FILLRECORD` loads a text or CSV record that stops short of the last columns: the missing columns of a
  `VARCHAR` or `TEXT` type get a zero-length string, as in AWS, and every other missing column gets
  `NULL`. With `EMPTYASNULL`, or `NULL AS ''`, which behaves the same, the missing character columns get `NULL`
  too. A column that does not allow `NULL` fails the COPY as it would without `FILLRECORD`, and a record with
  too many fields still fails. The number and types of the columns come from the catalog (generated columns
  left out), or from the column list, in which a name that matches no column counts as a non-character column.
  A domain over a character type counts as a non-character column. It works through Simple Query,
  Extended Query and the Data API, and is not combined with `FORMAT AS JSON`.
- `MAXERROR [AS] n` (0 to 100000) lets the load go on past records that cannot be converted. With `n` of 0 or 1 the
  COPY fails at the first error, as it does without the option. A larger `n` loads logical records under
  savepoints on the default PostgreSQL 15 backend, through Simple Query, Extended Query and the Data API.
  Conversion, date/time format, field-count, encoding, string-length and `NOT NULL` errors can be skipped.
  The `n`-th record error, counted across all source objects, rolls back the entire COPY; earlier statements
  in an explicit transaction remain subject to the caller's transaction and savepoints. Access denied,
  cancellation, storage and unexpected internal errors are never ignored. An unterminated quoted record
  consumes the remainder of its object and counts as one rejected record; unreadable compressed objects abort the load.
  The returned `COPY` count includes accepted rows only. Floci deviations: tolerant loads use one COPY
  per record, which costs more round trips and runs PostgreSQL statement triggers per record; PostgreSQL
  deferred-constraint timing is not promised as Redshift behavior. Records are buffered within
  the transform size and shared memory limits. No Redshift load-summary message is written.
  Non-tolerant loads stream each S3 object through one backend COPY, including when diagnostics or
  decimal conversion are enabled. A failed object's input is replayed locally to map PostgreSQL's
  error line back to its original physical line; successful loads need no replay.
- `IGNOREALLERRORS` skips all record conversion errors without an error-count limit. It cannot be
  combined with `MAXERROR`, including `MAXERROR 0`. COPY JOB rejects both options, matching the AWS
  restriction linked above rather than extending the ordinary COPY option to jobs.
  Unsupported columnar formats remain unsupported; authorization, missing targets and infrastructure
  failures still fail the COPY.
- Record failures write `stl_load_errors`, including failures skipped by `MAXERROR` or `IGNOREALLERRORS`.
  Diagnostics identify the S3 object, physical line, target table, session, column when available,
  raw record and field value, Redshift error code and a bounded reason. Each load receives a local
  diagnostic query ID; it is not linked to `svl_qlog`. JSON diagnostics use the last physical line
  of the object. A separate autocommit backend connection retains diagnostics when COPY fails or the
  caller rolls back. The connection and prepared statement are opened lazily and reused for the client
  connection, with a 250 ms lock timeout and 1 second statement timeout. A failed diagnostic write is
  logged without replacing the original load error, and disables further diagnostic writes for that
  client connection to avoid repeated waits. The read-only catalog view shows ordinary users their own
  session user's records and superusers all records; raw rows live in a private backing table. Existing
  catalog rows are retained when an older cluster's catalog is bootstrapped again.
  Floci deviations: `position` and `copy_job_id` are zero, and unknown error categories use code 1200.
- `FORMAT AS PARQUET` (also `FORMAT PARQUET` or bare `PARQUET`) reads Parquet files from S3 through `floci-duck`
  and loads them into the target table. It can be combined with `MANIFEST`, `COMPUPDATE`, `STATUPDATE`, and
  authorization clauses, and cannot be combined with `REGION`, text/CSV framing, or field-transform options.
- Any other clause (`FIXEDWIDTH`, `AVRO`, `ORC`,
  `ENCODING`, `ESCAPE`, `ENCRYPTED`, `MASTER_SYMMETRIC_KEY`,
  `KMS_KEY_ID`, and so on) is not recognized: the statement is forwarded unchanged and PostgreSQL
  returns its own error.
- A multi-statement query whose COPY is followed by another statement is not intercepted; send the
  COPY on its own.
- Extended Query COPY is supported when the complete statement is present in `Parse` and has no
  bind parameters. Zero-parameter JDBC `PreparedStatement` calls therefore work with pgjdbc's
  default extended mode. Statements containing bind parameters are forwarded unchanged.

Firehose delivery streams with a Redshift destination use this same path: Firehose stages each batch in S3 and
runs the `COPY` over a connection to the cluster proxy. See [Firehose](firehose.md#redshift-destination).

### Limitations

- DDL rewriting works in both Simple Query (`'Q'`) and Extended Query (`Parse`) flows. COPY and
  UNLOAD interception in Extended Query is limited to zero-parameter statements fully present in
  `Parse`; parameterized statements fail open to PostgreSQL.
- The table DDL rewrite is textual (regex-based), while statement splitting, statement-probe comment stripping, and string-literal masking are comment-aware and handle nested block comments, `--` line comments, double-quoted identifiers, escape strings (`E'...'`), and dollar-quoted literals (`$$...$$`, `$tag$...$tag$`). `DEFAULT` / `CHECK` string values are masked before DDL regexes run, and apostrophes or semicolons inside comments, literals, or quoted identifiers do not confuse literal masking or statement splitting. Comments and double-quoted identifiers remain in place so the DDL and `pg_attrdef` rewrites can see them; any unrecognized clause fails safe and reaches PostgreSQL, which returns its own syntax error.
- A `rewrite` failure or any statement the interceptor does not recognize is forwarded unmodified (fail-open); PostgreSQL then rejects the Redshift-only syntax itself.
- Simple Query ('Q') messages larger than 16 MiB bypass the interceptor and stream through verbatim without heap buffering; non-query traffic also streams through with no size limit.
- `GetClusterCredentials` / `GetClusterCredentialsWithIAM` mint a short-lived password held in memory (lost on restart). As in AWS, `GetClusterCredentials` prefixes the returned `DbUser` with `IAM:` when `AutoCreate` is false and `IAMA:` when it is true; that prefixed name is what the auth proxy and Data API accept, and the session runs as the unprefixed PostgreSQL role (`<DbUser>`), creating it as a non-superuser login role when `AutoCreate` is true and failing when it is false and missing. The session authenticates to PostgreSQL as that role itself (Floci sets a random password on the role for the life of the session and restores the stored one afterwards), so PostgreSQL, not Floci, refuses any switch to another user, the role's own `ALTER USER ... SET` defaults apply, and a master or superuser `DbUser` runs with its own permissions. Every user gets `CREATE` and `USAGE` on the `public` schema, as in Redshift. A password login by that role is refused while a temporary credential session holds it. `GetClusterCredentialsWithIAM` runs as the `IAM:<user>` or `IAMR:<role>` PostgreSQL role (auto-created if missing). `DbGroups` grants temporary session-scoped membership in existing database groups (`GRANT ...` while the session is open, revoked on close) and fails if a named group does not exist.

### UNLOAD to S3

`UNLOAD ('<select-statement>') TO 's3://<bucket>/<prefix>' [options]` runs the select on the
backing PostgreSQL container and writes
the result to S3 as one or more objects under `<prefix>`.

- `PARQUET` (also `FORMAT [AS] PARQUET`) writes Snappy-compressed Parquet v1 files using
  floci-duck. The default extension is `.parquet`; `EXTENSION` overrides it.
  Cast unconstrained `numeric` expressions to `DECIMAL(p,s)` (`p <= 38`, `0 <= s <= p`).
  Unsupported types return SQLSTATE `0A000`. `SUPER`, `INTERVAL`, `ROWGROUPSIZE`, and
  `PARTITION BY` are not supported. `MAXFILESIZE` is approximate at row-group boundaries,
  so files may be larger or smaller than the target.
  Internal staging access is scoped to the transfer session; no extra staging-bucket IAM
  permissions are required. Destination permissions are checked normally.
- Framing defaults to pipe-delimited text; `FORMAT CSV` (or `CSV`) switches to CSV
  with a `,` default. `DELIMITER`, `HEADER`, `NULL AS`, and `ADDQUOTES` are honoured
  (`ADDQUOTES` and `HEADER` force CSV framing on PostgreSQL 15).
- `PARALLEL ON` (default) names objects `<prefix>0000_part_00`,
  `<prefix>0001_part_00`, and so on; `PARALLEL OFF` names them `<prefix>000`,
  `<prefix>001`, and so on. The emulator has a single backend node, so more than one
  object appears only when the result exceeds the per-file size. When `HEADER` is
  set, the header row is repeated at the top of every object.
- `MAXFILESIZE [AS] <n> [MB|GB]` sets the per-file size; a bare number is bytes.
  Each file is buffered in memory, so the default is 6 MiB (real Redshift defaults
  to 6.2 GB) and a whole UNLOAD result is capped at 256 MiB; a larger result fails
  with a SQL error (54000). A `MAXFILESIZE` above that 256 MiB cap is not
  intercepted at all: the statement is forwarded and PostgreSQL reports its own error.
- A zero-row result still writes one object (empty, or the header row alone when
  `HEADER` is set).
- `GZIP` compresses each object and appends `.gz` to its key.
- `EXTENSION '<ext>'` is appended to each data object key, with a `.` inserted when the value does not
  start with one: `EXTENSION 'csv'` and `EXTENSION '.csv'` both give `<prefix>0000_part_00.csv`. As in
  AWS, the compression suffix is added only when no extension is given, so `EXTENSION 'txt.gz' GZIP`
  gives `<prefix>0000_part_00.txt.gz`. The value is not validated; an empty value or one containing
  `/` is not intercepted. AWS does not document whether it inserts the dot itself.
- `REGION` and key credential clauses (`CREDENTIALS 'aws_access_key_id=...'`, `ACCESS_KEY_ID`,
  `SECRET_ACCESS_KEY`, `SESSION_TOKEN`) behave as described for COPY: when S3 authorization is enforced,
  UNLOAD writes as the principal those keys name.
- `ESCAPE` is accepted and relies on PostgreSQL text framing, which already escapes the backslash,
  newline, carriage return and the delimiter. It is only valid with text framing: combined with
  `CSV`, `ADDQUOTES` or `HEADER` (which switch the framing to CSV here) the statement is not
  intercepted. Unlike Redshift, PostgreSQL also writes a tab as `\t`.
- `CLEANPATH` deletes every object whose key starts with the target prefix. The objects are listed and
  every delete is authorized up front, like the writes (with `FLOCI_SERVICES_S3_ENFORCE_AUTH` on, the
  role needs list and delete permission, and a denial fails the UNLOAD before anything is removed or
  written). The deletes themselves run when the first output arrives, so a query that PostgreSQL
  rejects leaves the previous export in place. They run on a fresh listing of the prefix, authorized
  and deleted under one bucket lock, so an object uploaded in the meantime does not survive. Objects
  already deleted are not restored if the UNLOAD fails later. The match is a plain string prefix, so `TO 's3://b/sales_' CLEANPATH` also removes
  `sales_archive/...`; end the prefix with `/` to limit it to one folder. It cannot be combined with
  `ALLOWOVERWRITE`, and an empty prefix (the bucket root) is not intercepted so a typo cannot wipe a
  bucket.
- `ENCRYPTED AUTO` is accepted and writes objects as usual. `ENCRYPTED KMS_KEY_ID '<key>'` stores the
  data and manifest objects with `aws:kms` server-side encryption and that key id; Floci does not
  encrypt the data beyond what its S3 service does for those headers. Bare `ENCRYPTED` (server-side
  encryption with the default S3 key) and the client-side `MASTER_SYMMETRIC_KEY` form are not
  intercepted.
- `MANIFEST` writes `<prefix>manifest` listing every object with its
  `content_length`.
- Without `ALLOWOVERWRITE`, a non-empty target prefix fails with SQL error XX000 and the select
  does not run. A failed UNLOAD then removes any objects it had already written. With
  `ALLOWOVERWRITE` a failed UNLOAD leaves its objects in place (they may have replaced prior data,
  so they are not deleted); a `MANIFEST` request that fails this way can leave data objects without
  a manifest, and rerunning the same statement overwrites them.
- `IAM_ROLE '<role-arn>'` is supported. The role must be associated with the cluster, exist in
  the local IAM service under that ARN, path included, and trust Redshift to assume it. With
  `FLOCI_SERVICES_S3_ENFORCE_AUTH` off, S3 policy checks are skipped. With it on, the role's
  identity policy must allow the required S3 actions, and any bucket policy must not deny the
  request. `IAM_ROLE default` uses the cluster's default role with the same permission checks.
- Any other option (`JSON`, `FIXEDWIDTH`, `MASTER_SYMMETRIC_KEY`, `MANIFEST VERBOSE`,
  `ZSTD`, `BZIP2`, `PARTITION`, and so on) is not intercepted; the
  statement is forwarded and PostgreSQL reports its own error.
- Extended Query UNLOAD is supported when the complete statement is present in `Parse` and has no
  bind parameters. Parameterized statements are forwarded unchanged.

## Catalog Views

When a Redshift cluster container starts, Floci bootstraps common Redshift system and catalog views into both `template1` (ensuring any future `CREATE DATABASE` inherits them automatically) and the active cluster database (`dev`). This ensures BI tools (Tableau, Looker, DBeaver), ORMs, and migration tools (Flyway, Liquibase, dbt) can introspect database schema metadata without missing-relation errors:

- `pg_table_def`: Table and column metadata (`schemaname`, `tablename`, `column`, `type`, `encoding`, `distkey`, `sortkey`, `notnull`).
- `svv_table_info`: Table-level summary metadata (`database`, `schema`, `table_id`, `table`, `encoded`, `diststyle`, `sortkey1`, `max_varchar`, `tbl_rows`, `size`).
- `svv_all_columns`: All columns across database schemas (`database_name`, `schema_name`, `table_name`, `column_name`, `data_type`, `is_nullable`).
- `svv_columns`: Column catalog list (`table_catalog`, `table_schema`, `table_name`, `column_name`, `ordinal_position`, `column_default`, `is_nullable`, `data_type`).
- `svv_tables`: Table catalog list (`table_catalog`, `table_schema`, `table_name`, `table_type`).
- `stv_tbl_perm`: Table persistence metadata (`id`, `name`, `db_id`, `temp`, `backup`).
- `stl_load_errors`: COPY record failures, retained independently of the load transaction.
- `sys_query_history`: Completed and failed queries executed through the cluster or Serverless workgroup proxy (`user_id`, `query_id`, `status`, `start_time`, `end_time`, `elapsed_time`, `error_message`, `returned_rows`, `returned_bytes`, `query_text`, `username`, `query_uuid`), with sensitive credential and password clauses redacted and rows filtered to the session user or superusers.
- `sys_load_history`: Completed and aborted S3 `COPY` loads (`user_id`, `query_id`, `status`, `table_name`, `start_time`, `end_time`, `duration`, `data_source`, `file_format`, `loaded_rows`, `loaded_bytes`, `source_file_count`, `source_file_bytes`, `file_count_scanned`, `file_bytes_scanned`, `error_count`, `copy_job_id`), retained independently of the load transaction and sharing `query_id` with `sys_query_history` and `sys_load_error_detail`.
- `sys_load_error_detail`: Rejected `COPY` rows exposed with AWS's unified `SYS_` columns (`user_id`, `query_id`, `transaction_id`, `session_id`, `database_name`, `table_id`, `start_time`, `file_name`, `line_number`, `column_name`, `column_type`, `column_length`, `position`, `error_code`, `error_message`) over the same autonomous store as `stl_load_errors`.
- `svl_qlog`: Query execution log view (`userid`, `query`, `xid`, `pid`, `starttime`, `endtime`, `elapsed`, `aborted`, `label`).
- `pg_user_info`: User catalog information (`usesysid`, `usename`, `usecreatedb`, `usesuper`, `useconnlimit`, `syslogaccess`).
- `svl_user_info`: Standard Redshift user information view matching AWS documented columns.
- `pg_database_info`: Database catalog information (`datid`, `datname`, `datdba`, `encoding`, `datconnlimit`).
- `stv_sessions`: Active database sessions (`process`, `user_name`, `db_name`, `starttime`, `timeout_sec`).
- `stv_recents`: Recently executed queries (`userid`, `pid`, `process`, `query`, `starttime`, `duration`, `status`).
- `svv_transactions`: Current transaction status (`txn_owner`, `txn_db`, `xid`, `pid`, `txn_start`, `lock_mode`, `relation`, `granted`).
- `stv_slices`: Cluster slice metadata (`node`, `slice`, `localslice`, `type`).
- `stl_query`: Dynamic query execution log view mapped from `pg_stat_activity` (`query`, `xid`, `pid`, `userid`, `starttime`, `endtime`, `elapsed`, `querytxt`, `database`, `aborted`, `insert_pristine`, `concurrency_scaling_status`).
- `stv_wlm_query_state`: Dynamic WLM query state view (`xid`, `task`, `query`, `service_class`, `slot_count`, `wlm_start_time`, `queue_time`, `exec_time`, `state`, `query_priority`).
- `svv_diskusage`: Disk space usage summary per relation exposing full documented Redshift block layout columns (`db_id`, `name`, `slice`, `col`, `tbl`, `blocknum`, `num_values`, `minvalue`, `maxvalue`, `sb_pos`, `pinned`, `on_disk`, `modified`, `hdr_modified`, `unsorted`, `tombstone`, `preferred_diskno`, `temporary`, `newblock`) as well as compatibility aliases (`database`, `schema`, `table_id`, `size`, `used`).

These views expose the documented Redshift column names, types, and ordering mapped from PostgreSQL internal catalogs (`pg_catalog`, `information_schema`, `pg_stat_activity`), with deterministic placeholders where PostgreSQL cannot provide multi-node metrics.

## Out of Scope

- Real Redshift SQL semantics: the data plane is stock PostgreSQL. Redshift-only table DDL keywords (DISTSTYLE / DISTKEY / SORTKEY / ENCODE) are stripped so CREATE TABLE / ALTER TABLE executes (see [SQL Interceptor](#sql-interceptor)), but the distribution/sort behavior they request is not; SUPER and Spectrum features outside those documented under [SUPER and VARBYTE](#super-and-varbyte) and [Redshift Spectrum](#redshift-spectrum-phase-1) are not emulated.
- Multi-node compute: `NodeType` and `NumberOfNodes` are stored as metadata, but every cluster is backed by a single PostgreSQL container.
- Parameter groups apply no real engine settings; values are stored and echoed back only.
- Subnet groups, VPC routing, and security groups are metadata only. A subnet group still records its tags, and takes its VPC and each subnet's availability zone from EC2 when the subnets exist there; subnets EC2 does not know are kept as given.
- A role of another account is supported for COPY, UNLOAD, Spectrum external schemas and Lambda UDFs only as a later
  role of a chain, `IAM_ROLE '<cluster-account-role>,<other-account-role>'`. The first role must be associated with
  the cluster. AWS does not allow role chaining with
  a Lake Formation enabled catalog. Reaching a bucket another account owns also needs
  `FLOCI_SERVICES_S3_GLOBAL_BUCKET_NAMESPACE=true`, since Floci keeps buckets isolated per account by default.
- The auth proxy validates the master user's password and any live `GetClusterCredentials` credential. Other non-master users pass straight through to PostgreSQL, which remains the authority for their credentials.
- A cluster using `ManageMasterPassword` keeps its generated password in sync with the
  Redshift-owned Secrets Manager secret. Updating `MasterUserPassword` through `ModifyCluster`
  updates the current secret version as well. Service-managed `RotateSecret` and scheduled rotation
  change the backend password and publish the matching secret version without invoking Lambda.
- IAM database authentication over the wire, and `sslmode=verify-full` against the self-signed proxy certificate.
