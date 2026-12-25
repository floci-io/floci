#!/usr/bin/env python3
"""Tests for fetch_dynamodb_request_keys.py, on sources in the layout of AWS's emulator of DynamoDB."""
from __future__ import annotations

import json

import pytest

import fetch_dynamodb_request_keys as f

AUTHORIZATION = '''//! A call that carries such a parameter answers for this key with the value it asked for.

const SELECT_CONDITION_KEY: &str = "dynamodb:Select";
const SPECIFIC_ATTRIBUTES_SELECT: &str = "SPECIFIC_ATTRIBUTES";
const ALL_ATTRIBUTES_SELECT: &str = "ALL_ATTRIBUTES";
const ALL_PROJECTED_ATTRIBUTES_SELECT: &str = "ALL_PROJECTED_ATTRIBUTES";
const COUNT_SELECT: &str = "COUNT";
const RETURN_VALUES_CONDITION_KEY: &str = "dynamodb:ReturnValues";
/// "if ReturnValues is not specified, or if its value is NONE, then nothing is returned"
pub const RETURN_VALUES_NONE: &str = "NONE";
const RETURN_CONSUMED_CAPACITY_CONDITION_KEY: &str = "dynamodb:ReturnConsumedCapacity";

enum RequestedCapacityReport {
    Named(String),
    Unnamed,
    Unmodelled,
}

pub struct RequestKeys {
    select: Option<&'static str>,
    return_values: Option<String>,
    capacity_report: RequestedCapacityReport,
}

impl RequestKeys {
    #[must_use]
    pub fn projected(addressed: AddressedKeys, projection: Option<&[DocumentPath]>) -> Self {
        Self {
            addressed,
            attributes: named_attributes(projection.unwrap_or_default()),
            select: Some(match projection {
                Some(_) => SPECIFIC_ATTRIBUTES_SELECT,
                None => ALL_ATTRIBUTES_SELECT,
            }),
            return_values: None,
        }
    }

    #[must_use]
    pub fn selected(addressed: AddressedKeys, selection: &Selection) -> Self {
        let (select, paths): (&'static str, &[DocumentPath]) = match selection {
            Selection::Specific(paths) => (SPECIFIC_ATTRIBUTES_SELECT, paths),
            Selection::AllAttributes => (ALL_ATTRIBUTES_SELECT, &[]),
            Selection::AllProjected => (ALL_PROJECTED_ATTRIBUTES_SELECT, &[]),
            Selection::Count => (COUNT_SELECT, &[]),
        };
        Self {
            addressed,
            attributes: named_attributes(paths),
            select: Some(select),
            return_values: None,
        }
    }

    #[must_use]
    pub fn storing_maps<'a, I: IntoIterator<Item = &'a Item>>(addressed: AddressedKeys, maps: I) -> Self {
        Self {
            addressed,
            attributes: published_attributes(maps.into_iter().flat_map(|map| map.keys().map(String::as_str))),
            select: None,
            return_values: None,
        }
    }

    /// Not one: `pub fn other(mut self, asked_for: Option<&str>) -> Self` in a comment is not read.
    #[must_use]
    pub fn returning(mut self, asked_for: Option<&str>) -> Self {
        self.return_values = Some(asked_for.unwrap_or(RETURN_VALUES_NONE).to_string());
        self
    }

    #[must_use]
    pub fn reporting_capacity(mut self, asked_for: Option<&str>) -> Self {
        self.capacity_report = match asked_for {
            Some(report) => RequestedCapacityReport::Named(report.to_string()),
            None => RequestedCapacityReport::Unnamed,
        };
        self
    }

    #[must_use]
    pub fn within(mut self, enclosing: EnclosingOperation) -> Self {
        self.enclosing = Some(enclosing);
        self
    }
}

fn condition_context(caller: &Caller, keys: &RequestKeys) -> Vec<(String, String)> {
    let mut context: Vec<(String, String)> = Vec::new();
    if let Some(select) = keys.select {
        context.push((SELECT_CONDITION_KEY.to_string(), select.to_string()));
    }
    if let Some(asked_for) = keys.return_values.as_deref() {
        context.push((
            RETURN_VALUES_CONDITION_KEY.to_string(),
            asked_for.to_string(),
        ));
    }
    if let RequestedCapacityReport::Named(report) = &keys.capacity_report {
        context.push((
            RETURN_CONSUMED_CAPACITY_CONDITION_KEY.to_string(),
            report.clone(),
        ));
    }
    context
}
'''

