#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-access-denied-forms.json, the form each API words an access denied message in
where AWS's evaluation suite records it agreeing, from tools/aws/sources/access-denied-forms.json and botocore.

The vendored source records each message a check of the suite compares an answer with, as the form it words the caller,
the action, the resource and the reason in, for the API answering it (tools/aws/fetch_access_denied_forms.py). This
gives an API a form for a refusal on `*`, and one for a refusal on any other resource, where every message the suite
records the API answering on such a resource is worded in that form, and no form where two disagree. A message names
its resource as `*`, or as an ARN or a value its check formats in; one naming none is a refusal on `*` where the
Service Reference gives its action no resource type, and on neither otherwise, as is one naming its resource in words.

Each API is named as botocore names it, with what a request tells it apart by: its signing name, its protocol and its
API version, and those of every other API botocore gives that signs as it does. Nothing in the output is written by
hand.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_access_denied_forms.py          # rewrite the table
    python3 tools/aws/regen_iam_access_denied_forms.py --check  # exit 1 when the table differs from a fresh one
"""
from __future__ import annotations

import argparse
import json
import sys
from collections import defaultdict
from pathlib import Path

from regen_partitions import latest_version, load_model, resolve_botocore_data, service_model

REPO_ROOT = Path(__file__).resolve().parents[2]
SOURCE = REPO_ROOT / "tools/aws/sources/access-denied-forms.json"
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-access-denied-forms.json"
# The resource a refusal is on, as the table tells forms apart by.
ANY = "*"
NAMED = "arn"


def resource_kind(observation: dict) -> str | None:
    """What the refusal `observation` records is on: `*`, another resource, or None where the message does not say."""
    resource = observation["resource"]
    if resource in (ANY, NAMED):
        return resource
    if resource is None and observation["actionHasResourceType"] is False:
        return ANY
    return None


def forms(observations: list[dict]) -> dict[str, dict[str, str]]:
    """Each API's form for a refusal on each resource every message recorded of it agrees on: none for an API a
    message recorded of it is worded in no form read (`form` null), as that message may be on either."""
    unread = {observation["api"] for observation in observations if observation["form"] is None}
    worded: dict[tuple[str, str], set[str]] = defaultdict(set)
    for observation in observations:
        kind = resource_kind(observation)
        if observation["api"] is not None and observation["api"] not in unread and kind is not None:
            worded[(observation["api"], kind)].add(observation["form"])
    agreed: dict[str, dict[str, str]] = defaultdict(dict)
    for (api, kind), found in sorted(worded.items()):
        if len(found) == 1:
            agreed[api][kind] = next(iter(found))
    return dict(agreed)


def apis(data: Path) -> dict[str, dict]:
    """Each botocore API's signing name, protocol and API version, by its name."""
    read = {}
    for model_dir in sorted(path for path in data.iterdir() if path.is_dir()):
        version = latest_version(model_dir)
        if version is None:
            continue
        metadata = load_model(service_model(version))["metadata"]
        protocols = metadata.get("protocols") or [metadata["protocol"]]
        read[model_dir.name] = {"signingName": metadata.get("signingName") or metadata["endpointPrefix"],
                                "protocol": protocols[0], "apiVersion": metadata["apiVersion"]}
    return read


def build(source: dict, botocore: dict[str, dict], provenance: str) -> dict:
    agreed = forms(source["observations"])
    unknown = sorted(api for api in agreed if api not in botocore)
    if unknown:
        raise SystemExit(f"error: {SOURCE.relative_to(REPO_ROOT)} records APIs botocore does not model: {unknown}")
    signing: dict[str, list[str]] = defaultdict(list)
    for name, api in sorted(botocore.items()):
        signing[api["signingName"]].append(name)
    return {
        "_source": {
            "generator": "tools/aws/regen_iam_access_denied_forms.py",
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "suite": source["_source"]["suite"],
            "commit": source["_source"]["commit"],
            "botocore": provenance,
            "note": "Each API's form of an access denied message where every one AWS's evaluation suite records it "
                    "answering agrees, and is worded in a form read: under `forms`, `*` for a refusal on `*` and "
                    "`arn` for one on another resource, the caller as `{caller}`, the action as `{action}`, the "
                    "resource as `{resource}` and the reason as `{reason}`. `signedAlike` gives the protocol and API "
                    "version of each other API botocore gives signing as it does.",
        },
        "apis": {api: {**botocore[api],
                       "signedAlike": sorted({f"{botocore[other]['protocol']}/{botocore[other]['apiVersion']}"
                                              for other in signing[botocore[api]["signingName"]] if other != api}),
                       "forms": agreed[api]}
                 for api in sorted(agreed)},
    }


def render(document: dict) -> str:
    return json.dumps(document, indent=2, ensure_ascii=False) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="exit 1 when the table differs from a fresh generation")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    args = parser.parse_args(argv)
    data, provenance = resolve_botocore_data(args.botocore_data)
    document = build(json.loads(SOURCE.read_text(encoding="utf-8")), apis(data), provenance)
    relative = OUTPUT.relative_to(REPO_ROOT)
    if args.check:
        if not OUTPUT.exists() or json.loads(OUTPUT.read_text(encoding="utf-8"))["apis"] != document["apis"]:
            print(f"error: {relative} is out of date: run tools/aws/regen_iam_access_denied_forms.py",
                  file=sys.stderr)
            return 1
        print(f"{relative} is up to date")
        return 0
    OUTPUT.write_text(render(document), encoding="utf-8")
    print(f"wrote {relative} ({len(document['apis'])} APIs)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
