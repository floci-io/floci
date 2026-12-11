#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/s3control-tag-condition-keys.json from AWS's Service Reference.

S3 and S3 Control authorization give an action `s3:ResourceAccount`, from the resolved owner of the resource rather
than from a request member, when the action takes it. `actions` holds every `s3` action that takes the key, for the
action or for a resource type it acts on, as AWS's Service Reference for `s3` gives them:

    https://servicereference.us-east-1.amazonaws.com/v1/s3/s3.json

The tags an S3 Control request carries, as `aws:RequestTag/<key>` and `aws:TagKeys`, are read from the tag-on-create
table `regen_iam_tag_on_create.py` generates, as every service's are.

The Service Reference is live rather than a pinned dependency:
- `--check` is offline: the vendored file must be well formed.
- `--verify` is online and stdlib-only: `actions` must be exactly what the reference gives.

Run from anywhere in the repo:
    python3 tools/aws/regen_s3control_tag_condition_keys.py           # rewrite the vendored file in place
    python3 tools/aws/regen_s3control_tag_condition_keys.py --check   # offline: the file is well formed
    python3 tools/aws/regen_s3control_tag_condition_keys.py --verify  # online: actions match AWS
    python3 tools/aws/regen_s3control_tag_condition_keys.py --source <s3.json>  # read a saved reference
"""

from __future__ import annotations

import argparse
import json
import sys
import urllib.request
from pathlib import Path

from regen_iam_tag_on_create import _condition_keys, _resource_keys

OUTPUT = Path(__file__).resolve().parents[2] / "src/main/resources/aws/s3control-tag-condition-keys.json"
URL = "https://servicereference.us-east-1.amazonaws.com/v1/s3/s3.json"
NAMESPACE = "s3"
RESOURCE_ACCOUNT = "s3:ResourceAccount"


def action_keys(reference: dict) -> dict[str, list[str]]:
    """Every action that takes the resource-account key, with the key."""
    resource_keys = _resource_keys([reference])
    found = {}
    for action in sorted(reference["Actions"], key=lambda entry: entry["Name"]):
        if RESOURCE_ACCOUNT in _condition_keys(NAMESPACE, action, resource_keys):
            found[f"{NAMESPACE}:{action['Name']}"] = [RESOURCE_ACCOUNT]
    return found


def render(document: dict) -> str:
    return json.dumps(document, indent=2) + "\n"


def validate(document: dict) -> list[str]:
    """Problems that make the vendored file unusable, rather than merely out of date."""
    actions = document.get("actions")
    if not isinstance(actions, dict) or not actions:
        return ["actions is missing or empty"]
    return [f"{action} lists a key other than {RESOURCE_ACCOUNT}" for action, keys in actions.items()
            if keys != [RESOURCE_ACCOUNT]]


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
        if args.verify and document["actions"] != action_keys(_reference(args.source)):
            problems.append("actions differ from the AWS Service Reference")
        for problem in problems:
            print(f"{OUTPUT.name}: {problem}", file=sys.stderr)
        return 1 if problems else 0

    document = {"_source": {"generator": "tools/aws/regen_s3control_tag_condition_keys.py", "reference": URL,
                            "note": "make s3control-tag-condition-keys-verify checks actions against AWS."},
                "actions": action_keys(_reference(args.source))}
    problems = validate(document)
    if problems:
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        return 1
    OUTPUT.write_text(render(document), encoding="utf-8")
    print(f"wrote {OUTPUT.name} from {URL}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
