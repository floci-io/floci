# Cloud Control API

**Protocol:** JSON 1.1 (`X-Amz-Target: CloudApiService.*`)
**Endpoint:** `POST http://localhost:4566/`

Cloud Control provides a uniform CRUD(L) surface over CloudFormation resource types
(`AWS::S3::Bucket`, `AWS::EC2::Instance`, ...) instead of a bespoke API per service.
Floci's emulator reuses the same resource provisioner CloudFormation stacks call, so a
resource behaves consistently whether it's provisioned by a stack or directly through
Cloud Control.

## Supported Operations

| Operation | Description |
| --- | --- |
| `CreateResource` | Provision a resource of the given `TypeName` from a `DesiredState` JSON document |
| `UpdateResource` | Change a resource's properties with a JSON Patch `PatchDocument` |
| `DeleteResource` | Delete a resource by `TypeName` and `Identifier` |
| `GetResource` | Read a resource's current properties by `TypeName` and `Identifier` |
| `ListResources` | List resources of a `TypeName` |
| `GetResourceRequestStatus` | Poll a `CreateResource`/`UpdateResource`/`DeleteResource` request by its token |
| `ListResourceRequests` | List the requests of the account and Region, filtered by operation and status |
| `CancelResourceRequest` | Cancel a `CreateResource` or `UpdateResource` request that has not finished |

## Behavior

- **Asynchronous create/delete**: `CreateResource` returns an `IN_PROGRESS` `ProgressEvent`
  and a request token immediately; provisioning runs in the background. Poll
  `GetResourceRequestStatus` with the token until the status is `SUCCESS` or `FAILED`.
  When the resource provisioner reports a failure, its reason is returned in
  `ProgressEvent.StatusMessage`. If the provisioner identifies a resource left by
  that attempt, the failed event includes its identifier. Use `DeleteResource` to
  remove it and any recorded partial attachments.
  `DeleteResource` is synchronous (deletes are fast enough not to need polling) but
  still returns a `ProgressEvent` for API-shape consistency.
- **Updating**: `UpdateResource` applies the RFC 6902 `PatchDocument` to the resource's
  desired state, one operation after the other, and answers with an `IN_PROGRESS` event
  carrying the patched model; the update itself runs in the background. A patch that cannot
  be carried out is refused at once, as AWS does: `NotUpdatableException` for a create-only
  property, `ValidationException` for a read-only one, for a write-only one with any
  operation but `add`, for a path or a `test` that does not hold, and for a result that lacks
  a required property or gives a top-level property the wrong JSON type. Other schema
  constraints (enums, patterns, the types inside a structure) are left to the service. A type
  whose schema has no update handler fails with `UnsupportedActionException`. A failed update
  is not rolled back, as on AWS. These lists come from AWS's resource schemas
  (`src/main/resources/cloudformation/update-rules.json`, `make cfn-create-only-sync`).
  Only a resource `CreateResource` made can be updated: for one made by a stack or by its
  own service, or recorded by a Floci version that kept no desired state, Floci does not
  know every property, so it answers `UnsupportedActionException` where the read side lists
  the resource and `ResourceNotFoundException` otherwise. The patch reads the properties
  Cloud Control set, not a change made since through the service's own API.
- **One operation at a time**: an update or delete of a resource another update or delete is
  acting on fails with `ConcurrentOperationException`, which names that request.
- **`ClientToken`** is accepted and not used: a repeated request is carried out again.
- **Request tracking**: a request is kept for 7 days from its `EventTime`, as on AWS, and
  Floci keeps the last 1,000. `ListResourceRequests` returns the newest first. A request
  made by a Floci version that did not record its Region is not listed, and its token still
  works.
- **Cancelling**: a create or update still waiting for a worker ends `CANCEL_COMPLETE` and
  changes nothing. One already running is `CANCEL_IN_PROGRESS` until its call to the service
  returns, then `CANCEL_COMPLETE`. What that call made stays, since AWS rolls nothing back
  either, and the event names it in `Identifier`, so `DeleteResource` can remove it. Most
  resources are created in milliseconds, so a cancel often comes too late and fails with
  `ValidationException` (`Request <token> is already in status SUCCESS`). `DeleteResource`
  finishes before it answers, so it can never be cancelled.
