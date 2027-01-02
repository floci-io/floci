# Amazon Bedrock (control plane)

**Protocol:** REST-JSON
**Endpoint:** `http://localhost:4566/guardrails`, `/foundation-models`, `/inference-profiles`, `/logging/modelinvocations`, `/model-invocation-job` (SigV4 service `bedrock`)

This page covers the Bedrock control plane. Model invocation is a separate service
that shares the same signing name: see [Bedrock Runtime](bedrock-runtime.md).

## Account-level guardrail configurations

`PUT /enforcedGuardrailsConfiguration` creates a configuration, or replaces the
configuration named by `configId`. It references an existing numerical guardrail
version and records the caller identity. `GET /enforcedGuardrailsConfiguration`
returns one configuration per page, with an opaque `nextToken` when another page
exists. `DELETE /enforcedGuardrailsConfiguration/{configId}` removes it.

Configuration storage is scoped to the calling account and Region. These are
control-plane records: inference-time enforcement is not implemented. Model ID
patterns, conflicts between multiple configurations in one Region, and cascading
deletion of a referenced guardrail version are not implemented. Deleting a referenced
guardrail version, or its whole guardrail, is rejected until callers remove or replace
every configuration that references it.

## Model invocation logging configuration

`PUT /logging/modelinvocations` stores the calling account and Region's
`loggingConfig`, replacing any configuration already there. `GET` returns it, and
answers 200 without `loggingConfig` when none is stored, as the AWS model allows.
`DELETE` removes it and also succeeds when none is stored, since the AWS model marks the
operation idempotent. `PUT` and `DELETE` answer 200 with an empty body, as AWS documents.

Only the configuration is stored. Floci delivers no invocation logs: Bedrock Runtime
calls write nothing to the CloudWatch Logs group or the S3 bucket the configuration
names. The log group, bucket and role are not looked up, so they need not exist. This
is an intentional deviation: AWS checks that the S3 bucket exists, answering
`ValidationException` with `The specified bucket does not exist in this region.` when it
does not, and writes `amazon-bedrock-logs-permission-check` objects into it.

The request is checked before anything is stored, in the order AWS answers:

1. A member of the wrong JSON type is rejected with `SerializationException`, for
   example `NUMBER_VALUE cannot be converted to Boolean` for a number given as a
   `*DataDeliveryEnabled` flag, `NUMBER_VALUE cannot be converted to String` for a number
   given as `logGroupName`, and `Unexpected token received from parser` for a string
   given as a flag that names no boolean (see below).
2. A `roleArn` that is an IAM role ARN with no account id, or with an account id other
   than the caller's, is rejected with HTTP 403 `AccessDeniedException` and
   `Cross-account pass role is not allowed.`, even when the request also breaks a
   constraint below. Floci checks only the account in the ARN; the role is not looked up.
3. A constraint violation of the AWS model is rejected with `ValidationException`:
   `loggingConfig` is required, `cloudWatchConfig` needs `logGroupName` (1 to 512
   characters) and `roleArn` (at most 2048 characters), and each S3 configuration
   (`s3Config` and `cloudWatchConfig.largeDataDeliveryS3Config`) needs `bucketName` (3 to
   63 characters) and takes an optional `keyPrefix` of at most 1024 characters. A length
   violation names the member without quoting its value, as AWS does.
4. A `roleArn` that is not an IAM role ARN (in any partition) is rejected with
   `ValidationException` and `The provided role ARN is invalid.`
5. A configuration with neither `cloudWatchConfig` nor `s3Config` is rejected with
   `ValidationException` and `At least one logging config must be specified.`

A flag given as a string is read as a boolean, in any case: `true`, `yes`, `y`, `t` or
`1` as true, and `false`, `no`, `n`, `f` or `0` as false, the set AWS reads for SES v2
and KMS. On Bedrock, `"yes"`, `"no"` and `"false"` were measured, and the configuration
stores and returns the JSON boolean, not the string.

