# EventBridge Pipes

**Protocol:** REST-JSON
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

| Action | Description |
|---|---|
| `CreatePipe` | Create a new pipe with source, target, and optional enrichment |
| `DescribePipe` | Get pipe details including state and configuration |
| `UpdatePipe` | Update pipe configuration (source, target, role, enrichment, desired state) |
| `DeletePipe` | Delete a pipe |
| `ListPipes` | List all pipes with optional filtering by state and prefix |
| `StartPipe` | Start a stopped pipe |
| `StopPipe` | Stop a running pipe |
| `TagResource` | Add tags to a pipe |
| `UntagResource` | Remove tags from a pipe |
| `ListTagsForResource` | List the tags of a pipe |

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_PIPES_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_PIPES_KAFKA_REST_BRIDGE_DEFAULT_IMAGE` | `ghcr.io/aiven-open/karapace:6.2.4` | Docker image for the Karapace REST Proxy sidecar a Kafka-sourced pipe starts on demand |
| `FLOCI_SERVICES_PIPES_KAFKA_REST_BRIDGE_HOST_PORT_BASE` | `9500` | Start of the host port range allocated to Karapace sidecars |
| `FLOCI_SERVICES_PIPES_KAFKA_REST_BRIDGE_HOST_PORT_MAX` | `9599` | End of the host port range allocated to Karapace sidecars |

A pipe with a Kafka source (MSK or self-managed via `smk://`) starts a Karapace REST Proxy sidecar container on first use, one per distinct `bootstrap.servers` target shared across every pipe reading it, so Docker is required for those pipes even though it is not for the others.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a pipe (SQS to Lambda)
aws pipes create-pipe \
  --name my-pipe \
  --source "arn:aws:sqs:us-east-1:000000000000:source-queue" \
  --target "arn:aws:lambda:us-east-1:000000000000:function:my-function" \
  --role-arn "arn:aws:iam::000000000000:role/pipe-role" \
  --endpoint-url $AWS_ENDPOINT_URL

# Describe a pipe
aws pipes describe-pipe \
  --name my-pipe \
  --endpoint-url $AWS_ENDPOINT_URL

# List all pipes
aws pipes list-pipes \
  --endpoint-url $AWS_ENDPOINT_URL

# Start a pipe
aws pipes start-pipe \
  --name my-pipe \
  --endpoint-url $AWS_ENDPOINT_URL

# Stop a pipe
aws pipes stop-pipe \
  --name my-pipe \
  --endpoint-url $AWS_ENDPOINT_URL

# Update a pipe
aws pipes update-pipe \
  --name my-pipe \
  --target "arn:aws:lambda:us-east-1:000000000000:function:new-function" \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a pipe
aws pipes delete-pipe \
  --name my-pipe \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Listing Pipes

`ListPipes` lists pipes in name order, one page at a time: `Limit` takes 1 to 100 (100 when omitted),
and a `NextToken` answers only the same filters it was issued for.

## Pipe States

- `STARTING` - Pipe is being started
- `RUNNING` - Pipe is actively processing events
- `STOPPING` - Pipe is being stopped
- `STOPPED` - Pipe is stopped and not processing events
- `DELETED` - Pipe has been deleted

## Supported Sources and Targets

Floci emulates EventBridge Pipes with the following supported source and target types:

**Sources:**
- Amazon SQS queues
- Amazon Kinesis streams
- Amazon DynamoDB streams
- Kafka topics (MSK and self-managed via `smk://`)