- **Create backpressure**: creates and updates run on 4 workers with room for 64 more queued, both
  set in [Configuration](#configuration). This is a Floci limit, not an AWS quota. A
  `CreateResource` or `UpdateResource` beyond that fails with `ThrottlingException` (HTTP 400) and no
  request token; the AWS SDKs retry it automatically. Outside `memory` storage mode,
  creates and updates still `IN_PROGRESS` when Floci stopped are replayed on the next start, even
  past that limit. If shutdown interrupted a create after the provisioner marked a
  resource as owned, replay first removes that attempt's partial resource using its
  saved delete attributes. The retry keeps the original request token and can produce
  a new resource identifier. If cleanup fails, the token reports the failure and the
  original identifier so the caller can use `DeleteResource`.
- **`ListResources` / `GetResource` type coverage**: the read side lists
  `AWS::S3::Bucket`, `AWS::EC2::VPC`, `AWS::EC2::Subnet`, `AWS::EC2::SecurityGroup`,
  `AWS::EC2::Instance`, `AWS::EC2::LaunchTemplate`, `AWS::IAM::Role`, `AWS::IAM::User`,
  and `AWS::IAM::InstanceProfile`. `CreateResource` accepts any type the underlying
  CloudFormation resource provisioner supports (the same set stacks can provision),
  which is broader than the read side. A resource created through Cloud Control but
  outside the read-side type list is still readable via `GetResource`, from
  create-time state, but will not appear in `ListResources`.
- **`ListResources` on an unlisted type**: `TypeName` values outside the list above
  fail with `UnsupportedActionException` (HTTP 400) instead of returning an empty
  `ResourceDescriptions`. This applies to any type Floci does not enumerate on the
  read side, whether or not the type is real in AWS, since Floci has no CloudFormation
  type registry to tell the two apart.
- **Identifiers**: a resource is identified by its type's primary identifier, which for
  most types is the physical id CloudFormation's `Ref` returns. A compound one joins its
  parts with `|`, as Cloud Control does: an `AWS::ApiGatewayV2::ApiMapping` is
  `<ApiMappingId>|<DomainName>` and an `AWS::VerifiedPermissions::Policy`
  `<PolicyId>|<PolicyStoreId>`.
- **Delete needs create-time state** for `AWS::EKS::Nodegroup`, `AWS::IAM::Policy`,
  `Custom::*` and `AWS::CloudFormation::CustomResource`. If Cloud Control lacks
  the saved attributes, `DeleteResource` returns a `FAILED` progress event.
- **Service-linked roles** use `RoleName` as the identifier. The completed create
  event and `GetResource` return `RoleName` and the supplied `Description`. They
  omit the write-only inputs `AWSServiceName` and `CustomSuffix`. Cloud Control can delete
  an `AWS::IAM::ServiceLinkedRole` that IAM or CloudFormation created. If Cloud Control
  recorded a role ID at creation, deletion checks that ID to protect a different role
  that now has the same name.
- **No account context**: Cloud Control requests don't carry an account id; Floci uses
  its default test account (`000000000000`) for all resources.
- **IAM enforcement**: with enforcement on, a request is checked as the `cloudformation:`
  action of its operation's name, the namespace AWS lists Cloud Control's actions under. A
  request naming a role in `RoleArn`, "the Identity and Access Management (IAM) role for
  Cloud Control API to use when performing this resource operation", also needs
  `iam:PassRole` on that role for `cloudformation.amazonaws.com`; one naming no role
  passes none.
  A role CloudFormation cannot assume fails the request with `AccessDeniedException` (HTTP
  403), `Unable to assume role <arn>: the role is either invalid or does not grant
  CloudFormation permission to assume it`, as AWS's evaluation suite records it.
  The call a resource's handler makes to the service behind it (`sqs:CreateQueue` for an
  `AWS::SQS::Queue`) has to be allowed to that role, or to the caller when the request names
  none, on the resource it acts on. A call made as the role is made as a session of it named
  for the request, as AWS's emulator mints one, and a refusal names that session
  (`assumed-role/<role>/<id>`). A refused call is reported as AWS's handlers report it, each
  code, error and status the one AWS's emulator gives that path: `CreateResource` ends
  `FAILED` with the `ErrorCode` `AccessDenied` and makes nothing, `UpdateResource` and
  `DeleteResource` end `FAILED` with `GeneralServiceException` and change nothing, `GetResource` fails with
  `AccessDeniedException` (HTTP 403), and `ListResources`, whose handler's call
  (`logs:DescribeLogGroups` for `AWS::Logs::LogGroup`) is decided before anything is listed,
  fails with `InvalidRequestException` (HTTP 400). The `StatusMessage` and the error message
  are worded as AWS's emulator words them, in the table's `refusals`: a create whose handler
  relays its SDK client's refusal carries the client's rendering (`... (Service: Sqs, Status
  Code: 403, Request ID: <id>) (SDK Attempt Count: 1)`), any other create, and an update or delete, states
  `Error occurred during operation 'PutParameter'.`, a read states `<type> Handler returned
  status FAILED: Access denied for operation '<call>'. (HandlerErrorCode: AccessDenied,
  RequestToken: <id>)`, and a listing carries the account its handler gives of the called
  service's refusal (`... (Service: CloudWatchLogs, Status Code: 400, ...)`), or else the
  handler's own sentence, in that envelope with `HandlerErrorCode: InvalidRequest`.
  A create's call carries the resource's tags as `aws:RequestTag` and `aws:TagKeys`, and
  the other condition keys a property gives by name (`cloudwatch:AlarmActions`). A condition
  on any other input of the call, such as `s3:locationconstraint`, finds no key.
  A handler is checked only where AWS says which single call it makes: 20 resource types,
  in `src/main/resources/aws/cloudcontrol-handler-requests.json`, whose `leftOut` gives the
  reason for each handler left out. `make cloudcontrol-handler-requests-sync` regenerates it
  from what AWS publishes. The other types' handlers and the calls a handler makes only for
  some requests (`iam:PassRole` on a role in `DesiredState`) are not
  checked, since the schema's permission list says what a handler may call and not what a
  request needs. The table also gives each type the tagging calls an update changing its
  tags makes (`tagging`), decided for `UpdateResource` as for a stack's update.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CLOUDCONTROL_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_CLOUDCONTROL_CREATE_WORKER_THREADS` | `4` | Threads that run `CreateResource` and `UpdateResource` provisioning |
| `FLOCI_SERVICES_CLOUDCONTROL_CREATE_QUEUE_CAPACITY` | `64` | Creates and updates that may wait for a free thread; past that a new one fails with `ThrottlingException` |
