"""Semantic mapping and recursive request-member coverage for DynamoDB IAM conditions."""
import json
import subprocess

import pytest

from regen_dynamodb_condition_keys import (OUTPUT, action_keys, attribute_rules, example_keys,
                                           full_table_scan_rules, leading_key_rules, member_paths, named_paths,
                                           names_shape, part_of, part_rules, partition_key_type, request_values,
                                           resource_types, select_rules)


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
            "addressing": {"statements": {"Delete": {"action": "dynamodb:PartiQLDelete"},
                                          "Select": {"action": "dynamodb:PartiQLSelect"}}},
            "enclosing": {"key": "dynamodb:EnclosingOperation",
                          "names": {"TransactGetItems": "TransactGetItems",
                                    "TransactWriteItems": "TransactWriteItems"}},
            "handlers": [
                {"operation": "PutItem", "authorizations": [{"constructor": "of_maps", "action": "dynamodb:PutItem",
                                                             "maps": ["Item"], "calls": {
                    "returning": {"member": "ReturnValues"},
                    "reporting_capacity": {"member": "ReturnConsumedCapacity"}}}]},
                {"operation": "TransactGetItems", "authorizations": [{
                    "constructor": "of_maps", "action": "dynamodb:GetItem", "within": "TransactGetItems",
                    "maps": ["TransactItems.*.Get.Key"],
                    "calls": {"reporting_capacity": {"member": "ReturnConsumedCapacity"}}}]},
                {"operation": "TransactWriteItems", "authorizations": [{
                    "constructor": "of_maps", "within": "TransactWriteItems",
                    "variants": [{"variant": "Put", "action": "dynamodb:PutItem", "shape": "Put", "maps": ["Item"]}],
                    "calls": {"returning": {"partMember": "ReturnValuesOnConditionCheckFailure"}}}]},
                {"operation": "SearchVectors", "authorizations": [{
                    "constructor": "whole_table", "action": "dynamodb:SearchVectors",
                    "calls": {"reporting_capacity": {"member": "ReturnConsumedCapacity"}}}]},
                {"operation": "ExecuteStatement", "authorizations": [{
                    "constructor": "of_statement", "statement": "Statement", "parameters": "Parameters",
                    "calls": {"returning": {"member": "ReturnValuesOnConditionCheckFailure"}}}]}]}
EMULATED_MODEL = {"operations": {name: {"input": {"shape": f"{name}Input"}} for name in
                                 ("PutItem", "TransactGetItems", "TransactWriteItems", "SearchVectors",
                                  "ExecuteStatement")},
                  "shapes": {"PutItemInput": {"members": {"ReturnValues": {}, "ReturnConsumedCapacity": {}}},
                             "TransactGetItemsInput": {"members": {"TransactItems": {"shape": "GetItems"},
                                                                   "ReturnConsumedCapacity": {"shape": "S"}}},
                             "GetItems": {"type": "list", "member": {"shape": "GetItem"}},
                             "GetItem": {"type": "structure", "members": {"Get": {"shape": "Get"}}},
                             "Get": {"type": "structure", "members": {"TableName": {"shape": "S"},
                                                                      "Key": {"shape": "S"},
                                                                      "ProjectionExpression": {"shape": "S"}}},
                             "TransactWriteItemsInput": {"members": {"TransactItems": {"shape": "WriteItems"}}},
                             "WriteItems": {"type": "list", "member": {"shape": "WriteItem"}},
                             "WriteItem": {"type": "structure", "members": {"Put": {"shape": "Put"}}},
                             "Put": {"type": "structure", "members": {
                                 "TableName": {"shape": "S"}, "Item": {"shape": "S"},
                                 "ReturnValuesOnConditionCheckFailure": {"shape": "S"}}},
                             "SearchVectorsInput": {"members": {"ReturnConsumedCapacity": {}}},
                             "ExecuteStatementInput": {"members": {"Statement": {}, "Parameters": {},
                                                                   "ReturnValuesOnConditionCheckFailure": {}}},
                             "S": {"type": "string"}}}


