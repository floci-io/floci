"""Tests for regen_cfn_create_only.

Run with: pytest tools/aws -q  (or: make aws-data-test)

Interface assumed from the specification (floci-createonly-2026-11-12/design.md), same shape as
regen_cfn_property_types.py:
  - module regen_cfn_create_only with main(argv) -> int, exit 0 ok, 1 verify mismatch or a missing
    schema, 2 when the schemas cannot be read;
  - flags --source-dir DIR (saved aws-<service>-<type>.json files), --output FILE, --verify;
  - module attribute INVENTORY: the tab-separated inventory file (type in column 1), patched here;
  - module attribute SCHEMALESS: the reasoned list of inventory types with no registry schema
    (a set or a type-to-reason dict; patched here with a dict), today AWS::CDK::Metadata and
    Custom::DynamoDBReplica;
  - the output is a plain JSON object, type name to list of paths, no metadata key (the Java
    loader reads it as Map<String, Set<String>>).
"""
from __future__ import annotations

import json

import regen_cfn_create_only as r

# Hand-written schemas; expected values below are written by hand from the specification.
WIDGET = {
    "typeName": "AWS::Test::Widget",
    "properties": {"Name": {"type": "string"}, "Zone": {"type": "string"}},
    "createOnlyProperties": ["/properties/Name", "/properties/Network/Subnet/Id", "/properties/Zone"],
    "conditionalCreateOnlyProperties": ["/properties/Network/Name"],
    "primaryIdentifier": ["/properties/Zone", "/properties/Name"],
}
GADGET = {
    "typeName": "AWS::Test::Gadget",
    "properties": {"Label": {"type": "string"}},
    "conditionalCreateOnlyProperties": ["/properties/Label"],
    "primaryIdentifier": ["/properties/Label"],
}


def _setup(tmp_path, monkeypatch, types, schemas, schemaless):
    inventory = tmp_path / "inventory.tsv"
    inventory.write_text("".join(f"{t}\tSomeProvisioner\n" for t in types), encoding="utf-8")
    source = tmp_path / "schemas"
    source.mkdir()
    for name, schema in schemas.items():
        (source / (name.lower().replace("::", "-") + ".json")).write_text(json.dumps(schema), encoding="utf-8")
    monkeypatch.setattr(r, "INVENTORY", inventory)
    monkeypatch.setattr(r, "SCHEMALESS", schemaless)
    return source, tmp_path / "create-only.json"


def test_paths_lose_the_properties_prefix_nested_paths_stay_and_no_list_means_empty(tmp_path, monkeypatch):
    monkeypatch.setattr(r, "CONDITIONAL_REPLACEMENT_TYPES", {"AWS::Test::Widget": None})
    source, output = _setup(tmp_path, monkeypatch,
                            ["AWS::Test::Widget", "Custom::Reasoned", "AWS::Test::Gadget"],
                            {"AWS::Test::Widget": WIDGET, "AWS::Test::Gadget": GADGET},
                            {"Custom::Reasoned": "emitted by a toolchain, no registry schema"})

    assert r.main(["--source-dir", str(source), "--output", str(output)]) == 0

    assert json.loads(output.read_text(encoding="utf-8")) == {
        "AWS::Test::Gadget": [],
        "AWS::Test::Widget": ["Name", "Network/Subnet/Id", "Zone"],
    }
    conditional = output.with_name("conditional-create-only-properties.json")
    assert json.loads(conditional.read_text(encoding="utf-8")) == {
        "AWS::Test::Widget": ["Network/Name"],
    }
    primary = output.with_name("primary-identifiers.json")
    assert list(json.loads(primary.read_text(encoding="utf-8")).items()) == [
        ("AWS::Test::Gadget", ["Label"]),
        ("AWS::Test::Widget", ["Zone", "Name"]),
    ]


def test_a_type_without_a_schema_is_refused_unless_it_is_in_the_reasoned_list(tmp_path, monkeypatch, capsys):
    source, output = _setup(tmp_path, monkeypatch, ["AWS::Test::Gadget", "AWS::Test::Widget"],
                            {"AWS::Test::Widget": WIDGET}, {})

    assert r.main(["--source-dir", str(source), "--output", str(output)]) != 0
    assert "AWS::Test::Gadget" in capsys.readouterr().err
    assert not output.exists()

    monkeypatch.setattr(r, "SCHEMALESS", {"AWS::Test::Gadget": "has no registry schema"})

    assert r.main(["--source-dir", str(source), "--output", str(output)]) == 0
    assert json.loads(output.read_text(encoding="utf-8")) == {"AWS::Test::Widget": ["Name", "Network/Subnet/Id", "Zone"]}


