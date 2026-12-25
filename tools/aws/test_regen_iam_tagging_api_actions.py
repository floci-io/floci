#!/usr/bin/env python3
"""Tests for regen_iam_tagging_api_actions.py, on Service Reference documents and vendored records in AWS's shape."""
from __future__ import annotations

import copy
import json

import pytest

import fetch_tagging_api_request_keys as f
import regen_iam_tagging_api_actions as g

REQUEST_TAG = "aws:RequestTag/${TagKey}"
TAG_KEYS = "aws:TagKeys"
TAGS_FORMAT = "arn:${Partition}:apigateway:${Region}::/tags/${UrlEncodedResourceARN}"


def action(name: str, *resources: str, keys: tuple[str, ...] = (), tagging: bool = True, plane: bool = False) -> dict:
    found = {"Name": name, "Annotations": {"Properties": {"IsTaggingOnly": tagging, "IsDataPlane": plane}},
             "Resources": [{"Name": resource} for resource in resources]}
    if keys:
        found["ActionConditionKeys"] = list(keys)
    return found


def operation(name: str, *actions: str, clients: tuple[str, ...] = ()) -> dict:
    return {"Name": name, "AuthorizedActions": [dict(zip(("Service", "Name"), a.split(":", 1))) for a in actions],
            "SDK": [{"Name": client} for client in clients]}


def document(name: str, actions: list[dict], resources: dict[str, list[str]] | None = None,
             operations: list[dict] | None = None) -> dict:
    return {"Name": name, "Actions": actions, "Operations": operations or [],
            "Resources": [{"Name": kind, "ConditionKeys": keys} for kind, keys in (resources or {}).items()]}


DOCUMENTS = [
    document("ecs", [action("TagResource", "cluster", keys=(REQUEST_TAG, TAG_KEYS)),
                     action("UntagResource", "cluster", keys=(TAG_KEYS,)),
                     action("RunTask", "cluster", tagging=False)]),
    document("sqs", [action("TagQueue", "queue", keys=(REQUEST_TAG, TAG_KEYS)),
                     action("UntagQueue", "queue", keys=(TAG_KEYS,)),
                     action("SendMessage", "queue", tagging=False)]),
    document("ec2", [action("CreateTags", "instance", keys=("ec2:CreateAction",)),
                     action("DeleteTags", "instance", keys=(TAG_KEYS,))],
             {"instance": [REQUEST_TAG, "aws:ResourceTag/${TagKey}", TAG_KEYS]}),
    document("s3", [action("PutBucketTagging", "bucket"), action("TagResource", "bucket", keys=(REQUEST_TAG, TAG_KEYS)),
                    action("UntagResource", "bucket", keys=(TAG_KEYS,)), action("GetBucketTagging", "bucket",
                                                                                 tagging=False),
                    action("PutObjectTagging", "object", "accesspointobject", plane=True),
                    action("DeleteObjectTagging", "object", "accesspointobject", plane=True),
                    action("ReplicateTags", "object")],
             operations=[operation("DeleteBucketTagging", "s3:PutBucketTagging")]),
    document("logs", [action("TagLogGroup", "log-group"), action("TagResource", "log-group"),
                      action("UntagLogGroup", "log-group"), action("UntagResource", "log-group")]),
    document("lambda", [action("TagResource", "function"), action("UntagResource", "function")]),
    document("media", [action("LabelResource", "flow", "output"), action("UntagResource", "flow")]),
    document("servicediscovery", [action("TagResource", keys=(REQUEST_TAG, TAG_KEYS)),
                                  action("UntagResource", keys=(TAG_KEYS,))]),
    document("apigateway", [action("PUT", "Tags", keys=(REQUEST_TAG, TAG_KEYS), tagging=False),
                            action("POST", keys=(REQUEST_TAG, TAG_KEYS), tagging=False),
                            action("DELETE", "Tags", keys=(REQUEST_TAG, TAG_KEYS), tagging=False),
                            action("PATCH", "RestApi", keys=(TAG_KEYS,), tagging=False)],
             {"Tags": [REQUEST_TAG]},
             operations=[operation("TagResource", "apigateway:PATCH", "apigateway:POST", "apigateway:PUT",
                                   clients=("apigateway", "apigatewayv2")),
                         operation("UntagResource", "apigateway:DELETE", "apigateway:PATCH",
                                   clients=("apigateway", "apigatewayv2"))]),
    document("glue", [action("TagResource", "connection", "job"), action("UntagResource", "connection", "job"),
                      action("GetConnection", "connection", tagging=False)]),
    document("scheduler", [action("TagResource", "schedule-group"), action("UntagResource", "schedule-group")]),
    document("elasticloadbalancing", [action("AddTags", "loadbalancer/app/"), action("RemoveTags", "loadbalancer/app/"),
                                      action("TagResource", "proxy"), action("UntagResource", "proxy")]),
    document("kinesisvideo", [action("TagResource", "channel", "stream"), action("TagStream", "stream"),
                              action("UntagResource", "channel", "stream"), action("UntagStream", "stream")]),
    document("rds", [action("AddTagsToResource", "db"), action("RemoveTagsFromResource", "db"),
                     action("AddTagsToDataGroup")]),
]

