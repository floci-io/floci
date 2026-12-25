"""Semantic mapping and recursive request-member coverage for DynamoDB IAM conditions."""
import json
import subprocess

import pytest

from regen_dynamodb_condition_keys import (OUTPUT, action_keys, leading_key_rules, member_paths, part_of,
                                           request_members, request_values, resource_types, select_rules)


def test_resource_and_action_keys_are_combined():
    reference = {"Resources": [{"Name": "table", "ConditionKeys": ["aws:ResourceTag/${TagKey}"]}],
                 "Actions": [{"Name": "GetItem", "ActionConditionKeys": ["dynamodb:Select"],
                              "Resources": [{"Name": "table"}]}]}
    assert action_keys(reference) == {"dynamodb:GetItem": ["aws:ResourceTag/${TagKey}", "dynamodb:Select"]}


def test_resource_types_are_recorded_per_action():
    reference = {"Actions": [
        {"Name": "RestoreTableFromBackup", "Resources": [{"Name": "table"}, {"Name": "backup"}]},
        {"Name": "GetRecords", "Resources": [{"Name": "stream"}]}, {"Name": "ListTables"}]}
    assert resource_types(reference) == {"dynamodb:GetRecords": ["stream"], "dynamodb:ListTables": [],
                                         "dynamodb:RestoreTableFromBackup": ["backup", "table"]}


def test_nested_batch_member_paths_and_recursive_shapes():
    model = {"operations": {"BatchGetItem": {"input": {"shape": "Input"}}}, "shapes": {
        "Input": {"members": {"RequestItems": {"shape": "Map"}}},
        "Map": {"value": {"shape": "Request"}},
        "Request": {"members": {"ProjectionExpression": {"shape": "String"},
                                "Recursive": {"shape": "Request"}}}, "String": {}}}
    assert member_paths(model, "Input", {"ProjectionExpression"}) == ["RequestItems.*.ProjectionExpression"]
    assert request_members(model, {"dynamodb:BatchGetItem": ["dynamodb:Attributes"]}) == {
        "BatchGetItem": {"dynamodb:Attributes": ["RequestItems.*.ProjectionExpression"]}}


def test_all_five_select_actions_are_vendored_and_the_four_reads_the_emulator_builds_choose_theirs():
    document = json.loads(OUTPUT.read_text())
    assert {action for action, keys in document["actions"].items() if "dynamodb:Select" in keys} == {
        "dynamodb:GetItem", "dynamodb:BatchGetItem", "dynamodb:PartiQLSelect",
        "dynamodb:Query", "dynamodb:Scan"}
    select = document["select"]
    assert select["key"] == "dynamodb:Select"
    assert set(select["operations"]) == {"BatchGetItem", "GetItem", "Query", "Scan"}
    assert select["operations"]["BatchGetItem"] == [
        {"members": ["RequestItems.*.AttributesToGet", "RequestItems.*.ProjectionExpression"],
         "value": "SPECIFIC_ATTRIBUTES"}, {"value": "ALL_ATTRIBUTES"}]
    assert select["operations"]["Scan"] == [
        {"members": ["Select"]},
        {"members": ["AttributesToGet", "ProjectionExpression"], "value": "SPECIFIC_ATTRIBUTES"},
        {"members": ["IndexName"], "value": "ALL_PROJECTED_ATTRIBUTES"}, {"value": "ALL_ATTRIBUTES"}]


EMULATOR = {"methods": {"returning": {"key": "dynamodb:ReturnValues", "default": "NONE"},
                        "reporting_capacity": {"key": "dynamodb:ReturnConsumedCapacity"}},
            "handlers": [
                {"file": "put_item.rs", "operation": "PutItem", "calls": [
                    {"method": "returning", "argument": "input.return_values.as_deref()",
                     "action": "dynamodb:PutItem", "member": "ReturnValues"},
                    {"method": "reporting_capacity", "argument": "input.return_consumed_capacity.as_deref()",
                     "action": "dynamodb:PutItem", "member": "ReturnConsumedCapacity"}]},
                {"file": "transact_get_items.rs", "operation": "TransactGetItems", "calls": [
                    {"method": "reporting_capacity", "argument": "input.return_consumed_capacity.as_deref()",
                     "action": "dynamodb:GetItem", "member": "ReturnConsumedCapacity"}]},
                {"file": "transact_write_items.rs", "operation": "TransactWriteItems", "calls": [
                    {"method": "returning", "argument": "requested.return_values_on_condition_check_failure()"}]},
                {"file": "search_vectors.rs", "operation": "SearchVectors", "calls": [
                    {"method": "reporting_capacity", "argument": "input.return_consumed_capacity.as_deref()",
                     "action": "dynamodb:SearchVectors", "member": "ReturnConsumedCapacity"}]}]}
