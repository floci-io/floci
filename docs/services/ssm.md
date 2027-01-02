# SSM

**Protocol:** JSON 1.1 (`X-Amz-Target: AmazonSSM.*`)
**Endpoint:** `POST http://localhost:4566/`

## Supported Actions

### Parameter Store

| Action | Description |
|---|---|
| `PutParameter` | Create or update a parameter |
| `GetParameter` | Get a single parameter by name, optionally `name:version` or `name:label` |
| `GetParameters` | Get multiple parameters by name, with the same `name:version` and `name:label` selectors |
| `GetParametersByPath` | Get all parameters under a path prefix |
| `DeleteParameter` | Delete a parameter |
| `DeleteParameters` | Delete multiple parameters |
| `GetParameterHistory` | List all versions of a parameter |
| `DescribeParameters` | List parameters with optional filters |
| `LabelParameterVersion` | Attach a label to a specific version |
| `UnlabelParameterVersion` | Remove labels from a specific version |
| `AddTagsToResource` | Tag a parameter, a document (by name) or an association (by ID), picked by `ResourceType` |
| `ListTagsForResource` | List tags on a parameter, a document or an association |
| `RemoveTagsFromResource` | Remove tags from a parameter, a document or an association |
| `PutResourcePolicy` | Attach or update the resource policy of an Advanced-tier parameter |
| `GetResourcePolicies` | List the resource policy attached to a parameter |
| `DeleteResourcePolicy` | Remove a parameter's resource policy |
| `DescribePatchBaselines` | List AWS-owned predefined patch baselines (filter by `OWNER`, `OPERATING_SYSTEM`, `NAME_PREFIX`) |
| `GetDefaultPatchBaseline` | Get the default patch baseline id for an operating system |

`CreateDocument` and `CreateAssociation` keep their `Tags`. A document's tags are also returned in
the `DocumentDescription` of `CreateDocument`, `UpdateDocument` and `DescribeDocument`, and in each
`ListDocuments` entry. With IAM enforcement on, the tag calls are checked against the resource their
`ResourceType` and `ResourceId` name: `document/<name>`, `association/<id>` or `parameter/<name>`
without its leading `/`. `CreateDocument` is checked against `document/<name>`, and `CreateAssociation` against the
association and the `document/<name>` its `Name` gives.

`CreateAssociation` also runs a document another account shared with the caller through
`ModifyDocumentPermission`, given in `Name` by its ARN. With IAM enforcement on, the caller's policy must allow
that ARN. A document the owner did not share is `InvalidDocument`.

`GetParameters` returns successful parameters alphabetically by `Name`, preserving
the selected versions and labels.

`DescribeParameters` includes the stored parameter's `ARN` in each metadata entry, matching
`GetParameter`. This applies to filtered and paginated results as well.

`DescribeParameters` and `GetParameterHistory` report `LastModifiedUser`, the ARN of the caller whose
`PutParameter` wrote the version, as `GetCallerIdentity` names it: an IAM user, a role session's
`assumed-role` ARN, or the account root for credentials no IAM identity holds. Each history entry keeps
its own writer, and a refused overwrite leaves the current one. Versions Floci wrote itself, such as
CloudFormation's `AWS::SSM::Parameter` and key pair parameters, and versions stored by older Floci
versions, have no `LastModifiedUser`.

Retained flat-name parameters from older Floci versions expose canonical
`parameter/<name>` ARNs on reads without a `PutParameter` overwrite. Normalization
preserves the ARN's partition, region and account, along with the parameter's value,
version, tags and history. Refresh cached Terraform outputs or policies that consumed
the old malformed ARN; malformed policy resources do not grant access to the canonical ARN.
The tagging actions still accept that old `parameter<name>` form as `ResourceId` when it names
the request's partition, region and account, and read it as `parameter/<name>`.

`PutParameter` removes leading and trailing spaces from `Name` before it validates and stores it,
as AWS does; a tab, newline or other whitespace is not removed. The name must then consist of
letters, numbers, `.`, `-`, `_` and the `/` separator, so a colon or an interior space fails with
a `ValidationException`. Parameters stored under invalid names by older Floci versions can
still be read, restored during CloudFormation rollback and deleted.

`GetParameter`, `GetParameters`, `GetParameterHistory`, `LabelParameterVersion` and
`GetParametersByPath` remove leading and trailing ASCII spaces from the requested name
or path before lookup, labeling or pagination. An interior space fails the complete
request with `ValidationException` unless the name addresses a stored parameter, or the
path contains stored descendants, in the caller's account and region. This exception
preserves access to legacy Floci data; it does not allow new names with interior spaces.
Secret-reference authorization uses the trimmed name;
ARN, version and label selectors retain their normal scope and permission checks.
Missing batch names are returned in `InvalidParameters` after this trimming. History
and path pagination tokens work with either the padded or canonical name.