ARN_FORMATS = {
    "ecs": {"cluster": "arn:${Partition}:ecs:${Region}:${Account}:cluster/${ClusterName}"},
    "sqs": {"queue": "arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"},
    "ec2": {"instance": "arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}"},
    "s3": {"bucket": "arn:${Partition}:s3:::${BucketName}",
           "object": "arn:${Partition}:s3:::${BucketName}/${ObjectName}",
           "accesspointobject": "arn:${Partition}:s3:${Region}:${Account}:accesspoint/${AccessPointName}/object/"
                                "${ObjectName}"},
    "logs": {"log-group": "arn:${Partition}:logs:${Region}:${Account}:log-group:${LogGroupName}"},
    "lambda": {"function": "arn:${Partition}:lambda:${Region}:${Account}:function:${FunctionName}"},
    "media": {"flow": "arn:${Partition}:media:${Region}:${Account}:flow:${FlowId}",
              "output": "arn:${Partition}:media:${Region}:${Account}:output:${OutputId}"},
    "servicediscovery": {"namespace": "arn:${Partition}:servicediscovery:${Region}:${Account}:namespace/${Id}"},
    "apigateway": {"Tags": TAGS_FORMAT, "RestApi": "arn:${Partition}:apigateway:${Region}::/restapis/${RestApiId}",
                   "Api": "arn:${Partition}:apigateway:${Region}::/apis/${ApiId}"},
    "glue": {"connection": "arn:${Partition}:glue:${Region}:${Account}:connection/${ConnectionName}",
             "job": "arn:${Partition}:glue:${Region}:${Account}:job/${JobName}"},
    "scheduler": {"schedule": "arn:${Partition}:scheduler:${Region}:${Account}:schedule/${GroupName}/${ScheduleName}",
                  "schedule-group": "arn:${Partition}:scheduler:${Region}:${Account}:schedule-group/${GroupName}"},
    "elasticloadbalancing": {
        "loadbalancer/app/": "arn:${Partition}:elasticloadbalancing:${Region}:${Account}:loadbalancer/app/${Name}/${Id}",
        "proxy": "arn:${Partition}:elasticloadbalancing:${Region}:${Account}:proxy/${Name}"},
    "kinesisvideo": {"channel": "arn:${Partition}:kinesisvideo:${Region}:${Account}:channel/${ChannelName}",
                     "stream": "arn:${Partition}:kinesisvideo:${Region}:${Account}:stream/${StreamName}"},
    "rds": {"db": "arn:${Partition}:rds:${Region}:${Account}:db:${DbInstanceName}",
            "data-group": "arn:${Partition}:rds:${Region}:${Account}:data-group:${DataGroupId}"},
}

ROUTES = {"models": {
    "apigateway": {"operations": [["TagResource", {"method": "PUT", "requestUri": "/tags/{resource_arn+}"}],
                                  ["UntagResource", {"method": "DELETE", "requestUri": "/tags/{resource_arn+}"}],
                                  ["GetRestApi", {"method": "GET", "requestUri": "/restapis/{restapi_id}"}]]},
    "apigatewayv2": {"operations": [["TagResource", {"method": "POST", "requestUri": "/v2/tags/{resource-arn}"}],
                                    ["UntagResource", {"method": "DELETE", "requestUri": "/v2/tags/{resource-arn}"}],
                                    ["GetApi", {"method": "GET", "requestUri": "/v2/apis/{apiId}"}],
                                    ["GetPortal", {"method": "GET", "requestUri": "/v2/portals/{portalId}"}]]},
}}

PERMISSIONS = {"operations": [
    {"operation": "TagResources", "side": "tag",
     "example": {"namespace": "ec2", "type": "instance", "permissions": ["tag:TagResources", "ec2:CreateTags"]},
     "also": [{"namespace": "s3", "type": "bucket", "action": "s3:GetBucketTagging",
               "sentence": "For example, to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging "
                           "permission."}]},
    {"operation": "UntagResources", "side": "untag",
     "example": {"namespace": "ec2", "type": "instance", "permissions": ["tag:UntagResources", "ec2:DeleteTags"]},
     "also": [{"namespace": "glue", "type": "connection", "action": "glue:GetConnection",
               "sentence": "For example, to untag AWS Glue Connection, you must also have the glue:GetConnection "
                           "permission."}]},
]}

AUTHORIZED_BY_METHOD = {"apigateway": ["GetRestApi", "TagResource", "UntagResource"]}

OPERATIONS = {"apigateway:TagResource": {"resources": [{"type": "Tags"}, {"type": "Tags"}]},
              "apigateway:UntagResource": {"resources": [{"type": "Tags"}]}}


def request_keys(documents: list[dict]) -> dict:
    """The request-tag keys of the actions and types of the mapped ones of `documents`, as the fetcher vendors them."""
    mapped = {each["Name"]: each for each in documents if each["Name"] in ARN_FORMATS}
    return f.request_keys(mapped, f.also_actions(PERMISSIONS, EXCEPTIONS), set(AUTHORIZED_BY_METHOD))