EMULATED_MODEL = {"operations": {name: {"input": {"shape": f"{name}Input"}} for name in
                                 ("PutItem", "TransactGetItems", "TransactWriteItems", "SearchVectors")},
                  "shapes": {"PutItemInput": {"members": {"ReturnValues": {}, "ReturnConsumedCapacity": {}}},
                             "TransactGetItemsInput": {"members": {"ReturnConsumedCapacity": {}}},
                             "TransactWriteItemsInput": {"members": {}},
                             "SearchVectorsInput": {"members": {"ReturnConsumedCapacity": {}}}}}


def test_a_key_the_emulator_gives_from_a_member_for_the_operations_own_action_is_read_with_its_default():
    keys = {"dynamodb:PutItem": ["dynamodb:ReturnConsumedCapacity", "dynamodb:ReturnValues"],
            "dynamodb:GetItem": ["dynamodb:ReturnConsumedCapacity"], "dynamodb:SearchVectors": []}
    assert request_values(EMULATED_MODEL, keys, EMULATOR) == {"PutItem": {
        "dynamodb:ReturnConsumedCapacity": {"member": "ReturnConsumedCapacity"},
        "dynamodb:ReturnValues": {"member": "ReturnValues", "default": "NONE"}}}


def test_a_key_the_service_reference_does_not_give_the_action_is_left_out():
    keys = {"dynamodb:PutItem": ["dynamodb:ReturnValues"]}
    assert request_values(EMULATED_MODEL, keys, EMULATOR) == {"PutItem": {
        "dynamodb:ReturnValues": {"member": "ReturnValues", "default": "NONE"}}}


def test_a_member_the_request_does_not_have_or_a_key_given_twice_is_refused():
    keys = {"dynamodb:PutItem": ["dynamodb:ReturnValues"]}
    renamed = json.loads(json.dumps(EMULATOR))
    renamed["handlers"][0]["calls"][0]["member"] = "ReturnMode"
    with pytest.raises(ValueError, match="no member ReturnMode"):
        request_values(EMULATED_MODEL, keys, renamed)
    doubled = json.loads(json.dumps(EMULATOR))
    doubled["handlers"][0]["calls"].append(doubled["handlers"][0]["calls"][0])
    with pytest.raises(ValueError, match="two values for dynamodb:ReturnValues"):
        request_values(EMULATED_MODEL, keys, doubled)


SELECTING = {
    "selections": {"key": "dynamodb:Select", "constructors": {
        "projected": {"parameter": "projection", "given": "SPECIFIC_ATTRIBUTES", "otherwise": "ALL_ATTRIBUTES"},
        "selected": {"parameter": "selection", "variants": {
            "Specific": "SPECIFIC_ATTRIBUTES", "AllAttributes": "ALL_ATTRIBUTES",
            "AllProjected": "ALL_PROJECTED_ATTRIBUTES", "Count": "COUNT"}}},
        "resolution": {"parameters": ["select", "projection_member", "requested", "on_index"], "stated": "select",
                       "unstated": [{"when": "requested", "variant": "Specific"},
                                    {"when": "on_index", "variant": "AllProjected"}, {"variant": "AllAttributes"}]}},
    "handlers": [
        {"file": "get_item.rs", "operation": "GetItem", "calls": [], "selections": [
            {"constructor": "projected", "action": "dynamodb:GetItem",
             "members": {"projection": ["AttributesToGet", "ProjectionExpression"]}}]},
        {"file": "query.rs", "operation": "Query", "calls": [], "selections": [
            {"constructor": "selected", "action": "dynamodb:Query", "members": {
                "select": ["Select"], "requested": ["ProjectionExpression"], "on_index": ["IndexName"]}}]},
        {"file": "transact_get_items.rs", "operation": "TransactGetItems", "calls": [], "selections": [
            {"constructor": "projected", "action": "dynamodb:GetItem",
             "members": {"projection": ["ProjectionExpression"]}}]}]}
