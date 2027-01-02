# EventBridge V2

**Protocol:** Smithy RPC v2 CBOR (`smithy-protocol: rpc-v2-cbor`)
**Endpoint:** `POST http://localhost:4566/service/AWSEventsV2/operation/<Operation>`

EventBridge V2 is a separate service from [EventBridge](eventbridge.md). Its event buses are
`event-busv2` resources, `arn:aws:events:<region>:<account>:event-busv2/<name>/<id>`, which accept
events and deliver each one to every subscriber whose filters it matches. It signs requests with the
same `events` name as EventBridge, but nothing is shared between the two: a V2 bus is not visible to
EventBridge's `ListEventBuses`, and the reverse holds as well.

The AWS CLI calls it `aws eventsv2` and the SDKs `EventBridgeV2`.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateEventBus` | Create an event bus, with an optional description, KMS key, retention period, and tags |
| `DescribeEventBus` | Return an event bus's name, description, configuration, state and times |
| `DeleteEventBus` | Delete an event bus that has no subscribers or event sources that are not revoked |
| `ListEventBuses` | List the Region's event buses in name order, filtered by name prefix, a page at a time |
| `UpdateEventBus` | Change an event bus's description, KMS key or retention period, keeping those the request leaves out |
| `CreateSubscriber` | Create a subscriber that delivers the events its filters match to an Amazon SQS queue, an Amazon SNS topic, an AWS Lambda function or another event bus |
| `DescribeSubscriber` | Return a subscriber's target, filters, transformer, delivery settings, state and times |
| `ListSubscribers` | List the Region's subscribers, or one event bus's, filtered by name prefix, a page at a time |
| `UpdateSubscriber` | Change a subscriber's settings, keeping those the request leaves out |
| `DeleteSubscriber` | Delete a subscriber |
| `CreateEventSource` | Create a webhook event source on an event bus, with its URL and a managed secret |
| `DescribeEventSource` | Return a webhook event source's configuration, URL, secret ARN, state and times |
| `ListEventSources` | List the Region's event sources, or one event bus's, filtered by name prefix, a page at a time |
| `UpdateEventSource` | Replace a webhook event source's configuration and description |
| `RotateWebhookCredentials` | Replace the credential in a webhook event source's secret, with a given or a generated one |
| `RevokeResource` | Revoke a webhook event source or a subscriber for good, keeping it but ending its use |
| `DeleteEventSource` | Delete a webhook event source and schedule its secret for deletion |
| `TagResource` | Add tags to an event bus, a subscriber or an event source |
| `UntagResource` | Remove tags from an event bus, a subscriber or an event source |
| `ListTagsForResource` | List the tags of an event bus, a subscriber or an event source |
| `PutResourcePolicy` | Attach the default resource policy to an event bus, in the form AWS keeps it |
| `GetResourcePolicy` | Return an event bus's resource policy and its revision ID |
| `ListResourcePolicies` | List the policy names and revision IDs attached to an event bus |
| `DeleteResourcePolicy` | Remove an event bus's default resource policy |
| `PutEvents` | Publish events in the EventBridge envelope to an event bus |
| `PutRawEvents` | Publish events of your own shape, JSON or bytes, to an event bus |
<!-- floci:actions:end -->

## Event buses

- A new bus is `ACTIVE` at once. AWS creates it in the `CREATING` state first; the `EventBusActive`
  waiter accepts either.
- A bus name is unique per account and Region. Creating one that exists fails with
  `ResourceAlreadyExistsException` and `Resource already exists`.
- A retried `CreateEventBus` or `CreateSubscriber` with the same `ClientToken` returns what the first
  call created. The same token with a different request fails with `IdempotentParameterMismatchException`.
- `DeleteEventBus` fails with `ResourceInUseException` while the bus has subscribers or event sources.
- `ListEventBuses` lists only your own buses. Floci does not share buses across accounts, so an
  `EventBusAccountId` naming another account lists none.
- `EncryptionConfiguration.KmsKeyIdentifier` is stored and returned as given. AWS returns the key's ARN.
  `CreateEventBus`, `UpdateEventBus` and a CloudFormation update look the key up. A key that does not exist, or an ARN
  of another Region, fails with `AccessDeniedException` and
  `KMS_KEY_NOT_FOUND: The event bus's KMS key does not exist.`
  An ARN of another account, or an AWS managed key, fails with `AccessDeniedException` and
  `KMS_ACCESS_DENIED: The caller is not authorized to use the event bus's KMS key.`
  An empty value is accepted. The state of the key is not checked.
