#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/eventbridgev2-universal-targets.json from botocore's models.

An EventBridge V2 subscriber can target `arn:aws:events:::aws-sdk:<service>:<apiAction>`. CreateSubscriber looks the
pair up in the index of AWS SDK actions Step Functions uses for its `aws-sdk:` integrations: the service must be one
the Step Functions Developer Guide lists, and the action must not be one it lists as unsupported. A fixed JSON Input
must carry each member the action's request requires, named as the Java SDK v2 names it.

A service's name is its model's `metadata.serviceId` with every character that is not a letter or a digit dropped,
lower-cased, a leading `amazon` or `aws` dropped, and a trailing `service` dropped when something is left. An action's
name is its operation's with the first letter lower-cased, and a required member's its botocore name with the first
letter upper-cased, in the order of the input shape's `required` list.

The services and unsupported operations are read from tools/aws/sources/stepfunctions-sdk-integrations.json. The models
are botocore's `<model>/<apiVersion>/service-2.json` (Apache-2.0, https://github.com/boto/botocore), the latest API
version of each. They are located, in order, at `--botocore-data`, the `local/aws/botocore` checkout, then the installed
`botocore` package, which `requirements.txt` pins so CI regenerates the same bytes.

Run from anywhere in the repo:
    python3 tools/aws/regen_eventbridgev2_universal_targets.py            # rewrite the vendored file in place
    python3 tools/aws/regen_eventbridgev2_universal_targets.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from regen_partitions import latest_version, resolve_botocore_data, strip_source
from regen_query_services import load_model

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/eventbridgev2-universal-targets.json"
SOURCE = REPO_ROOT / "tools/aws/sources/stepfunctions-sdk-integrations.json"


def service_name(service_id: str) -> str:
    """The name Step Functions gives a service in `aws-sdk:<service>:<apiAction>`, from its model's `serviceId`."""
    name = re.sub(r"[^A-Za-z0-9]", "", service_id).lower()
    for prefix in ("amazon", "aws"):
        if name.startswith(prefix) and len(name) > len(prefix):
            name = name[len(prefix):]
            break
    if name.endswith("service") and len(name) > len("service"):
        name = name[:-len("service")]
    return name


def action_name(operation: str) -> str:
    return operation[:1].lower() + operation[1:]


def member_name(member: str) -> str:
    return member[:1].upper() + member[1:]


def required_members(model: dict, operation: dict) -> list[str]:
    shape = operation.get("input", {}).get("shape")
    required = model["shapes"][shape].get("required", []) if shape else []
    return [member_name(member) for member in required]


def load_models(data: Path) -> dict[str, dict]:
    """The latest model of each botocore service, by the name Step Functions gives it. Two models with one name are
    refused, unless they are the same model (botocore's sms-voice is its pinpoint-sms-voice), when the first is kept."""
    models: dict[str, dict] = {}
    owners: dict[str, str] = {}
    clashes = []
    for directory in sorted(path for path in data.iterdir() if path.is_dir()):
        version = latest_version(directory)
        if version is None:
            continue
        model = load_model(version)
        name = service_name(model["metadata"]["serviceId"])
        if name in owners:
            if model != models[name]:
                clashes.append(f"{name}: {owners[name]} and {directory.name}")
            else:
                print(f"note: {directory.name} is the same model as {owners[name]}, so it is read once")
            continue
        owners[name] = directory.name
        models[name] = model
    if clashes:
        raise SystemExit("error: botocore models map to one service name: " + "; ".join(clashes))
    return models


def build(models: dict[str, dict], source: dict, provenance: str) -> dict:
    """The vendored document from each service's model, by the name Step Functions gives it, and the source read from
    the Step Functions Developer Guide."""
    unsupported = source["unsupportedOperations"]
    services = {}
    for name in sorted(source["services"]):
        model = models.get(name)
        if model is None:
            continue
        skipped = set(unsupported.get(name, []))
        services[name] = {action_name(operation): required_members(model, definition)
                          for operation, definition in sorted(model["operations"].items())
                          if operation not in skipped}
    return {
        "_source": {
            "generator": "tools/aws/regen_eventbridgev2_universal_targets.py",
            "botocore": provenance,
            "stepFunctions": str(SOURCE.relative_to(REPO_ROOT)),
        },
        "services": services,
    }


def missing(models: dict[str, dict], source: dict) -> list[str]:
    """The services the Step Functions page lists that no botocore model gives."""
    return sorted(set(source["services"]) - set(models))


def render(doc: dict) -> str:
    lines = ["{", " " + json.dumps("_source") + ": " + json.dumps(doc["_source"]) + ",", ' "services": {']
    services = doc["services"]
    for index, (name, actions) in enumerate(services.items()):
        lines.append(f"  {json.dumps(name)}: {{")
        entries = [f"   {json.dumps(action)}: {json.dumps(members)}" for action, members in actions.items()]
        lines.append(",\n".join(entries))
        lines.append("  }" + ("," if index < len(services) - 1 else ""))
    lines += [" }", "}"]
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="exit 1 when the vendored file differs from a fresh generation")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    data, provenance = resolve_botocore_data(args.botocore_data)
    source = json.loads(SOURCE.read_text(encoding="utf-8"))
    models = load_models(data)
    for name in missing(models, source):
        print(f"note: no botocore model for the Step Functions service {name}")
    fresh = render(build(models, source, provenance))

    if args.check:
        current = args.output.read_text(encoding="utf-8") if args.output.exists() else ""
        if strip_source(current) != strip_source(fresh):
            print(f"{args.output} is stale (generated from {provenance}).", file=sys.stderr)
            return 1
        return 0

    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} from {provenance}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
