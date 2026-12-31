#!/usr/bin/env python3
"""Tests for fetch_dynamodb_request_keys.py, on sources in the layout of AWS's emulator of DynamoDB."""
from __future__ import annotations

import json
import re

import pytest

import fetch_dynamodb_request_keys as f

AUTHORIZATION = '''//! A call that carries such a parameter answers for this key with the value it asked for.

const ATTRIBUTES_CONDITION_KEY: &str = "dynamodb:Attributes";
const SELECT_CONDITION_KEY: &str = "dynamodb:Select";
const SPECIFIC_ATTRIBUTES_SELECT: &str = "SPECIFIC_ATTRIBUTES";
const ALL_ATTRIBUTES_SELECT: &str = "ALL_ATTRIBUTES";
const ALL_PROJECTED_ATTRIBUTES_SELECT: &str = "ALL_PROJECTED_ATTRIBUTES";
const COUNT_SELECT: &str = "COUNT";
const RETURN_VALUES_CONDITION_KEY: &str = "dynamodb:ReturnValues";
/// "if ReturnValues is not specified, or if its value is NONE, then nothing is returned"
pub const RETURN_VALUES_NONE: &str = "NONE";
const RETURN_CONSUMED_CAPACITY_CONDITION_KEY: &str = "dynamodb:ReturnConsumedCapacity";
const LEADING_KEYS_CONDITION_KEY: &str = "dynamodb:LeadingKeys";
const ENCLOSING_OPERATION_CONDITION_KEY: &str = "dynamodb:EnclosingOperation";
const FULL_TABLE_SCAN_CONDITION_KEY: &str = "dynamodb:FullTableScan";
const FULL_TABLE_SCAN_TRUE: &str = "true";
const FULL_TABLE_SCAN_FALSE: &str = "false";

#[derive(Clone, Copy)]
pub enum EnclosingOperation {
    ExecuteTransaction,
    TransactWriteItems,
}

impl EnclosingOperation {
    fn name(self) -> &'static str {
        match self {
            Self::ExecuteTransaction => "ExecuteTransaction",
            Self::TransactWriteItems => "TransactWriteItems",
        }
    }
}

pub struct AddressedKeys {
    values: Option<Vec<String>>,
}

impl AddressedKeys {
    #[must_use]
    pub fn whole_table() -> Self {
        Self {
            values: Some(Vec::new()),
        }
    }

    #[must_use]
    pub fn unknown() -> Self {
        Self { values: None }
    }

    #[must_use]
    pub fn of_maps<'a, I: IntoIterator<Item = &'a Item>>(table: &Table, maps: I) -> Self {
        let partition = table.partition_key_name();
        Self::of_values(maps.into_iter().map(|map| map.get(partition)))
    }

    #[must_use]
    pub fn of_values<'a, I: IntoIterator<Item = Option<&'a AttributeValue>>>(values: I) -> Self {
        let mut addressed = Vec::new();
        for value in values {
            match value.and_then(condition_key_text) {
                Some(text) => addressed.push(text),
                None => return Self::unknown(),
            }
        }
        Self {
            values: Some(addressed),
        }
    }

    #[must_use]
    pub fn of_statement(table: &Table, statement: &PartiqlStatement) -> Self {
        let pinned = |predicate: &Predicate| {
            Self::of_values([pinned_equalities(predicate).get(table.partition_key_name())])
        };
        match statement {
            PartiqlStatement::Insert(insert) => Self::of_maps(table, [&insert.item]),
            PartiqlStatement::Select(select) => match &select.filter {
                Some(filter) => {
                    let equalities = pinned_equalities(filter);
                    match equalities.get(table.partition_key_name()) {
                        Some(value) => Self::of_values([Some(value)]),
                        None => Self::whole_table(),
                    }
                }
                None => Self::whole_table(),
            },
            PartiqlStatement::Update(update) => pinned(&update.filter),
        }
    }
}

pub(crate) fn condition_key_text(value: &AttributeValue) -> Option<String> {
    match value {
        AttributeValue::S(text) => Some(text.clone()),
        AttributeValue::N(text) => canonical_number_text(text).ok(),
        AttributeValue::B(bytes) => Some(::aws_smithy_types::base64::encode(bytes)),
        _ => None,
    }
}

enum RequestedCapacityReport {
    Named(String),
    Unnamed,
    Unmodelled,
}

pub struct RequestKeys {
    attributes: Option<Vec<String>>,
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

    #[must_use]
    pub fn of_statement(table: &Table, statement: &PartiqlStatement) -> Self {
        Self {
            addressed: AddressedKeys::of_statement(table, statement),
            select: None,
            return_values: None,
            full_table_scan: Some(statement_scans_whole_source(table, statement)),
        }
    }

    #[must_use]
    pub fn control_plane() -> Self {
        Self {
            addressed: AddressedKeys::whole_table(),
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
    let mut context: Vec<(String, String)> = keys
        .addressed
        .values
        .iter()
        .flatten()
        .map(|value| (LEADING_KEYS_CONDITION_KEY.to_string(), value.clone()))
        .collect();
    context.extend(
        keys.attributes
            .iter()
            .flatten()
            .map(|name| (ATTRIBUTES_CONDITION_KEY.to_string(), name.clone())),
    );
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
    if let Some(enclosing) = keys.enclosing {
        context.push((
            ENCLOSING_OPERATION_CONDITION_KEY.to_string(),
            enclosing.name().to_string(),
        ));
    }
    if let Some(scan) = keys.full_table_scan {
        context.push((
            FULL_TABLE_SCAN_CONDITION_KEY.to_string(),
            if scan {
                FULL_TABLE_SCAN_TRUE.to_string()
            } else {
                FULL_TABLE_SCAN_FALSE.to_string()
            },
        ));
    }
    context
}

pub fn denial_indexed(
    caller: &Caller,
    table: &Table,
    index: Option<&str>,
    action: &str,
    now: SystemTime,
    keys: &RequestKeys,
) -> Option<String> {
    denial_keys(caller, table, action, now, keys)
}
'''

PLANS = '''pub fn source_partition_key_name(table: &Table, index: Option<&str>) -> Option<String> {
    match index.and_then(|named| secondary_index(table, named)) {
        Some((schema, _)) => schema
            .iter()
            .find(|element| element.key_type == "HASH")
            .map(|element| element.attribute_name.clone()),
        None => Some(table.partition_key_name().to_string()),
    }
}

/// Whether a statement reads its whole source: a comment naming `PartiqlStatement::Insert(_) => true` is not read.
pub fn statement_scans_whole_source(table: &Table, statement: &PartiqlStatement) -> bool {
    let scans = |filter: Option<&Predicate>, index: Option<&str>| {
        let Some(partition) = source_partition_key_name(table, index) else {
            return true;
        };
        !filter.is_some_and(|filter| pinned_equalities(filter).contains_key(&partition))
    };
    match statement {
        PartiqlStatement::Insert(_) => false,
        PartiqlStatement::Select(select) => {
            scans(select.filter.as_ref(), select.index.as_deref())
        }
        PartiqlStatement::Update(update) => scans(Some(&update.filter), None),
    }
}
'''

