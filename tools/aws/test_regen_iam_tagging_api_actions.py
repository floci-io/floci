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
    document("cloudwatch", [action("TagResource", "alarm", "dashboard", keys=(REQUEST_TAG, TAG_KEYS)),
                            action("UntagResource", "alarm", "dashboard", keys=(TAG_KEYS,)),
                            action("PutMetricAlarm", "alarm", tagging=False)]),
    document("ecs", [action("TagResource", "cluster", keys=(REQUEST_TAG, TAG_KEYS)),
                     action("UntagResource", "cluster", keys=(TAG_KEYS,)),
                     action("RunTask", "cluster", tagging=False)]),
    document("sqs", [action("TagQueue", "queue", keys=(REQUEST_TAG, TAG_KEYS)),
                     action("UntagQueue", "queue", keys=(TAG_KEYS,)),
                     action("SendMessage", "queue", tagging=False)]),
    document("ec2", [action("CreateTags", "fleet", "instance", "vpc", keys=("ec2:CreateAction", TAG_KEYS)),
                     action("DeleteTags", "instance", "vpc"), action("RunInstances", "instance", tagging=False)],
             {"instance": [REQUEST_TAG, "aws:ResourceTag/${TagKey}", TAG_KEYS], "vpc": ["aws:ResourceTag/${TagKey}"]}),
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
    "cloudwatch": {"alarm": "arn:${Partition}:cloudwatch:${Region}:${Account}:alarm:${AlarmName}",
                   "dashboard": "arn:${Partition}:cloudwatch::${Account}:dashboard/${DashboardName}"},
    "ecs": {"cluster": "arn:${Partition}:ecs:${Region}:${Account}:cluster/${ClusterName}"},
    "sqs": {"queue": "arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"},
    "ec2": {"fleet": "arn:${Partition}:ec2:${Region}:${Account}:fleet/${FleetId}",
            "instance": "arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}",
            "vpc": "arn:${Partition}:ec2:${Region}:${Account}:vpc/${VpcId}"},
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
    {"operation": "TagResources", "action": "tag:TagResources", "side": "tag",
     "examples": [{"namespace": "ec2", "type": "instance", "permissions": ["tag:TagResources", "ec2:CreateTags"]},
                  {"namespace": "cloudwatch", "type": "alarm",
                   "permissions": ["tag:TagResources", "cloudwatch:TagResource"]}],
     "also": [{"namespace": "s3", "type": "bucket", "action": "s3:GetBucketTagging",
               "sentence": "For example, to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging "
                           "permission."}]},
    {"operation": "UntagResources", "action": "tag:UntagResources", "side": "untag",
     "examples": [{"namespace": "ec2", "type": "instance", "permissions": ["tag:UntagResources", "ec2:DeleteTags"]}],
     "also": [{"namespace": "glue", "type": "connection", "action": "glue:GetConnection",
               "sentence": "For example, to untag AWS Glue Connection, you must also have the glue:GetConnection "
                           "permission."}]},
]}

def request_keys(documents: list[dict], permissions: dict | None = None) -> dict:
    """The request-tag keys of the actions `permissions` names and of the types of the mapped ones of `documents`, as
    the fetcher vendors them."""
    return f.request_keys({each["Name"]: each for each in documents if each["Name"] in ARN_FORMATS},
                          f.page_actions(permissions or PERMISSIONS))


INPUTS = {"arnFormats": ARN_FORMATS, "permissions": PERMISSIONS, "requestKeys": request_keys(DOCUMENTS)}


def inputs(**changes) -> dict:
    """The vendored inputs with `changes`, the request keys following the permissions among them."""
    if "permissions" in changes:
        changes = {"requestKeys": request_keys(DOCUMENTS, changes["permissions"]), **changes}
    return {**copy.deepcopy(INPUTS), **changes}


@pytest.fixture
def built() -> dict:
    document, problems = g.build(DOCUMENTS, "test", inputs())
    assert problems == []
    return document


def example(side: str, permission: str, kind: str) -> dict:
    """A page of the tagging API whose example gives `permission` for its side, on a resource of type `kind`."""
    operation = {"tag": "TagResources", "untag": "UntagResources"}[side]
    return {"operation": operation, "action": f"tag:{operation}", "side": side, "also": [],
            "examples": [{"namespace": permission.split(":", 1)[0], "type": kind,
                          "permissions": [f"tag:{operation}", permission]}]}


def with_examples(*examples: dict) -> dict:
    return {"operations": [*copy.deepcopy(PERMISSIONS["operations"]), *examples]}


