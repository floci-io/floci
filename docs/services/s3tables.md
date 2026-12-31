# S3 Tables

**Protocol:** REST JSON
**Signing service:** `s3tables`
**Endpoint:** `http://localhost:4566`

Floci emulates the S3 Tables control plane for local development, Terraform
convergence, and SDK integration tests. It is a separate AWS service from S3:
S3 Tables requests are signed as `s3tables` and use REST JSON routes such as
`/buckets` and `/tables/{tableBucketARN}/{namespace}`.

## Scope

Floci stores table buckets, namespaces, tables, policies, maintenance and metrics
configurations, and metadata locations. Each table has its own warehouse bucket,
named like the ones AWS creates (`<id>--table-s3`), which
`GetTable` and `GetTableMetadataLocation` report as `warehouseLocation`. An
Iceberg client such as Spark's `S3TablesCatalog` writes the table's data and
metadata files there through Floci's S3 and commits each new metadata file
with `UpdateTableMetadataLocation`. A `CreateTable` that gives
`metadata.iceberg.schema` writes the table's first metadata file
(`metadata/00000-<uuid>.metadata.json`) in its warehouse, as AWS does: the format version the
`format-version` property names (2 when not given, or 3), the fields numbered from 1 in order
whatever ids they give, unpartitioned, unsorted, and the other `properties` kept, with
`write.parquet.compression-codec` set to `zstd` unless one is given. As on AWS, `BadRequestException`
(400) "The specified metadata is not valid" answers properties without a schema, a field without a
name or a type, a name given twice, ids given for only some fields or given twice, a type that is not
an Iceberg primitive of the table's format version (`timestamp_ns`, `timestamptz_ns`, `variant`,
`unknown`, `geometry` and `geography` need format version 3), a decimal precision above 38 or below
its scale, a `fixed` length of 0, and a required `unknown` field.
`format-version` 1 is checked the same way, but Floci writes no file for it, where AWS writes a
format version 1 table. The
`schemaV2`, `partitionSpec` and `writeOrder` members do not shape that file yet, and a table created
without a schema, with only a `schemaV2`, or in format version 1 has no metadata location until a
client commits one. Deleting the table deletes its warehouse
and everything in it, every object version included. A warehouse bucket is the
table's storage, not a general purpose bucket, so `ListBuckets` leaves it out. Floci does not run an Iceberg engine itself: compaction,
snapshot expiry, replication, data encryption, and publishing metrics to CloudWatch are outside
this implementation.

A table's ARN ends in an id Floci mints when it creates the table
(`arn:aws:s3tables:<region>:<account>:bucket/<bucket>/table/<id>`), as AWS's
do, so two tables of one name in different namespaces have their own ARNs, and
a rename keeps it. `GetTable` takes either `tableArn` or the table bucket's
ARN, namespace and name. A table created by an earlier Floci keeps the ARN it
was stored with, which ends in its name.

Table buckets and namespaces get an id too, which `GetTableBucket`,
`GetNamespace`, `GetTable` and the list operations return as `tableBucketId`
and `namespaceId`. A bucket or namespace created by an earlier Floci gets one
derived from its bucket's ARN and its name, so it reads the same id every time,
after a restart too.

## Supported operations

| Area | Operations |
|---|---|
| Table buckets | CreateTableBucket, GetTableBucket, ListTableBuckets, DeleteTableBucket |
| Bucket encryption | PutTableBucketEncryption, GetTableBucketEncryption, DeleteTableBucketEncryption |
| Bucket policy | PutTableBucketPolicy, GetTableBucketPolicy, DeleteTableBucketPolicy |
| Bucket storage class | GetTableBucketStorageClass |
| Bucket maintenance | PutTableBucketMaintenanceConfiguration, GetTableBucketMaintenanceConfiguration |
| Bucket metrics configuration | PutTableBucketMetricsConfiguration, GetTableBucketMetricsConfiguration, DeleteTableBucketMetricsConfiguration |
| Namespaces | CreateNamespace, GetNamespace, ListNamespaces, DeleteNamespace |
| Tables | CreateTable, GetTable, ListTables, DeleteTable, RenameTable |
| Metadata location | GetTableMetadataLocation, UpdateTableMetadataLocation |
| Table encryption | GetTableEncryption |
| Table policy | PutTablePolicy, GetTablePolicy, DeleteTablePolicy |
| Table maintenance | PutTableMaintenanceConfiguration, GetTableMaintenanceConfiguration |
| Tags | TagResource, UntagResource, ListTagsForResource |