# The Smithy specification's default operations and the services whose models carry the trait: with the default names,
# with one the trait names itself, and with the default ones disabled.
SMITHY = {"operations": [{"side": "tag", "member": "tagApi", "default": "TagResource"},
                         {"side": "untag", "member": "untagApi", "default": "UntagResource"}],
          "services": [{"namespace": "ecs", "tagEnabled": {}},
                       {"namespace": "servicediscovery", "tagEnabled": {"tagOnCreate": True}},
                       {"namespace": "elasticloadbalancing", "tagEnabled": {}},
                       {"namespace": "lambda", "tagEnabled": {"disableDefaultOperations": True}},
                       {"namespace": "media", "tagEnabled": {"apiConfig": {"tagApi": "com.example#LabelResource"}}}]}


def record(kind: str, **fields) -> dict:
    return {"kind": kind, **fields, "url": f"https://docs.aws.amazon.com/{kind}.md", "sentences": [f"{kind} says so."]}


EXCEPTIONS = {"exceptions": [
    record("anyOf", namespace="s3", type="bucket", side="tag", actions=["s3:PutBucketTagging"]),
    record("anyOf", namespace="s3", type="bucket", side="tag", actions=["s3:TagResource"]),
    record("anyOf", namespace="s3", type="bucket", side="untag", actions=["s3:UntagResource"]),
    record("anyOf", namespace="logs", type="log-group", side="tag", actions=["logs:TagResource", "logs:TagLogGroup"]),
    record("anyOf", namespace="logs", type="log-group", side="untag",
           actions=["logs:UntagLogGroup", "logs:UntagResource"]),
    record("notCandidate", namespace="kinesisvideo", type="stream", side="tag", action="kinesisvideo:TagResource",
           instead="kinesisvideo:TagStream"),
    record("notCandidate", namespace="kinesisvideo", type="stream", side="untag", action="kinesisvideo:UntagResource",
           instead="kinesisvideo:UntagStream"),
    record("candidate", namespace="s3", type="bucket", side="untag", action="s3:PutBucketTagging",
           operation="DeleteBucketTagging"),
    record("also", namespace="apigateway", type="*", sides=["tag", "untag"], action="apigateway:PATCH"),
    record("operation", namespace="apigateway", side="tag", operation="TagResource"),
    record("operation", namespace="apigateway", side="untag", operation="UntagResource"),
]}

TAG_ON_CREATE = {"namespaces": {"apigateway": ["apigateway", "apigatewayv2"]}}

INPUTS = {"arnFormats": ARN_FORMATS, "operations": OPERATIONS, "authorizedByMethod": AUTHORIZED_BY_METHOD,
          "permissions": PERMISSIONS, "routes": ROUTES, "tagOnCreate": TAG_ON_CREATE, "smithy": SMITHY,
          "requestKeys": request_keys(DOCUMENTS), "exceptions": EXCEPTIONS}


def inputs(**changes) -> dict:
    return {**copy.deepcopy(INPUTS), **changes}


@pytest.fixture
def built() -> dict:
    document, problems = g.build(DOCUMENTS, "test", inputs())
    assert problems == []
    return document


def sides(**changes) -> tuple[dict[str, str], list[str]]:
    given = inputs(**changes)
    return g.action_sides(given["permissions"], given["smithy"], g.exceptions_of(given["exceptions"]))


def test_an_action_takes_its_side_from_the_vendored_sources_alone():
    """The tagging API pages' examples, the operations the Smithy models give, and the page records: no name or
    description decides one, so SQS's, Glue's and Lambda's, which no source names, have none."""
    found, problems = sides()
    assert problems == []
    assert found == {
        "ec2:CreateTags": "tag", "ec2:DeleteTags": "untag",
        "ecs:TagResource": "tag", "ecs:UntagResource": "untag",
        "servicediscovery:TagResource": "tag", "servicediscovery:UntagResource": "untag",
        "elasticloadbalancing:TagResource": "tag", "elasticloadbalancing:UntagResource": "untag",
        "media:LabelResource": "tag", "media:UntagResource": "untag",
        "s3:PutBucketTagging": "tag", "s3:TagResource": "tag", "s3:UntagResource": "untag",
        "logs:TagResource": "tag", "logs:TagLogGroup": "tag", "logs:UntagLogGroup": "untag",
        "logs:UntagResource": "untag",
        "kinesisvideo:TagResource": "tag", "kinesisvideo:TagStream": "tag", "kinesisvideo:UntagResource": "untag",
        "kinesisvideo:UntagStream": "untag"}


def test_a_service_s_default_operations_are_the_ones_the_specification_names():
    """The generator holds no default name of its own: another name in the vendored specification is another action."""
    smithy = copy.deepcopy(SMITHY)
    smithy["operations"][0]["default"] = "TagIt"
    found, _ = sides(smithy=smithy)
    assert found["ecs:TagIt"] == "tag" and "ecs:TagResource" not in found
    assert found["media:LabelResource"] == "tag"  # its trait's own