`GetParametersByPath` supports `Type` and `KeyId` entries in `ParameterFilters`, with `Equals`
(the default) or `BeginsWith`. Values within one filter combine with OR; multiple
filters combine with AND. Filtering also applies to public AMI parameters and
respects `Path`, `Recursive`, and region selection. Unknown or missing keys and keys
not allowed for this action are rejected with `InvalidFilterKey`.
`Label` filters accept only `Equals` and return the stored versions carrying the requested
labels, including older versions. Moving or removing a label changes subsequent results.
The same OR/AND rules apply to label filters, and a version matching several requested
labels appears only once. Type and KeyId filters match the labeled version's metadata.
Public AMI parameters have no stored labels and are excluded from label queries.
`MaxResults` and `NextToken` paginate the matching versions in name/version order; queries
without a label filter continue to return the latest version of each parameter.

### Run Command

| Action | Description |
|---|---|
| `UpdateInstanceInformation` | Register or update an SSM agent record for an instance. Does not create an EC2 instance or register the container with IMDS (see [Run Command Execution](#run-command-execution)) |
| `DescribeInstanceInformation` | List registered SSM managed instances |
| `SendCommand` | Create command invocations for target instances |
| `GetCommandInvocation` | Return a command invocation result |
| `ListCommands` | List command records, narrowed by `Filters` (`InvokedAfter`, `InvokedBefore`, `Status`, `ExecutionStage`, `DocumentName`) |
| `ListCommandInvocations` | List command invocation records, narrowed by the same `Filters` except `ExecutionStage`, which answers `InvalidFilterKey` as on AWS |
| `CancelCommand` | Cancel pending or in-progress command invocations |

### Session Manager

| Action | Description |
|---|---|
| `StartSession` | Start a session on a connected managed instance and return a stream URL and token |
| `ResumeSession` | Return a fresh stream token for an existing session |
| `TerminateSession` | End a session |
| `DescribeSessions` | List active sessions or session history for the caller's account and region |
| `GetConnectionStatus` | Report whether the target has an open agent control channel |

### Documents

| Action | Description |
|---|---|
| `CreateDocument` | Create a document with its content, type and tags |
| `GetDocument` | Get a document's content, the default version or the one `DocumentVersion` names |
| `DescribeDocument` | Get a document's description, tags included |
| `UpdateDocument` | Store new content as the next document version; unchanged content is refused with `DuplicateDocumentContent` |
| `DeleteDocument` | Delete a document and the accounts it was shared with |
| `ListDocuments` | List documents, filtered by `Filters` or `DocumentFilterList` |
| `ModifyDocumentPermission` | Share a document with other accounts, or stop sharing it |
| `DescribeDocumentPermission` | List the accounts a document is shared with |

Floci also serves AWS-managed documents, which a client references without creating them. `DescribeDocument`
and `GetDocument` answer them, `ListDocuments` lists them under `Owner` `Amazon`, and `CreateDocument` refuses
their names with `InvalidDocumentName`.

| AWS-managed document | Type | Behaviour |
|---|---|---|
| `AWS-UpdateSSMAgent` | `Command` | The document State Manager associates to update the agent. When applied to matching managed instances, Floci upgrades (or downgrades when `allowDowngrade=true`) each instance's `AgentVersion`, records execution targets and compliance status, and marks disallowed downgrades `Failed` / `NON_COMPLIANT`. |

With IAM enforcement on, creating an Automation runbook whose content names its `assumeRole` as a role ARN also needs
`iam:PassRole` on that role for `ssm.amazonaws.com`, as AWS checks it at creation. The content is read as JSON, or as
YAML when `DocumentFormat` is `YAML`. A runbook
parameter there, such as `{{ AutomationAssumeRole }}`, names no role until the automation starts, so creating the
runbook checks none. Floci does not run automations yet, but with IAM enforcement on a `StartAutomationExecution`
request is checked first: for a runbook AWS owns, such as `AWS-RestartEC2Instance`, it needs `iam:PassRole` for
`ssm.amazonaws.com` on the role the request gives the runbook's role parameter, as the Automation Runbook Reference
describes it. A role ARN written with `{{global:ACCOUNT_ID}}` in place of the account is checked in the account the
request is made in.

### Associations and Compliance

| Action | Description |
|---|---|
| `CreateAssociation` | Associate a document with an instance or with targets (`InstanceIds`, `tag:<key>`, `tag-key`) and evaluate matching managed instances immediately unless `ApplyOnlyAtCronInterval` is `true` |
| `DescribeAssociation` | Get an association by ID, or by document name and instance, including `Overview` counts and execution timestamps |
| `UpdateAssociation` | Change an association's name, document version, targets, parameters or schedule, raise its version, and re-evaluate unless `ApplyOnlyAtCronInterval` is `true` |
| `DeleteAssociation` | Delete an association by ID, or by document name and instance, along with its execution history |
| `ListAssociations` | List associations, filtered by `AssociationFilterList` |
| `StartAssociationsOnce` | Run one or more existing associations immediately on demand |
| `DescribeAssociationExecutions` | List recorded executions for an association, with `ExecutionId`, `Status` and `CreatedTime` filters |
| `DescribeAssociationExecutionTargets` | List per-instance target results for an association execution |
| `DescribeInstanceAssociationsStatus` | List the latest association execution status for a managed instance |
| `ListComplianceItems` | List `Association` compliance items (`COMPLIANT` / `NON_COMPLIANT`) derived from the latest execution targets |
| `ListResourceComplianceSummaries` | Aggregate compliance counts and severities per managed instance |

`CreateAssociation` resolves `Name` against the AWS-managed documents as well as the caller's own, so an
association to `AWS-UpdateSSMAgent` needs no document of its own. Only a managed `Command` document takes that
path; a managed session document still answers `InvalidDocument`. Per-node State Manager execution, `MaxErrors`
enforcement, and compliance reporting are simulated for `AWS-UpdateSSMAgent` associations (other documents remain
control-plane only without fabricating per-node compliance). Both `rate(...)` and `cron(...)` schedules are
evaluated from persisted association state (surviving restarts); `ApplyOnlyAtCronInterval` requires a `cron(...)`
expression. Each instance's latest `AssociationStatus` and `AssociationOverview` are reflected in
`DescribeInstanceInformation` and recomputed when an association is deleted.

With IAM enforcement on, `CreateAssociation`, `UpdateAssociationStatus`, `DescribeInstanceAssociationsStatus`,
`DescribeEffectiveInstanceAssociations` and `DescribeInstancePatches` also require permission on the node `InstanceId`
names, and `CreateAssociationBatch` on each entry's: the EC2 instance of an `i-` ID, the managed node of an `mi-` one.
The nodes in `Targets` are not checked: as AWS's page
[Working with associations using IAM](https://docs.aws.amazon.com/systems-manager/latest/userguide/systems-manager-state-manager-iam.html)
says, "the policy is enforced if the request uses the `InstanceId` parameter". An `InstanceId` of neither form names no
node; AWS refuses it with a `ValidationException`, which Floci does not answer.

### Service settings and maintenance windows

| Action | Description |
|---|---|
| `GetServiceSetting` | Get a service setting's value, or its default when it was never changed |
| `UpdateServiceSetting` | Change a service setting's value |
| `ResetServiceSetting` | Return a service setting to its default |
| `DescribeMaintenanceWindows` | Always returns an empty list; maintenance windows are not modeled |

The service settings Floci knows are `/ssm/documents/console/public-sharing-permission`,
`/ssm/parameter-store/default-parameter-tier`, `/ssm/parameter-store/high-throughput-enabled`,
`/ssm/managed-instance/activation-tier` and the Default Host Management Configuration's
`/ssm/managed-instance/default-ec2-instance-management-role`, which reads `$None` until a role is named. With IAM
enforcement on, naming that role also needs `iam:PassRole` on it. `SettingId` takes either the bare ID or the setting's ARN
(`arn:<partition>:ssm:<region>:<account>:servicesetting/ssm/...`), as the Terraform
`aws_ssm_service_setting` resource sends it. An unknown setting ID is refused with
`ServiceSettingNotFound`. An ARN is refused with `ValidationException`, as AWS does, when it is
malformed, its resource does not start with `servicesetting`, or it names a partition, service,
region or account other than the request's.
With IAM enforcement on, a setting call is checked against the setting's ARN, `servicesetting/ssm/...`, whether
`SettingId` gives the bare ID or the ARN, and a tag call naming an OpsMetadata object by its `ResourceId` against
`opsmetadata/<id>`, with or without the ID's leading `/`: botocore's documented example ARN of each drops the ID's
leading `/`.

### ec2messages Agent Protocol

| Action | Description |
|---|---|
| `GetMessages` | Agent polls for pending command messages |
| `AcknowledgeMessage` | Agent acknowledges receipt of a command message |
| `SendReply` | Agent reports command output and status |
| `FailMessage` | Agent reports that it could not run a command message; the invocation becomes `Failed` |
| `DeleteMessage` | Agent discards a command message |
| `GetEndpoint` | Returns Floci's own base URL as the endpoint for the requested protocol |

## Use Session Manager with a Linux EC2 guest

1. Enable [TLS](../configuration/tls.md) on Floci. Launch a Linux guest in EC2 Docker mode with the
   stock Amazon SSM Agent installed. Attach an instance profile with `AmazonSSMManagedInstanceCore`
   so the agent can sign requests with the instance credentials from IMDS.
2. In `/etc/amazon/ssm/amazon-ssm-agent.json`, point `Ssm.Endpoint` and `Mgs.Endpoint` at the Floci HTTPS
   endpoint the guest can reach, for example `https://host.docker.internal:4566`.
   Set `Mds.Endpoint` to the same URL if the agent also uses `ec2messages`.
   Set `SSL_CERT_FILE=/etc/floci-ca-bundle.pem` in the agent service environment and restart the agent.
3. Install the AWS CLI and a Session Manager plugin with support for `AWS_SSM_PLUGIN_ADDITIONAL_STREAM_HOSTS`.
   Set that variable to the hostname or IP address in the client's Floci endpoint, without the port.
   For HTTPS, trust the Floci CA in both tools. On Linux, use `AWS_CA_BUNDLE` for the CLI and
   `SSL_CERT_FILE` for the plugin. See [TLS client configuration](../configuration/tls.md#quick-start).
4. Use credentials in the guest's account and select the guest's region. Run `get-connection-status` first.
   Once the response says `connected`, start a shell.

```bash
export AWS_SSM_PLUGIN_ADDITIONAL_STREAM_HOSTS=localhost
export AWS_CA_BUNDLE="$PWD/floci-root-ca.pem"
export SSL_CERT_FILE="$AWS_CA_BUNDLE"
export FLOCI_ENDPOINT=https://localhost:4566
export INSTANCE_ID=i-0123456789abcdef0

aws --endpoint-url "$FLOCI_ENDPOINT" --region us-east-1 ssm get-connection-status \
	--target "$INSTANCE_ID"
aws --endpoint-url "$FLOCI_ENDPOINT" --region us-east-1 ssm start-session \
	--target "$INSTANCE_ID"
```

With IAM enforcement on, `ssm:StartSession` requires permission on both the target and the session document, and
`ssm:GetConnectionStatus` on the target: the EC2 instance of an `i-` target, the managed node of an `mi-` one, the
prefixes the guide tells them apart by. A target of neither, such as an ECS container's, is not checked.
If the caller omits `DocumentName`, grant access to `document/SSM-SessionManagerRunShell` in the
caller's account and request region, even when the document has yet to be created. Grant the other
Session Manager actions the caller uses. For a client that signs its stream upgrade, grant
`ssmmessages:OpenDataChannel` on the session ARN.

### Limit users to their own sessions

Floci tags each session it starts as AWS does. `aws:ssmmessages:target-id` holds the instance ID, and
`aws:ssmmessages:session-id` holds the `aws:userid` of the caller that started the session. A policy can use either
tag to choose the sessions a user can resume, join and end:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": ["ssm:TerminateSession", "ssm:ResumeSession", "ssmmessages:OpenDataChannel"],
      "Resource": "*",
      "Condition": {
        "StringEquals": {"ssm:resourceTag/aws:ssmmessages:session-id": "${aws:userid}"}
      }
    }
  ]
}
```

AWS applies the tags only when the ID holds Unicode letters, digits, spaces and `_ . : / = + - @ \`. A role session
name can also hold a comma, and a session started under such a name has no tags. A session stored by an earlier
version of Floci has none either.

### Session documents and transport

When `DocumentName` is omitted, `StartSession` uses the account's `SSM-SessionManagerRunShell` document
if it exists in the request region. Otherwise it starts a standard shell with default settings.
An explicit `DocumentName` must exist. Custom documents use the `Session` type and schema `1.0`.
Floci accepts `Standard_Stream` and `Port` documents, with `String` and `StringList` parameters.

| AWS-owned document | Behaviour |
|---|---|
| `AWS-StartSSHSession` | Carries SSH to the guest. The guest needs an SSH server and its own SSH credentials. |
| `AWS-StartPortForwardingSession` | Forwards a local TCP port to a port on the guest. |
| `AWS-StartPortForwardingSessionToRemoteHost` | Forwards a local TCP port to a host and port that the guest can reach. |

The Session Manager plugin opens the stream URL returned by Floci. The URL uses the address and
port of the caller's API endpoint. Its scheme is `ws` for HTTP and `wss` for HTTPS. The agent uses the
`ssmmessages` control and data channels on its configured endpoint.

The Session Manager plugin calls `ResumeSession` when it reconnects after losing its connection.
`ResumeSession` issues a new token for the existing session ID.
The message gateway keeps live channels and tokens in memory. Restarting Floci ends live sessions.
With an SSM storage mode that persists metadata, completed session records survive restart and
recovered active records appear as `Failed`.

Session Manager supports Linux EC2 guests. Windows guests, hybrid managed nodes, interactive command
documents, KMS session encryption, and S3 or CloudWatch session logging are outside the supported scope.

## Run Command Execution

`SendCommand` supports the `AWS-RunShellScript` document. For EC2 instances launched by Floci in real Docker mode, Floci creates the command invocation, returns the command response, and then runs the script asynchronously inside the target instance container, with that container's privileges: unprivileged unless the operator allows privileged instances ([EC2: Instance Execution Model](ec2.md#instance-execution-model)). Callers observe completion through `GetCommandInvocation`. `stdout`, `stderr`, response code, start time, and end time are recorded on the invocation.

For public `SendCommand`, set `TimeoutSeconds` to a delivery/start allowance from 30 to
2,592,000 seconds. The default is 3,600 seconds. Floci does not automatically expire
commands waiting for an agent, so a command that is never delivered can remain pending
indefinitely. The document's execution allowance and internal CodeDeploy hook budgets
are separate.

If the target is not a Floci EC2 container in the Region of the request, or if the document is not supported for direct execution, Floci falls back to the SSM agent polling flow. In that mode, `SendCommand` queues an ec2messages payload and the invocation completes after an agent calls `SendReply`. A command for an instance of another Region stays pending, because the instance's agent asks for commands in its own Region.

With IAM enforcement on, `ssm:SendCommand` requires permission on the document and on every instance or managed node in
`InstanceIds`. A policy can name an instance by its ARN or by a tag, as in the
[Run Command guide](https://docs.aws.amazon.com/systems-manager/latest/userguide/run-command-setting-up.html):

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": "ssm:SendCommand",
      "Resource": "arn:aws:ssm:*:*:document/*"
    },
    {
      "Effect": "Allow",
      "Action": "ssm:SendCommand",
      "Resource": "arn:aws:ec2:*:*:instance/*",
      "Condition": {"StringLike": {"ssm:resourceTag/Finance": ["WebServers"]}}
    }
  ]
}
```

A command for an ID that is neither an instance's (`i-`) nor a managed node's (`mi-`) is then refused with
`ValidationException`, as on AWS. Without enforcement such an ID is accepted.

Background execution retains the issuing account and region. Agent queues and message correlations
use that same account, region and instance identity; polling or completing a message from another
account or region leaves the owner's work untouched. Pending messages remain in memory and are lost
on restart.

!!! note "Managed instance registration is independent of EC2 and IMDS"
    Registering a container's SSM agent with `UpdateInstanceInformation` only creates the managed instance record. It does not create an EC2 instance, does not install the link-local `169.254.169.254` proxy in the container, and does not register the container with the [EC2 IMDS server](ec2.md#imds-and-ssm-managed-instances). A container that was only registered with SSM therefore has no working IMDS endpoint and no instance profile credentials, and `SendCommand` against it uses the agent polling flow rather than direct execution.

    To get a container that both answers IMDS and runs `SendCommand` directly, launch it with EC2 `RunInstances` first and then register that same container's SSM agent. Floci logs a warning when an agent registers from a container that is not backed by a Floci EC2 instance.

Direct command output follows the AWS inline output limits: first 24,000 characters of stdout and first 8,000 characters of stderr. Commands that exceed their execution budget are constrained inside the target container when the container has the `timeout` command available, and terminal timeout results are marked `TimedOut` with `StatusDetails` set to `Execution Timed Out`; commands with nonzero exit codes are marked `Failed`.

### Shell command timeout budgets

For public `SendCommand` requests using the exact `AWS-RunShellScript` document name,
`TimeoutSeconds` is the delivery/start allowance. `Parameters.executionTimeout` is a separate
execution allowance, defaulting to 3600 seconds and accepting one decimal string from 1 to
172800. The direct worker uses this execution allowance; agent payloads retain the public
document's 3600-second default and carry an explicit parameter unchanged.

`Command.TimeoutSeconds` still reports the delivery allowance. `ExpiresAfter` includes both
allowances for these shell requests. This corrects metadata and execution budgets; it does not
add automatic delivery expiration, restart recovery, cleanup retries or late-start fencing.
Internal CodeDeploy hook budgets and non-shell document handling keep their existing behavior.
Missing or empty `commands`, malformed shell parameter wire shapes and invalid execution limits
are refused before command creation
with `InvalidParameters`/HTTP400. This is Floci's chosen mapping; exact AWS error wording and
empty-list normalization were not observed live. Other document parameters and delivery-timeout
coercion/upper-bound handling are not a complete document-schema implementation. A parameter
value that is not a list, such as `"executionTimeout": "5"`, is refused earlier by the request
check below, with `SerializationException`.

## Request bodies

Every request body of an operation Floci serves is checked against botocore's Systems Manager
request shapes, vendored by `tools/aws/regen_ssm_shapes.py`, before it is read; an operation Floci
does not serve is answered with `UnsupportedOperation` whatever its body holds. A boolean member
given anything but a JSON boolean or the text `true` or `false` in any case, such as
`"Overwrite": 1` or `"Recursive": 1`, is refused with `SerializationException`, so it cannot
overwrite a parameter or walk a path as `true` while its condition key, such as `ssm:Overwrite` or
`ssm:Recursive`, carries no value. `"WithDecryption": "TRUE"` decrypts, and asks for `kms:Decrypt`,
as `true` does. A structure, list or map of the wrong kind is refused the same way, so
`"AccountIdsToAdd": "444444444444"` gets `Expected list or null`. Systems Manager's own wording for
this error has not been measured; Floci answers as KMS's JSON deserializer was measured to,
`NUMBER_VALUE can not be converted to a Boolean` for a number.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_SSM_ENABLED` | `true` | Enable SSM and its `ec2messages` and `ssmmessages` routes |
| `FLOCI_SERVICES_SSM_MAX_PARAMETER_HISTORY` | `5` | Number of parameter versions retained per parameter |
| `FLOCI_STORAGE_SERVICES_SSM_MODE` | *(global default)* | Storage mode override for SSM (`memory`, `persistent`, `hybrid`, `wal`) |
| `FLOCI_STORAGE_SERVICES_SSM_FLUSH_INTERVAL_MS` | `5000` | Flush interval for `hybrid`/`wal` storage modes (milliseconds) |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Store parameters
aws ssm put-parameter --endpoint-url $AWS_ENDPOINT_URL \
  --name /app/db/host --value "localhost" --type String

aws ssm put-parameter --endpoint-url $AWS_ENDPOINT_URL \
  --name /app/db/password --value "secret" --type SecureString

# Retrieve
aws ssm get-parameter --endpoint-url $AWS_ENDPOINT_URL \
  --name /app/db/host

aws ssm get-parameters-by-path --endpoint-url $AWS_ENDPOINT_URL \
  --path /app/ --recursive

# Delete
aws ssm delete-parameter --endpoint-url $AWS_ENDPOINT_URL \
  --name /app/db/host

# Run a shell command on a Floci EC2 instance
aws ssm send-command --endpoint-url $AWS_ENDPOINT_URL \
  --instance-ids i-0123456789abcdef0 \
  --document-name AWS-RunShellScript \
  --parameters commands='["echo hello"]'
```

## Public AMI Parameters

AWS publishes AMI id lookup parameters under `/aws/service/ami-amazon-linux-latest/` and EKS
optimized node AMI lookup parameters under `/aws/service/eks/optimized-ami/` in every account,
and tools such as Terraform, Karpenter and eksctl read them without any setup. Floci answers the
documented Amazon Linux 2 and Amazon Linux 2023 names from its EC2 image catalog across supported
architectures and Kubernetes versions, so `GetParameter`, `GetParameters` and `GetParametersByPath`
resolve them to the catalog's AMI ids. As on AWS they are read-only and belong to no account,
so they do not appear in `DescribeParameters`.

Each recommended EKS optimized AMI path also has a `recommended/release_version` leaf, which
the EKS managed node group Terraform module reads by default. As on AWS its value is the
Kubernetes patch version and the AMI build date, such as `1.34.1-20230315`: the patch version
Floci runs for that Kubernetes version and the catalog image's creation date.

Floci also answers the Amazon Linux 2023 ECS optimized AMI `recommended/image_id` and
`recommended` parameters under `/aws/service/ecs/optimized-ami/`. The image ID points to
the catalog's x86_64 Amazon Linux 2023 image. The `recommended` value is JSON with the
matching image ID and name; its ECS agent and runtime versions are `unknown` because
the catalog image is synthetic and does not represent an installed ECS runtime.

Canonical's Ubuntu Server AMI parameters under `/aws/service/canonical/ubuntu/server/`
resolve too, by version or codename, each at `stable/current`:

- `26.04`/`resolute` and `24.04`/`noble`: amd64 and arm64, `ebs-gp3`
- `22.04`/`jammy` and `20.04`/`focal`: amd64, `ebs-gp2`

```bash
aws ssm get-parameter --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64
aws ssm get-parameter --name /aws/service/eks/optimized-ami/1.31/amazon-linux-2023/x86_64/standard/recommended/image_id
aws ssm get-parameter --name /aws/service/eks/optimized-ami/1.31/amazon-linux-2023/x86_64/standard/recommended/release_version
aws ssm get-parameter --name /aws/service/ecs/optimized-ami/amazon-linux-2023/recommended/image_id
aws ssm get-parameter --name /aws/service/canonical/ubuntu/server/24.04/stable/current/amd64/hvm/ebs-gp3/ami-id
```

## Secrets Manager References

`GetParameter` and `GetParameters` answer `/aws/reference/secretsmanager/<secret-id>` from
Secrets Manager, so an application, an ECS task secret or a CodeBuild `parameter-store`
variable can read a secret through Parameter Store.
The answer is a `SecureString` with the secret's value and ARN and `Version` 0, and
`SourceResult` carries the Secrets Manager `GetSecretValue` result as a JSON string, without
`secretBinary` for a binary secret. A
`:<version-id>` or `:<staging-label>` suffix, such as `:AWSPREVIOUS`, selects a version and is
echoed as `Selector`. As on AWS, `WithDecryption` must be true, and a missing secret is
`ParameterNotFound`; `GetParameters` lists a reference it cannot answer in `InvalidParameters`.
With IAM enforcement on, the caller also needs `secretsmanager:GetSecretValue` on the secret,
and a refusal fails the whole call with a `ValidationException`, as it does on AWS. The user
guide says "If you reference a Secrets Manager secret in a Parameter Store parameter, and you
don't have permission to access that secret, then the reference fails", and the Amazon ECS
developer guide lists `secretsmanager:GetSecretValue` as "Required if [...] your Systems Manager
Parameter Store parameter is referencing a Secrets Manager secret".
`tools/aws/fetch_ssm_secret_references.py` vendors both pages, with the reserved path and the
two operations that read a reference, and the IAM tables take the check from them.

```bash
aws ssm get-parameter --name /aws/reference/secretsmanager/my-app/api-key --with-decryption
```

## Parameter ARNs

A parameter's ARN is `arn:<partition>:ssm:<region>:<account>:parameter/<name without leading slash>`
for both a top-level name such as `db-host` and a path such as `/app/db/host`, as on AWS.
The CloudFormation `Arn` attribute of an `AWS::SSM::Parameter` is the same ARN, and
`AddTagsToResource`, `ListTagsForResource` and `RemoveTagsFromResource` accept it as `ResourceId`
when it names the request's partition, region and account; an ARN naming another one fails with
`InvalidResourceId`. An ECS container secret's `valueFrom` accepts it too.

`GetParameter` and `GetParameters` accept the returned ARN, optionally followed by
`:version` or `:label`, for parameters in the caller's account and request region.
Batch reads keep unresolved inputs in `InvalidParameters` in their original form.
An ARN whose resource is `parameter//<name>` names `//<name>`, never `/<name>`.
ARNs naming another account, region or partition never resolve to a same-name local
parameter. Cross-account shared parameters are not modeled. Secrets Manager
references continue to use `/aws/reference/secretsmanager/<secret-id>`, not a
parameter ARN.

## Parameter Resource Policies

`PutResourcePolicy`, `GetResourcePolicies` and `DeleteResourcePolicy` take the parameter ARN as
`ResourceArn`. Only an Advanced-tier parameter can have a policy, and it has at most one; a
`SecureString` encrypted with the default `aws/ssm` key cannot have one.
`PutResourcePolicy` returns the policy's `PolicyId` and `PolicyHash`; updating or deleting the
policy takes both, and a hash that is no longer current fails with
`ResourcePolicyConflictException`. A policy over 1024 bytes fails with
`ResourcePolicyLimitExceededException`, and a document that is not a JSON object with
`MalformedResourcePolicyDocumentException`. An overwriting `PutParameter` keeps the policy, and
is refused with `ResourcePolicyInvalidParameterException` when it would leave the policy on a
parameter that could not take one; deleting the parameter removes it. With IAM enforcement on, the three actions are checked against
the parameter `ResourceArn` names. Floci stores the policy but does not evaluate it against callers
or create the AWS RAM resource share AWS makes for a shared parameter.

## Parameter Types

All AWS parameter types are accepted: `String`, `StringList`, `SecureString`.
An overwrite that omits `Type` keeps the parameter's stored type, as on AWS.
AWS requires `Type` when a parameter is created. Floci differs here: a create without a
`Type` is accepted and stored as a `String`.

`PutParameter` encrypts a `SecureString` with Floci's KMS under the parameter's key
(`alias/aws/ssm` when none was given), with the encryption context `PARAMETER_ARN` set to the
parameter's ARN, as AWS does. A read without `WithDecryption` (`GetParameter`, `GetParameters`,
`GetParametersByPath`, `GetParameterHistory`) returns that ciphertext, the same one on every read
of a version, and KMS `Decrypt` with that context returns the plaintext. With `WithDecryption`
the plaintext is returned: Parameter Store has KMS decrypt the value, which is the key's use
`GetKeyLastUsage` reports.