The configuration is returned as it was stored, except that `textDataDeliveryEnabled`,
`imageDataDeliveryEnabled`, `embeddingDataDeliveryEnabled` and `videoDataDeliveryEnabled`
are stored as `true` when the request leaves them out, as AWS does.
`audioDataDeliveryEnabled` gets no default.

## Batch inference

`CreateModelInvocationJob` (`POST /model-invocation-job`) stores a job and returns its ARN.
A background worker then runs it:

1. It reads the input. An `s3Uri` ending in `.jsonl` names one file; any other names a
   folder, and every `.jsonl` file below it is read. Each line is a record,
   `{"recordId": "...", "modelInput": {...}}`. A record without a `recordId` is given one.
2. It invokes the model for each record, in order, through the configured
   [Bedrock Runtime backend](bedrock-runtime.md). `modelInput` is the body of an
   `InvokeModel` request, or of a `Converse` request when `modelInvocationType` is
   `Converse`. The `proxy` backend does not support `InvokeModel`, so with it use
   `Converse` jobs: each record of an `InvokeModel` job is reported as an error.
3. It writes the output below `<output s3Uri>/<job id>/`: `<input file>.out` for each input
   file, and `manifest.json.out` with the record and token counts. An output line repeats the
   record with the model's answer as `modelOutput`, or with
   `"error": {"errorCode": 400, "errorMessage": "..."}` for a record that failed.

A job goes through `Submitted`, `Validating`, `Scheduled` and `InProgress`, and ends as:

| Status | When |
|---|---|
| `Completed` | Every record was processed, including those reported as errors |
| `PartiallyCompleted` | `timeoutDurationInHours` ran out first; the output holds the records processed until then |
| `Failed` | A bucket or the input is missing, a bucket is not of the account `s3BucketOwner` names, or a line is not a valid record; `message` says why |
| `Stopped` | `StopModelInvocationJob` stopped it |

`StopModelInvocationJob` answers at once and leaves the job `Stopping` until the record being
processed is answered. A job that was stopped writes no output. Once a job is writing its
output, or has ended, a stop is refused with `ConflictException`.

`GetModelInvocationJob` and `StopModelInvocationJob` take a job's id or its ARN. Jobs are
scoped to the calling account and Region. `ListModelInvocationJobs` returns the newest first,
and supports `submitTimeAfter`, `submitTimeBefore`, `statusEquals`, `nameContains`, `sortBy`,
`sortOrder`, `maxResults` and `nextToken`. A repeated `clientRequestToken` returns the job it
started, whatever else the request holds.

A bucket named with `s3BucketOwner` has to belong to that account, or the job fails.

