#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/s3control-tag-condition-keys.json from AWS's Service Reference, the S3 user
guide and the pages on how S3 requests are signed.

S3 and S3 Control authorization give an action each S3 key the S3 user guide equates with a global key, the value
the global key holds, rather than a request member's; each S3 key AWS's pages say holds a property of how the request
was signed or sent; and `s3:ExistingObjectTag/<key>`, from the tags of the object version the request targets, when
the action takes the key, as `fetch_s3_object_tag_keys.py` vendors the guide's bullet saying it verifies "that an
existing object tag has the specific tag key and value" (`existingObjectTag`, the key and the start of each tag's key),
and whether a check deciding an object's deletion or overwrite reads it (`onOverwriteOrDelete`), false where the
bullet's note says "you cannot create a policy to grant or deny a user permissions to delete or overwrite an object
based on its existing tags".
`equatedKeys` gives each such S3 key with its global key, as
`fetch_s3_equated_condition_keys.py` vendors the guide's sentences ("You can use either the aws:ResourceAccount or
s3:ResourceAccount condition key"). `signingKeys` gives each signing key with what gives its value, as
`fetch_s3_signing_condition_keys.py` vendors the pages' sentences: `valueFrom`, one of the fetcher's `VALUE_SOURCES`;
`values`, the value each way of signing (`authenticationMethod`) or each signature version (`signatureVersion`) gives
it; `methods`, the ways of signing a request it is given for, where the pages name some; `header`, the header it is
read from, and `signatureVersions`, the versions of the signature it is read for, each with the algorithm it signs
with; `unit`, the unit of a signature's age; and `redactedOnServiceCalls`, where a call a service makes for its caller has it redacted. A way of signing is
named as the fetcher's `METHODS` name it. `actions` holds every `s3` action that takes one of the keys, with the keys
it takes, for the action or for a resource type it acts on, as AWS's Service Reference for `s3` gives them:

    https://servicereference.us-east-1.amazonaws.com/v1/s3/s3.json

The tags an S3 Control request carries, as `aws:RequestTag/<key>` and `aws:TagKeys`, are read from the tag-on-create
table `regen_iam_tag_on_create.py` generates, as every service's are.

The Service Reference is live rather than a pinned dependency:
- `--check` is offline: the vendored file must be well formed, and `equatedKeys` and `signingKeys` exactly what the
  vendored sentences give.
- `--verify` is online and stdlib-only: `actions` must be exactly what the reference gives, and the vendored
  sentences what the pages say.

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
import fetch_s3_object_tag_keys
import fetch_s3_signing_condition_keys
from regen_iam_tag_on_create import _condition_keys, _resource_keys

OUTPUT = Path(__file__).resolve().parents[2] / "src/main/resources/aws/s3control-tag-condition-keys.json"
URL = "https://servicereference.us-east-1.amazonaws.com/v1/s3/s3.json"
NAMESPACE = "s3"

def equated_keys(source: dict | None = None) -> dict[str, str]:
    """Each key of the namespace the vendored S3 user guide sentences equate with a global key, with that key."""
    if source is None:
        source = json.loads(fetch_s3_equated_condition_keys.OUTPUT.read_text(encoding="utf-8"))
    return {entry["key"]: entry["equals"] for entry in source["keys"]
            if entry["key"].split(":", 1)[0] == NAMESPACE}


def signing_keys(source: dict | None = None) -> dict[str, dict]:
    """Each key of the namespace the vendored pages say holds a property of how the request was signed or sent, with
    what gives its value and the facts the pages name for it."""
    if source is None:
        source = json.loads(fetch_s3_signing_condition_keys.OUTPUT.read_text(encoding="utf-8"))
    facts = fetch_s3_signing_condition_keys.FACTS
    return {entry["key"]: {fact: value for fact, value in entry.items() if fact in facts}
            for entry in source["keys"] if entry["key"].split(":", 1)[0] == NAMESPACE}


def existing_object_tag(source: dict | None = None) -> dict[str, str | bool]:
    """The key of the namespace the vendored S3 user guide bullet says holds the tags of the existing object, a key for
    each (`existingTags`), as the Service Reference spells it, with the start of each tag's key, the key up to its
    placeholder: `s3:ExistingObjectTag/<key>` and `s3:ExistingObjectTag/`; and whether a check deciding an object's
    deletion or overwrite reads it, false where the bullet's note says no policy decides those by it."""
    if source is None:
        source = json.loads(fetch_s3_object_tag_keys.OUTPUT.read_text(encoding="utf-8"))
    found = [entry for entry in source["keys"]
             if entry["holds"] == "existingTags" and entry["key"].split(":", 1)[0] == NAMESPACE]
    if len(found) != 1 or "/" not in found[0]["key"]:
        raise ValueError(f"{fetch_s3_object_tag_keys.OUTPUT.name} gives {[entry['key'] for entry in found]} as the key "
                         f"of {NAMESPACE} holding an existing object's tags, not one key for each tag")
    key = found[0]["key"]
    return {"key": key, "prefix": key.partition("/")[0] + "/",
            "onOverwriteOrDelete": "overwriteOrDeleteSentence" not in found[0].get("notSupported", {})}


def keys_of(equated: dict[str, str], signing: dict[str, dict] | None = None,
            existing: dict[str, str | bool] | None = None) -> tuple[str, ...]:
    """The keys the table gives the actions of: the equated and the signing ones, then the existing-object-tag key."""
    return (*sorted(set(equated) | set(signing or {})), (existing or existing_object_tag())["key"])