def test_an_action_takes_its_side_from_the_tagging_api_pages_examples_alone():
    """No name, description or other page's wording decides one, so those of every other service, TagResource and
    UntagResource among them, have none."""
    assert f.action_sides(PERMISSIONS) == ({"ec2:CreateTags": "tag", "cloudwatch:TagResource": "tag",
                                            "ec2:DeleteTags": "untag"}, [])


def test_an_action_two_examples_give_different_sides_stops_the_sync_and_the_check(built):
    permissions = with_examples(example("untag", "ec2:CreateTags", "instance"))
    wanted = "the tagging API pages' examples give ec2:CreateTags both sides"
    _, problems = g.build(DOCUMENTS, "test", inputs(permissions=permissions))
    assert any(problem.startswith(wanted) for problem in problems)
    assert any(problem.startswith(wanted) for problem in g.derive(built, inputs(permissions=permissions)))


def test_the_actions_without_a_side_of_each_type_are_undecided(built):
    assert built["undecided"] == {
        "cloudwatch": {"alarm": ["cloudwatch:UntagResource"], "dashboard": ["cloudwatch:UntagResource"]},
        "ecs": {"cluster": ["ecs:TagResource", "ecs:UntagResource"]},
        "elasticloadbalancing": {"loadbalancer/app/": ["elasticloadbalancing:AddTags",
                                                       "elasticloadbalancing:RemoveTags"],
                                 "proxy": ["elasticloadbalancing:TagResource", "elasticloadbalancing:UntagResource"]},
        "glue": {"connection": ["glue:TagResource", "glue:UntagResource"],
                 "job": ["glue:TagResource", "glue:UntagResource"]},
        "kinesisvideo": {"channel": ["kinesisvideo:TagResource", "kinesisvideo:UntagResource"],
                         "stream": ["kinesisvideo:TagResource", "kinesisvideo:TagStream", "kinesisvideo:UntagResource",
                                    "kinesisvideo:UntagStream"]},
        "lambda": {"function": ["lambda:TagResource", "lambda:UntagResource"]},
        "logs": {"log-group": ["logs:TagLogGroup", "logs:TagResource", "logs:UntagLogGroup", "logs:UntagResource"]},
        "media": {"flow": ["media:LabelResource", "media:UntagResource"], "output": ["media:LabelResource"]},
        "rds": {"db": ["rds:AddTagsToResource", "rds:RemoveTagsFromResource"]},
        "s3": {"accesspointobject": ["s3:DeleteObjectTagging", "s3:PutObjectTagging"],
               "bucket": ["s3:PutBucketTagging", "s3:TagResource", "s3:UntagResource"],
               "object": ["s3:DeleteObjectTagging", "s3:PutObjectTagging", "s3:ReplicateTags"]},
        "scheduler": {"schedule-group": ["scheduler:TagResource", "scheduler:UntagResource"]},
        # Cloud Map's tagging actions name no resource type.
        "servicediscovery": {"*": ["servicediscovery:TagResource", "servicediscovery:UntagResource"]},
        "sqs": {"queue": ["sqs:TagQueue", "sqs:UntagQueue"]}}
    # A type the reference lists no tagging action for, a schedule or RDS's data group, is in neither.
    assert "schedule" not in built["undecided"]["scheduler"] and "data-group" not in built["undecided"]["rds"]


def test_each_side_of_a_type_is_decided_on_its_own(built):
    """The example of an alarm gives CloudWatch's TagResource its side, for every type that lists it as EC2's do, and
    nothing gives UntagResource one: tagging one needs that action, and untagging one is undecided."""
    entry = {"tag": ["cloudwatch:TagResource"], "requestKeys": {"cloudwatch:TagResource": [REQUEST_TAG, TAG_KEYS]}}
    assert built["namespaces"]["cloudwatch"] == {"alarm": entry, "dashboard": entry}
    documents = [d for d in DOCUMENTS if d["Name"] != "ec2"] + [
        document("ec2", [action("CreateTags", "instance"), action("DeleteTags", "instance"),
                         action("LabelInstance", "instance")])]
    built_, problems = g.build(documents, "test", inputs())
    assert problems == []
    assert built_["undecided"]["ec2"] == {"instance": ["ec2:LabelInstance"]}
    assert built_["namespaces"]["ec2"] == {"instance": {"tag": ["ec2:CreateTags"], "untag": ["ec2:DeleteTags"]}}


