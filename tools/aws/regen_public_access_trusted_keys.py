#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/public-access-trusted-keys.json, the condition keys each service trusts to keep a
resource policy that allows everyone from being public, from tools/aws/sources/public-access-trusted-keys.json and
what AWS was measured to accept beyond its pages.

The vendored source (fetch_public_access_trusted_keys.py) copies each service's block public access list as it
stands, each sentence elsewhere naming more of a service's keys, and the data type AWS gives each key. This file
takes, for each service:

- every key its list's items name, and every key a sentence names for it, as AWS spells it;
- every key MEASURED below gives it, AWS having accepted the key though no page lists it;
- for each key, the data type the source gives it, and `fixedAccount` when the service's list item says the value
  "can contain a wildcard ... as long as the account ID is fixed" or MEASURED records the service answering so.

Nothing here reads a sentence: the fetcher picks the keys out of each page's code, and MEASURED holds only what AWS
answered. `--check` is offline: the file is what the vendored source and MEASURED give.

Run from anywhere in the repo:
    python3 tools/aws/regen_public_access_trusted_keys.py          # rewrite the generated file
    python3 tools/aws/regen_public_access_trusted_keys.py --check  # offline: the file is what its sources give
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from request_shapes import REPO_ROOT, generator_name, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/public-access-trusted-keys.json"
SOURCE = REPO_ROOT / "tools/aws/sources/public-access-trusted-keys.json"

# What AWS answered beyond its pages, by service: `keys` it accepted as pinning the caller though its page does not
# list them, and `fixedAccount` keys whose value it accepted with a wildcard inside a fixed 12-digit account. Each
# entry says where it was recorded. Only answers recorded on AWS go here.
MEASURED = {
    "dsql": {
        "keys": ["aws:SourceIp", "aws:SourceVpcArn", "aws:VpceAccount", "aws:VpceOrgID", "aws:VpceOrgPaths"],
        "recorded": "PutClusterPolicy on AWS (eu-west-1, 2026-10-20) kept a policy allowing dsql:DbConnect to "
                    "\"AWS\": \"*\" as not public when one of these keys was pinned to a fixed value, aws:SourceIp to "
                    "a range of /8 or narrower; DsqlClusterPoliciesTest holds each document and its verdict.",
    },
    "s3": {
        "fixedAccount": ["aws:PrincipalArn"],
        "recorded": "GetBucketPolicyStatus answered IsPublic false for 16 buckets with all four Block Public Access "
                    "settings on, each policy allowing \"AWS\": \"*\" under ArnLike on aws:PrincipalArn with a "
                    "role-name wildcard inside a fixed 12-digit account, and IAM Access Analyzer's "
                    "check-no-public-access answered PASS for the same policy (issue #8231).",
    },
}


def trusted_keys(source: dict, measured: dict) -> dict[str, dict[str, dict]]:
    """Each service's trusted keys, as AWS spells them, with the data type and the fixed-account allowance each has."""
    services = sorted(set(source["lists"]) | set(source["named"]) | set(measured))
    types = source["dataTypes"]
    found = {}
    for service in services:
        items = source["lists"].get(service, {}).get("items", [])
        keys = [key for item in items for key in item["keys"]]
        keys += [key for sentence in source["named"].get(service, []) for key in sentence["keys"]]
        keys += measured.get(service, {}).get("keys", [])
        fixed = {key for item in items if "fixedAccount" in item for key in item["keys"]}
        fixed |= set(measured.get(service, {}).get("fixedAccount", []))
        unknown = sorted(fixed - set(keys))
        if unknown:
            raise ValueError(f"{service} gives {unknown} a fixed-account allowance but trusts no such key")
        entries = {}
        for key in sorted(set(keys)):
            entry = {}
            if key in types:
                entry["type"] = types[key]["type"]
            if key in fixed:
                entry["fixedAccount"] = True
            entries[key] = entry
        found[service] = entries
    return found


def build(source: dict, measured: dict, generator: str) -> dict:
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "pages": source["_source"]["pages"],
            "measured": {service: entry["recorded"] for service, entry in sorted(measured.items())},
            "generator": generator,
            "note": "Each service's trusted condition keys, as AWS spells them: pinned to a fixed value, one keeps a "
                    "resource policy that allows everyone from being public. `type` is the data type AWS gives the "
                    "key, absent for a key AWS documents none for; `fixedAccount` marks a key whose value may hold a "
                    "wildcard as long as the account ID is fixed.",
        },
        "services": trusted_keys(source, measured),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the file is what its sources give")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        source = json.loads(SOURCE.read_text(encoding="utf-8"))
        fresh = render(build(source, MEASURED, generator_name(__file__)))
        current = args.output.read_text(encoding="utf-8") if args.check else None
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.check:
        if current != fresh:
            print(f"error: {args.output} is not what its sources give; run make public-access-trusted-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{args.output.name}: matches the vendored pages and MEASURED")
        return 0
    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} ({', '.join(f'{s} {len(k)}' for s, k in json.loads(fresh)['services'].items())})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