With [IAM enforcement](iam.md) on, the job acts as its `roleArn`, as the user guide's page
[Create a custom service role for batch inference](https://docs.aws.amazon.com/bedrock/latest/userguide/batch-iam-sr.html)
describes it. The job fails when the role does not exist or its trust policy does not let
`bedrock.amazonaws.com` assume it for the job, with the job's ARN as `aws:SourceArn` and its
account as `aws:SourceAccount`. Each `ListObjectsV2` of an input folder, `GetObject` of an input
file and `PutObject` of an output is then decided as S3 decides the same request signed by the
role, by the role's policies and the bucket's policy. A request S3 makes to AWS KMS for the
object's key, `kms:Decrypt` for an encrypted input and `kms:GenerateDataKey` for an output
written under `s3EncryptionKeyId` or the bucket's default key, is decided for the role too. A
refused request fails the job with `Could not read`, `Could not list` or `Could not write`, the
S3 location and the reason, as the guide says a job missing key permissions "is still accepted
when you submit it and then fails a few minutes later". With enforcement off, the role is not
looked up.

Differences from AWS:

- A job naming an inference profile runs without its role being checked for
  `bedrock:InvokeModel` on the profile and on the model in each Region of it, which the same
  page asks for "To run batch inference with an inference profile". No generated source says
  yet when Amazon Bedrock makes that check as the role.
- The service quotas are not enforced, so a job may have fewer records than AWS requires.
- Jobs do not queue for capacity, so none ends `Expired`.
- `vpcConfig` is stored and returned, and has no effect.
- No EventBridge event is sent when a job changes status.
- A job still running when Floci restarts ends `Failed`.
- The wording of failure messages, and what a stopped job leaves in the output bucket, were
  not compared with AWS.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateGuardrail` | Create a guardrail; returns the `DRAFT` version, `READY` immediately |
| `GetGuardrail` | Read a guardrail by id or ARN, at `DRAFT` or a numbered `guardrailVersion` |
| `UpdateGuardrail` | Replace the `DRAFT` configuration |
| `CreateGuardrailVersion` | Snapshot the `DRAFT` under the next numerical version |
| `DeleteGuardrail` | Delete one numerical version, or the guardrail and all its versions |
| `ListGuardrails` | List every guardrail's `DRAFT`, or every version of one guardrail |
| `ListFoundationModels` | List the catalog's foundation models served in the calling Region, filtered by provider and output modality |
| `GetFoundationModel` | Read one foundation model by id or ARN |
| `ListInferenceProfiles` | List system-defined and created application profiles, with `type`, `maxResults` and `nextToken` |
| `GetInferenceProfile` | Read a system-defined or application profile by id or ARN, including its model destinations |
| `CreateInferenceProfile` | Create an application profile from a regional foundation model or system-defined profile |
| `DeleteInferenceProfile` | Delete an application profile by id or ARN |
| `PutResourcePolicy` | Attach a resource-based policy to a guardrail or a guardrail profile (`POST /resource-policy`) |
| `GetResourcePolicy` | Read the resource-based policy of a guardrail or a guardrail profile |
| `DeleteResourcePolicy` | Remove the resource-based policy of a guardrail or a guardrail profile |
| `PutEnforcedGuardrailConfiguration` | Create or replace an account and Region configuration referencing a numerical guardrail version |
| `ListEnforcedGuardrailsConfiguration` | List the calling account and Region's configurations, one per page |
| `DeleteEnforcedGuardrailConfiguration` | Delete a configuration by its `configId` |
| `PutModelInvocationLoggingConfiguration` | Store the account and Region's invocation logging configuration; no logs are delivered |
| `GetModelInvocationLoggingConfiguration` | Read the stored configuration; no `loggingConfig` when none is stored |
| `DeleteModelInvocationLoggingConfiguration` | Remove the stored configuration; succeeds when none is stored |
| `TagResource` | Tag a guardrail, application inference profile or batch inference job (`POST /tagResource`) |
| `UntagResource` | Remove tags from a guardrail, application inference profile or batch inference job (`POST /untagResource`) |
| `ListTagsForResource` | List a guardrail's, application inference profile's or batch inference job's tags (`POST /listTagsForResource`) |
| `CreateModelInvocationJob` | Start a batch inference job over the JSONL records in S3 |
| `GetModelInvocationJob` | Read a batch inference job by id or ARN, with its status and record counts |
| `StopModelInvocationJob` | Stop a batch inference job that has not started writing its output |
| `ListModelInvocationJobs` | List the account and Region's batch inference jobs, with filters, sorting and paging |
<!-- floci:actions:end -->

Guardrails are versioned. The working copy is `DRAFT`, and `GetGuardrail` without a
`guardrailVersion` query parameter returns it. `CreateGuardrailVersion` copies the
current `DRAFT` to `1`, `2` and so on. Those snapshots are immutable, because
`UpdateGuardrail` only ever writes `DRAFT`.

`GuardrailStatus` is `READY` from the first read, so `aws_bedrock_guardrail`'s status
poll completes without a transition. Policy blocks are submitted as the `*Config`
shapes (`topicPolicyConfig`, `contentPolicyConfig` and the rest) and read back under
their unsuffixed names (`topicPolicy.topics`, `contentPolicy.filters`), matching the
AWS model.

`ListGuardrails` returns one `DRAFT` summary per guardrail. Passing
`guardrailIdentifier` returns every version of that one guardrail instead. Both forms
honour `maxResults` and `nextToken`.

`DeleteGuardrail` takes a `GuardrailNumericalVersion`, so a version query parameter of
`DRAFT` is rejected with `ValidationException`. Omit the parameter to delete the
guardrail and all of its versions.

Both an id (`abc123def456`) and a full ARN are accepted wherever the API takes a
`guardrailIdentifier` or a `resourceARN`.

For guardrails, the three tag actions require a full ARN to match the stored ARN exactly,
including partition, service, Region, account, and resource type. An ARN that only
shares the guardrail ID returns `ResourceNotFoundException` (HTTP 404) without changing tags.
The existing bare-ID form remains accepted.

`kmsKeyId` on `CreateGuardrail` and `UpdateGuardrail` is a `KmsKeyId`: a key id, a key
ARN, an alias name or an alias ARN. `kmsKeyArn` on the read shapes is a `KmsKeyArn`,
which is only ever the full key ARN, so every accepted form is resolved through KMS to
that one shape. A key that does not exist, is disabled, or is pending deletion is
rejected with `ValidationException`.

`CreateGuardrail` and `UpdateGuardrail` are checked against the AWS model's constraints,
generated from botocore by `tools/aws/regen_bedrock_shapes.py`: required members, lengths,
list sizes, patterns and enums, for the body and for the `guardrailIdentifier` the update's
path binds. Every violation is reported together in one `ValidationException` (HTTP 400),
worded as AWS words them, without the member's value, for example
`1 validation error detected: Value at 'topicPolicyConfig.topicsConfig.1.member.inputAction' failed to satisfy constraint: Member must satisfy enum value set: [BLOCK, NONE]`.
Two lists of structures are quoted, as AWS was measured quoting them: an empty
`wordsConfig` (`Value '[]' at ...`), and `filtersConfig` over its size, each filter written
with its sensitive members as `*** REDACTED ***`. Every other list of structures is answered
as `Value at ...`. A member of the wrong JSON type is answered with `SerializationException`.

AWS departs from the model in a few places, measured in `ap-northeast-1` on 2026-12-17 and
2026-12-18, and Floci answers as AWS did:

- more than 30 topics: `Number of topics in topic policy exceeds quota limit.`
- more than 5 examples on one topic: `Number of examples in topic policy exceeds quota limit.`
- a custom word over 100 characters: `The custom word length in this Word policy exceeds quota limit.`
- more than 30 regexes: `Number of regexes in sensitive information policy exceeds quota limit.`
- a topic `type` of `ALLOW` is accepted; AWS lists the topic types as `[ALLOW, DENY]`, while
  the model lists `DENY` only
- a content filter's `type`, `inputStrength` and `outputStrength` are redacted when a list
  of filters is quoted, though the model does not mark them sensitive
- an enum violation lists the values ascending by `String.hashCode() & 31`, the later model
  value first when two share it, which gives every order AWS was measured listing (PII entity
  types, topic types, filter strengths, actions) and is not the model's

These quota checks run after the model's constraints. AWS answers a `null` element in a
list of structures with a 500 `InternalServerException`; Floci reports it as a model
violation instead.

`CreateGuardrail` and `UpdateGuardrail` also apply the policy rules AWS enforces beyond the
model, each refused with `ValidationException` (HTTP 400) and AWS's own message before
anything is stored, so a refused update leaves the guardrail as it was:

- at least one of `topicPolicyConfig`, `contentPolicyConfig`, `wordPolicyConfig`,
  `sensitiveInformationPolicyConfig`, `contextualGroundingPolicyConfig` and
  `automatedReasoningPolicyConfig` is given (`crossRegionConfig` alone is not a policy)
- topic names are unique
- a `PROMPT_ATTACK` content filter has an `outputStrength` of `NONE`, and no two content
  filters share a `type`
- no two custom words differ only in case
- no two PII entity configs share a `type`
- every regex `pattern` compiles, and regex names are unique
- a `GROUNDING` or `RELEVANCE` contextual grounding filter has a `threshold` below 1

These rules run after the model's constraints and the quotas above. When a request breaks
more than one of them, the first in the order above is reported, except that every contextual
grounding filter at or over its threshold is reported, in list order, one message per line.

The model's tag limits are enforced as well. A `TagList` holds at most 200 items on one
request, and a longer array is rejected with `ValidationException`. A guardrail holds at
most 50 tags, counted over the tags already on it together with the tags in the current
request, so `CreateGuardrail` and `TagResource` both raise `TooManyTagsException` once
the resulting total would pass 50. Replacing the value of a tag key the guardrail
already carries does not add to that total.

A resource-based policy is attached to a guardrail or a system-defined guardrail profile
by its full ARN. The policy is held to the restricted language the
[Bedrock user guide](https://docs.aws.amazon.com/bedrock/latest/userguide/guardrails-resource-based-policies.html)
documents, and anything else is rejected with `ValidationException`: it is one JSON object
of 1 to 20480 characters with nothing after it, every statement is an `Allow` on the ARN the policy is attached to,
its actions are `bedrock:ApplyGuardrail` and `bedrock:GetGuardrail` (only
`bedrock:ApplyGuardrail` on a guardrail profile), and its principal is either the
account root (`{"AWS": "arn:aws:iam::<account>:root"}` and no other principal) or `*` under a `StringEquals` condition on
`aws:PrincipalOrgID`. The only conditions accepted are that one and
`ForAnyValue:StringLike` on `aws:PrincipalOrgPaths`, each with a string or an array of strings. The policy is stored as given; it is
not evaluated against callers.

A guardrail's policy lives on the guardrail. `GetResourcePolicy` on a guardrail with no
policy returns a response without `resourcePolicy`, and deleting the guardrail deletes
its policy. An ARN that names no guardrail of the caller's account and Region returns
`ResourceNotFoundException`. A guardrail profile has one ARN per destination Region, and
its policy is stored under the Region whose endpoint received `PutResourcePolicy`, as
AWS stores it, so the same profile ARN can hold a different policy in each calling
Region. `GetResourcePolicy` on a profile ARN that holds no policy in the calling Region
returns the empty policy `{}`. A profile ARN of another account or partition returns
`ResourceNotFoundException`; whether the profile's Region is a destination of the
calling Region is not checked.

With IAM enforcement on, every Bedrock and Bedrock Runtime request is authorized as the action
AWS's Service Reference gives its operation, on the resources its request names, read from the
generated tables like other services' requests: `GetGuardrail` on the guardrail its path names,
`PutResourcePolicy`, `GetResourcePolicy` and `DeleteResourcePolicy` on the ARN the request
names, and `TagResource`, `UntagResource` and `ListTagsForResource` on the guardrail or
application inference profile ARN they carry. `GetInferenceProfile` is checked on the inference
profile its `inferenceProfileIdentifier` names by its ID or its ARN, as the Bedrock user guide
says a request names it: a system-defined profile as the Region's `inference-profile/<id>`, an
application one as its `application-inference-profile/<id>`, whichever Floci holds of that
identifier. An ARN of a profile Floci holds none of, of another account or Region, is checked as
given; an ID naming no profile is checked on `*`, and the call returns
`ResourceNotFoundException`. A `CreateGuardrail` or `CreateInferenceProfile`
carrying tags also needs `bedrock:TagResource`, with `aws:RequestTag` and `aws:TagKeys` taken
from those tags. `Converse` and `StartAsyncInvoke` are checked as `bedrock:InvokeModel` and
`ConverseStream` as `bedrock:InvokeModelWithResponseStream`, the actions their API reference
pages say they require: none of them is an IAM action of its own, so a policy naming
`bedrock:Converse` or `bedrock:StartAsyncInvoke` grants nothing. A `Converse`,
`ConverseStream`, `InvokeModel` or `InvokeModelWithResponseStream` is also checked on the
project it names, `Converse`'s in its `projectIdentifier` and `InvokeModel`'s in its
`X-Amzn-Bedrock-ProjectIdentifier` header, as their pages say; one naming no project is checked
on none, as the Bedrock user guide says "The Converse, Invoke, and Chat Completions APIs don't
require a project resource", so a deny on `project/default` refuses only a request naming that
project, or a profile of a model that needs it (below). The guardrail
an `InvokeModel`, `InvokeModelWithResponseStream`, `Converse` or `ConverseStream` applies is its
`bedrock:GuardrailIdentifier` condition key, its ARN followed by `:` and a numeric version or its
ARN alone for `DRAFT`, so a policy can require a guardrail (see [IAM](iam.md)). Floci checks the
key against the guardrail the request names; the runtime does not apply a guardrail to the prompt
or the reply (see [Bedrock Runtime](bedrock-runtime.md#out-of-scope)). Each of them,
and `StartAsyncInvoke`, is checked on the foundation model or inference profile its `modelId`
names, as their pages' notes say. A profile is also checked on each foundation model its record
lists, as `GetInferenceProfile` answers it, with `bedrock:InferenceProfileArn` set to the
profile's ARN: a system-defined profile's models each carry their own Region in
`aws:RequestedRegion`, and a global profile also reaches the Region-agnostic
`arn:aws:bedrock:::foundation-model/<model>`, with `aws:RequestedRegion` set to `unspecified`.
An ARN of a profile in another Region reaches nothing. A request naming a cross-Region profile of
a model whose page in the Bedrock user guide says "Your IAM identity also needs
bedrock:InvokeModel on your account's default project" also needs `bedrock:InvokeModel` on the
account's `project/default`, a `ConverseStream` and an `InvokeModelWithResponseStream` too, and
a GovCloud profile on the GovCloud project. Floci's model catalog seeds none of those models, so
only a request naming such a profile by its ARN is checked so. The profile's own check carries no
`bedrock:InferenceProfileArn` and the calling Region, so a policy can allow a model only through
a profile, and a Region-deny policy can exempt a profile's routing with that key, as the Bedrock
user guide describes (see [IAM](iam.md#condition-keys-floci-populates)). They are not checked on
the account's
`marketplace/model-endpoint/all-access`, which a request naming a model or a profile does not
use, so a grant of the model covers them.

A Bedrock or Bedrock Runtime call may also authenticate with an Amazon Bedrock API key, short-term
or long-term, sent as `Authorization: Bearer <key>`. Under enforcement the key acts as the principal
behind it and the call also needs `bedrock:CallWithBearerToken`, with `bedrock:BearerTokenType`
giving the kind of key. A token that is no usable key is refused with
`403 UnrecognizedClientException` (see [IAM](iam.md#amazon-bedrock-api-keys)).

Guardrails are listed by the Resource Groups Tagging API (resource type `bedrock:guardrail`)
and Resource Explorer with their own tags, and `TagResources` / `UntagResources` there change
those tags, as `TagResource` and `UntagResource` do.

## Foundation models and inference profiles

`ListFoundationModels` and `GetFoundationModel` read a fixed catalog,
`bedrock/model-catalog.yaml`. System-defined inference profiles come from the same seed,
while application inference profiles are created and stored by the Bedrock control plane.
The catalog is a seed rather than a mirror of AWS: a few real models (Amazon Nova Micro,
Nova Lite and Nova Pro, Titan Text Embeddings V2, Llama 3.1 8B Instruct, Claude Sonnet 4.5 and Claude Sonnet 4.6)
with the modalities, streaming support, lifecycle status and Regional availability their
[model cards](https://docs.aws.amazon.com/bedrock/latest/userguide/model-cards.html) publish,
and selected system-defined inference profiles (US and EU, plus AU, JP and global for
Claude Sonnet 4.6). Nova Pro is seeded for its
direct In-Region availability; its system-defined inference profiles are not seeded.

The answers depend on the calling Region, as on AWS:

- A model is listed when its card shows it served in that Region, or when one of its
  inference profiles can be called from it. `GetFoundationModel` answers a catalog model
  the Region does not serve, an unknown model id, and an ARN that does not name a
  foundation model in the calling Region and partition with `ValidationException`, as AWS
  does.
- `byOutputModality` accepts `SPEECH` and `VIDEO` as well as the published `TEXT`,
  `IMAGE` and `EMBEDDING`, as AWS does. No catalog model produces speech or video, so
  those filters return an empty list.
- A system-defined inference profile is listed only in its source Regions. Its
  `models` are the foundation models in the destination Regions the card gives for
  the calling Region, so `us.amazon.nova-lite-v1:0` called from `us-west-1` routes to four Regions and from
  `us-east-1` to three. `GetInferenceProfile` on a profile the Region cannot use returns
  `ResourceNotFoundException`.
- `inferenceTypesSupported` includes `ON_DEMAND` where the model is served in the Region
  itself, and `INFERENCE_PROFILE` where a seeded system-defined profile can be called from
  the Region. A model reachable only through a profile reports `INFERENCE_PROFILE` without
  `ON_DEMAND`, so `byInferenceType=ON_DEMAND` leaves those out.
- `modelArn` is `arn:<partition>:bedrock:<region>::foundation-model/<modelId>`, and
  the system-defined `inferenceProfileArn` carries the calling Region and account.
  `GetInferenceProfile` answers an ARN of another service or without an account with
  `ValidationException`, one of another account with `AccessDeniedException`, and one of another Region,
  partition or resource type with `ResourceNotFoundException`.
- The error codes and statuses follow AWS; the message text is Floci's own.

`CreateInferenceProfile` accepts `modelSource.copyFrom` with a foundation-model ARN served
in the calling Region, or a system-defined inference-profile ARN available to the calling
Region and account. It creates a stored `APPLICATION` profile whose `GetInferenceProfile`
result includes its id, ARN, name, description, models and timestamps. `ListInferenceProfiles`
includes these profiles alongside the system-defined catalog; `type=APPLICATION` selects
only the created profiles. An application profile can be deleted by id or ARN and tagged
through the Bedrock tag actions. Copying an application profile is not supported.

Deviations: models that are not in the catalog are not listed, provisioned throughput is
never reported, and `customizationsSupported` is always empty, so `byCustomizationType`
and `byInferenceType=PROVISIONED` return no models. `ListInferenceProfiles` pages
up to 1000 profiles; `maxResults` outside 1 to 1000 is rejected with `ValidationException`.

## Not implemented

The rest of the Bedrock control plane is absent rather than stubbed, because
emulating it faithfully would require behaviour Floci has no way to model:

- Custom model, model customization, model import and distillation jobs. These
  depend on real training runs.
- Model evaluation and evaluation jobs. These depend on real inference.
- Provisioned throughput and prompt routers. These describe real capacity reservations
  and routing.
- Async invoke. This is a data-plane operation backed by real model execution.
- Delivery of model invocation logs. The logging configuration is stored and returned
  (see above), but no invocation is ever logged.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_BEDROCK_ENABLED` | `true` | Enable or disable the service |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

aws bedrock create-guardrail \
  --name my-guardrail \
  --blocked-input-messaging "Blocked." \
  --blocked-outputs-messaging "Blocked." \
  --content-policy-config '{"filtersConfig":[{"type":"HATE","inputStrength":"HIGH","outputStrength":"HIGH"}]}'

aws bedrock get-guardrail --guardrail-identifier abc123def456

aws bedrock create-guardrail-version --guardrail-identifier abc123def456

aws bedrock list-guardrails

aws bedrock tag-resource \
  --resource-arn arn:aws:bedrock:us-east-1:000000000000:guardrail/abc123def456 \
  --tags key=team,value=ai

aws bedrock put-resource-policy \
  --resource-arn arn:aws:bedrock:us-east-1:000000000000:guardrail/abc123def456 \
  --resource-policy '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::000000000000:root"},"Action":["bedrock:ApplyGuardrail","bedrock:GetGuardrail"],"Resource":"arn:aws:bedrock:us-east-1:000000000000:guardrail/abc123def456"}]}'

aws bedrock get-resource-policy \
  --resource-arn arn:aws:bedrock:us-east-1:000000000000:guardrail/abc123def456

aws bedrock delete-guardrail --guardrail-identifier abc123def456

aws bedrock list-foundation-models --by-output-modality EMBEDDING

aws bedrock list-inference-profiles --type-equals SYSTEM_DEFINED

aws bedrock get-inference-profile --inference-profile-identifier us.amazon.nova-lite-v1:0
```