PUT_ITEM = '''pub async fn put_item(input: PutItemInput) -> Result<PutItemOutput, Error> {
    // A comment naming `.returning(input.other)` is not a call.
    if let Some(denial) = crate::state::authorization::denial_keys(
        &caller,
        table,
        "dynamodb:PutItem",
        now,
        &crate::state::authorization::RequestKeys::storing(
            crate::state::authorization::AddressedKeys::of_maps(table, [&input.item]),
            &input.item,
        )
        // ...and the prior item state it asked to be given back, which is what the
        // `ReturnValues` member names.
        .returning(input.return_values.as_deref())
        .reporting_capacity(input.return_consumed_capacity.as_deref()),
    ) {
        return Err(crate::scaffolded::Scaffolded::access_denied(denial));
    }
    Ok(output)
}
'''

TRANSACT_WRITE_ITEMS = '''fn deny(requested: &Requested, requested_capacity: Option<&str>) -> Option<Denial> {
    crate::state::authorization::denial_keys(
        &caller,
        table,
        requested.action(),
        now,
        &crate::state::authorization::RequestKeys::changing(requested.keys())
            .within(crate::state::authorization::EnclosingOperation::TransactWriteItems)
            .returning(requested.return_values_on_condition_check_failure())
            .reporting_capacity(requested_capacity),
    )
}
'''

EXECUTE_TRANSACTION = '''fn refused(statement: &Statement) -> Option<RequestError> {
    if statement.returning().is_some() {
        return Some(RequestError::Validation(RETURNING_IN_TRANSACTION_MESSAGE.to_string()));
    }
    None
}
'''

INDEXED_READ = '''pub fn resolve_selection(
    select: Option<&str>,
    projection_member: Option<&'static str>,
    requested: Option<Vec<DocumentPath>>,
    on_index: bool,
) -> Result<Selection, RequestError> {
    let member = projection_member.unwrap_or(PROJECTION_MEMBER);
    match select {
        None => Ok(match requested {
            Some(paths) => Selection::Specific(paths),
            None if on_index => Selection::AllProjected,
            None => Selection::AllAttributes,
        }),
        // A comment naming Some("COUNT") => Ok(Selection::AllAttributes) is not read.
        Some("SPECIFIC_ATTRIBUTES") => requested.map(Selection::Specific).ok_or_else(|| refused()),
        Some(other) if requested.is_some() => Err(refused()),
        Some("ALL_ATTRIBUTES") => Ok(Selection::AllAttributes),
        Some("COUNT") => Ok(Selection::Count),
        Some("ALL_PROJECTED_ATTRIBUTES") if on_index => Ok(Selection::AllProjected),
        Some(other) => Err(refused()),
    }
}

pub fn requested_projection(
    member: &'static str,
    projection_expression: Option<&str>,
    attributes_to_get: Option<&[String]>,
    names: Option<&HashMap<String, String>>,
) -> Result<Option<Vec<DocumentPath>>, RequestError> {
    Ok(None)
}
'''

GET_ITEM = '''pub async fn get_item(input: GetItemInput) -> Result<GetItemOutput, Error> {
    let projected = crate::state::requested_projection(
        PROJECTION_EXPRESSION,
        input.projection_expression.as_deref(),
        input.attributes_to_get.as_deref(),
        input.expression_attribute_names.as_ref(),
    )?;
    if let Some(denial) = crate::state::authorization::denial_keys(
        &caller,
        table,
        "dynamodb:GetItem",
        now,
        &crate::state::authorization::RequestKeys::projected(
            crate::state::authorization::AddressedKeys::of_maps(table, [&input.key]),
            projected.as_deref(),
        ),
    ) {
        return Err(denied(denial));
    }
    Ok(output)
}
'''

