# S3 Vectors

**Protocol:** REST JSON
**Endpoint:** `POST /{OperationName}` (e.g. `POST /CreateVectorBucket`); tagging uses `GET`, `POST`, and `DELETE /tags/{resourceArn}`

Floci emulates the S3 Vectors API: vector buckets, vector indexes, and vector
storage with similarity, full-text and hybrid queries. All operations use the AWS REST JSON wire
shape, so the AWS SDK and CLI `s3vectors` clients work without modification.

## Supported Operations

| Category | Operations |
|---|---|
| **Vector buckets** | CreateVectorBucket, GetVectorBucket, ListVectorBuckets, DeleteVectorBucket, PutVectorBucketPolicy, GetVectorBucketPolicy, DeleteVectorBucketPolicy, PutVectorBucketDefaultIndexMode, PutVectorBucketLogging, GetVectorBucketLogging |
| **Indexes** | CreateIndex, GetIndex, ListIndexes, DeleteIndex, UpdateIndexMode, UpdateMetadataConfiguration |
| **Vectors** | PutVectors, GetVectors, ListVectors, DeleteVectors, QueryVectors |
| **Tags** | TagResource, UntagResource, ListTagsForResource |

## Example

```bash
aws s3vectors create-vector-bucket --vector-bucket-name my-vectors \
  --endpoint-url http://localhost:4566

aws s3vectors create-index --vector-bucket-name my-vectors \
  --index-name embeddings --dimension 4 --distance-metric cosine \
  --data-type float32 \
  --endpoint-url http://localhost:4566

aws s3vectors put-vectors --vector-bucket-name my-vectors --index-name embeddings \
  --vectors '[{"key":"a","data":{"float32":[0.1,0.2,0.3,0.4]}}]' \
  --endpoint-url http://localhost:4566

aws s3vectors query-vectors --vector-bucket-name my-vectors --index-name embeddings \
  --query-vector '{"float32":[0.1,0.2,0.3,0.4]}' --top-k 1 \
  --endpoint-url http://localhost:4566
```

## Metadata filters

`QueryVectors` supports metadata filters with `$eq`, `$ne`, `$gt`, `$gte`,
`$lt`, `$lte`, `$startsWith`, `$in`, `$nin`, and `$exists` field predicates. `$and` and `$or`
recursively combine filters, while multiple clauses in the same object are
implicitly combined with AND. A scalar field value is shorthand for `$eq`.

```bash
aws s3vectors query-vectors --vector-bucket-name my-vectors --index-name embeddings \
  --query-vector '{"float32":[0.1,0.2,0.3,0.4]}' --top-k 5 \
  --filter '{"$and":[{"tenant":"tenant-a"},{"year":{"$gte":2024}}]}' \
  --endpoint-url http://localhost:4566
```

Filters are evaluated before similarity ranking and `topK` truncation, so a
nearer vector that does not match the filter cannot consume a result slot.

A query answers up to 10,000 results, 100 a page. When there are more, the response has a `nextToken`,
which goes on only with the same query on the same index.

## Full-text and hybrid search

A metadata key of an `ENHANCED` index becomes full-text searchable through `textSearchConfigurations`, in
the `metadataConfiguration` of `CreateIndex` or later through `UpdateMetadataConfiguration`, which also
removes one. An index can have up to 10. The key can be filterable or not.

```bash
aws s3vectors update-metadata-configuration --vector-bucket-name my-vectors --index-name embeddings \
  --add '{"textSearchConfigurations":[{"metadataKey":"body","language":"en"}]}' \
  --endpoint-url http://localhost:4566

aws s3vectors query-vectors --vector-bucket-name my-vectors --index-name embeddings --top-k 5 \
  --query-vector '{"float32":[0.1,0.2,0.3,0.4]}' \
  --query-texts '[{"metadataKey":"body","text":"error code E1234"}]' --return-scores \
  --endpoint-url http://localhost:4566
```

`queryTexts` alone ranks by BM25, the scores of the keys searched added up. With `queryVector` too, the
best `topK` by text and the best `topK` by distance are combined with Reciprocal Rank Fusion. AWS names both
algorithms but not their parameters or its analyzers' word lists, so scores can differ from AWS's. Floci's
choices:

- BM25 as Apache Lucene computes it, with `k1` 1.2 and `b` 0.75, over every vector of the index: a filter
  does not change a score. The fusion constant is 60. Results with the same score are ordered by key.