def test_a_key_the_emulator_gives_from_a_member_for_the_requests_own_action_is_read_with_its_default():
    keys = {"dynamodb:PutItem": ["dynamodb:ReturnConsumedCapacity", "dynamodb:ReturnValues"],
            "dynamodb:GetItem": ["dynamodb:ReturnConsumedCapacity"], "dynamodb:SearchVectors": [],
            "dynamodb:PartiQLDelete": ["dynamodb:ReturnValues"], "dynamodb:PartiQLSelect": []}
    assert request_values(EMULATED_MODEL, keys, {}, EMULATOR) == {
        "PartiQLDelete": {"dynamodb:ReturnValues": {"member": "ReturnValuesOnConditionCheckFailure",
                                                    "default": "NONE"}},
        "PutItem": {"dynamodb:ReturnConsumedCapacity": {"member": "ReturnConsumedCapacity"},
                    "dynamodb:ReturnValues": {"member": "ReturnValues", "default": "NONE"}}}


def test_a_key_neither_the_service_reference_nor_an_example_gives_the_action_is_left_out():
    keys = {"dynamodb:PutItem": ["dynamodb:ReturnValues"]}
    assert request_values(EMULATED_MODEL, keys, {}, EMULATOR) == {"PutItem": {
        "dynamodb:ReturnValues": {"member": "ReturnValues", "default": "NONE"}}}
    assert request_values(EMULATED_MODEL, keys, {"dynamodb:SearchVectors": ["dynamodb:ReturnConsumedCapacity"]},
                          EMULATOR)["SearchVectors"] == {
        "dynamodb:ReturnConsumedCapacity": {"member": "ReturnConsumedCapacity"}}


def test_a_member_the_request_does_not_have_or_a_key_given_two_ways_is_refused():
    keys = {"dynamodb:PutItem": ["dynamodb:ReturnValues"]}
    renamed = json.loads(json.dumps(EMULATOR))
    renamed["handlers"][0]["authorizations"][0]["calls"]["returning"]["member"] = "ReturnMode"
    with pytest.raises(ValueError, match="PutItem's request has no member the emulator passes dynamodb:ReturnValues"):
        request_values(EMULATED_MODEL, keys, {}, renamed)
    doubled = json.loads(json.dumps(EMULATOR))
    doubled["handlers"][0]["authorizations"].append(json.loads(json.dumps(
        doubled["handlers"][0]["authorizations"][0])))
    doubled["handlers"][0]["authorizations"][1]["calls"]["returning"]["member"] = "ReturnConsumedCapacity"
    with pytest.raises(ValueError, match="gives dynamodb:PutItem dynamodb:ReturnValues from two members"):
        request_values(EMULATED_MODEL, keys, {}, doubled)


PART_KEYS = {"dynamodb:PutItem": ["dynamodb:EnclosingOperation", "dynamodb:ReturnValues"],
             "dynamodb:GetItem": ["dynamodb:EnclosingOperation", "dynamodb:ReturnConsumedCapacity", "dynamodb:Select"]}
PART_SELECTIONS = {"key": "dynamodb:Select", "constructors": {
    "projected": {"parameter": "projection", "given": "SPECIFIC_ATTRIBUTES", "otherwise": "ALL_ATTRIBUTES"}}}


def test_a_part_carries_its_operation_its_members_keys_the_requests_and_its_selection():
    source = json.loads(json.dumps(EMULATOR))
    source["selections"] = PART_SELECTIONS
    source["handlers"][1]["selections"] = [{"constructor": "projected", "action": "dynamodb:GetItem",
                                            "members": {"projection": ["ProjectionExpression"]}}]
    assert part_rules(EMULATED_MODEL, PART_KEYS, {}, source) == {
        "TransactGetItems": {"dynamodb:GetItem": {"members": ["Key", "ProjectionExpression", "TableName"], "keys": {
            "dynamodb:EnclosingOperation": {"value": "TransactGetItems"},
            "dynamodb:ReturnConsumedCapacity": {"requestMember": "ReturnConsumedCapacity"},
            "dynamodb:Select": {"rules": [{"members": ["ProjectionExpression"], "value": "SPECIFIC_ATTRIBUTES"},
                                          {"value": "ALL_ATTRIBUTES"}]}}}},
        "TransactWriteItems": {"dynamodb:PutItem": {
            "members": ["Item", "ReturnValuesOnConditionCheckFailure", "TableName"], "keys": {
                "dynamodb:EnclosingOperation": {"value": "TransactWriteItems"},
                "dynamodb:ReturnValues": {"member": "ReturnValuesOnConditionCheckFailure", "default": "NONE"}}}}}


