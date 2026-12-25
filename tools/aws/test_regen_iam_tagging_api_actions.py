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


def action(name: str, *resources: str, keys: tuple[str, ...] = (), tagging: bool = True, plane: bool = False) -> dict:
    found = {"Name": name, "Annotations": {"Properties": {"IsTaggingOnly": tagging, "IsDataPlane": plane}},
             "Resources": [{"Name": resource} for resource in resources]}
    if keys:
        found["ActionConditionKeys"] = list(keys)
    return found


def document(name: str, actions: list[dict], resources: dict[str, list[str]] | None = None) -> dict:
    return {"Name": name, "Actions": actions,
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
                    action("ReplicateTags", "object")]),
    document("logs", [action("TagLogGroup", "log-group"), action("TagResource", "log-group"),
                      action("UntagLogGroup", "log-group"), action("UntagResource", "log-group")]),
    document("lambda", [action("TagResource", "function"), action("UntagResource", "function")]),
    document("media", [action("LabelResource", "flow", "output"), action("UntagResource", "flow")]),
    document("servicediscovery", [action("TagResource", keys=(REQUEST_TAG, TAG_KEYS)),
                                  action("UntagResource", keys=(TAG_KEYS,))]),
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

def request_keys(documents: list[dict]) -> dict:
    """The request-tag keys of the actions and types of the mapped ones of `documents`, as the fetcher vendors them."""
    return f.request_keys({each["Name"]: each for each in documents if each["Name"] in ARN_FORMATS})


# The Smithy specification's default operations and the services whose models carry the trait: with the default names,
# with one the trait names itself, and with the default ones disabled.
SMITHY = {"operations": [{"side": "tag", "member": "tagApi", "default": "TagResource"},
                         {"side": "untag", "member": "untagApi", "default": "UntagResource"}],
          "services": [{"namespace": "ecs", "tagEnabled": {}},
                       {"namespace": "elasticloadbalancing", "tagEnabled": {"tagOnCreate": True}},
                       {"namespace": "lambda", "tagEnabled": {"disableDefaultOperations": True}},
                       {"namespace": "media", "tagEnabled": {"apiConfig": {"tagApi": "com.example#LabelResource"}}}]}


INPUTS = {"arnFormats": ARN_FORMATS, "permissions": PERMISSIONS, "smithy": SMITHY,
          "requestKeys": request_keys(DOCUMENTS)}


def inputs(**changes) -> dict:
    return {**copy.deepcopy(INPUTS), **changes}


@pytest.fixture
def built() -> dict:
    document, problems = g.build(DOCUMENTS, "test", inputs())
    assert problems == []
    return document


def sides(**changes) -> tuple[dict[str, str], list[str]]:
    given = inputs(**changes)
    return f.action_sides(given["permissions"], given["smithy"])


def with_smithy_service(namespace: str) -> dict:
    return {**SMITHY, "services": [*SMITHY["services"], {"namespace": namespace, "tagEnabled": {}}]}


def test_an_action_takes_its_side_from_the_vendored_sources_alone():
    """The tagging API pages' examples and the operations the Smithy models give: no name, description or page's
    wording decides one, so those of SQS, Glue, Lambda, S3, CloudWatch Logs and Kinesis Video Streams, which no source
    names, have none."""
    found, problems = sides()
    assert problems == []
    assert found == {
        "ec2:CreateTags": "tag", "ec2:DeleteTags": "untag",
        "ecs:TagResource": "tag", "ecs:UntagResource": "untag",
        "elasticloadbalancing:TagResource": "tag", "elasticloadbalancing:UntagResource": "untag",
        "media:LabelResource": "tag", "media:UntagResource": "untag"}


def test_a_service_s_default_operations_are_the_ones_the_specification_names():
    """The generator holds no default name of its own: another name in the vendored specification is another action."""
    smithy = copy.deepcopy(SMITHY)
    smithy["operations"][0]["default"] = "TagIt"
    found, _ = sides(smithy=smithy)
    assert found["ecs:TagIt"] == "tag" and "ecs:TagResource" not in found
    assert found["media:LabelResource"] == "tag"  # its trait's own


def test_a_service_whose_trait_disables_the_default_operations_has_none_but_those_it_names():
    assert f.smithy_operations({"tagEnabled": {"disableDefaultOperations": True}}, SMITHY["operations"]) == {}
    assert f.smithy_operations({"tagEnabled": {"disableDefaultOperations": True,
                                               "apiConfig": {"untagApi": "com.example#Unlabel"}}},
                               SMITHY["operations"]) == {"untag": "Unlabel"}


