# Resource Groups Tagging API

**Protocol:** JSON 1.1
**Header:** `X-Amz-Target: ResourceGroupsTaggingAPI_20170126.<Action>`
**Endpoint prefix:** `tagging`

Floci emulates the AWS Resource Groups Tagging API for local tests that need
centralized tag discovery across AWS-shaped ARNs. `GetResources`, `GetTagKeys`
and `GetTagValues` list both the tags written through this API and the tags
each resource's own service holds, so a queue created with `CreateQueue` tags
is found without a separate `TagResources` call. Any other ARN is accepted as
well, and its tags are kept in the tagging store.

## Supported Operations

| Operation | Notes |
|-----------|-------|
| `TagResources` | Adds or updates tags for one or more resource ARNs |
| `UntagResources` | Removes tag keys from one or more resource ARNs |
| `GetResources` | Lists tagged resources, with ARN, tag, resource type, and pagination filters |
| `GetTagKeys` | Lists distinct tag keys for the current region |
| `GetTagValues` | Lists distinct values for a requested tag key in the current region |
| `ListRequiredTags` | Lists the tag keys the account's effective tag policy requires, by resource type |
| `GetComplianceSummary` | Counts the resources of the organization's accounts that do not comply with their tag policy |
| `StartReportCreation` | Writes the tag compliance of the organization's resources to an S3 bucket |
| `DescribeReportCreation` | Returns the status and the S3 location of the last report |

`TagResources` and `UntagResources` return an empty `FailedResourcesMap` on
success. An ARN the owning service rejected is listed there with that
service's own `StatusCode`, `ErrorCode` and `ErrorMessage`, such as
`400 BadRequestException` for a reserved `floci:` key on an API key, and the
call still returns HTTP 200. An ARN that names a region other than the
request's fails the whole call with HTTP 400 `InvalidParameterException`,
`Region in the ARN <arn> does not match with the region in which TagResources
API is invoked` (or `UntagResources`), and nothing is tagged or untagged.
`GetResources`, `GetTagKeys`, and `GetTagValues` support pagination tokens for
multi-page responses; a token past the last result returns an empty page.

`TagResources` and `UntagResources` also enforce the member sizes the AWS model
declares: `ResourceARNList` carries 1 to 20 ARNs, and `Tags` and `TagKeys` 1 to
50 entries. A body outside those bounds is refused the way AWS refuses it, by
Smithy's validation layer rather than by the `InvalidParameterException` the two
operations declare: HTTP 400 `ValidationException` reading
`1 validation error detected: Value at 'resourceARNList' failed to satisfy
constraint: Member must have length less than or equal to 20`. A member the body
leaves out takes the not-null violation, and a body that breaks both members
lists both violations in one message. The `Tags` violation quotes the map, the
form a recorded 51-tag refusal carries, while the two list members are named
without echoing their values. Nothing is tagged or untagged.

`GetTagValues` holds its required `Key` to the model's `TagKey` the same way,
1 to 128 characters. A key left out, or sent as JSON null, takes the not-null
violation on `key`, and an empty or longer one the length violation. A tag
really named `null` stays reachable through the string `"null"`.

## IAM enforcement