def test_a_service_whose_trait_disables_the_default_operations_has_none_but_those_it_names():
    assert g.smithy_operations({"tagEnabled": {"disableDefaultOperations": True}}, SMITHY["operations"]) == {}
    assert g.smithy_operations({"tagEnabled": {"disableDefaultOperations": True,
                                               "apiConfig": {"untagApi": "com.example#Unlabel"}}},
                               SMITHY["operations"]) == {"untag": "Unlabel"}


def test_an_action_two_sources_give_different_sides_stops_the_sync_and_the_check(built):
    exceptions = copy.deepcopy(EXCEPTIONS)
    exceptions["exceptions"].append(record("anyOf", namespace="ecs", type="cluster", side="untag",
                                           actions=["ecs:TagResource"]))
    wanted = "the vendored sources give ecs:TagResource both sides"
    _, problems = g.build(DOCUMENTS, "test", inputs(exceptions=exceptions))
    assert any(problem.startswith(wanted) for problem in problems)
    assert any(problem.startswith(wanted) for problem in g.derive(built, inputs(exceptions=exceptions)))


def test_a_type_none_of_whose_actions_has_a_side_is_undecided_and_has_no_entry(built):
    assert built["undecided"] == {
        "elasticloadbalancing": {"loadbalancer/app/": ["elasticloadbalancing:AddTags",
                                                       "elasticloadbalancing:RemoveTags"]},
        "glue": {"connection": ["glue:TagResource", "glue:UntagResource"],
                 "job": ["glue:TagResource", "glue:UntagResource"]},
        "lambda": {"function": ["lambda:TagResource", "lambda:UntagResource"]},
        "rds": {"db": ["rds:AddTagsToResource", "rds:RemoveTagsFromResource"]},
        "s3": {"accesspointobject": ["s3:DeleteObjectTagging", "s3:PutObjectTagging"],
               "object": ["s3:DeleteObjectTagging", "s3:PutObjectTagging", "s3:ReplicateTags"]},
        "scheduler": {"schedule-group": ["scheduler:TagResource", "scheduler:UntagResource"]},
        "sqs": {"queue": ["sqs:TagQueue", "sqs:UntagQueue"]}}
    for namespace, kinds in built["undecided"].items():
        assert not set(kinds) & set(built["namespaces"].get(namespace) or {})
    # A type the reference lists no tagging action for, a schedule or RDS's data group, is in neither.
    assert "schedule" not in built["undecided"]["scheduler"] and "data-group" not in built["undecided"]["rds"]


def test_a_type_with_only_some_actions_sided_stops_the_sync():
    """Checked for the sided one alone, it would refuse a caller allowed another action that tags it too."""
    documents = [d for d in DOCUMENTS if d["Name"] != "ecs"] + [
        document("ecs", [action("TagResource", "cluster"), action("UntagResource", "cluster"),
                         action("LabelCluster", "cluster")])]
    _, problems = g.build(documents, "test", inputs())
    assert problems == ["ecs cluster lists ['ecs:LabelCluster'], which no vendored source gives a side, beside "
                        "['ecs:TagResource', 'ecs:UntagResource']: add the page that says which it is"]


def test_the_check_fails_once_a_vendored_source_gives_an_undecided_type_s_action_a_side(built):
    smithy = copy.deepcopy(SMITHY)
    smithy["services"].append({"namespace": "glue", "tagEnabled": {}})
    problems = g.derive(built, inputs(smithy=smithy))
    assert "glue job is undecided, but the vendored sources give ['glue:TagResource', 'glue:UntagResource'] a side: " \
           "run make iam-tagging-api-actions-sync" in problems


def test_each_type_is_keyed_on_its_own_candidates(built):
    assert built["namespaces"]["elasticloadbalancing"] == {
        "proxy": {"tag": ["elasticloadbalancing:TagResource"], "untag": ["elasticloadbalancing:UntagResource"]}}
    assert built["namespaces"]["ecs"]["cluster"] == {
        "tag": ["ecs:TagResource"], "untag": ["ecs:UntagResource"],
        "requestKeys": {"ecs:TagResource": [REQUEST_TAG, TAG_KEYS], "ecs:UntagResource": [TAG_KEYS]}}


def test_request_keys_come_from_the_action_or_its_type(built):
    assert built["namespaces"]["ec2"]["instance"]["requestKeys"] == {"ec2:CreateTags": [REQUEST_TAG, TAG_KEYS],
                                                                     "ec2:DeleteTags": [REQUEST_TAG, TAG_KEYS]}
    assert "s3:PutBucketTagging" not in built["namespaces"]["s3"]["bucket"]["requestKeys"]


def test_an_action_api_gateway_also_needs_takes_its_own_request_keys_alone(built):
    # PATCH is checked on the resource itself, so the Tags type's keys are not its own.
    keys = built["namespaces"]["apigateway"]["*"]["requestKeys"]
    assert keys["apigateway:PATCH"] == [TAG_KEYS]
    assert keys["apigateway:PUT"] == [REQUEST_TAG, TAG_KEYS]