def example(side: str, action: str) -> dict:
    return {"operation": "TagResources" if side == "tag" else "UntagResources", "side": side,
            "example": {"namespace": "ecs", "type": "cluster", "permissions": [f"tag:{side}", action]}, "also": []}


def test_an_action_two_sources_give_different_sides_stops_the_sync_and_the_check(built):
    permissions = copy.deepcopy(PERMISSIONS)
    permissions["operations"].append(example("untag", "ecs:TagResource"))
    wanted = "the vendored sources give ecs:TagResource both sides"
    _, problems = g.build(DOCUMENTS, "test", inputs(permissions=permissions))
    assert any(problem.startswith(wanted) for problem in problems)
    assert any(problem.startswith(wanted) for problem in g.derive(built, inputs(permissions=permissions)))


def test_a_type_with_an_action_that_has_no_side_is_undecided_and_has_no_entry(built):
    assert built["undecided"] == {
        "elasticloadbalancing": {"loadbalancer/app/": ["elasticloadbalancing:AddTags",
                                                       "elasticloadbalancing:RemoveTags"]},
        "glue": {"connection": ["glue:TagResource", "glue:UntagResource"],
                 "job": ["glue:TagResource", "glue:UntagResource"]},
        "kinesisvideo": {"channel": ["kinesisvideo:TagResource", "kinesisvideo:UntagResource"],
                         "stream": ["kinesisvideo:TagResource", "kinesisvideo:TagStream", "kinesisvideo:UntagResource",
                                    "kinesisvideo:UntagStream"]},
        "lambda": {"function": ["lambda:TagResource", "lambda:UntagResource"]},
        "logs": {"log-group": ["logs:TagLogGroup", "logs:TagResource", "logs:UntagLogGroup", "logs:UntagResource"]},
        "rds": {"db": ["rds:AddTagsToResource", "rds:RemoveTagsFromResource"]},
        "s3": {"accesspointobject": ["s3:DeleteObjectTagging", "s3:PutObjectTagging"],
               "bucket": ["s3:PutBucketTagging", "s3:TagResource", "s3:UntagResource"],
               "object": ["s3:DeleteObjectTagging", "s3:PutObjectTagging", "s3:ReplicateTags"]},
        "scheduler": {"schedule-group": ["scheduler:TagResource", "scheduler:UntagResource"]},
        # Cloud Map's tagging actions name no resource type.
        "servicediscovery": {"*": ["servicediscovery:TagResource", "servicediscovery:UntagResource"]},
        "sqs": {"queue": ["sqs:TagQueue", "sqs:UntagQueue"]}}
    for namespace, kinds in built["undecided"].items():
        assert not set(kinds) & set(built["namespaces"].get(namespace) or {})
    # A type the reference lists no tagging action for, a schedule or RDS's data group, is in neither.
    assert "schedule" not in built["undecided"]["scheduler"] and "data-group" not in built["undecided"]["rds"]


def test_a_type_with_only_some_actions_sided_is_undecided_and_the_sync_goes_on():
    """Checked for the sided ones alone, it would refuse a caller allowed another action that tags it too."""
    documents = [d for d in DOCUMENTS if d["Name"] != "ecs"] + [
        document("ecs", [action("TagResource", "cluster"), action("UntagResource", "cluster"),
                         action("LabelCluster", "cluster")])]
    built_, problems = g.build(documents, "test", inputs())
    assert problems == []
    assert built_["undecided"]["ecs"] == {"cluster": ["ecs:LabelCluster"]}
    assert "ecs" not in built_["namespaces"]


def test_a_type_with_several_actions_on_a_side_stops_the_sync():
    """No vendored source says each of two actions that tag a type does it alone, so which one will do is not known."""
    permissions = copy.deepcopy(PERMISSIONS)
    permissions["operations"].append(example("tag", "ecs:LabelCluster"))
    documents = [d for d in DOCUMENTS if d["Name"] != "ecs"] + [
        document("ecs", [action("TagResource", "cluster"), action("UntagResource", "cluster"),
                         action("LabelCluster", "cluster")])]
    _, problems = g.build(documents, "test", inputs(permissions=permissions))
    assert problems == ["ecs cluster has several tag actions (['ecs:LabelCluster', 'ecs:TagResource']), which no "
                        "vendored source says each does alone"]


