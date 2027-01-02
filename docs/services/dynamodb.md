# DynamoDB

**Protocol:** JSON 1.0 (`X-Amz-Target: DynamoDB_20120810.*`)
**Endpoint:** `POST http://localhost:4566/`

## ListTables authorization

With IAM enforcement enabled, `ListTables` evaluates the regional table collection
`arn:<partition>:dynamodb:<region>:<account>:table/*`. A matching allow permits listing;
a matching explicit deny overrides it. A grant for one table or a table-name prefix
does not permit listing, and a grant in another account or Region does not apply.
The listing is not filtered to the caller's individually authorized tables.

This resource matching was checked against live AWS with isolated role sessions.
Pagination and ignored table selectors do not change the collection being authorized.
Other DynamoDB operations retain their own authorization resources.
The Service Reference lists no resource type for the action, so the collection comes from that
measurement, the one thing the generated table of request resources states by hand.

## Tables of another account

A table ARN names the table of the account in it, as the developer guide says: "The table name parameter in the
DynamoDB data plane and control plane APIs accept complete Amazon Resource Name (ARN) of the table to support
cross-account operations. If you only provide the table name parameter instead of a complete ARN, the API operation
will be performed on the table in the account to which the requestor belongs." The guide's
[table of API operations](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/rbac-iam-actions.html)
gives each operation's cross-account support, vendored by `tools/aws/fetch_dynamodb_cross_account_operations.py`.

An operation it gives cross-account support acts on the other account's table, index or stream, in that account:
the item calls, `Query`, `Scan`, `SearchVectors`, the batch and transaction calls, `DescribeTable`, `UpdateTable`,
`DeleteTable`, the tag calls and the DynamoDB Streams calls `DescribeStream`, `GetShardIterator` and `GetRecords`.
With IAM enforcement enabled, the caller's policies and the table's resource-based policy decide it, as for any
resource of another account. Without it, the call is made. A request naming tables of two accounts is refused, as
before, with "Invalid request! All tables in the request must be from a single account.", and so is an ARN whose
account is not 12 digits.

Every other operation refuses another account's table, as before: `CreateTable` and the Time to Live, backup,
point-in-time recovery, Contributor Insights and Kinesis streaming destination calls with `AccessDeniedException`
"Access is denied" before any other check.

## Listing tables

`ListTables` pages by 100 names, as AWS does: the output "is paginated, with each page returning a
maximum of 100 table names", and if `Limit` "is not specified, the limit is 100". A page with more
tables after it answers with `LastEvaluatedTableName`, the name to send as `ExclusiveStartTableName`
for the next page, and that member is missing only once the account holds no more tables. `Limit` asks
for a smaller page, between 1 and 100, and a larger one is refused before the list is read.

## IAM enforcement