SELECTING_MODEL = {"operations": {name: {"input": {"shape": f"{name}Input"}} for name in
                                  ("GetItem", "Query", "TransactGetItems")},
                   "shapes": {"GetItemInput": {"members": {"AttributesToGet": {"shape": "S"},
                                                           "ProjectionExpression": {"shape": "S"}}},
                              "QueryInput": {"members": {"Select": {"shape": "S"}, "IndexName": {"shape": "S"},
                                                         "ProjectionExpression": {"shape": "S"}}},
                              "TransactGetItemsInput": {"members": {"TransactItems": {"shape": "Items"}}},
                              "Items": {"member": {"shape": "Item"}},
                              "Item": {"members": {"Get": {"shape": "Get"}}},
                              "Get": {"members": {"ProjectionExpression": {"shape": "S"}}}, "S": {}}}


def test_a_read_the_emulator_builds_for_its_own_action_chooses_its_selection_by_its_members_in_order():
    keys = {"dynamodb:GetItem": ["dynamodb:Select"], "dynamodb:Query": ["dynamodb:Select"]}
    assert select_rules(SELECTING_MODEL, keys, SELECTING) == {"key": "dynamodb:Select", "operations": {
        "GetItem": [{"members": ["AttributesToGet", "ProjectionExpression"], "value": "SPECIFIC_ATTRIBUTES"},
                    {"value": "ALL_ATTRIBUTES"}],
        "Query": [{"members": ["Select"]}, {"members": ["ProjectionExpression"], "value": "SPECIFIC_ATTRIBUTES"},
                  {"members": ["IndexName"], "value": "ALL_PROJECTED_ATTRIBUTES"}, {"value": "ALL_ATTRIBUTES"}]}}


def test_a_read_whose_action_the_service_reference_gives_no_select_chooses_none():
    keys = {"dynamodb:GetItem": ["dynamodb:Select"], "dynamodb:Query": []}
    assert set(select_rules(SELECTING_MODEL, keys, SELECTING)["operations"]) == {"GetItem"}


def test_a_selection_built_from_a_member_the_request_does_not_have_is_refused():
    renamed = json.loads(json.dumps(SELECTING))
    renamed["handlers"][1]["selections"][0]["members"]["on_index"] = ["IndexArn"]
    with pytest.raises(ValueError, match="no member the emulator chooses its selection by"):
        select_rules(SELECTING_MODEL, {"dynamodb:Query": ["dynamodb:Select"]}, renamed)


def test_a_selection_chosen_two_ways_is_refused():
    doubled = json.loads(json.dumps(SELECTING))
    doubled["handlers"][0]["selections"].append({"constructor": "projected", "action": "dynamodb:GetItem",
                                                 "members": {"projection": ["ProjectionExpression"]}})
    with pytest.raises(ValueError, match="chooses GetItem's selection two ways"):
        select_rules(SELECTING_MODEL, {"dynamodb:GetItem": ["dynamodb:Select"]}, doubled)


def test_the_vendored_table_reads_return_values_and_capacity_from_the_emulators_members():
    values = json.loads(OUTPUT.read_text())["requestValues"]
    assert {operation for operation, keys in values.items() if "dynamodb:ReturnValues" in keys} == {
        "PutItem", "UpdateItem", "DeleteItem"}
    assert all(keys["dynamodb:ReturnValues"] == {"member": "ReturnValues", "default": "NONE"}
               for keys in values.values() if "dynamodb:ReturnValues" in keys)
    assert {operation for operation, keys in values.items() if "dynamodb:ReturnConsumedCapacity" in keys} == {
        "BatchGetItem", "BatchWriteItem", "DeleteItem", "GetItem", "PutItem", "Query", "Scan", "UpdateItem"}
    assert all(keys["dynamodb:ReturnConsumedCapacity"] == {"member": "ReturnConsumedCapacity"}
               for keys in values.values() if "dynamodb:ReturnConsumedCapacity" in keys)


ADDRESSING_MODEL = {"operations": {name: {"input": {"shape": f"{name}Input"}} for name in
                                   ("GetItem", "BatchGetItem", "TransactGetItems", "Query", "Scan", "ExecuteStatement")},
                    "shapes": {
                        "GetItemInput": {"type": "structure", "members": {"TableName": {"shape": "S"},
                                                                          "Key": {"shape": "Key"}}},
                        "BatchGetItemInput": {"type": "structure", "members": {"RequestItems": {"shape": "Tables"}}},
                        "Tables": {"type": "map", "value": {"shape": "KeysAndAttributes"}},
                        "KeysAndAttributes": {"type": "structure", "members": {"Keys": {"shape": "Keys"}}},
                        "Keys": {"type": "list", "member": {"shape": "Key"}},
                        "TransactGetItemsInput": {"type": "structure", "members": {"TransactItems": {"shape": "Items"}}},
                        "Items": {"type": "list", "member": {"shape": "Item"}},
                        "Item": {"type": "structure", "members": {"Get": {"shape": "Get"}}},
                        "Get": {"type": "structure", "members": {"TableName": {"shape": "S"}, "Key": {"shape": "Key"}}},
                        "Key": {"type": "map", "value": {"shape": "AttributeValue"}},
                        "AttributeValue": {"type": "structure"}, "S": {"type": "string"}}}