The tag operations take a table bucket's ARN or a table's ARN. They read and
change the same tags `CreateTableBucket` and `CreateTable` store, which IAM
also reads for `aws:ResourceTag/<key>` conditions. A table keeps its tags
through a rename, and tagging leaves its `versionToken` as it is. A resource
holds at most 50 tags, and keys beginning with `aws:` are refused, on create as
on `TagResource`.

Tables must use `ICEBERG` format. `UpdateTableMetadataLocation` implements
optimistic concurrency: supply the table's current `versionToken`; a stale
token returns `ConflictException`.

`ListTables` pages the way S3 Tables does: `maxTables` bounds how many tables the
response carries, and a list that did not fit answers with a `continuationToken` that
resumes after the last table of the page. A page carries no token once the list is
exhausted, and an absent `maxTables` bounds nothing either: the whole listing comes back
in one response. A `maxTables` outside 1 to 1000, a `maxTables` that is not a number, and a
token the operation did not issue all answer `BadRequestException` (400); a token is bound
to the region, bucket, namespace and prefix of the listing that produced it, so resuming
under another filter is refused rather than silently reinterpreted. Tables are
listed in name order, and a bucket-wide listing that holds one name in two namespaces keeps them
apart on the resume, so a page boundary costs neither table. `ListTableBuckets` and
`ListNamespaces` use `maxBuckets` and `maxNamespaces` respectively with the same 1 to 1000
range, in name order, and return `continuationToken` only when more results remain. Without
an explicit page size they retain the unbounded listing. Their tokens are scoped to the
operation, account, region and prefix, and for namespaces to the table bucket as well.

`GetTableBucketEncryption` returns the encryption configuration stored by
`CreateTableBucket`, including a configured KMS key ARN. Buckets created
without an explicit configuration, including those loaded from older
snapshots, report `AES256`. This is configuration readback; Floci does not
encrypt table data or perform KMS cryptographic operations.
`PutTableBucketEncryption` replaces the bucket's configuration, and
`DeleteTableBucketEncryption` removes it so the bucket reports `AES256` again.
`PutTableBucketEncryption` accepts `AES256` or `aws:kms`, and `aws:kms` needs a
`kmsKeyArn`; anything else returns `BadRequestException`.
Either change applies to tables created afterwards: a table that already exists
keeps the encryption it was created with.

`GetTableEncryption` returns the encryption configuration supplied to
`CreateTable`. A table created without one reports its table bucket's
configuration, as AWS applies the bucket's default encryption to new tables.
A missing table or namespace returns `NotFoundException`.

`PutTableBucketMetricsConfiguration` enables metrics configuration on a table
bucket. `GetTableBucketMetricsConfiguration` returns its ARN and the fixed ID
`EntireBucket`. A new bucket starts with metrics disabled. After
`DeleteTableBucketMetricsConfiguration`, reads return `NotFoundException` until
you enable the configuration again. Snapshots store the setting only for enabled
buckets. Before downgrading Floci, delete active metrics configurations and
stop Floci cleanly so the file-backed stores flush the updated records.

## Iceberg REST endpoint

