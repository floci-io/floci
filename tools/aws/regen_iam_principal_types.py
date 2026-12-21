#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-principal-types.json, the principal types a policy's Principal or NotPrincipal
may name, from tools/aws/sources/iam-principal-types.json.

The vendored source (fetch_iam_principal_types.py) copies the IAM User Guide's policy grammar rule for an entry of a
principal map with the types it names. This file takes those types in the grammar's order. A source naming none, or
one twice, is refused.

`--check` is offline: the file is what the vendored source gives.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_principal_types.py          # rewrite the generated file
    python3 tools/aws/regen_iam_principal_types.py --check  # offline: the file is what its source gives
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from request_shapes import REPO_ROOT, generator_name, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-principal-types.json"
SOURCE = REPO_ROOT / "tools/aws/sources/iam-principal-types.json"


def principal_types(source: dict) -> list[str]:
    types = source["principalTypes"]["types"]
    if not types:
        raise ValueError(f"{SOURCE.name} names no principal type")
    if len(set(types)) != len(types):
        raise ValueError(f"{SOURCE.name} names a principal type twice: {types}")
    return list(types)


def build(source: dict, generator: str) -> dict:
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "pages": source["_source"]["pages"],
            "generator": generator,
            "note": "The principal types a policy's Principal or NotPrincipal may name, in the order the IAM User "
                    "Guide's policy grammar gives them.",
        },
        "principalTypes": principal_types(source),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the file is what its source gives")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        source = json.loads(SOURCE.read_text(encoding="utf-8"))
        fresh = render(build(source, generator_name(__file__)))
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
    print(f"wrote {shown} ({len(json.loads(fresh)['principalTypes'])} principal types)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