def test_a_part_key_an_example_gives_is_kept_and_one_none_gives_is_left_out():
    keys = {"dynamodb:PutItem": [], "dynamodb:GetItem": []}
    parts = part_rules(EMULATED_MODEL, keys, {"dynamodb:PutItem": ["dynamodb:EnclosingOperation"]}, EMULATOR)
    assert parts["TransactWriteItems"]["dynamodb:PutItem"]["keys"] == {
        "dynamodb:EnclosingOperation": {"value": "TransactWriteItems"}}
    assert parts["TransactGetItems"]["dynamodb:GetItem"]["keys"] == {}


def test_a_part_key_given_two_ways_is_refused():
    doubled = json.loads(json.dumps(EMULATOR))
    second = json.loads(json.dumps(doubled["handlers"][2]["authorizations"][0]))
    second["calls"]["returning"] = {"member": "ReturnValuesOnConditionCheckFailure"}
    doubled["handlers"][2]["authorizations"].append(second)
    with pytest.raises(ValueError, match="gives dynamodb:PutItem inside TransactWriteItems dynamodb:ReturnValues two"):
        part_rules(EMULATED_MODEL, PART_KEYS, {}, doubled)


def example_page(*statements):
    return {"examplePolicies": [{"page": "https://example.com/tx.html", "examples": [
        {"heading": "Example", "statements": list(statements)}]}]}


def test_each_key_an_example_conditions_an_action_on_beyond_the_service_reference_is_given_it():
    allowed = {"effect": "Allow", "actions": ["dynamodb:ConditionCheckItem", "dynamodb:PutItem"], "resources": ["*"],
               "condition": {"ForAnyValue:StringEquals": {"dynamodb:EnclosingOperation": ["TransactWriteItems"]}}}
    denied = {"effect": "Deny", "actions": ["dynamodb:Scan"], "resources": ["*"],
              "condition": {"Bool": {"dynamodb:FullTableScan": ["true"]}}}
    unconditioned = {"effect": "Allow", "actions": ["dynamodb:Query"], "resources": ["*"], "condition": {}}
    keys = {"dynamodb:PutItem": ["dynamodb:EnclosingOperation"], "dynamodb:ConditionCheckItem": []}
    assert example_keys(keys, example_page(allowed, denied, unconditioned)) == {
        "dynamodb:ConditionCheckItem": ["dynamodb:EnclosingOperation"], "dynamodb:Scan": ["dynamodb:FullTableScan"]}


