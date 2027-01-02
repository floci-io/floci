#!/usr/bin/env python3
"""Tests for fetch_kinesis_cross_account_actions.py, on a page in the layout of the Amazon Kinesis Data Streams
Developer Guide."""
from __future__ import annotations

import json

import pytest

import fetch_kinesis_cross_account_actions as f

API = "https://docs.aws.amazon.com/kinesis/latest/APIReference/"
PAGE = f'''# Controlling access to Amazon Kinesis Data Streams resources using IAM

## Permissions by consumption path

| Consumption path | Actions to grant | Resource | Where documented |
| --- | --- | --- | --- |
| Shared-throughput stream consumers | `kinesis:GetShardIterator`, `kinesis:GetRecords` | The stream | Examples |

## Example policies for Kinesis Data Streams

```
{{
    "Statement": [{{"Effect": "Allow", "Action": ["kinesis:Get*", "kinesis:ListStreams"], "Resource": "*"}}]
}}
```

## Share your data stream with another account

### Enable cross-account access
<a name="sharing-data-streams-enabling"></a>

To enable cross-account access, you can specify an entire account or IAM entities in another account as the principal.

Kinesis Data Streams actions that can be shared:


| Action | Level of access |
| --- | --- |
| [DescribeStreamConsumer]({API}API_DescribeStreamConsumer.html) | Consumer |
| [GetRecords]({API}API_GetRecords.html) | Data stream |
| [PutRecord]({API}API_PutRecord.html) | Data stream |

Following are examples of using a resource-based policy to grant cross-account access to your data stream.

To perform a cross-account action, you must specify the stream ARN for data stream access, the queue ARN for queue \
access, and the consumer ARN for registered consumer access.

### Example resource-based policies for Kinesis data streams
<a name="kinesis-stream-sharing-iam-examples"></a>

#### [ Example 1: Write access to the data stream ]

```
{{
    "Statement": [{{"Effect": "Allow", "Principal": {{"AWS": "Account12345"}},
                   "Action": ["kinesis:PutRecord", "kinesis:PutRecords"],
                   "Resource": "arn:aws:kinesis:us-east-2:123456789012:stream/datastreamABC"}}]
}}
```

#### [ Example 2: Read access to the data stream ]

```
{{
    "Statement": [{{"Effect": "Allow", "Principal": {{"AWS": "Account12345"}}, "Action": "kinesis:GetRecords",
                   "Resource": "arn:aws:kinesis:us-east-2:123456789012:stream/datastreamABC"}}]
}}
```

### Manage the policy for your data stream programmatically

```
{{"Statement": [{{"Action": "{{{{action}}}}"}}]}}
```
'''
GRANTS = ("To perform a cross-account action, you must specify the stream ARN for data stream access, the queue ARN "
          "for queue access, and the consumer ARN for registered consumer access.")


def fetch(page: str = PAGE):
    return lambda url: page


def test_every_row_of_the_table_is_read_with_its_level_of_access():
    built = f.build(fetch())
    assert built["grants"] == GRANTS
    assert built["quote"] == "Kinesis Data Streams actions that can be shared"
    # The consumption-path table before it, and the actions the section's policies name, are none of them.
    assert built["rows"] == [{"action": "DescribeStreamConsumer", "level": "Consumer"},
                             {"action": "GetRecords", "level": "Data stream"},
                             {"action": "PutRecord", "level": "Data stream"}]
    assert built["actions"] == ["DescribeStreamConsumer", "GetRecords", "PutRecord"]
    assert built["namespace"] == "kinesis"
    assert built["_source"]["pages"] == [f.PAGE]


def test_the_namespace_is_read_off_the_sections_policies_alone():
    # The identity policies before the section, and the placeholder after it, name other actions.
    page = PAGE.replace('"kinesis:Get*"', '"Get*"').replace('"{{action}}"', '"other:Action"')
    assert f.build(fetch(page))["namespace"] == "kinesis"


@pytest.mark.parametrize("changed, refusal", [
    (lambda page: page.replace("you must specify the stream ARN", "you specify the stream"), "no longer says a cross"),
    (lambda page: page.replace("actions that can be shared:", "actions that can be shared."), "no longer says which"),
    (lambda page: page.replace("| Action | Level of access |", "| Action | Access |"), "a table of other columns"),
    (lambda page: page.replace("\n\n| Action | Level of access", "\n\nThe table:\n| Action | Level of access"),
     "no table after"),
    (lambda page: page.replace("| Consumer |", "| Queue |"), "has the row"),
    (lambda page: page.replace("API_GetRecords.html", "API_GetShardIterator.html"), "has the row"),
    (lambda page: page.replace("| [PutRecord]", "| `kinesis:PutRecord` [PutRecord]"), "has the row"),
    (lambda page: page.replace(f"| [PutRecord]({API}API_PutRecord.html) | Data stream |\n",
                               f"| [PutRecord]({API}API_PutRecord.html) | Data stream |\n"
                               f"| [GetRecords]({API}API_GetRecords.html) | Data stream |\n"), "in two rows"),
    (lambda page: page.replace("### Example resource-based policies", "### Examples"), "has no section"),
    (lambda page: page.replace('"kinesis:PutRecords"', '"s3:GetObject"'), "not actions of one namespace"),
    (lambda page: page.replace('"kinesis:GetRecords"', '"*"'), "not actions of one namespace"),
])
def test_a_page_worded_or_laid_out_otherwise_is_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(fetch(changed(PAGE)))


def test_a_table_of_no_row_is_refused():
    page = PAGE.replace(f"| [DescribeStreamConsumer]({API}API_DescribeStreamConsumer.html) | Consumer |\n"
                        f"| [GetRecords]({API}API_GetRecords.html) | Data stream |\n"
                        f"| [PutRecord]({API}API_PutRecord.html) | Data stream |\n", "")
    with pytest.raises(ValueError, match="has no action"):
        f.build(fetch(page))


@pytest.mark.parametrize("changed", [
    lambda page: page.replace(f"| [GetRecords]({API}API_GetRecords.html) | Data stream |\n", ""),
    lambda page: page.replace("| [PutRecord]", "| [PutRecords]").replace("API_PutRecord.html", "API_PutRecords.html"),
    lambda page: page.replace('"kinesis:', '"other:'),
])
def test_the_vendored_file_is_stale_once_the_page_says_something_else(changed) -> None:
    built = f.build(fetch())
    assert not f.stale(built, f.fetch_all(fetch()))
    assert f.stale(built, f.fetch_all(fetch(changed(PAGE))))


def test_verify_compares_the_vendored_file_with_a_stub_page(capsys):
    # The stub page lists three actions, the vendored file the guide's own.
    assert f.main(["--verify"], fetch=fetch(PAGE)) == 1
    assert "no longer matches" in capsys.readouterr().err


def test_the_vendored_file_holds_the_guides_table():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["grants"] == GRANTS
    assert vendored["namespace"] == "kinesis"
    assert vendored["actions"] == ["DescribeStreamConsumer", "DescribeStreamSummary", "GetRecords", "GetShardIterator",
                                   "ListShards", "PutRecord", "PutRecords", "SubscribeToShard"]
    assert {row["level"] for row in vendored["rows"]} == {"Consumer", "Data stream"}
