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

    built = r.build({"types": {"AWS::Test::Thing": made}, "unread": []},
                    {"types": {"AWS::Test::Thing": {"handlers": {"create": PERMISSIONS}}}},
                    {"operations": resources}, {"members": {}})

    assert built["types"]["AWS::Test::Thing"]["operations"]["create"]["generated"] == ["ThingName"]


def test_check_fails_on_a_changed_table(tmp_path):
    output = tmp_path / "requests.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0

    output.write_text(output.read_text(encoding="utf-8").replace("sqs:CreateQueue", "sqs:SendMessage"),
                      encoding="utf-8")

    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_vendored_table_is_what_its_sources_give():
    assert r.main(["--check"]) == 0