def test_a_select_reads_its_whole_source_by_the_rule_of_each_kind_of_statement_performing_it():
    source = {"addressing": {"statements": {"Insert": {"action": "dynamodb:PartiQLInsert"},
                                            "Select": {"action": "dynamodb:PartiQLSelect"},
                                            "Exists": {"action": "dynamodb:PartiQLSelect"}}},
              "fullTableScan": {"key": "dynamodb:FullTableScan", "texts": {"true": "true", "false": "false"},
                                "statements": {"Insert": {"scans": False},
                                               "Select": {"scans": "unpinned", "filter": "filter", "index": "index"},
                                               "Exists": {"scans": "unpinned", "filter": "filter", "index": "index"}}}}
    keys = {"dynamodb:PartiQLSelect": ["dynamodb:FullTableScan"], "dynamodb:PartiQLInsert": []}
    assert full_table_scan_rules(keys, {}, source) == {
        "key": "dynamodb:FullTableScan", "texts": {"true": "true", "false": "false"}, "actions": {
            "dynamodb:PartiQLSelect": {"Exists": {"scans": "unpinned", "filter": "filter", "index": "index"},
                                       "Select": {"scans": "unpinned", "filter": "filter", "index": "index"}}}}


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
        "PutItem", "UpdateItem", "DeleteItem", "PartiQLDelete", "PartiQLUpdate"}
    assert all(values[operation]["dynamodb:ReturnValues"] == {"member": "ReturnValues", "default": "NONE"}
               for operation in ("PutItem", "UpdateItem", "DeleteItem"))
    assert all(values[action]["dynamodb:ReturnValues"] == {"member": "ReturnValuesOnConditionCheckFailure",
                                                           "default": "NONE"}
               for action in ("PartiQLDelete", "PartiQLUpdate"))
    assert {operation for operation, keys in values.items() if "dynamodb:ReturnConsumedCapacity" in keys} == {
        "BatchGetItem", "BatchWriteItem", "DeleteItem", "GetItem", "PutItem", "Query", "Scan", "UpdateItem"}
    assert all(keys["dynamodb:ReturnConsumedCapacity"] == {"member": "ReturnConsumedCapacity"}
               for keys in values.values() if "dynamodb:ReturnConsumedCapacity" in keys)


def test_the_vendored_table_gives_each_part_its_operation_and_the_transactions_capacity():
    document = json.loads(OUTPUT.read_text())
    parts = document["parts"]
    assert set(parts) == {"BatchExecuteStatement", "ExecuteTransaction", "TransactGetItems", "TransactWriteItems"}
    assert all(entry["keys"]["dynamodb:EnclosingOperation"] == {"value": operation}
               for operation, actions in parts.items() for entry in actions.values())
    assert parts["TransactWriteItems"]["dynamodb:ConditionCheckItem"]["keys"] == {
        "dynamodb:EnclosingOperation": {"value": "TransactWriteItems"},
        "dynamodb:ReturnConsumedCapacity": {"requestMember": "ReturnConsumedCapacity"},
        "dynamodb:ReturnValues": {"member": "ReturnValuesOnConditionCheckFailure", "default": "NONE"}}
    assert document["exampleKeys"]["dynamodb:ConditionCheckItem"] == ["dynamodb:EnclosingOperation"]
    assert set(document["fullTableScan"]["actions"]) == {"dynamodb:PartiQLSelect"}
    assert "members" not in document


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
        {"operation": "GetItem", "authorizations": [{"constructor": "of_maps", "action": "dynamodb:GetItem",
                                                 "maps": ["Key"]}]},
        {"operation": "BatchGetItem", "authorizations": [{"constructor": "of_maps", "action": "dynamodb:BatchGetItem",
                                                      "maps": ["RequestItems.*.Keys.*"]}]},
        {"operation": "TransactGetItems", "authorizations": [{"constructor": "of_maps", "action": "dynamodb:GetItem",
                                                              "within": "TransactGetItems",
                                                              "maps": ["TransactItems.*.Get.Key"]}]},
        {"operation": "Query", "authorizations": [{"constructor": "of_values", "action": "dynamodb:Query",
                                               "keyCondition": {"expression": "KeyConditionExpression"}}]},
        {"operation": "Scan", "authorizations": [{"constructor": "whole_table", "action": "dynamodb:Scan"}]},
        {"operation": "ExecuteStatement", "authorizations": [{"constructor": "of_statement", "statement": "Statement",
                                                          "parameters": "Parameters"}]}]}
LEADING = {action: ["dynamodb:LeadingKeys"] for action in (
    "dynamodb:GetItem", "dynamodb:BatchGetItem", "dynamodb:Query", "dynamodb:PartiQLSelect", "dynamodb:PartiQLInsert")}


@pytest.mark.parametrize("shape, path, part, read", [
    ("GetItemInput", "Key", "GetItemInput", "Key"),
    ("TransactGetItemsInput", "TransactItems.*.Get.Key", "Get", "Key"),
    ("BatchGetItemInput", "RequestItems.*.Keys.*", "BatchGetItemInput", "RequestItems.*.Keys.*")])
