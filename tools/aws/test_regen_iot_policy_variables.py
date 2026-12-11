#!/usr/bin/env python3
"""Tests for regen_iot_policy_variables.py, on a small IoT model and the vendored file's shape."""
from __future__ import annotations

import copy
import json

import pytest

import regen_iot_policy_variables as r

MODEL = {
    "operations": {
        "AttachThingPrincipal": {"input": {"shape": "AttachThingPrincipalRequest"}},
        "DescribeThing": {"output": {"shape": "DescribeThingResponse"}},
        "GetThingConnectivityData": {"output": {"shape": "GetThingConnectivityDataResponse"}},
        "ListThings": {"output": {"shape": "ListThingsResponse"}},
    },
    "shapes": {
        "AttachThingPrincipalRequest": {"type": "structure", "members": {"thingName": {"shape": "S"}}},
        "DescribeThingResponse": {"type": "structure", "members": {
            "thingName": {"shape": "S"}, "thingTypeName": {"shape": "S"}, "attributes": {"shape": "Attributes"}}},
        "GetThingConnectivityDataResponse": {"type": "structure", "members": {
            "sourceIp": {"shape": "S"}, "clientId": {"shape": "S"}}},
        "ListThingsResponse": {"type": "structure", "members": {"things": {"shape": "S"}}},
        "Attributes": {"type": "map"},
        "S": {"type": "string"},
    },
}
SOURCE = {
    "basic": [
        {"variable": "aws:SourceIp", "row": "The IP address of the client."},
        {"variable": "iot:ClientId", "row": "The client ID."},
        {"variable": "iot:DomainName", "row": "The domain name.", "sentence": "...", "field": "tls.serverName"},
    ],
    "thing": [
        {"variable": "iot:Connection.Thing.ThingName", "row": "The name."},
        {"variable": "iot:Connection.Thing.ThingTypeName", "row": "The type."},
        {"variable": "iot:Connection.Thing.Attributes[attributeName]", "row": "An attribute.",
         "replaceable": "attributeName"},
        {"variable": "iot:Connection.Thing.IsAttached", "row": "Attached.", "operation": "AttachThingPrincipal"},
    ],
    "thingName": {"sentence": "...", "field": "clientId"},
    "registry": {"sentence": "...", "operation": "DescribeThing"},
    "event": [{"field": "tls.serverName"}, {"field": "mqtt.username"}, {"field": "mqtt.clientId"}],
}


def test_each_variable_is_read_where_the_inputs_say():
    built = r.build(SOURCE, MODEL, "botocore test")
    assert built["thing"] == {"event": "mqtt.clientId"}
    assert built["variables"] == {
        "aws:SourceIp": {"operation": "GetThingConnectivityData", "member": "sourceIp"},
        "iot:ClientId": {"event": "mqtt.clientId"},
        "iot:DomainName": {"event": "tls.serverName"},
        "iot:Connection.Thing.ThingName": {"operation": "DescribeThing", "member": "thingName"},
        "iot:Connection.Thing.ThingTypeName": {"operation": "DescribeThing", "member": "thingTypeName"},
        "iot:Connection.Thing.Attributes[attributeName]": {"operation": "DescribeThing", "member": "attributes",
                                                           "replaceable": "attributeName"},
        "iot:Connection.Thing.IsAttached": {"operation": "AttachThingPrincipal"},
    }


def test_a_variable_an_event_field_is_named_as_is_read_from_the_event_before_botocore():
    # GetThingConnectivityData's output also has a clientId; the event's field is read first.
    assert r.build(SOURCE, MODEL, "botocore test")["variables"]["iot:ClientId"] == {"event": "mqtt.clientId"}


def test_a_basic_variable_no_one_place_holds_is_refused():
    source = copy.deepcopy(SOURCE)
    source["basic"].append({"variable": "iot:Missing", "row": "Nothing."})
    with pytest.raises(ValueError, match="iot:Missing names no event field, and 0 operation outputs"):
        r.build(source, MODEL, "botocore test")
    model = copy.deepcopy(MODEL)
    model["shapes"]["ListThingsResponse"]["members"]["sourceIp"] = {"shape": "S"}
    with pytest.raises(ValueError, match="aws:SourceIp names no event field, and 2 operation outputs"):
        r.build(SOURCE, model, "botocore test")


def test_a_vendored_field_or_operation_the_inputs_lack_is_refused():
    source = copy.deepcopy(SOURCE)
    source["basic"][2]["field"] = "tls.hostName"
    with pytest.raises(ValueError, match="which the event does not give"):
        r.build(source, MODEL, "botocore test")
    source = copy.deepcopy(SOURCE)
    source["thing"][3]["operation"] = "AttachPrincipalToThing"
    with pytest.raises(ValueError, match="which botocore's IoT model lacks"):
        r.build(source, MODEL, "botocore test")
    source = copy.deepcopy(SOURCE)
    source["thingName"]["field"] = "deviceId"
    with pytest.raises(ValueError, match="names the thing by deviceId"):
        r.build(source, MODEL, "botocore test")


def test_a_thing_variable_naming_no_member_or_a_part_of_no_map_is_refused():
    source = copy.deepcopy(SOURCE)
    source["thing"].append({"variable": "iot:Connection.Thing.Version", "row": "The version."})
    with pytest.raises(ValueError, match="names no one member of DescribeThing's output"):
        r.build(source, MODEL, "botocore test")
    model = copy.deepcopy(MODEL)
    model["shapes"]["Attributes"]["type"] = "string"
    with pytest.raises(ValueError, match="which is not a map"):
        r.build(SOURCE, model, "botocore test")


def test_check_compares_the_table_with_its_source_aside(tmp_path, monkeypatch, capsys):
    source = tmp_path / "source.json"
    output = tmp_path / "iot-policy-variables.json"
    source.write_text(json.dumps(SOURCE))
    monkeypatch.setattr(r, "SOURCE", source)
    monkeypatch.setattr(r, "OUTPUT", output)
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(r, "resolve_botocore_data", lambda data: (tmp_path, "botocore test"))
    monkeypatch.setattr(r, "latest_model_dir", lambda data, model: tmp_path)
    monkeypatch.setattr(r, "load_model", lambda directory: MODEL)
    assert r.main([]) == 0
    written = json.loads(output.read_text())
    written["_source"]["botocore"] = "botocore other"
    output.write_text(json.dumps(written))
    assert r.main(["--check"]) == 0
    written["variables"]["iot:ClientId"] = {"event": "mqtt.username"}
    output.write_text(json.dumps(written))
    assert r.main(["--check"]) == 1
    assert "is not what its inputs give" in capsys.readouterr().err