STATEMENTS = {"Insert": {"action": "dynamodb:PartiQLInsert", "map": "item"},
              "Select": {"action": "dynamodb:PartiQLSelect", "filter": "filter", "unpinned": "none",
                         "unfiltered": "none"},
              "Exists": {"action": "dynamodb:PartiQLSelect", "filter": "filter", "unpinned": "unknown",
                         "unfiltered": "none"}}
ADDRESSING = {
    "addressing": {"key": "dynamodb:LeadingKeys", "texts": {"N": "canonical_number_text", "S": "clone"},
                   "constructors": {"of_maps": {"addresses": "maps", "position": 1},
                                    "of_values": {"addresses": "values", "position": 0},
                                    "of_statement": {"addresses": "statement", "position": 1},
                                    "whole_table": {"addresses": "none"}, "unknown": {"addresses": "unknown"}},
                   "statements": STATEMENTS},
    "handlers": [
        {"operation": "GetItem", "addressing": [{"constructor": "of_maps", "action": "dynamodb:GetItem",
                                                 "maps": ["Key"]}]},
        {"operation": "BatchGetItem", "addressing": [{"constructor": "of_maps", "action": "dynamodb:BatchGetItem",
                                                      "maps": ["RequestItems.*.Keys.*"]}]},
        {"operation": "TransactGetItems", "addressing": [{"constructor": "of_maps", "action": "dynamodb:GetItem",
                                                          "maps": ["TransactItems.*.Get.Key"]}]},
        {"operation": "Query", "addressing": [{"constructor": "of_values", "action": "dynamodb:Query",
                                               "keyCondition": {"expression": "KeyConditionExpression"}}]},
        {"operation": "Scan", "addressing": [{"constructor": "whole_table", "action": "dynamodb:Scan"}]},
        {"operation": "ExecuteStatement", "addressing": [{"constructor": "of_statement", "statement": "Statement",
                                                          "parameters": "Parameters"}]}]}
LEADING = {action: ["dynamodb:LeadingKeys"] for action in (
    "dynamodb:GetItem", "dynamodb:BatchGetItem", "dynamodb:Query", "dynamodb:PartiQLSelect", "dynamodb:PartiQLInsert")}


@pytest.mark.parametrize("shape, path, part", [
    ("GetItemInput", "Key", "Key"),
    ("TransactGetItemsInput", "TransactItems.*.Get.Key", "Key"),
    ("BatchGetItemInput", "RequestItems.*.Keys.*", "RequestItems.*.Keys.*")])
def test_a_path_is_read_from_the_part_naming_its_table(shape, path, part):
    assert part_of(ADDRESSING_MODEL, shape, path) == part


def test_each_action_the_reference_gives_the_key_is_addressed_as_the_emulator_reads_it():
    assert leading_key_rules(ADDRESSING_MODEL, {**LEADING, "dynamodb:Scan": []}, ADDRESSING) == {
        "key": "dynamodb:LeadingKeys", "texts": {"N": "canonical_number_text", "S": "clone"}, "actions": {
            "dynamodb:BatchGetItem": {"maps": ["RequestItems.*.Keys.*"]},
            "dynamodb:GetItem": {"maps": ["Key"]},
            "dynamodb:PartiQLInsert": {"statement": "Statement", "parameters": "Parameters",
                                       "statements": {"Insert": {"map": "item"}}},
            "dynamodb:PartiQLSelect": {"statement": "Statement", "parameters": "Parameters", "statements": {
                "Exists": {"filter": "filter", "unpinned": "unknown", "unfiltered": "none"},
                "Select": {"filter": "filter", "unpinned": "none", "unfiltered": "none"}}},
            "dynamodb:Query": {"keyCondition": {"expression": "KeyConditionExpression"}}}}


def test_an_action_the_reference_gives_the_key_with_no_reading_is_refused():
    with pytest.raises(ValueError, match="no partitions for dynamodb:PutItem"):
        leading_key_rules(ADDRESSING_MODEL, {**LEADING, "dynamodb:PutItem": ["dynamodb:LeadingKeys"]}, ADDRESSING)