- The standard analyzer splits text at Unicode word boundaries and lowercases it.
- The English, French, Spanish, Portuguese, Italian, German and Dutch analyzers also remove the stopwords and
  apply the stemming algorithm the [Snowball project](https://snowballstem.org) publishes for the language. Both
  are in `src/main/resources/text/snowball`, copied by `tools/aws/fetch_snowball_stemmers.py`.
- The Chinese, Japanese and Korean analyzers take each two neighboring characters as a term.

A new configuration is `ACTIVE` at once, as there is nothing to build: AWS keeps it `BUILDING` for minutes to
hours. Floci refuses to change an index with text search configurations back to `CLASSIC`, where AWS
does not support them.

## Index modes

An index is `CLASSIC` or `ENHANCED`. A bucket created on or after September 30, 2026 (UTC) and its
indexes are always `ENHANCED`. An older bucket starts with `CLASSIC` as the default of its new
indexes, and `PutVectorBucketDefaultIndexMode` and `UpdateIndexMode` change the default and an
index's own mode.

- `$startsWith` needs an `ENHANCED` index, or `queryMode` `ENHANCED` on the query.
- A filter of an `ENHANCED` query can have up to 100 constraints.
- A vector's metadata can have up to 40 KB on a `CLASSIC` index and 100 KB on an `ENHANCED` one. Its
  filterable part can have up to 2 KB and 40 KB, where each string can have up to 2 KB. AWS does not
  say how it measures metadata; Floci counts its JSON text in UTF-8.
- An `ENHANCED` index that took more than 2 KB of filterable metadata for a vector can't go back to
  `CLASSIC`.

Floci filters before it ranks in either mode, so a filtered query of a `CLASSIC` index never misses a
match as it can on AWS.

## Server access logs

A vector bucket whose `PutVectorBucketLogging` configuration enables logging has the requests made to it and
its indexes delivered to a general purpose bucket, every
`FLOCI_SERVICES_S3VECTORS_SERVER_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS` (60 by default) and when Floci shuts
down. S3 Vectors delivers most of them within a few hours. An empty `vectorBucketLoggingStatus` turns logging
off.

```bash
aws s3api create-bucket --bucket my-logs --endpoint-url http://localhost:4566

aws s3vectors put-vector-bucket-logging --vector-bucket-name my-vectors \
  --vector-bucket-logging-status '{"loggingEnabled":{"targetBucket":"my-logs","targetPrefix":"logs/",
    "targetObjectKeyFormat":{"partitionedPrefix":{"partitionDateSource":"EventTime"}}}}' \
  --endpoint-url http://localhost:4566
```

The target bucket must be in the vector bucket's account and Region, without SSE-KMS or DSSE-KMS default
encryption and without Object Lock, and the prefix has at most 800 bytes; anything else is a
`ValidationException`, whose wording is Floci's. Records are dropped while the target bucket is missing, stops
meeting those requirements, or has Requester Pays enabled.

Each line holds the 28 fields of the
[S3 Vectors server access log format](https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-server-logs.html),
and the log objects are keyed
`[TargetPrefix][AccountId]/[Region]/[VectorBucket]/YYYY/MM/DD/YYYY-MM-DD-hh-mm-ss-[UniqueString]`. By
`EventTime` each object holds one day's requests and its time is that day's midnight; by `DeliveryTime` it is
the time of delivery. As in S3 Vectors, a request that creates, lists or deletes vector buckets is not logged,
nor is one that fails authentication or input validation, while one IAM denies is. The cipher suite and source
Region fields are always `-`.

With [IAM enforcement](iam.md) on, the caller of `PutVectorBucketLogging` also needs `s3:ListBucket`,
`s3:GetBucketLocation`, `s3:GetEncryptionConfiguration` and `s3:GetBucketObjectLockConfiguration` on the target
bucket, and the logs are written only when the target bucket's policy grants `s3:PutObject` to
`logging.s3.amazonaws.com`. Both come from the S3 User Guide
(`tools/aws/sources/s3vectors-server-logs.json`, copied by `tools/aws/fetch_s3vectors_server_logs.py`).

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_S3VECTORS_SERVER_ACCESS_LOGS_ENABLED` | `true` | Deliver server access logs for the vector buckets whose logging configuration enables them |
| `FLOCI_SERVICES_S3VECTORS_SERVER_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS` | `60` | How often pending server access log records are delivered |

## Resource configuration

Vector buckets and indexes retain their creation times, encryption settings, and
creation-time tags. Get and list responses include creation times. `GetIndex`
returns encryption settings and includes metadata configuration only when
non-filterable or full-text searchable keys are configured. Indexes inherit their bucket's encryption
settings unless overridden. These fields use the existing S3 Vectors storage backend.

On first read, older stored resources with missing encryption settings receive the
bucket default, or `AES256` when the bucket has no setting. Missing creation times
are set to the migration time and saved through the configured storage backend;
the original creation time is unavailable. Later reads and restarts retain that value.

Bucket and index names follow the same rules, as S3 Vectors applies them: 3 to 63
characters, labels of lowercase letters, numbers and hyphens that begin and end with a
letter or number, joined by single dots, not an IPv4 address, and without the prefix
`sthree-` or the suffixes `-s3alias` and `--x-s3`. `CreateVectorBucket` and
`CreateIndex` refuse any other name with a `ValidationException`, CloudFormation with a
`ValidationError`.

Index dimensions must be between 1 and 4096. Metadata configuration accepts up to
10 unique non-filterable keys, each a non-blank string of 1 to 63 characters.
Queries reject filters on these keys, including filters nested in logical expressions.

Writes to the same bucket are serialized across policies, tags, indexes, vectors, and
bucket deletion so concurrent changes do not overwrite each other or restore deleted data.

Bucket policies can be attached, retrieved, and deleted by either `vectorBucketName` or
`vectorBucketArn`. `PutVectorBucketPolicy` validates that the policy is a JSON object and
stores it with the bucket; `GetVectorBucketPolicy` returns `NotFoundException` when no
policy is attached. Bucket policies are stored and returned, but Floci does not evaluate
or enforce them on requests.

A bucket ARN or an index ARN must be of the request's partition, Region and account, as S3
Vectors requires: one of another partition or Region is refused with a `ValidationException`
("Unexpected value for ARN partition component" or "Unexpected value for ARN region
component"), and one of another account with an `AccessDeniedException`.

Encryption settings are stored and returned; Floci does not perform KMS encryption.
`CreateVectorBucket` and `CreateIndex` check `encryptionConfiguration` before anything else, against the
constraints in `src/main/resources/aws/s3vectors-request-shapes.json` (generated from botocore's S3 Vectors model
by `tools/aws/regen_s3vectors_shapes.py`): `sseType` is `AES256` or `aws:kms`, and `kmsKeyArn` is the ARN of a
KMS key, so a key ID, an alias name or an alias ARN is refused. A violation is a `ValidationException` worded as
S3 Vectors words a name of the wrong length, "1 validation error detected. Value at
'/encryptionConfiguration/kmsKeyArn' failed to satisfy constraint: Member must satisfy regular expression
pattern: ...", with a `fieldList` of the member's `path` and `message`. A `kmsKeyArn` then goes only with
`sseType` `aws:kms`, which the API reference allows it "if and only if", and a vector bucket's `aws:kms` needs
one, the CloudFormation reference requiring a bucket's key "if and only if SseType is set to aws:kms"; an index's
`aws:kms` without a key is kept, as no reference requires one there. Those two are refused with a
`ValidationException` whose wording is Floci's, the references giving none. The CloudFormation `AWS::S3Vectors`
resources apply the same rules.
`TagResource`, `UntagResource`, and `ListTagsForResource` work with vector bucket
and index ARNs. Tagging merges keys and replaces the values of existing keys;
untagging removes only the requested keys. Each resource can have up to 50 tags,
including tags supplied during creation. Invalid tags or updates that exceed that limit
leave its tags unchanged. A legacy resource above the limit can still be listed and
untagged until it is within the limit. Tag operations apply the ARN scope checks above
and reject malformed JSON, including trailing content, before changing tags.
Tag changes use the configured storage backend and survive restarts in persistent storage modes.

## CloudFormation

`AWS::S3Vectors::VectorBucket` and `AWS::S3Vectors::Index` create real S3 Vectors
resources. Both return their ARN from `Ref` and expose `CreationTime` through
`Fn::GetAtt`. The ARN attributes are `VectorBucketArn` and `IndexArn`, respectively.
An index accepts either `VectorBucketName` or `VectorBucketArn`.

```yaml
Resources:
  Vectors:
    Type: AWS::S3Vectors::VectorBucket
    Properties:
      EncryptionConfiguration:
        SseType: AES256
  Embeddings:
    Type: AWS::S3Vectors::Index
    Properties:
      VectorBucketArn: !Ref Vectors
      DataType: float32
      Dimension: 3
      DistanceMetric: cosine
      MetadataConfiguration:
        NonFilterableMetadataKeys: [text]
        TextSearchConfigurations:
          - MetadataKey: text
            Language: en
```

Omitted names are generated in lowercase. Tag changes preserve resource identity
and vector data, including removing tags dropped from the template. A vector bucket's
`LoggingConfiguration` and an index's `TextSearchConfigurations` are applied, changed and
removed in place too. Other property
changes replace the resource; a custom-named resource needs a different name when
replacement would otherwise reuse its existing identity. Replacement cleanup and
rollback use the normal CloudFormation lifecycle and honor `UpdateReplacePolicy`.
Stack deletion removes indexes before their bucket. A bucket containing indexes
outside the stack causes deletion to fail.