- `StorageConfiguration.RetentionPeriodInDays` is stored and returned, and is 1 when it was never set. The bus
  keeps every event it accepts for that many days, for subscribers that start in the past. See
  [Replaying retained events](#replaying-retained-events). `RetentionWindowStartTime` is the later of the time the
  bus was created and the start of the retention period.
- `UpdateEventBus` applies at once and changes only the settings the request gives. An empty
  `Description` clears the description. An empty `EncryptionConfiguration`, or an empty
  `KmsKeyIdentifier`, removes the key. `LastModifiedTime` moves only when a value changes.
  AWS moves a bus to `UPDATING` while it changes the key. Floci changes the key at once, so the bus stays
  `ACTIVE`. AWS refuses to update a bus that is being deleted with `InvalidStateException`. Floci deletes
  a bus at once, so it never answers that.

## Resource policies

`PutResourcePolicy`, `GetResourcePolicy`, `ListResourcePolicies` and `DeleteResourcePolicy` work on an event bus.
Only the `default` policy can be stored. The `AWS_RAM` policy cannot be changed, and a read of it finds nothing.
Any other policy name fails with `InvalidInputException`.

A put keeps the document in the form AWS writes. It is compact, with `Version` first, then `Id`, then `Statement`.
`Statement` is always a list. `Effect` is `Allow` or `Deny`. A one-value list of actions, resources or principals
becomes a string. Principal values are sorted and de-duplicated, and an account ID under `AWS` becomes its root ARN.
Condition values are written as text. A document with an unknown key, an unknown condition operator or an
invalid value fails with `InvalidInputException`, and so do `{}`, a statement without `Action` or `Resource`, and
`Allow` with `NotPrincipal`. Floci does not yet refuse a policy that grants public access, a statement on another
service's actions or another resource, or a principal that does not exist.

Every put makes a new revision ID. `ExpectedRevisionId` that does not match the stored revision fails with
`ConflictException`. `NO_POLICY` makes a put create-only, and a delete refuses it. Deleting the bus deletes its policy.
Publishing to a bus of another account is not supported yet.

Under IAM enforcement, the policy of a bus is evaluated with the identity policies on `events` requests that name
the bus.

## Subscribers and filters

A subscriber delivers each event to one target. Floci delivers to an **Amazon SQS queue**, an
**Amazon SNS topic** or an **AWS Lambda function** in your account and Region, to an **EventBridge event bus**
(`event-bus/<name>`) in your account and Region, or to another **EventBridge V2 event bus** of your account in any
Region. The `TargetArn` of a function may carry a qualifier. Any other target
type is refused with `InvalidInputException`, as is a parameter block that does not belong to the target:
`SqsParameters` for a queue, `SnsParameters` for a topic, `LambdaParameters` for a function and
`EventBusV2Parameters` for a bus. An EventBridge bus takes no parameter block.
Floci also accepts a universal target, described below.
`BatchConfiguration.MaxBatchSize` is at most 10 for a queue, a topic or an EventBridge bus (`event-bus/<name>`),
and 100 for a function or an EventBridge V2 bus.

A subscriber name is unique on its bus. Creating one that exists fails with
`ResourceAlreadyExistsException` and `Resource already exists`.

`FilterConfiguration.Filters` holds at most one EventBridge pattern for each scope, and an event must
match every filter. A subscriber without a `FilterConfiguration` receives every event on the bus.

| Scope | Matches against |
| --- | --- |
| `DATA` | The event data. For `PutEvents`, the EventBridge envelope, with your `Detail` under `detail` |
| `METADATA` | The producer's metadata. Exact values only. A `PutEvents` event has none, a `PutRawEvents` event has the entry's `Metadata` |
| `SYSTEM_METADATA` | The fields EventBridge sets: `ContentType` (`application/eventbridge+json` for `PutEvents`, the entry's own for `PutRawEvents`), `EventGroupId`, `DeduplicationId`, `aws:EventId`, `aws:IngestionTime`, `aws:SequenceNumber`, `aws:DeliveryType`, `aws:Source`, `aws:DetailType`, `aws:SchemaId`, `aws:RegistryType` |

For `PutEvents`, `EventGroupId` and `DeduplicationId` come from the entry's `SystemMetadata`. A missing
`DeduplicationId` is a random UUID, and a missing `EventGroupId` takes the `DeduplicationId`.

An entry whose `EventGroupId` and `DeduplicationId`, given or generated, the bus took in the last 5 minutes,
counted from the first time, is answered `SuccessCode` `DEDUPLICATED` with that event's `EventId` and
`SequenceNumber`. It is not delivered and takes no sequence number. `DeduplicationConfiguration`
`CONTENT_BASED` replaces each `DeduplicationId` with a 64 character hash of the entry's `Source`,
`DetailType`, `Detail` as sent and `Resources`. `Time` is not part of it. The hash is SHA-256 over an encoding
of Floci's own, so it does not equal the hash AWS gives. The ids are kept in memory and are lost on restart.

Sequence numbers are 20 digit strings, as on AWS. A new bus starts at `10000000000000003000`. Each `PutEvents`
call that publishes an event moves the bus on by 1000, and its published entries count up by 1 from there.
A webhook event and an AWS service event each take the next 1000 too.

An entry without `Detail` fails alone with `ValidationError`. It is checked before deduplication.

`PutEvents` is checked against the model constraints of the request, and violations are worded as AWS words them.

A bus ARN of another Region or partition is refused with `InvalidInputException`, and one of another
account with `AccessDeniedException`. Both come right after the model constraints. When every entry is
refused, the answer lists the entry errors and the bus is not looked up. A bus that does not exist is
`ResourceNotFoundException` only when an entry could be published.

Patterns support exact values, `prefix`, `suffix`, `equals-ignore-case`, `anything-but`, `numeric`,
`exists` and `$or`. As on AWS, a wildcard is rejected, as are two filters of one scope and patterns
over 4,096 bytes in all, a field given a single value rather than a list, and a `numeric` matcher
whose operators or operands are not comparisons and numbers. A pattern naming fields the event does not
have is not an error; it matches nothing.
A matcher Floci does not evaluate, such as `cidr` or `anything-but` with `numeric`, is refused with
`InvalidInputException` when the subscriber is created or updated, where AWS would accept it.

### PutRawEvents

`PutRawEvents` publishes entries whose `Data` is your own bytes. Each entry has a `SystemMetadata.ContentType`,
which is one of `application/json`, `application/octet-stream`, `application/avro` and
`application/protobuf`, matched exactly.

- JSON data must be one valid JSON value of any type, in UTF-8 without a byte order mark, with no duplicate
  keys and no more than 999 levels of nesting. Anything else fails that entry alone with `ValidationError`.
- Octet-stream data is any bytes.
- Avro and Protobuf data is read as JSON, as AWS
  [documents](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-open-formats.html), against
  the AWS Glue registry that `SchemaRegistryConfiguration.RegistryUri` names, or the Confluent registry at its
  HTTPS URL.
- The size of all `Data` bytes and all `Metadata` keys and values together may be at most 1,048,576 bytes.
  Entries that fail count too. A request over the limit is refused with `InvalidInputException`.
- `SystemMetadata.EventGroupId` and `DeduplicationId` work as for `PutEvents`, and both operations share one
  deduplication store. With `CONTENT_BASED`, the hash covers the `Data` bytes and the `Metadata`.

A `RAW` delivery passes JSON on as it was sent, and bytes as their Base64 text, which a function gets as a
JSON string. A `WITH_METADATA` delivery holds the parsed JSON, so `1.50` becomes `1.5`, or the Base64 text, or
`null` for empty bytes. A `DATA` filter never matches bytes. Events whose bodies would take a queue batch over
996,147 bytes, or a topic batch over 249,036 bytes, go in the next batch. Message attributes do not count here,
so a batch that they take over the limit of SQS or SNS fails with `CUSTOMER_VALIDATION`. A queue refuses an empty
body with `EmptyValue`, and a topic with `InvalidParameter`.

#### Avro and Protobuf

With a Glue registry, the data must be in the wire format of the AWS Glue Schema Registry serializers: an 18-byte
header that names the schema version, then the record, compressed with zlib or not. A Protobuf record starts with
the index of its message type among all message types of the schema, nested ones included, sorted by full name.

- The version is found by its id alone, in the caller's account and the endpoint's Region, as on AWS. The
  account and the name of the registry ARN are not compared, but its Region must be the endpoint's.
- Avro becomes the text Avro's `GenericData.toString` writes, with a space after each `,` and `:`. Logical types
  are not applied, `bytes` is a string of ISO-8859-1 characters and `fixed` an array of signed bytes, as on AWS.
- Protobuf becomes protobuf-java's JSON form with the schema's field names and with fields at their default value.
  64-bit integers are strings, as on AWS.
- `RAW` sends that text. Filters, `WITH_METADATA` and JSONata read it as JSON.
- `SystemMetadata` gains `aws:SchemaId`, the version id, and `aws:RegistryType`, `Glue`.
- With `CONTENT_BASED`, the hash still covers the bytes as sent.
- With IAM enforcement on, the caller needs `glue:GetSchemaVersion` on both the registry and the schema, as AWS
  [documents](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-open-formats.html#eb-custom-bus-open-formats-glue).
  An unknown version id needs it on every resource.

An entry that cannot be read fails alone with `ValidationError` and AWS's message, checked in this order:

| Message | When |
|---|---|
| `Cross-region registry ARN not supported. Expected region: <region>` | The registry ARN names another Region |
| `Malformed Glue wire format` | The header is shorter than 18 bytes or its first two bytes are unknown |
| `Malformed payload` | A compressed record does not inflate |
| `Access denied to schema registry for schema: <id>` | The caller may not read the version |
| `Schema not found in registry: <id>` | No schema version has the id |
| `Content type <content type> does not match the registered schema format` | The schema is of the other format |
| `Avro payload does not conform to schema` | The Avro record does not read with the schema |
| `Avro payload is too deeply nested to decode` | Reading the Avro record overflows the stack. AWS gives it at a depth that varies, from about 700 records |
| `Protobuf payload does not conform to schema` | The message index or the Protobuf record does not read with the schema, or it nests more than 100 messages |
| `Data exceeds the maximum supported JSON nesting depth of 999` | The decoded text nests deeper than 999 |

A compressed record that inflates to more than 1,048,576 bytes fails the whole request with `InvalidInputException`,
as on AWS. A record that does not inflate to its end still fails alone with `Malformed payload`.

#### Confluent registry

A `RegistryUri` that is an HTTPS URL names a Confluent schema registry. Floci reads it through the EventBridge
connection that `ConfluentPublicRegistryConfiguration.ConnectionArn` names, as AWS
[documents](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-open-formats.html#eb-custom-bus-open-formats-confluent).

- The data must be in the wire format of Confluent's serializers: a zero byte, the schema id in 4 bytes, then the
  record. A Protobuf record starts with Confluent's message indexes, which count the schema's top-level messages in
  the order they are declared, then the nested ones.
- Floci gets the schema with `GET <RegistryUri>/schemas/ids/<id>`. It sends the connection's authorization and
  its header parameters, but not its query string parameters, as AWS does. Schema references are not fetched, so a
  type or an import that one would supply leaves the schema malformed, as on AWS.
- The record becomes JSON as with Glue. `SystemMetadata` gains `aws:SchemaId`, the id in decimal, and
  `aws:RegistryType`, `Confluent`.
- With IAM enforcement on, the caller needs `events:RetrieveConnectionCredentials` on the connection, and
  `secretsmanager:GetSecretValue` and `secretsmanager:DescribeSecret` on the connection's secret, which it reads
  with `aws:ViaAWSService` true, as AWS documents. `kms:Decrypt` on the customer managed key of a secret is not
  checked.
- Each schema is fetched once per request.

An entry that cannot be read fails alone with `ValidationError` and AWS's message, checked in this order. The
decoding messages of the Glue table follow these.

| Message | When |
|---|---|
| `ConnectionArn must belong to the calling account` | The connection ARN names another account |
| `Cross-region ConnectionArn not supported. Expected region: <region>` | The connection ARN names another Region |
| `Malformed Confluent wire format: payload shorter than header` | The data is shorter than 5 bytes |
| `Malformed Confluent wire format: unexpected magic byte <byte>` | The first byte is not 0 |
| `Access denied to schema registry for schema: <id>` | The caller may not use the connection, the connection does not exist, or the registry answers 401 or 403 |
| `Schema not found in registry: <id>` | The registry answers 404 |
| `Unsupported schema data format: JSON` | The schema is a JSON schema |
| `Content type <content type> does not match the registered schema format` | The schema is of the other format |
| `Malformed Avro schema definition` | The Avro schema does not parse |
| `Malformed Protobuf schema definition` | The Protobuf schema does not parse |

A registry that cannot be read fails the whole request:

- With `InternalException` and `Internal error` when it answers with another status or with a body that is not a
  schema, or when it does not answer. AWS retries for 30 to 70 seconds first. Floci tries once and waits at most
  10 seconds. Floci also refuses an answer over 4 MiB this way.
- With `SchemaRegistryUnavailableException` and `Schema registry temporarily unavailable, retry schema: <id>` when
  an OAuth connection cannot get a token.

Once every entry is read, a second total is checked as on AWS: the decoded text of each Avro and Protobuf entry, the
`Data` of each other entry, and the `Metadata` of all of them. Over 1,048,576 bytes it fails the whole request with
`InvalidInputException`. An entry refused for its content type, its JSON, its wire format or its compression does
not count. An Avro or Protobuf entry refused at the schema lookup or later counts its `Data`.

### Delivery

- `Transformer.Type` `RAW`, the default, sends the event data as the message body: for `PutEvents`,
  the envelope. `WITH_METADATA` sends `{"Data": ..., "Metadata": ..., "SystemMetadata": ...}`.
  `JSONATA` sends what its expression gives, with `JsonataConfiguration.Expression` in `{% %}`. A string
  is sent as it is. Anything else is sent as JSON. An expression that gives nothing, or `null`, fails the
  event.
- `$events` is the only variable bound, besides the functions of Step Functions. `$eval` is off. For a queue
  or a topic it is the event, in the `WITH_METADATA` form. For a function's `LambdaParameters` it is an array of the
  batch's events. `$now()` and `$millis()` give one instant for all parameters of an event, and another one
  in the transformer. An expression may run for 1 second and nest 100 levels deep. Past that it fails with
  `U1003` or `U1001`. The expressions of a queue subscriber run before `PutEvents` returns.
- `SqsParameters` (`MessageGroupId`, `MessageDeduplicationId`, `DelaySeconds`, `MessageAttributes`),
  `SnsParameters` (`MessageGroupId`, `MessageDeduplicationId`, `Subject`, `MessageStructure`,
  `MessageAttributes`) and
  `LambdaParameters` (`Qualifier`, `DurableExecutionName`, `TenantId`, `InvocationTimeoutSeconds`)
  take a literal or a JSONata expression, such as `{% $events.SystemMetadata.EventGroupId %}`. An
  expression must give a string, or nothing. The names of `MessageAttributes` and their `StringValue` take
  one too. `BinaryValue` and `DataType` are always literals. A value that starts with `{%` and ends with `%}`
  is an expression. It is refused when the subscriber is created if it has whitespace around it, is blank or
  does not parse.
- A queue or a topic gets the events one `PutEvents` call, webhook event or AWS service event makes for the
  subscriber in batches of up to `BatchConfiguration.MaxBatchSize`, 10 when not set. It gets one message per
  event, in the bus's sequence order, also across concurrent `PutEvents` requests. The messages are in a queue
  before `PutEvents` returns. A topic never holds up `PutEvents`. A failed batch is
  retried and dead-lettered as a function's is. A retry sends the whole batch again, so a queue or a topic can
  get an event twice.
- Such a batch fails with `RESOURCE_NOT_FOUND` when the queue or topic does not exist. It fails with
  `CUSTOMER_VALIDATION` when a `DelaySeconds` is not an integer, when a parameter does not give a string,
  when an attribute name gives nothing or two names give the same text, when a `BinaryValue` is not Base64, or
  when the target refuses the batch as a whole, for example a FIFO queue and an event without a group id. It
  fails with `PARTIAL_BATCH_FAILURE` when the target refuses some entries, and it takes the rest. An expression
  with no value leaves its parameter out. A `StringValue` gets an empty value instead, which a queue refuses.
- A transformation that fails fails only its event, with `INPUT_TRANSFORMATION_FAILURE`. The event goes in a
  batch of its own, which is retried and dead-lettered alone. On an `UNORDERED` subscriber the others stay
  together. On a `FIFO` subscriber the events before it are delivered first, and the events after it are
  evaluated once it is delivered or dead-lettered. A parameter that fails fails the whole batch with
  `CUSTOMER_VALIDATION`.
- Each retry evaluates the transformer and the parameters again. A transformation that fails only on a retry
  splits the batch in the same way, and each part keeps the number of retries already made. On a `FIFO`
  subscriber an event that recovers can join its batch again.
- A function receives a JSON array of events, each in the form `Transformer.Type` gives. The events one
  `PutEvents` call, webhook event or AWS service event makes for the subscriber go in one invocation, in
  sequence order. `BatchConfiguration.MaxBatchSize`, 10 when not set, caps the events in an invocation.
  With a `MaxBatchSize` of 1 the function receives each event alone, not in an array.
  `MaxBatchWindowInSeconds` is stored but not applied.
- A `JSONATA` string goes into the payload as text, without quotes. The string `{"a": 1}` arrives as an
  object. An empty string with a `MaxBatchSize` of 1 arrives as `{}`. A payload that is not JSON fails the
  batch with `CUSTOMER_VALIDATION` and a `targetRequestId`, and the function is not invoked. Text after the
  first JSON value is accepted.
- `LambdaParameters` are resolved once for each invocation. An expression with no value leaves its parameter
  out. `Qualifier` and `DurableExecutionName` are passed to Invoke. `InvocationType` `EVENT` invokes the
  function asynchronously. `REQUEST_RESPONSE`, the default, invokes it synchronously. A subscriber's
  invocations run in order and never hold up `PutEvents`. `TenantId` and `InvocationTimeoutSeconds` are
  evaluated but not applied.
- A failed batch is retried after about 0.5 s, then four times longer each time.
  The retries stop when `MaxRetryAttempts` (5 when not set) is used up, or when the next retry would start
  later than `MaxEventAgeInSeconds` (300 when not set) after the event's ingestion, or for a `FIFO` subscriber
  after the batch's first attempt. A `FIFO` subscriber's later events wait meanwhile. An `UNORDERED`
  subscriber's do not. Then the batch goes to the
  `OnFailureConfiguration` queue as one message. Its body has `id`, `version`, `busArn`, `subscriberArn`,
  `targetArn`, `errorCode`, `errorMessage`, `exhaustedRetryCondition`, `retryAttempts` and `failedMessages`,
  which lists `eventId`, `eventGroupId`, `deduplicationId` and `timestamp` for each event. A missing function
  is `RESOURCE_NOT_FOUND` with a `targetRequestId`, any other function failure is `COMPUTE_EXECUTION_ERROR`.
  The codes of a queue or a topic are above. The message attributes are `BUS_ARN`, `SUBSCRIBER_ARN`,
  `TARGET_ARN`, `ERROR_CODE`, `ERROR_MESSAGE`, `EXHAUSTED_RETRY_CONDITION` and `RETRY_ATTEMPTS`. A standard
  queue gets the first event's group id as its message group id. A FIFO queue also gets the event id as its
  deduplication id. A dead-letter send that fails, because the queue is missing or the role is refused, is
  retried five times with the same waits and then dropped. A `FIFO` subscriber's later events wait for it. An
  `EVENT` invocation that Lambda accepts counts as delivered. Pending retries are kept in memory. A reset, a
  restart or deleting the subscriber drops them.
- The `OnFailureConfiguration` queue must be in the caller's Region and account, or `CreateSubscriber` and
  `UpdateSubscriber` answer `InvalidInputException`. A FIFO queue is accepted, and so is a queue that does not exist.
- A `STOPPED` subscriber receives nothing until it is resumed.
- With IAM enforcement on, each delivery and each dead-letter send is made as the `RoleArn` role. The role must
  trust `events.amazonaws.com`, and `aws:SourceArn` is the subscriber's ARN. A delivery is checked as the same
  `SendMessageBatch`, `PublishBatch`, `Invoke` or `PutRawEvents` request made directly, the target's tags included, and a
  dead-letter send as a `SendMessage`, so a `Qualifier` given apart from the function's ARN is checked on the
  function, as a direct `Invoke`'s is. The role's policies and the target's resource policy decide together, so a
  resource policy that allows only `events.amazonaws.com` does not let the role in. A refused delivery fails with
  `ACCESS_DENIED` and is retried. When the role is refused, a missing queue is still `RESOURCE_NOT_FOUND`, but a
  missing topic or function is `ACCESS_DENIED`. When the role is allowed, a missing target is `RESOURCE_NOT_FOUND`
  as above.

### Event bus targets

- The `TargetArn` is `arn:aws:events:<region>:<account>:event-busv2/<name>/<id>`. A subscriber cannot target its
  own bus. A bus that does not exist is accepted when the subscriber is created.
- Each event arrives on the target bus as a new event with its own `aws:EventId`, `aws:IngestionTime` and sequence
  number, and that bus's subscribers filter it as usual. Its data is what the transformer gives: the event data
  unchanged with `RAW`, the `WITH_METADATA` object, or the `JSONATA` result. A string result is read as JSON.
  The event keeps its `ContentType`, except that an Avro or Protobuf event goes on as `application/json` without
  `aws:SchemaId` and `aws:RegistryType`, as on AWS. With `RAW` it also keeps `aws:Source` and `aws:DetailType`.
- The events one publish makes for the subscriber go to the target bus in batches of up to `MaxBatchSize`, 100
  when not set. A batch is also split so that the data it forwards stays within 95% of 1048576 bytes. The
  metadata does not count there, and an octet-stream event counts its own bytes, not their Base64 text. A batch
  takes one block of sequence numbers there. A failed batch is retried whole and dead-lettered as a queue's is, so
  the events the target bus took arrive there again with new ids, unless `CONTENT_BASED` deduplication drops them.
- `EventBusV2Parameters.Metadata` replaces the event's metadata. Without it, the event keeps its own. Its keys and
  values take a literal or a JSONata expression. `SystemMetadata.EventGroupId` and `DeduplicationId` take one too,
  and fill in as they do for `PutEvents`. The original event's ids are not kept. With
  `DeduplicationConfiguration` `CONTENT_BASED`, the deduplication id is the `PutRawEvents` hash of the data and
  the metadata. The target bus drops a repeat as it does for `PutEvents`.
- When the subscriber is created, an expression is refused only for whitespace around it, as
  `InvocationTimeoutSeconds` is. An expression that does not parse fails the batch when it is delivered.
- A metadata key or value that gives nothing, or does not give a string, fails the batch with
  `CUSTOMER_VALIDATION`. So does a forwarded event that breaks a `PutRawEvents` constraint, such as an empty
  metadata value or a key with `/`, with a `targetRequestId`. So does a batch whose data and metadata come to over
  1048576 bytes, as `PutRawEvents` counts them. Data that is not JSON fails with `PARTIAL_BATCH_FAILURE`, and the
  other events of the batch are delivered. A bus that does not exist is `RESOURCE_NOT_FOUND`.
- With IAM enforcement on, the role needs `events:PutEvents` on the target bus for an AWS service event that a
  `RAW` subscriber forwards, also from a bus that got it the same way. Every other event needs
  `events:PutRawEvents`, `PutEvents` events too. The
  [AWS documentation](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-target-bus.html#eb-custom-bus-target-bus-role)
  says `events:PutEvents` for every event with a `PutEvents` envelope, but AWS refused a role allowed only that for
  a `PutEvents` event, and for a service event that a `JSONATA` or `WITH_METADATA` subscriber forwards. The
  `aws:RequestedRegion` of the check is the target bus's Region.
- Each event is checked once, as a forwarded event: `events:eventBusInvocation` is `true`, where a direct
  `PutEvents` or `PutRawEvents` gives `false`. `events:SystemMetadata/ContentType` holds the event's content type,
  and `events:SystemMetadata/AwsSource` and `events:SystemMetadata/AwsDetailType` its source and detail type, which
  an event checked as `events:PutEvents` also carries as `events:source` and `events:detail-type`. An event a
  `JSONATA` or `WITH_METADATA` subscriber forwards has no source or detail type, so those keys are absent.
- An event that already passed through the target bus, or whose original did, is dropped without a dead-letter
  record. This stops loops such as a bus forwarding back to the bus it got the event from.

### Classic event bus targets

- The `TargetArn` is `arn:aws:events:<region>:<account>:event-bus/<name>`. It must be in the subscriber's account
  and Region. A bus that does not exist is accepted when the subscriber is created.
- A parameter block is refused. Only the `RAW` transformer is accepted. `MaxBatchSize` is at most 10 and is 10
  when not set.
- A `PutEvents` event arrives as a classic event with its source, detail-type, detail and resources. It gets a new
  id and the delivery time as its time. The time of the original entry is not kept.
- A `PutRawEvents` event fails with `PARTIAL_BATCH_FAILURE` and the target error code `InvalidArgument`. The
  other events of the batch are delivered.
- A classic bus that does not exist drops the events. There is no failure and no dead-letter record.
- With IAM enforcement on, the role needs `events:PutEvents` on the classic bus for every event. Each event is
  checked as a forwarded event, with its own `events:source` and `events:detail-type`, and a raw event with neither,
  as on a target bus. One refused event fails the whole batch with `ACCESS_DENIED`. The
  [AWS documentation](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-target-bus.html)
  says that another Region works and that `PutRawEvents` events need `events:PutRawEvents`. AWS refused another
  Region and checked `events:PutEvents` for every event.

### Universal targets

- The `TargetArn` is `arn:aws:events:::aws-sdk:<service>:<apiAction>`, with `UniversalTargetParameters.Input`
  and a `BatchConfiguration` that sets both `MaxBatchSize` and `MaxBatchWindowInSeconds`. A `Transformer` is
  refused. Floci checks the target, the `Input` and the batch settings as AWS does, for every action in AWS's
  index of services and actions. An action AWS blocks, such as `getItem` or `eventbridge:putEvents`, is refused
  with AWS's message.
- `Input` is one JSON value or one `{% %}` expression. A JSON `Input` must hold every required member of the
  action. `{% %}` strings inside a JSON `Input` are not checked.
- `InvocationTimeoutSeconds` is an integer from 1 to 30 or a `{% %}` expression. The API model and the user guide
  say an expression is not supported, but AWS accepts one on create and update and returns it as given. The
  subscriber's CloudFormation schema explains why: the service applies the timeout before it resolves JSONata, so
  an expression is never evaluated there.
- Floci calls the action on itself as the delivery role, so the service checks and answers it as any other call.
  A subscriber for an action of a service Floci does not serve is refused with `InvalidInputException`.
- The call is made in a session of the delivery role whose name starts with `AssumedByEventBridge.`, followed by a
  random part, as the
  [Amazon MWAA Serverless User Guide](https://docs.aws.amazon.com/mwaa/latest/mwaa-serverless-userguide/workflows-event-driven.html)
  gives it, so a policy comparing `aws:userid` sees that name.
- One call is made for a batch of up to `MaxBatchSize` events. `MaxBatchWindowInSeconds` is not applied. An
  `Input` expression is evaluated once for the batch, with `$events` as an array of the events in the
  `WITH_METADATA` form, also for a batch of one. A result that is not an object is an empty request. A `{% %}`
  string inside a JSON `Input` is sent as its own text.
- The request members are named and read as in the AWS SDK for Java. The first member that does not read, or a
  missing required member, fails the batch. The text of a blob member is sent as its bytes. The `Body` of
  `s3:putObject` is stored as the JSON text of its value, so a string keeps its quotes.
- A failure is retried and dead-lettered like any other. An error of the service carries its own message and its
  request id as the `targetRequestId`, whatever the code. An `Input` that fails is `CUSTOMER_VALIDATION`. AWS
  differs here from the codes in
  [its guide](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-retry.html), and Floci does what
  AWS was measured to do:

    | Failure | `errorCode` on AWS and Floci | `errorCode` in the guide |
    |---------|------------------------------|--------------------------|
    | The `Input` expression throws | `CUSTOMER_VALIDATION` | `INPUT_TRANSFORMATION_FAILURE` |
    | The service answers 403 | `CUSTOMER_VALIDATION` | `ACCESS_DENIED` |
    | The resource does not exist | `CUSTOMER_VALIDATION` | `RESOURCE_NOT_FOUND` |
    | The service answers 409 | `CUSTOMER_VALIDATION` | `RESOURCE_CONFLICT` |
    | The service answers 413 | `CUSTOMER_VALIDATION` | `REQUEST_TOO_LARGE` |
    | The service answers 429 or a throttling error | `THROTTLING` | `THROTTLING` |
    | The service answers 5xx | `INVOCATION_DEPENDENCY_INTERNAL` | `INVOCATION_DEPENDENCY_INTERNAL` |

- A request that cannot be written, such as `s3:putObject` with an empty `Key`, is a failure inside EventBridge. AWS
  and Floci retry it without limit, whatever the `RetryPolicy`, and write no record. Floci logs a warning.
- Known differences: the access denied message has no console link and no authorization id. The error for an
  unknown member lists the known ones in the order of the API model. A role that EventBridge cannot assume leaves
  an `ACCESS_DENIED` record, where AWS leaves none. `InvocationTimeoutSeconds` is checked when the subscriber is
  created and not applied.

### Replaying retained events

A subscriber created with `StartingPosition` `POINT_IN_TIME` first receives the events the bus retained, then the
events published after it was created.

- `PointType` `HORIZON` starts at `RetentionWindowStartTime`. `TIMESTAMP` starts at `StartingPoint`. An event
  ingested exactly at `StartingPoint` is included.
- With `EndPoint`, the subscriber receives the retained events ingested before `EndPoint` and nothing after them.
  Its `State` stays `RUNNING`. A subscriber created `STOPPED` starts its replay when it is resumed.
- The subscriber's filters, transformer and target parameters apply as they do to live events. A replayed event
  keeps its `aws:EventId`, `aws:SequenceNumber`, `aws:IngestionTime`, `EventGroupId` and `DeduplicationId`, and its
  `aws:DeliveryType` is `REPLAY`. The events published after the subscriber was created are `LIVE`. AWS starts a
  replay after a short delay and marks events `REPLAY` until it has caught up. Floci queues the retained events when
  it creates the subscriber and sends them in the background, so `CreateSubscriber` does not wait for them. A `FIFO`
  subscriber receives them before any later event. A replayed event's `MaxEventAgeInSeconds` counts from the replay,
  as on AWS. A replay that a restart interrupts is not resumed.
- `CreateSubscriber` answers a `PointType` that is missing or unknown with AWS's model wording, before it looks
  up the bus. It checks the rest of the configuration in this order, after the target and batch settings, and
  answers `InvalidInputException` with AWS's wording. `PointInTimeConfiguration` must be given with `POINT_IN_TIME`, and only
  then. `TIMESTAMP` needs a `StartingPoint` after the epoch, and `HORIZON` takes none. `StartingPoint` must not be
  in the future. Without `EndPoint`, it must be at least 5 minutes in the past. It must be inside the retention
  window. `EndPoint` must not be in the future, must be inside the retention window, and must be after
  `StartingPoint`. The window is compared in whole seconds, as AWS accepted a point 1 ms before it.
- Retained events are stored like the bus's other state. An event older than the retention period is deleted when
  the bus next takes an event, before a replay, and before `UpdateEventBus` changes the period, so a longer period
  does not bring it back. Deleting the bus deletes its events.

### Updating a subscriber

`UpdateSubscriber` changes only the settings the request gives. Its `InvokeConfiguration` replaces the role and
the target parameters but has no `TargetArn`: a subscriber keeps its target. An update is checked as a whole, so a
request with one invalid setting changes nothing. `DescribeSubscriber` and `ListSubscribers` return `Revoked` once the subscriber is revoked, and leave it out before.

### Stopping and resuming a subscriber

An update that moves `State` from `STOPPED` to `RUNNING` resumes the subscriber. Its `ResumePosition` says where
delivery resumes, and defaults to `LAST_PROCESSED`.

- With `LAST_PROCESSED`, the subscriber receives the retained events published while it was stopped, as `LIVE`
  events. Its filters as they are at the resume apply, so a filter changed while it was stopped applies to them.
  With `LATEST`, it skips them. A subscriber created `STOPPED` has been stopped since its create.
- A `POINT_IN_TIME` subscriber created `STOPPED` starts its replay when it is resumed. It receives the events from
  before its create as `REPLAY`, then, with `LAST_PROCESSED`, those published after its create as `LIVE`. One with
  an `EndPoint` receives no event published after its create.
- An event that expired while the subscriber was stopped is not delivered. Floci sends the stopped period's events
  in the background. A `FIFO` subscriber receives them after the events published before it stopped, and before
  any later event. Their `MaxEventAgeInSeconds` counts from the resume, as on AWS.
- `ResumePosition` on an update that does not move `State` from `STOPPED` to `RUNNING` is refused with
  `InvalidInputException`. So is `LATEST` for a `POINT_IN_TIME` subscriber created `STOPPED` and never resumed,
  with AWS's wording for a subscriber with or without an `EndPoint`. These checks come after the update's other
  settings. An unknown `ResumePosition` gets AWS's model wording before the subscriber is looked up.
- AWS also refuses `LATEST` while a replay is still catching up to the latest events. It refused it 36 seconds after
  a replay started and accepted it 48 seconds after. Floci queues the whole replay when the subscriber starts, so a
  subscriber that has started has caught up.

## Revoking a resource

`RevokeResource` takes the ARN of an event source or of a subscriber and answers it back. A revoke cannot be
undone. A second revoke answers `200` and changes nothing.

- A revoked source answers `403` on its webhook URL for every POST that reaches authentication. Its secret stays
  and its name stays taken. `UpdateEventSource` and `RotateWebhookCredentials` answer `InvalidStateException`
  (409) after their own `400` checks. A rotation also checks its `ClientToken` first, so a repeat of an earlier
  rotation still answers `200`.
- A revoked subscriber receives no more events. `UpdateSubscriber` answers `InvalidStateException` (409) after its
  own `400` checks.
- Both stay `ACTIVE` or `RUNNING`, report `Revoked`, and can still be described, listed and deleted.
- `DeleteEventBus` ignores revoked sources and subscribers. A revoked resource outlives its bus. Its description
  then has no `Configuration` for a source. A subscriber has no `InvokeConfiguration`, `BatchConfiguration`,
  `Transformer`, `RetryPolicy`, `FilterConfiguration`, `OnFailureConfiguration` or `LogConfiguration`, and its
  `Description` reads `*** Not accessible: event bus deleted ***`. A new bus of the same name does not take it
  over. It can have a subscriber of the orphan's name, but a source name stays taken.
- The ARN of a webhook source or subscriber that does not exist is answered `403` as access denied. A source ARN of
  type `aws.service` or `aws.partner` that does not exist is answered `404`.

## Webhook event sources

Floci serves event sources of the `WebhookEventsConfiguration` and `AwsServiceEventsConfiguration` kinds. This
section covers the webhook kind. A `PartnerEventsConfiguration` always fails, as described below.

- A source is `ACTIVE` at once. Its ARN is
  `arn:aws:events:<region>:<account>:event-sourcev2/webhook/<name>/<id>`.
- A source name is unique per account and Region, across event buses.
- The webhook URL is `<scheme>://<host id>.c01.events-webhook.<region>.<authority>/<token>/`. The scheme and
  authority are those of Floci's base URL. A POST to it publishes an event, as described below.
  With TLS on, Floci's generated certificate names the webhook hosts of a Region once a source is created or
  described there. A user-provided certificate must name `*.c01.events-webhook.<region>.<host>` itself.
- Each source has a Secrets Manager secret named `events-webhook!<uuid>`, owned by `events-webhook`. It holds the
  static token, the HMAC secret, or the Basic credential as `{"username":"...","password":"..."}`. A credential
  the request leaves out is generated. The secret ARN is in `EventSourceDetails.WebhookDetails.SecretArn`.
- `DescribeEventSource` returns `Configuration` as given, without `SecretValue`, `Username` and `Password`.
- `UpdateEventSource` replaces the whole webhook configuration and keeps the URL, the secret and the
  authentication type. It does not accept credentials.
- `RotateWebhookCredentials` replaces the credential in the secret and keeps the URL, the secret ARN and
  `LastModifiedTime`. The new value becomes `AWSCURRENT` and the one it replaces `AWSPREVIOUS`. The webhook URL
  keeps accepting the credential the last rotation replaced for 15 minutes. An earlier one is refused at once.
  `Credential` must set the member of the source's authentication type, or be left out to generate a value.
  Basic keeps its username. A repeat of a `ClientToken` of the source with the same request changes nothing.
  Floci forgets a token 8 hours after its rotation. A rotation answers `InvalidStateException` (409) when the
  secret is scheduled for deletion or deleted.
- `KmsKeyIdentifier` is returned as given, and the secret is encrypted with that key. An update that changes the key
  re-encrypts the secret, and one that leaves it out or sets `""` returns the secret to the default key. A key that
  does not exist answers `AccessDeniedException` (403), and an AWS managed key such as `alias/aws/secretsmanager`
  answers `InvalidInputException` (400), and so does a key ARN of another Region or account.
- `DeleteEventSource` schedules the secret for deletion at once.
- `DescribeEventSource` and `ListEventSources` return `Revoked` once the source is revoked, and leave it out before.

### Receiving events

A POST to the webhook URL authenticates the caller and publishes the body as an event on the source's bus.
Subscribers receive it as they receive a `PutEvents` event, with the next sequence number of the bus.
The request is answered in this order.

1. A method other than POST is `400`, even on an unknown URL.
2. A path that is not exactly `/<token>/` or a token that does not belong to the host is `404`. A query string is accepted.
3. A body over 1048576 bytes is `400`.
4. A caller that fails authentication is `403`. So is a URL whose source was deleted.
5. A body that is not one JSON value is `400`.

The answers are `OK`, `Forbidden`, `Bad Request` and `Not Found` as `text/plain`, with `x-amzn-RequestId`.
A `400` also sends `Connection: close` and closes the connection.

- The body may be any JSON value. Floci refuses an empty body, a duplicate key at any depth, a second value,
  trailing text, a byte order mark, text that is not UTF-8, `NaN`, single quotes, comments, trailing commas and a
  leading zero.
  Floats are written as doubles, so `1e2` becomes `100.0`. Integers keep their size. `Content-Type` is not checked.
- `StaticTokenAuthConfiguration` compares the whole value of `TokenHttpHeader` with the secret.
  `BasicHttpAuthConfiguration` reads `Authorization` with the scheme `Basic` in any case and one space.
- `HmacAuthConfiguration` signs the body, the timestamp and the body, or the message id, the timestamp and the body,
  with `Algorithm` `SHA1` or `SHA256`. `Encoding` is `HEX` or `BASE64`. A hex signature may be in any case.
  A Base64 signature may lack padding and may not be URL-safe. `SecretEncoding` `BASE64` decodes the secret first.
  `SignaturePrefix` is required when set. `Delimiter` splits a list of signatures and any one may match.
  When `SignatureHttpHeader` and `TimestampHttpHeader` are the same header, the elements may come in any order.
  A timestamp is epoch seconds or an ISO-8601 date and time with an offset. `TimestampToleranceInSeconds` applies
  to past and future, and is 300 when the source does not set it. A message id with a `.` is refused.
- The event is `Data`, `Metadata` and `SystemMetadata`. `Data` is the parsed body. `Metadata` holds the
  `MetadataHttpHeaders` of the source under lower-case names. Repeated headers are joined with `, `.
  An empty value and a value over 1024 UTF-8 bytes are dropped. The names come in the order AWS gives them,
  which is that of a hash map and not that of the list.
- `SystemMetadata` has `EventGroupId`, `DeduplicationId`, `ContentType`, `aws:IngestionTime`, `aws:EventId`,
  `aws:SequenceNumber` and `aws:DeliveryType`. It has no `aws:Source` or `aws:DetailType`.
- A `WITH_METADATA` subscriber receives the three parts. A `RAW` subscriber receives the request body as sent.
- `DeduplicationType` `CONTENT_BASED` drops a request whose body bytes and copied metadata the source saw in the
  last 5 minutes. The request is answered `200` and publishes nothing. `EventGroupId` and `DeduplicationId` are then
  a 64 character hash, and otherwise a random UUID. The hash is SHA-256 over an encoding of Floci's own,
  so it does not equal the hash AWS gives. The hashes are kept in memory and are lost on restart.
- The host of the request decides the source. The Region in the host is not checked.
- Not emulated: `429` throttling and `LogConfiguration` delivery.

## AWS service event sources

An `AwsServiceEventsConfiguration` source forwards the events of one AWS service, such as `aws.ssm`, to its bus.

- A source is `ACTIVE` at once. Its ARN is
  `arn:aws:events:<region>:<account>:event-sourcev2/aws.service/<name>/<id>`. It has no `EventSourceDetails`, and
  `ListEventSources` answers `Type` `AWS_SERVICE_EVENTS`.
- `DescribeEventSource` returns `Configuration` as given. `Pattern` is the exact string that was sent.
- Floci creates a managed rule on the default bus of the account and Region. It is named by the id in the source
  ARN and has `ManagedBy` `events.amazonaws.com`. Its pattern sets `source`, `account` and `region`, then the members
  of `Pattern` in their own order. Its one target is the bus of the source. `OnFailureConfiguration.Arn` becomes the
  target's `DeadLetterConfig`.
- `Pattern` may not set `source`, `account` or `region`. The dead-letter queue must be a standard queue of the
  caller's account and Region. A queue that does not exist is accepted.
- An event of the service that matches the managed rule reaches the bus. `Data` is the event of the default bus
  as it is. `Metadata` is empty. `SystemMetadata` has `EventGroupId` and `DeduplicationId`, both the event id,
  then `ContentType`, `aws:IngestionTime`, `aws:Source`, `aws:DetailType`, `aws:EventId`, `aws:SequenceNumber` and
  `aws:DeliveryType`. A bus takes one event per event id, however many sources of the service it has.
- Only an event a Floci service sends meets the managed rule. AWS refuses a `PutEvents` entry whose source starts
  with `aws.`. Floci still takes one on the default bus, and only your own rules see it.
- `UpdateEventSource` replaces the whole configuration and rewrites the rule. A `Description` alone leaves the rule
  alone. The type of a source cannot change.
- A `Pattern` that is no event pattern on its own, such as `{}`, is answered `400` with
  `EventSource forwarding could not be provisioned: InvalidEventPatternException`. The source is still kept. After
  a create it is `CREATE_FAILED` with no rule. After an update it is `UPDATE_FAILED`, holds the new configuration,
  and keeps the rule it had. A later valid update makes it `ACTIVE` and writes the rule.
- `DeleteEventSource` removes the managed rule. A revoked source keeps its rule and takes no more events.
- `DeleteEventBus` is blocked by a source that is not revoked, but not by one that is `CREATE_FAILED`.
- `RotateWebhookCredentials` does not take the ARN of a service source.

A `PartnerEventsConfiguration` always fails with `InvalidInputException`, as AWS does for a partner event source
that does not exist, since Floci models no partner event sources.

## Tags

`TagResource` refuses to take a bus, a subscriber or an event source past 50 tags with `LimitExceededException`.
A key that starts with `aws:` in any case is refused with `AccessDeniedException` (403). A revoked subscriber or
event source cannot be tagged or untagged, and still lists its tags. `TagResource` and `UntagResource` do not change
`LastModifiedTime`. `DescribeEventBus`, `DescribeSubscriber` and `DescribeEventSource` return no tags.
`CreateEventBus`, `CreateSubscriber` and `CreateEventSource` refuse a key that starts with `aws:` and more than
50 tags in the same way.

## IAM

Under IAM enforcement, EventBridge V2 operations are authorized as the `events` actions of the same
name, as on AWS, and checked on the resource their request names: `PutEvents`, `PutRawEvents`,
`DescribeEventBus`, `UpdateEventBus` and `DeleteEventBus` on the `event-busv2` ARN in `EventBusArn`, the subscriber operations on the
`subscriber` ARN in `SubscriberArn`, and `CreateSubscriber` on its bus and on
`subscriber/<name>/*`, and `CreateEventBus` on `event-busv2/<name>/*`. A V2 request is never
checked on the default [EventBridge](eventbridge.md) bus. A refused request answers `AccessDeniedException` (403)
with the message `Access denied.`, as on AWS.

The tags of a bus, a subscriber and an event source are read for `aws:ResourceTag` conditions.

`CreateEventSource` and `UpdateEventSource` are checked with the source the configuration forwards as
`events:source`, as the
[event sources guide](https://docs.aws.amazon.com/eventbridge/latest/userguide/eb-custom-bus-event-sources.html)
gives it: the `AwsService` of an AWS service source, such as `aws.s3`, and the name of the partner event source
whose ARN a partner source gives, such as `aws.partner/example.com/123/orders`. A webhook source, or an update
without a `Configuration`, gives no value.

Where the two APIs share an operation name, the API serving the request decides which resource is
checked, not the members the request gives. An EventBridge request that adds a V2 bus's
`EventBusArn` is still checked on the EventBridge bus it acts on.

## CloudFormation

`AWS::EventsV2::EventBus`, `AWS::EventsV2::ResourcePolicy` and `AWS::EventsV2::Subscriber` are provisioned
from their properties. `Ref` returns the ARN of each. For a resource policy it is the ARN of its bus.

| Type | `Fn::GetAtt` |
| --- | --- |
| `AWS::EventsV2::EventBus` | `EventBusArn`, `State`, `CreationTime`, `LastModifiedTime` |
| `AWS::EventsV2::ResourcePolicy` | `RevisionId` |
| `AWS::EventsV2::Subscriber` | `SubscriberArn`, `BusName`, `CreationTime`, `LastModifiedTime` |

An update that keeps a bus's `Name` changes it in place. An update that keeps a subscriber's `Name`,
`EventBusArn`, `InvokeConfiguration.TargetArn`, `Type`, `StartingPosition` and `PointInTimeConfiguration`
changes the rest in place.
Changing any of them replaces the subscriber. With a new `Name`, the new subscriber is created and the
old one deleted once the update completes. Under the same `Name`, the old subscriber is deleted first and
then created again, the `delete_then_create` replacement its schema declares. If that update rolls back,
or the new subscriber cannot be created, the old subscriber is recreated with its original ARN and
settings; a rollback that cannot recreate it fails rather than reporting success. An update rolled back after
changing a bus or subscriber in place puts back the settings it had.

A resource policy is the default policy of a bus. A create fails when the bus already has a default policy.
An update replaces the whole policy, including a change made outside CloudFormation. Changing `EventBusArn`
replaces the resource, and the old bus's policy is deleted once the update completes.

A subscriber's [`ResumePosition`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-eventsv2-subscriber.html#cfn-eventsv2-subscriber-resumeposition)
applies to an in-place update that moves `State` from `STOPPED` to `RUNNING`, as it does on `UpdateSubscriber`. It
is ignored on create and on any other update, as AWS documents.

With `aws-cdk-lib` 2.272 to 2.273, `CfnSubscriber` lacks its `invokeConfiguration` prop
([aws/aws-cdk#38996](https://github.com/aws/aws-cdk/issues/38996)); set it with
`addPropertyOverride("InvokeConfiguration", {...})`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_EVENTBRIDGEV2_ENABLED` | `true` | Enable or disable the service |

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

QUEUE_URL=$(aws sqs create-queue --queue-name large-orders --query QueueUrl --output text)
QUEUE_ARN=$(aws sqs get-queue-attributes --queue-url "$QUEUE_URL" \
  --attribute-names QueueArn --query Attributes.QueueArn --output text)
BUS_ARN=$(aws eventsv2 create-event-bus --name orders --query EventBusArn --output text)

aws eventsv2 create-subscriber \
  --name large-orders \
  --event-bus-arn "$BUS_ARN" \
  --invoke-configuration "{\"TargetArn\":\"$QUEUE_ARN\",\"RoleArn\":\"arn:aws:iam::000000000000:role/EventBusDelivery\"}" \
  --filter-configuration '{"Filters":[{"Scope":"DATA","Pattern":"{\"detail\":{\"total\":[{\"numeric\":[\">\",500]}]}}"}]}'

aws eventsv2 put-events --event-bus-arn "$BUS_ARN" \
  --entries '[{"Source":"com.shop","DetailType":"Order Placed","Detail":"{\"total\":750}"}]'

aws sqs receive-message --queue-url "$QUEUE_URL"
```
