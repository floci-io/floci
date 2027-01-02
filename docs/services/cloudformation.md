# CloudFormation

**Protocol:** Query (XML) — `POST http://localhost:4566/` with `Action=` parameter
**Endpoint:** `POST http://localhost:4566/`

## Mapping values

`Fn::FindInMap` preserves both string and list values from `Mappings`. Mapped lists
can feed list properties or a conditional `Fn::If` branch. `Fn::Select` and
`Fn::Join` preserve literal commas and empty list positions. This includes templates
that choose between mapped Availability Zones and `Fn::GetAZs`. AWS documents
both value types in the [Mappings syntax](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/mappings-section-structure.html).

A fourth `{"DefaultValue": ...}` argument is returned when the top-level or second-level
key is not in the mapping, with or without the `AWS::LanguageExtensions` transform. The
default may be a string, a list or another intrinsic function, as described in the
[Fn::FindInMap reference](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/intrinsic-function-reference-findinmap.html).

## CIDR block count

The `count` of `Fn::Cidr` must be 1 to 256, for IPv4 and IPv6 blocks, as the
[Fn::Cidr reference](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/intrinsic-function-reference-cidr.html)
documents. `CreateStack`, `UpdateStack` and `CreateChangeSet` refuse any other count with a
`ValidationError`. A count that is only known during the deployment, such as one read from a
resource or from Parameter Store, fails the stack with the same message.

## IAM role session duration

`AWS::IAM::Role` applies `MaxSessionDuration` on creation and update, including
resolved parameters. Its range is 3,600 to 43,200 seconds; omitting the property
uses 3,600 seconds. Updates preserve the role's identity, and failed updates
restore its previous duration. The limit controls new STS sessions without
changing credentials already issued.

## IAM role description

`AWS::IAM::Role` applies a change to `Description` to the existing role. An update that removes the
property clears the description, which `GetRole` then returns as an empty string. A description set
outside the stack stays when the template never declared one. When the update fails, the rollback puts
the previous description back, unless it was changed again after the update: then the later value stays
and the stack ends in `UPDATE_ROLLBACK_FAILED`. A role that had no description ends with an empty one.

## IAM managed policy updates

`AWS::IAM::ManagedPolicy` applies a change to `PolicyDocument`, `Roles`, `Users` or `Groups` in place,
so `Ref` keeps returning the same ARN, also when the template sets no `ManagedPolicyName`. A change
to `Path`, `Description` or `ManagedPolicyName` replaces the policy. The old policy is detached and
deleted once the update commits, unless `UpdateReplacePolicy` is `Retain`, and a failed update
deletes the new policy instead. A principal attached to the old policy outside the stack makes that
delete fail with `DeleteConflict`, which leaves the old policy in place. With a `ManagedPolicyName`,
a change to `Path` or `Description` is refused until the name changes too.

When an update made in place fails, or a later resource fails the stack update, the rollback publishes the
previous document as a new default version and restores the attachments the update changed. The version the
failed update published stays on the policy, and `DefaultVersionId` returns the new version ID. Like an
update, the rollback deletes the oldest version when the policy already has IAM's limit of five.

The stack acts on the policy its ARN names, the schema's `primaryIdentifier`, and on the roles, users and
groups by the names the template gives them ("The name (friendly name, not ARN)"). A policy deleted and
created again under the ARN is the one an update, its rollback or a delete goes to, whatever its `PolicyId`,
and a principal of a name the update attached to or detached from is the one the rollback detaches or attaches
again: one renamed since keeps what it has, and one created again under the name gets the policy back.

## IAM role tags

`AWS::IAM::Role` attaches the template's `Tags` to the role on creation and
drives them to the template's set on update, which requires no interruption. A
tag a template declares that IAM refuses, such as a key or value outside
`TagRole`'s shape or more than 50 tags, fails the resource the way `CreateRole`
fails the whole request. An update takes out only the keys the stack applied,
so a tag added outside the stack stays, and a failed update puts the prior tags
of the touched keys back.

## IAM role update rollback

When a later resource fails an update of an `AWS::IAM::Role`, the rollback also puts back
`ManagedPolicyArns`, `Policies`, `AssumeRolePolicyDocument` and `PermissionsBoundary`. A managed
policy the update attached is detached, and one it detached is attached again. A policy that was
attached outside the stack before the update stays, also when the update declared it. A managed policy
and a boundary go by their ARN, as `ManagedPolicyArns` and `PermissionsBoundary` name them, so one
deleted and recreated under the ARN in the meantime is the one the rollback detaches or puts back. When
an inline policy, the trust policy or the boundary that the update changed was changed again afterwards,
the later change stays and the stack ends in `UPDATE_ROLLBACK_FAILED`. An edit to anything the update did
not change also stays, and does not fail the rollback.

Policies the update removed or replaced return only once their old permissions boundary is back. A
boundary the update set stays while a managed policy the update attached is still attached, or while an
inline policy the update wrote could not be put back.
`ContinueUpdateRollback` finishes the rollback once the cause is gone.

An update that fails on the role itself is undone in the same way. The stack acts on the role its
`RoleName` names, the schema's `primaryIdentifier` and all a handler is given, so a role deleted and
created again under the name is the one an update, its rollback or a delete goes to; the `RoleId` the
stack recorded has no say. The same holds for an `AWS::IAM::ServiceLinkedRole`.

Deleting the stack, rolling back its creation or dropping the role from the template detaches the managed
policies of the role of that name, deletes its inline ones and deletes it, and so does Cloud Control's
`DeleteResource`.

## IAM user update rollback

An `AWS::IAM::User` is rolled back the same way, for `ManagedPolicyArns`, `Policies`,
`PermissionsBoundary`, `Groups`, `Path` and `Tags`, on the user its `UserName` names, as the schema
gives a user no ID at all. A group goes by its name, as `Groups` lists "group names": the rollback adds
the user back to the group that holds the name, also one recreated under it. A group the update took the
user out of and that was renamed since is not found under its old name, which fails the rollback, and
one the update added the user to and that was renamed since keeps the user. A tag or path that was
changed again after the update stays and fails the rollback, like an inline policy.
`ContinueUpdateRollback` tries again what could not be restored, such as an inline policy or tag that
had no room under the IAM quota.

