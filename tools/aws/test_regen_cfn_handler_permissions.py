"""Tests for regen_cfn_handler_permissions.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import pytest

import regen_cfn_handler_permissions as r

THING = {
    "typeName": "AWS::Test::Thing",
    "handlers": {
        "delete": {"permissions": ["test:DeleteThing"]},
        "create": {"permissions": ["test:CreateThing", "Test:TagResource"], "timeoutInMinutes": 30},
    },
    "tagging": {"taggable": True, "tagProperty": "/properties/Tags", "permissions": ["Test:TagResource"]},
}
LEGACY = {"typeName": "AWS::Test::Legacy", "tagging": {"taggable": False}}
OTHER = {"typeName": "AWS::Test::Other", "handlers": {"read": {"permissions": []}}}


@pytest.fixture
def run(tmp_path):
    """Runs main on `schemas`, with AWS::Test::Thing the one resource type Floci provisions."""
    source = tmp_path / "schemas"
    source.mkdir()
    inventory = tmp_path / "inventory.tsv"
    inventory.write_text("AWS::Test::Thing\tTestCfnProvisioner\nAWS::CDK::Metadata\tStub\n", encoding="utf-8")
    output = tmp_path / "permissions.json"

    def main(schemas, *flags):
        for path in source.glob("*.json"):
            path.unlink()
        for index, schema in enumerate(schemas):
            (source / f"{index}.json").write_text(json.dumps(schema), encoding="utf-8")
        return r.main([*flags, "--source-dir", str(source), "--output", str(output), "--inventory", str(inventory)])

    main.output = output
    return main


def test_an_entry_holds_each_handlers_permissions_and_those_of_tagging():
    assert r.entry(THING) == {
        "handlers": {"create": ["test:CreateThing", "Test:TagResource"], "delete": ["test:DeleteThing"]},
        "tagging": {"property": "/properties/Tags", "permissions": ["Test:TagResource"]}}


def test_a_schema_without_handlers_or_tagging_permissions_has_neither():
    assert r.entry(LEGACY) == {"handlers": {}}


def test_tagging_permissions_without_a_tag_property_name_none():
    schema = {"typeName": "AWS::Test::Thing", "tagging": {"permissions": ["test:TagResource"]}}

    assert r.entry(schema)["tagging"] == {"permissions": ["test:TagResource"]}


def test_tags_a_type_does_not_update_are_said_and_those_it_does_are_not():
    fixed = {"typeName": "AWS::Test::Thing", "tagging": {"tagUpdatable": False, "permissions": ["test:TagResource"]}}
    updated = {"typeName": "AWS::Test::Thing", "tagging": {"tagUpdatable": True, "permissions": ["test:TagResource"]}}

    assert r.entry(fixed)["tagging"] == {"permissions": ["test:TagResource"], "updatable": False}
    assert r.entry(updated)["tagging"] == {"permissions": ["test:TagResource"]}
    with pytest.raises(ValueError):
        r.entry({"typeName": "AWS::Test::Thing", "tagging": {"tagUpdatable": "no", "permissions": []}})


def test_an_empty_string_among_the_permissions_is_left_out():
    schema = {"typeName": "AWS::Test::Thing", "handlers": {"delete": {"permissions": [""]}}}

    assert r.entry(schema) == {"handlers": {"delete": []}}


@pytest.mark.parametrize("handlers", [
    {"invoke": {"permissions": ["test:CreateThing"]}},
    {"create": {}},
    {"create": {"permissions": "test:CreateThing"}},
    {"create": {"permissions": ["CreateThing"]}},
    {"create": {"permissions": ["test:"]}},
    {"create": {"permissions": ["test:CreateThing:extra"]}},
    {"create": {"permissions": ["test:Create Thing"]}},
    {"create": {"permissions": [" test:CreateThing"]}},
    {"create": {"permissions": ["test:CreateThing\n"]}},
])
def test_a_schema_written_otherwise_is_refused(handlers):
    with pytest.raises(ValueError, match="AWS::Test::Thing"):
        r.entry({"typeName": "AWS::Test::Thing", "handlers": handlers})


@pytest.mark.parametrize("action", [
    "ec2:Describe*", "s3:*", "s3:REST.PUT.OBJECT", "vpc-lattice:AssociateViaAWSService-EventsAndStates"])
def test_every_spelling_the_schemas_use_is_kept(action):
    schema = {"typeName": "AWS::Test::Thing", "handlers": {"create": {"permissions": [action]}}}

    assert r.entry(schema) == {"handlers": {"create": [action]}}


def test_two_schemas_of_one_type_are_refused():
    with pytest.raises(ValueError, match="AWS::Test::Thing has two schemas"):
        r.build([THING, THING], "schemas test")


def test_the_rendered_document_reads_back_with_a_line_per_handler():
    document = r.build([THING, LEGACY, OTHER], "schemas test")

    text = r.render(document)

    assert json.loads(text) == document
    assert list(document["types"]) == ["AWS::Test::Legacy", "AWS::Test::Other", "AWS::Test::Thing"]
    assert '        "create": ["test:CreateThing", "Test:TagResource"],\n' in text


def test_the_vendored_file_is_well_formed_and_as_rendered():
    text = r.OUTPUT.read_text(encoding="utf-8")

    assert r.main(["--check"]) == 0
    assert r.render(json.loads(text)) == text


def test_check_names_what_is_wrong(run, capsys):
    run.output.write_text(json.dumps({"types": {
        "AWS::Test::NoHandlers": {},
        "AWS::Test::Unknown": {"handlers": {"invoke": ["test:Invoke"]}},
        "AWS::Test::Action": {"handlers": {"create": ["test:CreateThing:extra"]}},
        "AWS::Test::Tagging": {"handlers": {}, "tagging": {"property": "Tags", "permissions": []}},
        "AWS::Test::Updatable": {"handlers": {}, "tagging": {"permissions": ["test:TagResource"], "updatable": True}},
    }}), encoding="utf-8")

    assert run([], "--check") == 1

    problems = capsys.readouterr().err
    assert "AWS::Test::Thing is missing" in problems
    assert "AWS::CDK::Metadata" not in problems
    assert "AWS::Test::NoHandlers does not have the layout of an entry" in problems
    assert "AWS::Test::Unknown has the unknown handler 'invoke'" in problems
    assert "AWS::Test::Action's create handler does not list actions" in problems
    assert "AWS::Test::Tagging's tagging does not have a property, a list of actions" in problems
    assert "AWS::Test::Updatable's tagging does not have a property, a list of actions" in problems


@pytest.mark.parametrize("flag", ["--check", "--verify"])
@pytest.mark.parametrize("content", ["[]", "null", "{}", '{"types": []}'])
def test_a_file_without_types_is_refused(run, capsys, flag, content):
    run.output.write_text(content, encoding="utf-8")

    assert run([THING], flag) == 1
    assert "types is missing" in capsys.readouterr().err


def test_check_refuses_a_file_that_is_not_json(run, capsys):
    run.output.write_text("{", encoding="utf-8")

    assert run([], "--check") == 1
    assert "is not JSON" in capsys.readouterr().err


def test_verify_fails_on_a_changed_type_floci_provisions(run, capsys):
    assert run([THING, OTHER]) == 0
    assert run([THING, OTHER], "--verify") == 0

    without_delete = {**THING, "handlers": {"create": THING["handlers"]["create"]}}

    assert run([without_delete, OTHER], "--verify") == 1
    assert "AWS::Test::Thing" in capsys.readouterr().err
    assert run([OTHER], "--verify") == 1


def test_verify_reports_a_changed_type_floci_does_not_provision(run, capsys):
    assert run([THING, OTHER]) == 0
    capsys.readouterr()

    assert run([THING, LEGACY], "--verify") == 0
    assert "2 resource types Floci does not provision: AWS::Test::Legacy, AWS::Test::Other" in capsys.readouterr().out


def test_verify_exits_2_when_the_schemas_cannot_be_read(run):
    assert run([THING]) == 0

    assert run([], "--verify") == 2
    assert run([{"typeName": "AWS::Test::Thing", "handlers": []}], "--verify") == 2


def test_a_sync_without_a_type_floci_provisions_writes_nothing(run):
    assert run([OTHER]) == 1
    assert not run.output.exists()