def test_a_type_a_page_says_also_needs_an_action_has_it_on_that_side(built):
    """Beside undecided tagging actions, on the side of the page's operation alone, and next to the tagging action once
    an example gives one."""
    assert built["namespaces"]["s3"] == {"bucket": {"tag": ["s3:GetBucketTagging"]}}
    assert built["namespaces"]["glue"] == {"connection": {"untag": ["glue:GetConnection"]}}
    permissions = with_examples(*GLUE_EXAMPLES)
    document_, problems = g.build(DOCUMENTS, "test", inputs(permissions=permissions))
    assert problems == [] and "glue" not in document_["undecided"]
    assert document_["namespaces"]["glue"] == {
        "connection": {"tag": ["glue:TagResource"], "untag": ["glue:UntagResource", "glue:GetConnection"]},
        "job": {"tag": ["glue:TagResource"], "untag": ["glue:UntagResource"]}}
    assert g.derive(document_, inputs(permissions=permissions)) == []


def test_a_type_with_several_actions_on_a_side_stops_the_sync():
    """No source says each of two actions that tag a type does it alone, so which one will do is not known."""
    permissions = with_examples(example("tag", "ec2:LabelInstance", "instance"))
    documents = [d for d in DOCUMENTS if d["Name"] != "ec2"] + [
        document("ec2", [action("CreateTags", "instance"), action("DeleteTags", "instance"),
                         action("LabelInstance", "instance")])]
    _, problems = g.build(documents, "test", inputs(permissions=permissions))
    assert problems == ["ec2 instance has several tag actions (['ec2:CreateTags', 'ec2:LabelInstance']), which no "
                        "source says each does alone"]


GLUE_EXAMPLES = (example("tag", "glue:TagResource", "job"), example("untag", "glue:UntagResource", "job"))


def test_the_check_fails_once_an_example_gives_an_undecided_type_s_action_a_side(built):
    problems = g.derive(built, inputs(permissions=with_examples(*GLUE_EXAMPLES)))
    assert "['glue:TagResource', 'glue:UntagResource'] of glue job are undecided, but the tagging API pages' " \
           "examples give them a side: run make iam-tagging-api-actions-sync" in problems


def test_each_type_is_keyed_on_its_own_actions():
    """An example for a service's proxy decides no type of that service whose actions are others."""
    permissions = with_examples(example("tag", "elasticloadbalancing:TagResource", "proxy"),
                                example("untag", "elasticloadbalancing:UntagResource", "proxy"))
    document_, problems = g.build(DOCUMENTS, "test", inputs(permissions=permissions))
    assert problems == []
    assert document_["namespaces"]["elasticloadbalancing"] == {
        "proxy": {"tag": ["elasticloadbalancing:TagResource"], "untag": ["elasticloadbalancing:UntagResource"]}}
    assert set(document_["undecided"]["elasticloadbalancing"]) == {"loadbalancer/app/"}


def test_request_keys_come_from_the_action_or_its_type(built):
    assert built["namespaces"]["ec2"]["instance"] == {
        "tag": ["ec2:CreateTags"], "untag": ["ec2:DeleteTags"],
        "requestKeys": {"ec2:CreateTags": [REQUEST_TAG, TAG_KEYS], "ec2:DeleteTags": [REQUEST_TAG, TAG_KEYS]}}
    assert built["namespaces"]["ec2"]["vpc"] == {
        "tag": ["ec2:CreateTags"], "untag": ["ec2:DeleteTags"], "requestKeys": {"ec2:CreateTags": [TAG_KEYS]}}


def test_the_check_fails_when_an_entry_drops_an_action_s_request_keys(built):
    # Without aws:TagKeys, a ForAllValues condition on the keys an UntagResources request removes would pass.
    edited = copy.deepcopy(built)
    edited["namespaces"]["ec2"]["instance"]["requestKeys"].pop("ec2:DeleteTags")
    assert any(problem.startswith("ec2 instance gives the request keys") for problem in g.derive(edited, inputs()))


@pytest.mark.parametrize("kind, action, keys", [
    ("instance", "ec2:CreateTags", [REQUEST_TAG]),  # aws:TagKeys dropped from one action
    ("vpc", "ec2:CreateTags", [REQUEST_TAG]),  # a key replaced by another
    ("vpc", "ec2:CreateTags", [REQUEST_TAG, TAG_KEYS]),  # a key the reference does not list added
])
def test_the_check_fails_when_an_entry_alters_a_request_key(built, kind, action, keys):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ec2"][kind]["requestKeys"][action] = keys
    assert any(problem.startswith(f"ec2 {kind} gives the request keys") for problem in g.derive(edited, inputs()))


def test_the_check_fails_on_an_action_whose_request_keys_are_not_vendored(built):
    keys = request_keys(DOCUMENTS)
    del keys["actions"]["ec2:DeleteTags"]
    assert any("names ['ec2:DeleteTags'], whose request keys" in problem
               for problem in g.derive(built, inputs(requestKeys=keys)))