def test_the_check_fails_once_a_vendored_source_gives_an_undecided_type_s_action_a_side(built):
    problems = g.derive(built, inputs(smithy=with_smithy_service("glue")))
    assert "glue job is undecided, but the vendored sources give ['glue:TagResource', 'glue:UntagResource'] a side: " \
           "run make iam-tagging-api-actions-sync" in problems


def test_each_type_is_keyed_on_its_own_actions(built):
    assert built["namespaces"]["elasticloadbalancing"] == {
        "proxy": {"tag": "elasticloadbalancing:TagResource", "untag": "elasticloadbalancing:UntagResource"}}
    assert built["namespaces"]["ecs"]["cluster"] == {
        "tag": "ecs:TagResource", "untag": "ecs:UntagResource",
        "requestKeys": {"ecs:TagResource": [REQUEST_TAG, TAG_KEYS], "ecs:UntagResource": [TAG_KEYS]}}


def test_request_keys_come_from_the_action_or_its_type(built):
    assert built["namespaces"]["ec2"]["instance"]["requestKeys"] == {"ec2:CreateTags": [REQUEST_TAG, TAG_KEYS],
                                                                     "ec2:DeleteTags": [REQUEST_TAG, TAG_KEYS]}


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


def test_a_one_sided_type_has_no_action_on_its_missing_side(built):
    assert built["namespaces"]["media"] == {
        "flow": {"tag": "media:LabelResource", "untag": "media:UntagResource"},
        "output": {"tag": "media:LabelResource"}}


def test_a_namespace_whose_sided_tagging_actions_name_no_type_stops_the_sync():
    """IAM checks them on no ARN, which an entry has no way to say, so a sync that would write one stops."""
    given = inputs(smithy=with_smithy_service("servicediscovery"))
    document_, problems = g.build(DOCUMENTS, "test", given)
    assert problems == [] and "*" in document_["namespaces"]["servicediscovery"]
    assert g.derive(document_, given) == ["servicediscovery's tagging actions name no type, so they are checked on no "
                                          "ARN, which an entry does not say"]


def test_the_s3_bucket_whose_actions_no_source_sides_keeps_the_tag_check_alone(built):
    """The bucket's own actions are not in the tagging API pages' examples or the Smithy models: it has no entry."""
    assert "s3" not in built["namespaces"]
    assert built["undecided"]["s3"]["bucket"] == ["s3:PutBucketTagging", "s3:TagResource", "s3:UntagResource"]


def test_a_type_a_tagging_api_page_says_also_needs_another_action_stops_the_sync(built):
    """The UntagResources page says untagging a Glue connection also needs glue:GetConnection. The connection is
    undecided, as no vendored source says which of Glue's actions untags one, so nothing is left out yet. Once a source
    says so, its entry would leave that action out."""
    assert "glue" not in built["namespaces"] and g.derive(built, inputs()) == []
    given = inputs(smithy=with_smithy_service("glue"))
    document_, problems = g.build(DOCUMENTS, "test", given)
    assert problems == [] and "glue" not in document_["undecided"]
    assert g.derive(document_, given) == ["glue connection also needs glue:GetConnection to untag, as the "
                                          "UntagResources page says, which an entry does not say"]


def test_the_built_file_passes_its_offline_check(built):
    assert g.validate(built) == []
    assert g.derive(built, inputs()) == []


def test_render_gives_the_document_back(built):
    assert json.loads(g.render(built)) == built


