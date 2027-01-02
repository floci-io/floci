# Step Functions

**Protocol:** AWS JSON 1.0 (`X-Amz-Target: AWSStepFunctions.*`)
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateStateMachine` | Create a state machine (Standard or Express) |
| `UpdateStateMachine` | Update definition, role, logging, tracing, or encryption settings and optionally publish a version |
| `DescribeStateMachine` | Get state machine definition and metadata |
| `ListStateMachines` | List all state machines |
| `DeleteStateMachine` | Delete a state machine |
| `PublishStateMachineVersion` | - |
| `ListStateMachineVersions` | - |
| `DeleteStateMachineVersion` | - |
| `CreateStateMachineAlias` | - |
| `DescribeStateMachineAlias` | - |
| `ListStateMachineAliases` | - |
| `UpdateStateMachineAlias` | - |
| `DeleteStateMachineAlias` | - |
| `ValidateStateMachineDefinition` | Validate an ASL definition without creating a state machine |
| `TestState` | Run one state by itself, with its work done or mocked |
| `StartExecution` | Start a new execution |
| `StartSyncExecution` | - |
| `DescribeExecution` | Get execution status and output |
| `DescribeStateMachineForExecution` | Get the definition, role and settings an execution started with |
| `ListExecutions` | List executions for a state machine |
| `StopExecution` | Stop a running execution |
| `RedriveExecution` | Run an unsuccessful Standard execution again from the state it ended in |
| `GetExecutionHistory` | Get the full event history of an execution |
| `DescribeMapRun` | Get the item and execution counters of a distributed Map run |
| `ListMapRuns` | List the Map runs an execution started, oldest first, paginated |
| `UpdateMapRun` | Change the concurrency and the tolerated failures of a Map run in progress |
| `SendTaskSuccess` | Report task success (for `.waitForTaskToken` tasks) |
| `SendTaskFailure` | Report task failure |
| `SendTaskHeartbeat` | Send a heartbeat for long-running tasks |
| `CreateActivity` | - |
| `DeleteActivity` | - |
| `DescribeActivity` | - |
| `ListActivities` | - |
| `GetActivityTask` | - |
| `ListTagsForResource` | - |
| `TagResource` | - |
| `UntagResource` | - |
<!-- floci:actions:end -->

A state machine has no revision ID until its first update: `DescribeStateMachine` leaves `revisionId` out,
`Fn::GetAtt StateMachineRevisionId` is `INITIAL`, and `PublishStateMachineVersion` takes `INITIAL` for it.

`UpdateStateMachine` returns the new revision ID and update timestamp. CloudFormation updates
definition, role, logging, tracing, encryption, and tags without replacing the state machine;
changes to `StateMachineName` or `StateMachineType` use replacement semantics.

`ListExecutions` honors `statusFilter` when listing a state machine's executions. If the request includes `redriveFilter` with an existing `STANDARD` or `EXPRESS` state machine ARN, it returns `ValidationException`. Without `redriveFilter`, an `EXPRESS` state machine ARN returns `StateMachineTypeNotSupported`. A state machine that does not exist is refused with `StateMachineDoesNotExist`, and a value that is not a state machine ARN with `InvalidArn`, rather than answered with an empty list.
Omitting the filter returns all statuses. Invalid filter values or types return
`ValidationException`. Map Run execution listing and `PENDING_REDRIVE` filtering are not
supported; `PENDING_REDRIVE` returns `ValidationException` even when a `mapRunArn` is supplied.

Lambda task invocation retains the alias or version from `FunctionName`, the
optimized integration's `Qualifier` parameter, or a direct function ARN when
acquiring execution capacity. Embedded and explicit qualifiers must agree.
A READY provisioned
concurrency pool for that qualifier can serve the task; resolving an alias to
its version does not discard its pool identity. Unqualified invocation retains
the normal on-demand path, and existing authorization checks still precede
execution.

## Task-token IAM resources

With IAM enforcement enabled, `SendTaskSuccess`, `SendTaskFailure`, and
`SendTaskHeartbeat` authorize against the resource associated with the token:
the activity ARN for an activity task, or the unqualified state-machine ARN
for a `.waitForTaskToken` service integration, including versioned executions.
A grant on only the version ARN does not match. A wildcard grant also matches, and
an explicit deny on the matching resource wins. An execution ARN or an
unrelated resource does not grant callback access.

This distinction was verified with signed SDK calls against AWS using both
Lambda callback integrations and activities. Recent completed tokens retain
their resource so a permitted retry receives `TaskTimedOut`. Unknown tokens
return `InvalidToken` before IAM resource evaluation. Resource lookup
does not consume the token. The caller must own the token before its resource
is used for IAM evaluation, including for recent completed tokens.

## Versions and aliases under IAM enforcement

With IAM enforcement on, Step Functions checks a version or an alias on its state machine's ARN, so a grant or a deny
on the state machine holds for each of its versions and aliases. "A qualifier refers to a version number or an alias
name", and a policy narrows a grant to some of them with `states:StateMachineQualifier`, on the ten operations the
developer guide lists for it: `DescribeStateMachine`, `StartExecution` and `StartSyncExecution`, `ListExecutions`,
`ListStateMachineAliases`, `DeleteStateMachineVersion`, and the four alias operations. The key holds the version number
or alias name that the ARN a request names ends in (`PROD` for `...:stateMachine:myStateMachine:PROD`), and nothing for
the state machine's own ARN. Writing an alias, it holds the alias's name and every version its `routingConfiguration`
routes to, so a `ForAllValues` grant has to list both.

The key, its operations and what it holds are the `qualifiers` section and the `states` entries of
`aws/request-condition-keys.json`, generated from `tools/aws/sources/stepfunctions-version-permissions.json`, which
`tools/aws/fetch_stepfunctions_version_permissions.py` reads from the developer guide's
[version and alias permissions](https://docs.aws.amazon.com/step-functions/latest/dg/auth-version-alias.html) page and
the AWS evaluation suite's check of the alias operations.

"If you use the `publish` parameter of the CreateStateMachine and UpdateStateMachine API actions to publish a new state
machine version, you also need the `ALLOW` permission on the PublishStateMachineVersion API action": a create or an
update setting `publish` to true also needs `states:PublishStateMachineVersion` on the state machine, and one leaving
it out or setting it to false does not. These are the `states` entries of the `companions` section of
`aws/iam-authorized-actions.json`, generated from the same vendored file.

## Task credentials

A Lambda or AWS service task whose `Credentials` name a role makes its calls as that role, in the
role's account: a function, queue, table or other resource the task names without its account is the
one of the role's account, and one named by an ARN or URL stays the one it names. Activities take no
`Credentials`, and an HTTP task (`http:invoke`), for which AWS does not say, keeps the state machine's
account. An `apigateway:invoke` task keeps it too: it reaches only an API of the state machine's account,
signed as the `Credentials` role. An `events:putEvents` entry whose `EventBusName` is the ARN of a bus of the
state machine's account reaches that bus.
Where a section below says a task reaches a resource in the state machine's account, a task with a
`Credentials` role reaches it in the role's account. Parent history, subsequent states and
cancellation checks keep the state machine's account.

JSONPath `RoleArn.$` resolves against the state input after `InputPath` and before `Parameters`.
The role must exist with its exact ARN in the execution's partition, with IAM enforcement off as well:
a missing or mismatched role fails the task with `States.TaskFailed`, and `Credentials` that do not
resolve to an object holding only `RoleArn` fail with `States.Runtime`.

With IAM enforcement on, the execution role has to be able to assume a role in another account
before the call: one it cannot assume fails the task with `States.TaskFailed`, or `States.Permissions`
for a Lambda task, the errors their own checks give. Within one account, each integration's check
decides ([Lambda](#lambda-tasks-under-iam-enforcement), [messaging](#messaging-tasks-under-iam-enforcement),
[data](#data-tasks-under-iam-enforcement), [jobs](#job-tasks-under-iam-enforcement),
[control](#control-tasks-under-iam-enforcement)), evaluating the resources in the role's account.

Nested `states:startExecution` tasks, including `.sync` and `.sync:2`, and the SDK
`sfn:startExecution` and `sfn:startSyncExecution` integrations check, with enforcement on, the
execution role's permission to assume the task role, its trust policy, and the task role's permission
to start the child, which has to be in the role's account. The child call and polling use that role's
account. The `.sync` polling and cancellation paths retain the task account; their additional IAM
permissions are not evaluated. A nested task in its `.waitForTaskToken` form runs in the role's
account too, and is authorized as a [control task](#control-tasks-under-iam-enforcement).
A foreign state-machine ARN without task credentials grants no account access.

A missing or mismatched task role fails with `States.TaskFailed`. A target account
that does not match the selected task account fails with
`StepFunctions.AWSStepFunctionsException` for optimized integrations or
`Sfn.SfnException` for SDK integrations, matching the live AWS probes.

## Execution history events

`GetExecutionHistory` emits an event family around a Task state's `TaskStateEntered` and
`TaskStateExited` pair. Which family depends on the resource type.

- A service integration ARN (`arn:aws:states:::...`) emits `TaskScheduled`, `TaskStarted`,
  and then `TaskSucceeded` or `TaskFailed`. `taskScheduledEventDetails` carries
  `resourceType`, `resource`, `region`, and `parameters`. `parameters` is the resolved
  `Parameters` or `Arguments` payload, serialized as a JSON string. `timeoutInSeconds` and
  `heartbeatInSeconds` appear only when the state sets `TimeoutSeconds` or
  `HeartbeatSeconds` as a literal number.
  `resourceType` is the integrated service (`states`, `ecs`, `aws-sdk:sqs`) and `resource` the
  API with its suffix (`startExecution.sync:2`, `runTask.sync`), as AWS names them. A `.sync`
  Task (`states:startExecution.sync` and `.sync:2`, `ecs:runTask.sync`, `sagemaker:createTrainingJob.sync`,
  the `elasticmapreduce:` and `emr-serverless:` ones) also records
  `TaskSubmitted` after `TaskStarted`, once the call that started its job has returned and before
  it waits on the job. `taskSubmittedEventDetails` carries `resourceType`, `resource`,
  `outputDetails`, and that call's response as `output`, in PascalCase: `{"ExecutionArn",
  "StartDate"}` with `StartDate` in epoch milliseconds for a nested execution, `{"Failures",
  "Tasks"}` for an ECS task, `{"TrainingJobArn"}` for a SageMaker training job, `{"ClusterId"}`,
  `{"StepId"}` or `{}` for an EMR one, the API's
  response or `{"ApplicationId"}` for an EMR Serverless one. AWS folds the SDK's `SdkHttpMetadata` and `SdkResponseMetadata`
  into that response as well; Floci records the response fields alone.
- A direct Lambda function ARN emits `LambdaFunctionScheduled`, `LambdaFunctionStarted`,
  and then `LambdaFunctionSucceeded` or `LambdaFunctionFailed`. `LambdaFunctionScheduled`
  carries `resource` and `input`. `resource` holds the full function ARN. `LambdaFunctionStarted`
  carries no details at all. This matches AWS.
- An activity ARN emits the equivalent `Activity*` family.

A `Retry` re-entry emits its own Scheduled, Started, and Failed triple for each attempt. A
mocked Task (`SFN_MOCK_CONFIG`) emits the same events as a real one, because Step Functions
Local does the same.

Every event's `previousEventId` points to the id of the event right before it on the same
chain of states. The one exception is the first state's `*StateEntered` event. Its
`previousEventId` is `0`. That matches `ExecutionStarted`, which is always
`id: 1, previousEventId: 0`.

### Parallel branches and Map iterations

The states inside a `Parallel` branch or an inline `Map` iteration publish their events into
the parent execution's history, as on AWS. A `Parallel` records `ParallelStateStarted`,
`ParallelStateSucceeded` and `ParallelStateFailed`. An inline `Map` records `MapStateStarted`,
`MapIterationStarted`, `MapIterationSucceeded`, `MapIterationFailed`, `MapStateSucceeded` and
`MapStateFailed`. A Distributed `Map` records `MapRunStarted`, `MapRunSucceeded` and
`MapRunFailed` instead. Its items are child executions and publish nothing into the parent
history. A `Task` whose failure ends its branch also records `TaskStateAborted`. When a failure
ends a `Parallel`, each other branch that is still inside a `Task` or a `Wait` records
`TaskStateAborted` or `WaitStateAborted`, chained to the failing branch's last event and recorded
before `ParallelStateFailed`. The `Parallel` fails the moment any branch fails, whichever branch
is listed first, and cuts the others then; the branch outputs still come back in declaration
order. When a failure ends an inline `Map`, each other iteration that is still running records
`MapIterationAborted`, and one still inside a `Task` or a `Wait` records `TaskStateAborted` or
`WaitStateAborted` right after it, all chained to the failing iteration's last event and recorded
before `MapIterationFailed` and `MapStateFailed`.

Branches and iterations run concurrently, so the order in which their events interleave differs
from run to run. Each branch chains its own events through `previousEventId`, and that chain is
the same every time.

### The cause of a failure

The `cause` of a failure the interpreter raises starts with
`An error occurred while executing the state '<name>' (entered at the event id #<n>). `, as on
AWS. The prefix is added once, at the innermost state. A `Fail` state's `Cause` and a cause a
task's resource answered with pass through unchanged. A `Choice` that matches no rule and has
no `Default`, and a payload template path that matches nothing, fail with `States.Runtime`.
A JSONata expression that fails also records an `EvaluationFailed` event with `error`, `cause`,
`location` and `state`, once per attempt.

`inputDetails` appears on `ExecutionStarted`, on `stateEnteredEventDetails`, and on
`LambdaFunctionScheduled`/`ActivityScheduled`. `outputDetails` appears on
`stateExitedEventDetails`, on `executionSucceededEventDetails`, and on
`taskSucceededEventDetails`/`lambdaFunctionSucceededEventDetails`. Both are always
`{"truncated": false}`. Floci never truncates a payload, so the value never changes.
When the request sets `includeExecutionData` to false, the details objects stay but lose
`input`, `inputDetails`, `output`, and `outputDetails`. Every other field stays, including
`taskScheduledEventDetails.parameters`. This matches AWS.

A few gaps remain. `TaskStarted`, `LambdaFunctionStarted`, and `ActivityStarted` fire at
scheduling time, not when a worker actually picks up the task. `TaskSubmitted` is recorded for
the three `.sync` integrations above and not yet for a `.waitForTaskToken` one, which AWS also
records it for. A Distributed `Map` that declares no tolerance reports a failed item's own error
rather than AWS's `States.ExceedToleratedFailureThreshold`, and emits `MapRunFailed` with that
error. A `Map` that declares one reports `States.ExceedToleratedFailureThreshold`, as AWS does.

### Pages of history

`GetExecutionHistory` returns one page per call: `maxResults` events, 100 when it is omitted or
`0`, and at most 1,000. A `nextToken` comes back while events remain, and `reverseOrder` lists the
newest event first. A token belongs to its execution and its `reverseOrder`: used with another
execution or the other order it is refused with `InvalidToken`, while `maxResults` and
`includeExecutionData` may change from one page to the next. Each token expires 24 hours after it
was issued, as on AWS. Floci signs its tokens with a key it generates at startup, so an edited
token, or one issued before a restart, is refused with `InvalidToken` as well.

## Map concurrency

Map states honor `MaxConcurrency` and, for JSONPath state machines, `MaxConcurrencyPath`.
JSONata state machines may supply `MaxConcurrency` as an expression. A value of `0`, or an
omitted value, uses the AWS service ceiling: 40 concurrent iterations for Inline Map states and
10,000 for Distributed Map states. `MaxConcurrency: 1` runs iterations sequentially.

Results remain in input order even when iterations finish out of order. If an iteration fails,
the Map state fails promptly, cancels its active sibling iterations, and does not start queued
iterations. A cancelled iteration whose `Task` was waiting on a `.sync` job stops that job, the
way a cut `Parallel` branch does.

## Distributed Map ItemReader

`ItemReader` reads a dataset from S3. The resource decides how the dataset is found, and
`ReaderConfig.InputType` decides how it is read.

`arn:aws:states:::s3:getObject` reads a single object:

- `JSON` is either an array, or an object whose entries become `Key` and `Value` items.
  `ReaderConfig.ItemsPointer` selects a node inside it.
- `JSONL` is one item per line. Blank lines are skipped, and `ItemsPointer` does not apply,
  matching AWS.
- `CSV` takes its field names from the first row, or from `ReaderConfig.CSVHeaders` when
  `CSVHeaderLocation` is `GIVEN`. Every value is a string: a row shorter than the headers pads
  with empty strings, and a longer one drops the surplus. `ReaderConfig.CSVDelimiter` selects
  `COMMA`, `PIPE`, `SEMICOLON`, `SPACE` or `TAB`, and a quoted field may contain the delimiter
  or a line break without ending the record. A doubled quote stands for a single quote, in an
  unquoted field as well as a quoted one, and a backslash escapes another backslash, a quote or
  the delimiter. A backslash before anything else is dropped, as AWS documents.
- `PARQUET` and `MANIFEST` are accepted by `CreateStateMachine` and fail the execution with
  `States.ItemReaderFailed`.

`arn:aws:states:::s3:listObjectsV2` reads every page under `Prefix`. Each item carries the AWS
fields `Etag`, `Key`, `LastModified` (epoch seconds), `Size` and `StorageClass`. An empty prefix
gives zero iterations and the Map succeeds.

`ReaderConfig.MaxItems` applies to every reader. Literal values cannot exceed 100,000,000; a
larger value resolved by `MaxItemsPath` or a JSONata expression is capped at that reader limit.
A dynamic limit resolving to zero reads the entire dataset.
`MaxItemsPath` accepts integers and integer strings within the signed 64-bit range. Values
outside that range or decimal values fail with `States.Runtime`; negative integers fail with
`States.ItemReaderFailed`. JSONata expressions must return integers, not strings.
JSONPath state machines may resolve the limit from the Map input with `MaxItemsPath`, while
JSONata state machines may use a `{% %}` expression in `MaxItems`. `MaxItems` and `MaxItemsPath`
are mutually exclusive, and `MaxItemsPath` is rejected for JSONata state machines.

Under IAM enforcement the reader needs `s3:GetObject` or `s3:ListBucket`: see
[Distributed Map S3 calls](#distributed-map-s3-calls-under-iam-enforcement).

## Distributed Map ItemBatcher

`ItemBatcher` hands each child execution a batch of items instead of a single item. The child input
is `{"BatchInput": ..., "Items": [...]}`, with `BatchInput` present only when the state declares it.
`ItemSelector` still runs per item, before the items are grouped.

A batch closes on `MaxItemsPerBatch`, on `MaxInputBytesPerBatch`, or on the 256 KiB child-input
ceiling AWS applies whether or not a byte limit is declared. Either limit may be given as a
`...Path` field, or as an expression in a JSONata state machine. With neither declared, items fill
one batch up to that ceiling. The size measured is the serialized child payload, envelope and
`BatchInput` included, not the items alone. An item that would exceed the ceiling on its own can
never start a child execution, so the state fails with `States.DataLimitExceeded` rather than
building a batch AWS would reject: reduce the item with `ItemSelector` first.

`MaxConcurrency` then bounds concurrent batches, and the Map result has one entry per batch rather
than per item. `DescribeMapRun` reports items under `itemCounts` and batches under
`executionCounts`.

## Tolerated failures

`ToleratedFailureCount` and `ToleratedFailurePercentage` let a Distributed `Map` absorb failed items
instead of failing on the first one. Both accept a `...Path` field, or an expression in a JSONata
state machine, and the percentage is taken over the item count. Declaring both applies the stricter
of the two.

An absorbed failure contributes no result, so the `Map` output carries one entry per successful
child execution. A `ResultWriter` still exports it: successful children go to `SUCCEEDED_0.json` and
absorbed failures to `FAILED_0.json`, each listed under the matching key of the manifest's
`ResultFiles`. A failed record carries `Error` and `Cause` in place of an output. Once the budget is
spent, the state fails with `States.ExceedToleratedFailureThreshold` and the run emits
`MapRunFailed`.

Under IAM enforcement a `ResultWriter` export needs `s3:PutObject` on each of these files: see
[Distributed Map S3 calls](#distributed-map-s3-calls-under-iam-enforcement).

`DescribeMapRun` reports the values in force under `toleratedFailureCount` and
`toleratedFailurePercentage`. A `Map` that declares neither keeps the earlier behaviour: the first
failed item fails the state, carrying that item's own error.

## Map runs

A Map run is listed and described from the moment it starts. While it is in progress it is `RUNNING`, has no
`stopDate`, and counts its items as `pending` and `running`. It ends `SUCCEEDED` or `FAILED`, or `ABORTED` when its
execution is stopped, times out or is cut short by a restart, or when a sibling `Parallel` branch fails.

`UpdateMapRun` takes effect at once. A higher `maxConcurrency` starts more items without waiting for one to end, and a
lower one lets the running items finish and starts no other until fewer than that many run. A tolerance the failed items
already exceed fails the run. A run that has ended is refused with `ValidationException`.

`ListMapRuns` answers in `stateMachineArn` the state machine the items run as, `<state machine>/<label>`.

## Redriving executions

`RedriveExecution` runs a Standard execution that failed, timed out or was stopped again, from the state it ended in. The
execution keeps its ARN, start date, input, history, definition and role, and the results of the states it had
finished. The history goes on after an `ExecutionRedriven` event, with no second `*StateEntered` event for the state it
goes on in.

- The state's retries, the `TimeoutSeconds` of the state and that of the state machine all start over.
- A Parallel and an inline Map run only the branches and iterations that had not succeeded, each from its own last
  state. A Parallel or Map that failed with `States.DataLimitExceeded` runs whole.
- A Distributed Map redrives the same Map Run, over the same items, and records `MapRunRedriven`. Children that
  succeeded do not run again. A `STANDARD` child goes on from the state it failed in, and an `EXPRESS` child starts
  over. A run that failed with `States.Runtime` or `States.DataLimitExceeded`, or never started, is followed by a new
  Map Run. One Map Run can be redriven 1,000 times.
- `$$.Execution.RedriveCount` is `0` until the first redrive, and `$$.Execution.RedriveTime` is there after it.
- A task token of the earlier attempt answers nothing once the execution is redriven.
- A repeated `clientToken` within 15 minutes redrives nothing and answers with the first `redriveDate`. The last 10
  tokens are kept.

`DescribeExecution` reports `redriveCount`, `redriveDate`, `redriveStatus` and, when the execution cannot be redriven,
`redriveStatusReason`. `ExecutionNotRedrivable` refuses an execution that is running or succeeded, whose state machine
is deleted, whose history holds 24,999 events or more, that started more than a year ago or ended more than 14 days ago,
and one recorded before Floci kept what a redrive goes on from. An Express execution is refused with `InvalidArn`.

Under [IAM enforcement](#distributed-map-s3-calls-under-iam-enforcement), redriving `STANDARD` children needs
`states:RedriveExecution` on them of the execution role.

## Testing a state

`TestState` runs one state and answers with its `output`, `nextState` and `status`: `SUCCEEDED`, `FAILED`, `RETRIABLE`
when a retrier would run it again, or `CAUGHT_ERROR` when a catcher takes its error. The `definition` is the state by
itself, or a whole state machine with `stateName` naming the state, one inside a Map or a Parallel included.

- `inspectionLevel` `DEBUG` adds `inspectionData`, what each input and output field made of the data. `TRACE` adds the
  request and the response of an HTTP Task. What the connection adds to that request is left out unless `revealSecrets`
  is `true`.
- `mock` gives the result or the error in place of the work, for a Task, a Map or a Parallel. A Map, a Parallel, an
  activity, a `.sync` task and a `.waitForTaskToken` task are refused without one. A mocked Map shows its items, its
  batches and its limits, and runs no iteration.
- `mock.fieldValidationMode` checks a mocked Task result against the response of the API it calls: `STRICT`, the
  default, also asks for the required fields, `PRESENT` only looks at the types, and `NONE` checks nothing. The check
  covers the services Floci serves. It leaves out HTTP, API Gateway, EKS `call` and `runJob`, and
  `.waitForTaskToken` tasks, and a `.sync` task whose polling call the guide's IAM policies do not give.
- `stateConfiguration` says how often the retrier was used, which gives the backoff of the next retry, how many
  iterations of a Map failed, and what its `ItemReader` reads.
- `context` sets fields of the Context Object. It needs a `mock`.

A Task without a mock needs a `roleArn` and calls the integrated service. With IAM enforcement on, it does so as that
role, the caller needs `iam:PassRole` on it, and `revealSecrets` needs `states:RevealSecrets`. A test ends with
`States.Timeout` after five minutes.

## Retry policies

`Task`, `Parallel`, and `Map` states honor their `Retry` field. `ErrorEquals` matching
follows AWS semantics, including the `States.ALL` and `States.TaskFailed` wildcards.
`States.TaskFailed` does not take `States.Timeout`, `States.ExceedToleratedFailureThreshold` or
`States.QueryEvaluationError`, which a retrier or a catcher has to name.
`States.Runtime` is never retried. AWS defaults apply when fields are omitted
(`MaxAttempts` 3, `IntervalSeconds` 1, `BackoffRate` 2.0), `MaxDelaySeconds` is honored,
and each retrier keeps its own attempt counter. `Retry` is evaluated before `Catch`, and
`$$.State.RetryCount` increments per attempt. Attempt counts, defaults, and backoff
timing were verified against real AWS Step Functions.

A state with no `Retry` array runs exactly once. This is what makes CDK-generated provider-framework
workflows converge: the `framework-isComplete-task` throws on every not-yet-complete poll and relies on
`Retry` to poll again until the custom resource reports done — see
[CloudFormation custom resources](cloudformation.md#custom-resources-and-the-cdk-provider-framework).

`JitterStrategy` supports `NONE` (the default) and `FULL`. `FULL` draws the delay
uniformly between zero and the computed delay, as on AWS. One deviation. The delay
between attempts is capped at `floci.services.stepfunctions.max-wait-seconds`
(default 30), the same ceiling Floci applies to `Wait` states, so emulated runs stay fast.

## Wait states

A `Wait` state honors `Seconds`, `SecondsPath`, `Timestamp`, and `TimestampPath`. The two
`Seconds` forms pause for the given number of seconds. The two `Timestamp` forms parse an
ISO-8601 instant and pause until it, or return promptly when it has already passed. An
unparseable timestamp fails the execution with `States.Runtime`. In a JSONata state machine,
`Seconds` and `Timestamp` each accept a literal or a JSONata expression that produces the value.

One deviation. Every pause is capped at `floci.services.stepfunctions.max-wait-seconds`
(default 30) so emulated runs stay fast, where AWS sleeps the full duration.

## Timeouts

ASL carries two `TimeoutSeconds` fields and Floci enforces both, in the two terminal shapes
AWS uses. The state machine's own field bounds every state; a `Task`'s own field bounds one that
waits:

- for a task token (an activity, or a `.waitForTaskToken` integration)
- for a job to end (`ecs:runTask.sync`, `sagemaker:createTrainingJob.sync`, the `elasticmapreduce:`
  and `emr-serverless:` `.sync` ones, `states:startExecution.sync` and `.sync:2`)
- for the answer of an SDK call that Floci sends to its own endpoint, such as
  `aws-sdk:kms:describeKey` (see [AWS SDK task integrations](#aws-sdk-task-integrations))

A Lambda task is not bound by it, and neither is an SDK task that Floci runs with code of its own,
such as `dynamodb` or `sqs:sendMessage`.

The state machine's own `TimeoutSeconds` is the whole execution's budget. It is checked before
every state and after the last one. It also cuts a `Wait` and the three waits above, so a `Wait`
longer than what is left is not slept out. A Lambda task or an SDK task with code of its own runs to
its end first. The execution ends `TIMED_OUT` with `stopDate` set and no `error` and no `cause` at
all; `States.Timeout` is named only in the single `ExecutionTimedOut` event, whose `previousEventId`
is `0`. The state that was cut gets no `*StateExited` event. A `Parallel` or `Map` state is cut too,
whatever its branches are doing.

A `Task` that waits for a task token — an activity, or a `.waitForTaskToken` integration — has
two independent bounds. `TimeoutSeconds` is the whole wait; `HeartbeatSeconds` is the longest gap
allowed between two `SendTaskHeartbeat` calls, and every heartbeat pushes that gap forward, so a
worker that reports as often as the definition asks runs until `TimeoutSeconds` runs out. Either
clock ends the state the same way: an `ActivityTimedOut` event — `TaskTimedOut` for a
`.waitForTaskToken` integration — carrying `States.Timeout` and no cause, then an execution that
reads `FAILED` with that same error. A `Catch` on a heartbeat expiry matches under
`States.HeartbeatTimeout` and under `States.Timeout` alike. Neither timeout carries a cause:
`DescribeExecution` and the `ExecutionFailed` event both leave the key out, where every other
failure reports one. A `Task` that declares no `TimeoutSeconds` waits 300 seconds, where AWS
waits a year.

A `Task` that waits for a `.sync` job runs under the same two clocks and no other: the execution's
budget ends it `TIMED_OUT`, its own `TimeoutSeconds` ends it `FAILED` with a `TaskTimedOut` event
carrying `States.Timeout` and no cause, and a job that takes longer than either simply runs until
the earlier clock fires. The default of 300 seconds applies here too when the state declares none.
When the `Task`'s own clock fires, the job it was waiting on is stopped the way AWS stops it: the
ECS task reads `stopCode: UserInitiated`, the child execution reads `ABORTED` with no error, and
both carry the cause `The Task state in AWS Step Functions execution [<arn>] which was managing
this resource was aborted`. A `StopExecution` that lands while the state waits ends the wait and
stops the job with the same cause, and so does the execution's budget, and so does a failure in
another branch of the `Parallel`, or in another iteration of the `Map`, that the `Task` is in.
Stopping is best effort: an ECS task that is gone (`InvalidParameterException`) or already stopped,
or a child execution that is gone (`ExecutionDoesNotExist`) or already ended, leaves the state
ending as it would have; any other refusal fails it, with `ECS.<code>` or `StepFunctions.<code>`
and the service's message, and any other failure with `States.Runtime`.
An `addStep.sync` step is cancelled with `CancelSteps` instead, and the cluster of a
`createCluster.sync` is left running (see [Amazon EMR tasks](#amazon-emr-tasks)). An EMR Serverless
job run is cancelled, a started application stopped and a created one deleted (see
[Amazon EMR Serverless tasks](#amazon-emr-serverless-tasks)). A SageMaker training job is stopped (see
[Amazon SageMaker tasks](#amazon-sagemaker-tasks)).

One deviation. AWS starts the `TimeoutSeconds` clock when a worker picks the task up, the instant
it emits `ActivityStarted`. Floci emits `ActivityStarted` at schedule time, so both clocks start
when the task is scheduled.

## Intrinsic arguments

A `$.` reference passed to a `States.*` intrinsic must find something. An argument that matches
nothing fails the execution with `States.Runtime`, as on AWS.

One deviation. Indexing something that is not an array makes AWS leak its JSONPath library and
write `Filter: [0] can only be applied to arrays. Current context is: 1`. Floci writes its own
`The JsonPath argument for the field '$.other[0]' could not be found in the input ...` there.

## JSONata nulls

An expression that evaluates to JSON `null` produces a value, not a missing one. It keeps its key
in `Output`, in `Assign` and in a Task's `Arguments`, at any nesting depth, and it stays in place as
an array element:

```
"Output": {"v": "{% $states.input.bar %}"}   on input {"bar": null}   ->   {"v": null}
```

The same `null` is a value inside the expression too: `$exists()` on it is true and `$type()` on it
is `"null"`.

One deviation. `$count()` on a JSON null answers `0`; AWS answers `1`.

## An expression that returns nothing fails the state

An expression that returns nothing, which is what `$states.input.absent` and the functions listed
below that evaluate to undefined do, is not a missing value the state carries on without. It fails
the state with `States.QueryEvaluationError`, naming the field it was written in, and a `Catch` on
that error fires:

```
"Output": {"v": "{% $states.input.absent %}"}
  ->  States.QueryEvaluationError
      The JSONata expression '$states.input.absent' specified for the field 'Output/v'
      returned nothing (undefined).
```

The field is named relative to the state, with `/` before each object key and `[i]` for each array
index: `Output`, `Output/a/b[0]`, `Assign/x`, `Arguments/MessageGroupId`, `Choices[1]/Condition`,
`Seconds`, `Error`, `Cause`, `Items`, `MaxConcurrency`. A matched `Choice` rule and a matching
`Catch` clause carry their own `Assign` and `Output`, which are named under the rule or clause:
`Choices[1]/Output/v`, `Choices[0]/Assign/x`, `Catch[1]/Output/v`. A `Choice` stops at the first rule
that matches, so an undefined condition in a later rule is never evaluated.

The cause of a real execution carries the state prefix described under
[The cause of a failure](#the-cause-of-a-failure).

## JSONata constructed-array paths

An indexed constructed array followed by a property path follows JSONata 2.0.6's
sequence reduction rules. For example,
`$exists([$states.input.Items.{'ok':true}][0].ok)` returns `false`, including when
`Items` has one element. The unwrapped path returns no value, so using it directly
as a state's `Output` fails with `States.QueryEvaluationError`.
Group the array before indexing, `([$states.input.Items.{'ok':true}])[0].ok`,
to read the first object's property. A standalone `[...][0]` still returns the
first object.

## JSONata functions

State machines with `"QueryLanguage": "JSONata"` reach the six functions Step Functions adds on
top of the JSONata language, alongside every function JSONata itself provides.

| Function | Returns |
| --- | --- |
| `$parse(jsonString)` | the deserialized value; the replacement for `$eval`, which AWS disables and so does Floci, answering `T1006` to a call |
| `$partition(array, chunkSize)` | `array` split into chunks of `chunkSize`, the last one holding the remainder |
| `$range(start, end, step)` | the values from `start` to `end`, inclusive when `step` lands on `end` |
| `$hash(str, algorithm)` | the hex digest of `str`; `algorithm` is `MD5`, `SHA-1`, `SHA-256`, `SHA-384` or `SHA-512`, case-sensitive |
| `$random(seed)` | a number in `[0, 1)`, reproducible under the optional integer `seed` |
| `$uuid()` | a v4 UUID |

Three behaviours are worth knowing before reading an unexpected result, and all three are AWS's:

- A non-integer argument is rounded **towards zero**, so `$range(-1.7, 2, 1)` starts at `-1` and
  `$partition(items, 2.9)` chunks by 2.
- Several arguments evaluate to undefined rather than failing: a chunk size of zero, an empty
  array, a `$range` with no `step` or with a step whose sign disagrees with the direction, and a
  `$hash` with no algorithm. The argument itself does not fail; the field the expression was
  written in does, under `States.QueryEvaluationError`, as the section above records.
- `$range` collapses a single-element range to the bare number, not a one-element array.

JSONata's own `$string` follows AWS's number notation: a whole number is written out in full below
`1e21` and in exponent notation from there, on both signs, so `$string(1e20)` is
`100000000000000000000` and `$string(1e21)` is `1e+21`.

The execution input reaching `$states.input` follows the same number model as `$parse`: an integer
stays exact while it fits in a `long` and switches to a `double` past that boundary, matching AWS.

JSONata's own `$formatNumber` checks its picture string against the fourteen rules of XPath F&O
4.7.3, as AWS does, so `$formatNumber(1, "x")` fails with `D3086` rather than answering `x1`: a
picture with no digit in it describes no number.

Evaluation is bounded on three axes, as it is on AWS, and past any of them the state fails with
`States.QueryEvaluationError`.

- **Depth**: one expression may nest 100 levels, which is AWS's own ceiling: AWS accepts `1+1+…+1`
  at 100 terms, 99 parentheses, 99 brackets, 99 `~>` stages, and a non-tail-recursive `$f(31)`,
  which nests `3n+5`, and refuses one level more of each. The refusal names the depth reached, as
  in `Stack overflow error: … Depth=101 max=100`.
- **Memory**: one value an expression builds may hold 6,990,256 bytes, counting a number as eight
  bytes and a character as one. That is AWS's own bound: AWS accepts `[1..873782]` and refuses one
  element more, and it accepts a string doubled 22 times, 2^22 characters, refusing the 23rd. The
  refusal is AWS's own
  `Expression evaluation memory limit exceeded`, which is what `[1..900000] ~> $count()` and
  `$sum([1..900000])` now answer. `$range` holds a tighter bound of its own, checked before it
  allocates rather than on the array it would have built: AWS accepts `$range(1, 360145, 1)`, all
  360,145 elements, and refuses one element more with the same refusal. A lazy literal range such
  as `[1..873782]` is exempt from both bounds on AWS, and stays exempt here.
- **Time**: five seconds, which is the library's own default and roughly fifty times the slowest
  evaluation of a payload AWS itself accepts. A recursive expression with no base case is a tail
  call, so it loops rather than nesting and only the clock ends it.

JSON has no literal for a non-finite number, so AWS writes each one as the string JavaScript names
it by, wherever it lands: `1/0` is `"Infinity"`, `1e308 * 10` is `"Infinity"`, `0/0` is `"NaN"` and
`$parseInteger("abc", "0")` is `"NaN"`, and nested, `[1/0]` is `["Infinity"]` and `{"k": 1/0}` is
`{"k": "Infinity"}`.

One deviation, on the arithmetic half of that. A non-finite number a **function** answers is a value
like any other here, so `$parseInteger("abc", "0")` is `"NaN"` on its own, inside an array and
inside an object, as on AWS. One the **arithmetic** produces is not: the JSONata library refuses to
carry it and raises instead, so Floci sees the value only in that refusal, after it has unwound
whatever was being built around it. `1/0`, `-1/0` and `1e308 * 10` are answered because the
expression's own result is what was refused; `[1/0]`, `{"k": 1/0}` and `$string(1/0)` fail the state
with `States.QueryEvaluationError` where AWS answers a string, and `0/0` fails the field that holds
it, because NaN is dropped as not-a-number without even a refusal to read it from. A state that
fails is one a `Catch` fires on, which is the half of the divergence worth keeping.

## The state machine of an execution

`DescribeStateMachineForExecution` answers with the definition, role, logging, tracing and encryption
settings and revision id the state machine had when the execution started, so an `UpdateStateMachine`
after the start does not change the answer. `stateMachineArn` is the unqualified state machine ARN,
also for an execution started on a version or an alias, and `updateDate` is the state machine's creation
date until its first update. `includedData: METADATA_ONLY` returns `{}` as the definition, as on
`DescribeStateMachine`. Floci leaves out `mapRunArn`, `label` and `variableReferences`.

An execution recorded by an earlier Floci version kept no such record. It is answered from the version
it ran, or else from the state machine as it is now, which may have changed since, and with
`ExecutionDoesNotExist` when that is gone.

## Execution input

`StartExecution` and `StartSyncExecution` refuse an `input` that is not valid JSON with a 400
`InvalidExecutionInput` and start nothing. Any JSON value is accepted, not only an object. As on AWS,
the input is read with Jackson 2's limits up to the end of its first value, so text after that value
is accepted, and a state that reads the input sees only that value. The message quotes Jackson 2's
reason, as in "Invalid State Machine Execution Input: 'Unrecognized token 'x': ...'", and an empty
input or one past a limit says "Invalid execution input.". `StartExecution` reads the input after
the state machine and the name and before a version or alias, and `StartSyncExecution` before the
state machine. An absent input is stored as `{}`. Floci does not check the input's size.

A Pass state that leaves its input alone returns the value Floci read, where AWS returns the input
text. For the input `{"a":1} x` the output is `{"a":1}` on Floci and `{"a":1} x` on AWS.

## Execution names

A name has 1 to 80 characters. `StartExecution` and `StartSyncExecution` answer any other length with
`ValidationException`, in the same message as a missing `stateMachineArn` or one outside 1 to 256 characters.
They answer `InvalidName` for a name with a space, a control character or one of
``< > { } [ ] ? * " # % \ ^ | ~ ` $ & , ; : /``. `StartExecution` also refuses U+FFFE, U+FFFF and unpaired
surrogates, which `StartSyncExecution` accepts. `StartExecution` looks up the state machine before it checks
the characters and `StartSyncExecution` after it, as on AWS.

A Standard execution name is unique per account, Region and state machine. Starting a Standard
execution with a name and input that match one still running returns that original execution, so a
retried call is idempotent; any other reuse of the name, whether a different input or a name whose
execution has already closed, fails with `ExecutionAlreadyExists`.

One deviation. AWS frees a Standard name 90 days after the execution closes; Floci keeps it taken for
the life of the emulator, so a closed name never becomes reusable on its own.

An Express execution name is not unique. Every `StartExecution` on an Express state machine is its
own execution that runs alongside any others of the same name, and its ARN carries a per-start id
after the name (`express:<stateMachine>:<name>:<id>`). Reusing an Express name never returns an
earlier execution and never fails with `ExecutionAlreadyExists`.

One more. AWS keeps no record of an Express execution once it ends, only its logs, and does not serve
`DescribeExecution`, `GetExecutionHistory` or `ListExecutions` for one. Floci keeps every Express
execution, running or finished, in its execution store (and, in persistent mode, in
`sfn-executions.json`), and nothing evicts them while the emulator runs. A workload that
starts the same Express name in a tight loop therefore grows that store without bound.

## Nested workflows

A parent workflow calls a child workflow through one of several integrations, and they differ in
more than syntax:

| Resource | Child type | A child that fails | Result |
| --- | --- | --- | --- |
| `arn:aws:states:::states:startExecution` | Standard | not awaited | `{ExecutionArn, StartDate}`, `StartDate` in epoch milliseconds |
| `arn:aws:states:::states:startExecution.sync` | Standard | fails the calling task | execution envelope, `Input` and `Output` as JSON strings |
| `arn:aws:states:::states:startExecution.sync:2` | Standard | fails the calling task | execution envelope, `Input` and `Output` as JSON values |
| `arn:aws:states:::aws-sdk:sfn:startExecution` | Standard | not awaited | `{ExecutionArn, StartDate}`, `StartDate` as an ISO-8601 string |
| `arn:aws:states:::aws-sdk:sfn:startSyncExecution` | Express | reported through `Status` | PascalCase envelope, `Output` as a JSON string |

`states:startExecution` and `aws-sdk:sfn:startExecution` are the same API through two different
integrations, and only the format of `StartDate` tells their results apart. AWS also adds
`SdkHttpMetadata` and `SdkResponseMetadata` to the `states:startExecution` result, which Floci
omits.

The execution envelope of the two `.sync` modes is the child's `DescribeExecution` response,
PascalCase with its keys in alphabetical order and dates in epoch milliseconds: `ExecutionArn`,
`Input`, `InputDetails`, `Name`, `Output`, `OutputDetails`, `RedriveCount`, `RedriveStatus`,
`RedriveStatusReason`, `StartDate`, `StateMachineArn`, `Status` and `StopDate`. So the child's
output is at `$.Output` in both modes: a JSON string through `.sync`, to read with
`States.StringToJson`, and a JSON value through `.sync:2`, to read directly, for example with a
`ResultSelector` or `OutputPath` of `$.Output`.

`startSyncExecution` is the only one that does not fail the calling task when the child fails: the
SDK call itself succeeded, so the task result carries `Status`, `Error` and `Cause` and the parent
decides what to do next.

The two `.sync` modes fail the calling task with `States.TaskFailed` however the child ended
(`FAILED`, `TIMED_OUT` or `ABORTED`) and whatever its own error was, `States.Timeout` included, so
a `Catch` on the child's own error name never takes it. The cause is the child's `DescribeExecution`
response as JSON, PascalCase with its keys in alphabetical order: `Cause` and `Error` when the
child has them, then `ExecutionArn`, `Input`, `InputDetails`, `Name`, `RedriveCount`,
`RedriveStatus`, `StartDate`, `StateMachineArn`, `Status` and `StopDate`, with dates in epoch
milliseconds and no `Output`. A child started through an alias also carries `StateMachineAliasArn`
and `StateMachineVersionArn`, and one started through a version carries `StateMachineVersionArn`,
each in its alphabetical place. A parent that needs the child's error reads it from there, for
example with `States.StringToJson($.Cause)` after a `Catch`.

A `Name` a Standard child already used fails the calling task with the child's collision error, named
for the integration that raised it: `StepFunctions.ExecutionAlreadyExistsException` through
`states:startExecution` in any of its modes, and `Sfn.ExecutionAlreadyExistsException` through
`aws-sdk:sfn:startExecution`. An Express child starts a new execution instead, so the same `Name`
never fails it.

## Customer managed keys

`CreateStateMachine`, `UpdateStateMachine` and `CreateActivity` take an `encryptionConfiguration`. One naming a
customer managed key by its id or an alias is stored and described with the key's ARN, so pointing the alias at
another key later leaves the data on the key it was encrypted with. `DescribeActivity` returns the configuration of an
activity created with one. An execution keeps the key its state machine had when it started.

`includedData: METADATA_ONLY` leaves `input`, `output`, `error` and `cause` out of what `DescribeExecution` and
`StartSyncExecution` return, and `IncludedData` does the same for an `aws-sdk:sfn:startSyncExecution` task. An
execution under a customer managed key leaves the same four out of its
[status change events](#execution-status-change-events).

### Keys KMS does not use

A key KMS refuses a data key on, whoever asks, refuses what Step Functions would use it for, with IAM enforcement on
or off: one KMS holds nothing under, one disabled, pending deletion or pending import, or one that is not a symmetric
encryption key. The guide: "If a AWS KMS key is disabled in AWS KMS, any related running executions will fail. New
executions cannot be started. You can no longer decrypt the data encrypted under that disabled AWS KMS key until it is
re-enabled."

| Operation | Refused with |
|-----------|--------------|
| `CreateStateMachine`, `UpdateStateMachine`, `CreateActivity`, and CloudFormation creating or updating a state machine | `InvalidEncryptionConfiguration` |
| `StartExecution`, and `StartSyncExecution` whatever `includedData` is | `KmsInvalidStateException` |
| `DescribeStateMachine`, `DescribeStateMachineForExecution`, `DescribeExecution`, `GetExecutionHistory`, `GetActivityTask`, as the [table below](#customer-managed-keys-under-iam-enforcement) gives them `kms:Decrypt` | `KmsInvalidStateException` |
| `SendTaskSuccess`, `SendTaskFailure` with an `error` or a `cause`, and `StopExecution` with either on a running execution | `KmsInvalidStateException` |

The model gives `InvalidEncryptionConfiguration` for a key that "is not symmetric or inactive", and Floci answers a
key that does not exist the same way, as a configuration KMS cannot encrypt with. `StopExecution` and
`SendTaskFailure` encrypt their error and cause, and "a caller can stop an execution without using any AWS KMS
permissions in the execution role if the caller provides a null value for both error and cause fields because no data
needs to be encrypted"; a task's output goes into the execution's history, which "will be encrypted with the key
applied to the State Machine". Each refusal carries KMS's message, and `KmsInvalidStateException` the key's state as
`kmsKeyState` (`DISABLED`, `PENDING_DELETION` or `PENDING_IMPORT`), none for a key KMS holds nothing under. A
multi-Region primary key in `PendingReplicaDeletion`, which the model lacks, is `PENDING_DELETION` too.

A running execution asks KMS for a data key again once the one it has has been used for the key's
`kmsDataKeyReusePeriodSeconds`, 300 unless the configuration names another: "Maximum duration that Step Functions will
reuse data keys. When the period expires, Step Functions will call GenerateDataKey." Floci asks before the next state
the execution enters, in any branch or Map iteration, and before it records its output, so an execution whose key was
disabled or scheduled for deletion meanwhile fails there, as does one whose role has lost the permission
([below](#customer-managed-keys-under-iam-enforcement)). A state in progress, a `Wait` among them, runs to its end
first, and a branch that finds the key due while another asks for it waits for the answer. The guide names no error
for this: Floci fails the execution with `States.Runtime`, "An execution failed due to some exception that it couldn't
process", which no `Retry`, `Catch` or Map failure tolerance takes, with the refusal's message as the cause.
An activity's task under a key KMS refuses is not scheduled, and its `ActivityScheduleFailed` event fails the execution
with `States.Runtime` too. When the parent of a `.sync` task ends first, Step Functions stops the child whatever state
the child's key is in: no caller asks for that stop.

## Customer managed keys under IAM enforcement

With IAM enforcement on, the caller of an operation on data encrypted with a customer managed key needs permission on
that key too. "When an IAM role or user calls the Step Functions API, the Step Functions service calls AWS KMS on
behalf of the API caller. In this case, you must grant AWS KMS permission to the API caller."

| Operation | Needed on the key |
|-----------|-------------------|
| `CreateStateMachine`, `UpdateStateMachine` | `kms:DescribeKey`, then `kms:GenerateDataKey` |
| `DescribeStateMachine`, `DescribeStateMachineForExecution`, `DescribeExecution`, `StartSyncExecution` | `kms:Decrypt`, unless `includedData` is `METADATA_ONLY` |
| `GetExecutionHistory` | `kms:Decrypt`, whatever `includeExecutionData` is |
| `CreateActivity` | `kms:DescribeKey` |
| `GetActivityTask` | `kms:Decrypt` on the activity's key |

These are the `states` entries of the `forwarded` section of `aws/iam-authorized-actions.json`, generated from the two
tables of the developer guide's
[Data at rest encryption](https://docs.aws.amazon.com/step-functions/latest/dg/encryption-at-rest.html) page, which
`tools/aws/fetch_stepfunctions_kms_permissions.py` vendors. Each is checked against the caller's policies and the key's,
with `kms:ViaService` as `states.<region>.amazonaws.com` and, for `kms:GenerateDataKey` and `kms:Decrypt`, the
encryption context Step Functions sends: `kms:EncryptionContext:aws:states:stateMachineArn` holding the state machine's
unqualified ARN, or `kms:EncryptionContext:aws:states:activityArn` holding the activity's. The guide says Step Functions
"provides an encryption context in AWS KMS cryptographic operations", so the context goes with the actions the Service
Reference gives a `kms:EncryptionContext:` condition key, and `kms:DescribeKey` has none. The generator fails, rather
than leave a check out, when the vendored page is missing or botocore gives such an action's request no
`EncryptionContext`.

A refused caller gets `KmsAccessDeniedException` with KMS's message. A refused create or update changes nothing, and a
refused `GetActivityTask` leaves the task for the next worker. An update is checked on the key it leaves the state
machine encrypted with: the one it names, else the one it has. An execution recorded by a Floci version that did not
keep its state machine's settings is checked on the key of the version or state machine it ran as that is now, and on
none once it is gone, as nothing records the key it had.

The caller is not always the signer of a request. Each of these is checked the same way, as the caller of the operation
it names:

- A task of another state machine: `arn:aws:states:::aws-sdk:sfn:startSyncExecution` needs `kms:Decrypt` on the child's
  key for the role the task runs as, its `Credentials` role or else the execution's. A refused task fails with
  `Sfn.KmsAccessDeniedException`.
- An API Gateway REST or WebSocket `AWS` integration with Step Functions: the role its credentials name or, where a REST
  API's credentials pass the caller through (`arn:aws:iam::*:user/*`), the signer of the `AWS_IAM` method's request. A
  REST integration that names no credentials, or passes through a caller nobody signed for, has no caller to check.

The execution's role needs permission on the keys too, whoever starts the execution: "When an execution role calls AWS
KMS directly, you must grant AWS KMS permissions on the execution role."

| Kind | Needed by the execution role | Refused with |
|------|------------------------------|--------------|
| Standard and asynchronous Express executions | `kms:Decrypt` and `kms:GenerateDataKey` on the state machine's key | `KmsAccessDeniedException` from `StartExecution` |
| Synchronous Express executions | `kms:Decrypt` on the state machine's key | `KmsAccessDeniedException` from `StartSyncExecution` |
| Activity tasks | `kms:GenerateDataKey` and `kms:Decrypt` on the activity's key | `States.Permissions`, with an `ActivityScheduleFailed` event |

These are the `executionRole` section of the same file, generated from the page's sentences on the role. They are checked
against the role's policies and the key's with the same encryption context, and without `kms:ViaService`, which applies
only "when AWS KMS permissions are required by the API caller". A refused start records no execution, whether a request,
a nested execution, EventBridge, EventBridge Scheduler or EventBridge Pipes makes it, and a role that does not exist is
refused. A repeated `StartExecution` that returns the running execution starts nothing, so it needs no permission. The guide names no error for a refused activity task: Floci fails it with `States.Permissions`, "A Task state
failed because it had insufficient privileges to run the specified code."

The role is checked when an execution starts, each time it asks for a data key again ([above](#keys-kms-does-not-use)),
and when it schedules an activity's task. The guide: "Adding kms:ViaService condition to an execution role can prevent
a new execution from starting or cause a running execution to fail." A permission taken away from a running
execution's role fails it with `States.Runtime` at that next request. A nested `.sync` execution's output is
not checked against the calling role. AWS reads it by polling `DescribeExecution` or from an event, and its guide says
such a task "may complete properly using events, even when the role lacks the required permissions for polling".

## Lambda tasks under IAM enforcement

A Lambda task, given a function ARN as its `Resource` or as the `FunctionName` of
`arn:aws:states:::lambda:invoke`, runs the function in the account and Region the ARN names. With
[IAM enforcement](iam.md#resource-based-policies) on, the task invokes the function as the state
machine's execution role, as on AWS. In the role's own account, the role's policies or the
function's policy can allow `lambda:InvokeFunction`. For a function in another account, both have
to: the role's policies, and the function's policy through, for example, `AddPermission` naming the
role or its account. The role's permissions boundary and its account's service control policies
apply too, and a Deny in any of them refuses the call. A task that names a version or alias is
authorized against that version or alias. A refused task fails with `Lambda.AccessDeniedException`,
whose cause names the role's session and the kind of policy that refused it.

A task whose `Credentials` name a role invokes the function as that role instead, once the
execution role has assumed it. The role's trust policy has to allow the execution role, and Step
Functions passes the state machine's ARN as `sts:ExternalId`, which the trust policy can require: the
guide's trust policies for such a role condition it on the state machine's ARN ("The `sts:ExternalId`
field further controls who can assume the role"), and the key is generated from them.
The execution role's own policies have to allow `sts:AssumeRole` on the role too when the role is in
another account, or when the trust policy names only the execution role's account. `RoleArn` is
read the way the task's `Parameters` or `Arguments` are: as written, through a path or an intrinsic
function as `RoleArn.$`, or through JSONata. A role the execution role cannot assume fails the task
with `States.Permissions`, whose cause names the execution role's session and `sts:AssumeRole` on
the role.

## Messaging tasks under IAM enforcement

These tasks and their `.waitForTaskToken` forms are evaluated with
[IAM enforcement](iam.md#resource-based-policies) on:

| Resource | Action | Resource evaluated | Refused with |
|---|---|---|---|
| `arn:aws:states:::sqs:sendMessage` | `sqs:SendMessage` | The queue `QueueUrl` names | `SQS.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:sqs:sendMessage` | `sqs:SendMessage` | The queue `QueueUrl` names | `Sqs.AccessDeniedException` |
| `arn:aws:states:::sns:publish` | `sns:Publish` | `TopicArn`, else `TargetArn`, or `*` for a `PhoneNumber` | `SNS.AuthorizationErrorException` |
| `arn:aws:states:::aws-sdk:sns:publish` | `sns:Publish` | `TopicArn`, else `TargetArn`, or `*` for a `PhoneNumber` | `Sns.AuthorizationErrorException` |
| `arn:aws:states:::events:putEvents` | `events:PutEvents` | Each distinct event bus the entries name | `EventBridge.AccessDeniedException` |

Each attempt is decided in turn, so `Retry` and `Catch` see a refusal like any other task failure:

1. The execution role has to exist and to trust `states.amazonaws.com`, or the task fails with
   `States.Permissions`.
2. If the task's `Credentials` name a role, the execution role has to be able to assume it, as for a
   [Lambda task](#lambda-tasks-under-iam-enforcement). A role it cannot assume, or one that does not
   exist, fails the task with `States.TaskFailed` and the cause "The role X is not authorized to
   assume the task state's role, Y.", the form AWS answers a nested execution with. `Credentials`
   that do not resolve to an object holding only `RoleArn` fail with `States.Runtime`.
3. The role the task ends up with has to be allowed the action on the resource, or the task fails with
   the error in the table, whose cause names the role's session and the kind of policy that refused
   it.

The resource is the one Floci's lookup reaches, which is what the task then acts on:

- **SQS:** the account and name in the URL's path, in the state machine's Region.
- **SNS:** the ARN as the request gives it. `PhoneNumber` comes first, since Floci sends the SMS
  whatever else the request names.
- **EventBridge:** the bus of the name `EventBusName` gives, or the default bus without one, in the
  state machine's account and Region. An ARN counts for its name only, because that is the bus
  `PutEvents` reaches from a task: a bus ARN naming another account or Region is evaluated, and sent
  to, as the bus of that name in the state machine's. A direct `PutEvents` request under enforcement
  evaluates the ARN as given. All the buses are evaluated before any entry is sent, so one refused
  bus sends nothing. An entry EventBridge would reject, such as one without `Source`, still counts,
  as for a direct `PutEvents`. The EventBridge User Guide states the check on every entry, and the
  refusal of the whole request, for the Custom Event Bus. It does not describe Classic buses, and
  Floci applies the same reading to them.

A request that names no resource has only the role checks in the list above, and its service then
answers it with its own error: no `QueueUrl`, a `TopicArn` or `TargetArn` that is not an SNS ARN or
neither of them, an entry that is not an object, an `EventBusName` that is a malformed ARN, or no
entries at all.

A refused permission is named as the task's other errors from its service are: the integration's
prefix and the exception the service's SDK raises. For SNS that is `AuthorizationErrorException`, the
refusal `Publish` declares and the one a direct `Publish` under enforcement answers with, and for the
others `AccessDeniedException`. `States.Permissions`, and these names for a refusal, are Floci's
reading: they have not been verified against AWS. Only global condition keys are available to the
policies.

Resource policies take part as they do for a direct request under enforcement, for queues, topics and
event buses:

- **SQS:** the queue's own policy (`SetQueueAttributes` or `AddPermission`) or the role's policies
  can allow the send within one account, and across accounts both have to.
- **SNS:** a topic policy can grant `sns:Publish` to a role of the topic's account with no identity
  policy, a Deny in it refuses a role its identity policy allows, and the default policy of a new
  topic admits no role, because no role's call carries `aws:SourceOwner`. Across accounts both the
  role's policies and the topic policy have to allow the publish.
- **EventBridge:** the bus's policy (`PutPermission`) can grant `events:PutEvents` to a role of the
  bus's account that it names, with no identity policy, and a Deny in it refuses a role its identity
  policy allows. A statement naming only the account, the form `PutPermission` writes for a
  `Principal` account id, leaves the decision to that account's IAM policies. Across accounts both the
  role's policies and the bus policy have to allow the send.

A role in another account, named by `Credentials`, is authorized as that role, and the task runs in
its account ([task credentials](#task-credentials)). With enforcement off nothing here is evaluated.

`aws-sdk:eventbridge:putEvents` is one of the [other SDK actions](#aws-sdk-task-integrations), which their service
authorizes.

## Data tasks under IAM enforcement

These tasks and their `.waitForTaskToken` forms are evaluated with
[IAM enforcement](iam.md#resource-based-policies) on, in the same steps and with the same role errors
as [messaging tasks](#messaging-tasks-under-iam-enforcement):

| Resource | Action | Resource evaluated | Refused with |
|---|---|---|---|
| `arn:aws:states:::dynamodb:putItem`, `getItem`, `deleteItem`, `updateItem`, `scan` | `dynamodb:PutItem` and so on | The table `TableName` names | `DynamoDB.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:dynamodb:<api>` | See below | See below | `DynamoDb.AccessDeniedException` |
| `arn:aws:states:::s3:putObject`, `arn:aws:states:::aws-sdk:s3:putObject` | `s3:PutObject` | `arn:<partition>:s3:::<bucket>/<key>` | `S3.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:rdsdata:executeStatement` | `rds-data:ExecuteStatement`, `secretsmanager:GetSecretValue` | `ResourceArn`, `SecretArn` | `RdsData.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:redshiftdata:<api>` | `redshift-data:<Action>` and what authenticates the call | See below | `RedshiftData.AccessDeniedException` |

The `aws-sdk:dynamodb` form is checked as a direct DynamoDB request under enforcement is:

- **Most APIs:** `dynamodb:<Api>` on the table, stream or other resource the request names, an ARN as
  given, or on `*` when it names none, which includes a `putItem` with no `TableName`.
- **`batchGetItem`, `batchWriteItem`:** the API's action on each table in `RequestItems`.
- **`transactWriteItems`, `transactGetItems`:** no action of their own. Each item needs its own, one of
  `dynamodb:PutItem`, `DeleteItem`, `UpdateItem`, `ConditionCheckItem` or `GetItem`, on its table, with
  `dynamodb:EnclosingOperation` available to the policy. A table named by ARN counts for its name, as
  execution reads it in the state machine's account.
- **`listTables`:** its action on the Region's `table/*` collection.
- **`createTable` with `Tags`:** `dynamodb:TagResource` on the table as well, and `dynamodb:CreateTable` with
  each tag as `aws:RequestTag/<key>` and the keys as `aws:TagKeys`, beside its DynamoDB condition keys, as the
  generated tag-on-create table gives a direct `CreateTable`.
- **`executeStatement`:** `dynamodb:PartiQLSelect`, `PartiQLInsert`, `PartiQLUpdate` or `PartiQLDelete`,
  by what the statement does. `batchExecuteStatement` and `executeTransaction` are checked under their
  own names on each table a statement names, as a direct request is.

Every permission is evaluated before the call, so one refused table in a batch or a transaction writes
nothing.

A call on the items of a table encrypted under a customer managed key, or of its index, also needs what DynamoDB asks
AWS KMS for as the role, as a [direct request](dynamodb.md#iam-enforcement) does: `kms:Decrypt` on that key through
DynamoDB, with the table's encryption context. It is the role the task's `Credentials` name that needs it, or else the
execution role. A table under the AWS managed key needs nothing of the role's own. A key KMS no longer uses refuses the
task whatever its role may do. Either refusal fails the task with the integration's `AccessDeniedException`, after its
own permissions are allowed.

An `aws-sdk:dynamodb` task starting an import, an export or a bulk put items operation calls DynamoDB as the same
role, which is then the operation's caller: its reads and writes in Amazon S3, and what S3 asks AWS KMS for them, are
decided against that role's policies, as for a [direct request](dynamodb.md#iam-enforcement).

The `aws-sdk:redshiftdata` form's statement operations (`describeStatement`, `cancelStatement`,
`getStatementResult`, `getStatementResultV2`, `listStatements`, `listSessions`) act on no resource in
the service reference, so they are checked on `*`. The others are checked on the cluster
`ClusterIdentifier` names, the workgroup `WorkgroupName` names, or the target of the session
`SessionId` names, with what an [EventBridge target](eventbridge.md) needs to authenticate:
`secretsmanager:GetSecretValue` on `SecretArn`, `redshift-serverless:GetCredentials` on the workgroup,
`redshift:GetClusterCredentials` on the `dbuser` and `dbname` of a `DbUser`, or
`redshift:GetClusterCredentialsWithIAM` on the `dbname` for a cluster named with neither. A workgroup Floci does
not hold is evaluated on `workgroup/*`.

`secretsmanager:GetSecretValue` on an RDS Data `SecretArn` is what the Aurora user guide says the Data API needs of its
caller: "Data API transparently calls Secrets Manager, which allows (or denies) the user's request for the secret." It
is a generated companion of the Data API's operations, from the guide's minimum policy, so a direct Data API request
needs it too ([RDS Data](rds-data.md)). A `SecretArn` that is not a secret's ARN needs nothing more.

A request whose member names nothing it can reach has only the role checks, and its service answers
it: no `TableName` in an optimized task or no recognised item in a transaction, a transaction's table
ARN that is malformed or in another Region, a DynamoDB `ResourceArn` or similar that is not an ARN, no
`Bucket` or `Key`, an RDS Data `ResourceArn` that is not an ARN, or a Redshift Data request naming no
target. An API a form does not serve keeps its existing answer: `dynamodb:query` is "Unsupported" whether
or not enforcement is on, and `aws-sdk:redshiftdata` answers its own `ValidationException` for an operation
it does not have. The other `aws-sdk:rdsdata` actions are authorized by RDS Data itself, see
[AWS SDK task integrations](#aws-sdk-task-integrations).

The S3 bucket is resolved as a direct request resolves it. A bucket name is one namespace across
partitions, so a task can reach a bucket of another partition, and the object's ARN is evaluated in the
bucket's partition, not the state machine's. A bucket policy takes part as it does for a direct
request: it can grant `s3:PutObject` to a role of the bucket's account with no identity policy, and a
Deny in it refuses a role its identity policy allows. Another account's bucket is `S3.NoSuchBucket` to
an allowed role unless `floci.services.s3.global-bucket-namespace` is on, and with it on both the
role's policy and the bucket's have to allow. A DynamoDB table named by an ARN of another account is
refused, since no table policy can grant it here.

`<prefix>.AccessDeniedException` is Floci's reading for these too and has not been verified against
AWS. A DynamoDB task's policies see the keys a direct request gives: `dynamodb:LeadingKeys` by the
table's partition key, `dynamodb:Attributes`, `dynamodb:Select` and `dynamodb:ReturnValues`, and
`dynamodb:EnclosingOperation` for a transaction's items. The other tasks here see only global condition keys.
Global tables are not treated apart. With enforcement off nothing here is evaluated.

## Job tasks under IAM enforcement

These tasks are evaluated with [IAM enforcement](iam.md#resource-based-policies) on, in the same steps
and with the same role errors as [messaging tasks](#messaging-tasks-under-iam-enforcement). Each action
and resource type comes from the Service Authorization Reference:

| Resource | Action | Resource evaluated | Refused with |
|---|---|---|---|
| `arn:aws:states:::ecs:runTask`, with `.sync` or `.waitForTaskToken` | `ecs:RunTask` | The task definition revision ECS resolves `TaskDefinition` to | `ECS.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:ecs:updateService` | `ecs:UpdateService` | The service the request names | `Ecs.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:ecs:describeServices` | `ecs:DescribeServices` | Each service the request names | `Ecs.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:ecs:listServices` | `ecs:ListServices` | `*` | `Ecs.AccessDeniedException` |
| `arn:aws:states:::elasticmapreduce:createCluster`, `.sync` | `elasticmapreduce:RunJobFlow` | `*` | `EMR.AccessDeniedException` |
| `arn:aws:states:::elasticmapreduce:setClusterTerminationProtection` | `elasticmapreduce:SetTerminationProtection` | `cluster/<ClusterId>` | `EMR.AccessDeniedException` |
| `arn:aws:states:::elasticmapreduce:terminateCluster`, `.sync` | `elasticmapreduce:TerminateJobFlows` | `cluster/<ClusterId>` | `EMR.AccessDeniedException` |
| `arn:aws:states:::elasticmapreduce:addStep`, `.sync` | `elasticmapreduce:AddJobFlowSteps` | `cluster/<ClusterId>` | `EMR.AccessDeniedException` |
| `arn:aws:states:::elasticmapreduce:cancelStep` | `elasticmapreduce:CancelSteps` | `cluster/<ClusterId>` | `EMR.AccessDeniedException` |
| `arn:aws:states:::elasticmapreduce:modifyInstanceFleetByName` | `elasticmapreduce:ListInstanceFleets`, `ModifyInstanceFleet` | `cluster/<ClusterId>` | `EMR.AccessDeniedException` |
| `arn:aws:states:::elasticmapreduce:modifyInstanceGroupByName` | `elasticmapreduce:ListInstanceGroups`, `ModifyInstanceGroups` | `cluster/<ClusterId>` | `EMR.AccessDeniedException` |
| `arn:aws:states:::emr-serverless:createApplication`, `.sync` | `emr-serverless:CreateApplication` | `*` | `EmrServerless.AccessDeniedException` |
| `arn:aws:states:::emr-serverless:startApplication`, `stopApplication`, `deleteApplication`, `.sync` | `emr-serverless:StartApplication` and so on | `/applications/<ApplicationId>` | `EmrServerless.AccessDeniedException` |
| `arn:aws:states:::emr-serverless:startJobRun`, `.sync` | `emr-serverless:StartJobRun` | `/applications/<ApplicationId>` | `EmrServerless.AccessDeniedException` |
| `arn:aws:states:::emr-serverless:cancelJobRun`, `.sync` | `emr-serverless:CancelJobRun` | `/applications/<ApplicationId>/jobruns/<JobRunId>` | `EmrServerless.AccessDeniedException` |
| `arn:aws:states:::sagemaker:createTrainingJob`, `.sync` | `sagemaker:CreateTrainingJob` | `training-job/<TrainingJobName>` | `SageMaker.AmazonSageMakerException` |
| `arn:aws:states:::sagemaker:createModel`, `createEndpointConfig`, `createEndpoint`, `updateEndpoint` | `sagemaker:CreateModel` and so on | As a direct request: the model, endpoint configuration or endpoint the request names | `SageMaker.AmazonSageMakerException` |
| `arn:aws:states:::aws-sdk:sagemakerruntime:invokeEndpoint` | `sagemaker:InvokeEndpoint` | `endpoint/<EndpointName>` | `SageMakerRuntime.SageMakerRuntimeException` |

A task definition is evaluated as the revision it resolves to, so a bare family, `family:revision` and
the ARN give the same resource: `task-definition/<family>:<revision>`. A role allowed only an older
revision is refused a bare family whose latest revision is newer.

The ECS APIs are checked as the same call made directly is, from the generated request resources: a
service is the one of that name in the request's `Cluster`, given by name or ARN, or in `default` with
none, which `updateService` acts on, and a service ARN is evaluated as given as well, so one of another
cluster than the request's needs the action on both. A task definition ECS does not have is evaluated on any
revision, `task-definition/*:*`, and a service or cluster it does not have on the ARN the request
names, so a role allowed nothing is refused before ECS answers.

The EMR and EMR Serverless calls of each API are the ones the Step Functions guide's table for the integration links,
generated from it. A ByName API needs its `List` action as well as its `Modify` one, as the table says it reads the
cluster's fleets or groups to find the id: "At runtime the InstanceFleetId is determined automatically by the service
integration by calling ListInstanceFleets and parsing the result."

`.sync` starts its job with the starting call only: a job cannot fail midway through its wait for lack of a
Describe permission. When a `.sync` task ends before its job does, on its `TimeoutSeconds`, the execution's
timeout, a failed sibling branch or a `StopExecution`, Step Functions makes "a best-effort attempt to cancel the
task", and that call is evaluated: `ecs:StopTask` for each task of a `runTask`, `elasticmapreduce:CancelSteps` for
an `addStep`, `sagemaker:StopTrainingJob` for a `createTrainingJob`, `emr-serverless:CancelJobRun` for a
`startJobRun` (or the application's stop or delete for the
application APIs), and `states:StopExecution` for a [nested execution](#nested-workflows). Each is checked as the same
call made directly is, as the role the task's calls run as, its `Credentials` role or else the execution role. A
refused call is not made and the job runs on, as the guide says: "Cancelling a task requires permission to Cancel,
Stop, Terminate, or Delete API actions ... If these permissions are missing from your role, Step Functions will be
unable to cancel your task and you may accrue additional charges while it continues to run." The task ends as it
would have anyway. A `createCluster.sync` cancels nothing, though its policy grants
`elasticmapreduce:TerminateJobFlows`: "Step Functions does not terminate an Amazon EMR cluster automatically if
execution is stopped."

What each `.sync` integration also needs, from the policies the Step Functions guide's page for it gives that pattern,
is generated: the call polling the job (such as `ecs:DescribeTasks` or `elasticmapreduce:DescribeStep`), the
EventBridge rule actions the guide names for job events, and the call cancelling it. Floci waits on its own jobs, so
it evaluates only the cancelling call; the polling and rule actions are accepted but not needed here.

The roles and tags an ECS or EMR API sends are checked from the same generated tables a direct request is.
`runTask` needs `iam:PassRole`, passed to `ecs-tasks.amazonaws.com`, on its task definition's task role and
execution role and on a `TaskRoleArn` or `ExecutionRoleArn` override. `createCluster` needs it on its
`ServiceRole`, the role of its `JobFlowRole` instance profile and its `AutoScalingRole`, each passed to the
service the generated data names. The `Tags` of a `runTask` need `ecs:TagResource`, with `ecs:CreateAction`
set to `RunTask`, on the task definition the call is checked on, and the `Tags` of a `createCluster` need
`elasticmapreduce:AddTags` on `*`, since `RunJobFlow` has no resource type. Both calls are checked with each tag as
`aws:RequestTag/<key>` and the keys as `aws:TagKeys` too. The tags checked are the ones the resource gets:
`runTask` passes its `Tags`, `PropagateTags` and `EnableECSManagedTags` to ECS as a direct `RunTask` does, and
`createCluster` its `Tags` to `RunJobFlow`. The generated data gives `AddJobFlowSteps` no role, so `addStep`
needs no `iam:PassRole`.

An EMR Serverless API is checked as the same request made directly is, from the generated tables, on the
request the integration sends: `startJobRun` also needs `iam:PassRole` on its `ExecutionRoleArn`, passed to
`emr-serverless.amazonaws.com`, and `createApplication` and `startJobRun` need `emr-serverless:TagResource`
for the `Tags` they send, on the application a create makes or the one a job run is checked on, with each
tag as `aws:RequestTag/<key>` and the keys as `aws:TagKeys`, which the API's own action is checked with too.

A SageMaker API is checked the same way: `createTrainingJob` also needs `iam:PassRole` on its `RoleArn`, and
`createModel` and `createEndpointConfig` on their `ExecutionRoleArn`, passed to `sagemaker.amazonaws.com`. The
`Tags` of a create need `sagemaker:AddTags`.

A request naming nothing it can reach has only the role checks, and its service answers it: no
`TaskDefinition`, no `ClusterId`, no
`ApplicationId`, or a `cancelJobRun` without `JobRunId`. A form an integration does not serve keeps
its answer: `.waitForTaskToken` on EMR and EMR Serverless and `.sync` on an EMR API with no wait are
"Unsupported" whether or not enforcement is on, and so is any API Floci does not have.

`<prefix>.AccessDeniedException` is Floci's reading for these too and has not been verified against
AWS; the prefix is the one each integration's other errors carry. EMR's own errors reach a task as
`EMR.AmazonElasticMapReduceException` unless EMR models them, so AWS may word this one that way. Each call is
checked with the condition keys the same request made directly carries, from the generated request condition key
table, such as the cluster a `runTask` runs on as `ecs:cluster` and the role an `addStep`'s step runs as, its
`ExecutionRoleArn`, as `elasticmapreduce:ExecutionRoleArn`, beside `iam:PassedToService`, the tag keys and
`ecs:CreateAction` above. With enforcement off nothing here is evaluated.

## Control tasks under IAM enforcement

With `floci.services.iam.enforcement-enabled`, these tasks are authorized like the
[messaging tasks](#messaging-tasks-under-iam-enforcement), in the same order. Each action and resource
type comes from the Service Authorization Reference:

| Resource | Action | Resource evaluated | Refused with |
|---|---|---|---|
| `arn:aws:states:::aws-sdk:scheduler:createSchedule`, `updateSchedule`, `deleteSchedule` | `scheduler:CreateSchedule` and so on | As a direct request: `schedule/<GroupName>/<Name>`, Scheduler's `default` for a group left out | `Scheduler.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:cloudformation:<api>` | `cloudformation:<Action>` | See below | `CloudFormation.AccessDeniedException` |
| `arn:aws:states:::http:invoke` | `states:InvokeHTTPEndpoint`, `events:RetrieveConnectionCredentials`, `secretsmanager:GetSecretValue`, `secretsmanager:DescribeSecret` | The state machine, the connection, the connection's secret | `States.Http.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:ec2:describeRegions` | `ec2:DescribeRegions` | `*` | `Ec2.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:lambda:listEventSourceMappings` | `lambda:ListEventSourceMappings` | `*` | `Lambda.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:lambda:updateEventSourceMapping` | `lambda:UpdateEventSourceMapping` | `event-source-mapping:<UUID>` | `Lambda.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:secretsmanager:describeSecret` | `secretsmanager:DescribeSecret` | As a direct `DescribeSecret`: the secret's stored ARN, suffix included, or `secret:<SecretId>-??????` for a name no secret goes by | `SecretsManager.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:sfn:startExecution`, `startSyncExecution` | `states:StartExecution`, `states:StartSyncExecution` | The child state machine | `Sfn.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:sfn:sendTaskSuccess`, `sendTaskFailure` | `states:SendTaskSuccess`, `states:SendTaskFailure` | The activity or state machine waiting on the token | `Sfn.AccessDeniedException` |
| `arn:aws:states:::aws-sdk:sfn:describeMapRun` | `states:DescribeMapRun` | The Map Run | `Sfn.AccessDeniedException` |
| `arn:aws:states:::states:startExecution`, with `.sync`, `.sync:2` or `.waitForTaskToken` | `states:StartExecution` | The child state machine | `StepFunctions.AccessDeniedException` |

A CloudFormation action is evaluated as the same request made directly is, from the generated request resources:
on the stack or stack set the request names, under the id CloudFormation holds for it, so a name and the id it
stands for are one resource: `stack/<StackName>/<id>` and `stackset/<StackSetName>:<id>`. A stack or stack set
CloudFormation does not hold has its id open, `stack/<StackName>/*` or `stackset/<StackSetName>:*`, and a stack
id it does not hold is evaluated as given. A request naming its stack by no `StackName` (a change set by its ARN
alone, a `describeStackResources` by `PhysicalResourceId` alone, a `describeStacks` or `getTemplateSummary` with
none) is on `*`, as are `validateTemplate`, `listStacks`, `listExports`, `createStackSet`, `listStackSets`,
`describeOrganizationsAccess` and `activateOrganizationsAccess`, which have no resource type. An API the handler
does not serve is evaluated the same way, and the task then fails with `CloudFormation.CloudFormationException`.

The roles and tags a Scheduler or CloudFormation API sends are checked from the same generated tables a direct
request is. `createSchedule` and `updateSchedule` need `iam:PassRole` on their `Target`'s `RoleArn`, passed to
`scheduler.amazonaws.com`. A stack operation needs it on the `RoleARN` it names, and `createStackSet` and
`updateStackSet` on the administration role, the default `AWSCloudFormationStackSetAdministrationRole` of a
self-managed StackSet naming none among them, each passed to `cloudformation.amazonaws.com`. The `Tags` of
`createStack`, `updateStack`, `createChangeSet`, `createStackSet` and `updateStackSet` need
`cloudformation:TagResource`, with `cloudformation:CreateAction` set to the operation, on the stack or stack set
it acts on or the one it makes: the stack a `createStack` makes, `stack/<StackName>/*`, the stack set a
`createStackSet` makes or the change set a `createChangeSet` makes. The operation
itself is checked with each tag as `aws:RequestTag/<key>` and the keys as `aws:TagKeys`. A schedule takes no tags.

An HTTP Task needs what the Developer Guide lists: "Your state machine execution role must have the following
permissions for an HTTP Task to call an HTTPS API", generated from the guide's list and its example policy, in that
order. `states:InvokeHTTPEndpoint` has no resource type in the Service Authorization Reference, and the guide scopes it
to the state machine ("You can scope `states:InvokeHTTPEndpoint` permissions to a specific state machine by specifying
a state machine ARN in the policy statement's `Resource` field"), so the state machine is what is evaluated. It is
given `states:HTTPEndpoint` and `states:HTTPMethod`, the keys the guide's policy conditions, each from the field whose
example the condition matches: `ApiEndpoint` as resolved, without `QueryParameters`, and `Method`.
`events:RetrieveConnectionCredentials` is evaluated on the connection the task names, and the two Secrets Manager
actions on the secret EventBridge keeps the connection's credentials in. A connection EventBridge does not hold has no
secret to evaluate, and the task then fails reading it.

A nested `states:startExecution` task does not refuse its execution role for not existing or not
trusting Step Functions, as a Lambda task does not. It only needs the action, which a role that does not
exist does not have. `.sync` needs the starting call alone, not `states:DescribeExecution`, `states:StopExecution`
or the EventBridge permissions the CDK grants for its wait. With `Credentials`, a nested task other than
the `.waitForTaskToken` form keeps the checks and errors of
[task credentials](#task-credentials).

Every integration that evaluates a role is refused on its `.waitForTaskToken` form the same way: the refused
task starts nothing and waits for nothing. With the permission, it calls its service and then waits on its
token.

A request naming nothing it can reach has only the role checks, and its service answers it: no `Name`, no
`SecretId`, no `UUID`, no `ApiEndpoint`, a `StateMachineArn` or `MapRunArn` that is not one, or a token naming no
task. A secret is evaluated as a direct `DescribeSecret` naming it is, from the generated request resources. An API
Floci does not serve keeps its answer, whatever the role: it is "Unsupported", and the role is not checked, except a
CloudFormation API, which is evaluated as above before the task fails with `CloudFormation.CloudFormationException`.

An activity task is not evaluated: the CDK's own task needs no permission for it, and the worker calling
`GetActivityTask` is authorized by its own request. `Map`'s S3 calls are in
[their own section](#distributed-map-s3-calls-under-iam-enforcement).

`<prefix>.AccessDeniedException` and `States.Http.AccessDeniedException` are Floci's reading and have not
been verified against AWS; a nested task with `Credentials` reports a refused action as
`StepFunctions.AWSStepFunctionsException` or `Sfn.SfnException` instead, so a state machine catching this should
name both. Each call is checked with the condition keys the same request made directly carries, from the generated
request condition key table, such as the service role a `createStack` names as `cloudformation:RoleArn`, beside the
condition keys above, `iam:PassedToService` and global ones. With enforcement off nothing here is evaluated.

## Distributed Map S3 calls under IAM enforcement

With `floci.services.iam.enforcement-enabled`, a Distributed `Map` makes its S3 calls as its execution role, which
has to exist and to trust `states.amazonaws.com`. Each permission is evaluated before the call that needs it, on the
ARN a direct request is checked on, in the bucket's own partition, and the bucket's policy can grant or deny it.

| Field | Form | Action | Resource | Refused with |
|---|---|---|---|---|
| `ItemReader` | `arn:aws:states:::s3:getObject` (`JSON`, `JSONL`, `CSV`) | `s3:GetObject` | `<bucket>/<Key>` | `States.ItemReaderFailed` |
| `ItemReader` | `arn:aws:states:::s3:listObjectsV2` | `s3:ListBucket`, with `s3:prefix` when the request has a `Prefix` | `<bucket>` | `States.ItemReaderFailed` |
| `ResultWriter` | `arn:aws:states:::s3:putObject` | `s3:PutObject` | `<bucket>/<Prefix>/<run id>/SUCCEEDED_0.json`, `manifest.json`, and `FAILED_0.json` when a child failed | `States.ResultWriterFailed` |
| `ItemProcessor` | `"Mode": "DISTRIBUTED"` | `states:StartExecution` | The state machine | `States.Runtime` |

An execution role that does not exist or does not trust Step Functions is refused with `States.Permissions`. A refused
role, reader or writer is a failure of the `Map` state, so its `Retry` and `Catch` apply. The refusal's cause names the
action and the resource.

A refused reader starts no Map run and no child. The Map run starts its children as the execution role, which the
guide's page on Distributed Map policies says needs `states:StartExecution`: "When you include a Distributed Map
state in your workflows, Step Functions needs appropriate permissions to allow the state machine role to invoke the
StartExecution API action for the Distributed Map state." That action, and the resource type it is checked on, are
generated from the page. A refusal fails the Map run before its first child, with no child started, and fails the
execution with `States.Runtime`, which no `Retry` or `Catch` applies to. A refused writer fails the Map run after its
children have run, as any other `ResultWriter` failure does. The keys of an export are known before its first write,
so all of them are evaluated first and a refusal of any leaves nothing in the bucket.

The export writes each file in a single `PutObject`, so the rest of what the guide's policy for writing grants,
`s3:GetObject`, `s3:ListMultipartUploadParts` and `s3:AbortMultipartUpload`, and the KMS actions for a bucket
encrypted with a key, is generated from the page but not needed here. So is `states:DescribeExecution` on the
children, which the policy for running a Map grants. [Redriving](#redriving-executions) a Map Run needs what the guide's
policy for it grants, `states:RedriveExecution` on the `STANDARD` children, and fails with `States.Runtime` without it.

A request naming nothing it can reach has only the role checks, and is answered as it would be without them: no
`Bucket` or `Key`, or a bucket S3 does not have once the role is allowed. The `ResultWriter` Region check comes after
the evaluation. `PARQUET` and `MANIFEST` make no S3 call here, so they keep their `States.ItemReaderFailed` whatever
the role. A `WriterConfig` with no `Resource` and a Map over its input make no S3 call either, and need nothing but
starting the children. An inline `Map` starts none, and needs nothing. The tasks inside `ItemProcessor` are evaluated
as any other task.

A `Map` has no credentials of its own here: `Credentials` on the state, or inside `ItemReader` or `ResultWriter`, is
not read. An execution with a [mock test case](#mocked-service-integrations) is evaluated on these calls too: a test
case cannot mock a `Map`, so its S3 calls stay real, as an unmocked task's call in that execution does. `States.ItemReaderFailed` and `States.ResultWriterFailed` for a refusal are Floci's
reading and have not been verified against AWS.

## Task credentials in history

A task that declares `Credentials` records the resolved role in the `taskCredentials.roleArn` of its
`TaskScheduled` or `LambdaFunctionScheduled` event, with enforcement on or off. With enforcement off,
`Credentials` that do not resolve are left out of the event and the task runs as if they were not
there. `ActivityScheduled` has no such member, as in the AWS model.

## AWS SDK task integrations

A resource of the form `arn:aws:states:::aws-sdk:<service>:<action>` calls the service's API and
returns its response. Two conventions separate that result from the same API's wire response, and
both are AWS's:

- **Field names are the SDK's**, so a `startDate` on the wire is a `StartDate` in the task result.
- **A timestamp is an ISO-8601 string** such as `2026-08-28T20:34:59.712Z`, where the wire response
  carries epoch seconds.

A failure names the SDK exception class, which always ends in `Exception`:
`StartExecution` answers a missing state machine with the error code `StateMachineDoesNotExist` on
the wire and the task fails with `Sfn.StateMachineDoesNotExistException`.

| Resource | Result | Notable failure |
| --- | --- | --- |
| `arn:aws:states:::aws-sdk:ecs:updateService` | `{Service}` | `Ecs.ServiceNotFoundException` |
| `arn:aws:states:::aws-sdk:ecs:listServices` | `{ServiceArns, NextToken?}` | `Ecs.ClusterNotFoundException` |
| `arn:aws:states:::aws-sdk:ecs:describeServices` | `{Services, Failures}` | Missing services appear in `Failures` |
| `arn:aws:states:::aws-sdk:lambda:listEventSourceMappings` | `{EventSourceMappings, NextMarker?}`, paged by `MaxItems` and `Marker` | `Lambda.InvalidParameterValueException` |
| `arn:aws:states:::aws-sdk:lambda:updateEventSourceMapping` | mapping metadata, including `UUID` | `Lambda.ResourceNotFoundException` |
| `arn:aws:states:::aws-sdk:sagemakerruntime:invokeEndpoint` | `{Body, ContentType, InvokedProductionVariant}` (see [Amazon SageMaker tasks](#amazon-sagemaker-tasks)) | `SageMakerRuntime.ModelErrorException` when the model container answers an error |
| `arn:aws:states:::aws-sdk:secretsmanager:describeSecret` | secret metadata, including `VersionIdsToStages` | `SecretsManager.ResourceNotFoundException` |
| `arn:aws:states:::aws-sdk:sfn:startExecution` | `{ExecutionArn, StartDate}` | `Sfn.ExecutionAlreadyExistsException` when `Name` is reused on a Standard child |
| `arn:aws:states:::aws-sdk:sfn:startSyncExecution` | execution envelope | `Sfn.StateMachineTypeNotSupportedException` for a Standard child |
| `arn:aws:states:::aws-sdk:sfn:sendTaskSuccess` | `{}` | `Sfn.InvalidTokenException` when no task is waiting on the token |
| `arn:aws:states:::aws-sdk:sfn:sendTaskFailure` | `{}` | `Sfn.InvalidTokenException` |
| `arn:aws:states:::aws-sdk:rdsdata:executeStatement` | RDS Data statement result | `RdsData.BadRequestException` for an invalid request |
| `arn:aws:states:::aws-sdk:redshiftdata:executeStatement` | Data API statement handle (`Id`, `CreatedAt`, ...) | `RedshiftData.ValidationException` for an invalid request |
| `arn:aws:states:::aws-sdk:redshiftdata:describeStatement` | statement status, `ResultRows` | `RedshiftData.ResourceNotFoundException` for an unknown `Id` |
| `arn:aws:states:::aws-sdk:scheduler:createSchedule` | `{ScheduleArn}` | `Scheduler.ConflictException` when the name is taken |
| `arn:aws:states:::aws-sdk:scheduler:updateSchedule` | `{ScheduleArn}` | `Scheduler.ResourceNotFoundException` |
| `arn:aws:states:::aws-sdk:scheduler:deleteSchedule` | `{}` | `Scheduler.ResourceNotFoundException` |
| `arn:aws:states:::aws-sdk:sns:publish` | `{MessageId}` | `Sns.NotFoundException` when the topic does not exist |

Every other action of a service Floci has works in the same way, such as `aws-sdk:kms:describeKey`,
`aws-sdk:lambda:invoke`, `aws-sdk:s3:getObject`, `aws-sdk:iam:getRole` or `aws-sdk:eventbridgev2:putEvents`. Floci sends
the request to its own endpoint as the task's role, so the service answers it as it answers a client. An action of
another service, or one that
[Step Functions does not support](https://docs.aws.amazon.com/step-functions/latest/dg/supported-services-awssdk.html),
fails with `Unsupported resource`.

- `Parameters` or `Arguments` that do not read as the request fail the execution with `States.Runtime`.
- An object or an array given to a text member is sent as its JSON text.
- A call that outlasts the `TimeoutSeconds` of its task or of the state machine ends as a `.sync` wait does, see
  [Timeouts](#timeouts).
- A blob in the response is its decoded text. As on AWS, bytes that are not UTF-8 become U+FFFD, so a later task
  cannot use the `CiphertextBlob` of a `kms:encrypt`. In a body that the SDK streams, such as that of
  `s3:getObject`, they fail the task with `InvalidContent` instead.
- An error the service's model does not have is named after the service, such as `Kms.KmsException`. The answer to
  `s3:headObject` and `s3:headBucket` has no body, so their errors have no message of the service, as on AWS.
- The ids in most Route 53 results have no path, as in the AWS SDK for Java. A hosted zone is `Z1D633PJN98FT9`, not
  `/hostedzone/Z1D633PJN98FT9`.
- With [IAM enforcement](iam.md#resource-based-policies) on, the execution role has to trust Step Functions, and the
  service decides what the task's role may do, as for a client's request.

An `aws-sdk:cloudformation` task gives its result and names its errors in the same way, such as
`CloudFormation.CloudFormationException` for a stack that does not exist. Floci runs it without a request to its own
endpoint, so it differs in these points:

- Its `Parameters` or `Arguments` are not checked against the API. A text member such as `TemplateBody` takes text
  only, and `listStacks` takes `StackStatusFilter` where AWS takes `StackStatusFilters`.
- The `TimeoutSeconds` of its task does not cut the call.
- Step Functions checks the role itself, see [Control tasks](#control-tasks-under-iam-enforcement). A refused call is
  `CloudFormation.AccessDeniedException` where AWS gives `CloudFormation.CloudFormationException`.
- An action that CloudFormation does not have fails with `CloudFormation.CloudFormationException`, not with
  `Unsupported resource`.

Callback tokens are owned by the execution account and region. Foreign-account callbacks return
`AccessDeniedException`; callbacks sent to another region and unknown tokens return `InvalidToken`.
Recently closed tokens return `TaskTimedOut`. Closed-token classification retains at most 1,024 tokens for five minutes; older
or evicted tokens return `InvalidToken`. Invalid JSON output leaves a pending token available
for a corrected callback. Token state remains in memory.

The six ECS, Lambda mapping, and Secrets Manager management tasks above delegate
to the existing local service handlers in the execution account and state-machine
region. They use PascalCase request/response members and ISO-8601 response
timestamps. Opaque dictionary keys, including secret version IDs and ECS log
options, retain their original spelling. `describeSecret` returns metadata without
the secret value. Disabled services fail with a catchable service exception.

Lambda `updateEventSourceMapping` tasks identify the mapping with `Uuid` in
JSONPath `Parameters` or JSONata `Arguments`, following the Step Functions SDK
parameter spelling. The direct Lambda API and existing task-result fields retain
their `UUID` spelling.

ECS `listServices` supports the same `MaxResults` and opaque `NextToken` as the
direct ECS API. Lambda `listEventSourceMappings` tasks page like the direct Lambda API:
`MaxItems` from 1 to 10,000, at most 100 mappings per result, and `NextMarker` to pass back as
`Marker`. Under IAM enforcement the [ECS](#job-tasks-under-iam-enforcement)
and [Lambda and Secrets Manager](#control-tasks-under-iam-enforcement) ones evaluate the
state-machine execution role's per-action IAM policies. Name-based lookups use the
execution scope; explicit ARNs retain the underlying service's cross-account lookup
behavior. The underlying services' validation still applies. They implement
request-response calls, without job-completion polling.

For example, force a deployment of an existing disposable service:

```json
{
  "StartAt": "Restart",
  "States": {
    "Restart": {
      "Type": "Task",
      "Resource": "arn:aws:states:::aws-sdk:ecs:updateService",
      "Parameters": {"Cluster": "example", "Service": "example", "ForceNewDeployment": true},
      "End": true
    }
  }
}
```

Redshift Data API execution returns a statement `Id` before SQL completes. Follow the
`executeStatement` task with `describeStatement`, a Choice on `Status`, and a Wait state
before polling again. Read results only after `FINISHED`; route `FAILED` and `ABORTED`
to the workflow's failure path. `WithEvent=true` can also route the terminal status
through EventBridge.

Scheduler create and update tasks accept `StartDate` and `EndDate` as RFC 3339 strings, including
offsets and fractional seconds. The direct Scheduler API continues to use numeric epoch seconds.
Structured JSON values supplied as `Target.Input` are serialized once to the Scheduler API's string
field. Textual JSON remains unchanged, and malformed text reaches the existing Scheduler validation.

`sendTaskSuccess` and `sendTaskFailure` resolve a token a `.waitForTaskToken` task is parked on. A
token nobody is waiting for fails the calling task rather than reporting a delivery that never
happened.

`rdsdata:executeStatement` uses the existing RDS Data API implementation. Task arguments use SDK
PascalCase names such as `ResourceArn`, `SecretArn`, `Sql` and `Parameters`; the adapter translates
them to the direct API shape and returns a recursively PascalCase result. Other RDS Data actions are
not routed through Step Functions yet.

Every Redshift Data API action Floci implements is reachable as `aws-sdk:redshiftdata:<action>`
(`executeStatement`, `batchExecuteStatement`, `describeStatement`, `getStatementResult`,
`getStatementResultV2`, `listStatements`, `cancelStatement`, `listDatabases`, `listSchemas`,
`listTables`, `describeTable`). Arguments and results keep the Data API's PascalCase names, and
`CreatedAt` and `UpdatedAt` are ISO-8601 strings. Use `ClusterIdentifier` for a provisioned cluster
or `WorkgroupName` for a Serverless workgroup. A statement that fails in SQL is not a task failure:
`executeStatement` succeeds and `describeStatement` reports `Status: FAILED`, as on AWS. There is no
`.sync` variant, as on AWS.

## Publishing to SNS

`arn:aws:states:::sns:publish` calls the SNS Publish API with the task's parameters and returns the
Publish response, `{MessageId}`. `TopicArn`, `TargetArn`, `PhoneNumber`, `Message`, `Subject`,
`MessageStructure`, `MessageAttributes`, `MessageGroupId` and `MessageDeduplicationId` are the API's
own fields, so a FIFO topic needs a `MessageGroupId` here just as it does from the SDK. A `Message`
given as an object rather than a string is published as its JSON text, which is how a
`.waitForTaskToken` task hands its token to the subscriber:

```json
{
  "Type": "Task",
  "Resource": "arn:aws:states:::sns:publish.waitForTaskToken",
  "Parameters": {
    "TopicArn": "arn:aws:sns:us-east-1:000000000000:myTopic",
    "Message": {
      "Input.$": "$.message",
      "TaskToken.$": "$$.Task.Token"
    }
  },
  "End": true
}
```

A failure names the SDK exception class under the `SNS.` prefix, so a topic that does not exist
fails the task with `SNS.NotFoundException` and a missing `Message` with
`SNS.InvalidParameterException`. `arn:aws:states:::aws-sdk:sns:publish` is the same call under the
`Sns.` prefix, as the AWS SDK integration table above shows.

## Publishing events

`arn:aws:states:::events:putEvents` returns the PutEvents response itself, `Entries` and
`FailedEntryCount`, and one rejected entry fails the whole task with `EventBridge.FailedEntry`. The
cause is the response serialized as a string, so a `Catch` can read which entry was rejected:

```json
{"FailedEntryCount":1,"Entries":[{"EventId":"08cbdc46-…"},{"ErrorCode":"InvalidArgument","ErrorMessage":"Parameter Source is not valid. Reason: Source is a required argument."}]}
```

The optimized integration accepts `Detail` as a JSON object in JSONPath and JSONata workflows. It
serializes that object once for the EventBridge request, preserving nested values and escaped text.
The direct EventBridge API continues to accept its native string-valued `Detail` field.

An entry addressed to an event bus that does not exist is accepted with an `EventId`, as in AWS, and
dropped, so it does not fail the task.

## JSONata expressions are validated when the state machine is created

A JSONata expression runs with no context item: the execution input arrives as `$states.input`
and a variable written by `Assign` as `$name`. A path that starts from neither reads a context
item that does not exist, and AWS refuses the whole definition:

```
An error occurred (InvalidDefinition) when calling the CreateStateMachine operation:
Invalid State Machine Definition: 'UNSUPPORTED_JSONATA_EXPRESSION: Reference to 'phone' at the
top level is not supported. at /States/E/Output/v'
```

Floci refuses it too, from `CreateStateMachine`, `UpdateStateMachine` and
`ValidateStateMachineDefinition`, with that message and that location. Write
`$states.input.phone` to read the input and `$phone` to read a variable: an earlier `Assign` of
`phone` does not put a bare `phone` in scope on AWS either.

Only the first step of a path is read against the top-level context, so a name in a later step,
in a predicate, in a sort term or in a grouping expression on that path stays legal:
`$states.input.items[value > 3]` and `$states.input.items{'k': value}` are accepted. A grouping
expression on a bare variable is different: `$p{$string(user_id): $max(id)}` names `user_id` and
`id` at the top level and is refused, as AWS refuses it. A lambda body keeps the context of the
expression that defines it, so `$map($states.input.a, function($x){ b })` does name `b` at the
top level.

A JSONata expression that fails to parse, such as `{% a[1,2) %}`, is refused the same way, with
`INVALID_JSONATA_EXPRESSION` and the parser's own message at the field's location. `$$`, the
reference to the top-level context, is refused under `UNSUPPORTED_JSONATA_EXPRESSION` with the
message `Reference to '$$' is not supported.`; so is `$states.errorOutput` outside the one place it
resolves, a catcher's own `Output` or `Assign`.

A definition is refused outright, with no state machine created, for a graph that never reaches a
terminal state (`MISSING_END_STATE`), for a `StartAt`, `Next`, `Default` or `Catch[].Next` naming a
state absent from its container or a state nothing transitions to (`MISSING_TRANSITION_TARGET`),
and for a field the state type does not carry: `TimeoutSeconds` only on `Task`, and `Catch`/`Retry`
only on `Task`, `Parallel` and `Map`.

## A state's QueryLanguage, and the fields it may carry

A state's query language is JSONPath when its `QueryLanguage` field is exactly the string
`"JSONPath"`, the state machine's when the field is absent, and JSONata for any other value: the
wrong case, an unknown string and a non-string alike. A state inside a `Map`'s `ItemProcessor` or `Iterator`, or
inside one of a `Parallel`'s `Branches`, falls back to the **state machine's** language and not to
the enclosing `Map`'s or `Parallel`'s, which the Amazon States Language calls independent of it. The
enclosing state's own fields, `Items` and `MaxConcurrency` among them, do use its own language.

Three more refusals, each measured against `ValidateStateMachineDefinition` on real AWS:

- A field that belongs to the other query language, at the state's path with no field suffix:
  `The QueryLanguage is set to 'JSONPath', but field 'Output' is only supported for the 'JSONata'
  QueryLanguage`, and the mirror of it for `InputPath`, `OutputPath`, `ResultPath`,
  `ResultSelector`, `Parameters`, `Result`, `ItemsPath` and `MaxConcurrencyPath` on a JSONata
  state. `Assign` belongs to neither list: AWS accepts it on both.
- A state declaring `"QueryLanguage": "JSONPath"` under a `JSONata` state machine:
  `'QueryLanguage' can not be 'JSONPath' if set to 'JSONata' for whole state machine`, again at the
  state's path. A JSONata machine cannot be reverted one state at a time; the upgrade in the other
  direction is allowed. That diagnostic is the whole answer for that state, so the fields its
  refused language forbids are not reported on top of it, while every other check still runs.
- `QueryLanguage` on the `ItemProcessor`, `Iterator` or branch object itself, which is not a state:
  `Field 'QueryLanguage' is not supported` at `/States/M/ItemProcessor`.

A `QueryLanguage` value outside the enum is reported at the field, `/States/X/QueryLanguage` or
`/QueryLanguage`, with `Value should be one of the following: [JSONPath, JSONata]`, and a
non-string value with `Expected value of type [STRING]`. That diagnostic is independent of the
resolution above, so `"jsonpath"` is a JSONata state that also carries it, and it is not a
downgrade: only the exact string `"JSONPath"` under a JSONata machine is.

Locations follow AWS: the two messages above point at the state, `/States/X`, while every other
schema error points at the offending field, `/States/X/MaxConcurrency`.

## Mocked service integrations

Floci supports the Step Functions Local mock configuration format
(`MockConfigFile.json`). This lets a Task state return a predefined result or error
instead of calling the integrated service. It is the standard way to unit test `Catch`
and `Retry` branches, and it also lets you execute state machines whose integrations
Floci does not implement yet.

Point `SFN_MOCK_CONFIG` at the mock configuration file and start an execution against
`<stateMachineArn>#<testCaseName>`:

```bash
# docker run -e SFN_MOCK_CONFIG=/tmp/mock.json -v ./MockConfigFile.json:/tmp/mock.json ...
aws stepfunctions start-execution \
  --state-machine-arn "$SM_ARN#Throw422" \
  --input '{}' \
  --endpoint-url $AWS_ENDPOINT_URL
```

```json
{
  "StateMachines": {
    "Test": { "TestCases": { "Throw422": { "Call API": "ApiFailure" } } }
  },
  "MockedResponses": {
    "ApiFailure": {
      "0": { "Throw": { "Error": "ApiGateway.422", "Cause": "Unprocessable" } }
    },
    "ApiSuccess": {
      "0-1": { "Return": { "StatusCode": 200, "ResponseBody": { "id": 1 } } }
    }
  }
}
```

Each test case maps a state name to a `MockedResponses` entry. Each mocked response is
keyed by retry attempt (`"0"`, `"1"`, or a range like `"1-2"`), so a state can fail on
the first attempt and succeed on a retry. `Return` supplies the task result. `Throw`
fails the task with the given `Error` and `Cause`, which flow through `Retry` and
`Catch` unchanged. States not named in the test case run their real integration, so
mocked and real service calls can be combined in one execution. The file is re-read
when it changes, so it can be edited without restarting Floci.

Behavior was verified against Step Functions Local 2.0.0. As there, `StartSyncExecution`
rejects a test case suffix with `UnsupportedOperation` and does not strip a bare trailing
`#`, a bare trailing `#` on `StartExecution` runs the execution unmocked, and a retry
attempt with no mocked entry fails the execution with `States.Runtime`. One intentional deviation: Floci reports an unknown test case and any
invalid mock configuration (unparseable file, bad attempt key, missing `MockedResponses`
entry, `Return` and `Throw` together, `Throw` without `Error`) as a structured 400 error
at `StartExecution`. Step Functions Local instead returns a plain HTTP 500 for most of
these and starts the execution only to fail it with `States.Runtime` for the last two.

A mocked response with no attempt entries (`{}`) is not rejected. As in Step Functions
Local, the execution starts and fails with `States.Runtime` only if the state that names
it is entered. This keeps a generated mock file usable when the collection it was built
from is empty and the state is never reached.

## HTTP Task request bodies

For `arn:aws:states:::http:invoke`, `Transform.RequestBodyEncoding: URL_ENCODED` sends
an object body as form data. Set `Headers.Content-Type` to
`application/x-www-form-urlencoded`. Nested objects use bracketed keys, and text is
percent-encoded as UTF-8. `RequestEncodingOptions.ArrayFormat` supports `INDICES`
(the default), `REPEAT`, `COMMAS`, and `BRACKETS`, following the
[AWS HTTP Task encoding options](https://docs.aws.amazon.com/step-functions/latest/dg/call-https-apis.html#connect-http-task-url-encoding).
`NONE` keeps the JSON-body path unchanged.

Floci currently supports object roots and scalar `COMMAS` arrays. Non-object roots
(other than an absent or null body) and `COMMAS` arrays containing objects or arrays
fail explicitly instead of being silently coerced. These are Floci limitations,
not documented AWS restrictions; their exact AWS behavior has not been verified.

## HTTP Task connections

The EventBridge connection named by `InvocationConfig.ConnectionArn` or
`Authentication.ConnectionArn` authorizes the request: `BASIC` and `OAUTH_CLIENT_CREDENTIALS`
set the `Authorization` header and `API_KEY` sets the named header, as for an API destination.
The connection's `InvocationHttpParameters` are merged over the task's `Headers`,
`QueryParameters` and `RequestBody`, and the connection's value wins on a duplicate key, as
[AWS merges them](https://docs.aws.amazon.com/step-functions/latest/dg/call-https-apis.html#http-task-data-merge).
Body parameters are merged before `Transform` encodes the body. A `RequestBody` that is not a
JSON object fails the task with `States.Runtime` when the connection has body parameters, and a
connection that does not exist fails it with `Events.ConnectionResource.ResourceNotFound`.

## HTTP Task target addresses

Floci sends an HTTP Task's request itself. On AWS it comes from Step Functions' own network, so
Floci keeps it from reaching addresses that only make sense on the machine Floci runs on:

- An `ApiEndpoint` whose host is, or resolves to, a link-local or instance-metadata address
  (`169.254.0.0/16`, `fe80::/10`, `fd00:ec2::254`, and their IPv4-mapped forms) fails the task
  with `States.TaskFailed` before any request is sent.
- Loopback and private addresses stay reachable, so a task can call a service on the host or in a
  neighbouring container. `floci.services.stepfunctions.allow-plaintext-http` allows plain HTTP
  to those addresses; it does not lift the rule above.
- A redirect is not followed. A `3xx` answer is the task's result, and fails it as
  `States.Http.StatusCode.<code>` like any answer outside `2xx`.
- Floci connects to the address it checked, so a name that answers differently on a second lookup
  cannot lead the request elsewhere. The `Host` header and, over HTTPS, the server name and
  certificate check still use the endpoint's name. The lookup counts against the task's
  `TimeoutSeconds`; one that outlasts it fails the task with `States.Http.Socket`.

An endpoint whose certificate is issued by a private or corporate CA fails the task with
`States.TaskFailed` until that CA is in the `FLOCI_TLS_EXTRA_CA_PATH` file. See
[Trusting Your Own CAs for Outbound Calls](../configuration/tls.md#trusting-your-own-cas-for-outbound-calls).

## Executions abandoned by a restart

An execution runs in the Floci process. When Floci restarts while an execution is `RUNNING`,
no worker survives it, so at startup every execution still stored as `RUNNING` is aborted with no
error and no cause, the shape AWS returns for `StopExecution` called without them:
`DescribeExecution` reports `status` `ABORTED` and a `stopDate`, and leaves the `error` and `cause`
keys out. How many executions the sweep retired is reported once, as a `WARN` log line. Executions
of every account are swept, each written back under its own account. Executions that already
reached a terminal status are left untouched, and so is the status and `stopDate` of one this sweep
aborted on an earlier boot.

Execution history is stored with the execution. While an execution is running, the current history
is checkpointed every 100 events and when the execution reaches a terminal state. A graceful
shutdown flushes the current execution state before the emulator stops. On restart, persisted
history is retained, and a previously running execution is marked `ABORTED` with one
`ExecutionAborted` event appended. After a further restart, the execution is already terminal, so
no additional event is written.

## Execution status change events

Floci publishes AWS-shaped `Step Functions Execution Status Change` events to the **default**
EventBridge bus (`source: aws.states`, `resources: [executionArn]`) for every status a STANDARD
execution enters. Rules that match `aws.states`, for example on `detail.stateMachineArn` or
`detail.status`, fire as they do on AWS. EXPRESS executions emit no events, as on AWS.

| `detail.status` | When |
|---|---|
| `RUNNING` | `StartExecution` creates the execution, including a nested `states:startExecution` |
| `SUCCEEDED` | the execution reaches a terminal state without failing |
| `FAILED` | a `Fail` state, an unhandled error, or a runtime error ends the execution |
| `TIMED_OUT` | the state machine's `TimeoutSeconds` elapses |
| `ABORTED` | `StopExecution` stops the execution |

The `detail` carries every key of AWS's documented event, null when it does not apply:
`executionArn`, `stateMachineArn`, `name`, `status`, `startDate` and `stopDate` (epoch
milliseconds, `stopDate` null while `RUNNING`), `input`, `inputDetails`, `output` and
`outputDetails` (set only on `SUCCEEDED`), `stateMachineVersionArn` and `stateMachineAliasArn`
(null unless the execution was started through one), `error`, `cause`, and the redrive fields.

- A `TIMED_OUT` event names `States.Timeout` as its `error`, except under a customer managed key (below).
- An execution whose data a [customer managed key](#customer-managed-keys) encrypts sends its events without `input`,
  `output`, `error` and `cause`, with `inputDetails.included` (and `outputDetails.included` on `SUCCEEDED`) `false`.
  The guide: "Execution Input, Output, Error, and Cause will not be included for execution status change events for
  workflows that are encrypted using your customer managed AWS KMS key."
- `FAILED`, `TIMED_OUT` and `ABORTED` report `redriveStatus` `REDRIVABLE` with the reason
  `Execution is <status> and is redrivable`, unless the history has reached its limit. `RUNNING` and `SUCCEEDED`
  report `NOT_REDRIVABLE` with `Execution is <status> and cannot be redriven`.
- A redriven execution sends `RUNNING` again, with its new `redriveCount`, its `redriveDate` in epoch milliseconds and
  its original `startDate`.
- As on AWS, when the escaped `input` and escaped `output` together exceed 248 KiB, `input` is
  left out and `inputDetails.included` is `false`. When the escaped `output` alone exceeds
  248 KiB, `output` is left out and `outputDetails.included` is `false`.
  `DescribeExecution` still returns both in full.

Known differences from AWS:

- Executions aborted by the startup sweep described above emit no `ABORTED` event.

## Partitions

Service integration resources carry the partition of the state machine's region
(`arn:aws-cn:states:::lambda:invoke` in China, as the CDK writes them), and Floci dispatches them
in every partition. State machine and execution ARNs follow the region they are created in. See
[AWS Partitions](../configuration/partitions.md).

## API Gateway tasks

`arn:...:states:::apigateway:invoke` supports regional, same-account REST APIs with `POST`,
`IAM_ROLE`, a named stage and resource path, and an object request body without null values.
Headers accept multiple string values and HTTP token names. AWS-reserved headers are rejected.
Literal reserved names, including `Expect`, `Upgrade`, `Authorization` and `Host`, and the
`X-Amz-`, `X-Amzn-` and `X-Forwarded-` prefixes are rejected case-insensitively when a
definition is created, updated or validated, including JSONata arguments and nested workflows.
An explicit `Content-Length` must equal the serialized body size; the HTTP client writes that header.
Private endpoints, resource-policy authentication, query parameters and `AllowNullValues` remain unsupported.

With IAM enforcement enabled, the execution role must trust Step Functions. The task uses its
`Credentials.RoleArn` when supplied, which the execution role must be able to assume. Whether the role may
invoke the API is the API's to decide, as on AWS: Step Functions "assumes the role of the state machine,
signs the request with Signature Version 4 (SigV4), then calls the API". An `AWS_IAM` method checks the
signed request for `execute-api:Invoke` as any signed request, with the role's identity policies,
permissions boundary and SCPs, and a refusal fails the task with `ApiGateway.403`. With enforcement
disabled, missing roles and absent policies do not block execution. Temporary signing credentials are
revoked after each request.

Successful responses preserve their headers and status. JSON response text is parsed regardless of
its content type, matching the live AWS integration; other text remains a string. Non-2xx responses
raise catchable `ApiGateway.<status>` failures.

## Amazon EMR tasks

`arn:...:states:::elasticmapreduce:` serves the optimized EMR integrations the Step Functions guide
lists, request-response for all seven and `.sync` for `createCluster`, `terminateCluster` and
`addStep`. Each one calls Floci's EMR in the state machine's Region, under the guide's field names:

| Resource | EMR calls | Result |
| --- | --- | --- |
| `createCluster` | `RunJobFlow` | `{ClusterId}` |
| `createCluster.sync` | `RunJobFlow`, then `DescribeCluster` until `WAITING` | `Cluster`, then `ClusterId` |
| `setClusterTerminationProtection` | `SetTerminationProtection`, `ClusterId` as `JobFlowIds` | `{}` |
| `terminateCluster` | `TerminateJobFlows`, `ClusterId` as `JobFlowIds` | `{}` |
| `terminateCluster.sync` | the same, then `DescribeCluster` until `TERMINATED` or `TERMINATED_WITH_ERRORS` | `Cluster` |
| `addStep` | `AddJobFlowSteps` with the one `Step`, and `ExecutionRoleArn` when given | `{StepId}` |
| `addStep.sync` | the same, then `DescribeStep` until `COMPLETED` | `Step`, then `StepId` |
| `cancelStep` | `CancelSteps` with the one `StepId` | `{CancelStepsInfo}` |
| `modifyInstanceFleetByName` | `ListInstanceFleets` for the fleet named `InstanceFleetName`, then `ModifyInstanceFleet` | `{}` |
| `modifyInstanceGroupByName` | `ListInstanceGroups` for the group named `InstanceGroupName`, then `ModifyInstanceGroups` | `{}` |

A `.sync` result is the describe call's response with the starting call's result after it. That is
the `createCluster.sync` output recorded on AWS: `Cluster`, the SDK's `SdkHttpMetadata` and
`SdkResponseMetadata`, then `ClusterId`. Floci leaves the SDK metadata out, as it does everywhere.
State machines read an `addStep.sync` result's `Step` (`$.result.Step.Status.State`); its `StepId`,
and `terminateCluster.sync`'s whole result, follow the same rule without a recording of their own.
The timestamps inside are EMR's epoch seconds, which no recording confirms either.

A `.sync` Task records `TaskSubmitted` with the starting call's result, then polls every 100 ms under
the same two clocks as the other `.sync` integrations (see [Timeouts](#timeouts)). A step that ends
`FAILED`, `CANCELLED` or `INTERRUPTED`, and a cluster that terminates before it reaches `WAITING`,
fail the Task with `States.TaskFailed`, the describe response as the cause: a JSON string, which a
`Catch` reads with `States.StringToJson` (for example its `Step.Status.State`). When
the wait ends early, `addStep.sync` cancels its step with `CancelSteps`, as Step Functions "will make
a best-effort attempt to cancel the task": if EMR answers that the cluster is gone or that its release
cannot cancel steps (`InvalidRequestException`), or reports the step past cancelling (a `FAILED` entry in
`CancelStepsInfoList`), the Task ends as it would have; any other failure fails it. A
cluster is never terminated: "Step Functions does not
terminate an Amazon EMR cluster automatically if execution is stopped." EMR in Floci reaches each
state at once, so every wait ends at its first poll.

An error from EMR fails the Task with the SDK exception class under the `EMR.` prefix:
`EMR.InvalidRequestException` and `EMR.InternalServerException` for the two errors EMR models,
`EMR.AmazonElasticMapReduceException` for any other, such as the `ValidationException`
"Specified job flow ID does not exist." that `AddJobFlowSteps` answers for an unknown cluster. The cause is EMR's message; AWS
also appends `(Service: AmazonElasticMapReduce; Status Code: 400; Error Code: ...; Request ID: ...)`.

The integrations refuse what the guide rules out with `States.TaskFailed`, since no source gives
AWS's error; the `createCluster` messages are the guide's own rules, the others Floci's words: a
`createCluster` whose `Instances.KeepJobFlowAliveWhenNoSteps` is not `true` or that carries `Steps`,
an `addStep` without a `Step`, an `InstanceGroupId` or `InstanceFleetId` in a ByName request, and a
name that matches no group or fleet, or more than one. They also refuse a request without the
integration's own fields, before EMR sees it: a `ClusterId` (every API but `createCluster`),
`cancelStep`'s `StepId`, and a ByName request's name. A member EMR itself requires, such as
`TerminationProtected`, is left to EMR, which answers its validation error.
`.waitForTaskToken`, which AWS does not offer for EMR, and `.sync` on any other API fail as an
unsupported resource.

## Amazon EMR Serverless tasks

`arn:...:states:::emr-serverless:` serves the six optimized EMR Serverless integrations the Step
Functions guide lists, each request-response and `.sync`. Each one calls Floci's EMR Serverless in
the state machine's Region:

| Resource | EMR Serverless calls | Result | `.sync` waits until |
| --- | --- | --- | --- |
| `createApplication` | `CreateApplication` | `{ApplicationId, Name, Arn}` | the application is past `CREATING` |
| `startApplication` | `StartApplication` | `{ApplicationId}` | `STARTED` |
| `stopApplication` | `StopApplication` | `{ApplicationId}` | `STOPPED` |
| `deleteApplication` | `DeleteApplication` | `{ApplicationId}` | `TERMINATED` |
| `startJobRun` | `StartJobRun` | `{ApplicationId, JobRunId, Arn}` | the run is `SUCCESS` |
| `cancelJobRun` | `CancelJobRun` | `{ApplicationId, JobRunId}` | the run is `CANCELLED` |

The request is the API's, with its members in PascalCase (`ReleaseLabel`, `JobDriver.SparkSubmit.EntryPoint`,
`ConfigurationOverrides.MonitoringConfiguration`) and the application and run named by `ApplicationId`
and `JobRunId`; the result is the API's response in PascalCase, or `{ApplicationId}` where the API
answers nothing, as the guide's table says. Member names are mapped against botocore's EMR Serverless
model, so a map keeps the keys the state machine wrote: tag keys, `InitialCapacity`'s `DRIVER` and
`EXECUTOR`, and a configuration's `Properties` such as `spark.executor.memory`. A member may be written
in either case, the API's `applicationId` as well as `ApplicationId`. A member the model does not have
is dropped. A request without `ClientToken` gets a random one, as the SDK fills in an
idempotency token; the guide's examples leave it out of requests the API requires it for.

A `.sync` result is the starting call's own result, since the guide finds no difference between
the two responses: state machines read a `createApplication.sync` result's `ApplicationId` and a
`startJobRun.sync` result's `JobRunId`. The Task records `TaskSubmitted` with that result, then
polls `GetApplication` or `GetJobRun` every 100 ms under the same two clocks as the other `.sync`
integrations (see [Timeouts](#timeouts)). A state the wait can no longer end from fails the Task
with `States.TaskFailed` and the `GetApplication` or `GetJobRun` response, in PascalCase, as the
cause: a `startJobRun.sync` run that ends `FAILED` or `CANCELLED`, a `cancelJobRun.sync` run that
ends `SUCCESS` or `FAILED`, an application that is `TERMINATED` before `createApplication.sync` sees
it created, stops or terminates before `startApplication.sync` sees it `STARTED`, or starts or
terminates before `stopApplication.sync` sees it `STOPPED`. No source gives these failures' error or
cause. When the wait ends early, Step Functions "will make a best-effort attempt to cancel the task":
`startJobRun.sync` cancels its run, `startApplication.sync` stops the application and
`createApplication.sync` deletes it, the one call each integration's IAM policy grants beyond its
own and the read it polls with. If EMR Serverless answers that the application or run is gone or past
undoing (`ResourceNotFoundException`, `ValidationException`), the Task ends as it would have; any other
failure fails it. `stopApplication.sync`, `deleteApplication.sync` and
`cancelJobRun.sync` leave the application or run as it is. EMR Serverless in Floci reaches each
application state at once, and a job run's as its configured duration says, so an application's
wait ends at its first poll.

An error from EMR Serverless fails the Task with its code under the `EmrServerless.` prefix, such as
`EmrServerless.ResourceNotFoundException` for an unknown application or
`EmrServerless.ValidationException` "Job run is not in a cancellable state" for a finished run; the
cause is EMR Serverless's message. `EmrServerless` is the exception prefix the guide gives the
service's AWS SDK integration; no record shows the optimized integration's, which differs from the
SDK one for EMR (`EMR.` against `Emr.`). A request without `ApplicationId`, or a `cancelJobRun`
without `JobRunId`, fails with `States.TaskFailed` before EMR Serverless sees it, in Floci's words.
`.waitForTaskToken`, which AWS does not offer for EMR Serverless, and `.sync:2` fail as an
unsupported resource.

## Amazon SageMaker tasks

`arn:...:states:::sagemaker:` serves the
[optimized SageMaker integrations](https://docs.aws.amazon.com/step-functions/latest/dg/connect-sagemaker.html)
below with [Floci's SageMaker](sagemaker.md), in the state machine's Region:

| Resource | Result |
| --- | --- |
| `createTrainingJob` | `{TrainingJobArn}` |
| `createTrainingJob.sync` | the completed job's `DescribeTrainingJob` response |
| `createModel` | `{ModelArn}` |
| `createEndpointConfig` | `{EndpointConfigArn}` |
| `createEndpoint`, `updateEndpoint` | `{EndpointArn}` |

`createTrainingJob.sync` records `TaskSubmitted` once the job is created, then polls `DescribeTrainingJob`
every 100 ms under the same two clocks as the other `.sync` integrations (see [Timeouts](#timeouts)). The times
in its result are epoch milliseconds, where the API itself answers epoch seconds. A job that ends `Failed` or
`Stopped` fails the Task with `States.TaskFailed` and its description as the cause. A Task that ends before its
job does stops the job with `StopTrainingJob`.

The endpoint APIs are request-response only, as in AWS, so a state machine that needs an endpoint `InService`
retries its `invokeEndpoint` or waits. The `createProcessingJob`, `createTransformJob`,
`createHyperParameterTuningJob` and `createLabelingJob` integrations are not served yet and fail as an unsupported
resource, and so does `.waitForTaskToken`, which AWS does not offer for SageMaker.

An error SageMaker's model lists fails the Task under its own name, such as
`SageMaker.ResourceNotFoundException`. Any other, a `ValidationException` or a denied call included, is
`SageMaker.AmazonSageMakerException`. The cause is SageMaker's message.

`arn:...:states:::aws-sdk:sagemakerruntime:invokeEndpoint` takes `EndpointName`, `Body`, `ContentType`, `Accept`
and `TargetModel`. A `Body` that is a string is sent to the model container as it is, which suits `text/csv`, and
an object or array is sent as its JSON text. The result's `Body` is always a string, and an answer that
is not UTF-8 text fails the Task with `States.TaskFailed`. Read a JSON answer with
`States.StringToJson` in JSONPath or `$parse` in JSONata. An error answer from the container fails the Task with
`SageMakerRuntime.ModelErrorException`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_STEPFUNCTIONS_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_STEPFUNCTIONS_ALLOW_PLAINTEXT_HTTP` | `false` | Let HTTP Tasks call plain `http://` endpoints; AWS allows only HTTPS |
| `FLOCI_SERVICES_STEPFUNCTIONS_MAX_WAIT_SECONDS` | `30` | Ceiling in seconds on a `Wait` state pause and a `Retry` backoff |
| `SFN_MOCK_CONFIG` | unset | Path to a Step Functions Local compatible mock configuration file (alias: `FLOCI_SERVICES_STEPFUNCTIONS_MOCK_CONFIG_FILE`) |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a state machine
SM_ARN=$(aws stepfunctions create-state-machine \
  --name my-workflow \
  --definition '{
    "Comment": "Simple workflow",
    "StartAt": "HelloWorld",
    "States": {
      "HelloWorld": {
        "Type": "Pass",
        "Result": {"message": "Hello, World!"},
        "End": true
      }
    }
  }' \
  --role-arn arn:aws:iam::000000000000:role/step-functions-role \
  --query stateMachineArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Start an execution
EXEC_ARN=$(aws stepfunctions start-execution \
  --state-machine-arn $SM_ARN \
  --input '{"key":"value"}' \
  --query executionArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Check status
aws stepfunctions describe-execution \
  --execution-arn $EXEC_ARN \
  --endpoint-url $AWS_ENDPOINT_URL

# Get event history
aws stepfunctions get-execution-history \
  --execution-arn $EXEC_ARN \
  --endpoint-url $AWS_ENDPOINT_URL
```
