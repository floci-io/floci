#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-passed-roles.json from AWS's Service Reference and botocore.

A request that passes a role to a service also needs `iam:PassRole` on that role. The IAM user guide:
"To pass a role (and its permissions) to an AWS service, a user must have permissions to pass the
role to the service." `PassedRoles` finds the roles a request passes, and this file tells it where
each operation's request carries them. It comes from two sources, each answering what the other
cannot:

- AWS's Service Reference, which lists `iam:PassRole` among an operation's `AuthorizedActions`, with
  the services the role goes to as `iam:PassedToService`, but does not say which request member
  names the role:

      https://servicereference.us-east-1.amazonaws.com/            (the index of services)
      https://servicereference.us-east-1.amazonaws.com/v1/<svc>/<svc>.json

- botocore's model of each SDK client the reference lists the operation for (Apache-2.0,
  https://github.com/boto/botocore, the pinned release), which gives the request's members but
  not which of them AWS checks: every API version botocore ships of the client, an older one's
  operations being what an SDK built on it still sends (Lambda's 2014-11-11 AddEventSource names the
  invocation role its `Role` passes). A namespace is also read from every other client that signs its
  requests as one of those does, by botocore's `signingName` or, where a model gives none, its
  `endpointPrefix`, and models an operation of the same name as one of the namespace's role-passing
  operations: the same service's API under another SDK client, whose request is checked as the same
  action. OpenSearch Service's `opensearch` client signs as `es`, as the `es` client the reference
  lists does, and its `AssociatePackage` names the role its `AssociationConfiguration` passes, which
  the `es` client's does not. An operation the reference lists for a client whose REST routes are read
  (`regen_rest_routes.model_names`) is read under the namespace that client's requests are authorized
  under, its credential scope, where the reference lists it under another: it lists the `opensearch`
  client's operations in an `opensearch` document of their own, named after `es` actions, while the
  client signs as `es`, so Floci authorizes its `CreateDomain` as `es:CreateDomain`.