def test_the_check_fails_when_an_entry_drops_an_action_s_request_keys(built):
    # Without aws:TagKeys, a ForAllValues condition on the keys an UntagResources request removes would pass.
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["requestKeys"].pop("ecs:UntagResource")
    assert any(problem.startswith("ecs cluster gives the request keys") for problem in g.derive(edited, inputs()))


@pytest.mark.parametrize("action, keys", [
    ("ecs:TagResource", [REQUEST_TAG]),  # aws:TagKeys dropped from one action
    ("ecs:UntagResource", [REQUEST_TAG]),  # a key replaced by another
    ("ecs:UntagResource", [REQUEST_TAG, TAG_KEYS]),  # a key the reference does not list added
])
def test_the_check_fails_when_an_entry_alters_a_request_key(built, action, keys):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["requestKeys"][action] = keys
    assert any(problem.startswith("ecs cluster gives the request keys") for problem in g.derive(edited, inputs()))


def test_the_check_fails_on_the_request_keys_of_an_action_api_gateway_also_needs(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["apigateway"]["*"]["requestKeys"]["apigateway:PATCH"] = [REQUEST_TAG, TAG_KEYS]
    assert any(problem.startswith("apigateway * gives the request keys") for problem in g.derive(edited, inputs()))


def test_the_check_fails_on_an_action_whose_request_keys_are_not_vendored(built):
    keys = request_keys(DOCUMENTS)
    del keys["actions"]["ecs:UntagResource"]
    assert any("names ['ecs:UntagResource'], whose request keys" in problem
               for problem in g.derive(built, inputs(requestKeys=keys)))


def test_the_check_derives_request_keys_from_the_type_too(built):
    keys = request_keys(DOCUMENTS)
    keys["types"]["ec2"]["instance"] = [TAG_KEYS]
    assert any(problem.startswith("ec2 instance gives the request keys")
               for problem in g.derive(built, inputs(requestKeys=keys)))


def test_a_type_with_several_candidates_is_any_of_them_where_a_page_says_each_does(built):
    log_group = built["namespaces"]["logs"]["log-group"]
    assert log_group["tag"] == ["logs:TagLogGroup", "logs:TagResource"]
    assert log_group["untag"] == ["logs:UntagLogGroup", "logs:UntagResource"]
    assert "unmeasured" not in log_group


def test_a_type_with_a_candidate_no_any_of_record_names_stops_the_sync():
    exceptions = copy.deepcopy(EXCEPTIONS)
    # Another type's record gives TagLogGroup its side, and none says that it tags a log group beside TagResource.
    exceptions["exceptions"][3]["actions"].remove("logs:TagLogGroup")
    exceptions["exceptions"].append(record("anyOf", namespace="logs", type="destination", side="tag",
                                           actions=["logs:TagLogGroup"]))
    _, _, problems = g.build_namespaces(DOCUMENTS, inputs(exceptions=exceptions))
    assert any("logs log-group has several tag candidates" in problem for problem in problems)


def test_a_kinesis_video_stream_takes_only_the_stream_actions_its_api_reference_names(built):
    # "Adds one or more tags to a signaling channel only. Note : To tag streams, use the TagStream API instead."
    stream = built["namespaces"]["kinesisvideo"]["stream"]
    assert stream["tag"] == ["kinesisvideo:TagStream"] and stream["untag"] == ["kinesisvideo:UntagStream"]
    assert built["namespaces"]["kinesisvideo"]["channel"]["tag"] == ["kinesisvideo:TagResource"]


def test_a_not_candidate_record_the_reference_no_longer_bears_out_stops_the_sync():
    documents = [d for d in DOCUMENTS if d["Name"] != "kinesisvideo"] + [
        document("kinesisvideo", [action("TagResource", "channel", "stream"), action("UntagResource", "channel")])]
    _, _, problems = g.build_namespaces(documents, inputs())
    assert any("says kinesisvideo:TagResource is no tag candidate of kinesisvideo stream" in problem
               for problem in problems)


def test_a_one_sided_type_is_unmapped_on_its_missing_side(built):
    assert built["namespaces"]["media"] == {
        "flow": {"tag": ["media:LabelResource"], "untag": ["media:UntagResource"]},
        "output": {"tag": ["media:LabelResource"], "untag": []}}


def test_a_namespace_whose_tagging_actions_name_no_type_is_checked_on_any_resource(built):
    assert built["namespaces"]["servicediscovery"] == {"*": {
        "tag": ["servicediscovery:TagResource"], "untag": ["servicediscovery:UntagResource"], "on": "*",
        "requestKeys": {"servicediscovery:TagResource": [REQUEST_TAG, TAG_KEYS],
                        "servicediscovery:UntagResource": [TAG_KEYS]}}}


def methods(**changes) -> dict[str, str]:
    given = inputs(**changes)
    return g.method_types(given["authorizedByMethod"], given["operations"], given["arnFormats"],
                          g.exceptions_of(given["exceptions"]))


def test_a_namespace_authorized_by_method_is_the_authorized_actions_tables_with_its_operations_resource():
    """The namespaces are the table's `authorizedByMethod`, the type the resource its tagging and untagging operations
    are on in the request resources table: no ARN format is read for what it looks like."""
    assert methods() == {"apigateway": "Tags"}
    assert methods(authorizedByMethod={}) == {}
    with pytest.raises(ValueError, match="no ARN format for Tags"):
        methods(arnFormats={"apigateway": {"RestApi": ARN_FORMATS["apigateway"]["RestApi"]}})


def test_a_namespace_authorized_by_method_must_have_its_tagging_operations_on_one_resource():
    several = copy.deepcopy(OPERATIONS)
    several["apigateway:UntagResource"]["resources"].append({"type": "RestApi"})
    with pytest.raises(ValueError, match=r"resources \['RestApi', 'Tags'\], so which one"):
        methods(operations=several)
    with pytest.raises(ValueError, match="gives apigateway's UntagResource no resource"):
        methods(operations={"apigateway:TagResource": OPERATIONS["apigateway:TagResource"]})


def test_a_tagging_operation_the_authorized_actions_table_does_not_give_by_method_stops():
    with pytest.raises(ValueError, match="does not give apigateway UntagResource as authorized by method"):
        methods(authorizedByMethod={"apigateway": ["TagResource"]})


def test_a_url_encoded_arn_alone_makes_no_namespace_authorized_by_method():
    other = {"apigatewayv2": {"Tags": TAGS_FORMAT}}
    assert methods(arnFormats={**ARN_FORMATS, **other}) == {"apigateway": "Tags"}


def test_the_check_names_a_record_whose_type_the_request_resources_table_does_not_give(built):
    exceptions = copy.deepcopy(EXCEPTIONS)
    exceptions["exceptions"][0]["type"] = "buckets"
    assert any("gives s3 the type buckets, which the request resources table does not" in problem
               for problem in g.derive(built, inputs(exceptions=exceptions)))


def test_api_gateway_is_checked_by_each_client_s_method_on_its_tags_resource(built):
    entry = built["namespaces"]["apigateway"]["*"]
    assert entry["tag"] == ["apigateway:PUT"] and entry["untag"] == ["apigateway:DELETE"]
    assert entry["byPath"] == {"/apis/": {"tag": ["apigateway:POST"]}, "/portals/": {"tag": ["apigateway:POST"]}}
    assert entry["on"] == TAGS_FORMAT and "unmeasured" not in entry
    assert entry["requestKeys"]["apigateway:POST"] == [REQUEST_TAG, TAG_KEYS]


def test_each_prefix_only_the_second_client_s_routes_use_names_its_resources():
    # The clients iam-tag-on-create.json gives the namespace decide which client tags a resource, by the paths their
    # routes alone use: no prefix is written into the generator.
    clients = {"apigateway": ["apigateway", "apigatewayv2"]}
    assert g.other_clients("apigateway", ROUTES, clients) == {"/apis/": "apigatewayv2", "/portals/": "apigatewayv2"}
    routes = copy.deepcopy(ROUTES)
    routes["models"]["apigatewayv2"]["operations"][2][1]["requestUri"] = "/v2/restapis/{apiId}"
    assert g.other_clients("apigateway", routes, clients) == {"/portals/": "apigatewayv2"}
    assert g.other_clients("apigateway", ROUTES, {}) == {}


def test_api_gateway_also_needs_patch_on_the_resource_itself_to_tag_or_untag_it(built):
    # "To update the tags for a resource, the user must have PATCH permissions for that resource."
    entry = built["namespaces"]["apigateway"]["*"]
    assert entry["also"] == {"tag": ["apigateway:PATCH"], "untag": ["apigateway:PATCH"]}
    assert entry["alsoOn"] == "arn"


def test_api_gateway_s_clients_and_also_must_be_what_the_reference_lists_for_its_tagging_operations():
    documents = [d for d in DOCUMENTS if d["Name"] != "apigateway"] + [document("apigateway", next(
        d for d in DOCUMENTS if d["Name"] == "apigateway")["Actions"],
                                                                                operations=[
        operation("TagResource", "apigateway:POST", "apigateway:PUT", clients=("apigateway",)),
        operation("UntagResource", "apigateway:DELETE", "apigateway:PATCH", clients=("apigateway",))])]
    _, problems = g.build(documents, "test", inputs())
    assert any("lists apigateway's TagResource for the clients ['apigateway']" in problem for problem in problems)
    assert any("apigateway also needs apigateway:PATCH, which the reference does not list for both" in problem
               for problem in problems)


def test_api_gateway_s_operations_are_the_ones_its_records_name():
    """The method is that of the operation a page says tags or untags its resources; with no such page it stops."""
    exceptions = copy.deepcopy(EXCEPTIONS)
    exceptions["exceptions"][-2]["operation"] = "GetRestApi"
    exceptions["exceptions"][-1]["operation"] = "GetRestApi"
    entries, _ = g.by_method(ROUTES, ARN_FORMATS, {"apigateway": "Tags"}, {}, g.exceptions_of(exceptions), {}, {})
    assert entries["apigateway"]["*"]["tag"] == ["apigateway:GET"]
    exceptions["exceptions"].pop()
    with pytest.raises(ValueError, match="no operation record gives the operation that tags apigateway's resources"):
        g.build(DOCUMENTS, "test", inputs(exceptions=exceptions))


def test_the_check_derives_api_gateway_s_also_from_its_record(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["apigateway"]["*"].pop("alsoOn")
    assert "apigateway is not what its ARN formats, rest-routes.json and the vendored records give" in g.derive(
        edited, inputs())


def test_the_s3_bucket_is_any_of_its_native_actions_and_also_needs_reading_its_tags(built):
    bucket = built["namespaces"]["s3"]["bucket"]
    assert bucket["tag"] == ["s3:PutBucketTagging", "s3:TagResource"]
    assert bucket["untag"] == ["s3:PutBucketTagging", "s3:UntagResource"]
    assert bucket["also"] == {"tag": ["s3:GetBucketTagging"]}
    assert "sources" not in bucket


def test_untagging_a_bucket_needs_only_what_a_page_gives():
    """The TagResources page names s3:GetBucketTagging for tagging a bucket; no page names it for untagging one."""
    also = g.vendored_also(PERMISSIONS, g.exceptions_of(EXCEPTIONS))
    assert also[("s3", "bucket", "tag")] == ["s3:GetBucketTagging"]
    assert ("s3", "bucket", "untag") not in also


def test_a_candidate_record_naming_an_action_the_reference_does_not_mark_as_tagging_stops_the_sync():
    documents = [d for d in DOCUMENTS if d["Name"] != "s3"] + [
        document("s3", [action("TagResource", "bucket"), action("UntagResource", "bucket"),
                        action("PutBucketTagging", "bucket", tagging=False),
                        action("GetBucketTagging", "bucket", tagging=False)],
                 operations=[operation("DeleteBucketTagging", "s3:UntagResource")])]
    _, _, problems = g.build_namespaces(documents, inputs())
    assert any("makes s3:PutBucketTagging a untag candidate of s3 bucket, which the reference does not list" in problem
               for problem in problems)
    assert any("says DeleteBucketTagging needs s3:PutBucketTagging, which the reference does not list" in problem
               for problem in problems)


def test_an_action_a_type_also_needs_is_given_only_where_the_type_has_a_candidate(built):
    """The UntagResources page says untagging a Glue connection also needs glue:GetConnection, but no vendored source
    says which of Glue's actions untags one, so the connection is undecided and checked for neither. Once a source says
    so, it needs both."""
    assert "glue" not in built["namespaces"] and g.derive(built, inputs()) == []
    smithy = copy.deepcopy(SMITHY)
    smithy["services"].append({"namespace": "glue", "tagEnabled": {}})
    document_, problems = g.build(DOCUMENTS, "test", inputs(smithy=smithy))
    assert problems == [] and "glue" not in document_["undecided"]
    assert document_["namespaces"]["glue"]["connection"]["also"] == {"untag": ["glue:GetConnection"]}
    assert "also" not in document_["namespaces"]["glue"]["job"]


def test_the_built_file_passes_its_offline_check(built):
    assert g.validate(built) == []
    assert g.derive(built, inputs()) == []


def test_render_gives_the_document_back(built):
    assert json.loads(g.render(built)) == built


def test_check_fails_on_a_hand_edited_entry(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["s3"]["bucket"]["also"]["tag"] = []
    assert g.validate(edited)
    edited["namespaces"]["s3"]["bucket"]["also"].pop("tag")
    assert any("s3 bucket also needs {}, not {'tag': ['s3:GetBucketTagging']}, which the vendored sources give"
               in problem for problem in g.derive(edited, inputs()))
    edited = copy.deepcopy(built)
    edited["namespaces"]["s3"]["bucket"]["also"]["untag"] = ["s3:GetBucketTagging"]
    assert any(problem.startswith("s3 bucket also needs {'tag': ['s3:GetBucketTagging'], 'untag': ")
               for problem in g.derive(edited, inputs()))
    edited = copy.deepcopy(built)
    edited["namespaces"]["apigateway"]["*"]["byPath"]["/apis/"]["tag"] = ["apigateway:PUT"]
    assert "apigateway is not what its ARN formats, rest-routes.json and the vendored records give" in g.derive(
        edited, inputs())
    edited = copy.deepcopy(built)
    edited["namespaces"]["s3"]["bucket"]["untag"] = ["s3:UntagResource"]
    assert any("s3 bucket untag does not give s3:PutBucketTagging" in problem for problem in g.derive(edited, inputs()))
    edited = copy.deepcopy(built)
    edited["namespaces"]["kinesisvideo"]["stream"]["tag"] = ["kinesisvideo:TagResource", "kinesisvideo:TagStream"]
    problems = g.derive(edited, inputs())
    assert any("kinesisvideo stream tag gives kinesisvideo:TagResource, which" in problem for problem in problems)
    assert any("kinesisvideo stream has several tag candidates" in problem for problem in problems)
    edited = copy.deepcopy(built)
    edited["undecided"]["ecs"] = {"cluster": ["ecs:LabelCluster"]}
    assert "ecs cluster is undecided but has an entry" in g.derive(edited, inputs())
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["tag"] = ["ecs:UntagResource"]
    assert "ecs cluster gives ecs:UntagResource to tag, a side no vendored source gives it" in g.derive(edited,
                                                                                                          inputs())


def test_check_fails_on_a_type_the_request_resources_table_dropped(built):
    changed = inputs()
    changed["arnFormats"]["logs"].pop("log-group")
    changed["arnFormats"]["glue"].pop("job")
    problems = g.derive(built, changed)
    for dropped in ("logs log-group", "glue job"):
        wanted = f"{dropped} is no type the request resources table gives"
        assert any(problem.startswith(wanted) for problem in problems)


def test_check_fails_when_the_vendored_source_s_example_no_longer_holds(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ec2"]["instance"]["untag"] = ["ec2:RemoveTags"]
    assert any("does not give ec2:DeleteTags to untag" in problem for problem in g.derive(edited, inputs()))


def test_the_tagging_api_s_own_namespace_is_no_owning_service(built):
    """An ARN in the tagging API's own namespace names no service the API tags, so the file gives it no entry, and a
    file that does is refused."""
    assert g.TAGGING_API_NAMESPACE not in built["namespaces"]
    edited = copy.deepcopy(built)
    edited["namespaces"]["tag"] = {"*": {"tag": ["tag:TagResources"], "untag": ["tag:UntagResources"], "on": "*"}}
    assert any("tagging API's own namespace" in problem for problem in g.validate(edited))


def test_validate_refuses_what_the_loader_cannot_use(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["logs"]["log-group"]["unmeasured"] = True
    assert any("logs log-group is no entry of" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["requestKeys"]["ecs:TagResource"] = ["ecs:cluster"]
    assert any("request keys other than" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["on"] = "queue"
    assert any("checked on neither" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"] = {"tag": [], "untag": []}
    assert any("gives neither side an action" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["alsoOn"] = "arn"
    assert any("checks its also on something other than arn, or has no also" in problem
               for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["apigateway"]["*"]["alsoOn"] = "tags"
    assert any("checks its also on something other than arn, or has no also" in problem
               for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["undecided"]["glue"]["job"] = []
    assert "undecided glue job gives no list of actions" in g.validate(edited)
    edited.pop("undecided")
    assert "the file has no undecided" in g.validate(edited)


def test_verify_reports_a_hand_edited_entry_and_a_type_aws_has_added_since(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["tag"] = ["ecs:RunTask"]
    edited["undecided"]["glue"].pop("job")
    edited["namespaces"]["media"].pop("flow")
    untrue, added = g.verify_against(edited, built)
    assert len(untrue) == 1 and untrue[0].startswith("AWS gives ecs cluster")
    assert added == ["media flow", "glue job"]
    # A type held in the other list than AWS gives it is untrue, not added.
    edited = copy.deepcopy(built)
    edited["undecided"]["ecs"] = {"cluster": ["ecs:TagResource"]}
    edited["namespaces"].pop("ecs")
    assert g.verify_against(edited, built) == (["AWS gives ecs cluster None in undecided, not ['ecs:TagResource']"], [])


def test_the_vendored_file_is_well_formed_and_matches_its_vendored_inputs():
    vendored = json.loads(g.OUTPUT.read_text(encoding="utf-8"))
    assert g.validate(vendored) == []
    assert g.derive(vendored) == []
    namespaces, undecided = vendored["namespaces"], vendored["undecided"]
    assert namespaces["ecs"]["cluster"]["tag"] == ["ecs:TagResource"]
    assert namespaces["ec2"]["instance"]["tag"] == ["ec2:CreateTags"]
    assert namespaces["s3"]["bucket"]["also"] == {"tag": ["s3:GetBucketTagging"]}
    assert set(namespaces["apigateway"]["*"]["byPath"]) == {"/apis/", "/portals/", "/portalproducts/"}
    assert namespaces["kinesisvideo"]["stream"]["tag"] == ["kinesisvideo:TagStream"]
    assert namespaces["kinesisvideo"]["stream"]["untag"] == ["kinesisvideo:UntagStream"]
    assert undecided["sqs"]["queue"] == ["sqs:TagQueue", "sqs:UntagQueue"]
    assert undecided["servicediscovery"] == {"*": ["servicediscovery:TagResource", "servicediscovery:UntagResource"]}
    # Lambda's model disables the default operations, so Smithy gives its actions no side.
    assert "function" in undecided["lambda"] and "lambda" not in namespaces


def test_the_vendored_records_give_no_side_but_what_their_pages_say():
    """The only candidates a record removes are Kinesis Video Streams' on its stream, and the only one it adds is S3's
    PutBucketTagging to untag a bucket."""
    exceptions = g.exceptions_of(g.load_inputs()["exceptions"])
    assert [(r["namespace"], r["type"], r["side"], r["action"]) for r in exceptions["notCandidate"]] == [
        ("kinesisvideo", "stream", "tag", "kinesisvideo:TagResource"),
        ("kinesisvideo", "stream", "untag", "kinesisvideo:UntagResource")]
    assert [(r["namespace"], r["type"], r["side"], r["action"]) for r in exceptions["candidate"]] == [
        ("s3", "bucket", "untag", "s3:PutBucketTagging")]