def test_an_action_addressed_two_ways_is_refused():
    doubled = json.loads(json.dumps(ADDRESSING))
    doubled["handlers"][2]["addressing"][0]["maps"] = ["TransactItems.*.Get"]
    with pytest.raises(ValueError, match="addresses dynamodb:GetItem's partitions two ways"):
        leading_key_rules(ADDRESSING_MODEL, LEADING, doubled)


def test_statements_read_from_two_members_are_refused():
    doubled = json.loads(json.dumps(ADDRESSING))
    doubled["handlers"].append({"operation": "ExecuteStatement", "addressing": [
        {"constructor": "of_statement", "statement": "Text", "parameters": "Parameters"}]})
    with pytest.raises(ValueError, match="reads dynamodb:PartiQL\\w+'s statements from two members"):
        leading_key_rules(ADDRESSING_MODEL, LEADING, doubled)


def test_the_vendored_table_addresses_the_partitions_of_each_action_the_reference_gives_the_key():
    document = json.loads(OUTPUT.read_text())
    leading = document["leadingKeys"]
    assert set(leading["actions"]) == {action for action, keys in document["actions"].items()
                                       if leading["key"] in keys}
    assert set(leading["actions"]) == {f"dynamodb:{name}" for name in (
        "BatchGetItem", "BatchWriteItem", "ConditionCheckItem", "DeleteItem", "GetItem", "PartiQLDelete",
        "PartiQLInsert", "PartiQLSelect", "PartiQLUpdate", "PutItem", "Query", "UpdateItem")}
    assert leading["actions"]["dynamodb:ConditionCheckItem"] == {"maps": ["Key"]}
    assert leading["actions"]["dynamodb:BatchWriteItem"] == {
        "maps": ["RequestItems.*.*.DeleteRequest.Key", "RequestItems.*.*.PutRequest.Item"]}
    assert leading["actions"]["dynamodb:Query"]["keyCondition"]["legacy"] == "KeyConditions"
    assert leading["actions"]["dynamodb:PartiQLInsert"]["statements"] == {"Insert": {"map": "item"}}
    assert all(not paths for keys in document["members"].values() for key, paths in keys.items()
               if key == leading["key"])


@pytest.mark.parametrize("changed", [
    "src/main/resources/aws/dynamodb-condition-keys.json",
    "tools/aws/regen_dynamodb_condition_keys.py",
    "tools/aws/test_regen_dynamodb_condition_keys.py",
    "tools/aws/regen_partitions.py",
    "tools/aws/regen_query_services.py",
    "tools/aws/sources/dynamodb-request-keys.json",
    "tools/aws/fetch_dynamodb_request_keys.py",
    "tools/aws/test_fetch_dynamodb_request_keys.py",
    "tools/aws/fetch_ses_sending_conditions.py",
    "tools/aws/requirements.txt",
    "",
])
def test_aggregate_gate_checks_condition_data_and_imports(tmp_path, changed):
    result = run_aggregate_gate(tmp_path, changed, fail=True)
    assert "checked:dynamodb-condition-keys-verify" in result.stdout
    assert result.returncode != 0
    assert "the DynamoDB condition key table" in result.stdout


@pytest.mark.parametrize("changed", [
    "docs/services/dynamodb.md",
    "src/main/resources/aws/iam-service-namespaces.json",
    "src/main/resources/aws/dynamodb-condition-keys.json.bak",
])
def test_aggregate_gate_does_not_check_unrelated_condition_data(tmp_path, changed):
    result = run_aggregate_gate(tmp_path, changed, fail=True)
    assert "checked:dynamodb-condition-keys-verify" not in result.stdout
    assert result.returncode == 0


def test_aggregate_gate_accepts_successful_condition_check(tmp_path):
    result = run_aggregate_gate(tmp_path, "src/main/resources/aws/dynamodb-condition-keys.json", fail=False)
    assert "checked:dynamodb-condition-keys-verify" in result.stdout
    assert result.returncode == 0


def run_aggregate_gate(tmp_path, changed, fail):
    recursive_make = tmp_path / "check-gate"
    recursive_make.write_text(
        '#!/bin/sh\nprintf "checked:%s\\n" "$2"\n'
        + ('[ "$2" != dynamodb-condition-keys-verify ]\n' if fail else 'exit 0\n'))
    recursive_make.chmod(0o700)
    return subprocess.run(
        ["make", "--no-print-directory", "iam-data-verify", "CHANGED=" + changed,
         "MAKE=" + str(recursive_make)],
        cwd=OUTPUT.parents[4], capture_output=True, text=True, check=False)
