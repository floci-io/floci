"""Tests for regen_sdk_models.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import pytest

import regen_sdk_models as r


def model(operations: dict, shapes: dict, **metadata) -> dict:
    return {"metadata": {"protocol": "json", "serviceId": "Svc", **metadata}, "operations": operations,
            "shapes": shapes}


def operation(shape: str | None = None, method: str = "POST", uri: str = "/", **extra) -> dict:
    entry = {"http": {"method": method, "requestUri": uri}, **extra}
    if shape:
        entry["input"] = {"shape": shape}
    return entry


SHAPES = {
    "PutRequest": {"type": "structure", "required": ["Name"], "members": {
        "Name": {"shape": "Name", "location": "uri", "locationName": "name"},
        "When": {"shape": "Stamp"},
        "Plain": {"shape": "Date"},
        "Tags": {"shape": "TagMap"},
        "Items": {"shape": "ItemList"}}},
    "Name": {"type": "string", "min": 1, "pattern": "x"},
    "Stamp": {"type": "timestamp", "timestampFormat": "iso8601"},
    "Date": {"type": "timestamp"},
    "TagMap": {"type": "map", "key": {"shape": "Name"}, "value": {"shape": "Name"}},
    "ItemList": {"type": "list", "member": {"shape": "Item", "locationName": "item"}, "flattened": True},
    "Item": {"type": "structure", "members": {"Self": {"shape": "Item"}, "Size": {"shape": "Size"}}},
    "Size": {"type": "integer", "box": True},
    "Unused": {"type": "structure", "members": {}},
}


def test_an_operation_is_keyed_by_its_action_and_keeps_only_its_input():
    put = operation("PutRequest", "PUT", "/things/{name}", endpoint={"hostPrefix": "{Name}."})
    reduced = r.reduce(model({"PutThing": put, "ListThings": operation()}, SHAPES))

    assert reduced["operations"] == {"listThings": {}, "putThing": {"input": "PutRequest"}}


def test_a_plain_scalar_names_its_type_and_only_what_a_json_request_is_written_from_is_kept():
    shapes = r.reduce(model({"PutThing": operation("PutRequest")}, SHAPES))["shapes"]

    assert shapes["PutRequest"] == {"type": "structure", "members": {
        "Name": {"shape": "string"},
        "When": {"shape": "Stamp"},
        "Plain": {"shape": "timestamp"},
        "Tags": {"shape": "TagMap"},
        "Items": {"shape": "ItemList"}}}
    assert shapes["Stamp"] == {"type": "timestamp", "timestampFormat": "iso8601"}
    assert shapes["TagMap"] == {"type": "map", "value": "string"}
    assert shapes["ItemList"] == {"type": "list", "member": "Item"}
    assert shapes["Item"] == {"type": "structure", "members": {"Self": {"shape": "Item"},
                                                               "Size": {"shape": "integer"}}}
    assert "Unused" not in shapes and "Name" not in shapes


def test_metadata_keeps_what_a_request_is_written_and_signed_with():
    reduced = r.reduce(model({}, {}, jsonVersion="1.0", targetPrefix="Svc_1", signingName="svc",
                             endpointPrefix="api.svc", uid="svc-2020", apiVersion="2020-01-01",
                             protocols=["smithy-rpc-v2-cbor", "json"]))

    assert reduced["metadata"] == {"protocol": "json", "jsonVersion": "1.0", "targetPrefix": "Svc_1",
                                   "endpointPrefix": "api.svc", "signingName": "svc"}


def test_a_rest_json_model_keeps_where_each_part_of_a_request_goes():
    shapes = {
        "PutRequest": {"type": "structure", "payload": "Body", "members": {
            "Name": {"shape": "Name", "location": "uri", "locationName": "name"},
            "Tags": {"shape": "Name", "location": "header", "locationName": "x-tags", "jsonvalue": True},
            "Body": {"shape": "Body", "locationName": "body"}}},
        "Name": {"type": "string"},
        "Body": {"type": "structure", "members": {"Size": {"shape": "Size", "locationName": "size"}}},
        "Size": {"type": "integer"}}
    put = operation("PutRequest", "PUT", "/things/{name}")
    reduced = r.reduce(model({"PutThing": put, "ListThings": operation(method="GET", uri="/things")}, shapes,
                             protocol="rest-json", jsonVersion="1.1", endpointPrefix="svc"))

    assert reduced["metadata"] == {"protocol": "rest-json", "endpointPrefix": "svc"}
    assert reduced["operations"] == {"listThings": {"method": "GET", "uri": "/things"},
                                     "putThing": {"method": "PUT", "uri": "/things/{name}", "input": "PutRequest"}}
    assert reduced["shapes"]["PutRequest"] == {"type": "structure", "payload": "Body", "members": {
        "Name": {"shape": "string", "location": "uri", "locationName": "name"},
        "Tags": {"shape": "string", "location": "header", "locationName": "x-tags", "jsonvalue": True},
        "Body": {"shape": "Body", "locationName": "body"}}}
    assert reduced["shapes"]["Body"]["members"] == {"Size": {"shape": "integer", "locationName": "size"}}


def test_an_operation_that_takes_an_event_stream_is_left_out():
    shapes = {
        "TalkRequest": {"type": "structure", "payload": "Body", "members": {"Body": {"shape": "Talk"}}},
        "Talk": {"type": "structure", "members": {"Chunk": {"shape": "Chunk"}}, "eventstream": True},
        "Chunk": {"type": "structure", "members": {}, "event": True}}
    operations = {"Talk": operation("TalkRequest"), "Listen": operation()}
    reduced = r.reduce(model(operations, shapes, protocol="rest-json", endpointPrefix="svc"))

    assert list(reduced["operations"]) == ["listen"]
    assert reduced["shapes"] == {}


QUERY_SHAPES = {
    "In": {"type": "structure", "members": {
        "Items": {"shape": "Items", "locationName": "item"}, "Plain": {"shape": "Plain"},
        "Map": {"shape": "Map", "locationName": "map", "queryName": "TheMap"}}},
    "Items": {"type": "list", "member": {"shape": "Text", "locationName": "Entry"}},
    "Plain": {"type": "list", "member": {"shape": "Text"}},
    "Map": {"type": "map", "key": {"shape": "Text", "locationName": "Name"}, "value": {"shape": "Text"}},
    "Text": {"type": "string"}}


def test_a_query_model_keeps_the_names_of_its_form_fields():
    reduced = r.reduce(model({"Put": operation("In")}, QUERY_SHAPES, protocol="query", apiVersion="2020-01-01",
                             endpointPrefix="svc"))

    assert reduced["metadata"] == {"protocol": "query", "apiVersion": "2020-01-01", "endpointPrefix": "svc"}
    assert reduced["operations"] == {"put": {"input": "In"}}
    assert reduced["shapes"] == {
        "In": {"type": "structure", "members": {"Items": {"shape": "Items", "locationName": "item"},
                                                "Plain": {"shape": "Plain"},
                                                "Map": {"shape": "Map", "locationName": "map"}}},
        "Items": {"type": "list", "member": "string", "memberName": "Entry"},
        "Map": {"type": "map", "value": "string", "keyName": "Name"},
        "Plain": {"type": "list", "member": "string"}}


def test_an_ec2_model_keeps_the_names_ec2_reads():
    shapes = r.reduce(model({"Put": operation("In")}, QUERY_SHAPES, protocol="ec2"))["shapes"]

    assert shapes["In"]["members"] == {"Items": {"shape": "Items", "locationName": "Item"},
                                       "Plain": {"shape": "Plain"},
                                       "Map": {"shape": "Map", "locationName": "TheMap"}}
    assert shapes["Items"] == {"type": "list", "member": "string"}


def test_a_rest_xml_model_keeps_the_elements_and_attributes_of_a_body():
    shapes = {
        "In": {"type": "structure", "payload": "Body", "members": {
            "Body": {"shape": "Body", "locationName": "TheBody", "xmlNamespace": {"uri": "u"}}}},
        "Body": {"type": "structure", "members": {
            "Flat": {"shape": "Flat"}, "Kind": {"shape": "Text", "locationName": "x:kind", "xmlAttribute": True},
            "Owner": {"shape": "Owner"}}},
        "Flat": {"type": "list", "member": {"shape": "Text", "locationName": "Entry"}, "flattened": True},
        "Owner": {"type": "structure", "members": {}, "locationName": "the-owner",
                  "xmlNamespace": {"prefix": "x", "uri": "v"}},
        "Text": {"type": "string"}}
    put = {**operation(method="PUT", uri="/{Id}"),
           "input": {"shape": "In", "locationName": "PutRequest", "xmlNamespace": {"uri": "w"}}}
    reduced = r.reduce(model({"Put": put}, shapes, protocol="rest-xml", endpointPrefix="svc"))

    assert reduced["metadata"] == {"protocol": "rest-xml", "endpointPrefix": "svc"}
    assert reduced["operations"]["put"] == {"method": "PUT", "uri": "/{Id}", "input": "In",
                                            "locationName": "PutRequest", "xmlNamespace": {"xmlns": "w"}}
    assert reduced["shapes"]["In"]["members"] == {
        "Body": {"shape": "Body", "xmlNamespace": {"xmlns": "u"}, "locationName": "TheBody"}}
    assert reduced["shapes"]["Body"]["members"] == {
        "Flat": {"shape": "Flat", "flattened": True},
        "Kind": {"shape": "string", "xmlAttribute": True, "locationName": "x:kind"},
        "Owner": {"shape": "Owner", "xmlNamespace": {"xmlns:x": "v"}, "locationName": "the-owner"}}
    assert reduced["shapes"]["Flat"] == {"type": "list", "member": "string", "memberName": "Entry"}


def test_a_map_of_a_rest_xml_model_keeps_the_names_of_its_keys_and_values():
    shapes = {
        "In": {"type": "structure", "members": {"Tags": {"shape": "Tags"}, "Plain": {"shape": "Plain"}}},
        "Tags": {"type": "map", "key": {"shape": "Text", "locationName": "Name"}, "value": {"shape": "Value"}},
        "Plain": {"type": "map", "key": {"shape": "Text"}, "value": {"shape": "Text"}},
        "Value": {"type": "string", "locationName": "Content"},
        "Text": {"type": "string"}}
    kept = r.reduce(model({"Put": operation("In")}, shapes, protocol="rest-xml"))["shapes"]

    assert kept["Tags"] == {"type": "map", "value": "string", "keyName": "Name", "valueName": "Content"}
    assert kept["Plain"] == {"type": "map", "value": "string"}


def test_a_flattened_shape_of_a_query_model_is_refused():
    with pytest.raises(ValueError, match="list ItemList is flattened"):
        r.reduce(model({"PutThing": operation("PutRequest")}, SHAPES, protocol="query"))


def test_an_operation_that_does_not_start_with_a_capital_is_refused():
    with pytest.raises(ValueError, match="putThing"):
        r.reduce(model({"putThing": operation()}, {}))


def test_a_shape_named_as_a_scalar_type_is_refused():
    shapes = {"In": {"type": "structure", "members": {"A": {"shape": "string"}}},
              "string": {"type": "structure", "members": {}}}

    with pytest.raises(ValueError, match="string"):
        r.reduce(model({"Put": operation("In")}, shapes))


def test_a_json_model_keeps_the_outputs_and_names_the_errors_an_operation_gives():
    shapes = {
        "Answer": {"type": "structure", "members": {"Item": {"shape": "Item"}, "KMSKeyId": {"shape": "Text"}}},
        "Item": {"type": "structure", "members": {"Text": {"shape": "Text"}}}, "Text": {"type": "string"},
        "NotFound": {"type": "structure", "exception": True}, "DBGoneFault": {"type": "structure", "exception": True},
        "Unused": {"type": "structure", "exception": True}}
    get = {**operation(), "output": {"shape": "Answer"}, "errors": [{"shape": "NotFound"}, {"shape": "DBGoneFault"}]}
    reduced = r.reduce(model({"GetThing": get}, shapes))

    assert reduced["operations"] == {"getThing": {"output": "Answer"}}
    assert reduced["shapes"] == {
        "Answer": {"type": "structure", "members": {"Item": {"shape": "Item"},
                                                    "KMSKeyId": {"shape": "string", "sdkName": "KmsKeyId"}}},
        "Item": {"type": "structure", "members": {"Text": {"shape": "string"}}}}
    assert reduced["errors"] == {"DBGoneFault": "DbGoneException", "NotFound": "NotFoundException"}


def test_a_cbor_model_keys_the_errors_by_their_shape():
    shapes = {"Answer": {"type": "structure"}, "NoSuchThing": {"type": "structure", "error": {"code": "Other"}}}
    get = {**operation(), "output": {"shape": "Answer"}, "errors": [{"shape": "NoSuchThing"}]}
    reduced = r.reduce(model({"GetThing": get}, shapes, protocol="smithy-rpc-v2-cbor"))

    assert reduced["operations"] == {"getThing": {"output": "Answer"}}
    assert reduced["errors"] == {"NoSuchThing": "NoSuchThingException"}


def test_a_query_model_keys_the_errors_by_their_code():
    shapes = {"NoSuchEntityException": {"type": "structure", "error": {"code": "NoSuchEntity"}, "exception": True},
              "LockedFault": {"type": "structure", "exception": True}}
    get = {**operation(), "errors": [{"shape": "NoSuchEntityException"}, {"shape": "LockedFault"}]}

    assert r.reduce(model({"GetThing": get}, shapes, protocol="query"))["errors"] == {
        "LockedFault": "LockedException", "NoSuchEntity": "NoSuchEntityException"}


def test_an_ec2_model_names_a_member_of_a_response_where_it_differs():
    shapes = {
        "Answer": {"type": "structure", "members": {
            "VpcId": {"shape": "Text", "locationName": "vpcId"}, "DeviceId": {"shape": "Text"},
            "Sent": {"shape": "Text", "locationName": "given", "queryName": "Asked"},
            "Items": {"shape": "TextList", "locationName": "itemSet"}}},
        "Asked": {"type": "structure", "members": {"DeviceId": {"shape": "Text"}}},
        "TextList": {"type": "list", "member": {"shape": "Text", "locationName": "item"}}, "Text": {"type": "string"}}
    get = {**operation("Asked"), "output": {"shape": "Answer"}}
    reduced = r.reduce(model({"GetThing": get}, shapes, protocol="ec2"))["shapes"]

    assert reduced["Answer"]["members"] == {
        "VpcId": {"shape": "string"}, "DeviceId": {"shape": "string", "responseName": "DeviceId"},
        "Sent": {"shape": "string", "locationName": "Asked", "responseName": "given"},
        "Items": {"shape": "TextList", "locationName": "ItemSet"}}
    assert reduced["Asked"]["members"] == {"DeviceId": {"shape": "string"}}


def test_an_ec2_response_list_keeps_the_name_of_its_items_unless_it_is_item():
    shapes = {"Answer": {"type": "structure", "members": {"Items": {"shape": "TextList"}, "Rest": {"shape": "Rest"}}},
              "Asked": {"type": "structure", "members": {"Sent": {"shape": "Sent"}}},
              "Sent": {"type": "list", "member": {"shape": "Text", "locationName": "SentId"}},
              "TextList": {"type": "list", "member": {"shape": "Text", "locationName": "GroupId"}},
              "Rest": {"type": "list", "member": {"shape": "Text", "locationName": "item"}}, "Text": {"type": "string"}}
    get = {**operation("Asked"), "output": {"shape": "Answer"}}
    reduced = r.reduce(model({"GetThing": get}, shapes, protocol="ec2"))["shapes"]

    assert reduced["TextList"] == {"type": "list", "member": "string", "memberName": "GroupId"}
    assert reduced["Rest"] == reduced["Sent"] == {"type": "list", "member": "string"}


def test_a_file_holds_one_operation_or_shape_a_line_and_reads_back():
    reduced = r.reduce(model({"PutThing": operation("PutRequest")}, SHAPES))
    text = r.render(reduced)

    assert json.loads(text) == reduced
    assert len(text.splitlines()) == 9 + len(reduced["operations"]) + len(reduced["shapes"])


def test_only_a_structure_of_a_response_keeps_its_required_members():
    get = {**operation(), "output": {"shape": "PutRequest"}}

    answered = r.reduce(model({"GetThing": get}, SHAPES))
    sent = r.reduce(model({"PutThing": operation("PutRequest")}, SHAPES))

    assert answered["shapes"]["PutRequest"]["required"] == ["Name"]
    assert "required" not in sent["shapes"]["PutRequest"]


def test_check_names_a_stale_file_and_a_file_of_no_model(tmp_path, monkeypatch):
    monkeypatch.setattr(r, "resolve_botocore_data", lambda given: (tmp_path, "botocore test"))
    monkeypatch.setattr(r, "load_models", lambda data: {
        "svc": model({"PutThing": operation("PutRequest")}, SHAPES, endpointPrefix="svc"),
        "other": model({}, {}, endpointPrefix="other"),
        "xml": model({}, {}, endpointPrefix="svc", protocol="unheard-of")})
    monkeypatch.setattr(r, "served_scopes", lambda: {"svc"})
    output = tmp_path / "out"

    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0
    (output / "gone.json").write_text("{}\n", encoding="utf-8")
    assert r.main(["--check", "--output", str(output)]) == 1
    assert r.main(["--output", str(output)]) == 0
    assert sorted(path.name for path in output.iterdir()) == ["svc.json"]


def test_a_member_carries_its_sdk_name_where_it_is_not_the_models():
    shapes = {"In": {"type": "structure", "members": {
        "QueueUrl": {"shape": "Text"}, "taskDefinition": {"shape": "Text"}, "SSEType": {"shape": "Text"},
        "package": {"shape": "Text"}, "Value": {"shape": "AttributeValue"}}},
        "AttributeValue": {"type": "structure", "members": {"NULL": {"shape": "Flag"}}},
        "Text": {"type": "string"}, "Flag": {"type": "boolean"}}

    kept = r.reduce(model({"Put": operation("In")}, shapes, serviceId="DynamoDB"))["shapes"]

    assert kept["In"]["members"] == {
        "QueueUrl": {"shape": "string"},
        "taskDefinition": {"shape": "string", "sdkName": "TaskDefinition"},
        "SSEType": {"shape": "string", "sdkName": "SseType"},
        "package": {"shape": "string", "sdkName": "PackageValue"},
        "Value": {"shape": "AttributeValue"}}
    assert kept["AttributeValue"]["members"] == {
        "NULL": {"shape": "boolean", "sdkName": "Nul", "sdkAliases": ["Null"]}}


def test_a_copy_request_of_s3_also_takes_the_new_names_of_the_sdk():
    shapes = {"CopyObjectRequest": {"type": "structure", "members": {
        "Bucket": {"shape": "Text", "location": "uri", "locationName": "Bucket"}, "CopySource": {"shape": "Text"}}},
        "Text": {"type": "string"}}
    s3 = model({"CopyObject": operation("CopyObjectRequest")}, shapes, serviceId="S3", protocol="rest-xml")

    assert r.reduce(s3)["shapes"]["CopyObjectRequest"]["members"] == {
        "Bucket": {"shape": "string", "location": "uri", "locationName": "Bucket", "sdkAliases": ["DestinationBucket"]},
        "CopySource": {"shape": "string"}}


def test_an_operation_carries_its_sdk_name_where_it_is_not_the_models():
    operations = r.reduce(model({"PutDBThing": operation(), "PutThing": operation()}, {}))["operations"]

    assert operations == {"putDBThing": {"sdkName": "PutDbThing"}, "putThing": {}}


def test_a_streamed_member_and_a_document_are_marked():
    shapes = {"In": {"type": "structure", "members": {
        "Body": {"shape": "Bytes", "streaming": True}, "Stream": {"shape": "Streamed"}, "Any": {"shape": "Any"}}},
        "Bytes": {"type": "blob"}, "Streamed": {"type": "blob", "streaming": True},
        "Any": {"type": "structure", "members": {}, "document": True}}

    kept = r.reduce(model({"Put": operation("In")}, shapes))["shapes"]
    assert kept["In"]["members"] == {"Body": {"shape": "blob", "streaming": True},
                                     "Stream": {"shape": "blob", "streaming": True}, "Any": {"shape": "Any"}}
    assert kept["Any"] == {"type": "structure", "members": {}, "document": True}


def test_a_model_is_kept_when_floci_serves_the_scope_its_requests_are_signed_with():
    models = {"byPrefix": model({}, {}, endpointPrefix="a"),
              "bySigningName": model({}, {}, endpointPrefix="api.b", signingName="b"),
              "prefixOnly": model({}, {}, endpointPrefix="c", signingName="other"),
              "unserved": model({}, {}, endpointPrefix="d")}

    assert sorted(r.served(models, {"a", "b", "c"})) == ["byPrefix", "bySigningName"]


@pytest.mark.parametrize("metadata, protocol", [
    ({"protocol": "json"}, "json"), ({"protocol": "query", "protocols": ["query", "json"]}, "json"),
    ({"protocol": "rest-json"}, "rest-json"), ({"protocol": "rest-json", "protocols": ["rest-json", "json"]}, "json"),
    ({"protocol": "query", "protocols": ["query"]}, "query"), ({"protocol": "ec2"}, "ec2"),
    ({"protocol": "rest-xml"}, "rest-xml"), ({"protocol": "unheard-of"}, None),
    ({"protocol": "smithy-rpc-v2-cbor", "targetPrefix": "Svc_1"}, "smithy-rpc-v2-cbor")])
def test_a_model_is_written_in_the_first_protocol_a_writer_knows(metadata, protocol):
    models = {"svc": model({}, {}, endpointPrefix="svc", **metadata)}

    assert r.protocol_of(models["svc"]) == protocol
    assert list(r.written(models, {"svc"}, {"Svc_1"})) == (["svc"] if protocol else [])


def test_a_cbor_model_is_left_out_when_the_catalog_does_not_route_its_target_prefix():
    models = {"svc": model({}, {}, endpointPrefix="svc", protocol="smithy-rpc-v2-cbor", targetPrefix="Svc_1")}

    assert r.written(models, {"svc"}, {"Svc_10"}) == {}


def test_an_action_that_answers_with_an_event_stream_is_marked_and_has_no_output():
    shapes = {"Answer": {"type": "structure", "members": {"Events": {"shape": "Events"}}},
              "Events": {"type": "structure", "eventstream": True, "members": {"Text": {"shape": "Text"}}},
              "Text": {"type": "string"}}
    get = {**operation(), "output": {"shape": "Answer"}}
    reduced = r.reduce(model({"GetThing": get}, shapes))

    assert reduced["operations"] == {"getThing": {"eventStream": True}}
    assert reduced["shapes"] == {}


def test_a_head_request_names_the_error_it_gives():
    shapes = {"NoSuchThing": {"type": "structure", "exception": True}}
    head = {"http": {"method": "HEAD", "requestUri": "/"}, "errors": [{"shape": "NoSuchThing"}]}
    reduced = r.reduce(model({"HeadThing": head, "HeadOther": {**head, "errors": []}}, shapes, protocol="rest-xml"))

    assert reduced["operations"] == {"headThing": {"method": "HEAD", "uri": "/", "notFound": "NoSuchThing"},
                                     "headOther": {"method": "HEAD", "uri": "/"}}


def test_an_operation_names_the_ids_the_sdk_shortens():
    shapes = {"Answer": {"type": "structure", "members": {"HostedZone": {"shape": "HostedZone"}}},
              "HostedZone": {"type": "structure", "members": {"Id": {"shape": "Text"}}}, "Text": {"type": "string"}}
    get = {**operation(), "output": {"shape": "Answer"}}
    route53 = model({"GetHostedZone": get, "ListHostedZonesByName": get}, shapes, serviceId="Route 53")

    assert {name: call.get("shortIds") for name, call in r.reduce(route53)["operations"].items()} == {
        "getHostedZone": ["HostedZone.Id"], "listHostedZonesByName": None}