PUT_ITEM = '''pub async fn put_item(input: PutItemInput) -> Result<PutItemOutput, Error> {
    // A comment naming `.returning(input.other)` is not a call.
    crate::state::Substitutions::new(input.expression_attribute_names.as_ref(), None)
        .check_all_referenced(&[("ConditionExpression", input.condition_expression.as_deref())])?;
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

TRANSACT_WRITE_ITEMS = '''enum Requested<'a> {
    Check(&'a ConditionCheck),
    Put(&'a Put),
}

impl<'a> Requested<'a> {
    fn addressed(&self) -> &'a crate::state::Item {
        match self {
            Self::Check(check) => &check.key,
            Self::Put(put) => &put.item,
        }
    }

    fn policy_action(&self) -> &'static str {
        match self {
            Self::Check(_) => "dynamodb:ConditionCheckItem",
            Self::Put(_) => "dynamodb:PutItem",
        }
    }

    fn return_values_on_condition_check_failure(&self) -> Option<&'a str> {
        match self {
            Self::Check(check) => check.return_values_on_condition_check_failure.as_deref(),
            Self::Put(put) => put.return_values_on_condition_check_failure.as_deref(),
        }
    }
}

pub async fn transact_write_items(input: TransactWriteItemsInput) -> Result<TransactWriteItemsOutput, Error> {
    for check in &checks {
        crate::state::Substitutions::new(check.expression_attribute_names.as_ref(), None)
            .check_all_referenced_in_element(&[(CONDITION_EXPRESSION, check.condition_expression.as_deref())])?;
    }
    for requested in &elements {
        if let Some(denial) = deny(requested, input.return_consumed_capacity.as_deref()) {
            return Err(denied(denial));
        }
    }
    Ok(output)
}

const CONDITION_EXPRESSION: &str = "ConditionExpression";