def test_the_check_derives_request_keys_from_the_type_too(built):
    keys = request_keys(DOCUMENTS)
    keys["types"]["ec2"]["instance"] = [TAG_KEYS]
    assert any(problem.startswith("ec2 instance gives the request keys")
               for problem in g.derive(built, inputs(requestKeys=keys)))


def test_a_one_sided_type_has_no_action_on_its_missing_side(built):
    assert built["namespaces"]["ec2"]["fleet"] == {"tag": ["ec2:CreateTags"],
                                                   "requestKeys": {"ec2:CreateTags": [TAG_KEYS]}}


def test_a_namespace_whose_sided_tagging_actions_name_no_type_stops_the_sync():
    """IAM checks them on no ARN, which an entry has no way to say, so a sync that would write one stops."""
    given = inputs(permissions=with_examples(example("tag", "servicediscovery:TagResource", "*"),
                                             example("untag", "servicediscovery:UntagResource", "*")))
    document_, problems = g.build(DOCUMENTS, "test", given)
    assert problems == [] and "*" in document_["namespaces"]["servicediscovery"]
    assert g.derive(document_, given) == ["servicediscovery's tagging actions name no type, so they are checked on no "
                                          "ARN, which an entry does not say"]


@pytest.mark.parametrize("namespace, kind, side, action_", [
    ("ec2", "instance", "untag", "ec2:DeleteTags"), ("cloudwatch", "alarm", "tag", "cloudwatch:TagResource"),
    ("s3", "bucket", "tag", "s3:GetBucketTagging"), ("glue", "connection", "untag", "glue:GetConnection")])
def test_the_check_fails_when_an_entry_leaves_out_what_a_page_says_its_type_needs(built, namespace, kind, side,
                                                                                action_):
    wanted = f"{namespace} {kind} does not give {action_} to {side}, which the tagging API's pages say it needs"
    edited = copy.deepcopy(built)
    edited["namespaces"][namespace][kind].pop(side)
    assert wanted in g.derive(edited, inputs())
    del edited["namespaces"][namespace]
    assert wanted in g.derive(edited, inputs())
    assert wanted not in g.derive(built, inputs())


def test_the_built_file_passes_its_offline_check(built):
    assert g.validate(built) == []
    assert g.derive(built, inputs()) == []


def test_render_gives_the_document_back(built):
    assert json.loads(g.render(built)) == built


