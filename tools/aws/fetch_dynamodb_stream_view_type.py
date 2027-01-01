#!/usr/bin/env python3
"""Vendor what AWS says of changing a DynamoDB stream's StreamViewType into
tools/aws/sources/dynamodb-stream-view-type.json, which DynamoDbStreamService follows.

The developer guide says a stream's view type is never edited:

    It is not possible to edit a StreamViewType once a stream has been setup. If you need to make changes to a stream
    after it has been setup, you must disable the current stream and create a new one.

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Streams.html

and the CloudFormation reference what a stack update that changes the property does:

    When you modify the StreamViewType property, DynamoDB creates a new stream and retains the old stream's resource
    policy. The old stream and its resource policy are deleted after the 24-hour retention period.

    https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-dynamodb-table-streamspecification.html

A global table (AWS::DynamoDB::GlobalTable, CDK's TableV2) has its own page, which says when the property can change:

    You can only modify this value for a AWS::DynamoDB::GlobalTable resource configured for multi-Region eventual
    consistency (MREC, the default) if that resource contains only one entry in Replicas.

    https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-dynamodb-globaltable-streamspecification.html

This script copies those sentences as they stand. A page without them is refused, so a reworded rule fails rather than
leaving the code following one AWS no longer states.

Run from anywhere in the repo:
    python3 tools/aws/fetch_dynamodb_stream_view_type.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_dynamodb_stream_view_type.py --verify  # online: the pages still say what the file does
"""
from __future__ import annotations

import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from vendored_sources import fetch_url, sentences_from

GUIDE = "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Streams.html"
TEMPLATE_REFERENCE = ("https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
                      "aws-properties-dynamodb-table-streamspecification.html")
GLOBAL_TABLE_REFERENCE = ("https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/"
                          "aws-properties-dynamodb-globaltable-streamspecification.html")
SOURCES = (GUIDE, TEMPLATE_REFERENCE, GLOBAL_TABLE_REFERENCE)
OUTPUT = vendored_sources.REPO_ROOT / "tools/aws/sources/dynamodb-stream-view-type.json"
FIELDS = ("edit", "templateChange", "globalTableChange")
# The first sentence of each rule; the ones after it complete the rule.
EDIT = "It is not possible to edit a StreamViewType once a stream has been setup."
TEMPLATE_CHANGE = "When you modify the StreamViewType property, DynamoDB creates a new stream"
GLOBAL_TABLE_CHANGE = "You can only modify this value for a AWS::DynamoDB::GlobalTable resource"


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": str(Path(__file__).resolve().relative_to(vendored_sources.REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What a stream allows of its view type, and what a stack update that changes it does, copied as "
                    "the pages say it.",
        },
        "edit": sentences_from(fetch(GUIDE), GUIDE, EDIT, 2),
        "templateChange": sentences_from(fetch(TEMPLATE_REFERENCE), TEMPLATE_REFERENCE, TEMPLATE_CHANGE, 2),
        "globalTableChange": sentences_from(fetch(GLOBAL_TABLE_REFERENCE), GLOBAL_TABLE_REFERENCE,
                                            GLOBAL_TABLE_CHANGE, 3),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the DynamoDB developer guide and the CloudFormation reference", None,
                                lambda built: f"{sum(len(built[field]['sentences']) for field in FIELDS)} sentences")


if __name__ == "__main__":
    sys.exit(main())
