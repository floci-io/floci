#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-principal-types.json, the principal types a policy's Principal or NotPrincipal
may name, from tools/aws/sources/iam-principal-types.json.

The vendored source (fetch_iam_principal_types.py) copies the IAM User Guide's policy grammar rule for an entry of a
principal map with the types it names. This file takes those types in the grammar's order. A source naming none, or
one twice, is refused.

The source also copies each principal the guide's page on the Principal element says IAM resolves the ARN of to the
principal's unique id when the policy is saved, with the form it gives the principal in. This file gives the IAM
resource type of each (`resolvedOnSave`): the one whose ARN format, as the Service Reference gives it
(src/main/resources/aws/iam-action-resources.json), the form fits, refused unless it is the entity the page names. A
policy naming such a principal can be saved only if it exists, as S3 refuses a bucket policy naming a role that does
not ("Invalid principal in policy", recorded on AWS).

It gives too the IAM resource type of each entity that page says a policy cannot name as a principal
(`neverPrincipals`): the type of IAM's ARN formats the entity is named, refused when IAM has no such type. S3 refuses a
bucket policy naming a group ("Invalid principal in policy", recorded on AWS).

`--check` is offline: the file is what the vendored source and the IAM ARN formats give.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_principal_types.py          # rewrite the generated file
    python3 tools/aws/regen_iam_principal_types.py --check  # offline: the file is what its source gives
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from request_shapes import REPO_ROOT, generator_name, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-principal-types.json"
SOURCE = REPO_ROOT / "tools/aws/sources/iam-principal-types.json"
ACTION_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-action-resources.json"
VARIABLE_RE = re.compile(r"\$\{\w+}")


def principal_types(source: dict) -> list[str]:
    types = source["principalTypes"]["types"]
    if not types:
        raise ValueError(f"{SOURCE.name} names no principal type")
    if len(set(types)) != len(types):
        raise ValueError(f"{SOURCE.name} names a principal type twice: {types}")
    return list(types)


def fits(form: str, arn_format: str) -> bool:
    """Whether the ARN the page gives a principal in is one of `arn_format`, each variable any nonempty text."""
    return re.fullmatch(".+".join(re.escape(part) for part in VARIABLE_RE.split(arn_format)), form) is not None


def resolved_on_save(source: dict, formats: dict[str, list[str]]) -> list[str]:
    """The IAM resource type of each principal the source says IAM resolves the ARN of when a policy is saved: the one
    type of `formats`, IAM's ARN formats by type, the form the page gives the principal in fits, which must be the
    entity the page names."""
    types = []
    for entry in source["resolvedOnSave"]:
        fitting = sorted(kind for kind, arns in formats.items() if any(fits(entry["principal"], arn) for arn in arns))
        if fitting != [entry["entity"]]:
            raise ValueError(f"{SOURCE.name} gives {entry['principal']} for an IAM {entry['entity']}, which the ARN "
                             f"format of IAM's {fitting or 'no type'} fits")
        types.append(entry["entity"])
    if not types:
        raise ValueError(f"{SOURCE.name} names no principal IAM resolves when a policy is saved")
    return sorted(types)


def never_principals(source: dict, formats: dict[str, list[str]]) -> list[str]:
    """The IAM resource type of each entity the source says a policy cannot name as a principal: the type of
    `formats`, IAM's ARN formats by type, the entity is."""
    types = []
    for entry in source["neverPrincipals"]:
        if not formats.get(entry["entity"]):
            raise ValueError(f"{SOURCE.name} says a policy cannot name an IAM {entry['entity']}, which IAM gives no "
                             "ARN format")
        types.append(entry["entity"])
    if not types:
        raise ValueError(f"{SOURCE.name} names no entity a policy cannot name as a principal")
    return sorted(types)


def build(source: dict, generator: str, formats: dict[str, list[str]]) -> dict:
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "pages": source["_source"]["pages"],
            "formats": str(ACTION_RESOURCES.relative_to(REPO_ROOT)),
            "generator": generator,
            "note": "The principal types a policy's Principal or NotPrincipal may name, in the order the IAM User "
                    "Guide's policy grammar gives them, and the IAM resource type of each principal its page on the "
                    "Principal element says IAM resolves the ARN of when the policy is saved, and of each entity it "
                    "says a policy cannot name as a principal.",
        },
        "principalTypes": principal_types(source),
        "resolvedOnSave": resolved_on_save(source, formats),
        "neverPrincipals": never_principals(source, formats),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the file is what its source gives")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        source = json.loads(SOURCE.read_text(encoding="utf-8"))
        formats = json.loads(ACTION_RESOURCES.read_text(encoding="utf-8"))["resourceArnFormats"]
        fresh = render(build(source, generator_name(__file__), formats))
        current = args.output.read_text(encoding="utf-8") if args.check else None
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.check:
        if current != fresh:
            print(f"error: {args.output} is not what its source gives; run make iam-principal-types-sync",
                  file=sys.stderr)
            return 1
        print(f"{args.output.name}: matches the vendored page")
        return 0
    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    built = json.loads(fresh)
    print(f"wrote {shown} ({len(built['principalTypes'])} principal types, {len(built['resolvedOnSave'])} resolved "
          f"when a policy is saved, {len(built['neverPrincipals'])} never a principal)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
