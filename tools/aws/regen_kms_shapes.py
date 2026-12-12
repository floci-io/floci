#!/usr/bin/env python3
"""Vendor KMS request shapes from botocore's Apache-2.0 service model.

`KmsRequestShapes` reads, for each operation, the members its input takes and the ones it requires, as the model
states them: the operations taking `DryRun`, and the key identifier members each requires. Beside the shapes this
adds `keyIdentifiers`: the shape of a KMS key identifier, and the members KMS refuses an alias in, each a member
whose documentation names the key by "key ID or key ARN" alone:

    Specify the key ID or key ARN of the KMS key.

    To specify a KMS key, use its key ID or key ARN. Alias names are not supported.

where a member KMS takes an alias in names it by "key ID, key ARN, alias name, or alias ARN". Only an operation the
model gives `InvalidArnException`, which KMS answers such a request with, has its members kept: `CreateAlias` and
`UpdateAlias` name their `TargetKeyId` the same way but give no such error, so neither is read.

Run from anywhere in the repo:
    python3 tools/aws/regen_kms_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_kms_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

import request_shapes
from request_shapes import REPO_ROOT

OUTPUT = REPO_ROOT / "src/main/resources/aws/kms-request-shapes.json"
MODEL = Path("kms/2014-11-01")
# A member naming the KMS key by its key ID or key ARN, no alias: "Specify the key ID or key ARN of the KMS key",
# "use its key ID or key ARN".
KEY_ONLY_RE = re.compile(r"\b(?:[Ss]pecify the|use its) key ID or key ARN\b")
# The error KMS answers an alias with where the member takes none.
ALIAS_REFUSAL = "InvalidArnException"


def key_identifiers(model: dict, document: dict) -> None:
    """Adds `keyIdentifiers` to `document`: the one shape of every member naming the KMS key by its key ID or key
    ARN alone, and those members by operation, of each operation the model gives `ALIAS_REFUSAL`. Refused when no
    member names it so, or when two such members are of different shapes."""
    shapes = model["shapes"]
    refused: dict[str, list[str]] = {}
    kinds: set[str] = set()
    for name, operation in sorted(model["operations"].items()):
        if "input" not in operation:
            continue
        errors = {error["shape"] for error in operation.get("errors", [])}
        for member, spec in shapes[operation["input"]["shape"]].get("members", {}).items():
            words = " ".join(re.sub(r"<[^>]+>", " ", spec.get("documentation", "")).split())
            if KEY_ONLY_RE.search(words) is None:
                continue
            kinds.add(spec["shape"])
            if ALIAS_REFUSAL in errors:
                refused.setdefault(name, []).append(member)
    if not refused:
        raise ValueError("botocore's KMS model names no member's key by its key ID or key ARN alone: its wording "
                         "changed")
    if len(kinds) != 1:
        raise ValueError(f"the members botocore names a KMS key in by its key ID or key ARN alone are of shapes "
                         f"{', '.join(sorted(kinds))}, not one")
    document["keyIdentifiers"] = {"shape": kinds.pop(), "aliasRefused": refused}


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__,
                               required=True, extend=key_identifiers)


if __name__ == "__main__":
    sys.exit(main())
