#!/usr/bin/env python3
"""Tests for fetch_dynamodb_cross_account_operations.py, on pages in the layout of the Amazon DynamoDB Developer
Guide."""
from __future__ import annotations

import pytest

import fetch_dynamodb_cross_account_operations as f

REFERENCE = "https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/"
GRANTS = ("The table name parameter in the DynamoDB data plane and control plane APIs accept complete Amazon Resource "
          "Name (ARN) of the table to support cross-account operations. If you only provide the table name parameter "
          "instead of a complete ARN, the API operation will be performed on the table in the account to which the "
          "requestor belongs.")
CROSS_ACCOUNT = f'''# Cross-account access with resource-based policies in DynamoDB

{GRANTS} For an example of a policy that uses cross-account access, see [Resource-based policy for cross-account \
access](rbac-examples.md#rbac-examples-cross-account).
'''
QUOTE = ("The DynamoDB data plane and control plane APIs that support cross-account access also support table name "
         "overloading, which lets you specify the table ARN instead of the table name.")


def row(operation: str, policy: str = "Yes", cross: str = "Yes", streams: bool = False) -> str:
    prefix = "streams_" if streams else ""
    return f"|  [{operation}]({REFERENCE}API_{prefix}{operation}.html)  | {policy} | {cross} | "


def table(first: str, *rows: str) -> str:
    return "\n".join([f"| {first} | Resource-based policy support | Cross-account support | ",
                      "| --- | --- | --- | ", *rows])


OPERATIONS = f'''# DynamoDB API operations supported by resource-based policies

{QUOTE}

+ [Data plane API operations](#rbac-data-plane-actions)

## Data plane API operations
<a name="rbac-data-plane-actions"></a>

The following table lists the API-level support provided by data plane API operations.


{table("Data Plane - Tables/indexes APIs", row("GetItem"), row("PutItem"))}

## Control plane API operations
<a name="rbac-control-plane-actions"></a>


{table("Control Plane - Tables APIs", row("CreateTable", "No", "No"), row("DescribeTable"))}

## DynamoDB Streams API operations
<a name="rbac-ds-actions"></a>


{table("DynamoDB Streams APIs", row("DescribeStream", streams=True))}
'''
EXAMPLES = '''# Resource-based policy examples

```
{
    "Version": "2012-10-17",
    "Statement": [
        {
            "Effect": "Allow",
            "Principal": {"AWS": "arn:aws:iam::111122223333:role/DynamoDBCrossAccount"},
            "Action": ["dynamodb:GetItem", "dynamodb:BatchGetItem"],
            "Resource": "arn:aws:dynamodb:us-west-2:123456789012:table/users"
        }
    ]
}
```
'''


def fetch(cross_account: str = CROSS_ACCOUNT, operations: str = OPERATIONS, examples: str = EXAMPLES):
    return {f.CROSS_ACCOUNT: cross_account, f.OPERATIONS: operations, f.EXAMPLES: examples}.__getitem__


def test_every_row_of_every_table_is_read_with_its_section():
    built = f.build(fetch())
    assert built["grants"] == GRANTS
    assert built["quote"] == QUOTE
    assert built["namespace"] == "dynamodb"
    assert built["rows"] == [
        {"section": "Data plane API operations", "operation": "GetItem", "resourcePolicy": True, "crossAccount": True},
        {"section": "Data plane API operations", "operation": "PutItem", "resourcePolicy": True, "crossAccount": True},
        {"section": "Control plane API operations", "operation": "CreateTable", "resourcePolicy": False,
         "crossAccount": False},
        {"section": "Control plane API operations", "operation": "DescribeTable", "resourcePolicy": True,
         "crossAccount": True},
        {"section": "DynamoDB Streams API operations", "operation": "DescribeStream", "resourcePolicy": True,
         "crossAccount": True},
    ]
    assert built["operations"] == ["DescribeStream", "DescribeTable", "GetItem", "PutItem"]
    assert built["sameAccountOperations"] == ["CreateTable"]
    assert built["_source"]["pages"] == [f.CROSS_ACCOUNT, f.OPERATIONS, f.EXAMPLES]


def test_a_section_without_a_table_is_passed_over():
    page = OPERATIONS.replace("## DynamoDB Streams API operations",
                              "## Related topics\n\nSee the guide.\n\n## DynamoDB Streams API operations")
    assert f.build(fetch(operations=page))["operations"] == ["DescribeStream", "DescribeTable", "GetItem", "PutItem"]


@pytest.mark.parametrize("changed, refusal", [
    (lambda pages: {**pages, "cross": pages["cross"].replace("to support cross-account", "for")},
     "no longer says a table ARN names another account's table"),
    (lambda pages: {**pages, "operations": pages["operations"].replace(QUOTE, "Some operations take an ARN.")},
     "no longer says which operations take another account's table ARN"),
    (lambda pages: {**pages, "operations": pages["operations"].replace("| Cross-account support |", "| Notes |")},
     "of other columns"),
    (lambda pages: {**pages, "operations": pages["operations"].replace("| --- | --- | --- | \n", "", 1)},
     "of other columns"),
    (lambda pages: {**pages, "operations": pages["operations"].replace(row("PutItem"), row("PutItem", "Yes", "Partly"))},
     "no operation answered Yes or No"),
    (lambda pages: {**pages, "operations": pages["operations"].replace(row("PutItem"), "| PutItem | Yes | Yes | ")},
     "no operation answered Yes or No"),
    (lambda pages: {**pages, "operations": pages["operations"].replace(row("PutItem"), row("GetItem"))},
     "in two rows"),
    (lambda pages: {**pages, "operations": QUOTE},
     "has no table of operations"),
    (lambda pages: {**pages, "examples": pages["examples"].replace('"dynamodb:BatchGetItem"', '"s3:GetObject"')},
     "not actions of one namespace"),
    (lambda pages: {**pages, "examples": "# Examples\n"},
     "not actions of one namespace"),
])
def test_a_page_of_another_layout_is_refused(changed, refusal):
    pages = changed({"cross": CROSS_ACCOUNT, "operations": OPERATIONS, "examples": EXAMPLES})
    with pytest.raises(ValueError, match=refusal):
        f.build(fetch(pages["cross"], pages["operations"], pages["examples"]))


def test_stale_compares_everything_but_the_date():
    pages = {f.CROSS_ACCOUNT: CROSS_ACCOUNT, f.OPERATIONS: OPERATIONS, f.EXAMPLES: EXAMPLES}
    vendored = f.build(fetch())
    assert not f.stale(vendored, pages)
    assert f.stale({**vendored, "operations": ["GetItem"]}, pages)
    assert f.stale(vendored, {**pages, f.OPERATIONS: OPERATIONS.replace(row("GetItem"), row("GetItem", "Yes", "No"))})