One step that fails does not stop the others, except where the user would end up with more rights.
Policies and groups the update removed or replaced return only once their old permissions boundary is
back. A boundary the update set stays while a policy or group the update gave the user is still there.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `DescribeStacks` | Get stack status, parameters, and outputs |
| `CreateStack` | Deploy a CloudFormation template |
| `UpdateStack` | Update an existing stack; `DisableRollback` keeps a failed update (see [Paused updates](#paused-updates)) |
| `DeleteStack` | Delete a stack and its resources, keeping those named in `RetainResources` once a delete has failed (see [Deletion Policies](#deletion-policies)) |
| `ContinueUpdateRollback` | Retry the rollback of a stack in `UPDATE_ROLLBACK_FAILED`, optionally skipping resources or forcing past every failed one (see [Failed update rollbacks](#failed-update-rollbacks)) |
| `RollbackStack` | Return a stack in `UPDATE_FAILED` to its last stable state, or delete one in `CREATE_FAILED` (see [Paused updates](#paused-updates)) |
| `UpdateTerminationProtection` | - |
| `CreateChangeSet` | Create a change set |
| `DescribeChangeSet` | Get change set details with a computed Add/Modify/Remove resource diff |
| `ExecuteChangeSet` | Apply a change set |
| `DeleteChangeSet` | Delete a change set |
| `ListChangeSets` | List change sets for a stack |
| `DescribeStackEvents` | Get stack creation/update event history |
| `DescribeStackResources` | Get all resources in a stack |
| `ListStackResources` | List resource summaries |
| `GetTemplate` | Retrieve the template body |
| `GetTemplateSummary` | Summarize a template's Parameters, Resources and Transform sections, by StackName, TemplateBody or TemplateURL |
| `ValidateTemplate` | Refuses a body that is no template (see [Template format](#template-format)), a template holding a `null` value (see [Null values](#null-values)), a template whose resources name a logical ID it does not declare in a `DependsOn`, a `Ref`, an `Fn::GetAtt` or an `Fn::Sub` variable, or whose `Outputs` name one in an `Fn::GetAtt`, and a template whose resources depend on each other in a cycle, with the error `CreateStack` gives. A cycle that a resource's `Condition` or an `Fn::If` may open is left to the stack operations, which are given the parameter values. Of a template with a `Transform` only the `DependsOn` targets and the cycles are checked, and of a SAM or `AWS::Include` template none. Otherwise returns success without validating further |
| `ListStacks` | List stacks by status |
| `ListExports` | - |
| `SetStackPolicy` | Store a stack policy given as `StackPolicyBody` or `StackPolicyURL`; only its structure is checked, and the policy is not enforced. `CreateStack` stores its policy and `UpdateStack` applies its policy once the update completes |
| `GetStackPolicy` | Return the stored stack policy as submitted, including for a deleted stack by stack id |
| `DescribeStackResource` | Get a specific stack resource |
| `DescribeOrganizationsAccess` | - |
| `ActivateOrganizationsAccess` | - |
| `CreateStackSet` | Create a stack set from a template |
| `DescribeStackSet` | Get stack set details |
| `ListStackSets` | List stack sets |
| `UpdateStackSet` | Update the stack set and re-apply to existing instances |
| `DeleteStackSet` | Delete an empty stack set |
| `CreateStackInstances` | Provision instances into target accounts/regions |
| `ListStackInstances` | List instances (optionally filtered by account/region) |
| `DescribeStackInstance` | - |
| `DeleteStackInstances` | Remove instances and their resources |
| `ListStackSetOperations` | List operations performed on a stack set |
| `DescribeStackSetOperation` | - |
| `ListStackSetAutoDeploymentTargets` | - |
<!-- floci:actions:end -->

## IAM Enforcement

With IAM enforcement on, each CloudFormation request is checked on the resources it names, from the generated request
resources: a stack by its name or its stack id, at the ARN CloudFormation minted for it
(`stack/<name>/<id>`), and a stack set by its name, at its ARN (`stackset/<name>:<id>`), each found in the caller's
account and Region; a stack or stack set that does not exist yet, as a create names it, is checked with its id open
(`stack/<name>/*`). A stack instance is checked on its stack set in the caller's account, whatever account the
instance is in. An operation whose action has no resource type in the Service Authorization Reference (`ListStacks`,
`ListStackSets`, `ValidateTemplate`, `CreateStackSet`, the Organizations access calls) is checked on `*`, and so is a
request naming its stack by no `StackName` (a change set by its ARN alone, `DescribeStackResources` by
`PhysicalResourceId` alone), the generated data filling the stack from `StackName` only. The
`stackset-target` and `type` resources the reference also lists for the stack instance and stack set update calls are
not checked: no member of those requests gives them.

A request is also checked with the condition keys it names by their own names, from the generated request condition
keys: `cloudformation:ResourceTypes` holds each resource type `CreateStack`, `UpdateStack` and `CreateChangeSet` list
in `ResourceTypes`, so a policy can allow only some types (`ForAllValues:StringLike`) or deny any of them
(`ForAnyValue:StringLike`); a request listing none carries no value for it. The stack is held to the same list: a
template resource of a type `ResourceTypes` leaves out fails the stack when its change set executes, before anything
is provisioned (`ROLLBACK_COMPLETE` for a create, `UPDATE_ROLLBACK_COMPLETE` for an update), as AWS fails a stack
whose list does not include a resource it creates or updates. A name ending in `::*` covers every type under it
(`AWS::*`, `AWS::EC2::*`, `Custom::*`); a resource whose condition is false needs no naming.

A stack operation naming a role in `RoleARN`, and a `CreateStackSet` or `UpdateStackSet` naming one in
`AdministrationRoleARN`, needs a role CloudFormation can assume; one it cannot fails the request with
`ValidationError` "Role <arn> is invalid or cannot be assumed", as AWS's emulator refuses it (in
`src/main/resources/aws/cfn-handler-refusals.json`), before anything changes. The role stays the stack's
for its later operations, as `DescribeStacks` shows in `RoleARN`, until another names one; a change set's role is the
stack's once the change set executes. The call each resource's handler makes to the service behind it
(`sqs:CreateQueue` for an `AWS::SQS::Queue`) is then made as that role's session
(`assumed-role/<role>/AWSCloudFormation`), or, for a stack with no role, as the caller, holding
`cloudformation.amazonaws.com` under `aws:CalledVia`. The calls
decided are the ones Cloud Control API decides, for the resource types and handlers
`src/main/resources/aws/cloudcontrol-handler-requests.json` gives (see [Cloud Control API](cloudcontrol.md)): a
create on the name the resource gets, a name the stack generates for it (`<stack>-<logical id>-<suffix>`) included;
an update in place on the resource; a replacement as a create; a delete, from `DeleteStack`, a failed create's
rollback or an update's cleanup of what it replaced, on the identifier the resource was created with; and the calls
of a rollback itself: the update handler's call that puts a resource back with the properties it had, a resource
whose own update was the one refused included, and the delete of a replacement. A refused call fails the resource
(`CREATE_FAILED`, `UPDATE_FAILED`, `DELETE_FAILED`) and makes nothing, and a refused rollback call leaves the stack
`UPDATE_ROLLBACK_FAILED` for `ContinueUpdateRollback`, with another role or `ResourcesToSkip`. The reason is worded
as CloudFormation words it: `Resource handler returned message: "User: <session> is not authorized to perform:
sqs:createqueue on resource: <arn> because no identity-based policy allows the sqs:createqueue action (Service: Sqs,
Status Code: 403, Request ID: <id>) (SDK Attempt Count: 1)" (RequestToken: <id>, HandlerErrorCode: AccessDenied)`, the
service's name, the shape of its part in parentheses, the status and the spelling of the action following
`src/main/resources/aws/cfn-handler-refusals.json`, which `make cfn-handler-refusals-fetch` vendors from AWS's
emulator of CloudFormation and what AWS's evaluation suite records on AWS. A service the suite records no refusal of
is reported with status 403.

An update in place that changes a resource's `Tags` also makes the tagging calls: one for the tags it adds or gives
another value, checked with them as `aws:RequestTag/<key>` and `aws:TagKeys`, then one for the keys it drops, with
them as `aws:TagKeys` (`sqs:TagQueue` and `sqs:UntagQueue` for a queue). A rollback that puts an applied update back
makes them too, the other way round. The table's `tagging` gives each type's two calls: the tagging permission of the
type's schema whose request takes tags, and the one whose request takes tag keys alone, read from botocore through
`src/main/resources/aws/iam-tag-on-create.json`; a type whose schema says its tags are not updated has none, and
`leftOut` says why for the rest (an SNS topic or a state machine, named by an ARN no format of theirs builds from
their identifier). A refused one is reported as CloudFormation reports a tagging call: `Resource handler returned
message: "Encountered a permissions error performing a tagging operation, please add required tag permissions. See
https://repost.aws/knowledge-center/cloudformation-tagging-permission-error for how to resolve. Resource handler
returned message: "User: <session> is not authorized to perform: sqs:tagqueue ..."" (RequestToken: <id>,
HandlerErrorCode: UnauthorizedTaggingOperation)`. Floci applies a stack's own tags to its nested stacks alone (see
[nested stack tags](#nested-stack-tags)), so a change to them makes no tagging call on its other resources.

Before a stack with no role creates or updates a resource of a type Floci provisions, a nested stack included, the
caller needs `iam:PassRole` on each role the resource's properties hand to its service, as AWS's emulator decides it
(the table's `passRole`): a property whose name, less an `Arn` or `ARN` suffix, ends in `Role` and whose value is the
ARN of a role, eight levels deep at most (`RoleArn` of an `AWS::StepFunctions::StateMachine`, `Targets[].RoleArn` of
an `AWS::Events::Rule`). It is checked with `iam:PassedToService` naming the service the roles go to, where every call
the type's handler makes that passes a role passes it to the same service (`states.amazonaws.com` for a state
machine), read from `src/main/resources/aws/iam-passed-roles.json`, and with none otherwise. A refusal fails the
resource before its provisioner runs, worded with no call's part in parentheses: `Resource handler returned message:
"User: <caller> is not authorized to perform: iam:PassRole on resource: <role> because no identity-based policy allows
the iam:PassRole action" (RequestToken: <id>, HandlerErrorCode: AccessDenied)`; the types the table's `ownWords`
gives, which CloudFormation reports in its own words (a nested stack, an ELB listener certificate and the Access
Analyzer types), report the refusal as it reads. A stack with a role passes the roles as that role, which the emulator
does not decide, and neither does Floci.

The other calls a handler makes only for some requests are not decided, as Cloud Control's are not. Nor are the calls
of a resource type the table gives none for, or those of a stack set's instances, which AWS makes as the stack set's
execution role and Floci deploys without it, as AWS's emulator does: no source names the session those calls are made
under, which a refusal would name.

## StackSets compatibility

StackSets support both `SELF_MANAGED` and the Cloud Launchpad `SERVICE_MANAGED` workflow. `ActivateOrganizationsAccess` requires an Organizations management account with all features enabled and enables trusted access for `stacksets.cloudformation.amazonaws.com`. Service-managed organizational-unit deployment targets are resolved from the caller's actual Organizations state rather than converted into synthetic account IDs. Targeting an OU includes eligible accounts directly in that OU and in all descendant OUs, while excluding the organization management account, matching AWS StackSets targeting semantics. `DescribeStackSet` returns the stack set's ARN as `StackSetARN`, its `Tags` and, for a service-managed stack set, the root and OU ids its instances were created for as `OrganizationalUnitIds`.

With `AutoDeployment` enabled, a service-managed stack set follows its organization. An account created in, invited into or moved under a targeted root or OU gets an instance in every Region of the targets that now cover it, and an account moved out of every target or removed from the organization loses its instances; their stacks stay when `RetainStacksOnAccountRemoval` is set. Account placement changes are reconciled asynchronously, each stack set in its own Region whatever Region the Organizations call was sent to, so Organizations calls do not wait for deployments and deployment failures do not undo completed account changes. A second `CreateStackInstances` for a target already recorded adds its Regions to the earlier ones. Automatic creates and deletes are recorded in `ListStackSetOperations` and `DescribeStackSetOperation`, with their timestamps and success or failure status. An account move that needs no instance changes records no operation. A returning account uses a distinct backing-stack name when its previous name remains occupied; the retained stack is not reassociated.

A template can declare `AWS::CloudFormation::StackSet` with required `StackSetName` and `PermissionModel` properties. Missing or blank values fail resource creation. Floci creates the stack set and an instance in every account, or account under every root and OU, and Region of its `StackInstancesGroup`. An update applies the template, parameters and settings to every instance, deploys to the targets and Regions the template adds, and removes the instances of a target it drops or of a Region it drops from a target it keeps; deleting the resource deletes every instance and then the stack set. `Ref` and `Fn::GetAtt StackSetId` return the stack set id. Resource updates require that original id; deleting a resource whose original id is gone succeeds. Changing `StackSetName` or `PermissionModel` replaces the resource. `UpdateReplacePolicy: Retain` preserves the displaced set; replacement rollback restores the previous identity and removes the replacement. In-place rollback restores the saved configuration, deployment targets and instances. A failed restore keeps its snapshot for `ContinueUpdateRollback`. `AdministrationRoleARN`, `ExecutionRoleName`, `OperationPreferences`, `CallAs` and `ParameterOverrides` are not applied.

`CreateStackInstances` and `UpdateStackSet` execute the backing CloudFormation stacks in each target account. A failed resource can therefore drive the backing stack through rollback and leave the stack instance `INOPERABLE` with detailed status `FAILED`; the StackSet operation is reported as `FAILED` instead of being forced to success.

Operation IDs are recorded and validated. Duplicate IDs return `OperationIdAlreadyExistsException`, missing stack sets return `StackSetNotFoundException`, and missing operation IDs return `OperationNotFoundException`. Invalid targets and request shapes use the CloudFormation query-protocol validation errors. Operations complete locally, so `OperationInProgressException` is only reachable when local operation state actually overlaps; Floci does not inject concurrency failures solely to exercise an error code.

## CloudWatch Logs log groups

`AWS::Logs::LogGroup` creates the group with its `LogGroupClass` (`STANDARD`, `INFREQUENT_ACCESS` or
`DELIVERY`); an omitted or `AWS::NoValue` class is `STANDARD`, and any other value, a blank included,
fails resource creation. The class cannot be updated: an update that keeps the group's name but asks
for another class fails before the retention or tags change, and the stack rolls back. A rename
creates the new group with the class the template declares. `KmsKeyId` is applied when the group is
created; an update associates the key the template declares, or disassociates the current one when the
template drops it, without replacing the group. A key set outside the stack stays when the template
never declared one. When a later resource fails the update, the rollback puts back the retention, KMS
key, tags and deletion protection the group had.

## CloudWatch Logs log streams

`AWS::Logs::LogStream` creates a stream in the required `LogGroupName`. `LogStreamName` is optional;
when omitted, including through `Fn::If` returning `AWS::NoValue`, CloudFormation generates a name
and keeps it across updates. An explicit empty name remains invalid. `Ref` returns the stream name.
The resource has no `Fn::GetAtt` attributes.

Changing either name replaces the stream. The previous stream and its events remain available
until the update commits; a failed stack update restores the previous stream. `UpdateReplacePolicy:
Retain` keeps a displaced stream. Stack deletion removes the current stream and its events, and
tolerates a stream that was already deleted.

## CloudWatch Logs metric filters

`AWS::Logs::MetricFilter` returns the filter name alone for both `Ref` and
`PhysicalResourceId`. Floci stores the log group separately for cleanup, including when names
contain `|`. Mutable updates keep generated names stable.

Changing `FilterName` or `LogGroupName` deletes the old filter before creating the replacement.
This works at the 100-filter group limit without temporarily exceeding the quota. The resource's
DELETE and CREATE events precede its final UPDATE event. The
[recorded AWS observations](cloudwatch-metric-filters-verification.md) also show this ordering
with an already-installed `UpdateReplacePolicy: Retain`. This is specific to metric-filter
replacement, not a change to ordinary stack `DeletionPolicy: Retain`.

Rollback restores the complete prior backing definition, not just its reference. A replacement
recreates the deleted filter and receives a new creation time. Failed restoration keeps its
snapshot for retry; a filter absent before the update remains absent after rollback.
That absence is retained as private nonownership metadata: later stack operations cannot adopt
or delete another filter that reuses the same group and name.
Named creates reject an existing filter rather than adopting it through Logs' upsert API.
If storage fails both the write and its ownership inspection, cleanup reports failure rather
than guessing ownership. The snapshot remains available, but an indeterminate surviving filter
requires operator reconciliation before rollback or deletion can finish.
`DeleteStack` preserves failed-rollback metadata until resource-aware cleanup runs. It removes
confirmed owned restorations or newly created filters whose rollback deletion failed. An
indeterminate outcome keeps the stack in `DELETE_FAILED` with its metadata available for retry.

CFN mutations record `APPLIED`, `NOT_APPLIED`, or `UNKNOWN` while holding the canonical filter
storage lock, including when storage throws after applying a write or delete. Each group/name
address tracks confirmed ownership, nonownership, or uncertainty. A confirmed delete relinquishes
ownership before another creator can enter, so neither rollback nor a later delete retry can
adopt that creator's filter. Unknown outcomes cannot authorize an upsert or deletion of a
surviving row. Confirmed absence permits safe recovery and finishes account-scoped pending
publication cleanup. Older private rollback flags that cannot establish an outcome are treated
conservatively as unknown.
Baseline snapshots containing `logGroupName` and `filterName` are retained as historical metadata,
not replayed as compensation for a new update: that older format could survive a successful
in-place update. Its explicit group/name fields preserve pipe-containing names without ambiguity.
After confirmed absence, a new update creates the requested definition rather than reviving
the stale snapshot.

CloudFormation dimensions use a `[{Key, Value}]` array, not the Logs API's object shape.
CFN model validation precedes mutation, while provider validation (such as parsing a replacement
filter pattern) can fail after deletion and trigger restoration. The CFN schema allows a
256-character metric namespace, but Floci's Logs API validation currently accepts at most 255:
passing model validation does not imply provider acceptance.

## Cognito user pool resource servers

`AWS::Cognito::UserPoolResourceServer` returns its `Identifier` for `Ref`. Changing `Identifier`
or `UserPoolId` replaces the server; changing `Name` or `Scopes` updates it in place. Optional
`Scopes` or individual scope entries can be omitted by `Fn::If` selecting `AWS::NoValue`.
The provisioner keeps the pool and identifier together in private replacement bookkeeping,
so changing only the pool still cleans up the displaced server without changing the `Ref` value.

Replacement rollback and historical cleanup use the shared bounded replacement lifecycle.
Provisioning leaves historical cleanup for a committed update or stack deletion. A failed provision
keeps that debt and its remaining retry budget.
Committed replacements honor `UpdateReplacePolicy: Retain`; failed rollback replacements remain
owed cleanup while their retry budget remains. Exhausted historical records are abandoned across
later updates and stack-delete retries. Historical cleanup is address-based and does not provide
an atomic ownership check against another stack or a direct Cognito API writer reusing the address.

Failed in-place restoration preserves the original name and scopes for a `ContinueUpdateRollback`
retry. Deleting the current server keeps this snapshot if deletion fails.

## SSM parameters

Like AWS's resource handler, `AWS::SSM::Parameter` is created with one `PutParameter` that carries
the template's tags and does not overwrite. A name that already exists outside the stack fails the
resource with `ParameterAlreadyExists`; the stack never overwrites, adopts or deletes that
parameter. Floci applies every property of the resource type: a value that does not match
`AllowedPattern`, or that is longer than its `Tier` allows, fails the resource. An update sends the
same settings, and what it leaves out follows `PutParameter`: a dropped `Description` or
`AllowedPattern` is removed, and a dropped `Tier`, `DataType` or `Policies` keeps the stored one.

An update that keeps `Name` overwrites the parameter. When a later resource fails the update, the
rollback writes the prior value and settings back, as a new SSM version when they changed (the
version history is not rewound, as on AWS), and returns the tags the previous or the failed
template set to their prior values; other tags are left alone. As on AWS, a parameter the update
moved to the advanced tier stays there, and a `DataType` or `Policies` the previous template did
not declare stays as the update left it. Like the handler, the update first checks
that the parameter exists: one deleted outside the stack fails it with `ParameterNotFound` before
anything is written. A rollback that finds the parameter gone fails the same way, leaving the stack
in `UPDATE_ROLLBACK_FAILED`.

Giving `Name` a new value replaces the parameter. The previous parameter stays until the update
commits, and is then deleted unless `UpdateReplacePolicy` is `Retain`; a failed update deletes the
replacement instead. A restore or delete that fails during the rollback leaves the stack in
`UPDATE_ROLLBACK_FAILED`, and `ContinueUpdateRollback` retries it (see
[Failed update rollbacks](#failed-update-rollbacks)). Deleting a parameter that is already gone
counts as deleted. Known differences: removing an explicit `Name` keeps the parameter under that
name, where AWS replaces it with one under a generated name; and an update in place of a parameter
deleted outside the stack ends in `UPDATE_ROLLBACK_COMPLETE`, since nothing was written, where AWS's
rollback repeats the existence check and likely ends in `UPDATE_ROLLBACK_FAILED`.

## Supported Resource Types

Resource types provisioned during `CreateStack` / `UpdateStack` / `DeleteStack`. Each delegates to
the backing service and sets a real physical ID plus the `Ref` / `Fn::GetAtt` attributes used by
cross-resource references.

> Adding a type? See [Adding a CloudFormation Resource Type](https://github.com/floci-io/floci/blob/main/CONTRIBUTING.md#adding-a-cloudformation-resource-type).
> Types live in per-service provisioners under `services/cloudformation/provisioners/`. This table
> is generated from the provisioner inventory by `make docs-sync`; edit that, not the table.

<!-- floci:cfn-types:start -->
| Service | Resource types |
|---|---|
| S3 | `Bucket`, `BucketPolicy` (document stored on the bucket; S3 does not evaluate it) |
| S3 Tables | `TableBucket`, `Namespace` |
| S3 Vectors | `VectorBucket`, `Index` |
| SQS | `Queue`, `QueuePolicy` (accepted; policy not enforced) |
| SNS | `Topic` (`Tags` are applied on create and updated in place, keeping tags added outside the stack), `Subscription`, `TopicPolicy` |
| SES | `ConfigurationSet` (Ref returns the set name; `Tags` and every option property are applied on create and updated in place, a dropped option goes back to its default and only the tag keys the stack declared are removed; `SuppressionOptions.ValidationOptions` is accepted and not stored), `ConfigurationSetEventDestination`, `EmailIdentity` (BYODKIM is not supported by this resource; Easy DKIM DNS attributes use the shared emulator signing zone `dkim.amazonses.com` rather than AWS's region- and identity-specific zone assignment), `ReceiptRule` (stored in an existing SES receipt rule set; Ref and RuleName return the rule name; management plane only, with no inbound mail delivery) |
| DynamoDB | `Table` (`ResourcePolicy` applied on create and update, and detached when an update removes it; the DynamoDB Local backend refuses a declared one. `TimeToLiveSpecification` applied on create and update; to rename an enabled TTL attribute, disable TTL in one update and enable the new attribute in a later one. `KinesisStreamSpecification` applied on create and update, and enabling it has DynamoDB create the `AWSServiceRoleForDynamoDBKinesisDataStreamsReplication` service-linked role where the account has none yet, as a direct `EnableKinesisStreamingDestination` does; with the DynamoDB Local backend, `StreamArn` is checked as on AWS but nothing is forwarded. `SSESpecification` applied on create, not on update; the DynamoDB Local backend keeps no encryption setting. `PointInTimeRecoverySpecification` applied on create and update; the DynamoDB Local backend keeps recovery off. `DeletionProtectionEnabled` applied on create and update; while it is on, the table outlives a stack delete, a rollback, its removal from the template and its replacement, and that delete is reported as `DELETE_FAILED`), `GlobalTable` (`SSESpecification` applied on create, not on update, with the AWS managed key; a replica's own `SSESpecification` is not read. `PointInTimeRecoverySpecification` and `DisassociationProtectionEnabled` applied from the replica in the stack's region. `TableType: Regional` disassociates that replica and keeps the table. `MultiRegionConsistency` and `GlobalTableWitnesses` applied when the table gets its replicas; a global table keeps its consistency mode) |
| Lambda | `Function` (Zip via S3/inline `ZipFile`, Image, and the `hot-reload` bind-mount bucket), `LayerVersion`, `EventSourceMapping` (SQS, Kinesis, DynamoDB Streams; a changed `EventSourceArn`, `StartingPosition`, `StartingPositionTimestamp` or `SelfManagedEventSource` replaces the mapping; `ParallelizationFactor` and `TumblingWindowInSeconds` are ignored), `Version`, `Alias` (also what SAM's `AutoPublishAlias` expands into), `Permission`, `CodeSigningConfig`, `EventInvokeConfig` (also what a SAM function's `EventInvokeConfig` expands into), `MicrovmImage`, `NetworkConnector`, `ResourcePolicy` (full function, version and alias ARNs only, as Lambda takes them; overwrites the target's existing policy, and a rollback puts it back (see [Lambda resource policies](#lambda-resource-policies))), `Url`, `WebFunction` (control plane only; the endpoint domain does not serve requests yet), `WebFunctionEndpoint`, `WebFunctionRevision` (every property is createOnly, so a change mints a new revision). Inline `ZipFile` packages include the `cfn-response` (Node.js) / `cfnresponse` (Python) module AWS injects for that code path, so Solutions-style custom-resource handlers work. |
| Signer | `SigningProfile` (identifiers only; Floci has no Signer API) |
| IAM | `Role`, `User` (template `LoginProfile` is ignored; an API-created login profile is removed on delete), `AccessKey`, `Policy`, `ManagedPolicy`, `InstanceProfile`, `ServiceLinkedRole` |
| Organizations | `Organization`, `OrganizationalUnit`, `Account`, `Policy`, `ResourcePolicy` |
| IAM Identity Center | `Instance` |
| SSM | `Parameter` |
| KMS | `Key` (created with `Description`, `KeyPolicy`, `KeySpec`, `KeyUsage`, `Origin`, `MultiRegion`, `Enabled`, `EnableKeyRotation`, `RotationPeriodInDays`, `PendingWindowInDays` and `Tags`; deleting it, or its stack, schedules the key for deletion after `PendingWindowInDays`, 30 by default; updated in place for `Description`, `KeyPolicy`, `Enabled`, `EnableKeyRotation`, `RotationPeriodInDays` and `Tags`, keeping tags added outside the stack; `RotationPeriodInDays` applies only while `EnableKeyRotation` is true; a template that drops `Description`, `Enabled`, `EnableKeyRotation` or `RotationPeriodInDays` clears the description, enables the key, turns rotation off and sets the period back to 365 days, a dropped `KeyPolicy` keeps the current policy, and one the stack never declared keeps the value set outside it; a rotation change on a key that stays disabled fails, as AWS raises `DisabledException`; a change to `KeySpec`, `KeyUsage`, `Origin` or `MultiRegion` fails the update, as on AWS, and the stack rolls back), `Alias` |
| Secrets Manager | `Secret`, `SecretTargetAttachment` |
| ECR | `PullTimeUpdateExclusion` (`Ref` returns the principal's ARN), `RegistryScanningConfiguration` (one per registry; a delete puts `BASIC` with no rules back), `ReplicationConfiguration` (one per registry; a create fails when the registry has rules already, a delete clears them), `Repository` |
| ECS | `Cluster` (`Tags` are applied on create and updated in place, keeping tags added outside the stack; a create or a replacement under a name that is already taken fails), `TaskDefinition` (`Tags` are applied on create, and an update that changes only them keeps the revision and the tags added outside the stack), `Service` (`Tags` are applied on create and updated in place, keeping tags added outside the stack), `CapacityProvider`, `ClusterCapacityProviderAssociations` |
| EFS | `FileSystem` (metadata only, there is no NFS data plane), `MountTarget` (`SecurityGroups` update in place, every other property replaces), `AccessPoint` (`AccessPointTags` update in place, every other property replaces) |
| EKS | `Cluster` (created with `Name`, `Version`, `RoleArn`, `Tags`, `EncryptionConfig`, `ResourcesVpcConfig`, `Logging`, `AccessConfig`, `UpgradePolicy`, `ComputeConfig`, `StorageConfig` and `KubernetesNetworkConfig.IpFamily`, `ServiceIpv4Cidr` and `ElasticLoadBalancing`, a replacement included; a change to `EncryptionConfig`, `IpFamily` or `ServiceIpv4Cidr` replaces the cluster with the new value applied; `ServiceIpv6Cidr` and `ResourcesVpcConfig.ControlPlaneEgressMode` are accepted and ignored; updated in place for `Tags`, keeping tags added outside the stack, for `Logging`, for `AccessConfig.AuthenticationMode` (a mode cannot be moved back, so a stack update that does so fails, and a stack rollback restores it), for `UpgradePolicy` (a dropped one returns the cluster to `EXTENDED`), for the EKS Auto Mode properties `ComputeConfig`, `StorageConfig` and `KubernetesNetworkConfig.ElasticLoadBalancing` through `UpdateClusterConfig` (a dropped one is read as disabled, a stack update that leaves the three neither all enabled nor all disabled fails as `UpdateClusterConfig` refuses it, and a stack rollback restores the configuration before) and for `ResourcesVpcConfig` endpoint access and `PublicAccessCidrs`; a change to `Name`, `RoleArn`, `EncryptionConfig`, `BootstrapSelfManagedAddons`, `OutpostConfig`, `AccessConfig.BootstrapClusterCreatorAdminPermissions`, `KubernetesNetworkConfig.IpFamily` or `KubernetesNetworkConfig.ServiceIpv4Cidr` replaces the cluster, as the registry marks them create-only, and deletes the old one once the update commits; a change to `Version` is accepted with a warning and not applied, as the stack does not call the emulator's `UpdateClusterVersion` yet; a change to the subnets or security groups of `ResourcesVpcConfig` fails the resource, as the emulator's `UpdateClusterConfig` does not change them), `Nodegroup` (created with `ClusterName`, `NodegroupName`, `NodeRole`, `Subnets` and `Tags`; updated in place for `Tags`, keeping tags added outside the stack; a change to `ClusterName`, `NodegroupName`, `NodeRole`, `Subnets`, `AmiType`, `CapacityType`, `DiskSize`, `InstanceTypes` or `RemoteAccess` replaces the nodegroup, as the registry marks them create-only, and deletes the old one once the update commits; `ScalingConfig`, `Labels`, `Taints`, `UpdateConfig`, `Version`, `ReleaseVersion`, `ForceUpdateEnabled`, `LaunchTemplate`, `NodeRepairConfig` and `WarmPoolConfig` are accepted and not applied, whether changed or dropped, with a warning, as the emulator cannot update a nodegroup in place) |
| EMR | `Cluster` (created through `RunJobFlow`, once it is waiting or running, its master, core and task groups or fleets as `RunJobFlow`'s `InstanceGroups` or `InstanceFleets`; `AdditionalInfo` and `Instances`' `HadoopVersion` are accepted with a warning and not stored; task groups and fleets need unique names; a template that sets the read-only `Id` or `MasterPublicDNS` is refused; updated in place for `AutoTerminationPolicy`, `ManagedScalingPolicy`, `StepConcurrencyLevel`, `VisibleToAllUsers`, `Tags` (keeping tags added outside the stack), `TerminationProtected`, `UnhealthyNodeReplacement`, a core or task group's `InstanceCount` and `AutoScalingPolicy` and a core or task fleet's target capacities, a dropped one taking its default; any other change, within `Instances` included, replaces the cluster and terminates the old one once the update commits; a termination-protected cluster refuses the delete), `InstanceGroupConfig` (a `TASK` group, the one role the reference allows, added through `AddInstanceGroups`; `InstanceCount` and `AutoScalingPolicy` update in place, and a create-only change adds a new group; the delete removes its policy and shrinks it to nothing, as a group cannot be removed from its cluster), `InstanceFleetConfig` (a `TASK` fleet, the one type the reference allows, added through `AddInstanceFleet`; `TargetOnDemandCapacity`, `TargetSpotCapacity`, `InstanceTypeConfigs` and `ResizeSpecifications` update in place through `ModifyInstanceFleet`, and a create-only change adds a new fleet; a rollback puts them back, but not an instance type the update added, which every later `ModifyInstanceFleet` must include, nor resize specifications where the fleet had none, which no request can clear, and dropped configs or resize specifications are kept for the same reason; the delete shrinks the fleet to nothing, as a fleet cannot be removed from its cluster), `Step` (added through `AddJobFlowSteps`, `LogUri` and `EncryptionKeyArn` as its `StepMonitoringConfiguration`; every property is create-only, so a change adds a new step, and a step stays in its cluster's history when deleted, as the schema's delete handler calls nothing), `SecurityConfiguration` (created with `Name`, generated when the template gives none, and the `SecurityConfiguration` JSON, as an object or its text; both are create-only, so any change replaces it and deletes the old one once the update commits, and a change that keeps a template's own `Name` is refused, as for every custom-named resource), `Studio` (created with every property; a template that sets the read-only `Arn`, `StudioId` or `Url` is refused; updated in place through `UpdateStudio` for `Name`, `Description`, `SubnetIds` and `DefaultS3Location`, a dropped setting kept as it is, and for `Tags`, keeping tags added outside the stack; a change to `IdpAuthUrl` or `IdpRelayStateParameterName` is accepted with a warning and not applied, as no Studio API changes them; a rollback puts back the name, description, location and tags, but not subnets an update added, which `UpdateStudio` cannot take away; a change to a create-only property replaces the Studio and deletes the old one once the update commits), `StudioSessionMapping` (`Ref` is `StudioId|IdentityType|IdentityName`, the schema's primary identifier; `SessionPolicyArn` updates in place, and a change to any of the three others replaces the mapping) |
| EMR on EKS | `VirtualCluster` (created with `Name`, `ContainerProvider`, `SecurityConfigurationId`, `SessionEnabled` and `Tags`; a template that sets the read-only `Arn` or `Id` is refused; updated in place for `Tags` alone, which end as the template lists them, any other but an `aws:` one removed; a change to any other property replaces the virtual cluster, as the registry marks them create-only, and terminates the old one once the update commits; an update of a virtual cluster that is terminated or gone fails) |
| EMR Serverless | `Application` (created with every property, `Name` and `Type` included; updated in place through `UpdateApplication` for the settings a template changes, a dropped setting kept as it is but for `InitialCapacity`, which is cleared, and for `Tags`, which end as the template lists them, any other removed; a change to `Name` or `Type` replaces the application and deletes the old one once the update commits; neither an update nor a delete stops a `STARTED` application, so one it refuses fails the resource, as on AWS) |
| RDS | `DBInstance` (starts a real container), `DBCluster` (starts a real container), `DBSubnetGroup` (`Tags` update in place, keeping tags added outside the stack), `DBParameterGroup` (`Parameters` are applied on create, and an update resets the ones the template drops, keeping parameters set outside the stack; a template without `Parameters` resets none; `Tags` update in place, keeping tags added outside the stack), `DBClusterParameterGroup` (`Parameters`, which the template must have, are applied on create, and an update resets the ones the template drops, keeping parameters set or changed outside the stack; `Tags` update in place, keeping tags added outside the stack), `ClusterSnapshot`, `DBProxy`, `DBProxyTargetGroup` |
| Aurora DSQL | `Cluster` |
| ElastiCache | `CacheCluster` (starts a real container; modifying an existing cluster in place is not supported), `ReplicationGroup` (starts a real container; modifying an existing group in place is not supported), `ParameterGroup` (a changed `CacheParameterGroupFamily` replaces the group, but a replication group or cache cluster in the stack keeps the old one, which is then left behind), `SubnetGroup`, `User` (Tags are ignored), `UserGroup` (Tags are ignored), `ServerlessCache` (GetAtt uses the dotted Endpoint.* and ReaderEndpoint.* form) |
| Redshift | `Cluster` (single-node container; Port and non-dev DBName ignored; ManageMasterPassword unsupported), `ClusterParameterGroup`, `ClusterSubnetGroup`, `ClusterSecurityGroup` (accepted; no EC2-Classic security group model), `EventSubscription`, `Integration` (DynamoDB zero-ETL and S3 event integrations; `IntegrationName` and `Tags` update in place, any other change replaces it), `ScheduledAction` (`PauseCluster` and `ResumeCluster` targets; a new `ScheduledActionName` replaces it, every other property updates in place and keeps its value when the template drops it) |
| Redshift Serverless | `Namespace` (Managed admin credentials use Secrets Manager; GetAtt uses the dotted Namespace.* form), `Workgroup` (starts a real container; one workgroup per namespace; capacity, VPC and price-performance settings are stored only; snapshot restore properties are ignored; GetAtt uses the dotted Workgroup.* form) |
| EC2 | `VPC` (`Tags` update in place, keeping tags added outside the stack; deleted on stack teardown; a VPC with dependents outside the stack, including anything still holding a network interface in its subnets (an instance that is not terminated, a NAT gateway that is not deleted or failed, a standalone interface, an interface endpoint), fails the delete with `DependencyViolation`, as on AWS), `Subnet`, `SecurityGroup` (inline `SecurityGroupIngress`/`SecurityGroupEgress` supported; the first inline egress rules replace the default egress, IPv4 and IPv6, which does not come back when they are removed or rolled back; an empty `SecurityGroupEgress` keeps it; `Tags` update in place, keeping tags added outside the stack; a failed stack update puts the rules and tags of a group it changed in place back), `SecurityGroupIngress`, `SecurityGroupEgress` (creating a rule revokes the default egress of a group in the same stack, IPv4 and IPv6, except a default that the stack declares; a rule equal to a default takes it over, as CDK writes with `disableInlineRules`; a group outside the stack keeps its defaults), `InternetGateway`, `EgressOnlyInternetGateway`, `RouteTable`, `SubnetRouteTableAssociation`, `Route` (`InstanceId`, `NetworkInterfaceId` and `TransitGatewayId` are targets, checked as `CreateRoute` checks them: a transit gateway needs an available attachment in the route table's VPC, and is made through the EC2 API, since a stack can't create transit gateways yet), `NatGateway` (a change to the `Secondary*` address properties updates the gateway in place; a change to `AvailabilityZoneAddresses` fails), `EIP`, `Instance` (`Tags` update in place, keeping tags added outside the stack), `LaunchTemplate` (`TagSpecifications` tags the template and updates in place, keeping tags added outside the stack; `VersionDescription` goes on each version the stack makes), `VPCGatewayAttachment`, `VPCEndpoint`, `VPCCidrBlock` (associates a secondary IPv4 `CidrBlock` or an Amazon-provided IPv6 block as `AssociateVpcCidrBlock` does, and disassociates it on delete; a change replaces the association; IPAM and BYOIP properties are ignored, which without another block leaves an association with no block, as `AssociateVpcCidrBlock` does here), `NetworkAcl`, `NetworkAclEntry`, `SubnetNetworkAclAssociation`, `FlowLog` (`Tags` are applied and updated in place, keeping tags added outside the stack; any other change fails, since it needs a replacement), `KeyPair` (a created key's private key is stored in the `SecureString` parameter `/ec2/keypair/<KeyPairId>`, as on AWS, and deleted with the key), `PrefixList` (updated in place; an update that changes `AddressFamily`, or `MaxEntries` together with `Entries`, fails) |
| Elastic Load Balancing v2 | `LoadBalancer`, `TargetGroup`, `Listener` (`Tags` update in place, keeping tags added outside the stack), `ListenerRule` (`Tags` update in place, keeping tags added outside the stack), `ListenerCertificate` (`Certificates` update in place, a `ListenerArn` change replaces it) |
| Auto Scaling | `LaunchConfiguration`, `AutoScalingGroup`, `LifecycleHook`, `ScalingPolicy` |
| Application Auto Scaling | `ScalableTarget` (`ScheduledActions` are accepted and not run; Floci has no scheduled scaling), `ScalingPolicy` |
| Route 53 | `HostedZone`, `RecordSet`, `RecordSetGroup` (written in one change batch, so a record set that cannot be written leaves the zone unchanged; every record set must be in the group's hosted zone), `HealthCheck` |
| Cloud Map | `HttpNamespace`, `PrivateDnsNamespace`, `PublicDnsNamespace`, `Service` |
| API Gateway (v1) | `RestApi` (`Policy` takes the place of a resource policy in the OpenAPI document; a template that drops it clears it, and rollback restores it; `BinaryMediaTypes`, `ApiKeySourceType` and `MinimumCompressionSize` are updated in place, a template that drops one puts its default back, and rollback restores it; with an OpenAPI document, its API key source and compression size take precedence and its binary types join the declared ones), `Resource`, `Authorizer` (created with `Name`, `Type`, `AuthorizerUri`, `IdentitySource`, `AuthorizerResultTtlInSeconds` and `ProviderARNs`; updated in place for those, keeping the id; a template that drops `AuthorizerResultTtlInSeconds`, `IdentitySource` or `ProviderARNs` restores the TTL of 300 and clears the identity source and the pools, a dropped `AuthorizerUri` keeps the current one, and dropping `IdentitySource` from a `TOKEN` or `COGNITO_USER_POOLS` authorizer fails the resource, as AWS requires it there; a change to `RestApiId` replaces the authorizer, as the registry marks it create-only, and deletes the old one once the update commits; `AuthorizerCredentials`, `AuthType` and `IdentityValidationExpression` are not stored), `Method`, `Model`, `RequestValidator`, `Deployment`, `Stage` (created with `RestApiId`, `StageName`, `DeploymentId`, `Description`, `Variables`, `AccessLogSetting`, `MethodSettings`, `ClientCertificateId` and `DocumentationVersion`; updated in place for those settings, keeping other methods and the variables the template never declared, and removing a variable it dropped; a method field dropped from a retained entry keeps its value, as AWS keeps it, and rollback restores the method fields changed by the stack; a template that drops `Description` clears it, and a dropped `DeploymentId` keeps the current one; dropping a previously declared access log member clears it, even if an older deployment ignored it, while members never declared in either template are kept; rollback restores changed log members by API and stage name, including a stage recreated at the same address; stack log writes and undo treat an empty access log object as absent, without changing direct patches or scalar-only updates; settings are stored but do not deliver logs; a change to `RestApiId` or `StageName` replaces the stage, as the registry marks them create-only, and deletes the old one once the update commits unless `UpdateReplacePolicy: Retain` keeps it, a name already taken on the API fails the update; `CacheClusterEnabled`, `CacheClusterSize`, `CanarySetting`, `Tags` and `TracingEnabled` are accepted and not stored), `Account`, `DomainName`, `BasePathMapping`, `GatewayResponse`, `ApiKey`, `ClientCertificate`, `DocumentationPart`, `DocumentationVersion`, `UsagePlan`, `UsagePlanKey` |
| API Gateway v2 | `Api`, `Authorizer`, `Route`, `Integration`, `Stage`, `Deployment`, `DomainName`, `ApiMapping`, `VpcLink` |
| AppSync | `GraphQLApi`, `GraphQLSchema`, `DataSource`, `FunctionConfiguration`, `Resolver`, `ApiKey`. `Ref` on `GraphQLApi` and `ApiKey` returns the ARN, as on AWS. See [AppSync](appsync.md#cloudformation) for `Ref` and `Fn::GetAtt` compared with AWS. |
| AppConfig | `Application`, `Environment` (`Tags` and `DeletionProtectionCheck` are accepted and not stored), `ConfigurationProfile` (`Tags` and `DeletionProtectionCheck` are accepted and not stored), `DeploymentStrategy` (`Tags` are accepted and not stored; `ReplicateTo: SSM_DOCUMENT` writes no SSM document). `Ref` returns the AppConfig ID of each. See [AppConfig](appconfig.md#cloudformation) for updates and replacement. |
| Amplify Hosting | `App`, `Branch`, `Domain`, `Webhook`. `Ref` returns the ARN of each. See [Amplify](amplify.md#cloudformation) for updates. |
| Amplify Gen 3 | `App`, `Environment`, `DomainAssociation`, `IntegrationConfiguration`, `IntegrationConnection`, `NetworkConnector`. `Ref` returns the ARN of each, and the ID of an `IntegrationConnection`. See [Amplify Gen 3](amplifygen3.md#cloudformation) for updates. |
| Amplify UI Builder | `Component`, `Form`, `Theme`. `Ref` returns `<AppId>|<EnvironmentName>|<Id>`. See [Amplify UI Builder](amplifyuibuilder.md#cloudformation). |
| Step Functions | `Activity` (`Ref` and `Arn` return the activity ARN; workers poll it with GetActivityTask as one made by CreateActivity; a change to `Name` or `EncryptionConfiguration` replaces the activity and deletes the old one once the update commits; `Tags` update in place, keeping tags added outside the stack), `StateMachine`, `StateMachineAlias` (`DeploymentPreference` points the alias at its version with all traffic at once, the end state of a deployment: exact for `ALL_AT_ONCE` without `Alarms`; `LINEAR` and `CANARY` take no increments and `Alarms` are not evaluated, which a stack event says), `StateMachineVersion` |
| CodePipeline | `Pipeline`, `CustomActionType`, `Webhook` |
| CodeBuild | `Project`, `SourceCredential` |
| CodeDeploy | `Application`, `DeploymentConfig`, `DeploymentGroup` |
| Batch | `ComputeEnvironment`, `JobQueue`, `JobDefinition` |
| Cognito | `UserPool` (`ProviderURL` is the local issuer of the tokens Floci mints, `<base-url>/<pool id>`; `EnabledMfas` is applied with `SetUserPoolMfaConfig`, as on AWS, and once `SMS_MFA` is on only `MfaConfiguration: OFF` turns it off), `UserPoolClient`, `UserPoolDomain`, `UserPoolGroup`, `UserPoolIdentityProvider` (Ref returns the ProviderName; changing only `ProviderType` is refused, as on AWS, because the name is always the template's and the replacement would need the same address), `UserPoolResourceServer`, `UserPoolUser`, `UserPoolUserToGroupAttachment` |
| Verified Permissions | `PolicyStore`, `PolicyTemplate`, `Policy` |
| ACM | `Certificate` |
| EventBridge | `Rule`, `EventBus`, `EventBusPolicy`, `ApiDestination`, `Archive` (`KmsKeyIdentifier` is ignored), `Connection` (Ref returns the connection name; an update changes the supplied properties in place and a dropped `KmsKeyIdentifier` or `InvocationConnectivityParameters` is cleared, a dropped `Description` stays as it is and an empty one clears it, while renaming it or dropping `AuthorizationType` or `AuthParameters` is refused; `KmsKeyIdentifier` and `InvocationConnectivityParameters` are stored and not applied) |
| EventBridge V2 | `EventBus`, `ResourcePolicy` (Ref returns the bus ARN), `Subscriber` (delivers only to Amazon SQS queues, Amazon SNS topics and AWS Lambda functions) |
| EventBridge Scheduler | `Schedule`, `ScheduleGroup` |
| Managed Workflows for Apache Airflow (MWAA) | `Environment` (created and updated through the Amazon MWAA API, each step waiting for the environment to be `AVAILABLE`, or `PENDING` with customer-managed endpoints, and deleted once it is gone; a new `Name` replaces it) |
| Transfer Family | `Server` (management plane only; Ref returns the server ARN; Arn, ServerId and State attributes supported; AS2 managed egress IPs are not modeled; Domain replacement and IdentityProviderType changes are not supported), `User` (management plane only; Ref returns the user ARN; Arn attribute supported; Policy and PosixProfile are not supported; a ServerId or UserName change replaces the user) |
| Backup | `BackupVault` |
| GuardDuty | `MalwareProtectionPlan` (management plane only: no scan runs, so the plan stays ACTIVE; Ref returns the plan id; a BucketName change is rejected) |
| Pipes | `Pipe` |
| Kinesis | `Stream` |
| Kinesis Data Firehose | `DeliveryStream` (`DeliveryStreamName`, `Tags` and, from an S3 destination, `BucketARN`, `RoleARN`, `Prefix`, `ErrorOutputPrefix`, `CompressionFormat`, `BufferingHints`, `CloudWatchLoggingOptions` and, from an extended S3 destination, `ProcessingConfiguration`, `DynamicPartitioningConfiguration`, `FileExtension` and `CustomTimeZone` are applied; other properties are ignored, and a destination member the template drops on update keeps its stored value, as on AWS) |
| IoT Core | `Authorizer`, `DomainConfiguration` (`ServerCertificates` resolves to a JSON string), `Policy` (deleted after detaching it from its principals; on AWS the delete fails with `DeleteConflictException` while the policy is attached), `Thing`, `TopicRule` |
| CloudFront | `CachePolicy`, `ConnectionGroup`, `Distribution`, `DistributionTenant`, `Function` (`KeyValueStoreAssociations` is ignored), `KeyGroup`, `OriginAccessControl`, `OriginRequestPolicy`, `PublicKey`, `ResponseHeadersPolicy` |
| CloudWatch | `Alarm` (`Tags` are applied on create and updated in place, keeping tags added outside the stack), `CompositeAlarm`, `Dashboard`, `OTelEnrichment` (one per account and Region; Ref returns the account ID; a create while enrichment runs fails with `AlreadyExists`, and a failed update puts the previous filters back), `ResourceMetricsConfiguration` (Ref returns the monitored resource's ARN; a create for an ARN that has a configuration fails with `AlreadyExists`, and a failed update puts the previous metric selections back). Composite alarms have backing definitions with name Ref and Arn GetAtt, rollback, and replacement cleanup. Composite actions are stored only; suppression properties are rejected. |
| CloudWatch Logs | `LogGroup`, `LogStream`, `MetricFilter` |
| CloudWatch Observability Admin | `TelemetryEnrichment` (Ref returns the scope, `ACCOUNT`; starts and stops resource tags for telemetry in the stack's Region) |
| WAFv2 | `IPSet`, `LoggingConfiguration`, `WebACL`, `WebACLAssociation` |
| Config | `ConfigRule` |
| Amazon Bedrock | `ApplicationInferenceProfile` (Ref returns the profile id; InferenceProfileArn and InferenceProfileId are available through GetAtt) |
| Bedrock AgentCore | `Runtime` (Ref returns the AgentRuntimeId; CapacityProviderConfiguration, FilesystemConfigurations, LifecycleConfiguration, PlatformVersion and RequestHeaderConfiguration are accepted and not stored), `RuntimeEndpoint` (Ref returns the endpoint ARN), `Memory` (Ref returns the memory ARN; MemoryStrategies, IndexedKeys, NamespaceKeys and StreamDeliveryResources are accepted and not stored) |
| CloudFormation | `CustomResource`, `Custom::DynamoDBReplica` (applied natively against DynamoDB, not via a provider Lambda), `StackSet`, `WaitCondition` (waits for its `Handle`'s signals, `Count` and `Timeout`; `Data` is available through GetAtt; without a `Handle` it completes at once, as Floci has no `SignalResource`), `WaitConditionHandle` (Ref returns the URL Floci serves for signals, which a container Floci launches can reach), `Stack` (nested stacks), `Custom::*` (Lambda-backed) |
| CloudTrail | `Trail` |
| CDK | `CDK::Metadata` (accepted; no-op) |
<!-- floci:cfn-types:end -->

All other resource types are accepted without error and assigned a synthetic physical ID (with an
`arn:<partition>:stub:::<logicalId>` ARN attribute), so templates with unsupported types still reach
`CREATE_COMPLETE` rather than failing. Nothing is created for such a resource, so each one is
logged at `WARN` and carries a resource status reason saying so, which `DescribeStackEvents`
returns:

```
Resource type AWS::Fake::Thing is not supported by Floci. It was stubbed and nothing was created for it.
```

Set `floci.services.cloudformation.allow-stub-unsupported-resource-types` to `false`
(`FLOCI_SERVICES_CLOUDFORMATION_ALLOW_STUB_UNSUPPORTED_RESOURCE_TYPES=false`) to fail such a
resource instead: it reaches `CREATE_FAILED` and the stack rolls back. Use it in a pipeline that
must not pass over a resource it never got.

## Properties Floci does not apply

A supported resource type can accept a property and not apply it, where AWS would: an
`AWS::S3::Bucket`'s `AccelerateConfiguration`, an `AWS::Lambda::Function`'s `KmsKeyArn`. The stack
still reaches `CREATE_COMPLETE`, so each resource that sets one is logged at `WARN` and carries a
resource status reason naming them, which `DescribeStackEvents` returns on its `CREATE_COMPLETE` or
`UPDATE_COMPLETE` event:

```
Floci does not apply these properties of AWS::S3::Bucket: AccelerateConfiguration, MetricsConfigurations. They were accepted and have no effect.
```

The properties are the ones listed in `src/main/resources/cloudformation/writable-property-gaps.tsv`
(see [Properties and `AWS::NoValue`](#properties-and-awsnovalue)), except those it records as rejected
with a ValidationError, which already fail the resource with an error of their own. A property given
as `AWS::NoValue` is not set, so it is not named.

Set `floci.services.cloudformation.allow-ignored-properties` to `false`
(`FLOCI_SERVICES_CLOUDFORMATION_ALLOW_IGNORED_PROPERTIES=false`) to fail such a resource instead,
before anything is created for it: it reaches `CREATE_FAILED` with the first sentence above as its
reason, and the stack rolls back. Use it in a pipeline that must not pass over a setting that had no
effect. Both apply to stacks; Cloud Control's `CreateResource` provisions the resource without naming
or refusing them.

## SES Email Identities

`AWS::SES::EmailIdentity` provisions an SES identity and supports in-place option updates and
replacement when `EmailIdentity` changes. Change-set previews also mark the replacement and its
`Ref` dependents.

If an update rollback cannot restore the identity snapshot, the stack remains in
`UPDATE_ROLLBACK_FAILED`. `ContinueUpdateRollback` retries the restoration; `UpdateStack` is
rejected until rollback completes. A successful retry permits later updates. `DeleteStack` can
delete the current managed identity without first restoring its snapshot.

Cleanup keeps displaced-identity records while deletion attempts remain. After three cleanup
attempts, an exhausted entry is removed from stack management and a later `DeleteStack` does not
retry it. Committed update cleanup uses the same three-attempt limit.

## EventBridge Scheduler Schedules

`AWS::Scheduler::Schedule` creates a real schedule. `Ref` returns its name and `Fn::GetAtt Arn`
returns its ARN. A group move preserves the name, removes the old group address, and restores the
original configuration if the stack update rolls back.

`Fn::If` values that select `AWS::NoValue` omit optional schedule properties and nested target
or time-window fields. `ScheduleExpression`, `Target`, `FlexibleTimeWindow`, and their required
fields still must be present and valid.

Floci uses its main engine's bounded replacement-cleanup policy for committed updates and
`DeleteStack`: each displaced address has up to three cleanup attempts, and exhausted entries are
dropped. A failed cleanup leaves the first stack deletion in `DELETE_FAILED`, even if the current
schedule was deleted; a later retry does not retry the dropped addresses. Schedules left after
exhausted cleanup require manual deletion through the Scheduler API. A failed current-schedule
delete preserves pending recovery state for a later deletion retry. This is Floci's shared cleanup
policy, not a claim that AWS guarantees three attempts for `DeleteStack`.
`UpdateReplacePolicy: Retain` keeps a name replacement's old schedule, but does not keep a group
move's old address or an orphan created by a failed update.

Schedules are addressed by group and name, as in the Scheduler API. If another client removes a
managed schedule and recreates the same address, an in-place stack update applies the template to
the current schedule there. Stack deletion and replacement cleanup delete the current schedule
at a tracked address, and rollback restores its saved configuration at that address.
A historical cleanup entry with attempts remaining can still affect a new occupant of its
address. Dropping exhausted debt prevents later retries, but does not establish resource ownership.

## EventBridge Event Buses

`AWS::Events::EventBus` creates a real custom EventBridge bus. `Name` is required, `Ref` returns
the bus name, and `Fn::GetAtt` supports `Arn` and `Name`. `Description` and `Tags` are applied when
the bus is created. Rules that reference the bus are removed before stack deletion.

The current implementation supports the `Name`, `EventSourceName`, `Description`, `Tags`, and
`Policy` properties. With `EventSourceName` the resource creates a
[partner event bus](eventbridge.md#partner-event-buses), whose `Name` must equal it, as AWS
requires; a template with a different `Name` fails with `ValidationError`. A partner bus takes no
`Policy` and fails with `ValidationError` when one is given; an `AWS::Events::EventBusPolicy`
on a partner bus fails its stack. AWS treats `Name` and `EventSourceName` as replacement-only, so
dropping `EventSourceName` makes AWS attempt to replace the bus; on `UpdateStack` with the same
`Name`, Floci keeps the bus as it is instead. An `EventSourceName` the template gives is checked as
on creation, so a malformed source, one that differs from `Name`, or one added to a custom bus fails
the update.
`KmsKeyIdentifier`, `DeadLetterConfig`, and `LogConfig` are rejected with `ValidationError`
instead of being silently ignored. AWS models a `Name` change as
resource replacement; Floci currently rejects that update until generic replacement handling is
available. `Policy` is applied when the bus is created. On `UpdateStack` the template's `Tags` are
applied to the same bus in place: a key the stack recorded setting and the new template drops is
removed, and a tag added outside the stack is kept, as on AWS. A bus created before Floci recorded
its tag keys keeps a key an older template dropped. When a later resource fails the update, the
tags the bus had before it are put back. Changing `Description` or `Policy` during `UpdateStack` is
rejected until transactional resource rollback is available; this prevents a failed stack update
from leaving the live bus in the rejected configuration.

## EventBridge rules

`AWS::Events::Rule` reports a rule on the default event bus by its name, and a rule on a custom event
bus as `<event bus name>|<rule name>`, in `Ref` and in `DescribeStackResources`, as AWS's resource
provider for the type does. A bus given by ARN counts by its name when it is in the stack's account,
and keeps its ARN, `<event bus ARN>|<rule name>`, when it is in another account. EventBridge's own
operations take the rule name and the bus separately, so split the value at the `|` before calling
`DescribeRule` or `DeleteRule`. `Fn::GetAtt` still gives `RuleName` and `Arn`. A rule saved by an
earlier Floci keeps its bare name as its id until an update changes the rule. An update that moves a
rule to another bus, or renames it, creates the rule on that bus or under that name and leaves the
old rule where it was.

## EventBridge archives

`AWS::Events::Archive` creates a real archive of the events sent to `SourceArn`, which must be an
existing event bus in the stack's account and region, as `CreateArchive` requires. `ArchiveName` is
optional; when omitted, CloudFormation generates a name and keeps it across updates. `Ref` returns
the archive name and `Fn::GetAtt Arn` the archive ARN. A missing `RetentionDays` stores 0, and an
`EventPattern` object reads back from `DescribeArchive` as a compact JSON string.
`KmsKeyIdentifier` is ignored. A `Description` over 512 characters, an `EventPattern` over 4096, or a
negative `RetentionDays` fails the resource with the `CreateArchive` or `UpdateArchive` validation
message, as on AWS.

Changing `Description`, `EventPattern`, or `RetentionDays` updates the archive in place. A property
removed from the template is not sent, so the archive keeps its previous value, as on AWS. Changing
`SourceArn` or `ArchiveName`, or dropping an explicit `ArchiveName`, replaces the archive: the new
archive is created during the update and the previous one is deleted once the update commits. A
replacement that keeps the same explicit `ArchiveName`, or declares the generated name explicitly,
fails with CloudFormation's custom-named resource error and leaves the archive unchanged. Stack
deletion removes the archive and tolerates one that was already deleted.

## Secrets Manager Target Attachments

`AWS::SecretsManager::SecretTargetAttachment` adds the target's database connection fields to the
referenced secret while preserving credentials and custom fields. `Ref` and `Fn::GetAtt Id` return
the complete secret ARN, only one attachment can own a secret, and deleting the attachment removes
only its managed connection fields.

Supported target types are:

- `AWS::RDS::DBInstance`
- `AWS::RDS::DBCluster`
- `AWS::DocDB::DBInstance`
- `AWS::DocDB::DBCluster`

Redshift clusters, Redshift Serverless namespaces, and DocumentDB Elastic clusters are not supported
as targets. A `SecretId` change is applied in place rather
than reproducing CloudFormation's replacement event sequence; failed changes restore affected secret
data and attachment ownership.

## Organizations

`AWS::Organizations::Organization` uses the stack's calling account as the management account, so
the rest of the stack's Organizations resources are provisioned into that account's organization.
`Fn::GetAtt Org.RootId` is the usual way to root the OU tree in the same template. `Organization` is
the one type in this section where bare `Ref` does not return the resource's own id: per AWS, `Ref`
returns the management account id, while `Fn::GetAtt Org.Id` returns the organization id.

- `OrganizationalUnit` — `ParentId` is create-only per the registry schema, so an update only
  renames the OU in place; the physical id survives, keeping every `Ref` to it valid.
- `Account` — `ParentIds` accepts a single entry and the account is moved there after creation
  (accounts are always created under the root). Because Floci resolves a 12-digit access key id
  straight to an account, `Ref`/`Fn::GetAtt AccountId` yields an id you can immediately use as a
  caller identity against other services. `State` mirrors `Status`, the parameter AWS is retiring
  it in favour of; Floci does not model the `PENDING_ACTIVATION` or `CLOSED` phases that only
  `State` can express.
- `Policy` — `TargetIds` is reconciled on update: targets the template adds are attached and ones
  it drops are detached. Deleting the resource detaches its remaining targets first, since
  `DeletePolicy` refuses while a policy is still attached.
- `ResourcePolicy` — backed by `PutResourcePolicy`, which is create-or-update but applies `Tags`
  only when it creates the policy, so an update converges `Tags` through `TagResource` and
  `UntagResource` on the policy's `rp-` id.

`Fn::GetAtt OrganizationalUnit.Path` and `Fn::GetAtt Account.Paths` return the organization path —
`o-<org>/r-<root>/[ou-<ou>/…]<id>/`. An account has one parent and therefore one path, so the
list-typed `Paths` holds a single entry; read it with `Fn::Select` as you would on AWS.

Deleting the stack removes the resources in dependency order and finally the organization itself.
Deleting a resource that is already gone is tolerated.

## EC2 primary network interface

When CloudFormation launches an `AWS::EC2::Instance`, it uses the interface at
`DeviceIndex` 0. The instance's `NetworkInterfaces` replace the launch template's list.
Set `PrivateIpAddress` on that interface to request an address in its subnet.
To attach an existing interface, specify its `NetworkInterfaceId` instead.
Specify the subnet on the interface. An existing interface supplies its own
security groups. Stack deletion and rollback detach it and preserve its address.
The launch fails with `InvalidParameterCombination` when the instance sets
`SecurityGroupIds` beside its own `NetworkInterfaces`, where `GroupSet` takes the
groups, or beside an existing interface from its launch template. `SecurityGroupIds`
override the groups a launch template puts on a new interface.
Floci reads these settings only when it launches an instance. It does not attach
secondary interfaces or apply the `PrivateIpAddresses` list on this path.

## EC2 instance block devices

When CloudFormation launches an `AWS::EC2::Instance`, it passes `BlockDeviceMappings`
to EC2. You can inspect the attached EBS volumes with `DescribeInstances` and
`DescribeVolumes`. On stack update, a change to `DeleteOnTermination` alone updates the
attachment in place. Other mapping changes, such as a new `VolumeSize`, replace the
instance. EC2 uses the old attachments' flags to delete or retain their volumes.

A change set reports any change to `BlockDeviceMappings` as `Replacement: Conditional` with
`RequiresRecreation: Conditionally`, as AWS does for a changed `VolumeSize`, whether or not the
update then replaces the instance. Resources that read the instance are listed too, with a
`Dynamic` evaluation.

## EC2 instance user data

An update that changes the `UserData` of a running `AWS::EC2::Instance` stops the instance, writes the
new user data and starts it again. When the start fails, the update fails and the instance stays. The
rollback gives it the former user data back and starts it, and `ContinueUpdateRollback` tries that
again where the start still fails. With `DisableRollback`, the next update or `RollbackStack` starts an
instance that did not start. An instance that was stopped before the update, or that its user started
and stopped again since, stays stopped.

## Auto Scaling Launch Configurations

CloudFormation preserves an unchanged launch configuration and replaces it when its resolved
properties change. An unnamed replacement receives a new name; replacing a custom-named
configuration requires a new `LaunchConfigurationName`. The old configuration remains available
until dependent groups switch and the stack update commits. A failed update restores the prior
configuration. `BlockDeviceMappings` and `MetadataOptions` are passed to Auto Scaling.

The shared CloudFormation change detector compares create-only properties using each stack
version's parameters and resource references. This also covers configurations created before
replacement support: unchanged references retain their identity, while added or changed values
or a removed `InstanceId` require replacement. No separate launch-configuration input snapshot
is needed.

Group creation and updates coordinate with launch-configuration deletion, so a concurrent
attachment cannot bypass the in-use check. A configuration already deleted cannot be attached.
Out-of-band deletion remains stack drift; this replacement behavior does not promise automatic
recreation under a missing configuration's former custom name.

## Auto Scaling Launch Template Resolution

`AWS::AutoScaling::AutoScalingGroup` resolves its launch template through any of the shapes AWS
accepts, not only by name:

- `LaunchTemplate` with `LaunchTemplateId` **or** `LaunchTemplateName` (plus an optional `Version`).
  The id and name are distinct lookup keys, so an `lt-` id is matched as an id rather than being
  treated as a name.
- A `Ref` to an in-stack `AWS::EC2::LaunchTemplate`, whose `Ref` returns the `lt-` id and whose
  `Fn::GetAtt LatestVersionNumber` supplies the version.
- `MixedInstancesPolicy` → `LaunchTemplate` → `LaunchTemplateSpecification`, including
  `Overrides[].InstanceType` and `InstancesDistribution` (`OnDemandBaseCapacity`,
  `OnDemandPercentageAboveBaseCapacity`, `SpotAllocationStrategy`). A non-integer where AWS expects
  a number fails the stack rather than being dropped. `Overrides[].WeightedCapacity` is carried
  through as well.

The group also passes `ServiceLinkedRoleARN`, `InstanceMaintenancePolicy`,
`AvailabilityZoneDistribution` and `CapacityReservationSpecification` through to the group, with
the same validation the Auto Scaling API applies. The resource schema requires
`CapacityReservationPreference` on `CapacityReservationSpecification` and `Granularity` on each
`MetricsCollection` entry. `MetricsCollection` enables the listed metrics (an entry naming none
enables all of them), and on `UpdateStack` the group's enabled metrics are
set to exactly what the template lists. Removing the property leaves collection as it was.

## Updates With Nothing to Change

An `UpdateStack` that changes none of the stack's resources and outputs is refused with
`ValidationError` `No updates are to be performed.` and changes nothing, as on AWS. What is compared
is what CloudFormation compares (measured on AWS): of each active resource its `Type`, `Properties`,
`Metadata`, `DeletionPolicy`, `UpdateReplacePolicy` and `UpdatePolicy`, and of each active output its
`Value`, `Description` and `Export`, with whatever does not depend on a resource resolved first:
parameters, mappings, conditions, pseudo parameters, and dynamic references, whose stored value is
compared with the one the stack was deployed with. A literal written as `Fn::Join`, a parameter
written as `Fn::Sub`, or an `Fn::If` whose other branch changed is therefore no change, while a used
mapping value, a used `AWS::SSM::Parameter::Value` parameter whose stored value moved, or a dynamic
reference whose value moved is. A `Ref` or `Fn::GetAtt` of a resource, `Fn::ImportValue` and
`Fn::GetStackOutput` are compared as written. A new `Description`, template `Metadata` or `Rules`,
an unused parameter, mapping or condition, a valid `DependsOn`, a `CreationPolicy`, or an output whose
condition is false is not an update; tags that differ from the stack's are, and a template with a
nested stack is always updated, since its child template is read again. Each new stack update or
change set reads its `AWS::Include` fragments from S3 and applies the SAM transform with the
stack's parameter values. The same comparison decides which resources a change set modifies.

What each dynamic reference resolved to is kept on the stack when an operation completes, as an
HMAC-SHA256 under a random key of the stack's own, so no resolved value is stored. An update that
fails and rolls back keeps the values of the last deployment. A stack set instance whose stack has
nothing to change is left as it is and succeeds, and the change set that found it so is not kept.

For a resource type in the create-only table, the `Replacement` of a modified resource comes from
the resolved values, not the template text. A dynamic reference on either side is compared through
its digest, and a plain value on the other side is digested the same way, so
`{{resolve:ssm:/p}}` holding `hosted` and the literal `hosted` are one value. A reference whose old
value the stack never recorded (a stack persisted before digests were kept) gives no evidence about
the old value: its `Replacement` follows the template text, while the update still converges the
stack and records the digests. A resource whose create-only property reads an attribute that changes
in place gets `Replacement: Conditional`, as on AWS, and `ExecuteChangeSet` replaces it only if
the resolved value changed. A create-only property that reads a resource which may itself be replaced
gets `Conditional` too. A property that cannot be resolved is logged at `WARN` with its
logical id, and the preview falls back to the template text.

A `CreateChangeSet` for such an update is created `FAILED`, `UNAVAILABLE`, with `The submitted
information didn't contain changes. Submit different information to create a change set.`, which is
what the AWS CLI's `deploy` and the CDK read as "no changes".

The CDK then deletes that change set, and before its next deploy deletes it again by name. A
`DeleteChangeSet` for a change set the stack does not have succeeds, as on AWS, whatever the stack's
status, named with its stack or by its ARN alone; a `StackName` that names no stack is still a
`ValidationError`.

## Lambda Stack Updates

Creating a function under a name that already exists fails the resource. Rollback leaves the original function intact.

`AWS::Lambda::Function` resources are reconciled during `UpdateStack` in the same shape as CloudFormation/CDK deployments:

- A no-op redeploy keeps the existing physical function name and does not call Lambda update APIs, so warm containers can be reused.
- Code and mutable configuration changes update the existing function in place.
- Replacement-only changes such as `FunctionName` or `PackageType` changes create a replacement function and remove the old one.
- A changed `DurableConfig` updates the function in place. A `RetentionPeriodInDays` the template leaves out goes back to 14, and a `KMSKeyArn` it leaves out is cleared. Adding or removing `DurableConfig` replaces the function, since Lambda cannot do either in place. A durable function created without `Timeout` gets `min(ExecutionTimeout, 900)`, while an update without it sets 3, as on AWS.
- `LoggingConfig` reaches the function on create and on update, in place. Removing it from the template puts the function back on its defaults: `Text` (`JSON` for a durable function) and `/aws/lambda/<name>`.
- S3-backed code stays linked through `S3Bucket` / `S3Key`, so Lambda's reactive S3 sync continues to work for functions created by CloudFormation or CDK.
- Hot-reload code (`S3Bucket: hot-reload`) is compared by host path: the same path is a no-op, a different path updates the bind mount in place.
- `Tags` are applied when the function is created, including a replacement function. On `UpdateStack` the template's tags are applied and only the keys the previous template set and the new one drops are removed, so a tag added outside the template is kept, as in AWS.

## SAM Web Functions

`AWS::Serverless::WebFunction` with logical ID `App` creates the Lambda Web
Function `App`, revision `AppRevision` and endpoint `AppEndpoint`. Use
`!GetAtt AppEndpoint.DomainName` for the domain name. The endpoint defaults
to `prod` in the home Region and routes all traffic to the new revision.
If you omit `ExecutionRoleArn`, SAM creates `AppRole` with the
`AWSLambdaBasicExecutionRole` managed policy, the one SAM's translator attaches.

Use a packaged `CodeUri` such as `s3://bucket/app.zip` or a map with
`Bucket`, `Key` and optional `Version`. As in SAM, a parameter reference can
supply a map value but not the whole `CodeUri`. Floci does not package local paths
or expand replica Region groups. The transform uses the existing Lambda Web
resources and does not implement all SAM property validation.

## SAM API permissions

As in SAM, each `Api` or `HttpApi` event of a function creates an `AWS::Lambda::Permission` whose `SourceArn` is the
method and path of its route on every stage of the API, a path parameter as `*`. The one for an implicit API's Lambda
authorizer names the API's authorizers.

## SAM function events

As in SAM, an `SNS` event subscribes the function to its `Topic` and creates an `AWS::Lambda::Permission` letting
`sns.amazonaws.com` invoke it from that topic. With `SqsSubscription: true` the topic is subscribed instead to a queue
SAM creates (FIFO when the template's topic is), with a queue policy letting the topic send to it, and the function polls
the queue through an event source mapping (batch size 10); a map names an existing queue by its `QueueArn` and `QueueUrl`.
An `EventBridgeRule` or `CloudWatchEvent` event creates an `AWS::Events::Rule` targeting the function and a permission
letting `events.amazonaws.com` invoke it from that rule. A `Schedule` event creates the same, with its `Schedule` as the
rule's `ScheduleExpression`. The `DeadLetterConfig` of these events names a queue by `Arn`, or with `Type: SQS` has SAM
create one, with a queue policy letting the rule send to it. A `ScheduleV2` event creates an `AWS::Scheduler::Schedule`
and, unless it has a `RoleArn`, the role EventBridge Scheduler invokes the function as, which may also send to the
event's dead-letter queue. The schedule is named after the function and the event, or by CloudFormation with
`OmitName: true`, which deploying one template as several stacks needs.

An `IoTRule` event creates an `AWS::IoT::TopicRule` of its `Sql` whose action is the function, and a permission letting
`iot.amazonaws.com` invoke it from that rule. A `Cognito` event makes the function each `Trigger` in the `LambdaConfig`
of the template's `AWS::Cognito::UserPool` it names by `Ref`, and lets `cognito-idp.amazonaws.com` invoke it from that
user pool; as in SAM, the `Cognito` events of a function share one permission, for the user pool of the last by name. An
`AlexaSkill` event creates only the permission letting `alexa-appkit.amazon.com` invoke the function, for its `SkillId`
where it has one.

The events of a function with `AutoPublishAlias` reach its alias. The principals, source ARNs and policies are the ones
SAM's translator writes, read from its source.

`CloudWatchLogs`, `MSK`, `MQ`, `SelfManagedKafka` and `DocumentDB` events are not expanded: the function is created
without them, and Floci logs a warning that names the event.

## SAM S3 events

As in SAM, an `S3` event adds a notification for each of its `Events` to the `NotificationConfiguration` of its `Bucket`,
which must be a bucket of the same template, and creates an `AWS::Lambda::Permission` letting `s3.amazonaws.com` invoke
the function. The bucket depends on that permission, so a function that refers to its own bucket, in an environment
variable for example, is a circular dependency, as it is on AWS.

## SAM execution roles

The role SAM creates for a function gets the AWS managed policies SAM's translator attaches, read from its source:
`AWSLambdaBasicExecutionRole` (`AWSLambdaBasicDurableExecutionRolePolicy` for a function with `DurableConfig`), the
X-Ray policy of the stack's partition when `Tracing` is set to anything but `Disabled`, and
`AWSLambdaVPCAccessExecutionRole` with a `VpcConfig`, then the function's own `Policies`. An `SQS`, `Kinesis` or
`DynamoDB` event adds the policy SAM gives its type (`AWSLambdaSQSQueueExecutionRole` and so on), as does an `SNS`
event's `SqsSubscription`, so the event source mapping can read its queue or stream when IAM is enforced. A role the
function names in `Role` is left as it is.

## SAM dead-letter queues

A function's `DeadLetterQueue` sets its `DeadLetterConfig` to the `TargetArn` and, on the role SAM creates, adds the
`DeadLetterQueuePolicy` SAM writes: `sqs:SendMessage` on an `SQS` target and `sns:Publish` on an `SNS` one, the
actions SAM's translator gives each type.

## SAM layers

`AWS::Serverless::LayerVersion` expands into `AWS::Lambda::LayerVersion`. Packaged
`ContentUri` values accept an S3 URI (including `?versionId=`) or a `Bucket`/`Key`/
optional `Version` object. Local directories must first be packaged with the SAM CLI.
The transform preserves layer metadata, runtime and architecture compatibility, and
license information. `Ref` returns the published layer version ARN.

As in SAM, the generated logical id changes with the layer definition, while the
default layer name remains the original logical id. References and dependencies
follow the generated resource. Layers default to `DeletionPolicy: Retain`;
`RetentionPolicy: Delete` deletes the published version when the stack is deleted.
An explicit resource `DeletionPolicy` is preserved unless `RetentionPolicy` overrides it.

## SAM published aliases

`AutoPublishAlias` creates a version and points the generated alias at that version's
numeric `Version` attribute. CloudFormation resolves the version before creating the
alias. As in SAM, the version's logical id is `<Function>Version` followed by ten hex digits of a
SHA-1 over the function's code, with its template parameter references resolved (pseudo
parameters such as `${AWS::Region}` stay as written), its `Environment` and `MemorySize` as
written, and its `SnapStart` when it sets an `ApplyOn` other than `None`. By default, then, an
update that changes the code, `Environment` or `MemorySize`, or a parameter the code uses, publishes
a new version and moves the alias to it. A parameter used only in `Environment` or `MemorySize` does
not, and neither does a property outside the hash, such as `Timeout`.

Two optional function properties change the id. Under `AutoPublishAliasAllProperties: true` the
hash covers every property floci gives the function, its code's parameter references resolved as
above, plus its `SnapStart`; those properties differ from the ones SAM generates, so these ids are
floci's own rather than SAM's. An `AutoPublishCodeSha256` that is a string, or a `Ref` to a
parameter holding one, replaces the hash with its first ten characters, under
`AutoPublishAliasAllProperties` too; an empty value leaves the hash in place. As in SAM, a given
`AutoPublishCodeSha256` is also appended to the function's `Description`, after a space, so the
version a new value names publishes even when nothing else changed. The description's parameter
references are resolved first, one that is another intrinsic function is joined with the value by
`Fn::Join`, and a function without a description gets the value alone. An empty
`AutoPublishCodeSha256` appends nothing, but SAM checks the property as written, so a `Ref` to a
parameter holding an empty value still appends it: a description then ends in a space, and a
function without one gets an empty `Description`. `Globals` can set
`AutoPublishAliasAllProperties` and `VersionDeletionPolicy`, but as in SAM not
`AutoPublishCodeSha256` or `VersionDescription`, which fail the transform there. floci does not
honour a resource's `IgnoreGlobals`, so no function can opt out of a `VersionDeletionPolicy` in
`Globals` with it: one without `AutoPublishAlias` fails the transform with
`'VersionDeletionPolicy' requires 'AutoPublishAlias'.`, as it does in SAM when it does not ignore
that global.

A new id publishes a version, and moves the alias to it, only when the function's code or
configuration changed since its last version, or, in floci, also when its `VersionDescription`
differs from that version's description (see below). Otherwise the new version resource takes the
last version and the alias stays where it is, as when an update changes only one of these:

- A change to `SnapStart`: floci does not give the function `SnapStart`.
- Under `AutoPublishAliasAllProperties`, a change to `Tags` or `ReservedConcurrentExecutions`
  only: AWS fails that update with
  `A version for this Lambda function exists ( N ). Modify the function to create a new version.`,
  where floci completes it.

A function whose code is hot-reloaded publishes a version for every new id.

Like SAM, floci gives the version the function's `DeletionPolicy`, else its `VersionDeletionPolicy`
(`Delete` or `Retain`), else `Delete` for a function with a `CapacityProviderConfig` and `Retain`
for any other. So by default the version a new id replaces stays published, and the update reports
it `DELETE_SKIPPED`. With `Delete`, physical version deletion uses Lambda's qualified
`DeleteFunction`: that version is removed while `$LATEST` and other versions remain. An alias
whose primary target is the version makes deletion fail; removing that alias permits a retry.
This uses the native service's existing primary-target check; weighted alias references are not covered.
The same deletion applies to a raw `AWS::Lambda::Version`, template removal and create rollback,
including `RetainExceptOnCreate`. A version whose parent is already absent can be deleted again.
This does not add replacement updates for a version that retains the same logical id.
A `VersionDeletionPolicy` written as an intrinsic function, such as a `Ref` to
a parameter, is copied onto the version unresolved, as SAM copies it. CloudFormation takes
intrinsic functions only in resource properties, outputs, metadata attributes and update policy
attributes, unless a transform such as `AWS::LanguageExtensions` resolves them first, and floci
implements no such transform: it reads any `DeletionPolicy` that is not a plain string as `Delete`
(see [Deletion Policies](#deletion-policies)).

As in SAM, a function's `VersionDescription` becomes its version's `Description`, copied as
written, so an intrinsic function in it is resolved when the version is published. It is not part
of the hash, so a new `VersionDescription` alone keeps the version's id, and CloudFormation can
change a version's `Description` only by replacing the version. AWS fails that update: in 2021,
[SAM issue #2786](https://github.com/aws/serverless-application-model/issues/2786) showed a change
set that modified the version in place, then `Internal Failure` and a rollback. floci completes it
and keeps the version, with the description it was published with, although its change set
reports the version replaced when the description is changed or removed. The next new id then
publishes, with the new description, even if the function has not changed since. On AWS that
update is expected to fail like the `Tags` change above, since
[PublishVersion](https://docs.aws.amazon.com/lambda/latest/api/API_PublishVersion.html) publishes
nothing for a function whose code and configuration have not changed; this is not measured.

Changes made to `$LATEST` outside the stack, including Lambda's reactive S3 sync, do not reach the
alias until an update publishes a new version. Event sources and API integrations still invoke the
function rather than the alias, so they run `$LATEST`.

## RDS Credential Dynamic References

`AWS::RDS::DBInstance` and `AWS::RDS::DBCluster` resolve CloudFormation dynamic
references in `MasterUsername` and `MasterUserPassword` during resource creation:

- `secretsmanager` references support whole secret strings, JSON keys, version stages, and version IDs.
- `ssm` references accept `String` and `StringList` parameters, using either the latest value or an explicit positive version.
- `ssm-secure` references require a `SecureString` parameter and are supported only for `MasterUserPassword`, matching the AWS resource-property allowlist.

Dynamic-reference expansion is currently scoped to these RDS credential properties.

## RDS Associated Roles

`AWS::RDS::DBCluster` and `AWS::RDS::DBInstance` apply `AssociatedRoles` through the same checks as
`AddRoleToDBCluster` / `AddRoleToDBInstance` (see [RDS IAM role associations](rds.md#iam-role-associations)):

- `Fn::If` may select the whole list or a single entry, and `AWS::NoValue` leaves it out. A value that is not a list of roles is a `ValidationError`.
- On create, the roles are associated with the new cluster or instance. A list RDS refuses (a missing `RoleArn`, an instance role without `FeatureName`, or a cluster role named twice) fails the resource, and the new database is deleted again. As in AWS, an instance role or feature the list repeats is skipped, not refused. A renamed instance keeps its predecessor until the new one has its roles.
- On `UpdateStack` (no interruption, as in AWS), a cluster's list is checked first, then the roles the template gained are added, and the roles the previous template declared and the new one drops are removed. A role associated outside the stack is kept while the template leaves it out; declaring it fails the update with `DBClusterRoleAlreadyExists`, as in AWS. If any step of an update is refused, the roles it already added are removed and the ones it removed are put back, so the database matches what the stack still records and a retry starts from there. A rolled-back cluster replacement restores the record of which roles the stack declared.
- An Aurora cluster member (`AWS::RDS::DBInstance` with `DBClusterIdentifier`) cannot carry `AssociatedRoles`: the schema documents the property as not applicable there, since the cluster manages its roles. The resource fails with a `ValidationError` pointing at the cluster's `AssociatedRoles`.

## RDS managed master password

`AWS::RDS::DBCluster` applies `ManageMasterUserPassword` and `MasterUserSecret.KmsKeyId` on create and on `UpdateStack`, as `CreateDBCluster` / `ModifyDBCluster` do. A managed cluster has a Secrets Manager secret that `Fn::GetAtt` reads as `MasterUserSecret.SecretArn`; an update that sets the flag to false, or drops it after the previous template set it to true, turns management off and removes the secret and its attribute, while a stack that never declared it leaves a secret set outside the stack alone. AWS requires a `MasterUserPassword` when an update stops managing the password. Unlike AWS, a rollback does not send `ManageMasterUserPassword` and `MasterUserSecret.KmsKeyId` back, so an update that changed the secret or its key leaves them as set and the rollback ends `UPDATE_ROLLBACK_FAILED`.

## RDS DB subnet groups

`AWS::RDS::DBCluster` and `AWS::RDS::DBInstance` are created in the `DBSubnetGroupName` the template
names, a `Ref` to an `AWS::RDS::DBSubnetGroup` or a group's name, as `CreateDBCluster` and
`CreateDBInstance` place them. `DescribeDBClusters` and `DescribeDBInstances` report that group, and
with `FLOCI_SERVICES_RDS_ENDPOINTS_IN_VPC=true` the endpoints are served in its VPC. A cluster member
is placed with its cluster. Without `DBSubnetGroupName` the database goes in the `default` group.
A group that does not exist fails the resource with the `DBSubnetGroupNotFoundFault` message, and
a change of a cluster's group replaces the cluster into the new group, as the property is
create-only.

## RDS DB instance security groups and encryption

`AWS::RDS::DBInstance` creates the instance with its `VPCSecurityGroups` and `StorageEncrypted`, as
`CreateDBInstance` does, so `DescribeDBInstances` reports the declared groups and the encryption.

- On `UpdateStack`, a changed `VPCSecurityGroups` moves the instance to the new groups in place, as
  in AWS. A cluster member's groups are its cluster's, so an update that changes a member's list
  fails with `InvalidParameterCombination` before the member changes, as RDS refuses that change for
  a member. That includes a change made only through a parameter, or through a group the same
  update replaces. A replaced security group is not rolled back yet, so that last update ends in
  `UPDATE_ROLLBACK_FAILED`. When the previous template declared groups and the new one does not, a
  standalone instance is put on its VPC's default security group, as AWS's handler does; a cluster
  member, or an instance whose VPC has no default group, keeps its groups. While the template never
  declares groups, groups set outside the stack are kept.
- A failed update puts the groups back. The rollback is complete when the update changed nothing
  else Floci applies; a change to the password, IAM authentication, subnet group, CA certificate or
  roles is still reported as not rolled back.
- A failed update of a kept `AWS::RDS::DBCluster` puts back what the update changed in place, as AWS
  sends the previous template's declared values on rollback: the master password, IAM authentication,
  backup and maintenance windows and `DeletionProtection` when that template declared them,
  and always the groups the cluster had (the VPC default if no template declared any),
  `EnableHttpEndpoint`, Serverless v2 scaling the cluster had, and its `AssociatedRoles`: roles the
  update added are removed and roles it removed are associated again. A role that cannot be put back
  leaves the stack in `UPDATE_ROLLBACK_FAILED`. The stack otherwise reaches `UPDATE_ROLLBACK_COMPLETE`. A property the previous template did not declare keeps
  the update's value, and so does scaling the cluster did not have, as AWS sends nothing for them.
  Floci keeps the previous password with the rollback record, as the cluster itself does, and drops
  the record when the update commits.
- `StorageEncrypted` is createOnly, so changing it, including dropping `StorageEncrypted: true`,
  replaces the instance under a new generated name. The old instance is deleted once the update
  commits, or kept, with the replacement deleted, when the update rolls back. An instance with a
  custom `DBInstanceIdentifier` cannot be replaced, so that update fails with a `ValidationError`, as
  in AWS. An instance created before Floci applied `StorageEncrypted` is unencrypted whatever its
  template said, and is replaced only by an update that changes the property. Its first update
  reads the previous value from the previous template, resolved with the parameters that deployment
  had, so a change made only through a parameter replaces it too.
- `KmsKeyId` is still accepted and ignored, so an encrypted instance reports no key.

## ELBv2 target group targets

`AWS::ElasticLoadBalancingV2::TargetGroup` registers its `Targets` once the group is created, as
`RegisterTargets` does, so `DescribeTargetHealth` reports them. A target is its `Id` and its `Port`,
the group's port when it names none, so one instance can be declared on several ports. A Lambda
target has no port and is its function ARN alone.

- On `UpdateStack` (no interruption, as in AWS), the group keeps its ARN. The targets the template
  gains are registered first, then the targets the previous template declared and the new one
  drops are deregistered. A template that drops `Targets` deregisters every target the stack
  declared. A target registered some other way, by `RegisterTargets`, an Auto Scaling group or an
  ECS service, stays registered until a template declares it and a later one drops it. A declared
  target registered with another `AvailabilityZone` is registered again with the declared one.
- A target `RegisterTargets` refuses registers nothing, as it checks every target before it
  registers any. A group the stack had just created for the resource is then deleted again, and a
  group the update kept is left as it was. If deregistering fails after the registration, a kept
  group gets back the registrations it had.
- A failed update deregisters the targets the update registered and registers the ones it
  deregistered again. When the group is gone by then, the rollback fails with
  `TargetGroupNotFound` and leaves the stack in `UPDATE_ROLLBACK_FAILED`. `ContinueUpdateRollback`
  fails the same way until the target group is passed in `ResourcesToSkip` (see
  [Failed update rollbacks](#failed-update-rollbacks)).
- A target group created before Floci registered `Targets` has no targets from its template. The
  first update that changes the group registers the declared targets and deregisters nothing.
- `QuicServerId` is accepted and ignored, as Floci's `RegisterTargets` has no QUIC support.

## ELBv2 listener certificates

`AWS::ElasticLoadBalancingV2::ListenerCertificate` adds its `Certificates` to the listener's
certificate list, as `AddListenerCertificates` does, so `DescribeListenerCertificates` names them and
an HTTPS or TLS listener serves them by SNI. It is how a CDK listener's `addCertificates` gives a
listener certificates beyond its default one. `Ref` returns `<ListenerArn>|<suffix>`: CloudFormation
publishes no format for this resource's identifier, so the format is Floci's.

- On `UpdateStack`, a change to `Certificates` (no interruption, as in AWS) adds the certificates
  the template gains, then removes the ones it drops. A failed update removes the certificates it
  added and adds back the ones it removed.
- A change to `ListenerArn` replaces the resource: the certificates are added to the new listener,
  and removed from the old one once the update commits.
- Deleting the resource removes the certificates it added. One that is also the listener's default
  certificate is refused with `OperationNotPermitted`, as `RemoveListenerCertificates` refuses it.
- A certificate the listener's list already held when the resource declared it, one added outside
  the stack for instance, was not added by the resource: neither dropping it from `Certificates` nor
  deleting the resource takes it off the listener.

## S3 access logging configuration

`AWS::S3::Bucket.LoggingConfiguration` sets the destination bucket, log file prefix and
object key format returned by S3 `GetBucketLogging`. The destination defaults to the source
bucket. An explicit destination must exist in the same account and Region. Templates can
select a simple prefix or a date-partitioned prefix.

Updates apply in place. Removing a previously declared configuration disables logging.
If the template has never declared the property, an update preserves settings applied
directly through S3. A failed stack update restores the previous logging configuration.

## S3 website configuration

`AWS::S3::Bucket.WebsiteConfiguration` makes the bucket a website, as `PutBucketWebsite` does:
`IndexDocument`, `ErrorDocument`, `RedirectAllRequestsTo` and `RoutingRules`. See
[Website Hosting](s3.md#website-hosting) for what the website endpoint serves.

- Updates apply in place. Removing the property from a template that declared it deletes the
  configuration. One set directly through S3 is left alone while the template never declared the
  property. A failed stack update restores the previous configuration.
- An invalid configuration fails the resource before the bucket is created or changed. What the
  resource schema refuses, such as a `Protocol` other than `http` or `https`, a missing
  `RedirectRule` or an unknown key, is reported as
  `Model validation failed (#/WebsiteConfiguration...: <reason>)`, and what S3 refuses, such as a
  configuration without an `IndexDocument`, with the message of `PutBucketWebsite`.
- Floci runs no [pre-deployment validation](#pre-deployment-validation), so a template AWS refuses
  before it provisions anything fails here at the bucket.

## S3 ownership controls

`AWS::S3::Bucket` applies `OwnershipControls` through the same S3 call as
`PutBucketOwnershipControls`, on create and in place on update.

- A malformed rule fails the resource before the bucket is created or changed, and the stack
  rolls back. The resource's status reason gives the first fault found: `OwnershipControls` is
  checked first, then each rule in turn, then whether a rule repeats another, then S3's own check.
- A fault the resource schema defines is reported as
  `Model validation failed (#/OwnershipControls...: <reason>)`: a value of the wrong type
  (`OwnershipControls` or a rule that is not an object, `Rules` that is not a list, an
  `ObjectOwnership` that is a list or an object), a key other than `Rules` on `OwnershipControls`
  or other than `ObjectOwnership` on a rule (`extraneous key [<key>] is not permitted`), or a
  rule listed twice (`array items are not unique`), comparing the rules after intrinsic
  functions such as `Ref` are resolved.
- A rule without `ObjectOwnership`, which S3 requires, fails among that rule's own checks in the
  same form, with `required key [ObjectOwnership] not found`. The schema accepts such a rule, so
  CloudFormation's reason for a template with one can differ.
- What S3 refuses then fails with the message of the `MalformedXML` error that
  `PutBucketOwnershipControls` returns, `The XML you provided was not well-formed or did not
  validate against our published schema.`: no rule, more than one rule, or a mode other than
  `BucketOwnerEnforced`, `BucketOwnerPreferred` or `ObjectWriter`. AWS's published resource
  schema refuses two of these itself, a missing `Rules` (`required key [Rules] not found`) and a
  mode outside the three (its `enum`), so CloudFormation's reason for them may differ.
- An update that removes `OwnershipControls` from a template that declared it deletes the
  controls, as a removed `NotificationConfiguration` is cleared; real AWS's answer for that
  removal is unmeasured. Controls set outside the stack are left alone while neither the previous
  nor the new template declares the property.
- A failed update, including one where a later resource fails, puts back the controls the bucket
  had before the update, with the rest of its configuration (see
  [Failed update rollbacks](#failed-update-rollbacks)).
- Floci's S3 gives a new bucket no ownership controls, so a bucket that never declares the
  property answers `GetBucketOwnershipControls` with `OwnershipControlsNotFoundError`, where AWS
  reports its default, `BucketOwnerEnforced`.

## ECS task definitions

CloudFormation hands an `AWS::ECS::TaskDefinition`'s properties to the ECS resource handler
without template validation, every value as text, and the handler converts each to the type the
resource schema declares (measured). Floci reads them the same way, before anything is registered:

- An integer is a sign and digits once trimmed, within 32 bits (`"+128"`, `" 128"` and `"0128"`
  are 128), and a boolean is `true` or `false` in lower, upper or title case once trimmed
  (`"True"`, `" true"`). A number where text is expected is its text.
- A value that does not convert (`"abc"`, `4.5` or `true` for an integer, `"yes"`, `"tRuE"` or
  `"1"` for a boolean), an object or a list where a scalar is expected, and a scalar where an object
  or a list is expected fail the resource with every violation of the unconverted model, where
  every scalar is text, so an integer or a boolean that converts is listed too:
  `Model validation failed (#/ContainerDefinitions/0/Memory: expected type: Integer, found: String.
  This may occur when a numeric value exceeds 32-bit integer max (2147483647). Consider using
  'number' type or ensure value fits in integer range.` and, on the next line,
  `#/ContainerDefinitions/0/LinuxParameters/Capabilities/Add: expected type: JSONArray, found:
  String)`. At each object its missing required members come first, then its members in the
  schema's order.
- When every value converts, the required members the model lacks fail it:
  `Model validation failed (#/ContainerDefinitions/0: required key [Image] not found)`. Several are
  counted where their paths meet, `Model validation failed (#/ContainerDefinitions: 2 schema
  violations found)`, with a line for each below it.
- A `Ref` to a `CommaDelimitedList` parameter is a list, and a `Ref` to a `String` parameter is text.
- The schema's other constraints (allowed values, patterns, bounds) are not checked. AWS also
  records a warning event for a value that it does not convert itself and the handler does
  (`" 128"`, `"0128"`, `" true"`); Floci does not.

`Volumes` and container `MountPoints` reach the registered ECS task definition and appear in
`DescribeTaskDefinition`. EFS, host and ephemeral volumes use the existing ECS volume models;
host source paths use the same allowlist check as `RegisterTaskDefinition`. Docker, FSx Windows
File Server and S3 Files volume settings survive the describe round trip but have no local mount
backend. EFS uses a local named volume rather than a real NFS data plane.

## Resource model validation

For `AWS::CloudWatch::OTelEnrichment`, `AWS::CloudWatch::ResourceMetricsConfiguration`,
`AWS::ObservabilityAdmin::TelemetryEnrichment`, `AWS::Events::Connection`,
`AWS::SES::ConfigurationSetEventDestination` and the EMR, EMR on EKS and EMR Serverless types, the
resource schema's model validation runs before anything is created or changed, as the resource
handler's does on AWS, and fails with `InvalidRequest`. It checks the members the schema requires,
a string's length and pattern, and a list's size and, where the schema asks for it, that no two of
its items are the same, in the schema validator's words:
`Model validation failed (#/MetricSelections: expected maximum item count: 1, found: 2)`,
`expected minimum item count: 1, found: 0` and `array items are not unique`. Items are compared once
intrinsic functions are resolved. Several violations are counted where their paths meet, a list's
own ahead of its items'. `AWS::ECS::TaskDefinition` checks no list constraint, as described
[above](#ecs-task-definitions).

## Pre-deployment validation

Floci runs none of the pre-deployment validation AWS CloudFormation runs before it provisions
anything, such as the resource existence check (`AWS::EarlyValidation::ResourceExistenceCheck`,
reported as `NAME_CONFLICT_VALIDATION`). Floci behaves as AWS does with `DisableValidation` set:
each resource handler meets the conflict itself. Most handlers then refuse, as an
`AWS::SSM::Parameter` whose name exists does, but after the resources before it were created. An
`AWS::Lambda::ResourcePolicy` that an operation adds over a target that already has a policy
overwrites it. AWS's default validation refuses that operation, and fails a change set at creation,
when it can resolve `ResourceArn` before provisioning: a literal, a parameter or `Fn::Sub`. With
`Fn::GetAtt`, an update of a policy already in the stack, or a replacement, AWS overwrites too.

## Lambda resource policies

`AWS::Lambda::ResourcePolicy` writes the whole resource-based policy of a function, version or alias
with Lambda's `PutResourcePolicy`, which Floci serves to CloudFormation only (see
[Lambda](lambda.md)). It overwrites the target's existing policy, `AWS::Lambda::Permission` grants
included, and a rollback puts that policy back. The document is checked as Lambda checks it, with
Lambda's error codes and messages.

Deviations from AWS:

- Floci runs no [pre-deployment validation](#pre-deployment-validation), so a create or update over
  an existing policy overwrites it, as AWS does with `DisableValidation`. For the same reason an
  unsupported property such as `Tags` is ignored, and a `ResourceArn` outside the registry schema's
  pattern, such as an S3 ARN or a dotted name, fails when the resource is provisioned. AWS refuses
  it in property validation, even with `DisableValidation`.
- A short function name as `ResourceArn` fails the create, as on AWS, but the stack ends
  `ROLLBACK_COMPLETE`. AWS ends `ROLLBACK_FAILED`, since its rollback fails the same way.
- An alias ARN longer than 140 characters is refused with `ValidationException`, as Floci's other
  Lambda APIs refuse it. AWS accepts longer ones.
- A function policy with `Resource` set to `<function>:*` is refused. AWS accepts it. Floci keeps a
  function's statements in one list told apart by `Resource`, where the wildcard would also grant
  every alias and version.
- A document Lambda refuses leaves the target's existing policy in place. After a
  `Policy has syntax errors.` refusal, AWS leaves the target with no policy.
- Every `NotPrincipal` is refused with `Policy has syntax errors.`. AWS answers a number under
  `NotPrincipal` with `Syntax error at position (-1,-1)`.
- A function in another account or partition answers `ResourceNotFoundException`, as Floci's other
  Lambda APIs do. AWS answers `AccessDeniedException`, and `InvalidParameterValueException` for
  another partition.
- A missing alias or version answers AWS's error code with Floci's message.
- A principal that names an account that does not exist is accepted. AWS refuses it.
- The rollback of an in-place update puts back the policy as it was, a grant added outside the stack
  since included. AWS writes back the previous template's document, which drops that grant.
- In a nested stack, the child's policy is committed when the child completes. When a parent
  create, or a parent update that adds the child, fails later, the child is deleted with its policy,
  and the grant the policy overwrote is gone. AWS's validation refuses a child that takes over a
  grant through a literal ARN even when the parent sets `DisableValidation`, so the grant stays. A
  failure later in a parent update that changes an existing child's template ends
  `UPDATE_ROLLBACK_FAILED` with the child's new policy in place, as for any nested stack whose
  template changed (see [nested stack tags](#nested-stack-tags)). AWS updates the child back and
  restores the grant.
- `GetPolicy` reports `"Version": "2012-10-17"` and `"Id": "default"` whatever the document says.
  AWS returns the document's own `Version` and `Id`, and no `Id` when the document has none (see
  [Lambda](lambda.md)).

## Account-Aware Provisioning

Resources provisioned by `CreateStack` / `UpdateStack` land in the **caller's account** namespace
(determined from the request's access key — see [Multi-Account Isolation](../configuration/multi-account.md)).
Deleting the stack removes them from that same account.

Stacks, change sets, and **exports are scoped to the caller account**. `ListExports` returns only the
exports created by that account's stacks, and `Fn::ImportValue` resolves against the same account's
export table — so two accounts can each own an export with the same name without colliding, mirroring
how CloudFormation isolates exports per account and region. This is what lets a multi-account LZA
deployment reuse identical export names across its member accounts.

## Stack Output References (`Fn::GetStackOutput`)

`Fn::GetStackOutput` reads an output of another stack, which needs no `Export`. It is what the CDK
synthesizes for a weak cross-stack reference. The value is read when the consuming resource is created
or updated. Floci follows what CloudFormation does, measured against it, where that departs from the
intrinsic's reference page:

- `StackName` and `OutputName` are required; `Region` defaults to the consuming stack's Region, and
  `RoleArn` names a role in the account that owns the referenced stack. A key the function does not
  define is ignored.
- A parameter value may use any intrinsic function, including a `Ref` or `Fn::GetAtt` to a resource
  of the same stack, `Fn::ImportValue` and another `Fn::GetStackOutput`; it resolves like any property.
  A dynamic reference is not resolved there, one inside an `Fn::Sub` variable map included: the stack
  name reaches DescribeStacks as written and fails its name constraint (`1 validation error detected: Value '{{resolve:ssm:...}}' at 'stackName'
  failed to satisfy constraint: ...`), as on AWS.
- A referenced stack that does not exist fails the resource with DescribeStacks' `ValidationError`
  (`Stack with id X does not exist (Service: AmazonCloudFormation; ...)`), and an output that does not
  exist with `TemplateError: Fn::GetStackOutput references output O from stack S, but this output was
  not found. The output may have been deleted.` The reference never resolves to an empty string.
- A `Region` that is not a Region fails with `TemplateError: Region R in Fn::GetStackOutput is not a
  valid AWS region.`, and one of another partition with `InvalidClientTokenId`, as the call to it does.
- A `RoleArn` that is not an ARN fails with `TemplateError: Invalid RoleArn parameter X in
  Fn::GetStackOutput`. Any other ARN that is not an existing role (a user, a role of another
  partition, a role that does not exist) fails with STS's `AccessDenied`, naming the account's root
  as the caller. On AWS the role is assumed by the stack's execution role, or without one by the
  caller of the stack operation, and the outputs are read with DescribeStacks in a session named
  `GetStackOutput`; the CDK's role trusts the consuming account's execution role. Floci runs stack
  operations under no execution role and keeps no caller for them. With IAM enforcement off, as
  `AssumeRole`, it evaluates neither the role's trust policy nor its permissions. With enforcement on,
  the trust policy has to allow a principal in the consuming account (its root, or any principal of
  it the policy names, such as the CDK's execution role), or STS's `AccessDenied` fails the resource,
  and the role's policies have to allow `cloudformation:DescribeStacks` on the stack, or
  DescribeStacks' `AccessDenied` does (`User: arn:aws:sts::A:assumed-role/R/GetStackOutput is not
  authorized to perform: cloudformation:DescribeStacks on resource: ... because no identity-based
  policy allows the cloudformation:DescribeStacks action`).
- Arguments that are not a map, or that lack `StackName` or `OutputName`, are refused when the stack
  operation is requested, with `ValidationError` `TemplateError: Fn::GetStackOutput requires a map of
  named parameters` or `GetStackOutput: StackName is required`, as on AWS.
- An output whose `Condition` is false is never read, so one naming a stack that does not exist
  leaves the operation complete; like any output whose condition is false, it is not listed.
- It resolves inside an `Fn::Sub` variable map, inside `Fn::Base64` and as a direct `Outputs` value,
  which the reference page lists as not supported yet. An output that cannot be read fails the
  operation once the resources exist, and the stack rolls back. Anywhere in `Conditions`, and inside
  `Fn::ImportValue`, the stack operation is refused when it is requested, with `ValidationError`,
  `AWS::Include` fragments included; in an output's `Export.Name` too, with `Template format error:
  Output O is malformed.  The Name field of Export must not depend on any resources, imported values,
  or Fn::GetAZs.` In a nested stack's template the same rules fail the child's resource with the
  same message when the child is created, and the parent rolls back.

## Template format

As on AWS, a body is read as YAML, of which JSON is a subset, so JSON with a trailing comma or
unquoted keys is still a template. A body that reads as neither is refused by `ValidateTemplate`,
`CreateStack`, `UpdateStack`, `CreateChangeSet` and `GetTemplateSummary`, before anything is
created, with `ValidationError` `Template format error: JSON not well-formed. (line L, column C)`
when it starts with `{` and ends with `}`, and `Template format error: YAML not well-formed. (line
L, column C)` otherwise, at the position where the parser stopped. A body that reads as a scalar or
a list is `Template format error: unsupported structure.`

When a resource's `Metadata` reads another resource through `Ref`, `Fn::GetAtt` or `Fn::Sub`,
Floci creates the referenced resource first and deletes the reader first. These reads count
when checking for a circular dependency. During creation or update, a read inside `Fn::If`
counts only when its branch is selected. During cleanup, Floci also considers the other
branch because a failed update can leave resources from an earlier deployment.

## Attribute types

`AWS::EC2::PrefixList` `Version` and `AWS::Lambda::NetworkConnector` `LatestVersion` remain numeric when used as
another resource's property.
Numeric attributes are rejected in string outputs and `Fn::Join`, `Fn::Sub`,
`Fn::Split`, and `Fn::Base64`, including selected `Fn::If` and `Fn::Select` values.
Literal numbers and Number-parameter references retain their existing string coercion.

## Null values

As on AWS, a template holding a `null` anywhere (JSON `null`, YAML `~` or a key with no value) is
refused when `ValidateTemplate`, `CreateStack`, `UpdateStack` or `CreateChangeSet` is requested,
before anything is created, with `ValidationError` `[<path>] 'null' values are not allowed in
templates`. The path names the first `null` in document order, as AWS's does: below a resource's
`Properties` it says `Type` where `Properties` would be (`[/Resources/Queue/Type/QueueName]`), a
`null` `Properties` is `[/Resources/Queue/Properties]`, list entries are numbered from 0, and an
intrinsic's arguments are part of the path (`[/Resources/Queue/Type/QueueName/Fn::Join/1/1]`).
A template that is null as a whole (`null`, `~`) is refused with `Template format error: At least
one Resources member must be defined.` `CreateStackSet` and `UpdateStackSet` refuse a template
holding a `null` before the stack set keeps it, with the same message followed by the service
exception's details, as on AWS.

## Properties and `AWS::NoValue`

A property, object member or list item given as `!Ref AWS::NoValue`, directly or as the branch an
`Fn::If` picks, is removed before the resource is provisioned, on create, update and change sets,
nested stacks and custom resources included, so it behaves as if the template left it out.

A resource type can accept a writable property from the registry schema and never read it. Those
properties are listed with the reason in `src/main/resources/cloudformation/writable-property-gaps.tsv`,
which Floci also reads to name them in a stack's events (see
[Properties Floci does not apply](#properties-floci-does-not-apply)).
`CfnSchemaCoverageTest` runs in CI against `src/test/resources/cloudformation/schema-surface.tsv`, the
read-only attributes and writable properties of each supported type's registry schema. It fails when a
writable property is neither read nor listed, and when a listed property has started to be read.
`make cfn-property-gaps-sync` adds and deletes those rows from the same scan. A new type needs a row in
`schema-surface.tsv`: `make cfn-schema-surface-sync` regenerates it from AWS's published schemas, and
`cfn-schema-drift.yml` compares it weekly.

A property the previous template declared and the new template drops is cleared on `UpdateStack`,
goes back to its create default, or is kept, on the AppSync resources, the EC2 networking types
(`Subnet`, `InternetGateway`, `RouteTable`, `NatGateway`, `EIP`, `PrefixList`), an
`AWS::ApiGatewayV2::Stage`, `Route` and `Authorizer`, an `AWS::EC2::Instance`, an `AWS::ECS::Service`, an
`AWS::Lambda::Alias`, an `AWS::SecretsManager::Secret`, an `AWS::Cognito::UserPoolGroup`, an
`AWS::CloudTrail::Trail` and an `AWS::KMS::Key`. Kept: required members (`AuthenticationType`, `Type`, a function's
`DataSourceName`, a `Route`'s `RouteKey`, an authorizer's `Name` and `AuthorizerType`), a data source's
and a function's `Name`,
an API key's `Expires`, a GraphQL API's `ApiType` and `Visibility`, a UNIT resolver's `DataSourceName`,
a `NatGateway`'s `PrivateIpAddress`, a `PrefixList`'s `MaxEntries`, a `Stage`'s `StageName` and an
`Instance`'s `SecurityGroupIds` and `NetworkInterfaces`. Dropping `LaunchTemplate` replaces the instance
if it changes any block device mapping setting other than `DeleteOnTermination`. A change to
`DeleteOnTermination` alone applies in place. When the instance is kept, the instance type and
`MetadataOptions` members the template supplied return to their defaults, and the instance profile
it supplied is disassociated. A service's `TaskDefinition`,
`NetworkConfiguration`, `ServiceName`, `LaunchType`, `LoadBalancers`, `CapacityProviderStrategy`,
`ServiceRegistries`, `EnableExecuteCommand`, `EnableECSManagedTags`, `PropagateTags` and
`HealthCheckGracePeriodSeconds` are kept, and so is its `DesiredCount`: an update that leaves it out does not send it,
so the stored count stays, while a new service without one starts at 1. A service's dropped
`DeploymentConfiguration` is cleared, and dropped `Tags` lose only the keys the stack wrote. An empty
`CapacityProviderStrategy` or `ServiceRegistries` in the
template clears it; a failed stabilisation puts the prior values back, and a deployment configuration
the service did not have goes back to none. A `Stage`'s dropped `StageVariables` become empty. A `Route`'s
dropped `Target` and `AuthorizerId`, and an `Authorizer`'s dropped `AuthorizerUri`,
`AuthorizerPayloadFormatVersion`, `JwtConfiguration`, `AuthorizerResultTtlInSeconds` and
`EnableSimpleResponses`, read back absent, as on a create without them. A dropped `AuthorizerId` is kept
while the route's authorization type stays `JWT` or `CUSTOM`. An `Instance`'s dropped `UserData` is
cleared: a running instance is stopped for the rewrite and started again, and a stopped one stays stopped.
An `Alias`'s, a `Secret`'s and a `UserPoolGroup`'s dropped `Description` and a `Trail`'s dropped
`S3KeyPrefix` are cleared. A dropped `RoutingConfig` removes the alias weights. A key's dropped `Description` is cleared, its dropped `Enabled` enables it and its dropped
`EnableKeyRotation` turns rotation off; its dropped `RotationPeriodInDays` goes back to 365 days; a dropped `KeyPolicy` keeps the policy. The other members of
those five types are kept or create-only when dropped, as the drop policy table lists them, except a
`Secret`'s `Tags`, which every update drives to the template.
An update that drops a `PrefixList`'s `AddressFamily` or `PrefixListName`, or a `Route`'s or
`Authorizer`'s `ApiId`, fails. Create-only members are not cleared either.
A property the stack never declared keeps the value set outside it, with these exceptions, which every
update drives to the template: a GraphQL API's `Tags` and `EnvironmentVariables`, a Secret's `Tags`, a
Lambda alias's `RoutingConfig`, a `Route`'s `AuthorizationScopes` and an `Authorizer`'s
`IdentitySource`. The table says so on those rows. The three `NatGateway` `Secondary*` properties count as one
address set: when the new or the previous template declares any of them, an update brings all three
to the template.

`src/test/resources/cloudformation/drop-policy.tsv` lists what a drop does to each property, and
`CfnSchemaCoverageTest` keeps the list complete. Other services follow
[#6606](https://github.com/floci-io/floci/issues/6606).

RDS follows it too: an update that changes an RDS `ClusterSnapshot`'s `DBClusterIdentifier` or
`DBClusterSnapshotIdentifier` replaces the snapshot, as AWS does: a new snapshot is taken and the old one is deleted when the update commits. A changed `Tags` updates the snapshot's tags in place.

A type whose provisioner arm does not read the engine's property changes (`ctx.changes`) needs a row
with a reason in `src/test/resources/cloudformation/change-exempt.tsv`, and `CfnSchemaCoverageTest`
fails without it. A type that moves onto the changes must delete its row.

When a later resource fails the update, the rollback puts each AppSync API, data source, function, resolver and API key that the update changed in
place back to the members it had, including the ones the update cleared. An API that had no
`AdditionalAuthenticationProviders` gets an empty list back, and an API key's `Expires` is sent again
only when the update changed it, so one now less than a day away fails the rollback and the key stays as the update left it. A `GraphQLSchema`
and a replaced AppSync resource (a changed `ApiId`, name, `TypeName` or `FieldName`) are not rolled back
and end the stack in `UPDATE_ROLLBACK_FAILED`.

## Template URLs

A `TemplateURL` names an object in Floci's S3, virtual-hosted or path-style. As on AWS, one whose
bucket or object does not exist is refused by `ValidateTemplate`, `CreateStack` and
`GetTemplateSummary` alike, with `ValidationError` `S3 error: The specified bucket does not exist`
or `S3 object does not exist. Bucket: <bucket>, Key: <key>. Error: NoSuchKey`. AWS also refuses a
URL that is not an S3 one (`TemplateURL must be a supported URL.`); Floci reads any host as S3, so
the URL can name Floci by whatever host reaches it.

## Template Parameters

Parameters passed to `CreateStack` / `UpdateStack` (and echoed back by `DescribeStacks`) are resolved
before provisioning:

- **`String`, `Number`, `CommaDelimitedList`, and `List<...>`** parameter types are accepted and
  substituted into resource properties via `Ref`. Where a property takes a list (a Lambda function's
  `Layers` or `Architectures`, a layer's `CompatibleRuntimes` or `CompatibleArchitectures`, a queue
  policy's `Queues`), a `Ref` to a `CommaDelimitedList`, `List<...>` or SSM list parameter is a list,
  and a literal string, a `Ref` to a `String` or `Number` parameter, `Fn::Select`, `Fn::Join`,
  `Fn::Sub`, `Fn::Base64`, a pseudo-parameter but `AWS::NotificationARNs`, and an `Fn::If` choosing one
  of these are refused as a string:
  `Property [Architectures] expected type: JSONArray, found: String`.
- **`AWS::SSM::Parameter::Value<String>`-typed parameters** are resolved at deploy time: the value the
  caller supplies is treated as an SSM parameter *name*, and floci substitutes the current value of
  that SSM parameter into the template. This is the pattern CDK uses to pull bootstrap values (image
  tags, bucket names) from Parameter Store.
- **`AWS::SSM::Parameter::Value<List<String>>`, `<CommaDelimitedList>` and `<List<...>>`** parameters
  are read the same way, and a `Ref` to one is the stored list, each member trimmed: a `StringList` of
  `a.example, b.example` is `["a.example", "b.example"]`. A missing parameter fails the stack with
  `Unable to fetch parameters [...] from parameter store for this account`. Known differences: AWS
  refuses a `String` parameter read as a list form, and a `StringList` read as `Value<String>`
  (`Types for SSM parameters [...] defined in CFN template and SSM are incompatible`), and checks
  that each member of an AWS-specific list form exists; floci does neither.
- `AWS::SSM::Parameter::Name` and the other `AWS::SSM::Parameter::Value<...>` typed parameters are
  **not yet** resolved — they are passed through as their literal input.
- **A declared parameter needs a value.** One that the request gives no value and the template no
  `Default` fails `CreateStack`, `UpdateStack` and `CreateChangeSet` with `ValidationError`
  `Parameters: [Env] must have values`, naming each such parameter, before anything changes. An
  empty value counts as a value. An update does not carry values over: set `UsePreviousValue` to
  keep the deployed one. `UsePreviousValue` on a parameter that has no deployed value passes none.
  The values are checked before the template's dependency checks (a cycle, an unresolved
  dependency, a malformed condition), which read them, so a template with a cycle and a missing
  value gets this error. A request for a stack that does not exist, cannot be updated, or already
  exists gets that stack error instead of this one; a dependency error still comes before the
  stack error. The same check
  refuses `CreateStackSet` and `UpdateStackSet`, and fails a nested stack's resource whose
  `Parameters` leave a child parameter without a value. A parameter that an `AWS::Include` defines
  is not checked, nor is any parameter in a section that carries an `AWS::Include` of its own.

The `AWS::SSM::Parameter` **resource** type exposes `Value`, `Type`, `Name`, and `Arn` attributes through
`Ref` / `Fn::GetAtt` so downstream resources can consume a parameter the same stack creates.
`Tags` are applied when the parameter is created. On `UpdateStack` the template's tags are applied and
only the keys the previous template set and the new one drops are removed, so a tag added outside the
template is kept, as in AWS.

## AWS::Include (`Fn::Transform`)

`Fn::Transform` with `Name: AWS::Include` splices the YAML/JSON snippet at `Parameters.Location`
into its enclosing mapping before any other intrinsic resolves, on both `CreateStack`/`UpdateStack`
and the `CreateChangeSet` preview. `Location` must be an `s3://bucket/key` URI: the template
CloudFormation itself receives always carries one, because `aws cloudformation package` rewrites
every local path before a stack ever sees it. A `Location` that is not `s3://` fails the stack with
a `ValidationError` naming it, rather than silently dropping the include. A `Location` that is a
well-formed `s3://` URI but cannot be read (the bucket or key does not exist) fails the stack with
the underlying S3 error naming it, for example `NoSuchKey` at HTTP 404, instead of a
`ValidationError`, since that error is what S3 itself already reports and floci has no more specific
answer to give.

`CreateChangeSet` stores the expanded snippet with the change set. `DescribeChangeSet` and
`ExecuteChangeSet` use that copy even if the S3 object is overwritten or deleted. Create a new
change set to pick up an edited snippet. With `UsePreviousTemplate`, Floci reads the snippet
from S3 when it creates the new change set from the stack's original template. If Floci cannot
read the snippet at creation, the change set reports `FAILED` and gives the reason in `StatusReason`.

A snippet may not itself use `AWS::Include`; nesting is rejected rather than expanded or looped.
`Location` must be a plain string; a `Ref` or another intrinsic in its place is rejected, naming
the rejected node, rather than resolved.

Two known deviations from AWS:

- The snippet is parsed with floci's CloudFormation-aware YAML parser, so it accepts CloudFormation
  YAML short tags (`!Ref`, `!Sub`, ...) where AWS's own `AWS::Include` documentation says a snippet
  does not.
- AWS's own `Fn::Transform` documentation shows a `Location` written as an intrinsic function (its
  example uses `Ref`) and describes it as accepted; floci does not resolve one and rejects the
  template instead. This deviation comes from reading AWS's documentation, not from a request
  measured against a real account.

`CAPABILITY_AUTO_EXPAND` is not one of them. floci requires no capability for a template that
declares `AWS::Include`, and neither does AWS on the change-set path: a `CreateChangeSet` carrying
an embedded `Fn::Transform`/`AWS::Include` was accepted against a real account with
`CAPABILITY_IAM` alone. The `CreateStack` path was not measured.

`GetTemplateSummary` does not expand the include: it reports `AWS::Include` in the template's
`Transform`/`DeclaredTransforms` and neither fetches nor validates the snippet, matching AWS.
`GetTemplate` accepts `TemplateStage` (`Original`, the default, or `Processed`) and validates it
against that enum, rejecting anything else with a `ValidationError` naming the value, matching AWS.
`Original` returns the template exactly as submitted, `Fn::Transform` node and all. `Processed`
returns the merged and SAM-expanded tree, the same one a `CreateChangeSet` preview diffs against.
With `ChangeSetName` (a name with `StackName`, or the change set's ARN alone) it returns that change
set's template instead of the stack's: `Original` is the body the change set was created from and
`Processed` the one its execution deploys, recorded when the change set is created, so a later change
to an included S3 snippet or an SSM parameter does not alter it. A change set that failed to create
offers only `Original`.

floci expands neither `AWS::LanguageExtensions`, nor a third-party macro, nor the top-level
`Transform: {Name: AWS::Include, Parameters: {Location: ...}}` form. A template carrying only one of
those three keeps `Processed` equal to `Original`, byte for byte.

`Processed` differs from `Original` when an embedded `Fn::Transform` merges a snippet or a SAM
transform expands the template. `SamTransformProcessor` removes the whole `Transform` section,
so a macro declared alongside SAM is also absent from `Processed`.

Real AWS's answer for these shapes is unmeasured, co-declared with SAM or not. `StagesAvailable`
always lists both stages, matching AWS.

## Resource dependencies

Each name in `DependsOn`, whether supplied as a string or in a list, must identify
a resource in the template after its transforms run. An undefined name raises
`ValidationError` even when an update changes only `DependsOn` in a SAM template or
an `AWS::Include` snippet. A parameter with the same name does not satisfy the dependency.
When an update removes two resources, Floci uses their dependencies in the previous template
to delete the dependent resource first. This also applies when an earlier update added the
dependency between two existing resources.
[CloudFormation DependsOn attribute](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-attribute-dependson.html)

## Depending on a SAM REST API stage

A base path mapping can set its `Stage` property to `!Ref MyApi.Stage` for an
explicit `AWS::Serverless::Api` named `MyApi`. This returns the stage name and
lets CloudFormation create the stage before the mapping. `!Ref MyApi.Deployment`
returns the id of the deployment SAM generates for `MyApi`, so another
`AWS::ApiGateway::Stage` can be created on it.

For an `AWS::Serverless::Api` with an alphanumeric literal `StageName`, use
`<ApiLogicalId><StageName>Stage` in `DependsOn`. For example, a base path mapping
with `DependsOn: MyApiGammaStage` waits for the `Gamma` stage of `MyApi`.
Floci resolves this dependency to `MyApiStage`, the logical ID in its processed
template. A resource declared under that name in the input template takes precedence.
If two APIs generate the same SAM stage logical ID and the input template declares no
resource under that ID, using it in `DependsOn` returns `ValidationError`.
[AWS SAM generated resources](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-specification-generated-resources-api.html)

## REST API stage names

An `AWS::ApiGateway::Stage` whose name the API already has fails with `Resource of type
'AWS::ApiGateway::Stage' with identifier 'RestApiId: <id> StageName: <name>' already exists.`, in a new
stack as in an update, whether the stage was made outside the stack or by the `StageName` of an
`AWS::ApiGateway::Deployment`. The rollback leaves that stage as it was.

The `StageName` of an `AWS::ApiGateway::Deployment` points a stage the API already has at the new
deployment, as `CreateDeployment` does. The `Description`, `Variables`, `ClientCertificateId` and
`DocumentationVersion` in `StageDescription` replace the stage's; its other settings stay.

## SAM HTTP API stages

The `StageName` of an `AWS::Serverless::HttpApi` names the stage SAM generates, so `StageName: prod`
serves the API under `/prod`. Without one the stage is `$default`, served at the root. As in SAM,
`StageName` is not accepted in `Globals.HttpApi`.

`!Ref MyHttpApi.Stage` returns the stage name. `DependsOn` accepts the logical ID SAM gives the stage:
`MyHttpApiApiGatewayDefaultStage` for `$default`, `MyHttpApiProdStage` for an alphanumeric literal such
as `Prod`, and `MyHttpApiStage` for an intrinsic. Floci resolves each to `MyHttpApiApiDefaultStage`, the
logical ID in its processed template, whatever the stage is named.
[AWS SAM generated resources](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-specification-generated-resources-httpapi.html)

An update that changes the `StageName` of an `AWS::ApiGatewayV2::Stage`, declared or generated, creates
the new stage and deletes the old one once the update commits. A new `ApiId` under the same name fails the
update.

A stage whose name the API already has, made outside the stack, fails with `Stage already exists`, in a new
stack as in an update, and the rollback leaves that stage as it was.

A stage removed from the template is deleted once the update commits, and one a failed update created is
deleted by the rollback; `DeletionPolicy: Retain` keeps a removed stage. Deleting the stack deletes its
stages too, even when their API belongs to another stack.

A new stage whose `StageName` resolves to `AWS::NoValue` fails, on an HTTP API as well: SAM passes an
intrinsic on without reading it, and `AWS::ApiGatewayV2::Stage` requires the name. Use `$default` instead
of `AWS::NoValue` in the condition.

## SAM HTTP API CORS

The `CorsConfiguration` of an `AWS::Serverless::HttpApi`, on the resource or in `Globals.HttpApi`, sets the
API's CORS configuration, which answers preflights and adds the CORS headers to responses
([API Gateway](api-gateway.md)). `true` allows every origin. The object form takes `AllowOrigins`,
`AllowMethods`, `AllowHeaders`, `ExposeHeaders`, `MaxAge` and `AllowCredentials`, with intrinsic functions
as values. As in SAM, a property set here wins over the same one in the `x-amazon-apigateway-cors` of the
`DefinitionBody`, and only a literal `AllowCredentials: true` turns credentials on.

Floci refuses what SAM refuses: `CorsConfiguration` with `DefinitionUri` or with a `DefinitionBody` that is
not OpenAPI 3, an unknown property, a string, and `AllowCredentials: true` with `AllowOrigins: ['*']`.
[AWS SAM HttpApiCorsConfiguration](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/sam-property-httpapi-httpapicorsconfiguration.html)

Three differences remain:

- The processed template carries the configuration in the API's `CorsConfiguration`, where SAM writes
  `x-amazon-apigateway-cors` into the `Body`.
- An intrinsic function as the whole value of `AllowOrigins` sets the origins. SAM puts it in place of the
  whole configuration and drops the other properties, so list the origins and use the function in the list.
- A `Body` or `DefinitionBody` that declares `x-amazon-apigateway-cors` without a `CorsConfiguration` beside
  it gets no CORS configuration from CloudFormation.

## Explicit SAM REST API authentication

`AWS::Serverless::Api.Auth` supports `DefaultAuthorizer: AWS_IAM` and the boolean
`ApiKeyRequired` with an inline Swagger 2.0 or OpenAPI 3.0 `DefinitionBody`. The transform
adds the corresponding security schemes and operation requirements. API Gateway imports
these as `authorizationType: AWS_IAM` and `apiKeyRequired: true`: invocation requires both
a valid SigV4 signature and an enabled API key associated with the invoked stage when both
controls are selected. Existing operation requirements are preserved. When a default applies
to OpenAPI 3, SAM replaces the entire `components.securitySchemes` map with its
`securityDefinitions` plus generated defaults, then removes `securityDefinitions`. Inline
schemes absent from that map are dropped, including schemes without an authorizer. Other
components are preserved. Swagger 2 keeps its custom schemes. Defaults are selected by the SAM names
`AWS_IAM` and `api_key`; an existing scheme with another name does not suppress either default.
As in SAM, the defaults are added to each operation's own `security`, inside each branch of
an `Fn::If` written around a path or an operation, skipping an `AWS::NoValue` branch. A
nested `Fn::If` around an operation is left as written, without the defaults, as SAM leaves
it.
Root-level `security` stays in the document as written and is not copied into operations,
and an `Auth` that selects no default, such as `ApiKeyRequired: false` alone, leaves the
operation requirements unchanged. For inline OpenAPI 3 documents, non-empty
`securityDefinitions` replace `components.securitySchemes` and are removed even when
`Auth` is absent, empty, or selects no default. Empty or absent definitions do not replace
existing schemes. Swagger documents retain their definitions. floci's REST importer still applies root-level `security` to an
operation that has none of its own, which API Gateway does not. As in SAM, any non-empty
`Auth`, even one that selects no default, needs a Swagger or OpenAPI 3 `DefinitionBody`
whose `paths` entries, and the branches of an `Fn::If` around one, are objects, so a body or
a `paths` map written as an `Fn::If` is rejected.

Other `Auth` properties, custom default authorizers and external definitions are rejected.
When a default applies, so are unresolved or malformed security requirements, method
override markers, a nested `Fn::If` around a path item, a body or security
scheme map written as an intrinsic function, an `AWS_IAM` or `api_key` scheme that contains
one, and a body that declares both `swagger` and `openapi`. Existing
custom schemes retained by the transform remain subject to API Gateway's importer and
invocation support; preserving them does not implement another authentication protocol. The
importer rejects multiple authorizer or IAM requirements, including a defined custom authorizer alongside the
generated IAM default, with `BadRequestException`. API-key requirements can accompany
one authorizer or IAM requirement. The transform
preserves integration credentials, Lambda permissions and inline resource policies.
Preserving a policy does not enforce it: API Gateway's documented IAM identity-policy and
resource-policy evaluation limitation still applies. This support does not establish
`execute-api:Invoke` authorization-policy fidelity.

## Conditions

Template `Conditions` are evaluated before provisioning. A resource whose `Condition` evaluates to
**false is skipped** — it is never provisioned, does not appear in `DescribeStackResources`, and its
`Ref` / `Fn::GetAtt` are not required to resolve. This matches CloudFormation and is required for the
condition-heavy templates CDK and LZA emit.

The operands of `Fn::Equals` are resolved as resource property values are, so `Ref` to a parameter
or a pseudo parameter (`AWS::StackName` and `AWS::StackId` included) and `Fn::FindInMap`, the
functions CloudFormation supports there, work inside a condition. The dependency check a create runs
before the stack exists sees the `AWS::StackId` the stack is then given. An operand Floci cannot
resolve compares as an empty string. `AWS::NotificationARNs` is the empty list everywhere, as
Floci keeps no notification ARNs. `Fn::ImportValue` is not allowed in a condition, as in CloudFormation: `CreateStack`,
`UpdateStack` and `CreateChangeSet` refuse such a template, with the message `Template error: Cannot
use Fn::ImportValue in Conditions.` A SAM template's change set fails with that reason instead, and
so does the stack when CreateStack or UpdateStack executes it; an `AWS::Include` template fails when
it is executed.

## Custom Resources and the CDK Provider Framework

`AWS::CloudFormation::CustomResource` and `Custom::*` resources are backed by their `ServiceToken`
Lambda. floci supports two shapes:

- **Direct custom resources** — floci invokes the handler Lambda with the CloudFormation custom-resource
  event and waits for it to `PUT` its `SUCCESS`/`FAILED` result to the response URL. Inline `ZipFile`
  handlers get the `cfn-response` / `cfnresponse` module bundled in (see the Lambda row in
  [Supported Resource Types](#supported-resource-types)), so Solutions-style handlers work unmodified.
  The event's `StackId` is the id of the stack that contains the resource, the value
  `Ref AWS::StackId` returns and `DescribeStacks` reports, on `Create`, `Update` and `Delete` alike.
  In a nested stack it is the nested stack's own id.
- **CDK Provider framework** — when the `ServiceToken` points at a CDK `framework.onEvent` function,
  floci drives the asynchronous provider protocol: `onEvent` starts the work and `framework.isComplete`
  is polled (via Step Functions [`Retry`](step-functions.md)) until it reports done, at which point the
  ResponseURL callback fires. The wait is bounded by an async custom-resource timeout (3 minutes by
  default); a resource that never completes fails the stack rather than hanging.

The handler's `Data` keys resolve through `Fn::GetAtt`, except keys that begin with `__Floci`. Floci
reserves that prefix for its own resource state and ignores such keys.

An update whose handler returned a new `PhysicalResourceId` replaced the resource. Once the update
commits, the stack enters `UPDATE_COMPLETE_CLEANUP_IN_PROGRESS` and the id it replaced gets a
`Delete` carrying the properties it had, with no `OldResourceProperties`, as on AWS. A `Delete` the
handler fails is tried three times, then reported as `DELETE_FAILED`, and the update still completes.
Under `UpdateReplacePolicy: Retain` the replaced id gets no `Delete`.

A failed stack update rolls back a custom resource whose handler was sent an `Update`, as
CloudFormation does. This holds whether the handler applied the update and a later resource failed,
or the handler answered `FAILED` itself. The handler is sent a second `Update` under the same
`PhysicalResourceId`, with the old properties as `ResourceProperties` and the attempted ones as
`OldResourceProperties`, so it can undo the change. A handler that answers `FAILED` to that rollback
leaves the resource `UPDATE_FAILED` with its `Reason`, and the stack `UPDATE_ROLLBACK_FAILED`. The
old properties still become the resource's own, as on AWS: a later `DeleteStack` sends them in its
`Delete`, and the next update sends them as `OldResourceProperties`. An update whose handler returned
a new `PhysicalResourceId` replaced the resource. Its rollback sends no `Update`: the new id gets a
`Delete` with the attempted properties, and the resource goes back to the old id. CloudFormation sends
that `Delete` in its `UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS` phase. Floci has no rollback
cleanup phase and sends it during the rollback. As in that phase, a `Delete` the handler fails is
logged and does not fail the rollback. When the rollback's own `Update` returns a new id, the id it
was sent gets a `Delete` straight away for the same reason. An update that changes `ServiceToken`
reaches no handler: it fails with `Modifying service token is not allowed.`, as on AWS, and its
rollback sends nothing.

### Node.js handlers that require HTTPS on port 443

Some packaged Node.js handlers, including AWS's
[`cfn-response` implementation](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cfn-lambda-function-code-cfnresponsemodule.html#cfn-lambda-function-code-cfnresponsemodule-source),
send the callback with `https.request` on port 443 instead of following the scheme and port in
`ResponseURL`. With Floci's default HTTP-only configuration, these handlers can fail with
`ECONNREFUSED` on port 443 and leave the custom resource waiting until its response timeout.

Set `FLOCI_TLS_ENABLED=true` on Floci before starting the stack. Keep
`FLOCI_TLS_HTTPS_PORT=443` (the default) and ensure that listener starts successfully and is
reachable from the Lambda container at the hostname in `ResponseURL`. A failed port-443 bind is
logged as a warning; HTTPS on port 4566 alone does not satisfy a handler that hard-codes port 443.
Floci injects a CA bundle and `NODE_EXTRA_CA_CERTS` into launched Lambda containers, so keep
certificate verification enabled. See [TLS / HTTPS](../configuration/tls.md) for trust configuration
and function-level environment overrides.

Floci's callback URL still uses `http://<container-reachable-host>:<port>/cfn-response/<token>`;
enabling TLS does not turn it into an AWS presigned S3 URL. The bundled Node.js `cfn-response`
module for inline `ZipFile` code follows that URL's scheme and port and does not require TLS for
this callback. The HTTPS/443 requirement applies to handlers with the hard-coded behavior above,
not to every custom-resource handler.

## Wait Conditions

The physical id of an `AWS::CloudFormation::WaitConditionHandle`, and so its `Ref`, is the URL a
signal is sent to. AWS presigns an Amazon S3 URL; Floci serves
`http://<container-reachable-host>:<port>/_floci/cfn-waitcondition/<token>` itself, on the same base URL as a
custom resource's `ResponseURL`, over https when TLS is on and the certificate names the host. With
the embedded DNS server the host is `FLOCI_HOSTNAME` or `localhost.floci.io`, which also resolves to
`127.0.0.1` on the host, so the user data of an EC2 instance and a script on the host can both reach
it. A signal is the JSON the User Guide documents, sent with `PUT` and an empty or no `Content-Type`:

```bash
curl -X PUT -H 'Content-Type:' \
  --data-binary '{"Status":"SUCCESS","UniqueId":"setup","Data":"done","Reason":"configured"}' \
  "$HANDLE_URL"
```

An `AWS::CloudFormation::WaitCondition` whose `Handle` names that URL stays `CREATE_IN_PROGRESS`
until the handle has `Count` success signals (1 by default), a failure signal, or `Timeout` seconds
pass (at most 43200). A signal that repeats a `UniqueId` is a retransmission and counts once, and one
without a `UniqueId`, or whose `Status` is neither `SUCCESS` nor `FAILURE`, counts for nothing. A
handle keeps every signal from the moment it is created, so one sent before the wait condition starts
counts. Floci stores the handles and their signals with the stacks, so under persistent storage a
handle's URL goes on receiving signals after a restart. The resource fails with the reason AWS
reports, and the stack rolls back:

- `WaitCondition received failed message: '<Reason>' for uniqueId: <UniqueId>`
- `WaitCondition timed out. Received 0 conditions when expecting 1`

`Fn::GetAtt Data` returns the counted signals as a JSON object of `UniqueId` to `Data`, for example
`{"setup":"done"}`, and works in an output. `Ref` returns the stack's ARN followed by the handle's
logical id, `arn:aws:cloudformation:<region>:<account>:stack/<name>/<id>/<Handle>`, as on AWS.

During stack creation, a Lambda function starts as soon as the resources it references exist, up to
four creates at a time per stack. Every other resource still starts after all those ordered before it.
Use `DependsOn` when a function names a resource by a plain string. Stack updates run sequentially.

A wait condition starts only once no other resource is running or ready to create. A resource that
sends the signal is created first even without a `DependsOn` between them, as when AWS creates them
side by side. Of two wait conditions ready at once, one whose
handle is named by a resource still to be created, a signaller waiting on the other wait condition,
waits second. A waiting stack does not hold back other stacks' operations. `DeleteStack` during the
wait, of the stack or of a stack it is nested in, ends it with `Resource creation cancelled` and then
deletes the stack.

A stack update waits again only when the wait condition's `Handle` names a new handle, which is
what AWS asks for each time; it waits on that handle and replaces `Data`. If a later resource then
fails, the rollback puts the old handle and its `Data` back. Any other change keeps the wait
condition and its `Data`, as AWS supports no update to it. A wait condition without a
`Handle` is the form a `CreationPolicy` governs, released by `SignalResource`. Floci has no
`SignalResource`, so it completes at once and its status reason says so.

## Nested stack tags

Stack-level tags passed to `CreateStack` or `UpdateStack` are applied to nested stacks as well as
the root stack. `DescribeStacks` on a nested stack returns its inherited tags, including through
multiple levels of nesting, and the tags its own `Tags` property declares take precedence over the
inherited ones. Updating the root stack's tags updates its nested stacks even when their templates
have not changed, and a template holding a nested stack is never refused as having nothing to
change: AWS reads the child template again and counts the nested stack as a change on every update.

Every update requires a readable child template URL, including an output-only parent update.
If the child template is missing, the child update fails and the parent rolls back while the
existing child's deployment remains intact.

When a later resource fails the parent update, a nested stack the update re-provisioned with the
template and the parameter values it already ran gets its prior tags back, its descendants'
inherited tags included. A nested stack the update re-deployed with a different template or
different parameter values, including in a descendant, is not restored: the stack ends `UPDATE_ROLLBACK_FAILED` rather than
claiming a nested deployment rollback Floci does not implement yet.

## One entity, one logical ID

A resource fails with `<physical id> already exists in stack <stack ARN>` when the entity it names
already belongs to another logical ID of the stack, for example after a logical ID is renamed while
`TableName` stays. Nothing is written, and the stack rolls back. The names an update moves away
from or removes stay taken until it ends, also with `DeletionPolicy: Retain`. AWS refuses some of
these templates earlier, before the deployment starts.

Floci compares the type's primary identifier in AWS's resource schema. It does not check:

- a type whose identifier AWS generates, such as the queue URL of `AWS::SQS::Queue` or the ARN of
  `AWS::SNS::Topic` and `AWS::Events::Rule`, even when the template names the entity
- `AWS::Scheduler::Schedule` and `AWS::Batch::JobDefinition`
- an identifier property that is omitted or does not resolve, except `EventBusName` of
  `AWS::Events::EventBusPolicy`, which then means the `default` bus
- an identifier behind a dynamic reference (`{{resolve:...}}`) whose value changed since the last
  deployment
- an entity an earlier update removed from the template and failed to delete
- another stack

## Failed creates

A create whose resource fails rolls back to `ROLLBACK_COMPLETE` unless `CreateStack` says otherwise:

- `DisableRollback=true`, or `OnFailure=DO_NOTHING`, leaves the stack `CREATE_FAILED` and keeps the
  resources it created, and `DescribeStacks` reports `DisableRollback: true`. `DeleteStack` removes them.
- `OnFailure=DELETE` deletes the stack and its resources after the failure. A stack with termination
  protection stays `CREATE_FAILED`.

An update of a stack kept this way creates the resources that failed again, also when the template is
the same. It rolls back when it fails.

A create that fails because another stack already uses an export name is the exception: by default too,
the stack stays `CREATE_FAILED` with its resources. This was not read against AWS.

Passing both `DisableRollback` and `OnFailure` is a `ValidationError`. `ExecuteChangeSet` with
`DisableRollback=true` keeps a failed create in the same way, and `RollbackStack` deletes a stack in
`CREATE_FAILED`, as it has no stable state to return to. That delete takes the resources marked
`RetainExceptOnCreate`, and with `RetainExceptOnCreate=true` in the request also those marked `Retain`,
except in a nested stack. An update of a `CREATE_FAILED` stack is accepted without `DisableRollback`, which
AWS documents as required. `CreateChangeSet` ignores `OnStackFailure`.

## Paused updates

`UpdateStack` and `ExecuteChangeSet` with `DisableRollback=true` leave a failed update in
`UPDATE_FAILED`: the resources it updated keep their new state, and the one that failed goes back to its
last stable one. An update that replaced a resource rolls back anyway, as AWS does not support pausing
those. From `UPDATE_FAILED`:

- Another update with `DisableRollback=true`, also with the same template, updates what the failed one
  did not get to. Without `DisableRollback` it is refused with `ValidationError`. What the failed update
  did not get to is compared with the last stable state: the update makes a replacement the failed one
  did not make, and one that goes back to the stable template replaces nothing.
- `RollbackStack` returns the stack to the state from before the failed update and settles it in
  `UPDATE_ROLLBACK_COMPLETE`. From any other status than `UPDATE_FAILED` and `CREATE_FAILED` it is refused
  with `ValidationError`.
- `DeleteStack` deletes the stack.

When a second update fails too, `RollbackStack` goes back to the state from before the first one. A
resource that both changed, and that the second did not return to its stable properties, cannot follow
when its rollback needs the state Floci saved as it changed it: it is left `UPDATE_FAILED` and the stack
settles in `UPDATE_ROLLBACK_FAILED`, where `ContinueUpdateRollback` can skip it. A change set created in
`UPDATE_FAILED` lists what the new template changes, compared in the same way, and also a resource that
the failed update did not get to and that still has what an earlier failed one gave it. Rolling back an
update deletes what it created whatever its `DeletionPolicy`, and the response of `RollbackStack` carries
no `OperationId`.

## Failed update rollbacks

When an update fails, Floci rolls back the resources it changed. A resource whose rollback fails
is left `UPDATE_FAILED`, and the stack settles in `UPDATE_ROLLBACK_FAILED`. That includes a replaced
Kinesis stream or Auto Scaling group whose original was deleted outside the stack: the replacement
stays. As on AWS, `UpdateStack` and an `UPDATE` change set are then refused with `ValidationError`
(`Stack:<arn> is in UPDATE_ROLLBACK_FAILED state and can not be updated.`). Two ways out remain:

- `DeleteStack` deletes the stack and its resources, the `UPDATE_FAILED` ones included (see
  [Deletion Policies](#deletion-policies)).
- `ContinueUpdateRollback` runs the rollback again for the resources still owed one, starting with
  an `UPDATE_ROLLBACK_IN_PROGRESS` stack event whose reason is `User Initiated`. A retry re-runs
  the restore of each resource still owed one, including the delete of a replacement whose earlier
  delete failed; a resource whose restore cannot be redone fails again, leaving the stack in
  `UPDATE_ROLLBACK_FAILED`, and can be passed in `ResourcesToSkip`. `ResourcesToSkip` names
  `UPDATE_FAILED` resources to report as `UPDATE_COMPLETE` with the reason `Resource skipped
  during UpdateRollback`, without rolling them back; a skipped resource keeps the state its failed
  update and rollback left it in. A replacement whose delete failed before the skip is deleted by the
  next successful update, also when that update removes the resource. Once every other resource
  rolled back, the stack reaches `UPDATE_ROLLBACK_COMPLETE` with the template, parameters and
  outputs from before the failed update, and takes updates again.

`src/main/resources/cloudformation/rollback-policy.tsv` records for each type with a provisioner whether Floci
may restore an update made in place by provisioning the previous template's properties again. `replay`: it does
when the type's own rollback did not restore the resource, unless those properties read a value that can have
changed since (`Fn::ImportValue`, `Fn::GetStackOutput` or a dynamic reference). When the original was deleted
outside the stack and this would create another one under a new id, that one is deleted again and the resource's
rollback fails. `own`: the type's own rollback
restores it, for the changes that rollback covers. `none:<reason>`: the previous properties would not restore
it, for that reason. `unchecked:<reason>`: not decided yet, so they are not provisioned again. A resource that
nothing restores is left `UPDATE_FAILED`. A nested stack is not in the table. A new type needs a row, and
`CfnSchemaCoverageTest` fails without it.

`src/main/resources/cloudformation/replacement-policy.tsv` records for the same types who records a replaced
resource, so that its old physical id is deleted after the update commits and restored when it rolls back.
`engine`: the dispatcher records it once the provisioner returns. `provisioner`: the provisioner records it itself.
`own:<reason>`: the provisioner handles the replacement itself, for that reason. `inline:<reason>`: the provisioner still
deletes the old resource during the update, so a later failure cannot bring it back. `unchecked:<reason>`: not read
yet. `CfnSchemaCoverageTest` needs a row per type and pins the number of `provisioner`, `inline` and `unchecked`
rows, which only goes down.

An `AWS::Route53::RecordSetGroup` whose zone-change rollback cannot delete the records it wrote into
the new zone first points back at its old records, so the group already matches the template the
stack rolls back to. `ContinueUpdateRollback` retries that delete, and `DeleteStack` deletes those
records while the group is still `UPDATE_FAILED`, giving up after three attempts as for any replaced
resource. Nothing else deletes them, since nothing tells them apart from an identical record written
there later: once the group is skipped, or a later update commits, they stay in their zone.

`ForceRollback=true` skips every `UPDATE_FAILED` resource of the stack, each reported as a
`ResourcesToSkip` skip is. When a forced rollback skipped a resource and completes, the stack's
`StackStatusReason` and the reason of its `UPDATE_ROLLBACK_COMPLETE` event are `One or more
resources were skipped during UpdateRollback. These resources were not rolled back and may have
drifted from the template. Run drift detection (DetectStackDrift) to review their current state
before your next update.` A rollback completed with `ResourcesToSkip` has no stack reason, as on
AWS.

As on AWS, a malformed `ContinueUpdateRollback` is refused with `ValidationError` before the stack
is looked up, listing every violation: a `StackName` that is missing, empty, or does not match
`[a-zA-Z][-a-zA-Z0-9]*|arn:[-a-zA-Z0-9:/._+]*`, and a `ResourcesToSkip` member that does not
match `[a-zA-Z0-9]+|[a-zA-Z][-a-zA-Z0-9]*\.[a-zA-Z0-9]+`. `ForceRollback=true` with a non-empty
`ResourcesToSkip` is then refused with `ForceRollback and ResourcesToSkip are mutually exclusive`,
a stack that does not exist with `Stack: <StackName> does not exist`, and a stack in any status
other than `UPDATE_ROLLBACK_FAILED` with `RollbackUpdatedStack cannot be called from current stack
status`. `ResourcesToSkip` is checked against the stack after the call is accepted: a skip that is
not a resource of the stack, or not `UPDATE_FAILED`, returns the stack to `UPDATE_ROLLBACK_FAILED`
with the reason, touching no resource, and a later call can still finish the rollback. `RoleARN`
and `ClientRequestToken` are accepted and have no effect.

Known difference: `ResourcesToSkip` does not support a nested stack's resource
(`NestedStackName.ResourceLogicalID`). When the prefix names a nested stack of the stack, the
rollback fails again with a reason saying Floci does not support it, where AWS would skip that
resource.

A stack that reached `UPDATE_ROLLBACK_FAILED` under an earlier Floci version kept no record of its
state before the update. `ContinueUpdateRollback` then retries every `UPDATE_FAILED` resource and
keeps the template the stack holds.

## Stack status events

Every status a stack records, root or nested, goes to the default EventBridge bus of the stack's
account and Region, with source `aws.cloudformation` and detail type
`CloudFormation Stack Status Change`, as
[CloudFormation sends it](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/eventbridge-integration.html).
`resources` holds the stack's ID, and the
[detail](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/event-detail-stack-status-change.html)
holds `stack-id`, `client-request-token` where there is one, and `status-details` with `status`,
`detailed-status` and `status-reason`, each of the last two empty where there is nothing to say. A
resource's progress sends nothing, a parent's record of a nested stack included. Each status is sent
once. When a caller creates, updates or deletes a stack, its own start event reports
`User Initiated` in both `DescribeStackEvents` and the EventBridge status detail.

A failed create or update ends as it does on AWS. By default, a root whose nested stack fails goes from
`CREATE_IN_PROGRESS` to `ROLLBACK_IN_PROGRESS` and `ROLLBACK_COMPLETE`, or from `UPDATE_IN_PROGRESS`
through `UPDATE_ROLLBACK_IN_PROGRESS` and `UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS` to
`UPDATE_ROLLBACK_COMPLETE`, with no `CREATE_FAILED` or `UPDATE_FAILED`. A nested stack whose create
fails sends `CREATE_FAILED`, and its rollback shows as `DELETE_IN_PROGRESS` and `DELETE_COMPLETE`.
A root created with `DisableRollback=true`, or with `OnFailure` `DO_NOTHING` or `DELETE`, sends
`CREATE_FAILED` instead of rolling back (see [Failed creates](#failed-creates)).
A failure in a root's own resource with its nested stack healthy, and a delete that fails, send the
statuses CloudFormation documents from the same code; neither was read against AWS.

The `client-request-token` is the `ClientRequestToken` of the operation that caused the status:
`ExecuteChangeSet`, `CreateStack`, `UpdateStack`, `DeleteStack` or `ContinueUpdateRollback`, called
directly or from a state machine's `aws-sdk:cloudformation` task. A rollback's statuses carry the token
of the create or update that failed. The key is absent, never empty, on
a nested stack's events, on the `REVIEW_IN_PROGRESS` of a new stack, and on the events of an operation
given no token.

Events are delivered in order by one background worker, apart from the stack operation and outside any
lock on the stack. The status an operation starts with is sent as the operation begins to run, so one
the operation limit refuses sends nothing. A delivery that fails is logged and changes nothing about
the operation, and a slow target delays later events, never a stack. The worker's queue is in memory: an event still in it when
Floci stops is dropped and counted in the log, and is not sent on the next start, even where the stack
is persisted.

## Deleted Stacks

A deleted stack is kept for a short window afterwards rather than being forgotten at
`DELETE_COMPLETE`, because the client that asked for the delete goes on polling for it. Within that
window AWS's asymmetry is reproduced:

- `DescribeStacks` **by stack id** (the ARN) answers with the stack, its `DELETE_COMPLETE` status
  and its `DeletionTime`. `DescribeStackEvents` by stack id answers likewise.
- `ListStackResources`, `DescribeStackResources`, and `DescribeStackResource` by stack id return
  the deleted stack's resource history, including `DELETE_SKIPPED` for retained resources.
  The lookup uses the requesting account and region. After a stack name is reused, the name
  resolves to the replacement stack, and the old stack ID still identifies the original resources.
- `DescribeStacks` **by name** returns `ValidationError`, as it does on AWS. The CDK CLI depends on
  the pair: it monitors a delete by stack id, and a stack id that stops resolving ends the rest of
  a `cdk destroy --all` run.
- `ListStacks` includes the stack as `DELETE_COMPLETE` with its `DeletionTime`, and a
  `StackStatusFilter` of `DELETE_COMPLETE` selects it. A name reused after a delete is listed
  twice, once per stack id.

Once the window passes, all of those behave as though the stack had never existed. AWS keeps a
deleted stack for 90 days; locally it only has to outlive the delete polling of the client that
asked for it, so the window defaults to 30 seconds (see [Configuration](#configuration)).

## Deletion Policies

A resource's [`DeletionPolicy`](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-attribute-deletionpolicy.html)
attribute is honored on `DeleteStack`, on the rollback of a failed `CreateStack`, and when an
update removes the resource from the template, where it applies as on `DeleteStack`:

| Value | `DeleteStack` | Rollback of the create that made the resource |
|---|---|---|
| `Delete` (default) | deleted | deleted |
| `Retain` | kept | kept |
| `RetainExceptOnCreate` | kept | deleted |

A kept resource is reported as `DELETE_SKIPPED` in `DescribeStackEvents` and does not fail the
deletion — the stack still reaches `DELETE_COMPLETE` while the resource keeps existing. This also
lets a stack owning a non-empty S3 bucket be deleted, since the bucket is never touched.

Otherwise `DeleteStack` deletes each resource that has a physical id and is in one of these
statuses:

- `CREATE_COMPLETE`, `UPDATE_COMPLETE`
- `UPDATE_FAILED`, which a failed update rollback leaves on the resources it could not restore, so
  deleting a stack in `UPDATE_ROLLBACK_FAILED` removes them
- `DELETE_FAILED`, which a retried `DeleteStack` attempts again
- `CREATE_FAILED`, only when the stack created the backing entity, since a failed create can name
  an entity that existed before and belongs to someone else

Resources in any other status (`DELETE_COMPLETE`, `DELETE_SKIPPED`, an in-progress status) and
resources without a physical id are skipped. A resource that cannot be deleted leaves the stack in
`DELETE_FAILED`, named in the status reason. In that state CloudFormation refuses stack updates,
including updates submitted through a new or previously prepared change set. A parent stack also
refuses to update a nested stack in this state and leaves its remaining resources in place.

A `DELETE_FAILED` stack can be deleted again with `RetainResources` naming the resources to keep:
they stay in place and are reported as `DELETE_SKIPPED`, and the rest are deleted. As on AWS, the
parameter is refused when the stack is in any other status, when it names a resource the stack does
not have or has already deleted, or when it names one twice. A retry while that delete is still
running must repeat the same list in the same order.

A `DeleteStack` that arrives while the stack is still being created or updated waits for that
operation: a create stops before its next resource, an update runs to its end, and the delete then
removes everything the stack holds, its exports included. Until the delete starts, the stack keeps
its in-progress status.

Deviations from AWS to be aware of:

- A delete that arrives during a create does not interrupt the resource being created; that
  resource finishes, and is then deleted with the rest.

- `Snapshot` deletes the resource without taking a snapshot; floci has no snapshot support for the
  types AWS allows it on.
- Every resource defaults to `Delete`. AWS instead defaults `AWS::RDS::DBCluster`, and
  `AWS::RDS::DBInstance` without a `DBClusterIdentifier`, to `Snapshot`.
- Unrecognized values are treated as `Delete`.
- `UpdateReplacePolicy` is honored only by the resource types that delete a displaced resource once
  the update commits, such as an SSM parameter or a log stream; other types keep the displaced
  resource, or delete it during the update, whatever the policy. The `RetainExceptOnCreate` request
  parameter of `CreateStack` / `UpdateStack` is not implemented.

## StackSets

StackSets deploy a single template into many target accounts and regions:

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# 1. Create the stack set (in the administration account)
aws cloudformation create-stack-set \
  --stack-set-name my-set \
  --template-body file://template.yml \
  --endpoint-url $AWS_ENDPOINT_URL

# 2. Create instances in two target accounts
aws cloudformation create-stack-instances \
  --stack-set-name my-set \
  --accounts 222222222222 333333333333 \
  --regions us-east-1 \
  --endpoint-url $AWS_ENDPOINT_URL

# 3. The resources materialize in each target account's namespace
aws cloudformation list-stack-instances \
  --stack-set-name my-set \
  --endpoint-url $AWS_ENDPOINT_URL
```

`CreateStackInstances` drives the single-stack engine once per `(account, region)` pair, provisioning
each instance's resources into that target account's namespace — so a queue named `orders` deployed
into accounts `222222222222` and `333333333333` exists independently in each. The stack set, its
instances, and its operation history are recorded in the administration (caller) account.

A stack set is Regional, as on AWS: it is listed, described, updated and deleted only in the Region
it was created in, its administrator Region, and so are its instances, operations and automatic
deployment targets, while its instances deploy stacks in the Regions they name. The same name can be
used for another stack set in another Region. Trusted access with Organizations
(`ActivateOrganizationsAccess`) is the organization's and holds in every Region. A stack set stored
before Floci kept them per Region is the default Region's.

`DeleteStackInstances` removes instances and their resources, unless `RetainStacks=true`, which
detaches the instances from the stack set but leaves their underlying stacks and resources in place.
A stack set must be empty before `DeleteStackSet`.

A `CreateStackInstances` / `UpdateStackSet` operation reports `FAILED` if any of its instances fails
to deploy (the instance is marked `INOPERABLE`), so polling `DescribeStackSetOperation` reflects real
provisioning outcomes rather than always returning `SUCCEEDED`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CLOUDFORMATION_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_CLOUDFORMATION_DELETED_STACK_RETENTION_SECONDS` | `30` | How long a deleted stack stays describable by its stack id and listed as `DELETE_COMPLETE` (see [Deleted Stacks](#deleted-stacks)) |
| `FLOCI_SERVICES_CLOUDFORMATION_ALLOW_IGNORED_PROPERTIES` | `true` | Create a resource that sets a property Floci does not apply, naming it in the resource's status reason; `false` fails the resource instead (see [Properties Floci does not apply](#properties-floci-does-not-apply)) |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Validate a template
aws cloudformation validate-template \
  --template-body file://template.yml \
  --endpoint-url $AWS_ENDPOINT_URL

# Deploy a stack
aws cloudformation create-stack \
  --stack-name my-stack \
  --template-body file://template.yml \
  --parameters ParameterKey=Env,ParameterValue=dev \
  --endpoint-url $AWS_ENDPOINT_URL

# Check status
aws cloudformation describe-stacks \
  --stack-name my-stack \
  --endpoint-url $AWS_ENDPOINT_URL

# Watch events
aws cloudformation describe-stack-events \
  --stack-name my-stack \
  --endpoint-url $AWS_ENDPOINT_URL

# Update
aws cloudformation update-stack \
  --stack-name my-stack \
  --template-body file://template.yml \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete
aws cloudformation delete-stack \
  --stack-name my-stack \
  --endpoint-url $AWS_ENDPOINT_URL

# Create a change set
aws cloudformation create-change-set \
  --stack-name my-stack \
  --change-set-name my-change-set \
  --template-body file://template.yml \
  --endpoint-url $AWS_ENDPOINT_URL

# List change sets
aws cloudformation list-change-sets \
  --stack-name my-stack \
  --endpoint-url $AWS_ENDPOINT_URL

# Describe a change set
aws cloudformation describe-change-set \
  --stack-name my-stack \
  --change-set-name my-change-set \
  --endpoint-url $AWS_ENDPOINT_URL

# Delete a change set
aws cloudformation delete-change-set \
  --stack-name my-stack \
  --change-set-name my-change-set \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Lambda + SQS Event Source Mapping

Deploy a Lambda function wired to an SQS queue as a single stack:

```yaml
# template.yml
Resources:
  MyQueue:
    Type: AWS::SQS::Queue
    Properties:
      QueueName: my-queue

  MyFunction:
    Type: AWS::Lambda::Function
    Properties:
      FunctionName: my-function
      Runtime: nodejs22.x
      Handler: index.handler
      Role: arn:aws:iam::000000000000:role/lambda-role
      Code:
        ZipFile: |
          exports.handler = async (event) => {
            console.log(JSON.stringify(event));
          };

  MyESM:
    Type: AWS::Lambda::EventSourceMapping
    Properties:
      FunctionName: !Ref MyFunction
      EventSourceArn: !GetAtt MyQueue.Arn
      Enabled: true
      BatchSize: 10
```

```bash
aws cloudformation create-stack \
  --stack-name my-lambda-sqs-stack \
  --template-body file://template.yml \
  --endpoint-url $AWS_ENDPOINT_URL
```

!!! note "Dependency ordering"
    Use `!Ref MyFunction` (not a plain string) for `FunctionName` so CloudFormation
    provisions the function before the event source mapping.