def test_check_fails_on_a_hand_edited_entry(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ec2"]["instance"].pop("untag")
    assert any(problem.startswith("ec2 instance gives the request keys") for problem in g.derive(edited, inputs()))
    for namespace, kind, side, given in (("ec2", "vpc", "tag", "ec2:DeleteTags"),
                                         ("s3", "bucket", "untag", "s3:GetBucketTagging"),
                                         ("glue", "connection", "untag", "glue:UntagResource")):
        edited = copy.deepcopy(built)
        edited["namespaces"][namespace][kind][side] = [given]
        assert f"{namespace} {kind} gives {given} to {side}, which no tagging API page says it needs" \
            in g.derive(edited, inputs())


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
    given = inputs()
    given["arnFormats"]["tag"] = {}
    documents = [*DOCUMENTS, document("tag", [action("TagResources"), action("UntagResources")])]
    assert g.build(documents, "test", given)[0]["undecided"] == built["undecided"]
    problem = "tag is the tagging API's own namespace, which owns no taggable resource"
    assert problem not in g.derive(built, inputs())
    for key, entry in (("namespaces", {"tag": ["tag:TagResources"]}), ("undecided", ["tag:TagResources"])):
        edited = copy.deepcopy(built)
        edited[key]["tag"] = {"*": entry}
        assert problem in g.derive(edited, inputs())


def test_validate_refuses_what_the_loader_cannot_use(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ec2"]["vpc"]["unmeasured"] = True
    assert any("ec2 vpc is no entry of" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["ec2"]["vpc"]["requestKeys"]["ec2:CreateTags"] = ["ec2:Vpc"]
    assert any("request keys other than" in problem for problem in g.validate(edited))
    edited = copy.deepcopy(built)
    edited["namespaces"]["ec2"]["vpc"] = {"requestKeys": {}}
    assert "ec2 vpc gives no actions to tag or untag it with" in g.validate(edited)
    for given in ("ec2:CreateTags", [], ["CreateTags"]):
        edited = copy.deepcopy(built)
        edited["namespaces"]["ec2"]["vpc"]["tag"] = given
        assert "ec2 vpc gives no actions to tag or untag it with" in g.validate(edited)
    edited = copy.deepcopy(built)
    edited["undecided"]["glue"]["job"] = []
    assert "undecided glue job gives no list of actions" in g.validate(edited)
    edited.pop("undecided")
    assert "the file has no undecided" in g.validate(edited)


def test_verify_reports_a_hand_edited_entry_and_a_type_aws_has_added_since(built):
    edited = copy.deepcopy(built)
    edited["namespaces"]["ec2"]["instance"]["tag"] = ["ec2:RunInstances"]
    edited["undecided"]["glue"].pop("job")
    edited["namespaces"]["ec2"].pop("vpc")
    untrue, added = g.verify_against(edited, built)
    assert len(untrue) == 1 and untrue[0].startswith("AWS gives ec2 instance")
    assert added == ["ec2 vpc", "glue job"]
    # A type held in one list and missing from the other AWS gives it in is untrue, not added.
    edited = copy.deepcopy(built)
    edited["undecided"]["ec2"] = {"vpc": ["ec2:CreateTags"]}
    entry = edited["namespaces"]["ec2"].pop("vpc")
    del edited["namespaces"]["s3"]
    assert g.verify_against(edited, built) == (
        [f"AWS gives ec2 vpc {entry} in namespaces, not None",
         "AWS gives s3 bucket {'tag': ['s3:GetBucketTagging']} in namespaces, not None",
         "AWS gives ec2 vpc None in undecided, not ['ec2:CreateTags']"], [])


def test_verify_fails_once_the_reference_lists_other_request_keys_than_the_vendored_ones(monkeypatch, tmp_path, capsys):
    """The documents --verify has read say whether the request-tag keys source still holds. An action's keys that only
    move to its type change no entry, so nothing but the source differs."""
    types = {"instance": [REQUEST_TAG, TAG_KEYS]}
    documents = [each for each in DOCUMENTS if each["Name"] != "ec2"] + [
        document("ec2", [action("CreateTags", "instance"), action("DeleteTags", "instance", keys=(TAG_KEYS,))], types)]
    for name, given in (("REQUEST_RESOURCES", {"arnFormats": ARN_FORMATS}), ("PERMISSIONS", PERMISSIONS)):
        path = tmp_path / f"{name}.json"
        path.write_text(json.dumps(given))
        monkeypatch.setattr(f, name, path)
    keys = f.request_keys({each["Name"]: each for each in documents if each["Name"] in f.namespaces(PERMISSIONS)},
                          f.page_actions(PERMISSIONS))
    built, problems = g.build(documents, "test", inputs(requestKeys=keys))
    assert problems == []
    monkeypatch.setattr(g, "load_inputs", lambda: inputs(requestKeys=keys))
    table, references = tmp_path / "table.json", tmp_path / "references"
    table.write_text(g.render(built))
    references.mkdir()
    for each in documents:
        (references / f"{each['Name']}.json").write_text(json.dumps(each))
    verify = ["--verify", "--source-dir", str(references), "--output", str(table)]
    assert g.main(verify) == 0
    moved = document("ec2", [action("CreateTags", "instance"), action("DeleteTags", "instance")], types)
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
    # Only the types the tagging API's pages speak of, or that share an action with one, have an entry.
    assert {namespace: len(kinds) for namespace, kinds in namespaces.items() if namespace != "ec2"} == {
        "cloudwatch": len(undecided["cloudwatch"]), "glue": 1, "s3": 1}
    assert {side: namespaces["ec2"]["instance"][side] for side in g.SIDES} == {"tag": ["ec2:CreateTags"],
                                                                               "untag": ["ec2:DeleteTags"]}
    assert namespaces["cloudwatch"]["alarm"] == {
        "tag": ["cloudwatch:TagResource"], "requestKeys": {"cloudwatch:TagResource": [REQUEST_TAG, TAG_KEYS]}}
    assert undecided["cloudwatch"]["alarm"] == ["cloudwatch:UntagResource"]
    assert namespaces["s3"] == {"bucket": {"tag": ["s3:GetBucketTagging"]}}
    assert namespaces["glue"] == {"connection": {"untag": ["glue:GetConnection"]}}
    assert undecided["ecs"]["cluster"] == ["ecs:TagResource", "ecs:UntagResource"]
    assert undecided["s3"]["bucket"] == ["s3:PutBucketTagging", "s3:TagResource", "s3:UntagResource"]
    assert undecided["sqs"]["queue"] == ["sqs:TagQueue", "sqs:UntagQueue"]
    assert undecided["servicediscovery"] == {"*": ["servicediscovery:TagResource", "servicediscovery:UntagResource"]}