def test_a_path_is_read_from_the_part_it_reaches(shape, path, part, read):
    assert part_of(ADDRESSING_MODEL, shape, path, part) == read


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
    doubled["handlers"][2]["authorizations"][0]["maps"] = ["TransactItems.*.Get"]
    with pytest.raises(ValueError, match="addresses dynamodb:GetItem's partitions two ways"):
        leading_key_rules(ADDRESSING_MODEL, LEADING, doubled)


def test_statements_read_from_two_members_are_refused():
    doubled = json.loads(json.dumps(ADDRESSING))
    doubled["handlers"].append({"operation": "ExecuteStatement", "authorizations": [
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
    assert leading["actions"]["dynamodb:Query"]["keyCondition"] == {
        "expression": "KeyConditionExpression", "arguments": ["ExpressionAttributeNames", "ExpressionAttributeValues"],
        "legacy": "KeyConditions", "index": "IndexName",
        "comparison": {"operator": "ComparisonOperator", "equal": "EQ", "operands": "AttributeValueList"}}
    assert document["partitionKeyType"] == "HASH"
    assert leading["actions"]["dynamodb:PartiQLInsert"]["statements"] == {"Insert": {"map": "item"}}


def test_the_partition_key_type_is_the_emulators_where_botocore_allows_it():
    model = {"shapes": {"KeyType": {"type": "string", "enum": ["HASH", "RANGE"]}}}
    assert partition_key_type(model, {"fullTableScan": {"partition": "HASH"}}) == "HASH"
    with pytest.raises(ValueError, match="key type PARTITION, which botocore's KeyType does not allow"):
        partition_key_type(model, {"fullTableScan": {"partition": "PARTITION"}})


ATTRIBUTE_MODEL = {"operations": {name: {"input": {"shape": f"{name}Input"}} for name in
                                  ("GetItem", "BatchGetItem", "TransactWriteItems", "ExecuteStatement")},
                   "shapes": {
                       "GetItemInput": {"type": "structure", "members": {
                           "TableName": {"shape": "S"}, "Key": {"shape": "Key"},
                           "AttributesToGet": {"shape": "AttributeNameList"},
                           "ProjectionExpression": {"shape": "S"}, "ExpressionAttributeNames": {"shape": "Names"},
                           "ExpressionAttributeValues": {"shape": "Values"}}},
                       "BatchGetItemInput": {"type": "structure", "members": {"RequestItems": {"shape": "Tables"}}},
                       "Tables": {"type": "map", "key": {"shape": "S"}, "value": {"shape": "KeysAndAttributes"}},
                       "KeysAndAttributes": {"type": "structure", "members": {
                           "Keys": {"shape": "KeyList"}, "ProjectionExpression": {"shape": "S"},
                           "ExpressionAttributeNames": {"shape": "Names"}}},
                       "KeyList": {"type": "list", "member": {"shape": "Key"}},
                       "TransactWriteItemsInput": {"type": "structure", "members": {
                           "TransactItems": {"shape": "WriteItems"}}},
                       "WriteItems": {"type": "list", "member": {"shape": "WriteItem"}},
                       "WriteItem": {"type": "structure", "members": {"ConditionCheck": {"shape": "Check"}}},
                       "Check": {"type": "structure", "members": {
                           "TableName": {"shape": "S"}, "Key": {"shape": "Key"},
                           "ConditionExpression": {"shape": "S"}, "ExpressionAttributeNames": {"shape": "Names"}}},
                       "ExecuteStatementInput": {"type": "structure", "members": {
                           "Statement": {"shape": "S"}, "Parameters": {"shape": "ValueList"}}},
                       "ValueList": {"type": "list", "member": {"shape": "AttributeValue"}},
                       "Key": {"type": "map", "key": {"shape": "AttributeName"}, "value": {"shape": "AttributeValue"}},
                       "AttributeNameList": {"type": "list", "member": {"shape": "AttributeName"}},
                       "Names": {"type": "map", "key": {"shape": "S"}, "value": {"shape": "AttributeName"}},
                       "Values": {"type": "map", "key": {"shape": "S"}, "value": {"shape": "AttributeValue"}},
                       "AttributeValue": {"type": "structure", "members": {
                           "S": {"shape": "S"}, "M": {"shape": "MapValue"}}},
                       "MapValue": {"type": "map", "key": {"shape": "AttributeName"},
                                    "value": {"shape": "AttributeValue"}},
                       "AttributeName": {"type": "string"}, "S": {"type": "string"}}}
ATTRIBUTE_SOURCE = {
    "attributes": {"key": "dynamodb:Attributes", "names": "ExpressionAttributeNames",
                   "grammars": {"ProjectionExpression": "projection", "ConditionExpression": "condition"}},
    "addressing": {"statements": {"Select": {"action": "dynamodb:PartiQLSelect"}}},
    "enclosing": {"key": "dynamodb:EnclosingOperation", "names": {"TransactWriteItems": "TransactWriteItems"}},
    "handlers": [
        {"operation": "GetItem", "expressions": ["ProjectionExpression"], "authorizations": [
            {"constructor": "of_maps", "action": "dynamodb:GetItem", "maps": ["Key"]}]},
        {"operation": "BatchGetItem", "expressions": ["ProjectionExpression"], "authorizations": [
            {"constructor": "of_maps", "action": "dynamodb:BatchGetItem", "maps": ["RequestItems.*.Keys.*"]}]},
        {"operation": "TransactWriteItems", "expressions": ["ConditionExpression"], "authorizations": [
            {"constructor": "of_maps", "within": "TransactWriteItems", "variants": [
                {"variant": "Check", "action": "dynamodb:ConditionCheckItem", "shape": "Check", "maps": ["Key"]}]}]},
        {"operation": "ExecuteStatement", "authorizations": [
            {"constructor": "of_statement", "statement": "Statement", "parameters": "Parameters"}]}]}
ATTRIBUTE_KEYS = {action: ["dynamodb:Attributes"] for action in (
    "dynamodb:GetItem", "dynamodb:BatchGetItem", "dynamodb:ConditionCheckItem", "dynamodb:PartiQLSelect")}


def test_the_members_typed_as_attribute_names_are_read_by_form_not_inside_an_attribute_value():
    itself = {"AttributeValue", "MapValue"}
    assert named_paths(ATTRIBUTE_MODEL, "GetItemInput", "AttributeName", itself) == [
        {"path": "AttributesToGet", "form": "members"}, {"path": "ExpressionAttributeNames", "form": "values"},
        {"path": "Key", "form": "keys"}]
    assert named_paths(ATTRIBUTE_MODEL, "BatchGetItemInput", "AttributeName", itself) == [
        {"path": "RequestItems.*.ExpressionAttributeNames", "form": "values"},
        {"path": "RequestItems.*.Keys.*", "form": "keys"}]
    assert names_shape(ATTRIBUTE_MODEL, "ExpressionAttributeNames") == "AttributeName"


def test_a_member_that_is_one_attribute_name_is_read_as_a_name():
    model = json.loads(json.dumps(ATTRIBUTE_MODEL))
    model["shapes"]["Check"]["members"]["SortAttribute"] = {"shape": "AttributeName"}
    assert {"path": "SortAttribute", "form": "name"} in named_paths(model, "Check", "AttributeName",
                                                                    {"AttributeValue", "MapValue"})


def test_a_names_member_of_two_shapes_is_refused():
    model = json.loads(json.dumps(ATTRIBUTE_MODEL))
    model["shapes"]["Check"]["members"]["ExpressionAttributeNames"] = {"shape": "Values"}
    with pytest.raises(ValueError, match="hold ExpressionAttributeNames as 2 maps of names, not one"):
        names_shape(model, "ExpressionAttributeNames")


def test_each_action_and_part_names_its_attributes_by_its_names_and_its_expressions_grammars():
    assert attribute_rules(ATTRIBUTE_MODEL, ATTRIBUTE_KEYS, {}, ATTRIBUTE_SOURCE) == {
        "key": "dynamodb:Attributes", "tokens": "ExpressionAttributeNames",
        "actions": {
            "dynamodb:BatchGetItem": {"names": [
                {"path": "RequestItems.*.ExpressionAttributeNames", "form": "values"},
                {"path": "RequestItems.*.Keys.*", "form": "keys"}],
                "expressions": {"projection": ["RequestItems.*.ProjectionExpression"]}},
            "dynamodb:GetItem": {"names": [
                {"path": "AttributesToGet", "form": "members"}, {"path": "ExpressionAttributeNames", "form": "values"},
                {"path": "Key", "form": "keys"}], "expressions": {"projection": ["ProjectionExpression"]}},
            "dynamodb:PartiQLSelect": {"statement": "Statement", "parameters": "Parameters"}},
        "parts": {"TransactWriteItems": {"dynamodb:ConditionCheckItem": {"names": [
            {"path": "ExpressionAttributeNames", "form": "values"}, {"path": "Key", "form": "keys"}],
            "expressions": {"condition": ["ConditionExpression"]}}}}}


def test_an_action_not_given_the_key_names_no_attributes():
    keys = {**ATTRIBUTE_KEYS, "dynamodb:GetItem": []}
    assert "dynamodb:GetItem" not in attribute_rules(ATTRIBUTE_MODEL, keys, {}, ATTRIBUTE_SOURCE)["actions"]


def test_an_expression_with_no_names_beside_it_or_an_action_authorized_nowhere_is_refused():
    model = json.loads(json.dumps(ATTRIBUTE_MODEL))
    del model["shapes"]["Check"]["members"]["ExpressionAttributeNames"]
    with pytest.raises(ValueError, match="TransactWriteItems's ConditionExpression has no ExpressionAttributeNames"):
        attribute_rules(model, ATTRIBUTE_KEYS, {}, ATTRIBUTE_SOURCE)
    keys = {**ATTRIBUTE_KEYS, "dynamodb:Scan": ["dynamodb:Attributes"]}
    with pytest.raises(ValueError, match="authorizes dynamodb:Scan nowhere"):
        attribute_rules(ATTRIBUTE_MODEL, keys, {}, ATTRIBUTE_SOURCE)


def test_an_action_whose_attributes_are_named_two_ways_is_refused():
    source = json.loads(json.dumps(ATTRIBUTE_SOURCE))
    source["handlers"].append({"operation": "BatchGetItem", "authorizations": [
        {"constructor": "of_maps", "action": "dynamodb:GetItem", "maps": ["RequestItems.*.Keys.*"]}]})
    with pytest.raises(ValueError, match="names dynamodb:GetItem's attributes two ways"):
        attribute_rules(ATTRIBUTE_MODEL, ATTRIBUTE_KEYS, {}, source)


def test_the_vendored_table_names_the_attributes_a_continued_read_and_every_statement_carry():
    attributes = json.loads(OUTPUT.read_text())["attributes"]
    for read in ("dynamodb:Query", "dynamodb:Scan"):
        assert {"path": "ExclusiveStartKey", "form": "keys"} in attributes["actions"][read]["names"]
    assert attributes["actions"]["dynamodb:Query"]["expressions"] == {
        "condition": ["FilterExpression"], "keyCondition": ["KeyConditionExpression"],
        "projection": ["ProjectionExpression"]}
    for kind in ("Delete", "Insert", "Select", "Update"):
        assert attributes["actions"][f"dynamodb:PartiQL{kind}"] == {"statement": "Statement",
                                                                     "parameters": "Parameters"}
    assert attributes["parts"]["TransactWriteItems"]["dynamodb:UpdateItem"]["expressions"] == {
        "condition": ["ConditionExpression"], "update": ["UpdateExpression"]}
    assert not any(path["path"].startswith("ExpressionAttributeValues")
                   for rule in attributes["actions"].values() for path in rule.get("names", []))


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
