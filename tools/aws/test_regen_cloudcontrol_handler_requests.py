"""Tests for regen_cloudcontrol_handler_requests.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import pytest

import regen_cloudcontrol_handler_requests as r


def entry(operation="create", calls=("test:CreateThing",), identifier=("ThingArn",), properties=("ThingName", "Size")):
    return {"calls": {operation: list(calls)}, "identifier": list(identifier), "properties": list(properties)}


def table(*resources, types=("thing",)):
    return {call: {"types": list(types), "resources": list(resources)} for call in ("test:CreateThing",
                                                                                    "test:DeleteThing")}


def fill(variable, member, **more):
    return {"type": "thing", "fill": {variable: member}, **more}


PERMISSIONS = ["Test:CreateThing", "test:DeleteThing"]
REFUSALS = {"deniedCall": "Access denied for operation '{call}'.", "deniedCallStatus": 403}


def test_a_member_is_given_by_the_property_of_its_name():
    assert r.request("create", entry(), PERMISSIONS, table(fill("Id", "thingName"))) == {
        "call": "test:CreateThing", "members": {"thingName": "ThingName"}}


def test_a_member_is_given_by_the_property_named_as_the_variable_it_fills():
    assert r.request("create", entry(), PERMISSIONS, table(fill("ThingName", "Name")))["members"] == {
        "Name": "ThingName"}


def test_a_create_is_named_by_what_it_makes_and_not_by_another_resource_it_names():
    resources = table({"types": ["thing"], "arn": "size"}, fill("ThingName", "Name", made=True))

    assert r.request("create", entry(), PERMISSIONS, resources)["members"] == {"Name": "ThingName"}


def test_a_delete_reads_the_identifier_alone():
    delete = entry("delete", ["test:DeleteThing"])

    assert r.request("delete", delete, PERMISSIONS, table({"types": ["thing"], "arn": "Arn"}))["members"] == {
        "Arn": "ThingArn"}


def test_a_delete_naming_its_resource_in_two_ways_is_not_guessed():
    delete = entry("delete", ["test:DeleteThing"])
    left_out = r.request("delete", delete, PERMISSIONS,
                         table({"types": ["thing"], "arn": "Arn"}, fill("ThingName", "Name")))

    assert left_out == "makes test:DeleteThing, which names its resource by Arn or Name"


def test_a_call_on_no_resource_type_names_none():
    assert r.request("create", entry(), PERMISSIONS, table(types=()))["members"] == {}


@pytest.mark.parametrize("made, permissions, operations", [
    (entry(calls=("test:CreateThing", "test:TagThing")), PERMISSIONS, table(fill("ThingName", "Name"))),
    (entry(), ["test:DeleteThing"], table(fill("ThingName", "Name"))),
    (entry(), PERMISSIONS, {}),
    (entry(), PERMISSIONS, table()),
    (entry(properties=("Size",)), PERMISSIONS, table(fill("ThingName", "Name"))),
])
def test_what_no_source_settles_is_left_out_with_its_reason(made, permissions, operations):
    assert isinstance(r.request("create", made, permissions, operations), str)


def test_a_condition_key_is_given_by_the_property_named_as_the_member_it_reads():
    keys = {"test:Size": ["Size"], "test:Targets": ["Targets.*"], "test:Name": ["Name"], "test:Acl": ["^x-acl"],
            "test:Inner": ["Settings.Size"], "test:Force": ["Force"]}

    assert r.conditions(keys, {"Name": "Name"}, ["Name", "Size", "Targets", "Settings"]) == {
        "Size": "Size", "Targets": "Targets"}


def test_a_name_the_schema_does_not_require_is_one_a_create_may_generate():
    made = {**entry(properties=("ParentId", "ThingName")), "required": ["ParentId"]}
    resources = table({"type": "thing", "fill": {"ParentId": "ParentId", "ThingName": "Name"}})

    built = r.build({"types": {"AWS::Test::Thing": made}, "unread": [], "refusals": REFUSALS},
                    {"types": {"AWS::Test::Thing": {"handlers": {"create": PERMISSIONS}}}},
                    {"operations": resources}, {"members": {}}, {"operations": {}})

    assert built["types"]["AWS::Test::Thing"]["operations"]["create"]["generated"] == ["ThingName"]
    assert built["refusals"] == REFUSALS


TAG_OPERATIONS = {"test:TagThing": {"tags": [{"member": "Tags{}"}]},
                  "test:UntagThing": {"tagKeys": [{"member": "TagKeys[]"}]},
                  "test:ListThingTags": {}}
TAGGING = {"permissions": ["test:TagThing", "Test:UntagThing", "test:ListThingTags"]}


def tagged(resources, formats=None):
    return {"operations": {call: {"types": ["thing"], "resources": resources}
                           for call in ("test:TagThing", "test:UntagThing")},
            "arnFormats": {"test": formats or {}}}


def test_each_side_of_an_update_s_tagging_is_the_permission_on_the_side_its_request_puts_it():
    left_out = {}
    found = r.tagging("AWS::Test::Thing", entry(identifier=("ThingUrl",)), {}, TAGGING,
                      tagged([{"type": "thing", "find": ["ThingUrl"]}]), TAG_OPERATIONS, left_out)

    assert found == {"tag": {"call": "test:TagThing", "members": {"ThingUrl": "ThingUrl"}},
                     "untag": {"call": "test:UntagThing", "members": {"ThingUrl": "ThingUrl"}}}
    assert left_out == {}


def test_an_arn_member_is_the_arn_of_the_type_the_identifier_names_whole():
    formats = {"thing": "arn:${Partition}:test:${Region}:${Account}:parent/${ParentId}/thing/${ThingId}",
               "parent": "arn:${Partition}:test:${Region}:${Account}:parent/${ParentId}"}
    requests = tagged([{"types": ["parent", "thing"], "arn": "ResourceArn"}], formats)

    found = r.tagging("AWS::Test::Thing", entry(identifier=("ParentId", "ThingId")), {}, TAGGING, requests,
                      TAG_OPERATIONS, {})

    assert found["tag"] == {"call": "test:TagThing", "members": {},
                            "arns": {"ResourceArn": {"type": "thing",
                                                     "fill": {"ParentId": "ParentId", "ThingId": "ThingId"}}}}


def test_an_arn_member_is_the_property_the_type_s_own_calls_give_its_whole_arn_by():
    requests = tagged([{"types": ["thing"], "arn": "ResourceArn"}])
    requests["operations"]["test:DeleteThing"] = {"types": ["thing"],
                                                  "resources": [{"types": ["thing"], "arn": "ThingArn"}]}
    own = {"create": {"call": "test:CreateThing", "members": {"ThingArn": "Size"}},
           "delete": {"call": "test:DeleteThing", "members": {"ThingArn": "Arn"}}}

    found = r.tagging("AWS::Test::Thing", entry(identifier=("Arn",)), own, TAGGING, requests, TAG_OPERATIONS, {})

    assert found["untag"] == {"call": "test:UntagThing", "members": {"ResourceArn": "Arn"}}


def test_an_arn_variable_is_given_by_the_property_the_type_s_own_calls_fill_it_by():
    requests = tagged([{"types": ["thing"], "arn": "ResourceArn"}],
                      {"thing": "arn:${Partition}:test:${Region}:${Account}:thing/${ThingId}"})
    requests["operations"]["test:DeleteThing"] = {"types": ["thing"], "resources": [fill("ThingId", "Id")]}
    own = {"delete": {"call": "test:DeleteThing", "members": {"Id": "Id"}}}

    found = r.tagging("AWS::Test::Thing", entry(identifier=("Id",)), own, TAGGING, requests, TAG_OPERATIONS, {})

    assert found["tag"]["arns"] == {"ResourceArn": {"type": "thing", "fill": {"ThingId": "Id"}}}


@pytest.mark.parametrize("identifier", [("ThingArn",), ("ThingId", "Other")])
def test_an_arn_neither_the_type_s_calls_nor_a_format_give_is_left_out(identifier):
    left_out = {}
    requests = tagged([{"types": ["thing"], "arn": "ResourceArn"}],
                      {"thing": "arn:${Partition}:test:${Region}:${Account}:thing/${ThingId}"})

    assert r.tagging("AWS::Test::Thing", entry(identifier=identifier), {}, TAGGING, requests, TAG_OPERATIONS,
                     left_out) == {}
    assert set(left_out) == {"AWS::Test::Thing tagging tag", "AWS::Test::Thing tagging untag"}


@pytest.mark.parametrize("schema, reason", [
    ({**TAGGING, "updatable": False}, "its schema says its tags are not updated"),
    ({"permissions": ["test:ListThingTags"]}, "lists no tagging permission of the tag side"),
    ({"permissions": ["test:TagThing", "test:TagOther", "test:UntagThing"]},
     "lists several tagging permissions of the tag side: test:TagThing, test:TagOther"),
])
def test_a_side_no_source_settles_is_left_out_with_its_reason(schema, reason):
    left_out = {}
    operations = {**TAG_OPERATIONS, "test:TagOther": {"tags": [{"member": "Tags[]"}]}}

    r.tagging("AWS::Test::Thing", entry(identifier=("ThingUrl",)), {}, schema,
              tagged([{"type": "thing", "find": ["ThingUrl"]}]), operations, left_out)

    assert reason in left_out.values()


def test_every_handler_the_emulator_gives_calls_for_is_read_with_the_account_it_gives_of_a_withheld_call():
    listing = {**entry("list", ["test:ListThings"]), "required": [], "account": {"client": "Test", "status": 400}}
    resources = {"test:ListThings": {"types": [], "resources": []}}

    built = r.build({"types": {"AWS::Test::Thing": listing}, "unread": [], "refusals": REFUSALS},
                    {"types": {"AWS::Test::Thing": {"handlers": {"list": ["test:ListThings"]}}}},
                    {"operations": resources}, {"members": {}}, {"operations": {}})

    assert built["types"]["AWS::Test::Thing"]["operations"] == {"list": {"call": "test:ListThings", "members": {}}}
    assert built["types"]["AWS::Test::Thing"]["account"] == {"client": "Test", "status": 400}


def test_check_fails_on_a_changed_table(tmp_path):
    output = tmp_path / "requests.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0

    output.write_text(output.read_text(encoding="utf-8").replace("sqs:CreateQueue", "sqs:SendMessage"),
                      encoding="utf-8")

    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_vendored_table_is_what_its_sources_give():
    assert r.main(["--check"]) == 0