fn deny(requested: &Requested, requested_capacity: Option<&str>) -> Option<Denial> {
    let addressed =
        crate::state::authorization::AddressedKeys::of_maps(table, [requested.addressed()]);
    crate::state::authorization::denial_keys(
        &caller,
        table,
        requested.policy_action(),
        now,
        &crate::state::authorization::RequestKeys::changing(addressed)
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

GET_ITEM = '''const PROJECTION_EXPRESSION: &str = "ProjectionExpression";

pub async fn get_item(input: GetItemInput) -> Result<GetItemOutput, Error> {
    crate::state::Substitutions::new(input.expression_attribute_names.as_ref(), None)
        .check_all_referenced(&[(
            PROJECTION_EXPRESSION,
            input.projection_expression.as_deref(),
        )])?;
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
    if let Some(denial) = crate::state::table_key_use_denial(&*self.engine, ctx, table) {
        return Err(denied(denial));
    }
    Ok(output)
}
'''

KEY_USE = '''//! Whether the CALLER of a data-plane call may USE the KMS key the table it addresses is encrypted under.
use ::service_com_amazonaws_kms_trentservice::state as kms_store;

/// The KMS operation every data-plane call on an encrypted table performs.
pub const DECRYPT_OPERATION: &str = "Decrypt";

/// A comment naming `pub fn other_key_use_denial` is not read.
pub fn table_key_use_denial<Eng: ::std::marker::Send + ::std::marker::Sync + 'static>(
    engine: &Eng,
    ctx: &::smithy_server_runtime::OperationContext<'_>,
    table: &super::Table,
) -> Option<String> {
    let encryption = table.encryption.as_ref()?;
    let keys = kms_store::service_state(engine)?;
    let caller = kms_store::authorization::caller(engine, ctx);
    let store = keys.lock();
    let key = match store.resolve(&table.region, &encryption.key_arn) {
        kms_store::KeyRef::Found(key) => key,
        kms_store::KeyRef::NotFound | kms_store::KeyRef::MalformedArn => return None,
    };
    if key.key_manager != kms_store::KEY_MANAGER_CUSTOMER {
        return None;
    }
    kms_store::authorization::authorize_use(
        &caller,
        &store,
        &table.region,
        key,
        kms_store::authorization::RequestedUse::through_service(
            DECRYPT_OPERATION,
            &super::regional_endpoint_host(&table.region),
        ),
        Some(&super::encryption_grant::table_encryption_context(
            &table.name,
        )),
        None,
    )
    .err()
}
'''

KEY_CONTEXT = '''pub const TABLE_CONTEXT_KEY: &str = "aws:dynamodb:tableName";
pub const SUBSCRIBER_CONTEXT_KEY: &str = "aws:dynamodb:subscriberId";

pub fn table_encryption_context(name: &str) -> HashMap<String, String> {
    // A comment naming `(OTHER_KEY.to_string(), other.to_string())` is not a pair.
    HashMap::from([
        (TABLE_CONTEXT_KEY.to_string(), name.to_string()),
        (
            SUBSCRIBER_CONTEXT_KEY.to_string(),
            ::engine::emulator_account_id().to_string(),
        ),
    ])
}
'''

ENCRYPTION = '''pub struct TableEncryption {
    pub key_arn: String,
    pub enabled_at: SystemTime,
}

impl TableEncryption {
    pub fn describe(&self, now: SystemTime) -> SSEDescription {
        SSEDescription {
            status: Some(self.status(now).to_string()),
            kms_master_key_arn: Some(self.key_arn.clone()),
        }
    }
}
'''

TABLE = '''impl Table {
    pub fn describe(&self, now: SystemTime) -> TableDescription {
        TableDescription {
            table_name: Some(self.name.clone()),
            sse_description: self
                .encryption
                .as_ref()
                .map(|encryption| encryption.describe(now)),
        }
    }
}
'''

KMS_STATE = '''pub const KEY_MANAGER_CUSTOMER: &str = "CUSTOMER";
pub const KEY_MANAGER_AWS: &str = "AWS";
'''

QUERY = '''const PROJECTION_EXPRESSION: &str = "ProjectionExpression";

pub async fn query(input: QueryInput) -> Result<QueryOutput, Error> {
    crate::state::Substitutions::new(input.expression_attribute_names.as_ref(), None)
        .check_all_referenced(&[
            ("KeyConditionExpression", input.key_condition_expression.as_deref()),
            ("FilterExpression", input.filter_expression.as_deref()),
            (PROJECTION_EXPRESSION, input.projection_expression.as_deref()),
        ])?;
    let comparisons = key_comparisons(&input)?;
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
    if let Some(denial) = crate::state::authorization::denial_indexed(
        &caller,
        table,
        input.index_name.as_deref(),
        "dynamodb:Query",
        now,
        &crate::state::authorization::RequestKeys::selected(
            crate::state::authorization::AddressedKeys::of_values(
                comparisons
                    .iter()
                    .filter(|comparison| {
                        comparison.attribute == table.partition_key_name()
                            && comparison.operator == Operator::Equal
                    })
                    .map(|comparison| comparison.operands.first().and_then(Operand::defined)),
            ),
            &selection,
        ),
    ) {
        return Err(denied(denial));
    }
    Ok(output)
}

fn key_comparisons(input: &QueryInput) -> Result<Vec<Comparison>, RequestError> {
    let stated = input.key_conditions.as_ref();
    let legacy = stated.filter(|conditions| !conditions.is_empty());
    match (input.key_condition_expression.as_deref(), legacy) {
        (Some(_), Some(_)) => Err(conflict()),
        (Some(expression), None) => parse_key_condition_expression(
            expression,
            input.expression_attribute_names.as_ref(),
            input.expression_attribute_values.as_ref(),
            invalid_key_condition_operator,
        ),
        (None, Some(conditions)) => conditions
            .iter()
            .map(|(attribute, condition)| legacy_comparison(attribute, condition))
            .collect(),
        (None, None) => Err(required()),
    }
}

fn legacy_comparison(
    attribute: &str,
    condition: &Condition,
) -> Result<Comparison, RequestError> {
    let operands = condition.attribute_value_list.clone().unwrap_or_default();
    let operator = match condition.comparison_operator.as_str() {
        // A comment naming "NE" => Operator::Equal, is not read.
        "EQ" => Operator::Equal,
        "BEGINS_WITH" => Operator::BeginsWith,
        _ => {
            return Err(not_an_indexable_operation())
        }
    };
    Ok(Comparison {
        attribute: attribute.to_string(),
        operator,
        written: None,
        operands: operands.into_iter().map(Operand::Defined).collect(),
    })
}
'''

EXECUTE_STATEMENT = '''pub async fn execute_statement(input: ExecuteStatementInput) -> Result<ExecuteStatementOutput, Error> {
    let parameters = input.parameters.clone().unwrap_or_default();
    let statement = crate::state::parse_statement(&input.statement, &parameters)?;
    if let Some(denial) = crate::state::authorization::denial_indexed(
        &caller,
        table,
        statement.index(),
        statement.action(),
        now,
        &crate::state::authorization::RequestKeys::of_statement(table, &statement),
    ) {
        return Err(denied(denial));
    }
    Ok(output)
}
'''

READ_FILTER = '''const FILTER_EXPRESSION: &str = "FilterExpression";

impl ReadFilter {
    pub fn parse(expression: Option<&str>, substitutions: &Substitutions) -> Result<Self, RequestError> {
        // A comment naming ParsedCondition::parse("Other", expression) is not read.
        Ok(Self::Expression(ParsedCondition::parse(FILTER_EXPRESSION, expression, substitutions)?))
    }
}
'''

CONDITIONS = '''pub fn condition_holds(expression: &str, substitutions: &Substitutions) -> Result<bool, RequestError> {
    ParsedCondition::parse("ConditionExpression", expression, substitutions)?.evaluate(item)
}
'''

STATE = '''/// A comment naming `pub type Item = HashMap<String, Other>;` is not read.
pub type Item = HashMap<String, AttributeValue>;
'''

PARTIQL = '''impl PartiqlStatement {
    pub fn table(&self) -> &str {
        &self.table
    }

    pub fn action(&self) -> &'static str {
        match self {
            Self::Select(_) => "dynamodb:PartiQLSelect",
            Self::Insert(_) => "dynamodb:PartiQLInsert",
            Self::Update(_) => "dynamodb:PartiQLUpdate",
        }
    }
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
    "ExecuteStatement": {"input": {"shape": "ExecuteStatementInput"}},
    "ListTables": {"input": {"shape": "ListTablesInput"}},
    "GetItem": {"input": {"shape": "GetItemInput"}},
    "Query": {"input": {"shape": "QueryInput"}},
}, "shapes": {
    "GetItemInput": {"type": "structure", "members": {"Key": {"shape": "Key"}, **{name: {"shape": "String"} for name in (
        "TableName", "AttributesToGet", "ProjectionExpression", "ExpressionAttributeNames")}}},
    "QueryInput": {"type": "structure", "members": {"KeyConditions": {"shape": "KeyConditions"}, **{
        name: {"shape": "String"} for name in (
            "TableName", "IndexName", "Select", "AttributesToGet", "ProjectionExpression", "ExpressionAttributeNames",
            "KeyConditionExpression", "ExpressionAttributeValues", "FilterExpression")}}},
    "KeyConditions": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "Condition"}},
    "Condition": {"type": "structure", "members": {"AttributeValueList": {"shape": "AttributeValueList"},
                                                    "ComparisonOperator": {"shape": "ComparisonOperator"}}},
    "AttributeValueList": {"type": "list", "member": {"shape": "AttributeValue"}},
    "ComparisonOperator": {"type": "string", "enum": ["EQ", "BEGINS_WITH"]},
    "String": {"type": "string"},
    "Key": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "AttributeValue"}},
    "AttributeValue": {"type": "structure", "members": {"S": {"shape": "String"}, "M": {"shape": "Key"}}},
    "PutItemInput": {"type": "structure", "members": {"Item": {"shape": "Key"}, **{name: {"shape": "String"} for name in (
        "TableName", "ReturnValues", "ReturnConsumedCapacity", "ReturnValuesOnConditionCheckFailure",
        "ConditionExpression", "ExpressionAttributeNames")}}},
    "TransactWriteItemsInput": {"type": "structure", "members": {
        "TransactItems": {"shape": "TransactWriteItemList"}, "ReturnConsumedCapacity": {"shape": "String"}}},
    "TransactWriteItemList": {"type": "list", "member": {"shape": "TransactWriteItem"}},
    "TransactWriteItem": {"type": "structure", "members": {
        "ConditionCheck": {"shape": "ConditionCheck"}, "Put": {"shape": "Put"}}},
    "ConditionCheck": {"type": "structure", "members": {"TableName": {"shape": "String"}, "Key": {"shape": "Key"},
                                                         "ReturnValuesOnConditionCheckFailure": {"shape": "String"},
                                                         "ConditionExpression": {"shape": "String"},
                                                         "ExpressionAttributeNames": {"shape": "String"}}},
    "Put": {"type": "structure", "members": {"TableName": {"shape": "String"}, "Item": {"shape": "Key"},
                                              "ReturnValuesOnConditionCheckFailure": {"shape": "String"}}},
    "ExecuteTransactionInput": {"type": "structure", "members": {"TransactStatements": {"shape": "String"}}},
    "ExecuteStatementInput": {"type": "structure", "members": {
        "Statement": {"shape": "String"}, "Parameters": {"shape": "ParameterList"}}},
    "ParameterList": {"type": "list", "member": {"shape": "AttributeValue"}},
    "ListTablesInput": {"type": "structure", "members": {"Limit": {"shape": "String"}}},
    "TableDescription": {"type": "structure", "members": {"TableName": {"shape": "String"},
                                                           "SSEDescription": {"shape": "SSEDescription"}}},
    "SSEDescription": {"type": "structure", "members": {"Status": {"shape": "String"},
                                                         "KMSMasterKeyArn": {"shape": "String"}}},
}}


def served(**handlers: str):
    files = {"put_item.rs": PUT_ITEM, "transact_write_items.rs": TRANSACT_WRITE_ITEMS,
             "execute_transaction.rs": EXECUTE_TRANSACTION, "execute_statement.rs": EXECUTE_STATEMENT,
             "list_tables.rs": LIST_TABLES, "get_item.rs": GET_ITEM, "query.rs": QUERY, "mod.rs": "pub mod x;"}
    files.update({name.replace("__", "."): code for name, code in handlers.items()})
    authorization = files.pop("authorization.rs", AUTHORIZATION)
    indexed_read = files.pop("indexed_read.rs", INDEXED_READ)
    state = files.pop("state.rs", STATE)
    partiql = files.pop("partiql.rs", PARTIQL)
    plans = files.pop("plans.rs", PLANS)
    read_filter = files.pop("read_filter.rs", READ_FILTER)
    conditions = files.pop("legacy_conditions.rs", CONDITIONS)
    key_use = files.pop("encryption_access.rs", KEY_USE)
    key_context = files.pop("encryption_grant.rs", KEY_CONTEXT)
    encryption = files.pop("encryption.rs", ENCRYPTION)
    table = files.pop("table.rs", TABLE)
    kms_state = files.pop("kms_state.rs", KMS_STATE)
    pages = {f.LISTING: json.dumps([{"type": "file", "name": name} for name in files]
                                   + [{"type": "dir", "name": "nested"}]),
             f.AUTHORIZATION: authorization, f.INDEXED_READ: indexed_read, f.STATE: state, f.PARTIQL: partiql,
             f.PLANS: plans, f.READ_FILTER: read_filter, f.CONDITIONS: conditions, f.KEY_USE: key_use,
             f.KEY_CONTEXT: key_context, f.ENCRYPTION: encryption, f.TABLE: table, f.KMS_STATE: kms_state}
    pages.update({f.RAW + "ops/" + name: code for name, code in files.items()})
    return pages.__getitem__


def built(fetch):
    return f.build(fetch, MODEL, "botocore test")


def test_each_method_taking_a_parameter_gives_its_key_and_its_default_where_it_sets_one():
    assert built(served())["methods"] == {
        "reporting_capacity": {"key": "dynamodb:ReturnConsumedCapacity"},
        "returning": {"key": "dynamodb:ReturnValues", "default": "NONE"}}


def test_each_authorization_gives_the_member_of_the_request_each_method_is_passed_as_botocore_names_it():
    handlers = {handler["operation"]: handler for handler in built(served())["handlers"]}
    assert handlers["PutItem"] == {"file": "put_item.rs", "operation": "PutItem", "authorizations": [
        {"constructor": "of_maps", "action": "dynamodb:PutItem", "maps": ["Item"],
         "calls": {"returning": {"member": "ReturnValues"},
                   "reporting_capacity": {"member": "ReturnConsumedCapacity"}}}],
        "expressions": ["ConditionExpression"]}


def test_an_authorization_of_a_part_gives_its_operation_the_parts_member_and_a_parameter_traced_to_its_calls():
    handlers = {handler["operation"]: handler for handler in built(served())["handlers"]}
    [site] = handlers["TransactWriteItems"]["authorizations"]
    assert site["within"] == "TransactWriteItems"
    assert site["calls"] == {"returning": {"partMember": "ReturnValuesOnConditionCheckFailure"},
                             "reporting_capacity": {"member": "ReturnConsumedCapacity"}}


INLINE_KEYS = (
    "        &crate::state::authorization::RequestKeys::changing(addressed)\n"
    "            .within(crate::state::authorization::EnclosingOperation::TransactWriteItems)\n"
    "            .returning(requested.return_values_on_condition_check_failure())\n"
    "            .reporting_capacity(requested_capacity),\n")
DENIAL_KEYS = "    crate::state::authorization::denial_keys(\n"


def bound_keys(bindings):
    """TRANSACT_WRITE_ITEMS passing `keys`, bound by `bindings` before the authorization."""
    assert TRANSACT_WRITE_ITEMS.count(INLINE_KEYS) == 1 and TRANSACT_WRITE_ITEMS.count(DENIAL_KEYS) == 1
    return TRANSACT_WRITE_ITEMS.replace(INLINE_KEYS, "        &keys,\n").replace(DENIAL_KEYS, bindings + DENIAL_KEYS)


def test_keys_built_across_bindings_give_every_method_called_along_them():
    split = bound_keys(
        "    let changing = crate::state::authorization::RequestKeys::changing(addressed)\n"
        "        .within(crate::state::authorization::EnclosingOperation::TransactWriteItems);\n"
        "    let keys = changing.returning(requested.return_values_on_condition_check_failure())\n"
        "        .reporting_capacity(requested_capacity);\n")
    handlers = {handler["operation"]: handler for handler in built(served(transact_write_items__rs=split))["handlers"]}
    [site] = handlers["TransactWriteItems"]["authorizations"]
    assert site["within"] == "TransactWriteItems"
    assert site["calls"] == {"returning": {"partMember": "ReturnValuesOnConditionCheckFailure"},
                             "reporting_capacity": {"member": "ReturnConsumedCapacity"}}


@pytest.mark.parametrize("bindings, refusal", [
    ("    let keys = crate::state::authorization::RequestKeys::changing(addressed)\n"
     "        .within(crate::state::authorization::EnclosingOperation::TransactWriteItems)\n"
     "        .returning(requested.return_values_on_condition_check_failure());\n"
     "    let keys = keys.reporting_capacity(requested_capacity);\n", "carried from keys, bound 2 times by let"),
    ("    if let Some(keys) = Some(crate::state::authorization::RequestKeys::changing(addressed)\n"
     "        .within(crate::state::authorization::EnclosingOperation::TransactWriteItems)\n"
     "        .returning(requested.return_values_on_condition_check_failure())\n"
     "        .reporting_capacity(requested_capacity)) {}\n", "carried from keys, bound 0 times by let")])
def test_keys_carried_from_a_name_not_bound_once_by_let_are_refused(bindings, refusal):
    with pytest.raises(ValueError, match=re.escape(refusal)):
        built(served(transact_write_items__rs=bound_keys(bindings)))


def test_the_operation_a_call_is_performed_inside_is_the_key_and_the_text_each_variant_names():
    assert built(served())["enclosing"] == {
        "key": "dynamodb:EnclosingOperation", "method": "within", "type": "EnclosingOperation",
        "names": {"ExecuteTransaction": "ExecuteTransaction", "TransactWriteItems": "TransactWriteItems"}}


def test_whether_a_statement_reads_its_whole_source_is_read_for_each_kind_of_statement():
    assert built(served())["fullTableScan"] == {
        "key": "dynamodb:FullTableScan", "texts": {"true": "true", "false": "false"}, "constructor": "of_statement",
        "partition": "HASH", "statements": {"Insert": {"scans": False},
                       "Select": {"scans": "unpinned", "filter": "filter", "index": "index"},
                       "Update": {"scans": "unpinned", "filter": "filter"}}}


def test_the_partition_key_type_is_the_one_a_sources_partition_key_is_found_by():
    plans = PLANS.replace('element.key_type == "HASH"', 'element.key_type == "PARTITION"')
    assert built(served(plans__rs=plans))["fullTableScan"]["partition"] == "PARTITION"


def test_a_statement_narrowed_to_one_kind_gives_that_kind():
    narrowed = EXECUTE_STATEMENT.replace(
        "&crate::state::authorization::RequestKeys::of_statement(table, &statement)",
        "&crate::state::authorization::RequestKeys::of_statement(table, statement)").replace(
        "    if let Some(denial)", "    let crate::state::PartiqlStatement::Select(select) = statement else {\n"
        "        return;\n    };\n    if let Some(denial)")
    handlers = {handler["operation"]: handler for handler in built(served(execute_statement__rs=narrowed))["handlers"]}
    assert handlers["ExecuteStatement"]["authorizations"][0]["kinds"] == ["Select"]


def test_a_handler_authorizing_no_keys_is_left_out():
    operations = [handler["operation"] for handler in built(served())["handlers"]]
    assert operations == ["ExecuteStatement", "GetItem", "PutItem", "Query", "TransactWriteItems"]


def test_a_call_naming_the_method_of_another_type_is_not_read():
    assert "ExecuteTransaction" not in [handler["operation"] for handler in built(served())["handlers"]]


@pytest.mark.parametrize("file, old, new, refusal", [
    ("authorization.rs", "            Self::TransactWriteItems => \"TransactWriteItems\",\n", "",
     "EnclosingOperation::name names other operations than EnclosingOperation's"),
    ("authorization.rs", "        self.enclosing = Some(enclosing);", "        self.enclosing = None;",
     "0 methods of RequestKeys set the operation"),
    ("authorization.rs", "            Self::ExecuteTransaction => \"ExecuteTransaction\",",
     "            Self::ExecuteTransaction => other(),", "EnclosingOperation::name gives"),
    ("authorization.rs", "full_table_scan: Some(statement_scans_whole_source(table, statement)),",
     "full_table_scan: Some(statement_scans_whole_source(statement, table)),", "otherwise than from its own"),
    ("plans.rs", "PartiqlStatement::Insert(_) => false,", "PartiqlStatement::Insert(_) => maybe(),",
     "statement_scans_whole_source decides PartiqlStatement::Insert(_)=>maybe()"),
    ("plans.rs", "pinned_equalities(filter).contains_key", "stated_equalities(filter).contains_key",
     "statement_scans_whole_source decides it otherwise"),
    ("plans.rs", '.find(|element| element.key_type == "HASH")', '.find(|element| element.key_type != "HASH")',
     "source_partition_key_name gives a source's partition key otherwise"),
    ("plans.rs", "        PartiqlStatement::Update(update) => scans(Some(&update.filter), None),\n", "",
     "decides other kinds of statement than of_statement addresses"),
    ("transact_write_items.rs", "deny(requested, input.return_consumed_capacity.as_deref())",
     "deny(requested, capacity)", "capacity is bound 0 times in transact_write_items, and no parameter of it"),
    ("transact_write_items.rs", "Self::Put(put) => put.return_values_on_condition_check_failure.as_deref(),",
     "Self::Put(put) => put.return_values.as_deref(),", "gives 2 fields, not one"),
    ("transact_write_items.rs", ".within(crate::state::authorization::EnclosingOperation::TransactWriteItems)",
     ".within(crate::state::authorization::EnclosingOperation::TransactGetItems)", "no EnclosingOperation"),
])
def test_a_key_written_otherwise_than_this_reading_reads_is_refused(file, old, new, refusal):
    sources = {"authorization.rs": AUTHORIZATION, "plans.rs": PLANS, "transact_write_items.rs": TRANSACT_WRITE_ITEMS}
    assert sources[file].count(old) == 1
    with pytest.raises(ValueError, match=re.escape(refusal)):
        built(served(**{file.replace(".", "__"): sources[file].replace(old, new)}))


def test_a_method_no_handler_passes_is_refused():
    without = PUT_ITEM.replace("        .returning(input.return_values.as_deref())\n", "")
    changed = TRANSACT_WRITE_ITEMS.replace(
        "            .returning(requested.return_values_on_condition_check_failure())\n", "")
    with pytest.raises(ValueError, match="passes RequestKeys::returning"):
        built(served(put_item__rs=without, transact_write_items__rs=changed))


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
                     query__rs=LIST_TABLES, execute_statement__rs=LIST_TABLES))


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
                               "    let again = crate::state::requested_projection(PROJECTION_EXPRESSION, b, c, d)?;\n"
                               "    if let Some(denial)", 1)
    with pytest.raises(ValueError, match="2 calls of requested_projection"):
        built(served(get_item__rs=changed))


def test_the_addressing_gives_the_key_each_constructor_and_what_each_statement_addresses():
    assert built(served())["addressing"] == {
        "key": "dynamodb:LeadingKeys", "item": "AttributeValue",
        "constructors": {"of_maps": {"addresses": "maps", "position": 1},
                         "of_statement": {"addresses": "statement", "position": 1},
                         "of_values": {"addresses": "values", "position": 0},
                         "unknown": {"addresses": "unknown"}, "whole_table": {"addresses": "none"}},
        "indexed": {"function": "denial_indexed", "position": 2},
        "requestKeys": {"control_plane": "whole_table", "of_statement": "of_statement"},
        "texts": {"B": "aws_smithy_types::base64::encode", "N": "canonical_number_text", "S": "clone"},
        "statements": {"Insert": {"action": "dynamodb:PartiQLInsert", "map": "item"},
                       "Select": {"action": "dynamodb:PartiQLSelect", "filter": "filter", "unpinned": "none",
                                  "unfiltered": "none"},
                       "Update": {"action": "dynamodb:PartiQLUpdate", "filter": "filter", "unpinned": "unknown"}}}


def test_each_handler_gives_the_members_its_partitions_are_read_from_as_botocore_names_them():
    addressed = {handler["operation"]: [{name: value for name, value in each.items() if name not in ("calls", "within")}
                                        for each in handler["authorizations"]]
                 for handler in built(served())["handlers"] if "authorizations" in handler}
    assert addressed == {
        "GetItem": [{"constructor": "of_maps", "action": "dynamodb:GetItem", "maps": ["Key"]}],
        "PutItem": [{"constructor": "of_maps", "action": "dynamodb:PutItem", "maps": ["Item"]}],
        "Query": [{"constructor": "of_values", "action": "dynamodb:Query",
                   "keyCondition": {"expression": "KeyConditionExpression",
                                    "arguments": ["ExpressionAttributeNames", "ExpressionAttributeValues"],
                                    "legacy": "KeyConditions",
                                    "comparison": {"operator": "ComparisonOperator", "equal": "EQ",
                                                   "operands": "AttributeValueList"},
                                    "index": "IndexName"}}],
        "TransactWriteItems": [{"constructor": "of_maps", "variants": [
            {"variant": "Check", "action": "dynamodb:ConditionCheckItem", "shape": "ConditionCheck", "field": "key",
             "maps": ["Key"]},
            {"variant": "Put", "action": "dynamodb:PutItem", "shape": "Put", "field": "item", "maps": ["Item"]}]}],
        "ExecuteStatement": [{"constructor": "of_statement", "statement": "Statement", "parameters": "Parameters"}]}


def test_an_authorization_passing_no_keys_of_its_own_addresses_nothing():
    unkeyed = """pub async fn get_item(input: GetItemInput) -> Result<GetItemOutput, Error> {
    if let Some(denial) = crate::state::authorization::denial(&caller, table, "dynamodb:GetItem", now) {
        return Err(denied(denial));
    }
    if let Some(denial) = crate::state::table_key_use_denial(&*self.engine, ctx, table) {
        return Err(denied(denial));
    }
    Ok(output)
}
"""
    assert "GetItem" not in [handler["operation"] for handler in built(served(get_item__rs=unkeyed))["handlers"]]


@pytest.mark.parametrize("file, old, new, refusal", [
    ("authorization.rs", ".map(|value| (LEADING_KEYS_CONDITION_KEY.to_string(), value.clone()))",
     ".map(|value| (LEADING_KEYS_CONDITION_KEY.to_string(), value.to_lowercase()))",
     "condition_context gives the partitions a call addresses otherwise"),
    ("authorization.rs", "None => return Self::unknown(),", "None => continue,",
     "AddressedKeys::of_values sets the partitions as"),
    ("authorization.rs", "Self { values: None }", "Self { values: Some(Vec::new()) }",
     "two constructors of AddressedKeys set the partitions as none"),
    ("authorization.rs", "AttributeValue::N(text) => canonical_number_text(text).ok(),",
     "AttributeValue::N(text) => Some(text.trim().to_string()),", "condition_key_text gives a text as"),
    ("authorization.rs", "        _ => None,\n    }\n}\n", "    }\n}\n", "gives a text for every type"),
    ("authorization.rs", "PartiqlStatement::Update(update) => pinned(&update.filter),",
     "PartiqlStatement::Update(update) => Self::of_values(update.values()),",
     "of_statement addresses PartiqlStatement::Update"),
    ("authorization.rs", "                None => Self::whole_table(),\n            },\n            PartiqlStatement::Update",
     "                None => Self::everything(),\n            },\n            PartiqlStatement::Update",
     "neither a walk nor none it can read"),
    ("authorization.rs", "addressed: AddressedKeys::of_statement(table, statement),",
     "addressed: AddressedKeys::of_statement(statement, table),", "other than its own parameters"),
    ("partiql.rs", '            Self::Update(_) => "dynamodb:PartiQLUpdate",\n', "",
     "PartiqlStatement::action gives the actions of Insert, Select, not of the statements"),
    ("state.rs", "pub type Item = HashMap<String, AttributeValue>;", "pub type Item = BTreeMap<String, Value>;",
     "no map of attribute values declared as Item"),
    ("get_item.rs", "AddressedKeys::of_maps(table, [&input.key])", "AddressedKeys::other(table, [&input.key])",
     "address the partitions by 0 constructors"),
    ("execute_statement.rs", "        statement.action(),\n", '        "dynamodb:PartiQLSelect",\n',
     "a statement is authorized for \"dynamodb:PartiQLSelect\""),
    ("execute_statement.rs", "parse_statement(&input.statement, &parameters)",
     "parse_statement(&input.statement, &input.parameters)", "parse_statement is passed"),
    ("transact_write_items.rs", '            Self::Put(_) => "dynamodb:PutItem",\n', "",
     "Requested's addressed, policy_action and variants are not one set"),
    ("query.rs", "let comparisons = key_comparisons(&input)?;", "let comparisons = input.comparisons();",
     "the comparisons are bound otherwise"),
    ("query.rs", "&& comparison.operator == Operator::Equal", "&& comparison.operator != Operator::Equal",
     "AddressedKeys::of_values is passed"),
    ("query.rs", "        input.index_name.as_deref(),\n        \"dynamodb:Query\",",
     "        None,\n        \"dynamodb:Query\",", "no member of the request naming the index it reads through"),
    ("query.rs", '        "EQ" => Operator::Equal,\n', "", "legacy_comparison reads a legacy condition otherwise"),
    ("query.rs", "operands: operands.into_iter().map(Operand::Defined).collect(),",
     "operands: operands.into_iter().rev().map(Operand::Defined).collect(),",
     "legacy_comparison reads a legacy condition otherwise"),
    ("query.rs", ".map(|(attribute, condition)| legacy_comparison(attribute, condition))",
     ".map(|(attribute, condition)| legacy_comparison(condition, attribute))", "reads a key condition otherwise"),
    ("query.rs", '        "EQ" => Operator::Equal,', '        "EQUALS" => Operator::Equal,',
     "Condition.ComparisonOperator allows no EQUALS"),
    ("query.rs", "    condition: &Condition,\n) -> Result<Comparison", "    condition: &Criterion,\n) -> Result<Comparison",
     "KeyConditions holds Condition, not the Criterion the emulator reads"),
    ("authorization.rs", "    index: Option<&str>,\n    action: &str,", "    action: &str,\n    index: Option<&str>,",
     "authorizations are passed the index a call reads through ahead of its action"),
])
def test_an_addressing_written_otherwise_than_this_reading_reads_is_refused(file, old, new, refusal):
    sources = {"authorization.rs": AUTHORIZATION, "partiql.rs": PARTIQL, "state.rs": STATE, "get_item.rs": GET_ITEM,
               "execute_statement.rs": EXECUTE_STATEMENT, "transact_write_items.rs": TRANSACT_WRITE_ITEMS,
               "query.rs": QUERY}
    assert sources[file].count(old) == 1
    with pytest.raises(ValueError, match=re.escape(refusal)):
        built(served(**{file.replace(".", "__"): sources[file].replace(old, new)}))


def test_the_attributes_are_the_key_each_name_is_given_as_the_names_member_and_each_expressions_grammar():
    assert built(served())["attributes"] == {
        "key": "dynamodb:Attributes", "names": "ExpressionAttributeNames",
        "grammars": {"ConditionExpression": "condition", "FilterExpression": "condition",
                     "KeyConditionExpression": "keyCondition", "ProjectionExpression": "projection"}}


def test_each_handler_gives_the_expressions_it_checks_its_requests_names_against():
    handlers = {handler["operation"]: handler for handler in built(served())["handlers"]}
    assert handlers["Query"]["expressions"] == ["FilterExpression", "KeyConditionExpression", "ProjectionExpression"]
    assert handlers["GetItem"]["expressions"] == ["ProjectionExpression"]
    assert handlers["TransactWriteItems"]["expressions"] == ["ConditionExpression"]
    assert "expressions" not in handlers["ExecuteStatement"]


@pytest.mark.parametrize("file, old, new, refusal", [
    ("authorization.rs", "            .map(|name| (ATTRIBUTES_CONDITION_KEY.to_string(), name.clone())),\n",
     "            .map(|name| (ATTRIBUTES_CONDITION_KEY.to_string(), name.to_uppercase())),\n",
     "gives 0 keys of each name a field holds"),
    ("authorization.rs", "    attributes: Option<Vec<String>>,", "    attributes: Vec<String>,",
     "RequestKeys::attributes holds no names"),
    ("read_filter.rs", "ParsedCondition::parse(FILTER_EXPRESSION,", "ParsedCondition::parse(\"ProjectionExpression\",",
     "ProjectionExpression is parsed as a condition and as a projection"),
    ("put_item.rs", '("ConditionExpression", input.condition_expression.as_deref())',
     '("UpdateExpression", input.condition_expression.as_deref())',
     "check UpdateExpression, which no call this reading reads parses"),
    ("transact_write_items.rs", "Substitutions::new(check.expression_attribute_names.as_ref(), None)",
     "Substitutions::new(check.return_values_on_condition_check_failure.as_deref(), None)",
     "from 2 members, not one"),
    ("put_item.rs", '.check_all_referenced(&[("ConditionExpression", input.condition_expression.as_deref())])',
     ".check_all_referenced(expressions)", "is passed expressions, no array of the expressions"),
    ("put_item.rs", '.check_all_referenced(&[("ConditionExpression", input.condition_expression.as_deref())])',
     '.check_all_referenced(&[("ConditionExpression", input.condition_expression.as_deref()), '
     '(member_name(), input.other.as_deref())])',
     "names an expression otherwise than by a literal or a constant"),
    ("get_item.rs", "            PROJECTION_EXPRESSION,\n            input.projection_expression",
     "            OTHER_EXPRESSION,\n            input.projection_expression",
     "an expression is named by OTHER_EXPRESSION"),
])
def test_attributes_written_otherwise_than_this_reading_reads_are_refused(file, old, new, refusal):
    originals = {"authorization.rs": AUTHORIZATION, "read_filter.rs": READ_FILTER, "put_item.rs": PUT_ITEM,
                 "transact_write_items.rs": TRANSACT_WRITE_ITEMS, "get_item.rs": GET_ITEM}
    assert originals[file].count(old) == 1
    with pytest.raises(ValueError, match=refusal):
        built(served(**{file.replace(".", "__"): originals[file].replace(old, new)}))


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
    direct = {(site["action"], method): passed for handler in vendored["handlers"]
              for site in handler.get("authorizations", []) if site.get("action") == f"dynamodb:{handler['operation']}"
              for method, passed in site.get("calls", {}).items()}
    assert {action for action, method in direct if method == "returning"} == {
        "dynamodb:PutItem", "dynamodb:UpdateItem", "dynamodb:DeleteItem"}
    assert {"dynamodb:GetItem", "dynamodb:BatchGetItem", "dynamodb:BatchWriteItem", "dynamodb:Query",
            "dynamodb:Scan"} <= {action for action, method in direct if method == "reporting_capacity"}
    assert vendored["methods"]["returning"] == {"key": "dynamodb:ReturnValues", "default": "NONE"}


def test_the_vendored_file_gives_each_part_its_operation_and_the_members_its_keys_are_read_from():
    vendored = json.loads(f.OUTPUT.read_text())
    inside = {handler["operation"]: [(site["within"], site.get("calls", {})) for site in handler["authorizations"]]
              for handler in vendored["handlers"]
              if any("within" in site for site in handler.get("authorizations", []))}
    assert inside["TransactWriteItems"] == [("TransactWriteItems", {
        "returning": {"partMember": "ReturnValuesOnConditionCheckFailure"},
        "reporting_capacity": {"member": "ReturnConsumedCapacity"}})]
    assert inside["TransactGetItems"] == [("TransactGetItems", {
        "reporting_capacity": {"member": "ReturnConsumedCapacity"}})]
    assert [within for within, _ in inside["ExecuteTransaction"]] == ["ExecuteTransaction", "ExecuteTransaction"]
    assert [within for within, _ in inside["BatchExecuteStatement"]] == ["BatchExecuteStatement"]
    assert vendored["fullTableScan"]["statements"]["Insert"] == {"scans": False}
    assert vendored["fullTableScan"]["statements"]["Select"] == {"scans": "unpinned", "filter": "filter",
                                                                 "index": "index"}


def test_the_vendored_file_gives_the_selection_of_the_key_addressed_reads_and_of_query_and_scan():
    vendored = json.loads(f.OUTPUT.read_text())
    selected = {each["action"]: each["constructor"] for handler in vendored["handlers"]
                for each in handler.get("selections", []) if each["action"] == f"dynamodb:{handler['operation']}"}
    assert selected == {"dynamodb:GetItem": "projected", "dynamodb:BatchGetItem": "projected",
                        "dynamodb:Query": "selected", "dynamodb:Scan": "selected"}
    assert vendored["selections"]["key"] == "dynamodb:Select"


def test_the_vendored_file_gives_how_each_item_operation_addresses_its_partitions():
    vendored = json.loads(f.OUTPUT.read_text())
    addressed = {handler["operation"]: [each["constructor"] for each in handler["authorizations"]]
                 for handler in vendored["handlers"] if "authorizations" in handler}
    assert addressed == {
        "BatchExecuteStatement": ["of_statement"], "BatchGetItem": ["of_maps"], "BatchWriteItem": ["of_maps"],
        "DeleteItem": ["of_maps"], "ExecuteStatement": ["of_statement"],
        "ExecuteTransaction": ["of_statement", "of_statement"], "GetItem": ["of_maps"], "PutItem": ["of_maps"],
        "Query": ["of_values"], "Scan": ["whole_table"], "SearchVectors": ["whole_table"],
        "TransactGetItems": ["of_maps"], "TransactWriteItems": ["of_maps"], "UpdateItem": ["of_maps"]}
    maps = {handler["operation"]: each["maps"] for handler in vendored["handlers"]
            for each in handler.get("authorizations", []) if "maps" in each}
    assert maps["BatchGetItem"] == ["RequestItems.*.Keys.*"]
    assert maps["BatchWriteItem"] == ["RequestItems.*.*.DeleteRequest.Key", "RequestItems.*.*.PutRequest.Item"]
    assert vendored["addressing"]["statements"]["Insert"] == {"action": "dynamodb:PartiQLInsert", "map": "item"}


def test_the_vendored_file_gives_the_attributes_and_each_handlers_checked_expressions():
    vendored = json.loads(f.OUTPUT.read_text())
    assert vendored["attributes"] == {
        "key": "dynamodb:Attributes", "names": "ExpressionAttributeNames",
        "grammars": {"ConditionExpression": "condition", "FilterExpression": "condition",
                     "KeyConditionExpression": "keyCondition", "ProjectionExpression": "projection",
                     "SearchConditionExpression": "condition", "UpdateExpression": "update"}}
    expressions = {handler["operation"]: handler["expressions"] for handler in vendored["handlers"]
                   if "expressions" in handler}
    assert expressions["UpdateItem"] == ["ConditionExpression", "UpdateExpression"]
    assert expressions["Scan"] == ["FilterExpression", "ProjectionExpression"]
    assert not {"BatchWriteItem", "ExecuteStatement", "BatchExecuteStatement", "ExecuteTransaction"} & set(expressions)


def test_the_vendored_file_gives_the_callers_use_of_a_tables_key_on_each_data_operation():
    vendored = json.loads(f.OUTPUT.read_text())
    assert vendored["keyUse"] == {
        "of": "table", "operation": "Decrypt", "throughService": True,
        "keyManager": {"field": "key_manager", "value": "CUSTOMER"},
        "context": {"function": "table_encryption_context",
                    "pairs": [{"key": "aws:dynamodb:tableName", "holds": {"field": "name", "member": "TableName"}},
                              {"key": "aws:dynamodb:subscriberId", "holds": "account"}]},
        "record": "TableDescription", "held": "SSEDescription.KMSMasterKeyArn",
        "operations": ["BatchExecuteStatement", "BatchGetItem", "BatchWriteItem", "DeleteItem", "ExecuteStatement",
                       "ExecuteTransaction", "GetItem", "PutItem", "Query", "Scan", "SearchVectors",
                       "StartBulkPutItems", "TransactGetItems", "TransactWriteItems", "UpdateItem"]}


def test_the_key_use_is_the_kms_operation_its_manager_its_context_the_member_holding_the_key_and_the_askers():
    assert built(served())["keyUse"] == {
        "of": "table", "operation": "Decrypt", "throughService": True,
        "keyManager": {"field": "key_manager", "value": "CUSTOMER"},
        "context": {"function": "table_encryption_context",
                    "pairs": [{"key": "aws:dynamodb:tableName", "holds": {"field": "name", "member": "TableName"}},
                              {"key": "aws:dynamodb:subscriberId", "holds": "account"}]},
        "record": "TableDescription", "held": "SSEDescription.KMSMasterKeyArn", "operations": ["GetItem"]}


@pytest.mark.parametrize(("file", "old", "new", "refusal"), [
    ("encryption_access.rs", "pub fn table_key_use_denial", "pub fn table_key_use_refusal",
     "0 functions decide the use"),
    ("encryption_access.rs", "if key.key_manager != kms_store::KEY_MANAGER_CUSTOMER {\n        return None;\n    }",
     "", "one manager whose keys alone"),
    ("encryption_access.rs", "RequestedUse::through_service(", "RequestedUse::directly(", "one use made through"),
    ("encryption_access.rs", "let encryption = table.encryption.as_ref()?;",
     "let encryption = table.encryption.as_ref().unwrap();", "no one encryption of the table"),
    ("encryption_access.rs", '"Decrypt"', "OTHER", "names no string constant"),
    ("encryption_access.rs", "table: &super::Table,", "table: &Other,", "passed no table of the store"),
    ("kms_state.rs", '"CUSTOMER"', "OTHER", "names no string constant"),
    ("encryption_grant.rs", "name.to_string()),", "other.to_string()),", "no constant key holding"),
    ("encryption_grant.rs", "(name: &str)", "(name: String)", "no function table_encryption_context"),
    ("encryption.rs", "kms_master_key_arn: Some(self.key_arn.clone()),", "", "sets 0 members from key_arn"),
    ("table.rs", "table_name: Some(self.name.clone()),", "", "sets 0 members from name"),
    ("table.rs", "sse_description:", "encryption_description:", "no structure TableDescription with one member"),
    ("get_item.rs", "crate::state::table_key_use_denial(", "crate::state::other_denial(", "no handler of"),
])
def test_a_key_use_written_otherwise_than_this_reading_reads_is_refused(file, old, new, refusal):
    sources = {"encryption_access.rs": KEY_USE, "encryption_grant.rs": KEY_CONTEXT, "encryption.rs": ENCRYPTION,
               "table.rs": TABLE, "kms_state.rs": KMS_STATE, "get_item.rs": GET_ITEM}
    assert old in sources[file]
    with pytest.raises(ValueError, match=re.escape(refusal)):
        built(served(**{file.replace(".", "__"): sources[file].replace(old, new)}))


def test_a_description_whose_member_botocore_types_otherwise_is_refused():
    model = json.loads(json.dumps(MODEL))
    model["shapes"]["TableDescription"]["members"]["SSEDescription"]["shape"] = "String"
    with pytest.raises(ValueError, match=re.escape("is no SSEDescription")):
        f.build(served(), model, "botocore test")
