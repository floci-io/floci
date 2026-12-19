#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/s3-bucket-policy-actions.json from AWS's Service Reference.

S3 PutBucketPolicy accepts an action only when it is an `s3` action that acts on a bucket or an object: every other
action, an S3 one of the account (`s3:ListAllMyBuckets`), of an access point, a job or a Storage Lens configuration,
or one of another namespace (`sqs:SendMessage`, `s3express:CreateSession`), is `Policy has invalid action`, as are
an undefined name and a wildcard that matches none of them. `actions` holds every `s3` action whose resource types
include `bucket` or `object`, as AWS's Service Reference for `s3` gives them:

    https://servicereference.us-east-1.amazonaws.com/v1/s3/s3.json

The cases that pin the rule are recorded in src/test/resources/resource-policy/s3-put-bucket-policy-aws.json.

The Service Reference is live rather than a pinned dependency:
- `--check` is offline: the vendored file must be well formed.
- `--verify` is online and stdlib-only: `actions` must be exactly what the reference gives.

Run from anywhere in the repo:
    python3 tools/aws/regen_s3_bucket_policy_actions.py           # rewrite the vendored file in place
    python3 tools/aws/regen_s3_bucket_policy_actions.py --check   # offline: the file is well formed
    python3 tools/aws/regen_s3_bucket_policy_actions.py --verify  # online: actions match AWS
    python3 tools/aws/regen_s3_bucket_policy_actions.py --source <s3.json>  # read a saved reference
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import urllib.request
from pathlib import Path

OUTPUT = Path(__file__).resolve().parents[2] / "src/main/resources/aws/s3-bucket-policy-actions.json"
URL = "https://servicereference.us-east-1.amazonaws.com/v1/s3/s3.json"
NAMESPACE = "s3"
BUCKET_RESOURCE_TYPES = {"bucket", "object"}
ACTION = re.compile(r"s3:[A-Za-z0-9]+")


def bucket_actions(reference: dict) -> list[str]:
    """Every action of the reference that acts on a bucket or an object, sorted."""
    return sorted(f"{NAMESPACE}:{action['Name']}" for action in reference["Actions"]
                  if BUCKET_RESOURCE_TYPES & {resource["Name"] for resource in action.get("Resources", [])})


def render(document: dict) -> str:
    return json.dumps(document, indent=2) + "\n"


def validate(document: dict) -> list[str]:
    """Problems that make the vendored file unusable, rather than merely out of date."""
    actions = document.get("actions")
    if not isinstance(actions, list) or not actions:
        return ["actions is missing or empty"]
    problems = [f"{action!r} is not an s3 action name" for action in actions
                if not isinstance(action, str) or not ACTION.fullmatch(action)]
    if not problems and actions != sorted(set(actions)):
        problems.append("actions are not sorted and unique")
    return problems


def _reference(source: Path | None) -> dict:
    if source is not None:
        return json.loads(source.read_text(encoding="utf-8"))
    request = urllib.request.Request(URL, headers={"Accept": "application/json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="offline: the vendored file must be well formed")
    parser.add_argument("--verify", action="store_true", help="online: actions must match the Service Reference")
    parser.add_argument("--source", type=Path, help="a saved s3.json Service Reference document")
    args = parser.parse_args(argv)

    if args.check or args.verify:
        document = json.loads(OUTPUT.read_text(encoding="utf-8"))
        problems = validate(document)
        if args.verify and document.get("actions") != bucket_actions(_reference(args.source)):
            problems.append("actions differ from the AWS Service Reference: run tools/aws/regen_s3_bucket_policy_actions.py")
        for problem in problems:
            print(f"{OUTPUT.name}: {problem}", file=sys.stderr)
        return 1 if problems else 0

    document = {"_source": {"generator": "tools/aws/regen_s3_bucket_policy_actions.py", "reference": URL,
                            "note": "make s3-bucket-policy-actions-verify checks actions against AWS."},
                "actions": bucket_actions(_reference(args.source))}
    problems = validate(document)
    if problems:
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        return 1
    OUTPUT.write_text(render(document), encoding="utf-8")
    print(f"wrote {OUTPUT.name} from {URL}: {len(document['actions'])} actions")
    return 0


if __name__ == "__main__":
    sys.exit(main())
