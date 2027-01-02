# EventBridge Scheduler

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/`

## Supported Actions

| Action | Method | Path | Description |
|---|---|---|---|
| `CreateScheduleGroup` | `POST` | `/schedule-groups/{Name}` | Create a schedule group |
| `GetScheduleGroup` | `GET` | `/schedule-groups/{Name}` | Get schedule group details |
| `DeleteScheduleGroup` | `DELETE` | `/schedule-groups/{Name}` | Delete a schedule group and its schedules |
| `ListScheduleGroups` | `GET` | `/schedule-groups` | List schedule groups, paged with `MaxResults` (1-100) and `NextToken` |
| `CreateSchedule` | `POST` | `/schedules/{Name}` | Create a schedule |
| `GetSchedule` | `GET` | `/schedules/{Name}` | Get schedule details |
| `UpdateSchedule` | `PUT` | `/schedules/{Name}` | Update a schedule |
| `DeleteSchedule` | `DELETE` | `/schedules/{Name}` | Delete a schedule |
| `ListSchedules` | `GET` | `/schedules` | List schedules, paged with `MaxResults` (1-100) and `NextToken` |
| `TagResource` | `POST` | `/tags/{ResourceArn}` | Add tags to a schedule group |
| `UntagResource` | `DELETE` | `/tags/{ResourceArn}?TagKeys=...` | Remove tags from a schedule group |
| `ListTagsForResource` | `GET` | `/tags/{ResourceArn}` | List tags on a schedule group |

## Schedule Invocation

When `floci.services.scheduler.invocation-enabled` is `true` (the default), a
background dispatcher fires schedule targets on time. Supported expressions:

- `at(YYYY-MM-DDTHH:mm:ss)`: one-time fire; honors `ScheduleExpressionTimezone`
  (default UTC) and `ActionAfterCompletion=DELETE`.
- `rate(N unit)`: repeating fire (`minutes`, `hours`, `days`). The first
  occurrence uses `StartDate`, or creation time when `StartDate` is omitted,
  and is delivered on the first eligible dispatcher tick. Later occurrences
  retain the interval from the previous actual dispatch time.
- `cron(minute hour day-of-month month day-of-week year)`: AWS 6-field cron;
  honors `ScheduleExpressionTimezone`. Day-of-week is `1-7` or `SUN-SAT`, so
  `2` is Monday and `cron(30 2 ? * 2#1 *)` is the first Monday of the month.

`CreateSchedule` and `UpdateSchedule` check the whole request against the API model, including when a Step
Functions task calls Scheduler. A value of the wrong JSON type returns a `SerializationException`. A missing member
or a value outside the model's limits returns a `ValidationException` that names up to ten of them. An expression
that Scheduler cannot read returns a `ValidationException` too.
A `Target.RoleArn` of another account returns HTTP 403 with `AccessDeniedException`.
A `Target.RoleArn` of another partition than the schedule's Region returns a `ValidationException`. With IAM
enforcement on, so does a role that does not exist or that does not trust `scheduler.amazonaws.com`. An
`UpdateSchedule` that keeps the schedule's role does not check it again.

An error names its type in the `x-amzn-ErrorType` header, such as
`ValidationException:http://internal.amazon.com/coral/com.amazonaws.chronos/`, and gives its text in the
`Message` member of the body.
The body of an `AccessDeniedException` also holds a null `Context`.
An authentication error is not written this way. Its text is in `message`, and its type carries no namespace.
Signature validation (`floci.auth.validate-signatures`) names the type, such as `InvalidSignatureException`, in
the header and in `__type`. IAM enforcement names `MissingAuthenticationTokenException`, for an unsigned
request, in the header alone. It names `UnrecognizedClientException` and `ExpiredTokenException` in `__type`
alone.

`State=DISABLED` schedules and schedules outside their `StartDate`/`EndDate`
window are skipped. The dispatcher waits `floci.services.scheduler.tick-interval-seconds`
(default `10`) before its first scan and after each completed scan. Reset pauses scans
and clears pending retries before dispatch resumes.

Rate schedules use the same dispatcher whether created or updated directly or
through Step Functions. A changed future `StartDate` takes effect before the
first dispatch. When a schedule last fired is stored with it, so with persistence
on a restart neither fires a one-time schedule again nor fires an immediate
catch-up for a rate or cron schedule; a one-time schedule updated to a later time
fires again at that time. Past dates, post-dispatch updates and re-enable timing
have not been verified against live AWS. Fixed-anchor recurrence is not implemented.

Supported target types: SQS, Lambda, SNS, ECS `RunTask`, EventBridge
`PutEvents`, EventBridge V2 custom event buses, Kinesis streams, Firehose streams, and Step Functions
state machines, named by their own ARN or by that of a version or an alias. Templated
targets receive the schedule target's `Input`. When `Input` is absent, Floci
delivers the default notification AWS sends: an EventBridge-style event with
`detail-type` `Scheduled Event`, `source` `aws.scheduler`, the schedule's
account, region, and ARN (in `resources`), the occurrence time, and `detail`
set to the string `"{}"`. The event `id` is the execution id.
An EventBridge target without
`Input` gets the detail `{}` instead, and an ECS target runs its task without
overrides. An ECS target's `Input` is the RunTask `overrides`, in the ECS API's
camelCase form. Its tasks are started by `chronos-schedule/<schedule name>`, cut
to its first 36 characters, in the configured `Group`. A Kinesis target puts `Input` as one record under
`KinesisParameters.PartitionKey`, or under the execution id when the target has no `KinesisParameters`. A Firehose
target puts `Input` as one record without a newline. An EventBridge V2 bus (`event-busv2/<name>/<id>`) gets `Input` as
the `Detail` of a `PutEvents` entry with `EventBridgePutEventsV2Parameters`, or as the JSON `Data` of a `PutRawEvents`
entry with `EventBridgePutRawEventsParameters`. The entry's `DeduplicationId` is the execution id, and its
`EventGroupId` stays the same for one schedule. With IAM enforcement on, every templated target is called
as the schedule's `RoleArn`, which must be allowed the operation the
[Scheduler guide](https://docs.aws.amazon.com/scheduler/latest/UserGuide/managing-targets-templated.html) says the
target calls, as the same request made directly would be: `sqs:SendMessage`, `lambda:InvokeFunction` (on the
function its ARN names, qualified by the version or alias it names), `sns:Publish`,
`states:StartExecution`, `kinesis:PutRecord`, `firehose:PutRecord`, `events:PutEvents` (each entry with its own
`events:source` and `events:detail-type`) or `events:PutRawEvents` on the target. A `kinesis:PutRecord` to a stream
encrypted under a customer managed key also needs the role's `kms:GenerateDataKey` on that key, as the direct request
does. `tools/aws/fetch_scheduler_templated_targets.py` vendors
those operations from the guide, with the `Target` parameters member the guide lists under each, which picks an EventBridge bus's `PutEvents` (`EventBridgeParameters`)
and a V2 bus's `PutEvents` or `PutRawEvents` among the templated targets of the `events` namespace. An ECS target
needs `ecs:RunTask`, `iam:PassRole` on the roles the task runs with, and `ecs:TagResource` when it has `Tags`. A refusal carries the target service's access
denied code, as a universal target's does, and is not retried. A role that does not trust
`scheduler.amazonaws.com`, with the schedule group's ARN as `aws:SourceArn`,
delivers nothing and leaves nothing in the dead-letter queue. A Step Functions target starts
an asynchronous execution with that payload as its input. Scheduler delivery
succeeds when `StartExecution` is accepted; a later workflow failure does not
trigger Scheduler retries.

An ECS target with both `LaunchType` and `CapacityProviderStrategy` is stored, but `RunTask` refuses the pair, so the
schedule launches no task: leave the launch type out. Write each tag as `{"key": "...", "value": "..."}`, in a
CloudFormation template too: Scheduler stores `Key` and `Value` as given, and `RunTask` then refuses the tag.

Floci replaces the Scheduler context attributes in the target's `Input` and in its parameters, such as
`SqsParameters.MessageGroupId`, on every invocation, for templated and universal (`aws-sdk`) targets alike:
`<aws.scheduler.schedule-arn>` with the schedule ARN,
`<aws.scheduler.scheduled-time>` with the occurrence's scheduled time in UTC
to the second (for example `2026-04-21T09:17:54Z`), `<aws.scheduler.execution-id>`
with a UUID, and `<aws.scheduler.attempt-number>` with the
1-based attempt number. Each attempted invocation, retries included, gets its
own execution id and increments the attempt number; a dead-letter message
reports the last attempt's id as `EXECUTION_ID`. The dead-letter body carries
the last attempt's request, with matching context attributes. A Step Functions
execution is named with the execution id.

`CreateSchedule` and `UpdateSchedule` reject a non-JSON `Input` for Lambda,
Step Functions, EventBridge and ECS targets with a `ValidationException` that names
the line and column, as AWS does. The whole text is read, so `{} garbage` is rejected,
while a blank `Input` or several values such as `{} {}` are accepted. SQS, SNS, Kinesis and
Firehose targets accept any text. The first value of an ECS target's `Input` must also convert to
the RunTask `overrides`, so an unknown member, a value of the wrong type or a blank
`Input` is rejected.

Parameters that the target does not take, such as `SqsParameters` on a Lambda function or on a universal target,
are refused. So are an ECS target without `EcsParameters`, a SageMaker pipeline without `SageMakerPipelineParameters`
and a FIFO queue without a `MessageGroupId`. A task definition must be in the Region and account of its cluster.
Floci stores a schedule for a SageMaker pipeline but does not start the pipeline.

A universal (`aws-sdk`) target is checked as on AWS. It needs an `Input` that is JSON
and holds every member the action requires. Unknown services and actions, actions that
only read (such as `sqs:receiveMessage`), every action of `scheduler` itself,
`sfn:startSyncExecution`, and a `lambda:invoke` whose `InvocationType` is not `Event`
are refused with a `ValidationException`. So are an unknown member, a value of the wrong
type and the `Body` of `s3:putObject`. The members are named and read as in the AWS SDK
for Java. An action of a service Floci does not serve is stored without this last check.

AWS differs from its guide here. The guide
[says](https://docs.aws.amazon.com/scheduler/latest/UserGuide/troubleshooting.html#troubleshooting-usi-target-input)
that Scheduler does not validate the contents of `Input` when a schedule is created, but AWS
was measured to refuse these inputs with the messages Floci gives. A value that only the
service can judge, such as the URL of a missing queue, is accepted.

Universal targets (`arn:aws:scheduler:::aws-sdk:<service>:<action>`) deliver `sns:publish`,
`sqs:sendMessage`, `lambda:invoke`, `sfn:startExecution`, `cloudwatch:putMetricData`,
`sns:tagResource`, `batch:tagResource`, `fis:tagResource`, `fis:startExperiment`,
`cloudfront:createInvalidation`, `redshiftdata:executeStatement` and `redshiftdata:batchExecuteStatement` with
code of their own. Any other action of a service Floci serves, such as `dynamodb:putItem`, `s3:deleteObject` or
`ec2:startInstances`, is sent to Floci's own endpoint as that service's request, signed by a session of the
schedule's `RoleArn`. `Input` names the members as the AWS SDK for Java does, so
`SseSpecification` for DynamoDB's `SSESpecification`, and writes a timestamp as ISO-8601 text. An action of a
service Floci does not serve fails when the schedule fires. `lambda:invoke` invokes the function asynchronously with
`Payload` as the event. A `Payload` that is not JSON fails with the same `InvalidRequestContentException` as a
direct `Invoke`, before the function is looked up. `sfn:startExecution` starts the execution named `Name`,
or a UUID when `Name` is absent.
`cloudwatch:putMetricData` puts the metric data as a `PutMetricData` request. A failure carries the
target service's error code and message. With IAM enforcement on, each call must be allowed to the
schedule's `RoleArn` as the same request made directly would be. A refusal carries the target service's
access denied code (`AuthorizationError` for SNS, `AccessDenied` for SQS, CloudWatch and CloudFront,
`AccessDeniedException` for the others) and is not retried. A role that does not trust
`scheduler.amazonaws.com` makes no call and leaves nothing in the dead-letter queue.
`sns:tagResource`, `batch:tagResource` and `fis:tagResource` tag the resource named by `ResourceArn` with `Tags`. `fis:startExperiment` starts an experiment from
`ExperimentTemplateId`. `cloudfront:createInvalidation` creates the `InvalidationBatch` on `DistributionId`.
`sqs:sendMessage` sends `Input` to SQS as a `SendMessage`
request, so SQS checks it as it checks any `SendMessage` request. A refused request is a failed delivery that
carries the SQS error code and message. The Redshift Data targets take the Data API request
as `Input` (PascalCase) and run the SQL against a provisioned cluster (`ClusterIdentifier`) or a
Serverless workgroup (`WorkgroupName`), as the target's role: without `SecretArn`, on a workgroup or on a
cluster without `DbUser`, the database user is `IAMR:<role name>`. The SQL runs on the shared bounded Data API worker pool, so a slow statement does not
delay other schedules. Pool saturation rejects admission and follows Scheduler retries.
`WithEvent=true` emits a terminal EventBridge event in the schedule account and region,
with the target role ARN as `principal`. Delivery succeeds once the Data API accepts the request;
a SQL error is recorded on the statement and does not trigger Scheduler retries, and a request
the Data API rejects (an unknown cluster, a malformed request) is not retried. When `redshift` or `redshift-data` is disabled the target fails with
`ServiceNotAvailableException`.

### Retries and dead-letter queues

A failed invocation is retried after a deterministic capped exponential delay
until the target's `RetryPolicy` is exhausted. A request the target refuses is
not retried: an error with a 4xx status, other than throttling, goes to the
dead-letter queue at once. Throttling, 5xx errors and failures inside Floci are
retried. The delay starts at 60 seconds
and is capped at 86400 seconds. Missing fields use the AWS defaults:
`MaximumEventAgeInSeconds=86400` and `MaximumRetryAttempts=185`. Retries run
when due, without undocumented AWS jitter. Each occurrence retries
independently, so a failing occurrence does not delay later `rate` or `cron`
fires. Pending retries are in memory and are dropped when the process restarts,
or when a schedule is disabled, updated, or deleted. Targets Floci cannot
deliver to count as failed invocations. Lambda targets are invoked
asynchronously, so function errors are not retried by the scheduler.

When an occurrence is exhausted and `DeadLetterConfig.Arn` names a standard SQS
queue, Floci sends the fully materialized target request as a JSON body to that
queue with the message attributes
`CONTAINS_INVALID_PAYLOAD`, `ERROR_CODE`, `ERROR_MESSAGE`,
`EXECUTION_ID`, `EXHAUSTED_RETRY_CONDITION`, `IS_PAYLOAD_TRUNCATED`,
`RETRY_ATTEMPTS`, `SCHEDULED_TIME`, `SCHEDULE_ARN`, and `TARGET_ARN`. When SQS refused the
target's message with `InvalidMessageContents`, or would refuse the request as a message body, the
body is `{}` and `CONTAINS_INVALID_PAYLOAD` and `IS_PAYLOAD_TRUNCATED` are `true`. They are `false`
otherwise. `EXHAUSTED_RETRY_CONDITION` is left out for a refused request unless
`MaximumRetryAttempts` is 0, as
[AWS documents](https://docs.aws.amazon.com/scheduler/latest/UserGuide/configuring-schedule-dlq.html#configuring-schedule-dlq-dead-letter-event)
for permanent errors. FIFO queues and non-SQS ARNs are logged and skipped. With IAM enforcement on, the message
is sent as the schedule's `RoleArn`, which must be allowed the action the guide's dead-letter queue page gives the
role, `sqs:SendMessage`, on the queue, by the queue's policy when the queue is another account's; the same fetcher
vendors that page's policy. Otherwise nothing is sent and the refusal is logged. An `at`
schedule with `ActionAfterCompletion=DELETE` is deleted once its occurrence is
delivered or exhausted. The body holds the members of the target service's SDK
request in alphabetical order, as AWS writes it: SQS `MessageBody`,
`MessageGroupId` for FIFO queues and `QueueUrl`, Lambda `FunctionName`,
`InvocationType` and `Payload`, SNS `Message` and `TopicArn`, Step Functions
`Input`, `Name` and `StateMachineArn`, EventBridge `Entries` with the event bus
ARN as `EventBusName`, and ECS `Cluster`, `Count`, `StartedBy` and
`TaskDefinition` with the other `EcsParameters` the target configures, except
`PlacementConstraints` and `PlacementStrategy`, which are stored only. An ECS
`Input` is written as `Overrides`, its members
capitalized and in alphabetical order. Non-JSON input of
a universal target is encoded as a JSON string field.

## CloudFormation

`AWS::Scheduler::Schedule` creates a real schedule. `Ref` returns its name and
`Fn::GetAtt Arn` returns its Scheduler ARN. An omitted `Name` is generated once
and kept on updates. Expression, state, dates, timezone, time window, KMS key and
target changes update the schedule in place. A `Name` change creates a replacement;
`GroupName` changes keep the same `Ref` and move the schedule to the requested group.
The group must already exist or be declared as an `AWS::Scheduler::ScheduleGroup`.

The displaced schedule stays until the stack update commits, then is deleted.
`UpdateReplacePolicy: Retain` keeps a schedule displaced by a name replacement;
it does not retain the old address of a group move. A failed stack update restores
the original schedule configuration and removes a replacement or group-move destination.
During a group move the old schedule is disabled before creating the destination,
so the stored schedules are not both enabled. A rollback disables the destination
before restoring the original state. A name replacement can briefly leave both
schedules enabled until commit, following the existing replacement lifecycle.

If restoring a failed update also fails, the original configuration snapshot is
kept. A later schedule update retries that restoration before taking a new snapshot
or applying its desired configuration. If Floci skips the failed schedule during an
otherwise unrelated stack update, cleanup preserves the snapshot and leaves the
stack in `UPDATE_COMPLETE_CLEANUP_IN_PROGRESS` with an explicit reason. Further
updates are blocked, and `DeleteStack` is the available recovery path. This is a
Floci recovery limitation; AWS requires `ContinueUpdateRollback` to complete a failed
rollback before accepting another stack update.

Target parameters are limited to those the Scheduler API currently models:
retry/dead-letter configuration, SQS, ECS, EventBridge (classic and V2), Kinesis and SageMaker pipeline parameters.
Others are rejected instead of silently discarded.
Invocation support and time-window limitations are the same as the Scheduler API.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SCHEDULER_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_SCHEDULER_INVOCATION_ENABLED` | `true` | Run the background dispatcher that fires scheduled targets (`false` = CRUD-only) |
| `FLOCI_SERVICES_SCHEDULER_TICK_INTERVAL_SECONDS` | `10` | How often the dispatcher scans for due schedules (seconds) |

## Not Yet Supported

- `FlexibleTimeWindow` jitter (fires deterministically at the scheduled time)

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a schedule group
aws scheduler create-schedule-group \
  --name my-group \
  --endpoint-url $AWS_ENDPOINT_URL

# List schedule groups
aws scheduler list-schedule-groups \
  --endpoint-url $AWS_ENDPOINT_URL

# Create a schedule in the default group
aws scheduler create-schedule \
  --name my-schedule \
  --schedule-expression "rate(1 hour)" \
  --flexible-time-window '{"Mode":"OFF"}' \
  --target '{
    "Arn": "arn:aws:lambda:us-east-1:000000000000:function:my-func",
    "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role"
  }' \
  --endpoint-url $AWS_ENDPOINT_URL

# Create a schedule with retry policy and dead-letter queue
aws scheduler create-schedule \
  --name my-resilient-schedule \
  --schedule-expression "rate(5 minutes)" \
  --flexible-time-window '{"Mode":"FLEXIBLE","MaximumWindowInMinutes":10}' \
  --target '{
    "Arn": "arn:aws:sqs:us-east-1:000000000000:my-queue",
    "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role",
    "RetryPolicy": {"MaximumEventAgeInSeconds":3600,"MaximumRetryAttempts":5},
    "DeadLetterConfig": {"Arn":"arn:aws:sqs:us-east-1:000000000000:my-dlq"}
  }' \
  --endpoint-url $AWS_ENDPOINT_URL

# Get a schedule
aws scheduler get-schedule \
  --name my-schedule \
  --endpoint-url $AWS_ENDPOINT_URL

# Update a schedule
aws scheduler update-schedule \
  --name my-schedule \
  --schedule-expression "rate(30 minutes)" \
  --flexible-time-window '{"Mode":"OFF"}' \
  --target '{
    "Arn": "arn:aws:lambda:us-east-1:000000000000:function:my-func",
    "RoleArn": "arn:aws:iam::000000000000:role/scheduler-role"
  }' \
  --state DISABLED \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a schedule
aws scheduler delete-schedule \
  --name my-schedule \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a schedule group (cascades to all schedules in the group)
aws scheduler delete-schedule-group \
  --name my-group \
  --endpoint-url $AWS_ENDPOINT_URL

# Add tags to a schedule group (tags apply to schedule groups only)
aws scheduler tag-resource \
  --resource-arn arn:aws:scheduler:us-east-1:000000000000:schedule-group/my-group \
  --tags Key=env,Value=prod Key=owner,Value=Alice \
  --endpoint-url $AWS_ENDPOINT_URL

# List tags on a schedule group
aws scheduler list-tags-for-resource \
  --resource-arn arn:aws:scheduler:us-east-1:000000000000:schedule-group/my-group \
  --endpoint-url $AWS_ENDPOINT_URL

# Remove tags from a schedule group
aws scheduler untag-resource \
  --resource-arn arn:aws:scheduler:us-east-1:000000000000:schedule-group/my-group \
  --tag-keys env owner \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Default Schedule Group

A `default` schedule group is automatically created on first access. Schedules created without specifying a group are placed in the default group. The default group cannot be deleted.
