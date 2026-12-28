#!/usr/bin/env python3
"""Vendor the Network Firewall paging constraints from botocore's Apache-2.0 service model.

`NetworkFirewallRequestShapes` checks a tag listing's `MaxResults` and `NextToken` through the shared
`RequestConstraintCheck` against the vendored file: the page size's range and the token's lengths, as
the model states them, so the operation refuses an out-of-range value the way AWS's validation layer
does rather than the way the service words its own refusals.

The operations on resource policies, metadata, summaries and a firewall's encryption are vendored with every member.

For the tag listing, two readings are made here rather than left to the walk, and the file keeps nothing of either:

  * `ResourceArn` is dropped, because whether the ARN names a taggable resource of this account is the
    service's question, answered with `InvalidRequestException` as `NetworkFirewallIntegrationTest`
    holds it to, while the model only knows the ARN's shape.

  * `PaginationToken` keeps its `min` and `max` and loses its `pattern`. The model admits the standard
    base64 alphabet - digits, letters, colon, slash, plus, equals - while `Pagination` mints the
    base64url form of a cursor, whose `-` and `_` that alphabet excludes and whose encoder the pager
    does not expose. The cursor carries the tag key, which the model itself leaves unrestricted
    (`TagKey` is `^.*$`), so a key as ordinary as `ab~` has the listing mint `...YWJ-IzE`; over random
    printable-ASCII keys of one to twenty-four characters about one token in nine falls outside the
    modeled alphabet, so the pattern would refuse the caller's own next page. No other vendored listing
    has that conflict: the tokens of `kinesis`, `eventbridgev2`, `athena`, `ecr`, `config`,
    `logs-delivery`, `redshift-serverless` and `payment-cryptography` are modeled without an alphabet,
    and the two that declare one - `resource-groups` and `kinesisvideo` - mint cursors inside it,
    Resource Groups by paging in its own service and base64-encoding an opaque id with the standard
    encoder (`ResourceGroupsService.java:211`) rather than through `Pagination`.

Run from anywhere in the repo:
    python3 tools/aws/regen_network_firewall_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_network_firewall_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes
from request_shapes import REPO_ROOT

OUTPUT = REPO_ROOT / "src/main/resources/aws/network-firewall-request-shapes.json"
MODEL = Path("network-firewall/2020-11-12")
OPERATIONS = (
    "DeleteResourcePolicy",
    "DescribeFirewallMetadata",
    "DescribeResourcePolicy",
    "DescribeRuleGroupMetadata",
    "DescribeRuleGroupSummary",
    "ListTagsForResource",
    "PutResourcePolicy",
    "UpdateFirewallEncryptionConfiguration",
)

# The member of each operation that the service answers for itself, and so is not vendored.
MEMBERS_BY_HAND = {"ListTagsForResource": ("ResourceArn",)}

# The pattern the model declares for PaginationToken, matched rather than trusted so that a botocore
# bump naming another one stops here instead of quietly widening what the emulator refuses.
TOKEN_PATTERN = r"[0-9A-Za-z:\/+=]+$"


def members_by_hand(model: dict) -> dict:
    """`model` with each operation reduced to the members the walk reads."""
    shapes = dict(model["shapes"])
    for operation, dropped in MEMBERS_BY_HAND.items():
        name = model["operations"][operation]["input"]["shape"]
        request = shapes[name]
        kept = {k: v for k, v in request["members"].items() if k not in dropped}
        required = [r for r in request.get("required", ()) if r not in dropped]
        shapes[name] = {**request, "members": kept}
        if required:
            shapes[name]["required"] = required
        else:
            shapes[name].pop("required", None)
    return {**model, "shapes": shapes}


def token_bounds_only(model: dict) -> dict:
    """`model` with `PaginationToken` held to its lengths, its alphabet left to the pager."""
    shapes = dict(model["shapes"])
    token = shapes.get("PaginationToken")
    if token is None or token.get("pattern") != TOKEN_PATTERN:
        raise SystemExit(f"PaginationToken declares {None if token is None else token.get('pattern')}, "
                         f"not {TOKEN_PATTERN}: the capture is stale, read the model again")
    shapes["PaginationToken"] = {k: v for k, v in token.items() if k != "pattern"}
    return {**model, "shapes": shapes}


def prepare(model: dict) -> dict:
    """The two readings, in the order they apply."""
    return token_bounds_only(members_by_hand(model))


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS, prepare=prepare)


if __name__ == "__main__":
    sys.exit(main())
