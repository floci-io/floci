#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-tag-on-create.json from AWS's Service Reference and botocore.

A request that tags the resource it creates also needs the service's tagging action. The SNS API
reference, for one: "To be able to tag a topic on creation, you must have the sns:CreateTopic and
sns:TagResource permissions." `TagOnCreate` finds the tags a request carries, and this file tells it
which tagging action each operation needs and where its request carries the tags. It comes from two
sources, each answering what the other cannot:

- AWS's Service Reference, which lists the tagging action among an operation's `AuthorizedActions`,
  and marks an action as one that only tags (`IsTaggingOnly`), but does not say which request member
  carries the tags:

      https://servicereference.us-east-1.amazonaws.com/            (the index of services)
      https://servicereference.us-east-1.amazonaws.com/v1/<svc>/<svc>.json

- botocore's model of each SDK client the reference lists the operation for (Apache-2.0,
  https://github.com/boto/botocore, the pinned release), which gives the request's members but
  not which of them AWS checks.

An operation is read when the reference lists, beside its own action, an action that only tags and
adds tags: one whose name starts with Tag, Add, Create, Put, Set or Replicate. That leaves out the
untagging actions an update lists, which remove tags rather than attach them. It is read as well when
its own action takes `aws:RequestTag/${TagKey}` or `aws:TagKeys` and the reference lists no such
action beside it, with no tagging action: Elastic Beanstalk's CreateApplication. An operation whose
own action only tags, such as SQS's TagQueue, makes nothing, so it needs no tagging action beside its
own, which takes the tags for the resource the request names: CloudWatch's TagResource tags "the
specified CloudWatch resource", though the reference lists `oam:TagResource` beside it. A member of the operation's request carries the tags when it is a top-level member named
`Tags`, `TagList`, `TagsList`, `TagSpecification` or `TagSpecifications`, or ending in `Tags`
(`ResourceTags`, `UserPoolTags`), and it holds a map of strings, a list of structures with a key and a
value, or a list of structures holding one of those, as EC2's tag specifications do. A member nested
deeper tags something else: the tasks a pipe starts, a workflow step's files. An operation whose own action takes the
request's tags and whose request carries none, such as SQS's UntagQueue, is read for the keys of the tags it removes,
as `aws:TagKeys` gives them: a top-level member holding a list of strings, named `TagKeys`, `TagKey` or `TagKeyList` in
any case, or with a word naming tags or keys (`Keys`, `TagsToRemove`, `ResourceTagKeys`), in the body or the query
string. Two things the model does not say come from vendored sources, never from a list here:

- A member named other than a bare tag name (`ResourceTags`, `AllocationResourceTag`) holds the tags of what the
  operation makes only where its API reference description says so. `fetch_tag_member_descriptions.py` copies the
  sentence that says it, or that the tags are something else's, into `TAG_MEMBER_DESCRIPTIONS`: CreateIpamPool's
  `AllocationResourceTag` holds "Tags that are required for resources that use CIDRs from this IPAM pool", so it is not
  read. So does a list of strings named other than a bare tag-keys name: Glue's UntagResource `TagsToRemove` lists "Tags
  to remove from this resource". `description_requests` gives the members asked about.
- A client Floci serves over the Query protocol (`regen_query_services.SERVICES`) whose pinned model no longer speaks it
  gives no member its Query name, so a member's name in a Query request comes from the last botocore release whose model
  of the client speaks Query, which `fetch_query_member_names.py` copies into `QUERY_NAMES`: SQS's `tags` goes by `Tag`.
  It copies how that release's serializer numbers the member too, which the file gives as `queryNumbering` where it is
  not under `member` or `entry`, nor a map's entries' `key` and `value`: SQS's `tags` is a flattened map whose entries
  go by `Key` and `Value` (`Tag.1.Key`). A model that speaks Query gives it itself, and EC2's serializer numbers every
  list right under its name (`TagSpecification.1.Tag.1.Key`).
- A member whose name in the model differs from the one the request sends beyond its case carries its path under the
  model's names as `modelPath` (EC2's `TagSpecifications` for `TagSpecification`), as a handler may read either.

Every namespace the reference has is read (`NAMESPACES`), and in it every operation the reference lists with a
tagging action, whether Floci serves it or not, so an operation or a service Floci adds is checked from the start.
The reference lists the operations of one SDK client of a namespace, though: OpenSearch Service's are
the `es` client's alone, while the `opensearch` client's are named after `es` actions all the same. So a
namespace also takes the operations of each botocore model whose REST routes are read under it
(`regen_rest_routes.model_names`) that the reference lists for none of its clients, each read as the action
of its own name: it needs the tagging actions the reference lists for the operations of its namespace
that need that action, and is marked `requestTags` when that action takes the request's tags. The
`opensearch` client's `CreateDomain` is `es:CreateDomain`, which the reference lists for
`CreateElasticsearchDomain` beside `es:AddTags`, as the OpenSearch Service developer guide's policy for
creating a domain only with a tag grants `es:CreateDomain` and `es:AddTags`. One with no action of its
name, or no tagging action going with that action, is left out.
Each of those operations is read for its tags, the keys of the tags it removes, or both, or is left unread:

- `tags`: the members it reads.
- `tagKeys`: the members listing the keys of the tags it removes, for an operation whose own action takes the
  request's tags: Elastic Beanstalk's `UpdateTagsForResource` has both, adding its `TagsToAdd` and removing its
  `TagsToRemove`. A list of structures each holding nothing but its key gives that member as `key`: Elastic Load
  Balancing's 2012-06-01 `RemoveTags` sends `Tags.member.N.Key`.