def test_verify_fails_on_a_hand_edited_entry(tmp_path, monkeypatch):
    source, output = _setup(tmp_path, monkeypatch, ["AWS::Test::Widget"], {"AWS::Test::Widget": WIDGET}, {})
    assert r.main(["--source-dir", str(source), "--output", str(output)]) == 0

    assert r.main(["--verify", "--source-dir", str(source), "--output", str(output)]) == 0

    edited = json.loads(output.read_text(encoding="utf-8"))
    edited["AWS::Test::Widget"].append("Extra")
    output.write_text(json.dumps(edited, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    assert r.main(["--verify", "--source-dir", str(source), "--output", str(output)]) == 1


def test_verify_fails_on_a_hand_edited_conditional_entry(tmp_path, monkeypatch):
    monkeypatch.setattr(r, "CONDITIONAL_REPLACEMENT_TYPES", {"AWS::Test::Widget": None})
    source, output = _setup(tmp_path, monkeypatch, ["AWS::Test::Widget"], {"AWS::Test::Widget": WIDGET}, {})
    assert r.main(["--source-dir", str(source), "--output", str(output)]) == 0

    conditional = output.with_name("conditional-create-only-properties.json")
    assert r.main(["--verify", "--source-dir", str(source), "--output", str(output)]) == 0
    conditional.write_text(json.dumps({"AWS::Test::Widget": []}, indent=2) + "\n", encoding="utf-8")

    assert r.main(["--verify", "--source-dir", str(source), "--output", str(output)]) == 1


def test_primary_identifiers_omit_a_type_with_a_read_only_identifier_member(tmp_path, monkeypatch):
    widget = dict(WIDGET, readOnlyProperties=["/properties/Zone"])
    gadget = dict(GADGET, primaryIdentifier=[])
    source, output = _setup(tmp_path, monkeypatch, ["AWS::Test::Widget", "AWS::Test::Gadget"],
                            {"AWS::Test::Widget": widget, "AWS::Test::Gadget": gadget}, {})
    primary = tmp_path / "custom-primary.json"

    assert r.main(["--source-dir", str(source), "--output", str(output), "--primary-output", str(primary)]) == 0

    assert json.loads(primary.read_text(encoding="utf-8")) == {}
    assert not output.with_name("primary-identifiers.json").exists()


def test_verify_fails_on_a_hand_edited_primary_identifier(tmp_path, monkeypatch):
    source, output = _setup(tmp_path, monkeypatch, ["AWS::Test::Widget"], {"AWS::Test::Widget": WIDGET}, {})
    args = ["--source-dir", str(source), "--output", str(output)]
    assert r.main(args) == 0
    assert r.main(["--verify", *args]) == 0

    primary = output.with_name("primary-identifiers.json")
    primary.write_text(json.dumps({"AWS::Test::Widget": ["Zone"]}, indent=2) + "\n", encoding="utf-8")

    assert r.main(["--verify", *args]) == 1


def test_a_type_can_take_only_some_of_its_conditional_paths(tmp_path, monkeypatch):
    gadget = dict(GADGET, conditionalCreateOnlyProperties=["/properties/Label", "/properties/Colour"])
    monkeypatch.setattr(r, "CONDITIONAL_REPLACEMENT_TYPES", {"AWS::Test::Gadget": {"Colour"}})
    source, output = _setup(tmp_path, monkeypatch, ["AWS::Test::Gadget"], {"AWS::Test::Gadget": gadget}, {})

    assert r.main(["--source-dir", str(source), "--output", str(output)]) == 0

    conditional = output.with_name("conditional-create-only-properties.json")
    assert json.loads(conditional.read_text(encoding="utf-8")) == {"AWS::Test::Gadget": ["Colour"]}


def test_a_selected_path_the_schema_does_not_have_fails_the_run(tmp_path, monkeypatch):
    monkeypatch.setattr(r, "CONDITIONAL_REPLACEMENT_TYPES", {"AWS::Test::Gadget": {"Colour"}})
    source, output = _setup(tmp_path, monkeypatch, ["AWS::Test::Gadget"], {"AWS::Test::Gadget": GADGET}, {})

    assert r.main(["--source-dir", str(source), "--output", str(output)]) != 0


def test_update_rules_hold_what_the_schema_says_of_a_types_properties(tmp_path, monkeypatch):
    widget = dict(WIDGET, readOnlyProperties=["/properties/Zone"], writeOnlyProperties=["/properties/Secret/Text"],
                  required=["Name"], definitions={"Secret": {"type": "object"}},
                  properties={"Name": {"type": "string"}, "Zone": {"type": ["string", "object"]},
                              "Secret": {"$ref": "#/definitions/Secret"}, "Lost": {"$ref": "#/definitions/None"}})
    source, output = _setup(tmp_path, monkeypatch, ["AWS::Test::Widget", "AWS::Test::Gadget"],
                            {"AWS::Test::Widget": widget, "AWS::Test::Gadget": GADGET}, {})
    args = ["--source-dir", str(source), "--output", str(output)]

    assert r.main(args) == 0

    rules = output.with_name("update-rules.json")
    assert json.loads(rules.read_text(encoding="utf-8")) == {
        "AWS::Test::Gadget": {"primaryIdentifier": ["Label"], "types": {"Label": "string"}},
        "AWS::Test::Widget": {
            "primaryIdentifier": ["Zone", "Name"],
            "readOnly": ["Zone"],
            "writeOnly": ["Secret/Text"],
            "required": ["Name"],
            "types": {"Name": "string", "Secret": "object"},
        },
    }
    assert r.main(["--verify", *args]) == 0
    rules.write_text("{}\n", encoding="utf-8")
    assert r.main(["--verify", *args]) == 1
