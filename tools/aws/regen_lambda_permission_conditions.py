#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/lambda-permission-conditions.json, the condition each AddPermission member becomes
in the statement Lambda adds to a function's resource-based policy, as Lambda writes it, from
tools/aws/sources/lambda-permission-outputs.json and botocore's Lambda model.

The vendored source (fetch_lambda_permission_outputs.py) copies each add-permission example of the AWS Lambda developer
guide that prints the statement Lambda added. Of each, this file reads the command's options and the statement's
condition: each key of the condition, spelled as the statement spells it (`AWS:SourceArn`), with the operator it sits
under (`ArnLike`), is the condition of the member of AddPermission's input named as the key is after its prefix,
letter case aside (`SourceArn`), which the command gives as the option so named without its hyphens (`--source-arn`).
A key no member is named as, a member the command does not give, and two examples giving one member two conditions,
are refused. The condition's value is not read: the API Gateway page prints `--source-arn` with a trailing slash its
statement does not hold.

Nothing here is written by hand: the key, its spelling and its operator are what AWS's examples print. `--check` is
offline: the file is what the vendored source and botocore give.

Run from anywhere in the repo:
    python3 tools/aws/regen_lambda_permission_conditions.py          # rewrite the generated file
    python3 tools/aws/regen_lambda_permission_conditions.py --check  # offline: the file is what its sources give
"""
from __future__ import annotations

import argparse
import json
import shlex
import sys
from pathlib import Path

from regen_partitions import resolve_botocore_data, strip_source
from regen_query_services import latest_model_dir, load_model
from request_shapes import REPO_ROOT, generator_name, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/lambda-permission-conditions.json"
SOURCE = REPO_ROOT / "tools/aws/sources/lambda-permission-outputs.json"
# The client and the operation whose examples the vendored source copies.
CLIENT = "lambda"
OPERATION = "AddPermission"


def options(command: str) -> list[str]:
    """Each option a command gives, by its name without the leading hyphens."""
    return [word[2:] for word in shlex.split(command.replace("\\\n", " ")) if word.startswith("--")]


def input_members(model: dict) -> list[str]:
    """The members of AddPermission's input, as botocore names them."""
    shape = model["operations"][OPERATION]["input"]["shape"]
    return list(model["shapes"][shape]["members"])


def conditions(source: dict, members: list[str]) -> dict[str, dict[str, str]]:
    """The condition each member of AddPermission's input becomes, as the examples print it: its operator and its
    key, spelled as the statement spells it."""
    by_name = {member.lower(): member for member in members}
    found: dict[str, dict[str, str]] = {}
    for example in source["examples"]:
        given = {option.replace("-", "").lower() for option in options(example["command"])}
        for operator, entries in (example["statement"].get("Condition") or {}).items():
            for key in entries:
                name = key.split(":", 1)[-1].lower()
                member = by_name.get(name)
                if member is None:
                    raise ValueError(f"{example['page']}: {operator} {key} names no member of {OPERATION}'s input")
                if name not in given:
                    raise ValueError(f"{example['page']}: {operator} {key} is held though '{example['command']}' "
                                     f"does not give {member}")
                condition = {"operator": operator, "key": key}
                if found.setdefault(member, condition) != condition:
                    raise ValueError(f"{member} is {found[member]} in one example and {condition} in "
                                     f"{example['page']}")
    return dict(sorted(found.items()))


def build(source: dict, model: dict, generator: str, botocore: str) -> dict:
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "pages": sorted({example["page"] for example in source["examples"]}),
            "botocore": botocore,
            "generator": generator,
            "note": f"The condition each member of {OPERATION}'s input becomes in the statement Lambda adds, as the "
                    f"AWS Lambda developer guide's add-permission examples print it: `operator` is the operator it "
                    f"sits under and `key` the key, spelled as Lambda spells it, the member named as the key is "
                    f"after its prefix.",
        },
        "conditions": conditions(source, input_members(model)),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the file is what its sources give")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    args = parser.parse_args(argv)
    try:
        source = json.loads(SOURCE.read_text(encoding="utf-8"))
        data, provenance = resolve_botocore_data(args.botocore_data)
        model = load_model(latest_model_dir(data, CLIENT))
        fresh = render(build(source, model, generator_name(__file__), provenance))
        current = args.output.read_text(encoding="utf-8") if args.check else None
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.check:
        # The provenance block names where botocore was read from, which differs between a checkout and CI.
        if strip_source(current) != strip_source(fresh):
            print(f"error: {args.output} is not what its sources give; run make lambda-permission-conditions-sync",
                  file=sys.stderr)
            return 1
        print(f"{args.output.name}: matches the vendored examples")
        return 0
    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} ({len(json.loads(fresh)['conditions'])} members)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