A member of the operation's request is read as a role it passes when its name ends in `Role`,
`RoleArn`, `RoleName`, the plural of one, or one of those followed by `Update` or `Override`
(`RoleARNUpdate`, `serviceRoleOverride`), and it is a string or a list of strings without an enum. That
leaves out `RoleSessionName` and `AmbiguousRoleResolution`, which name no role. A member a REST request carries
outside its body is read from there (`in`): DataZone's `AssociateEnvironmentRole` names its role in the path and
Device Advisor's `GetEndpoint` in the query. A member whose own
documentation says it takes a role by name as well as by ARN is marked `byName`, and Floci resolves the
name in the request's account, as the services do. A REST-XML request's members are read from its XML
body by the elements botocore serializes them as (S3's `PutBucketReplication`, the `Role` of its
`ReplicationConfiguration`), and one reached through a map, a flattened list or a list of lists, which
`PassedRoles` does not read there, fails generation. In a JSON body a member path steps into a list or
map one container after another (AppConfig's `Actions{}[].RoleArn`, the role of each action under each
action point). What the rule gets wrong for an operation comes from a vendored source of its namespace
(`ROLE_SOURCES`), each written by a script from AWS's pages and nothing about an operation stated here:
a member it reads that names no role the request passes, or a member holding others that holds none
(`passesNone`, QuickSight's `AlternateDataSourceParameters`, an allow list), a member naming one that it
does not read (`namesRole`), by itself or as one key of a map (`ConnectionProperties{ROLE_ARN}`), and
which service a member's role goes to when the reference names several. Budgets', CodePipeline's,
Cognito user pools', ECS's, OpenSearch's, Firehose's, Glue's, QuickSight's, SageMaker's, Service Catalog's and
Systems Manager's API references and guides say each of those for the members they describe
(tools/aws/fetch_member_roles.py), and ECS's which member names a task definition, whose roles are the
ones passed (`taskDefinition`, the kind of task definition the reference's resource names: a `task-definition`,
or a daemon's `daemon-task-definition`). EKS's API reference names the role each member takes, and its user
guide the service each role's trust policy is for; EMR's management guide names the default role of
each role RunJobFlow takes and the service its full access policy passes each to, and its API reference
which member names an instance profile, whose roles are the ones passed (`instanceProfile`), and which
names a runtime role, whose access a condition key controls instead, so it passes none. Observability
Admin's API reference and the CloudWatch user guide say a telemetry pipeline's request names its roles
in the configuration it carries as YAML, which of that configuration's parameters name one, and the
service each goes to by the pipeline's source type (`pipeline`), which `PassedRoles` reads from the
configuration. A member holding a document whose own sentence says it may be YAML is read as YAML while
another member of the request holds the value its entry lists for that format, and as JSON otherwise
(`documentYamlWhen`), as Systems Manager's API reference has an SSM document's content in the format its
`DocumentFormat` names. Where an operation reads a runbook, the Automation runbooks AWS owns, which Floci holds no
copy of, are given with the parameter naming the role each runs with (`ownedRunbooks`), as the Systems Manager role
source vendors them from the Automation Runbook Reference, and so are the system variables a runbook names the account
and the partition it runs in by (`runbookVariables`), as it vendors them from the Automation variables page.

Only the namespaces in `NAMESPACES` are read, and in them every operation the reference lists with
`iam:PassRole`, whether Floci serves it or not, so an operation Floci adds is checked from the
start. Each of those operations ends up in exactly one of two places:

- `roles`: the members it reads, each with the service its role is passed to.
- `notRead`: operations whose request names no role this table can read, each with its reason: botocore's
  (no member of its request names a role, every role it names is one it passes none of, or the pinned
  botocore does not have the operation or the member naming its role yet), or the one `NOT_READ` gives
  where the role is out of the request's reach. An operation reading no role whose request still has a
  member named for a role anywhere in its name or documented as taking an IAM role's ARN, or a list of
  patch operations, fails generation until its vendored source says what each names, so a role the rule
  misses is not taken for none.

The Service Reference is live rather than a pinned dependency, so a fresh generation is not
byte-identical. The two gates split along the sources:

- `--check` is offline and needs the pinned botocore. The file must be well-formed, and every
  operation's members must be exactly what the rule and the vendored sources give from botocore for
  the models the file names, so a hand-edited member fails, as does a namespace whose clients leave
  out one signing as them.
  Its namespaces, the reasons it gives for those it does not read, and its other namespaces must be
  the generator's, so a namespace taken out of `NAMESPACES` without the file regenerated fails.
- `--verify` is online, and reads the pinned botocore only for the credential scope of each model
  whose REST routes are read, exiting 3 without it. Every operation the file carries must still list
  `iam:PassRole`, to the same services, for the same SDK clients. An operation AWS has added is
  reported without failing: until the next sync it passes roles unchecked, which is where it was
  before this file existed.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_passed_roles.py           # rewrite the vendored file in place
    python3 tools/aws/regen_iam_passed_roles.py --check   # offline: members match botocore
    python3 tools/aws/regen_iam_passed_roles.py --verify  # online: operations match AWS
    python3 tools/aws/regen_iam_passed_roles.py --source-dir <dir>  # read saved <svc>.json files
"""
from __future__ import annotations

import argparse
import functools
import json
import re
import sys
from collections.abc import Callable, Iterable
from datetime import datetime, timezone
from pathlib import Path

import fetch_apigateway_roles
import fetch_backup_roles
import fetch_batch_roles
import fetch_bedrock_agentcore_roles
import fetch_eks_roles
import fetch_emr_roles
import fetch_member_roles
import fetch_observabilityadmin_roles
from regen_iam_authorized_actions import fetch_references
from regen_partitions import resolve_botocore_data
from regen_query_services import client_of, load_model, versioned_models
from regen_rest_routes import scopes as rest_scopes
from served_namespaces import reference_namespaces

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-passed-roles.json"

SERVICE_SUFFIX = ".amazonaws.com"

# Namespaces whose operations list iam:PassRole but are not read here yet, each with why.
# `PassedRoleNamespacesIntegrationTest` fails for a namespace Floci serves that the file neither reads nor names here,
# one added since the file was generated.
NOT_COVERED: dict[str, str] = {}

# The IAM namespaces whose operations this file reads: every one the Service Reference lists (`reference_namespaces`),
# whether Floci serves it or not, so the roles a service's requests pass are there when Floci adds the service, but
# those `NOT_COVERED` names.
NAMESPACES = tuple(namespace for namespace in reference_namespaces() if namespace not in NOT_COVERED)

# A member that names a role: Role, RoleArn, RoleName, their plurals, and an Update or Override of one.
ROLE_MEMBER_RE = re.compile(r"role(arn|name)?s?(update|override)?$", re.IGNORECASE)
# A member named for a role's name rather than its ARN.
ROLE_NAME_MEMBER_RE = re.compile(r"rolenames?$", re.IGNORECASE)
# Documentation saying the member takes a role's name: "The name or Amazon Resource Name (ARN) of the
# IAM role", "The short name or full Amazon Resource Name (ARN)", "The IAM role or Amazon Resource
# Name (ARN) of an IAM role", "The name of a service role".
BY_NAME_DOC_RE = re.compile(r"\bname or (the |its )?(full )?(ARN|Amazon Resource Name)\b"
                            r"|\bshort name or\b|\b(ARN|Amazon Resource Name)( \(ARN\))? or (the )?name\b"
                            r"|\brole or (the )?(ARN|Amazon Resource Name)\b"
                            r"|(?<!Resource )\bname of (the |a |an )?(\S+ ){0,5}role\b",
                            re.IGNORECASE)
# The protocols whose requests PassedRoles reads: form parameters, EC2's among them, or a JSON, CBOR or XML body.
READ_PROTOCOLS = {"ec2", "json", "query", "rest-json", "rest-xml", "smithy-rpc-v2-cbor"}
# How a vendored member path is written: dotted segments, a list step as `[]` or `[Name]` when its
# shape names its members, a map step as `{}` for every value or `{KEY}` for one key's, one step after another
# where a list or map holds lists or maps (`Actions{}[]`, each element of each value).
MEMBER_PATH_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\[[A-Za-z0-9_]*\]|\[[A-Za-z0-9_]+=/[A-Za-z0-9_]+\]"
                            r"|\{[A-Za-z0-9_]*\})*"
                            r"(\.[A-Za-z][A-Za-z0-9_]*(\[[A-Za-z0-9_]*\]|\[[A-Za-z0-9_]+=/[A-Za-z0-9_]+\]"
                            r"|\{[A-Za-z0-9_]*\})*)*$")
NAMESPACE_RE = re.compile(r"^[a-z0-9][a-z0-9-]{0,63}$")
OPERATION_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z][A-Za-z0-9]{0,127}$")
SERVICE_RE = re.compile(r"^[a-z0-9][a-z0-9.-]*$")
# An SSM document's name, and a runbook parameter's.
RUNBOOK_NAME_RE = re.compile(r"^[A-Za-z0-9_.\-]{3,128}$")
RUNBOOK_PARAMETER_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*$")
# An Automation system variable, and what of the request PassedRoles puts in place of one.
RUNBOOK_VARIABLE_RE = re.compile(r"^global:[A-Z_]+$")
RUNBOOK_VARIABLE_VALUES = ("account", "partition")

BODY_LOCATIONS = (None, "")
# Where a REST request carries a member outside its body, as RequestResources reads it: a path label, `{name}`, a query
# parameter, `?name`, or a header, `^name`.
LOCATED = {"uri": "{%s}", "querystring": "?%s", "header": "^%s"}
LOCATED_RE = re.compile(r"\{[A-Za-z][A-Za-z0-9_-]*\}|[?^][A-Za-z][A-Za-z0-9_-]*")

NO_ROLE_MEMBER = "no member of the request names a role"
# For an operation whose request names roles, none of them one it passes: each is one the vendored role source says it
# passes none of, one whose access a condition key controls, or one for a service the reference does not pass its roles
# to.
PASSES_NONE = "no role its request names is one it passes"
# For an operation the reference lists that no model of the pinned botocore has, one AWS has shipped since the
# pin. It lasts until a bump brings the operation in, when entry_for reads the role its request names.
NOT_IN_BOTOCORE = "the pinned botocore does not have the operation yet, so its request cannot be read"
# For an operation the pinned botocore has without the member that names its role, one AWS has added to the request
# since the pin. NOT_READ wins over what the request names, so take the entry out with the bump that brings the
# member in, and entry_for reads it.
MEMBER_NOT_IN_BOTOCORE = "the pinned botocore does not have the member naming the role yet, so it cannot be read"

# Operations whose request names no role this file can read.
NOT_READ: dict[str, str] = {
    f"context:{operation}": "not read yet: the AWS Context user guide passes a connection's ingestion role to AWS Glue "
                            "or to Amazon Bedrock by the type of the connection's data source, which the request "
                            "holds in a structure of its own (dataSource.type) or, on an update, not at all"
    for operation in ("CreateConnection", "UpdateConnection")}

# ROLE_SOURCES: the namespaces whose documentation says which role a request member names and the service that role is
# for, where the reference passes an operation's roles to several services without saying which member's goes where, and
# the vendored pages that say so. Granted for EKS: the API reference describes CreateCluster's roleArn as the cluster
# role, linking the user guide's page of it, whose trust policy names "eks.amazonaws.com", and EKS Auto Mode's
# computeConfig.nodeRoleArn as "the IAM Role EKS will assign to EC2 Managed Instances", naming the guide's IAM reference
# for EKS Auto Mode, whose section of the node role links the guide's page of it, whose trust policy names
# "ec2.amazonaws.com", and a Pod Identity association's targetRoleArn as a role passing none, "This role is assumed by
# using the EKS Pod Identity association role"; tools/aws/fetch_eks_roles.py vendors those pages and `vendored_service`
# reads them, choosing among the services the reference names. And granted for EMR: the management guide's page of each
# role RunJobFlow takes names its default role ("The default role name is EMR_EC2_DefaultRole"), and the full access
# policy it gives users passes each default role to its service alone ("iam:PassedToService": "ec2.amazonaws.com*"); the
# API reference says JobFlowRole names an instance profile ("Also called instance profile and Amazon EC2 role"), whose
# roles are the ones passed, the CLI reference's create-cluster examples give the others by name ("--service-role
# EMR_DefaultRole"), and the guide's page on runtime roles that access to StepExecutionRoleArn's runtime role is
# controlled by a condition key ("You can control access to the runtime role with the condition key
# elasticmapreduce:ExecutionRoleArn"), so it passes none; tools/aws/fetch_emr_roles.py vendors those pages and
# `vendored_role` reads them. And granted for API Gateway: its API references say which members take a role where no
# name the rule knows does ("To specify an IAM role for API Gateway to assume, use the role's Amazon Resource Name
# (ARN)"), that a REST API update names the property it changes by its patch operation's path ("the path for this
# property is /name"), that an import's body is an OpenAPI definition, and its developer guide which of that
# definition's extensions name a role and where each sits ("an extended property of the OpenAPI Operation object");
# tools/aws/fetch_apigateway_roles.py vendors those pages and `vendored_role_names`, `patch_role_members` and
# `document_members` read them. And granted for Batch: its API reference describes CreateComputeEnvironment's and
# UpdateComputeEnvironment's serviceRole as the role "that allows AWS Batch to make calls to other AWS services on your
# behalf", a compute resource's instanceRole as "the Amazon ECS instance profile applied to Amazon EC2 instances" and
# its spotIamFleetRole as "the Amazon EC2 Spot Fleet IAM role", each linking the user guide's page of the role, whose
# trust policies, or the service-linked role's "trusts the following services", name "batch.amazonaws.com",
# "ec2.amazonaws.com" and "spotfleet.amazonaws.com", and a managed instances provider's infrastructureRoleArn as needing
# "the iam:PassRole permission for this role with the condition iam:PassedToService: ecs.amazonaws.com";
# tools/aws/fetch_batch_roles.py vendors those pages and `vendored_service` reads them. And granted for Backup: its
# developer guide's malware protection page names the two roles StartScanJob takes, the scanner role, which "trusts
# malware-protection.guardduty.amazonaws.com", and the backup role, "the same role found in ... the BackupSelection
# API", linking CreateBackupSelection, whose role the reference passes to backup alone; tools/aws/fetch_backup_roles.py
# vendors that page and `vendored_service` reads it. And granted for Observability Admin: the CloudWatch user guide's
# page on confused deputy prevention says a dataset integration's execution role is one "that CloudWatch Logs assumes on
# your behalf", its trust policy naming "logs.amazonaws.com"; the Observability Admin API reference says a telemetry
# pipeline's Configuration holds the configuration in its Body ("The configuration is specified in YAML format"), and
# the guide's pipeline pages which parameters of a configuration's source and extension name a role ("The ARN of the IAM
# role to assume"), the source type of each use case with the section of its source role's policies, whose trust policy
# names the service the role is for, and that "For third-party pipelines that use a lookup processor or conditional
# routing, also allow logs.amazonaws.com in iam:PassedToService"; tools/aws/fetch_observabilityadmin_roles.py vendors
# those pages and `vendored_service` and `pipeline_members` read them. And granted for Bedrock AgentCore: its Control
# API reference describes CreateCapacityProvider's PermissionsConfiguration.capacityProviderOperatorRoleArn as "the IAM
# role that AgentCore assumes to manage the capacity provider", and AWS's AgentCore capacity provider sample says that
# role, the one "Passed to `create_capacity_provider(permissionsConfiguration=…)`", and the runtime's execution role
# "Both must trust `bedrock-agentcore.amazonaws.com`"; LaunchParameters.instanceProfileArn as "the IAM instance profile
# to associate with launched instances", whose role's trust policy the IAM user guide's page on roles for EC2 instances
# gives as naming "ec2.amazonaws.com"; tools/aws/fetch_bedrock_agentcore_roles.py vendors those pages and
# `vendored_role_names` and `vendored_service` read them. And granted for Budgets, CodePipeline, Cognito user pools,
# DMS, EC2, ECS, OpenSearch, Firehose, Glue, EventBridge Pipes, RDS, Redshift, Redshift Serverless, SageMaker, Service
# Catalog and Systems Manager: each one's API reference or guide says a member the rule reads names no role the request
# passes (`passesNone`: "A list of roles to be attached", "This is assumed through the roleArn for the pipeline", "The
# Snowflake role you wish to configure", "You must create this role in every account that you want to target", "Zero or
# more IAM roles in ARN format to disassociate from the cluster"), or that a member the rule does not read names one
# (`namesRole`: "This is the ARN of the IAM role in your AWS account that Amazon Cognito will use to send SMS messages",
# "The LAUNCH_ROLE key accepts role ARNs") or an instance profile whose role is the one passed (`namesInstanceProfile`:
# "The Amazon Resource Name (ARN) of the instance profile", "Use an instance profile to pass an IAM role to an EC2
# instance"), or describes the role a member names, linking by its words the guide's page of that role, whose trust
# policy names the service it is for ("you must create a CodePipeline service role for your pipeline", "Amazon ECS task
# execution IAM role"), or gives a service the reference passes roles to as that of a preview environment its own
# endpoint serves (`previews`: "To create an instance in the Database Preview Environment using the RDS API or the AWS
# CLI, use the following endpoint. rds-preview.us-east-2.amazonaws.com"), which a request Floci serves passes none to,
# or that a member names one only where another member of the structure holding it holds a value a guide's table
# describes so (`when`: RDS's option setting IAM_ROLE_ARN, "The ARN of the IAM role that grants access to the S3 bucket
# where you want to store your audit logs");
# tools/aws/fetch_member_roles.py vendors those pages and `vendored_named_roles`, `vendored_role`, `vendored_service`,
# `vendored_when` and `preview_services` read them. And granted for Auto Scaling too: its API reference describes each member naming a
# launch template or the instance a launch configuration is made from, its user guide has the permission "needed on the
# IAM identity (user or role) that creates or updates an Auto Scaling group using a launch template that specifies an
# instance profile", with a policy letting the role go to ec2, and names the calls checking it, "When a user calls the
# CreateAutoScalingGroup , UpdateAutoScalingGroup , or StartInstanceRefresh APIs", which the reference does not list
# so; `checked_operations`, `launch_template_members` and `vendored_unless` read them. And granted for CloudFormation:
# its user guide has a StackSet request pass its default administration role "Even when you don't specify the
# AdministrationRoleARN parameter", its API reference has service-managed StackSets make their roles themselves and an
# update not modify the permission model, and has the execution role one "that CloudFormation uses for StackSet
# operations in your target accounts"; `vendored_default` reads them. Each file is written by its own script from the
# pages, unchanged, and nothing about an operation is stated here.
ROLE_SOURCES: dict[str, Path] = {
    "apigateway": REPO_ROOT / "tools/aws/sources/apigateway-roles.json",
    "backup": REPO_ROOT / "tools/aws/sources/backup-roles.json",
    "batch": REPO_ROOT / "tools/aws/sources/batch-roles.json",
    "bedrock-agentcore": REPO_ROOT / "tools/aws/sources/bedrock-agentcore-roles.json",
    "cloudformation": REPO_ROOT / "tools/aws/sources/cloudformation-roles.json",
    "eks": REPO_ROOT / "tools/aws/sources/eks-roles.json",
    "elasticmapreduce": REPO_ROOT / "tools/aws/sources/emr-roles.json",
    "observabilityadmin": REPO_ROOT / "tools/aws/sources/observabilityadmin-roles.json",
    **{namespace: fetch_member_roles.output(namespace) for namespace in fetch_member_roles.DECLARATIONS},
}
# The script that writes each namespace's role source, whose pages `verify_role_sources` reads it against.
ROLE_FETCHERS = {
    "apigateway": fetch_apigateway_roles,
    "backup": fetch_backup_roles,
    "batch": fetch_batch_roles,
    "bedrock-agentcore": fetch_bedrock_agentcore_roles,
    "eks": fetch_eks_roles,
    "elasticmapreduce": fetch_emr_roles,
    "observabilityadmin": fetch_observabilityadmin_roles,
    **{namespace: fetch_member_roles for namespace in fetch_member_roles.DECLARATIONS},
}


# --------------------------------------------------------------------------- #
# The Service Reference: which operations pass a role, to which services
# --------------------------------------------------------------------------- #
def role_passing(documents: list[dict]) -> dict[str, str]:
    """The action that passes a role and the condition key naming the service it is passed to, as the reference gives
    them: the one key any operation's authorized action carries a `Context` of (`iam:PassedToService`, "the AWS service
    to which this role is passed"), and the one action carrying it (`iam:PassRole`). A reference giving another key, or
    the key to another action, fails rather than leaving which one passes a role to a guess."""
    found: set[tuple[str, str]] = set()
    for document in documents:
        for operation in document.get("Operations", []):
            for entry in (operation.get("AuthorizedActions") or []) if isinstance(operation, dict) else []:
                context = entry.get("Context") if isinstance(entry, dict) else None
                for key in context if isinstance(context, dict) else ():
                    found.add((f"{entry.get('Service')}:{entry.get('Name')}", key))
    if len(found) != 1:
        raise ValueError(f"the reference gives the context keys {sorted(found)}, not one key of one action")
    action, key = found.pop()
    return {"action": action, "serviceKey": key}


def passed_role_operations(documents: list[dict]) -> dict[str, dict]:
    """Every operation of every namespace that lists the action passing a role (`role_passing`), with the services the
    role goes to, as `<service>` without `.amazonaws.com`, and the SDK clients it is listed for."""
    passing = role_passing(documents)
    passing_service, passing_name = passing["action"].split(":", 1)
    found: dict[str, dict] = {}
    for document in documents:
        namespace = document.get("Name")
        if not isinstance(namespace, str) or not NAMESPACE_RE.match(namespace):
            raise ValueError(f"{namespace!r} is not usable as an IAM namespace")
        for operation in document.get("Operations", []):
            name = operation.get("Name") if isinstance(operation, dict) else None
            if not isinstance(name, str):
                raise ValueError(f"{namespace}: operation entry without a usable 'Name': {operation!r}")
            authorized = operation.get("AuthorizedActions") or []
            if not isinstance(authorized, list) or not all(isinstance(entry, dict) for entry in authorized):
                raise ValueError(f"{namespace}:{name}: 'AuthorizedActions' is not a list of objects")
            passes = [entry for entry in authorized
                      if entry.get("Service") == passing_service and entry.get("Name") == passing_name]
            if not passes:
                continue
            services: set[str] = set()
            for entry in passes:
                context = entry.get("Context") or {}
                if not isinstance(context, dict):
                    raise ValueError(f"{namespace}:{name}: {passing['action']} 'Context' is not an object")
                for service in context.get(passing["serviceKey"], []):
                    if not isinstance(service, str) or not service.endswith(SERVICE_SUFFIX):
                        raise ValueError(f"{namespace}:{name}: {service!r} is not a service principal")
                    services.add(service[:-len(SERVICE_SUFFIX)])
            clients = sorted({sdk["Name"] for sdk in operation.get("SDK") or []
                              if isinstance(sdk, dict) and sdk.get("Package") == "Boto3"
                              and isinstance(sdk.get("Name"), str)})
            key = f"{namespace}:{name}"
            entry = found.setdefault(key, {"passedTo": set(), "clients": set()})
            entry["passedTo"] |= services
            entry["clients"] |= set(clients)
    return {key: {"passedTo": sorted(value["passedTo"]), "clients": sorted(value["clients"])}
            for key, value in sorted(found.items())}


def under_route_scopes(upstream: dict[str, dict], scopes: dict[str, str]) -> dict[str, dict]:
    """`upstream` with each operation read under the namespace each of its clients' requests are authorized under: the
    credential scope `scopes` gives a model whose REST routes are read, and the namespace the reference lists the
    operation in for any other client. The reference lists OpenSearch Service's `opensearch` client's operations in an
    `opensearch` document, named after `es` actions, while the client signs as `es`, so its `CreateDomain` passes its
    roles as `es:CreateDomain`. An operation all of whose clients are read under other namespaces leaves its own."""
    found: dict[str, dict] = {}
    for operation, entry in upstream.items():
        namespace, name = operation.split(":", 1)
        by_namespace: dict[str, set[str]] = {}
        for client in entry["clients"]:
            by_namespace.setdefault(scopes.get(client, namespace), set()).add(client)
        for read, clients in (by_namespace or {namespace: set()}).items():
            held = found.setdefault(f"{read}:{name}", {"passedTo": set(), "clients": set()})
            held["passedTo"] |= set(entry["passedTo"])
            held["clients"] |= clients
    return {key: {"passedTo": sorted(value["passedTo"]), "clients": sorted(value["clients"])}
            for key, value in sorted(found.items())}


# --------------------------------------------------------------------------- #
# botocore: which members of the request name a role
# --------------------------------------------------------------------------- #
def _documentation(member: dict, shape: dict) -> str:
    text = member.get("documentation") or shape.get("documentation") or ""
    return re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", text))


def _is_role_member(name: str, model: dict, shape_name: str) -> bool:
    return bool(ROLE_MEMBER_RE.search(name)) and _leaf(model, shape_name) is not None


def _leaf(model: dict, shape_name: str) -> dict | None:
    """The string shape a member holds itself, as each element of a list or each value of a map; None
    when it holds anything else, or an enum, which names no role."""
    shape = model["shapes"][shape_name]
    if shape["type"] == "list":
        shape = model["shapes"][shape["member"]["shape"]]
    elif shape["type"] == "map":
        shape = model["shapes"][shape["value"]["shape"]]
    return shape if shape["type"] == "string" and "enum" not in shape else None


def _step(shape: dict) -> str:
    """The path step into a list's elements or a map's values, and nothing for any other shape."""
    if shape["type"] == "list":
        return "[" + shape["member"].get("locationName", "") + "]"
    return "{}" if shape["type"] == "map" else ""


def _key_step(model: dict, shape_name: str, key: str) -> str | None:
    """The path step into the value of one key of a map, `{KEY}`; None for a shape that is no map, or a key its key
    enum does not list. A Query request sends a map as `entry.N.key` and `entry.N.value` pairs, which PassedRoles
    matches by the key, so a map the Query protocol flattens or names otherwise is none it reads."""
    shape = model["shapes"][shape_name]
    if shape["type"] != "map":
        return None
    renamed = (shape["key"].get("locationName", "key"), shape["value"].get("locationName", "value")) != ("key", "value")
    if {"query", "ec2"} & protocols(model) and (shape.get("flattened") or renamed):
        return None
    keys = model["shapes"][shape["key"]["shape"]].get("enum")
    return None if keys is not None and key not in keys else "{" + key + "}"


def _takes_name(name: str, member: dict, model: dict) -> bool:
    """Whether the member takes a role by name: it is named for one, or its documentation says it takes
    one, unless its pattern only admits an ARN."""
    shape = _leaf(model, member["shape"])
    if shape is None:
        # A JSON value holding a document names its roles by its keys, which say whether they take a name.
        return False
    if shape.get("pattern", "").lstrip("^").startswith("arn:"):
        return False
    return bool(ROLE_NAME_MEMBER_RE.search(name) or BY_NAME_DOC_RE.search(_documentation(member, shape)))


def protocols(model: dict) -> set[str]:
    """The protocols the model's requests come in."""
    metadata = model["metadata"]
    return set(metadata.get("protocols") or [metadata.get("protocol")])


def readable(model: dict) -> bool:
    """Whether the model's requests come as form parameters or a JSON, CBOR or XML body."""
    return bool(READ_PROTOCOLS & protocols(model))


def serialized_name(name: str, member: dict, model: dict) -> str:
    """The name the member goes by on the wire: EC2's Query names are capitalized, and give way to a
    `queryName`; everything else goes by its `locationName`."""
    if "ec2" in protocols(model):
        if "queryName" in member:
            return member["queryName"]
        location = member.get("locationName", name)
        return location[:1].upper() + location[1:]
    return member.get("locationName", name)


def role_members(model: dict, operation: str, named: frozenset[str] = frozenset(),
                 vendored: dict[tuple[str, str], tuple[str, ...]] | None = None) -> dict[str, bool]:
    """The members of the operation's request the rule reads, as vendored paths, each with whether
    it takes a role by name: those it names, those `named` names, and those a vendored role source says name a role
    (`vendored`, by the structure holding each and its name, with each key of the map whose value names one, "" for a
    member naming one itself). An XML body is read by the elements botocore names, a list's elements by
    the name of its member or as `member`, so a role member reached through a map, a flattened list or a list of
    lists, which do not nest as these paths do, fails rather than being read wrong."""
    vendored = vendored or {}
    spec = model["operations"].get(operation)
    if spec is None or "input" not in spec or not readable(model):
        return {}
    root = model["shapes"][spec["input"]["shape"]]
    payload = root.get("payload")
    spoken = protocols(model)
    xml = "rest-xml" in spoken
    # A REST JSON model's body member is also read by its botocore name where its wire name differs: Floci serves API
    # Gateway v2 over JSON 1.1 too ("AmazonApiGatewayV2."), whose bodies name members as botocore does
    # (CredentialsArn for credentialsArn), and its handler takes either spelling as the same member.
    by_member_name = "rest-json" in spoken
    found: dict[str, bool] = {}

    def unnested(shape: dict) -> bool:
        return xml and (shape["type"] == "map" or (shape["type"] == "list" and bool(shape.get("flattened"))))

    def walk(shape_name: str, prefixes: tuple[str, ...], top: bool, seen: frozenset, through: bool) -> None:
        if shape_name in seen:
            return
        shape = model["shapes"][shape_name]
        seen = seen | {shape_name}
        if shape["type"] in ("list", "map"):
            nested = shape["member" if shape["type"] == "list" else "value"]["shape"]
            walk(nested, tuple(prefix + _step(shape) for prefix in prefixes), False, seen,
                 through or unnested(shape) or xml and model["shapes"][nested]["type"] == "list")
        elif shape["type"] == "structure":
            for name, member in shape.get("members", {}).items():
                if top and member.get("location") not in BODY_LOCATIONS:
                    continue
                serialized = serialized_name(name, member, model)
                spellings = (serialized, name) if by_member_name and name != serialized else (serialized,)
                paths = tuple(dict.fromkeys(f"{prefix}.{spelling}" if prefix else spelling
                                            for prefix in prefixes for spelling in spellings))
                keys = vendored.get((shape_name, name), ())
                if keys or _is_role_member(name, model, member["shape"]) or (
                        serialized in named and _leaf(model, member["shape"]) is not None):
                    if through or unnested(model["shapes"][member["shape"]]):
                        raise ValueError(f"{operation}'s {paths[0]} reaches the elements of a map, a flattened list "
                                         "or a list of lists, which PassedRoles does not read in an XML body")
                    for key in keys or ("",):
                        step = (_key_step(model, member["shape"], key) if key
                                else _step(model["shapes"][member["shape"]]))
                        # A JSON value (a botocore document) holds a document whose keys a source reads, as a
                        # string does.
                        if keys and (step is None or _leaf(model, member["shape"]) is None
                                     and not model["shapes"][member["shape"]].get("document")):
                            raise ValueError(f"{operation}'s {paths[0]} is not the string or map of strings with the "
                                             f"key {key!r} its vendored role source (ROLE_SOURCES) names")
                        by_name = _takes_name(name, member, model)
                        for path in paths:
                            leaf = path + step
                            found[leaf] = found.get(leaf, False) or by_name
                else:
                    walk(member["shape"], paths, False, seen, through)

    if payload is not None:
        member = root["members"][payload]
        walk(member["shape"], ("",), False, frozenset(), False)
    else:
        walk(spec["input"]["shape"], ("",), True, frozenset(), False)
    return found


def located_roles(model: dict, operation: str) -> dict[str, tuple[str, bool]]:
    """The members of the operation's request the rule reads that a REST request carries outside its body, by name, each with
    where (`LOCATED`) and whether it takes a role by name: DataZone's AssociateEnvironmentRole names its
    `environmentRoleArn` in the path, Device Advisor's GetEndpoint its `deviceRoleArn` in the query."""
    spec = model["operations"].get(operation)
    if spec is None or "input" not in spec or not {"rest-json", "rest-xml"} & protocols(model):
        return {}
    found = {}
    for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
        if member.get("location") in LOCATED and model["shapes"][member["shape"]]["type"] == "string" \
                and _is_role_member(name, model, member["shape"]):
            found[name] = (LOCATED[member["location"]] % member.get("locationName", name),
                           _takes_name(name, member, model))
    return found


# A role name, as IAM's roleNameType gives it: "[\w+=,.@-]+", from 1 to 64 characters.
ROLE_NAME_RE = re.compile(r"[\w+=,.@-]{1,64}")
PATH_STEP_RE = re.compile(r"^(?P<name>[A-Za-z][A-Za-z0-9_]*)(?P<into>(?:\[[A-Za-z0-9_]*\]|\{[A-Za-z0-9_]*\})*)$")
# One step into a list's elements or a map's values, of those `PATH_STEP_RE` matches after a member's name.
INTO_RE = re.compile(r"\[(?P<list>[A-Za-z0-9_]*)\]|\{(?P<key>[A-Za-z0-9_]*)\}")


def _walk(model: dict, operation: str, path: str) -> tuple[str, str, dict] | None:
    """The structure shape holding the member `path` ends at, that member's name, and the shape it holds past the
    path's last step; None for a path the operation's request does not have, a `{KEY}` step naming a key the map's
    key enum does not list."""
    spec = model["operations"].get(operation)
    if spec is None or "input" not in spec or not readable(model):
        return None
    owner = spec["input"]["shape"]
    shape = model["shapes"][owner]
    walked = None
    for step in path.split("."):
        match = PATH_STEP_RE.match(step)
        if match is None or shape["type"] != "structure":
            return None
        found = [(name, member) for name, member in shape.get("members", {}).items()
                 if serialized_name(name, member, model) == match["name"]]
        if not found:
            return None
        name, member = found[0]
        walked = (owner, name)
        owner = member["shape"]
        shape = model["shapes"][owner]
        for into in INTO_RE.finditer(match["into"]):
            if into["list"] is not None:
                if shape["type"] != "list":
                    return None
                owner = shape["member"]["shape"]
            else:
                if shape["type"] != "map":
                    return None
                keys = model["shapes"][shape["key"]["shape"]].get("enum")
                if into["key"] and keys is not None and into["key"] not in keys:
                    return None
                owner = shape["value"]["shape"]
            shape = model["shapes"][owner]
    return None if walked is None else (*walked, shape)


@functools.cache
def _role_document(namespace: str) -> dict:
    """The namespace's vendored role source (`ROLE_SOURCES`); empty for a namespace it is not granted."""
    path = ROLE_SOURCES.get(namespace)
    return {} if path is None else json.loads(path.read_text(encoding="utf-8"))


def _role_source(namespace: str) -> tuple[dict, ...]:
    """The members the namespace's vendored role source (`ROLE_SOURCES`) gives; none for a namespace it is not
    granted."""
    return tuple(_role_document(namespace).get("members", ()))


def preview_services(namespace: str) -> frozenset[str]:
    """The services the namespace's vendored role source says serve its preview environment at an endpoint of their own
    (`previews`): RDS's "To create an instance in the Database Preview Environment using the RDS API or the AWS CLI,
    use the following endpoint. rds-preview.us-east-2.amazonaws.com". A role the reference passes to one goes there
    only from that endpoint, which Floci does not serve."""
    return frozenset(entry["service"] for entry in _role_document(namespace).get("previews", ()))


def vendored_role_names(namespace: str, client: str) -> frozenset[str]:
    """The member names the namespace's vendored role source says take a role in the SDK client's requests, where the
    rule's names do not reach: API Gateway's `credentials`, "To specify an IAM Role for API Gateway to assume, use
    the role's Amazon Resource Name (ARN)". An older API version (`<client>@<apiVersion>`) is its client's."""
    return frozenset(entry["member"] for entry in _role_document(namespace).get("roleMembers", ())
                     if entry["model"] == client_of(client))


def vendored_named_roles(namespace: str, model: dict, operation: str) -> dict[tuple[str, str], tuple[str, ...]]:
    """The members the namespace's vendored role source says name a role the rule does not read (`namesRole`), an
    instance profile whose role is the one passed (`namesInstanceProfile`), or a task definition whose roles are the
    ones passed (`namesTaskDefinition`), by the structure holding each in the operation's request, the request's own
    by its input shape, each with the key of the map whose value names the role, "" for a member naming one itself: a
    Cognito user pool's `SnsCallerArn`, "the ARN of the IAM role in your AWS account that Amazon Cognito will use to
    send SMS messages", or a provisioned product's `ProvisionedProductProperties` for "The LAUNCH_ROLE key accepts
    role ARNs"."""
    spec = model["operations"].get(operation) or {}
    found = {}
    for entry in _role_source(namespace):
        if not (entry.get("namesRole") or entry.get("namesInstanceProfile") or entry.get("namesTaskDefinition")
                or entry.get("namesInstance") or entry.get("namesRunbook")):
            continue
        if "operation" in entry:
            if entry["operation"] != operation or "input" not in spec:
                continue
            holder = spec["input"]["shape"]
        else:
            holder = entry["type"]
        found[(holder, entry["member"])] = tuple(dict.fromkeys(found.get((holder, entry["member"]), ())
                                                               + (entry.get("key", ""),)))
    return found


def launch_template_members(namespace: str, model: dict, operation: str) -> dict[str, dict]:
    """The members of the operation's request the namespace's vendored role source says name a launch template
    (`namesLaunchTemplate`), whose instance profile's roles are the ones passed, each with the keys of the structure
    naming one (`launchTemplate`): its id, its name and its version, as Auto Scaling's LaunchTemplateSpecification gives
    them, and the request's member naming the resource what the structure leaves out is taken from (`appliedTo`), as a
    refresh's desired configuration names "a new version of the current launch template" of its group."""
    document = _role_document(namespace)
    spec = model["operations"].get(operation) or {}
    if "input" not in spec or not readable(model):
        return {}
    request = spec["input"]["shape"]
    wanted = {(request if "operation" in entry else entry["type"], entry["member"]): entry
              for entry in document.get("members", ())
              if entry.get("namesLaunchTemplate") and entry.get("operation", operation) == operation}
    if not wanted:
        return {}
    template = document["launchTemplate"]
    keys = {role: template[role] for role in ("id", "name", "version")}
    found: dict[str, dict] = {}

    def walk(shape_name: str, prefix: str, seen: frozenset) -> None:
        shape = model["shapes"][shape_name]
        if shape_name in seen or shape["type"] not in ("list", "structure"):
            return
        seen = seen | {shape_name}
        if shape["type"] == "list":
            walk(shape["member"]["shape"], prefix + _step(shape), seen)
            return
        for name, member in shape.get("members", {}).items():
            serialized = serialized_name(name, member, model)
            path = f"{prefix}.{serialized}" if prefix else serialized
            entry = wanted.get((shape_name, name))
            if entry is None:
                walk(member["shape"], path, seen)
                continue
            held = model["shapes"][member["shape"]]
            strings = {serialized_name(key, value, model) for key, value in held.get("members", {}).items()
                       if model["shapes"][value["shape"]]["type"] == "string"}
            if held["type"] != "structure" or not set(keys.values()) <= strings:
                raise ValueError(f"{operation}'s {path} is not the structure of {sorted(keys.values())} its vendored "
                                 f"role source (ROLE_SOURCES) names")
            field = dict(keys)
            if "appliedTo" in entry:
                applied = model["shapes"][request]["members"].get(entry["appliedTo"])
                if applied is None or model["shapes"][applied["shape"]]["type"] != "string":
                    raise ValueError(f"{operation}'s {path} takes what it leaves out from the resource "
                                     f"{entry['appliedTo']} names, which is no string member of the request")
                field["appliedTo"] = serialized_name(entry["appliedTo"], applied, model)
            found[path] = {"launchTemplate": field}

    walk(request, "", frozenset())
    return found


def checked_operations(upstream: dict[str, dict]) -> dict[str, dict]:
    """The reference's operations, with those a namespace's vendored role source names as checking iam:PassRole for
    what a kind of member names (`checks`), and the services the roles of those members go to (`passedToService`): Auto
    Scaling's guide's "When a user calls the CreateAutoScalingGroup , UpdateAutoScalingGroup , or StartInstanceRefresh
    APIs, Amazon EC2 Auto Scaling checks their permissions against the version of the launch template", whose instance
    profile's roles go to ec2, where the reference passes UpdateAutoScalingGroup's roles to autoscaling alone and does
    not list StartInstanceRefresh. An operation the reference does not list is listed for the SDK clients of the
    namespace's others."""
    found = {operation: {"passedTo": list(entry["passedTo"]), "clients": list(entry["clients"])}
             for operation, entry in upstream.items()}
    for namespace in sorted(ROLE_SOURCES):
        document = _role_document(namespace)
        for check in document.get("checks", ()):
            services = {service.removesuffix(SERVICE_SUFFIX) for member in document.get("members", ())
                        if member.get(check["reads"]) for service in member.get("passedToService", ())}
            if not services:
                raise ValueError(f"{namespace}'s vendored role source names operations checking iam:PassRole for "
                                 f"what its {check['reads']} members name, but gives those members no service")
            clients = sorted({client for operation, entry in found.items() if namespace_of(operation) == namespace
                              for client in entry["clients"]})
            for name in check["operations"]:
                entry = found.setdefault(f"{namespace}:{name}", {"passedTo": [], "clients": clients})
                entry["passedTo"] = sorted(set(entry["passedTo"]) | services)
    return dict(sorted(found.items()))


def vendored_unless(operation: str, path: str, models: dict[str, dict]) -> list[str]:
    """The other members of the request whose naming anything leaves the member at `path` naming nothing, by the
    namespace's vendored role source (`unless`), as a launch configuration made from an instance (`InstanceId`) takes
    the instance's profile unless it names one (`IamInstanceProfile`). Both are the request's own members, and the
    others go by the names they have on the wire."""
    entry = vendored_role(operation, path, models) or {}
    if "unless" not in entry:
        return []
    name = operation.split(":", 1)[1]
    found: set[str] = set()
    for model in models.values():
        if name not in model["operations"]:
            continue
        spec = model["operations"][name].get("input") or {}
        held = model["shapes"].get(spec.get("shape"), {}).get("members", {})
        if PATH_STEP_RE.fullmatch(path) is None or not set(entry["unless"]) <= set(held):
            raise ValueError(f"{operation}: the role at {path} names nothing unless {entry['unless']} is absent, but "
                             f"only a member of the request itself is read so, beside another")
        found |= {serialized_name(other, held[other], model) for other in entry["unless"]}
    return sorted(found)


def patch_role_members(namespace: str, client: str, model: dict, operation: str,
                       named: frozenset[str]) -> dict[str, bool]:
    """The patch operations of an update that change a role member of the resource it updates, where the namespace's
    vendored role source says a patch operation names the property it changes by its path ("the path for this
    property is /name"): `patchOperations[path=/credentials].value` for UpdateIntegration, whose Integration's
    credentials name a role. A top-level member of the operation's output shape names a role by the rule's names or
    the vendored ones. An older API version (`<client>@<apiVersion>`) is its client's."""
    patch = _role_document(namespace).get("patchPath")
    spec = model["operations"].get(operation)
    if patch is None or patch["model"] != client_of(client) or spec is None or "output" not in spec:
        return {}
    request = model["shapes"][spec["input"]["shape"]]["members"]
    operations = request.get("patchOperations")
    if operations is None:
        return {}
    element = model["shapes"][model["shapes"][operations["shape"]]["member"]["shape"]]
    if not {"path", "value"} <= set(element.get("members", {})):
        return {}
    found = {}
    for name, member in model["shapes"][spec["output"]["shape"]].get("members", {}).items():
        serialized = member.get("locationName", name)
        if model["shapes"][member["shape"]]["type"] == "string" and (
                _is_role_member(name, model, member["shape"]) or serialized in named):
            found[f"patchOperations[path=/{serialized}].value"] = False
    return found


def document_members(namespace: str, client: str, model: dict, operation: str) -> dict[str, dict]:
    """The members of the operation's request the namespace's vendored role source says hold an OpenAPI definition,
    each with where the definition names a role: the extensions an Operation object or a security scheme carries,
    each with its property naming one, and the extension standing for the ANY method's Operation object. A member
    that is the request's payload is the request's whole body (`payload`). An older API version
    (`<client>@<apiVersion>`) is its client's."""
    document = _role_document(namespace)
    spec = model["operations"].get(operation)
    if spec is None or "input" not in spec:
        return {}
    request = model["shapes"][spec["input"]["shape"]]
    found = {}
    for entry in document.get("documents", ()):
        if entry["model"] != client_of(client) or entry["operation"] != operation:
            continue
        members = [(name, member) for name, member in request.get("members", {}).items()
                   if member.get("locationName", name) == entry["member"] or name == entry["member"]]
        if len(members) != 1:
            raise ValueError(f"{namespace}:{operation}: the vendored role source names its {entry['member']}, "
                             f"which its request does not have")
        name, member = members[0]
        openapi: dict = {"operation": {}, "securityScheme": {}}
        for extension in document.get("extensions", ()):
            openapi[extension["on"]][extension["extension"]] = extension["member"]
        openapi["anyMethod"] = document["anyMethod"]["extension"]
        field = {"openApi": openapi}
        if request.get("payload") == name:
            field["payload"] = True
            found[member.get("locationName", name)] = field
            continue
        # Each spelling a JSON body names it by, as role_members reads a REST JSON model's members.
        for spelling in dict.fromkeys((member.get("locationName", name), name)):
            found[spelling] = field
    return found


# A step of a pipeline configuration's parameter standing for any name: `<secret-name>` in
# `aws.secrets.<secret-name>.sts_role_arn`.
PIPELINE_ANY_STEP_RE = re.compile(r"^<[^<>]+>$")
PIPELINE_STEP_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*$")
# The sections of a pipeline configuration whose parameters PassedRoles reads a role from, and the key of the table's
# field giving those parameters for each.
PIPELINE_SECTIONS = {"source": "sourceRoles", "extension": "extensionRoles"}


def pipeline_members(namespace: str, model: dict, operation: str, passed_to: list[str]) -> dict[str, dict]:
    """The member of the operation's request the namespace's vendored role source says holds a pipeline configuration,
    as the path to the member of its type holding the configuration itself, with where that configuration names roles
    and the service each goes to (`pipeline`): the parameters of its source and of its extension that name one
    (`sourceRoles`, `extensionRoles`, a step standing for any name read as each value of a map), the service each source
    type's source role is for (`sources`), the one for a source type no use case names where a use case stands for
    others it does not name ("and so on", `otherSources`), the source types whose use case has no source role
    (`withoutRole`), and the service the roles also go to when the configuration has a lookup processor or a
    conditional route, with the keys naming each (`also`). Each service is one of `passed_to`, the services the
    reference passes the operation's roles to."""
    document = _role_document(namespace)
    entries = [entry for entry in document.get("pipelines", ()) if entry["operation"] == operation]
    if not entries or operation not in model["operations"]:
        return {}
    configuration = document["configuration"]
    path = f"{entries[0]['member']}.{configuration['member']}"
    walked = _walk(model, operation, path)
    if walked is None or walked[0] != configuration["type"] or walked[2]["type"] != "string":
        raise ValueError(f"{namespace}:{operation}: the vendored role source says {path} holds a pipeline "
                         f"configuration, which its request does not have as the string of a {configuration['type']}")

    def service(principals: list[str], said: str) -> str:
        chosen = [principal.removesuffix(SERVICE_SUFFIX) for principal in principals]
        if len(chosen) != 1 or chosen[0] not in passed_to:
            raise ValueError(f"{namespace}:{operation}: {said} is for {principals}, not one of {passed_to} the "
                             f"reference passes its roles to")
        return chosen[0]

    pipeline: dict = {}
    for parameter in document["roleParameters"]:
        key = PIPELINE_SECTIONS.get(parameter["under"])
        steps: list[str] = []
        for step in parameter["parameter"].split("."):
            if PIPELINE_ANY_STEP_RE.match(step) and steps and not steps[-1].endswith("{}"):
                steps[-1] += "{}"
            elif PIPELINE_STEP_RE.match(step):
                steps.append(step)
            else:
                steps = []
                break
        if key is None or not steps or steps[-1].endswith("{}"):
            raise ValueError(f"{namespace}:{operation}: {parameter['page']} names a role in a pipeline "
                             f"configuration's {parameter['under']} at {parameter['parameter']}, which PassedRoles "
                             f"does not read")
        read = pipeline.setdefault(key, [])
        if ".".join(steps) not in read:
            read.append(".".join(steps))
    sources: dict[str, str] = {}
    other = None
    without: set[str] = set()
    for use in document["sources"]:
        if "trustedBy" not in use:
            without.update(use["sourceTypes"])
            continue
        chosen = service(use["trustedBy"], f"the source role of {use['useCase']}")
        for source_type in use["sourceTypes"]:
            if sources.setdefault(source_type, chosen) != chosen:
                raise ValueError(f"{namespace}:{operation}: the source role of {source_type} is for "
                                 f"{sources[source_type]} and {chosen}")
        if use.get("andSoOn"):
            if other not in (None, chosen):
                raise ValueError(f"{namespace}:{operation}: the use cases standing for source types they do not name "
                                 f"give their source roles to {other} and {chosen}")
            other = chosen
    if without & set(sources):
        raise ValueError(f"{namespace}:{operation}: the source types {sorted(without & set(sources))} have a source "
                         f"role in one use case and none in another")
    pipeline["sources"] = dict(sorted(sources.items()))
    if other is not None:
        pipeline["otherSources"] = other
    if without:
        pipeline["withoutRole"] = sorted(without)
    also = document["also"]
    pipeline["also"] = {"passedTo": service(also["passedToService"], also["text"]),
                        "processor": also["processor"], "routeKey": also["routeKey"]}
    return {path: {"pipeline": pipeline}}


def _pipeline_problems(pipeline: object, passed_to: list[str]) -> list[str]:
    """Where a pipeline configuration's field (`pipeline_members`) is unusable: a field it does not have, a parameter
    that is no member path, or a service the reference does not pass the operation's roles to."""
    if not isinstance(pipeline, dict):
        return ["its pipeline configuration's field is not an object"]
    problems = []
    if set(pipeline) - {"sourceRoles", "extensionRoles", "sources", "otherSources", "withoutRole", "also"}:
        problems.append("its pipeline configuration carries an unknown field")
    for key in PIPELINE_SECTIONS.values():
        paths = pipeline.get(key, [])
        if not isinstance(paths, list) or not all(isinstance(p, str) and MEMBER_PATH_RE.match(p) for p in paths):
            problems.append(f"its pipeline configuration's {key} are not member paths")
    sources = pipeline.get("sources")
    also = pipeline.get("also")
    if not isinstance(sources, dict) or not isinstance(also, dict):
        return problems + ["its pipeline configuration gives no sources or no also"]
    named = list(sources.values()) + [pipeline.get("otherSources"), also.get("passedTo")]
    problems += [f"its pipeline configuration passes a role to {service}, which the reference does not name"
                 for service in named if service is not None and service not in passed_to]
    if not isinstance(also.get("processor"), str) or not isinstance(also.get("routeKey"), str):
        problems.append("its pipeline configuration's also names no processor or no route key")
    return problems


def vendored_role(operation: str, path: str, models: dict[str, dict]) -> dict | None:
    """What the namespace's vendored role source (`ROLE_SOURCES`) gives for the member at `path`, the member given by
    its operation when it is the request's own and by the botocore type holding it otherwise; None for a member the
    source does not give."""
    name = operation.split(":", 1)[1]
    own = PATH_STEP_RE.match(path) is not None
    for model in models.values():
        walked = _walk(model, name, path)
        if walked is None:
            continue
        owner, member, _shape = walked
        for entry in _role_source(namespace_of(operation)):
            if entry["member"] == member and (entry.get("operation") == name if own else entry.get("type") == owner) \
                    and ("key" not in entry or path.endswith("{" + entry["key"] + "}")):
                return entry
    return None


def reads_runbook(operations: dict[str, dict]) -> bool:
    """Whether an operation reads a runbook a member names."""
    return any("runbook" in role for entry in operations.values() for role in entry.get("roles", ()))


def owned_runbooks(operations: dict[str, dict]) -> dict[str, str]:
    """The Automation runbooks AWS owns, each with the parameter naming the role it runs with, as the vendored role
    sources give them (`ownedRunbooks`), where an operation reads a runbook; none where no operation does."""
    if not reads_runbook(operations):
        return {}
    found: dict[str, str] = {}
    for namespace in sorted(ROLE_SOURCES):
        for runbook in _role_document(namespace).get("ownedRunbooks", {}).get("runbooks", ()):
            name, parameter = runbook["runbook"], runbook["parameter"]
            if found.get(name, parameter) != parameter:
                raise ValueError(f"the role sources name both {found[name]} and {parameter} as {name}'s role")
            found[name] = parameter
    return dict(sorted(found.items()))


def runbook_variables(operations: dict[str, dict]) -> dict[str, str]:
    """The Automation system variables a runbook names the account and the partition it runs in by, as the vendored
    role sources give them (`runbookVariables`), where an operation reads a runbook; none where no operation does."""
    if not reads_runbook(operations):
        return {}
    found: dict[str, str] = {}
    for namespace in sorted(ROLE_SOURCES):
        for given in _role_document(namespace).get("runbookVariables", {}).get("variables", ()):
            value, variable = given["value"], given["variable"]
            if found.get(value, variable) != variable:
                raise ValueError(f"the role sources name both {found[value]} and {variable} as the {value}")
            found[value] = variable
    return dict(sorted(found.items()))


def runbook_keys(operation: str, path: str, models: dict[str, dict], runbook: dict) -> dict:
    """The members beside the one at `path` naming a runbook that the vendored source gives its version and parameters
    in, and the path in a parameter's value to the values it gives (`values`), as the botocore type holding them has
    them: a string version, and a map of parameters whose value, or what `values` walks to in it, is a list of
    strings (an automation's `Parameters`, a remediation's `Parameters{}.StaticValue.Values`)."""
    name = operation.split(":", 1)[1]
    for model in models.values():
        walked = _walk(model, name, path)
        if walked is None:
            continue
        holder = model["shapes"][walked[0]].get("members", {})
        version = holder.get(runbook["version"])
        parameters = holder.get(runbook["parameters"])
        shape = model["shapes"][parameters["shape"]] if parameters is not None else {}
        value = model["shapes"][shape["value"]["shape"]] if shape.get("type") == "map" else None
        for step in runbook["values"].split(".") if runbook.get("values") else []:
            member = value.get("members", {}).get(step) if value is not None and value["type"] == "structure" else None
            value = model["shapes"][member["shape"]] if member is not None else None
        if (version is None or model["shapes"][version["shape"]]["type"] != "string" or value is None
                or value["type"] != "list" or model["shapes"][value["member"]["shape"]]["type"] != "string"):
            raise ValueError(f"{operation}: the runbook {path} names has no {runbook['version']} string beside it, or "
                             f"no {runbook['parameters']} map whose values give strings")
        return {key: runbook[key] for key in ("version", "parameters", "values") if key in runbook}
    raise ValueError(f"{operation}: no model has {path}, which names a runbook")


def _held_steps(model: dict, operation: str, path: str) -> list[tuple[str, str]]:
    """The botocore type and member of each member `path` steps through before its last: those holding it."""
    steps = path.split(".")
    held = []
    for index in range(len(steps) - 1):
        match = PATH_STEP_RE.match(steps[index])
        walked = None if match is None else _walk(model, operation, ".".join(steps[:index] + [match["name"]]))
        if walked is None:
            break
        held.append(walked[:2])
    return held


def vendored_holder(operation: str, path: str, models: dict[str, dict]) -> dict | None:
    """The vendored role source's entry (`ROLE_SOURCES`) saying a member holding the one at `path`, by the botocore
    type holding it, holds no role the request passes (`passesNone`), as QuickSight's API reference says the
    `AlternateDataSourceParameters` of a data source's credentials are an allow list the request's own parameters
    are compared with; None where no holder has one."""
    name = operation.split(":", 1)[1]
    for model in models.values():
        for owner, member in _held_steps(model, name, path):
            for entry in _role_source(namespace_of(operation)):
                if entry.get("passesNone") and entry.get("type") == owner and entry["member"] == member:
                    return entry
    return None


# A member named for a role anywhere in its name, as OpenSearch's `iamRoleForIdentityCenterApplicationArn` is.
ROLE_NAMED_RE = re.compile(r"role", re.IGNORECASE)
# Documentation saying a member takes an IAM role's ARN, whatever it is named: "The ARN of the IAM role that grants
# CloudWatch Logs permission to import".
ROLE_ARN_DOC_RE = re.compile(r"\b(?:ARN|Amazon Resource Name(?: \(ARN\))?) of (?:the|an|a) (?:[\w-]+ ){0,3}?"
                             r"(?:IAM|AWS Identity and Access Management(?: \(IAM\))?) (?:[\w-]+ )?role\b"
                             r"|\b(?:IAM )?role ARN\b", re.IGNORECASE)


def role_named_members(model: dict, operation: str) -> list[str]:
    """The paths of the request's members that may name a role the rule does not read: each holding a string without
    an enum, or strings, named for a role anywhere in its name or documented as taking an IAM role's ARN, and each list
    of patch operations (structures with a `path` and a `value`), whose values are what their paths name."""
    spec = model["operations"].get(operation)
    if spec is None or "input" not in spec or not readable(model):
        return []
    found: list[str] = []

    def walk(shape_name: str, prefix: str, seen: frozenset) -> None:
        shape = model["shapes"][shape_name]
        if shape_name in seen or shape["type"] != "structure":
            return
        for name, member in shape.get("members", {}).items():
            serialized = serialized_name(name, member, model)
            path = f"{prefix}.{serialized}" if prefix else serialized
            target_name = member["shape"]
            target = model["shapes"][target_name]
            while target["type"] in ("list", "map"):
                held = model["shapes"][target["member" if target["type"] == "list" else "value"]["shape"]]
                if target["type"] == "list" and held["type"] == "structure" \
                        and {"path", "value"} <= {key.lower() for key in held.get("members", {})}:
                    found.append(path + "[]")
                path += "[]" if target["type"] == "list" else "{}"
                target_name = target["member" if target["type"] == "list" else "value"]["shape"]
                target = model["shapes"][target_name]
            if target["type"] == "structure":
                walk(target_name, path, seen | {shape_name})
            elif target["type"] == "string" and "enum" not in target and (
                    ROLE_NAMED_RE.search(name)
                    or ROLE_ARN_DOC_RE.search(_documentation(member, model["shapes"][member["shape"]]))):
                found.append(path)

    walk(spec["input"]["shape"], "", frozenset())
    return found


def vendored_document(operation: str, path: str, models: dict[str, dict]) -> dict[str, bool]:
    """The keys of the JSON document the member at `path` holds that name a role, by the namespace's vendored role
    source (`document`), each with whether it takes the role by name, as a key named for a role's name does: a
    launch constraint's `Parameters` names its launch role by `RoleArn` or by `LocalRoleName`, and a Marketplace
    change's details by `DeliveryOptions[].Details.AmiDeliveryOptionDetails.AmiSource.AccessRoleArn`. The member is the
    request's own, or one of the botocore type holding it, as vendored_role finds it. Empty for a member naming a role
    itself, which a member holding a document cannot be, so the member must be a string or a JSON value (a botocore
    document)."""
    name = operation.split(":", 1)[1]
    own = PATH_STEP_RE.match(path) is not None
    found: dict[str, bool] = {}
    for model in models.values():
        walked = _walk(model, name, path)
        if walked is None:
            continue
        owner, member, shape = walked
        for entry in _role_source(namespace_of(operation)):
            if (entry["member"] != member or "document" not in entry
                    or (entry.get("operation") != name if own else entry.get("type") != owner)):
                continue
            if (shape.get("type") != "string" and not shape.get("document")) or not member_path(entry["document"]):
                raise ValueError(f"{operation}: the role at {path} is read from the document it holds by "
                                 f"{entry['document']!r}, but only a string or a JSON value holds a document, read by "
                                 f"a member path")
            found[entry["document"]] = bool(ROLE_NAME_MEMBER_RE.search(entry["document"]))
    return dict(sorted(found.items()))


def vendored_document_yaml_when(operation: str, path: str, models: dict[str, dict]) -> dict[str, list[str]]:
    """The values another member of the request must hold for the document the member at `path` holds to be read as
    YAML, by the namespace's vendored role source (`documentYamlWhen`), as an SSM document's content is in the format
    its `DocumentFormat` names; empty for a document read as JSON alone. The other member is a string member of the
    request itself, by the name it has on the wire."""
    name = operation.split(":", 1)[1]
    found: dict[str, set[str]] = {}
    for model in models.values():
        walked = _walk(model, name, path)
        if walked is None:
            continue
        _owner, member, _shape = walked
        for entry in _role_source(namespace_of(operation)):
            if entry["member"] != member or entry.get("operation") != name or "documentYamlWhen" not in entry:
                continue
            spec = model["operations"][name].get("input") or {}
            held = model["shapes"].get(spec.get("shape"), {}).get("members", {})
            for other, value in entry["documentYamlWhen"].items():
                if PATH_STEP_RE.fullmatch(path) is None or other not in held \
                        or model["shapes"][held[other]["shape"]]["type"] != "string":
                    raise ValueError(f"{operation}: the document at {path} is read as YAML when {other} holds "
                                     f"{value!r}, but only a string member of the request itself says so, for a "
                                     f"member of its own")
                found.setdefault(serialized_name(other, held[other], model), set()).add(value)
    return {other: sorted(values) for other, values in sorted(found.items())}


def member_path(path: str) -> bool:
    """Whether `path` is a path of members, each step one PATH_STEP_RE takes: `RoleArn`, or
    `DeliveryOptions[].Details.AmiDeliveryOptionDetails.AmiSource.AccessRoleArn`."""
    return all(PATH_STEP_RE.fullmatch(step) for step in path.split("."))


def vendored_when(operation: str, path: str, models: dict[str, dict]) -> dict[str, list[str]]:
    """The values another member of the request must hold for the member at `path` to name a role, by the namespace's
    vendored role source (`when`), each entry giving one, as SetTopicAttributes' `AttributeValue` names a role when its
    `AttributeName` is one of the delivery status roles; empty for a member read whatever the request holds. Both are
    the request's own members, and the other one goes by the name it has on the wire, unless the entry reads the other
    one from the resource a member of the request names (`heldBy`, see `vendored_held_by`), as an update of a launch
    constraint goes by the constraint's Type, by the name its API gives it. For a member an entry gives by the type
    holding it, the other member is a string member of that type, read beside it in each structure of the type the
    request holds, as an option setting's `Value` names a role where its `Name` is IAM_ROLE_ARN; the member is then the
    path's last step, a member of its own rather than a list's elements or a map's values, so the structure holding
    each value is the one the path reaches before it. PassedRoles reads the member while every member the result
    names holds one of its values, so entries reading it beside more than one other member, or one of them reading it
    whatever the request holds, are refused rather than read as narrower."""
    name = operation.split(":", 1)[1]
    found: dict[str, set[str]] = {}
    always = False
    for model in models.values():
        walked = _walk(model, name, path)
        if walked is None:
            continue
        owner, member, _shape = walked
        own = PATH_STEP_RE.fullmatch(path) is not None
        for entry in _role_source(namespace_of(operation)):
            if entry["member"] != member or (entry.get("operation") != name if own or "operation" in entry
                                             else entry.get("type") != owner):
                continue
            if "when" not in entry:
                always = True
                continue
            if "rest-xml" in protocols(model):
                raise ValueError(f"{operation}: the role at {path} is read beside another member, which PassedRoles "
                                 f"does not do in an XML body")
            if "type" in entry:
                held = model["shapes"][owner].get("members", {})
                last = PATH_STEP_RE.fullmatch(path.rsplit(".", 1)[-1])
                for other, value in entry["when"].items():
                    if last is None or last["into"] or other not in held \
                            or model["shapes"][held[other]["shape"]]["type"] != "string":
                        raise ValueError(f"{operation}: the role at {path} is read when {other} holds {value!r}, but "
                                         f"only a string member of the structure holding a member of its own is read "
                                         f"so, beside it")
                    found.setdefault(serialized_name(other, held[other], model), set()).add(value)
                continue
            spec = model["operations"][name].get("input") or {}
            held = model["shapes"].get(spec.get("shape"), {}).get("members", {})
            for other, value in entry["when"].items():
                if "heldBy" in entry:
                    found.setdefault(other, set()).add(value)
                    continue
                if PATH_STEP_RE.fullmatch(path) is None or other not in held:
                    raise ValueError(f"{operation}: the role at {path} is read when {other} holds {value!r}, but "
                                     f"only a member of the request itself is read so, beside another")
                found.setdefault(serialized_name(other, held[other], model), set()).add(value)
    if found and always:
        raise ValueError(f"{operation}: the role at {path} is read whatever the request holds by one entry of its "
                         f"vendored role source, and only when {sorted(found)} holds a value by another")
    if len(found) > 1:
        raise ValueError(f"{operation}: the role at {path} is read when any of {sorted(found)} holds a value, which "
                         f"PassedRoles would read as each of them holding one")
    return {other: sorted(values) for other, values in sorted(found.items())}


def vendored_held_by(operation: str, path: str, models: dict[str, dict]) -> str | None:
    """The member of the request naming the resource whose own members the member at `path` is read beside, by the
    namespace's vendored role source (`heldBy`), as an update of a launch constraint, which names no type, goes by the
    type of the constraint its Id names, and an update of a StackSet passes its default administration role by the
    StackSet's own permission model; None for a member read beside the request's own. It is a string member of the
    request itself, by the name it has on the wire, and every entry for the member names the same one."""
    name = operation.split(":", 1)[1]
    found: set[str | None] = set()
    for model in models.values():
        walked = _walk(model, name, path)
        if walked is None:
            continue
        _owner, member, _shape = walked
        for entry in _role_source(namespace_of(operation)):
            if entry["member"] != member or entry.get("operation") != name:
                continue
            if "heldBy" not in entry:
                found.add(None)
                continue
            spec = model["operations"][name].get("input") or {}
            held = model["shapes"].get(spec.get("shape"), {}).get("members", {})
            other = entry["heldBy"]
            if ("when" not in entry and "absentRole" not in entry) or other not in held \
                    or model["shapes"][held[other]["shape"]]["type"] != "string":
                raise ValueError(f"{operation}: the role at {path} is read beside the resource {other} names, but only "
                                 f"a string member of the request itself names it so, for a member read when another "
                                 f"holds a value or defaulting to a role")
            found.add(serialized_name(other, held[other], model))
    if len(found) > 1:
        raise ValueError(f"{operation}: the role at {path} is read beside the resources of {sorted(map(str, found))} "
                         f"by the entries of its vendored role source, not one")
    return next(iter(found), None)


def vendored_default(operation: str, path: str, models: dict[str, dict]) -> dict:
    """The role the request passes where the member at `path` names none, by the namespace's vendored role source
    (`absentRole`), as CloudFormation's guide has a StackSet request pass AWSCloudFormationStackSetAdministrationRole
    "Even when you don't specify the AdministrationRoleARN parameter": with the values of another member under which it
    passes none (`absentUnless`). The other members are the request's own, by the names they have on the wire, or, for
    an entry reading them from the resource a member of the request names (`heldBy`, see `vendored_held_by`), the
    resource's, by the names its API gives them; empty for a member with no default."""
    entry = vendored_role(operation, path, models) or {}
    if "absentRole" not in entry:
        return {}
    name = operation.split(":", 1)[1]
    unless: dict[str, set[str]] = {}
    for model in models.values():
        if name not in model["operations"]:
            continue
        spec = model["operations"][name].get("input") or {}
        members = model["shapes"].get(spec.get("shape"), {}).get("members", {})
        named = list(entry.get("absentUnless", {}))
        if PATH_STEP_RE.fullmatch(path) is None or ("heldBy" not in entry and any(
                other not in members or model["shapes"][members[other]["shape"]]["type"] != "string"
                for other in named)):
            raise ValueError(f"{operation}: the role at {path} defaults to {entry['absentRole']} by {named}, but only "
                             f"string members of the request itself are read so, beside it")
        for other, values in entry.get("absentUnless", {}).items():
            key = other if "heldBy" in entry else serialized_name(other, members[other], model)
            unless.setdefault(key, set()).update(values)
    return {"role": entry["absentRole"], "unlessHolds": {other: sorted(values) for other, values in unless.items()}}


def vendored_service(operation: str, path: str, passed_to: list[str], models: dict[str, dict],
                     passed: dict[str, list[str]] | None = None) -> str | None:
    """The one of `passed_to` the role at `path` is for, by the namespace's vendored role source (`ROLE_SOURCES`):
    the service its documentation passes the role its member names to, or else the service a trust policy of that
    role is for, or else, where the source says the role is the one another operation of the namespace takes
    (`sameRoleAs`), the one service the reference passes that operation's roles to (`passed`, by operation). None for a
    member the source does not give, or gives no service for."""
    entry = vendored_role(operation, path, models)
    if entry is None:
        return None
    services = _vendored_services(operation, path, entry, passed)
    if services is None:
        return None
    chosen = [service for service in services if service in passed_to]
    if len(chosen) != 1:
        raise ValueError(f"{operation}: the role at {path} is for {services} by {entry.get('rolePage')}, which "
                         f"is not one of {passed_to} the reference passes its roles to")
    return chosen[0]


def _vendored_services(operation: str, path: str, entry: dict,
                       passed: dict[str, list[str]] | None) -> list[str] | None:
    """The services the vendored role source's `entry` for the member at `path` gives its role to, as `<service>`; None
    where it gives none."""
    named = entry.get("passedToService", entry.get("trustedBy"))
    same = f"{namespace_of(operation)}:{entry['sameRoleAs']['operation']}" \
        if named is None and "operation" in entry.get("sameRoleAs", {}) else None
    if same is not None and len((passed or {}).get(same, [])) != 1:
        raise ValueError(f"{operation}: the role at {path} is {same}'s by {entry.get('rolePage')}, which the reference "
                         f"passes to {(passed or {}).get(same)}, not one service")
    if same is not None:
        return (passed or {})[same]
    return None if named is None else [service.removesuffix(SERVICE_SUFFIX) for service in named]


def passed_elsewhere(operation: str, path: str, passed_to: list[str], models: dict[str, dict],
                     passed: dict[str, list[str]] | None = None) -> bool:
    """Whether the vendored role source gives the member at `path` by the botocore type holding it, with a role for
    services none of which is one of `passed_to` the reference passes the operation's roles to. Such a source speaks of
    the role wherever the type sits, and the reference of what each operation passes, so this operation passes none:
    ECS's load balancer AdvancedConfiguration holds a role the guide's trust policy has "Principal": { "Service":
    "ecs.amazonaws.com" } for, CreateService, UpdateService and CreateTaskSet each hold it, and the reference passes
    CreateTaskSet's roles to ecs-tasks.amazonaws.com alone. A source naming the operation itself must agree with the
    reference instead (`vendored_service`)."""
    entry = vendored_role(operation, path, models)
    services = None if entry is None or "type" not in entry else _vendored_services(operation, path, entry, passed)
    return services is not None and not set(services) & set(passed_to)


def load_models(data: Path, clients: set[str]) -> dict[str, dict]:
    """Every API version botocore ships of each client (`versioned_models`): its latest under the client's name, each
    older one under `<client>@<apiVersion>`, whose operations an SDK built on it still sends."""
    return {key: model for client in sorted(clients) if (data / client).is_dir()
            for key, model in versioned_models(data, client).items()}


def rest_operations(data: Path, scopes: dict[str, str], namespaces) -> dict[str, set[str]]:
    """The operation names of each botocore model whose REST routes Floci reads, by the namespace `scopes` gives it
    (`regen_rest_routes.scopes`), of those it gives one of the namespaces: every API version's of it (`load_models`)."""
    found: dict[str, set[str]] = {}
    for key, model in load_models(data, {client for client, namespace in scopes.items()
                                         if namespace in namespaces}).items():
        found.setdefault(client_of(key), set()).update(model["operations"])
    return found


def signing_name(model: dict) -> str | None:
    """The name a client signs its requests with: botocore's `signingName`, or its `endpointPrefix` where it gives
    none."""
    metadata = model.get("metadata", {})
    return metadata.get("signingName") or metadata.get("endpointPrefix")


@functools.cache
def _client_operations(data: Path) -> dict[str, tuple[str | None, frozenset[str]]]:
    """Each botocore client's signing name and operation names."""
    found = {}
    for directory in sorted(path for path in data.iterdir() if path.is_dir()):
        versions = sorted(path for path in directory.iterdir() if path.is_dir())
        if not versions or not any((versions[-1] / name).exists() for name in ("service-2.json", "service-2.json.gz")):
            continue
        model = load_model(versions[-1])
        found[directory.name] = (signing_name(model), frozenset(model.get("operations", {})))
    return found


def signing_siblings(data: Path, clients: Iterable[str], operations: Iterable[str]) -> set[str]:
    """Every client other than `clients` that signs its requests as one of them does and models one of
    `operations` by name (`signingName`, or `endpointPrefix` where a model gives none): the same service's API
    under another SDK client, as OpenSearch Service's `opensearch` client beside `es`."""
    known = _client_operations(data)
    listed = set(clients)
    names = {known[client][0] for client in listed if client in known} - {None}
    wanted = set(operations)
    return {client for client, (name, modelled) in known.items()
            if client not in listed and name in names and modelled & wanted}


def namespace_clients(data: Path, listed: Iterable[str], operations: Iterable[str]) -> list[str]:
    """The clients a namespace is read from: those the reference lists for its role-passing operations, and each
    client signing as one of them that models one of those operations (`signing_siblings`)."""
    names = [operation.split(":", 1)[1] for operation in operations]
    return sorted(set(listed) | signing_siblings(data, listed, names))


# --------------------------------------------------------------------------- #
# The vendored document
# --------------------------------------------------------------------------- #
def namespace_of(operation: str) -> str:
    return operation.split(":", 1)[0]


def namespace_problems(document: dict, reads: Callable[[str], bool], read: Iterable[str],
                       not_covered: dict[str, str]) -> list[str]:
    """Where a vendored table's namespaces part from its generator's, offline: an operation the generator no longer
    reads, a namespace it reads that the table leaves out or one the table holds that it does not read, a reason a
    namespace is not read that differs, and another namespace the generator reads or names as not read. `--check`
    re-derives only what the table holds, so a namespace taken out of `NAMESPACES`, or moved into `NOT_COVERED`,
    without the table regenerated would otherwise pass it."""
    operations = document["operations"]
    problems = [f"{operation} is in the file, but its generator does not read it"
                for operation in sorted(operations) if not reads(operation)]
    expected = set(read) | {namespace_of(operation) for operation in operations if reads(operation)}
    held = set(document["namespaces"])
    if held != expected:
        problems.append(f"the file's namespaces are not its generator's: the file alone has {sorted(held - expected)}, "
                        f"the generator alone reads {sorted(expected - held)}; regenerate it")
    reasons = document.get("notCovered", {})
    differing = sorted(namespace for namespace in set(reasons) | set(not_covered)
                       if reasons.get(namespace) != not_covered.get(namespace))
    if differing:
        problems.append(f"the file's reasons for the namespaces it does not read are not its generator's, for "
                        f"{differing}; regenerate it")
    named = sorted(set(document.get("otherNamespaces", [])) & (expected | set(not_covered)))
    if named:
        problems.append(f"the file's other namespaces include {named}, which its generator reads or names as not read")
    return problems


def stale_namespaces(document: dict) -> list[str]:
    """Where the file's namespaces part from `NAMESPACES` and `NOT_COVERED` (`namespace_problems`)."""
    return namespace_problems(document, lambda operation: namespace_of(operation) in NAMESPACES, NAMESPACES,
                              NOT_COVERED)


def entry_for(operation: str, passed_to: list[str], models: dict[str, dict],
              passed: dict[str, list[str]] | None = None) -> dict:
    """What the file says for one operation, from its services, the models of its namespace and the services the
    reference passes each operation's roles to (`passed`)."""
    name = operation.split(":", 1)[1]
    if operation in NOT_READ:
        return {"passedTo": passed_to, "notRead": NOT_READ[operation]}
    if not any(name in model["operations"] for model in models.values()):
        return {"passedTo": passed_to, "notRead": NOT_IN_BOTOCORE}
    members: dict[str, bool] = {}
    fields: dict[str, dict] = {}
    pipelines: dict[str, dict] = {}
    located: dict[str, str] = {}
    by_names: dict[str, bool] = {}
    namespace = namespace_of(operation)
    # The services the request's roles can go to from the endpoint Floci serves, which is no preview environment's.
    served = [service for service in passed_to if service not in preview_services(namespace)]
    for client, model in models.items():
        named = vendored_role_names(namespace, client)
        for path, by_name in (role_members(model, name, named, vendored_named_roles(namespace, model, name))
                              | patch_role_members(namespace, client, model, name, named)).items():
            members[path] = members.get(path, False) or by_name
        for path, (where, by_name) in located_roles(model, name).items():
            if located.setdefault(path, where) != where:
                raise ValueError(f"{operation}: its clients carry the role {path} at {located[path]} and at {where}")
            by_names[path] = by_names.get(path, False) or by_name
        for path, field in document_members(namespace, client, model, name).items():
            members[path] = False
            fields[path] = field
        for path, field in pipeline_members(namespace, model, name, served).items():
            members[path] = False
            pipelines[path] = field
        for path, field in launch_template_members(namespace, model, name).items():
            members[path] = False
            fields[path] = field
    # A member another client's body carries is read from there: Lambda's UpdateFunctionConfiguration names its Role in
    # the body, and in the query only in the API version of 2014-11-11.
    located = {path: where for path, where in located.items() if path not in members}
    members.update({path: by_names[path] for path in located})
    read = set(members)
    # A member the vendored role source says names no role the request passes, or is held in one it says holds none,
    # a role whose access a condition key controls rather than passing it, or a role for a service the reference does
    # not pass this operation's roles to, passes none.
    for path in [path for path in members
                 if {"passesNone", "accessControlledBy"} & set(vendored_role(operation, path, models) or {})
                 or vendored_holder(operation, path, models) is not None
                 or path not in pipelines and passed_elsewhere(operation, path, served, models, passed)]:
        members.pop(path)
    if not members:
        # A request that still has a member named for a role or documented as taking one's ARN, or patch operations,
        # may name one the rule does not read: a vendored source says what each names before the operation is given a
        # reason it is not read.
        unread = sorted({path for model in models.values() for path in role_named_members(model, name)} - read)
        passing_none = [path for path in unread
                        if "passesNone" in (vendored_role(operation, path, models) or {})
                        or vendored_holder(operation, path, models) is not None]
        unsaid = [path for path in unread if path not in passing_none]
        if unsaid:
            raise ValueError(f"{operation}: no member it reads names a role it passes, but its request has "
                             f"{', '.join(unsaid)}; say what each names in a vendored role source (ROLE_SOURCES)")
        return {"passedTo": passed_to, "notRead": PASSES_NONE if read or passing_none else NO_ROLE_MEMBER}
    roles = []
    for path in sorted(members):
        role: dict = {"member": path}
        if path in pipelines:
            # A pipeline configuration's roles go to the services it gives by the pipeline's source.
            role.update(pipelines[path])
            roles.append(role)
            continue
        if served:
            vendored = vendored_service(operation, path, served, models, passed)
            if vendored is None and len(served) > 1:
                raise ValueError(f"{operation}: the role at {path} can go to any of {served}; "
                                 f"say which in a vendored role source (ROLE_SOURCES)")
            role["passedTo"] = vendored or served[0]
        vendored = vendored_role(operation, path, models) or {}
        if path in located:
            role["in"] = located[path]
        if members[path] or vendored.get("byName"):
            role["byName"] = True
        if vendored.get("instanceProfile") or vendored.get("namesInstanceProfile"):
            role["instanceProfile"] = True
        if vendored.get("namesTaskDefinition"):
            role["taskDefinition"] = vendored["namesTaskDefinition"]
        if vendored.get("namesRunbook"):
            role["runbook"] = runbook_keys(operation, path, models, vendored["runbook"])
        if vendored.get("namesInstance"):
            role["instance"] = True
        unless = vendored_unless(operation, path, models)
        if unless:
            role["unless"] = unless
        if vendored.get("exceptRoles"):
            role["exceptRoles"] = sorted(vendored["exceptRoles"])
        when = vendored_when(operation, path, models)
        if when:
            role["when"] = when
        held_by = vendored_held_by(operation, path, models)
        if held_by is not None:
            role["heldBy"] = held_by
        default = vendored_default(operation, path, models)
        if default:
            role["default"] = default
        document = vendored_document(operation, path, models)
        if document:
            role["document"] = document
            yaml_when = vendored_document_yaml_when(operation, path, models)
            if yaml_when:
                role["documentYamlWhen"] = yaml_when
        role.update(fields.get(path, {}))
        roles.append(role)
    return {"passedTo": passed_to, "roles": roles}


def build(documents: list[dict], provenance: str, data: Path, botocore: str) -> dict:
    upstream = checked_operations(under_route_scopes(passed_role_operations(documents), rest_scopes(data)))
    covered = {operation: value for operation, value in upstream.items()
               if namespace_of(operation) in NAMESPACES}
    _check_overrides(covered)
    namespaces: dict[str, list[str]] = {}
    for namespace in sorted(NAMESPACES):
        clients = sorted({client for operation, value in covered.items()
                          if namespace_of(operation) == namespace for client in value["clients"]})
        namespaces[namespace] = namespace_clients(data, clients, [operation for operation in covered
                                                                  if namespace_of(operation) == namespace])
    operations = {}
    unread = []
    passed = {operation: value["passedTo"] for operation, value in covered.items()}
    for operation, value in covered.items():
        models = load_models(data, set(namespaces[namespace_of(operation)]))
        try:
            operations[operation] = entry_for(operation, value["passedTo"], models, passed)
        except ValueError as e:
            unread.append(str(e))
    unread += _unmatched_corrections(covered, namespaces, data)
    unread += _unlisted_task_definitions(operations, documents)
    if unread:
        raise ValueError("\n".join(unread))
    elsewhere = sorted({namespace_of(operation) for operation in upstream} - set(NAMESPACES))
    owned = owned_runbooks(operations)
    variables = runbook_variables(operations)
    return {
        "_source": {
            "generator": "tools/aws/regen_iam_passed_roles.py",
            "reference": provenance,
            "botocore": botocore,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "make iam-passed-roles-check re-derives every member from botocore; "
                    "make iam-passed-roles-verify checks every operation against AWS.",
        },
        "passing": role_passing(documents),
        "namespaces": namespaces,
        "notCovered": dict(sorted(NOT_COVERED.items())),
        "otherNamespaces": [namespace for namespace in elsewhere if namespace not in NOT_COVERED],
        **({"ownedRunbooks": owned} if owned else {}),
        **({"runbookVariables": variables} if variables else {}),
        "operations": operations,
    }


def _unlisted_task_definitions(operations: dict[str, dict], documents: list[dict]) -> list[str]:
    """A member naming a kind of task definition (`taskDefinition`) its namespace's reference lists no resource of."""
    resources = {document.get("Name"): {resource.get("Name") for resource in document.get("Resources", [])}
                 for document in documents}
    return [f"{operation}: {role['member']} names a {role['taskDefinition']}, which the reference lists no resource of"
            for operation, entry in operations.items() for role in entry.get("roles", [])
            if "taskDefinition" in role
            and role["taskDefinition"] not in resources.get(namespace_of(operation), set())]


def _unmatched_corrections(covered: dict[str, dict], namespaces: dict[str, list[str]], data: Path) -> list[str]:
    """A vendored role (`ROLE_SOURCES`) that no operation it applies to has, so none outlives its member."""
    found: dict[str, set[str]] = {}
    for operation in covered:
        if operation in NOT_READ:
            continue
        name = operation.split(":", 1)[1]
        namespace = namespace_of(operation)
        for client, model in load_models(data, set(namespaces[namespace])).items():
            found.setdefault(operation, set()).update(
                role_members(model, name, vendored_role_names(namespace, client),
                             vendored_named_roles(namespace, model, name)))
            found[operation].update(launch_template_members(namespace, model, name))
            found[operation].update(role_named_members(model, name))
    problems = []
    for namespace in ROLE_SOURCES:
        held = set()
        for operation in found:
            if namespace_of(operation) != namespace:
                continue
            name = operation.split(":", 1)[1]
            for model in load_models(data, set(namespaces[namespace])).values():
                for path in found[operation]:
                    walked = _walk(model, name, path)
                    if walked is not None:
                        held.add(("operation", name, walked[1]) if PATH_STEP_RE.match(path) else
                                 ("type", walked[0], walked[1]))
                    held.update(("type", owner, member) for owner, member in _held_steps(model, name, path))
        for entry in _role_source(namespace):
            kind = "operation" if "operation" in entry else "type"
            if (kind, entry[kind], entry["member"]) not in held:
                problems.append(f"ROLE_SOURCES gives {namespace}'s {entry[kind]}.{entry['member']}, which no "
                                f"operation there reads a role from")
        for entry in _role_document(namespace).get("pipelines", ()):
            if f"{namespace}:{entry['operation']}" not in covered:
                problems.append(f"ROLE_SOURCES gives {namespace}'s {entry['operation']} a pipeline configuration, "
                                f"but the reference does not list it with iam:PassRole")
    return problems


def _check_overrides(covered: dict[str, dict]) -> None:
    """Every correction names an operation the reference lists with iam:PassRole, so none outlives it."""
    stale = []
    for key in NOT_READ:
        if key not in covered:
            stale.append(f"NOT_READ names {key}, which the reference does not list with iam:PassRole")
    if stale:
        raise ValueError("; ".join(stale))


def render(document: dict) -> str:
    """The document with one operation to a line and one role to a line under it."""
    lines = ["{"]
    for key in ("_source", "passing", "namespaces", "notCovered", "otherNamespaces"):
        lines.append(f'  "{key}": {json.dumps(document[key])},')
    if "ownedRunbooks" in document:
        lines.append('  "ownedRunbooks": {')
        owned = list(document["ownedRunbooks"].items())
        for index, (name, parameter) in enumerate(owned):
            lines.append(f"    {json.dumps(name)}: {json.dumps(parameter)}{',' if index < len(owned) - 1 else ''}")
        lines.append("  },")
    if "runbookVariables" in document:
        lines.append(f'  "runbookVariables": {json.dumps(document["runbookVariables"])},')
    lines.append('  "operations": {')
    operations = list(document["operations"].items())
    for index, (operation, entry) in enumerate(operations):
        tail = "," if index < len(operations) - 1 else ""
        head = {key: value for key, value in entry.items() if key != "roles"}
        if "roles" not in entry:
            lines.append(f"    {json.dumps(operation)}: {json.dumps(head)}{tail}")
            continue
        opening = json.dumps(head)[:-1] + ', "roles": ['
        lines.append(f"    {json.dumps(operation)}: {opening}")
        roles = entry["roles"]
        for role_index, role in enumerate(roles):
            lines.append(f"      {json.dumps(role)}{',' if role_index < len(roles) - 1 else ''}")
        lines.append(f"    ]}}{tail}")
    lines += ["  }", "}"]
    return "\n".join(lines) + "\n"


# --------------------------------------------------------------------------- #
# Gates
# --------------------------------------------------------------------------- #
def validate(document: dict) -> list[str]:
    """Problems that make the vendored file unusable, rather than out of date."""
    problems: list[str] = []
    namespaces = document.get("namespaces")
    operations = document.get("operations")
    owned = document.get("ownedRunbooks")
    variables = document.get("runbookVariables")
    if not isinstance(namespaces, dict) or not namespaces:
        return ["namespaces is missing or empty"]
    if not isinstance(operations, dict) or not operations:
        return ["operations is missing or empty"]
    passing = document.get("passing")
    if not isinstance(passing, dict) or set(passing) != {"action", "serviceKey"} \
            or not all(OPERATION_RE.match(str(passing[key])) for key in passing):
        problems.append("passing is not the action passing a role and the key naming the service it is passed to")
    if list(namespaces) != sorted(namespaces):
        problems.append("namespaces is not sorted")
    if list(operations) != sorted(operations):
        problems.append("operations is not sorted")
    for operation, entry in operations.items():
        if not OPERATION_RE.match(operation) or namespace_of(operation) not in namespaces:
            problems.append(f"{operation!r} is not an operation of a namespace the file reads")
            continue
        kinds = [kind for kind in ("roles", "notRead") if kind in entry]
        if len(kinds) != 1:
            problems.append(f"{operation} is not exactly one of roles and notRead")
            continue
        passed_to = entry.get("passedTo")
        if not isinstance(passed_to, list) or not all(isinstance(s, str) and SERVICE_RE.match(s) for s in passed_to):
            problems.append(f"{operation} has no usable passedTo")
            continue
        if kinds[0] != "roles":
            if not isinstance(entry[kinds[0]], str) or not entry[kinds[0]]:
                problems.append(f"{operation} gives no reason for {kinds[0]}")
            continue
        roles = entry["roles"]
        if not isinstance(roles, list) or not roles:
            problems.append(f"{operation} reads no role")
            continue
        for role in roles:
            path = role.get("member") if isinstance(role, dict) else None
            if not isinstance(path, str) or not MEMBER_PATH_RE.match(path):
                problems.append(f"{operation} reads {role!r}, which is no member path")
                continue
            service = role.get("passedTo")
            pipeline = role.get("pipeline")
            if pipeline is not None:
                problems += [f"{operation}: {problem}" for problem in _pipeline_problems(pipeline, passed_to)]
                if service is not None:
                    problems.append(f"{operation}: the pipeline configuration at {path} goes to one service")
            elif service is None and passed_to:
                problems.append(f"{operation}: the role at {path} goes to no service")
            if service is not None and service not in passed_to:
                problems.append(f"{operation}: the role at {path} goes to {service}, which the reference "
                                f"does not name")
            when = role.get("when", {"member": ["value"]})
            yaml_when = role.get("documentYamlWhen", {"member": ["value"]})
            default = role.get("default", {"role": "r", "unlessHolds": {"member": ["value"]}})
            document = role.get("document", {"key": False})
            template = role.get("launchTemplate", {"id": "i", "name": "n", "version": "v"})
            names = [role.get(field, ["name"]) for field in ("unless", "exceptRoles")]
            held = [field for field in ("instanceProfile", "taskDefinition", "instance", "launchTemplate", "runbook")
                    if field in role]
            runbook = role.get("runbook", {"version": "v", "parameters": "p"})
            if (set(role) - {"member", "passedTo", "byName", "instanceProfile", "taskDefinition", "openApi", "payload",
                             "pipeline", "when", "document", "documentYamlWhen", "heldBy", "instance", "unless",
                             "exceptRoles", "launchTemplate", "default", "runbook", "in"}
                    or not isinstance(role.get("in", "?in"), str) or LOCATED_RE.fullmatch(role.get("in", "?in")) is None
                    or ("in" in role and PATH_STEP_RE.fullmatch(path) is None)
                    or not isinstance(runbook, dict) or set(runbook) - {"version", "parameters", "values"}
                    or not all(isinstance(runbook.get(key), str) and PATH_STEP_RE.fullmatch(runbook[key])
                               for key in ("version", "parameters"))
                    or not isinstance(runbook.get("values", "v"), str)
                    or re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)*", runbook.get("values", "v"))
                    is None
                    or ("heldBy" in role and "when" not in role and "default" not in role)
                    # A resource is named by the request itself, and a member of a structure the request holds is
                    # read beside that structure's own members, so it is a member of its own (see vendored_when).
                    or ("heldBy" in role and PATH_STEP_RE.fullmatch(path) is None)
                    or ("when" in role and "." in path
                        and re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*", path.rsplit(".", 1)[-1]) is None)
                    or not isinstance(role.get("heldBy", "m"), str)
                    or PATH_STEP_RE.fullmatch(role.get("heldBy", "m")) is None
                    or len(held) > 1 or role.get("instance", True) is not True
                    or any(not isinstance(listed, list) or not listed or listed != sorted(set(listed))
                           or not all(isinstance(name, str) and name for name in listed) for listed in names)
                    or not isinstance(template, dict) or not {"id", "name", "version"} <= set(template)
                    or set(template) - {"id", "name", "version", "appliedTo"}
                    or not all(isinstance(key, str) and PATH_STEP_RE.fullmatch(key) for key in template.values())
                    or not isinstance(document, dict) or not document
                    or any(not isinstance(key, str) or not member_path(key) or not isinstance(by, bool)
                           for key, by in document.items())
                    or not isinstance(when, dict) or not when
                    or not isinstance(default, dict) or set(default) - {"role", "unlessHolds"}
                    or not isinstance(default.get("role"), str) or ROLE_NAME_RE.fullmatch(default["role"]) is None
                    or not isinstance(default.get("unlessHolds"), dict) or not default["unlessHolds"]
                    or any(not isinstance(values, list) or not values or values != sorted(set(values))
                           or not all(isinstance(value, str) for value in values)
                           for values in default["unlessHolds"].values())
                    or any(not isinstance(values, list) or not values or values != sorted(set(values))
                           or not all(isinstance(value, str) for value in values) for values in when.values())
                    or role.get("byName", True) is not True or role.get("instanceProfile", True) is not True
                    or not isinstance(role.get("taskDefinition", "task-definition"), str)
                    or re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", role.get("taskDefinition", "task-definition")) is None
                    or ("instanceProfile" in role and "taskDefinition" in role)
                    or role.get("payload", True) is not True
                    or ("documentYamlWhen" in role and "document" not in role)
                    or not isinstance(yaml_when, dict) or not yaml_when
                    or any(not isinstance(values, list) or not values or values != sorted(set(values))
                           or not all(isinstance(value, str) for value in values) for values in yaml_when.values())
                    or not isinstance(role.get("openApi", {}), dict)):
                problems.append(f"{operation}: the role at {path} carries an unknown field")
    if owned is not None:
        if not isinstance(owned, dict) or not owned or list(owned) != sorted(owned):
            problems.append("ownedRunbooks is empty or not sorted")
        elif any(not isinstance(parameter, str) or not RUNBOOK_NAME_RE.match(name)
                 or not RUNBOOK_PARAMETER_RE.match(parameter) for name, parameter in owned.items()):
            problems.append("ownedRunbooks names something that is no runbook or no runbook parameter")
        if not reads_runbook(operations):
            problems.append("ownedRunbooks is given, but no operation reads a runbook")
    if variables is not None:
        if (not isinstance(variables, dict) or not variables or list(variables) != sorted(variables)
                or any(value not in RUNBOOK_VARIABLE_VALUES or not isinstance(variable, str)
                       or not RUNBOOK_VARIABLE_RE.match(variable) for value, variable in variables.items())):
            problems.append("runbookVariables is empty, not sorted, or names something that is no account or "
                            "partition system variable")
        if not reads_runbook(operations):
            problems.append("runbookVariables is given, but no operation reads a runbook")
    return problems


def derive(document: dict, data: Path) -> list[str]:
    """Where the members the file gives differ from what botocore gives for the models it names, and a namespace
    whose clients leave out one signing as them that models one of its operations (`signing_siblings`)."""
    problems: list[str] = []
    for namespace, clients in document["namespaces"].items():
        operations = [operation.split(":", 1)[1] for operation in document["operations"]
                      if namespace_of(operation) == namespace]
        missing = sorted(signing_siblings(data, clients, operations))
        if missing:
            problems.append(f"{namespace} is read from {clients}, but {missing} signs as one of them and models one "
                            f"of its operations; regenerate it")
    passed = {operation: entry["passedTo"] for operation, entry in document["operations"].items()}
    for operation, entry in document["operations"].items():
        models = load_models(data, set(document["namespaces"][namespace_of(operation)]))
        try:
            expected = entry_for(operation, entry["passedTo"], models, passed)
        except ValueError as e:
            problems.append(str(e))
            continue
        if expected != entry:
            problems.append(f"{operation}: the file has {json.dumps(entry)}, botocore gives {json.dumps(expected)}")
    if document.get("ownedRunbooks", {}) != owned_runbooks(document["operations"]):
        problems.append("ownedRunbooks is not what the vendored role sources give; regenerate it")
    if document.get("runbookVariables", {}) != runbook_variables(document["operations"]):
        problems.append("runbookVariables is not what the vendored role sources give; regenerate it")
    return problems


def verify_role_sources() -> list[str]:
    """A vendored role source (`ROLE_SOURCES`) whose pages AWS has changed."""
    return verify_vendored_sources(ROLE_SOURCES, ROLE_FETCHERS)


def verify_vendored_sources(sources: dict[str, Path], fetchers: dict) -> list[str]:
    """A vendored source whose pages AWS has changed: each namespace's file in `sources`, read against its pages by the
    script in `fetchers` that writes it."""
    untrue: list[str] = []
    fetched: dict = {}
    for namespace, path in sorted(sources.items()):
        source = json.loads(path.read_text(encoding="utf-8"))
        fetcher = fetchers[namespace]
        try:
            # A script writing the sources of several namespaces fetches their pages once.
            if fetcher not in fetched:
                fetched[fetcher] = fetcher.fetch_all()
            changed = fetcher.stale(source, *fetched[fetcher])
        except (OSError, ValueError) as e:
            raise OSError(f"could not read {' and '.join(source['_source']['pages'])} ({e})") from e
        if changed:
            untrue.append(f"{' and '.join(source['_source']['pages'])} no longer give what {path.name} holds for "
                          f"{namespace}: run {source['_source']['fetcher']}")
    return untrue


def verify_against(vendored: dict, upstream: dict[str, dict],
                   passing: dict[str, str] | None = None) -> tuple[list[str], list[str]]:
    """What the file claims and AWS does not, and the operations AWS has added since."""
    untrue: list[str] = []
    if passing is not None and vendored.get("passing") != passing:
        untrue.append(f"AWS passes a role as {passing}, not {vendored.get('passing')}")
    for operation, entry in vendored["operations"].items():
        actual = upstream.get(operation)
        if actual is None:
            untrue.append(f"AWS no longer lists iam:PassRole for {operation}")
        elif actual["passedTo"] != entry["passedTo"]:
            untrue.append(f"AWS passes {operation}'s role to {actual['passedTo']}, not {entry['passedTo']}")
        elif not set(actual["clients"]) <= set(vendored["namespaces"][namespace_of(operation)]):
            untrue.append(f"AWS lists {operation} for {actual['clients']}, which the file does not read")
    # A namespace AWS has added is not in the file at all, so only those it says it leaves out are passed over.
    left_out = vendored.get("notCovered", {})
    added = sorted(operation for operation in upstream
                   if namespace_of(operation) not in left_out and operation not in vendored["operations"])
    return untrue, added


def _shown(path: Path) -> Path:
    try:
        return path.resolve().relative_to(REPO_ROOT)
    except ValueError:
        return path


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="offline: members match the pinned botocore")
    parser.add_argument("--verify", action="store_true", help="online: operations match AWS")
    parser.add_argument("--source-dir", type=Path, default=None,
                        help="read saved <service>.json reference files instead of fetching them")
    parser.add_argument("--botocore-data", type=Path, default=None, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    if args.check or args.verify:
        if not args.output.exists():
            print(f"error: {args.output} does not exist", file=sys.stderr)
            return 1
        document = json.loads(args.output.read_text(encoding="utf-8"))
        problems = validate(document)
        if not problems and args.check:
            data, _ = resolve_botocore_data(args.botocore_data)
            problems = stale_namespaces(document) + derive(document, data)
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        if problems:
            return 1
        entries = len(document["operations"])
        if args.check:
            print(f"{_shown(args.output)} matches botocore ({entries} operations over "
                  f"{len(document['namespaces'])} namespaces)")
            return 0
        try:
            data, _ = resolve_botocore_data(args.botocore_data)
        except SystemExit as e:
            print(f"error: {e}", file=sys.stderr)
            return 3
        try:
            documents, provenance = fetch_references(args.source_dir)
            upstream = checked_operations(under_route_scopes(passed_role_operations(documents), rest_scopes(data)))
        except (OSError, ValueError) as e:
            print(f"error: could not read the Service Reference ({e})", file=sys.stderr)
            return 2
        try:
            sources = verify_role_sources()
        except OSError as e:
            print(f"error: {e}", file=sys.stderr)
            return 2
        untrue, added = verify_against(document, upstream, role_passing(documents))
        untrue += sources
        for claim in untrue:
            print(f"error: {claim}", file=sys.stderr)
        if untrue:
            print(f"error: {len(untrue)} vendored operation(s) do not hold upstream.", file=sys.stderr)
            return 1
        if added:
            print(f"{_shown(args.output)}: all {entries} operations verified. AWS has since added "
                  f"{len(added)}, so the file is incomplete but not wrong (run without --verify to refresh): "
                  f"{', '.join(added[:10])}{'...' if len(added) > 10 else ''}")
        else:
            print(f"{_shown(args.output)}: all {entries} operations verified against {provenance}, "
                  f"nothing added upstream.")
        return 0

    data, botocore = resolve_botocore_data(args.botocore_data)
    try:
        documents, provenance = fetch_references(args.source_dir)
        document = build(documents, provenance, data, botocore)
    except (OSError, ValueError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    problems = validate(document)
    for problem in problems:
        print(f"error: {problem}", file=sys.stderr)
    if problems:
        return 1
    args.output.write_text(render(document), encoding="utf-8")
    print(f"wrote {_shown(args.output)} ({len(document['operations'])} operations over "
          f"{len(document['namespaces'])} namespaces, from {provenance})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
