#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/cloudtrail-read-only-operations.json, whether CloudTrail records each of its own
API operations read-only, from botocore's CloudTrail model and AWS's CloudTrail service reference.

CloudTrail "considers an action read-only if it does not have any mutating effect on a resource"
(https://docs.aws.amazon.com/IAM/latest/UserGuide/cloudtrail-integration.html), so an operation is read-only when none
of the CloudTrail actions the service reference authorizes it with has a mutating access level, as
regen_cloudtrail_s3_data_events.py reads S3's. The operation's name does not say it: `SearchSampleQueries` changes
nothing, and `StartQuery` is a write.

The service reference is live rather than a pinned dependency, so `--check` is offline and reads the operations against
botocore, and `--verify` reads each flag against the reference.

The model is botocore's `cloudtrail/2013-11-01/` (Apache-2.0, https://github.com/boto/botocore), located, in order, at
`--botocore-data`, the `local/aws/botocore` checkout, then the installed `botocore` package, which `requirements.txt`
pins.

Run from anywhere in the repo:
    python3 tools/aws/regen_cloudtrail_read_only_operations.py            # rewrite the vendored file (online)
    python3 tools/aws/regen_cloudtrail_read_only_operations.py --check    # offline: the operations are botocore's
    python3 tools/aws/regen_cloudtrail_read_only_operations.py --verify   # online: the flags are still the reference's
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from regen_cloudtrail_s3_data_events import fetch_reference, read_only
from regen_partitions import resolve_botocore_data
from request_shapes import REPO_ROOT, generator_name, load_model, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/cloudtrail-read-only-operations.json"
MODEL = Path("cloudtrail/2013-11-01")
SERVICE = "cloudtrail"
REFERENCE_URL = "https://servicereference.us-east-1.amazonaws.com/v1/cloudtrail/cloudtrail.json"


def build(model: dict, reference: dict, provenance: str, generator: str) -> dict:
    return {
        "_source": {
            "botocore": provenance,
            "reference": REFERENCE_URL,
            "generator": generator,
            "note": "Each CloudTrail API operation, with whether CloudTrail records it read-only.",
        },
        "readOnly": read_only(reference, sorted(model["operations"]), SERVICE),
    }


def check(vendored: dict, model: dict) -> list[str]:
    """Offline: the vendored operations are botocore's, each with a flag."""
    flags = vendored.get("readOnly")
    if not isinstance(flags, dict):
        return ["the file carries no readOnly object"]
    problems = []
    if list(flags) != sorted(model["operations"]):
        problems.append("the operations differ from botocore's, or are not sorted")
    problems += [f"{operation} carries no readOnly flag" for operation, flag in flags.items()
                 if not isinstance(flag, bool)]
    return problems


def verify(vendored: dict, reference: dict) -> list[str]:
    """Online: each operation's flag is still what the service reference gives."""
    flags = vendored["readOnly"]
    upstream = read_only(reference, list(flags), SERVICE)
    return [f"{operation} is vendored readOnly {flag}, the service reference gives {upstream[operation]}"
            for operation, flag in flags.items() if flag != upstream[operation]]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the operations are botocore's")
    parser.add_argument("--verify", action="store_true", help="online: each flag is still what the reference gives")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--reference", type=Path, help="read the CloudTrail service reference from this file")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    data, provenance = resolve_botocore_data(args.botocore_data)
    try:
        model = load_model(data, MODEL)
        if args.check or args.verify:
            vendored = json.loads(args.output.read_text(encoding="utf-8"))
            problems = (check(vendored, model) if args.check
                        else verify(vendored, fetch_reference(args.reference, REFERENCE_URL)))
        else:
            document = build(model, fetch_reference(args.reference, REFERENCE_URL), provenance,
                             generator_name(__file__))
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.check or args.verify:
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        if problems:
            print(f"error: {args.output} no longer matches; run make cloudtrail-read-only-operations-sync",
                  file=sys.stderr)
            return 1
        print(f"{args.output.name}: {len(vendored['readOnly'])} operations "
              f"match {'botocore' if args.check else 'the CloudTrail service reference'}")
        return 0
    args.output.write_text(render(document), encoding="utf-8")
    print(f"wrote {args.output} ({len(document['readOnly'])} operations) from {provenance} and {REFERENCE_URL}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
