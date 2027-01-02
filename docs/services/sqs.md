# SQS

**Protocol:** Query (XML) and JSON 1.0 (both supported)
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateQueue` | Create a standard or FIFO queue |
| `DeleteQueue` | Delete a queue |
| `ListQueues` | List queues, with `QueueNamePrefix` filtering and `MaxResults`/`NextToken` paging |
| `GetQueueUrl` | Look up a queue URL by name |
| `GetQueueAttributes` | Get queue configuration attributes |
| `SendMessage` | Send a message to a queue |
| `ReceiveMessage` | Poll for messages |
| `DeleteMessage` | Acknowledge and delete a message |
| `DeleteMessageBatch` | Delete multiple messages at once |
| `SendMessageBatch` | Send up to 10 messages in one call |
| `ChangeMessageVisibility` | Extend or reset a message's visibility timeout |
| `ChangeMessageVisibilityBatch` | Change visibility for multiple messages |
| `SetQueueAttributes` | Update queue configuration |
| `TagQueue` | Add tags to a queue |
| `UntagQueue` | Remove tags from a queue |
| `ListQueueTags` | List tags on a queue |
| `PurgeQueue` | Delete all messages in a queue |
| `ListDeadLetterSourceQueues` | Find queues that use this queue as DLQ |
| `StartMessageMoveTask` | Start a DLQ redrive task |
| `ListMessageMoveTasks` | List DLQ redrive tasks |
| `CancelMessageMoveTask` | - |
| `AddPermission` | - |
| `RemovePermission` | - |
<!-- floci:actions:end -->

## Local Inspection Endpoint

For test assertions and debugging, Floci exposes a LocalStack-compatible endpoint that lets you peek at queue contents without consuming messages:

| Method | Path | Description |
|---|---|---|
| `GET` | `/_aws/sqs/messages?QueueUrl=<url>` | List all messages in the queue (non-destructive) |
| `DELETE` | `/_aws/sqs/messages?QueueUrl=<url>` | Purge all messages from the queue |

`GET` returns every message currently in the queue — including in-flight messages — without changing visibility timeouts or advancing receive counts. It does not remove messages.

`DELETE` is equivalent to `PurgeQueue` and removes all messages.

### Response shape

```json
{
  "messages": [
    {
      "MessageId": "abc123",
      "MD5OfBody": "...",
      "Body": "{\"event\":\"order.placed\"}",
      "ReceiptHandle": null,
      "Attributes": {
        "SentTimestamp": "1714000000000",
        "ApproximateReceiveCount": "0"
      },
      "MessageAttributes": {}
    }
  ]
}
```

`ReceiptHandle` is `null` for messages that have not yet been received. FIFO messages include `MessageGroupId`, `MessageDeduplicationId`, and `SequenceNumber` in `Attributes` when set.

### Example

```bash
QUEUE_URL="http://localhost:4566/000000000000/orders"

# Peek at messages without consuming them
curl "http://localhost:4566/_aws/sqs/messages?QueueUrl=$QUEUE_URL"

# Purge the queue
curl -X DELETE "http://localhost:4566/_aws/sqs/messages?QueueUrl=$QUEUE_URL"
```

## Long Polling

`ReceiveMessage` waits up to `WaitTimeSeconds` (0 to 20) for a message to arrive and returns as soon as one is available. Values outside that range are rejected with `InvalidParameterValue`. When the request omits `WaitTimeSeconds`, the queue's `ReceiveMessageWaitTimeSeconds` attribute applies (default `0`, short polling), matching AWS.

`MaxNumberOfMessages` defaults to 1 and must be an integer from 1 to 10.
Out-of-range, malformed, and overflowing values return `InvalidParameterValue`
without receiving a message or changing its receive count or visibility. Both
the JSON and Query protocols enforce this limit.

```bash
# Enable long polling for every consumer of the queue
aws sqs set-queue-attributes \
  --queue-url $QUEUE_URL \
  --attributes ReceiveMessageWaitTimeSeconds=20 \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Queue Attributes