QUERY = '''pub async fn query(input: QueryInput) -> Result<QueryOutput, Error> {
    let requested = crate::state::requested_projection(
        PROJECTION_EXPRESSION,
        input.projection_expression.as_deref(),
        input.attributes_to_get.as_deref(),
        input.expression_attribute_names.as_ref(),
    )?;
    let selection = crate::state::resolve_selection(
        input.select.as_deref(),
        crate::state::stated_projection_member(
            input.projection_expression.as_deref(),
            input.attributes_to_get.as_deref(),
        ),
        requested,
        input.index_name.is_some(),
    )?;
    if let Some(denial) = crate::state::authorization::denial_keys(
        &caller,
        table,
        "dynamodb:Query",
        now,
        &crate::state::authorization::RequestKeys::selected(addressed, &selection),
    ) {
        return Err(denied(denial));
    }
    Ok(output)
}
'''

LIST_TABLES = '''pub async fn list_tables(input: ListTablesInput) -> Result<ListTablesOutput, Error> {
    Ok(output)
}
'''

MODEL = {"operations": {
    "PutItem": {"input": {"shape": "PutItemInput"}},
    "TransactWriteItems": {"input": {"shape": "TransactWriteItemsInput"}},
    "ExecuteTransaction": {"input": {"shape": "ExecuteTransactionInput"}},
    "ListTables": {"input": {"shape": "ListTablesInput"}},
    "GetItem": {"input": {"shape": "GetItemInput"}},
    "Query": {"input": {"shape": "QueryInput"}},
}, "shapes": {
    "GetItemInput": {"members": {name: {"shape": "String"} for name in (
        "TableName", "Key", "AttributesToGet", "ProjectionExpression", "ExpressionAttributeNames")}},
    "QueryInput": {"members": {name: {"shape": "String"} for name in (
        "TableName", "IndexName", "Select", "AttributesToGet", "ProjectionExpression", "ExpressionAttributeNames")}},
    "String": {"type": "string"},
    "PutItemInput": {"members": {"TableName": {}, "Item": {}, "ReturnValues": {}, "ReturnConsumedCapacity": {},
                                 "ReturnValuesOnConditionCheckFailure": {}}},
    "TransactWriteItemsInput": {"members": {"TransactItems": {}, "ReturnConsumedCapacity": {}}},
    "ExecuteTransactionInput": {"members": {"TransactStatements": {}}},
    "ListTablesInput": {"members": {"Limit": {}}},
}}


def served(**handlers: str):
    files = {"put_item.rs": PUT_ITEM, "transact_write_items.rs": TRANSACT_WRITE_ITEMS,
             "execute_transaction.rs": EXECUTE_TRANSACTION, "list_tables.rs": LIST_TABLES, "get_item.rs": GET_ITEM,
             "query.rs": QUERY, "mod.rs": "pub mod x;"}
    files.update({name.replace("__", "."): code for name, code in handlers.items()})
    authorization = files.pop("authorization.rs", AUTHORIZATION)
    indexed_read = files.pop("indexed_read.rs", INDEXED_READ)
    pages = {f.LISTING: json.dumps([{"type": "file", "name": name} for name in files]
                                   + [{"type": "dir", "name": "nested"}]),
             f.AUTHORIZATION: authorization, f.INDEXED_READ: indexed_read}
    pages.update({f.RAW + "ops/" + name: code for name, code in files.items()})
    return pages.__getitem__


def built(fetch):
    return f.build(fetch, MODEL, "botocore test")


def test_each_method_taking_a_parameter_gives_its_key_and_its_default_where_it_sets_one():
    assert built(served())["methods"] == {
        "reporting_capacity": {"key": "dynamodb:ReturnConsumedCapacity"},
        "returning": {"key": "dynamodb:ReturnValues", "default": "NONE"}}


def test_a_call_in_the_keys_of_a_named_action_gives_the_action_and_the_member_as_botocore_names_it():
    handlers = {handler["operation"]: handler for handler in built(served())["handlers"]}
    assert handlers["PutItem"] == {"file": "put_item.rs", "operation": "PutItem", "calls": [
        {"method": "returning", "argument": "input.return_values.as_deref()", "action": "dynamodb:PutItem",
         "member": "ReturnValues"},
        {"method": "reporting_capacity", "argument": "input.return_consumed_capacity.as_deref()",
         "action": "dynamodb:PutItem", "member": "ReturnConsumedCapacity"}]}


def test_a_call_for_an_action_not_named_as_a_literal_keeps_what_it_passes_as_written_and_no_action():
    handlers = {handler["operation"]: handler for handler in built(served())["handlers"]}
    assert handlers["TransactWriteItems"]["calls"] == [
        {"method": "returning", "argument": "requested.return_values_on_condition_check_failure()"},
        {"method": "reporting_capacity", "argument": "requested_capacity"}]