- `notRead`: the model has no tag member nor list of tag keys, the model lacks the operation, or its tags are nested deeper than this file
  reads (`RequestSpotFleet`'s are in its `SpotFleetRequestConfig`), or no AWS page says which of its tagging actions they need
  (`NOT_READ`). An unreadable protocol or opaque payload gets its
  reason from the model as well.

An operation the reference lists with several tagging actions is read only where a vendored source says which of them
the tags it carries need, and they are the ones the reference lists. Where a source copied from an AWS page
(`TAG_ACTION_SOURCES`) says they need all of them, its `tagging` names each, and Floci checks every one of them. Where
that page grants them on any resource (`*`), as the Aurora User Guide grants the two a data group's create needs, the
operation is marked `anyResource` and Floci checks them on `*`, not on the resource the create acts on. Where the
operation's API reference (`TAG_MEMBER_DESCRIPTIONS`) says they need either of them, as CreateLogGroup's says "you must
have either the logs:TagResource or logs:TagLogGroup permission", it is marked `anyTagging`, its `tagging` names them
in the order the sentence does, and Floci lets the request through when the caller may take any one of them, refusing
it as the first when none may. Where the reference lists no tagging action for an operation of a namespace
`STATED_TAGGING_NAMESPACES` grants, and its API reference says the tags it carries need one, as CreateBucket's says "You
must have the s3:TagResource permission to create a general purpose bucket with tags", its `tagging` names the ones of
its own namespace the sentence names, and Floci checks them as it checks those the reference lists.

An operation whose tagging action takes the namespace's `CreateAction` condition key, as EC2's
`ec2:CreateTags` does, is marked `createAction`, and Floci gives that key the operation's name. One
whose own action takes `aws:RequestTag/${TagKey}` or `aws:TagKeys`, for the action or for a resource
it acts on, is marked `requestTags`, and Floci checks that action with the request's tags too, as it
checks the tagging action. Its own action is the one of the operation's name, in any case
(MemoryDB's `CreateACL` is `memorydb:CreateAcl`), or else the other actions of its namespace that
the reference lists for it (Budgets' `CreateBudget` is `budgets:ModifyBudget`).

A create AWS was measured to check its tagging action on with the request's tags as the tags of the resource being made
(`MEASURED_RESOURCE_TAGS_ON_CREATE`) is marked `resourceTagsOnCreate`, and Floci gives that check those tags as
`aws:ResourceTag/${TagKey}` and the service's own `ResourceTag` key too.

A tagging action takes some keys of the request its operation's own action takes as well: the reference gives
`sts:TagSession` an AssumeRole's `sts:TransitiveTagKeys`. For each tagging action the reference gives keys of the
operation's own action, besides the request's tags, its `CreateAction` key and the families of keys
(`aws:ResourceTag/${TagKey}`, which no request names by itself), the operation's `sharedKeys` names them, and Floci
checks the tagging action with the values the request gives them for its own action.

A key that names a resource type's tags acts on the tags of the resource the request acts on, which a create does not
have yet. Where a vendored source (`REQUEST_TAG_KEY_SOURCES`), copied from an AWS page, says such a key acts on the tags
in the request when a create makes its resource, and the reference gives the create's own action that key, the
operation's `requestTagKeys` names it, and Floci gives it each tag of the request, as it gives `aws:RequestTag`: the S3
User Guide says of `s3tables:TableBucketTag` that "When you create a table bucket with tags, this condition key acts on
the tags in the request".

A service can name a key of its own for the tags of a request, beside `aws:RequestTag`. Where a vendored source
(`REQUEST_TAG_ACTION_SOURCES`), copied from an AWS page, says a key holds them, `requestTagActions` gives, for the start
of that key, every action of the file the reference lists it on, and Floci gives it each tag of the request on a check
of one of those actions alone: the Service Authorization Reference says `rds:req-tag/${TagKey}` filters by "the set of
tag keys and values that can be used to tag a resource", and the reference lists it on `rds:AddTagsToResource` and on
most creates, but not on `rds:CreateDBProxy`.

A tag specification names the type of the resource its tags go to, as EC2's `ResourceType` does, so
its member says which of the specification's members that is (`resourceType`), and `resourceArns`
gives, for each namespace with such a member, every resource type the reference lists as the ARN of
one whose name is not known yet: its first ARN format, with every variable but the partition, Region
and account as `*` (`arn:${Partition}:ec2:${Region}:${Account}:instance/*`). Floci checks the tagging
action for a specification's tags on that ARN, as AWS checks it on the resource being tagged.

The Service Reference is live rather than a pinned dependency, so a fresh generation is not
byte-identical. The two gates split along the sources:

- `--check` is offline and needs the pinned botocore. The file must be well-formed, and every
  operation's members and model-derived `notRead` verdict must be exactly what the rule and the
  corrections give from botocore for the models the file names, so a stale verdict fails.
  Its namespaces, the reasons it gives for those it does not read, and its other namespaces must be
  the generator's, so a namespace taken out of `NAMESPACES` without the file regenerated fails.
- `--verify` is online and stdlib-only. Every operation the file carries must still list the same
  tagging actions, with the same `createAction`, `requestTags` and `sharedKeys`, for the same SDK clients, and
  every resource type in `resourceArns` must still have its ARN, every vendored source
  (`TAG_ACTION_SOURCES`, `REQUEST_TAG_KEY_SOURCES`, `REQUEST_TAG_ACTION_SOURCES`, `TAG_MEMBER_DESCRIPTIONS`,
  `QUERY_NAMES`) must still say what its
  page or release does, and the
  reference must still give each create the key its source names. An operation AWS has added
  is reported without failing: until the next sync it tags on creation unchecked, which is where it
  was before this file existed.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_tag_on_create.py           # rewrite the vendored file in place
    python3 tools/aws/regen_iam_tag_on_create.py --check   # offline: members match botocore
    python3 tools/aws/regen_iam_tag_on_create.py --verify  # online: operations match AWS
    python3 tools/aws/regen_iam_tag_on_create.py --source-dir <dir>  # read saved <svc>.json files
"""
from __future__ import annotations

import argparse
import functools
import html
import json
import re
import sys
from collections.abc import Callable
from datetime import datetime, timezone
from pathlib import Path

import fetch_query_member_names
import fetch_rds_conditions
import fetch_rds_tag_actions
import fetch_s3_access_points
import fetch_s3_object_tag_keys
import fetch_s3express_permissions
import fetch_s3tables_tag_keys
import fetch_tag_member_descriptions
from regen_iam_authorized_actions import fetch_references
from regen_iam_request_resources import API_RE, apis_of
from regen_iam_passed_roles import (BODY_LOCATIONS, MEMBER_PATH_RE, NAMESPACE_RE, OPERATION_RE, _shown, load_models,
                                    namespace_of, namespace_problems, rest_operations, serialized_name,
                                    verify_vendored_sources)
from regen_partitions import resolve_botocore_data
from regen_query_services import SERVICES as QUERY_SERVICES
from regen_query_services import client_of
from regen_rest_routes import scopes as rest_scopes
from request_shapes import reached, referred
from served_namespaces import reference_namespaces
from vendored_sources import member_lines

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-tag-on-create.json"

# Namespaces whose operations list a tagging action but are not read here yet, each with why.
# `TagOnCreateNamespacesIntegrationTest` fails for a namespace Floci serves that the file neither reads nor names here,
# one added since the file was generated.
NOT_COVERED: dict[str, str] = {}

# The IAM namespaces whose operations this file reads: every one AWS's Service Reference lists
# (`reference_namespaces`), whether Floci serves it or not, but those `NOT_COVERED` names, so a service Floci adds finds
# its operations already here.
NAMESPACES = tuple(namespace for namespace in reference_namespaces() if namespace not in NOT_COVERED)

# Operations carrying tags this file cannot check, each with why.
NOT_READ: dict[str, str] = {
    "chime:CreateMeeting": "not read yet: the Service Reference lists both chime:TagMeeting and chime:TagResource for "
                           "it, and no AWS page says whether its tags need both or either of them",
}

# An action that adds tags, among those the reference marks as only tagging.
ADDING_ACTION_RE = re.compile(r"^(Tag|Add|Create|Put|Set|Replicate)")
# An operation named for the verb Tag, which adds tags to the resource its request names: `TagResource`.
TAGGING_OPERATION_RE = re.compile(r"^Tag[A-Z]")
# A request member that carries the tags the operation attaches.
TAG_MEMBER_RE = re.compile(r"^(\w*tags|tags?list|tagspecifications?)$", re.IGNORECASE)
# The words of a member's name, as camel case splits it: `TagsToAdd` is Tags, To, Add.
NAME_WORD_RE = re.compile(r"[A-Z]?[a-z0-9]+|[A-Z]+(?![a-z])")
TAG_WORDS = {"tag", "tags"}
# A step of a tag member's path named as tags and nothing else, S3's `TagSet` as another service's `TagList`; a member
# with any other step (`ResourceTags`, `AllocationResourceTag`) is read only where its API reference says it holds the
# tags of what the operation makes.
BARE_TAG_STEP_RE = re.compile(r"^(tags?|tags?list|tags?set|tagspecifications?)$", re.IGNORECASE)
STEP_NAME_RE = re.compile(r"^(\w+)(?:\[\w*]|\{})?$")
# A request member listing the keys of the tags an operation removes: a list of strings named as tag keys, read as
# them, or one with a word of its name naming tags or keys, read where its API reference says it lists them.
BARE_TAG_KEY_LIST_RE = re.compile(r"^tagkeys?(list)?$", re.IGNORECASE)
TAG_KEY_WORDS = TAG_WORDS | {"key", "keys"}
KEY_LIST_LOCATIONS = (None, "", "querystring")
# The members of a tag structure that hold its key and its value.
KEY_NAMES = {"key", "tagkey"}
VALUE_NAMES = {"value", "tagvalue"}
CREATE_ACTION = "CreateAction"
# The condition keys that give an action the tags a request carries.
REQUEST_TAG_KEYS = {"aws:RequestTag/${TagKey}", "aws:TagKeys"}
# A condition key naming a family of keys rather than one a request names: a variable after its prefix, as the reference
# spells one (`aws:ResourceTag/${TagKey}`, `s3:ExistingObjectTag/<key>`, `secretsmanager:ResourceTag/tag-key`).
KEY_FAMILY_RE = re.compile(r"/(?:<\w+>|\$\{\w+}|tag-key)$")
# The vendored sources giving a namespace a key holding each tag a request adds and a key holding their keys, which its
# actions take in place of `aws:RequestTag` and `aws:TagKeys`, each for the namespace of the keys its page gives.
# Granted for S3: the S3 User Guide's page on tagging and access control policies says `s3:RequestObjectTag/<tag-key>`
# restricts "the tag keys and values that you want to allow on objects" and `s3:RequestObjectTagKeys` "the tag keys
# that you want to allow on objects", "when adding tags to objects using the PutObjectTagging and PutObject, and POST
# object requests"; tools/aws/fetch_s3_object_tag_keys.py vendors that page and `typed_request_tag_pairs` reads it. The
# file is written by its script from the page, unchanged, and nothing about an operation is stated here.
TYPED_REQUEST_TAG_FETCHERS = (fetch_s3_object_tag_keys,)
# The vendored user guide pages saying which actions a policy must include to allow tagging during an operation, each
# for the namespace its pages are about. Granted for S3: the page on tagging access points says "To allow tagging during
# the CreateAccessPoint API operation, you must create a policy that includes both the s3:TagResource and
# s3:CreateAccessPoint actions", while neither the reference nor the operation's API reference names a tagging action;
# tools/aws/fetch_s3_access_points.py vendors that page and `guide_stated` reads it. Granted for S3 Express One Zone:
# the pages on tagging directory buckets and their access points say the same of CreateBucket and CreateAccessPoint
# with s3express:TagResource; tools/aws/fetch_s3express_permissions.py vendors them. Each file is written by its script
# from the pages, unchanged, and nothing about an operation is stated here.
GUIDE_TAGGING_FETCHERS = {"s3": fetch_s3_access_points, "s3express": fetch_s3express_permissions}
# The words a model's documentation of a request's header member says it holds a tag set encoded as a query string in,
# which have it read as one in every namespace: S3's PutObject, CopyObject and CreateMultipartUpload send the object's
# tags as `Tagging`, in the `x-amz-tagging` header, documented "The tag-set must be encoded as URL Query parameters.
# (For example, "Key1=Value1")", and IoT's CreateTopicRule sends the rule's `tags` in the same header, documented "For
# URI Request parameters use format: ...key1=value1&key2=value2...".
HEADER_TAG_WORDINGS = ("The tag-set must be encoded as URL Query parameters.",
                       "For URI Request parameters use format: ...key1=value1&key2=value2...")
# A member's documentation saying the service applies it only when another header has a value: CopyObject's `Tagging`,
# "This value must be used in conjunction with the x-amz-tagging-directive if you choose REPLACE for the
# x-amz-tagging-directive." The other header must be a member of the request whose values include it.
APPLIED_WHEN_RE = re.compile(r"This value must be used in conjunction with the (?P<header>[A-Za-z0-9-]+) if you choose "
                             r"(?P<value>[A-Za-z0-9_]+) for the (?P=header)\.")
# The protocols whose requests TagOnCreate reads: form parameters, EC2's among them, or a JSON, CBOR or XML body.
READ_PROTOCOLS = {"json", "query", "ec2", "rest-json", "rest-xml", "smithy-rpc-v2-cbor"}
# The member of a tag specification that names the type of the resource its tags go to.
RESOURCE_TYPE = "resourcetype"
# The variables of an ARN format a resource's ARN is built with before its name is known; the rest become `*`.
ARN_VARIABLE_RE = re.compile(r"\$\{(\w+)}")
KNOWN_ARN_VARIABLES = {"Partition", "Region", "Account"}

# The vendored sources saying, for a create the reference lists several tagging actions for, which the tags it
# carries need, each granted for the namespace its page is about. Granted for RDS: the Aurora User Guide's
# prerequisites for data groups grant rds:CreateDataGroup "To create, view, modify, and delete data groups", and "To
# add tags when you create a data group, grant rds:AddTagsToResource and rds:AddTagsToDataGroup on *", the two the
# reference lists for CreateDataGroup; tools/aws/fetch_rds_tag_actions.py vendors that page and `vendored_tagging`
# reads it. The file is written by its script from the page, unchanged, and nothing about an operation is stated here.
# An operation it gives needs every one of those actions, and Floci checks each.
TAG_ACTION_SOURCES: dict[str, Path] = {
    "rds": REPO_ROOT / "tools/aws/sources/rds-tag-actions.json",
}
# The script that writes each namespace's source, whose page `verify_tag_action_sources` reads it against.
TAG_ACTION_FETCHERS = {
    "rds": fetch_rds_tag_actions,
}

# The vendored sources saying a key naming a resource type's tags acts on the tags in the request when a create makes
# that resource, each granted for the namespace its page is about. Granted for S3 Tables: the S3 User Guide's page on
# tagging table buckets says, under `s3tables:TableBucketTag/tag-key`, "When you create a table bucket with tags, this
# condition key acts on the tags in the request", and, under `aws:RequestTag/key-name`, that it applies "when tag keys
# are passed in a TagResource or CreateTableBucket API operation request, or when tagging or creating a table bucket
# with tags"; tools/aws/fetch_s3tables_tag_keys.py vendors that page and `vendored_request_tag_keys` reads it. The file
# is written by its script from the page, unchanged, and nothing about an operation is stated here.
REQUEST_TAG_KEY_SOURCES: dict[str, Path] = {
    "s3tables": REPO_ROOT / "tools/aws/sources/s3tables-tag-keys.json",
}
# The script that writes each namespace's source, whose page `verify_vendored_sources` reads it against.
REQUEST_TAG_KEY_FETCHERS = {
    "s3tables": fetch_s3tables_tag_keys,
}

# The vendored sources giving a key of a namespace's own for the tags of a request (`requestTagKey`), each granted for
# the namespace its page is about. Granted for RDS: its row in the Service Authorization Reference says
# `rds:req-tag/${TagKey}` "Filters access by the set of tag keys and values that can be used to tag a resource";
# tools/aws/fetch_rds_conditions.py vendors that page. Which actions take the key is the Service Reference's to say, and
# is not stated here.
REQUEST_TAG_ACTION_SOURCES: dict[str, Path] = {
    "rds": REPO_ROOT / "tools/aws/sources/rds-condition-keys.json",
}
# The script that writes each namespace's source, whose pages `verify_vendored_sources` reads it against.
REQUEST_TAG_ACTION_FETCHERS = {
    "rds": fetch_rds_conditions,
}

# What each operation's API reference says of its tag members: whether one named other than a bare tag name holds the
# tags of what the operation makes, which of several tagging actions the tags need where the reference lists more
# than one, and, in a namespace `STATED_TAGGING_NAMESPACES` grants, a tagging action they need where the reference lists
# none. tools/aws/fetch_tag_member_descriptions.py copies each sentence from the page, unchanged; the members it asks
# about are `description_requests`'.
TAG_MEMBER_DESCRIPTIONS = fetch_tag_member_descriptions.OUTPUT
# The namespaces whose operations' API references are asked whether the tags a request carries need a tagging action
# (`needs`), each granted for the namespace its pages are about. Granted for S3: CreateBucket's API reference says of
# its Tags "You must have the s3:TagResource permission to create a general purpose bucket with tags", while the
# reference lists no tagging action for CreateBucket. An operation the reference lists none for needs the actions of its
# own namespace the sentence names (`with_stated_tagging`), and Floci checks them.
STATED_TAGGING_NAMESPACES = ("s3",)
# The names request members go by in the Query protocol, for each client Floci serves over Query whose pinned model no
# longer speaks it, from the last botocore release whose model does: tools/aws/fetch_query_member_names.py copies them.
QUERY_NAMES = fetch_query_member_names.OUTPUT

# The Service Reference lists the tagging action but does not say whether AWS checks it on
# the operation's resource or the child it makes. Record only measured exceptions to the child rule.
# Each entry pairs the action with the AWS probe result and a link to the recording.
MEASURED_ON_OPERATION: dict[str, tuple[str, str]] = {
    "s3tables:CreateTable": (
        "s3tables:TagResource",
        "In us-west-2 on 2026-12-17, a bucket-only grant returned 200 and a table/*-only grant returned 403 "
        "naming the table bucket. https://github.com/floci-io/floci/issues/11031#issuecomment-7805545423",
    ),
}

# Creates whose tagging action AWS also checks with the request's tags as the tags of the resource being made. The
# Service Reference does not say so, and the keys change how a Deny applies too, so only measured creates are listed.
# Each entry pairs the action with what the call returned and a link to the recording.
MEASURED_RESOURCE_TAGS_ON_CREATE: dict[str, tuple[str, str]] = {
    "iam:CreateRole": (
        "iam:TagRole",
        "CloudTrail recorded tagged CreateRole calls succeeding where the caller's only iam:TagRole grant was "
        "conditioned on aws:ResourceTag. https://github.com/floci-io/floci/issues/12864",
    ),
    "secretsmanager:CreateSecret": (
        "secretsmanager:TagResource",
        "A tagged CreateSecret succeeded for a caller whose only usable secretsmanager:TagResource grant was "
        "conditioned on aws:ResourceTag. CloudTrail omits tags from CreateSecret records, so they were read from "
        "the new secret, with no TagResource call recorded for it. "
        "https://github.com/floci-io/floci/issues/12864",
    ),
}

NO_TAGS = "no member of the request carries tags"
# For a request whose only tags are in a member nested deeper than the ones this file reads.
NESTED_TAGS = "its tags are in a member nested deeper than the ones this file reads"
# For an operation AWS has shipped since the botocore pin. A bump bringing the operation in
# replaces this verdict with its tag members (or NO_TAGS).
NOT_IN_BOTOCORE = "the pinned botocore does not have the operation yet, so its request cannot be read"
UNREADABLE_PROTOCOL = "the request uses a protocol this file does not read"
OPAQUE_PAYLOAD = "the request has an opaque payload this file does not read"


# --------------------------------------------------------------------------- #
# The Service Reference: which operations need a tagging action
# --------------------------------------------------------------------------- #
def _actions(documents: list[dict]) -> dict[str, dict]:
    """Every action of every namespace, by `<namespace>:<action>`."""
    actions: dict[str, dict] = {}
    for document in documents:
        namespace = document.get("Name")
        if not isinstance(namespace, str) or not NAMESPACE_RE.match(namespace):
            raise ValueError(f"{namespace!r} is not usable as an IAM namespace")
        for action in document.get("Actions", []):
            if isinstance(action, dict) and isinstance(action.get("Name"), str):
                actions[f"{namespace}:{action['Name']}"] = action
    return actions


def _tagging_only(action: dict | None) -> bool:
    properties = ((action or {}).get("Annotations") or {}).get("Properties") or {}
    return properties.get("IsTaggingOnly") is True


def _resource_keys(documents: list[dict]) -> dict[str, list[str]]:
    """The condition keys of every resource type of every namespace, by `<namespace>:<resource>`."""
    keys: dict[str, list[str]] = {}
    for document in documents:
        for resource in document.get("Resources") or []:
            if isinstance(resource, dict) and isinstance(resource.get("Name"), str):
                keys[f"{document['Name']}:{resource['Name']}"] = resource.get("ConditionKeys") or []
    return keys


def _condition_keys(namespace: str, action: dict, resource_keys: dict[str, list[str]]) -> set[str]:
    """The condition keys an action takes, for itself and for each resource it acts on: the resource's own
    when the action names them, as EC2's do, else the ones its namespace gives the resource type."""
    keys = set(action.get("ActionConditionKeys") or [])
    for resource in action.get("Resources") or []:
        if isinstance(resource, dict):
            keys |= set(resource["ConditionKeys"] if "ConditionKeys" in resource
                        else resource_keys.get(f"{namespace}:{resource.get('Name')}", []))
    return keys


@functools.cache
def typed_request_tag_pairs() -> dict[str, dict[str, str]]:
    """Each namespace a vendored source (`TYPED_REQUEST_TAG_FETCHERS`) gives a key holding each tag a request adds
    (`requestTags`) and a key holding their keys (`requestTagKeys`), with the first as the Service Reference spells it
    (`key`), the start of each tag's key (`tag`) and the second (`keys`): S3's `s3:RequestObjectTag/<key>`,
    `s3:RequestObjectTag/` and `s3:RequestObjectTagKeys`. Read once per run: every action and every entry asks."""
    pairs: dict[str, dict[str, str]] = {}
    for fetcher in TYPED_REQUEST_TAG_FETCHERS:
        held = {entry["holds"]: entry["key"]
                for entry in json.loads(fetcher.OUTPUT.read_text(encoding="utf-8"))["keys"]}
        tags, listed = held.get("requestTags"), held.get("requestTagKeys")
        if tags is None or listed is None or "/" not in tags or namespace_of(tags) != namespace_of(listed) \
                or namespace_of(tags) in pairs:
            raise ValueError(f"{fetcher.OUTPUT.name} gives no key for each tag a request adds and one for their keys, "
                             f"of one namespace no other source gives")
        pairs[namespace_of(tags)] = {"key": tags, "tag": tags.partition("/")[0] + "/", "keys": listed}
    return pairs


def typed_request_tag_keys(namespace: str, keys: set[str]) -> dict[str, str] | None:
    """The keys an action of a namespace a vendored source gives such a pair (`typed_request_tag_pairs`) takes the
    request's tags under, where the condition keys it takes hold both: the start of each tag's key (`tag`) and the key
    for their keys (`keys`); None where it takes no such pair."""
    pair = typed_request_tag_pairs().get(namespace)
    if pair is None or pair["key"] not in keys or pair["keys"] not in keys:
        return None
    return {"tag": pair["tag"], "keys": pair["keys"]}


def _own_actions(namespace: str, name: str, authorized: list[dict], actions: dict[str, dict],
                 lowered: dict[str, dict]) -> list[dict]:
    """The operation's own action: the action of its name in any case, or else the other actions of its namespace the
    reference lists for it, none of them only tagging."""
    own = [lowered[f"{namespace}:{name}".lower()]] if f"{namespace}:{name}".lower() in lowered else []
    if not own:
        own = [actions[key] for key in (f"{entry.get('Service')}:{entry.get('Name')}" for entry in authorized)
               if namespace_of(key) == namespace and key in actions and not _tagging_only(actions[key])]
    return own


def _takes_request_tags(namespace: str, name: str, authorized: list[dict], actions: dict[str, dict],
                        lowered: dict[str, dict], resource_keys: dict[str, list[str]]) -> bool:
    """Whether the operation's own action (`_own_actions`) takes the request's tags, as `aws:RequestTag` and
    `aws:TagKeys` or under the keys of its namespace `typed_request_tag_keys` reads."""
    return any(REQUEST_TAG_KEYS & _condition_keys(namespace, action, resource_keys)
               or typed_request_tag_keys(namespace, _condition_keys(namespace, action, resource_keys)) is not None
               for action in _own_actions(namespace, name, authorized, actions, lowered))


def _request_tag_names(namespace: str, name: str, authorized: list[dict], tagging: list[str],
                       actions: dict[str, dict], lowered: dict[str, dict],
                       resource_keys: dict[str, list[str]]) -> dict[str, str] | None:
    """The keys of its namespace the operation's own action and its tagging actions take the request's tags under in
    place of `aws:RequestTag` and `aws:TagKeys` (`typed_request_tag_keys`), or None where they take those. Fails where
    some take the one and some the other, one action taking both included, or where some take keys the others do
    not: the table checks the request's tags under one pair of keys."""
    taking = [(namespace, action) for action in _own_actions(namespace, name, authorized, actions, lowered)]
    taking += [(namespace_of(action), actions[action]) for action in tagging if action in actions]
    readings = set()
    for action_namespace, action in taking:
        keys = _condition_keys(action_namespace, action, resource_keys)
        typed = typed_request_tag_keys(action_namespace, keys)
        if typed is not None:
            readings.add((typed["tag"], typed["keys"]))
        if REQUEST_TAG_KEYS & keys:
            readings.add(None)
    if len(readings) > 1:
        raise ValueError(f"{namespace}:{name}: its actions take the request's tags under different keys")
    typed = next(iter(readings), None)
    return {"tag": typed[0], "keys": typed[1]} if typed is not None else None


def of_own_prefix(namespace: str, name: str, authorized: list[dict]) -> list[dict]:
    """The actions `authorized` gives an operation, less those of a namespace that is a second prefix of the same
    service: one it gives the operation's own action under too. CodeConnections' CreateConnection lists its actions
    once as `codeconnections` and once as `codestar-connections`, and a request needs those of the prefix it is made
    under: "To add tags when you create the connection, you also need codeconnections:TagResource"
    (https://docs.aws.amazon.com/dtconsole/latest/userguide/security_iam_id-based-policy-examples-connections.html)."""
    given = {(entry.get("Service"), entry.get("Name")) for entry in authorized}
    if (namespace, name) not in given:
        return authorized
    return [entry for entry in authorized if entry.get("Service") == namespace
            or (entry.get("Service"), name) not in given or (namespace, entry.get("Name")) not in given]


def tag_on_create_operations(documents: list[dict]) -> dict[str, dict]:
    """Every operation of every namespace that lists an action adding tags beside its own, or whose own action takes
    the request's tags, with those actions, whether one takes its namespace's CreateAction key, whether the
    operation's own action takes the request's tags, and the SDK clients it is listed for."""
    actions = _actions(documents)
    lowered = {key.lower(): action for key, action in actions.items()}
    resource_keys = _resource_keys(documents)
    found: dict[str, dict] = {}
    for document in documents:
        namespace = document["Name"]
        for operation in document.get("Operations", []):
            name = operation.get("Name") if isinstance(operation, dict) else None
            if not isinstance(name, str):
                raise ValueError(f"{namespace}: operation entry without a usable 'Name': {operation!r}")
            authorized = operation.get("AuthorizedActions") or []
            if not isinstance(authorized, list) or not all(isinstance(entry, dict) for entry in authorized):
                raise ValueError(f"{namespace}:{name}: 'AuthorizedActions' is not a list of objects")
            tagging = [] if _tagging_only(lowered.get(f"{namespace}:{name}".lower())) else sorted(
                {f"{entry.get('Service')}:{entry.get('Name')}" for entry in of_own_prefix(namespace, name, authorized)
                 if isinstance(entry.get("Name"), str) and ADDING_ACTION_RE.match(entry["Name"])
                 and _tagging_only(actions.get(f"{entry.get('Service')}:{entry.get('Name')}"))})
            request_tags = _takes_request_tags(namespace, name, authorized, actions, lowered, resource_keys)
            if not tagging and not request_tags:
                continue
            create_action = any(f"{namespace_of(action)}:{CREATE_ACTION}"
                                in actions[action].get("ActionConditionKeys", []) for action in tagging)
            clients = {sdk["Name"] for sdk in operation.get("SDK") or []
                       if isinstance(sdk, dict) and sdk.get("Package") == "Boto3" and isinstance(sdk.get("Name"), str)}
            key = f"{namespace}:{name}"
            entry = found.setdefault(key, {"tagging": set(), "createAction": False, "requestTags": False,
                                           "clients": set(), "names": None})
            entry["tagging"] |= set(tagging)
            entry["createAction"] = entry["createAction"] or create_action
            entry["requestTags"] = entry["requestTags"] or request_tags
            entry["clients"] |= clients
            entry["names"] = entry["names"] or _request_tag_names(namespace, name, authorized, tagging, actions,
                                                                  lowered, resource_keys)
    return {key: {"tagging": sorted(value["tagging"]), "createAction": value["createAction"],
                  "requestTags": value["requestTags"], "clients": sorted(value["clients"]),
                  **({"requestTagNames": value["names"]} if value["names"] else {})}
            for key, value in sorted(found.items())}


def with_rest_operations(upstream: dict[str, dict], documents: list[dict], given: dict[str, set[str]],
                         scopes: dict[str, str]) -> dict[str, dict]:
    """`upstream` with the operations of the models whose REST routes are read (`regen_rest_routes.model_names`), each given
    as its operation names and read under the namespace `scopes` gives it: an operation `upstream` has gets the model
    among its clients, and one the reference lists for none of its clients is read as the action of its own name,
    needing the tagging actions `upstream` gives the operations of its namespace that the reference lists that action
    for, and taking the request's tags when that action does. One with no action of its name, or neither a tagging action
    going with it nor an action taking the request's tags, is left out, so `--verify` reports a vendored one as no
    longer listed."""
    actions = _actions(documents)
    lowered = {key.lower(): action for key, action in actions.items()}
    resource_keys = _resource_keys(documents)
    listed: set[str] = set()
    needing: dict[str, set[str]] = {}
    for document in documents:
        namespace = document["Name"]
        for operation in document.get("Operations", []):
            listed.add(f"{namespace}:{operation['Name']}")
            for entry in operation.get("AuthorizedActions") or []:
                if entry.get("Service") == namespace and isinstance(entry.get("Name"), str):
                    needing.setdefault(f"{namespace}:{entry['Name']}".lower(), set()).add(
                        f"{namespace}:{operation['Name']}")
    found = dict(upstream)
    for client, names in sorted(given.items()):
        namespace = scopes[client]
        for name in sorted(names):
            operation = f"{namespace}:{name}"
            if operation in found:
                if client not in found[operation]["clients"]:
                    found[operation] = {**found[operation], "clients": sorted(found[operation]["clients"] + [client])}
                continue
            action = lowered.get(operation.lower())
            if operation in listed or action is None:
                continue
            tagging = [] if _tagging_only(action) else sorted(
                {tag for other in needing.get(operation.lower(), set()) if other in upstream
                 for tag in upstream[other]["tagging"]})
            request_tags = _takes_request_tags(namespace, name, [], actions, lowered, resource_keys)
            if not tagging and not request_tags:
                continue
            names = _request_tag_names(namespace, name, [], tagging, actions, lowered, resource_keys)
            found[operation] = {
                "tagging": tagging,
                "createAction": any(f"{namespace_of(tag)}:{CREATE_ACTION}"
                                    in actions[tag].get("ActionConditionKeys", []) for tag in tagging),
                "requestTags": request_tags,
                "clients": [client],
                **({"requestTagNames": names} if names else {}),
            }
    return dict(sorted(found.items()))


# --------------------------------------------------------------------------- #
# botocore: which members of the request carry the tags
# --------------------------------------------------------------------------- #
def _protocols(model: dict) -> set[str]:
    metadata = model["metadata"]
    return set(metadata.get("protocols") or [metadata.get("protocol")])


def readable(model: dict) -> bool:
    """Whether the model's requests come as form parameters or a JSON or CBOR body."""
    return bool(READ_PROTOCOLS & _protocols(model))


def _pair(model: dict, shape: dict) -> tuple[str, str] | None:
    """The wire names of a tag structure's key and value members; None for any other structure."""
    if shape["type"] != "structure":
        return None
    members = shape.get("members", {})
    key = [name for name in members if name.lower() in KEY_NAMES]
    value = [name for name in members if name.lower() in VALUE_NAMES]
    if len(key) != 1 or len(value) != 1:
        return None
    return serialized_name(key[0], members[key[0]], model), serialized_name(value[0], members[value[0]], model)


def _collection(model: dict, shape_name: str) -> dict | None:
    """How a shape holds tags, as the vendored path's last step and a tag structure's key and value
    names: a map of strings, or a list of tag structures. None for any other shape."""
    shape = model["shapes"][shape_name]
    if shape["type"] == "map":
        key = model["shapes"][shape["key"]["shape"]]
        value = model["shapes"][shape["value"]["shape"]]
        return {"step": "{}"} if key["type"] == "string" and value["type"] == "string" else None
    if shape["type"] == "list":
        pair = _pair(model, model["shapes"][shape["member"]["shape"]])
        if pair is not None:
            return {"step": "[" + shape["member"].get("locationName", "") + "]", "key": pair[0], "value": pair[1]}
    return None


def _wrapped(model: dict, shape_name: str) -> dict | None:
    """How a structure holding nothing but a tag collection holds tags, as `_collection` gives the collection, with the
    wire name of the structure's one member leading its step: CloudFront's `Tags` holds them in `Items`, a list of
    `Tag` structures. None for any other shape."""
    shape = model["shapes"][shape_name]
    members = shape.get("members", {}) if shape["type"] == "structure" else {}
    if len(members) != 1:
        return None
    (name, member), = members.items()
    collection = _collection(model, member["shape"])
    if collection is None:
        return None
    return {**collection, "step": "." + serialized_name(name, member, model) + collection["step"]}


def _body(model: dict, root: dict) -> tuple[list[tuple[str, dict]], dict | None] | None:
    """The members at the top of the request's body, with the member that is its payload where it has one: a
    structure payload is the whole body, an XML one's document element, its members at the top and the payload member
    itself above them. None for an opaque payload, a blob, a string or an event stream."""
    payload = root.get("payload")
    if payload is None:
        return [(name, member) for name, member in root.get("members", {}).items()
                if member.get("location") in BODY_LOCATIONS], None
    carrier = root["members"][payload]
    shape = model["shapes"][carrier["shape"]]
    if shape["type"] != "structure" or shape.get("eventstream"):
        return None
    return list(shape.get("members", {}).items()), {"name": payload, **carrier}


def _xml_readable(model: dict, operation: str, collection: dict, shape_name: str) -> None:
    """Fails for a tag map, or a flattened list of tags, in an XML body, the list a structure wraps included
    (CloudFront's `Tags` holds its `Items`): neither nests as the paths' steps do."""
    shape = model["shapes"][shape_name]
    if shape["type"] == "structure":
        # A structure here only wraps the collection (`_wrapped`): the list is its one member's.
        shape = model["shapes"][next(iter(shape["members"].values()))["shape"]]
    if "rest-xml" in _protocols(model) and (collection["step"].endswith("{}") or shape.get("flattened")):
        raise ValueError(f"{operation}: its tags in an XML body are a map or a flattened list, which TagOnCreate does "
                         f"not read")


def naming(member: dict) -> str:
    """The path a tag member's name is judged by: its own, or the one its request names it by where the path steps
    into a structure that only wraps the tags (`Tags.Items[Tag]`, named `Tags`), or starts below the payload that
    holds them (CloudFront's TagResource sends `Tags` as its body, the tags at `Items[Tag]`)."""
    return member.get("named", member["member"])


def tag_members(model: dict, operation: str) -> tuple[list[dict], str | None]:
    """The request's tag members, or the model-derived reason none can be read. A member stepping through a structure
    that only wraps the tags, or below the payload holding them, carries the path it is named by as `named`."""
    if operation not in model["operations"]:
        return [], NOT_IN_BOTOCORE
    spec = model["operations"][operation]
    if not isinstance(spec, dict):
        raise ValueError(f"{operation}: botocore operation is not an object")
    if "input" not in spec:
        return [], NO_TAGS
    if not readable(model):
        return [], UNREADABLE_PROTOCOL
    root = model["shapes"][spec["input"]["shape"]]
    body = _body(model, root)
    if body is None:
        return [], OPAQUE_PAYLOAD
    members, payload = body
    if payload is not None and names_tags(payload["name"]):
        wrapped = _wrapped(model, payload["shape"])
        if wrapped is not None:
            _xml_readable(model, operation, wrapped, payload["shape"])
            step = wrapped.pop("step")[1:]
            # A payload's own name is not sent, so tags going by a bare name below it are named by that: Pinpoint's
            # `TagsModel` sends `tags`.
            named = {} if not named_otherwise(step) else {"named": serialized_name(payload["name"], payload, model)}
            return [{"member": step, **wrapped, **named}], None
    found = []
    for name, member in members:
        if not names_tags(name):
            continue
        serialized = serialized_name(name, member, model)
        collection = _collection(model, member["shape"])
        if collection is not None:
            _xml_readable(model, operation, collection, member["shape"])
            step = collection.pop("step")
            found.append(with_model_path({"member": serialized + step, **collection}, name + step))
            continue
        wrapped = _wrapped(model, member["shape"])
        if wrapped is not None:
            _xml_readable(model, operation, wrapped, member["shape"])
            found.append({"member": serialized + wrapped.pop("step"), **wrapped, "named": serialized})
            continue
        shape = model["shapes"][member["shape"]]
        if shape["type"] != "list":
            continue
        element = model["shapes"][shape["member"]["shape"]]
        for inner_name, inner in (element.get("members", {}).items() if element["type"] == "structure" else []):
            inner_collection = _collection(model, inner["shape"]) if TAG_MEMBER_RE.match(inner_name) else None
            if inner_collection is not None:
                each = "[" + shape["member"].get("locationName", "") + "]."
                step = inner_collection.pop("step")
                path = serialized + each + serialized_name(inner_name, inner, model) + step
                kinds = [name for name in element["members"] if name.lower() == RESOURCE_TYPE]
                if len(kinds) == 1:
                    inner_collection["resourceType"] = serialized_name(kinds[0], element["members"][kinds[0]], model)
                found.append(with_model_path({"member": path, **inner_collection}, name + each + inner_name + step))
    if found:
        return found, None
    return [], NESTED_TAGS if _nested_tags(model, root) else NO_TAGS


def _documentation(member: dict) -> str:
    """A member's botocore documentation as text (`_text`)."""
    return _text(member.get("documentation", ""))


def _text(documentation: str) -> str:
    """Documentation as text: its markup dropped, its entities read (`&amp;` as `&`), its spacing made single and none
    before punctuation."""
    text = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", documentation)))
    return re.sub(r" ([.,;:])", r"\1", text).strip()


def header_tag_members(model: dict, operation: str, encoded: tuple[str, ...] = HEADER_TAG_WORDINGS) -> list[dict]:
    """The request's string members in a header whose documentation says they hold a tag set encoded as a query
    string, in any of the words `encoded` gives (`HEADER_TAG_WORDINGS`), each with its header and, where its
    documentation says the service applies it only when another header has a value (`APPLIED_WHEN_RE`), that header
    and the value.
    Fails where that header is no member of the request taking the value."""
    spec = model["operations"].get(operation)
    if not isinstance(spec, dict) or "input" not in spec:
        return []
    members = model["shapes"][spec["input"]["shape"]].get("members", {})
    headers = {member.get("locationName"): member for member in members.values() if member.get("location") == "header"}
    found = []
    for name, member in members.items():
        if member.get("location") != "header" or model["shapes"][member["shape"]]["type"] != "string":
            continue
        documentation = _documentation(member)
        if not any(_text(words) in documentation for words in encoded):
            continue
        read = {"member": name, "header": member["locationName"], "encoding": "query"}
        applied = APPLIED_WHEN_RE.search(documentation)
        if applied is not None:
            other = headers.get(applied.group("header"))
            if other is None or applied.group("value") not in model["shapes"][other["shape"]].get("enum", []):
                raise ValueError(f"{operation}: its documentation applies {name} only when "
                                 f"{applied.group('header')} is {applied.group('value')}, which no header member of "
                                 "the request takes")
            read["when"] = {"header": applied.group("header"), "is": applied.group("value")}
        found.append(read)
    return found


def names_tags(name: str) -> bool:
    """Whether a top-level member's name says it may hold tags: named as tags (`Tags`, `ResourceTags`, `TagList`), or
    with a word for tags among others of its own (Glue's `TagsToAdd`), which, being named otherwise, is read only where
    its API reference says it holds the tags the operation attaches."""
    words = [word.lower() for word in NAME_WORD_RE.findall(name)]
    return bool(TAG_MEMBER_RE.match(name)) or (len(words) > 1 and bool(TAG_WORDS & set(words)))


def _nested_tags(model: dict, root: dict) -> bool:
    """Whether a structure nested in the request, below the members `tag_members` reads, has a member holding tags,
    as RequestSpotFleet's `SpotFleetRequestConfig` holds its `TagSpecifications`."""
    below = reached((member["shape"] for member in root.get("members", {}).values()),
                    lambda name: referred(model["shapes"][name]))
    return any(TAG_MEMBER_RE.match(inner_name) and _collection(model, inner["shape"]) is not None
               for name in below for inner_name, inner in model["shapes"][name].get("members", {}).items())


def scoped_members(model: dict, operation: str, name: str) -> list[dict]:
    """The request's members called `name` that hold tags, at the top or in a structure under it, through structures
    alone (`computeResources.capacityTags{}`): where a tagging action is checked for that member only
    (`vendored_scoped`), wherever it sits."""
    spec = model["operations"].get(operation)
    if not isinstance(spec, dict) or "input" not in spec or not readable(model):
        return []
    root = model["shapes"][spec["input"]["shape"]]
    if root.get("payload") is not None:
        return []
    found = []
    seen = {spec["input"]["shape"]}
    pending = [("", root, True)]
    while pending:
        prefix, shape, top = pending.pop()
        for member_name, member in shape.get("members", {}).items():
            if top and member.get("location") not in BODY_LOCATIONS:
                continue
            path = prefix + serialized_name(member_name, member, model)
            collection = _collection(model, member["shape"]) if member_name == name else None
            if collection is not None:
                found.append({"member": path + collection.pop("step"), **collection})
            elif model["shapes"][member["shape"]]["type"] == "structure" and member["shape"] not in seen:
                seen.add(member["shape"])
                pending.append((path + ".", model["shapes"][member["shape"]], False))
    return sorted(found, key=lambda member: member["member"])


def tag_key_members(model: dict, operation: str) -> list[tuple[str, dict]]:
    """The request's top-level lists of strings, or of structures each holding nothing but its key (`_key_list`), that
    may list the keys of the tags the operation removes: each named with a word naming tags or keys (`TagKeys`, `Keys`,
    `TagsToRemove`), in the body or the query string, by its name in the model, with the path of the list as the
    request sends it (`TagKeys[]`) and, for one in the query string, its location. None for a request `tag_members`
    reads no member of for a reason the model gives."""
    spec = model["operations"].get(operation)
    if not isinstance(spec, dict) or "input" not in spec or not readable(model):
        return []
    root = model["shapes"][spec["input"]["shape"]]
    body = _body(model, root)
    if body is None:
        return []
    members, payload = body
    if payload is not None and TAG_KEY_WORDS & {word.lower() for word in NAME_WORD_RE.findall(payload["name"])}:
        # CloudFront's UntagResource sends `TagKeys` as its body, the keys at `Items[Key]`.
        listed = _key_list(model, operation, payload["name"], payload["shape"], wrapped=True)
        if listed is not None:
            return [(payload["name"], {**listed, "member": listed["member"][1:]})]
    if payload is None:
        members = [(name, member) for name, member in root.get("members", {}).items()
                   if member.get("location") in KEY_LIST_LOCATIONS]
    found = []
    for name, member in members:
        if not TAG_KEY_WORDS & {word.lower() for word in NAME_WORD_RE.findall(name)}:
            continue
        listed = _key_list(model, operation, name, member["shape"])
        if listed is None:
            continue
        listed = with_model_path({**listed, "member": serialized_name(name, member, model) + listed["member"]},
                                 name + listed["member"])
        if member.get("location") == "querystring":
            listed["location"] = "querystring"
        found.append((name, listed))
    return found


def _key_list(model: dict, operation: str, name: str, shape_name: str, wrapped: bool = False) -> dict | None:
    """The steps into a list of strings, `[<element>]`, or, when `wrapped`, into a structure holding nothing but one,
    `.<member>[<element>]`, read where that structure is the payload, the keys being a list at the top of the body
    (CloudFront's UntagResource sends `TagKeys`, its keys in `Items`); None for any other shape. A list of structures
    each holding nothing but one string named as a key is a list of keys too, that member being its `key`: Elastic
    Load Balancing's 2012-06-01 RemoveTags sends `Tags` of `TagKeyOnly`, each with its `Key` alone."""
    shape = model["shapes"][shape_name]
    if shape["type"] == "structure" and wrapped:
        members = shape.get("members", {})
        if len(members) != 1:
            return None
        (inner_name, inner), = members.items()
        listed = _key_list(model, operation, inner_name, inner["shape"])
        return None if listed is None else {**listed, "member": "." + serialized_name(inner_name, inner, model)
                                            + listed["member"]}
    if shape["type"] != "list":
        return None
    element = model["shapes"][shape["member"]["shape"]]
    key = _only_key(model, element) if element["type"] == "structure" else None
    if element["type"] != "string" and key is None:
        return None
    # A flattened list's elements stand where the list would, which no step names in an XML body, whatever they are
    # named; a Query form reads one unless it names its elements.
    if shape.get("flattened") and ("rest-xml" in _protocols(model)
                                   or speaks_query(model) and shape["member"].get("locationName")):
        raise ValueError(f"{operation}: {name} is a flattened list, which this file does not read in an XML body or "
                         f"under the name it gives its elements")
    return {"member": "[" + shape["member"].get("locationName", "") + "]", **({"key": key} if key else {})}


def _only_key(model: dict, structure: dict) -> str | None:
    """The name a structure holding nothing but one string named as a key (`Key`) gives it in a request; None for any
    other structure."""
    members = structure.get("members", {})
    if len(members) != 1:
        return None
    (name, member), = members.items()
    if model["shapes"][member["shape"]]["type"] != "string" or "key" not in {
            word.lower() for word in NAME_WORD_RE.findall(name)}:
        return None
    return serialized_name(name, member, model)


def named_as_tag_keys(path: str, name: str = "") -> bool:
    """Whether the list of tag keys at `path`, `name` in the model, goes by a bare tag-keys name in the request or in
    the model (`TagKeys`, `tagKeys`, `TagKeyList`): QuickSight's UntagResource sends its `TagKeys` as `keys`."""
    return any(BARE_TAG_KEY_LIST_RE.match(named) for named in (_steps(path)[0], name) if named)


def _steps(path: str) -> list[str]:
    """The names of a tag member's path's steps: `TagSpecification[item].Tag[item]` is TagSpecification, Tag."""
    steps = []
    for step in path.split("."):
        found = STEP_NAME_RE.match(step)
        if found is None:
            raise ValueError(f"{path} is no path to a tag list or map")
        steps.append(found.group(1))
    return steps


def named_otherwise(path: str) -> bool:
    """Whether a step of the tag member at `path` goes by a name other than a bare tag name (`ResourceTags`)."""
    return any(not BARE_TAG_STEP_RE.match(step) for step in _steps(path))


def speaks_query(model: dict) -> bool:
    """Whether the model's requests come in the Query protocol, EC2's among them."""
    return bool(fetch_query_member_names.QUERY_PROTOCOLS & _protocols(model))


def resource_arns(documents: list[dict], namespaces: set[str]) -> dict[str, dict[str, str]]:
    """Every resource type of each namespace given, as the ARN of one whose name is not known yet: its first
    ARN format, with every variable but the partition, Region and account as `*`."""
    arns = {}
    for document in documents:
        if document["Name"] not in namespaces:
            continue
        arns[document["Name"]] = dict(sorted(
            (resource["Name"], ARN_VARIABLE_RE.sub(
                lambda m: m.group(0) if m.group(1) in KNOWN_ARN_VARIABLES else "*", resource["ARNFormats"][0]))
            for resource in document.get("Resources", []) if resource.get("ARNFormats")))
    return dict(sorted(arns.items()))


# --------------------------------------------------------------------------- #
# The vendored document
# --------------------------------------------------------------------------- #
def listed_actions(documents: list[dict]) -> dict[str, set[str]]:
    """The actions of its own namespace the reference lists for each operation, by `<namespace>:<Operation>`."""
    listed: dict[str, set[str]] = {}
    for document in documents:
        namespace = document["Name"]
        for operation in document.get("Operations", []):
            if isinstance(operation, dict) and isinstance(operation.get("Name"), str):
                listed.setdefault(f"{namespace}:{operation['Name']}", set()).update(
                    f"{namespace}:{entry['Name']}" for entry in operation.get("AuthorizedActions") or []
                    if isinstance(entry, dict) and entry.get("Service") == namespace
                    and isinstance(entry.get("Name"), str))
    return listed


def tagged_through(operation: str, models: dict[str, dict], listed: Callable[[str], set[str]]) -> list[dict]:
    """The actions a request of `operation` carrying tags needs as its namespace's tagging operation needs them, each
    for the APIs of the clients it is needed in: the action a client's operation named for the verb Tag
    (`TAGGING_OPERATION_RE`) is authorized as by the method of its route, `<namespace>:<METHOD>`, where the reference
    lists that action for the tagging operation and for `operation`, and `operation`'s route in that client is of
    another method. API Gateway authorizes its management API by method (`authorizedByMethod`): v1's `TagResource` is
    a `PUT` on `/tags/{resource_arn}`, and the reference lists `apigateway:PUT` beside `apigateway:POST` for each v1
    create taking tags, so their tags need `apigateway:PUT` where `TagResource` would check it for the resource
    tagged; v2's `TagResource` is a `POST`, its creates' own method, which the request's tags are checked with
    already. Each names the clients it is needed in (`endpoints`), for a request whose wire protocol gives no API
    version, which the client serving it tells apart: Floci serves API Gateway v2 as JSON too."""
    namespace, name = operation.split(":", 1)
    found: dict[tuple[str, str], tuple[set[str], set[str]]] = {}
    for client, model in sorted(models.items()):
        spec = model["operations"].get(name)
        if spec is None or "http" not in spec or not tag_members(model, name)[0]:
            continue
        for tagging, tagging_spec in sorted(model["operations"].items()):
            if not TAGGING_OPERATION_RE.match(tagging) or "http" not in tagging_spec:
                continue
            method = tagging_spec["http"]["method"].upper()
            action = f"{namespace}:{method}"
            if method != spec["http"]["method"].upper() and action in listed(operation) \
                    and action in listed(f"{namespace}:{tagging}"):
                apis, clients = found.setdefault((action, f"{namespace}:{tagging}"), (set(), set()))
                apis.update(apis_of(models, [client]))
                clients.add(client)
    return [{"action": action, "operation": through, "apis": sorted(apis), "endpoints": sorted(clients)}
            for (action, through), (apis, clients) in sorted(found.items())]


def entry_for(operation: str, upstream: dict, models: dict[str, dict],
              listed: Callable[[str], set[str]] | None = None) -> dict:
    """What the file says for one operation, from its tagging actions, the models of its namespace, and the actions
    of its namespace `listed` gives each operation (`tagged_through`), none where it is None."""
    head = {"tagging": upstream["tagging"]}
    if upstream["createAction"]:
        head["createAction"] = True
    if upstream["requestTags"]:
        head["requestTags"] = True
    keys = vendored_request_tag_keys(operation)
    if keys:
        head["requestTagKeys"] = keys
    if upstream.get("requestTagNames"):
        head["requestTagNames"] = dict(upstream["requestTagNames"])
    if upstream.get("sharedKeys"):
        head["sharedKeys"] = {action: list(keys) for action, keys in upstream["sharedKeys"].items()}
    if operation in NOT_READ:
        return {**head, "notRead": NOT_READ[operation]}
    name = operation.split(":", 1)[1]
    readings = {client: tag_members(model, name) for client, model in models.items()}
    members: dict[str, dict] = {}
    for client, (found, _reason) in readings.items():
        for member in found:
            if named_otherwise(naming(member)) and not attaches(operation, naming(member)):
                continue
            read = {key: value for key, value in member.items() if key != "named"}
            members.setdefault(member["member"], with_query_name(read, operation, client, models[client]))
    for model in models.values():
        for member in header_tag_members(model, name):
            members.setdefault(member["member"], member)
    # A tagging action checked only for one member is checked for that member's tags alone, wherever it sits, and the
    # others need the rest.
    scoped = {action: member for action, member in vendored_scoped(operation).items()
              if action in upstream["tagging"]}
    for action, scoped_name in scoped.items():
        if any(_steps(path)[-1] == scoped_name for path in members):
            raise ValueError(f"{operation}: {TAG_MEMBER_DESCRIPTIONS.name} checks {action} for {scoped_name} alone, "
                             f"which this file reads as tags of what it makes")
        found = {member["member"]: with_query_name({**member, "tagging": [action]}, operation, client, model)
                 for client, model in models.items() for member in scoped_members(model, name, scoped_name)}
        if not found:
            raise ValueError(f"{operation}: {TAG_MEMBER_DESCRIPTIONS.name} checks {action} for {scoped_name}, which no "
                             f"model of its request carries")
        members.update(found)
    if scoped:
        upstream = {**upstream, "tagging": [action for action in upstream["tagging"] if action not in scoped]}
        head["tagging"] = upstream["tagging"]
    tag_keys = key_lists(operation, models) if upstream["requestTags"] else []
    if not members and tag_keys:
        return {**head, "tagKeys": tag_keys}
    if not members:
        reasons = [reason for _found, reason in readings.values()]
        reason = next((item for item in reasons if item in (UNREADABLE_PROTOCOL, OPAQUE_PAYLOAD, NESTED_TAGS)),
                      NO_TAGS if NO_TAGS in reasons or any(found for found, _reason in readings.values())
                      else NOT_IN_BOTOCORE)
        return {**head, "notRead": reason}
    if operation in MEASURED_ON_OPERATION:
        action, _evidence = MEASURED_ON_OPERATION[operation]
        if upstream["tagging"] != [action]:
            raise ValueError(f"{operation}: tagging actions {upstream['tagging']} differ from MEASURED_ON_OPERATION")
        head["onOperation"] = True
    if operation in MEASURED_RESOURCE_TAGS_ON_CREATE:
        action, _evidence = MEASURED_RESOURCE_TAGS_ON_CREATE[operation]
        if upstream["tagging"] != [action]:
            raise ValueError(f"{operation}: tagging actions {upstream['tagging']} differ from "
                             f"MEASURED_RESOURCE_TAGS_ON_CREATE")
        head["resourceTagsOnCreate"] = True
    # Which of several tagging actions checks the tags is a question only for tags the request carries.
    if len(upstream["tagging"]) > 1:
        needed, either = vendored_tagging(operation), vendored_either(operation)
        if needed is None and either is None:
            raise ValueError(f"{operation}: needs some of {upstream['tagging']}, and neither TAG_ACTION_SOURCES nor its "
                             f"API reference ({TAG_MEMBER_DESCRIPTIONS.name}) says which")
        if needed is not None and either is not None:
            raise ValueError(f"{operation}: TAG_ACTION_SOURCES gives every one of {needed}, while its API reference "
                             f"({TAG_MEMBER_DESCRIPTIONS.name}) gives either of {either}")
        source = TAG_ACTION_SOURCES[namespace_of(operation)].name if needed is not None else TAG_MEMBER_DESCRIPTIONS.name
        given = needed if needed is not None else either
        if sorted(given) != sorted(upstream["tagging"]):
            raise ValueError(f"{operation}: {source} gives {given} for the tags it carries, while the reference lists "
                             f"{upstream['tagging']}")
        if needed is not None and vendored_entry(operation).get("grantedOn") == "*":
            head["anyResource"] = True
        if either is not None:
            # In the order the API reference names them, so a refusal names the action it names first.
            head["tagging"] = either
            head["anyTagging"] = True
    through = tagged_through(operation, models, listed) if listed is not None else []
    return {**head, **({"taggedThrough": through} if through else {}),
            "tags": [members[path] for path in sorted(members)], **({"tagKeys": tag_keys} if tag_keys else {})}


def key_lists(operation: str, models: dict[str, dict]) -> list[dict]:
    """The lists of the keys of the tags `operation` removes, in the body or the query string of any of its models:
    one named as tag keys, or one its API reference says lists them."""
    name = operation.split(":", 1)[1]
    keys: dict[tuple[str, str], dict] = {}
    for client, model in models.items():
        for named, listed in tag_key_members(model, name):
            if named_as_tag_keys(listed["member"], named) or lists_tag_keys(operation, listed["member"]):
                keys.setdefault((listed.get("location", ""), listed["member"]),
                                with_query_name(listed, operation, client, model))
    return [keys[key] for key in sorted(keys)]


def _descriptions() -> dict:
    return json.loads(TAG_MEMBER_DESCRIPTIONS.read_text(encoding="utf-8"))


def attaches(operation: str, path: str) -> bool:
    """Whether the operation's API reference says the tag member at `path`, named other than a bare tag name, holds the
    tags of what the operation makes (`TAG_MEMBER_DESCRIPTIONS`)."""
    parameter = _steps(path)[0]
    found = [entry for entry in _descriptions().get("members", [])
             if entry.get("operation") == operation and entry.get("parameter") == parameter]
    if len(found) != 1 or not isinstance(found[0].get("attaches"), bool):
        raise ValueError(f"{operation}: {TAG_MEMBER_DESCRIPTIONS.name} says nothing of whether {parameter} holds the "
                         f"tags of what it makes: run tools/aws/fetch_tag_member_descriptions.py")
    return found[0]["attaches"]


def lists_tag_keys(operation: str, path: str) -> bool:
    """Whether the operation's API reference says the list of strings at `path`, named other than a bare tag-keys name,
    lists the keys of the tags it removes (`TAG_MEMBER_DESCRIPTIONS`)."""
    parameter = _steps(path)[0]
    found = [entry for entry in _descriptions().get("keys", [])
             if entry.get("operation") == operation and entry.get("parameter") == parameter]
    if len(found) != 1 or not isinstance(found[0].get("keys"), bool):
        raise ValueError(f"{operation}: {TAG_MEMBER_DESCRIPTIONS.name} says nothing of whether {parameter} lists the "
                         f"keys of the tags it removes: run tools/aws/fetch_tag_member_descriptions.py")
    return found[0]["keys"]


def vendored_either(operation: str) -> list[str] | None:
    """The tagging actions the operation's API reference says the tags it carries need either of
    (`TAG_MEMBER_DESCRIPTIONS`), in the order it names them; None for an operation it says this of for no member."""
    given = {tuple(entry.get("eitherOf", [])) for entry in _descriptions().get("tagging", [])
             if entry.get("operation") == operation}
    if len(given) > 1:
        raise ValueError(f"{operation}: {TAG_MEMBER_DESCRIPTIONS.name} gives its tag members different tagging actions")
    return list(given.pop()) if given else None


def vendored_stated(operation: str) -> list[str]:
    """The tagging actions of the operation's own namespace its API reference says the tags it carries need
    (`TAG_MEMBER_DESCRIPTIONS`), sorted; empty for an operation it says this of for no member. A sentence naming one
    action for each kind of what the operation creates names the others' own namespace too (CreateBucket's
    s3express:TagResource, for a directory bucket, which an `s3express` request creates)."""
    return sorted({action for entry in _descriptions().get("needs", []) if entry.get("operation") == operation
                   for action in entry.get("needs", []) if namespace_of(action) == namespace_of(operation)})


def guide_rows(operation: str) -> list[dict]:
    """The rows of the vendored user guide pages of the operation's namespace (`GUIDE_TAGGING_FETCHERS`) saying which
    actions a policy must include to allow tagging during it."""
    fetcher = GUIDE_TAGGING_FETCHERS.get(namespace_of(operation))
    if fetcher is None:
        return []
    vendored = json.loads(fetcher.OUTPUT.read_text(encoding="utf-8"))
    return [row for row in vendored.get("tagOnCreate", [])
            if f"{namespace_of(operation)}:{row['operation']}" == operation]


def guide_stated(operation: str, actions: dict[str, dict]) -> list[str]:
    """The actions of the operation's own namespace that only tag (`_tagging_only`) among those the vendored user guide
    page says a policy must include to allow tagging during it (`guide_rows`), sorted: of CreateAccessPoint's
    "s3:TagResource and s3:CreateAccessPoint", s3:TagResource."""
    return sorted({action for row in guide_rows(operation) for action in row["actions"]
                   if namespace_of(action) == namespace_of(operation) and _tagging_only(actions.get(action))})


def with_stated_tagging(upstream: dict[str, dict], documents: list[dict]) -> dict[str, dict]:
    """`upstream` with, for each operation the reference lists no tagging action for, the ones its API reference says
    the tags it carries need (`vendored_stated`), or else the ones its namespace's user guide page says a policy must
    include to allow tagging during it (`guide_stated`), taking their namespace's CreateAction key as the reference
    gives it."""
    actions = _actions(documents)
    found = dict(upstream)
    for operation, value in upstream.items():
        stated = vendored_stated(operation) or guide_stated(operation, actions)
        if stated and not value["tagging"]:
            found[operation] = {**value, "tagging": stated, "createAction": any(
                f"{namespace_of(action)}:{CREATE_ACTION}" in (actions.get(action) or {}).get("ActionConditionKeys", [])
                for action in stated)}
    return found


def shared_keys(operation: str, tagging: list[str], authorized: list[dict], actions: dict[str, dict],
                lowered: dict[str, dict]) -> dict[str, list[str]]:
    """For each of `tagging` the reference gives any, the condition keys it gives both that action and the
    operation's own action (`_own_actions`), besides the request's tags (`REQUEST_TAG_KEYS`, or the keys
    `typed_request_tag_keys` reads), the tagging action's `CreateAction` key and the families of keys
    (`KEY_FAMILY_RE`): the keys of the request the tagging action takes, as `sts:TagSession` takes an AssumeRole's
    `sts:TransitiveTagKeys`."""
    namespace, name = operation.split(":", 1)
    own: set[str] = set()
    for action in _own_actions(namespace, name, authorized, actions, lowered):
        own |= set(action.get("ActionConditionKeys") or [])
    found: dict[str, list[str]] = {}
    for tagging_action in tagging:
        keys = own & set((actions.get(tagging_action) or {}).get("ActionConditionKeys") or [])
        given = REQUEST_TAG_KEYS | {f"{namespace_of(tagging_action)}:{CREATE_ACTION}"}
        typed = typed_request_tag_keys(namespace_of(tagging_action), keys)
        if typed is not None:
            given = given | {typed["keys"]}
        kept = sorted(key for key in keys - given if not KEY_FAMILY_RE.search(key))
        if kept:
            found[tagging_action] = kept
    return found


def with_shared_keys(upstream: dict[str, dict], documents: list[dict]) -> dict[str, dict]:
    """`upstream` with, for each operation whose tagging actions take keys of its request, those keys
    (`shared_keys`), as `sharedKeys`."""
    actions = _actions(documents)
    lowered = {key.lower(): action for key, action in actions.items()}
    authorized = {f"{document['Name']}:{operation['Name']}": operation.get("AuthorizedActions") or []
                  for document in documents for operation in document.get("Operations", [])
                  if isinstance(operation, dict) and isinstance(operation.get("Name"), str)}
    found = {}
    for operation, value in upstream.items():
        keys = shared_keys(operation, value["tagging"], authorized.get(operation, []), actions, lowered)
        found[operation] = {**{name: item for name, item in value.items() if name != "sharedKeys"},
                            **({"sharedKeys": keys} if keys else {})}
    return found


def stated_tagging_problems(documents: list[dict], upstream: dict[str, dict]) -> list[str]:
    """Where an API reference (`TAG_MEMBER_DESCRIPTIONS`) gives an operation a tagging action the reference does not
    list as one that only tags, or gives one to an operation the reference does not list."""
    actions = _actions(documents)
    problems = []
    for operation in sorted({entry.get("operation") for entry in _descriptions().get("needs", [])}):
        if operation not in upstream:
            problems.append(f"{TAG_MEMBER_DESCRIPTIONS.name} gives {operation} a tagging action, while the reference "
                            f"lists no tagging action for it nor gives its own action the request's tags")
        problems += [f"{TAG_MEMBER_DESCRIPTIONS.name} gives {operation} {action}, which the reference does not list as "
                     f"an action that only tags" for action in vendored_stated(operation)
                     if not _tagging_only(actions.get(action))]
    referenced = {document.get("Name") for document in documents}
    for namespace, fetcher in sorted(GUIDE_TAGGING_FETCHERS.items()):
        if namespace not in referenced:
            continue
        vendored = json.loads(fetcher.OUTPUT.read_text(encoding="utf-8"))
        for row in vendored.get("tagOnCreate", []):
            operation = f"{namespace}:{row['operation']}"
            if operation not in upstream or not guide_stated(operation, actions):
                problems.append(f"{fetcher.OUTPUT.name} says {row['sentence']!r}, while the reference lists no "
                                f"{operation} needing a tagging action, or no action it names as one that only tags")
    return problems


def vendored_scoped(operation: str) -> dict[str, str]:
    """The tagging actions a page the description fetcher reads (`TAG_MEMBER_DESCRIPTIONS`) says are checked only when
    the operation's request carries one member, by that member: Batch's `batch:SetCapacityTags`, which "AWS Batch
    evaluates [...] as an additional authorization check whenever a CreateComputeEnvironment or
    UpdateComputeEnvironment request includes capacityTags"."""
    return {entry["action"]: entry["member"] for entry in _descriptions().get("scopedTagging", [])
            if entry.get("operation") == operation}


def query_clients() -> set[str]:
    """The botocore clients Floci serves over the Query protocol (`regen_query_services.SERVICES`)."""
    return {client for clients in QUERY_SERVICES.values() for client in clients}


def with_query_name(member: dict, operation: str, client: str, model: dict) -> dict:
    """The member, with the name its first step goes by in a Query request where `client` is served over Query, its
    pinned model no longer speaks it, and the last release that does gives the step another name (`QUERY_NAMES`), and
    how the Query serializer numbers it where that is not under `member` or `entry`, nor a map's entries' `key` and
    `value` (`with_query_numbering`). An older API version (`<client>@<apiVersion>`) is its client's."""
    short = client_of(client)
    if short not in query_clients():
        return member
    if speaks_query(model):
        if "ec2" in _protocols(model):
            return with_ec2_numbering(member)
        step = _steps(member["member"])[0]
        members = model["shapes"][model["operations"][operation.split(":", 1)[1]]["input"]["shape"]]["members"]
        top = members.get(step) or next((each for each in members.values() if each.get("locationName") == step), None)
        return member if top is None else with_query_numbering(member, fetch_query_member_names.numbering(top, model))
    clients = json.loads(QUERY_NAMES.read_text(encoding="utf-8")).get("clients", {})
    if short not in clients:
        raise ValueError(f"{operation}: {QUERY_NAMES.name} gives no Query names of {short}, which Floci serves over "
                         f"Query: add it to fetch_query_member_names.RELEASES and run the script")
    step = _steps(member["member"])[0]
    name = operation.split(":", 1)[1]
    renamed = clients[short].get("operations", {}).get(name, {}).get(step)
    if renamed is None:
        return member
    return with_query_numbering({**member, "query": renamed + member["member"][len(step):]},
                                clients[short].get("numbering", {}).get(name, {}).get(step))


def with_model_path(member: dict, model_path: str) -> dict:
    """The member, with `modelPath`, its path under the model's own member names, where a step's name differs from
    the one the request sends beyond its case: EC2's `TagSpecifications` goes by `TagSpecification`
    (`TagSpecification[item].Tag[item]`). A handler may read either name, and TagOnCreate reads both under any spelling,
    in any case."""
    return member if model_path.lower() == member["member"].lower() else {**member, "modelPath": model_path}


def with_ec2_numbering(member: dict) -> dict:
    """The member, with the `queryNumbering` EC2's serializer gives every list: each one's elements numbered right under
    its name, flattened or not in the model (`TagSpecification.1.Tag.1.Key`). It serializes no map as tags."""
    if "{" in member["member"]:
        raise ValueError(f"{member['member']}: EC2's serializer numbers a map, which TagOnCreate does not read")
    return {**member, "queryNumbering": {"flattened": True}}


def with_query_numbering(member: dict, numbering: dict | None) -> dict:
    """The member, with `queryNumbering` where the Query serializer numbers it otherwise than an SDK does by default:
    each list or map on its path numbered right under its name (`flattened`), as SQS's `Tag.1.Key` for `CreateQueue`'s
    `tags`, or a map's entries' key and value under other names than `key` and `value`. Outside EC2 only a member
    reached in one step is numbered so, which every flattened tag member is."""
    if numbering is None:
        return member
    named = {field: numbering[field] for field in ("key", "value") if numbering.get(field, field) != field}
    if not numbering.get("flattened") and not named:
        return member
    if len(_steps(member["member"])) != 1:
        raise ValueError(f"{member['member']}: the Query serializer numbers it otherwise than an SDK does by default, "
                         f"which TagOnCreate reads only for a top-level list or map")
    return {**member, "queryNumbering": {"flattened": bool(numbering.get("flattened")),
                                         **{field: numbering.get(field, field) for field in ("key", "value")
                                            if "key" in numbering}}}


def vendored_tagging(operation: str) -> list[str] | None:
    """The tagging actions the vendored source of the operation's namespace (`TAG_ACTION_SOURCES`) says the tags it
    carries need, all of them, sorted; None for an operation it does not give."""
    entry = vendored_entry(operation)
    return None if entry is None else sorted(entry["tagging"])


def vendored_entry(operation: str) -> dict | None:
    """What the vendored source of the operation's namespace (`TAG_ACTION_SOURCES`) says of it, as its page says it:
    the tagging actions the tags it carries need and the resource it grants them on (`grantedOn`); None for an
    operation it does not give."""
    path = TAG_ACTION_SOURCES.get(namespace_of(operation))
    if path is None:
        return None
    name = operation.split(":", 1)[1]
    return next((entry for entry in json.loads(path.read_text(encoding="utf-8")).get("operations", [])
                 if entry.get("operation") == name), None)


def vendored_request_tag_keys(operation: str) -> list[str]:
    """The keys naming a resource type's tags that the vendored source of the operation's namespace
    (`REQUEST_TAG_KEY_SOURCES`) says act on the tags in its request, as prefixes, sorted; empty for an operation it
    does not give."""
    path = REQUEST_TAG_KEY_SOURCES.get(namespace_of(operation))
    if path is None:
        return []
    name = operation.split(":", 1)[1]
    return sorted(entry["key"] for entry in json.loads(path.read_text(encoding="utf-8")).get("keys", [])
                  if entry.get("operation") == name)


def request_tag_key_problems(documents: list[dict], upstream: dict[str, dict]) -> list[str]:
    """Where a vendored source (`REQUEST_TAG_KEY_SOURCES`) gives a key to an operation the reference does not list with
    a tagging action whose own action takes the request's tags, or whose own action the reference does not give the
    key."""
    actions = {key.lower(): action for key, action in _actions(documents).items()}
    resource_keys = _resource_keys(documents)
    problems = []
    for namespace, path in sorted(REQUEST_TAG_KEY_SOURCES.items()):
        for entry in json.loads(path.read_text(encoding="utf-8")).get("keys", []):
            operation = f"{namespace}:{entry.get('operation')}"
            key = entry.get("key")
            action = actions.get(operation.lower())
            if not upstream.get(operation, {}).get("requestTags"):
                problems.append(f"REQUEST_TAG_KEY_SOURCES gives {operation} {key}, which the reference does not list "
                                f"with a tagging action and the request's tags")
            elif action is None or f"{key}${{TagKey}}" not in _condition_keys(namespace, action, resource_keys):
                problems.append(f"REQUEST_TAG_KEY_SOURCES gives {operation} {key}, which the reference does not give "
                                f"its action")
    return problems


def request_tag_prefixes() -> list[str]:
    """The start of each key a vendored source (`REQUEST_TAG_ACTION_SOURCES`) says holds the tags of a request, sorted;
    refused for a key of another namespace than the source is granted for."""
    prefixes = []
    for namespace, path in REQUEST_TAG_ACTION_SOURCES.items():
        prefix = json.loads(path.read_text(encoding="utf-8"))["requestTagKey"]["prefix"]
        if namespace_of(prefix) != namespace:
            raise ValueError(f"{path.name} gives {prefix}, not a key of {namespace}")
        prefixes.append(prefix)
    return sorted(prefixes)


def tagged_actions(operations: dict[str, dict]) -> set[str]:
    """Every action the file checks with a request's tags: each operation whose own action takes them, and each tagging
    action."""
    return ({operation for operation, entry in operations.items() if entry.get("requestTags")}
            | {action for entry in operations.values() for action in all_tagging(entry)})


def request_tag_actions(documents: list[dict], operations: dict[str, dict]) -> dict[str, list[str]]:
    """The actions the file checks with a request's tags (`tagged_actions`) that the reference lists each key of
    `request_tag_prefixes` on, for the action itself or for a resource it acts on."""
    actions = _actions(documents)
    resource_keys = _resource_keys(documents)
    found = {}
    for prefix in request_tag_prefixes():
        found[prefix] = sorted(action for action in tagged_actions(operations) if action in actions
                               and f"{prefix}${{TagKey}}"
                               in _condition_keys(namespace_of(action), actions[action], resource_keys))
        if not found[prefix]:
            raise ValueError(f"the reference lists {prefix}${{TagKey}} on no action the file checks with tags")
    return found


def covered_operations(documents: list[dict], data: Path) -> tuple[dict[str, dict], dict[str, dict],
                                                                     dict[str, list[str]]]:
    """Every operation the reference lists with a tagging action, the ones of the namespaces this file reads, and the
    SDK clients of each of those namespaces."""
    upstream = with_shared_keys(with_stated_tagging(with_rest_operations(
        tag_on_create_operations(documents), documents, rest_operations(data, rest_scopes(data), NAMESPACES),
        rest_scopes(data)), documents), documents)
    covered = {operation: value for operation, value in upstream.items() if namespace_of(operation) in NAMESPACES}
    namespaces: dict[str, list[str]] = {}
    for namespace in sorted(NAMESPACES):
        namespaces[namespace] = sorted({client for operation, value in covered.items()
                                        if namespace_of(operation) == namespace for client in value["clients"]})
    return upstream, covered, namespaces


def requests_for(tagging: dict[str, list[str]], namespaces: dict[str, list[str]], data: Path,
                 request_tags: frozenset[str] | set[str] = frozenset()) -> list[dict]:
    """What each operation's API reference must say of its tag members (`fetch_tag_member_descriptions`), for the
    operations `tagging` gives with their tagging actions: whether a member named other than a bare tag name holds the
    tags of what the operation makes (`attaches`), for an operation with several tagging actions no source in
    `TAG_ACTION_SOURCES` gives, which of them the tags need (`eitherOf`), and, for an operation of a namespace
    `STATED_TAGGING_NAMESPACES` grants, whether the tags need a tagging action (`needs`), whatever the reference lists
    for it, so the question stays the same once the answer joins its tagging actions. Of an operation in
    `request_tags`, whose own action takes the request's tags, it must say whether a list of strings named other than a
    bare tag-keys name lists the keys of the tags it removes (`keys`). Each comes with the botocore uid of the model
    whose member it is, which names the page."""
    requests: dict[tuple[str, str, str], dict] = {}
    for operation, actions in sorted(tagging.items()):
        name = operation.split(":", 1)[1]
        unscoped = [action for action in actions if action not in vendored_scoped(operation)]
        several = len(unscoped) > 1 and vendored_entry(operation) is None
        models = load_models(data, set(namespaces.get(namespace_of(operation), []))).values()
        for model in models:
            for member in tag_members(model, name)[0]:
                parameter = _steps(naming(member))[0]
                questions = ((["attaches"] if named_otherwise(naming(member)) else [])
                             + (["eitherOf"] if several else [])
                             + (["needs"] if namespace_of(operation) in STATED_TAGGING_NAMESPACES else []))
                for question in questions:
                    requests.setdefault((operation, parameter, question), {
                        "operation": operation, "parameter": parameter, "question": question,
                        "uid": model["metadata"]["uid"]})
        if operation not in request_tags:
            continue
        for model in models:
            for named, listed in tag_key_members(model, name):
                if not named_as_tag_keys(listed["member"], named):
                    parameter = _steps(listed["member"])[0]
                    requests.setdefault((operation, parameter, "keys"), {
                        "operation": operation, "parameter": parameter, "question": "keys",
                        "uid": model["metadata"]["uid"]})
    return [requests[key] for key in sorted(requests)]


def description_requests(documents: list[dict], data: Path) -> list[dict]:
    """What the API reference must say of the tag members of every operation this file reads (`requests_for`)."""
    _, covered, namespaces = covered_operations(documents, data)
    return requests_for({operation: value["tagging"] for operation, value in covered.items()}, namespaces, data,
                        {operation for operation, value in covered.items() if value["requestTags"]})


def description_problems(requests: list[dict]) -> list[str]:
    """Where the members `TAG_MEMBER_DESCRIPTIONS` was fetched for, or the pages it read them on, are not the ones
    `requests` asks about: a model whose uid changes moves its operations to other pages."""
    asked = {(request["operation"], request["parameter"], request["question"],
              fetch_tag_member_descriptions.page_for(request["operation"], request["uid"])) for request in requests}
    fetched = {(request.get("operation"), request.get("parameter"), request.get("question"), request.get("page"))
               for request in _descriptions().get("requests", [])}
    return [f"{TAG_MEMBER_DESCRIPTIONS.name} {'lacks' if key in asked else 'still holds'} what the API reference says "
            f"of {key[0]}'s {key[1]} ({key[2]}) on {key[3]}: run tools/aws/fetch_tag_member_descriptions.py"
            for key in sorted(asked ^ fetched, key=lambda key: tuple(str(part) for part in key))]


def query_name_problems(namespaces: dict[str, list[str]], data: Path) -> list[str]:
    """Where the clients `QUERY_NAMES` gives are not the ones Floci serves over Query, among those the file reads,
    whose pinned model does not speak it."""
    read = {client for clients in namespaces.values() for client in clients}
    needed = {client_of(key) for key, model in load_models(data, read & query_clients()).items()
              if not speaks_query(model)}
    given = set(json.loads(QUERY_NAMES.read_text(encoding="utf-8")).get("clients", {}))
    return [f"{QUERY_NAMES.name} {'lacks' if client in needed else 'still gives'} the Query names of {client}: "
            f"{'add it to' if client in needed else 'take it out of'} fetch_query_member_names.RELEASES and run the "
            f"script" for client in sorted(needed ^ given)]


def build(documents: list[dict], provenance: str, data: Path, botocore: str) -> dict:
    upstream, covered, namespaces = covered_operations(documents, data)
    _check_overrides(covered)
    _check_scoped(covered)
    keyed = request_tag_key_problems(documents, covered) + stated_tagging_problems(documents, upstream)
    if keyed:
        raise ValueError("; ".join(keyed))
    stale = (description_problems(requests_for({operation: value["tagging"] for operation, value in covered.items()},
                                               namespaces, data,
                                               {operation for operation, value in covered.items()
                                                if value["requestTags"]}))
             + query_name_problems(namespaces, data))
    if stale:
        raise ValueError("\n".join(stale))
    operations = {}
    unread = []
    listed = listed_actions(documents)
    for operation, value in covered.items():
        models = load_models(data, set(namespaces[namespace_of(operation)]))
        try:
            operations[operation] = entry_for(operation, value, models, lambda key: listed.get(key, set()))
        except ValueError as e:
            unread.append(str(e))
    if unread:
        raise ValueError("\n".join(unread))
    elsewhere = sorted({namespace_of(operation) for operation in upstream} - set(NAMESPACES))
    typed = {namespace_of(operation) for operation, entry in operations.items()
             for member in entry.get("tags", []) if "resourceType" in member}
    keyed_actions = request_tag_actions(documents, operations)
    return {
        "_source": {
            "generator": "tools/aws/regen_iam_tag_on_create.py",
            "reference": provenance,
            "botocore": botocore,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "make iam-tag-on-create-check re-derives every member from botocore; "
                    "make iam-tag-on-create-verify checks every operation against AWS.",
        },
        "namespaces": namespaces,
        "notCovered": dict(sorted(NOT_COVERED.items())),
        "otherNamespaces": [namespace for namespace in elsewhere if namespace not in NOT_COVERED],
        "resourceArns": resource_arns(documents, typed),
        **({"requestTagActions": keyed_actions} if keyed_actions else {}),
        "operations": operations,
    }


def stale_namespaces(document: dict) -> list[str]:
    """Where the file's namespaces part from `NAMESPACES` and `NOT_COVERED` (`namespace_problems`)."""
    return namespace_problems(document, lambda operation: namespace_of(operation) in NAMESPACES, NAMESPACES,
                              NOT_COVERED)


def _check_scoped(covered: dict[str, dict]) -> None:
    """Every operation of a namespace this file reads that a page says checks a tagging action for one member alone
    (`vendored_scoped`) is one the reference lists with that action, so none outlives it."""
    stale = [f"{TAG_MEMBER_DESCRIPTIONS.name} checks {entry['action']} for {entry['operation']}'s {entry['member']}, "
             f"which the reference does not list for it"
             for entry in _descriptions().get("scopedTagging", [])
             if namespace_of(entry["operation"]) in NAMESPACES
             and entry["action"] not in covered.get(entry["operation"], {}).get("tagging", [])]
    if stale:
        raise ValueError("; ".join(stale))


def _check_overrides(covered: dict[str, dict]) -> None:
    """Every operation a source in `TAG_ACTION_SOURCES` gives, or `NOT_READ` names, is one the reference lists with
    several tagging actions, so none outlives it."""
    stale = []
    for namespace, path in sorted(TAG_ACTION_SOURCES.items()):
        for entry in json.loads(path.read_text(encoding="utf-8")).get("operations", []):
            operation = f"{namespace}:{entry.get('operation')}"
            if len(covered.get(operation, {}).get("tagging", [])) < 2:
                stale.append(f"TAG_ACTION_SOURCES gives {operation}, which the reference does not list with several "
                             f"tagging actions")
    for operation in NOT_READ:
        if namespace_of(operation) in NAMESPACES and len(covered.get(operation, {}).get("tagging", [])) < 2:
            stale.append(f"NOT_READ names {operation}, which the reference does not list with several tagging actions")
    if stale:
        raise ValueError("; ".join(stale))


def render(document: dict) -> str:
    """The document with one operation to a line."""
    lines = ["{"]
    for key in ("_source", "namespaces", "notCovered", "otherNamespaces", "resourceArns"):
        lines.append(f'  "{key}": {json.dumps(document[key])},')
    if "requestTagActions" in document:
        lines.append(f'  "requestTagActions": {json.dumps(document["requestTagActions"])},')
    lines.append('  "operations": {')
    lines += member_lines(document["operations"], "    ")
    lines += ["  }", "}"]
    return "\n".join(lines) + "\n"


# --------------------------------------------------------------------------- #
# Gates
# --------------------------------------------------------------------------- #
def _through_holds(operation: str, entry: dict, kinds: list[str], clients: list[str]) -> bool:
    """Whether the entry's `taggedThrough` is a list of actions of its namespace, each with a tagging operation of it,
    the APIs, in order, it is needed for and the clients it is needed in, beside tags the entry reads and no tagging
    action of either kind. `clients` are the namespace's, as the document lists them."""
    through = entry["taggedThrough"]
    namespace = namespace_of(operation)

    def holds(item) -> bool:
        return (isinstance(item, dict) and set(item) == {"action", "operation", "apis", "endpoints"}
                and all(isinstance(item[key], str) and OPERATION_RE.match(item[key])
                        and namespace_of(item[key]) == namespace for key in ("action", "operation"))
                and bool(TAGGING_OPERATION_RE.match(item["operation"].split(":", 1)[1]))
                and isinstance(item["apis"], list) and bool(item["apis"]) and item["apis"] == sorted(set(item["apis"]))
                and all(isinstance(api, str) and API_RE.fullmatch(api) for api in item["apis"])
                and isinstance(item["endpoints"], list) and bool(item["endpoints"])
                and item["endpoints"] == sorted(set(item["endpoints"]))
                and all(client in clients for client in item["endpoints"]))

    return (isinstance(through, list) and bool(through) and "tags" in kinds and entry.get("anyTagging") is not True
            and all(holds(item) for item in through))


def _shared_keys_hold(entry: dict) -> bool:
    """Whether the entry's `sharedKeys` gives tagging actions it checks each a sorted list of keys of the request."""
    shared = entry["sharedKeys"]
    return isinstance(shared, dict) and bool(shared) and all(
        action in all_tagging(entry) and isinstance(keys, list) and keys and keys == sorted(set(keys))
        and all(isinstance(key, str) and ":" in key and not KEY_FAMILY_RE.search(key) for key in keys)
        for action, keys in shared.items())


def _request_tag_action_problems(keyed: object, operations: dict[str, dict]) -> list[str]:
    """Where `requestTagActions` is not, for each key a vendored source gives, sorted actions the file checks with a
    request's tags."""
    if not isinstance(keyed, dict) or list(keyed) != request_tag_prefixes():
        return [f"requestTagActions gives {list(keyed) if isinstance(keyed, dict) else keyed!r}, not the keys "
                f"REQUEST_TAG_ACTION_SOURCES gives, {request_tag_prefixes()}"]
    # An entry too malformed to name its tagging actions is reported on its own.
    tagged = tagged_actions({operation: entry for operation, entry in operations.items()
                             if isinstance(entry.get("tagging"), list)}) if keyed else set()
    return [f"requestTagActions gives {prefix} no sorted list of actions the file checks with tags"
            for prefix, actions in keyed.items()
            if not isinstance(actions, list) or not actions or actions != sorted(set(actions)) or set(actions) - tagged]


def validate(document: dict) -> list[str]:
    """Problems that make the vendored file unusable, rather than out of date."""
    problems: list[str] = []
    namespaces = document.get("namespaces")
    operations = document.get("operations")
    if not isinstance(namespaces, dict) or not namespaces:
        return ["namespaces is missing or empty"]
    if not isinstance(operations, dict) or not operations:
        return ["operations is missing or empty"]
    for table, measurements in (("MEASURED_ON_OPERATION", MEASURED_ON_OPERATION),
                                ("MEASURED_RESOURCE_TAGS_ON_CREATE", MEASURED_RESOURCE_TAGS_ON_CREATE)):
        for operation, (_action, evidence) in measurements.items():
            if operation not in operations:
                problems.append(f"{table} names {operation}, missing from operations")
            result, links = re.subn(r"\bhttps://[^/\s]+\S*", "", evidence)
            if not links or not result.strip():
                problems.append(f"{table} needs a probe result and an https link for {operation}")
    if list(namespaces) != sorted(namespaces):
        problems.append("namespaces is not sorted")
    if list(operations) != sorted(operations):
        problems.append("operations is not sorted")
    arns = document.get("resourceArns", {})
    if not isinstance(arns, dict) or not all(
            namespace in namespaces and isinstance(types, dict) and types and all(
                isinstance(name, str) and name and isinstance(arn, str) and arn.startswith("arn:${Partition}:")
                for name, arn in types.items())
            for namespace, types in arns.items()):
        problems.append("resourceArns is not an ARN for each resource type of namespaces the file reads")
        arns = {}
    problems += _request_tag_action_problems(document.get("requestTagActions", {}), operations)
    for operation, entry in operations.items():
        if not OPERATION_RE.match(operation) or namespace_of(operation) not in namespaces:
            problems.append(f"{operation!r} is not an operation of a namespace the file reads")
            continue
        kinds = [kind for kind in ("tags", "tagKeys", "notRead") if kind in entry]
        if not kinds or ("notRead" in kinds and len(kinds) > 1):
            problems.append(f"{operation} is neither read for its tags or tag keys nor notRead, or is both")
            continue
        tagging = entry.get("tagging")
        if not isinstance(tagging, list) or not all(
                isinstance(action, str) and OPERATION_RE.match(action) for action in tagging):
            problems.append(f"{operation} has no usable tagging")
            continue
        if (not tagging and entry.get("requestTags") is not True
                and not any(isinstance(member, dict) and member.get("tagging") for member in entry.get("tags", []))):
            problems.append(f"{operation} needs no tagging action and its own action takes no tags of the request")
            continue
        if "taggedThrough" in entry and not _through_holds(operation, entry, kinds,
                                                           namespaces.get(namespace_of(operation), [])):
            problems.append(f"{operation} needs {entry['taggedThrough']!r}, not the actions of its namespace's tagging "
                            f"operation, each with that operation, the APIs it is needed for and the clients of the "
                            f"namespace it is needed in, beside tags it reads")
            continue
        if "sharedKeys" in entry and not _shared_keys_hold(entry):
            problems.append(f"{operation} gives {entry['sharedKeys']!r} as sharedKeys, not sorted keys of the request "
                            f"for tagging actions it checks")
            continue
        if (set(entry) - {"tagging", "createAction", "requestTags", "requestTagKeys", "requestTagNames", "anyResource",
                          "anyTagging", "onOperation", "resourceTagsOnCreate", "taggedThrough", "sharedKeys", *kinds}
                or entry.get("createAction", True) is not True or entry.get("requestTags", True) is not True
                or entry.get("anyResource", True) is not True or entry.get("anyTagging", True) is not True
                or entry.get("resourceTagsOnCreate", True) is not True):
            problems.append(f"{operation} carries an unknown field")
            continue
        if "requestTagNames" in entry:
            names = entry["requestTagNames"]
            pair = isinstance(names, dict) and set(names) == {"tag", "keys"} and all(
                isinstance(value, str) for value in names.values())
            given = typed_request_tag_pairs().get(namespace_of(operation))
            if not pair or given is None or names != {"tag": given["tag"], "keys": given["keys"]}:
                problems.append(f"{operation} reads the request's tags under {names!r}, not the key pair a vendored "
                                f"source gives its namespace (TYPED_REQUEST_TAG_FETCHERS)")
            elif entry.get("requestTags") is not True:
                problems.append(f"{operation} reads the request's tags under {names!r}, while its own action takes "
                                f"no request tags")
        if entry.get("requestTagKeys", []) != vendored_request_tag_keys(operation) or (
                "requestTagKeys" in entry and not entry.get("requestTags")):
            problems.append(f"{operation} reads the request's tags as {entry.get('requestTagKeys', [])}, not the keys "
                            f"REQUEST_TAG_KEY_SOURCES gives an operation whose own action takes them")
        measured = MEASURED_ON_OPERATION.get(operation)
        if (entry.get("onOperation", False) is not (measured is not None)
                or measured is not None and (tagging != [measured[0]] or "tags" not in kinds)):
            problems.append(f"{operation} tagging scope differs from MEASURED_ON_OPERATION")
        tagged_new = MEASURED_RESOURCE_TAGS_ON_CREATE.get(operation)
        if (entry.get("resourceTagsOnCreate", False) is not (tagged_new is not None)
                or tagged_new is not None and (tagging != [tagged_new[0]] or "tags" not in kinds)):
            problems.append(f"{operation} resource tags on create differ from MEASURED_RESOURCE_TAGS_ON_CREATE")
        granted = (vendored_entry(operation) or {}).get("grantedOn") if "tags" in kinds else None
        if entry.get("anyResource", False) != (granted == "*"):
            problems.append(f"{operation} is {'' if entry.get('anyResource') else 'not '}checked on any resource, "
                            f"while TAG_ACTION_SOURCES {'grants' if granted == '*' else 'does not grant'} its tagging "
                            f"actions on *")
        either = vendored_either(operation) if "tags" in kinds else None
        given = either is not None and sorted(either) == sorted(tagging)
        if entry.get("anyTagging", False) != (len(tagging) > 1 and given):
            problems.append(f"{operation} is {'' if entry.get('anyTagging') else 'not '}let through on any one of its "
                            f"tagging actions, while its API reference ({TAG_MEMBER_DESCRIPTIONS.name}) "
                            f"{'gives' if given else 'does not give'} them as either of them")
        if "tagKeys" in kinds:
            if entry.get("requestTags") is not True:
                problems.append(f"{operation} reads the keys of the tags it removes, though its own action takes no "
                                f"tags of the request")
            listed = entry["tagKeys"]
            if not isinstance(listed, list) or not listed:
                problems.append(f"{operation} reads no list of tag keys")
                continue
            for member in listed:
                problems += _key_member_problems(operation, member)
            if "tags" not in kinds:
                continue
        if kinds[0] != "tags":
            if not isinstance(entry[kinds[0]], str) or not entry[kinds[0]]:
                problems.append(f"{operation} gives no reason for {kinds[0]}")
            continue
        if len(tagging) > 1 and vendored_tagging(operation) != tagging and either != tagging:
            problems.append(f"{operation} reads its tags for {tagging}, not one tagging action or the ones "
                            f"TAG_ACTION_SOURCES or its API reference give")
        members = entry["tags"]
        if not isinstance(members, list) or not members:
            problems.append(f"{operation} reads no tags")
            continue
        for member in members:
            problems += _member_problems(operation, member)
            if isinstance(member, dict) and "resourceType" in member and namespace_of(operation) not in arns:
                problems.append(f"{operation}: resourceArns has no resource types of {namespace_of(operation)}")
    return problems


def _header_member_problems(operation: str, member: dict) -> list[str]:
    path, header, applied = member.get("member"), member.get("header"), member.get("when")
    if (not isinstance(path, str) or not re.fullmatch(r"\w+", path) or not isinstance(header, str)
            or not re.fullmatch(r"[a-z0-9-]+", header) or member.get("encoding") != "query"):
        return [f"{operation} reads {member!r}, which is no header holding a tag set encoded as a query string"]
    problems = []
    if applied is not None and (not isinstance(applied, dict) or set(applied) != {"header", "is"}
                                or not all(isinstance(value, str) and value for value in applied.values())):
        problems.append(f"{operation}: the tags in {header} are applied when {applied!r}, which names no header and "
                        f"value")
    if set(member) - {"member", "header", "encoding", "when"}:
        problems.append(f"{operation}: the tags in {header} carry an unknown field")
    return problems


def _member_problems(operation: str, member: object) -> list[str]:
    if isinstance(member, dict) and "header" in member:
        return _header_member_problems(operation, member)
    path = member.get("member") if isinstance(member, dict) else None
    if not isinstance(path, str) or not MEMBER_PATH_RE.match(path) or not re.search(r"(\[\w*]|\{})$", path):
        return [f"{operation} reads {member!r}, which is no path to a tag list or map"]
    problems = []
    query = member.get("query")
    if query is not None and (not isinstance(query, str) or not MEMBER_PATH_RE.match(query)
                              or query.endswith("}") != path.endswith("}")):
        problems.append(f"{operation}: the tags at {path} go by {query!r} in the Query protocol, which is no path")
    pair = [member.get("key"), member.get("value")]
    if path.endswith("]") and not all(isinstance(name, str) and name for name in pair):
        problems.append(f"{operation}: the tag list at {path} names no key and value")
    if path.endswith("}") and pair != [None, None]:
        problems.append(f"{operation}: the tag map at {path} names a key and value")
    kind = member.get("resourceType")
    if kind is not None and (not isinstance(kind, str) or not kind or "]." not in path):
        problems.append(f"{operation}: the tags at {path} name {kind!r} as their resource type, "
                        f"though they are no list of tag specifications")
    own = member.get("tagging")
    if own is not None and (not isinstance(own, list) or len(own) != 1
                            or vendored_scoped(operation).get(own[0]) != _steps(path)[-1]):
        problems.append(f"{operation}: the tags at {path} need {own!r} alone, not the tagging action "
                        f"{TAG_MEMBER_DESCRIPTIONS.name} checks for that member alone")
    numbering = member.get("queryNumbering")
    if numbering is not None and not _numbering_holds(numbering, path.endswith("}")):
        problems.append(f"{operation}: the tags at {path} are numbered in the Query protocol as {numbering!r}, which "
                        f"is not whether they are flattened and, for a map, its entries' key and value")
    if not _model_path_holds(member.get("modelPath"), path):
        problems.append(f"{operation}: the tags at {path} go by {member.get('modelPath')!r} in the model, which is no "
                        f"path of the same steps")
    if set(member) - {"member", "modelPath", "key", "value", "query", "queryNumbering", "resourceType", "tagging"}:
        problems.append(f"{operation}: the tags at {path} carry an unknown field")
    return problems


def all_tagging(entry: dict) -> list[str]:
    """Every tagging action an entry of the file needs: its own, and the ones a member needs for its tags alone, as
    the reference lists them."""
    return sorted(set(entry["tagging"]) | {action for member in entry.get("tags", []) if isinstance(member, dict)
                                           for action in member.get("tagging", [])})


def _key_member_problems(operation: str, member: object) -> list[str]:
    path = member.get("member") if isinstance(member, dict) else None
    if not isinstance(path, str) or not re.match(r"^\w+\[\w*]$", path):
        return [f"{operation} reads {member!r}, which is no path to a top-level list of tag keys"]
    problems = []
    query = member.get("query")
    if query is not None and (not isinstance(query, str) or not re.match(r"^\w+\[\w*]$", query)):
        problems.append(f"{operation}: the tag keys at {path} go by {query!r} in the Query protocol, which is no path")
    if member.get("location", "querystring") != "querystring":
        problems.append(f"{operation}: the tag keys at {path} are in {member.get('location')!r}, which this file does "
                        f"not read")
    key = member.get("key")
    if key is not None and (not isinstance(key, str) or not re.fullmatch(r"\w+", key, re.ASCII)
                            or "location" in member):
        problems.append(f"{operation}: the tag keys at {path} are each a structure's {key!r}, which is no member name, "
                        f"or one in the query string, which holds no structure")
    numbering = member.get("queryNumbering")
    if numbering is not None and not _numbering_holds(numbering, False):
        problems.append(f"{operation}: the tag keys at {path} are numbered in the Query protocol as {numbering!r}, "
                        f"which is not whether they are flattened")
    if not _model_path_holds(member.get("modelPath"), path):
        problems.append(f"{operation}: the tag keys at {path} go by {member.get('modelPath')!r} in the model, which is "
                        f"no path of the same steps")
    if set(member) - {"member", "modelPath", "query", "queryNumbering", "location", "key"}:
        problems.append(f"{operation}: the tag keys at {path} carry an unknown field")
    return problems


def _model_path_holds(model_path: object, path: str) -> bool:
    """Whether a member's `modelPath` is absent, or a path taking the same steps as `path` by other names."""
    if model_path is None:
        return True
    shape = re.compile(r"\w+")
    return (isinstance(model_path, str) and bool(MEMBER_PATH_RE.match(model_path))
            and model_path.lower() != path.lower()
            and shape.sub("", re.sub(r"\[[^]]*]", "[]", model_path)) == shape.sub("", re.sub(r"\[[^]]*]", "[]", path)))


def _numbering_holds(numbering: object, is_map: bool) -> bool:
    """Whether a member's `queryNumbering` is whether it is flattened, and for a map its entries' key and value."""
    fields = {"flattened", "key", "value"} if is_map else {"flattened"}
    return isinstance(numbering, dict) and set(numbering) == fields \
        and isinstance(numbering["flattened"], bool) \
        and all(isinstance(numbering[field], str) and re.fullmatch(r"\w+", numbering[field]) for field in fields - {
            "flattened"})


def derive(document: dict, data: Path) -> list[str]:
    """Where the members the file gives differ from what botocore gives for the models it names, and where the vendored
    descriptions and Query names were fetched for other members or clients than the file's operations need."""
    problems: list[str] = (description_problems(requests_for(
        {operation: all_tagging(entry) for operation, entry in document["operations"].items()}, document["namespaces"],
        data, {operation for operation, entry in document["operations"].items() if entry.get("requestTags")}))
        + query_name_problems(document["namespaces"], data))
    for operation, entry in document["operations"].items():
        models = load_models(data, set(document["namespaces"][namespace_of(operation)]))
        upstream = {"tagging": all_tagging(entry), "createAction": entry.get("createAction", False),
                    "requestTags": entry.get("requestTags", False),
                    **({"requestTagNames": entry["requestTagNames"]} if "requestTagNames" in entry else {}),
                    **({"sharedKeys": entry["sharedKeys"]} if "sharedKeys" in entry else {})}
        # The actions the file says the operation needs as its tagging operation does, which the reference listed for
        # both, stand for what it lists, which --check does not read.
        recorded = {through.get("action") for through in entry.get("taggedThrough", []) if isinstance(through, dict)}
        try:
            expected = entry_for(operation, upstream, models, lambda key: recorded)
        except ValueError as e:
            problems.append(str(e))
            continue
        if expected != entry:
            problems.append(f"{operation}: the file has {json.dumps(entry)}, botocore gives {json.dumps(expected)}")
    return problems


def verify_tag_action_sources() -> list[str]:
    """A vendored source (`TAG_ACTION_SOURCES`) whose page AWS has changed."""
    return verify_vendored_sources(TAG_ACTION_SOURCES, TAG_ACTION_FETCHERS)


def verify_vendored_inputs() -> list[str]:
    """A vendored input read for every namespace (`TAG_MEMBER_DESCRIPTIONS`, `QUERY_NAMES`) whose pages or botocore
    releases now say something else."""
    untrue = []
    for fetcher, path in ((fetch_tag_member_descriptions, TAG_MEMBER_DESCRIPTIONS), (fetch_query_member_names,
                                                                                    QUERY_NAMES)):
        source = json.loads(path.read_text(encoding="utf-8"))
        try:
            changed = fetcher.stale(source, *fetcher.fetch_all())
        except OSError as e:
            raise OSError(f"could not read what {path.name} was copied from ({e})") from e
        except ValueError as e:
            # Wording or a layout the fetcher does not know is a change in what it was copied from, not an outage.
            untrue.append(f"what {path.name} was copied from no longer reads as it did ({e}): run "
                          f"{source['_source']['fetcher']}")
            continue
        if changed:
            untrue.append(f"what {path.name} was copied from no longer says what it holds: run "
                          f"{source['_source']['fetcher']}")
    return untrue


def request_tag_action_changes(documents: list[dict], document: dict) -> list[str]:
    """Where the reference lists a key for a request's tags on other actions of the file than it gives."""
    actual = request_tag_actions(documents, document["operations"])
    return [f"AWS lists {prefix}${{TagKey}} otherwise than the file for "
            f"{', '.join(sorted(set(actions) ^ set(actual.get(prefix, []))))}"
            for prefix, actions in document.get("requestTagActions", {}).items() if actions != actual.get(prefix)]


def verify_against(vendored: dict, upstream: dict[str, dict], arns: dict[str, dict[str, str]] | None = None,
                   listed: dict[str, set[str]] | None = None) -> tuple[list[str], list[str]]:
    """What the file claims and AWS does not, and the operations AWS has added since. `arns` are the resource
    ARNs AWS gives the namespaces the file has them for, and `listed` the actions the reference lists for each
    operation (`listed_actions`)."""
    untrue: list[str] = []
    for namespace, types in vendored.get("resourceArns", {}).items():
        changed = [] if arns is None else sorted(name for name, arn in types.items()
                                                 if arns.get(namespace, {}).get(name) != arn)
        if changed:
            untrue.append(f"AWS no longer gives {namespace}'s {', '.join(changed)} the ARN the file does")
    for operation, entry in vendored["operations"].items():
        actual = upstream.get(operation)
        if actual is None:
            untrue.append(f"AWS no longer lists a tagging action for {operation}, nor gives its own action the "
                          f"request's tags")
        elif actual["tagging"] != all_tagging(entry):
            untrue.append(f"AWS lists {actual['tagging']} for {operation}, not {all_tagging(entry)}")
        elif actual["createAction"] != entry.get("createAction", False):
            untrue.append(f"AWS's tagging action for {operation} {'takes' if actual['createAction'] else 'no longer takes'} "
                          f"the CreateAction key")
        elif actual["requestTags"] != entry.get("requestTags", False):
            untrue.append(f"AWS's own action for {operation} {'takes' if actual['requestTags'] else 'no longer takes'} "
                          f"the request's tags")
        elif actual.get("requestTagNames") != entry.get("requestTagNames"):
            untrue.append(f"AWS's actions for {operation} take the request's tags under "
                          f"{actual.get('requestTagNames') or 'aws:RequestTag and aws:TagKeys'}, not "
                          f"{entry.get('requestTagNames') or 'aws:RequestTag and aws:TagKeys'}")
        elif actual.get("sharedKeys", {}) != entry.get("sharedKeys", {}):
            untrue.append(f"AWS gives the tagging actions of {operation} the keys of its request "
                          f"{actual.get('sharedKeys') or 'none'}, not {entry.get('sharedKeys') or 'none'}")
        elif not set(actual["clients"]) <= set(vendored["namespaces"][namespace_of(operation)]):
            untrue.append(f"AWS lists {operation} for {actual['clients']}, which the file does not read")
        for through in entry.get("taggedThrough", []) if listed is not None else []:
            if through["action"] not in listed.get(operation, set()) \
                    or through["action"] not in listed.get(through["operation"], set()):
                untrue.append(f"AWS no longer lists {through['action']} for {operation} and for "
                              f"{through['operation']}")
    added = sorted(operation for operation in upstream
                   if namespace_of(operation) not in vendored.get("notCovered", {})
                   and operation not in vendored["operations"])
    return untrue, added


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
            documents, provenance = fetch_references(args.source_dir)
            listed = tag_on_create_operations(documents)
            scopes = rest_scopes(resolve_botocore_data(args.botocore_data)[0])
            upstream = with_shared_keys(with_stated_tagging(with_rest_operations(listed, documents, {
                client: {operation.split(":", 1)[1] for operation in document["operations"]
                         if namespace_of(operation) == namespace and operation not in listed}
                for client, namespace in scopes.items() if client in document["namespaces"].get(namespace, [])},
                scopes), documents), documents)
            arns = resource_arns(documents, set(document.get("resourceArns", {})))
        except (OSError, ValueError) as e:
            print(f"error: could not read the Service Reference ({e})", file=sys.stderr)
            return 2
        try:
            sources = (verify_tag_action_sources()
                       + verify_vendored_sources(REQUEST_TAG_KEY_SOURCES, REQUEST_TAG_KEY_FETCHERS)
                       + verify_vendored_sources(REQUEST_TAG_ACTION_SOURCES, REQUEST_TAG_ACTION_FETCHERS)
                       + [problem for fetcher in TYPED_REQUEST_TAG_FETCHERS + tuple(GUIDE_TAGGING_FETCHERS.values())
                          for problem in fetcher.problems(fetcher.read_pages())]
                       + verify_vendored_inputs()
                       + request_tag_key_problems(documents, upstream)
                       + request_tag_action_changes(documents, document)
                       + stated_tagging_problems(documents, upstream))
        except OSError as e:
            print(f"error: {e}", file=sys.stderr)
            return 2
        untrue, added = verify_against(document, upstream, arns, listed_actions(documents))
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