def test_check_fails_on_a_hand_edited_entry(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"].pop("untag")
    assert any(problem.startswith("ecs cluster gives the request keys") for problem in g.derive(edited, inputs()))
    edited = copy.deepcopy(built)
    edited["undecided"]["ecs"] = {"cluster": ["ecs:LabelCluster"]}
    assert "ecs cluster is undecided but has an entry" in g.derive(edited, inputs())
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["tag"] = "ecs:UntagResource"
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
    edited["namespaces"]["ec2"]["instance"]["untag"] = "ec2:RemoveTags"
    assert any("does not give ec2:DeleteTags to untag" in problem for problem in g.derive(edited, inputs()))


def test_the_tagging_api_s_own_namespace_is_no_owning_service(built):
    """An ARN in the tagging API's own namespace names no service the API tags, so the file gives it no entry, and a
    file that does is refused."""
    assert g.TAGGING_API_NAMESPACE not in built["namespaces"]
    edited = copy.deepcopy(built)
    edited["namespaces"]["tag"] = {"*": {"tag": "tag:TagResources", "untag": "tag:UntagResources"}}
    assert any("tagging API's own namespace" in problem for problem in g.validate(edited))


def test_validate_refuses_what_the_loader_cannot_use(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["unmeasured"] = True
    assert any("ecs cluster is no entry of" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["requestKeys"]["ecs:TagResource"] = ["ecs:cluster"]
    assert any("request keys other than" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"] = {"requestKeys": {}}
    assert "ecs cluster gives no action to tag or untag it with" in g.validate(edited)
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["tag"] = ["ecs:TagResource"]
    assert "ecs cluster gives no action to tag or untag it with" in g.validate(edited)
    edited = copy.deepcopy(built)
    edited["undecided"]["glue"]["job"] = []
    assert "undecided glue job gives no list of actions" in g.validate(edited)
    edited.pop("undecided")
    assert "the file has no undecided" in g.validate(edited)


def test_verify_reports_a_hand_edited_entry_and_a_type_aws_has_added_since(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ecs"]["cluster"]["tag"] = "ecs:RunTask"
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


def test_verify_fails_once_the_reference_lists_other_request_keys_than_the_vendored_ones(built, monkeypatch, tmp_path,
                                                                                         capsys):
    """The documents --verify has read say whether the request-tag keys source still holds. An action's keys that only
    move to its type change no entry, so nothing but the source differs."""
    for name, given in (("REQUEST_RESOURCES", {"arnFormats": ARN_FORMATS}), ("PERMISSIONS", PERMISSIONS),
                        ("SMITHY", SMITHY)):
        path = tmp_path / f"{name}.json"
        path.write_text(json.dumps(given))
        monkeypatch.setattr(f, name, path)
    keys = f.request_keys({each["Name"]: each for each in DOCUMENTS if each["Name"] in f.namespaces()})
    monkeypatch.setattr(g, "load_inputs", lambda: inputs(requestKeys=keys))
    table, references = tmp_path / "table.json", tmp_path / "references"
    table.write_text(g.render(built))
    references.mkdir()
    for each in DOCUMENTS:
        (references / f"{each['Name']}.json").write_text(json.dumps(each))
    verify = ["--verify", "--source-dir", str(references), "--output", str(table)]
    assert g.main(verify) == 0
    moved = document("ec2", [action("CreateTags", "instance"), action("DeleteTags", "instance")],
                     {"instance": [REQUEST_TAG, TAG_KEYS]})
    (references / "ec2.json").write_text(json.dumps(moved))
    assert g.main(verify) == 1
    errors = capsys.readouterr().err
    assert "tagging-api-request-keys.json no longer says what the Service Reference does" in errors
    assert "AWS gives" not in errors


def test_the_vendored_file_is_well_formed_and_matches_its_vendored_inputs():
    vendored = json.loads(g.OUTPUT.read_text(encoding="utf-8"))
    assert g.validate(vendored) == []
    assert g.derive(vendored) == []
    namespaces, undecided = vendored["namespaces"], vendored["undecided"]
    assert namespaces["ecs"]["cluster"]["tag"] == "ecs:TagResource"
    assert namespaces["ec2"]["instance"]["tag"] == "ec2:CreateTags"
    # No page or model gives S3, CloudWatch Logs, Kinesis, EFS, Kinesis Video Streams or API Gateway a side.
    assert not {"s3", "logs", "kinesis", "elasticfilesystem", "kinesisvideo", "apigateway"} & set(namespaces)
    assert {"s3", "logs", "kinesis", "elasticfilesystem", "kinesisvideo"} <= set(undecided)
    assert undecided["s3"]["bucket"] == ["s3:PutBucketTagging", "s3:TagResource", "s3:UntagResource"]
    assert undecided["sqs"]["queue"] == ["sqs:TagQueue", "sqs:UntagQueue"]
    assert undecided["servicediscovery"] == {"*": ["servicediscovery:TagResource", "servicediscovery:UntagResource"]}
    # Lambda's model disables the default operations, so Smithy gives its actions no side.
    assert "function" in undecided["lambda"] and "lambda" not in namespaces


def test_the_vendored_sources_give_a_side_to_no_action_but_an_example_s_and_a_smithy_service_s():
    given = g.load_inputs()
    found, problems = f.action_sides(given["permissions"], given["smithy"])
    assert problems == []
    named = {operation["example"]["permissions"][1] for operation in given["permissions"]["operations"]} | {
        f"{service['namespace']}:{name}" for service in given["smithy"]["services"]
        for name in f.smithy_operations(service, given["smithy"]["operations"]).values()}
    assert set(found) == named