`GetQueueAttributes` returns the attributes the request names, and none if it names none. With `--attribute-names All` it returns the set AWS returns for a standard queue: `QueueArn`, `CreatedTimestamp`, `LastModifiedTimestamp`, `ApproximateNumberOfMessages`, `ApproximateNumberOfMessagesNotVisible`, `ApproximateNumberOfMessagesDelayed`, `VisibilityTimeout`, `MaximumMessageSize`, `MessageRetentionPeriod`, `DelaySeconds`, `ReceiveMessageWaitTimeSeconds` and `SqsManagedSseEnabled`. `Policy`, `RedrivePolicy` and `KmsMasterKeyId` appear only once set, and FIFO queues also report `FifoQueue`, `ContentBasedDeduplication`, `DeduplicationScope` (`queue` until you set it) and `FifoThroughputLimit` (`perQueue` until you set it).

A standard queue has no `FifoQueue` attribute: `CreateQueue` refuses one, even `FifoQueue=false`, with `InvalidAttributeName` (`Unknown Attribute FifoQueue.`), as AWS does. An `AWS::SQS::Queue` declaring `FifoQueue: false` fails its stack the same way; leave the property out for a standard queue. The same goes for `ContentBasedDeduplication`, also in `SetQueueAttributes`.

`SetQueueAttributes` cannot change a queue's type. On a FIFO queue, any `FifoQueue` value other than `true` fails with `InvalidAttributeValue` (`Invalid value for the parameter FifoQueue. Reason: Modifying queue type is not supported.`), and `FifoQueue=true` is accepted. On a standard queue, `FifoQueue` fails with `InvalidAttributeName` (`Unknown Attribute FifoQueue.`) whatever its value. The other attributes in a refused call are not stored either. Earlier Floci versions stored the value: a FIFO queue saved with `FifoQueue=false` still works as a FIFO queue and keeps reporting `false` until you set `FifoQueue=true` on it.

`CreateQueue` and `SetQueueAttributes` check both throughput settings on a FIFO queue. `DeduplicationScope` accepts `queue` or `messageGroup`. `FifoThroughputLimit` accepts `perQueue` or `perMessageGroupId`. Only `messageGroup` permits `perMessageGroupId`. If you omit the scope on a new queue, it defaults to `queue`. An invalid pair returns `InvalidAttributeValue` and no queue is created.

For an existing FIFO queue, `CreateQueue` compares only the throughput settings you supply. Floci uses `DeduplicationScope=queue` and `FifoThroughputLimit=perQueue` for missing or empty stored values. An empty value in a retry also selects the default. A different value returns `QueueAlreadyExists` (`QueueNameExists` over JSON) and leaves the queue unchanged.

You can change both settings together. If you change only one, SQS checks it against the current value of the other. An invalid update returns `InvalidAttributeValue` and leaves all attributes unchanged.

`CreateQueue` refuses a queue name AWS does not allow with `InvalidParameterValue`, before it checks the attribute values: a name holds 1 to 80 letters, digits, hyphens and underscores, and a FIFO queue's name also ends in `.fifo`, which counts toward the 80.

A name ending in `.fifo` needs `FifoQueue=true`. Without it, or with `FifoQueue=false`, `CreateQueue` answers `InvalidParameterValue` (`Can only include alphanumeric characters, hyphens, or underscores. 1 to 80 in length`), as AWS does, also when a FIFO queue of that name exists. An `AWS::SQS::Queue` with such a `QueueName` and no `FifoQueue: true` fails its stack the same way. Earlier Floci versions created a FIFO queue from the name alone; those queues keep working.

`MaximumMessageSize` defaults to `1048576` bytes, the AWS default and maximum since August 2025, when AWS raised both from `262144`. `CreateQueue` and `SetQueueAttributes` reject values outside 1024 to 1048576 with `InvalidAttributeValue`; raising `FLOCI_SERVICES_SQS_MAX_MESSAGE_SIZE` above the AWS maximum raises that accepted ceiling with it. Lowering the variable below 1048576 only changes the default a new queue receives: the accepted ceiling stays at the AWS maximum, so a queue can still be set to `1048576` explicitly.