With IAM enforcement enabled, every DynamoDB request is checked as AWS checks it, read from the generated
tables like other services' requests. A request is checked on the table, index, stream, backup, export,
import or global table it names, by name or ARN. For an operation with cross-account support (see
[Tables of another account](#tables-of-another-account)), another account's table ARN is checked as that account's
table alone, with its resource-based policy. For any other operation a table ARN is checked as given and as the
caller's own table of that name.

- `BatchGetItem` and `BatchWriteItem` are checked on every table their `RequestItems` keys.
- Each item of a `TransactWriteItems` or `TransactGetItems` is checked on its own table as the action the
  developer guide's [transactions page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/transaction-apis-iam.html)
  gives its kind: `Put` as `dynamodb:PutItem`, `Update` as `dynamodb:UpdateItem`, `Delete` as
  `dynamodb:DeleteItem`, `Get` as `dynamodb:GetItem` and `ConditionCheck` as `dynamodb:ConditionCheckItem`, with
  the keys described under [IAM transaction and statement keys](#iam-transaction-and-statement-keys).
- Each PartiQL statement of an `ExecuteStatement`, `BatchExecuteStatement` or `ExecuteTransaction` is checked as
  the action the [PartiQL IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ql-iam.html)
  gives its verb (`dynamodb:PartiQLSelect`, `PartiQLInsert`, `PartiQLUpdate`, `PartiQLDelete`) on the table or
  index it names, as DynamoDB parses it; a batch's or a transaction's with the keys described under
  [IAM transaction and statement keys](#iam-transaction-and-statement-keys).
  An `EXISTS` statement is checked as the
  [SELECT statement it evaluates](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ql-functions.exists.html),
  and the index of a statement with `?` placeholders is read before they are bound. A request naming nothing is
  checked as its own operation on `*`; a state machine's task naming nothing is left to DynamoDB to answer.
- An `UpdateTable` adding a replica is also checked on the table in the replica's Region, as each action the
  [global tables security page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables-security.html)
  says a replica to be added needs there: `dynamodb:CreateTableReplica`, which botocore says the request invokes in
  that Region, `CreateTable`, `Query`, `Scan`, `UpdateItem`, `PutItem`, `GetItem`, `DeleteItem` and
  `BatchWriteItem`. One updating a replica is checked as `dynamodb:UpdateTable` on the table in the replica's Region.
  One disassociating the local replica is also checked as `dynamodb:DisassociateTableReplica` on the table it is sent
  for, as botocore's `UpdateTable` documentation says it needs "on the local replica".
- A `StartBulkPutItems` is checked as each action the
  [bulk put items page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Considerations.html)
  lists for it, on its scope: `dynamodb:StartBulkOperation` on `bulk-operation/*` and `dynamodb:BulkPutItems` on
  the table its `TableName` names. No action named `StartBulkPutItems` is checked, as none exists. The page also
  says the start call evaluates the target table's tags and resource-based policy: the check of
  `dynamodb:BulkPutItems` on the table is evaluated with them, while `dynamodb:StartBulkOperation` is checked on its
  own scope, which the Service Authorization Reference gives no condition key.
- A bulk put items operation then reads its input and writes its output in Amazon S3 as its caller, as the bulk put
  items page says ("DynamoDB uses the caller's credentials to access Amazon S3, so the caller's principal, not a
  DynamoDB service principal, needs bucket access"). Each request needs what the page lists for it: `s3:ListBucket`
  on the input bucket and `s3:GetObject` on each input object, for `InputS3Configuration`, and `s3:PutObject` and
  `s3:AbortMultipartUpload` on each output object, for `OutputS3Configuration`. Each is decided when the request is
  made, against the caller's policies and the bucket's own policy, with `aws:ViaAWSService` true,
  `aws:CalledVia` `dynamodb.amazonaws.com` and the `aws:SourceIp` the operation's own request carried, through none of
  the caller's VPC endpoints. One the caller may not make ends the operation `FAILED` with
  `S3AccessDenied`, as the page says, keeping the items already written.
  Each of those requests is S3's own, so the requests S3 makes to AWS KMS as its caller for it are checked too, as the
  page's `AllowKMSAccess` statement grants them "If you use AWS KMS encryption on the Amazon S3 objects": reading an
  input object under a KMS key needs `kms:Decrypt` on the key, and writing a report under one (the output's
  `S3SseKmsKeyId`, or the bucket's default) `kms:GenerateDataKey`, each through S3 (`kms:ViaService`), called via
  DynamoDB and then S3 (`aws:CalledVia`), with the encryption context S3 sends: the object's ARN, or the bucket's
  under an S3 Bucket Key. A refusal fails the operation
  with `KmsAccessDeniedException`, the code the
  [table of failure codes](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Requesting.html)
  gives "an AWS KMS key for the table or the Amazon S3 objects", a report's with a message starting "Manifest is not
  available."
- An `ImportTable` then reads its bucket, and an `ExportTableToPointInTime` writes its files, in Amazon S3 as its
  caller, needing what the
  [import](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataImport.Requesting.html) and
  [export](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/S3DataExport_Requesting.html) pages'
  policies of a caller give beside the operation: `s3:ListBucket` on the bucket and `s3:GetObject` on each object for
  an import, and `s3:AbortMultipartUpload`, `s3:PutObject` and `s3:PutObjectAcl` on each file for an export. Each is
  decided when the request is made, against the caller's policies and the bucket's own policy, with
  `aws:ViaAWSService` true, `aws:CalledVia` `dynamodb.amazonaws.com` and the `aws:SourceIp` the operation's own
  request carried, through none of the caller's VPC endpoints, and so are the requests S3 makes to AWS KMS
  as its caller for them, called via DynamoDB and then S3: `kms:Decrypt` on the
  key an object read is under, which the import page asks of "the role or user initiating the import", and
  `kms:GenerateDataKey` on the key the bucket writes a file under, each through S3 (`kms:ViaService`). A refusal ends
  an import `FAILED` with `S3AccessDenied`, as the guide's troubleshooting says ("If there are issues calling any of
  the required dependencies like Amazon S3 or CloudWatch the process marks the import status as FAILED"), and an
  export `FAILED` with `S3AccessDenied`, the code AWS's emulator of DynamoDB records for it, and the files written
  before it ("Revoking these permissions while an export is in progress will result in partial files"). The import
  page also gives the CloudWatch Logs actions on the `/aws-dynamodb/*` log groups: Floci writes no import log, so
  none is checked. An export's files are written under the bucket's default encryption, not the request's
  `S3SseAlgorithm` and `S3SseKmsKeyId`.
- A bucket another account owns is read and written as the guide's cross-account steps set it up: the request names
  the bucket's owner in `S3BucketOwner` ("For an Amazon S3 bucket in another account, set S3BucketOwner"), which
  otherwise is the caller's account ("DynamoDB sends x-amz-expected-bucket-owner, which defaults to the caller's
  account"), and each request on the bucket is decided across accounts: "If another account owns a bucket, the
  caller's identity policy and the bucket policy must both allow the access". A bucket without a policy grants the
  caller nothing. A bulk put items operation, an import or an export on a bucket whose owner is not the one expected,
  or whose policy does not grant the caller, ends `FAILED` with `S3AccessDenied`. A bucket name reaches another
  account's bucket only with `floci.services.s3.global-bucket-namespace` on.
- "DynamoDB checks the caller's permissions again while the operation runs": before reading each input object, the
  operation asks again what its start decided, against the caller's policies as they are then: `dynamodb:BulkPutItems`
  on the table, then, for a table under a customer managed key, `kms:Decrypt` on the key through DynamoDB. A caller
  that has lost one has the operation end `FAILED` with the code the
  [table of failure codes](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/BulkPutItems.Requesting.html)
  gives it, `DynamoDBAccessDeniedException` or `KmsAccessDeniedException`, the items already written staying in the
  table.
- An import, an export or a bulk put items operation that an API Gateway integration or a Step Functions task starts
  as its role has that role as its caller. Each of the Amazon S3 requests above, each request S3 makes to AWS KMS for
  one, and what the operation asks again while it runs, are decided against the role's policies, called via the same
  services, as the import page asks of "the role or user initiating the import".
- A call on the items of a table encrypted under a customer managed key, or of its index, also needs `kms:Decrypt` on
  that key, as
  [AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
  decides it for `GetItem`, `PutItem`, `UpdateItem`, `DeleteItem`, `Query`, `Scan`, `BatchGetItem`,
  `BatchWriteItem`, `TransactGetItems`, `TransactWriteItems`, `ExecuteStatement`, `BatchExecuteStatement`,
  `ExecuteTransaction`, `SearchVectors` and `StartBulkPutItems`, the last as the bulk put items page says ("If the
  caller does not have it, StartBulkPutItems returns an AccessDeniedException and no operation starts"), and for
  `UpdateContributorInsights`, on the table or its index, as the
  [Contributor Insights IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Contributor_Insights_IAM.html)
  says ("For tables encryped by KMS key, the user needs to have kms:Decrypt permissions in order to update
  Contributor Insights"). The request
  comes through DynamoDB's endpoint in the table's Region (`kms:ViaService`), with the table's name and account as
  its encryption context (`kms:EncryptionContext:aws:dynamodb:tableName`,
  `kms:EncryptionContext:aws:dynamodb:subscriberId`). A table under the AWS managed key, or under no KMS key of its
  own, needs nothing of AWS KMS. The key is the one the table records as `SSEDescription.KMSMasterKeyArn`, which is
  the key's ARN however `KMSMasterKeyId` named it, so pointing an alias at another key later leaves the table on its
  key. A customer managed key KMS no longer uses (disabled, or pending deletion) refuses the call whatever the
  policies allow. A call an API Gateway integration or a Step Functions task makes as its role needs the same of that
  role.
- A `CreateTable`, `UpdateTable`, `RestoreTableFromBackup`, `RestoreTableToPointInTime` or `ImportTable` whose
  `SSESpecification` (`SSESpecificationOverride` for a restore, `TableCreationParameters.SSESpecification` for an
  import) names a customer managed key also needs `kms:DescribeKey` and then `kms:CreateGrant` on that key, as the
  [encryption at rest usage notes](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/encryption.usagenotes.html)
  say ("When you select a customer managed key to protect a DynamoDB table, DynamoDB gets permission to use the KMS
  key on behalf of the principal who makes the selection", and "The principal in the CreateGrant request is the user
  who created the table"). Both come through DynamoDB's endpoint in the Region (`kms:ViaService`). The grant is
  checked as the page's example event gives it: for DynamoDB's principal in the Region, which also retires it
  (`kms:GranteePrincipal`, `kms:RetiringPrincipal`), constrained to the table's encryption context
  (`kms:GrantConstraintType` `EncryptionContextSubset`), for an AWS resource (`kms:GrantIsForAWSResource`), with
  `kms:GrantOperations` `DescribeKey`, `GenerateDataKey`, `Decrypt`, `Encrypt`, `ReEncryptFrom`, `ReEncryptTo` and
  `RetireGrant`. The grant is also checked on the AWS managed key, which the page's event names beside a customer
  managed key ("When you use a customer managed key or an AWS managed key to protect your DynamoDB table"), whether
  the table names it (`alias/aws/dynamodb`) or takes it with an `SSESpecification` that is `Enabled` without a key
  ("the default DynamoDB key alias/aws/dynamodb", as the API reference says). `kms:DescribeKey` is not, as that key's
  example policy lets DynamoDB's own principal make `kms:Describe*`. A key is decided by its own policy too, so a
  table under the AWS managed key needs no KMS permission of the caller's own, as that key's policy lets the account's
  principals make the grant through DynamoDB, but an explicit deny of `kms:CreateGrant` in the caller's policies
  refuses it. Nothing of AWS KMS is checked for a table under the AWS owned key (an `SSESpecification` left out or
  not `Enabled`), for a key KMS does not hold, or for a restore that keeps the source table's key, of which the guide
  says nothing.
- A `RestoreTableFromBackup` or `RestoreTableToPointInTime` is also checked on the table its `TargetTableName` names
  as each read and write action the
  [backup and restore IAM examples](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/backuprestore_IAM.html)
  allow beside it: `dynamodb:PutItem`, `UpdateItem`, `DeleteItem`, `GetItem`, `Query`, `Scan` and `BatchWriteItem`.
- The first `UpdateContributorInsights` that enables Contributor Insights in an account has DynamoDB create its
  service-linked role, `AWSServiceRoleForDynamoDBCloudWatchContributorInsights`, and the first
  `EnableKinesisStreamingDestination` has Kinesis Data Streams for DynamoDB create
  `AWSServiceRoleForDynamoDBKinesisDataStreamsReplication`, each as the caller ("When you enable Contributor Insights
  ..., CloudWatch Contributor Insights for DynamoDB creates the service-linked role for you"). The first
  `UpdateTable` adding a replica (a `ReplicaUpdates` entry with a `Create`) has DynamoDB create
  `AWSServiceRoleForDynamoDBReplication` the same way ("The following permission allows DynamoDB to create this role
  automatically when you create a global table for the first time"). So the caller also needs
  `iam:CreateServiceLinkedRole` on that role, as the example policies of the
  [Contributor Insights IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Contributor_Insights_IAM.html)
  and the [Kinesis Data Streams IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/kds_iam.html)
  allow it beside the operation, and the
  [global tables security page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables-security.html)
  lists it among the permissions for creating a global table, with the role's service as `iam:AWSServiceName` and `aws:CalledVia`
  `dynamodb.amazonaws.com`, the service creating it. It is decided before the operation runs: a caller IAM refuses
  it gets an `AccessDeniedException`, and neither the role nor the feature is made. The role
  is made once the operation succeeds, so an operation DynamoDB refuses makes none. A disable, and any call once the
  account has the role, needs nothing of IAM. A request an API Gateway integration or a Step Functions task makes as
  its role needs the same of that role, and one an integration makes for the caller it passes through the same of
  that caller, decided before the request is made, and has the service-linked role made once it succeeds. An
  integration with neither is decided by resource policies alone, and no resource policy lets it create the role.
  The multi-account global tables page also says DynamoDB creates
  `AWSServiceRoleForDynamoDBGlobalTableSettingsManagement` for the first multi-account replica, but no AWS source
  gives that role's service principal, so nothing asks for it.
  `AWSServiceRoleForDynamoDBReplication` starts with no attached policy: the global tables page calls its policy
  `AWSServiceRoleForDynamoDBReplicationPolicy`, which no AWS managed policy is named, and the managed policy
  reference's `DynamoDBReplicationServiceRolePolicy` names no role. The legacy (2017.11.29) `CreateGlobalTable` and
  `UpdateGlobalTable` ask for nothing more and make no role: the Service Reference authorizes each by its own action
  alone, the legacy [IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/gt_IAM.html)'s
  example policies grant `dynamodb:CreateGlobalTable` alone, and its sentence saying DynamoDB creates a
  service-linked role "When you create a global table for the first time" leaves the role's name empty.
- `dynamodb:ReturnValues` and `dynamodb:ReturnConsumedCapacity` are read from the request member
  [AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
  gives each from, for the actions the Service Authorization Reference gives them, as the generated DynamoDB
  condition key table records it: `ReturnValues` on a `PutItem`, `UpdateItem` or `DeleteItem`, and on a PartiQL
  `UPDATE` or `DELETE` its `ReturnValuesOnConditionCheckFailure`, `NONE` when the request leaves it out, and
  `ReturnConsumedCapacity` on a `GetItem`, `BatchGetItem`, `BatchWriteItem`, `PutItem`, `UpdateItem`, `DeleteItem`,
  `Query` or `Scan`, absent when the request leaves it out. A single-item write's
  `ReturnValuesOnConditionCheckFailure` gives neither, and neither does a 2011-12-05 request.

## IAM transaction and statement keys

With IAM enforcement enabled, an item of a transaction and a statement of a batch or a transaction are checked with
the keys
[AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
gives them, for the actions the Service Authorization Reference gives each key, as the generated DynamoDB condition
key table records it:

- `dynamodb:EnclosingOperation` names the operation it is performed inside: `TransactWriteItems`,
  `TransactGetItems`, `ExecuteTransaction` or `BatchExecuteStatement`. A request of its own action gives none. The
  Service Authorization Reference does not give the key to `dynamodb:ConditionCheckItem`; the
  [transactions page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/transaction-apis-iam.html)'s
  example allowing only transactional operations conditions it on the key, so a check carries it too.
- An item of a `TransactWriteItems` gives its `ReturnValuesOnConditionCheckFailure` as `dynamodb:ReturnValues`,
  `NONE` when it leaves it out, as does a PartiQL `UPDATE` or `DELETE` of a batch or a transaction. A
  `StringEquals` condition on `NONE` therefore admits an item asking for nothing, and a `Null` condition finds the
  key on every item.
- An item of a `TransactWriteItems` or `TransactGetItems` gives the transaction's `ReturnConsumedCapacity` as
  `dynamodb:ReturnConsumedCapacity`, absent when the transaction leaves it out.
- A `Get` of a `TransactGetItems` gives its `dynamodb:Select` as [IAM selection](#iam-selection) describes.

An item or a statement is read by the members botocore models it with alone; another member it carries is not read.

`dynamodb:FullTableScan` tells whether a PartiQL `SELECT`, or a transaction's `EXISTS`, reads its whole table or
index, as the emulator decides it: `false` when the top-level `AND` of its `WHERE` clause compares the partition key
of the table, or of the index it reads, equal to a value, and `true` otherwise. The
[PartiQL IAM page](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ql-iam.html)'s example denying
full table scans conditions a Deny on `"Bool": {"dynamodb:FullTableScan": "true"}`. A statement on a table Floci does
not find gives none.

## Supported Actions

| Action | Description |
|---|---|
| `CreateTable` | Create a table with indexes |
| `DeleteTable` | Delete a table |
| `DescribeTable` | Get table metadata |
| `ListTables` | List all tables |
| `DescribeLimits` | Get the default account and table capacity quotas, which `CreateTable` and `UpdateTable` enforce |
| `DescribeEndpoints` | Get Floci's own host and port as the endpoint |
| `UpdateTable` | Update throughput, indexes, streams |
| `PutItem` | Write an item |
| `GetItem` | Read an item by primary key |
| `DeleteItem` | Delete an item |
| `UpdateItem` | Partially update an item |
| `Query` | Query by partition key with optional filter |
| `Scan` | Full table scan with optional filter |
| `SearchVectors` | Rank a vector index by distance from a query vector |
| `BatchWriteItem` | Write/delete up to 25 items across tables |
| `BatchGetItem` | Read up to 100 items across tables |
| `TransactWriteItems` | ACID write transaction |
| `TransactGetItems` | ACID read transaction |
| `ExecuteStatement` | Run one PartiQL `SELECT`, `INSERT`, `UPDATE` or `DELETE` statement |
| `BatchExecuteStatement` | Run several PartiQL statements, each answered or failed on its own |
| `ExecuteTransaction` | Run PartiQL statements as one transaction, all reads or all writes |
| `DescribeTimeToLive` | Get TTL configuration |
| `UpdateTimeToLive` | Enable/disable TTL on a table |
| `TagResource` | Tag a table |
| `UntagResource` | Remove tags |
| `ListTagsOfResource` | List tags |
| `PutResourcePolicy` | Attach or replace a table's or a stream's resource-based policy, optionally only at an `ExpectedRevisionId` |
| `GetResourcePolicy` | Get a table's or a stream's resource-based policy and its revision ID |
| `DeleteResourcePolicy` | Delete a table's or a stream's resource-based policy, optionally only at an `ExpectedRevisionId` |
| `DescribeContinuousBackups` | Get the point-in-time recovery status and restore window |
| `UpdateContinuousBackups` | Enable or disable point-in-time recovery |
| `UpdateContributorInsights` | Enable or disable CloudWatch Contributor Insights on a table or global secondary index |
| `DescribeContributorInsights` | Get the Contributor Insights status, mode and rule names of a table or global secondary index |
| `ListContributorInsights` | List the tables and global secondary indexes with Contributor Insights enabled |
| `RestoreTableToPointInTime` | Create a new table from a table as it was at a point in time |
| `CreateBackup` | Take an on-demand backup of a table |
| `DescribeBackup` | Get a backup and the table it was taken from |
| `ListBackups` | List backups by table, type and creation time |
| `DeleteBackup` | Delete a backup |
| `RestoreTableFromBackup` | Create a new table from a backup |
| `DescribeKinesisStreamingDestination` | List Kinesis streaming destinations |
| `EnableKinesisStreamingDestination` | Enable Kinesis streaming for a table |
| `UpdateKinesisStreamingDestination` | Update timestamp precision on an active Kinesis destination |
| `DisableKinesisStreamingDestination` | Disable Kinesis streaming for a table |
| `ExportTableToPointInTime` | Export table data, or the changes of a period, to S3 |
| `CreateGlobalTable` | Make an existing table a global table (2017.11.29) |
| `DescribeGlobalTable` | Read a global table's replication group |
| `UpdateGlobalTable` | Add or remove replica regions |
| `ListGlobalTables` | List global tables in pages, optionally filtered by region |
| `DescribeGlobalTableSettings` | Read each replica's capacity, billing mode, table class and auto scaling |
| `UpdateGlobalTableSettings` | Change them: write capacity and billing mode for every replica, read capacity and table class per replica |
| `DescribeTableReplicaAutoScaling` | Read the auto scaling settings of every replica and its global secondary indexes |
| `UpdateTableReplicaAutoScaling` | Set write auto scaling for every replica and read auto scaling for one replica |
| `DescribeExport` | Get export status and metadata |
| `ListExports` | List exports, optionally filtered by table ARN |
| `ImportTable` | Create a table and load DynamoDB JSON from S3 into it |
| `DescribeImport` | Get import status and metadata |
| `ListImports` | List imports, optionally filtered by table ARN |
| `StartBulkPutItems` | Write DynamoDB JSON records from S3 into an existing table, each with an optional condition |
| `DescribeBulkOperation` | Get bulk operation status, progress counters and failure details |
| `ListBulkOperations` | List the bulk operations of the last 90 days, most recent first |
| `CancelBulkOperation` | Stop a running bulk operation; items already written stay |

`CreateTable` and `UpdateTable` store the `WarmThroughput` of a table and of its global secondary indexes, and DescribeTable reports it. Pre-warming finishes at once, so DescribeTable always shows `ACTIVE`.

## Legacy 2011-12-05 clients

The JSON 1.0 target `DynamoDB_20111205` supports `DescribeTable`, `Query` and
`BatchWriteItem`. These operations use the selected DynamoDB backend and the
caller's account and region. Table schemas, query conditions and continuation
keys, batch delete keys, unprocessed writes and consumed capacity are translated
between the two API versions. Missing tables return `ResourceNotFoundException`.
Other operations under this legacy target return `UnknownOperationException`;
the modern target remains the full API.

With IAM enforcement enabled, a request under this target gives none of DynamoDB's fine-grained condition keys
(`dynamodb:LeadingKeys`, `dynamodb:Attributes`, `dynamodb:Select` or the request values): Floci reads them from
generated data about the 2012-08-10 API, and no source reads the older API's members for IAM. A `ForAllValues`
condition holds for a request giving none, so a policy scoping access by these keys needs the
`"Null": {"dynamodb:LeadingKeys": "false"}` guard to hold such a request out.

The explicit Boto 2 suite in `compatibility-tests/sdk-test-python/legacy/`
exercises table discovery, paginated key queries and
batch deletion against the same tables used by Boto 3. The wire contracts follow
the AWS [2011-12-05 DescribeTable](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/API_DescribeTables_v20111205.html),
[Query](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/API_Query_v20111205.html)
and [BatchWriteItem](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/API_BatchWriteItem_v20111205.html)
documentation.

## IAM selection

With IAM enforcement enabled, `dynamodb:Select` is the selection
[AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
authorizes a read with, as the generated DynamoDB condition key table records it. A `GetItem`, each table of a
`BatchGetItem` and each `Get` of a `TransactGetItems` give `SPECIFIC_ATTRIBUTES` when they name a projection and
`ALL_ATTRIBUTES` when they do not. A `Query` or `Scan` gives the `Select` it states, else `SPECIFIC_ATTRIBUTES` when
it names a projection, `ALL_PROJECTED_ATTRIBUTES` when it reads an index, and `ALL_ATTRIBUTES` otherwise. Blank
expressions and empty lists name no projection. A PartiQL statement gives no `dynamodb:Select`, as the emulator
authorizes one with none.

## IAM attributes

With IAM enforcement enabled, `dynamodb:Attributes` is the top-level attributes a request names, as the developer
guide defines the key ("specified in the request parameters"), for the actions the Service Authorization Reference
gives it, as the generated DynamoDB condition key table records it:

- Each member botocore types as attribute names: the keys of a `Key`, `Item`, `ExclusiveStartKey`, `Expected`,
  `AttributeUpdates`, `KeyConditions`, `QueryFilter` or `ScanFilter`, the names in `AttributesToGet`, and the values
  of `ExpressionAttributeNames`. A name inside an attribute value's map is nested, not top-level, and is not given.
- Each expression
  [AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
  checks the request's names against, parsed in its own grammar: the top-level attribute of each path a
  `ProjectionExpression`, `KeyConditionExpression`, `FilterExpression`, `ConditionExpression` or `UpdateExpression`
  reads or writes, its `#name` tokens resolved by the `ExpressionAttributeNames` beside it.
- A PartiQL statement gives the attributes it names: a `SELECT`'s columns, `WHERE` and `ORDER BY`, an `INSERT`'s
  item, an `UPDATE`'s targets, the attributes its values read and its `WHERE`, and a `DELETE`'s `WHERE`.
- Each table of a batch, and each item or statement of a transaction, gives those of its own entry.

`dynamodb:Attributes` describes the attributes named in the request, not all attributes returned. An attributes-only
condition does not require a projection; use a `dynamodb:Select` condition when the policy must require specific
attributes. As the developer guide notes, a policy on the key lists the table's key attributes too, which a request
naming its key names.

## IAM leading keys

With IAM enforcement enabled, `dynamodb:LeadingKeys` is the partition key values a request addresses, as
[AWS's emulator of DynamoDB](https://github.com/aws/aws-emulator/tree/main/services/service-com-amazonaws-dynamodb-dynamodb-20120810)
reads them for the actions the Service Authorization Reference gives the key, as the generated DynamoDB condition
key table records it:

- A `GetItem`, `PutItem`, `UpdateItem` or `DeleteItem` gives the partition attribute of its `Key` or `Item`, each
  table of a `BatchGetItem` or `BatchWriteItem` that of each key and item it names, and each item of a transaction
  that of its own key or item, as the request of its own action does.
- A `Query` gives the value its key condition compares the partition key equal to, or the first value of the
  legacy `KeyConditions` entry comparing it `EQ`: the table's partition key, or that of the index it names.
- A PartiQL `INSERT` gives the partition attribute of the item it stores. A `SELECT`, `UPDATE`, `DELETE` or `EXISTS`
  gives the value the top-level `AND` of its `WHERE` clause compares the partition key of its table or index equal
  to, the first where it compares it twice. A clause pinning it by `OR`, `IN` or a range pins none. A statement
  request is read on the table its statement names, whatever `TableName` it carries.
- A `Scan`, and a statement pinning no partition, give none. A `ForAllValues` condition holds for a request giving
  none, so add `"Null": {"dynamodb:LeadingKeys": "false"}` to require one.

A number is given in the canonical form DynamoDB stores it in, so `12345.0` and `12345` address one partition. A binary
is given as the standard base64 of its bytes. The developer guide supports only `BinaryEquals` on a binary partition
key, which compares the bytes each side encodes; Floci gives the string operators that text too. A request one of whose
partition values has no such text, as a `BOOL`, a missing partition attribute or a number outside the range DynamoDB
stores, gives none at all.

## Legacy conditional requests

Legacy `QueryFilter` and `ScanFilter` honor `ConditionalOperator`: `OR` retains an
item when any condition matches; `AND`, including the omitted default, requires
every condition. Read limits and scanned counts apply before filtering.

The native backend accepts `KeyConditions` together with `FilterExpression`.
For legacy `Expected` conditions it also accepts `ComparisonOperator` with a single
`Value`, including EQ and NE, just as the live AWS service does. Supplying both
`Value` and `AttributeValueList`, omitting a required operand, or supplying the wrong
number of operands returns `ValidationException` without changing the item.
`NULL` and `NOT_NULL` take no operands.

These behaviors were verified against AWS in `us-east-1` on October 12, 2026:
40 pairs of equivalent conditional writes, matching and nonmatching queries,
and 30 operand cases for each of `PutItem`, `UpdateItem` and `DeleteItem`.
The SDK regression cases and recorded error messages are in
`compatibility-tests/sdk-test-python/tests/test_dynamodb_legacy_expected.py` and
`tests/fixtures/dynamodb-legacy-expected-aws.json` within that suite.

AWS's [ExpectedAttributeValue documentation](https://docs.aws.amazon.com/sdk-for-python/v4/reference/clients/dynamodb/structures/ExpectedAttributeValue/)
describes the parameter families as incompatible more broadly. Floci preserves
the combinations accepted by the live service; this does not make every mixture
of legacy and expression parameters valid.

## Streams {#streams}

DynamoDB Streams are supported via a separate target (`DynamoDBStreams_20120810`):

| Action | Description |
|---|---|
| `ListStreams` | List all streams |
| `DescribeStream` | Get stream and shard info |
| `GetShardIterator` | Get a shard iterator by position, sequence number or timestamp |
| `GetRecords` | Read stream records from a shard |

Redshift zero-ETL integrations can consume these stream records directly. See the
[Redshift DynamoDB zero-ETL](redshift.md#dynamodb-zero-etl) section for the supported sources and targets,
landing table, current-state table, checkpoint, and retry behavior.

Stream records are held in memory. `POST /_floci/state/reset` removes every stream along with the
tables, so `ListStreams` and `DescribeStream` no longer return the streams of tables created before
the reset.

### Shards, iterators and retention

By default a stream has one shard, which stays open until the stream is disabled, and keeps its
latest 1,000 records. A table's first stream names it `shardId-0000000001-00000000001`, and each
later stream of the table numbers its shards after the last one's. Shard iterators do not expire and
records do not age out. Four settings bring a stream closer to AWS. Each is off unless you set it:

- `FLOCI_SERVICES_DYNAMODB_STREAM_SHARD_COUNT` gives each stream that many open shards. An item's
  changes go to the shard its partition key picks, so they stay in order, as on AWS, where each table
  partition writes to a shard of its own. Changes to different items can land on different shards.
- `FLOCI_SERVICES_DYNAMODB_STREAM_SHARD_ROLLOVER_SECONDS` closes each open shard once it has been
  open that long, and a child shard, whose `ParentShardId` names it, takes its keys. A consumer reads
  a parent to its end before its children, as Floci's Lambda event source mappings, EventBridge Pipes
  and Redshift zero-ETL integrations do. On AWS, shards close and split on their own.
- `FLOCI_SERVICES_DYNAMODB_STREAM_ITERATOR_EXPIRY_ENABLED` expires a shard iterator 15 minutes after
  it is returned, as AWS does, and `GetRecords` then answers `ExpiredIteratorException`. The
  `NextShardIterator` of each `GetRecords` call has 15 minutes of its own.
- `FLOCI_SERVICES_DYNAMODB_STREAM_RETENTION_ENABLED` trims records 24 hours after they are written and
  drops a closed shard 24 hours after it closes, as AWS does. A disabled stream goes 24 hours after it
  is disabled, when AWS has deleted its records. `GetShardIterator` then refuses a
  sequence number the shard has trimmed with `TrimmedDataAccessException`, and one it never held with
  `ValidationException`, as AWS does.

Disabling a stream closes its open shards, each with an `EndingSequenceNumber`, and what they hold
stays readable. A `GetRecords` call that reaches the end of a closed shard returns no
`NextShardIterator`. `GetShardIterator` for a shard the stream does not have answers
`ResourceNotFoundException`. A table keeps its earlier streams, as on AWS. Enabling its stream
again, or deleting the table, leaves the stream it had `DISABLED` and readable, and `ListStreams`
lists the streams of a table newest first. Each stream keeps its own resource-based policy. After
the table is deleted, that policy can still be read and deleted, but not replaced. While its stream
is disabled, a table's description leaves out `StreamSpecification` and keeps `LatestStreamArn`.

The records of a disabled stream are kept compressed, and unpacked when they are read.

A stream keeps its `StreamViewType` for good, as on AWS. `UpdateTable` refuses to enable a stream on a
table that has one, so disable it first. A CloudFormation update with another `StreamViewType` does both, for
`AWS::DynamoDB::Table` and `AWS::DynamoDB::GlobalTable` (CDK's `TableV2`): the old stream ends `DISABLED` with
its records, and `Fn::GetAtt` `StreamArn` answers the new stream's ARN. For a global table with
multi-Region eventual consistency, the default, AWS allows it only while the table has one replica. Floci does not
check that.
A function that reads `NewImage` or `OldImage` must be changed together with the view type.

If that update fails, the rollback turns the original stream back on, so its triggers keep receiving records.
CloudFormation describes a rollback as the return to the previous working state, but AWS does not say what happens
to the stream. Two Floci limits remain. A record written between the update and its rollback
is only in the stream of the failed update. The table gets another stream when the rollback cannot turn the original
one back on: with DynamoDB Local as the engine, or when a restart or retention has removed the original. Floci
then logs a warning that triggers on the original stream receive nothing. A replica that comes back with a rollback
has none of the settings `UpdateGlobalTableSettings` gave it.

The 1,000-record limit is for the whole stream: the oldest record goes
first, whichever shard holds it. AWS has no such limit, so if a consumer can fall more than 1,000
records behind, for example one that starts at `LATEST` before a large seed, raise it with
`FLOCI_SERVICES_DYNAMODB_STREAM_MAX_RECORDS`. A closed shard that holds no records is dropped once
the shard that replaced it has closed too, so a stream that rolls over lists at most two generations
of shards while idle, and otherwise only the shards that still hold records.

## Transaction conflicts

By default, transactions that touch the same items wait for each other and then all go through,
one at a time. On AWS, a `TransactWriteItems` keeps its items busy until it commits, and requests
that reach a busy item are rejected instead:

- a `PutItem`, `UpdateItem` or `DeleteItem`, or a PartiQL `ExecuteStatement` that writes one item,
  fails with `TransactionConflictException`;
- another `TransactWriteItems`, or a `TransactGetItems`, is cancelled with
  `TransactionCanceledException`, and the item gets the reason `TransactionConflict`
  ("Transaction is ongoing for the item"). Its other items get `None`;
- a `GetItem`, `Query` or `Scan` is not affected.

To exercise code that handles those failures, such as a retry loop, set
`FLOCI_SERVICES_DYNAMODB_TRANSACTION_CONFLICTS_ENABLED=true`. A `TransactWriteItems` then keeps its
items busy from the moment its conditions hold until 10 milliseconds after it commits, about as long
as a write transaction takes on AWS, and answers when that time is up. A client that waits for one transaction before it sends
the next never sees a conflict; requests that overlap a transaction on its items do. A cancelled or
rejected request changes nothing, so it can be retried as it was sent.

The busy time is fixed, so the share of transactions that conflict under a given load is not AWS's.
A `BatchWriteItem`, or a write that is not part of a transaction, does not make other requests
conflict. The setting works with the native backend only; with the `local` backend Floci does not
start.

## Throttling of hot partition keys

By default, Floci never throttles a request. On AWS, a partition takes at most 1,000 write units and 3,000 read units
per second, and a key that needs more is refused. To see whether a design has hot keys, and to exercise the code that
handles the refusal, give each partition key a limit:

- `FLOCI_SERVICES_DYNAMODB_PARTITION_WRITE_UNITS_PER_SECOND=1000`
- `FLOCI_SERVICES_DYNAMODB_PARTITION_READ_UNITS_PER_SECOND=3000`

A lower number makes a key hot with less load. Each limit works without the other, and reads and writes do not take
units from each other. A limit counts for each partition key of a table and of a global secondary index on its own:

- a request passes while its key has units left, and then takes its whole cost, also when that is more than what is
  left. The following seconds pay the rest: 400 units at a limit of 100 block the key for four seconds;
- unused units are not saved up;
- a failed condition takes units too. On a hot key, the throttling error comes instead of
  `ConditionalCheckFailedException`;
- a global secondary index with a key that is hot for writes refuses every write to the table until the key has units
  again, also a write of an item that is not in the index. AWS refused nearly all of them. A key that is hot for reads
  refuses only its own reads.

A refused request changes nothing. It fails with `ThrottlingException` on an on-demand table and with
`ProvisionedThroughputExceededException` on a provisioned one. The throttling reasons name the table or the index, for
example `TableWriteKeyRangeThroughputExceeded` or `IndexReadKeyRangeThroughputExceeded`. They do not name the key, but
[Contributor Insights](#contributor-insights) does.

| Request | On a hot key |
|---|---|
| `PutItem`, `UpdateItem`, `DeleteItem`, `GetItem`, `Query`, `ExecuteStatement` with a key | Fails |
| `BatchWriteItem`, `BatchGetItem` | Returns the refused items in `UnprocessedItems` or `UnprocessedKeys`. Fails when all items are refused |
| `BatchExecuteStatement` | The refused statement has an `Error`, the others run |
| `TransactWriteItems`, `TransactGetItems`, `ExecuteTransaction` | Fails as a whole when one key is hot, also the key of a `ConditionCheck`. A transaction takes twice the units from the keys of a table, and the usual units from those of an index |

A throttled `TransactWriteItems` has two answers, as measured on AWS on 2026-12-30. The guide names only the second one:

- when throttling is the only reason, it fails with one of the two exceptions above;
- when another item of the transaction has a reason of its own, for example a false condition, it fails with
  `TransactionCanceledException`. The reason of the item on the hot key is `ThrottlingError` on an on-demand table and
  `ProvisionedThroughputExceeded` on a provisioned one.

`Scan`, a PartiQL `SELECT` without a partition key and `SearchVectors` are not limited. Neither are TTL deletes, imports
and bulk puts, which take no write capacity on AWS either. AWS can keep several keys in one partition, split a busy one,
and lets a key burst for a short time. Floci does none of this, so only the units per second decide. The settings work
with the native backend only; with the `local` backend Floci does not start.

## Attribute order

AWS returns the top-level attributes and every map key in a new random order on some operations.
Floci does the same on the `ReturnValues` of `PutItem`, `UpdateItem` and `DeleteItem`, on the
`Item` of a failed condition check, on `TransactGetItems`, and on the `Item` of a
`TransactWriteItems` cancellation reason. Each map is shuffled on its own. Lists and sets keep their order.

`GetItem`, `Query`, `Scan`, `BatchGetItem`, PartiQL and Streams return the same order on every call, as on AWS.
As on AWS, a map written through `PutItem`, `BatchWriteItem`, `TransactWriteItems` or the values of `UpdateItem`
is stored with its keys sorted by code point. A PartiQL literal keeps the order it is written in. An update sorts
each map on its document path again and leaves the other maps as they are. A value copied from another attribute
keeps the order of that attribute.
Set `FLOCI_SERVICES_DYNAMODB_RANDOMIZE_ATTRIBUTE_ORDER=false` to turn the shuffle off. The setting works with the native backend only. With the `local` backend, responses keep the order DynamoDB Local returns.

## Lone surrogates

As on DynamoDB, a lone UTF-16 surrogate in a request, such as `"\ud800"`, is read as `?` in key and attribute
values. In an attribute name it is refused. The same applies to the records `ImportTable` and `StartBulkPutItems` read from S3, and to
the keys IAM conditions such as `dynamodb:LeadingKeys` are checked against.

## Time to Live

With TTL enabled, a sweep runs every 60 seconds and deletes the items whose TTL attribute holds an
epoch time in the past. Each deletion writes a `REMOVE` record to the table's stream and is
forwarded to an active Kinesis streaming destination. Between sweeps, expired items remain visible
to reads until they are physically deleted, as on AWS. Use a filter expression on the TTL attribute
to exclude expired items from a Query or Scan result.

As in AWS, the records of a TTL deletion carry the DynamoDB service identity, which a `DeleteItem`
removal does not. The member names depend on where the record is read. The DynamoDB Streams API
(`GetRecords`) capitalises them, as the SDK's `Identity` shape expects:

```json
"userIdentity": {"PrincipalId": "dynamodb.amazonaws.com", "Type": "Service"}
```

The records that Lambda event source mappings and EventBridge Pipes deliver and filter use the
lowercase names the DynamoDB developer guide shows, and so does the Kinesis streaming destination
record:

```json
"userIdentity": {"type": "Service", "principalId": "dynamodb.amazonaws.com"}
```

A Lambda event source mapping or an EventBridge pipe that should see only TTL deletions filters on
it with the pattern
`{"userIdentity": {"type": ["Service"], "principalId": ["dynamodb.amazonaws.com"]}}`.

## DynamoDB Local backend

By default Floci stores tables in its own engine, the `native` backend. With
`FLOCI_SERVICES_DYNAMODB_BACKEND=local`, Floci forwards DynamoDB calls to an
[Amazon DynamoDB Local](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/DynamoDBLocal.html)
instance that you run.

Floci keeps serving the DynamoDB and DynamoDB Streams APIs on port 4566, in JSON and CBOR, with
the same authentication, IAM enforcement and CRC32 checksums as the native backend. Each call is
forwarded to DynamoDB Local over SigV4-signed HTTP/1.1. Floci never retries a forwarded request.
Floci does not start DynamoDB Local. Run it yourself, for example as a container:

```yaml
services:
  dynamodb-local:
    image: amazon/dynamodb-local:3.3.1
    command: ["-jar", "DynamoDBLocal.jar", "-inMemory"]
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
    environment:
      FLOCI_SERVICES_DYNAMODB_BACKEND: local
      FLOCI_SERVICES_DYNAMODB_LOCAL_ENDPOINT: http://dynamodb-local:8000
    depends_on:
      - dynamodb-local
```

Do not start DynamoDB Local with `-sharedDb`. It merges every account and region into one database.

Floci is tested with DynamoDB Local 3.3.1 and does not check the version it connects to. It relies
on DynamoDB Local's fixed `ddblocal` ARNs and on its separate database per access key and region.
A version that changes either one breaks ARN translation or account and region isolation.

At startup Floci waits up to 30 seconds for DynamoDB Local to answer, then fails. Any
non-success answer to that probe fails startup at once. `GET /_floci/info` reports the active
backend in `dynamodb_backend` (`native` or `local`).

### Accounts, regions and ARNs

Each account and region is a separate DynamoDB Local namespace. Floci signs forwarded calls with
the access key `floci<account-id>` and the caller's region, and DynamoDB Local keeps one database
per access key and region. A call from account `000000000000` in `eu-west-1` is signed with access
key `floci000000000000` and region `eu-west-1`.

Table, index and stream ARNs in replies are public ARNs for the account and region acted in, the caller's unless
a call acts on another account's table, such as `arn:aws:dynamodb:eu-west-1:000000000000:table/Users`. Floci rewrites the `ddblocal` ARNs that
DynamoDB Local returns. Stream records carry the caller's region. An ARN for another region is rejected, and one
for another account is acted on in that account's namespace by the operations described under
[Tables of another account](#tables-of-another-account).

### What Floci adds

- **Tags.** DynamoDB Local has no tagging, so Floci handles `TagResource`, `UntagResource`,
  `ListTagsOfResource` and `Tags` on `CreateTable` itself. It keeps the tags in its DynamoDB
  storage, in the file `dynamodb-local-tags.json`. The tags follow Floci's storage mode, so with
  `memory` storage they are lost when Floci restarts while the tables stay in DynamoDB Local.
- **Stream consumers.** Lambda event source mappings, EventBridge Pipes and other Floci stream
  consumers read the DynamoDB Local streams through the Streams API.
- **Time to live deletions.** DynamoDB Local deletes expired items itself and writes each deletion
  to the stream with the event name `UNKNOWN_TO_SDK_VERSION` and no `userIdentity`. Floci's
  `GetRecords` returns it as AWS writes it, a `REMOVE` record with the DynamoDB service
  `userIdentity` (see [Time to Live](#time-to-live)), so every stream consumer and event filter
  sees the AWS shape.

### Limits

- **No emulator reset.** `POST /_floci/state/reset` is refused with HTTP 409. Reset the DynamoDB
  Local instance instead.
- **No replicas.** Replicas and global table replica updates (`UpdateTable` with `ReplicaUpdates`)
  are refused with a `ValidationException`. A CloudFormation global table with no extra replica
  regions deploys as a single table.
- **No `TableId`.** DynamoDB Local returns none, so `DescribeTable` has no `TableId` and
  CloudFormation `Fn::GetAtt` on `TableId` is empty.
- **Short names in batch replies.** Batch replies keyed by table always use the short table name,
  including when the request named the table by ARN.
- **No tag validation.** Floci does not check tag counts or tag keys.
- **Resource Explorer searches regions Floci knows.** DynamoDB Local cannot list its namespaces,
  so Resource Explorer lists every table in each region where Floci's storage holds at least one
  table record, including tables created there directly on DynamoDB Local. A region with no such
  record is not searched: one whose tables were all created directly on DynamoDB Local, or whose
  records were lost with `memory` storage.
- **No data migration.** Data does not move between `native` and `local`. After a switch, you see
  what that engine holds.
- **DynamoDB Local sets the feature set.** Operations and features follow DynamoDB Local; see the
  [DynamoDB Local documentation](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/DynamoDBLocal.html)
  for what it supports. The other sections of this page describe the native backend.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_DYNAMODB_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_STORAGE_SERVICES_DYNAMODB_MODE` | *(global default)* | Storage mode override for DynamoDB (`memory`, `persistent`, `hybrid`, `wal`) |
| `FLOCI_STORAGE_SERVICES_DYNAMODB_FLUSH_INTERVAL_MS` | `5000` | Flush interval for `hybrid`/`wal` storage modes (milliseconds) |
| `FLOCI_STORAGE_SERVICES_DYNAMODB_ITEM_LAYOUT` | `single-file` | How items are laid out on disk: `single-file` or `per-table`. See [Item layout on disk](#item-layout-on-disk) |
| `FLOCI_STORAGE_SERVICES_DYNAMODB_ITEM_SHARDS` | `1` | With the `per-table` layout, how many files each table is split into |
| `FLOCI_SERVICES_DYNAMODB_VECTOR_INDEX_ALLOCATION_SECONDS` | `4` | Seconds a vector index added by `UpdateTable` spends in resource allocation |
| `FLOCI_SERVICES_DYNAMODB_VECTOR_INDEX_BACKFILL_SECONDS` | `10` | Seconds that index then spends backfilling before it goes `ACTIVE` |
| `FLOCI_SERVICES_DYNAMODB_TABLE_CREATING_MS` | `0` | Milliseconds `CreateTable` or a restore keeps a table `CREATING` |
| `FLOCI_SERVICES_DYNAMODB_TABLE_DELETING_MS` | `0` | Milliseconds `DeleteTable` keeps a table `DELETING` |
| `FLOCI_SERVICES_DYNAMODB_TABLE_UPDATING_MS` | `0` | Milliseconds an `UpdateTable` that changes throughput, billing mode, stream or table class keeps the table `UPDATING` |
| `FLOCI_SERVICES_DYNAMODB_GSI_ALLOCATION_MS` | `0` | Milliseconds a global secondary index added by `UpdateTable` stays in resource allocation, with the table `UPDATING` |
| `FLOCI_SERVICES_DYNAMODB_GSI_BACKFILL_MS` | `0` | Milliseconds a global secondary index added by `UpdateTable` stays backfilling, after allocation |
| `FLOCI_SERVICES_DYNAMODB_TTL_CHANGE_INTERVAL_MS` | `0` | Milliseconds after an `UpdateTimeToLive` change before the table takes another. AWS waits one hour. Native backend only |
| `FLOCI_SERVICES_DYNAMODB_LATEST_RESTORABLE_LAG_SECONDS` | `300` | Seconds `LatestRestorableDateTime` of point-in-time recovery trails the current time. Set `0` to restore the latest writes with `UseLatestRestorableTime` |
| `FLOCI_SERVICES_DYNAMODB_POINT_IN_TIME_HISTORY_MB` | `16` | MiB of point-in-time recovery history each table keeps, at least 1. Past that, the oldest changes are dropped |
| `FLOCI_SERVICES_DYNAMODB_STREAM_SHARD_COUNT` | `1` | Open shards in each stream. See [Shards, iterators and retention](#shards-iterators-and-retention) |
| `FLOCI_SERVICES_DYNAMODB_STREAM_SHARD_ROLLOVER_SECONDS` | `0` | Seconds a stream shard stays open before a child shard takes its keys. `0` keeps shards open |
| `FLOCI_SERVICES_DYNAMODB_STREAM_ITERATOR_EXPIRY_ENABLED` | `false` | Expire stream shard iterators 15 minutes after they are returned, as AWS does |
| `FLOCI_SERVICES_DYNAMODB_STREAM_RETENTION_ENABLED` | `false` | Keep stream records, and shards once closed, for 24 hours, as AWS does |
| `FLOCI_SERVICES_DYNAMODB_STREAM_MAX_RECORDS` | `1000` | Most records each stream keeps across its shards; the oldest goes first. Must be at least `1` |
| `FLOCI_SERVICES_DYNAMODB_TRANSACTION_CONFLICTS_ENABLED` | `false` | Reject requests that reach the items of a `TransactWriteItems` in flight, as AWS does, instead of making them wait. Native backend only. See [Transaction conflicts](#transaction-conflicts) |
| `FLOCI_SERVICES_DYNAMODB_PARTITION_WRITE_UNITS_PER_SECOND` | `0` | Write units each partition key of a table or a global secondary index can use per second before its writes are throttled. `0` turns the limit off. Native backend only. See [Throttling of hot partition keys](#throttling-of-hot-partition-keys) |
| `FLOCI_SERVICES_DYNAMODB_PARTITION_READ_UNITS_PER_SECOND` | `0` | Read units each partition key of a table or a global secondary index can use per second before its reads are throttled. `0` turns the limit off. Native backend only. See [Throttling of hot partition keys](#throttling-of-hot-partition-keys) |
| `FLOCI_SERVICES_DYNAMODB_RANDOMIZE_ATTRIBUTE_ORDER` | `true` | Return attributes and map keys in a random order where AWS does. Native backend only. See [Attribute order](#attribute-order) |
| `FLOCI_SERVICES_DYNAMODB_BACKEND` | `native` | Engine behind the DynamoDB API: `native` or `local`, case-insensitive. Any other value fails startup. See [DynamoDB Local backend](#dynamodb-local-backend) |
| `FLOCI_SERVICES_DYNAMODB_NATIVE_ENGINE` | `v1` | How the native backend keeps items: `v1` or `v2` (experimental), case-insensitive. Any other value fails startup. See [Engines of the native backend](#engines-of-the-native-backend) |
| `FLOCI_SERVICES_DYNAMODB_LOCAL_ENDPOINT` | *(none)* | Base URL of DynamoDB Local, for example `http://dynamodb-local:8000`. Required when the backend is `local`. Must be `http` or `https` with a host. AWS endpoints (hosts under `amazonaws.com`, `amazonaws.com.cn` or `api.aws`) are rejected |
| `FLOCI_SERVICES_DYNAMODB_LOCAL_CONNECT_TIMEOUT_SECONDS` | `2` | Seconds to wait for a connection to DynamoDB Local |
| `FLOCI_SERVICES_DYNAMODB_LOCAL_REQUEST_TIMEOUT_SECONDS` | `10` | Seconds to wait for DynamoDB Local to answer a forwarded request |

### Storage and Performance

With the `v1` engine and the `persistent` storage mode, single-item writes (`PutItem`, `UpdateItem`, `DeleteItem`) flush the affected table to disk synchronously. Batch operations (`BatchWriteItem` and `TransactWriteItems`) batch disk flushes per affected table across the entire operation, rather than flushing on every individual item mutation.

For write-heavy workloads under persistent setups, configuring `FLOCI_STORAGE_SERVICES_DYNAMODB_MODE=wal` or `hybrid` is recommended to avoid full-file rewrites on each write operation:
- `wal`: Uses an append-only write-ahead log with background compaction.
- `hybrid`: Keeps data in memory with periodic asynchronous disk flushes controlled by `FLOCI_STORAGE_SERVICES_DYNAMODB_FLUSH_INTERVAL_MS`.

### Engines of the native backend

The native backend can keep its items in two ways. `FLOCI_SERVICES_DYNAMODB_NATIVE_ENGINE` selects one at startup:

- `v1`, the default, keeps every item as a tree of objects in a sorted map, and every index in a map of its own.
- `v2` is experimental. It keeps the bytes of the items in large blocks, and sorts the table and its indexes by their places in them, to save memory and time with large tables. In the `persistent` mode it keeps them [in files](#v2-in-the-persistent-mode).

Both answer the same. In every storage mode except `persistent`, each opens what the other saved, so the setting can be changed at any restart, in both directions.

#### v2 in the persistent mode

With `v2` and `persistent` together, the items are only on disk. Memory holds their keys and their places in the files, about 250 bytes for an item with short keys. A table can then be larger than the memory. A backup, a restore, an export and `SearchVectors` still need memory for all items of the table. A write adds the item to the end of a file and does not save the rest of the table again.

- The items are in `dynamodb-items-v2/` under the persistent path, a directory for each table. Floci keeps one open file for every 4 MB of items, and at least one for every table with items. A file that Floci has deleted stays open, and keeps its space on the disk, until the garbage collector of Java has run. So there can be more of them for a while after many overwrites. At the limit of open files, writes answer 500. Floci raises its own limit to the hard limit, so set that one for very large tables (`ulimit -Hn`, or `--ulimit nofile` in Docker). `item-layout` and `item-shards` have no effect on it.
- On Windows, without Docker, a file whose items are all deleted or replaced can stay on the disk until its table is deleted.
- The first start copies the items that `v1` would load in the `persistent` mode. It opens them as `v1` does, with `item-layout` and `item-shards`, and keeps them open until the next start, so this first run needs more memory and its stop takes longer. The items in the old files stay the same.
- Items survive a stop or a crash of Floci. Floci relies on the file cache of the operating system and does not call `fsync`, so after a power failure or a crash of the machine, items that were written or changed shortly before can be missing completely, or answer with an error. Older ones can be missing too, when Floci was just moving them to another file.
- If Floci is killed during a transaction, or answers 500 because the disk is full, some of its items can be saved and others not. A retry then applies an `ADD` to the saved ones again. AWS saves all or none.

!!! warning
    `v1`, and `v2` in another storage mode, do not read `dynamodb-items-v2/`. After a switch back they find the items from before the first start with `v2`. When `v2` starts in the persistent mode again, it goes on with its own files and does not see what was written in between.

### Item layout on disk

The layouts are those of the store that both engines share. [`v2` in the persistent mode](#v2-in-the-persistent-mode) has files of its own.

In `memory` mode, an item write changes only the table in memory, with either layout.

With the default `single-file` layout and a durable storage mode, every table's items live in one `dynamodb-items.json`, and any item write saves all of them: `persistent` rewrites the file on the write, `hybrid` on the next flush, and `wal` appends the whole table to its log and rewrites the whole snapshot on compaction. A small table that changes often, such as a heartbeat table, then keeps rewriting every large table beside it.

`FLOCI_STORAGE_SERVICES_DYNAMODB_ITEM_LAYOUT=per-table` stores items under `dynamodb-items/` instead, as `FLOCI_STORAGE_SERVICES_DYNAMODB_ITEM_SHARDS` files per table (one by default). An item belongs to the file chosen by a hash of its key, and a write saves only the items it touched:

| Mode | What an item write costs on disk |
|---|---|
| `persistent` | Rewrites the one file that holds the item |
| `hybrid` | Marks that file dirty; dirty files are rewritten on the flush interval |
| `wal` | Appends one record for the item to `dynamodb-items/journal.wal`; dirty files are rewritten and the journal emptied on `FLOCI_STORAGE_WAL_COMPACTION_INTERVAL_MS` |

On first start with `per-table`, in any storage mode, an existing `dynamodb-items.json` or a `wal`-mode `dynamodb-items-snapshot.json` and `dynamodb-items.wal` is migrated into the directory, and those files are renamed with a `.migrated` suffix. When both kinds exist, the one written last is migrated. The migration is written to a staging directory and moved in place in one step, so a crash leaves either no directory or a complete one. If it cannot be written, Floci fails to start and the old files stay untouched. Once the directory holds data, old files are ignored. Switching back to `single-file` does not read the directory. A write that cannot be saved where its mode promises fails with an error, instead of only being logged: in `persistent` mode the shard file must be written, and in `wal` mode a change the journal cannot take is written to its shard file at once. The change stays in memory and is written by the next flush. Changing the shard count rewrites the files on the next start. Starting `per-table` in `persistent` or `hybrid` mode after a `wal` run that ended without compacting writes the changes left in `journal.wal` into the shard files and removes it. If `journal.wal` cannot be read, the items are not loaded and it stays untouched, see [the storage page](../configuration/storage.md#a-journalwal-that-cannot-be-read). The other DynamoDB stores (tables, backups, point-in-time recovery history, exports, imports) keep their single files.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a table
aws dynamodb create-table \
  --table-name Users \
  --attribute-definitions \
    AttributeName=userId,AttributeType=S \
  --key-schema \
    AttributeName=userId,KeyType=HASH \
  --billing-mode PAY_PER_REQUEST \
  --endpoint-url $AWS_ENDPOINT_URL

# Put an item
aws dynamodb put-item \
  --table-name Users \
  --item '{"userId":{"S":"u1"},"name":{"S":"Alice"},"age":{"N":"30"}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Get an item
aws dynamodb get-item \
  --table-name Users \
  --key '{"userId":{"S":"u1"}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Query (partition key)
aws dynamodb query \
  --table-name Users \
  --key-condition-expression "userId = :id" \
  --expression-attribute-values '{":id":{"S":"u1"}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Scan with filter
aws dynamodb scan \
  --table-name Users \
  --filter-expression "age > :min" \
  --expression-attribute-values '{":min":{"N":"25"}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Enable TTL
aws dynamodb update-time-to-live \
  --table-name Users \
  --time-to-live-specification Enabled=true,AttributeName=expiresAt \
  --endpoint-url $AWS_ENDPOINT_URL

# Enable Streams
aws dynamodb update-table \
  --table-name Users \
  --stream-specification StreamEnabled=true,StreamViewType=NEW_AND_OLD_IMAGES \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Global Secondary Indexes

```bash
aws dynamodb create-table \
  --table-name Orders \
  --attribute-definitions \
    AttributeName=orderId,AttributeType=S \
    AttributeName=customerId,AttributeType=S \
  --key-schema AttributeName=orderId,KeyType=HASH \
  --global-secondary-indexes '[{
    "IndexName": "CustomerIndex",
    "KeySchema": [{"AttributeName":"customerId","KeyType":"HASH"}],
    "Projection": {"ProjectionType":"ALL"}
  }]' \
  --billing-mode PAY_PER_REQUEST \
  --endpoint-url $AWS_ENDPOINT_URL
```

Deviations from AWS:

- **An index holds no copy of the items.** A GSI or LSI keeps its keys in memory in read order, updated
  with every write. After a restart the `v1` engine builds it by the first read that needs it, or by the
  next change of the indexes, and `v2` builds it while it loads the table. The projection is applied on
  the way out.
- **Index reads are immediately consistent.** A GSI on AWS is eventually consistent, so code that
  tolerates replication lag never exercises that wait here.
- **A new index is `ACTIVE` at once.** AWS copies the table's items into a new index first, which
  takes minutes on a large table. Nothing is copied here, so a waiter returns straight away.

## Vector indexes

A vector index serves `SearchVectors`, which ranks a table's items by the distance between a query
vector and the vector attribute each item carries. Indexes are declared on `CreateTable` or added
later with `UpdateTable`, on `PAY_PER_REQUEST` tables only. An item that does not carry the vector
attribute, or that lacks the index's `HASH` search schema attribute, is still written but stays out
of that index. `Query`, `Scan` and PartiQL cannot read a vector index.

```bash
# A table with a vector index
aws dynamodb create-table \
  --table-name Docs \
  --attribute-definitions AttributeName=docId,AttributeType=S \
  --key-schema AttributeName=docId,KeyType=HASH \
  --billing-mode PAY_PER_REQUEST \
  --vector-indexes '[{
    "IndexName": "embedding-index",
    "VectorAttribute": {"AttributeName": "embedding"},
    "Projection": {"ProjectionType": "ALL"},
    "Dimensions": 3,
    "DistanceFunction": "COSINE"
  }]' \
  --endpoint-url $AWS_ENDPOINT_URL

# Write an item carrying a vector
aws dynamodb put-item \
  --table-name Docs \
  --item '{"docId":{"S":"d1"},"title":{"S":"first"},"embedding":{"L":[{"N":"1"},{"N":"0"},{"N":"0"}]}}' \
  --endpoint-url $AWS_ENDPOINT_URL

# Search it
aws dynamodb search-vectors \
  --table-name Docs \
  --index-name embedding-index \
  --search-vector '[{"N":"1"},{"N":"0"},{"N":"0"}]' \
  --top-k 5 \
  --endpoint-url $AWS_ENDPOINT_URL
```

`DistanceFunction` is `COSINE`, `EUCLIDEAN` or `DOT_PRODUCT`. The first two rank the lowest score
first, `DOT_PRODUCT` the highest. The vector attribute is left out of a result unless
`--projection-expression` names it, and when it is named the values returned are the index's own
32 bit copies, so a `1` written to the table comes back as `1.0`.

`--search-condition-expression` takes one `=` condition on the `HASH` attribute, joined to the rest
with `AND`. An `INLINE_FILTER` attribute takes `=`, `<>`, `IN`, `attribute_exists`,
`attribute_not_exists`, `AND`, `OR` and `NOT`. A Number one also takes `<`, `<=`, `>`, `>=` and
`BETWEEN`.

Deviations from AWS:

- **The search is exact, not approximate.** AWS may return a slightly different set or order on a
  large index. Scoring every item makes a result here repeatable.
- **No index is stored.** Every search reads the vectors from the base table and converts
  them, so the work grows with items times dimensions. A large index is slower than AWS.
- **A written vector is searchable at once.** AWS copies it into the index in the background, so
  code that polls for a new vector never waits here.
- **`ItemCount` and `IndexSizeBytes` always report 0.** That is what AWS reports for a fresh index,
  because it refreshes both roughly every six hours.
- **An index created with its table is `ACTIVE` at once.** One added by `UpdateTable` walks a
  resource allocation phase and then a backfill phase. Their lengths are
  `FLOCI_SERVICES_DYNAMODB_VECTOR_INDEX_ALLOCATION_SECONDS` and
  `FLOCI_SERVICES_DYNAMODB_VECTOR_INDEX_BACKFILL_SECONDS`, 4 and 10 seconds by default, against
  minutes on AWS.
- **`SearchVectors` is served on Floci's ordinary endpoint.** AWS gives the operation a dedicated
  search endpoint. The SDKs honor an endpoint override, so this is invisible to callers.
- **`VectorSearchRequestBytes` can differ a little from AWS.** The 1024 byte floor is the same, and so is
  the cost of a result with only strings, numbers, booleans and nulls. A result with a list, a map or a
  set came out 2 bytes higher than on AWS. AWS also adds a part that varies between searches, and Floci
  adds 4 bytes for each dimension instead, which is lower.

## Export to S3

Export table data to an S3 bucket as gzip-compressed lines of DynamoDB JSON (`DYNAMODB_JSON`, the default) or Amazon Ion text (`ION`). As on AWS, the table needs point-in-time recovery:

```bash
# Create a bucket to receive the export
aws s3 mb s3://my-exports --endpoint-url $AWS_ENDPOINT_URL

# Turn on point-in-time recovery
aws dynamodb update-continuous-backups --table-name Users \
  --point-in-time-recovery-specification PointInTimeRecoveryEnabled=true --endpoint-url $AWS_ENDPOINT_URL

# Start an export
EXPORT_ARN=$(aws dynamodb export-table-to-point-in-time \
  --table-arn arn:aws:dynamodb:us-east-1:000000000000:table/Users \
  --s3-bucket my-exports \
  --s3-prefix exports \
  --export-format DYNAMODB_JSON \
  --query ExportDescription.ExportArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Poll until COMPLETED
aws dynamodb describe-export \
  --export-arn $EXPORT_ARN \
  --query ExportDescription.ExportStatus \
  --endpoint-url $AWS_ENDPOINT_URL

# List exports for a table
aws dynamodb list-exports \
  --table-arn arn:aws:dynamodb:us-east-1:000000000000:table/Users \
  --endpoint-url $AWS_ENDPOINT_URL
```

The export writes `_started`, `manifest-summary.json`, `manifest-files.json` and an `.md5` file for each manifest to `s3://<bucket>/<prefix>/AWSDynamoDB/<exportId>/`, and the items to a `.json.gz` or `.ion.gz` file in its `data/` folder, the layout AWS uses. AWS writes one data file per partition. Floci writes one. An Ion line is `$ion_1_0 {Item:{...}}`, with sets annotated as `$dynamodb_SS`, `$dynamodb_NS` and `$dynamodb_BS`, and numbers as Ion decimals. As on AWS, every file is a multipart upload of one part, so its ETag ends in `-1`. As on AWS, an `S3Prefix` shorter than 3 characters or longer than 948 UTF-8 bytes is refused, and no slash is added after a prefix that ends with one. Floci does not evaluate bucket policies, so a bucket another account owns, or an `S3BucketOwner` that is not the bucket's owner, fails the export before anything is written, as AWS does without a policy grant.

The export holds the items as they were at `ExportTime`, or at the request time when `ExportTime` is not set. As on AWS, `ExportTime` must not be before `EarliestRestorableDateTime` or the table creation, and must not be in the future. A time after `LatestRestorableDateTime` is accepted. As on AWS, a repeated request with the same `ClientToken` returns the export it started instead of starting another, and a reused `ClientToken` with different parameters returns `ExportConflictException`. Unlike AWS, a token does not expire after 8 hours.

An incremental export writes the items that changed in a period:

```bash
aws dynamodb export-table-to-point-in-time \
  --table-arn arn:aws:dynamodb:us-east-1:000000000000:table/Users \
  --s3-bucket my-exports \
  --export-type INCREMENTAL_EXPORT \
  --incremental-export-specification ExportFromTime=2026-01-01T00:00:00Z,ExportToTime=2026-01-01T01:00:00Z,ExportViewType=NEW_AND_OLD_IMAGES \
  --endpoint-url $AWS_ENDPOINT_URL
```

The period starts at `ExportFromTime` and ends just before `ExportToTime`, or at the request time when `ExportToTime` is not set. Each line is a record with `Metadata.WriteTimestampMicros`, `Keys`, and the `OldImage` and `NewImage` of the item. `ExportViewType` `NEW_IMAGE` leaves out `OldImage`. An item that ends the period as it started it, such as one inserted and then deleted, gets no record. As on AWS, the images list attribute names and set members in sorted order, and the data files go to the shared `<prefix>/AWSDynamoDB/data/` folder. As on AWS, the period must be at least 15 minutes and at most 24 hours, must not start before the table creation or `EarliestRestorableDateTime`, and must not end in the future. Floci keeps the time of a write in milliseconds, so `WriteTimestampMicros` always ends in `000`.

## Import from S3

Create a new table and load it from newline-delimited DynamoDB JSON objects in S3. Each line is `{"Item": {...}}`, the format an export writes:

```bash
# Upload the data
printf '{"Item":{"userId":{"S":"u1"}}}\n{"Item":{"userId":{"S":"u2"}}}\n' > data.json
aws s3 cp data.json s3://my-exports/imports/data.json --endpoint-url $AWS_ENDPOINT_URL

# Start an import
IMPORT_ARN=$(aws dynamodb import-table \
  --s3-bucket-source S3Bucket=my-exports,S3KeyPrefix=imports/ \
  --input-format DYNAMODB_JSON \
  --input-compression-type NONE \
  --table-creation-parameters '{"TableName":"UsersCopy","AttributeDefinitions":[{"AttributeName":"userId","AttributeType":"S"}],"KeySchema":[{"AttributeName":"userId","KeyType":"HASH"}],"BillingMode":"PAY_PER_REQUEST"}' \
  --query ImportTableDescription.ImportArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

# Poll until COMPLETED
aws dynamodb describe-import \
  --import-arn $IMPORT_ARN \
  --query ImportTableDescription.ImportStatus \
  --endpoint-url $AWS_ENDPOINT_URL

# List imports
aws dynamodb list-imports --endpoint-url $AWS_ENDPOINT_URL
```

The import reads every object under the key prefix. Point it at the `data/` prefix of an export with `--input-compression-type GZIP` to load an export back. A bucket whose owner is not the request's `S3BucketOwner`, or the caller's account where it names none, fails the import with `S3AccessDenied`; under IAM enforcement the caller's policies and the bucket's decide the reads of another account's bucket. The table stays in `CREATING` until the import finishes, then becomes `ACTIVE`. `DeleteTable` and `UpdateTable` return `ResourceInUseException` while the table is `CREATING`. Item calls such as `GetItem`, `PutItem`, `Query` and `Scan` return `ResourceNotFoundException` until the table is `ACTIVE`, as on AWS. A line that is not valid DynamoDB JSON, is not valid UTF-8, or does not match the key schema is skipped and counted in `ErrorCount`. An object that cannot be read, for example a plain file under a `GZIP` import, an archived or SSE-C object, or one with a line longer than 2,097,152 bytes, is skipped and counted as one error. Keys ending in `/` are skipped. A missing bucket or an empty prefix ends the import as `FAILED` with a `FailureCode`. A reused `ClientToken` with different parameters returns `ImportConflictException`.

Deviations from AWS: only `InputFormat` `DYNAMODB_JSON` with `InputCompressionType` `NONE` or `GZIP` is accepted. `CSV`, `ION` and `ZSTD` are rejected with a `ValidationException`.

## Bulk put items from S3

Load newline-delimited DynamoDB JSON from S3 into an existing table. Each line is `{"Item": {...}}`, optionally with
`ConditionExpression`, `ExpressionAttributeNames` and `ExpressionAttributeValues`, and is written as `PutItem` would
write it:

```bash
printf '%s\n' \
  '{"Item":{"userId":{"S":"u1"}},"ConditionExpression":"attribute_not_exists(userId)"}' \
  '{"Item":{"userId":{"S":"u2"}}}' > data.json
aws s3 cp data.json s3://my-input/daily/data.json --endpoint-url $AWS_ENDPOINT_URL

BULK_ARN=$(aws dynamodb start-bulk-put-items \
  --table-name Users \
  --input-s3-configuration '{"S3Bucket":"my-input","S3KeyPrefix":"daily/","InputFormat":"DYNAMODB_JSON"}' \
  --output-s3-configuration '{"S3Bucket":"my-output","S3KeyPrefix":"bulk/","OutputType":["ERROR","CONDITION_CHECK_FAILURE"]}' \
  --query BulkOperationDescription.BulkOperationArn --output text \
  --endpoint-url $AWS_ENDPOINT_URL)

aws dynamodb describe-bulk-operation --bulk-operation-arn $BULK_ARN --endpoint-url $AWS_ENDPOINT_URL
```

The operation reads every object under the input prefix (keys ending in `/` are skipped) and ends `COMPLETED`, or
`COMPLETED_WITH_ERRORS` when `FailedItemCount` is above 0. A record that fails validation, such as a missing key
attribute or an item or condition `PutItem` would refuse, is counted in `FailedItemCount` and reported as `ERROR`; the
object's other records are still written. A line that is not a record (invalid JSON, content after the record, an
unknown top-level field, no `Item`, a value of the wrong JSON type, invalid Base64, malformed UTF-8, or a line longer
than Floci's bound of 2,097,152 bytes) stops its object, which the manifest marks `PARTIALLY_PROCESSED` with the records before that line as its processed range, and the next object is
read. An object S3 would not serve without extra headers (an archived object not yet restored, or one encrypted with a
customer-provided key, which this API has no member for), or one deleted after it was listed, is reported as `ERROR`
and marked `NOT_PROCESSED`. When an object that stopped or was marked `NOT_PROCESSED` has unread bytes, the operation
ends `FAILED` with `ValidationException` after the other objects are read. Each object is read from one snapshot, so
the manifest's `etag` is the generation whose records were written, and `ProcessedInputBytes` counts what was read of an object that stopped early.

A record whose condition is false is skipped without counting as a failure and is reported as `CONDITION_CHECK_FAILURE` with its `newImage` and the stored `oldImage`. Writes produce
stream records and reach Kinesis destinations; a skipped record produces none.

Output goes to `<prefix>/AWSDynamoDB/BulkOperation/<account>:<operation id>/manifest-files.json`, with one JSON line per
input object (`inputSourceArn`, `fileProcessingStatus`, `processedRanges` of record indexes, `etag`). Requested reports are
gzipped JSON Lines under `<account>:<operation id>-0/output/errors/` and `.../condition-check-failures/`, written only
when they hold a record.

A table takes one operation at a time (`ResourceInUseException`), and an account runs at most five per performance
tier in a Region (`LimitExceededException`). A `ClientToken` reused within 8 hours returns the same operation, or
`IdempotentParameterMismatchException` with other parameters. `CancelBulkOperation` answers `CANCELLING`; the
operation stops before its next record and ends `CANCELLED` with `FailureCode` `RequestCancelled`. Cancelling an
operation that already ended returns the status it ended in. A missing input bucket fails the operation with
`S3NoSuchBucket`, an empty prefix with `ValidationException`, and a table deleted (or deleted and created again under
the same name) with `DynamoDBResourceNotFoundException`. An input or output bucket whose owner is not its
`S3BucketOwner`, or the caller's account where it names none, fails it with `S3AccessDenied`. An emulator reset stops
running operations before it clears them.

Deviations from AWS: only `InputFormat` `DYNAMODB_JSON` with `InputCompressionType` `NONE` or `GZIP` is accepted;
`ION` and `ZSTD` are rejected with a `ValidationException`. `MaxWriteRequestUnits` and `PerformanceTier` are stored
and reported but do not change how fast Floci writes. `BulkOperationUsage` is not reported. The object count, object
size and total size quotas are not enforced, and global tables are not refused. A table's customer managed key that
KMS no longer uses ends the operation with `KmsAccessDeniedException` when it is checked again, as the start refuses it
with `AccessDenied`, and so does an input or output object's, where the guide's failure codes also list
`KmsDisabledException`, `KmsNotFoundException`, `KmsInvalidKeyUsageException` and `KmsInvalidStateException` for a key
DynamoDB cannot use. Reports are written once, when the operation ends, instead of while it runs.

## Replica auto scaling

`DescribeTableReplicaAutoScaling` and `UpdateTableReplicaAutoScaling` read and write
[Application Auto Scaling](applicationautoscaling.md), as AWS does: DynamoDB keeps no auto scaling
settings of its own. Each replica's settings are the scalable targets and target tracking policies on
`table/<name>` and `table/<name>/index/<index>` in that replica's region, so the
Application Auto Scaling APIs show what these operations set, and the reverse.

- **Replicas.** A global table lists its home region and every replica, in region name order. A table
  with no replicas is refused with `ResourceNotFoundException`, as if it did not exist.
- **Write capacity** is kept the same on every replica, so `ProvisionedWriteCapacityAutoScalingUpdate`
  and `GlobalSecondaryIndexUpdates` apply in every replica's region. **Read capacity** is set per
  replica, so `ReplicaUpdates` apply to the region they name, which must be a replica of the table.
- **Scalable targets.** An update registers the target. Application Auto Scaling uses the DynamoDB
  service linked role for it, as it does for every namespace that has one, whatever `AutoScalingRoleArn`
  says. `AutoScalingDisabled: true` alone suspends the target's dynamic scaling in and out, and changes
  nothing where no target exists. Every other update, one that resumes it included, needs `MinimumUnits`,
  `MaximumUnits` and `ScalingPolicyUpdate` together.
- **Policies.** `ScalingPolicyUpdate` puts a target tracking policy on the predefined metric
  `DynamoDBReadCapacityUtilization` or `DynamoDBWriteCapacityUtilization`, named
  `<metric>:<resource id>` when no `PolicyName` is given. The description lists the target tracking
  policies of each target.
  `TargetValue` must be between 10 and 90, which is what DynamoDB itself answered in us-east-1. The
  [developer guide](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/AutoScaling.html)
  gives 20 to 90 percent.
- **All or nothing.** Every change is checked before any is applied, so a refused request leaves
  every replica's settings as they were.

## On-demand backups

`CreateBackup` copies the items and settings of a table at the time of the call. The answer says `CREATING`, and the backup is `AVAILABLE` at once. A backup outlives its table. `ListBackups` returns backups in creation order and sets `LastEvaluatedBackupArn` only when more backups remain.

```bash
BACKUP_ARN=$(aws dynamodb create-backup --table-name Users --backup-name nightly \
  --query BackupDetails.BackupArn --output text --endpoint-url $AWS_ENDPOINT_URL)

aws dynamodb restore-table-from-backup --backup-arn $BACKUP_ARN \
  --target-table-name UsersRestored --endpoint-url $AWS_ENDPOINT_URL
```

`RestoreTableFromBackup` creates a new table with the keys, indexes, billing mode, throughput and encryption of the backup. As on AWS, the new table has no stream, TTL, point-in-time recovery, tags or deletion protection, and its table class is `STANDARD`. The overrides follow AWS. A GSI or LSI override must match a source index by key schema and projection, and a vector index override must match one by name. `BillingModeOverride` `PROVISIONED` needs throughput for the table and for every GSI that is kept. To restore a backup into another region, call `RestoreTableFromBackup` in that region with `SSESpecificationOverride`.

Deviations from AWS: a restore is done before the response is sent. The response still says `CREATING` with `RestoreInProgress: true`, as on AWS, but the table is `ACTIVE` right away. Set `FLOCI_SERVICES_DYNAMODB_TABLE_CREATING_MS` to keep it `CREATING` for a while. Until then, deleting the backup, restoring from it again or restoring to the same table is refused, as on AWS. `BackupSizeBytes` is always 0. Backups made by AWS Backup (`BackupType` `AWS_BACKUP`) are not emulated.

## Point-in-time recovery

While point-in-time recovery is enabled, Floci keeps item changes of the table up to `FLOCI_SERVICES_DYNAMODB_POINT_IN_TIME_HISTORY_MB` of history, 16 MiB by default. Once the history passes that cap, or a change leaves the recovery period, the oldest changes are dropped. `RestoreTableToPointInTime` creates a new table with the items as they were at `RestoreDateTime`, or at `LatestRestorableDateTime` with `UseLatestRestorableTime`. As on AWS, the new table takes the current settings of the source table, not the settings at that time. The overrides are the same as for `RestoreTableFromBackup`, and a source in another region needs `SSESpecificationOverride`.

```bash
aws dynamodb update-continuous-backups --table-name Users \
  --point-in-time-recovery-specification PointInTimeRecoveryEnabled=true --endpoint-url $AWS_ENDPOINT_URL

aws dynamodb restore-table-to-point-in-time --source-table-name Users \
  --target-table-name UsersAnHourAgo --restore-date-time $(($(date +%s) - 3600)) --endpoint-url $AWS_ENDPOINT_URL
```

`EarliestRestorableDateTime` is the time point-in-time recovery was enabled, or the start of the recovery period once that has passed. Once the size cap has dropped changes, it is at least the first whole second after the last dropped change, or the time of the oldest change kept while that second is still ahead of the current time. `LatestRestorableDateTime` trails the current time by `FLOCI_SERVICES_DYNAMODB_LATEST_RESTORABLE_LAG_SECONDS`, 5 minutes by default like AWS. As on AWS, a `RestoreDateTime` after it is still accepted up to the current time. Disabling point-in-time recovery drops the change history. The history survives a restart in the persistent storage modes. Floci packs it with gzip, in blocks of about 64 KB of item data, and drops a block as a whole. A version of Floci from before the packing ignores packed changes without an error, and its restores are then wrong: disable point-in-time recovery before going back to one, which deletes the history.

Deleting a table with point-in-time recovery enabled leaves a `SYSTEM` backup named `<table>$DeletedTableBackup`. It holds the table as it was at deletion, cannot be deleted, and expires after 35 days. `ListBackups` shows it with `BackupType` `SYSTEM` or `ALL`, and `RestoreTableFromBackup` restores it.

Deviations from AWS: enabling point-in-time recovery right after `CreateTable` is accepted at once. AWS sometimes refuses it for a few seconds with `ContinuousBackupsUnavailableException`. The time point-in-time recovery was enabled is rounded down to the second for `EarliestRestorableDateTime`, as on AWS. A restore or an export at that time on AWS leaves out the writes made earlier in that second, before point-in-time recovery was enabled. Floci keeps changes only from the moment it is enabled, so it includes those writes.

AWS keeps every change for the whole recovery period. Floci drops the oldest changes once a table's history passes `FLOCI_SERVICES_DYNAMODB_POINT_IN_TIME_HISTORY_MB`. A block counts with its packed size, or a tenth of its item data when that is more, and 1 KiB. A change that is not packed yet counts with the size of the replaced item and 1 KiB. So a table written to without pause can be restorable for only the last few seconds. The time at which the history is complete is then rounded up to the next whole second, not down, so that a restore or an export from `EarliestRestorableDateTime` misses no change. While that second is still ahead of the current time, as when the history holds less than a second, `EarliestRestorableDateTime` is the time of the oldest change kept, to the millisecond, and `LatestRestorableDateTime` is never earlier than it. Neither time is ever after the current time, so `UseLatestRestorableTime` and an export without `ExportTime` keep working, except that both can be refused within the millisecond after a restore or an export at the current time, if the changes written in that millisecond pass the cap on their own. If writes trim the history past the request time of an export without `ExportTime` before the export reads the table, the export holds the items as they are when it reads them, and reports that time as `ExportTime`. An incremental export needs a period of at least 15 minutes between `EarliestRestorableDateTime` and the current time, so a table whose history the cap keeps shorter than 15 minutes cannot be exported incrementally. On AWS that is the case only in the first 15 minutes after point-in-time recovery is enabled. A restore or an export in progress keeps the changes written meanwhile, so the history can pass the cap until it ends.


## Contributor Insights

`UpdateContributorInsights` turns CloudWatch Contributor Insights on or off for a table or one of its global secondary indexes. `ContributorInsightsMode` is `ACCESSED_AND_THROTTLED_KEYS` (the default) or `THROTTLED_KEYS`. The setting is kept with the table, so it is gone when the table or the index is deleted, and a restored table starts without it.

```bash
aws dynamodb update-contributor-insights --table-name Users \
  --contributor-insights-action ENABLE --endpoint-url $AWS_ENDPOINT_URL

aws dynamodb describe-contributor-insights --table-name Users --endpoint-url $AWS_ENDPOINT_URL
```

`DescribeContributorInsights` lists the rule names AWS would create, in the form `DynamoDBContributorInsights-<kind>-<resource>-<creation time in ms>`, where the resource is the table name, or `<table>-<index>` for an index. The kinds are `PKC` and `PKT`, plus `SKC` and `SKT` when the table or index has a sort key. `THROTTLED_KEYS` mode has only the throttled-key rules (`PKT`, `SKT`). A table or index that never had Contributor Insights enabled reads `DISABLED`. `ListContributorInsights` returns the enabled tables and indexes, at most 100 per page.

Deviations from AWS: `UpdateContributorInsights` answers `ENABLING` or `DISABLING` as on AWS, but the change applies at once, so the next `DescribeContributorInsights` reads `ENABLED` or `DISABLED`. The status is never `FAILED`.

CloudWatch's [`GetInsightRuleReport`](cloudwatch.md#contributor-insights) shows the most accessed partition keys under the name of the `PKC` rule, in ConsumedThroughputUnits: 3 for a write unit, 1 for a read unit. Not counted are `Scan`, PartiQL, items that TTL deletes, records of `ImportTable` and `StartBulkPutItems`, and writes that do not arrive as a DynamoDB request: the `dynamoDBv2` action of an IoT rule and the Step Functions tasks `dynamodb:putItem`, `dynamodb:updateItem` and `dynamodb:deleteItem`. A failed condition of `PutItem`, `UpdateItem` or `DeleteItem` counts the size of the existing item, as on AWS. `TransactWriteItems` splits the write units of each table evenly over its members there, rounded down to whole units, as AWS does, and global secondary index entries count for their own keys. A transaction that a failed condition cancels counts only for the keys of the table, split the same way: a `Put` with the larger of the existing and the new item, the other members with the existing item. A transaction cancelled for another reason does not count, although the DynamoDB guide names the failed condition only as an example. Another failed request does not count either, where AWS counted an invalid `UpdateItem`.

Under the name of the `PKT` rule the same report shows the most throttled partition keys. It needs a [limit for hot partition keys](#throttling-of-hot-partition-keys), because without one Floci throttles nothing. AWS calls this number `ThrottleCount`, "the count of `ProvisionedThroughputExceededException`, `ThrottlingException`, and `RequestLimitExceeded` errors". The [DynamoDB Developer Guide](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/contributorinsights_HowItWorks.html) does not say how batches and transactions count. About a hot index key it says only that such write throttling "is not measured". Those rows show what AWS counted on 2027-01-01:

| Refused | Counts |
|---|---|
| `PutItem`, `UpdateItem`, `DeleteItem`, `GetItem`, `Query` | 1 for the key, whatever the request costs |
| `BatchWriteItem`, `BatchGetItem` | 1 for the key of each item that is not written or read |
| `TransactWriteItems`, `TransactGetItems` | 1 for the key of each item, also of those on other keys |
| A transaction that another item cancels, for example with a false condition | Nothing |
| A write, because the key of a global secondary index is hot | 1 for its key in the table. The index does not show its hot key |
| A `Query` of a global secondary index | 1 for the key of the index |

Not counted are PartiQL statements ("DynamoDB CloudWatch Contributor Insights does not support PartiQL requests") and writes that do not arrive as a DynamoDB request, as for `PKC`. The rules for sort keys (`SKC`, `SKT`) have no data.

## Kinesis change data capture (CDC)

When a table has an **ACTIVE** Kinesis streaming destination (see
`EnableKinesisStreamingDestination`), every item change, `INSERT`, `MODIFY`, and `REMOVE`,
including TTL expirations, is forwarded to the destination stream as a Kinesis record in the
AWS CDC envelope (`eventName`, `dynamodb.Keys`, `NewImage`/`OldImage`, `ApproximateCreationDateTime`).

`ApproximateCreationDateTime` follows the destination's
`EnableKinesisStreamingConfiguration.ApproximateCreationDateTimePrecision`: epoch milliseconds for
`MILLISECOND` (the default) and epoch microseconds for `MICROSECOND`. The precision is stamped on each
record as `dynamodb.ApproximateCreationDateTimePrecision`, and reported by
`DescribeKinesisStreamingDestination` as well as in the `EnableKinesisStreamingConfiguration` member of
the `EnableKinesisStreamingDestination` and `DisableKinesisStreamingDestination` responses.

On the native backend, `UpdateKinesisStreamingDestination` changes an active destination's precision without stopping
forwarding. Its response carries `UpdateKinesisStreamingConfiguration`, and subsequent item changes
use the updated precision. A request without a precision is refused.
The update accepts a table name or table ARN, persists across restarts, and rejects missing tables,
missing destinations, inactive destinations, precision values other than `MILLISECOND` or
`MICROSECOND`, and the precision the destination already has.

A table streams to one Kinesis stream at a time. `EnableKinesisStreamingDestination` is refused while
any destination of the table is active. Disable that destination first.

Enabling a Kinesis streaming destination does not change the table's DynamoDB Streams setting.
Kinesis forwarding works whether or not `StreamSpecification.StreamEnabled` is set.

Both calls take effect at once, so `EnableKinesisStreamingDestination` answers `ACTIVE` and
`DisableKinesisStreamingDestination` answers `DISABLED`. AWS reports the transitional `ENABLING` and
`DISABLING` first, because it enables and disables the destination in the background.
Updates also apply at once and answer `ACTIVE`; AWS can report `UPDATING` while applying a change.

### Delivery contract

Forwarding is **bounded best-effort with in-process retry**. A write is never blocked or failed by
the destination stream: the change event is enqueued and delivered on a background drain, so a slow or
unavailable Kinesis stream cannot stall a `PutItem`/`UpdateItem`/`DeleteItem` or the TTL sweep.

The drain gives these guarantees per destination:

- **Retries** transient/unknown send failures with capped exponential backoff (250 ms doubling to an
  8 s cap, up to 10 attempts) rather than dropping the record on the first exception.
- **Preserves FIFO** across retries: the head record is not skipped past (stronger than AWS, which may
  reorder or duplicate).
- **Drops a poison record** immediately on a deterministic terminal failure
  (`ValidationException`/`InvalidArgumentException`) so it cannot wedge the queue behind it.
- **Gives up an episode** after the retry budget is exhausted, dropping the buffered records and marking
  the destination `GAVE_UP`; a later change event starts a fresh episode and self-heals once the stream
  recovers.
- **Bounds memory** at 1000 buffered records per destination, evicting the oldest on overflow.

Disabling a destination or deleting the table discards that destination's buffered records and stops all
future sends for it; a send already in flight at that instant may still complete (teardown cannot recall
an in-flight request, an inherent and harmless race). Buffered records are held **in memory only**: they
are not durable and are lost on restart (this is an emulator, not an at-least-once pipeline). Records that are permanently dropped (terminal, give-up,
or overflow) are counted and logged, and per-destination delivery health (forwarded/retried/dropped
counts, queue depth, last error, and current health) is tracked for inspection.
```

### Single-statement PartiQL IAM actions

With IAM enforcement enabled, `ExecuteStatement` checks `dynamodb:PartiQLSelect`,
`dynamodb:PartiQLInsert`, `dynamodb:PartiQLUpdate` or `dynamodb:PartiQLDelete` according to the
statement's operation. A policy can grant that action on the specific table ARN; a wildcard
resource or a `dynamodb:ExecuteStatement` permission is not required. This mapping covers the
single-statement API; batch and transaction authorization are separate paths.
