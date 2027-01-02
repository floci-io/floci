#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/request-condition-keys.json from AWS's Service Reference and botocore.

Some service condition keys take their value from the request, or from the resource the request acts on before
it. Two readings say which, and where:

- By name, for every namespace the request resources table reads the requests of (its `namespaces`, each with the
  SDK clients it is read from): a key an action takes of its own namespace, not a tag's, is read from the one member
  of the action's request named as the key is after its namespace, letter case aside, at any depth
  (`eks:endpointPublicAccess`, CreateCluster's `resourcesVpcConfig.endpointPublicAccess`; `cloudformation:RoleArn`,
  CreateStack's `RoleARN`), and so is a key of another prefix the namespace's own reference defines (the IoT Jobs
  data plane's `iot:JobId`, DescribeJobExecution's `jobId`; the AWS Marketplace Catalog's `catalog:ChangeType`, the
  `ChangeType` of each of StartChangeSet's changes, as its developer guide limits the action "to one or multiple
  change types"); a key another service defines is that service's to fill. The member must carry a value or a list of
  values where the request reader reads it: in the body, or at the top level of the query string; in a flat form only
  at the top level, a list there as its numbered values (`sts:TransitiveTagKeys`, AssumeRole's
  `TransitiveTagKeys.member.1` and on). A list botocore documents as one of two members of which the request gives
  one ("You must specify either subnets or subnet mappings") gives the key as the other does, by the field of each of
  its structures that is of the shape of the other's values: `elasticloadbalancing:Subnet`, from each of
  CreateLoadBalancer's `Subnets` or the `SubnetId` of each of its `SubnetMappings` (`alternate_members`), whose request
  is read for the members its own API has (`apis_carrying`). In a namespace
  `PATH_KEY_NAMESPACES` grants, a key naming a path of members is read from the request's top level, step by step
  (`codebuild:vpcConfig.vpcId`, CreateProject's `vpcConfig.vpcId`), and a key holding a variable once for each entry
  of the map or element of the list it names, the variable being the entry's key or the element's member of the
  variable's name (`kms:EncryptionContext:${EncryptionContextKey}`, `kms:EncryptionContext:AppName` for an
  encryption context pair `AppName`). A member in a header is read from it where it holds one value
  (`sagemaker:TargetModel`, InvokeEndpoint's `X-Amzn-SageMaker-Target-Model`). A key the reference types as a boolean
  is read only from a boolean member. A key several members are named as, none is, one is in the URI, or one is in a
  map of headers a prefix names, is not read this way, nor one IAM's or DynamoDB's own condition key table gives for
  the action (`regen_iam_condition_keys.py`, `regen_dynamodb_condition_keys.py`). An operation botocore does not
  model is read from the parameters a vendored source gives its request (`PARAMETER_SOURCES`): EC2 Instance Connect's
  OpenTunnel, a WebSocket upgrade to a URL whose query string the AWS CLI builds from `remotePort`, `privateIpAddress`
  and `maxTunnelDuration`; and Amazon MWAA's CheckAuthorization, which its web server calls for each request of a user
  signed in to Apache Airflow with IAM Identity Center and which is authorized as AccessAirflowResource, from the
  members the MWAA user guide's CloudTrail records show (`airflow:ResourceType`, its `ResourceType`).
- From a vendored page (`CONDITION_SOURCES`), where AWS's documentation says what a key holds and the key's name is
  not its member's:
  - `eks`: a CreateAccessEntry request is checked with its principal, type, Kubernetes groups and username, and an
    AssociateAccessPolicy request with its policy and each namespace of its scope; `eks:accessScope`, a structure the
    page does not say which value of holds the key, and a member the request carries in its path are not read.
  - `lambda`: a Lambda Web Functions request is checked with the endpoint's authType as
    `lambda:Request/WebFunctionAuthType`, the one the request names, and `lambda:Resource/WebFunctionAuthType`, the
    one the endpoint has before the request, read from the stored endpoint. A CreateFunctionUrlConfig or
    UpdateFunctionUrlConfig request is checked with the `AuthType` it sets as `lambda:FunctionUrlAuthType`, which
    AddPermission's request, named so, carries by name (`page_reads`).
  - `route53`: a ChangeResourceRecordSets request is checked with every change's action, record type and record name
    as `route53:ChangeResourceRecordSetsActions`, `...RecordTypes` and `...NormalizedRecordNames`. The names are read
    as `DNSName` members, which Route 53 spells as AWS normalizes them for the key, through the spelling the service
    registers for that shape. The six VPC association operations are checked with the VPC they name as
    `route53:VPCs`, `VPCId=<vpc-id>,VPCRegion=<region>`, read from the body or, for ListHostedZonesByVPC, the query
    string.
  - `events`: a PutRule request is checked with the literal strings its event pattern gives the event's `source`,
    `detail-type`, `detail.service`, `detail.eventTypeCode` and `detail.userIdentity.principalId` fields, and a
    PutTargets request with the ARN of each target it adds as `events:TargetArn`; a pattern leaving a field out names
    nothing.
  - `sts`: an AssumeRole request is checked with the source identity it passes as `sts:SourceIdentity`.
  - `s3tables`: a table operation's request is checked with the name of the table it names as `s3tables:tableName`,
    read from its path where it carries it there (`PATH_MEMBER_NAMESPACES`).
  - `bedrock`: an InvokeModel, InvokeModelWithResponseStream, Converse or ConverseStream request is checked with the
    guardrail it applies as `bedrock:GuardrailIdentifier`: its `guardrailIdentifier`, followed by `:` and its
    `guardrailVersion` for a numeric version, and alone for the DRAFT version, from the headers of the first two and
    the `guardrailConfig` of the others. Converse and ConverseStream, which AWS authorizes as InvokeModel and
    InvokeModelWithResponseStream, carry it apart, so the table gives their members under their own names. A
    `guardrailIdentifier` giving the guardrail by its ID gives its place the guardrail's ARN: the page gives the key
    the resource type whose ARN the guide's DRAFT example is (`resources`), and the place holding its ID
    (`arnKeyResources`). A PutAccountDataRetention, CreateProject or UpdateProject request is checked with the data
    retention mode it sets as `bedrock:DataRetentionMode`, its `mode` or `dataRetention.mode`; a request storing a
    trusted access program enrollment with the preference it stores as `bedrock:TrustedAccessProgramOptIn`, its
    `optIn`; and an InvokeInlineAgent request with the name of the agent it invokes as `bedrock:InlineAgentName`, its
    own `agentName`, not a collaborator's: each page gives the member by its path from the request's top level
    (`path`).
  - `kms`: a request is checked with the caller's account as `kms:CallerAccount`, where the action takes it, and with
    the key of each encryption context pair as `kms:EncryptionContextKeys`, read where
    `kms:EncryptionContext:${EncryptionContextKey}` is (`EncryptionContext.*()`), each pair's key in place of its
    value. `callerAccountKeys` names the keys holding the caller's account. The KMS developer guide names the
    parameter of the keys not named as it (`KeyPairSpec` for `kms:DataKeyPairSpec`), and gives three readings of its
    own: `kms:RequestAlias` holds the alias name a `KeyId` gives as a name or an ARN (`namePrefixes`),
    `kms:GrantConstraintType` the names of the encryption context constraints a grant has (`memberNames`), and
    `kms:EncryptionAlgorithm` and `kms:PolicyName` the value a request giving none takes (`memberDefaults`). A key
    the guide says "only applies for Forward access sessions" holds the value its example statement allows the
    services integrated with AWS KMS with on a call a service makes for a principal, and none on the principal's own
    (`forwardedValues`): `kms:GrantIsForAWSResource` is true on the CreateGrant, ListGrants and RevokeGrant a service
    makes. Such a key the guide gives no value is the one the forwarded requests of the authorized actions table give
    the service's endpoint as (`viaService`), `kms:ViaService`. The
    guide's page on creating multi-Region primary keys gives `kms:MultiRegionKeyType` on CreateKey the value its
    sample answers for the key created, PRIMARY, where the request's MultiRegion is True (`memberValues`).
    ReEncrypt, which the request resources table checks as `kms:ReEncryptFrom` and `kms:ReEncryptTo`, is read in
    those parts, each from the source or the destination member of its own (`SourceEncryptionAlgorithm`,
    `SourceEncryptionContext.*()`), and each holds `kms:ReEncryptOnSameKey`, whether the two are checked on the same
    key (`sameResourceKeys`). The guide's pages on attested platforms give each `kms:RecipientAttestation` key as a
    register, or what KMS computes, of the attestation document a request's `Recipient` holds, a blob KMS decodes
    (`Recipient.AttestationDocument#pcrs.0`). The guide gives `kms:TrailingDaysWithoutKeyUsage` as the number of whole days since a
    date the key's record holds, rounded down, by three formulas, each naming the member of that record it counts from
    and the keys it is for: those used since tracking started, and those not, created on or after, or before, the
    date tracking started (`elapsedKeys`, the formulas as the guide gives them). The record is the output of the one
    operation of botocore's model holding every member the formulas name as a timestamp (GetKeyLastUsage), whose
    member botocore documents as absent where the key "has not been used since" is the one the formula for a used key
    counts from, and whose member it documents as the date and time the key "was created" is the creation the others
    compare (`created`). The guide's page on a key's last usage lists the operations whose use the record holds,
    which must be the values of an enumeration of the record, and says ReEncrypt records its use for both of the two
    keys it uses: each operation records the keys its output names in the shape the record's request names its key
    in, one for each operation but ReEncrypt's two (`recordedBy`).
  - `emr-containers`: a StartJobRun request is checked with the ARN of the job template it starts the run from as
    `emr-containers:JobTemplateArn`, read from its `jobTemplateId`, which gives the template by its ID: the page gives
    the key's resource type (`resources`), whose ARN the key holds (`arnKeyResources`).
  - `bedrock-agentcore`: a request writing memory records is checked with each record's `namespaces` as
    `bedrock-agentcore:namespace` and its `sourceNamespaces` as `bedrock-agentcore:sourceNamespace`; one reading them by
    their strategy with its `memoryStrategyId` as `bedrock-agentcore:strategyId`; and one storing an event with each of
    its `extractionConfig.namespaceVariables` as `bedrock-agentcore:namespaceVariable/` and the variable's name.
  - `ses`: a CreateIngressPoint or UpdateIngressPoint request is checked with the ARNs of the traffic policy and the
    rule set it attaches as `ses:MailManagerTrafficPolicyArn` and `ses:MailManagerRuleSetArn`, read from its
    `TrafficPolicyId` and `RuleSetId`, which give them by their IDs, and a CreateIngressPoint request with the type it
    selects as `ses:MailManagerIngressPointType`, read from its `Type`: the developer guide pairs each key with the
    words of what it restricts, the API reference gives the member of those words, and the Service Reference the
    resource type whose ARN ends in it (`resources`, `arnKeyResources`). A v2 SendEmail or SendBulkEmail request is
    checked with the multi-region endpoint it sends through as `ses:MultiRegionEndpointId`, read from its
    `EndpointId`: the guide's table of sending keys gives the key as what endpoint ID is used, and its page on global
    endpoints the parameter of those APIs taking the endpoint ID, which botocore spells as that member.
  - `ecs`: a request naming the Cloud Map namespace of its Service Connect configuration, or the one whose services it
    lists, is checked with that namespace's ARN as `ecs:namespace`, read from the member botocore names as the key
    is, which gives the namespace by its name or its ARN: the page gives the key a resource type of another service
    (`resources`, with that service's prefix), whose ARN the key holds as that service finds it by the name
    (`arnKeyResources`). A service or daemon request is checked with its `enableECSManagedTags` as
    `ecs:enable-ecs-managed-tags`, which the key's row names; a CreateCluster or UpdateCluster with its
    `fargateEphemeralStorageKmsKeyId` as `ecs:fargate-ephemeral-storage-kms-key`, which the developer guide's page on
    Fargate ephemeral storage keys names as the condition key; and a RunTask, StartTask, CreateService or
    UpdateService with its `enableExecuteCommand` as `ecs:enable-execute-command`, the member the AWS CLI spells as the
    `--enable-execute-command` flag the ECS Exec page turns ECS Exec on with on those commands (`flag`), `false` on a
    RunTask, StartTask or CreateService leaving it out, whose member botocore does not box, and none on an
    UpdateService leaving it out, which keeps the service's value.
  - `s3`: a PutObject, CopyObject or CreateMultipartUpload request naming the KMS key it encrypts with is checked with
    that key's ARN as `s3:x-amz-server-side-encryption-aws-kms-key-id`, read from the header botocore names as the key
    is, which gives the key by its ID, an alias or an ARN: the page gives the key KMS's `key` type (`resources`, with
    KMS's prefix), whose ARN the key holds as KMS finds the key by what the header gives (`arnKeyResources`).
  - `s3express`: a CreateSession request naming the KMS key the session encrypts with is checked with that key's ARN
    as `s3express:x-amz-server-side-encryption-aws-kms-key-id`, read from the header the page names (`header`), whose
    absence its policy's Null condition on the key holds on; and a PutBucketInventoryConfiguration request with its
    `OptionalFields` as `s3express:InventoryAccessibleOptionalFields`, the key the page says directory buckets use in
    place of `s3:InventoryAccessibleOptionalFields`, read from the member the page names for that key.
- From the vendored sentences of a service's guide equating a key of the service with a global key
  (`EQUATED_KEY_FETCHERS`): an action listing the key takes it, holding the value the global key holds on the
  request (`equatedKeys`). `ec2:Region`, which the reference lists on every EC2 action, is `aws:RequestedRegion`, the
  Region the request is made in: "All Amazon EC2 actions support the aws:RequestedRegion and ec2:Region condition
  keys".
- From the vendored tables of the operations a namespace's `Request/` keys are available during
  (`AVAILABLE_KEY_FETCHERS`), where the reference lists those keys on the resource types the namespace's actions act on
  and not on the actions: `apigateway`, whose actions are HTTP methods. A key is read by its name after `Request/`, as
  any key is by its own, in each operation its row names, where the reference lists it on the action AWS authorizes
  the operation as or on a type that action acts on: CreateRestApi's `disableExecuteApiEndpoint` as
  `apigateway:Request/DisableExecuteApiEndpoint`, PutMethod's and v2 CreateRoute's `apiKeyRequired` as
  `apigateway:Request/ApiKeyRequired`, under the operation's own name. A JSON body is read under the names botocore
  sends its members by (v2's `ApiKeyRequired`, sent as `apiKeyRequired`). On an operation both of API Gateway's
  clients have, a member every client's request sends under one name, each page naming the operation for the key, is
  read in either API's request (CreateDeployment's `stageName`); one only some clients' requests carry, or only some
  pages name the operation for, is read in a request of those clients' APIs alone (`memberApis`, v2's
  `authorizerType` on CreateAuthorizer). A key no member of an operation's request is named as
  (`apigateway:Request/ApiName`, CreateRestApi's `name`) is not read there.

The table comes from two sources:

- AWS's Service Reference for each namespace, which gives each action's condition keys, for the action and
  for each resource type it acts on:

      https://servicereference.us-east-1.amazonaws.com/v1/<namespace>/<namespace>.json

- botocore's model of each SDK client a namespace is read from (Apache-2.0, https://github.com/boto/botocore, the
  pinned release), which gives where each request carries the value, and the vendored sources above.

`actions` holds every action that takes a key a namespace reads, with the ones it takes, and every operation a
vendored page names for a key that AWS authorizes under another action's name, under its own (`bedrock:Converse`),
whose request the reader reads apart from the action's own operation's. `members` holds, for
every action and key read from the request, the paths of the request members that carry it, as the request carries
them: dotted for a nested one, `*` for each element of a list or map in a JSON body, and in an XML
body the elements botocore names, a list's own by the name of its member (`ChangeBatch.Changes.Change.Action`). A
member of the query string is `?` and the parameter's name (`?remotePort`). A body a request names a member as the
whole of (`payload`) is that member, so its members are the body's (S3 CreateBucket's `LocationConstraint`). A
string member holding a JSON document is followed by `#` and the path inside the document
(`EventPattern#source.*`, each literal string of the pattern's `source`).
A Query request is read as a flat form, so a member found by its name must be top-level, one a vendored source gives
by its path is read there, and a list is each of the parameters botocore numbers its values as, the `*` standing for
the number (`TransitiveTagKeys.member.*`, `Destinations.member.*.Destination.ToAddresses.member.*`); an XML request is
read from its body, so its member must not be in the URI, nor reached through a map or a flattened list. A member in
a header, in any protocol, is `^` and the header's name (`^X-Amzn-SageMaker-Target-Model`), and holds one value.
A key read from the stored resource has no member. An operation botocore marks as served without credentials
(`authtype: none`, Smithy's `noAuth`), as STS's AssumeRoleWithSAML and AssumeRoleWithWebIdentity are, is read for no
key: the table gives what the caller's identity-based policy is checked with, and no identity-based policy is
evaluated for a call nobody signs.
`memberShapes` gives each member's botocore shape, which a service may spell its own way (Route 53's `DNSName`),
`memberTypes` its botocore type, so a boolean is read as the handler reads one, `omittedPlaces`, for a key read as a
format, the values of a member that leave its place, and the separator before it, out of the format (`DRAFT`, of a
guardrail's version), and `protocols` the protocol each action's request is read in, that of the SDK client whose
model gives its members; an action two clients' models give members of in two protocols (SES's SendEmail, v1's Query
form and v2's JSON body), or a member only one of its APIs has (`apis_carrying`), reads each member in a request of
its own API alone (`memberApis`). `addressForms` gives a
key a vendored source reads as an address how each value is read: its bare address (`addrSpec`) or the display name
in front of it (`displayName`); `memberHeaders` gives, for an action whose key a vendored source reads from the
header lines of a raw message where its members hold no value, the member carrying the message, the lines, and
whether the first instance of a line is read, as one mailbox, or every one, each an address list (SES's SendRawEmail,
its `From`, `To`, `Cc`, `Bcc` and `Return-Path`). `keyValues` gives the values a key supports, where the source of its
operation's parameters lists them (`airflow:ResourceType`'s `DAG`, `Connection` and on), and `operationActions` the
action such a source says its operation is authorized as, and `identityCenterGroups` the request member of such an
operation whose key the source says holds the IAM Identity Center groups of the user (MWAA's `TeamNames`). `keyTypes`
gives each key the types the reference gives it, so a key holding an ARN is given no value of another form. A member
that takes a name as well as an ARN (ECS's `cluster`, Secrets Manager's `SecretId`) gives such a key the ARN of the
resource the name names instead, the one `arnKeyResources` gives in the request resources table's spelling, which the
request is checked on as that table reads it: the type of the action's namespace whose ARN ends in the variable the
member fills in the action's own resources, or in all of its namespace's for an action whose own fill none from it
(`arn_key_resources`). A key whose member is a format of members, where a vendored page gives its type, gives the
format's first place the ARN of the resource of the ID it holds (Bedrock's guardrail, ahead of its version).
`sourceMembers` gives, for an action whose request takes a key's value from what it names where it carries none of the
key's members, as a vendored page gives botocore's words for it (RDS's "Default: The same as source"), the member of
that resource's record the key holds, the value it holds where the record holds none of it, and each resource the
request may name it by, in the request resources table's spelling (`source_members`).
`keyResourceTypes` gives, for each action, the keys of `actions` the reference lists on some of the resource types
the action acts on, neither on all of them nor on the action itself, with those types: such a key is in the context
of a check on a resource of those types alone ("Pay close attention to whether the key is in the same row as a
specific resource type"), so ModifyInstanceAttribute's `ec2:Attribute/InstanceType` is not in the context of the
security groups it names (`key_resource_types`). `actionResourceTypes` gives each such action's rows: a resource of a
type the action has no row for is one the reference does not tell the keys of, so its check keeps them (PUT's rows
name no Method, though PutMethod puts one) (`action_resource_types`).

The two gates split along the sources:

- `--check` is offline and needs the pinned botocore: `members`, `memberShapes`, `memberTypes` and `protocols` must be
  exactly what botocore and the vendored sources give for `actions`, `keyTypes` must give each key of `actions`, and
  `keyResourceTypes` must be there, each of its keys taken by its action or by an operation authorized as it, and
  `actionResourceTypes` must give each of its actions rows holding its keys' types.
- `--verify` is online and needs the pinned botocore too, since the name reading decides which keys an action's
  request carries: `actions`, `keyTypes`, `keyResourceTypes` and `actionResourceTypes` must be exactly what the
  reference gives, and each
  vendored source must still say what its page does.

Run from anywhere in the repo:
    python3 tools/aws/regen_request_condition_keys.py           # rewrite the vendored file in place
    python3 tools/aws/regen_request_condition_keys.py --check   # offline: members match botocore
    python3 tools/aws/regen_request_condition_keys.py --verify  # online: actions match AWS
    python3 tools/aws/regen_request_condition_keys.py --source-dir <dir>  # read saved <namespace>.json files
"""
from __future__ import annotations

import argparse
import fnmatch
import functools
import importlib
import json
import re
import sys
from collections.abc import Callable, Iterable
from pathlib import Path

import fetch_apigateway_conditions
import fetch_bedrock_agentcore_conditions
import fetch_bedrock_conditions
import fetch_bedrock_guardrail_conditions
import fetch_bedrock_inline_agent_conditions
import fetch_ec2_attribute_key
import fetch_ec2_equated_condition_keys
import fetch_ecs_conditions
import fetch_elasticbeanstalk_conditions
import fetch_eic_tunnel_parameters
import fetch_eks_conditions
import fetch_emr_containers_conditions
import fetch_eventbridge_conditions
import fetch_kms_attestation
import fetch_kms_conditions
import fetch_lambda_conditions
import fetch_lambda_function_url_permissions
import fetch_memorydb_conditions
import fetch_mwaa_airflow_access
import fetch_payment_cryptography_conditions
import fetch_rds_conditions
import fetch_route53_conditions
import fetch_s3_conditions
import fetch_s3express_conditions
import fetch_s3tables_conditions
import fetch_ses_address_conditions
import fetch_ses_api_versions
import fetch_ses_endpoint_conditions
import fetch_ses_mail_manager_conditions
import fetch_ses_sending_conditions
import fetch_stepfunctions_version_permissions
import fetch_sts_source_identity
import vendored_sources
from regen_dynamodb_condition_keys import member_paths
from regen_iam_no_auth_operations import served_unsigned
from regen_iam_request_resources import USED_TO_RE, _filling, _lead, made_by, read_creations, stem
from regen_iam_tag_on_create import _condition_keys, _resource_keys
from regen_partitions import resolve_botocore_data
from regen_query_services import latest_model_dir, load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/request-condition-keys.json"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/"
FLAT_PROTOCOLS = ("query", "ec2")
# A `<Member>=<value>` part of a key's format, and a member's place in the format the table writes.
FORMAT_VALUE_RE = re.compile(r"(?P<member>[A-Za-z]+)=<[a-z-]+>")
FORMAT_PLACE_RE = re.compile(r"\{(?P<member>[A-Za-z]+)}")
# A place of a key's member that is a format of members, as the table writes it: the member whose value it holds, as
# the resolver reads it (a path, or a header after ^).
MEMBER_PLACE_RE = re.compile(r"\{(?P<member>[^}]+)}")
# botocore's sentence on two members of a request, of which it gives one (`alternate_members`).
EITHER_RE = re.compile(r"\bYou must specify either (?P<one>[a-z ]+?) or (?P<other>[a-z ]+?)(?:, but not both)?\.")

# CONDITION_SOURCES: the namespaces whose documentation says which request member carries a key, where neither
# botocore nor the Service Reference says it, with their botocore model and the vendored page that says so. Granted
# for EventBridge: its user guide's table of condition keys gives `events:source`, `events:detail-type` and the
# `events:detail.*` keys as "the literal string for the <field> field of the event", which a rule's "event pattern"
# gives ("EventPattern is a mandatory argument to PutRule"), and `events:TargetArn` as "the ARN of the target for the
# rule"; tools/aws/fetch_eventbridge_conditions.py vendors that page and `vendored_service` reads it. And granted for
# EKS: the Service Authorization Reference's table of the keys EKS defines gives `eks:principalArn`,
# `eks:kubernetesGroups`, `eks:policyArn` and `eks:namespaces` as "the <member> present in the access entry requests"
# or in "the associate / disassociate access policy requests", and `eks:accessEntryType` and `eks:username` as "the
# access entry type" and "the Kubernetes username" present in them, read from the member the last word names where
# botocore's documentation of it has the words before it ("The type of the new access entry", "The username to
# authenticate to Kubernetes with"); tools/aws/fetch_eks_conditions.py vendors that page and `vendored_service` reads
# it. And granted for Route 53: its developer guide's table of condition keys gives
# `route53:VPCs` as "a list of VPCs in the request of" the six VPC association operations, "in the format of
# VPCId=<vpc-id>,VPCRegion=<region>"; tools/aws/fetch_route53_conditions.py vendors that page and `vendored_service`
# reads it, and as "a list of DNS record names", "DNS record types" and "actions" "in the request of
# ChangeResourceRecordSets", which that script reads as the request's `name`, `type` and `action`. And granted for
# Lambda: the Service Authorization Reference's table of the keys Lambda defines gives
# `lambda:Request/WebFunctionAuthType` as "the auth type specified in the request" of three operations, and
# `lambda:Resource/WebFunctionAuthType` as "the auth type configured on the web function endpoint resource";
# tools/aws/fetch_lambda_conditions.py vendors that page and `vendored_service` reads it, the first from the request's
# `authType`, the second from the stored endpoint; and its developer guide's page on function URL access control lists
# "lambda:CreateFunctionUrlConfig – Create a function URL and set its AuthType" and "lambda:UpdateFunctionUrlConfig –
# Update a function URL configuration and its AuthType" among the actions configuring a URL, and
# "lambda:FunctionUrlAuthType – Defines an enum value describing the auth type that your function URL uses" among its
# keys; tools/aws/fetch_lambda_function_url_permissions.py vendors that page and `vendored_service` reads the key from
# the two requests' `AuthType`, in botocore's `lambda` model, as Lambda Web Functions' keys are read in its
# `lambda-web` model. And granted for STS: the IAM user guide's page on source identity says "to pass source identity while
# assuming a role, use the -–source-identity AWS CLI option or the SourceIdentity AWS API parameter", and "when an
# identity sets a source identity, the sts:SourceIdentity key is present in the request";
# tools/aws/fetch_sts_source_identity.py vendors that page and `vendored_service` reads it. And granted for S3 Tables:
# the Service Authorization Reference's table of the keys S3 Tables defines gives `s3tables:tableName` as "the name of
# the tables in the table bucket", which botocore's table operations name as their `name` ("The name of the table.");
# tools/aws/fetch_s3tables_conditions.py vendors that page and `vendored_service` reads it. And granted for Bedrock:
# the Service Authorization Reference's table of the keys Bedrock defines gives `bedrock:GuardrailIdentifier` as "the
# GuardrailIdentifier containing the GuardrailArn or the GuardrailArn:NumericVersion", InvokeModel's API reference
# page gives `guardrailVersion` as "the version number for the guardrail. The value can also be DRAFT", and the user
# guide's page on enforcing guardrails names the inference APIs the key applies to and shows a numeric version's value
# as the ARN followed by `:1` and the DRAFT version's as the ARN alone, which the reference's table of the resource
# types Bedrock defines gives as the ARN of a `guardrail`; tools/aws/fetch_bedrock_guardrail_conditions.py vendors the
# three pages and `vendored_service` reads them. And granted for Bedrock's control plane: the reference's table gives
# `bedrock:DataRetentionMode` as "the specified Data Retention Mode", the user guide's page on data retention says
# "The bedrock-mantle:DataRetentionMode and bedrock:DataRetentionMode condition keys control which mode can be set"
# and names the operations setting one in its example policy, and its page on trusted access programs says "The
# bedrock:TrustedAccessProgramOptIn condition key contains the requested value, which is enabled, disabled, or
# inherit" and names the operations taking it in its table; the API reference's page of each operation gives the
# member of those words (PutAccountDataRetention's `mode`, "The data retention mode to set for the account") or of
# those valid values (`optIn`); tools/aws/fetch_bedrock_conditions.py vendors those pages and `vendored_service`
# reads them, in botocore's `bedrock` model. And granted for Bedrock's agents: the reference's table gives
# `bedrock:InlineAgentName` as "the Inline Agent Names, this will be used in InvokeInlineAgent API names", and the
# API reference's page on that operation says it "Invokes an inline Amazon Bedrock agent" and gives its request's
# `agentName` as "The name for the agent."; tools/aws/fetch_bedrock_inline_agent_conditions.py vendors both pages and
# `vendored_service` reads them, in botocore's `bedrock-agent-runtime` model.
# And granted for KMS: the Service Authorization Reference's
# table of the keys KMS defines gives `kms:CallerAccount` as "based on the AWS account ID of the caller", and
# `kms:EncryptionContextKeys` as evaluating "only the key in each key-value encryption context pair", where
# `kms:EncryptionContext:${EncryptionContextKey}` "evaluates the key and value in each key-value encryption context
# pair"; and the KMS developer guide's section of each key names the parameter it reads where none is named as it,
# what a request without one gives ("If the request doesn't include the PolicyName parameter, the value of the
# condition key is default"), and the resources one compares ("whether the request specifies a destination KMS key
# that is the same one used for the original encryption"); tools/aws/fetch_kms_conditions.py vendors both pages and
# `vendored_service` reads them. And granted for EMR on EKS: the Service Authorization Reference's table of the keys
# EMR on EKS defines gives `emr-containers:JobTemplateArn` as "the job template arn present in the request", its table
# of resource types gives `jobTemplate` the ARN ending in `${JobTemplateId}`, and StartJobRun's API reference page
# gives `jobTemplateId` as "The job template ID to be used to start the job run";
# tools/aws/fetch_emr_containers_conditions.py vendors both pages and `vendored_service` reads them. And granted for
# ECS: the Service Authorization Reference's table of the keys ECS defines gives `ecs:namespace` as "the ARN of AWS
# Cloud Map namespace", its list of services gives "AWS Cloud Map (servicediscovery)", and that service's table of
# resource types gives `namespace` its ARN; the same table names `enableECSManagedTags` in the row of
# `ecs:enable-ecs-managed-tags`, the developer guide's page on Fargate ephemeral storage keys names
# `fargateEphemeralStorageKmsKeyId` as the condition key of its policies, and its ECS Exec page turns ECS Exec on with
# the AWS CLI flag spelled as `ecs:enable-execute-command` beside a policy of the key; tools/aws/fetch_ecs_conditions.py
# vendors the five pages and `vendored_service` reads them. And granted for S3: the S3 user guide's page on SSE-KMS
# says a policy gives
# `s3:x-amz-server-side-encryption-aws-kms-key-id` as "a key Amazon Resource Name (ARN) that is in the
# arn:aws:kms:region:acct-id:key/key-id format" and that "the AWS KMS key ID that Amazon S3 uses for object encryption
# must match the AWS KMS key ID in the policy", the Service Authorization Reference's list of services gives "AWS Key
# Management Service (kms)", and that service's table of resource types gives `key` that ARN;
# tools/aws/fetch_s3_conditions.py vendors the four pages and `vendored_service` reads them, and the user guide's page
# on S3 and IAM, which `same_name` reads. And granted for S3 Express: the S3 user guide's page on SSE-KMS in directory
# buckets says a bucket policy with a Null condition on `s3express:x-amz-server-side-encryption-aws-kms-key-id` denies
# s3express:CreateSession "if the CreateSession request doesn't include an x-amz-server-side-encryption-aws-kms-key-id
# header", and gives the key the format of a KMS key's ARN as the S3 page does; its page of example bucket policies
# says "For directory buckets, use the s3express:InventoryAccessibleOptionalFields condition key instead of
# s3:InventoryAccessibleOptionalFields", whose member its passage names; tools/aws/fetch_s3express_conditions.py vendors
# them and `vendored_service` reads them (`header`). And granted for Step
# Functions: the developer guide's page on authorizing versions and aliases says "A qualifier refers to a version number
# or an alias name", shows a state machine ARN that "uses an alias named PROD as the qualifier", names
# `states:StateMachineQualifier` as the key scoping a version or an alias down, and lists the actions taking it; AWS's
# evaluation suite records that CreateStateMachineAlias and UpdateStateMachineAlias "must list BOTH the alias name being
# written AND every version in its routingConfiguration"; tools/aws/fetch_stepfunctions_version_permissions.py vendors
# both and `vendored_service` reads them (`qualifiers`). And granted for SES: AWS's emulator of SES authorizes a send
# under `ses:FromAddress`, `ses:FromDisplayName`, `ses:Recipients` and `ses:FeedbackAddress`, "the ones the IAM Service
# Authorization Reference lists for this service's email-sending actions", each taken from the request's From value,
# recipients and Return-Path, which each of its handlers passes from the members of its request, and from the header
# lines of a raw message where they hold none; AWS's evaluation suite records `ses:FromAddress` read from a SendEmail's
# `Source` on real AWS; tools/aws/fetch_ses_sending_conditions.py vendors both and `vendored_service` reads them
# (`forms`, `headers`). SES's developer guide pairs its Mail Manager keys with the words of what each restricts,
# which the Mail Manager API reference gives a member of, read in the `mailmanager` client's model;
# tools/aws/fetch_ses_mail_manager_conditions.py vendors them (`resources`). Its table of sending keys gives
# `ses:MultiRegionEndpointId` as what endpoint ID a send uses, and its page on global endpoints the parameter of those
# APIs taking the endpoint ID, read in the `sesv2` client's model as the member botocore spells as it;
# tools/aws/fetch_ses_endpoint_conditions.py vendors both. Its page on controlling access gives `ses:ApiVersion` the
# value `2` in a policy allowing "the SES actions of API version 2", and names version 1 by "the aws ses CLI commands";
# its page on configuration sets names "the Amazon SES API v2" by "the aws sesv2 create-configuration-set command";
# a measurement on AWS, published with the calls it made, has a SendEmail through the `sesv2` client pass that policy
# and one through `ses` refused; AWS's data perimeter examples restrict v1's sends by a statement on `1` over actions
# all of which botocore's `ses` model has and some of which its `sesv2` model lacks; tools/aws/fetch_ses_api_versions.py
# vendors them and `vendored_service` reads the value each version's client takes (`apiValues`). Its table of sending
# keys gives its address keys on SendEmail and SendBounce too, which AWS's emulator reads on v1's sends alone: each
# version's API reference gives the member of an API's request that is the address a row names, and the guide's page
# on transactional email and AWS's data perimeter examples name the member of v2's SendEmail `ses:FromAddress` and
# `ses:Recipients` restrict; tools/aws/fetch_ses_address_conditions.py vendors them, each read in the model of the
# client whose API it is read on (`client`). And granted for Elastic Beanstalk: its developer guide's list of condition
# keys gives `elasticbeanstalk:FromApplicationVersion` and `elasticbeanstalk:FromConfigurationTemplate` as "a
# dependency or a constraint on an input parameter", their examples saying each "constrains the VersionLabel parameter"
# and "the TemplateName parameter" of the UpdateEnvironment they allow, and AWS's evaluation suite grants
# CreateConfigurationTemplate under `elasticbeanstalk:FromSolutionStack` the ARN of the solution stack its
# `SolutionStackName` names, which AWS's emulator of Elastic Beanstalk gives CreateEnvironment's condition context from
# the same member; tools/aws/fetch_elasticbeanstalk_conditions.py vendors them with each key's resource type and its ARN
# from the Service Reference, and `vendored_service` reads them (`resources`). And for MemoryDB: the Service
# Authorization Reference's row of `memorydb:TLSEnabled` gives "the TLSEnabled parameter present in the request or
# defaults to true value if parameter is not present", read at that member where a request has it and true on the other
# operations listing the key (`operationValues`), and that of `memorydb:UserAuthenticationMode` "the
# UserAuthenticationMode.Type parameter", read at the field of the member holding every value its developer guide's
# policies give the key; tools/aws/fetch_memorydb_conditions.py vendors both. And for AWS Payment Cryptography: the
# Service Authorization Reference's rows give each key a request carries as the member of its name "specified in the
# request", read wherever the request holds a member of that name (`payment-cryptography:WrappingKeyIdentifier`, in
# each member of the request's key material that holds one), or as "the type of key material being imported" followed
# by a bracketed list of names, read as the name of each of those members the request gives (`names`), each on the
# operations its row names, or as "whether the request is to" do something, read as true where the request has the
# member of the key's name the user guide's sample of doing it carries (`names`, with `given` and `value`);
# tools/aws/fetch_payment_cryptography_conditions.py vendors them.
# Each file is written by its own script from the page, unchanged, and nothing about an operation is stated here.
CONDITION_SOURCES: dict[str, list[dict]] = {
    "eks": [{"model": "eks", "source": REPO_ROOT / "tools/aws/sources/eks-condition-keys.json",
             "fetcher": fetch_eks_conditions}],
    "events": [{"model": "events", "source": REPO_ROOT / "tools/aws/sources/eventbridge-condition-keys.json",
                "fetcher": fetch_eventbridge_conditions}],
    "lambda": [{"model": "lambda-web", "source": REPO_ROOT / "tools/aws/sources/lambda-condition-keys.json",
                "fetcher": fetch_lambda_conditions},
               {"model": "lambda", "source": REPO_ROOT / "tools/aws/sources/lambda-function-url-permissions.json",
                "fetcher": fetch_lambda_function_url_permissions}],
    "route53": [{"model": "route53", "source": REPO_ROOT / "tools/aws/sources/route53-condition-keys.json",
                 "fetcher": fetch_route53_conditions}],
    "sts": [{"model": "sts", "source": REPO_ROOT / "tools/aws/sources/sts-source-identity.json",
             "fetcher": fetch_sts_source_identity}],
    "s3tables": [{"model": "s3tables", "source": REPO_ROOT / "tools/aws/sources/s3tables-condition-keys.json",
                  "fetcher": fetch_s3tables_conditions}],
    "bedrock": [{"model": "bedrock-runtime",
                 "source": REPO_ROOT / "tools/aws/sources/bedrock-guardrail-condition-keys.json",
                 "fetcher": fetch_bedrock_guardrail_conditions},
                {"model": "bedrock", "source": REPO_ROOT / "tools/aws/sources/bedrock-condition-keys.json",
                 "fetcher": fetch_bedrock_conditions},
                {"model": "bedrock-agent-runtime",
                 "source": REPO_ROOT / "tools/aws/sources/bedrock-inline-agent-condition-keys.json",
                 "fetcher": fetch_bedrock_inline_agent_conditions}],
    "kms": [{"model": "kms", "source": REPO_ROOT / "tools/aws/sources/kms-condition-keys.json",
             "fetcher": fetch_kms_conditions},
            {"model": "kms", "source": REPO_ROOT / "tools/aws/sources/kms-attestation.json",
             "fetcher": fetch_kms_attestation}],
    "ecs": [{"model": "ecs", "source": REPO_ROOT / "tools/aws/sources/ecs-condition-keys.json",
             "fetcher": fetch_ecs_conditions}],
    "elasticbeanstalk": [{"model": "elasticbeanstalk", "source": fetch_elasticbeanstalk_conditions.OUTPUT,
                          "fetcher": fetch_elasticbeanstalk_conditions}],
    "s3": [{"model": "s3", "source": REPO_ROOT / "tools/aws/sources/s3-condition-keys.json",
            "fetcher": fetch_s3_conditions}],
    "s3express": [{"model": "s3", "source": REPO_ROOT / "tools/aws/sources/s3express-condition-keys.json",
                   "fetcher": fetch_s3express_conditions}],
    "rds": [{"model": "rds", "source": REPO_ROOT / "tools/aws/sources/rds-condition-keys.json",
             "fetcher": fetch_rds_conditions}],
    "memorydb": [{"model": "memorydb", "source": fetch_memorydb_conditions.OUTPUT,
                  "fetcher": fetch_memorydb_conditions}],
    "payment-cryptography": [{"model": "payment-cryptography", "source": fetch_payment_cryptography_conditions.OUTPUT,
                              "fetcher": fetch_payment_cryptography_conditions}],
    "bedrock-agentcore": [{"model": "bedrock-agentcore",
                           "source": REPO_ROOT / "tools/aws/sources/bedrock-agentcore-condition-keys.json",
                           "fetcher": fetch_bedrock_agentcore_conditions}],
    "emr-containers": [{"model": "emr-containers",
                        "source": REPO_ROOT / "tools/aws/sources/emr-containers-condition-keys.json",
                        "fetcher": fetch_emr_containers_conditions}],
    "states": [{"model": "stepfunctions",
                "source": REPO_ROOT / "tools/aws/sources/stepfunctions-version-permissions.json",
                "fetcher": fetch_stepfunctions_version_permissions}],
    "ses": [{"model": "ses", "source": REPO_ROOT / "tools/aws/sources/ses-sending-conditions.json",
             "fetcher": fetch_ses_sending_conditions},
            {"model": "mailmanager", "source": REPO_ROOT / "tools/aws/sources/ses-mail-manager-condition-keys.json",
             "fetcher": fetch_ses_mail_manager_conditions},
            {"model": "sesv2", "source": REPO_ROOT / "tools/aws/sources/ses-endpoint-condition-keys.json",
             "fetcher": fetch_ses_endpoint_conditions},
            {"model": "sesv2", "source": REPO_ROOT / "tools/aws/sources/ses-api-versions.json",
             "fetcher": fetch_ses_api_versions},
            {"model": "sesv2", "source": REPO_ROOT / "tools/aws/sources/ses-address-condition-keys.json",
             "fetcher": fetch_ses_address_conditions}],
}

# PARAMETER_SOURCES: the namespaces with an operation botocore does not model, with the vendored source of the
# parameters its request carries, read by name as botocore's members are (`parameter_model`), and of the keys that are
# of what the request asks for (`parameter_candidates`). Granted for EC2 Instance Connect: OpenTunnel is a WebSocket
# upgrade to a URL the AWS CLI presigns, and its EC2 Instance Connect customization builds the URL's query string from
# `instanceConnectEndpointId`, `remotePort`, `privateIpAddress` and `maxTunnelDuration`; the EC2 user guide's page on
# the endpoint's permissions gives `ec2-instance-connect:remotePort`, `...privateIpAddress` and `...maxTunnelDuration`
# as "the port on the instance that can be used to establish a TCP connection", its destination private IP address
# and its maximum duration, of the connection the OpenTunnel action "grants permission to establish";
# tools/aws/fetch_eic_tunnel_parameters.py vendors both. Granted for Amazon MWAA: its web server calls CheckAuthorization
# for a user signed in to Apache Airflow with IAM Identity Center, and the MWAA user guide shows CloudTrail records of
# it, one refused as airflow:AccessAirflowResource, whose requestParameters are the members named as that action's
# condition keys; tools/aws/fetch_mwaa_airflow_access.py vendors them with the guide's table of those keys.
PARAMETER_SOURCES: dict[str, dict] = {
    "ec2-instance-connect": {"source": REPO_ROOT / "tools/aws/sources/ec2-instance-connect-tunnel-parameters.json",
                             "fetcher": fetch_eic_tunnel_parameters},
    "airflow": {"source": REPO_ROOT / "tools/aws/sources/mwaa-airflow-access.json",
                "fetcher": fetch_mwaa_airflow_access},
}


class OneOf(tuple):
    """The members a vendored page gives a key on an operation of which the request may carry any (`members`), where a
    plain tuple gives several members each holding the value (`paths`)."""


@functools.cache
def same_name() -> dict[str, dict]:
    """Each namespace a vendored page (`CONDITION_SOURCES`) says every key of is given by the request member of the
    key's own name (`sameName`), with what the page says: the S3 user guide's page on S3 and IAM, "Each Amazon S3
    condition key maps to the same name request header allowed by the API on which the condition can be set", with its
    example, "the condition key s3:VersionId used to grant conditional permission for the s3:GetObjectVersion
    permission defines behavior of the versionId query parameter that you set in a GET Object request"."""
    found = {}
    for granted in (each for sources in CONDITION_SOURCES.values() for each in sources):
        page = json.loads(granted["source"].read_text(encoding="utf-8")).get("sameName")
        if page is not None:
            if page["namespace"] in found:
                raise ValueError(f"two vendored pages say what gives each key of {page['namespace']}")
            found[page["namespace"]] = page
    return found


@functools.cache
def versioned() -> dict[str, dict]:
    """Each operation AWS authorizes as another action when its request names a version, by namespace: the action
    without the version, the one with it, and the parameter naming it (`s3:GetObjectVersion`, a GetObject naming a
    `versionId`), from the generated authorized actions table."""
    return json.loads(AUTHORIZED_ACTIONS.read_text(encoding="utf-8"))["versioned"]


def same_name_locations(namespace: str, models: dict[str, dict]) -> frozenset[str]:
    """Where botocore sends a member a key of `namespace` is read from under the key's own name, its `locationName`,
    letter case aside, as a vendored page says (`same_name`): the location the page names, a header, and the location
    of the parameter its example names in the requests of the operations AWS authorizes as the example's action when
    they name it (`versioned`), the query string of GetObject's `versionId`. Empty for a namespace no page says it of,
    whose keys are read under their members' own names alone."""
    page = same_name().get(namespace)
    if page is None:
        return frozenset()
    example = page["example"]
    operations = {operation for operation, entry in versioned().get(namespace, {}).items()
                  if entry["with"] == example["action"] and entry["parameter"] == example["parameter"]}
    found = {member.get("location") for model in models.values() for name, operation in model["operations"].items()
             if name in operations and "input" in operation
             for member in model["shapes"][operation["input"]["shape"]]["members"].values()
             if member.get("locationName") == example["parameter"]}
    if len(found) != 1:
        raise ValueError(f"{namespace}'s page names {example['action']}'s {example['parameter']}, which botocore sends "
                         f"in {sorted(map(str, found))}, not in one place: the page or the versioned table changed")
    return frozenset({page["location"], *found})


def vendored_service(namespace: str) -> dict:
    """What a vendored page (`CONDITION_SOURCES`) says a namespace's keys are read from: each key read from the member
    the page says carries it, a field of a JSON document after `#`, or the members its format composes, each in braces
    in the format's place of its value (`VPCId={VPCId},VPCRegion={VPCRegion}`), in the operations the page names for it
    where it names them (`operations`); and each key read from the stored resource the page names (`stored`). A key
    the page gives as a member followed by a separator and the member holding a version (`version`) is that format,
    whose version's place, and the separator before it, a version the page names (`unversioned`) leaves out (`omitted`):
    `{guardrailIdentifier}:{guardrailVersion}`, the identifier alone for `DRAFT`. The page gives what a request carries,
    so a key is read from an action's request only where the reference lists it on that action, not only on a resource
    type, whose key is the stored resource's value (`vendored`), or where the page names the action's operation for it:
    SES's guide gives CreateIngressPoint the type it selects, a key the reference lists on the ingress point. A key the page gives the caller's account is read from
    no member (`caller`), nor is one it gives the key of each pair another key holds the key and value of (`keysOf`),
    which is read from that key's members, its variable's name in place of its value. A key the page gives the name of
    each of some members the request has (`names`) is read from the structure holding them, and one the page gives a
    value where the request has one of them (`given` and `value`) takes that value there; one holding a name a member
    gives by name or by ARN takes the start of the name (`prefixes`); and one the page gives a value when the request
    has no value for it, or on the operations that always use it (`defaults`), takes that value there; one the page
    gives a value where its member holds another (`values`, the member's `given` value and the key's `value`) takes it
    there, and nothing for any other value of the member. A key the page names the member of in words, the last of them
    its name (`of`, the words before it), is read from that member where botocore's documentation of it has those
    words too. A key the page gives as the AWS CLI flag a request carries it in (`flag`, ECS's
    `--enable-execute-command`) is read from the member of the request's top level the AWS CLI spells as the flag, and
    is `false` on a request leaving it out where botocore's member is a boolean that is not boxed. A
    key the page gives whether the resources an operation names
    are the same one (`same`, by key, with the operations the page names) is read from no member: it holds whether the
    parts of the operation the request resources table checks are each checked on the same resource. A key the page gives the time since a date of the resource's record (`since`, by
    key, with the formulas it gives the date by) is read from no member either. A key the page gives as the ARN of a
    resource type the member gives by its ID (`resources`, the type and its ARN) is read from that member, as the ARN
    of the resource of that ID (`arn_key_resources`), or, where its member is a format of members, in place of the
    format's first place, the ID it holds; one it gives as the ARN of another service's resource type
    (`resources`, with that service's `namespace`) is read from the member botocore names as the key is, as the ARN
    of the resource that service finds by what the member gives. A namespace may have several pages,
    each read in the botocore model of its own SDK client (`models`, by key); a key two pages give is refused unless
    each reads it from members (`clients`, below). A key's
    member is given by the operation it is read from (`request`, by key, None for every operation taking it): a page
    may give one key another member on each operation it names (EventBridge's `events:source`, PutRule's event pattern
    and each of PutEvents' entries), but not two on one. A page gives a member by its name, read wherever the request
    holds a member of that name, or by its path from the request's top level (`path`, Bedrock's
    `dataRetention.mode`), read there alone (`paths`): InvokeInlineAgent's `agentName`, the agent's name, and not
    the `agentName` of each collaborator it names. A key the page gives as the qualifier of a resource's ARN
    (`qualifiers`, with the example ARN and the qualifier it names, and the operations writing a name of the qualified
    resource the evidence it cites names) is read from what each operation it names names (`qualifier_members`). A key
    the page gives a value on each of some operations (`operation_values`) is read from no member: it holds that
    value on each, S3's `s3:ObjectCreationOperation` `false` on the multipart operations the page on enforcing
    conditional writes exempts and `true` on the creations it says must carry a conditional header. A key the page gives
    a value on each request of one SDK client's API (`api_values`, by key and client) is read from no member either: it
    holds that value on each action AWS authorizes a request of that API as, SES's `ses:ApiVersion` `1` on a request of
    the `ses` client's and `2` on one of the `sesv2` client's. A key is read in the botocore model of the client its
    entry names (`client`), else of the page's (`clients`, by key, and `byClient`, each client's members and header
    lines by key and operation): several pages may give one key, each reading it from members, in one form, and none
    giving it two readings for one client's operation, SES's `ses:FromAddress` from the `Source` of a v1 send, which
    AWS's emulator reads, and from the `FromEmailAddress` of a v2 one, which the developer guide gives. A page may give
    a key several members on one operation, of which the request may carry any (`members`, a `OneOf`): EventBridge's
    `events:source`, "the AWS service name or the partner event source name" an event source forwards, of which a
    request gives one. A key the page gives a call forwarding an event (`forwardedOn`, by operation) takes there the
    value it names, or what another key holds of the event's form for another operation: EventBridge's
    `events:SystemMetadata/AwsSource`, the `events:source` of the event as a PutEvents entry, on a forwarded
    PutRawEvents."""
    request, operations, stored, omitted, models, caller, keys_of = {}, {}, [], {}, {}, [], {}
    names, prefixes, defaults, same, since, values, resources, paths = {}, {}, {}, {}, {}, {}, {}, set()
    qualifiers, operation_values, forms, headers, api_values = {}, {}, {}, {}, {}
    forwarded, forwarded_only, stored_members, of, flags, sources = {}, set(), {}, {}, {}, {}
    clients: dict[str, set[str]] = {}
    by_client: dict[str, dict[str, dict]] = {}
    given_by: dict[str, list[str]] = {}
    from_members: dict[str, bool] = {}
    event_forms: dict[str, dict] = {}
    forwarded_as: dict[str, str | dict] = {}
    for granted in CONDITION_SOURCES[namespace]:
        document = json.loads(granted["source"].read_text(encoding="utf-8"))
        for entry in document["keys"]:
            from_members[entry["key"]] = from_members.get(entry["key"], True) and "request" in entry
        for key in {entry["key"] for entry in document["keys"]}:
            given_by.setdefault(key, []).append(granted["source"].name)
            models.setdefault(key, granted["model"])
        _vendored_entries(document, request, operations, stored, omitted, caller, keys_of,
                          {"names": names, "prefixes": prefixes, "defaults": defaults, "same": same,
                           "since": since, "values": values, "resources": resources, "paths": paths,
                           "qualifiers": qualifiers, "operationValues": operation_values, "forms": forms,
                           "headers": headers, "apiValues": api_values, "clients": clients,
                           "byClient": by_client, "storedMembers": stored_members, "of": of, "flags": flags,
                           "sources": sources, "forwardedOn": event_forms},
                          granted["model"])
        for entry in document.get("sourceKeys", []):
            # What an operation whose request has no member of the key takes for it from what it names.
            sources.setdefault(entry["key"], []).extend(entry["sources"])
        for entry in document.get("forwarded", []):
            # A key the page says holds a value only on a call a service makes for a principal.
            if "value" in entry:
                forwarded[entry["key"]] = {"value": entry["value"], "operations": frozenset(entry["operations"])}
            else:
                forwarded_only.add(entry["key"])
        if "forwardedAs" in document:
            # The action the page says a forwarded event is checked as: one for the events it names that no
            # subscriber transformed, another for any other, and the member of the subscriber whose values transform
            # an event.
            forwarded_as.update({kind: document["forwardedAs"][kind]["operation"]
                                 for kind in ("serviceEvents", "otherEvents")})
            forwarded_as["transformedBy"] = document["forwardedAs"]["serviceEvents"]["transformedBy"]
    for key, pages in sorted(given_by.items()):
        if len(pages) > 1 and not from_members[key]:
            raise ValueError(f"{key} is given by two vendored pages ({', '.join(pages)}), not each reading it from "
                             f"members")
    return {"models": models, "request": request, "stored": tuple(stored), "operations": operations,
            "omitted": omitted, "vendored": frozenset(models), "caller": tuple(caller), "keysOf": keys_of,
            "names": names, "prefixes": prefixes, "defaults": defaults, "same": same, "since": since,
            "values": values, "resources": resources, "paths": frozenset(paths), "qualifiers": qualifiers,
            "operationValues": operation_values, "forms": forms, "headers": headers, "apiValues": api_values,
            "forwarded": forwarded, "forwardedOnly": frozenset(forwarded_only), "storedMembers": stored_members,
            "clients": {key: tuple(sorted(named)) for key, named in clients.items()}, "byClient": by_client, "of": of,
            "flags": flags, "sources": sources, "forwardedOn": event_forms, "forwardedAs": forwarded_as}


def _client_reading(readings: dict, client: str, key: str, operation: str | None, member) -> None:
    """Records that `client`'s request of `operation` carries `key` at `member` (`byClient`, `clients`), and adds it to
    what the namespace's requests carry (`request`): one client's operation is given one reading of a key."""
    own = readings["byClient"].setdefault(client, {"request": {}, "headers": {}})["request"].setdefault(key, {})
    if operation in own or own and (None in own) != (operation is None):
        raise ValueError(f"{key} is given two readings for {client}'s {operation or 'every operation'}")
    own[operation] = member
    readings["clients"].setdefault(key, set()).add(client)


def _vendored_entries(document: dict, request: dict, operations: dict, stored: list, omitted: dict,
                      caller: list, keys_of: dict, readings: dict, model: str) -> None:
    """Adds what one vendored page gives (`vendored_service`) to what a namespace's pages give; `readings` holds its
    `names`, `prefixes`, `defaults`, `same`, `since`, `values`, `resources`, `paths`, `qualifiers`,
    `operationValues`, `forms`, `headers`, `apiValues`, `clients`, `byClient` and `forwardedOn`. An entry is read in
    the model of the client it names (`client`), else in `model`, the page's."""
    for entry in document["keys"]:
        client = entry.get("client", model)
        if "request" in entry:
            # A source giving, for each operation it names, the members of the request holding the key's value
            # (`paths`, from the top level), several of them one value, the header lines of a raw message the request
            # carries holding it where they hold none (`headers`), and how the value is read (`form`), one form
            # whichever client's request carries it.
            if readings["forms"].setdefault(entry["key"], entry["form"]) != entry["form"]:
                raise ValueError(f"{entry['key']} is read as {readings['forms'][entry['key']]} and as {entry['form']}")
            given = request.setdefault(entry["key"], {})
            for operation, read in entry["request"].items():
                _client_reading(readings, client, entry["key"], operation, tuple(read.get("paths", ())))
                given[operation] = given.get(operation, ()) + tuple(read.get("paths", ()))
                readings["paths"].update((entry["key"], path) for path in read.get("paths", ()))
                if "headers" in read:
                    readings["byClient"][client]["headers"].setdefault(entry["key"], {})[operation] = read["headers"]
                    readings["headers"].setdefault(entry["key"], {})[operation] = read["headers"]
            operations[entry["key"]] = operations.get(entry["key"], frozenset()) | frozenset(entry["request"])
            continue
        if "qualifier" in entry:
            readings["qualifiers"][entry["key"]] = {
                "example": entry["qualifier"]["example"], "qualifier": entry["qualifier"]["exampleQualifier"],
                "written": frozenset(entry["written"]["operations"]), "versionsIn": entry["written"]["versionsIn"]}
            operations[entry["key"]] = frozenset(entry["operations"])
            continue
        if entry.get("callerAccount"):
            caller.append(entry["key"])
            continue
        if "since" in entry:
            readings["since"][entry["key"]] = {"since": entry["since"], "unit": entry["unit"],
                                               "rounding": entry["rounding"],
                                               "operations": frozenset(entry["operations"]),
                                               "tracked": entry["tracked"]}
            continue
        if "operationValues" in entry:
            readings["operationValues"][entry["key"]] = dict(entry["operationValues"])
            continue
        if "apiValue" in entry:
            readings["apiValues"].setdefault(entry["key"], {})[client] = entry["apiValue"]
            continue
        if entry.get("same"):
            readings["same"][entry["key"]] = frozenset(entry["operations"])
            continue
        if "keysOf" in entry:
            keys_of[entry["key"]] = entry["keysOf"]
            continue
        if "names" in entry:
            readings["names"][entry["key"]] = list(entry["names"])
            operations[entry["key"]] = frozenset(entry["operations"])
            if "given" in entry:
                # The value the key takes where the request has the member of the name the page gives, and none for
                # another: a Bool key of whether the request does what that member asks, true where it has it.
                if entry["given"] not in entry["names"]:
                    raise ValueError(f"a vendored page gives {entry['key']} a value for {entry['given']}, which is "
                                     f"not one of the names it reads it from")
                readings["values"][entry["key"]] = {"given": entry["given"], "value": entry["value"]}
            continue
        if "prefix" in entry:
            readings["prefixes"][entry["key"]] = entry["prefix"]
        if "default" in entry or "always" in entry:
            readings["defaults"][entry["key"]] = {"value": entry.get("default"), "operations": entry["operations"],
                                                  "always": entry.get("always", []),
                                                  "alwaysValue": entry.get("alwaysValue"),
                                                  "defaultOperations": entry.get("defaultOperations")}
        if "given" in entry:
            readings["values"][entry["key"]] = {"given": entry["given"], "value": entry["value"]}
        if "of" in entry:
            # A member the page names in words, the last of them its name, read where botocore's documentation of the
            # member has the words before it too (`_located`).
            readings["of"][entry["key"]] = entry["of"]
        if "sources" in entry:
            # What a request leaving the key's member out takes from what it names, on each operation the page gives.
            readings["sources"].setdefault(entry["key"], []).extend(entry["sources"])
        if "forwardedOn" in entry:
            # What a call forwarding an event gives the key, on each operation the page names.
            readings["forwardedOn"][entry["key"]] = entry["forwardedOn"]
        if "type" in entry:
            readings["resources"][entry["key"]] = {"type": entry["type"], "arn": entry["arn"]}
            if "namespace" in entry:
                # Another service's resource, the key read from the member botocore names as it is.
                readings["resources"][entry["key"]]["namespace"] = entry["namespace"]
                continue
        if "stored" in entry:
            stored.append(entry["key"])
            readings["storedMembers"][entry["key"]] = {"resource": entry["stored"], "member": entry["member"]}
            continue
        if not any(part in entry for part in ("member", "path", "members", "format", "version", "header", "flag")):
            # A key no member carries: the value the page gives it on the operations that always use it, or what a
            # forwarded event gives it.
            operations[entry["key"]] = operations.get(entry["key"], frozenset()) \
                | frozenset(entry.get("always", ()))
            continue
        if "version" in entry:
            member = f"{{{entry['member']}}}{entry['separator']}{{{entry['version']}}}"
            omitted[entry["key"]] = {entry["version"]: list(entry["unversioned"])}
        elif "format" in entry:
            member = FORMAT_VALUE_RE.sub(lambda part: f"{part.group('member')}={{{part.group('member')}}}",
                                         entry["format"])
        elif "path" in entry:
            member = entry["path"]
            readings["paths"].add((entry["key"], member))
        elif "header" in entry:
            # The request header the page names, read from the member botocore sends in it (`_located`).
            member = "^" + entry["header"]
        elif "flag" in entry:
            # The AWS CLI flag the page names, read from the member of the request's top level the AWS CLI spells as
            # it (`_flagged`), on the operations of its commands (`flags`).
            member = "--" + entry["flag"]
            readings["flags"][entry["key"]] = frozenset(entry["operations"])
        elif "members" in entry:
            member = OneOf(entry["members"])
        else:
            member = entry["member"] + (f"#{entry['field']}.*" if "field" in entry else "")
        named = entry.get("operations") or ([entry["operation"]] if "operation" in entry else [None])
        given = request.setdefault(entry["key"], {})
        for operation in named:
            if operation in given or given and (None in given) != (operation is None):
                raise ValueError(f"{entry['key']} is given two members for {operation or 'every operation'}")
            given[operation] = member
            _client_reading(readings, client, entry["key"], operation, member)
        if "operation" in entry or "operations" in entry:
            # An operation always giving the key a value carries no member of it.
            operations[entry["key"]] = operations.get(entry["key"], frozenset()) | frozenset(named) \
                | frozenset(entry.get("always", ()))


# For each namespace a vendored page gives keys of: its botocore model, each key read from the request with the member
# that carries it, each key read from the stored resource, and the operations each is read from.
SERVICES = {namespace: vendored_service(namespace) for namespace in CONDITION_SOURCES}
NO_SERVICE = {"request": {}, "stored": (), "caller": (), "keysOf": {}, "names": {}, "prefixes": {}, "defaults": {},
              "same": {}, "since": {}, "values": {}, "resources": {}, "paths": frozenset(), "qualifiers": {},
              "operationValues": {}, "forms": {}, "headers": {}, "apiValues": {}, "forwarded": {},
              "forwardedOnly": frozenset(), "clients": {}, "byClient": {}, "storedMembers": {}, "of": {}, "flags": {},
              "sources": {}, "forwardedOn": {}, "forwardedAs": {}}


def page_reads(namespace: str, key: str, operation: str) -> bool:
    """Whether a vendored page (`SERVICES`) says where the request of `operation`, or the resource it acts on, carries
    `key`: for every operation taking a key the page gives, but only for the operations the page names for it, where it
    names them, the namespace's other actions taking the key reading it by name, as any other key: Lambda's developer
    guide gives `lambda:FunctionUrlAuthType` the `AuthType` of CreateFunctionUrlConfig and UpdateFunctionUrlConfig, and
    AddPermission and RemovePermission, which the Service Authorization Reference gives it on too, name it
    `FunctionUrlAuthType` where they carry it. A key a page equates with a global key (`equated_keys`) the page gives
    on every operation taking it, and a key no member carries on the operations the page gives it a forwarded event's
    value on (`forwardedOn`)."""
    service = SERVICES.get(namespace, NO_SERVICE)
    if key in service.get("caller", ()) or key in service.get("keysOf", {}) or key in service.get("same", {}) \
            or key in service.get("since", {}):
        return True
    if key not in service["request"] and operation in service.get("forwardedOn", {}).get(key, {}):
        # A key no member carries, which a forwarded event gives a value.
        return True
    if key in equated_keys():
        # A key a page equates with a global key holds that key's value on every operation, read from no member.
        return True
    if key in service.get("names", {}) or key in service.get("qualifiers", {}):
        return operation in service["operations"][key]
    if operation in service.get("operationValues", {}).get(key, {}):
        # A key a page gives a value on some operations may be read from a member on others (`memorydb:TLSEnabled`).
        return True
    if key in service.get("apiValues", {}):
        # A key a request takes by the API it is of is the page's on every operation, read from no member.
        return True
    if key in service.get("forwarded", {}):
        return operation in service["forwarded"][key]["operations"]
    if key not in service["request"] and key not in service["stored"]:
        return False
    named = service.get("operations", {}).get(key)
    return named is None or operation in named

# The namespaces whose requests are also read by name, with the SDK clients each is read from: every namespace the
# request resources table reads the requests of (`regen_iam_request_resources.py`).
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
# The action AWS authorizes each operation as, where it is another action's name (`regen_iam_authorized_actions.py`).
AUTHORIZED_ACTIONS = REPO_ROOT / "src/main/resources/aws/iam-authorized-actions.json"
# The EC2 user guide's section on `ec2:Attribute` (tools/aws/fetch_ec2_attribute_key.py): what the key, and the key with
# a property's name after it, hold of a request (`attribute_keys`).
ATTRIBUTE_KEY_SOURCE = fetch_ec2_attribute_key.OUTPUT
# The AWS managed policies' documents (`regen_managed_policies.py`): what AWS compares the attribute key to on an
# action, beside the EC2 user guide's example policies (`names_properties`).
MANAGED_POLICY_DOCUMENTS = REPO_ROOT / "src/main/resources/iam/managed-policy-documents.json"
# A member botocore documents as checking a request "without actually making the request" (EC2's `DryRun`): the
# request's own, no attribute of the resource it acts on (`attribute_member`).
UNMADE_REQUEST_RE = re.compile(r"\bwithout actually making the request\b")
# A key the tag-on-create table reads: the tags a request names, and the keys of the tags it names, by the key's own
# name after its namespace, so a key that only holds tag keys in its name is read by name as any other
# (`sts:TransitiveTagKeys`, AssumeRole's `TransitiveTagKeys`).
TAG_KEY_RE = re.compile(r":(?:RequestTag/|ResourceTag/|TagKeys$)")
# The condition key tables of their own namespaces, whose every key an action takes, read or not, is left to them:
# IAM's (`regen_iam_condition_keys.py`), by action and key in each of its lists, and DynamoDB's
# (`regen_dynamodb_condition_keys.py`), by the keys of each action.
IAM_CONDITION_KEYS = REPO_ROOT / "src/main/resources/aws/iam-condition-keys.json"
DYNAMODB_CONDITION_KEYS = REPO_ROOT / "src/main/resources/aws/dynamodb-condition-keys.json"

# The locations a request carries a member outside its body and query string in, which the request condition reader
# does not read: a map of the headers a prefix names (S3's `x-amz-meta-`), which no key is named as.
OUTSIDE_THE_BODY = {"headers"}
# The botocore types of a member in a header the reader reads, one value of each: a list in a header is its values
# joined by commas, and a `jsonvalue` string a JSON document encoded in base64, neither of which a key holds as sent.
HEADER_TYPES = {"string", "boolean", "integer", "long"}
# The namespaces whose requests' members in the URI's path, at its top level, are read where a key names them, from the
# label of the route the request matches (`carried_member` spells one `/` and its label): EKS's DisassociateAccessPolicy
# carries its `policyArn`, which the Service Authorization Reference gives `eks:policyArn` as, in its path, and S3
# Tables' table operations carry their `namespace` and `name`, which it gives `s3tables:namespace` and
# `s3tables:tableName` as ("the namespaces created in the table bucket", "the name of the tables in the table bucket"),
# in theirs (RenameTable's `/tables/{tableBucketARN}/{namespace}/{name}/rename`), and the IoT Jobs data plane's
# DescribeJobExecution and UpdateJobExecution carry their `jobId`, which its page gives `iot:JobId` as ("Filters access
# by jobId for iotjobsdata:DescribeJobExecution and iotjobsdata:UpdateJobExecution APIs"), in theirs
# (`/things/{thingName}/jobs/{jobId}`). Bedrock AgentCore's GetEvent, DeleteEvent, ListEvents and ListSessions carry
# their `actorId` and `sessionId`, which its page gives `bedrock-agentcore:actorId` and `bedrock-agentcore:sessionId` as
# ("Filters access by Actor Id", "Filters access by Memory Session Id"), in theirs
# (`/memories/{memoryId}/actor/{actorId}/sessions/{sessionId}`). Granted for each namespace whose path members a key is
# read from, by the namespace of the action taking the key; another's are not read.
PATH_MEMBER_NAMESPACES = ("bedrock-agentcore", "eks", "iotjobsdata", "s3tables")
# The namespaces whose keys naming a path of request members (`PATH_KEY_RE`) are read: the members joined by `.`,
# stepped through from the request's top level, letter case aside, and at most one variable after a `/` or a `:`,
# which the request fills from each entry of the map the key names, its key, or each element of the list, its member
# of the variable's name. Granted for CodeBuild: its user guide's page on condition keys says "The condition keys
# cover most of the CodeBuild API request contexts", gives `codebuild:vpcConfig.vpcId` for the VPC of the
# CreateProject and UpdateProject requests, and says "You can use variables in condition key names like
# secondarySources/${sourceIdentifier}.location and secondaryArtifacts/${artifactIdentifier}.location, where you can
# specify your secondary source or secondary artifact identifier in the IAM policy". For KMS: its developer guide's
# page on condition keys says "To use the kms:EncryptionContext:context-key condition key, replace the context-key
# placeholder with the encryption context key. Replace the context-value placeholder with the encryption context
# value." For SageMaker: the Service Authorization Reference gives
# `sagemaker:CustomerMetadataProperties/${MetadataKey}` as "Filters access by a metadata key and value pair", a pair of
# the request's `CustomerMetadataProperties`. A variable is read in a JSON or CBOR body alone, which the reader reads as
# one tree, a map's keys included. Another namespace's such keys are not read.
PATH_KEY_NAMESPACES = ("codebuild", "kms", "sagemaker")
PATH_KEY_RE = re.compile(r"(?P<head>[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*)"
                         r"(?:[/:]\$\{(?P<variable>[A-Za-z0-9_]+)}"
                         r"(?:\.(?P<tail>[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*))?)?")
VARIABLE_PROTOCOLS = ("json", "rest-json", "smithy-rpc-v2-cbor")
# The types the reference gives a key that holds a boolean, which is read only from a boolean member, as a key holding
# an ARN takes no name a member also accepts (`keyTypes`): CodeBuild types `codebuild:source.buildspec` as one, and
# its page says of the string member it names that the key "supports only the Null operator to check the existence of
# the API field. It doesn't evaluate the content of the buildspec."
BOOLEAN_KEY_TYPES = frozenset({"Bool", "ArrayOfBool"})


def listed(types) -> bool:
    """Whether the reference types a key as a list of values alone (`ArrayOfString`, `ArrayOfARN`)."""
    return bool(types) and all(kind.startswith("ArrayOf") for kind in types)


def url(namespace: str) -> str:
    return f"{REFERENCE}v1/{namespace}/{namespace}.json"


def action_keys(namespace: str, reference: dict, models: dict[str, dict] | None = None) -> dict[str, list[str]]:
    """Every action of the namespace that takes a key it reads, with the ones it takes: those a vendored page gives
    (`SERVICES`), and those its request names by their own names in the namespace's SDK clients' `models`
    (`named_member`), a key the reference types as a boolean only from a boolean member (`BOOLEAN_KEY_TYPES`). A key
    a page gives the caller's account is taken where the action lists it, as is one a page equates with a global key
    (`equated_keys`), one a page gives the key of each pair another key holds where the action lists it and takes
    that key, one a page gives the names of members of, or as the qualifier of a resource's ARN, where the action
    lists it and the page names its operation, one a page gives whether an operation's resources are the same one
    where the action lists it and is a part of an operation the page names (`parts`), and one a page gives the time
    since a date of the resource's record where the action lists it and the page names its operation, as is one a
    page gives a value on each of some operations (`operationValues`), one a page gives a value on each request of
    one SDK client's API (`apiValues`) where the action lists it and the reference authorizes some operation of that
    client as the action (`client_actions`), and one a page gives on a call a service makes for a principal on some
    operations (`forwarded`), and one a page gives a forwarded event where the action lists it and the page names its
    operation for it (`forwardedOn`)."""
    service = SERVICES.get(namespace, NO_SERVICE)
    read = set(service["request"]) | set(service["stored"])
    vendored = service.get("vendored", frozenset())
    resource_keys = _resource_keys([reference])
    types = {entry["Name"].lower(): set(entry.get("Types") or ()) for entry in reference.get("ConditionKeys", [])
             if isinstance(entry, dict) and isinstance(entry.get("Name"), str)}
    found = {}
    for action in sorted(reference["Actions"], key=lambda entry: entry["Name"]):
        own = set(action.get("ActionConditionKeys") or ())
        name = f"{namespace}:{action['Name']}"
        keys = {key for key in read & _condition_keys(namespace, action, resource_keys)
                if key not in vendored or key in own or key in service["stored"]
                or action["Name"] in service["operations"].get(key, ())}
        candidates = set(named_candidates(namespace, action, frozenset(types))) \
            | parameter_candidates(namespace, action, resource_keys)
        for key in candidates:
            member = named_member(name, key, models or {}, listed(types.get(key.lower())))
            if member is not None and (not types.get(key.lower()) or not types[key.lower()] <= BOOLEAN_KEY_TYPES
                                       or named_type(name, member, models or {}) == "boolean"):
                keys.add(key)
        keys |= {key for key in service["caller"] if key in own}
        keys |= {key for key in equated_keys() if key in own}
        keys |= {key for key, paired in service["keysOf"].items() if key in own and paired in keys}
        keys |= {key for key in service["names"] if key in own and action["Name"] in service["operations"][key]}
        keys |= {key for key in service["qualifiers"] if key in own and action["Name"] in service["operations"][key]}
        keys |= {key for key, given in service["since"].items() if key in own and action["Name"] in given["operations"]}
        # A page may give a value on each operation on a resource whose row lists the key (`rds:Vpc`, a DB instance's).
        keys |= {key for key, valued in service["operationValues"].items()
                 if key in _condition_keys(namespace, action, resource_keys) and action["Name"] in valued}
        keys |= {key for key, valued in service["apiValues"].items()
                 if key in own and any(action["Name"] in client_actions(namespace, reference, client)
                                       for client in valued)}
        keys |= {key for key, given in service["forwarded"].items()
                 if key in own and action["Name"] in given["operations"]}
        keys |= {key for key, on in service["forwardedOn"].items() if key in own and action["Name"] in on}
        keys |= {key for key, operations in service["same"].items() if key in own
                 and any(operation == f"{namespace}:{named}" for operation in parts().get(name, {})
                         for named in operations)}
        if keys:
            found[name] = sorted(keys)
    return found


def client_actions(namespace: str, reference: dict, client: str) -> frozenset[str]:
    """The actions of the namespace the reference authorizes an operation of `client`, an SDK client, as: SES's v2
    SendEmail as `ses:SendEmail`, `ses:SendRawEmail` and `ses:SendTemplatedEmail`, its CreateEmailIdentity as
    `ses:CreateEmailIdentity` and `ses:TagResource`."""
    return frozenset(authorized["Name"] for operation in reference.get("Operations") or ()
                     if any(sdk.get("Name") == client for sdk in operation.get("SDK") or ())
                     for authorized in operation.get("AuthorizedActions") or ()
                     if authorized.get("Service") == namespace)


def named_type(action: str, member: tuple[str, str], models: dict[str, dict]) -> str | None:
    """The botocore type of each value the member `named_member` found for the action carries, a list's being its
    members'; None for an operation a vendored source gives the parameters of, which botocore types none of."""
    model = models[member[0]]
    if not model["metadata"]["protocol"]:
        return None
    _, shape = named_carried(model, model["operations"][action.split(":", 1)[1]]["input"]["shape"], member[1])
    return model["shapes"][shape].get("type")


def parameter_candidates(namespace: str, action: dict, resource_keys: dict) -> set[str]:
    """The keys an operation a vendored source gives the parameters of takes, on itself or its resource, that the
    source says are of what its request asks for (`PARAMETER_SOURCES`), letter case aside: OpenTunnel's endpoint
    takes `ec2-instance-connect:remotePort`, which the EC2 user guide says is the port of the connection the action
    establishes."""
    if namespace not in PARAMETER_SOURCES:
        return set()
    document = json.loads(PARAMETER_SOURCES[namespace]["source"].read_text(encoding="utf-8"))
    if action["Name"].lower() != document["operation"].lower():
        return set()
    said = {entry["key"].lower() for entry in document["keys"]}
    return {key for key in _condition_keys(namespace, action, resource_keys) if key.lower() in said}


@functools.cache
def primitive_types() -> frozenset[str]:
    """The botocore types of a property of a primitive data type, "such as strings or integers" as the EC2 user guide
    says: the scalar types pinned botocore's own parameter validator checks (`ParamValidator.SCALAR_TYPES`)."""
    try:
        validate = importlib.import_module("botocore.validate")
    except ImportError as missing:
        raise SystemExit("error: the ec2:Attribute keys read pinned botocore's scalar types; "
                         "pip install -r tools/aws/requirements.txt") from missing
    return frozenset(validate.ParamValidator.SCALAR_TYPES)


@functools.cache
def attribute_source() -> dict:
    """The vendored section on the attribute key (`ATTRIBUTE_KEY_SOURCE`)."""
    return json.loads(ATTRIBUTE_KEY_SOURCE.read_text(encoding="utf-8"))


def _sent_name(member: dict, name: str, protocol: str) -> str:
    """The name a request sends a member under outside an XML body, as `_sent_as_named` reads it: its `locationName`
    where it gives one, and EC2's form its `queryName`, else that name with its first letter upper-cased."""
    sent = member.get("locationName", name)
    if protocol == "ec2":
        return member.get("queryName") or sent[:1].upper() + sent[1:]
    return sent


@functools.lru_cache(maxsize=1)
def _parsed(path: Path, _modified: int, _size: int) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def _request_resources() -> dict:
    """The generated request-resources table (`REQUEST_RESOURCES`), parsed once for as long as the file is the same:
    it is asked for once for each of its hundreds of namespaces. Callers only read it."""
    stat = REQUEST_RESOURCES.stat()
    return _parsed(REQUEST_RESOURCES, stat.st_mtime_ns, stat.st_size)


@functools.cache
def _request_resource_rows() -> dict[str, list[dict]]:
    """Each operation's rows in the generated request-resources table (`REQUEST_RESOURCES`)."""
    operations = _request_resources()["operations"]
    return {operation: entry.get("resources", []) for operation, entry in operations.items()}


def attribute_identifiers(action: str, kinds: set[str]) -> frozenset[str]:
    """The top-level members of the action's request that name a resource of the types `kinds`, as the generated
    request-resources table reads them (each row's `fill`, `find` and `arn`): the resource whose attributes the key
    filters by is named by them, and they are none of its attributes."""
    paths = [path for row in _request_resource_rows().get(action, []) if row.get("type") in kinds
             for path in [*row.get("fill", {}).values(), *row.get("find", []), *([row["arn"]] if "arn" in row else [])]]
    return frozenset(re.split(r"[.\[{]", path, maxsplit=1)[0] for path in paths)


def attribute_member(model: dict, operation: str, key: str,
                     identifiers: frozenset[str] = frozenset()) -> tuple[str, str] | None:
    """The member of the operation's request the attribute key (`ec2:Attribute`, `attribute_source`), or that key with
    a property's name after it (`ec2:Attribute/Description`), is read from, as the path it is sent under and the shape
    of its value, as the EC2 user guide gives it: the key itself the primitive property its example names (`Attribute`,
    "filter access by the primitive Attribute property of the ModifyImageAttribute API action"); the key with a name the
    property sent under that name (ModifyLaunchTemplate's `DefaultVersion`, sent as `SetDefaultVersion`), where it is of
    a primitive data type, "such as strings or integers" (`primitive_types`), or where it is an object holding only the
    property the page names (`Value`), that one: "complex AttributeValue objects that contain only a Value property
    (such as the Description or ImdsSupport objects of the ModifyImageAttribute API action)". An object of several
    properties, which "the condition key can't be used with", gives none. The key "filter[s] access by an attribute of a
    resource", so a property that is the request's own gives none either: one naming the resource (`identifiers`), one
    botocore marks as the request's idempotency token, one it documents as checking the request "without actually
    making the request" (`DryRun`), and the one the key itself reads. None for any other key."""
    source = attribute_source()
    primitive = next(example for example in source["examples"] if example["kind"] == "primitive")["property"]
    named = source["key"] + "/"
    spec = model["operations"].get(operation)
    if spec is None or "input" not in spec:
        return None
    protocol = model["metadata"]["protocol"]
    members = model["shapes"][spec["input"]["shape"]].get("members", {})
    if key == source["key"]:
        sent, nested = primitive, None
    elif key.startswith(named) and key[len(named):] != primitive:
        sent, nested = key[len(named):], source["supports"]["value"]
    else:
        return None
    found = next(((name, member) for name, member in members.items() if _sent_name(member, name, protocol) == sent),
                 None)
    if found is None:
        return None
    name, member = found
    if name in identifiers or member.get("idempotencyToken") \
            or UNMADE_REQUEST_RE.search(_lead(member.get("documentation"))):
        return None
    held = model["shapes"][member["shape"]]
    if held["type"] in primitive_types():
        return sent, member["shape"]
    fields = held.get("members", {}) if held["type"] == "structure" else {}
    if nested is None or list(fields) != [nested] or model["shapes"][fields[nested]["shape"]]["type"] \
            not in primitive_types():
        return None
    return f"{sent}.{_sent_name(fields[nested], nested, protocol)}", fields[nested]["shape"]


def attribute_keys(namespace: str, reference: dict, models: dict[str, dict]) -> dict[str, list[str]]:
    """For each action of the namespace whose reference lists the attribute key (`attribute_source`) or the key with a
    variable naming a property (`ec2:Attribute/${AttributeName}`) on a resource type it acts on, the keys its request
    carries (`attribute_member`): the key itself where the reference lists it and the request has the property its
    page names, and the key with the name each property carrying it is sent under (ModifyFleet's
    `ec2:Attribute/ExcessCapacityTerminationPolicy`), leaving out those naming a resource of the types the reference
    lists the key on (`attribute_identifiers`). The page says each "filter[s] access by" the request's property
    ("allows only requests that modify an image's description to either Production or Development"), so each is the
    request's, though the reference lists it on a resource type and not on the action."""
    source = attribute_source()
    if source["key"].split(":", 1)[0] != namespace:
        return {}
    found: dict[str, list[str]] = {}
    for action in reference.get("Actions", []):
        operation = action["Name"]
        kinds = {resource["Name"] for resource in action.get("Resources", [])
                 if any(key == source["key"] or key.startswith(source["key"] + "/${")
                        for key in resource.get("ConditionKeys", []))}
        listed = {key for resource in action.get("Resources", []) for key in resource.get("ConditionKeys", [])}
        model = next((each for each in models.values() if operation in each.get("operations", {})), None)
        if model is None or not kinds:
            continue
        identifiers = attribute_identifiers(f"{namespace}:{operation}", kinds)
        protocol = model["metadata"]["protocol"]
        candidates = [source["key"]] if source["key"] in listed else []
        if any(key.startswith(source["key"] + "/${") for key in listed):
            candidates += [f"{source['key']}/{_sent_name(member, name, protocol)}" for name, member
                           in model["shapes"][model["operations"][operation]["input"]["shape"]]
                           .get("members", {}).items()]
        keys = sorted(key for key in candidates if attribute_member(model, operation, key, identifiers) is not None)
        named = source["key"] + "/"
        if source["key"] in listed and source["key"] not in keys \
                and names_properties(f"{namespace}:{operation}", [key[len(named):] for key in keys]):
            keys = sorted([*keys, source["key"]])
        if keys:
            found[f"{namespace}:{operation}"] = keys
    return found


@functools.cache
def compared_values(key: str) -> tuple[tuple[tuple[str, ...], frozenset[str]], ...]:
    """Each statement comparing `key` under any operator, of the EC2 user guide's example policies on the attribute
    key (`attribute_source`) and of the AWS managed policies (`MANAGED_POLICY_DOCUMENTS`), as the actions it lists,
    wildcards kept, and the values it compares the key to, the key's name matched letter case aside, as IAM matches
    keys. A statement listing no actions (`NotAction`) compares the key on no one action."""
    documents = [example["policy"] for example in attribute_source()["examples"]] \
        + list(json.loads(MANAGED_POLICY_DOCUMENTS.read_text(encoding="utf-8")).values())
    found = []
    for document in documents:
        for statement in fetch_ec2_attribute_key.statements(document):
            if "Action" not in statement:
                continue
            actions = [statement["Action"]] if isinstance(statement["Action"], str) else statement["Action"]
            values = {value for name, given in fetch_ec2_attribute_key.compared(statement).items()
                      if name.lower() == key.lower() for value in given}
            if values:
                found.append((tuple(actions), frozenset(values)))
    return tuple(found)


def names_properties(action: str, properties: Iterable[str]) -> bool:
    """Whether a policy AWS gives compares the attribute key, on `action`, to names of `properties` alone
    (`compared_properties`)."""
    return bool(compared_properties(action, properties))


def compared_properties(action: str, properties: Iterable[str]) -> frozenset[str]:
    """The names a policy AWS gives (`compared_values`) compares the attribute key (`attribute_source`) to, on `action`,
    where it compares it to names of the properties its request carries the key with a name of (`properties`,
    `EnableDnsSupport` for `ec2:Attribute/EnableDnsSupport`) alone: the EC2 user guide's example denies
    `ec2:ModifyImageAttribute` where `ec2:Attribute` is `Description` ("The condition key denies all requests that
    attempt to modify an image's description"), `AWS-SSM-RemediationAutomation-ExecutionRolePolicy` allows
    `ec2:ModifyVpcAttribute` where it is `EnableDnsSupport` or `EnableDnsHostnames`, and
    `AmazonRDSCustomServiceRolePolicy` `ec2:ModifyInstanceAttribute` where it is `InstanceType`, so on such an action
    the key holds the name of each such property the request sets (`property_names`). The reference lists the key on
    actions whose request has no property the EC2 user guide says it holds, and no page says what it holds there; an
    action no such policy names stays unread."""
    held = set(properties)
    return frozenset(name for actions, values in compared_values(attribute_source()["key"]) if values <= held
                     and any(fnmatch.fnmatchcase(action.lower(), listed.lower()) for listed in actions)
                     for name in values)


def property_names(action: str, keys: Iterable[str], model: dict) -> dict[str, tuple[str, str]]:
    """For `action`, whose request carries `keys`, the property each member is whose name the attribute key holds where
    a policy AWS gives names the action's properties so (`compared_properties`), by the path the member is sent under,
    with the shape of its value: each property the request carries the key with a name of (`attribute_member`), as
    `EnableDnsSupport.Value` for `EnableDnsSupport`, of the kind of those the policies compare it to. The EC2 user
    guide sets the kinds apart: "properties that are of a primitive data type (such as strings or integers), or complex
    AttributeValue objects that contain only a Value property", the second read from that property. Each name the
    policies give is an object's, so a primitive property (ModifyInstanceAttribute's `Value`, which sets the attribute
    its `Attribute` names) is not one the key holds the name of. Empty where no such policy names them, or `model` does
    not give the action's operation."""
    source = attribute_source()
    named = source["key"] + "/"
    operation = action.split(":", 1)[1]
    properties = {key[len(named):]: read for key in keys if key.startswith(named)
                  and (read := attribute_member(model, operation, key)) is not None}
    compared = compared_properties(action, properties)
    if source["key"] not in keys or not compared:
        return {}
    # An object's property is read from the one property it holds, under the object's name; a primitive from itself.
    objects = {properties[name][0] != name for name in compared}
    return {path: (name, shape) for name, (path, shape) in sorted(properties.items()) if (path != name) in objects}


def named_namespaces() -> dict[str, list[str]]:
    """The namespaces read by name, with the SDK clients each is read from."""
    return _request_resources()["namespaces"]


@functools.cache
def parts() -> dict[str, dict[str, list[str]]]:
    """Each action the request resources table checks a part of an operation as, the operation being checked as several
    (`kms:ReEncryptFrom` and `kms:ReEncryptTo`, ReEncrypt's), with each such operation and the members of its request
    the part's resources are named in (ReEncryptFrom's `SourceKeyId`)."""
    found: dict[str, dict[str, list[str]]] = {}
    for operation, entry in _request_resources()["operations"].items():
        for action in entry.get("actions") or {}:
            found.setdefault(action, {})[operation] = [
                member for resource in entry.get("resources", []) if resource.get("action") == action
                for member in (resource.get("fill") or {}).values()]
    return found


def part_operations(action: str, model: dict) -> list[str]:
    """The operations of `model` that `action`, which no operation of the model bears the name of, is a part of
    (`parts`): ReEncrypt, for `kms:ReEncryptFrom`; none for any other action."""
    namespace, name = action.split(":", 1)
    if name in model["operations"]:
        return []
    return sorted(operation for owner, operation in (entry.split(":", 1) for entry in parts().get(action, {}))
                  if owner == namespace and operation in model["operations"])


def part_operation(action: str, model: dict) -> str | None:
    """The one operation of `model` that `action` is a part of (`part_operations`); None for an action of none."""
    operations = part_operations(action, model)
    if len(operations) > 1:
        raise ValueError(f"{action} is a part of {', '.join(operations)}, not of one")
    return operations[0] if operations else None


def _part_held(action: str, operation: str, name: str, model: dict) -> tuple[list[str], dict[str, list[str]]]:
    """The members of `operation`'s request holding the one shape the model's other requests hold a member `name` in,
    and each part of the operation (`parts`) with the members its resources are named in; no members where `name`
    holds several shapes, or none."""
    shapes = {spec["shape"] for each in model["operations"].values() if "input" in each
              for member, spec in model["shapes"][each["input"]["shape"]].get("members", {}).items() if member == name}
    request = model["shapes"][model["operations"][operation]["input"]["shape"]].get("members", {})
    entry = f"{action.split(':', 1)[0]}:{operation}"
    each = {part: members[entry] for part, members in parts().items() if entry in members}
    held = [member for member, spec in request.items() if spec["shape"] in shapes] if len(shapes) == 1 else []
    return held, each


def part_holds(action: str, operation: str, name: str, model: dict) -> bool:
    """Whether `operation`'s request holds one member for each of its parts of the shape a member `name` holds in the
    model's other requests, which it does not have (ReEncrypt's `SourceEncryptionContext` and
    `DestinationEncryptionContext`, for Encrypt's `EncryptionContext`), so `part_member` reads the part's own."""
    held, each = _part_held(action, operation, name, model)
    request = model["shapes"][model["operations"][operation]["input"]["shape"]].get("members", {})
    return bool(held) and len(held) == len(each) and name not in request


def part_member(action: str, operation: str, name: str, model: dict) -> str:
    """The member of `operation`'s request the part of it checked as `action` reads a key from where a vendored page
    or the key's own name gives the member `name`, which the request does not have but holds as many members of the
    shape `name` holds as the operation has parts: the one botocore documents as used to do what it documents the
    member the part's resources are named in as used to do (ReEncryptFrom's `SourceEncryptionAlgorithm`, "use to
    decrypt", as its `SourceKeyId`), or else the one no other part reads (ReEncryptTo's
    `DestinationEncryptionAlgorithm`, botocore's "use to reecrypt" being no verb its `DestinationKeyId`'s "used to
    reencrypt" names)."""
    held, each = _part_held(action, operation, name, model)
    request = model["shapes"][model["operations"][operation]["input"]["shape"]].get("members", {})
    entry = f"{action.split(':', 1)[0]}:{operation}"
    if not held or len(held) != len(each):
        raise ValueError(f"{action} takes a key from {name}, which {entry}'s {len(each)} parts hold {len(held)} "
                         f"members of the shape of, not one each")

    def verb(member: str) -> str | None:
        found = USED_TO_RE.search(_lead(request[member].get("documentation")))
        return found.group("verb") if found else None

    taken = {}
    for part, members in each.items():
        verbs = {verb(member) for member in members if member in request} - {None}
        matching = [member for member in held if verb(member) in verbs]
        if len(matching) == 1:
            taken[part] = matching[0]
    left = [member for member in held if member not in taken.values()]
    if action not in taken and len(left) == 1 and len(taken) == len(each) - 1:
        taken[action] = left[0]
    if action not in taken:
        raise ValueError(f"{action} takes a key from {name}, which no one member of {entry}'s request holds for it")
    return taken[action]


@functools.cache
def read_elsewhere() -> frozenset[tuple[str, str]]:
    """Each action and key another condition key table gives, which is left to it."""
    iam = json.loads(IAM_CONDITION_KEYS.read_text(encoding="utf-8"))
    dynamodb = json.loads(DYNAMODB_CONDITION_KEYS.read_text(encoding="utf-8"))
    return frozenset({(row["action"], row["key"]) for rows in iam.values() if isinstance(rows, list)
                      for row in rows}
                     | {(action, key) for action, keys in dynamodb["actions"].items() for key in keys})


def named_candidates(namespace: str, action: dict, defined: frozenset[str] = frozenset()) -> list[str]:
    """The keys an action takes that its request may name by their own names: its own keys of its namespace, or of
    another prefix its reference defines (`defined`, letter case aside), not a tag's, not one a vendored page gives for
    it (`page_reads`), and not one whose name holds a slash (`Request/WebFunctionAuthType`), as no member's does,
    but before the variable of a key naming a path of members in a namespace `PATH_KEY_NAMESPACES` grants
    (`codebuild:secondarySources/${sourceIdentifier}.location`)."""
    name = f"{namespace}:{action['Name']}"
    return sorted(key for key in action.get("ActionConditionKeys") or ()
                  if (key.startswith(f"{namespace}:")
                      or key.lower() in defined)
                  and not TAG_KEY_RE.search(key)
                  and ("/" not in key or namespace in PATH_KEY_NAMESPACES
                       and PATH_KEY_RE.fullmatch(key.split(":", 1)[1]))
                  and not page_reads(namespace, key, action["Name"]) and (name, key) not in read_elsewhere())


def named_member(action: str, key: str, models: dict[str, dict], listed_key: bool = False) -> tuple[str, str] | None:
    """Where the action's request names a key by the key's own name: the SDK client and the path of the one member, at
    any depth, named as the key is after its namespace, letter case aside, that the request carries as a value or a
    list of values where the reader reads it (`_named_readable`), in one protocol. A key the reference types as a list
    of values alone (`listed_key`) is named by a list as each of its values is, where no member is named as the key
    itself: a list member named as the key is in the plural, its name followed by `s` (`lambda:Layer`, CreateFunction's
    `Layers`). None when no member is, or several
    are, as in the requests of an operation served without credentials, which no identity-based policy is checked on.
    A member in the URI's path is read only for an action of a namespace `PATH_MEMBER_NAMESPACES` grants. A key naming
    a path of members, in a namespace `PATH_KEY_NAMESPACES` grants, is read from the member at that path
    (`path_member`). In a namespace a vendored page says every key of is given by the member of its name, a member
    botocore sends where the page says (`same_name_locations`, a header or the query string) under the key's own name
    is named as the key too. A part of an operation
    whose request has no member of the name, but one of its shape for each part (`part_holds`), reads its own side's
    in its place (`part_member`): `kms:ReEncryptFrom`'s `kms:EncryptionContext:${EncryptionContextKey}`, from
    ReEncrypt's `SourceEncryptionContext`."""
    namespace, local = key.split(":", 1)
    path_labels = action.split(":", 1)[0] in PATH_MEMBER_NAMESPACES
    pathed = namespace in PATH_KEY_NAMESPACES and ("." in local or "${" in local)
    located = same_name_locations(action.split(":", 1)[0], models)
    found: dict[str, set[str]] = {}
    clients: dict[str, str] = {}
    for client, model in sorted(models.items()):
        for name in request_operations(action, model):
            operation = model["operations"][name]
            if "input" not in operation or served_unsigned(operation):
                continue
            shape = operation["input"]["shape"]
            own = _part_named(action, name, local, model) if name != action.split(":", 1)[1] else local
            if pathed:
                stepped = path_member(model, shape, own)
                paths = [stepped] if stepped else []
            else:
                names = {member for member in _member_names(model, shape) if member.lower() == own.lower()}
                plural = {member for member in _member_names(model, shape) if member.lower() == f"{own}s".lower()} \
                    if listed_key and not names else set()
                names |= location_named_members(model, shape, local, located)
                paths = member_paths(model, shape, names) if names else []
                # A member of the plural name names the key where it holds a list, and nowhere else.
                paths += [path for path in (member_paths(model, shape, plural) if plural else [])
                          if model["shapes"][_path_shape(model, shape, path)].get("type") == "list"]
            for path in paths:
                path = _wrapped_value(model, shape, path)
                if _named_readable(model, shape, path, path_labels):
                    found.setdefault(path, set()).add(model["metadata"]["protocol"])
                    clients.setdefault(path, client)
    if len(found) != 1 or len(next(iter(found.values()))) != 1:
        return None
    path = next(iter(found))
    return clients[path], path


def alternate_members(operation: str, path: str, models: dict[str, dict]) -> dict[str, str]:
    """The members of `operation`'s request that name what the list at `path`, a key's own, names, in a request giving
    them in its place, each with the first SDK client whose request has it: the field of a list of structures where
    botocore documents both lists with the sentence that one or the other is given (`EITHER_RE`, "You must specify
    either subnets or subnet mappings"), naming the two, and the structure has one field of the shape of the list's
    values. ELBv2's CreateLoadBalancer and SetSubnets give `elasticloadbalancing:Subnet` each `SubnetId` of their
    `SubnetMappings`, where they give no `Subnets`."""
    found: dict[str, str] = {}
    for client, model in sorted(models.items()):
        if "input" not in model["operations"].get(operation, {}):
            continue
        shapes = model["shapes"]
        members = shapes[model["operations"][operation]["input"]["shape"]].get("members", {})
        if path not in members or shapes[members[path]["shape"]].get("type") != "list":
            continue
        value = shapes[members[path]["shape"]]["member"]["shape"]
        for name, member in sorted(members.items()):
            if name == path or shapes[member["shape"]].get("type") != "list" \
                    or not all(_either(each) == {path.lower(), name.lower()} for each in (members[path], member)):
                continue
            fields = [field for field, spec in shapes[shapes[member["shape"]]["member"]["shape"]]
                      .get("members", {}).items() if spec["shape"] == value]
            if len(fields) == 1:
                found.setdefault(f"{name}.*.{fields[0]}", client)
    return found


def apis_carrying(operation: str, paths: dict[str, str], models: dict[str, dict]) -> dict[str, list[str]]:
    """The APIs, each its protocol and API version, whose request of `operation` has each member of `paths`, botocore's
    path by the member as the request carries it; empty where every API serving the operation has every one of them.
    Both Elastic Load Balancing APIs serve CreateLoadBalancer, and `SubnetMappings` is in the request of
    `query/2015-12-01` alone, so a Classic request adding it gives `elasticloadbalancing:Subnet` nothing by it."""
    def has(model: dict, path: str) -> bool:
        try:
            _path_shape(model, model["operations"][operation]["input"]["shape"], path)
        except KeyError:
            return False
        return True

    serving = {f"{model['metadata']['protocol']}/{model['metadata']['apiVersion']}": model
               for model in models.values() if "input" in model["operations"].get(operation, {})}
    carrying = {carried: sorted(api for api, model in serving.items() if has(model, path))
                for carried, path in paths.items()}
    return carrying if any(len(apis) < len(serving) for apis in carrying.values()) else {}


def _either(member: dict) -> set[str]:
    """The two members botocore documents a member as one of, one of which a request gives (`EITHER_RE`), each as the
    sentence names it, without its spaces; none where it says so of none."""
    found = EITHER_RE.search(member.get("documentation") or "")
    return {found[each].replace(" ", "").lower() for each in ("one", "other")} if found else set()


def _part_named(action: str, operation: str, local: str, model: dict) -> str:
    """A key's name after its namespace, `local`, for the part of `operation` checked as `action`: its first member,
    where the operation's request has none of that name but one of its shape for each part (`part_holds`), replaced
    by the part's own (`part_member`); as it is otherwise."""
    found = re.match(r"[A-Za-z0-9_-]+", local)
    if found is None:
        return local
    named = next((member for member in model["shapes"][model["operations"][operation]["input"]["shape"]]
                  .get("members", {}) if member.lower() == found.group(0).lower()), None)
    head = next((member for each in model["operations"].values() if "input" in each
                 for member in model["shapes"][each["input"]["shape"]].get("members", {})
                 if member.lower() == found.group(0).lower()), None)
    if named is not None or head is None or not part_holds(action, operation, head, model):
        return local
    return part_member(action, operation, head, model) + local[found.end():]


def request_operations(action: str, model: dict) -> list[str]:
    """The botocore operations whose requests carry the action's keys: the one of its own name, or, where no operation
    bears its name, each the request resources table checks it as a part of (`part_operations`: ReEncrypt, for
    `kms:ReEncryptFrom`), or, in a namespace a vendored page says every key of is given by the request member of its
    name on "the API on which the condition can be set" (`same_name`), each the model has that AWS authorizes as the
    action (`authorized_as`: `s3:ListBucket`'s ListObjects and ListObjectsV2, and HeadBucket, which carries none), or
    as the action when its request names a version (`versioned`), as the page's example sets `s3:GetObjectVersion`'s
    `s3:VersionId` in "a GET Object request"."""
    namespace, name = action.split(":", 1)
    if name in model["operations"]:
        return [name]
    parents = part_operations(action, model)
    if parents:
        return parents
    if namespace not in same_name():
        return []
    authorized = {operation for operation, as_action in authorized_as().get(namespace, {}).items()
                  if as_action == action and operation in model["operations"]}
    return sorted(authorized | set(versioned_operations(action, model)))


def versioned_operations(action: str, model: dict) -> list[str]:
    """The operations of `model` AWS authorizes as `action` when their request names a version (`versioned`, its own
    action with the version or one checked with it), in a namespace a vendored page says every key of is given by the
    request member of its name (`same_name`): GetObject and GetObjectAttributes, for `s3:GetObjectVersion`."""
    namespace = action.split(":", 1)[0]
    if namespace not in same_name():
        return []
    return sorted(operation for operation, entry in versioned().get(namespace, {}).items()
                  if (entry["with"] == action or action in entry.get("alsoWith", ()))
                  and operation in model["operations"])


def location_named_members(model: dict, shape: str, local: str, locations: frozenset[str]) -> set[str]:
    """The members at the top level of the request that botocore sends in one of `locations` under `local`, letter
    case aside: ListObjectsV2's MaxKeys, in the query string as `max-keys`; PutObjectAcl's ACL, as the `x-amz-acl`
    header."""
    return {name for name, member in model["shapes"][shape]["members"].items()
            if member.get("location") in locations and member.get("locationName", "").lower() == local.lower()}


def _wrapped_value(model: dict, shape: str, path: str) -> str:
    """The path of the one member of the structure at `path`, where the member named as the key wraps its one value
    (Bedrock Runtime's Converse `serviceTier`, a ServiceTier of one `type`, the tier InvokeModel sends as its
    `X-Amzn-Bedrock-Service-Tier` header); `path` itself for any other member."""
    for step in path.split("."):
        spec = model["shapes"][shape]
        shape = spec["member"]["shape"] if step == "*" and spec.get("type") == "list" else (
            spec.get("members", {}).get(step, {}).get("shape"))
        if shape is None:
            return path
    members = model["shapes"][shape].get("members", {}) if model["shapes"][shape].get("type") == "structure" else {}
    return f"{path}.{next(iter(members))}" if len(members) == 1 else path


def _member_names(model: dict, shape: str, seen: frozenset[str] = frozenset()) -> set[str]:
    """The name of every member of the shape, at any depth."""
    if shape in seen:
        return set()
    seen = seen | {shape}
    spec = model["shapes"][shape]
    names: set[str] = set()
    for name, member in spec.get("members", {}).items():
        names |= {name} | _member_names(model, member["shape"], seen)
    for field in ("member", "value"):
        if field in spec:
            names |= _member_names(model, spec[field]["shape"], seen)
    return names


def path_member(model: dict, shape: str, local: str) -> str | None:
    """The path of the member a key's name after its namespace names (`PATH_KEY_RE`), from the request's top level:
    each step the one member of its name, letter case aside, through each element of a list on the way (`*`), as
    `member_paths` spells one. Its variable steps into each entry of a map, `*()`, whose key fills it, or each element
    of a list of structures, `*(<member>)`, whose member of the variable's name fills it. None where a step names no
    one member, or the variable no map or list of structures."""
    found = PATH_KEY_RE.fullmatch(local)
    if found is None:
        return None
    steps: list[str] = []
    shape = _stepped(model, shape, found["head"].split("."), steps)
    if shape is None or found["variable"] is None:
        return ".".join(steps) if shape is not None else None
    spec = model["shapes"][shape]
    if spec.get("type") == "map":
        steps.append("*()")
        shape = spec["value"]["shape"]
    elif spec.get("type") == "list" and "members" in model["shapes"][spec["member"]["shape"]]:
        named = [name for name in model["shapes"][spec["member"]["shape"]].get("members", {})
                 if name.lower() == found["variable"].lower()]
        if len(named) != 1:
            return None
        steps.append(f"*({named[0]})")
        shape = spec["member"]["shape"]
    else:
        return None
    if found["tail"] and _stepped(model, shape, found["tail"].split("."), steps) is None:
        return None
    return ".".join(steps)


def _stepped(model: dict, shape: str, names: list[str], steps: list[str]) -> str | None:
    """The shape the members `names` reach from `shape`, each the one member of its name, letter case aside, stepping
    into each element of a list before it, with each step appended to `steps`; None where one names no one member."""
    for name in names:
        while model["shapes"][shape].get("type") == "list":
            steps.append("*")
            shape = model["shapes"][shape]["member"]["shape"]
        named = [member for member in model["shapes"][shape].get("members", {}) if member.lower() == name.lower()]
        if len(named) != 1:
            return None
        steps.append(named[0])
        shape = model["shapes"][shape]["members"][named[0]]["shape"]
    return shape


def uncaptured(path: str) -> str:
    """A member path with each step a variable is filled from (`*()`, `*(<member>)`) as the element step it is, `*`."""
    return ".".join("*" if step.startswith("*(") else step for step in path.split("."))


def _named_readable(model: dict, shape: str, path: str, path_labels: bool = False) -> bool:
    """Whether the request reader reads the member at `path`: a value or a list of values the request carries in its
    body, or at the top level of its query string; in a flat form only at the top level, a list as its numbered values
    (`flat_list_carried`). A member the request names as its whole body (`payload`) is no value of it: its own members
    are the body's. A path a variable is filled from in (`*()`, `*(<member>)`) is read in a JSON or CBOR body alone,
    of a request no member is the whole body of, so its steps are the body's own."""
    spec = model["shapes"][shape]
    first, _, rest = path.partition(".")
    protocol = model["metadata"]["protocol"]
    if "*(" in path:
        return protocol in VARIABLE_PROTOCOLS and "payload" not in spec and _named_readable(
            model, shape, uncaptured(path), path_labels)
    if spec.get("payload") == first:
        return bool(rest) and _named_readable(model, spec["members"][first]["shape"], rest, path_labels)
    if spec["members"][first].get("location") in OUTSIDE_THE_BODY or (protocol in FLAT_PROTOCOLS and "." in path) \
            or spec["members"][first].get("location") == "uri" and (not path_labels or "." in path):
        return False
    if spec["members"][first].get("location") == "header":
        # Read from the header by its own name, which no body spelling bears on.
        return _one_header_value(model, shape, path)
    if spec["members"][first].get("location") == "uri":
        # Read from the route's label by its own name, which no body spelling bears on.
        return _scalar_or_list(model, shape, path)
    if not _scalar_or_list(model, shape, path) or (protocol != "rest-xml" and not _sent_as_named(model, shape, path,
                                                                                                  protocol)):
        return False
    try:
        named_carried(model, shape, path)
    except ValueError:
        return False
    return True


def named_carried(model: dict, shape: str, path: str) -> tuple[str, str]:
    """The member at `path` as the request carries it (`carried_member`), with its botocore shape; for a list of values
    in a body, each value of it, as an ArrayOfString key holds them, and in a flat form each numbered parameter
    (`flat_list_carried`). A list in the query string is its one parameter, repeated. A body the request names a
    member as the whole of (`payload`, S3's CreateBucketConfiguration) is that member: a JSON object of its members,
    or its XML element, which the reader steps over as it does every body's outermost one. A step a variable is filled
    from keeps its place (`EncryptionContext.*()`), in a JSON or CBOR body, whose steps are the path's own."""
    if "*(" in path:
        carried, member = named_carried(model, shape, uncaptured(path))
        steps = carried.split(".")
        for index, step in enumerate(path.split(".")):
            if step.startswith("*("):
                steps[index] = step
        return ".".join(steps), member
    protocol = model["metadata"]["protocol"]
    first, _, rest = path.partition(".")
    if rest and model["shapes"][shape].get("payload") == first:
        return named_carried(model, model["shapes"][shape]["members"][first]["shape"], rest)
    carried, member = carried_member(model, shape, path, protocol == "rest-xml")
    if model["shapes"][member].get("type") != "list" or carried.startswith(("?", "/", "^")):
        return carried, member
    if protocol in FLAT_PROTOCOLS:
        return flat_carried(model, shape, path, protocol)
    return carried_member(model, shape, path + ".*", protocol == "rest-xml")


def flat_list_carried(model: dict, shape: str, path: str, protocol: str) -> tuple[str, str]:
    """A top-level list of a flat form, as botocore numbers its values from 1: under the list's name and the name of
    its member (`member` unless botocore names one) in a Query form (`TransitiveTagKeys.member.*`), under the name of
    its member alone for a flattened list, and under the list's own name in EC2's (`GroupId.*`), with the shape of each
    value."""
    spec = model["shapes"][model["shapes"][shape]["members"][path]["shape"]]
    element = spec["member"]
    if protocol == "ec2":
        prefix = path
    elif spec.get("flattened"):
        prefix = element.get("locationName", path)
    else:
        prefix = path + "." + element.get("locationName", "member")
    return prefix + ".*", element["shape"]


def flat_carried(model: dict, shape: str, path: str, protocol: str) -> tuple[str, str]:
    """The member at `path` of a flat form, each list's elements under `*` (`Destinations.*.Destination.ToAddresses`),
    with the shape of each value: each list the path passes through or ends at numbered as `flat_list_carried` numbers
    a top-level one (`Destinations.member.*.Destination.ToAddresses.member.*`), each other member under its name. A
    path stepping into a list's elements anywhere but after the list fails."""
    steps = path.split(".")
    carried = []
    for index, step in enumerate(steps):
        if step == "*":
            if index == 0 or not carried[-1].endswith("*"):
                raise ValueError(f"{path} steps into the elements of no list")
            continue
        if step not in model["shapes"][shape].get("members", {}):
            raise ValueError(f"{path} names no member {step}")
        member = model["shapes"][shape]["members"][step]["shape"]
        if model["shapes"][member].get("type") == "list":
            if index + 1 < len(steps) and steps[index + 1] != "*":
                raise ValueError(f"{path} steps into a member of the list {step}")
            spelled, shape = flat_list_carried(model, shape, step, protocol)
        else:
            spelled, shape = step, member
        carried.append(spelled)
    return ".".join(carried), shape


def _sent_as_named(model: dict, shape: str, path: str, protocol: str) -> bool:
    """Whether every member on the path is sent under its own name, as the reader looks it up outside an XML body: a
    member of the query string aside, botocore sends one under its `locationName` where it gives one, and EC2's form
    under its `queryName`, else that name with its first letter upper-cased."""
    for index, step in enumerate(path.split(".")):
        spec = model["shapes"][shape]
        if step == "*":
            shape = (spec.get("member") or spec["value"])["shape"]
            continue
        member = spec["members"][step]
        if index == 0 and member.get("location") == "querystring":
            return True
        sent = member.get("locationName", step)
        if protocol == "ec2":
            sent = member.get("queryName") or sent[:1].upper() + sent[1:]
        if sent != step:
            return False
        shape = member["shape"]
    return True


def request_members(namespace: str, model: dict | None, actions: dict[str, list[str]],
                    client: str | None = None,
                    held: dict[str, frozenset[str]] | None = None) -> dict[str, dict[str, list[str]]]:
    """For every action of the namespace and key read from its request, where the request carries the value; only the
    keys a page read in `client`'s model gives, where it is named, each operation in the client `read_in` gives it."""
    found = {}
    for action, key, path, _ in _located(namespace, model, actions, client, held):
        found.setdefault(action, {}).setdefault(key, []).append(path)
    service = SERVICES.get(namespace, NO_SERVICE)
    for key, words in sorted(service.get("of", {}).items()):
        # A member a page names in words is read from some request taking its key, or the words name no member.
        taken = any(key in keys for action, keys in actions.items() if action.startswith(f"{namespace}:"))
        if taken and (client is None or client in service["clients"].get(key, ())) \
                and not any(key in keys for keys in found.values()):
            raise ValueError(f"a vendored page names {key}'s member in words ending in its name, after '{words}', "
                             f"which no request of an action taking {key} has")
    return found


def member_shapes(namespace: str, model: dict | None, actions: dict[str, list[str]],
                  client: str | None = None,
                  held: dict[str, frozenset[str]] | None = None) -> dict[str, dict[str, str]]:
    """For every action of the namespace, the botocore shape of each request member a key is read from; only the keys
    a page read in `client`'s model gives, where it is named, each operation in the client `read_in` gives it."""
    found = {}
    for action, _, path, shape in _located(namespace, model, actions, client, held):
        if shape is not None:
            found.setdefault(action, {})[path] = shape
    return found


def unsigned(model: dict | None, action: str) -> bool:
    """Whether botocore marks the operation of `action` as served without credentials: `authtype: none`, Smithy's
    `noAuth` alone. A namespace botocore does not model marks none."""
    return served_unsigned((model or {}).get("operations", {}).get(action.split(":", 1)[1], {}))


def read_in(page: str, operation: str, held: dict[str, frozenset[str]] | None) -> str:
    """The SDK client whose model a reading a page gives in `page`'s model is read in for `operation`: `page`'s, unless
    its model has no such operation and one other client of the namespace (`held`, each client's operations) has it,
    as EventBridge's CreateEventSource is in `eventbridgev2` alone, where its page reads PutEvents in `events`."""
    if held is None or operation in held.get(page, frozenset()):
        return page
    others = [client for client, operations in sorted(held.items()) if client != page and operation in operations]
    return others[0] if len(others) == 1 else page


def _given(given: dict, operation: str):
    """The member a page gives a key on `operation`, else on every operation (None), else None."""
    return given.get(operation, given.get(None))


def _located(namespace: str, model: dict | None, actions: dict[str, list[str]], client: str | None = None,
             held: dict[str, frozenset[str]] | None = None):
    """Each (action, key, path, shape) of a key the namespace reads from its requests, the path as `members` gives
    it and the shape botocore gives the member; only the keys a page read in `client`'s model gives, where it is
    named, each operation in the client `read_in` gives it (`held`, each client's operations)."""
    service = SERVICES[namespace]
    protocol = model["metadata"]["protocol"]
    for action, keys in sorted(actions.items()):
        if not action.startswith(f"{namespace}:") or unsigned(model, action):
            continue
        # A part of an operation (`parts`) is read from the operation's request.
        part = part_operation(action, model)
        name_of = part or action.split(":", 1)[1]
        for key in keys:
            if key not in service["request"]:
                continue
            if held is not None and not any(name_of in operations for operations in held.values()):
                # A permission no SDK client of the namespace has a request for (EventBridge's PutWebhookEvents, which
                # a webhook's URL takes) carries no member.
                continue
            # A vendored page names the operations it reads a key from; another taking the key is not read.
            if name_of not in service.get("operations", {}).get(key, {name_of}):
                continue
            if client is None:
                given = service["request"][key]
            else:
                # Each client's request is read where a page gives an operation a reading in that client's model, or
                # in the model of a client lacking the operation, which another client of the namespace has (`read_in`).
                pages = [page for page in service["clients"].get(key, ())
                         if read_in(page, name_of, held) == client
                         and _given(service["byClient"][page]["request"][key], name_of) is not None]
                if not pages:
                    continue
                given = service["byClient"][pages[0]]["request"][key]
            members = _given(given, name_of)
            if members is None:
                continue
            # A source may give one value several members (`paths`): each is read.
            for member in members if isinstance(members, tuple) else (members,):
                if "{" in member:
                    yield from _formatted(action, key, member, model, protocol)
                    continue
                name, _, document = member.partition("#")
                operation = model["operations"].get(name_of)
                if operation is None and key in service.get("vendored", ()) \
                        and key not in service.get("operations", {}):
                    # A permission of no request of its own taking a key a vendored page names the member of for
                    # every action taking it (S3 Tables' GetTableData) carries no member; an operation a page names
                    # for its key, and one taking a key read otherwise, has to be botocore's. A botocore operation
                    # gone is still seen: the members it carried leave the table, which request-condition-keys-check
                    # compares.
                    continue
                if operation is None or "input" not in operation:
                    raise ValueError(f"{action} takes {key} but botocore has no request for it")
                # A vendored page gives a member by its path, or by its name, letter case aside, wherever it is; a
                # member it gives by its path from the top level (`paths`) is read there alone.
                shape = operation["input"]["shape"]
                # A page naming the header giving the key reads the member botocore sends in that header alone, and one
                # naming an AWS CLI flag the member the AWS CLI spells as it.
                header = name.startswith("^")
                flag = name.startswith("--")
                exact = header or flag or (key, name) in service.get("paths", ())
                paths = sorted(location_named_members(model, shape, name[1:], frozenset({"header"}))) if header \
                    else _flagged(model, shape, name[2:]) if flag \
                    else [name] if "." in name or exact else member_paths(
                        model, shape, {member for member in _member_names(model, shape)
                                       if member.lower() == name.lower()})
                if isinstance(members, OneOf) and not paths:
                    # One of the members a page gives, which the request may name by its ARN (`arn_names`): one it
                    # has neither of carries no value, as any member a vendored page names that its request lacks.
                    paths = member_paths(model, shape, {each for each in _member_names(model, shape)
                                                        if each.lower() == f"{name}Arn".lower()})
                    if not paths:
                        continue
                if part and not paths and "." not in name and not document:
                    # A part reads the member of its own of those its operation holds in place of the one named.
                    paths = [part_member(action, part, name, model)]
                vendored = key in service.get("vendored", ())
                if vendored and "." not in name and not exact and not document:
                    # A request carrying the member a vendored page names outside its body, or as a structure, which
                    # the page does not say which value of holds the key, carries no value read here.
                    paths = [path for path in paths if _in_the_body(model, operation["input"]["shape"], path,
                                                                     namespace in PATH_MEMBER_NAMESPACES)
                             and _scalar_or_list(model, operation["input"]["shape"], path)]
                    if not paths:
                        continue
                words = service.get("of", {}).get(key)
                if words is not None:
                    # A page naming the member in words ("the access entry type") reads it where botocore's
                    # documentation of the member has the words before its name too ("The type of the new access
                    # entry"); a member of the name botocore documents as something else is not the one the page names.
                    undocumented = [path for path in paths if words.lower() not in _lead(
                        (_member_spec(model, operation["input"]["shape"], path) or {}).get("documentation"))]
                    if undocumented:
                        raise ValueError(f"a vendored page names {key}'s member as the {words} {name}, but botocore "
                                         f"documents {action}'s {', '.join(undocumented)} as no {words}'s")
                if not paths:
                    raise ValueError(f"{action} takes {key} but its request has no {name} member")
                # A member a source gives by its path from the top level is read there, a flat form numbering each
                # list it passes through (`flat_carried`); one found by its name is read at the top level alone.
                nested = [path for path in paths if protocol in FLAT_PROTOCOLS and "." in path and not exact]
                if nested:
                    raise ValueError(f"{action} takes {key} from {', '.join(nested)}, which a flat form does not carry")
                for path in paths:
                    if protocol in FLAT_PROTOCOLS and exact:
                        yield (action, key, *flat_carried(model, operation["input"]["shape"], path, protocol))
                        continue
                    within, top = path, operation["input"]["shape"]
                    first, _, rest = path.partition(".")
                    if rest and model["shapes"][top].get("payload") == first:
                        # A body the request names a member as the whole of is that member, its outermost element or
                        # object, which the reader steps over (`named_carried`): S3's InventoryConfiguration.
                        within, top = rest, model["shapes"][top]["members"][first]["shape"]
                    try:
                        carried, shape = carried_member(model, top, within, protocol == "rest-xml")
                    except KeyError as e:
                        raise ValueError(f"{action} takes {key} from {path}, which its request does not have") from e
                    if document and model["shapes"][shape].get("type") not in ("string", "blob"):
                        raise ValueError(f"{action} takes {key} from a document in {path}, which is not a string or "
                                         f"a blob")
                    if model["shapes"][shape].get("type") == "list" and not document:
                        # Each value of a list of them, as an ArrayOfString key holds them: in an XML body each
                        # element botocore names the list's own by.
                        carried, shape = carried_member(model, top, within + ".*", True) if protocol == "rest-xml" \
                            else (carried + ".*", model["shapes"][shape]["member"]["shape"])
                    if model["shapes"][shape].get("type") == "map" and "${" in key and exact:
                        # A map a page gives a key ending in a variable by its path: each entry's value, under the
                        # key its own key fills the variable of.
                        carried, shape = carried + ".*()", model["shapes"][shape]["value"]["shape"]
                    yield action, key, carried + (f"#{document}" if document else ""), shape


def _flagged(model: dict, shape: str, flag: str) -> list[str]:
    """The member of the top level of a request the AWS CLI takes as the flag `flag`, spelled as botocore's
    `xform_name` spells it with hyphens (`enable-execute-command`, RunTask's `enableExecuteCommand`); none where no
    member is."""
    # Imported here so that a module reading the generated table alone needs no botocore.
    from botocore import xform_name

    return [member for member in model["shapes"][shape].get("members", {}) if xform_name(member, "-") == flag]


def _formatted(action: str, key: str, template: str, model: dict, protocol: str):
    """The (action, key, path, shape) of a key a vendored page gives as a format of request members: the format with
    each member's place holding the path the request carries it at, in braces (`VPCId={VPC.VPCId}`), and no shape. Each
    member must be one member of the request."""
    operation = model["operations"].get(action.split(":", 1)[1])
    if operation is None or "input" not in operation:
        raise ValueError(f"{action} takes {key} but botocore has no request for it")

    def carried(found: re.Match) -> str:
        paths = member_paths(model, operation["input"]["shape"], {found.group("member")})
        if len(paths) != 1:
            raise ValueError(f"{action} takes {key} from {found.group('member')}, which its request has "
                             f"{len(paths)} of, not one")
        return "{" + carried_member(model, operation["input"]["shape"], paths[0], protocol == "rest-xml")[0] + "}"
    yield action, key, FORMAT_PLACE_RE.sub(carried, template), None


def _in_the_body(model: dict, shape: str, path: str, path_labels: bool) -> bool:
    """Whether the request carries the member at `path` where the reader reads it: in its body, its query string, a
    header holding one value (`_one_header_value`), or, where `path_labels` (`PATH_MEMBER_NAMESPACES`), at the top
    level of its URI's path; not in a map of headers."""
    location = model["shapes"][shape]["members"][path.split(".", 1)[0]].get("location")
    if location == "header":
        return _one_header_value(model, shape, path)
    return location not in OUTSIDE_THE_BODY and (location != "uri" or path_labels and "." not in path)


def _one_header_value(model: dict, shape: str, path: str) -> bool:
    """Whether the request's header member at `path` holds one value the reader reads as sent (`HEADER_TYPES`)."""
    if "." in path:
        return False
    spec = model["shapes"][model["shapes"][shape]["members"][path]["shape"]]
    return spec.get("type") in HEADER_TYPES and not spec.get("jsonvalue")


def _path_shape(model: dict, shape: str, path: str) -> str:
    """The shape of the member at `path`, a path of member names and `*` for each element of a list or a map."""
    for step in path.split("."):
        spec = model["shapes"][shape]
        shape = (spec.get("member") or spec.get("value"))["shape"] if step == "*" else spec["members"][step]["shape"]
    return shape


def _scalar_or_list(model: dict, shape: str, path: str) -> bool:
    """Whether the member at `path` holds a value or a list of them, not a structure or a map."""
    spec = model["shapes"][_path_shape(model, shape, path)]
    return spec.get("type") not in ("structure", "map") and (
        spec.get("type") != "list" or model["shapes"][spec["member"]["shape"]].get("type") not in ("structure", "map",
                                                                                                   "list"))


def carried_member(model: dict, shape: str, path: str, xml: bool) -> tuple[str, str]:
    """The member at `path`, as `member_paths` spells it, as the request carries it, with its botocore shape: the
    same path in a form or a JSON body; in an XML body the elements botocore names, a list's own by the name of its
    member. A member of the query string is `?` and the parameter's name (`?vpcid`), read from the query of a request
    of any protocol, one of the URI's path `/` and its label (`/policyArn`), read from the route the request matches,
    and one in a header `^` and the header's name (`^X-Amzn-SageMaker-Target-Model`), read from the request's headers
    in any protocol. An XML body is read from its elements alone, so a member in a map of headers, or one reached
    through a map or a flattened list, which do not nest as these paths do, fails rather than being read wrong."""
    first = model["shapes"][shape]["members"].get(path.split(".", 1)[0], {})
    if first.get("location") == "querystring" and "." not in path:
        return "?" + first.get("locationName", path), first["shape"]
    if first.get("location") == "header" and "." not in path:
        return "^" + first.get("locationName", path), first["shape"]
    if first.get("location") == "uri" and "." not in path:
        return "/" + first.get("locationName", path), first["shape"]
    steps = []
    for index, step in enumerate(path.split(".")):
        spec = model["shapes"][shape]
        if step == "*":
            element = spec.get("member") or spec["value"]
            if xml and ("member" not in spec or spec.get("flattened")):
                raise ValueError(f"{path} reaches the elements of a map or a flattened list, "
                                 "which the XML reader does not read")
            steps.append(element.get("locationName", "member") if xml else "*")
            shape = element["shape"]
            continue
        member = spec["members"][step]
        if xml and index == 0 and "location" in member:
            raise ValueError(f"{path} is carried in the {member['location']}, which the XML reader does not read")
        steps.append(member.get("locationName", step) if xml else step)
        shape = member["shape"]
    return ".".join(steps), shape


def render(document: dict) -> str:
    return json.dumps(document, indent=2) + "\n"


def _source_resource(resource) -> bool:
    """Whether a `sourceMembers` resource is one `source_members` writes: a type and the members filling its
    variables, the types an ARN a member gives may be of and that member, or a type its service finds by the one member
    and when the request leaves another out."""
    if not isinstance(resource, dict):
        return False
    if set(resource) == {"type", "fill"}:
        return isinstance(resource["type"], str) and bool(resource["type"]) \
            and isinstance(resource["fill"], dict) and bool(resource["fill"]) \
            and all(isinstance(part, str) and part for pair in resource["fill"].items() for part in pair)
    if "find" in resource:
        return {"type", "fill", "find"} <= set(resource) <= FOUND_SOURCE_KEYS \
            and isinstance(resource["type"], str) and bool(resource["type"]) and resource["fill"] == {} \
            and isinstance(resource["find"], list) and len(resource["find"]) == 1 \
            and isinstance(resource["find"][0], str) and bool(resource["find"][0]) \
            and all(isinstance(resource.get(part, {}), dict) for part in ("when", "unless"))
    return set(resource) == {"types", "arn"} and isinstance(resource["arn"], str) and bool(resource["arn"]) \
        and isinstance(resource["types"], list) and bool(resource["types"]) \
        and all(isinstance(kind, str) and kind for kind in resource["types"])


def validate(document: dict) -> list[str]:
    """Problems that make the vendored file unusable, rather than merely out of date."""
    problems = []
    for section in ("actions", "members"):
        if not isinstance(document.get(section), dict) or not document[section]:
            problems.append(f"{section} is missing or empty")
    if problems:
        return problems
    actions, members = document["actions"], document["members"]
    key_kinds = document.get("keyResourceTypes")
    if not isinstance(key_kinds, dict):
        problems.append("keyResourceTypes is missing")
        key_kinds = {}
    entries: dict[str, list[str]] = {}
    for entry, action in _authorized_names().items():
        entries.setdefault(action, []).append(entry)
    for action, keys in key_kinds.items():
        takes = set(actions.get(action, [])).union(*(actions.get(entry, []) for entry in entries.get(action, [])))
        for key, kinds in keys.items():
            if key not in takes or not kinds or kinds != sorted(set(kinds)):
                problems.append(f"{action} gives {key} the resource types {kinds}, but neither it nor an operation "
                                f"authorized as it takes the key, or they are no sorted list of types")
    rows = document.get("actionResourceTypes")
    if not isinstance(rows, dict):
        problems.append("actionResourceTypes is missing")
        rows = {}
    for action, keys in key_kinds.items():
        kinds = rows.get(action)
        if not isinstance(kinds, list) or not kinds or kinds != sorted(set(kinds)) or not all(
                set(types) <= set(kinds) for types in keys.values() if isinstance(types, list)):
            problems.append(f"actionResourceTypes gives {action} no sorted list of the resource types it has a row "
                            f"for, holding each type keyResourceTypes gives its keys")
    if "lambda:Request/WebFunctionAuthType" not in actions.get("lambda:CreateWebFunctionEndpoint", []):
        problems.append("lambda:CreateWebFunctionEndpoint takes no lambda:Request/WebFunctionAuthType")
    if "lambda:Resource/WebFunctionAuthType" not in actions.get("lambda:GetWebFunctionEndpoint", []):
        problems.append("lambda:GetWebFunctionEndpoint takes no lambda:Resource/WebFunctionAuthType")
    if members.get("redshift:GetClusterCredentials", {}).get("redshift:DbUser") != ["DbUser"]:
        problems.append("redshift:GetClusterCredentials does not read redshift:DbUser from DbUser")
    if members.get("ec2-instance-connect:OpenTunnel", {}).get("ec2-instance-connect:remotePort") != ["?remotePort"]:
        problems.append("ec2-instance-connect:OpenTunnel does not read ec2-instance-connect:remotePort from its "
                        "remotePort query parameter")
    if members.get("s3:ListObjectsV2", {}).get("s3:max-keys") != ["?max-keys"]:
        problems.append("s3:ListObjectsV2 does not read s3:max-keys from its max-keys query parameter")
    record_name = "ChangeBatch.Changes.Change.ResourceRecordSet.Name"
    if members.get("route53:ChangeResourceRecordSets", {}).get(
            "route53:ChangeResourceRecordSetsNormalizedRecordNames") != [record_name]:
        problems.append("route53:ChangeResourceRecordSets does not read its record names from " + record_name)
    if document.get("memberShapes", {}).get("route53:ChangeResourceRecordSets", {}).get(record_name) != "DNSName":
        problems.append(f"route53:ChangeResourceRecordSets does not give {record_name} the shape DNSName")
    if document.get("protocols", {}).get("route53:ChangeResourceRecordSets") != "rest-xml":
        problems.append("route53:ChangeResourceRecordSets is not read as rest-xml")
    key_types = document.get("keyTypes")
    if not isinstance(key_types, dict) or not all(
            isinstance(types, list) and types and all(isinstance(kind, str) and kind for kind in types)
            for types in key_types.values()):
        problems.append("keyTypes is no list of types for each key")
    else:
        untyped = sorted({key for keys in actions.values() for key in keys} - set(key_types))
        if untyped:
            problems.append(f"keyTypes gives no types for {', '.join(untyped[:5])}")
        member_types = document.get("memberTypes", {})
        # A key the table gives a value for each value of its member holds that value, not the member's. A mapping
        # of another shape is left to the check of memberValues below.
        mapped = document.get("memberValues")
        mapped = mapped if isinstance(mapped, dict) else {}
        boolean = sorted(f"{action} {key}" for action, keys in members.items() for key, paths in keys.items()
                         if key_types.get(key) and set(key_types[key]) <= BOOLEAN_KEY_TYPES
                         and (not all(value in ("true", "false") for value in mapped[action][key].values())
                              if isinstance(mapped.get(action), dict) and isinstance(mapped[action].get(key), dict)
                              else any(member_types.get(action, {}).get(path) != "boolean" for path in paths)))
        if boolean:
            problems.append(f"a key typed as a boolean is read from a member that holds none, nor takes a boolean for "
                            f"its value: {', '.join(boolean[:5])}")
    if members.get("codebuild:CreateProject", {}).get("codebuild:vpcConfig.vpcId") != ["vpcConfig.vpcId"]:
        problems.append("codebuild:CreateProject does not read codebuild:vpcConfig.vpcId from vpcConfig.vpcId")
    if members.get("kms:Encrypt", {}).get("kms:EncryptionContext:${EncryptionContextKey}") != ["EncryptionContext.*()"]:
        problems.append("kms:Encrypt does not read kms:EncryptionContext:${EncryptionContextKey} from each pair of its "
                        "EncryptionContext")
    if members.get("kms:Decrypt", {}).get("kms:EncryptionContextKeys") != ["EncryptionContext.*()"]:
        problems.append("kms:Decrypt does not read kms:EncryptionContextKeys from the key of each pair of its "
                        "EncryptionContext")
    if members.get("kms:Decrypt", {}).get("kms:RecipientAttestation:ImageSha384") != [
            "Recipient.AttestationDocument#pcrs.0"] \
            or members.get("kms:GenerateRandom", {}).get("kms:RecipientAttestation:NitroTPMPCR4") != [
                "Recipient.AttestationDocument#nitrotpm_pcrs.4"]:
        problems.append("kms:Decrypt and kms:GenerateRandom do not read their attestation keys from the registers of "
                        "the attestation document of their Recipient")
    if "kms:CallerAccount" not in document.get("callerAccountKeys", []) \
            or "kms:CallerAccount" not in actions.get("kms:DescribeKey", []):
        problems.append("kms:DescribeKey does not carry kms:CallerAccount, the caller's account")
    if members.get("kms:GenerateDataKeyPair", {}).get("kms:DataKeyPairSpec") != ["KeyPairSpec"]:
        problems.append("kms:GenerateDataKeyPair does not read kms:DataKeyPairSpec from its KeyPairSpec")
    if members.get("kms:CreateGrant", {}).get("kms:GrantConstraintType") != ["Constraints.*()"] \
            or document.get("memberNames", {}).get("kms:GrantConstraintType") != [
                "EncryptionContextEquals", "EncryptionContextSubset"]:
        problems.append("kms:CreateGrant does not read kms:GrantConstraintType from the encryption context types of "
                        "its Constraints")
    if members.get("kms:Decrypt", {}).get("kms:RequestAlias") != ["KeyId"] \
            or document.get("namePrefixes", {}).get("kms:RequestAlias") != "alias/":
        problems.append("kms:Decrypt does not read kms:RequestAlias from the alias name or ARN of its KeyId")
    defaults = document.get("memberDefaults", {})
    if defaults.get("kms:GenerateDataKey", {}).get("kms:EncryptionAlgorithm") != "SYMMETRIC_DEFAULT" \
            or defaults.get("kms:Encrypt", {}).get("kms:EncryptionAlgorithm") != "SYMMETRIC_DEFAULT" \
            or defaults.get("kms:ReEncryptTo", {}).get("kms:EncryptionAlgorithm") != "SYMMETRIC_DEFAULT":
        problems.append("kms:EncryptionAlgorithm is not SYMMETRIC_DEFAULT on GenerateDataKey and on an Encrypt or a "
                        "ReEncrypt giving no algorithm")
    if members.get("kms:ReEncryptFrom", {}).get("kms:EncryptionAlgorithm") != ["SourceEncryptionAlgorithm"] \
            or members.get("kms:ReEncryptTo", {}).get("kms:EncryptionAlgorithm") != ["DestinationEncryptionAlgorithm"] \
            or members.get("kms:ReEncryptFrom", {}).get("kms:RequestAlias") != ["SourceKeyId"] \
            or members.get("kms:ReEncryptTo", {}).get("kms:RequestAlias") != ["DestinationKeyId"]:
        problems.append("ReEncrypt's parts do not read kms:EncryptionAlgorithm and kms:RequestAlias from the source "
                        "and the destination members of their own")
    if any(members.get(part, {}).get(key) != [f"{side}EncryptionContext.*()"]
           for part, side in (("kms:ReEncryptFrom", "Source"), ("kms:ReEncryptTo", "Destination"))
           for key in ("kms:EncryptionContext:${EncryptionContextKey}", "kms:EncryptionContextKeys")):
        problems.append("ReEncrypt's parts do not read the encryption context keys from the source and the "
                        "destination encryption contexts of their own")
    for part in ("kms:ReEncryptFrom", "kms:ReEncryptTo"):
        if document.get("sameResourceKeys", {}).get(part) != ["kms:ReEncryptOnSameKey"]:
            problems.append(f"{part} does not take kms:ReEncryptOnSameKey, whether ReEncrypt's keys are one")
    elapsed = document.get("elapsedKeys", {}).get("kms:TrailingDaysWithoutKeyUsage", {})
    if elapsed.get("actions") != ["kms:DisableKey", "kms:ScheduleKeyDeletion"] \
            or (elapsed.get("unit"), elapsed.get("rounding")) != ("day", "down") \
            or (elapsed.get("record"), elapsed.get("created")) != ("GetKeyLastUsage", "KeyCreationDate") \
            or {"used": True, "member": "KeyLastUsage.Timestamp"} not in elapsed.get("formulas", []) \
            or elapsed.get("recordedBy", {}).get("ReEncrypt") != ["KeyId", "SourceKeyId"]:
        problems.append("kms:TrailingDaysWithoutKeyUsage is not the whole days since the last use of DisableKey's and "
                        "ScheduleKeyDeletion's key, as GetKeyLastUsage records it, with ReEncrypt recording both of "
                        "its keys")
    uploaded = document.get("uploadKeys", {})
    if not isinstance(uploaded, dict) or any(
            not isinstance(entry, dict) or not {"upload", "action", "keys"} <= set(entry)
            or not set(entry) <= {"upload", "action", "keys", "notHeld"} or not entry["keys"]
            or any(key not in members.get(entry["upload"], {}) or key not in actions.get(entry["action"], [])
                   for key in entry["keys"])
            or any(key in members.get(operation, {}) for key in entry["keys"])
            for operation, entry in uploaded.items()):
        problems.append("uploadKeys is not the keys an operation takes from what its upload's creation reads from "
                        "its request, listed on the action it is checked as, and its own request does not give")
    entry_lists = document.get("entryLists", {})
    if not isinstance(entry_lists, dict) or any(
            not isinstance(listed, str) or not any(path.startswith(f"{listed}.*.")
                                                   for paths in members.get(action, {}).values() for path in paths)
            for action, listed in entry_lists.items()):
        problems.append("entryLists is not the list of each action's request whose entries' fields its keys read")
    elif entry_lists.get("events:PutEvents") != "Entries":
        problems.append("events:PutEvents does not authorize each of its Entries on its own")
    elif entry_lists.get("ecs:RegisterTaskDefinition") != "containerDefinitions":
        problems.append("ecs:RegisterTaskDefinition does not check each of its containerDefinitions on its own")
    if defaults.get("kms:GetKeyPolicy", {}).get("kms:PolicyName") != "default":
        problems.append("kms:GetKeyPolicy does not give kms:PolicyName the value default without a PolicyName")
    member_values = document.get("memberValues", {})
    if not isinstance(member_values, dict) or any(
            not isinstance(keys, dict) or any(
                key not in members.get(action, {}) or not isinstance(taken, dict) or not taken
                or not all(isinstance(given, str) and isinstance(value, str) for given, value in taken.items())
                for key, taken in keys.items())
            for action, keys in member_values.items()):
        problems.append("memberValues is not the value each key read from a member takes for a value of it")
    elif members.get("kms:CreateKey", {}).get("kms:MultiRegionKeyType") != ["MultiRegion"] \
            or member_values.get("kms:CreateKey", {}).get("kms:MultiRegionKeyType") != {"true": "PRIMARY"}:
        problems.append("kms:CreateKey does not give kms:MultiRegionKeyType the value PRIMARY where its MultiRegion "
                        "is true")
    property_names = document.get("propertyNames", {})
    if not isinstance(property_names, dict) or any(
            not isinstance(keys, dict) or any(
                not isinstance(named, dict) or not named
                or not all(isinstance(name, str) and member in members.get(action, {}).get(key, [])
                           for member, name in named.items())
                for key, named in keys.items())
            for action, keys in property_names.items()):
        problems.append("propertyNames is not the name of the property each member a key reads is")
    qualifiers = document.get("qualifiers", {})
    if not isinstance(qualifiers, dict) or any(
            not isinstance(qualifier, dict) or not isinstance(qualifier.get("type"), str)
            or not isinstance(qualifier.get("names", {}), dict) or any(
                not isinstance(names, list) or not names
                or not set(names) <= set(members.get(action, {}).get(key, []))
                for action, names in qualifier.get("names", {}).items())
            for key, qualifier in qualifiers.items()):
        problems.append("qualifiers is not the type each key holds the qualifier of, with the members of an action "
                        "it reads that give the name as it is")
    elif members.get("states:DescribeStateMachine", {}).get("states:StateMachineQualifier") != ["stateMachineArn"] \
            or qualifiers.get("states:StateMachineQualifier") != {
                "type": "statemachine", "names": {"states:CreateStateMachineAlias": ["name"]}}:
        problems.append("states:DescribeStateMachine does not read states:StateMachineQualifier from the qualifier "
                        "of its stateMachineArn, nor CreateStateMachineAlias from the alias's name")
    if members.get("cloudwatch:CreateResourceMetricsConfiguration", {}).get("cloudwatch:ResourceArn") != [
            "ResourceArn"]:
        problems.append("cloudwatch:CreateResourceMetricsConfiguration does not read cloudwatch:ResourceArn from "
                        "ResourceArn")
    unmodeled = document.get("parameterOperations")
    if not isinstance(unmodeled, dict) or list(unmodeled) != sorted(unmodeled) or any(
            not isinstance(operation, str) or not operation.startswith(namespace + ":")
            or operation not in members for namespace, operation in unmodeled.items()):
        problems.append("parameterOperations is not each namespace, sorted, with the operation botocore does not model "
                        "whose request members the table reads")
    sources = document.get("sourceMembers", {})
    if not isinstance(sources, dict) or any(
            not isinstance(keys, dict) or any(
                key not in document.get("actions", {}).get(action, []) or not isinstance(entry, dict)
                or set(entry) - {"member", "unset", "sources"} or not isinstance(entry.get("member"), str)
                or not isinstance(entry.get("sources"), list) or not entry["sources"]
                or any(not _source_resource(resource) for resource in entry["sources"])
                for key, entry in keys.items())
            for action, keys in sources.items()):
        problems.append("sourceMembers is not, for keys the actions take, the member of a record each holds and the "
                        "resources a request names the record by")
    arn_resources = document.get("arnKeyResources", {})
    if not isinstance(arn_resources, dict) or any(
            not isinstance(keys, dict) or any(
                len(members.get(action, {}).get(key) or []) != 1 or not isinstance(resource, dict)
                or not isinstance(resource.get("type"), str)
                or len({"fill", "namespace", "place"} & set(resource)) != 1
                or "fill" in resource and (not isinstance(resource["fill"], dict) or not resource["fill"])
                or "namespace" in resource and (set(resource) != {"namespace", "type"}
                                                or not isinstance(resource["namespace"], str))
                or "place" in resource and (set(resource) != {"place", "type"} or not isinstance(resource["place"], str)
                                            or "{" + resource["place"] + "}" not in members[action][key][0])
                for key, resource in keys.items())
            for action, keys in arn_resources.items()):
        problems.append("arnKeyResources is not the resource of a type and its fill, another service's type, or a type "
                        "and the place of its ID, each key read from one member is the ARN of")
    elif arn_resources.get("ecs:RunTask", {}).get("ecs:cluster") != {"type": "cluster",
                                                                    "fill": {"ClusterName": "cluster"}} \
            or arn_resources.get("secretsmanager:GetSecretValue", {}).get("secretsmanager:SecretId") != {
                "type": "Secret", "fill": {"SecretId": "SecretId"}}:
        problems.append("ecs:RunTask's cluster and secretsmanager:GetSecretValue's SecretId do not give ecs:cluster "
                        "and secretsmanager:SecretId the ARN of the cluster and of the secret they name")
    elif arn_resources.get("ecs:CreateService", {}).get("ecs:namespace") != {"namespace": "servicediscovery",
                                                                            "type": "namespace"}:
        problems.append("ecs:CreateService does not give ecs:namespace the ARN of the Cloud Map namespace it names")
    elif arn_resources.get("s3:PutObject", {}).get("s3:x-amz-server-side-encryption-aws-kms-key-id") != {
            "namespace": "kms", "type": "key"}:
        problems.append("s3:PutObject does not give s3:x-amz-server-side-encryption-aws-kms-key-id the ARN of the KMS "
                        "key it names")
    elif arn_resources.get("bedrock:Converse", {}).get("bedrock:GuardrailIdentifier") != {
            "type": "guardrail", "place": "guardrailConfig.guardrailIdentifier"}:
        problems.append("bedrock:Converse does not give bedrock:GuardrailIdentifier the ARN of the guardrail its "
                        "guardrailConfig names by its ID")
    return problems


def _reference(namespace: str, source_dir: Path | None) -> dict:
    if source_dir is not None:
        return json.loads((source_dir / f"{namespace}.json").read_text(encoding="utf-8"))
    return json.loads(vendored_sources.fetch_bytes(url(namespace), headers={"Accept": "application/json"},
                                                   timeout=30))


@functools.cache
def _model(data: Path, client: str) -> dict:
    return load_model(latest_model_dir(data, client))


def _models(data: Path, namespace: str) -> dict[str, dict]:
    """The models of the SDK clients a namespace is read by name from, by client, and of the operations botocore does
    not model that a vendored source gives the parameters of (`PARAMETER_SOURCES`), by source."""
    models = {client: _model(data, client) for client in named_namespaces().get(namespace, [])}
    if namespace in PARAMETER_SOURCES:
        source = PARAMETER_SOURCES[namespace]["source"]
        models[source.name] = parameter_model(json.loads(source.read_text(encoding="utf-8")))
    return models


def parameter_model(document: dict) -> dict:
    """A vendored source's operation (`PARAMETER_SOURCES`) in botocore's shape: the operation, named as botocore names
    one, with its first letter upper-cased (`openTunnel`, OpenTunnel), or as the action the source says it is
    authorized as (`airflow:AccessAirflowResource`), whose request carries each parameter in its query string, in no
    protocol botocore names; one the source gives as a list (`lists`) is one of strings."""
    operation = document["action"].split(":", 1)[1] if "action" in document \
        else document["operation"][:1].upper() + document["operation"][1:]
    lists = document.get("lists", ())
    return {"metadata": {"protocol": None}, "operations": {operation: {"input": {"shape": "Request"}}}, "shapes": {
        "Request": {"type": "structure", "members": {
            parameter: {"shape": "Strings" if parameter in lists else "String", "location": "querystring",
                        "locationName": parameter}
            for parameter in document["parameters"]}},
        "String": {"type": "string"}, "Strings": {"type": "list", "member": {"shape": "String"}}}}


def _actions(source_dir: Path | None, botocore_data: Path | None) \
        -> tuple[dict[str, list[str]], dict[str, list[str]], dict[str, dict[str, list[str]]], dict[str, list[str]]]:
    """The `actions`, `keyTypes`, `keyResourceTypes` and `actionResourceTypes` sections the reference gives: each key
    of an action, with the types the reference of the key's namespace gives it, letter case aside, as IAM matches keys
    (an action of EC2 Instance Connect takes `MaxTunnelDuration`, its list of keys gives `maxTunnelDuration`), the
    resource types it lists a key on where that is some of the action's (`key_resource_types`), and the rows of each
    such action (`action_resource_types`)."""
    data, _ = resolve_botocore_data(botocore_data)
    actions, types = {}, {}
    candidates: dict[str, set[str]] = {}
    loaded: dict[str, dict[str, dict]] = {}
    references: dict[str, dict] = {}
    for namespace in sorted(set(SERVICES) | set(named_namespaces()) | set(PARAMETER_SOURCES)):
        reference = references[namespace] = _reference(namespace, source_dir)
        loaded[namespace] = _models(data, namespace)
        actions.update(action_keys(namespace, reference, loaded[namespace]))
        defined = {entry["Name"].lower(): list(entry.get("Types") or [])
                   for entry in reference.get("ConditionKeys", [])
                   if isinstance(entry, dict) and isinstance(entry.get("Name"), str)}
        types.update(defined)
        for action, keys in attribute_keys(namespace, reference, loaded[namespace]).items():
            actions[action] = sorted(set(actions.get(action, [])) | set(keys))
            for key in keys:
                # A key with a property's name is typed as the reference types the key with its variable.
                variable = next((name for name in defined if "/" in key and name.startswith(
                    key.lower().rsplit("/", 1)[0] + "/${")), None)
                types.setdefault(key.lower(), defined.get(key.lower()) or defined.get(variable, []))
        candidates.update({f"{namespace}:{action['Name']}": set(named_candidates(namespace, action, frozenset(defined)))
                           for action in reference["Actions"]})
    actions.update(operation_entries(actions, types, lambda namespace: loaded.get(namespace) or _models(data,
                                                                                                         namespace),
                                     candidates))
    for namespace in sorted(available_sources()):
        for entry, keys in available_entries(namespace, references[namespace], data, types).items():
            actions[entry] = sorted(set(actions.get(entry, ())) | set(keys))
    unread = unread_operations(actions)
    if unread:
        raise ValueError(f"a vendored page names {', '.join(unread)} for its key, but no action taking it is that "
                         f"operation's or authorizes it: the page or its operation names changed")
    keys = {key for taken in actions.values() for key in taken}
    key_kinds = key_resource_types(actions, references)
    return (dict(sorted(actions.items())), {key: types[key.lower()] for key in sorted(keys) if types.get(key.lower())},
            key_kinds, action_resource_types(key_kinds, references))


@functools.cache
def every_resource_keys(entry: str) -> frozenset[str]:
    """The keys of the operation `entry` names that a vendored page's policies need on every resource it is checked on
    (`everyResource`): the DB engine and class RDS's guide conditions a CreateDBInstance on for the DB instance, option
    group, parameter group and subnet group in one statement. Empty for an operation no page shows such a policy of."""
    namespace, _, operation = entry.partition(":")
    given = [json.loads(granted["source"].read_text(encoding="utf-8")).get("everyResource", {})
             for granted in CONDITION_SOURCES.get(namespace, ())]
    return frozenset(key for shown in given if shown.get("operation") == operation for key in shown["keys"])


def key_resource_types(actions: dict[str, list[str]], references: dict[str, dict]) -> dict[str, dict[str, list[str]]]:
    """For each action, the keys the table reads that the reference lists on some of the resource types the action acts
    on, not on all of them and not on the action itself, each with those types: a key is in a resource's context only
    where the reference lists it in that resource's row ("Condition keys might be supported with an action, or with
    an action and a specific resource. Pay close attention to whether the key is in the same row as a specific
    resource type"), so ModifyInstanceAttribute's `ec2:Attribute/InstanceType`, in its `instance` row, is not in the
    context of a security group it names. A row's keys are those it lists, or the resource type's own where it lists
    none (`_condition_keys`); a key with a property's name is listed as the key with its variable
    (`ec2:Attribute/${AttributeName}`), letter case aside. An operation AWS authorizes under another action's name
    takes the keys of that action's rows. A key a vendored page's policies need on every resource of an operation
    (`every_resource_keys`) stays on each: CreateDBInstance's subnet group is checked with the engine asked for."""
    named = _authorized_names()
    found: dict[str, dict[str, list[str]]] = {}
    for entry, keys in actions.items():
        action = entry
        listed = _reference_action(references, entry)
        if listed is None and named.get(entry, "").count(":") == 1:
            action = named[entry]
            listed = _reference_action(references, action)
        if listed is None:
            continue
        resource_keys = _resource_keys([references[action.split(":", 1)[0]]])
        rows = {resource["Name"]: _condition_keys(action.split(":", 1)[0], {"Resources": [resource]}, resource_keys)
                for resource in listed.get("Resources") or [] if isinstance(resource, dict)}
        everywhere = every_resource_keys(entry)
        for key in keys:
            if key in everywhere or _listed_in(key, listed.get("ActionConditionKeys") or []):
                continue
            kinds = sorted(kind for kind, row in rows.items() if _listed_in(key, row))
            if kinds and len(kinds) < len(rows):
                found.setdefault(action, {})[key] = kinds
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def action_resource_types(key_kinds: dict[str, dict[str, list[str]]],
                          references: dict[str, dict]) -> dict[str, list[str]]:
    """For each action `key_kinds` gives keys of, the resource types the reference gives it a row for. A key is left
    out of a check only where the resource's row does not list it; a resource of a type the action has no row for is
    one the reference does not tell the keys of, so its check keeps them: PUT's rows name no Method, though PutMethod
    puts one, and the reference names PutMethod for `apigateway:Request/ApiKeyRequired`."""
    return {action: sorted({resource["Name"]
                            for resource in _reference_action(references, action).get("Resources") or []
                            if isinstance(resource, dict) and isinstance(resource.get("Name"), str)})
            for action in key_kinds}


def _authorized_names() -> dict[str, str]:
    """The action each operation AWS authorizes under another action's name is authorized as, by its
    `namespace:operation`."""
    return {f"{namespace}:{operation}": action for namespace, operations in authorized_as().items()
            for operation, action in operations.items() if isinstance(action, str)}


def _reference_action(references: dict[str, dict], action: str) -> dict | None:
    """The Service Reference's entry for `action` (`namespace:Name`), or None where its namespace lists no such
    action."""
    namespace, name = action.split(":", 1)
    return next((each for each in references.get(namespace, {}).get("Actions", []) if each["Name"] == name), None)


def _listed_in(key: str, listed: Iterable[str]) -> bool:
    """Whether the reference lists the key among `listed`, itself or as a key with a variable in place of a name it
    has (`ec2:Attribute/${AttributeName}` for `ec2:Attribute/InstanceType`), letter case aside."""
    return any(re.fullmatch(re.sub(r"\\\$\\\{\w+\\}", ".+", re.escape(each)), key, re.IGNORECASE)
               for each in listed)


@functools.cache
def authorized_as() -> dict[str, dict]:
    """The action each operation AWS authorizes under another action's name is authorized as, by namespace."""
    return json.loads(AUTHORIZED_ACTIONS.read_text(encoding="utf-8"))["authorizedActions"]


@functools.cache
def authorized_by_method() -> dict[str, list[str]]:
    """The operations AWS authorizes as the action their route's HTTP method names, by namespace."""
    return json.loads(AUTHORIZED_ACTIONS.read_text(encoding="utf-8"))["authorizedByMethod"]


def operation_entries(actions: dict[str, list[str]], key_types: dict[str, list[str]],
                      models: Callable[[str], dict[str, dict]],
                      candidates: dict[str, set[str]] | None = None) -> dict[str, list[str]]:
    """Each operation AWS authorizes under another action's name taking a key read from requests, under its own name,
    with the keys of that action its own request carries, none included: its request is not the action's own
    operation's, so the table gives its members apart. Those are the keys read from the action's own requests, and
    any other the action takes that the operation's request names by the key's own name (`candidates`, the keys
    `named_candidates` gives each action): `s3:PutObject` takes `s3:x-amz-copy-source`, which only CopyObject's and
    UploadPartCopy's requests send. A vendored key is the operation's where its page names the
    operation (Converse's `bedrock:GuardrailIdentifier`, in its `guardrailConfig`), and another where the operation's
    request names it as `named_member` reads it (Converse's `bedrock:ServiceTier`, its `serviceTier`'s one `type`);
    StartAsyncInvoke, which carries no tier, takes none of InvokeModel's `X-Amzn-Bedrock-Service-Tier` header."""
    found: dict[str, list[str]] = {}
    for namespace, operations in sorted(authorized_as().items()):
        service = SERVICES.get(namespace, NO_SERVICE)
        for operation, action in sorted(operations.items()):
            entry = f"{namespace}:{operation}"
            # The operation's own name under another namespace is that namespace's operation, its request the
            # action's own (the Jobs data plane's StartCommandExecution is iot:StartCommandExecution).
            if not isinstance(action, str) or action == entry or not actions.get(action) \
                    or action.split(":", 1)[1] == operation:
                continue
            keys = []
            for key in sorted(set(actions[action]) | (candidates or {}).get(action, set())):
                if key in service.get("apiValues", {}):
                    # A key a request takes by the API it is of is the operation's as it is the action's.
                    keys.append(key)
                    continue
                valued = service.get("operationValues", {})
                if operation in valued.get(key, {}):
                    keys.append(key)
                    continue
                if key in valued and key not in service["request"] and key not in service["stored"]:
                    continue
                if key in service["request"] or key in service["stored"]:
                    if operation in service.get("operations", {}).get(key, ()):
                        keys.append(key)
                        continue
                    if page_reads(namespace, key, operation):
                        continue
                member = named_member(entry, key, models(namespace), listed(key_types.get(key.lower())))
                typed = set(key_types.get(key.lower(), ()))
                if member is not None and (not typed or not typed <= BOOLEAN_KEY_TYPES
                                           or named_type(entry, member, models(namespace)) == "boolean"):
                    keys.append(key)
            found[entry] = sorted(keys)
    return found


# The fetchers of the vendored tables of the operations a namespace's own keys on what a request carries,
# `<namespace>:Request/<Name>`, are available during, each on the page of the SDK client its actions are listed for,
# where the reference lists those keys on the resource types the namespace's actions act on and not on the actions;
# each table's namespace is its keys' (`available_sources`). Granted for API Gateway: its
# management actions are HTTP methods (`apigateway:POST`), which every operation creating a resource of any type is
# authorized as, so the reference lists `apigateway:Request/ApiName` on the RestApis and Apis types and on no action,
# and the Service Authorization Reference's tables of its keys say which operations each is available during
# ("Filters access by API name. Available during the CreateRestApi and UpdateRestApi operations",
# `fetch_apigateway_conditions.py`).
AVAILABLE_KEY_FETCHERS = (fetch_apigateway_conditions,)
# The fetchers of the vendored sentences of a service's guide equating a key of the service with a global key, the
# value the global key holds on a request being the service key's where an action takes it (`equated_keys`). Granted
# for EC2: the reference lists `ec2:Region` on every EC2 action ("Filters access by the name of the AWS Region"), and
# the EC2 user guide says which Region ("All Amazon EC2 actions support the aws:RequestedRegion and ec2:Region
# condition keys"; "Alternatively, you can use the condition key ec2:Region", after a policy using
# `aws:RequestedRegion`), `fetch_ec2_equated_condition_keys.py`.
EQUATED_KEY_FETCHERS = (fetch_ec2_equated_condition_keys,)
# A key on what a request carries, with its name after `Request/`.
REQUEST_KEY_RE = re.compile(r"^[a-z0-9-]+:Request/(?P<name>[A-Za-z0-9]+)$")


@functools.cache
def equated_keys() -> dict[str, str]:
    """Each key a vendored page of `EQUATED_KEY_FETCHERS` equates with a global key, with that key: one global key a
    key, which no page equates with another."""
    found: dict[str, str] = {}
    for fetcher in EQUATED_KEY_FETCHERS:
        for row in json.loads(fetcher.OUTPUT.read_text(encoding="utf-8"))["keys"]:
            if found.setdefault(row["key"], row["equals"]) != row["equals"]:
                raise ValueError(f"{row['key']} is equated with {found[row['key']]} and with {row['equals']}")
    return dict(sorted(found.items()))


@functools.cache
def available_sources() -> dict[str, object]:
    """Each namespace a vendored table of `AVAILABLE_KEY_FETCHERS` gives the keys of, with the table's fetcher: the
    one namespace its keys are of."""
    found = {}
    for fetcher in AVAILABLE_KEY_FETCHERS:
        namespaces = {row["key"].split(":", 1)[0]
                      for row in json.loads(fetcher.OUTPUT.read_text(encoding="utf-8"))["keys"]}
        if len(namespaces) != 1 or namespaces & set(found):
            raise ValueError(f"{fetcher.OUTPUT.name} gives the keys of {sorted(namespaces)}, not of one namespace of "
                             f"its own")
        found[namespaces.pop()] = fetcher
    return found


@functools.cache
def available_rows(namespace: str) -> tuple[dict, ...]:
    """The rows of the vendored table of a namespace `available_sources` gives."""
    return tuple(json.loads(available_sources()[namespace].OUTPUT.read_text(encoding="utf-8"))["keys"])


def _available_member(model: dict, operation: str, name: str) -> tuple[str, str] | None:
    """The member of the operation's request named `name`, letter case aside, at any depth, as its JSON body carries
    it (`_sent_in_json`), with its botocore shape, where the request has one such member, a value or a list of values
    in its body, as any key is read by its own name; None where the client has no such operation, or its request none
    or several, or none in a JSON body (VARIABLE_PROTOCOLS's JSON ones), the one body these tables' requests have."""
    spec = model["operations"].get(operation)
    if spec is None or "input" not in spec or served_unsigned(spec) \
            or model["metadata"]["protocol"] not in ("json", "rest-json"):
        return None
    shape = spec["input"]["shape"]
    if "payload" in model["shapes"][shape]:
        return None
    paths = member_paths(model, shape, {member for member in _member_names(model, shape)
                                        if member.lower() == name.lower()})
    readable = [path for path in paths if "location" not in model["shapes"][shape]["members"][path.split(".", 1)[0]]
                and _scalar_or_list(model, shape, path)]
    return _sent_in_json(model, shape, readable[0]) if len(readable) == 1 else None


def _sent_in_json(model: dict, shape: str, path: str) -> tuple[str, str]:
    """The member at `path` as a JSON body carries it, each step under the name botocore sends it by, its
    `locationName` where it gives one (API Gateway v2's `ApiKeyRequired`, sent as `apiKeyRequired`), as the reader
    looks a JSON body's members up; each value of a list of values, as an ArrayOfString key holds them; with the
    botocore shape of the value."""
    steps = []
    for step in path.split("."):
        spec = model["shapes"][shape]
        if step == "*":
            steps.append("*")
            shape = spec["member"]["shape"]
            continue
        steps.append(spec["members"][step].get("locationName", step))
        shape = spec["members"][step]["shape"]
    if model["shapes"][shape].get("type") == "list":
        steps.append("*")
        shape = model["shapes"][shape]["member"]["shape"]
    return ".".join(steps), shape


@functools.cache
def available_keys(data: Path, namespace: str) -> dict[tuple[str, str], dict]:
    """Each (operation, key) the vendored table of a namespace `available_sources` gives says a `Request/` key is
    available during, read by the key's name after `Request/` (`_available_member`), with the clients whose requests
    it is read in, the member as they carry it, its shape in the first of them (`model`), and the APIs it is read for
    (`apis`). A client's request is read where the client has the operation, its page names it for the key and its
    request carries the member; the clients reading it must carry it under one name, of one botocore type, in one
    protocol. Where another client has the operation too (v1's CreateAuthorizer, beside v2's whose `authorizerType`
    alone carries `apigateway:Request/AuthorizerType`), `apis` gives each reading client's API, its protocol and API
    version as the request resources table spells one (`rest-json/2018-11-29`), and the reader reads the member in a
    request of one of them alone (`memberApis`): it otherwise takes a request by its operation's name alone. Empty
    where every client having the operation reads it (CreateDeployment's `stageName`). Any other operation a row
    names leaves the key unread there: one no client has (the reference page's `CreateDomain`), or one no request
    carries a member of the key's name in (CreateRestApi's `name`, for `apigateway:Request/ApiName`)."""
    models = {client: _model(data, client) for client in named_namespaces()[namespace]}
    named: dict[tuple[str, str], set[str]] = {}
    for row in available_rows(namespace):
        if REQUEST_KEY_RE.match(row["key"]) and row["model"] in models:
            for operation in row["operations"]:
                named.setdefault((operation, row["key"]), set()).add(row["model"])
    api = {client: f"{model['metadata']['protocol']}/{model['metadata']['apiVersion']}"
           for client, model in models.items()}
    found = {}
    for (operation, key), pages in sorted(named.items()):
        having = {client for client, model in models.items() if operation in model["operations"]}
        name = REQUEST_KEY_RE.match(key).group("name")
        read = {client: member for client in sorted(pages & having)
                if (member := _available_member(models[client], operation, name)) is not None}
        if not read or len({member for member, _ in read.values()}) != 1 \
                or len({models[client]["shapes"][shape]["type"] for client, (_, shape) in read.items()}) != 1 \
                or len({models[client]["metadata"]["protocol"] for client in read}) != 1:
            continue
        others = having - set(read)
        if {api[client] for client in others} & {api[client] for client in read}:
            # A request of a client not reading it would be read as one of a client reading it.
            continue
        first = min(read)
        found[(operation, key)] = {"clients": sorted(read), "member": read[first][0], "shape": read[first][1],
                                   "model": first, "apis": sorted(api[client] for client in read) if others else []}
    return found


def _authorizing_action(namespace: str, operation: str, model: dict) -> str | None:
    """The action AWS authorizes the operation of `model` as, by its name after the namespace: the one the authorized
    actions table gives it, the one its HTTP method names where the table authorizes it by its method, or its own."""
    authorized = authorized_as().get(namespace, {}).get(operation)
    if isinstance(authorized, str):
        return authorized.split(":", 1)[1]
    if operation in authorized_by_method().get(namespace, ()):
        return model["operations"][operation]["http"]["method"]
    return operation


def available_entries(namespace: str, reference: dict, data: Path, types: dict[str, list[str]]) \
        -> dict[str, list[str]]:
    """Each operation's entry, under its own name, taking a key `available_keys` reads in its request, with those keys:
    where the reference lists the key on the action AWS authorizes the operation as in each client reading it
    (`_authorizing_action`), or on a resource type that action acts on, and, for a key the reference types as a
    boolean, the member is one."""
    resource_keys = _resource_keys([reference])
    by_name = {action["Name"]: action for action in reference["Actions"]}
    found: dict[str, set[str]] = {}
    for (operation, key), read in available_keys(data, namespace).items():
        actions = [by_name.get(_authorizing_action(namespace, operation, _model(data, client)))
                   for client in read["clients"]]
        if any(action is None or key not in _condition_keys(namespace, action, resource_keys) for action in actions):
            continue
        typed = set(types.get(key.lower(), ()))
        if typed and typed <= BOOLEAN_KEY_TYPES \
                and _model(data, read["model"])["shapes"][read["shape"]].get("type") != "boolean":
            continue
        found.setdefault(f"{namespace}:{operation}", set()).add(key)
    return {entry: sorted(keys) for entry, keys in sorted(found.items())}


def unread_operations(actions: dict[str, list[str]]) -> list[str]:
    """Each operation a vendored page names for a key that neither an action of its own name taking the key, its own
    entry (`operation_entries`), nor each part of it the request resources table checks (`parts`) reads, as
    `<key> on <namespace>:<Operation>`: a name the page misspells, or one AWS renamed, would otherwise leave the key
    unread on it without a word. The KMS guide's EncryptionAlgorithm and ReEncryptOnSameKey on ReEncrypt are read on
    its kms:ReEncryptFrom and kms:ReEncryptTo."""
    unread = []
    for namespace, service in SERVICES.items():
        for key, operations in [*service["operations"].items(), *service["same"].items(),
                                *((key, given["operations"]) for key, given in service["since"].items())]:
            for operation in operations:
                entry = f"{namespace}:{operation}"
                each = [part for part, of in parts().items() if entry in of]
                if key not in actions.get(entry, ()) and not (each and all(key in actions.get(part, ())
                                                                           for part in each)):
                    unread.append(f"{key} on {entry}")
    return sorted(unread)


def omitted_places(namespace: str, model: dict, actions: dict[str, list[str]],
                   client: str | None = None,
                   held: dict[str, frozenset[str]] | None = None) -> dict[str, dict[str, list[str]]]:
    """For each action of the namespace, or operation under its own name, whose key a vendored page gives as a format
    with a version (`omitted`), each member of its request whose place, and the separator before it, the page's
    versions leave out of the format, as the request carries it, with those versions; only the keys a page read in
    `client`'s model gives, where it is named."""
    service = SERVICES[namespace]
    found: dict[str, dict[str, list[str]]] = {}
    for action, key, _, _ in _located(namespace, model, actions, client, held):
        if key not in service["omitted"]:
            continue
        shape = model["operations"][part_operation(action, model) or action.split(":", 1)[1]]["input"]["shape"]
        for member, values in service["omitted"].get(key, {}).items():
            paths = member_paths(model, shape, {member})
            if len(paths) != 1:
                raise ValueError(f"{action} takes {key} without {member}, which its request has {len(paths)} of")
            carried, _ = carried_member(model, shape, paths[0], model["metadata"]["protocol"] == "rest-xml")
            found.setdefault(action, {})[carried] = values
    return found


# A variable of an ARN format, as the Service Reference spells one (`${ClusterName}`).
ARN_VARIABLE_RE = re.compile(r"\$\{(\w+)}")
# The variables of an ARN format that place it rather than name its resource.
PLACING_VARIABLES = ("Partition", "Region", "Account")
# What a resource of the request resources table gives besides what names it: the action of an operation's part it is
# checked for, whether the request makes it, the APIs reading it, and when it is checked at all.
JOINED_RESOURCE_KEYS = {"type", "fill", "arnOf", "defaults", "action", "made", "apis", "when", "unless"}
# The parts of a resource its service finds by one member, as `source_members` writes it: that member, and when read.
FOUND_SOURCE_KEYS = {"type", "fill", "find", "when", "unless"}


def _own_variables(arn_format: str) -> list[str]:
    """The variables of an ARN format naming its resource, in order (`ClusterName`, `ServiceName` of a service)."""
    return [variable for variable in ARN_VARIABLE_RE.findall(arn_format) if variable not in PLACING_VARIABLES]


def _ending_in(formats: dict[str, str], variable: str) -> str | None:
    """The one type of `formats` whose ARN's last own variable is `variable`; None for none or several."""
    types = [name for name, arn_format in formats.items()
             if (own := _own_variables(arn_format)) and own[-1] == variable]
    return types[0] if len(types) == 1 else None


def arn_key_resources(members: dict[str, dict[str, list[str]]], key_types: dict[str, list[str]]) -> dict:
    """The resource each key an action reads from one member of its request is the ARN of, where the Service Reference
    gives the key an ARN (`keyTypes` ARN or ArrayOfARN), as the request resources table spells a resource: `type`,
    `fill`, and the `arnOf` and `defaults` of the members filling its other variables (`arnKeyResources`). A member
    naming that resource by its name or id gives the key the ARN of the resource it names, as the request is checked
    on it; one giving an ARN gives it as it is.

    The type is the one of the action's namespace whose ARN ends in the variable the member fills in the action's own
    resources, its other variables filled by the members filling them there: `ecs:service`, UpdateService's `service`,
    a service of the cluster `cluster` names. What a resource says of when it is checked (`when`, `unless`) or which
    part of an operation it is checked for, beside the key's action, is not what its member names. An action whose
    own resources give none takes the variable every resource of its namespace filling one from a member of that name
    fills, for a type of that one variable (`ecs:cluster`, RunTask's `cluster`, which its resources fill nothing
    from), unless a vendored page gives the key its resource type (`resources`), whose one variable the member then
    fills (`emr-containers:JobTemplateArn`, StartJobRun's `jobTemplateId`), or, for a type of several variables, the
    one the action's own resources do not fill, the others filled as they fill them (`_paged_beside`:
    `elasticbeanstalk:FromApplicationVersion`, UpdateEnvironment's `VersionLabel` in its `ApplicationName`). A page
    giving the key a resource type of
    another service (`namespace`) gives the key that type, which that service finds by what the member gives, with
    nothing filled (`ecs:namespace`, CreateService's `serviceConnectConfiguration.namespace`, a Cloud Map namespace's
    name or ARN). A page giving the type of a key whose member is a format of members gives it the format's first
    place, the member the page names, which holds the resource's ID or ARN (`bedrock:GuardrailIdentifier`, Converse's
    `{guardrailConfig.guardrailIdentifier}:{guardrailConfig.guardrailVersion}`, a guardrail's ID or ARN and its
    version). A member the action's resources name two
    resources by, or name one by in a way this reading does not read, or another than a page gives, and a page's type
    whose ARN the request resources table gives otherwise or with more than one variable, fail the run rather than
    leaving its key no resource."""
    table = _request_resources()
    formats, operations = table["arnFormats"], table["operations"]
    arn_keys = {key for key, types in key_types.items() if {"ARN", "ArrayOfARN"} & set(types)}
    filled: dict[str, dict[str, set[str]]] = {}
    for operation, entry in operations.items():
        for resource in entry.get("resources", []):
            for variable, member in (resource.get("fill") or {}).items():
                filled.setdefault(operation.split(":", 1)[0], {}).setdefault(member, set()).add(variable)
    found: dict[str, dict[str, dict]] = {}
    for action, keys in members.items():
        namespace = action.split(":", 1)[0]
        for key, paths in keys.items():
            if key not in arn_keys or len(paths) != 1:
                continue
            page = SERVICES.get(namespace, NO_SERVICE)["resources"].get(key)
            if page is not None and page.get("namespace", namespace) != namespace:
                found.setdefault(action, {})[key] = _found_resource(
                    action, key, paths[0], formats.get(page["namespace"], {}),
                    operations.get(action, {}).get("resources", []), page)
                continue
            if page is not None and MEMBER_PLACE_RE.search(paths[0]):
                found.setdefault(action, {})[key] = _placed_resource(
                    action, key, paths[0], formats.get(namespace, {}),
                    operations.get(action, {}).get("resources", []), page)
                continue
            resource = _key_resource(action, key, paths[0], formats.get(namespace, {}),
                                     operations.get(action, {}).get("resources", []), filled.get(namespace, {}), page)
            if resource is not None:
                found.setdefault(action, {})[key] = resource
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def parameter_operations() -> dict[str, str]:
    """The `parameterOperations` section: for each namespace with an operation botocore does not model
    (`PARAMETER_SOURCES`), that operation, as `<namespace>:<Operation>`, named as `parameter_model` names it from the
    vendored source: EC2 Instance Connect's OpenTunnel, the operation the AWS CLI presigns its WebSocket URL for
    (`openTunnel`). A source giving other than one operation fails the generation."""
    found = {}
    for namespace, granted in sorted(PARAMETER_SOURCES.items()):
        operations = list(parameter_model(json.loads(granted["source"].read_text(encoding="utf-8")))["operations"])
        if len(operations) != 1:
            raise ValueError(f"{granted['source'].name} gives {namespace} the operations {operations}, not one")
        found[namespace] = f"{namespace}:{operations[0]}"
    return found


def source_members(actions: dict[str, list[str]], members: dict[str, dict[str, list[str]]]) -> dict:
    """The resources whose record gives each key an action takes where its request carries none of the key's members,
    by action and key, where a vendored page says what a request leaving the key's member out takes from what it names
    (`sources`: RDS's restores and read replicas, as botocore documents "Default: Inherits the value from the source DB
    instance."): the member of that record the key holds, the value it holds where the record holds none of it
    (`unset`), and each resource the page's members name, as the request resources table spells one (`sources`). A
    member filling a variable is read as the key resource of an ARN would be (`_key_resource`): the action's own
    resource filled from it, else the type whose ARN ends in the variable every resource of the namespace fills from a
    member of that name (CreateDBInstanceReadReplica's `SourceDBInstanceIdentifier`, a `db`, as a
    RestoreDBInstanceToPointInTime's names it); one giving an ARN as the action's own resource giving it is
    (`SourceDBInstanceAutomatedBackupsArn`), beside the resource it fills a variable of where it gives both
    (RestoreDBClusterFromSnapshot's `SnapshotIdentifier`, a DB cluster snapshot's name or ARN, or a DB snapshot's
    ARN); one its service finds a resource by, the resource as the action's own
    finds it (`SourceDbiResourceId`, a DB instance's resource ID, which no ARN holds, read only where the request leaves
    `SourceDBInstanceIdentifier` out). A member no resource of the table names gives none here. A source standing in
    for no member of the request (`given` None, RestoreDBClusterFromSnapshot's storage, which its request carries no
    member of) gives the key always; a key the action takes no member of fails the run otherwise, and so does one it
    takes a member of given as none (`sourceMembers`)."""
    table = _request_resources()
    formats, operations = table["arnFormats"], table["operations"]
    filled: dict[str, dict[str, set[str]]] = {}
    for operation, entry in operations.items():
        for resource in entry.get("resources", []):
            for variable, member in (resource.get("fill") or {}).items():
                filled.setdefault(operation.split(":", 1)[0], {}).setdefault(member, set()).add(variable)
    found: dict[str, dict[str, dict]] = {}
    for namespace, service in sorted(SERVICES.items()):
        for key, sources in sorted(service["sources"].items()):
            for source in sources:
                action = f"{namespace}:{source['operation']}"
                alone = "given" in source and source["given"] is None
                if key not in actions.get(action, ()) or (key in members.get(action, {})) == alone:
                    raise ValueError(f"a vendored page says what {action} takes for {key} from what it names, and the "
                                     f"action takes {'a' if alone else 'no'} member of the key")
                rows = [row for row in operations.get(action, {}).get("resources", [])
                        if row.get("action", action) == action]
                named = []
                for given in source["from"]:
                    resource = _key_resource(action, key, given["member"], formats.get(namespace, {}), rows,
                                             filled.get(namespace, {}))
                    arns = [row for row in rows if row.get("arn") == given["member"]]
                    unread = sorted({part for row in arns for part in row} - {"action", "apis", "arn", "types"})
                    if unread:
                        raise ValueError(f"{action} names a source of {key} by the ARN {given['member']} gives in a "
                                         f"resource giving {unread}, which no source reads")
                    finding = [row for row in rows if row.get("find") == [given["member"]] and "type" in row
                               and not row.get("fill")]
                    unread = sorted({part for row in finding for part in row} - FOUND_SOURCE_KEYS - {"action", "apis"})
                    if resource is None and not arns and unread:
                        raise ValueError(f"{action} names a source of {key} found by {given['member']} in a "
                                         f"resource giving {unread}, which no source reads")
                    given_arns = [{"types": row["types"], "arn": row["arn"]} for row in arns]
                    named += ([resource] if resource is not None else []) + given_arns if resource is not None or arns \
                        else [{part: row[part] for part in sorted(FOUND_SOURCE_KEYS) if part in row} for row in finding]
                if named:
                    found.setdefault(action, {})[key] = {"member": source["recorded"],
                                                         **({"unset": source["unset"]} if "unset" in source else {}),
                                                         "sources": named}
    return found


def forwarded_actions(actions: dict[str, list[str]], data: Path | None = None) -> dict[str, dict]:
    """The action a call forwarding an event has the event checked as, by namespace, where a vendored page says
    (`forwardedAs`, `forwardedActions`): `serviceEvents` the action of the events the page names that no subscriber
    transformed, `otherEvents` the action of any other, and `transformedBy` the member of the subscriber's request and
    the values of it that transform an event. An action the namespace's actions taking a key do not give fails the run,
    as does a member no request of the namespace's clients has as an enum of every value (`data`, botocore's).
    EventBridge checks a forwarded AWS service or partner event as `events:PutEvents`, unless a subscriber transformed
    it, one whose `Transformer.Type` is `WITH_METADATA` or `JSONATA`, and any other as `events:PutRawEvents`."""
    found: dict[str, dict] = {}
    for namespace, service in sorted(SERVICES.items()):
        for kind, operation in sorted(service["forwardedAs"].items()):
            if kind == "transformedBy":
                continue
            action = f"{namespace}:{operation}"
            if action not in actions:
                raise ValueError(f"a vendored page says a forwarded event is checked as {action}, which the "
                                 f"namespace's actions do not give")
            found.setdefault(namespace, {})[kind] = action
        if "transformedBy" in service["forwardedAs"]:
            transformed = service["forwardedAs"]["transformedBy"]
            values = sorted(transformed["values"])
            if data is not None and not _enum_member(_models(data, namespace), transformed["member"], values):
                raise ValueError(f"a vendored page says a subscriber's {transformed['member']} of "
                                 f"{', '.join(values)} transforms an event, which no {namespace} request has as an "
                                 f"enum of those values")
            found[namespace]["transformedBy"] = {"member": transformed["member"], "values": values}
    return found


def _enum_member(models: dict[str, dict], member: str, values: list[str]) -> bool:
    """Whether some operation's request in `models` has `member`, a path of member names, as an enum holding each of
    `values`."""
    for model in models.values():
        for operation in model["operations"].values():
            if "input" not in operation:
                continue
            try:
                shape = model["shapes"][_path_shape(model, operation["input"]["shape"], member)]
            except (KeyError, TypeError):
                continue
            if set(values) <= set(shape.get("enum", ())):
                return True
    return False


def forwarded_keys(actions: dict[str, list[str]], members: dict[str, dict[str, list[str]]]) -> dict:
    """What each key a vendored page gives a call forwarding an event takes on each action taking it (`forwardedOn`,
    `forwardedKeys`): the value the page names (`value`), or what another action's key holds of the event's form for
    that action (`action` and `key`), which the table reads from that action's request; one the table does not read
    fails the run. EventBridge's forwarded PutRawEvents takes `events:eventBusInvocation` as `true`, and
    `events:SystemMetadata/AwsSource` as the `events:source` of the event's PutEvents form."""
    found: dict[str, dict[str, dict[str, str]]] = {}
    for action, keys in sorted(actions.items()):
        namespace, operation = action.split(":", 1)
        for key in keys:
            given = SERVICES.get(namespace, NO_SERVICE)["forwardedOn"].get(key, {}).get(operation)
            if given is None:
                continue
            if "value" in given:
                found.setdefault(action, {})[key] = {"value": given["value"]}
                continue
            source = f"{namespace}:{given['operation']}"
            if given["key"] not in members.get(source, {}):
                raise ValueError(f"{action} takes {key} from the {given['key']} of a forwarded event's {source} form, "
                                 f"which the table does not read")
            found.setdefault(action, {})[key] = {"action": source, "key": given["key"]}
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def arn_names(members: dict[str, dict[str, list[str]]]) -> dict[str, dict[str, dict[str, str]]]:
    """The resource type each member a key is read from gives the ARN of, where the key holds its name (`arnNames`):
    the members a vendored page gives a key on an operation, of which the request may carry any (`members`), name it by
    their name, and one the request has only with `Arn` (`_located_member`) holds the ARN of the resource the page's
    words name, whose name the key takes, its ARN's last variable. The type is the one of the action's namespace whose
    ARN ends in the variable named as the page's words are, the fewest of the last ones taken with `Name`:
    EventBridge's `PartnerEventSource`, "the partner event source name", is `${EventSourceName}`, the name of the
    `event-source` CreateEventSource's `PartnerEventSourceArn` names. One naming no type fails the run."""
    formats = json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))["arnFormats"]
    found: dict[str, dict[str, dict[str, str]]] = {}
    for action, keys in sorted(members.items()):
        namespace, operation = action.split(":", 1)
        service = SERVICES.get(namespace, NO_SERVICE)
        for key, paths in sorted(keys.items()):
            given = service["request"].get(key, {})
            names = given.get(operation, given.get(None))
            if not isinstance(names, OneOf):
                continue
            for path in paths:
                last = path.rsplit(".", 1)[-1].lower()
                named = [name for name in names if f"{name}Arn".lower() == last]
                if not named:
                    continue
                words = re.findall(r"[A-Z][a-z0-9]*", named[0])
                types = [found_type for at in range(len(words), 0, -1)
                         if (found_type := _ending_in(formats.get(namespace, {}), "".join(words[at - 1:]) + "Name"))]
                if not types:
                    raise ValueError(f"{action} reads {key} from {path}, the ARN of no {namespace} resource the words "
                                     f"{named[0]} name")
                found.setdefault(action, {}).setdefault(key, {})[path] = types[0]
    return found


def _placed_resource(action: str, key: str, member: str, formats: dict[str, str], resources: list[dict],
                     page: dict) -> dict:
    """The resource `key`'s `member`, a format of members, names for `action` in its first place, as a vendored page
    gives it (`page`, the type and its ARN): the type, whose ARN, rendered from the ID the place holds, the resolver
    puts in that place, a place holding an ARN keeping it (`arn_key_resources`). The page's member is the format's
    first place, as `_vendored_entries` writes it ahead of the version. A type whose ARN the request resources table
    gives otherwise or with more than one variable, and a place the action's own resources fill a variable from, fail
    the run."""
    place = MEMBER_PLACE_RE.search(member).group("member")
    if formats.get(page["type"]) != page["arn"] or len(_own_variables(page["arn"])) != 1:
        raise ValueError(f"a vendored page gives {key} the ARN of {page['type']}, {page['arn']}, which the request "
                         f"resources table gives as {formats.get(page['type'])}, not that ARN of one variable")
    if any(place in (resource.get("fill") or {}).values() for resource in resources
           if resource.get("action", action) == action):
        raise ValueError(f"{action} names {key}'s resource from {place} in its own resources, and a vendored page as "
                         f"{page['type']}")
    return {"type": page["type"], "place": place}


def _found_resource(action: str, key: str, member: str, formats: dict[str, str], resources: list[dict],
                    page: dict) -> dict:
    """The resource of another service `key`'s `member` names for `action`, as a vendored page gives it (`page`, the
    service's `namespace`, the type and its ARN): that service's type, whose ARN the service finds by what the member
    gives (`arn_key_resources`). The member gives no variable of the ARN, so nothing is filled from it. A type whose ARN
    the request resources table gives otherwise, and a member the action's own resources fill a variable from, fail
    the run."""
    if formats.get(page["type"]) != page["arn"]:
        raise ValueError(f"a vendored page gives {key} the ARN of {page['namespace']}'s {page['type']}, {page['arn']}, "
                         f"which the request resources table gives as {formats.get(page['type'])}")
    if any(member in (resource.get("fill") or {}).values() for resource in resources
           if resource.get("action", action) == action):
        raise ValueError(f"{action} names {key}'s resource from {member} in its own resources, and a vendored page as "
                         f"{page['namespace']}'s {page['type']}")
    return {"namespace": page["namespace"], "type": page["type"]}


def _key_resource(action: str, key: str, member: str, formats: dict[str, str], resources: list[dict],
                  filled: dict[str, set[str]], page: dict | None = None) -> dict | None:
    """The resource `key`'s `member` names for `action` (`arn_key_resources`); None for none. An action whose own
    resources fill a variable from `member` takes the one they give, and none from the namespace's other resources
    and no other than a vendored page gives (`page`, its type and ARN)."""
    paged = None
    if page is not None:
        own = _own_variables(formats.get(page["type"], ""))
        if formats.get(page["type"]) != page["arn"] or not own:
            raise ValueError(f"a vendored page gives {key} the ARN of {page['type']}, {page['arn']}, which the request "
                             f"resources table gives as {formats.get(page['type'])}, not that ARN")
        paged = {"type": page["type"], "fill": {own[0]: member}} if len(own) == 1 \
            else _paged_beside(action, key, member, page["type"], own, resources)
    joined, referenced = set(), []
    for resource in resources:
        fill = resource.get("fill") or {}
        variables = [variable for variable, filling in fill.items() if filling == member]
        if not variables or resource.get("action", action) != action:
            continue
        unread = sorted(set(resource) - JOINED_RESOURCE_KEYS)
        if unread or "type" not in resource or len(variables) != 1:
            raise ValueError(f"{action} names {key}'s resource from {member} in a resource giving "
                             f"{unread or variables}, which no key's resource reads")
        referenced.append(resource["type"])
        named = _ending_in(formats, variables[0])
        own = _own_variables(formats[named]) if named is not None else []
        if not own or not set(own) <= set(fill):
            continue
        resource_of = {"type": named, "fill": {variable: fill[variable] for variable in own}}
        others = set(resource_of["fill"].values()) - {member}
        for part in ("arnOf", "defaults"):
            kept = {filling: type_ for filling, type_ in (resource.get(part) or {}).items() if filling in others}
            if kept:
                resource_of[part] = dict(sorted(kept.items()))
        joined.add(json.dumps(resource_of, sort_keys=True))
    if len(joined) > 1:
        raise ValueError(f"{action} names {key}'s resource from {member} as each of {sorted(joined)}, not as one")
    if joined:
        resource_of = json.loads(joined.pop())
        resource_of = {part: resource_of[part] for part in ("type", "fill", "arnOf", "defaults") if part in resource_of}
        if paged is not None and resource_of != paged:
            raise ValueError(f"{action} names {key}'s resource from {member} as {resource_of}, and a vendored page as "
                             f"{paged}")
        return resource_of
    if referenced:
        raise ValueError(f"{action} names {key}'s resource from {member} only in {sorted(referenced)}, none of whose "
                         f"ARN ends in what it fills with every variable of that ARN filled")
    if paged is not None:
        return paged
    variables = filled.get(member, set())
    if len(variables) != 1:
        return None
    variable = next(iter(variables))
    named = _ending_in(formats, variable)
    return {"type": named, "fill": {variable: member}} \
        if named is not None and _own_variables(formats[named]) == [variable] else None


def _paged_beside(action: str, key: str, member: str, type_: str, own: list[str], resources: list[dict]) -> dict:
    """The resource of a vendored page's type of several variables (`_key_resource`) `key`'s `member` names for
    `action`: the variables the action's own resources fill, each from one member, filled from those members, with their
    `arnOf` and `defaults`, and the one other variable from `member` (`elasticbeanstalk:FromApplicationVersion`,
    UpdateEnvironment's `VersionLabel`, a version of the application its `ApplicationName` names, which the condition
    resolver fills from the environment the request is checked on where the request leaves it out). A type of more than
    one variable the action's resources do not fill, a variable they fill from two members or from `member`, fail the
    run."""
    fill: dict[str, str] = {}
    kept: dict[str, dict[str, str]] = {}
    for variable in own:
        fillings = {resource["fill"][variable] for resource in resources
                    if resource.get("action", action) == action and variable in (resource.get("fill") or {})}
        if len(fillings) > 1 or member in fillings:
            raise ValueError(f"{action}'s resources fill {variable} of {type_}, whose ARN a vendored page gives {key}, "
                             f"from {sorted(fillings)}, not from one member other than {member}")
        if fillings:
            fill[variable] = fillings.pop()
            for resource in resources:
                for part in ("arnOf", "defaults"):
                    if fill[variable] in (resource.get(part) or {}):
                        kept.setdefault(part, {})[fill[variable]] = resource[part][fill[variable]]
    rest = [variable for variable in own if variable not in fill]
    if len(rest) != 1:
        raise ValueError(f"{action}'s resources leave {rest} of {type_}, whose ARN a vendored page gives {key}, "
                         f"unfilled, not the one variable {member} fills")
    fill[rest[0]] = member
    return {"type": type_, "fill": {variable: fill[variable] for variable in own},
            **{part: dict(sorted(given.items())) for part, given in sorted(kept.items())}}


def _fits(arn_format: str, arn: str) -> bool:
    """Whether `arn` is of the ARN format, each variable one ARN part or path segment."""
    pattern = "".join("[^:/]+" if part.startswith("${") else re.escape(part)
                      for part in re.split(r"(\$\{[^}]+\})", arn_format))
    return re.fullmatch(pattern, arn) is not None


def qualifier_members(action: str, given: dict, model: dict) -> dict:
    """What the request of `action` gives a key a vendored page gives as the qualifier of a resource's ARN (`given`, a
    `qualifiers` reading): the type whose ARN format the page's example fits without the qualifier it names, of those
    the request resources table checks without one (`unqualified`), the example fitting one of its narrower formats;
    each member the table reads an ARN of that type from, as the request carries it, whose qualifier the key holds; and,
    for an operation the page's evidence says writes a name of the qualified resource that is a create of one of the
    narrower types (CreateStateMachineAlias, an alias), the member naming what it makes, as the request resources
    generator fills that type's last variable (`_filling`: `name`), the key holding its value as it is. The evidence's
    member holding the versions must be among the ARNs read. A page whose example fits no such type, or several, or an
    operation the table reads no ARN of the type for, fails the generation."""
    table = _request_resources()
    namespace, operation = action.split(":", 1)
    formats = table["arnFormats"].get(namespace, {})
    unqualified = given["example"][:-len(":" + given["qualifier"])]
    kinds = [kind for kind in table.get("unqualified", {}).get(namespace, [])
             if _fits(formats[kind], unqualified)
             and any(_fits(formats[narrower], given["example"])
                     for narrower in table.get("narrowerFormats", {}).get(namespace, {}).get(kind, []))]
    if len(kinds) != 1:
        raise ValueError(f"the example {given['example']} qualifies {len(kinds)} types of {namespace} the request "
                         f"resources table checks without a qualifier, not one")
    kind = kinds[0]
    shape = model["operations"][operation]["input"]["shape"]
    arns = sorted({named_carried(model, shape, row["arn"].replace("[]", ".*"))[0]
                   for row in table["operations"].get(action, {}).get("resources", [])
                   if "arn" in row and kind in (row.get("types") or [row.get("type")])})
    if not arns:
        raise ValueError(f"{action} takes a qualifier of a {kind}, but the request resources table reads no ARN of one")
    names = []
    if operation in given["written"]:
        if not any(arn.split(".", 1)[0] == given["versionsIn"] for arn in arns):
            raise ValueError(f"{action} writes versions in its {given['versionsIn']}, which names no {kind} ARN")
        made = [narrower for narrower in table["narrowerFormats"][namespace][kind]
                if stem(narrower) in {stem(subject) for subject in made_by(action)}]
        if made:
            members = model["shapes"][shape]["members"]
            listed = {member: member + ("[]" if model["shapes"][spec["shape"]]["type"] == "list" else "")
                      for member, spec in members.items()}
            variables = re.findall(r"\$\{([^}]+)\}", formats[made[0]])
            filled = _filling(variables[-1], stem(made[0]), len(variables), listed, set(listed))
            if filled is None:
                raise ValueError(f"{action} writes a {made[0]}, but its request names none")
            names.append(named_carried(model, shape, filled)[0])
    return {"type": kind, "arns": arns, "names": names}


def member_headers(actions: dict[str, list[str]], data: Path,
                   clients: dict[str, str] | None = None) -> dict[str, dict[str, dict]]:
    """For each action a vendored source gives the header lines of a raw message holding a key's value where its
    members hold none (`headers`), and taking the key: the member carrying the message, as its request carries it, the
    lines, and whether the line's first instance is read, a mailbox, or every one, each an address list. `clients`,
    where given, gains the client each action's message is carried by the request of."""
    found: dict[str, dict[str, dict]] = {}
    for namespace, service in sorted(SERVICES.items()):
        for client, own in sorted(service["byClient"].items()):
            model = _model(data, client)
            protocol = model["metadata"]["protocol"]
            for key, operation, read in sorted(((key, operation, read) for key, by_operation in own["headers"].items()
                                                for operation, read in by_operation.items()),
                                               key=lambda each: each[:2]):
                action = f"{namespace}:{operation}"
                if key not in actions.get(action, ()):
                    continue
                if key in found.get(action, {}):
                    raise ValueError(f"{action} reads {key} from the raw messages of two clients' requests")
                if operation not in model["operations"] or "input" not in model["operations"][operation]:
                    raise ValueError(f"{action} reads {key} from a raw message, but botocore has no request for it")
                shape = model["operations"][operation]["input"]["shape"]
                carried, held = flat_carried(model, shape, read["in"], protocol) if protocol in FLAT_PROTOCOLS \
                    else carried_member(model, shape, read["in"], protocol == "rest-xml")
                if model["shapes"][held].get("type") not in ("blob", "string") or "*" in carried:
                    # A message is one value: a blob or a string, outside any list.
                    raise ValueError(f"{action} reads {key} from a raw message in {read['in']}, which holds none")
                found.setdefault(action, {})[key] = {"in": carried, "names": list(read["names"]),
                                                     "instances": read["instances"]}
                if clients is not None:
                    clients[action] = client
    return found


def _read_in(protocols: dict[str, str | None], read_apis: dict[str, dict[str, set[str]]], action: str, model: dict,
             paths: list[str]) -> None:
    """Records `action` read at `paths` in `model`'s request: in its protocol, the first an action is read in being the
    one `protocols` gives, and each path for the API it is read for, its protocol and API version. An operation a
    vendored source gives the parameters of is read in no protocol botocore names."""
    protocol = model["metadata"].get("protocol")
    protocols.setdefault(action, protocol)
    if protocol:
        for path in paths:
            read_apis.setdefault(action, {}).setdefault(path, set()).add(
                f"{protocol}/{model['metadata']['apiVersion']}")


def _apis_of_protocols(protocols: dict[str, str | None], read_apis: dict[str, dict[str, set[str]]],
                       members: dict[str, dict[str, list[str]]], member_apis: dict[str, dict[str, list[str]]],
                       headers: dict[str, dict[str, dict]]) -> None:
    """For an action read in two protocols (SES's SendEmail, v1's Query form and v2's JSON body), the APIs each member
    is read for (`memberApis`), so a request is read in its own API's protocol and gives a member only where its API
    carries it: no Query parameter added to a v1 request gives a key v2's body carries. A member of such an action read
    for no API fails."""
    for action, read in read_apis.items():
        if len({api.split("/", 1)[0] for apis in read.values() for api in apis}) < 2:
            continue
        for path in {path for paths in members.get(action, {}).values() for path in paths} \
                | {each["in"] for each in headers.get(action, {}).values()}:
            if path not in read:
                raise ValueError(f"{action} is read in {' and '.join(sorted(set(protocols.values())))}, and its "
                                 f"{path} for no API")
            member_apis.setdefault(action, {}).setdefault(path, sorted(read[path]))


def forwarded_values(actions: dict[str, list[str]]) -> dict[str, dict[str, str]]:
    """The value each key a vendored page says "only applies for Forward access sessions" holds on each action the
    page names it on, by action: the one a call a service makes for a principal carries, where the principal's own
    carries none. A page naming an operation whose action the Service Reference lists the key on none of is refused, as
    is a key the page gives no value that the forwarded requests of the authorized actions table do not give the
    service's endpoint as (`viaService`)."""
    found: dict[str, dict[str, str]] = {}
    via = {use["viaService"] for operations in json.loads(AUTHORIZED_ACTIONS.read_text(encoding="utf-8"))
           .get("forwarded", {}).values() for uses in operations.values() for use in uses if "viaService" in use}
    for namespace, service in sorted(SERVICES.items()):
        for key, given in sorted(service["forwarded"].items()):
            unread = sorted(operation for operation in given["operations"]
                            if key not in actions.get(f"{namespace}:{operation}", ()))
            if unread:
                raise ValueError(f"a vendored page gives {key} a value on a call a service makes for {unread}, whose "
                                 f"actions the Service Reference lists the key on none of")
            for operation in sorted(given["operations"]):
                found.setdefault(f"{namespace}:{operation}", {})[key] = given["value"]
        unvalued = sorted(service["forwardedOnly"] - via)
        if unvalued:
            raise ValueError(f"a vendored page gives {unvalued} only on a call a service makes for a principal, with "
                             f"no value, and the authorized actions table gives no forwarded request the service's "
                             f"endpoint as them")
    return {action: dict(sorted(keys.items())) for action, keys in sorted(found.items())}


def _members(actions: dict[str, list[str]], botocore_data: Path | None,
             key_types: dict[str, list[str]] | None = None) -> tuple[dict, str]:
    """The `members`, `memberShapes`, `memberTypes`, `omittedPlaces`, `memberApis`, `protocols`, `callerAccountKeys`,
    `equatedKeys`, `memberDefaults`, `memberValues`, `apiValues`, `forwardedValues`, `propertyNames`, `memberNames`,
    `namePrefixes`, `qualifiers`, `sameResourceKeys`, `storedMembers`, `elapsedKeys` and `uploadKeys` sections botocore
    and the vendored pages give, and botocore's provenance. `equatedKeys` gives the global key each key an action takes
    holds the value of (`equated_keys`). `memberApis` gives the APIs a member is read for where another API serves the
    operation too (`available_keys`) or has a member another has not (`apis_carrying`), each its protocol and API
    version. `protocols` gives the protocol each action's request is read in: the one of the client whose model gives
    its members. `memberDefaults` gives the value an action's key takes where its request has none for it,
    `memberValues` the value it takes where its member holds the one given, as the reader reads the member
    (`member_value`), `apiValues` the value it takes on a request of one API, its protocol and API version, whatever its
    members hold, `forwardedValues` the value it takes on a call a service makes for a principal alone
    (`forwarded_values`), `propertyNames` the name of the property each of a key's members is, which the key holds in
    place of the member's value where the request carries it (`property_names`), `memberNames` the names a key takes of
    the members of its structure, `namePrefixes` the start of the name a key takes, `qualifiers` the type each key holds
    the qualifier of an ARN of, with the members of each action giving a name rather than an ARN (`qualifier_members`),
    `sameResourceKeys` the keys each part of an operation takes whether the operation's parts are checked on the same
    resource, `storedMembers` the resource whose stored member each key holds, with that member, `elapsedKeys` the keys
    holding the time since a date of the resource's record (`elapsed_keys`), and `uploadKeys` the keys a part or a
    completion takes from what its upload recorded (`upload_keys`), `arnNames` the resource type of each member giving
    the ARN of what a key holds the name of (`arn_names`), `forwardedKeys` what each key of a call forwarding an
    event takes (`forwarded_keys`), and `forwardedActions` the action such a call has the event checked as
    (`forwarded_actions`)."""
    data, provenance = resolve_botocore_data(botocore_data)
    read_creations(_request_resources()["namespaces"], data)
    members, shapes, types, omitted, protocols, member_apis, read_apis = {}, {}, {}, {}, {}, {}, {}
    properties: dict[str, dict[str, dict[str, str]]] = {}
    # Each member a key is named by, at the path botocore gives it, and the actions one is read in place of another in.
    named_at: dict[str, dict[str, str]] = {}
    alternated: set[str] = set()
    for namespace, service in SERVICES.items():
        # A page's operation its own client's model lacks is read in the namespace's other client that has it
        # (`read_in`).
        loaded = {client: _model(data, client)
                  for client in sorted({client for named in service["clients"].values() for client in named}
                                       | set(named_namespaces().get(namespace, [])))}
        client_operations = {client: frozenset(model["operations"]) for client, model in loaded.items()}
        for client, model in loaded.items():
            read = request_members(namespace, model, actions, client, client_operations)
            for action, keys in read.items():
                # A key two clients' requests carry is read from the members of each (`memberApis`).
                for key, paths in keys.items():
                    held = members.setdefault(action, {}).setdefault(key, [])
                    held.extend(path for path in paths if path not in held)
            omitted.update(omitted_places(namespace, model, actions, client, client_operations))
            for action, paths in member_shapes(namespace, model, actions, client,
                                                client_operations).items():
                shapes.setdefault(action, {}).update(paths)
                types.setdefault(action, {}).update({path: model["shapes"][shape]["type"]
                                                     for path, shape in paths.items()})
            for action, keys in read.items():
                _read_in(protocols, read_apis, action, model, [path for paths in keys.values() for path in paths])
    for action, keys in actions.items():
        namespace, operation = action.split(":", 1)
        service = SERVICES.get(namespace, NO_SERVICE)
        for key in keys:
            if page_reads(namespace, key, operation):
                continue
            available = available_keys(data, namespace).get((operation, key)) \
                if namespace in available_sources() else None
            if available is not None:
                model = _model(data, available["model"])
                members.setdefault(action, {})[key] = [available["member"]]
                shapes.setdefault(action, {})[available["member"]] = available["shape"]
                types.setdefault(action, {})[available["member"]] = model["shapes"][available["shape"]]["type"]
                if available["apis"]:
                    member_apis.setdefault(action, {})[available["member"]] = available["apis"]
                _read_in(protocols, read_apis, action, model, [available["member"]])
                continue
            models = _models(data, namespace)
            attribute = next(((client, read) for client, model in sorted(models.items())
                              if (read := attribute_member(model, operation, key)) is not None), None)
            # The attribute key holds, where a policy AWS gives names the properties so, the name of each property the
            # request sets, as well as the Attribute property's value where the request has one.
            named = next(((client, read) for client, model in sorted(models.items())
                          if (read := property_names(action, keys, model))), None) \
                if key == attribute_source()["key"] else None
            if attribute is not None or named is not None:
                model = models[(attribute or named)[0]]
                read = ([attribute[1]] if attribute is not None else []) \
                    + ([(path, shape) for path, (_, shape) in named[1].items()] if named is not None else [])
                members.setdefault(action, {})[key] = [path for path, _ in read]
                for path, shape in read:
                    shapes.setdefault(action, {})[path] = shape
                    types.setdefault(action, {})[path] = model["shapes"][shape]["type"]
                if named is not None:
                    properties.setdefault(action, {})[key] = {path: name for path, (name, _) in named[1].items()}
                _read_in(protocols, read_apis, action, model, [path for path, _ in read])
                continue
            found = named_member(action, key, models, listed((key_types or {}).get(key)))
            if found is None and (key in service["request"] or key in service["stored"]):
                # A key a page gives for other operations, which this request names no member of, is not read here.
                continue
            if found is None:
                raise ValueError(f"{action} takes {key}, but its request names no one member "
                                 f"{key.split(':', 1)[1]}")
            model = models[found[0]]
            operation = part_operation(action, model) or operation
            if operation in model["operations"]:
                carried, shape = named_carried(model, model["operations"][operation]["input"]["shape"], found[1])
            else:
                # An action AWS authorizes the operations of when their request names a version is read from their
                # requests, where each carries the key in one place: `s3:GetObjectVersion`'s `s3:versionid`, the
                # `versionId` of GetObject's and GetObjectAttributes'.
                read = {named_carried(model, model["operations"][each]["input"]["shape"], found[1])
                        for each in versioned_operations(action, model)
                        if re.split(r"[.*]", found[1], maxsplit=1)[0]
                        in model["shapes"][model["operations"][each]["input"]["shape"]]["members"]}
                if len(read) != 1:
                    # An action no operation bears the name of is read from the entries of the operations AWS
                    # authorizes as it (`operation_entries`), each request its own.
                    continue
                carried, shape = next(iter(read))
            protocol = model["metadata"]["protocol"]
            members.setdefault(action, {})[key] = [carried]
            if protocol:
                # An operation a vendored source gives the parameters of has no botocore shape.
                shapes.setdefault(action, {})[carried] = shape
                types.setdefault(action, {})[carried] = model["shapes"][shape]["type"]
            _read_in(protocols, read_apis, action, model, [carried])
            named_at.setdefault(action, {})[carried] = found[1]
            for path, client in alternate_members(operation, found[1], models).items():
                model = models[client]
                request = model["operations"][operation]["input"]["shape"]
                alternate, shape = flat_carried(model, request, path, protocol) if protocol in FLAT_PROTOCOLS \
                    else named_carried(model, request, path)
                members[action][key].append(alternate)
                shapes[action][alternate] = shape
                types[action][alternate] = model["shapes"][shape]["type"]
                named_at[action][alternate] = path
                alternated.add(action)
    qualifiers: dict[str, dict] = {}
    for action, keys in actions.items():
        service = SERVICES.get(action.split(":", 1)[0], NO_SERVICE)
        for key in keys:
            given = service["qualifiers"].get(key)
            if given is None:
                continue
            model = _model(data, service["models"][key])
            read = qualifier_members(action, given, model)
            shape = model["operations"][action.split(":", 1)[1]]["input"]["shape"]
            members.setdefault(action, {})[key] = read["arns"] + read["names"]
            for path in read["arns"] + read["names"]:
                shapes.setdefault(action, {})[path] = named_carried(model, shape, path)[1]
                types.setdefault(action, {})[path] = model["shapes"][shapes[action][path]]["type"]
            _read_in(protocols, read_apis, action, model, read["arns"] + read["names"])
            entry = qualifiers.setdefault(key, {"type": read["type"], "names": {}})
            if entry["type"] != read["type"]:
                raise ValueError(f"{key} is the qualifier of a {entry['type']} and of a {read['type']}")
            if read["names"]:
                entry["names"][action] = read["names"]
    for action, keys in actions.items():
        keys_of = SERVICES.get(action.split(":", 1)[0], NO_SERVICE)["keysOf"]
        for key in keys:
            if key in keys_of:
                # The key of each pair is read where its key and value are, its variable's name in place of its value.
                members[action][key] = list(members[action][keys_of[key]])
    carriers: dict[str, str] = {}
    headers = member_headers(actions, data, carriers)
    for action, read in headers.items():
        model = _model(data, carriers[action])
        _read_in(protocols, read_apis, action, model, sorted({each["in"] for each in read.values()}))
    _apis_of_protocols(protocols, read_apis, members, member_apis, headers)
    for action in sorted(alternated):
        namespace, operation = action.split(":", 1)
        limited = apis_carrying(operation, named_at[action], _models(data, namespace))
        if limited:
            member_apis.setdefault(action, {}).update(limited)
    caller = sorted({key for keys in actions.values() for key in keys
                     if key in SERVICES.get(key.split(":", 1)[0], NO_SERVICE)["caller"]})
    defaults, taken = {}, {}
    for action, keys in actions.items():
        namespace, operation = action.split(":", 1)
        service = SERVICES.get(namespace, NO_SERVICE)
        for key in keys:
            valued = service["values"].get(key)
            if key in service["names"]:
                model = _model(data, service["models"][key])
                held = names_member(action, model, service["names"][key])
                members.setdefault(action, {})[key] = [f"{held}.*()" if held else "*()"]
                if valued is not None:
                    # A name the request has takes the page's value in its place.
                    taken.setdefault(action, {})[key] = {valued["given"]: valued["value"]}
            elif valued is not None and key in members.get(action, {}):
                given = member_value(action, key, valued["given"],
                                     {types.get(action, {}).get(path) for path in members[action][key]})
                taken.setdefault(action, {})[key] = {given: valued["value"]}
            if operation in service["operationValues"].get(key, {}):
                # A key the page gives a value on the operation holds it there, read from no member.
                defaults.setdefault(action, {})[key] = service["operationValues"][key][operation]
                continue
            if operation in service["flags"].get(key, ()) and key in members.get(action, {}):
                # A key a page gives as the AWS CLI flag turning something on is off, `false`, on a request leaving the
                # flag out, where botocore models its member as a boolean that is not boxed (`box`), which the service
                # holds a value of when the request gives none: RunTask's `enableExecuteCommand`, and not
                # UpdateService's, which "you can set ... to null" to keep the value the service was created with.
                model = _model(data, service["models"][key])
                if all(model["shapes"][shapes[action][path]]["type"] == "boolean"
                       and not model["shapes"][shapes[action][path]].get("box") for path in members[action][key]):
                    defaults.setdefault(action, {})[key] = "false"
                continue
            given = service["defaults"].get(key)
            if given is None:
                continue
            if operation in given["always"]:
                defaults.setdefault(action, {})[key] = given["alwaysValue"]
            elif given["value"] is not None and key in members.get(action, {}) \
                    and operation in (given["defaultOperations"] or (operation,)):
                # The value the request gives no value for: one whose request carries no member of the key, which the
                # page names, takes none, nor one the page gives the value on other operations than
                # (`defaultOperations`: a CreateDBInstance's `rds:Piops`, and no restore's).
                defaults.setdefault(action, {})[key] = given["value"]
    forwarded = forwarded_values(actions)
    for namespace, service in sorted(SERVICES.items()):
        for key, valued in sorted(service["operationValues"].items()):
            unread = sorted(operation for operation in valued
                            if key not in defaults.get(f"{namespace}:{operation}", {}))
            if unread:
                raise ValueError(f"a vendored page gives {key} a value on {unread}, whose requests no entry of the "
                                 f"table is read for: the Service Reference lists the key on none of their actions")
    api_values: dict[str, dict[str, dict[str, str]]] = {}
    for action, keys in actions.items():
        service = SERVICES.get(action.split(":", 1)[0], NO_SERVICE)
        for key in keys:
            for client, value in sorted(service["apiValues"].get(key, {}).items()):
                # A key a page gives a value on each request of one client's API holds it on a request of that API,
                # its protocol and API version, as `memberApis` names one; the reader takes the value of the API the
                # request is of, so that of an API no request of which is checked as the action is never read.
                metadata = _model(data, client)["metadata"]
                api_values.setdefault(action, {}).setdefault(key, {})[
                    f"{metadata['protocol']}/{metadata['apiVersion']}"] = value
    # An operation a vendored source gives the parameters of is read in no protocol botocore names.
    return {"members": {action: dict(sorted(read.items())) for action, read in sorted(members.items())},
            "memberShapes": {action: dict(sorted(read.items())) for action, read in sorted(shapes.items())},
            "memberTypes": {action: dict(sorted(read.items())) for action, read in sorted(types.items())},
            "omittedPlaces": {action: dict(sorted(read.items())) for action, read in sorted(omitted.items())},
            "memberApis": {action: dict(sorted(read.items())) for action, read in sorted(member_apis.items())},
            "protocols": {action: protocol for action, protocol in sorted(protocols.items()) if protocol},
            "callerAccountKeys": caller,
            "equatedKeys": {key: equals for key, equals in equated_keys().items()
                            if any(key in keys for keys in actions.values())},
            "memberDefaults": {action: dict(sorted(read.items())) for action, read in sorted(defaults.items())},
            "memberValues": {action: dict(sorted(read.items())) for action, read in sorted(taken.items())},
            "apiValues": {action: dict(sorted(read.items())) for action, read in sorted(api_values.items())},
            "forwardedValues": forwarded,
            "propertyNames": {action: dict(sorted(read.items())) for action, read in sorted(properties.items())},
            "memberNames": {key: names for namespace in sorted(SERVICES)
                            for key, names in sorted(SERVICES[namespace]["names"].items())
                            if any(key in keys for keys in actions.values())},
            "namePrefixes": {key: prefix for namespace in sorted(SERVICES)
                             for key, prefix in sorted(SERVICES[namespace]["prefixes"].items())
                             if any(key in keys for keys in actions.values())},
            "qualifiers": {key: {"type": entry["type"], "names": dict(sorted(entry["names"].items()))}
                           for key, entry in sorted(qualifiers.items())},
            "sameResourceKeys": {action: same for action, keys in sorted(actions.items())
                                 if (same := sorted(set(keys) & set(SERVICES.get(action.split(":", 1)[0],
                                                                                 NO_SERVICE)["same"])))},
            "storedMembers": {key: dict(entry) for namespace in sorted(SERVICES)
                              for key, entry in sorted(SERVICES[namespace]["storedMembers"].items())
                              if any(key in keys for keys in actions.values())},
            "elapsedKeys": elapsed_keys(actions, data),
            "uploadKeys": upload_keys(members, actions, data),
            "entryLists": entry_lists(members, data, key_types),
            "addressForms": {key: form for namespace in sorted(SERVICES)
                             for key, form in sorted(SERVICES[namespace]["forms"].items())
                             if any(key in keys for keys in actions.values())},
            "memberHeaders": headers, "keyValues": key_values(actions),
            "operationActions": operation_actions(actions),
            "identityCenterGroups": identity_center_groups(members),
            "arnNames": arn_names(members),
            "forwardedKeys": forwarded_keys(actions, members),
            "forwardedActions": forwarded_actions(actions, data)}, provenance


# A failure an entry's code is documented with that refuses the entry to its caller: PutEvents' "AccessDeniedException
# You do not have sufficient access to perform this action." and "NotAuthorizedForSourceException You do not have
# permissions to publish events with this source onto this event bus." (`PutEventsResultEntry`'s `ErrorCode`).
ENTRY_REFUSED_RE = re.compile(r"\bAccessDenied|\bNotAuthorized|\bnot authorized\b|\bdo not have permissions?\b",
                              re.I)
# A member read from a field of each structure of a top-level list: `Entries.*.Source`.
ENTRY_FIELD_RE = re.compile(r"^(?P<list>[A-Za-z][A-Za-z0-9]*)\.\*\.")


def entry_lists(members: dict[str, dict[str, list[str]]], data: Path,
                key_types: dict[str, list[str]] | None = None) -> dict[str, str]:
    """The list of an action's request whose entries AWS authorizes one by one, so a key read from a field of each
    entry holds that entry's value alone and each entry is checked with its own: the one top-level list of structures
    the action's keys are read from fields of (`Entries.*.Source`), where the operation's response gives each entry's
    failure with a code its documentation names a refusal in (`ENTRY_REFUSED_RE`; PutEvents' `Entries[].ErrorCode`),
    or where a key the reference types as one value (`key_types`, no `ArrayOf` type: `listed` false) is read from a
    field of each entry. The IAM User Guide: "Single-valued condition context keys have at most one value in the
    request context", and "Condition keys with the ArrayOf data type prefix are multivalued condition keys", so such a
    key is checked once for each entry (RegisterTaskDefinition's `ecs:privileged`, from
    `containerDefinitions.*.privileged`). None for an action whose list's fields are one key's several values alone
    (CodeBuild's `secondaryArtifacts.*.location`, a list of values in the reference). Refused where two clients of the
    action give it different lists, or where its single-valued keys are read from the entries of two lists."""
    found: dict[str, str] = {}
    for action, keys in sorted(members.items()):
        namespace, operation = action.split(":", 1)
        lists = {matched.group("list") for paths in keys.values() for path in paths
                 if (matched := ENTRY_FIELD_RE.match(path))}
        if not lists:
            continue
        single = {matched.group("list") for key, paths in keys.items()
                  if (key_types or {}).get(key) and not listed(key_types[key])
                  for path in paths if (matched := ENTRY_FIELD_RE.match(path))}
        if len(single) > 1:
            raise ValueError(f"{action} reads single-valued keys from the entries of {', '.join(sorted(single))}")
        for model in _models(data, namespace).values():
            spec = model["operations"].get(operation, {})
            if "input" not in spec or not single and "output" not in spec:
                continue
            shapes = model["shapes"]
            request = shapes[spec["input"]["shape"]].get("members", {})
            entries = sorted(name for name in lists if name in request and _structures(shapes, request[name]["shape"]))
            if single:
                entries = sorted(single & set(entries))
            elif len(entries) != 1 or not _entries_refused(shapes, spec["output"]["shape"]):
                continue
            if len(entries) != 1:
                continue
            if found.setdefault(action, entries[0]) != entries[0]:
                raise ValueError(f"{action} authorizes the entries of {found[action]} and of {entries[0]} one by one")
    return found


def _structures(shapes: dict, shape: str) -> bool:
    """Whether a shape is a list of structures."""
    return shapes[shape].get("type") == "list" and shapes[shapes[shape]["member"]["shape"]].get("type") == "structure"


def _entries_refused(shapes: dict, output: str) -> bool:
    """Whether a response gives a list of structures each with a code a refusal is documented in (`ENTRY_REFUSED_RE`):
    the member's or its shape's documentation, or one of its shape's values."""
    for ref in shapes[output].get("members", {}).values():
        if not _structures(shapes, ref["shape"]):
            continue
        entry = shapes[shapes[ref["shape"]]["member"]["shape"]]
        for name, member in entry.get("members", {}).items():
            shape = shapes[member["shape"]]
            documented = " ".join([member.get("documentation") or "", shape.get("documentation") or "",
                                   *shape.get("enum", [])])
            if "code" in name.lower() and ENTRY_REFUSED_RE.search(documented):
                return True
    return False


def member_value(action: str, key: str, given: str, member_types: set[str | None]) -> str:
    """The value a vendored page gives a key's member (`given`), as the reader reads the member: a boolean's `True` or
    `False` as `true` or `false`, as JSON spells it; any other member's as the page gives it. A page giving a boolean
    member another value is refused."""
    if member_types != {"boolean"}:
        return given
    if given.lower() not in ("true", "false"):
        raise ValueError(f"{action} reads {key} where its boolean member is {given!r}, which is no boolean")
    return given.lower()


def elapsed_keys(actions: dict[str, list[str]], data: Path) -> dict[str, dict]:
    """Each key a vendored page gives the time since a date of the resource's record (`since`) that an action takes:
    the actions taking it, the unit and rounding the page gives, its formulas as the page gives them, each the member
    of the record it counts from and the keys it is for, and what `elapsed_record` reads in the botocore model of the
    page's SDK client."""
    found = {}
    for namespace, service in sorted(SERVICES.items()):
        for key, given in sorted(service["since"].items()):
            taking = sorted(action for action, keys in actions.items() if key in keys)
            if taking:
                formulas = [{name: value for name, value in formula.items() if name != "sentence"}
                            for formula in given["since"]]
                found[key] = {"actions": taking, "unit": given["unit"], "rounding": given["rounding"],
                              "formulas": formulas,
                              **elapsed_record(key, formulas, given["tracked"],
                                               _model(data, service["models"][key]))}
    return found


# ---------------------------------------------------------------------------------------------------------------------
# What AWS answers where neither botocore nor a vendored page says it: a part or a completion of a multipart upload
# sends no encryption header, its API reference saying only that "you only need to specify the server-side encryption
# parameters in the initial Initiate Multipart request", and no page says how a policy on the encryption keys reads
# one. AWS was measured reading them as the upload recorded them at its creation, and answering a part naming an
# upload it does not hold NoSuchUpload, before the policy. Each entry is AWS's answer to a probe run against AWS and
# published with its results in a Floci pull request, linked: the upload's creating operation, the keys read from it,
# the error a part naming no upload is answered before the policy (None where that was not measured), and the
# evidence. An entry is refused without a link, for an operation or an error botocore does not model, for a key the
# upload's creation does not read from its request or the Service Reference does not list on the action the operation
# is authorized as, and for a key the operation's own request gives, which the table then reads (`upload_keys`).
# ---------------------------------------------------------------------------------------------------------------------
_UPLOAD_ENCRYPTION_PROBE = "https://github.com/floci-io/floci/pull/7050"
_UPLOAD_ENCRYPTION_KEYS = ("s3:x-amz-server-side-encryption", "s3:x-amz-server-side-encryption-aws-kms-key-id")
MEASURED_UPLOAD_KEYS: dict[tuple[str, str], tuple[str, tuple[str, ...], str | None, str]] = {
    ("s3", "UploadPart"): (
        "CreateMultipartUpload", _UPLOAD_ENCRYPTION_KEYS, "NoSuchUpload",
        f"measured on AWS in us-east-1 on 2026-10-30 and published in {_UPLOAD_ENCRYPTION_PROBE}: under a bucket "
        "policy denying s3:PutObject unless s3:x-amz-server-side-encryption is aws:kms and "
        "s3:x-amz-server-side-encryption-aws-kms-key-id, if it exists, the bucket's key, a part of an upload opened "
        "with aws:kms and that key was admitted, one of an upload opened before the policy with AES256 was refused, "
        "and one naming an unknown upload was answered NoSuchUpload"),
    ("s3", "CompleteMultipartUpload"): (
        "CreateMultipartUpload", _UPLOAD_ENCRYPTION_KEYS, None,
        f"measured on AWS in us-east-1 on 2026-10-30 and published in {_UPLOAD_ENCRYPTION_PROBE}: under the same "
        "bucket policy, an aws s3 cp of 20 MB with --sse aws:kms and the bucket's key was admitted in 3 parts, its "
        "completion included, and the object stands under that key"),
}


def upload_keys(members: dict[str, dict[str, list[str]]], actions: dict[str, list[str]], data: Path,
                measured: dict[tuple[str, str], tuple[str, tuple[str, ...], str | None, str]] | None = None
                ) -> dict[str, dict]:
    """Each operation `measured` (`MEASURED_UPLOAD_KEYS`, unless given) gives the keys its upload recorded: the upload's
    creating operation, the action the operation is checked as that takes them, the keys read from what it recorded, and
    the error a request naming an upload not held is answered before the policy, where measured. The keys are the ones
    its creation reads from its request (`members`) and the Service Reference lists on the action the operation is
    authorized as (`actions`, `authorized_as`), and ones its own request does not give; the operations and the error are
    botocore's."""
    found: dict[str, dict] = {}
    for (namespace, operation), (upload, keys, not_held, evidence) in sorted(
            (MEASURED_UPLOAD_KEYS if measured is None else measured).items()):
        if "https://" not in evidence:
            raise ValueError(f"MEASURED_UPLOAD_KEYS gives {operation} with no link to its evidence")
        models = _models(data, namespace)
        model = next((model for model in models.values() if operation in model.get("operations", {})), None)
        if model is None or upload not in model["operations"]:
            raise ValueError(f"MEASURED_UPLOAD_KEYS gives {namespace}:{operation} the upload of {upload}, which "
                             f"botocore's {namespace} model does not give both of")
        if not_held is not None and not model["shapes"].get(not_held, {}).get("exception"):
            raise ValueError(f"MEASURED_UPLOAD_KEYS answers {operation} {not_held}, an error botocore's "
                             f"{namespace} model does not give")
        action = authorized_as().get(namespace, {}).get(operation, f"{namespace}:{operation}")
        created, own = members.get(f"{namespace}:{upload}", {}), members.get(f"{namespace}:{operation}", {})
        for key in keys:
            if key not in created or key not in actions.get(action, []):
                raise ValueError(f"MEASURED_UPLOAD_KEYS gives {operation} {key} from its upload, which {upload}'s "
                                 f"request does not give or the Service Reference does not list on {action}")
            if key in own:
                raise ValueError(f"MEASURED_UPLOAD_KEYS gives {operation} {key} from its upload, which its own "
                                 f"request gives: take it from the table")
        found[f"{namespace}:{operation}"] = {"upload": f"{namespace}:{upload}", "action": action, "keys": sorted(keys),
                                             **({"notHeld": not_held} if not_held is not None else {})}
    return found


# What botocore documents of the record's members: the one absent while the resource has not been used since tracking
# started, and the one holding the date the resource was created.
UNUSED_ABSENT_RE = re.compile(r"\bAbsent if the [\w ]+ has not been used since\b")
CREATED_RE = re.compile(r"^<p>The date and time when the [\w ]+ was created\.</p>$")


def elapsed_record(key: str, formulas: list[dict], tracked: dict, model: dict) -> dict:
    """The record a key's formulas read (`formulas`), in botocore's model: the output of the one operation holding
    each member they name as a timestamp (`record`), the member holding the date the resource was created, which the
    formulas for a resource not used since tracking started compare with the date they name (`created`), and the keys
    each operation the usage page lists records its use for (`recordedBy`). The formula for a used resource must count
    from the member botocore documents as absent while it is unused; the page's operations must be the values of an
    enumeration of the record; and each must name in its output, in the shape the record's request names its resource
    in, one key, or two where the page says it records its use for both of the two it uses."""
    shapes = model["shapes"]
    used = [formula for formula in formulas if formula["used"]]
    unused = sorted(formula.get("created", "") for formula in formulas if not formula["used"])
    if len(used) != 1 or unused != ["before", "on or after"] \
            or len({formula["than"] for formula in formulas if not formula["used"]}) != 1:
        raise ValueError(f"{key}'s formulas are not one for a resource used since tracking started and one for each "
                         f"side of the date tracking started of one that was not")
    members = sorted({formula["member"] for formula in formulas} | {formula["than"] for formula in formulas
                                                                     if "than" in formula})
    records = [name for name, operation in sorted(model["operations"].items())
               if all(_member_spec(model, operation.get("output", {}).get("shape"), member) is not None
                      and shapes[_member_spec(model, operation["output"]["shape"], member)["shape"]]["type"]
                      == "timestamp" for member in members)]
    if len(records) != 1:
        raise ValueError(f"{len(records)} operations give {', '.join(members)} as timestamps, not one")
    record = model["operations"][records[0]]
    output = record["output"]["shape"]
    if not UNUSED_ABSENT_RE.search(_member_spec(model, output, used[0]["member"]).get("documentation", "")):
        raise ValueError(f"{records[0]} does not document {used[0]['member']} as absent while the resource is unused")
    created = [member for member, spec in shapes[output]["members"].items()
               if CREATED_RE.match(spec.get("documentation", "")) and shapes[spec["shape"]]["type"] == "timestamp"]
    if len(created) != 1:
        raise ValueError(f"{records[0]} documents {len(created)} members as when the resource was created, not one")
    if sorted(tracked["operations"]) not in [sorted(shape["enum"]) for shape in _reached(model, output)
                                             if "enum" in shape]:
        raise ValueError(f"{records[0]} names no enumeration of the operations the usage page tracks")
    request = shapes[record["input"]["shape"]]
    named = [request["members"][member]["shape"] for member in request.get("required", [])]
    if len(named) != 1:
        raise ValueError(f"{records[0]}'s request names no one resource")
    recorded_by = {}
    for operation in tracked["operations"]:
        if operation not in model["operations"]:
            raise ValueError(f"the usage page tracks {operation}, which botocore does not model")
        result = shapes[model["operations"][operation]["output"]["shape"]]
        keys = sorted(member for member, spec in result.get("members", {}).items() if spec["shape"] == named[0])
        if len(keys) != (2 if operation in tracked["twoKeys"] else 1):
            raise ValueError(f"{operation}'s output names {len(keys)} keys in {named[0]}, not the "
                             f"{'two' if operation in tracked['twoKeys'] else 'one'} the usage page records its use "
                             f"for")
        recorded_by[operation] = keys
    return {"record": records[0], "created": created[0], "recordedBy": recorded_by}


def _member_spec(model: dict, shape: str | None, member: str) -> dict | None:
    """The botocore member spec of the dotted `member` of the structure `shape`, or None where it has no such member."""
    spec = None
    for part in member.split("."):
        spec = model["shapes"].get(shape, {}).get("members", {}).get(part) if shape else None
        if spec is None:
            return None
        shape = spec["shape"]
    return spec


def _reached(model: dict, shape: str, seen: frozenset = frozenset()) -> list[dict]:
    """Each shape the structure `shape` holds, at any depth, itself included."""
    if shape in seen:
        return []
    found = [model["shapes"][shape]]
    for spec in model["shapes"][shape].get("members", {}).values():
        found += _reached(model, spec["shape"], seen | {shape})
    return found


def names_member(action: str, model: dict, names: list[str]) -> str:
    """The member of the request of `action` holding every member `names` gives, as its request carries it: one
    structure of its request's own members, or none (`""`) where the request holds them itself, as EKS's CreateCluster
    holds the `kubeApiServerConfig` that `eks:kubeApiServerConfig` is whether it has."""
    shape = model["operations"][action.split(":", 1)[1]]["input"]["shape"]
    if set(names) <= set(model["shapes"][shape]["members"]):
        return ""
    found = [member for member, spec in model["shapes"][shape]["members"].items()
             if set(names) <= set(model["shapes"][spec["shape"]].get("members", {}))]
    if len(found) != 1:
        raise ValueError(f"{action}'s request has {len(found)} members holding {', '.join(names)}, not one")
    return carried_member(model, shape, found[0], model["metadata"]["protocol"] == "rest-xml")[0]


def operation_actions(actions: dict[str, list[str]]) -> dict[str, str]:
    """The action each operation a vendored source of parameters (`PARAMETER_SOURCES`) gives is authorized as, where
    the source names one: MWAA's `CheckAuthorization`, `airflow:AccessAirflowResource`."""
    found = {}
    for namespace, granted in sorted(PARAMETER_SOURCES.items()):
        document = json.loads(granted["source"].read_text(encoding="utf-8"))
        if "action" in document:
            if document["action"] not in actions:
                raise ValueError(f"{granted['source'].name} names {document['action']}, which takes no key")
            found[f"{namespace}:{document['operation']}"] = document["action"]
    return found


# The words a vendored source of an operation's parameters (`PARAMETER_SOURCES`) opens the row of a key with that holds
# the IAM Identity Center groups of the user the request is made for: MWAA's "The list of IAM Identity Center groups
# the user belongs to, populated automatically from IAM Identity Center when the user assumes a Permission Set role."
IDENTITY_CENTER_GROUPS_RE = re.compile(r"^The list of IAM Identity Center groups the user belongs to\b")


def identity_center_groups(members: dict[str, dict[str, list[str]]]) -> dict[str, str]:
    """The `identityCenterGroups` section: by each operation of a vendored source of parameters (`PARAMETER_SOURCES`),
    as `<namespace>:<Operation>`, whose key the source's row says holds the IAM Identity Center groups of the user
    (`IDENTITY_CENTER_GROUPS_RE`), the request member `members` reads the key from for the action the source names:
    MWAA's CheckAuthorization, TeamNames, for airflow:TeamNames. A source with no such key is left out; one with
    several, or a key read from other than one member, fails the generation."""
    found = {}
    for namespace, granted in sorted(PARAMETER_SOURCES.items()):
        document = json.loads(granted["source"].read_text(encoding="utf-8"))
        keys = [entry["key"] for entry in document.get("keys") or []
                if IDENTITY_CENTER_GROUPS_RE.match(str(entry.get("row", "")))]
        if not keys:
            continue
        read = members.get(str(document.get("action")), {}).get(keys[0], []) if len(keys) == 1 else []
        if len(read) != 1 or "operation" not in document:
            raise ValueError(f"{granted['source'].name} gives the keys {keys} the IAM Identity Center groups of the "
                             f"user, read from {read}, not one key of one member of a named operation")
        found[f"{namespace}:{document['operation']}"] = read[0].removeprefix("?")
    return found


def key_values(actions: dict[str, list[str]]) -> dict[str, list[str]]:
    """The values each key supports, where the vendored source of its operation's parameters (`PARAMETER_SOURCES`)
    lists them, as it gives them: the MWAA user guide's `DAG`, `Connection` and on for `airflow:ResourceType`."""
    taken = {key for keys in actions.values() for key in keys}
    found = {}
    for granted in PARAMETER_SOURCES.values():
        for entry in json.loads(granted["source"].read_text(encoding="utf-8"))["keys"]:
            if "values" in entry:
                if entry["key"] not in taken:
                    raise ValueError(f"{granted['source'].name} gives {entry['key']} values, but no action takes it")
                found[entry["key"]] = entry["values"]
    return dict(sorted(found.items()))


def verify_condition_sources() -> list[str]:
    """Where a vendored page (`CONDITION_SOURCES`, `PARAMETER_SOURCES`, `ATTRIBUTE_KEY_SOURCE`,
    `AVAILABLE_KEY_FETCHERS`, `EQUATED_KEY_FETCHERS`) no longer says what its file does: online."""
    problems = []
    for granted in [*(grant for grants in CONDITION_SOURCES.values() for grant in grants),
                    *PARAMETER_SOURCES.values(), {"source": ATTRIBUTE_KEY_SOURCE, "fetcher": fetch_ec2_attribute_key},
                    *({"source": fetcher.OUTPUT, "fetcher": fetcher} for fetcher in AVAILABLE_KEY_FETCHERS)]:
        fetcher = granted["fetcher"]
        # A fetcher reading several pages names them all, in the order its `stale` takes them, and one fetching them
        # itself gives them in that order (`fetch_all`): RDS's reads the code of each operation botocore gives a
        # source member, beside its pages.
        urls = fetcher.PAGES if hasattr(fetcher, "PAGES") else (fetcher.PAGE,)
        try:
            pages = list(fetcher.fetch_all()) if hasattr(fetcher, "fetch_all") \
                else [fetcher.fetch_url(page_url) for page_url in urls]
        except OSError as e:
            problems.append(f"could not read {', '.join(urls)} ({e})")
            continue
        if fetcher.stale(json.loads(granted["source"].read_text(encoding="utf-8")), *pages):
            problems.append(f"{granted['source'].relative_to(REPO_ROOT)} no longer says what {', '.join(urls)} does: "
                            f"run {granted['source'].relative_to(REPO_ROOT).parent.parent}/"
                            f"{fetcher.__name__}.py and then make request-condition-keys-sync")
    for fetcher in EQUATED_KEY_FETCHERS:
        # A fetcher reading every page a guide's table of contents lists reads them as it does.
        try:
            changed = fetcher.stale(json.loads(fetcher.OUTPUT.read_text(encoding="utf-8")), *fetcher.fetch_all())
        except OSError as e:
            problems.append(f"could not read {fetcher.TOC_PAGE} and the pages it lists ({e})")
            continue
        if changed:
            problems.append(f"{fetcher.OUTPUT.relative_to(REPO_ROOT)} no longer says what the pages "
                            f"{fetcher.TOC_PAGE} lists do: run {fetcher.OUTPUT.relative_to(REPO_ROOT).parent.parent}/"
                            f"{fetcher.__name__}.py and then make request-condition-keys-sync")
    return problems


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="offline: members must match the pinned botocore")
    parser.add_argument("--verify", action="store_true", help="online: actions must match the Service Reference")
    parser.add_argument("--source-dir", type=Path, help="read saved <namespace>.json Service Reference files")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    args = parser.parse_args(argv)

    if args.check or args.verify:
        document = json.loads(OUTPUT.read_text(encoding="utf-8"))
        problems = validate(document)
        if args.check and not problems:
            try:
                sections, provenance = _members(document["actions"], args.botocore_data, document.get("keyTypes"))
                sections["arnKeyResources"] = arn_key_resources(sections["members"], document.get("keyTypes", {}))
                sections["sourceMembers"] = source_members(document["actions"], sections["members"])
                sections["parameterOperations"] = parameter_operations()
            except ValueError as e:
                sections, provenance = {}, ""
                problems.append(str(e))
            for section, expected in sections.items():
                if document.get(section) != expected:
                    problems.append(f"{section} differ from {provenance}")
        if args.verify:
            actions, key_types, key_kinds, action_rows = _actions(args.source_dir, args.botocore_data)
            if document.get("actions") != actions:
                problems.append("actions differ from the AWS Service Reference")
            if document.get("keyTypes") != key_types:
                problems.append("keyTypes differ from the AWS Service Reference")
            if document.get("keyResourceTypes") != key_kinds:
                problems.append("keyResourceTypes differ from the AWS Service Reference")
            if document.get("actionResourceTypes") != action_rows:
                problems.append("actionResourceTypes differ from the AWS Service Reference")
        if args.verify:
            problems += verify_condition_sources()
        for problem in problems:
            print(f"{OUTPUT.name}: {problem}", file=sys.stderr)
        return 1 if problems else 0

    actions, key_types, key_kinds, action_rows = _actions(args.source_dir, args.botocore_data)
    sections, provenance = _members(actions, args.botocore_data, key_types)
    sections["arnKeyResources"] = arn_key_resources(sections["members"], key_types)
    sections["sourceMembers"] = source_members(actions, sections["members"])
    sections["parameterOperations"] = parameter_operations()
    document = {"_source": {"generator": "tools/aws/regen_request_condition_keys.py", "reference": REFERENCE,
                            "botocore": provenance,
                            "note": "make request-condition-keys-check re-derives members, their shapes and the "
                                    "protocols from botocore; make request-condition-keys-verify checks actions "
                                    "against AWS."},
                "actions": actions, "keyTypes": key_types, "keyResourceTypes": key_kinds,
                "actionResourceTypes": action_rows, **sections}
    problems = validate(document)
    if problems:
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        return 1
    OUTPUT.write_text(render(document), encoding="utf-8")
    print(f"wrote {OUTPUT.name} from {provenance}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