`DelaySeconds` must be 0 to 900, both on a message and as a queue attribute: `SendMessage` rejects other values with `InvalidParameterValue` (in `SendMessageBatch` only that entry fails), and `CreateQueue` and `SetQueueAttributes` reject them with `InvalidAttributeValue`. As queue attributes, `VisibilityTimeout` must be 0 to 43200 and `ReceiveMessageWaitTimeSeconds` 0 to 20, and both calls reject a value outside that range, or one that is not an integer, with `InvalidAttributeValue`.

A message body may hold only the [characters SQS allows](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/APIReference/API_SendMessage.html#SQS-SendMessage-request-MessageBody). `SendMessage` refuses any other with `InvalidMessageContents`, naming the first one, after the size checks and before `DelaySeconds`. In `SendMessageBatch` only that entry fails. Messages that other services send to a queue go through the same check.

A message attribute with no `DataType`, with a `DataType` whose base type (the part before the first `.`) is not `String`, `Number` or `Binary`, with no value, with an empty `StringValue` or `BinaryValue`, or with a `BinaryValue` that is not base64 is rejected by `SendMessage` with `InvalidParameterValue` on both the JSON and query protocols. The base type match is case-sensitive, so `Number.int` is accepted while `number` is not, and a `DataType` such as `.` that starts with a period is rejected because its base type is empty. In `SendMessageBatch` only the entry carrying that attribute fails; the other entries are sent. The entry still counts toward the batch payload total, so a batch over the batch payload limit fails whole with `BatchRequestTooLong` even when the excess comes from that entry.

A send to a FIFO queue needs a `MessageGroupId`, and a `MessageDeduplicationId` unless the queue has `ContentBasedDeduplication`. Each holds 1 to 128 letters, digits and punctuation characters. An empty `MessageDeduplicationId` is refused too, also with `ContentBasedDeduplication`. `SendMessage` refuses a missing or empty `MessageGroupId` with `MissingParameter` and the rest with `InvalidParameterValue`. In `SendMessageBatch` one such entry fails the whole request with `InvalidParameterValue`: no entry is sent, and none of its deduplication IDs counts as used. AWS was recorded doing so for a missing ID and an empty `MessageDeduplicationId`; that it also does for an ID that is too long or has other characters is inferred. Messages that other services send to a FIFO queue go through the `SendMessage` checks.

For FIFO queues, the JSON error body uses these `__type` values.

- When `SendMessage` omits `MessageGroupId`, the type is `com.amazon.coral.service#MissingRequiredParameterException`. The Query error code stays `MissingParameter`.
- When `SendMessage` or a `SendMessageBatch` entry omits a required `MessageDeduplicationId`, the type is `com.amazon.coral.service#InvalidParameterValueException`. The same type applies when `SendMessage` sets `DelaySeconds` from 1 to 900 or supplies a `MessageDeduplicationId` longer than 128 characters. The Query error code stays `InvalidParameterValue`.

On a standard queue, omit `MessageDeduplicationId`. Earlier Floci versions ignored it. `SendMessage` now returns
`InvalidParameterValue`. `SendMessageBatch` puts only the entry with that ID in `Failed` and sends the valid entries.
Floci treats an empty ID as present. This case is inferred. Messages already stored keep their IDs.
You can still use `MessageGroupId` for fair queues. Floci does not yet refuse an empty or malformed group ID on a
standard queue as AWS does.

`CreateQueue` and `SetQueueAttributes` refuse a `RedrivePolicy` AWS refuses. One that is not a JSON object fails with `InvalidAttributeValue`. One that lacks `maxReceiveCount` or `deadLetterTargetArn`, whose `maxReceiveCount` is an integer outside 1 to 1000, whose `deadLetterTargetArn` is not an ARN or names something other than an SQS queue, or whose dead-letter queue does not exist, is in another Region, or is not of the same type (standard or FIFO) as the source queue, fails with `InvalidParameterValue`. `maxReceiveCount` may be a number or a string, and an empty `RedrivePolicy` removes the stored one. Floci still accepts a policy with a `maxReceiveCount` that is not an integer, or a `deadLetterTargetArn` that is `null`.

A dead-letter queue's `RedriveAllowPolicy` decides which queues may name it. `denyAll` lets none, `byQueue` only the ones in `sourceQueueArns`, and `allowAll`, like no policy, every queue of the same account and Region, the only ones that can use it at all. A queue it does not allow gets `InvalidParameterValue` from `CreateQueue` and `SetQueueAttributes`, also when it names itself; it is then held to the policy the same request gives it, if any. A source that already named the queue keeps its `RedrivePolicy` when the queue stops allowing it, but its messages stay in the source and are delivered past `maxReceiveCount` until it is allowed again. `StartMessageMoveTask` does not look at the policy.

A `RedriveAllowPolicy` that is not a JSON object, has another `redrivePermission`, or gives `sourceQueueArns` as something other than a list of strings fails with `InvalidAttributeValue`. `byQueue` without an ARN or with more than 10, and an ARN with another permission, fail with `InvalidParameterValue`. An empty value removes the policy. A queue saved by an earlier Floci version with a policy AWS refuses goes on allowing every queue.

A `maxReceiveCount` sent as a string, such as `"3"`, reads back from `GetQueueAttributes` as the number `3`, as on AWS. Terraform compares the two and times out on a string, so give it a number. A queue saved with a string by an earlier Floci version keeps returning the string until its `RedrivePolicy` is set again.

A receive that finds a message already received `maxReceiveCount` times from that queue moves it to the dead-letter queue instead of returning it. The move is not counted, so `ApproximateReceiveCount` is one more than `maxReceiveCount` on the first read from the dead-letter queue. The count goes on across queues, while each queue compares its own `maxReceiveCount` with its own receives, so a dead-letter queue with a `RedrivePolicy` delivers a message as often as its policy allows. `StartMessageMoveTask` starts the count over.

A message a redrive policy moved carries `DeadLetterQueueSourceArn`, the ARN of the queue it was moved from, which `ReceiveMessage` returns when asked for it or for `All`. Lambda event source mappings and Pipes pass it on in the record's `attributes`. A message sent straight to the dead-letter queue has none, which includes the failures SNS and Lambda send there, and neither has one that an earlier Floci version moved. `StartMessageMoveTask` removes it.

`ListMessageMoveTasks` returns only the most recent task unless `MaxResults` asks for up to 10, and refuses a `MaxResults` outside 1 to 10 with `InvalidParameterValue`. A `SourceArn` that names a queue that does not exist gets `ResourceNotFoundException`, as it does from `StartMessageMoveTask`. A task has a `TaskHandle` only while it is `RUNNING`, and a `MaxNumberOfMessagesPerSecond` only if `StartMessageMoveTask` was given one.

A message moved from a FIFO queue to its dead-letter queue gets its `MessageId` as its `MessageDeduplicationId`, in place of the ID it was sent with, and keeps its `MessageId` and `MessageGroupId`. The move is not checked against the dead-letter queue's deduplication interval, so messages sent under one deduplication ID more than five minutes apart all arrive. `StartMessageMoveTask` gives the message a new `MessageId` and leaves its `MessageDeduplicationId` as it is. A message an earlier Floci version moved keeps the ID it was sent with.

`SqsManagedSseEnabled` is `true` for a queue with no `KmsMasterKeyId`, matching AWS, and `false` once a KMS key is set. It is derived on read rather than stored, so clearing `KmsMasterKeyId` returns the queue to `true`, unless you set `SqsManagedSseEnabled` yourself, in which case your value stands. AWS does not document the cleared-key case crisply, so that behaviour is Floci's choice rather than a copied one. `CreateQueue` on an existing name compares requested attributes against these reported values, so asking for `SqsManagedSseEnabled=false` on a queue that reports `true` fails with `QueueAlreadyExists` (`QueueNameExists` over JSON), naming the attribute. Tags that differ from the queue's fail the same way, while a request without tags returns the queue.

## Queue tags

A queue has up to 50 tags. A key holds 1 to 128 characters and does not start with `aws:` in any letter case, and a value holds up to 256. `CreateQueue` and `TagQueue` refuse other tags with `InvalidParameterValue` and store none of the request's, and `TagQueue` without tags fails with `MissingParameter`. `UntagQueue` refuses an empty key and one over 128 characters with `InvalidParameterValue`, and removes nothing then. A stack whose `Tags` the queue refuses fails.

A queue saved with other tags by an earlier Floci version keeps them, and you can still remove them. A standard queue saved with `ContentBasedDeduplication` keeps it too, and a stack that declares it unchanged can still be updated.

## Message Retention

A message older than the queue's `MessageRetentionPeriod` is no longer returned or counted, including a message in flight. A shorter period applies to messages already in the queue. A message moved to a FIFO dead-letter queue, or moved by `StartMessageMoveTask`, starts its retention period over. A message moved to a standard dead-letter queue keeps its original enqueue time. Expired messages are freed from memory and storage every 60 seconds.

`CreateQueue` and `SetQueueAttributes` reject a `MessageRetentionPeriod` outside 60 to 1209600 seconds with `InvalidAttributeValue`.

## CloudWatch Metrics

Floci publishes the `AWS/SQS` metrics of every active queue to CloudWatch once a minute, on the single `QueueName` dimension, as SQS does. Each publication runs just after a minute boundary and is stamped with the minute that ended, so a call counts in the minute it was made. Alarms, `GetMetricData`, `GetMetricStatistics` and `ListMetrics` see them with no `PutMetricData`. A queue is active while it holds a message, and for six hours after `CreateQueue`, `SendMessage`, `ReceiveMessage`, `DeleteMessage`, `ChangeMessageVisibility`, `PurgeQueue`, `GetQueueAttributes` or `SetQueueAttributes` on it, batch forms included. Publication stops when `FLOCI_SERVICES_SQS_CLOUDWATCH_METRICS_ENABLED` is `false` or the CloudWatch Metrics service is disabled.

| Metric | Unit | Samples each minute |
|---|---|---|
| `ApproximateNumberOfMessagesVisible` | `Count` | One |
| `ApproximateNumberOfMessagesNotVisible` | `Count` | One |
| `ApproximateNumberOfMessagesDelayed` | `Count` | One |
| `ApproximateAgeOfOldestMessage` | `Seconds` | One, `0` for an empty queue |
| `NumberOfMessagesSent` | `Count` | One per sent message, plus a zero |
| `NumberOfMessagesReceived` | `Count` | One per `ReceiveMessage` call that returned messages, valued at their number, plus a zero |
| `NumberOfEmptyReceives` | `Count` | One per `ReceiveMessage` call that returned none, plus a zero |
| `NumberOfMessagesDeleted` | `Count` | One per delete with a valid receipt handle, repeats included, plus a zero |
| `SentMessageSize` | `Bytes` | One per sent message, none in a minute without sends |
| `ApproximateNumberOfGroupsWithInflightMessages` | `Count` | FIFO only: one |
| `NumberOfDeduplicatedSentMessages` | `Count` | FIFO only: one per send, `1` when it was deduplicated, plus a zero |

These match what AWS publishes. A deduplicated FIFO send still counts in `NumberOfMessagesSent`, and a message a redrive policy moves to a dead-letter queue does not. `ApproximateAgeOfOldestMessage` counts a message moved to a FIFO dead-letter queue or by `StartMessageMoveTask` from the move.

Known differences: a `SendMessageBatch` or `DeleteMessageBatch` call adds one sample per entry where AWS adds one per call, so `Sum` matches while `SampleCount`, `Average`, `Minimum` and `Maximum` can differ. A message in a standard dead-letter queue keeps its original send time for its age, where AWS counts from the move, and a standard-queue message received three times or more still counts toward the age, where AWS leaves it out until it is deleted. Floci keeps these datapoints for the 15 days AWS keeps one-minute data and then drops them, where AWS goes on serving them at 5 minute and 1 hour resolution, and drops the oldest sooner once an account holds more `AWS/SQS` datapoints than the [metric store ceiling](cloudwatch.md#metric-storage). The fair-queue metrics (`ApproximateNumberOfNoisyGroups` and the `InQuietGroups` variants) are not published, and the delay of up to 15 minutes AWS has before a newly active queue reports is not reproduced.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SQS_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_SQS_DEFAULT_VISIBILITY_TIMEOUT` | `30` | Default message visibility timeout (seconds) |
| `FLOCI_SERVICES_SQS_MAX_MESSAGE_SIZE` | `1048576` | Maximum message size in bytes (1 MiB) |
| `FLOCI_SERVICES_SQS_CLEAR_FIFO_DEDUPLICATION_CACHE_ON_PURGE` | `false` | When `true`, `PurgeQueue` also clears the FIFO deduplication cache for the queue and any SNS FIFO topics subscribed to it |
| `FLOCI_SERVICES_SQS_RECEIPT_HANDLE_SECRET` | `local-emulator-secret` | HMAC secret that signs receipt handles, so a handle that was edited or built by hand is rejected |
| `FLOCI_SERVICES_SQS_ENDPOINT_STRATEGY` | `floci` | Shape of the returned `QueueUrl`, see [Queue URL Format](#queue-url-format) |
| `FLOCI_SERVICES_SQS_CLOUDWATCH_METRICS_ENABLED` | `true` | Publish the `AWS/SQS` metrics of active queues to CloudWatch once a minute, see [CloudWatch Metrics](#cloudwatch-metrics) |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a standard queue
aws sqs create-queue --queue-name orders --endpoint-url $AWS_ENDPOINT_URL

# Create a FIFO queue
aws sqs create-queue \
  --queue-name orders.fifo \
  --attributes FifoQueue=true \
  --endpoint-url $AWS_ENDPOINT_URL

# Send a message
QUEUE_URL="$AWS_ENDPOINT_URL/000000000000/orders"
aws sqs send-message \
  --queue-url $QUEUE_URL \
  --message-body '{"event":"order.placed","id":"abc123"}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Receive messages
aws sqs receive-message \
  --queue-url $QUEUE_URL \
  --max-number-of-messages 10 \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a message (replace RECEIPT_HANDLE with the value from ReceiveMessage)
aws sqs delete-message \
  --queue-url $QUEUE_URL \
  --receipt-handle "RECEIPT_HANDLE" \
  --endpoint-url $AWS_ENDPOINT_URL

# Set up a dead-letter queue
DLQ_ARN=$(aws sqs get-queue-attributes \
  --queue-url $AWS_ENDPOINT_URL/000000000000/orders-dlq \
  --attribute-names QueueArn \
  --query Attributes.QueueArn \
  --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

aws sqs set-queue-attributes \
  --queue-url $QUEUE_URL \
  --attributes "{\"RedrivePolicy\":\"{\\\"deadLetterTargetArn\\\":\\\"$DLQ_ARN\\\",\\\"maxReceiveCount\\\":3}\"}" \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Queue URL Format

```
http://localhost:4566/000000000000/<queue-name>
```

`CreateQueue`, `GetQueueUrl`, `ListQueues` and `ListDeadLetterSourceQueues` return the queue URL under Floci's own endpoint by default, `<FLOCI_BASE_URL>/<account>/<queue-name>`.

Set `FLOCI_SERVICES_SQS_ENDPOINT_STRATEGY=aws` to get the form AWS returns instead.

```
https://sqs.<region>.amazonaws.com/000000000000/<queue-name>
```

The region is the one the request was signed for, and the host carries that region's partition DNS suffix, so a queue in `cn-north-1` is reported as `https://sqs.cn-north-1.amazonaws.com.cn/...`. Use it for tooling that parses or compares queue URLs against the AWS form. Most SDKs send requests to the endpoint you configured and take only the path from the URL. Clients that send requests to the host in the returned URL, such as the AWS SDK for Java 1.x, need the default `floci` setting or DNS that points the `sqs.<region>` host at Floci.

Under either setting every form is accepted as input. That covers the AWS URL, the Floci URL, any other host whose path ends in `/<account>/<queue-name>`, and the bare queue name. A queue is stored by account and name, so a base URL with a path of its own, such as `http://localhost:4566/sqs`, keeps the same queues under either setting. Existing queues, persisted ones included, are reported in the form the current setting and base URL give.

## Queue policies under IAM enforcement

`GetQueueUrl` accepts `QueueOwnerAWSAccountId` to look up a named queue in another account, in both Query and JSON requests. Without an owner it looks in the caller's account. For a cross-account lookup with IAM enforcement enabled, the caller's identity policy and the owner's queue policy must both allow `sqs:GetQueueUrl` on the owner's queue ARN; an explicit deny still refuses the request. `CreateQueue` always creates in the caller's account.

With `floci.services.iam.enforcement-enabled` on, a queue's `Policy` attribute, written by
`SetQueueAttributes` or `AddPermission`, takes part in the decision as IAM's policy evaluation logic
describes. Within one account either the policy or the caller's identity policies can allow a call,
and an explicit `Deny` in either refuses it. A `QueueUrl` whose path names another account is a
cross-account call: the queue's policy and the caller's identity policies both have to allow it.

A dead-letter queue redrive is checked as each action the Service Reference lists it as authorized by, on the queue
the [developer guide's](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-configure-dead-letter-queue-redrive.html)
redrive permission steps group that action under ("Permissions for the DLQ (source queue)", "Permissions for
destination queue"):

- `StartMessageMoveTask` as `sqs:StartMessageMoveTask`, `sqs:ReceiveMessage`, `sqs:DeleteMessage` and
  `sqs:GetQueueAttributes` on the dead-letter queue its `SourceArn` names, and as `sqs:SendMessage` alone on the
  destination queue its `DestinationArn` names. AWS refuses a caller granted only `sqs:StartMessageMoveTask` on the
  dead-letter queue, naming `sqs:ReceiveMessage`, and so does Floci.
- `ListMessageMoveTasks` as `sqs:ListMessageMoveTasks` and `sqs:GetQueueAttributes` on the queue its `SourceArn`
  names.

`CancelMessageMoveTask` names its task by `TaskHandle` alone, so the dead-letter queue its actions are checked on is
not read yet, and it stays checked as `sqs:CancelMessageMoveTask` as before. A `StartMessageMoveTask` with no
`DestinationArn`, which moves the messages back to their original source queues, is not checked for
`sqs:SendMessage` on them, and the KMS permissions the guide gives for an encrypted queue are not checked either.

## Storage write failures

When the message backend reports a failed write, the queue retains its previously acknowledged
live contents and delivery state. Backends that serialize retained values receive detached message
snapshots, so compaction or an asynchronous flush cannot capture delivery changes that have not
been saved. Memory-only backends retain a separate list of the live message references without
deep-copying messages or attributes. The queue preserves the
backend's acknowledgement and flush policy. Moves between queues are not atomic.

## Persisted delivery state

With file-backed storage, delayed messages keep their absolute delivery deadline across
reloads. An in-flight message keeps its visibility deadline and receipt handle, so a FIFO
group remains blocked until that delivery is deleted or becomes visible again. A restart
does not begin a new delay or visibility period.

Older stored messages without these fields still load as visible messages. Delivery state
that an older version did not save cannot be reconstructed. Hybrid mode retains its
configured flush window; this does not add synchronous durability to hybrid storage.

### IAM resource tags

With IAM enforcement enabled, queue operations use the exact queue's stored tags
for `aws:ResourceTag` conditions. The lookup reads the ARN's account, Region and
partition and observes tag changes immediately, including for cross-account
requests. A matching tag does not replace the queue policy grant required for
cross-account access; another queue's tags cannot satisfy the target queue's
condition.