An SQS, Kinesis or DynamoDB stream source's `DeadLetterConfig` can name an SQS queue or an SNS topic
(AWS accepts both on Kinesis and DynamoDB stream sources). What the message holds depends on the
source: the failed records, except on a DynamoDB stream source (see
[DynamoDB Streams Source](#dynamodb-streams-source)).

**Targets:**
- Lambda functions
- SQS queues
- SNS topics
- EventBridge event buses
- Kinesis streams
- Step Functions state machines
- Amazon Redshift clusters and Redshift Serverless workgroups, through the Data API (see below)

## Redshift Target

A pipe whose target is a Redshift cluster (`arn:aws:redshift:...:cluster:<id>`) or a Redshift Serverless
workgroup (`arn:aws:redshift-serverless:...:workgroup/<id>`) submits its SQL to the Redshift Data API as
a `BatchExecuteStatement`, so the statements of one delivery run as a single transaction. The target
parameters follow `PipeTargetRedshiftDataParameters`:

```bash
aws pipes create-pipe   --name sqs-to-redshift   --source "arn:aws:sqs:us-east-1:000000000000:events"   --target "arn:aws:redshift:us-east-1:000000000000:cluster:warehouse"   --role-arn "arn:aws:iam::000000000000:role/pipe-role"   --target-parameters '{"RedshiftDataParameters":{"Database":"dev","DbUser":"admin","Sqls":["$.body.statement"]}}'   --endpoint-url $AWS_ENDPOINT_URL
```

- `Sqls` is required, with 1 to 40 statements of at most 100,000 characters each; `CreatePipe` and
  `UpdatePipe` reject anything else with `ValidationException`. `Database`, `DbUser`,
  `SecretManagerArn`, `StatementName` and `WithEvent` are passed to the Data API.
- A parameter that is wholly a dynamic path, such as `$.body.statement`, is read from the source event as
  it arrived (for SQS, the path starts at the message, so the body is `$.body`). Input transformation does
  not apply to a Redshift target, and a path that resolves to nothing fails the delivery with
  `ValidationException`. A path embedded in a longer string is sent as written.
- The pipe's role must trust `pipes.amazonaws.com` (an `aws:SourceArn` condition naming the pipe is
  honored) and, with `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, be allowed
  `redshift-data:BatchExecuteStatement` and the action that authenticates the statement
  (`secretsmanager:GetSecretValue`, `redshift:GetClusterCredentials` or
  `redshift-serverless:GetCredentials`). A refusal fails the delivery: on a DynamoDB stream source the
  batch is retried under the source's limits (see DynamoDB Streams Source), on an SQS or Kinesis source
  the record goes to the pipe's dead-letter queue when it has one, and a Kafka record is delivered
  again. The check does not cover `redshift:GetClusterCredentialsWithIAM`, which AWS also requires of a
  cluster target with neither `DbUser` nor `SecretManagerArn`.
- The statements run as the pipe's role: on a Serverless workgroup without `SecretManagerArn`, or a
  cluster with neither `DbUser` nor `SecretManagerArn`, the database user is `IAMR:<role name>`. With
  `DbUser` or `SecretManagerArn` it is that user.
- The Data API accepts the statements and the pipe does not wait for them. A statement that fails afterwards
  is visible through `DescribeStatement`, but does not fail the delivery or get retried. A delivery that is
  retried, because the Data API refused it or the source batch was redelivered, submits its statements
  again, so write statements that tolerate being run twice.
- Each source record is a delivery of its own, as for the other non-Lambda targets, so a batch of N SQS
  messages makes N `BatchExecuteStatement` calls. How AWS maps a batch onto the Data API call has not been
  verified, and this is a Floci choice.

## ParallelizationFactor

`CreatePipe` and `UpdatePipe` accept a `ParallelizationFactor` integer between 1 and 10 on the
`KinesisStreamParameters` and `DynamoDBStreamParameters` source blocks, matching the AWS wire
format. `DescribePipe` echoes it back as part of `SourceParameters`. `ListPipes` returns pipe
summaries only and omits `SourceParameters` entirely, matching AWS.

```bash
aws pipes create-pipe \
  --name kinesis-pipe \
  --source "arn:aws:kinesis:us-east-1:000000000000:stream/events" \
  --target "arn:aws:lambda:us-east-1:000000000000:function:my-function" \
  --role-arn "arn:aws:iam::000000000000:role/pipe-role" \
  --source-parameters '{"KinesisStreamParameters":{"StartingPosition":"TRIM_HORIZON","ParallelizationFactor":4}}' \
  --endpoint-url $AWS_ENDPOINT_URL
```

Validation mirrors AWS: values outside 1 to 10 are rejected with `ValidationException`, and so is
the field on a source its parameter block does not describe, for example
`KinesisStreamParameters.ParallelizationFactor` on an SQS source.

!!! note "Enforcement status"
    The configured `ParallelizationFactor` is persisted and returned on the wire, but the poller
    does not yet process concurrent batches per shard. Floci reads every shard of a Kinesis or
    DynamoDB stream one batch at a time, regardless of the configured value. Real per-shard
    concurrency is tracked as a follow-up.

After a Kinesis shard splits or merges, a pipe reads the closed shard to its end before the shards that
replaced it, so records with the same partition key stay in order.

A Kinesis source honors `StartingPosition` `TRIM_HORIZON`, `LATEST` and `AT_TIMESTAMP`. `LATEST` is
pinned on the pipe's first poll, on every shard the stream has then, so only records written after that
poll are delivered; a shard a later split or merge creates is read from its first record, and so is a
stream recreated under the same name. `AT_TIMESTAMP` reads every shard from
`StartingPositionTimestamp`. The progress is kept in memory and dropped by `StopPipe`, so a restarted
pipe applies its starting position again.

## DynamoDB Streams Source

- `StartingPosition` `TRIM_HORIZON` and `LATEST` are honored. `LATEST` is pinned on the pipe's
  first poll, so only records written after that poll are delivered.
- Progress survives `StopPipe` and `StartPipe`: a restarted pipe resumes after the last record it
  delivered, sent to the DLQ or discarded. A batch that was failing starts its retries and backoff
  again from scratch, as on AWS. `UpdatePipe` keeps them, unless it stops the pipe: the next
  attempt, to the new target, counts as a retry. On AWS the update can take a few seconds to reach a
  batch that is retrying, so the next attempt may still go to the old target. The progress is kept
  in memory, so it is lost when Floci restarts.
- Records are delivered in the AWS DynamoDB Streams record shape (`eventName`, `dynamodb.Keys`,
  `dynamodb.NewImage` and so on) with `eventSourceARN` set to the stream ARN, so filter patterns on
  `dynamodb.*` fields match as on AWS.
- A failed batch is retried whole, with the records it first had, and later records of its shard
  wait behind it. Any failure counts: an error of the target or the enrichment, a Lambda throttle,
  or a target other than Lambda that took some records of the batch and refused others. In that last
  case the records it took are sent again on the retry, as AWS does.
- `MaximumRetryAttempts` (`-1` to `10000`) bounds the retries: after the first attempt and that many
  retries, the batch goes to the `DeadLetterConfig` queue, or is discarded when the pipe has none.
  Unset or `-1`, there is no limit, as on AWS, so a dead-letter queue only receives a batch once a
  limit runs out. Set `MaximumRetryAttempts` to `0` to send a failed batch to the dead-letter queue
  at once.
- `MaximumRecordAgeInSeconds` (`-1`, or `60` to `604800`) expires the records written that many
  seconds ago or more. The age is checked when a batch is read and when its retry is due, not while
  it waits, as on AWS. Expired records at the head of the batch go to the dead-letter queue, or are
  discarded, without an attempt; the younger records follow as their own batch, as on AWS. When the
  head expires while the batch is already being retried, the younger records keep the batch's
  retries and backoff (AWS was not observed in that case). Unset or `-1`, records never expire this
  way.
- Values outside those ranges, or that are not integers, are refused by `CreatePipe` and
  `UpdatePipe` with the AWS `ValidationException` messages.
- A pipe never delivers a stream record more than 24 hours old, as on AWS, where the stream has
  dropped it by then: on the first read or on a retry, whatever
  `FLOCI_SERVICES_DYNAMODB_STREAM_RETENTION_ENABLED` says. With retention off, the default, the
  stream itself still holds the record, and `GetRecords` still reads it; Lambda event source
  mappings skip it the same way. Such records at the head of a batch are skipped without a
  dead-letter message, and the records after them follow as a new batch, with fresh retries.
- With neither limit set, a record that keeps failing blocks its shard until it is delivered or,
  once it is 24 hours old, its next retry skips it, as above. With the native engine, the stream
  also drops its oldest records once it holds more than `FLOCI_SERVICES_DYNAMODB_STREAM_MAX_RECORDS`
  records (1000 by default). Dropped records are gone without a dead-letter message, and the pipe
  goes on with the records after them.
- A failed batch waits before its next attempt: 300 ms before the first retry, twice as long before
  each next one, up to a minute, the schedule observed on AWS without its jitter. Floci polls once a
  second, so a short wait ends at the next poll.
- The dead-letter queue can be an SQS queue or, as AWS allows for stream sources, an SNS topic. It
  gets one message per failed batch, with no message attributes and, on SNS, no subject. The message
  names the batch, not its records, in the shape AWS sends:

  ```json
  {"context":{"partnerResourceArn":"arn:aws:pipes:us-east-1:000000000000:pipe/orders","condition":"RetryAttemptsExhausted"},
   "version":"1.0","timestamp":"2026-12-05T19:34:45.166Z",
   "DDBStreamBatchInfo":{"shardId":"shardId-...","startSequenceNumber":"...","endSequenceNumber":"...",
     "approximateArrivalOfFirstRecord":"2026-12-05T19:33:46Z","approximateArrivalOfLastRecord":"2026-12-05T19:33:46Z",
     "batchSize":1,"streamArn":"arn:aws:dynamodb:..."}}
  ```

  `condition` is `RetryAttemptsExhausted` or `RecordAgeExceeded`. Read the records from the stream
  with the sequence numbers.
- A message the dead-letter queue refuses (for example a queue deleted after the pipe was created)
  is dropped with an error in the log and the shard moves on, as on AWS. Floci does not check at
  `CreatePipe` that the role may write to the queue.
- `OnPartialBatchItemFailure` is accepted and returned but not enforced, and a Lambda target's
  `batchItemFailures` answer is not read: the batch counts as delivered. On AWS both apply. A pipe
  is not disabled automatically after repeated delivery failures, as AWS did not within an hour.
- A Kinesis source accepts `MaximumRetryAttempts` and `MaximumRecordAgeInSeconds` too, but does not
  apply them yet.

## Enrichment

A pipe's optional enrichment step (`source → filter → enrichment → target`) is emulated for
**Lambda** enrichments on **SQS** and **DynamoDB Streams** sources: the filtered batch is invoked
synchronously (`RequestResponse`), once per batch, as a bare JSON array, and the response becomes the
target input.

- **Empty responses skip the target**, matching AWS: an empty body, `null`, `""`, `{}`, or `[]`
  consumes the source records without invoking the target. A non-empty array such as `[{}]` still invokes the
  target (with an empty-payload element).
- **An array response is delivered by target.** An event bus, SQS queue or SNS topic takes one event
  per element, with the target's `InputTemplate` rendered on each element apart. A Lambda function, a
  Step Functions state machine or a Redshift target takes the whole response in one request. An array
  of more than 10 elements for an event bus, queue or topic fails the batch without invoking the
  target, as on AWS, where 10 is what those targets take in one request. A failure on any element
  fails the batch, and a retried batch runs through the enrichment again, so elements already
  delivered are delivered again.
- **A Lambda enrichment `FunctionError` fails the batch**, so the source records are not silently
  consumed. On an SQS source they go to the pipe's dead-letter queue, and where the pipe has none or
  the queue refuses them, the messages become visible again. On a DynamoDB stream source the batch is
  retried, and goes to the dead-letter queue or is discarded under the source's limits (see
  [DynamoDB Streams Source](#dynamodb-streams-source)).
- **A batch in flight when Floci stops is not finished.** A stop interrupts a running enrichment,
  which counts as a function error: an SQS batch goes to the dead-letter queue where the queue still
  takes it, and a DynamoDB stream batch counts it as one failed delivery under the source's limits;
  elements already delivered stay delivered. Nothing else of the batch is kept: a DynamoDB
  stream's progress is held in memory, so after a restart under persistent storage a `TRIM_HORIZON`
  pipe reads the stream's retained records again, enrichment included, and a `LATEST` pipe pins past
  them, so records it had not delivered are not delivered. An SQS message not yet deleted comes back
  once its visibility timeout ends. Under `memory` storage the sources go with the process.
- **Non-Lambda enrichment types** (API destinations, API Gateway, Step Functions Express) are valid
  on AWS but not emulated; a pipe configured with one fails the batch rather than delivering the
  unenriched payload: an SQS batch goes to the DLQ, and a DynamoDB stream batch is retried under the
  source's limits.
- **Kinesis and Kafka sources do not apply an enrichment.** They deliver filtered records straight to
  the target; an enrichment configured on those sources is not yet applied.

## Target Parameters

- An event bus target's `EventBridgeEventBusParameters` `Source` and `DetailType`, written as a JSON
  path (`$.Source`), are read off the event the target receives, the enrichment's element where the
  pipe has an enrichment, before the `InputTemplate` renders. A value that is not wholly a JSON path
  stays as written. A path that names nothing fails the delivery, which is retried or sent to the
  dead-letter queue like any other failure.
- An SQS queue target sends `SqsQueueParameters` `MessageGroupId` and `MessageDeduplicationId`. Each is
  a literal or a JSON path read off the event before the `InputTemplate` renders. A number becomes its
  text and an object becomes its compact JSON. A path that names nothing fails the delivery.
- CreatePipe and UpdatePipe refuse an SQS target whose queue name ends in `.fifo` when it has no
  `SqsQueueParameters` or no `MessageGroupId`. They refuse a `MessageDeduplicationId` on a standard
  queue. They refuse a `MessageGroupId` or `MessageDeduplicationId` that starts with `$.` but is not a
  valid JSON path. The errors are reported together in `fieldList`.
- A Kinesis stream target writes one record per event, with the event JSON, or the rendered
  `InputTemplate`, as its data. `KinesisStreamParameters` `PartitionKey` is a literal or a JSON path read
  off the event before the `InputTemplate` renders. A number becomes its text. A path that names
  nothing fails the delivery. An empty key, or one longer than 256 characters, also fails the delivery.
- CreatePipe and UpdatePipe refuse a Kinesis target that is not a plain `stream/<name>` ARN or is in another
  account, one that has no `KinesisStreamParameters`, and a `PartitionKey` that starts with `$.` but is not a
  valid JSON path. The errors are reported together in `fieldList`. A `PartitionKey` that is missing, not a
  string, or longer than 256 characters is refused alone with a schema message. An empty `PartitionKey` is
  accepted.
- An `InputTemplate` that is exactly one placeholder, such as `<$.Detail>`, renders a string as its
  own text with no quotes added, so a serialized object reaches an event bus as that object. A
  placeholder inside a larger template renders a string with quotes where the template gives none:
  `{"id": <$.messageId>}` renders as `{"id": "m1"}`.
