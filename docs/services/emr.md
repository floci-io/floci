# EMR

**Protocol:** JSON 1.1
**Endpoint:** `http://localhost:4566/`
**Target prefix:** `X-Amz-Target: ElasticMapReduce.*`

Floci emulates the Amazon EMR (Elastic MapReduce) management API. Clusters (job flows), instance groups and fleets, steps, Spark Connect sessions, EMR Studios and their session mappings, notebook executions, security configurations, and tags are tracked in Floci's storage backend so the AWS CLI and SDK clients can drive the full cluster lifecycle locally. EMR does not launch real Hadoop/Spark clusters. Clusters transition through their lifecycle states as a state machine. In the `docker` runner mode Spark steps, commands and scripts run for real, each in a container of its own, after the cluster's bootstrap actions (see [Running steps](#running-steps)).

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `RunJobFlow` | Creates a new cluster (job flow) and returns its `JobFlowId` |
| `DescribeCluster` | Returns the configuration and status of a cluster |
| `ListClusters` | Lists clusters, filterable by state and creation time |
| `TerminateJobFlows` | Terminates one or more clusters |
| `SetTerminationProtection` | Enables or disables termination protection |
| `SetVisibleToAllUsers` | Sets cluster visibility for the account |
| `SetKeepJobFlowAliveWhenNoSteps` | Controls auto-termination when steps complete |
| `SetUnhealthyNodeReplacement` | Toggles unhealthy-node replacement |
| `ModifyCluster` | Updates cluster-level settings such as step concurrency |
| `AddJobFlowSteps` | Adds one or more steps to a cluster |
| `DescribeStep` | Returns the detail and status of a single step |
| `ListSteps` | Lists the steps of a cluster, filterable by state |
| `CancelSteps` | Cancels pending steps |
| `StartSession` | Starts a Spark Connect session on a cluster with sessions enabled; see [Sessions](#sessions) |
| `GetSession` | Returns a session's state, times and configuration |
| `ListSessions` | Lists a cluster's sessions, newest first, filterable by state |
| `TerminateSession` | Terminates a session that has not ended |
| `GetSessionEndpoint` | Returns a session's endpoint and an authentication token valid for an hour |
| `CreateStudio` | Creates an EMR Studio in a VPC of Floci's EC2; see [Studios](#studios) |
| `DescribeStudio` | Returns a Studio's configuration |
| `ListStudios` | Lists the Region's Studios |
| `UpdateStudio` | Changes a Studio's name, description, subnets, default S3 location or encryption key |
| `DeleteStudio` | Deletes a Studio and its session mappings |
| `CreateStudioSessionMapping` | Maps an IAM Identity Center user or group to a Studio, with a session policy |
| `GetStudioSessionMapping` | Returns a user's or group's session mapping |
| `ListStudioSessionMappings` | Lists the session mappings of a Studio, or of every Studio |
| `UpdateStudioSessionMapping` | Changes a mapped user's or group's session policy |
| `DeleteStudioSessionMapping` | Removes a user or group from a Studio |
| `StartNotebookExecution` | Starts a notebook execution on a cluster; see [Notebook executions](#notebook-executions) |
| `DescribeNotebookExecution` | Returns a notebook execution's status, times and configuration |
| `StopNotebookExecution` | Stops a notebook execution that has not ended |
| `ListNotebookExecutions` | Lists notebook executions, newest first, by editor, status, time and cluster |
| `CreatePersistentAppUI` | Makes a cluster's persistent application UIs; see [Application UIs](#application-uis) |
| `DescribePersistentAppUI` | Returns a persistent application UI's types and status |
| `GetPersistentAppUIPresignedURL` | Returns a presigned URL to a persistent application UI, which opens for real in the `docker` mode; see [Application UIs](#application-uis) |
| `GetOnClusterAppUIPresignedURL` | Returns a presigned URL to a running cluster's on-cluster UI, which opens for real in the `docker` mode; see [Application UIs](#application-uis) |
| `GetClusterSessionCredentials` | Returns temporary basic credentials for a runtime role enabled cluster; see [Application UIs](#application-uis) |
| `AddInstanceGroups` | Adds instance groups to a running cluster |
| `ListInstanceGroups` | Lists the instance groups of a cluster |
| `AddInstanceFleet` | Adds an instance fleet to a cluster |
| `ListInstanceFleets` | Lists the instance fleets of a cluster |
| `ListInstances` | Lists the EC2 instances of a cluster |
| `CreateSecurityConfiguration` | Creates a named security configuration |
| `DescribeSecurityConfiguration` | Returns a security configuration |
| `DeleteSecurityConfiguration` | Deletes a security configuration |
| `ListSecurityConfigurations` | Lists all security configurations |
| `AddTags` | Adds tags to a cluster |
| `RemoveTags` | Removes tags from a cluster |
| `ModifyInstanceGroups` | Resizes or reconfigures instance groups |
| `ModifyInstanceFleet` | Changes an instance fleet's target capacities |
| `ListBootstrapActions` | Lists the bootstrap actions given to `RunJobFlow` |
| `PutManagedScalingPolicy` | Sets a cluster's managed scaling policy |
| `GetManagedScalingPolicy` | Returns a cluster's managed scaling policy |
| `RemoveManagedScalingPolicy` | Removes a cluster's managed scaling policy |
| `PutAutoTerminationPolicy` | Sets a cluster's idle timeout auto termination policy |
| `GetAutoTerminationPolicy` | Returns a cluster's auto termination policy |
| `RemoveAutoTerminationPolicy` | Removes a cluster's auto termination policy |
| `PutAutoScalingPolicy` | Attaches an automatic scaling policy to a core or task instance group |
| `RemoveAutoScalingPolicy` | Removes an instance group's automatic scaling policy |
| `ListReleaseLabels` | List release labels, in AWS's order, by prefix or application; see [Release catalogue](#release-catalogue) |
| `DescribeReleaseLabel` | A release's applications and Amazon Linux releases (the first one listed without a label) |
| `ListSupportedInstanceTypes` | The instance types a release supports, with vCPU, memory, storage and architecture |
| `GetBlockPublicAccessConfiguration` | Returns the account's block public access configuration for the Region |
| `PutBlockPublicAccessConfiguration` | Sets the account's block public access configuration for the Region |
<!-- floci:actions:end -->

## Cluster lifecycle

In the default `immediate` runner mode nothing runs, but a cluster and its steps go through the states
of the Management Guide's cluster lifecycle, each held for as long as the [configuration](#configuration)
says. A cluster is `STARTING` for the first half of `cluster-startup-delay-seconds` and `BOOTSTRAPPING`
for the second, then `RUNNING` while it runs steps and `WAITING` once it has none left. A request's
steps are all created `PENDING`, then start in the order they were added, at most `StepConcurrencyLevel`
at a time, each `RUNNING` for `step-duration-seconds`. Steps added while the cluster starts wait for it
to be ready. Raising the level with `ModifyCluster` starts the steps that now fit at once, and lowering
it lets the running ones complete. `TerminateJobFlows` makes a cluster `TERMINATING` for
`cluster-termination-delay-seconds` and then `TERMINATED`, and cancels any step not yet completed, as its
API reference says. Each call finds the clusters it reads as they stand at that moment. With every
duration at its default of 0, a cluster is ready, and its steps complete, before the call that started
them returns.

`CancelSteps` cancels a `PENDING` step, and a `RUNNING` one from release `emr-5.28.0`, as its API reference says,
adding that it "is idempotent but asynchronous". On an earlier release a `RUNNING` step answers `FAILED` with "Step
is not in a cancellable state: RUNNING".

`DescribeCluster`'s `Ec2InstanceAttributes` give back what `RunJobFlow`'s `Instances` asked for. The subnet is the one
`Ec2SubnetId` names, else the first of the instance fleets' `Ec2SubnetIds`, from which EMR "chooses the Amazon EC2
subnet with the best fit"; the availability zone is the one `Placement` names, else the first of its
`AvailabilityZones`. `RequestedEc2SubnetIds` and `RequestedEc2AvailabilityZones` are the ones requested, an empty
list when none was, as AWS gives them, and a request naming both is refused with `ValidationException`, as
"RequestedEc2SubnetIDs and RequestedEc2AvailabilityZones cannot be specified together"; AWS's wording for it is not
documented, so it is Floci's. `IamInstanceProfile` is the `JobFlowRole`, "The IAM role that was specified when the
cluster was launched", and `AdditionalMasterSecurityGroups` and `AdditionalSlaveSecurityGroups` are the ones given.

`DescribeCluster` also gives back the cluster's own settings as `RunJobFlow` took them: `EbsRootVolumeIops`,
`EbsRootVolumeThroughput`, `LogEncryptionKmsKeyId`, `RepoUpgradeOnBoot`, `PlacementGroupConfigs` as its
`PlacementGroups`, and `MonitoringConfiguration`. `RepoUpgradeOnBoot` "Applies only when CustomAmiID is used", and is
`SECURITY` for a cluster with a custom AMI that names none, as "If omitted, the default is SECURITY".
`OSReleaseLabel` is the one asked for, else the latest Amazon Linux release `DescribeReleaseLabel` lists for the
cluster's release, as "If no Amazon Linux release was specified, the default Amazon Linux release is shown in the
response". Of `KerberosAttributes` only the `Realm` is kept and given back, never a password, and a cluster without them
answers an empty structure, as AWS does. `RunJobFlow` with a security configuration whose `AuthenticationConfiguration`
has a `KerberosConfiguration` and no `KerberosAttributes` is refused, as "A security configuration with Kerberos
settings can only be used by a cluster that is created with Kerberos attributes or an error occurs" (Management Guide,
"Create a security configuration"), and so is a `CrossRealmTrustPrincipalPassword` with a security configuration that
has no `CrossRealmTrustConfiguration`, as "if you specify a principal password for a cross-realm trust ... and the
specified security configuration is not configured with cross-realm trust parameters, an error occurs" ("Use Kerberos
authentication"). A cluster that names no security configuration has none with cross-realm trust parameters, and a
`CrossRealmTrustConfiguration` has them where it names the other realm, its `Realm`, Floci's readings. No source gives
AWS's answer, so each is `ValidationException`, `RunJobFlow`'s code for its input, in Floci's words: "A security
configuration with Kerberos settings can only be used by a cluster created with KerberosAttributes." and "A
CrossRealmTrustPrincipalPassword can only be used with a security configuration that has a
CrossRealmTrustConfiguration.". Floci runs no KDC, cluster-dedicated or external, so a Kerberized cluster's applications
authenticate as they would without Kerberos. A member the model requires (the `Realm` and `KdcAdminPassword`, a
placement group's `InstanceRole`, a CloudWatch log configuration's `Enabled`) or a value outside its enum is refused
with the framework's `ValidationException`. So are two placement groups for one instance role, and one for the primary
nodes of a cluster without multiple primary nodes, in AWS's words: "Placement group supports single placement strategy
for an instance role. Found multiple strategy for the following instance role: MASTER", and "Placement group support for
master node is available only for multi-master cluster and not for single-master cluster." A cluster has multiple
primary nodes with "an instance count value of 3 for the primary node instance group", or "the TargetOnDemandCapacity of
3, TargetSpotCapacity of 0 for the primary instance fleet". As "only primary node types are supported by the placement
group strategy, and the SPREAD strategy is applied to those primary nodes", a placement group for another role, or with
a strategy other than `SPREAD` or `NONE`, is refused with `ValidationException` too, in Floci's words. One without a
strategy gets `SPREAD`, as "the MASTER instance role automatically uses SPREAD as the placement group strategy".

The limits the API reference and the Management Guide give steps are checked, in each operation's own error code, in
Floci's words, as no source gives AWS's: a `StepConcurrencyLevel` from 1 to 256 ("You can specify a minimum of 1 step
and a maximum of 256 steps"), which `RunJobFlow` refuses with `ValidationException` and `ModifyCluster` with
`InvalidRequestException`; at most 256 steps `PENDING` or `RUNNING` ("only 256 steps can be RUNNING or PENDING at any
given time", a `CANCEL_PENDING` one counted as running), which `RunJobFlow` and `AddJobFlowSteps` refuse with
`ValidationException`; no step with an `ActionOnFailure` other than `CONTINUE` added while the level is above 1 ("The
step is not submitted and the action fails with a message that the ActionOnFailure setting is not valid"), which
`AddJobFlowSteps` refuses with `ValidationException`, a step naming none taking `TERMINATE_CLUSTER`, as it is
submitted, and so refused too; and `CancelSteps` "Available only
in Amazon EMR versions 4.8.0 and later, excluding version 5.0.0", with at most 100 steps a request from release
7.14.0 and 256 before it ("With Amazon EMR releases 7.14.0 and later, the maximum number of steps you can cancel per
request is 100. With earlier releases, the maximum is 256 steps per request"), refused otherwise with
`InvalidRequestException`. A `StepCancellationOption` other than `SEND_INTERRUPT` and `TERMINATE_PROCESS` gets the
framework's enum message.

In the `docker` runner mode a cancelled `RUNNING` step is `CANCEL_PENDING` while its driver stops, and keeps its
place among the running steps until the driver is gone: then it is `CANCELLED`, and the next `PENDING` step starts.
That is Floci's reading of the Management Guide's "Canceling a running step does not allow a pending step to start
running, assuming no change to stepConcurrencyLevel", beside "Canceling a running or pending step removes that step
from the active step count"; its step events have a `CANCEL_PENDING` row, "was cancelled at Time and is pending
cancellation". Cancelling a `CANCEL_PENDING` step again answers `SUBMITTED`, and the step is `CANCELLED` however
its driver ends. `StepCancellationOption` says how the driver goes, as the Management Guide's "Cancel steps" describes:
with `SEND_INTERRUPT`, the default, "EMR sends a SIGTERM signal to the step", and the step's command, which a step's
container runs under an init process so that the signal reaches it, may catch it to clean up, or runs on if it
ignores it; with `TERMINATE_PROCESS` "EMR sends a SIGKILL signal to the step and all its descendant processes which
terminates them immediately", as Floci's cancel always did. A `TERMINATE_PROCESS` cancel kills a step a
`SEND_INTERRUPT` one left running, and a cluster's end kills it too. The step's container stops, and what the
applications it started on YARN have logged goes to
`containers/` (see **Output**), while an application in `--deploy-mode cluster` runs on to its end: EMR's cancel
signals the step and its descendant processes, and "asynchronous processes are not affected", as the Management
Guide puts it. In the `immediate` mode nothing runs, so a cancelled `RUNNING` step is `CANCELLED` at once and makes
room for the next.

A cluster created with `Instances.KeepJobFlowAliveWhenNoSteps` set to `false` terminates after its
initial steps or steps added later complete, reporting `ALL_STEPS_COMPLETED`, without waiting first. A
cluster with no steps remains `WAITING` until steps are added. Set `KeepJobFlowAliveWhenNoSteps` to
`true` to keep the cluster `WAITING` after its steps complete. Automatic step-completion termination
also applies when termination protection is enabled.
`AddJobFlowSteps` rejects a `TERMINATING` or `TERMINATED` cluster without adding steps or changing its
termination status, and answers an unknown cluster with `ValidationException` "Specified job flow ID
does not exist.", as AWS does.
Instance groups and fleets follow their cluster's state, Floci's reading, as no source says when theirs apply:
`PROVISIONING` while it is `STARTING`, with nothing running or provisioned yet (the guide's events end an instance
fleet's provisioning with "Provisioning for instance fleet ... is complete ... The instance fleet now has On-Demand
capacity of Num"), `BOOTSTRAPPING` while it is, with every instance up for its bootstrap actions, `RUNNING` while it
runs or waits, and `TERMINATING` as it ends; one added later takes the state the cluster's others are in. Once it is
`TERMINATED` they report `TERMINATED` with zero running or provisioned capacity; their requested and target
capacities remain recorded, and a group that ended while it was provisioned counts the instances it asked for as
terminated, which `ListInstances` lists so, as an ended fleet's targets are. `ListInstances` gives each instance
its group's or fleet's state, `PROVISIONING`,
`BOOTSTRAPPING`, `RUNNING` (while its cluster ends too) or `TERMINATED`, lists one being provisioned though none runs
yet, and its `InstanceStates` filter keeps the instances in the states it names. A cluster terminated while it is
`STARTING` keeps the instances it was provisioning listed, still `PROVISIONING` and with none of them running, until
it is `TERMINATED`, so the same instances are listed throughout. `ListInstances` numbers the
synthetic IDs and addresses of the `MASTER`
group's or fleet's instance first, so the primary node keeps `i-00000000000000001` and `10.0.0.1`, as
`DescribeCluster`'s `MasterPublicDnsName` says, while the others resize, and every other instance's private
address is `10.<group>.0.<n>`, its group's or fleet's number in the cluster and its own in it, so it too stays while
another resizes. `ModifyInstanceGroups`' `EC2InstanceIdsToTerminate` ends those instances of a group, which leave the
listing and, in the `docker` runner mode, take their core or task node with them, its HDFS blocks moved first; "After
you terminate the instances, the instance group will not return to its original requested size", so the group's
requested and running counts go down by as many. An instance of a group shrinking past the count it asks for, which
the shrink is removing already, goes at once without lowering that count again. The group's other instances keep
their IDs, addresses and nodes, as
do the cluster's other groups', and an instance the group gets later takes a new ID, not an ended one's. An
`InstanceCount` beside them is the group's size after that. An ID that is not one of the group's instances is refused
with `ValidationException`, and a `MASTER` group's with `InvalidRequestException`, as its count is; AWS's wording for
these is not documented, so it is Floci's. An instance fleet has an instance for each unit of its capacity, its
on-demand ones first, each of the
first instance type in its `InstanceTypeConfigs`. `InstanceGroupId` and `InstanceGroupTypes` keep instance groups'
instances, `InstanceFleetId` and `InstanceFleetType` instance fleets', and a call's filters all apply together.
`ListInstances` retains each group's or fleet's
instances with their original synthetic IDs and `TERMINATED` status for 30 days after termination. New groups or fleets are rejected
on terminated clusters. As on AWS, `ModifyInstanceGroups` answers `ValidationException` "An instance
group may only be modified when the cluster is running or waiting." for a cluster in any other state,
and `ModifyInstanceFleet` answers `InvalidRequestException` "A job flow that is shutting down,
terminated, or finished may not be modified." with `ErrorCode` `INVALID_JOB_SHUT_DOWN` for a
`TERMINATING` or `TERMINATED` one, and "An instance fleet may only be modified when the cluster is
running or waiting." with `ErrorCode` `MODIFY_INSTANCE_FLEET_OF_RUNNING_JOBFLOW_ONLY` for one in any
other state, such as `STARTING` or `BOOTSTRAPPING`. `AddInstanceFleet` gives a `TERMINATING` or
`TERMINATED` cluster the "shutting down" answer, and `AddInstanceGroups` gives it as
`ValidationException`, as `AddJobFlowSteps` does. `InstanceStates` filters the modeled `RUNNING` and
`TERMINATED` instances. As `ListInstances` "Provides information for all active Amazon EC2 instances and Amazon EC2
instances terminated in the last 30 days, up to a maximum of 2,000", a call lists at most 2,000 and gives a `Marker`
for the next; a `Marker` no call gave is refused with `InvalidRequestException`.
A cluster's `SecurityConfiguration` names one `CreateSecurityConfiguration` made, and `DescribeCluster` gives it back.
`RunJobFlow` naming one that does not exist is refused with `ValidationException` 'Security configuration with name
"<name>" does not exist.'; no source gives AWS's answer, so the code is the one `RunJobFlow` refuses its other input
with, and the wording that of `DescribeSecurityConfiguration` and `DeleteSecurityConfiguration`.
The security configuration calls answer as AWS's evaluation suite records EMR answering them.
`DescribeSecurityConfiguration` and `DeleteSecurityConfiguration` of a name none has are refused with
`InvalidRequestException` 'Security configuration with name "<name>" does not exist.' and the `ErrorCode`
`ResourceNotFound`. `CreateSecurityConfiguration` of a name one has is refused with "SecurityConfiguration with name
'<name>' already exists.", unless it is the same configuration again, which is accepted and leaves the one created; the
same members in another order or spacing count as the same, Floci's reading, as the suite records only the identical
text. It refuses a configuration with `InvalidRequestException`, "Invalid security configuration; " and the `ErrorCode`
`INVALID_SECURITY_CONFIGURATION`: JSON it cannot read, "Malformed Json string."; an S3 `EncryptionMode` other than the
four, "instance value (<mode>) is not allowed; allowed values: [SSE-S3, SSE-KMS, CSE-KMS, CSE-Custom]."; `SSE-KMS` or
`CSE-KMS` without an `AwsKmsKey`, "AwsKmsKey are required for 'SSE-KMS' or 'CSE-KMS' EncryptionMode."; `CSE-Custom`
without its `S3Object` and `EncryptionKeyProviderClass`, "S3Object and EncryptionKeyProviderClass are required for
'CSE-Custom' EncryptionMode."; and an `HttpPutResponseHopLimit` past 64, "instance value (65) is not allowed; maximum
allowed value is: 64.". Floci's readings, as the suite records none of them: JSON that is no object has the words of
JSON EMR cannot read, an `Overrides` entry is checked as the configuration's own S3 encryption is, an instance metadata
setting below its minimum is refused in the same words for it ("minimum allowed value is: 1."), a
`MinimumInstanceMetadataServiceVersion` past 2 as a hop limit past 64 is, and either setting that is no JSON integer
with "instance value (<value>) is not allowed; an integer is required.". `ListSecurityConfigurations` gives 50 at a
time, by name, with a `Marker` for the next, and refuses a `Marker` no call gave, or one given for another account's or
Region's list, with "Marker '<marker>' is not valid." and the `ErrorCode` `MalformedMarker`.
A security configuration's Amazon S3 encryption, its `AtRestEncryptionConfiguration`'s `S3EncryptionConfiguration` where
`EnableAtRestEncryption` is true, applies to what the cluster's nodes write to S3, as EMR's applies to what EMRFS writes
(Management Guide, "Create a security configuration"). Floci's nodes write S3 through S3A, so `SSE-S3` and `SSE-KMS`
become S3A's `fs.s3a.encryption.algorithm`, `AES256` or `SSE-KMS`, and `fs.s3a.encryption.key`, the `AwsKmsKey`, in
`core-site`, and each of its `Overrides` the same for its `BucketName`, so the steps' Spark, `hadoop` command and Hive,
the Hive metastore, and HBase on S3, whose daemons get them in their `hbase-site`, write objects that Floci's S3 keeps
with that encryption and key. They come before the cluster's own `Configurations`, which take their place where they
name the same setting, and `DescribeCluster` gives the cluster's own back alone. That is as the configuration stood when
`RunJobFlow` created the cluster. `CSE-KMS` and `CSE-Custom`, whose encryption "takes place in the EMRFS client on your
cluster", are not applied: S3A has no client-side encryption in the images Floci runs, so a cluster that asks for them
is written without encryption, and so is a bucket whose override asks for them, rather than with the cluster's. Hue's S3
browser, which does not use EMRFS on EMR either, writes without.
A security configuration's local disk encryption, a `LocalDiskEncryptionConfiguration` where `EnableAtRestEncryption` is
true, encrypts the blocks the cluster's HDFS carries between its nodes and its clients, as EMR's sets "Data encryption
on HDFS block data transfer ... to true and ... to use AES 256 encryption" (Management Guide, "Encryption options"):
every node's `hdfs-site.xml` gets Hadoop's `dfs.encrypt.data.transfer`, its cipher suite `AES/CTR/NoPadding` with a
256-bit key, and the block access tokens it needs, with the `hdfs-site` value of the node's own `Configurations` in
place of one they name, its instance group's over the cluster's (see below). The steps and the Hive metastore take the
primary node's, so they use AES too; another server of Floci's that reads a Hadoop configuration of its own still has
its blocks encrypted, with SASL's own cipher in place of AES. That is as the configuration stood when `RunJobFlow`
created the cluster, on a cluster that runs YARN (see **YARN**): one that runs none takes none of these settings, and
Floci logs a warning naming them. Its other HDFS setting, "Secure Hadoop RPC is set to
Privacy", "requires that Kerberos authentication is enabled" ("Encryption in transit"), and Floci runs no KDC, so RPC is
not encrypted. Nor are the volumes: the nodes' disks are Docker's, so neither its instance store nor EBS encryption
(`EnableEbsEncryption`), with LUKS or with the key it names, applies.
A security configuration's in-transit encryption, where `EnableInTransitEncryption` is true, turns on the part of it
that needs no certificate: "spark.authenticate is automatically set to true and uses AES-based encryption for RPC
connections" (Management Guide, "Understanding in-transit encryption"), so the cluster's `spark-defaults` get
`spark.authenticate` and `spark.network.crypto.enabled`, under the cluster's own, and its Spark steps' driver and
executors authenticate and encrypt what they send each other with Spark's AES-based protocol. That is as the
configuration stood when `RunJobFlow` created the cluster, and so are its certificates. Those of the `PEM` provider, a
`TLSCertificateConfiguration` whose `CertificateProviderType` is `PEM`, are read from the zip file its `S3Object` names
in Floci's S3, an `s3://` path or an S3 ARN, as each node of a cluster that runs YARN (see **YARN**) starts, and the
primary node of one with Trino alone from `emr-7.14.0`, which runs none, as EMR distributes them to every node. The zip
file "must contain files named exactly privateKey.pem and certificateChain.pem", at its top, and may hold a
`trustedCertificates.pem` ("Create a security configuration"). A node holds them as JKS key stores in
`/usr/share/aws/emr/security/conf`, the folder of EMR's own, each with a random password of its own: `keystore.jks`, the
private key with its certificate chain, and `truststore.jks`, the trusted certificates. The `ssl-server.xml` of its
Hadoop configuration names both and its `ssl-client.xml` the trust store, with the `hadoop-ssl-server` and
`hadoop-ssl-client` classifications of the node's own `Configurations` over them, its instance group's over the
cluster's. Without `trustedCertificates.pem` a node has no trust store and trusts Java's own authorities. Its
NodeManager serves MapReduce's shuffle over TLS, as EMR's does on port 13562 from `emr-4.8.0` ("Understanding in-transit
encryption"): its `mapred-site.xml` and the steps' jobs get `mapreduce.shuffle.ssl.enabled`, under the `mapred-site` of
the node's own `Configurations`, its instance group's over the cluster's, so reducers fetch map output over TLS. From
`emr-6.11.0` Hive's Tez shuffles through Tez's own handler instead, over HTTP, as the guide gives Tez's endpoints no
in-transit encryption and says port 13562 "is only used by Hadoop MapReduce" (see **Hive steps**). As on EMR, a
certificate whose common name is not the wildcard of the nodes' private DNS names, `*.ec2.internal` in `us-east-1` and
`*.<region>.compute.internal` elsewhere, fails the reducers' hostname check unless the cluster's `core-site` sets
`hadoop.ssl.hostname.verifier` to `ALLOW_ALL`. Its HDFS NameNode and DataNodes serve their web
interfaces over TLS too, on ports 9871 and 9865, beside HTTP on 9870 and 9864, as the guide lists both for every cluster
("View web interfaces hosted on Amazon EMR clusters"): the node's `hdfs-site` gets `dfs.http.policy` `HTTP_AND_HTTPS`,
under the cluster's own. Floci publishes neither port, so clients reach them from the cluster's network, as its steps
do; it runs no JournalNode. From `emr-7.3.0` its YARN's web interfaces serve TLS alone too: the ResourceManager on port
8088, the timeline server on 8188, each NodeManager on 8044 and the JobHistory server on 19890, as the guide lists them
for TLS; their `yarn-site` gets `yarn.http.policy` `HTTPS_ONLY` and their `mapred-site`
`mapreduce.jobhistory.http.policy` `HTTPS_ONLY`, under the cluster's own, as "To disable HTTPS for the YARN web
application endpoints, configure yarn.http.policy = HTTP_ONLY", and a node's instance group's over the cluster's for its
NodeManager. Its steps' jobs take the policies too. Floci's application UI links reach them over HTTPS, taking the
certificate as it is, as Floci reaches them at an address of its own, and Floci's Hue reaches them over HTTPS without
checking it, as AWS documents no setting of Hue's for them. Its Spark History Server serves TLS on port 18480, as the
guide lists it from `emr-5.3.0`: its `spark-defaults` gets `spark.ssl.historyServer.enabled` `true`, under the cluster's
own, and the server reads the primary node's key stores, so its HTTP port, 18080, answers with a redirect there, and
Floci's application UI links and Hue reach it on 18480, links over HTTP to 18080 among them, as the redirect would send
them. From `emr-7.10.0` its `spark-defaults` also gets `spark.yarn.historyServer.address`
`${hadoopconf-yarn.resourcemanager.hostname}:18480`, the guide's own fix, so YARN's links to an ended application lead
to its history over HTTPS; on `emr-7.3.0` to `emr-7.9.0` they lead to 18080, the known issue the guide gives for those
releases. From `emr-7.3.0` its Tez UI serves TLS alone on port 8080, which the guide has "HTTPS-enabled when in-transit
encryption is enable", with the zip file's own PEM files, which each node keeps in
`/emr/instance-controller/emr-encryption`, the folder AWS's error for a private key it cannot read names; Floci's
application UI links reach it over HTTPS. No classification configures the server the Tez UI runs on, so a cluster has
no setting that turns its TLS off. The Spark History Server and Tez UI Floci keeps after the cluster ends serve HTTP. A
configuration with no `S3Object`, or a zip file that cannot be read from S3, is no zip file, is larger than 1 MiB with
its files inflated, lacks either file, holds a key or certificate that cannot be read, or a key that is not its first
certificate's keeps the node from starting, so the step that started it fails ("The step could not start: ..."), where
EMR fails the cluster as it starts. A private key a passphrase protects fails in AWS's words, "Failed to read the
private key from /emr/instance-controller/emr-encryption/privateKey.pem" ("Using PEM certificates"); the other failures
are in Floci's, as AWS documents none. A step's own container, a notebook execution's, and those of the cluster's Livy,
Zeppelin, Oozie and HiveServer2 servers, which on EMR run on the primary node, get the same files before they start,
with the `ssl-server.xml` and `ssl-client.xml` in `/etc/hadoop/conf` as well, where the Release Guide has a HiveServer2
client on that node read the trust store and its password with `sed` and `awk` ("In-transit encryption in HiveServer2"),
each property's name and value on lines of their own, as those commands take them to be; their Hadoop, Hive's included,
takes those two files. From `emr-6.9.0` its HiveServer2 serves TLS, as the Release Guide has it from that release, on
its Thrift port, 10000, and on 10001 where it serves HTTP, and from `emr-7.3.0` its web UI on 10002 too, as the guide's
table lists them: its `hive-site` gets `hive.server2.use.SSL` and, from `emr-7.3.0`, `hive.server2.webui.use.ssl`
`true`, under the cluster's own, and the server reads the primary node's key store from a `hive-ssl.xml` beside
`ssl-server.xml`, which its own `hive-site.xml` includes. A step connects to it with the guide's JDBC URL, which adds
`ssl=true;sslTrustStore=TRUSTSTORE_PATH;trustStorePassword=TRUSTSTORE_PASSWORD`, the trust store and its password read
as above, and Hue's Hive editor reaches it over TLS, taking its certificate as it is, as Hue takes those of the
cluster's other servers. From `emr-7.3.0` its Hive metastore serves TLS too, on its port, 9083, as the guide's table
lists it from that release: its `hive-site` gets `hive.metastore.use.SSL` `true`, under the cluster's own, and the
metastore reads, from the same `hive-ssl.xml`, which its Hive configuration includes after the image's `hive-site.xml`,
`keystore-thrift.jks`, a copy of the key store in the same folder, the file the Release Guide has Spark trust. Its
clients trust that copy: Hive's steps and its HiveServer2 through the same file, and from `emr-7.4.0` the cluster's
Spark, whose steps, sessions and notebook executions get `spark.hadoop.hive.metastore.use.SSL` `true` and
`spark.hadoop.hive.metastore.truststore.path` `/usr/share/aws/emr/security/conf/keystore-thrift.jks` in their
`spark-defaults`, under the cluster's own, where the metastore serves TLS. On `emr-7.3.0` they do not, as the Release
Guide's notes for that release alone have a cluster set them itself ("If you don't use Kerberos authentication, you must
configure Spark to use SSL"), which its `spark-defaults` can do. The catalogs of the cluster's Trino on the metastore
reach it over TLS, each Trino container trusting the zip file's `certificateChain.pem`. PrestoDB has no TLS client for a
metastore, so on a cluster whose Presto Floci runs the metastore serves plain Thrift. The cluster's Trino or PrestoDB
serves HTTPS alone, on `http-server.https.port` 8446, as the Management Guide's table lists Presto's coordinator and
workers from `emr-5.6.0` and Trino's from `emr-6.1.0`, earlier than any release Floci runs either on, and the Release
Guide has EMR set `http-server.http.enabled` to `false` on all nodes ("Using SSL/TLS and configuring LDAPS with
Presto"): each engine container gets the primary node's `keystore.jks` and `truststore.jks` in the same folder before
it starts, its `config.properties` the key store for HTTPS, its nodes reach each other over HTTPS with the key store
and, where the zip file has `trustedCertificates.pem`, the trust store (Trino's
`internal-communication.https.truststore.*`, PrestoDB's `trust-store-path` and `trust-store-password`), else Java's own
authorities, as "internal communication between the ... coordinator and workers uses TLS", and they find the
coordinator at the primary node's name, which the certificates are for, the coordinator's `node.internal-address` too,
all under the cluster's own `trino-config` or `presto-config`, whose `http-server.https.port` moves the port, and whose
`http-server.https.enabled` set to `false` on the primary node keeps the engine on plain HTTP. Trino's automatic
certificates for its internal communication, which it makes when given neither store, are for IP addresses, and with
the cluster's certificate served the nodes would not reach each other (measured on Trino 446). Floci's routes reach it
on that port over HTTPS, taking the certificate as it is, and a step's `trino-cli` or `presto-cli` at
`https://<primary node>:8446`, trusting the trust store the node's `ssl-server.xml` names, read with the Release Guide's
commands for HiveServer2, unless the step names a trust store of its own, as the Management Guide's LDAP examples run
`trino-cli` with no server or trust store; Trino then takes the password a step's `trino-cli` sends (see **Trino**), and
PrestoDB still takes none (see **Presto**). From `emr-7.4.0` the cluster's Livy serves HTTPS alone on its port (see
**Livy**), as the Management Guide's table lists `livy.server.port` 8998 from that release and "Beginning with release
7.4.0, HTTPS is enabled with Apache Livy by default" (Release Guide, "Enabling HTTPS with Apache Livy"): its `livy.conf`
names the key store, and its passwords, that the primary node's `ssl-server.xml` names, read as the trust store above,
as that topic's script does, before the cluster's `livy-conf`, whose own key store wins. Floci's route to it, Hue's
Spark notebook and JupyterHub's Sparkmagic kernels reach it over HTTPS, taking its certificate as it is, as AWS
documents no setting of Hue's or Sparkmagic's for it: Hue's `[spark]` gets `ssl_cert_ca_verify` `false` and Sparkmagic's
`config.json` `ignore_ssl_errors` `true`, under the cluster's own `hue-ini` and `jupyter-sparkmagic-conf`. From
`emr-7.4.0` the cluster's Hue serves HTTPS on its port too (see **Hue**), as the Management Guide's table lists Hue's
`http_port` 8888 from that release and "By default, Hue supports TLS when in-transit encryption is enabled": the
cluster's `hue-ini` gets `desktop` `ssl_certificate` and `ssl_private_key`, the primary node's PEM files, under its own
`hue-ini`, and Floci's route to it reaches it over HTTPS, taking its certificate as it is. From `emr-7.3.0` the
cluster's Zeppelin serves HTTPS alone (see **Zeppelin**), as the Management Guide's table lists
`zeppelin.server.ssl.port` 8890 from that release and "By default, Zeppelin supports TLS when you enable in-transit
encryption in your EMR cluster": its `zeppelin-site.xml` gets `zeppelin.ssl` `true` and the key store, its type and
its passwords, that the primary node's `ssl-server.xml` names, read as for Livy, before the cluster's `zeppelin-site`,
and Floci's route to it reaches it over HTTPS, taking its certificate as it is. From `emr-7.3.0` the cluster's Oozie
serves HTTPS too (see **Oozie**), as the Management Guide's table lists `oozie.https.port` 11443 from that release:
its `oozie-site.xml` gets `oozie.https.enabled` `true` and the key store and its password that the primary node's
`ssl-server.xml` names, read as for Livy, before the cluster's `oozie-site`; Floci's route to it and Hue's Oozie editor
reach it over HTTPS on that port, taking its certificate as it is, Hue's `[liboozie]` getting `ssl_cert_ca_verify`
`false` under the cluster's own `hue-ini`, and its launchers still call it back over HTTP, as their callback URLs, "by
default, they are over HTTP, even with In-Transit Encryption enabled" (Release Guide). Certificates
that EMR makes itself (`EMR`) or that a Java class of the customer's provides (`Custom`) are not made, so a cluster with
them has Spark's AES and no TLS. The TLS of the other endpoints certificates are for, Spark's own UI on port 4440 among
them, is not applied; the endpoints that use SASL also need Kerberos, which Floci does not run.
A cluster made with `RunJobFlow`'s uniform form, `MasterInstanceType`, `SlaveInstanceType` and `InstanceCount` in place
of `InstanceGroups` or `InstanceFleets`, gets the instance groups that form describes: "If the value is 1, the same
instance serves as both the master and core and task node. If the value is greater than 1, one instance is the master
node and all others are core and task nodes." That is a `MASTER` group of one `MasterInstanceType` instance and, for a
count above 1, a `CORE` group of the rest as `SlaveInstanceType`, both `ON_DEMAND`. The master group is named
`Master InstanceGroup`, as in `DescribeJobFlows`' sample response; no source names the core group, so Floci names it
`Core InstanceGroup`. A single instance needs no `SlaveInstanceType`, as AWS runs one without it, but core nodes do, as
"all three must be present": a request for more instances without it is refused with `ValidationException`
"SlaveInstanceType is required when InstanceCount is greater than 1."; AWS's wording is not documented, so it is
Floci's.
A cluster has instance groups or instance fleets, never both, as "instance fleets and instance groups cannot coexist in a
cluster": `RunJobFlow` with both is refused with `ValidationException` "The RunJobFlow request can contain
InstanceFleets parameters or InstanceGroups parameters, but not both.", the API reference's own words, and
`AddInstanceGroups` on a cluster with instance fleets with `ValidationException`, `AddInstanceFleet` on one with
instance groups with `InvalidRequestException`, each saying the cluster uses the other kind; AWS's wording for these is
not documented, so it is Floci's. A fleet without its `InstanceFleetType`, or with an `InstanceTypeConfigs` member
without its `InstanceType`, both required, is refused with the framework's `ValidationException`.
`ListInstanceFleets` gives each fleet's `InstanceTypeConfigs` back as its `InstanceTypeSpecifications`, with a
`WeightedCapacity` of 1 where a config sets none and a `BidPriceAsPercentageOfOnDemandPrice` of 100 where it sets
neither bid price, the defaults the API reference gives, and its `EbsConfiguration` as one `EbsBlockDevice` per volume.
The reference names no devices, so Floci names them `/dev/sdb`, `/dev/sdc` and on. A config attaching more than 25
volumes to an instance is refused with `ValidationException` "There is a limit of 25 volumes per instance.", the
Management Guide's own limit and sentence; AWS's error for it is not documented. A fleet keeps its
`LaunchSpecifications`, `ResizeSpecifications` and `Context`, which `ListInstanceFleets` gives back, and
`ModifyInstanceFleet` changes the target capacities, `ResizeSpecifications`, `InstanceTypeConfigs` and `Context` it
gives; Floci provisions nothing the specifications would steer, so they change no instance. The configs replace the
fleet's own, as the Management Guide's "Reconfiguring instance fleets" warns: "Not including fields can result in
overwriting specifications you declared at launch". They must name every instance type the fleet has, as "You must
include all instance types that are part of your instance fleet in the modify request"; one that leaves a type out is
refused with `InvalidRequestException`, AWS's error for it not being documented. Its configs are checked as
`AddInstanceFleet` checks them, and on both calls specifications that are not an object, or a `Context` that is not a
string, are refused with `SerializationException`, as every member of the wrong JSON type is.
An instance group keeps its `EbsConfiguration` and `CustomAmiId`, from `RunJobFlow` or `AddInstanceGroups`, and
`ListInstanceGroups` gives them back as its `EbsBlockDevices`, one per volume named as a fleet's are, its
`EbsOptimized` and its `CustomAmiId`, under the same limit of 25 volumes per instance; its instances' EC2 descriptions
give its `CustomAmiId` as their image, over the cluster's. `ListInstances` gives each instance its `PublicIpAddress`,
the one its `PublicDnsName` names, in 203.0.113.0/24, RFC 5737's documentation range, for a cluster's first 254
instances and past them in 100.64.0.0/10, RFC 6598's shared address space. It gives an `EbsVolumes` entry for each
device its group or instance type config gives it, with a volume id of Floci's own that differs between clusters.
`ModifyInstanceGroups` keeps a group's `ShrinkPolicy`, which `ListInstanceGroups` gives back, and a shrink it comes with
follows its `InstanceResizePolicy`: it ends the "Specific list of instances to be terminated when shrinking an instance
group" first, then the group's last instances, passing the "Specific list of instances to be protected when shrinking an
instance group". Those instances end as `EC2InstanceIdsToTerminate` ends them, so their ids are not taken again, and a
later entry of the same request for the group counts from what an earlier one leaves. An id to terminate that is not
one of the group's running instances is refused with `ValidationException`, as `EC2InstanceIdsToTerminate` refuses it,
and so is a shrink the protected instances leave short, rather than ending one of them; AWS's answer to either is not
documented, so the wording is Floci's. Its `DecommissionTimeout` changes nothing, as Floci's nodes have no
decommissioning to wait for.
`ModifyInstanceGroups` keeps the `Configurations` it gives a group, which `ListInstanceGroups` gives back with the
group's `ConfigurationsVersion`. With `ReconfigurationType` `MERGE` they are merged into the group's own, as the Release
Guide's "Reconfigure an instance group in a running cluster" has it: "This option only adds or modifies the new
configurations that you submit. It preserves existing configurations." A classification they name takes their
properties over its own, and its nested configurations are merged the same way; the group's other classifications
stay. `OVERWRITE`, the default, replaces them. `MERGE` is "supported for Amazon EMR releases 5.35.0 and 6.6.0 and
later"; on an earlier release it is refused with `ValidationException`, in Floci's wording, and a type that is neither
with the framework's enum message.
A group's `Configurations`, given at creation or by `ModifyInstanceGroups`, reach its nodes, as "You can specify a
separate configuration for each instance group (master, core, and task)": what runs there takes the cluster's
`Configurations` with the group's over them, as "You can only override, and not delete, cluster configurations that were
specified during cluster creation": a property the group names takes the place of the cluster's in its classification,
and the cluster's others stay. The master group's reach the primary node: its daemons, HBase's master, ZooKeeper,
Phoenix's Query Server and the query engine's coordinator among them, the servers of its applications and the steps,
which run there. A reconfiguration of the master group starts again at once each of the cluster's Livy, Zeppelin and
Oozie servers and its HiveServer2 whose settings it changes, as "Amazon EMR restarts the applications to allow the new
configurations to take effect", the others running on; one that had ended starts again where its settings change. A
primary node that runs is brought to them at once, as a step would bring it: the Hue or JupyterHub beside it whose
settings they change starts again, and so does the node itself, on its data, where they change a daemon it runs or a
port it publishes, the Hive metastore's settings, HBase's or a server's port for one, and the query engine's
coordinator, with its workers, where they change its own. A step started after it runs with them. A core or task group's
reach a core node's HBase region server, each node's query engine worker, and the HDFS encryption settings a security
configuration's local disk encryption gives each node's daemons: a reconfiguration of the group reaches its nodes as a
resize does, and starts each again where it changes what it runs with, a core node on its data. What else a core or task
node runs, its DataNode and NodeManager, takes Floci's settings, so the group's other classifications, and the rest of
its `hdfs-site`, change nothing there, and HDFS keeps the copies of a block the cluster's own `hdfs-site` gives it,
whatever a group's says. What HBase's master and its region servers share is the primary node's on every node: whether
HBase keeps its data on S3 or in the cluster's HDFS, its `hbase.rootdir` and its `hbase.wal.dir`. A worker finds the
coordinator at the port the primary node's settings give it, whatever port its own group gives the worker. HBase on S3,
and Presto, which does not run where it is asked to authenticate, run or not as the primary node's settings say, and a
query engine that a reconfiguration of the master group refuses is removed, with its workers.
On a cluster of instance fleets, the `Configurations` of an instance type config reach the fleet's nodes of that type,
as "Reconfigurations are declared at the InstanceTypeConfig level" (Management Guide, "Reconfiguring instance fleets"):
Floci provisions every node of a fleet as its first instance type, so they take that type's config's over the cluster's,
as a group's nodes take the group's. The master fleet's reach the primary node, and a core or task fleet's its nodes, as
a master, core or task group's do. `ModifyInstanceFleet` with new configs reaches them as `ModifyInstanceGroups` does, a
master fleet's bringing the primary node to them at once, and its configs take the place of the fleet's: "If you want to
add a configuration to an instance type, you must include all previously specified configurations for that instance type
in your new `ModifyInstanceFleet` request. Otherwise, the previously specified configurations are removed."
A managed scaling policy, from `PutManagedScalingPolicy` or `RunJobFlow`, takes a `UtilizationPerformanceIndex` of 1,
25, 50, 75 or 100 only, as the Management Guide's "Advanced Scaling for Amazon EMR" says: "If you set the index to
values other than these, it results in a validation error." One outside the model's 1 to 100 is refused with the
framework's `ValidationException`, and another with `ValidationException` in Floci's wording, as the guide gives none.
The policy is kept and given back as written.

A resize, by `ModifyInstanceGroups`, `ModifyInstanceFleet` or managed scaling, makes each instance group or fleet it
changes `RESIZING`, as "When you make a change to the number of nodes, the Status of the instance group updates. When
the change you requested is complete, the Status is Running": its running count, or a fleet's provisioned capacity,
`ListInstances`' instances and the capacity metrics' `Running` ones stay as they were until its nodes have followed in
the `docker` runner mode, the nodes it adds started and those it removes decommissioned and gone, and then it is
`RUNNING` with its new size. Where no nodes follow, in the `immediate` mode or before a step has started a cluster's
nodes, which after a restart its next step starts, the resize ends as it starts. One whose nodes Docker would not bring
to its sizes stays `RESIZING` and is tried again every 30 seconds, as EMR goes on until "Your clusters will start or
finish resizing as soon as Amazon EC2 capacity becomes available"; the interval is Floci's own. A resize a restart left
unfinished, or asked just before it, is taken up again. A group resized again before its nodes have followed resizes on
until they have followed the last resize, and one resizing stays so as its cluster goes from waiting to running steps
and back. Floci
waits for every node of the cluster still being decommissioned when a resize has reached them, so one resized while
another group's nodes are decommissioned ends its resize once those have gone too. The instances
`EC2InstanceIdsToTerminate` or a `ShrinkPolicy` ends leave at once, as above, without a resize of their own.

With a managed scaling policy, Floci resizes a `RUNNING` or `WAITING` cluster's core and task nodes once a minute, as
the Management Guide's "Using managed scaling in Amazon EMR" has it: "If the cluster does not have any load, then Amazon
EMR cancels the addition of new instances from a previous evaluation and performs scale-down operations. If the cluster
has a heavy load, Amazon EMR cancels the removal of instances and performs scale-up operations." Scaling up, core nodes
are added until `MaximumCoreCapacityUnits` and the rest as task nodes, and On-Demand ones until
`MaximumOnDemandCapacityUnits` and the rest on Spot, both limits defaulting to `MaximumCapacityUnits`. Scaling down,
"managed scaling removes task nodes and then removes core nodes", never below `MinimumCapacityUnits`, and never below
the copies HDFS keeps for core nodes. A cluster outside its limits, as under a policy that lowers them, is brought
within them first, whatever its load; under a maximum below the copies HDFS keeps, the core nodes stay at those copies,
as EMR documents no error for such a policy. Managed scaling is available "with Amazon EMR versions 5.30.0 and higher
(except for Amazon EMR 6.0.0)", and from 6.14.0 in the eight Regions where auto-termination comes then; a policy on
another release is kept and resizes nothing. A cluster with Trino alone, which runs no YARN, is not resized, as "Amazon
EMR managed scaling only works with YARN applications".

What load is, and how much, is Floci's reading. In the `docker` mode, once a step has started a cluster's nodes, its
ResourceManager's cluster metrics say: an application pending or running is load, and containers waiting want as many
nodes as the memory they ask for fills at an active NodeManager's memory, less the nodes asked for that YARN does not
have yet, those past `yarn-max-worker-nodes` among them, which never start (see **Known limitations**), so the cluster
grows once by what the containers want rather than each minute up to its maximum. A cluster whose primary node does not
answer is not resized that minute. Otherwise, and in the `immediate` mode, a step running, or a notebook execution or
session that has not ended, is load that keeps the nodes, and nothing asks for more. A unit is a node for `Instances`,
and for `InstanceFleetUnits`, as a fleet's unit is a node in Floci (see **Known limitations**); for `VCPU` each node
counts its instance type's vCPUs, as for the capacity metrics, a fleet's node those of the fleet's first instance type,
which Floci gives its instances, and a cluster with a type whose vCPUs are not known is not resized. Nodes are added to
the first group or fleet the order allows and removed from the last. With a `MaximumOnDemandCapacityUnits` of 0, a
cluster of instance groups whose core group is of Spot Instances and with no task group of them gets one once nodes are
to be added that no group it has can take, as "To enable this scenario in a cluster composed of instance groups, the
core instance group must use the Spot purchasing option. If there is no Spot Instance in the task instance group, Amazon
EMR managed scaling creates a task group using Spot Instances when needed": the group is added as `AddInstanceGroups`
adds one, with no name and its core group's instance type, which the guide does not give. The `ScalingStrategy` and
`UtilizationPerformanceIndex` change nothing, as the guide gives no formula for them. The cluster's capacity and usage
metrics are published each minute (see [CloudWatch metrics](#cloudwatch-metrics)).

An instance group's automatic scaling policy, given to `RunJobFlow` or `AddInstanceGroups` or put with
`PutAutoScalingPolicy`, is attached just after the call returns, in the cluster's account, as the EMR service role's
policy, quoted in the Management Guide, has EMR attach it, through Application Auto Scaling and CloudWatch alarms named
`*_EMR_Auto_Scaling`. The group
is a scalable target, `instancegroup/<cluster id>/<group id>` of `elasticmapreduce:instancegroup:InstanceCount`, between
the policy's `MinCapacity` and `MaxCapacity` and with the cluster's `AutoScalingRole`. Each rule is a `StepScaling`
policy of the rule's name with one step on the side its `ComparisonOperator` breaches, and an alarm on the rule's metric
invokes it, named `<cluster id>-<group id>-<rule name>_EMR_Auto_Scaling`, the part before the suffix being Floci's
reading. A metric that breaches a rule's threshold, such as one of the cluster's
[CloudWatch metrics](#cloudwatch-metrics), then resizes the group as `ModifyInstanceGroups` does (see the control loop
in [Application Auto Scaling](applicationautoscaling.md)). What a rule leaves out is the API Reference's default: the
`AWS/ElasticMapReduce` namespace, `AVERAGE`, one evaluation period, `CHANGE_IN_CAPACITY` and a `CoolDown` of 0. A
dimension value of `${emr.clusterId}` or `${emr.clusterID}`, as the guide's examples write it, reads back as the
cluster's id. Removing the policy, putting another in its place, and the cluster's end take down what it attached. A
rule needs its `ScalingAdjustment`, `ComparisonOperator`, `MetricName`, `Period` and `Threshold`, each enum one of its
values, periods of a second or more, a `CoolDown` of none or more, and "The Rule name, which must be unique within the
policy", of at most 205 characters so its alarm's name stays within CloudWatch's 255, or the call fails with
`InvalidRequestException`. A policy that cannot be attached whole leaves nothing attached.
A cluster created without an `AutoScalingRole` takes no policy, as the guide says such a cluster "must" name one:
`PutAutoScalingPolicy` answers `ValidationException` "Auto Scaling Role should be specified for the cluster", AWS's
answer on every instance group, the primary one included, before the policy itself is checked. `RunJobFlow` and
`AddInstanceGroups` with a policy answer the same, in the same order, which is Floci's reading, as no source gives
theirs. A role of only blanks is no role.
A rule's `CoolDown` is "the amount of time that must elapse between a scaling activity started by a rule and the start
of the next scaling activity, regardless of the rule that triggers it", which the API Reference counts "after a scaling
activity completes": once a rule has resized a group, none of the group's rules resizes it again while that resize is
under way, or until the rule's `CoolDown` has passed since it ended. A resize asked with `ModifyInstanceGroups` neither
waits for it nor starts one; one asked before a rule's resize ends takes it over, so that rule's `CoolDown` never starts
(Floci's reading).

An `AutoTerminationPolicy`, given to `RunJobFlow` or put with `PutAutoTerminationPolicy`, ends a cluster once it has
been idle for its `IdleTimeout`, or for an hour where the policy gives none ("Idle timeout defaults to 60 minutes (one
hour) when you don't specify an amount"), as the Management Guide says: "When a cluster's idle time equals the
IdleTimeout value in your auto-termination policy, Amazon EMR terminates the cluster". The cluster is `TERMINATING`,
then `TERMINATED` with `USER_REQUEST` and "The cluster was idle for its auto-termination policy's idle timeout.". No
source gives AWS's reason, so the code is the model's for a termination that was asked for, as the policy asks for it
ahead of time, and the wording is Floci's. Termination protection does not keep the cluster up, Floci's reading: the
guide says of termination after the steps that "Amazon EMR ignores the termination protection", and its console turns
both on for a high-availability cluster.

A cluster is idle while it is `WAITING` with no notebook execution running on it and no session that has not ended,
Floci's reading of the guide's "There are no active YARN applications", "There are no active EMR notebook or EMR Studio
connections" and "There are no pending steps": a session's Spark Connect server is an application on the cluster, so an
idle session keeps it up until its own idle timeout ends it. Queries to Presto, Trino, HBase or Phoenix do not, as
"Auto-termination is not supported when you use non-YARN based applications such as Presto, Trino, or HBase". Its idle
time counts from the latest of when it was ready, when its last step, notebook execution or session ended, and when its
policy was last put, as the guide's metrics are emitted "when you enable auto-termination": a `PutAutoTerminationPolicy`
that replaces a policy starts the count again, and after `RemoveAutoTerminationPolicy` the cluster stays up. A cluster
whose release has no auto-termination keeps its policy, which never ends it: auto-termination is "available with Amazon
EMR 5.30.0 and 6.1.0 and higher", and in `ap-east-2`, `ap-southeast-4`, `ap-southeast-5`, `ap-southeast-6`,
`ap-southeast-7`, `ca-west-1`, `eu-south-2` and `mx-central-1` "with Amazon EMR 6.14.0 and higher". AWS's answer to a
policy on an earlier release is not documented. An `IdleTimeout` outside 60 to 604800 seconds is refused with
`ValidationException`, "Auto-termination policy IdleTimeout must be within a minimum of 60 seconds, and a maximum of
604800 seconds.", one that is not a whole number with `SerializationException`, as every member of the wrong JSON type
is, and an unknown cluster with `ValidationException` "Cluster id 'j-ZZZZZZZZZZZZZ' is not valid.", by all three policy
operations, as AWS answers them.

In the `docker` runner mode Floci also looks at the cluster's primary node once a minute while the cluster waits with a
policy, as the guide's auto-termination metrics are emitted "at a one-minute granularity". On every release with
auto-termination, a YARN application pending or running there keeps the cluster busy, such as one a step left running
(`spark.yarn.submit.waitAppCompletion=false`). From 5.34.0 and 6.4.0, whose criteria add "HDFS utilization is below
10%" and "There are no on-cluster application user interfaces in use", so does its HDFS being 10% full or more, by the
NameNode's used and total capacity, and a request through an on-cluster application UI link since the look before.
From 6.4.0, so does a touch of `/emr/metricscollector/isbusy` since the look before, by the node's own clock: "When you
use a cluster to run shell scripts or non-YARN applications, you can periodically touch or update isbusy to tell Amazon
EMR that the cluster is not idle". That folder is on a volume the cluster's steps mount there too, as a step on EMR runs
on the primary node. How recent a touch or a request must be is not documented: since the look before is Floci's
reading, and the first look counts the minute before it. What a look finds keeps the cluster busy until the next one,
and the end of its idle timeout waits for a look at it then, so the cluster ends only once a look has found it idle,
whatever reads it in between. A primary node that is not running has nothing on it keeping the cluster busy; one whose
daemons do not answer, or that Docker cannot tell the state of, keeps it up, and is looked at again a minute on.

A cluster that is `TERMINATING`, `TERMINATED` or `TERMINATED_WITH_ERRORS` also refuses `ModifyCluster`,
the four `Set*` setters, and `Put` and `Remove` of its managed scaling, auto-termination and automatic
scaling policies, with the same "shutting down" message: `ModifyCluster` as `InvalidRequestException`
with `ErrorCode` `INVALID_JOB_SHUT_DOWN`, since its model declares that exception, and the others as
`ValidationException`, since theirs declare none. `GetManagedScalingPolicy` gives such a cluster that
`ValidationException` in place of its policy, as AWS was recorded doing, and Terraform's provider expects the
same answer from `RemoveManagedScalingPolicy`. For the other operations, which AWS documents for running
clusters, no answer for an ended one is recorded, so theirs is Floci's reading, taken from the operations
whose answer is. A `Set*` request naming such a cluster changes none of the clusters it names. `AddTags` and
`RemoveTags` refuse a `TERMINATED` or `TERMINATED_WITH_ERRORS` cluster, as the Management Guide says "you
cannot add, edit, or remove tags from a terminated cluster", with `InvalidRequestException` "Tags cannot
be modified on terminated clusters." The guide names no error: the message is the one a tagging tool
matches from AWS, and the code is Floci's reading.

`TerminateJobFlows`, the four `Set*` cluster setters and `CancelSteps` refuse a request without a
member their model requires (`JobFlowIds` and the setting, or `StepIds`) with `ValidationException`
"1 validation error detected: Value null at 'jobFlowIds' failed to satisfy constraint: Member must
not be null", AWS's framework wording, as `RunJobFlow` does for `Name`. They used to read a missing
list as empty and a missing setting as its default, and answer success. An empty `JobFlowIds` is
still accepted.

A state machine drives clusters and steps through the `elasticmapreduce:` integrations, `.sync`
included; see [Step Functions: Amazon EMR tasks](step-functions.md#amazon-emr-tasks).

## Sessions

A session is "a managed connection between your local PySpark client and a Spark Connect Server running on your Amazon
EMR cluster" (Management Guide, "Interactive sessions"). With `runner-mode` set to `docker`, Floci runs that server on
the session's cluster, and a client reaches it through Floci (see [Running a session's Spark Connect
server](#running-a-sessions-spark-connect-server)). With the default `immediate` mode, Floci keeps a session and its
lifecycle on its cluster but runs no server for it.

* **Starting**: `StartSession` needs a cluster created with `SessionEnabled` (which `DescribeCluster` reports), on
  "release emr-spark-8.0.0 or later", with "The Spark application installed on the cluster", that is `RUNNING` or
  `WAITING`. A cluster with more than one primary node is refused, as "High Availability (HA) clusters with multiple
  primary nodes are not supported for Spark Connect sessions", and so is a session past a cluster's 1000 that have not
  ended ("Amazon EMR enforces a limit of 1000 concurrent active sessions per cluster"). A request without a `Name` is
  refused, as "The `--name` parameter is required and must be a non-empty value", and so is a
  `SessionIdleTimeoutInMinutes` outside 1 to 1440, as the idle timeout has "a maximum of 24 hours". Each of these
  refusals is `InvalidRequestException`, the one error the model declares, in Floci's own wording, as AWS's is not
  recorded. A member of the wrong JSON type, such as `EngineConfigurations` that is not a list of configurations,
  `Properties` that are not strings, a `MonitoringConfiguration` member that is not a structure, or a `ClusterId`
  that is not a string, is refused with `SerializationException`, and the model's length and pattern constraints with
  `ValidationException`. A retry with the same `ClientRequestToken` that asks for the same session answers as the
  first call did, a member left out, empty or at its default counting as the same; the token reused for a different
  session is refused with `InvalidRequestException`.
* **States**: `StartSession` answers `SUBMITTED`, as "When a session is first created, it enters the SUBMITTED state".
  In the `immediate` mode the session is `IDLE` from then on, with `StartedAt` and `IdleSince` its creation time; in
  the `docker` mode it goes through `STARTING` and `IDLE`, then `BUSY` and back (see below). It is `TERMINATED` once
  it has been idle for its `SessionIdleTimeoutInMinutes` (60 when not given: "The default timeout is 60 minutes"), when
  `TerminateSession` ends it, or when its cluster shuts down, its `StateChangeReason` saying which. Floci never reports
  `STARTED`.
* **TerminateSession** ends a session with no server at once as `TERMINATED`; one whose server runs is `TERMINATING`
  until its server has stopped, as "the session enters the TERMINATING state and then transitions to TERMINATED". A
  session that has already ended is refused with `InvalidRequestException`, in Floci's own wording.
* **GetSessionEndpoint** answers for a session that has not ended with Floci's own address as its endpoint, such as
  `http://localhost:4566`, and a fresh `AuthToken` that expires in an hour, as "Authentication tokens expire after 1
  hour". AWS's endpoint is an `https://` URL per session without a port; a Spark Connect URL holds no path, so Floci's
  is its address alone, port included, and the token names the session. No `Credentials` are given. A session that has
  ended, or is `TERMINATING`, is refused with `InvalidRequestException`, in Floci's own wording.
* **ServerUrl**: in the `docker` mode, once a session's server answers, `GetSession` and `ListSessions` give it Floci's
  own address in Spark Connect's form, such as `sc://localhost:4566`, as "The Spark Connect server URL for the
  session", which a client uses "with the Credentials returned by GetSessionEndpoint". A call there still needs
  `GetSessionEndpoint`'s token, which routes it to the session's server, so the server is reached no other way. AWS's
  form is not documented. An ended session has none.
* **ListSessions** returns the newest sessions first, as "Newer sessions are returned first", the later of two started
  in the same millisecond first too, filtered by `SessionStates`, at most `MaxResults` (1 to 100, 100 by default) to a
  page.
* A session's `EngineConfigurations`, `MonitoringConfiguration` and `Tags` are kept as given and reported by
  `GetSession`. In the `docker` mode the engine configurations' `spark-defaults` configure its server (below); the
  monitoring configuration configures nothing, and no session logs are written.

### Running a session's Spark Connect server

With `runner-mode` set to `docker`, each session runs a Spark Connect server on its cluster, as "Amazon EMR launches a
Spark Connect Server as a YARN application on your cluster": a container on the cluster, as a step's is, in the image
its steps run in, its HDFS and YARN started first where they are not running, the server's driver in that container
and its executors on the cluster's YARN. Its `spark-defaults` are the cluster's, then the session's
`EngineConfigurations`, which are "applied to the Spark Connect Server for that session only"; Floci sets
`spark.connect.grpc.binding.port` itself. It runs as the session's `ExecutionRoleArn`, else the cluster's instance
profile. The server's port is published on the Docker host's loopback interface only, and clients reach it through
Floci, as an EMR Serverless session's are (see EMR Serverless, "Running a session's Spark Connect server").

* **Connecting**: build the connection string from `GetSessionEndpoint`'s answer as AWS's guide does, but keep the
  endpoint's port: `sc://localhost:4566/;x-aws-proxy-auth=<AuthToken>;authorization=<SessionId>`, with
  `;use_ssl=true` only where Floci's TLS is on. The token names the session; the `authorization` parameter, which
  AWS's proxy reads, is dropped before the call reaches the server. The client's PySpark must match the release's
  Spark.
* **Tokens**: a call whose token Floci did not give, or which has expired, fails with gRPC's `UNAUTHENTICATED`; one
  to a session that is not `IDLE` or `BUSY`, or, in the `immediate` mode, to any session, with `UNAVAILABLE`, in
  Floci's own wording.
* **States**: a session is `SUBMITTED` until its container runs, `STARTING` until the server answers, then `IDLE`,
  with `StartedAt` and `IdleSince` set. No source says when a session is `BUSY`: Floci makes it `BUSY` while a call
  runs on its server, and `IDLE` again once none does, its idle timeout counting from then. A server that does not
  answer within 10 minutes, or stops on its own, fails its session, its `StateChangeReason` saying why; one Floci
  stopped running when it restarted fails too, and its container, if one is left, goes. The cluster's end ends its
  sessions and stops their servers.

## Studios

An EMR Studio is kept with the network and identities it names, each checked against Floci's own EC2 and IAM Identity
Center, but Floci serves no Studio: its `Url` is on Floci's own address (`/_aws/emr/studios/<studioId>`), where
nothing answers.

* **CreateStudio** refuses a request without one of the model's required members, or with an `AuthMode` or
  `IdcUserAssignment` it does not name, with `ValidationException`, and a member of the wrong JSON type with
  `SerializationException`. Then, each with `InvalidRequestException` in Floci's own wording, as AWS's is not recorded:
  more than 5 subnets ("A Studio can have a maximum of 5 subnets"), none, a VPC, subnet or security group Floci's EC2
  does not have, a subnet or security group outside the VPC ("The subnets must belong to the VPC specified by VpcId",
  each security group "must be in the same VPC"), an `SSO` Studio without a `UserRole` ("When you use IAM Identity
  Center authentication, you must specify a --user-role"), an `IAM` one with one ("Only specify a UserRole when you
  use IAM Identity Center authentication"), an `SSO` one with `IdpAuthUrl` or `IdpRelayStateParameterName`, which are
  for "when you use IAM authentication", and an `SSO` one when the account has no IAM Identity Center instance, or
  not the one `IdcInstanceArn` names. An `SSO` Studio's `TrustedIdentityPropagationEnabled` is `false` unless given,
  as "The default value is false". The Studio's id is `es-` and 25 letters and digits. A subnet named twice is kept
  once.
* **Tags**: `AddTags` and `RemoveTags` take a Studio's id as their `ResourceId`, which is "a cluster identifier or an
  Amazon EMR Studio ID", and IAM's `aws:ResourceTag` conditions read a Studio's tags.
* **UpdateStudio** changes what it is given. Its `SubnetIds` "can include new subnet IDs, but must also include all of
  the subnet IDs previously associated with the Studio", at most 5, in the Studio's VPC; anything else is refused.
* **DeleteStudio** removes the Studio and its session mappings. **ListStudios** lists the Region's Studios in the order
  they were made, 50 to a page, after a `Marker`, which resumes only the listing it came from: the same account and
  Region. No source gives AWS's order or page size.
* **Session mappings** are for an `SSO` Studio, as "Use CreateStudioSessionMapping to assign users to a Studio when you
  use IAM Identity Center authentication"; one on an `IAM` Studio is refused. A call names its user or group by
  "Either IdentityName or IdentityId ... but not both", and the identity must be in the identity store of the
  Studio's IAM Identity Center instance, a user by its `UserName` and a group by its `DisplayName`; a mapping reports
  both. A user or group mapped twice, or not mapped, is refused, each with `InvalidRequestException` in Floci's own
  wording. Getting, updating and removing a mapping finds it by the id or the name it was made with, so one whose
  user or group has since been deleted can still be removed. The `SessionPolicyArn` is kept as given. `ListStudioSessionMappings` lists a Studio's mappings, or every
  Studio's when it names none, filtered by `IdentityType`, in the order they were made, 50 to a page, after a `Marker`
  that resumes only the listing it came from: the same account, Region, Studio and `IdentityType`.

## Notebook executions

With `runner-mode` set to `docker`, a notebook execution runs its notebook on its cluster and writes it as run (see
[Running a notebook execution's notebook](#running-a-notebook-executions-notebook)). With the default `immediate`
mode, Floci keeps an execution and its lifecycle but runs no notebook and writes no output notebook.

* **StartNotebookExecution** refuses a request without `ExecutionEngine.Id` or `ServiceRole`, or with an
  `ExecutionEngine.Type` or `OutputNotebookFormat` the model does not name, with `ValidationException`, and a member of
  the wrong JSON type with `SerializationException`. The cluster must be `RUNNING` or `WAITING` and meet the EMR
  Notebooks cluster requirements: "Only clusters created using Amazon EMR release version 5.18.0 and later are
  supported", "The cluster must be launched with Hadoop, Spark, and Livy" and, "For Amazon EMR release versions
  5.32.0 and later, or 6.2.0 and later", Jupyter Enterprise Gateway too (the AWS runtime for Apache Spark's releases
  name no Hadoop among their applications). An account runs at most 100 executions that have not ended in a Region,
  as "A maximum of 100 concurrent executions are supported per AWS Region per account". A blank `ServiceRole` is
  refused too. Each of these refusals is
  `InvalidRequestException` in Floci's own wording. The editor, relative path, S3 locations and parameters are kept as
  given. The execution's id is `ex-` and 29 letters and digits, and its `ExecutionEngine.Type` is `EMR` unless given.
  IAM's `aws:ResourceTag` conditions read its tags.
* **States**: in the `immediate` mode an execution is `START_PENDING` as it starts, `RUNNING` from then on, and
  `FINISHED` once the cluster's `step-duration-seconds` has passed (at once by default), with AWS's "Execution is
  finished for cluster ...". It is `FAILED` if its cluster shuts down first, or once it has run 30 days, as "An
  execution is terminated if it runs for more than 30 days", in Floci's own wording. In the `docker` mode its run sets
  them (below).
* **StopNotebookExecution** stops one that has not ended, `STOPPED` with AWS's "Execution is stopped for cluster ...":
  at once with no notebook running, else `STOPPING` ("Execution is being stopped for cluster ...") until its run has
  stopped. One that has ended is refused with `InvalidRequestException`, in Floci's own wording.
* **ListNotebookExecutions** lists the Region's executions that started from `From` (by default 30 days ago) to
  `To` (by default now), filtered by `EditorId`, `Status` and `ExecutionEngineId`, newest first, at most 50 to a page
  ("Returns a maximum of 50 notebook executions") after a `Marker`, which resumes only the listing it came from: the
  same account, Region and filters.

### Running a notebook execution's notebook

With `runner-mode` set to `docker`, an execution runs its notebook on its cluster as a step's command runs: a
`spark-submit` there, a YARN application with the cluster's Spark settings, as the execution's `ExecutionRoleArn`,
else the cluster's instance profile, with its `EnvironmentVariables`. No source names the kernel AWS runs a notebook
with, so Floci runs it with a program of its own, needing only Python and PySpark, which every release's image has,
not Jupyter:

* **The notebook** is the execution's `NotebookS3Location`, read through the cluster's S3A. AWS finds an EMR
  Notebook named by `EditorId` and `RelativePath` under the notebook's own S3 location, which Floci keeps none of, so
  such an execution fails at once, in Floci's own wording.
* **Its cells**: the code cells run in turn in one Python namespace that holds `spark` and `sc`, each keeping what it
  printed, the value of its last expression, and any error, every output an earlier run left cleared first. Of
  sparkmagic's cell commands, a `%%sql` cell runs its body with `spark.sql`, showing the result's first 20 rows, and a
  `%%local` or `%%spark` one runs its body as Python; any other (`%%configure`, `%%info`, ...) is not run. A `%` or
  `!` line of IPython's or sparkmagic's commands is not run either, where the cell is not Python as it stands.
  `NotebookParams`, "Input parameters in JSON format", go in as papermill puts them, in a cell tagged
  `injected-parameters` after the one tagged `parameters`, else first, as "You can pass different parameter values to
  a notebook with a parameterized notebook cell", in place of any such cell an earlier run left; each parameter's name
  must be a Python variable's, or the run fails before any cell. An environment variable `KERNEL_EXTRA_SPARK_OPTS`, as
  AWS's example passes, goes to `spark-submit` as its options.
* **The notebook as run**: no source gives where AWS writes it, so Floci writes it under the
  `OutputNotebookS3Location` prefix, else beside the notebook, in a folder named for the execution, as `<name>.ipynb`
  and `<name>.html`, and reports the one `OutputNotebookFormat` names, the HTML one, else the notebook, as the
  execution's `OutputNotebookURI`.
* **States**: `START_PENDING` until its container runs, then `RUNNING`; `FINISHED` once every cell has run; `FAILED`
  at the first cell that raises (the notebook as run, written all the same, holds its error), where the run fails
  otherwise (its reason giving the run's exit code, the notebook as run perhaps not written), where it could not
  start, where its cluster shuts down, which stops the run, or after 30 days, in Floci's own wording. One Floci stopped
  running when it restarted fails too.

## Application UIs

In the `immediate` mode, and for an interface the cluster does not run, a presigned URL opens a page Floci serves at
`/_aws/emr/app-ui` on its own address (`base-url`, or `hostname`), with the cluster as `DescribeCluster` gives it and
the interface asked for. The link is signed with a key Floci makes as it starts and lasts an hour, as no source gives
AWS's; one changed, past its hour or given before Floci restarted opens a `403` page, and one whose cluster has gone a
`404`.

In the `docker` mode, an on-cluster UI that runs on the cluster's primary node opens for real: the `ResourceManager`
("YARN ResourceManager | http://master-public-dns-name:8088/"), an `ApplicationMaster` through the ResourceManager's web
proxy, and the `JobHistoryServer`, on a cluster whose primary node runs YARN (see **YARN**), and on one with Spark its
`SparkHistoryServer` ("Spark HistoryServer | http://master-public-dns-name:18080/"). A step's Spark on the cluster's
YARN keeps its event logs where "By default, Amazon EMR stores event logs", "the /var/log/spark/apps directory of HDFS"
(`spark.eventLog.dir`, unless the cluster's `spark-defaults` give another, which the server then does not read), and
gives the server's address as `spark.yarn.historyServer.address`, so an ended application's tracking URL leads to its
page there; the server reads that folder only, whatever the cluster's `spark.history.*` settings say. On a cluster with
Hadoop, the `YarnTimelineService`, Hadoop's YARN timeline server on its own default port, 8188, with its store on the
primary node's volume, which the ResourceManager publishes its applications to and which, as no source gives how EMR's
Tez reaches it, a Hive step's Tez logs its DAGs to through its REST interface; and on one with Tez too, where its image
has Tez (a cluster with Hive, or Floci's Pig), the `TezUI` ("Tez | http://master-public-dns-name:8080/tez-ui"), Tez's
own page, whose configuration names the timeline server and the ResourceManager, both of which answer its requests from
its own host. Each opens on a host of its own, as AWS's application UIs are on hosts of their own under
"emrappui-prod.us-east-1.amazonaws.com", which "are registered in the Public Suffix List":
`http://<secret>-<port>.emrappui.<Floci's host and port>/`, the secret 26 random letters and digits that only this link
holds, so the host itself is the link's authority, as the interface takes no AWS credentials. Floci's host must resolve
its subdomains: `localhost` and `localhost.floci.io` do, and Floci's TLS certificate names `*.emrappui.localhost` and
`*.emrappui.localhost.floci.io`. Requests to the host go on to that port of the primary node, which Floci reaches at a
port Docker publishes on the host's loopback interface alone, or, Floci in a container, on the cluster's network, which
its container joins; the node's daemons write their links to one another by the node's name, and Floci makes each such
link, in the text it sends, a link to that interface's own host under the same secret, so the ResourceManager's links to
a job's history and to its containers' logs on the NodeManager of a primary node that works open too. A NodeManager on a
core or task node, which Floci does not reach, keeps its links as written. On a cluster whose YARN serves its web
interfaces over TLS, from `emr-7.3.0` with a security configuration's `PEM` certificates (see [Cluster
lifecycle](#cluster-lifecycle)), Floci reaches them over HTTPS on the ports the guide lists for TLS, the JobHistory
server on 19890, and makes their `https` links links to their hosts too. The link lasts an hour, as the page's does,
after which its host answers with a `403` page; once its cluster has ended, its host answers with a `404` one. A
request's body goes on to the interface as it arrives, and an interface that sends nothing for a minute has the request
given up with a `502` page.

* **CreatePersistentAppUI** takes an EMR cluster's ARN of the account in the Region as its `TargetResourceArn`; Floci
  keeps none for an EMR on EKS virtual cluster. The persistent Spark History Server is there "Starting with Amazon
  EMR version 5.25.0", and the "Tez UI and YARN timeline server persistent application interfaces are available
  starting with Amazon EMR version 5.30.1": the UI's `PersistentAppUITypeList` names `SHS` for a cluster with Spark,
  and, from 5.30.1, `TEZ` for one with Tez and `YTS` for one with Hadoop; a `ProfilerType` makes the one it names
  (`TEZUI` the Tez UI) the UI's only type, and one the cluster has not is refused. A cluster with none of them, an earlier
  release, a cluster with more than one primary node ("not available for EMR clusters with multiple master nodes"),
  and a UI past the account's 200 active ones ("the default limit for active application UIs is 200": a UI whose
  cluster has gone, or ended more than 30 days ago, as "The logs are available for 30 days after the application
  ends", no longer counts) are refused, each with
  `InvalidRequestException` in Floci's own wording. `RuntimeRoleEnabledCluster` is whether the cluster's security
  configuration sets `AuthorizationConfiguration.IAMConfiguration.EnableApplicationScopedIAMRole`. The UI's id is
  `p-` and 13 letters and digits, its `PersistentAppUIStatus` `ACTIVE` and its `AuthorId` the account, none of which
  any source gives. A tag without its `Key`, "the minimum required information for a valid tag", is refused, as it is
  for sessions, Studios and notebook executions.
* **GetPersistentAppUIPresignedURL** gives a URL to one of the UI's types, its first by default; a type it has not is
  refused. In the `docker` mode it opens the interface for real, `SHS` the Spark History Server, `YTS` the YARN
  timeline server and `TEZ` the Tez UI, on a host of its own as an on-cluster UI does: while the cluster runs, its
  primary node's; once it has ended, as "You can access application history and relevant log files for active and
  terminated clusters", its kept history's, for the 30 days for which "The logs are available ... after the
  application ends". Floci keeps it in a volume of the primary node's of its own, which holds the timeline server's
  store (its entities kept 30 days rather than Hadoop's default 7) and, copied out of the cluster's HDFS as the cluster's
  storage goes, its Spark applications' event logs, and as a reset or a shutdown removes a node still running; the
  cluster's other storage goes as before, though a copy that fails keeps it, the event logs in it, for a later try or
  a restart to remove. The URL is not `PresignedURLReady` while the cluster is ending or its storage
  is going. Then a container of the image the cluster ran serves it, on a network of its own that no step's container
  is on, started by the first link, the URL not `PresignedURLReady` until it answers, and stopped once no link to it is
  valid, a later link starting it again. The kept history goes once its 30 days have passed, whether or not a link
  asked for it. A restart keeps the histories of the clusters that ended within 30 days, and a reset removes every
  one. Elsewhere the URL opens Floci's page, ready at once. **GetOnClusterAppUIPresignedURL** gives one to an on-cluster UI,
  the `ResourceManager` by default, while the cluster is `RUNNING` or `WAITING`, and none for a `DryRun`. With an
  `ApplicationId`, the ResourceManager's link lands on the application's page, an application master's on its UI
  through the web proxy, the JobHistory server's on the job of that id (`job_` in place of `application_`), the Spark
  History Server's, the timeline server's and the Tez UI's on the application's; without one, on the cluster's
  applications, its running ones, its jobs, its Spark applications, its application history and its DAGs. A link Floci opens for real is
  `PresignedURLReady` once the primary node is: until then, as on a cluster no step has run on yet, the node starts as
  a step's would ("Used to determine if the presigned URL is ready"), and its host answers with a `503` page meanwhile.
  Any other is ready at once.
* **GetClusterSessionCredentials** gives "temporary, HTTP basic credentials that are associated with a given runtime
  IAM role and used by a cluster with fine-grained access control activated": a random username and password that
  expire in an hour, as no source gives AWS's lifetime, for a `RUNNING` or `WAITING` cluster on `emr-6.11.0` or later
  (from which a Workspace attaches to a cluster with a runtime role) whose security configuration sets
  `EnableApplicationScopedIAMRole` as the cluster was created (deleting or reusing the configuration's name later
  changes nothing, for this and for `RuntimeRoleEnabledCluster`). A request without an `ExecutionRoleArn`, which the
  model leaves optional, is refused too, as the credentials are "associated with a given runtime IAM role". Anything
  else is refused with `InvalidRequestException`, in Floci's own wording. Floci runs no endpoint that checks them, and
  keeps none.

## Running steps

With `runner-mode` set to `docker` (`FLOCI_SERVICES_EMR_RUNNER_MODE=docker`), a step runs. Floci starts
one container per step from the cluster's release image, the one EMR Serverless's `docker` mode uses
(`public.ecr.aws/emr-serverless/spark/<release>`), and runs the step in it: a Spark step's
`spark-submit` on the YARN its primary node runs (see **YARN**), or in local mode where it runs none, the container
holding the driver and its executors, or a command or a script. The cluster itself goes through its lifecycle as in the
`immediate` mode, but for its bootstrap actions and its primary node (see **Storage**).

* **Which steps run**: a `command-runner.jar` step whose first argument is `spark-submit`, the way the
  Management Guide writes Spark steps, runs the arguments after it, with its `--master` and `--deploy-mode` as
  given where the cluster runs YARN (see **YARN**) and without them where it does not. A custom JAR step runs its `MainClass`, or else the one its manifest names, through
  `spark-submit`, with the JAR and the step's `Args`; a MapReduce job it starts, such as the Management
  Guide's `wordcount` of Hadoop's examples JAR, runs on the cluster's YARN, or in local mode where it runs none (see
  **Hadoop streaming and MapReduce**).
  A `Jar` of `/usr/lib/hadoop-mapreduce/hadoop-streaming.jar`, where EMR has it, runs the image's
  `/usr/lib/hadoop/hadoop-streaming.jar`. Any other `command-runner.jar` step runs its
  command, its first argument, with the rest, and a `script-runner.jar` step (by name, or by its
  `s3://<region>.elasticmapreduce/libs/script-runner/script-runner.jar` URI) its script, as the Release
  Guide's "Run commands and scripts on an Amazon EMR cluster" describes them. An `s3-dist-cp` step runs
  Floci's own S3DistCp (see **S3DistCp**), and `hadoop-streaming` and `hadoop-lzo` steps the image's
  Hadoop (see **Hadoop streaming and MapReduce**). On a cluster whose `Applications` name Hive, or HCatalog, with
  which EMR installs Hive's client too, a Hive step runs Hive (see **Hive steps**); on one with neither, `hive-script`
  runs in the release's image, and says what EMR's does without Hive, "Hive isn't installed.", and the step fails. An
  `emr-spark-*` release includes neither ("This release includes the following applications: AmazonCloudWatchAgent,
  Delta, Hudi, Iceberg, JupyterEnterpriseGateway, Livy, and Spark."), so a cluster of one has neither, whatever its
  `Applications` name: no image with Hive, no metastore service. A Pig step runs only where Floci adds Pig (see
  **Pig steps**); on a cluster that does not install it, EMR's `pig-script`, which the image has, says "Pig isn't
  installed.", and the step fails.
* **Commands and scripts**: they run as the image's `hadoop` user in `/home/hadoop`, with `bash`, Python
  3, Java, `curl` and the AWS CLI, which reaches Floci through `AWS_ENDPOINT_URL`. A command, a Hive step's shell
  commands too, finds Floci's `aws` first on its `PATH`, which runs the next one: an AWS CLI older than 1.29.0 or
  2.13.0, the first to "Configure the endpoint URL ... via an environment variable", gets that URL as its
  `--endpoint-url`, ahead of the command's own, which wins, as the `emr-6.x` images' 1.18 does; a newer one, as the
  `emr-7.x` images' 2.38, runs as it is, so a service's own endpoint still wins there. A
  `script-runner.jar` step's script is fetched from S3 with the AWS CLI and the step's credentials, then
  run with the step's other arguments; a path not in S3 is run as it is, a bare name from `/home/hadoop`
  when a file there has it, one a former step left there included. A step can run `sudo`, as the Release Guide's
  "Using HBase snapshots" step does with `command-runner.jar` and `sudo -u hbase`, and the Management Guide's
  Kerberos users step with a `script-runner.jar` script running `sudo kadmin.local`. The image has no `sudo`, so a
  step finds Floci's first on its `PATH`, a Hive step's shell commands (Hive's `!`) too, the bootstrap actions' one: it
  drops its options, with their values, and runs its command as it is, as the step's `hadoop` user. So
  `sudo -u hadoop spark-submit ...` runs as on EMR, and a command that needs root fails, as it would for `hadoop`. `hadoop fs` and `hdfs dfs` reach the
  cluster's HDFS (see **Storage**) and Floci's S3. A `spark-submit` they start runs on the cluster's YARN, or in local
  mode where it runs none, on Floci's S3 with the
  cluster's `spark-defaults`, `core-site`, `spark-hive-site` and `spark-log4j2`, which Floci puts in a Spark
  configuration of its own, a copy of the folder a `spark-env` export of `SPARK_CONF_DIR` names, else of the
  image's, ahead of the image's EMR Serverless master; where the cluster runs no YARN, its own `--master yarn` or
  `--deploy-mode cluster` fails.
* **Storage**: a cluster's primary node keeps its disks while the cluster lives, and so does Floci: each step's
  container mounts the cluster's two Docker volumes, one at `/home/hadoop` and one at `/mnt`, so what a step leaves
  there is there for the steps after it, and for steps running at the same time. What the bootstrap actions left in
  `/home/hadoop` or `/mnt` comes with the image the steps run in, and Docker copies it into the volumes when the
  first step starts. Every cluster runs HDFS but one with Trino alone from `emr-7.14.0` on (see **Trino**), "best used
  for caching the results produced by intermediate job-flow steps", as the Management Guide puts it: a NameNode and a DataNode on its primary node, which Floci runs in a
  container of their own, `emr-<cluster-id>-hdfs`, from the image the cluster's steps run in where it runs YARN (see
  **YARN**), else from the release's EMR Serverless Hive image, which has HDFS
  where the release's image has only its client (`hive-image-template` names another), or, for an `emr-spark-*`
  release, which has no Hive image, from `emr-7.5.0`'s, with their data in a third volume and permissions off. Where
  the cluster was created with core nodes the DataNodes are theirs instead (see **YARN**), and HDFS keeps what EMR's does, one copy
  of a block below four core nodes, two below ten and three otherwise, or what the `hdfs-site` classification's
  `dfs.replication` says, which is the one property of that classification Floci applies. On a cluster with Hive or HCatalog (see **Which steps run**), or Floci's Trino (see **Trino**), the same container runs Hive's
  metastore service, which EMR's HCatalog server is, on port 9083, its Derby database in that volume and its warehouse
  in the HDFS; it reaches the S3 locations of tables through Floci's S3 as the role of the cluster's EC2 instance
  profile, as the bootstrap actions do, with a session that goes with the container. It gets the cluster's `core-site`
  and `hive-site` after its own
  settings, as EMR's primary node does, so a `hive-site` setting of `hive.metastore.warehouse.dir`, say, holds for the
  service as for the Hive steps. A primary node with the service that an earlier Floci left running starts again, on
  the data its volume keeps, as its session went with that Floci. The container is on a Docker network of the cluster's own, also
  `emr-<cluster-id>-hdfs`, which the cluster's steps join besides their own, where the cluster's nodes and steps reach
  it by the primary node's name; each cluster whose HDFS runs takes one network from the Docker daemon's address pools.
  Each of the cluster's nodes, this one and its core and task nodes (see **YARN**), is on the steps' network too, the
  one Floci's other containers are on, from before it starts, with Floci's DNS, as a cluster's nodes reach what is in
  their VPC: a cluster-mode driver or an executor reaches an MSK cluster's brokers or an RDS instance by the endpoints
  Floci gives, and a virtual-hosted bucket name under Floci's host name, as Iceberg's `S3FileIO` uses by default,
  resolves to Floci. The nodes' HDFS, YARN, HBase and ZooKeeper listen on their address on the cluster's network
  alone, so a container on the steps' network, another cluster's included, reaches none. Hive 3's metastore has no
  setting for the address it listens on, so on a cluster with Hive or HCatalog the primary node, which runs it, stays
  on the cluster's network alone, and the executors YARN runs there, on such a cluster with no core node, and the
  servers of its Livy, Zeppelin and Oozie, which share its network, reach Floci at its address on the cluster's network.
  Where Docker does not say the subnet of the cluster's network, its nodes stay on it alone. A node an earlier Floci
  started on the cluster's network alone starts again, on its data. So does a node found running that runs other
  daemons, or other settings of theirs, than its cluster now asks for, as one another version of Floci started, or one
  from before a setting of Floci's turned on a history server, the Tez UI or HBase; a resize keeps a node. When Floci
  runs in a container, that container joins the network of each cluster
  with Hive too, as `floci`, which is how the metastore reaches Floci's S3, and leaves it when the HDFS container
  goes. The cluster's first step starts it, and waits for it: a step whose cluster's HDFS is not ready within two
  minutes fails ("The step could not start: The HDFS of EMR cluster ... did not start within 120 seconds"). If its
  NameNode, DataNode or metastore exits, its container ends with it, and the cluster's next step starts it again on
  its data. Their warnings and errors are the container's output, which `docker logs` shows. With `docker-network`
  set to `host`, steps reach it on the host's loopback, and its daemons listen there only, as anyone reaching them
  could change its files, on the host's own ports (8020, 9870, 9866, 9864, 9867), so only one cluster's HDFS runs at
  a time. With `container:<id>`, its container joins that namespace as the steps do, and listens on its loopback in
  the same way; the primary node's name goes in the hosts file that namespace's containers share, `<id>`'s own
  included. In both, the metastore service does not run: Hive 3's has no setting for the address it listens on, so
  it would take 9083 on every interface of the namespace, the host's own for `host`, and Hive steps keep a metastore
  of their own (see **Hive steps**). With `none`, steps have no network, so the cluster runs no HDFS, and its steps
  run as without one. Steps reach
  it by the primary node's `PrivateDnsName`, as `ListInstances` gives it (`ip-10-0-0-1.ec2.internal`, say), on port
  8020: `hdfs://` paths without a host, and paths without a scheme ("hdfs:// (or no prefix)"), lead there through
  `fs.defaultFS`, a relative path under `/user/hadoop`, and the cluster's `spark-defaults` and `core-site` can set
  it otherwise. A command's `hadoop fs` gets the same, through a copy of the image's Hadoop configuration, or of the
  folder a `spark-env` export of `HADOOP_CONF_DIR` names, with the cluster's `core-site` after it, which wins; the
  image's `hdfs` command cannot run, so `hdfs dfs` runs as `hadoop fs`, and its other commands fail. A structured
  streaming query keeps its checkpoints through Spark's file system checkpoint manager, as its default one refuses
  an `hdfs://` path without a host. Where the cluster runs no YARN, in a command's Hadoop configuration, which a custom
  JAR's MapReduce in the driver reads too, the `hdfs` scheme is a view of that HDFS in which one folder, `/tmp/hadoop/mapred/staging`, is
  the container's own, for MapReduce in local mode (see **Hadoop streaming and MapReduce**); Spark and Hive keep
  HDFS's own client, so a Spark step can write a Hive table there. The HDFS container, its network and the volumes
  go once the cluster has ended and its last step is done ("HDFS is ephemeral storage that is reclaimed when you terminate a
  cluster"), on a state reset, and, for clusters that are gone or have ended, when the EMR service starts, unless
  `reconcile-containers-on-startup` is off. A shutdown of Floci removes the HDFS containers of the clusters that are
  still up, and their next step starts them again, on the data their volume keeps. `/tmp` is each container's own.
* **YARN**: on a Docker network of the cluster's own, the default, but for a cluster with Trino alone from
  `emr-7.14.0` on (see **Trino**), "the primary node runs the YARN ResourceManager service", as the Management Guide
  puts it, in the primary node's container, with a NodeManager beside it on a cluster
  created with no core node, which keeps it, and its DataNode, as core nodes are added, the blocks it holds staying in
  reach, and the cluster's Spark, MapReduce (see **Hadoop streaming and MapReduce**) and Hive's Tez (see **Hive steps**)
  run on them. Beside them runs the MapReduce JobHistory server EMR's primary node runs too (a release's `mapred-site`
  classification "Restarts Hadoop MapReduce-HistoryServer"), on Hadoop's own ports, 10020 and 19888 for its web
  pages, from the jobs' history in the cluster's HDFS, and, on a cluster with Spark, or with JupyterHub, which installs
  Spark (see **JupyterHub**), a Spark History Server on 18080,
  from the Spark applications' event logs in `/var/log/spark/apps` of the cluster's HDFS, on one with Hadoop the YARN
  timeline server on 8188, and on one with Tez the Tez UI's page on 8080 (see [Application UIs](#application-uis)); the
  node is ready once each answers. A
  Spark step or custom JAR step submits to it, with `--master yarn` unless it names another master, and in the deploy
  mode it asks for, `client` when it names none, and so does a `spark-submit` a command or script starts. In client
  mode the driver stays in the step's container and its output in the step's logs, and the executors run in YARN's
  containers on the cluster's nodes; in cluster mode the driver runs on one of them too, its output in the application's
  container logs (see **Output**) and only the client's in the step's.
  A node needs Spark, Python and what the bootstrap actions installed, as an EMR cluster's nodes hold every
  application it installs, so each runs from the image the steps run in, the release's EMR Serverless image with the
  HDFS, MapReduce and YARN of its EMR Serverless Hive image, and Hive on a cluster with Hive, which Floci makes the
  first time one of the release's clusters needs it (see **Hive steps**), or, on a cluster with bootstrap actions, from
  the image its own bootstrap left on that image (see **Bootstrap actions**). An `emr-spark-*` release has no EMR
  Serverless Hive image, and `emr-7.5.0`'s HDFS and
  YARN do not run on its newer Hadoop, so its image holds the whole of `emr-7.5.0`'s Hadoop in `/opt`, which only the
  node's daemons run from (see **Known limitations**). EMR sizes a NodeManager, and the executors' memory and cores ("determined by the
  core and task instance types"), by the instance type; Floci's node shares the machine it runs on, so its NodeManager
  offers `yarn-node-memory-mb` and `yarn-node-vcores`, 4096 MB and 4 by default, and an executor is 1 GB and one core
  and a driver 2 GB and one core, which the cluster's `spark-defaults` and a step's own options replace. A container
  larger than the NodeManager offers is refused by YARN, and its step fails. Dynamic allocation is on, as it is on
  EMR, through Spark's shuffle tracking: the images have no external shuffle service. Executors reach Floci's S3 as the
  steps do, their node being on the steps' network (see **Storage**), or, where the steps have no network of Floci's,
  at Floci's address on the cluster's network, which Floci's container joins as for the metastore, over HTTP, which
  Floci serves beside HTTPS with TLS on, so no certificate is involved, with the step's AWS credentials, and find the
  driver at its container's name on the cluster's network.
  Each core and task node is a container of its own on that network, `emr-<cluster-id>-node-<group>-<n>`, with its data
  in a volume of its own: "Core nodes run the Data Node daemon", "a core node runs YARN NodeManager daemons, Hadoop
  MapReduce tasks, and Spark executors", and "Task nodes don't run the Data Node daemon". Its name on the network is the
  private DNS name `ListInstances` gives it, which YARN and HDFS know it by, an instance fleet's as an instance group's.
  How many there are follows the instance
  groups' counts or the instance fleets' target capacities, at most `yarn-max-worker-nodes`, 4 by default, core nodes
  first, as each costs 300 to 800 MB while idle; with 0 the cluster runs on its primary node alone. `ModifyInstanceGroups`,
  `AddInstanceGroups`, `ModifyInstanceFleet` and `AddInstanceFleet` reach the nodes of a cluster a step has started them
  on at once, and the first step of any other starts those asked for by then. A new node takes work as soon as it has
  registered, even from a step already running. One no longer wanted is decommissioned, as "both YARN NodeManager and
  HDFS DataNode daemons must be decommissioned", so the steps running on it finish and its blocks move to the nodes that
  stay, within EMR's default timeout of an hour, each node its own, and then it goes with its data; core nodes stop at the copies HDFS
  keeps, as "Amazon EMR will not allow clusters to scale core nodes below `dfs.replication`". A core node's NodeManager
  is decommissioned only once HDFS has moved its blocks, as a decommissioned NodeManager exits, which ends the node's
  container, its DataNode with it. A core node that has gone stays among HDFS's excluded nodes for a minute, until the
  NameNode, told to by Floci, has it dead 40 seconds after it stopped, so the copies of blocks it held never count
  again. A core node a resize brings back under its name in that minute takes no new blocks until it is over. A core
  node that stops before HDFS has moved its blocks starts again on its data, and one a shutdown of Floci cut off while
  it was being decommissioned starts again on its data with the cluster's next step, to be decommissioned then.
* **Hadoop streaming and MapReduce**: on a cluster that runs YARN (see **YARN**), a step's MapReduce runs there, its
  application master and tasks in YARN's containers on the cluster's nodes. A step's `hadoop` command, and so
  `hadoop-streaming`, a `hadoop jar` and `hdfs dfs`, run from the nodes' Hadoop (`/usr/lib`, or the one an `emr-spark-*`
  release keeps in `/opt`), with a `mapred-site.xml` that names YARN, the nodes' folders and the step's AWS environment,
  and an application master of 1 GB and tasks of 768 MB, which the cluster's `mapred-site` replaces, and that names the
  JobHistory server, which a client asks about a job once its application master has ended, for its counters and
  task reports as Pig does after each of its MapReduce jobs. A custom JAR step's MapReduce gets the same, and a Hive
  step's settings name the server too, for a query whose `hive.execution.engine` is `mr`. Where the cluster runs no YARN, a step's `hadoop` command runs MapReduce in local mode, in
  its own JVM: the image has MapReduce only in Spark's shaded Hadoop client, which
  Floci makes the
  command's MapReduce home (`HADOOP_MAPRED_HOME`, unless a `spark-env` export names one), so it is on the
  command's class path whatever `HADOOP_CLASSPATH` a command sets, and a copy of its `mapred-site.xml` sets
  `mapreduce.framework.name` to `local`. This has run on the `emr-7.5.0` and `emr-7.10.0` images; on another,
  whose Spark jars may be named otherwise, the step's standard error names each jar of the three the MapReduce
  home links that the image lacks, as a job that needs it fails later, on its class path. So a
  `command-runner.jar` step whose first argument is `hadoop-streaming`, which "Submits an Hadoop streaming
  program. In the console and some SDKs, this is a streaming step", as the Release Guide's tools table puts it
  (the AWS CLI's `Type=STREAMING` becomes one), runs the image's `hadoop-streaming.jar` with the step's other
  arguments: its mapper and reducer can come from Floci's S3 through `-files`, `-cacheFile` or
  `-cacheArchive`, and its `-input` and `-output` can be in Floci's S3 or the cluster's HDFS. A job stages its
  files in `/tmp/hadoop/mapred/staging`, a folder of the step's container, then looks for them at that path
  of the default file system, the cluster's HDFS, so there the `hdfs` scheme leads to that folder. A
  `hadoop-lzo` step runs the image's LZO indexer the same way, as does a `hadoop jar` a command or script
  runs. `s3://` and `s3a://` paths reach Floci's S3
  through S3A, with the AWS SDK Spark's own S3A finds, in place of the image's EMRFS, which is not pointed at
  Floci. The image's `log4j.properties` for Hadoop is empty, so Hadoop logs to the step's standard error, from
  `INFO` up, in the layout of the Management Guide's step log lines, and `stderr.gz` holds a failed job's
  reason ("ERROR org.apache.hadoop.streaming.StreamJob (main): Error Launching job : Output directory ...
  already exists"), which EMR writes to the step's `syslog`. A MapReduce job a custom JAR step's
  `spark-submit` starts runs in local mode the same way, in the driver's JVM, as `spark-submit` puts the
  copied Hadoop configuration (`HADOOP_CONF_DIR`) on its class path; with the image's, whose `mapred-site.xml`
  names YARN, the job would wait for it without end. The cluster's `mapred-site` properties, which "Change
  values in the MapReduce application's mapred-site.xml file", come before Floci's `mapreduce.framework.name`
  and staging folder, which win, so a job's own `-D mapreduce.framework.name=yarn` still fails, and
  `mapreduce.application.classpath`, which the Release Guide gives for a custom JAR's dependencies, changes
  nothing, as a job's tasks run in its own JVM. The cluster's `hadoop-log4j` properties, which "Change values
  in Hadoop's log4j.properties file", follow the `log4j.properties` lines, a later key winning, and its
  `hadoop-env` exports, which "Change values in the Hadoop environment for all Hadoop components", start the
  `hadoop-env.sh` the `hadoop` command reads, as given, with no shell expansion, as `spark-env`'s are, ahead
  of the image's own lines, which add to `HADOOP_CLASSPATH` rather than set it, so the Release Guide's
  `HADOOP_CLASSPATH` of `/path/to/my.jar` keeps the LZO codec the image's `core-site.xml` names; a name a
  shell cannot export is left out. A custom JAR step's `spark-submit` reads neither `hadoop-env.sh` nor
  Hadoop's `log4j.properties`, so those two do not reach it: a `hadoop-env` `HADOOP_CLASSPATH`, say, is not on
  its class path, and it logs as Spark does.
* **Hive steps**: an EMR cluster's nodes hold every application it installs, so a cluster whose `Applications` name
  Hive, or HCatalog, which installs Hive's client and metastore service, runs its bootstrap actions and all its steps
  in an image of the release's with Hive added: the release's EMR
  Serverless image with the Hive, Tez, HDFS, MapReduce and YARN of its EMR Serverless Hive image
  (`public.ecr.aws/emr-serverless/hive/<release>`, 2.7 GB unpacked, pulled to make it; `hive-image-template` names
  another). Floci makes it the first time one of the release's clusters needs it: a container of the release's
  image, never started, gets the Hive image's folders, and is committed, as a bootstrap's is, as
  `floci-aws-emr-release:<release>-<hash>`, 0.6 GB more than the release's image, and kept for the release's next
  cluster (`docker image rm` removes it); a newer pull of either image makes another, which replaces the ones made
  before from the same two image names for the same release and kind (with Hive or without): each is removed then,
  unless a container still uses it, or a step or a bootstrap given it has yet to end, which keeps it until the next
  newer one. Images of one kind are made one at a time, so one made of the older images never comes after the newer
  one. One made before Floci labelled images with their kind is left. A failure to make it, a Hive
  image that cannot be pulled say, fails the step that needed it ("The step could not start: ..."), or, for a
  bootstrap, ends the cluster with `INTERNAL_ERROR`. The two images ship different builds of one goodies JAR under
  one name, so Tez keeps the Hive image's, and Hive runs with the Hive image's Hadoop configuration, which puts Tez
  on its class path, while the cluster's other steps keep the release image's. Then a `command-runner.jar` step
  running `hive-script`, as the AWS CLI writes a `Type=Hive` step (`hive-script --run-hive-script --args` and the
  step's `Args`), or `hive` itself, runs Hive: `hive-script` runs `hive` with the arguments after `--args`, as the
  image's `hadoop` user in `/home/hadoop`, on the cluster's storage, its Tez on the cluster's YARN, or, where it runs
  none, in local mode in its JVM, as an [EMR Serverless Hive job run](emr-serverless.md#running-hive-job-runs)'s does.
  The images hold EMR Serverless's build of Tez, whose `tez-site.xml` names its own plugins, so on YARN Hive runs the
  stock classes from the same jars, with an application master of 1 GB and tasks of 768 MB and one virtual core, and
  Tez's own DAG recovery folder, in the application's staging folder, rather than the image's folder on the
  application master's host, which EMR Serverless gives each one to itself and two on one node would share. Its
  containers read the node's Hadoop configuration too (`tez.classpath.add-hadoop-conf`), as the image's `tez-site.xml`
  has Tez take the cluster's Hadoop libraries, whose class path starts with it, so its application master trusts a
  security configuration's certificates as the node does. Its YARN clients get the cluster's ResourceManager addresses
  and YARN HTTP policy, as a Spark step's `yarn-site.xml` has them, which the application master runs on too, so it
  logs its DAGs to the timeline server over HTTPS where that serves HTTPS alone. From `emr-6.11.0`, which "Enabled Tez
  Shuffle Handler by default for Hive on Tez jobs", its Tez shuffles through Tez's own handler, which the NodeManagers
  of a cluster with Hive run beside MapReduce's as the `tez_shuffle` auxiliary service, on port 13563, over HTTP; Pig's
  Tez keeps MapReduce's. It gets the cluster's `core-site`, `tez-site` and `hive-site` properties, each a `--hiveconf`,
  then the step's own arguments, so a `--hiveconf` of the step's wins over a classification's, as it does over
  `hive-site.xml`; the cluster's `hive-env` exports are its
  environment. Floci's settings come before them all, and any of them replaces one: S3A on Floci's S3 for `s3://`,
  where Tez runs, the cluster's HDFS, and its metastore. "By default, Hive records metastore information in a
  MySQL database on the primary node's file system", which Floci keeps in a Derby database of the metastore service
  its primary node runs (see **Storage**), so a table one Hive step makes is there for the next, until the cluster
  ends, and any number of Hive steps use it at once. The `hive-site` setting of
  `hive.metastore.client.factory.class` the Release Guide gives for the Glue Data Catalog uses Floci's Glue instead,
  with the cluster's account as its `hive.metastore.glue.catalogid`, which a `hive-site` one replaces. A table
  without a `LOCATION` is in the cluster's HDFS, under `/user/hive/warehouse` ("By default, this is a location in
  HDFS"), which other steps read as `hdfs:///user/hive/warehouse/<table>`, and an `hdfs://` `LOCATION` is there too.
  The cluster's Spark steps use that metastore too, as Spark's default catalog "always connects to a Hive metastore"
  (the Release Guide's "Use an Iceberg cluster with Spark") and its "Using HCatalog" has Spark SQL read a table the
  HCat CLI made, so a Spark step with Hive support reads a Hive step's tables and makes tables Hive steps read; a
  `spark-hive-site` naming the Glue Data Catalog's client factory still uses Floci's Glue. Where that service does not
  run, with `docker-network` set to `host` or `container:<id>`, or to
  `none`, the metastore is an embedded Derby database in the cluster's `/mnt` instead, which only one Hive step at a
  time can use: with `StepConcurrencyLevel` above 1, a Hive step that starts while another runs fails ("Another
  instance of Derby may have already booted the database"), and Spark steps see a Hive step's tables only through
  the Glue Data Catalog. What the bootstrap actions installed is there for every step, Hive's included. A script or
  command that starts `hive` itself gets none of these settings: only a Hive step runs Hive. Hive's own log stays in
  the container.
* **HiveServer2**: "hive-server2" is among the "Components Installed With Hive" (Release Guide), and its Thrift service
  is "running by default" on port 10000 (`hive.server2.thrift.port`, Management Guide's "Amazon EMR service ports"),
  where the Hive JDBC driver connects, `jdbc:hive2://localhost:10000/default` through "an SSH tunnel to the master
  node". On a cluster whose `Applications` name Hive, and not HCatalog alone, whose components do not have it, and that
  runs YARN (see **YARN**), Floci runs the image's `hiveserver2` on the primary node as the cluster becomes ready, as a
  Hive step runs `hive` (see **Hive steps**): with Floci's settings, then the cluster's `core-site`, `tez-site` and
  `hive-site` properties, in a `hive-site.xml` of its own after the image's, as HiveServer2 makes only Hive's own
  `--hiveconf` settings its sessions', and in the `tez-site.xml` its sessions' Tez reads, after the image's, and its
  `hive-env` exports, so its queries run on the same metastore and HDFS as the cluster's steps, their Tez on its YARN.
  It acts as the `hive` user, as on EMR, where the primary node's `hive-server2.log` is the `hive` user's (Knowledge
  Center, "Use logs to troubleshoot issues with Hive queries in Amazon EMR"), so the cluster's nodes' `core-site.xml`
  gets `hadoop.proxyuser.hive.hosts` and `groups`, as the release image's own `core-site.xml` has them, to let it act
  for the users its clients connect as: its JVM's user is `hive`, while each session acts for the user its client
  connects as (`hive.server2.enable.doAs`, on by default), and its queries' Tez applications run as that user.
  HiveServer2 reads the proxy users the nodes' `core-site.xml` gets, as EMR's
  reads the primary node's, ahead of the cluster's classifications, so a client that asks it to act for another user,
  as Hue does (see **Hue**), is let through as on EMR; the metastore service gets the properties Floci's nodes'
  `core-site.xml` gets, as on EMR it reads the primary node's, and so gives HiveServer2 its notifications, which Hive 3
  gives only a proxy user. It runs in a container of its own that shares the primary node's network, as Livy's server
  does, and listens on 10000, or the `hive.server2.thrift.port` the cluster's `hive-site` sets, so the cluster reaches
  it at the primary node's name, DescribeCluster's `MasterPublicDnsName`, as a step's
  `beeline -u jdbc:hive2://<name>:10000/default` does. It needs no `enabled` setting, as the cluster's image has it.
  With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` Floci starts none: it runs as the cluster's instance profile and
  Hive does not authenticate its clients, so a step with an `ExecutionRoleArn` could act as the instance profile
  through it, which a runtime role's jobs "can't" (Management Guide, "Runtime roles for Amazon EMR steps"). See
  **Known limitations** for what reaches it. A nightly check runs a query through it with `beeline` from a step of an
  `emr-7.5.0` cluster, on a table a Hive step made.
* **Pig steps**: no AWS image carries Pig, so Floci adds Apache Pig to a cluster whose `Applications` name it only
  with `pig.enabled` on (`FLOCI_SERVICES_EMR_PIG_ENABLED=true`), off by default. The cluster's image (see **Hive
  steps**) then gets the Tez of its EMR Serverless Hive image, which Pig runs its scripts on, with the HDFS, MapReduce
  and YARN every cluster's has, and Apache Pig in `/usr/lib/pig`, where EMR keeps it, with a `/usr/bin/pig` that runs
  it: Floci downloads Apache's binary distribution, about 470 MB, to a temporary file, from the first of `pig.urls`
  that gives it whole with the checksum `pig.sha256` names, Apache's download CDN then its archive, a URL that cannot
  be reached, answers otherwise, sends nothing for a minute or gives another checksum passing to the next. It then
  writes the 200 MB Pig runs from into the image as it makes it, leaving out the docs, the sources and the jars of Pig
  on Spark, and removes the file. No URL giving it fails the step that needed the image ("The step could not start:
  Could not download Apache Pig: ...", with what each URL gave), and nothing goes into an image unchecked. The image's
  name holds the checksum, so a cluster with Pig has an image of its own, made once for its release and kept, as one
  with Hive has. EMR's releases ship Pig 0.17.0, whose Apache build is "compatible with Hadoop 2.5+ releases", so
  Floci's default is Pig 0.18.0, whose `pig-0.18.0.tar.gz` "is compatible with Hadoop 3, Spark 3, Hive 3 and HBase 2",
  the Hadoop the images hold; a script that relies on what changed between the two can behave otherwise. Pig runs on
  the image's Tez, as EMR's runs on EMR's, in place of the Tez its distribution bundles, whose classes need another
  protobuf. Then the AWS CLI's `Type=PIG` step, `command-runner.jar` running `pig-script --run-pig-script --args` and
  the step's `Args`, runs EMR's own `pig-script`, which the image has: it runs `pig` with the arguments after
  `--args`, as the image's `hadoop` user in `/home/hadoop`, on the cluster's storage, so `-f s3://...` reads its
  script from Floci's S3 and `-p` sets its parameters. "Pig 0.16.0 and later use Apache Tez", so Pig runs on Tez, on
  the cluster's YARN with the stock Tez classes and the sizes Hive's Tez gets (see **Hive steps**), or, where it runs
  none, in local mode in its JVM; `-x mapreduce`, or `exectype=mapreduce` in `pig-properties`, as the Release Guide's
  Pig considerations put it, runs MapReduce instead (see **Hadoop streaming and MapReduce**). Pig reads a
  configuration of its own, a copy of its `conf` folder whose `pig.properties` ends with Floci's `exectype=tez` and
  `mapreduce.job.working.dir=/user/${user.name}`, then the cluster's `tez-site` and `pig-properties`, a later key
  winning, Pig passing the Hadoop and Tez ones on to its jobs. Pig sets the working directory of each input's file
  system to it, which S3A, Floci's `s3://`, refuses when it names another file system, as Hadoop's own default, the
  HDFS home with its scheme, does; without a scheme, it is the same HDFS folder. A `pig-log4j` adds its lines to the
  `log4j.properties` Pig then reads, and the exports of `pig-env` start its `pig-env.sh`. Any command a step runs on
  such a cluster, `command-runner.jar pig ...` or a script's, gets the same. With `pig.enabled` off, a Pig step on a
  cluster whose `Applications` name Pig is `FAILED` without running ("Floci does not run this step: Pig is not in the
  image steps run in. floci.services.emr.pig.enabled adds Apache Pig to it.").
* **Sqoop steps**: no AWS image carries Sqoop, so Floci adds Apache Sqoop to a cluster whose `Applications` name it only
  with `sqoop.enabled` on (`FLOCI_SERVICES_EMR_SQOOP_ENABLED=true`), off by default, where the cluster runs YARN, which
  Sqoop's MapReduce jobs run on, and its release has Sqoop: "The last release to include Apache Sqoop was Amazon EMR
  Release 7.4", so a cluster of `emr-7.5.0` or later gets none, a release Floci does not list included. `emr-7.4.0` gets
  it, as "Amazon EMR Release 7.4 includes but does not support Apache Sqoop", since "Apache Sqoop is not compatible with
  Apache Hadoop 3.4 because of a known issue SQOOP-3485". Floci downloads Apache's binary distribution of Sqoop 1.4.7,
  the version EMR ships, about 18 MB, to a temporary file, from the first of `sqoop.urls` that gives it whole with the
  checksum `sqoop.sha512` names, Apache's archive by default, as Sqoop is a retired Apache project, and writes the 19 MB
  Sqoop runs from into the cluster's image in `/usr/lib/sqoop`, where EMR keeps it, with a `/usr/bin/sqoop` that runs
  it, leaving out the docs, the sources and the test data; a download fails as Pig's does (see **Pig steps**). Apache
  publishes only an MD5 of that distribution, so the default SHA-512 is Floci's, of the file whose signature Apache's
  keys for Sqoop check. Sqoop's `conf/sqoop-env.sh` is Floci's: it names the image's Hadoop, and puts on Sqoop's class
  path the image's commons-lang 2.6, which Sqoop 1.4.7 needs and Hadoop 3 no longer carries, and its MariaDB
  Connector/J, as "By default, Sqoop has a MariaDB and PostgreSQL driver installed"; the images have no PostgreSQL
  driver. A `command-runner.jar` step running `sqoop`, by that name or as `/usr/bin/sqoop` or
  `/usr/lib/sqoop/bin/sqoop`, then runs it, its MapReduce jobs on the cluster's YARN, so `sqoop import --connect
  jdbc:mariadb://... --driver org.mariadb.jdbc.Driver --target-dir s3://...` reads a MariaDB or MySQL table into Floci's
  S3. Another driver goes in `/usr/lib/sqoop/lib`, where EMR says to "install an alternate set of JDBC connectors for
  Sqoop", its own PostgreSQL driver being one that "only works for PostgreSQL 8.4": a bootstrap action that copies one
  there from Floci's S3 with `aws s3 cp` puts it in the image the steps run in, so `sqoop import --connect
  jdbc:postgresql://...` reads a PostgreSQL table. With `sqoop.enabled` off, such a step on a cluster that installs
  Sqoop is `FAILED` without running ("Floci does not run this step: Sqoop is not in the image steps run in.
  floci.services.emr.sqoop.enabled adds Apache Sqoop to a cluster that runs YARN."). A cluster whose bootstrap actions
  ran while Floci's Sqoop was off keeps the image they left, without Sqoop, so its Sqoop steps fail as above.
* **Trino**: no AWS image carries Trino, so Floci runs it on a cluster whose `Applications` name it only with
  `trino.enabled` on (`FLOCI_SERVICES_EMR_TRINO_ENABLED=true`), off by default, as its image is the Trino project's,
  about 1 GB to pull. The cluster's primary node then runs Trino's coordinator, in a container of its own that shares
  the node's network, as a daemon of the node, and each of the core and task nodes Floci runs (`yarn-max-worker-nodes`)
  a Trino worker the same way, EMR's "coordinator-worker model, where each component has a specialized role in query
  execution", up to `trino.max-workers`, 4 by default, core nodes first, 0 running none: from `trino.image`,
  `trinodb/trino:%s` by default, `%s` the Trino version the release's page in the Release Guide gives without AWS's
  `-amzn-N` suffix (446 for `emr-7.5.0`), the coordinator with `trino.memory-mb` of memory and each worker with
  `trino.worker-memory-mb`, 2048 by default each, 80% of which the image gives Trino's heap. The coordinator runs the
  queries too only on a cluster with no workers as it starts, as Trino's deployment guide has a coordinator with workers
  run none (`node-scheduler.include-coordinator`), and a query it is asked before it has learnt of a worker waits for
  one, as Trino's `query-manager.required-workers`, 1, has it, about 20 seconds after Trino starts (measured on Trino
  446). It listens on 8889, or on 8446 over HTTPS alone with a security configuration's `PEM` certificates on a
  cluster with YARN or with Trino alone (see [Cluster lifecycle](#cluster-lifecycle)): "By default, Amazon EMR
  configures the Presto web interface on the Presto coordinator to use port 8889 (for PrestoDB and Trino)", or on the
  `http-server.http.port` of the cluster's `trino-config` (a value that is not a port from 1 to 65535 still goes to
  Trino, which refuses it and does not start; only Floci's routes and the workers' discovery URI use 8889 then), which
  changes "Trino's config.properties file": its properties go there after Floci's, on the coordinator and on each
  worker, as "configuration properties must be set on the coordinator and all worker nodes". A worker finds the
  coordinator on the primary node at that port, is reached at its node's host name (`node.internal-address`), as the
  node's addresses include a link-local one, and has the cluster's `trino-node`, `trino-log`, `trino-env`, catalogs,
  exchange manager and password authenticator, as the coordinator does, its catalogs' metastore on the primary node. It
  starts and goes with its node, a resize's among them; one whose node leaves goes at once, a query's tasks on it
  failing, as Floci shuts no worker down gracefully. EMR installs `hive-client` and `hcatalog-server` with Trino, so
  the cluster's image has Hive and its primary node runs Hive's metastore service, as on a cluster with HCatalog (see
  **Storage**), and Trino's
  `hive` catalog is that metastore, its warehouse in the cluster's HDFS and its tables' S3 locations on Floci's S3.
  From `emr-7.14.0` on, "When you select Trino as the only application at launch, Amazon EMR no longer starts YARN and
  HDFS. To add Hadoop and HDFS to a Trino cluster, these applications will need to be explicitly added to the list of
  applications at cluster launch": a cluster whose `Applications` name Trino alone runs neither, its primary node the
  metastore EMR still installs with Trino, and Trino, and each of its core and task nodes that runs a Trino worker
  that worker alone, in a container of its own on the cluster's network with its node's host name and instance
  metadata, as the node has no YARN or HDFS daemon whose network it would share; its nodes past `trino.max-workers` run
  nothing. Its workers start and go with its nodes, a resize's among them, as on a cluster with YARN. Its metastore's
  warehouse is still in HDFS, so a schema there needs a location of its own, in S3: a
  `CREATE SCHEMA` without one fails, "Call From ... failed on connection exception" (measured on Hive 3.1.3). A bare
  `trino-exchange-manager` spools in HDFS too, so on such a cluster its `exchange.base-directories` names S3. With
  `trino-connector-hive` setting `hive.metastore` to `glue`, as the Release Guide's "Launch an Amazon EMR cluster with
  Trino" does, the catalog is Floci's Glue Data Catalog instead. Each `trino-connector-<catalog>` classification, which
  changes "Trino's `<catalog>.properties` file", adds that catalog, of the connector of its name, Trino's `delta_lake`
  for `delta` and `raptor_legacy` for `raptor`, unless it names its own; `delta`, `hudi` and `iceberg` are on the
  cluster's metastore at `thrift://localhost:9083`, as the Release Guide's Delta Lake and Iceberg tutorials have them,
  or on Floci's Glue with `hive.metastore` set to `glue`, Iceberg's `iceberg.catalog.type` for Iceberg, and on Floci's
  S3, as `hive` is. A classification's properties go into its catalog after Floci's, a later configuration's winning.
  The image's own catalogs go, as EMR's Trino has those the cluster configures. `trino-node`'s and `trino-log`'s
  properties go into the image's own `node.properties` and `log.properties`, after its lines, a property given twice
  taking the later, so an image of `trino.image`'s keeps its settings where the cluster gives none, and Floci names the
  node, with hyphens for the host name's dots, only where neither gives it an id; a `node.id` of `trino-node`'s is the
  coordinator's alone, as Trino needs it "unique for every node", each worker named after its node's host; and the
  variables `trino-env`'s nested
  `export` gives, as "If any classification ends in env, use the export sub-classification", are Trino's environment,
  which a catalog reads as `${ENV:NAME}` where its connector takes Trino's configuration, as Iceberg's and the memory
  connector's do, after Floci's own AWS settings, which they may change. `trino-exchange-manager`, which on EMR
  "internally creates a etc/exchange-manager.properties configuration file" for fault-tolerant execution, which a
  `trino-config` `retry-policy` of `QUERY` or `TASK` turns on, makes Trino's exchange manager: with no properties, EMR's
  default, as "By default, Amazon EMR releases 6.9.0 and later use HDFS as an exchange manager" and "spooling occurs in
  the trino-exchange/ directory", the cluster's HDFS under the home of Trino's `trino` user; `exchange.base-directories`
  with `exchange.use-local-hdfs` set names directories in that HDFS, and one in S3 spools in Floci's S3. The Trino
  project's Trino takes neither EMR's `exchange.use-local-hdfs` nor an `hdfs://` directory in the `filesystem` exchange
  manager EMR names, so Floci leaves the first out and gives HDFS directories Trino's own `hdfs` exchange manager, its
  `hdfs.config.resources` a `core-site.xml` that names the cluster's NameNode, as EMR's "uses the paths to
  core-site.xml, hdfs-site.xml files". `trino-password-authenticator`, which changes "Trino's
  password-authenticator.properties file", makes Trino's password authenticator, which a `trino-config`
  `http-server.authentication.type` of `PASSWORD` turns on, as the Release Guide's "Using LDAP authentication for Presto
  on Amazon EMR" has it for Trino. The files its `file.password-file`, `ldap.ssl.keystore.path` and
  `ldap.ssl.truststore.path` (or that one's older name, `ldap.ssl-trust-certificate`) name are copied into the
  coordinator's container, readable by its `trino` user, from the image the cluster's bootstrap actions left, as EMR's
  Trino finds what they wrote on the primary node it runs on, and into a worker's from the image its node's own
  bootstrap actions left, else that one, as a worker with `PASSWORD` and no password authenticator does not start
  ("file does not exist: etc/password-authenticator.properties", measured on Trino 446); one that image does not hold
  stays as Trino's own image has it. Trino reads each into its memory, so one larger than the `trino.memory-mb` or
  `trino.worker-memory-mb` its container gets, or than the Docker host's memory where 0 sets no limit, is refused, and
  that Trino does not start, before Floci reads any of it. Trino refuses to start with authentication on and no shared
  secret for its internal communication, and its nodes sign their requests to each other with it, so Floci makes one
  each time the coordinator starts, which its workers then share, unless `trino-config` names one, as EMR
  "automatically configures a shared secret key for secure internal communication between cluster nodes ... and you can
  override the configuration with your own secret key"; it is in each Trino container's environment, as the rest of
  their configuration is. Trino takes a password only over HTTPS, and answers a request over plain HTTP with a `403`,
  with a password or
  without (measured on Trino 446), so a client sends one through Floci with its TLS on (see below), and a step's
  `trino-cli` sends one where Trino serves HTTPS, with a security configuration's `PEM` certificates (see [Cluster
  lifecycle](#cluster-lifecycle)), and otherwise reaches Trino over plain HTTP and gets that `403` (see **Known
  limitations**). Trino reaches S3 and
  Glue as the cluster's EC2 instance profile's role, each node with a
  session of its own, as the metastore does. A step runs `trino-cli`, as the Release Guide's "Start the Trino CLI by
  running trino-cli" does on the primary node, through `command-runner.jar`: the CLI of the same Trino, which Floci
  copies into the cluster's image from Trino's image as it makes it, on the image's Java 17, connects to the coordinator
  unless the step names a `--server` of its own. As the cluster becomes ready, its bootstrap done, Floci starts its
  primary node, with its HDFS and Trino, in the background, steps or none, as an application UI link does, the cluster
  `WAITING` or `RUNNING` meanwhile; Trino is ready once its image's health check, which asks Trino's `/v1/info`
  whether it is still starting and takes no credentials, has passed for ten seconds on the coordinator and on each
  worker, within three minutes each, as Trino runs a query that reads a catalog once it has learnt that a node serves
  the catalog; a worker a resize starts joins as it becomes ready. A step that comes
  first starts them itself and waits for Trino, a Trino that does not answer failing the step; the cluster's next steps
  have it at once. Clients outside the cluster reach it through Floci, on a host of the cluster's own,
  `http://<cluster-id>.emr-trino.<floci-host>:<port>`, as EMR's reach Trino's port on the primary node: Trino's CLI with
  `--server=http://j-2AXXXXXXGAPLF.emr-trino.localhost:4566`, or
  `jdbc:trino://j-2AXXXXXXGAPLF.emr-trino.localhost:4566/hive`. Floci's host must resolve its subdomains, as for
  application UIs: `localhost` and `localhost.floci.io` do, and Floci's TLS certificate names `*.emr-trino.localhost`
  and `*.emr-trino.localhost.floci.io`. The host asks for no credentials of its own: the cluster's Trino asks for
  those its `trino-config` and `trino-password-authenticator` configure, and where they configure none, whoever
  reaches Floci's port reaches the cluster's Trino. Trino names a query's next pages by the host it was asked on, and
  by the scheme the client used, which Floci passes on as `X-Forwarded-Proto` (Floci sets
  `http-server.process-forwarded` in `config.properties`), and takes a password only where that scheme is `https`:
  `--server=https://j-2AXXXXXXGAPLF.emr-trino.localhost.floci.io:4566 --user alice --password` with Floci's TLS on. Until Trino answers, the host answers with a `503`, which
  Trino's clients ask again on, and starts the primary node where it is not running, as after a restart; once the
  cluster is ending or has ended, a `404`. Trino's port is published on the primary node's container, on the host's
  loopback interface alone, as the node's web interfaces' are. It goes before its primary node, whose network it shares,
  when the cluster ends, on a reset and on a shutdown, and one an earlier Floci left goes when the EMR service starts,
  whatever its cluster, as its session went with that Floci: the cluster's next step, or a client, starts another.
* **Presto**: "Presto, the previous version of Trino, is still available for use with Amazon EMR", which installs
  `presto-coordinator` and `presto-worker` with it, so Floci runs PrestoDB on a cluster whose `Applications` name
  Presto, the way it runs Trino (see **Trino**), only with `presto.enabled` on
  (`FLOCI_SERVICES_EMR_PRESTO_ENABLED=true`), off by default, as its image is the Presto project's, about 4.2 GB to pull
  and 4.8 GB on disk: from `presto.image`, `prestodb/presto:%s` by default, `%s` the release's Presto version without
  AWS's `-amzn-N` suffix (0.287 for `emr-7.5.0` and `emr-7.14.0`), the coordinator with `presto.memory-mb` of memory and
  each worker with `presto.worker-memory-mb`, 2048 by default each, up to `presto.max-workers`, 4 by default, 80% of
  each container's memory PrestoDB's heap, where its image fixes 1 GB (EMR's `jvm.config` is "Not configurable"). "Trino
  and Presto can't run simultaneously on the same cluster", so a cluster that names both runs Trino. It listens on 8889,
  or on 8446 over HTTPS alone with a security configuration's `PEM` certificates on a cluster with YARN, as Trino does
  (see [Cluster lifecycle](#cluster-lifecycle)), or on the `http-server.http.port` of the cluster's `presto-config` (one
  that is not a port from 1 to 65535 still goes to Presto, which does not start, and only Floci's routes and the
  workers' discovery URI use 8889, as for Trino), and its classifications are EMR's:
  `presto-config`, `presto-node`, `presto-log`, `presto-env`, `presto-password-authenticator` and each
  `presto-connector-<catalog>`, which "Change values in Presto's" files as Trino's change Trino's; it has no exchange
  manager. The coordinator runs PrestoDB's discovery server, which its workers announce themselves to; it runs the
  queries too only on a cluster with no workers. Its `hive` catalog is PrestoDB's `hive-hadoop2` connector on the
  cluster's metastore, or on Floci's Glue where `presto-connector-hive` sets `hive.metastore` to `glue`, and Floci's S3,
  which it reaches with its container's credentials (measured on PrestoDB 0.287: a CSV table in S3 read through Glue, a
  Parquet CTAS and an insert); `delta`, `hudi` and `iceberg` take the same metastore and S3, and a catalog whose plugin
  its image lacks, `raptor` and `lakeformation` among them, stops PrestoDB, with what it logged. The image names a node
  after its host, whose dots PrestoDB refuses ("is malformed"), so Floci names it with hyphens instead. PrestoDB takes a
  password only over its own HTTPS, which EMR's "Using SSL/TLS and configuring LDAPS with Presto" pairs with in-transit
  encryption: over plain HTTP it lets every request in whatever `presto-password-authenticator` configures, Floci's TLS
  included, as it trusts no forwarded scheme. Over its own HTTPS it checks every request against the authenticator, its
  own nodes' discovery announcements included, which it has no credentials for (EMR's examples give them
  `internal-communication.authentication.ldap.*`, which PrestoDB 0.287 does not have), so its nodes never find each
  other and no query runs, with `internal-communication.jwt.enabled` too (both measured on PrestoDB 0.287). So where
  the cluster's `presto-config` sets
  `http-server.authentication.type`, PrestoDB does not run, its image not even pulled, rather than let in every client:
  the rest of the cluster carries on, its host answers `403` with why, and a step's `presto-cli` finds no server (see
  **Known limitations**). A step runs `presto-cli`, as "PrestoDB and Trino both use the same command line executable,
  `presto-cli`": the CLI of the same PrestoDB, copied into the cluster's image, to the coordinator, whose address it
  reads from `FLOCI_PRESTO_SERVER`, over HTTPS trusting the node's trust store as `trino-cli` does. Clients outside the
  cluster reach it at
  `http://<cluster-id>.emr-presto.<floci-host>:<port>`, which Floci's certificate covers with `*.emr-presto.localhost`
  and `*.emr-presto.localhost.floci.io`, as they reach Trino. No nightly check covers Presto.
* **HBase**: "HBase runs on top of Hadoop Distributed File System (HDFS)", and EMR installs `hbase-hmaster`,
  `hbase-region-server` and `zookeeper-server` with it. No AWS image carries HBase or ZooKeeper, so Floci runs them on a
  cluster whose `Applications` name HBase only with `hbase.enabled` on (`FLOCI_SERVICES_EMR_HBASE_ENABLED=true`), off by
  default, on a cluster whose nodes run in containers of their own (see **YARN**): its image then takes Apache's HBase
  and ZooKeeper, downloaded as it is made, each checked by the SHA-512 Apache publishes, from `hbase.urls` and
  `hbase.zookeeper-urls`, Apache's archive by default, which keeps HBase 2.6.4, in its build for Hadoop 3, and ZooKeeper
  3.9.3, the versions `emr-7.14.0` ships ("HBase 2.6.4-amzn-2", "ZooKeeper 3.9.3-amzn-7"); HBase is about 365 MB to
  download. The primary node runs ZooKeeper and HBase's master once its HDFS is up, and each core node a region server,
  which the primary node runs itself where the cluster has no core nodes, as it runs a DataNode then; a task node runs
  none, as it holds no HDFS. HBase keeps its root folder in the cluster's HDFS, at `/user/hbase`, its files in as many
  copies as the cluster's HDFS keeps, where HBase's own default is three. Where the cluster's `hbase` classification's
  `hbase.emr.storageMode` is `s3`, HBase keeps its root folder in Floci's S3 instead, at the `s3://` location its
  `hbase-site`'s `hbase.rootdir` names, through S3A, which Floci points at its S3 for `s3://` too, as for steps, and its
  write-ahead logs in the cluster's HDFS, at `/user/hbase/WAL`, as "WAL is the only Apache HBase component that gets
  stored in the local disk for clusters" then. Its daemons reach S3 as the cluster's EC2 instance profile's role, each
  node with a session of its own, as the metastore does, and a step's `hbase` with the step's credentials. Where
  `hbase.rootdir` names no `s3://` location, a bucket's root with the slash at its end that "you must add", Floci runs
  no HBase on the cluster. From `emr-6.15.0`, HBase runs on the
  release's own Hadoop, the image keeping it without the Hadoop jars Apache's build bundles, as HBase's reference guide
  asks of a cluster ("it is _critical_ that the version of Hadoop that is out on your cluster match what is under
  HBase") and as its S3A is the release's. HBase 2.6 is tested on Hadoop 3.3.5 and later, and "Known to not be
  fully-functional" on 3.3.4 and earlier, which `emr-6.8.0` to `emr-6.14.0` ship (3.3.3), so on those HBase runs on
  its own Hadoop jars, on HDFS alone: HBase on S3 runs no HBase there. Where Floci runs no HBase, it logs why, and the
  host of its web interface answers with a `403` that says so. A region server goes by its node's host name,
  as HBase's master would name it after its container, which Docker's reverse DNS gives, and the region server stops
  when told a name other than its own ("Master passed us a different hostname to use", measured on HBase 2.6.4). The
  cluster's `hbase-site` properties go into HBase's `hbase-site.xml` after Floci's, its `hbase-log4j2` ones after the
  image's log properties, the variables its `hbase-env` exports into HBase's environment, and its `zookeeper-config`
  ones into ZooKeeper's `zoo.cfg`, after Floci's. HBase reaches ZooKeeper at the `clientPort` its `zoo.cfg` has, 2181
  by default. HBase's daemons, their web interfaces too, and ZooKeeper listen where the node's HDFS does, on its address
  on the cluster's network alone where it joins the steps' network (see **Storage**), so another cluster's steps reach
  none, unless `hbase-site` or `zookeeper-config` names an address of their own. The primary node is ready once
  HBase's master has finished initializing, which it needs a region server for, and a core node once the master lists
  its region server, at whichever port it takes clients on. Floci reads
  both at the master's web port, its `hbase.master.info.port`, 16010 by default, so where `hbase-site` turns the
  interface off with `-1`, Floci's daemons keep it on 16010; Floci
  starts the primary node in the background as the cluster becomes ready, steps or none, as it does for Trino. A step
  runs `hbase shell`, as EMR's "Run hbase shell" on the primary node does, through `command-runner.jar`: Floci's `hbase`
  runs Apache HBase's launcher on the image's Java 17 with the cluster's `hbase-site.xml`, its ZooKeeper on the primary
  node, its log properties and its `hbase-env`. The rest of its `hbase` classification, such as read replicas
  (`hbase.emr.readreplica.enabled`) and EMR WAL (`hbase.emr.wal.enabled`), `hbase-policy`, `hbase-metrics`,
  `zookeeper-logback`, HBase's REST and Thrift servers and a cluster with ZooKeeper alone are not applied or run (see
  **Known limitations**). Its master's web interface, which EMR serves on the primary node at
  `http://master-public-dns-name:16010/`, is at `http://<cluster-id>.emr-hbase.<floci-host>:<port>`, which Floci's
  certificate covers with `*.emr-hbase.localhost` and `*.emr-hbase.localhost.floci.io`, as for Trino: EMR's on-cluster
  application UIs have no HBase, so no AWS API gives an address for it. Until the primary node is ready, the host
  answers with a `503`; its links to a region server's own web interface name the node's host, which only the cluster's
  network resolves. The interface takes no credentials, and on AWS only those who reach the primary node's network
  reach it, so with `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` the host answers with a `403`, as whoever reaches
  Floci's port would otherwise read the tables of a cluster of any account; steps still reach HBase. No nightly check
  covers HBase.
* **Phoenix**: "Apache Phoenix is used for OLTP and operational analytics, allowing you to use standard SQL queries and
  JDBC APIs to work with an Apache HBase backing store", and EMR installs `phoenix-library` and `phoenix-query-server`
  with HBase's own components, so a cluster whose `Applications` name Phoenix runs HBase too, with or without HBase in
  its list. No AWS image carries Phoenix, so Floci runs it only with `phoenix.enabled` on
  (`FLOCI_SERVICES_EMR_PHOENIX_ENABLED=true`) as well as `hbase.enabled`, both off by default, on a cluster that runs
  Floci's HBase (see **HBase**): its image then takes Apache's Phoenix and its Query Server, downloaded as it is made,
  each checked by the SHA-512 Apache publishes, from `phoenix.urls` and `phoenix.query-server-urls`, Apache's archive by
  default, which keeps Phoenix 5.3.0, in its build for HBase 2.6, and the Query Server 6.0.0, the versions `emr-7.14.0`
  ships; Phoenix is about 404 MB to download and the Query Server 18 MB. Both go into `/usr/lib/phoenix`, as on EMR.
  HBase's master and region servers run with Phoenix's server jar on their class path, as Phoenix asks for it "to the
  classpath of all HBase region servers and masters", and with the WAL codec Phoenix's mutable secondary indexes need
  (`hbase.regionserver.wal.codec` set to `org.apache.hadoop.hbase.regionserver.wal.IndexedWALEditCodec`), which
  Phoenix refuses an index without, a cluster's own `hbase-site` value winning. The primary node runs the Query Server
  with HBase's master, and is ready once the Query Server takes connections, at the "default port 8765" of the Release
  Guide's thin client, or the `phoenix.queryserver.http.port` its `phoenix-hbase-site` or `hbase-site` names; a value
  that is not a port from 1 to 65535 gives way to 8765, in the Query Server's own configuration too.
  EMR configures Phoenix "by setting values in hbase-site.xml using the hbase-site configuration classification", so
  the Query Server's `hbase-site.xml` is the cluster's, as HBase's clients read it, its `phoenix-hbase-site` properties
  after it, and Phoenix's `log4j2.properties` takes its `phoenix-log4j2` ones after Phoenix's own. Floci starts the
  Query Server with a launcher of its own, as Phoenix's `queryserver.py` puts Phoenix's client jar ahead of the Query
  Server's, whose Jetty then answers no request (measured on Phoenix 5.3.0 with the Query Server 6.0.0), and with its
  `/jmx` endpoint off, as Hadoop's JMX servlet does not load into it and it would not start. The Query Server has no
  setting for the address it listens on, so a Phoenix cluster's primary node stays off the steps' network, as one with
  Hive's metastore does (see **Storage**); steps, which run on the cluster's network, still reach it. A step runs
  Phoenix's clients through `command-runner.jar` or a script, as EMR's does: `sqlline.py` and `psql.py`, the "fat" JDBC
  clients, reach HBase on the cluster's nodes with the cluster's `hbase-site.xml` and its `phoenix-hbase-site`, and
  `sqlline-thin.py` the Query Server. The Release Guide's step runs `/usr/lib/phoenix/bin/sqlline-thin.py
  http://localhost:8765 <file>`, as an EMR step runs on the primary node; a Floci step runs in a container of its own,
  so its `sqlline-thin.py`, edited as the image is made, reaches the primary node for a URL naming `localhost` or
  `127.0.0.1`, its default included. The Query Server's utilities get their Python 2 `print` statements made calls,
  which every image's `python` runs. Clients outside the cluster reach the Query Server at
  `http://<cluster-id>.emr-phoenix.<floci-host>:<port>`, a thin JDBC client with
  `jdbc:phoenix:thin:url=http://<cluster-id>.emr-phoenix.<floci-host>:<port>;serialization=PROTOBUF`, which Floci's
  certificate covers with `*.emr-phoenix.localhost` and `*.emr-phoenix.localhost.floci.io`, as for HBase; until the
  primary node is ready, the host answers with a `503`. The Query Server takes no credentials, and on AWS only those
  who reach the primary node's network reach it, so with `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` the host
  answers with a `403`, as whoever reaches Floci's port would otherwise read and change the tables of a cluster of any
  account; steps still reach it. `phoenix-metrics`, `phoenix-hbase-metrics` and `phoenix-log4j`, which releases before
  `emr-6.8.0` name, are not applied, and there is no `phoenix-connectors` (see **Known limitations**). No nightly check
  covers Phoenix.
* **Livy**: "Livy enables interaction over a REST interface with an EMR cluster running Spark", and "is included in
  Amazon EMR release version 5.9.0 and later". No AWS image carries Livy's server, so Floci runs it only with
  `livy.enabled` on (`FLOCI_SERVICES_EMR_LIVY_ENABLED=true`), off by default, on a cluster whose `Applications` name
  Livy, or JupyterHub, as "Spark and Apache Livy are installed automatically when you create a cluster with JupyterHub",
  and that runs YARN (see **YARN**): its image then takes Apache's Livy, downloaded as it is made, checked by the
  SHA-512 Apache publishes, from `livy.urls`, Apache's archive by default, which keeps Livy 0.8.0-incubating, in its
  build for Scala 2.12, the version `emr-7.14.0` ships; it is about 60 MB to download, and goes into
  `/usr/lib/livy-server`, as the image's `/usr/lib/livy` holds other Livy jars of its own. The server runs as a step's
  command does, with the cluster's Spark settings and its instance profile's credentials, so each of its sessions and
  batches is a YARN application on the cluster, in Livy's own default deploy mode, `client`, unless the cluster's
  `livy-conf` sets `livy.spark.deploy-mode`. Its container, from the cluster's image, shares the primary node's network,
  as the server runs on the primary node on EMR, so the cluster and its steps reach it at the primary node's name and
  its port, a cluster-mode session's driver calling it back there, and the node publishes that port on the host's
  loopback interface alone, for Floci. If the primary node stops, the server stops with it, and starts again with the
  node that replaces it, which the cluster's next step, or a request to the server's host, starts. Where the node stays
  off the steps' network (see **Storage**), the server reaches Floci at Floci's address on the cluster's network, as the
  node's executors do. It runs on Java 8, as from `emr-7.0.0` EMR runs its applications on
  Corretto 17 "with the exception of Apache Livy". Floci starts it as the cluster becomes ready, and its `livy.conf` is
  Floci's, YARN as its Spark's master and, where it serves HTTPS, the key store, then the cluster's `livy-conf`, then
  the address and port it listens on; its `livy-env.sh` takes the variables the cluster's `livy-env` exports, and its
  `log4j.properties` the cluster's `livy-log4j` properties after Livy's own. It listens on 8998, the Management Guide's
  `http://master-public-dns-name:8998/`, or the `livy.server.port` the cluster's `livy-conf` names; a value that is not
  a port from 1 to 65535 gives way to 8998. From `emr-7.4.0`, with a security configuration's in-transit encryption
  whose certificates are `PEM`, it serves HTTPS alone there, as on EMR, and Floci reaches it over HTTPS, taking its
  certificate as it is. Livy's own YARN client, which looks its sessions' applications up, gets the cluster's
  `yarn-site.xml` with the timeline service's client off, as Livy's Hadoop 2.7.3 client cannot make one and its sessions
  would stay `starting` (measured on Livy 0.8.0). Clients outside the cluster reach the server at
  `http://<cluster-id>.emr-livy.<floci-host>:<port>`, a REST client's `POST /sessions` or `POST /batches` included,
  which Floci's certificate covers with `*.emr-livy.localhost` and `*.emr-livy.localhost.floci.io`, as for HBase; until
  the server answers, the host answers with a `503`. A server that ends while its cluster runs, as a `livy-conf` setting
  that stops it would make it, does not start again until a reconfiguration of its master group changes its settings,
  and the host then answers with a `403` saying how it ended. The server takes no credentials, and on AWS only those who
  reach the primary node's network reach it, so with `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` Floci starts none and
  the host answers with a `403`, as whoever reaches Floci's port would otherwise run code on a cluster of any account.
  The server keeps no cluster busy for its `AutoTerminationPolicy`; its sessions' and batches' YARN applications do.
  `livy-log4j2`, which releases from `emr-6.8.0` name, is not applied (see **Known limitations**). No nightly check
  covers Livy.
* **Zeppelin**: "Use Apache Zeppelin as a notebook for interactive data exploration", and "Zeppelin server is found at
  port 8890". No AWS image carries Zeppelin, so Floci runs it only with `zeppelin.enabled` on
  (`FLOCI_SERVICES_EMR_ZEPPELIN_ENABLED=true`), off by default, on a cluster whose `Applications` name Zeppelin, that
  runs YARN (see **YARN**), and whose release's Spark is one Zeppelin 0.11.1's Spark interpreter takes, from 3.2 and
  before 4.0, which `emr-5.36.2`'s 2.4.8 is not: its image then takes Apache's Zeppelin, downloaded as it is made,
  checked by the SHA-512 Apache publishes, from `zeppelin.urls`, Apache's archive by default, which keeps Zeppelin
  0.11.1, the version EMR ships from `emr-7.3.0`, in its build with the Spark interpreter. It is about 585 MB to
  download, of which the 370 MB the server runs from goes into `/usr/lib/zeppelin`: its Spark, Python, Jupyter, Markdown
  and Angular interpreters, without R's, as "Zeppelin on Amazon EMR does not support the SparkR interpreter", Flink's or
  InfluxDB's. The server runs as Livy's does, in a container of its own from the cluster's image that shares the primary
  node's network, with the cluster's Spark settings, the variables its `spark-env` exports and its instance profile's
  credentials, so its Spark interpreter, a `spark-submit` in client mode in that container, is a YARN application on the
  cluster, whose executors reach its driver at the primary node's name. It runs on the image's Java. Floci starts it as
  the cluster becomes ready, and its `zeppelin-site.xml` is Floci's, which keeps its notebooks, the web archives it
  unpacks and its interpreters' dependencies in `/tmp/floci-zeppelin`, then the cluster's `zeppelin-site`; its Spark
  interpreter's `spark.submit.deployMode` is `client` unless an interpreter setting saved in its UI gives another, as
  Zeppelin refuses a `yarn` master with none and the driver runs beside the server, as EMR's beside Zeppelin on the
  primary node; its `zeppelin-env.sh` names the image's Spark, YARN as the Spark interpreter's master, and PySpark's
  Python as the image's `spark-env.sh` names it, Python 3, as "Python 3 is the default for Amazon EMR version 5.30.0 and
  later", unless the cluster's `spark-env` exports another `PYSPARK_PYTHON`, then the cluster's `zeppelin-env`, then the
  address and port it listens on. It listens on 8890, or the `ZEPPELIN_PORT` the cluster's `zeppelin-env` exports, else
  the `zeppelin.server.port` its `zeppelin-site` names; a value that is not a port from 1 to 65535 gives way to the
  next. From `emr-7.3.0`, with a security configuration's in-transit encryption whose certificates are `PEM`, it serves
  HTTPS alone, as on EMR, on 8890, or the `ZEPPELIN_SSL_PORT` the cluster's `zeppelin-env` exports, else the
  `zeppelin.server.ssl.port` its `zeppelin-site` names, and Floci reaches it over HTTPS, taking its certificate as it
  is; a `ZEPPELIN_SSL` the cluster's `zeppelin-env` exports, else a `zeppelin.ssl` its `zeppelin-site` sets, turns
  HTTPS on or off over that, as Zeppelin reads them (measured on Zeppelin 0.11.1). Clients outside the cluster
  reach the server at `http://<cluster-id>.emr-zeppelin.<floci-host>:<port>`, its web
  UI, whose WebSocket Floci carries too, and its REST API, which Floci's certificate covers with
  `*.emr-zeppelin.localhost` and `*.emr-zeppelin.localhost.floci.io`, as for HBase; until the server answers, the host
  answers with a `503`. A server that ends while its cluster runs does not start again until a reconfiguration of its
  master group changes its settings, and the host then answers with a `403` saying how it ended. The server takes no
  credentials, and on AWS only those who reach the primary node's network reach it, so with
  `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` Floci starts none and the host answers with a `403`, as whoever reaches
  Floci's port would otherwise run code on a cluster of any account. The server keeps no cluster busy for its
  `AutoTerminationPolicy`; its Spark interpreter's YARN application does. Its notebooks go with its container (see
  **Known limitations**). A cluster whose bootstrap actions ran while Floci's Zeppelin was off keeps the image they
  left, without Zeppelin, and runs no Zeppelin server. A nightly check runs a note's `%spark`, `%pyspark` and `%sql`
  paragraphs on an `emr-7.5.0` cluster's YARN through the cluster's host, and lists its notes over the web UI's
  WebSocket.
* **Oozie**: "Use the Apache Oozie Workflow Scheduler to manage and coordinate Hadoop jobs". No AWS image carries
  Oozie, and Apache, Oozie having gone to its attic, publishes Oozie's source alone, so Floci runs it only with
  `oozie.enabled` on (`FLOCI_SERVICES_EMR_OOZIE_ENABLED=true`), off by default, on a cluster whose `Applications` name
  Oozie, that runs YARN (see **YARN**), and whose release's Hadoop is Hadoop 3, which `emr-5.36.2`'s 2.10.1 is not:
  its image then takes Apache Bigtop 3.2.1's packages of Oozie 5.2.1, the version EMR's 6.x and 7.x releases ship,
  built for Hadoop 3, downloaded as it is made, each checked by its SHA-512, from `oozie.urls` and `oozie.client-urls`,
  Bigtop's repository by default. They are RPMs, about 1.2 GB to download together, whose payload Floci does not read,
  so a container of the release's EMR Serverless image, which goes once it has ended, turns each into an archive with
  the image's own `rpm2archive`, or `rpm2cpio` and `cpio` on an `emr-6.x` image. Floci writes the 340 MB Oozie runs
  from into the image where Bigtop's packages and EMR keep it: the server and its client in `/usr/lib/oozie`, the
  `oozie` command in `/usr/bin`, and Bigtop's configuration templates in `/etc/oozie/conf.dist`. Of Bigtop's 910 MB
  sharelib only Oozie's own jars and the `git` action's go in, the cluster's own Spark, Hive, Pig, Sqoop, DistCp and
  streaming jars taking the place of Bigtop's. The server runs as Livy's does, in a container of its own from the
  cluster's image that shares the primary node's network, with the cluster's Hadoop and Spark settings, the variables
  its `spark-env` exports and its instance profile's credentials, so the launchers of its workflows' actions are YARN
  applications on the cluster. It runs on the image's Java 8, as Bigtop built it: on Java 17 its Jetty does not start,
  where "Oozie Client and Server now use Java 17 by default" from `emr-7.0.0`. Floci starts it as the cluster becomes
  ready, as the `oozie` user: its configuration is Bigtop's templates with copies of the container's Hadoop and Spark
  configurations, its `oozie-site.xml` Floci's, which names those and the `oozie` user's sharelib and, on a cluster
  whose Hue runs, lets the `hue` user act for any user from any host, as Hue's Oozie editor asks as the user signed in,
  then the cluster's `oozie-site`, then the address the launchers call it back at, the primary node's name; its
  `oozie-env.sh` names Java 8 and Oozie's folders in `/tmp/floci-oozie`, then the cluster's `oozie-env`. Each action's
  sharelib goes into HDFS as `oozie-setup.sh sharelib create` puts it, in a new `lib_<time>` folder of the folder the
  `oozie-site` names as `oozie.service.WorkflowAppService.system.libpath` (`/user/oozie/share/lib` unless the cluster's
  names another), each action's folder holding its own copies of the cluster's jars, and its Derby database, Oozie's
  default, is made in the container. The nodes' `core-site.xml` lets the `oozie` user act for any user from any host, as
  Oozie does for each workflow's. A workflow names the cluster's HDFS and YARN by the primary instance's private DNS
  name, as
  `ListInstances` gives it, as on EMR: its name node `hdfs://<name>:8020`, its resource manager `<name>:8032`. It
  listens on 11000, or the `oozie.http.port` the cluster's `oozie-site` names. A step reaches its web services API at
  `http://<name>:<port>/oozie`. From `emr-7.3.0`, with a security configuration's in-transit encryption whose
  certificates are `PEM`, it serves HTTPS too, as on EMR, on 11443, or the `oozie.https.port` the cluster's `oozie-site`
  names, with the primary node's key store, whose key it opens with the store's password, which Floci's key store
  shares; its HTTP port then takes only its launchers' callbacks, which stay on HTTP, and answers its web services API
  with a `403` (measured on Bigtop's Oozie 5.2.1). A step then reaches that API at `https://<name>:<port>/oozie`, and
  Floci reaches it over HTTPS, taking its certificate as it is; an `oozie.https.enabled` the cluster's `oozie-site` sets
  turns HTTPS on or off over that, as "you can disable SSL for Oozie by setting the oozie.https.enabled property to
  false in cluster configuration". Clients outside the cluster reach it, which the `oozie` command's `-oozie` URL and
  `OOZIE_URL` take, at `http://<cluster-id>.emr-oozie.<floci-host>:<port>/oozie`, which Floci's certificate covers with
  `*.emr-oozie.localhost` and `*.emr-oozie.localhost.floci.io`, as for HBase. "The Oozie native web interface is not
  supported on Amazon EMR", and Floci's Oozie has none either.
  Until the server answers, the host answers with a `503`. A server that ends while its cluster runs does not start
  again until a reconfiguration of its master group changes its settings, and the host then answers with a `403` saying
  how it ended. The server takes no credentials, and on AWS only those who reach the primary node's network reach it, so
  with `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` Floci starts none and the host answers with a `403`, as whoever
  reaches Floci's port would otherwise run workflows on a cluster of any account. The server keeps no cluster busy for
  its `AutoTerminationPolicy`; its workflows' YARN applications do. Its workflows' records go with its container (see
  **Known limitations**). A cluster whose bootstrap actions ran while Floci's Oozie was off keeps the image they left,
  without Oozie, and runs no Oozie server. "Apache Oozie will be removed from Amazon EMR release 8.x series", and Floci
  runs none on a release of the AWS runtime for Apache Spark. A nightly check runs a workflow with a shell action and a
  Spark action on an `emr-7.5.0` cluster's YARN through the cluster's host, and finds it in the job browser of the
  cluster's Hue.
* **Hue**: "Hue (Hadoop User Experience) is an open-source, web-based, graphical user interface for use with Amazon EMR
  and Apache Hadoop". No AWS image carries Hue, so Floci runs it only with `hue.enabled` on
  (`FLOCI_SERVICES_EMR_HUE_ENABLED=true`), off by default, on a cluster whose `Applications` name Hue and that runs YARN
  (see **YARN**): from the Hue project's image of the Hue version the Release Guide gives the release,
  `gethue/hue:4.11.0` for `emr-6.14.0` and later, `gethue/hue:4.10.0` for `emr-5.36.2`, a pull of about 600 MB, in a
  container of its own that shares the primary node's network, as a daemon of that node does, which starts with the
  primary node as the cluster becomes ready. Hue reads its image's configuration, then Floci's, which names the
  cluster's HDFS, its NameNode and WebHDFS, YARN, its ResourceManager, its JobHistory server and, on a cluster with
  Spark, its Spark History Server, the cluster's Livy and Oozie servers where Floci runs them (see **Livy** and
  **Oozie**), for Hue's Spark notebook, as "To use the Hue Notebook for Spark, you must install Hue with Livy and
  Spark", and its Oozie editor, and its HiveServer2 where it runs one (see **HiveServer2**), for Hue's Hive editor, in
  `[beeswax]` `hive_server_host` and `hive_server_port`, all on the primary node, and gives each cluster's Hue a session
  signing key of its own in place of the one every container of the image shares, then the cluster's `hue-ini`, which
  "Change values in Hue's ini file", a later setting winning. Each classification nested in `hue-ini` is a section of
  the file, one nested in it a subsection, as the Release Guide nests `database` in `desktop` for Hue's `[desktop]`
  `[[database]]`. Each value reaches Hue as given, quoted where Hue's ini format would read a comma as a list or a `#`
  as a comment. The nodes' `core-site.xml` lets the `hue` user act for any user from any host, as Hue asks WebHDFS as
  the user signed in, and so does HiveServer2's, which Hue's Hive editor opens its sessions on as `hue`, for the user
  signed in (`hive.server2.proxy.user`, Hue 4.11.0's default with no `hive-site.xml` of its own to turn it off). It
  listens on 8888, or the `http_port` the cluster's `hue-ini` sets in `desktop`, and a browser reaches it at
  `http://<cluster-id>.emr-hue.<floci-host>:<port>/`, which Floci's certificate covers with `*.emr-hue.localhost` and
  `*.emr-hue.localhost.floci.io`, as for HBase. From `emr-7.4.0`, with a security configuration's in-transit
  encryption whose certificates are `PEM`, Hue serves HTTPS on that port with the primary node's PEM files, which its
  container holds, as on EMR, and Floci reaches it over HTTPS, taking its certificate as it is. Hue then takes a
  sign-in only from a page served over HTTPS, and refuses one from a page a browser loaded over plain HTTP with its
  CSRF error (measured on Hue 4.11.0), so a browser signs in through Floci with its TLS on, unless the cluster's
  `hue-ini` gives `desktop` an empty `ssl_certificate`, which keeps Hue on plain HTTP.
  Until its container runs, the host answers with a `503`, and starts the
  primary node where none runs. A request through the host waits on Hue as long as Hue itself does, whose server gives
  up a request it has sent nothing for in 900 seconds, where Floci's other hosts give up in a minute, as Hue answers the
  request that opens a Spark notebook session only once Livy has the session idle. As on EMR, whoever signs in to it
  first creates Hue's superuser, and on AWS only those who reach the primary node's network reach it, so with
  `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` Floci starts none and the host answers with a `403`. Its file browser
  and job browser show the cluster's HDFS and YARN, its Spark notebook runs its sessions on the cluster's Livy, its
  Oozie editor shows the cluster's Oozie and its Hive editor runs its queries on the cluster's HiveServer2. Its S3
  browser shows Floci's S3, as on EMR "superusers in Hue can access all files that Amazon EMR IAM roles are allowed to
  access": Hue signs with a session of the role of the cluster's EC2 instance profile, as the metastore service does,
  or with the account's credentials where IAM holds no such role, held until its container goes. Floci's settings
  name the S3 host of the cluster's Region in Hue's `[aws]` `[[aws_accounts]]` `[[[default]]]`, as Hue signs for the
  Region its host names, and Floci as Hue's HTTP proxy there, at the address the primary node reaches Floci at, so
  each of its requests reaches Floci's S3 and none reaches AWS. As on EMR, a user Hue makes after its superuser reaches
  the S3 browser only with the `filebrowser.s3_access` permission for their group. On EMR "Hue user information and
  query histories are stored in a local MySQL database on the master node", so they last as long as the cluster. Floci
  keeps Hue's own database, SQLite, and its session signing key in a volume of the cluster's, which Hue's container
  mounts at `/var/lib/hue` and which goes when the cluster ends. A new container on a cluster still up, after Floci
  restarts or after Hue's stops, finds its users, their documents and their sessions. A cluster's `hue-ini` that sets
  `desktop` `database`, as the Release Guide does for a database in Amazon RDS, takes Hue's database off that volume. A
  nightly check signs in to an `emr-7.5.0` cluster's Hue through the cluster's host, at the port the cluster's `hue-ini`
  sets, finds a step's Spark application in Hue's job browser, reads a file a step put in the cluster's HDFS and lists
  and reads an object in Floci's S3 through Hue's file browser with a token from Hue's API, runs a PySpark statement in
  Hue's Spark notebook on the cluster's Livy, and runs a query in Hue's Hive editor, which the cluster's HiveServer2
  runs with Tez on its YARN. It then stops Hue's container, and once the cluster's next step has started another, it
  checks that the earlier session and token still work and that Hue refuses anyone else's sign-in.
* **JupyterHub**: "When you create a cluster with JupyterHub, Amazon EMR creates a Docker container on the cluster's
  master node. JupyterHub, all the components required for Jupyter, and Sparkmagic run within the container." No AWS
  image carries it, so Floci runs it only with `jupyterhub.enabled` on (`FLOCI_SERVICES_EMR_JUPYTERHUB_ENABLED=true`),
  off by default, on a cluster whose `Applications` name JupyterHub and that runs YARN (see **YARN**): in a container of
  its own that shares the primary node's network, as Hue's does, started with the primary node as the cluster becomes
  ready. Its image is Floci's, made once from the Jupyter project's image of the JupyterHub version the Release Guide
  gives the release, `jupyter/scipy-notebook:hub-1.5.0` for `emr-6.14.0` and later, `hub-1.4.1` for `emr-5.36.2` (an
  amd64 image only), a pull of about 890 MB, by installing Sparkmagic 0.20.5 and s3contents 0.11.1 from conda-forge,
  which checks each package against the checksum its channel publishes, as the image's own packages come; the install
  takes a minute or two, once, before the first cluster's JupyterHub starts, and a cluster whose install fails runs
  without it, its later steps not trying again, as each would wait on the install. As on EMR, "Spark and Apache Livy are
  installed automatically when you create a cluster with JupyterHub": with Floci's Livy on (see **Livy**), the cluster
  runs Livy's server and its Spark History Server whether its `Applications` name Spark and Livy or not. JupyterHub
  serves HTTPS on 9443, as "By default, JupyterHub on Amazon EMR is available through port 9443 on the master node" and
  "uses a self-signed certificate", made in the container as it starts, in `/etc/jupyter/conf`, with
  `jupyterhub_config.py` there. It signs users in with PAM, its administrator `jovyan` with the password `jupyter`, as
  on EMR, and a browser reaches it at `http://<cluster-id>.emr-jupyterhub.<floci-host>:<port>/`, which Floci's
  certificate covers with `*.emr-jupyterhub.localhost` and `*.emr-jupyterhub.localhost.floci.io`, as for HBase, Floci
  reaching JupyterHub's HTTPS behind it, its certificate trusted as the container's own. Until its container runs, the
  host answers with a `503`, and starts the primary node where none runs. Its administrator's password is every
  cluster's, and on AWS only those who reach the primary node's network reach it, so with
  `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` Floci starts none and the host answers with a `403`. Its notebook
  servers have Jupyter's Python 3 kernel and Sparkmagic's PySpark, Spark and SparkR kernels, which run their code in
  sessions on the cluster's Livy, at the primary node's name and the port its `livy-conf` gives, through Sparkmagic's
  `config.json` in `/etc/jupyter/conf`, then the cluster's `jupyter-sparkmagic-conf`, which "updates values in the
  `config.json` file for Sparkmagic": each property is a key of the file, its value the JSON it reads as, an object for
  a kernel's settings as in the Release Guide's example, or a string where it reads as none. Its users' homes, under
  `/home` in the container, are on a volume of the cluster's that goes when the cluster ends, as on EMR they are
  "ephemeral storage that does not persist through cluster termination". JupyterHub's own database, which holds its
  users' tokens, and the secret its cookies are signed with are on that volume too, readable by root alone, so a new
  container on a cluster still up, after Floci restarts or after JupyterHub's stops, keeps its users signed in and their
  tokens working. With the cluster's `jupyter-s3-conf`, `s3.persistence.enabled` `true` and `s3.persistence.bucket`
  naming a bucket, "notebooks saved by a user persist in Amazon S3": as on EMR, "Notebooks for each user are saved to a
  `jupyter/{{jupyterhub-user-name}}` folder in the specified bucket", which "must already exist", in Floci's S3, which
  each user's notebook server reaches with a session of the role of the cluster's EC2 instance profile, as Hue does,
  through s3contents, Floci's `jupyter_notebook_config.py` in `/etc/jupyter/conf` making it the server's contents
  manager; a cluster with the same configuration opens the notebooks saved there. The session is in variables of Floci's
  own, not AWS's, so the AWS SDK of a user's notebook does not send it to AWS. A JupyterHub from an image of your own
  needs s3contents for it. A nightly check signs in to an `emr-7.5.0` cluster's JupyterHub through the cluster's host,
  gets a token, starts the administrator's notebook server, lists its kernels and the notebook already in its bucket's
  folder, saves another there, and runs a PySpark statement in a session on the cluster's Livy, waiting for it as long
  as the cluster's `jupyter-sparkmagic-conf` says. It then stops JupyterHub's container, and once the cluster's next
  step has started another, it checks that the token still works.
* **Flink**: EMR runs Flink on YARN, a step starting a detached session with `flink-yarn-session -d` or running a job
  with `flink run -m yarn-cluster [-yid <application id>] <jar>`, both through `command-runner.jar`. AWS ships EMR's
  own Flink build in its EMR on EKS images, `public.ecr.aws/emr-on-eks/flink/<release>-flink:latest`, so with
  `flink.enabled` on (`FLOCI_SERVICES_EMR_FLINK_ENABLED=true`), off by default, a `docker` cluster whose
  `Applications` name Flink, on a release from `emr-6.13.0` that runs YARN, gets that image's `/usr/lib/flink`,
  `/etc/flink`, EMR's `flink` and `flink-yarn-session` commands and Flink's log folders copied into its image as
  Floci makes it, the Flink image pulled once per release (about 4.7 GB for `emr-7.5.0`), so a cluster of
  `emr-7.5.0` runs Flink 1.19.1-amzn-1, as EMR's does. Without it, or on a release with no such image, `emr-5.36.2`
  and the `emr-spark-*` releases, whose applications do not include Flink, a Flink step fails at once with Floci's
  message; on a cluster whose `Applications` do not name Flink, the step runs and finds no `flink`, as on EMR. A
  step's Flink reads a configuration of its own, a copy of the image's `/etc/flink/conf`, whose `flink-conf.yaml` gets
  Floci's lines, then the cluster's `flink-conf` ("Change flink-conf.yaml settings"), a later key winning, and whose
  `log4j.properties`, `log4j-session.properties` and `log4j-cli.properties` get the cluster's `flink-log4j`,
  `flink-log4j-session` and `flink-log4j-cli` properties. Floci's lines put the nodes' Hadoop on the class path of
  the YARN containers Flink's JobManager and TaskManagers run in, through `flink.yarn.application.classpath`, and point
  Flink's S3 file system at Floci's S3, so `s3://` inputs and outputs are Floci's buckets. The JobManager and
  TaskManagers of a step that runs as the `JobFlowRole`'s role, one with no `ExecutionRoleArn`, reach S3 with a
  session of that role that the cluster's steps share and that lasts until the cluster ends, as EMR's runtime roles
  are for "Spark and Hive jobs", the other processes on a cluster's nodes having its instance profile's credentials.
  A step with an `ExecutionRoleArn` gives them its own credentials instead, as a runtime role's jobs "can't access
  the Instance Metadata Service on the EC2 instances of the cluster or use the EC2 instance profile of the cluster"
  (Management Guide, "Runtime roles for Amazon EMR steps"), so a session it starts reaches S3 only until it ends. A
  session keeps running on the cluster's YARN after its step completes, as on EMR, until the cluster ends or
  `yarn application -kill` stops it. A cluster whose bootstrap actions ran while Floci's Flink was off keeps the image
  they left, without Flink, so its Flink steps fail as above. Its primary node runs Flink's history server, as EMR's
  does, whose configuration is a copy of Flink's with the lines of the cluster's four Flink classifications, as the
  Release Guide has each of them restart that server. The steps' JobManagers archive their completed jobs to the
  cluster's HDFS, `hdfs:///completed-jobs/` (`jobmanager.archive.fs.dir`), the folder Flink's documentation names, where
  the server reads them (`historyserver.archive.fs.dir`), so a job shows there once it ends. EMR serves the server on
  the primary node at `http://master-public-dns-name:8082/`, or at the port the cluster's `flink-conf` gives
  `historyserver.web.port` where that names a port. Through Floci it is at
  `http://<cluster-id>.emr-flink.<floci-host>:<port>`, where `<port>` is Floci's own, whichever port the server takes on
  the node, a host Floci's certificate covers with `*.emr-flink.localhost` and `*.emr-flink.localhost.floci.io`, as for
  HBase: EMR's on-cluster application UIs have no Flink, so no AWS API gives an address for it. Until the primary node
  is ready, the host answers with a `503`. The server takes no credentials, and on AWS only those who reach the primary
  node's network reach it, so with `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true` the host answers with a `403`. It
  serves plain HTTP: EMR serves it over TLS from `emr-7.3.0` with a security configuration's in-transit encryption,
  which Floci does not apply. No nightly check covers Flink.
* **S3DistCp**: the image has no `s3-dist-cp`, so a `command-runner.jar` step whose
  first argument is `s3-dist-cp`, the Release Guide's form, runs Floci's own program instead, through
  `spark-submit` in the step's container, copying through Hadoop's file systems: `--src` and `--dest` take
  S3 paths in Floci's S3, the cluster's HDFS (`hdfs:///output`, or a path without a scheme) or a file of
  the container, a source folder's files keeping their folders under `--dest`. It takes the Release
  Guide's options, `--name=value` or `--name value`, and `-D property=value`. `--srcPattern` and
  `--groupBy` match the whole source path, as Python regular expressions, which share Java's common
  syntax. `--groupBy` concatenates the files whose groups give the same name, which is the groups' text,
  into the folder of the first of them, and refuses a regular expression with no group, as S3DistCp does;
  `--targetSize` breaks a group larger than it into parts named with a number before the extension.
  `--outputCodec` (`gzip`, `gz`, `lzo`, `lzop`, `snappy`, or `none` to decompress) decompresses each
  source by its own extension and replaces that extension with the codec's; without it a file's
  compression stays as it is, and a group keeps the compression its files share, named with that codec's
  extension, or has none when they differ, each file decompressed so that the group is one stream.
  `--deleteOnSuccess` deletes the copied files, but not their folders, once
  all are copied. `--outputManifest` writes gzipped JSON lines (`path`, `baseName`, `srcDir`, `size`) to
  `--dest`; `--previousManifest` leaves out the files it names by `baseName`, and fails the step when it
  is not there unless `--requirePreviousManifest` is `false` (`=false` or `false` after it);
  `--copyFromManifest` copies the files it names. `--srcPrefixesFile` copies the files under each of its
  lines instead of listing `--src`, a line ending in `/` naming that folder alone and any other a prefix as
  S3 lists one (`logs/day` takes in `logs/day-old/`).
  `--s3ServerSideEncryption`, `--storageClass`, `--disableMultipartUpload` and
  `--multipartUploadChunkSize` set S3A's matching settings; `--s3Endpoint` is ignored, as S3 is Floci's. A
  bucket name with an underscore fails the step, as S3DistCp "does not support" one, and so does a copy
  Hadoop fails, leaving what was copied, as S3DistCp does. `--appendToLastFile` puts the new data after
  what a destination file holds, through a copy renamed over it, on every file system, as S3 cannot append
  in place. The copy has a name of its own and goes if the writing fails; the file steps
  aside, under a name of its own too, until the copy has taken its place, and comes back if it cannot, so a
  failed append leaves it as it was. A copy that would write two files to the same path, the manifest included
  (`a.log` and `a.log.gz` with `--outputCodec=gzip`, say), a file over one of its own sources, as with the
  same `--src` and `--dest`, a file outside `--dest`, through a `..` in a manifest's `baseName` or in
  `--outputManifest`, or a file with no name, from a `--groupBy` whose groups matched nothing, say, fails
  before it writes anything. A step's log has one line saying what was copied.
  Floci's own readings, as no source says: the grouped file's folder, `--numberFiles` putting the number
  straight before the file's name, a group's compression without `--outputCodec`, and failing a copy that
  would write over its own output or source, or outside `--dest`.
* **HTTPS**: with [TLS](../configuration/tls.md) on, each step's container, and the bootstrap actions'
  one, also gets Floci's CA bundle as a Java trust store, which every JVM in it uses, as an
  [EMR Serverless job run](emr-serverless.md#running-spark-job-runs)'s do, so Java code reaches Floci
  over HTTPS too, and through AWS's own endpoint names with `FLOCI_DNS_SPOOF_AWS_ENDPOINTS`.
* **Bootstrap actions**: a cluster with `BootstrapActions` is `BOOTSTRAPPING` until they have run, one
  after the other, in one container of the release's image (with Hive added for a cluster with Hive, see
  **Hive steps**), whatever the second half of
  `cluster-startup-delay-seconds`. Each action's script is read from Floci's S3 (an `s3n://` or `s3a://`
  path names the same bucket, and another path is the image's own) and runs with its `Args` in
  `/home/hadoop`, with the credentials of the cluster's `JobFlowRole` instance profile, as a step would.
  "Bootstrap actions execute as the Hadoop user by default", and `sudo` gives them root, but the image
  has no `sudo`: an action runs as root, with a `sudo` that runs its command as it is, and the `aws` a step has
  (see **Commands and scripts**), and what it leaves
  in `/home/hadoop` is the `hadoop` user's. Once every action has succeeded, the container is kept as an
  image named after the cluster, which its steps run in, so that what the actions installed or wrote is
  there for each of them; the image goes once the cluster has ended and its last step is done. An action
  that exits with another code than 0 ends the cluster: it cancels its steps and goes `TERMINATING`, then
  `TERMINATED_WITH_ERRORS`, with the reason `BOOTSTRAP_FAILURE` and AWS's message "On the master instance
  (i-00000000000000001), bootstrap action 1 returned a non-zero return code", the instance as
  `ListInstances` gives the master. A script that cannot be read ends it the same way, in Floci's own
  words, and a bootstrap that cannot run at all, an image that cannot be pulled say, with
  `INTERNAL_ERROR`. `TerminateJobFlows` stops the actions at once, and a cluster Floci was bootstrapping
  when it stopped ends with `INTERNAL_ERROR` once Floci is back. With a `LogUri`, each action's output
  goes to `stdout.gz` and `stderr.gz` under `<LogUri>/<cluster-id>/node/<instance-id>/bootstrap-actions/<n>/`,
  as the Management Guide's bootstrap failure pages give the folder. Bootstrap actions "run on cluster after
  Amazon EMR launches the instance", on each node: where a cluster's core and task nodes run in containers of their
  own (see **YARN**, and **Trino** for a cluster with Trino alone), each runs them too, in a container of its own
  beside the primary node's, as that node, its files saying so (see **Node files**), its instance metadata its own
  (see **Instance metadata**), its output under its own instance id, and is kept as the image that node runs from, so
  it holds what its own actions installed, or, on a node that runs a Trino worker alone, as the image its worker
  copies its password authenticator's files from. A node a
  resize adds runs them before it starts, as "If you add nodes to a running cluster, bootstrap actions also run on
  those nodes in the same way", and one that leaves keeps its image only until the cluster ends, so one added again
  runs them again; a bootstrap that cannot run for the nodes a resize adds ends the cluster with `INTERNAL_ERROR`, as
  at its start. The nodes' bootstraps stop as the cluster ends, or as the primary node's actions fail. AWS
  terminates a node whose action fails, and "If too many instances fail their bootstrap actions, then Amazon EMR
  terminates the cluster. If just a few instances fail, Amazon EMR attempts to reallocate the failed instances and
  continue", with no number given: Floci runs a node's actions again once, in a fresh container, and a second failure
  ends the cluster with `BOOTSTRAP_FAILURE` and, as no source gives AWS's words or an error code for a core or task
  node, a message of Floci's after the primary node's, "On the core instance (i-00000000000000002), bootstrap action 1
  returned a non-zero return code", with no `ErrorDetails`. Elsewhere the actions run once, as on the primary node, and
  every node runs from the image they leave. Shutdown actions do not run. A cluster a failed action ended has a
  `Status.ErrorDetails` entry in `DescribeCluster` and
  `ListClusters`, with the code and `ErrorData` keys of the Management Guide's error code pages:
  `BOOTSTRAP_FAILURE_PRIMARY_WITH_NON_ZERO_CODE` with `primary-instance-id`, `bootstrap-action`, `return-code`,
  `amazon-s3-path` and `public-doc` for an action that exits with another code than 0, and
  `BOOTSTRAP_FAILURE_BA_DOWNLOAD_FAILED_PRIMARY` with the same but `return-code` for a script that cannot be read.
  `ErrorData` is a list of maps, and no source shows how AWS spreads the keys over them: Floci gives one map holding
  them all. `ErrorMessage` is the reason's message and the error code's page, in Floci's words, as AWS advises
  against parsing that text. A cluster that ends with `INTERNAL_ERROR` has no `ErrorDetails`.
* **Node files**: an EMR node's `/mnt/var/lib/info/instance.json` says whether it is the primary node, in its
  `isMaster`, which the Management Guide's bootstrap action reads (`grep isMaster /mnt/var/lib/info/instance.json |
  grep false` on any other node), and its `/mnt/var/lib/instance-controller/extraInstanceData.json` gives its
  `instanceRole`, which AWS's Knowledge Center reads with `jq` and compares, lowercased, with `master`, `core` and
  `task`. AWS documents nothing else in either file, so Floci writes those two fields alone: `{"isMaster": true}` and
  `{"instanceRole": "MASTER"}` in the bootstrap actions' container and each step's, which run as on the primary node,
  and in the primary node's own, and `false` with `CORE` or `TASK` in each core or task node's, the roles as the API's
  `InstanceRoleType` names them, and in each core or task node's bootstrap container its own (see **Bootstrap
  actions**). Files that cannot be written fail the bootstrap, the step or the node they are for.
* **States**: a step is `RUNNING` from when it starts until its driver or command exits; `step-duration-seconds`
  does not apply. The first step of a release also waits while its image is pulled (3.5 to 4.3 GB
  unpacked; see [`floci.docker.image-pull-timeout-seconds`](../configuration/docker.md)). It is then
  `COMPLETED` on exit code 0, and `FAILED` otherwise. A `FAILED` step's `Status.FailureDetails` has the `Reason`
  "Unknown Error", which the API reference says EMR gives when it cannot find the root cause, and a
  `Message` in Floci's own words, such as "The Spark driver exited with code 1." or "The step's command
  exited with code 1.".
* **ActionOnFailure**: a failed step's action is taken as the API reference and the Management Guide's
  termination protection table give it. `CONTINUE` runs the next step. `TERMINATE_CLUSTER` (or
  `TERMINATE_JOB_FLOW`) ends the cluster, unless it waits after its steps
  (`KeepJobFlowAliveWhenNoSteps`) and is termination protected, when it goes on. `CANCEL_AND_WAIT`
  cancels the `PENDING` steps and leaves the cluster `WAITING`, or ends it when it is set to end after
  its steps. A cluster a step failure ends cancels its other steps and goes `TERMINATING`, then
  `TERMINATED_WITH_ERRORS`, with the reason `STEP_FAILURE` and the message "Shut down as step failed".
  While `StepConcurrencyLevel` is above 1 no action is taken, and with level 1 and other steps still
  running, a `CANCEL_PENDING` one among them, `CANCEL_AND_WAIT` is not either, as the guide says.
* **Cancelling**: `CancelSteps` on a `RUNNING` step, and `TerminateJobFlows`, stop its driver at once; a
  cancelled step takes no `ActionOnFailure`. A step Floci was running when it stopped is `FAILED` once
  Floci is back, and its `ActionOnFailure` is taken then; one it was cancelling is `CANCELLED`, in either runner
  mode. Floci's
  shutdown and a state reset stop every driver, then the clusters' HDFS, a step not yet at its driver as if its driver were stopped, and start no other
  step; a driver a hard stop left running is removed when the EMR service
  starts, before any step can start, unless `reconcile-containers-on-startup` is off.
* **What `spark-submit` gets**: the step's arguments, after the `spark-defaults` properties of the
  cluster's `Configurations` and its `core-site` and `spark-hive-site` ones as `spark.hadoop.` settings,
  which Spark's Hadoop configuration, and its Hive client's, take as they would `core-site.xml` and
  `hive-site.xml`, so the Management Guide's `hive.metastore.client.factory.class` for the Glue Data Catalog
  applies; a `spark-hive-site` setting wins over the same one in `core-site`, and a `spark.hadoop.` setting
  in `spark-defaults` over both. `s3://` and `s3a://` paths reach Floci's S3 through S3A, on releases
  before 7.10.0 too, where `s3://` would otherwise be EMRFS, so the application and its files can be read
  from there; the Glue Data Catalog client is pointed at Floci's Glue, with the cluster's account as its
  `hive.metastore.glue.catalogid` (from `emr-7.10.0` the client would otherwise ask STS for it), which a
  `spark-hive-site` one replaces for a Data Catalog in another account; and `hdfs://` paths, and those
  without a scheme, at the cluster's HDFS. The cluster's `spark-log4j2` properties, which "Change values in
  Spark's log4j2.properties file", follow the `log4j2.properties` of the folder a `spark-env` export of
  `SPARK_CONF_DIR` names, else of the image's, in a copy of the step's own, a later key winning, so
  `rootLogger.level` set to `warn` quiets Spark's `INFO` lines. Its `HADOOP_CONF_DIR` is the copy of the
  cluster's Hadoop configuration a command's `hadoop` gets, `mapred-site` included (see **Hadoop streaming
  and MapReduce**). Other classifications (`spark-metrics`, `spark-log4j` for releases before 6.8.0,
  `mapred-env` and the rest) are not applied.
* **A step's `Properties`**: "Java properties that are set when the step runs. You can use these properties
  to pass key-value pairs to your main function", as the API Reference puts it. A custom JAR step's are
  system properties of the JVM its main class runs in, which `System.getProperty` reads, passed to
  `spark-submit` in `SPARK_SUBMIT_OPTS` after any Java options a `spark-env` export puts there, so a step's
  own win. A `command-runner.jar` or `script-runner.jar` step's would be those of the runner's own JVM,
  which Floci has none of, and a JVM's system properties do not pass to a process it starts, so they go
  nowhere. This is Floci's reading, as that sentence is the only source.
* **`spark-env`**: the variables the cluster's `spark-env` exports, in its nested `export` classification,
  are in each step's container environment, `PYSPARK_PYTHON` or `JAVA_HOME` say, replacing any of Floci's
  own with the same name. They are set as given, with no shell expansion of a `$VARIABLE` in
  them, and a command or script sees them too, where EMR writes them in `spark-env.sh`, which only Spark's
  own scripts read. The image's `spark-env.sh` gives `PYSPARK_PYTHON`, `PYSPARK_DRIVER_PYTHON`,
  `SPARK_HOME` and `HADOOP_CONF_DIR` only a default, so the exports win there, but a variable it sets
  outright, such as `AWS_STS_REGIONAL_ENDPOINTS`, keeps the image's value in `spark-submit`.
* **Credentials**: the container gets a session for the step's `ExecutionRoleArn`, or else for the role
  of the cluster's `JobFlowRole` instance profile, when IAM knows it and the profile holds one role,
  and otherwise the account's placeholder credentials, with `AWS_ENDPOINT_URL` pointing at Floci.
* **Instance metadata**: each node of an EMR cluster is an EC2 instance, so any process on it, a bootstrap action, a
  step's command or a Spark executor YARN runs, reads its instance metadata at `http://169.254.169.254`, IMDSv1 and
  IMDSv2. On a cluster with a Docker network of its own (see **Storage**), a relay container on that network holds
  that address, as ECS's credentials endpoint is held, and each of the cluster's containers gets a link-local address
  of its own there, so no container needs privileges; the relay forwards to Floci's EC2 metadata server, which answers
  each as the instance it is: the bootstrap actions and each step's container as the primary node, each core or task
  node's container as that node. Each answers with the instance id, type, private address and name and public name
  `ListInstances` gives it, the cluster's account, the cluster's availability zone, which `DescribeCluster`'s
  `Ec2InstanceAttributes` gives as `Ec2AvailabilityZone` (the one `RunJobFlow`'s `Instances.Placement` names, else the
  Region's first), and the `JobFlowRole` instance profile, whose role's credentials `iam/security-credentials` gives
  when IAM holds the profile with one role. Only the cluster's own containers reach its relay, and the metadata server
  trusts the caller the relay names only from the relays Floci started. A relay that cannot start fails the step that
  would read it, or ends the cluster as bootstrap actions that could not run do. Where the steps share a namespace or
  have none, there is no relay.
  A cluster whose security configuration's `InstanceMetadataServiceConfiguration` sets
  `MinimumInstanceMetadataServiceVersion` 2 allows only IMDSv2: "A value of 2 allows only IMDSv2", and "When you specify
  that IMDSv2 must be used, IMDSv1 no longer works" (Management Guide, "Create a security configuration"), so each of
  its nodes' metadata answers a read without a token with 401, as an EC2 instance whose `HttpTokens` is `required` does.
  That is as the configuration stood when `RunJobFlow` created the cluster; deleting it, or making another of the same
  name, changes nothing for the cluster. `CreateSecurityConfiguration` refuses a `MinimumInstanceMetadataServiceVersion`
  other than 1 or 2 and an `HttpPutResponseHopLimit` outside 1 to 64, each a JSON integer, the guide's bounds, as the
  security configuration calls above say. Floci keeps no hop limit, as a request reaches
  its metadata server through the relay whatever the hops, and an earlier release, on which the guide says "turning off
  IMDSv1 causes cluster startup failure", starts as any other.
* **Output**: the driver's output goes to Floci's log, prefixed `emr:<stepId>`. With a `LogUri` on the
  cluster, its standard output and error also go to Floci's S3 once the step ends, gzipped, as
  `stdout.gz` and `stderr.gz` under `<LogUri>/<cluster-id>/steps/<step-id>/`, the step log folder of the
  Management Guide's "Log locations" (an `s3n://` or `s3a://` `LogUri` names the same bucket). A
  cancelled step's logs hold what its driver wrote until it was stopped. From release 7.11, a step's
  `StepMonitoringConfiguration` sends its logs, and its applications' container logs, to its own `LogUri` instead, as
  its options "take precedence over any cluster-wide logging settings" (Management Guide, "Customizing the log
  location for step log files"), still only on a cluster with a `LogUri`: "If your cluster does not enable cluster
  logging, step logs will not be uploaded to S3 even if you provide a StepMonitoringConfiguration". The guide gives no
  layout under a step's own destination, so it is the cluster's. A node a resize removes while such steps run puts its
  containers' logs at their destination when they share one, and at the cluster's otherwise. `DescribeStep` and
  `ListSteps` give a step's own `LogUri` and `EncryptionKeyArn` back; the logs are not encrypted with the key. Logs
  that cannot be written,
  to a bucket that does not exist say, leave the step as it ended. On a cluster that runs YARN, the logs of its
  applications' containers, a cluster-mode driver's output among them, go gzipped to
  `<LogUri>/<cluster-id>/containers/<application>/<container>/` when a step ends, "Application container logs. The logs
  for each YARN application are stored in these locations", but for the `launch_container.sh` that holds a container's
  credentials. The `controller` and `syslog` logs
  and the other log folders are not written, nothing is copied while a step runs (EMR copies its logs
  every five minutes), and `FailureDetails` has no `LogFile`.
* **Image**: `image-template` names another image, such as a mirror or a dated tag of the release's
  image: `registry.internal/emr-serverless/spark/%s:20250425`, and `hive-image-template` another Hive image:
  `registry.internal/emr-serverless/hive/%s:20250425`. Every cluster's steps need both, the Hive image for the
  cluster's HDFS (see **Storage**), so a mirror sets both, and carries `emr-7.5.0`'s Hive image for an `emr-spark-*`
  release. A release with no EMR Serverless image, or another with no EMR Serverless Hive image, fails its steps
  with "The step could not start: Could not pull image".

### Known limitations

- **No more nodes than `yarn-max-worker-nodes`.** A cluster that names more core and task instances runs that many,
  core nodes first, while `ListInstances` still lists them all. Its core and task nodes offer the same capacity whatever
  their instance type.
- **An instance fleet's unit of capacity is one instance.** Floci does not choose among a fleet's instance types as EMR
  does: `ListInstances` gives each of its instances the first in its `InstanceTypeConfigs`, and its target capacity is
  divided by no `WeightedCapacity`, so it has an instance and a node for each unit.
- **A core group shrunk below the copies HDFS keeps says the count asked for.** Its resize ends once its nodes stop at
  the copies; EMR documents that it does not scale below them, but no error for the request.
- **A new instance group or fleet runs at once.** One `AddInstanceGroups`, `AddInstanceFleet` or managed scaling adds
  to a running cluster is `RUNNING` with every instance it asks for at once, while in the `docker` runner mode its
  nodes take a few seconds to start.
- **No YARN node labels.** An application master can run on any node, as on EMR's 6.x releases by default. EMR's 7.x
  releases label nodes by market type and 5.x's keep application masters on core nodes.
- **An `emr-spark-*` cluster's HDFS and YARN are `emr-7.5.0`'s.** The Release Guide lists both at Hadoop 3.4.2 for
  `emr-spark-8.0.0` and `emr-spark-8.1.0`, and EMR Serverless publishes no image holding them, so the primary node runs
  Hadoop 3.4.0's. Spark and its Hadoop client are the release's own.
- **No YARN in a network namespace the steps share, or with no network.** With `docker-network` set to `host` or
  `container:<id>`, YARN's daemons would listen on every interface of the namespace, and with `none` the steps could not
  reach them, so the cluster's Spark runs in local mode. Its HDFS then takes none of the settings a security
  configuration gives it, nor its PEM certificates, so its block transfers are not encrypted and its web interfaces
  have no TLS, and Floci logs a warning naming the settings.
- **MapReduce and Tez in local mode where there is no YARN.** Only a cluster that runs YARN (see **YARN**) runs them on
  it; on any other, `hadoop-streaming`, a custom JAR's MapReduce and Hive's and Pig's Tez run in the step's
  container.
- **Pig is Apache's 0.18.0, and only with `pig.enabled`.** EMR's 7.x releases ship Pig 0.17.0, whose Apache build is
  for Hadoop 2; no AWS image carries Pig, so Floci downloads Apache's 0.18.0, for Hadoop 3, when it is enabled, and
  runs it on the image's Tez (see **Pig steps**).
- **Trino is the Trino project's build, started after the cluster is up, and only with `trino.enabled`.** EMR ships its
  own `-amzn` builds; Floci runs the Trino project's image of the same version (see **Trino**), so a connector that
  image has no plugin for stops Trino, with what it logged, and the step. Floci starts it in the background as the
  cluster becomes ready, so the cluster is `WAITING` before Trino answers, where EMR's runs once the cluster is up, and
  a client meanwhile gets a `503`. Its `trino-connector-*`, `trino-config`, `trino-node`, `trino-log`, `trino-env`,
  `trino-exchange-manager` and `trino-password-authenticator` classifications apply. EMR serves Trino over HTTPS on
  port 8446 with a security configuration's in-transit encryption, which its LDAP guide has password authentication
  need; Floci does so with `PEM` certificates (see **Trino**), so without them Trino takes a password only through
  Floci with its TLS on, and a step's `trino-cli`, over plain HTTP, gets Trino's `403` once Trino takes passwords. With
  `docker-network` set to `host`, `container:<id>` or `none` it does not run, as the metastore service does not.
- **Presto is the Presto project's PrestoDB, only with `presto.enabled`, and takes no password.** As for Trino, EMR
  ships its own `-amzn` builds and Floci runs the project's image of the same version, started in the background as the
  cluster becomes ready (see **Presto**). PrestoDB authenticates a client only over its own HTTPS, where it refuses its
  own nodes' calls to each other, which it has no credentials for, and lets every request in over HTTP, Floci's TLS
  included, so a cluster whose `presto-config` sets `http-server.authentication.type` runs no PrestoDB at all.
- **HBase is Apache's build, with only some of its configuration applied.** EMR ships its own `-amzn` builds; Floci
  downloads Apache's HBase 2.6.4 and ZooKeeper 3.9.3 for every release (see **HBase**), which runs on S3 only from
  `emr-6.15.0`. Of the `hbase` classification only `hbase.emr.storageMode` is applied, so read replicas and EMR WAL are
  not; `hbase-policy`, `hbase-metrics` and `zookeeper-logback` are not applied, HBase's REST and Thrift servers do not
  run, and a cluster whose `Applications` name ZooKeeper without HBase runs no ZooKeeper.
- **Phoenix is Apache's build, with only some of its configuration applied.** Floci downloads Apache's Phoenix 5.3.0
  and Query Server 6.0.0 for every release (see **Phoenix**), where EMR ships each release's own. `phoenix-metrics`
  and `phoenix-hbase-metrics` are not applied, nor is `phoenix-log4j`, which releases before `emr-6.8.0` name, as
  Floci's Phoenix logs through Log4j 2. There is no `phoenix-connectors`, Phoenix's Spark connector, which Apache
  publishes no binary of. Floci starts the Query Server with a launcher of its own, not Phoenix's `queryserver.py`.
  Other clients a step runs reach the Query Server by the primary node's name, as only `sqlline-thin.py` maps
  `localhost` to it.
- **Livy is Apache's 0.8.0 build, in a container of its own, and only with `livy.enabled`.** Floci downloads Apache's
  Livy 0.8.0-incubating for every release (see **Livy**), where EMR ships each release's own, and runs none on a
  release of the AWS runtime for Apache Spark, whose Spark's Scala this build is not for. Its container shares the
  primary node's network, so a step reaches it at the primary node's name and port 8998, but not at `localhost`, as a
  Floci step runs in a container of its own rather than on the node. `livy-log4j2` is not applied, as Apache's Livy logs
  through Log4j 1, where `livy-log4j` is.
- **Zeppelin is Apache's 0.11.1 build, in a container of its own, and only with `zeppelin.enabled`.** Floci downloads
  Apache's Zeppelin 0.11.1 for every release (see **Zeppelin**), where EMR ships each release's own, and runs none on
  a release of the AWS runtime for Apache Spark, whose applications do not include Zeppelin. Its container shares the
  primary node's network, so a step reaches it at the primary node's name and port 8890, but not at `localhost`, as a
  Floci step runs in a container of its own rather than on the node. Its interpreters are those of Apache's build with
  the Spark interpreter, without R, Flink and InfluxDB, so there is no `%sh`, `%jdbc`, `%livy` or `%flink`. Its
  notebooks and interpreter settings are kept in the server's container, and go when it stops, with its cluster's end or
  Floci's. Without in-transit encryption from `emr-7.3.0` the server serves plain HTTP, as EMR's does, so a client
  reaches it over HTTPS only through Floci with its TLS on. An `emr-5.36.2` cluster runs none, its Spark 2.4.8 being
  older than Zeppelin 0.11.1 takes. Floci gives up a request the
  server sends nothing back to for a minute with a `502`, as for the other application interfaces it carries, so a
  paragraph run with `POST /api/notebook/run/<note>/<paragraph>`, which answers once the paragraph has ended, is cut off
  when it runs longer; `POST /api/notebook/job/<note>/<paragraph>` runs it without waiting.
- **Oozie is Apache Bigtop's 5.2.1 build, on Java 8, in a container of its own, and only with `oozie.enabled`.** Floci
  downloads Bigtop's Oozie for every release (see **Oozie**), where EMR ships each release's own build, and runs it on
  Java 8, so an `oozie-env` that exports a Java 17 `JAVA_HOME`, as EMR's own runs on, stops the server. Its container
  shares the primary node's network, so a step reaches it at the primary node's name and port 11000, or 11443 over
  HTTPS, but not at `localhost`, as a Floci step runs in a container of its own rather than on the node. Its database is
  Derby in the server's container, and goes with its workflows' records when the server stops, with its cluster's end or
  Floci's; the sharelib stays in the cluster's HDFS. Its sharelib's Spark is the cluster's, which the Spark action of
  Bigtop's Oozie, built for Spark 3.2, runs; the Hive, Hive 2, HCatalog, Pig and Sqoop actions have the cluster's jars
  where its image has them. Without in-transit encryption from `emr-7.3.0` the server serves plain HTTP, as EMR's does,
  so a client reaches it over HTTPS only through Floci with its TLS on. Over HTTPS, Bigtop's `oozie` command has no
  `--insecure`, which EMR's client has from `emr-7.3.0` (OOZIE-3674), so a step's `oozie` command trusts the cluster's
  certificate through Java's own settings, an `OOZIE_CLIENT_OPTS` whose `-Djavax.net.ssl.trustStore` and
  `-Djavax.net.ssl.trustStorePassword` name the trust store and its password the node's `ssl-client.xml` names; and the
  server reads no `oozie.https.keystore.type` or `oozie.https.truststore.type`, which EMR's reads from that release
  (OOZIE-3677), so a key store of the cluster's own is a JKS one. An `emr-5.36.2` cluster runs none, its Hadoop 2.10.1
  being older than Bigtop's Oozie runs on.
- **Hue runs from the Hue project's image, beside the primary node, and only with `hue.enabled`.** Its database is
  SQLite, in a volume of the cluster's, where EMR's is MySQL on the primary node, so its users and saved documents
  stay while the cluster does and go when it ends. Its container starts as root, to give that volume to the image's
  `hue` user, then runs Hue as that user. Its S3 browser signs with the credentials Floci writes into Hue's
  settings as Hue starts, a session of the instance profile's role or else the account's credentials, and reaches
  Floci's S3 through Floci as its HTTP proxy. Hue reads a `hive-site.xml` with `hive.server2.use.SSL` alone, where the
  cluster's HiveServer2 serves TLS, in the folder its `hue-ini`'s `beeswax` `hive_conf_dir` names, else
  `/etc/hive/conf`, and none elsewhere, where EMR's reads the primary node's whole, so a cluster's `hive-site` that
  changes HiveServer2's authentication or transport leaves Hue's Hive editor on Hive's defaults. The image is built for
  amd64 alone, so an arm64 Docker host runs it emulated. Without in-transit encryption from `emr-7.4.0` it serves
  plain HTTP, as EMR's does, and a browser reaches it over HTTPS only through Floci with its TLS on.
- **Flink runs only from AWS's EMR on EKS image, and only with `flink.enabled`.** The image is the release's own Flink,
  but a release without one, `emr-5.36.2` and the `emr-spark-*` releases, runs no Flink. Each JobManager takes a
  2048 MB YARN container and YARN gives application masters half of what its NodeManagers offer, so on a cluster of one
  node a session leaves no room for a per-job application beside it; a second core node, or a larger
  `FLOCI_SERVICES_EMR_YARN_NODE_MEMORY_MB`, makes room.
- **Tez's intermediate data is not compressed on YARN.** The images name the LZO codec for it, whose native library they
  lack, so Floci turns that compression off, which a `tez-site` classification can turn back on with a codec they have.
- **No Hive metastore service in a network namespace the steps share.** With `docker-network` set to `host` or
  `container:<id>`, the primary node runs HDFS but not Hive's metastore service: Hive 3's has no setting for the
  address it listens on, so it would serve its tables, and the files under them, on every interface of the
  namespace, the host's own for `host`. Hive steps there keep an embedded Derby database in the cluster's `/mnt`, so
  only one Hive step at a time can use it, and Spark steps see a Hive step's tables only through the Glue Data
  Catalog. On a cluster's own network, the default, the service runs (see **Storage** and **Hive steps**).
- **HiveServer2 is reached from inside the cluster alone.** Its Thrift service is binary, which no HTTP route of
  Floci's carries, so no host of Floci's serves it to a JDBC client outside the cluster, which on AWS connects through
  an SSH tunnel to the primary node; its web UI, "running by default" on 10002 (`hive.server2.webui.port`), is not
  served either. Where YARN does not run, with `docker-network` set to `host`, `container:<id>` or `none`, it does not
  run, as the metastore service it shares with Hive steps does not, nor with IAM enforcement on (see
  **HiveServer2**). Floci starts it as the cluster becomes ready and does not wait for it to listen, as for its other
  servers, so a step the cluster runs at once may find it not listening yet. Its own log stays in its container, as a
  Hive step's Hive's does.
- **In the `immediate` mode, only steps, notebook executions and sessions keep a cluster busy.** No node runs there,
  so for its `AutoTerminationPolicy` nothing on one counts: YARN applications, HDFS use, application UIs in use and
  `/emr/metricscollector/isbusy` count in the `docker` mode alone.

## CloudWatch metrics {#cloudwatch-metrics}

Floci publishes the `AWS/ElasticMapReduce` metrics of every `RUNNING` or `WAITING` cluster to CloudWatch every five
minutes, on the single `JobFlowId` dimension, the cluster's id, as the Management Guide's "Metrics reported by Amazon
EMR in CloudWatch" lists them for Hadoop 2.x: "All Amazon EMR clusters automatically send metrics in five-minute
intervals." Each datapoint is published as its five minutes end and stamped with their start, so a five-minute
statistic puts it in the period it stands for. Alarms, `GetMetricData`, `GetMetricStatistics` and `ListMetrics` see
them with no `PutMetricData`, and OTel enrichment republishes those its page lists for `AWS::EMR::Cluster`.
Publication stops when `FLOCI_SERVICES_EMR_CLOUDWATCH_METRICS_ENABLED` is `false` or the CloudWatch Metrics service is
disabled.

`IsIdle` and the node counts come from what Floci knows of the cluster, in either runner mode. The YARN, HDFS and
MapReduce metrics come from the cluster's primary node in the `docker` mode, while it runs: its ResourceManager, its
NameNode's `FSNamesystem` and its MapReduce JobHistory server. In the `docker` mode, a cluster whose node is not up, or
does not answer, has no datapoints for those five minutes, not even `IsIdle`: "If a cluster becomes unreachable, no
metrics are reported until the cluster becomes available again." Five minutes whose MapReduce jobs' counters cannot all
be read, as one fails or reading them takes over 40 seconds, have no `S3Bytes*` or `HDFSBytes*` datapoints.

| Metric | Unit | Value |
|---|---|---|
| `IsIdle` | `None` | `0` while a step runs, a notebook execution or a session has not ended, or YARN has an application pending or running; `1` otherwise |
| `CoreNodesRunning`, `CoreNodesPending` | `Count` | The core instance group's running nodes, and its requested ones not yet running; only for a cluster of instance groups |
| `TaskNodesRunning`, `TaskNodesPending` | `Count` | The same over the task instance groups, where there is one |
| `MultiMasterInstanceGroupNodesRunning`, `MultiMasterInstanceGroupNodesRequested`, `MultiMasterInstanceGroupNodesRunningPercentage` | `Count`, `Count`, `Percent` | The primary instance group's running and requested nodes, and the first as a percentage of the second; only with more than one primary node |
| `AppsPending`, `AppsRunning` | `Count` | YARN's applications pending and running |
| `AppsSubmitted`, `AppsCompleted`, `AppsFailed`, `AppsKilled` | `Count` | The applications submitted in the five minutes, and those that ended in them `FINISHED`, `FAILED` or `KILLED` |
| `ContainerAllocated`, `ContainerReserved`, `ContainerPending` | `Count` | YARN's containers allocated, reserved and pending |
| `ContainerPendingRatio` | `Count` | `ContainerPending / ContainerAllocated`, or `ContainerPending` when none is allocated |
| `MRTotalNodes`, `MRActiveNodes`, `MRLostNodes`, `MRUnhealthyNodes`, `MRDecommissionedNodes`, `MRRebootedNodes` | `Count` | YARN's nodes: total, active, lost, unhealthy, decommissioned and rebooted |
| `MemoryTotalMB`, `MemoryReservedMB`, `MemoryAvailableMB`, `MemoryAllocatedMB` | `Count` | YARN's memory, in MB |
| `YARNMemoryAvailablePercentage` | `Percent` | `MemoryAvailableMB / MemoryTotalMB`, `0` when there is none |
| `S3BytesRead`, `S3BytesWritten`, `HDFSBytesRead`, `HDFSBytesWritten` | `Count` | The bytes the MapReduce jobs that finished in the five minutes read and wrote, by their `s3`, `s3a` and `s3n` counters for S3 |
| `HDFSUtilization` | `Percent` | HDFS's capacity in use |
| `LiveDataNodes` | `Percent` | The live DataNodes, of those the NameNode knows, live or dead |
| `MissingBlocks`, `CorruptBlocks`, `PendingDeletionBlocks`, `UnderReplicatedBlocks`, `DfsPendingReplicationBlocks`, `TotalLoad` | `Count` | The NameNode's `MissingBlocks`, `CorruptBlocks`, `PendingDeletionBlocks`, `UnderReplicatedBlocks`, `PendingReplicationBlocks` and `TotalLoad` |
| `CapacityRemainingGB` | `Count` | HDFS's remaining capacity, in GB |

The cluster capacity metrics "are only available when managed scaling or auto-termination is enabled", and Floci
publishes them in the same five minutes for a cluster with a `ManagedScalingPolicy`, or an `AutoTerminationPolicy` its
release has, and each minute instead where its release has managed scaling, as below. A cluster of instance fleets
has them in units (`TotalUnitsRequested` and the rest), and one of instance groups in nodes (`TotalNodesRequested`), or
in vCPUs (`TotalVCPURequested`) where its `ManagedScalingPolicy`'s `UnitType` is `VCPU`.

| Metric | Unit | Value |
|---|---|---|
| `TotalUnitsRequested`, `TotalNodesRequested`, `TotalVCPURequested` | `Count` | The capacity the core and task nodes are to have: the fleets' target On-Demand and Spot capacities, or the groups' requested nodes, or their vCPUs |
| `TotalUnitsRunning`, `TotalNodesRunning`, `TotalVCPURunning` | `Count` | The capacity the core and task nodes have: the fleets' provisioned capacities, or the groups' running nodes, or their vCPUs |
| `CoreUnitsRequested`, `CoreNodesRequested`, `CoreVCPURequested`, `CoreUnitsRunning`, `CoreVCPURunning` | `Count` | The same for the core nodes, where the cluster has a core fleet or group; in nodes, the running ones are `CoreNodesRunning` |
| `TaskUnitsRequested`, `TaskNodesRequested`, `TaskVCPURequested`, `TaskUnitsRunning`, `TaskVCPURunning` | `Count` | The same for the task nodes, where the cluster has a task fleet or group; in nodes, the running ones are `TaskNodesRunning` |

A cluster with a `ManagedScalingPolicy` its release has in its Region, other than one with Trino alone (see [Cluster
lifecycle](#cluster-lifecycle)), has its capacity metrics, and the usage metrics the Management Guide's "Understanding
managed scaling metrics" lists as "published at a higher resolution with data at a one-minute granularity when managed
scaling is enabled", each minute: `AppsCompleted`, `AppsPending`, `AppsRunning`, `ContainerAllocated`,
`ContainerPending`, `ContainerPendingRatio`, `HDFSUtilization`, `IsIdle`, `MemoryAvailableMB`, `MRActiveNodes` and
`YARNMemoryAvailablePercentage`, and `CoreNodesRunning` and `TaskNodesRunning` where its capacity is in nodes, as they
are then capacity metrics. Floci reads its primary node for each minute and publishes them at the minute's end, stamped
with its start, `AppsCompleted` counting the applications that ended in it; its other metrics stay at five minutes, and
none is published at both. A node that is not up, or does not answer, leaves that minute without them, and so does a
minute whose read would wait on the last minute's, still not done. This holds with
`FLOCI_SERVICES_EMR_MANAGED_SCALING_ENABLED` off too, which stops only the resizing.

From emr-7.3.0, such a cluster also has, each minute, the resources of its YARN containers and nodes "for the
publishing period", which "Understanding managed scaling metrics" lists as "from the YARN resource manager": four
"Available to release label 7.3.0 and higher" and four from emr-7.5.0. Each is a resource times the minute's 60
seconds, read and published with the minute's other metrics, in the `docker` mode alone, where a node runs YARN.

| Metric | Releases | Unit | Value |
|---|---|---|---|
| `YarnContainersUsedMemoryGBSeconds`, `YarnContainersTotalMemoryGBSeconds` | 7.3.0 and later | `None` | The memory YARN has allocated to its containers, and its total memory, in GB of 1024 MB, times the seconds |
| `YarnContainersUsedVCPUSeconds`, `YarnContainersTotalVCPUSeconds` | 7.5.0 and later | `None` | YARN's virtual cores allocated, and its total, times the seconds |
| `YarnNodesUsedMemoryGBSeconds`, `YarnNodesTotalMemoryGBSeconds` | 7.5.0 and later | `None` | The memory the nodes running NodeManagers use, and the memory Floci gives them, in GB, times the seconds |
| `YarnNodesUsedVCPUSeconds`, `YarnNodesTotalVCPUSeconds` | 7.3.0 and later | `None` | The vCPUs those nodes use, and the virtual cores Floci gives them, times the seconds |

The guide gives each no more than a line ("The consumed container memory * seconds for the publishing period"), so
the rest is Floci's reading. What is consumed of YARN's containers is what YARN allocated them, which is what YARN's
own memory-seconds count ("The amount of memory the application has allocated (megabyte-seconds)"). The nodes are
those running a NodeManager: the core and task nodes, and the primary node where it works too (see [Running
steps](#running-steps)). A node's total is what Floci gives it, `yarn-node-memory-mb` and `yarn-node-vcores`, as it
shares the machine rather than having its instance type's. What it uses is what Docker's stats count of its container,
as `docker stats` shows it: its memory less its inactive page cache, and its CPU time over the machine's, across the
second between two samples taken at the minute's read. A NodeManager in a container reads the whole machine's memory
and CPUs, so its own figures would not tell its node's. A node counts from when its container runs, before its
NodeManager registers with YARN, as the totals include "the time window when yarn is not ready". Neither "GB *
seconds" nor "VCPU * seconds" is a CloudWatch unit, so they have none. The guide's Advanced Scaling page has them
"available for any use case", which Floci reads as any scaling strategy, and draws them in a sample dashboard under a
namespace `AWS_EMR_ManagedResize`, with dimensions no other EMR metric has; Floci keeps them with the managed scaling
metrics page's others, in `AWS/ElasticMapReduce` by `JobFlowId`. A minute where Docker did not sample a node still
running within five seconds, or sampling the nodes failed, has its containers' metrics alone; a node that stopped as it
was sampled is not counted.

A cluster whose `AutoTerminationPolicy` ends it once idle also has auto-termination's two metrics, "emit[ted] ... at a
one-minute granularity when you enable auto-termination using an auto-termination policy". Floci publishes them at the
end of each minute, stamped with its start, from what its auto-termination counts, whatever the five-minute metrics'
node says, as the five-minute read of a node runs apart and does not hold them up. Whether a release has
auto-termination is as the cluster's Region has it ("In the following AWS Regions, Amazon EMR auto-termination is
available with Amazon EMR 6.14.0 and higher"). In the `docker` mode, a waiting cluster with nothing Floci holds in hand
has none until its primary node has answered a look, nor once a look goes unanswered until one is answered again, as
its idle timeout then waits for one too.

| Metric | Unit | Value |
|---|---|---|
| `AutoTerminationIsClusterIdle` | `None` | `0` while a step runs, a notebook execution or a session has not ended, or, in the `docker` mode, the last look auto-termination took at the primary node found it busy; `1` otherwise |
| `TotalNotebookKernels` | `Count` | The notebook executions running on the cluster; from emr-6.4.0, as "This metric is only available for Amazon EMR versions 6.4.0 and later" |

What the guide leaves open is Floci's reading. The applications and bytes are counted over the five minutes, since the
CloudWatch user guide's OTel enrichment page types them as sums with delta temporality, and the others as histograms.
`IsIdle` has the unit `None`, since the guide's "Boolean" is not one of CloudWatch's units, and so does
`AutoTerminationIsClusterIdle`, which the guide gives no unit. `LiveDataNodes` is taken as a share of the DataNodes the
NameNode knows. A publication that comes late, as when the machine sleeps, publishes only the last five minutes that
ended, and the first after Floci starts only five minutes ending in its minute. The capacity totals count the core and
task nodes, as managed scaling's "limit only applies to the core and task nodes". A cluster of instance groups with no
`ManagedScalingPolicy` has its capacity in nodes. The vCPUs of an instance type are those EC2's `DescribeInstanceTypes`
gives as its `DefaultVCpus`, and a cluster with an instance type Floci does not know has no capacity metrics in vCPUs.
The notebook executions running on a cluster stand for its notebook kernels, as Floci runs no EMR Studio Workspace. With
managed scaling, `IsIdle` is published each minute, as the managed scaling metrics' list has it, though its own
description says "This value is checked at five-minute intervals"; each minute has one datapoint per metric, where the
guide speaks of "Additional statistical information ... associated with each one-minute data".

## EventBridge events

Every state a cluster or a step enters is sent to the default EventBridge bus of its Region, in the
account that made the call, as AWS sends it: source `aws.emr`, detail type `EMR Cluster State Change`
or `EMR Step Status Change`, an empty `resources`, and the detail of the EMR Management Guide's
examples. A cluster's detail holds `severity`, `stateChangeReason`, `name`, `clusterId`, `state` and
`message`; a step's holds `severity`, `actionOnFailure`, `stepId`, `name`, `clusterId`, `state` and
`message`. The severity and message are the ones the guide's "Monitoring Amazon EMR events" tables
give each state, with times to the minute (`2026-10-24 09:41 UTC`).

A resize's start and end are sent too, as "You can view events on every resize initiation and completion controlled by
managed scaling": detail type `EMR Instance Group State Change` or `EMR Instance Fleet State Change`, `INFO`, with the
message of the guide's instance group and instance fleet tables, "A resize for instance group ... started at ... It is
resizing from an instance count of 1 to 3." and "The resizing operation for instance group ... is complete. It now has
an instance count of 3. The resize started at ... and took 2 minutes to complete.", and the fleet's with its On-Demand
and Spot capacities. The guide gives no example of their detail; it holds the fields of their EventBridge schemas: a
group's `severity`, `clusterId`, `instanceGroupId`, `instanceGroupType`, `instanceType`, `market`, `bidPrice` (where it
has one), `requestedInstanceCount`, `runningInstanceCount`, `state` and `message`, and a fleet's `severity`,
`clusterId`, `instanceFleetId`, `instanceFleetType`, its target and provisioned On-Demand and Spot capacities, `state`
and `message`. The state is `RESIZING`, then `RUNNING`: the fleet table writes the states before and after a resize as
`WAITING`, which is no instance fleet state in the API, so Floci gives the fleet's own. EventBridge also lists an `EMR
Managed Scaling Action` event, whose detail AWS does not publish; Floci does not send it.

Each change sends its events:

| Change | Events, in order |
|---|---|
| `RunJobFlow` | the cluster `STARTING`, then each step `PENDING` |
| `AddJobFlowSteps` | each step `PENDING` |
| The cluster is ready, or a step completes | the step `COMPLETED`; each step it makes room for `RUNNING`; once none is left, the cluster `WAITING`, or `TERMINATED` with `ALL_STEPS_COMPLETED` when it ends after its steps |
| A step fails (`docker` runner mode) | the step `FAILED`; then as its `ActionOnFailure` goes: as a completed step, or `CANCELLED` for each step it cancels and the cluster `WAITING`, or `CANCELLED` for each step not yet completed and the cluster `TERMINATED_WITH_ERRORS` with `STEP_FAILURE` |
| `TerminateJobFlows` | `CANCELLED` for each step not yet completed; the cluster `TERMINATED` with `USER_REQUEST` once it has been `TERMINATING` for the delay, also when a protected cluster fails the call |
| The cluster has been idle for its `AutoTerminationPolicy`'s idle timeout | the cluster `TERMINATED` with `USER_REQUEST` once it has been `TERMINATING` for the delay |
| `CancelSteps` | `CANCELLED` for each `PENDING` step it cancels; for a `RUNNING` one, `CANCEL_PENDING`, then `CANCELLED` once its driver is gone (at once in the `immediate` runner mode), and `RUNNING` for the step it makes room for |
| `ModifyInstanceGroups`, `ModifyInstanceFleet`, or managed scaling resizing the cluster | each instance group or fleet it changes `RESIZING`, then `RUNNING` once its nodes have followed (at once where none follow) |

A change that falls due between calls, such as a step completing after `step-duration-seconds`, is
made at that time and its events sent then, whether or not anything reads the cluster.

A `STARTING` or `WAITING` cluster's `stateChangeReason` is `{"code":""}`, as in the guide's example,
and a terminated one's carries the reason's code and message, such as
`{"code":"USER_REQUEST","message":"Terminated by user request"}`. `TERMINATED` is `INFO` for
`USER_REQUEST` and `ALL_STEPS_COMPLETED` and `CRITICAL` for any other reason, and
`TERMINATED_WITH_ERRORS` is `CRITICAL`; a `CANCEL_PENDING` or cancelled step is `WARN` and a failed one `ERROR`. The tables have no row for a cluster's `BOOTSTRAPPING`, `RUNNING` or `TERMINATING`, which
send nothing, so a `WAITING` cluster that runs added steps sends `WAITING` again when they are done.
The guide gives two `WAITING` messages without saying when each applies: a cluster that ran steps
reports it "finished running all pending steps", one that did not that it "was created ... and is
ready for use".

Events go out in the order their changes were made, once the call that made them no longer holds the
cluster. A rule's target that calls EMR while an event is delivered, such as one ending the cluster on
its `STARTING` event, has its events sent after the rest of that call's.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_EMR_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_EMR_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish the `AWS/ElasticMapReduce` metrics of every running or waiting cluster every five minutes; see [CloudWatch metrics](#cloudwatch-metrics) |
| `FLOCI_SERVICES_EMR_MANAGED_SCALING_ENABLED` | `true` | Resize the core and task nodes of every running or waiting cluster with a `ManagedScalingPolicy` once a minute, within its limits; see [Cluster lifecycle](#cluster-lifecycle) |
| `FLOCI_SERVICES_EMR_DEFAULT_RELEASE_LABEL` | `emr-7.5.0` | The release label of a cluster created without one; see [Release catalogue](#release-catalogue) |
| `FLOCI_SERVICES_EMR_CLUSTER_STARTUP_DELAY_SECONDS` | `0` | Seconds a new cluster takes to be ready to run steps, the first half `STARTING` and the second `BOOTSTRAPPING`; `0` makes it ready as soon as it is created |
| `FLOCI_SERVICES_EMR_STEP_DURATION_SECONDS` | `0` | Seconds a step stays `RUNNING` before it completes; `0` completes it as soon as it starts |
| `FLOCI_SERVICES_EMR_CLUSTER_TERMINATION_DELAY_SECONDS` | `0` | Seconds a cluster stays `TERMINATING` before it is `TERMINATED`; `0` ends it at once |
| `FLOCI_SERVICES_EMR_RUNNER_MODE` | `immediate` | `immediate` completes steps by time without running anything; `docker` runs each step, each session's Spark Connect server and each notebook execution's notebook in a container, after the cluster's bootstrap actions (see [Running steps](#running-steps), [Running a session's Spark Connect server](#running-a-sessions-spark-connect-server) and [Running a notebook execution's notebook](#running-a-notebook-executions-notebook)) |
| `FLOCI_SERVICES_EMR_DOCKER_NETWORK` | the global default | Docker network for step containers |
| `FLOCI_SERVICES_EMR_IMAGE_TEMPLATE` | `public.ecr.aws/emr-serverless/spark/%s:latest`, or `spark4/` in place of `spark/` for an `emr-spark-*` release | Image for a `docker` step, `%s` standing for the cluster's release label; a mirror sets `FLOCI_SERVICES_EMR_HIVE_IMAGE_TEMPLATE` too |
| `FLOCI_SERVICES_EMR_HIVE_IMAGE_TEMPLATE` | `public.ecr.aws/emr-serverless/hive/%s:latest` | The EMR Serverless Hive image a `docker` cluster takes HDFS and YARN from, and a cluster with Hive takes Hive from, `%s` standing for the cluster's release label, or `emr-7.5.0` for the Hadoop of an `emr-spark-*` release; see [Storage and Hive steps](#running-steps) |
| `FLOCI_SERVICES_EMR_YARN_NODE_MEMORY_MB` | `4096` | The memory a `docker` cluster's NodeManager offers the YARN containers its Spark executors run in (see [Running steps](#running-steps)) |
| `FLOCI_SERVICES_EMR_YARN_NODE_VCORES` | `4` | The virtual cores it offers them |
| `FLOCI_SERVICES_EMR_YARN_MAX_WORKER_NODES` | `4` | The most core and task nodes a `docker` cluster runs as containers of their own, core nodes first; 0 keeps a cluster on its primary node |
| `FLOCI_SERVICES_EMR_PIG_ENABLED` | `false` | Add Apache Pig, downloaded once per release's image, to a `docker` cluster whose `Applications` name Pig, so its Pig steps run (see [Running steps](#running-steps)) |
| `FLOCI_SERVICES_EMR_PIG_URLS` | `https://dlcdn.apache.org/pig/pig-0.18.0/pig-0.18.0.tar.gz,https://archive.apache.org/dist/pig/pig-0.18.0/pig-0.18.0.tar.gz` | Where Floci downloads Pig's binary distribution from, the first that answers; a mirror names its own |
| `FLOCI_SERVICES_EMR_PIG_SHA256` | `6845adb936a3c3bcc71451765953cae4103e410ba2f6c5a47cc9becade0a434a`, `pig-0.18.0.tar.gz`'s | The SHA-256 the download must have; set it with another distribution |
| `FLOCI_SERVICES_EMR_SQOOP_ENABLED` | `false` | Add Apache Sqoop, downloaded once per release's image, to a `docker` cluster that runs YARN, whose `Applications` name Sqoop, of a release up to `emr-7.4.0`, so its Sqoop steps run (see [Running steps](#running-steps)) |
| `FLOCI_SERVICES_EMR_SQOOP_URLS` | `https://archive.apache.org/dist/sqoop/1.4.7/sqoop-1.4.7.bin__hadoop-2.6.0.tar.gz` | Where Floci downloads Sqoop's binary distribution from, the first that answers; a mirror names its own |
| `FLOCI_SERVICES_EMR_SQOOP_SHA512` | `b8330e5a1f8c84b406b9acc9834a53aeea6f8af30b7d4cc973788147796826640f4fbbf6c6da42f3cbd67f66f125c9971a131c4e6aa37e3011225bbf04638426`, `sqoop-1.4.7.bin__hadoop-2.6.0.tar.gz`'s | The SHA-512 the download must have; set it with another distribution |
| `FLOCI_SERVICES_EMR_TRINO_ENABLED` | `false` | Run Trino's coordinator on the primary node of a `docker` cluster whose `Applications` name Trino, and its workers on the core and task nodes, with `trino-cli` for its steps (see [Running steps](#running-steps)) |
| `FLOCI_SERVICES_EMR_TRINO_IMAGE` | `trinodb/trino:%s` | The image Trino runs from, `%s` the Trino version of the cluster's release; one with no `%s` serves every release |
| `FLOCI_SERVICES_EMR_TRINO_MEMORY_MB` | `2048` | The memory of Trino's coordinator's container, in MiB, 80% of which is its heap |
| `FLOCI_SERVICES_EMR_TRINO_MAX_WORKERS` | `4` | The most Trino workers a cluster runs, one on each core or task node Floci runs, core nodes first; 0 runs none, the coordinator then running the queries itself |
| `FLOCI_SERVICES_EMR_TRINO_WORKER_MEMORY_MB` | `2048` | The memory of each Trino worker's container, in MiB, 80% of which is its heap |
| `FLOCI_SERVICES_EMR_PRESTO_ENABLED` | `false` | Run PrestoDB's coordinator on the primary node of a `docker` cluster whose `Applications` name Presto, and its workers on the core and task nodes, with `presto-cli` for its steps (see [Running steps](#running-steps)) |
| `FLOCI_SERVICES_EMR_PRESTO_IMAGE` | `prestodb/presto:%s` | The image PrestoDB runs from, `%s` the Presto version of the cluster's release; one with no `%s` serves every release |
| `FLOCI_SERVICES_EMR_PRESTO_MEMORY_MB` | `2048` | The memory of PrestoDB's coordinator's container, in MiB, 80% of which is its heap |
| `FLOCI_SERVICES_EMR_PRESTO_MAX_WORKERS` | `4` | The most PrestoDB workers a cluster runs, one on each core or task node Floci runs, core nodes first; 0 runs none, the coordinator then running the queries itself |
| `FLOCI_SERVICES_EMR_PRESTO_WORKER_MEMORY_MB` | `2048` | The memory of each PrestoDB worker's container, in MiB, 80% of which is its heap |
| `FLOCI_SERVICES_EMR_HBASE_ENABLED` | `false` | Run Apache HBase, with ZooKeeper, on a `docker` cluster whose `Applications` name HBase: its master and ZooKeeper on the primary node, a region server on each core node (see [Running steps](#running-steps)) |
| `FLOCI_SERVICES_EMR_HBASE_URLS` | `https://archive.apache.org/dist/hbase/2.6.4/hbase-2.6.4-hadoop3-bin.tar.gz` | Where Floci downloads HBase's binary distribution for Hadoop 3 from, the first that answers; a mirror names its own |
| `FLOCI_SERVICES_EMR_HBASE_SHA512` | `eb3af96419b8e10fb5a74c291e7e689b9dfc8b988f92018ba8a7f10939118d8497aa9d966af92806600491394da5c1e3206903f1ebb8f0547ed7d712333570c0`, `hbase-2.6.4-hadoop3-bin.tar.gz`'s | The SHA-512 the HBase download must have; set it with another distribution |
| `FLOCI_SERVICES_EMR_HBASE_ZOOKEEPER_URLS` | `https://archive.apache.org/dist/zookeeper/zookeeper-3.9.3/apache-zookeeper-3.9.3-bin.tar.gz` | Where Floci downloads ZooKeeper's binary distribution from, the first that answers |
| `FLOCI_SERVICES_EMR_HBASE_ZOOKEEPER_SHA512` | `d44d870c1691662efbf1a8baf1859c901b820dc5ff163b36e81beb27b6fbf3cd31b5f1f075697edaaf6d3e7a4cb0cc92f924dcff64b294ef13d535589bdaf143`, `apache-zookeeper-3.9.3-bin.tar.gz`'s | The SHA-512 the ZooKeeper download must have |
| `FLOCI_SERVICES_EMR_PHOENIX_ENABLED` | `false` | Run Apache Phoenix on the HBase of a `docker` cluster whose `Applications` name Phoenix, its Query Server on the primary node, with `FLOCI_SERVICES_EMR_HBASE_ENABLED` on too (see [Running steps](#running-steps)) |
| `FLOCI_SERVICES_EMR_PHOENIX_URLS` | `https://archive.apache.org/dist/phoenix/phoenix-5.3.0/phoenix-hbase-2.6-5.3.0-bin.tar.gz` | Where Floci downloads Phoenix's binary distribution for HBase 2.6 from, the first that answers; a mirror names its own |
| `FLOCI_SERVICES_EMR_PHOENIX_SHA512` | `c46b2af0aa688a5ca3517fe386706532b9e5818f0d6b85d0cd9dbbd2c3353e81093815701a16ee927bb612f6321c2c2c7b785a0a62d353f0837c75ac177286ed`, `phoenix-hbase-2.6-5.3.0-bin.tar.gz`'s | The SHA-512 the Phoenix download must have; set it with another distribution |
| `FLOCI_SERVICES_EMR_PHOENIX_QUERY_SERVER_URLS` | `https://archive.apache.org/dist/phoenix/phoenix-queryserver-6.0.0/phoenix-queryserver-6.0.0-bin.tar.gz` | Where Floci downloads the Phoenix Query Server's binary distribution from, the first that answers |
| `FLOCI_SERVICES_EMR_PHOENIX_QUERY_SERVER_SHA512` | `6e63be6784cd3613719b41c25d6e767c44bcc1d899081d92d49afce7e5e1a7bed4351521f1b385448770a45605ec73ba8af115f4b875d4140aa792142b840d59`, `phoenix-queryserver-6.0.0-bin.tar.gz`'s | The SHA-512 the Query Server download must have |
| `FLOCI_SERVICES_EMR_LIVY_ENABLED` | `false` | Run Apache Livy's server on a `docker` cluster whose `Applications` name Livy or JupyterHub, in a container of its own that shares the cluster's primary node's network, its sessions and batches on the cluster's YARN (see [Running steps](#running-steps)) |
| `FLOCI_SERVICES_EMR_LIVY_URLS` | `https://archive.apache.org/dist/incubator/livy/0.8.0-incubating/apache-livy-0.8.0-incubating_2.12-bin.zip` | Where Floci downloads Livy's binary distribution for Scala 2.12 from, the first that answers; a mirror names its own |
| `FLOCI_SERVICES_EMR_LIVY_SHA512` | `467c977d4c72c67c2f7fa08134b9d0eeb5123b843cba67b5840620dba521e7f8cd532e7ab00b97b3e73cd737658f8937b0fea6e8179242a5f1a6ce29ba7b1d4f`, `apache-livy-0.8.0-incubating_2.12-bin.zip`'s | The SHA-512 the Livy download must have; set it with another distribution |
| `FLOCI_SERVICES_EMR_ZEPPELIN_ENABLED` | `false` | Run Apache Zeppelin's server on a `docker` cluster whose `Applications` name Zeppelin, in a container of its own that shares the cluster's primary node's network, its Spark interpreter on the cluster's YARN (see [Running steps](#running-steps)) |
| `FLOCI_SERVICES_EMR_ZEPPELIN_URLS` | `https://archive.apache.org/dist/zeppelin/zeppelin-0.11.1/zeppelin-0.11.1-bin-netinst.tgz` | Where Floci downloads Zeppelin's binary distribution with the Spark interpreter from, the first that answers; a mirror names its own |
| `FLOCI_SERVICES_EMR_ZEPPELIN_SHA512` | `b4f40e2702c901ab69465e6f3a0ef37bd8148960162de46822d51fabf2a0883e09302bb2b6aa0d91145fdc2228aaca1918757eb15473a2a99d447fa6c317015b`, `zeppelin-0.11.1-bin-netinst.tgz`'s | The SHA-512 the Zeppelin download must have; set it with another distribution |
| `FLOCI_SERVICES_EMR_OOZIE_ENABLED` | `false` | Run Apache Oozie's server, Apache Bigtop's build, on a `docker` cluster whose `Applications` name Oozie, in a container of its own that shares the cluster's primary node's network, its workflows' actions on the cluster's YARN (see [Running steps](#running-steps)); the downloads are about 1.2 GB |
| `FLOCI_SERVICES_EMR_OOZIE_URLS` | `https://s3.amazonaws.com/repos.bigtop.apache.org/releases/3.2.1/rockylinux/8/x86_64/oozie/noarch/oozie-5.2.1-2.el8.noarch.rpm` | Where Floci downloads Bigtop's Oozie server package from, the first that answers; a mirror names its own |
| `FLOCI_SERVICES_EMR_OOZIE_SHA512` | `85f86241345f3a83d1f4f9ffa23928908d93d7cb9a87e0aa85cae784c9975bb7f4c18d8553cbc9b1dc441cf9f2000cc2129fd9fd9ca56763b77b9d3c0297b873`, `oozie-5.2.1-2.el8.noarch.rpm`'s | The SHA-512 the server package must have; set it with another package |
| `FLOCI_SERVICES_EMR_OOZIE_CLIENT_URLS` | `https://s3.amazonaws.com/repos.bigtop.apache.org/releases/3.2.1/rockylinux/8/x86_64/oozie/noarch/oozie-client-5.2.1-2.el8.noarch.rpm` | Where Floci downloads Bigtop's Oozie client package from, the first that answers |
| `FLOCI_SERVICES_EMR_OOZIE_CLIENT_SHA512` | `47df2f0b4346bf5ab91749027f608112586a7bd12ca5bd1cdae238581a7fee14fb41e62e59ef802340fa023ddca96a55b35837b58b7ef2ebf7f3f719e566becc`, `oozie-client-5.2.1-2.el8.noarch.rpm`'s | The SHA-512 the client package must have; set it with another package |
| `FLOCI_SERVICES_EMR_HUE_ENABLED` | `false` | Run Hue, from the Hue project's image, beside the primary node of a `docker` cluster whose `Applications` name Hue, its file and job browsers on the cluster's HDFS and YARN and its S3 browser on Floci's S3 (see [Running steps](#running-steps)); the image is about 600 MB |
| `FLOCI_SERVICES_EMR_HUE_IMAGE` | `gethue/hue:%s` | The image Hue runs from, `%s` the Hue version of the cluster's release; one with no `%s` serves every release. Floci starts it as root and runs its `startup.sh` as its `hue` user with `runuser`, as the Hue project's images have both |
| `FLOCI_SERVICES_EMR_HUE_MEMORY_MB` | `1024` | The memory of Hue's container, in MiB |
| `FLOCI_SERVICES_EMR_JUPYTERHUB_ENABLED` | `false` | Run JupyterHub, from the Jupyter project's image with Sparkmagic added, beside the primary node of a `docker` cluster whose `Applications` name JupyterHub, its Sparkmagic kernels on the cluster's Livy (see [Running steps](#running-steps)); the image is about 890 MB, and Floci's install adds about a minute to its first cluster's start |
| `FLOCI_SERVICES_EMR_JUPYTERHUB_IMAGE` | `jupyter/scipy-notebook:hub-%s` | The image JupyterHub runs from, `%s` the JupyterHub version of the cluster's release; one with no `%s` serves every release. Floci adds Sparkmagic to its default only; another image runs as it is, and needs JupyterHub, Sparkmagic, PAM, `openssl` and a `jovyan` user. Floci starts it as root |
| `FLOCI_SERVICES_EMR_JUPYTERHUB_MEMORY_MB` | `2048` | The memory of JupyterHub's container, in MiB, its users' notebook servers and kernels included |
| `FLOCI_SERVICES_EMR_FLINK_ENABLED` | `false` | Add EMR's Flink, from AWS's EMR on EKS image of the cluster's release, to a `docker` cluster whose `Applications` name Flink, so its Flink steps run on its YARN (see [Running steps](#running-steps)) |
| `FLOCI_SERVICES_EMR_FLINK_IMAGE_TEMPLATE` | `public.ecr.aws/emr-on-eks/flink/%s-flink:latest` | The image Floci copies Flink from, `%s` standing for the cluster's release label; a mirror names its own |
| `FLOCI_SERVICES_EMR_RECONCILE_CONTAINERS_ON_STARTUP` | `true` | Remove the step drivers and bootstrap containers a previous run of this Floci left on the Docker daemon, and the images bootstrap actions left for clusters that are gone or have ended, but for those of [another data directory](../configuration/docker.md#several-data-directories-on-one-port), when the EMR service starts; turn it off when two Floci instances share a daemon with the same port and no resource namespace |

## Release catalogue

`ListReleaseLabels`, `DescribeReleaseLabel` and `ListSupportedInstanceTypes` read a curated catalogue,
not AWS's full list: every `emr-7.x` release, `emr-7.0.0` to `emr-7.14.0` (`emr-7.5.0` is Floci's
default), then `emr-6.15.0`, `emr-6.14.0` and `emr-5.36.2`, and the AWS runtime for Apache Spark's
`emr-spark-8.0.0`, `emr-spark-8.1.0` and `emr-spark-8.2.0`. Each release's applications and versions
come from its page in the Amazon EMR Release Guide. Names are spelled as that page's list of
applications spells them, which is how AWS answers them (`Spark`, `HBase`, `ZooKeeper`), with `Trino`
for "Trino (PrestoSQL)". Versions drop AWS's `-amzn-N` build suffix, as the API gives "the concise
version of the application". Each release has the two most recent Amazon Linux releases its page lists;
the `emr-7.14.0`, `emr-spark-8.1.0` and `emr-spark-8.2.0` pages list none, so those report none. A
`floci.services.emr.default-release-label` outside the catalogue is still listed, with no applications.

`ListReleaseLabels` lists the numbered releases newest first, as AWS does. The `emr-spark-*` releases
come after them, oldest first, as AWS answered for that family; where AWS puts them among the numbered
releases is not recorded. It filters by `Prefix` (such as `emr-6`) and `Application` (`spark` or
`spark@3.4.1`, matched without regard to case) and pages with `MaxResults` (1 to 100) / `NextToken`; a
token only works with the filters it was issued for. `DescribeReleaseLabel` answers every application
at once, since AWS reserves its `MaxResults` and `NextToken` for future use, and describes the first
release listed, `emr-7.14.0`, when given no label. `ListSupportedInstanceTypes` reports common
families (c5, m5, m5d, m6g, r5, r6g) with their EC2 sizes.

An unknown release label is `InvalidRequestException` in AWS's recorded wording, which differs between
the two operations. `DescribeReleaseLabel` answers "The release label isn't valid." with `ErrorCode`
`InvalidInputParameter`. `ListSupportedInstanceTypes` names the label, as in "The supplied release label
is invalid: emr-1.0.0.", with `ErrorCode` `INVALID_RELEASE_LABEL`, and a missing one reads `null`. A bad token
or an out-of-range `MaxResults` is `InvalidRequestException` too. `RunJobFlow` does not check its
release label or instance types against the catalogue.

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a cluster
CLUSTER_ID=$(aws emr run-job-flow \
  --name "demo-cluster" \
  --release-label emr-7.0.0 \
  --instances KeepJobFlowAliveWhenNoSteps=true,InstanceGroups='[{InstanceCount=1,InstanceGroupType=MASTER,InstanceType=m5.xlarge}]' \
  --query 'JobFlowId' --output text)

# Inspect it
aws emr describe-cluster --cluster-id "$CLUSTER_ID"
aws emr list-clusters

# Add a step
aws emr add-steps --cluster-id "$CLUSTER_ID" \
  --steps Type=CUSTOM_JAR,Name=demo,Jar=command-runner.jar,Args=[echo,hello]

# Terminate
aws emr terminate-clusters --cluster-ids "$CLUSTER_ID"
```

`aws emr add-steps --execution-role-arn` applies the role to every step in that request.
`RunJobFlow` also applies `StepExecutionRoleArn` to its initial steps. `describe-step`
includes `ExecutionRoleArn` for those steps; `list-steps` returns step summaries without it.