def test_a_handler_calling_none_of_the_methods_is_left_out():
    operations = [handler["operation"] for handler in built(served())["handlers"]]
    assert operations == ["GetItem", "PutItem", "Query", "TransactWriteItems"]


def test_a_call_naming_the_method_of_another_type_is_not_read():
    assert "ExecuteTransaction" not in [handler["operation"] for handler in built(served())["handlers"]]


def test_a_method_setting_its_value_otherwise_is_refused():
    changed = AUTHORIZATION.replace("asked_for.unwrap_or(RETURN_VALUES_NONE).to_string()",
                                    "asked_for.map(str::to_string).unwrap_or_default()")
    with pytest.raises(ValueError, match="RequestKeys::returning sets"):
        built(served(authorization__rs=changed))


def test_a_value_the_condition_context_gives_no_key_is_refused():
    changed = AUTHORIZATION.replace("if let Some(asked_for) = keys.return_values.as_deref() {",
                                    "if let Some(asked_for) = keys.other_values.as_deref() {")
    with pytest.raises(ValueError, match="RequestKeys::returning sets"):
        built(served(authorization__rs=changed))


def test_a_layout_with_no_method_taking_a_parameter_is_refused():
    changed = AUTHORIZATION.replace("asked_for: Option<&str>", "asked_for: Option<String>")
    with pytest.raises(ValueError, match="no method of RequestKeys this reading reads sets"):
        built(served(authorization__rs=changed))


def test_a_layout_giving_no_such_key_and_no_method_taking_a_parameter_is_refused():
    start = AUTHORIZATION.index("    if let Some(asked_for) = keys.return_values")
    end = AUTHORIZATION.index("    context\n}")
    changed = (AUTHORIZATION[:start] + AUTHORIZATION[end:]).replace("asked_for: Option<&str>",
                                                                     "asked_for: Option<String>")
    with pytest.raises(ValueError, match="no method taking a parameter"):
        built(served(authorization__rs=changed))


@pytest.mark.parametrize("method", ["returning", "reporting_capacity"])
def test_one_method_no_longer_read_is_refused_rather_than_its_key_dropped(method):
    changed = AUTHORIZATION.replace(f"pub fn {method}(mut self, asked_for: Option<&str>)",
                                    f"pub fn {method}(mut self, asked_for: Option<String>)")
    field = "return_values" if method == "returning" else "capacity_report"
    with pytest.raises(ValueError, match=f"condition_context gives {field} as a key"):
        built(served(authorization__rs=changed))


def test_no_handler_passing_a_parameter_is_refused():
    with pytest.raises(ValueError, match="no handler"):
        built(served(put_item__rs=LIST_TABLES, transact_write_items__rs=LIST_TABLES, get_item__rs=LIST_TABLES,
                     query__rs=LIST_TABLES))


def test_a_rust_name_matching_no_member_is_refused():
    changed = PUT_ITEM.replace("input.return_values.as_deref()", "input.return_mode.as_deref()")
    with pytest.raises(ValueError, match="0 members named return_mode"):
        built(served(put_item__rs=changed))


def test_a_handler_named_for_no_operation_is_refused():
    with pytest.raises(ValueError, match="0 operations named put_items.rs"):
        built(served(put_items__rs=PUT_ITEM))


def test_the_selection_is_the_key_of_the_constructors_setting_a_constant_and_how_each_chooses_it():
    assert built(served())["selections"] == {
        "key": "dynamodb:Select",
        "constructors": {
            "projected": {"parameter": "projection", "position": 1, "given": "SPECIFIC_ATTRIBUTES",
                          "otherwise": "ALL_ATTRIBUTES"},
            "selected": {"parameter": "selection", "position": 1, "variants": {
                "Specific": "SPECIFIC_ATTRIBUTES", "AllAttributes": "ALL_ATTRIBUTES",
                "AllProjected": "ALL_PROJECTED_ATTRIBUTES", "Count": "COUNT"}}},
        "resolution": {"parameters": ["select", "projection_member", "requested", "on_index"], "stated": "select",
                       "statedValues": ["ALL_ATTRIBUTES", "ALL_PROJECTED_ATTRIBUTES", "COUNT", "SPECIFIC_ATTRIBUTES"],
                       "unstated": [{"when": "requested", "variant": "Specific"},
                                    {"when": "on_index", "variant": "AllProjected"},
                                    {"variant": "AllAttributes"}]}}


