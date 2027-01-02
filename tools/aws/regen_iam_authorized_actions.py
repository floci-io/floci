#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-authorized-actions.json from AWS's Service Reference.

Under IAM enforcement a request that names its operation, in a Query `Action` or an `X-Amz-Target`
header, is authorized as `<namespace>:<Operation>`, the operation's own name. For most operations
that is the IAM action AWS checks, but not for all: SQS `SendMessageBatch` is authorized as
`sqs:SendMessage`, SNS `PublishBatch` as `sns:Publish`, and `sqs:SendMessageBatch` is not an IAM
action at all. A least-privilege policy AWS honours for a batch call is then denied, and a policy
naming the batch operation grants something AWS would not.

AWS publishes the mapping per service, in the `Operations` list of each Service Reference file:

    https://servicereference.us-east-1.amazonaws.com/            (the index of services)
    https://servicereference.us-east-1.amazonaws.com/v1/<svc>/<svc>.json

Each operation names the actions it is authorized by. Only one shape is vendored: an operation
authorized by exactly one action, of its own namespace under another name or of another namespace under
its own name, where no action of the operation's own name exists in its namespace. Everything else stays
authorized as the operation's own name, and each exclusion is deliberate:

- **Several actions.** `CreateAutoScalingGroup` lists `autoscaling:CreateOrUpdateTags` and
  `iam:PassRole` beside its own action, but AWS checks those only when tags or a role are passed,
  which the reference does not say. Requiring them all would deny calls AWS allows.
- **No action.** Elastic Beanstalk lists almost every operation with none, which is missing data,
  not operations that need no permission.
- **Another namespace, under another name.** A lone `iam:PassRole` is the side permission with the
  operation's own action missing from the data. One of the operation's own name under another namespace
  is vendored: the operation is authorized under that namespace. The IoT Jobs data plane's
  `StartCommandExecution`, which the reference lists under `iotjobsdata`, is `iot:StartCommandExecution`,
  and OpenSearch Service's `opensearch` operations are `es` actions of their names.
- **An action of the operation's own name exists.** Glue lists `CreatePartitionIndex` as
  authorized by `glue:UpdateTable` while also publishing `glue:CreatePartitionIndex`, and no source
  says which one AWS checks. A name differing only in case falls here too: IAM matches action
  names without regard to case, so it is not a different action. The file still records the
  reference's spelling (`spellings`: MemoryDB's CreateACL is `memorydb:CreateAcl`), which a denial
  names the action by.
- **A tagging action alone.** EC2 lists `CreateCapacityReservationDateChangeQuote` as authorized by
  `ec2:CreateTags` only, the tag-on-create permission with the operation's own action missing.

Two kinds of listed action do not count towards "exactly one":

- **A Billing console permission.** Budgets lists `CreateNotification` as authorized by
  `budgets:ModifyBudget` and `aws-portal:ModifyBilling`, and `DescribeBudgets` by
  `budgets:ViewBudget` and `aws-portal:ViewBilling`. The `aws-portal` actions gate the Billing
  console: the Service Authorization Reference has `aws-portal:UpdateConsoleActionSetEnforced`
  choosing "whether existing or fine-grained IAM actions will be used to control authorization to
  Billing, Cost Management, and Account consoles", and the Billing and Cost Management user guide
  says the `aws-portal` namespace "reached the end of standard support on July 2023" and that
  "Programmatic requests to AWS Cost Explorer, AWS Cost and Usage Reports, and AWS Budgets remains
  unaffected".
- **A tagging action beside one other.** Budgets lists `CreateBudget` as authorized by
  `budgets:ModifyBudget` and `budgets:TagResource`, and the tagging action is the tag-on-create
  permission: the Service Authorization Reference has `ModifyBudget` "Grants permission to create
  and modify budgets", adding "Creating a budget with tags also requires the 'budgets:TagResource'
  permission".

Where the reference gives an S3 operation no one answer, the S3 user guide's "Required permissions for
Amazon S3 API operations" does, copied unchanged into tools/aws/sources/s3-required-actions.json by
tools/aws/fetch_s3_required_actions.py (`s3_required`): an operation's one required action
(ListObjectsV2 is `s3:ListBucket`, CopyObject `s3:PutObject`), an "Account-level" row's for S3 Control's
operation of a name S3 shares (`authorizedByModel`: its GetPublicAccessBlock is
`s3:GetAccountPublicAccessBlock`), and an Either row's choice by whether the request names the
parameter its sentences name (`versioned`: GetObject is `s3:GetObjectVersion` with a `versionId`).
The one answer the reference gives an operation several SDK clients list, all their routes vendored,
is the namesake client's (`namesake_by_model`: S3's GetBucketLifecycleConfiguration is
`s3:GetLifecycleConfiguration`, botocore's S3 Control client documenting its own call as
`s3-outposts:GetLifecycleConfiguration`). Where neither says it, `MEASURED_BY_MODEL` and
`MEASURED_VERSIONED` give what the Service Authorization Reference's actions table does, quoted
with its link.

A request setting a precondition S3 checks against the object it replaces or deletes needs an action beside its
operation's own, which the S3 user guide's pages on conditional writes and conditional deletes say, copied unchanged
into tools/aws/sources/s3-conditional-requests.json by tools/aws/fetch_s3_conditional_requests.py (`preconditions`):
"To perform conditional writes with an HTTP If-Match header you must have the s3:PutObject and s3:GetObject
permissions", so PutObject, CopyObject and CompleteMultipartUpload with If-Match need s3:GetObject, as DeleteObject
does with an ETag (If-Match:* needing s3:DeleteObject alone) and DeleteObjects for each entry with one in its ETag
element, each on a request carrying what botocore says the operation's request requires (CompleteMultipartUpload
its uploadId). DeleteObjects names its versions in its entries, not its query, so the guide's choice for it is made
entry by entry: s3:DeleteObject, or s3:DeleteObjectVersion for an entry naming a VersionId (`perEntry`).
The Resource Groups Tagging API's writes need, on each resource they name, the tagging permission of the service that
owns it, as their API reference's minimum permissions say, copied unchanged into
tools/aws/sources/tagging-api-permissions.json by tools/aws/fetch_tagging_api_permissions.py: "In addition to the
tag:TagResources permission required by this operation, you must also have the tagging permission defined by the
service that created the resource". That action varies with the resource, so the `perEntry` row of each write names
no action: it names the side of src/main/resources/aws/iam-tagging-api-actions.json its handler reads for each
resource's type (`byResourceType`), and the members of its request botocore's model gives the resources in
(`resources`) and the tags or tag keys (`tags`, `tagKeys`), which the checks of a request read. The side is `tag` for a
request with tags and `untag` for one with tag keys.

Where the reference lists several actions for an operation of the Bedrock Runtime and none of its own name, the
operation's page in the Amazon Bedrock API reference says which one it is checked as, copied unchanged into
tools/aws/sources/bedrock-runtime-required-actions.json by tools/aws/fetch_bedrock_runtime_required_actions.py
(`required_actions`): Converse "requires permission for the bedrock:InvokeModel action on both the inference target
and the project", ConverseStream for `bedrock:InvokeModelWithResponseStream`, StartAsyncInvoke for
`bedrock:InvokeModel`. The others the reference lists beside it (`bedrock:ApplyGuardrail`, `bedrock:InvokeTool`,
`bedrock:CallWithBearerToken`) stay unchecked: neither source says when a request needs them. Where the reference
lists a Verified Permissions operation with no authorized action and no action of its own name, the operation's page
in the Verified Permissions API reference says which one authorizes it, copied unchanged into
tools/aws/sources/verifiedpermissions-required-actions.json by
tools/aws/fetch_verifiedpermissions_required_actions.py (`required_actions` too): "The BatchIsAuthorized operation
doesn't have its own IAM permission. To authorize this operation for AWS principals, include the permission
verifiedpermissions:IsAuthorized in their IAM policies."

Where the reference lists, among an operation's actions, one the operation needs only when its request sets a value,
the IAM user guide's page on source identity says when, copied unchanged into tools/aws/sources/sts-source-identity.json
by tools/aws/fetch_sts_source_identity.py (`companions`). AssumeRole lists `sts:SetSourceIdentity`, which "to specify a
source identity, principals (IAM users and roles) must have permissions to": the value passed in the request member the
page names for the operation, `SourceIdentity`, a member of its request in botocore, or carried by a chained caller as
the key its session's later requests carry, `aws:SourceIdentity`. And "when you assume a role with another role, called
role chaining, permissions for sts:SetSourceIdentity are required in both the permissions policy of the principal who is
assuming the role and in the role trust policy of the target role", so a chained caller's own permissions must allow it
whatever the target's trust policy grants (`callerPolicyWhenChained`). AssumeRoleWithSAML and AssumeRoleWithWebIdentity,
which the reference lists with no authorized actions, take the value from the assertion's attribute or the token's
claim the page names, and need the same action of a trust policy, "trust policies for all roles connected to an
identity provider (IdP) must have the sts:SetSourceIdentity permission", where the reference's action of the
operation's name takes the key the page says the value is present in the request as, `sts:SourceIdentity`. The page on
session tags, copied by tools/aws/fetch_sts_session_tags.py into tools/aws/sources/sts-session-tags.json, gives the
same two operations `sts:TagSession` of a trust policy, "trust policies for all roles connected to the identity
provider (IdP) passing tags must have the sts:TagSession permission", for the tags the assertion's
`https://aws.amazon.com/SAML/Attributes/PrincipalTag:{TagKey}` attributes or the token's `https://aws.amazon.com/tags`
claim pass, where the reference's action of the operation's name takes `aws:RequestTag/${TagKey}`.

A web identity token's claims are read as the condition keys of the role's trust policy, under the issuer's host and
path (`token.actions.githubusercontent.com:sub`), as the IAM user guide's page on condition keys maps them in its
Default tab, which it says to "use ... if your IdP is not listed in the tab options": each key, the claim it is read
from and, where the row's own sentence names one, the claim it is read from when that claim has no value ("If no value
is set for azp, the aud condition key maps to the aud claim"). The guide's page on creating an OIDC identity provider
names the claim the token's audience, which the provider's client IDs are checked against, is read from: "AWS STS will
use the value in the azp claim as the aud claim". Both are copied unchanged into
tools/aws/sources/sts-oidc-claim-keys.json by tools/aws/fetch_sts_oidc_claim_keys.py (`webIdentityClaims`).

The guide's page on identity-provider controls lists the OIDC providers whose issuer several organizations share, each
with the condition keys of which a role trusting it has to evaluate one: "These required claims, called
identity-provider controls, are evaluated by IAM during role creation and trust policy updates". Every row is copied
into tools/aws/sources/iam-shared-oidc-providers.json by tools/aws/fetch_iam_shared_oidc_providers.py
(`sharedOidcProviders`).

An identity pool limits its guests with session policies of its own: "The inline session policy restricts your user's
effective permissions from including access to any AWS services outside those in the following list", beside "an AWS
managed policy as a session policy". The Amazon Cognito developer guide gives the inline policy of the Regions enabled
by default, the actions every other Region's leaves out of it and the managed policy's name, all copied unchanged into
tools/aws/sources/cognito-guide.json by tools/aws/fetch_cognito_guide.py, beside every page of the guide
(`guestSessionPolicy`). The same guide says what an identity pool assumes a role with ("The role's trust policy must
allow the sts:AssumeRoleWithWebIdentity action for the cognito-identity.amazonaws.com principal"), the member taking its
token ("You can submit this token as the WebIdentityToken parameter in an AssumeRoleWithWebIdentity request") and the
session policies a guest's request adds ("an Inline session policy and an AWS managed session policy"), and AWS's
evaluation suite measures the session's name; botocore's request gives the member taking each, as its first sentence
names it (`identitySessions`).

IAM Roles Anywhere opens a role session for the holder of a certificate, with no request of the caller's to STS:
botocore models no CreateSession and the Service Reference lists no action of it. The IAM Roles Anywhere User Guide says
what the role's trust policy must grant ("The policy must grant the permissions: sts:AssumeRole, sts:SetSourceIdentity,
sts:TagSession"), what the session's source identity is ("We define a source identity prefix as follows"), the mapping
rules a profile starts with ("Default mapping rules in a JSON format") and the principal tags the certificate's values
become ("aws:PrincipalTag/x509Subject/CN"). tools/aws/fetch_rolesanywhere_guide.py copies every page of the guide into
tools/aws/sources/rolesanywhere-guide.json, deriving each of them from it, by the service principal the guide names
(`roleSessions`).

A resource's policy can lock out the principal attaching it. The Amazon Aurora DSQL User Guide lists what a cluster's
policy must meet when it is attached, among them "It doesn't deny you both dsql:PutClusterPolicy and
dsql:DeleteClusterPolicy.", and names the member attaching such a policy anyway ("set bypassPolicyLockoutSafetyCheck to
true"). tools/aws/fetch_dsql_guide.py copies every page of the guide into tools/aws/sources/dsql-guide.json, deriving
both from it, and the actions are kept by their namespace (`policyLockouts`).

Amazon EC2 Auto Scaling publishes a group's notifications as its service-linked role. The EC2 Auto Scaling User Guide
names the role's permissions policy and what it allows by namespace ("The role permissions policy,
AutoScalingServiceRolePolicy, allows Amazon EC2 Auto Scaling to complete the following actions: ... sns - Publish
notifications to Amazon SNS when instances launch or terminate."); tools/aws/fetch_autoscaling_guide.py copies every
page of the guide into tools/aws/sources/autoscaling-guide.json, and the action is the one of that namespace the AWS
managed policy allows, by the service principal the role trusts (`serviceRoleNotifications`).

CloudFormation reads another stack's outputs for a Fn::GetStackOutput through the role it names. The AWS CloudFormation
Template Reference says what that role must be allowed ("The ARN of an IAM role with cloudformation:DescribeStacks
permissions on the referenced stack"); tools/aws/fetch_cfn_template_reference.py copies every page of the guide into
tools/aws/sources/cfn-template-reference.json, deriving the action from it (`getStackOutputRole`).

Lambda reads a Web Function revision's code package from Amazon S3 as its service principal, and checks it may when
the revision is created. The AWS Lambda Developer Guide says what that principal must be granted ("The bucket policy
must grant the Lambda service principal (lambda.amazonaws.com) s3:GetObject and s3:GetObjectVersion permissions");
tools/aws/fetch_lambda_permissions.py copies every page of the guide into tools/aws/sources/lambda-permissions.json,
and the action it reads the package as is the one of the two whose operation naming a version is checked as the other,
as the `versioned` section gives it (`codePackageReads`).

AWS AppSync takes on the role a data source names to call the service behind it. The AWS AppSync GraphQL Developer
Guide gives that role's policy ("...or choose an existing role that has the following inline policy:"
lambda:InvokeFunction on the function; "For the role, you can either have AWS AppSync create a new role or create one
with a policy similar to the one below:" rds-data:ExecuteStatement on the cluster and secretsmanager:GetSecretValue on
the secret); tools/aws/fetch_appsync_guide.py copies every page of the guide into tools/aws/sources/appsync-guide.json,
and each action is kept with the resource type the Service Reference gives it that the statement's resource fits
(`dataSourceRoleActions`).

A service reading a secret does so as a role, or as its caller, whose policy its guide gives: the AWS Database
Migration Service User Guide the policy of an endpoint's SecretsManagerAccessRoleArn ("...as in the following example."
secretsmanager:GetSecretValue on the secret), the Amazon Redshift Database Developer Guide the policy of a federated
query's role ("Create a policy with JSON similar to the following." under "To retrieve the secret, you need list and
read actions."), and the Amazon Redshift Management Guide what the policy of a user of the Data API allows ("Consider
the following requirements of the IAM policy associated with the user:" secretsmanager:GetSecretValue to authenticate
with a secret). tools/aws/fetch_dms_guide.py, fetch_redshift_database_guide.py and fetch_redshift_management_guide.py
copy every page of each guide, and what each gives is kept by the namespace of its service, in the shape of a guide's
role (`secretReaders`).

A service publishing event notifications to a topic refuses a subscription naming a topic it may not publish to, as
botocore documents the error of each such service ("You do not have permission to publish to the specified Amazon SNS
topic.", Redshift's SNSNoAuthorizationFault); the action of the topic's service's operation the sentence's verb names
is kept by the namespace of the service publishing (`topicPublishActions`).

A resource's own permissions grant a principal actions on it, as a guide's example of the operation granting them
does: the Amazon Quick Sight Developer Guide's UpdateDashboardPermissions ("Following is an example AWS CLI command for
this operation." granting quicksight:DescribeDashboard, QueryDashboard and ListDashboardVersions);
tools/aws/fetch_quicksight_guide.py copies every page of the guide, and the grant is kept by the namespace, with the
resource type the Service Reference gives the granting operation's action (`resourceGrants`).

A scheduled action runs an operation of its service as the role it names, which the scheduler assumes, as botocore
documents the role ("This IAM role must have permission to run the Amazon Redshift API operation in the scheduled
action. This IAM role must allow the Amazon Redshift scheduler (Principal scheduler.redshift.amazonaws.com) to assume
permissions on your behalf.") and the target beside it ("A JSON format string of the Amazon Redshift API operation with
input parameters."), each member of the target naming the operation it runs; the principal and each target's operation
are kept by the namespace of the service (`scheduledActionTargets`).

A service sharing its resources with other accounts by a resource policy documents the operation putting one
("Currently, you can use policies to share snapshots across Amazon Web Services accounts.") with an example policy of
a share ("For example, the following policy grants a user authorization to restore a snapshot." allowing
redshift-serverless:RestoreFromSnapshot); the actions that example allows are what a policy shares a resource with,
kept by the namespace of the service (`sharingPolicyActions`).

An API Gateway integration, or a Lambda authorizer, invokes its function by the URI it names. The Amazon API Gateway
Developer Guide gives that URI's format and says which part of it is a path of Lambda's REST API ("The part after
arn:aws:apigateway:api-region:lambda:path/, namely, /2015-03-31/functions/arn:aws:lambda:lambda-region:account-id:
function:lambda-function-name/invocations, is the REST API URI path of the Lambda Invoke action");
tools/aws/fetch_apigateway_guide.py copies every page of the guide into tools/aws/sources/apigateway-guide.json, and
the route of `rest-routes.json` that takes that path is kept with the one label it carries the function in
(`integrationInvokePaths`), so an integration naming the function alone is read as the URI the guide gives.

The AWS STS API reference names the claims a web identity token names and limits its session with, beside the
RoleSessionName and DurationSeconds parameters: "When the token carries that claim, its value names the session;
otherwise the RoleSessionName parameter names it", the two having to agree, and "AWS STS uses the lower of the claim
and the duration the request asks for", with the codes STS answers a request naming no session or two, and a claim
outside what it takes, with. Beside RoleArn it names the claim listing the roles a token may assume, "the claim's list
of role ARNs must include the value of this parameter", and the key that claim sets, sts:RoleAuthorizedByIdp, whose
entry in the IAM User Guide gives the claim's array and delimited formats and the key's value with the claim and
without it. tools/aws/fetch_sts_web_identity_session_claims.py copies those sentences unchanged into
tools/aws/sources/sts-web-identity-session-claims.json (`webIdentitySession`).

CloudWatch's Prometheus-compatible PromQL endpoints are operations neither botocore nor the reference model. The
CloudWatch user guide's "IAM permissions for PromQL" table gives each endpoint path's required actions, and each
operation's page the paths its "Valid URIs" give, both copied unchanged into
tools/aws/sources/cloudwatch-promql-permissions.json by tools/aws/fetch_cloudwatch_promql_permissions.py
(`endpoint_operations`). Each operation is authorized as the first action its paths require, where the reference lists
the action and no operation or action of the operation's own name: GetSeries and GetLabels as `cloudwatch:ListMetrics`,
QueryMetrics as `cloudwatch:GetMetricData`. A further action its paths require is a companion every request needs
(`always`): "To execute PromQL queries, you need both cloudwatch:GetMetricData and cloudwatch:ListMetrics permissions".

A Lambda function URL is no operation of botocore's either, and the reference lists its action as a permission only.
The Lambda developer guide's "Control access to Lambda function URLs" names, for each auth type a URL takes, the actions
an invocation needs ("users who need to invoke your Lambda function URL must have the lambda:InvokeFunctionUrl and
lambda:InvokeFunction permissions"), with an example policy granting them under the condition keys an invocation
carries, both copied unchanged into tools/aws/sources/lambda-function-url-permissions.json by
tools/aws/fetch_lambda_function_url_permissions.py (`functionUrlInvocation`). Each key's value is read from the stored
URL botocore's GetFunctionUrlConfig answers with, the one the page says the key describes, or is the one value every
example gives it.

Calling a deployed API Gateway API is no operation of botocore's either. The API Gateway developer guide says a caller
of a REST API method under user authentication needs IAM policies permitting it to invoke the method, names the
actions those policies hold and what each is used for, and says an HTTP API route under IAM authorization is invoked
only for a client with the namespace's permission, and says a WebSocket API's IAM authorization is a REST API's with
exceptions, among them the ARN format of a route, and says what each kind of API's Lambda authorizer returns, copied
into tools/aws/sources/apigateway-invoke-permissions.json by tools/aws/fetch_apigateway_invoke_permissions.py
(`executeApiInvocation`): the action used for that call, which the reference must list, the ARN of the WebSocket route
it is checked on, and the action the policy a Lambda authorizer returns is checked for.

An event source mapping reads its Amazon SQS queue as the function's execution role, which no operation of botocore's
says either. The Lambda developer guide's page on an SQS event source mapping names the AWS managed policy holding what
that role needs ("The AWSLambdaSQSQueueExecutionRole AWS managed policy includes the permissions that Lambda needs to
read from your Amazon SQS queue"), copied unchanged into tools/aws/sources/lambda-sqs-mapping-permissions.json by
tools/aws/fetch_lambda_sqs_mapping_permissions.py (`eventSourceMappingRoleActions`): the actions of the policy's
document in the managed policy catalog that the reference lists on the resource type the sentence reads, in the
document's order. The record of a batch the mapping discards is sent to its OnFailure destination as the same role, and
the guide's pages on Kinesis and DynamoDB streams list what that needs ("For an S3 destination: s3:PutObject and
s3:ListBucket"), which the same script copies into the same file (`onFailureDestinationRoleActions`).

An ElastiCache, MemoryDB, RDS or Aurora DSQL user whose authentication mode is IAM signs in with an IAM authentication
token, a presigned request its client hands over as the password, and the connection is no operation of botocore's
either. Each guide's page on IAM authentication names the action the connection needs and what it is granted on ("The
IAM identity needs an associated policy to grant the elasticache:Connect action to the ElastiCache cache and ElastiCache
user"), with example policies granting it by ARN, copied unchanged into tools/aws/sources/iam-auth-token-permissions.json by
tools/aws/fetch_iam_auth_token_permissions.py (`authTokens`). The action is kept as the reference spells it, where every
resource the example grants it on fits the ARN format of a resource type the reference lists for it. The page's
sentences listing the global condition keys a connection carries ("When using IAM authentication with replication
groups, aws:SourceIp and aws:ResourceTag/%s (from associated replication groups and users) are supported") give those
keys to the one resource type of the action whose name the sentence's resources spell, their words run together. A
guide naming another action for a database role of its own ("Use dsql:DbConnectAdmin if you're using the admin role")
gives that role its action, also kept as the reference spells it.

A call to Amazon Bedrock made with an API key, a bearer token sent in place of a signature, is checked for the action
controlling the use of a key as well as its own. The guide's page on controlling API keys pairs that action with its
condition key ("Use bedrock:bearerTokenType with bedrock:CallWithBearerToken") and gives the key's value for each kind
of key ("SHORT_TERM - Specifies short-term Amazon Bedrock API keys in the condition"), copied unchanged into
tools/aws/sources/iam-bearer-token-permissions.json by tools/aws/fetch_iam_bearer_token_permissions.py
(`bearerTokens`). The action and the key are kept as the reference spells them, where it lists the key among the
action's condition keys.

A user guide may say an operation needs an action of another namespace beside its own, which neither botocore nor the
reference says: the AWS CodeArtifact guide's "Both the sts:GetServiceBearerToken and the
codeartifact:GetAuthorizationToken permissions are required to call the CodeArtifact GetAuthorizationToken API". Such
sentences, and each statement of the guides' example policies granting an action they name, with its condition, are
copied unchanged into tools/aws/sources/required-together-permissions.json by
tools/aws/fetch_required_together_permissions.py. Every request of the operation then needs the other action
(`companions`, `always`), checked on `*` where the reference gives that action no resource type (`anyResource`), with
each of the action's condition keys the request carries (`keys`): a member of the operation's request botocore names as
the key is (`sts:DurationSeconds` is CodeArtifact's `durationSeconds`, sent as the `duration` query parameter), or else
the one value every example statement's `StringEquals` gives the key (`sts:AWSServiceName` is
`codeartifact.amazonaws.com`). A key neither gives is carried by no request.

The Amazon Bedrock user guide's reranking permissions page gives, for each use of a reranker model, the actions the user
needs: "To use Rerank directly with a list of sources, the user role needs permissions to use both the bedrock:Rerank
and bedrock:InvokeModel actions", and a RetrieveAndGenerate using one bedrock:Rerank and bedrock:InvokeModel beside its
own, the latter "optionally scoped to the reranking models and to the models to use for generating responses". Its
table, and the path of each member of each Agents for Amazon Bedrock Runtime request whose sentence in the API reference
names such a model ("The ARN of the reranker model."), are copied into
tools/aws/sources/bedrock-reranking-permissions.json by tools/aws/fetch_bedrock_reranking_permissions.py. An operation
the reference authorizes as a use's own action alone then needs each other action when its request names a reranker
model at one of those paths (`companions`, `member`), on `*` where the reference gives the action no resource type, or
else on what the request names at the paths of the models the page scopes it to (`on`), of the types the reference gives
it (`types`). Each path is checked against botocore's request shapes; the knowledge base service role's permissions are
not the caller's, and are left out.

Its trusted access programs page says "For organization scope, [...] The caller needs permission for
organizations:DescribeOrganization", and each program page's caller permissions give the organization's and a project's
data retention storage the actions their callers need beside the operation's own, by storage path:
"bedrock:*OrganizationDataRetentionStorage, plus organizations:DescribeOrganization on *" and
"bedrock:*ProjectDataRetentionStorage, bedrock:UpdateProject, and bedrock:GetProject on the project ARN". Both are
copied into tools/aws/sources/bedrock-scope-permissions.json by tools/aws/fetch_bedrock_scope_permissions.py, with each
operation whose API reference page says it "requires operation permission and management-account or Bedrock-specific
delegated-administrator authority". Every request of such an operation needs the caller's action, on `*`; a storage
operation needs a row's other actions when the label of its URI the row's path gives a value has that value
(`/modelProvider`, `openai`), on `*` or on the resource of the type the row names whose ARN the operation acts on. No
page names the service principal Bedrock's delegated administrators are registered for, so the action a caller in a
delegated administrator account also needs, organizations:ListDelegatedAdministrators, is not generated.

Its prerequisites for model inference give "bedrock:RenderPrompt – Required to invoke a prompt from Prompt
management", and its CloudTrail page says RenderPrompt "renders prompts, created using Prompt management, for model
invocation (InvokeModel(WithResponseStream) and Converse(Stream))". Both, and the path of each member of each Amazon
Bedrock Runtime request one of whose items in the API reference says "If you use a prompt created through Prompt
management, specify the ARN of the prompt version.", are copied into tools/aws/sources/bedrock-prompt-permissions.json
by tools/aws/fetch_bedrock_prompt_permissions.py. Each of those operations then needs the action on what its request
names at those paths (`on`, the label `/modelId` of its URI), of the types the reference gives it (`types`, `prompt`
and `prompt-version`), and nothing more when they name no prompt. Each path is checked against botocore's request
shapes.

A package manager reads from an AWS CodeArtifact repository through the repository's endpoint, with a token
GetAuthorizationToken gave, in requests that are no operation of botocore's. The guide's permissions reference says
which action those reads need: "codeartifact:ReadFromRepository  Required to read from a repository using a package
manager client", on the repository. Its rows are copied unchanged into tools/aws/sources/codeartifact-permissions.json
by tools/aws/fetch_codeartifact_permissions.py, and each action a row says so of is one a package manager's read of an
endpoint is checked for (`packageEndpoints`, `read`), on the one resource type the reference gives the action, whose
ARN format has to name the resource as the row's does. Its page on repository policies says what a publish is checked
for: "The codeartifact:PublishPackageVersion action is used to control permission to publish new versions of a package.
The resource used with this action must be a package." (`publish`), and what a publish of some formats needs beside it,
"NuGet: codeartifact:ReadFromRepository and specify the repository resource" and "Maven: codeartifact:PutPackageMetadata"
(`formatPublish`, by botocore's name of the format); the permissions reference says PutPackageMetadata is also
"Required ... to add or remove npm tags from npm package versions" (`tagChange`).

The file also lists, for each credential scope whose REST routes `rest-routes.json` reads, the actions
of that namespace the reference gives no resource type, from its `Actions`. A REST request
`IamActionRegistry` maps is checked as the operation whose route it matches only when that operation's
action is one of them. Floci checks a REST request on `*` until it reads the resources in its path, and
AWS authorizes such an action on `*` too, so the check is the one AWS makes. An action AWS authorizes on
a resource stays unchecked instead: checked on `*`, a grant scoped to its resource would be refused.
These are read from `Actions`, not `Operations`, because the reference lists the operations of one SDK
client per namespace: OpenSearch's are the `es` client's alone, none of the `opensearch` client's, whose
operations are named after `es` actions all the same.

It lists too, for those scopes, the operations a request on whose route is checked as the action its HTTP
method names, `authorizedByMethod`. API Gateway's management API is authorized by method: its developer
guide has "The API-managing Action expression has the format apigateway:action, where action is one of the
following API Gateway actions: GET, POST, PUT, DELETE, PATCH (to update resources)". The reference lists each
operation the actions of the methods its routes use, in v1 and v2 alike (`TagResource` is a PUT in v1 and a
POST in v2), beside actions AWS checks only when the request carries what they guard: the Service
Authorization Reference has `UpdateRestApiPolicy` as "an additional authorization control for managing an
API due to the sensitive nature of the resource policy", `AddCertificateToDomain` and
`RemoveCertificateFromDomain` alike for mTLS, `iam:PassRole` passes a role, and the developer guide has a
tagged resource's `PATCH` beside the tags' own method: "To update the tags for a resource, the user must have
PATCH permissions for that resource". An operation is listed when, for every route the vendored routes give
it, a shared controller's alternative included, the reference lists the action named after that route's
method, and the one-action shape above does not already name its action. An operation an action of whose
own name exists keeps it, as everywhere in this file: `CreatePortal` lists `apigateway:CreatePortal` beside
`apigateway:POST`. Each of the other actions is a companion of the operation where a source binds it to what its
request carries or what the resource it names holds (`apigateway_companions`); one no source binds is unbound.

It gives too, `scopeNamespaces`, the namespace a request is authorized under when the name it is signed or routed under
is no namespace. A client signs with the name its botocore model gives and reaches the endpoint its prefix names, and
neither is always the namespace the reference lists its operations under: the IoT data plane's client signs `iotdata`
and is listed under `iot`, the Jobs data plane's signs `iot-jobs-data` and is listed under `iotjobsdata`, Cloud
Control's signs `cloudcontrolapi` and is listed under `cloudformation`, and the Resource Groups Tagging API's signs
`tagging` and is listed under `tag`. A name that is a namespace keeps it: S3 signs a directory bucket's requests
`s3express`, a namespace of its own. The routes `rest-routes.json` reads are read under these namespaces too.

The endpoint is live rather than a pinned dependency, so a fresh generation is not byte-identical.
As with `regen_iam_action_resources.py`, what must hold is that nothing here is invented:

- `--check` is offline and structural: sorted, every name usable, every action in its own namespace and differing from
  the operation or of its name under another namespace, and the anchor cases still present; the actions without
  resource types are listed for exactly the scopes `rest-routes.json` reads routes for; and an operation authorized by
  method is one a route of its scope serves, named nowhere else here; every name `scopeNamespaces` moves is a usable
  name moved to another namespace; and `functionUrlInvocation` gives lambda: actions, each once, with each key's
  member or value; and `executeApiInvocation` gives one action, a WebSocket route's ARN format and a Lambda
  authorizer's policy action in its namespace; and `eventSourceMappingRoleActions` and
  `onFailureDestinationRoleActions` give each namespace its own actions, each once, the latter's with their ARN
  formats; and `exporterGrants` gives each exporter's request member its actions, each once with a resource type, its
  ARN format and the member it is decided for, and `clusterPolicyRefusals` a namespace's clusters refusing a cluster
  policy with actions of another namespace; `resourcePolicyActions` the only actions the policy of a type of resource
  may allow, and `brokerActions` what a message broker checks for each request of a client, and `graphqlInvocation`
  the one action a query of a GraphQL API is checked for; `credentialOperations` gives an operation, for each choice
  of request members, another operation; and `clientActions` the one action of a type of resource that no operation
  needs; and `authTokens` gives each namespace one action of its own, another of its own for each database role that
  names one, and global condition keys by resource type; and `bearerTokens` gives each namespace one action and one
  condition key of its own, with a different value of the key for each kind of key; and `packageEndpoints` gives each
  namespace the actions of its own a package manager's reads and publishes are checked for, and by format those a
  format's publish needs beside them and those changing a format's tags needs, each on one resource type.
- `--verify` is the real gate and needs the network. Every vendored entry must still be what AWS
  publishes for that operation, every action listed without resource types must still have none,
  every operation authorized by method must still list its routes' methods, `scopeNamespaces` must still be
  what the reference's clients and botocore's models give, `functionUrlInvocation` what the Lambda developer
  guide, the reference and botocore's function URL give, `executeApiInvocation` what the API Gateway developer guide
  and the reference give, `eventSourceMappingRoleActions` what the Lambda developer guide, the managed policy catalog
  and the reference give, `onFailureDestinationRoleActions` what the Lambda developer guide and the reference give,
  `credentialOperations` what botocore's Redshift Data API model documents,
  `exporterGrants` and `clusterPolicyRefusals` what the AMP user guide, the reference and botocore's AMP and MSK models
  give, `authTokens` what the ElastiCache, MemoryDB, RDS and
  Aurora DSQL guides and the reference give, `bearerTokens` what the Amazon Bedrock guide and the reference give, and
  `packageEndpoints` what the AWS CodeArtifact guide's pages, the reference and botocore's package formats give. An
  entry AWS has added is reported without failing: being behind leaves that operation authorized as its own name,
  or that route unchecked, which is where it was before this existed.

A property of a CloudFormation resource type is in no botocore model, and the type's schema lists its handlers'
permissions without saying which property needs which, so the operation whose effect a property puts into force is
`MEASURED_STACK_PROPERTIES`, each entry quoting AWS's recorded answer with its link (`stackProperties`). A stack's
AWS::DynamoDB::Table declaring KinesisStreamSpecification starts streaming to the stream it names, which is what
dynamodb:EnableKinesisStreamingDestination does, so the service-linked role that operation has DynamoDB create is
created for the stack too.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_authorized_actions.py           # rewrite the vendored file in place
    python3 tools/aws/regen_iam_authorized_actions.py --check   # offline: shape of the vendored file
    python3 tools/aws/regen_iam_authorized_actions.py --verify  # online: nothing in it is invented
    python3 tools/aws/regen_iam_authorized_actions.py --source-dir <dir>  # read saved <svc>.json files
"""
from __future__ import annotations

import argparse
import fnmatch
import functools
import html
import json
import re
import sys
import unicodedata
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

import fetch_rolesanywhere_guide
import fetch_tagging_api_permissions
from regen_partitions import latest_version, resolve_botocore_data
from regen_query_services import latest_model_dir, load_model
import vendored_sources

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-authorized-actions.json"
ROUTES = REPO_ROOT / "src/main/resources/aws/rest-routes.json"
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
# The S3 user guide's required actions of each S3 operation, as tools/aws/fetch_s3_required_actions.py copies them.
S3_REQUIRED = REPO_ROOT / "tools/aws/sources/s3-required-actions.json"
# The IAM user guide's page on source identity, as tools/aws/fetch_sts_source_identity.py copies it.
SOURCE_IDENTITY = REPO_ROOT / "tools/aws/sources/sts-source-identity.json"
# The IAM user guide's page on session tags, as tools/aws/fetch_sts_session_tags.py copies it.
SESSION_TAGS = REPO_ROOT / "tools/aws/sources/sts-session-tags.json"
# The IAM user guide's Default mapping of OIDC claims to condition keys, and its sentence naming the claim a token's
# audience is read from, as tools/aws/fetch_sts_oidc_claim_keys.py copies them.
WEB_IDENTITY_CLAIMS = REPO_ROOT / "tools/aws/sources/sts-oidc-claim-keys.json"
# The IAM user guide's table of shared OIDC providers, as tools/aws/fetch_iam_shared_oidc_providers.py copies it.
SHARED_OIDC_PROVIDERS = REPO_ROOT / "tools/aws/sources/iam-shared-oidc-providers.json"
# The Amazon Cognito developer guide, every page, the session an identity pool opens for an identity and the session
# policies of its guests, as tools/aws/fetch_cognito_guide.py copies it.
COGNITO_GUIDE = REPO_ROOT / "tools/aws/sources/cognito-guide.json"
# The IAM Roles Anywhere User Guide, every page, and the session it says the service opens for a certificate's holder,
# as tools/aws/fetch_rolesanywhere_guide.py copies it.
ROLESANYWHERE_GUIDE = REPO_ROOT / "tools/aws/sources/rolesanywhere-guide.json"
# The Amazon Aurora DSQL User Guide, every page, and the actions it says a cluster's policy may not deny the principal
# attaching it all of, as tools/aws/fetch_dsql_guide.py copies it.
DSQL_GUIDE = REPO_ROOT / "tools/aws/sources/dsql-guide.json"
# The Amazon EC2 Auto Scaling User Guide, every page, and its service-linked role with the namespace it publishes a
# group's notifications through, as tools/aws/fetch_autoscaling_guide.py copies it.
AUTOSCALING_GUIDE = REPO_ROOT / "tools/aws/sources/autoscaling-guide.json"
# The AWS CloudFormation Template Reference, every page, and the action the role a Fn::GetStackOutput names must be
# allowed, as tools/aws/fetch_cfn_template_reference.py copies it.
CFN_TEMPLATE_REFERENCE = REPO_ROOT / "tools/aws/sources/cfn-template-reference.json"
# The AWS Lambda Developer Guide, every page, with what Lambda's service principal must be granted on a Web Function
# revision's code package, as tools/aws/fetch_lambda_permissions.py copies it.
LAMBDA_PERMISSIONS = REPO_ROOT / "tools/aws/sources/lambda-permissions.json"
# The AWS AppSync GraphQL Developer Guide, every page, with the policies it gives the role a data source is accessed as,
# as tools/aws/fetch_appsync_guide.py copies it.
APPSYNC_GUIDE = REPO_ROOT / "tools/aws/sources/appsync-guide.json"
# The Amazon API Gateway Developer Guide, every page, with the URI an integration invokes a Lambda function by, as
# tools/aws/fetch_apigateway_guide.py copies it.
APIGATEWAY_GUIDE = REPO_ROOT / "tools/aws/sources/apigateway-guide.json"
# The AWS Database Migration Service User Guide, the Amazon Redshift Database Developer Guide and the Amazon Redshift
# Management Guide, every page, with the policy each gives the role or the caller its service reads a secret as, as
# tools/aws/fetch_dms_guide.py, fetch_redshift_database_guide.py and fetch_redshift_management_guide.py copy them.
DMS_GUIDE = REPO_ROOT / "tools/aws/sources/dms-guide.json"
REDSHIFT_DATABASE_GUIDE = REPO_ROOT / "tools/aws/sources/redshift-database-guide.json"
REDSHIFT_MANAGEMENT_GUIDE = REPO_ROOT / "tools/aws/sources/redshift-management-guide.json"
# The guide giving what a service reading a secret needs, by the namespace of the service, with the field of the
# guide's file holding it (`secretReaders`).
# The Amazon Quick Sight Developer Guide, every page, with what its example of UpdateDashboardPermissions grants a user,
# as tools/aws/fetch_quicksight_guide.py copies it.
QUICKSIGHT_GUIDE = REPO_ROOT / "tools/aws/sources/quicksight-guide.json"
SECRET_READER_SOURCES = {"dms": (DMS_GUIDE, "secretAccessRolePolicy"),
                         "redshift": (REDSHIFT_DATABASE_GUIDE, "federatedSecretPolicy"),
                         "redshift-data": (REDSHIFT_MANAGEMENT_GUIDE, "dataApiSecretRequirement")}
# What a guide's file gives of the session its service opens, which `roleSessions` keeps.
ROLE_SESSION_FIELDS = fetch_rolesanywhere_guide.SESSION_FIELDS
# The AWS STS API reference's sentences on the token claims naming, limiting and authorizing an AssumeRoleWithWebIdentity
# session, and the IAM User Guide's on the key the roles claim sets, as tools/aws/fetch_sts_web_identity_session_claims.py
# copies them.
WEB_IDENTITY_SESSION = REPO_ROOT / "tools/aws/sources/sts-web-identity-session-claims.json"
CLAIM_RE = re.compile(r"^[a-z][a-z0-9_]*$")
SESSION_CLAIM_RE = re.compile(r"^https://aws\.amazon\.com/[a-z][a-z0-9_]*$")
# The AWS Secrets Manager API reference's required permissions of each operation the Service Reference lists as
# authorized by another of its actions, as tools/aws/fetch_secretsmanager_required_permissions.py copies them.
REQUIRED_PERMISSIONS = REPO_ROOT / "tools/aws/sources/secretsmanager-required-permissions.json"
# Namespaces whose Service Reference document lists no operation, each with the vendored pages that pair its actions
# with operations (`with_vendored_operations`): S3 Express One Zone's, as tools/aws/fetch_s3express_permissions.py
# copies the user guide's table of directory bucket operations and each operation's API reference page.
VENDORED_OPERATION_SOURCES = {"s3express": REPO_ROOT / "tools/aws/sources/s3express-permissions.json"}
# Namespaces whose Service Reference document lists no operation and whose requests are another service's operations
# made through their endpoint, each with the vendored pages saying so (`with_listed_operations`): S3 Object Lambda's, as
# tools/aws/fetch_s3_object_lambda.py copies the S3 user guide's sentence and the Service Authorization Reference's
# links from each action to the S3 API reference.
LISTED_OPERATION_SOURCES = {"s3-object-lambda": REPO_ROOT / "tools/aws/sources/s3-object-lambda.json"}
# The page of an S3 API reference operation, named after it.
API_PAGE_RE = re.compile(r"https://docs\.aws\.amazon\.com/AmazonS3/latest/API/API_(?P<operation>[A-Z][A-Za-z0-9]+)"
                         r"\.html")
# The Resource Groups Tagging API reference's sentences saying each of its writes also needs the tagging permission of
# the service that owns each resource, as tools/aws/fetch_tagging_api_permissions.py copies them.
TAGGING_API_PERMISSIONS = REPO_ROOT / "tools/aws/sources/tagging-api-permissions.json"
# The sides of src/main/resources/aws/iam-tagging-api-actions.json an action on each entry can be chosen from, each with
# the members of a request a row on it names.
BY_RESOURCE_TYPE_MEMBERS = {side: {"resources", kind} for kind, side in fetch_tagging_api_permissions.SIDE_OF.items()}
# The permissions bullets from the S3 Tables CreateTable and CreateTableBucket API reference pages.
S3TABLES_REQUIRED_PERMISSIONS = REPO_ROOT / "tools/aws/sources/s3tables-required-permissions.json"
# The notes of the DynamoDB API reference naming the IAM actions a request member needs.
DYNAMODB_REQUIRED_PERMISSIONS = REPO_ROOT / "tools/aws/sources/dynamodb-required-permissions.json"
# The sentences of the DynamoDB developer guide's global tables security pages naming the actions each operation on a
# global table needs and where, as tools/aws/fetch_dynamodb_global_tables_permissions.py copies them.
DYNAMODB_GLOBAL_TABLES_PERMISSIONS = REPO_ROOT / "tools/aws/sources/dynamodb-global-tables-permissions.json"
# The service-linked role table: the role AWS mints for each service principal, as tools/slr/service_linked_roles.py
# generates it from AWS's recordings, policy documents and documentation.
SERVICE_LINKED_ROLES = REPO_ROOT / "src/main/resources/iam/service-linked-roles.tsv"
STEPFUNCTIONS_VERSION_PERMISSIONS = REPO_ROOT / "tools/aws/sources/stepfunctions-version-permissions.json"
# The ACL permission the Amazon S3 POST Object page says a browser upload needs, and the access policy permissions
# each ACL permission maps to, as tools/aws/fetch_s3_post_object_permissions.py copies them.
S3_POST_OBJECT_PERMISSIONS = REPO_ROOT / "tools/aws/sources/s3-post-object-permissions.json"
# The statements AWS's guides give a resource's policy to let a service act on it, as
# tools/aws/fetch_service_principal_grants.py copies them.
SERVICE_PRINCIPAL_GRANTS = REPO_ROOT / "tools/aws/sources/service-principal-grants.json"
# The response elements the AWS Lambda API reference says an operation returns only with a permission, as
# tools/aws/fetch_lambda_response_permissions.py copies them.
RESPONSE_PERMISSIONS = REPO_ROOT / "tools/aws/sources/lambda-response-permissions.json"
# What the Amazon S3 API reference says a request needs beside its operation's own action, and the response elements it
# says an operation returns only with a permission, as tools/aws/fetch_s3_api_permissions.py copies them.
S3_API_PERMISSIONS = REPO_ROOT / "tools/aws/sources/s3-api-permissions.json"
# What the S3 user guide says S3 sends AWS KMS as an object's encryption context, as
# tools/aws/fetch_s3_encryption_context.py copies it.
S3_ENCRYPTION_CONTEXT = REPO_ROOT / "tools/aws/sources/s3-encryption-context.json"
# What the S3 user guide says a conditional request needs beside its operation's own action, and where a request
# deleting several objects carries its precondition, as tools/aws/fetch_s3_conditional_requests.py copies them.
S3_CONDITIONAL_REQUESTS = REPO_ROOT / "tools/aws/sources/s3-conditional-requests.json"
# The words the guide calls what it sends ("the object ARN is used as the encryption context"), which name the member of
# the KMS request carrying it joined in camel case.
CONTEXT_NAMED_RE = re.compile(r"is used as the (?P<named>[a-z]+(?: [a-z]+)*)\.$")
# The guide's sentence on the pairs a request provides itself ("Amazon S3 appends the default encryption context of
# aws:s3:arn to the one that you provide"), which S3 sends beside its own.
CONTEXT_PROVIDED_RE = re.compile(r"\bappends the default encryption context of (?P<key>\S+) to the one that you "
                                 r"provide\.$")
# The Step Functions developer guide's AWS KMS permissions the caller of each API needs, with its sentences on the
# option leaving them out and on the encryption context Step Functions sends, as
# tools/aws/fetch_stepfunctions_kms_permissions.py copies them.
STEPFUNCTIONS_KMS_PERMISSIONS = REPO_ROOT / "tools/aws/sources/stepfunctions-kms-permissions.json"
# The Step Functions developer guide's tables of the operations each optimized integration's API calls, the permissions
# an HTTP Task needs with the policy and field examples it gives, and the trust policy of a role a task assumes, as
# tools/aws/fetch_stepfunctions_task_permissions.py copies them.
STEPFUNCTIONS_TASK_PERMISSIONS = REPO_ROOT / "tools/aws/sources/stepfunctions-task-permissions.json"
# The Aurora user guide's sentences on the Data API reading the secret a request names as its caller, and the minimum
# policy it gives a user, as tools/aws/fetch_rds_data_secret_permissions.py copies them.
RDS_DATA_SECRET_PERMISSIONS = REPO_ROOT / "tools/aws/sources/rds-data-secret-permissions.json"
# The CloudWatch Logs user guide's sentence on what a service's AllowVendedLogDeliveryForResource action authorizes, and
# the Amazon S3 and AWS Context user guides' on the operation and request member it is checked for, as
# tools/aws/fetch_vended_log_delivery_permissions.py copies them.
VENDED_LOG_DELIVERY_PERMISSIONS = REPO_ROOT / "tools/aws/sources/vended-log-delivery-permissions.json"
# What the AWS WAF developer guide says associating a web ACL with a resource of each type needs, and the Amplify
# Hosting user guide says one with its apps does. tools/aws/fetch_wafv2_association_permissions.py copies them.
WAFV2_ASSOCIATION_PERMISSIONS = REPO_ROOT / "tools/aws/sources/wafv2-association-permissions.json"
# What the AWS Amplify user guide says each first-party integration lets an app do, as
# tools/aws/fetch_amplifygen3_integration_permissions.py copies it.
AMPLIFYGEN3_INTEGRATION_PERMISSIONS = REPO_ROOT / "tools/aws/sources/amplifygen3-integration-permissions.json"
# The Secrets Manager user guide's sentences on the request to AWS KMS a read of a secret makes as its caller, as
# tools/aws/fetch_secretsmanager_kms_permissions.py copies them.
SECRETSMANAGER_KMS_PERMISSIONS = REPO_ROOT / "tools/aws/sources/secretsmanager-kms-permissions.json"
# What the Secrets Manager user guide says cross-account replication needs and on which secret, and the resource policy
# Secrets Manager attaches to the replica, as tools/aws/fetch_secretsmanager_cross_account_replication.py copies them.
SECRETSMANAGER_CROSS_ACCOUNT = REPO_ROOT / "tools/aws/sources/secretsmanager-cross-account-replication.json"
# The AWS KMS developer guide's AWS KMS permissions a Parameter Store caller needs for a SecureString value, with its
# sentences on the parameter a read decrypts with and on the encryption context Parameter Store sends, as
# tools/aws/fetch_ssm_kms_permissions.py copies them.
SSM_KMS_PERMISSIONS = REPO_ROOT / "tools/aws/sources/ssm-kms-permissions.json"
# The Amazon Managed Service for Prometheus user guide's member naming a workspace's customer managed key, its key
# policy statement for AMP and the AWS CloudTrail events of the requests AMP sends to AWS KMS for the workspace, as
# tools/aws/fetch_aps_kms_permissions.py copies them.
APS_KMS_PERMISSIONS = REPO_ROOT / "tools/aws/sources/aps-kms-permissions.json"
# The Amazon Managed Service for Prometheus user guide's member naming the Amazon MSK cluster a scraper's managed Kafka
# exporter reads, the actions the cluster's policy must allow the scraper's service-linked role with what each is on,
# the resource its policy example gives each, and the clusters refusing a cluster policy with actions of a namespace, as
# tools/aws/fetch_aps_kafka_exporter_access.py copies them.
APS_KAFKA_EXPORTER_ACCESS = REPO_ROOT / "tools/aws/sources/aps-kafka-exporter-access.json"
# What the principal creating an MWAA environment with a customer managed key needs, the grants MWAA attaches to the key
# and the name it sends its requests from: the MWAA user guide's and the AWS KMS developer guide's pages, as
# tools/aws/fetch_mwaa_kms_permissions.py copies them.
MWAA_KMS_PERMISSIONS = REPO_ROOT / "tools/aws/sources/mwaa-kms-permissions.json"
# How AWS's emulator of DynamoDB decides the caller's use of the KMS key a table is encrypted under, for a call on its
# items, as tools/aws/fetch_dynamodb_request_keys.py copies it beside the keys those calls give.
DYNAMODB_REQUEST_KEYS = REPO_ROOT / "tools/aws/sources/dynamodb-request-keys.json"
DYNAMODB_PERMISSIONS = REPO_ROOT / "tools/aws/sources/dynamodb-permissions.json"
DYNAMODB_KMS_PERMISSIONS = REPO_ROOT / "tools/aws/sources/dynamodb-kms-permissions.json"
# What the producers and consumers of an encrypted Kinesis stream need on its KMS key, and the encryption context
# Kinesis sends: the Kinesis Data Streams developer guide's pages, as tools/aws/fetch_kinesis_kms_permissions.py copies
# them.
KINESIS_KMS_PERMISSIONS = REPO_ROOT / "tools/aws/sources/kinesis-kms-permissions.json"
# The permissions each CloudFormation resource type's handlers need, which its registry schema gives and
# regen_cfn_handler_permissions.py vendors.
CFN_HANDLER_PERMISSIONS = REPO_ROOT / "src/main/resources/aws/cfn-handler-permissions.json"
# The Systems Manager user guide's and the Amazon ECS developer guide's sentences on a parameter referencing a Secrets
# Manager secret: tools/aws/fetch_ssm_secret_references.py copies them.
SSM_SECRET_REFERENCES = REPO_ROOT / "tools/aws/sources/ssm-secret-references.json"
# The Application Load Balancers guide's access log bucket policies and the accounts its legacy policy grants by Region:
# tools/aws/fetch_elbv2_access_log_delivery.py copies them. The Regions are read by the names partitions.json gives.
ELBV2_ACCESS_LOG_DELIVERY = REPO_ROOT / "tools/aws/sources/elbv2-access-log-delivery.json"
# The S3 User Guide's sentences on what server access logging of a vector bucket needs, and the policy of the bucket the
# logs go to: tools/aws/fetch_s3vectors_server_logs.py copies them.
S3VECTORS_SERVER_LOGS = REPO_ROOT / "tools/aws/sources/s3vectors-server-logs.json"
PARTITIONS_FILE = REPO_ROOT / "src/main/resources/aws/partitions.json"
# The Amazon Cognito developer guide's sentences on the sending authorization policy an SES identity a user pool sends
# from needs, the statement each principal gets and its Regions table: tools/aws/fetch_cognito_ses_senders.py copies
# them. The Regions are read by the names partitions.json gives.
COGNITO_SES_SENDERS = REPO_ROOT / "tools/aws/sources/cognito-ses-senders.json"
# The Amazon Bedrock user guide's sentences on the actions the resource-based policy of a guardrail and of a guardrail
# profile may allow: tools/aws/fetch_bedrock_guardrail_policies.py copies them.
BEDROCK_GUARDRAIL_POLICIES = REPO_ROOT / "tools/aws/sources/bedrock-guardrail-policies.json"
# The AWS IoT Core developer guide's sentences on what the message broker checks each MQTT policy action for:
# tools/aws/fetch_iot_broker_permissions.py copies them.
IOT_BROKER_PERMISSIONS = REPO_ROOT / "tools/aws/sources/iot-broker-permissions.json"
# The policies the AWS AppSync developer guide gives a caller of a GraphQL API under AWS_IAM authorization:
# tools/aws/fetch_appsync_graphql_permissions.py copies them.
APPSYNC_GRAPHQL_PERMISSIONS = REPO_ROOT / "tools/aws/sources/appsync-graphql-permissions.json"
# The Amazon SES developer guide's sentences on where a send request carries configuration overrides, what a request
# containing one requires beside its own action and the keys that action is checked with, and its categories table:
# tools/aws/fetch_ses_override_permissions.py copies them.
SES_OVERRIDE_PERMISSIONS = REPO_ROOT / "tools/aws/sources/ses-override-permissions.json"
# The Amazon SES developer guide's sentences on creating a replica identity with Deterministic Easy-DKIM (DEED), what each
# value of its command is, what DEED needs and the policy allowing the replication:
# tools/aws/fetch_ses_deed_permissions.py copies them.
SES_DEED_PERMISSIONS = REPO_ROOT / "tools/aws/sources/ses-deed-permissions.json"
# The EventBridge user guide's pages on a Custom Event Bus subscriber's targets, with what its delivery role needs on
# each and the call a delivery makes, and on what it needs on the dead-letter queue:
# tools/aws/fetch_eventbridgev2_target_permissions.py copies them.
EVENTBRIDGEV2_TARGET_PERMISSIONS = REPO_ROOT / "tools/aws/sources/eventbridgev2-target-permissions.json"
# The EventBridge user guide's sentence on the role in a rule target's RoleARN, and its policy statements for each kind
# of target a rule reaches through a resource-based policy: tools/aws/fetch_eventbridge_rule_target_permissions.py
# copies them.
EVENTBRIDGE_RULE_TARGET_PERMISSIONS = REPO_ROOT / "tools/aws/sources/eventbridge-rule-target-permissions.json"
# The Amazon MWAA Serverless User Guide read whole, with its paragraph saying what an EventBridge subscriber's delivery
# role session name starts with: tools/aws/fetch_mwaa_serverless_guide.py copies it.
MWAA_SERVERLESS_GUIDE = REPO_ROOT / "tools/aws/sources/mwaa-serverless-guide.json"
# The EventBridge user guide's dead-letter error codes, and the codes AWS's evaluation suite records a rule's failed
# deliveries dead-lettered with: tools/aws/fetch_eventbridge_dead_letter_codes.py copies them.
EVENTBRIDGE_DEAD_LETTER_CODES = REPO_ROOT / "tools/aws/sources/eventbridge-dead-letter-codes.json"
ENDPOINT_PERMISSIONS = REPO_ROOT / "tools/aws/sources/cloudwatch-promql-permissions.json"
# The AWS Lambda developer guide's actions a function URL invocation needs under each auth type, with its example
# policies' statements, as tools/aws/fetch_lambda_function_url_permissions.py copies them.
FUNCTION_URL_PERMISSIONS = REPO_ROOT / "tools/aws/sources/lambda-function-url-permissions.json"
# The Amazon API Gateway developer guide's permissions model for invoking an API, its actions' format, its sentence on
# an HTTP API route under IAM authorization, its exceptions for a WebSocket API's and what each kind of API's Lambda
# authorizer returns, as tools/aws/fetch_apigateway_invoke_permissions.py copies them.
EXECUTE_API_PERMISSIONS = REPO_ROOT / "tools/aws/sources/apigateway-invoke-permissions.json"
# The AWS Lambda developer guide's sentence naming the managed policy an SQS event source mapping's execution role
# needs and its list of what that role needs on each OnFailure destination, as
# tools/aws/fetch_lambda_sqs_mapping_permissions.py copies them, and the managed policy catalog's documents.
SQS_MAPPING_PERMISSIONS = REPO_ROOT / "tools/aws/sources/lambda-sqs-mapping-permissions.json"
MANAGED_POLICY_DOCUMENTS = REPO_ROOT / "src/main/resources/iam/managed-policy-documents.json"
# The ElastiCache, MemoryDB, RDS and Aurora DSQL guides' actions an IAM authentication token needs to connect, with their
# example policies' statements, as tools/aws/fetch_iam_auth_token_permissions.py copies them.
AUTH_TOKEN_PERMISSIONS = REPO_ROOT / "tools/aws/sources/iam-auth-token-permissions.json"
# The Amazon Bedrock guide's actions controlling the use of an API key, each with its condition key and the values that
# key takes for short-term and long-term keys, as tools/aws/fetch_iam_bearer_token_permissions.py copies them.
BEARER_TOKEN_PERMISSIONS = REPO_ROOT / "tools/aws/sources/iam-bearer-token-permissions.json"
# The user guides' sentences saying an operation needs an action beside its own, and their example policies' statements
# granting such an action, as tools/aws/fetch_required_together_permissions.py copies them.
REQUIRED_TOGETHER_PERMISSIONS = REPO_ROOT / "tools/aws/sources/required-together-permissions.json"
# The Amazon Bedrock user guide's reranking permissions, by use of a reranker model, and the member of each Agents for
# Amazon Bedrock Runtime request naming each model they are scoped to, as
# tools/aws/fetch_bedrock_reranking_permissions.py copies them.
BEDROCK_RERANKING_PERMISSIONS = REPO_ROOT / "tools/aws/sources/bedrock-reranking-permissions.json"
# What the Amazon Bedrock user guide says a caller needs beside an operation's own action at the organization and
# project scopes of trusted access programs and their data retention storage, as
# tools/aws/fetch_bedrock_scope_permissions.py copies it.
BEDROCK_SCOPE_PERMISSIONS = REPO_ROOT / "tools/aws/sources/bedrock-scope-permissions.json"
# The action the Amazon Bedrock user guide gives as required to invoke a prompt from Prompt management, the operations
# it renders prompts for, and the member of each Amazon Bedrock Runtime request naming the prompt, as
# tools/aws/fetch_bedrock_prompt_permissions.py copies them.
BEDROCK_PROMPT_PERMISSIONS = REPO_ROOT / "tools/aws/sources/bedrock-prompt-permissions.json"
# The actions the Amazon Bedrock user guide gives as required to apply and to use a guardrail during model invocation,
# as tools/aws/fetch_bedrock_guardrail_permissions.py copies them, and the key holding the ARN of the guardrail each
# inference request names, with those requests, as tools/aws/fetch_bedrock_guardrail_conditions.py copies it.
BEDROCK_GUARDRAIL_PERMISSIONS = REPO_ROOT / "tools/aws/sources/bedrock-guardrail-permissions.json"
BEDROCK_GUARDRAIL_CONDITION_KEYS = REPO_ROOT / "tools/aws/sources/bedrock-guardrail-condition-keys.json"
# The requests the Instance Scheduler on AWS implementation guide says were refused for a permission, each with the
# operation and the action missing, as tools/aws/fetch_instance_scheduler_permissions.py copies them.
INSTANCE_SCHEDULER_PERMISSIONS = REPO_ROOT / "tools/aws/sources/instance-scheduler-permissions.json"
# The lists of actions the user guides of a namespace say one deed needs, each with the paragraph leading it, their
# sentences saying a request changing a setting also authorizes an action, and the pages' paragraphs saying only
# wildcards name what such a deed acts on, as tools/aws/fetch_guide_permissions.py copies them.
GUIDE_PERMISSIONS = REPO_ROOT / "tools/aws/sources/guide-permissions.json"
# The requests the user guides' and the AWS CLI's examples make, as tools/aws/fetch_cli_examples.py copies them.
CLI_EXAMPLES = REPO_ROOT / "tools/aws/sources/cli-examples.json"
# The Service Authorization Reference's description of every API Gateway action, the action the developer guide says
# updating a resource's tags needs, and the OpenAPI extension giving a REST API's resource policy, as
# tools/aws/fetch_apigateway_authorization.py copies them.
APIGATEWAY_AUTHORIZATION = REPO_ROOT / "tools/aws/sources/apigateway-authorization.json"
# How a REST API update's patch operation names a property, and the imports whose body is an OpenAPI definition, as
# tools/aws/fetch_apigateway_roles.py copies them.
APIGATEWAY_ROLES = REPO_ROOT / "tools/aws/sources/apigateway-roles.json"
# The AWS CodeArtifact guide's permissions reference, among its other pages, as tools/aws/fetch_codeartifact_permissions.py
# copies it: each operation with its actions, the sentences saying what each is required for, and its resources.
CODEARTIFACT_PERMISSIONS = REPO_ROOT / "tools/aws/sources/codeartifact-permissions.json"
# A sentence of the permissions reference saying its action is required for a package manager's reads of an endpoint.
PACKAGE_READ_RE = re.compile(r"^Required to read from a repository using a package manager client\.$")
# A sentence of the permissions reference saying its action is required to publish a package version.
PACKAGE_PUBLISH_RE = re.compile(r"^Required to publish a package version to a repository\.$")
# "Required to publish Maven package versions to a repository, or to add or remove npm tags from npm package versions."
PACKAGE_METADATA_RE = re.compile(r"^Required to publish (?P<publish>[A-Za-z]+) package versions to a repository, or to "
                                 r"add or remove (?P<tags>[A-Za-z]+) tags from (?P=tags) package versions\.$")
# The repository policies page's sentence leading what a publish of some formats' package versions needs beside the
# publish action, as the fetcher copies it: "To grant permission to publish Maven and NuGet package versions, add the
# following permissions in addition to codeartifact:PublishPackageVersion ."
PUBLISH_FORMATS_LEAD_RE = re.compile(r"^To grant permission to publish (?P<formats>.+?) package versions, add the "
                                     r"following permissions in addition to (?P<action>\S+) ?\.$")
# The Amazon Bedrock API reference's action each Bedrock Runtime operation requires, for those the Service Reference
# lists as authorized by several actions, none of their own name, as tools/aws/fetch_bedrock_runtime_required_actions.py
# copies them.
REQUIRED_ACTIONS = REPO_ROOT / "tools/aws/sources/bedrock-runtime-required-actions.json"
# The Verified Permissions API reference's action authorizing each operation the Service Reference lists with no
# authorized action and no action of its own name, as tools/aws/fetch_verifiedpermissions_required_actions.py copies
# them.
VERIFIEDPERMISSIONS_REQUIRED_ACTIONS = REPO_ROOT / "tools/aws/sources/verifiedpermissions-required-actions.json"
# Each vendored API reference's required actions, and the script that vendors it.
REQUIRED_ACTION_SOURCES: dict[Path, str] = {
    REQUIRED_ACTIONS: "fetch_bedrock_runtime_required_actions",
    VERIFIEDPERMISSIONS_REQUIRED_ACTIONS: "fetch_verifiedpermissions_required_actions",
}
CARRIED_KEY_RE = re.compile(r"^aws:[A-Za-z]+(?:/\$\{TagKey\})?$")
# A member of a request a companion reads: a label of its URI, as botocore names it (`/resource_arn`, `/resource-arn`),
# or a path into its body, each step a member, every element of a list or map (`*`), or the elements of a list whose
# field holds a path at or under the one given (`patchOperations[path=/policy]`, a REST API update's patch operations
# changing its `policy`), or, past a `#`, a path into the JSON document the string member before it holds
# (`policyDocument#OtlpDestination.Authentication.ApiKey.SecretArn`).
_MEMBER_STEP = r"[A-Za-z][A-Za-z0-9]*(?:\[[A-Za-z][A-Za-z0-9]*=/[A-Za-z][A-Za-z0-9]*])?"
_MEMBER_PATH = rf"{_MEMBER_STEP}(?:\.(?:\*|{_MEMBER_STEP}))*"
COMPANION_MEMBER_RE = re.compile(rf"^(?:/[A-Za-z][A-Za-z0-9_-]*|{_MEMBER_PATH}(?:#{_MEMBER_PATH})?)$")
URI_LABEL_RE = re.compile(r"^/[A-Za-z][A-Za-z0-9_-]*$")
# A member of a request's URI query, spelled as the request condition key table spells it (`?accessSystemProfileLogs`).
QUERY_MEMBER_RE = re.compile(r"^\?[A-Za-z][A-Za-z0-9_-]*$")
# A key of an OpenAPI definition its specification reserves for extensions (`x-amazon-apigateway-policy`).
OPENAPI_EXTENSION_RE = re.compile(r"^x-[a-z][a-z0-9-]*$")
# A resource type of the Service Reference's.
RESOURCE_TYPE_RE = re.compile(r"^[A-Za-z][A-Za-z0-9/-]{0,127}$")
LEVEL_RE = re.compile(r"^([A-Z][A-Za-z0-9]+)(?: \((Bucket|Account)-level\))?$")
SPECIFYING_RE = re.compile(r"\bspecifying (\w+) in the request")
_S3_ACTIONS_TABLE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazons3.html"
INDEX_URL = "https://servicereference.us-east-1.amazonaws.com/"
FETCH_TIMEOUT_SECONDS = 30
FETCH_WORKERS = 8

# An IAM service namespace, the prefix of an action.
NAMESPACE_RE = re.compile(r"^[a-z0-9][a-z0-9-]{0,63}$")
# A service principal's name before `.amazonaws.com`, as fetch_service_principal_grants.py reads it, which may hold
# dots (`scraper.aps`).
SERVICE_PRINCIPAL_RE = re.compile(r"^[a-z0-9-]+(?:\.[a-z0-9-]+)*$")
# An operation or action name.
NAME_RE = re.compile(r"^[A-Za-z][A-Za-z0-9]{0,127}$")
# An action's own name, which may hold a hyphen (VPC Lattice's `AssociateViaAWSService-EventsAndStates`).
ACTION_NAME_RE = re.compile(r"^[A-Za-z][A-Za-z0-9]*(-[A-Za-z0-9]+)*$")
# A name a client signs or is routed under: its own, its signing name or its endpoint prefix, which may hold dots
# (`runtime.sagemaker`) or capitals (`IoTSecuredTunneling`).
SCOPE_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9.-]{0,63}$")
# An action, its namespace and its name.
# A condition key a companion checked on `*` is checked with: a namespace and a name, neither empty.
CONDITION_KEY_RE = re.compile(r"^[a-z0-9][a-z0-9-]*:\S+$")
# A condition key under an OIDC issuer's host and path, or one of AWS STS.
ISSUER_KEY_RE = re.compile(r"^[a-z0-9][A-Za-z0-9./_~-]*:[A-Za-z][A-Za-z0-9_]*$")
REGION_ID_RE = re.compile(r"^[a-z]{2}(?:-[a-z]+)+-\d+$")
ACTION_RE = re.compile(r"^[a-z0-9][a-z0-9-]{0,63}:[A-Za-z][A-Za-z0-9]{0,127}$")
# An HTTP header botocore sends a member in.
HEADER_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9-]*$")

# How the Service Reference names a namespace whose permissions are a console's ("Billing Console", "Support
# Console"), which an operation's authorized actions may list beside the action its API call is authorized as.
CONSOLE_SERVICE_NAME_RE = re.compile(r"\bConsole$")

# The cases that justify vendoring this: batch operations authorized as their single-item action,
# and Budgets operations authorized as ModifyBudget or ViewBudget, none of them an IAM action of
# its own.
ANCHORS = {
    ("sqs", "SendMessageBatch"): "sqs:SendMessage",
    ("sqs", "DeleteMessageBatch"): "sqs:DeleteMessage",
    ("sqs", "ChangeMessageVisibilityBatch"): "sqs:ChangeMessageVisibility",
    ("sns", "PublishBatch"): "sns:Publish",
    ("dynamodb", "TransactGetItems"): "dynamodb:GetItem",
    ("budgets", "CreateBudget"): "budgets:ModifyBudget",
    ("budgets", "DescribeBudgets"): "budgets:ViewBudget",
}


# ---------------------------------------------------------------------------------------------------------------------
# What AWS documents where neither the Service Reference nor the S3 user guide's page says it: the page heads S3 Control's
# account-level GetPublicAccessBlock "GetAccessPointPolicy (Account-level)", and gives the version annotation actions
# nowhere. Each entry quotes the Service Authorization Reference's actions table, which links the action to its
# operation's API page. An entry is refused without a link, or when the page gives it (`s3_required`).
# ---------------------------------------------------------------------------------------------------------------------
MEASURED_BY_MODEL: dict[tuple[str, str, str], tuple[str, str]] = {
    ("s3", "s3control", "GetPublicAccessBlock"): (
        "s3:GetAccountPublicAccessBlock",
        f"the Service Authorization Reference's Amazon S3 actions table ({_S3_ACTIONS_TABLE}) gives "
        "s3:GetAccountPublicAccessBlock 'Grants permission to retrieve the PublicAccessBlock configuration for an AWS "
        "account' and links it to https://docs.aws.amazon.com/AmazonS3/latest/API/API_control_GetPublicAccessBlock.html"),
}
# ---------------------------------------------------------------------------------------------------------------------
# What AWS answers where its API reference says nothing: SelectObjectContent's page gives no sentence on a read of a
# missing object, but AWS answers one AccessDenied unless the caller may also list the bucket, as the API reference
# says of GetObject's. Each entry is AWS's answer to a probe run against AWS and published with its results in a Floci
# pull request, linked. An entry is refused without a link, for an operation or action the Service Reference does not
# list, on a resource type it does not give the action, or for an operation the API reference gives (`missing_object`).
# ---------------------------------------------------------------------------------------------------------------------
_MISSING_OBJECT_PROBE = "https://github.com/floci-io/floci/pull/10601"
MEASURED_MISSING_OBJECT: dict[tuple[str, str], tuple[str, str, str]] = {
    ("s3", "SelectObjectContent"): (
        "s3:ListBucket", "bucket",
        f"measured on AWS in us-east-2 on 2026-12-09 and published in {_MISSING_OBJECT_PROBE}: a SelectObjectContent "
        "of a missing key, or of one whose current version is a delete marker, answered AccessDenied to a role its "
        "identity policy allowed the read without s3:ListBucket, and NoSuchKey to one also allowed s3:ListBucket"),
}
MEASURED_VERSIONED: dict[tuple[str, str], tuple[str, str, str, str]] = {
    ("s3", operation): ("versionId", f"s3:{operation}", f"s3:{version}",
                        f"the Service Authorization Reference's Amazon S3 actions table ({_S3_ACTIONS_TABLE}) gives "
                        f"s3:{version} '{sentence}' and links it to "
                        f"https://docs.aws.amazon.com/AmazonS3/latest/API/API_{operation}.html, whose request names "
                        f"the version by versionId")
    for operation, version, sentence in (
        ("GetObjectAnnotation", "GetObjectVersionAnnotation",
         "Grants permission to retrieve an annotation from a specific version of an object"),
        ("PutObjectAnnotation", "PutObjectVersionAnnotation",
         "Grants permission to add or replace an annotation on a specific version of an object"),
        ("DeleteObjectAnnotation", "DeleteObjectVersionAnnotation",
         "Grants permission to delete an annotation from a specific version of an object"),
        ("ListObjectAnnotations", "ListObjectVersionAnnotations",
         "Grants permission to list annotations on a specific version of an object"))
}


# ---------------------------------------------------------------------------------------------------------------------
# What a property of a CloudFormation resource type puts into force, where neither botocore nor the Service Reference
# says it: a resource type's properties are in no botocore model, and its schema lists its handlers' permissions
# without saying which property needs which. Each entry is the operation whose effect AWS was recorded putting into
# force for the property, as `<namespace>:<Operation>`, quoting the recording with its link. An entry is refused
# without a link, for an operation botocore's model of its namespace has not, or one whose action the type's schema
# does not give its create handler (`stack_properties`).
# ---------------------------------------------------------------------------------------------------------------------
_EVALUATION_SUITE = "https://github.com/aws/aws-emulator-evaluation-suite"
_KINESIS_STACK_CHECK = (f"{_EVALUATION_SUITE}/blob/main/behavioral/dynamodb__kinesis/"
                        "check_e2e_ddbkds_list_streaming_tables_all_regions_lifecycle.py")
MEASURED_STACK_PROPERTIES: dict[tuple[str, str], tuple[str, str]] = {
    ("AWS::DynamoDB::Table", "KinesisStreamSpecification"): (
        "dynamodb:EnableKinesisStreamingDestination",
        f"AWS's emulator evaluation suite ({_EVALUATION_SUITE}), whose README says 'Every fidelity test was verified "
        f"against at least two sandboxed AWS accounts' and that a behavioral one 'asserts how AWS behaved': its "
        f"{_KINESIS_STACK_CHECK}, deploying deployments/ddbkds-stream-estate/template.json beside it, asserts a stack "
        "whose AWS::DynamoDB::Table declares KinesisStreamSpecification with the StreamArn of the stack's "
        "AWS::Kinesis::Stream reaches CREATE_COMPLETE and DescribeKinesisStreamingDestination on the table settles to "
        "one ACTIVE destination on that stream ('KinesisStreamSpecification on the ... table produced ..., expected "
        "one ACTIVE destination'), which botocore documents EnableKinesisStreamingDestination as starting: 'Starts "
        "table data replication to the specified Kinesis data stream ... use DescribeKinesisStreamingDestination to "
        "check if streaming to the Kinesis data stream is ACTIVE'"),
}


def _get_json(url: str):
    body = vendored_sources.fetch_bytes(url, headers={"Accept": "application/json"}, timeout=FETCH_TIMEOUT_SECONDS)
    return json.loads(body.decode("utf-8"))


def fetch_references(source_dir: Path | None) -> tuple[list[dict], str]:
    """Every service's reference document and a provenance label for where they came from, a document listing no
    operation given those its vendored pages pair its actions with (`with_vendored_operations`) or those the other
    documents list its actions for (`with_listed_operations`)."""
    if source_dir is not None:
        documents = [json.loads(path.read_text(encoding="utf-8"))
                     for path in sorted(source_dir.glob("*.json")) if not path.name.startswith("_")]
        return with_listed_operations(with_vendored_operations(documents)), f"--source-dir {source_dir}"
    index = _get_json(INDEX_URL)
    if not isinstance(index, list) or not index:
        raise ValueError("the Service Reference index must be a non-empty list")
    urls = []
    for entry in index:
        if not isinstance(entry, dict) or "url" not in entry:
            raise ValueError(f"index entry without a 'url' field: {entry!r}")
        urls.append(entry["url"])
    with ThreadPoolExecutor(max_workers=FETCH_WORKERS) as pool:
        documents = list(pool.map(_get_json, urls))
    return with_listed_operations(with_vendored_operations(documents)), INDEX_URL


def vendored_operations(namespace: str, source: dict, published: set[str]) -> list[dict]:
    """The operations `source`, a namespace's vendored pages (`VENDORED_OPERATION_SOURCES`), pairs its actions with, as
    the Service Reference lists another namespace's: each with the actions authorizing it and the SDK client whose
    operations page links to it. An operation is authorized by the action its page says it is, beside the one a request
    element it sets needs (CreateBucket's tags, `s3express:TagResource`), and by the one the table of operations gives
    it, its client the one whose page pairs it; an action neither pairs with an operation is the operation of its own
    name, when one client's operations page links to one and the pages say an action is the operation of its name
    (`sameName`: "you usually allow or deny access to the API operation with the same name"), as the access point
    operations, which the S3 user guide says "operate on the accesspoint resource type". A row whose operation no page
    pairs with a client, an action paired by name without that sentence or whose name the operations pages of several
    clients link to, and an action the namespace does not publish are refused."""
    found: dict[tuple[str, str], set[str]] = {}
    clients: dict[str, set[str]] = {}
    for entry in source["permissions"]:
        if entry["action"] not in published:
            raise ValueError(f"{namespace}: the vendored pages name {entry['action']}, which the namespace does not "
                             f"publish")
        found.setdefault((entry["client"], entry["operation"]), set()).add(entry["action"])
        clients.setdefault(entry["operation"], set()).add(entry["client"])
    for row in source["table"]:
        paired = clients.get(row["operation"], set())
        if len(paired) != 1 or row["action"] not in published:
            raise ValueError(f"{namespace}: the table gives {row['operation']} {row['action']}, which the pages pair "
                             f"with {sorted(paired) or 'no client'}")
        found[(next(iter(paired)), row["operation"])].add(row["action"])
    for action, named in source["namesakes"].items():
        if not source.get("sameName"):
            raise ValueError(f"{namespace}: {action} pairs with no operation, and the pages no longer say an action is "
                             f"the operation of its name")
        if len(named) != 1 or action not in published:
            raise ValueError(f"{namespace}: {action} pairs with no operation, and the operations pages of "
                             f"{named or 'no client'} link to one of its name")
        found.setdefault((named[0], action.split(":", 1)[1]), set()).add(action)
    return [{"Name": operation,
             "AuthorizedActions": [{"Name": action.split(":", 1)[1], "Service": namespace}
                                   for action in sorted(actions)],
             "SDK": [{"Name": client, "Package": "Boto3"}]}
            for (client, operation), actions in sorted(found.items(), key=lambda item: (item[0][1], item[0][0]))]


def with_vendored_operations(documents: list[dict],
                             sources: dict[str, Path] = VENDORED_OPERATION_SOURCES) -> list[dict]:
    """`documents`, each of a namespace `sources` gives vendored pages for given the operations they pair its actions
    with (`vendored_operations`). A namespace whose document lists operations of its own is refused: the Service
    Reference then pairs them, and the pages would be a second answer."""
    found = []
    for document in documents:
        path = sources.get(document.get("Name"))
        if path is not None:
            if document.get("Operations"):
                raise ValueError(f"the Service Reference now lists operations for {document['Name']}: read them "
                                 f"instead of {path.name}")
            published = {f"{document['Name']}:{action['Name']}" for action in document.get("Actions") or []}
            document = {**document, "Operations": vendored_operations(
                document["Name"], json.loads(path.read_text(encoding="utf-8")), published)}
        found.append(document)
    return found


def listed_operations(namespace: str, source: dict, documents: list[dict], published: set[str]) -> list[dict]:
    """The operations of a namespace whose requests are another service's operations made through its endpoint
    (`source`'s `through`: "Making requests through Amazon S3 Object Lambda Access Points works the same as making
    requests through other access points"): each operation another document lists as authorized by one of the
    namespace's actions, with that action and the clients the listing gives (HeadObject's `s3-object-lambda:GetObject`),
    and the operation of each S3 API reference page the Service Authorization Reference links one of its actions to
    (`links`) that no listing pairs with one, with that action and the one client of the listed operations
    (`s3-object-lambda:WriteGetObjectResponse`'s). An action linked to the page of an operation the listing pairs with
    another of its actions is left out: the listing answers that operation. A source no longer saying requests are
    made through the namespace, an operation listed with several of its actions or twice with different ones, listed
    operations of several clients, a link to no operation's page and an action the namespace does not publish are
    refused."""
    if not source.get("through"):
        raise ValueError(f"{namespace}: the vendored pages no longer say its requests are made through it")
    found: dict[str, dict] = {}
    for document in documents:
        if document.get("Name") == namespace:
            continue
        for operation in document.get("Operations") or []:
            mine = sorted(f"{namespace}:{action['Name']}" for action in operation.get("AuthorizedActions") or []
                          if action.get("Service") == namespace)
            if not mine:
                continue
            listed = found.get(operation["Name"])
            if len(mine) != 1 or mine[0] not in published or listed is not None and listed["action"] != mine[0]:
                raise ValueError(f"{namespace}: {document['Name']} lists {operation['Name']} as authorized by {mine}, "
                                 f"not one action the namespace publishes")
            found[operation["Name"]] = {"action": mine[0], "SDK": [dict(sdk) for sdk in operation.get("SDK") or []]}
    clients = {sdk["Name"] for entry in found.values() for sdk in entry["SDK"]}
    if len(clients) != 1:
        raise ValueError(f"{namespace}: the operations listed with its actions are of the clients {sorted(clients)}, "
                         f"not one")
    client = clients.pop()
    for action, url in sorted(source["links"].items()):
        page = API_PAGE_RE.fullmatch(url)
        if action not in published or page is None:
            raise ValueError(f"{namespace}: the reference links {action} to {url}, not a published action to the page "
                             f"of an operation")
        found.setdefault(page.group("operation"), {"action": action, "SDK": [{"Name": client, "Package": "Boto3"}]})
    return [{"Name": operation, "AuthorizedActions": [{"Name": entry["action"].split(":", 1)[1], "Service": namespace}],
             "SDK": entry["SDK"]} for operation, entry in sorted(found.items())]


def with_listed_operations(documents: list[dict],
                           sources: dict[str, Path] = LISTED_OPERATION_SOURCES) -> list[dict]:
    """`documents`, each of a namespace `sources` gives vendored pages for given the operations the others list its
    actions for (`listed_operations`). A namespace whose document lists operations of its own is refused: the Service
    Reference then pairs them."""
    found = []
    for document in documents:
        path = sources.get(document.get("Name"))
        if path is not None:
            if document.get("Operations"):
                raise ValueError(f"the Service Reference now lists operations for {document['Name']}: read them "
                                 f"instead of {path.name}")
            published = {f"{document['Name']}:{action['Name']}" for action in document.get("Actions") or []}
            document = {**document, "Operations": listed_operations(
                document["Name"], json.loads(path.read_text(encoding="utf-8")), documents, published)}
        found.append(document)
    return found


def authorized_actions_from(documents: list[dict]) -> dict[str, dict[str, str]]:
    """Each namespace's operations authorized by one action of another name, or of their own name under another
    namespace, sorted.

    An operation whose own name is no action and that several authorize is the one its name starts
    with as a word, when one does. An operation keeps its own name when the reference gives it no single answer: when it is listed
    for several SDK clients, which the reference gives one action between them although AWS can
    authorize each client's call differently (S3's GetPublicAccessBlock is
    s3:GetBucketPublicAccessBlock, S3 Control's is the account's), or when its name is listed more
    than once with different answers.
    """
    consoles = console_namespaces(documents)
    tagging = tagging_actions(documents)
    answers: dict[str, dict[str, set[str | None]]] = {}
    for document in documents:
        namespace = document.get("Name")
        if not isinstance(namespace, str) or not NAMESPACE_RE.match(namespace):
            raise ValueError(f"{namespace!r} is not usable as an IAM namespace")
        own_actions = {action["Name"].lower() for action in document.get("Actions", [])
                       if isinstance(action, dict) and isinstance(action.get("Name"), str)}
        for operation in document.get("Operations", []):
            name = operation.get("Name") if isinstance(operation, dict) else None
            if not isinstance(name, str) or not NAME_RE.match(name):
                raise ValueError(f"{namespace}: operation entry without a usable 'Name': {operation!r}")
            authorized = _counted_actions(namespace, _authorized_actions(namespace, operation), consoles, tagging)
            if len(authorized) > 1 and name.lower() not in own_actions:
                # An operation whose own name is no action and that several authorize is the one of them its
                # name starts with as a word (CloudFront's CreateDistributionWithTags is
                # cloudfront:CreateDistribution), the others being what AWS checks beside it. A plural is no
                # such word: S3's DeleteObjects is checked for each object it deletes.
                prefixed = [(service, action) for service, action in authorized
                            if service == namespace and action != name and name.startswith(action)
                            and (name[len(action)].isupper() or name[len(action)].isdigit())]
                if len(prefixed) == 1:
                    authorized = prefixed
            mapped = None
            if len(authorized) == 1 and len(_sdk_clients(namespace, operation)) <= 1:
                service, action = authorized[0]
                if (service == namespace and NAME_RE.match(action) and action != name
                        and name.lower() not in own_actions and (namespace, action) not in tagging):
                    mapped = f"{namespace}:{action}"
                elif (service != namespace and NAMESPACE_RE.match(service) and action == name
                      and name.lower() not in own_actions):
                    # Its own name under another namespace: the operation is authorized under that one (the Jobs
                    # data plane's StartCommandExecution is iot:StartCommandExecution).
                    mapped = f"{service}:{action}"
            answers.setdefault(namespace, {}).setdefault(name, set()).add(mapped)
    found = {namespace: {name: next(iter(mapped)) for name, mapped in sorted(operations.items())
                         if len(mapped) == 1 and None not in mapped}
             for namespace, operations in sorted(answers.items())}
    return {namespace: operations for namespace, operations in found.items() if operations}


def required_actions(documents: list[dict], source: dict | None) -> dict[str, dict[str, str]]:
    """The action an API reference page says its operation requires (`source`, `load_required_actions`), for an
    operation the reference lists as authorized by several actions, none of its own name: "This operation requires
    permission for the bedrock:InvokeModel action on both the inference target and the project" (Converse); or by
    none, none of its own name either: "The BatchIsAuthorized operation doesn't have its own IAM permission. To
    authorize this operation for AWS principals, include the permission verifiedpermissions:IsAuthorized in their IAM
    policies." An operation of a namespace none of `documents` is, or one the reference does not list, is left alone;
    one the reference lists with an action of its own name, without the page's action among the authorized actions it
    lists, or with none listed and the page's action not one the namespace publishes, fails the generation: the page
    and the reference no longer say one thing."""
    if not source:
        return {}
    documents_by_name = {document.get("Name"): document for document in documents}
    found: dict[str, dict[str, str]] = {}
    for entry in source["required"]:
        namespace, _, action = entry["action"].partition(":")
        document = documents_by_name.get(namespace)
        operation = next((each for each in (document or {}).get("Operations") or []
                          if each.get("Name") == entry["operation"]), None)
        if operation is None:
            continue
        own = {each.get("Name", "").lower() for each in document.get("Actions") or []}
        listed = {(each.get("Service"), each.get("Name")) for each in operation.get("AuthorizedActions") or []}
        if (listed and (namespace, action) not in listed or not listed and action.lower() not in own
                or entry["operation"].lower() in own):
            raise ValueError(f"{namespace}:{entry['operation']}: the API reference requires {entry['action']}, which "
                             f"the reference does not list as its one action of another name")
        found.setdefault(namespace, {})[entry["operation"]] = entry["action"]
    return {namespace: dict(sorted(operations.items())) for namespace, operations in sorted(found.items())}


def load_required_actions(sources: tuple[Path, ...] = tuple(REQUIRED_ACTION_SOURCES)) -> dict | None:
    """The vendored API references' required action of each operation, none when every file is missing."""
    found = [json.loads(source.read_text(encoding="utf-8")) for source in sources if source.exists()]
    return {"required": [entry for each in found for entry in each["required"]]} if found else None


def authorized_actions(documents: list[dict], page: dict | None = None, models: dict | None = None,
                       query: dict[str, list[str]] | None = None,
                       required: dict | None = None) -> dict[str, dict[str, str]]:
    """`authorized_actions_from`, an S3 operation the reference gives no one answer taking the one the S3 user guide
    requires (`s3_required`), and an operation several actions authorize, none of its own name, the one its API
    reference page requires (`required_actions`; `required` the vendored copy, `load_required_actions` unless given).
    Where two answer and disagree, the generation fails: which AWS checks is not known."""
    found = {namespace: dict(operations) for namespace, operations in authorized_actions_from(documents).items()}
    conflicts = []
    for namespace, operations in required_actions(
            documents, load_required_actions() if required is None else required).items():
        for operation, action in operations.items():
            listed = found.get(namespace, {}).get(operation)
            if listed is not None and listed != action:
                conflicts.append(f"{namespace}:{operation}: the reference gives {listed}, the API reference {action}")
            found.setdefault(namespace, {})[operation] = action
    actions = {action["Name"].lower(): action["Name"] for document in documents if document.get("Name") == "s3"
               for action in document.get("Actions", [])}
    for operation, action in s3_sections(documents, page, models, query)[0].items():
        listed = found.get("s3", {}).get(operation)
        if listed is not None:
            if listed != action:
                conflicts.append(f"s3:{operation}: the reference gives {listed}, the S3 user guide {action}")
        elif action.lower() != f"s3:{operation}".lower() and action.split(":", 1)[1].lower() in actions:
            found.setdefault("s3", {})[operation] = action
    if conflicts:
        raise ValueError("; ".join(conflicts))
    return {namespace: dict(sorted(operations.items())) for namespace, operations in sorted(found.items())
            if operations}


def version_choice(entry: dict) -> dict | None:
    """The choice an S3 user guide Either row gives: the parameter its sentences name, the action for a request
    without it and the one for a request specifying it; None for a row giving no such choice."""
    sentences = entry.get("either", {}).get("sentences", {})
    named = {match.group(1) for match in map(SPECIFYING_RE.search, sentences.values()) if match}
    without = [action for action, sentence in sentences.items() if "without specifying" in sentence]
    with_ = [action for action, sentence in sentences.items() if "without specifying" not in sentence]
    if len(named) == 1 and len(without) == 1 and len(with_) == 1:
        return {"parameter": next(iter(named)), "without": without[0], "with": with_[0]}
    return None


def s3_version_choices(page: dict) -> dict[str, dict]:
    """Each S3 operation the user guide gives a version choice and no single required action of its own, wherever its
    request names the version: DeleteObjects names each in its body, so no request's query tells the choice."""
    found = {}
    for heading, entry in page.items():
        head = LEVEL_RE.match(heading)
        if head is None or head.group(2) or any(action.startswith("s3:") for action in entry.get("required", [])):
            continue
        choice = version_choice(entry)
        if choice is not None:
            found[head.group(1)] = choice
    return dict(sorted(found.items()))


def s3_query_parameters(data: Path | None = None) -> dict[str, list[str]]:
    """The query parameters botocore's S3 model gives each operation's request, from the botocore `regen_rest_routes`
    reads unless `data` names one."""
    model = load_model(latest_model_dir(data or resolve_botocore_data(None)[0], "s3"))
    shapes = model.get("shapes", {})
    found = {}
    for operation, spec in model["operations"].items():
        members = shapes.get(spec.get("input", {}).get("shape", ""), {}).get("members", {})
        found[operation] = sorted(member.get("locationName", name) for name, member in members.items()
                                  if member.get("location") == "querystring")
    return found


def s3_sections(documents: list[dict], page: dict | None, models: dict | None,
                query: dict[str, list[str]] | None = None) -> tuple[dict[str, str], dict, dict]:
    """`s3_required` for references that include S3's, nothing for any others (a test's, or a partial set); `query` is
    `s3_query_parameters()` unless given."""
    if not any(document.get("Name") == "s3" for document in documents):
        return {}, {}, {}
    return s3_required(page or {}, models or {}, s3_query_parameters() if query is None else query)


def s3_required(page: dict, models: dict, query: dict[str, list[str]]) -> tuple[dict[str, str], dict, dict]:
    """What the S3 user guide's required-permissions page gives S3's operations (`page`, its vendored `operations`),
    read against the vendored routes' `models` and botocore's S3 `query` parameters (`s3_query_parameters`): each one's
    single required s3 action, and an Either row's choice by the request parameter its sentences name (`versioned`),
    when botocore gives that parameter in the operation's query and the operation has no single required action of its
    own (CopyObject's Either is about its copy source; DeleteObjects names its versions in its body). An operation both
    S3 and S3 Control have takes the page's action for one model's requests alone (`authorizedByModel`): an
    Account-level row's for S3 Control's, any other row's for S3's, the page being S3's guide (S3 Control's
    GetBucketReplication is an S3 on Outposts call). An Account-level row whose S3 Control route names a resource in
    its path is refused. A level on an operation one model has tells nothing apart, so the page's
    "GetAccessPointPolicy (Account-level)" is not read; nor is a heading naming several operations
    ("CreateStorageLensGroup, TagResource"). `MEASURED_BY_MODEL` and `MEASURED_VERSIONED` add what the page does not
    say."""
    s3_ops = models.get("s3", {}).get("operations", {})
    control_ops = models.get("s3control", {}).get("operations", {})
    actions: dict[str, str] = {}
    by_model: dict[str, str] = {}
    s3_model: dict[str, str] = {}
    versioned: dict[str, dict] = {}
    for heading, entry in page.items():
        head = LEVEL_RE.match(heading)
        if head is None:
            continue
        operation, level = head.groups()
        singles = [action for action in entry.get("required", []) if action.startswith("s3:")]
        if level and not (operation in s3_ops and operation in control_ops):
            continue
        if level == "Account":
            if "{" in control_ops[operation]["requestUri"]:
                raise ValueError(f"the S3 user guide heads {operation} Account-level, but S3 Control's route "
                                 f"{control_ops[operation]['requestUri']} names a resource")
            if len(singles) == 1:
                by_model[operation] = singles[0]
            continue
        if len(singles) == 1 and operation in s3_ops and operation in control_ops:
            if singles[0].lower() != f"s3:{operation}".lower():
                s3_model[operation] = singles[0]
        elif len(singles) == 1:
            actions[operation] = singles[0]
        elif not singles and (choice := version_choice(entry)) and choice["parameter"] in query.get(operation, []):
            versioned[operation] = choice
    for (namespace, model, operation), (action, evidence) in MEASURED_BY_MODEL.items():
        if "https://" not in evidence:
            raise ValueError(f"MEASURED_BY_MODEL gives {model}:{operation} with no link to its evidence")
        if operation in by_model:
            raise ValueError(f"MEASURED_BY_MODEL gives {model}:{operation}, which the S3 user guide gives: take it out")
        by_model[operation] = action
    for (namespace, operation), (parameter, without, with_, evidence) in MEASURED_VERSIONED.items():
        if "https://" not in evidence:
            raise ValueError(f"MEASURED_VERSIONED gives {operation} with no link to its evidence")
        if operation in versioned:
            raise ValueError(f"MEASURED_VERSIONED gives {operation}, which the S3 user guide gives: take it out")
        if parameter not in query.get(operation, []):
            raise ValueError(f"MEASURED_VERSIONED gives {operation} a choice by {parameter}, which botocore does not "
                             f"give in its query")
        versioned[operation] = {"parameter": parameter, "without": without, "with": with_}
    models_actions = {model: dict(sorted(operations.items()))
                      for model, operations in (("s3", s3_model), ("s3control", by_model)) if operations}
    return (dict(sorted(actions.items())),
            {"s3": models_actions} if models_actions else {},
            {"s3": dict(sorted(versioned.items()))} if versioned else {})


def versioned_together(versioned: dict, permissions: dict | None) -> dict:
    """`versioned` with, for each S3 operation whose API reference page says what each choice of version needs
    (`load_s3_api_permissions`, its `versionPermissions`), the actions the choice needs beside the one it is checked
    as (`alsoWith`, `alsoWithout`): GetObjectAttributes' "If you pass a version ID in your request, you need both the
    s3:GetObjectVersion and s3:GetObjectVersionAttributes permissions". A page saying it of an operation with no
    version choice, or not naming the action the choice is checked as, is refused."""
    choices = {operation: dict(choice) for operation, choice in versioned.get("s3", {}).items()}
    if not choices:
        return versioned
    for each in (permissions or {}).get("versionPermissions", []):
        choice = choices.get(each["operation"])
        side = "with" if each["versionId"] else "without"
        if choice is None or choice[side] not in each["actions"]:
            raise ValueError(f"the S3 API reference says {each['operation']}'s requests need {each['actions']} "
                             f"({each['sentence']!r}), but the generated version choice is {choice}")
        also = sorted(set(each["actions"]) - {choice[side]})
        if also:
            choice["also" + side.capitalize()] = also
    return {**versioned, "s3": choices}


def namesake_by_model(documents: list[dict], routed: set[str]) -> dict[str, dict[str, dict[str, str]]]:
    """The one answer the reference gives an operation it lists for several SDK clients, for the client named as the
    namespace, when every such client's routes are vendored (`routed`, the models of `rest-routes.json`) so a request's
    route tells which client's it is: S3's GetBucketLifecycleConfiguration is s3:GetLifecycleConfiguration, botocore's
    S3 Control client documenting its own call as s3-outposts:GetLifecycleConfiguration. `authorized_actions_from`
    gives such an operation no answer, AWS authorizing each client's call its own way."""
    consoles = console_namespaces(documents)
    tagging = tagging_actions(documents)
    found: dict[str, dict[str, dict[str, str]]] = {}
    for document in documents:
        namespace = document.get("Name")
        own_actions = {action["Name"].lower() for action in document.get("Actions", []) if isinstance(action, dict)}
        for operation in document.get("Operations", []):
            name = operation.get("Name")
            clients = _sdk_clients(namespace, operation)
            if len(clients) < 2 or namespace not in clients or not clients <= routed or name.lower() in own_actions:
                continue
            authorized = [(service, action) for service, action
                          in _counted_actions(namespace, _authorized_actions(namespace, operation), consoles, tagging)
                          if service == namespace]
            if len({action for _, action in authorized}) == 1:
                action = authorized[0][1]
                if NAME_RE.match(action) and action != name and (namespace, action) not in tagging:
                    found.setdefault(namespace, {}).setdefault(namespace, {})[name] = f"{namespace}:{action}"
    return {namespace: {client: dict(sorted(operations.items())) for client, operations in sorted(clients.items())}
            for namespace, clients in sorted(found.items())}


def spellings(documents: list[dict]) -> dict[str, dict[str, str]]:
    """The reference's spelling of each operation's action that differs from the operation's name only in case:
    MemoryDB's CreateACL is memorydb:CreateAcl, S3's PutBucketCors s3:PutBucketCORS."""
    found: dict[str, dict[str, str]] = {}
    for document in documents:
        namespace = document.get("Name")
        actions = {action["Name"].lower(): action["Name"] for action in document.get("Actions", [])
                   if isinstance(action, dict) and isinstance(action.get("Name"), str)}
        for operation in document.get("Operations", []):
            name = operation.get("Name")
            spelled = actions.get(name.lower()) if isinstance(name, str) else None
            if spelled is not None and spelled != name:
                found.setdefault(namespace, {})[name] = f"{namespace}:{spelled}"
    return {namespace: dict(sorted(operations.items())) for namespace, operations in sorted(found.items())}


def _merged_namespaces(*sources: dict[str, dict]) -> dict[str, dict]:
    """The namespaces of each source given, the operations of one several give together."""
    merged: dict[str, dict] = {}
    for source in sources:
        for namespace, operations in source.items():
            merged.setdefault(namespace, {}).update(operations)
    return {namespace: dict(sorted(operations.items())) for namespace, operations in sorted(merged.items())}


def _merged_by_model(*sources: dict) -> dict:
    merged: dict = {}
    for source in sources:
        for namespace, clients in source.items():
            for client, operations in clients.items():
                merged.setdefault(namespace, {}).setdefault(client, {}).update(operations)
    return {namespace: {client: dict(sorted(operations.items())) for client, operations in sorted(clients.items())}
            for namespace, clients in sorted(merged.items())}


def load_s3_required(source: Path = S3_REQUIRED) -> dict:
    """The vendored S3 user guide page's operations, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8"))["operations"] if source.exists() else {}


def _authorized_actions(namespace: str, operation: dict) -> list[tuple[str, str]]:
    """The operation's authorized actions as (service, name) pairs. A record of the wrong shape is
    a malformed response, not an operation to leave out: skipping it would vendor a map that
    silently lacks the operation."""
    authorized = operation.get("AuthorizedActions") or []
    if not isinstance(authorized, list) or not all(
            isinstance(entry, dict) and isinstance(entry.get("Service"), str)
            and isinstance(entry.get("Name"), str) for entry in authorized):
        raise ValueError(f"{namespace}:{operation['Name']}: 'AuthorizedActions' is not a list of "
                         f"objects with a string 'Service' and 'Name': {authorized!r}")
    return [(entry["Service"], entry["Name"]) for entry in authorized]


def console_namespaces(documents: list[dict]) -> set[str]:
    """The namespaces the Service Reference names a console by its service name (`CONSOLE_SERVICE_NAME_RE`): the
    Billing Console's `aws-portal` and the Support Console's `support-console`."""
    return {document.get("Name") for document in documents
            if CONSOLE_SERVICE_NAME_RE.search(str(document.get("ServiceName") or ""))}


def tagging_actions(documents: list[dict]) -> set[tuple[str, str]]:
    """Each namespace's actions the Service Reference marks as only tagging (`IsTaggingOnly`), as (namespace,
    action): what an operation creating a resource with tags is also authorized by."""
    return {(document.get("Name"), action["Name"]) for document in documents
            for action in document.get("Actions") or []
            if isinstance(action, dict) and isinstance(action.get("Name"), str)
            and ((action.get("Annotations") or {}).get("Properties") or {}).get("IsTaggingOnly") is True}


def _counted_actions(namespace: str, authorized: list[tuple[str, str]], consoles: set[str],
                     tagging: set[tuple[str, str]]) -> list[tuple[str, str]]:
    """The authorized actions that count towards the operation's one action: none of a console's
    (`console_namespaces`), and, beside one other action, none of the namespace's tagging actions
    (`tagging_actions`)."""
    counted = [(service, action) for service, action in authorized if service not in consoles]
    untagged = [(service, action) for service, action in counted
                if service != namespace or (service, action) not in tagging]
    return untagged if len(untagged) == 1 else counted


def _sdk_clients(namespace: str, operation: dict) -> set[str]:
    """The SDK clients the operation is listed for."""
    sdks = operation.get("SDK") or []
    if not isinstance(sdks, list) or not all(
            isinstance(sdk, dict) and isinstance(sdk.get("Name"), str) for sdk in sdks):
        raise ValueError(f"{namespace}:{operation['Name']}: 'SDK' is not a list of objects with a "
                         f"string 'Name': {sdks!r}")
    return {sdk["Name"] for sdk in sdks}


def routed_namespaces(routes: dict, scopes: dict[str, str] | None = None) -> list[str]:
    """The namespaces whose REST routes the vendored routes read: every model's credential scope, or the namespace
    `scopes` (`scope_namespaces`) gives it, as the IoT data plane's `iotdata` is read as `iot`'s."""
    return sorted({(scopes or {}).get(model["credentialScope"], model["credentialScope"])
                   for model in (routes.get("models") or {}).values()})


def scope_namespaces(documents: list[dict], metadata: dict[str, dict] | None = None) -> dict[str, str]:
    """The namespace a request signed or routed under a name that is no namespace is authorized under, sorted by name.

    Each Boto3 client the reference lists operations of goes by its own name, the name botocore's model signs its
    requests with (`signingName`, its endpoint prefix when it gives none) and its endpoint prefix; `metadata` gives each
    client's botocore `metadata`, read from botocore unless given, and a client botocore does not model goes by its own
    name alone. Each of those names no document is a namespace of is authorized under the namespace the reference lists
    the client's operations under: the IoT data plane's client, `iot-data`, signs `iotdata` and is listed under `iot`;
    the Jobs data plane's, `iot-jobs-data`, under `iotjobsdata`; CloudWatch's signs `monitoring`. A name is left out
    when the reference gives it no one namespace: its client is listed under several, or two clients going by it are
    listed under different ones. A name that is a namespace is never moved: S3 signs a directory bucket's requests
    `s3express`, a namespace of its own."""
    namespaces = {document.get("Name") for document in documents}
    listed: dict[str, set[str]] = {}
    for document in documents:
        namespace = document.get("Name")
        for operation in document.get("Operations") or []:
            for client in _sdk_clients(namespace, operation):
                listed.setdefault(client, set()).add(namespace)
    if metadata is None and listed:
        data, _ = resolve_botocore_data(None)
        metadata = {client: load_model(latest_model_dir(data, client))["metadata"] for client in listed
                    if (data / client).is_dir() and latest_version(data / client) is not None}
    found: dict[str, set[str]] = {}
    for client, under in listed.items():
        model = (metadata or {}).get(client) or {}
        prefix = model.get("endpointPrefix")
        for name in {client, model.get("signingName") or prefix, prefix} - {None}:
            if name not in namespaces:
                found.setdefault(name, set()).update(under)
    return {name: next(iter(under)) for name, under in sorted(found.items()) if len(under) == 1}


def actions_without_resource_types(documents: list[dict], namespaces: list[str]) -> dict[str, list[str]]:
    """Each of the namespaces' actions the reference gives no resource type, sorted."""
    by_name = {document.get("Name"): document for document in documents}
    missing = [namespace for namespace in namespaces if namespace not in by_name]
    if missing:
        raise ValueError(f"the Service Reference has no namespace {', '.join(missing)}, whose REST routes "
                         f"rest-routes.json reads")
    found = {}
    for namespace in namespaces:
        actions = by_name[namespace].get("Actions") or []
        if not all(isinstance(action, dict) and isinstance(action.get("Name"), str) for action in actions):
            raise ValueError(f"{namespace}: 'Actions' is not a list of objects with a string 'Name'")
        found[namespace] = sorted(action["Name"] for action in actions if not action.get("Resources"))
    return found


def route_methods(routes: dict, scopes: dict[str, str] | None = None) -> dict[str, dict[str, list[str]]]:
    """Each routed namespace's operations (`routed_namespaces`), with the HTTP methods of every route the vendored
    routes give them, an alternative's own method included."""
    methods: dict[str, dict[str, set[str]]] = {}
    for model in (routes.get("models") or {}).values():
        scope = (scopes or {}).get(model["credentialScope"], model["credentialScope"])
        for operation, route in (model.get("operations") or {}).items():
            found = methods.setdefault(scope, {}).setdefault(operation, set())
            found.add(route["method"])
            found.update(alternative.get("method", route["method"]) for alternative in route.get("alternatives", []))
    return {scope: {operation: sorted(found) for operation, found in sorted(operations.items())}
            for scope, operations in sorted(methods.items())}


def authorized_by_method(documents: list[dict], methods: dict[str, dict[str, list[str]]],
                         renamed: dict[str, dict[str, str]]) -> dict[str, list[str]]:
    """Each routed scope's operations a request on whose route is checked as the action its method names: those
    the reference lists, every time it lists them, with the action of each of their routes' methods, which the
    one-action shape does not already name and no action of their own name settles. Scopes with none are left
    out."""
    by_name = {document.get("Name"): document for document in documents}
    found = {}
    for scope, operations in methods.items():
        document = by_name.get(scope)
        if document is None:
            raise ValueError(f"the Service Reference has no namespace {scope}, whose REST routes rest-routes.json "
                             f"reads")
        own_actions = {action["Name"].lower() for action in document.get("Actions", [])
                       if isinstance(action, dict) and isinstance(action.get("Name"), str)}
        listed: dict[str, list[set[str]]] = {}
        for operation in document.get("Operations", []):
            name = operation.get("Name") if isinstance(operation, dict) else None
            if not isinstance(name, str) or not NAME_RE.match(name):
                raise ValueError(f"{scope}: operation entry without a usable 'Name': {operation!r}")
            listed.setdefault(name, []).append({action for service, action in _authorized_actions(scope, operation)
                                                if service == scope})
        chosen = [operation for operation, route_methods_of in operations.items()
                  if operation in listed and operation not in renamed.get(scope, {})
                  and operation.lower() not in own_actions
                  and all(set(route_methods_of) <= actions for actions in listed[operation])]
        if chosen:
            found[scope] = sorted(chosen)
    return found


def load_source_identity(source: Path = SOURCE_IDENTITY) -> dict | None:
    """The vendored IAM user guide page on source identity, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def load_session_tags(source: Path = SESSION_TAGS) -> dict | None:
    """The vendored IAM user guide page on session tags, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def load_web_identity_claims(source: Path = WEB_IDENTITY_CLAIMS) -> dict | None:
    """The vendored IAM user guide's mapping of OIDC claims to condition keys, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def web_identity_claims(source: dict | None) -> dict:
    """The `webIdentityClaims` section, from the IAM user guide's pages (`source`, `load_web_identity_claims`): under
    `default`, each condition key a token's claims are read as when the guide gives its issuer no tab of its own, the
    claim it is read from, the claim the row's sentence reads it from when that claim has no value (`otherwise`), and
    whether the row says it is available in session (`session`);
    under `audience`, the claims a token's audience is read from, the one AWS STS uses in place of the other first."""
    if not source:
        return {}
    keys = [{"key": row["key"], "claim": row["claim"],
             **({"otherwise": row["otherwise"]} if "otherwise" in row else {}),
             **({"session": True} if row["inSession"] else {})} for row in source["default"]["keys"]]
    return {"default": keys, "audience": [source["audience"]["preferred"], source["audience"]["claim"]]}


def load_shared_oidc_providers(source: Path = SHARED_OIDC_PROVIDERS) -> dict:
    """The vendored table of shared OIDC providers. The file is required: without it a role trusting one would need no
    condition."""
    return json.loads(source.read_text(encoding="utf-8"))


def shared_oidc_providers(source: dict) -> dict:
    """The `sharedOidcProviders` section, from the IAM user guide's table (`source`, `load_shared_oidc_providers`): each
    issuer several organizations share, without its scheme, with the condition keys of which a role trusting it has to
    evaluate one."""
    return dict(sorted((issuer, keys) for row in source["providers"] for issuer, keys in row["required"].items()))


def load_cognito_guide(source: Path = COGNITO_GUIDE) -> dict:
    """The vendored Amazon Cognito developer guide. The file is required: without it a guest would hold everything its
    role allows, and no identity would be given a session."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_guest_session_policy(source: Path = COGNITO_GUIDE) -> dict:
    """The vendored session policies of an identity pool's guests (`load_cognito_guide`)."""
    return load_cognito_guide(source)["guestSessionPolicy"]


def identity_sessions(documents: list[dict], *guides: dict, models: dict[str, dict] | None = None) -> dict:
    """The `identitySessions` section: for the principal each guide (`load_cognito_guide`) says a service assumes a
    role through for an identity it authenticated, the request it assumes the role with, as the guide and botocore
    give it: the action (`action`), the service's own operation doing so (`operation`), and the member of the
    request taking the role (`role`: the member of the guide's example requests, beside the token's and the session
    name's, whose every example value is of an ARN format of a resource the Service Reference gives the action), the
    token (`token`), the session name and its value (`sessionName`), the inline session policy (`inlinePolicy`) and
    the managed session policies with the member of each entry taking a policy's ARN (`managedPolicies`): the
    member whose documentation's first sentence names what the guide calls each, the entry's one member. botocore's
    model of the action's namespace is read, `models` by namespace where given. None for a guide whose action's
    namespace the reference gives no operations of, or none of the action's; one botocore gives no such request or
    member for, or that gives no one member of each, fails the generation."""
    documents_by_name = {document.get("Name"): document for document in documents}
    sessions = {}
    for guide in guides:
        given = guide["identitySession"]
        namespace, _, name = given["action"].partition(":")
        document = documents_by_name.get(namespace) or {}
        if not any(operation.get("Name") == name for operation in document.get("Operations") or []):
            continue
        model = _client_model(namespace, models)
        spec = model["operations"].get(name)
        request = model["shapes"][spec["input"]["shape"]].get("members", {}) if spec and "input" in spec else {}
        if not request or not set(given["members"]) <= set(request):
            raise ValueError(f"botocore's {given['action']} request has no members {given['members']}")
        action = next((each for each in document.get("Actions") or [] if each.get("Name") == name), {})
        formats = [re.compile("^" + re.sub(r"\\\$\\\{[^}]*\\\}", ".+", re.escape(arn)) + "$")
                   for resource in action.get("Resources") or [] for listed in document.get("Resources") or []
                   if listed.get("Name") == resource.get("Name") for arn in listed.get("ARNFormats") or []]
        named = {given["token"], given["sessionName"]["member"]}
        roles = [member for member in given["members"] if member not in named and all(
            any(arn.match(example[member]) for arn in formats) for example in given["examples"] if member in example)]

        def documented(term: str) -> str:
            pattern = re.compile(re.sub(r"y$", "(?:y|ies)", re.escape(term)), re.I)
            found = [member for member, held in request.items()
                     if pattern.search(_first_sentence(held.get("documentation") or ""))]
            if len(found) != 1:
                raise ValueError(f"botocore's {given['action']} request names {len(found)} members {term} first")
            return found[0]

        inline, managed = (documented(given["sessionPolicies"][kind]) for kind in ("inlinePolicy", "managedPolicy"))
        listed = model["shapes"][request[managed]["shape"]]
        entry = model["shapes"].get((listed.get("member") or {}).get("shape", ""), {}).get("members", {})
        if len(roles) != 1 or listed.get("type") != "list" or len(entry) != 1 \
                or model["shapes"][request[inline]["shape"]].get("type") != "string":
            raise ValueError(f"botocore's {given['action']} request gives no one role member of {roles}, no list of "
                             f"one-member entries in {managed}, or no string in {inline}")
        sessions[given["principal"]] = {
            "action": given["action"], "operation": given["operation"], "role": roles[0], "token": given["token"],
            "sessionName": given["sessionName"], "inlinePolicy": inline,
            "managedPolicies": {"member": managed, "entry": next(iter(entry))}}
    return dict(sorted(sessions.items()))


def _first_sentence(documentation: str) -> str:
    """The first sentence of botocore's documentation of a member, which says what the member is."""
    text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", documentation)).strip()
    return re.split(r"(?<=\.)\s", text, maxsplit=1)[0]


def _identity_sessions_hold(section) -> bool:
    def member(given) -> bool:
        return isinstance(given, str) and bool(given)

    return (isinstance(section, dict) and list(section) == sorted(section) and all(
        isinstance(principal, str) and isinstance(session, dict)
        and set(session) == {"action", "operation", "role", "token", "sessionName", "inlinePolicy", "managedPolicies"}
        and isinstance(session["action"], str) and ACTION_RE.match(session["action"])
        and all(member(session[key]) for key in ("operation", "role", "token", "inlinePolicy"))
        and isinstance(session["sessionName"], dict) and member(session["sessionName"].get("member"))
        and member(session["sessionName"].get("value"))
        and isinstance(session["managedPolicies"], dict) and member(session["managedPolicies"].get("member"))
        and member(session["managedPolicies"].get("entry")) for principal, session in section.items()))


def guest_session_policy(source: dict) -> dict:
    """The `guestSessionPolicy` section, from the Amazon Cognito developer guide (`source`,
    `load_guest_session_policy`): the inline policy of the Regions enabled by default (`defaultRegions`), the same one
    without the actions every other Region's leaves out (`otherRegions`), and the name of the AWS managed policy applied
    beside either (`managedPolicy`)."""
    policy, left_out = source["inlinePolicy"], source["exceptInOtherRegions"]
    return {"defaultRegions": policy,
            "otherRegions": {**policy, "Statement": [
                {**statement, "Action": [action for action in statement["Action"] if action not in left_out]}
                for statement in policy["Statement"]]},
            "managedPolicy": source["managedPolicy"]}


def _guest_session_policy_holds(section) -> bool:
    def allows(policy) -> bool:
        statements = policy.get("Statement") if isinstance(policy, dict) else None
        return (isinstance(statements, list) and bool(statements) and all(
            isinstance(statement, dict) and statement.get("Effect") == "Allow"
            and isinstance(statement.get("Action"), list) and bool(statement["Action"])
            and all(isinstance(action, str) and ":" in action for action in statement["Action"])
            for statement in statements))

    return (isinstance(section, dict) and set(section) == {"defaultRegions", "otherRegions", "managedPolicy"}
            and allows(section["defaultRegions"]) and allows(section["otherRegions"])
            and isinstance(section["managedPolicy"], str) and bool(section["managedPolicy"]))


def load_rolesanywhere_guide(source: Path = ROLESANYWHERE_GUIDE) -> dict:
    """The vendored IAM Roles Anywhere User Guide. The file is required: without it a role would be taken with no
    trust policy granting what the guide says it must."""
    return json.loads(source.read_text(encoding="utf-8"))


def role_sessions(documents: list[dict], *guides: dict,
                  requests: dict[str, dict[str, set[str] | dict[str, str | None]]] | None = None) -> dict:
    """The `roleSessions` section: for the service principal each guide (`load_rolesanywhere_guide`) says a role's
    trust relationship is with, the session that service opens for a caller it authenticated itself, as the guide
    gives it: the action of the request it assumes the role with, and the member of that request each member of its
    own it passes into it is (`assume`: botocore's member of the request whose name is the passed member's, case
    aside), the actions the role's trust policy must grant (`trustActions`), the key the source identity is carried
    as, its prefix rules and the longest common name taken (`sourceIdentity`), the mapping rules a profile starts with
    (`attributeMappings`), each certificate field and the part it maps (`fields`), the principal tags
    (`principalTags`), and what trusted identity propagation adds to a session of a profile enabling it: the condition
    key of each value, the digest of the trust anchor's CA certificate, the TIP Subject's sources and default, and the
    longest TIP Subject and its characters (`trustedIdentity`). The request is the operation the Service Reference
    gives the action's namespace by the action's name, its members botocore's (`request_members`, unless `requests`
    gives them by namespace and operation). None for a guide whose request's namespace the reference gives no
    operations of; one the reference gives no such operation, or whose request has no member a passed one is named
    as, fails the generation."""
    documents_by_name = {document.get("Name"): document for document in documents}
    sessions = {}
    for guide in guides:
        namespace, _, name = guide["assume"]["action"].partition(":")
        listed = (documents_by_name.get(namespace) or {}).get("Operations") or []
        if not listed:
            continue
        operation = next((each for each in listed if each.get("Name") == name), None)
        held = (requests or {}).get(namespace) if requests is not None else request_members(namespace)
        members = {member.lower(): member for member in ((held or {}).get(name) or {} if operation else {})}
        passed = {member: members.get(member.lower()) for member in guide["assume"]["passed"]}
        if None in passed.values():
            raise ValueError(f"botocore's {guide['assume']['action']} request has no member named as "
                             f"{guide['principal']} passes {sorted(passed)}")
        sessions[guide["principal"]] = {"assume": {"action": guide["assume"]["action"], "members": passed},
                                        **{field: guide[field] for field in ROLE_SESSION_FIELDS if field != "assume"}}
    return dict(sorted(sessions.items()))


def load_dsql_guide(source: Path = DSQL_GUIDE) -> dict:
    """The vendored Amazon Aurora DSQL User Guide. The file is required: without it a cluster's policy denying its
    caller every way to change it would be attached."""
    return json.loads(source.read_text(encoding="utf-8"))


def policy_lockouts(documents: list[dict], *guides: dict,
                    requests: dict[str, dict[str, dict[str, str | None]]] | None = None) -> dict[str, dict]:
    """The `policyLockouts` section: for the namespace of the actions each guide (`load_dsql_guide`) says a resource's
    policy may not deny the principal attaching it all of ("It doesn't deny you both dsql:PutClusterPolicy and
    dsql:DeleteClusterPolicy."), those actions (`actions`), and the member of the request attaching such a policy
    anyway ("set bypassPolicyLockoutSafetyCheck to true", `bypass`). Each action must be one the Service Reference
    lists, and the member one of botocore's request of an operation the reference gives one of the actions
    (`request_members`, unless `requests` gives them by namespace and operation). A namespace the reference documents
    do not hold, or give no operations of, is left out; actions of two namespaces, an action the reference does not
    list, or a member of no such request fail the generation."""
    by_name = {document.get("Name"): document for document in documents}
    lockouts = {}
    for guide in guides:
        given = guide["policyLockout"]
        namespaces = {action.split(":", 1)[0] for action in given["actions"]}
        if len(namespaces) != 1:
            raise ValueError(f"{given['page']} says a policy may not deny {given['actions']}, of {len(namespaces)} "
                             f"namespaces, not one")
        namespace = namespaces.pop()
        if not (by_name.get(namespace) or {}).get("Operations"):
            continue
        listed = [_action_and_types(by_name, action)[0] for action in given["actions"]]
        if None in listed:
            raise ValueError(f"{given['page']} says a policy may not deny {given['actions']}, which the Service "
                             f"Reference does not all list")
        held = (requests or {}).get(namespace) if requests is not None else request_members(namespace)
        operations = {operation for action in given["actions"]
                      for operation in _action_operations(by_name[namespace], action.split(":", 1)[1])}
        if not any(given["bypass"] in ((held or {}).get(operation) or {}) for operation in operations):
            raise ValueError(f"{given['page']} attaches a policy denying {given['actions']} with {given['bypass']}, "
                             f"a member of no botocore request of {sorted(operations)}")
        lockouts[namespace] = {"actions": given["actions"], "bypass": given["bypass"]}
    return dict(sorted(lockouts.items()))


def _action_operations(document: dict, action: str) -> list[str]:
    """The operations the Service Reference `document` gives authorized by `action`."""
    return [operation.get("Name") for operation in document.get("Operations") or []
            if any(each.get("Name") == action for each in operation.get("AuthorizedActions") or [])]


def load_autoscaling_guide(source: Path = AUTOSCALING_GUIDE) -> dict:
    """The vendored Amazon EC2 Auto Scaling User Guide. The file is required: without it a group's notifications would
    be published with no check of the topic's policy."""
    return json.loads(source.read_text(encoding="utf-8"))


def service_role_notifications(documents: list[dict], policies: dict, *guides: dict) -> dict[str, dict]:
    """The `serviceRoleNotifications` section: for the service principal each guide's service-linked role trusts
    (`load_autoscaling_guide`), the role and the action it publishes notifications with, as the guide and the AWS
    managed policy it names give it. The guide says what the role's permissions policy allows by namespace ("The role
    permissions policy, AutoScalingServiceRolePolicy, allows Amazon EC2 Auto Scaling to complete the following
    actions: ... sns - Publish notifications to Amazon SNS when instances launch or terminate."), and the action is
    the one of that namespace the policy (`policies`, `load_managed_policy_documents`) allows. A namespace the reference
    documents do not hold is left out; a policy the catalog does not hold, one allowing other than one action of the
    namespace, or an action the reference does not list fail the generation."""
    by_name = {document.get("Name"): document for document in documents}
    found = {}
    for guide in guides:
        role = guide["serviceLinkedRole"]
        namespace = role["notifications"]["namespace"]
        if namespace not in by_name:
            continue
        policy = policies.get(role["policy"])
        if policy is None:
            raise ValueError(f"{role['page']} names {role['policy']}, which the managed policy catalog does not hold")
        allowed = sorted({action for statement in policy.get("Statement") or [] if statement.get("Effect") == "Allow"
                          for action in (statement["Action"] if isinstance(statement.get("Action"), list)
                                         else [statement.get("Action")])
                          if isinstance(action, str) and action.split(":", 1)[0] == namespace})
        if len(allowed) != 1 or "*" in allowed[0] or _action_and_types(by_name, allowed[0])[0] is None:
            raise ValueError(f"{role['policy']} allows {allowed} of {namespace}, not one action the reference lists")
        found[role["principal"]] = {"role": role["role"], "action": allowed[0]}
    return dict(sorted(found.items()))


def load_cfn_template_reference(source: Path = CFN_TEMPLATE_REFERENCE) -> dict:
    """The vendored AWS CloudFormation Template Reference. The file is required: without it a Fn::GetStackOutput would
    read another stack's outputs through a role allowed nothing."""
    return json.loads(source.read_text(encoding="utf-8"))


def get_stack_output_role(documents: list[dict], source: dict) -> dict:
    """The `getStackOutputRole` section: the action the role a Fn::GetStackOutput names must be allowed on the stack it
    reads, as the Template Reference (`source`, `load_cfn_template_reference`) says ("The ARN of an IAM role with
    cloudformation:DescribeStacks permissions on the referenced stack"). Empty where the reference documents do not
    hold the action's namespace; an action the reference does not list fails the generation."""
    by_name = {document.get("Name"): document for document in documents}
    action = source["getStackOutput"]["action"]
    if action.split(":", 1)[0] not in by_name:
        return {}
    if _action_and_types(by_name, action)[0] is None:
        raise ValueError(f"{source['getStackOutput']['page']} says the role needs {action}, which the Service "
                         f"Reference does not list")
    return {"action": action}


def load_lambda_permissions(source: Path = LAMBDA_PERMISSIONS) -> dict:
    """The vendored AWS Lambda Developer Guide. The file is required: without it a Web Function revision's code would
    be read with no check of the bucket's policy."""
    return json.loads(source.read_text(encoding="utf-8"))


def code_package_reads(versioned: dict, *sources: dict) -> dict[str, dict]:
    """The `codePackageReads` section: for the service principal each guide says must be granted two actions on a code
    package it reads (`webFunctionCode`, `load_lambda_permissions`), the action it reads the package as, the other being
    the one a request naming a version is checked as, by the one operation of the `versioned` section pairing them
    ("The bucket policy must grant the Lambda service principal (lambda.amazonaws.com) s3:GetObject and
    s3:GetObjectVersion permissions": s3:GetObject, whose GetObject naming a version is s3:GetObjectVersion). A
    namespace the section does not hold is left out; actions no operation pairs, or operations pair the other way round
    too, fail the generation. Several operations pairing them alike (GetObject, GetObjectAttributes) give one action."""
    found = {}
    for source in sources:
        code = source["webFunctionCode"]
        namespaces = {action.split(":", 1)[0] for action in code["actions"]}
        if len(namespaces) != 1:
            raise ValueError(f"{code['page']} names {code['actions']}, not the actions of one namespace")
        operations = versioned.get(namespaces.pop())
        if operations is None:
            continue
        paired = sorted({choice["without"] for choice in operations.values()
                         if sorted([choice.get("without"), choice.get("with")]) == sorted(code["actions"])})
        if len(paired) != 1:
            raise ValueError(f"{code['page']} names {code['actions']}, which the operations pair as {len(paired)} "
                             f"actions and the ones naming a version are checked as, not one")
        found[code["principal"]] = {"action": paired[0]}
    return dict(sorted(found.items()))


def load_appsync_guide(source: Path = APPSYNC_GUIDE) -> dict:
    """The vendored AWS AppSync GraphQL Developer Guide. The file is required: without it a data source's role would be
    taken on with no check of what it may do."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_quicksight_guide(source: Path = QUICKSIGHT_GUIDE) -> dict:
    """The vendored Amazon Quick Sight Developer Guide. The file is required: without it a dashboard's permissions would
    be read with no grant to read them by."""
    return json.loads(source.read_text(encoding="utf-8"))


def resource_grants(documents: list[dict], **guides: dict) -> dict[str, list[dict]]:
    """The `resourceGrants` section: by the namespace of the service each guide is (`load_quicksight_guide`), what its
    example of the command granting a resource's own permissions grants (`dashboardGrant`): the type the Service
    Reference gives the action of the one operation the command names (`update-dashboard-permissions`,
    UpdateDashboardPermissions, on a dashboard), its ARN formats, and the actions granted, each of the namespace and,
    where the reference lists it, on that type: it lists no quicksight:QueryDashboard, an action of a dashboard's own
    permissions alone. A service whose namespace the reference documents do not hold is left out; a command naming no
    operation or several, an operation on no type or several, or an action of another namespace or on another type,
    fail the generation."""
    by_name = {document.get("Name"): document for document in documents}
    found: dict[str, list[dict]] = {}
    for namespace, guide in sorted(guides.items()):
        if namespace not in by_name:
            continue
        grant = guide["dashboardGrant"]
        command = grant["command"].split()[-1]
        operations = [operation for operation in by_name[namespace].get("Operations") or []
                      if _snake(str(operation.get("Name"))).replace("_", "-") == command]
        actions = [f"{each.get('Service')}:{each.get('Name')}" for each in
                   (operations[0].get("AuthorizedActions") or [] if len(operations) == 1 else [])]
        types = _action_and_types(by_name, actions[0])[1] if len(actions) == 1 else []
        if len(types) != 1:
            raise ValueError(f"{grant['page']} grants by {command}, which names {len(operations)} operations of "
                             f"{namespace} authorized by {actions} on the types {types}, not one")
        for action in grant["actions"]:
            listed, on = _action_and_types(by_name, action) if action.startswith(namespace + ":") else ({}, [])
            if listed is not None and types[0] not in on:
                raise ValueError(f"{grant['page']} grants {action}, which is of another namespace or the Service "
                                 f"Reference gives another type than {types[0]}")
        formats = next(resource.get("ARNFormats") or [] for resource in by_name[namespace].get("Resources") or []
                       if resource.get("Name") == types[0])
        found[namespace] = [{"type": types[0], "arnFormats": formats, "actions": list(grant["actions"])}]
    return found


def load_secret_reader_policies() -> dict[str, dict]:
    """What each guide of `SECRET_READER_SOURCES` gives a service reading a secret, by the namespace of the service. The
    files are required: without them a secret would be read with no check of the role or caller reading it."""
    return {namespace: json.loads(path.read_text(encoding="utf-8"))[field]
            for namespace, (path, field) in SECRET_READER_SOURCES.items()}


def secret_readers(documents: list[dict], policies: dict[str, dict]) -> dict[str, list[dict]]:
    """The `secretReaders` section: by the namespace of a service reading a secret, what the role or the caller it
    reads the secret as needs (`load_secret_reader_policies`), as the one role of `guideRoleGrants`'s shape. A policy's
    statements give their actions as `guide_role_grants` reads a guide's role's, on the type each resource fits or, for
    an action the reference gives no type, on none (`anywhere`); a requirement naming actions and no resource gives
    each on the one type the reference gives it, or on none where it gives none. A service whose namespace the
    reference documents do not hold is left out; an action the reference does not list, one it gives several types
    named with no resource, or a policy giving nothing on a typed resource, fails the generation."""
    by_name = {document.get("Name"): document for document in documents}
    found: dict[str, list[dict]] = {}
    for namespace, policy in sorted(policies.items()):
        if namespace not in by_name:
            continue
        if "statements" in policy:
            statements = [{"service": namespace, "page": policy["page"], "actions": statement["actions"],
                           "resources": statement["resources"]} for statement in policy["statements"]]
            for statement in statements:
                for action in statement["actions"]:
                    if _action_and_types(by_name, action)[0] is None:
                        raise ValueError(f"{policy['page']} allows {action}, which the Service Reference does not "
                                         f"list")
            roles = guide_role_grants(documents, {"guideRolePolicies": statements}).get(namespace, [])
            if len(roles) != 1:
                raise ValueError(f"{policy['page']} gives the role {namespace} reads a secret as nothing on a typed "
                                 f"resource")
            found[namespace] = roles
            continue
        grants: dict[str, dict[str, list[str]]] = {}
        anywhere: dict[str, list[str]] = {}
        for action in policy["actions"]:
            listed, types = _action_and_types(by_name, action)
            if listed is None or len(types) > 1:
                raise ValueError(f"{policy['page']} names {action}, which the Service Reference "
                                 f"{f'gives the resource types {types}' if listed else 'does not list'}, not one or "
                                 f"none")
            action_namespace = action.split(":", 1)[0]
            held = grants.setdefault(action_namespace, {}).setdefault(types[0], []) if types \
                else anywhere.setdefault(action_namespace, [])
            if action not in held:
                held.append(action)
        if not grants:
            raise ValueError(f"{policy['page']} gives the caller {namespace} reads a secret as nothing on a typed "
                             f"resource")
        found[namespace] = [{"page": policy["page"], "grants": {
            each: [{"type": kind, "arnFormats": next(resource["ARNFormats"] for resource
                                                     in by_name[each]["Resources"] if resource.get("Name") == kind),
                    "actions": actions} for kind, actions in sorted(kinds.items())]
            for each, kinds in sorted(grants.items())},
            **({"anywhere": dict(sorted(anywhere.items()))} if anywhere else {})}]
    return found


def data_source_role_actions(documents: list[dict], **guides: dict) -> dict[str, list[dict]]:
    """The `dataSourceRoleActions` section: by the namespace of the service each guide is (`load_appsync_guide`), each
    action the policies it gives the role a data source is accessed as allow (`dataSourceRolePolicies`), with the
    resource type the Service Reference gives that action whose ARN format the statement's resource fits, and the
    service that ARN names: lambda:InvokeFunction on a function (lambda), rds-data:ExecuteStatement on a cluster (rds),
    secretsmanager:GetSecretValue on a secret (secretsmanager). A service whose namespace the reference documents do not
    hold is left out; an action the reference does not list, a resource fitting no type of it or several, or two
    actions on resources of one service, fail the generation."""
    by_name = {document.get("Name"): document for document in documents}
    found = {}
    for namespace, guide in sorted(guides.items()):
        if namespace not in by_name:
            continue
        actions = []
        for policy in guide["dataSourceRolePolicies"]:
            for statement in policy["statements"]:
                resource = statement["resources"][0]
                for action in statement["actions"]:
                    listed, types = _action_and_types(by_name, action)
                    if listed is None:
                        raise ValueError(f"{policy['pages'][0]} allows {action}, which the Service Reference does not "
                                         f"list")
                    resources = {each.get("Name"): each.get("ARNFormats") or []
                                 for each in by_name[action.split(":", 1)[0]].get("Resources") or []}
                    fitting = [kind for kind in types
                               if any(_fits(resource, arn_format) for arn_format in resources.get(kind, []))]
                    if len(fitting) != 1:
                        raise ValueError(f"{policy['pages'][0]} allows {action} on {resource}, which fits {fitting} of "
                                         f"the types the Service Reference gives it, not one")
                    actions.append({"action": action, "type": fitting[0], "arnService": resource.split(":")[2]})
        services = [each["arnService"] for each in actions]
        if len(services) != len(set(services)):
            raise ValueError(f"{namespace}'s data source role policies allow several actions on one service's "
                             f"resources: {actions}")
        found[namespace] = actions
    return found


# The sentence botocore documents the error a service refuses an event subscription with when it may not publish its
# notifications to the topic: Redshift's "You do not have permission to publish to the specified Amazon SNS topic.",
# RDS's "You do not have permission to publish to the SNS topic ARN."
TOPIC_PUBLISH_REFUSAL_RE = re.compile(r"^You do not have permission to (?P<verb>[a-z]+) to the (?:specified )?"
                                      r"(?:Amazon )?(?P<service>[A-Z]+) topic\b")


def topic_publish_actions(documents: list[dict], renamed: dict[str, dict[str, str]],
                          models: Callable[[str], dict | None] | None = None) -> dict[str, str]:
    """The `topicPublishActions` section: by the namespace of each service one of whose clients' botocore models
    (`models`, the newest botocore has of each client the Service Reference lists the namespace's operations for,
    unless given) documents an error refusing a request for a topic the service may not publish to
    (`TOPIC_PUBLISH_REFUSAL_RE`), the action the Service Reference authorizes the one operation of the topic's service
    named as the sentence's verb with (`_call_action`): Redshift's and RDS's sns:Publish. A verb naming no operation of
    the topic's service or several, or clients of one namespace documenting different actions, fail the generation."""
    by_name = {document.get("Name"): document for document in documents}
    if models is None:
        data, _ = resolve_botocore_data(None)

        def models(client: str) -> dict | None:
            return (_botocore_model(client) if (data / client).is_dir() and latest_version(data / client) is not None
                    else None)
    found: dict[str, str] = {}
    for namespace, document in sorted(by_name.items()):
        clients = sorted({client for operation in document.get("Operations") or []
                          for client in _sdk_clients(namespace, operation)})
        for client in clients:
            model = models(client) or {}
            for name, shape in sorted((model.get("shapes") or {}).items()):
                said = TOPIC_PUBLISH_REFUSAL_RE.match(_documentation_text(shape.get("documentation", ""))) \
                    if shape.get("exception") else None
                if said is None:
                    continue
                service = said.group("service").lower()
                named = [operation.get("Name") for operation in by_name.get(service, {}).get("Operations") or []
                         if str(operation.get("Name")).lower() == said.group("verb")]
                action = _call_action(by_name, renamed, f"{service}:{named[0]}") if len(named) == 1 else None
                if action is None:
                    raise ValueError(f"{client}'s {name} refuses a topic {service} may not {said.group('verb')} to, "
                                     f"which names {named} of the operations the Service Reference lists, not one")
                if found.setdefault(namespace, action) != action:
                    raise ValueError(f"the clients of {namespace} document publishing to a topic as "
                                     f"{found[namespace]} and {action}")
    return found


# The sentence botocore documents the role a scheduled action runs its operation as with, the principal it names in the
# same documentation, and the sentence it documents the target naming that operation with.
SCHEDULED_ROLE_RE = re.compile(r"\bThis IAM role must have permission to run the (?P<service>[^.]+?) API operation in "
                               r"the scheduled action\.")
SCHEDULER_PRINCIPAL_RE = re.compile(r"\(Principal (?P<principal>[a-z0-9-]+(?:\.[a-z0-9-]+)+)\)")
SCHEDULED_TARGET_RE = re.compile(r"^A JSON format string of the (?P<service>[^.]+?) API operation with input "
                                 r"parameters\.")


def scheduled_action_targets(documents: list[dict], models: Callable[[str], dict | None] | None = None
                             ) -> dict[str, dict]:
    """The `scheduledActionTargets` section: by the namespace of each service one of whose clients' botocore models
    (`models`, as `topic_publish_actions` reads them, unless given) documents a structure whose member is the role a
    scheduled action runs as (`SCHEDULED_ROLE_RE`) beside the member, or the shape of the member, that is its target
    (`SCHEDULED_TARGET_RE`): the principal the role's documentation names (`SCHEDULER_PRINCIPAL_RE`), and by each member
    of the target the one operation of the model named as it, case aside: Redshift's scheduler.redshift.amazonaws.com
    running PauseCluster, ResizeCluster and ResumeCluster, Redshift Serverless's createSnapshot running CreateSnapshot.
    A structure with several roles or targets, a role naming no principal or several, a target member naming no
    operation or several, a client documenting different principals or targets, or an operation the reference does
    not list, fail the generation."""
    by_name = {document.get("Name"): document for document in documents}
    if models is None:
        data, _ = resolve_botocore_data(None)

        def models(client: str) -> dict | None:
            return (_botocore_model(client) if (data / client).is_dir() and latest_version(data / client) is not None
                    else None)
    found: dict[str, dict] = {}
    for namespace, document in sorted(by_name.items()):
        held = {str(operation.get("Name")) for operation in document.get("Operations") or []}
        clients = sorted({client for operation in document.get("Operations") or []
                          for client in _sdk_clients(namespace, operation)})
        for client in clients:
            model = models(client) or {}
            shapes = model.get("shapes") or {}
            for name, shape in sorted(shapes.items()):
                members = shape.get("members") or {}
                roles = [member for member, spec in members.items()
                         if SCHEDULED_ROLE_RE.search(_documentation_text(spec.get("documentation", "")))]
                if not roles:
                    continue
                targets = [member for member, spec in members.items()
                           if SCHEDULED_TARGET_RE.search(_documentation_text(spec.get("documentation", "")))
                           or SCHEDULED_TARGET_RE.search(_documentation_text(
                               shapes.get(spec.get("shape"), {}).get("documentation", "")))]
                principals = SCHEDULER_PRINCIPAL_RE.findall(
                    _documentation_text(members[roles[0]].get("documentation", "")))
                if len(roles) != 1 or len(targets) != 1 or len(principals) != 1:
                    raise ValueError(f"{client}'s {name} documents the roles {roles} of a scheduled action, the "
                                     f"targets {targets} and the principals {principals}, not one each")
                ran = {}
                for member in shapes[members[targets[0]]["shape"]].get("members") or {}:
                    named = [operation for operation in model.get("operations") or {}
                             if operation.lower() == member.lower()]
                    if len(named) != 1 or named[0] not in held:
                        raise ValueError(f"{client}'s {name} targets {member}, which names {named} of its operations, "
                                         f"not one the Service Reference lists under {namespace}")
                    ran[member] = named[0]
                entry = {"principal": principals[0], "targets": dict(sorted(ran.items()))}
                if not ran or found.setdefault(namespace, entry) != entry:
                    raise ValueError(f"the clients of {namespace} document a scheduled action as {found[namespace]} "
                                     f"and {entry}")
    return found


# The sentence botocore documents an operation putting a resource policy that shares a service's resources with other
# accounts with, the sentence leading the example policy of a share in the documentation of a member of its request,
# and the code the example is written in.
SHARING_POLICY_RE = re.compile(r"\byou can use policies to share (?P<shared>[a-z ]+?) across "
                               r"(?:Amazon Web Services|AWS) accounts\.")
SHARING_EXAMPLE_RE = re.compile(r"\bthe following policy grants (?:a user )?authorization to (?P<verb>[a-z]+) an? "
                                r"(?P<shared>[a-z ]+?)\.")
DOCUMENTED_CODE_RE = re.compile(r"<code>(?P<code>.*?)</code>", re.DOTALL)


def sharing_policy_actions(documents: list[dict], models: Callable[[str], dict | None] | None = None
                           ) -> dict[str, list[str]]:
    """The `sharingPolicyActions` section: by the namespace of each service one of whose clients' botocore models
    (`models`, as `topic_publish_actions` reads them, unless given) documents an operation putting a policy that
    shares the service's resources with other accounts (`SHARING_POLICY_RE`), the actions the example policy of a
    share a member of its request documents (`SHARING_EXAMPLE_RE`) allows: Redshift Serverless's
    redshift-serverless:RestoreFromSnapshot ("the following policy grants a user authorization to restore a
    snapshot"). An operation with no such example or several, an example that is no policy or allows no action, an
    action the reference does not list, or clients of one namespace documenting different actions, fail the
    generation."""
    by_name = {document.get("Name"): document for document in documents}
    if models is None:
        data, _ = resolve_botocore_data(None)

        def models(client: str) -> dict | None:
            return (_botocore_model(client) if (data / client).is_dir() and latest_version(data / client) is not None
                    else None)
    found: dict[str, list[str]] = {}
    for namespace, document in sorted(by_name.items()):
        listed = {f"{namespace}:{action.get('Name')}" for action in document.get("Actions") or []}
        clients = sorted({client for operation in document.get("Operations") or []
                          for client in _sdk_clients(namespace, operation)})
        for client in clients:
            model = models(client) or {}
            shapes = model.get("shapes") or {}
            for name, operation in sorted((model.get("operations") or {}).items()):
                if not SHARING_POLICY_RE.search(_documentation_text(operation.get("documentation", ""))):
                    continue
                members = shapes.get((operation.get("input") or {}).get("shape"), {}).get("members") or {}
                examples = [spec.get("documentation", "") for spec in members.values()
                            if SHARING_EXAMPLE_RE.search(_documentation_text(spec.get("documentation", "")))]
                codes = [match.group("code") for example in examples for match in DOCUMENTED_CODE_RE.finditer(example)]
                if len(examples) != 1 or len(codes) != 1:
                    raise ValueError(f"{client}'s {name} shares resources by a policy its request gives "
                                     f"{len(examples)} examples of in {len(codes)} codes, not one")
                written = html.unescape(codes[0]).strip()
                try:
                    policy = json.loads(json.loads(written) if written.startswith('"') else written)
                except (json.JSONDecodeError, TypeError) as e:
                    raise ValueError(f"{client}'s {name} gives an example policy that is no JSON ({e})") from e
                statements = policy.get("Statement") if isinstance(policy, dict) else None
                statements = statements if isinstance(statements, list) else [statements]
                actions = list(dict.fromkeys(action for statement in statements if isinstance(statement, dict)
                                             and statement.get("Effect") == "Allow"
                                             for action in ([statement.get("Action")]
                                                            if isinstance(statement.get("Action"), str)
                                                            else statement.get("Action") or [])))
                if not actions or any(action not in listed for action in actions):
                    raise ValueError(f"{client}'s {name} gives an example policy allowing {actions}, not actions the "
                                     f"Service Reference lists under {namespace}")
                if found.setdefault(namespace, actions) != actions:
                    raise ValueError(f"the clients of {namespace} document sharing by a policy allowing "
                                     f"{found[namespace]} and {actions}")
    return found


def _sharing_policy_actions_hold(section) -> bool:
    return isinstance(section, dict) and list(section) == sorted(section) and all(
        NAMESPACE_RE.match(str(namespace)) and isinstance(actions, list) and bool(actions)
        and all(isinstance(action, str) and ACTION_RE.match(action) and action.startswith(namespace + ":")
                and "*" not in action for action in actions)
        for namespace, actions in section.items())


def _scheduled_action_targets_hold(section) -> bool:
    return isinstance(section, dict) and list(section) == sorted(section) and all(
        NAMESPACE_RE.match(str(namespace)) and isinstance(entry, dict) and set(entry) == {"principal", "targets"}
        and isinstance(entry["principal"], str)
        and SCHEDULER_PRINCIPAL_RE.fullmatch(f"(Principal {entry['principal']})") is not None
        and isinstance(entry["targets"], dict) and bool(entry["targets"])
        and list(entry["targets"]) == sorted(entry["targets"])
        and all(isinstance(member, str) and isinstance(operation, str) and member.lower() == operation.lower()
                for member, operation in entry["targets"].items())
        for namespace, entry in section.items())


def _topic_publish_actions_hold(section) -> bool:
    return isinstance(section, dict) and list(section) == sorted(section) and all(
        isinstance(namespace, str) and bool(namespace) and isinstance(action, str) and ACTION_RE.match(action)
        and "*" not in action for namespace, action in section.items())


def load_apigateway_guide(source: Path = APIGATEWAY_GUIDE) -> dict:
    """The vendored Amazon API Gateway Developer Guide. The file is required: without it an integration naming its
    function alone would invoke it with no request read."""
    return json.loads(source.read_text(encoding="utf-8"))


def integration_invoke_paths(models: dict, guide: dict) -> dict[str, dict[str, str]]:
    """The `integrationInvokePaths` section: by the service the URI an integration invokes a Lambda function by names
    (`lambdaInvokeUri` of the API Gateway guide, `load_apigateway_guide`), the request URI of the one route of the
    service's vendored models (`models`, those of `rest-routes.json`) that takes the path the guide gives of it, with
    the one label the route carries the function in: Lambda's Invoke, /2015-03-31/functions/{FunctionName}/invocations.
    A service none of whose models is vendored is left out; a path no route takes or routes of several operations take,
    a route of an operation other than the action the guide names, or one with other than one label, fail the
    generation."""
    uri = guide["lambdaInvokeUri"]
    service = uri["prefix"].split(":")[4]
    vendored = [model for model in models.values() if model.get("credentialScope") == service]
    if not vendored:
        return {}
    taking = {}
    for model in vendored:
        for operation, route in (model.get("operations") or {}).items():
            labels = _uri_labels(route["requestUri"], uri["path"])
            if labels is not None:
                taking.setdefault(operation, set()).add((route["requestUri"].split("?", 1)[0], tuple(sorted(labels))))
    if list(taking) != [uri["action"]] or len(taking[uri["action"]]) != 1:
        raise ValueError(f"{uri['page']} gives {uri['path']} as the path of Lambda's {uri['action']}, which the "
                         f"vendored routes of {service} take as {sorted(taking)}")
    request_uri, labels = next(iter(taking[uri["action"]]))
    if len(labels) != 1:
        raise ValueError(f"{uri['page']} gives {uri['path']}, whose route {request_uri} carries {list(labels)}, not "
                         f"one label")
    return {service: {"requestUri": request_uri, "label": labels[0]}}


def _integration_invoke_paths_hold(section) -> bool:
    return isinstance(section, dict) and list(section) == sorted(section) and all(
        isinstance(service, str) and bool(service) and isinstance(given, dict) and set(given) == {"requestUri", "label"}
        and isinstance(given["label"], str) and bool(given["label"]) and isinstance(given["requestUri"], str)
        and given["requestUri"].startswith("/") and given["requestUri"].count("{" + given["label"] + "}") == 1
        for service, given in section.items())


def _role_grants(namespaces) -> bool:
    return isinstance(namespaces, dict) and bool(namespaces) and all(
        NAMESPACE_RE.match(namespace) and isinstance(kinds, list) and kinds
        and all(isinstance(kind, dict) and set(kind) == {"type", "arnFormats", "actions"}
                and _arn_formats(kind["arnFormats"]) and isinstance(kind["actions"], list) and kind["actions"]
                and all(ACTION_RE.match(str(action)) and str(action).startswith(namespace + ":")
                        for action in kind["actions"])
                for kind in kinds)
        for namespace, kinds in namespaces.items())


def _arn_formats(formats) -> bool:
    return isinstance(formats, list) and bool(formats) and all(str(arn).startswith("arn:") for arn in formats)


def _guide_roles_hold(roles) -> bool:
    """Whether `roles` are roles of a guide as `guide_role_grants` gives them: each its page, what it needs by the
    namespace and resource type, and optionally what it needs on no resource and the services it trusts."""
    return isinstance(roles, list) and bool(roles) and all(
        isinstance(role, dict) and {"page", "grants"} <= set(role) <= {"page", "grants", "anywhere", "trusts"}
        and all(isinstance(trusted, str) and re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)*", trusted)
                for trusted in role.get("trusts") or [])
        and str(role["page"]).startswith("https://") and _role_grants(role["grants"])
        and all(isinstance(actions, list) and actions
                and all(ACTION_RE.match(str(action)) and str(action).startswith(namespace + ":") for action in actions)
                for namespace, actions in (role.get("anywhere") or {}).items())
        for role in roles)


def _data_source_role_actions_hold(section) -> bool:
    return isinstance(section, dict) and list(section) == sorted(section) and all(
        isinstance(actions, list) and actions and all(
            isinstance(each, dict) and set(each) == {"action", "type", "arnService"}
            and isinstance(each["action"], str) and ACTION_RE.match(each["action"]) and "*" not in each["action"]
            and isinstance(each["type"], str) and bool(each["type"])
            and isinstance(each["arnService"], str) and bool(each["arnService"]) for each in actions)
        and len({each["arnService"] for each in actions}) == len(actions)
        for actions in section.values())


def _service_role_notifications_hold(section) -> bool:
    return isinstance(section, dict) and list(section) == sorted(section) and all(
        isinstance(principal, str) and principal.endswith(".amazonaws.com") and isinstance(given, dict)
        and set(given) == {"role", "action"} and isinstance(given["role"], str) and bool(given["role"])
        and isinstance(given["action"], str) and ACTION_RE.match(given["action"]) and "*" not in given["action"]
        for principal, given in section.items())


def _policy_lockouts_hold(section) -> bool:
    return isinstance(section, dict) and list(section) == sorted(section) and all(
        isinstance(given, dict) and set(given) == {"actions", "bypass"} and isinstance(given["actions"], list)
        and len(given["actions"]) > 1 and all(isinstance(action, str) and ACTION_RE.match(action)
                                              and action.split(":", 1)[0] == namespace for action in given["actions"])
        and isinstance(given["bypass"], str) and bool(given["bypass"]) for namespace, given in section.items())


def _role_sessions_hold(section) -> bool:
    def actions(listed) -> bool:
        return isinstance(listed, list) and bool(listed) and all(
            isinstance(action, str) and ACTION_RE.match(action) for action in listed)

    def identity(given) -> bool:
        return (isinstance(given, dict) and isinstance(given.get("key"), str) and ":" in given["key"]
                and isinstance(given.get("refusedAbove"), int) and isinstance(given.get("rules"), list)
                and isinstance(given.get("separator"), str) and len(given["separator"]) == 1
                and bool(given["rules"]) and all(isinstance(rule, dict) and isinstance(rule.get("prefix"), str)
                                                 and (isinstance(rule.get("rdn"), str) or written(
                                                     rule.get("serialNumber")))
                                                 for rule in given["rules"]))

    def written(given) -> bool:
        return (isinstance(given, dict) and isinstance(given.get("radix"), int) and 2 <= given["radix"] <= 36
                and isinstance(given.get("pad"), str) and len(given["pad"]) == 1
                and isinstance(given.get("padMultiple"), int) and given["padMultiple"] > 0)

    def mappings(given) -> bool:
        return isinstance(given, list) and bool(given) and all(
            isinstance(mapping, dict) and isinstance(mapping.get("certificateField"), str)
            and isinstance(mapping.get("mappingRules"), list)
            and all(isinstance(rule, dict) and isinstance(rule.get("specifier"), str)
                    for rule in mapping["mappingRules"]) for mapping in given)

    def tags(given) -> bool:
        return (isinstance(given, dict) and isinstance(given.get("prefix"), str) and given["prefix"].endswith("/")
                and isinstance(given.get("join"), str) and len(given["join"]) == 1
                and isinstance(given.get("all"), str) and bool(given["all"])
                and isinstance(given.get("separator"), str) and len(given["separator"]) == 1
                and isinstance(given.get("sanTypes"), list) and bool(given["sanTypes"]) and all(
                    isinstance(typed, dict) and isinstance(typed.get("code"), str)
                    and isinstance(typed.get("generalName"), int) and isinstance(typed.get("parsed"), bool)
                    for typed in given["sanTypes"])
                and isinstance(given.get("unmatchedIgnored"), bool))

    def trusted(given, fields, join) -> bool:
        keys = given.get("keys") if isinstance(given, dict) else None
        return (isinstance(keys, dict) and set(keys) == {"subject", "subjectType", "issuer", "provider"}
                and all(isinstance(key, str) and ":" in key for key in keys.values())
                and isinstance(given.get("issuerDigest"), str) and bool(given["issuerDigest"])
                and isinstance(given.get("sources"), list) and bool(given["sources"])
                and all(isinstance(source, str) and source.split(join, 1)[0] in fields for source in given["sources"])
                and given.get("defaultSource") in given["sources"]
                and isinstance(given.get("maxLength"), int) and given["maxLength"] > 0
                and isinstance(given.get("pattern"), str) and bool(given["pattern"]))

    def assumed(given) -> bool:
        return (isinstance(given, dict) and isinstance(given.get("action"), str) and ACTION_RE.match(given["action"])
                and isinstance(given.get("members"), dict) and bool(given["members"])
                and all(isinstance(member, str) and isinstance(passed, str) and passed
                        for member, passed in given["members"].items()))

    return (isinstance(section, dict) and list(section) == sorted(section) and all(
        isinstance(principal, str) and isinstance(session, dict) and set(session) == set(ROLE_SESSION_FIELDS)
        and assumed(session["assume"]) and session["assume"]["action"] in session["trustActions"]
        and actions(session["trustActions"]) and identity(session["sourceIdentity"])
        and mappings(session["attributeMappings"]) and isinstance(session["fields"], dict)
        and {mapping["certificateField"] for mapping in session["attributeMappings"]} <= set(session["fields"])
        and tags(session["principalTags"]) and trusted(session["trustedIdentity"], session["fields"],
                                                         session["principalTags"]["join"])
        for principal, session in section.items()))


def load_web_identity_session(source: Path = WEB_IDENTITY_SESSION) -> dict:
    """The vendored claims naming, limiting and authorizing a web identity session. The file is required: without it
    a request naming no session would go unrefused, since the model no longer requires RoleSessionName."""
    return json.loads(source.read_text(encoding="utf-8"))


def web_identity_session(source: dict) -> dict:
    """The `webIdentitySession` section, from the AWS STS API reference and the IAM User Guide (`source`,
    `load_web_identity_session`): under `name`, the claim a token names its session in, the request member it wins over
    and must agree with, and the codes STS refuses a request naming no session or two with (`refused`) and a claim
    outside the member's constraints with (`invalid`); under `duration`, the claim a token limits its session with, the
    member whose duration the lower of the two is taken with, the least and most seconds the claim takes, and the code
    STS refuses a claim outside them with; under `role`, the claim listing the roles a token may assume, the member
    holding the role, the code STS refuses a role the claim does not list with, the condition key the claim sets and
    its value with the role listed (`authorized`) and without the claim (`unclaimed`), and the delimiter of the claim's
    string format."""
    name, duration, role = source["sessionName"], source["sessionDuration"], source["sessionRole"]
    return {"name": {key: name[key] for key in ("claim", "member", "refused", "invalid")},
            "duration": {key: duration[key] for key in ("claim", "member", "least", "most", "invalid")},
            "role": {key: role[key] for key in ("claim", "member", "invalid", "key", "authorized", "unclaimed",
                                                "delimiter")}}


def load_required_permissions(source: Path = REQUIRED_PERMISSIONS) -> dict | None:
    """The vendored API reference's required permissions, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def load_tagging_api_permissions(source: Path = TAGGING_API_PERMISSIONS) -> dict | None:
    """The vendored Resource Groups Tagging API reference's minimum permissions, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def load_s3_post_object_permissions(source: Path = S3_POST_OBJECT_PERMISSIONS) -> dict | None:
    """The vendored access a browser POST upload needs and the ACL permissions' actions, none when the file is
    missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def post_object(documents: list[dict], source: dict | None) -> list[str]:
    """The actions a browser POST upload is checked as, which no operation of the reference names, its credential being
    in the form body: those the S3 user guide's ACL overview maps the access the POST Object page says it needs to
    ("To add an object to a bucket, you must have WRITE access on the bucket"; WRITE on a bucket is s3:PutObject),
    spelled as the reference lists them; none where the reference gives no document of their namespace. An access
    mapped to no action, or to one the reference does not list, fails the generation."""
    if not source:
        return []
    access = source["postObject"]
    mapped = (source["aclPermissions"].get(access["permission"]) or {}).get(access["on"]) or []
    if not mapped:
        raise ValueError(f"the S3 POST Object page says a POST needs {access['permission']} on the {access['on']}, "
                         f"which the ACL overview maps to no action")
    documents_by_name = {document.get("Name"): document for document in documents}
    actions = []
    for action in mapped:
        namespace = action.split(":", 1)[0]
        if namespace not in documents_by_name:
            return []
        listed = _listed_action(documents_by_name[namespace], namespace, action, "the S3 ACL overview")
        actions.append(f"{namespace}:{listed['Name']}")
    return sorted(actions)


def post_object_fields(documents: list[dict], source: dict | None) -> str | None:
    """The operation a browser POST upload is served as, `s3:<operation>`: the one whose request headers the POST Object
    page says the form's fields are ("Parameters that are passed to PUT through HTTP headers are instead passed as form
    fields to POST", each field described by the API reference page of PutObject), so the requests S3 makes for that
    operation as its caller are made for the POST's too. None where the reference gives no S3 document; an operation
    the reference does not list for S3 fails the generation."""
    if not source:
        return None
    s3 = next((document for document in documents if document.get("Name") == "s3"), None)
    if s3 is None:
        return None
    operation = source["postObject"].get("fields")
    if operation not in {listed.get("Name") for listed in s3.get("Operations") or []}:
        raise ValueError(f"the S3 POST Object page says its form fields are the request headers of {operation}, an "
                         f"operation the Service Reference does not list for S3")
    return f"s3:{operation}"


def post_object_form_fields(source: dict | None) -> list[str] | None:
    """Every form field the POST Object page's Form Fields section says a browser POST upload can use, as the page
    writes it, so a header of the operation its fields are (`postObjectFields`) is read from the form only where a field
    of its name is one: `If-None-Match` and `x-amz-acl` are none, the page's ACL field being `acl`. None where the
    vendored file gives none."""
    fields = (source or {}).get("postObject", {}).get("formFields")
    return sorted(fields) if fields else None


def post_object_tagging_field(source: dict | None) -> str | None:
    """The form field a browser POST upload gives the object's tags in, which the POST Object page describes as a field
    of its own holding a `Tagging` document ("To add tags, use the following encoding scheme"), not as a header
    parameter of PutObject; None where the vendored file gives none."""
    tagging = (source or {}).get("postObject", {}).get("tagging")
    return tagging["field"] if tagging else None


def post_object_tagging_header(source: dict | None) -> str | None:
    """The request header of PutObject the form field of a browser POST upload's tags stands for, which the S3 user
    guide's object tagging page gives by saying PUT Object takes the tags in that header and POST Object in its body;
    None where the vendored file gives none."""
    tagging = (source or {}).get("postObject", {}).get("tagging")
    return tagging.get("header") if tagging else None


def _acl_grant_well_formed(grant, permissions: dict, groups: dict) -> bool:
    """Whether `grant` gives one grantee, a predefined group of `groups`, an owner or a named one, permissions of
    `permissions`."""
    if not isinstance(grant, dict) or len(set(grant) & {"group", "owner", "named"}) != 1 \
            or not set(grant) <= {"group", "owner", "named", "permissions"}:
        return False
    given = grant.get("permissions")
    return isinstance(given, list) and bool(given) and all(permission in permissions for permission in given) \
        and ("group" not in grant or grant["group"] in groups) \
        and ("owner" not in grant or grant["owner"] in {"", "bucket", "object"}) \
        and ("named" not in grant or isinstance(grant["named"], str) and bool(grant["named"]))


def _acl_grants_well_formed(grants) -> bool:
    """Whether `grants` is each ACL permission's actions on a bucket and on an object, a non-empty list of actions
    that create new objects only, every action one of the permissions maps to, and a non-empty list of actions the
    grant creating new objects admits only to the owners of an existing object; the default ACL's grants, each canned
    ACL's kinds and grants, what a grant to each predefined group admits, and what each Object Ownership setting does
    to ACLs."""
    if not isinstance(grants, dict) or set(grants) != {
            "permissions", "newObjectsOnly", "ownersOnly", "defaultAcl", "canned", "groups", "objectOwnership"}:
        return False
    if not _object_ownership_well_formed(grants["objectOwnership"], grants.get("canned") or {}):
        return False
    groups, permissions, canned = grants["groups"], grants["permissions"], grants["canned"]
    if not isinstance(groups, dict) or not isinstance(permissions, dict) or not all(
            isinstance(said, dict) and set(said) <= {"unsigned"} and isinstance(said.get("unsigned", False), bool)
            for said in groups.values()):
        return False
    if not isinstance(grants["defaultAcl"], list) or not grants["defaultAcl"] or not all(
            _acl_grant_well_formed(grant, permissions, groups) for grant in grants["defaultAcl"]) \
            or not isinstance(canned, dict) or not canned:
        return False
    for acl in canned.values():
        if not isinstance(acl, dict) or not set(acl) <= {"on", "grants", "ignoredCreating"} \
                or not isinstance(acl.get("on"), list) or not acl["on"] \
                or not isinstance(acl.get("ignoredCreating", []), list) \
                or not all(kind in {"bucket", "object"} for kind in acl["on"] + acl.get("ignoredCreating", [])) \
                or not isinstance(acl.get("grants"), list) or not acl["grants"] \
                or not all(_acl_grant_well_formed(grant, permissions, groups) for grant in acl["grants"]):
            return False
    permissions, new_objects_only = grants["permissions"], grants["newObjectsOnly"]
    owners_only = grants["ownersOnly"]
    if not isinstance(permissions, dict) or not permissions or not isinstance(new_objects_only, list) \
            or not new_objects_only or not isinstance(owners_only, list) or not owners_only \
            or not all(ACTION_RE.match(str(action)) for action in owners_only):
        return False
    mapped = set()
    for permission, columns in permissions.items():
        if not re.fullmatch(r"[A-Z][A-Z_]*", str(permission)) or not isinstance(columns, dict) \
                or set(columns) != {"bucket", "object"}:
            return False
        for actions in columns.values():
            if not isinstance(actions, list) or not all(ACTION_RE.match(str(action)) for action in actions):
                return False
            mapped.update(actions)
    return all(action in mapped for action in new_objects_only)


# A sentence of the canned ACL table's "Permissions added to ACL" giving a grantee permissions: "Owner gets
# FULL_CONTROL", "The LogDelivery group gets WRITE and READ_ACP permissions on the bucket", "Both the object owner and
# the bucket owner get FULL_CONTROL over the object".
CANNED_GRANT_RE = re.compile(r"^(?P<grantee>.+?) gets? (?P<permissions>[A-Z][A-Z_]*(?:(?:,| and) [A-Z][A-Z_]*)*)"
                             r"(?![A-Za-z_])")
# A grantee the table names as a predefined group, by the last part of the URI it is represented by: "The AllUsers
# group (see Who is a grantee?)".
CANNED_GROUP_RE = re.compile(r"^The (?P<group>[A-Za-z]+) group\b")
# An owner the table names, of the resource or of the kind of resource the word before it names: "Owner", "Object
# owner", "the bucket owner".
CANNED_OWNER_RE = re.compile(r"\b(?:(?P<kind>[A-Za-z]+) )?owner\b", re.IGNORECASE)
# A sentence of a canned ACL's row saying S3 ignores it where a kind of resource is created with it.
CANNED_IGNORED_RE = re.compile(r"^If you specify this canned ACL when creating an? (?P<kind>[a-z]+), Amazon S3 "
                               r"ignores it\.$")
# What a predefined group's sentences say of the requests a grant to it admits: "However, all requests must be signed
# (authenticated)", "The requests can be signed (authenticated) or unsigned (anonymous)".
GROUP_SIGNED_RE = re.compile(r"\brequests (?P<modal>must|can) be signed \(authenticated\)"
                             r"(?P<unsigned> or unsigned \(anonymous\))?")


def acl_groups(source: dict) -> dict[str, dict]:
    """By the URI of each predefined group of the S3 user guide's ACL overview, whether a grant to the group admits an
    unsigned request (`unsigned`), as the sentences describing it say: the Authenticated Users group's "However, all
    requests must be signed (authenticated)", the All Users group's "The requests can be signed (authenticated) or
    unsigned (anonymous)"; nothing for a group they say neither of (the Log Delivery group). A group they say it of
    twice fails the generation, and so do groups of which none is said to admit unsigned requests, or none to need
    them signed: a reworded sentence would otherwise read as saying nothing of its group."""
    found = {}
    for group in source["groups"]:
        said = [match for sentence in group["sentences"] if (match := GROUP_SIGNED_RE.search(sentence))]
        if len(said) > 1:
            raise ValueError(f"the S3 ACL overview says {len(said)} times what requests a grant to the "
                             f"{group['group']} admits, not once")
        found[group["uri"]] = ({"unsigned": said[0].group("modal") == "can" and bool(said[0].group("unsigned"))}
                               if said else {})
    for unsigned in (True, False):
        if not any(said.get("unsigned") is unsigned for said in found.values()):
            raise ValueError(f"the S3 ACL overview says of no predefined group that a grant to it admits "
                             f"{'unsigned' if unsigned else 'only signed'} requests: its wording changed")
    return dict(sorted(found.items()))


def canned_acls(source: dict, permissions: set[str], kinds: list[str], groups: dict[str, dict]) -> dict[str, dict]:
    """Each canned ACL of the S3 user guide's ACL overview: the kinds of resource its row says it applies to (`on`, of
    those the mapping table has a column for), the grants of its "Permissions added to ACL" (`grants`), each to a
    predefined group, by the URI whose last part the row names the group by (`group`), to an owner (`owner`: of the
    kind of resource the row names before "owner", or of the resource itself, ""), or to a grantee the row names and
    the page gives no ID for (`named`: "Amazon EC2"), with the permissions of the mapping table it gets; and the kinds
    of resource whose creation it says S3 ignores it for (`ignoredCreating`). The page says "When Amazon S3 receives a
    request with a canned ACL in the request, it adds the predefined grants to the ACL of the resource", the default
    ACL (`defaultAcl`). A permission the mapping table does not map, a group no URI is represented by, a sentence
    naming a permission it maps that reads as no grant, and a row applying to no kind or adding no grant fail the
    generation."""
    found = {}
    for row in source["rows"]:
        on = [kind for kind in kinds if re.search(rf"\b{kind}\b", row["appliesTo"], re.IGNORECASE)]
        grants, ignored = [], []
        for sentence in row["permissions"]:
            ignoring = CANNED_IGNORED_RE.match(sentence)
            if ignoring is not None and ignoring.group("kind") in kinds:
                ignored.append(ignoring.group("kind"))
                continue
            granted = CANNED_GRANT_RE.match(sentence)
            if granted is None:
                named = sorted(set(re.findall(r"[A-Z][A-Z_]*", sentence)) & permissions)
                if named:
                    raise ValueError(f"the S3 ACL overview's {row['acl']} canned ACL names {named} in "
                                     f"{sentence!r}, which reads as no grant: its wording changed")
                continue
            given = re.findall(r"[A-Z][A-Z_]*", granted.group("permissions"))
            if any(permission not in permissions for permission in given):
                raise ValueError(f"the S3 ACL overview's {row['acl']} canned ACL grants {given}, which its mapping "
                                 f"table does not map to access policy permissions")
            grantee = granted.group("grantee")
            group = CANNED_GROUP_RE.match(grantee)
            owners = [match.group("kind") or "" for match in CANNED_OWNER_RE.finditer(grantee)]
            if group is not None:
                uris = [uri for uri in groups if uri.rsplit("/", 1)[-1] == group.group("group")]
                if len(uris) != 1:
                    raise ValueError(f"the S3 ACL overview's {row['acl']} canned ACL grants the "
                                     f"{group.group('group')} group, which {len(uris)} predefined groups' URIs name")
                grants.append({"group": uris[0], "permissions": given})
            elif owners:
                grants += [{"owner": kind.lower() if kind.lower() in kinds else "", "permissions": given}
                           for kind in owners]
            else:
                grants.append({"named": grantee, "permissions": given})
        if not on or not grants:
            raise ValueError(f"the S3 ACL overview's {row['acl']} canned ACL applies to {on} and adds {grants}, not a "
                             f"grant to a kind of resource")
        found[row["acl"]] = {"on": on, "grants": grants, **({"ignoredCreating": ignored} if ignored else {})}
    return found


# The name a setting of the S3 user guide's Object Ownership page goes by, before what it adds in parentheses: "Bucket
# owner enforced (default)".
OWNERSHIP_SETTING_RE = re.compile(r"^(?P<name>[A-Za-z ]+?)(?: \([^)]*\))?$")
# The title of the Object Ownership page's list a setting is in, saying whether the setting disables ACLs.
OWNERSHIP_ACLS_RE = re.compile(r"^ACLs (?P<state>disabled|enabled)$")
# A setting's sentence saying the bucket owner owns the new objects other accounts write with a canned ACL.
OWNERSHIP_TAKEN_RE = re.compile(r"^The bucket owner owns and has full control over new objects that other accounts "
                                r"write to the bucket with the (?P<acl>[a-z-]+) canned ACL\.$")
# The canned ACL the Object Ownership page says a bucket whose ACLs are disabled still accepts.
ACLS_DISABLED_ACCEPTS_RE = re.compile(r"\bthe (?P<acl>[a-z-]+) canned ACL or equivalent forms of this ACL\b")


def s3_enums(data: Path | None = None) -> list[list[str]]:
    """The values of each enum of botocore's S3 model, from the botocore `regen_rest_routes` reads unless `data` names
    one."""
    model = load_model(latest_model_dir(data or resolve_botocore_data(None)[0], "s3"))
    return [list(shape["enum"]) for shape in model.get("shapes", {}).values() if shape.get("enum")]


def object_ownership(source: dict, canned: dict, enums: list[list[str]]) -> dict[str, dict]:
    """By the value botocore's S3 model spells each Object Ownership setting with (the one enum of the model whose
    values are the settings the S3 user guide's Object Ownership page lists, each written without its spaces), whether
    the setting disables ACLs (`aclsDisabled`, the page listing it under "ACLs disabled"), the canned ACL a request may
    still carry where it does (`accepts`, "your bucket accepts only PUT requests that do not specify an ACL or PUT
    requests with bucket owner full control ACLs, for example, the bucket-owner-full-control canned ACL or equivalent
    forms of this ACL expressed in XML"), and the canned ACL whose new objects other accounts write the bucket owner
    owns (`ownedByBucketOwnerWith`, "The bucket owner owns and has full control over new objects that other accounts
    write to the bucket with the bucket-owner-full-control canned ACL"). A setting or list title read otherwise, no
    enum or two spelling the settings, no setting disabling ACLs and a canned ACL the overview does not give fail the
    generation."""
    settings = {}
    for setting in source["settings"]:
        named = OWNERSHIP_SETTING_RE.match(setting["setting"])
        acls = OWNERSHIP_ACLS_RE.match(setting["acls"])
        if named is None or acls is None:
            raise ValueError(f"the S3 Object Ownership page lists {setting['setting']!r} under {setting['acls']!r}, "
                             f"not a setting under whether it disables ACLs")
        settings[named.group("name").replace(" ", "").lower()] = (acls.group("state") == "disabled",
                                                                   setting["sentences"])
    spelled = [enum for enum in enums if sorted(value.lower() for value in enum) == sorted(settings)]
    if len(spelled) != 1:
        raise ValueError(f"botocore's S3 model has {len(spelled)} enums spelling the Object Ownership settings "
                         f"{sorted(settings)}, not one")
    accepted = ACLS_DISABLED_ACCEPTS_RE.search(source["aclsDisabled"])
    if accepted is None or accepted.group("acl") not in canned:
        raise ValueError(f"the S3 Object Ownership page says a bucket whose ACLs are disabled accepts "
                         f"{source['aclsDisabled']!r}, naming no canned ACL the ACL overview gives")
    found = {}
    for value in sorted(spelled[0]):
        disabled, said = settings[value.lower()]
        taken = [match.group("acl") for sentence in said if (match := OWNERSHIP_TAKEN_RE.match(sentence))]
        if len(taken) > 1 or any(acl not in canned for acl in taken):
            raise ValueError(f"the S3 Object Ownership page's {value} setting gives the bucket owner the objects of "
                             f"{taken}, not one canned ACL the ACL overview gives")
        found[value] = {"aclsDisabled": disabled, **({"accepts": accepted.group("acl")} if disabled else {}),
                        **({"ownedByBucketOwnerWith": taken[0]} if taken else {})}
    if not any(setting["aclsDisabled"] for setting in found.values()):
        raise ValueError("the S3 Object Ownership page lists no setting disabling ACLs, for which it says what a "
                         "bucket accepts")
    return found


def _object_ownership_well_formed(ownership, canned: dict) -> bool:
    """Whether `ownership` gives each setting whether it disables ACLs, the canned ACL accepted where it does and no
    other, and at most a canned ACL whose new objects the bucket owner owns, each one the overview gives, one setting
    at least disabling ACLs."""
    return isinstance(ownership, dict) and any(
        isinstance(setting, dict) and setting.get("aclsDisabled") is True for setting in ownership.values()) and all(
        isinstance(setting, dict) and set(setting) <= {"aclsDisabled", "accepts", "ownedByBucketOwnerWith"}
        and isinstance(setting.get("aclsDisabled"), bool) and ("accepts" in setting) == setting["aclsDisabled"]
        and all(setting[key] in canned for key in ("accepts", "ownedByBucketOwnerWith") if key in setting)
        for setting in ownership.values())


def acl_grants(documents: list[dict], source: dict | None, enums: list[list[str]] | None = None) -> dict:
    """What an ACL grant admits its grantee to, from the S3 user guide's ACL overview: the actions each ACL permission
    maps to when granted on a bucket and on an object (`permissions`), spelled as the reference lists them, and those
    the grantee may take only to create new objects (`newObjectsOnly`), the actions of the grant the overview says
    "Allows grantee to create new objects in the bucket. For the bucket and object owners of existing objects, also
    allows deletions and overwrites of those objects" (WRITE on a bucket), and those the grant admits only to the
    owners of an existing object (`ownersOnly`): the actions of its deletions, which the DeleteObject page says every
    deletion of an object needs ("you must always have the s3:DeleteObject permission"), its overwrites being the
    creating actions again. The overview also gives the ACL S3 creates with a resource, "a default ACL that grants the
    resource owner full control over the resource", as the permissions its sample grants the owner (`defaultAcl`),
    each canned ACL's grants (`canned`, `canned_acls`) and what a grant to each predefined group admits (`groups`,
    `acl_groups`); and, where the source gives the Object Ownership page, what each Object Ownership setting does to
    ACLs (`objectOwnership`, `object_ownership`, the settings spelled by botocore's S3 enums, `s3_enums` unless
    `enums` gives them). Empty where the reference gives no document of their namespace; an action the reference does
    not list fails the generation, and so does a create-only grant mapped to no action or given no deletion."""
    if not source:
        return {}
    documents_by_name = {document.get("Name"): document for document in documents}
    permissions: dict[str, dict[str, list[str]]] = {}
    for permission, columns in sorted(source["aclPermissions"].items()):
        permissions[permission] = {}
        for on in ("bucket", "object"):
            actions = []
            for action in columns.get(on) or []:
                namespace = action.split(":", 1)[0]
                if namespace not in documents_by_name:
                    return {}
                listed = _listed_action(documents_by_name[namespace], namespace, action, "the S3 ACL overview")
                actions.append(f"{namespace}:{listed['Name']}")
            permissions[permission][on] = sorted(actions)
    grant = source["newObjectsOnly"]
    new_objects_only = (permissions.get(grant["permission"]) or {}).get(grant["on"]) or []
    if not new_objects_only:
        raise ValueError(f"the S3 ACL overview says a {grant['permission']} grant on a {grant['on']} creates new "
                         f"objects only, which its mapping table maps to no action")
    owners_only = []
    for action in (grant.get("deletions") or {}).get("actions") or []:
        namespace = action.split(":", 1)[0]
        if namespace not in documents_by_name:
            return {}
        listed = _listed_action(documents_by_name[namespace], namespace, action, "the S3 DeleteObject page")
        owners_only.append(f"{namespace}:{listed['Name']}")
    if not owners_only:
        raise ValueError(f"the S3 ACL overview says a {grant['permission']} grant on a {grant['on']} allows its owners "
                         f"deletions, for which the vendored file names no action")
    kinds = sorted({on for columns in source["aclPermissions"].values() for on in columns})
    groups = acl_groups(source["predefinedGroups"])
    canned = canned_acls(source["cannedAcls"], set(permissions), kinds, groups)
    if "objectOwnership" not in source:
        raise ValueError("the vendored S3 ACL file gives no Object Ownership settings, which S3 reads which ACLs a "
                         "bucket accepts and who owns its new objects from")
    ownership = object_ownership(source["objectOwnership"], canned, s3_enums() if enums is None else enums)
    return {"permissions": permissions, "newObjectsOnly": new_objects_only, "ownersOnly": sorted(owners_only),
            "defaultAcl": [{"owner": "", "permissions": source["defaultAcl"]["owner"]}],
            "canned": canned, "groups": groups, "objectOwnership": ownership}


def load_service_principal_grants(source: Path = SERVICE_PRINCIPAL_GRANTS) -> dict | None:
    """The vendored statements letting a service act on a resource, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def service_grants(documents: list[dict], source: dict | None) -> dict[str, dict[str, list[str]]]:
    """The actions a resource's policy must allow a service, by the service and the namespace of the resource, from the
    statements AWS's guides give for it (`source`, `load_service_principal_grants`): SES's topic policy allowing
    ses.amazonaws.com "sns:Publish", IAM's allowing iam.amazonaws.com "SNS:Publish". Each action is spelled as the
    reference lists it, a wildcard standing for every action of its namespace it matches; none for a namespace the
    reference gives no document of. An action the reference does not list fails the generation."""
    if not source:
        return {}
    documents_by_name = {document.get("Name"): document for document in documents}
    found: dict[str, dict[str, set[str]]] = {}
    for grant in source["grants"]:
        for action in grant["actions"]:
            namespace, name = action.split(":", 1)
            namespace = namespace.lower()
            document = documents_by_name.get(namespace)
            if document is None:
                continue
            matched = [entry["Name"] for entry in document.get("Actions") or []
                       if fnmatch.fnmatchcase(entry.get("Name", "").lower(), name.lower())]
            if not matched:
                raise ValueError(f"{grant['page']} allows {grant['service']} {action}, which the reference does not "
                                 f"list")
            found.setdefault(grant["service"], {}).setdefault(namespace, set()).update(
                f"{namespace}:{each}" for each in matched)
    return {service: {namespace: sorted(actions) for namespace, actions in sorted(namespaces.items())}
            for service, namespaces in sorted(found.items())}


def _granted_actions(by_name: dict[str, dict], actions: list[str], where: str) -> list[str] | None:
    """`actions` as the reference spells them, in their order, a wildcard standing for every action of its namespace
    it matches in the reference's order; none when the reference gives no document of a namespace they name. An action
    the reference does not list fails the generation, `where` naming the page that gives it."""
    spelled: list[str] = []
    for action in actions:
        namespace, name = action.split(":", 1)
        document = by_name.get(namespace.lower())
        if document is None:
            return None
        matched = [entry["Name"] for entry in document.get("Actions") or []
                   if fnmatch.fnmatchcase(entry.get("Name", "").lower(), name.lower())]
        if not matched:
            raise ValueError(f"{where} allows {action}, which the reference does not list")
        spelled.extend(f"{namespace.lower()}:{each}" for each in matched
                       if f"{namespace.lower()}:{each}" not in spelled)
    return spelled


def _every_statement_allows(statements: list[list[str]]) -> list[str]:
    """The actions every one of `statements` allows, in the order of the first: a guide giving several statements a
    resource's policy may hold for the same call publishes each as enough, so the call needs no more than what they all
    allow."""
    return [action for action in statements[0] if all(action in statement for statement in statements[1:])]


def _grants_by_namespace(by_name: dict[str, dict], grants: list[dict]) -> dict[str, list[list[str]]]:
    """The actions of each statement of `grants`, spelled as the reference lists them, by the namespace they name."""
    found: dict[str, list[list[str]]] = {}
    for grant in grants:
        spelled = _granted_actions(by_name, grant["actions"], grant["page"])
        for namespace in dict.fromkeys(action.split(":", 1)[0] for action in spelled or []):
            found.setdefault(namespace, []).append([action for action in spelled
                                                    if action.startswith(namespace + ":")])
    return found


def service_shape_grants(documents: list[dict], source: dict | None,
                         models: dict[str, dict] | None = None) -> dict[str, dict[str, dict[str, list[str]]]]:
    """The actions a resource's policy must allow a service for what one of its own requests' structures names, by the
    service, the botocore shape and the namespace of the resource: what every statement allowing the service on a page
    the shape's documentation links allows in that namespace (`_every_statement_allows`). botocore's S3Action, a
    receipt rule's write to an S3 bucket, links "Giving permissions to Amazon SES for email receiving", whose bucket
    statement allows ses.amazonaws.com s3:PutObject and whose key statements allow it kms:GenerateDataKey* (with
    kms:Decrypt for a bucket encrypting at rest) and kms:GenerateDataKey and kms:Decrypt: S3Action needs s3:PutObject
    and kms:GenerateDataKey. The shapes read are those of the clients the reference lists the service's operations for
    (`models` gives each client's botocore model, read from botocore unless given); a page is matched by its address,
    an anchor aside."""
    if not source:
        return {}
    by_name = {document.get("Name"): document for document in documents}
    by_page: dict[str, dict[str, list[dict]]] = {}
    for grant in source["grants"]:
        by_page.setdefault(grant["service"], {}).setdefault(grant["page"], []).append(grant)
    found: dict[str, dict[str, dict[str, list[str]]]] = {}
    for service, pages in sorted(by_page.items()):
        document = by_name.get(service)
        if document is None:
            continue
        clients = sorted({client for operation in document.get("Operations") or []
                          for client in _sdk_clients(service, operation)})
        if models is None:
            data, _ = resolve_botocore_data(None)
            client_models = {client: load_model(latest_model_dir(data, client)) for client in clients
                             if (data / client).is_dir() and latest_version(data / client) is not None}
        else:
            client_models = {client: models[client] for client in clients if client in models}
        for client in clients:
            for shape, definition in sorted((client_models.get(client) or {}).get("shapes", {}).items()):
                linked = {link.split("#", 1)[0] for link in re.findall(r'href="([^"]+)"',
                                                                         definition.get("documentation") or "")}
                grants = [grant for page in sorted(linked & set(pages)) for grant in pages[page]]
                for namespace, statements in sorted(_grants_by_namespace(by_name, grants).items()):
                    needed = found.setdefault(service, {}).setdefault(shape, {})
                    needed[namespace] = _every_statement_allows(
                        ([needed[namespace]] if namespace in needed else []) + statements)
    # Statements that allow nothing in common give the shape no need in that namespace.
    kept = {service: {shape: {namespace: actions for namespace, actions in namespaces.items() if actions}
                      for shape, namespaces in shapes.items() if any(namespaces.values())}
            for service, shapes in found.items()}
    return {service: shapes for service, shapes in kept.items() if shapes}


def _guide(page: str) -> str:
    """The guide a page belongs to, as its address names it: the directory holding the page."""
    return page.rsplit("/", 1)[0] + "/"


def service_operation_grants(documents: list[dict], source: dict | None) -> dict[str, dict[str, dict[str, dict]]]:
    """What a resource's policy must allow a service for one of the service's operations, by the service, the
    operation and the namespace of the resource, from the statements a guide's procedure ending in the operation gives
    (`operationGrants`): the actions every statement of the namespace allows (`_every_statement_allows`); the
    condition keys the statements require under StringEquals, whose value the service sends (`context`: `account`, the
    account the operation runs in, for a value the guide spells in the account field of an ARN, `accountFields`, as
    the SES developer guide spells AWSACCOUNTID in "arn:aws:kms:REGION:AWSACCOUNTID:alias/aws/ses"). SES's import
    steps let ses.amazonaws.com s3:GetObject the object under aws:Referer AWSACCOUNTID, and kms:Decrypt the key: an
    import job reads its object as SES, sending its account as aws:Referer. A statement conditioned otherwise, or
    statements of a namespace conditioned differently, fail the generation; an operation the reference does not list
    for the service does too, and a vendored file without the grants or the account fields. None without the file."""
    if not source:
        return {}
    grants = source["operationGrants"]
    accounts: dict[str, set[str]] = {}
    for field in source["accountFields"]:
        accounts.setdefault(_guide(field["page"]), set()).add(field["value"])
    by_name = {document.get("Name"): document for document in documents}
    found: dict[str, dict[str, dict[str, dict]]] = {}
    for service, operation in dict.fromkeys((grant["service"], grant["operation"]) for grant in grants):
        document = by_name.get(service)
        if document is None:
            continue
        if not any(listed.get("Name") == operation for listed in document.get("Operations") or []):
            raise ValueError(f"the guide prepares {service}:{operation}, which the reference does not list")
        mine = [grant for grant in grants if (grant["service"], grant["operation"]) == (service, operation)]
        statements: dict[str, list[list[str]]] = {}
        contexts: dict[str, list[dict[str, str]]] = {}
        for grant in mine:
            context = {}
            for operator, keys in grant["conditions"].items():
                for key, value in keys.items():
                    if operator != "StringEquals" or not isinstance(value, str) \
                            or value not in accounts.get(_guide(grant["page"]), set()):
                        raise ValueError(f"{grant['page']} gives {service}:{operation} a statement conditioned on "
                                         f"{operator} {key} {value!r}, which its guide spells in the account field "
                                         f"of no ARN: no account the service sends")
                    context[key] = "account"
            for namespace, spelled in _grants_by_namespace(by_name, [grant]).items():
                statements.setdefault(namespace, []).extend(spelled)
                contexts.setdefault(namespace, []).extend(context for _ in spelled)
        for namespace in sorted(statements):
            if any(context != contexts[namespace][0] for context in contexts[namespace]):
                raise ValueError(f"the guide gives {service}:{operation} statements in {namespace} conditioned "
                                 f"differently: {contexts[namespace]}")
            needed = {"actions": _every_statement_allows(statements[namespace])}
            if contexts[namespace][0]:
                needed["context"] = dict(sorted(contexts[namespace][0].items()))
            if needed["actions"]:
                found.setdefault(service, {}).setdefault(operation, {})[namespace] = needed
    return {service: dict(sorted(operations.items())) for service, operations in sorted(found.items())}


def topic_key_grants(documents: list[dict], source: dict | None) -> dict[str, list[str]]:
    """The actions the key encrypting an SNS topic must allow a service publishing to it, by the service: what the SNS
    developer guide's statement for AWS services publishing to an encrypted topic allows, and what the statements of
    the page its table links for the service ("for exact details in each case") allow the service in the namespace of
    that statement's actions as well (`_every_statement_allows`), in the order of the service's own. SES's page allows kms:GenerateDataKey and
    kms:Decrypt, SNS's kms:GenerateDataKey* and kms:Decrypt: SES needs kms:GenerateDataKey and kms:Decrypt, the
    actions SES names when it refuses a topic whose key does not allow them."""
    topic_keys = (source or {}).get("topicKeys")
    if not topic_keys:
        return {}
    by_name = {document.get("Name"): document for document in documents}
    generic = _granted_actions(by_name, topic_keys["actions"], topic_keys["page"])
    if generic is None:
        return {}
    namespaces = sorted({action.split(":", 1)[0] for action in generic})
    found: dict[str, list[str]] = {}
    for listed in topic_keys["sources"]:
        for service in listed["principals"]:
            own = [grant for grant in source["grants"] if grant["service"] == service
                   and grant["page"] == listed["page"]]
            by_namespace = _grants_by_namespace(by_name, own)
            statements = [actions for namespace in namespaces for actions in by_namespace.get(namespace, [])]
            needed = _every_statement_allows(statements + [generic])
            if needed:
                found[service] = needed
    return dict(sorted(found.items()))


def regional_service_principals(source: dict | None, partitions: dict) -> dict[str, dict[str, str]]:
    """The principal a service calls a resource in another Region as from an opt-in Region, by the service and the
    Region, from the tables of Regional service principals its guide gives (`source`'s `regionalPrincipals`,
    `load_service_principal_grants`), as AMP's alert manager page does for its SNS topic ("You can use aps.amazonaws.com
    to configure an Amazon SNS topic in the same AWS Region as your ... workspace. To use an SNS topic from a non-opt-in
    Region (such as us-east-1) with an opt-in Region (such as af-south-1), you need to use the Regional service
    principal format"): af-south-1.aps.amazonaws.com for aps in af-south-1. The service is the principal's name before
    its partition's DNS suffix with the Region's label taken out. None without the vendored file; a file giving no
    rows, a Region partitions.json does not hold as an opt-in Region, a principal not ending in its partition's suffix,
    or two principals for one service and Region fail the generation."""
    if source is None:
        return {}
    if not source.get("regionalPrincipals"):
        raise ValueError(f"{SERVICE_PRINCIPAL_GRANTS.name} gives no regionalPrincipals: re-run "
                         f"tools/aws/fetch_service_principal_grants.py")
    regions = {region["id"]: (region, partition["dnsSuffix"]) for partition in partitions["partitions"]
               for region in partition["regions"]}
    found: dict[str, dict[str, str]] = {}
    for row in source["regionalPrincipals"]:
        region, principal = row["region"], row["principal"]
        if region not in regions or not regions[region][0].get("optIn"):
            raise ValueError(f"{row['page']} gives a Regional service principal for {region!r}, which partitions.json "
                             f"does not hold as an opt-in Region")
        suffix = "." + regions[region][1]
        labels = principal[:-len(suffix)].split(".") if principal.endswith(suffix) else []
        if region not in labels:
            raise ValueError(f"{row['page']} gives {principal!r} for {region!r}, which is no principal of that Region "
                             f"ending in {suffix!r}")
        labels.remove(region)
        service = ".".join(labels)
        if not SERVICE_PRINCIPAL_RE.match(service) or found.get(service, {}).get(region, principal) != principal:
            raise ValueError(f"{row['page']} gives {service!r} in {region!r} the principal {principal!r}, which is no "
                             f"service's or another than the one it gives elsewhere")
        found.setdefault(service, {})[region] = principal
    return {service: dict(sorted(by_region.items())) for service, by_region in sorted(found.items())}


def opt_in_service_principals(source: dict | None, partitions: dict) -> dict[str, dict[str, dict[str, str]]]:
    """The principal a service acts on another's resource as from an opt-in Region, by the service, the namespace of the
    resource and the Region, where its guide gives the principal's form (`source`'s `optInPrincipalFormats`,
    `load_service_principal_grants`): the Amazon Redshift management guide says of audit logging to a bucket that opt-in
    Regions "require a Region-specific service principal name ... in the format redshift.region.amazonaws.com", so
    redshift.af-south-1.amazonaws.com for a cluster in af-south-1, in whatever Region the bucket is. The service is the
    form without its Region's label, the namespaces those the form's page grants the service actions of, and the Regions
    every opt-in Region of the partitions whose DNS suffix the form ends in. None without the vendored file; a file
    giving no form, a form no grant of its page is for, or one no opt-in Region fits, fails the generation."""
    if source is None:
        return {}
    if not source.get("optInPrincipalFormats"):
        raise ValueError(f"{SERVICE_PRINCIPAL_GRANTS.name} gives no optInPrincipalFormats: re-run "
                         f"tools/aws/fetch_service_principal_grants.py")
    found: dict[str, dict[str, dict[str, str]]] = {}
    for form in source["optInPrincipalFormats"]:
        fits = False
        for partition in partitions["partitions"]:
            suffix = "." + partition["dnsSuffix"]
            if not form["format"].endswith(suffix):
                continue
            labels = form["format"][:-len(suffix)].split(".")
            service = ".".join(label for label in labels if label != "region")
            namespaces = {action.split(":", 1)[0].lower() for grant in source.get("grants") or []
                          if grant["page"] == form["page"] and grant["service"] == service
                          for action in grant["actions"]}
            regions = {region["id"]: ".".join(region["id"] if label == "region" else label for label in labels) + suffix
                       for region in partition["regions"] if region.get("optIn")}
            fits = fits or bool(namespaces and regions)
            for namespace in namespaces if regions else ():
                found.setdefault(service, {}).setdefault(namespace, {}).update(regions)
        if not fits:
            raise ValueError(f"{form['page']} gives {form['format']!r} as an opt-in Region's service principal, which "
                             f"no grant of the page is for or no opt-in Region of partitions.json fits")
    return {service: {namespace: dict(sorted(by_region.items())) for namespace, by_region in sorted(namespaces.items())}
            for service, namespaces in sorted(found.items())}


def _source_type(by_name: dict[str, dict], arns: list[str]) -> tuple[str, list[str]] | None:
    """The one resource type of the reference whose ARN formats describe every one of `arns`, with those formats;
    none when they name no namespace the reference has, or fit several types or none. Of several, a type within all the
    others is the one: a variable spans slashes, so an Amplify environment's "app/my-app/environment/*" also fits
    "app/${AppName}", which every environment's format fits too."""
    fits = []
    for arn in arns:
        document = by_name.get(arn.split(":")[2]) if arn.count(":") >= 5 else None
        fits.append({(document["Name"], each.get("Name")) for each in (document or {}).get("Resources") or []
                     if any(_fits(arn, arn_format) for arn_format in each.get("ARNFormats") or [])})
    fitting = set.intersection(*fits) if fits else set()
    if len(fitting) > 1:
        formats = {(name, each.get("Name")): each.get("ARNFormats") or [] for name, _ in fitting
                   for each in by_name[name].get("Resources") or []}
        fitting = {inner for inner in fitting
                   if all(any(_fits(narrow, wide) for wide in formats[outer])
                          for outer in fitting - {inner} for narrow in formats[inner])}
    if len(fitting) != 1:
        return None
    namespace, kind = fitting.pop()
    return kind, next(each.get("ARNFormats") for each in by_name[namespace].get("Resources") or []
                      if each.get("Name") == kind)


def service_role_grants(documents: list[dict], source: dict | None) -> dict[str, dict[str, dict]]:
    """The actions a role a service assumes needs on a resource, by the service, by what the service assumes the
    role for and by the namespace of the resource, each with the resource type of the reference and its ARN formats:
    what every statement of the roles' policies the service's guide gives (`rolePolicies`) allows on resources of that
    type (`_every_statement_allows`). What the service assumes a role for is the type of the `aws:SourceArn` the
    role's trust names, which a guide gives each role it documents: the SES developer guide's Amazon Data Firehose
    destination role, trusted for a configuration set, may firehose:PutRecordBatch on its delivery stream; its receipt
    rule S3 action role is trusted for a receipt rule, Mail Manager's rule action roles for a Mail Manager rule set.
    A role whose trust names no source, or one of several types or none, gives none. A statement's type is the one,
    among those the reference gives its actions, every resource it names fits; one naming none, or fitting several or
    none, gives none."""
    if not source:
        return {}
    by_name = {document.get("Name"): document for document in documents}
    typed: dict[str, dict[str, dict[str, dict[str, list[list[str]]]]]] = {}
    sources: dict[str, list[str]] = {}
    for policy in source.get("rolePolicies") or []:
        found = _source_type(by_name, policy.get("sources") or [])
        if found is None:
            continue
        sources[found[0]] = found[1]
        for namespace, statements in _grants_by_namespace(by_name, [policy]).items():
            resources = by_name[namespace].get("Resources") or []
            for actions in statements:
                given = {resource.get("Name") for action in actions
                         for resource in (_action_and_types(by_name, action)[0] or {}).get("Resources") or []}
                fits = [{each.get("Name") for each in resources if each.get("Name") in given
                         and any(_fits(arn, arn_format) for arn_format in each.get("ARNFormats") or [])}
                        for arn in policy["resources"]]
                fitting = set.intersection(*fits) if fits else set()
                if len(fitting) == 1:
                    typed.setdefault(policy["service"], {}).setdefault(found[0], {}).setdefault(
                        namespace, {}).setdefault(fitting.pop(), []).append(actions)
    found_grants: dict[str, dict[str, dict]] = {}
    for service, by_source in sorted(typed.items()):
        for source_type, namespaces in sorted(by_source.items()):
            # Statements that allow nothing in common give the role no need on that type.
            grants = {namespace: kinds for namespace, kinds in (
                (namespace, [{"type": kind, "arnFormats": next(each.get("ARNFormats") for each in
                                                               by_name[namespace].get("Resources") or []
                                                               if each.get("Name") == kind),
                              "actions": _every_statement_allows(statements)}
                             for kind, statements in sorted(kinds.items()) if _every_statement_allows(statements)])
                for namespace, kinds in sorted(namespaces.items())) if kinds}
            if grants:
                found_grants.setdefault(service, {})[source_type] = {"arnFormats": sources[source_type],
                                                                     "grants": grants}
    return found_grants


def guide_role_grants(documents: list[dict], source: dict | None) -> dict[str, list[dict]]:
    """What a role a service uses needs, by the service and the page of its guide giving the role's policy (`source`'s
    `guideRolePolicies`): the role the Amazon Redshift database developer guide has read a Kinesis stream may
    kinesis:GetRecords on the stream and kinesis:ListStreams on no resource. Each page is its own entry, a role being
    for what its page describes. An action is given on the one type, among those the reference gives it, whose ARN
    formats a resource of its statement may name (`_may_fit`), with those formats (`grants`), and one the reference gives no type
    on none (`anywhere`); on a resource of several of its types, or on `*`, a typed action says no type and gives none,
    as a wildcard gives none, allowing more than it says the role needs ("glue:*").
    Statements on a type each stand for the same need, so what they all allow is given (`_every_statement_allows`):
    the page has a policy for a stream with a key and one for a stream without. Where the page gives the role's trust
    too, the services it lets assume the role are given (`trusts`): network-connectors.amplifygen3 for the role of an
    Amplify network connector. An action the reference does not list fails the generation, as does a vendored file
    without the policies."""
    if source is None:
        return {}
    if not source.get("guideRolePolicies"):
        raise ValueError(f"{SERVICE_PRINCIPAL_GRANTS.name} gives no guideRolePolicies: re-run "
                         f"tools/aws/fetch_service_principal_grants.py")
    by_name = {document.get("Name"): document for document in documents}
    typed: dict[tuple[str, str], dict[str, dict[str, list[list[str]]]]] = {}
    untyped: dict[tuple[str, str], dict[str, list[list[str]]]] = {}
    for policy in source["guideRolePolicies"]:
        role = (policy["service"], policy["page"])
        named = dict(policy, actions=[action for action in policy["actions"] if not re.search(r"[*?]", action)])
        for namespace, statements in _grants_by_namespace(by_name, [named]).items():
            formats = {each.get("Name"): each.get("ARNFormats") or []
                       for each in by_name[namespace].get("Resources") or []}
            on: dict[str, list[str]] = {}
            anywhere = []
            for action in statements[0]:
                types = _action_and_types(by_name, action)[1]
                if not types:
                    anywhere.append(action)
                for arn in policy["resources"]:
                    fitting = [kind for kind in types if arn != "*"
                               and any(_may_fit(arn, arn_format) for arn_format in formats.get(kind, []))]
                    if len(fitting) == 1 and action not in on.setdefault(fitting[0], []):
                        on[fitting[0]].append(action)
            for kind, actions in on.items():
                typed.setdefault(role, {}).setdefault(namespace, {}).setdefault(kind, []).append(actions)
            if anywhere:
                untyped.setdefault(role, {}).setdefault(namespace, []).append(anywhere)
    found: dict[str, list[dict]] = {}
    for service, page in sorted(typed.keys() | untyped.keys()):
        grants = {namespace: needs for namespace, needs in (
            (namespace, [{"type": kind,
                          "arnFormats": next(each["ARNFormats"] for each in by_name[namespace]["Resources"]
                                             if each.get("Name") == kind),
                          "actions": _every_statement_allows(statements)}
                         for kind, statements in sorted(kinds.items()) if _every_statement_allows(statements)])
            for namespace, kinds in sorted(typed.get((service, page), {}).items())) if needs}
        anywhere = {namespace: _every_statement_allows(statements)
                    for namespace, statements in sorted(untyped.get((service, page), {}).items())
                    if _every_statement_allows(statements)}
        trusts = sorted({grant["service"] for grant in source.get("grants") or [] if grant["page"] == page
                         and any(action.lower() == "sts:assumerole" for action in grant["actions"])})
        if grants:
            found.setdefault(service, []).append({"page": page, "grants": grants,
                                                  **({"anywhere": anywhere} if anywhere else {}),
                                                  **({"trusts": trusts} if trusts else {})})
    return found


def load_response_permissions(source: Path = RESPONSE_PERMISSIONS) -> dict | None:
    """The vendored API reference's response elements returned only with a permission, none when the file is
    missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def load_s3_encryption_context(source: Path = S3_ENCRYPTION_CONTEXT) -> dict | None:
    """The vendored sentences on what S3 sends AWS KMS as an object's encryption context, none when the file is
    missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def load_stepfunctions_kms_permissions(source: Path = STEPFUNCTIONS_KMS_PERMISSIONS) -> dict:
    """The vendored tables of the AWS KMS permissions the caller of each Step Functions API, and an execution's role,
    needs. The file is required: without it a call on a resource encrypted with a customer managed key would need
    nothing beside its operation's own action."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_stepfunctions_task_permissions(source: Path = STEPFUNCTIONS_TASK_PERMISSIONS) -> dict:
    """The vendored Step Functions developer guide's tables of what a task's calls and an HTTP Task need and what a
    task's role is assumed with. The file is required: without it a task would be checked for nothing it calls."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_rds_data_secret_permissions(source: Path = RDS_DATA_SECRET_PERMISSIONS) -> dict:
    """The vendored Aurora user guide's sentences on the secret a Data API request names and its minimum policy. The
    file is required: without it a request would be served a secret its caller may not read."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_vended_log_delivery_permissions(source: Path = VENDED_LOG_DELIVERY_PERMISSIONS) -> dict:
    """The vendored guides' sentences on the action of the service whose resource sends a delivery source's logs. The
    file is required: without it a delivery source would be created from a resource its caller may not send logs
    from."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_wafv2_association_permissions(source: Path = WAFV2_ASSOCIATION_PERMISSIONS) -> dict:
    """The vendored guides' statements on what associating a web ACL with a resource of each type needs. The file is
    required: without it a caller could put a web ACL on a resource it may not change."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_amplifygen3_integration_permissions(source: Path = AMPLIFYGEN3_INTEGRATION_PERMISSIONS) -> dict:
    """The vendored AWS Amplify user guide's sentences on what each first-party integration lets an app do. The file is
    required: without it an app in the scoped permission mode would reach none of its integrations."""
    return json.loads(source.read_text(encoding="utf-8"))


def integration_grants(documents: list[dict], source: dict) -> dict[str, list[dict]]:
    """What an AWS Amplify app may do with each integration connected to it, by the service the integration is of
    (`source`, `load_amplifygen3_integration_permissions`): s3:GetObject on what an integration of a bucket names. The
    actions of one entry are for the integration's own resource, or for any (`anywhere`), and only when it connects as
    `user`, or as another (`otherUser`), where the guide says so. An action the reference does not list fails the
    generation."""
    by_name = {document.get("Name"): document for document in documents}
    found = {}
    for integration in source["integrations"]:
        grants = [dict(actions=_granted_actions(by_name, grant["actions"], integration["page"]),
                       **{key: grant[key] for key in ("anywhere", "user", "otherUser") if key in grant})
                  for grant in integration["grants"]]
        if all(grant["actions"] for grant in grants):
            found[integration["service"]] = grants
    return found


def load_secretsmanager_kms_permissions(source: Path = SECRETSMANAGER_KMS_PERMISSIONS) -> dict:
    """The vendored Secrets Manager user guide's sentences on the request to AWS KMS a read of a secret makes. The file
    is required: without it a request naming a secret would not be checked for the key it is encrypted with."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_secretsmanager_cross_account(source: Path = SECRETSMANAGER_CROSS_ACCOUNT) -> dict:
    """The vendored Secrets Manager user guide's steps of cross-account replication, with what each needs, and the
    resource policy of a replica. The file is required: without it a secret would be replicated to another account with
    nothing beside the operation's own action."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_ssm_kms_permissions(source: Path = SSM_KMS_PERMISSIONS) -> dict:
    """The vendored AWS KMS developer guide's sentences on the AWS KMS permissions a Parameter Store caller needs for a
    SecureString value. The file is required: without it a read that decrypts would need nothing beside its
    operation's own action."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_aps_kafka_exporter_access(source: Path = APS_KAFKA_EXPORTER_ACCESS) -> dict:
    """The vendored AMP user guide's member naming the Amazon MSK cluster a managed Kafka exporter reads, the actions
    the cluster's policy must allow the scraper's service-linked role, the resource its example gives each, and the
    clusters refusing a cluster policy with actions of a namespace. The file is required: without it the exporter would
    read the cluster with no policy deciding what it may."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_aps_kms_permissions(source: Path = APS_KMS_PERMISSIONS) -> dict:
    """The vendored AMP user guide's member naming a workspace's customer managed key, its key policy statement for AMP
    and the AWS CloudTrail events of the requests AMP sends to AWS KMS. The file is required: without it a workspace
    created with a customer managed key would need nothing beside its operation's own action."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_dynamodb_key_use(source: Path = DYNAMODB_REQUEST_KEYS) -> dict:
    """The vendored emulator's reading of the caller's use of a table's KMS key (`keyUse`). The file is required:
    without it a call on the items of a table encrypted under a customer managed key would need nothing beside its own
    action."""
    return json.loads(source.read_text(encoding="utf-8"))["keyUse"]


def load_dynamodb_led_policies(source: Path = DYNAMODB_PERMISSIONS) -> list[dict]:
    """The vendored DynamoDB developer guide's example policies with the sentence leading each (`ledPolicies`), of every
    page the file reads them from. The file is required: without it an UpdateContributorInsights on a table encrypted
    under a customer managed key would need nothing beside its own action."""
    return [example for page in load_dynamodb_led_pages(source) for example in page["examples"]]


def load_dynamodb_led_pages(source: Path = DYNAMODB_PERMISSIONS) -> list[dict]:
    """The vendored pages of the DynamoDB developer guide giving example policies with the sentence leading each
    (`ledPolicies`), each with its section on creating its service-linked role where it has one. The file is required:
    without it an enable of Contributor Insights or of Kinesis streaming would create a service-linked role for a caller
    IAM never asked about."""
    return json.loads(source.read_text(encoding="utf-8"))["ledPolicies"]


def load_dynamodb_caller_policies(source: Path = DYNAMODB_PERMISSIONS) -> list[dict]:
    """The vendored pages of the DynamoDB developer guide giving the example policies of a caller starting an import or
    an export, and the bucket policies of a bucket in another account (`callerPolicies`). The file is required: without
    it an import or an export would read and write Amazon S3 needing nothing of its caller."""
    return json.loads(source.read_text(encoding="utf-8"))["callerPolicies"]


def load_dynamodb_bulk_access(source: Path = DYNAMODB_PERMISSIONS) -> dict:
    """The vendored DynamoDB developer guide's sections of the bulk put items page on access (`bulkAccess`). The file is
    required: without it a bulk put items operation would read and write Amazon S3 needing nothing of its caller."""
    return json.loads(source.read_text(encoding="utf-8"))["bulkAccess"]


def load_dynamodb_bulk_failure_codes(source: Path = DYNAMODB_PERMISSIONS) -> dict:
    """The vendored DynamoDB developer guide's table of the codes a failed bulk put items operation reports, each row's
    codes, cause and what to do (`bulkFailureCodes`). The file is required: without it a permission the operation
    checks again would fail it with no code of its own."""
    return json.loads(source.read_text(encoding="utf-8"))["bulkFailureCodes"]


def load_dynamodb_kms_permissions(source: Path = DYNAMODB_KMS_PERMISSIONS) -> dict:
    """The vendored DynamoDB developer guide's sentence on selecting a key, its key policies, the encryption context,
    the requests and AWS CloudTrail events of what DynamoDB sends AWS KMS, and the AWS CLI examples naming a key. The
    file is required: without it a table created under a customer managed key would need nothing beside its operation's
    own action."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_kinesis_kms_permissions(source: Path = KINESIS_KMS_PERMISSIONS) -> dict:
    """The vendored Kinesis Data Streams developer guide's sentences, policies and table on what the callers of an
    encrypted stream need on its key. The file is required: without it a read or write of such a stream would need
    nothing beside its operation's own action."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_mwaa_kms_permissions(source: Path = MWAA_KMS_PERMISSIONS) -> dict:
    """The vendored MWAA user guide's sentences, policy and grants on a customer managed key, and MWAA's kms:ViaService
    name. The file is required: without it an environment created with a customer managed key would need nothing beside
    its operation's own action."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_ssm_secret_references(source: Path = SSM_SECRET_REFERENCES) -> dict:
    """The vendored Systems Manager user guide's and Amazon ECS developer guide's sentences on reading a Secrets Manager
    secret a Parameter Store parameter references. The file is required: without it such a read would need nothing of
    the caller on the secret."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_elbv2_access_log_delivery(source: Path = ELBV2_ACCESS_LOG_DELIVERY) -> dict:
    """The vendored Application Load Balancers guide's access log bucket policies and legacy accounts. The file is
    required: without it a load balancer's access logs would be written whatever the bucket's policy says."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_s3vectors_server_logs(source: Path = S3VECTORS_SERVER_LOGS) -> dict:
    """The vendored S3 User Guide's page on server access logging for S3 Vectors. The file is required: without it a
    caller could send a vector bucket's logs to a bucket it may not read, and they would be written whatever that
    bucket's policy says."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_cognito_ses_senders(source: Path = COGNITO_SES_SENDERS) -> dict:
    """The vendored Amazon Cognito developer guide's sentences on the sending authorization policy a user pool's SES
    identity needs. The file is required: without it a user pool would send as Cognito from any identity, whatever its
    policy says."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_iot_broker_permissions(source: Path = IOT_BROKER_PERMISSIONS) -> dict:
    """The vendored AWS IoT Core developer guide's sentences on what the message broker checks each policy action for.
    The file is required: without it the broker would admit a client's requests whatever its policies say."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_appsync_graphql_permissions(source: Path = APPSYNC_GRAPHQL_PERMISSIONS) -> dict:
    """The vendored AWS AppSync developer guide's policies for a caller of a GraphQL API. The file is required: without
    it a query under AWS_IAM authorization would run whatever its caller's policies say."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_ses_override_permissions(source: Path = SES_OVERRIDE_PERMISSIONS) -> dict:
    """The vendored Amazon SES developer guide's sentences on what a send request carrying a configuration override
    needs beside its own action. The file is required: without it a request would override its tracking whatever its
    caller's policies say of the override's action."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_ses_deed_permissions(source: Path = SES_DEED_PERMISSIONS) -> dict:
    """The vendored Amazon SES developer guide's sentences on what creating a replica identity with DEED needs beside
    its own action. The file is required: without it a replica identity would take a parent identity's signing key
    whatever its caller's policies say of the replication."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_dynamodb_global_tables_permissions(source: Path = DYNAMODB_GLOBAL_TABLES_PERMISSIONS) -> dict:
    """The vendored DynamoDB developer guide's sentences on what each operation on a global table needs, and where. The
    file is required: without it a replica added in another Region would need nothing there but the one action
    botocore says its request invokes."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_service_linked_roles(source: Path = SERVICE_LINKED_ROLES) -> dict[str, list[str]]:
    """Each role of the generated service-linked role table, with the principals it is minted for. The file is
    required: without it a role a page names could not be given the principal the request creating it holds."""
    roles: dict[str, list[str]] = {}
    for line in source.read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            principal, role = line.split("\t")[:2]
            roles.setdefault(role, []).append(principal)
    return roles


def load_eventbridgev2_target_permissions(source: Path = EVENTBRIDGEV2_TARGET_PERMISSIONS) -> dict:
    """The vendored EventBridge user guide's sentences on what a subscriber's delivery role needs on its target and
    dead-letter queue, on the call each target gets, and the policy an identity publishing through each kind of schema
    registry needs. The file is required: without it a delivery would need nothing of the role."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_eventbridge_rule_target_permissions(source: Path = EVENTBRIDGE_RULE_TARGET_PERMISSIONS) -> dict:
    """The vendored EventBridge user guide's sentence on the role in a rule target's RoleARN, and its policy statements
    for each kind of target a rule reaches through a resource-based policy. The file is required: without it a rule
    would reach every target whatever its role says."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_mwaa_serverless_guide(source: Path = MWAA_SERVERLESS_GUIDE) -> dict:
    """The vendored Amazon MWAA Serverless User Guide. The file is required: without it a subscriber's delivery role
    session would go unnamed."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_eventbridge_dead_letter_codes(source: Path = EVENTBRIDGE_DEAD_LETTER_CODES) -> dict:
    """The vendored EventBridge user guide's dead-letter error codes, and what each check of AWS's evaluation suite
    putting a rule's targets compares a dead-lettered message's code with and gives its targets as roles. The file is
    required: without it a target whose role cannot be assumed would be dead-lettered with no code AWS gives."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_partitions(source: Path = PARTITIONS_FILE) -> dict:
    """The generated partitions file, whose regions carry the names the guides give them."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_s3_api_permissions(source: Path = S3_API_PERMISSIONS) -> dict | None:
    """The vendored S3 API reference's sentences on what requests need and responses return only with a permission,
    none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def load_s3_conditional_requests(source: Path = S3_CONDITIONAL_REQUESTS) -> dict:
    """The vendored S3 user guide's sentences on what a conditional request needs. The file is required: without it
    a conditional write or delete would need nothing beside its operation's own action."""
    return json.loads(source.read_text(encoding="utf-8"))


def merged_sources(key: str, *sources: dict | None) -> dict | None:
    """The entries under `key` of each vendored source given, as one source; none when none is given."""
    given = [source for source in sources if source]
    return {key: [entry for source in given for entry in source.get(key, [])]} if given else None


def load_endpoint_permissions(source: Path = ENDPOINT_PERMISSIONS) -> dict | None:
    """The vendored user guide's endpoint permissions, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def endpoint_operations(documents: list[dict], source: dict | None
                        ) -> tuple[dict[str, dict[str, str]], dict[str, dict[str, list[dict]]]]:
    """The operations a user guide's endpoint permissions give (`source`, `load_endpoint_permissions`), which neither
    botocore nor the reference model: for each operation the guide's pages name with the paths of its valid URIs, the
    actions the permissions table requires on those paths, all of one namespace the reference lists them in. The
    operation is authorized as the first, and needs each further one on every request (`always`). An operation the
    reference lists, or one an action of whose name it lists, is the reference's and left alone, as is one of a
    namespace none of `documents` is. A path the table does not give, paths of one operation requiring different
    actions, actions of several namespaces, or an action the reference does not list fails the generation: the pages
    no longer say one thing."""
    if not source:
        return {}, {}
    required = {row["path"]: row["actions"] for row in source["permissions"]}
    documents_by_name = {document.get("Name"): document for document in documents}
    authorized: dict[str, dict[str, str]] = {}
    always: dict[str, dict[str, list[dict]]] = {}
    for entry in source["operations"]:
        missing = [uri for uri in entry["uris"] if uri not in required]
        if missing or not entry["uris"]:
            raise ValueError(f"the PromQL permissions table gives no actions for {missing or entry['uris']}, which "
                             f"{entry['operation']}'s page gives as its valid URIs")
        actions = required[entry["uris"][0]]
        if any(required[uri] != actions for uri in entry["uris"]):
            raise ValueError(f"the PromQL permissions table requires different actions on the paths of "
                             f"{entry['operation']}")
        namespace = actions[0].split(":", 1)[0]
        if any(action.split(":", 1)[0] != namespace for action in actions):
            raise ValueError(f"{entry['operation']} requires {actions}, not actions of one namespace")
        document = documents_by_name.get(namespace)
        if document is None:
            continue
        listed = {action.get("Name") for action in document.get("Actions") or []}
        unknown = [action for action in actions if action.split(":", 1)[1] not in listed]
        if unknown:
            raise ValueError(f"{entry['operation']} requires {unknown}, which the reference does not list")
        operations = {operation.get("Name") for operation in document.get("Operations") or []}
        if entry["operation"] in operations or entry["operation"] in listed:
            continue
        authorized.setdefault(namespace, {})[entry["operation"]] = actions[0]
        if len(actions) > 1:
            always.setdefault(namespace, {})[entry["operation"]] = [
                {"action": action, "always": True, "callerPolicyWhenChained": False} for action in actions[1:]]
    return authorized, always


def with_endpoint_operations(renamed: dict[str, dict[str, str]], documents: list[dict],
                             source: dict | None) -> dict[str, dict[str, str]]:
    """`renamed` with the operations the endpoint permissions give (`endpoint_operations`), sorted as the file is."""
    merged = {namespace: dict(operations) for namespace, operations in renamed.items()}
    for namespace, operations in endpoint_operations(documents, source)[0].items():
        merged.setdefault(namespace, {}).update(operations)
    return {namespace: dict(sorted(operations.items())) for namespace, operations in sorted(merged.items())}


def load_function_url_permissions(source: Path = FUNCTION_URL_PERMISSIONS) -> dict | None:
    """The vendored Lambda developer guide's function URL permissions, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def function_url_members(namespace: str, source: dict) -> dict[str, str]:
    """Each member of the stored function URL, and its shape: the members every operation the Lambda developer guide
    (`source`, `load_function_url_permissions`) says sets what a key describes answers with in botocore's model of
    `namespace`, with the same shape ("lambda:CreateFunctionUrlConfig – Create a function URL and set its AuthType",
    "lambda:UpdateFunctionUrlConfig – Update a function URL configuration and its AuthType"). None where the page
    names no such operation, or botocore models none of them."""
    operations = sorted({operation for entry in source.get("keys") or [] for operation in entry.get("operations", [])})
    data, _ = resolve_botocore_data(None)
    model = load_model(latest_model_dir(data, namespace))
    answered = [{name: member["shape"] for name, member in
                 model["shapes"][model["operations"][operation]["output"]["shape"]].get("members", {}).items()}
                for operation in operations if "output" in model["operations"].get(operation, {})]
    if not answered or len(answered) != len(operations):
        return {}
    return {name: shape for name, shape in answered[0].items() if all(each.get(name) == shape for each in answered)}


def function_url_invocation(documents: list[dict], source: dict | None,
                            members: dict[str, str] | None = None) -> dict:
    """The actions invoking a function URL needs, from the Lambda developer guide (`source`,
    `load_function_url_permissions`): the ones its paragraph on each auth type names, which must be the same for every
    auth type, each listed by the reference and granted by a statement of that auth type's example policy. Each action
    comes with the condition keys an invocation carries for it, and where each value comes from. A key its examples
    give the value of is read from the stored URL's member the page's governance section says the key describes, where
    each example gives the auth type it is about ("The lambda:FunctionUrlAuthType condition key value is NONE. This
    means that the policy statement allows access only when your function URL's auth type is also NONE";
    "lambda:FunctionUrlAuthType – Defines an enum value describing the auth type that your function URL uses", which
    "lambda:CreateFunctionUrlConfig – Create a function URL and set its AuthType" names), and is that value where every
    example gives the same one ("The lambda:InvokedViaFunctionUrl condition ensures that the function can only be invoked
    through the function URL"). Another key the reference lists for the action is read from the stored URL's member of
    its name, where there is one. The stored URL is what the operations the page says set it answer with (`members` by
    name with their shapes, `function_url_members` unless given), in the namespace of the actions the page names. An action the reference does not list, a key of the
    examples the reference does not list for its action, or one whose value follows neither rule fails the generation:
    the page no longer says one thing."""
    if not source:
        return {}
    namespaces = {action.split(":", 1)[0] for entry in source["authTypes"] for action in entry["required"]["actions"]}
    if len(namespaces) != 1:
        raise ValueError(f"the function URL page names actions of {sorted(namespaces)}, not of one namespace")
    namespace = next(iter(namespaces))
    document = next((document for document in documents if document.get("Name") == namespace), None)
    if document is None:
        return {}
    listed = {action.get("Name"): action for action in document.get("Actions") or []}
    auth_types = [entry["authType"] for entry in source["authTypes"]]
    actions: list[str] | None = None
    for entry in source["authTypes"]:
        named = entry["required"]["actions"]
        if actions is not None and named != actions:
            raise ValueError(f"the function URL page names {named} for {entry['authType']} but {actions} for another "
                             f"auth type")
        actions = named
        granted = {statement["Action"] for statement in entry["example"]}
        if set(named) != granted:
            raise ValueError(f"the function URL page's {entry['authType']} example grants {sorted(granted)}, but its "
                             f"paragraph names {sorted(set(named))}")
    unknown = [action for action in actions or [] if action.split(":", 1)[1] not in listed]
    if unknown:
        raise ValueError(f"the function URL page names {unknown}, which the reference does not list")
    if members is None:
        members = function_url_members(namespace, source)
    described = {entry["key"]: entry["member"] for entry in source.get("keys") or []}
    invocation = []
    for action in actions or []:
        reference_keys = set(listed[action.split(":", 1)[1]].get("ActionConditionKeys") or [])
        given: dict[str, list[tuple[str, str]]] = {}
        for entry in source["authTypes"]:
            for statement in entry["example"]:
                if statement["Action"] != action:
                    continue
                for conditions in (statement.get("Condition") or {}).values():
                    for key, value in conditions.items():
                        given.setdefault(key, []).append((entry["authType"], value))
        keys: dict[str, dict[str, str]] = {}
        for key, values in given.items():
            if key not in reference_keys:
                raise ValueError(f"the function URL page's examples give {key} for {action}, which the reference "
                                 f"does not list for it")
            if [auth for auth, _ in values] == auth_types and all(value == auth for auth, value in values) \
                    and described.get(key) in members:
                keys[key] = {"member": described[key]}
            elif [auth for auth, _ in values] == auth_types and len({value for _, value in values}) == 1:
                keys[key] = {"value": values[0][1]}
            else:
                raise ValueError(f"the function URL page's examples give {key} for {action} as {values}, neither each "
                                 f"auth type's own nor one value for all")
        for key in sorted(reference_keys - set(given)):
            name = key.split(":", 1)[1]
            if name in members:
                keys[key] = {"member": name}
        invocation.append({"action": action, "keys": dict(sorted(keys.items()))})
    return {"actions": invocation}


def load_execute_api_permissions(source: Path = EXECUTE_API_PERMISSIONS) -> dict | None:
    """The vendored Amazon API Gateway developer guide's invoke permissions, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def execute_api_invocation(documents: list[dict], source: dict | None) -> dict:
    """The action calling a deployed API Gateway API under IAM authorization is checked for, from the developer guide
    (`source`, `load_execute_api_permissions`): of the actions the REST permissions model says a caller's policies hold
    ("These actions include execute-api:Invoke or execute-api:InvalidateCache"), the one its action format says is used
    for the call that model says the policies permit ("permit a specified API caller to invoke the API method for which
    user authentication is enabled"; "Invoke, used to invoke an API upon a client request"), in the namespace whose
    permission the HTTP page says a route under IAM authorization needs ("API Gateway invokes your API route only if
    the client has execute-api permission for the route"), and listed by the reference; and the ARN of a WebSocket API's
    route it is checked on, which the WebSocket page says is like a REST API's but for its exceptions, among them its
    existing actions, which must hold the one used, and its route's ARN format (`web_socket_route`); the action
    controlling access to the @connections API, with the ARN format it is checked on (`web_socket_connections`); and
    the action the policy a Lambda authorizer returns is checked for (`authorizer_policy`). None where the source or
    the namespace's reference is missing; anything else fails the generation: the pages no longer say one thing."""
    if not source:
        return {}
    rest, http = source["rest"], source["http"]
    used = [used_to(source, rest["verb"], "")]
    action = f"{http['namespace']}:{used[0]}"
    if action not in rest["actions"]:
        raise ValueError(f"the API Gateway permissions model names {rest['actions']}, not {action}, which the action "
                         f"format and the HTTP page name")
    document = next((document for document in documents if document.get("Name") == http["namespace"]), None)
    if document is None:
        return {}
    if used[0] not in {listed.get("Name") for listed in document.get("Actions") or []}:
        raise ValueError(f"the API Gateway pages name {action}, which the reference does not list")
    websocket = source["webSocket"]
    if websocket["like"] != "REST APIs" or websocket["actions"]["namespace"] != http["namespace"] \
            or used[0] not in websocket["actions"]["existing"]:
        raise ValueError(f"the WebSocket page says its IAM authorization is like that of {websocket['like']}, with the "
                         f"existing actions {websocket['actions']['existing']} of "
                         f"{websocket['actions']['namespace']}, not {action}'s")
    return {"action": action,
            "webSocketRoute": web_socket_route(document, used[0], websocket["routeFormat"]["format"]),
            "connections": web_socket_connections(document, used[0], websocket),
            "authorizerPolicy": authorizer_policy(document, source)}


def used_to(source: dict, verb: str, which: str) -> str:
    """The one action the API Gateway action format says is used to `verb` an API (`Invoke`, "used to invoke an API
    upon a client request"); none or several fail the generation, `which` saying what the verb stands for."""
    used = [entry["action"] for entry in source["actionFormat"]["actions"]
            if entry["use"].startswith(f"used to {verb} ")]
    if len(used) != 1:
        raise ValueError(f"the API Gateway action format names {len(used)} actions used to {verb} an API{which}, not "
                         f"one")
    return used[0]


def authorizer_policy(document: dict, source: dict) -> str:
    """The action the policy a Lambda authorizer returns is checked for: the one the action format says is used for
    what the REST authorizer page says a returned statement's Action stands for ("whether to allow or deny (Effect)
    the API Gateway execution service to invoke (Action) the specified API method"), in the namespace the HTTP page
    names, listed by the reference, and the one every example on the REST, HTTP and WebSocket authorizer pages
    returns. The WebSocket page must liken its authorizers to a REST API's, with no exception naming an action: the
    word, or one of the reference's actions of the namespace. Anything else fails the generation."""
    authorizers = source["lambdaAuthorizers"]
    used = [used_to(source, authorizers["rest"]["verb"], ", which a Lambda authorizer's returned statement allows or "
                                                         "denies")]
    action = f"{source['http']['namespace']}:{used[0]}"
    names = {listed.get("Name") for listed in document.get("Actions") or []}
    if used[0] not in names:
        raise ValueError(f"the API Gateway pages check a Lambda authorizer's policy for {action}, which the reference "
                         f"does not list")
    examples = {example for kind in ("rest", "http", "webSocket") for example in authorizers[kind]["exampleActions"]}
    if examples != {action}:
        raise ValueError(f"the API Gateway Lambda authorizer pages' examples return {sorted(examples)}, not {action} "
                         f"alone")
    websocket = authorizers["webSocket"]
    named = re.compile(r"(?i:\baction\b)|" + "|".join(rf"\b{re.escape(name)}\b" for name in sorted(names)))
    if websocket["like"] != "REST APIs" or any(named.search(exception) for exception in websocket["exceptions"]):
        raise ValueError(f"the WebSocket Lambda authorizer page likens its authorizers to those of "
                         f"{websocket['like']}, with the exceptions {websocket['exceptions']}")
    return action


def web_socket_route(document: dict, action: str, written: str) -> str:
    """The WebSocket page's route ARN format (`arn:aws:execute-api:{region}:{account-id}:{api-id}/...`) as an ARN format
    of the reference's (`arn:${Partition}:execute-api:${Region}:${Account}:...`): the partition, Region and account as
    the reference's formats of the resources `action` is on place them, the page's own in the same places, and its
    resource placeholders alone, each once, joined by `/` (`{api-id}/{stage-name}/{route-key}`), each named from its
    words (`{api-id}` as `${ApiId}`). Anything else fails the generation: a resource of fixed words would name no
    route."""
    types = {resource.get("Name") for listed in document.get("Actions") or [] if listed.get("Name") == action
             for resource in listed.get("Resources") or []}
    prefixes = {":".join(arn_format.split(":", 5)[:5]) for resource in document.get("Resources") or []
                if resource.get("Name") in types for arn_format in resource.get("ARNFormats") or []}
    namespace = document["Name"]
    if prefixes != {f"arn:${{Partition}}:{namespace}:${{Region}}:${{Account}}"}:
        raise ValueError(f"the reference places {namespace}:{action}'s resources under {sorted(prefixes)}, not one "
                         f"partition, Region and account")
    parts = written.split(":", 5)
    placeholder = re.compile(r"\{[a-z]+(?:-[a-z]+)*}")
    if len(parts) != 6 or parts[0] != "arn" or parts[2] != namespace or not placeholder.fullmatch(parts[3]) \
            or not placeholder.fullmatch(parts[4]):
        raise ValueError(f"the WebSocket page gives a route the ARN format {written}, not one of {namespace} with a "
                         f"Region and an account in their places")
    segments = parts[5].split("/")
    if not all(placeholder.fullmatch(segment) for segment in segments) or len(set(segments)) != len(segments):
        raise ValueError(f"the WebSocket page gives a route the ARN format {written}, whose resource is not its "
                         f"placeholders alone, each once")
    return f"arn:${{Partition}}:{namespace}:${{Region}}:${{Account}}:" + "/".join(
        "${" + "".join(word.capitalize() for word in segment[1:-1].split("-")) + "}" for segment in segments)


def load_sqs_mapping_permissions(source: Path = SQS_MAPPING_PERMISSIONS) -> dict | None:
    """The vendored Lambda developer guide's sentence on an SQS event source mapping's execution role and its list of
    what that role needs on each OnFailure destination, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def load_managed_policy_documents(source: Path = MANAGED_POLICY_DOCUMENTS) -> dict:
    """The managed policy catalog's documents, by policy name, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else {}


def event_source_mapping_role_actions(documents: list[dict], source: dict | None, policies: dict) -> dict:
    """The actions an event source mapping's execution role must be allowed on the resource it reads, by the namespace
    of that resource, from the Lambda developer guide (`source`, `load_sqs_mapping_permissions`): the actions of the
    managed policy its sentence names ("The AWSLambdaSQSQueueExecutionRole AWS managed policy includes the permissions
    that Lambda needs to read from your Amazon SQS queue"), as the policy's document in the catalog (`policies`,
    `load_managed_policy_documents`) allows them, that the reference lists on the resource type the sentence names, in
    the document's order. None where the source is missing; a policy the catalog does not hold, a wildcard, or actions
    on that resource type of no namespace or of several fail the generation: the sources no longer say one thing."""
    if not source:
        return {}
    role = source["executionRole"]
    document = policies.get(role["policy"])
    if document is None:
        raise ValueError(f"the SQS event source mapping page names {role['policy']}, which the managed policy catalog "
                         f"does not hold")
    statements = document.get("Statement")
    allowed = [action for statement in (statements if isinstance(statements, list) else [statements])
               if isinstance(statement, dict) and statement.get("Effect") == "Allow"
               for action in ([statement["Action"]] if isinstance(statement.get("Action"), str)
                              else statement.get("Action") or [])]
    wildcards = [action for action in allowed if "*" in action or "?" in action]
    if wildcards:
        raise ValueError(f"{role['policy']} allows {wildcards}, which name no one action")
    on_resource = {(reference.get("Name"), action.get("Name")) for reference in documents
                   for action in reference.get("Actions") or []
                   if any(each.get("Name") == role["resource"] for each in action.get("Resources") or [])}
    actions = []
    for action in allowed:
        namespace, name = action.split(":", 1)
        if (namespace, name) in on_resource and action not in actions:
            actions.append(action)
    namespaces = {action.split(":", 1)[0] for action in actions}
    if len(namespaces) != 1:
        raise ValueError(f"{role['policy']} allows actions on a {role['resource']} of {sorted(namespaces)}, not of "
                         f"one namespace")
    return {next(iter(namespaces)): actions}


def on_failure_destination_role_actions(documents: list[dict], source: dict | None) -> dict:
    """The actions a function's execution role must be allowed on the OnFailure destination of an event source mapping,
    by the namespace of the destination, from the Lambda developer guide (`source`, `load_sqs_mapping_permissions`), in
    the guide's order ("For an S3 destination: s3:PutObject and s3:ListBucket"), each with the ARN formats of
    the resources the reference puts it on, which tell s3:ListBucket's bucket from s3:PutObject's object. None where the source is missing,
    and no destination whose service `documents` do not hold; an action its service's reference puts on no resource, or a
    destination whose actions are of several namespaces or of another destination's, fails the generation: the sources
    no longer say one thing."""
    if not source:
        return {}
    formats = {}
    for reference in documents:
        by_type = {resource.get("Name"): resource.get("ARNFormats") or []
                   for resource in reference.get("Resources") or []}
        formats[reference.get("Name")] = {
            f"{reference.get('Name')}:{action.get('Name')}": sorted(
                {arn_format for each in action.get("Resources") or [] for arn_format in by_type.get(each["Name"], [])})
            for action in reference.get("Actions") or []}
    found = {}
    for destination in source["destinations"]:
        actions = destination["actions"]
        namespaces = {action.split(":", 1)[0] for action in actions}
        if len(namespaces) != 1 or namespaces & found.keys():
            raise ValueError(f"the Lambda developer guide gives actions of {sorted(namespaces)} on an "
                             f"{destination['destination']} destination, not of one namespace of its own")
        namespace = next(iter(namespaces))
        found[namespace] = []
        if namespace not in formats:
            continue
        unlisted = [action for action in actions if not formats[namespace].get(action)]
        if unlisted:
            raise ValueError(f"the Lambda developer guide gives {unlisted} on an {destination['destination']} "
                             f"destination, which the reference puts on no resource")
        found[namespace] = [{"action": action, "arnFormats": formats[namespace][action]} for action in actions]
    return {namespace: actions for namespace, actions in sorted(found.items()) if actions}


# The sentence of a guide saying an operation's service reaches another with its caller's credentials: "DynamoDB uses
# the caller's credentials to access Amazon S3, so the caller's principal, not a DynamoDB service principal, needs
# bucket access."
CALLER_CREDENTIALS_RE = re.compile(r"^(?P<service>.+?) uses the caller's credentials to access (?P<target>.+?), so\b")
# A code a guide sets naming an IAM action: s3:GetObject.
ACTION_CODE_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9]+$")


def all_forwarded(documents: list[dict], page: dict | None, stepfunctions: dict, ssm: dict, aps: dict) -> dict:
    """The requests each service makes to another as the caller of its operations, by its namespace, the generated
    `forwarded`: S3's from its user guide's `page`, and those of Step Functions, Systems Manager and AMP from their
    vendored KMS pages (`stepfunctions`, `ssm`, `aps`), Amazon MWAA's and DynamoDB's from theirs. The generation and
    its verification both take them from here, as `caller_run_checks` reads them too."""
    return {**forwarded(documents, page),
            **stepfunctions_forwarded(documents, stepfunctions),
            **ssm_forwarded(documents, ssm),
            **aps_forwarded(documents, aps),
            **mwaa_forwarded(documents, load_mwaa_kms_permissions()),
            **dynamodb_forwarded(documents, load_dynamodb_kms_permissions())}


def caller_run_requests(documents: list[dict], source: dict, models=None) -> dict:
    """The requests an operation's service makes to another with the operation's caller's credentials while the
    operation runs, by the service's namespace, the operation and the member of its request naming what they are on,
    from the DynamoDB developer guide's bulk put items page (`source`, `load_dynamodb_bulk_access`): "DynamoDB uses the
    caller's credentials to access Amazon S3, so the caller's principal, not a DynamoDB service principal, needs bucket
    access." Each ordered list of that sentence's section ("To read input from another account:") names, as code, one
    member of an operation's request in botocore's model of the service whose abbreviation or full name the sentence's
    first name is (`InputS3Configuration`, of StartBulkPutItems alone; a code naming a member of its structure,
    `S3BucketOwner`, is its), and the actions the caller needs ("grants the caller s3:ListBucket on the bucket and
    s3:GetObject on the input prefix"), each an action of the service whose botocore model the sentence's second name
    is, among the services whose actions the page names. A statement of the page's example policies a step names by its
    Sid ("add the source bucket to AllowS3ReadInput") must give the list's actions. Each action carries, in the list's
    order, the ARN formats of the resources the reference puts it on, which tell the bucket from an object, and the
    endpoint of the service making it, botocore's `endpointPrefix` of its model, which the forward access sessions page
    says it is called via. `models` reads botocore's model of a service by its name, `_botocore_model` unless given.
    Nothing where the source gives no such sentence, and no list of a service the reference does not hold, or whose
    actions' service it does not; one whose names are no service's, a list naming no such member, several, or an action
    of another service, or a Sid whose statement gives other actions, fails the generation: the sources no longer say
    one thing."""
    models = models or _botocore_model
    sections = source.get("sections") or []
    statements = {statement["sid"]: set(statement["actions"]) for section in sections
                  for example in section.get("examples") or [] for statement in example["statements"]
                  if "sid" in statement}
    by_namespace = {reference.get("Name"): reference for reference in documents}
    candidates = _page_namespaces(sections)
    found = {}
    for section in sections:
        sentences = [each["text"] for block in section["blocks"] for each in block.get("sentences") or []]
        said = [match for match in map(CALLER_CREDENTIALS_RE.match, sentences) if match]
        if not said:
            continue
        if len(said) != 1:
            raise ValueError(f"the bulk put items page says {len(said)} times in {section['heading']!r} whose "
                             f"credentials its service uses, not once")
        service, target = said[0].group("service"), said[0].group("target")
        if not any("steps" in block for block in section["blocks"]):
            raise ValueError(f"the bulk put items page lists nothing its caller needs in {section['heading']!r}, where "
                             f"it says whose credentials its service uses")
        for block in section["blocks"]:
            if "steps" not in block:
                continue
            codes = [code for step in block["steps"] for each in step for code in each["code"]]
            actions = list(dict.fromkeys(code for code in codes if ACTION_CODE_RE.match(code)))
            namespaces = {action.split(":", 1)[0] for action in actions}
            if len(namespaces) != 1:
                raise ValueError(f"the bulk put items page lists actions of {sorted(namespaces)} under "
                                 f"{text_of(block['lead'])!r}, not of one service")
            namespace = next(iter(namespaces))
            if target not in _service_names(models(namespace)):
                raise ValueError(f"the bulk put items page lists actions of {namespace} under "
                                 f"{text_of(block['lead'])!r}, which botocore does not name {target}")
            owner, model = _named_service(models, service, candidates)
            members = [(operation, code) for code in dict.fromkeys(codes)
                       for operation in _operations_taking(model, code)]
            # A code naming a member of a named member's structure is that structure's ("In InputS3Configuration,
            # set S3BucketOwner"), whatever other request has a member of its name.
            nested = {inner for operation, code in members for inner in _member_members(model, operation, code)}
            members = [(operation, code) for operation, code in members if code not in nested]
            if len(members) != 1:
                raise ValueError(f"the bulk put items page names {members} of {owner}'s requests under "
                                 f"{text_of(block['lead'])!r}, not one member of one operation")
            for code in codes:
                if code in statements and statements[code] != set(actions):
                    raise ValueError(f"the bulk put items page names {code} under {text_of(block['lead'])!r}, whose "
                                     f"statement gives {sorted(statements[code])}, not the list's {actions}")
            if owner not in by_namespace or namespace not in by_namespace:
                continue
            formats = _action_arn_formats(by_namespace[namespace])
            unlisted = [action for action in actions if not formats.get(action)]
            if unlisted:
                raise ValueError(f"the bulk put items page lists {unlisted} under {text_of(block['lead'])!r}, which "
                                 f"the reference puts on no resource")
            operation, member = members[0]
            requests = found.setdefault(owner, {}).setdefault(operation, {})
            if member in requests:
                raise ValueError(f"the bulk put items page lists the requests on {member} of {operation} twice")
            requests[member] = [{"action": action, "arnFormats": formats[action],
                                 "endpoint": model["metadata"]["endpointPrefix"]} for action in actions]
    return found


RECHECK_RE = re.compile(r"^(?P<service>.+?) checks the caller's permissions again while the operation runs\.$")
RECHECK_LOSS_RE = re.compile(r"^If the caller loses .+, the operation ends FAILED with .+\.$")


def caller_run_checks(documents: list[dict], source: dict, held: dict, failures: dict, models=None, *,
                      run_requests: dict, forwarded_uses: dict) -> dict:
    """The permissions an operation's service checks again, while the operation runs, of the caller that started it,
    and the code the operation fails with when one is lost, by the service's namespace and the operation, from the
    DynamoDB developer guide's bulk put items page (`source`, `load_dynamodb_bulk_access`): "DynamoDB checks the
    caller's permissions again while the operation runs.", then, in its paragraph, "If the caller loses
    dynamodb:BulkPutItems on the table, or AWS KMS access to the table's customer managed key, the operation ends FAILED
    with DynamoDBAccessDeniedException or KmsAccessDeniedException." The operation is the one operation of botocore's
    model of the service the first sentence names that its section names as code ("the IAM principal that calls
    StartBulkPutItems"). The second names each service it checks again, by an action (`dynamodb:BulkPutItems`) or by
    botocore's name of the service as a word ("AWS KMS"), among the services whose actions the page names, and as code
    the failure codes the page on running the operation lists (`failures`, `load_dynamodb_bulk_failure_codes`). Each
    code is the one service's that the code's row of that table names, by the action as code or by the name as a
    word: "DynamoDBAccessDeniedException | The caller no longer has permission to write to the table | Restore
    dynamodb:BulkPutItems on the table", "KmsAccessDeniedException, ... | DynamoDB could not use an AWS KMS key for the
    table or the Amazon S3 objects during the operation"; never by its place in the sentence or its name. A service
    named by an action is that action again, with the ARN formats of the resources the reference puts it on; one named
    in words is the operation's requests to it on what the resource it acts on holds (`held`, the generated
    `heldForwarded`: DynamoDB's kms:Decrypt on the table's customer managed key), which must hold some. Such a code's
    row can name, by botocore's name as a word, a service other than the operation's and the one checked again, whose
    requests the operation makes as the caller (`run_requests`, the generated `callerRunRequests`) have it make
    requests to the service checked again (`forwarded_uses`, the generated `forwarded`): "an AWS KMS key for the table
    or the Amazon S3 objects", S3's kms:Decrypt for GetObject and kms:GenerateDataKey for PutObject. A refusal of
    those fails the operation with the same code, so the check lists each such service as `through`. `models` reads
    botocore's model of a service by its name, `_botocore_model` unless given. Nothing where the source says no such
    thing, or of a service the reference does not hold, nor through one; a sentence giving no second one, an operation
    not named once, a code the table lists in more than one row, a code whose row names no service checked again or
    two, a service checked with two codes or none, a service the held requests give nothing of, or a row naming a
    service whose requests of the operation have it make none to the service checked again fails the generation: the
    sources no longer say one thing."""
    models = models or _botocore_model
    sections = source.get("sections") or []
    by_namespace = {reference.get("Name"): reference for reference in documents}
    candidates = _page_namespaces(sections)
    found = {}
    for section in sections:
        for block in section["blocks"]:
            sentences = block.get("sentences") or []
            for index, sentence in enumerate(sentences):
                match = RECHECK_RE.match(sentence["text"])
                if not match:
                    continue
                loss = sentences[index + 1] if index + 1 < len(sentences) else None
                if loss is None or not RECHECK_LOSS_RE.match(loss["text"]):
                    raise ValueError(f"the bulk put items page says its service checks the caller again in "
                                     f"{section['heading']!r}, but not what the operation fails with")
                owner, model = _named_service(models, match.group("service"), candidates)
                operations = list(dict.fromkeys(code for each in _section_said(section) for code in each["code"]
                                                if code in (model.get("operations") or {})))
                if len(operations) != 1:
                    raise ValueError(f"the bulk put items page names {operations} of {owner}'s operations in "
                                     f"{section['heading']!r}, where its service checks the caller again, not one")
                operation = operations[0]
                checks = _run_checks(loss, candidates, models, failures.get("rows") or [])
                if not _reference_holds(by_namespace, owner, checks):
                    continue
                for check in checks:
                    if "held" in check:
                        if not any(use["action"].split(":", 1)[0] == check["held"]
                                   for use in (held.get(owner) or {}).get(operation) or []):
                            raise ValueError(f"the bulk put items page checks {check['held']} access again, which "
                                             f"{operation}'s requests on what its resource holds give nothing of")
                        through = _run_check_through(owner, operation, check,
                                                     [each for each in candidates if each in by_namespace], models,
                                                     failures.get("rows") or [], run_requests, forwarded_uses)
                        if through:
                            check["through"] = through
                        continue
                    formats = _action_arn_formats(by_namespace[check["service"]])
                    if not formats.get(check["action"]):
                        raise ValueError(f"the bulk put items page checks {check['action']} again, which the "
                                         f"reference puts on no resource")
                    check["arnFormats"] = formats[check["action"]]
                if operation in found.get(owner, {}):
                    raise ValueError(f"the bulk put items page checks the caller of {operation} again twice")
                found.setdefault(owner, {})[operation] = [
                    {key: check[key] for key in ("action", "arnFormats", "held", "failureCode", "through")
                     if key in check}
                    for check in checks]
    return found


def _run_check_through(owner: str, operation: str, check: dict, candidates: list[str], models, rows: list[dict],
                       run_requests: dict, forwarded_uses: dict) -> list[str]:
    """The services of `candidates` (those the reference holds), other than `owner` and the one `check` asks again,
    that the row of its failure code names by botocore's name as a word, each having `operation`'s requests to it
    (`run_requests`) make requests to the service checked again (`forwarded_uses`), in their order
    (`caller_run_checks`)."""
    row = next(row for row in rows if check["failureCode"] in row["codes"])
    said = [row["cause"], row["remedy"]]
    through = [namespace for namespace in candidates
               if namespace not in {owner, check["held"]}
               and any(re.search(rf"\b{re.escape(name)}\b", each["text"])
                       for name in _model_names(models, namespace) for each in said)]
    for namespace in through:
        requests = [request["action"] for member in ((run_requests.get(owner) or {}).get(operation) or {}).values()
                    for request in member if request["action"].split(":", 1)[0] == namespace]
        if not any(use["action"].split(":", 1)[0] == check["held"]
                   for action in requests
                   for use in (forwarded_uses.get(namespace) or {}).get(action.split(":", 1)[1]) or []):
            raise ValueError(f"the bulk put items running page fails {check['held']} requests with "
                             f"{check['failureCode']} for {namespace} too, whose requests {operation} makes as the "
                             f"caller have it make none to {check['held']}")
    return through


def _run_checks(loss: dict, candidates: list[str], models, rows: list[dict]) -> list[dict]:
    """What the sentence `loss` checks again of an operation's caller (`caller_run_checks`), in the order of its
    failure codes, those `rows` of the table of failure codes list: each the `service` its row names, with its
    `action` or, named in words, the namespace whose requests are `held`, and its `failureCode`."""
    actions = [code for code in loss["code"] if ACTION_CODE_RE.match(code)]
    failures = [code for code in loss["code"] if any(code in row["codes"] for row in rows)]
    named = {}
    for action in actions:
        if action.split(":", 1)[0] in named:
            raise ValueError(f"the bulk put items page checks {actions} again, two of one service")
        named[action.split(":", 1)[0]] = action
    for namespace in candidates:
        names = _model_names(models, namespace)
        if namespace not in named and any(re.search(rf"\b{re.escape(name)}\b", loss["text"]) for name in names):
            named[namespace] = None
    checks = []
    for code in failures:
        listing = [row for row in rows if code in row["codes"]]
        if len(listing) != 1:
            raise ValueError(f"the bulk put items running page lists {code} in {len(listing)} rows of its failure "
                             f"codes, not one")
        said = [listing[0]["cause"], listing[0]["remedy"]]
        services = [namespace for namespace in named
                    if (named[namespace] in {set_as for each in said for set_as in each["code"]}
                        if named[namespace] is not None
                        else any(re.search(rf"\b{re.escape(name)}\b", each["text"])
                                 for name in _model_names(models, namespace) for each in said))]
        if len(services) != 1:
            raise ValueError(f"the bulk put items page fails a lost permission with {code}, whose row of the running "
                             f"page's failure codes names {services} of the services it checks again, not one")
        namespace = services[0]
        if any(check["service"] == namespace for check in checks):
            raise ValueError(f"the bulk put items page fails a lost permission of {namespace} with two codes")
        if named[namespace] is not None:
            checks.append({"service": namespace, "action": named[namespace], "failureCode": code})
        else:
            checks.append({"service": namespace, "held": namespace, "failureCode": code})
    unfailed = sorted(set(named) - {check["service"] for check in checks})
    if unfailed:
        raise ValueError(f"the bulk put items page checks {unfailed} again with no code the operation fails with")
    return checks


def _reference_holds(by_namespace: dict, owner: str, checks: list[dict]) -> bool:
    """Whether the reference holds the service of an operation and each service `checks` names, and each action they
    check again, as the generated requests on what a resource holds are given only where it holds both services."""
    if owner not in by_namespace or any(check["service"] not in by_namespace for check in checks):
        return False
    return all(check["action"].split(":", 1)[1] in {action.get("Name") for action
                                                    in by_namespace[check["service"]].get("Actions") or []}
               for check in checks if "action" in check)


def _model_names(models, namespace: str) -> set[str]:
    """What botocore's model of `namespace` calls its service; nothing for a namespace botocore has no model of."""
    try:
        return _service_names(models(namespace))
    except (OSError, ValueError, KeyError):
        # A namespace botocore has no model of names no service here.
        return set()


def _page_namespaces(sections: list[dict]) -> list[str]:
    """The services a vendored page can mean: those whose actions it names, in its sentences, its lists or its
    policies."""
    named = {code.split(":", 1)[0] for section in sections for each in _section_said(section)
             for code in each["code"] if ACTION_CODE_RE.match(code)}
    named |= {action.split(":", 1)[0] for section in sections for example in section.get("examples") or []
              for statement in example["statements"] for action in statement["actions"]}
    return sorted(named)


def _section_said(section: dict) -> list[dict]:
    """Each sentence of a vendored section: its paragraphs', its lists' leads' and their steps'."""
    return [each for block in section["blocks"]
            for each in [*(block.get("sentences") or []), *(block.get("lead") or []),
                         *(sentence for step in block.get("steps") or [] for sentence in step)]]


def text_of(sentences: list[dict]) -> str:
    """The sentences of a vendored paragraph, joined as the page gives them."""
    return " ".join(each["text"] for each in sentences)


def _service_names(model: dict) -> set[str]:
    """What botocore's `model` calls its service: its abbreviation and its full name."""
    metadata = model.get("metadata") or {}
    return {name for name in (metadata.get("serviceAbbreviation"), metadata.get("serviceFullName")) if name}


def _named_service(models, name: str, namespaces: list[str]) -> tuple[str, dict]:
    """The one of `namespaces` whose botocore model calls its service `name`, and that model."""
    named = []
    for namespace in namespaces:
        try:
            model = models(namespace)
        except (OSError, ValueError, KeyError):
            # A namespace botocore has no model of names no service here.
            continue
        if name in _service_names(model):
            named.append((namespace, model))
    if len(named) != 1:
        raise ValueError(f"botocore names {[namespace for namespace, _ in named]} {name}, not one service")
    return named[0]


def _operations_taking(model: dict, member: str) -> list[str]:
    """The operations of botocore's `model` whose request has the member `member`."""
    shapes = model.get("shapes") or {}
    return [name for name, operation in (model.get("operations") or {}).items()
            if member in (shapes.get((operation.get("input") or {}).get("shape"), {}).get("members") or {})]


def _member_members(model: dict, operation: str, member: str) -> set[str]:
    """The members of the structure the member `member` of `operation`'s request in botocore's `model` is."""
    shapes = model.get("shapes") or {}
    request = shapes.get(((model.get("operations") or {}).get(operation, {}).get("input") or {}).get("shape"), {})
    target = ((request.get("members") or {}).get(member) or {}).get("shape")
    return set((shapes.get(target, {}).get("members") or {}))


def _action_arn_formats(reference: dict) -> dict[str, list[str]]:
    """Each action of a namespace's reference, by its IAM name, with the ARN formats of the resources it is on."""
    by_type = {resource.get("Name"): resource.get("ARNFormats") or [] for resource in reference.get("Resources") or []}
    return {f"{reference.get('Name')}:{action.get('Name')}": sorted(
        {arn_format for each in action.get("Resources") or [] for arn_format in by_type.get(each["Name"], [])})
        for action in reference.get("Actions") or []}


def exporter_grants(documents: list[dict], source: dict, model: dict | None = None) -> dict[str, list[dict]]:
    """What a scraper's managed exporter needs the resource's policy to allow the scraper's service-linked role, by the
    request member naming the exporter, from the AMP user guide (`source`, `load_aps_kafka_exporter_access`): "Add an
    Amazon MSK cluster policy that allows the scraper's service-linked role the following actions", each "on the
    cluster", "on its topics" or "on its consumer groups". Each action, in the page's order, carries the one resource
    type, among those the reference gives it, whose ARN format the resource of its statement in the page's policy
    example fits, that format, and the member of the exporter's configuration in botocore's AMP model (`model`, unless
    given) it is decided for: the member the page names the cluster by ("provide a kafkaConfiguration with the
    clusterArn of the cluster") for the action on the cluster, and for the action on "its topics" the one member whose
    documentation says it "selects the Kafka topics to monitor". An action decided for such a selecting member also
    carries the one variable its format adds to the cluster's, which names what that member selects.

    An action the reference does not list, an example resource fitting no format of the action's types or several, a
    resource the page names that no member of the configuration selects or that several do, a configuration member the
    model does not have, or a format adding no variable to the cluster's or several, fails the generation: the sources
    no longer say one thing. None where the reference holds the namespace of none of the actions."""
    by_name = {document.get("Name"): document for document in documents}
    if not {grant["action"].split(":", 1)[0] for grant in source["access"]["grants"]} & by_name.keys():
        return {}
    if model is None:
        model = load_model(latest_model_dir(resolve_botocore_data(None)[0], "amp"))
    shapes = model["shapes"]
    exporter = source["exporter"]
    configurations = {spec["members"][exporter["member"]]["shape"] for spec in shapes.values()
                      if exporter["member"] in (spec.get("members") or {})}
    if len(configurations) != 1:
        raise ValueError(f"the AMP user guide names the exporter {exporter['member']}, which {len(configurations)} "
                         f"shapes of botocore's model hold, not one")
    members = shapes[next(iter(configurations))].get("members") or {}
    if exporter["clusterMember"] not in members:
        raise ValueError(f"the AMP user guide names the cluster {exporter['clusterMember']}, which botocore's "
                         f"{exporter['member']} does not have")
    resources = {statement["action"]: statement["resource"] for statement in source["policy"]}
    grants = []
    for grant in source["access"]["grants"]:
        namespace, name = grant["action"].split(":", 1)
        document = by_name.get(namespace)
        if document is None:
            raise ValueError(f"the AMP user guide lists {grant['action']}, whose service the reference does not hold")
        listed = _listed_action(document, namespace, grant["action"], "the AMP user guide's Kafka exporter page")
        on_types = {each["Name"] for each in listed.get("Resources") or []}
        fitting = [(resource.get("Name"), arn_format) for resource in document.get("Resources") or []
                   if resource.get("Name") in on_types for arn_format in resource.get("ARNFormats") or []
                   if _fits(resources[grant["action"]], arn_format)]
        if len(fitting) != 1:
            raise ValueError(f"the AMP user guide's policy gives {grant['action']} the resource "
                             f"{resources[grant['action']]}, which fits {len(fitting)} ARN formats of the types the "
                             f"reference gives it, not one")
        if grant["on"] == exporter["cluster"]:
            member = exporter["clusterMember"]
        else:
            selected = grant["on"].removeprefix("its ")
            selecting = re.compile(r"\bselects the (?:[A-Z]\w* )?" + re.escape(selected) + r" to monitor\b")
            named = [each for each, spec in members.items()
                     if selecting.search(_plain(spec.get("documentation") or ""))]
            if grant["on"] == selected or len(named) != 1:
                raise ValueError(f"the AMP user guide gives {grant['action']} on {grant['on']}, which "
                                 f"{len(named)} members of botocore's {exporter['member']} select, not one")
            member = named[0]
        grants.append({"action": f"{namespace}:{listed['Name']}", "type": fitting[0][0],
                       "arnFormat": fitting[0][1], "member": member})
    clusters = [each["arnFormat"] for each in grants if each["member"] == exporter["clusterMember"]]
    if len(clusters) != 1:
        raise ValueError(f"the AMP user guide gives {len(clusters)} actions on the cluster, not one")
    held = set(re.findall(r"\$\{(\w+)}", clusters[0]))
    for grant in grants:
        if grant["member"] == exporter["clusterMember"]:
            continue
        added = [variable for variable in re.findall(r"\$\{(\w+)}", grant["arnFormat"]) if variable not in held]
        if len(added) != 1 or not held <= set(re.findall(r"\$\{(\w+)}", grant["arnFormat"])):
            raise ValueError(f"the reference's format {grant['arnFormat']} for {grant['action']} adds {added} to the "
                             f"cluster's {clusters[0]}, not one variable")
        grant["name"] = added[0]
    return {exporter["member"]: grants}


def _reference_types(document: dict, action: str, origin: str) -> dict[str, str]:
    """The ARN format of each resource type the reference gives `action` of the document's namespace; an action the
    reference does not hold, which `origin` names, fails the generation."""
    namespace, name = action.split(":", 1)
    held = {each.get("Name"): each for each in document.get("Actions") or []}
    if namespace != document.get("Name") or name not in held:
        raise ValueError(f"{origin} names {action}, which the reference does not hold")
    formats = {each["Name"]: (each.get("ARNFormats") or [""])[0] for each in document.get("Resources") or []}
    return {each["Name"]: formats.get(each["Name"], "") for each in held[name].get("Resources") or []}


def resource_policy_actions(documents: list[dict], source: dict,
                            models: dict[str, dict] | None = None) -> dict[str, dict[str, list[str]]]:
    """The only actions a resource's own policy may allow, by the namespace and the reference's type of the resource,
    in the order the source lists them. From the Amazon Bedrock user guide (`source`, `BEDROCK_GUARDRAIL_POLICIES`):
    "Guardrails only supports the bedrock:ApplyGuardrail and bedrock:GetGuardrail actions in RBPs. For
    guardrail-profile resources, only ApplyGuardrail is supported." From botocore's documentation of a request member
    naming the action an operation grants, where it closes the list (`GRANTABLE_RE`: Signer's AddProfilePermission):
    those of the one type the reference gives the operation's own action. botocore's model of each client is read once
    (`models` by client, botocore's own unless given). A policy's action the reference does not hold, or a guide's
    action it does not check on the type, fails the generation; a namespace the reference does not hold gives none."""
    found: dict[str, dict[str, list[str]]] = {}
    by_name = {document.get("Name"): document for document in documents}
    for policy in source["policies"]:
        document = by_name.get(policy["actions"][0].split(":", 1)[0])
        if document is None:
            continue
        for action in policy["actions"]:
            if policy["type"] not in _reference_types(document, action, "the Amazon Bedrock user guide"):
                raise ValueError(f"the Amazon Bedrock user guide gives a {policy['type']}'s policy {action}, which "
                                 f"the reference does not check on one")
        found.setdefault(document["Name"], {})[policy["type"]] = list(policy["actions"])
    loaded: dict[str, dict | None] = {}
    data = None if models is not None else resolve_botocore_data(None)[0]
    for document in documents:
        namespace = document.get("Name")
        for operation in document.get("Operations") or []:
            name = operation.get("Name")
            for shapes, spec in _client_requests(namespace, operation, models, loaded, data):
                for held in shapes[spec["input"]["shape"]].get("members", {}).values():
                    listed = GRANTABLE_RE.search(held.get("documentation") or "")
                    if listed is None:
                        continue
                    origin = f"botocore's documentation of {namespace}:{name}"
                    actions = GRANTABLE_ITEM_RE.findall(held["documentation"][listed.end():].split("</ul>", 1)[0])
                    if not actions or len(set(actions)) != len(actions):
                        raise ValueError(f"{origin} lists {actions} as the actions it grants, not each once")
                    for action in actions:
                        _reference_types(document, action, origin)
                    types = sorted(_reference_types(document, f"{namespace}:{name}", origin))
                    if len(types) != 1 or found.get(namespace, {}).get(types[0], actions) != actions:
                        raise ValueError(f"{origin} grants {actions} on {types}, not on one type given them once")
                    found.setdefault(namespace, {})[types[0]] = actions
    return {namespace: dict(sorted(types.items())) for namespace, types in sorted(found.items())}


def broker_actions(documents: list[dict], source: dict) -> dict[str, dict[str, dict[str, str]]]:
    """What a message broker checks for a client's request, by its namespace and the MQTT request (`CONNECT`,
    `PUBLISH`, `SUBSCRIBE`), a flag of a message published (`RETAIN`), or a message's delivery (`delivery`), as the
    AWS IoT Core developer guide says (`source`, `load_iot_broker_permissions`): the action, and the resource it is
    checked on, the one variable of the reference's ARN format of the action's one resource type standing for the
    client ID, the topic or the topic filter (`topic/${TopicName}`). An action the reference does not hold or gives
    another shape fails the generation; a namespace it does not hold gives none."""
    by_name = {document.get("Name"): document for document in documents}
    found: dict[str, dict[str, dict[str, str]]] = {}
    for entry in source["actions"]:
        namespace = entry["action"].split(":", 1)[0]
        if namespace not in by_name:
            continue
        formats = list(_reference_types(by_name[namespace], entry["action"],
                                        "the AWS IoT Core developer guide").values())
        resource = formats[0].split(":", 5)[-1] if len(formats) == 1 else ""
        if BROKER_RESOURCE_RE.fullmatch(resource) is None:
            raise ValueError(f"the reference gives {entry['action']}, which the AWS IoT Core developer guide says the "
                             f"broker checks, the resources {formats}, not one named by one variable")
        found.setdefault(namespace, {})[entry.get("request") or entry.get("flag") or "delivery"] = {
            "action": entry["action"], "resource": resource}
    return {namespace: dict(sorted(checks.items())) for namespace, checks in sorted(found.items())}


def graphql_invocation(documents: list[dict], source: dict) -> dict:
    """What a query of a GraphQL API is checked for, as the policies the AWS AppSync developer guide gives its caller
    have it (`source`, `load_appsync_graphql_permissions`): their one `action`, allowed on all of an API or on the
    fields of a root type ("you can do this for the root Query, Mutation, and Subscription fields"). Every resource of
    theirs is all of an API's or a field's, by the reference's ARN formats of the action's types; one that is neither,
    a second action, or policies naming no field or no whole API fail the generation. Empty where the documents hold
    another service alone."""
    actions = {action for policy in source["policies"] for action in policy["actions"]}
    if len(actions) != 1:
        raise ValueError(f"the AWS AppSync developer guide gives a caller of a GraphQL API the actions "
                         f"{sorted(actions)}, not one")
    action = actions.pop()
    document = next((each for each in documents if each.get("Name") == action.split(":", 1)[0]), None)
    if document is None:
        return {}
    formats = _reference_types(document, action, "the AWS AppSync developer guide")
    if set(formats) != {"field", "graphqlapi"}:
        raise ValueError(f"the reference puts {action} on {sorted(formats)}, not on a GraphQL API and its fields")
    resources = [resource for policy in source["policies"] for resource in policy["resources"]]
    fields = [resource for resource in resources if _fits(resource, formats["field"])]
    others = [resource for resource in resources if resource not in fields]
    if not fields or not others or not all(_fits(resource, formats["graphqlapi"] + "/*") for resource in others):
        raise ValueError(f"the AWS AppSync developer guide allows {action} on {resources}, not each a GraphQL API's "
                         f"everything or a field of it")
    return {"action": action}


def client_actions(documents: list[dict]) -> dict[str, dict[str, str]]:
    """The action a client of a type of resource is checked for where no operation of an API is called, by namespace and
    the reference's type: the only action the reference puts on the type that none of its operations needs, such as
    lambda:InvokeWebFunctionEndpoint for a request to a web function's endpoint. A type with several such actions is
    left out, since the reference does not say which a request needs, and so is a namespace with no operations."""
    needed = {f"{entry.get('Service')}:{entry.get('Name')}" for document in documents
              for operation in document.get("Operations") or [] for entry in operation.get("AuthorizedActions") or []}
    found = {}
    for document in documents:
        if not document.get("Operations"):
            continue
        by_type: dict[str, list[str]] = {}
        for action in document.get("Actions") or []:
            name = f"{document['Name']}:{action['Name']}"
            if name not in needed:
                for resource in action.get("Resources") or []:
                    by_type.setdefault(resource["Name"], []).append(name)
        only = {kind: actions[0] for kind, actions in sorted(by_type.items()) if len(actions) == 1}
        if only:
            found[document["Name"]] = only
    return dict(sorted(found.items()))


def published_flag_companions(documents: list[dict], source: dict | None,
                              models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The action a request publishing a message with a flag set needs beside its own, as the AWS IoT Core developer
    guide says ("Represents the permission to publish an MQTT message with the RETAIN flag set", `source`,
    `load_iot_broker_permissions`): an operation of the action the broker checks for a PUBLISH, whose request in
    botocore's model of its client (`models` by client, botocore's own unless given) has a boolean member documented as
    setting that flag ("whether to set the RETAIN flag when the message is published"), needs the flag's action where
    the member is true, on the operation's own resources."""
    found: dict[str, dict[str, list[dict]]] = {}
    checks = broker_actions(documents, source) if source is not None else {}
    data = None if models is not None else resolve_botocore_data(None)[0]
    for document in documents:
        namespace = document.get("Name")
        flags = {entry["flag"]: entry["action"] for entry in (source or {}).get("actions", [])
                 if "flag" in entry and entry["action"].startswith(f"{namespace}:")}
        published = checks.get(namespace, {}).get("PUBLISH", {}).get("action")
        actions = {reference.get("Name"): reference for reference in document.get("Actions") or []}
        for operation in document.get("Operations") or [] if flags else []:
            name = operation.get("Name")
            if f"{namespace}:{name}" != published:
                continue
            for flag, action in flags.items():
                members = {("?" + held.get("locationName", member) if held.get("location") == "querystring" else member,
                            held.get("location") in (None, "querystring"))
                           for shapes, spec in _client_requests(namespace, operation, models, {}, data)
                           for member, held in shapes[spec["input"]["shape"]].get("members", {}).items()
                           if shapes[held["shape"]]["type"] == "boolean"
                           and f"whether to set the {flag} flag" in _plain(held.get("documentation") or "")}
                types, own = _own_types(actions, action.split(":", 1)[1], name)
                if len(members) != 1 or not all(read for _, read in members) or not own or types != own:
                    raise ValueError(f"botocore gives {namespace}:{name} the members {sorted(members)} for the {flag} "
                                     f"flag, which {action} is needed for on {types}: not one, on its own resources")
                found.setdefault(namespace, {}).setdefault(name, []).append(
                    {"action": action, "member": next(iter(members))[0], "values": ["true"],
                     "callerPolicyWhenChained": False})
        if flags and namespace not in found:
            raise ValueError(f"the reference lists no operation {published}, whose request sets the flags "
                             f"{sorted(flags)} the AWS IoT Core developer guide says the broker checks")
    return found


DATA_API = "redshift-data"
# How botocore documents each choice of temporary credentials of a Data API operation: what the request names, then the
# operation the caller must be allowed to call.
CREDENTIAL_CHOICE_RE = re.compile(r"When connecting to [^.,]+, specify the (?P<named>[^.]+)\.(?:(?!When connecting to ).)*?"
                                  r"permission to call the (?P<operation>[a-z-]+:[A-Za-z]+) operation is required\.")


def cluster_policy_refusals(documents: list[dict], source: dict, model: dict | None = None) -> dict[str, list[dict]]:
    """The clusters whose policy may not allow actions of a namespace, by the namespace of the cluster's ARN, from the
    AMP user guide (`source`, `load_aps_kafka_exporter_access`): "Serverless clusters do not accept cluster policies
    with kafka-cluster actions". The clusters are the one value of an enumeration of botocore's model of the service
    the page's cluster ARN names (`model`, unless given) that their words spell, letter case aside, with the
    enumeration's name; the namespace is one the reference holds. A namespace the reference does not hold, or words
    spelling no value of the model's enumerations or one of several, fails the generation. None where the reference
    holds neither the namespace nor that of the cluster's ARN."""
    by_name = {document.get("Name"): document for document in documents}
    refused = source["refused"]
    clusters = [statement["resource"] for statement in source["policy"]
                if statement["action"] in {grant["action"] for grant in source["access"]["grants"]
                                           if grant["on"] == source["exporter"]["cluster"]}]
    if len(clusters) != 1:
        raise ValueError(f"the AMP user guide's policy gives {len(clusters)} cluster ARNs, not one")
    namespace = clusters[0].split(":")[2]
    if refused["namespace"] not in by_name and namespace not in by_name:
        return {}
    if refused["namespace"] not in by_name:
        raise ValueError(f"the AMP user guide refuses cluster policies with {refused['namespace']} actions, a "
                         f"namespace the reference does not hold")
    if model is None:
        model = load_model(latest_model_dir(resolve_botocore_data(None)[0], namespace))
    spelled = [(name, value) for name, spec in model["shapes"].items() if spec.get("type") == "string"
               for value in spec.get("enum") or [] if value.lower() == refused["clusters"].lower()]
    if len(spelled) != 1:
        raise ValueError(f"the AMP user guide refuses cluster policies on {refused['clusters']} clusters, which "
                         f"{len(spelled)} values of botocore's {namespace} enumerations spell, not one")
    return {namespace: [{"shape": spelled[0][0], "value": spelled[0][1], "namespace": refused["namespace"]}]}


def credential_operations(documents: list[dict], model: dict | None = None) -> dict[str, dict[str, list[dict]]]:
    """The operation whose permission a call needs for the temporary credentials it connects with, by the members of its
    request naming what it connects to and as whom, as botocore's model of the Redshift Data API (`model`, unless given)
    documents each of its operations: "When connecting to a cluster as a database user, specify the cluster identifier,
    the database name, and the database user name. Also, permission to call the redshift:GetClusterCredentials operation
    is required." A name the sentence gives is the member whose own documentation opens with it, "The database user
    name" or "The name of the database". A member every one of an operation's choices names tells none apart and is left out. A choice this does not
    read, or an operation the reference does not hold, fails the generation. None where the reference does not hold the
    Data API."""
    by_name = {document.get("Name"): document for document in documents}
    if DATA_API not in by_name:
        return {}
    if model is None:
        model = load_model(latest_model_dir(resolve_botocore_data(None)[0], DATA_API))
    held = {f"{name}:{operation.get('Name')}" for name, document in by_name.items()
            for operation in document.get("Operations") or []}
    found: dict[str, list[dict]] = {}
    for name, operation in sorted(model["operations"].items()):
        documentation = _plain(operation.get("documentation") or "")
        choices = [(match["named"], match["operation"]) for match in CREDENTIAL_CHOICE_RE.finditer(documentation)]
        if not choices:
            continue
        members = model["shapes"][operation["input"]["shape"]]["members"]
        opening = {member: _plain(spec.get("documentation") or "") for member, spec in members.items()}
        read = []
        for named, needed in choices:
            chosen = set()
            for each in re.split(r",? and (?:the )?|, (?:the )?", named):
                thing = re.sub(r" name$", "", each)
                fits = [member for member, words in opening.items()
                        if re.match(rf"The (?:\w+ )?{re.escape(each)}\b|The name of the {re.escape(thing)}\b", words)]
                if len(fits) != 1:
                    raise ValueError(f"botocore documents {DATA_API}:{name} by {each!r}, which opens the documentation "
                                     f"of {fits}, not of one of its members")
                chosen.add(fits[0])
            if needed.split(":")[0] in by_name and needed not in held:
                raise ValueError(f"botocore has {DATA_API}:{name} need {needed}, no operation of the reference")
            read.append((chosen, needed))
        shared = set.intersection(*(chosen for chosen, _ in read)) if len(read) > 1 else set()
        entries = [{"members": sorted(chosen - shared), "operation": needed} for chosen, needed in read]
        if not all(entry["members"] for entry in entries) \
                or len({tuple(entry["members"]) for entry in entries}) != len(entries):
            raise ValueError(f"botocore documents {DATA_API}:{name} by {entries}, which its members do not tell apart")
        found[name] = sorted(entries, key=lambda entry: entry["members"])
    if not found:
        raise ValueError(f"botocore documents no {DATA_API} operation by the credentials it connects with")
    return {DATA_API: found}


def web_socket_connections(document: dict, used: str, websocket: dict) -> dict:
    """The action the WebSocket page says controls access to the @connections API ("ManageConnections controls access
    to the @connections API"), listed by the reference, and the ARN format it is checked on: the one format of the
    resources the reference puts it on, which must be one of the formats of the resources `used`, the action invoking
    a REST API, is on ("The @connections API uses the same ARN format as REST APIs"), and which the page's own format
    of the @connections API fits segment for segment (`{api-id}/{stage-name}/POST/@connections` in
    `${ApiId}/${Stage}/${Method}/${ApiSpecificResourcePath}`), its partition, Region and account in their places.
    Anything else fails the generation."""
    namespace = document["Name"]
    added = websocket["actions"]["added"]
    types = {listed.get("Name"): {resource.get("Name") for resource in listed.get("Resources") or []}
             for listed in document.get("Actions") or []}
    if added not in types:
        raise ValueError(f"the WebSocket page says {namespace}:{added} controls access to the @connections API, which "
                         f"the reference does not list")
    formats = {resource.get("Name"): resource.get("ARNFormats") or [] for resource in document.get("Resources") or []}
    on = sorted({arn_format for name in types[added] for arn_format in formats.get(name, [])})
    of_rest = {arn_format for name in types.get(used, set()) for arn_format in formats.get(name, [])}
    if len(on) != 1 or on[0] not in of_rest:
        raise ValueError(f"the reference puts {namespace}:{added} on the ARN formats {on}, not one of "
                         f"{namespace}:{used}'s, which the WebSocket page says the @connections API shares with REST "
                         f"APIs")
    reference = on[0].split(":", 5)
    written = websocket["connectionsFormat"]["format"]
    parts = written.split(":", 5)
    placeholder = re.compile(r"\{[a-z]+(?:-[a-z]+)*}")
    if reference[:5] != ["arn", "${Partition}", namespace, "${Region}", "${Account}"] or len(parts) != 6 \
            or parts[0] != "arn" or parts[2] != namespace or not placeholder.fullmatch(parts[3]) \
            or not placeholder.fullmatch(parts[4]):
        raise ValueError(f"the WebSocket page gives the @connections API the ARN format {written}, and the reference "
                         f"{on[0]}, not both of {namespace} with a partition, Region and account in their places")
    page_segments, reference_segments = parts[5].split("/"), reference[5].split("/")
    if len(page_segments) != len(reference_segments) \
            or not all(re.fullmatch(r"\$\{[A-Za-z]+}", segment) for segment in reference_segments) \
            or not all(re.fullmatch(r"\{[a-z]+(?:-[a-z]+)*}|[@A-Za-z][A-Za-z]*", segment) for segment in page_segments):
        raise ValueError(f"the WebSocket page's ARN format of the @connections API, {written}, does not fit the "
                         f"reference's {on[0]} segment for segment")
    return {"action": f"{namespace}:{added}", "resource": on[0]}


def load_auth_token_permissions(source: Path = AUTH_TOKEN_PERMISSIONS) -> dict | None:
    """The vendored ElastiCache, MemoryDB, RDS and Aurora DSQL guides' IAM authentication token permissions, none when
    the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def load_bearer_token_permissions(source: Path = BEARER_TOKEN_PERMISSIONS) -> dict | None:
    """The vendored Amazon Bedrock guide's API key permissions, none when the file is missing."""
    return json.loads(source.read_text(encoding="utf-8")) if source.exists() else None


def bearer_tokens(documents: list[dict], source: dict | None) -> dict[str, dict]:
    """What a call made with a bearer token of each namespace is checked for, from the Amazon Bedrock guide
    (`source`, `load_bearer_token_permissions`): the action controlling the use of a key and its condition key, as the
    page pairs them ("Use bedrock:bearerTokenType with bedrock:CallWithBearerToken"), both as the Service Reference
    spells them, and the value that key takes for a short-term key and for a long-term one ("SHORT_TERM - Specifies
    short-term Amazon Bedrock API keys in the condition"). The reference has to list the action for its namespace and
    the key among that action's condition keys; anything else fails the generation, as the page no longer says one
    thing."""
    if not source:
        return {}
    documents_by_name = {document.get("Name"): document for document in documents}
    tokens: dict[str, dict] = {}
    for entry in source["bearerTokens"]:
        terms = {value["term"]: value["value"] for value in entry["values"]}
        if sorted(terms) != ["long-term", "short-term"]:
            raise ValueError(f"{entry['page']} gives the values of its condition keys for {sorted(terms)}, not for "
                             f"short-term and long-term keys")
        for pair in entry["pairs"]:
            namespace = pair["action"].split(":", 1)[0]
            document = documents_by_name.get(namespace)
            if document is None:
                raise ValueError(f"{entry['page']} names {pair['action']}, but the reference gives no document for "
                                 f"{namespace}")
            listed = _listed_action(document, namespace, pair["action"], entry["page"])
            keys = [key for key in listed.get("ActionConditionKeys") or []
                    if key.lower() == pair["conditionKey"].lower()]
            if len(keys) != 1:
                raise ValueError(f"{entry['page']} pairs {pair['action']} with {pair['conditionKey']}, which the "
                                 f"reference does not list among its condition keys")
            if namespace in tokens:
                raise ValueError(f"the bearer token pages name an action for {namespace} twice")
            tokens[namespace] = {"action": f"{namespace}:{listed['Name']}", "conditionKey": keys[0],
                                 "longTerm": terms["long-term"], "shortTerm": terms["short-term"]}
    return dict(sorted(tokens.items()))



def load_codeartifact_permissions(source: Path = CODEARTIFACT_PERMISSIONS) -> dict:
    """The vendored AWS CodeArtifact guide's permissions. A missing file fails the generation rather than leaving out
    the actions a package manager's requests are checked for."""
    return json.loads(source.read_text(encoding="utf-8"))


def package_endpoints(documents: list[dict], source: dict,
                      formats: dict[str, list[str]] | None = None) -> dict[str, dict]:
    """What a package manager's requests to a repository's endpoint are checked for, from the AWS CodeArtifact guide's
    pages (`source`, `load_codeartifact_permissions`), each action on the one resource type the reference gives it
    unless a page names another of its types.

    A read (`read`) needs each action the permissions reference says is "Required to read from a repository using a
    package manager client", as the Service Reference spells it, on its one resource type, one of whose ARN formats
    each of the row's resources has to fit whole (`_fits`). A publish (`publish`) needs the action the repository
    policies page says "is used to control permission to publish new versions of a package", on the resource it says
    ("The resource used with this action must be a package"), which has to be the action's one type and one the
    reference's row saying the action is "Required to publish a package version to a repository" fits. A publish of a
    format's package versions (`formatPublish`) needs beside it each action the page's list after "To grant permission
    to publish Maven and NuGet package versions, add the following permissions in addition to
    codeartifact:PublishPackageVersion" gives the format, on the resource type the item names ("NuGet:
    codeartifact:ReadFromRepository and specify the repository resource") or else the action's one. Adding or
    removing a format's tags (`tagChange`) needs each action a row says is required "to add or remove npm tags from npm
    package versions", on its one type; the same sentence's "Required to publish Maven package versions" has to be
    given the format by the list too. A format is botocore's name of it (`formats` by namespace, `PackageFormat` in its
    model unless given), the page's word matching it but for letter case.

    Anything else, an action the reference does not list, a resource type the pages name otherwise or a format botocore
    does not name fails the generation: the pages no longer say one thing. A namespace the reference given has no
    document for is left out, as `required_together` leaves it, for a reference of some namespaces only; the whole
    reference has CodeArtifact's, and `--check` refuses a file without the section."""
    documents_by_name = {document.get("Name"): document for document in documents}
    reference_page = source["_source"]["pages"][-1]
    policies_page = source["_source"]["pages"][1]
    rows = [(row, permission) for row in source["permissionsReference"] for permission in row["permissions"]]
    said = [(row, permission) for row, permission in rows
            if any(PACKAGE_READ_RE.match(sentence) for sentence in permission["sentences"])]
    if not said:
        raise ValueError(f"{reference_page} says no action is required to read from a repository using a package "
                         f"manager client: its layout changed")
    endpoints: dict[str, dict] = {}
    for row, permission in said:
        namespace = permission["action"].split(":", 1)[0]
        document = documents_by_name.get(namespace)
        if document is None:
            continue
        entry = _package_check(document, namespace, permission["action"], row["resources"], reference_page,
                               "is required to read from a repository")
        reads = endpoints.setdefault(namespace, {}).setdefault("read", [])
        if entry not in reads:
            reads.append(entry)
    publishing = source["publishPermissions"]
    namespace = publishing["action"].split(":", 1)[0]
    document = documents_by_name.get(namespace)
    if document is not None:
        known = formats.get(namespace, []) if formats is not None else package_formats(namespace)
        endpoints.setdefault(namespace, {}).update(
            _package_publishes(document, namespace, publishing, rows, policies_page, reference_page, known))
    for namespace, entry in endpoints.items():
        if "read" not in entry:
            raise ValueError(f"{policies_page} says what a publish of {namespace} needs, but {reference_page} says no "
                             f"action of it is required to read from a repository: the pages no longer say one thing")
        entry["read"].sort(key=lambda check: check["action"])
    return {namespace: endpoints[namespace] for namespace in sorted(endpoints)}


def _package_check(document: dict, namespace: str, action: str, resources: list[str], page: str,
                   required: str) -> dict:
    """The check of `action` on the one resource type the reference gives it, one of whose ARN formats each of
    `resources`, a row's, fits whole; `required` says in the error what the row says the action is required for."""
    listed = _listed_action(document, namespace, action, page)
    types = [resource["Name"] for resource in listed.get("Resources") or []]
    if len(types) != 1:
        raise ValueError(f"{page} says {action} {required}, but the reference gives it {len(types)} resource types, "
                         f"not one")
    formats = [arn for resource in document.get("Resources") or [] if resource.get("Name") == types[0]
               for arn in resource.get("ARNFormats") or []]
    if not all(any(_fits(arn, arn_format) for arn_format in formats) for arn in resources):
        raise ValueError(f"{page} gives {action} the resources {resources}, which the reference's {types[0]} formats "
                         f"{formats} do not name")
    return {"action": f"{namespace}:{listed['Name']}", "resourceType": types[0]}


def _package_publishes(document: dict, namespace: str, publishing: dict, rows: list[tuple[dict, dict]],
                       policies_page: str, reference_page: str, known: list[str]) -> dict:
    """The `publish`, `formatPublish` and `tagChange` checks of `namespace`, as `package_endpoints` says."""
    action = publishing["action"]
    published = [row for row, permission in rows if permission["action"] == action
                 and any(PACKAGE_PUBLISH_RE.match(sentence) for sentence in permission["sentences"])]
    if not published:
        raise ValueError(f"{reference_page} says {action} is required to publish no package version, which "
                         f"{policies_page} says it controls: the pages no longer say one thing")
    publish = [_package_check(document, namespace, action, row["resources"], reference_page,
                              "is required to publish a package version") for row in published][:1]
    if publish[0]["resourceType"] != publishing["resource"]:
        raise ValueError(f"{policies_page} says {action} is checked on a {publishing['resource']}, but the reference "
                         f"gives it {publish[0]['resourceType']}")
    lead = PUBLISH_FORMATS_LEAD_RE.match(publishing["formats"]["lead"])
    items = publishing["formats"]["permissions"]
    if lead is None or lead.group("action") != action:
        raise ValueError(f"{policies_page} leads what a format's publish needs with "
                         f"'{publishing['formats']['lead']}', not in addition to {action}: its layout changed")
    led = sorted(_package_format(word, known, policies_page) for word in re.split(r",? and |, ", lead.group("formats")))
    if led != sorted({_package_format(item["format"], known, policies_page) for item in items}):
        raise ValueError(f"{policies_page} leads the permissions of the formats {led}, but lists those of "
                         f"{[item['format'] for item in items]}: the pages no longer say one thing")
    format_publish: dict[str, list[dict]] = {}
    for item in items:
        if item["action"].split(":", 1)[0] != namespace:
            raise ValueError(f"{policies_page} says a {item['format']} publish needs {item['action']}, an action of "
                             f"another namespace than {action}'s")
        listed = _listed_action(document, namespace, item["action"], policies_page)
        types = [resource["Name"] for resource in listed.get("Resources") or []]
        if item.get("resource", types[0] if len(types) == 1 else None) not in types:
            raise ValueError(f"{policies_page} says a {item['format']} publish needs {item['action']} on "
                             f"{item.get('resource', 'its one resource type')}, but the reference gives it {types}")
        checks = format_publish.setdefault(_package_format(item["format"], known, policies_page), [])
        check = {"action": f"{namespace}:{listed['Name']}", "resourceType": item.get("resource", types[0])}
        if check not in checks:
            checks.append(check)
    tag_change: dict[str, list[dict]] = {}
    for row, permission in rows:
        for sentence in permission["sentences"]:
            match = PACKAGE_METADATA_RE.match(sentence)
            if match is None or permission["action"].split(":", 1)[0] != namespace:
                continue
            check = _package_check(document, namespace, permission["action"], row["resources"], reference_page,
                                   "is required to add or remove tags")
            if check["action"] not in [given["action"] for given in format_publish.get(
                    _package_format(match.group("publish"), known, reference_page), [])]:
                raise ValueError(f"{reference_page} says {permission['action']} is required to publish "
                                 f"{match.group('publish')} package versions, which {policies_page} does not say: the "
                                 f"pages no longer say one thing")
            checks = tag_change.setdefault(_package_format(match.group("tags"), known, reference_page), [])
            if check not in checks:
                checks.append(check)
    if not tag_change:
        raise ValueError(f"{reference_page} says no action is required to add or remove a format's tags: its layout "
                         f"changed")
    return {"publish": publish,
            "formatPublish": {name: sorted(checks, key=lambda check: check["action"])
                              for name, checks in sorted(format_publish.items())},
            "tagChange": {name: sorted(checks, key=lambda check: check["action"])
                          for name, checks in sorted(tag_change.items())}}


def _package_format(word: str, known: list[str], page: str) -> str:
    """botocore's name of the package format a page's `word` names, letter case aside."""
    named = [name for name in known if name.lower() == word.lower()]
    if len(named) != 1:
        raise ValueError(f"{page} names the package format {word}, which botocore's {sorted(known)} does not")
    return named[0]


def package_formats(namespace: str) -> list[str]:
    """The package formats botocore's model of the namespace names (`PackageFormat`), none for a namespace with none."""
    data, _ = resolve_botocore_data(None)
    return list(load_model(latest_model_dir(data, namespace))["shapes"].get("PackageFormat", {}).get("enum") or [])


def load_required_together_permissions(source: Path = REQUIRED_TOGETHER_PERMISSIONS) -> dict:
    """The vendored user guides' permissions an operation needs together. A missing file fails the generation rather
    than leaving out the actions it gives: GetAuthorizationToken would then issue a token on CodeArtifact's action
    alone."""
    return json.loads(source.read_text(encoding="utf-8"))


def request_placements(namespace: str) -> dict[str, dict[str, str]]:
    """Each member of each operation's request in botocore's model of the namespace, as the request carries it: `?` and
    the query parameter's name for one in the query string, `^` and the header's name for one in a header, `/` and the
    label for one in the URI's path, and its own name for one in the body."""
    marks = {"querystring": "?", "header": "^", "uri": "/"}
    return {name: {member: marks[shape["location"]] + shape.get("locationName", member)
                   if shape.get("location") in marks else member
                   for member, shape in members.items()}
            for name, members in _member_shapes(namespace, "input").items()}


def required_together(documents: list[dict], source: dict | None,
                      placements: dict[str, dict[str, dict[str, str]]] | None = None
                      ) -> dict[str, dict[str, list[dict]]]:
    """The actions every request of an operation needs beside its own, from the user guides' sentences saying two
    permissions are required to call it (`source`, `load_required_together_permissions`): "Both the
    sts:GetServiceBearerToken and the codeartifact:GetAuthorizationToken permissions are required to call the
    CodeArtifact GetAuthorizationToken API". The operation's own action is the one of its name, which the reference
    lists, and lists among the operation's actions where it lists any; the other is a companion every request needs,
    checked on `*`, as the reference gives it no resource type. Each of its condition keys the request carries is read
    from the member of the operation's request whose name is the key's (`placements` by namespace, `request_placements`
    unless given), as the request carries it, or else is the one value the `StringEquals` of every example statement
    granting the action and naming the key gives it. Sentences of one operation naming other actions, an operation the
    reference does not list or lists without the action of its name, or a companion the reference does not list or
    gives a resource type, fail the generation: the pages no longer say one thing."""
    if not source:
        return {}
    from regen_iam_request_resources import stem
    documents_by_name = {document.get("Name"): document for document in documents}
    named: dict[tuple[str, str], tuple[set[str], str]] = {}
    for entry in source["requiredTogether"]:
        own = [action for action in entry["actions"] if action.split(":", 1)[1] == entry["operation"]]
        if len(own) != 1:
            raise ValueError(f"{entry['page']} says {entry['actions']} are required to call {entry['operation']}, "
                             f"not one action of its name and one beside it")
        key = (own[0].split(":", 1)[0], entry["operation"])
        actions = set(entry["actions"]) - set(own)
        if key in named and named[key][0] != actions:
            raise ValueError(f"the pages say {entry['operation']} needs {sorted(named[key][0])} and "
                             f"{sorted(actions)} beside its own action")
        named[key] = (actions, entry["page"])
    found: dict[str, dict[str, list[dict]]] = {}
    for (namespace, name), (actions, page) in sorted(named.items()):
        document = documents_by_name.get(namespace)
        if document is None:
            continue
        operation = {each.get("Name"): each for each in document.get("Operations") or []}.get(name)
        authorized = [] if operation is None else _authorized_actions(namespace, operation)
        if operation is None or name not in {action.get("Name") for action in document.get("Actions") or []} \
                or authorized and (namespace, name) not in authorized:
            raise ValueError(f"{page} says {name} needs {sorted(actions)}, but the reference lists no {namespace} "
                             f"operation {name} authorized as {namespace}:{name}")
        members = (placements.get(namespace) or {} if placements is not None
                   else request_placements(namespace)).get(name, {})
        for action in sorted(actions):
            other = documents_by_name.get(action.split(":", 1)[0])
            if other is None:
                raise ValueError(f"{page} names {action}, but the reference gives no document for its namespace")
            listed = _listed_action(other, action.split(":", 1)[0], action, page)
            if listed.get("Resources"):
                raise ValueError(f"{page} names {action}, which the reference gives a resource type the page does "
                                 f"not say the request names")
            keys = {}
            for condition_key in listed.get("ActionConditionKeys") or []:
                same = [member for member in sorted(members) if stem(member) == stem(condition_key.split(":", 1)[1])]
                if len(same) == 1:
                    keys[condition_key] = {"member": members[same[0]]}
                    continue
                given = {json.dumps(example["condition"]["StringEquals"][condition_key])
                         for example in source.get("examples") or [] if example["action"] == action
                         and condition_key in ((example.get("condition") or {}).get("StringEquals") or {})}
                values = [json.loads(value) for value in given]
                if len(values) == 1 and isinstance(values[0], str):
                    keys[condition_key] = {"value": values[0]}
            found.setdefault(namespace, {}).setdefault(name, []).append(
                {"action": f"{action.split(':', 1)[0]}:{listed['Name']}", "always": True, "anyResource": True,
                 "keys": keys, "callerPolicyWhenChained": False})
    return found

def load_bedrock_permissions(source: Path) -> dict:
    """A vendored Amazon Bedrock permissions source: its reranking permissions (`BEDROCK_RERANKING_PERMISSIONS`), its
    organization and project scope permissions (`BEDROCK_SCOPE_PERMISSIONS`) or its prompt permissions
    (`BEDROCK_PROMPT_PERMISSIONS`). A missing file fails the generation rather than leaving out the actions it
    gives."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_guide_permissions(source: Path = GUIDE_PERMISSIONS) -> dict:
    """The vendored user guides' lists of actions and sentences authorizing one (`GUIDE_PERMISSIONS`). A missing file
    fails the generation rather than leaving out the actions they give."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_cli_examples(source: Path = CLI_EXAMPLES) -> dict:
    """The vendored examples' requests (`CLI_EXAMPLES`). A missing file fails the generation rather than leaving out
    the resources they show a guide's deeds are of."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_refusals(source: Path) -> dict:
    """A vendored guide's requests refused for a permission (`INSTANCE_SCHEDULER_PERMISSIONS`). A missing file fails
    the generation rather than leaving out the actions it gives."""
    return json.loads(source.read_text(encoding="utf-8"))


def load_apigateway_source(source: Path) -> dict:
    """A vendored Amazon API Gateway source: what its pages say of the actions an operation needs beside its route's
    method (`APIGATEWAY_AUTHORIZATION`), or how its requests name what they change (`APIGATEWAY_ROLES`). A missing
    file fails the generation rather than leaving out the actions it binds."""
    return json.loads(source.read_text(encoding="utf-8"))


def _client_model(client: str, models: dict[str, dict] | None) -> dict:
    """botocore's model of the SDK client, from `models` where given."""
    if models is not None:
        return models[client]
    data, _ = resolve_botocore_data(None)
    return load_model(latest_model_dir(data, client))


def _request_path_holds(model: dict, operation: str, path: str) -> bool:
    """Whether the operation's request in `model` has a string member at `path`, `*` stepping into a list's elements."""
    shape = model["shapes"].get((model["operations"].get(operation) or {}).get("input", {}).get("shape", ""), {})
    for step in path.split("."):
        if step == "*":
            if shape.get("type") != "list":
                return False
            shape = model["shapes"][shape["member"]["shape"]]
            continue
        member = (shape.get("members") or {}).get(step) if shape.get("type") == "structure" else None
        if member is None or member.get("location"):
            return False
        shape = model["shapes"][member["shape"]]
    return shape.get("type") == "string"


def _request_label_holds(model: dict, operation: str, label: str) -> bool:
    """Whether the operation's request in `model` gives the label `label` of its URI a string member."""
    found = model["operations"].get(operation) or {}
    shape = model["shapes"].get(found.get("input", {}).get("shape", ""), {})
    template = found.get("http", {}).get("requestUri", "").split("?", 1)[0]
    return re.search(r"\{" + re.escape(label) + r"\+?\}", template) is not None and any(
        member.get("location") == "uri" and member.get("locationName", name) == label
        and model["shapes"].get(member["shape"], {}).get("type") == "string"
        for name, member in (shape.get("members") or {}).items())


def _uri_labels(template: str, path: str) -> dict[str, str] | None:
    """The labels of botocore's request URI `template` a guide's storage `path` gives values, by label; a label the path
    leaves a variable stays one. None for a path the template does not take."""
    ours, theirs = template.split("?", 1)[0].strip("/").split("/"), path.strip("/").split("/")
    if len(ours) != len(theirs):
        return None
    labels = {}
    for template_step, path_step in zip(ours, theirs):
        label = re.fullmatch(r"\{([A-Za-z][A-Za-z0-9]*)\+?\}", template_step)
        if label is None:
            if template_step != path_step:
                return None
        elif path_step != "{" + label.group(1) + "}":
            if path_step.startswith("{"):
                return None
            labels[label.group(1)] = path_step
    return labels


def _companion_entry(found: dict, namespace: str, operation: str, companion: dict) -> None:
    """Add `companion` to the operation's, merging the values of one that differs from it in its values alone."""
    needed = found.setdefault(namespace, {}).setdefault(operation, [])
    for each in needed:
        if {key: value for key, value in each.items() if key != "values"} \
                == {key: value for key, value in companion.items() if key != "values"} and "values" in each:
            each["values"] = sorted(set(each["values"]) | set(companion["values"]))
            return
    needed.append(companion)


def bedrock_reranking_companions(documents: list[dict], source: dict | None,
                                 models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions a request naming a reranker model needs beside its own, from the Amazon Bedrock user guide's
    reranking permissions (`source`, `BEDROCK_RERANKING_PERMISSIONS`): "To use Rerank directly with a list of
    sources, the user role needs permissions to use both the bedrock:Rerank and bedrock:InvokeModel actions", and a
    RetrieveAndGenerate using one also needs bedrock:Rerank and bedrock:InvokeModel, "optionally scoped to the reranking
    models and to the models to use for generating responses". Each use of reranking gives its operation's own action
    among the user's permissions, and every operation the reference authorizes as that action alone needs the others,
    when its request names a reranker model in a member the API reference says names one. An action the page scopes to
    models is checked on what the request names in each member the API reference says names such a model (`on`), on the
    types the reference gives the action (`types`); an action it scopes to none is checked on `*`, as the reference
    gives it no resource type. Each member is a string of the operation's request in botocore's model of the client the
    reference lists it for (`models` by client, botocore's own unless given). The service role's permissions are not the
    caller's, and are left out. A use whose operation the reference does not authorize as its own action, an operation
    whose request names no reranker model, or an action the page scopes otherwise than the reference gives it resource
    types, fails the generation."""
    if not source:
        return {}
    consoles = console_namespaces(documents)
    tagging = tagging_actions(documents)
    documents_by_name = {document.get("Name"): document for document in documents}
    paths: dict[str, dict[str, list[str]]] = {}
    for member in source["members"]:
        paths.setdefault(member["operation"], {}).setdefault(member["model"], []).append(member["path"])
    found: dict[str, dict[str, list[dict]]] = {}
    for use in source["uses"]:
        own = [permission for permission in use["user"]
               if permission["action"].split(":", 1)[1] == use["operation"]]
        if len(own) != 1:
            raise ValueError(f"the reranking permissions page gives '{use['useCase']}' no permission of "
                             f"{use['operation']}'s own action among the user's")
        others = [permission for permission in use["user"] if permission is not own[0]]
        namespace = own[0]["action"].split(":", 1)[0]
        document = documents_by_name.get(namespace)
        if not others or document is None:
            continue
        operations = [operation for operation in document.get("Operations") or []
                      if _counted_actions(namespace, _authorized_actions(namespace, operation), consoles, tagging)
                      == [(namespace, use["operation"])]]
        if use["operation"] not in {operation.get("Name") for operation in operations}:
            raise ValueError(f"the reranking permissions page gives '{use['useCase']}' to {use['operation']}, which "
                             f"the reference does not authorize as {own[0]['action']} alone")
        for operation in sorted(operations, key=lambda each: each["Name"]):
            name = operation["Name"]
            named = paths.get(name, {})
            clients = _sdk_clients(namespace, operation)
            if not named.get("reranking") or len(clients) != 1:
                raise ValueError(f"the reference authorizes {name} as {own[0]['action']}, but the API reference "
                                 f"names no reranker model in its request, or the reference no one client of it")
            model = _client_model(clients.pop(), models)
            for path in [each for model_paths in named.values() for each in model_paths]:
                if not _request_path_holds(model, name, path):
                    raise ValueError(f"the API reference names a model at {name}'s {path}, which botocore gives no "
                                     f"string member of its request")
            for permission in others:
                other = documents_by_name.get(permission["action"].split(":", 1)[0])
                if other is None:
                    raise ValueError(f"the reranking permissions page names {permission['action']}, but the reference "
                                     f"gives no document for its namespace")
                listed = _listed_action(other, permission["action"].split(":", 1)[0], permission["action"],
                                        "the reranking permissions page")
                types = sorted(resource["Name"] for resource in listed.get("Resources") or [])
                action = f"{permission['action'].split(':', 1)[0]}:{listed['Name']}"
                if bool(permission.get("models")) != bool(types):
                    raise ValueError(f"the reranking permissions page scopes {action} to {permission.get('models')}, "
                                     f"but the reference gives it the resource types {types}")
                on = sorted(path for kind in permission.get("models") or [] for path in named.get(kind, []))
                if permission.get("models") and any(not named.get(kind) for kind in permission["models"]):
                    raise ValueError(f"the reranking permissions page scopes {action} to {permission['models']}, but "
                                     f"the API reference names no such model in {name}'s request")
                for trigger in sorted(named["reranking"]):
                    _companion_entry(found, namespace, name,
                                     {"action": action, "member": trigger, "on": on, "types": types,
                                      "callerPolicyWhenChained": False} if types else
                                     {"action": action, "member": trigger, "anyResource": True, "keys": {},
                                      "callerPolicyWhenChained": False})
    return found


def rds_data_companions(documents: list[dict], source: dict | None,
                        models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The action a Data API request needs on the secret it names, from the Aurora user guide (`source`,
    `RDS_DATA_SECRET_PERMISSIONS`): "Data API transparently calls Secrets Manager, which allows (or denies) the user's
    request for the secret", "the user's secret in the request". The minimum policy the guide gives a user grants the
    operations' actions in one statement and the secret's read in another, on a resource fitting a type the reference
    gives the read's actions: each operation the reference authorizes as an action of the first needs each action of
    the second on what its request names in the one member holding an ARN of those types (`secretArn`, of `Secret`,
    `_arn_paths`), in botocore's model of the client the reference lists it for (`models` by client, botocore's own
    unless given), when the request names one. A policy whose statements pair so in no way or in several fails the
    generation."""
    if not source:
        return {}
    by_name = {document.get("Name"): document for document in documents}
    statements = source["minimumPolicy"]["statements"]
    paired = [found for first in statements for second in statements if first is not second
              for found in [_secret_read_companions(by_name, first, second, models)] if found]
    if len(paired) != 1:
        raise ValueError(f"the Aurora user guide's minimum Data API policy pairs its statements as operations naming a "
                         f"secret and its read in {len(paired)} ways, not one")
    return paired[0]


def _secret_read_companions(by_name: dict[str, dict], operations: dict, read: dict,
                            models: dict[str, dict] | None) -> dict[str, dict[str, list[dict]]]:
    """The companions `rds_data_companions` gives when the statement `operations` grants the operations and `read` the
    read of what their requests name; none when the statements do not pair so: actions of more than one namespace, or
    of the same, a read the reference does not list or gives no type, a resource no type fits, or an operation of the
    first whose request holds no ARN of those types, or several."""
    namespaces = sorted({action.split(":", 1)[0] for action in operations["actions"]})
    read_namespaces = sorted({action.split(":", 1)[0] for action in read["actions"]})
    typed = [_action_and_types(by_name, action) for action in read["actions"]]
    types = sorted({kind for _, kinds in typed for kind in kinds})
    if len(namespaces) != 1 or len(read_namespaces) != 1 or namespaces == read_namespaces or not types \
            or any(listed is None for listed, _ in typed) or namespaces[0] not in by_name:
        return {}
    formats = [arn_format for resource in by_name[read_namespaces[0]].get("Resources") or []
               if resource.get("Name") in types for arn_format in resource.get("ARNFormats") or []]
    if not all(any(_fits(arn, arn_format) for arn_format in formats) for arn in read["resources"]):
        return {}
    namespace = namespaces[0]
    granted = {action.split(":", 1)[1] for action in operations["actions"]}
    found: dict[str, dict[str, list[dict]]] = {}
    for operation in sorted(by_name[namespace].get("Operations") or [], key=lambda each: each["Name"]):
        if not {name for service, name in _authorized_actions(namespace, operation) if service == namespace} \
                & granted:
            continue
        clients = _sdk_clients(namespace, operation)
        model = _client_model(clients.pop(), models) if len(clients) == 1 else None
        held = _arn_paths(model, _shape_members(model, model["operations"][operation["Name"]].get("input")), types) \
            if model is not None and operation["Name"] in model["operations"] else []
        if len(held) != 1:
            return {}
        path, of_types = held[0]
        for action in read["actions"]:
            _companion_entry(found, namespace, operation["Name"],
                             {"action": action, "member": path, "on": [path], "types": of_types,
                              "callerPolicyWhenChained": False})
    return found


def vended_log_companions(documents: list[dict], source: dict | None, models: dict[str, dict] | None = None,
                          formatted: dict[str, frozenset[str]] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The action a delivery source needs of the service whose resource sends its logs, from the CloudWatch Logs user
    guide (`source`, `VENDED_LOG_DELIVERY_PERMISSIONS`): "some services require explicit authorization that customers
    are allowed to send logs from their resources [...] This policy authorizes the `AllowVendedLogDeliveryForResource`
    action for resources that vend logs within that service", and the guides naming the operation it is checked for,
    and the request member naming the resource: S3's "**Access Denied on `PutDeliverySource`** – The caller needs the
    `logs:PutDeliverySource` and `s3:AllowVendedLogDeliveryForResource` permission", and AWS Context's "the user or role
    that calls `PutDeliverySource` [...] must have the `context:AllowVendedLogDeliveryForResource` permission for the
    Agent Context", "Pass the Agent Context ARN as the `resourceArn`". The operation then needs, on what its request
    names in that member (`on`), each namespace's action of the name the guide gives, where the reference lists one
    with resource types (`types`), of those types Floci's request resources table gives an ARN format (`formatted`,
    `resource_types` unless given): a resource of a namespace Floci formats no ARN of is one it cannot name. The member
    is a string of the operation's request in botocore's model of the client the reference lists it for (`models` by
    client, botocore's own unless given). A reference giving no document of the operation's namespace gives it none.
    Guides naming more than one operation, own action or member, an action of another name, one a namespace the
    reference gives does not list, an operation it does not list or lists for no one client, or a member the request
    does not hold, fail the generation."""
    if not source:
        return {}
    name = source["authorization"]["action"]
    callers = source["callers"]
    operations = {caller["operation"] for caller in callers}
    owns = {caller["own"] for caller in callers if "own" in caller}
    members = {caller["member"] for caller in callers if "member" in caller}
    if len(operations) != 1 or len(owns) != 1 or len(members) != 1:
        raise ValueError(f"the vended log guides name the operations {sorted(operations)}, own actions {sorted(owns)} "
                         f"and members {sorted(members)} for {name}, not one of each")
    by_name = {document.get("Name"): document for document in documents}
    for caller in callers:
        vending = caller["action"].split(":", 1)[0]
        if caller["action"].split(":", 1)[1] != name \
                or vending in by_name and _action_and_types(by_name, caller["action"])[0] is None:
            raise ValueError(f"{caller['page']} names {caller['action']}, which is not a {name} the reference lists")
    operation, own, member = operations.pop(), owns.pop(), members.pop()
    namespace = own.split(":", 1)[0]
    if namespace not in by_name:
        # A reference of some namespaces only, as a verification reads, gives the operation's none.
        return {}
    listed = next((each for each in by_name.get(namespace, {}).get("Operations") or [] if each["Name"] == operation),
                  None)
    if listed is None or (namespace, own.split(":", 1)[1]) not in _authorized_actions(namespace, listed):
        raise ValueError(f"the reference does not authorize {namespace}:{operation} as {own}")
    clients = _sdk_clients(namespace, listed)
    if len(clients) != 1:
        raise ValueError(f"the reference lists {namespace}:{operation} for the clients {sorted(clients)}, not one")
    model = _client_model(clients.pop(), models)
    held = _shape_members(model, model["operations"].get(operation, {}).get("input"))
    if member not in held or model["shapes"][held[member]["shape"]].get("type") != "string":
        raise ValueError(f"botocore's request of {namespace}:{operation} holds no string {member}")
    kinds = resource_types() if formatted is None else formatted
    found: dict[str, dict[str, list[dict]]] = {}
    for vending in sorted(each for each in by_name if each):
        action = f"{vending}:{name}"
        types = [kind for kind in _action_and_types(by_name, action)[1] if kind in kinds.get(vending, frozenset())]
        if types:
            _companion_entry(found, namespace, operation, {"action": action, "member": member, "on": [member],
                                                           "types": types, "callerPolicyWhenChained": False})
    return found


def _letters(name: str) -> str:
    """`name` in lowercase, without what separates its words."""
    return re.sub(r"[^a-z0-9]", "", name.lower())


def web_acl_companions(documents: list[dict], source: dict | None, models: dict[str, dict] | None = None,
                       formatted: dict[str, frozenset[str]] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions a request of AWS WAF on the association of a web ACL needs beside its own, by the type of the
    resource the web ACL is for (`source`, `WAFV2_ASSOCIATION_PERMISSIONS`): the statements the AWS WAF developer guide
    gives an operation for each type, and the list the Amplify Hosting user guide gives the association with its apps.

    A type of the guide is the reference's type of WAF's own resources whose ARN format its statements' resource names,
    or for one whose statements name none, the one type of the action's service that no other type of the guide is. An
    action of the resource's service is checked on the resource the request names (`on`) where the statement names it,
    and on `*` where the statement does, for a request naming a resource of the type (`memberTypes`). One of WAF itself
    is checked on the web ACL the request names, for the same requests. A request that lists the resources of a web ACL
    names their type in a value of botocore's enumeration, the longest the guide's name of the type holds, or the name
    of the reference's.

    A type with an old and a new permission setting takes a caller with either: the action of the new one is needed
    where the caller lacks that of the old (`or`), and none where the old one names no action of the service. Left out,
    as the request does not name what they are checked on: an action on the web ACL that a resource has, and one on the
    resources of a type that a list finds. So is one on a resource Floci's request resources table gives no ARN format
    of (`formatted`, `resource_types` unless given), which it cannot name. An action the reference does not list fails
    the generation."""
    by_name = {document.get("Name"): document for document in documents}
    if not source or "wafv2" not in by_name:
        return {}
    formats = {resource["Name"]: resource["ARNFormats"] for resource in by_name["wafv2"].get("Resources") or []}
    named = resource_types() if formatted is None else formatted

    def shape(arn: str) -> tuple[str, str]:
        """The service of an ARN or a format and its resource up to the first part that varies."""
        parts = arn.split(":", 5)
        return parts[2], re.split(r"[*$]", parts[5])[0]

    def listed(action: str) -> str:
        namespace, name = action.split(":", 1)
        for each in by_name.get(namespace, {}).get("Actions") or []:
            if each["Name"].lower() == name.lower():
                return f"{namespace}:{each['Name']}"
        if namespace in by_name:
            raise ValueError(f"the web ACL guides name {action}, which the reference does not list")
        return action

    def needed(setting: dict) -> list[tuple[str, str]]:
        return [(listed(action), resource) for statement in setting["statements"]
                for action in statement["actions"] for resource in statement["resources"]]

    kinds: dict[str, str] = {}
    unnamed: dict[str, str] = {}
    for types in source["operations"].values():
        for each in types:
            for action, resource in (pair for setting in each["settings"] for pair in needed(setting)):
                namespace = action.split(":", 1)[0]
                if namespace == "wafv2":
                    continue
                if resource == "*":
                    unnamed[each["type"]] = namespace
                    continue
                kind = [name for name, given in formats.items() if shape(resource) in map(shape, given)]
                if len(kind) != 1 or kinds.setdefault(each["type"], kind[0]) != kind[0]:
                    raise ValueError(f"the web ACL guide's {each['type']} is {kind}, not one type of WAF's resources")
    for name, namespace in unnamed.items():
        if name not in kinds:
            left = [kind for kind, given in formats.items()
                    if kind not in kinds.values() and any(shape(arn)[0] == namespace for arn in given)]
            if len(left) != 1:
                raise ValueError(f"the web ACL guide's {name} is one of {left}, not one type of WAF's resources")
            kinds[name] = left[0]
    model = _client_model("wafv2", models)
    enumerated = model["shapes"]["ResourceType"]["enum"]

    def value_of(name: str) -> str:
        held = sorted((value for value in enumerated if _letters(value) in _letters(name)), key=len)
        same = [value for value in enumerated if _letters(value) == _letters(kinds[name])]
        if not (held or same):
            raise ValueError(f"botocore enumerates no type of resource for the web ACL guide's {name}")
        return (held or same)[-1]

    def types_of(action: str, kind: str) -> list[str]:
        """The types of the action's own service that are WAF's `kind`, by the resource of their ARN formats."""
        def resources(given: list[str]) -> set[str]:
            return {re.sub(r"\$\{[^}]+}", "*", arn.split(":", 5)[5]) for arn in given}
        namespace = action.split(":", 1)[0]
        return sorted(resource["Name"] for resource in by_name.get(namespace, {}).get("Resources") or []
                      if resource["Name"] in named.get(namespace, frozenset())
                      and resources(resource["ARNFormats"]) & resources(formats[kind]))

    found: dict[str, dict[str, list[dict]]] = {}

    def add(operation: str, action: str, kind: str, resource: str | None, value: str | None, other: list[str]) -> None:
        members = _shape_members(model, model["operations"][operation]["input"])
        entry: dict = {"action": action}
        when = {"member": "ResourceArn", "memberTypes": [kind]} if "ResourceArn" in members \
            else {"member": "ResourceType", "values": [value]}
        if action.startswith("wafv2:"):
            if "WebACLArn" not in members:
                return
            entry |= {**when, "on": ["WebACLArn"], "types": ["webacl"]}
        elif resource == "*":
            entry |= {**when, "anyResource": True, "keys": {}}
        elif "ResourceArn" in members:
            types = types_of(action, kind)
            if not types:
                return
            entry |= {"member": "ResourceArn", "on": ["ResourceArn"], "types": types}
        else:
            return
        _companion_entry(found, "wafv2", operation,
                         {**entry, **({"or": other} if other else {}), "callerPolicyWhenChained": False})

    for operation, types in source["operations"].items():
        for each in types:
            if each["type"] not in kinds:
                raise ValueError(f"the web ACL guide gives {each['type']} no action of its service")
            settings = [needed(setting) for setting in each["settings"]]
            services = [sorted({action for action, _ in pairs if not action.startswith("wafv2:")})
                        for pairs in settings]
            if len(settings) > 1 and not all(services):
                continue
            other = sorted({action for actions in services[:-1] for action in actions})
            value = value_of(each["type"])
            for action, resource in settings[-1]:
                if action != f"wafv2:{operation}":
                    add(operation, action, kinds[each["type"]], resource, value,
                        [] if action.startswith("wafv2:") else other)
    actions = [listed(action) for action in source["association"]["actions"]]
    own = [action for action in actions if action.startswith("wafv2:") and action.split(":", 1)[1] in found["wafv2"]]
    services = {action.split(":", 1)[0] for action in actions} - {"wafv2"}
    hosted = [kind for kind, given in formats.items() if {shape(arn)[0] for arn in given} == services]
    if len(own) != 1 or len(hosted) != 1:
        raise ValueError(f"the Amplify Hosting user guide lists {actions}, not one association of one type of resource")
    for action in actions:
        if action != own[0]:
            add(own[0].split(":", 1)[1], action, hosted[0], None, None, [])
    return found


# The sentence botocore documents a structure naming a secret with ("You must have secretsmanager:GetSecretValue
# permission on the secret and kms:Decrypt permission on its key."), and the one it documents a key of a JSON document
# with, whose value is another structure's under names of another case ("OtlpDestination The OTLP endpoint to deliver
# log events to, instead of DestinationArn. It takes the same fields as OtlpDestinationConfiguration, with names that
# start with an uppercase letter").
SECRET_AND_KEY_RE = re.compile(r"\bYou must have (?P<read>[a-z0-9-]+:[A-Za-z0-9]+) permission on the (?P<named>[a-z]+) "
                               r"and (?P<decrypt>[a-z0-9-]+:[A-Za-z0-9]+) permission on its (?P<key>[a-z]+)\.")
SAME_FIELDS_RE = re.compile(r"\b(?P<key>[A-Z][A-Za-z0-9]*) The [^.]+\. It takes the same fields as "
                            r"(?P<structure>[A-Z][A-Za-z0-9]*), with names that start with an uppercase letter\b")


def _structures(model: dict, shape: str, path: tuple[str, ...] = (),
                within: tuple[str, ...] = ()) -> list[tuple[tuple[str, ...], str]]:
    """Each structure at or under `shape`, by the path to it, `*` stepping into a list's elements or a map's values; a
    structure holding itself is followed once."""
    given = model["shapes"].get(shape) or {}
    if shape in within:
        return []
    within = (*within, shape)
    if given.get("type") in ("list", "map"):
        element = given["member" if given["type"] == "list" else "value"]["shape"]
        return _structures(model, element, (*path, "*"), within)
    if given.get("type") != "structure":
        return []
    return [(path, shape), *(found for name, member in sorted((given.get("members") or {}).items())
                             if not member.get("location")
                             for found in _structures(model, member["shape"],
                                                      (*path, member.get("locationName", name)), within))]


def _secret_paths(model: dict, shape: str, naming: str, types: list[str]) -> list[tuple[tuple[str, ...], list[str]]]:
    """The paths under `shape` of the members holding an ARN of one of `types` (`_arn_paths`) in each structure
    `naming`, or under it, with those types."""
    return [((*path, *inner, *arn.split(".")), of_types)
            for path, structure in _structures(model, shape) if structure == naming
            for inner, holder in _structures(model, naming)
            for arn, of_types in _arn_paths(model, model["shapes"][holder].get("members") or {}, types)]


def secret_and_key_companions(documents: list[dict], source: dict | None, models: dict[str, dict] | None = None
                              ) -> dict[str, dict[str, list[dict]]]:
    """The actions a request naming a secret in a structure needs on it and on the key it is encrypted with, from
    botocore's documentation of the structure: CloudWatch Logs' `HttpAuthentication`, "You must have
    secretsmanager:GetSecretValue permission on the secret and kms:Decrypt permission on its key". Each operation whose
    request holds the structure needs the read on what each member of it, or of a structure under it, names by the ARN
    of a type the Service Reference gives the read (`_arn_paths`: `secretArn`, of `Secret`), where it names one:
    PutSubscriptionFilter's `otlpDestination.authentication.apiKey.secretArn`. So does one whose string member botocore
    documents as a JSON document with a key taking "the same fields as" a structure holding it, "with names that start
    with an uppercase letter": PutAccountPolicy's
    `policyDocument#OtlpDestination.Authentication.ApiKey.SecretArn`.

    The other action is needed of the request to AWS KMS the read makes (`forwarded`), as the Secrets Manager user guide
    describes it (`source`, `SECRETSMANAGER_KMS_PERMISSIONS`): "it acts on behalf of the user who is accessing or
    updating the secret value", through the endpoint its `ViaService` value names, with the ARN of the secret under the
    key its encryption context gives. It is made on what the secret's record holds in the member of botocore's
    `Describe` operation of the type named for the action's own namespace and type (`KmsKeyId`: `held`). The version the
    guide's context also names is not carried, as the request names none. Every operation of every client the reference
    lists it for is read, in botocore's model of the client (`models` by client, botocore's own unless given).

    A structure so documented that names no such ARN, an action the reference does not list or gives no type, or more
    than one for the key, a key the guide does not say the read decrypts with, or a secret's record naming its key in no
    one member, fails the generation. So does a text reworded so that it is no longer read: no structure documented so,
    where the reference gives the namespaces the guide names, or a string member whose documentation names the structure
    but gives no path to it. A reference giving no document of the actions' namespaces gives none."""
    if not source:
        return {}
    by_name = {document.get("Name"): document for document in documents}
    data = None if models is not None else resolve_botocore_data(None)[0]
    listed: dict[str, list[tuple[str, str]]] = {}
    for document in documents:
        for operation in document.get("Operations") or []:
            for client in _sdk_clients(document["Name"], operation):
                listed.setdefault(client, []).append((document["Name"], operation["Name"]))
    found: dict[str, dict[str, list[dict]]] = {}
    for client, operations in sorted(listed.items()):
        if client not in models if models is not None \
                else not (data / client).is_dir() or latest_version(data / client) is None:
            continue
        model = _client_model(client, models)
        for naming, shape in sorted(model["shapes"].items()):
            sentence = SECRET_AND_KEY_RE.search(_documentation_text(shape.get("documentation") or ""))
            if sentence is None or any(sentence[each].split(":", 1)[0] not in by_name for each in ("read", "decrypt")):
                continue
            types, forwarded_use = _secret_and_key(by_name, source, sentence, models)
            if not _secret_paths(model, naming, naming, types):
                raise ValueError(f"botocore says {client}'s {naming} needs {sentence['read']} on the "
                                 f"{sentence['named']}, whose ARN no member of it names")
            for namespace, operation in sorted(operations):
                request = (model["operations"].get(operation) or {}).get("input", {}).get("shape")
                if request is None:
                    continue
                paths = {".".join(path): of_types for path, of_types in _secret_paths(model, request, naming, types)}
                for name, member in sorted((model["shapes"][request].get("members") or {}).items()):
                    if model["shapes"][member["shape"]].get("type") != "string":
                        continue
                    text = _documentation_text(member.get("documentation") or "")
                    within = {f"{member.get('locationName', name)}#" + ".".join(
                                  [same["key"], *(step[0].upper() + step[1:] for step in path)]): of_types
                              for same in SAME_FIELDS_RE.finditer(text)
                              for path, of_types in _secret_paths(model, same["structure"], naming, types)}
                    if not within and re.search(rf"\b{naming}\b", text):
                        raise ValueError(f"botocore's {name} of {client}'s {operation} names {naming}, but not where "
                                         f"its document holds it: its wording changed")
                    paths.update(within)
                for path, of_types in sorted(paths.items()):
                    _companion_entry(found, namespace, operation,
                                     {"action": sentence["read"], "member": path, "on": [path], "types": of_types,
                                      "forwarded": forwarded_use, "callerPolicyWhenChained": False})
    named = {source["viaService"]["endpoint"], source["viaService"]["key"].split(":", 1)[0]}
    if not found and named <= set(by_name):
        raise ValueError(f"botocore documents no request as needing the read of a secret of {sorted(named)} and the "
                         f"use of its key: its wording changed")
    return found


# botocore's documentation of a request member naming the secret a step of cross-account replication is on ("The ARN or
# name of the primary secret in your account to replicate.", "The ARN of a primary secret in another Amazon Web Services
# account."), and of the one member a request makes a cross-account replica by.
NAMED_SECRET_RE = re.compile(r"^The ARN(?: or name)? of (?:the|a) (?P<secret>[a-z]+ secret)\b")
MAKES_REPLICA_RE = re.compile(r"\bInclude this field to create a cross-account replica secret\b")
# botocore's documentation of the member of a secret's record a cross-account replica alone has.
IS_REPLICA_RE = re.compile(r"\bthis cross-account replica secret\b.*\bomitted if the secret is not a cross-account "
                           r"replica\b")


def cross_account_replication(documents: list[dict], source: dict | None, model: dict | None = None,
                              kms_model: dict | None = None) -> tuple[dict, dict]:
    """What the operations of Secrets Manager's cross-account replication need beside their own action, from the user
    guide's steps (`source`, `load_secretsmanager_cross_account`), as the companions of each operation and as what the
    association makes on the caller's behalf (`crossAccountReplication`). A step's first action is its operation's.

    A companion is an action the reference lists the operation as authorized by: on every request where the step gives
    it the secret the operation's own action is on (AssociateCrossAccountReplica's secretsmanager:GetSecretValue, both
    "on the primary secret"); where the request makes a replica, by the one member botocore documents so ("Include this
    field to create a cross-account replica secret": `CrossAccountPrimaryARN`); and where neither, by the member of the
    secret's record that a replica alone has ("This field is omitted if the secret is not a cross-account replica":
    `CrossAccountPrimary`), as StopReplicationToReplica also promotes a replica in another Region. One the guide says a
    condition key names the policy for (`policyName`) carries that key with the name of the policy, as does one the
    reference gives the key.

    The other actions are requests Secrets Manager makes as the caller: `accept`, on the replica, and `keyUses`, on the
    key of each secret, by the member of the request naming the secret (`on`, `of`), found by botocore's documentation
    of it ("The ARN of the replica secret in the other account": `NAMED_SECRET_RE`). The accept carries each condition
    key the reference gives it that a member of the request is named as, and each its policy compares: the ARN of the
    primary as the member naming that secret, any other value as it stands. No page says which secret a key named as
    that member (`SecretId`) holds for a request on the replica, so it is not carried. A use of a key carries the encryption
    context the guide scopes it by. `policy` is the resource policy, by the operation and the member making the
    replica, with the primary's ARN, account and partition written `${PrimaryArn}`, `${PrimaryAccount}` and
    `${Partition}`.

    A step whose actions the reference does not list, a secret no one member names, a use of a key in no context, or a
    policy comparing another resource fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    namespace = source["managedPolicy"]["document"]["Statement"][0]["Action"].split(":", 1)[0] if source else None
    if namespace not in by_name:
        return {}, {}
    data = resolve_botocore_data(None)[0] if model is None or kms_model is None else None
    if model is None:
        model = load_model(latest_model_dir(data, "secretsmanager"))
    if kms_model is None:
        kms_model = load_model(latest_model_dir(data, "kms"))
    endpoint, policy = model["metadata"]["endpointPrefix"], source["managedPolicy"]
    listed = {operation["Name"]: {f"{service}:{each}" for service, each in _authorized_actions(namespace, operation)}
              for operation in by_name[namespace].get("Operations") or []}
    if not any(step["needs"][0]["action"].split(":", 1)[1] in listed for step in source["steps"]):
        # The document describes other operations of the service only.
        return {}, {}

    def one(found: list, what: str):
        if len(found) != 1:
            raise ValueError(f"cross-account replication: {what} is {found}, not one")
        return found[0]

    def documented(members: dict, pattern: re.Pattern) -> list[str]:
        return [name for name, member in sorted(members.items())
                if pattern.search(_documentation_text(member.get("documentation") or ""))]

    def reference(action: str) -> tuple[dict, str]:
        entry, kinds = _action_and_types(by_name, action)
        return entry or {}, one(kinds, f"the resource type the Service Reference gives {action}")

    companions_found: dict[str, list[dict]] = {}
    association, making = None, None
    for step in source["steps"]:
        own, *others = step["needs"]
        operation = own["action"].split(":", 1)[1]
        members = _shape_members(model, (model["operations"].get(operation) or {}).get("input"))
        if not members or own["action"] not in listed.get(operation, set()):
            raise ValueError(f"cross-account replication: \"{step['sentence']}\" names no operation of {namespace}")
        named = {each["secret"]: name for name in members
                 if (each := NAMED_SECRET_RE.match(_documentation_text(members[name].get("documentation") or "")))}
        makes = documented(members, MAKES_REPLICA_RE)
        if makes:
            making = {"operation": operation, "member": one(makes, f"the member making {operation}'s replica")}
        elsewhere = []
        for need in others:
            if need["action"] not in listed[operation]:
                elsewhere.append(need)
                continue
            keys = reference(need["action"])[0].get("ActionConditionKeys") or []
            named_policy = {"keys": {source["policyName"]["key"]: {"value": policy["name"]}}} \
                if source["policyName"]["key"] in keys else {}
            if "on" in need:
                if need["on"] != own.get("on"):
                    raise ValueError(f"cross-account replication: {operation} needs {need['action']} on the "
                                     f"{need['on']}, not on the secret it is itself checked on")
                where = {"always": True}
            elif makes:
                where = {"member": making["member"]}
            else:
                record = _shape_members(model, model["operations"]["DescribeSecret"].get("output"))
                where = {"held": one(documented(record, IS_REPLICA_RE), "the member a replica alone has")}
            companions_found.setdefault(operation, []).append(
                {"action": need["action"], **where, **named_policy, "callerPolicyWhenChained": False})
        if elsewhere:
            if association is not None:
                raise ValueError("cross-account replication: two steps need actions of another secret or its key")
            association = operation, members, named, elsewhere
    if association is None or making is None:
        raise ValueError("cross-account replication: no step associates a replica, or none makes one")
    operation, members, named, elsewhere = association

    accepted = one([need for need in elsewhere if "on" in need], "the action on the replica")
    entry, kind = reference(accepted["action"])
    statement = one(policy["document"]["Statement"], "the statement of the replica's policy")
    if statement["Action"] != accepted["action"] or policy["on"] != accepted["on"]:
        raise ValueError(f"cross-account replication: the replica's policy allows {statement['Action']}, not "
                         f"{accepted['action']}")
    others = {member for secret, member in named.items() if secret != accepted["on"]}
    keys = {key: {"member": key.split(":", 1)[1]} for key in entry.get("ActionConditionKeys") or []
            if key.startswith(namespace + ":") and key.split(":", 1)[1] in set(members) - others}
    primary_member = one(sorted(others), "the member naming the primary secret")
    primary_arn = None
    for compared in statement["Condition"].values():
        for key, value in compared.items():
            if str(value).startswith("arn:"):
                primary_arn = value
                keys[key] = {"member": primary_member}
            else:
                keys[key] = {"value": value}
    root = re.fullmatch(r"arn:(?P<partition>[^:]+):iam::(?P<account>\d{12}):root", str(statement["Principal"].get("AWS")))
    if root is None or primary_arn is None or primary_arn.split(":")[1:5:3] != [root["partition"], root["account"]]:
        raise ValueError("cross-account replication: the replica's policy does not name the primary secret and the "
                         "root of its account")
    document = json.loads(json.dumps(policy["document"]).replace(primary_arn, "${PrimaryArn}").replace(
        root.group(0), "arn:${Partition}:iam::${PrimaryAccount}:root"))

    context = source["context"]
    context_member = "".join(word.capitalize() for word in context["named"].split())
    uses = []
    for need in (need for need in elsewhere if "keyOf" in need):
        entry_of_key, key_kind = reference(need["action"])
        sent = _shape_members(kms_model, kms_model["operations"][need["action"].split(":", 1)[1]].get("input"))
        if context["uses"].get(need["action"]) != need["keyOf"] or context_member not in sent \
                or need["keyOf"] not in named:
            raise ValueError(f"cross-account replication: {need['action']} is on the key of the {need['keyOf']}, which "
                             f"the guide's encryption context or no member of {operation} names")
        uses.append({**_forwarded_use(need["action"], entry_of_key, key_kind, endpoint), "of": named[need["keyOf"]],
                     "context": {"member": context_member, "key": context["key"], "arn": "resource"}})
    if not uses:
        raise ValueError("cross-account replication: the association uses no key")
    accept = {"action": accepted["action"], "type": kind, "endpoint": endpoint, "on": named[accepted["on"]],
              "keys": dict(sorted(keys.items()))}
    return {namespace: companions_found}, {namespace: {
        "operation": operation, "accept": accept, "keyUses": uses,
        "policy": {**making, "name": policy["name"], "document": document}}}


def _cross_account_replication_holds(section: object) -> bool:
    """Whether what each service's cross-account replication makes on its caller's behalf is an action on the replica
    with its condition keys, the uses of the secrets' keys, each in an encryption context, and the replica's policy."""
    def held(namespace: str, entry) -> bool:
        if not isinstance(entry, dict) or set(entry) != {"operation", "accept", "keyUses", "policy"} \
                or not NAME_RE.match(str(entry["operation"])):
            return False
        accept, uses, policy = entry["accept"], entry["keyUses"], entry["policy"]
        return isinstance(accept, dict) and set(accept) == {"action", "type", "endpoint", "on", "keys"} \
            and str(accept["action"]).startswith(namespace + ":") and bool(NAME_RE.match(str(accept["on"]))) \
            and bool(accept["keys"]) and _companion_keys_hold(accept["keys"]) \
            and isinstance(uses, list) and bool(uses) and all(
                isinstance(use, dict) and set(use) == {"action", "type", "viaService", "endpoint", "of", "context"}
                and str(use["action"]).startswith("kms:") and use["viaService"] == "kms:ViaService"
                and bool(NAME_RE.match(str(use["of"]))) and _forwarded_context_holds(use["context"]) for use in uses) \
            and isinstance(policy, dict) and set(policy) == {"operation", "member", "name", "document"} \
            and isinstance(policy["document"], dict) \
            and set(re.findall(r"\$\{(\w+)}", json.dumps(policy["document"]))) \
            == {"Partition", "PrimaryAccount", "PrimaryArn"}
    return isinstance(section, dict) and all(held(namespace, entry) for namespace, entry in section.items())


def _secret_and_key(by_name: dict[str, dict], source: dict, sentence: re.Match,
                    models: dict[str, dict] | None) -> tuple[list[str], dict]:
    """The types of the action botocore's `sentence` (`SECRET_AND_KEY_RE`) names for the secret, and the request to the
    key's service that action makes (`secret_and_key_companions`)."""
    read, decrypt = sentence["read"], sentence["decrypt"]
    (read_action, types), (decrypt_action, keys) = _action_and_types(by_name, read), _action_and_types(by_name, decrypt)
    context = source["context"]
    namespace, reading = read.split(":", 1)
    kms, decrypting = decrypt.split(":", 1)
    if read_action is None or decrypt_action is None or [kind.lower() for kind in types] != [sentence["named"]] \
            or keys != [sentence["key"]] or context["arn"] != sentence["named"]:
        raise ValueError(f"botocore says a request needs {read} on the {sentence['named']} and {decrypt} on its "
                         f"{sentence['key']}, which the Service Reference gives the types {types} and {keys}, and "
                         f"whose context the Secrets Manager user guide gives the ARN of the {context['arn']}")
    if reading not in source["decrypt"]["operations"] or decrypting != source["decrypt"]["kmsOperation"] \
            or decrypting not in context["kmsOperations"]:
        raise ValueError(f"the Secrets Manager user guide does not say {reading} calls {decrypt} with a context")
    clients = {client for operation in by_name[namespace].get("Operations") or [] if operation.get("Name") == reading
               for client in _sdk_clients(namespace, operation)}
    if len(clients) != 1:
        raise ValueError(f"the Service Reference lists {read} for the clients {sorted(clients)}, not one")
    model = _client_model(clients.pop(), models)
    use = _forwarded_use(decrypt, decrypt_action, keys[0], model["metadata"]["endpointPrefix"])
    if (use.get("viaService"), use["endpoint"]) != (source["viaService"]["key"], source["viaService"]["endpoint"]):
        raise ValueError(f"the Secrets Manager user guide gives {source['viaService']['key']} the endpoint "
                         f"{source['viaService']['endpoint']}, not {use['endpoint']} under {use.get('viaService')}")
    described = _shape_members(model, (model["operations"].get(f"Describe{types[0]}") or {}).get("output"))
    held = [name for name in sorted(described) if _name_words(name) == [kms, keys[0], "id"]]
    if len(held) != 1:
        raise ValueError(f"botocore's Describe{types[0]} names the {keys[0]} of {kms} in the members {held}, not one")
    member = "".join(word.capitalize() for word in context["named"].split())
    requests = _shape_members(_client_model(kms, models), _client_model(kms, models)["operations"][decrypting]["input"])
    if member not in requests:
        raise ValueError(f"the Secrets Manager user guide says it sends an {context['named']} with {decrypt}, whose "
                         f"request in botocore has no member {member}")
    return types, {**use, "held": held[0], "context": {"member": member, "key": context["key"], "arn": "resource"}}


def bedrock_prompt_companions(documents: list[dict], source: dict | None,
                              models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The action a request invoking a prompt from Prompt management needs beside its own, from the Amazon Bedrock user
    guide (`source`, `BEDROCK_PROMPT_PERMISSIONS`): "bedrock:RenderPrompt – Required to invoke a prompt from Prompt
    management", which "renders prompts, created using Prompt management, for model invocation
    (InvokeModel(WithResponseStream) and Converse(Stream))". Each of those operations needs it on what its request names
    in each member the API reference says takes the prompt's ARN (`on`), on the types the reference gives the action
    (`types`), and needs nothing more when those members name no prompt. Each member is a string of the operation's
    request in botocore's model of the client the reference lists it for (`models` by client, botocore's own unless
    given), at a path into its body or in a label of its URI. An action the reference does not list or gives no
    resource type, an operation it does not list or lists for no one client, an operation whose request names no
    prompt, or a member naming one in an operation the guide does not say renders prompts, fails the generation."""
    if not source:
        return {}
    named = source["action"]["action"]
    namespace = named.split(":", 1)[0]
    document = next((each for each in documents if each.get("Name") == namespace), None)
    if document is None:
        raise ValueError(f"the Amazon Bedrock user guide names {named}, but the reference gives no document for its "
                         f"namespace")
    listed = _listed_action(document, namespace, named, "the Amazon Bedrock user guide's prerequisites")
    action = f"{namespace}:{listed['Name']}"
    types = sorted(resource["Name"] for resource in listed.get("Resources") or [])
    if not types:
        raise ValueError(f"the Amazon Bedrock user guide gives {action} as checked on the prompt a request names, but "
                         f"the reference gives it no resource type")
    paths: dict[str, list[str]] = {}
    for member in source["members"]:
        paths.setdefault(member["operation"], []).append(member["path"])
    rendered = source["renders"]["operations"]
    if set(paths) - set(rendered):
        raise ValueError(f"the API reference names a prompt in the requests of {sorted(set(paths) - set(rendered))}, "
                         f"which the Amazon Bedrock user guide does not say {action} renders prompts for")
    operations = {operation.get("Name"): operation for operation in document.get("Operations") or []}
    found: dict[str, dict[str, list[dict]]] = {}
    for name in rendered:
        operation = operations.get(name)
        clients = _sdk_clients(namespace, operation) if operation is not None else set()
        on = sorted(set(paths.get(name, [])))
        if len(clients) != 1 or not on:
            raise ValueError(f"the Amazon Bedrock user guide says {action} renders prompts for {name}, which the "
                             f"reference lists for no one client, or whose request the API reference names no prompt "
                             f"in")
        model = _client_model(clients.pop(), models)
        for path in on:
            if not (_request_label_holds(model, name, path[1:]) if URI_LABEL_RE.match(path)
                    else _request_path_holds(model, name, path)):
                raise ValueError(f"the API reference names a prompt at {name}'s {path}, which botocore gives no "
                                 f"string member of its request")
        for trigger in on:
            _companion_entry(found, namespace, name, {"action": action, "member": trigger, "on": on, "types": types,
                                                      "callerPolicyWhenChained": False})
    return found


def bedrock_guardrail_companions(documents: list[dict], source: dict | None,
                                 keys: dict | None) -> dict[str, dict[str, list[dict]]]:
    """The actions a model invocation applying a guardrail needs beside its own, from the Amazon Bedrock user guide's
    prerequisites (`source`, `BEDROCK_GUARDRAIL_PERMISSIONS`): "bedrock:ApplyGuardrail – Required to apply a guardrail
    during model invocation" and "bedrock:GetGuardrail – Required to use a guardrail during model invocation". Each
    operation the guardrail condition key page says applies a guardrail (`keys`, `BEDROCK_GUARDRAIL_CONDITION_KEYS`)
    needs each of them on the guardrail its request names, the resource of the key the page gives as that guardrail's
    ARN (`keyResource`), which the request condition key table places in the operation's request, and nothing when the
    request names none. An action the reference does not list, a key of a type the reference does not give an action,
    an operation the page names that the reference does not list, or one the reference lists an action for that the
    page names no guardrail in, fails the generation."""
    if not source:
        return {}
    found: dict[str, dict[str, list[dict]]] = {}
    for named in (each["action"] for each in source["actions"]):
        namespace = named.split(":", 1)[0]
        document = next((each for each in documents if each.get("Name") == namespace), None)
        if document is None:
            raise ValueError(f"the Amazon Bedrock user guide names {named}, but the reference gives no document for "
                             f"its namespace")
        listed = _listed_action(document, namespace, named, "the Amazon Bedrock user guide's prerequisites")
        action = f"{namespace}:{listed['Name']}"
        types = {resource["Name"] for resource in listed.get("Resources") or []}
        held = [entry for entry in (keys or {}).get("keys", []) if entry.get("type") in types]
        if len(held) != 1:
            raise ValueError(f"the guardrail condition key page gives {len(held)} keys holding the ARN of a type the "
                             f"reference gives {action}, not one")
        operations = {operation.get("Name"): operation for operation in document.get("Operations") or []}
        unlisted = sorted(set(held[0]["operations"]) - set(operations))
        if unlisted:
            raise ValueError(f"the guardrail condition key page names a guardrail in the requests of {unlisted}, which "
                             f"the reference lists no operation for")
        for name, operation in operations.items():
            if name != listed["Name"] and name not in held[0]["operations"] \
                    and (namespace, listed["Name"]) in _authorized_actions(namespace, operation):
                raise ValueError(f"the reference lists {action} for {name}, whose request the guardrail condition key "
                                 f"page names no guardrail in")
        for name in held[0]["operations"]:
            _companion_entry(found, namespace, name, {"action": action, "keyResource": held[0]["key"],
                                                      "callerPolicyWhenChained": False})
    return found


def ses_override_companions(documents: list[dict], source: dict | None,
                            models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The action a send request carrying a configuration override needs beside its own, from the Amazon SES developer
    guide's page on configuration overrides (`source`, `SES_OVERRIDE_PERMISSIONS`): "You specify them in the
    ConfigurationOverrides parameter of the SendEmail and SendBulkEmail operations", "Each member of the
    ConfigurationOverrides parameter is a category of settings that you can override", and "A request that contains a
    Tracking override requires both of the following: ... Permission for the ses:ApplyTrackingConfigurationOverrides
    action. This action has no SES resource of its own, so you must grant it on "Resource": "*"". Each operation the
    page names needs the action, checked on `*`, when its request gives a value under the parameter's member of the
    category's name (`*` stepping into each of that structure's members), in botocore's model of each SDK client the
    reference lists it for whose request has that member (`models` by client, botocore's own unless given), with each
    key the page says the action is checked with ("Each key carries the value that the request supplied"), read from
    the category's member of the key's name, one of the settings its row of the categories table names. A reference
    giving no document of the action's namespace gives it none. A page naming the parameter otherwise in its two
    sentences, an action the reference does not list, or lists with a resource type or other keys, a key naming no
    setting of its category, an operation the reference does not list or authorizes as none of the send's own actions
    the page names, or one no client's request carries the category in, fails the generation."""
    if not source:
        return {}
    page = "the Amazon SES developer guide's configuration overrides page"
    by_name = {document.get("Name"): document for document in documents}
    parameter = source["parameter"]["parameter"]
    if source["members"]["parameter"] != parameter:
        raise ValueError(f"{page} says requests carry overrides in {parameter}, and what each member of "
                         f"{source['members']['parameter']} is")
    settings = {row["category"]: row["settings"] for row in source["categories"]}
    keyed: dict[str, list[str]] = {}
    for entry in source["conditionKeys"]:
        keyed.setdefault(entry["action"], []).extend(entry["keys"])
    found: dict[str, dict[str, list[dict]]] = {}
    for requirement in source["requirements"]:
        action, category = requirement["action"], requirement["category"]
        namespace = action.split(":", 1)[0]
        document = by_name.get(namespace)
        if document is None:
            # A reference of some namespaces only, as a verification reads, gives the action's none.
            continue
        if category not in settings:
            raise ValueError(f"{page} says a request containing a {category} override needs {action}, but its "
                             f"categories table gives no {category} row")
        listed = _listed_action(document, namespace, action, page)
        if listed.get("Resources"):
            raise ValueError(f"{page} grants {action} on any resource, but the reference gives it a resource type")
        keys = keyed.get(action, [])
        if sorted(keys) != sorted(listed.get("ActionConditionKeys") or []):
            raise ValueError(f"{page} checks {action} with {sorted(keys)}, but the reference gives it "
                             f"{sorted(listed.get('ActionConditionKeys') or [])}")
        unnamed = sorted(key for key in keys if key.split(":", 1)[1] not in settings[category])
        if unnamed:
            raise ValueError(f"{page} checks {action} with {unnamed}, which name no setting of its {category} "
                             f"category: {settings[category]}")
        own = {_listed_action(document, namespace, each, page)["Name"] for each in requirement["own"]}
        operations = {operation.get("Name"): operation for operation in document.get("Operations") or []}
        for name in source["parameter"]["operations"]:
            operation = operations.get(name)
            if operation is None or not own & {each for service, each in _authorized_actions(namespace, operation)
                                               if service == namespace}:
                raise ValueError(f"{page} says {name} carries overrides, but the reference lists no {namespace} "
                                 f"operation {name} authorized as one of {sorted(own)}")
            held = [structure for client in sorted(_sdk_clients(namespace, operation))
                    for structure in [_request_structure(_client_model(client, models), name, [parameter, category])]
                    if structure is not None]
            if not held or any(key.split(":", 1)[1] not in (structure.get("members") or {})
                               for structure in held for key in keys):
                raise ValueError(f"{page} says a {name} request contains a {category} override, but botocore gives "
                                 f"no request of it a structure {parameter}.{category} holding "
                                 f"{[key.split(':', 1)[1] for key in keys]}")
            _companion_entry(found, namespace, name, {
                "action": f"{namespace}:{listed['Name']}", "member": f"{parameter}.{category}.*", "anyResource": True,
                "keys": {key: {"member": f"{parameter}.{category}.{key.split(':', 1)[1]}"} for key in keys},
                "callerPolicyWhenChained": False})
    return found


# botocore's documentation of the member a replica identity names its parent's Region in: the value's form and how it
# spells the Region.
DEED_VALUE_RE = re.compile(r"\b(?P<prefix>[A-Z]+(?:_[A-Z]+)*_)<REGION> \u2013 Configure DKIM for the identity by "
                           r"replicating the signing attributes of a parent identity in another Amazon Web Services "
                           r"Region, using Deterministic Easy-DKIM \(DEED\)\.")
DEED_REGION_RE = re.compile(r"\bReplace <REGION> with the Amazon Web Services Region of the parent identity, in "
                            r"uppercase with each hyphen replaced by an underscore\.")


def ses_deed_companions(documents: list[dict], source: dict | None, partitions: dict | None = None,
                        models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The action a request creating a replica identity with Deterministic Easy-DKIM (DEED) needs beside its own, from
    the Amazon SES developer guide's page on DEED (`source`, `SES_DEED_PERMISSIONS`): "To use DEED, you need: Standard
    permissions for creating email identities in the replica region. Permission to replicate the DKIM signing key from
    the parent region.", the policy that "allows DKIM signing key replication from a parent identity to specified
    replica regions", granting its action on the parent identity's ARN with its one condition key, and the command
    creating a replica identity, whose values the page says are "the parent domain identity being replicated", "the
    region where the replica domain identity will be created" and "the parent's DKIM signing region". The operation is
    the command's, in botocore's model of its client (`models` by client, botocore's own unless given), each option the
    member botocore's CLI spells so, and the Region one naming no member, as the CLI's own. The action is needed when
    the request gives the parent region's member a value of the form botocore's documentation of it gives ("AWS_SES_<REGION>
    - Configure DKIM for the identity by replicating the signing attributes of a parent identity in another Amazon Web
    Services Region, using Deterministic Easy-DKIM (DEED)"), each of its enum's values of that form naming the Region
    `partitions` (partitions.json, unless given) spells so ("Replace <REGION> with the Amazon Web Services Region of the
    parent identity, in uppercase with each hyphen replaced by an underscore"). It is checked on the operation's
    resource of the action's type in that Region (`regions`), as the example policy's resource is the parent identity
    in the parent's Region, with its condition key taking the Region the request is sent to, the replica region. A
    reference giving no document of the action's namespace gives it none. A policy of other than one statement allowing
    one action on one resource, an action the reference does not list, or lists with other than one resource type or
    other keys than the policy's, a command naming no operation of its client or one the reference does not list for
    it, an option naming no member, a member documented otherwise, a value naming no Region, a note or an example
    value of another form, or a policy resource that is not the parent identity in the parent's Region, fails the
    generation."""
    if not source:
        return {}
    from html import unescape

    from botocore import xform_name
    page = "the Amazon SES developer guide's DEED page"
    statements = source["policy"]["document"].get("Statement") or []
    if len(statements) != 1 or statements[0].get("Effect") != "Allow" \
            or not isinstance(statements[0].get("Action"), str) or not isinstance(statements[0].get("Resource"), str):
        raise ValueError(f"{page} gives an example policy that is not one statement allowing one action on one "
                         f"resource: {statements}")
    statement = statements[0]
    namespace = statement["Action"].split(":", 1)[0]
    document = {each.get("Name"): each for each in documents}.get(namespace)
    if document is None:
        # A reference of some namespaces only, as a verification reads, gives the action's none.
        return {}
    listed = _listed_action(document, namespace, statement["Action"], page)
    types = sorted(resource["Name"] for resource in listed.get("Resources") or [])
    keys = sorted({key for operator in (statement.get("Condition") or {}).values() for key in operator})
    if len(types) != 1 or len(keys) != 1 or keys != sorted(listed.get("ActionConditionKeys") or []):
        raise ValueError(f"{page} allows {statement['Action']} with {keys}, but the reference gives it the resource "
                         f"types {types} and the keys {sorted(listed.get('ActionConditionKeys') or [])}")
    command = source["command"]
    model = _client_model(command["client"], models)
    named = [name for name in model["operations"] if xform_name(name, "-") == command["operation"]]
    listed_operation = {each.get("Name"): each for each in document.get("Operations") or []}.get(
        named[0] if len(named) == 1 else None)
    if listed_operation is None or command["client"] not in _sdk_clients(namespace, listed_operation):
        raise ValueError(f"{page} creates a replica identity with aws {command['client']} {command['operation']}, "
                         f"which names no {command['client']} operation the reference lists")
    operation = named[0]
    request = model["shapes"][model["operations"][operation]["input"]["shape"]]

    def member(shape: dict, option: str) -> str | None:
        found = [name for name in shape.get("members") or {} if xform_name(name, "-") == option.removeprefix("--")]
        return found[0] if len(found) == 1 else None

    roles = {each["role"]: each for each in source["replacements"]}
    identity, replica, parent = roles["parentIdentity"], roles["replicaRegion"], roles["parentRegion"]
    identity_member = member(request, identity["option"])
    structure_member = member(request, parent["option"])
    structure = model["shapes"][request["members"][structure_member]["shape"]] if structure_member else {}
    origin = (structure.get("members") or {}).get(parent.get("field"))
    if identity_member is None or "field" in identity or member(request, replica["option"]) is not None \
            or "field" in replica or origin is None:
        raise ValueError(f"{page} gives the parent identity in {identity['option']}, the replica region in "
                         f"{replica['option']} and the parent region in {parent['option']} {parent.get('field')}, "
                         f"but botocore's {operation} request has no member of the first and the last, or one of the "
                         f"second")
    text = unescape(_documentation_text(origin.get("documentation") or ""))
    form, spelled = DEED_VALUE_RE.search(text), DEED_REGION_RE.search(text)
    note = source["note"]
    if form is None or spelled is None or note["prefix"] != form.group("prefix") \
            or parent["value"] != note["prefix"] + note["region"]:
        raise ValueError(f"botocore documents {structure_member}.{parent['field']} otherwise than a DEED value naming "
                         f"the parent's Region, or {page} gives {parent['value']} and a note of another form")
    by_spelling = {region["id"].upper().replace("-", "_"): region["id"]
                   for partition in (partitions or load_partitions())["partitions"] for region in partition["regions"]}
    regions = {}
    for value in model["shapes"][origin["shape"]].get("enum") or []:
        if value.startswith(form.group("prefix")):
            if value.removeprefix(form.group("prefix")) not in by_spelling:
                raise ValueError(f"botocore gives {structure_member}.{parent['field']} the value {value}, which names "
                                 f"no Region partitions.json holds")
            regions[value] = by_spelling[value.removeprefix(form.group("prefix"))]
    formats = [arn for resource in document.get("Resources") or [] if resource.get("Name") == types[0]
               for arn in resource.get("ARNFormats") or []]
    fits = []
    for arn in formats:
        # The format's own variable past partition, Region and account names the identity.
        own = [name for name in re.findall(r"\$\{(\w+)\}", arn) if name not in ("Partition", "Region", "Account")]
        if len(own) != 1:
            continue
        pattern = re.escape(arn)
        for variable, value in (("Partition", r"aws(?:-[a-z]+)*"),
                                ("Region", re.escape(regions.get(parent["value"], ""))), ("Account", r"\d{12}"),
                                (own[0], re.escape(identity["value"]))):
            pattern = pattern.replace(re.escape("${" + variable + "}"), value)
        fits.append(re.fullmatch(pattern, statement["Resource"]) is not None)
    if parent["value"] not in regions or fits != [True]:
        raise ValueError(f"{page} allows {statement['Action']} on {statement['Resource']}, not the parent identity "
                         f"{identity['value']} in the Region {parent['value']} names, by the reference's {types[0]} "
                         f"ARN format {formats}")
    return {namespace: {operation: [{
        "action": f"{namespace}:{listed['Name']}", "member": f"{structure_member}.{parent['field']}",
        "regions": dict(sorted(regions.items())), "types": types, "keys": {keys[0]: {"region": True}},
        "callerPolicyWhenChained": False}]}}


def _request_structure(model: dict, operation: str, path: list[str]) -> dict | None:
    """The structure at `path` of the operation's request in `model`, each step a member of a structure sent in the
    body; None where there is none."""
    shape = model["shapes"].get((model["operations"].get(operation) or {}).get("input", {}).get("shape", ""), {})
    for step in path:
        member = (shape.get("members") or {}).get(step) if shape.get("type") == "structure" else None
        if member is None or member.get("location"):
            return None
        shape = model["shapes"][member["shape"]]
    return shape if shape.get("type") == "structure" else None


def _name_words(name: str) -> list[str]:
    """A member's, an action's or an operation's name as its words, lowercased: `mutualTlsAuthentication` is mutual,
    tls, authentication; `PATCH` is one word."""
    return [word.lower() for word in re.findall(r"[A-Z]+(?![a-z])|[A-Z]?[a-z]+|\d+", name)]


def _noun(operation: str) -> str:
    """An operation's name without its first word: `DomainName` of `DeleteDomainName`."""
    return "".join(re.findall(r"[A-Z]+(?![a-z])|[A-Z]?[a-z]+|\d+", operation)[1:])


def _ends_alike(words: list[str], other: list[str]) -> bool:
    """Whether one list of words ends with the other: `includedPortalProduct` with `PortalProduct`, `PrivateDomainName`
    with `domainName`."""
    shorter = min(len(words), len(other))
    return shorter > 0 and words[len(words) - shorter:] == other[len(other) - shorter:]


def _shape_members(model: dict, reference: dict | None) -> dict[str, dict]:
    """The members of the structure `reference` names in `model`; none for none."""
    return (model["shapes"].get((reference or {}).get("shape", ""), {}).get("members") or {}) if reference else {}


def _record_members(model: dict, operation: str) -> dict[str, dict]:
    """The members of the record of the resource the operation acts on, as botocore models it: the operation's output,
    or where that holds none, the output of the read of its name's noun (`GetPortal`'s for `PublishPortal`)."""
    members = _shape_members(model, model["operations"][operation].get("output"))
    read = model["operations"].get("Get" + _noun(operation))
    return members or (_shape_members(model, read.get("output")) if read else {})


def _arn_paths(model: dict, members: dict[str, dict], types: list[str],
               own: str | None = None) -> list[tuple[str, list[str]]]:
    """The paths of the members, or each element of a list member, holding an ARN of one of `types` by their name: a
    string member named for the type, its last words the type's or the type's its own, followed by `Arn`, or a list of
    them named so followed by `Arns`, each with the types its name gives (`includedPortalProductArns.*` of
    `PortalProduct`, `domainNameArn` of `PrivateDomainName`). A record's member named for the record's own noun
    (`own`), as a domain name's `domainNameArn` is, is the ARN of the resource itself, not one it holds."""
    found = []
    for name, member in sorted(members.items()):
        words = _name_words(name)
        shape = model["shapes"][member["shape"]]
        listed = shape.get("type") == "list" and model["shapes"][shape["member"]["shape"]].get("type") == "string"
        if member.get("location") or not words or words[-1] != ("arns" if listed else "arn") \
                or not listed and shape.get("type") != "string" or own is not None and words[:-1] == _name_words(own):
            continue
        named = [each for each in types if _ends_alike(_name_words(each), words[:-1])]
        if named:
            found.append((member.get("locationName", name) + (".*" if listed else ""), named))
    return found


def _patch_ops(model: dict, members: dict[str, dict]) -> list[str] | None:
    """The `op` values a request's patch operations take, botocore's enum of them, where the request carries patch
    operations naming a path; None otherwise."""
    patch = members.get("patchOperations")
    if patch is None or patch.get("location"):
        return None
    shape = model["shapes"][patch["shape"]]
    element = model["shapes"][shape["member"]["shape"]] if shape.get("type") == "list" else {}
    fields = element.get("members") or {}
    if not {"op", "path"} <= set(fields):
        return None
    return list(model["shapes"][fields["op"]["shape"]].get("enum") or [])


def apigateway_companions(documents: list[dict], source: dict | None, roles: dict | None,
                          renamed: dict[str, dict[str, str]] | None = None,
                          models: dict[str, dict] | None = None) -> tuple[dict[str, dict[str, list[dict]]],
                                                                          list[str]]:
    """The actions an API Gateway operation needs beside the one its route's method names, and the member of its
    request each guards, with the actions the reference lists for an operation that no source binds to a member.

    The Service Reference lists each operation of the namespace whose clients' pages `source` describes
    (`APIGATEWAY_AUTHORIZATION`) with the action of each method its routes use, in v1 and v2 alike, beside actions AWS
    checks only when the request carries what they guard. Each such action of the namespace, but the one the operation
    is authorized as (`renamed`, the authorized actions), for each client the reference lists the operation for, read in
    botocore's model of it (`models` by client, botocore's own unless given), is bound to the member of the record of
    the resource the operation acts on (`_record_members`) it guards:

    - by its name, `Update` followed by the record's noun and the member's name: `UpdateRestApiPolicy` guards a REST
      API's `policy`, `UpdateDomainNameManagementPolicy` a domain name's `managementPolicy`;
    - else by the types the reference gives it, where the request names an ARN of one of them in a member named for it
      (`_arn_paths`): `GetPortalProduct` on the portal products `includedPortalProductArns` names,
      `CreateAccessAssociation` on the private domain name `domainNameArn` names (`on`, `types`), or the record of the
      resource the request names holds one (`held`, `types`): the products of the portal `PublishPortal` publishes;
    - else by its description in the Service Authorization Reference, where the words of one member of the record,
      the one naming the record itself aside, are in it: `AddCertificateToDomain` "add certificates for mutual TLS
      authentication to a domain name" guards `mutualTlsAuthentication`.

    The request sets the member it carries (`member`), or a patch operation at the member's path or a path under it
    (`patchOperations[path=/policy].op`), as `roles`' patch path description (`APIGATEWAY_ROLES`) says a patch
    operation names a property ("the path for this property is /name", "the path for the child/name property will be
    /name/child~1name"), or the OpenAPI definition its body is (`roles`' documents) gives the member in the extension
    of its name the guide's page says gives it for the record's noun ("x-amazon-apigateway-policy: Specifies a
    resource policy for a REST API"), as a key of the definition. An action whose first word is a value of the patch
    operation's `op` (`AddCertificateToDomain`, `RemoveCertificateFromDomain`) is needed by a patch operation of that
    `op` alone (`values`). Where the operation lists two actions bound to the member, a request setting it with no
    such `op` gives neither, as no source says which; where it lists one and its request carries no such member but
    names the resource, it is needed where the resource holds the member (`held`): `DeleteDomainName`'s
    `RemoveCertificateFromDomain`.

    And the action the developer guide names for updating a resource's tags ("To update the tags for a resource, the
    user must have PATCH permissions for that resource"), where the reference lists it beside the route's method of an
    operation whose request carries tags or the keys of tags, on the resource the ARN in its URI names (`on`, of the
    types the reference gives the action). Every other action of the namespace listed beside an operation's own, but
    the method of a route of the operation's, is returned unbound, as `<operation> (<client>): <action>`."""
    if not source:
        return {}, []
    descriptions: dict[str, str] = {}
    for entry in source["actions"]:
        if descriptions.setdefault(entry["action"], entry["description"]) != entry["description"]:
            raise ValueError(f"the Service Authorization Reference describes {entry['action']} two ways")
    clients = {entry["model"] for entry in source["actions"]}
    patch_model = ((roles or {}).get("patchPath") or {}).get("model")
    definitions = {(entry["model"], entry["operation"]): entry["member"]
                   for entry in (roles or {}).get("documents", [])}
    extension = source["policy"]["extension"]
    extension_words = re.findall(r"[a-z0-9]+", source["policy"]["description"].lower())
    found: dict[str, dict[str, list[dict]]] = {}
    unbound: set[str] = set()
    for document in documents:
        namespace = document.get("Name")
        actions = {action.get("Name"): action for action in document.get("Actions") or []}
        for operation in document.get("Operations") or []:
            name = operation["Name"]
            listed = sorted({action for service, action in _authorized_actions(namespace, operation)
                             if service == namespace})
            sdks = sorted(_sdk_clients(namespace, operation) & clients)
            models_of = {client: _client_model(client, models) for client in sdks}
            route_methods = {client: model["operations"][name]["http"]["method"]
                             for client, model in models_of.items() if name in model["operations"]}
            for client, method in route_methods.items():
                model = models_of[client]
                spec = model["operations"][name]
                request = _shape_members(model, spec.get("input"))
                payload = model["shapes"].get((spec.get("input") or {}).get("shape", ""), {}).get("payload")
                record = _record_members(model, name)
                noun = _noun(name)
                ops = _patch_ops(model, request) if patch_model == client else None
                labels = {member_name: member.get("locationName", member_name)
                          for member_name, member in request.items() if member.get("location") == "uri"}
                methods = {each["http"]["method"] for each in model["operations"].values()}
                own = (renamed or {}).get(namespace, {}).get(name, f"{namespace}:{name}").split(":", 1)[1]
                tagging = source["tagging"]["action"]
                tags = [member for member in request if _name_words(member) in (["tags"], ["tag", "keys"])]
                arns = [label for member_name, label in labels.items() if _name_words(member_name)[-1:] == ["arn"]]
                bound: dict[str, tuple[str, str]] = {}
                for action in listed:
                    if action in (own, name) or action in route_methods.values():
                        continue
                    if action in methods:
                        if action != tagging or not tags or len(arns) != 1:
                            unbound.add(f"{name} ({client}): {action}")
                        continue
                    types = sorted(resource["Name"] for resource in (actions.get(action) or {}).get("Resources") or [])
                    named = next((member for member in record if action == "Update" + noun + member[:1].upper()
                                  + member[1:]), None)
                    on = _arn_paths(model, request, types)
                    held = _arn_paths(model, record, types, noun) if labels else []
                    if named is not None:
                        bound[action] = ("named", named)
                    elif on or held:
                        for path, of_types in on or held:
                            entry = {"action": f"{namespace}:{action}", "member": path, "on": [path],
                                     "types": of_types} if on else \
                                {"action": f"{namespace}:{action}", "held": path.removesuffix(".*"),
                                 "types": of_types}
                            _new_companion(found, namespace, name, {**entry, "callerPolicyWhenChained": False})
                        continue
                    else:
                        words = re.findall(r"[a-z0-9]+", descriptions.get(action, "").lower())
                        described = [member for member in record if _name_words(member) != _name_words(noun)
                                     and _phrase_in(_name_words(member), words)]
                        if len(described) == 1:
                            bound[action] = ("described", described[0])
                        else:
                            unbound.add(f"{name} ({client}): {action}")
                for action, (kind, member) in bound.items():
                    sharing = [other for other, (_, held_member) in bound.items() if held_member == member]
                    verb = _name_words(action)[0]
                    sent = record[member].get("locationName", member)
                    entry: dict | None = None
                    if member in request and not request[member].get("location") and len(sharing) == 1:
                        entry = {"member": request[member].get("locationName", member)}
                    elif ops is not None and (kind == "named" or verb in ops):
                        entry = {"member": f"patchOperations[path=/{sent}].op",
                                 **({"values": [verb]} if kind == "described" else {})}
                    elif definitions.get((client, name)) == payload and payload is not None \
                            and extension.split("-")[-1] == sent \
                            and _phrase_in(_name_words(noun), extension_words):
                        entry = {"member": extension}
                    elif member not in request and labels and len(sharing) == 1 and kind == "described":
                        entry = {"held": sent}
                    if entry is None:
                        unbound.add(f"{name} ({client}): {action}")
                        continue
                    _new_companion(found, namespace, name, {"action": f"{namespace}:{action}", **entry,
                                                            "callerPolicyWhenChained": False})
                if tagging in listed and tagging != method and tags and len(arns) == 1:
                    types = sorted(resource["Name"] for resource in (actions.get(tagging) or {}).get("Resources")
                                   or [])
                    _new_companion(found, namespace, name, {"action": f"{namespace}:{tagging}",
                                                            "member": "/" + arns[0], "on": ["/" + arns[0]],
                                                            "types": types, "callerPolicyWhenChained": False})
    return found, sorted(unbound)


def _new_companion(found: dict, namespace: str, operation: str, companion: dict) -> None:
    """Add `companion` to the operation's, where another client's request has not already given the same one."""
    needed = found.setdefault(namespace, {}).setdefault(operation, [])
    if companion not in needed:
        needed.append(companion)


def _phrase_in(words: list[str], text_words: list[str]) -> bool:
    """Whether `words` are, one after another, among `text_words`."""
    return bool(words) and any(text_words[index:index + len(words)] == words
                               for index in range(len(text_words) - len(words) + 1))


def bedrock_scope_companions(documents: list[dict], source: dict | None,
                             models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions a caller needs beside an operation's own at the organization and project scopes of Amazon Bedrock's
    trusted access programs and their data retention storage (`source`, `BEDROCK_SCOPE_PERMISSIONS`). Each
    operation whose API reference page says it needs "management-account or Bedrock-specific delegated-administrator
    authority" needs the action the programs page says the caller needs for the organization scope ("The caller needs
    permission for organizations:DescribeOrganization") on every request, checked on `*`. Each row of a program page's
    caller permissions gives the operations the reference authorizes as an action its wildcard names
    (`bedrock:*OrganizationDataRetentionStorage`) the other actions it names, for a request whose URI's label the row's
    storage path gives a value (`/modelProvider` `openai`), on what the row names them on: `*`, where the reference
    gives the action no resource type, or the resources of the type whose ARN it names, which the reference gives both
    actions. The URI is botocore's for the client the reference lists the operation for (`models` by client, botocore's
    own unless given). The action a caller in a delegated administrator account also needs is left out: no page says
    which service principal Bedrock's delegated administrators are registered for. A row whose wildcard names no
    action, whose path no such operation's URI takes or pins no label of, or that names an action on something the
    reference does not give it, fails the generation."""
    if not source:
        return {}
    documents_by_name = {document.get("Name"): document for document in documents}
    found: dict[str, dict[str, list[dict]]] = {}
    scope = source["organizationScope"]
    action = scope["action"]
    listed = _listed_action(documents_by_name.get(action.split(":", 1)[0]) or {}, action.split(":", 1)[0], action,
                            scope["page"])
    if listed.get("Resources") or listed.get("ActionConditionKeys"):
        raise ValueError(f"{scope['page']} says the caller needs {action}, which the reference gives a resource type "
                         f"or a condition key the page does not say the request names")
    for entry in scope["operations"]:
        owners = [document.get("Name") for document in documents
                  if entry["operation"] in {operation.get("Name") for operation in document.get("Operations") or []}]
        if len(owners) != 1:
            raise ValueError(f"API_{entry['operation']}.html says '{entry['sentence']}', but the reference lists "
                             f"{len(owners)} namespaces' operation of that name")
        _companion_entry(found, owners[0], entry["operation"],
                         {"action": f"{action.split(':', 1)[0]}:{listed['Name']}", "always": True,
                          "anyResource": True, "keys": {}, "callerPolicyWhenChained": False})
    for row in source["storage"]:
        if not row["also"]:
            continue
        namespace, wildcard = row["own"].split(":", 1)
        document = documents_by_name.get(namespace)
        if document is None:
            continue
        actions = {each.get("Name") for each in document.get("Actions") or []
                   if fnmatch.fnmatchcase(each.get("Name", ""), wildcard)}
        # The row's operations are those one action its wildcard names authorizes, whatever else the reference lists
        # beside it (bedrock:CallWithBearerToken, for a call made with an API key).
        operations = [(operation, own[0]) for operation in document.get("Operations") or []
                      for own in [[name for service, name in _authorized_actions(namespace, operation)
                                   if service == namespace and name in actions]] if len(own) == 1]
        pinned = []
        for operation, own in operations:
            clients = _sdk_clients(namespace, operation)
            model = _client_model(clients.pop(), models) if len(clients) == 1 else None
            uri = ((model or {}).get("operations", {}).get(operation["Name"]) or {}).get("http", {}).get("requestUri")
            labels = _uri_labels(uri, row["path"]) if uri else None
            if labels is None or len(labels) != 1:
                raise ValueError(f"{row['page']} gives {row['own']} the storage path {row['path']}, which botocore's "
                                 f"URI of {operation['Name']} ({uri}) does not take with one label's value")
            pinned.append((operation, own, *next(iter(labels.items()))))
        if not pinned:
            raise ValueError(f"{row['page']} gives the caller permissions {row['own']}, which names no operation the "
                             f"reference authorizes as one action")
        where = row["where"]
        for also in row["also"]:
            other = documents_by_name.get(also.split(":", 1)[0])
            if other is None:
                raise ValueError(f"{row['page']} names {also}, but the reference gives no document for its namespace")
            needed = _listed_action(other, also.split(":", 1)[0], also, row["page"])
            types = sorted(resource["Name"] for resource in needed.get("Resources") or [])
            spelled = f"{also.split(':', 1)[0]}:{needed['Name']}"
            for operation, own, label, value in pinned:
                acted = {resource["Name"] for each in document.get("Actions") or [] if each.get("Name") == own
                         for resource in each.get("Resources") or []}
                if where["on"] == "*":
                    if types:
                        raise ValueError(f"{row['page']} names {spelled} on *, but the reference gives it the "
                                         f"resource types {types}")
                    companion = {"action": spelled, "member": "/" + label, "values": [value], "anyResource": True,
                                 "keys": {}, "callerPolicyWhenChained": False}
                elif where["type"] in types and where["type"] in acted:
                    companion = {"action": spelled, "member": "/" + label, "values": [value],
                                 "types": [where["type"]], "callerPolicyWhenChained": False}
                else:
                    raise ValueError(f"{row['page']} names {spelled} on the {where['type']} ARN, but the reference "
                                     f"does not give it and {operation['Name']}'s action that type")
                _companion_entry(found, namespace, operation["Name"], companion)
    return found


def _fits(arn: str, arn_format: str) -> bool:
    """Whether `arn` is one the reference's `arn_format` describes, each of its variables standing for a nonempty
    value."""
    pattern = "".join(".+" if part.startswith("${") else re.escape(part)
                      for part in re.split(r"(\$\{[^}]+\})", arn_format))
    return re.fullmatch(pattern, arn) is not None


def _may_fit(arn: str, arn_format: str) -> bool:
    """Whether `arn`, a policy's resource whose `*` stands for any text, names an ARN `arn_format` describes, field by
    field: MSK's "topic/MyTestCluster/*" one of "topic/${ClusterName}/${ClusterUuid}/${TopicName}", whose last two
    variables its `*` spans."""
    fields, described = arn.split(":", 5), arn_format.split(":", 5)
    return arn == "*" or len(fields) == len(described) and all(map(_field_may_fit, fields, described))


def _field_may_fit(field: str, field_format: str) -> bool:
    """`_may_fit` for one field: whether some text is both what `field` names and what `field_format` describes, each
    of its variables standing for a nonempty value."""
    # One token a character: itself, ANY for one that may be any, MANY for any number of those.
    any_one, many = object(), object()
    named = [many if each == "*" else each for each in field]
    described = [token for part in re.split(r"(\$\{[^}]+\})", field_format)
                 for token in ((any_one, many) if part.startswith("${") else part)]
    reached = {(0, 0)}
    pending = [(0, 0)]
    while pending:
        i, j = pending.pop()
        if i == len(named) and j == len(described):
            return True
        left = named[i] if i < len(named) else None
        right = described[j] if j < len(described) else None
        steps = []
        if left is many or right is many:
            # A run ends, or takes the other side's next character.
            steps += [(i + 1, j)] if left is many or left is not None else []
            steps += [(i, j + 1)] if right is many or right is not None else []
        elif left is not None and right is not None and (right is any_one or left == right):
            steps.append((i + 1, j + 1))
        fresh = [step for step in steps if step not in reached]
        reached.update(fresh)
        pending.extend(fresh)
    return False


def _named_type(resources: str, types: set[str]) -> str | None:
    """The one resource type whose name `resources`, a guide's words for a kind of resource, spells with its words run
    together ("replication groups" spells replicationgroup, "serverless caches with a VPC endpoint" serverlesscache);
    none when it spells none or several."""
    joined = re.sub(r"\s+", "", resources).lower()
    named = [name for name in types if joined.startswith(name.lower())]
    return named[0] if len(named) == 1 else None


def _listed_action(document: dict, namespace: str, action: str, page: str | None = None) -> dict:
    """The reference's action of `namespace` that a guide's `action` names, letter case aside; `page` names the guide's
    page in the error, its namespace's IAM authentication token page unless given."""
    named = action.split(":", 1)[1]
    listed = [entry for entry in document.get("Actions") or [] if entry.get("Name", "").lower() == named.lower()]
    if len(listed) != 1:
        raise ValueError(f"{page or f'the IAM authentication token page of {namespace}'} names {action}, which the "
                         f"reference does not list")
    return listed[0]


def _auth_token_example_fit(document: dict, namespace: str, actions: list[dict],
                            statements: list[dict]) -> tuple[list[str], list[str]]:
    """The resources the example `statements` grant a token connection's `actions` on, and those of them that fit the
    ARN format of no resource type the reference lists for an action their own statement grants: one action's type
    does not make an ARN fit for another."""
    by_name = {f"{namespace}:{action['Name']}".lower(): action for action in actions}
    granted: list[str] = []
    unfit: list[str] = []
    for statement in statements:
        named = statement["Action"] if isinstance(statement["Action"], list) else [statement["Action"]]
        types = {resource.get("Name") for name in named for resource in
                 (by_name.get(name.lower()) or {}).get("Resources") or []}
        formats = [arn_format for resource in document.get("Resources") or [] if resource.get("Name") in types
                   for arn_format in resource.get("ARNFormats") or []]
        resources = [statement["Resource"]] if isinstance(statement["Resource"], str) else statement["Resource"]
        granted.extend(resources)
        unfit.extend(arn for arn in resources if not any(_fits(arn, arn_format) for arn_format in formats))
    return granted, unfit


def auth_tokens(documents: list[dict], source: dict | None) -> dict[str, dict]:
    """The action an IAM authentication token needs to connect to a cache, cluster or database of each namespace, from
    the ElastiCache, MemoryDB, RDS and Aurora DSQL guides (`source`, `load_auth_token_permissions`): the action each
    page's sentence names, as the Service Reference spells it ("The IAM identity needs an associated policy to grant
    the elasticache:Connect action to the ElastiCache cache and ElastiCache user"), and the action it names for a
    database role of its own, by that role ("Use dsql:DbConnectAdmin if you're using the admin role"). The reference
    has to list each action for the page's namespace, and every resource an example statement grants on has to fit the
    ARN format of a resource type the reference lists for an action that statement grants; anything else fails the
    generation, as the page no longer says one thing. The global condition keys each of the page's sentences lists ("When using IAM
    authentication with replication groups, aws:SourceIp and aws:ResourceTag/%s (from associated replication groups
    and users) are supported") go to the one resource type of those actions the sentence's resources spell,
    `_named_type`; a sentence spelling none, several or one already given fails it too."""
    if not source:
        return {}
    documents_by_name = {document.get("Name"): document for document in documents}
    tokens: dict[str, dict] = {}
    for entry in source["namespaces"]:
        namespace = entry["namespace"]
        document = documents_by_name.get(namespace)
        if document is None:
            raise ValueError(f"the IAM authentication token page of {namespace} names {entry['action']}, but the "
                             f"reference gives no document for {namespace}")
        listed = _listed_action(document, namespace, entry["action"])
        roles = {role["role"]: _listed_action(document, namespace, role["action"]) for role in entry.get("roles") or []}
        if len(roles) != len(entry.get("roles") or []) or any(role is listed for role in roles.values()):
            raise ValueError(f"the IAM authentication token page of {namespace} names a database role twice, or the "
                             f"action for every other role for one")
        types = {resource.get("Name") for action in [listed, *roles.values()]
                 for resource in action.get("Resources") or []}
        granted, unfit = _auth_token_example_fit(document, namespace, [listed, *roles.values()], entry["example"])
        if not granted or unfit:
            raise ValueError(f"the IAM authentication token page of {namespace} grants {entry['action']} on {unfit}, "
                             f"which fit no resource type the reference lists for it")
        if namespace in tokens:
            raise ValueError(f"the IAM authentication token pages name an action for {namespace} twice")
        context: dict[str, list[str]] = {}
        for sentence in entry.get("contextKeys") or []:
            named_type = _named_type(sentence["resources"], types)
            if named_type is None or named_type in context or not sentence["keys"]:
                raise ValueError(f"the IAM authentication token page of {namespace} lists condition keys for "
                                 f"{sentence['resources']!r}, which spells no one resource type the reference lists "
                                 f"for {entry['action']} that no other sentence gives keys")
            context[named_type] = list(sentence["keys"])
        tokens[namespace] = {"action": f"{namespace}:{listed['Name']}", "contextKeys": dict(sorted(context.items())),
                             "roles": {role: f"{namespace}:{action['Name']}" for role, action in sorted(roles.items())}}
    return dict(sorted(tokens.items()))


def response_members(namespace: str) -> dict[str, dict[str, str | None]]:
    """The members of each operation's response in botocore's model of the namespace, each with the header botocore
    returns it in, none for one it does not."""
    return _members(namespace, "output")


def _members(namespace: str, side: str) -> dict[str, dict[str, str | None]]:
    """The members of each operation's request (`input`) or response (`output`) in botocore's model of the namespace,
    each with the header botocore sends it in, none for one it does not."""
    return {name: {member: shape.get("locationName") if shape.get("location") == "header" else None
                   for member, shape in members.items()}
            for name, members in _member_shapes(namespace, side).items()}


def _member_shapes(namespace: str, side: str) -> dict[str, dict[str, dict]]:
    """The members of each operation's request (`input`) or response (`output`) in botocore's model of the namespace,
    each with its member shape, where botocore gives where the member is sent (`location`, `locationName`). The one
    walk of the model `_members` and `request_placements` read."""
    data, _ = resolve_botocore_data(None)
    model = load_model(latest_model_dir(data, namespace))
    return {name: model["shapes"][operation[side]["shape"]].get("members", {})
            for name, operation in model["operations"].items() if side in operation}


def _header(members: dict[str, str | None] | set[str], member: str) -> dict:
    """The header botocore sends `member` in, as `header`, where `members` gives one."""
    header = members.get(member) if isinstance(members, dict) else None
    return {"header": header} if header else {}


def returned_only_if(documents: list[dict], source: dict | None,
                     responses: dict[str, dict[str, set[str] | dict[str, str | None]]] | None = None,
                     page: dict | None = None) -> dict[str, dict[str, list[dict]]]:
    """The members an operation's response carries only when its caller is allowed an action beside its own, from an
    API reference's response elements (`source`, `load_response_permissions`): "Lambda returns tag data only if you
    have explicit allow permissions for lambda:ListTags" (GetFunction's Tags). Each is the element, where botocore's
    response of the operation has a member of that name (`responses` by namespace, `response_members` unless given),
    and the action, where the Service Reference lists it among the operation's actions; the operation's handler
    leaves the member out of a response to a caller not allowed the action on what the operation reads. And from the
    S3 user guide's conditionally required rows (`page`, `load_s3_required`), each row whose words name one member of
    the operation's response as the generators' names go (`stem`: Object Lock legal hold status is
    `ObjectLockLegalHoldStatus`), with each of its actions likewise. Each names the header botocore returns its member
    in, where it does."""
    from regen_iam_request_resources import stem
    found: dict[str, dict[str, list[dict]]] = {}
    for document in documents:
        namespace = document.get("Name")
        operations = {operation.get("Name"): operation for operation in document.get("Operations") or []}
        entries = [(entry["operation"], entry["element"], entry["action"]) for entry in (source or {}).get(
            "returnedOnlyIf", []) if entry["action"].split(":", 1)[0] == namespace]
        rows = [(name, row["when"], action) for name, entry in (page or {}).items() if namespace == "s3"
                for row in entry.get("conditional", []) if "when" in row
                for action in row["actions"] if action.split(":", 1)[0] == namespace]
        if not entries and not rows:
            continue
        members = (responses or {}).get(namespace)
        if members is None:
            members = response_members(namespace)
        for name, words, action in rows:
            named = [member for member in sorted(members.get(name, set())) if stem(member) == stem(words)]
            if len(named) == 1:
                entries.append((name, named[0], action))
        for name, element, action in entries:
            operation = operations.get(name)
            authorized = set() if operation is None else {
                f"{service}:{each}" for service, each in _authorized_actions(namespace, operation)}
            gated = members.get(name, set())
            gate = {"member": element, "action": action, **_header(gated, element)}
            if action not in authorized or element not in gated \
                    or gate in found.get(namespace, {}).get(name, []):
                continue
            found.setdefault(namespace, {}).setdefault(name, []).append(gate)
    return {namespace: {operation: sorted(gates, key=lambda gate: (gate["member"], gate["action"]))
                        for operation, gates in sorted(operations.items())}
            for namespace, operations in sorted(found.items())}


def conditionally_required(documents: list[dict], page: dict | None) -> dict[str, dict[str, list[str]]]:
    """The actions the S3 user guide marks conditionally required for each S3 operation (`page`, `load_s3_required`),
    where the Service Reference lists them among the operation's actions, whatever the row says needs them: a delete
    needs s3:BypassGovernanceRetention "if you want to delete an object that's protected by governance mode", which S3
    decides on the object the request deletes, not on what the request sets."""
    found: dict[str, list[str]] = {}
    for document in documents:
        if document.get("Name") != "s3":
            continue
        operations = {operation.get("Name"): operation for operation in document.get("Operations") or []}
        for name, entry in (page or {}).items():
            operation = operations.get(name)
            if operation is None:
                continue
            authorized = {f"{service}:{each}" for service, each in _authorized_actions("s3", operation)}
            needed = sorted({action for row in entry.get("conditional", []) for action in row["actions"]
                             if action in authorized})
            if needed:
                found[name] = needed
    return {"s3": dict(sorted(found.items()))} if found else {}


def _leaves(model: dict, shape: str, path: str = "") -> list[tuple[str, dict]]:
    """Each member a structure of botocore's `model` holds, a structure's members named after it as one name
    (`EventHoldDuration` then `Days` is `EventHoldDurationDays`), with its shape; a list or a map holds none."""
    found = []
    for name, spec in model["shapes"][shape].get("members", {}).items():
        held = model["shapes"][spec["shape"]]
        if held.get("type") == "structure":
            found += _leaves(model, spec["shape"], path + name)
        elif held.get("type") not in ("list", "map"):
            found.append((path + name, held))
    return found


def setting_headers(documents: list[dict], page: dict | None, permissions: dict | None, required: dict,
                    model: dict | None = None) -> dict[str, dict[str, list[dict]]]:
    """The request headers that set what an action the S3 user guide marks conditionally required for an S3 operation
    governs, where no member the row names reads them (`required`, the `conditionallyRequired` section): for each
    operation, each such action with the headers of botocore's S3 `model` (`s3_model`, unless given) that set it.

    A row naming a member ("the object access control list (ACL)" is `ACL`) is read with the action's own operation's
    page in the S3 API reference (`permissions`, `load_s3_api_permissions`), which gives the ways its request sets
    what the action governs, each with its headers ("Specify a canned ACL with the x-amz-acl request header", "Specify
    access permissions explicitly with the x-amz-grant-read, ... headers"): the way holding the member's header is the
    row's, and the headers of each other way the operation's request takes set it too, with each header of the action's
    own operation botocore documents in the words its documentation of every header of those ways opens with
    (`documented_alike`). A row naming none ("Required if
    you want to set an Object Lock retention configuration") is read with the request the action's own operation
    sends: a header member of the operation sets what the action governs where its name ends with the name of a
    member of that request's body, of the same type, with the same values where either names any (`ObjectLockMode`
    and PutObjectRetention's `Retention.Mode`). A row whose member's header no way holds fails rather than reading
    the other ways as another setting's."""
    rows = {name: [row for row in entry.get("conditional", []) if any(
        action in required.get("s3", {}).get(name, []) for action in row["actions"])]
        for name, entry in (page or {}).items()}
    if not any(rows.values()):
        return {}
    if model is None:
        model = load_model(latest_model_dir(resolve_botocore_data(None)[0], "s3"))
    shapes = model["shapes"]
    methods = {each["operation"]: each["methods"] for each in (permissions or {}).get("settingMethods") or []}
    found: dict[str, list[dict]] = {}
    for name, named in sorted(rows.items()):
        operation = model["operations"].get(name)
        if operation is None or "input" not in operation:
            continue
        headers = {member: spec for member, spec in shapes[operation["input"]["shape"]]["members"].items()
                   if spec.get("location") == "header"}
        for row in named:
            for action in row["actions"]:
                own = model["operations"].get(action.split(":", 1)[1])
                if action not in required["s3"].get(name, []) or own is None or "input" not in own:
                    continue
                if "when" in row:
                    if row["when"] not in headers:
                        continue
                    held = headers[row["when"]]["locationName"]
                    ways = methods.get(action.split(":", 1)[1]) or []
                    if not ways:
                        continue
                    if not any(held in way["headers"] for way in ways):
                        raise ValueError(f"the S3 API reference gives {action}'s ways to set access permissions "
                                         f"{ways}, none of which is {name}'s {row['when']} header {held}")
                    own_way = {header for way in ways if held in way["headers"] for header in way["headers"]}
                    others = {header for way in ways if held not in way["headers"] for header in way["headers"]}
                    others |= documented_alike(model, own["input"]["shape"], others) - own_way
                    setting = [spec["locationName"] for spec in headers.values() if spec["locationName"] in others]
                else:
                    request = shapes[own["input"]["shape"]]
                    body = request.get("payload")
                    if body is None or shapes[request["members"][body]["shape"]].get("type") != "structure":
                        continue
                    leaves = _leaves(model, request["members"][body]["shape"])
                    setting = [spec["locationName"] for member, spec in headers.items()
                               if any(member.endswith(leaf) and shapes[spec["shape"]].get("type") == kind.get("type")
                                      and shapes[spec["shape"]].get("enum") == kind.get("enum")
                                      for leaf, kind in leaves)]
                if setting:
                    found.setdefault(name, []).append({"action": action, "headers": sorted(setting)})
    return {"s3": {name: sorted(entries, key=lambda each: each["action"]) for name, entries in sorted(found.items())}} \
        if found else {}


def documented_alike(model: dict, shape: str, named: set[str]) -> set[str]:
    """The headers of the request `shape` whose botocore documentation opens with the words its documentation of every
    header `named` opens with, at least two of them: PutBucketAcl's and PutObjectAcl's pages give the way to set access
    permissions explicitly with x-amz-grant-read, x-amz-grant-read-acp, x-amz-grant-write-acp and
    x-amz-grant-full-control, each documented "Allows grantee ...", and botocore documents the operations'
    x-amz-grant-write in those words too. Nothing where the headers share fewer words."""
    members = {spec["locationName"]: _opening(spec.get("documentation", ""))
               for spec in model["shapes"][shape]["members"].values() if spec.get("location") == "header"}
    openings = [members[header] for header in named if header in members]
    if not openings:
        return set()
    shared = 0
    while all(len(words) > shared and words[shared] == openings[0][shared] for words in openings):
        shared += 1
    if shared < 2:
        return set()
    return {header for header, words in members.items() if words[:shared] == openings[0][:shared]}


def _opening(documentation: str) -> list[str]:
    """The words of the first paragraph of a botocore documentation string."""
    first = re.search(r"<p>(.*?)</p>", documentation, re.S)
    return re.sub(r"<[^>]+>", " ", first.group(1) if first else documentation).split()


# The sentence botocore documents an operation that needs no permission with: GetCallerIdentity's "No permissions are
# required to perform this operation." and GetSessionToken's "No permissions are required for users to perform this
# operation."
WITHOUT_PERMISSIONS_RE = re.compile(r"\bNo permissions are required (?:for [a-z]+ )?to perform this operation\.")


def without_permissions(documents: list[dict],
                        documentation: dict[str, dict[str, str]] | None = None) -> dict[str, str]:
    """The actions no permission is needed for, each with the sentence its operation's botocore documentation says so
    in, sorted by action: GetCallerIdentity's "No permissions are required to perform this operation", and
    GetSessionToken's "No permissions are required for users to perform this operation". Every operation of every
    client the Service Reference lists it for is read, in the client's latest botocore model; `documentation` gives each
    client's operations' documentation instead. An operation documented so whose action the reference does not give as
    one fails rather than leaving its action checked."""
    if documentation is None:
        data, _ = resolve_botocore_data(None)
        clients = {client for document in documents for operation in document.get("Operations") or []
                   for client in _sdk_clients(document.get("Name"), operation)}
        documentation = {client: {name: spec.get("documentation", "") for name, spec in
                                  load_model(latest_model_dir(data, client))["operations"].items()}
                         for client in sorted(clients)
                         if (data / client).is_dir() and latest_version(data / client) is not None}
    consoles = console_namespaces(documents)
    tagging = tagging_actions(documents)
    found = {}
    for document in documents:
        namespace = document.get("Name")
        for operation in document.get("Operations") or []:
            for client in sorted(_sdk_clients(namespace, operation)):
                text = " ".join(re.sub(r"<[^>]+>", " ",
                                       (documentation.get(client) or {}).get(operation["Name"], "")).split())
                sentence = WITHOUT_PERMISSIONS_RE.search(text)
                if sentence is None:
                    continue
                counted = _counted_actions(namespace, _authorized_actions(namespace, operation), consoles, tagging)
                if len(counted) != 1:
                    raise ValueError(f"botocore documents {client}'s {operation['Name']} as needing no permission, "
                                     f"which the Service Reference gives the actions {counted}, not one")
                found[f"{counted[0][0]}:{counted[0][1]}"] = sentence.group(0)
    return dict(sorted(found.items()))



# The sentence botocore documents an operation's need of another action on a resource its request names with ("You also
# need lambda:InvokeFunction permissions on the rotation function."), and the words botocore documents the member naming
# that resource with ("the ARN of the Lambda rotation function").
NEEDED_ON_RE = re.compile(r"\bYou also need (?P<action>[a-z0-9-]+:[A-Za-z0-9]+) permissions? on the "
                          r"(?P<words>[a-z ]+?)\.")


def _naming_member_re(words: str) -> re.Pattern:
    return re.compile(r"\bARN of the (?:[A-Za-z]+ )*?" + re.escape(words) + r"\b")


def needed_on(documents: list[dict],
              models: dict[str, dict] | None = None) -> dict[str, dict[str, dict[str, list[str]]]]:
    """The actions an operation needs beside its own on a resource its request names, by namespace, operation and the
    member naming it, from each operation's botocore documentation: RotateSecret's "You also need lambda:InvokeFunction
    permissions on the rotation function", whose `RotationLambdaARN` botocore documents as "the ARN of the Lambda
    rotation function". Every operation of every client the Service Reference lists it for is read, in the client's
    latest botocore model (`models` by client, botocore's own unless given). The handler checks each on the resource
    the operation acts on, which may be one the request names or one the resource already holds ("If you don't include
    the configuration parameters, the operation starts a rotation with the values already stored in the secret"). A
    sentence whose words name no member, or more than one, or whose action the reference does not list, fails the
    generation."""
    if models is None:
        data, _ = resolve_botocore_data(None)
        clients = {client for document in documents for operation in document.get("Operations") or []
                   for client in _sdk_clients(document.get("Name"), operation)}
        models = {client: load_model(latest_model_dir(data, client)) for client in sorted(clients)
                  if (data / client).is_dir() and latest_version(data / client) is not None}
    documents_by_name = {document.get("Name"): document for document in documents}
    found: dict[str, dict[str, dict[str, set[str]]]] = {}
    for document in documents:
        namespace = document.get("Name")
        for operation in document.get("Operations") or []:
            name = operation["Name"]
            for client in sorted(_sdk_clients(namespace, operation) & models.keys()):
                model = models[client]
                spec = model["operations"].get(name)
                if spec is None:
                    continue
                text = " ".join(re.sub(r"<[^>]+>", " ", spec.get("documentation", "")).split())
                for sentence in NEEDED_ON_RE.finditer(text):
                    members = model["shapes"].get(spec.get("input", {}).get("shape", ""), {}).get("members", {})
                    naming = _naming_member_re(sentence.group("words"))
                    named = sorted(member for member, given in members.items()
                                   if naming.search(" ".join(re.sub(r"<[^>]+>", " ",
                                                                    given.get("documentation", "")).split())))
                    if len(named) != 1:
                        raise ValueError(f"botocore says {client}'s {name} also needs {sentence.group('action')} on "
                                         f"the {sentence.group('words')}, which it documents {len(named)} members of "
                                         f"the request as naming, not one")
                    other, action = sentence.group("action").split(":", 1)
                    listed = documents_by_name.get(other)
                    if listed is None:
                        raise ValueError(f"botocore says {client}'s {name} also needs {sentence.group('action')}, but "
                                         f"the reference gives no document for {other}")
                    listed_action = _listed_action(listed, other, sentence.group("action"), f"botocore's {name}")
                    action = f"{other}:{listed_action['Name']}"
                    found.setdefault(namespace, {}).setdefault(name, {}).setdefault(named[0], set()).add(action)
    return {namespace: {name: {member: sorted(actions) for member, actions in sorted(members.items())}
                        for name, members in sorted(operations.items())}
            for namespace, operations in sorted(found.items())}

# The words a conditionally required row of the S3 user guide says an action is needed with to override governance-mode
# retention ("Required if you want to delete an object that's protected by governance mode for Object Lock retention",
# "Required if you want to bypass the governance mode of an Object Lock retention configuration"), and those botocore
# documents the request member overriding it with ("Indicates whether S3 Object Lock should bypass Governance-mode
# restrictions", "Specifies whether you want to delete this object even if it has a Governance-type Object Lock in
# place").
GOVERNANCE_ROW_RE = re.compile(r"\bgovernance mode\b")
GOVERNANCE_MEMBER_RE = re.compile(r"\bGovernance-(?:mode|type)\b")


def missing_object(documents: list[dict], permissions: dict | None,
                   measured: dict[tuple[str, str], tuple[str, str, str]] | None = None) -> dict[str, dict[str, str]]:
    """The action that lets a read of a missing object be told apart, by operation, from the vendored S3 API reference
    (`permissions`, `load_s3_api_permissions`): "If the object that you request doesn't exist, the error that Amazon S3
    returns depends on whether you also have the s3:ListBucket permission. If you have the s3:ListBucket permission on
    the bucket, Amazon S3 returns an HTTP status code 404 Not Found error." The action must be one the Service
    Reference lists, on the resource type the page names, and the operation one it lists; a page giving an operation
    two such actions fails rather than choosing one. A namespace the reference documents do not hold is left out.
    `measured` (`MEASURED_MISSING_OBJECT`, unless given) adds what AWS answers for an operation the page says nothing
    of, held to the same checks."""
    by_name = {document.get("Name"): document for document in documents}
    found: dict[str, dict[str, str]] = {}
    for each in (permissions or {}).get("missingObjectPermissions") or []:
        namespace = each["action"].split(":", 1)[0]
        if namespace not in by_name:
            continue
        listed, kinds = _action_and_types(by_name, each["action"])
        if listed is None or each["resource"] not in kinds:
            raise ValueError(f"the S3 API reference says {each['action']} on the {each['resource']} tells a missing "
                             f"object apart for {each['operation']}, but the Service Reference gives it the resource "
                             f"types {kinds}")
        if not any(operation.get("Name") == each["operation"] for operation in by_name[namespace].get("Operations")
                   or []):
            raise ValueError(f"the S3 API reference gives {each['operation']} a missing object's permission, but the "
                             f"Service Reference does not list it")
        operations = found.setdefault(namespace, {})
        if operations.get(each["operation"], each["action"]) != each["action"]:
            raise ValueError(f"the S3 API reference gives {each['operation']} two actions telling a missing object "
                             f"apart")
        operations[each["operation"]] = each["action"]
    for (namespace, operation), (action, resource, evidence) in (
            MEASURED_MISSING_OBJECT if measured is None else measured).items():
        if namespace not in by_name:
            continue
        if "https://" not in evidence:
            raise ValueError(f"MEASURED_MISSING_OBJECT gives {operation} with no link to its evidence")
        if operation in found.get(namespace, {}):
            raise ValueError(f"MEASURED_MISSING_OBJECT gives {operation}, which the S3 API reference gives: take it "
                             f"out")
        listed, kinds = _action_and_types(by_name, action)
        if listed is None or resource not in kinds or not action.startswith(namespace + ":"):
            raise ValueError(f"MEASURED_MISSING_OBJECT gives {operation} {action} on the {resource}, but the Service "
                             f"Reference gives it the resource types {kinds}")
        if not any(each.get("Name") == operation for each in by_name[namespace].get("Operations") or []):
            raise ValueError(f"MEASURED_MISSING_OBJECT gives {operation}, which the Service Reference does not list")
        found.setdefault(namespace, {})[operation] = action
    return {namespace: dict(sorted(operations.items())) for namespace, operations in sorted(found.items())}


def copy_source(documents: list[dict], page: dict | None,
                vendored: dict[str, dict] | None = None) -> dict[str, dict[str, dict[str, str]]]:
    """The read each S3 operation that copies an object needs on its source, from the S3 user guide's Either row
    (`page`, `load_s3_required`) whose sentences say the copy reads "from the source bucket": "Required if you want to
    copy an object from the source bucket without specifying versionId in the request" for `without`, the action of a
    copy of the source's current version, and "... a specific version of an object from the source bucket by specifying
    versionId in the request" for `with`, that of a copy naming one. A row naming the source in one sentence and not the
    other, or giving no such choice, or an action or operation the Service Reference does not list, fails the
    generation. Without the S3 reference document there is none. Each namespace's vendored pages
    (`load_vendored_operation_sources`) give theirs too (`vendored_copy_sources`)."""
    reference = next((document for document in documents if document.get("Name") == "s3"), None)
    if reference is None:
        return vendored_copy_sources(documents, vendored or {})
    listed = {action.get("Name") for action in reference.get("Actions") or []}
    operations = {operation.get("Name") for operation in reference.get("Operations") or []}
    found: dict[str, dict[str, str]] = {}
    for heading, entry in (page or {}).items():
        head = LEVEL_RE.match(heading)
        sentences = entry.get("either", {}).get("sentences", {})
        sourced = [bool(COPY_SOURCE_RE.search(sentence)) for sentence in sentences.values()]
        if head is None or head.group(2) or not any(sourced):
            continue
        choice = version_choice(entry)
        if not all(sourced) or choice is None:
            raise ValueError(f"the S3 user guide's Either row of {heading} names the source bucket, but gives no "
                             f"choice of the source's version: {sorted(sentences.values())}")
        unlisted = [action for action in (choice["without"], choice["with"])
                    if not action.startswith("s3:") or action.split(":", 1)[1] not in listed]
        if unlisted or head.group(1) not in operations:
            raise ValueError(f"the S3 user guide gives s3:{head.group(1)} the source reads {choice}, but the Service "
                             f"Reference does not list {unlisted or 'the operation'}")
        found[head.group(1)] = {"without": choice["without"], "with": choice["with"]}
    return {**({"s3": dict(sorted(found.items()))} if found else {}),
            **vendored_copy_sources(documents, vendored or {})}


def vendored_copy_sources(documents: list[dict], vendored: dict[str, dict]) -> dict[str, dict[str, dict[str, str]]]:
    """The read each operation copying an object needs on its source, as a namespace's vendored pages
    (`VENDORED_OPERATION_SOURCES`) say it: an operation whose page says the copy needs an action on its source ("If the
    source object that you want to copy is in a directory bucket, you must have the s3express:CreateSession permission
    in the Action element of a policy to read the object"). The page names the one action whatever version the copy
    names, so it is both `without` and `with`. Without the namespace's document there is none; an operation the document
    does not list, or whose page names several actions on its source, is refused."""
    listed = {document.get("Name"): {operation.get("Name") for operation in document.get("Operations") or []}
              for document in documents}
    found: dict[str, dict[str, dict[str, str]]] = {}
    for namespace, source in sorted(vendored.items()):
        if namespace not in listed:
            continue
        reads: dict[str, set[str]] = {}
        for entry in source.get("permissions") or []:
            if entry.get("copy") == "source":
                reads.setdefault(entry["operation"], set()).add(entry["action"])
        for operation, actions in sorted(reads.items()):
            if len(actions) != 1 or operation not in listed[namespace]:
                raise ValueError(f"{namespace}'s vendored pages give {operation} the source reads {sorted(actions)}, "
                                 f"which is not one action of an operation its document lists")
            action = next(iter(actions))
            found.setdefault(namespace, {})[operation] = {"without": action, "with": action}
    return found


def load_vendored_operation_sources(sources: dict[str, Path] = VENDORED_OPERATION_SOURCES) -> dict[str, dict]:
    """Each namespace's vendored pages (`VENDORED_OPERATION_SOURCES`), as `with_vendored_operations` reads them."""
    return {namespace: json.loads(path.read_text(encoding="utf-8")) for namespace, path in sources.items()}


def governance_bypass(documents: list[dict], page: dict | None, permissions: dict | None,
                      model: dict | None = None) -> dict[str, dict[str, dict[str, str]]]:
    """The action each S3 operation whose user guide row (`page`) marks one conditionally required to override
    governance-mode retention needs, and the request header botocore's S3 `model` (`s3_model`, unless given) documents
    overriding it with, a boolean: a DeleteObject sending x-amz-bypass-governance-retention needs
    s3:BypassGovernanceRetention for an object governance mode protects. The API reference's own sentence on the
    header (`load_s3_api_permissions`, its `headerPermissions`: "To use this header, you must have the
    s3:BypassGovernanceRetention permission") has to name the same action, and has to be one this reads. As in
    `conditionally_required`, only an action the Service Reference lists among the operation's is kept. A row or a
    request giving not one action and one such header is refused."""
    reference = next((document for document in documents if document.get("Name") == "s3"), None)
    if reference is None:
        return {}
    operations = {operation.get("Name"): operation for operation in reference.get("Operations") or []}
    authorized = {name: {f"{service}:{each}" for service, each in _authorized_actions("s3", operation)}
                  for name, operation in operations.items()}
    found: dict[str, dict[str, str]] = {}
    rows = {name: [row for row in entry.get("conditional", []) if GOVERNANCE_ROW_RE.search(row["sentence"])
                   and set(row["actions"]) & authorized.get(name, set())]
            for name, entry in (page or {}).items()}
    if any(rows.values()) and model is None:
        model = load_model(latest_model_dir(resolve_botocore_data(None)[0], "s3"))
    said = {(each["operation"], each["element"]): each for each in (permissions or {}).get("headerPermissions", [])}
    for name, matched in sorted(rows.items()):
        if not matched:
            continue
        needed = sorted({action for row in matched for action in row["actions"]})
        operation = (model or {}).get("operations", {}).get(name)
        request = model["shapes"].get(operation["input"]["shape"], {}) if operation and "input" in operation else {}
        headers = [(member, spec) for member, spec in request.get("members", {}).items()
                   if spec.get("location") == "header" and model["shapes"][spec["shape"]]["type"] == "boolean"
                   and GOVERNANCE_MEMBER_RE.search(spec.get("documentation", ""))]
        if len(needed) != 1 or len(headers) != 1:
            raise ValueError(f"the S3 user guide says {name} needs {needed} to override governance mode, and botocore "
                             f"documents {[member for member, _ in headers]} overriding it: not one action and one "
                             f"header")
        member, spec = headers[0]
        page_said = said.pop((name, member), None)
        if page_said is not None and page_said["action"] != needed[0]:
            raise ValueError(f"the S3 API reference says {name}'s {member} needs {page_said['action']}, the user guide "
                             f"{needed[0]}")
        found[name] = {"action": needed[0], "header": spec["locationName"]}
    if said:
        raise ValueError(f"the S3 API reference names the permissions of request headers {sorted(said)}, which no "
                         f"user guide row on governance mode reads")
    return {"s3": found} if found else {}


# botocore's S3 model on the operations only the bucket owner's account may call. Each such operation's page says "the
# calling identity must both have the GetBucketPolicy permissions on the specified bucket and belong to the bucket
# owner's account", what a caller outside it gets ("If you have the correct permissions, but you're not using an
# identity that belongs to the bucket owner's account, Amazon S3 returns a 405 Method Not Allowed error"), and which of
# them the owner's root calls past its bucket policy ("the root principal in a bucket owner's Amazon Web Services
# account can perform the GetBucketPolicy, PutBucketPolicy, and DeleteBucketPolicy API actions, even if their bucket
# policy explicitly denies the root principal's access").
OWNER_ACCOUNT_RE = re.compile(r"must both have the (\w+) permissions on the specified bucket and belong to the bucket "
                              r"owner's account")
OUTSIDE_OWNER_ACCOUNT_RE = re.compile(r"not using an identity that belongs to the bucket owner's account, Amazon S3 "
                                      r"returns an? (\d{3}) ([A-Z][a-z]+(?: [A-Z][a-z]+)*) error")
ROOT_PAST_POLICY_RE = re.compile(r"the root principal in a bucket owner's Amazon Web Services account can perform the "
                                 r"(.+?) API actions, even if their bucket policy explicitly denies the root "
                                 r"principal's access")


def _documentation_text(documentation: str) -> str:
    """botocore's HTML documentation as the sentences it reads, tags gone and spaces as written."""
    text = " ".join(re.sub(r"<[^>]+>", " ", documentation).replace("\u2019", "'").split())
    return re.sub(r"\s+([,.;:])", r"\1", text)


def owner_account(documents: list[dict], model: dict | None = None) -> dict[str, dict[str, dict]]:
    """The S3 operations botocore's S3 `model` (`s3_model`, unless given) says only an identity in the bucket owner's
    account may call, by operation: the action they need (the one the sentence names, which the Service Reference has
    to list among the operation's), the status and error code a caller with the permission outside the owner's
    account is refused with, and whether the owner's root calls the operation past its bucket policy. An operation
    whose page names an action other than its own, gives no refusal, or a root sentence naming an operation without
    the owner's-account sentence, is refused."""
    reference = next((document for document in documents if document.get("Name") == "s3"), None)
    if reference is None:
        return {}
    if model is None:
        model = load_model(latest_model_dir(resolve_botocore_data(None)[0], "s3"))
    authorized = {operation.get("Name"): {f"{service}:{each}" for service, each in _authorized_actions("s3", operation)}
                  for operation in reference.get("Operations") or []}
    found: dict[str, dict] = {}
    past_policy: dict[str, list[str]] = {}
    for name, operation in sorted(model.get("operations", {}).items()):
        text = _documentation_text(operation.get("documentation", ""))
        roots = [sorted(set(re.findall(r"\b[A-Z][A-Za-z]+\b", match.group(1))))
                 for match in ROOT_PAST_POLICY_RE.finditer(text)]
        if roots:
            past_policy[name] = roots[0]
            if any(each != roots[0] for each in roots):
                raise ValueError(f"botocore's {name} names the operations the bucket owner's root calls past its "
                                 f"bucket policy twice, differently")
        owned = {match.group(1) for match in OWNER_ACCOUNT_RE.finditer(text)}
        if not owned:
            continue
        refusals = {(int(match.group(1)), match.group(2).replace(" ", ""))
                    for match in OUTSIDE_OWNER_ACCOUNT_RE.finditer(text)}
        action = f"s3:{next(iter(owned))}"
        if owned != {name} or action not in authorized.get(name, set()):
            raise ValueError(f"botocore says {name} needs {sorted(owned)} from the bucket owner's account, which is "
                             f"not the action the Service Reference lists for it")
        if len(refusals) != 1:
            raise ValueError(f"botocore says only the bucket owner's account may call {name}, and gives "
                             f"{sorted(refusals)} for a caller outside it: not one refusal")
        status, code = next(iter(refusals))
        found[name] = {"action": action, "outside": {"status": status, "code": code}, "rootPastPolicy": False}
    named = {each for operations in past_policy.values() for each in operations}
    if named - set(found):
        raise ValueError(f"botocore says the bucket owner's root calls {sorted(named - set(found))} past its bucket "
                         f"policy, which no owner's-account sentence names")
    for name in named:
        found[name]["rootPastPolicy"] = True
    return {"s3": found} if found else {}

# botocore's S3 model on the operations no anonymous request may call: "Amazon S3 Select does not support anonymous
# access." (SelectObjectContent), "Anonymous requests are never allowed to create buckets." (CreateBucket).
ANONYMOUS_REFUSED_RE = re.compile(r"\bdoes not support anonymous access\.|\bAnonymous requests are never allowed\b")


def anonymous_refused(documents: list[dict], model: dict | None = None) -> dict[str, list[str]]:
    """The S3 operations botocore's S3 `model` (`s3_model`, unless given) says refuse every anonymous request, by
    namespace. An operation the Service Reference does not list for S3 fails the generation."""
    reference = next((document for document in documents if document.get("Name") == "s3"), None)
    if reference is None:
        return {}
    if model is None:
        model = load_model(latest_model_dir(resolve_botocore_data(None)[0], "s3"))
    listed = {operation.get("Name") for operation in reference.get("Operations") or []}
    found = sorted(name for name, operation in model.get("operations", {}).items()
                   if ANONYMOUS_REFUSED_RE.search(_documentation_text(operation.get("documentation", ""))))
    if set(found) - listed:
        raise ValueError(f"botocore says {sorted(set(found) - listed)} refuse anonymous requests, which the Service "
                         f"Reference does not list for S3")
    return {"s3": found} if found else {}

# The words a conditionally required row of the S3 user guide names the key a KMS action is needed for with ("Required
# if you want to encrypt an object with an AWS KMS customer managed key"), and those naming the source a copy reads.
CUSTOMER_MANAGED_KEY_RE = re.compile(r"\bAWS KMS customer managed key\b")
COPY_SOURCE_RE = re.compile(r"\bfrom the source bucket\b")


def s3_endpoint_prefix() -> str:
    """S3's endpoint prefix in botocore's model, by which a `ViaService` key names S3's endpoint."""
    return load_model(latest_model_dir(resolve_botocore_data(None)[0], "s3"))["metadata"]["endpointPrefix"]


def forwarded(documents: list[dict], page: dict | None, endpoint: str | None = None,
              context: dict | None = None,
              requests: dict[str, dict[str, dict[str, str | None]]] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions an S3 operation has S3 ask another service for as the caller, from the S3 user guide's
    conditionally required rows naming another namespace's action (`page`, `load_s3_required`): a PutObject has S3 ask
    KMS for kms:GenerateDataKey "if you want to encrypt an object with an AWS KMS customer managed key". Each is
    checked as the caller on the key the operation's target is encrypted with, a customer managed one only, with the
    one resource type the Service Reference gives the action, its namespace's `ViaService` key where the reference
    lists that for the action, naming S3's endpoint (botocore's endpoint prefix, `endpoint` unless read), and `source`
    where the row needs it on the object a copy reads ("from the source bucket"). A row naming an action on a key
    without naming a customer managed key, or one the reference does not list with one resource type, fails rather
    than dropping a check; one naming an action on another type is no request about what the operation's target
    holds, and is left out (UpdateObjectEncryption's organizations:DescribeAccount "if you're using AWS
    Organizations").

    Each also gives the encryption context S3 sends with it, from the S3 user guide's page on SSE-KMS (`context`,
    `load_s3_encryption_context`), where the action's request in botocore (`requests` by namespace, `request_members`
    unless given) has the member the guide's words name joined in camel case ("the object ARN is used as the
    encryption context", KMS's `EncryptionContext`): the key of its pair (`aws:s3:arn`) and the ARN it holds without
    an S3 Bucket Key ("If you use SSE-KMS without enabling an S3 Bucket Key, the object ARN is used"), since S3 here
    encrypts no object with one."""
    by_name = {document.get("Name"): document for document in documents}
    s3 = by_name.get("s3")
    if s3 is None or not page:
        return {}
    operations = {operation.get("Name") for operation in s3.get("Operations") or []}
    found: dict[str, list[dict]] = {}
    for name, entry in sorted(page.items()):
        if name not in operations:
            continue
        for row in entry.get("conditional", []):
            for action in row["actions"]:
                namespace, short = action.split(":", 1)
                if namespace == "s3":
                    continue
                listed, kinds = _action_and_types(by_name, action)
                if listed is not None and len(kinds) == 1 and kinds[0] != "key":
                    continue
                if listed is None or len(kinds) != 1 or not CUSTOMER_MANAGED_KEY_RE.search(row["sentence"]):
                    raise ValueError(f"the S3 user guide says {name} needs {action} \"{row['sentence']}\", naming no "
                                     f"customer managed key, or an action the Service Reference gives no one resource "
                                     f"type")
                if endpoint is None:
                    endpoint = s3_endpoint_prefix()
                carried = _forwarded_context(namespace, short, context, requests)
                found.setdefault(name, []).append(
                    {**_forwarded_use(action, listed, kinds[0], endpoint),
                     **({"source": True} if COPY_SOURCE_RE.search(row["sentence"]) else {}),
                     **({"context": carried} if carried else {})})
    return {"s3": found} if found else {}


def _action_and_types(by_name: dict[str, dict], action: str) -> tuple[dict | None, list[str]]:
    """The Service Reference's entry of `action`, none where it lists none, and the resource types it gives it."""
    namespace, short = action.split(":", 1)
    listed = next((each for each in by_name.get(namespace, {}).get("Actions") or [] if each.get("Name") == short),
                  None)
    return listed, [resource.get("Name") for resource in (listed or {}).get("Resources") or []]


def _forwarded_use(action: str, listed: dict, kind: str, endpoint: str) -> dict:
    """A request a service at `endpoint` makes for `action` as its caller: the action, the resource type it acts on, and
    its namespace's `ViaService` key where the reference lists that for it (`listed`)."""
    via = f"{action.split(':', 1)[0]}:ViaService"
    return {"action": action, "type": kind,
            **({"viaService": via} if via in (listed.get("ActionConditionKeys") or []) else {}), "endpoint": endpoint}


def stepfunctions_forwarded(documents: list[dict], source: dict, model: dict | None = None,
                            requests: dict[str, dict[str, dict[str, str | None]]] | None = None
                            ) -> dict[str, dict[str, list[dict]]]:
    """The actions a Step Functions operation has Step Functions ask AWS KMS for as the caller, on the customer managed
    key its state machine or activity is encrypted with, from the developer guide's two tables of what each API's
    caller needs (`source`, `load_stepfunctions_kms_permissions`): CreateStateMachine's "kms:DescribeKey,
    kms:GenerateDataKey", in the order its row gives them, which is the one AWS refuses them in. An operation whose row
    needs none is left out. Each carries, as `forwarded`'s do, the one resource type the Service Reference gives the
    action, its `ViaService` key and the endpoint prefix of `model`, botocore's of Step Functions unless given.

    `unless` is the member of the operation's own request leaving the permissions out, with the value that does: "some
    API actions have an option (METADATA_ONLY) to return only metadata, removing the requirement for AWS KMS
    permissions" names the option, and the operations having it are those botocore gives a member taking that value.
    `context` is the pair Step Functions sends with an action taking it (`_stepfunctions_context`): the key the guide
    gives the table's resource (`aws:states:stateMachineArn` for State Machine), holding that resource's ARN.

    A row the reference or botocore does not know, a table no context key is for, or an action taking the context whose
    request in botocore has no member for it, fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    states = by_name.get("states")
    if states is None:
        return {}
    if model is None:
        model = load_model(latest_model_dir(resolve_botocore_data(None)[0], "stepfunctions"))
    operations = {operation.get("Name") for operation in states.get("Operations") or []}
    option = source["option"]["option"]
    found: dict[str, list[dict]] = {}
    for table in source["tables"]:
        key = _stepfunctions_context_key(source, table["resource"])
        for name, actions in table["operations"].items():
            if name not in operations or name not in model["operations"] or name in found:
                raise ValueError(f"the Step Functions guide gives {name} the permissions {actions}, which is no "
                                 f"operation of the Service Reference and of botocore's model named once")
            unless = _option_member(model, name, option)
            for action in actions:
                listed, kind = _stepfunctions_key_action(by_name, name, action)
                found.setdefault(name, []).append(
                    {**_forwarded_use(action, listed, kind, model["metadata"]["endpointPrefix"]),
                     **({"unless": {"member": unless, "value": option}} if unless else {}),
                     **_stepfunctions_context(by_name, source, key, action, requests)})
    return {"states": dict(sorted(found.items()))} if found else {}


def ssm_forwarded(documents: list[dict], source: dict, model: dict | None = None,
                  requests: dict[str, dict[str, dict[str, str | None]]] | None = None
                  ) -> dict[str, dict[str, list[dict]]]:
    """The AWS KMS request a Parameter Store read has Systems Manager make as the caller to decrypt a SecureString
    value, from the AWS KMS developer guide's page on Parameter Store (`source`, `load_ssm_kms_permissions`): "To
    decrypt either type of SecureString parameter value, the user needs kms:Decrypt permission", and "When you use
    WithDecryption, Parameter Store calls the AWS KMS Decrypt operation on your behalf". The reads are the operations
    of botocore's model (`model`, Systems Manager's unless given) whose request has the boolean member the guide names,
    the operation it names it for among them, and the request is made only where that member takes the value the
    guide sets it to (`when`, a boolean as the member is). Each carries, as `forwarded`'s do, the one resource type
    the Service Reference gives the action, its `ViaService` key and the model's endpoint prefix, and the encryption
    context the guide gives, where the action's request in botocore (`requests` by namespace, `request_members` unless
    given) has the member its words name joined in camel case: its pair (`PARAMETER_ARN`) holds the ARN of the
    parameter the guide names, the resource type each read acts on in the reference, so of the parameter whose value
    is decrypted.

    The guide's encrypt permissions are the writes' (`_ssm_writes`): "To encrypt a standard SecureString parameter
    value, the user needs kms:Encrypt permission. To encrypt an advanced SecureString parameter value, the user needs
    kms:GenerateDataKey permission", each made by the operation the guide says writes a value of that tier, for a
    parameter `holding` the tier, read as the guide names it, in the member of the operation's request it gives.

    A decrypt permission naming another action than the AWS KMS operation the guide says Parameter Store calls, an
    action the reference does not give a key alone, a member botocore gives the operations as no boolean or does not
    give the operation the guide names it for, a read the reference does not list or gives another resource type than
    the context's, or an action whose request in botocore has no member for the context, fails rather than dropping a
    check."""
    by_name = {document.get("Name"): document for document in documents}
    if "ssm" not in by_name:
        return {}
    if model is None:
        model = load_model(latest_model_dir(resolve_botocore_data(None)[0], "ssm"))
    option = source["option"]
    decrypting = [each["action"] for each in source["permissions"] if each["use"] == "decrypt"]
    if decrypting != [f"kms:{option['kmsOperation']}"]:
        raise ValueError(f"the AWS KMS developer guide says a Parameter Store caller needs {decrypting} to decrypt, "
                         f"not the one action of the AWS KMS {option['kmsOperation']} operation it says Parameter "
                         f"Store calls")
    action = decrypting[0]
    listed, kinds = _action_and_types(by_name, action)
    if listed is None or kinds != ["key"]:
        raise ValueError(f"the AWS KMS developer guide says a Parameter Store caller needs {action} to decrypt, an "
                         f"action the Service Reference does not give a key alone")
    reads = _boolean_member_operations(model, option["member"])
    if option["operation"] not in reads:
        raise ValueError(f"the AWS KMS developer guide names {option['member']} for {option['operation']}, which "
                         f"botocore's model does not give it")
    context = _ssm_context(by_name, source["context"], action, reads, requests)
    found: dict[str, list[dict]] = {}
    for name in reads:
        found[name] = [{**_forwarded_use(action, listed, kinds[0], model["metadata"]["endpointPrefix"]),
                        "when": {"member": option["member"], "value": option["value"] == "true"},
                        "context": context}]
    for name, uses in _ssm_writes(by_name, source, model, requests).items():
        found.setdefault(name, []).extend(uses)
    return {"ssm": dict(sorted(found.items()))}


def _ssm_writes(by_name: dict[str, dict], source: dict, model: dict,
                requests: dict[str, dict[str, dict[str, str | None]]] | None) -> dict[str, list[dict]]:
    """The AWS KMS request the operation writing a SecureString value has Systems Manager make as the caller, for each
    tier the guide gives an encrypt permission (`source["permissions"]`): its action, made for a parameter `holding` the
    value the guide gives the tier in the member of the operation's request it names (`source["tiers"]`, "Set the value
    of Tier parameter to Advanced"), in the order the permissions are given, each with the resource type, `ViaService`
    key, endpoint and context `ssm_forwarded` gives a read's. A tier the guide gives no operation, an operation botocore
    does not model, a member it does not give the operation or does not give the tier's value, an action the reference
    does not give a key alone, or a write the reference does not give the parameter the context names, fails rather
    than dropping a check."""
    tiers = {each["tier"]: each for each in source.get("tiers") or []}
    found: dict[str, list[dict]] = {}
    for permission in source["permissions"]:
        if permission["use"] != "encrypt":
            continue
        tier = tiers.get(permission["tier"])
        if tier is None:
            raise ValueError(f"the AWS KMS developer guide gives {permission['action']} to encrypt a "
                             f"{permission['tier']} SecureString value, and no operation writing one")
        action, operation, member = permission["action"], tier["operation"], tier["member"]
        listed, kinds = _action_and_types(by_name, action)
        if listed is None or kinds != ["key"]:
            raise ValueError(f"the AWS KMS developer guide says a Parameter Store caller needs {action} to encrypt, an "
                             f"action the Service Reference does not give a key alone")
        if operation not in model["operations"]:
            raise ValueError(f"the AWS KMS developer guide says {operation} writes a {permission['tier']} "
                             f"SecureString value, an operation botocore's model does not give")
        shapes = model["shapes"]
        members = shapes[model["operations"][operation]["input"]["shape"]]["members"]
        if member not in members or tier["value"] not in (shapes[members[member]["shape"]].get("enum") or []):
            raise ValueError(f"the AWS KMS developer guide gives a {permission['tier']} parameter the {member} "
                             f"{tier['value']}, which botocore's model does not give {operation}")
        context = _ssm_context(by_name, source["context"], action, [operation], requests)
        found.setdefault(operation, []).append({
            **_forwarded_use(action, listed, kinds[0], model["metadata"]["endpointPrefix"]),
            "holding": {"member": member, "value": tier["value"]}, "context": context})
    return found


def aps_forwarded(documents: list[dict], source: dict, model: dict | None = None, kms_model: dict | None = None
                  ) -> dict[str, dict[str, list[dict]]]:
    """The AWS KMS requests an AMP operation naming a customer managed key has AMP make as the caller, from the AMP user
    guide's "Encryption at rest" page (`source`, `load_aps_kms_permissions`). "When you create an Amazon Managed Service
    for Prometheus workspace encrypted with a customer managed key, Amazon Managed Service for Prometheus creates the
    three grants on your behalf by sending CreateGrant requests to AWS KMS", and the page's AWS CloudTrail events say
    whom each request is made as: `CreateGrant` and `DescribeKey` as the caller (an `AssumedRole` invoked by
    `aps.amazonaws.com`), `GenerateDataKey` and `Decrypt` as AMP itself (`AWSService`), which no caller needs.

    The operations are those of botocore's model (`model`, AMP's unless given) whose request has the member the page
    names the key by ("by entering a KMS Key ARN": `kmsKeyArn`). Each caller's request is one of the actions of the
    page's key policy statement for AMP, in that statement's order, conditioned on the `kms:ViaService` value naming
    AMP's endpoint in the Region (`aps.region.amazonaws.com`), and carries, as `forwarded`'s do, the one resource type
    the Service Reference gives the action, its `ViaService` key and the model's endpoint prefix. Where the event gives
    the request's parameters, the use carries them as `request`, under the member botocore's AWS KMS model (`kms_model`)
    gives each in the action's request, the service's principal in the Region as `${ServicePrincipal}`: the grant AMP
    creates, its operations and the principal it is for.

    A key policy naming the endpoint otherwise, an event invoked by another service, a caller's request that is not an
    action of that statement or that the reference does not give a key alone, a parameter botocore's AWS KMS request
    has no member for, an encryption context in a caller's request, or no operation having the member, fails rather
    than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    if "aps" not in by_name:
        return {}
    data = resolve_botocore_data(None)[0] if model is None or kms_model is None else None
    if model is None:
        model = load_model(latest_model_dir(data, "amp"))
    if kms_model is None:
        kms_model = load_model(latest_model_dir(data, "kms"))
    endpoint = model["metadata"]["endpointPrefix"]
    policy = source["keyPolicy"]
    via = f"{endpoint}.region.amazonaws.com"
    if policy["viaService"] != via:
        raise ValueError(f"the AMP user guide's key policy conditions AMP's requests on kms:ViaService "
                         f"{policy['viaService']}, not the {endpoint} endpoint in the Region")
    wanted = source["keyMember"]["member"].replace(" ", "").lower()
    operations = sorted(name for name, operation in model["operations"].items()
                        if any(member.lower() == wanted for member in
                               model["shapes"].get((operation.get("input") or {}).get("shape"), {}).get("members")
                               or {}))
    if not operations:
        raise ValueError(f"the AMP user guide names the customer managed key {source['keyMember']['member']}, which "
                         f"no operation of botocore's model has as a member")
    callers = {}
    for event in source["events"]:
        if event["invokedBy"] != f"{endpoint}.amazonaws.com":
            raise ValueError(f"the AMP user guide gives {event['eventName']} invoked by {event['invokedBy']}, not AMP")
        if event["userIdentity"] != "AWSService":
            callers[f"kms:{event['eventName']}"] = event
    unknown = [action for action in callers if action not in policy["actions"]]
    if unknown or not callers:
        raise ValueError(f"the AMP user guide has AMP make {sorted(callers)} as the caller, not actions of its key "
                         f"policy statement {policy['actions']}")
    uses = []
    for action in (action for action in policy["actions"] if action in callers):
        listed, kinds = _action_and_types(by_name, action)
        if listed is None or kinds != ["key"]:
            raise ValueError(f"the AMP user guide has AMP make {action} as the caller, an action the Service "
                             f"Reference does not give a key alone")
        use = _forwarded_use(action, listed, kinds[0], endpoint)
        if "viaService" not in use:
            raise ValueError(f"the AMP user guide conditions {action} on kms:ViaService, which the Service Reference "
                             f"does not give it")
        request = _aps_kms_request(kms_model, action, callers[action]["request"], via)
        uses.append({**use, **({"request": request} if request else {})})
    return {"aps": {name: uses for name in operations}}


def aps_service_key_uses(documents: list[dict], source: dict, model: dict | None = None,
                         kms_model: dict | None = None) -> dict[str, list[dict]]:
    """The requests AMP makes to AWS KMS as itself on a workspace's customer managed key, from the AMP user guide's
    "Encryption at rest" page (`source`, `load_aps_kms_permissions`): its AWS CloudTrail events made as AMP
    (`AWSService`), the "internal operations" for which "Amazon Managed Service for Prometheus requires the grants to
    use your customer managed key". No caller makes them, so the key's policy and the grant AMP creates decide them, as
    AWS KMS decides any request: the grant "can allow access to a KMS key, but not deny access". Every event has to be
    invoked by the one service, which `aps_forwarded`, reading the same page in the same build, requires to be AMP.

    Each is the action the Service Reference authorizes the event's operation with in the namespace of the page's key
    policy statement (`action`), with the one resource type the reference gives that action (`type`), the resource type
    of AMP's in the Service Reference whose ARN the event's one map parameter holds (`of`), and the event's parameters
    under the member botocore's AWS KMS model (`kms_model`) gives each (`request`), that ARN written `${Arn}`. Whether
    the grant AMP creates allows each is the grant's operations' to decide when the request is made.

    Events invoked by more than one service, an operation the reference authorizes with no one action, an action the
    reference gives no one resource type, no map parameter naming one resource type of AMP's or more than one, a
    parameter botocore's AWS KMS request has no member for, or no such event, fails rather than dropping a check."""
    data = resolve_botocore_data(None)[0] if model is None or kms_model is None else None
    if model is None:
        model = load_model(latest_model_dir(data, "amp"))
    if kms_model is None:
        kms_model = load_model(latest_model_dir(data, "kms"))
    endpoint = model["metadata"]["endpointPrefix"]
    by_name = {document.get("Name"): document for document in documents}
    if endpoint not in by_name:
        return {}
    invokers = {event["invokedBy"] for event in source["events"]}
    if len(invokers) != 1:
        raise ValueError(f"the AMP user guide gives AWS KMS requests invoked by {sorted(invokers)}, not by the one "
                         f"service aps_forwarded reads as AMP")
    namespaces = {action.split(":", 1)[0] for action in source["keyPolicy"]["actions"]}
    if len(namespaces) != 1:
        raise ValueError(f"the AMP user guide's key policy statement gives actions of {sorted(namespaces)}, not of the "
                         f"one namespace of AWS KMS")
    namespace = namespaces.pop()
    operations = {operation.get("Name"): operation for operation in by_name.get(namespace, {}).get("Operations") or []}
    types = {resource.get("Name") for resource in by_name[endpoint].get("Resources") or []}
    uses = []
    for event in source["events"]:
        if event["userIdentity"] != "AWSService":
            continue
        name = event["eventName"]
        authorized = [] if name not in operations else _authorized_actions(namespace, operations[name])
        if len(authorized) != 1 or authorized[0][0] != namespace:
            raise ValueError(f"the AMP user guide has AMP make {name} as itself, which the Service Reference "
                             f"authorizes with no one action of {namespace}")
        action = f"{namespace}:{authorized[0][1]}"
        listed, kinds = _action_and_types(by_name, action)
        if listed is None or len(kinds) != 1:
            raise ValueError(f"the AMP user guide has AMP make {action} as itself, an action the Service Reference "
                             f"gives no one resource type")
        maps = {member: value for member, value in event["request"].items() if isinstance(value, dict)}
        named = {value for each in maps.values() for value in each.values()}
        if len(maps) != 1 or len(named) != 1 or not named <= types:
            raise ValueError(f"the AMP user guide has AMP send {action} with {maps}, not one map holding the ARN of "
                             f"one resource type of AMP's {sorted(types)}")
        [(carrying, context)] = maps.items()
        request = _aps_kms_request(kms_model, action, {member: value for member, value in event["request"].items()
                                                       if member != carrying}, None)
        request[_kms_member(kms_model, action, carrying)] = {key: "${Arn}" for key in sorted(context)}
        uses.append({"action": action, "type": kinds[0], "of": named.pop(), "request": dict(sorted(request.items()))})
    if not uses:
        raise ValueError("the AMP user guide gives no request AMP makes to AWS KMS as itself: its events changed")
    return {endpoint: uses}


def _kms_member(kms_model: dict, action: str, name: str) -> str:
    """The member botocore's AWS KMS model gives `action`'s request for the parameter a CloudTrail event names
    `name`."""
    operation = kms_model["operations"].get(action.split(":", 1)[1])
    members = kms_model["shapes"].get(((operation or {}).get("input") or {}).get("shape"), {}).get("members") or {}
    found = [member for member in members if member.lower() == name.lower()]
    if len(found) != 1:
        raise ValueError(f"the AMP user guide has AMP send {action} with {name}, which botocore's AWS KMS request has "
                         f"no member for")
    return found[0]


# The guide's words for the key an environment is created with, and its placeholder in a grant's name.
MWAA_KEY_MEMBER_RE = re.compile(r"^When you create an Amazon MWAA (?P<resource>[a-z]+) and specify a customer-managed "
                                r"(?P<member>KMS key), ")


def mwaa_forwarded(documents: list[dict], source: dict, handlers: dict | None = None, model: dict | None = None,
                   kms_model: dict | None = None) -> dict[str, dict[str, list[dict]]]:
    """The AWS KMS requests an MWAA operation naming a customer managed key has MWAA make as the caller, from the MWAA
    user guide (`source`, `load_mwaa_kms_permissions`): "To use a customer managed key, the IAM principal must have
    permission to access AWS KMS resources using the key stored in your account", beside a policy to create and manage
    environments, and "When you create an Amazon MWAA environment and specify a customer-managed KMS key, Amazon MWAA
    attaches the grant policies to your customer-managed KMS key".

    The operation is the one of botocore's model (`model`, MWAA's unless given) making that resource whose request has
    the member the sentence names (`KmsKey`). Its actions are those of the policy that the create handler of the
    CloudFormation type of the resource needs on AWS KMS too (`handlers`, the vendored registry permissions), in the
    policy's order: the policy's others manage the key's grants and data, which no creation does. Each carries, as
    `forwarded`'s do, the one resource type the Service Reference gives the action, its `ViaService` key and the
    model's endpoint prefix, which the AWS KMS developer guide's name for MWAA has to be.

    The action making a grant is one request for each the guide gives, with its members as botocore's AWS KMS model
    (`kms_model`) names them: a principal that is MWAA in the Region as `${ServicePrincipal}`, the environment's
    name as the operation's member holding it (`${Name}`), and each operation, by the names of the model's enum the
    guide's `kms:ReEncrypt*` covers. Anything the sources give otherwise fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    if "airflow" not in by_name:
        return {}
    data = resolve_botocore_data(None)[0] if model is None or kms_model is None else None
    if model is None:
        model = load_model(latest_model_dir(data, "mwaa"))
    if kms_model is None:
        kms_model = load_model(latest_model_dir(data, "kms"))
    if handlers is None:
        handlers = json.loads(CFN_HANDLER_PERMISSIONS.read_text(encoding="utf-8"))["types"]
    endpoint = model["metadata"]["endpointPrefix"]
    if source["viaService"]["viaService"] != f"{endpoint}.AWS_region.amazonaws.com":
        raise ValueError(f"the AWS KMS developer guide has MWAA send its requests from "
                         f"{source['viaService']['viaService']}, not the {endpoint} endpoint in the Region")
    said = MWAA_KEY_MEMBER_RE.match(source["grants"]["sentence"])
    if said is None:
        raise ValueError("the MWAA user guide no longer names the key an environment is created with")
    resource, wanted = said.group("resource"), said.group("member").replace(" ", "").lower()

    def members(of: dict, name: str) -> dict:
        shape = (of["operations"].get(name, {}).get("input") or {}).get("shape")
        return of["shapes"].get(shape, {}).get("members") or {}

    operations = [name for name in model["operations"] if name.lower() == f"create{resource}"
                  and any(member.lower() == wanted for member in members(model, name))]
    types = [entry for name, entry in handlers.items() if name.split("::")[1:] == ["MWAA", resource.capitalize()]]
    if len(operations) != 1 or len(types) != 1:
        raise ValueError(f"the MWAA user guide creates an {resource} with a {said.group('member')}, which {operations} "
                         f"of botocore's model and {len(types)} CloudFormation types do, not one of each")
    created_by = types[0]["handlers"]["create"]
    actions = [action for action in source["caller"]["actions"] if action in created_by]
    if not actions:
        raise ValueError("the MWAA user guide's policy for a customer managed key and the CloudFormation create "
                         "handler have no AWS KMS action in common")
    named = [member for member in members(model, operations[0]) if member.lower() == "name"]
    uses = []
    for action in actions:
        listed, kinds = _action_and_types(by_name, action)
        if listed is None or kinds != ["key"]:
            raise ValueError(f"MWAA makes {action} as the caller, an action the Service Reference does not give a key "
                             f"alone")
        use = _forwarded_use(action, listed, kinds[0], endpoint)
        if "viaService" not in use:
            raise ValueError(f"MWAA makes {action} as the caller, which the Service Reference gives no kms:ViaService")
        request_members = members(kms_model, action.split(":", 1)[1])
        grants = [grant for grant in source["grants"]["grants"] if set(grant) <= set(request_members)]
        uses += [{**use, "request": _mwaa_grant(grant, kms_model, request_members, endpoint, resource, named)}
                 for grant in grants] or [use]
    if sum("request" in use for use in uses) != len(source["grants"]["grants"]):
        raise ValueError("the MWAA user guide gives grants no one action MWAA makes as the caller has the members of")
    return {"airflow": {operations[0]: uses}}


@functools.lru_cache(maxsize=None)
def _botocore_model(name: str) -> dict:
    """botocore's newest model of the service `name`, read once; not to be changed."""
    return load_model(latest_model_dir(resolve_botocore_data(None)[0], name))


def _snake(name: str) -> str:
    """A member's name as Rust generated from a Smithy model names it (`KeyManager`: `key_manager`)."""
    return re.sub(r"(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])", "_", name).lower()


# A path of members of a request, each a member's name: SSESpecification.KMSMasterKeyId.
MEMBER_PATH_RE = re.compile(r"^[A-Za-z][A-Za-z0-9]*(?:\.[A-Za-z][A-Za-z0-9]*)*$")
# The sentence of a DynamoDB event's lead saying whom the request is made as: the principal who created the table.
DYNAMODB_CREATOR_RE = re.compile(r"^The principal in the (?P<operation>[A-Z][A-Za-z]+) request is the user who created "
                                 r"the table\.$")
# What a request the DynamoDB guide names without an event is sent for, when it is for the key the caller selected.
DYNAMODB_SELECTED_RE = re.compile(r"\bthe KMS key you selected\b")
# The sentence of a DynamoDB event's lead naming the kinds of key it is sent for: "When you use a customer managed key
# or an AWS managed key to protect your DynamoDB table".
DYNAMODB_KEYS_USED_RE = re.compile(r"^When you use (?P<kinds>.+?) to protect your DynamoDB table\b")
# A kind of key the DynamoDB guide names, with its article: "an AWS managed key".
KEY_KIND_RE = re.compile(r"^(?:an? )?(?P<manager>\S+) managed key$")
# botocore's sentence of a boolean member taking an AWS managed key: SSESpecification's Enabled.
MANAGED_KEY_ENABLED_RE = re.compile(r"\bIf enabled \(true\),.*?\ban Amazon Web Services managed key is used\b")
# botocore's sentence of a member naming a key that names the key taken where it is absent: KMSMasterKeyId's "the
# default DynamoDB key alias/aws/dynamodb".
DEFAULT_KEY_RE = re.compile(r"\bthe default \w+ key (?P<key>alias/[A-Za-z0-9/_-]*[A-Za-z0-9_-])")
# botocore's AWS KMS sentence on the alias prefix the keys of one manager hold: "The alias/aws/ prefix is reserved for
# Amazon Web Services managed keys".
MANAGED_ALIAS_PREFIX_RE = re.compile(r"\bThe (?P<prefix>alias/[a-z]+/) prefix is reserved for "
                                     r"(?P<manager>[A-Z][a-z]+(?: [A-Z][a-z]+)*) managed keys\b")


def dynamodb_forwarded(documents: list[dict], source: dict, model: dict | None = None,
                       kms_model: dict | None = None) -> dict[str, dict[str, list[dict]]]:
    """The AWS KMS requests a DynamoDB operation selecting a customer managed key for a table has DynamoDB make as the
    caller, from the DynamoDB developer guide (`source`, `load_dynamodb_kms_permissions`): "When you select a customer
    managed key to protect a DynamoDB table, DynamoDB gets permission to use the KMS key on behalf of the principal who
    makes the selection". Its AWS CloudTrail events say whom each request is made as: one whose lead says "The principal
    in the CreateGrant request is the user who created the table" is made as the caller, as the event's identity must
    agree; GenerateDataKey is made as DynamoDB (`AWSService`), and Decrypt, made as "the principal in your AWS account
    who is accessing the table", is a read's (`dynamodb_held_forwarded`). A request the guide names without an event,
    for "the KMS key you selected" (DescribeKey), is made as the caller too where the guide's example policy for a
    customer managed key, which "provides only the required permissions", gives it through `kms:ViaService` and lets
    DynamoDB's service principal make it in no statement. Each such request must be an action of that statement and of
    the permissions DynamoDB requires, and is taken in that statement's order.

    Each request is made on the kinds of key the guide says it is made as the caller for: an event's on those its lead
    names ("When you use a customer managed key or an AWS managed key to protect your DynamoDB table"), each of whose
    example key policies must give it through `kms:ViaService`; one without an event on those whose example policy
    gives it so and lets DynamoDB's service principal make it in no statement (DescribeKey not on the AWS managed key,
    whose policy lets DynamoDB's principal make `kms:Describe*`). A request made on one kind alone carries
    `keyManager`, the member of botocore's AWS KMS key record whose value names that kind (`KeyManager`, `CUSTOMER`:
    the kind's first word). One made on the AWS managed key carries `unnamed`, what a request naming no key takes, as
    botocore's DynamoDB model says: the key "the default DynamoDB key alias/aws/dynamodb" names, under the alias prefix
    botocore's AWS KMS model reserves for the AWS managed keys, where the boolean member beside the key's ("If enabled
    (true), ... an Amazon Web Services managed key is used") is true.

    The operations are those of botocore's model whose request reaches the structure holding the member the guide's AWS
    CLI examples name the key with (`--sse-specification ...KMSMasterKeyId=...` of `create-table` and `update-table`):
    those creating or updating a table, restoring one and importing one, each with the path of members naming the key
    (`named`) and the resource type whose ARN's variables its request carries (`of`). Each request carries, as
    `forwarded`'s do, the one resource type the Service Reference gives the action, its `ViaService` key and the
    model's endpoint prefix;
    `kms:ViaService` names DynamoDB's endpoint ("dynamodb.*.amazonaws.com" in the statement). Where the event gives the
    request's parameters, the use carries them as `request`, under the members botocore's AWS KMS model gives them, the
    service's principal in the event's Region as `${ServicePrincipal}` and each encryption context pair as the variable
    of the ARN format of the operations' resource whose words its value names ("name of the table": `${TableName}`,
    "account ID": `${Account}`).

    A statement naming another endpoint, an event invoked by another service or whose lead and identity disagree, a
    caller's request that is not an action of the statement or of the required permissions, that DynamoDB's principal
    may make itself or that the reference does not give a key alone, a parameter or constraint botocore's AWS KMS
    request has no member for, a context value naming no one variable, or no operation reaching the member, fails
    rather than dropping a check, as do an event naming no kind of key, a kind no example policy or no value of
    botocore's key record gives the request to, and a model saying not which key a request naming none takes."""
    by_name = {document.get("Name"): document for document in documents}
    if "dynamodb" not in by_name or "kms" not in by_name:
        return {}
    from fnmatch import fnmatchcase

    from botocore import xform_name
    data = resolve_botocore_data(None)[0] if model is None or kms_model is None else None
    if model is None:
        model = load_model(latest_model_dir(data, "dynamodb"))
    if kms_model is None:
        kms_model = load_model(latest_model_dir(data, "kms"))
    endpoint = model["metadata"]["endpointPrefix"]
    page = "the DynamoDB developer guide"
    policy = source["keyPolicies"]["customerManaged"]
    vias = [value for keys in policy["condition"].values() for key, value in keys.items() if key == "kms:ViaService"]
    if vias != [f"{endpoint}.*.amazonaws.com"]:
        raise ValueError(f"{page} conditions DynamoDB's use of a customer managed key on kms:ViaService {vias}, not "
                         f"the {endpoint} endpoint in any Region")
    policies = {re.match(r"[a-z]+", name).group(0).upper(): statement
                for name, statement in source["keyPolicies"].items()}
    for kind, statement in policies.items():
        through = [value for keys in statement["condition"].values() for key, value in keys.items()
                   if key == "kms:ViaService"]
        if len(through) != 1 or not fnmatchcase(through[0], f"{endpoint}.*.amazonaws.com"):
            raise ValueError(f"{page} conditions DynamoDB's use of a key managed by {kind} on kms:ViaService "
                             f"{through}, not the {endpoint} endpoint")
    operations = _dynamodb_key_operations(model, source["keyMembers"], xform_name, page)
    callers = {}
    for event in source["events"]:
        if event["invokedBy"] != f"{endpoint}.amazonaws.com":
            raise ValueError(f"{page} gives {event['eventName']} invoked by {event['invokedBy']}, not DynamoDB")
        creators = [match.group("operation") for sentence in event["lead"]
                    for match in [DYNAMODB_CREATOR_RE.match(sentence)] if match]
        if creators and (creators != [event["eventName"]] or event["userIdentity"] == "AWSService"):
            raise ValueError(f"{page} says the principal who created the table makes {creators}, under the event of "
                             f"{event['eventName']} made as {event['userIdentity']}")
        if creators:
            callers[f"kms:{event['eventName']}"] = event
    service = f"{endpoint}.amazonaws.com"

    def made_itself(action: str, statement: dict) -> bool:
        """Whether the example policy `statement` lets DynamoDB's service principal make `action` itself."""
        return any(each["service"] == service and each["effect"] == "Allow"
                   and any(fnmatchcase(action, allowed) for allowed in each["actions"])
                   for each in statement["servicePrincipals"])
    for request in source["requests"]:
        if DYNAMODB_SELECTED_RE.search(request["purpose"]):
            action = f"kms:{request['operation']}"
            if made_itself(action, policy):
                raise ValueError(f"{page} lets DynamoDB's service principal make {action} on a customer managed key "
                                 f"itself, so it says not whom the request for the key you selected is made as")
            callers.setdefault(action, None)
    required = {permission["action"] for permission in source["minimum"]["permissions"]}
    unknown = sorted(action for action in callers if action not in policy["actions"] or action not in required)
    if unknown or not callers:
        raise ValueError(f"{page} has DynamoDB make {sorted(callers)} as the caller, not actions of its key policy "
                         f"statement {policy['actions']} and of the permissions it requires {sorted(required)}")
    managed = {}
    for action, event in callers.items():
        if event is None:
            managed[action] = [kind for kind, statement in policies.items()
                             if any(fnmatchcase(action, allowed) for allowed in statement["actions"])
                             and not made_itself(action, statement)]
            continue
        named = [match.group("kinds") for sentence in event["lead"]
                 for match in [DYNAMODB_KEYS_USED_RE.match(sentence)] if match]
        found = [KEY_KIND_RE.match(each.strip()) for each in (named[0].split(" or ") if len(named) == 1 else [])]
        managed[action] = [match.group("manager").upper() for match in found if match]
        if not found or len(managed[action]) != len(found):
            raise ValueError(f"{page} names the kinds of key DynamoDB makes {action} as the caller for as {named}, "
                             f"not one sentence of kinds")
        refused = [kind for kind in managed[action] if kind not in policies
                   or not any(fnmatchcase(action, allowed) for allowed in policies[kind]["actions"])
                   or made_itself(action, policies[kind])]
        if refused:
            raise ValueError(f"{page} has DynamoDB make {action} as the caller on keys managed by {refused}, whose "
                             f"example key policy gives it not through kms:ViaService alone")
    manager, values = _kms_key_manager(kms_model, {kind for found in managed.values() for kind in found}, page)
    unnamed = _dynamodb_unnamed_keys(model, kms_model, operations, values, page)
    of, variables = _dynamodb_context_variables(by_name, list(operations), source["context"], page)
    uses = []
    for action in (action for action in policy["actions"] if action in callers):
        listed, kinds = _action_and_types(by_name, action)
        if listed is None or kinds != ["key"]:
            raise ValueError(f"{page} has DynamoDB make {action} as the caller, an action the Service Reference does "
                             f"not give a key alone")
        use = _forwarded_use(action, listed, kinds[0], endpoint)
        if "viaService" not in use:
            raise ValueError(f"{page} conditions {action} on kms:ViaService, which the Service Reference does not give "
                             f"it")
        event = callers[action]
        request = _dynamodb_kms_request(kms_model, action, event, endpoint, variables, page) if event else None
        uses.append((managed[action], {**use, **({"request": request} if request else {})}))
    for made_on, use in uses:
        if set(made_on) != set(values) and len(made_on) != 1:
            raise ValueError(f"{page} has DynamoDB make {use['action']} as the caller on {made_on}, not on one kind "
                             f"of key or every kind")
    found = {}
    for name, named in operations.items():
        default = unnamed[name]
        found[name] = [{**use, "named": named, "of": of,
                        **({"keyManager": {"member": manager, "value": made_on[0]}}
                           if set(made_on) != set(values) else {}),
                        **({"unnamed": {"when": default["when"], "resource": default["resource"]}}
                           if default["manager"] in made_on else {})}
                       for made_on, use in uses]
    return {"dynamodb": found}


def _kms_key_manager(kms_model: dict, kinds: set[str], page: str) -> tuple[str, list[str]]:
    """The member of botocore's AWS KMS model whose values name the manager of a key, the kinds of key the DynamoDB
    guide names by their first word ("customer managed key": `CUSTOMER`), with all its values: `KeyManager`."""
    shapes = kms_model["shapes"]
    members = {(member, data["shape"]) for shape in shapes.values() if shape.get("type") == "structure"
               for member, data in (shape.get("members") or {}).items()
               if kinds <= set(shapes.get(data["shape"], {}).get("enum") or [])}
    if not kinds or len({member for member, _ in members}) != 1 or len({shape for _, shape in members}) != 1:
        raise ValueError(f"{page} names the kinds of key {sorted(kinds)}, the values of no one member of botocore's "
                         f"AWS KMS model")
    member, shape = next(iter(members))
    return member, list(shapes[shape]["enum"])


def _dynamodb_unnamed_keys(model: dict, kms_model: dict, operations: dict[str, str], managers: list[str],
                           page: str) -> dict[str, dict]:
    """By operation, what its request naming no key at its path takes, as botocore's DynamoDB model says: the key
    "the default DynamoDB key alias/aws/dynamodb" names in the key member's words, where the boolean member beside it
    that "If enabled (true), ... an Amazon Web Services managed key is used" is true, with the manager the alias prefix
    botocore's AWS KMS model reserves gives ("The alias/aws/ prefix is reserved for Amazon Web Services managed keys":
    `AWS`, the words' initials)."""
    shapes = model["shapes"]
    operation = kms_model["operations"].get("CreateAlias", {})
    request = kms_model["shapes"].get(operation.get("input", {}).get("shape"), {})
    reserved = MANAGED_ALIAS_PREFIX_RE.search(_documentation_text(
        ((request.get("members") or {}).get("AliasName") or {}).get("documentation", "")))
    manager = "".join(word[0] for word in reserved.group("manager").split()) if reserved else None
    if manager not in managers:
        raise ValueError(f"botocore's AWS KMS model reserves an alias prefix for no manager of {managers}")
    unnamed = {}
    for name, path in operations.items():
        steps = path.split(".")
        holder = shapes[model["operations"][name]["input"]["shape"]]
        for step in steps[:-1]:
            holder = shapes[holder["members"][step]["shape"]]
        members = holder.get("members") or {}
        enabled = [member for member, data in members.items()
                   if shapes.get(data["shape"], {}).get("type") == "boolean"
                   and MANAGED_KEY_ENABLED_RE.search(_documentation_text(data.get("documentation", "")))]
        default = DEFAULT_KEY_RE.search(_documentation_text(members[steps[-1]].get("documentation", "")))
        if len(enabled) != 1 or default is None or not default.group("key").startswith(reserved.group("prefix")):
            raise ValueError(f"botocore's {name} request says not which key it takes naming none at {path}: the "
                             f"boolean members taking an AWS managed key {enabled}, the default key "
                             f"{default.group('key') if default else None}")
        unnamed[name] = {"when": ".".join([*steps[:-1], enabled[0]]), "resource": default.group("key"),
                         "manager": manager}
    return unnamed


def _dynamodb_key_operations(model: dict, members: list[dict], xform_name, page: str) -> dict[str, str]:
    """The operations of botocore's DynamoDB model whose request reaches the structure holding the member the guide's
    AWS CLI examples name the key with, each with the path of members to the key: the option of each example's command
    names a member of its operation's request, whose structure has the member."""
    shapes = model["shapes"]
    holders = set()
    for example in members:
        named = [name for name in model["operations"] if xform_name(name, "-") == example["command"]]
        request = shapes.get(((model["operations"].get(named[0]) or {}).get("input") or {}).get("shape")) \
            if len(named) == 1 else None
        found = [member for member in (request or {}).get("members") or {}
                 if xform_name(member, "-") == example["option"].removeprefix("--")]
        holder = request["members"][found[0]]["shape"] if len(found) == 1 else None
        if holder is None or example["member"] not in (shapes.get(holder, {}).get("members") or {}):
            raise ValueError(f"{page} names the key with aws dynamodb {example['command']} {example['option']} "
                             f"{example['member']}, which botocore's model has no member of")
        holders.add(holder)

    def paths(shape: str, seen: frozenset) -> list[list[str]]:
        """Each path of members from `shape` to a holder's key member; a list or map on the way reaches none."""
        if shape in holders:
            return [[key] for key in {example["member"] for example in members}
                    if key in (shapes[shape].get("members") or {})]
        if shape in seen:
            return []
        return [[name, *rest] for name, member in (shapes.get(shape, {}).get("members") or {}).items()
                for rest in paths(member["shape"], seen | {shape})]

    operations = {}
    for name, operation in sorted(model["operations"].items()):
        found = paths(operation["input"]["shape"], frozenset()) if "input" in operation else []
        if len(found) > 1:
            raise ValueError(f"{page} names the key with {sorted(holders)}, which botocore's {name} request reaches "
                             f"at {['.'.join(path) for path in found]}, not at one member")
        if found:
            operations[name] = ".".join(found[0])
    if not operations:
        raise ValueError(f"{page} names the key with {sorted(holders)}, which no operation of botocore's model reaches")
    return operations


def _dynamodb_context_variables(by_name: dict, operations: list[str], context: list[dict],
                                page: str) -> tuple[str, dict]:
    """The one resource type every operation is authorized on (a restore from a backup is on the backup too), and each
    encryption context key as the variable of the type's ARN format whose words its value names: "name of the table"
    names `TableName`."""
    types = set.intersection(*({*(_action_and_types(by_name, f"dynamodb:{operation}")[1] or [])}
                               for operation in operations))
    formats = [arn for resource in by_name["dynamodb"].get("Resources") or [] if resource.get("Name") in types
               for arn in resource.get("ARNFormats") or []]
    if len(types) != 1 or len(formats) != 1:
        raise ValueError(f"{page} gives the operations {operations} the shared resource types {sorted(types)}, not "
                         f"one with one ARN format")
    names = re.findall(r"\$\{(\w+)}", formats[0])
    variables = {}
    for pair in context:
        words = set(pair["value"].lower().split())
        matched = [name for name in names
                   if {word.lower() for word in re.findall(r"[A-Z][a-z]*", name)} <= words]
        if len(matched) != 1:
            raise ValueError(f"{page} gives the encryption context {pair['key']} the {pair['value']}, which names "
                             f"{matched} of the variables of {formats[0]}, not one")
        variables[pair["key"]] = "${" + matched[0] + "}"
    return next(iter(types)), variables


def _dynamodb_kms_request(kms_model: dict, action: str, event: dict, endpoint: str, variables: dict,
                          page: str) -> dict:
    """The parameters of the request DynamoDB sends for `action`, under the member botocore's AWS KMS model gives
    each, a value naming DynamoDB's endpoint in the event's Region written `${ServicePrincipal}`, and each pair of an
    encryption context constraint as its variable."""
    operation = kms_model["operations"].get(action.split(":", 1)[1])
    members = kms_model["shapes"].get(((operation or {}).get("input") or {}).get("shape"), {}).get("members") or {}
    by_lower = {member.lower(): member for member in members}
    principal = f"{endpoint}.{event['awsRegion']}.amazonaws.com"
    request = {}
    for name, value in event["request"].items():
        if name == "encryptionContext" or name.lower() not in by_lower:
            raise ValueError(f"{page} has DynamoDB send {action} with {name}, which botocore's AWS KMS request has "
                             f"no member for or which no caller's request carries")
        member = by_lower[name.lower()]
        if isinstance(value, dict):
            inner = {each.lower(): each for each in
                     kms_model["shapes"].get(members[member]["shape"], {}).get("members") or {}}
            unknown = [each for each in value if each.lower() not in inner]
            if unknown:
                raise ValueError(f"{page} has DynamoDB send {action} with {name} {unknown}, which botocore's AWS KMS "
                                 f"model has no member for")
            value = {inner[each.lower()]: {key: variables[key] for key in pairs} for each, pairs in value.items()}
        request[member] = "${ServicePrincipal}" if value == principal else value
    return request


def dynamodb_held_forwarded(documents: list[dict], source: dict, model: dict | None = None,
                            kms_model: dict | None = None,
                            led: list[dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The request a DynamoDB call on a table's items has DynamoDB make to AWS KMS as the caller, on the key the table
    is encrypted under, from AWS's emulator of DynamoDB (`source`, `load_dynamodb_key_use`): the operation the decision
    names on the KMS crate's store, made through DynamoDB's endpoint, for a key whose manager is the one it names alone,
    with the encryption context it gives, for each operation whose handler asks it, and for each operation an example
    policy of the developer guide's (`led`, `load_dynamodb_led_policies`) gives the same action
    (`_led_operations`: UpdateContributorInsights, "For tables encryped by KMS key, the user needs to have kms:Decrypt
    permissions in order to update Contributor Insights"). As `forwarded`'s do, the use carries
    the one resource type the Service Reference gives the action, its `ViaService` key and the endpoint prefix of
    `model` (botocore's DynamoDB model unless given); beside them:

    The action is the operation in the namespace of the KMS model's endpoint prefix. `of`, the type of the table the
    decision is passed, a resource type of the reference's; `held`, the member of that
    table's description holding the key, as botocore names it (`SSEDescription.KMSMasterKeyArn`); `keyManager`, the
    member of the one structure of botocore's AWS KMS model (`kms_model`) the key's field the decision reads is, and
    the value it decides keys of alone, one of the member's enum; `context`, the member of the action's request in that
    model the function giving the context is named for, and each of its pairs' key with the variable of the type's ARN
    format whose value it holds: the description's member the table's field is, or the account.

    Nothing where the reference has no document of either namespace. An operation botocore does not have, a KMS
    operation the reference does not give a key alone or no `ViaService`, a use not made through the service, a type
    the reference does not give, a field or value of no such member, a context no member of the request is named for,
    or a pair holding what the ARN format has no variable for, fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    if "dynamodb" not in by_name:
        return {}
    model = _botocore_model("dynamodb") if model is None else model
    kms_model = _botocore_model("kms") if kms_model is None else kms_model
    endpoint = model["metadata"]["endpointPrefix"]
    kms = kms_model["metadata"]["endpointPrefix"]
    if kms not in by_name:
        return {}
    operation = source["operation"]
    if operation not in kms_model["operations"] or source.get("throughService") is not True:
        raise ValueError(f"the emulator of DynamoDB decides {operation}, which botocore's AWS KMS model does not have, "
                         f"or not through the service")
    action = f"{kms}:{operation}"
    listed, kinds = _action_and_types(by_name, action)
    if listed is None or kinds != ["key"]:
        raise ValueError(f"the emulator of DynamoDB decides {action}, an action the Service Reference does not give a "
                         f"key alone")
    use = _forwarded_use(action, listed, kinds[0], endpoint)
    if "viaService" not in use:
        raise ValueError(f"the emulator of DynamoDB decides {action} through the service, which the Service Reference "
                         f"gives no {kms}:ViaService")
    formats = [each.get("ARNFormats") or [] for each in by_name["dynamodb"].get("Resources") or []
               if each.get("Name") == source["of"]]
    if len(formats) != 1 or len(formats[0]) != 1:
        raise ValueError(f"the emulator of DynamoDB decides the use for a {source['of']}, which the Service Reference "
                         f"gives no one ARN format")
    variables = re.findall(r"\$\{(\w+)}", formats[0][0])
    manager = source["keyManager"]
    owners = [(name, member) for name, shape in kms_model["shapes"].items() if shape.get("type") == "structure"
              for member in shape.get("members") or {} if _snake(member) == manager["field"]]
    if len(owners) != 1 or manager["value"] not in kms_model["shapes"].get(
            kms_model["shapes"][owners[0][0]]["members"][owners[0][1]]["shape"], {}).get("enum", []):
        raise ValueError(f"the emulator of DynamoDB decides keys whose {manager['field']} is {manager['value']}, no "
                         f"value of one member of botocore's AWS KMS model")
    request = kms_model["shapes"][kms_model["operations"][operation]["input"]["shape"]].get("members") or {}
    function = source["context"]["function"]
    named = [member for member in request if function == _snake(member) or function.endswith("_" + _snake(member))]
    if len(named) != 1:
        raise ValueError(f"the emulator of DynamoDB gives the context by {function}, which names no one member of "
                         f"botocore's {action} request")
    pairs = {}
    for pair in source["context"]["pairs"]:
        holds = pair["holds"]
        variable = "Account" if holds == "account" else holds.get("member") if isinstance(holds, dict) else None
        if variable not in variables:
            raise ValueError(f"the emulator of DynamoDB gives {pair['key']} what the {source['of']} ARN format "
                             f"{formats[0][0]} has no variable for")
        pairs[pair["key"]] = variable
    record = model["shapes"].get(source["record"], {})
    for step in source["held"].split("."):
        record = model["shapes"].get(((record.get("members") or {}).get(step) or {}).get("shape"), {})
    if not record:
        raise ValueError(f"botocore's DynamoDB model has no member {source['held']} of {source['record']}")
    unknown = [name for name in source["operations"] if name not in model["operations"]]
    if unknown or not source["operations"]:
        raise ValueError(f"the emulator of DynamoDB decides the use for {unknown}, operations botocore does not have")
    held = {**use, "of": source["of"], "held": source["held"],
            "keyManager": {"member": owners[0][1], "value": manager["value"]},
            "context": {"member": named[0], "pairs": pairs}}
    operations = set(source["operations"]) | set(_led_operations(led or [], action, endpoint, model))
    return {"dynamodb": {name: [held] for name in sorted(operations)}}


def kinesis_held_forwarded(documents: list[dict], source: dict, model: dict | None = None,
                           kms_model: dict | None = None) -> dict[str, dict[str, list[dict]]]:
    """The request a read or write of an encrypted Kinesis stream has Kinesis make to AWS KMS as the caller, on the key
    the stream's description holds, from the Kinesis Data Streams developer guide (`source`,
    `load_kinesis_kms_permissions`), in the form `dynamodb_held_forwarded` gives a table's.

    The guide says what producers and consumers need, and names the actions of each: those its example policies allow
    beside the KMS action, those its table gives each kind of stream consumer, and the operations of a queue's
    consumer. Of these an operation asks AWS KMS where botocore gives it AWS KMS's access denied error, as one of its
    errors or, for `SubscribeToShard`, of the events it streams: a consumer's `DescribeStream` has none and asks
    nothing. `refusals` gives the error the operation answers AWS KMS's own with, for each botocore gives both
    (`_kms_refusals`). The key is one whose manager is not the default key's, which "does not require application of
    custom IAM permissions". The context's one pair holds the stream's ARN (`Arn`).

    Nothing where the reference has no document of either namespace. A KMS action the reference does not give a key
    alone or no `ViaService`, an operation of a caller botocore does not have, one two kinds of caller make with
    different actions, a type the reference does not give, keys of kinds botocore's AWS KMS model does not have, or no
    one member of the stream's description holding a key fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    if not {"kinesis", "kms"} <= set(by_name):
        return {}
    model = _botocore_model("kinesis") if model is None else model
    kms_model = _botocore_model("kms") if kms_model is None else kms_model
    page = "the Kinesis Data Streams developer guide"
    of = source["context"]["arnOf"]
    if of not in [each.get("Name") for each in by_name["kinesis"].get("Resources") or []]:
        raise ValueError(f"{page} gives the encryption context the ARN of a {of}, no resource type of the Service "
                         f"Reference's")
    default, own = source["keys"]["default"].upper(), source["keys"]["own"].upper()
    member, managers = _kms_key_manager(kms_model, {default, own}, page)
    if default == own or set(managers) != {default, own}:
        raise ValueError(f"{page} names the kinds of key {default} and {own}, not the two of botocore's AWS KMS model")
    description = model["shapes"].get("StreamDescription", {}).get("members") or {}
    held = [name for name in description if name.endswith("KeyId")]
    if len(held) != 1:
        raise ValueError(f"botocore's Kinesis model gives a stream's description the keys {held}, not one")
    asked: dict[str, str] = {}
    consumed = [action.split(":", 1)[1] for path in source["consumptionPaths"] for action in path["actions"]]
    for caller in source["callers"]:
        names = [action.split(":", 1)[1] for action in caller["actions"]]
        needs = [(name, caller["action"]) for name in names]
        if caller["callers"] == "consumers":
            needs += [(name, caller["action"]) for name in consumed]
            needs += [(name, source["queueConsumers"]["action"]) for name in source["queueConsumers"]["operations"]]
        for name, action in needs:
            if name not in model["operations"] or asked.setdefault(name, action) != action:
                raise ValueError(f"{page} gives {name} the KMS action {action}, an operation botocore does not have or "
                                 f"one it gives another")
    found = {}
    for name, action in sorted(asked.items()):
        kms_operation = action.split(":", 1)[1]
        refusals = _kms_refusals(model, name, kms_model, kms_operation)
        if not refusals:
            continue
        listed, kinds = _action_and_types(by_name, action)
        request = kms_model["shapes"][kms_model["operations"][kms_operation]["input"]["shape"]].get("members") or {}
        if listed is None or kinds != ["key"] or "EncryptionContext" not in request:
            raise ValueError(f"{page} gives {name} {action}, an action the Service Reference does not give a key alone "
                             f"or whose request takes no encryption context")
        use = _forwarded_use(action, listed, kinds[0], model["metadata"]["endpointPrefix"])
        if "viaService" not in use:
            raise ValueError(f"{page} gives {name} {action}, which the Service Reference gives no kms:ViaService")
        found[name] = [{**use, "of": of, "held": held[0], "keyManager": {"member": member, "value": own},
                        "context": {"member": "EncryptionContext", "pairs": {source["context"]["key"]: "Arn"}},
                        "refusals": refusals}]
    if {use["action"] for uses in found.values() for use in uses} != {each["action"] for each in source["callers"]}:
        raise ValueError(f"botocore gives no operation of a kind of caller {page} names an AWS KMS error")
    return {"kinesis": found}


def _kms_refusals(model: dict, operation: str, kms_model: dict, kms_operation: str) -> dict[str, str]:
    """The error `operation` of `model` answers each of AWS KMS's with, by AWS KMS's name for it: access denied, and
    each botocore gives `kms_operation`, named for AWS KMS (`DisabledException`, `KMSDisabledException`). An operation
    names its errors itself or, streaming its answer, among its events. None where it has no access denied one."""
    shapes = model["shapes"]
    spec = model["operations"][operation]
    named = {error["shape"] for error in spec.get("errors") or []}
    for member in (shapes.get((spec.get("output") or {}).get("shape"), {}).get("members") or {}).values():
        if shapes.get(member["shape"], {}).get("eventstream"):
            named |= {event["shape"] for event in shapes[member["shape"]]["members"].values()}
    denied = "AccessDeniedException"
    own = [denied, *(error["shape"] for error in kms_model["operations"][kms_operation].get("errors") or [])]
    found = {name: answered for name in own for answered in [name if name.startswith("KMS") else f"KMS{name}"]
             if answered in named}
    return dict(sorted(found.items())) if denied in found else {}


def held_forwarded(documents: list[dict]) -> dict[str, dict[str, list[dict]]]:
    """Each service's requests to another, as its caller, on what the record of a resource holds."""
    return {**dynamodb_held_forwarded(documents, load_dynamodb_key_use(), led=load_dynamodb_led_policies()),
            **kinesis_held_forwarded(documents, load_kinesis_kms_permissions())}


def _led_operations(led: list[dict], action: str, namespace: str, model: dict) -> list[str]:
    """The operations of `model` an example policy of the developer guide's needs `action` for: one whose leading
    sentence names the action, allowing it beside the action of `namespace` each of those operations is named, as the
    Contributor Insights page's policy allowing kms:Decrypt beside dynamodb:UpdateContributorInsights is led by "For
    tables encryped by KMS key, the user needs to have kms:Decrypt permissions in order to update Contributor Insights".
    A policy so led that allows not the action, or no action of an operation botocore has, fails rather than dropping
    a check."""
    found = []
    for example in led:
        if not any(re.search(rf"(?<![\w:]){re.escape(action)}(?![\w*])", lead["text"]) for lead in example["lead"]):
            continue
        allowed = [each for statement in example["statements"] if statement["effect"] == "Allow"
                   for each in statement["actions"]]
        own = [each.split(":", 1)[1] for each in allowed if each.split(":", 1)[0] == namespace]
        if action not in allowed or not own or any(name not in model["operations"] for name in own):
            raise ValueError(f"the developer guide's example '{example['heading']}' is led by a sentence naming "
                             f"{action} but allows {allowed}, not it beside the action of an operation botocore's "
                             f"{namespace} model has")
        found += own
    return found


# An ARN whose resource is a type and a path ending with two parts, as a service-linked role's is: the IAM user guide's
# arn:aws:iam::*:role/aws-service-role/<service principal>/<role name>.
ROLE_PATH_RE = re.compile(r"arn:[^:]+:(?P<service>[^:]+)::[^:]*:(?P<type>[^/:]+)/(?:[^/]+/)*"
                          r"(?P<principal>[^/]+)/(?P<name>[^/]+)")


# The sentence of a page's section on creating its service-linked role that says what has its service create it: "When
# you enable Contributor Insights in the AWS Management Console, the AWS CLI, or the AWS API, CloudWatch Contributor
# Insights for DynamoDB creates the service-linked role for you."
ROLE_CREATED_RE = re.compile(r"^When you (?P<deed>[a-z]+) .+, .+ creates the service-linked role for you(?: again)?\.$")


def created_roles(documents: list[dict], pages: list[dict], model: dict | None = None,
                  models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The service-linked roles an operation of `model` (botocore's DynamoDB model unless given) has its service create
    as the caller the first time, from the example policies of its developer guide's pages (`pages`,
    `load_dynamodb_led_pages`): a statement allowing another namespace's action on a resource whose ARN's path ends
    with a service principal and the role's name, under a condition holding that principal, beside the action of the
    one operation of `model`'s namespace the example allows. The Contributor Insights page's "Enable or disable"
    policy allows `iam:CreateServiceLinkedRole` on the role
    `aws-service-role/contributorinsights.dynamodb.amazonaws.com/AWSServiceRoleForDynamoDBCloudWatchContributorInsights`
    under `"StringLike": {"iam:AWSServiceName": "contributorinsights.dynamodb.amazonaws.com"}` beside
    `dynamodb:UpdateContributorInsights`, and the Kinesis Data Streams page's "Enable" policy alike beside
    `dynamodb:EnableKinesisStreamingDestination`; both pages: "You must configure permissions to allow an IAM entity
    (such as a user, group, or role) to create, edit, or delete a service-linked role".

    Each: the action, the one resource type the Service Reference gives it, the principal, the role's name, the request
    the service makes, each member of botocore's request of the action a key of the condition is named for holding the
    principal (`AWSServiceName` for `iam:AWSServiceName`), and what the operation's request holds when it creates the
    role (`when`), from the deed the page's section on creating the role names: "When you enable Contributor Insights
    ..., CloudWatch Contributor Insights for DynamoDB creates the service-linked role for you". An operation named for
    the deed (EnableKinesisStreamingDestination) holds nothing more; another holds the deed, as botocore spells it, in
    the one member of its request whose values give it (UpdateContributorInsights' `ContributorInsightsAction`
    `ENABLE`). A page naming no deed or several, or an operation neither named for the deed nor with one such member,
    fails. Each role carries the endpoint of the service creating it, botocore's `endpointPrefix` of `model`, which the
    forward access sessions page says the request is called via. Nothing where the reference has no document of
    `model`'s namespace or the action's. An action the reference does not give one resource type, the ARN's type, or
    botocore no operation for, an ARN of another namespace, a role or principal under a wildcard, a condition key the
    reference does not give the action or no member of its request is named for, or holding anything but the principal,
    a statement allowing a role besides other resources, or an example allowing no or more than one action of an
    operation of `model` beside it, fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    model = _botocore_model("dynamodb") if model is None else model
    namespace = model["metadata"]["endpointPrefix"]
    if namespace not in by_name:
        return {}
    models = {} if models is None else models
    found: dict[str, list[dict]] = {}
    for page, example in ((page, example) for page in pages for example in page["examples"]):
        allowed = [statement for statement in example["statements"] if statement["effect"] == "Allow"]
        for statement in allowed:
            spaces = {action.split(":", 1)[0] for action in statement["actions"]}
            paths = [ROLE_PATH_RE.fullmatch(resource) for resource in statement["resources"]]
            held = {value for keys in statement["condition"].values() for values in keys.values() for value in values}
            if spaces == {namespace} or not held & {path["principal"] for path in paths if path}:
                continue
            where = f"the developer guide's example '{example['heading']}'"
            if not all(paths) \
                    or len({(path["principal"], path["name"], path["service"], path["type"]) for path in paths}) != 1 \
                    or "*" in paths[0]["principal"] + paths[0]["name"] or {paths[0]["service"]} != spaces:
                raise ValueError(f"{where} allows {statement['actions']} on {statement['resources']}, not one "
                                 f"service-linked role of their namespace named whole")
            principal, role, kind = paths[0]["principal"], paths[0]["name"], paths[0]["type"]
            space = paths[0]["service"]
            if space not in by_name:
                continue
            space_model = models.get(space) or _botocore_model(space)
            own = [each.split(":", 1)[1] for each in
                   dict.fromkeys(action for other in allowed for action in other["actions"])
                   if each.split(":", 1)[0] == namespace]
            if len(own) != 1 or own[0] not in model["operations"]:
                raise ValueError(f"{where} allows {statement['actions']} beside {own}, not the action of one "
                                 f"operation botocore's {namespace} model has")
            for action in statement["actions"]:
                listed, kinds = _action_and_types(by_name, action)
                short = action.split(":", 1)[1]
                if listed is None or kinds != [kind] or short not in space_model["operations"]:
                    raise ValueError(f"{where} allows {action} on a {kind}, which the Service Reference does not give "
                                     f"it alone or botocore's {space} model has no operation for")
                members = space_model["shapes"][space_model["operations"][short]["input"]["shape"]].get("members") \
                    or {}
                request = {}
                for operator, keys in statement["condition"].items():
                    for key, values in keys.items():
                        member = key.split(":", 1)[1]
                        if key not in (listed.get("ActionConditionKeys") or []) or member not in members \
                                or values != [principal]:
                            raise ValueError(f"{where} allows {action} under {operator} {key} {values}, not a key "
                                             f"the Service Reference gives it and botocore's request names holding "
                                             f"{principal} alone")
                        request[member] = principal
                entry = {"action": action, "type": kind, "principal": principal, "role": role, "request": request,
                         "when": _role_created_when(model, own[0], page),
                         "endpoint": model["metadata"]["endpointPrefix"]}
                if entry not in found.setdefault(own[0], []):
                    found[own[0]].append(entry)
    return {namespace: dict(sorted(found.items()))} if found else {}


def stack_properties(documents: list[dict], handlers: dict | None = None,
                     models: dict[str, dict] | None = None) -> dict[str, dict[str, str]]:
    """The operation, as `<namespace>:<Operation>`, whose effect each property of a CloudFormation resource type puts
    into force, by type and property, as `MEASURED_STACK_PROPERTIES` records it: a stack's AWS::DynamoDB::Table
    declaring KinesisStreamSpecification starts streaming to the stream it names, as
    dynamodb:EnableKinesisStreamingDestination does. An entry without a link to its evidence, for an operation
    botocore's model of its namespace (`models`, loaded unless given) has not, or one whose action the type's schema
    does not give its create handler (`handlers`, the vendored CloudFormation handler permissions unless given), fails.
    Nothing for a namespace the reference has no document of."""
    by_name = {document.get("Name"): document for document in documents}
    if handlers is None:
        handlers = json.loads(CFN_HANDLER_PERMISSIONS.read_text(encoding="utf-8"))["types"]
    models = {} if models is None else models
    found: dict[str, dict[str, str]] = {}
    for (kind, name), (action, evidence) in MEASURED_STACK_PROPERTIES.items():
        namespace, operation = action.split(":", 1)
        if namespace not in by_name:
            continue
        if "https://" not in evidence:
            raise ValueError(f"MEASURED_STACK_PROPERTIES gives {kind} {name} with no link to its evidence")
        model = models.get(namespace) or _botocore_model(namespace)
        if operation not in model["operations"]:
            raise ValueError(f"MEASURED_STACK_PROPERTIES gives {kind} {name} {action}, which botocore's {namespace} "
                             f"model has no operation for")
        if action not in ((handlers.get(kind) or {}).get("handlers") or {}).get("create", []):
            raise ValueError(f"MEASURED_STACK_PROPERTIES gives {kind} {name} {action}, which the type's schema does "
                             f"not give its create handler")
        found.setdefault(kind, {})[name] = action
    return {kind: dict(sorted(names.items())) for kind, names in sorted(found.items())}


def _role_created_when(model: dict, operation: str, page: dict) -> dict[str, str]:
    """What `operation`'s request holds when it has its service create the role of `page`, as `created_roles` says."""
    sentences = (page.get("roleCreation") or {}).get("sentences") or []
    deeds = {match["deed"] for match in (ROLE_CREATED_RE.match(each["text"]) for each in sentences) if match}
    if len(deeds) != 1:
        raise ValueError(f"{page['page']} says {sorted(deeds)} of what has its service create its service-linked role, "
                         f"not one deed")
    deed = next(iter(deeds))
    if re.match(re.escape(deed.capitalize()) + r"(?=[A-Z])", operation):
        return {}
    members = model["shapes"][model["operations"][operation]["input"]["shape"]].get("members") or {}
    giving = [name for name, member in members.items()
              if deed.upper() in (model["shapes"][member["shape"]].get("enum") or [])]
    if len(giving) != 1:
        raise ValueError(f"{page['page']} says its service-linked role is created when you {deed}, which {operation} "
                         f"is not named for and gives in {giving}, not in one member of botocore's request")
    return {giving[0]: deed.upper()}


# A service-linked role's name in a page's sentence, as IAM names every such role (AWSServiceRoleFor...).
SERVICE_LINKED_ROLE_RE = re.compile(r"\bAWSServiceRoleFor[A-Za-z0-9_+=,.@-]*[A-Za-z0-9](?![A-Za-z0-9_])")
# The documentation of the member of an IAM request holding a service principal: CreateServiceLinkedRole's
# AWSServiceName, "The service principal for the Amazon Web Services service to which this role is attached."
SERVICE_PRINCIPAL_DOC_RE = re.compile(r"^The service principal\b")


def replica_created_roles(documents: list[dict], source: dict | None, roles: dict[str, list[str]],
                          models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The service-linked roles an operation has its service create as the caller for a member of its request that
    invokes another action, from a section of the DynamoDB developer guide's global tables security pages (`source`,
    `DYNAMODB_GLOBAL_TABLES_PERMISSIONS`): one listing an action on a role alone, after a paragraph naming the one role
    it creates, beside one listing an action botocore's documentation says a member's request invokes
    (`_destination_members`). The page's "Permissions for creating global tables": "Global tables require cross-Region
    replication, which DynamoDB manages through the AWSServiceRoleForDynamoDBReplication service-linked role (SLR). The
    following permission allows DynamoDB to create this role automatically when you create a global table for the
    first time: iam:CreateServiceLinkedRole", beside "You must have the following permissions on the table resource in
    the Regions for the replicas to be added: ..., dynamodb:CreateTableReplica, ...", and botocore's
    ReplicationGroupUpdate: "This request invokes the CreateTableReplica action in the destination Region".

    Each, as `created_roles` gives one: the action, its one resource type, the principal the service-linked role table
    gives the role (`roles`, `load_service_linked_roles`), the role, the request holding the principal in the one
    required member of the action's request botocore documents as the service principal (CreateServiceLinkedRole's
    `AWSServiceName`), nothing the request must hold in a member's value (`when`), the member whose value makes the
    operation create the role (`member`, `ReplicaUpdates.*.Create.RegionName`: a replica to be added), and the endpoint
    of the operation's service. A paragraph naming no role or several, a role the table gives no principal or several,
    a request with no one member holding a principal, or a section listing no action a member invokes, fails rather
    than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    sections: dict[tuple[str, str], list[dict]] = {}
    for page in (source or {}).get("pages", []):
        for requirement in page["requirements"]:
            sections.setdefault((page["page"], requirement["section"]), []).append(requirement)
    invoking = list(_destination_members(documents, models))
    found: dict[str, dict[str, list[dict]]] = {}
    for (url, section), requirements in sections.items():
        for requirement in requirements:
            if len(requirement["actions"]) != 1:
                continue
            action = requirement["actions"][0]
            listed, kinds = _action_and_types(by_name, action)
            if listed is None or kinds != ["role"]:
                continue
            where = f"{url}'s '{section}' lists {action}"
            named = list(dict.fromkeys(name for sentence in requirement.get("lead") or []
                                       for name in SERVICE_LINKED_ROLE_RE.findall(sentence)))
            if len(named) != 1:
                raise ValueError(f"{where} after a paragraph naming {named}, not the one role it creates")
            principals = roles.get(named[0]) or []
            if len(principals) != 1:
                raise ValueError(f"{where} for {named[0]}, which the service-linked role table gives "
                                 f"{len(principals)} principals, not one")
            space, short = action.split(":", 1)
            space_model = (models or {}).get(space) or _botocore_model(space)
            shape = space_model["shapes"][space_model["operations"][short]["input"]["shape"]]
            holding = [member for member in shape.get("required") or [] if SERVICE_PRINCIPAL_DOC_RE.match(
                _plain(shape["members"][member].get("documentation") or ""))]
            if len(holding) != 1:
                raise ValueError(f"{where}, whose request botocore gives {holding} as the member holding a service "
                                 f"principal, not one")
            beside = {each for other in requirements if other is not requirement for each in other["actions"]}
            due = [(namespace, name, member) for namespace, _, name, operation_actions, invoked, member in invoking
                   if f"{namespace}:{invoked}" in beside and invoked in operation_actions]
            if not due:
                raise ValueError(f"{where} beside no action botocore says a member of a request invokes")
            for namespace, name, member in due:
                endpoint = ((models or {}).get(namespace) or _botocore_model(namespace))["metadata"]["endpointPrefix"]
                entry = {"action": action, "type": kinds[0], "principal": principals[0], "role": named[0],
                         "request": {holding[0]: principals[0]}, "when": {}, "member": member, "endpoint": endpoint}
                if entry not in found.setdefault(namespace, {}).setdefault(name, []):
                    found[namespace][name].append(entry)
    return found


def _with_roles(*tables: dict[str, dict[str, list[dict]]]) -> dict[str, dict[str, list[dict]]]:
    """The created roles of each table, by namespace and operation, in order, each once."""
    merged: dict[str, dict[str, list[dict]]] = {}
    for table in tables:
        for namespace, operations in table.items():
            for operation, entries in operations.items():
                kept = merged.setdefault(namespace, {}).setdefault(operation, [])
                kept.extend(entry for entry in entries if entry not in kept)
    return {namespace: dict(sorted(operations.items())) for namespace, operations in merged.items()}


def caller_requests(documents: list[dict], pages: list[dict], model: dict | None = None,
                    models=None) -> dict[str, dict[str, dict[str, list[dict]]]]:
    """The requests an operation of `model` (botocore's DynamoDB model unless given) has its service make to other
    services with its caller's credentials, by the operation and the other service's namespace, from the example
    policies of its developer guide's import and export pages (`pages`, `load_dynamodb_caller_policies`). A policy
    naming no principal is the caller's own: "You can import data from any Amazon S3 bucket you have permission to read
    from. ... An example policy is shown below.", and "Your AWS Identity and Access Management (IAM) policy needs to
    allow you to be able to perform S3 actions (s3:AbortMultipartUpload, s3:PutObject, and s3:PutObjectAcl) and the
    DynamoDB export action (dynamodb:ExportTableToPointInTime)"; one naming a principal is a bucket policy, the bucket
    owner's. The operation making the requests is the one of the actions of `model`'s namespace the policy allows whose
    botocore documentation names one of the other services the policy allows actions of, by a name botocore's model of
    that service gives it (`models`, `_botocore_model` unless given): ImportTable's "Imports table data from an S3
    bucket.", where DescribeImport's "Represents the properties of the import." and ListImports' "Lists completed
    imports within the past 90 days." name none. Each action the policy allows of another service is a request of that
    operation, the import's CloudWatch Logs actions included, which its page gives in the same policy: "must include the
    relevant actions on the source Amazon S3 bucket, and required CloudWatch permissions for providing debugging
    information"; each with the ARN formats of the resources the reference puts it on, none for an action it puts on
    none (checked on every resource). Nothing where the reference has no document of `model`'s namespace, and no request
    of a service it has none of. Each request carries the endpoint of the service making it, botocore's `endpointPrefix`
    of `model`, which the forward access sessions page says it is called via. A policy allowing other services' actions
    beside operations botocore documents none or several of as acting on them, an operation botocore's model lacks, an
    action the reference does not give, a statement that is not an Allow, or an action two policies give one operation,
    fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    model = _botocore_model("dynamodb") if model is None else model
    namespace = model["metadata"]["endpointPrefix"]
    if namespace not in by_name:
        return {}
    models = models or _botocore_model
    found: dict[str, dict[str, list[dict]]] = {}
    for page, example in ((page, example) for page in pages for example in page["examples"]):
        statements = example["statements"]
        if any("principal" in statement for statement in statements):
            # A bucket policy, the bucket owner's: what a caller in another account needs of it is C8's.
            continue
        where = f"the developer guide's example '{example['heading']}' of {page['page']}"
        if any(statement["effect"] != "Allow" for statement in statements):
            raise ValueError(f"{where} gives a statement that is not an Allow, not the policy of a caller")
        actions = list(dict.fromkeys(action for statement in statements for action in statement["actions"]))
        others = list(dict.fromkeys(action.split(":", 1)[0] for action in actions
                                    if action.split(":", 1)[0] != namespace))
        if not others:
            continue
        own = [action.split(":", 1)[1] for action in actions if action.split(":", 1)[0] == namespace]
        lacking = [operation for operation in own if operation not in model["operations"]]
        if lacking:
            raise ValueError(f"{where} allows {lacking} of {namespace}, which botocore's model has no operation for")
        names = {name for space in others for name in _documented_names(models(space))}
        tied = [operation for operation in own
                if _names_any(model["operations"][operation].get("documentation") or "", names)]
        if len(tied) != 1:
            raise ValueError(f"{where} allows actions of {others} beside {own}, of which botocore documents {tied} "
                             f"as acting on them, not one operation")
        for space in others:
            if space not in by_name:
                continue
            formats = _action_arn_formats(by_name[space])
            for action in (action for action in actions if action.split(":", 1)[0] == space):
                if action not in formats:
                    raise ValueError(f"{where} allows {action}, which the Service Reference does not give")
                entries = found.setdefault(tied[0], {}).setdefault(space, [])
                if any(entry["action"] == action for entry in entries):
                    raise ValueError(f"the developer guide's examples give {tied[0]} {action} twice")
                entries.append({"action": action, "arnFormats": formats[action],
                                "endpoint": model["metadata"]["endpointPrefix"]})
    return {namespace: found} if found else {}


def _documented_names(model: dict) -> set[str]:
    """What botocore's `model` calls its service, its id included, as an operation's documentation names it ("an S3
    bucket")."""
    metadata = model.get("metadata") or {}
    return _service_names(model) | ({metadata["serviceId"]} if metadata.get("serviceId") else set())


def _names_any(documentation: str, names: set[str]) -> bool:
    """Whether botocore's `documentation` of an operation names any of `names` as a whole word."""
    said = _documentation_text(documentation)
    return any(re.search(r"(?<![\w-])" + re.escape(name) + r"(?![\w-])", said) for name in names)


def _mwaa_grant(grant: dict, kms_model: dict, members: dict, endpoint: str, resource: str, named: list[str]) -> dict:
    """The request making a grant the MWAA user guide gives, as `mwaa_forwarded` says."""
    request = {}
    for member, value in grant.items():
        if isinstance(value, list):
            shape = kms_model["shapes"][members[member]["shape"]]
            known = kms_model["shapes"][shape["member"]["shape"]]["enum"]
            covered = [[each for each in known if fnmatch.fnmatchcase(f"kms:{each}", pattern)] for pattern in value]
            if not all(covered):
                raise ValueError(f"the MWAA user guide's grant {grant['Name']} allows {value}, not all grant "
                                 f"operations of botocore's AWS KMS model")
            request[member] = list(dict.fromkeys(each for names in covered for each in names))
        elif re.fullmatch(rf"{re.escape(endpoint)}\.[a-z]{{2}}(?:-[a-z]+)+-\d\.amazonaws\.com", value):
            request[member] = "${ServicePrincipal}"
        elif value.endswith(f"-{resource} name") and len(named) == 1:
            request[member] = value.removesuffix(f"{resource} name") + f"${{{named[0]}}}"
        else:
            raise ValueError(f"the MWAA user guide's grant {grant['Name']} has the {member} {value}, neither MWAA's "
                             f"endpoint in a Region nor a name ending with the {resource}'s")
    return request


def _aps_kms_request(kms_model: dict, action: str, parameters: dict, via: str) -> dict:
    """The parameters of the request AMP sends for `action`, under the member botocore's AWS KMS model gives each, a
    value naming AMP's endpoint in the Region written `${ServicePrincipal}`."""
    operation = kms_model["operations"].get(action.split(":", 1)[1])
    members = kms_model["shapes"].get(((operation or {}).get("input") or {}).get("shape"), {}).get("members") or {}
    by_lower = {member.lower(): member for member in members}
    request = {}
    for name, value in parameters.items():
        if name == "encryptionContext" or name.lower() not in by_lower:
            raise ValueError(f"the AMP user guide has AMP send {action} with {name}, which botocore's AWS KMS request "
                             f"has no member for or which no caller's request carries")
        request[by_lower[name.lower()]] = "${ServicePrincipal}" if value == via else value
    return request


def secret_references(documents: list[dict], source: dict) -> dict[str, dict]:
    """What a Parameter Store read of a parameter referencing a Secrets Manager secret needs of the caller on the
    secret, from the vendored pages (`source`, `load_ssm_secret_references`). The Systems Manager user guide: "When you
    reference a Secrets Manager secret, the name must begin with the following reserved path:
    /aws/reference/secretsmanager/", "You can only retrieve Secrets Manager secrets by using the GetParameter and
    GetParameters API operations", and "If you reference a Secrets Manager secret in a Parameter Store parameter, and
    you don't have permission to access that secret, then the reference fails". The Amazon ECS developer guide lists
    secretsmanager:GetSecretValue as "Required if you are referencing a Secrets Manager secret either directly or if
    your Systems Manager Parameter Store parameter is referencing a Secrets Manager secret".

    Each of those operations, by its action, gets that action, the one resource type the Service Reference gives it,
    and the path. An operation the reference does not list for Systems Manager, or an action it does not list or gives
    another number of resource types than one, fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    if "ssm" not in by_name:
        return {}
    action = source["permission"]["action"]
    listed, kinds = _action_and_types(by_name, action)
    if listed is None or len(kinds) != 1:
        raise ValueError(f"the Amazon ECS developer guide says a parameter referencing a secret needs {action}, which "
                         f"the Service Reference gives the resource types {kinds}, not one")
    found = {}
    for operation in source["operations"]["operations"]:
        if _action_and_types(by_name, f"ssm:{operation}")[0] is None:
            raise ValueError(f"the Systems Manager user guide says {operation} reads a secret a parameter references, "
                             f"which the Service Reference does not list for Systems Manager")
        found[f"ssm:{operation}"] = {"action": action, "type": kinds[0], "path": source["path"]["path"]}
    return found


# The words the Application Load Balancers guide opens the policy for load balancers in Outposts Zones with, which
# Floci's load balancers are never in.
OUTPOSTS_POLICY_RE = re.compile(r"\bOutposts Zones\b")


def _unaccented(name: str) -> str:
    return "".join(c for c in unicodedata.normalize("NFKD", name) if not unicodedata.combining(c))


def load_balancer_log_delivery(documents: list[dict], source: dict, partitions: dict) -> dict:
    """What a bucket policy grants Elastic Load Balancing for a load balancer to write its access logs to the bucket,
    from the vendored guide (`source`, `load_elbv2_access_log_delivery`): the service principal and the action of the
    policy statement it gives for load balancers in a Region ("This policy grants permissions to the log delivery
    service"), and the account a legacy policy grants instead, by Region ("here are the IDs of the Elastic Load
    Balancing accounts to specify in Principal in the legacy policy"), each Region the one `partitions` names as the
    guide does, accents aside (the guide's "South America (São Paulo)" is botocore's "South America (Sao Paulo)"). A
    page giving another number of such statements than one, an action the Service Reference does not
    list, or a Region name no partition gives, fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    regional = [each for each in source["policies"] if not OUTPOSTS_POLICY_RE.search(each["sentence"])]
    if len(regional) != 1:
        raise ValueError(f"the Application Load Balancers guide gives {len(regional)} access log policy statements for "
                         f"load balancers in a Region, not one")
    action = regional[0]["action"]
    if action.split(":", 1)[0] in by_name and _action_and_types(by_name, action)[0] is None:
        raise ValueError(f"the Application Load Balancers guide grants {action} for access logs, which the Service "
                         f"Reference does not list")
    regions = {_unaccented(region["description"]): region["id"] for partition in partitions["partitions"]
               for region in partition["regions"] if region.get("description")}
    accounts = {}
    for each in source["legacyAccounts"]["accounts"]:
        if _unaccented(each["region"]) not in regions:
            raise ValueError(f"the Application Load Balancers guide lists a legacy account for {each['region']!r}, "
                             f"which no partition names")
        accounts[regions[_unaccented(each["region"])]] = each["account"]
    return {"service": regional[0]["service"], "action": action, "legacyAccounts": dict(sorted(accounts.items()))}


TURNS_LOGGING_ON_RE = re.compile(r"(?P<action>[a-z0-9-]+:[A-Z][A-Za-z]+) to turn logging on\b")


def vector_bucket_logging_requests(documents: list[dict], source: dict) -> dict[str, dict[str, dict[str, list[dict]]]]:
    """The requests S3 Vectors makes to Amazon S3 with the caller's credentials for the operation that turns on server
    access logging, as `caller_requests` gives an operation's, from the vendored guide (`source`,
    `load_s3vectors_server_logs`): the operation the guide needs on the vector bucket "to turn logging on or off", and
    each action it needs "on the destination bucket", which "S3 Vectors uses ... to check the destination bucket
    requirements when you turn on logging". What the page needs "if you use the Amazon S3 console" is the console's.
    Each carries the endpoint of the service making it, botocore's `endpointPrefix`, as `caller_requests` gives it.
    Nothing where the reference has no document of either namespace. A page naming no such operation or no such
    actions, or an action the reference does not give, fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    needed = {each["bucket"]: each for each in source["permissions"]
              if each["sentence"].startswith(f"On the {each['bucket']} bucket, you need ")}
    turned_on = TURNS_LOGGING_ON_RE.search(needed["vector"]["sentence"]) if "vector" in needed else None
    if turned_on is None or "destination" not in needed:
        raise ValueError("the S3 User Guide does not say what turning on a vector bucket's logging needs")
    namespace, operation = turned_on.group("action").split(":", 1)
    if namespace not in by_name:
        return {}
    endpoint = _botocore_model(namespace)["metadata"]["endpointPrefix"]
    found: dict[str, list[dict]] = {}
    for action in needed["destination"]["actions"]:
        space = action.split(":", 1)[0]
        if space not in by_name:
            continue
        formats = _action_arn_formats(by_name[space])
        if action not in formats:
            raise ValueError(f"the S3 User Guide needs {action} for a vector bucket's logging, which the Service "
                             f"Reference does not give")
        found.setdefault(space, []).append({"action": action, "arnFormats": formats[action], "endpoint": endpoint})
    return {namespace: {operation: found}} if found else {}


def vector_bucket_log_delivery(documents: list[dict], source: dict) -> dict:
    """What the policy of the bucket a vector bucket's server access logs go to grants for them to be written, from the
    vendored guide (`source`, `load_s3vectors_server_logs`): the service principal and the action of the one policy
    statement it gives ("Add a bucket policy to the destination bucket that grants s3:PutObject to the logging service
    principal"). Another number of statements than one, or an action the Service Reference does not list, fails."""
    by_name = {document.get("Name"): document for document in documents}
    if len(source["policies"]) != 1:
        raise ValueError(f"the S3 User Guide gives {len(source['policies'])} policy statements for a vector bucket's "
                         f"logs, not one")
    statement = source["policies"][0]
    if statement["action"].split(":", 1)[0] in by_name and _action_and_types(by_name, statement["action"])[0] is None:
        raise ValueError(f"the S3 User Guide grants {statement['action']} for a vector bucket's logs, which the "
                         f"Service Reference does not list")
    return {"service": statement["service"], "action": statement["action"]}


def cognito_ses_senders(documents: list[dict], source: dict, partitions: dict) -> dict:
    """What the policy of the SES identity a user pool sends from must allow Amazon Cognito, by the user pool's Region,
    as the Amazon Cognito developer guide gives it (`source`, `load_cognito_ses_senders`): the member and value a user
    pool sets to send as Cognito from that identity ("Complete this step only if you ... set EmailSendingAccount to
    COGNITO_DEFAULT"), and for each Region of its Regions table, the service principal the policy must allow, the
    actions it must allow it and the Regions the identity may be in. A Region one of whose SES Regions is its own gets
    the global principal and its statement ("If your User pool Region matches at least one value in Amazon SES Region,
    configure your sending authorization policy with the global service principal"); one marked with the Region option
    the guide gives the Regional principal for gets that principal, the example Region of its statement replaced with
    the Region's ID ("Replace the example Region identifier me-central-1 with the required Region ID"), and that
    statement. A Region whose row marks one of its SES Regions with the table's footnote also takes, as `anyRegion`,
    the Region element of the ARN format the footnote gives a custom FROM address in ("Used in user pools with the
    default email configuration. ... To use a custom FROM address, configure EmailConfiguration with a SourceArn
    parameter in the format arn:${Partition}:ses:*:${Account}:identity/${IdentityName}"), and the section names the
    member and the structure it is in (`sourceArn`, `configuration`). Under `other`, the same for a user pool sending with its own SES configuration, in each Region marked
    as the guide's example of it is ("With the Amazon SES email configuration of DEVELOPER in these Regions, you must
    use a verified identity in the first listed Region and configure it to trust the Amazon Cognito service principal
    in the user pool Region. For example, in a user pool in Middle East (UAE), configure a verified identity in Europe
    (Frankfurt) to trust cognito-idp.me-central-1.amazonaws.com."): the Regional principal and its statement, the
    identity in the SES Region at the place the example's is. Each action is spelled as the reference lists it; none
    when the reference gives no document of SES. A Region the guide names that partitions.json does not, a row the
    guide gives no principal for, or an example that is not the Regional principal of its user pool's Region fails
    the generation."""
    by_name = {document.get("Name"): document for document in documents}
    page = source["_source"]["page"]
    codes = {_unaccented(region["description"]): region["id"] for partition in partitions["partitions"]
             for region in partition["regions"] if region.get("description")}

    def code(name: str) -> str:
        if _unaccented(name) not in codes:
            raise ValueError(f"{page} names the Region {name!r}, which partitions.json does not")
        return codes[_unaccented(name)]

    def principal(statement: dict, which: str) -> str:
        if len(statement["principals"]) != 1:
            raise ValueError(f"{page} gives the {which} statement {len(statement['principals'])} principals, not one")
        return statement["principals"][0]

    global_principal = principal(source["global"]["statement"], "global")
    global_actions = _granted_actions(by_name, source["global"]["statement"]["actions"], page)
    regional = source["regional"]
    template = principal(regional["statement"], "Regional")
    regional_actions = _granted_actions(by_name, regional["statement"]["actions"], page)
    if global_actions is None or regional_actions is None:
        return {}
    if template.count(regional["example"]) != 1:
        raise ValueError(f"{page} gives the Regional principal {template}, which does not name its example Region "
                         f"{regional['example']} once")
    note = source["footnote"]
    any_region = note["format"].split(":")[3] if note["format"].count(":") >= 5 else ""
    if not any_region:
        raise ValueError(f"{page}'s footnote gives the format {note['format']}, which is no ARN")
    rows = {code(row["region"]): row for row in source["regions"]}
    regions = {}
    for region, row in rows.items():
        ses = [code(each) for each in row["ses"]]
        if region in ses:
            regions[region] = {"principal": global_principal, "actions": global_actions, "ses": ses}
        elif row["option"] == regional["option"]:
            regions[region] = {"principal": template.replace(regional["example"], region),
                               "actions": regional_actions, "ses": ses}
        else:
            raise ValueError(f"{page} gives the user pool Region {row['region']} no service principal: its SES Regions "
                             f"leave it out and it is not marked {regional['option']}")
        if row["marked"]:
            regions[region]["anyRegion"] = any_region
    example = source["other"]["example"]
    pool = code(example["pool"])
    if pool not in rows or example["ses"] not in rows[pool]["ses"]:
        raise ValueError(f"{page}'s example of a user pool in {example['pool']} using an identity in {example['ses']} "
                         f"is not a row of its Regions table")
    if example["principal"] != template.replace(regional["example"], pool):
        raise ValueError(f"{page}'s example of a user pool in {example['pool']} trusts {example['principal']}, not "
                         f"the Regional principal of its Region")
    place = rows[pool]["ses"].index(example["ses"])
    marked = {region: row for region, row in rows.items() if row["option"] == rows[pool]["option"]}
    short = [row["region"] for row in marked.values() if len(row["ses"]) <= place]
    if short:
        raise ValueError(f"{page} lists fewer SES Regions for {short} than its example of a user pool in "
                         f"{example['pool']} picks from")
    other = {region: {"principal": template.replace(regional["example"], region), "actions": regional_actions,
                      "ses": [code(row["ses"][place])]} for region, row in marked.items()}
    return {"member": source["when"]["member"], "value": source["when"]["value"],
            "configuration": note["configuration"], "sourceArn": note["member"],
            "regions": dict(sorted(regions.items())),
            "other": {"value": source["other"]["value"], "regions": dict(sorted(other.items()))}}


# The sentence of a target's page saying what the delivery role needs on the target, as against what it also needs on a
# key encrypting it ("If the queue is encrypted with a customer managed key, the role also needs ...").
TARGET_GRANT_RE = re.compile(r"^The role needs ")
# The subscribers page's sentence on the dead-letter queue: "sqs:SendMessage on the dead-letter queue in
# OnFailureConfiguration.Arn."
DEAD_LETTER_GRANT_RE = re.compile(r"^(?P<action>[a-z0-9-]+:[A-Za-z0-9]+) on the dead-letter queue in "
                                  r"OnFailureConfiguration\.Arn\.$")


def _call_action(by_name: dict[str, dict], renamed: dict[str, dict[str, str]], operation: str) -> str | None:
    """The action the Service Reference authorizes `operation`, as `<namespace>:<Operation>`, with: the one
    `renamed` gives it, else its own name where that is an action; none where the reference does not list it."""
    namespace, short = operation.split(":", 1)
    listed = any(each.get("Name") == short for each in by_name.get(namespace, {}).get("Operations") or [])
    if not listed:
        return None
    action = renamed.get(namespace, {}).get(short)
    if action is not None:
        return action
    return operation if _action_and_types(by_name, operation)[0] is not None else None


def _arn_service(by_name: dict[str, dict], action: str) -> str:
    """The service an ARN of each resource type the Service Reference gives `action` names, which must be one."""
    namespace = action.split(":", 1)[0]
    kinds = set(_action_and_types(by_name, action)[1])
    services = {arn.split(":")[2] for resource in by_name[namespace].get("Resources") or []
                if resource.get("Name") in kinds for arn in resource.get("ARNFormats") or []}
    if len(services) != 1:
        raise ValueError(f"the Service Reference gives {action} resources of the services {sorted(services)}, not one")
    return services.pop()


def subscriber_delivery(documents: list[dict], source: dict, renamed: dict[str, dict[str, str]]) -> dict:
    """What an EventBridge V2 subscriber's delivery role is checked for, from the vendored user guide (`source`,
    `load_eventbridgev2_target_permissions`): the call a delivery makes to each kind of target its page names one for
    ("EventBridge calls SendMessageBatch", "One Invoke carries the whole batch"), checked as that request made
    directly, the action it needs on the dead-letter queue ("sqs:SendMessage on the dead-letter queue in
    OnFailureConfiguration.Arn"), and the one it needs on a destination bus for an event carrying a PutEvents
    envelope and for one published raw ("The role needs events:PutEvents on the destination bus for events that carry
    a PutEvents envelope, and events:PutRawEvents for events published with PutRawEvents.").

    A target's call is keyed by the service its ARN names, the one an ARN of the resource the Service Reference gives
    the action names. The call must be authorized by exactly one of the actions the page says the role needs on the
    target ("The role needs sqs:SendMessage on the queue"), as `renamed` and the reference give it, so the call and
    the grant the guide asks for are the same. A page naming no call, or several, gives no target; a call no action
    of the page's authorizes, a service two pages give, or a subscribers page giving another number of dead-letter
    actions than one fail rather than dropping a check. A namespace the reference documents do not hold is left out."""
    by_name = {document.get("Name"): document for document in documents}
    targets: dict[str, str] = {}
    for page in source["targets"]:
        if len(page["calls"]) != 1:
            continue
        operation = page["calls"][0]["operation"]
        needed = [action for grant in page["grants"] if TARGET_GRANT_RE.match(grant["sentence"])
                  for action in grant["actions"]]
        if not any(action.split(":", 1)[0] in by_name for action in needed):
            continue
        matched = [action for action in needed
                   if _call_action(by_name, renamed, f"{action.split(':', 1)[0]}:{operation}") == action]
        if len(matched) != 1:
            raise ValueError(f"{page['page']} says EventBridge calls {operation} and the role needs {needed}, "
                             f"{len(matched)} of which authorize it, not one")
        service = _arn_service(by_name, matched[0])
        if service in targets:
            raise ValueError(f"two of the EventBridge user guide's target pages give a call for {service} targets")
        targets[service] = f"{matched[0].split(':', 1)[0]}:{operation}"
    dead = sorted({match.group("action") for each in source["deadLetter"]
                   if (match := DEAD_LETTER_GRANT_RE.match(each["sentence"]))})
    if len(dead) != 1:
        raise ValueError(f"the EventBridge user guide gives the dead-letter queue the actions {dead}, not one")
    if dead[0].split(":", 1)[0] in by_name and _action_and_types(by_name, dead[0])[0] is None:
        raise ValueError(f"the EventBridge user guide says the dead-letter queue needs {dead[0]}, which the Service "
                         f"Reference does not list")
    by_event = [page for page in source["targets"] if page.get("byEvent")]
    if len(by_event) != 1:
        raise ValueError(f"{len(by_event)} of the EventBridge user guide's target pages say which action a bus "
                         f"needs by how each event was sent, not one")
    carrying = [each["action"] for each in by_event[0]["byEvent"] if "carries" in each]
    publishing = [each["action"] for each in by_event[0]["byEvent"] if "publishedWith" in each]
    if len(carrying) != 1 or len(publishing) != 1 or any(
            action.split(":", 1)[0] in by_name and _action_and_types(by_name, action)[0] is None
            for action in carrying + publishing):
        raise ValueError(f"{by_event[0]['page']} gives a bus {by_event[0]['byEvent']}, not one action the reference "
                         f"lists for events carrying an envelope and one for events published raw")
    return {"targets": dict(sorted(targets.items())), "deadLetter": dead[0],
            "bus": {"envelope": carrying[0], "published": publishing[0]}}


def delivery_role_session(source: dict) -> dict:
    """What the session an EventBridge subscriber's delivery role is assumed in is named, from the vendored Amazon MWAA
    Serverless User Guide (`source`, `load_mwaa_serverless_guide`): "userIdentity.arn is the delivery role, with a
    session name that starts with AssumedByEventBridge, for example
    arn:aws:sts::111122223333:assumed-role/my-workflow-events-role/AssumedByEventBridge.a1b2c3d4", the literal part of
    the example's session name (`prefix`), which the name of every such session starts with. A guide giving none
    fails rather than naming sessions otherwise."""
    prefix = (source.get("deliveryRoleSession") or {}).get("prefix")
    if not isinstance(prefix, str) or not prefix:
        raise ValueError("the Amazon MWAA Serverless User Guide gives no delivery role session name")
    return {"prefix": prefix}


def schema_registry_reads(documents: list[dict], source: dict) -> dict[str, list[dict]]:
    """What the identity publishing an Avro or Protobuf event needs for EventBridge to read its schema, by the kind of
    registry, from the policies of the vendored user guide (`source`, `load_eventbridgev2_target_permissions`): each
    action, the resource types of the Service Reference its statement's resources are of, and the condition keys the
    request carries, those its statement requires (`aws:ViaAWSService` true). An action the reference does not list, a
    resource of none of its types, or a condition other than one value under `Bool` fails rather than dropping a check;
    a registry of a namespace the reference documents do not hold gives none."""
    by_name = {document.get("Name"): document for document in documents}
    found: dict[str, list[dict]] = {}
    for registry in source.get("schemaRegistries") or []:
        granted = [(action, statement) for statement in registry["statements"] for action in statement["actions"]]
        if not {action.split(":", 1)[0] for action, _ in granted} <= set(by_name):
            continue
        reads = []
        for action, statement in granted:
            listed, kinds = _action_and_types(by_name, action)
            formats = {resource["Name"]: resource.get("ARNFormats") or []
                       for resource in by_name[action.split(":", 1)[0]].get("Resources") or []}
            types = [next((kind for kind in kinds if any(_fits(arn, each) for each in formats.get(kind, []))), None)
                     for arn in statement["resources"]]
            keys = statement["conditions"].get("Bool") or {}
            if (listed is None or not types or None in types or set(statement["conditions"]) - {"Bool"}
                    or not all(isinstance(value, str) for value in keys.values())):
                raise ValueError(f"{registry['page']} gives {action} on {statement['resources']} under "
                                 f"{statement['conditions']} for a {registry['registry']} registry, not an action of the "
                                 f"reference on resources it lists for it")
            reads.append({"action": action, "types": types, **({"keys": dict(sorted(keys.items()))} if keys else {})})
        found[registry["registry"]] = reads
    return dict(sorted(found.items()))


def rule_targets(documents: list[dict], source: dict, dead_letters: dict,
                 renamed: dict[str, dict[str, str]] | None = None) -> dict:
    """What an EventBridge rule needs to reach its targets, from the vendored user guide (`source`,
    `load_eventbridge_rule_target_permissions`): the actions the resource-based policy of each kind of target a rule
    reaches through one grants EventBridge, by the service its ARN names, and the service principal those policies
    grant. Any other target the rule reaches as the role in its RoleArn ("Specify an IAM execution role ... by setting
    the RoleARN parameter in PutTargets"), which must trust that principal, and a delivery to it whose role cannot be
    assumed is dead-lettered with the code `role_not_assumed` reads from `dead_letters`. What that role needs on the
    target is what the guide's roles page gives it (`rule_target_role_actions`).

    The principal is the one every section's statements grant: the page is on EventBridge's resource-based policies,
    so one the sections do not share is not EventBridge's. A section's service is the one an ARN of the resource the
    Service Reference gives each of its actions names, which must be one. A page giving no sentence on the role, its
    sections no common principal or several, a section actions of two services, or two sections one service fail
    rather than dropping a check. An action of a namespace the reference documents do not hold is left out, and a
    section left with none gives no target."""
    if not source["roles"]:
        raise ValueError("the EventBridge user guide no longer says a rule target's role is its RoleARN")
    by_name = {document.get("Name"): document for document in documents}
    shared = None
    targets: dict[str, list[str]] = {}
    for section in source["resourcePolicies"]:
        principals = {principal for statement in section["statements"] for principal in statement["principals"]}
        shared = principals if shared is None else shared & principals
        actions = sorted({action for statement in section["statements"] for action in statement["actions"]
                          if action.split(":", 1)[0] in by_name})
        for action in actions:
            if _action_and_types(by_name, action)[0] is None:
                raise ValueError(f"the EventBridge user guide's {section['title']} grant {action}, which the Service "
                                 f"Reference does not list")
        services = {_arn_service(by_name, action) for action in actions}
        if len(services) > 1:
            raise ValueError(f"the EventBridge user guide's {section['title']} grant actions on resources of the "
                             f"services {sorted(services)}, not one")
        if not services:
            continue
        service = services.pop()
        if service in targets:
            raise ValueError(f"two of the EventBridge user guide's resource-based policy sections give {service} "
                             f"targets")
        targets[service] = actions
    if shared is None or len(shared) != 1:
        raise ValueError(f"the EventBridge user guide's resource-based policies share the service principals "
                         f"{sorted(shared or [])}, not one")
    principal = shared.pop()
    return {"principal": principal, "resourcePolicies": dict(sorted(targets.items())),
            "roleNotAssumed": role_not_assumed(dead_letters, principal),
            "roleActions": rule_target_role_actions(by_name, source, renamed or {})}


def rule_target_role_actions(by_name: dict[str, dict], source: dict,
                             renamed: dict[str, dict[str, str]]) -> list[dict]:
    """What the role of a rule's target needs, from the vendored roles page of the EventBridge user guide (`source`'s
    `roleStatements` and `targetTypes`): each action a statement gives the role ("Action: kinesis:PutRecord",
    "Resource: *"), with the resource types of the Service Reference its statement's resources may name (`on`), a
    resource of `*` naming each, and the condition keys of the reference's ARN type its statement gives an ARN of one
    of the namespace's resource types (`via`): ecs:RunTask on a task definition, reached through the cluster its
    ecs:cluster key holds. The action a row of the page's table of target types names ("must have an IAM role that
    grants events:PutEvents on the target event bus") is on each of its types. Where the reference authorizes an
    operation of the action's name with it, that operation is its request (`call`), made to a target it is reached
    through. An action the reference does not list fails the generation; a wildcard action, one of a namespace the
    reference documents do not hold, or one naming no resource type of its own and no key, gives nothing."""
    if not source.get("roleStatements"):
        raise ValueError("the EventBridge user guide's roles page gives a rule target's role no statement: re-run "
                         "tools/aws/fetch_eventbridge_rule_target_permissions.py")
    given = [(action, statement["resources"], statement["conditions"]) for statement in source["roleStatements"]
             for action in statement["actions"]]
    given += [(action, ["*"], {}) for row in source.get("targetTypes") or [] for action in row["actions"]]
    found: dict[str, dict] = {}
    for action, resources, conditions in given:
        namespace = action.split(":", 1)[0]
        if re.search(r"[*?]", action) or namespace not in by_name:
            continue
        listed, kinds = _action_and_types(by_name, action)
        if listed is None:
            raise ValueError(f"the EventBridge user guide gives a rule target's role {action}, which the Service "
                             f"Reference does not list")
        formats = {each.get("Name"): each.get("ARNFormats") or [] for each in by_name[namespace].get("Resources") or []}
        on = {kind: formats[kind] for kind in kinds if kind in formats
              and any(_may_fit(resource, arn_format) for resource in resources for arn_format in formats[kind])}
        arn_keys = {key.get("Name") for key in by_name[namespace].get("ConditionKeys") or []
                    if "ARN" in (key.get("Types") or [])}
        via = {}
        for values in conditions.values():
            for key, value in (values.items() if isinstance(values, dict) else []):
                if key not in arn_keys or key not in (listed.get("ActionConditionKeys") or []):
                    continue
                fitting = [kind for kind, arn_formats in formats.items()
                           for arn in ([value] if isinstance(value, str) else value)
                           if any(_may_fit(arn, arn_format) for arn_format in arn_formats)]
                if len(set(fitting)) != 1:
                    raise ValueError(f"the EventBridge user guide gives {action}'s key {key} {value}, an ARN of the "
                                     f"resource types {sorted(set(fitting))}, not one")
                via[key] = {"type": fitting[0], "arnFormats": formats[fitting[0]]}
        if not on and not via:
            continue
        entry = found.setdefault(action, {"action": action, "on": {}, "via": {}})
        entry["on"].update(on)
        entry["via"].update(via)
        if _call_action(by_name, renamed, action) == action:
            entry["call"] = action
    return [{key: value for key, value in entry.items() if value != {}} for _, entry in sorted(found.items())]


def role_not_assumed(dead_letters: dict, principal: str) -> str:
    """The dead-letter code of a delivery to a target whose role EventBridge cannot assume, from the vendored guide's
    codes and AWS's evaluation suite (`dead_letters`, `load_eventbridge_dead_letter_codes`): the one code every check
    giving a target a role whose trust policy names other service principals than `principal` compares the code of a
    dead-lettered message with. A check whose roles' trust was not read says nothing of it. No such check, or checks
    sharing no code or several, fail rather than choosing one."""
    untrusting = [observation for observation in dead_letters["observations"]
                  if any(trusts is not None and principal not in trusts for trusts in observation["targetRoles"])]
    shared = set.intersection(*(set(observation["codes"]) for observation in untrusting)) if untrusting else set()
    if len(shared) != 1:
        raise ValueError(f"the checks of AWS's evaluation suite giving a target a role {principal} cannot assume "
                         f"({len(untrusting)}) share the dead-letter codes {sorted(shared)}, not one")
    code = shared.pop()
    if code not in dead_letters["codes"]:
        raise ValueError(f"the dead-letter code {code} is not one the EventBridge user guide lists")
    return code


def _boolean_member_operations(model: dict, member: str) -> list[str]:
    """The operations of botocore's `model` whose request has `member`, sorted, each giving it as a boolean."""
    shapes = model["shapes"]
    found = []
    for name, operation in model["operations"].items():
        members = shapes[operation["input"]["shape"]]["members"] if "input" in operation else {}
        if member not in members:
            continue
        if shapes[members[member]["shape"]].get("type") != "boolean":
            raise ValueError(f"botocore gives {name} the member {member} as no boolean")
        found.append(name)
    return sorted(found)


def _ssm_context(by_name: dict[str, dict], context: dict, action: str, reads: list[str],
                 requests: dict[str, dict[str, dict[str, str | None]]] | None) -> dict:
    """The encryption context Parameter Store sends with `action`, under the key the guide gives, holding the ARN of
    the resource each of `reads` acts on, which must be the one the guide names. An action whose request has no member
    for one fails: the caller's policies would be read without the context the request Parameter Store makes sends."""
    member = "".join(word.capitalize() for word in context["named"].split())
    namespace, short = action.split(":", 1)
    members = (requests or {}).get(namespace) if requests is not None else request_members(namespace)
    if member not in (members or {}).get(short, {}):
        raise ValueError(f"the AWS KMS developer guide says Parameter Store sends an {context['named']} with "
                         f"{action}, whose request in botocore has no member {member}")
    for name in reads:
        listed, kinds = _action_and_types(by_name, f"ssm:{name}")
        if listed is None or kinds != [context["arn"]]:
            raise ValueError(f"the AWS KMS developer guide says Parameter Store's encryption context holds the ARN of "
                             f"the {context['arn']}, but the Service Reference gives ssm:{name} the resource types "
                             f"{kinds}")
    return {"member": member, "key": context["key"], "arn": "resource"}


def execution_role(documents: list[dict], source: dict,
                   requests: dict[str, dict[str, dict[str, str | None]]] | None = None
                   ) -> dict[str, dict[str, list[dict]]]:
    """The actions an execution's role needs on the customer managed key its state machine, or an activity it runs, is
    encrypted with, by the kind of workflow or task the developer guide names (`source`,
    `load_stepfunctions_kms_permissions`): "kms:Decrypt and kms:GenerateDataKey" for Standard, in the order its
    sentence gives them. Each carries the resource type and `context` `stepfunctions_forwarded` gives an action, and no
    `ViaService` key: the role calls AWS KMS itself, and "the kms:ViaService condition is only applicable when AWS KMS
    permissions are required by the API caller".

    A kind given twice, an action the reference gives another type, a resource no context key is for, or an action
    taking the context whose request in botocore has no member for it, fails rather than dropping a check."""
    by_name = {document.get("Name"): document for document in documents}
    if "states" not in by_name:
        return {}
    found: dict[str, list[dict]] = {}
    for needed in source["executionRole"]:
        key = _stepfunctions_context_key(source, needed["resource"])
        for kind in needed["kinds"]:
            if kind in found:
                raise ValueError(f"the Step Functions guide says twice what the execution role of {kind} needs")
            found[kind] = [{"action": action, "type": _stepfunctions_key_action(by_name, kind, action)[1],
                            **_stepfunctions_context(by_name, source, key, action, requests)}
                           for action in needed["actions"]]
    return {"states": dict(sorted(found.items()))} if found else {}


def _stepfunctions_context_key(source: dict, resource: str) -> str:
    """The key the guide gives the encryption context of a `resource`, a State Machine's or an Activity's."""
    words = resource.split()
    named = words[0].lower() + "".join(words[1:]) + "Arn"
    keys = [key for key in source["context"]["keys"].values() if key.rsplit(":", 1)[1] == named]
    if len(keys) != 1:
        raise ValueError(f"the Step Functions guide gives the encryption context of a {resource} {len(keys)} keys, "
                         f"not one")
    return keys[0]


def _stepfunctions_key_action(by_name: dict[str, dict], name: str, action: str) -> tuple[dict, str]:
    """The Service Reference's entry for an action the guide says `name` needs, and the one type it acts on, a key."""
    listed, kinds = _action_and_types(by_name, action)
    if listed is None or kinds != ["key"]:
        raise ValueError(f"the Step Functions guide says {name} needs {action}, an action the Service Reference does "
                         f"not give a key alone")
    return listed, kinds[0]


def _stepfunctions_context(by_name: dict[str, dict], source: dict, key: str, action: str,
                           requests: dict[str, dict[str, dict[str, str | None]]] | None) -> dict:
    """The encryption context sent with `action`, under `key`. Step Functions "provides an encryption context in AWS
    KMS cryptographic operations", the actions the Service Reference gives a condition key on that context
    (`kms:EncryptionContext:${EncryptionContextKey}` for an `EncryptionContext`, the member the guide's words name
    joined in camel case): nothing for another, such as DescribeKey. One taking it whose request in botocore
    (`requests` by namespace, `request_members` unless given) has no such member fails: the caller's policies would be
    read without the context the request Step Functions makes sends."""
    member = "".join(word.capitalize() for word in source["context"]["named"].split())
    namespace, short = action.split(":", 1)
    listed, _ = _action_and_types(by_name, action)
    if not any(each.startswith(f"{namespace}:{member}:") for each in (listed or {}).get("ActionConditionKeys") or []):
        return {}
    members = (requests or {}).get(namespace) if requests is not None else request_members(namespace)
    if member not in (members or {}).get(short, {}):
        raise ValueError(f"the Step Functions guide says it sends an {source['context']['named']} with {action}, "
                         f"whose request in botocore has no member {member}")
    return {"context": {"member": member, "key": key, "arn": source["context"]["arn"]}}


def stepfunctions_tasks(documents: list[dict], source: dict) -> dict:
    """What a Step Functions task needs, from the developer guide (`source`, `load_stepfunctions_task_permissions`):
    the operations each resource a state calls a service's API by calls (`_stepfunctions_calls`), those a thing's ARN
    named directly as a state's Resource calls (`_stepfunctions_direct`), what an HTTP Task is checked for
    (`_stepfunctions_http`), the condition keys Step Functions gives the request assuming a task's role
    (`_stepfunctions_assumed_role`), what a .sync task's polling, events and cancelling need
    (`_stepfunctions_sync`), and what a Distributed Map state needs (`_stepfunctions_distributed_map`). Nothing without
    the reference's `states`; anything the guide gives that the reference does not bear out fails rather than dropping
    a check."""
    by_name = {document.get("Name"): document for document in documents}
    if "states" not in by_name:
        return {}
    calls = _stepfunctions_calls(by_name, source["integrations"], source["resources"])
    return {"calls": calls,
            "direct": _stepfunctions_direct(calls, source["directResources"]),
            "http": _stepfunctions_http(by_name, source["httpTask"]),
            "assumedRole": _stepfunctions_assumed_role(by_name, source["assumedRoles"]),
            "sync": _stepfunctions_sync(by_name, source["syncTasks"], calls),
            "distributedMap": _stepfunctions_distributed_map(by_name, source["distributedMap"])}


def _reference_action(by_name: dict[str, dict], action: str) -> str | None:
    """`action` as the reference spells it, none where the reference does not list it: IAM reads an action's prefix
    and name ignoring case ("The prefix and the action name are case insensitive"), so a guide's
    `athena:startQueryExecution` is the reference's `athena:StartQueryExecution`."""
    namespace, _, short = action.partition(":")
    names = [each.get("Name") for each in (by_name.get(namespace.lower()) or {}).get("Actions") or []
             if str(each.get("Name")).lower() == short.lower()]
    return f"{namespace.lower()}:{names[0]}" if len(names) == 1 else None


def _stepfunctions_sync(by_name: dict[str, dict], source: dict, calls: dict[str, list[str]]) -> dict[str, dict]:
    """What a .sync task of each API needs besides its own call, keyed by that call's action
    (`ecs:RunTask`): the additional actions of the policy the API's integration page gives for Run a Job ("Tasks that
    use the Run a Job (.sync) pattern require additional permissions for monitoring and receiving a response"), those
    of the API's own namespace the guide's sentences say polling and cancelling need by their verbs ("Polling requires
    permission for `Describe` or `Get` API actions", "Cancelling a task requires permission to `Cancel`, `Stop`,
    `Terminate`, or `Delete` API actions"), a verb being a word of the action's name, and the actions events need
    ("so the role requires permissions for `events:PutTargets`, `events:PutRule`, and `events:DescribeRule`").

    A policy is the API's its heading names, or, under no such heading, the one API the page's task state resources
    name with `.sync`; a page giving a policy per pattern gives Run a Job's under a tab naming it, and one giving none
    gives one policy for every pattern. The additional actions are those it grants that the API's other patterns'
    policies do not, nor the API's own call: the action named as the API, or the operations the guide's table of the
    integration gives it (`addStep`, `AddJobFlowSteps`). An API whose policy needs nothing more is left out; an action
    the reference does not list fails. A page giving no policy has to say where its permissions are, as EMR on EKS's
    does, and gives nothing."""
    polling, cancelling = set(source["polling"]["named"]), set(source["cancelling"]["named"])
    events = [_reference_action(by_name, action) for action in source["events"]["named"]]
    if None in events:
        raise ValueError(f"the Step Functions guide says events need {source['events']['named']}, which the reference "
                         f"does not all list")
    found: dict[str, dict] = {}
    for page in source["integrations"]:
        namespace = page["service"]
        if not page["policies"]:
            if not page.get("permissionsAt"):
                raise ValueError(f"{page['page']} gives its .sync APIs {page['sync']} no policy, and does not say "
                                 f"where their permissions are")
            continue
        tabbed = any("pattern" in policy for policy in page["policies"])
        by_api: dict[str, dict[str, list[dict]]] = {}
        for policy in page["policies"]:
            apis = [policy["api"]] if "api" in policy else page["sync"]
            pattern = policy.get("pattern", None if tabbed else "sync")
            if len(apis) == 1 and pattern is not None:
                by_api.setdefault(apis[0], {"sync": [], "other": []})[pattern].append(policy)
        for api, patterns in sorted(by_api.items()):
            granted = {pattern: [action for policy in policies for statement in policy["statements"]
                                 for action in statement["actions"]] for pattern, policies in patterns.items()}
            own = sorted({action.lower() for action in granted["sync"] + granted["other"]
                          if action.lower() == f"{namespace}:{api}".lower()}) \
                or [operation.lower() for operation in calls.get(f"{namespace}:{api}", [])]
            if len(own) != 1:
                if not own and not granted["sync"]:
                    continue
                if len(own) > 1 and not set(map(str.lower, granted["sync"])) - set(own):
                    continue
                raise ValueError(f"{page['page']} gives {api} policies whose own call is {own or 'none'}, not one "
                                 f"action")
            other = {action.lower() for action in granted["other"]}
            additional = sorted({action.lower() for action in granted["sync"]} - other - set(own))
            needs: dict[str, list[str]] = {"poll": [], "cancel": [], "events": []}
            for action in additional:
                listed = _reference_action(by_name, action)
                own_namespace = action.split(":", 1)[0] == namespace
                if listed is None and (own_namespace or action.split(":", 1)[0] == events[0].split(":", 1)[0]):
                    raise ValueError(f"{page['page']} grants {api} {action}, which the reference does not list")
                words = set(re.findall(r"[A-Z][a-z]+", listed.split(":", 1)[1])) if listed else set()
                kinds = ([kind for kind, verbs in (("poll", polling), ("cancel", cancelling)) if words & verbs]
                         if own_namespace else []) + (["events"] if listed in events else [])
                if len(kinds) > 1:
                    raise ValueError(f"{page['page']} grants {api} {action}, which the guide's verbs make both "
                                     f"{kinds}")
                if kinds:
                    needs[kinds[0]].append(listed)
            if any(needs.values()):
                key = _reference_action(by_name, own[0])
                if key is None or key in found:
                    raise ValueError(f"{page['page']} gives {api} the own call {own[0]}, which the reference does "
                                     f"not list or another API has")
                found[key] = {kind: sorted(set(actions)) for kind, actions in needs.items()}
    return dict(sorted(found.items()))


# The purpose of the guide's policy "for running a Distributed Map state", which Floci reads a Map Run's checks from.
DISTRIBUTED_MAP_RUN = "running"


def _stepfunctions_distributed_map(by_name: dict[str, dict], policies: list[dict]) -> dict[str, list[dict]]:
    """What a Distributed Map state needs, by what the guide's heading of each policy says it is for ("Example of IAM
    policy for running a Distributed Map state", running; redriving; "writing data to an Amazon S3 bucket", writing,
    with the key's policy below it): each action the policy grants with the resource type of the reference, among
    those it gives the action, that every resource it is granted on fits (`arn:aws:states:...:stateMachine:...`,
    statemachine). An action or a resource the reference does not bear out fails."""
    found: dict[str, list[dict]] = {}
    for policy in policies:
        purpose = re.match(r"^Example of IAM policy for (?P<purpose>[a-z]+) ", policy["section"])
        if purpose is None:
            raise ValueError(f"the Step Functions guide gives a Distributed Map policy under '{policy['section']}', "
                             f"which says no purpose")
        for statement in policy["statements"]:
            for action in statement["actions"]:
                listed = _reference_action(by_name, action)
                types = _action_and_types(by_name, listed)[1] if listed else []
                namespace = (listed or "").split(":", 1)[0]
                # The types each resource fits: one fitting none leaves none for the statement.
                fits = [{each.get("Name") for each in (by_name.get(namespace) or {}).get("Resources") or []
                         if each.get("Name") in types
                         and any(_fits(resource, arn_format) for arn_format in each.get("ARNFormats") or [])}
                        for resource in statement.get("resources") or []]
                fitting = set.intersection(*fits) if fits else set()
                if listed is None or len(fitting) != 1:
                    raise ValueError(f"the Step Functions guide grants a Distributed Map {action} on "
                                     f"{statement.get('resources')}, which fits {sorted(fitting) or 'none'} of the "
                                     f"reference's types for it, not one")
                found.setdefault(purpose.group("purpose"), []).append({"action": listed, "type": fitting.pop()})
    if not found.get(DISTRIBUTED_MAP_RUN):
        raise ValueError(f"the Step Functions guide gives no policy for {DISTRIBUTED_MAP_RUN} a Distributed Map state, "
                         f"which Floci checks a Map Run's start of its children against")
    return dict(sorted(found.items()))


def _stepfunctions_calls(by_name: dict[str, dict], integrations: list[dict],
                         resources: list[dict]) -> dict[str, list[str]]:
    """The operations each API of an optimized integration calls, keyed `<service>:<api>` as its task state resource
    names it (`elasticmapreduce:addStep`), each as `<namespace>:<Operation>`: the one its row of the guide's table links
    ("addStep | AddJobFlowSteps"), after any its differences say the integration calls first ("At runtime the
    InstanceFleetId is determined automatically by the service integration by calling ListInstanceFleets and parsing
    the result."). A `.sync` row is its API's, and has to name the operations the API's row does. The service the
    page's task state resources name has to be a namespace of the reference listing each operation as its action.

    Every other resource the guide names (`resources`: `sqs:sendMessage`, an ItemReader's `s3:listObjectsV2`) calls
    the operation of its service the reference names as its API, the guide's API being the service's own in camelCase
    ("Even if the native service API is in camelCase, for example the API action `startSyncExecution`") and IAM reading
    an action's name ignoring case (`_reference_action`); a resource of no namespace of the reference, or whose API
    names no operation of it (`apigateway:invoke`, `eks:runJob`), calls none the table gives."""
    found: dict[str, list[str]] = {}
    for page in integrations:
        service = page["service"]
        actions = {action.get("Name") for action in (by_name.get(service) or {}).get("Actions") or []}
        for row in page["apis"]:
            operations = ([row["calledFirst"]["operation"]] if "calledFirst" in row else []) + row["operations"]
            unlisted = [operation for operation in operations if operation not in actions]
            if unlisted:
                raise ValueError(f"{page['page']} says {row['api']} calls {unlisted}, which the reference does not "
                                 f"list as actions of {service}")
            api = f"{service}:{row['api'].removesuffix('.sync')}"
            calls = [f"{service}:{operation}" for operation in operations]
            if found.setdefault(api, calls) != calls:
                raise ValueError(f"{page['page']} says {row['api']} calls {calls}, other operations than {api}'s "
                                 f"{found[api]}")
    for resource in resources:
        if resource["resource"] in found:
            continue
        service = resource["service"]
        named = [operation.get("Name") for operation in (by_name.get(service) or {}).get("Operations") or []
                 if str(operation.get("Name")).lower() == resource["api"].lower()]
        if len(named) > 1:
            raise ValueError(f"the reference gives {service} the operations {named}, each named as the guide's "
                             f"{resource['resource']}")
        if named:
            found[resource["resource"]] = [f"{service}:{named[0]}"]
    return dict(sorted(found.items()))


def _stepfunctions_direct(calls: dict[str, list[str]], direct: list[dict]) -> dict[str, list[str]]:
    """The operations a state calls by the ARN of a thing named directly as its Resource, keyed `<service>:<type>` by
    the service of the resource the guide pairs it with and the thing's type (`lambda:function`): that resource's
    (`lambda:invoke`), as the guide says ("Alternatively, you can invoke a Lambda function by specifying a function ARN
    directly in the "Resource" field."). A resource calling nothing the table gives fails."""
    found: dict[str, list[str]] = {}
    for each in direct:
        if not calls.get(each["resource"]):
            raise ValueError(f"{each['page']} says '{each['sentence']}', but {each['resource']} calls nothing the "
                             f"table gives")
        key = f"{each['resource'].split(':', 1)[0]}:{each['type']}"
        if found.setdefault(key, calls[each["resource"]]) != calls[each["resource"]]:
            raise ValueError(f"the guide gives {key} the calls of two resources")
    return dict(sorted(found.items()))


def _stepfunctions_http(by_name: dict[str, dict], task: dict) -> dict:
    """What an HTTP Task is checked for: each permission the guide says it needs ("Your state machine execution role
    must have the following permissions for an HTTP Task to call an HTTPS API:"), in its order, on the one resource type
    of the reference the resource its policy grants it on fits (`arn:aws:events:...:connection/...`, `connection`);
    for an action the reference gives no type, the one the guide says it may be scoped to ("You can scope
    `states:InvokeHTTPEndpoint` permissions to a specific state machine by specifying a state machine ARN in the
    policy statement's `Resource` field"). Each condition key of that statement is given the field of the task whose
    example values the condition matches (`states:HTTPMethod`, `StringEquals` "GET", the `Method` field's "GET"); a key
    the reference does not list for the namespace, or a condition no field or several match, fails."""
    checks = []
    for action in task["permissions"]:
        granting = [statement for statement in task["policy"] if action in statement["actions"]]
        if len(granting) != 1 or len(granting[0].get("resources") or []) != 1:
            raise ValueError(f"the Step Functions guide's HTTP Task policy grants {action} in {len(granting)} "
                             f"statements, not on one resource in one")
        namespace = action.split(":", 1)[0]
        listed, types = _action_and_types(by_name, action)
        if listed is None:
            raise ValueError(f"the Step Functions guide says an HTTP Task needs {action}, which the reference does not "
                             f"list")
        resource_types = (by_name.get(namespace) or {}).get("Resources") or []
        if not types:
            scoped = [scope for scope in task["scopes"] if scope["action"] == action]
            named = _named_type(scoped[0]["resource"], {each.get("Name") for each in resource_types}) \
                if len(scoped) == 1 else None
            if named is None:
                raise ValueError(f"the reference gives {action} no resource type, and the Step Functions guide does "
                                 f"not say once what it is scoped to")
            types = [named]
        resource = granting[0]["resources"][0]
        fitting = sorted({each.get("Name") for each in resource_types if each.get("Name") in types
                          and any(_fits(resource, arn_format) for arn_format in each.get("ARNFormats") or [])})
        if len(fitting) != 1:
            raise ValueError(f"the Step Functions guide's HTTP Task policy grants {action} on {resource}, which fits "
                             f"{fitting or 'none'} of its types {types}, not one")
        keys = _stepfunctions_http_keys(by_name, namespace, granting[0].get("conditions") or {}, task["fields"])
        checks.append({"action": action, "type": fitting[0], **({"keys": keys} if keys else {})})
    return {"resource": task["resource"], "checks": checks}


def _stepfunctions_http_keys(by_name: dict[str, dict], namespace: str, conditions: dict,
                             fields: dict[str, list[str]]) -> dict[str, str]:
    """The field of an HTTP Task each condition key of a statement of the guide's policy is read from: the one whose
    example values the guide gives match the condition's, as `StringEquals` or `StringLike` matches them."""
    known = {key.get("Name") for key in (by_name.get(namespace) or {}).get("ConditionKeys") or []}
    keys = {}
    for operator, conditioned in conditions.items():
        if operator not in ("StringEquals", "StringLike"):
            raise ValueError(f"the Step Functions guide's HTTP Task policy has a {operator} condition, which is not "
                             f"read as a field's value")
        for key, values in conditioned.items():
            if key not in known:
                raise ValueError(f"the Step Functions guide's HTTP Task policy conditions {key}, which the reference "
                                 f"does not list for {namespace}")
            values = values if isinstance(values, list) else [values]
            matched = [field for field, examples in fields.items()
                       if any(_string_matches(operator, value, example) for value in values for example in examples)]
            if len(matched) != 1:
                raise ValueError(f"the Step Functions guide's HTTP Task policy conditions {key} on {values}, which "
                                 f"the examples of {matched or 'no field'} match, not of one field")
            keys[key] = matched[0]
    return dict(sorted(keys.items()))


def _string_matches(operator: str, value: str, example: str) -> bool:
    """Whether `example` meets a `StringEquals` or a `StringLike` condition on `value`, `*` standing for any characters
    and `?` for one in the latter."""
    if operator == "StringEquals":
        return example == value
    pattern = "".join(".*" if each == "*" else "." if each == "?" else re.escape(each) for each in value)
    return re.fullmatch(pattern, example, re.S) is not None


def _resource_keys(by_name: dict[str, dict], listed: dict, conditions: dict | None) -> tuple[dict, tuple | None]:
    """Each key `conditions` conditions, with the namespace and the resource type of the reference the ARN it is
    conditioned on fits, by key; and the first condition that is not a `StringEquals` on a key the reference lists for
    the action (`listed`) and on one resource's ARN, as its operator, key and value, none where every one is."""
    keys = {}
    for operator, conditioned in (conditions or {}).items():
        for key, value in conditioned.items():
            namespace = str(value).split(":")[2] if str(value).startswith("arn:") else None
            fitting = sorted({each.get("Name") for each in (by_name.get(namespace) or {}).get("Resources") or []
                              if any(_fits(value, arn_format) for arn_format in each.get("ARNFormats") or [])})
            if operator != "StringEquals" or key not in (listed.get("ActionConditionKeys") or []) \
                    or len(fitting) != 1:
                return {}, (operator, key, value)
            keys[key] = {"namespace": namespace, "type": fitting[0]}
    return dict(sorted(keys.items())), None


def resource_requests(documents: list[dict], source: dict | None) -> dict[str, dict[str, dict]]:
    """The request a service makes for one of its resources, by the resource's namespace and type: the action and the
    condition keys it gives that request, each with the resource whose ARN it holds, from the policies AWS's guides
    give an AWS principal (`source`'s `awsPrincipalGrants`, `load_service_principal_grants`) that condition the request
    on that resource. The AMP user guide's role a scraper writes as trusts the role it scrapes as for "sts:AssumeRole"
    with "sts:ExternalId" the scraper's ARN, so a scraper assumes its target role giving sts:ExternalId its own ARN.
    A statement is one where it allows one action the reference lists, conditioning only keys the reference lists for
    it, each with `StringEquals` on the ARN of one resource; one conditioned on a placeholder, or on anything else,
    names no resource and is passed over. Two statements giving one resource's request differently fail the
    generation."""
    by_name = {document.get("Name"): document for document in documents}
    found: dict[str, dict[str, dict]] = {}
    given: dict[tuple[str, str], str] = {}
    for grant in (source or {}).get("awsPrincipalGrants") or []:
        actions = grant["actions"]
        if len(actions) != 1 or ":" not in actions[0] or not grant.get("conditions"):
            continue
        namespace = actions[0].split(":", 1)[0].lower()
        listed = _action_and_types(by_name, namespace + ":" + actions[0].split(":", 1)[1])[0]
        if listed is None:
            continue
        keys, unfit = _resource_keys(by_name, listed, grant["conditions"])
        resources = {(each["namespace"], each["type"]) for each in keys.values()}
        if unfit is not None or len(resources) != 1:
            continue
        resource = next(iter(resources))
        entry = {"action": f"{namespace}:{listed['Name']}", "keys": keys}
        known = found.setdefault(resource[0], {}).get(resource[1])
        if known is not None and known != entry:
            raise ValueError(f"{grant['page']} gives the request for a {resource[0]} {resource[1]} as {entry}, "
                             f"{given[resource]} as {known}")
        found[resource[0]][resource[1]] = entry
        given.setdefault(resource, grant["page"])
    return {namespace: dict(sorted(types.items())) for namespace, types in sorted(found.items())}


# How the guides say a cluster takes a role of its own account alone, and a role is assumed in its own partition alone.
ATTACHED_IN_ACCOUNT_RE = re.compile(r"\bonly if both the IAM role and the cluster are owned by the same AWS account\b")
DELEGATED_IN_PARTITION_RE = re.compile(r"\bdelegate access across accounts only within a single partition\b")


def role_chains(documents: list[dict], source: dict | None) -> dict[str, dict]:
    """What a chain of roles a service takes has to be, by the service. `action` is the action each role of a chain
    assumes the next with, from the policy and the trust its guide gives the two roles of a hop (`source`'s
    `roleChains`, `load_service_principal_grants`): Amazon Redshift's RoleA has a policy allowing "sts:AssumeRole" on
    RoleB, which trusts RoleA for it. Every statement has to allow the same one action, every policy's resource has to fit the ARN formats the reference lists for it, and no
    statement may carry a condition: a condition would be a key the service gives the request, which this leaves out. A
    namespace the reference gives no document of gives none. `maximum` is how many roles one takes, which every page of
    the service's guides saying so has to agree on; `attachedInAccount` is whether its first role is one of the cluster's
    account ("only if both the IAM role and the cluster are owned by the same AWS account"), and `assumedInPartition`
    whether each assumes one of its own partition, as the IAM User Guide says of every role ("only within a single
    partition"). A source missing any of them is refused."""
    by_name = {document.get("Name"): document for document in documents}
    found = {}
    for chain in (source or {}).get("roleChains") or []:
        statements = chain["policies"] + chain["trusts"]
        actions = {action for statement in statements for action in statement["actions"]}
        if not {action.split(":", 1)[0] for action in actions} <= set(by_name):
            continue
        action = next(iter(actions)) if len(actions) == 1 else None
        listed, types = _action_and_types(by_name, action) if action is not None else (None, [])
        namespace = action.split(":", 1)[0] if action is not None else ""
        formats = [arn_format for resource in (by_name.get(namespace) or {}).get("Resources") or []
                   if resource.get("Name") in types for arn_format in resource.get("ARNFormats") or []]
        resources = [arn for policy in chain["policies"] for arn in policy["resources"]]
        if (listed is None or not resources
                or not all(any(_fits(arn, arn_format) for arn_format in formats) for arn in resources)
                or any(statement["conditions"] for statement in statements)):
            raise ValueError(f"{chain['page']} gives the roles of a chain policies allowing {sorted(actions)} on "
                             f"{resources}, not one action of the reference on a resource it lists with no condition")
        maximums = {limit["maximum"] for limit in chain.get("limits") or []}
        attached = ATTACHED_IN_ACCOUNT_RE.search((chain.get("attached") or {}).get("sentence", "")) is not None
        delegated = DELEGATED_IN_PARTITION_RE.search((source.get("roleDelegation") or {}).get("sentence", "")) is not None
        if len(maximums) != 1 or not attached or not delegated:
            raise ValueError(f"the guides of {chain['service']} let a chain take {sorted(maximums)} roles, not one number, "
                             f"or no longer say whose role is attached to a cluster or assumed across accounts")
        found[chain["service"]] = {"action": action, "maximum": maximums.pop(), "attachedInAccount": attached,
                                   "assumedInPartition": delegated}
    return dict(sorted(found.items()))


def _stepfunctions_assumed_role(by_name: dict[str, dict], roles: list[dict]) -> dict:
    """The action Step Functions assumes a task's role with and the condition keys it gives it, from the trust policy
    each of the guide's pages gives such a role ("The `sts:ExternalId` field further controls who can assume the
    role."): each key with the namespace and the resource type of the reference the ARN its condition names fits
    (`arn:aws:states:...:stateMachine:...`, the state machine's own). The policy has to allow one action of the
    reference to a role, conditioning only keys the reference lists for it, and every page has to give the same."""
    found = None
    for role in roles:
        statement = role["statement"]
        actions = statement["actions"]
        listed = _action_and_types(by_name, actions[0])[0] if len(actions) == 1 else None
        principal = (statement.get("principal") or {}).get("AWS")
        iam_types = [each.get("Name") for each in (by_name.get("iam") or {}).get("Resources") or []
                     if any(_fits(str(principal), arn_format) for arn_format in each.get("ARNFormats") or [])]
        if listed is None or iam_types != ["role"]:
            raise ValueError(f"{role['page']} gives a task's role a trust policy allowing {actions} to {principal}, "
                             f"not one action of the reference to a role")
        keys, unfit = _resource_keys(by_name, listed, statement.get("conditions"))
        if unfit is not None:
            operator, key, value = unfit
            raise ValueError(f"{role['page']} conditions {key} on {value} with {operator}, not one resource "
                             f"of the reference for a key it lists for {actions[0]}")
        entry = {"action": actions[0], "keys": keys}
        if found is not None and entry != found:
            raise ValueError(f"{role['page']} gives a task's role another trust policy than the guide's other page")
        found = entry
    if found is None:
        raise ValueError("the Step Functions guide gives no trust policy of a task's role")
    return found


def _option_member(model: dict, operation: str, option: str) -> str | None:
    """The member of `operation`'s request in botocore's `model` taking the value `option`, none where it has none."""
    shapes = model["shapes"]
    taking = [member for member, shape in shapes[model["operations"][operation]["input"]["shape"]]["members"].items()
              if option in (shapes[shape["shape"]].get("enum") or [])]
    if len(taking) > 1:
        raise ValueError(f"botocore gives {operation} the members {taking} taking {option}, not one")
    return taking[0] if taking else None


# botocore's KMS model on the name an alias is written under: CreateAlias's AliasName, "This value must begin with
# alias/ followed by a name, such as alias/ExampleAlias".
ALIAS_PREFIX_RE = re.compile(r"This value must begin with (?P<prefix>alias/) followed by a name\b")


def default_kms_key(context: dict | None = None, kms_model: dict | None = None) -> dict[str, str]:
    """The KMS key S3 encrypts a write under where neither the request nor the bucket's default encryption names one,
    by namespace, as the S3 user guide's page on SSE-KMS says (`context`, `load_s3_encryption_context`): "If an AWS
    KMS key Amazon Resource Name (ARN) or alias is not provided at request time or through the bucket's default
    encryption configuration, the AWS managed key (aws/s3) from the uploading account is used for encryption and
    required for decryption." It is written as the alias botocore's KMS model (`kms_model`, unless given) says an
    alias name is ("This value must begin with alias/ followed by a name"), found in the account of the caller writing,
    the uploading one. A page naming the key in another account, a model without the alias sentence, or a vendored
    page that is missing or says nothing of it is refused: without the key, a write naming none would go unchecked."""
    if context is None:
        context = load_s3_encryption_context()
    default = (context or {}).get("defaultKey")
    if default is None:
        raise ValueError(f"{S3_ENCRYPTION_CONTEXT.relative_to(REPO_ROOT)} gives no AWS managed key a write naming none "
                         f"is encrypted under (run tools/aws/fetch_s3_encryption_context.py)")
    if default.get("account") != "uploading":
        raise ValueError(f"the S3 user guide puts the AWS managed key of a write naming none in the "
                         f"{default.get('account')} account, not the uploading one")
    if kms_model is None:
        kms_model = load_model(latest_model_dir(resolve_botocore_data(None)[0], "kms"))
    operation = kms_model.get("operations", {}).get("CreateAlias", {})
    request = kms_model.get("shapes", {}).get(operation.get("input", {}).get("shape"), {})
    prefix = ALIAS_PREFIX_RE.search(_documentation_text(
        request.get("members", {}).get("AliasName", {}).get("documentation", "")))
    if prefix is None:
        raise ValueError("botocore's KMS model no longer says what an alias name begins with")
    return {"s3": prefix.group("prefix") + default["alias"]}

def _forwarded_context(namespace: str, operation: str, context: dict | None,
                       requests: dict[str, dict[str, dict[str, str | None]]] | None) -> dict | None:
    """The encryption context S3 sends with `operation` of `namespace` (`forwarded`), none where the vendored page is
    missing or the operation's request has no member of the name its words give: the ARN its pair holds without an S3
    Bucket Key (`arn`) and with one (`bucketKeyArn`), each from the guide's sentence on that choice, and, where the
    guide says S3 appends its pair to the one the request provides (`CONTEXT_PROVIDED_RE`), `provided`, the pairs an
    object was written with going beside it."""
    if context is None:
        context = load_s3_encryption_context()
    if context is None:
        return None
    chosen = {}
    for keyed in (False, True):
        values = [value for value in context["values"] if value["bucketKey"] is keyed]
        named = CONTEXT_NAMED_RE.search(values[0]["sentence"]) if len(values) == 1 else None
        if named is None:
            raise ValueError(f"the S3 user guide gives no one sentence on the encryption context "
                             f"{'with' if keyed else 'without'} an S3 Bucket Key naming what it is used as")
        chosen[keyed] = (values[0]["arn"], "".join(word.capitalize() for word in named.group("named").split()))
    if chosen[False][1] != chosen[True][1]:
        raise ValueError("the S3 user guide's sentences on the encryption context with and without an S3 Bucket Key "
                         "name different members")
    member = chosen[False][1]
    members = (requests or {}).get(namespace) if requests is not None else request_members(namespace)
    if member not in (members or {}).get(operation, {}):
        return None
    provided = CONTEXT_PROVIDED_RE.search(context["key"]["sentence"])
    return {"member": member, "key": context["key"]["key"], "arn": chosen[False][0], "bucketKeyArn": chosen[True][0],
            **({"provided": True} if provided and provided.group("key") == context["key"]["key"] else {})}


def request_members(namespace: str) -> dict[str, dict[str, str | None]]:
    """The members of each operation's request in botocore's model of the namespace, each with the header botocore
    sends it in, none for one it does not."""
    return _members(namespace, "input")


def companions(documents: list[dict], page: dict | None,
               requests: dict[str, dict[str, set[str] | dict[str, str | None]]] | None = None,
               session_tags: dict | None = None, required: dict | None = None,
               endpoints: dict | None = None, s3_page: dict | None = None, together: dict | None = None,
               placements: dict[str, dict[str, dict[str, str]]] | None = None, reranking: dict | None = None,
               scopes: dict | None = None, prompts: dict | None = None,
               guardrails: tuple[dict, dict] | None = None,
               models: dict[str, dict] | None = None, apigateway: dict | None = None,
               apigateway_roles: dict | None = None,
               renamed: dict[str, dict[str, str]] | None = None,
               refusals: dict | None = None, data_api: dict | None = None,
               overrides: dict | None = None, deed: dict | None = None,
               vended: dict | None = None, web_acls: dict | None = None, secret_keys: dict | None = None,
               global_tables: dict | None = None, broker: dict | None = None,
               cross_account: dict | None = None, guide_lists: tuple[dict, dict, dict] | None = None
               ) -> dict[str, dict[str, list[dict]]]:
    """The actions an operation needs beside its own only when it sets a value, from the IAM user guide's page on source
    identity (`page`, `load_source_identity`): for each operation the page names the request member passing the value
    in, the action the page says setting one needs, where the reference lists it among the operation's actions, with
    the member and the key a chained caller carries the value as, and whether a chained caller's own permissions must
    allow it, which the page's sentence on role chaining says. The member must be one of the operation's request in
    botocore (`requests` by namespace, `request_members` unless given). For each operation the page names the SAML
    attribute or the token claim carrying the value of, the same action, with the attribute or claim and the key the
    value is present in the request as. And from the page on session tags (`session_tags`, `load_session_tags`), for
    each operation it names the attribute or claim an identity provider passes tags in, the action it says a role the
    provider is connected to needs of its trust policy, with the reference's spelling of the key the tags are present
    in the request as and the key the session's requests carry them as. And from an API reference's required
    permissions (`required`, `load_required_permissions`), the actions its clauses say a request needs when it does
    something (`_required_permission_companions`), with the S3 user guide's conditionally required rows (`s3_page`,
    `load_s3_required`). And from a user guide's endpoint permissions (`endpoints`,
    `load_endpoint_permissions`), the actions every request of an operation needs beside its own
    (`endpoint_operations`), and from the user guides' permissions required together (`together`,
    `load_required_together_permissions`), each of another namespace (`required_together`, with `placements`). And
    from the Amazon Bedrock user guide, what a request naming a reranker model needs (`reranking`,
    `BEDROCK_RERANKING_PERMISSIONS`, `bedrock_reranking_companions`), what a caller needs at the organization and
    project scopes (`scopes`, `BEDROCK_SCOPE_PERMISSIONS`, `bedrock_scope_companions`) and what a request invoking a
    prompt from Prompt management needs (`prompts`, `BEDROCK_PROMPT_PERMISSIONS`, `bedrock_prompt_companions`) and
    what one applying a guardrail needs (`guardrails`, `BEDROCK_GUARDRAIL_PERMISSIONS` and
    `BEDROCK_GUARDRAIL_CONDITION_KEYS`, `bedrock_guardrail_companions`). And
    the actions an API Gateway operation needs beside the one its route's method names, each with the member it guards
    (`apigateway`, `APIGATEWAY_AUTHORIZATION`, with `apigateway_roles`, `APIGATEWAY_ROLES`, and the authorized actions
    `renamed`: `apigateway_companions`). And the actions a guide's troubleshooting says a request was refused for not
    having (`refusals`, `INSTANCE_SCHEDULER_PERMISSIONS`, `refused_companions`). And the action an SES send request
    carrying a configuration override needs (`overrides`, `SES_OVERRIDE_PERMISSIONS`, `ses_override_companions`), and
    the one a request creating a replica identity with DEED needs (`deed`, `SES_DEED_PERMISSIONS`,
    `ses_deed_companions`). And the read of a secret botocore says a structure of the request needs, with the request to
    AWS KMS that read makes (`secret_keys`, `SECRETSMANAGER_KMS_PERMISSIONS`, `secret_and_key_companions`).
    And what the operations of Secrets Manager's cross-account replication need (`cross_account`,
    `SECRETSMANAGER_CROSS_ACCOUNT`, `cross_account_replication`).
    And the actions a request needs in a Region a member of it names, from botocore's documentation of the action it
    invokes there and the DynamoDB developer guide's global tables security pages (`global_tables`,
    `DYNAMODB_GLOBAL_TABLES_PERMISSIONS`, `destination_region_companions`).
    And the action a request publishing a message with a flag set needs (`broker`, `IOT_BROKER_PERMISSIONS`,
    `published_flag_companions`). And the actions a user guide lists a user doing what an operation does must have
    (`guide_lists`, the lists of `GUIDE_PERMISSIONS`, the examples of `CLI_EXAMPLES` and the request resources table,
    `guide_list_companions`), and the action a guide's sentence says a request changing a setting authorizes on each
    thing the operation's resource holds (`guide_sentence_companions`).
    And the actions botocore's documentation of an operation says it needs, for a member or on every request
    (`documented_companions`), those the operation is not itself checked as, and those a request asks for by a
    boolean member named after them, where it sets it to true (`member_flag_companions`), and those its documentation
    needs for the kind of thing a member's value says it acts on (`kind_companions`) and for the options of the
    request it lists (`option_companions`), and those its documentation of a request member says a request giving the
    member needs (`documented_member_companions`), and those it says a request doing what a member is documented as
    doing needs on the thing where it is sent (`doing_companions`). Each request is read in botocore's model of its
    client (`models` by client, botocore's own unless given)."""
    found = _session_tag_companions(documents, session_tags)
    for namespace, operations in endpoint_operations(documents, endpoints)[1].items():
        for operation, needed in operations.items():
            found.setdefault(namespace, {}).setdefault(operation, []).extend(needed)
    for namespace, operations in _required_permission_companions(documents, required, requests, s3_page).items():
        for operation, needed in operations.items():
            found.setdefault(namespace, {}).setdefault(operation, []).extend(needed)
    for namespace, operations in required_together(documents, together, placements).items():
        for operation, needed in operations.items():
            found.setdefault(namespace, {}).setdefault(operation, []).extend(needed)
    for namespace, operations in [*bedrock_reranking_companions(documents, reranking, models).items(),
                                  *bedrock_scope_companions(documents, scopes, models).items(),
                                  *bedrock_prompt_companions(documents, prompts, models).items(),
                                  *bedrock_guardrail_companions(documents, *(guardrails or (None, None))).items(),
                                  *apigateway_companions(documents, apigateway, apigateway_roles, renamed,
                                                         models)[0].items(),
                                  *refused_companions(documents, refusals, models).items(),
                                  *rds_data_companions(documents, data_api, models).items(),
                                  *vended_log_companions(documents, vended, models).items(),
                                  *web_acl_companions(documents, web_acls, models).items(),
                                  *secret_and_key_companions(documents, secret_keys, models).items(),
                                  *cross_account_replication(documents, cross_account,
                                                             (models or {}).get("secretsmanager"),
                                                             (models or {}).get("kms"))[0].items(),
                                  *ses_override_companions(documents, overrides, models).items(),
                                  *ses_deed_companions(documents, deed, None, models).items(),
                                  *destination_region_companions(documents, global_tables, models).items(),
                                  *published_flag_companions(documents, broker, models).items(),
                                  *guide_list_companions(documents, *(guide_lists or (None, None, None)),
                                                         models).items(),
                                  *guide_sentence_companions(documents, (guide_lists or (None,))[0],
                                                             models).items()]:
        for operation, needed in operations.items():
            found.setdefault(namespace, {}).setdefault(operation, []).extend(needed)
    for reading in (documented_companions, member_flag_companions, kind_companions, option_companions,
                    documented_member_companions, doing_companions):
        for namespace, operations in reading(documents, models, found).items():
            for operation, needed in operations.items():
                # An operation checked as another's action (CloudFront's CreateDistributionWithTags, as
                # cloudfront:CreateDistribution) needs that one already.
                own = (renamed or {}).get(namespace, {}).get(operation, f"{namespace}:{operation}")
                needed = [companion for companion in needed if companion["action"] != own]
                if needed:
                    found.setdefault(namespace, {}).setdefault(operation, []).extend(needed)
    if not page:
        return {namespace: dict(sorted(operations.items())) for namespace, operations in sorted(found.items())}
    action = page["permission"]["action"]
    namespace = action.split(":", 1)[0]
    for document in documents:
        if document.get("Name") != namespace:
            continue
        operations = {operation.get("Name"): operation for operation in document.get("Operations") or []}
        for entry in page["keys"]:
            operation = operations.get(entry["operation"])
            if operation is None or action not in {f"{service}:{name}" for service, name
                                                   in _authorized_actions(namespace, operation)}:
                continue
            members = (requests or {}).get(namespace)
            if members is None:
                members = request_members(namespace)
            if entry["member"] not in members.get(entry["operation"], set()):
                raise ValueError(f"botocore gives {namespace}:{entry['operation']} no request member "
                                 f"{entry['member']}, which the source identity page passes the value in")
            found.setdefault(namespace, {}).setdefault(entry["operation"], []).insert(0,
                {"action": action, "member": entry["member"], "carried": page["sessionKey"]["key"],
                 "callerPolicyWhenChained": bool(page["permission"].get("chaining"))})
        # An operation taking the value from an identity provider's assertion or token rather than a request member
        # lists no authorized actions in the reference, so the page's sentence on roles an identity provider is
        # connected to says which it needs, where the reference's action of the operation's name takes the key the
        # page says the value is present in the request as. Such a call carries no caller's credentials to chain.
        actions = {reference.get("Name"): reference for reference in document.get("Actions") or []}
        for entry in page.get("federated", []) if page["permission"].get("identityProvider") else []:
            reference = actions.get(entry["operation"])
            if reference is None or entry["key"] not in (reference.get("ActionConditionKeys") or []) \
                    or action.split(":", 1)[1] not in actions:
                continue
            source = {"attribute": entry["attribute"]} if "attribute" in entry else {"claim": entry["claim"]}
            found.setdefault(namespace, {}).setdefault(entry["operation"], []).insert(0,
                {"action": action, **source, "key": entry["key"], "carried": page["sessionKey"]["key"],
                 "callerPolicyWhenChained": False})
    return {namespace: dict(sorted(operations.items())) for namespace, operations in sorted(found.items())}


def _extra_requests(documents: list[dict], models: dict[str, dict] | None):
    """Each operation the reference lists as authorized by an action of its namespace beside its own, as (namespace,
    the namespace's actions by name, the operation's name, those actions' names, and for each client the reference
    lists it for, botocore's model of the client's shapes and of the operation: `models` by client, botocore's own
    unless given). A client the pinned botocore does not model has none; an operation none of whose clients botocore
    models is left out."""
    loaded: dict[str, dict | None] = {}
    data = None if models is not None else resolve_botocore_data(None)[0]
    for document in documents:
        namespace = document.get("Name")
        actions = {reference.get("Name"): reference for reference in document.get("Actions") or []}
        for operation in document.get("Operations") or []:
            name = operation.get("Name")
            listed = sorted({each for service, each in _authorized_actions(namespace, operation)
                             if service == namespace and each != name})
            requests = _client_requests(namespace, operation, models, loaded, data) if listed else []
            if requests:
                yield namespace, actions, name, listed, requests


def _client_requests(namespace: str, operation: dict, models: dict[str, dict] | None, loaded: dict[str, dict | None],
                     data: Path | None) -> list[tuple[dict, dict]]:
    """For each SDK client the reference lists the operation for, botocore's model of the client's shapes and of the
    operation: `models` by client where given, else botocore's own (`data`), each client's loaded once into `loaded`.
    A client the pinned botocore does not model, or whose model has no request for the operation, has none."""
    requests = []
    name = operation.get("Name")
    for client in sorted(_sdk_clients(namespace, operation)):
        if client not in loaded:
            loaded[client] = (models or {}).get(client) if data is None \
                else _client_model(client, None) if (data / client).is_dir() \
                and latest_version(data / client) is not None else None
        spec = (loaded[client] or {}).get("operations", {}).get(name)
        if spec is not None and "input" in spec:
            requests.append((loaded[client]["shapes"], spec))
    return requests


def _own_types(actions: dict[str, dict], action: str, operation: str) -> tuple[list[str], list[str]]:
    """The resource types the reference gives `action`, and those of them it gives the operation's own action too,
    which the operation's own resources are of (step 3.1: the action is checked on those)."""
    types = {resource["Name"] for resource in (actions.get(action) or {}).get("Resources") or []}
    return sorted(types), sorted(types & {resource["Name"] for resource
                                          in (actions.get(operation) or {}).get("Resources") or []})


def _held_path(requests: list[tuple[dict, dict]], action: str) -> str | None:
    """Where botocore's description of an operation's own resource, in its response, names each thing the action acts
    on: a list of the resource's whose entries hold the thing's identifier, a member named after the action's object
    (the action's name past its verb) and its kind (`DBClusterMembers.DBInstanceIdentifier`, for rds:DeleteDBInstance
    in a cluster's `DBCluster`), as `<list>.<member>`; None where no client's response, or more than one place in it,
    gives such a list."""
    words = re.findall(r"[A-Z][a-z0-9]*|[A-Z]+(?![a-z])", action)
    thing = action[len(words[0]):] if len(words) > 1 else None
    found = set()
    for shapes, spec in requests:
        if thing is None or "output" not in spec:
            continue
        for described in shapes[spec["output"]["shape"]].get("members", {}).values():
            resource = shapes[described["shape"]]
            for field, held in (resource.get("members", {}) if resource["type"] == "structure" else {}).items():
                listed = shapes[held["shape"]]
                entry = shapes[listed["member"]["shape"]] if listed["type"] == "list" else {}
                found |= {f"{field}.{member}" for member in entry.get("members", {}) if entry["type"] == "structure"
                          and re.fullmatch(rf"{thing}(?:Identifier|Id|Name|Arn)", member)}
    return found.pop() if len(found) == 1 else None


def _tagging(actions: dict[str, dict], action: str) -> bool:
    """Whether the reference marks the action as tagging, which the tag-on-create table checks."""
    return ((actions.get(action) or {}).get("Annotations") or {}).get("Properties", {}).get("IsTaggingOnly") is True


def member_flag_companions(documents: list[dict], models: dict[str, dict] | None = None,
                           given: dict[str, dict[str, list[dict]]] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions a request asks for by a flag: for each operation the reference lists as authorized by an action of
    its namespace beside its own, a boolean member of its request in botocore's model of its client (`models` by
    client, botocore's own unless given), named after the action, by its name or by its name past the operation's
    (CloudWatch Logs' FilterLogEvents' `unmask`, logs:Unmask; Step Functions' TestState's `revealSecrets`,
    states:RevealSecrets; RDS's CreateDBCluster's `EnableVPCNetworking`, rds:EnableVpcNetworking), needs the action
    where the request sets the member to true, as its documentation says ("To use this operation with this parameter,
    you must be signed into an account with the logs:Unmask permission"): on the operation's own resources of the types
    the reference gives both the action and the operation's own action, none where they share no type, or on `*` for
    an action of no type. A member the request carries in its body or its Query form is
    named as such, one in its URI's query as a request condition key names it (EMR Serverless's GetDashboardForJobRun's
    `?accessSystemProfileLogs`); one in a header is none. A flag named after the action's plural asks for it on each
    thing of the action's one type the operation's own resource holds, read from botocore's description of that
    resource in the operation's response (`_held_path`, step 3.4): RDS's DeleteDBCluster setting `DeleteDBInstances`
    needs rds:DeleteDBInstance on each DB instance its cluster's `DBClusterMembers` name. A tagging action, a member
    some client's request holds otherwise, and an action another reading already gives the operation (`given`) give
    none."""
    found: dict[str, dict[str, list[dict]]] = {}
    for namespace, actions, name, listed, requests in _extra_requests(documents, models):
        already = {companion["action"] for companion in ((given or {}).get(namespace) or {}).get(name, [])}
        for each in listed:
            if _tagging(actions, each) or f"{namespace}:{each}" in already:
                continue
            singular = {each.lower()} | ({each[len(name):].lower()} if each.startswith(name) else set())
            names = singular | {word + "s" for word in singular}
            # Each client's request holding a member of that name holds it as such a flag (RDS's CreateDBCluster,
            # listed for the clients of Neptune and DocumentDB too, whose requests have no EnableVPCNetworking).
            # A flag in the URI's query is read as a request condition key reads one (`?name`); one in a header
            # is no member a companion reads by name (S3's BypassGovernanceRetention, which `governance_bypass`
            # reads).
            named = {("?" + held.get("locationName", member) if held.get("location") == "querystring" else member,
                      shapes[held["shape"]]["type"] == "boolean" and held.get("location") in (None, "querystring"))
                     for shapes, spec in requests
                     for member, held in shapes[spec["input"]["shape"]].get("members", {}).items()
                     if member.lower() in singular}
            plurals = {("?" + held.get("locationName", member) if held.get("location") == "querystring" else member,
                        shapes[held["shape"]]["type"] == "boolean" and held.get("location") in (None, "querystring"))
                       for shapes, spec in requests
                       for member, held in shapes[spec["input"]["shape"]].get("members", {}).items()
                       if member.lower() in names - singular}
            if plurals and not named:
                flags = sorted({member for member, flag in plurals})
                types, _ = _own_types(actions, each, name)
                held = _held_path(requests, each)
                if len(flags) == 1 and all(flag for _, flag in plurals) and len(types) == 1 and held is not None:
                    found.setdefault(namespace, {}).setdefault(name, []).append(
                        {"action": f"{namespace}:{each}", "member": flags[0], "values": ["true"], "held": held,
                         "types": types, "callerPolicyWhenChained": False})
                continue
            flags = sorted({member for member, flag in named})
            if len(flags) != 1 or not all(flag for _, flag in named):
                continue
            # The action is checked on the operation's own resources of its types; it acts on nothing the operation
            # names otherwise (CloudWatch Logs' GetLogEvents names a log stream, logs:Unmask acts on its log group),
            # which leaves it unread.
            types, own = _own_types(actions, each, name)
            if types and not own:
                continue
            found.setdefault(namespace, {}).setdefault(name, []).append(
                {"action": f"{namespace}:{each}", "member": flags[0], "values": ["true"],
                 **({"types": own} if types else {"anyResource": True, "keys": {}}),
                 "callerPolicyWhenChained": False})
    return found


# botocore's documentation of an operation, read for when it needs an action the reference lists for it beside its own
# (`documented_companions`): an entry of its required permissions ("<dt>dsql:AddPeerCluster</dt> <dd> <p>When
# specifying <code>multiRegionProperties.clusters</code>, permission to add peer clusters.</p> ..."), the member path
# that entry is needed for, and the resource line naming each thing that member gives ("Each peer cluster: exact ARN
# of each specified peer cluster").
REQUIRED_ENTRY_RE = re.compile(r"<dt>\s*(?P<action>[a-z0-9-]+:[A-Za-z]+)\s*</dt>\s*<dd>(?P<body>.*?)</dd>", re.S)
MEMBER_PATH = r"[A-Za-z][A-Za-z0-9]*(?:\.[A-Za-z][A-Za-z0-9]*)*"
WHEN_SPECIFYING_RE = re.compile(rf"^When specifying (?P<path>{MEMBER_PATH}) ?,")
EACH_SPECIFIED_RE = re.compile(r"exact ARN of each specified (?P<words>[a-z]+(?: [a-z]+)*)")
# A sentence of the operation's saying the action is needed for each thing a member lists ("When you list peer
# clusters in multiRegionProperties.clusters, you need dsql:AddPeerCluster for every peer cluster in your request."),
# or for what the words after its verb name ("CreateSnapshot permission is required to create a final snapshot.").
LISTED_RE = re.compile(rf"When you list [^.]+? in (?P<path>{MEMBER_PATH}) ?, you need (?P<action>[a-z0-9-]+:[A-Za-z]+) "
                       r"for every (?P<words>[a-z]+(?: [a-z]+)*) in your request\.")
REQUIRED_TO_RE = re.compile(r"(?:^|\. )(?P<action>[A-Z][A-Za-z]+) permission is required to [a-z]+ (?:an? |the )?"
                            r"(?P<words>[a-z]+(?: [a-z]+)*)\.")
# A sentence of the operation's saying every request of it needs each action of the list after it, each named as the
# operation of its name ("This API operation requires the following IAM permissions:" GetDistribution,
# CreateDistribution, CopyDistribution), and an entry of that list.
REQUIRES_ALL_RE = re.compile(r"This API operation requires the following IAM permissions:\s*(?:</p>)?\s*"
                             r"<ul>(?P<list>.*?)</ul>", re.S)
REQUIRES_ITEM_RE = re.compile(r"<li>(?P<item>.*?)</li>", re.S)
# botocore's documentation of a request member naming an action, with the closed list of those a principal can be
# granted by it (`resource_policy_actions`: Signer's AddProfilePermission, "You can designate the following actions to an
# account."), and an item of the list opening with its action.
GRANTABLE_RE = re.compile(r"You can designate the following actions to an account\.")
# What a message broker checks an action on: a type and the one variable naming it (`topic/${TopicName}`).
BROKER_RESOURCE_RE = re.compile(r"[a-z]+/\$\{[A-Z][A-Za-z]+\}")
GRANTABLE_ITEM_RE = re.compile(r"<li>\s*(?:<p>\s*)?<code>(?P<action>[a-z0-9-]+:[A-Z][A-Za-z]+)</code>")
# A sentence of the operation's saying what it does with a thing of a kind needs an action beside its own ("To create a
# data protection policy, you must have the logs:PutDataProtectionPolicy and logs:PutAccountPolicy permissions.").
KIND_RE = re.compile(r"\bTo [a-z]+ (?:an? |the )?(?P<words>[a-z]+(?: [a-z]+)*), you must have the "
                     r"(?P<first>[a-z0-9-]+:[A-Za-z]+) and (?P<second>[a-z0-9-]+:[A-Za-z]+) permissions\.")
# A sentence of the operation's saying the options it names need an action beside its own ("To use queryTexts, a
# metadata filter, or returnMetadata set to true with this operation, you must have both the s3vectors:QueryVectors
# and s3vectors:GetVectors permissions.", "If you set returnData or returnMetadata to true, you must have both ..."),
# and one of those options, with the value it is set to where the sentence gives one.
OPTIONS_RE = re.compile(r"\b(?:To use (?P<used>[^.:]+?) with this operation|If you set (?P<set>[^.:]+?) to true) ?, "
                        r"you must have both (?:the )?(?P<first>[a-z0-9-]+:[A-Za-z]+) and "
                        r"(?P<second>[a-z0-9-]+:[A-Za-z]+) permissions\.")
OPTION_RE = re.compile(r"^(?:an? |the )?(?P<words>[A-Za-z]+(?: [a-z]+)*?)(?P<true> set to true)?$")
# A sentence of the operation's saying a request of it doing something needs an action beside its own on the thing
# where the request is sent ("To use this operation to disassociate a local replica, you must have the
# dynamodb:UpdateTable and dynamodb:DisassociateTableReplica IAM permissions on the local replica."), the doing as its
# verb and the words naming what it is done to.
DOING_RE = re.compile(r"\bTo use this operation to (?P<verb>[a-z]+) (?:an? |the )?(?P<words>[a-z]+(?: [a-z]+)*), you "
                      r"must have the (?P<first>[a-z0-9-]+:[A-Za-z]+) and (?P<second>[a-z0-9-]+:[A-Za-z]+) IAM "
                      r"permissions on the local [a-z]+(?: [a-z]+)*\.")
# A sentence of a request member's saying a request giving it needs an action beside the operation's own ("A request
# that specifies one or more names also requires permission for ses:GetContact on the contact list, in addition to
# ses:ListContacts.").
MEMBER_ALSO_RE = re.compile(r"\balso requires permission for (?P<action>[a-z0-9-]+:[A-Za-z]+) on the "
                            r"(?P<words>[a-z]+(?: [a-z]+)*), in addition to (?P<own>[a-z0-9-]+:[A-Za-z]+)\.")
# botocore's documentation of a structure of a request saying what one of its members asks for invokes an action in
# another Region (`destination_region_companions`: DynamoDB's ReplicationGroupUpdate, "A new replica to be added to an
# existing regional table or global table. This request invokes the CreateTableReplica action in the destination
# Region."), and the name of a member naming the Region what it holds is in (`RegionName`).
DESTINATION_REGION_RE = re.compile(r"\b(?:This|The) request invokes the (?P<action>[A-Z][A-Za-z0-9]+) action in the "
                                   r"destination Region\b")
REGION_MEMBER_RE = re.compile(r"(?:^|[a-z])Region(?:Name)?$")


def _request_structures(shapes: dict, spec: dict):
    """Each structure of the operation's request below its top level, as (its path, a companion's member reads it, a
    list's entries `*`, and its shape), each sent in the body; a structure holding itself is read once on a path."""
    def below(shape_name: str, path: str, seen: tuple[str, ...]):
        shape = shapes[shape_name]
        if shape["type"] == "list":
            yield from below(shape["member"]["shape"], f"{path}.*", seen)
        elif shape["type"] == "structure" and shape_name not in seen:
            yield path, shape
            for field, held in (shape.get("members") or {}).items():
                if held.get("location") is None:
                    yield from below(held["shape"], f"{path}.{field}", (*seen, shape_name))

    for field, held in (shapes[spec["input"]["shape"]].get("members") or {}).items():
        if held.get("location") is None:
            yield from below(held["shape"], field, ())


def destination_region_companions(documents: list[dict], source: dict | None,
                                  models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions an operation needs in a Region a member of its request names, beside the one it is called in: for
    each structure of the request whose botocore documentation says the request of one of its members invokes an action
    in the destination Region (DynamoDB's ReplicationGroupUpdate, "A new replica to be added to an existing regional
    table or global table. This request invokes the CreateTableReplica action in the destination Region."), the member
    whose name begins the action's (`Create`) and its one member naming a Region (`RegionName`, "The Region where the
    new replica will be created"). The action is checked on the operation's own resources of its types in each Region
    the request gives that member, the value being the Region itself (`namesRegion`), whichever Region it is, where the
    reference lists the action for the operation, its own action included (a replica's update "invokes the UpdateTable
    action in the destination Region"). Each other action of the namespace a vendored page lists beside an action so
    invoked other than the operation's own is needed there too, where the reference lists it for the operation
    (`source`, `DYNAMODB_GLOBAL_TABLES_PERMISSIONS`: "You must have the following permissions on the table resource in
    the Regions for the replicas to be added: dynamodb:CreateTable, dynamodb:CreateTableReplica, dynamodb:Query, ..."):
    the operation's own action is needed where it is called as well, and the pages list it alone for that. An action
    the reference does not list for the operation is not checked: it lists DeleteTableReplica, which a replica's
    deletion invokes, for none. A sentence naming no member of its structure, or more than one, or a member with no
    one member naming a Region, fails the generation: botocore's documentation or its model changed."""
    requirements = [requirement for page in (source or {}).get("pages", []) for requirement in page["requirements"]]
    found: dict[str, dict[str, list[dict]]] = {}
    for namespace, actions, name, listed, invoked, member in _destination_members(documents, models):
        allowed = {*listed, name}
        needed = found.setdefault(namespace, {}).setdefault(name, [])
        beside = [] if invoked == name else [
            action.split(":", 1)[1] for requirement in requirements
            if f"{namespace}:{invoked}" in requirement["actions"] for action in requirement["actions"]
            if action.split(":", 1)[0] == namespace and action != f"{namespace}:{invoked}"]
        for action in [invoked, *beside]:
            types = _own_types(actions, action, name)[1]
            if action not in allowed or not types or _tagging(actions, action) \
                    or any(companion["action"] == f"{namespace}:{action}"
                           and companion["member"] == member for companion in needed):
                continue
            needed.append({"action": f"{namespace}:{action}", "member": member, "namesRegion": True,
                           "types": types, "keys": {}, "callerPolicyWhenChained": False})
    return {namespace: {name: needed for name, needed in operations.items() if needed}
            for namespace, operations in found.items() if any(operations.values())}


def _destination_members(documents: list[dict], models: dict[str, dict] | None):
    """Each member of an operation's request botocore's documentation of its structure says invokes an action in the
    destination Region, as (namespace, the namespace's actions by name, the operation's name, the names of the actions
    the reference lists for it, the action invoked, and the member naming the Region): DynamoDB's
    ReplicationGroupUpdate, "A new replica to be added to an existing regional table or global table. This request
    invokes the CreateTableReplica action in the destination Region.", by the member whose name begins the action's
    (`Create`) and its one member naming a Region (`RegionName`, "The Region where the new replica will be created"):
    `ReplicaUpdates.*.Create.RegionName`. A sentence naming no member of its structure, or more than one, or a member
    with no one member naming a Region, fails the generation: botocore's documentation or its model changed."""
    for namespace, actions, name, listed, requests in _extra_requests(documents, models):
        for shapes, spec in requests:
            for path, structure in _request_structures(shapes, spec):
                members = structure.get("members") or {}
                for sentence in DESTINATION_REGION_RE.finditer(_plain(structure.get("documentation") or "")):
                    invoked = sentence["action"]
                    said = (f"botocore's documentation of {namespace}:{name} says a request at {path} invokes "
                            f"{invoked} in the destination Region")
                    asking = [member for member in members if invoked.startswith(member)]
                    if len(asking) != 1:
                        raise ValueError(f"{said}, by {len(asking)} members of its structure, not one")
                    naming = [field for field, member
                              in (shapes[members[asking[0]]["shape"]].get("members") or {}).items()
                              if REGION_MEMBER_RE.search(field) and shapes[member["shape"]]["type"] == "string"]
                    if len(naming) != 1:
                        raise ValueError(f"{said}, by its {asking[0]}, which has {len(naming)} members naming a "
                                         f"Region, not one")
                    yield namespace, actions, name, listed, invoked, f"{path}.{asking[0]}.{naming[0]}"


def _plain(html: str) -> str:
    """Documentation's text, its markup a space and its spaces one."""
    return re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", html)).strip()


def _request_path(shapes: dict, spec: dict, path: str) -> str | None:
    """The member at `path` of the operation's request, as a companion's member reads it: the path itself for a
    scalar, `.*` after it for a list of scalars, whose entries a request names; None where the request has no such
    member or holds a structure or a map there."""
    shape = shapes[spec["input"]["shape"]]
    for step in path.split("."):
        held = (shape.get("members") or {}).get(step) if shape.get("type") == "structure" else None
        if held is None or held.get("location") not in (None, "querystring"):
            return None
        shape = shapes[held["shape"]]
    if shape["type"] == "list" and shapes[shape["member"]["shape"]]["type"] not in ("structure", "list", "map"):
        return path + ".*"
    return None if shape["type"] in ("structure", "list", "map") else path


def _arn_entries(shapes: dict, spec: dict, path: str) -> bool:
    """Whether the member at `path` lists ARNs, by botocore's name of its entries' shape (`ClusterArn`)."""
    shape = shapes[spec["input"]["shape"]]
    for step in path.split("."):
        shape = shapes[shape["members"][step]["shape"]]
    return shape["type"] == "list" and shape["member"]["shape"].endswith("Arn")


def refused_companions(documents: list[dict], source: dict | None,
                       models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions a guide's troubleshooting says a request of an operation was refused for not having (`source`,
    `INSTANCE_SCHEDULER_PERMISSIONS`: "(AccessDenied) errors when calling the StopDBInstance operation due to not
    having rds:CreateDBSnapshot permission", under "RDS Instances not stopping when Create RDS Snapshots is Enabled"),
    where the reference lists the action among the operation's and does not mark it as tagging, which the tag-on-create
    table checks, in botocore's model of each client the reference lists the operation for (`models` by client,
    botocore's own unless given): needed where the request gives the member the action's name past its verb names, as
    the generators' names go (`stem`: CreateDBSnapshot's DBSnapshot is StopDBInstance's `DBSnapshotIdentifier`, the
    snapshot taken before the instance stops), on the operation's own resources of the types the reference gives both
    it and the operation's own action (step 3.1). An action whose name past its verb names no member of the request, or
    more than one, or that shares no type with the operation's own action, fails the generation: the guide says when
    the request is refused, and the file would not say it."""
    if not source:
        return {}
    from regen_iam_request_resources import stem
    refused: dict[tuple[str, str], set[str]] = {}
    for entry in source["refusals"]:
        refused.setdefault((entry["action"].split(":", 1)[0], entry["operation"]), set()).add(entry["action"])
    found: dict[str, dict[str, list[dict]]] = {}
    for namespace, actions, name, listed, requests in _extra_requests(documents, models):
        for action in sorted(refused.get((namespace, name), ())):
            each = action.split(":", 1)[1]
            if each not in listed or _tagging(actions, each):
                continue
            thing = re.sub(r"^[A-Z][a-z]+", "", each)
            named = sorted({member for shapes, spec in requests
                            for member in shapes[spec["input"]["shape"]].get("members", {})
                            if stem(member) == stem(thing)})
            if len(named) != 1:
                raise ValueError(f"{namespace}:{name} is refused without {action}, whose {thing} names "
                                 f"{named or 'no member'} of its request in botocore")
            _, own = _own_types(actions, each, name)
            if not own:
                raise ValueError(f"{namespace}:{name} is refused without {action}, which the reference gives no type "
                                 f"of the operation's own resources")
            found.setdefault(namespace, {}).setdefault(name, []).append(
                {"action": action, "member": named[0], "types": own, "callerPolicyWhenChained": False})
    return found


def _guide_member_types(examples: list[dict], guide: str, operation: str, formats: dict[str, str]
                        ) -> dict[str, list[str]]:
    """The types of the ARNs the guide's examples of the operation give each top-level member of its request, by
    member, as the examples' pages are the guide's (`guide`, the address its pages are under)."""
    from regen_iam_request_resources import _example_arn
    typed: dict[str, set[str]] = {}
    for example in examples:
        if example["operation"] != operation or not example["page"].startswith(guide):
            continue
        for member, value in example["request"].items():
            kinds = {kind for kind, _ in _example_arn(value, formats)}
            if kinds:
                typed.setdefault(member, set()).update(kinds)
    return {member: sorted(kinds) for member, kinds in sorted(typed.items())}


def _described_members(requests: list[tuple[dict, dict]]) -> set[str]:
    """The members of each structure botocore's response of the operation describes its resource in, of any of its
    clients: a SwitchoverBlueGreenDeployment's `BlueGreenDeployment`, holding the deployment's `Source`."""
    found: set[str] = set()
    for shapes, spec in requests:
        for described in shapes[spec["output"]["shape"]].get("members", {}).values() if "output" in spec else ():
            if shapes[described["shape"]]["type"] == "structure":
                found |= set(shapes[described["shape"]].get("members", {}))
    return found


def guide_list_companions(documents: list[dict], source: dict | None, examples: dict | None, table: dict | None,
                          models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions a user guide's list says a user doing something must have, of no condition (its `deed`: "The
    user who creates a blue/green deployment must have permissions to perform the following RDS operations:") on a
    page saying a policy names what the deed acts on by wildcards alone ("Only wildcards (*) are supported"), from the
    lists and paragraphs of `source` (`load_guide_permissions`). The deed is the operation the reference authorizes by
    every action of the list, one of them its own, in botocore's model of each client the reference lists it for
    (`models` by client, botocore's own unless given); each other action of the list the reference lists for it, not
    tagging, which the tag-on-create table checks, is needed on `*`, where what the request does is of the guide: the
    guides of one namespace are each of some types of what such a deed is made on, those of the ARNs the guide's own
    examples of the operation give a member of its request (`examples`, `load_cli_examples`): Aurora's blue/green
    deployments are made on a `cluster` or a `global-cluster`, Amazon RDS's on a `db`. A request naming such a resource
    in that member needs the action (`memberTypes`). An operation acting on a resource a request of another operation
    makes (the request resources table's `made` rows, `table`) needs it where botocore's description of that resource
    in its response holds such a resource in that member (`held`): a SwitchoverBlueGreenDeployment of a deployment
    whose `Source` is a `db` needs rds:ModifyDBInstance and rds:PromoteReadReplica, as the Amazon RDS guide lists them.
    A list naming no such operation, or whose deed the guide's examples show of no types, or of more than one member,
    is left unread (Aurora's lists for an Aurora Global Database, which name no action of their deed's own)."""
    if not source or not examples or not table:
        return {}
    found: dict[str, dict[str, list[dict]]] = {}
    for namespace, actions, name, listed, requests in _extra_requests(documents, models):
        entry = (source.get("namespaces") or {}).get(namespace) or {}
        wild = {paragraph["page"] for paragraph in entry.get("wildcards") or []}
        authorized = {(namespace, action) for action in [name, *listed]}
        formats = (table.get("arnFormats") or {}).get(namespace) or {}
        shown = ((examples.get("namespaces") or {}).get(namespace) or {}).get("examples") or []
        needed: dict[str, dict] = {}
        for each in entry.get("lists") or []:
            pairs = {tuple(action.split(":", 1)) for action in each["actions"]}
            if not each.get("deed") or each["page"] not in wild or (namespace, name) not in pairs \
                    or not pairs <= authorized:
                continue
            guide = each["page"].rsplit("/", 1)[0] + "/"
            typed = _guide_member_types(shown, guide, name, formats)
            if not typed:
                own = [resource["Name"] for resource in (actions.get(name) or {}).get("Resources") or []]
                makers = sorted({operation.split(":", 1)[1] for operation, spec in (table.get("operations") or {})
                                 .items() if operation.startswith(namespace + ":") and len(own) == 1
                                 and any(row.get("made") and row.get("type") == own[0]
                                         for row in spec.get("resources") or [])})
                typed = _guide_member_types(shown, guide, makers[0], formats) if len(makers) == 1 else {}
                described = _described_members(requests)
                typed = {member: kinds for member, kinds in typed.items() if member in described}
                if len(typed) != 1:
                    continue
                ((member, kinds),) = typed.items()
                where = {"held": member, "types": kinds}
            elif len(typed) == 1:
                ((member, kinds),) = typed.items()
                where = {"member": member, "memberTypes": kinds}
            else:
                continue
            for other in sorted(action for service, action in pairs if service == namespace and action != name):
                if other not in listed or _tagging(actions, other):
                    continue
                key = f"{namespace}:{other}"
                kinds = "types" if "held" in where else "memberTypes"
                if key in needed:
                    if {field: needed[key].get(field) for field in where if field != kinds} \
                            != {field: value for field, value in where.items() if field != kinds}:
                        raise ValueError(f"the guides say {namespace}:{name} needs {key} for two members")
                    needed[key] = {**needed[key], kinds: sorted(set(needed[key][kinds]) | set(where[kinds]))}
                    continue
                needed[key] = {"action": key, **where, "anyResource": True, "keys": {},
                               "callerPolicyWhenChained": False}
        if needed:
            found.setdefault(namespace, {})[name] = [needed[key] for key in sorted(needed)]
    return found


def guide_sentence_companions(documents: list[dict], source: dict | None,
                              models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The action a user guide's sentence says a request of an operation changing a setting also authorizes on each
    thing of a kind (`source`, `load_guide_permissions`: "A ModifyDBClusterGroup call that changes the engine version
    also authorizes rds:ModifyDBCluster on each member cluster"), where the reference lists it among the operation's
    actions and does not mark it as tagging, which the tag-on-create table checks, in botocore's model of each client
    the reference lists the operation for (`models` by client, botocore's own unless given): needed where the request
    gives the member the setting's words name, as the generators' names go (`stem`: the engine version is
    `EngineVersion`), on each thing botocore's description of the operation's resource, in its response, lists of what
    the action acts on (`_held_path`: a DB cluster group's `DBClusterGroupMembers.DBClusterArn`), of the action's types.
    Words naming no member or more than one, or a response listing no such thing, fail the generation: the guide says
    when the action is needed, and the file would not say it."""
    if not source:
        return {}
    from regen_iam_request_resources import stem
    said = {(entry["action"].split(":", 1)[0], entry["operation"]): entry
            for entry in (each for namespaced in (source.get("namespaces") or {}).values()
                          for each in namespaced.get("sentences") or [])}
    found: dict[str, dict[str, list[dict]]] = {}
    for namespace, actions, name, listed, requests in _extra_requests(documents, models):
        entry = said.get((namespace, name))
        each = entry["action"].split(":", 1)[1] if entry else None
        if entry is None or each not in listed or _tagging(actions, each):
            continue
        named = sorted({member for shapes, spec in requests
                        for member in shapes[spec["input"]["shape"]].get("members", {})
                        if stem(member) == stem(entry["setting"])})
        held = _held_path(requests, each)
        types, _ = _own_types(actions, each, name)
        if len(named) != 1 or held is None or not types:
            raise ValueError(f"{entry['page']} says {namespace}:{name} changing the {entry['setting']} also authorizes "
                             f"{entry['action']} on each {entry['each']}, but its request in botocore has "
                             f"{named or 'no member'} for the setting, its response lists {held or 'nothing'} of what "
                             f"the action acts on, and the reference gives the action {types or 'no type'}")
        found.setdefault(namespace, {}).setdefault(name, []).append(
            {"action": entry["action"], "member": named[0], "held": held, "types": types,
             "callerPolicyWhenChained": False})
    return found


def documented_companions(documents: list[dict], models: dict[str, dict] | None = None,
                          given: dict[str, dict[str, list[dict]]] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions botocore's documentation of an operation (step 2.2) says it needs beside its own, for each action
    the reference lists for the operation, not tagging, which the tag-on-create table checks, nor given by another
    reading (`given`), in botocore's model of each client the reference lists the operation for (`models` by client,
    botocore's own unless given): an entry of its required permissions needed "When specifying" a member path (Aurora
    DSQL's CreateCluster: dsql:AddPeerCluster for `multiRegionProperties.clusters`, dsql:PutWitnessRegion for
    `multiRegionProperties.witnessRegion`); a sentence needing it for each thing a member lists ("When you list peer
    clusters in multiRegionProperties.clusters, you need dsql:AddPeerCluster for every peer cluster in your request");
    and one needing it for what the words after its verb name, the member of the request they name as the generators'
    names go (`stem`: ElastiCache's DeleteReplicationGroup "CreateSnapshot permission is required to create a final
    snapshot", `FinalSnapshotIdentifier`). The action is needed where the request gives the member: on the operation's
    own resources of the types the reference gives both it and the operation's own action (step 3.1), and on each ARN
    the member lists where the words name what it lists ("exact ARN of each specified peer cluster", "every peer
    cluster": step 3.2). An entry naming no member ("Permission to retrieve cluster information") says no when, and
    one placed on neither is left unread. And a sentence saying every request of the operation needs each action of
    a list ("This API operation requires the following IAM permissions:", CloudFront's CopyDistribution:
    GetDistribution, CreateDistribution), each needed on every request, where the operation is (`always`), or on `*`
    where the reference gives the action no type (`anyResource`), and left unread where it gives the action only types
    the operation's own action is not given. A path the
    request does not hold, or a list's entry naming no action, fails the generation: botocore's documentation names a
    member its model does not, or its list changed."""
    from regen_iam_request_resources import related, stem
    found: dict[str, dict[str, list[dict]]] = {}
    for namespace, actions, name, listed, requests in _extra_requests(documents, models):
        already = {companion["action"] for companion in ((given or {}).get(namespace) or {}).get(name, [])}
        triggers: dict[str, set[tuple[str, str | None]]] = {}
        every: set[str] = set()
        for shapes, spec in requests:
            text = spec.get("documentation") or ""
            plain = _plain(text)
            for sentence in REQUIRES_ALL_RE.finditer(text):
                for item in REQUIRES_ITEM_RE.finditer(sentence["list"]):
                    each = _plain(item["item"])
                    if re.fullmatch(r"[A-Z][A-Za-z0-9]+", each) is None:
                        raise ValueError(f"botocore's documentation of {namespace}:{name} lists '{each}' among the "
                                         f"IAM permissions it requires, which names no action")
                    every.add(f"{namespace}:{each}")
            for entry in REQUIRED_ENTRY_RE.finditer(text):
                body = _plain(entry["body"])
                when = WHEN_SPECIFYING_RE.match(body)
                each = EACH_SPECIFIED_RE.search(body)
                if when:
                    triggers.setdefault(entry["action"], set()).add((when["path"], each["words"] if each else None))
            for sentence in LISTED_RE.finditer(plain):
                triggers.setdefault(sentence["action"], set()).add((sentence["path"], sentence["words"]))
            members = shapes[spec["input"]["shape"]].get("members", {})
            for sentence in REQUIRED_TO_RE.finditer(plain):
                named = [member for member in members if stem(member) == stem(sentence["words"])]
                if len(named) == 1:
                    triggers.setdefault(f"{namespace}:{sentence['action']}", set()).add((named[0], None))
        for action, paths in sorted(triggers.items()):
            service, each = action.split(":", 1)
            if service != namespace or each not in listed or _tagging(actions, each) or action in already:
                continue
            types, own = _own_types(actions, each, name)
            for path, words in sorted(paths, key=lambda pair: (pair[0], pair[1] or "")):
                held = {_request_path(shapes, spec, path) for shapes, spec in requests} - {None}
                if len(held) != 1:
                    raise ValueError(f"botocore's documentation of {namespace}:{name} needs {action} for {path}, which "
                                     f"its request does not hold as one member")
                member = held.pop()
                listing = words is not None and types and related(stem(words), stem(path.rsplit(".", 1)[-1])) \
                    and all(_arn_entries(shapes, spec, path) for shapes, spec in requests
                            if _request_path(shapes, spec, path) is not None)
                needed = found.setdefault(namespace, {}).setdefault(name, [])
                if own:
                    needed.append({"action": action, "member": member, "types": own,
                                   "callerPolicyWhenChained": False})
                if listing:
                    needed.append({"action": action, "member": member, "on": [member], "types": types,
                                   "callerPolicyWhenChained": False})
                if not needed:
                    del found[namespace][name]
        for action in sorted(every - set(triggers)):
            each = action.split(":", 1)[1]
            if each not in listed or _tagging(actions, each) or action in already:
                continue
            # Checked where the operation is, on its own resources of the action's types (step 3.1), or on `*` where
            # the reference gives the action none, as `member_flag_companions` places its actions; one whose types the
            # operation's own action is given none of acts on nothing the operation names, and is left unread.
            types, own = _own_types(actions, each, name)
            if types and not own:
                continue
            found.setdefault(namespace, {}).setdefault(name, []).append(
                {"action": action, "always": True, **({} if types else {"anyResource": True, "keys": {}}),
                 "callerPolicyWhenChained": False})
        if not found.get(namespace):
            found.pop(namespace, None)
    return found


def documented_member_companions(documents: list[dict], models: dict[str, dict] | None = None,
                                 given: dict[str, dict[str, list[dict]]] | None = None
                                 ) -> dict[str, dict[str, list[dict]]]:
    """The actions botocore's documentation of a member of an operation's request says a request giving the member needs
    beside the operation's own: SES's ListContacts, "A request that specifies one or more names also requires permission
    for ses:GetContact on the contact list, in addition to ses:ListContacts." (`AttributesToGet`), "A ListContacts
    request that contains this filter therefore also requires permission for ses:GetContact on the contact list, in
    addition to ses:ListContacts." (`Filter.AttributeFilter`). Each member of the request's body, and of a structure
    under it, is read, for each action the reference lists for the operation, not tagging, which the tag-on-create table
    checks, nor given by another reading (`given`). The action is needed where the request gives the member a value, a
    list an entry and a structure a member (`.*`), on the operation's own resources of the type the sentence names
    ("the contact list", `contact-list`), one the reference gives both the action and the operation's own (step 3.1). A
    sentence naming no such type, or an action the reference does not list for the operation, fails the generation, as
    the check would be lost; one naming another operation's action as the request's own is a shared structure's, and says
    nothing of this one. Read in botocore's model of each client the reference lists the operation for (`models` by
    client, botocore's own unless given)."""
    found: dict[str, dict[str, list[dict]]] = {}
    loaded: dict[str, dict | None] = {}
    data = None if models is not None else resolve_botocore_data(None)[0]
    for document in documents:
        namespace = document.get("Name")
        actions = {reference.get("Name"): reference for reference in document.get("Actions") or []}
        for operation in document.get("Operations") or []:
            name = operation.get("Name")
            already = {companion["action"] for companion in ((given or {}).get(namespace) or {}).get(name, [])}
            listed = {f"{service}:{each}" for service, each in _authorized_actions(namespace, operation)}
            needed: dict[tuple[str, str], list[str]] = {}
            for shapes, spec in _client_requests(namespace, operation, models, loaded, data):
                for path, documentation in _documented_members(shapes, spec["input"]["shape"]):
                    for sentence in MEMBER_ALSO_RE.finditer(_documentation_text(documentation)):
                        action = sentence["action"]
                        if sentence["own"] != f"{namespace}:{name}" or action in already:
                            continue
                        said = f"botocore's documentation of {path} of {namespace}:{name} needs {action}"
                        if action not in listed or action.split(":", 1)[0] != namespace:
                            raise ValueError(f"{said}, which the reference does not list for the operation")
                        each = action.split(":", 1)[1]
                        if _tagging(actions, each):
                            continue
                        types = [kind for kind in _own_types(actions, each, name)[1]
                                 if re.findall(r"[a-z0-9]+", kind.lower()) == sentence["words"].split()]
                        if not types:
                            raise ValueError(f"{said} on the {sentence['words']}, which is no type the reference "
                                             f"gives both it and the operation's own action")
                        needed[action, path] = types
            if needed:
                found.setdefault(namespace, {})[name] = [
                    {"action": action, "member": path, "types": types, "callerPolicyWhenChained": False}
                    for (action, path), types in sorted(needed.items())]
    return found


def _documented_members(shapes: dict, name: str, path: str = "", within: tuple[str, ...] = ()):
    """Each documented member of the body of the request shape `name` and of the structures under it, as a companion's
    member reads it, `.*` after a structure, a list or a map, with its documentation; a shape holding itself is read
    once."""
    for member, spec in sorted((shapes[name].get("members") or {}).items()):
        if spec.get("location") or spec["shape"] in within:
            continue
        held = shapes[spec["shape"]]
        at = f"{path}{member}"
        if spec.get("documentation"):
            yield at + (".*" if held["type"] in ("structure", "list", "map") else ""), spec["documentation"]
        if held["type"] == "structure":
            yield from _documented_members(shapes, spec["shape"], at + ".", (*within, name))


def kind_companions(documents: list[dict], models: dict[str, dict] | None = None,
                    given: dict[str, dict[str, list[dict]]] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions botocore's documentation of an operation (step 2.2) says it needs beside its own for the kind of
    thing it acts on: a sentence needing the operation's own action and another of its namespace for a thing whose
    words are a value of an enum one member of the request takes ("To create a data protection policy, you must have
    the logs:PutDataProtectionPolicy and logs:PutAccountPolicy permissions.", `DATA_PROTECTION_POLICY` of
    PutAccountPolicy's `policyType`). The action is needed where the request gives the member that value, where the
    operation's own is. The reference need not list it for the operation: it lists none for DescribeAccountPolicies.
    Words no enum of the request has ("facets for field index policies") name no kind, and are left unread; words two
    members' enums have fail the generation. An action another reading gives the operation (`given`) gives none. Read
    in botocore's model of each client the reference lists the operation for (`models` by client, botocore's own
    unless given)."""
    def kind(words: str) -> tuple[str, ...]:
        parts = re.findall(r"[a-z0-9]+", words.lower())
        return (*parts[:-1], re.sub(r"s$", "", re.sub(r"ies$", "y", parts[-1])))

    found: dict[str, dict[str, list[dict]]] = {}
    loaded: dict[str, dict | None] = {}
    data = None if models is not None else resolve_botocore_data(None)[0]
    for document in documents:
        namespace = document.get("Name")
        for operation in document.get("Operations") or []:
            name = operation.get("Name")
            already = {companion["action"] for companion in ((given or {}).get(namespace) or {}).get(name, [])}
            needed: set[tuple[str, str, str]] = set()
            for shapes, spec in _client_requests(namespace, operation, models, loaded, data):
                for sentence in KIND_RE.finditer(_plain(spec.get("documentation") or "")):
                    both = {sentence["first"], sentence["second"]}
                    others = both - {f"{namespace}:{name}"}
                    if len(both) != 2 or len(others) != 1:
                        continue
                    action = others.pop()
                    if action.split(":", 1)[0] != namespace or action in already:
                        continue
                    values = {(member, value)
                              for member, held in shapes[spec["input"]["shape"]].get("members", {}).items()
                              if held.get("location") is None
                              for value in shapes[held["shape"]].get("enum") or []
                              if kind(value) == kind(sentence["words"])}
                    if len(values) > 1:
                        raise ValueError(f"botocore's documentation of {namespace}:{name} needs {action} for "
                                         f"'{sentence['words']}', which more than one value of its request names: "
                                         f"{sorted(values)}")
                    needed |= {(member, value, action) for member, value in values}
            if needed:
                found.setdefault(namespace, {})[name] = [
                    {"action": action, "member": member, "values": [value], "callerPolicyWhenChained": False}
                    for member, value, action in sorted(needed)]
    return found


def option_companions(documents: list[dict], models: dict[str, dict] | None = None,
                      given: dict[str, dict[str, list[dict]]] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions botocore's documentation of an operation (step 2.2) says it needs beside its own for the options of
    its request it lists: "To use queryTexts, a metadata filter, or returnMetadata set to true with this operation, you
    must have both the s3vectors:QueryVectors and s3vectors:GetVectors permissions." (S3 Vectors' QueryVectors), "If
    you set returnData or returnMetadata to true, you must have both ..." (its ListVectors). Each option is the one
    member of the request it names, as it is or as the generators' names go (`stem`, `related`: a metadata filter is
    `filter`); the action is needed where the request gives the member, or sets it to true where the sentence says so,
    on the operation's own resources of the types the reference gives both actions (step 3.1). The reference need not
    list the action for the operation: it lists none for S3 Vectors. An option naming no member of the request, or more
    than one, and an action the reference does not have or gives none of the operation's types, fail the generation, as
    the check would be lost. An action another reading gives the operation (`given`) gives none. Read in botocore's
    model of each client the reference lists the operation for (`models` by client, botocore's own unless given)."""
    from regen_iam_request_resources import related, stem

    def named(words: str, members: dict) -> str:
        found = [member for member in members if member == words] \
            or [member for member in members if related(stem(member), stem(words))]
        if len(found) != 1:
            raise ValueError(f"botocore's documentation needs an action for '{words}', which names {found or 'none'} "
                             f"of its request's members, not one")
        return found[0]

    found: dict[str, dict[str, list[dict]]] = {}
    loaded: dict[str, dict | None] = {}
    data = None if models is not None else resolve_botocore_data(None)[0]
    for document in documents:
        namespace = document.get("Name")
        actions = {reference.get("Name"): reference for reference in document.get("Actions") or []}
        for operation in document.get("Operations") or []:
            name = operation.get("Name")
            already = {companion["action"] for companion in ((given or {}).get(namespace) or {}).get(name, [])}
            needed: set[tuple[str, str, bool]] = set()
            for shapes, spec in _client_requests(namespace, operation, models, loaded, data):
                for sentence in OPTIONS_RE.finditer(_plain(spec.get("documentation") or "")):
                    both = {sentence["first"], sentence["second"]}
                    others = both - {f"{namespace}:{name}"}
                    if len(both) != 2 or len(others) != 1:
                        continue
                    action = others.pop()
                    service, each = action.split(":", 1)
                    if service != namespace or _tagging(actions, each) or action in already:
                        continue
                    members = shapes[spec["input"]["shape"]].get("members", {})
                    for words in re.split(r" ?, (?:or )?| or ", sentence["used"] or sentence["set"]):
                        option = OPTION_RE.match(words.strip())
                        if option is None:
                            raise ValueError(f"botocore's documentation of {namespace}:{name} needs {action} for "
                                             f"'{words}', which names no option as it did")
                        needed.add((named(option["words"], members), action,
                                    bool(option["true"] or sentence["set"])))
            for member, action, flag in sorted(needed):
                _, own = _own_types(actions, action.split(":", 1)[1], name)
                if not own:
                    raise ValueError(f"botocore's documentation of {namespace}:{name} needs {action}, which the "
                                     f"reference gives none of the operation's resource types")
                found.setdefault(namespace, {}).setdefault(name, []).append(
                    {"action": action, "member": member, **({"values": ["true"]} if flag else {}), "types": own,
                     "callerPolicyWhenChained": False})
    return found


def doing_companions(documents: list[dict], models: dict[str, dict] | None = None,
                     given: dict[str, dict[str, list[dict]]] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions botocore's documentation of an operation (step 2.2) says a request of it doing something needs
    beside its own, on the thing where the request is sent: DynamoDB's UpdateTable, "To use this operation to
    disassociate a local replica, you must have the dynamodb:UpdateTable and dynamodb:DisassociateTableReplica IAM
    permissions on the local replica." The member doing it is the one member of the request, at any depth, whose own
    documentation says it is for that doing, its verb as the gerund and the same words after it ("The parameters for
    disassociating the local replica from the global table", `Disassociate` of each entry of `ReplicaUpdates`). The
    action is needed where the request gives the member a value, a list an entry and a structure a member (`.*`), on
    the operation's own resources of the types the reference gives both actions (step 3.1): what is local is where the
    request is sent. A doing no member's documentation says, or more than one, and an action the reference gives none
    of the operation's types, fail the generation, as the check would be lost. An action another reading gives the
    operation (`given`) gives none. Read in botocore's model of each client the reference lists the operation for
    (`models` by client, botocore's own unless given)."""
    found: dict[str, dict[str, list[dict]]] = {}
    loaded: dict[str, dict | None] = {}
    data = None if models is not None else resolve_botocore_data(None)[0]
    for document in documents:
        namespace = document.get("Name")
        actions = {reference.get("Name"): reference for reference in document.get("Actions") or []}
        for operation in document.get("Operations") or []:
            name = operation.get("Name")
            already = {companion["action"] for companion in ((given or {}).get(namespace) or {}).get(name, [])}
            needed: set[tuple[str, str]] = set()
            for shapes, spec in _client_requests(namespace, operation, models, loaded, data):
                for sentence in DOING_RE.finditer(_plain(spec.get("documentation") or "")):
                    both = {sentence["first"], sentence["second"]}
                    others = both - {f"{namespace}:{name}"}
                    if len(both) != 2 or len(others) != 1:
                        continue
                    action = others.pop()
                    if action.split(":", 1)[0] != namespace or _tagging(actions, action.split(":", 1)[1]) \
                            or action in already:
                        continue
                    doing = re.compile(rf"\bfor {re.escape(re.sub(r'e$', '', sentence['verb']))}ing "
                                       rf"(?:an? |the )?{re.escape(sentence['words'])}\b")
                    members = [member for member, documentation in _members_documented(shapes, spec)
                               if doing.search(_plain(documentation))]
                    if len(members) != 1:
                        raise ValueError(f"botocore's documentation of {namespace}:{name} needs {action} to "
                                         f"{sentence['verb']} {sentence['words']}, which {len(members)} members of "
                                         f"its request are documented as doing, not one")
                    needed.add((members[0], action))
            for member, action in sorted(needed):
                _, own = _own_types(actions, action.split(":", 1)[1], name)
                if not own:
                    raise ValueError(f"botocore's documentation of {namespace}:{name} needs {action}, which the "
                                     f"reference gives none of the operation's resource types")
                found.setdefault(namespace, {}).setdefault(name, []).append(
                    {"action": action, "member": member, "types": own, "callerPolicyWhenChained": False})
    return found


def _members_documented(shapes: dict, spec: dict):
    """Each documented member of the operation's request sent in its body, at its top level and in each structure under
    it, a list's entries `*` (`_request_structures`), as a companion's member reads it, `.*` after a structure, a list
    or a map, with its documentation."""
    for path, structure in [(None, shapes[spec["input"]["shape"]]), *_request_structures(shapes, spec)]:
        for member, held in (structure.get("members") or {}).items():
            if held.get("location") is None and held.get("documentation"):
                at = member if path is None else f"{path}.{member}"
                yield at + (".*" if shapes[held["shape"]]["type"] in ("structure", "list", "map") else ""), \
                    held["documentation"]


def vendored_companions(documents: list[dict], source_identity: dict | None, requests: dict | None,
                        session_tags: dict | None, page: dict | None,
                        renamed: dict[str, dict[str, str]]) -> dict[str, dict[str, list[dict]]]:
    """The companions, each from the vendored source it reads, as the file is built and as its verification checks
    it: one call for both, so no source is read by one and left out of the other."""
    return companions(documents, source_identity, requests, session_tags, merged_sources(
        "required", load_required_permissions(), load_s3_api_permissions(),
        load_required_permissions(S3TABLES_REQUIRED_PERMISSIONS),
        load_required_permissions(DYNAMODB_REQUIRED_PERMISSIONS),
        load_required_permissions(STEPFUNCTIONS_VERSION_PERMISSIONS)), load_endpoint_permissions(), page,
        load_required_together_permissions(),
        reranking=load_bedrock_permissions(BEDROCK_RERANKING_PERMISSIONS),
        scopes=load_bedrock_permissions(BEDROCK_SCOPE_PERMISSIONS),
        prompts=load_bedrock_permissions(BEDROCK_PROMPT_PERMISSIONS),
        guardrails=(load_bedrock_permissions(BEDROCK_GUARDRAIL_PERMISSIONS),
                    load_bedrock_permissions(BEDROCK_GUARDRAIL_CONDITION_KEYS)),
        apigateway=load_apigateway_source(APIGATEWAY_AUTHORIZATION),
        apigateway_roles=load_apigateway_source(APIGATEWAY_ROLES), renamed=renamed,
        refusals=load_refusals(INSTANCE_SCHEDULER_PERMISSIONS),
        data_api=load_rds_data_secret_permissions(), overrides=load_ses_override_permissions(),
        deed=load_ses_deed_permissions(), vended=load_vended_log_delivery_permissions(),
        web_acls=load_wafv2_association_permissions(),
        secret_keys=load_secretsmanager_kms_permissions(),
        global_tables=load_dynamodb_global_tables_permissions(), broker=load_iot_broker_permissions(),
        cross_account=load_secretsmanager_cross_account(),
        guide_lists=(load_guide_permissions(), load_cli_examples(),
                     json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))))


def _required_permission_companions(documents: list[dict], source: dict | None,
                                    requests: dict[str, dict[str, set[str] | dict[str, str | None]]] | None = None,
                                    page: dict | None = None, models: dict[str, dict] | None = None
                                    ) -> dict[str, dict[str, list[dict]]]:
    """The companions an API reference's required permissions give (`source`): for each clause saying an action is
    needed when the request does something ("If you use filters, you must also have secretsmanager:ListSecrets", "To add
    replica Regions, you must also have secretsmanager:ReplicateSecretToRegions"), the action, where the reference lists
    it among the operation's actions and does not mark it as tagging, which the tag-on-create table checks, with the
    member of the operation's request in botocore (`requests` by namespace, unless given the members of its request in
    botocore's model of each SDK client the reference lists it for, `models` by client unless botocore's own: Step
    Functions' `states` is botocore's `stepfunctions`) the clause's words name as the generators' names go (`stem`:
    filters is `Filters`, add replica Regions `AddReplicaRegions`). Words naming no member, or more than one, give none
    ("To create a cross-account replica secret"). A clause may name the member itself (`member`) or the header botocore
    sends it in (`header`: an S3 CreateBucket including x-amz-object-ownership sets `ObjectOwnership`) rather than
    words; with `values`, only a request setting the member to one of them needs the action ("if you set
    x-amz-bucket-object-lock-enabled to true"), with `default` a request not sending the member is taken to set it to
    that ("If this header isn't specified, COPY is the default behavior."); a member a clause names with neither, a
    boolean in each of those models, asks for the action by being set to true, as a flag does (`member_flag_companions`:
    "If you use the publish parameter of the CreateStateMachine and UpdateStateMachine API actions to publish a new
    state machine version, you also need the ALLOW permission on the PublishStateMachineVersion API action"); and with
    `source`, the action is needed on the source object a copy reads rather than on its target. Each companion names the
    header botocore sends its member in, where it does. A clause naming the member itself or its header, rather than
    words, gives its action where the reference lists the action at all, whether or not it lists it among the
    operation's: the API reference's page of the operation says the operation needs it. An action outside the
    operation's AuthorizedActions takes its own Service Reference resource types, where given. A listed action stays on
    the operation's resources. ("When set to COPY, you must have s3:GetObjectAnnotation permission on the source object
    and s3:PutObjectAnnotation permission on the destination." for a CopyObject, among whose actions the reference lists
    neither). Each action of a clause needing one on the source object is needed for what the copy carries over from its
    source (`copied`), which only the source holds: the operation's handler checks it where it reads the source.

    And from the S3 user guide's conditionally required rows (`page`, `load_s3_required`), each row whose words name
    one member of the operation's request likewise ("the object access control list (ACL)" is `ACL`), with each of its
    actions, where the API reference's clauses give the operation no companion of that action: theirs name the values
    a member needs, which the row does not ("if you set the ACL to private ... only the s3:CreateBucket permission is
    required")."""
    if not source and not page:
        return {}
    from regen_iam_request_resources import stem
    found: dict[str, dict[str, list[dict]]] = {}
    loaded: dict[str, dict | None] = {}
    botocore: list[Path] = []

    def client_requests(namespace: str, operation: dict) -> list[tuple[dict, dict]]:
        if models is None and not botocore:
            botocore.append(resolve_botocore_data(None)[0])
        return _client_requests(namespace, operation, models, loaded, None if models is not None else botocore[0])

    for document in documents:
        namespace = document.get("Name")
        operations = {operation.get("Name"): operation for operation in document.get("Operations") or []}
        actions = {reference.get("Name"): reference for reference in document.get("Actions") or []}
        clauses = [(entry["operation"], permission, any(each.get("source") for each in entry["permissions"]))
                   for entry in (source or {}).get("required", [])
                   for permission in entry["permissions"] if {"when", "member", "header"} & set(permission)
                   and permission["action"].split(":", 1)[0] == namespace]
        rows = [(name, {"action": action, "when": row["when"]}, False) for name, entry in (page or {}).items()
                if namespace == "s3" for row in entry.get("conditional", []) if "when" in row
                for action in row["actions"] if action.split(":", 1)[0] == namespace]
        if not clauses and not rows:
            continue
        members = (requests or {}).get(namespace)
        given: set[tuple[str, str]] = set()
        for index, (name, permission, copied) in enumerate(clauses + rows):
            operation = operations.get(name)
            if operation is None or index >= len(clauses) and (name, permission["action"]) in given:
                continue
            authorized = {f"{service}:{each}" for service, each in _authorized_actions(namespace, operation)}
            reference = actions.get(permission["action"].split(":", 1)[1]) or {}
            tagging = (reference.get("Annotations") or {}).get("Properties", {}).get("IsTaggingOnly") is True
            requested = members.get(name, set()) if members is not None else {
                member: held.get("locationName") if held.get("location") == "header" else None
                for shapes, spec in client_requests(namespace, operation)
                for member, held in shapes[spec["input"]["shape"]].get("members", {}).items()}
            if "member" in permission:
                named = [permission["member"]] if permission["member"] in requested else []
            elif "header" in permission:
                named = [member for member in sorted(requested)
                         if _header(requested, member).get("header") == permission["header"]]
            else:
                named = [member for member in sorted(requested) if stem(member) == stem(permission["when"])]
            exact = "member" in permission or "header" in permission
            if (permission["action"] not in authorized and not (exact and reference)) or tagging or len(named) != 1:
                continue
            types = [] if permission["action"] in authorized else sorted(
                {resource["Name"] for resource in reference.get("Resources") or []})
            held = [shapes.get((shapes[spec["input"]["shape"]].get("members", {}).get(named[0]) or {}).get("shape"), {})
                    for shapes, spec in client_requests(namespace, operation)] \
                if "member" in permission and not {"values", "default"} & set(permission) else []
            flag = bool(held) and all(shape.get("type") == "boolean" for shape in held)
            given.add((name, permission["action"]))
            found.setdefault(namespace, {}).setdefault(name, []).append(
                {"action": permission["action"], "member": named[0], **_header(requested, named[0]),
                 **({"types": types} if types else {}),
                 **({"values": permission["values"]} if "values" in permission
                    else {"values": ["true"]} if flag else {}),
                 **({"default": permission["default"]} if "default" in permission else {}),
                 **({"source": True} if permission.get("source") else {}),
                 **({"copied": True} if copied else {}), "callerPolicyWhenChained": False})
    return found


def per_entry_actions(documents: list[dict], required: dict | None) -> dict[str, dict[str, list[dict]]]:
    """The actions an operation needs on each entry it reads, from an API reference's required permissions
    (`required`, `load_required_permissions`): for each clause saying an action is needed for each thing ("you must
    have secretsmanager:GetSecretValue for each secret"), the action, where the reference lists it among the
    operation's actions, with the one of its resource types the clause's words name as the generators' names go
    (`stem`: secret is `Secret`). The operation's handler checks it on each entry, as BatchGetSecretValue does on each
    secret it reads, and answers a denial in that entry's error. Words naming no type of the action, or more than
    one, give none."""
    if not required:
        return {}
    from regen_iam_request_resources import stem
    found: dict[str, dict[str, list[dict]]] = {}
    for document in documents:
        namespace = document.get("Name")
        operations = {operation.get("Name"): operation for operation in document.get("Operations") or []}
        actions = {reference.get("Name"): reference for reference in document.get("Actions") or []}
        for entry in required["required"]:
            operation = operations.get(entry["operation"])
            clauses = [permission for permission in entry["permissions"]
                       if "each" in permission and permission["action"].split(":", 1)[0] == namespace]
            if operation is None or not clauses:
                continue
            authorized = {f"{service}:{name}" for service, name in _authorized_actions(namespace, operation)}
            for permission in clauses:
                reference = actions.get(permission["action"].split(":", 1)[1]) or {}
                kinds = [resource.get("Name") for resource in reference.get("Resources") or []
                         if stem(resource.get("Name", "")) == stem(permission["each"])]
                if permission["action"] not in authorized or len(kinds) != 1:
                    continue
                found.setdefault(namespace, {}).setdefault(entry["operation"], []).append(
                    {"action": permission["action"], "type": kinds[0]})
    return {namespace: dict(sorted(operations.items())) for namespace, operations in sorted(found.items())}


def tagging_api_per_entry(documents: list[dict], permissions: dict | None,
                          models: dict[str, dict] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The action each Resource Groups Tagging API write needs on each resource it names, beside its own: the tagging
    permission of the service that owns the resource, as the vendored minimum permissions say ("In addition to the
    tag:TagResources permission required by this operation, you must also have the tagging permission defined by the
    service that created the resource", `permissions`, `load_tagging_api_permissions`). The action varies with the
    resource, so the entry names none: it names the side of src/main/resources/aws/iam-tagging-api-actions.json the
    handler reads for each resource's type (`byResourceType`), and the handler answers a denial in that resource's entry
    of `FailedResourcesMap`. Beside it stand the request's members in botocore's model (`tagging_api_members`), which
    give the side: tags to add are the tag side's, keys of tags to remove the untag side's. None without the document of
    the pages' own namespace. A page whose operation the document does not list, or does not link to the action the page
    gives as its own (`AuthorizedActions`), stops the generator."""
    if not permissions:
        return {}
    own = fetch_tagging_api_permissions.own_namespace(permissions)
    document = next((each for each in documents if each.get("Name") == own), None)
    if document is None:
        return {}
    listed = {operation.get("Name"): operation for operation in document.get("Operations") or []}
    found: dict[str, list[dict]] = {}
    for entry in permissions["operations"]:
        operation = listed.get(entry["operation"])
        if operation is None or tuple(entry["action"].split(":", 1)) not in _authorized_actions(own, operation):
            raise ValueError(f"the Service Reference does not authorize {entry['operation']} by {entry['action']}, "
                             f"which its page gives as its own permission")
        clients = _sdk_clients(own, operation)
        if len(clients) != 1:
            raise ValueError(f"{own}:{entry['operation']} is listed for the SDK clients {sorted(clients)}, not for "
                             f"one, so which model gives its request's members is not known")
        members = tagging_api_members(_client_model(next(iter(clients)), models), entry["operation"])
        side = next(side for kind, side in fetch_tagging_api_permissions.SIDE_OF.items() if kind in members)
        found[entry["operation"]] = [{"byResourceType": side, **members}]
    return {own: dict(sorted(found.items()))}


def tagging_api_members(model: dict, operation: str) -> dict[str, str]:
    """The members a Resource Groups Tagging API write's request gives in botocore's `model`: `resources`, the list of
    the resources it writes, whose elements are of the shape its response's map of failed ones is keyed by, and `tags`,
    the map of the tags it writes, or `tagKeys`, the list of the keys it removes, as the tag-on-create generator finds
    either in any request."""
    from regen_iam_tag_on_create import tag_key_members, tag_members
    shapes, spec = model["shapes"], model["operations"][operation]
    answered = [shapes[member["shape"]] for member in shapes[spec["output"]["shape"]]["members"].values()]
    keyed = {shape["key"]["shape"] for shape in answered if shape["type"] == "map"}
    requested = {name: shapes[member["shape"]] for name, member in shapes[spec["input"]["shape"]]["members"].items()}
    named = {"resources": [name for name, shape in requested.items()
                           if shape["type"] == "list" and shape["member"]["shape"] in keyed],
             "tags": [member["member"].removesuffix("{}") for member in tag_members(model, operation)[0]],
             "tagKeys": [name for name, _ in tag_key_members(model, operation)]}
    if len(named["resources"]) != 1 or len(named["tags"]) + len(named["tagKeys"]) != 1 \
            or not {name for names in named.values() for name in names} <= set(requested):
        raise ValueError(f"botocore's model gives {operation} no one list of resources and one map of tags or list of "
                         f"tag keys: {named}")
    return {kind: names[0] for kind, names in named.items() if names}


def s3_body_members(data: Path | None = None) -> dict[str, list[tuple[str, str]]]:
    """The members of each S3 operation's request body in botocore's model, as `Outer.List[].Member` paths with the
    shape each holds, as the request resources generator reads a body (`_body_members`), from the botocore
    `regen_rest_routes` reads unless `data` names one."""
    from regen_iam_request_resources import _body_members
    model = load_model(latest_model_dir(data or resolve_botocore_data(None)[0], "s3"))
    return {operation: _body_members(model, spec["input"]["shape"])
            for operation, spec in model["operations"].items() if "input" in spec}


def s3_required_members(data: Path | None = None) -> dict[str, dict[str, list[str]]]:
    """The query parameters and headers of the members each S3 operation's request requires in botocore's model, as
    the REST routes generator reads them (`required_members`), from the botocore `regen_rest_routes` reads unless
    `data` names one."""
    from regen_rest_routes import required_members
    model = load_model(latest_model_dir(data or resolve_botocore_data(None)[0], "s3"))
    return {operation: required_members(model, operation) for operation in model["operations"]}


def _checked_as(namespace: str, operation: str, renamed: dict[str, dict[str, str]],
                choices: dict[str, dict]) -> set[str]:
    """The actions an operation is checked as: both sides of its version choice (`choices`), else the one the file
    renames it to (`renamed`), else its own name."""
    choice = choices.get(operation)
    if choice is not None:
        return {choice["without"].lower(), choice["with"].lower()}
    return {renamed.get(namespace, {}).get(operation, f"{namespace}:{operation}").lower()}


def preconditions(documents: list[dict], source: dict | None, page: dict | None,
                  renamed: dict[str, dict[str, str]], headers: dict[str, dict[str, str | None]] | None = None,
                  bodies: dict[str, list[tuple[str, str]]] | None = None,
                  requires: dict[str, dict[str, list[str]]] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The actions a request setting a precondition needs beside its operation's own, from the S3 user guide's pages on
    conditional requests (`source`, `load_s3_conditional_requests`): for each operation a sentence's header and value
    are listed for, each of the sentence's actions the operation is not checked as ("To perform conditional writes with
    an HTTP If-Match header you must have the s3:PutObject and s3:GetObject permissions": PutObject, checked as
    s3:PutObject, needs s3:GetObject). The operation is checked as its version choice's actions (the S3 user guide's,
    `page`, `s3_version_choices`), the one the file renames it to (`renamed`) or its own name, one of which the sentence
    must name.

    Each is read where the request carries the header: botocore's member sent in it (`headers`, `request_members`), or,
    for an operation the page says carries its precondition in an element of each entry of its body, that member of
    botocore's list (`bodies`, `s3_body_members`), whose path names the entries (`Delete.Objects`). A sentence naming
    the header with no value, or with the object's `ETag`, takes every value but those the header's other sentences
    for the operation name (`except`): "To perform conditional deletes with If-Match:*, you must have s3:DeleteObject
    permissions", so an If-Match of `*` needs no s3:GetObject. Each carries the query parameters and headers of the
    members botocore says the operation's request requires (`requires`, `s3_required_members`), as a route several
    operations share is told apart by: a request carrying none of them is not the operation, as a POST naming no upload
    completes none. An operation checked as none of a sentence's actions, carrying its header nowhere, or needing more
    with a value named alone, fails the generation, as do references including S3's with no pages to read."""
    if not any(document.get("Name") == "s3" for document in documents):
        return {}
    if not source:
        raise ValueError("the S3 user guide's pages on conditional requests are not vendored, so a conditional request "
                         "would need nothing beside its operation's own action")
    headers = request_members("s3") if headers is None else headers
    bodies = s3_body_members() if bodies is None else bodies
    requires = s3_required_members() if requires is None else requires
    listed = {f"{document['Name']}:{action['Name']}".lower(): f"{document['Name']}:{action['Name']}"
              for document in documents for action in document.get("Actions") or [] if isinstance(action, dict)}
    choices = s3_version_choices(page or {})
    elements = {entry["operation"]: entry["element"] for entry in source.get("elements", [])}
    found: dict[str, dict[str, list[dict]]] = {}
    for condition in source["conditions"]:
        namespaces = {action.split(":", 1)[0] for action in condition["actions"]}
        if namespaces != {"s3"}:
            raise ValueError(f"the S3 user guide's sentence names actions outside s3: {condition['sentence']}")
        for operation in condition["operations"]:
            own = _checked_as("s3", operation, renamed, choices)
            if not own & {action.lower() for action in condition["actions"]}:
                raise ValueError(f"s3:{operation} is checked as {sorted(own)}, none of what the S3 user guide's "
                                 f"sentence names: {condition['sentence']}")
            needed = [action for action in condition["actions"] if action.lower() not in own]
            if not needed:
                continue
            value = condition.get("value")
            if value not in (None, "ETag"):
                raise ValueError(f"s3:{operation} needs {needed} for {condition['header']} {value} alone, which the "
                                 f"file cannot say: {condition['sentence']}")
            unknown = [action for action in needed if action.lower() not in listed]
            if unknown:
                raise ValueError(f"the S3 user guide names {unknown}, which the reference does not list")
            exempt = sorted({other["value"] for other in source["conditions"]
                             if other["header"] == condition["header"] and operation in other["operations"]
                             and other.get("value") not in (None, "ETag")})
            sent = [(member, header) for member, header in headers.get(operation, {}).items()
                    if header and header.lower() == condition["header"].lower()]
            if len(sent) == 1:
                carried = {"member": sent[0][0], "header": sent[0][1]}
            elif operation in elements:
                paths = [path for path, _ in bodies.get(operation, []) if path.endswith("[]." + elements[operation])]
                if len(paths) != 1:
                    raise ValueError(f"botocore gives s3:{operation} {len(paths)} entries' {elements[operation]}, "
                                     f"which the S3 user guide says it carries its precondition in")
                entries, member = paths[0].rsplit("[].", 1)
                carried = {"member": member, "entries": entries}
            else:
                raise ValueError(f"botocore gives s3:{operation} no {condition['header']} header nor an element the "
                                 f"S3 user guide names: {condition['sentence']}")
            required = requires.get(operation) or {}
            for action in needed:
                found.setdefault("s3", {}).setdefault(operation, []).append(
                    {"action": listed[action.lower()], **carried, **({"except": exempt} if exempt else {}),
                     **({"requires": required} if required else {})})
    return {namespace: dict(sorted(operations.items())) for namespace, operations in sorted(found.items())}


def s3_per_entry(documents: list[dict], page: dict | None, versioned: dict[str, dict[str, dict]],
                 bodies: dict[str, list[tuple[str, str]]] | None = None) -> dict[str, dict[str, list[dict]]]:
    """The action an S3 operation needs on each entry of its body, for one the S3 user guide gives a version choice
    (`page`, `s3_version_choices`) that its request names in each entry rather than in its query (`versioned`):
    DeleteObjects names each object it deletes, with its version, in `Delete.Objects[]`, so each entry is
    s3:DeleteObject, or s3:DeleteObjectVersion where it names a `VersionId`. The entry's member is the one of
    botocore's list named as the choice's parameter (`bodies`, `s3_body_members`), and the type the one of the action's
    whose name and `Key` name the shape of the entry's key (`ObjectKey`, an object), as the request resources
    generator reads such a body (`body_only_identifiers`). An entry with no such key, or one naming several types,
    fails the generation."""
    if not any(document.get("Name") == "s3" for document in documents):
        return {}
    from regen_iam_request_resources import stem
    bodies = s3_body_members() if bodies is None else bodies
    types = {action["Name"]: [resource["Name"] for resource in action.get("Resources") or []]
             for document in documents if document.get("Name") == "s3" for action in document.get("Actions") or []}
    found: dict[str, dict[str, list[dict]]] = {}
    for operation, choice in s3_version_choices(page or {}).items():
        if operation in versioned.get("s3", {}):
            continue
        paths = bodies.get(operation, [])
        named = [path for path, _ in paths if "[]." in path
                 and path.rsplit("[].", 1)[1].lower() == choice["parameter"].lower()]
        if not named:
            continue
        if len(named) != 1:
            raise ValueError(f"botocore gives s3:{operation} {len(named)} entries naming {choice['parameter']}")
        entries, member = named[0].rsplit("[].", 1)
        keys = [shape for path, shape in paths if path.startswith(entries + "[].")
                and "." not in path[len(entries) + 3:]]
        kinds = [kind for kind in types.get(choice["without"].split(":", 1)[1], [])
                 if any(stem(shape) == stem(kind) + "key" for shape in keys)]
        if len(kinds) != 1:
            raise ValueError(f"s3:{operation}'s entries name {len(kinds)} types of {choice['without']} by their key")
        found.setdefault("s3", {})[operation] = [
            {"action": choice["without"], "type": kinds[0], "versioned": {"member": member, "with": choice["with"]}}]
    return found


def _session_tag_companions(documents: list[dict], page: dict | None) -> dict[str, dict[str, list[dict]]]:
    """The session tag companions of `companions`: an operation the page names the attribute or claim of needs the
    page's action where the reference's action of the operation's name takes a key of the page's request key, and
    the namespace publishes the action. The key is the reference's spelling (`aws:RequestTag/${TagKey}`), and the key
    the session's requests carry the tags as takes the same placeholder."""
    if not page or not page["permission"].get("identityProvider"):
        return {}
    action = page["permission"]["action"]
    namespace, name = action.split(":", 1)
    found = {}
    for document in documents:
        if document.get("Name") != namespace:
            continue
        actions = {reference.get("Name"): reference for reference in document.get("Actions") or []}
        if name not in actions:
            continue
        for entry in page["federated"]:
            reference = actions.get(entry["operation"])
            keys = [key for key in (reference or {}).get("ActionConditionKeys") or []
                    if key.startswith(page["requestKey"]["key"] + "/")]
            if len(keys) != 1:
                continue
            placeholder = keys[0][len(page["requestKey"]["key"]):]
            source = {"attribute": entry["attribute"]} if "attribute" in entry else {"claim": entry["claim"]}
            found.setdefault(namespace, {}).setdefault(entry["operation"], []).append(
                {"action": action, **source, "key": keys[0], "carried": page["sessionKey"]["key"] + placeholder,
                 "callerPolicyWhenChained": False})
    return found


def vendored_sections(documents: list[dict], page: dict | None, models: dict | None,
                      query: dict[str, list[str]] | None, renamed: dict[str, dict[str, str]],
                      versions: dict | None = None) -> dict[str, dict]:
    """The `authorizedByModel`, `versioned` and `spellings` sections, given the operations `authorized_actions` renames
    (`renamed`), whose spellings the renames already give, and the S3 API reference's sentences on what each choice of
    version needs (`versions`, `load_s3_api_permissions`)."""
    _, by_model, versioned = s3_sections(documents, page, models, query)
    return {
        "authorizedByModel": _merged_by_model(by_model, namesake_by_model(documents, set(models or {}))),
        "versioned": versioned_together(versioned, versions),
        "spellings": {namespace: {operation: action for operation, action in operations.items()
                                  if operation not in renamed.get(namespace, {})}
                      for namespace, operations in spellings(documents).items()},
    }


def build(documents: list[dict], provenance: str, routed: list[str],
          methods: dict[str, dict[str, list[str]]] | None = None, page: dict | None = None,
          models: dict | None = None, query: dict[str, list[str]] | None = None,
          source_identity: dict | None = None, requests: dict[str, dict[str, set[str]]] | None = None,
          session_tags: dict | None = None, scopes: dict[str, str] | None = None) -> dict:
    """The vendored document; `page` is the S3 user guide's operations (`load_s3_required`), `models` the vendored
    routes' models, `query` botocore's S3 query parameters (`s3_query_parameters`, unless given), `source_identity`
    the IAM user guide's page on source identity (`load_source_identity`), `requests` botocore's request members
    (`request_members`, unless given), `session_tags` its page on session tags (`load_session_tags`) and `scopes` the
    namespace of each name that is none (`scope_namespaces`, unless given)."""
    if query is None and any(document.get("Name") == "s3" for document in documents):
        query = s3_query_parameters()
    renamed = with_endpoint_operations(authorized_actions(documents, page, models, query), documents,
                                       load_endpoint_permissions())
    sections = vendored_sections(documents, page, models, query, renamed, load_s3_api_permissions())
    cognito_guide = load_cognito_guide()
    post_object_permissions = load_s3_post_object_permissions()
    post = post_object(documents, post_object_permissions)
    post_fields = post_object_fields(documents, post_object_permissions)
    post_form_fields = post_object_form_fields(post_object_permissions)
    post_tagging_field = post_object_tagging_field(post_object_permissions)
    post_tagging_header = post_object_tagging_header(post_object_permissions)
    grants = acl_grants(documents, post_object_permissions)
    held = held_forwarded(documents)
    roles = _with_roles(created_roles(documents, load_dynamodb_led_pages()),
                        replica_created_roles(documents, load_dynamodb_global_tables_permissions(),
                                              load_service_linked_roles()))
    forwarded_uses = all_forwarded(documents, page, load_stepfunctions_kms_permissions(), load_ssm_kms_permissions(),
                                   load_aps_kms_permissions())
    run_requests = caller_run_requests(documents, load_dynamodb_bulk_access())
    return {
        "_source": {
            "generator": "tools/aws/regen_iam_authorized_actions.py",
            "reference": provenance,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "make iam-authorized-actions-verify checks every entry against AWS.",
        },
        "authorizedActions": renamed,
        "actionsWithoutResourceTypes": actions_without_resource_types(documents, routed),
        "authorizedByMethod": authorized_by_method(documents, methods or {}, renamed),
        **sections,
        "companions": vendored_companions(documents, source_identity, requests, session_tags, page, renamed),
        "perEntry": _merged_namespaces(per_entry_actions(documents, load_required_permissions()),
                                       s3_per_entry(documents, page, sections["versioned"]),
                                       tagging_api_per_entry(documents, load_tagging_api_permissions())),
        "preconditions": preconditions(documents, load_s3_conditional_requests(), page, renamed),
        "returnedOnlyIf": returned_only_if(documents, merged_sources(
            "returnedOnlyIf", load_response_permissions(), load_s3_api_permissions()), page=page),
        "conditionallyRequired": conditionally_required(documents, page),
        "governanceBypass": governance_bypass(documents, page, load_s3_api_permissions()),
        "missingObject": missing_object(documents, load_s3_api_permissions()),
        "copySource": copy_source(documents, page, load_vendored_operation_sources()),
        "ownerAccount": owner_account(documents),
        "anonymousRefused": anonymous_refused(documents),
        "defaultKmsKey": default_kms_key(),
        "settingHeaders": setting_headers(documents, page, load_s3_api_permissions(),
                                          conditionally_required(documents, page)),
        "forwarded": forwarded_uses,
        "heldForwarded": held,
        "createdRoles": roles,
        "stackProperties": stack_properties(documents),
        "secretReferences": secret_references(documents, load_ssm_secret_references()),
        "withoutPermissions": without_permissions(documents),
        "neededOn": needed_on(documents),
        **({"postObject": post} if post else {}),
        **({"postObjectFields": post_fields} if post_fields else {}),
        **({"postObjectFormFields": post_form_fields} if post_form_fields else {}),
        **({"postObjectTaggingField": post_tagging_field} if post_tagging_field else {}),
        **({"postObjectTaggingHeader": post_tagging_header} if post_tagging_header else {}),
        **({"aclGrants": grants} if grants else {}),
        "serviceGrants": service_grants(documents, load_service_principal_grants()),
        "serviceShapeGrants": service_shape_grants(documents, load_service_principal_grants()),
        "serviceOperationGrants": service_operation_grants(documents, load_service_principal_grants()),
        "topicKeyGrants": topic_key_grants(documents, load_service_principal_grants()),
        "serviceRoleGrants": service_role_grants(documents, load_service_principal_grants()),
        "regionalServicePrincipals": regional_service_principals(load_service_principal_grants(), load_partitions()),
        "optInServicePrincipals": opt_in_service_principals(load_service_principal_grants(), load_partitions()),
        "guideRoleGrants": guide_role_grants(documents, load_service_principal_grants()),
        "integrationGrants": integration_grants(documents, load_amplifygen3_integration_permissions()),
        "serviceKeyUses": aps_service_key_uses(documents, load_aps_kms_permissions()),
        "crossAccountReplication": cross_account_replication(documents, load_secretsmanager_cross_account())[1],
        "resourceRequests": resource_requests(documents, load_service_principal_grants()),
        "roleChains": role_chains(documents, load_service_principal_grants()),
        "loadBalancerLogDelivery": load_balancer_log_delivery(documents, load_elbv2_access_log_delivery(),
                                                              load_partitions()),
        "vectorBucketLogDelivery": vector_bucket_log_delivery(documents, load_s3vectors_server_logs()),
        "cognitoSesSenders": cognito_ses_senders(documents, load_cognito_ses_senders(), load_partitions()),
        "subscriberDelivery": subscriber_delivery(documents, load_eventbridgev2_target_permissions(), renamed),
        "deliveryRoleSession": delivery_role_session(load_mwaa_serverless_guide()),
        "schemaRegistryReads": schema_registry_reads(documents, load_eventbridgev2_target_permissions()),
        "ruleTargets": rule_targets(documents, load_eventbridge_rule_target_permissions(),
                                    load_eventbridge_dead_letter_codes(), renamed),
        "executionRole": execution_role(documents, load_stepfunctions_kms_permissions()),
        "stepFunctionsTasks": stepfunctions_tasks(documents, load_stepfunctions_task_permissions()),
        "webIdentityClaims": web_identity_claims(load_web_identity_claims()),
        "sharedOidcProviders": shared_oidc_providers(load_shared_oidc_providers()),
        "guestSessionPolicy": guest_session_policy(cognito_guide["guestSessionPolicy"]),
        "identitySessions": identity_sessions(documents, cognito_guide),
        "roleSessions": role_sessions(documents, load_rolesanywhere_guide(), requests=requests),
        "policyLockouts": policy_lockouts(documents, load_dsql_guide(), requests=requests),
        "serviceRoleNotifications": service_role_notifications(documents, load_managed_policy_documents(),
                                                               load_autoscaling_guide()),
        "getStackOutputRole": get_stack_output_role(documents, load_cfn_template_reference()),
        "codePackageReads": code_package_reads(sections["versioned"], load_lambda_permissions()),
        "dataSourceRoleActions": data_source_role_actions(documents, appsync=load_appsync_guide()),
        "secretReaders": secret_readers(documents, load_secret_reader_policies()),
        "resourceGrants": resource_grants(documents, quicksight=load_quicksight_guide()),
        "integrationInvokePaths": integration_invoke_paths(models or {}, load_apigateway_guide()),
        "topicPublishActions": topic_publish_actions(documents, renamed),
        "scheduledActionTargets": scheduled_action_targets(documents),
        "sharingPolicyActions": sharing_policy_actions(documents),
        "webIdentitySession": web_identity_session(load_web_identity_session()),
        "functionUrlInvocation": function_url_invocation(documents, load_function_url_permissions()),
        "executeApiInvocation": execute_api_invocation(documents, load_execute_api_permissions()),
        "eventSourceMappingRoleActions": event_source_mapping_role_actions(
            documents, load_sqs_mapping_permissions(), load_managed_policy_documents()),
        "onFailureDestinationRoleActions": on_failure_destination_role_actions(
            documents, load_sqs_mapping_permissions()),
        "callerRunRequests": run_requests,
        "callerRunChecks": caller_run_checks(documents, load_dynamodb_bulk_access(), held,
                                             load_dynamodb_bulk_failure_codes(), run_requests=run_requests,
                                             forwarded_uses=forwarded_uses),
        "callerRequests": {**caller_requests(documents, load_dynamodb_caller_policies()),
                           **vector_bucket_logging_requests(documents, load_s3vectors_server_logs())},
        "exporterGrants": exporter_grants(documents, load_aps_kafka_exporter_access()),
        "clusterPolicyRefusals": cluster_policy_refusals(documents, load_aps_kafka_exporter_access()),
        "resourcePolicyActions": resource_policy_actions(
            documents, load_bedrock_permissions(BEDROCK_GUARDRAIL_POLICIES)),
        "brokerActions": broker_actions(documents, load_iot_broker_permissions()),
        "graphqlInvocation": graphql_invocation(documents, load_appsync_graphql_permissions()),
        "credentialOperations": credential_operations(documents),
        "clientActions": client_actions(documents),
        "authTokens": auth_tokens(documents, load_auth_token_permissions()),
        "bearerTokens": bearer_tokens(documents, load_bearer_token_permissions()),
        "packageEndpoints": package_endpoints(documents, load_codeartifact_permissions()),
        "scopeNamespaces": scope_namespaces(documents) if scopes is None else scopes,
    }


def _forwarded_context_holds(context) -> bool:
    """Whether a forwarded request's context is the member carrying it, its pair's key, and the ARN that pair holds: the
    resource's the operation acts on (`resource`), or S3's without an S3 Bucket Key and with one, and whether the pairs
    the request provides go beside it."""
    if not isinstance(context, dict) or not {"member", "key", "arn"} <= set(context) \
            or re.fullmatch(r"[A-Z][A-Za-z]+", str(context["member"])) is None \
            or re.fullmatch(r"[a-z0-9]+(?::[A-Za-z0-9]+)+|[A-Z][A-Za-z0-9_]*", str(context["key"])) is None:
        return False
    if context["arn"] == "resource":
        return set(context) == {"member", "key", "arn"}
    return set(context) - {"provided"} == {"member", "key", "arn", "bucketKeyArn"} \
        and context["arn"] in ("object", "bucket") and context["bucketKeyArn"] in ("object", "bucket") \
        and context.get("provided", True) is True


def _forwarded_unnamed_holds(unnamed) -> bool:
    """Whether what a forwarded request naming no resource takes is the path of the boolean member taking it and the
    alias it is found under."""
    return isinstance(unnamed, dict) and set(unnamed) == {"when", "resource"} \
        and MEMBER_PATH_RE.match(str(unnamed["when"])) is not None \
        and re.fullmatch(r"alias/[A-Za-z0-9/_-]+", str(unnamed["resource"])) is not None


def _held_key_manager_holds(manager) -> bool:
    """Whether a held forwarded request's key manager is the member of a key's record and the value it is made for."""
    return isinstance(manager, dict) and set(manager) == {"member", "value"} \
        and re.fullmatch(r"[A-Z][A-Za-z]+", str(manager["member"])) is not None \
        and re.fullmatch(r"[A-Z][A-Z_]*", str(manager["value"])) is not None


def _refusals_hold(refusals) -> bool:
    """Whether a held forwarded request's refusals name the operation's error for access denied, and for any other of
    the called service's."""
    return isinstance(refusals, dict) and "AccessDeniedException" in refusals \
        and all(re.fullmatch(r"[A-Z][A-Za-z]+", str(name)) is not None for each in refusals.items() for name in each)


def _held_context_holds(context) -> bool:
    """Whether a held forwarded request's context is the member carrying it and each pair's key with the variable of
    the ARN of the type holding the key whose value it holds."""
    return isinstance(context, dict) and set(context) == {"member", "pairs"} \
        and re.fullmatch(r"[A-Z][A-Za-z]+", str(context["member"])) is not None \
        and isinstance(context["pairs"], dict) and bool(context["pairs"]) \
        and all(re.fullmatch(r"[a-z0-9-]+:[a-z0-9-]+:[A-Za-z]+", str(key)) is not None
                and re.fullmatch(r"[A-Z][A-Za-z]+", str(value)) is not None for key, value in context["pairs"].items())


def _companion_forwarded_holds(action: str, use) -> bool:
    """Whether the request a companion's `action` makes to another service as its caller is another namespace's action
    on a type, its `ViaService` key, the endpoint it comes through, the member of the record of what the companion is
    checked on naming what it acts on (`held`), and the context it sends."""
    return isinstance(use, dict) and {"action", "type", "endpoint", "held"} <= set(use) \
        and set(use) <= {"action", "type", "viaService", "endpoint", "held", "context"} \
        and bool(ACTION_RE.match(str(use["action"]))) \
        and str(use["action"]).split(":", 1)[0] != action.split(":", 1)[0] \
        and bool(HEADER_NAME_RE.match(str(use["type"]))) and bool(HEADER_NAME_RE.match(str(use["endpoint"]))) \
        and bool(NAME_RE.match(str(use["held"]))) \
        and use.get("viaService", "") in ("", str(use["action"]).split(":", 1)[0] + ":ViaService") \
        and ("context" not in use or _forwarded_context_holds(use["context"]))


def _forwarded_request_holds(request) -> bool:
    """Whether the members a forwarded request sends are each a member's name with a name, a list of names, or a
    structure whose members each hold pairs of names (a grant's encryption context constraint)."""
    return isinstance(request, dict) and bool(request) and all(
        NAME_RE.match(str(member)) is not None
        and (isinstance(value, str) and value or isinstance(value, list) and value
             and all(isinstance(each, str) and each for each in value)
             or isinstance(value, dict) and value and all(
                 NAME_RE.match(str(inner)) is not None and isinstance(pairs, dict) and pairs
                 and all(isinstance(key, str) and key and isinstance(each, str) and each
                         for key, each in pairs.items())
                 for inner, pairs in value.items()))
        for member, value in request.items())


def _forwarded_when_holds(when) -> bool:
    """Whether what a forwarded request is made for alone is one boolean member of the operation's request and the
    value it takes."""
    return isinstance(when, dict) and set(when) == {"member", "value"} \
        and NAME_RE.match(str(when["member"])) is not None and isinstance(when["value"], bool)


def _forwarded_unless_holds(unless) -> bool:
    """Whether what leaves a forwarded request out, or what the resource the operation writes holds for one made for
    it alone, is one member of the operation's request and the value it takes."""
    return isinstance(unless, dict) and set(unless) == {"member", "value"} \
        and NAME_RE.match(str(unless["member"])) is not None and isinstance(unless["value"], str) \
        and bool(unless["value"])


def render(document: dict) -> str:
    return json.dumps(document, indent=2) + "\n"


def _valid_requires(requires: object) -> bool:
    """Whether `requires` names, as `required_members` does, the query parameters and headers a request must carry, at
    least one of either."""
    names = {"query": re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$"), "headers": HEADER_NAME_RE}
    return isinstance(requires, dict) and bool(requires) and set(requires) <= set(names) and all(
        isinstance(listed, list) and listed and all(isinstance(name, str) and names[kind].match(name)
                                                    for name in listed)
        for kind, listed in requires.items())


@functools.lru_cache(maxsize=1)
def _table_types(source: Path) -> dict[str, frozenset[str]]:
    table = json.loads(source.read_text(encoding="utf-8"))
    return {namespace: frozenset(kinds) for namespace, kinds in table["arnFormats"].items()}


def resource_types(documents: list[dict] | None = None,
                   source: Path = REQUEST_RESOURCES) -> dict[str, frozenset[str]]:
    """The resource types of each namespace: the Service Reference's (`documents`), or, without it, those the request
    resources table (`source`) gives an ARN format, which it reads from the reference."""
    if documents is None:
        return _table_types(source)
    return {document.get("Name"): frozenset(resource.get("Name") for resource in document.get("Resources") or [])
            for document in documents}


def validate(document: dict, routed: list[str], methods: dict[str, dict[str, list[str]]] | None = None,
             types: dict[str, frozenset[str]] | None = None) -> list[str]:
    """Problems that make the vendored file unusable, rather than merely out of date. With the routed scopes'
    route methods, an operation authorized by method must be one of their operations. A companion of another
    namespace's action is checked on that namespace's resource types (`types`, `resource_types` unless given)."""
    problems = _unscoped_problems(document.get("actionsWithoutResourceTypes"), routed)
    namespaces = document.get("authorizedActions")
    if not isinstance(namespaces, dict) or not namespaces:
        return ["authorizedActions is missing or empty"]
    problems += _by_method_problems(document.get("authorizedByMethod"), routed, methods, namespaces)
    if list(namespaces) != sorted(namespaces):
        problems.append("authorizedActions is not sorted by namespace")
    for namespace, operations in namespaces.items():
        if not NAMESPACE_RE.match(namespace):
            problems.append(f"{namespace!r} is not usable as an IAM namespace")
        if not isinstance(operations, dict) or not operations:
            problems.append(f"{namespace!r} carries no operations")
            continue
        if list(operations) != sorted(operations):
            problems.append(f"{namespace!r} lists its operations out of order")
        for operation, action in operations.items():
            if not NAME_RE.match(operation):
                problems.append(f"{namespace}: {operation!r} is not usable as an operation name")
            prefix, _, name = action.partition(":") if isinstance(action, str) else ("", "", "")
            moved = prefix != namespace and bool(NAMESPACE_RE.match(prefix)) and name == operation
            if not moved and (prefix != namespace or not NAME_RE.match(name)):
                problems.append(f"{namespace}:{operation} maps to {action!r}, which is not an action of "
                                f"{namespace}, nor its own name under another namespace")
            elif not moved and name.lower() == operation.lower():
                problems.append(f"{namespace}:{operation} maps to its own name")
    problems += _section_problems(document, resource_types() if types is None else types)
    for (namespace, operation), expected in ANCHORS.items():
        actual = namespaces.get(namespace, {}).get(operation)
        if actual != expected:
            problems.append(f"expected {namespace}:{operation} to be authorized as {expected}, "
                            f"not {actual}")
    return problems


def _section_problems(document: dict, types: dict[str, frozenset[str]]) -> list[str]:
    """Problems with the shape of `authorizedByModel`, `versioned`, `spellings` and `companions`, another namespace's
    companion action being checked on resource types `types` gives that namespace."""
    problems = []
    def action_of(namespace: str, action: object) -> bool:
        prefix, _, name = action.partition(":") if isinstance(action, str) else ("", "", "")
        return prefix == namespace and bool(NAME_RE.match(name))
    for namespace, models in (document.get("authorizedByModel") or {}).items():
        for model, operations in (models.items() if isinstance(models, dict) else []):
            for operation, action in (operations.items() if isinstance(operations, dict) else []):
                if not NAME_RE.match(operation) or not action_of(namespace, action):
                    problems.append(f"authorizedByModel {namespace} {model}:{operation} maps to {action!r}, "
                                    f"which is not an action of {namespace}")
    for namespace, operations in (document.get("versioned") or {}).items():
        for operation, choice in (operations.items() if isinstance(operations, dict) else []):
            also = [choice[side] for side in ("alsoWithout", "alsoWith") if side in choice] \
                if isinstance(choice, dict) else []
            if not isinstance(choice, dict) or not {"parameter", "without", "with"} <= set(choice) \
                    or set(choice) - {"parameter", "without", "with", "alsoWithout", "alsoWith"} \
                    or not NAME_RE.match(str(choice.get("parameter"))) \
                    or not action_of(namespace, choice.get("without")) or not action_of(namespace, choice.get("with")) \
                    or any(not isinstance(each, list) or not each or each != sorted(each)
                           or not all(action_of(namespace, action) for action in each) for each in also):
                problems.append(f"versioned {namespace}:{operation} is not a parameter and two actions of {namespace}, "
                                f"with sorted lists of the actions each choice needs beside")
    for namespace, operations in (document.get("spellings") or {}).items():
        for operation, action in (operations.items() if isinstance(operations, dict) else []):
            if not action_of(namespace, action) or action.split(":", 1)[1].lower() != operation.lower() \
                    or action.split(":", 1)[1] == operation:
                problems.append(f"spellings {namespace}:{operation} gives {action!r}, not its name spelled otherwise")
    for namespace, operations in (document.get("companions") or {}).items():
        for operation, needed in (operations.items() if isinstance(operations, dict) else []):
            for companion in (needed if isinstance(needed, list) else [None]):
                # A companion a request member, a key's resource or the resource's record sets may carry no key into
                # the session; one an identity provider sets always does.
                carries = isinstance(companion, dict) and ("carried" in companion or not {
                    "member", "always", "held", "keyResource"} & set(companion))
                # One checked on `*` alone may be another namespace's: CodeArtifact's GetAuthorizationToken needs
                # sts:GetServiceBearerToken; so may one checked on what the request names, of that namespace's types:
                # a Data API request needs secretsmanager:GetSecretValue on the secret it names.
                other = str(companion.get("action")).split(":", 1)[0] if isinstance(companion, dict) else namespace
                kinds = companion.get("types") if isinstance(companion, dict) else None
                of_other = isinstance(kinds, list) and all(isinstance(kind, str) for kind in kinds) \
                    and set(kinds) <= types.get(other, frozenset())
                elsewhere = other != namespace and (companion.get("anyResource") is True
                                                    or bool(companion.get("on")) and of_other)
                if not isinstance(companion, dict) or not _companion_source_holds(namespace, companion) \
                        or not (action_of(namespace, companion.get("action")) or elsewhere
                                and ACTION_RE.match(str(companion.get("action")))) \
                        or (carries and not CARRIED_KEY_RE.match(str(companion.get("carried")))) \
                        or not isinstance(companion.get("callerPolicyWhenChained"), bool):
                    problems.append(f"companions {namespace}:{operation} is not an action of {namespace}, a request "
                                    f"member, a global key and whether a chained caller's policy must allow it")
    for namespace, operations in (document.get("perEntry") or {}).items():
        for operation, needed in (operations.items() if isinstance(operations, dict) else []):
            for each in (needed if isinstance(needed, list) else [None]):
                if isinstance(each, dict) and "byResourceType" in each:
                    members = {kind: name for kind, name in each.items() if kind != "byResourceType"}
                    if set(members) != BY_RESOURCE_TYPE_MEMBERS.get(str(each["byResourceType"])) \
                            or not all(NAME_RE.match(str(name)) for name in members.values()):
                        problems.append(f"perEntry {namespace}:{operation} chooses its action by resource type from "
                                        f"no side of the tagging API actions table, or without the members of its "
                                        f"request naming the resources and the tags or tag keys")
                    continue
                version = each.get("versioned") if isinstance(each, dict) else None
                if not isinstance(each, dict) or set(each) - {"versioned"} != {"action", "type"} \
                        or not action_of(namespace, each.get("action")) or not NAME_RE.match(str(each.get("type"))) \
                        or "versioned" in each and (not isinstance(version, dict)
                                                    or set(version) != {"member", "with"}
                                                    or not NAME_RE.match(str(version.get("member")))
                                                    or not action_of(namespace, version.get("with"))):
                    problems.append(f"perEntry {namespace}:{operation} is not an action of {namespace} and a "
                                    f"resource type, with the entry's member choosing another action of it")
    for namespace, operations in (document.get("preconditions") or {}).items():
        for operation, needed in (operations.items() if isinstance(operations, dict) else []):
            for each in (needed if isinstance(needed, list) else [None]):
                carried = set(each) - {"action", "member", "except", "requires"} if isinstance(each, dict) else set()
                if not isinstance(each, dict) or not {"action", "member"} <= set(each) \
                        or carried not in ({"header"}, {"entries"}) or not action_of(namespace, each.get("action")) \
                        or not NAME_RE.match(str(each.get("member"))) \
                        or "header" in each and not re.fullmatch(r"[A-Za-z0-9-]+", str(each["header"])) \
                        or "entries" in each and not re.fullmatch(r"[A-Z][A-Za-z0-9]*(?:\.[A-Z][A-Za-z0-9]*)*",
                                                                  str(each["entries"])) \
                        or "except" in each and (not isinstance(each["except"], list) or not each["except"]
                                                 or not all(isinstance(value, str) and value
                                                            for value in each["except"])) \
                        or "requires" in each and not _valid_requires(each["requires"]):
                    problems.append(f"preconditions {namespace}:{operation} is not an action of {namespace} with the "
                                    f"member carrying the precondition, in a header or in each entry, the values "
                                    f"needing none, and what the operation's request requires")
    for namespace, operations in (document.get("returnedOnlyIf") or {}).items():
        for operation, gated in (operations.items() if isinstance(operations, dict) else []):
            for gate in (gated if isinstance(gated, list) else [None]):
                if not isinstance(gate, dict) or set(gate) - {"header"} != {"member", "action"} \
                        or not action_of(namespace, gate.get("action")) or not NAME_RE.match(str(gate.get("member"))) \
                        or ("header" in gate and not HEADER_NAME_RE.match(str(gate["header"]))):
                    problems.append(f"returnedOnlyIf {namespace}:{operation} is not a response member, the header it "
                                    f"is returned in where it is one, and an action of {namespace}")
    for namespace, operations in (document.get("conditionallyRequired") or {}).items():
        for operation, needed in (operations.items() if isinstance(operations, dict) else []):
            if not NAME_RE.match(operation) or not isinstance(needed, list) or not needed \
                    or needed != sorted(set(needed)) or not all(isinstance(action, str) and ACTION_RE.match(action)
                                                                for action in needed):
                problems.append(f"conditionallyRequired {namespace}:{operation} is not a sorted list of actions")
    for namespace, operations in (document.get("governanceBypass") or {}).items():
        for operation, bypass in (operations.items() if isinstance(operations, dict) else []):
            if not NAME_RE.match(operation) or not isinstance(bypass, dict) or set(bypass) != {"action", "header"} \
                    or not action_of(namespace, bypass.get("action")) \
                    or not HEADER_NAME_RE.match(str(bypass.get("header"))):
                problems.append(f"governanceBypass {namespace}:{operation} is not an action of {namespace} and a "
                                f"header")
    for namespace, operations in (document.get("forwarded") or {}).items():
        for operation, uses in (operations.items() if isinstance(operations, dict) else []):
            for use in (uses if isinstance(uses, list) else [None]):
                if not isinstance(use, dict) or not {"action", "type", "endpoint"} <= set(use) \
                        or set(use) - {"action", "type", "viaService", "endpoint", "source", "unless", "when",
                                       "context", "request", "named", "of", "keyManager", "unnamed", "holding"} \
                        or ("named" in use) != ("of" in use) \
                        or "named" in use and not MEMBER_PATH_RE.match(str(use["named"])) \
                        or "of" in use and not HEADER_NAME_RE.match(str(use["of"])) \
                        or "keyManager" in use and ("named" not in use
                                                    or not _held_key_manager_holds(use["keyManager"])) \
                        or "unnamed" in use and ("named" not in use or not _forwarded_unnamed_holds(use["unnamed"])) \
                        or "context" in use and not _forwarded_context_holds(use["context"]) \
                        or "request" in use and not _forwarded_request_holds(use["request"]) \
                        or "unless" in use and not _forwarded_unless_holds(use["unless"]) \
                        or "holding" in use and not _forwarded_unless_holds(use["holding"]) \
                        or "when" in use and not _forwarded_when_holds(use["when"]) \
                        or not ACTION_RE.match(str(use.get("action"))) \
                        or str(use.get("action")).startswith(namespace + ":") \
                        or not HEADER_NAME_RE.match(str(use.get("type"))) \
                        or not HEADER_NAME_RE.match(str(use.get("endpoint"))) \
                        or "viaService" in use \
                        and use["viaService"] != str(use["action"]).split(":", 1)[0] + ":ViaService" \
                        or use.get("source", True) is not True:
                    problems.append(f"forwarded {namespace}:{operation} is not another namespace's action, the "
                                    f"resource type it acts on, its ViaService key, the endpoint it names, whether "
                                    f"it acts on a copy's source, the request it is left out for or made for alone, "
                                    f"what the resource it writes holds for it, the context it sends, the members it "
                                    f"sends, and the member naming its resource "
                                    f"with the type whose variables it sends, the manager of the keys it is made on "
                                    f"and what a request naming none takes")
    for namespace, operations in (document.get("heldForwarded") or {}).items():
        for operation, uses in (operations.items() if isinstance(operations, dict) else []):
            for use in (uses if isinstance(uses, list) else [None]):
                if not isinstance(use, dict) \
                        or set(use) - {"refusals"} != {"action", "type", "viaService", "endpoint", "of", "held",
                                                       "keyManager", "context"} \
                        or not _refusals_hold(use.get("refusals", {"AccessDeniedException": "Refused"})) \
                        or not ACTION_RE.match(str(use.get("action"))) \
                        or str(use.get("action")).startswith(namespace + ":") \
                        or use.get("viaService") != str(use.get("action")).split(":", 1)[0] + ":ViaService" \
                        or not all(HEADER_NAME_RE.match(str(use.get(field))) for field in ("type", "endpoint", "of")) \
                        or not re.fullmatch(r"[A-Z][A-Za-z]*(?:\.[A-Z][A-Za-z]*)*", str(use.get("held"))) \
                        or not _held_key_manager_holds(use.get("keyManager")) \
                        or not _held_context_holds(use.get("context")):
                    problems.append(f"heldForwarded {namespace}:{operation} is not another namespace's action, the "
                                    f"resource type it acts on, its ViaService key, the endpoint it names, the type "
                                    f"whose record holds it, the member holding it, the manager of the keys it is "
                                    f"made for, the context it sends and the errors the operation answers its "
                                    f"refusals with")
    for namespace, operations in (document.get("createdRoles") or {}).items():
        for operation, roles in (operations.items() if isinstance(operations, dict) else []):
            for role in (roles if isinstance(roles, list) else [None]):
                if not isinstance(role, dict) \
                        or set(role) - {"member"} != {"action", "type", "principal", "role", "request", "when",
                                                      "endpoint"} \
                        or "member" in role and not MEMBER_PATH_RE.match(str(role["member"]).replace(".*.", ".")) \
                        or not HEADER_NAME_RE.match(str(role.get("endpoint"))) \
                        or not ACTION_RE.match(str(role.get("action"))) \
                        or str(role.get("action")).startswith(namespace + ":") \
                        or not HEADER_NAME_RE.match(str(role.get("type"))) \
                        or not re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)*\.amazonaws\.com",
                                            str(role.get("principal"))) \
                        or not re.fullmatch(r"[\w+=,.@-]{1,64}", str(role.get("role"))) \
                        or not isinstance(role.get("request"), dict) or not role["request"] \
                        or any(not re.fullmatch(r"[A-Z][A-Za-z]*", str(member)) or value != role.get("principal")
                               for member, value in role["request"].items()) \
                        or not isinstance(role.get("when"), dict) \
                        or any(not re.fullmatch(r"[A-Z][A-Za-z]*", str(member))
                               or not re.fullmatch(r"[A-Z][A-Z_]*", str(value))
                               for member, value in role["when"].items()):
                    problems.append(f"createdRoles {namespace}:{operation} is not another namespace's action, the "
                                    f"resource type it acts on, the service principal and the name of the role it "
                                    f"creates, the members of its request holding the principal, the values "
                                    f"the operation's request holds when it creates it, the member whose value "
                                    f"makes it create it where one does, and the endpoint of the service creating "
                                    f"it")
    for kind, names in (document.get("stackProperties") or {}).items():
        if not re.fullmatch(r"AWS::[A-Za-z0-9]+::[A-Za-z0-9]+", kind) or not isinstance(names, dict) or not names \
                or not all(re.fullmatch(r"[A-Z][A-Za-z0-9]*", str(name)) and ACTION_RE.match(str(action))
                           for name, action in names.items()):
            problems.append(f"stackProperties {kind} is not the action each property of a CloudFormation resource "
                            f"type puts into force")
    for operation, reference in (document.get("secretReferences") or {}).items():
        if not ACTION_RE.match(operation) or not isinstance(reference, dict) \
                or set(reference) != {"action", "type", "path"} or not ACTION_RE.match(str(reference.get("action"))) \
                or str(reference.get("action")).startswith(operation.split(":", 1)[0] + ":") \
                or not HEADER_NAME_RE.match(str(reference.get("type"))) \
                or not re.fullmatch(r"/(?:[\w-]+/)+", str(reference.get("path"))):
            problems.append(f"secretReferences {operation} is not another namespace's action, the resource type it "
                            f"acts on and the path of a parameter referencing it")
    for action, sentence in (document.get("withoutPermissions") or {}).items():
        if not ACTION_RE.match(action) or not isinstance(sentence, str) \
                or not WITHOUT_PERMISSIONS_RE.fullmatch(sentence):
            problems.append(f"withoutPermissions {action} is not an action with botocore's sentence that it needs no "
                            f"permission")
    for service, namespaces in (document.get("serviceGrants") or {}).items():
        if not SERVICE_PRINCIPAL_RE.match(service) or not isinstance(namespaces, dict) \
                or not all(NAMESPACE_RE.match(namespace) and isinstance(actions, list) and actions
                           and all(ACTION_RE.match(str(action)) and str(action).startswith(namespace + ":")
                                   for action in actions)
                           for namespace, actions in namespaces.items()):
            problems.append(f"serviceGrants {service} is not the actions a resource's policy allows the service, by "
                            f"the resource's namespace")
    for service, shapes in (document.get("serviceShapeGrants") or {}).items():
        if not NAMESPACE_RE.match(service) or not isinstance(shapes, dict) \
                or not all(re.fullmatch(r"[A-Za-z][A-Za-z0-9]*", shape) and isinstance(namespaces, dict) and namespaces
                           and all(NAMESPACE_RE.match(namespace) and isinstance(actions, list) and actions
                                   and all(ACTION_RE.match(str(action)) and str(action).startswith(namespace + ":")
                                           for action in actions)
                                   for namespace, actions in namespaces.items())
                           for shape, namespaces in shapes.items()):
            problems.append(f"serviceShapeGrants {service} is not the actions a resource's policy allows the service "
                            f"for what a botocore shape names, by the resource's namespace")
    for service, operations in (document.get("serviceOperationGrants") or {}).items():
        if not NAMESPACE_RE.match(service) or not isinstance(operations, dict) \
                or not all(re.fullmatch(r"[A-Za-z][A-Za-z0-9]*", operation) and isinstance(namespaces, dict)
                           and namespaces and all(NAMESPACE_RE.match(namespace) and isinstance(needed, dict)
                                                  and set(needed) <= {"actions", "context"}
                                                  and isinstance(needed.get("actions"), list) and needed["actions"]
                                                  and all(ACTION_RE.match(str(action))
                                                          and str(action).startswith(namespace + ":")
                                                          for action in needed["actions"])
                                                  and all(isinstance(key, str) and value == "account"
                                                          for key, value in (needed.get("context") or {}).items())
                                                  for namespace, needed in namespaces.items())
                           for operation, namespaces in operations.items()):
            problems.append(f"serviceOperationGrants {service} is not what a resource's policy allows the service for "
                            f"an operation, by the resource's namespace")
    for service, actions in (document.get("topicKeyGrants") or {}).items():
        if not re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)*", service) or not isinstance(actions, list) or not actions \
                or not all(ACTION_RE.match(str(action)) for action in actions) \
                or len({str(action).split(":", 1)[0] for action in actions}) != 1:
            problems.append(f"topicKeyGrants {service} is not the actions, of one namespace, a topic's key allows a "
                            f"service publishing to it")
    for service, by_source in (document.get("serviceRoleGrants") or {}).items():
        if not NAMESPACE_RE.match(service) or not isinstance(by_source, dict) or not by_source \
                or not all(isinstance(role, dict) and set(role) == {"arnFormats", "grants"}
                           and _arn_formats(role["arnFormats"]) and _role_grants(role["grants"])
                           for role in by_source.values()):
            problems.append(f"serviceRoleGrants {service} is not the actions a role the service assumes needs, by what "
                            f"it assumes the role for, the namespace and resource type")
    for service, roles in (document.get("guideRoleGrants") or {}).items():
        if not NAMESPACE_RE.match(service) or not _guide_roles_hold(roles):
            problems.append(f"guideRoleGrants {service} is not what each role its guide gives the policy of needs, by "
                            f"the page, the namespace and resource type, with the services it trusts")
    readers = document.get("secretReaders")
    if not isinstance(readers, dict) or list(readers) != sorted(readers):
        problems.append("secretReaders is not each namespace, sorted, of a service reading a secret")
    for service, roles in (readers if isinstance(readers, dict) else {}).items():
        if not NAMESPACE_RE.match(service) or not _guide_roles_hold(roles) or len(roles) != 1 \
                or "trusts" in roles[0]:
            problems.append(f"secretReaders {service} is not what the one role or caller it reads a secret as needs, "
                            f"by the page, the namespace and resource type")
    for service, grants in (document.get("integrationGrants") or {}).items():
        if not NAMESPACE_RE.match(service) or not isinstance(grants, list) or not grants \
                or not all(isinstance(grant, dict) and grant.get("actions")
                           and set(grant) <= {"actions", "anywhere", "user", "otherUser"}
                           and all(ACTION_RE.match(str(action)) and str(action).startswith(service + ":")
                                   for action in grant["actions"]) for grant in grants):
            problems.append(f"integrationGrants {service} is not the actions an integration of it grants an app")
    for namespace, types in (document.get("resourceRequests") or {}).items():
        if not NAMESPACE_RE.match(namespace) or not isinstance(types, dict) or not types \
                or not all(RESOURCE_TYPE_RE.match(kind) and _keyed_request(request)
                           and all(arn == {"namespace": namespace, "type": kind}
                                   for arn in request["keys"].values())
                           for kind, request in types.items()):
            problems.append(f"resourceRequests {namespace} is not the request made for each resource type, with the "
                            f"condition keys holding that resource's ARN")
    for service, chain in (document.get("roleChains") or {}).items():
        if (not NAMESPACE_RE.match(service) or not isinstance(chain, dict)
                or set(chain) != {"action", "maximum", "attachedInAccount", "assumedInPartition"}
                or not ACTION_RE.match(str(chain["action"])) or type(chain["maximum"]) is not int or chain["maximum"] < 1
                or not all(isinstance(chain[key], bool) for key in ("attachedInAccount", "assumedInPartition"))):
            problems.append(f"roleChains {service} is not the action each role of a chain assumes the next with, how many "
                            f"roles it takes and whether they are of one account and partition")
    post = document.get("postObject")
    if post is not None and (not isinstance(post, list) or not post
                             or not all(ACTION_RE.match(str(action)) for action in post)):
        problems.append("postObject is not the actions a browser POST upload is checked as")
    post_fields = document.get("postObjectFields")
    if post_fields is not None and not (isinstance(post_fields, str) and ACTION_RE.match(post_fields)
                                        and post_fields.startswith("s3:")):
        problems.append("postObjectFields is not the S3 operation a browser POST upload is served as")
    form_fields = document.get("postObjectFormFields")
    if form_fields is not None and not (isinstance(form_fields, list) and form_fields
                                        and all(isinstance(field, str) and re.fullmatch(r"[A-Za-z][A-Za-z0-9_*-]*",
                                                                                        field)
                                                for field in form_fields)):
        problems.append("postObjectFormFields is not the form fields a browser POST upload can use")
    post_tagging = document.get("postObjectTaggingField")
    if post_tagging is not None and not (isinstance(post_tagging, str) and re.fullmatch(r"[A-Za-z][A-Za-z0-9_-]*",
                                                                                         post_tagging)):
        problems.append("postObjectTaggingField is not the form field a browser POST upload gives the object's tags in")
    post_header = document.get("postObjectTaggingHeader")
    if post_header is not None and not (isinstance(post_header, str) and re.fullmatch(r"[A-Za-z][A-Za-z0-9-]*",
                                                                                       post_header)):
        problems.append("postObjectTaggingHeader is not the request header the form field of the object's tags "
                        "stands for")
    grants = document.get("aclGrants")
    if grants is not None and not _acl_grants_well_formed(grants):
        problems.append("aclGrants is not the actions each ACL permission admits on a bucket and on an object, "
                        "those that create new objects only, and those admitted only to the owners of an object")
    for namespace, operations in (document.get("neededOn") or {}).items():
        for name, members in (operations.items() if isinstance(operations, dict) else [(None, None)]):
            if not NAMESPACE_RE.match(namespace) or not isinstance(members, dict) or not members \
                    or not ACTION_RE.match(f"{namespace}:{name}") \
                    or not all(re.fullmatch(r"[A-Za-z][A-Za-z0-9]*", member) and isinstance(actions, list) and actions
                               and all(ACTION_RE.match(str(action)) for action in actions)
                               for member, actions in members.items()):
                problems.append(f"neededOn {namespace} {name} is not an operation with the actions it needs on what "
                                f"each member of its request names")
    delivery = document.get("loadBalancerLogDelivery")
    if delivery is not None and (not isinstance(delivery, dict)
                                 or set(delivery) != {"service", "action", "legacyAccounts"}
                                 or not re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)+", str(delivery.get("service")))
                                 or not ACTION_RE.match(str(delivery.get("action")))
                                 or not isinstance(delivery.get("legacyAccounts"), dict)
                                 or not all(re.fullmatch(r"[a-z]{2}(?:-[a-z]+)+-\d+", str(region))
                                            and re.fullmatch(r"\d{12}", str(account))
                                            for region, account in delivery["legacyAccounts"].items())):
        problems.append("loadBalancerLogDelivery is not a service principal, an action and an account by Region")
    delivery = document.get("vectorBucketLogDelivery")
    if delivery is not None and (not isinstance(delivery, dict) or set(delivery) != {"service", "action"}
                                 or not re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)+", str(delivery.get("service")))
                                 or not ACTION_RE.match(str(delivery.get("action")))):
        problems.append("vectorBucketLogDelivery is not a service principal and an action")
    senders = document.get("cognitoSesSenders")

    def senders_by_region(regions) -> bool:
        return isinstance(regions, dict) and bool(regions) and all(
            re.fullmatch(r"[a-z]{2}(?:-[a-z]+)+-\d+", str(region)) and isinstance(sender, dict)
            and set(sender) - {"anyRegion"} == {"principal", "actions", "ses"}
            and sender.get("anyRegion", "*") != ""
            and re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)*", str(sender["principal"]))
            and isinstance(sender["actions"], list) and sender["actions"]
            and all(ACTION_RE.match(str(action)) for action in sender["actions"])
            and isinstance(sender["ses"], list) and sender["ses"]
            and all(re.fullmatch(r"[a-z]{2}(?:-[a-z]+)+-\d+", str(each)) for each in sender["ses"])
            for region, sender in regions.items())
    if senders and (not isinstance(senders, dict)
                    or set(senders) != {"member", "value", "configuration", "sourceArn", "regions", "other"}
                    or not all(NAME_RE.match(str(senders.get(key))) for key in ("member", "configuration", "sourceArn"))
                    or not senders.get("value")
                    or not senders_by_region(senders.get("regions"))
                    or not isinstance(senders.get("other"), dict) or set(senders["other"]) != {"value", "regions"}
                    or not senders["other"].get("value") or not senders_by_region(senders["other"].get("regions"))):
        problems.append("cognitoSesSenders is not a sending account with the principal, actions and SES Regions of "
                        "each user pool Region")
    for namespace, operations in (document.get("settingHeaders") or {}).items():
        if not isinstance(operations, dict) or not all(
                NAME_RE.match(str(operation)) and isinstance(entries, list) and entries and all(
                    isinstance(entry, dict) and set(entry) == {"action", "headers"}
                    and ACTION_RE.match(str(entry["action"])) and isinstance(entry["headers"], list)
                    and entry["headers"] and all(HEADER_NAME_RE.match(str(header)) for header in entry["headers"])
                    for entry in entries)
                for operation, entries in operations.items()):
            problems.append(f"settingHeaders {namespace} is not the headers setting each action by operation")
    for namespace, operations in (document.get("missingObject") or {}).items():
        if not isinstance(operations, dict) or not all(
                NAME_RE.match(str(operation)) and str(action).startswith(namespace + ":") and ACTION_RE.match(str(action))
                for operation, action in operations.items()):
            problems.append(f"missingObject {namespace} is not the action telling a missing object apart by operation")
    for namespace, operations in (document.get("copySource") or {}).items():
        if not isinstance(operations, dict) or not all(
                NAME_RE.match(str(operation)) and isinstance(reads, dict) and set(reads) == {"without", "with"}
                and all(str(action).startswith(namespace + ":") and ACTION_RE.match(str(action))
                        for action in reads.values())
                for operation, reads in operations.items()):
            problems.append(f"copySource {namespace} is not the source reads of a copy by operation")
    for namespace, operations in (document.get("ownerAccount") or {}).items():
        if not isinstance(operations, dict) or not all(
                NAME_RE.match(str(operation)) and isinstance(rule, dict)
                and set(rule) == {"action", "outside", "rootPastPolicy"}
                and str(rule["action"]).startswith(namespace + ":") and ACTION_RE.match(str(rule["action"]))
                and isinstance(rule["outside"], dict) and set(rule["outside"]) == {"status", "code"}
                and isinstance(rule["outside"]["status"], int) and 400 <= rule["outside"]["status"] < 500
                and re.fullmatch(r"[A-Z][A-Za-z]+", str(rule["outside"]["code"]))
                and isinstance(rule["rootPastPolicy"], bool)
                for operation, rule in operations.items()):
            problems.append(f"ownerAccount {namespace} is not the owner's-account rule by operation")
    for namespace, alias in (document.get("defaultKmsKey") or {}).items():
        if not re.fullmatch(r"alias/[A-Za-z0-9/_-]+", str(alias)):
            problems.append(f"defaultKmsKey {namespace} is not a KMS alias name")
    for namespace, operations in (document.get("anonymousRefused") or {}).items():
        if not isinstance(operations, list) or not all(NAME_RE.match(str(operation)) for operation in operations):
            problems.append(f"anonymousRefused {namespace} is not a list of operations")
    delivery = document.get("subscriberDelivery")
    if delivery is not None and (not isinstance(delivery, dict) or set(delivery) != {"targets", "deadLetter", "bus"}
                                 or not ACTION_RE.match(str(delivery.get("deadLetter")))
                                 or not isinstance(delivery.get("bus"), dict)
                                 or set(delivery["bus"]) != {"envelope", "published"}
                                 or not all(ACTION_RE.match(str(action)) for action in delivery["bus"].values())
                                 or not isinstance(delivery.get("targets"), dict)
                                 or not all(re.fullmatch(r"[a-z0-9-]+", str(service)) and ACTION_RE.match(str(call))
                                            for service, call in delivery["targets"].items())):
        problems.append("subscriberDelivery is not a call by the service of a target's ARN, a dead-letter action and "
                        "the actions a bus needs for an event carrying an envelope and one published raw")
    session = document.get("deliveryRoleSession")
    if session is not None and (not isinstance(session, dict) or set(session) != {"prefix"}
                                or not isinstance(session.get("prefix"), str) or not session["prefix"]):
        problems.append("deliveryRoleSession is not the name a delivery role session starts with")
    for registry, reads in (document.get("schemaRegistryReads") or {}).items():
        if (not re.fullmatch(r"\w+", registry) or not isinstance(reads, list) or not reads
                or not all(isinstance(read, dict) and {"action", "types"} <= set(read) <= {"action", "types", "keys"}
                           and ACTION_RE.match(str(read["action"])) and isinstance(read["types"], list) and read["types"]
                           and all(isinstance(kind, str) and kind for kind in read["types"])
                           and isinstance(read.get("keys", {}), dict)
                           and all(isinstance(value, str) for value in read.get("keys", {}).values())
                           for read in reads)):
            problems.append(f"schemaRegistryReads {registry} is not actions on resource types with condition keys")
    targets = document.get("ruleTargets")
    if targets is not None and (not isinstance(targets, dict)
                                or set(targets) != {"principal", "resourcePolicies", "roleNotAssumed", "roleActions"}
                                or not re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)+", str(targets.get("principal")))
                                or not re.fullmatch(r"[A-Z][A-Z_]*", str(targets.get("roleNotAssumed")))
                                or not isinstance(targets.get("resourcePolicies"), dict)
                                or not all(re.fullmatch(r"[a-z0-9-]+", str(service)) and isinstance(actions, list)
                                           and actions and all(ACTION_RE.match(str(action)) for action in actions)
                                           for service, actions in targets["resourcePolicies"].items())
                                or not isinstance(targets.get("roleActions"), list)
                                or not all(isinstance(entry, dict) and ACTION_RE.match(str(entry.get("action")))
                                           and set(entry) <= {"action", "on", "via", "call"}
                                           and (entry.get("on") or entry.get("via"))
                                           and all(isinstance(formats, list) and formats
                                                   for formats in (entry.get("on") or {}).values())
                                           and all(isinstance(via, dict) and via.get("type") and via.get("arnFormats")
                                                   for via in (entry.get("via") or {}).values())
                                           for entry in targets["roleActions"])):
        problems.append("ruleTargets is not a service principal, the actions of each target's resource-based "
                        "policy by the service of its ARN, the dead-letter code of a role not assumed and what a "
                        "target's role needs")
    for namespace, kinds in (document.get("executionRole") or {}).items():
        if not isinstance(kinds, dict) or not kinds:
            problems.append(f"executionRole {namespace} is not a map from each kind of execution to what it needs")
            continue
        for kind, uses in kinds.items():
            for use in (uses if isinstance(uses, list) and uses else [None]):
                if not isinstance(use, dict) or set(use) - {"context"} != {"action", "type"} \
                        or "context" in use and not _forwarded_context_holds(use["context"]) \
                        or not ACTION_RE.match(str(use.get("action"))) \
                        or str(use.get("action")).startswith(namespace + ":") \
                        or not HEADER_NAME_RE.match(str(use.get("type"))):
                    problems.append(f"executionRole {namespace}:{kind} is not another namespace's action, the "
                                    f"resource type it acts on and the context it sends")
    # A reference without Step Functions' namespace gives none; the service then refuses the file.
    tasks = document.get("stepFunctionsTasks")
    if tasks not in (None, {}) and not _stepfunctions_tasks_hold(tasks):
        problems.append("stepFunctionsTasks is not the operations each integration API calls, those a thing's ARN "
                        "named directly calls, the checks of an HTTP Task, each on a resource type with the fields "
                        "its keys are read from, the keys a task's "
                        "role is assumed with, each the ARN of a resource type, what a .sync task's polling, events "
                        "and cancelling need by its own call, and what a Distributed Map needs by purpose, each an "
                        "action on a resource type")
    claims = document.get("webIdentityClaims")
    if claims is not None and not _web_identity_claims_hold(claims):
        problems.append("webIdentityClaims is not each key with the claim it is read from, and the claims a token's "
                        "audience is read from, which one key reads")
    shared = document.get("sharedOidcProviders")
    if shared is not None and not (isinstance(shared, dict) and shared and list(shared) == sorted(shared) and all(
            isinstance(keys, list) and keys and all(isinstance(key, str) and ISSUER_KEY_RE.match(key)
                                                    for key in keys) for keys in shared.values())):
        problems.append("sharedOidcProviders is not each issuer, sorted, with the condition keys required of it")
    if not _role_sessions_hold(document.get("roleSessions")):
        problems.append("roleSessions is not each service principal, sorted, with the trust actions, source identity, "
                        "mapping rules, fields and principal tags of the session it opens")
    grants = document.get("resourceGrants")
    if not isinstance(grants, dict) or list(grants) != sorted(grants) \
            or not all(_role_grants({namespace: given}) for namespace, given in grants.items()):
        problems.append("resourceGrants is not each namespace, sorted, with the actions a resource's own permissions "
                        "grant, by the resource type and its ARN formats")
    if not _sharing_policy_actions_hold(document.get("sharingPolicyActions")):
        problems.append("sharingPolicyActions is not each namespace, sorted, with the actions of its own a policy "
                        "sharing its resources with other accounts allows")
    if not _scheduled_action_targets_hold(document.get("scheduledActionTargets")):
        problems.append("scheduledActionTargets is not each namespace, sorted, with the principal its scheduler "
                        "assumes a scheduled action's role as and the operation each target member runs")
    if not _topic_publish_actions_hold(document.get("topicPublishActions")):
        problems.append("topicPublishActions is not each namespace, sorted, with the action its service publishes to "
                        "a topic as")
    if not _integration_invoke_paths_hold(document.get("integrationInvokePaths")):
        problems.append("integrationInvokePaths is not each service, sorted, with the request URI of the route that "
                        "takes the path of the URI an integration invokes it by, and the one label it carries")
    if not _data_source_role_actions_hold(document.get("dataSourceRoleActions")):
        problems.append("dataSourceRoleActions is not each namespace, sorted, with the actions its data source role "
                        "policies allow, each with its resource type and the one service its ARN names")
    code_reads = document.get("codePackageReads")
    if not (isinstance(code_reads, dict) and list(code_reads) == sorted(code_reads) and all(
            isinstance(principal, str) and principal.endswith(".amazonaws.com") and isinstance(read, dict)
            and set(read) == {"action"} and isinstance(read["action"], str) and ACTION_RE.match(read["action"])
            and "*" not in read["action"] for principal, read in code_reads.items())):
        problems.append("codePackageReads is not each service principal, sorted, with the action it reads a code "
                        "package as")
    stack_output = document.get("getStackOutputRole")
    if not (isinstance(stack_output, dict) and set(stack_output) <= {"action"} and all(
            isinstance(action, str) and ACTION_RE.match(action) and "*" not in action
            for action in stack_output.values())):
        problems.append("getStackOutputRole is not the one action the role a Fn::GetStackOutput names must be allowed")
    if not _service_role_notifications_hold(document.get("serviceRoleNotifications")):
        problems.append("serviceRoleNotifications is not each service principal, sorted, with the service-linked role "
                        "it trusts and the one action the role publishes notifications with")
    if not _policy_lockouts_hold(document.get("policyLockouts")):
        problems.append("policyLockouts is not each namespace, sorted, with the actions of its own a resource's policy "
                        "may not deny the principal attaching it all of, and the member attaching one anyway")
    if not _identity_sessions_hold(document.get("identitySessions")):
        problems.append("identitySessions is not each principal, sorted, with the action, operation and members of the "
                        "request it assumes a role with for an identity, and the session's name")
    if not _guest_session_policy_holds(document.get("guestSessionPolicy")):
        problems.append("guestSessionPolicy is not the policy of each kind of Region, allowing actions, with the name "
                        "of the managed one beside it")
    scopes = document.get("scopeNamespaces")
    if not isinstance(scopes, dict) or list(scopes) != sorted(scopes) or not all(
            isinstance(name, str) and SCOPE_NAME_RE.match(name) and isinstance(namespace, str)
            and NAMESPACE_RE.match(namespace) and namespace != name for name, namespace in scopes.items()):
        problems.append("scopeNamespaces is not a sorted map from each name a client signs or is routed under to "
                        "another namespace")
    if not _web_identity_session_holds(document.get("webIdentitySession")):
        problems.append("webIdentitySession is not the claims naming, limiting and authorizing a session, each with its "
                        "member and error codes, the seconds the limiting one takes and the key the authorizing one "
                        "sets")
    if not _function_url_invocation_holds(document.get("functionUrlInvocation")):
        problems.append("functionUrlInvocation is not the lambda: actions invoking a function URL needs, each named "
                        "once with its keys, each read from a member of the stored URL or given one value")
    if not _execute_api_invocation_holds(document.get("executeApiInvocation")):
        problems.append("executeApiInvocation is not the one action calling an API Gateway API under IAM "
                        "authorization is checked for, the ARN format of a WebSocket route it is checked on, the "
                        "action controlling the @connections API with its ARN format, and the action a Lambda "
                        "authorizer's policy is checked for")
    if not _event_source_mapping_role_actions_hold(document.get("eventSourceMappingRoleActions")):
        problems.append("eventSourceMappingRoleActions is not a map from each namespace an event source mapping reads "
                        "to the actions of its own the function's execution role needs, each once")
    if not _destination_role_actions_hold(document.get("onFailureDestinationRoleActions")):
        problems.append("onFailureDestinationRoleActions is not a map from each namespace a discarded batch is sent to "
                        "to the actions of its own the function's execution role needs, each once with its ARN "
                        "formats")
    if not _caller_run_requests_hold(document.get("callerRunRequests")):
        problems.append("callerRunRequests is not a map from each namespace to its operations, each to the members of "
                        "its request, each to the actions of one other namespace the caller needs, each once with its "
                        "ARN formats and the endpoint of the service making it")
    if not _caller_requests_hold(document.get("callerRequests")):
        problems.append("callerRequests is not a map from each namespace to its operations, each to the other "
                        "namespaces its service makes requests of as the caller, each to their actions, each once with "
                        "the ARN formats of the resources it is on and the endpoint of the service making it")
    if not _caller_run_checks_hold(document.get("callerRunChecks")):
        problems.append("callerRunChecks is not a map from each namespace to its operations, each to what its caller "
                        "is checked for again while it runs, each an action of its own with its ARN formats or the "
                        "requests to another namespace on what its resource holds, each failing with its own code")
    if not _regional_service_principals_hold(document.get("regionalServicePrincipals")):
        problems.append("regionalServicePrincipals is not a sorted map from each service to a sorted map from each "
                        "Region to the principal naming it")
    if not document.get("optInServicePrincipals") or not isinstance(document["optInServicePrincipals"], dict) or not all(
            isinstance(namespaces, dict) and namespaces and all(
                _regional_service_principals_hold({service: by_region}) for by_region in namespaces.values())
            for service, namespaces in document["optInServicePrincipals"].items()):
        problems.append("optInServicePrincipals is not a map from each service to the namespaces it acts on, each to a "
                        "sorted map from each opt-in Region to the principal naming it")
    if not _service_key_uses_hold(document.get("serviceKeyUses")):
        problems.append("serviceKeyUses is not a map from each service to the requests it makes to AWS KMS as itself, "
                        "each an action on a resource type with the resource type whose ARN its request carries as "
                        "${Arn}")
    if not _cross_account_replication_holds(document.get("crossAccountReplication", {})):
        problems.append("crossAccountReplication is not a map from each service to the operation associating a replica, "
                        "the action accepting it with its condition keys, the uses of the secrets' keys, and the "
                        "policy of the replica")
    if not _exporter_grants_hold(document.get("exporterGrants")):
        problems.append("exporterGrants is not a map from each exporter's request member to the actions it needs, each "
                        "once on a resource type with its ARN format and the member it is decided for, one on the "
                        "resource the exporter names and each other with the one variable its format adds to that "
                        "one's")
    if not _resource_policy_actions_hold(document.get("resourcePolicyActions", {})):
        problems.append("resourcePolicyActions is not a map from a namespace to the actions of its own the policy of "
                        "each resource type may allow")
    if not _broker_actions_hold(document.get("brokerActions", {})):
        problems.append("brokerActions is not a map from a namespace to the action of its own a broker checks for each "
                        "MQTT request, flag and delivery, and the resource it is checked on")
    if not _graphql_invocation_holds(document.get("graphqlInvocation", {})):
        problems.append("graphqlInvocation is not the one action a query of a GraphQL API is checked for")
    if not _credential_operations_hold(document.get("credentialOperations")):
        problems.append("credentialOperations is not a map from a namespace's operations to the operation giving the "
                        "credentials each choice of request members connects with")
    if not _client_actions_hold(document.get("clientActions")):
        problems.append("clientActions is not a map from a namespace to the one action of its own a client of each "
                        "resource type is checked for")
    if not _cluster_policy_refusals_hold(document.get("clusterPolicyRefusals")):
        problems.append("clusterPolicyRefusals is not a map from a namespace to the enumeration values of its clusters "
                        "whose policy may not allow actions of another namespace, with that namespace")
    if not _auth_tokens_hold(document.get("authTokens")):
        problems.append("authTokens is not a sorted map from each namespace to the one action of its own an IAM "
                        "authentication token needs to connect, the action of its own for each database role named "
                        "one, and the global condition keys it carries by type")
    if not _bearer_tokens_hold(document.get("bearerTokens")):
        problems.append("bearerTokens is not a sorted map from each namespace to the one action of its own controlling "
                        "the use of a bearer token, its condition key of that namespace, and the key's values for a "
                        "short-term and a long-term key")
    if not _package_endpoints_hold(document.get("packageEndpoints")):
        problems.append("packageEndpoints is not a sorted map from each namespace to the actions of its own, sorted, a "
                        "package manager's reads and publishes of a repository's endpoint, a format's publish and a "
                        "format's tag change are checked for, each on one resource type")
    return problems


def _package_endpoints_hold(endpoints: object) -> bool:
    """Whether the package endpoint section maps each namespace, sorted, to its reads and publishes, and by format,
    sorted, to what a format's publish needs beside them and what changing a format's tags needs: each a list of
    actions of that namespace, sorted and each once, each with the one resource type it is checked on."""
    return isinstance(endpoints, dict) and bool(endpoints) and list(endpoints) == sorted(endpoints) and all(
        isinstance(namespace, str) and NAMESPACE_RE.match(namespace) and isinstance(entry, dict)
        and set(entry) == {"read", "publish", "formatPublish", "tagChange"}
        and _package_checks_hold(namespace, entry["read"]) and _package_checks_hold(namespace, entry["publish"])
        and all(isinstance(entry[kind], dict) and list(entry[kind]) == sorted(entry[kind])
                and all(isinstance(name, str) and re.match(r"^[a-z][a-z0-9]*$", name)
                        and _package_checks_hold(namespace, checks) for name, checks in entry[kind].items())
                for kind in ("formatPublish", "tagChange"))
        for namespace, entry in endpoints.items())


def _package_checks_hold(namespace: str, checks: object) -> bool:
    """Whether `checks` is a list of actions of `namespace`, sorted and each once, each with a resource type."""
    return isinstance(checks, list) and bool(checks) and all(
        isinstance(check, dict) and set(check) == {"action", "resourceType"}
        and isinstance(check["action"], str) and re.match(rf"^{re.escape(namespace)}:[A-Za-z]+$", check["action"])
        and isinstance(check["resourceType"], str) and re.match(r"^[A-Za-z][A-Za-z0-9-]*$", check["resourceType"])
        for check in checks) and [check["action"] for check in checks] == sorted({check["action"] for check in checks})


def _bearer_tokens_hold(tokens: object) -> bool:
    """Whether the bearer token section maps each namespace, sorted, to one action and one condition key of that
    namespace and two different values of the key, one for each kind of key."""
    return isinstance(tokens, dict) and bool(tokens) and list(tokens) == sorted(tokens) and all(
        isinstance(namespace, str) and NAMESPACE_RE.match(namespace) and isinstance(entry, dict)
        and set(entry) == {"action", "conditionKey", "longTerm", "shortTerm"}
        and re.match(rf"^{re.escape(namespace)}:[A-Za-z]+$", str(entry["action"]))
        and re.match(rf"^{re.escape(namespace)}:[A-Za-z]+$", str(entry["conditionKey"]))
        and all(isinstance(entry[kind], str) and re.match(r"^[A-Z][A-Z_]*$", entry[kind])
                for kind in ("longTerm", "shortTerm"))
        and entry["longTerm"] != entry["shortTerm"]
        for namespace, entry in tokens.items())


def _auth_tokens_hold(tokens: object) -> bool:
    """Whether the IAM authentication token section maps each namespace, sorted, to one action of that namespace, the
    action of that namespace for each database role, sorted, that names another, and the global condition keys, by
    sorted resource type, a connection to it carries."""
    return isinstance(tokens, dict) and bool(tokens) and list(tokens) == sorted(tokens) and all(
        isinstance(namespace, str) and NAMESPACE_RE.match(namespace) and isinstance(entry, dict)
        and set(entry) == {"action", "contextKeys", "roles"}
        and re.match(rf"^{re.escape(namespace)}:[A-Za-z]+$", str(entry["action"]))
        and _auth_token_roles_hold(namespace, entry["action"], entry["roles"])
        and _auth_token_context_holds(entry["contextKeys"])
        for namespace, entry in tokens.items())


def _auth_token_roles_hold(namespace: str, action: str, roles: object) -> bool:
    """Whether a namespace's token role actions map each role, sorted, to another action of that namespace."""
    return isinstance(roles, dict) and list(roles) == sorted(roles) and all(
        isinstance(role, str) and re.match(r"^[a-z][a-z0-9_]*$", role) and isinstance(role_action, str)
        and re.match(rf"^{re.escape(namespace)}:[A-Za-z]+$", role_action) and role_action != action
        for role, role_action in roles.items())


def _auth_token_context_holds(context: object) -> bool:
    """Whether a namespace's token condition keys map each resource type, sorted, to global condition keys."""
    return isinstance(context, dict) and list(context) == sorted(context) and all(
        isinstance(resource_type, str) and resource_type and isinstance(keys, list) and keys
        and all(isinstance(key, str) and re.match(r"^aws:[A-Za-z]+(/.+)?$", key) for key in keys)
        for resource_type, keys in context.items())


def _function_url_invocation_holds(invocation: object) -> bool:
    """Whether the function URL section is lambda: actions, each named once, with sorted keys each taking its value
    from one member of the stored URL or one value."""
    if not isinstance(invocation, dict) or set(invocation) != {"actions"} or not isinstance(invocation["actions"], list) \
            or not invocation["actions"]:
        return False
    named = []
    for entry in invocation["actions"]:
        if not isinstance(entry, dict) or set(entry) != {"action", "keys"} \
                or not re.match(r"^lambda:[A-Za-z]+$", str(entry["action"])) or not isinstance(entry["keys"], dict) \
                or list(entry["keys"]) != sorted(entry["keys"]):
            return False
        named.append(entry["action"])
        for key, source in entry["keys"].items():
            if not re.match(r"^[a-z0-9-]+:[A-Za-z/]+$", key) or not isinstance(source, dict) or len(source) != 1 \
                    or not (NAME_RE.match(str(source.get("member", ""))) or isinstance(source.get("value"), str)):
                return False
    return len(named) == len(set(named))


def _execute_api_invocation_holds(invocation: object) -> bool:
    """Whether the API invocation section is one action, the ARN format of a WebSocket route in its namespace, the
    action of that namespace controlling the @connections API with the ARN format in it it is checked on, and the
    action of that namespace a Lambda authorizer's policy is checked for: Floci refuses a table without them, so the
    one generated where the guide or the reference is missing is refused here too."""
    if not isinstance(invocation, dict) \
            or set(invocation) != {"action", "webSocketRoute", "connections", "authorizerPolicy"}:
        return False
    action = re.match(r"^([a-z0-9-]+):[A-Za-z]+$", str(invocation["action"]))
    if action is None:
        return False
    own_action = r"^" + re.escape(action.group(1)) + r":[A-Za-z]+$"
    own_format = (r"^arn:\$\{Partition}:" + re.escape(action.group(1))
                  + r":\$\{Region}:\$\{Account}:(?:[^${}\s]|\$\{[A-Za-z]+})+$")
    connections = invocation["connections"]
    return re.match(own_action, str(invocation["authorizerPolicy"])) is not None \
        and re.match(own_format, str(invocation["webSocketRoute"])) is not None \
        and isinstance(connections, dict) and set(connections) == {"action", "resource"} \
        and re.match(own_action, str(connections["action"])) is not None \
        and re.match(own_format, str(connections["resource"])) is not None


def _event_source_mapping_role_actions_hold(roles: object) -> bool:
    """Whether the event source mapping section gives each namespace its own actions, each once: Floci refuses a table
    without it, so the one generated where the guide is missing is refused here too."""
    return isinstance(roles, dict) and bool(roles) and all(
        isinstance(namespace, str) and isinstance(actions, list) and actions and len(actions) == len(set(actions))
        and all(isinstance(action, str) and re.match(r"^[a-z0-9-]+:[A-Za-z]+$", action)
                and action.split(":", 1)[0] == namespace for action in actions)
        for namespace, actions in roles.items())


def _destination_role_actions_hold(roles: object) -> bool:
    """Whether the OnFailure destination section gives each namespace its own actions, each once with the ARN formats of
    the resources it is on, as `_event_source_mapping_role_actions_hold` reads the actions."""
    return isinstance(roles, dict) and all(
        isinstance(entries, list) and all(
            isinstance(entry, dict) and set(entry) == {"action", "arnFormats"} and isinstance(entry["action"], str)
            and isinstance(entry["arnFormats"], list) and entry["arnFormats"]
            and all(isinstance(each, str) and each.startswith("arn:${Partition}:") for each in entry["arnFormats"])
            for entry in entries)
        for entries in roles.values()) and _event_source_mapping_role_actions_hold(
        {namespace: [entry["action"] for entry in entries] for namespace, entries in roles.items()})


def _caller_run_requests_hold(requests: object) -> bool:
    """Whether the section gives each namespace's operations, each the members of its request, each the actions of one
    other namespace its service makes as the caller, each once with the ARN formats of the resources it is on, as
    `_destination_role_actions_hold` reads them, and the endpoint of the service making it."""
    def made_of_another(namespace: str, entries: object) -> bool:
        if not isinstance(entries, list) or not entries or not isinstance(entries[0], dict):
            return False
        if not all(isinstance(entry, dict) and isinstance(entry.get("endpoint"), str)
                   and HEADER_NAME_RE.match(entry["endpoint"]) for entry in entries):
            return False
        target = str(entries[0].get("action", "")).split(":", 1)[0]
        return target != namespace and _destination_role_actions_hold(
            {target: [{key: value for key, value in entry.items() if key != "endpoint"} for entry in entries]})

    return isinstance(requests, dict) and all(
        isinstance(operations, dict) and operations and all(
            isinstance(operation, str) and re.match(r"^[A-Z][A-Za-z0-9]+$", operation)
            and isinstance(members, dict) and members and all(
                isinstance(member, str) and re.match(r"^[A-Z][A-Za-z0-9]+$", member)
                and made_of_another(namespace, entries)
                for member, entries in members.items())
            for operation, members in operations.items())
        for namespace, operations in requests.items())


def _caller_requests_hold(requests: object) -> bool:
    """Whether the section gives each namespace's operations, each the other namespaces its service makes requests of
    as the caller, each their actions, each once with the ARN formats of the resources it is on, none for an action on
    none, and the endpoint of the service making it."""
    def entries_hold(space: str, entries: object) -> bool:
        return isinstance(entries, list) and bool(entries) and all(
            isinstance(entry, dict) and set(entry) == {"action", "arnFormats", "endpoint"}
            and HEADER_NAME_RE.match(str(entry["endpoint"])) and isinstance(entry["action"], str)
            and ACTION_RE.match(entry["action"]) and entry["action"].split(":", 1)[0] == space
            and isinstance(entry["arnFormats"], list)
            and all(isinstance(each, str) and each.startswith("arn:${Partition}:") for each in entry["arnFormats"])
            for entry in entries) and len({entry["action"] for entry in entries}) == len(entries)

    return isinstance(requests, dict) and all(
        isinstance(operations, dict) and operations and all(
            isinstance(operation, str) and re.match(r"^[A-Z][A-Za-z0-9]+$", operation)
            and isinstance(spaces, dict) and spaces and all(
                isinstance(space, str) and space != namespace and entries_hold(space, entries)
                for space, entries in spaces.items())
            for operation, spaces in operations.items())
        for namespace, operations in requests.items())


def _caller_run_checks_hold(checks: object) -> bool:
    """Whether the section gives each namespace's operations, each what its service checks again of the caller while
    it runs: an action of its own with the ARN formats of the resources it is on, or another namespace whose requests
    on what its resource holds are, with, where given, the other namespaces whose requests fail with its code too,
    each with a failure code of its own."""
    def check_holds(namespace: str, check: object) -> bool:
        if not isinstance(check, dict) or not re.match(r"^[A-Z][A-Za-z0-9]+$", str(check.get("failureCode", ""))):
            return False
        if set(check) == {"action", "arnFormats", "failureCode"}:
            formats = check["arnFormats"]
            return (ACTION_CODE_RE.match(str(check["action"])) is not None
                    and str(check["action"]).split(":", 1)[0] == namespace and isinstance(formats, list)
                    and bool(formats) and all(isinstance(each, str) and each.startswith("arn:") for each in formats))
        if set(check) - {"through"} != {"held", "failureCode"} or not isinstance(check["held"], str) \
                or re.match(r"^[a-z0-9-]+$", check["held"]) is None or check["held"] == namespace:
            return False
        through = check.get("through")
        return "through" not in check or (
            isinstance(through, list) and bool(through) and len(set(map(str, through))) == len(through)
            and all(isinstance(each, str) and re.match(r"^[a-z0-9-]+$", each) is not None
                    and each not in {namespace, check["held"]} for each in through))

    return isinstance(checks, dict) and all(
        isinstance(operations, dict) and operations and all(
            isinstance(operation, str) and re.match(r"^[A-Z][A-Za-z0-9]+$", operation)
            and isinstance(entries, list) and entries and all(check_holds(namespace, entry) for entry in entries)
            and len({entry["failureCode"] for entry in entries}) == len(entries)
            for operation, entries in operations.items())
        for namespace, operations in checks.items())


def _regional_service_principals_hold(principals: object) -> bool:
    """Whether the section gives at least one service, in order, each with the principal of each of its Regions, in
    order, a principal naming its Region."""
    if not isinstance(principals, dict) or not principals or list(principals) != sorted(principals):
        return False
    for service, by_region in principals.items():
        if not SERVICE_PRINCIPAL_RE.match(str(service)) or not isinstance(by_region, dict) or not by_region \
                or list(by_region) != sorted(by_region):
            return False
        if not all(isinstance(principal, str) and region in principal.split(".")
                   for region, principal in by_region.items()):
            return False
    return True


def _service_key_uses_hold(uses: object) -> bool:
    """Whether the section maps each service, none where the Service Reference read has no AMP, to at least one
    request, each an action, the resource type it acts on, the resource type whose ARN its request carries, and a
    request carrying that ARN as `${Arn}` in a value, with no other placeholder and none in a member's name. The Java
    loader refuses a file whose section is empty."""
    if not isinstance(uses, dict):
        return False
    for service, requests in uses.items():
        if not isinstance(service, str) or not isinstance(requests, list) or not requests:
            return False
        for use in requests:
            if not isinstance(use, dict) or set(use) != {"action", "type", "of", "request"}:
                return False
            if not isinstance(use["action"], str) or not ACTION_RE.match(use["action"]) \
                    or not isinstance(use["type"], str) or not use["type"] or not isinstance(use["of"], str) \
                    or not use["of"] or not isinstance(use["request"], dict) or not _carries_arn(use["request"]):
                return False
    return True


def _carries_arn(request: dict) -> bool:
    """Whether `request` writes `${Arn}` in at least one of its values, no other placeholder in any, and none in a
    member's name, as `IamAuthorizedActions.ServiceKeyUse.requestFor` fills only values."""
    names, values = [], []

    def walk(node: object) -> None:
        if isinstance(node, dict):
            names.extend(str(name) for name in node)
            for value in node.values():
                walk(value)
        elif isinstance(node, list):
            for value in node:
                walk(value)
        elif isinstance(node, str):
            values.append(node)

    walk(request)
    placeholders = [found for value in values for found in re.findall(r"\$\{([^}]*)}", value)]
    return "Arn" in placeholders and set(placeholders) == {"Arn"} and not any("${" in name for name in names)


def _exporter_grants_hold(grants: object) -> bool:
    """Whether the exporter section gives each exporter's request member its actions, each once on a resource type with
    one ARN format and the member it is decided for: one action on the resource the exporter's configuration names, and
    each other on a format holding that one's variables and naming one more, the variable it carries."""
    def variables(arn_format: str) -> set[str]:
        return set(re.findall(r"\$\{(\w+)}", arn_format))

    if not isinstance(grants, dict):
        return False
    for member, entries in grants.items():
        if not NAME_RE.match(str(member)) or not isinstance(entries, list) or not entries \
                or not all(isinstance(entry, dict) and {"action", "type", "arnFormat", "member"} <= set(entry)
                           and set(entry) <= {"action", "type", "arnFormat", "member", "name"}
                           and ACTION_RE.match(str(entry["action"])) and isinstance(entry["type"], str)
                           and str(entry["arnFormat"]).startswith("arn:${Partition}:")
                           and NAME_RE.match(str(entry["member"])) for entry in entries):
            return False
        actions = [entry["action"] for entry in entries]
        named = [entry for entry in entries if "name" not in entry]
        if len(set(actions)) != len(actions) or len(named) != 1:
            return False
        held = variables(named[0]["arnFormat"])
        if not all(variables(entry["arnFormat"]) == held | {entry["name"]} and entry["name"] not in held
                   for entry in entries if "name" in entry):
            return False
    return True


def _resource_policy_actions_hold(policies: object) -> bool:
    """Whether the resource policy actions section gives each of a namespace's resource types the actions of that
    namespace its policy may allow, each once."""
    return isinstance(policies, dict) and all(
        re.fullmatch(r"[a-z][a-z0-9-]*", str(namespace)) and isinstance(types, dict) and types
        and all(HEADER_NAME_RE.match(str(name)) and isinstance(actions, list) and actions
                and len(set(map(str, actions))) == len(actions)
                and all(ACTION_RE.match(str(action)) and str(action).startswith(f"{namespace}:") for action in actions)
                for name, actions in types.items())
        for namespace, types in policies.items())


def _broker_actions_hold(brokers: object) -> bool:
    """Whether the broker section gives a namespace an action of its own and the resource it is checked on for each
    MQTT request, flag and delivery."""
    return isinstance(brokers, dict) and all(
        re.fullmatch(r"[a-z][a-z0-9-]*", str(namespace)) and isinstance(checks, dict) and checks
        and all(re.fullmatch(r"[A-Z]+|delivery", str(kind)) and isinstance(check, dict)
                and set(check) == {"action", "resource"} and ACTION_RE.match(str(check["action"]))
                and str(check["action"]).startswith(f"{namespace}:")
                and BROKER_RESOURCE_RE.fullmatch(str(check["resource"])) for kind, check in checks.items())
        for namespace, checks in brokers.items())


def _graphql_invocation_holds(invocation: object) -> bool:
    """Whether the GraphQL section is empty or gives one action."""
    return invocation == {} or isinstance(invocation, dict) and set(invocation) == {"action"} \
        and ACTION_RE.match(str(invocation["action"])) is not None


def _credential_operations_hold(namespaces: object) -> bool:
    """Whether the credential operations section gives an operation, for each choice of its request's members, the
    operation whose permission the credentials it connects with need, no two choices alike."""
    return isinstance(namespaces, dict) and all(
        re.fullmatch(r"[a-z][a-z0-9-]*", str(namespace)) and isinstance(operations, dict) and operations
        and all(re.fullmatch(r"[A-Z]\w*", str(name)) and isinstance(entries, list) and entries
                and all(isinstance(entry, dict) and set(entry) == {"members", "operation"}
                        and isinstance(entry["members"], list) and entry["members"]
                        and all(re.fullmatch(r"[A-Z]\w*", str(member)) for member in entry["members"])
                        and ACTION_RE.match(str(entry["operation"])) for entry in entries)
                and len({tuple(entry["members"]) for entry in entries}) == len(entries)
                for name, entries in operations.items())
        for namespace, operations in namespaces.items())


def _client_actions_hold(namespaces: object) -> bool:
    """Whether the client actions section gives a namespace an action of its own for each resource type."""
    return isinstance(namespaces, dict) and all(
        isinstance(types, dict) and types
        and all(isinstance(kind, str) and kind and ACTION_RE.match(str(action)) is not None
                and action.startswith(f"{namespace}:") for kind, action in types.items())
        for namespace, types in namespaces.items())


def _cluster_policy_refusals_hold(refusals: object) -> bool:
    """Whether the cluster policy section gives a namespace the enumeration values of its clusters whose policy may not
    allow actions of another namespace, each an enumeration's name, its value and that namespace."""
    return isinstance(refusals, dict) and all(
        re.fullmatch(r"[a-z][a-z0-9-]*", str(namespace)) and isinstance(entries, list) and entries
        and all(isinstance(entry, dict) and set(entry) == {"shape", "value", "namespace"}
                and re.fullmatch(r"[A-Z]\w*", str(entry["shape"])) and isinstance(entry["value"], str)
                and entry["value"]
                and re.fullmatch(r"[a-z][a-z0-9-]*", str(entry["namespace"])) and entry["namespace"] != namespace
                for entry in entries)
        for namespace, entries in refusals.items())


def _web_identity_session_holds(session: object) -> bool:
    """Whether the web identity session section is a naming, a limiting and an authorizing claim, each a claim URL with
    the request member it stands beside and its error codes, the limiting one with its least and most seconds, and the
    authorizing one with the key it sets, the key's two values and a one-character delimiter."""
    if not isinstance(session, dict) or set(session) != {"name", "duration", "role"}:
        return False
    name, duration, role = session["name"], session["duration"], session["role"]
    if not isinstance(name, dict) or set(name) != {"claim", "member", "refused", "invalid"} \
            or not isinstance(duration, dict) or set(duration) != {"claim", "member", "least", "most", "invalid"} \
            or not isinstance(role, dict) \
            or set(role) != {"claim", "member", "invalid", "key", "authorized", "unclaimed", "delimiter"}:
        return False
    texts = [name[key] for key in name] + [duration[key] for key in ("claim", "member", "invalid")] \
        + [role[key] for key in role]
    return all(isinstance(text, str) and text for text in texts) \
        and all(SESSION_CLAIM_RE.match(claim) for claim in (name["claim"], duration["claim"], role["claim"])) \
        and all(isinstance(duration[key], int) and not isinstance(duration[key], bool) for key in ("least", "most")) \
        and 0 < duration["least"] < duration["most"] \
        and re.match(r"^sts:[A-Za-z]+$", role["key"]) is not None \
        and {role["authorized"], role["unclaimed"]} == {"true", "false"} \
        and len(role["delimiter"]) == 1 and not role["delimiter"].isalnum()


def _stepfunctions_tasks_hold(tasks: object) -> bool:
    """Whether a Step Functions task's needs are the operations of the same namespace each integration API calls and a
    thing's ARN named directly calls, the
    checks of an HTTP Task, each an action on a resource type with the field each of its keys is read from, the action
    a task's role is assumed with, each of its keys the ARN of a namespace's resource type, what a .sync task needs
    besides its own call (`_stepfunctions_sync_hold`), and what a Distributed Map needs, by purpose, each an action on
    a resource type."""
    if not isinstance(tasks, dict) or set(tasks) != {"calls", "direct", "http", "assumedRole", "sync",
                                                     "distributedMap"}:
        return False
    calls, http, role, purposes = tasks["calls"], tasks["http"], tasks["assumedRole"], tasks["distributedMap"]
    if not _stepfunctions_sync_hold(tasks["sync"]) or not isinstance(purposes, dict) \
            or DISTRIBUTED_MAP_RUN not in purposes or list(purposes) != sorted(purposes) or not all(
                re.match(r"^[a-z]+$", str(purpose)) and isinstance(checks, list) and checks and all(
                    isinstance(check, dict) and set(check) == {"action", "type"}
                    and ACTION_RE.match(str(check["action"])) and RESOURCE_TYPE_RE.match(str(check["type"]))
                    for check in checks) for purpose, checks in purposes.items()):
        return False
    api_re = re.compile(r"^[a-z0-9][a-z0-9-]*:[a-z][A-Za-z0-9]*$")
    if not all(isinstance(called, dict) and list(called) == sorted(called) and all(
            api_re.match(str(api)) and isinstance(operations, list) and operations
            and all(ACTION_RE.match(str(operation)) and str(operation).split(":", 1)[0] == api.split(":", 1)[0]
                    for operation in operations) for api, operations in called.items())
               for called in (calls, tasks["direct"])) or not calls:
        return False
    checks = http.get("checks") if isinstance(http, dict) else None
    if not isinstance(http, dict) or set(http) != {"resource", "checks"} or not api_re.match(str(http["resource"])) \
            or not isinstance(checks, list) or not checks or not all(
                isinstance(check, dict) and set(check) - {"keys"} == {"action", "type"}
                and ACTION_RE.match(str(check["action"])) and RESOURCE_TYPE_RE.match(str(check["type"]))
                and isinstance(check.get("keys", {}), dict) and all(
                    CONDITION_KEY_RE.match(str(key)) and NAME_RE.match(str(field))
                    for key, field in check.get("keys", {}).items()) for check in checks):
        return False
    return _keyed_request(role)


def _keyed_request(request: object) -> bool:
    """Whether `request` is an action with the condition keys it is given, each with the namespace and the resource
    type of the resource whose ARN it holds, one key at least."""
    keys = request.get("keys") if isinstance(request, dict) else None
    return isinstance(request, dict) and set(request) == {"action", "keys"} \
        and bool(ACTION_RE.match(str(request["action"]))) and isinstance(keys, dict) and bool(keys) and all(
            CONDITION_KEY_RE.match(str(key)) and isinstance(arn, dict) and set(arn) == {"namespace", "type"}
            and NAMESPACE_RE.match(str(arn["namespace"])) and RESOURCE_TYPE_RE.match(str(arn["type"]))
            for key, arn in keys.items())


def _stepfunctions_sync_hold(sync: object) -> bool:
    """Whether what a .sync task needs is a sorted map from its own call's action to the actions, sorted, its polling
    and its cancelling need of the same namespace, and those its events need, one of the three at least."""
    return isinstance(sync, dict) and bool(sync) and list(sync) == sorted(sync) and all(
        ACTION_RE.match(str(own)) and isinstance(needs, dict) and set(needs) == {"poll", "cancel", "events"}
        and any(needs.values()) and all(
            isinstance(actions, list) and actions == sorted(set(actions))
            and all(ACTION_RE.match(str(action)) for action in actions) for actions in needs.values())
        and all(action.split(":", 1)[0] == own.split(":", 1)[0] for action in needs["poll"] + needs["cancel"])
        for own, needs in sync.items())


def _web_identity_claims_hold(claims: object) -> bool:
    """Whether the web identity claims are keys named once, each with the claim it is read from, the one it falls
    back to and whether its session carries it, and the two claims a token's audience is read from, which exactly one
    key reads in their order."""
    if not isinstance(claims, dict) or set(claims) != {"default", "audience"}:
        return False
    rows, audience = claims["default"], claims["audience"]
    if not isinstance(rows, list) or not rows or not isinstance(audience, list) or len(audience) != 2 \
            or not all(isinstance(claim, str) and CLAIM_RE.match(claim) for claim in audience) \
            or audience[0] == audience[1]:
        return False
    if not all(isinstance(row, dict) and set(row) <= {"key", "claim", "otherwise", "session"}
               and {"key", "claim"} <= set(row) and row.get("session", True) is True
               and all(isinstance(value, str) and CLAIM_RE.match(value) for name, value in row.items()
                       if name != "session") for row in rows):
        return False
    keys = [row["key"] for row in rows]
    return len(set(keys)) == len(keys) and [[row["claim"], row.get("otherwise")] for row in rows].count(audience) == 1


def _companion_source_holds(namespace: str, companion: dict) -> bool:
    """Whether a companion names where its value comes from: a request member, or a SAML attribute or a token claim
    with the namespace's key the value is present in the request as. One every request needs names none, and where it
    is checked on `*` (`anyResource`), each condition key the request carries for it, from a member of the request as
    the request carries it or as a value (`keys`)."""
    fields = set(companion) - {"action", "carried", "callerPolicyWhenChained"}
    # A caller may have another action instead (`or`): AppSync's SetWebACL in place of its AssociateWebACL.
    if "or" in fields:
        other = companion["or"]
        if not isinstance(other, list) or not other or other != sorted(set(map(str, other))) \
                or not all(ACTION_RE.match(str(action)) and action.split(":", 1)[0]
                           == str(companion.get("action")).split(":", 1)[0] for action in other):
            return False
        fields -= {"or"}
    # One a member of the request sets by naming a resource of some types of the namespace (`memberTypes`), checked on
    # `*` or on what another member names: a web ACL put on an Amplify app needs wafv2:PutPermissionPolicy on the web
    # ACL.
    if "memberTypes" in fields:
        kinds = companion["memberTypes"]
        if not isinstance(kinds, list) or not kinds or kinds != sorted(set(map(str, kinds))) \
                or not all(RESOURCE_TYPE_RE.fullmatch(str(kind)) for kind in kinds) \
                or not NAME_RE.match(str(companion.get("member"))):
            return False
        fields -= {"memberTypes"}
        if fields == {"member", "anyResource", "keys"}:
            return _anywhere_holds(companion)
    # A value of the member may choose what is checked on what another names: a list of the Amplify apps a web ACL is
    # for needs wafv2:GetWebACL on it.
    if fields == {"member", "values", "on", "types"}:
        values = companion["values"]
        if not isinstance(values, list) or not values or not all(isinstance(value, str) and value for value in values):
            return False
        fields -= {"values"}
    if fields == {"always"}:
        return companion["always"] is True and "carried" not in companion
    if fields == {"always", "anyResource", "keys"}:
        return companion["always"] is True and _anywhere_holds(companion)
    # One checked on the resource a key of the namespace holds the ARN of, where the request names it (a Converse
    # applying a guardrail needs bedrock:ApplyGuardrail on it).
    if fields == {"keyResource"}:
        return "carried" not in companion and str(companion["keyResource"]).startswith(namespace + ":") \
            and bool(CONDITION_KEY_RE.match(str(companion["keyResource"])))
    # One a member of the request sets, at a path into its body or in a label of its URI, to one of some values where
    # it names any, checked on `*` (a Bedrock organization's storage needs organizations:DescribeOrganization), or on
    # the resources of `types` the members `on` name, at paths into the body or labels of the URI (a RetrieveAndGenerate
    # reranking needs bedrock:InvokeModel on its reranker and generating models, a Converse naming a prompt
    # bedrock:RenderPrompt on it).
    if fields in ({"member", "anyResource", "keys"}, {"member", "values", "anyResource", "keys"}):
        values = companion.get("values", [""])
        member = str(companion["member"])
        return bool(COMPANION_MEMBER_RE.match(member) or QUERY_MEMBER_RE.match(member) and "values" in companion) \
            and (member.startswith(("/", "?")) or "." in member
                 or "values" in companion and bool(NAME_RE.match(member))) \
            and _anywhere_holds(companion) \
            and isinstance(values, list) and bool(values) and all(isinstance(value, str) for value in values)
    # One a member of the request sets to a value naming a Region, checked on the resource of `types` the operation
    # acts on in that Region (`regions`), with each condition key the request carries for it (`keys`): an SES
    # CreateEmailIdentity replicating a parent identity's signing key needs ses:ReplicateEmailIdentityDkimSigningKey on
    # the parent identity, in the parent's Region, with ses:ReplicaRegion the Region the request is sent to.
    if fields == {"member", "regions", "types", "keys"}:
        regions, types = companion["regions"], companion["types"]
        return bool(COMPANION_MEMBER_RE.match(str(companion["member"]))) and "." in str(companion["member"]) \
            and isinstance(regions, dict) and bool(regions) and list(regions) == sorted(regions) \
            and all(isinstance(value, str) and bool(value.strip()) and isinstance(region, str)
                    and bool(REGION_ID_RE.match(region)) for value, region in regions.items()) \
            and isinstance(types, list) and bool(types) and types == sorted(set(types)) \
            and all(isinstance(kind, str) and RESOURCE_TYPE_RE.fullmatch(kind) for kind in types) \
            and _companion_keys_hold(companion["keys"])
    # Or one whose member's value is the Region itself, whichever it is (`namesRegion`): a DynamoDB UpdateTable adding a
    # replica needs dynamodb:CreateTableReplica on the table in the Region its replica's RegionName gives.
    if fields == {"member", "namesRegion", "types", "keys"}:
        types = companion["types"]
        return companion["namesRegion"] is True and bool(COMPANION_MEMBER_RE.match(str(companion["member"]))) \
            and "." in str(companion["member"]) \
            and isinstance(types, list) and bool(types) and types == sorted(set(types)) \
            and all(isinstance(kind, str) and RESOURCE_TYPE_RE.fullmatch(kind) for kind in types) \
            and _companion_keys_hold(companion["keys"])
    # And the action may have its own service make a request of another as the caller (`forwarded`), on what the record
    # of the resource holds: reading the secret of a subscription filter's OTLP endpoint needs kms:Decrypt on its key.
    if fields - {"forwarded"} == {"member", "on", "types"}:
        on, types = companion["on"], companion["types"]
        return ("forwarded" not in fields
                or _companion_forwarded_holds(str(companion.get("action")), companion["forwarded"])) \
            and bool(COMPANION_MEMBER_RE.match(str(companion["member"]))) \
            and isinstance(on, list) and bool(on) and on == sorted(set(on)) \
            and all(isinstance(path, str) and COMPANION_MEMBER_RE.match(path) for path in on) \
            and isinstance(types, list) and bool(types) and types == sorted(set(types)) \
            and all(isinstance(kind, str) and RESOURCE_TYPE_RE.fullmatch(kind) for kind in types)
    # One the resource the request names holds a value of, a member of its record (API Gateway's DeleteDomainName needs
    # apigateway:RemoveCertificateFromDomain where the domain name holds a truststore), checked on the resource, or
    # with `types` on what the member names of those types (a PublishPortal needs apigateway:GetPortalProduct on the
    # products its portal includes).
    # A flag of the request may call for it on what the record holds there (an RDS DeleteDBCluster setting
    # DeleteDBInstances needs rds:DeleteDBInstance on each instance its cluster's DBClusterMembers name), the held
    # member one of each of a list's entries.
    # One attaching or removing a policy of a fixed name carries the key naming it (`keys`), as stopping a cross-account
    # replica's replication does.
    # Or one checked on `*` where what the record holds there is of `types` (a SwitchoverBlueGreenDeployment of a
    # deployment whose `Source` is a DB instance needs rds:PromoteReadReplica).
    if fields == {"held", "types", "anyResource", "keys"}:
        types = companion["types"]
        return bool(NAME_RE.match(str(companion["held"]))) and _anywhere_holds(companion) \
            and isinstance(types, list) and bool(types) and types == sorted(set(types)) \
            and all(isinstance(kind, str) and RESOURCE_TYPE_RE.fullmatch(kind) for kind in types)
    # Or, with a member alone, by a request giving it any value (a ModifyDBClusterGroup changing the engine version
    # needs rds:ModifyDBCluster on each member cluster).
    if fields in ({"held"}, {"held", "keys"}, {"held", "types"}, {"held", "types", "member", "values"},
                  {"held", "types", "member"}):
        types = companion.get("types", ["Held"])
        values = companion.get("values", ["true"])
        held = str(companion["held"]).split(".")
        return len(held) <= 2 and all(NAME_RE.match(part) for part in held) \
            and _companion_keys_hold(companion.get("keys", {})) \
            and ("member" not in fields or bool(NAME_RE.match(str(companion["member"])))) \
            and isinstance(values, list) and values == ["true"] \
            and isinstance(types, list) and bool(types) and types == sorted(set(types)) \
            and all(isinstance(kind, str) and RESOURCE_TYPE_RE.fullmatch(kind) for kind in types)
    if fields == {"member", "keys"}:
        return bool(NAME_RE.match(str(companion["member"]))) and bool(companion["keys"]) \
            and _companion_keys_hold(companion["keys"])
    if "member" in fields and fields <= {"member", "header", "values", "default", "source", "copied", "types"}:
        if "types" in fields:
            types = companion["types"]
            if not isinstance(types, list) or not types or any(
                    not isinstance(kind, str) or not RESOURCE_TYPE_RE.fullmatch(kind) for kind in types) \
                    or types != sorted(set(types)):
                return False
        values = companion.get("values", [""])
        member = str(companion["member"])
        # A path into the request, or a key of the OpenAPI definition it imports, names no header, nor what a session
        # carries, which is a member of its own.
        paths = "header" not in fields and "carried" not in companion
        # A member of the URI's query, as a request condition key names it, is read for its values only.
        query = paths and "values" in fields and bool(QUERY_MEMBER_RE.match(member))
        return bool(NAME_RE.match(member) or query or paths and (COMPANION_MEMBER_RE.match(member)
                                                                 or OPENAPI_EXTENSION_RE.match(member))) \
            and ("header" not in fields or bool(HEADER_NAME_RE.match(str(companion["header"])))) \
            and isinstance(values, list) and bool(values) and all(isinstance(value, str) for value in values) \
            and ("default" not in fields or "values" in fields and isinstance(companion["default"], str)
                 and bool(companion["default"].strip())) \
            and companion.get("source", True) is True and companion.get("copied", True) is True
    source = fields - {"key"}
    return "key" in fields and source in ({"attribute"}, {"claim"}) \
        and str(companion[source.pop()]).startswith("https://") \
        and str(companion["key"]).startswith((namespace + ":", "aws:"))


def _anywhere_holds(companion: dict) -> bool:
    """Whether a companion checked on `*` is so checked, carrying each condition key the request carries for it, from a
    member of the request as the request carries it or as a value (`keys`)."""
    return companion["anyResource"] is True and "carried" not in companion and _companion_keys_hold(companion["keys"])


def _companion_keys_hold(keys: object) -> bool:
    """Whether a companion's condition keys are each read from a member of the request as the request carries it, as
    one value, or as the Region the request is sent to (`region`)."""
    return isinstance(keys, dict) and all(
        isinstance(key, str) and CONDITION_KEY_RE.match(key) and isinstance(given, dict) and len(given) == 1
        and (given == {"region": True} or set(given) <= {"member", "value"}
             and isinstance(next(iter(given.values())), str) and bool(next(iter(given.values())).strip()))
        for key, given in keys.items())


def _unscoped_problems(unscoped: object, routed: list[str]) -> list[str]:
    """Problems with the actions without resource types: one sorted list of usable names for each scope whose
    routes are read, and for no other."""
    if not isinstance(unscoped, dict):
        return ["actionsWithoutResourceTypes is missing"]
    problems = []
    if list(unscoped) != routed:
        problems.append(f"actionsWithoutResourceTypes lists {list(unscoped)}, not the scopes rest-routes.json reads "
                        f"routes for, {routed}")
    for namespace, actions in unscoped.items():
        if not isinstance(actions, list) or not all(isinstance(action, str) and ACTION_NAME_RE.match(action)
                                                    for action in actions):
            problems.append(f"actionsWithoutResourceTypes.{namespace} is not a list of action names")
        elif actions != sorted(set(actions)):
            problems.append(f"actionsWithoutResourceTypes.{namespace} is not sorted, or repeats an action")
    return problems


def _by_method_problems(by_method: object, routed: list[str], methods: dict[str, dict[str, list[str]]] | None,
                        renamed: dict) -> list[str]:
    """Problems with the operations authorized by method: for each routed scope listing any, a sorted list of
    usable names, none of them also given an action of another name, and each, when the routes are known, an
    operation a route of its scope serves."""
    if not isinstance(by_method, dict):
        return ["authorizedByMethod is missing"]
    problems = []
    if list(by_method) != sorted(by_method):
        problems.append("authorizedByMethod is not sorted by scope")
    for scope, operations in by_method.items():
        if scope not in routed:
            problems.append(f"authorizedByMethod lists {scope}, a scope rest-routes.json reads no routes for")
        if not isinstance(operations, list) or not operations or not all(
                isinstance(operation, str) and NAME_RE.match(operation) for operation in operations):
            problems.append(f"authorizedByMethod.{scope} is not a list of operation names")
            continue
        if operations != sorted(set(operations)):
            problems.append(f"authorizedByMethod.{scope} is not sorted, or repeats an operation")
        for operation in operations:
            if operation in (renamed.get(scope) or {}):
                problems.append(f"{scope}:{operation} is authorized by method and as {renamed[scope][operation]}")
            if methods is not None and operation not in methods.get(scope, {}):
                problems.append(f"authorizedByMethod lists {scope}:{operation}, which no route of {scope} serves")
    return problems


def verify_by_method_against(vendored: dict[str, list[str]],
                             upstream: dict[str, list[str]]) -> tuple[list[str], list[str]]:
    """The operations the vendored file authorizes by method that AWS no longer lists with their routes' methods,
    and those it has since added.

    A listed operation AWS no longer authorizes by its method is a failure: its request would be checked as an
    action AWS does not check for it. One AWS has added stays authorized as its own name until the next sync.
    """
    untrue = [f"AWS no longer authorizes {scope}:{operation} by the methods of its routes"
              for scope, operations in vendored.items() for operation in operations
              if operation not in upstream.get(scope, [])]
    added = sorted(f"{scope}:{operation} by method" for scope, operations in upstream.items()
                   for operation in operations if operation not in vendored.get(scope, []))
    return untrue, added


def verify_against(vendored: dict[str, dict[str, str]],
                   upstream: dict[str, dict[str, str]]) -> tuple[list[str], list[str]]:
    """What the vendored file claims and AWS does not, and what AWS has since added.

    A claim AWS no longer makes is a failure: the operation would be authorized as an action AWS
    does not check for it. An entry AWS has added only means the file is behind.
    """
    untrue: list[str] = []
    added: list[str] = []
    for namespace, operations in vendored.items():
        for operation, action in operations.items():
            actual = upstream.get(namespace, {}).get(operation)
            if actual != action:
                untrue.append(f"AWS does not authorize {namespace}:{operation} as {action}"
                              + (f" but as {actual}" if actual else ""))
    for namespace, operations in upstream.items():
        for operation, action in operations.items():
            if operation not in vendored.get(namespace, {}):
                added.append(f"{namespace}:{operation} -> {action}")
    return untrue, sorted(added)


def verify_unscoped_against(vendored: dict[str, list[str]],
                            upstream: dict[str, list[str]]) -> tuple[list[str], list[str]]:
    """The actions the vendored file lists without resource types that AWS gives one or no longer has, and those
    AWS has since added without one.

    A listed action AWS gives a resource type is a failure: a request would be checked on `*` where AWS checks
    the resource. One AWS has added only leaves its route unchecked until the next sync.
    """
    untrue = [f"AWS gives {namespace}:{action} a resource type, or no longer has it"
              for namespace, actions in vendored.items() for action in actions
              if action not in upstream.get(namespace, [])]
    added = sorted(f"{namespace}:{action}" for namespace, actions in upstream.items() for action in actions
                   if action not in vendored.get(namespace, []))
    return untrue, added


def _unscoped_count(document: dict) -> str:
    """How many actions without resource types the document lists, over how many scopes."""
    unscoped = document["actionsWithoutResourceTypes"]
    return (f"{sum(len(actions) for actions in unscoped.values())} actions without resource types over "
            f"{len(unscoped)} routed scopes")


def _routes(routes: Path) -> dict:
    """The vendored REST routes."""
    return json.loads(routes.read_text(encoding="utf-8"))


def _by_method_count(document: dict) -> str:
    """How many operations the document authorizes by method, over how many scopes."""
    by_method = document["authorizedByMethod"]
    return (f"{sum(len(operations) for operations in by_method.values())} operations authorized by method over "
            f"{len(by_method)} scopes")


def _shown(path: Path) -> Path:
    """The path relative to the repository when it is inside it, as the messages print it."""
    try:
        return path.resolve().relative_to(REPO_ROOT)
    except ValueError:
        return path


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true",
                        help="offline: validate the shape of the vendored file")
    parser.add_argument("--verify", action="store_true",
                        help="online: nothing in the vendored file is invented")
    parser.add_argument("--source-dir", type=Path, default=None,
                        help="read saved <service>.json reference files instead of fetching them")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    parser.add_argument("--routes", type=Path, default=ROUTES, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    if args.check:
        if not args.output.exists():
            print(f"error: {args.output} does not exist", file=sys.stderr)
            return 1
        document = json.loads(args.output.read_text(encoding="utf-8"))
        routes = _routes(args.routes)
        scopes = document.get("scopeNamespaces") or {}
        problems = validate(document, routed_namespaces(routes, scopes), route_methods(routes, scopes))
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        if problems:
            return 1
        entries = sum(len(operations) for operations in document["authorizedActions"].values())
        print(f"{_shown(args.output)} is well-formed "
              f"({entries} operations over {len(document['authorizedActions'])} namespaces, "
              f"{_unscoped_count(document)}, {_by_method_count(document)})")
        return 0

    if args.verify:
        if not args.output.exists():
            print(f"error: {args.output} does not exist", file=sys.stderr)
            return 1
        vendored_document = json.loads(args.output.read_text(encoding="utf-8"))
        vendored = vendored_document["authorizedActions"]
        unscoped = vendored_document.get("actionsWithoutResourceTypes") or {}
        by_method = vendored_document.get("authorizedByMethod") or {}
        try:
            documents, provenance = fetch_references(args.source_dir)
            page = load_s3_required()
            if args.source_dir is None:
                # The page the vendored copy was taken from must still say what the copy does.
                import fetch_s3_required_actions
                live = fetch_s3_required_actions.read_page(fetch_s3_required_actions.fetch_url(
                    fetch_s3_required_actions.PAGE))
                if live != page:
                    print(f"error: {S3_REQUIRED.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_s3_required_actions.PAGE} does (run tools/aws/fetch_s3_required_actions.py)",
                          file=sys.stderr)
                    return 1
            source_identity = load_source_identity()
            session_tags = load_session_tags()
            if args.source_dir is None and session_tags is not None:
                import fetch_sts_session_tags
                if fetch_sts_session_tags.stale(session_tags, fetch_sts_session_tags.fetch_url(
                        fetch_sts_session_tags.PAGE)):
                    print(f"error: {SESSION_TAGS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_sts_session_tags.PAGE} does (run tools/aws/fetch_sts_session_tags.py)",
                          file=sys.stderr)
                    return 1
            claim_keys = load_web_identity_claims()
            if args.source_dir is None and claim_keys is not None:
                import fetch_sts_oidc_claim_keys
                if fetch_sts_oidc_claim_keys.stale(claim_keys, *fetch_sts_oidc_claim_keys.fetch_all()):
                    print(f"error: {WEB_IDENTITY_CLAIMS.relative_to(REPO_ROOT)} no longer says what the IAM user "
                          f"guide does (run tools/aws/fetch_sts_oidc_claim_keys.py)", file=sys.stderr)
                    return 1
            shared_providers = load_shared_oidc_providers()
            if args.source_dir is None:
                import fetch_iam_shared_oidc_providers
                if fetch_iam_shared_oidc_providers.stale(shared_providers, fetch_iam_shared_oidc_providers.fetch_url(
                        fetch_iam_shared_oidc_providers.PAGE)):
                    print(f"error: {SHARED_OIDC_PROVIDERS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_iam_shared_oidc_providers.PAGE} does (run "
                          f"tools/aws/fetch_iam_shared_oidc_providers.py)", file=sys.stderr)
                    return 1
            cognito_guide = load_cognito_guide()
            if args.source_dir is None:
                import fetch_cognito_guide
                if fetch_cognito_guide.stale(cognito_guide, *fetch_cognito_guide.fetch_all()):
                    print(f"error: {COGNITO_GUIDE.relative_to(REPO_ROOT)} no longer says what the Amazon Cognito "
                          f"developer guide and AWS's evaluation suite do (run tools/aws/fetch_cognito_guide.py)",
                          file=sys.stderr)
                    return 1
            rolesanywhere_guide = load_rolesanywhere_guide()
            if args.source_dir is None:
                if fetch_rolesanywhere_guide.stale(rolesanywhere_guide, *fetch_rolesanywhere_guide.fetch_all()):
                    print(f"error: {ROLESANYWHERE_GUIDE.relative_to(REPO_ROOT)} no longer says what the IAM Roles "
                          f"Anywhere User Guide does (run tools/aws/fetch_rolesanywhere_guide.py)", file=sys.stderr)
                    return 1
            appsync_guide = load_appsync_guide()
            if args.source_dir is None:
                import fetch_appsync_guide
                if fetch_appsync_guide.stale(appsync_guide, fetch_appsync_guide.fetch_all()):
                    print(f"error: {APPSYNC_GUIDE.relative_to(REPO_ROOT)} no longer says what the AWS AppSync GraphQL "
                          f"Developer Guide does (run tools/aws/fetch_appsync_guide.py)", file=sys.stderr)
                    return 1
            quicksight_guide = load_quicksight_guide()
            if args.source_dir is None:
                import fetch_quicksight_guide
                if fetch_quicksight_guide.stale(quicksight_guide, fetch_quicksight_guide.fetch_all()):
                    print(f"error: {QUICKSIGHT_GUIDE.relative_to(REPO_ROOT)} no longer says what the Amazon Quick "
                          f"Sight Developer Guide does (run tools/aws/fetch_quicksight_guide.py)", file=sys.stderr)
                    return 1
            secret_reader_policies = load_secret_reader_policies()
            if args.source_dir is None:
                import fetch_dms_guide
                import fetch_redshift_database_guide
                import fetch_redshift_management_guide
                for fetcher, path in ((fetch_dms_guide, DMS_GUIDE), (fetch_redshift_database_guide,
                                                                     REDSHIFT_DATABASE_GUIDE),
                                      (fetch_redshift_management_guide, REDSHIFT_MANAGEMENT_GUIDE)):
                    if fetcher.stale(json.loads(path.read_text(encoding="utf-8")), fetcher.fetch_all()):
                        print(f"error: {path.relative_to(REPO_ROOT)} no longer says what its guide does (run "
                              f"{fetcher.FETCHER})", file=sys.stderr)
                        return 1
            apigateway_guide = load_apigateway_guide()
            if args.source_dir is None:
                import fetch_apigateway_guide
                if fetch_apigateway_guide.stale(apigateway_guide, fetch_apigateway_guide.fetch_all()):
                    print(f"error: {APIGATEWAY_GUIDE.relative_to(REPO_ROOT)} no longer says what the Amazon API "
                          f"Gateway Developer Guide does (run tools/aws/fetch_apigateway_guide.py)", file=sys.stderr)
                    return 1
            cfn_template_reference = load_cfn_template_reference()
            if args.source_dir is None:
                import fetch_cfn_template_reference
                if fetch_cfn_template_reference.stale(cfn_template_reference, fetch_cfn_template_reference.fetch_all()):
                    print(f"error: {CFN_TEMPLATE_REFERENCE.relative_to(REPO_ROOT)} no longer says what the AWS "
                          f"CloudFormation Template Reference does (run tools/aws/fetch_cfn_template_reference.py)",
                          file=sys.stderr)
                    return 1
            autoscaling_guide = load_autoscaling_guide()
            if args.source_dir is None:
                import fetch_autoscaling_guide
                if fetch_autoscaling_guide.stale(autoscaling_guide, fetch_autoscaling_guide.fetch_all()):
                    print(f"error: {AUTOSCALING_GUIDE.relative_to(REPO_ROOT)} no longer says what the Amazon EC2 Auto "
                          f"Scaling User Guide does (run tools/aws/fetch_autoscaling_guide.py)", file=sys.stderr)
                    return 1
            dsql_guide = load_dsql_guide()
            if args.source_dir is None:
                import fetch_dsql_guide
                if fetch_dsql_guide.stale(dsql_guide, fetch_dsql_guide.fetch_all()):
                    print(f"error: {DSQL_GUIDE.relative_to(REPO_ROOT)} no longer says what the Amazon Aurora DSQL "
                          f"User Guide does (run tools/aws/fetch_dsql_guide.py)", file=sys.stderr)
                    return 1
            web_session = load_web_identity_session()
            if args.source_dir is None:
                import fetch_sts_web_identity_session_claims
                if fetch_sts_web_identity_session_claims.stale(web_session,
                                                               *fetch_sts_web_identity_session_claims.fetch_all()):
                    print(f"error: {WEB_IDENTITY_SESSION.relative_to(REPO_ROOT)} no longer says what the AWS STS API "
                          f"reference and the IAM User Guide do (run tools/aws/fetch_sts_web_identity_session_claims.py)",
                          file=sys.stderr)
                    return 1
            s3_api_permissions = load_s3_api_permissions()
            s3tables_required_permissions = load_required_permissions(S3TABLES_REQUIRED_PERMISSIONS)
            dynamodb_required_permissions = load_required_permissions(DYNAMODB_REQUIRED_PERMISSIONS)
            dynamodb_global_tables_permissions = load_dynamodb_global_tables_permissions()
            stepfunctions_version_permissions = load_required_permissions(STEPFUNCTIONS_VERSION_PERMISSIONS)
            encryption_context = load_s3_encryption_context()
            post_object_permissions = load_s3_post_object_permissions()
            principal_grants = load_service_principal_grants()
            if args.source_dir is None:
                import fetch_apigateway_authorization
                import fetch_dynamodb_global_tables_permissions
                import fetch_dynamodb_required_permissions
                import fetch_guide_permissions
                import fetch_s3_api_permissions
                import fetch_s3_encryption_context
                import fetch_s3_object_lambda
                import fetch_s3_post_object_permissions
                import fetch_s3express_permissions
                import fetch_s3tables_required_permissions
                import fetch_service_principal_grants
                import fetch_stepfunctions_version_permissions

                permission_sources = (
                    (APIGATEWAY_AUTHORIZATION, load_apigateway_source(APIGATEWAY_AUTHORIZATION),
                     fetch_apigateway_authorization, fetch_apigateway_authorization.fetch_all,
                     "Service Authorization Reference and API Gateway developer guide"),
                    (S3_API_PERMISSIONS, s3_api_permissions, fetch_s3_api_permissions,
                     fetch_s3_api_permissions.fetch_all, "Amazon S3 API reference"),
                    (S3TABLES_REQUIRED_PERMISSIONS, s3tables_required_permissions,
                     fetch_s3tables_required_permissions, lambda: (fetch_s3tables_required_permissions.fetch_all(),),
                     "S3 Tables API reference"),
                    (VENDORED_OPERATION_SOURCES["s3express"], load_vendored_operation_sources()["s3express"],
                     fetch_s3express_permissions, fetch_s3express_permissions.fetch_all,
                     "S3 user guide and API reference"),
                    (LISTED_OPERATION_SOURCES["s3-object-lambda"],
                     load_vendored_operation_sources(LISTED_OPERATION_SOURCES)["s3-object-lambda"],
                     fetch_s3_object_lambda, lambda: (fetch_s3_object_lambda.fetch_all(),),
                     "Service Authorization Reference and S3 user guide"),
                    (DYNAMODB_REQUIRED_PERMISSIONS, dynamodb_required_permissions, fetch_dynamodb_required_permissions,
                     lambda: (fetch_dynamodb_required_permissions.fetch_all(),), "Amazon DynamoDB API reference"),
                    (DYNAMODB_GLOBAL_TABLES_PERMISSIONS, dynamodb_global_tables_permissions,
                     fetch_dynamodb_global_tables_permissions,
                     lambda: (fetch_dynamodb_global_tables_permissions.fetch_all(),),
                     "Amazon DynamoDB developer guide"),
                    (STEPFUNCTIONS_VERSION_PERMISSIONS, stepfunctions_version_permissions,
                     fetch_stepfunctions_version_permissions, fetch_stepfunctions_version_permissions.fetch_all,
                     "Step Functions developer guide and the AWS evaluation suite"),
                    (S3_ENCRYPTION_CONTEXT, encryption_context, fetch_s3_encryption_context,
                     fetch_s3_encryption_context.fetch_all, "Amazon S3 user guide and API reference"),
                    (S3_POST_OBJECT_PERMISSIONS, post_object_permissions, fetch_s3_post_object_permissions,
                     lambda: (fetch_s3_post_object_permissions.fetch_all(),),
                     "Amazon S3 developer guide and user guide"),
                    (SERVICE_PRINCIPAL_GRANTS, principal_grants, fetch_service_principal_grants,
                     lambda: (fetch_service_principal_grants.fetch_all(),),
                     "IAM user guide and Amazon SES developer guide"),
                    (GUIDE_PERMISSIONS, load_guide_permissions(), fetch_guide_permissions,
                     lambda: (fetch_guide_permissions.fetch_all(),), "user guides"),
                )
                for source, vendored_source, fetcher, fetch, authority in permission_sources:
                    if vendored_source is not None and fetcher.stale(vendored_source, *fetch()):
                        print(f"error: {source.relative_to(REPO_ROOT)} no longer matches the {authority} "
                              f"(run tools/aws/{fetcher.__name__}.py)", file=sys.stderr)
                        return 1
            stepfunctions_permissions = load_stepfunctions_kms_permissions()
            if args.source_dir is None:
                import fetch_stepfunctions_kms_permissions
                if fetch_stepfunctions_kms_permissions.stale(
                        stepfunctions_permissions,
                        fetch_stepfunctions_kms_permissions.fetch_url(fetch_stepfunctions_kms_permissions.PAGE)):
                    print(f"error: {STEPFUNCTIONS_KMS_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_stepfunctions_kms_permissions.PAGE} does (run "
                          f"tools/aws/fetch_stepfunctions_kms_permissions.py)", file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_amplifygen3_integration_permissions
                import fetch_dynamodb_kms_permissions
                import fetch_mwaa_kms_permissions
                import fetch_rds_data_secret_permissions
                import fetch_secretsmanager_cross_account_replication
                import fetch_secretsmanager_kms_permissions
                import fetch_stepfunctions_task_permissions
                import fetch_vended_log_delivery_permissions
                import fetch_wafv2_association_permissions
                import fetch_kinesis_kms_permissions
                for vendored_source, fetcher, path, authority in (
                        (load_stepfunctions_task_permissions(), fetch_stepfunctions_task_permissions,
                         STEPFUNCTIONS_TASK_PERMISSIONS, "Step Functions developer guide"),
                        (load_rds_data_secret_permissions(), fetch_rds_data_secret_permissions,
                         RDS_DATA_SECRET_PERMISSIONS, "Aurora user guide"),
                        (load_vended_log_delivery_permissions(), fetch_vended_log_delivery_permissions,
                         VENDED_LOG_DELIVERY_PERMISSIONS, "CloudWatch Logs, Amazon S3 and AWS Context user guides"),
                        (load_wafv2_association_permissions(), fetch_wafv2_association_permissions,
                         WAFV2_ASSOCIATION_PERMISSIONS, "AWS WAF developer guide and Amplify Hosting user guide"),
                        (load_amplifygen3_integration_permissions(), fetch_amplifygen3_integration_permissions,
                         AMPLIFYGEN3_INTEGRATION_PERMISSIONS, "AWS Amplify user guide"),
                        (load_secretsmanager_kms_permissions(), fetch_secretsmanager_kms_permissions,
                         SECRETSMANAGER_KMS_PERMISSIONS, "Secrets Manager user guide"),
                        (load_secretsmanager_cross_account(), fetch_secretsmanager_cross_account_replication,
                         SECRETSMANAGER_CROSS_ACCOUNT, "Secrets Manager user guide"),
                        (load_mwaa_kms_permissions(), fetch_mwaa_kms_permissions, MWAA_KMS_PERMISSIONS,
                         "MWAA user guide and the AWS KMS developer guide"),
                        (load_dynamodb_kms_permissions(), fetch_dynamodb_kms_permissions, DYNAMODB_KMS_PERMISSIONS,
                         "DynamoDB developer guide"),
                        (load_kinesis_kms_permissions(), fetch_kinesis_kms_permissions, KINESIS_KMS_PERMISSIONS,
                         "Kinesis Data Streams developer guide")):
                    if fetcher.stale(vendored_source, fetcher.fetch_all()):
                        print(f"error: {path.relative_to(REPO_ROOT)} no longer says what the {authority} does (run "
                              f"tools/aws/{fetcher.__name__}.py)", file=sys.stderr)
                        return 1
            aps_permissions = load_aps_kms_permissions()
            if args.source_dir is None:
                import fetch_aps_kms_permissions
                if fetch_aps_kms_permissions.stale(
                        aps_permissions, fetch_aps_kms_permissions.fetch_url(fetch_aps_kms_permissions.PAGE)):
                    print(f"error: {APS_KMS_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_aps_kms_permissions.PAGE} does (run tools/aws/fetch_aps_kms_permissions.py)",
                          file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_aps_kafka_exporter_access
                if fetch_aps_kafka_exporter_access.stale(
                        load_aps_kafka_exporter_access(),
                        fetch_aps_kafka_exporter_access.fetch_url(fetch_aps_kafka_exporter_access.PAGE)):
                    print(f"error: {APS_KAFKA_EXPORTER_ACCESS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_aps_kafka_exporter_access.PAGE} does (run "
                          f"tools/aws/fetch_aps_kafka_exporter_access.py)", file=sys.stderr)
                    return 1
            ssm_permissions = load_ssm_kms_permissions()
            if args.source_dir is None and ssm_permissions is not None:
                import fetch_ssm_kms_permissions
                if fetch_ssm_kms_permissions.stale(
                        ssm_permissions, fetch_ssm_kms_permissions.fetch_url(fetch_ssm_kms_permissions.PAGE)):
                    print(f"error: {SSM_KMS_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_ssm_kms_permissions.PAGE} does (run tools/aws/fetch_ssm_kms_permissions.py)",
                          file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_elbv2_access_log_delivery
                if fetch_elbv2_access_log_delivery.stale(
                        load_elbv2_access_log_delivery(),
                        fetch_elbv2_access_log_delivery.fetch_url(fetch_elbv2_access_log_delivery.PAGE)):
                    print(f"error: {ELBV2_ACCESS_LOG_DELIVERY.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_elbv2_access_log_delivery.PAGE} does (run "
                          f"tools/aws/fetch_elbv2_access_log_delivery.py)", file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_s3vectors_server_logs
                if fetch_s3vectors_server_logs.stale(
                        load_s3vectors_server_logs(),
                        fetch_s3vectors_server_logs.fetch_url(fetch_s3vectors_server_logs.PAGE)):
                    print(f"error: {S3VECTORS_SERVER_LOGS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_s3vectors_server_logs.PAGE} does (run "
                          f"tools/aws/fetch_s3vectors_server_logs.py)", file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_ses_override_permissions
                if fetch_ses_override_permissions.stale(load_ses_override_permissions()):
                    print(f"error: {SES_OVERRIDE_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_ses_override_permissions.PAGE} does (run "
                          f"tools/aws/fetch_ses_override_permissions.py)", file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_ses_deed_permissions
                if fetch_ses_deed_permissions.stale(load_ses_deed_permissions()):
                    print(f"error: {SES_DEED_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_ses_deed_permissions.PAGE} does (run "
                          f"tools/aws/fetch_ses_deed_permissions.py)", file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_appsync_graphql_permissions
                if fetch_appsync_graphql_permissions.stale(load_appsync_graphql_permissions(),
                                                           fetch_appsync_graphql_permissions.fetch_all()):
                    print(f"error: {APPSYNC_GRAPHQL_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_appsync_graphql_permissions.PAGE} does (run "
                          f"tools/aws/fetch_appsync_graphql_permissions.py)", file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_iot_broker_permissions
                if fetch_iot_broker_permissions.stale(load_iot_broker_permissions(),
                                                      fetch_iot_broker_permissions.fetch_all()):
                    print(f"error: {IOT_BROKER_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_iot_broker_permissions.PAGE} does (run tools/aws/fetch_iot_broker_permissions.py)",
                          file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_cognito_ses_senders
                if fetch_cognito_ses_senders.stale(load_cognito_ses_senders(),
                                                   fetch_cognito_ses_senders.fetch_url(fetch_cognito_ses_senders.PAGE)):
                    print(f"error: {COGNITO_SES_SENDERS.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_cognito_ses_senders.PAGE} does (run tools/aws/fetch_cognito_ses_senders.py)",
                          file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_eventbridgev2_target_permissions
                if fetch_eventbridgev2_target_permissions.stale(load_eventbridgev2_target_permissions()):
                    print(f"error: {EVENTBRIDGEV2_TARGET_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what "
                          f"the EventBridge user guide does (run tools/aws/fetch_eventbridgev2_target_permissions.py)",
                          file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_mwaa_serverless_guide
                if fetch_mwaa_serverless_guide.stale(load_mwaa_serverless_guide()):
                    print(f"error: {MWAA_SERVERLESS_GUIDE.relative_to(REPO_ROOT)} no longer says what the Amazon "
                          f"MWAA Serverless User Guide does (run tools/aws/fetch_mwaa_serverless_guide.py)",
                          file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_eventbridge_rule_target_permissions
                if fetch_eventbridge_rule_target_permissions.stale(load_eventbridge_rule_target_permissions()):
                    print(f"error: {EVENTBRIDGE_RULE_TARGET_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what "
                          f"the EventBridge user guide does "
                          f"(run tools/aws/fetch_eventbridge_rule_target_permissions.py)", file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_eventbridge_dead_letter_codes
                if fetch_eventbridge_dead_letter_codes.stale(load_eventbridge_dead_letter_codes()):
                    print(f"error: {EVENTBRIDGE_DEAD_LETTER_CODES.relative_to(REPO_ROOT)} no longer says what the "
                          f"EventBridge user guide and AWS's evaluation suite do "
                          f"(run tools/aws/fetch_eventbridge_dead_letter_codes.py)", file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_ssm_secret_references
                if fetch_ssm_secret_references.stale(
                        load_ssm_secret_references(),
                        *(fetch_ssm_secret_references.fetch_url(url) for url in fetch_ssm_secret_references.PAGES)):
                    print(f"error: {SSM_SECRET_REFERENCES.relative_to(REPO_ROOT)} no longer says what "
                          f"{', '.join(fetch_ssm_secret_references.PAGES)} do (run "
                          f"tools/aws/fetch_ssm_secret_references.py)", file=sys.stderr)
                    return 1
            response_permissions = load_response_permissions()
            if args.source_dir is None and response_permissions is not None:
                import fetch_lambda_response_permissions
                if fetch_lambda_response_permissions.stale(response_permissions,
                                                           *fetch_lambda_response_permissions.fetch_all()):
                    print(f"error: {RESPONSE_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the AWS Lambda "
                          f"API reference does (run tools/aws/fetch_lambda_response_permissions.py)", file=sys.stderr)
                    return 1
            if args.source_dir is None:
                import fetch_bedrock_runtime_required_actions
                import fetch_verifiedpermissions_required_actions
                fetchers = {"fetch_bedrock_runtime_required_actions": fetch_bedrock_runtime_required_actions,
                            "fetch_verifiedpermissions_required_actions": fetch_verifiedpermissions_required_actions}
                for source, name in REQUIRED_ACTION_SOURCES.items():
                    if not source.exists():
                        continue
                    fetcher = fetchers[name]
                    if fetcher.stale(json.loads(source.read_text(encoding="utf-8")), *fetcher.fetch_all()):
                        print(f"error: {source.relative_to(REPO_ROOT)} no longer says what its API reference does "
                              f"(run tools/aws/{name}.py)", file=sys.stderr)
                        return 1
            if args.source_dir is None and source_identity is not None:
                import fetch_sts_source_identity
                if fetch_sts_source_identity.stale(source_identity, fetch_sts_source_identity.fetch_url(
                        fetch_sts_source_identity.PAGE)):
                    print(f"error: {SOURCE_IDENTITY.relative_to(REPO_ROOT)} no longer says what "
                          f"{fetch_sts_source_identity.PAGE} does (run tools/aws/fetch_sts_source_identity.py)",
                          file=sys.stderr)
                    return 1
            endpoint_permissions = load_endpoint_permissions()
            if args.source_dir is None and endpoint_permissions is not None:
                import fetch_cloudwatch_promql_permissions
                if fetch_cloudwatch_promql_permissions.stale(endpoint_permissions,
                                                             *fetch_cloudwatch_promql_permissions.fetch_all()):
                    print(f"error: {ENDPOINT_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the Amazon "
                          f"CloudWatch user guide does (run tools/aws/fetch_cloudwatch_promql_permissions.py)",
                          file=sys.stderr)
                    return 1
            function_url_permissions = load_function_url_permissions()
            if args.source_dir is None and function_url_permissions is not None:
                import fetch_lambda_function_url_permissions
                if fetch_lambda_function_url_permissions.stale(function_url_permissions,
                                                               *fetch_lambda_function_url_permissions.fetch_all()):
                    print(f"error: {FUNCTION_URL_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the AWS "
                          f"Lambda developer guide does (run tools/aws/fetch_lambda_function_url_permissions.py)",
                          file=sys.stderr)
                    return 1
            execute_api_permissions = load_execute_api_permissions()
            if args.source_dir is None and execute_api_permissions is not None:
                import fetch_apigateway_invoke_permissions
                if fetch_apigateway_invoke_permissions.stale(execute_api_permissions,
                                                             *fetch_apigateway_invoke_permissions.fetch_all()):
                    print(f"error: {EXECUTE_API_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the Amazon "
                          f"API Gateway developer guide does (run tools/aws/fetch_apigateway_invoke_permissions.py)",
                          file=sys.stderr)
                    return 1
            sqs_mapping_permissions = load_sqs_mapping_permissions()
            if args.source_dir is None and sqs_mapping_permissions is not None:
                import fetch_lambda_sqs_mapping_permissions
                if fetch_lambda_sqs_mapping_permissions.stale(sqs_mapping_permissions,
                                                              fetch_lambda_sqs_mapping_permissions.fetch_all()):
                    print(f"error: {SQS_MAPPING_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the AWS "
                          f"Lambda developer guide does (run tools/aws/fetch_lambda_sqs_mapping_permissions.py)",
                          file=sys.stderr)
                    return 1
            auth_token_permissions = load_auth_token_permissions()
            if args.source_dir is None and auth_token_permissions is not None:
                import fetch_iam_auth_token_permissions
                if fetch_iam_auth_token_permissions.stale(auth_token_permissions):
                    print(f"error: {AUTH_TOKEN_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the ElastiCache, "
                          f"MemoryDB, RDS and Aurora DSQL guides do (run tools/aws/fetch_iam_auth_token_permissions.py)",
                          file=sys.stderr)
                    return 1
            bearer_token_permissions = load_bearer_token_permissions()
            if args.source_dir is None and bearer_token_permissions is not None:
                import fetch_iam_bearer_token_permissions
                if fetch_iam_bearer_token_permissions.stale(bearer_token_permissions):
                    print(f"error: {BEARER_TOKEN_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the Amazon "
                          f"Bedrock guide does (run tools/aws/fetch_iam_bearer_token_permissions.py)", file=sys.stderr)
                    return 1
            codeartifact_permissions = load_codeartifact_permissions()
            if args.source_dir is None:
                import fetch_codeartifact_permissions
                if fetch_codeartifact_permissions.stale(codeartifact_permissions,
                                                        *fetch_codeartifact_permissions.fetch_all()):
                    print(f"error: {CODEARTIFACT_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the AWS "
                          f"CodeArtifact guide does (run tools/aws/fetch_codeartifact_permissions.py)", file=sys.stderr)
                    return 1
            together_permissions = load_required_together_permissions()
            if args.source_dir is None:
                import fetch_required_together_permissions
                if fetch_required_together_permissions.stale(together_permissions):
                    print(f"error: {REQUIRED_TOGETHER_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the "
                          f"user guides do (run tools/aws/fetch_required_together_permissions.py)", file=sys.stderr)
                    return 1
            reranking_permissions = load_bedrock_permissions(BEDROCK_RERANKING_PERMISSIONS)
            scope_permissions = load_bedrock_permissions(BEDROCK_SCOPE_PERMISSIONS)
            prompt_permissions = load_bedrock_permissions(BEDROCK_PROMPT_PERMISSIONS)
            guardrail_permissions = load_bedrock_permissions(BEDROCK_GUARDRAIL_PERMISSIONS)
            guardrail_policies = load_bedrock_permissions(BEDROCK_GUARDRAIL_POLICIES)
            if args.source_dir is None:
                import fetch_bedrock_guardrail_permissions
                import fetch_bedrock_guardrail_policies
                import fetch_bedrock_prompt_permissions
                import fetch_bedrock_reranking_permissions
                import fetch_bedrock_scope_permissions
                for vendored_source, fetcher, path in (
                        (reranking_permissions, fetch_bedrock_reranking_permissions, BEDROCK_RERANKING_PERMISSIONS),
                        (scope_permissions, fetch_bedrock_scope_permissions, BEDROCK_SCOPE_PERMISSIONS),
                        (prompt_permissions, fetch_bedrock_prompt_permissions, BEDROCK_PROMPT_PERMISSIONS),
                        (guardrail_permissions, fetch_bedrock_guardrail_permissions,
                         BEDROCK_GUARDRAIL_PERMISSIONS),
                        (guardrail_policies, fetch_bedrock_guardrail_policies, BEDROCK_GUARDRAIL_POLICIES)):
                    if fetcher.stale(vendored_source, fetcher.fetch_all()):
                        print(f"error: {path.relative_to(REPO_ROOT)} no longer says what the Amazon Bedrock user "
                              f"guide and API reference do (run tools/aws/{fetcher.__name__}.py)", file=sys.stderr)
                        return 1
            if args.source_dir is None:
                import fetch_instance_scheduler_permissions
                refusals = load_refusals(INSTANCE_SCHEDULER_PERMISSIONS)
                fetcher = fetch_instance_scheduler_permissions
                if fetcher.stale(refusals, fetcher.fetch_all()):
                    print(f"error: {INSTANCE_SCHEDULER_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the "
                          f"Instance Scheduler on AWS implementation guide does (run "
                          f"tools/aws/fetch_instance_scheduler_permissions.py)", file=sys.stderr)
                    return 1
            tagging_api_permissions = load_tagging_api_permissions()
            if args.source_dir is None and tagging_api_permissions is not None:
                if fetch_tagging_api_permissions.stale(tagging_api_permissions,
                                                       *fetch_tagging_api_permissions.fetch_all()):
                    print(f"error: {TAGGING_API_PERMISSIONS.relative_to(REPO_ROOT)} no longer says what the Resource "
                          f"Groups Tagging API reference does (run tools/aws/fetch_tagging_api_permissions.py)",
                          file=sys.stderr)
                    return 1
            conditional_requests = load_s3_conditional_requests()
            if args.source_dir is None:
                import fetch_s3_conditional_requests
                if fetch_s3_conditional_requests.stale(conditional_requests,
                                                       *fetch_s3_conditional_requests.fetch_all()):
                    print(f"error: {S3_CONDITIONAL_REQUESTS.relative_to(REPO_ROOT)} no longer says what the S3 user "
                          f"guide does (run tools/aws/fetch_s3_conditional_requests.py)", file=sys.stderr)
                    return 1
            models = _routes(args.routes)["models"]
            query = s3_query_parameters()
            upstream = with_endpoint_operations(authorized_actions(documents, page, models, query), documents,
                                                endpoint_permissions)
            upstream_unscoped = actions_without_resource_types(documents, list(unscoped))
            scopes = scope_namespaces(documents)
            methods = route_methods(_routes(args.routes), scopes) if by_method else {}
            upstream_by_method = authorized_by_method(
                documents, {scope: methods.get(scope, {}) for scope in by_method}, upstream)
        except (OSError, ValueError) as e:
            # The gate could not run, which CI has to tell apart from having found something
            # invented. ValueError covers a malformed or truncated response as well.
            print(f"error: could not read or validate an IAM authorized actions source: {e}", file=sys.stderr)
            return 2
        untrue, added = verify_against(vendored, upstream)
        named = vendored_sections(documents, page, models, query, upstream, s3_api_permissions)
        post = post_object(documents, post_object_permissions)
        try:
            post_fields = post_object_fields(documents, post_object_permissions)
            post_form_fields = post_object_form_fields(post_object_permissions)
            post_tagging_field = post_object_tagging_field(post_object_permissions)
            post_tagging_header = post_object_tagging_header(post_object_permissions)
        except ValueError as e:
            # The reference no longer lists the operation the vendored POST page names: the file's claim is untrue.
            print(f"error: {e}", file=sys.stderr)
            return 1
        grants = acl_grants(documents, post_object_permissions)
        held = held_forwarded(documents)
        roles = _with_roles(created_roles(documents, load_dynamodb_led_pages()),
                            replica_created_roles(documents, load_dynamodb_global_tables_permissions(),
                                                  load_service_linked_roles()))
        forwarded_uses = all_forwarded(documents, page, stepfunctions_permissions, ssm_permissions, aps_permissions)
        run_requests = caller_run_requests(documents, load_dynamodb_bulk_access())
        sections = {**named,
                    "companions": vendored_companions(documents, source_identity, None, session_tags, page,
                                                      upstream),
                    "perEntry": _merged_namespaces(per_entry_actions(documents, load_required_permissions()),
                                                   s3_per_entry(documents, page, named["versioned"]),
                                                   tagging_api_per_entry(documents, tagging_api_permissions)),
                    "preconditions": preconditions(documents, conditional_requests, page, upstream),
                    "returnedOnlyIf": returned_only_if(documents, merged_sources(
                        "returnedOnlyIf", load_response_permissions(), s3_api_permissions), page=page),
                    "conditionallyRequired": conditionally_required(documents, page),
                    "governanceBypass": governance_bypass(documents, page, s3_api_permissions),
                    "missingObject": missing_object(documents, s3_api_permissions),
                    "copySource": copy_source(documents, page, load_vendored_operation_sources()),
                    "ownerAccount": owner_account(documents),
                    "anonymousRefused": anonymous_refused(documents),
                    "defaultKmsKey": default_kms_key(encryption_context),
                    "settingHeaders": setting_headers(documents, page, s3_api_permissions,
                                                      conditionally_required(documents, page)),
                    "forwarded": forwarded_uses,
                    "heldForwarded": held,
                    "createdRoles": roles,
                    "stackProperties": stack_properties(documents),
                    "secretReferences": secret_references(documents, load_ssm_secret_references()),
                    "withoutPermissions": without_permissions(documents),
                    "neededOn": needed_on(documents),
                    **({"postObject": post} if post else {}),
                    **({"postObjectFields": post_fields} if post_fields else {}),
                    **({"postObjectFormFields": post_form_fields} if post_form_fields else {}),
                    **({"postObjectTaggingField": post_tagging_field} if post_tagging_field else {}),
                    **({"postObjectTaggingHeader": post_tagging_header} if post_tagging_header else {}),
                    **({"aclGrants": grants} if grants else {}),
                    "serviceGrants": service_grants(documents, load_service_principal_grants()),
                    "serviceShapeGrants": service_shape_grants(documents, load_service_principal_grants()),
                    "serviceOperationGrants": service_operation_grants(documents, load_service_principal_grants()),
                    "topicKeyGrants": topic_key_grants(documents, load_service_principal_grants()),
                    "serviceRoleGrants": service_role_grants(documents, load_service_principal_grants()),
                    "regionalServicePrincipals": regional_service_principals(load_service_principal_grants(),
                                                                             load_partitions()),
                    "optInServicePrincipals": opt_in_service_principals(load_service_principal_grants(),
                                                                       load_partitions()),
                    "guideRoleGrants": guide_role_grants(documents, load_service_principal_grants()),
                    "integrationGrants": integration_grants(documents, load_amplifygen3_integration_permissions()),
                    "serviceKeyUses": aps_service_key_uses(documents, aps_permissions),
                    "crossAccountReplication": cross_account_replication(
                        documents, load_secretsmanager_cross_account())[1],
                    "resourceRequests": resource_requests(documents, load_service_principal_grants()),
                    "roleChains": role_chains(documents, load_service_principal_grants()),
                    "loadBalancerLogDelivery": load_balancer_log_delivery(
                        documents, load_elbv2_access_log_delivery(), load_partitions()),
                    "vectorBucketLogDelivery": vector_bucket_log_delivery(documents, load_s3vectors_server_logs()),
                    "cognitoSesSenders": cognito_ses_senders(documents, load_cognito_ses_senders(), load_partitions()),
                    "subscriberDelivery": subscriber_delivery(
                        documents, load_eventbridgev2_target_permissions(), upstream),
                    "deliveryRoleSession": delivery_role_session(load_mwaa_serverless_guide()),
                    "schemaRegistryReads": schema_registry_reads(documents, load_eventbridgev2_target_permissions()),
                    "ruleTargets": rule_targets(documents, load_eventbridge_rule_target_permissions(),
                                                load_eventbridge_dead_letter_codes(), upstream),
                    "executionRole": execution_role(documents, stepfunctions_permissions),
                    "stepFunctionsTasks": stepfunctions_tasks(documents, load_stepfunctions_task_permissions()),
                    "webIdentityClaims": web_identity_claims(claim_keys),
                    "sharedOidcProviders": shared_oidc_providers(shared_providers),
                    "guestSessionPolicy": guest_session_policy(cognito_guide["guestSessionPolicy"]),
                    "identitySessions": identity_sessions(documents, cognito_guide),
                    "roleSessions": role_sessions(documents, rolesanywhere_guide),
                    "policyLockouts": policy_lockouts(documents, dsql_guide),
                    "serviceRoleNotifications": service_role_notifications(
                        documents, load_managed_policy_documents(), autoscaling_guide),
                    "getStackOutputRole": get_stack_output_role(documents, cfn_template_reference),
                    "codePackageReads": code_package_reads(named["versioned"], load_lambda_permissions()),
                    "dataSourceRoleActions": data_source_role_actions(documents, appsync=appsync_guide),
                    "secretReaders": secret_readers(documents, secret_reader_policies),
                    "resourceGrants": resource_grants(documents, quicksight=quicksight_guide),
                    "integrationInvokePaths": integration_invoke_paths(models, apigateway_guide),
                    "topicPublishActions": topic_publish_actions(documents, upstream),
                    "scheduledActionTargets": scheduled_action_targets(documents),
                    "sharingPolicyActions": sharing_policy_actions(documents),
                    "webIdentitySession": web_identity_session(web_session),
                    "functionUrlInvocation": function_url_invocation(documents, function_url_permissions),
                    "executeApiInvocation": execute_api_invocation(documents, execute_api_permissions),
                    "eventSourceMappingRoleActions": event_source_mapping_role_actions(
                        documents, sqs_mapping_permissions, load_managed_policy_documents()),
                    "onFailureDestinationRoleActions": on_failure_destination_role_actions(
                        documents, sqs_mapping_permissions),
                    "callerRunRequests": run_requests,
                    "callerRunChecks": caller_run_checks(documents, load_dynamodb_bulk_access(), held,
                                                         load_dynamodb_bulk_failure_codes(),
                                                         run_requests=run_requests, forwarded_uses=forwarded_uses),
                    "callerRequests": {
                        **caller_requests(documents, load_dynamodb_caller_policies()),
                        **vector_bucket_logging_requests(documents, load_s3vectors_server_logs())},
                    "exporterGrants": exporter_grants(documents, load_aps_kafka_exporter_access()),
                    "clusterPolicyRefusals": cluster_policy_refusals(documents, load_aps_kafka_exporter_access()),
                    "resourcePolicyActions": resource_policy_actions(
                        documents, load_bedrock_permissions(BEDROCK_GUARDRAIL_POLICIES)),
                    "brokerActions": broker_actions(documents, load_iot_broker_permissions()),
                    "graphqlInvocation": graphql_invocation(documents, load_appsync_graphql_permissions()),
                    "credentialOperations": credential_operations(documents),
                    "clientActions": client_actions(documents),
                    "authTokens": auth_tokens(documents, auth_token_permissions),
                    "bearerTokens": bearer_tokens(documents, bearer_token_permissions),
                    "packageEndpoints": package_endpoints(documents, codeartifact_permissions),
                    "scopeNamespaces": scopes}
        for section, value in sections.items():
            if vendored_document.get(section, {}) != value:
                untrue.append(f"{section} differs from what AWS gives: expected {json.dumps(value)}")
        untrue_unscoped, added_unscoped = verify_unscoped_against(unscoped, upstream_unscoped)
        untrue_by_method, added_by_method = verify_by_method_against(by_method, upstream_by_method)
        untrue += untrue_unscoped + untrue_by_method
        added += added_unscoped + added_by_method
        for claim in untrue:
            print(f"error: {claim}", file=sys.stderr)
        entries = sum(len(operations) for operations in vendored.values())
        if untrue:
            print(f"error: {len(untrue)} vendored claim(s) do not hold upstream; those operations "
                  f"would be authorized as an action AWS does not check, or on a resource it does not.",
                  file=sys.stderr)
            return 1
        if added:
            print(f"{_shown(args.output)}: all {entries} entries verified. AWS has "
                  f"since added {len(added)}, so the file is incomplete but not wrong (run without "
                  f"--verify to refresh): {', '.join(added[:10])}{'...' if len(added) > 10 else ''}")
        else:
            print(f"{_shown(args.output)}: all {entries} entries verified against "
                  f"{provenance}, nothing added upstream.")
        return 0

    try:
        documents, provenance = fetch_references(args.source_dir)
        routes = _routes(args.routes)
        scopes = scope_namespaces(documents)
        routed = routed_namespaces(routes, scopes)
        methods = route_methods(routes, scopes)
        document = build(documents, provenance, routed, methods, load_s3_required(), routes["models"],
                         source_identity=load_source_identity(), session_tags=load_session_tags(), scopes=scopes)
    except (OSError, ValueError) as e:
        print(f"error: could not read the Service Reference ({e})", file=sys.stderr)
        return 2
    problems = validate(document, routed, methods, resource_types(documents))
    for problem in problems:
        print(f"error: {problem}", file=sys.stderr)
    if problems:
        return 1
    args.output.write_text(render(document), encoding="utf-8")
    entries = sum(len(operations) for operations in document["authorizedActions"].values())
    print(f"wrote {_shown(args.output)} ({entries} operations over "
          f"{len(document['authorizedActions'])} namespaces, {_unscoped_count(document)}, "
          f"{_by_method_count(document)}, from {provenance})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
