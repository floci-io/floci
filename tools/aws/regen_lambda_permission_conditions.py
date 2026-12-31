#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/lambda-permission-conditions.json, the condition each AddPermission member becomes
in the statement Lambda adds to a function's resource-based policy, as Lambda writes it, from
tools/aws/sources/lambda-permission-outputs.json and botocore's Lambda model.

The vendored source (fetch_lambda_permission_outputs.py) copies each add-permission example of the AWS Lambda developer
guide that shows the statement Lambda adds, and the condition keys AWS's Service Reference gives the actions they
grant. A member of AddPermission's input is the one a key is named as after its prefix, letter case aside
(`AWS:SourceArn`, `SourceArn`), which a command gives as the option so named without its hyphens (`--source-arn`). The
condition of each member is read from the first of these to give one:

1. `examples`, the statements Lambda printed: the key as the statement spells it, with the operator it sits under
   (`ArnLike` on `AWS:SourceArn`). A key no member is named as, and a member the command does not give, are refused.
2. `policies`, the statements of the guide's policies a command creates: `Bool` on `lambda:InvokedViaFunctionUrl`.
3. `keys`, the keys the granted actions take: a member one is named as is the condition of that key
   (`EventSourceToken`, `lambda:EventSourceToken`), under the one operator the statements above give every key of its
   type (`String`, `StringEquals`). The types are the Service Reference's and, for a global key, those of the global
   condition key table. A type they give no operator, or two, is refused.

Two statements of one source giving one member two conditions are refused. The value of a printed statement is not
read: the API Gateway page prints `--source-arn` with a trailing slash its statement does not hold. `type` is the
member's own in botocore's model, `string` or `boolean`.

Nothing here is written by hand: the key, its spelling and its operator are what AWS's sources give. `--check` is
offline: the file is what the vendored source, the global condition key table and botocore give.

Run from anywhere in the repo:
    python3 tools/aws/regen_lambda_permission_conditions.py          # rewrite the generated file
    python3 tools/aws/regen_lambda_permission_conditions.py --check  # offline: the file is what its sources give
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from fetch_lambda_permission_outputs import member_name, options
from regen_partitions import resolve_botocore_data, strip_source
from regen_query_services import latest_model_dir, load_model
from request_shapes import REPO_ROOT, generator_name, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/lambda-permission-conditions.json"
SOURCE = REPO_ROOT / "tools/aws/sources/lambda-permission-outputs.json"
GLOBAL_KEYS = REPO_ROOT / "src/main/resources/aws/iam-global-condition-keys.json"
# The client and the operation whose examples the vendored source copies.
CLIENT = "lambda"
OPERATION = "AddPermission"


def input_members(model: dict) -> dict[str, str]:
    """The members of AddPermission's input, as botocore names them, with the type of each."""
    shape = model["operations"][OPERATION]["input"]["shape"]
    return {member: model["shapes"][ref["shape"]]["type"]
            for member, ref in model["shapes"][shape]["members"].items()}


def shown_conditions(examples: list[dict], members: dict[str, str]) -> dict[str, dict[str, str]]:
    """The condition each member of AddPermission's input becomes, as the examples show it: its operator and its key,
    spelled as the statement spells it."""
    by_name = {member.lower(): member for member in members}
    found: dict[str, dict[str, str]] = {}
    for example in examples:
        given = {member_name(option) for option in options(example["command"])}
        for operator, entries in (example["statement"].get("Condition") or {}).items():
            for key in entries:
                member = by_name.get(member_name(key))
                if member is None:
                    raise ValueError(f"{example['page']}: {operator} {key} names no member of {OPERATION}'s input")
                if member_name(key) not in given:
                    raise ValueError(f"{example['page']}: {operator} {key} is held though '{example['command']}' "
                                     f"does not give {member}")
                condition = {"operator": operator, "key": key}
                if found.setdefault(member, condition) != condition:
                    raise ValueError(f"{member} is {found[member]} in one example and {condition} in "
                                     f"{example['page']}")
    return found


def conditions(source: dict, members: dict[str, str], global_types: dict[str, str]) -> dict[str, dict[str, str]]:
    """The condition each member of AddPermission's input becomes, with the member's type: as Lambda printed it, else
    as a policy its command creates holds it, else as the key a granted action takes under the operator of its
    type."""
    found = {**shown_conditions(source["policies"], members), **shown_conditions(source["examples"], members)}
    types = {**{key.lower(): [kind] for key, kind in global_types.items()},
             **{entry["key"].lower(): entry["types"] for entry in source["keys"]}}
    operators: dict[tuple[str, ...], set[str]] = {}
    for condition in found.values():
        operators.setdefault(tuple(types[condition["key"].lower()]), set()).add(condition["operator"])
    by_name = {member.lower(): member for member in members}
    for entry in source["keys"]:
        member = by_name.get(member_name(entry["key"]))
        if member is None or member in found:
            continue
        shown = operators.get(tuple(entry["types"]), set())
        if len(shown) != 1:
            raise ValueError(f"{member} is the condition {entry['key']}, whose type {'/'.join(entry['types'])} the "
                             f"guide's statements give {', '.join(sorted(shown)) or 'no operator'}")
        found[member] = {"operator": next(iter(shown)), "key": entry["key"]}
    return {member: {**condition, "type": members[member]} for member, condition in sorted(found.items())}


def build(source: dict, model: dict, global_types: dict[str, str], generator: str, botocore: str) -> dict:
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "globalKeys": str(GLOBAL_KEYS.relative_to(REPO_ROOT)),
            "pages": sorted({example["page"] for example in [*source["examples"], *source["policies"]]}),
            "botocore": botocore,
            "generator": generator,
            "note": f"The condition each member of {OPERATION}'s input becomes in the statement Lambda adds, as the "
                    f"AWS Lambda developer guide's add-permission examples show it, or as the condition key the "
                    f"Service Reference gives the granted actions under the operator the examples give its type: "
                    f"`operator` is the operator it sits under, `key` the key, the member named as the key is after "
                    f"its prefix, and `type` the member's type.",
        },
        "conditions": conditions(source, input_members(model), global_types),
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
        global_types = {key: entry["type"] for key, entry
                        in json.loads(GLOBAL_KEYS.read_text(encoding="utf-8"))["keys"].items()}
        fresh = render(build(source, model, global_types, generator_name(__file__), provenance))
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