def test_a_read_gives_the_members_its_selection_is_built_from_by_the_parameter_each_is_passed_for():
    handlers = {handler["operation"]: handler for handler in built(served())["handlers"]}
    assert handlers["GetItem"]["selections"] == [{"constructor": "projected", "action": "dynamodb:GetItem",
                                                  "members": {"projection": ["AttributesToGet",
                                                                             "ProjectionExpression"]}}]
    assert handlers["Query"]["selections"] == [{"constructor": "selected", "action": "dynamodb:Query", "members": {
        "select": ["Select"], "requested": ["AttributesToGet", "ProjectionExpression"], "on_index": ["IndexName"]}}]
    assert "selections" not in handlers["PutItem"]


def test_a_constructor_choosing_its_selection_otherwise_is_refused():
    changed = AUTHORIZATION.replace("Some(_) => SPECIFIC_ATTRIBUTES_SELECT,",
                                    "Some(_) if true => SPECIFIC_ATTRIBUTES_SELECT,")
    with pytest.raises(ValueError, match="RequestKeys::projected sets select"):
        built(served(authorization__rs=changed))


def test_a_variant_mapped_to_no_declared_constant_is_refused():
    changed = AUTHORIZATION.replace("Selection::Count => (COUNT_SELECT, &[]),", "Selection::Count => (COUNTED, &[]),")
    with pytest.raises(ValueError, match="maps a variant to no constant"):
        built(served(authorization__rs=changed))


def test_a_stated_selection_resolving_to_a_variant_of_another_value_is_refused():
    changed = INDEXED_READ.replace('Some("COUNT") => Ok(Selection::Count)',
                                   'Some("COUNT") => Ok(Selection::AllAttributes)')
    with pytest.raises(ValueError, match="resolves a stated selection to a variant of another value"):
        built(served(indexed_read__rs=changed))


def test_a_stated_selection_resolved_in_a_way_this_reading_does_not_read_is_refused():
    changed = INDEXED_READ.replace('Some("COUNT") => Ok(Selection::Count)',
                                   'Some("COUNT") => Ok({ Selection::AllAttributes })')
    with pytest.raises(ValueError, match="resolves a stated selection otherwise than this reading reads"):
        built(served(indexed_read__rs=changed))


def test_a_stated_selection_no_longer_resolved_changes_the_values_read():
    changed = INDEXED_READ.replace('        Some("COUNT") => Ok(Selection::Count),\n', "")
    assert built(served(indexed_read__rs=changed))["selections"]["resolution"]["statedValues"] == [
        "ALL_ATTRIBUTES", "ALL_PROJECTED_ATTRIBUTES", "SPECIFIC_ATTRIBUTES"]


@pytest.mark.parametrize("file, passed, origin", [
    ("get_item.rs", "projected.as_deref()", "requested_projection"),
    ("query.rs", "&selection", "resolve_selection")])
def test_a_constructor_not_passed_what_the_handler_resolved_is_refused(file, passed, origin):
    source = {"get_item.rs": GET_ITEM, "query.rs": QUERY}[file]
    with pytest.raises(ValueError, match=f"is passed None for its \\w+, not what {origin} gives"):
        built(served(**{file.replace(".", "__"): source.replace(passed, "None")}))


def test_a_projection_carried_through_a_collection_and_a_loop_is_read():
    carried = GET_ITEM.replace("    if let Some(denial)", "    let mut projections = Vec::new();\n"
                                                         "    projections.push(projected);\n"
                                                         "    for (at, kept) in projections.iter().enumerate() {\n"
                                                         "    if let Some(denial)", 1)
    carried = carried.replace("projected.as_deref(),\n        ),", "kept.as_deref(),\n        ),").replace(
        "    Ok(output)", "    }\n    Ok(output)")
    handlers = {handler["operation"]: handler for handler in built(served(get_item__rs=carried))["handlers"]}
    assert handlers["GetItem"]["selections"][0]["members"] == {"projection": ["AttributesToGet",
                                                                              "ProjectionExpression"]}