Floci serves Amazon S3 Tables' [Iceberg REST endpoint](https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-open-source.html) at `/iceberg` on the Floci endpoint (`https://s3tables.<region>.amazonaws.com/iceberg` on AWS), signed for the `s3tables` service. A request to `/iceberg` signed for `glue` reaches [AWS Glue's endpoint](glue.md#iceberg-rest-endpoint) instead. The warehouse is a table bucket's ARN, and `GetConfig` answers the path prefix `{prefix}` as that ARN URL-encoded.

```python
spark = (SparkSession.builder
    .config("spark.sql.catalog.s3tables", "org.apache.iceberg.spark.SparkCatalog")
    .config("spark.sql.catalog.s3tables.type", "rest")
    .config("spark.sql.catalog.s3tables.uri", "http://localhost:4566/iceberg")
    .config("spark.sql.catalog.s3tables.warehouse", "arn:aws:s3tables:us-east-1:000000000000:bucket/local-warehouse")
    .config("spark.sql.catalog.s3tables.rest.sigv4-enabled", "true")
    .config("spark.sql.catalog.s3tables.rest.signing-name", "s3tables")
    .config("spark.sql.catalog.s3tables.rest.signing-region", "us-east-1")
    .getOrCreate())
```

The operations served are `GetConfig`, `ListNamespaces`, `CreateNamespace`, `LoadNamespaceMetadata`, `NamespaceExists`, `DeleteNamespace`, `ListTables`, `CreateTable`, `LoadTable`, `TableExists`, `UpdateTable`, `DeleteTable` and `RenameTable`, and `GetConfig` lists their routes in `endpoints`. They act on the bucket's own namespaces and tables, in the caller's account and the Region the request is signed for, as S3 Tables' API reads a table bucket ARN: a table created here is an S3 Tables table at its warehouse location, and each commit writes the next metadata file there and moves the table's metadata location with its version token, a stale token answering `CommitFailedException` (409). The commit path is the one AWS Glue's endpoint uses for a federated table bucket. A bucket the caller does not hold there, one whose ARN names another Region or account included, answers `NoSuchWarehouseException` (404), and a table that does not exist answers `no_such_table` (404), the error type S3 Tables uses where AWS Glue's endpoint answers `NoSuchTableException`. A table with no metadata location yet, as a `CreateTable` without a schema leaves it, is listed, and loading it answers `invalid_metadata_location` (400), as on AWS. `RenameTable` moves the table its `source` names to its `destination`, in the same namespace or another of the bucket's, as S3 Tables' `RenameTable` does, keeping its warehouse and metadata location. A `source` that does not exist answers `no_such_table` (404), a `destination` namespace that does not exist `NoSuchNamespaceException` (404), and a `destination` table that exists `AlreadyExistsException` (409).

`CreateTable` requires `stage-create`, as S3 Tables does: a request without it answers `required_field_is_null` (400). Floci refuses with `BadRequestException` (400) what an S3 Tables table cannot be: a namespace of more than one level, a namespace property other than the `owner` Spark adds to every `CREATE NAMESPACE` (which is let go), a create that names a location, a staged create (`stage-create`), a commit that would create a table S3 Tables does not hold (`assert-create`, the second half of a staged create), a commit that moves a table out of its warehouse, and a `DeleteTable` without `purgeRequested=true`, since dropping a table deletes its warehouse, data and all, as S3 Tables' `DeleteTable` does.

Under IAM enforcement, each route is checked as the first S3 Tables action the S3 User Guide lists for its operation, on the table bucket its `{prefix}` (or `GetConfig`'s `warehouse`) names, or on the table its path names (for `RenameTable`, its body's `source`), and each of its requests needs the actions the guide lists after it too: `LoadTable` also needs `s3tables:GetTableData`, and `CreateTable` and `UpdateTable` `s3tables:PutTableData`, `CreateTable`'s on the table it creates. The `s3tables:namespace` and `s3tables:tableName` condition keys take the namespace and the table from the path (for `RenameTable`, from its body's `source`), never from a query parameter the caller adds. A request IAM refuses returns HTTP 403 in the Iceberg REST error model. Floci uses the type `AccessDeniedException` and omits the AWS-specific error header. AWS uses the type `forbidden` and sends an `x-amzn-ErrorType` header with an `IrcForbiddenResponse` value.

Not yet: other accounts' table buckets are not served.

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

bucket_arn=$(aws s3tables create-table-bucket --name local-warehouse --query arn --output text)
aws s3tables create-namespace --table-bucket-arn "$bucket_arn" --namespace analytics
aws s3tables create-table \
  --table-bucket-arn "$bucket_arn" \
  --namespace analytics \
  --name events \
  --format ICEBERG
```

`GetTableBucketStorageClass` returns the storage-class configuration supplied to
`CreateTableBucket`. An omitted configuration, including in older snapshots,
reports `STANDARD`; an explicit `INTELLIGENT_TIERING` setting is preserved.
This is bucket configuration readback only. Storage-class updates, per-table
storage-class reads and inheritance, and physical tier transitions are not
implemented.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_S3TABLES_ENABLED` | `true` | Enables the S3 Tables REST JSON service. |
| `FLOCI_STORAGE_SERVICES_S3TABLES_MODE` | Global storage mode | Optional per-service storage-mode override. |
| `FLOCI_STORAGE_SERVICES_S3TABLES_FLUSH_INTERVAL_MS` | `5000` | Persistence flush interval for hybrid storage. |
