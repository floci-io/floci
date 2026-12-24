#!/usr/bin/env python3
"""Regenerate src/main/aws-sdk-models/<service>.json from botocore's models.

A universal target, `aws-sdk:<service>:<apiAction>`, carries the request of any AWS SDK action. These files hold what
such a request is written from for a service that speaks an AWS JSON protocol: the headers' values, each operation's
input shape, and for every shape reachable from one its type and members.

A file is written for each such model whose requests are signed with a credential scope Floci's service catalog serves
(`served_namespaces.credential_scopes` reads them), so a service Floci adds gets its file at the next regeneration and
`--check` fails until then. It is named as Step Functions names the service (`regen_eventbridgev2_universal_targets.py`
gives the rule). An operation is keyed by its action name, which is its name with the first letter lowered, and a
line holds one operation or one shape, so a botocore bump shows as the lines of the operations and shapes that changed.
A member that is a plain scalar names its type in place of a shape. A structure member carries as `sdkName` the name
the AWS SDK for Java gives it, which is how a universal target's Input names it, where that is not the model's name,
and as `sdkAliases` the other names AWS takes for it.

The models are botocore's `<model>/<apiVersion>/service-2.json` (Apache-2.0, https://github.com/boto/botocore), the
latest API version of each. They are located, in order, at `--botocore-data`, the `local/aws/botocore` checkout, then the
installed `botocore` package, which `requirements.txt` pins so CI regenerates the same bytes.

Run from anywhere in the repo:
    python3 tools/aws/regen_sdk_models.py            # rewrite the vendored files in place
    python3 tools/aws/regen_sdk_models.py --check    # exit 1 when a vendored file is stale
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from regen_eventbridgev2_universal_targets import action_name, load_models, member_name
from regen_partitions import resolve_botocore_data
from served_namespaces import CATALOG, credential_scopes

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/aws-sdk-models"

METADATA = ("jsonVersion", "targetPrefix", "endpointPrefix", "signingName")
# AWS takes `Null` for DynamoDB's NULL beside the SDK's `Nul`, measured with CreateSchedule (floci-io/floci#12084).
ALSO_NAMED = {"NULL": ["Null"]}
SCALARS = ("string", "integer", "long", "boolean", "timestamp", "blob", "double", "float")


def reduce(model: dict) -> dict:
    """What a request to any operation of `model` is written from."""
    shapes = model["shapes"]
    kept: dict[str, dict] = {}

    def ref(name: str) -> str:
        shape = shapes[name]
        if shape["type"] in SCALARS and "timestampFormat" not in shape:
            return shape["type"]
        keep(name)
        return name

    def named(key: str, entry: dict) -> dict:
        if member_name(key) != key:
            entry["sdkName"] = member_name(key)
        if key in ALSO_NAMED:
            entry["sdkAliases"] = ALSO_NAMED[key]
        return entry

    def keep(name: str) -> None:
        if name in kept:
            return
        if name in SCALARS:
            raise ValueError(f"the shape {name} is named as a scalar type is")
        shape = shapes[name]
        entry: dict = {"type": shape["type"]}
        kept[name] = entry
        if shape["type"] == "structure":
            entry["members"] = {key: named(key, {"shape": ref(spec["shape"])})
                                for key, spec in shape.get("members", {}).items()}
        elif shape["type"] == "list":
            entry["member"] = ref(shape["member"]["shape"])
        elif shape["type"] == "map":
            entry["value"] = ref(shape["value"]["shape"])
        elif "timestampFormat" in shape:
            entry["timestampFormat"] = shape["timestampFormat"]

    operations = {}
    for name, operation in sorted(model["operations"].items()):
        if action_name(name)[:1].upper() + action_name(name)[1:] != name:
            raise ValueError(f"the operation {name} is not its action name with the first letter raised")
        if action_name(name) in operations:
            raise ValueError(f"two operations are the action {action_name(name)}")
        entry = {}
        if "input" in operation:
            entry["input"] = operation["input"]["shape"]
            keep(operation["input"]["shape"])
        operations[action_name(name)] = entry
    metadata = {key: model["metadata"][key] for key in METADATA if key in model["metadata"]}
    return {"metadata": metadata, "operations": operations, "shapes": dict(sorted(kept.items()))}


def speaks_json(model: dict) -> bool:
    return "json" in (model["metadata"].get("protocol"), *model["metadata"].get("protocols", []))


def served_scopes() -> set[str]:
    return set().union(*credential_scopes(CATALOG.read_text(encoding="utf-8")))


def served(models: dict[str, dict], scopes: set[str]) -> dict[str, dict]:
    """The models whose requests are signed with one of `scopes`."""
    return {name: model for name, model in models.items()
            if model["metadata"].get("signingName", model["metadata"].get("endpointPrefix")) in scopes}


def written(models: dict[str, dict], scopes: set[str]) -> dict[str, dict]:
    return {name: model for name, model in served(models, scopes).items() if speaks_json(model)}


def render(document: dict) -> str:
    lines = ["{", ' "metadata": ' + json.dumps(document["metadata"]) + ","]
    for key, last in (("operations", False), ("shapes", True)):
        lines.append(f" {json.dumps(key)}: {{")
        lines.append(",\n".join(f"  {json.dumps(name)}: {json.dumps(value)}" for name, value in document[key].items()))
        lines.append(" }" + ("" if last else ","))
    lines.append("}")
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="exit 1 when a vendored file differs from a fresh generation")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    data, provenance = resolve_botocore_data(args.botocore_data)
    fresh = {f"{name}.json": render(reduce(model)) for name, model in written(load_models(data), served_scopes()).items()}
    current = {path.name: path.read_text(encoding="utf-8") for path in args.output.glob("*.json")} \
        if args.output.is_dir() else {}

    if args.check:
        stale = sorted(name for name in fresh.keys() | current.keys() if fresh.get(name) != current.get(name))
        if stale:
            print(f"{args.output} is stale (generated from {provenance}): {', '.join(stale[:10])}"
                  + (f" and {len(stale) - 10} more" if len(stale) > 10 else ""), file=sys.stderr)
            return 1
        return 0

    args.output.mkdir(parents=True, exist_ok=True)
    for name in current.keys() - fresh.keys():
        (args.output / name).unlink()
    for name, text in fresh.items():
        if current.get(name) != text:
            (args.output / name).write_text(text, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {len(fresh)} models to {shown} from {provenance}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
