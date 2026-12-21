#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/s3control-tag-condition-keys.json from AWS's Service Reference and the S3 user
guide.

S3 and S3 Control authorization give an action each S3 key the S3 user guide equates with a global key, the value
the global key holds, rather than a request member's, and `s3:ExistingObjectTag/<key>`, from the tags of the object
version the request targets, when the action takes the key. `equatedKeys` gives each such S3 key with its global
key, as `fetch_s3_equated_condition_keys.py` vendors the guide's sentences ("You can use either the
aws:ResourceAccount or s3:ResourceAccount condition key"). `actions` holds every `s3` action that takes one of the
keys, with the keys it takes, for the action or for a resource type it acts on, as AWS's Service Reference for `s3`
gives them:

    https://servicereference.us-east-1.amazonaws.com/v1/s3/s3.json

The tags an S3 Control request carries, as `aws:RequestTag/<key>` and `aws:TagKeys`, are read from the tag-on-create
table `regen_iam_tag_on_create.py` generates, as every service's are.

The Service Reference is live rather than a pinned dependency:
- `--check` is offline: the vendored file must be well formed, and `equatedKeys` exactly what the vendored guide
  sentences give.
- `--verify` is online and stdlib-only: `actions` must be exactly what the reference gives, and the vendored
  sentences what the guide's pages say.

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

import fetch_s3_equated_condition_keys
from regen_iam_tag_on_create import _condition_keys, _resource_keys

OUTPUT = Path(__file__).resolve().parents[2] / "src/main/resources/aws/s3control-tag-condition-keys.json"
URL = "https://servicereference.us-east-1.amazonaws.com/v1/s3/s3.json"
NAMESPACE = "s3"
EXISTING_OBJECT_TAG = "s3:ExistingObjectTag/<key>"


def equated_keys(source: dict | None = None) -> dict[str, str]:
    """Each key of the namespace the vendored S3 user guide sentences equate with a global key, with that key."""
    if source is None:
        source = json.loads(fetch_s3_equated_condition_keys.OUTPUT.read_text(encoding="utf-8"))
    return {entry["key"]: entry["equals"] for entry in source["keys"]
            if entry["key"].split(":", 1)[0] == NAMESPACE}


def keys_of(equated: dict[str, str]) -> tuple[str, ...]:
    """The keys the table gives the actions of: the equated ones, then the existing-object-tag key."""
    return (*sorted(equated), EXISTING_OBJECT_TAG)


def action_keys(reference: dict, equated: dict[str, str] | None = None) -> dict[str, list[str]]:
    """Every action that takes an equated key or the existing-object-tag key, with the keys it takes."""
    keys = keys_of(equated_keys() if equated is None else equated)
    resource_keys = _resource_keys([reference])
    found = {}
    for action in sorted(reference["Actions"], key=lambda entry: entry["Name"]):
        taken = _condition_keys(NAMESPACE, action, resource_keys)
        listed = [key for key in keys if key in taken]
        if listed:
            found[f"{NAMESPACE}:{action['Name']}"] = listed
    return found


def render(document: dict) -> str:
    return json.dumps(document, indent=2) + "\n"


def validate(document: dict) -> list[str]:
    """Problems that make the vendored file unusable, rather than merely out of date."""
    actions, equated = document.get("actions"), document.get("equatedKeys")
    if not isinstance(actions, dict) or not actions:
        return ["actions is missing or empty"]
    if not isinstance(equated, dict) or not equated or not all(
            isinstance(key, str) and key.split(":", 1)[0] == NAMESPACE and isinstance(equals, str)
            and equals.startswith(fetch_s3_equated_condition_keys.GLOBAL_PREFIX) for key, equals in equated.items()):
        return ["equatedKeys is no map from each S3 key to the global key it equals"]
    keys = keys_of(equated)
    return [f"{action} lists a key other than {' or '.join(keys)}" for action, listed in actions.items()
            if not listed or listed != [key for key in keys if key in listed]]


def verify_sentences() -> list[str]:
    """Where the vendored guide sentences no longer say what the pages do, as the fetcher's own `--verify` finds it:
    online."""
    try:
        pages = fetch_s3_equated_condition_keys.read_pages()
    except OSError as e:
        return [f"could not read the S3 user guide ({e})"]
    return fetch_s3_equated_condition_keys.problems(pages)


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
        if document.get("equatedKeys") != equated_keys():
            problems.append(f"equatedKeys differ from {fetch_s3_equated_condition_keys.OUTPUT.name}")
        if args.verify and document["actions"] != action_keys(_reference(args.source)):
            problems.append("actions differ from the AWS Service Reference")
        if args.verify:
            problems += verify_sentences()
        for problem in problems:
            print(f"{OUTPUT.name}: {problem}", file=sys.stderr)
        return 1 if problems else 0

    sentences = fetch_s3_equated_condition_keys.OUTPUT.relative_to(fetch_s3_equated_condition_keys.REPO_ROOT)
    document = {"_source": {"generator": "tools/aws/regen_s3control_tag_condition_keys.py", "reference": URL,
                            "sentences": str(sentences),
                            "note": "make s3control-tag-condition-keys-verify checks actions against AWS."},
                "equatedKeys": equated_keys(), "actions": action_keys(_reference(args.source))}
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