With [IAM enforcement](iam.md#iam-enforcement-mode) on, `TagResources` and
`UntagResources` need two things, as the AWS API reference says ("In addition
to the `tag:TagResources` permission required by this operation, you must also
have the tagging permission defined by the service that created the
resource"):

- `tag:TagResources` (or `tag:UntagResources`) on `*`, checked for the whole
  call. A caller without it is refused with `AccessDeniedException` and nothing
  is written.
- For each ARN, the permissions of the service that owns it that the tagging
  API's own pages name for its resource type, each checked on that ARN:

  | Resource | To tag | To untag |
  |---|---|---|
  | An Amazon EC2 type that lists the two actions, such as an instance | `ec2:CreateTags` | `ec2:DeleteTags` |
  | A CloudWatch type that lists the action, such as an alarm or a dashboard | `cloudwatch:TagResource` | - |
  | S3 bucket | `s3:GetBucketTagging` | - |
  | Glue connection | - | `glue:GetConnection` |

  AWS's Service Reference says which types list an action, and not every type of
  the two services does. A side marked `-` is written with the `tag:`
  permission alone.

An ARN the caller may not tag is reported in `FailedResourcesMap` with
`AccessDeniedException`, status 403 and IAM's own message, and nothing is
written for it, while the other ARNs of the call are written and the call
returns HTTP 200. A refused `UntagResources` leaves the tagging store's copy
of the tags as well.

The permissions each resource type needs come from
`src/main/resources/aws/iam-tagging-api-actions.json`, which
`make iam-tagging-api-actions-sync` generates. AWS's Service Reference lists
the tagging actions of each type but not whether one tags or untags, so an
action is checked only on a side an example on the tagging API's pages gives it:
an EC2 instance's on the `TagResources` and `UntagResources` pages, and a
CloudWatch alarm's on the `FailureInfo` page ("you need permission to call both
TagResources and TagResource in the CloudWatch API"). It then holds for every type
that lists the action. Nothing else decides an action's side: not its name, not
its condition keys, not a sentence of a service's guide. The read of a bucket's
tags and that of a connection are what the two operations' pages say those types
need as well ("to tag an Amazon S3 bucket, you must also have the
s3:GetBucketTagging permission").

Everything else needs `tag:TagResources` (or `tag:UntagResources`) alone, where
AWS also requires the owning service's tagging permission. The file lists the
actions of each type that no example decides as `undecided`: those of ECS
clusters, S3 buckets, CloudWatch Logs log groups, SQS queues, Lambda functions,
Glue resources and KMS keys among them, and CloudWatch's `UntagResource`. The
rest are the types the Service Reference marks no action as only tagging for,
such as API Gateway's, and every ARN of a service the generated IAM tables give
no ARN formats, such as Auto Scaling.

Each check carries the condition keys a direct request to the owning service
would: the resource's own tags as `aws:ResourceTag/<key>`, and, where the
Service Reference lists them for the action or the resource type, the tags
being written as `aws:RequestTag/<key>` and their keys, or the keys being
removed, as `aws:TagKeys`. Tagging through this API creates nothing, so
`ec2:CreateAction` is not set, and a grant of `ec2:CreateTags` conditioned on
it does not apply. Identity policies, permissions boundaries, session policies
and service control policies all apply to each check, as they do to the owning
service's own request, and so does the resource's own policy where it has one,
such as a bucket's.

A tag this API wrote may be in the tagging store rather than in the owning
service, so `aws:ResourceTag/<key>` is read from both, and the policies must
allow the action twice: with the service's own tags alone, and with the tagging
store's added to them. A `Deny` on a tag therefore refuses the call wherever the
tag is kept, while a tag its own service does not have never grants it, because
the tagging store's copy may be older than the resource. Glue keeps the tags of
its resources in the tagging store, so a connection's tags there are Glue's own,
and a grant of `glue:GetConnection` on `aws:ResourceTag/<key>` applies to them.
When the service holds a tag of the same key on a resource of the caller's
account and Region, its value counts, as in `GetResources`. An allowed
`UntagResources` call clears the copy.

An ARN is checked whether or not an emulated service holds it, and before the
owning service sees it, so an unauthorized caller gets `AccessDeniedException`
rather than that service's validation error. With IAM enforcement off, or for a
caller IAM does not evaluate (the default `test` credentials), none of this is
checked. An account's root is checked too: its identity allows every action, but
a service control policy or a `Deny` in the resource's own policy can still
refuse it an ARN.

A service that calls the tagging API as a role is checked the same way, but a
refused ARN refuses the whole call rather than being reported on its own.

## Resource discovery

Reads merge two sources for the request's region and account:

- The owning service's tags, for every service that
  [Resource Explorer 2 indexes](resource-explorer.md#discoverable-services),
  including SQS, Lambda, CloudWatch Logs, S3 and API Gateway (REST APIs,
  stages, API keys, usage plans and custom domain names). Only resources that
  carry at least one tag are listed.
- The tagging store, which holds tags written through `TagResources` that were
  not forwarded to an owning service, and the copies EventBridge and Glue keep
  there.

When both hold the same ARN, the result is one mapping, and for the same key
the owning service's value wins. CloudWatch Logs log group ARNs are returned
without the trailing `:*`.

`TagResources` forwards the tags to the owning service only when that service
registers a tag handler, such as API Gateway, MSK, SQS, Lambda or CloudWatch
Logs, and currently lists the exact ARN as one of its resources visible to the
request's region and account, by the same rule reads use. The tags then live
only in the owning service, so `GetApiKey`, `ListQueueTags`, Lambda `ListTags`
and CloudWatch Logs `ListTagsForResource` show a tag set through
`TagResources`, and nothing is written to the tagging store. When the owning
service rejects the tags, for example a reserved `floci:` key on an API key or
a log group ARN with the trailing `:*`, the ARN appears in `FailedResourcesMap`
with that service's error and no tags are stored for it. A log group ARN with
the trailing `:*` is rejected this way whether or not the group exists, as in
AWS, and so is any other ARN ending in `:*` whose service registers a tag
handler, such as an SQS queue ARN. Every other ARN, including
one the owning service does not list such as an API Gateway deployment ARN,
goes to the tagging store and the owning service is not called.
`UntagResources` routes the same way, and also removes the keys from the
tagging store for every ARN, including one the owning service rejects but not
one reported as unresolved, from another account or refused by IAM, so a copy
stored earlier can always be cleared by a caller allowed to. When the service owning an ARN cannot be read while
routing and no service lists the ARN, it is reported in `FailedResourcesMap`
with `InternalServiceException` (status 500) and left unchanged, while ARNs a
service lists, and ARNs of services that were read, still go through. An ARN
from another account is reported in `FailedResourcesMap` with
`AccessDeniedException` (status 403) and nothing is tagged; AWS also reports
it per ARN, but with the owning service's own error, such as `InvalidAddress`
for SQS or `ValidationException` for CloudWatch Logs.

## Filtering

`GetResources` supports the common Resource Groups Tagging filters:

| Filter | Behavior |
|--------|----------|
| `ResourceARNList` | Restricts results to the requested ARNs |
| `TagFilters` | Matches resources that have each requested key; values are optional |
| `ResourceTypeFilters` | Matches `service` or `service:resourceType`, such as `lambda`, `lambda:function` or `ec2:instance` |
| `ResourcesPerPage` + `PaginationToken` | Pages through matching resource mappings |

The resource type in `service:resourceType` matches the ARN's type, which is
the ARN resource part with one leading `/` dropped, cut at the first `/` or
`:`, or the type the owning service declares for the resource. So
`lambda:function`, `lambda:microvm-image`, `lambda:network-connector`, `logs:log-group`, `ec2:instance`, `apigateway:apikeys` and
`apigateway:restapis/stages` all match. SQS queue ARNs have no type segment, so
`sqs:queue` matches through the type SQS declares for its queues. As in AWS,
`apigateway:restapis` lists REST APIs together with their stages, and a filter
type with a leading `/`, such as `apigateway:/apikeys`, matches nothing.

A resource is visible in the region its ARN names. When the ARN has no region,
such as an S3 bucket ARN, the owning service's region for the resource
decides, also for tags the tagging store holds for that ARN, so an
`eu-west-1` bucket tagged through `TagResources` is not listed from
`us-east-1`. A region-less ARN known only to the tagging store is visible in
every region. As in AWS, a resource the owning service reports without a
region, or in the region `global` as IAM does for users and roles, is never
listed, and `TagResources` does not forward to its owning service; an IAM ARN
is never listed at all, even one only the tagging store holds, for example
after the role is deleted. Every store is per account, so results are scoped
to the calling account. An ARN with an empty account segment, such as an API
Gateway ARN, only leaves the account out of the ARN; the resource is still
listed for the account that owns it.

## Required tags

`ListRequiredTags` reads the caller's effective tag policy in
[Organizations](organizations.md): each resource type in a tag's
`report_required_tag_for` is returned with its CloudFormation types and the
keys required on it, in resource type order. A tag without a `tag_key` is
listed in lowercase, the default capitalization of a tag policy. `<service>:ALL_SUPPORTED` stands
for every type of the service that AWS's Organizations user guide lists with
reporting of required tags, and a type it does not list that way is left out.
An account outside an organization, or without a tag policy, has none. AWS
does not document what it returns in those cases, nor the default page size,
which is 200 in Floci. A `NextToken` is valid for 15 minutes, as in AWS.

## Tag policy compliance

`GetResources` with `IncludeComplianceDetails` compares each resource with the
account's effective tag policy, and `ExcludeCompliantResources` keeps the
noncompliant ones. For each tag of the policy:

| Member | Holds |
|---|---|
| `NoncompliantKeys` | The resource's key, when its capitalization is not the policy's |
| `KeysWithNoncompliantValues` | The policy's key, when the resource has it with another capitalization or value |
| `MissingTagKeys` | The policy's key, when it is required on the resource's type and the resource lacks it |

A value of the policy can have a `*` wildcard. Any capitalization will do for a
required key the policy gives none. A resource without tags complies, as AWS
leaves untagged resources out, and so does any resource of an account without a
tag policy.

`GetComplianceSummary` counts the noncompliant resources of every account of
the organization, or of the accounts, OUs or root in `TargetIdFilters`, by the
attributes in `GroupBy`. It has to be called from the management account in
`us-east-1`, with trusted access for `tagpolicies.tag.amazonaws.com` and a tag
policy attached. A group whose resources all comply has a count of 0. AWS
evaluates an organization every 48 hours; Floci counts the resources as they
are when it is called. Without `GroupBy`, all are in one count. IAM resources
are not counted, as `GetResources` does not list them.

`StartReportCreation` writes a CSV file with every tagged resource of the
organization to
`s3://<bucket>/AwsTagPolicies/<organization id>/<YYYY-MM-ddTHH:mm:ssZ>/report.csv`.
It has the same conditions as `GetComplianceSummary`, and the bucket has to be
in `us-east-1`. The file is written before the call returns, so
`DescribeReportCreation` answers `SUCCEEDED`, or `FAILED` when S3 refused the
file, and never `RUNNING`. Without a report of the last 90 days it answers
`NO REPORT`.

AWS does not document the file. Its columns are those of the
[report on the AWS News Blog](https://aws.amazon.com/blogs/aws/new-use-tag-policies-to-manage-tags-across-multiple-aws-accounts/),
from 2019: `AccountId`, `Region`, `ResourceType`, `ComplianceStatus` (`TRUE` or
`FALSE`), `NoncompliantKeys`, `KeysWithNoncompliantValues` and `ResourceARN`.
The picture is cut off there, so AWS may have more. Several keys in one column
are separated by commas, which is Floci's choice. A resource that only lacks a
required tag is `FALSE` with both key columns empty.

The bucket has to belong to the management account. AWS also delivers to
another account's bucket when its policy allows it. Floci does not check the
caller's S3 permissions or the bucket policy for the delivery.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_TAGGING_ENABLED` | `true` | Enable or disable the Resource Groups Tagging API service |
| `FLOCI_STORAGE_SERVICES_TAGGING_MODE` | _(global storage mode)_ | Override the storage mode for the tagging store |
| `FLOCI_STORAGE_SERVICES_TAGGING_FLUSH_INTERVAL_MS` | `5000` | Flush interval for the tagging store in `hybrid` mode |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

aws resourcegroupstaggingapi tag-resources \
  --resource-arn-list arn:aws:ec2:us-east-1:000000000000:instance/i-abc123 \
  --tags Environment=dev Team=platform

aws resourcegroupstaggingapi get-resources \
  --tag-filters Key=Environment,Values=dev

aws resourcegroupstaggingapi get-tag-keys

aws resourcegroupstaggingapi get-tag-values --key Environment

aws resourcegroupstaggingapi untag-resources \
  --resource-arn-list arn:aws:ec2:us-east-1:000000000000:instance/i-abc123 \
  --tag-keys Team
```

```python
import boto3

tagging = boto3.client(
    "resourcegroupstaggingapi",
    endpoint_url="http://localhost:4566",
    region_name="us-east-1",
)

arn = "arn:aws:lambda:us-east-1:000000000000:function:my-func"

tagging.tag_resources(
    ResourceARNList=[arn],
    Tags={"Environment": "dev", "Team": "platform"},
)

resources = tagging.get_resources(
    TagFilters=[{"Key": "Environment", "Values": ["dev"]}],
)
print(resources["ResourceTagMappingList"])
```

## Out of Scope

- Validation that a `TagResources` ARN names an existing resource: an ARN that
  no emulated service lists is accepted and kept in the tagging store.
- Checking, under IAM enforcement, the owning service's tagging permission of the
  types `src/main/resources/aws/iam-tagging-api-actions.json` gives no action for
  (see [IAM enforcement](#iam-enforcement)).
- Restricting `TagResources` and `UntagResources` to the resource types AWS
  lists as supported by the tagging API: an S3 object or an EventBridge
  Scheduler schedule is accepted too.
- AWS Organizations tag policy enforcement.
