#!/usr/bin/env python3
"""Vendor the EventBridge V2 event source and PutEvents requests' constraints for RequestConstraintCheck.

The shapes the model marks `sensitive` keep that mark, so a violation does not quote their value.
The order of every enum's values and of every structure's members is the order AWS answers in,
which the model does not give.
"""
from __future__ import annotations

from pathlib import Path

import request_shapes

MODEL = Path("eventbridgev2/2025-05-15")
OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/eventbridgev2-request-shapes.json"

OPERATIONS = ("CreateEventSource", "DeleteEventSource", "DeleteResourcePolicy", "DescribeEventSource",
              "GetResourcePolicy", "ListEventSources", "ListResourcePolicies", "ListTagsForResource", "PutEvents",
              "PutRawEvents", "PutResourcePolicy", "RevokeResource", "RotateWebhookCredentials",
              "TagResource", "UntagResource", "UpdateEventBus", "UpdateEventSource")

# The order AWS lists the values of a violated enum in. It follows no rule, so each is measured.
ENUM_ORDER = {
    "WebhookHmacAlgorithm": ["SHA1", "SHA256"],
    "WebhookHmacEncoding": ["BASE64", "HEX"],
    "WebhookSignedMessageComposition": ["TIMESTAMP_DOT_BODY", "BODY", "MESSAGE_ID_DOT_TIMESTAMP_DOT_BODY"],
    "WebhookSecretEncoding": ["RAW", "BASE64"],
    "WebhookDeduplicationType": ["CONTENT_BASED"],
    "DeduplicationType": ["CONTENT_BASED"],
    "LogLevel": ["ERROR", "INFO", "OFF"],
    "IncludePayload": ["ON_ERROR_ONLY", "FULL"],
}

# The one structure AWS walks out of hash order, as measured.
MEMBER_ORDER = {
    "ListEventSourcesRequest": ["MaxResults", "NextToken", "NamePrefix", "EventBusArn"],
}


def prepare(model: dict) -> dict:
    """The model with each vendored enum's values and each structure's members in the order AWS answers in."""
    request_shapes.drop_timestamp_members(model)
    # AWS quotes the metadata map in full in a violation, though the model marks its values sensitive.
    model["shapes"].get("EventMetadataValue", {}).pop("sensitive", None)
    request_shapes.order_enum_values(model, ENUM_ORDER, request_shapes.reachable(model, OPERATIONS))
    request_shapes.order_members_as_hash_map(model, MEMBER_ORDER)
    return model


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, sensitive=True,
                               prepare=prepare)


if __name__ == "__main__":
    raise SystemExit(main())