def action_keys(reference: dict, equated: dict[str, str] | None = None,
                signing: dict[str, dict] | None = None) -> dict[str, list[str]]:
    """Every action that takes an equated key, a signing key or the existing-object-tag key, with the keys it takes."""
    keys = keys_of(equated_keys() if equated is None else equated, signing_keys() if signing is None else signing)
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


def _signing_key_problems(key: str, facts: object) -> list[str]:
    methods = {name for name, _ in fetch_s3_signing_condition_keys.METHODS}
    if not isinstance(facts, dict) or key.split(":", 1)[0] != NAMESPACE \
            or facts.get("valueFrom") not in fetch_s3_signing_condition_keys.VALUE_SOURCES \
            or set(facts) - set(fetch_s3_signing_condition_keys.FACTS):
        return [f"signingKeys gives {key} no value source of {fetch_s3_signing_condition_keys.OUTPUT.name}"]
    values, named = facts.get("values", {}), set(facts.get("methods", []))
    versions = facts.get("signatureVersions", {})
    if facts["valueFrom"] == "authenticationMethod":
        named |= set(values)
    if not all(isinstance(given, dict) and all(isinstance(value, str) for value in given.values())
               for given in (values, versions)) \
            or (facts["valueFrom"] in ("authenticationMethod", "signatureVersion")) != bool(values) \
            or not named <= methods or (facts["valueFrom"] == "header") != bool(facts.get("header")):
        return [f"signingKeys gives {key} values, ways of signing or a header its value source has no use for"]
    return []


def validate(document: dict) -> list[str]:
    """Problems that make the vendored file unusable, rather than merely out of date."""
    actions, equated = document.get("actions"), document.get("equatedKeys")
    signing, existing = document.get("signingKeys"), document.get("existingObjectTag")
    if not isinstance(actions, dict) or not actions:
        return ["actions is missing or empty"]
    if not isinstance(equated, dict) or not equated or not all(
            isinstance(key, str) and key.split(":", 1)[0] == NAMESPACE and isinstance(equals, str)
            and equals.startswith(fetch_s3_equated_condition_keys.GLOBAL_PREFIX) for key, equals in equated.items()):
        return ["equatedKeys is no map from each S3 key to the global key it equals"]
    if not isinstance(signing, dict) or not signing:
        return ["signingKeys is missing or empty"]
    problems = [problem for key, facts in signing.items() for problem in _signing_key_problems(key, facts)]
    if problems:
        return problems
    if not isinstance(existing, dict) or set(existing) != {"key", "prefix", "onOverwriteOrDelete"} \
            or not isinstance(existing["onOverwriteOrDelete"], bool) \
            or not str(existing["key"]).startswith(f"{NAMESPACE}:") \
            or existing["prefix"] != str(existing["key"]).partition("/")[0] + "/":
        return ["existingObjectTag is no key of the namespace with the start of each tag's key"]
    keys = keys_of(equated, signing, existing)
    return [f"{action} lists a key other than {' or '.join(keys)}" for action, listed in actions.items()
            if not listed or listed != [key for key in keys if key in listed]]


def verify_sentences() -> list[str]:
    """Where the vendored sentences no longer say what the pages do, as each fetcher's own `--verify` finds it:
    online."""
    problems = []
    for fetcher in (fetch_s3_equated_condition_keys, fetch_s3_signing_condition_keys, fetch_s3_object_tag_keys):
        try:
            pages = fetcher.read_pages()
        except OSError as e:
            problems.append(f"could not read the pages of {fetcher.OUTPUT.name} ({e})")
            continue
        problems += fetcher.problems(pages)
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
        if document.get("equatedKeys") != equated_keys():
            problems.append(f"equatedKeys differ from {fetch_s3_equated_condition_keys.OUTPUT.name}")
        if document.get("signingKeys") != signing_keys():
            problems.append(f"signingKeys differ from {fetch_s3_signing_condition_keys.OUTPUT.name}")
        if document.get("existingObjectTag") != existing_object_tag():
            problems.append(f"existingObjectTag differs from {fetch_s3_object_tag_keys.OUTPUT.name}")
        if args.verify and document["actions"] != action_keys(_reference(args.source)):
            problems.append("actions differ from the AWS Service Reference")
        if args.verify:
            problems += verify_sentences()
        for problem in problems:
            print(f"{OUTPUT.name}: {problem}", file=sys.stderr)
        return 1 if problems else 0

    sentences = fetch_s3_equated_condition_keys.OUTPUT.relative_to(fetch_s3_equated_condition_keys.REPO_ROOT)
    signing = fetch_s3_signing_condition_keys.OUTPUT.relative_to(fetch_s3_signing_condition_keys.REPO_ROOT)
    tags = fetch_s3_object_tag_keys.OUTPUT.relative_to(fetch_s3_object_tag_keys.REPO_ROOT)
    document = {"_source": {"generator": "tools/aws/regen_s3control_tag_condition_keys.py", "reference": URL,
                            "sentences": str(sentences), "signingSentences": str(signing),
                            "objectTagSentences": str(tags),
                            "note": "make s3control-tag-condition-keys-verify checks actions against AWS."},
                "equatedKeys": equated_keys(), "signingKeys": signing_keys(),
                "existingObjectTag": existing_object_tag(),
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