A Standard value is encrypted with KMS `Encrypt`. An Advanced one is encrypted as AWS does, "To
encrypt and decrypt advanced SecureString parameters, Parameter Store uses envelope encryption with
the AWS Encryption SDK": KMS `GenerateDataKey` gives a data key under the parameter's key, and the
value is stored as an AWS Encryption SDK message (an unsigned AES-256-GCM suite, framed) carrying
that data key encrypted, with the `PARAMETER_ARN` context. A read without `WithDecryption` returns
the message, which the AWS Encryption SDK decrypts, and a decrypting read has KMS decrypt its data
key ("This requires a call to AWS KMS to decrypt the encrypted data key").

With `FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true`, a read with `WithDecryption` needs the
caller's `kms:Decrypt` on the key, whichever of the four reads it is. The AWS KMS developer guide:
"When you use WithDecryption, Parameter Store calls the AWS KMS Decrypt operation on your behalf",
and "To decrypt either type of SecureString parameter value, the user needs kms:Decrypt
permission". The request is checked as one Parameter Store makes for the caller, with
`kms:ViaService` naming Parameter Store's endpoint in the Region and
`kms:EncryptionContext:PARAMETER_ARN` the parameter's ARN, against the caller's policies and the
key's. A caller without it gets `AccessDeniedException` with status 400, as the Systems Manager
user guide gives the error. The `aws/ssm` key needs no `kms:Decrypt` of a caller of its account: the
user guide says it "grants Decrypt permission to all IAM principals in the AWS account", and its key
policy holds the statement the KMS developer guide gives an AWS managed key, letting them use it
through Parameter Store ([KMS](kms.md#aws-managed-keys)). An explicit Deny in the caller's policies
still refuses the read, and a caller of another account is refused. A key KMS refuses to use, disabled
or pending deletion, fails the read with `InvalidKeyId` and KMS's message ("Parameter Store
returns an InvalidKeyId exception with a detailed error message from AWS KMS"), and
`GetParameters` lists such a parameter in
`InvalidParameters` instead: "A SecureString whose KMS key is disabled or deleted is listed in
InvalidParameters instead". Which reads need what, when, and the context
come from the generated table's `forwarded` entries ([IAM](iam.md)), from the developer guide's
Parameter Store page (`tools/aws/fetch_ssm_kms_permissions.py` vendors its sentences).

A `PutParameter` writing a `SecureString` is checked the same way, before anything is stored, for
what it has Parameter Store ask KMS for by the tier it leaves the parameter in: "To encrypt a
standard SecureString parameter value, the user needs kms:Encrypt permission. To encrypt an advanced
SecureString parameter value, the user needs kms:GenerateDataKey permission". The tier is the one
the write answers with, so an `Intelligent-Tiering` write of a value only the Advanced tier holds, or
an overwrite of an Advanced parameter that names no `Tier`, needs `kms:GenerateDataKey`. Which
action each tier needs comes from the same table, whose entries the fetcher reads off the user
guide's `Tier` sentences. A refused write leaves the parameter as it was.

An [API Gateway](api-gateway.md) `AWS` integration reading a parameter is checked the same way, as the
role its `credentials` name, or as the request's signer where they pass the caller through: the role
or the signer needs `kms:Decrypt` on the key, and `secretsmanager:GetSecretValue` on the secret a
[Secrets Manager reference](#secrets-manager-references) names, decided with the keys the secret
gives, its tags as `aws:ResourceTag` among them. One writing a `SecureString` needs the write's KMS
action, as above. The `aws/ssm` key is decided by its key policy, as
for a signer: a role of its account needs no `kms:Decrypt` of its own, an explicit Deny in the
role's policies refuses the read, and a role of another account is refused. An integration with no
`credentials` is checked for neither.

!!! note
    The encryption applies to what the API returns, not to storage: Floci saves each
    `SecureString` version's plaintext alongside its ciphertext, so the plaintext stays readable in
    the persisted state files.

    A `KeyId` that Floci's KMS cannot use, which AWS would refuse on `PutParameter`, is accepted,
    and such a parameter is returned unencrypted. So is a parameter version stored before Floci
    encrypted `SecureString` values. A read with
    `WithDecryption` returns such a value as stored where KMS holds no key by that `KeyId`; one KMS
    holds but refuses, such as a disabled key, fails the read with `InvalidKeyId` as above.

## Parameter Store Change events

Like AWS, Floci publishes a `Parameter Store Change` event (`source: aws.ssm`) to the account's
**default** EventBridge bus after a successful parameter write, so a rule matching `aws.ssm` fires
from Parameter Store activity. `resources` holds the parameter ARN, and the event carries the
account and region of the call.

| Call | Events | `detail` |
|---|---|---|
| `PutParameter`, new name | one `Create` | `operation`, `name`, `type`, and `description` when set |
| `PutParameter` overwriting an existing name | one `Update`, even when the value is unchanged | as for `Create` |
| `DeleteParameter` | one `Delete` | as for `Create` |
| `DeleteParameters` | one `Delete` per deleted name, none for a missing name | as for `Create` |
| `LabelParameterVersion` | one `LabelParameterVersion` per valid label it attaches or moves | as for `Create`, from the labelled version, plus `label`, `fromVersion` (the version the label left as a string, `""` for a new label) and `toVersion` |
| `UnlabelParameterVersion` | one `UnlabelParameterVersion` when it removes a label, none otherwise | as for `Create`, from the unlabelled version, plus `labels` (the labels removed), `fromVersion` (that version as a string) and `toVersion` (`""`) |

Parameters a CloudFormation stack creates or deletes publish the same events. A call that fails,
such as a `PutParameter` on an existing name without `Overwrite`, publishes nothing, and so do
`AddTagsToResource`, a label already on the requested version and an invalid label. Publishing
is best effort: a delivery failure is logged and never fails or undoes the write.