def test_an_unstated_selection_resolved_otherwise_is_refused():
    changed = INDEXED_READ.replace("None if on_index => Selection::AllProjected,", "")
    with pytest.raises(ValueError, match="resolves a read stating no selection otherwise"):
        built(served(indexed_read__rs=changed))


def test_a_selection_passed_an_index_otherwise_than_whether_it_is_given_is_refused():
    changed = QUERY.replace("input.index_name.is_some()", "input.index_name.as_deref() == Some(\"x\")")
    with pytest.raises(ValueError, match="resolve_selection is passed"):
        built(served(query__rs=changed))


def test_a_handler_projecting_twice_is_refused():
    changed = GET_ITEM.replace("    if let Some(denial)",
                               "    let again = crate::state::requested_projection(a, b, c, d)?;\n"
                               "    if let Some(denial)", 1)
    with pytest.raises(ValueError, match="2 calls of requested_projection"):
        built(served(get_item__rs=changed))


def test_a_listing_that_is_no_list_of_files_is_refused():
    with pytest.raises(ValueError):
        f.handler_files(json.dumps({"message": "API rate limit exceeded"}))


def test_the_arguments_of_a_call_leave_out_comments_and_whitespace():
    source = 'f(a, // one\n  b.c( d ), "x, y")'
    code = f.masked(source)
    assert [text for _, text in f.arguments(source, code, 1)] == ["a", "b.c(d)", '"x,y"']


def test_main_writes_the_file_and_verify_tells_a_changed_source(tmp_path, monkeypatch, capsys):
    written = tmp_path / "dynamodb-request-keys.json"
    monkeypatch.setattr(f, "OUTPUT", written)
    monkeypatch.setattr(f, "resolve_botocore_data", lambda explicit: (tmp_path, "botocore test"))
    monkeypatch.setattr(f, "load_model", lambda data, model: MODEL)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    pages = served()
    assert f.main([], fetch=pages) == 0
    assert json.loads(written.read_text())["methods"]["returning"]["default"] == "NONE"
    assert f.main(["--verify"], fetch=pages) == 0
    without_capacity = PUT_ITEM.replace("        .reporting_capacity(input.return_consumed_capacity.as_deref()),\n",
                                        "        ,\n")
    assert f.main(["--verify"], fetch=served(put_item__rs=without_capacity)) == 1
    assert "no longer matches" in capsys.readouterr().err


def test_stale_reads_the_handlers_the_listing_names(monkeypatch):
    monkeypatch.setattr(f, "resolve_botocore_data", lambda explicit: (None, "botocore test"))
    monkeypatch.setattr(f, "load_model", lambda data, model: MODEL)
    pages = served()
    vendored = built(pages)
    read = f.read_all(pages)
    assert not f.stale(vendored, read)
    assert f.stale(vendored, {**read, f.RAW + "ops/put_item.rs": PUT_ITEM.replace("returning", "keeping")})


def test_the_vendored_file_gives_the_single_item_writes_return_values_and_every_item_operation_capacity():
    vendored = json.loads(f.OUTPUT.read_text())
    direct = {(call["action"], call["method"]): call["member"] for handler in vendored["handlers"]
              for call in handler["calls"] if call.get("action") == f"dynamodb:{handler['operation']}"}
    assert {action for action, method in direct if method == "returning"} == {
        "dynamodb:PutItem", "dynamodb:UpdateItem", "dynamodb:DeleteItem"}
    assert {"dynamodb:GetItem", "dynamodb:BatchGetItem", "dynamodb:BatchWriteItem", "dynamodb:Query",
            "dynamodb:Scan"} <= {action for action, method in direct if method == "reporting_capacity"}
    assert vendored["methods"]["returning"] == {"key": "dynamodb:ReturnValues", "default": "NONE"}


def test_the_vendored_file_gives_the_selection_of_the_key_addressed_reads_and_of_query_and_scan():
    vendored = json.loads(f.OUTPUT.read_text())
    selected = {each["action"]: each["constructor"] for handler in vendored["handlers"]
                for each in handler.get("selections", []) if each["action"] == f"dynamodb:{handler['operation']}"}
    assert selected == {"dynamodb:GetItem": "projected", "dynamodb:BatchGetItem": "projected",
                        "dynamodb:Query": "selected", "dynamodb:Scan": "selected"}
    assert vendored["selections"]["key"] == "dynamodb:Select"
